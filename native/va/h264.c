/*
 * H.264 for MediaCodec.
 *
 * VA-API hands a driver the slices of each picture as they are in the
 * stream, NAL units whole, but the parameter sets (SPS, PPS) only parsed,
 * in the picture parameters. This writes parameter sets from those and
 * puts the slices behind them, with start codes. The slice headers then
 * do the rest, reference marking included, just as in the stream.
 *
 * What VA-API does not say, and how this gets by:
 * - Profile, level and the parameter set numbers: the sequence is written
 *   as High profile at the lowest level that fits it, and every PPS a
 *   slice names gets written under its number.
 * - The PPS's default number of reference indices: a slice that does not
 *   override it uses it, so it is taken from such a slice's parameters.
 * - pic_order_cnt_type 1's offsets: such streams are refused.
 * - The scaling lists come as they apply (with fallbacks filled in), so
 *   they are written into the PPS, all of them.
 * The SPS says no frame needs reordering, so that the decoder hands out
 * every picture as soon as it is decoded: programs wait for each one.
 *
 * Syntax and names follow the H.264 specification, section 7.3.
 */
#include "h264.h"

#include <stdlib.h>
#include <string.h>

enum { SLICE_P, SLICE_B, SLICE_I, SLICE_SP, SLICE_SI };
enum { NAL_SLICE = 1, NAL_IDR = 5, NAL_SPS = 7, NAL_PPS = 8 };
#define PPS_COUNT 256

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

typedef struct {
    /* The defaults slices showed, once one has. */
    int l0, l1;
    /* The PPS last sent under this number, to send it again only if it changes. */
    Buf sent;
} Pps;

struct H264 {
    Buf sps_sent;
    Pps pps[PPS_COUNT];
    /* The access unit being put together; first field: the frame's. */
    Buf unit;
    int first_field;
    VASurfaceID field_surface;
    unsigned int field_parity;
};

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

