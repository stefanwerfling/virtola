/*
 * Tests of native/video/copy.h, which writes decoded pictures into the
 * VA-API driver's surfaces: the surface's size, stride and chroma offset
 * come from the machine, so wrong ones must be refused, never written
 * past. Every buffer here has exactly the size it is said to have, so the
 * address sanitizer catches any byte read or written outside.
 *
 * Built and run by tests/native/run.sh.
 */
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../../native/video/copy.h"

static int failures;

#define CHECK(cond, ...)                                                   \
    do {                                                                   \
        if (!(cond)) {                                                     \
            failures++;                                                    \
            fprintf(stderr, "%s:%d: %s: ", __FILE__, __LINE__, #cond);     \
            fprintf(stderr, __VA_ARGS__);                                  \
            fputc('\n', stderr);                                           \
        }                                                                  \
    } while (0)

/* A buffer of exactly size bytes (at least 1, so it is a real one). */
static uint8_t *buffer(int64_t size, int fill) {
    uint8_t *b = malloc(size > 0 ? (size_t)size : 1);
    if (!b) abort();
    memset(b, fill, size > 0 ? (size_t)size : 1);
    return b;
}

/*
 * A planar 8-bit picture of w x h: luma y*16 + x, U 100 + i, V 200 + i
 * (i the chroma sample's index), planes without padding.
 */
struct planes {
    uint8_t *y, *u, *v;
    int64_t y_size, uv_size;
    int y_stride, uv_stride;
};

static struct planes planar(int w, int h) {
    struct planes s = { .y_stride = w, .uv_stride = (w + 1) / 2 };
    s.y_size = (int64_t)w * h;
    s.uv_size = (int64_t)s.uv_stride * ((h + 1) / 2);
    s.y = buffer(s.y_size, 0);
    s.u = buffer(s.uv_size, 0);
    s.v = buffer(s.uv_size, 0);
    for (int r = 0; r < h; r++)
        for (int c = 0; c < w; c++) s.y[r * w + c] = (uint8_t)(r * 16 + c);
    for (int i = 0; i < s.uv_size; i++) {
        s.u[i] = (uint8_t)(100 + i);
        s.v[i] = (uint8_t)(200 + i);
    }
    return s;
}

static void free_planes(struct planes *s) {
    free(s->y);
    free(s->u);
    free(s->v);
}

/* A picture copying all of s into a surface of w x h with the given layout. */
static struct picture picture_of(const struct planes *s, int w, int h, uint8_t *dst, int64_t size, int stride,
                                 int uv_offset) {
    return (struct picture){
        .dst = dst, .mapped_size = size, .stride = stride, .uv_offset = uv_offset,
        .surface_width = w, .surface_height = h,
        .y = s->y, .u = s->u, .v = s->v, .y_size = s->y_size, .u_size = s->uv_size, .v_size = s->uv_size,
        .y_stride = s->y_stride, .uv_stride = s->uv_stride, .uv_pixel_stride = 1,
        .left = 0, .top = 0, .width = w, .height = h, .bytes = 1,
    };
}

/* Planar to NV12 with padded rows: samples where they belong, padding untouched. */
static void test_planar_to_nv12(void) {
    const int w = 6, h = 4, stride = 8, uv_offset = stride * h;
    struct planes s = planar(w, h);
    int64_t size = uv_offset + (int64_t)stride * (h / 2);
    uint8_t *dst = buffer(size, 0xee);
    struct picture p = picture_of(&s, w, h, dst, size, stride, uv_offset);
    CHECK(picture_fits(&p), "a picture that fits exactly is refused");
    picture_copy(&p);
    for (int r = 0; r < h; r++) {
        for (int c = 0; c < w; c++) CHECK(dst[r * stride + c] == r * 16 + c, "luma %d,%d", r, c);
        for (int c = w; c < stride; c++) CHECK(dst[r * stride + c] == 0xee, "luma padding %d,%d written", r, c);
    }
    for (int r = 0; r < h / 2; r++)
        for (int c = 0; c < w / 2; c++) {
            int i = r * s.uv_stride + c;
            CHECK(dst[uv_offset + r * stride + 2 * c] == 100 + i, "U %d,%d", r, c);
            CHECK(dst[uv_offset + r * stride + 2 * c + 1] == 200 + i, "V %d,%d", r, c);
        }
    free(dst);
    free_planes(&s);
}

/* Semi-planar sources (V one sample after U in one buffer), 8 and 16 bits. */
static void test_semi_planar(int bytes) {
    const int w = 4, h = 2, stride = w * bytes, uv_offset = stride * h;
    int64_t y_size = (int64_t)w * h * bytes, uv_size = (int64_t)w * bytes; /* one row of pairs */
    uint8_t *y = buffer(y_size, 7);
    /* UVUV...: U at 0, V at bytes; each plane's buffer ends with its last sample. */
    uint8_t *uv = buffer(uv_size, 0);
    for (int i = 0; i < uv_size; i++) uv[i] = (uint8_t)(50 + i);
    int64_t size = uv_offset + (int64_t)stride;
    uint8_t *dst = buffer(size, 0);
    struct picture p = {
        .dst = dst, .mapped_size = size, .stride = stride, .uv_offset = uv_offset,
        .surface_width = w, .surface_height = h,
        .y = y, .u = uv, .v = uv + bytes, .y_size = y_size, .u_size = uv_size - bytes, .v_size = uv_size - bytes,
        .y_stride = w * bytes, .uv_stride = w * bytes, .uv_pixel_stride = 2 * bytes,
        .left = 0, .top = 0, .width = w, .height = h, .bytes = bytes,
    };
    CHECK(picture_fits(&p), "semi-planar %d-byte picture refused", bytes);
    picture_copy(&p);
    CHECK(memcmp(dst + uv_offset, uv, (size_t)uv_size) == 0, "semi-planar %d-byte chroma differs", bytes);
    CHECK(dst[0] == 7 && dst[uv_offset - 1] == 7, "semi-planar %d-byte luma", bytes);
    free(dst);
    free(uv);
    free(y);
}

/* A crop at (2, 2), cut to a smaller surface, with an odd width. */
static void test_crop_and_cut(void) {
    const int w = 10, h = 8;
    struct planes s = planar(w, h);
    const int sw = 3, sh = 3, stride = 4, uv_offset = stride * sh;
    int64_t size = uv_offset + (int64_t)stride * 2;
    uint8_t *dst = buffer(size, 0);
    struct picture p = picture_of(&s, sw, sh, dst, size, stride, uv_offset);
    p.left = 2;
    p.top = 2;
    p.width = 5; /* more than the surface: cut to 3 */
    p.height = 5;
    CHECK(picture_fits(&p), "crop refused");
    picture_copy(&p);
    CHECK(dst[0] == 2 * 16 + 2, "crop starts at (2, 2): %d", dst[0]);
    CHECK(dst[2 * stride + 2] == 4 * 16 + 4, "last luma sample: %d", dst[2 * stride + 2]);
    /* Odd width 3: two chroma pairs per row, the second covering column 2. */
    CHECK(dst[uv_offset] == 100 + 1 * s.uv_stride + 1, "first U of the crop: %d", dst[uv_offset]);
    free(dst);
    free_planes(&s);
}

/* Wrong numbers, one at a time, each refused. */
static void test_refused(void) {
    const int w = 6, h = 4, stride = 8, uv_offset = stride * h;
    struct planes s = planar(w, h);
    /* The least that holds it: the last chroma row needs no padding. */
    int64_t size = uv_offset + (int64_t)stride * (h / 2 - 1) + w;
    uint8_t *dst = buffer(size, 0);
    const struct picture good = picture_of(&s, w, h, dst, size, stride, uv_offset);
    struct picture p = good;
    CHECK(picture_fits(&p), "the least mapping that holds it is refused");
    picture_copy(&p); /* into exactly that many bytes */
#define REFUSED(what, body)                                         \
    do {                                                            \
        p = good;                                                   \
        body;                                                       \
        CHECK(!picture_fits(&p), "%s: accepted", what);             \
    } while (0)
    REFUSED("mapping one byte short of the chroma", p.mapped_size = size - 1);
    REFUSED("mapping one byte short of the luma", { p.uv_offset = 0; p.mapped_size = (int64_t)stride * (h - 1) + w - 1; });
    REFUSED("mapping of 0 bytes", p.mapped_size = 0);
    REFUSED("negative mapping", p.mapped_size = -1);
    REFUSED("stride shorter than a row", p.stride = w - 1);
    REFUSED("stride 0", p.stride = 0);
    REFUSED("negative stride", p.stride = -stride);
    REFUSED("huge stride", p.stride = INT_MAX);
    REFUSED("chroma one byte past the end", p.uv_offset = uv_offset + 1);
    REFUSED("chroma starting past the end", p.uv_offset = (int)size);
    REFUSED("huge chroma offset", p.uv_offset = INT_MAX);
    REFUSED("negative chroma offset", p.uv_offset = -1);
    REFUSED("no surface", p.dst = NULL);
    REFUSED("surface 0 x 0", { p.surface_width = 0; p.surface_height = 0; });
    REFUSED("negative surface", p.surface_width = -4);
    REFUSED("luma plane one byte short", p.y_size = s.y_size - 1);
    REFUSED("U plane one byte short", p.u_size = s.uv_size - 1);
    REFUSED("V plane one byte short", p.v_size = s.uv_size - 1);
    REFUSED("negative luma stride", p.y_stride = -w);
    REFUSED("chroma pixel stride 0", p.uv_pixel_stride = 0);
    REFUSED("odd left", p.left = 1);
    REFUSED("negative top", p.top = -2);
    REFUSED("crop past the picture", { p.top = 2; });
    REFUSED("huge top", p.top = INT_MAX - 1);
    REFUSED("huge left", p.left = INT_MAX - 1);
    REFUSED("3-byte samples", p.bytes = 3);
    REFUSED("16-bit samples in 8-bit planes", p.bytes = 2);
#undef REFUSED
    free(dst);
    free_planes(&s);
}

/* A number from a mix of small ones and extremes. */
static int any(int small) {
    static const int extremes[] = { INT_MIN, -65536, -2, -1, 0, 1, 2, 65536, INT_MAX / 2, INT_MAX - 1, INT_MAX };
    return rand() % 8 == 0 ? extremes[rand() % (int)(sizeof(extremes) / sizeof(extremes[0]))] : rand() % small;
}

/*
 * Random numbers, the buffers exactly as large as said: whatever
 * picture_fits() accepts must copy without touching anything outside
 * (the sanitizer stops the test otherwise).
 */
static void test_random_numbers(void) {
    srand(1);
    int accepted = 0;
    for (int i = 0; i < 200000; i++) {
        int64_t size = 1 + rand() % 4096, y_size = 1 + rand() % 4096, u_size = 1 + rand() % 2048,
                v_size = 1 + rand() % 2048;
        uint8_t *dst = buffer(size, 0), *y = buffer(y_size, 1), *u = buffer(u_size, 2), *v = buffer(v_size, 3);
        struct picture p = {
            .dst = dst, .mapped_size = size, .stride = any(128), .uv_offset = any(4096),
            .surface_width = any(64), .surface_height = any(64),
            .y = y, .u = u, .v = v, .y_size = y_size, .u_size = u_size, .v_size = v_size,
            .y_stride = any(128), .uv_stride = any(128), .uv_pixel_stride = any(4),
            .left = any(16) & ~1, .top = any(16) & ~1, .width = any(64), .height = any(64), .bytes = 1 + rand() % 2,
        };
        if (picture_fits(&p)) {
            picture_copy(&p);
            accepted++;
        }
        free(dst);
        free(y);
        free(u);
        free(v);
    }
    /* Not a test of the checks, but of this test: some must get through. */
    CHECK(accepted > 1000, "only %d random pictures fitted", accepted);
}

int main(void) {
    test_planar_to_nv12();
    test_semi_planar(1);
    test_semi_planar(2);
    test_crop_and_cut();
    test_refused();
    test_random_numbers();
    if (failures) {
        fprintf(stderr, "%d failures\n", failures);
        return 1;
    }
    puts("video copy: ok");
    return 0;
}
