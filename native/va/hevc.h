/*
 * Turns the HEVC pictures a program hands VA-API back into an HEVC
 * bitstream that Android's MediaCodec can decode (hevc.c).
 */
#ifndef VIRTOLA_HEVC_H
#define VIRTOLA_HEVC_H

#include <stddef.h>
#include <stdint.h>

#include <va/va.h>
#include <va/va_dec_hevc.h>

/* One slice segment of a picture: its NAL unit (header on, no start code)
 * in the picture's data, and its parameters. */
typedef struct {
    uint32_t offset, size;
    VASliceParameterBufferHEVC parameters;
} HevcSlice;

typedef struct Hevc Hevc;

Hevc *hevc_new(void);
void hevc_free(Hevc *h);

/*
 * Takes one picture: its parameters, its scaling lists (NULL if it has
 * none) and its slice segments in data. Returns 0 with the access unit to
 * decode in *unit and *size (valid until the next call), or -1 on pictures
 * it cannot pass on (error says why).
 */
int hevc_picture(Hevc *h, const VAPictureParameterBufferHEVC *p, const VAIQMatrixBufferHEVC *iq,
                 const HevcSlice *slices, int count, const uint8_t *data, const uint8_t **unit, size_t *size,
                 const char **error);

#endif
