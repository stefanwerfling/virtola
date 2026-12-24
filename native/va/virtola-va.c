/*
 * Virtola VA-API driver: decodes video on the phone's hardware decoder.
 *
 * Programs (Firefox, mpv) hand VA-API the frames to decode. This driver
 * sends each one through a Unix socket to the Virtola app, which feeds
 * Android's MediaCodec and sends the picture back (VideoBridge.kt). Surfaces
 * are NV12 dma-bufs from /dev/dma_heap/system, which programs can export
 * (DRM PRIME) and show without a copy.
 *
 * Protocol, one connection per decoding context, little-endian:
 *   driver: "START <codec> <width> <height> <bits>\n" app: "OK[ <flags>]\n" or "ERR <reason>\n"
 *           (codec: vp9, av1, h264 or hevc; bits: 8 or 10, the surfaces'
 *           samples: 8 bits (NV12) or 16 (P010, the value in the top 10); flags: "progressive" when the
 *           decoder shows interlaced H.264 wrong, which is then refused)
 *   driver: "VSRF" surface width height stride uv_offset size, with the
 *           surface's dma-buf (SCM_RIGHTS); before the first frame for it
 *   driver: "VFRM" seq flags size surface, then size bytes of one frame
 *           (AV1: one temporal unit), flags bit 0: it gives a picture, for
 *           surface
 *   driver: "VREF" size, then a message: the driver refused a frame it
 *           cannot have decoded right (interlaced H.264, 4:4:4, ...) and
 *           the program decodes some other way; once per connection
 *   app:    "VPIC" seq width height: the picture is in the frame's surface
 *   app:    "VOUT" seq width height size, then NV12 (or P010) rows of width
 *           samples (height rows of Y, then (height + 1) / 2 rows of UV), for
 *           surfaces the app could not map
 *   app:    "VERR" size, then a message; the decoder failed
 * A picture carries the seq of its frame, which tells the surface it is for.
 * The app writes pictures straight into the surfaces: one copy, from the
 * decoder's buffer.
 *
 * VP9 arrives as whole frames. AV1 arrives as tiles with parsed headers,
 * which av1.c turns back into a bitstream; H.264 and HEVC as slices with
 * parsed parameter sets, which h264.c and hevc.c write again.
 *
 * A frame that is not shown can be shown later by a frame that only says
 * so (show_existing_frame). For VP9 such a frame never reaches the driver:
 * FFmpeg shows the surface of the hidden frame itself. So the driver has
 * the decoder show a hidden VP9 frame right after decoding it, with a
 * show_existing_frame of its own, and the picture goes into its surface.
 * For AV1, av1.c has the decoder show them as soon as they are decoded, or
 * when the program syncs that surface (av1_show). VIRTOLA_VA_DEBUG=1 logs
 * to stderr.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#include <linux/dma-heap.h>
#include <drm/drm_fourcc.h>

#include <va/va.h>
#include <va/va_backend.h>
#include <va/va_drmcommon.h>
#include <va/va_dec_vp9.h>

#include "av1.h"
#include "h264.h"
#include "hevc.h"
#include "bits.h"

#define EXPORT __attribute__((visibility("default")))

#define PITCH_ALIGN 256
#define MAX_SIZE 4096
#define MAX_OBJECTS 4096
#define SOCKET_PATH "/tmp/virtola-video.sock"
/* How long a picture may take before the surface is given up on. */
#define PICTURE_TIMEOUT_MS 2000
/* Frames sent but not yet back that the context keeps track of. */
#define IN_FLIGHT 64

enum { CONFIG = 1, CONTEXT, SURFACE, BUFFER, IMAGE };
#define ID(kind, index) ((VAGenericID)(((kind) << 24) | ((index) + 1)))

typedef struct {
    VAProfile profile;
    VAEntrypoint entrypoint;
} Config;

struct Context;

typedef struct {
    int width, height, stride, uv_offset;
    /* Bytes per sample: 1 (NV12) or 2 (P010). */
    int bytes;
    size_t size;
    int fd;
    uint8_t *map;
    /* The context whose picture the surface waits for, and which. */
    struct Context *owner;
    uint32_t seq;
    int pending;
    /* The connection that has the surface's dma-buf (Context.serial). */
    uint32_t shared_with;
} Surface;

typedef struct Context {
    VAProfile profile;
    int width, height;
    /* Bytes per sample of its pictures (Surface.bytes), and the codec the
     * app decodes them with. */
    int bytes;
    const char *codec;
    VASurfaceID target;
    /* The frame being put together (slice data) and whether it is shown. */
    uint8_t *frame;
    size_t frame_size, frame_capacity;
    int shown;
    /* The connection to the app, and the frames on their way. */
    int fd;
    int failed;
    uint32_t serial, next_seq, hidden;
    /* Whether the app was told of a refused frame (VREF). */
    int told_refusal;
    struct { uint32_t seq; VASurfaceID surface; } in_flight[IN_FLIGHT];
    uint8_t *picture;
    size_t picture_capacity;
    /* AV1: the bitstream writer (guarded by io), and the frame being put
     * together: its parameters and its tiles in frame. */
    Av1 *av1;
    VADecPictureParameterBufferAV1 av1_picture;
    int have_av1_picture;
    VABufferID slice_parameters;
    Av1Tile *tiles;
    int tile_count, tile_capacity;
    /* H.264: the same for its pictures, with the scaling lists. */
    H264 *h264;
    VAPictureParameterBufferH264 h264_picture;
    VAIQMatrixBufferH264 h264_lists;
    int have_h264_picture, have_h264_lists;
    H264Slice *slices;
    int slice_count, slice_capacity;
    /* HEVC: the same for its pictures. */
    Hevc *hevc;
    VAPictureParameterBufferHEVC hevc_picture;
    VAIQMatrixBufferHEVC hevc_lists;
    int have_hevc_picture, have_hevc_lists;
    HevcSlice *hevc_slices;
    int hevc_slice_count, hevc_slice_capacity;
    pthread_mutex_t io;
} Context;

typedef struct {
    VABufferType type;
    unsigned int size, num_elements;
    uint8_t *data;
    int owned;
} Buffer;

typedef struct {
    VAImage image;
} Image;

typedef struct {
    void *objects[IMAGE + 1][MAX_OBJECTS];
    int heap;
    /* Guards the objects; a context's connection has its own lock. */
    pthread_mutex_t lock;
} Driver;

static int debug_enabled = -1;

static void debug(const char *format, ...) {
    if (debug_enabled < 0) {
        const char *value = getenv("VIRTOLA_VA_DEBUG");
        debug_enabled = value && *value && strcmp(value, "0") != 0;
    }
    if (!debug_enabled) return;
    va_list args;
    va_start(args, format);
    fputs("virtola-va: ", stderr);
    vfprintf(stderr, format, args);
    fputc('\n', stderr);
    va_end(args);
}

static Driver *driver(VADriverContextP ctx) { return ctx->pDriverData; }

static VAGenericID add(VADriverContextP ctx, int kind, void *object) {
    Driver *d = driver(ctx);
    VAGenericID id = VA_INVALID_ID;
    pthread_mutex_lock(&d->lock);
    for (int i = 0; i < MAX_OBJECTS; i++) {
        if (!d->objects[kind][i]) {
            d->objects[kind][i] = object;
            id = ID(kind, i);
            break;
        }
    }
    pthread_mutex_unlock(&d->lock);
    return id;
}

static void *lookup(VADriverContextP ctx, int kind, VAGenericID id, int remove) {
    Driver *d = driver(ctx);
    unsigned index = (id & 0xffffff) - 1;
    if ((int)(id >> 24) != kind || index >= MAX_OBJECTS) return NULL;
    pthread_mutex_lock(&d->lock);
    void *object = d->objects[kind][index];
    if (remove) d->objects[kind][index] = NULL;
    pthread_mutex_unlock(&d->lock);
    return object;
}

static void *find(VADriverContextP ctx, int kind, VAGenericID id) { return lookup(ctx, kind, id, 0); }
static void *take(VADriverContextP ctx, int kind, VAGenericID id) { return lookup(ctx, kind, id, 1); }

static const VAProfile profiles[] = {
    VAProfileVP9Profile0, VAProfileVP9Profile2, VAProfileAV1Profile0,
    VAProfileH264ConstrainedBaseline, VAProfileH264Main, VAProfileH264High, VAProfileHEVCMain,
    VAProfileHEVCMain10,
};
#define PROFILE_COUNT ((int)(sizeof(profiles) / sizeof(profiles[0])))

