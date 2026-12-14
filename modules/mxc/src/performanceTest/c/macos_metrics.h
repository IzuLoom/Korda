#ifndef KORDA_MACOS_METRICS_H
#define KORDA_MACOS_METRICS_H

#include <errno.h>
#include <libproc.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

/** Counts open descriptors without opening one for the measurement. Rejects truncated inventories. */
static inline int macos_fd_count(pid_t pid) {
    struct proc_fdinfo fds[4096];
    int bytes = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, fds, sizeof(fds));
    if (bytes <= 0) return -1;
    if (bytes == sizeof(fds)) {
        errno = EOVERFLOW;
        return -1;
    }
    return bytes / sizeof(*fds);
}

/** Reports descriptors, OS threads, MXC owners, PTY bridges and resident bytes for this process. */
static inline int macos_snapshot(uint64_t counts[5]) {
    pid_t pid = getpid();
    int fds = macos_fd_count(pid);
    struct proc_taskinfo task;
    if (fds < 0 || proc_pidinfo(pid, PROC_PIDTASKINFO, 0, &task, sizeof(task)) != sizeof(task)) return -1;
    uint64_t ids[1024];
    int bytes = proc_pidinfo(pid, PROC_PIDLISTTHREADS, 0, ids, sizeof(ids));
    if (bytes <= 0 || bytes == sizeof(ids)) return -1;
    size_t threads = bytes / sizeof(*ids);
    int owners = 0, bridges = 0;
    for (size_t i = 0; i < threads; ++i) {
        struct proc_threadinfo thread;
        if (proc_pidinfo(pid, PROC_PIDTHREADINFO, ids[i], &thread, sizeof(thread)) != sizeof(thread)) {
            if (errno == ESRCH) continue; /* An enumerated thread exited before the name lookup. */
            return -1;
        }
        const char *name = thread.pth_name;
        // HotSpot prefixes the native names of Java platform threads on macOS.
        if (!strncmp(name, "Java: ", 6)) name += 6;
        if (!strcmp(name, "mxc-io") || !strcmp(name, "mxc-control")) owners++;
        if (!strcmp(name, "mxc-pty-input-bridge") || !strcmp(name, "mxc-pty-output-bridge")) bridges++;
    }
    counts[0] = fds;
    counts[1] = threads;
    counts[2] = owners;
    counts[3] = bridges;
    counts[4] = task.pti_resident_size;
    return 0;
}

#endif
