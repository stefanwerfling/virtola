/*
 * Bits for the H.264 and HEVC writers (h264.c, hevc.c): a growing buffer,
 * writing and reading Exp-Golomb coded bits, and NAL units with their
 * emulation prevention bytes.
 */
#ifndef VIRTOLA_BITS_H
#define VIRTOLA_BITS_H

#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    uint8_t *data;
    size_t size, capacity;
    int failed;
} Buf;

typedef struct {
    Buf buf;
    uint32_t acc;
    int bits;
} Bits;

static inline void buf_add(Buf *b, const void *data, size_t size) {
    if (b->failed) return;
    if (b->size + size > b->capacity) {
        size_t capacity = (b->size + size) * 2 + 256;
        uint8_t *p = realloc(b->data, capacity);
        if (!p) {
            b->failed = 1;
            return;
        }
        b->data = p;
        b->capacity = capacity;
    }
    memcpy(b->data + b->size, data, size);
    b->size += size;
}

static inline void put(Bits *w, int n, uint32_t value) {
    for (int i = n - 1; i >= 0; i--) {
        w->acc = (w->acc << 1) | ((value >> i) & 1);
        if (++w->bits == 8) {
            uint8_t byte = w->acc;
            buf_add(&w->buf, &byte, 1);
            w->acc = 0;
            w->bits = 0;
        }
    }
}

static inline void put_bit(Bits *w, int bit) { put(w, 1, bit != 0); }

static inline void put_ue(Bits *w, uint32_t value) {
    uint64_t v = (uint64_t)value + 1;
    int n = 0;
    while (v >> (n + 1)) n++;
    put(w, n, 0);
    put(w, n + 1, (uint32_t)v);
}

static inline void put_se(Bits *w, int32_t value) { put_ue(w, value > 0 ? 2 * (uint32_t)value - 1 : -2 * (int64_t)value); }

static inline void trailing_bits(Bits *w) {
    put_bit(w, 1);
    while (w->bits) put_bit(w, 0);
}

/* Bytes of a NAL unit's payload with emulation prevention bytes put in. */
static inline void add_escaped(Buf *out, const uint8_t *data, size_t size) {
    static const uint8_t three = 3;
    int zeros = 0;
    for (size_t i = 0; i < size; i++) {
        if (zeros >= 2 && data[i] <= 3) {
            buf_add(out, &three, 1);
            zeros = 0;
        }
        buf_add(out, &data[i], 1);
        zeros = data[i] ? 0 : zeros + 1;
    }
}

/* A NAL unit with a start code: its header (header_size bytes), then the
 * payload rbsp. */
static inline void add_nal(Buf *out, const uint8_t *header, int header_size, const Buf *rbsp) {
    static const uint8_t start[4] = { 0, 0, 0, 1 };
    buf_add(out, start, 4);
    buf_add(out, header, header_size);
    add_escaped(out, rbsp->data, rbsp->size);
    if (rbsp->failed) out->failed = 1;
}

/* The payload of a NAL unit without its emulation prevention bytes. */
static inline void unescape(Buf *out, const uint8_t *data, size_t size) {
    int zeros = 0;
    for (size_t i = 0; i < size; i++) {
        if (zeros >= 2 && data[i] == 3) {
            zeros = 0;
            continue;
        }
        buf_add(out, &data[i], 1);
        zeros = data[i] ? 0 : zeros + 1;
    }
}

/* Copies bits [from, to) of data. */
static inline void copy_bits(Bits *w, const uint8_t *data, size_t from, size_t to) {
    for (size_t i = from; i < to; i++) put_bit(w, (data[i >> 3] >> (7 - (i & 7))) & 1);
}

/* Reading a slice header: Exp-Golomb codes over the NAL unit without its
 * emulation prevention bytes. */
typedef struct {
    const uint8_t *data;
    size_t size, bit;
    int zeros;
    uint8_t current;
    int failed;
    int raw; /* without emulation prevention bytes already */
} Reader;

static inline int get_bit(Reader *r) {
    if ((r->bit & 7) == 0) {
        size_t byte = r->bit >> 3;
        if (byte >= r->size) {
            r->failed = 1;
            return 0;
        }
        uint8_t c = r->data[byte];
        if (!r->raw && r->zeros >= 2 && c == 3) { /* emulation prevention */
            r->zeros = 0;
            r->data++;
            r->size--;
            return get_bit(r);
        }
        r->zeros = c ? 0 : r->zeros + 1;
        r->current = c;
    }
    return (r->current >> (7 - (r->bit++ & 7))) & 1;
}

static inline uint32_t get(Reader *r, int n) {
    uint32_t v = 0;
    while (n--) v = (v << 1) | get_bit(r);
    return v;
}

static inline uint32_t get_ue(Reader *r) {
    int n = 0;
    while (!get_bit(r) && !r->failed && n < 32) n++;
    return n >= 32 ? (r->failed = 1, 0) : (1u << n) - 1 + get(r, n);
}

#endif
