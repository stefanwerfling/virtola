/*
 * Virtola GL: works around Mesa bugs when OpenGL runs on the phone's GPU.
 *
 * With GALLIUM_DRIVER=virpipe, OpenGL commands go to the virgl server in the
 * app (see GpuBridge.kt). Mesa's software GLX code (libGLX_mesa), which
 * virpipe shares with the CPU drivers, then trips in two places. This
 * library, preloaded into every process, steps in there while virpipe (or
 * Zink, see below) is in use and only for calls from libGLX_mesa:
 *
 *  - When a compositor such as Cinnamon turns another window into a texture
 *    (GLX_EXT_texture_from_pixmap), Mesa fetches the window through MIT-SHM
 *    if the X server has it, asking the driver for a shared-memory handle.
 *    virpipe has no such handle function, so Mesa calls a null pointer and
 *    the compositor crashes. MIT-SHM is hidden from libGLX_mesa, which then
 *    fetches windows with plain X requests.
 *  - When a program draws into a window, virpipe first reads the window's
 *    current contents. For a window that is not shown (yet), as glxinfo and
 *    programs probing OpenGL use, the X server refuses with BadMatch and
 *    Xlib ends the program. That error is ignored; a new window has no
 *    contents worth keeping.
 *
 * One more applies with any of Mesa's software GLX drivers (virpipe and
 * llvmpipe alike): glXCopySubBufferMESA, with which compositors such as
 * Cinnamon show just the part of the screen that changed, still sends the
 * whole window to the X server, because Mesa's display code drops the area
 * it is given (Mesa 25.0). A blinking cursor costs a full-screen copy
 * through the X server and the app each time. Only the area asked for is
 * sent now; the rest of the window already shows the same picture.
 * The same code fetches windows for a compositor with XGetSubImage, which
 * copies pixel by pixel; whole rows are copied instead (see copy_rows).
 *
 * It also raises the OpenGL version Mesa reports for virpipe. Mesa derives it
 * from what the phone's OpenGL ES offers; the Mali-G78 lacks conditional
 * rendering, so Mesa offers only OpenGL 2.1 and no core profile, although
 * all else needed for 3.1 is there. Many programs need 3.3 core, for which
 * only depth clamping and dual-source blending are missing; programs using
 * those may draw wrongly. Versions set by the user are kept, and programs
 * started with another GALLIUM_DRIVER (llvmpipe: 4.5) are not affected.
 *
 * On Adreno phones OpenGL runs through Zink on Turnip instead (the app sets
 * VIRTOLA_GPU=turnip). Cinnamon's 2D session asks for software rendering
 * (LIBGL_ALWAYS_SOFTWARE=1), which makes Zink look for a CPU Vulkan device,
 * find none and fail, so Cinnamon crashes. That request is dropped: with
 * virpipe it never applied either, as virpipe counts as software already.
 * Zink also runs on Mesa's software GLX code (Xvfb has no DRI3), and the
 * two workarounds above apply to it as well. One more is Zink's own; see
 * DRI3_FROM_PIXMAP below.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define EXPORT __attribute__((visibility("default")))

/* From xcb/xproto.h and X11/Xlib.h, which the build sysroot does not have. */
typedef struct xcb_connection_t xcb_connection_t;
typedef struct {
    unsigned int sequence;
} xcb_query_extension_cookie_t;
typedef struct _XDisplay Display;
typedef struct _XImage XImage;
typedef struct _XGC *GC;
typedef unsigned long Drawable;
typedef int Bool;
struct dri_drawable;
typedef int (*XErrorHandler)(Display *, void *);

static int virpipe(void) {
    static int value = -1;
    if (value < 0) {
        const char *driver = getenv("GALLIUM_DRIVER");
        value = driver && strcmp(driver, "virpipe") == 0;
    }
    return value;
}

/* Whether the app set up Zink on Turnip (see GpuBridge.kt). */
static int turnip(void) {
    static int value = -1;
    if (value < 0) {
        const char *gpu = getenv("VIRTOLA_GPU");
        value = gpu && strcmp(gpu, "turnip") == 0;
    }
    return value;
}

/*
 * The function this library stands in for. Programs that load a library
 * themselves (dlopen, as the Vulkan loader does with libxcb) keep it out of
 * RTLD_NEXT's reach, so the already loaded library (or one that depends
 * on it) is asked directly.
 */
