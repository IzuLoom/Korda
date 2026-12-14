#define _GNU_SOURCE
#include "mxc.h"

#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#ifdef __APPLE__
#include "macos_metrics.h"
#include <CommonCrypto/CommonDigest.h>
typedef CC_SHA256_CTX stream_hash;
#else
#include <openssl/evp.h>
typedef EVP_MD_CTX *stream_hash;
#endif

enum { MAX_WIDTH = 64, BLOCK = 65536, CHUNK = 4096 };
static const int64_t second = INT64_C(1000000000);
static unsigned char sequence[BLOCK];
static typeof(mxc_spawn_json) *spawn;
static typeof(mxc_spawn_pty_json) *spawn_pty;
static typeof(mxc_sandbox_take_native_stdio) *take_stdio;
static typeof(mxc_sandbox_try_wait) *try_wait;
static typeof(mxc_sandbox_wait) *wait_terminal;
static typeof(mxc_sandbox_kill) *kill_sandbox;
static typeof(mxc_sandbox_free) *free_sandbox;
static typeof(mxc_native_pipe_close) *close_pipe;
static typeof(mxc_error_detail_free) *free_detail;
#ifdef __APPLE__
static pthread_mutex_t seatbelt_admission = PTHREAD_MUTEX_INITIALIZER;
#endif

struct spec {
    const char *request;
    const char *gate;
    const char *stdout_hash;
    const char *stderr_hash;
    int input, stdout_bytes, stderr_bytes, wire_bytes;
    int width, delay, round_trip, first_reply;
    bool pty;
};

struct wave {
    const struct spec *spec;
    pthread_mutex_t lock;
    pthread_cond_t changed;
    int started, handles, readers, fds, threads, pty_bridges;
    bool failed;
};

struct worker {
    struct wave *wave;
    int64_t elapsed;
};

struct pool {
    pthread_mutex_t lock;
    pthread_cond_t changed;
    struct wave *wave;
    struct worker completed[MAX_WIDTH];
    size_t generation, gathered;
    bool stopping;
};

struct pool_member {
    struct pool *pool;
    size_t slot;
};

/** Reads monotonic time for intervals and watchdogs. */
static int64_t now(void) {
    struct timespec stamp;
    if (clock_gettime(CLOCK_MONOTONIC, &stamp)) abort();
    return stamp.tv_sec * second + stamp.tv_nsec;
}

#ifndef __APPLE__
/** Opens a fixed /proc inventory and optionally counts the MXC terminal bridges. */
static int count(const char *path, int *bridges) {
    DIR *directory = opendir(path);
    if (!directory) return -1;
    int result = 0;
    struct dirent *entry;
    while ((entry = readdir(directory))) {
        if (entry->d_name[0] == '.') continue;
        result++;
        if (bridges) {
            char task[512], name[64];
            snprintf(task, sizeof(task), "%s/%s/comm", path, entry->d_name);
            FILE *file = fopen(task, "r");
            if (file) {
                if (fgets(name, sizeof(name), file) &&
                    (!strncmp(name, "mxc-pty-input-b", 15) || !strncmp(name, "mxc-pty-output-", 15))) (*bridges)++;
                fclose(file);
            }
        }
    }
    closedir(directory);
    return result;
}
#endif

/** Counts descriptors before spawning workers and after all handles have been released. */
static int descriptor_count(void) {
#ifdef __APPLE__
    return macos_fd_count(getpid());
#else
    return count("/proc/self/fd", NULL);
#endif
}

/** Records the operating system inventory while the whole cohort owns its native handles. */
static bool observe_admission(struct wave *wave) {
#ifdef __APPLE__
    uint64_t counts[5];
    if (macos_snapshot(counts)) return false;
    wave->fds = (int)counts[0];
    wave->threads = (int)counts[1];
    wave->pty_bridges = (int)counts[3];
#else
    wave->fds = descriptor_count();
    wave->threads = count("/proc/self/task", &wave->pty_bridges);
#endif
    return wave->fds >= 0 && wave->threads >= 0;
}

