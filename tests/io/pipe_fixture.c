/* Controlled POSIX mechanism fixture. It is not an MXC backend or security oracle. */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

struct fixture {
    pthread_t worker;
    int input, output, error;
    int mode, delay;
    size_t length;
    _Atomic int done;
};

static void pause_ms(int delay) {
    struct timespec value = { .tv_sec = delay / 1000, .tv_nsec = (delay % 1000) * 1000000L };
    while (nanosleep(&value, &value) != 0 && errno == EINTR) {}
}

static int write_all(int descriptor, const unsigned char *bytes, size_t size) {
    while (size) {
        ssize_t count = write(descriptor, bytes, size);
        if (count > 0) { bytes += count; size -= (size_t)count; }
        else if (count < 0 && errno == EINTR) continue;
        else return -1;
    }
    return 0;
}

static void *work(void *value) {
    struct fixture *fixture = value;
    sigset_t blocked;
    sigemptyset(&blocked); sigaddset(&blocked, SIGPIPE);
    pthread_sigmask(SIG_BLOCK, &blocked, NULL);
    unsigned char bytes[4096];
    if (fixture->mode == 0) {
        for (;;) {
            ssize_t count = read(fixture->input, bytes, sizeof(bytes));
            if (count < 0 && errno == EINTR) continue;
            if (count <= 0) break;
            if (write_all(fixture->output, bytes, (size_t)count) || write_all(fixture->error, bytes, (size_t)count)) break;
            if (fixture->delay) pause_ms(fixture->delay);
        }
    } else if (fixture->mode == 1 || fixture->mode == 3 || fixture->mode == 5) {
        close(fixture->input); fixture->input = -1;
        for (size_t position = 0; position < fixture->length;) {
            size_t count = fixture->length - position;
            if (count > sizeof(bytes)) count = sizeof(bytes);
            for (size_t index = 0; index < count; index++) bytes[index] = (unsigned char)((position + index) % 256);
            if (write_all(fixture->output, bytes, count)) break;
            if (fixture->mode != 5 && write_all(fixture->error, bytes, count)) break;
            position += count;
            if (fixture->delay) pause_ms(fixture->delay);
        }
    } else if (fixture->mode == 2) {
        close(fixture->input); fixture->input = -1;
        pause_ms(fixture->delay);
    } else if (fixture->mode == 4) {
        pause_ms(fixture->delay);
    }
    atomic_store_explicit(&fixture->done, 1, memory_order_release);
    if (fixture->mode == 3) pause_ms(750); /* A descendant-like inherited output hold. */
    if (fixture->input >= 0) close(fixture->input);
    close(fixture->output); close(fixture->error);
    return NULL;
}

void *fixture_open(int mode, uint64_t length, int delay, int64_t out[3]) {
    int input[2] = {-1,-1}, output[2] = {-1,-1}, error[2] = {-1,-1};
    out[0] = out[1] = out[2] = -1;
    struct fixture *fixture = calloc(1, sizeof(*fixture));
    if (!fixture) return NULL;
    if (pipe2(input, O_CLOEXEC) || pipe2(output, O_CLOEXEC) || pipe2(error, O_CLOEXEC)) goto failed;
    fixture->input = input[0]; fixture->output = output[1]; fixture->error = error[1];
    fixture->mode = mode; fixture->length = length; fixture->delay = delay;
    if (pthread_create(&fixture->worker, NULL, work, fixture) != 0) goto failed;
    out[0] = input[1]; out[1] = output[0]; out[2] = error[0];
    return fixture;
failed:
    for (int index = 0; index < 2; index++) {
        if (input[index] >= 0) close(input[index]);
        if (output[index] >= 0) close(output[index]);
        if (error[index] >= 0) close(error[index]);
    }
    free(fixture);
    return NULL;
}

int fixture_done(void *value) {
    struct fixture *fixture = value;
    return atomic_load_explicit(&fixture->done, memory_order_acquire);
}

void fixture_destroy(void *value) {
    struct fixture *fixture = value;
    pthread_join(fixture->worker, NULL);
    free(fixture);
}

int fixture_fd_open(int descriptor) { return fcntl(descriptor, F_GETFD) != -1 || errno != EBADF; }
int fixture_duplicate(int descriptor) {
    int temporary = open("/dev/null", O_RDONLY | O_CLOEXEC);
    if (temporary < 0) return -1;
    if (temporary == descriptor) return temporary;
    int result = dup3(temporary, descriptor, O_CLOEXEC);
    close(temporary);
    return result;
}

int fixture_close(int descriptor) { return close(descriptor); }

int fixture_clear_cloexec(int descriptor) {
    int flags = fcntl(descriptor, F_GETFD);
    return flags < 0 ? -1 : fcntl(descriptor, F_SETFD, flags & ~FD_CLOEXEC);
}

int fixture_has_cloexec(int descriptor) {
    int flags = fcntl(descriptor, F_GETFD);
    return flags < 0 ? -1 : (flags & FD_CLOEXEC) != 0;
}

int fixture_save_stdin(void) {
    int flags = fcntl(STDIN_FILENO, F_GETFD);
    if (flags < 0) {
        if (errno != EBADF) return -1;
        // Reserve the absent descriptor while fixture_open creates its private pipes.
        int placeholder = open("/dev/null", O_RDONLY | O_CLOEXEC);
        if (placeholder == STDIN_FILENO) return -2;
        if (placeholder >= 0) close(placeholder);
        return -1;
    }
    return fcntl(STDIN_FILENO, (flags & FD_CLOEXEC) ? F_DUPFD_CLOEXEC : F_DUPFD, 3);
}

int fixture_restore_stdin(int saved) {
    if (saved == -2) return close(STDIN_FILENO) == 0 || errno == EBADF ? 0 : -1;
    int flags = fcntl(saved, F_GETFD);
    int restored = flags < 0 ? -1 : dup3(saved, STDIN_FILENO, (flags & FD_CLOEXEC) ? O_CLOEXEC : 0);
    int closed = close(saved);
    return restored == STDIN_FILENO && closed == 0 ? 0 : -1;
}

int fixture_move_to_zero(int descriptor) {
    if (descriptor == STDIN_FILENO) return STDIN_FILENO;
    int result = dup3(descriptor, STDIN_FILENO, O_CLOEXEC);
    if (result >= 0) close(descriptor);
    return result;
}

int fixture_sigpipe_pending(void) {
    sigset_t pending;
    if (sigpending(&pending)) return -1;
    return sigismember(&pending, SIGPIPE);
}

int fixture_raise_sigpipe(void) { return pthread_kill(pthread_self(), SIGPIPE); }

int fixture_drain_sigpipe(void) {
    sigset_t signals;
    struct timespec zero = {0,0};
    sigemptyset(&signals); sigaddset(&signals, SIGPIPE);
    return sigtimedwait(&signals, NULL, &zero);
}