static int known_profile(VAProfile profile) {
    for (int i = 0; i < PROFILE_COUNT; i++)
        if (profiles[i] == profile) return 1;
    return 0;
}

/* The picture formats of a profile: 8-bit 4:2:0, and 10-bit where the
 * profile has it (VP9 profile 2 also has 12 bits, which is refused). */
static unsigned int rt_formats(VAProfile profile) {
    switch (profile) {
    case VAProfileVP9Profile2: return VA_RT_FORMAT_YUV420_10;
    case VAProfileAV1Profile0:
    case VAProfileHEVCMain10: return VA_RT_FORMAT_YUV420 | VA_RT_FORMAT_YUV420_10;
    default: return VA_RT_FORMAT_YUV420;
    }
}

static VAStatus unimplemented(void) { return VA_STATUS_ERROR_UNIMPLEMENTED; }

/* The connection to the app */

/* Waits up to timeout_ms for the socket to be readable (POLLIN) or
 * writable (POLLOUT); returns the events, 0 on timeout, -1 on error. */
static int wait_socket(int fd, short events, int timeout_ms) {
    struct pollfd p = { .fd = fd, .events = events };
    int n;
    do n = poll(&p, 1, timeout_ms);
    while (n < 0 && errno == EINTR);
    if (n < 0) return -1;
    if (n == 0) return 0;
    if (p.revents & (POLLERR | POLLNVAL)) return -1;
    return p.revents;
}

static int read_full(int fd, void *data, size_t size, int timeout_ms) {
    uint8_t *p = data;
    while (size) {
        int ready = wait_socket(fd, POLLIN, timeout_ms);
        if (ready <= 0) return -1;
        ssize_t n = recv(fd, p, size, 0);
        if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (n <= 0) return -1;
        p += n;
        size -= n;
    }
    return 0;
}

/* Gives up on every frame on its way, so no one waits for it; why is
 * NULL when the context just closes. */
static void fail_context(VADriverContextP ctx, Context *c, const char *why) {
    if (!c->failed && why) debug("decoder failed: %s", why);
    c->failed = 1;
    for (int i = 0; i < IN_FLIGHT; i++) {
        Surface *s = find(ctx, SURFACE, c->in_flight[i].surface);
        if (s && s->owner == c) s->pending = 0;
        c->in_flight[i].surface = VA_INVALID_ID;
    }
}

/* Copies a picture of width x height (NV12 or P010 as the surface is, rows
 * of width samples) into s. */
static void store_picture(Surface *s, const uint8_t *data, int width, int height) {
    int w = width < s->width ? width : s->width;
    int h = height < s->height ? height : s->height;
    size_t row = (size_t)width * s->bytes;
    for (int y = 0; y < h; y++) memcpy(s->map + (size_t)y * s->stride, data + y * row, (size_t)w * s->bytes);
    const uint8_t *uv = data + row * height;
    for (int y = 0; y < (h + 1) / 2; y++)
        memcpy(s->map + s->uv_offset + (size_t)y * s->stride, uv + y * row, (size_t)((w + 1) & ~1) * s->bytes);
}

/* The surface waiting for the picture of frame seq, if any. */
static Surface *picture_for(VADriverContextP ctx, Context *c, uint32_t seq) {
    int slot = seq % IN_FLIGHT;
    if (c->in_flight[slot].seq != seq) return NULL; /* no one waits for it any more */
    Surface *s = find(ctx, SURFACE, c->in_flight[slot].surface);
    c->in_flight[slot].surface = VA_INVALID_ID;
    return s && s->owner == c && s->seq == seq ? s : NULL;
}

/* Takes one message from the app; the caller holds c->io. */
static int receive(VADriverContextP ctx, Context *c, int timeout_ms) {
    uint32_t head[5];
    if (read_full(c->fd, head, 8, timeout_ms) != 0) {
        fail_context(ctx, c, "connection lost");
        return -1;
    }
    if (memcmp(head, "VERR", 4) == 0) {
        char message[256] = "";
        uint32_t n = head[1] < sizeof(message) - 1 ? head[1] : sizeof(message) - 1;
        read_full(c->fd, message, n, PICTURE_TIMEOUT_MS);
        fail_context(ctx, c, message);
        return -1;
    }
    if (memcmp(head, "VPIC", 4) == 0) {
        if (read_full(c->fd, head + 2, 8, PICTURE_TIMEOUT_MS) != 0) {
            fail_context(ctx, c, "connection lost");
            return -1;
        }
        Surface *s = picture_for(ctx, c, head[1]);
        if (s) s->pending = 0;
        return 0;
    }
    if (memcmp(head, "VOUT", 4) != 0 || read_full(c->fd, head + 2, 12, PICTURE_TIMEOUT_MS) != 0) {
        fail_context(ctx, c, "bad message");
        return -1;
    }
    uint32_t seq = head[1], width = head[2], height = head[3], size = head[4];
    if (width == 0 || height == 0 || width > MAX_SIZE || height > MAX_SIZE ||
        size != (width * height + width * ((height + 1) / 2)) * (uint32_t)c->bytes) {
        fail_context(ctx, c, "bad picture size");
        return -1;
    }
    if (size > c->picture_capacity) {
        uint8_t *p = realloc(c->picture, size);
        if (!p) {
            fail_context(ctx, c, "out of memory");
            return -1;
        }
        c->picture = p;
        c->picture_capacity = size;
    }
    if (read_full(c->fd, c->picture, size, PICTURE_TIMEOUT_MS) != 0) {
        fail_context(ctx, c, "connection lost");
        return -1;
    }
    Surface *s = picture_for(ctx, c, seq);
    if (s && s->bytes == c->bytes) {
        store_picture(s, c->picture, width, height);
        s->pending = 0;
    }
    return 0;
}

/* Sends all of data, taking pictures in between so that neither side
 * waits for the other; the caller holds c->io. */
static int send_all(VADriverContextP ctx, Context *c, const void *data, size_t size) {
    const uint8_t *p = data;
    while (size && !c->failed) {
        int ready = wait_socket(c->fd, POLLIN | POLLOUT, PICTURE_TIMEOUT_MS);
        if (ready <= 0) {
            fail_context(ctx, c, "app does not take frames");
            return -1;
        }
        if (ready & POLLIN) {
            if (receive(ctx, c, PICTURE_TIMEOUT_MS) != 0) return -1;
            continue;
        }
        ssize_t n = send(c->fd, p, size, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (n <= 0) {
            fail_context(ctx, c, "connection lost");
            return -1;
        }
        p += n;
        size -= n;
    }
    return c->failed ? -1 : 0;
}

/* Hands the app surface s's dma-buf, so that it writes pictures into it;
 * the caller holds c->io. */
static int share_surface(VADriverContextP ctx, Context *c, VASurfaceID id, Surface *s) {
    uint32_t head[7] = { 0, id, s->width, s->height, s->stride, s->uv_offset, (uint32_t)s->size };
    memcpy(head, "VSRF", 4);
    char control[CMSG_SPACE(sizeof(int))] = { 0 };
    struct iovec v = { head, sizeof(head) };
    struct msghdr m = { .msg_iov = &v, .msg_iovlen = 1, .msg_control = control, .msg_controllen = sizeof(control) };
    struct cmsghdr *cm = CMSG_FIRSTHDR(&m);
    cm->cmsg_level = SOL_SOCKET;
    cm->cmsg_type = SCM_RIGHTS;
    cm->cmsg_len = CMSG_LEN(sizeof(int));
    memcpy(CMSG_DATA(cm), &s->fd, sizeof(int));
    while (!c->failed) {
        int ready = wait_socket(c->fd, POLLIN | POLLOUT, PICTURE_TIMEOUT_MS);
        if (ready <= 0) {
            fail_context(ctx, c, "app does not take frames");
            return -1;
        }
        if (ready & POLLIN) {
            if (receive(ctx, c, PICTURE_TIMEOUT_MS) != 0) return -1;
            continue;
        }
        ssize_t n = sendmsg(c->fd, &m, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN)) continue;
        if (n <= 0) {
            fail_context(ctx, c, "connection lost");
            return -1;
        }
        s->shared_with = c->serial;
        /* The rest, if the socket took only part of it, without the dma-buf again. */
        return send_all(ctx, c, (uint8_t *)head + n, sizeof(head) - n);
    }
    return -1;
}

/* Tells the app, once per connection, that a frame was refused and why
 * (for its report of what the machine decodes in hardware); the caller
 * holds c->io. */