/** Prepares the two independent SHA-256 contexts outside the measured interval. */
static bool begin_hashes(stream_hash hashes[2]) {
#ifdef __APPLE__
    return CC_SHA256_Init(&hashes[0]) && CC_SHA256_Init(&hashes[1]);
#else
    hashes[0] = EVP_MD_CTX_new();
    hashes[1] = EVP_MD_CTX_new();
    return hashes[0] && hashes[1] && EVP_DigestInit_ex(hashes[0], EVP_sha256(), NULL) &&
        EVP_DigestInit_ex(hashes[1], EVP_sha256(), NULL);
#endif
}

/** Adds one bounded read to the corresponding stream digest. */
static bool hash_block(stream_hash *ctx, const unsigned char *data, size_t bytes) {
#ifdef __APPLE__
    return CC_SHA256_Update(ctx, data, (CC_LONG)bytes);
#else
    return EVP_DigestUpdate(*ctx, data, bytes);
#endif
}

/** Checks the expected byte stream hash after EOF. */
static bool hash_matches(stream_hash *ctx, const char *expected) {
    static const char hex[] = "0123456789abcdef";
#ifdef __APPLE__
    unsigned char digest[CC_SHA256_DIGEST_LENGTH];
    unsigned int length = sizeof(digest);
    if (!CC_SHA256_Final(digest, ctx)) return false;
#else
    unsigned char digest[EVP_MAX_MD_SIZE];
    unsigned int length = 0;
    if (!EVP_DigestFinal_ex(*ctx, digest, &length) || length != 32) return false;
#endif
    for (unsigned int i = 0; i < length; i++) {
        if (expected[2 * i] != hex[digest[i] >> 4] || expected[2 * i + 1] != hex[digest[i] & 15]) return false;
    }
    return true;
}

/** Waits until the monotonic deadline on hosts with either relative or absolute condition waits. */
static int wait_for_wave(struct wave *wave, const struct timespec *deadline) {
#ifdef __APPLE__
    int64_t remaining = deadline->tv_sec * second + deadline->tv_nsec - now();
    if (remaining <= 0) return ETIMEDOUT;
    struct timespec interval = {remaining / second, remaining % second};
    return pthread_cond_timedwait_relative_np(&wave->changed, &wave->lock, &interval);
#else
    return pthread_cond_timedwait(&wave->changed, &wave->lock, deadline);
#endif
}

/** Waits for all cohort members through a bounded preparation phase. */
static bool meet(struct wave *wave, int *phase) {
    struct timespec deadline;
    pthread_mutex_lock(&wave->lock);
    if (clock_gettime(CLOCK_MONOTONIC, &deadline)) abort();
    deadline.tv_sec += 60;
    if (++*phase == wave->spec->width) {
        if (phase == &wave->handles && !observe_admission(wave)) wave->failed = true;
        if (phase == &wave->readers && wave->spec->gate) {
            int gate = open(wave->spec->gate, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0666);
            if (gate < 0 || close(gate)) wave->failed = true;
        }
        pthread_cond_broadcast(&wave->changed);
    }
    while (*phase < wave->spec->width && !wave->failed) {
        if (wait_for_wave(wave, &deadline)) {
            wave->failed = true;
            pthread_cond_broadcast(&wave->changed);
        }
    }
    bool ready = !wave->failed;
    pthread_mutex_unlock(&wave->lock);
    return ready;
}

/** Releases a transferred pipe exactly once. */
static void release(struct pollfd *pipe) {
    if (pipe->fd >= 0) close_pipe(pipe->fd);
    pipe->fd = -1;
}

