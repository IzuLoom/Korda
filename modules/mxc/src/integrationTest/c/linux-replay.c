#define _GNU_SOURCE

#include "mxc.h"
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <linux/netlink.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

/** Milliseconds on a monotonic clock for drain and fixture deadlines. */
static int64_t now_ms(void) {
    struct timespec now = {0};
    if (clock_gettime(CLOCK_MONOTONIC, &now)) abort();
    return now.tv_sec * INT64_C(1000) + now.tv_nsec / 1000000;
}

/** Read the actual fixture bytes, with an additional JSON string terminator. */
static unsigned char *read_fixture(const char *path, size_t *size) {
    FILE *input = fopen(path, "rb");
    if (!input || fseek(input, 0, SEEK_END)) abort();
    long length = ftell(input);
    if (length < 0 || length > 16 * 1024 * 1024 || fseek(input, 0, SEEK_SET)) abort();
    unsigned char *data = calloc((size_t) length + 1, 1);
    if (!data || fread(data, 1, (size_t) length, input) != (size_t) length || fclose(input)) abort();
    *size = (size_t) length;
    return data;
}

/** Close and invalidate the file descriptor owned by the direct native probe. */
static void release(struct pollfd *descriptor) {
    if (descriptor->fd >= 0) mxc_native_pipe_close(descriptor->fd);
    descriptor->fd = -1;
}

/** Observe whether the operating system permits the route netlink operation. */
static int netlink(void) {
    int fd = socket(AF_NETLINK, SOCK_RAW, NETLINK_ROUTE);
    if (fd < 0) {
        printf("NETLINK_ERRNO %d\n", errno);
        return 0;
    }
    if (close(fd)) return 1;
    puts("NETLINK_AVAILABLE");
    return 0;
}

/** Read the kernel pipe size used by the fixture for oversized transfers. */
static int pipe_capacity(void) {
    int fds[2];
    if (pipe(fds)) return 1;
    int capacity = fcntl(fds[0], F_GETPIPE_SZ);
    if (close(fds[0]) || close(fds[1]) || capacity < 1) return 1;
    printf("%d\n", capacity);
    return 0;
}

/** Replay one lifecycle request without calling the Java binding. */
static int lifecycle(const char *path, bool dry_run) {
    size_t length;
    char *request = (char *) read_fixture(path, &length);
    MxcStateAwareResult result = {0};
    int status = mxc_run_state_aware_json(request, dry_run, 0, &result);
    if (status != result.status) abort();
    printf("LIFECYCLE %d\n", status);
    mxc_state_aware_result_free(&result);
    free(request);
    return 0;
}

/** Test whether a captured prefix contains a complete initial PTY dimensions line. */
static bool initial_dimensions(const unsigned char *prefix, size_t size) {
    const char *choices[] = {"24 80\n", "24 80\r\n", "24 80\r\r\n"};
    for (size_t i = 0; i < sizeof(choices) / sizeof(choices[0]); ++i) {
        size_t length = strlen(choices[i]);
        if (size >= length && !memcmp(prefix, choices[i], length)) return true;
    }
    return false;
}

