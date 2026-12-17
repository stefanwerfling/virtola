/*
 * Virtola camera: the phone's cameras as V4L2 devices in a machine.
 *
 * Machines run under proot, so there is no kernel driver to provide
 * /dev/video*, and modules like v4l2loopback cannot be loaded on Android.
 * This library is preloaded into every process (/etc/ld.so.preload) and
 * emulates /dev/video0 (front camera) and /dev/video1 (back camera) in user
 * space: opening one returns an eventfd, and the V4L2 ioctls and mmap() on
 * it are answered here. Frames come from the Virtola app over a Unix socket
 * (see CameraBridge.kt) as I420; they are delivered as YUYV or YU12.
 *
 * The eventfd counts filled buffers, so poll(), select() and epoll work on
 * the descriptor as with a real device.
 *
 * Everything else is passed straight to the C library, and the fast path
 * for other files is a single string compare: this code runs in every
 * process of the machine.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/videodev2.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/eventfd.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

#define SOCKET_PATH "/tmp/virtola-camera.sock"
#define DEVICE_PREFIX "/dev/video"
#define MAX_OPEN 8
#define MAX_BUFFERS 8
#define FPS 30
/* Each buffer's mmap offset is its index shifted by this (16 MiB apart). */
#define OFFSET_SHIFT 24
/* How long STREAMON waits for the app, which may ask for permission first. */
#define START_TIMEOUT_MS 30000
/* Frame header from the app: byte 0 = clockwise quarter turns (0-3) that
 * make the picture upright. */
#define HEADER_BYTES 4

struct device_info {
    const char *path, *name, *facing;
};

static const struct device_info DEVICES[] = {
    {"/dev/video0", "Phone front camera", "front"},
    {"/dev/video1", "Phone back camera", "back"},
};
#define NDEVICES (sizeof(DEVICES) / sizeof(DEVICES[0]))

struct frame_size {
    uint32_t width, height;
};

static const struct frame_size SIZES[] = {{640, 480}, {1280, 720}, {1920, 1080}};
#define NSIZES (sizeof(SIZES) / sizeof(SIZES[0]))

static const struct {
    uint32_t fourcc;
    const char *name;
} FORMATS[] = {
    {V4L2_PIX_FMT_YUYV, "YUYV 4:2:2"},
    {V4L2_PIX_FMT_YUV420, "Planar YUV 4:2:0"},
};
#define NFORMATS (sizeof(FORMATS) / sizeof(FORMATS[0]))

struct buffer {
    void *mem;
    size_t length;
    int queued, done;
    uint32_t bytesused, sequence;
    struct timeval timestamp;
};

struct camera {
    int fd; /* the eventfd handed to the program */
    const struct device_info *device;
    int nonblock;
    uint32_t width, height, format;

    pthread_mutex_t lock;
    pthread_cond_t cond;
    struct buffer bufs[MAX_BUFFERS];
    unsigned nbufs;
    /* Buffer indexes in order: queued by the program, filled by the reader. */
    unsigned queue[MAX_BUFFERS], qlen;
    unsigned filled[MAX_BUFFERS], flen;

    int streaming, failed;
    int sock;
    pthread_t reader;
    uint32_t sequence;
};

static pthread_mutex_t table_lock = PTHREAD_MUTEX_INITIALIZER;
static struct camera *cameras[MAX_OPEN];
static volatile int open_count;

/* --- The real C library functions -------------------------------------- */

#define REAL(name, type) \
    static __typeof__(type) real_##name; \
    if (!real_##name) real_##name = (type)dlsym(RTLD_NEXT, #name)

static int sys_close(int fd) {
    REAL(close, int (*)(int));
    return real_close(fd);
}

static void *sys_mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off) {
    REAL(mmap, void *(*)(void *, size_t, int, int, int, off_t));
    return real_mmap(addr, len, prot, flags, fd, off);
}

static int sys_munmap(void *addr, size_t len) {
    REAL(munmap, int (*)(void *, size_t));
    return real_munmap(addr, len);
}

