/* SHA-1 for the X server (its "libsha1" choice): glyph and keymap hashes. */
#ifndef LIBSHA1_H
#define LIBSHA1_H

#include <stddef.h>
#include <stdint.h>

typedef struct {
    uint32_t h[5];
    uint64_t length; /* bytes hashed so far */
    unsigned char block[64];
    size_t used; /* bytes in block */
} sha1_ctx;

void sha1_begin(sha1_ctx *ctx);
void sha1_hash(const unsigned char *data, unsigned long len, sha1_ctx *ctx);
void sha1_end(unsigned char hval[20], sha1_ctx *ctx);

#endif