/** Replay a captured request on the exact library loaded by the SDK test. */
static int replay(char **args) {
    size_t request_size, input_size;
    char *request = (char *) read_fixture(args[0], &request_size);
    unsigned char *input = read_fixture(args[2], &input_size);
    int read_delay = atoi(args[5]), rows = atoi(args[6]), columns = atoi(args[7]);
    const char *wait_prefix = args[8];
    const char *markers[] = {args[9], args[10]};
    bool terminate = markers[0][0] && markers[1][0];
    bool pty = !strcmp(args[1], "pty"), inherited = !strcmp(args[1], "inherited");
    bool terminal = false, killed = false, resized = false;
    size_t delivered = 0, prefix_sizes[2] = {0, 0};
    unsigned char prefixes[2][256];
    int32_t exit_code = 0, expired = 0, running = 1;
    MxcSandbox *handle = NULL;
    MxcErrorDetail error = {0};
    struct pollfd channels[] = {{-1, POLLOUT, 0}, {-1, POLLIN, 0}, {-1, POLLIN, 0}};
    const char *descriptor = getenv("KORDA_CONTROL_DESCRIPTOR");
    if (descriptor) {
        int flags = fcntl(9, F_GETFD);
        if (flags < 0 || (strcmp(descriptor, "inherit") && strcmp(descriptor, "close-on-exec"))) abort();
        int updated = !strcmp(descriptor, "close-on-exec") ? flags | FD_CLOEXEC : flags & ~FD_CLOEXEC;
        if (fcntl(9, F_SETFD, updated) < 0) abort();
    }
    FILE *captures[] = {fopen(args[3], "wb"), fopen(args[4], "wb")};
    if (!captures[0] || !captures[1]) abort();
    int status = pty ? mxc_spawn_pty_json(request, 0, 24, 80, &handle, &error) :
        inherited ? mxc_spawn_extended_json(request, 0, 1, &handle, &error) :
        mxc_spawn_json(request, 0, &handle, &error);
    if (status) {
        printf("NATIVE_STATUS %d\n", status);
        if (error.message_utf8) fprintf(stderr, "%s\n", error.message_utf8);
        goto finish;
    }
    if (!handle) abort();
    if (!inherited) {
        MxcNativeStdio stdio = {-1, -1, -1};
        if (mxc_sandbox_take_native_stdio(handle, &stdio)) abort();
        ptrdiff_t fds[] = {stdio.stdin_handle, stdio.stdout_handle, stdio.stderr_handle};
        for (size_t i = 0; i < 3; ++i) {
            if (fds[i] < -1 || fds[i] > INT_MAX) abort();
            if (fds[i] >= 0) {
                for (size_t earlier = 0; earlier < i; ++earlier) if (fds[earlier] == fds[i]) abort();
                if (fcntl((int) fds[i], F_SETFL, O_NONBLOCK)) abort();
            }
            channels[i].fd = (int) fds[i];
        }
        if (pty && channels[2].fd != -1) abort();
    }
    if (!input_size) release(&channels[0]);
    int64_t start = now_ms();
    while (!terminal || channels[0].fd >= 0 || channels[1].fd >= 0 || channels[2].fd >= 0) {
        if (now_ms() - start > 45000) {
            fprintf(stderr, "C ABI playback exceeded its explicit deadline\n");
            goto failure;
        }
        if (terminate && !killed && !terminal && prefix_sizes[0] >= strlen(markers[0])
                && prefix_sizes[1] >= strlen(markers[1])
                && !memcmp(prefixes[0], markers[0], strlen(markers[0]))
                && !memcmp(prefixes[1], markers[1], strlen(markers[1]))) {
            if (mxc_sandbox_kill(handle)) goto failure;
            killed = true;
        }
        if (poll(channels, 3, 20) < 0 && errno != EINTR) goto failure;
        if (channels[0].fd >= 0 && channels[0].revents && (!rows || resized) &&
                (!*wait_prefix || (prefix_sizes[0] >= strlen(wait_prefix) &&
                                      !memcmp(prefixes[0], wait_prefix, strlen(wait_prefix))))) {
            ssize_t count = write(channels[0].fd, input + delivered, input_size - delivered);
            if (count > 0) delivered += (size_t) count;
            if (count < 0 && errno != EINTR && errno != EAGAIN) goto failure;
            if (delivered == input_size) release(&channels[0]);
        }
        for (size_t i = 1; i <= 2; ++i) {
            if (channels[i].fd < 0 || !channels[i].revents || now_ms() - start < read_delay) continue;
            unsigned char buffer[65536];
            ssize_t count = read(channels[i].fd, buffer, sizeof(buffer));
            if (count == 0) release(&channels[i]);
            if (count < 0 && errno != EINTR && errno != EAGAIN) goto failure;
            if (count <= 0) continue;
            if (fwrite(buffer, 1, (size_t) count, captures[i - 1]) != (size_t) count) goto failure;
            size_t used = prefix_sizes[i - 1], head = sizeof(prefixes[0]) - used;
            if (head > (size_t) count) head = (size_t) count;
            memcpy(prefixes[i - 1] + used, buffer, head);
            prefix_sizes[i - 1] += head;
            if (i == 1 && rows && !resized && initial_dimensions(prefixes[0], prefix_sizes[0])) {
                if (mxc_sandbox_pty_resize(handle, (uint16_t) rows, (uint16_t) columns)) goto failure;
                resized = true;
            }
        }
        if (!terminal) {
            int32_t result = mxc_sandbox_try_wait(handle, &exit_code, &running, &expired);
            if (result == 12) {
                printf("RUNTIME_STATUS %d poll\n", result);
                goto finish;
            }
            if (result) goto failure;
            terminal = !running;
        }
    }
    if ((terminate && !killed) || (rows && !resized)) goto failure;
    int32_t result = mxc_sandbox_wait(handle, &exit_code, &expired);
    if (result == 12) {
        printf("RUNTIME_STATUS %d finalization\n", result);
        goto finish;
    }
    if (result) goto failure;
    puts("NATIVE_STATUS 0");
    printf("RESULT %d %d %zu\n", exit_code, expired, delivered);
    goto finish;

failure:
    status = -1;
    fprintf(stderr, "Native fixture could not complete the requested C ABI playback\n");
finish:
    for (size_t i = 0; i < 3; ++i) release(&channels[i]);
    if (handle) {
        if (!terminal) mxc_sandbox_kill(handle);
        mxc_sandbox_free(handle);
    }
    mxc_error_detail_free(&error);
    if (fclose(captures[0]) || fclose(captures[1])) abort();
    free(request);
    free(input);
    return status < 0 ? 1 : 0;
}

/** Dispatch the independent control operations against a fixed matching runtime. */
int main(int argc, char **argv) {
    if (signal(SIGPIPE, SIG_IGN) == SIG_ERR) return 2;
    if (argc == 2 && !strcmp(argv[1], "version")) {
        const char *version = mxc_version();
        if (!version) return 1;
        puts(version);
        return 0;
    }
    if (argc == 2 && !strcmp(argv[1], "netlink")) return netlink();
    if (argc == 2 && !strcmp(argv[1], "pipe-capacity")) return pipe_capacity();
    if (argc == 4 && !strcmp(argv[1], "lifecycle")) return lifecycle(argv[2], atoi(argv[3]) != 0);
    if (argc == 13 && !strcmp(argv[1], "replay")) return replay(argv + 2);
    fputs("Expected netlink, lifecycle or replay\n", stderr);
    return 2;
}