static void *next(const char *name, const char *library) {
    void *symbol = dlsym(RTLD_NEXT, name);
    if (!symbol) {
        void *handle = dlopen(library, RTLD_NOW | RTLD_NOLOAD);
        if (handle) symbol = dlsym(handle, name);
    }
    return symbol;
}

/* Runs before the program and Mesa read the environment. */
__attribute__((constructor)) static void adjust_environment(void) {
    if (turnip()) unsetenv("LIBGL_ALWAYS_SOFTWARE");
    if (!virpipe()) return;
    setenv("MESA_GL_VERSION_OVERRIDE", "3.3", 0);
    setenv("MESA_GLSL_VERSION_OVERRIDE", "330", 0);
}

/* Whether the caller is Mesa's GLX code running on virpipe or Zink. */
static int from_gpu_glx(void *caller) {
    if (!virpipe() && !turnip()) return 0;
    Dl_info info;
    return dladdr(caller, &info) && info.dli_fname && strstr(info.dli_fname, "libGLX_mesa");
}

EXPORT xcb_query_extension_cookie_t xcb_query_extension(xcb_connection_t *c, uint16_t name_len,
                                                        const char *name) {
    static xcb_query_extension_cookie_t (*real)(xcb_connection_t *, uint16_t, const char *);
    if (!real) real = (__typeof__(real))next("xcb_query_extension", "libxcb.so.1");
    /* Asking for an extension no server has answers "not present". */
    static const char none[] = "VIRTOLA-NONE";
    if (name_len == 7 && memcmp(name, "MIT-SHM", 7) == 0 &&
        from_gpu_glx(__builtin_return_address(0)))
        return real(c, sizeof(none) - 1, none);
    return real(c, name_len, name);
}

/*
 * Zink asks the X server for a pixmap's GPU buffer through DRI3 before it
 * turns the pixmap into a texture. Xvfb has no DRI3, and xcb answers a
 * request for a missing extension by closing the connection, so Cinnamon
 * lost its display (and exited) as soon as it showed the first window.
 * Without DRI3 no request is sent and the answer is empty; Zink then copies
 * the pixmap's contents through plain X requests instead.
 */
typedef struct {
    unsigned int sequence;
} xcb_void_cookie_t;
typedef struct {
    uint8_t response_type, pad0;
    uint16_t sequence;
    uint32_t length;
    uint8_t present, major_opcode, first_event, first_error;
} xcb_query_extension_reply_t;

static int has_dri3(xcb_connection_t *c) {
    static void *id;
    static const xcb_query_extension_reply_t *(*get_data)(xcb_connection_t *, void *);
    if (!id) id = next("xcb_dri3_id", "libxcb-dri3.so.0");
    if (!get_data) get_data = (__typeof__(get_data))next("xcb_get_extension_data", "libxcb.so.1");
    if (!id || !get_data) return 1; /* cannot tell: leave it to xcb */
    const xcb_query_extension_reply_t *reply = get_data(c, id);
    return reply && reply->present;
}

