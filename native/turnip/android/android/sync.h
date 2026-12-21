/* The NDK's sync.h lacks the platform's sync_wait: poll the fence. See
   ../stubs.c. */
#pragma once
#include_next <android/sync.h>
#include <errno.h>
#include <poll.h>

static inline int
sync_wait(int fd, int timeout)
{
    struct pollfd pfd = { .fd = fd, .events = POLLIN };
    int ret;

    do {
        ret = poll(&pfd, 1, timeout);
    } while (ret < 0 && (errno == EINTR || errno == EAGAIN));
    if (ret == 0) {
        errno = ETIME;
        return -1;
    }
    if (ret > 0 && (pfd.revents & (POLLERR | POLLNVAL))) {
        errno = EINVAL;
        return -1;
    }
    return ret < 0 ? -1 : 0;
}
