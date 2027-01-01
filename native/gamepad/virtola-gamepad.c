/*
 * Virtola gamepad: the phone's game controllers as evdev devices in a machine.
 *
 * Android owns the controllers paired with the phone (and runs their kernel
 * drivers: Xbox, PlayStation, Switch, Wii); an app only gets their input
 * events, and a machine under proot has no /dev/uinput to make devices of its
 * own. The Virtola app (GamepadBridge.kt) passes each controller's input on as
 * Linux input events, and keeps a placeholder file for it in the folder bound
 * over /dev/input: /dev/input/event100 for the first controller, event101 for
 * the second, ... (so SDL's scan and inotify watch of /dev/input see them come
 * and go). This library, preloaded into every process (/etc/ld.so.preload),
 * makes them evdev devices:
 *
 *  - Opening /dev/input/event1NN connects to the app over a Unix socket and
 *    returns that socket. The app writes struct input_event records to it
 *    (the controller's state first), so read(), poll() and epoll work as on
 *    a real device.
 *  - The evdev ioctls on it are answered here: every controller looks like an
 *    Xbox 360 pad (buttons, two sticks, two analog triggers, a hat), which
 *    SDL and other programs map without being told how.
 *  - fstat() on it reports a character device, one number per controller.
 *
 * Everything else is passed straight to the C library; the fast path for
 * other files is one string compare.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <sys/un.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

#define SOCKET_PATH "/tmp/virtola-gamepad.sock"
#define DEVICE_PREFIX "/dev/input/event"
#define FIRST_EVENT 100
#define MAX_PADS 8
#define MAX_OPEN 32
#define REPLY_TIMEOUT_MS 3000

/* What every controller is presented as. */
#define PAD_NAME "Microsoft X-Box 360 pad"
#define PAD_VENDOR 0x045e
#define PAD_PRODUCT 0x028e
#define PAD_VERSION 0x0114

static const int PAD_KEYS[] = {
    BTN_SOUTH, BTN_EAST, BTN_NORTH, BTN_WEST, BTN_TL, BTN_TR,
    BTN_SELECT, BTN_START, BTN_MODE, BTN_THUMBL, BTN_THUMBR,
};
#define NKEYS (sizeof(PAD_KEYS) / sizeof(PAD_KEYS[0]))

static const struct {
    int code, min, max, fuzz, flat;
} PAD_AXES[] = {
    {ABS_X, -32768, 32767, 16, 128},
    {ABS_Y, -32768, 32767, 16, 128},
    {ABS_RX, -32768, 32767, 16, 128},
    {ABS_RY, -32768, 32767, 16, 128},
    {ABS_Z, 0, 255, 0, 0},
    {ABS_RZ, 0, 255, 0, 0},
    {ABS_HAT0X, -1, 1, 0, 0},
    {ABS_HAT0Y, -1, 1, 0, 0},
};
#define NAXES (sizeof(PAD_AXES) / sizeof(PAD_AXES[0]))

struct pad {
    int fd;   /* the socket handed to the program */
    int slot; /* 0 for event100, ... */
};

static pthread_mutex_t table_lock = PTHREAD_MUTEX_INITIALIZER;
static struct pad pads[MAX_OPEN];
static volatile int open_count;

