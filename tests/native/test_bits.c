/*
 * Tests of native/va/bits.h, the bit writer and reader the VA-API driver
 * builds H.264 and HEVC streams with: Exp-Golomb codes and emulation
 * prevention bytes, which MediaCodec rejects or misreads when wrong.
 *
 * Built and run by tests/native/run.sh.
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "../../native/va/bits.h"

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

/* The bits written, as '0' and '1' (whole bytes only). */
static const char *bits_of(const Bits *w) {
    static char text[1024];
    size_t n = 0;
    for (size_t i = 0; i < w->buf.size && n + 8 < sizeof(text); i++)
        for (int b = 7; b >= 0; b--) text[n++] = (w->buf.data[i] >> b) & 1 ? '1' : '0';
    text[n] = 0;
    return text;
}

static void free_bits(Bits *w) { free(w->buf.data); }

/* ue(v) and se(v) as the H.264 spec (9.1) gives them. */
static void test_exp_golomb_codes(void) {
    static const struct { uint32_t value; const char *code; } ue[] = {
        { 0, "1" }, { 1, "010" }, { 2, "011" }, { 3, "00100" }, { 6, "00111" }, { 7, "0001000" },
    };
    for (size_t i = 0; i < sizeof(ue) / sizeof(ue[0]); i++) {
        Bits w = { 0 };
        put_ue(&w, ue[i].value);
        size_t used = strlen(ue[i].code);
        trailing_bits(&w); /* the stop bit and zeros after the code */
        char expected[64];
        snprintf(expected, sizeof(expected), "%s1", ue[i].code);
        while (strlen(expected) % 8) strcat(expected, "0");
        CHECK(strcmp(bits_of(&w), expected) == 0, "ue(%u): %s, expected %s (%zu bits)", ue[i].value,
              bits_of(&w), expected, used);
        free_bits(&w);
    }
    static const struct { int32_t value; uint32_t as_ue; } se[] = {
        { 0, 0 }, { 1, 1 }, { -1, 2 }, { 2, 3 }, { -2, 4 }, { 26, 51 }, { -26, 52 },
    };
    for (size_t i = 0; i < sizeof(se) / sizeof(se[0]); i++) {
        Bits a = { 0 }, b = { 0 };
        put_se(&a, se[i].value);
        trailing_bits(&a);
        put_ue(&b, se[i].as_ue);
        trailing_bits(&b);
        CHECK(a.buf.size == b.buf.size && memcmp(a.buf.data, b.buf.data, a.buf.size) == 0, "se(%d) is not ue(%u)",
              se[i].value, se[i].as_ue);
        free_bits(&a);
        free_bits(&b);
    }
}

static void test_exp_golomb_round_trip(void) {
    static const uint32_t big[] = { 65535, 65536, 1u << 20, 0x7FFFFFFE, 0xFFFFFFFE };
    Bits w = { 0 };
    for (uint32_t v = 0; v < 70000; v++) put_ue(&w, v);
    for (size_t i = 0; i < sizeof(big) / sizeof(big[0]); i++) put_ue(&w, big[i]);
    for (int32_t v = -3000; v <= 3000; v++) put_se(&w, v);
    put(&w, 13, 0x1abc);
    trailing_bits(&w);
    CHECK(!w.buf.failed, "writing failed");

    Reader r = { .data = w.buf.data, .size = w.buf.size, .raw = 1 };
    for (uint32_t v = 0; v < 70000; v++) {
        uint32_t got = get_ue(&r);
        if (got != v) {
            CHECK(got == v, "ue %u read as %u", v, got);
            break;
        }
    }
    for (size_t i = 0; i < sizeof(big) / sizeof(big[0]); i++) {
        uint32_t got = get_ue(&r);
        CHECK(got == big[i], "ue %u read as %u", big[i], got);
    }
    for (int32_t v = -3000; v <= 3000; v++) {
        uint32_t code = get_ue(&r);
        int32_t got = code & 1 ? (int32_t)((code + 1) / 2) : -(int32_t)(code / 2);
        if (got != v) {
            CHECK(got == v, "se %d read as %d", v, got);
            break;
        }
    }
    CHECK(get(&r, 13) == 0x1abc, "fixed-width bits");
    CHECK(get_bit(&r) == 1, "the stop bit");
    CHECK(!r.failed, "reading failed");
    free_bits(&w);
}

/* Reading past the end sets failed and does not run away. */
static void test_reader_end(void) {
    static const uint8_t zeros[2] = { 0, 0 };
    Reader r = { .data = zeros, .size = sizeof(zeros), .raw = 1 };
    get_ue(&r);
    CHECK(r.failed, "a code longer than the data");
}

