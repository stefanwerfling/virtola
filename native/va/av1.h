/*
 * Turns the AV1 frames a program hands VA-API back into an AV1 bitstream
 * that Android's MediaCodec can decode (av1.c).
 */
#ifndef VIRTOLA_AV1_H
#define VIRTOLA_AV1_H

#include <stddef.h>
#include <stdint.h>

#include <va/va.h>
#include <va/va_dec_av1.h>

/* One tile of a frame: its number in raster order and where its bytes are. */
typedef struct {
    uint32_t index, offset, size;
} Av1Tile;

/* A temporal unit to decode, which gives the picture of one surface. */
typedef struct {
    const uint8_t *data;
    size_t size;
    VASurfaceID picture;
} Av1Unit;

/* Takes a unit to decode (valid during the call); returns 0, or -1 if it
 * cannot. */
typedef int (*Av1Send)(void *opaque, const Av1Unit *unit);

typedef struct Av1 Av1;

/* For a video of at most width x height. */
Av1 *av1_new(int width, int height);
void av1_free(Av1 *a);
/* Frames sent to decode, and how many of them were frames decoded twice. */
void av1_counts(const Av1 *a, unsigned int *decoded, unsigned int *twice);

/*
 * Takes one decoded frame: its picture parameters and the tiles in data.
 * Hands send the units to decode now, none while the frame waits for the
 * next one (frames that are not shown). Returns 0, or -1 on frames it
 * cannot pass on (error says why).
 */
int av1_frame(Av1 *a, const VADecPictureParameterBufferAV1 *p, const Av1Tile *tiles, int count,
              const uint8_t *data, Av1Send send, void *opaque, const char **error);

/*
 * The program shows a frame that was not shown when it was decoded
 * (show_existing_frame, which never reaches the driver). Returns 1 after
 * handing send a unit giving that surface's picture, or 0 if no frame
 * waits for it.
 */
int av1_show(Av1 *a, VASurfaceID surface, Av1Send send, void *opaque);

#endif
