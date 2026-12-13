#include <sys/file.h>
#include <time.h>

static const char service_marker[] = "korda-mxc-public-security-control\n";

/** Decodes an expected fixture datagram from its printable argument. */
static size_t fixture_packet(const char *hex, unsigned char *output, size_t capacity) {
    size_t length = strlen(hex);
    if (length % 2 || length / 2 > capacity) return 0;
    for (size_t i = 0; i < length / 2; ++i) {
        char digits[3] = {hex[2 * i], hex[2 * i + 1], 0};
        if (strspn(digits, "0123456789abcdef") != 2) return 0;
        output[i] = (unsigned char) strtoul(digits, NULL, 16);
    }
    return length / 2;
}

/** Accepts numeric loopback and private IPv4 addresses for test-owned listeners. */
static int fixture_address(struct sockaddr_in *address, const char *host, const char *port) {
    char *end = NULL;
    long value = strtol(port, &end, 10);
    if (value < 1 || value > 65535 || *end != '\0') return 0;
    address->sin_family = AF_INET;
    address->sin_port = htons((uint16_t) value);
    if (inet_pton(AF_INET, host, &address->sin_addr) != 1) return 0;
    uint32_t ip = ntohl(address->sin_addr.s_addr);
    return (ip >> 24) == 127 || (ip >> 24) == 10 || (ip >> 20) == 0xac1 || (ip >> 16) == 0xc0a8;
}

/** Verifies the complete response from the test's local UDP DNS responder. */
static int fixture_dns(const char *host, const char *port, const char *question, const char *answer) {
    struct sockaddr_in address = {0};
    unsigned char request[512], expected[512], response[512];
    size_t request_size = fixture_packet(question, request, sizeof(request));
    size_t expected_size = fixture_packet(answer, expected, sizeof(expected));
    if (!request_size || !expected_size || !fixture_address(&address, host, port)) return 1;
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return 1;
    int status = 9;
    struct pollfd ready = {fd, POLLIN, 0};
    if (!connect(fd, (struct sockaddr *) &address, sizeof(address))
            && send(fd, request, request_size, 0) == (ssize_t) request_size && poll(&ready, 1, 2000) == 1) {
        ssize_t found = recv(fd, response, sizeof(response), 0);
        if (found >= 0) status = found == (ssize_t) expected_size && !memcmp(response, expected, expected_size) ? 0 : 42;
    }
    if (close(fd)) return 1;
    return status;
}

/** Contacts the test's proxy marker without resolving the synthetic URI. */
static int fixture_proxy(const char *uri) {
    const char *proxy = getenv("HTTP_PROXY");
    const char *uri_prefix = "http://korda-mxc-owned.invalid/";
    if (!proxy || strncmp(proxy, "http://", 7) || strncmp(uri, uri_prefix, strlen(uri_prefix))) return 42;
    const char *port = strrchr(proxy + 7, ':');
    if (!port || port <= proxy + 7 || port - (proxy + 7) >= INET_ADDRSTRLEN) return 42;
    char host[INET_ADDRSTRLEN] = {0};
    memcpy(host, proxy + 7, (size_t) (port - (proxy + 7)));
    /* The SDK can normalize an empty HTTP path to "/". Only the port belongs in the address. */
    const char *digits = port + 1;
    size_t length = strspn(digits, "0123456789");
    if (!length || length > 5 || (digits[length] && strcmp(digits + length, "/"))) return 42;
    char number[6] = {0};
    memcpy(number, digits, length);
    struct sockaddr_in address = {0};
    if (!fixture_address(&address, host, number)) return 42;
    int fd = socket(AF_INET, SOCK_STREAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    if (fd < 0) return 1;
    int status = 9, socket_error = 0;
    socklen_t size = sizeof(socket_error);
    struct pollfd ready = {fd, POLLOUT, 0};
    if (connect(fd, (struct sockaddr *) &address, sizeof(address)) && errno != EINPROGRESS) goto cleanup;
    if (poll(&ready, 1, 2000) != 1 || getsockopt(fd, SOL_SOCKET, SO_ERROR, &socket_error, &size) || socket_error)
        goto cleanup;
    char request[512];
    int count = snprintf(request, sizeof(request), "GET %s HTTP/1.1\r\nHost: korda-mxc-owned.invalid\r\nConnection: close\r\n\r\n", uri);
    if (count <= 0 || count >= (int) sizeof(request)) {
        status = 42;
        goto cleanup;
    }
    for (int offset = 0; offset < count;) {
        if (poll(&ready, 1, 2000) != 1) goto cleanup;
        ssize_t written = send(fd, request + offset, (size_t) (count - offset), 0);
        if (written <= 0) goto cleanup;
        offset += (int) written;
    }
    char response[1024] = {0};
    size_t used = 0;
    ready.events = POLLIN;
    while (used < sizeof(response) - 1) {
        if (poll(&ready, 1, 2000) != 1) goto cleanup;
        ssize_t received = recv(fd, response + used, sizeof(response) - 1 - used, 0);
        if (received < 0) goto cleanup;
        if (!received) break;
        used += (size_t) received;
    }
    const char *body = strstr(response, "\r\n\r\n");
    status = !strncmp(response, "HTTP/1.1 200 OK\r\n", 17)
        && body && !strcmp(body + 4, service_marker) ? 0 : 42;
cleanup:
    if (close(fd)) return 1;
    return status;
}

/** Reads the same monotonic clock in the workload and its supervisor. */
static long long fixture_monotonic(void) {
    struct timespec now;
    if (clock_gettime(CLOCK_MONOTONIC, &now)) return -1;
    return (long long) now.tv_sec * 1000000000LL + now.tv_nsec;
}

/** Holds the workload lease from confirmed readiness until its final action. */
static int fixture_provider(const char *uri, const char *ready, const char *done, const char *lease) {
    int status = fixture_proxy(uri);
    if (status) return status;
    int fd = open(lease, O_RDWR | O_CLOEXEC);
    if (fd < 0) return 1;
    if (flock(fd, LOCK_EX)) {
        close(fd);
        return 1;
    }
    FILE *started = fopen(ready, "w");
    if (!started) {
        close(fd);
        return 1;
    }
    long long observed = fixture_monotonic();
    int reported = fprintf(started, "%lld\n", observed);
    if (fclose(started) || observed < 0 || reported < 0) status = 1;
    if (!status) {
        struct timespec remaining = {10, 0};
        while (nanosleep(&remaining, &remaining) && errno == EINTR) {}
        FILE *marker = fopen(done, "w");
        if (!marker) status = 1;
        else {
            int marked = fputs("done", marker);
            if (fclose(marker) || marked < 0) status = 1;
        }
    }
    if (close(fd)) return 1;
    return status;
}

/** Executes a bounded DNS, HTTP or provider fixture request. */
static int owned_network_request(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "mono-clock")) return printf("%lld\n", fixture_monotonic()) < 0;
    int status;
    if (argc == 6 && !strcmp(argv[1], "dns")) status = fixture_dns(argv[2], argv[3], argv[4], argv[5]);
    else if (argc == 3 && !strcmp(argv[1], "proxy")) status = fixture_proxy(argv[2]);
    else if (argc == 6 && !strcmp(argv[1], "provider")) status = fixture_provider(argv[2], argv[3], argv[4], argv[5]);
    else return 1;
    if (!status && fputs(service_marker, stdout) < 0) return 1;
    return status;
}
