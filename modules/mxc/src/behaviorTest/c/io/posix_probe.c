#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <stddef.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#ifdef __linux__
#include <sys/eventfd.h>
#endif

/** Verifies the POSIX layouts and kernel flags used by the pipe adapter on this host. */
int main(void) {
    _Static_assert(sizeof(void*) == 8 && sizeof(size_t) == 8 && sizeof(ssize_t) == 8, "LP64");
    _Static_assert(sizeof(struct pollfd) == 8 && _Alignof(struct pollfd) == 4, "pollfd layout");
    _Static_assert(offsetof(struct pollfd, fd) == 0 && offsetof(struct pollfd, events) == 4
                   && offsetof(struct pollfd, revents) == 6, "pollfd offsets");
    _Static_assert(F_GETFD == 1 && F_SETFD == 2 && F_GETFL == 3 && F_SETFL == 4 && FD_CLOEXEC == 1,
                   "fcntl constants");
    _Static_assert(POLLIN == 1 && POLLOUT == 4 && POLLERR == 8 && POLLHUP == 16 && POLLNVAL == 32, "poll constants");
    _Static_assert(EINTR == 4 && EIO == 5 && EWOULDBLOCK == EAGAIN && EPIPE == 32, "errno constants");
#ifdef __APPLE__
    _Static_assert(sizeof(nfds_t) == 4 && O_NONBLOCK == 4 && EAGAIN == 35, "Darwin poll and fd ABI");
    _Static_assert(F_SETNOSIGPIPE == 73, "Darwin per-fd SIGPIPE suppression");
#else
    _Static_assert(sizeof(eventfd_t) == 8 && EFD_NONBLOCK == 2048 && EFD_CLOEXEC == 0x80000,
                   "Linux poll wakeup ABI");
    _Static_assert(sizeof(nfds_t) == 8 && O_NONBLOCK == 2048 && EAGAIN == 11, "GNU poll and fd ABI");
    _Static_assert(sizeof(sigset_t) == 128 && _Alignof(sigset_t) == 8, "sigset_t layout");
    _Static_assert(sizeof(struct timespec) == 16 && _Alignof(struct timespec) == 8, "timespec layout");
    _Static_assert(offsetof(struct timespec, tv_sec) == 0 && offsetof(struct timespec, tv_nsec) == 8, "timespec offsets");
    _Static_assert(SIGPIPE == 13 && SIG_BLOCK == 0 && SIG_SETMASK == 2, "signal constants");
#endif
    puts("POSIX layouts and constants match the host adapter");
    return 0;
}
