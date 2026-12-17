/*
 * Virtola USB: USB devices shared from Android, for programs using libusb.
 *
 * Android does not let apps list or open USB devices themselves: /dev/bus/usb
 * and the USB attributes in /sys are closed, and so is the kernel's uevent
 * socket that libudev (and with it libusb) needs to start. Instead, Android
 * hands an app an open usbfs descriptor for each device the user allows.
 *
 * The Virtola app writes a sysfs-like entry for each shared device into the
 * machine (bound over /sys/bus/usb/devices) and placeholders under
 * /dev/bus/usb. This library, preloaded into every process, does the rest:
 *
 *  - Opening /dev/bus/usb/BBB/DDD asks the app for the device's descriptor
 *    over a Unix socket and returns it (received with SCM_RIGHTS). All usbfs
 *    ioctls then go straight to the kernel.
 *  - When the uevent socket is refused, socket() returns a quiet stand-in
 *    instead, so libudev monitors start (they never report a change).
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/netlink.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

#define SOCKET_PATH "/tmp/virtola-usb.sock"
#define USB_PREFIX "/dev/bus/usb/"
#define REPLY_TIMEOUT_MS 30000
#define MAX_FAKE 16

#define REAL(name, type)                    \
    static __typeof__(type) real_##name;    \
    if (!real_##name) real_##name = (type)dlsym(RTLD_NEXT, #name)

/* --- Opening shared devices --------------------------------------------- */

/* "BBB/DDD" if path names a USB device node, else NULL. */
static const char *usb_node(const char *path) {
    if (!path || strncmp(path, USB_PREFIX, sizeof(USB_PREFIX) - 1) != 0) return NULL;
    const char *n = path + sizeof(USB_PREFIX) - 1;
    for (int i = 0; i < 7; i++) {
        if (i == 3 ? n[i] != '/' : (n[i] < '0' || n[i] > '9')) return NULL;
    }
    return n[7] == 0 ? n : NULL;
}

static int sys_close(int fd) {
    REAL(close, int (*)(int));
    return real_close(fd);
}

/* Asks the app for the device; returns its descriptor or -1 with errno set. */
static int usb_open(const char *node, int flags) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    strncpy(addr.sun_path, SOCKET_PATH, sizeof(addr.sun_path) - 1);
    char request[32];
    int len = snprintf(request, sizeof(request), "OPEN %s\n", node);
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0 || write(s, request, (size_t)len) != len) {
        sys_close(s);
        errno = ENODEV;
        return -1;
    }

    /* The answer is one byte: 0 with the descriptor attached, else an errno. */
    struct pollfd p = {.fd = s, .events = POLLIN};
    if (poll(&p, 1, REPLY_TIMEOUT_MS) <= 0) {
        sys_close(s);
        errno = ETIMEDOUT;
        return -1;
    }
    unsigned char status = 0;
    struct iovec iov = {.iov_base = &status, .iov_len = 1};
    union {
        struct cmsghdr h;
        char buf[CMSG_SPACE(sizeof(int))];
    } control;
    struct msghdr msg = {.msg_iov = &iov, .msg_iovlen = 1, .msg_control = control.buf,
                         .msg_controllen = sizeof(control.buf)};
    ssize_t n = recvmsg(s, &msg, MSG_CMSG_CLOEXEC);
    sys_close(s);
    int fd = -1;
    struct cmsghdr *c = CMSG_FIRSTHDR(&msg);
    if (n == 1 && c && c->cmsg_level == SOL_SOCKET && c->cmsg_type == SCM_RIGHTS)
        memcpy(&fd, CMSG_DATA(c), sizeof(fd));
    if (n != 1 || status != 0 || fd < 0) {
        if (fd >= 0) sys_close(fd);
        errno = n == 1 && status ? status : ENODEV;
        return -1;
    }
    if (!(flags & O_CLOEXEC)) fcntl(fd, F_SETFD, 0);
    return fd;
}

