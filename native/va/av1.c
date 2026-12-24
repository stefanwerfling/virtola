/*
 * AV1 for MediaCodec.
 *
 * VA-API hands a driver only the tile data of each AV1 frame; the headers
 * arrive parsed, in VADecPictureParameterBufferAV1. MediaCodec wants the
 * bitstream, so this writes a sequence header and a frame header for every
 * frame from those parameters and puts the tiles behind them.
 *
 * What VA-API does not say, and how this gets by:
 * - Which reference slots a frame refreshes (refresh_frame_flags). The
 *   program only names the frames in its slots before each frame
 *   (ref_frame_map), so the next frame tells where a frame went. The
 *   decoder here keeps slots of its own: a frame goes into a slot whose
 *   frame the program no longer holds, and frames are found by surface, not
 *   by slot. A frame that is not shown waits for the next one, which tells
 *   whether it was kept. A shown frame is decoded at once; if every slot
 *   still holds a frame the program has, it is decoded without refreshing
 *   anything and decoded once more, not shown, when the next frame tells
 *   where it went.
 * - show_existing_frame: the program shows a frame decoded earlier without
 *   telling the driver. Frames that are not shown when decoded but may be
 *   later are shown right after decoding (flush), and their pictures wait
 *   in their surfaces. av1_show covers the rest: frames still on hold, and
 *   key frames, which showing again would change.
 * - Parsing details: every frame gets its size coded, tiles get 4-byte
 *   sizes, and the sequence header allows every tool the frame headers then
 *   switch on or off per frame. Only the decoded pictures have to match.
 *
 * Syntax and names follow the AV1 specification, section 5.
 */
#include "av1.h"

#include <stdlib.h>
#include <string.h>

enum { KEY_FRAME, INTER_FRAME, INTRA_ONLY_FRAME, SWITCH_FRAME };
enum { OBU_SEQUENCE_HEADER = 1, OBU_FRAME_HEADER = 3, OBU_TILE_GROUP = 4 };
enum { IDENTITY, TRANSLATION, ROTZOOM, AFFINE };

#define SLOTS 8
#define REFS 7
#define PRIMARY_REF_NONE 7
#define ALL_SLOTS 0xff
#define MAX_PENDING 16
#define TILE_SIZE_BYTES 4
#define MAX_TILE_COLS 64
#define MAX_TILE_ROWS 64
#define WARPEDMODEL_PREC_BITS 16

typedef struct {
    uint8_t *data;
    size_t size, capacity;
    int failed;
} Buf;

typedef struct {
    Buf buf;
    int used; /* bits written into the last byte */
} Bits;

/* What the decoder keeps of a frame in a slot. */
typedef struct {
    VASurfaceID surface; /* as the program's ref_frame_map names it */
    VASurfaceID display; /* where its picture goes (differs with film grain) */
    int frame_type, order_hint;
    int unshown; /* not shown yet, but showable */
    int32_t gm[REFS][6];
} Frame;

typedef struct {
    int used;
    Frame frame;
} Slot;

/* A frame on hold until the next one says whether the program kept it. */
typedef struct {
    VADecPictureParameterBufferAV1 p;
    Av1Tile *tiles;
    int count;
    uint8_t *data;
    /* Decoded and shown already; sent again only to store it. */
    int decoded;
} Pending;

struct Av1 {
    int max_width, max_height;
    int sent_sequence;
    Slot slots[SLOTS];
    Pending pending[MAX_PENDING];
    int pending_count;
    /* Frames decoded, and those decoded a second time (to store them). */
    unsigned int decoded, decoded_twice;
    /* The unit being put together, and where finished ones go. */
    Buf unit;
    Av1Send send;
    void *opaque;
};

/* Bytes and bits */