/* --- Bookkeeping -------------------------------------------------------- */

static const struct device_info *device_for(const char *path) {
    if (!path || strncmp(path, DEVICE_PREFIX, sizeof(DEVICE_PREFIX) - 1) != 0) return NULL;
    for (unsigned i = 0; i < NDEVICES; i++)
        if (strcmp(path, DEVICES[i].path) == 0) return &DEVICES[i];
    return NULL;
}

static struct camera *find(int fd) {
    if (!open_count || fd < 0) return NULL;
    struct camera *found = NULL;
    pthread_mutex_lock(&table_lock);
    for (int i = 0; i < MAX_OPEN; i++)
        if (cameras[i] && cameras[i]->fd == fd) found = cameras[i];
    pthread_mutex_unlock(&table_lock);
    return found;
}

static uint32_t bytes_per_line(uint32_t format, uint32_t width) {
    return format == V4L2_PIX_FMT_YUYV ? width * 2 : width;
}

static uint32_t image_size(uint32_t format, uint32_t width, uint32_t height) {
    return format == V4L2_PIX_FMT_YUYV ? width * height * 2 : width * height * 3 / 2;
}

static int known_format(uint32_t fourcc) {
    for (unsigned i = 0; i < NFORMATS; i++)
        if (FORMATS[i].fourcc == fourcc) return 1;
    return 0;
}

static int known_size(uint32_t width, uint32_t height) {
    for (unsigned i = 0; i < NSIZES; i++)
        if (SIZES[i].width == width && SIZES[i].height == height) return 1;
    return 0;
}

static int camera_open(const struct device_info *device, int flags) {
    struct camera *cam = calloc(1, sizeof(*cam));
    if (!cam) {
        errno = ENOMEM;
        return -1;
    }
    cam->fd = eventfd(0, EFD_SEMAPHORE | EFD_NONBLOCK | ((flags & O_CLOEXEC) ? EFD_CLOEXEC : 0));
    if (cam->fd < 0) {
        free(cam);
        return -1;
    }
    cam->device = device;
    cam->nonblock = (flags & O_NONBLOCK) != 0;
    cam->width = 640;
    cam->height = 480;
    cam->format = V4L2_PIX_FMT_YUYV;
    cam->sock = -1;
    pthread_mutex_init(&cam->lock, NULL);
    pthread_cond_init(&cam->cond, NULL);

    pthread_mutex_lock(&table_lock);
    int slot = -1;
    for (int i = 0; i < MAX_OPEN; i++)
        if (!cameras[i]) {
            slot = i;
            break;
        }
    if (slot >= 0) {
        cameras[slot] = cam;
        open_count++;
    }
    pthread_mutex_unlock(&table_lock);
    if (slot < 0) {
        sys_close(cam->fd);
        free(cam);
        errno = EBUSY;
        return -1;
    }
    return cam->fd;
}

/* --- Frames from the app ------------------------------------------------ */

