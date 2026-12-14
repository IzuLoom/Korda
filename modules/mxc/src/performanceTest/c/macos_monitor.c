#include "macos_metrics.h"

#include <errno.h>
#include <inttypes.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/event.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <time.h>

extern char **environ;

enum { INTERVAL_MS = 10 };

struct peaks {
    uint64_t rss;
    int threads, descriptors, samples;
};

/** Sample only the launcher. A process can exit between the task and descriptor queries. */
static int observe(pid_t pid, struct peaks *peak) {
    struct proc_taskinfo task;
    if (proc_pidinfo(pid, PROC_PIDTASKINFO, 0, &task, sizeof task) != sizeof task) return -1;
    int fds = macos_fd_count(pid);
    if (fds < 0) return -1;
    if (task.pti_resident_size > peak->rss) peak->rss = task.pti_resident_size;
    if (task.pti_threadnum > peak->threads) peak->threads = task.pti_threadnum;
    if (fds > peak->descriptors) peak->descriptors = fds;
    peak->samples++;
    return 0;
}

/** Start suspended so even a sub-interval launch has a descriptor and thread observation. */
static pid_t launch(char **command) {
    posix_spawnattr_t attributes;
    pid_t pid;
    int error = posix_spawnattr_init(&attributes);
    if (!error) {
        error = posix_spawnattr_setflags(&attributes, POSIX_SPAWN_START_SUSPENDED);
        if (!error) error = posix_spawnp(&pid, command[0], NULL, &attributes, command, environ);
        posix_spawnattr_destroy(&attributes);
    }
    if (error) {
        errno = error;
        return -1;
    }
    return pid;
}

/**
 * Wake immediately on exit so the sample interval never rounds a cold start up to 10 ms.
 * Measure RSS from libproc only. Darwin wait4's ru_maxrss also includes reaped descendants.
 */
static int monitor(int queue, pid_t pid, struct peaks *peak) {
    struct kevent event;
    EV_SET(&event, pid, EVFILT_PROC, EV_ADD | EV_ONESHOT, NOTE_EXIT, 0, NULL);
    if (kevent(queue, &event, 1, NULL, 0, NULL) < 0 || observe(pid, peak) || kill(pid, SIGCONT)) return -1;

    // Sample once soon after resuming to observe fast native launches, then every 10 ms.
    struct timespec interval = {.tv_nsec = 1000000};
    for (;;) {
        int result = kevent(queue, NULL, 0, &event, 1, &interval);
        if (result > 0) return 0;
        if (result < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (observe(pid, peak) && errno != ESRCH && errno != ENOENT) return -1;
        interval.tv_nsec = INTERVAL_MS * 1000000;
    }
}

/** Isolate a launcher group for the Gradle watchdog and raise only its inherited soft limit. */
static int prepare(void) {
    struct rlimit files;
    if (setsid() < 0 || getrlimit(RLIMIT_NOFILE, &files)) return -1;
    rlim_t target = files.rlim_max < 4096 ? files.rlim_max : 4096;
    if (files.rlim_cur >= target) return 0;
    files.rlim_cur = target;
    return setrlimit(RLIMIT_NOFILE, &files);
}

/** Preserve launcher output and exit status, writing successful resource observations separately. */
int main(int argc, char **argv) {
    if (argc < 3) {
        fprintf(stderr, "Usage: macos_monitor METRICS_OR_DASH COMMAND [ARGS...]\n");
        return 1;
    }
    if (prepare()) {
        perror("prepare launcher group");
        return 1;
    }
    if (strcmp(argv[1], "-") == 0) {
        execvp(argv[2], argv + 2);
        perror("execvp");
        return 1;
    }

    double before[3], after[3];
    if (getloadavg(before, 3) != 3) return 1;
    struct peaks peak = {0};
    uint64_t start = clock_gettime_nsec_np(CLOCK_MONOTONIC);
    pid_t pid = launch(argv + 2);
    if (pid < 0) {
        perror("spawn performance launcher");
        return 1;
    }
    int queue = kqueue();
    if (queue < 0 || monitor(queue, pid, &peak)) {
        perror("sample performance launcher");
        if (queue >= 0) close(queue);
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        return 1;
    }
    uint64_t elapsed = clock_gettime_nsec_np(CLOCK_MONOTONIC) - start;
    close(queue);
    int status;
    if (waitpid(pid, &status, 0) < 0) {
        perror("waitpid");
        return 1;
    }
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    if (WEXITSTATUS(status)) return WEXITSTATUS(status);

    if (getloadavg(after, 3) != 3 || !elapsed || !peak.rss || !peak.threads || !peak.descriptors) {
        fprintf(stderr, "Incomplete macOS launcher resource observations\n");
        return 1;
    }
    FILE *out = fopen(argv[1], "wx");
    if (!out) {
        perror("create launcher metrics");
        return 1;
    }
    int n = fprintf(out, "{\"elapsedNanos\":%" PRIu64 ",\"peakRssBytes\":%" PRIu64 ",\"peakOsThreads\":%d,"
            "\"peakFds\":%d,\"samples\":%d,\"fdSamples\":%d,\"intervalMillis\":%d,"
            "\"loadAverageBefore\":[%f,%f,%f],\"loadAverageAfter\":[%f,%f,%f]}\n",
            elapsed, peak.rss, peak.threads, peak.descriptors, peak.samples, peak.samples, INTERVAL_MS,
            before[0], before[1], before[2], after[0], after[1], after[2]);
    return fclose(out) || n <= 0;
}