static void tell_refusal(VADriverContextP ctx, Context *c, const char *why) {
    debug("frame %u not decoded: %s", c->next_seq, why);
    if (c->told_refusal || c->failed || c->fd < 0) return;
    c->told_refusal = 1;
    size_t n = strlen(why);
    if (n > 200) n = 200;
    uint32_t head[2] = { 0, (uint32_t)n };
    memcpy(head, "VREF", 4);
    if (send_all(ctx, c, head, sizeof(head)) == 0) send_all(ctx, c, why, n);
}

/* Sends one frame, whose picture goes to surface picture (VA_INVALID_ID:
 * it gives none); the caller holds c->io. */
static int send_frame(VADriverContextP ctx, Context *c, VASurfaceID picture, const void *data, size_t size) {
    uint32_t seq = c->next_seq++;
    int slot = seq % IN_FLIGHT;
    /* A frame still on its way in this slot is given up on. */
    Surface *old = find(ctx, SURFACE, c->in_flight[slot].surface);
    if (old && old->owner == c && old->seq == c->in_flight[slot].seq) old->pending = 0;
    Surface *s = picture == VA_INVALID_ID ? NULL : find(ctx, SURFACE, picture);
    if (s && s->shared_with != c->serial && share_surface(ctx, c, picture, s) != 0) return -1;
    if (s) {
        s->owner = c;
        s->seq = seq;
        s->pending = 1;
    }
    c->in_flight[slot].seq = seq;
    c->in_flight[slot].surface = s ? picture : VA_INVALID_ID;
    uint32_t head[5] = { 0, seq, s ? 1u : 0u, (uint32_t)size, s ? picture : VA_INVALID_ID };
    memcpy(head, "VFRM", 4);
    if (seq % 300 == 0) debug("frame %u (%zu bytes)", seq, size);
    return send_all(ctx, c, head, sizeof(head)) == 0 && send_all(ctx, c, data, size) == 0 ? 0 : -1;
}

/* The reference slot a VP9 frame (profile 0 or 2) is stored in, from its
 * uncompressed header (VP9 specification, section 6.2), or -1 if it is
 * stored in none; *profile tells which. */
static int vp9_stored_slot(const uint8_t *data, size_t size, int *profile) {
    Reader r = { .data = data, .size = size, .raw = 1 };
    if (get(&r, 2) != 2) return -1; /* frame_marker */
    *profile = get_bit(&r);
    *profile |= get_bit(&r) << 1;
    if ((*profile != 0 && *profile != 2) || get_bit(&r)) return -1; /* show_existing_frame */
    int key = get_bit(&r) == 0;                   /* frame_type */
    int show = get_bit(&r);
    int error_resilient = get_bit(&r);
    unsigned int refresh = 0xff;
    if (!key) {
        int intra_only = show ? 0 : get_bit(&r);
        if (!error_resilient) get(&r, 2); /* reset_frame_context */
        if (intra_only) {
            if (get(&r, 24) != 0x498342) return -1; /* frame_sync_code */
            if (*profile == 2) {
                get_bit(&r);                    /* ten_or_twelve_bit */
                if (get(&r, 3) != 7) get_bit(&r); /* color_space, color_range unless sRGB */
            }
        }
        refresh = get(&r, 8);
    }
    return r.failed || !refresh ? -1 : __builtin_ctz(refresh);
}

static int connect_app(const char *codec, int width, int height, int bits, int *progressive_only) {
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    strncpy(address.sun_path, SOCKET_PATH, sizeof(address.sun_path) - 1);
    if (fd < 0 || connect(fd, (struct sockaddr *)&address, sizeof(address)) != 0) {
        debug("cannot reach the app at %s: %s", SOCKET_PATH, strerror(errno));
        if (fd >= 0) close(fd);
        return -1;
    }
    char line[128];
    int n = snprintf(line, sizeof(line), "START %s %d %d %d\n", codec, width, height, bits);
    if (send(fd, line, n, MSG_NOSIGNAL) != n) goto fail;
    /* The answer: one line, once the decoder is open. */
    for (n = 0; n < (int)sizeof(line) - 1; n++) {
        if (read_full(fd, line + n, 1, 5000) != 0) goto fail;
        if (line[n] == '\n') break;
    }
    line[n] = 0;
    *progressive_only = strcmp(line, "OK progressive") == 0;
    if (strcmp(line, "OK") != 0 && !*progressive_only) {
        debug("app: %s", line);
        goto fail;
    }
    return fd;
fail:
    close(fd);
    return -1;
}

typedef struct {
    VADriverContextP ctx;
    Context *c;
} Sender;

/* av1.c's way out; the caller holds c->io. */
static int send_unit(void *opaque, const Av1Unit *unit) {
    Sender *to = opaque;
    return send_frame(to->ctx, to->c, unit->picture, unit->data, unit->size);
}

/* Waits until surface s has its picture (or never will). An AV1 frame not
 * shown yet is shown now: the program syncs it to show it. */
static void await_picture(VADriverContextP ctx, VASurfaceID id, Surface *s) {
    Context *c = s->owner;
    if (!c || (!s->pending && !c->av1)) return;
    pthread_mutex_lock(&c->io);
    Sender to = { ctx, c };
    if (!s->pending && c->av1 && !c->failed && av1_show(c->av1, id, send_unit, &to) == 1)
        debug("showing frame %#x decoded earlier", id);
    while (s->pending && !c->failed) {
        if (receive(ctx, c, PICTURE_TIMEOUT_MS) != 0) break;
    }
    s->pending = 0;
    pthread_mutex_unlock(&c->io);
}

/* Configurations */

static VAStatus query_config_profiles(VADriverContextP ctx, VAProfile *list, int *count) {
    (void)ctx;
    memcpy(list, profiles, sizeof(profiles));
    *count = PROFILE_COUNT;
    return VA_STATUS_SUCCESS;
}

static VAStatus query_config_entrypoints(VADriverContextP ctx, VAProfile profile,
                                         VAEntrypoint *list, int *count) {
    (void)ctx;
    if (!known_profile(profile)) return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
    list[0] = VAEntrypointVLD;
    *count = 1;
    return VA_STATUS_SUCCESS;
}

static void fill_attribute(VAProfile profile, VAConfigAttrib *attrib) {
    switch (attrib->type) {
    case VAConfigAttribRTFormat: attrib->value = rt_formats(profile); break;
    case VAConfigAttribDecSliceMode: attrib->value = VA_DEC_SLICE_MODE_NORMAL; break;
    case VAConfigAttribMaxPictureWidth:
    case VAConfigAttribMaxPictureHeight: attrib->value = MAX_SIZE; break;
    default: attrib->value = VA_ATTRIB_NOT_SUPPORTED; break;
    }
}

static VAStatus get_config_attributes(VADriverContextP ctx, VAProfile profile,
                                      VAEntrypoint entrypoint, VAConfigAttrib *list, int count) {
    (void)ctx;
    if (!known_profile(profile)) return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
    if (entrypoint != VAEntrypointVLD) return VA_STATUS_ERROR_UNSUPPORTED_ENTRYPOINT;
    for (int i = 0; i < count; i++) fill_attribute(profile, &list[i]);
    return VA_STATUS_SUCCESS;
}

static VAStatus create_config(VADriverContextP ctx, VAProfile profile, VAEntrypoint entrypoint,
                              VAConfigAttrib *list, int count, VAConfigID *id) {
    if (!known_profile(profile)) return VA_STATUS_ERROR_UNSUPPORTED_PROFILE;
    if (entrypoint != VAEntrypointVLD) return VA_STATUS_ERROR_UNSUPPORTED_ENTRYPOINT;
    for (int i = 0; i < count; i++)
        if (list[i].type == VAConfigAttribRTFormat && !(list[i].value & rt_formats(profile)))
            return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
    Config *config = calloc(1, sizeof(*config));
    if (!config) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    config->profile = profile;
    config->entrypoint = entrypoint;
    *id = add(ctx, CONFIG, config);
    debug("CreateConfig profile %d -> %#x", profile, *id);
    return *id == VA_INVALID_ID ? (free(config), VA_STATUS_ERROR_ALLOCATION_FAILED) : VA_STATUS_SUCCESS;
}

static VAStatus destroy_config(VADriverContextP ctx, VAConfigID id) {
    void *config = take(ctx, CONFIG, id);
    if (!config) return VA_STATUS_ERROR_INVALID_CONFIG;
    free(config);
    return VA_STATUS_SUCCESS;
}

