/*
 * For app.virtola.VideoBridge: writes the pictures MediaCodec decodes
 * straight into the VA-API driver's surfaces (dma-bufs the driver in the
 * machine shares, native/va/virtola-va.c), one copy per picture.
 */
#include <jni.h>
#include <linux/dma-buf.h>
#include <stdint.h>
#include <sys/ioctl.h>
#include <sys/mman.h>

#include "copy.h"

#define FN(name) Java_app_virtola_VideoBridge_##name

/* Maps size bytes of the dma-buf fd for writing; 0 if it cannot. */
JNIEXPORT jlong JNICALL FN(map)(JNIEnv *env, jclass cls, jint fd, jlong size) {
    (void)env; (void)cls;
    void *p = mmap(NULL, (size_t)size, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    return p == MAP_FAILED ? 0 : (jlong)(uintptr_t)p;
}

JNIEXPORT void JNICALL FN(unmap)(JNIEnv *env, jclass cls, jlong address, jlong size) {
    (void)env; (void)cls;
    munmap((void *)(uintptr_t)address, (size_t)size);
}

static void sync_buffer(int fd, uint64_t flags) {
    struct dma_buf_sync sync = { .flags = flags | DMA_BUF_SYNC_WRITE };
    ioctl(fd, DMA_BUF_IOCTL_SYNC, &sync); /* not a dma-buf (memory): nothing to do */
}

/*
 * Copies width x height pixels at (left, top) of a YUV 4:2:0 picture
 * (MediaCodec's image planes) into a surface mapped at address with
 * mapped_size bytes (see copy.h). False, touching nothing, if the planes
 * or the surface are not what they say.
 */
JNIEXPORT jboolean JNICALL FN(copyPicture)(JNIEnv *env, jclass cls, jint fd, jlong address, jlong mapped_size,
                                           jint stride,
                                           jint uv_offset, jint surface_width, jint surface_height,
                                           jobject jy, jint y_stride, jobject ju, jobject jv, jint uv_stride,
                                           jint uv_pixel_stride, jint left, jint top, jint width, jint height,
                                           jint bytes) {
    (void)cls;
    struct picture p = {
        .dst = (uint8_t *)(uintptr_t)address, .mapped_size = mapped_size,
        .stride = stride, .uv_offset = uv_offset, .surface_width = surface_width, .surface_height = surface_height,
        .y = (*env)->GetDirectBufferAddress(env, jy),
        .u = (*env)->GetDirectBufferAddress(env, ju),
        .v = (*env)->GetDirectBufferAddress(env, jv),
        .y_size = (*env)->GetDirectBufferCapacity(env, jy),
        .u_size = (*env)->GetDirectBufferCapacity(env, ju),
        .v_size = (*env)->GetDirectBufferCapacity(env, jv),
        .y_stride = y_stride, .uv_stride = uv_stride, .uv_pixel_stride = uv_pixel_stride,
        .left = left, .top = top, .width = width, .height = height, .bytes = bytes,
    };
    if (!picture_fits(&p)) return JNI_FALSE;
    sync_buffer(fd, DMA_BUF_SYNC_START);
    picture_copy(&p);
    sync_buffer(fd, DMA_BUF_SYNC_END);
    return JNI_TRUE;
}
