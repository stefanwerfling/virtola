/*
 * Turns the H.264 pictures a program hands VA-API back into an H.264
 * bitstream that Android's MediaCodec can decode (h264.c).
 */
#ifndef VIRTOLA_H264_H
#define VIRTOLA_H264_H

#include <stddef.h>
#include <stdint.h>

#include <va/va.h>

/* One slice of a picture: its NAL unit (header byte on, no start code) in
 * the picture's data, and its parameters. */
typedef struct {
    uint32_t offset, size;
    VASliceParameterBufferH264 parameters;
} H264Slice;

typedef struct H264 H264;

H264 *h264_new(void);
void h264_free(H264 *h);
/* Interlaced pictures are refused when the decoder shows them wrong. */
void h264_progressive_only(H264 *h, int on);

/*
 * Takes one picture (a frame, or a field): its parameters, its scaling
 * lists (NULL: flat) and its slices in data. Returns 1 with the access
 * unit to decode in *unit and *size (valid until the next call), 0 when
 * the picture is the first field of a frame, which goes with the second,
 * and -1 on pictures it cannot pass on (error says why).
 */
int h264_picture(H264 *h, const VAPictureParameterBufferH264 *p, const VAIQMatrixBufferH264 *iq,
                 const H264Slice *slices, int count, const uint8_t *data, const uint8_t **unit, size_t *size,
                 const char **error);

#endif
