/*
 * Copying a decoded picture into a surface of the VA-API driver, apart
 * from JNI so tests/native can run it on the host (virtola-video.c has
 * the JNI side, VideoBridge.kt the callers).
 *
 * The source is a YUV 4:2:0 picture as MediaCodec gives it (planes, samples
 * of bytes bytes); the destination an NV12 surface (P010 with bytes 2).
 * Both sides' numbers are checked before anything is touched: the
 * surface's come from the machine, and a wrong one must not write outside
 * the mapping.
 */
#ifndef VIRTOLA_VIDEO_COPY_H
#define VIRTOLA_VIDEO_COPY_H

#include <stdint.h>
#include <string.h>

struct picture {
    /* The surface: mapped at dst, mapped_size bytes; rows of stride bytes,
     * chroma uv_offset bytes in; width x height pixels. */
    uint8_t *dst;
    int64_t mapped_size;
    int stride, uv_offset, surface_width, surface_height;
    /* The decoder's planes and their sizes in bytes. */
    const uint8_t *y, *u, *v;
    int64_t y_size, u_size, v_size;
    int y_stride, uv_stride, uv_pixel_stride;
    /* The part to copy (cut to the surface), and the sample size (1 or 2). */
    int left, top, width, height, bytes;
};

/* The size copied: the part, cut to the surface. */
static inline int picture_width(const struct picture *p) {
    return p->width < p->surface_width ? p->width : p->surface_width;
}

static inline int picture_height(const struct picture *p) {
    return p->height < p->surface_height ? p->height : p->surface_height;
}

/*
 * True if copying reads and writes only inside the planes and the
 * mapping. All numbers are ints below 2^31, so the 64-bit sums here
 * cannot overflow.
 */
static inline int picture_fits(const struct picture *p) {
    if (!p->dst || !p->y || !p->u || !p->v) return 0;
    if (p->left < 0 || p->top < 0 || (p->left | p->top) & 1 || (p->bytes != 1 && p->bytes != 2)) return 0;
    if (p->y_stride <= 0 || p->uv_stride <= 0 || p->uv_pixel_stride <= 0) return 0;
    if (p->stride <= 0 || p->uv_offset < 0 || p->mapped_size <= 0) return 0;
    int64_t w = picture_width(p), h = picture_height(p);
    if (w <= 0 || h <= 0) return 0;
    int64_t cw = (w + 1) / 2, ch = (h + 1) / 2, bytes = p->bytes;
    /* Source: the last luma row, and the last chroma sample of each plane. */
    if (((int64_t)p->top + h - 1) * p->y_stride + ((int64_t)p->left + w) * bytes > p->y_size) return 0;
    int64_t last = ((int64_t)p->top / 2 + ch - 1) * p->uv_stride +
                   ((int64_t)p->left / 2 + cw - 1) * p->uv_pixel_stride + bytes;
    if (last > p->u_size || last > p->v_size) return 0;
    /* Destination: rows fit their stride; luma and chroma end in the mapping. */
    int64_t row = w * bytes, uv_row = 2 * cw * bytes;
    if (row > p->stride || uv_row > p->stride) return 0;
    if ((h - 1) * p->stride + row > p->mapped_size) return 0;
    if ((int64_t)p->uv_offset + (ch - 1) * p->stride + uv_row > p->mapped_size) return 0;
    return 1;
}

/* Copies; only after picture_fits() said yes. */
static inline void picture_copy(const struct picture *p) {
    int w = picture_width(p), h = picture_height(p), bytes = p->bytes;
    int cw = (w + 1) / 2, ch = (h + 1) / 2;
    /* Semi-planar U first (NV12, P010), as hardware decoders give it: V is
     * U one sample on, so rows of U cover the pairs. */
    int semi_planar = p->uv_pixel_stride == 2 * bytes && p->v == p->u + bytes;
    for (int r = 0; r < h; r++)
        memcpy(p->dst + (size_t)r * p->stride,
               p->y + (size_t)(p->top + r) * p->y_stride + (size_t)p->left * bytes, (size_t)w * bytes);
    for (int r = 0; r < ch; r++) {
        uint8_t *o = p->dst + p->uv_offset + (size_t)r * p->stride;
        size_t at = (size_t)(p->top / 2 + r) * p->uv_stride + (size_t)(p->left / 2) * p->uv_pixel_stride;
        if (semi_planar) {
            memcpy(o, p->u + at, (size_t)2 * cw * bytes);
        } else {
            for (int c = 0; c < cw; c++) {
                memcpy(o + (size_t)2 * c * bytes, p->u + at + (size_t)c * p->uv_pixel_stride, bytes);
                memcpy(o + (size_t)(2 * c + 1) * bytes, p->v + at + (size_t)c * p->uv_pixel_stride, bytes);
            }
        }
    }
}

#endif
