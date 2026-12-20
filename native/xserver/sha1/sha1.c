/* SHA-1 (FIPS 180-4), small and plain: the X server hashes little with it. */
#include "libsha1.h"

#include <string.h>

static uint32_t rol(uint32_t x, int n) { return x << n | x >> (32 - n); }

static void compress(sha1_ctx *ctx, const unsigned char *p)
{
    uint32_t w[80];
    for (int i = 0; i < 16; i++)
        w[i] = (uint32_t)p[4 * i] << 24 | (uint32_t)p[4 * i + 1] << 16 |
               (uint32_t)p[4 * i + 2] << 8 | p[4 * i + 3];
    for (int i = 16; i < 80; i++)
        w[i] = rol(w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16], 1);

    uint32_t a = ctx->h[0], b = ctx->h[1], c = ctx->h[2], d = ctx->h[3], e = ctx->h[4];
    for (int i = 0; i < 80; i++) {
        uint32_t f, k;
        if (i < 20) { f = (b & c) | (~b & d); k = 0x5a827999; }
        else if (i < 40) { f = b ^ c ^ d; k = 0x6ed9eba1; }
        else if (i < 60) { f = (b & c) | (b & d) | (c & d); k = 0x8f1bbcdc; }
        else { f = b ^ c ^ d; k = 0xca62c1d6; }
        uint32_t t = rol(a, 5) + f + e + k + w[i];
        e = d; d = c; c = rol(b, 30); b = a; a = t;
    }
    ctx->h[0] += a; ctx->h[1] += b; ctx->h[2] += c; ctx->h[3] += d; ctx->h[4] += e;
}

void sha1_begin(sha1_ctx *ctx)
{
    static const uint32_t init[5] = { 0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476, 0xc3d2e1f0 };
    memcpy(ctx->h, init, sizeof init);
    ctx->length = 0;
    ctx->used = 0;
}

void sha1_hash(const unsigned char *data, unsigned long len, sha1_ctx *ctx)
{
    ctx->length += len;
    while (len > 0) {
        size_t n = 64 - ctx->used;
        if (n > len)
            n = len;
        memcpy(ctx->block + ctx->used, data, n);
        ctx->used += n;
        data += n;
        len -= n;
        if (ctx->used == 64) {
            compress(ctx, ctx->block);
            ctx->used = 0;
        }
    }
}

void sha1_end(unsigned char hval[20], sha1_ctx *ctx)
{
    uint64_t bits = ctx->length * 8;
    unsigned char pad = 0x80;
    sha1_hash(&pad, 1, ctx);
    pad = 0;
    while (ctx->used != 56)
        sha1_hash(&pad, 1, ctx);
    unsigned char len[8];
    for (int i = 0; i < 8; i++)
        len[i] = bits >> (56 - 8 * i);
    sha1_hash(len, 8, ctx);
    for (int i = 0; i < 20; i++)
        hval[i] = ctx->h[i / 4] >> (24 - 8 * (i % 4));
}