/** Turns an independent set of owned descriptors into a poll set. */
static bool configure(struct MxcNativeStdio stdio, struct pollfd *pipes, bool pty) {
    ptrdiff_t raw[] = {stdio.stdin_handle, stdio.stdout_handle, stdio.stderr_handle};
    bool valid = !pty || raw[2] == -1;
    for (int i = 0; i < 3; i++) {
        if (raw[i] == -1) continue;
        if (raw[i] < 0 || raw[i] > INT_MAX ||
            (i && raw[i] == raw[0]) || (i == 2 && raw[i] == raw[1])) {
            valid = false;
            continue;
        }
        pipes[i].fd = (int)raw[i];
        int flags = fcntl(pipes[i].fd, F_GETFL);
        if (flags < 0 || fcntl(pipes[i].fd, F_SETFL, flags | O_NONBLOCK)) valid = false;
    }
    return valid;
}

/** Creates and observes one sandbox with the published C ABI. */
static void *measure(void *argument) {
    struct worker *worker = argument;
    struct wave *wave = worker->wave;
    const struct spec *spec = wave->spec;
    struct MxcSandbox *handle = NULL;
    struct MxcErrorDetail detail = {0};
    struct MxcNativeStdio stdio = {-1, -1, -1};
    struct pollfd pipes[] = {{-1, POLLOUT, 0}, {-1, POLLIN, 0}, {-1, POLLIN, 0}};
    stream_hash hashes[2];
    unsigned char buffer[BLOCK];
    int amounts[3] = {0};
    int32_t running = 1, exit_code = -1, timed_out = 0;
    bool success = false;
    const char *failure = "Native benchmark setup failed";

    if (!begin_hashes(hashes) || !meet(wave, &wave->started)) goto done;
    int64_t start = now();
#ifdef __APPLE__
    // Overlapping Seatbelt spawns can stall before returning the last handle.
    // Include admission in the timing and release the whole cohort together for transfer.
    if (spec->width > 1) pthread_mutex_lock(&seatbelt_admission);
#endif
    int32_t status = spec->pty ? spawn_pty(spec->request, 0, 24, 80, &handle, &detail)
                              : spawn(spec->request, 0, &handle, &detail);
#ifdef __APPLE__
    if (spec->width > 1) pthread_mutex_unlock(&seatbelt_admission);
#endif
    if (status || !handle) {
        if (detail.message_utf8) fprintf(stderr, "Native spawn status %d: %s\n", status, detail.message_utf8);
        goto done;
    }
    status = take_stdio(handle, &stdio);
    if (!configure(stdio, pipes, spec->pty) || status || !meet(wave, &wave->handles)) goto done;
#ifdef __APPLE__
    // Closing a Darwin PTY before the child enters raw mode can echo VEOF into its output.
    bool defer_input_close = spec->pty && !spec->input;
#else
    bool defer_input_close = false;
#endif
    if (!spec->input && !defer_input_close) release(&pipes[0]);
    if (!meet(wave, &wave->readers)) goto done;
    int64_t last = now(), first_delivery = 0, ready = last + spec->delay * INT64_C(1000000);
    failure = "Native benchmark workload transfer or terminal observation failed";
    while (running || pipes[0].fd >= 0 || pipes[1].fd >= 0 || pipes[2].fd >= 0) {
        int64_t time = now();
        if (spec->first_reply && first_delivery && amounts[1] < CHUNK &&
            time - first_delivery >= spec->first_reply * second) {
            fprintf(stderr, "PING_REPLY_REQUIRED_BEFORE_EOF delivered=%d replyBytes=%d afterDelivery=%lldns\n",
                    amounts[0], amounts[1], (long long)(time - first_delivery));
            goto done;
        }
        if (time - last > 60 * second) {
            failure = "Native benchmark made no verified IO progress within 60 seconds";
            goto done;
        }
        struct pollfd polled[3];
        memcpy(polled, pipes, sizeof(pipes));
        if (defer_input_close || (spec->round_trip && amounts[0] > amounts[1] && amounts[0] % CHUNK == 0))
            polled[0].fd = -1;
        if (time < ready) polled[1].fd = polled[2].fd = -1;
        int selected = poll(polled, 3, 20);
        if (selected < 0) {
            if (errno == EINTR) continue;
            goto done;
        }
        for (int i = 0; i < 3; i++) {
            if (!polled[i].revents) continue;
            ssize_t bytes;
            if (!i) {
                int offset = amounts[0] % BLOCK;
                int n = spec->input - amounts[0];
                if (n > BLOCK - offset) n = BLOCK - offset;
                if (spec->round_trip && n > CHUNK - amounts[0] % CHUNK) n = CHUNK - amounts[0] % CHUNK;
                bytes = write(pipes[i].fd, sequence + offset, n);
            } else {
                bytes = read(pipes[i].fd, buffer, sizeof(buffer));
                if (bytes > 0 && !hash_block(&hashes[i - 1], buffer, bytes)) goto done;
                // Linux PTYs can report EIO when their last slave endpoint closes.
                if (spec->pty && i == 1 && bytes < 0 && errno == EIO && amounts[i] == spec->wire_bytes) bytes = 0;
            }
            if (bytes < 0) {
                if (errno == EAGAIN || errno == EINTR) continue;
                goto done;
            }
            last = now();
            amounts[i] += bytes;
            if (i == 0 && amounts[0] >= CHUNK && !first_delivery) first_delivery = last;
            if (defer_input_close && i == 1 && !bytes) release(&pipes[0]);
            if (!bytes || (!i && amounts[0] == spec->input)) release(&pipes[i]);
        }
        if (running && try_wait(handle, &exit_code, &running, &timed_out)) goto done;
#ifdef __APPLE__
        // Once every endpoint is released, only the bounded Seatbelt wait can observe exit.
        // Polling three absent descriptors would add a full timeout when EOF wins the race.
        if (pipes[0].fd < 0 && pipes[1].fd < 0 && pipes[2].fd < 0) break;
#endif
    }
    int wait_status = wait_terminal(handle, &exit_code, &timed_out);
    if (!wait_status) running = 0;
    if (wait_status || exit_code || timed_out ||
        amounts[0] != spec->input || amounts[1] != spec->wire_bytes || amounts[2] != spec->stderr_bytes ||
        !hash_matches(&hashes[0], spec->stdout_hash) || !hash_matches(&hashes[1], spec->stderr_hash)) {
        fprintf(stderr, "Native C ABI exit=%d timeout=%d input=%d output=%d error=%d\n",
                exit_code, timed_out, amounts[0], amounts[1], amounts[2]);
        goto done;
    }
    success = true;
done:
    free_detail(&detail);
    for (int i = 0; i < 3; i++) release(&pipes[i]);
#ifndef __APPLE__
    for (int i = 0; i < 2; i++) EVP_MD_CTX_free(hashes[i]);
#endif
    if (handle) {
        if (!success && running) (void)kill_sandbox(handle);
        free_sandbox(handle);
    }
    if (success) worker->elapsed = now() - start;
    else {
        fprintf(stderr, "%s\n", failure);
        pthread_mutex_lock(&wave->lock);
        wave->failed = true;
        pthread_cond_broadcast(&wave->changed);
        pthread_mutex_unlock(&wave->lock);
    }
    return NULL;
}