static VAStatus query_config_attributes(VADriverContextP ctx, VAConfigID id, VAProfile *profile,
                                        VAEntrypoint *entrypoint, VAConfigAttrib *list, int *count) {
    Config *config = find(ctx, CONFIG, id);
    if (!config) return VA_STATUS_ERROR_INVALID_CONFIG;
    *profile = config->profile;
    *entrypoint = config->entrypoint;
    list[0].type = VAConfigAttribRTFormat;
    list[0].value = rt_formats(config->profile);
    *count = 1;
    return VA_STATUS_SUCCESS;
}

/* Surfaces */

static void free_surface(Surface *surface) {
    if (!surface) return;
    if (surface->map && surface->map != MAP_FAILED) munmap(surface->map, surface->size);
    if (surface->fd >= 0) close(surface->fd);
    free(surface);
}

static Surface *new_surface(VADriverContextP ctx, int width, int height, int bytes) {
    struct dma_heap_allocation_data alloc = { .fd_flags = O_RDWR | O_CLOEXEC };
    Surface *surface = calloc(1, sizeof(*surface));
    if (!surface) return NULL;
    surface->fd = -1;
    surface->width = width;
    surface->height = height;
    surface->bytes = bytes;
    surface->stride = (width * bytes + PITCH_ALIGN - 1) & ~(PITCH_ALIGN - 1);
    surface->uv_offset = surface->stride * ((height + 31) & ~31);
    surface->size = ((size_t)surface->uv_offset + (size_t)surface->stride * ((height + 1) / 2) + 4095) &
                    ~(size_t)4095;
    alloc.len = surface->size;
    if (driver(ctx)->heap >= 0 && ioctl(driver(ctx)->heap, DMA_HEAP_IOCTL_ALLOC, &alloc) == 0) {
        surface->fd = alloc.fd;
    } else {
        /* Without a dma heap, programs that read pictures back (vaGetImage)
         * still work; exported surfaces are then no dma-bufs. */
        debug("dma-buf of %zu bytes failed (%s), using memory", surface->size, strerror(errno));
        surface->fd = memfd_create("virtola-va", MFD_CLOEXEC);
        if (surface->fd < 0 || ftruncate(surface->fd, surface->size) != 0) {
            free_surface(surface);
            return NULL;
        }
    }
    surface->map = mmap(NULL, surface->size, PROT_READ | PROT_WRITE, MAP_SHARED, surface->fd, 0);
    if (surface->map == MAP_FAILED) {
        free_surface(surface);
        return NULL;
    }
    /* Black: Y 16, U and V 128 (in P010, the top bits of each sample). */
    if (bytes == 1) {
        memset(surface->map, 16, surface->uv_offset);
        memset(surface->map + surface->uv_offset, 128, surface->size - surface->uv_offset);
    } else {
        uint16_t *p = (uint16_t *)surface->map;
        size_t luma = surface->uv_offset / 2, all = surface->size / 2;
        for (size_t i = 0; i < luma; i++) p[i] = 16 << 8;
        for (size_t i = luma; i < all; i++) p[i] = 128 << 8;
    }
    return surface;
}

static VAStatus destroy_surfaces(VADriverContextP ctx, VASurfaceID *list, int count) {
    for (int i = 0; i < count; i++) free_surface(take(ctx, SURFACE, list[i]));
    return VA_STATUS_SUCCESS;
}

static VAStatus create_surfaces2(VADriverContextP ctx, unsigned int format, unsigned int width,
                                 unsigned int height, VASurfaceID *list, unsigned int count,
                                 VASurfaceAttrib *attribs, unsigned int attrib_count) {
    int bytes = format & VA_RT_FORMAT_YUV420 ? 1 : format & VA_RT_FORMAT_YUV420_10 ? 2 : 0;
    for (unsigned int i = 0; i < attrib_count; i++) {
        if (attribs[i].type != VASurfaceAttribPixelFormat) continue;
        int fourcc = attribs[i].value.value.i;
        bytes = fourcc == VA_FOURCC_NV12 ? 1 : fourcc == VA_FOURCC_P010 ? 2 : 0;
    }
    if (!bytes) return VA_STATUS_ERROR_UNSUPPORTED_RT_FORMAT;
    if (width == 0 || height == 0 || width > MAX_SIZE || height > MAX_SIZE)
        return VA_STATUS_ERROR_RESOLUTION_NOT_SUPPORTED;
    for (unsigned int i = 0; i < count; i++) {
        Surface *surface = new_surface(ctx, width, height, bytes);
        list[i] = surface ? add(ctx, SURFACE, surface) : VA_INVALID_ID;
        if (list[i] == VA_INVALID_ID) {
            free_surface(surface);
            destroy_surfaces(ctx, list, i);
            return VA_STATUS_ERROR_ALLOCATION_FAILED;
        }
    }
    debug("CreateSurfaces %ux%u x%u (%d bits)", width, height, count, bytes == 2 ? 10 : 8);
    return VA_STATUS_SUCCESS;
}

static VAStatus create_surfaces(VADriverContextP ctx, int width, int height, int format,
                                int count, VASurfaceID *list) {
    return create_surfaces2(ctx, format, width, height, list, count, NULL, 0);
}

static VAStatus query_surface_attributes(VADriverContextP ctx, VAConfigID id,
                                         VASurfaceAttrib *list, unsigned int *count) {
    Config *config = find(ctx, CONFIG, id);
    if (!config) return VA_STATUS_ERROR_INVALID_CONFIG;
    unsigned int formats = rt_formats(config->profile);
    VASurfaceAttrib attribs[] = {
        { VASurfaceAttribPixelFormat, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE,
          { VAGenericValueTypeInteger, { .i = formats & VA_RT_FORMAT_YUV420 ? VA_FOURCC_NV12 : VA_FOURCC_P010 } } },
        { VASurfaceAttribPixelFormat, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE,
          { VAGenericValueTypeInteger, { .i = VA_FOURCC_P010 } } },
        { VASurfaceAttribMemoryType, VA_SURFACE_ATTRIB_GETTABLE | VA_SURFACE_ATTRIB_SETTABLE,
          { VAGenericValueTypeInteger,
            { .i = VA_SURFACE_ATTRIB_MEM_TYPE_VA | VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2 } } },
        { VASurfaceAttribMinWidth, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = 16 } } },
        { VASurfaceAttribMinHeight, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = 16 } } },
        { VASurfaceAttribMaxWidth, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = MAX_SIZE } } },
        { VASurfaceAttribMaxHeight, VA_SURFACE_ATTRIB_GETTABLE, { VAGenericValueTypeInteger, { .i = MAX_SIZE } } },
    };
    unsigned int n = sizeof(attribs) / sizeof(attribs[0]);
    /* The second pixel format only where there are both. */
    if (formats != (VA_RT_FORMAT_YUV420 | VA_RT_FORMAT_YUV420_10)) {
        memmove(&attribs[1], &attribs[2], sizeof(attribs) - 2 * sizeof(attribs[0]));
        n--;
    }
    if (!list) {
        *count = n;
        return VA_STATUS_SUCCESS;
    }
    if (*count < n) {
        *count = n;
        return VA_STATUS_ERROR_MAX_NUM_EXCEEDED;
    }
    memcpy(list, attribs, n * sizeof(attribs[0]));
    *count = n;
    return VA_STATUS_SUCCESS;
}

static VAStatus sync_surface(VADriverContextP ctx, VASurfaceID id) {
    Surface *s = find(ctx, SURFACE, id);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    await_picture(ctx, id, s);
    return VA_STATUS_SUCCESS;
}

static VAStatus sync_surface2(VADriverContextP ctx, VASurfaceID id, uint64_t timeout) {
    (void)timeout;
    return sync_surface(ctx, id);
}

static VAStatus query_surface_status(VADriverContextP ctx, VASurfaceID id, VASurfaceStatus *status) {
    Surface *s = find(ctx, SURFACE, id);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    *status = s->pending ? VASurfaceRendering : VASurfaceReady;
    return VA_STATUS_SUCCESS;
}