static int read_fully(int fd, void *buf, size_t len) {
    uint8_t *p = buf;
    while (len > 0) {
        ssize_t n = read(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

/*
 * Turns a w x h I420 picture by a quarter (clockwise if cw) into dst, also
 * w x h: the turned picture is upright but narrow, so it is scaled to the
 * full height and centred between black bars, as programs expect the size
 * they asked for.
 */
static void turn_quarter(const uint8_t *src, uint32_t w, uint32_t h, int cw, uint8_t *dst) {
    /* The turned picture is h wide and w high; scaled to height h, it is
     * cwid wide. Keep sizes and offsets even for the half-size chroma. */
    uint32_t cwid = (uint32_t)((uint64_t)h * h / w) & ~1u;
    uint32_t left = ((w - cwid) / 2) & ~1u;
    for (int p = 0; p < 3; p++) {
        uint32_t pw = p ? w / 2 : w, ph = p ? h / 2 : h;
        uint32_t pc = p ? cwid / 2 : cwid, pl = p ? left / 2 : left;
        const uint8_t *s = src + (p == 0 ? 0 : p == 1 ? (size_t)w * h : (size_t)w * h * 5 / 4);
        uint8_t *d = dst + (p == 0 ? 0 : p == 1 ? (size_t)w * h : (size_t)w * h * 5 / 4);
        uint8_t black = p ? 128 : 16;
        for (uint32_t y = 0; y < ph; y++) {
            uint8_t *row = d + (size_t)y * pw;
            memset(row, black, pl);
            memset(row + pl + pc, black, pw - pl - pc);
            /* Position in the turned picture (ph wide, pw high), scaled. */
            uint32_t ty = (uint32_t)((uint64_t)y * pw / ph);
            for (uint32_t x = 0; x < pc; x++) {
                uint32_t tx = (uint32_t)((uint64_t)x * pw / ph);
                /* Clockwise: source column = ty, row = ph - 1 - tx. */
                uint32_t sx = cw ? ty : pw - 1 - ty;
                uint32_t sy = cw ? ph - 1 - tx : tx;
                row[pl + x] = s[(size_t)sy * pw + sx];
            }
        }
    }
}

/* Copies an upright or upside-down (turn) I420 picture into a buffer in
 * the program's format. */
static void convert(const struct camera *cam, const uint8_t *src, int turn, uint8_t *dst) {
    const uint32_t w = cam->width, h = cam->height;
    const uint8_t *sy = src, *su = src + w * h, *sv = su + (w / 2) * (h / 2);

    if (cam->format == V4L2_PIX_FMT_YUV420) {
        size_t n = (size_t)w * h * 3 / 2;
        if (!turn) {
            memcpy(dst, src, n);
            return;
        }
        /* Turning by 180° reverses each plane. */
        size_t planes[3][2] = {{0, (size_t)w * h}, {(size_t)w * h, (size_t)w * h / 4}, {(size_t)w * h * 5 / 4, (size_t)w * h / 4}};
        for (int p = 0; p < 3; p++) {
            const uint8_t *s = src + planes[p][0];
            uint8_t *d = dst + planes[p][0];
            size_t len = planes[p][1];
            for (size_t i = 0; i < len; i++) d[i] = s[len - 1 - i];
        }
        return;
    }

    /* YUYV: each pair of pixels shares one U and one V sample. */
    for (uint32_t y = 0; y < h; y++) {
        uint32_t row = turn ? h - 1 - y : y;
        const uint8_t *yrow = sy + (size_t)row * w;
        const uint8_t *urow = su + (size_t)(row / 2) * (w / 2);
        const uint8_t *vrow = sv + (size_t)(row / 2) * (w / 2);
        uint8_t *out = dst + (size_t)y * w * 2;
        for (uint32_t x = 0; x < w; x += 2) {
            uint32_t x0 = turn ? w - 1 - x : x;
            uint32_t x1 = turn ? w - 2 - x : x + 1;
            uint32_t c = (turn ? x1 : x0) / 2;
            out[0] = yrow[x0];
            out[1] = urow[c];
            out[2] = yrow[x1];
            out[3] = vrow[c];
            out += 4;
        }
    }
}

static void *reader_main(void *arg) {
    struct camera *cam = arg;
    size_t frame_bytes = (size_t)cam->width * cam->height * 3 / 2;
    uint8_t *frame = malloc(frame_bytes);
    uint8_t *turned = malloc(frame_bytes);
    uint8_t header[HEADER_BYTES];

    while (frame && turned && read_fully(cam->sock, header, sizeof(header)) == 0 &&
           read_fully(cam->sock, frame, frame_bytes) == 0) {
        pthread_mutex_lock(&cam->lock);
        if (!cam->streaming) {
            pthread_mutex_unlock(&cam->lock);
            break;
        }
        if (cam->qlen == 0) { /* the program is behind: drop the frame */
            pthread_mutex_unlock(&cam->lock);
            continue;
        }
        unsigned index = cam->queue[0];
        memmove(cam->queue, cam->queue + 1, --cam->qlen * sizeof(cam->queue[0]));
        struct buffer *b = &cam->bufs[index];
        pthread_mutex_unlock(&cam->lock);

        /* The buffer belongs to the driver until it is dequeued. */
        int quarters = header[0] & 3;
        if (quarters == 1 || quarters == 3) {
            turn_quarter(frame, cam->width, cam->height, quarters == 1, turned);
            convert(cam, turned, 0, b->mem);
        } else {
            convert(cam, frame, quarters == 2, b->mem);
        }

        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        pthread_mutex_lock(&cam->lock);
        b->queued = 0;
        b->done = 1;
        b->bytesused = image_size(cam->format, cam->width, cam->height);
        b->sequence = cam->sequence++;
        b->timestamp.tv_sec = now.tv_sec;
        b->timestamp.tv_usec = now.tv_nsec / 1000;
        cam->filled[cam->flen++] = index;
        uint64_t one = 1;
        (void)!write(cam->fd, &one, sizeof(one));
        pthread_cond_broadcast(&cam->cond);
        pthread_mutex_unlock(&cam->lock);
    }

    free(frame);
    free(turned);
    pthread_mutex_lock(&cam->lock);
    if (cam->streaming) {
        /* The app ended the stream: wake the program so it sees the error. */
        cam->failed = 1;
        uint64_t one = 1;
        (void)!write(cam->fd, &one, sizeof(one));
        pthread_cond_broadcast(&cam->cond);
    }
    pthread_mutex_unlock(&cam->lock);
    return NULL;
}

/* Asks the app to start the camera. Returns the connected socket or -1. */
static int connect_app(const struct camera *cam) {
    int s = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (s < 0) return -1;
    struct sockaddr_un addr = {.sun_family = AF_UNIX};
    strncpy(addr.sun_path, SOCKET_PATH, sizeof(addr.sun_path) - 1);
    char request[96];
    int len = snprintf(request, sizeof(request), "START %s %u %u %u\n",
                       cam->device->facing, cam->width, cam->height, FPS);
    if (connect(s, (struct sockaddr *)&addr, sizeof(addr)) != 0 ||
        write(s, request, (size_t)len) != len) {
        sys_close(s);
        return -1;
    }

    /* The answer is one line: "OK", or "ERR <reason>". */
    char reply[128];
    size_t got = 0;
    while (got < sizeof(reply) - 1) {
        struct pollfd p = {.fd = s, .events = POLLIN};
        if (poll(&p, 1, START_TIMEOUT_MS) <= 0) break;
        ssize_t n = read(s, reply + got, 1);
        if (n <= 0) break;
        if (reply[got] == '\n') {
            reply[got] = 0;
            if (strcmp(reply, "OK") == 0) return s;
            fprintf(stderr, "virtola-camera: %s\n", reply);
            break;
        }
        got++;
    }
    sys_close(s);
    return -1;
}

static void stream_off(struct camera *cam) {
    pthread_mutex_lock(&cam->lock);
    int was = cam->streaming;
    cam->streaming = 0;
    pthread_cond_broadcast(&cam->cond);
    pthread_mutex_unlock(&cam->lock);
    if (was) {
        shutdown(cam->sock, SHUT_RDWR);
        pthread_join(cam->reader, NULL);
        sys_close(cam->sock);
        cam->sock = -1;
    }
    pthread_mutex_lock(&cam->lock);
    for (unsigned i = 0; i < cam->nbufs; i++) cam->bufs[i].queued = cam->bufs[i].done = 0;
    cam->qlen = cam->flen = 0;
    cam->failed = 0;
    uint64_t count;
    while (read(cam->fd, &count, sizeof(count)) > 0) {
    }
    pthread_mutex_unlock(&cam->lock);
}

static void free_buffers(struct camera *cam) {
    for (unsigned i = 0; i < cam->nbufs; i++) sys_munmap(cam->bufs[i].mem, cam->bufs[i].length);
    memset(cam->bufs, 0, sizeof(cam->bufs));
    cam->nbufs = 0;
}

static void camera_close(struct camera *cam) {
    pthread_mutex_lock(&table_lock);
    for (int i = 0; i < MAX_OPEN; i++)
        if (cameras[i] == cam) {
            cameras[i] = NULL;
            open_count--;
        }
    pthread_mutex_unlock(&table_lock);
    stream_off(cam);
    free_buffers(cam);
    sys_close(cam->fd);
    pthread_mutex_destroy(&cam->lock);
    pthread_cond_destroy(&cam->cond);
    free(cam);
}

/* --- V4L2 ioctls -------------------------------------------------------- */

static void fill_format(const struct camera *cam, struct v4l2_format *f,
                        uint32_t format, uint32_t width, uint32_t height) {
    (void)cam;
    memset(&f->fmt.pix, 0, sizeof(f->fmt.pix));
    f->fmt.pix.width = width;
    f->fmt.pix.height = height;
    f->fmt.pix.pixelformat = format;
    f->fmt.pix.field = V4L2_FIELD_NONE;
    f->fmt.pix.bytesperline = bytes_per_line(format, width);
    f->fmt.pix.sizeimage = image_size(format, width, height);
    f->fmt.pix.colorspace = V4L2_COLORSPACE_SRGB;
}

/* The nearest offered format and size to what the program asks for. */
static void nearest(const struct v4l2_format *f, uint32_t *format, uint32_t *width, uint32_t *height) {
    *format = known_format(f->fmt.pix.pixelformat) ? f->fmt.pix.pixelformat : FORMATS[0].fourcc;
    long best = -1;
    for (unsigned i = 0; i < NSIZES; i++) {
        long d = labs((long)SIZES[i].width - (long)f->fmt.pix.width) +
                 labs((long)SIZES[i].height - (long)f->fmt.pix.height);
        if (best < 0 || d < best) {
            best = d;
            *width = SIZES[i].width;
            *height = SIZES[i].height;
        }
    }
}

static void fill_buffer(const struct camera *cam, unsigned index, struct v4l2_buffer *b) {
    const struct buffer *buf = &cam->bufs[index];
    memset(b, 0, sizeof(*b));
    b->index = index;
    b->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    b->memory = V4L2_MEMORY_MMAP;
    b->m.offset = index << OFFSET_SHIFT;
    b->length = (uint32_t)buf->length;
    b->bytesused = buf->bytesused;
    b->field = V4L2_FIELD_NONE;
    b->sequence = buf->sequence;
    b->timestamp = buf->timestamp;
    b->flags = V4L2_BUF_FLAG_MAPPED | V4L2_BUF_FLAG_TIMESTAMP_MONOTONIC |
               (buf->queued ? V4L2_BUF_FLAG_QUEUED : 0) | (buf->done ? V4L2_BUF_FLAG_DONE : 0);
}

static int fail(int error) {
    errno = error;
    return -1;
}

static int camera_ioctl(struct camera *cam, unsigned long request, void *arg) {
    switch (request) {
    case VIDIOC_QUERYCAP: {
        struct v4l2_capability *c = arg;
        memset(c, 0, sizeof(*c));
        strncpy((char *)c->driver, "virtola", sizeof(c->driver) - 1);
        strncpy((char *)c->card, cam->device->name, sizeof(c->card) - 1);
        snprintf((char *)c->bus_info, sizeof(c->bus_info), "platform:virtola-%s", cam->device->facing);
        c->version = (6 << 16) | (12 << 8);
        c->device_caps = V4L2_CAP_VIDEO_CAPTURE | V4L2_CAP_STREAMING;
        c->capabilities = c->device_caps | V4L2_CAP_DEVICE_CAPS;
        return 0;
    }
    case VIDIOC_ENUM_FMT: {
        struct v4l2_fmtdesc *d = arg;
        if (d->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || d->index >= NFORMATS) return fail(EINVAL);
        uint32_t index = d->index;
        memset(d, 0, sizeof(*d));
        d->index = index;
        d->type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        d->pixelformat = FORMATS[index].fourcc;
        strncpy((char *)d->description, FORMATS[index].name, sizeof(d->description) - 1);
        return 0;
    }
    case VIDIOC_G_FMT: {
        struct v4l2_format *f = arg;
        if (f->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) return fail(EINVAL);
        fill_format(cam, f, cam->format, cam->width, cam->height);
        return 0;
    }
    case VIDIOC_TRY_FMT:
    case VIDIOC_S_FMT: {
        struct v4l2_format *f = arg;
        if (f->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) return fail(EINVAL);
        uint32_t format, width, height;
        nearest(f, &format, &width, &height);
        if (request == VIDIOC_S_FMT) {
            pthread_mutex_lock(&cam->lock);
            int busy = cam->streaming || cam->nbufs > 0;
            if (!busy) {
                cam->format = format;
                cam->width = width;
                cam->height = height;
            }
            pthread_mutex_unlock(&cam->lock);
            if (busy) return fail(EBUSY);
        }
        fill_format(cam, f, format, width, height);
        return 0;
    }
    case VIDIOC_ENUM_FRAMESIZES: {
        struct v4l2_frmsizeenum *s = arg;
        if (!known_format(s->pixel_format) || s->index >= NSIZES) return fail(EINVAL);
        s->type = V4L2_FRMSIZE_TYPE_DISCRETE;
        s->discrete.width = SIZES[s->index].width;
        s->discrete.height = SIZES[s->index].height;
        return 0;
    }
    case VIDIOC_ENUM_FRAMEINTERVALS: {
        struct v4l2_frmivalenum *i = arg;
        if (i->index != 0 || !known_format(i->pixel_format) || !known_size(i->width, i->height))
            return fail(EINVAL);
        i->type = V4L2_FRMIVAL_TYPE_DISCRETE;
        i->discrete.numerator = 1;
        i->discrete.denominator = FPS;
        return 0;
    }
    case VIDIOC_G_PARM:
    case VIDIOC_S_PARM: {
        struct v4l2_streamparm *p = arg;
        if (p->type != V4L2_BUF_TYPE_VIDEO_CAPTURE) return fail(EINVAL);
        memset(&p->parm.capture, 0, sizeof(p->parm.capture));
        p->parm.capture.capability = V4L2_CAP_TIMEPERFRAME;
        p->parm.capture.timeperframe.numerator = 1;
        p->parm.capture.timeperframe.denominator = FPS;
        return 0;
    }
    case VIDIOC_ENUMINPUT: {
        struct v4l2_input *in = arg;
        if (in->index != 0) return fail(EINVAL);
        memset(in, 0, sizeof(*in));
        strncpy((char *)in->name, "Camera", sizeof(in->name) - 1);
        in->type = V4L2_INPUT_TYPE_CAMERA;
        return 0;
    }
    case VIDIOC_G_INPUT:
        *(int *)arg = 0;
        return 0;
    case VIDIOC_S_INPUT:
        return *(int *)arg == 0 ? 0 : fail(EINVAL);
    case VIDIOC_REQBUFS: {
        struct v4l2_requestbuffers *r = arg;
        if (r->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || r->memory != V4L2_MEMORY_MMAP) return fail(EINVAL);
        if (cam->streaming) return fail(EBUSY);
        free_buffers(cam);
        unsigned count = r->count > MAX_BUFFERS ? MAX_BUFFERS : r->count;
        size_t length = image_size(cam->format, cam->width, cam->height);
        length = (length + 4095) & ~(size_t)4095;
        for (unsigned i = 0; i < count; i++) {
            void *mem = sys_mmap(NULL, length, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
            if (mem == MAP_FAILED) {
                free_buffers(cam);
                return fail(ENOMEM);
            }
            cam->bufs[i].mem = mem;
            cam->bufs[i].length = length;
            cam->nbufs = i + 1;
        }
        memset(r->reserved, 0, sizeof(r->reserved));
        r->count = count;
        r->capabilities = V4L2_BUF_CAP_SUPPORTS_MMAP;
        return 0;
    }
    case VIDIOC_QUERYBUF: {
        struct v4l2_buffer *b = arg;
        if (b->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || b->index >= cam->nbufs) return fail(EINVAL);
        pthread_mutex_lock(&cam->lock);
        fill_buffer(cam, b->index, b);
        pthread_mutex_unlock(&cam->lock);
        return 0;
    }
    case VIDIOC_QBUF: {
        struct v4l2_buffer *b = arg;
        if (b->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || b->memory != V4L2_MEMORY_MMAP || b->index >= cam->nbufs)
            return fail(EINVAL);
        pthread_mutex_lock(&cam->lock);
        struct buffer *buf = &cam->bufs[b->index];
        if (buf->queued || buf->done) {
            pthread_mutex_unlock(&cam->lock);
            return fail(EINVAL);
        }
        buf->queued = 1;
        cam->queue[cam->qlen++] = b->index;
        fill_buffer(cam, b->index, b);
        pthread_mutex_unlock(&cam->lock);
        return 0;
    }
    case VIDIOC_DQBUF: {
        struct v4l2_buffer *b = arg;
        if (b->type != V4L2_BUF_TYPE_VIDEO_CAPTURE || b->memory != V4L2_MEMORY_MMAP) return fail(EINVAL);
        pthread_mutex_lock(&cam->lock);
        while (cam->flen == 0) {
            int error = !cam->streaming ? EINVAL : cam->failed ? EIO : cam->nonblock ? EAGAIN : 0;
            if (error) {
                pthread_mutex_unlock(&cam->lock);
                return fail(error);
            }
            pthread_cond_wait(&cam->cond, &cam->lock);
        }
        unsigned index = cam->filled[0];
        memmove(cam->filled, cam->filled + 1, --cam->flen * sizeof(cam->filled[0]));
        cam->bufs[index].done = 0;
        uint64_t count;
        (void)!read(cam->fd, &count, sizeof(count)); /* one fewer filled buffer */
        fill_buffer(cam, index, b);
        pthread_mutex_unlock(&cam->lock);
        return 0;
    }
    case VIDIOC_STREAMON: {
        if (*(int *)arg != V4L2_BUF_TYPE_VIDEO_CAPTURE || cam->nbufs == 0) return fail(EINVAL);
        if (cam->streaming) return 0;
        int s = connect_app(cam);
        if (s < 0) return fail(EIO);
        pthread_mutex_lock(&cam->lock);
        cam->sock = s;
        cam->streaming = 1;
        cam->failed = 0;
        cam->sequence = 0;
        pthread_mutex_unlock(&cam->lock);
        if (pthread_create(&cam->reader, NULL, reader_main, cam) != 0) {
            cam->streaming = 0;
            sys_close(s);
            cam->sock = -1;
            return fail(EIO);
        }
        return 0;
    }
    case VIDIOC_STREAMOFF:
        if (*(int *)arg != V4L2_BUF_TYPE_VIDEO_CAPTURE) return fail(EINVAL);
        stream_off(cam);
        return 0;
    case VIDIOC_QUERYCTRL:
    case VIDIOC_QUERY_EXT_CTRL:
    case VIDIOC_QUERYMENU:
    case VIDIOC_G_CTRL:
    case VIDIOC_S_CTRL:
    case VIDIOC_G_EXT_CTRLS:
    case VIDIOC_S_EXT_CTRLS:
    case VIDIOC_TRY_EXT_CTRLS:
    case VIDIOC_ENUMSTD:
    case VIDIOC_ENUMAUDIO:
    case VIDIOC_CROPCAP:
    case VIDIOC_G_SELECTION:
    case VIDIOC_S_SELECTION:
    case VIDIOC_G_CROP:
    case VIDIOC_S_CROP:
        return fail(EINVAL);
    default:
        return fail(ENOTTY);
    }
}

/* --- Interposed C library functions ------------------------------------- */

static int open_mode(int flags, va_list ap) {
    return (flags & O_CREAT) || (flags & O_TMPFILE) == O_TMPFILE ? va_arg(ap, int) : 0;
}

#define OPEN_WRAPPER(name)                                              \
    EXPORT int name(const char *path, int flags, ...) {                 \
        va_list ap;                                                     \
        va_start(ap, flags);                                            \
        int mode = open_mode(flags, ap);                                \
        va_end(ap);                                                     \
        const struct device_info *d = device_for(path);                 \
        if (d) return camera_open(d, flags);                            \
        REAL(name, int (*)(const char *, int, ...));                    \
        return real_##name(path, flags, mode);                          \
    }

#define OPENAT_WRAPPER(name)                                            \
    EXPORT int name(int dir, const char *path, int flags, ...) {        \
        va_list ap;                                                     \
        va_start(ap, flags);                                            \
        int mode = open_mode(flags, ap);                                \
        va_end(ap);                                                     \
        const struct device_info *d = device_for(path);                 \
        if (d) return camera_open(d, flags);                            \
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
        const struct device_info *d = device_for(path);                 \
        if (d) return camera_open(d, flags);                            \
        REAL(name, int (*)(const char *, int));                         \
        return real_##name(path, flags);                                \
    }

#define OPENAT2_WRAPPER(name)                                           \
    EXPORT int name(int dir, const char *path, int flags) {             \
        const struct device_info *d = device_for(path);                 \
        if (d) return camera_open(d, flags);                            \
        REAL(name, int (*)(int, const char *, int));                    \
        return real_##name(dir, path, flags);                           \
    }

OPEN2_WRAPPER(__open_2)
OPEN2_WRAPPER(__open64_2)
OPENAT2_WRAPPER(__openat_2)
OPENAT2_WRAPPER(__openat64_2)

EXPORT int close(int fd) {
    struct camera *cam = find(fd);
    if (cam) {
        camera_close(cam);
        return 0;
    }
    return sys_close(fd);
}

EXPORT int ioctl(int fd, unsigned long request, ...) {
    va_list ap;
    va_start(ap, request);
    void *arg = va_arg(ap, void *);
    va_end(ap);
    struct camera *cam = find(fd);
    if (cam) return camera_ioctl(cam, request, arg);
    REAL(ioctl, int (*)(int, unsigned long, ...));
    return real_ioctl(fd, request, arg);
}

static void *camera_mmap(struct camera *cam, size_t len, off_t off) {
    unsigned index = (unsigned)(off >> OFFSET_SHIFT);
    if (off & ((1 << OFFSET_SHIFT) - 1) || index >= cam->nbufs || len > cam->bufs[index].length) {
        errno = EINVAL;
        return MAP_FAILED;
    }
    return cam->bufs[index].mem;
}

EXPORT void *mmap(void *addr, size_t len, int prot, int flags, int fd, off_t off) {
    struct camera *cam = find(fd);
    if (cam) return camera_mmap(cam, len, off);
    return sys_mmap(addr, len, prot, flags, fd, off);
}

EXPORT void *mmap64(void *addr, size_t len, int prot, int flags, int fd, off_t off) {
    return mmap(addr, len, prot, flags, fd, off);
}

/* Buffers stay mapped until they are freed; unmapping them is a no-op. */
EXPORT int munmap(void *addr, size_t len) {
    if (open_count) {
        int ours = 0;
        pthread_mutex_lock(&table_lock);
        for (int i = 0; i < MAX_OPEN && !ours; i++)
            for (unsigned j = 0; cameras[i] && j < cameras[i]->nbufs; j++)
                if (cameras[i]->bufs[j].mem == addr) ours = 1;
        pthread_mutex_unlock(&table_lock);
        if (ours) return 0;
    }
    return sys_munmap(addr, len);
}