static void put(Bits *w, int n, uint32_t value) {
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

static void put_bit(Bits *w, int bit) { put(w, 1, bit != 0); }

static void put_ue(Bits *w, uint32_t value) {
    uint64_t v = (uint64_t)value + 1;
    int n = 0;
    while (v >> (n + 1)) n++;
    put(w, n, 0);
    put(w, n + 1, (uint32_t)v);
}

static void put_se(Bits *w, int32_t value) { put_ue(w, value > 0 ? 2 * (uint32_t)value - 1 : -2 * (int64_t)value); }

static void trailing_bits(Bits *w) {
    put_bit(w, 1);
    while (w->bits) put_bit(w, 0);
}

/* A NAL unit with a start code, emulation prevention bytes put in. */
static void add_nal(Buf *out, int type, const Buf *rbsp) {
    static const uint8_t start[4] = { 0, 0, 0, 1 };
    buf_add(out, start, 4);
    uint8_t header = 0x60 | type; /* nal_ref_idc 3 */
    buf_add(out, &header, 1);
    int zeros = 0;
    for (size_t i = 0; i < rbsp->size; i++) {
        if (zeros >= 2 && rbsp->data[i] <= 3) {
            static const uint8_t three = 3;
            buf_add(out, &three, 1);
            zeros = 0;
        }
        buf_add(out, &rbsp->data[i], 1);
        zeros = rbsp->data[i] ? 0 : zeros + 1;
    }
    if (rbsp->failed) out->failed = 1;
}

/* Reading a slice header: Exp-Golomb codes over the NAL unit without its
 * emulation prevention bytes. */
typedef struct {
    const uint8_t *data;
    size_t size, bit;
    int zeros;
    uint8_t current;
    int failed;
} Reader;

static int get_bit(Reader *r) {
    if ((r->bit & 7) == 0) {
        size_t byte = r->bit >> 3;
        if (byte >= r->size) {
            r->failed = 1;
            return 0;
        }
        uint8_t c = r->data[byte];
        if (r->zeros >= 2 && c == 3) { /* emulation prevention */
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

static uint32_t get(Reader *r, int n) {
    uint32_t v = 0;
    while (n--) v = (v << 1) | get_bit(r);
    return v;
}

static uint32_t get_ue(Reader *r) {
    int n = 0;
    while (!get_bit(r) && !r->failed && n < 32) n++;
    return n >= 32 ? (r->failed = 1, 0) : (1u << n) - 1 + get(r, n);
}

/* What the slice header tells about the PPS: its number, and whether the
 * slice uses its default numbers of reference indices. */
typedef struct {
    int nal_type, slice_type, pps, uses_defaults;
} Header;

static int parse_header(const VAPictureParameterBufferH264 *p, const uint8_t *nal, size_t size, Header *h) {
    if (size < 2) return -1;
    h->nal_type = nal[0] & 0x1f;
    Reader r = { nal + 1, size - 1, 0, 0, 0, 0 };
    get_ue(&r); /* first_mb_in_slice */
    h->slice_type = get_ue(&r) % 5;
    h->pps = get_ue(&r);
    h->uses_defaults = 0;
    if (h->slice_type == SLICE_P || h->slice_type == SLICE_SP || h->slice_type == SLICE_B) {
        const int poc_type = p->seq_fields.bits.pic_order_cnt_type;
        get(&r, p->seq_fields.bits.log2_max_frame_num_minus4 + 4); /* frame_num */
        int field = 0;
        if (!p->seq_fields.bits.frame_mbs_only_flag && (field = get_bit(&r))) get_bit(&r);
        if (h->nal_type == NAL_IDR) get_ue(&r); /* idr_pic_id */
        if (poc_type == 0) {
            get(&r, p->seq_fields.bits.log2_max_pic_order_cnt_lsb_minus4 + 4);
            if (p->pic_fields.bits.pic_order_present_flag && !field) get_ue(&r); /* se: same length */
        }
        if (p->pic_fields.bits.redundant_pic_cnt_present_flag) get_ue(&r);
        if (h->slice_type == SLICE_B) get_bit(&r); /* direct_spatial_mv_pred_flag */
        h->uses_defaults = !get_bit(&r);              /* num_ref_idx_active_override_flag */
    }
    return r.failed || h->pps >= PPS_COUNT ? -1 : 0;
}

/* Table A-1: the lowest level whose frame size and DPB hold the stream. */
static int level_for(int frame_mbs, int dpb_frames) {
    static const struct { int level, max_fs, max_dpb_mbs; } levels[] = {
        { 30, 1620, 8100 },     { 31, 3600, 18000 },    { 32, 5120, 20480 },
        { 40, 8192, 32768 },    { 42, 8704, 34816 },    { 50, 22080, 110400 },
        { 51, 36864, 184320 },  { 60, 139264, 696320 },
    };
    for (size_t i = 0; i < sizeof(levels) / sizeof(levels[0]); i++)
        if (frame_mbs <= levels[i].max_fs && frame_mbs * dpb_frames <= levels[i].max_dpb_mbs) return levels[i].level;
    return 62;
}

static void sequence_parameter_set(const VAPictureParameterBufferH264 *p, Buf *rbsp) {
    Bits w = { 0 };
    const int frame_mbs_only = p->seq_fields.bits.frame_mbs_only_flag;
    const int width = p->picture_width_in_mbs_minus1 + 1;
    const int height = p->picture_height_in_mbs_minus1 + 1; /* frame macroblocks */
    const int refs = p->num_ref_frames ? p->num_ref_frames : 1;
    put(&w, 8, 100); /* profile_idc: High */
    put(&w, 8, 0);   /* constraint flags */
    put(&w, 8, level_for(width * height, refs));
    put_ue(&w, 0); /* seq_parameter_set_id */
    put_ue(&w, p->seq_fields.bits.chroma_format_idc);
    put_ue(&w, p->bit_depth_luma_minus8);
    put_ue(&w, p->bit_depth_chroma_minus8);
    put_bit(&w, 0); /* qpprime_y_zero_transform_bypass_flag */
    put_bit(&w, 0); /* seq_scaling_matrix_present_flag: lists go in the PPS */
    put_ue(&w, p->seq_fields.bits.log2_max_frame_num_minus4);
    put_ue(&w, p->seq_fields.bits.pic_order_cnt_type);
    if (p->seq_fields.bits.pic_order_cnt_type == 0) put_ue(&w, p->seq_fields.bits.log2_max_pic_order_cnt_lsb_minus4);
    put_ue(&w, p->num_ref_frames);
    put_bit(&w, p->seq_fields.bits.gaps_in_frame_num_value_allowed_flag);
    put_ue(&w, width - 1);
    put_ue(&w, height / (2 - frame_mbs_only) - 1); /* pic_height_in_map_units_minus1 */
    put_bit(&w, frame_mbs_only);
    if (!frame_mbs_only) put_bit(&w, p->seq_fields.bits.mb_adaptive_frame_field_flag);
    put_bit(&w, p->seq_fields.bits.direct_8x8_inference_flag);
    put_bit(&w, 0); /* frame_cropping_flag */
    put_bit(&w, 1); /* vui_parameters_present_flag */
    put_bit(&w, 0); /* aspect_ratio_info_present_flag */
    put_bit(&w, 0); /* overscan_info_present_flag */
    put_bit(&w, 0); /* video_signal_type_present_flag */
    put_bit(&w, 0); /* chroma_loc_info_present_flag */
    put_bit(&w, 0); /* timing_info_present_flag */
    put_bit(&w, 0); /* nal_hrd_parameters_present_flag */
    put_bit(&w, 0); /* vcl_hrd_parameters_present_flag */
    put_bit(&w, 0); /* pic_struct_present_flag */
    put_bit(&w, 1); /* bitstream_restriction_flag */
    put_bit(&w, 1); /* motion_vectors_over_pic_boundaries_flag */
    put_ue(&w, 0);  /* max_bytes_per_pic_denom */
    put_ue(&w, 0);  /* max_bits_per_mb_denom */
    put_ue(&w, 16); /* log2_max_mv_length_horizontal */
    put_ue(&w, 16); /* log2_max_mv_length_vertical */
    put_ue(&w, 0);  /* max_num_reorder_frames: every picture out at once */
    put_ue(&w, refs); /* max_dec_frame_buffering */
    trailing_bits(&w);
    *rbsp = w.buf;
}

static void scaling_list(Bits *w, const uint8_t *list, const uint8_t *scan, int size) {
    put_bit(w, 1); /* present */
    int last = 8;
    for (int i = 0; i < size; i++) {
        int delta = list[scan[i]] - last;
        if (delta > 127) delta -= 256;
        if (delta < -128) delta += 256;
        put_se(w, delta);
        last = list[scan[i]];
    }
}

static int flat(const VAIQMatrixBufferH264 *iq, int lists8) {
    if (!iq) return 1;
    for (int i = 0; i < 6; i++)
        for (int j = 0; j < 16; j++)
            if (iq->ScalingList4x4[i][j] != 16) return 0;
    for (int i = 0; i < lists8; i++)
        for (int j = 0; j < 64; j++)
            if (iq->ScalingList8x8[i][j] != 16) return 0;
    return 1;
}

static void picture_parameter_set(const VAPictureParameterBufferH264 *p, const VAIQMatrixBufferH264 *iq, int id,
                                  const Pps *pps, Buf *rbsp) {
    /* FFmpeg's lists are in raster order; the PPS has them in zigzag order. */
    static const uint8_t zigzag4[16] = { 0, 1, 4, 8, 5, 2, 3, 6, 9, 12, 13, 10, 7, 11, 14, 15 };
    static const uint8_t zigzag8[64] = {
        0,  1,  8,  16, 9,  2,  3,  10, 17, 24, 32, 25, 18, 11, 4,  5,  12, 19, 26, 33, 40, 48,
        41, 34, 27, 20, 13, 6,  7,  14, 21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23,
        30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53, 60, 61, 54, 47, 55, 62, 63,
    };
    Bits w = { 0 };
    put_ue(&w, id);
    put_ue(&w, 0); /* seq_parameter_set_id */
    put_bit(&w, p->pic_fields.bits.entropy_coding_mode_flag);
    put_bit(&w, p->pic_fields.bits.pic_order_present_flag);
    put_ue(&w, 0); /* num_slice_groups_minus1 */
    put_ue(&w, pps->l0);
    put_ue(&w, pps->l1);
    put_bit(&w, p->pic_fields.bits.weighted_pred_flag);
    put(&w, 2, p->pic_fields.bits.weighted_bipred_idc);
    put_se(&w, p->pic_init_qp_minus26);
    put_se(&w, p->pic_init_qs_minus26);
    put_se(&w, p->chroma_qp_index_offset);
    put_bit(&w, p->pic_fields.bits.deblocking_filter_control_present_flag);
    put_bit(&w, p->pic_fields.bits.constrained_intra_pred_flag);
    put_bit(&w, p->pic_fields.bits.redundant_pic_cnt_present_flag);
    const int t8 = p->pic_fields.bits.transform_8x8_mode_flag;
    put_bit(&w, t8);
    const int lists8 = t8 ? 2 : 0;
    const int lists = !flat(iq, lists8);
    put_bit(&w, lists); /* pic_scaling_matrix_present_flag */
    if (lists) {
        for (int i = 0; i < 6; i++) scaling_list(&w, iq->ScalingList4x4[i], zigzag4, 16);
        for (int i = 0; i < lists8; i++) scaling_list(&w, iq->ScalingList8x8[i], zigzag8, 64);
    }
    put_se(&w, p->second_chroma_qp_index_offset);
    trailing_bits(&w);
    *rbsp = w.buf;
}

/* Puts the parameter set in out if it is not what was sent last. */
static void send_if_changed(Buf *out, Buf *sent, int type, Buf *rbsp) {
    if (!rbsp->failed && (rbsp->size != sent->size || memcmp(rbsp->data, sent->data, rbsp->size) != 0)) {
        add_nal(out, type, rbsp);
        free(sent->data);
        *sent = *rbsp;
    } else {
        free(rbsp->data);
    }
}

H264 *h264_new(void) {
    H264 *h = calloc(1, sizeof(*h));
    if (h) h->field_surface = VA_INVALID_ID;
    return h;
}

void h264_free(H264 *h) {
    if (!h) return;
    free(h->sps_sent.data);
    for (int i = 0; i < PPS_COUNT; i++) free(h->pps[i].sent.data);
    free(h->unit.data);
    free(h);
}

int h264_picture(H264 *h, const VAPictureParameterBufferH264 *p, const VAIQMatrixBufferH264 *iq,
                 const H264Slice *slices, int count, const uint8_t *data, const uint8_t **unit, size_t *size,
                 const char **error) {
    *error = NULL;
    if (p->seq_fields.bits.chroma_format_idc != 1 || p->bit_depth_luma_minus8 || p->bit_depth_chroma_minus8) {
        *error = "only 8-bit 4:2:0 video";
        return -1;
    }
    if (p->seq_fields.bits.pic_order_cnt_type == 1) {
        *error = "pic_order_cnt_type 1";
        return -1;
    }
    const unsigned int parity = p->CurrPic.flags & (VA_PICTURE_H264_TOP_FIELD | VA_PICTURE_H264_BOTTOM_FIELD);
    const int second_field = p->pic_fields.bits.field_pic_flag && h->first_field &&
                             h->field_surface == p->CurrPic.picture_id && h->field_parity != parity;
    if (!second_field) h->unit.size = 0; /* a first field without its second is dropped */
    h->unit.failed = 0;
    h->first_field = 0;

    Header headers[count > 0 ? count : 1];
    for (int i = 0; i < count; i++) {
        if (parse_header(p, data + slices[i].offset, slices[i].size, &headers[i]) != 0) {
            *error = "bad slice header";
            return -1;
        }
        Pps *pps = &h->pps[headers[i].pps];
        if (headers[i].uses_defaults) {
            pps->l0 = slices[i].parameters.num_ref_idx_l0_active_minus1;
            if (headers[i].slice_type == SLICE_B) pps->l1 = slices[i].parameters.num_ref_idx_l1_active_minus1;
        }
    }

    Buf rbsp;
    sequence_parameter_set(p, &rbsp);
    send_if_changed(&h->unit, &h->sps_sent, NAL_SPS, &rbsp);
    for (int i = 0; i < count; i++) {
        int id = headers[i].pps, seen = 0;
        for (int j = 0; j < i; j++) seen |= headers[j].pps == id;
        if (seen) continue;
        picture_parameter_set(p, iq, id, &h->pps[id], &rbsp);
        send_if_changed(&h->unit, &h->pps[id].sent, NAL_PPS, &rbsp);
    }
    static const uint8_t start[4] = { 0, 0, 0, 1 };
    for (int i = 0; i < count; i++) {
        buf_add(&h->unit, start, 4);
        buf_add(&h->unit, data + slices[i].offset, slices[i].size);
    }
    if (h->unit.failed) {
        h->unit.size = 0;
        *error = "out of memory";
        return -1;
    }
    if (p->pic_fields.bits.field_pic_flag && !second_field) {
        h->first_field = 1;
        h->field_surface = p->CurrPic.picture_id;
        h->field_parity = parity;
        return 0;
    }
    *unit = h->unit.data;
    *size = h->unit.size;
    return 1;
}