#define REAL(name, type) \
    static __typeof__(type) real_##name; \
    if (!real_##name) real_##name = (type)dlsym(RTLD_NEXT, #name)

static int sys_close(int fd) {
    REAL(close, int (*)(int));
    return real_close(fd);
}

/* The controller slot for a path, or -1 when it is no controller of ours. */
static int slot_for(const char *path) {
    if (!path || strncmp(path, DEVICE_PREFIX, sizeof(DEVICE_PREFIX) - 1) != 0) return -1;
    const char *p = path + sizeof(DEVICE_PREFIX) - 1;
    int n = 0, digits = 0;
    for (; *p >= '0' && *p <= '9' && digits < 4; p++, digits++) n = n * 10 + (*p - '0');
    if (*p || !digits || n < FIRST_EVENT || n >= FIRST_EVENT + MAX_PADS) return -1;
    return n - FIRST_EVENT;
}

static int find(int fd) {
    if (!open_count || fd < 0) return -1;
    int slot = -1;
    pthread_mutex_lock(&table_lock);
    for (int i = 0; i < MAX_OPEN; i++)
        if (pads[i].fd == fd) slot = pads[i].slot;
    pthread_mutex_unlock(&table_lock);
    return slot;
}

static int forget(int fd) {
    if (!open_count || fd < 0) return 0;
    int found = 0;
    pthread_mutex_lock(&table_lock);
    for (int i = 0; i < MAX_OPEN; i++)
        if (pads[i].fd == fd) {
            pads[i].fd = -1;
            open_count--;
            found = 1;
        }
    pthread_mutex_unlock(&table_lock);
    return found;
}

/* Connects to the app for controller [slot]: "OPEN <slot>\n", answered by
 * "OK\n" (then events) or "ERR <reason>\n". */
static int connect_app(int slot, int flags) {
    int s = socket(AF_UNIX, SOCK_STREAM | ((flags & O_CLOEXEC) ? SOCK_CLOEXEC : 0), 0);
    if (s < 0) return -1;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    strncpy(addr.sun_path, SOCKET_PATH, sizeof(addr.sun_path) - 1);
    char request[32];
    int len = snprintf(request, sizeof(request), "OPEN %d\n", slot);
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0 ||
        write(s, request, (size_t)len) != len) {
        sys_close(s);
        errno = ENODEV;
        return -1;
    }
    char reply[96];
    size_t got = 0;
    while (got < sizeof(reply) - 1) {
        struct pollfd p = {.fd = s, .events = POLLIN};
        if (poll(&p, 1, REPLY_TIMEOUT_MS) <= 0) break;
        ssize_t n = read(s, reply + got, 1);
        if (n <= 0) break;
        if (reply[got] == '\n') {
            reply[got] = 0;
            if (strcmp(reply, "OK") != 0) break;
            if (flags & O_NONBLOCK) fcntl(s, F_SETFL, fcntl(s, F_GETFL) | O_NONBLOCK);
            return s;
        }
        got++;
    }
    sys_close(s);
    errno = ENODEV;
    return -1;
}

static int pad_open(int slot, int flags) {
    int fd = connect_app(slot, flags);
    if (fd < 0) return -1;
    pthread_mutex_lock(&table_lock);
    int i = 0;
    while (i < MAX_OPEN && pads[i].fd >= 0) i++;
    if (i < MAX_OPEN) {
        pads[i].fd = fd;
        pads[i].slot = slot;
        open_count++;
    }
    pthread_mutex_unlock(&table_lock);
    if (i == MAX_OPEN) {
        sys_close(fd);
        errno = EMFILE;
        return -1;
    }
    return fd;
}

/* --- evdev ioctls -------------------------------------------------------- */

static void set_bit(void *buf, size_t len, int bit) {
    if ((size_t)bit / 8 < len) ((uint8_t *)buf)[bit / 8] |= (uint8_t)(1u << (bit % 8));
}

/* Copies a string the way evdev does: returns the length with its NUL. */
static int copy_string(void *arg, size_t size, const char *s) {
    size_t n = strlen(s) + 1;
    if (n > size) n = size;
    if (n) {
        memcpy(arg, s, n);
        ((char *)arg)[n - 1] = 0;
    }
    return (int)n;
}

static int fail(int error) {
    errno = error;
    return -1;
}