/** Reuses one thread across waves so thread startup stays outside measurements. */
static void *serve(void *argument) {
    const struct pool_member *member = argument;
    struct pool *pool = member->pool;
    size_t last = 0;
    pthread_mutex_lock(&pool->lock);
    for (;;) {
        while (!pool->stopping && last == pool->generation) pthread_cond_wait(&pool->changed, &pool->lock);
        if (pool->stopping) break;
        last = pool->generation;
        struct worker worker = {.wave = pool->wave};
        pthread_mutex_unlock(&pool->lock);
        measure(&worker);
        pthread_mutex_lock(&pool->lock);
        pool->completed[member->slot] = worker;
        pool->gathered++;
        pthread_cond_broadcast(&pool->changed);
    }
    pthread_mutex_unlock(&pool->lock);
    return NULL;
}

/** Parses the trusted driver's bounded integers without permitting truncation. */
static int number(const char *argument, int maximum) {
    char *end = NULL;
    long value = strtol(argument, &end, 10);
    if (!argument[0] || *end || value < 0 || value > maximum) exit(2);
    return (int)value;
}

/** Loads one complete UTF-8 request emitted by the JVM probe. */
static char *load_request(const char *path) {
    FILE *file = fopen(path, "rb");
    if (!file || fseek(file, 0, SEEK_END)) exit(2);
    long n = ftell(file);
    if (n <= 0 || n > 1048576 || fseek(file, 0, SEEK_SET)) exit(2);
    char *text = calloc((size_t)n + 1, 1);
    if (!text || fread(text, 1, (size_t)n, file) != (size_t)n || fclose(file) || strlen(text) != (size_t)n) exit(2);
    return text;
}

