#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <time.h>

/* Target-host conformance, not a substitute for matching-CPU execution. */
int main(void) {
    _Static_assert(sizeof(void*) == 8, "GNU LP64 required");
    _Static_assert(sizeof(size_t) == 8, "size_t");
    _Static_assert(sizeof(ssize_t) == 8, "ssize_t");
    _Static_assert(sizeof(nfds_t) == 8, "nfds_t");
    _Static_assert(sizeof(struct pollfd) == 8 && _Alignof(struct pollfd) == 4, "pollfd layout");
    _Static_assert(offsetof(struct pollfd, fd) == 0 && offsetof(struct pollfd, events) == 4
                   && offsetof(struct pollfd, revents) == 6, "pollfd offsets");
    _Static_assert(sizeof(sigset_t) == 128 && _Alignof(sigset_t) == 8, "sigset_t layout");
    _Static_assert(sizeof(struct timespec) == 16 && _Alignof(struct timespec) == 8, "timespec layout");
    _Static_assert(offsetof(struct timespec, tv_sec) == 0 && offsetof(struct timespec, tv_nsec) == 8, "timespec offsets");
    _Static_assert(F_GETFD == 1 && F_SETFD == 2 && F_GETFL == 3 && F_SETFL == 4, "fcntl constants");
    _Static_assert(O_NONBLOCK == 2048 && FD_CLOEXEC == 1, "fd constants");
    _Static_assert(POLLIN == 1 && POLLOUT == 4 && POLLERR == 8 && POLLHUP == 16 && POLLNVAL == 32, "poll constants");
    _Static_assert(EINTR == 4 && EIO == 5 && EAGAIN == 11 && EWOULDBLOCK == EAGAIN && EPIPE == 32, "errno constants");
    _Static_assert(SIGPIPE == 13 && SIG_BLOCK == 0 && SIG_SETMASK == 2, "signal constants");
    puts("GNU LP64 POSIX layouts and constants match the runtime adapter");
    return 0;
}
