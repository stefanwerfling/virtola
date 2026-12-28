/*
 * For app.virtola.VideoBridge: writes the pictures MediaCodec decodes
 * straight into the VA-API driver's surfaces (dma-bufs the driver in the
 * machine shares, native/va/virtola-va.c), one copy per picture.
 */
#include <jni.h>
#include <linux/dma-buf.h>
#include <stdint.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/mman.h>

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
 * (MediaCodec's image planes, samples of bytes bytes) into an NV12 surface
 * (P010 with bytes 2) of surface_width x surface_height, cut to fit, mapped
 * at address with mapped_size bytes. False if the planes or the surface
 * are not what they say: nothing is read or written outside them. The
 * surface's numbers come from the machine and are checked like the rest.
 */
JNIEXPORT jboolean JNICALL FN(copyPicture)(JNIEnv *env, jclass cls, jint fd, jlong address, jlong mapped_size,
                                           jint stride,
                                           jint uv_offset, jint surface_width, jint surface_height,
                                           jobject jy, jint y_stride, jobject ju, jobject jv, jint uv_stride,
                                           jint uv_pixel_stride, jint left, jint top, jint width, jint height,
                                           jint bytes) {
    (void)cls;
    const uint8_t *y = (*env)->GetDirectBufferAddress(env, jy);
    const uint8_t *u = (*env)->GetDirectBufferAddress(env, ju);
    const uint8_t *v = (*env)->GetDirectBufferAddress(env, jv);
    jlong y_size = (*env)->GetDirectBufferCapacity(env, jy);
    jlong u_size = (*env)->GetDirectBufferCapacity(env, ju);
    jlong v_size = (*env)->GetDirectBufferCapacity(env, jv);
    if (!y || !u || !v || !address || left < 0 || top < 0 || (left | top) & 1 || (bytes != 1 && bytes != 2))
        return JNI_FALSE;
    if (y_stride <= 0 || uv_stride <= 0 || uv_pixel_stride <= 0 || stride <= 0 || uv_offset < 0 || mapped_size <= 0)
        return JNI_FALSE;
    int w = width < surface_width ? width : surface_width;
    int h = height < surface_height ? height : surface_height;
    int cw = (w + 1) / 2, ch = (h + 1) / 2;
    if (w <= 0 || h <= 0) return JNI_FALSE;
    if ((jlong)(top + h - 1) * y_stride + (jlong)(left + w) * bytes > y_size) return JNI_FALSE;
    jlong last = (jlong)(top / 2 + ch - 1) * uv_stride + (jlong)(left / 2 + cw - 1) * uv_pixel_stride + bytes;
    if (last > u_size || last > v_size) return JNI_FALSE;
    /* Where the rows end in the surface. All factors are below 2^31, so the
     * sums fit 64 bits. */
    int64_t row = (int64_t)w * bytes, uv_row = (int64_t)2 * cw * bytes;
    if (row > stride || uv_row > stride) return JNI_FALSE;
    if ((int64_t)(h - 1) * stride + row > mapped_size) return JNI_FALSE;
    if ((int64_t)uv_offset + (int64_t)(ch - 1) * stride + uv_row > mapped_size) return JNI_FALSE;
    /* Semi-planar U first (NV12, P010), as hardware decoders give it: V is
     * U one sample on, so rows of U cover the pairs. */
    int semi_planar = uv_pixel_stride == 2 * bytes && v == u + bytes;

    uint8_t *dst = (uint8_t *)(uintptr_t)address;
    sync_buffer(fd, DMA_BUF_SYNC_START);
    for (int r = 0; r < h; r++)
        memcpy(dst + (size_t)r * stride, y + (size_t)(top + r) * y_stride + (size_t)left * bytes, (size_t)w * bytes);
    for (int r = 0; r < ch; r++) {
        uint8_t *o = dst + uv_offset + (size_t)r * stride;
        size_t at = (size_t)(top / 2 + r) * uv_stride + (size_t)(left / 2) * uv_pixel_stride;
        if (semi_planar) {
            memcpy(o, u + at, (size_t)2 * cw * bytes);
        } else {
            for (int c = 0; c < cw; c++) {
                memcpy(o + (size_t)2 * c * bytes, u + at + (size_t)c * uv_pixel_stride, bytes);
                memcpy(o + (size_t)(2 * c + 1) * bytes, v + at + (size_t)c * uv_pixel_stride, bytes);
            }
        }
    }
    sync_buffer(fd, DMA_BUF_SYNC_END);
    return JNI_TRUE;
}
