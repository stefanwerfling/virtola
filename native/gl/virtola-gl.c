/*
 * Virtola GL: works around a Mesa bug when OpenGL runs on the phone's GPU.
 *
 * With GALLIUM_DRIVER=virpipe, OpenGL commands go to the virgl server in the
 * app (see GpuBridge.kt). When a compositor such as Cinnamon turns another
 * window into a texture (GLX_EXT_texture_from_pixmap), Mesa's software GLX
 * path first tries to fetch the window through MIT-SHM and asks the driver
 * for a shared-memory handle. virpipe has no such handle function, so Mesa
 * calls a null pointer and the compositor crashes.
 *
 * Mesa only takes that path when its GLX code finds MIT-SHM on the X server.
 * This library, preloaded into every process, hides MIT-SHM from Mesa's GLX
 * code (libGLX_mesa) while virpipe is in use; everything else still uses it.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define EXPORT __attribute__((visibility("default")))

/* From xcb/xproto.h, which the build sysroot does not have. */
typedef struct xcb_connection_t xcb_connection_t;
typedef struct {
    unsigned int sequence;
} xcb_query_extension_cookie_t;

static int hide_shm(void *caller) {
    static int virpipe = -1;
    if (virpipe < 0) {
        const char *driver = getenv("GALLIUM_DRIVER");
        virpipe = driver && strcmp(driver, "virpipe") == 0;
    }
    if (!virpipe) return 0;
    Dl_info info;
    return dladdr(caller, &info) && info.dli_fname && strstr(info.dli_fname, "libGLX_mesa");
}

EXPORT xcb_query_extension_cookie_t xcb_query_extension(xcb_connection_t *c, uint16_t name_len,
                                                        const char *name) {
    static xcb_query_extension_cookie_t (*real)(xcb_connection_t *, uint16_t, const char *);
    if (!real) real = (__typeof__(real))dlsym(RTLD_NEXT, "xcb_query_extension");
    /* Asking for an extension no server has answers "not present". */
    static const char none[] = "VIRTOLA-NONE";
    if (name_len == 7 && memcmp(name, "MIT-SHM", 7) == 0 && hide_shm(__builtin_return_address(0)))
        return real(c, sizeof(none) - 1, none);
    return real(c, name_len, name);
}