static int pad_ioctl(int slot, unsigned long request, void *arg) {
    if (_IOC_TYPE(request) != 'E') return fail(ENOTTY);
    unsigned nr = _IOC_NR(request);
    size_t size = _IOC_SIZE(request);
    if (_IOC_DIR(request) == _IOC_READ) {
        if (!arg) return fail(EFAULT);
        if (nr >= 0x20 && nr < 0x20 + EV_CNT) { /* EVIOCGBIT(ev, size) */
            memset(arg, 0, size);
            switch (nr - 0x20) {
            case 0:
                set_bit(arg, size, EV_SYN);
                set_bit(arg, size, EV_KEY);
                set_bit(arg, size, EV_ABS);
                break;
            case EV_KEY:
                for (unsigned i = 0; i < NKEYS; i++) set_bit(arg, size, PAD_KEYS[i]);
                break;
            case EV_ABS:
                for (unsigned i = 0; i < NAXES; i++) set_bit(arg, size, PAD_AXES[i].code);
                break;
            }
            return (int)size;
        }
        if (nr >= 0x40 && nr < 0x40 + ABS_CNT) { /* EVIOCGABS(abs) */
            struct input_absinfo info = {0};
            for (unsigned i = 0; i < NAXES; i++)
                if (PAD_AXES[i].code == (int)(nr - 0x40)) {
                    info.minimum = PAD_AXES[i].min;
                    info.maximum = PAD_AXES[i].max;
                    info.fuzz = PAD_AXES[i].fuzz;
                    info.flat = PAD_AXES[i].flat;
                    memcpy(arg, &info, size < sizeof(info) ? size : sizeof(info));
                    return 0;
                }
            return fail(EINVAL);
        }
        char text[64];
        switch (nr) {
        case 0x01: /* EVIOCGVERSION */
            if (size < sizeof(int)) return fail(EINVAL);
            *(int *)arg = EV_VERSION;
            return 0;
        case 0x02: { /* EVIOCGID */
            struct input_id id = {.bustype = BUS_USB, .vendor = PAD_VENDOR,
                                  .product = PAD_PRODUCT, .version = PAD_VERSION};
            memcpy(arg, &id, size < sizeof(id) ? size : sizeof(id));
            return 0;
        }
        case 0x06: /* EVIOCGNAME */
            return copy_string(arg, size, PAD_NAME);
        case 0x07: /* EVIOCGPHYS */
            snprintf(text, sizeof(text), "virtola/gamepad%d", slot);
            return copy_string(arg, size, text);
        case 0x08: /* EVIOCGUNIQ */
            snprintf(text, sizeof(text), "virtola-%d", slot);
            return copy_string(arg, size, text);
        case 0x09: /* EVIOCGPROP */
        case 0x18: /* EVIOCGKEY: the state follows as events */
        case 0x19: /* EVIOCGLED */
        case 0x1a: /* EVIOCGSND */
        case 0x1b: /* EVIOCGSW */
            memset(arg, 0, size);
            return (int)size;
        case 0x84: /* EVIOCGEFFECTS */
            if (size < sizeof(int)) return fail(EINVAL);
            *(int *)arg = 0;
            return 0;
        }
        return fail(EINVAL);
    }
    switch (nr) {
    case 0x90: /* EVIOCGRAB */
    case 0x91: /* EVIOCREVOKE */
    case 0xa0: /* EVIOCSCLOCKID */
        return 0;
    }
    return fail(EINVAL);
}

static void fill_stat(int slot, struct stat *st) {
    memset(st, 0, sizeof(*st));
    st->st_mode = S_IFCHR | 0660;
    /* Linux's evdev numbers: major 13, minor 64 on. */
    st->st_rdev = makedev(13, 64 + FIRST_EVENT + slot);
    st->st_ino = 0x7669727400ULL + (unsigned)slot;
    st->st_nlink = 1;
    st->st_blksize = 4096;
}

/* --- Wrappers ------------------------------------------------------------- */

