/*
 * Virtola GL: works around Mesa bugs when OpenGL runs on the phone's GPU.
 *
 * With GALLIUM_DRIVER=virpipe, OpenGL commands go to the virgl server in the
 * app (see GpuBridge.kt). Mesa's software GLX code (libGLX_mesa), which
 * virpipe shares with the CPU drivers, then trips in two places. This
 * library, preloaded into every process, steps in there while virpipe is in
 * use and only for calls from libGLX_mesa:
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
 * It also raises the OpenGL version Mesa reports for virpipe. Mesa derives it
 * from what the phone's OpenGL ES offers; the Mali-G78 lacks conditional
 * rendering, so Mesa offers only OpenGL 2.1 and no core profile, although
 * all else needed for 3.1 is there. Many programs need 3.3 core, for which
 * only depth clamping and dual-source blending are missing; programs using
 * those may draw wrongly. Versions set by the user are kept, and programs
 * started with another GALLIUM_DRIVER (llvmpipe: 4.5) are not affected.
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
typedef unsigned long Drawable;
typedef int (*XErrorHandler)(Display *, void *);

static int virpipe(void) {
    static int value = -1;
    if (value < 0) {
        const char *driver = getenv("GALLIUM_DRIVER");
        value = driver && strcmp(driver, "virpipe") == 0;
    }
    return value;
}

/* Runs before the program and Mesa read the environment. */
__attribute__((constructor)) static void raise_gl_version(void) {
    if (!virpipe()) return;
    setenv("MESA_GL_VERSION_OVERRIDE", "3.3", 0);
    setenv("MESA_GLSL_VERSION_OVERRIDE", "330", 0);
}

/* Whether the caller is Mesa's GLX code running on virpipe. */
static int from_virpipe_glx(void *caller) {
    if (!virpipe()) return 0;
    Dl_info info;
    return dladdr(caller, &info) && info.dli_fname && strstr(info.dli_fname, "libGLX_mesa");
}

EXPORT xcb_query_extension_cookie_t xcb_query_extension(xcb_connection_t *c, uint16_t name_len,
                                                        const char *name) {
    static xcb_query_extension_cookie_t (*real)(xcb_connection_t *, uint16_t, const char *);
    if (!real) real = (__typeof__(real))dlsym(RTLD_NEXT, "xcb_query_extension");
    /* Asking for an extension no server has answers "not present". */
    static const char none[] = "VIRTOLA-NONE";
    if (name_len == 7 && memcmp(name, "MIT-SHM", 7) == 0 &&
        from_virpipe_glx(__builtin_return_address(0)))
        return real(c, sizeof(none) - 1, none);
    return real(c, name_len, name);
}

static int ignore_error(Display *display, void *event) {
    (void)display;
    (void)event;
    return 0;
}

EXPORT XImage *XGetSubImage(Display *display, Drawable d, int x, int y, unsigned int width,
                            unsigned int height, unsigned long plane_mask, int format,
                            XImage *dest, int dest_x, int dest_y) {
    static XImage *(*real)(Display *, Drawable, int, int, unsigned int, unsigned int,
                           unsigned long, int, XImage *, int, int);
    static XErrorHandler (*set_handler)(XErrorHandler);
    if (!real) real = (__typeof__(real))dlsym(RTLD_NEXT, "XGetSubImage");
    if (!set_handler) set_handler = (__typeof__(set_handler))dlsym(RTLD_NEXT, "XSetErrorHandler");
    if (!from_virpipe_glx(__builtin_return_address(0)) || !set_handler)
        return real(display, d, x, y, width, height, plane_mask, format, dest, dest_x, dest_y);
    /* The reply (or error) arrives within the call, so the handler only
     * needs to be in place for its duration. */
    XErrorHandler previous = set_handler(ignore_error);
    XImage *image = real(display, d, x, y, width, height, plane_mask, format, dest, dest_x, dest_y);
    set_handler(previous);
    return image;
}
