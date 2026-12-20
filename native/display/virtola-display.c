/*
 * The X screen as an AHardwareBuffer, for app.virtola.HardwareScreen: the
 * app's X server (xorg-server Xvfb with -ahb) draws into the buffer and
 * sends it over a unix socket; the app samples it as an OpenGL ES texture,
 * so changed pixels need no copy into a texture of the app's own.
 */
#include <android/hardware_buffer.h>
#include <android/hardware_buffer_jni.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <GLES2/gl2ext.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define FN(name) Java_app_virtola_HardwareScreen_##name

/* A unix socket listening at path (replacing what was there), or -errno. */
JNIEXPORT jint JNICALL
FN(listen)(JNIEnv *env, jclass cls, jstring jpath)
{
    (void) cls;
    struct sockaddr_un addr = { .sun_family = AF_UNIX };
    const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
    int fd = -ENAMETOOLONG;

    if (strlen(path) < sizeof(addr.sun_path)) {
        strcpy(addr.sun_path, path);
        unlink(path);
        fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
        if (fd < 0) {
            fd = -errno;
        } else if (bind(fd, (struct sockaddr *) &addr, sizeof(addr)) != 0 || listen(fd, 1) != 0) {
            int err = errno;
            close(fd);
            fd = -err;
        }
    }
    (*env)->ReleaseStringUTFChars(env, jpath, path);
    return fd;
}

/* The buffer of the first sender within timeoutMs, or null. */
JNIEXPORT jobject JNICALL
FN(accept)(JNIEnv *env, jclass cls, jint fd, jint timeoutMs)
{
    (void) cls;
    struct pollfd p = { .fd = fd, .events = POLLIN };
    AHardwareBuffer *buffer = NULL;
    jobject result = NULL;
    int client;

    if (poll(&p, 1, timeoutMs) != 1)
        return NULL;
    client = accept4(fd, NULL, NULL, SOCK_CLOEXEC);
    if (client < 0)
        return NULL;
    if (AHardwareBuffer_recvHandleFromUnixSocket(client, &buffer) == 0) {
        result = AHardwareBuffer_toHardwareBuffer(env, buffer);
        AHardwareBuffer_release(buffer); /* the Java object holds its own */
    }
    close(client);
    return result;
}

JNIEXPORT void JNICALL
FN(close)(JNIEnv *env, jclass cls, jint fd)
{
    (void) env;
    (void) cls;
    close(fd);
}

/* Pixels per line of the buffer. */
JNIEXPORT jint JNICALL
FN(stride)(JNIEnv *env, jclass cls, jobject jbuffer)
{
    (void) cls;
    AHardwareBuffer_Desc desc;
    AHardwareBuffer_describe(AHardwareBuffer_fromHardwareBuffer(env, jbuffer), &desc);
    return (jint) desc.stride;
}

/*
 * Makes the buffer the contents of GL_TEXTURE_2D texture in the current
 * context. Returns the EGLImage to destroy with the texture, or 0.
 */
JNIEXPORT jlong JNICALL
FN(bindTexture)(JNIEnv *env, jclass cls, jobject jbuffer, jint texture)
{
    (void) cls;
    static PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC getClientBuffer;
    static PFNEGLCREATEIMAGEKHRPROC createImage;
    static PFNGLEGLIMAGETARGETTEXTURE2DOESPROC targetTexture;
    EGLDisplay display = eglGetCurrentDisplay();
    EGLint attribs[] = { EGL_IMAGE_PRESERVED_KHR, EGL_TRUE, EGL_NONE };
    EGLClientBuffer client;
    EGLImageKHR image;

    if (!getClientBuffer) {
        getClientBuffer = (PFNEGLGETNATIVECLIENTBUFFERANDROIDPROC)
            eglGetProcAddress("eglGetNativeClientBufferANDROID");
        createImage = (PFNEGLCREATEIMAGEKHRPROC) eglGetProcAddress("eglCreateImageKHR");
        targetTexture = (PFNGLEGLIMAGETARGETTEXTURE2DOESPROC)
            eglGetProcAddress("glEGLImageTargetTexture2DOES");
    }
    if (!getClientBuffer || !createImage || !targetTexture || display == EGL_NO_DISPLAY)
        return 0;
    client = getClientBuffer(AHardwareBuffer_fromHardwareBuffer(env, jbuffer));
    if (!client)
        return 0;
    image = createImage(display, EGL_NO_CONTEXT, EGL_NATIVE_BUFFER_ANDROID, client, attribs);
    if (image == EGL_NO_IMAGE_KHR)
        return 0;
    glBindTexture(GL_TEXTURE_2D, (GLuint) texture);
    targetTexture(GL_TEXTURE_2D, (GLeglImageOES) image);
    if (glGetError() != GL_NO_ERROR) {
        PFNEGLDESTROYIMAGEKHRPROC destroy =
            (PFNEGLDESTROYIMAGEKHRPROC) eglGetProcAddress("eglDestroyImageKHR");
        if (destroy)
            destroy(display, image);
        return 0;
    }
    return (jlong) (intptr_t) image;
}

JNIEXPORT void JNICALL
FN(destroyImage)(JNIEnv *env, jclass cls, jlong image)
{
    (void) env;
    (void) cls;
    PFNEGLDESTROYIMAGEKHRPROC destroy =
        (PFNEGLDESTROYIMAGEKHRPROC) eglGetProcAddress("eglDestroyImageKHR");
    if (destroy && image)
        destroy(eglGetCurrentDisplay(), (EGLImageKHR) (intptr_t) image);
}

/* The pixels for reading on the CPU until unlock, or null. */
JNIEXPORT jobject JNICALL
FN(lock)(JNIEnv *env, jclass cls, jobject jbuffer)
{
    (void) cls;
    AHardwareBuffer *buffer = AHardwareBuffer_fromHardwareBuffer(env, jbuffer);
    AHardwareBuffer_Desc desc;
    void *pixels = NULL;

    AHardwareBuffer_describe(buffer, &desc);
    if (AHardwareBuffer_lock(buffer, AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, NULL, &pixels) != 0)
        return NULL;
    return (*env)->NewDirectByteBuffer(env, pixels, (jlong) desc.stride * desc.height * 4);
}

JNIEXPORT void JNICALL
FN(unlock)(JNIEnv *env, jclass cls, jobject jbuffer)
{
    (void) cls;
    AHardwareBuffer_unlock(AHardwareBuffer_fromHardwareBuffer(env, jbuffer), NULL);
}
