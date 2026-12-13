#define _POSIX_C_SOURCE 200809L

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/statvfs.h>
#include <sys/un.h>
#include <unistd.h>

/** Report permission failures distinctly when opening a disposable fixture. */
static int denied(void) {
    return errno == EACCES || errno == EPERM || errno == EROFS || errno == ENOENT ? 17 : 1;
}

/** Write one fixed marker through the guest's ordinary file operations. */
static int write_file(const char *path, const char *marker) {
    int file = open(path, O_WRONLY | O_TRUNC | O_CLOEXEC);
    if (file < 0) return denied();
    size_t length = strlen(marker);
    ssize_t result = write(file, marker, length);
    return close(file) || result != (ssize_t) length;
}

/** Read and return the contents of a fixture marker. */
static int read_file(const char *path) {
    int file = open(path, O_RDONLY | O_CLOEXEC);
    if (file < 0) return denied();
    char bytes[2048];
    for (ssize_t count; (count = read(file, bytes, sizeof(bytes))) != 0;) {
        if (count < 0 || fwrite(bytes, 1, (size_t) count, stdout) != (size_t) count) return 1;
    }
    return close(file);
}

/** Validate overlay presence without mutating the tested mount. */
static int overlay(const char *sibling, const char *target) {
    int marker = open(sibling, O_RDONLY | O_CLOEXEC);
    if (marker < 0 || close(marker)) return 1;
    struct statvfs state;
    if (statvfs(target, &state)) {
        if (errno != ENOENT) return 1;
        puts("ABSENT");
    } else {
        if (!(state.f_flag & ST_RDONLY)) return 1;
        puts("MASKED");
    }
    return 0;
}

/** Exchange the run's nonce with a bounded socket owned by this test. */
static int exchange(int socket_fd, const struct sockaddr *address, socklen_t size, const char *nonce, int unavailable) {
    int status = unavailable;
    if (fcntl(socket_fd, F_SETFL, O_NONBLOCK)) goto cleanup;
    if (connect(socket_fd, address, size) && errno != EINPROGRESS) goto cleanup;
    struct pollfd wait = {socket_fd, POLLOUT, 0};
    if (poll(&wait, 1, 2000) != 1) goto cleanup;
    int error = 0;
    socklen_t error_size = sizeof(error);
    if (getsockopt(socket_fd, SOL_SOCKET, SO_ERROR, &error, &error_size) || error) goto cleanup;
    size_t length = strlen(nonce);
    if (write(socket_fd, nonce, length) != (ssize_t) length || write(socket_fd, "\n", 1) != 1) goto cleanup;
    wait.events = POLLIN;
    if (poll(&wait, 1, 2000) != 1) goto cleanup;
    char output[256];
    ssize_t count = read(socket_fd, output, sizeof(output));
    if (count > 0 && fwrite(output, 1, (size_t) count, stdout) == (size_t) count) status = 0;
cleanup:
    if (close(socket_fd)) return 1;
    return status;
}

/** Connect to a per-check Unix socket through the declared mount. */
static int unix_fixture(const char *directory, const char *nonce) {
    if (chdir(directory)) return denied();
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 1;
    struct sockaddr_un address = {.sun_family = AF_UNIX, .sun_path = "echo"};
    return exchange(fd, (struct sockaddr *) &address, sizeof(address), nonce, 17);
}

/** Connect to the temporary private IPv4 marker and test the requested egress policy. */
static int tcp_fixture(const char *host, int port, const char *nonce) {
    struct sockaddr_in address = {.sin_family = AF_INET, .sin_port = htons((uint16_t) port)};
    if (port < 1024 || port > 65535 || inet_pton(AF_INET, host, &address.sin_addr) != 1) return 1;
    uint32_t ip = ntohl(address.sin_addr.s_addr);
    if ((ip >> 24) != 10 && (ip >> 20) != 0xac1 && (ip >> 16) != 0xc0a8) return 1;
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 1;
    return exchange(fd, (struct sockaddr *) &address, sizeof(address), nonce, 9);
}

#include "security-service-workload.h"

/** Dispatch the fixture's local file and socket operations. */
int main(int argc, char **argv) {
    if (signal(SIGPIPE, SIG_IGN) == SIG_ERR) return 1;
    if (argc == 4 && !strcmp(argv[1], "write")) return write_file(argv[2], argv[3]);
    if (argc == 3 && !strcmp(argv[1], "read")) return read_file(argv[2]);
    if (argc == 4 && !strcmp(argv[1], "overlay")) return overlay(argv[2], argv[3]);
    if (argc == 4 && !strcmp(argv[1], "unix")) return unix_fixture(argv[2], argv[3]);
    if (argc == 5 && !strcmp(argv[1], "tcp")) return tcp_fixture(argv[2], atoi(argv[3]), argv[4]);
    return owned_network_request(argc, argv);
}