static VAStatus export_surface_handle(VADriverContextP ctx, VASurfaceID id, uint32_t mem_type,
                                      uint32_t flags, void *descriptor) {
    Surface *surface = find(ctx, SURFACE, id);
    if (!surface) return VA_STATUS_ERROR_INVALID_SURFACE;
    if (mem_type != VA_SURFACE_ATTRIB_MEM_TYPE_DRM_PRIME_2) return VA_STATUS_ERROR_UNSUPPORTED_MEMORY_TYPE;
    VADRMPRIMESurfaceDescriptor *d = descriptor;
    memset(d, 0, sizeof(*d));
    int p010 = surface->bytes == 2;
    d->fourcc = p010 ? VA_FOURCC_P010 : VA_FOURCC_NV12;
    d->width = surface->width;
    d->height = surface->height;
    d->num_objects = 1;
    d->objects[0].fd = fcntl(surface->fd, F_DUPFD_CLOEXEC, 0);
    if (d->objects[0].fd < 0) return VA_STATUS_ERROR_OPERATION_FAILED;
    d->objects[0].size = surface->size;
    d->objects[0].drm_format_modifier = DRM_FORMAT_MOD_LINEAR;
    if (flags & VA_EXPORT_SURFACE_SEPARATE_LAYERS) {
        d->num_layers = 2;
        d->layers[0] = (typeof(d->layers[0])){ p010 ? DRM_FORMAT_R16 : DRM_FORMAT_R8, 1, { 0 }, { 0 },
                                               { surface->stride } };
        d->layers[1] = (typeof(d->layers[1])){ p010 ? DRM_FORMAT_GR1616 : DRM_FORMAT_GR88, 1, { 0 },
                                               { surface->uv_offset },
                                               { surface->stride } };
    } else {
        d->num_layers = 1;
        d->layers[0] = (typeof(d->layers[0])){ p010 ? DRM_FORMAT_P010 : DRM_FORMAT_NV12, 2, { 0, 0 },
                                               { 0, surface->uv_offset },
                                               { surface->stride, surface->stride } };
    }
    debug("ExportSurfaceHandle %#x flags %#x", id, flags);
    return VA_STATUS_SUCCESS;
}

/* Contexts and decoding */

static void free_context(VADriverContextP ctx, Context *c) {
    if (!c) return;
    if (c->fd >= 0) {
        pthread_mutex_lock(&c->io);
        fail_context(ctx, c, NULL);
        pthread_mutex_unlock(&c->io);
        close(c->fd);
        debug("context closed after %u frames, %u hidden", c->next_seq, c->hidden);
        if (c->av1) {
            unsigned int decoded, twice;
            av1_counts(c->av1, &decoded, &twice);
            debug("AV1: %u frames decoded, %u of them a second time", decoded, twice);
        }
    }
    /* Surfaces outlive their context. */
    Driver *d = driver(ctx);
    pthread_mutex_lock(&d->lock);
    for (int i = 0; i < MAX_OBJECTS; i++) {
        Surface *s = d->objects[SURFACE][i];
        if (s && s->owner == c) s->owner = NULL;
    }
    pthread_mutex_unlock(&d->lock);
    pthread_mutex_destroy(&c->io);
    av1_free(c->av1);
    free(c->tiles);
    h264_free(c->h264);
    free(c->slices);
    hevc_free(c->hevc);
    free(c->hevc_slices);
    free(c->frame);
    free(c->picture);
    free(c);
}

/* Connects context c to the app, for pictures of c->bytes; a new serial,
 * so that surfaces are shared again. 0 if it is connected. */
static int connect_context(Context *c) {
    static uint32_t serials;
    c->serial = __atomic_add_fetch(&serials, 1, __ATOMIC_RELAXED);
    c->told_refusal = 0;
    int progressive_only = 0;
    c->fd = connect_app(c->codec, c->width, c->height, c->bytes == 2 ? 10 : 8, &progressive_only);
    if (c->h264) h264_progressive_only(c->h264, progressive_only);
    c->failed = c->fd < 0;
    return c->fd < 0 ? -1 : 0;
}

static VAStatus create_context(VADriverContextP ctx, VAConfigID config_id, int width, int height,
                               int flag, VASurfaceID *targets, int count, VAContextID *id) {
    (void)flag;
    Config *config = find(ctx, CONFIG, config_id);
    if (!config) return VA_STATUS_ERROR_INVALID_CONFIG;
    Context *c = calloc(1, sizeof(*c));
    if (!c) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    pthread_mutex_init(&c->io, NULL);
    c->fd = -1;
    c->profile = config->profile;
    c->width = width;
    c->height = height;
    c->target = VA_INVALID_ID;
    for (int i = 0; i < IN_FLIGHT; i++) c->in_flight[i].surface = VA_INVALID_ID;
    c->slice_parameters = VA_INVALID_ID;
    /* The depth of the pictures: that of the surfaces they go to, if the
     * program names them, else what the profile has. */
    Surface *first = count > 0 && targets ? find(ctx, SURFACE, targets[0]) : NULL;
    c->bytes = first ? first->bytes : rt_formats(config->profile) & VA_RT_FORMAT_YUV420 ? 1 : 2;
    const char *codec = "vp9";
    if (config->profile == VAProfileAV1Profile0) {
        codec = "av1";
        c->av1 = av1_new(width, height);
    } else if (config->profile == VAProfileHEVCMain || config->profile == VAProfileHEVCMain10) {
        codec = "hevc";
        c->hevc = hevc_new();
    } else if (config->profile != VAProfileVP9Profile0 && config->profile != VAProfileVP9Profile2) {
        codec = "h264";
        c->h264 = h264_new();
    }
    if (strcmp(codec, "vp9") != 0 && !c->av1 && !c->h264 && !c->hevc) {
        free_context(ctx, c);
        return VA_STATUS_ERROR_ALLOCATION_FAILED;
    }
    c->codec = codec;
    if (connect_context(c) != 0) {
        /* The program then decodes some other way. */
        free_context(ctx, c);
        return VA_STATUS_ERROR_OPERATION_FAILED;
    }
    *id = add(ctx, CONTEXT, c);
    debug("CreateContext %dx%d (%d bits) -> %#x", width, height, c->bytes == 2 ? 10 : 8, *id);
    if (*id == VA_INVALID_ID) {
        free_context(ctx, c);
        return VA_STATUS_ERROR_ALLOCATION_FAILED;
    }
    return VA_STATUS_SUCCESS;
}

static VAStatus destroy_context(VADriverContextP ctx, VAContextID id) {
    Context *c = take(ctx, CONTEXT, id);
    if (!c) return VA_STATUS_ERROR_INVALID_CONTEXT;
    free_context(ctx, c);
    return VA_STATUS_SUCCESS;
}

static VAStatus begin_picture(VADriverContextP ctx, VAContextID id, VASurfaceID target) {
    Context *context = find(ctx, CONTEXT, id);
    if (!context) return VA_STATUS_ERROR_INVALID_CONTEXT;
    Surface *s = find(ctx, SURFACE, target);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    if (s->bytes != context->bytes) {
        /* Pictures of another depth than the context was made for (the
         * program named no surfaces then): the app decodes them anew. */
        pthread_mutex_lock(&context->io);
        fail_context(ctx, context, NULL);
        close(context->fd);
        context->fd = -1;
        context->bytes = s->bytes;
        int failed = connect_context(context);
        pthread_mutex_unlock(&context->io);
        debug("context %#x now %d bits%s", id, s->bytes == 2 ? 10 : 8, failed ? ": no decoder" : "");
        if (failed) return VA_STATUS_ERROR_OPERATION_FAILED;
    }
    context->target = target;
    context->frame_size = 0;
    context->shown = 1;
    context->have_av1_picture = 0;
    context->tile_count = 0;
    context->have_h264_picture = 0;
    context->have_h264_lists = 0;
    context->slice_count = 0;
    context->have_hevc_picture = 0;
    context->have_hevc_lists = 0;
    context->hevc_slice_count = 0;
    context->slice_parameters = VA_INVALID_ID;
    return VA_STATUS_SUCCESS;
}

static int append_frame(Context *c, const void *data, size_t size) {
    if (c->frame_size + size > c->frame_capacity) {
        size_t capacity = (c->frame_size + size) * 2;
        uint8_t *p = realloc(c->frame, capacity);
        if (!p) return -1;
        c->frame = p;
        c->frame_capacity = capacity;
    }
    memcpy(c->frame + c->frame_size, data, size);
    c->frame_size += size;
    return 0;
}