static int open_mode(int flags, va_list ap) {
    return (flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE ? va_arg(ap, int) : 0;
}

#define OPEN_WRAPPER(name)                                              \
    EXPORT int name(const char *path, int flags, ...) {                 \
        va_list ap;                                                     \
        va_start(ap, flags);                                            \
        int mode = open_mode(flags, ap);                                \
        va_end(ap);                                                     \
        int slot = slot_for(path);                                      \
        if (slot >= 0) return pad_open(slot, flags);                    \
        REAL(name, int (*)(const char *, int, ...));                    \
        return real_##name(path, flags, mode);                          \
    }

#define OPENAT_WRAPPER(name)                                            \
    EXPORT int name(int dir, const char *path, int flags, ...) {        \
        va_list ap;                                                     \
        va_start(ap, flags);                                            \
        int mode = open_mode(flags, ap);                                \
        va_end(ap);                                                     \
        int slot = slot_for(path);                                      \
        if (slot >= 0) return pad_open(slot, flags);                    \
        REAL(name, int (*)(int, const char *, int, ...));               \
        return real_##name(dir, path, flags, mode);                     \
    }

OPEN_WRAPPER(open)
OPEN_WRAPPER(open64)
OPENAT_WRAPPER(openat)
OPENAT_WRAPPER(openat64)

/* Used instead of open() by programs built with _FORTIFY_SOURCE. */
#define OPEN2_WRAPPER(name)                                             \
    EXPORT int name(const char *path, int flags) {                      \
        int slot = slot_for(path);                                      \
        if (slot >= 0) return pad_open(slot, flags);                    \
        REAL(name, int (*)(const char *, int));                         \
        return real_##name(path, flags);                                \
    }

#define OPENAT2_WRAPPER(name)                                           \
    EXPORT int name(int dir, const char *path, int flags) {             \
        int slot = slot_for(path);                                      \
        if (slot >= 0) return pad_open(slot, flags);                    \
        REAL(name, int (*)(int, const char *, int));                    \
        return real_##name(dir, path, flags);                           \
    }

OPEN2_WRAPPER(__open_2)
OPEN2_WRAPPER(__open64_2)
OPENAT2_WRAPPER(__openat_2)
OPENAT2_WRAPPER(__openat64_2)

EXPORT int close(int fd) {
    forget(fd);
    return sys_close(fd);
}

EXPORT int ioctl(int fd, unsigned long request, ...) {
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    int slot = find(fd);
    if (slot >= 0) return pad_ioctl(slot, request, arg);
    REAL(ioctl, int (*)(int, unsigned long, ...));
    return real_ioctl(fd, request, arg);
}

#define FSTAT_WRAPPER(name, type)                                       \
    EXPORT int name(int fd, type *st) {                                 \
        int slot = find(fd);                                            \
        if (slot >= 0) {                                                \
            fill_stat(slot, (struct stat *)st);                         \
            return 0;                                                   \
        }                                                               \
        REAL(name, int (*)(int, type *));                               \
        return real_##name(fd, st);                                     \
    }

FSTAT_WRAPPER(fstat, struct stat)
FSTAT_WRAPPER(fstat64, struct stat64)

/* What programs built against glibc before 2.33 call for fstat(). */
#define FXSTAT_WRAPPER(name, type)                                      \
    EXPORT int name(int ver, int fd, type *st) {                        \
        int slot = find(fd);                                            \
        if (slot >= 0) {                                                \
            fill_stat(slot, (struct stat *)st);                         \
            return 0;                                                   \
        }                                                               \
        REAL(name, int (*)(int, int, type *));                          \
        if (!real_##name) return fail(ENOSYS);                          \
        return real_##name(ver, fd, st);                                \
    }

FXSTAT_WRAPPER(__fxstat, struct stat)
FXSTAT_WRAPPER(__fxstat64, struct stat64)

__attribute__((constructor)) static void init(void) {
    for (int i = 0; i < MAX_OPEN; i++) pads[i].fd = -1;
}