/** Reports the host pipe capacity used to choose delayed PTY payloads. */
static int pipe_capacity(void) {
    int endpoints[2];
    if (pipe(endpoints)) return 1;
#ifdef __APPLE__
    // Darwin grows pipes dynamically. Measure a fresh pipe up to the first blocked write.
    if (fcntl(endpoints[1], F_SETFL, O_NONBLOCK)) return 1;
    int capacity = 0;
    for (;;) {
        ssize_t n = write(endpoints[1], sequence, sizeof(sequence));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0 && errno == EAGAIN) break;
        if (n <= 0 || n > INT_MAX - capacity) return 1;
        capacity += (int)n;
    }
#else
    int capacity = fcntl(endpoints[0], F_GETPIPE_SZ);
#endif
    close(endpoints[0]);
    close(endpoints[1]);
    if (capacity <= 0) return 1;
    printf("%d\n", capacity);
    return 0;
}

/** Executes each verified wave with an independently loaded native runtime. */
int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "--pipe-capacity")) return pipe_capacity();
    if (argc != 17) return 2;
    if (strlen(argv[13]) != 64 || strlen(argv[14]) != 64 || strlen(argv[15]) != 64) return 2;
    size_t width = (size_t)number(argv[4], MAX_WIDTH);
    if (!width) return 2;
    struct spec spec = {
        load_request(argv[2]), argv[16][0] ? argv[16] : NULL, argv[13], argv[14],
        number(argv[7], INT_MAX), number(argv[8], INT_MAX), number(argv[9], INT_MAX),
        number(argv[10], INT_MAX), (int)width, number(argv[11], 1500),
        number(argv[12], 1), number(argv[3], 5), number(argv[6], 1) != 0
    };
    int warmups = number(argv[5], 10000);
    /* The launcher's environment carries the count separately from request bytes. */
    const char *count_text = getenv("MXC_PERF_ITERATIONS");
    int iterations = count_text ? number(count_text, 10000) : 0;
    if (!iterations) return 2;
    for (unsigned int i = 0; i < BLOCK; i++) sequence[i] = (unsigned char)i;
    signal(SIGPIPE, SIG_IGN);
    int64_t opened = now();
    void *library = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
    if (!library) {
        fprintf(stderr, "%s\n", dlerror());
        return 1;
    }
#define LOAD(member, symbol) do { member = (typeof(member))dlsym(library, #symbol); if (!member) return 1; } while (0)
    typeof(mxc_version) *version;
    LOAD(version, mxc_version);
    LOAD(spawn, mxc_spawn_json);
    LOAD(spawn_pty, mxc_spawn_pty_json);
    LOAD(take_stdio, mxc_sandbox_take_native_stdio);
    LOAD(try_wait, mxc_sandbox_try_wait);
    LOAD(wait_terminal, mxc_sandbox_wait);
    LOAD(kill_sandbox, mxc_sandbox_kill);
    LOAD(free_sandbox, mxc_sandbox_free);
    LOAD(close_pipe, mxc_native_pipe_close);
    LOAD(free_detail, mxc_error_detail_free);