/* AV1 slice data holds tiles, which the slice parameters before it place. */
static VAStatus add_av1_tiles(VADriverContextP ctx, Context *c, const Buffer *data, size_t size) {
    Buffer *b = find(ctx, BUFFER, c->slice_parameters);
    if (!b || b->type != VASliceParameterBufferType || b->size < sizeof(VASliceParameterBufferAV1) ||
        !c->have_av1_picture)
        return VA_STATUS_ERROR_INVALID_BUFFER;
    size_t base = c->frame_size;
    if (append_frame(c, data->data, size) != 0) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    unsigned int n = b->num_elements ? b->num_elements : 1;
    for (unsigned int i = 0; i < n; i++) {
        const VASliceParameterBufferAV1 *t = (const void *)(b->data + (size_t)i * b->size);
        if ((size_t)t->slice_data_offset + t->slice_data_size > size || t->tile_column >= c->av1_picture.tile_cols)
            return VA_STATUS_ERROR_INVALID_PARAMETER;
        if (c->tile_count == c->tile_capacity) {
            int capacity = c->tile_capacity * 2 + 16;
            Av1Tile *p = realloc(c->tiles, capacity * sizeof(*p));
            if (!p) return VA_STATUS_ERROR_ALLOCATION_FAILED;
            c->tiles = p;
            c->tile_capacity = capacity;
        }
        c->tiles[c->tile_count++] = (Av1Tile){ (uint32_t)t->tile_row * c->av1_picture.tile_cols + t->tile_column,
                                               (uint32_t)(base + t->slice_data_offset), t->slice_data_size };
    }
    return VA_STATUS_SUCCESS;
}

/* H.264 slice data holds whole slice NAL units, which the slice
 * parameters before it place. */
static VAStatus add_h264_slices(VADriverContextP ctx, Context *c, const Buffer *data, size_t size) {
    Buffer *b = find(ctx, BUFFER, c->slice_parameters);
    if (!b || b->type != VASliceParameterBufferType || b->size < sizeof(VASliceParameterBufferH264))
        return VA_STATUS_ERROR_INVALID_BUFFER;
    size_t base = c->frame_size;
    if (append_frame(c, data->data, size) != 0) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    unsigned int n = b->num_elements ? b->num_elements : 1;
    for (unsigned int i = 0; i < n; i++) {
        const VASliceParameterBufferH264 *t = (const void *)(b->data + (size_t)i * b->size);
        if ((size_t)t->slice_data_offset + t->slice_data_size > size) return VA_STATUS_ERROR_INVALID_PARAMETER;
        if (c->slice_count == c->slice_capacity) {
            int capacity = c->slice_capacity * 2 + 16;
            H264Slice *p = realloc(c->slices, capacity * sizeof(*p));
            if (!p) return VA_STATUS_ERROR_ALLOCATION_FAILED;
            c->slices = p;
            c->slice_capacity = capacity;
        }
        c->slices[c->slice_count++] = (H264Slice){ (uint32_t)(base + t->slice_data_offset), t->slice_data_size, *t };
    }
    return VA_STATUS_SUCCESS;
}

/* HEVC slice data holds whole slice segment NAL units, which the slice
 * parameters before it place. */
static VAStatus add_hevc_slices(VADriverContextP ctx, Context *c, const Buffer *data, size_t size) {
    Buffer *b = find(ctx, BUFFER, c->slice_parameters);
    if (!b || b->type != VASliceParameterBufferType || b->size < sizeof(VASliceParameterBufferHEVC))
        return VA_STATUS_ERROR_INVALID_BUFFER;
    size_t base = c->frame_size;
    if (append_frame(c, data->data, size) != 0) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    unsigned int n = b->num_elements ? b->num_elements : 1;
    for (unsigned int i = 0; i < n; i++) {
        const VASliceParameterBufferHEVC *t = (const void *)(b->data + (size_t)i * b->size);
        if ((size_t)t->slice_data_offset + t->slice_data_size > size) return VA_STATUS_ERROR_INVALID_PARAMETER;
        if (c->hevc_slice_count == c->hevc_slice_capacity) {
            int capacity = c->hevc_slice_capacity * 2 + 16;
            HevcSlice *p = realloc(c->hevc_slices, capacity * sizeof(*p));
            if (!p) return VA_STATUS_ERROR_ALLOCATION_FAILED;
            c->hevc_slices = p;
            c->hevc_slice_capacity = capacity;
        }
        c->hevc_slices[c->hevc_slice_count++] =
            (HevcSlice){ (uint32_t)(base + t->slice_data_offset), t->slice_data_size, *t };
    }
    return VA_STATUS_SUCCESS;
}

/* VP9 hands over the whole frame as slice data; the picture parameters
 * tell whether it is shown. AV1 hands over tiles. */
static VAStatus render_picture(VADriverContextP ctx, VAContextID id, VABufferID *buffers, int count) {
    Context *c = find(ctx, CONTEXT, id);
    if (!c) return VA_STATUS_ERROR_INVALID_CONTEXT;
    for (int i = 0; i < count; i++) {
        Buffer *b = find(ctx, BUFFER, buffers[i]);
        if (!b) return VA_STATUS_ERROR_INVALID_BUFFER;
        size_t size = (size_t)b->size * (b->num_elements ? b->num_elements : 1);
        if (c->hevc) {
            if (b->type == VAPictureParameterBufferType && size >= sizeof(VAPictureParameterBufferHEVC)) {
                memcpy(&c->hevc_picture, b->data, sizeof(c->hevc_picture));
                c->have_hevc_picture = 1;
            } else if (b->type == VAIQMatrixBufferType && size >= sizeof(VAIQMatrixBufferHEVC)) {
                memcpy(&c->hevc_lists, b->data, sizeof(c->hevc_lists));
                c->have_hevc_lists = 1;
            } else if (b->type == VASliceParameterBufferType) {
                c->slice_parameters = buffers[i];
            } else if (b->type == VASliceDataBufferType) {
                VAStatus status = add_hevc_slices(ctx, c, b, size);
                if (status != VA_STATUS_SUCCESS) return status;
            }
        } else if (c->h264) {
            if (b->type == VAPictureParameterBufferType && size >= sizeof(VAPictureParameterBufferH264)) {
                memcpy(&c->h264_picture, b->data, sizeof(c->h264_picture));
                c->have_h264_picture = 1;
            } else if (b->type == VAIQMatrixBufferType && size >= sizeof(VAIQMatrixBufferH264)) {
                memcpy(&c->h264_lists, b->data, sizeof(c->h264_lists));
                c->have_h264_lists = 1;
            } else if (b->type == VASliceParameterBufferType) {
                c->slice_parameters = buffers[i];
            } else if (b->type == VASliceDataBufferType) {
                VAStatus status = add_h264_slices(ctx, c, b, size);
                if (status != VA_STATUS_SUCCESS) return status;
            }
        } else if (c->av1) {
            if (b->type == VAPictureParameterBufferType && size >= sizeof(VADecPictureParameterBufferAV1)) {
                memcpy(&c->av1_picture, b->data, sizeof(c->av1_picture));
                c->have_av1_picture = 1;
            } else if (b->type == VASliceParameterBufferType) {
                c->slice_parameters = buffers[i];
            } else if (b->type == VASliceDataBufferType) {
                VAStatus status = add_av1_tiles(ctx, c, b, size);
                if (status != VA_STATUS_SUCCESS) return status;
            }
        } else if (b->type == VAPictureParameterBufferType && size >= sizeof(VADecPictureParameterBufferVP9)) {
            const VADecPictureParameterBufferVP9 *p = (const void *)b->data;
            c->shown = p->pic_fields.bits.show_frame;
        } else if (b->type == VASliceDataBufferType) {
            if (append_frame(c, b->data, size) != 0) return VA_STATUS_ERROR_ALLOCATION_FAILED;
        }
    }
    return VA_STATUS_SUCCESS;
}