static void buf_add(Buf *b, const void *data, size_t size) {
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

static void put_bit(Bits *w, int bit) {
    if (w->used == 0 || w->used == 8) {
        uint8_t zero = 0;
        buf_add(&w->buf, &zero, 1);
        w->used = 0;
    }
    if (w->buf.failed) return;
    if (bit) w->buf.data[w->buf.size - 1] |= 0x80 >> w->used;
    w->used++;
}

static void put(Bits *w, int n, uint32_t value) {
    for (int i = n - 1; i >= 0; i--) put_bit(w, (value >> i) & 1);
}

static void put_signed(Bits *w, int n, int value) { put(w, n, (uint32_t)value & ((1u << n) - 1)); }

/* ns(n): a value below n in the fewest bits. */
static void put_ns(Bits *w, uint32_t n, uint32_t value) {
    int bits = 0;
    while (bits < 32 && (1u << bits) <= n) bits++;
    uint32_t m = (1u << bits) - n;
    if (value < m) {
        put(w, bits - 1, value);
    } else {
        uint32_t y = value + m;
        put(w, bits - 1, y >> 1);
        put_bit(w, y & 1);
    }
}

static void trailing_bits(Bits *w) {
    put_bit(w, 1);
    while (w->used != 8) put_bit(w, 0);
}

static void byte_alignment(Bits *w) {
    while (w->used != 0 && w->used != 8) put_bit(w, 0);
}

/* An OBU with its size, from a finished payload. */
static void add_obu(Buf *out, int type, const Buf *payload) {
    uint8_t head[9];
    int n = 0;
    head[n++] = (uint8_t)(type << 3 | 2); /* obu_has_size_field */
    size_t size = payload->size;
    do {
        head[n] = size & 0x7f;
        size >>= 7;
        if (size) head[n] |= 0x80;
        n++;
    } while (size);
    buf_add(out, head, n);
    buf_add(out, payload->data, payload->size);
    if (payload->failed) out->failed = 1;
}

/* Header pieces */

static int tile_log2(int block, int target) {
    int k = 0;
    while ((block << k) < target) k++;
    return k;
}

static int min(int a, int b) { return a < b ? a : b; }
static int max(int a, int b) { return a > b ? a : b; }

/* The level a stream of this size needs (seq_level_idx: 4.1, 5.1, 6.1). */
static int level_for(int width, int height) {
    long area = (long)width * height;
    if (area <= 2228224 && width <= 4096 && height <= 2304) return 9;
    if (area <= 8912896 && width <= 8192 && height <= 4352) return 13;
    return 17;
}

static int bits_for(int value) {
    int n = 1;
    while (n < 16 && (value >> n)) n++;
    return n;
}

static void sequence_header(Av1 *a, const VADecPictureParameterBufferAV1 *p, Buf *out) {
    Bits w = { 0 };
    int wb = bits_for(a->max_width - 1), hb = bits_for(a->max_height - 1);
    int level = level_for(a->max_width, a->max_height);
    int order_hint = p->seq_info_fields.fields.enable_order_hint;
    int mono = p->seq_info_fields.fields.mono_chrome;

    put(&w, 3, p->profile);
    put_bit(&w, p->seq_info_fields.fields.still_picture);
    put_bit(&w, 0);    /* reduced_still_picture_header */
    put_bit(&w, 0);    /* timing_info_present_flag */
    put_bit(&w, 0);    /* initial_display_delay_present_flag */
    put(&w, 5, 0);     /* operating_points_cnt_minus_1 */
    put(&w, 12, 0);    /* operating_point_idc[0] */
    put(&w, 5, level); /* seq_level_idx[0] */
    if (level > 7) put_bit(&w, 0); /* seq_tier[0] */
    put(&w, 4, wb - 1);
    put(&w, 4, hb - 1);
    put(&w, wb, a->max_width - 1);
    put(&w, hb, a->max_height - 1);
    put_bit(&w, 0); /* frame_id_numbers_present_flag */
    put_bit(&w, p->seq_info_fields.fields.use_128x128_superblock);
    put_bit(&w, p->seq_info_fields.fields.enable_filter_intra);
    put_bit(&w, p->seq_info_fields.fields.enable_intra_edge_filter);
    put_bit(&w, p->seq_info_fields.fields.enable_interintra_compound);
    put_bit(&w, p->seq_info_fields.fields.enable_masked_compound);
    put_bit(&w, 1); /* enable_warped_motion: allow_warped_motion decides */
    put_bit(&w, p->seq_info_fields.fields.enable_dual_filter);
    put_bit(&w, order_hint);
    if (order_hint) {
        put_bit(&w, p->seq_info_fields.fields.enable_jnt_comp);
        put_bit(&w, 1); /* enable_ref_frame_mvs: use_ref_frame_mvs decides */
    }
    put_bit(&w, 1); /* seq_choose_screen_content_tools */
    put_bit(&w, 1); /* seq_choose_integer_mv */
    if (order_hint) put(&w, 3, p->order_hint_bits_minus_1);
    put_bit(&w, 1); /* enable_superres: use_superres decides */
    put_bit(&w, p->seq_info_fields.fields.enable_cdef);
    put_bit(&w, 1); /* enable_restoration: lr_type decides */
    /* color_config, 8 or 10 bits 4:2:0 (profile 0) */
    put_bit(&w, p->bit_depth_idx == 1); /* high_bitdepth */
    put_bit(&w, mono);
    put_bit(&w, 0); /* color_description_present_flag */
    put_bit(&w, p->seq_info_fields.fields.color_range);
    if (!mono) {
        put(&w, 2, 0); /* chroma_sample_position: unknown, no matter for decoding */
        put_bit(&w, 1); /* separate_uv_delta_q */
    }
    put_bit(&w, p->seq_info_fields.fields.film_grain_params_present);
    trailing_bits(&w);
    add_obu(out, OBU_SEQUENCE_HEADER, &w.buf);
    free(w.buf.data);
}

static int relative_dist(const VADecPictureParameterBufferAV1 *p, int a, int b) {
    if (!p->seq_info_fields.fields.enable_order_hint) return 0;
    int bits = p->order_hint_bits_minus_1 + 1;
    int diff = a - b, m = 1 << (bits - 1);
    return (diff & (m - 1)) - (diff & m);
}

/* skip_mode_present is only coded when the references allow skip mode. */
static int skip_mode_allowed(const Av1 *a, const VADecPictureParameterBufferAV1 *p, const int ref_slot[REFS]) {
    int forward = -1, backward = -1, forward_hint = 0, backward_hint = 0;
    for (int i = 0; i < REFS; i++) {
        int hint = a->slots[ref_slot[i]].frame.order_hint;
        int dist = relative_dist(p, hint, p->order_hint);
        if (dist < 0) {
            if (forward < 0 || relative_dist(p, hint, forward_hint) > 0) {
                forward = i;
                forward_hint = hint;
            }
        } else if (dist > 0) {
            if (backward < 0 || relative_dist(p, hint, backward_hint) < 0) {
                backward = i;
                backward_hint = hint;
            }
        }
    }
    if (forward < 0) return 0;
    if (backward >= 0) return 1;
    for (int i = 0; i < REFS; i++) {
        int hint = a->slots[ref_slot[i]].frame.order_hint;
        if (relative_dist(p, hint, forward_hint) < 0) return 1;
    }
    return 0;
}

/* tile_info; returns -1 if the parameters describe no valid layout. */
static int tile_info(Bits *w, const VADecPictureParameterBufferAV1 *p, int frame_width, int frame_height,
                     int *tile_bits) {
    int sb128 = p->seq_info_fields.fields.use_128x128_superblock;
    int mi_cols = 2 * ((frame_width + 7) >> 3), mi_rows = 2 * ((frame_height + 7) >> 3);
    int sb_cols = sb128 ? (mi_cols + 31) >> 5 : (mi_cols + 15) >> 4;
    int sb_rows = sb128 ? (mi_rows + 31) >> 5 : (mi_rows + 15) >> 4;
    int sb_size = (sb128 ? 5 : 4) + 2;
    int max_tile_width_sb = 4096 >> sb_size;
    int max_tile_area_sb = (4096 * 2304) >> (2 * sb_size);
    int min_log2_tile_cols = tile_log2(max_tile_width_sb, sb_cols);
    int max_log2_tile_cols = tile_log2(1, min(sb_cols, MAX_TILE_COLS));
    int max_log2_tile_rows = tile_log2(1, min(sb_rows, MAX_TILE_ROWS));
    int min_log2_tiles = max(min_log2_tile_cols, tile_log2(max_tile_area_sb, sb_rows * sb_cols));
    int cols = p->tile_cols, rows = p->tile_rows;
    if (cols < 1 || cols > MAX_TILE_COLS || rows < 1 || rows > MAX_TILE_ROWS) return -1;
    int sum = 0;
    for (int i = 0; i < cols; i++) sum += p->width_in_sbs_minus_1[i] + 1;
    if (sum != sb_cols) return -1;
    sum = 0;
    for (int i = 0; i < rows; i++) sum += p->height_in_sbs_minus_1[i] + 1;
    if (sum != sb_rows) return -1;

    /* Uniform spacing when the layout is one, found by its log2 sizes. */
    int cols_log2 = -1, rows_log2 = -1;
    if (p->pic_info_fields.bits.uniform_tile_spacing_flag) {
        for (int l = min_log2_tile_cols; l <= max_log2_tile_cols && cols_log2 < 0; l++) {
            int width = (sb_cols + (1 << l) - 1) >> l;
            if ((sb_cols + width - 1) / width == cols && width == p->width_in_sbs_minus_1[0] + 1) cols_log2 = l;
        }
        if (cols_log2 >= 0) {
            for (int l = max(min_log2_tiles - cols_log2, 0); l <= max_log2_tile_rows && rows_log2 < 0; l++) {
                int height = (sb_rows + (1 << l) - 1) >> l;
                if ((sb_rows + height - 1) / height == rows && height == p->height_in_sbs_minus_1[0] + 1)
                    rows_log2 = l;
            }
        }
    }
    if (cols_log2 >= 0 && rows_log2 >= 0) {
        put_bit(w, 1); /* uniform_tile_spacing_flag */
        for (int l = min_log2_tile_cols; l < max_log2_tile_cols; l++) {
            put_bit(w, l < cols_log2); /* increment_tile_cols_log2 */
            if (l >= cols_log2) break;
        }
        for (int l = max(min_log2_tiles - cols_log2, 0); l < max_log2_tile_rows; l++) {
            put_bit(w, l < rows_log2); /* increment_tile_rows_log2 */
            if (l >= rows_log2) break;
        }
    } else {
        put_bit(w, 0);
        int widest = 0, start = 0;
        for (int i = 0; i < cols; i++) {
            int size = p->width_in_sbs_minus_1[i] + 1, limit = min(sb_cols - start, max_tile_width_sb);
            if (size > limit) return -1;
            put_ns(w, limit, size - 1);
            widest = max(widest, size);
            start += size;
        }
        cols_log2 = tile_log2(1, cols);
        int area = min_log2_tiles > 0 ? (sb_rows * sb_cols) >> (min_log2_tiles + 1) : sb_rows * sb_cols;
        int max_tile_height_sb = max(area / widest, 1);
        start = 0;
        for (int i = 0; i < rows; i++) {
            int size = p->height_in_sbs_minus_1[i] + 1, limit = min(sb_rows - start, max_tile_height_sb);
            if (size > limit) return -1;
            put_ns(w, limit, size - 1);
            start += size;
        }
        rows_log2 = tile_log2(1, rows);
    }
    *tile_bits = cols_log2 + rows_log2;
    if (*tile_bits > 0) {
        put(w, *tile_bits, p->context_update_tile_id);
        put(w, 2, TILE_SIZE_BYTES - 1); /* tile_size_bytes_minus_1 */
    }
    return 0;
}

static void delta_q(Bits *w, int value) {
    put_bit(w, value != 0);
    if (value) put_signed(w, 7, value);
}

static void default_gm(int32_t gm[REFS][6]) {
    for (int r = 0; r < REFS; r++)
        for (int i = 0; i < 6; i++) gm[r][i] = i % 3 == 2 ? 1 << WARPEDMODEL_PREC_BITS : 0;
}

static int recenter(int r, int v) {
    if (v > 2 * r) return v;
    if (v >= r) return (v - r) << 1;
    return ((r - v) << 1) - 1;
}

static void subexp(Bits *w, int num_syms, int value) {
    int i = 0, mk = 0, k = 3;
    for (;;) {
        int b2 = i ? k + i - 1 : k, a = 1 << b2;
        if (num_syms <= mk + 3 * a) {
            put_ns(w, num_syms - mk, value - mk);
            return;
        }
        if (value >= mk + a) {
            put_bit(w, 1);
            i++;
            mk += a;
        } else {
            put_bit(w, 0);
            put(w, b2, value - mk);
            return;
        }
    }
}

/* One global motion parameter, coded against the previous frame's. */
static void global_param(Bits *w, int type, int idx, int high_precision, int32_t value, int32_t prev) {
    int abs_bits = 12, prec_bits = 15; /* GM_ABS_ALPHA_BITS, GM_ALPHA_PREC_BITS */
    if (idx < 2) {
        if (type == TRANSLATION) {
            abs_bits = 9 - !high_precision;  /* GM_ABS_TRANS_ONLY_BITS */
            prec_bits = 3 - !high_precision; /* GM_TRANS_ONLY_PREC_BITS */
        } else {
            abs_bits = 12; /* GM_ABS_TRANS_BITS */
            prec_bits = 6; /* GM_TRANS_PREC_BITS */
        }
    }
    int prec_diff = WARPEDMODEL_PREC_BITS - prec_bits;
    int32_t round = idx % 3 == 2 ? 1 << WARPEDMODEL_PREC_BITS : 0;
    int32_t sub = idx % 3 == 2 ? 1 << prec_bits : 0;
    int mx = 1 << abs_bits, n = 2 * mx + 1;
    int r = ((prev >> prec_diff) - sub) + mx;
    int v = ((value - round) >> prec_diff) + mx;
    r = r < 0 ? 0 : r >= n ? n - 1 : r;
    v = v < 0 ? 0 : v >= n ? n - 1 : v;
    subexp(w, n, 2 * r <= n ? recenter(r, v) : recenter(n - 1 - r, n - 1 - v));
}

static void film_grain_params(Bits *w, const VADecPictureParameterBufferAV1 *p) {
    const VAFilmGrainStructAV1 *g = &p->film_grain_info;
    int mono = p->seq_info_fields.fields.mono_chrome;
    put_bit(w, g->film_grain_info_fields.bits.apply_grain);
    if (!g->film_grain_info_fields.bits.apply_grain) return;
    put(w, 16, g->grain_seed);
    if (p->pic_info_fields.bits.frame_type == INTER_FRAME) put_bit(w, 1); /* update_grain */
    put(w, 4, g->num_y_points);
    for (int i = 0; i < g->num_y_points; i++) {
        put(w, 8, g->point_y_value[i]);
        put(w, 8, g->point_y_scaling[i]);
    }
    int from_luma = !mono && g->film_grain_info_fields.bits.chroma_scaling_from_luma;
    if (!mono) put_bit(w, from_luma);
    int num_cb = 0, num_cr = 0;
    if (!mono && !from_luma &&
        !(p->seq_info_fields.fields.subsampling_x && p->seq_info_fields.fields.subsampling_y &&
          g->num_y_points == 0)) {
        num_cb = g->num_cb_points;
        num_cr = g->num_cr_points;
        put(w, 4, num_cb);
        for (int i = 0; i < num_cb; i++) {
            put(w, 8, g->point_cb_value[i]);
            put(w, 8, g->point_cb_scaling[i]);
        }
        put(w, 4, num_cr);
        for (int i = 0; i < num_cr; i++) {
            put(w, 8, g->point_cr_value[i]);
            put(w, 8, g->point_cr_scaling[i]);
        }
    }
    put(w, 2, g->film_grain_info_fields.bits.grain_scaling_minus_8);
    int lag = g->film_grain_info_fields.bits.ar_coeff_lag;
    put(w, 2, lag);
    int num_pos_luma = 2 * lag * (lag + 1), num_pos_chroma = num_pos_luma;
    if (g->num_y_points) {
        num_pos_chroma = num_pos_luma + 1;
        for (int i = 0; i < num_pos_luma; i++) put(w, 8, g->ar_coeffs_y[i] + 128);
    }
    if (from_luma || num_cb)
        for (int i = 0; i < num_pos_chroma; i++) put(w, 8, g->ar_coeffs_cb[i] + 128);
    if (from_luma || num_cr)
        for (int i = 0; i < num_pos_chroma; i++) put(w, 8, g->ar_coeffs_cr[i] + 128);
    put(w, 2, g->film_grain_info_fields.bits.ar_coeff_shift_minus_6);
    put(w, 2, g->film_grain_info_fields.bits.grain_scale_shift);
    if (num_cb) {
        put(w, 8, g->cb_mult);
        put(w, 8, g->cb_luma_mult);
        put(w, 9, g->cb_offset);
    }
    if (num_cr) {
        put(w, 8, g->cr_mult);
        put(w, 8, g->cr_luma_mult);
        put(w, 9, g->cr_offset);
    }
    put_bit(w, g->film_grain_info_fields.bits.overlap_flag);
    put_bit(w, g->film_grain_info_fields.bits.clip_to_restricted_range);
}

/* Slots */

static int in_map(const VASurfaceID map[SLOTS], VASurfaceID surface) {
    for (int i = 0; i < SLOTS; i++)
        if (map[i] == surface && surface != VA_INVALID_ID) return 1;
    return 0;
}

static int slot_of(const Av1 *a, VASurfaceID surface) {
    for (int i = 0; i < SLOTS; i++)
        if (a->slots[i].used && a->slots[i].frame.surface == surface) return i;
    return -1;
}

/* A slot a frame may go into: empty, or holding a frame the program no
 * longer has (live: the program's slots), or one another slot holds too. */
static int free_slot(const Av1 *a, const VASurfaceID live[SLOTS]) {
    for (int i = 0; i < SLOTS; i++)
        if (!a->slots[i].used) return i;
    for (int i = 0; i < SLOTS; i++)
        if (!in_map(live, a->slots[i].frame.surface)) return i;
    for (int i = 0; i < SLOTS; i++)
        for (int j = 0; j < SLOTS; j++)
            if (j != i && a->slots[j].frame.surface == a->slots[i].frame.surface) return i;
    return -1;
}

static void store(Av1 *a, int refresh, const VADecPictureParameterBufferAV1 *p, int unshown) {
    Frame f = { .surface = p->current_frame, .display = p->current_display_picture,
                .frame_type = p->pic_info_fields.bits.frame_type, .order_hint = p->order_hint,
                .unshown = unshown };
    if (f.display == VA_INVALID_ID) f.display = f.surface;
    int type = f.frame_type;
    default_gm(f.gm);
    if (type != KEY_FRAME && type != INTRA_ONLY_FRAME)
        for (int r = 0; r < REFS; r++) memcpy(f.gm[r], p->wm[r].wmmat, sizeof(f.gm[r]));
    /* The program decodes into a surface only once nothing refers to what
     * it held: a slot still naming that surface holds a frame now gone. It
     * stayed until now for frames on hold that were decoded before. */
    for (int i = 0; i < SLOTS; i++)
        if (a->slots[i].used && a->slots[i].frame.surface == f.surface) a->slots[i].used = 0;
    for (int i = 0; i < SLOTS; i++)
        if (refresh & (1 << i)) a->slots[i] = (Slot){ 1, f };
}

/* Frames */

/*
 * Writes a frame header and a tile group for frame p, shown or not, storing
 * it into the refresh slots. Returns 0, or -1 with error set.
 */
static int write_frame(Av1 *a, const VADecPictureParameterBufferAV1 *p, const Av1Tile *tiles, int count,
                       const uint8_t *data, int show_frame, int showable_frame, int refresh, Buf *out,
                       const char **error) {
    const int type = p->pic_info_fields.bits.frame_type;
    const int intra = type == KEY_FRAME || type == INTRA_ONLY_FRAME;
    const int all = type == SWITCH_FRAME || (type == KEY_FRAME && show_frame);
    const int er = all || p->pic_info_fields.bits.error_resilient_mode;
    const int primary = intra || er ? PRIMARY_REF_NONE : p->primary_ref_frame;
    const int order_hint_bits = p->seq_info_fields.fields.enable_order_hint ? p->order_hint_bits_minus_1 + 1 : 0;
    const int planes = p->seq_info_fields.fields.mono_chrome ? 1 : 3;
    const int sct = p->pic_info_fields.bits.allow_screen_content_tools;
    const int intrabc = intra && p->pic_info_fields.bits.allow_intrabc;
    const int wb = bits_for(a->max_width - 1), hb = bits_for(a->max_height - 1);
    const int upscaled_width = p->frame_width_minus1 + 1, frame_height = p->frame_height_minus1 + 1;
    const int superres = p->pic_info_fields.bits.use_superres;
    const int denom = superres ? p->superres_scale_denominator : 8;
    const int frame_width = (upscaled_width * 8 + denom / 2) / denom;
    int ref_slot[REFS] = { 0 };

    if (upscaled_width > a->max_width || frame_height > a->max_height) {
        *error = "frame larger than the video";
        return -1;
    }
    if (superres && (denom < 9 || denom > 16)) {
        *error = "bad superres denominator";
        return -1;
    }
    if (!intra) {
        for (int i = 0; i < REFS; i++) {
            if (p->ref_frame_idx[i] >= SLOTS ||
                (ref_slot[i] = slot_of(a, p->ref_frame_map[p->ref_frame_idx[i]])) < 0) {
                *error = "missing reference frame";
                return -1;
            }
        }
    }

    Bits w = { 0 };
    put_bit(&w, 0); /* show_existing_frame */
    put(&w, 2, type);
    put_bit(&w, show_frame);
    if (!show_frame) put_bit(&w, showable_frame);
    if (!all) put_bit(&w, er);
    put_bit(&w, p->pic_info_fields.bits.disable_cdf_update);
    put_bit(&w, sct);
    if (sct) put_bit(&w, p->pic_info_fields.bits.force_integer_mv);
    /* For intra frames force_integer_mv counts as 1 whatever is coded. */
    const int integer_mv = intra || (sct && p->pic_info_fields.bits.force_integer_mv);
    if (type != SWITCH_FRAME) put_bit(&w, 1); /* frame_size_override_flag */
    put(&w, order_hint_bits, p->order_hint);
    if (!(intra || er)) put(&w, 3, primary);
    if (!all) put(&w, 8, refresh);
    if ((!intra || refresh != ALL_SLOTS) && er && order_hint_bits)
        for (int i = 0; i < SLOTS; i++)
            put(&w, order_hint_bits, a->slots[i].used ? a->slots[i].frame.order_hint : 0);

    /* frame_size, superres_params, render_size */
#define FRAME_SIZE()                                                                                   \
    do {                                                                                               \
        put(&w, wb, upscaled_width - 1);                                                               \
        put(&w, hb, frame_height - 1);                                                                 \
        put_bit(&w, superres);                                                                         \
        if (superres) put(&w, 3, denom - 9);                                                           \
        put_bit(&w, 0); /* render_and_frame_size_different */                                         \
    } while (0)

    if (intra) {
        FRAME_SIZE();
        if (sct && upscaled_width == frame_width) put_bit(&w, intrabc);
    } else {
        if (order_hint_bits) put_bit(&w, 0); /* frame_refs_short_signaling */
        for (int i = 0; i < REFS; i++) put(&w, 3, ref_slot[i]);
        if (!er)
            for (int i = 0; i < REFS; i++) put_bit(&w, 0); /* found_ref */
        FRAME_SIZE();
        if (!integer_mv) put_bit(&w, p->pic_info_fields.bits.allow_high_precision_mv);
        put_bit(&w, p->interp_filter == 4); /* is_filter_switchable */
        if (p->interp_filter != 4) put(&w, 2, p->interp_filter);
        put_bit(&w, p->pic_info_fields.bits.is_motion_mode_switchable);
        /* enable_ref_frame_mvs is on wherever order hints are. */
        if (!er && order_hint_bits) put_bit(&w, p->pic_info_fields.bits.use_ref_frame_mvs);
    }
#undef FRAME_SIZE
    if (!p->pic_info_fields.bits.disable_cdf_update)
        put_bit(&w, p->pic_info_fields.bits.disable_frame_end_update_cdf);

    int tile_bits = 0;
    if (tile_info(&w, p, frame_width, frame_height, &tile_bits) != 0) {
        free(w.buf.data);
        *error = "bad tile layout";
        return -1;
    }

    /* quantization_params */
    put(&w, 8, p->base_qindex);
    delta_q(&w, p->y_dc_delta_q);
    if (planes > 1) {
        int diff_uv = p->u_dc_delta_q != p->v_dc_delta_q || p->u_ac_delta_q != p->v_ac_delta_q;
        put_bit(&w, diff_uv);
        delta_q(&w, p->u_dc_delta_q);
        delta_q(&w, p->u_ac_delta_q);
        if (diff_uv) {
            delta_q(&w, p->v_dc_delta_q);
            delta_q(&w, p->v_ac_delta_q);
        }
    }
    put_bit(&w, p->qmatrix_fields.bits.using_qmatrix);
    if (p->qmatrix_fields.bits.using_qmatrix) {
        put(&w, 4, p->qmatrix_fields.bits.qm_y);
        put(&w, 4, p->qmatrix_fields.bits.qm_u);
        if (planes > 1) put(&w, 4, p->qmatrix_fields.bits.qm_v);
    }

    /* segmentation_params: the values given are the ones in effect, so
     * they are always coded (segmentation_update_data). */
    static const int seg_bits[8] = { 8, 6, 6, 6, 6, 3, 0, 0 };
    static const int seg_signed[8] = { 1, 1, 1, 1, 1, 0, 0, 0 };
    const VASegmentationStructAV1 *seg = &p->seg_info;
    int segmentation = seg->segment_info_fields.bits.enabled;
    put_bit(&w, segmentation);
    if (segmentation) {
        if (primary != PRIMARY_REF_NONE) {
            put_bit(&w, seg->segment_info_fields.bits.update_map);
            if (seg->segment_info_fields.bits.update_map)
                put_bit(&w, seg->segment_info_fields.bits.temporal_update);
            put_bit(&w, 1); /* segmentation_update_data */
        }
        for (int i = 0; i < 8; i++) {
            for (int j = 0; j < 8; j++) {
                int on = (seg->feature_mask[i] >> j) & 1;
                put_bit(&w, on);
                if (!on || !seg_bits[j]) continue;
                if (seg_signed[j]) put_signed(&w, 1 + seg_bits[j], seg->feature_data[i][j]);
                else put(&w, seg_bits[j], seg->feature_data[i][j]);
            }
        }
    }

    /* delta_q_params, delta_lf_params */
    int delta_q_present = p->base_qindex > 0 && p->mode_control_fields.bits.delta_q_present_flag;
    if (p->base_qindex > 0) put_bit(&w, delta_q_present);
    if (delta_q_present) {
        put(&w, 2, p->mode_control_fields.bits.log2_delta_q_res);
        int delta_lf = !intrabc && p->mode_control_fields.bits.delta_lf_present_flag;
        if (!intrabc) put_bit(&w, delta_lf);
        if (delta_lf) {
            put(&w, 2, p->mode_control_fields.bits.log2_delta_lf_res);
            put_bit(&w, p->mode_control_fields.bits.delta_lf_multi);
        }
    }

    int coded_lossless = 1;
    for (int i = 0; i < 8; i++) {
        int q = p->base_qindex;
        if (segmentation && (seg->feature_mask[i] & 1)) q += seg->feature_data[i][0];
        if (q < 0) q = 0;
        if (q > 255) q = 255;
        if (q || p->y_dc_delta_q || p->u_dc_delta_q || p->u_ac_delta_q || p->v_dc_delta_q || p->v_ac_delta_q)
            coded_lossless = 0;
    }
    int all_lossless = coded_lossless && frame_width == upscaled_width;

    /* loop_filter_params: deltas coded in full where they apply */
    if (!coded_lossless && !intrabc) {
        put(&w, 6, p->filter_level[0]);
        put(&w, 6, p->filter_level[1]);
        if (planes > 1 && (p->filter_level[0] || p->filter_level[1])) {
            put(&w, 6, p->filter_level_u);
            put(&w, 6, p->filter_level_v);
        }
        put(&w, 3, p->loop_filter_info_fields.bits.sharpness_level);
        put_bit(&w, p->loop_filter_info_fields.bits.mode_ref_delta_enabled);
        if (p->loop_filter_info_fields.bits.mode_ref_delta_enabled) {
            put_bit(&w, 1); /* loop_filter_delta_update */
            for (int i = 0; i < 8; i++) {
                put_bit(&w, 1);
                put_signed(&w, 7, p->ref_deltas[i]);
            }
            for (int i = 0; i < 2; i++) {
                put_bit(&w, 1);
                put_signed(&w, 7, p->mode_deltas[i]);
            }
        }
    }

    /* cdef_params */
    if (!coded_lossless && !intrabc && p->seq_info_fields.fields.enable_cdef) {
        put(&w, 2, p->cdef_damping_minus_3);
        put(&w, 2, p->cdef_bits);
        for (int i = 0; i < (1 << p->cdef_bits); i++) {
            put(&w, 4, p->cdef_y_strengths[i] >> 2);
            put(&w, 2, p->cdef_y_strengths[i] & 3);
            if (planes > 1) {
                put(&w, 4, p->cdef_uv_strengths[i] >> 2);
                put(&w, 2, p->cdef_uv_strengths[i] & 3);
            }
        }
    }

    /* lr_params: VA-API gives FrameRestorationType, coded as lr_type */
    if (!all_lossless && !intrabc) {
        static const int lr_code[4] = { 0, 2, 3, 1 };
        int types[3] = { p->loop_restoration_fields.bits.yframe_restoration_type,
                         p->loop_restoration_fields.bits.cbframe_restoration_type,
                         p->loop_restoration_fields.bits.crframe_restoration_type };
        int uses_lr = 0, uses_chroma_lr = 0;
        for (int i = 0; i < planes; i++) {
            put(&w, 2, lr_code[types[i]]);
            if (types[i]) {
                uses_lr = 1;
                if (i) uses_chroma_lr = 1;
            }
        }
        if (uses_lr) {
            int shift = p->loop_restoration_fields.bits.lr_unit_shift;
            if (p->seq_info_fields.fields.use_128x128_superblock) {
                put_bit(&w, shift >= 2);
            } else {
                put_bit(&w, shift >= 1);
                if (shift >= 1) put_bit(&w, shift >= 2);
            }
            if (p->seq_info_fields.fields.subsampling_x && p->seq_info_fields.fields.subsampling_y && uses_chroma_lr)
                put_bit(&w, p->loop_restoration_fields.bits.lr_uv_shift);
        }
    }

    if (!coded_lossless) put_bit(&w, p->mode_control_fields.bits.tx_mode == 2); /* tx_mode_select */
    int reference_select = !intra && p->mode_control_fields.bits.reference_select;
    if (!intra) put_bit(&w, reference_select);
    if (reference_select && order_hint_bits && skip_mode_allowed(a, p, ref_slot))
        put_bit(&w, p->mode_control_fields.bits.skip_mode_present);
    if (!intra && !er) put_bit(&w, p->pic_info_fields.bits.allow_warped_motion);
    put_bit(&w, p->mode_control_fields.bits.reduced_tx_set_used);

    /* global_motion_params, against the primary reference frame's */
    if (!intra) {
        int32_t defaults[REFS][6];
        default_gm(defaults);
        const int32_t(*prev)[6] = primary == PRIMARY_REF_NONE ? (const int32_t(*)[6])defaults
                                                              : (const int32_t(*)[6])a->slots[ref_slot[primary]].frame.gm;
        int hp = !integer_mv && p->pic_info_fields.bits.allow_high_precision_mv;
        for (int r = 0; r < REFS; r++) {
            int t = p->wm[r].wmtype;
            put_bit(&w, t != IDENTITY);
            if (t != IDENTITY) {
                put_bit(&w, t == ROTZOOM);
                if (t != ROTZOOM) put_bit(&w, t == TRANSLATION);
            }
            if (t >= ROTZOOM) {
                global_param(&w, t, 2, hp, p->wm[r].wmmat[2], prev[r][2]);
                global_param(&w, t, 3, hp, p->wm[r].wmmat[3], prev[r][3]);
                if (t == AFFINE) {
                    global_param(&w, t, 4, hp, p->wm[r].wmmat[4], prev[r][4]);
                    global_param(&w, t, 5, hp, p->wm[r].wmmat[5], prev[r][5]);
                }
            }
            if (t >= TRANSLATION) {
                global_param(&w, t, 0, hp, p->wm[r].wmmat[0], prev[r][0]);
                global_param(&w, t, 1, hp, p->wm[r].wmmat[1], prev[r][1]);
            }
        }
    }

    if (p->seq_info_fields.fields.film_grain_params_present && (show_frame || showable_frame))
        film_grain_params(&w, p);
    trailing_bits(&w);
    add_obu(out, OBU_FRAME_HEADER, &w.buf);
    free(w.buf.data);

    /* One tile group with all tiles, in raster order. */
    int tiles_total = p->tile_cols * p->tile_rows;
    const Av1Tile **order = calloc(tiles_total, sizeof(*order));
    if (!order) {
        *error = "out of memory";
        return -1;
    }
    for (int i = 0; i < count; i++)
        if (tiles[i].index < (uint32_t)tiles_total && tiles[i].size > 0) order[tiles[i].index] = &tiles[i];
    Bits g = { 0 };
    if (tiles_total > 1) put_bit(&g, 0); /* tile_start_and_end_present_flag */
    byte_alignment(&g);
    for (int i = 0; i < tiles_total; i++) {
        if (!order[i]) {
            free(order);
            free(g.buf.data);
            *error = "missing tile";
            return -1;
        }
        if (i < tiles_total - 1) {
            uint32_t size = order[i]->size - 1;
            uint8_t le[TILE_SIZE_BYTES] = { size, size >> 8, size >> 16, size >> 24 };
            buf_add(&g.buf, le, sizeof(le));
        }
        buf_add(&g.buf, data + order[i]->offset, order[i]->size);
    }
    free(order);
    add_obu(out, OBU_TILE_GROUP, &g.buf);
    free(g.buf.data);
    (void)tile_bits;

    if (out->failed) {
        *error = "out of memory";
        return -1;
    }
    store(a, all ? ALL_SLOTS : refresh, p, !show_frame && showable_frame);
    return 0;
}

static void drop_pending(Av1 *a, int count) {
    for (int i = 0; i < count; i++) {
        free(a->pending[i].tiles);
        free(a->pending[i].data);
    }
    memmove(a->pending, a->pending + count, (a->pending_count - count) * sizeof(a->pending[0]));
    a->pending_count -= count;
}

static int hold(Av1 *a, const VADecPictureParameterBufferAV1 *p, const Av1Tile *tiles, int count,
                const uint8_t *data, int decoded) {
    if (a->pending_count == MAX_PENDING) return -1;
    size_t size = 0;
    for (int i = 0; i < count; i++)
        if (tiles[i].offset + tiles[i].size > size) size = tiles[i].offset + tiles[i].size;
    Pending *x = &a->pending[a->pending_count];
    *x = (Pending){ .p = *p, .count = count, .decoded = decoded };
    x->tiles = malloc(count * sizeof(*tiles) + 1);
    x->data = malloc(size + 1);
    if (!x->tiles || !x->data) {
        free(x->tiles);
        free(x->data);
        return -1;
    }
    memcpy(x->tiles, tiles, count * sizeof(*tiles));
    memcpy(x->data, data, size);
    a->pending_count++;
    return 0;
}

static void show_existing(Av1 *a, int slot) {
    Bits w = { 0 };
    put_bit(&w, 1);   /* show_existing_frame */
    put(&w, 3, slot); /* frame_to_show_map_idx */
    trailing_bits(&w);
    add_obu(&a->unit, OBU_FRAME_HEADER, &w.buf);
    free(w.buf.data);
}

/* Hands the unit put together so far to the caller; it gives picture. */
static int emit(Av1 *a, VASurfaceID picture, const char **error) {
    if (a->unit.failed) {
        *error = "out of memory";
        return -1;
    }
    Av1Unit unit = { a->unit.data, a->unit.size, picture };
    a->unit.size = 0;
    if (a->send(a->opaque, &unit) != 0) {
        *error = "cannot send";
        return -1;
    }
    return 0;
}

static VASurfaceID display_of(const VADecPictureParameterBufferAV1 *p) {
    return p->current_display_picture != VA_INVALID_ID ? p->current_display_picture : p->current_frame;
}

/*
 * Sends the first n frames on hold, not shown, each stored where a slot is
 * free once the frame after it is known; next is the program's slots
 * before the frame that follows them, or NULL if that is not known yet.
 *
 * A frame the program may show later is shown right away (with
 * show_existing_frame, which changes nothing in the decoder unless it is a
 * key frame): programs show frames while they decode the next ones, and by
 * the time they get to it, its slot may hold another frame.
 */
static int flush(Av1 *a, int n, const VASurfaceID *next, const char **error) {
    for (int k = 0; k < n; k++) {
        Pending *x = &a->pending[k];
        const VASurfaceID *after = k + 1 < a->pending_count ? a->pending[k + 1].p.ref_frame_map : next;
        /* Not kept: nothing refers to it, and it is never shown. */
        if (after && !in_map(after, x->p.current_frame)) continue;
        int slot = free_slot(a, after ? after : x->p.ref_frame_map);
        if (slot < 0) continue; /* lost; only when what comes next is not known */
        int showable = !x->decoded && x->p.pic_info_fields.bits.showable_frame;
        if (write_frame(a, &x->p, x->tiles, x->count, x->data, 0, showable, 1 << slot, &a->unit, error) != 0)
            goto fail;
        a->decoded++;
        if (x->decoded) a->decoded_twice++;
        if (showable && x->p.pic_info_fields.bits.frame_type != KEY_FRAME) {
            show_existing(a, slot);
            for (int i = 0; i < SLOTS; i++)
                if (a->slots[i].used && a->slots[i].frame.surface == x->p.current_frame) a->slots[i].frame.unshown = 0;
            if (emit(a, display_of(&x->p), error) != 0) goto fail;
        }
    }
    drop_pending(a, n);
    return 0;
fail:
    drop_pending(a, n);
    return -1;
}

static void reset(Av1 *a) {
    drop_pending(a, a->pending_count);
    memset(a->slots, 0, sizeof(a->slots));
}

Av1 *av1_new(int width, int height) {
    Av1 *a = calloc(1, sizeof(*a));
    if (!a) return NULL;
    a->max_width = width;
    a->max_height = height;
    return a;
}

void av1_counts(const Av1 *a, unsigned int *decoded, unsigned int *twice) {
    *decoded = a->decoded;
    *twice = a->decoded_twice;
}

void av1_free(Av1 *a) {
    if (!a) return;
    reset(a);
    free(a->unit.data);
    free(a);
}

static void begin(Av1 *a, Av1Send send, void *opaque) {
    a->unit.size = 0;
    a->unit.failed = 0;
    a->send = send;
    a->opaque = opaque;
}

int av1_frame(Av1 *a, const VADecPictureParameterBufferAV1 *p, const Av1Tile *tiles, int count,
              const uint8_t *data, Av1Send send, void *opaque, const char **error) {
    begin(a, send, opaque);
    *error = NULL;
    if (p->profile != 0 || p->bit_depth_idx > 1) {
        *error = "only 8-bit and 10-bit 4:2:0 video (profile 0)";
        return -1;
    }
    if (p->pic_info_fields.bits.large_scale_tile) {
        *error = "large scale tiles";
        return -1;
    }
    const int type = p->pic_info_fields.bits.frame_type;
    const int show = p->pic_info_fields.bits.show_frame;

    if (!show) {
        if (hold(a, p, tiles, count, data, 0) == 0) return 0;
        reset(a);
        *error = "too many frames not shown";
        return -1;
    }
    int key = type == KEY_FRAME;
    if (key) {
        /* A shown key frame starts over: nothing before it is needed, and
         * the new sequence header may allow larger frames. */
        reset(a);
        a->max_width = max(a->max_width, p->frame_width_minus1 + 1);
        a->max_height = max(a->max_height, p->frame_height_minus1 + 1);
    }
    if (key || !a->sent_sequence) {
        sequence_header(a, p, &a->unit);
        a->sent_sequence = 1;
    }
    if (flush(a, a->pending_count, p->ref_frame_map, error) != 0) goto fail;
    int all = key || type == SWITCH_FRAME;
    int slot = all ? -1 : free_slot(a, p->ref_frame_map);
    int refresh = all ? ALL_SLOTS : slot >= 0 ? 1 << slot : 0;
    if (write_frame(a, p, tiles, count, data, 1, type != KEY_FRAME, refresh, &a->unit, error) != 0) goto fail;
    a->decoded++;
    /* Every slot holds a frame the program has: decoded once more to store
     * it, once the next frame tells whether it is kept. */
    if (!refresh && hold(a, p, tiles, count, data, 1) != 0) {
        *error = "out of memory";
        goto fail;
    }
    if (emit(a, display_of(p), error) != 0) goto fail;
    return 0;
fail:
    reset(a);
    return -1;
}

int av1_show(Av1 *a, VASurfaceID surface, Av1Send send, void *opaque) {
    const char *error = NULL;
    begin(a, send, opaque);

    /* A frame on hold: decode it now, shown. */
    for (int k = 0; k < a->pending_count; k++) {
        Pending *x = &a->pending[k];
        if (x->decoded || display_of(&x->p) != surface || !x->p.pic_info_fields.bits.showable_frame) continue;
        if (x->p.pic_info_fields.bits.frame_type == KEY_FRAME) {
            /* Shown, it would refresh every slot: store it, then show it. */
            if (flush(a, k + 1, NULL, &error) != 0) return 0;
            break;
        }
        if (flush(a, k, x->p.ref_frame_map, &error) != 0) return 0;
        x = &a->pending[0];
        const VASurfaceID *after = a->pending_count > 1 ? a->pending[1].p.ref_frame_map : NULL;
        int slot = -1;
        if (!after || in_map(after, x->p.current_frame)) slot = free_slot(a, after ? after : x->p.ref_frame_map);
        if (write_frame(a, &x->p, x->tiles, x->count, x->data, 1, 1, slot >= 0 ? 1 << slot : 0, &a->unit,
                        &error) != 0)
            return 0;
        a->decoded++;
        if (slot < 0 && !after) {
            x->decoded = 1; /* stored with the next frame */
        } else {
            drop_pending(a, 1);
        }
        return emit(a, surface, &error) == 0;
    }

    /* A frame in a slot not shown yet (a key frame): show_existing_frame. */
    for (int i = 0; i < SLOTS; i++) {
        Frame f = a->slots[i].frame;
        if (!a->slots[i].used || f.display != surface || !f.unshown) continue;
        if (f.frame_type == KEY_FRAME && a->pending_count) {
            /* Shown, a key frame refreshes every slot: send what came before. */
            if (flush(a, a->pending_count, NULL, &error) != 0) return 0;
            if ((i = slot_of(a, f.surface)) < 0) return 0;
        }
        show_existing(a, i);
        f.unshown = 0;
        for (int j = 0; j < SLOTS; j++) {
            if (f.frame_type == KEY_FRAME) a->slots[j] = (Slot){ 1, f };
            else if (a->slots[j].used && a->slots[j].frame.surface == f.surface) a->slots[j].frame.unshown = 0;
        }
        return emit(a, surface, &error) == 0;
    }
    return 0;
}
