/* Deterministic child workload. It is executed inside the genuine selected backend. */
#define _DEFAULT_SOURCE
#define _POSIX_C_SOURCE 200809L
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

/** Sleeps for the requested interval, resuming if a signal interrupts the sleep. */
static void pause_ms(unsigned long milliseconds) {
    struct timespec delay = {(time_t)(milliseconds / 1000), (long)(milliseconds % 1000) * 1000000};
    while (nanosleep(&delay, &delay) && errno == EINTR) {}
}
/** Writes every requested byte while tolerating signals and partial writes. */
static int send_all(int fd, const unsigned char *bytes, size_t length) {
    while (length) {
        ssize_t count = write(fd, bytes, length);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return 10;
        bytes += count; length -= (size_t)count;
    }
    return 0;
}
struct output { int descriptor; uint64_t length; int failure; };
/** Emits the deterministic byte sequence on the assigned descriptor and records failure. */
static void *emit(void *pointer) {
    struct output *output = pointer;
    unsigned char bytes[16384];
    for (size_t i = 0; i < sizeof(bytes); i++) bytes[i] = (unsigned char)i;
    for (uint64_t position = 0; position < output->length;) {
        size_t count = output->length - position > sizeof(bytes) ? sizeof(bytes) : (size_t)(output->length - position);
        if ((output->failure = send_all(output->descriptor, bytes, count))) break;
        position += count;
    }
    return NULL;
}
/** Verifies a deterministic input sequence and optionally echoes each chunk before EOF. */
static int receive(uint64_t expected, int echo) {
    unsigned char bytes[16384];
    uint64_t position = 0;
    for (;;) {
        ssize_t count = read(STDIN_FILENO, bytes, sizeof(bytes));
        if (count < 0 && errno == EINTR) continue;
        if (count < 0) return 11;
        if (!count) break;
        for (ssize_t i = 0; i < count; i++) if (bytes[i] != (unsigned char)(position + (uint64_t)i)) return 12;
        position += (uint64_t)count;
        if (echo && send_all(STDOUT_FILENO, bytes, (size_t)count)) return 13;
    }
    return position == expected ? 0 : 14;
}
/** Configures the fixture's terminal for immediate binary input. */
static int raw_terminal(void) {
    struct termios attributes;
    if (tcgetattr(STDIN_FILENO, &attributes)) return 15;
    cfmakeraw(&attributes);
    return tcsetattr(STDIN_FILENO, TCSANOW, &attributes) ? 16 : 0;
}
/** Dispatches the process behavior selected by one parity case. */
int main(int argc, char **argv) {
    if (argc < 2) return 2;
    if (!strcmp(argv[1], "cohort")) {
        if (argc < 3) return 2;
        /* The benchmark releases this file in its private sandbox only after
           all real handles are admitted and every output consumer is ready. */
        while (access(".korda-c07-transfer", F_OK) != 0) {
            if (errno != ENOENT) return 30;
            pause_ms(2);
        }
        ++argv;
        --argc;
    }
    const char *mode = argv[1];
    uint64_t size = argc > 2 ? strtoull(argv[2], NULL, 10) : 0;
    if (!strcmp(mode, "empty")) return 0;
    if (!strcmp(mode, "termination-ready")) {
        static const unsigned char out[] = "termination stdout ready\n";
        static const unsigned char err[] = "termination stderr ready\n";
        if (send_all(STDERR_FILENO, err, sizeof(err) - 1) || send_all(STDOUT_FILENO, out, sizeof(out) - 1)) return 1;
        pause_ms((unsigned long)size);
        return 0;
    }
    if (!strcmp(mode, "ready-sleep")) {
        static const unsigned char ready[] = "workload started\n";
        if (send_all(STDOUT_FILENO, ready, sizeof(ready) - 1)) return 1;
        pause_ms((unsigned long)size);
        return 0;
    }
    if (!strcmp(mode, "sleep")) { pause_ms((unsigned long)size); return 0; }
    if (!strcmp(mode, "exit")) return (int)size;
    if (!strcmp(mode, "arguments")) {
        for (int i = 2; i < argc; i++) if (send_all(STDOUT_FILENO, (const unsigned char *)argv[i], strlen(argv[i]) + 1)) return 10;
        return 0;
    }
    if (!strcmp(mode, "ping")) return receive(size, 1);
    if (!strcmp(mode, "pty-size")) {
        struct winsize dimensions;
        if (!isatty(0) || !isatty(1) || ioctl(0, TIOCGWINSZ, &dimensions)) return 17;
        printf("%u %u\n", dimensions.ws_row, dimensions.ws_col); fflush(stdout);
        char input[16];
        if (read(0, input, sizeof(input)) <= 0 || ioctl(0, TIOCGWINSZ, &dimensions)) return 18;
        printf("%u %u\n", dimensions.ws_row, dimensions.ws_col);
        fputs("merged-stderr\n", stderr);
        return 0;
    }
    if (!strcmp(mode, "pty-canonical")) {
        char input[64]; ssize_t count = read(0, input, sizeof(input));
        if (count <= 0 || send_all(1, (unsigned char *)input, (size_t)count)) return 19;
        count = read(0, input, sizeof(input));
        return count == 0 ? send_all(1, (const unsigned char *)"VEOF\n", 5) : 20;
    }
    if (!strcmp(mode, "pty-raw")) {
        if (raw_terminal()) return 21;
        if (send_all(1, (const unsigned char *)"READY\n", 6)) return 22;
        unsigned char bytes[1024]; uint64_t position = 0;
        while (position < size) {
            size_t wanted = size - position > sizeof(bytes) ? sizeof(bytes) : (size_t)(size - position);
            ssize_t count = read(0, bytes, wanted);
            if (count < 0 && errno == EINTR) continue;
            if (count <= 0) return 23;
            for (ssize_t i = 0; i < count; i++) if (bytes[i] != (unsigned char)(position + (uint64_t)i)) return 24;
            if (send_all(1, bytes, (size_t)count)) return 25;
            position += (uint64_t)count;
        }
        return 0;
    }
    if (!strcmp(mode, "pty-large")) {
        if (raw_terminal()) return 26;
        struct output output = {1, size, 0}; emit(&output); return output.failure;
    }
    if (!strcmp(mode, "descendant")) {
        pid_t child = fork();
        if (child < 0) return 27;
        if (!child) { pause_ms((unsigned long)size); _exit(0); }
        printf("descendant\n"); fflush(stdout); return 0;
    }
    if (!strcmp(mode, "emit") || !strcmp(mode, "duplex")) {
        int duplex = !strcmp(mode, "duplex");
        const char *streams = argc > 3 ? argv[3] : "both";
        struct output out = {1, size, 0}, err = {2, size, 0};
        pthread_t first, second;
        int want_out = duplex || strcmp(streams, "stderr");
        int want_err = duplex || strcmp(streams, "stdout");
        if (want_out && pthread_create(&first, NULL, emit, &out)) return 28;
        if (want_err && pthread_create(&second, NULL, emit, &err)) return 29;
        int failure = duplex ? receive(size, 0) : 0;
        if (want_out) pthread_join(first, NULL);
        if (want_err) pthread_join(second, NULL);
        return failure ? failure : out.failure ? out.failure : err.failure;
    }
    return 3;
}