#define DRI3_FROM_PIXMAP(name)                                                              \
    EXPORT xcb_void_cookie_t name(xcb_connection_t *c, uint32_t pixmap) {                   \
        static xcb_void_cookie_t (*real)(xcb_connection_t *, uint32_t);                     \
        if (!has_dri3(c)) return (xcb_void_cookie_t){0};                                    \
        if (!real) real = (__typeof__(real))next(#name, "libxcb-dri3.so.0");                \
        return real(c, pixmap);                                                             \
    }                                                                                       \
    EXPORT void *name##_reply(xcb_connection_t *c, xcb_void_cookie_t cookie, void **error) { \
        static void *(*real)(xcb_connection_t *, xcb_void_cookie_t, void **);               \
        if (cookie.sequence == 0) {                                                         \
            if (error) *error = NULL;                                                       \
            return NULL;                                                                    \
        }                                                                                   \
        if (!real) real = (__typeof__(real))next(#name "_reply", "libxcb-dri3.so.0");       \
        return real(c, cookie, error);                                                      \
    }
DRI3_FROM_PIXMAP(xcb_dri3_buffer_from_pixmap)
DRI3_FROM_PIXMAP(xcb_dri3_buffers_from_pixmap)

static int ignore_error(Display *display, void *event) {
    (void)display;
    (void)event;
    return 0;
}

/* The start of X11/Xlib.h's XImage, up to the function that frees it. */
struct _XImage {
    int width, height, xoffset, format;
    char *data;
    int byte_order, bitmap_unit, bitmap_bit_order, bitmap_pad, depth, bytes_per_line,
        bits_per_pixel;
    unsigned long red_mask, green_mask, blue_mask;
    char *obdata;
    struct {
        void *create_image;
        int (*destroy_image)(XImage *);
    } f;
};
#define ZPIXMAP 2

/*
 * XGetSubImage fetches the area with XGetImage and then copies it into the
 * caller's image one pixel at a time, through two function calls per pixel.
 * Mesa's software GLX code (and so virpipe, Zink and llvmpipe) fetches a
 * window this way each time a compositor turns it into a texture: in
 * Cinnamon this took half of its time, and windows with moving pictures
 * (a video, a game) showed only about every other frame. Where both images
 * keep pixels alike, whole rows are copied instead.
 */
static int copy_rows(const XImage *src, XImage *dst, int dst_x, int dst_y) {
    if (src->format != ZPIXMAP || dst->format != ZPIXMAP || src->xoffset || dst->xoffset ||
        src->bits_per_pixel != 32 || dst->bits_per_pixel != 32 ||
        src->byte_order != dst->byte_order || dst_x < 0 ||
        dst_y < 0 || dst_x + src->width > dst->width || dst_y + src->height > dst->height)
        return 0;
    /* As XGetPixel, drop the bits beyond the window's depth (the padding
     * byte of a 24-bit window); XPutPixel then stores all 32 bits, whatever
     * the depth of the caller's image. */
    uint32_t mask = src->depth >= 32 ? 0xffffffffu : (1u << src->depth) - 1;
    for (int row = 0; row < src->height; row++) {
        const uint32_t *from = (const uint32_t *)(src->data + (long)row * src->bytes_per_line);
        uint32_t *to = (uint32_t *)(dst->data + (long)(dst_y + row) * dst->bytes_per_line) + dst_x;
        if (mask == 0xffffffffu) {
            memcpy(to, from, (size_t)src->width * 4);
        } else {
            for (int i = 0; i < src->width; i++) to[i] = from[i] & mask;
        }
    }
    return 1;
}

static XImage *get_sub_image(Display *display, Drawable d, int x, int y, unsigned int width,
                             unsigned int height, unsigned long plane_mask, int format,
                             XImage *dest, int dest_x, int dest_y) {
    static XImage *(*real)(Display *, Drawable, int, int, unsigned int, unsigned int,
                           unsigned long, int, XImage *, int, int);
    static XImage *(*get_image)(Display *, Drawable, int, int, unsigned int, unsigned int,
                                unsigned long, int);
    if (!real) real = (__typeof__(real))next("XGetSubImage", "libX11.so.6");
    if (!get_image) get_image = (__typeof__(get_image))next("XGetImage", "libX11.so.6");
    if (format != ZPIXMAP || !get_image || !dest || dest->format != ZPIXMAP ||
        dest->bits_per_pixel != 32)
        return real(display, d, x, y, width, height, plane_mask, format, dest, dest_x, dest_y);
    XImage *image = get_image(display, d, x, y, width, height, plane_mask, format);
    if (!image) return NULL;
    int copied = copy_rows(image, dest, dest_x, dest_y);
    image->f.destroy_image(image);
    if (copied) return dest;
    return real(display, d, x, y, width, height, plane_mask, format, dest, dest_x, dest_y);
}

EXPORT XImage *XGetSubImage(Display *display, Drawable d, int x, int y, unsigned int width,
                            unsigned int height, unsigned long plane_mask, int format,
                            XImage *dest, int dest_x, int dest_y) {
    static XErrorHandler (*set_handler)(XErrorHandler);
    if (!set_handler) set_handler = (__typeof__(set_handler))next("XSetErrorHandler", "libX11.so.6");
    if (!from_gpu_glx(__builtin_return_address(0)) || !set_handler)
        return get_sub_image(display, d, x, y, width, height, plane_mask, format, dest, dest_x,
                             dest_y);
    /* The reply (or error) arrives within the call, so the handler only
     * needs to be in place for its duration. */
    XErrorHandler previous = set_handler(ignore_error);
    XImage *image =
        get_sub_image(display, d, x, y, width, height, plane_mask, format, dest, dest_x, dest_y);
    set_handler(previous);
    return image;
}

/* The area glXCopySubBufferMESA is sending on this thread, in OpenGL's
 * coordinates (from the bottom left); width < 0 when none. */
static __thread struct {
    int x, y, width, height;
} sub_buffer = {0, 0, -1, 0};

EXPORT void driswCopySubBuffer(struct dri_drawable *drawable, int x, int y, int w, int h) {
    static void (*real)(struct dri_drawable *, int, int, int, int);
    if (!real) real = (__typeof__(real))next("driswCopySubBuffer", "libGLX_mesa.so.0");
    sub_buffer.x = x;
    sub_buffer.y = y;
    sub_buffer.width = w < 0 ? 0 : w;
    sub_buffer.height = h < 0 ? 0 : h;
    real(drawable, x, y, w, h);
    sub_buffer.width = -1;
}

/*
 * Narrows a put of the whole window (from 0, 0) to the area being copied,
 * in X's coordinates (from the top left). False if there is nothing to send.
 * Anything else is left alone. The image can be taller than the window
 * (llvmpipe rounds up to whole tiles), so the window's height is asked for.
 */
static int narrow_to_sub_buffer(Display *display, Drawable d, int *src_x, int *src_y,
                                int *dst_x, int *dst_y, unsigned int *width,
                                unsigned int *height) {
    static int (*get_geometry)(Display *, Drawable, Drawable *, int *, int *, unsigned int *,
                               unsigned int *, unsigned int *, unsigned int *);
    if (sub_buffer.width < 0 || *src_x || *src_y || *dst_x || *dst_y) return 1;
    if (!get_geometry) get_geometry = (__typeof__(get_geometry))next("XGetGeometry", "libX11.so.6");
    Drawable root;
    int x, y;
    unsigned int window_width, window_height, border, depth;
    if (!get_geometry ||
        !get_geometry(display, d, &root, &x, &y, &window_width, &window_height, &border, &depth))
        return 1;
    long w = *width < window_width ? *width : window_width;
    long h = *height < window_height ? *height : window_height;
    long left = sub_buffer.x, right = left + sub_buffer.width;
    long top = (long)window_height - sub_buffer.y - sub_buffer.height;
    long bottom = (long)window_height - sub_buffer.y;
    if (left < 0) left = 0;
    if (top < 0) top = 0;
    if (right > w) right = w;
    if (bottom > h) bottom = h;
    if (left >= right || top >= bottom) return 0;
    *src_x = *dst_x = (int)left;
    *src_y = *dst_y = (int)top;
    *width = (unsigned int)(right - left);
    *height = (unsigned int)(bottom - top);
    return 1;
}

EXPORT int XPutImage(Display *display, Drawable d, GC gc, XImage *image, int src_x, int src_y,
                     int dst_x, int dst_y, unsigned int width, unsigned int height) {
    static int (*real)(Display *, Drawable, GC, XImage *, int, int, int, int, unsigned int,
                       unsigned int);
    if (!real) real = (__typeof__(real))next("XPutImage", "libX11.so.6");
    if (!narrow_to_sub_buffer(display, d, &src_x, &src_y, &dst_x, &dst_y, &width, &height))
        return 0;
    return real(display, d, gc, image, src_x, src_y, dst_x, dst_y, width, height);
}

EXPORT Bool XShmPutImage(Display *display, Drawable d, GC gc, XImage *image, int src_x,
                         int src_y, int dst_x, int dst_y, unsigned int width,
                         unsigned int height, Bool send_event) {
    static Bool (*real)(Display *, Drawable, GC, XImage *, int, int, int, int, unsigned int,
                        unsigned int, Bool);
    if (!real) real = (__typeof__(real))next("XShmPutImage", "libXext.so.6");
    if (!real) return 0;
    if (!narrow_to_sub_buffer(display, d, &src_x, &src_y, &dst_x, &dst_y, &width, &height))
        return 1;
    return real(display, d, gc, image, src_x, src_y, dst_x, dst_y, width, height, send_event);
}