static VAStatus end_picture(VADriverContextP ctx, VAContextID id) {
    Context *c = find(ctx, CONTEXT, id);
    if (!c) return VA_STATUS_ERROR_INVALID_CONTEXT;
    VASurfaceID target = c->target;
    Surface *s = find(ctx, SURFACE, target);
    c->target = VA_INVALID_ID;
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    if (c->av1   ? !c->have_av1_picture
        : c->h264 ? !c->have_h264_picture || !c->slice_count
        : c->hevc ? !c->have_hevc_picture || !c->hevc_slice_count
                  : c->frame_size == 0)
        return VA_STATUS_SUCCESS;

    pthread_mutex_lock(&c->io);
    if (c->failed) {
        pthread_mutex_unlock(&c->io);
        return VA_STATUS_ERROR_DECODING_ERROR;
    }
    int ok = 1;
    if (c->hevc) {
        const uint8_t *unit;
        size_t size;
        const char *error = NULL;
        if (hevc_picture(c->hevc, &c->hevc_picture, c->have_hevc_lists ? &c->hevc_lists : NULL, c->hevc_slices,
                         c->hevc_slice_count, c->frame, &unit, &size, &error) == 0) {
            ok = send_frame(ctx, c, target, unit, size) == 0;
        } else {
            s->owner = c;
            s->pending = 0;
            tell_refusal(ctx, c, error);
            ok = 0;
        }
    } else if (c->h264) {
        const uint8_t *unit;
        size_t size;
        const char *error = NULL;
        int result = h264_picture(c->h264, &c->h264_picture, c->have_h264_lists ? &c->h264_lists : NULL, c->slices,
                                  c->slice_count, c->frame, &unit, &size, &error);
        if (result == 1) {
            ok = send_frame(ctx, c, target, unit, size) == 0;
        } else {
            /* The first field of a frame: its picture comes with the second. */
            s->owner = c;
            s->pending = 0;
            /* Refused: an error, so that the program decodes some other way
             * rather than show nothing. */
            if (result < 0) {
                tell_refusal(ctx, c, error);
                ok = 0;
            }
        }
    } else if (c->av1) {
        const VADecPictureParameterBufferAV1 *p = &c->av1_picture;
        VASurfaceID display = p->current_display_picture != VA_INVALID_ID ? p->current_display_picture : target;
        Surface *d = find(ctx, SURFACE, display);
        /* Its picture comes when it is shown, which may be later
         * (av1_show from await_picture). */
        if (d) {
            d->owner = c;
            d->pending = 0;
        }
        if (!p->pic_info_fields.bits.show_frame) c->hidden++;
        Sender to = { ctx, c };
        const char *error = NULL;
        if (av1_frame(c->av1, p, c->tiles, c->tile_count, c->frame, send_unit, &to, &error) != 0) {
            if (!c->failed) tell_refusal(ctx, c, error ? error : "not decoded");
            ok = !c->failed;
        }
    } else {
        if (!c->shown) {
            s->owner = c;
            s->pending = 0;
            c->hidden++;
        }
        ok = send_frame(ctx, c, c->shown ? target : VA_INVALID_ID, c->frame, c->frame_size) == 0;
        /* A hidden frame: shown at once, its picture into its surface. */
        int profile = 0;
        int slot = ok && !c->shown ? vp9_stored_slot(c->frame, c->frame_size, &profile) : -1;
        if (slot >= 0) {
            /* frame_marker 2, profile (low bit, high bit), show_existing_frame, slot */
            const uint8_t show_existing = 0x80 | (profile & 1) << 5 | (profile >> 1) << 4 | 0x08 | slot;
            ok = send_frame(ctx, c, target, &show_existing, 1) == 0;
        }
    }
    pthread_mutex_unlock(&c->io);
    return ok ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_DECODING_ERROR;
}

/* Buffers */

static VAStatus create_buffer(VADriverContextP ctx, VAContextID context, VABufferType type,
                              unsigned int size, unsigned int num_elements, void *data,
                              VABufferID *id) {
    (void)context;
    Buffer *buffer = calloc(1, sizeof(*buffer));
    size_t total = (size_t)size * (num_elements ? num_elements : 1);
    if (!buffer || !(buffer->data = malloc(total ? total : 1))) {
        free(buffer);
        return VA_STATUS_ERROR_ALLOCATION_FAILED;
    }
    buffer->type = type;
    buffer->size = size;
    buffer->num_elements = num_elements;
    buffer->owned = 1;
    if (data) memcpy(buffer->data, data, total);
    *id = add(ctx, BUFFER, buffer);
    if (*id == VA_INVALID_ID) {
        free(buffer->data);
        free(buffer);
        return VA_STATUS_ERROR_ALLOCATION_FAILED;
    }
    return VA_STATUS_SUCCESS;
}

static VAStatus buffer_set_num_elements(VADriverContextP ctx, VABufferID id, unsigned int n) {
    Buffer *buffer = find(ctx, BUFFER, id);
    if (!buffer) return VA_STATUS_ERROR_INVALID_BUFFER;
    if (n > buffer->num_elements) return VA_STATUS_ERROR_INVALID_PARAMETER;
    buffer->num_elements = n;
    return VA_STATUS_SUCCESS;
}

static VAStatus map_buffer(VADriverContextP ctx, VABufferID id, void **data) {
    Buffer *buffer = find(ctx, BUFFER, id);
    if (!buffer) return VA_STATUS_ERROR_INVALID_BUFFER;
    *data = buffer->data;
    return VA_STATUS_SUCCESS;
}

static VAStatus map_buffer2(VADriverContextP ctx, VABufferID id, void **data, uint32_t flags) {
    (void)flags;
    return map_buffer(ctx, id, data);
}

static VAStatus unmap_buffer(VADriverContextP ctx, VABufferID id) {
    return find(ctx, BUFFER, id) ? VA_STATUS_SUCCESS : VA_STATUS_ERROR_INVALID_BUFFER;
}

static VAStatus destroy_buffer(VADriverContextP ctx, VABufferID id) {
    Buffer *buffer = take(ctx, BUFFER, id);
    if (!buffer) return VA_STATUS_ERROR_INVALID_BUFFER;
    if (buffer->owned) free(buffer->data);
    free(buffer);
    return VA_STATUS_SUCCESS;
}

static VAStatus buffer_info(VADriverContextP ctx, VABufferID id, VABufferType *type,
                            unsigned int *size, unsigned int *num_elements) {
    Buffer *buffer = find(ctx, BUFFER, id);
    if (!buffer) return VA_STATUS_ERROR_INVALID_BUFFER;
    *type = buffer->type;
    *size = buffer->size;
    *num_elements = buffer->num_elements;
    return VA_STATUS_SUCCESS;
}

/* Images (NV12 or P010, for programs that read frames back) */

static const VAImageFormat nv12 = { VA_FOURCC_NV12, VA_LSB_FIRST, 12, 0, 0, 0, 0, 0, { 0 } };
static const VAImageFormat p010 = { VA_FOURCC_P010, VA_LSB_FIRST, 24, 0, 0, 0, 0, 0, { 0 } };

static VAStatus query_image_formats(VADriverContextP ctx, VAImageFormat *list, int *count) {
    (void)ctx;
    list[0] = nv12;
    list[1] = p010;
    *count = 2;
    return VA_STATUS_SUCCESS;
}

static VAStatus new_image(VADriverContextP ctx, int width, int height, int bytes, uint8_t *data,
                          size_t size, int stride, int uv_offset, VAImage *out) {
    Image *image = calloc(1, sizeof(*image));
    Buffer *buffer = calloc(1, sizeof(*buffer));
    if (!image || !buffer) goto fail;
    buffer->type = VAImageBufferType;
    buffer->size = size;
    buffer->num_elements = 1;
    buffer->data = data ? data : malloc(size);
    buffer->owned = !data;
    if (!buffer->data) goto fail;
    VAImage *i = &image->image;
    i->format = bytes == 2 ? p010 : nv12;
    i->width = width;
    i->height = height;
    i->data_size = size;
    i->num_planes = 2;
    i->pitches[0] = i->pitches[1] = stride;
    i->offsets[0] = 0;
    i->offsets[1] = uv_offset;
    i->buf = add(ctx, BUFFER, buffer);
    i->image_id = add(ctx, IMAGE, image);
    if (i->buf == VA_INVALID_ID || i->image_id == VA_INVALID_ID) goto fail;
    *out = *i;
    return VA_STATUS_SUCCESS;
fail:
    if (buffer && buffer->owned) free(buffer->data);
    free(buffer);
    free(image);
    return VA_STATUS_ERROR_ALLOCATION_FAILED;
}

static VAStatus create_image(VADriverContextP ctx, VAImageFormat *format, int width, int height,
                             VAImage *out) {
    int bytes = format->fourcc == VA_FOURCC_NV12 ? 1 : format->fourcc == VA_FOURCC_P010 ? 2 : 0;
    if (!bytes) return VA_STATUS_ERROR_INVALID_IMAGE_FORMAT;
    int stride = (width * bytes + PITCH_ALIGN - 1) & ~(PITCH_ALIGN - 1);
    int uv_offset = stride * height;
    return new_image(ctx, width, height, bytes, NULL,
                     (size_t)uv_offset + (size_t)stride * ((height + 1) / 2), stride, uv_offset, out);
}

static VAStatus derive_image(VADriverContextP ctx, VASurfaceID id, VAImage *out) {
    Surface *s = find(ctx, SURFACE, id);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    await_picture(ctx, id, s);
    return new_image(ctx, s->width, s->height, s->bytes, s->map, s->size, s->stride, s->uv_offset, out);
}

