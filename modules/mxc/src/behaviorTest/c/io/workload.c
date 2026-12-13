#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

/* Writes the entire block to the supplied inherited descriptor. */
static int write_all(int descriptor, const unsigned char *bytes, size_t length) {
    while (length > 0) {
        ssize_t count = write(descriptor, bytes, length);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) return 1;
        bytes += count;
        length -= (size_t)count;
    }
    return 0;
}

/* Keeps an isolated child live after reporting readiness. */
static int ready(void) {
    if (write_all(STDOUT_FILENO, (const unsigned char *)"R", 1)) return 1;
    for (;;) pause();
}

/* Copies binary input to the two inherited output descriptors. */
static int copy_both(void) {
    unsigned char bytes[65536];
    for (;;) {
        ssize_t count = read(STDIN_FILENO, bytes, sizeof(bytes));
        if (count < 0 && errno == EINTR) continue;
        if (count < 0) return 1;
        if (count == 0) return 0;
        if (write_all(STDOUT_FILENO, bytes, (size_t)count)
                || write_all(STDERR_FILENO, bytes, (size_t)count)) return 1;
    }
}

/* Reports a burst size exceeding the bridge capacity and Linux soft-limit default. */
static int pipe_burst(void) {
    int descriptors[2];
    if (pipe(descriptors)) return 1;
    int capacity = fcntl(descriptors[0], F_GETPIPE_SZ);
    close(descriptors[0]);
    close(descriptors[1]);
    long page_size = sysconf(_SC_PAGESIZE);
    if (capacity <= 0 || page_size <= 0) return 1;
    printf("%ld\n", 2 * (capacity > 16 * page_size ? capacity : 16 * page_size));
    return 0;
}

/* Dispatches a test workload or the local anonymous pipe capacity query. */
int main(int argc, char **argv) {
    if (argc != 2) return 2;
    if (!strcmp(argv[1], "ready")) return ready();
    if (!strcmp(argv[1], "copy-both")) return copy_both();
    if (!strcmp(argv[1], "pipe-burst")) return pipe_burst();
    return 2;
}