static int escaped_equals(const uint8_t *in, size_t n, const uint8_t *expected, size_t m) {
    Buf out = { 0 };
    add_escaped(&out, in, n);
    int ok = out.size == m && memcmp(out.data, expected, m) == 0;
    free(out.data);
    return ok;
}

/* Emulation prevention (H.264 7.4.1, HEVC 7.4.2): 00 00 then 00..03 gets a 03 in between. */
static void test_emulation_prevention(void) {
    static const uint8_t a[] = { 0, 0, 0 }, a_out[] = { 0, 0, 3, 0 };
    static const uint8_t b[] = { 0, 0, 1 }, b_out[] = { 0, 0, 3, 1 };
    static const uint8_t c[] = { 0, 0, 3 }, c_out[] = { 0, 0, 3, 3 };
    static const uint8_t d[] = { 0, 0, 4 }, d_out[] = { 0, 0, 4 };
    static const uint8_t e[] = { 0, 0, 0, 0, 0 }, e_out[] = { 0, 0, 3, 0, 0, 3, 0 };
    static const uint8_t f[] = { 5, 0, 0, 2, 0, 0 }, f_out[] = { 5, 0, 0, 3, 2, 0, 0 };
    CHECK(escaped_equals(a, sizeof(a), a_out, sizeof(a_out)), "00 00 00");
    CHECK(escaped_equals(b, sizeof(b), b_out, sizeof(b_out)), "00 00 01");
    CHECK(escaped_equals(c, sizeof(c), c_out, sizeof(c_out)), "00 00 03");
    CHECK(escaped_equals(d, sizeof(d), d_out, sizeof(d_out)), "00 00 04");
    CHECK(escaped_equals(e, sizeof(e), e_out, sizeof(e_out)), "00 00 00 00 00");
    CHECK(escaped_equals(f, sizeof(f), f_out, sizeof(f_out)), "05 00 00 02 00 00");
}

/* Random payloads, mostly zeros and small bytes: escaping leaves no start
 * code pattern, and unescaping and the escaped reader give them back. */
static void test_escape_round_trip(void) {
    srand(1);
    for (int round = 0; round < 2000; round++) {
        size_t n = 1 + rand() % 200;
        uint8_t *in = malloc(n);
        for (size_t i = 0; i < n; i++) in[i] = rand() % 3 ? 0 : rand() % 5;
        in[n - 1] |= 0x80; /* a payload ends with its stop bit */

        Buf escaped = { 0 }, back = { 0 };
        add_escaped(&escaped, in, n);
        for (size_t i = 2; i < escaped.size; i++) {
            if (escaped.data[i - 2] == 0 && escaped.data[i - 1] == 0 && escaped.data[i] <= 2) {
                CHECK(0, "round %d: 00 00 %02x at %zu after escaping", round, escaped.data[i], i);
                break;
            }
        }
        unescape(&back, escaped.data, escaped.size);
        CHECK(back.size == n && memcmp(back.data, in, n) == 0, "round %d: unescaped differs", round);

        Reader r = { .data = escaped.data, .size = escaped.size };
        int same = 1;
        for (size_t i = 0; i < n * 8 && same; i++) same = get_bit(&r) == ((in[i >> 3] >> (7 - (i & 7))) & 1);
        CHECK(same && !r.failed, "round %d: reader over the escaped payload", round);

        free(in);
        free(escaped.data);
        free(back.data);
    }
}

static void test_nal_unit(void) {
    Bits w = { 0 };
    put(&w, 16, 0);
    put(&w, 8, 1);
    trailing_bits(&w);
    static const uint8_t header[2] = { 0x40, 0x01 };
    Buf out = { 0 };
    add_nal(&out, header, 2, &w.buf);
    static const uint8_t expected[] = { 0, 0, 0, 1, 0x40, 0x01, 0, 0, 3, 1, 0x80 };
    CHECK(out.size == sizeof(expected) && memcmp(out.data, expected, out.size) == 0, "start code, header, escaped rbsp");
    free(out.data);
    free_bits(&w);
}

static void test_copy_bits(void) {
    static const uint8_t data[2] = { 0xA5, 0x3C }; /* 1010 0101 0011 1100 */
    Bits w = { 0 };
    copy_bits(&w, data, 3, 11); /* 0 0101 001 */
    CHECK(w.buf.size == 1 && w.buf.data[0] == 0x29, "bits 3..11: %s", bits_of(&w));
    free_bits(&w);
}

int main(void) {
    test_exp_golomb_codes();
    test_exp_golomb_round_trip();
    test_reader_end();
    test_emulation_prevention();
    test_escape_round_trip();
    test_nal_unit();
    test_copy_bits();
    if (failures) {
        fprintf(stderr, "test_bits: %d failed\n", failures);
        return 1;
    }
    printf("test_bits: ok\n");
    return 0;
}