#undef LOAD
    const char *expected_version = getenv("MXC_PERF_NATIVE_VERSION");
    if (!version() || !expected_version || strcmp(version(), expected_version)) return 1;
    opened = now() - opened;
    int baseline = descriptor_count();
    if (baseline < 0) return 1;
    struct pool pool = {.lock = PTHREAD_MUTEX_INITIALIZER, .changed = PTHREAD_COND_INITIALIZER};
    struct pool_member members[MAX_WIDTH];
    pthread_t threads[MAX_WIDTH];
    size_t created = 0;
    int outcome = 0;
    for (; created < width; created++) {
        members[created] = (struct pool_member){.pool = &pool, .slot = created};
        if (pthread_create(&threads[created], NULL, serve, &members[created])) {
            outcome = 1;
            break;
        }
    }
    for (int iteration = -warmups; iteration < iterations; iteration++) {
        if (outcome) break;
        if (spec.gate && access(spec.gate, F_OK) == 0) {
            fprintf(stderr, "Concurrent workload gate already exists\n");
            outcome = 1;
            break;
        }
        struct wave wave = {.spec = &spec, .lock = PTHREAD_MUTEX_INITIALIZER};
        pthread_condattr_t clock;
        pthread_condattr_init(&clock);
#ifndef __APPLE__
        pthread_condattr_setclock(&clock, CLOCK_MONOTONIC);
#endif
        pthread_cond_init(&wave.changed, &clock);
        pthread_condattr_destroy(&clock);
        int64_t started = now();
        pthread_mutex_lock(&pool.lock);
        pool.wave = &wave;
        pool.gathered = 0;
        pool.generation++;
        pthread_cond_broadcast(&pool.changed);
        while (pool.gathered < width) pthread_cond_wait(&pool.changed, &pool.lock);
        pthread_mutex_unlock(&pool.lock);
        if (spec.gate && unlink(spec.gate) && errno != ENOENT) outcome = 1;
        pthread_cond_destroy(&wave.changed);
        pthread_mutex_destroy(&wave.lock);
        if (wave.failed || outcome) {
            outcome = 1;
            break;
        }
        if (iteration < 0) puts("VERIFIED_WARMUP");
        else {
            printf("SAMPLE {\"latencyNanos\":%lld,\"childrenNanos\":[", (long long)(now() - started));
            for (size_t i = 0; i < width; i++) printf("%s%lld", i ? "," : "", (long long)pool.completed[i].elapsed);
            printf("],\"bytes\":%lld,\"wireBytes\":%lld,\"openNanos\":%lld,\"requestSha256\":\"%s\","
                   "\"atAdmission\":{\"liveHandles\":%d,\"readyReaders\":%d,\"fds\":%d,\"osThreads\":%d,\"ptyBridges\":%d}}\n",
                   (long long)width * (spec.input + spec.stdout_bytes + spec.stderr_bytes),
                   (long long)width * (spec.input + spec.wire_bytes + spec.stderr_bytes),
                   (long long)opened, argv[15], wave.handles, wave.readers, wave.fds, wave.threads, wave.pty_bridges);
        }
        fflush(stdout);
    }
    pthread_mutex_lock(&pool.lock);
    pool.stopping = true;
    pthread_cond_broadcast(&pool.changed);
    pthread_mutex_unlock(&pool.lock);
    for (size_t i = 0; i < created; i++) pthread_join(threads[i], NULL);
    pthread_cond_destroy(&pool.changed);
    pthread_mutex_destroy(&pool.lock);
    int after = descriptor_count();
    printf("QUIESCENT {\"before\":{\"fds\":%d},\"after\":{\"fds\":%d}}\n", baseline, after);
    free((void *)spec.request);
    dlclose(library);
    return outcome || after < 0 || after > baseline;
}