static int open_mode(int flags, va_list ap) {
    return (flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE ? va_arg(ap, int) : 0;
}

#define OPEN_WRAPPER(name)                                              \
    EXPORT int name(const char *path, int flags, ...) {                 \
        va_list ap;                                                     \
        va_start(ap, flags);                                            \
        int mode = open_mode(flags, ap);                                \
        va_end(ap);                                                     \
        const char *node = usb_node(path);                              \
        if (node) return usb_open(node, flags);                         \
        REAL(name, int (*)(const char *, int, ...));                    \
        return real_##name(path, flags, mode);                          \
    }

#define OPENAT_WRAPPER(name)                                            \
    EXPORT int name(int dir, const char *path, int flags, ...) {        \
        va_list ap;                                                     \
        va_start(ap, flags);                                            \
        int mode = open_mode(flags, ap);                                \
        va_end(ap);                                                     \
        const char *node = usb_node(path);                              \
        if (node) return usb_open(node, flags);                         \
        REAL(name, int (*)(int, const char *, int, ...));               \
        return real_##name(dir, path, flags, mode);                     \
    }

#define OPEN2_WRAPPER(name)                                             \
    EXPORT int name(const char *path, int flags) {                      \
        const char *node = usb_node(path);                              \
        if (node) return usb_open(node, flags);                         \
        REAL(name, int (*)(const char *, int));                         \
        return real_##name(path, flags);                                \
    }

#define OPENAT2_WRAPPER(name)                                           \
    EXPORT int name(int dir, const char *path, int flags) {             \
        const char *node = usb_node(path);                              \
        if (node) return usb_open(node, flags);                         \
        REAL(name, int (*)(int, const char *, int));                    \
        return real_##name(dir, path, flags);                           \
    }

OPEN_WRAPPER(open)
OPEN_WRAPPER(open64)
OPENAT_WRAPPER(openat)
OPENAT_WRAPPER(openat64)
OPEN2_WRAPPER(__open_2)
OPEN2_WRAPPER(__open64_2)
OPENAT2_WRAPPER(__openat_2)
OPENAT2_WRAPPER(__openat64_2)

/* --- Stand-in for the uevent socket ------------------------------------- */

/* Each stand-in is one end of a socket pair; the other end is kept open. */
static pthread_mutex_t fake_lock = PTHREAD_MUTEX_INITIALIZER;
static int fake_fd[MAX_FAKE] = {[0 ... MAX_FAKE - 1] = -1};
static int fake_peer[MAX_FAKE] = {[0 ... MAX_FAKE - 1] = -1};
static volatile int fake_count;

static int fake_index(int fd) {
    if (!fake_count) return -1;
    int found = -1;
    pthread_mutex_lock(&fake_lock);
    for (int i = 0; i < MAX_FAKE; i++)
        if (fake_fd[i] == fd && fake_peer[i] >= 0) found = i;
    pthread_mutex_unlock(&fake_lock);
    return found;
}

static int fake_uevent_socket(int type) {
    int pair[2];
    int flags = type & (SOCK_CLOEXEC | SOCK_NONBLOCK);
    if (socketpair(AF_UNIX, SOCK_DGRAM | flags, 0, pair) != 0) return -1;
    pthread_mutex_lock(&fake_lock);
    int slot = -1;
    for (int i = 0; i < MAX_FAKE && slot < 0; i++)
        if (fake_peer[i] < 0) slot = i;
    if (slot >= 0) {
        fake_fd[slot] = pair[0];
        fake_peer[slot] = pair[1];
        fake_count++;
    }
    pthread_mutex_unlock(&fake_lock);
    if (slot < 0) {
        sys_close(pair[0]);
        sys_close(pair[1]);
        errno = EACCES;
        return -1;
    }
    return pair[0];
}

EXPORT int socket(int domain, int type, int protocol) {
    REAL(socket, int (*)(int, int, int));
    int fd = real_socket(domain, type, protocol);
    if (fd < 0 && domain == AF_NETLINK && protocol == NETLINK_KOBJECT_UEVENT &&
        (errno == EACCES || errno == EPERM))
        return fake_uevent_socket(type);
    return fd;
}

EXPORT int bind(int fd, const struct sockaddr *addr, socklen_t len) {
    if (fake_index(fd) >= 0) return 0;
    REAL(bind, int (*)(int, const struct sockaddr *, socklen_t));
    return real_bind(fd, addr, len);
}

EXPORT int setsockopt(int fd, int level, int name, const void *value, socklen_t len) {
    if (fake_index(fd) >= 0) return 0;
    REAL(setsockopt, int (*)(int, int, int, const void *, socklen_t));
    return real_setsockopt(fd, level, name, value, len);
}

EXPORT int getsockname(int fd, struct sockaddr *addr, socklen_t *len) {
    if (fake_index(fd) >= 0) {
        struct sockaddr_nl nl = {.nl_family = AF_NETLINK, .nl_pid = (unsigned)getpid()};
        if (addr && len) {
            memcpy(addr, &nl, *len < sizeof(nl) ? *len : sizeof(nl));
            *len = sizeof(nl);
        }
        return 0;
    }
    REAL(getsockname, int (*)(int, struct sockaddr *, socklen_t *));
    return real_getsockname(fd, addr, len);
}

EXPORT int close(int fd) {
    int i = fake_index(fd);
    if (i >= 0) {
        pthread_mutex_lock(&fake_lock);
        sys_close(fake_peer[i]);
        fake_fd[i] = fake_peer[i] = -1;
        fake_count--;
        pthread_mutex_unlock(&fake_lock);
    }
    return sys_close(fd);
}