static VAStatus destroy_image(VADriverContextP ctx, VAImageID id) {
    Image *image = take(ctx, IMAGE, id);
    if (!image) return VA_STATUS_ERROR_INVALID_IMAGE;
    destroy_buffer(ctx, image->image.buf);
    free(image);
    return VA_STATUS_SUCCESS;
}

static void copy_planes(uint8_t *dst, int dst_stride, int dst_uv, const uint8_t *src,
                        int src_stride, int src_uv, int width, int height, int bytes) {
    for (int y = 0; y < height; y++)
        memcpy(dst + (size_t)y * dst_stride, src + (size_t)y * src_stride, (size_t)width * bytes);
    for (int y = 0; y < (height + 1) / 2; y++)
        memcpy(dst + dst_uv + (size_t)y * dst_stride, src + src_uv + (size_t)y * src_stride,
               (size_t)((width + 1) & ~1) * bytes);
}

static int image_bytes(const VAImage *image) { return image->format.fourcc == VA_FOURCC_P010 ? 2 : 1; }

static VAStatus get_image(VADriverContextP ctx, VASurfaceID surface_id, int x, int y,
                          unsigned int width, unsigned int height, VAImageID image_id) {
    Surface *s = find(ctx, SURFACE, surface_id);
    Image *image = find(ctx, IMAGE, image_id);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    if (!image) return VA_STATUS_ERROR_INVALID_IMAGE;
    Buffer *buffer = find(ctx, BUFFER, image->image.buf);
    await_picture(ctx, surface_id, s);
    if (x || y || width > (unsigned)s->width || height > (unsigned)s->height ||
        width > image->image.width || height > image->image.height)
        return VA_STATUS_ERROR_INVALID_PARAMETER;
    if (image_bytes(&image->image) != s->bytes) return VA_STATUS_ERROR_INVALID_IMAGE_FORMAT;
    copy_planes(buffer->data, image->image.pitches[0], image->image.offsets[1], s->map, s->stride,
                s->uv_offset, width, height, s->bytes);
    return VA_STATUS_SUCCESS;
}

static VAStatus put_image(VADriverContextP ctx, VASurfaceID surface_id, VAImageID image_id,
                          int src_x, int src_y, unsigned int src_width, unsigned int src_height,
                          int dest_x, int dest_y, unsigned int dest_width, unsigned int dest_height) {
    Surface *s = find(ctx, SURFACE, surface_id);
    Image *image = find(ctx, IMAGE, image_id);
    if (!s) return VA_STATUS_ERROR_INVALID_SURFACE;
    if (!image) return VA_STATUS_ERROR_INVALID_IMAGE;
    Buffer *buffer = find(ctx, BUFFER, image->image.buf);
    if (src_x || src_y || dest_x || dest_y || src_width != dest_width || src_height != dest_height ||
        dest_width > (unsigned)s->width || dest_height > (unsigned)s->height ||
        src_width > image->image.width || src_height > image->image.height)
        return VA_STATUS_ERROR_INVALID_PARAMETER;
    if (image_bytes(&image->image) != s->bytes) return VA_STATUS_ERROR_INVALID_IMAGE_FORMAT;
    copy_planes(s->map, s->stride, s->uv_offset, buffer->data, image->image.pitches[0],
                image->image.offsets[1], dest_width, dest_height, s->bytes);
    return VA_STATUS_SUCCESS;
}

/* What a decoder without subpictures and display attributes answers. */

static VAStatus query_subpicture_formats(VADriverContextP ctx, VAImageFormat *list,
                                         unsigned int *flags, unsigned int *count) {
    (void)ctx; (void)list; (void)flags;
    *count = 0;
    return VA_STATUS_SUCCESS;
}

static VAStatus query_display_attributes(VADriverContextP ctx, VADisplayAttribute *list, int *count) {
    (void)ctx; (void)list;
    *count = 0;
    return VA_STATUS_SUCCESS;
}

static VAStatus terminate(VADriverContextP ctx) {
    Driver *d = driver(ctx);
    for (int i = 0; i < MAX_OBJECTS; i++) {
        free_context(ctx, d->objects[CONTEXT][i]);
        d->objects[CONTEXT][i] = NULL;
    }
    for (int i = 0; i < MAX_OBJECTS; i++) {
        free_surface(d->objects[SURFACE][i]);
        free(d->objects[CONFIG][i]);
        Buffer *buffer = d->objects[BUFFER][i];
        if (buffer && buffer->owned) free(buffer->data);
        free(buffer);
        free(d->objects[IMAGE][i]);
    }
    if (d->heap >= 0) close(d->heap);
    pthread_mutex_destroy(&d->lock);
    free(d);
    ctx->pDriverData = NULL;
    return VA_STATUS_SUCCESS;
}

EXPORT VAStatus __vaDriverInit_1_22(VADriverContextP ctx) {
    Driver *d = calloc(1, sizeof(*d));
    if (!d) return VA_STATUS_ERROR_ALLOCATION_FAILED;
    pthread_mutex_init(&d->lock, NULL);
    d->heap = open("/dev/dma_heap/system", O_RDONLY | O_CLOEXEC);
    if (d->heap < 0) debug("no /dev/dma_heap/system: %s", strerror(errno));
    ctx->pDriverData = d;
    ctx->version_major = VA_MAJOR_VERSION;
    ctx->version_minor = VA_MINOR_VERSION;
    ctx->max_profiles = PROFILE_COUNT;
    ctx->max_entrypoints = 1;
    ctx->max_attributes = 8;
    ctx->max_image_formats = 2;
    ctx->max_subpic_formats = 1;
    ctx->max_display_attributes = 1;
    ctx->str_vendor = "Virtola VA-API (Android MediaCodec) 0.1";

    struct VADriverVTable *v = ctx->vtable;
    v->vaTerminate = terminate;
    v->vaQueryConfigProfiles = query_config_profiles;
    v->vaQueryConfigEntrypoints = query_config_entrypoints;
    v->vaGetConfigAttributes = get_config_attributes;
    v->vaCreateConfig = create_config;
    v->vaDestroyConfig = destroy_config;
    v->vaQueryConfigAttributes = query_config_attributes;
    v->vaCreateSurfaces = create_surfaces;
    v->vaCreateSurfaces2 = create_surfaces2;
    v->vaDestroySurfaces = destroy_surfaces;
    v->vaQuerySurfaceAttributes = query_surface_attributes;
    v->vaCreateContext = create_context;
    v->vaDestroyContext = destroy_context;
    v->vaCreateBuffer = create_buffer;
    v->vaBufferSetNumElements = buffer_set_num_elements;
    v->vaMapBuffer = map_buffer;
    v->vaMapBuffer2 = map_buffer2;
    v->vaUnmapBuffer = unmap_buffer;
    v->vaDestroyBuffer = destroy_buffer;
    v->vaBufferInfo = buffer_info;
    v->vaBeginPicture = begin_picture;
    v->vaRenderPicture = render_picture;
    v->vaEndPicture = end_picture;
    v->vaSyncSurface = sync_surface;
    v->vaSyncSurface2 = sync_surface2;
    v->vaQuerySurfaceStatus = query_surface_status;
    v->vaExportSurfaceHandle = export_surface_handle;
    v->vaQueryImageFormats = query_image_formats;
    v->vaCreateImage = create_image;
    v->vaDeriveImage = derive_image;
    v->vaDestroyImage = destroy_image;
    v->vaGetImage = get_image;
    v->vaPutImage = put_image;
    v->vaQuerySubpictureFormats = query_subpicture_formats;
    v->vaQueryDisplayAttributes = query_display_attributes;
    /* The rest only answer that they are not there. */
    v->vaQuerySurfaceError = (void *)unimplemented;
    v->vaPutSurface = (void *)unimplemented;
    v->vaSetImagePalette = (void *)unimplemented;
    v->vaCreateSubpicture = (void *)unimplemented;
    v->vaDestroySubpicture = (void *)unimplemented;
    v->vaSetSubpictureImage = (void *)unimplemented;
    v->vaSetSubpictureChromakey = (void *)unimplemented;
    v->vaSetSubpictureGlobalAlpha = (void *)unimplemented;
    v->vaAssociateSubpicture = (void *)unimplemented;
    v->vaDeassociateSubpicture = (void *)unimplemented;
    v->vaGetDisplayAttributes = (void *)unimplemented;
    v->vaSetDisplayAttributes = (void *)unimplemented;
    v->vaLockSurface = (void *)unimplemented;
    v->vaUnlockSurface = (void *)unimplemented;
    debug("initialised (dma heap %s)", d->heap >= 0 ? "open" : "missing");
    return VA_STATUS_SUCCESS;
}
