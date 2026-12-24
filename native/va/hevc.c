/*
 * HEVC for MediaCodec.
 *
 * VA-API hands a driver the slice segments of each picture as they are in
 * the stream, NAL units whole, but the parameter sets (VPS, SPS, PPS) only
 * parsed, in the picture parameters. This writes parameter sets from those
 * and puts the slice segments behind them, with start codes.
 *
 * What VA-API does not say, and how this gets by:
 * - The SPS's short-term reference picture sets and long-term reference
 *   pictures, which slice headers refer to by number (or predict from).
 *   The SPS here has none; slice headers that may refer to them are
 *   written again with their reference pictures spelled out, as the
 *   picture parameters list them (which pictures stay, which the picture
 *   uses). The rest of the header, and the slice data, stay as they are.
 * - Profile, level, sub-layers and parameter set numbers: Main or Main 10
 *   profile (by bit depth) at the lowest level that fits, room for every temporal sub-layer, and
 *   every PPS a slice names written under its number.
 * - The scaling lists come as they apply, so they are written into the
 *   PPS, all of them.
 *
 * Syntax and names follow the HEVC specification, section 7.3.
 */
#include "hevc.h"

#include <stdlib.h>
#include <string.h>

#include "bits.h"

enum { NAL_IDR_W_RADL = 19, NAL_IDR_N_LP = 20, NAL_VPS = 32, NAL_SPS = 33, NAL_PPS = 34 };
#define PPS_COUNT 64
#define SUB_LAYERS 7
#define REFS 15

struct Hevc {
    Buf vps_sent, sps_sent;
    Buf pps_sent[PPS_COUNT];
    Buf unit, header, rbsp;
};

static int ceil_log2(uint32_t v) {
    int n = 0;
    while ((1u << n) < v) n++;
    return n;
}

/* Table A.8: the lowest level whose picture size and DPB hold the stream. */
static int level_for(uint32_t luma_samples, int dpb) {
    static const struct { int idc; uint32_t max_luma_ps; } levels[] = {
        { 30, 36864 },    { 60, 122880 },   { 63, 245760 },    { 90, 552960 },    { 93, 983040 },
        { 120, 2228224 }, { 150, 8912896 }, { 180, 35651584 },
    };
    for (size_t i = 0; i < sizeof(levels) / sizeof(levels[0]); i++) {
        uint32_t m = levels[i].max_luma_ps;
        int max_dpb = luma_samples <= m >> 2 ? 16 : luma_samples <= m >> 1 ? 12 : luma_samples <= (m >> 2) * 3 ? 8 : 6;
        if (luma_samples <= m && dpb <= max_dpb) return levels[i].idc;
    }
    return 186;
}

static void profile_tier_level(Bits *w, const VAPictureParameterBufferHEVC *p) {
    put(w, 2, 0); /* general_profile_space */
    put_bit(w, 0); /* general_tier_flag */
    if (p->bit_depth_luma_minus8) {
        put(w, 5, 2);           /* general_profile_idc: Main 10 */
        put(w, 32, 0x20000000); /* general_profile_compatibility_flags: Main 10 */
    } else {
        put(w, 5, 1);           /* general_profile_idc: Main */
        put(w, 32, 0x60000000); /* general_profile_compatibility_flags: Main, Main 10 */
    }
    put_bit(w, 1);  /* general_progressive_source_flag */
    put_bit(w, 0);  /* general_interlaced_source_flag */
    put_bit(w, 0);  /* general_non_packed_constraint_flag */
    put_bit(w, 1);  /* general_frame_only_constraint_flag */
    put(w, 32, 0);  /* general_reserved_zero_43bits, */
    put(w, 11, 0);  /* ... */
    put_bit(w, 0); /* general_inbld_flag */
    put(w, 8, level_for((uint32_t)p->pic_width_in_luma_samples * p->pic_height_in_luma_samples,
                        p->sps_max_dec_pic_buffering_minus1 + 1));
    for (int i = 0; i < SUB_LAYERS - 1; i++) put(w, 2, 0); /* sub_layer_profile/level_present_flag */
    for (int i = SUB_LAYERS - 1; i < 8; i++) put(w, 2, 0); /* reserved_zero_2bits */
}

static void ordering_info(Bits *w, const VAPictureParameterBufferHEVC *p) {
    put_bit(w, 0); /* sub_layer_ordering_info_present_flag: one for all */
    put_ue(w, p->sps_max_dec_pic_buffering_minus1);
    put_ue(w, 0); /* max_num_reorder_pics */
    put_ue(w, 0); /* max_latency_increase_plus1 */
}

static void video_parameter_set(const VAPictureParameterBufferHEVC *p, Buf *rbsp) {
    Bits w = { 0 };
    put(&w, 4, 0);  /* vps_video_parameter_set_id */
    put_bit(&w, 1); /* vps_base_layer_internal_flag */
    put_bit(&w, 1); /* vps_base_layer_available_flag */
    put(&w, 6, 0);  /* vps_max_layers_minus1 */
    put(&w, 3, SUB_LAYERS - 1);
    put_bit(&w, 0); /* vps_temporal_id_nesting_flag */
    put(&w, 16, 0xffff);
    profile_tier_level(&w, p);
    ordering_info(&w, p);
    put(&w, 6, 0);  /* vps_max_layer_id */
    put_ue(&w, 0);  /* vps_num_layer_sets_minus1 */
    put_bit(&w, 0); /* vps_timing_info_present_flag */
    put_bit(&w, 0); /* vps_extension_flag */
    trailing_bits(&w);
    *rbsp = w.buf;
}

static void sequence_parameter_set(const VAPictureParameterBufferHEVC *p, Buf *rbsp) {
    Bits w = { 0 };
    put(&w, 4, 0); /* sps_video_parameter_set_id */
    put(&w, 3, SUB_LAYERS - 1);
    put_bit(&w, 0); /* sps_temporal_id_nesting_flag */
    profile_tier_level(&w, p);
    put_ue(&w, 0); /* sps_seq_parameter_set_id */
    put_ue(&w, p->pic_fields.bits.chroma_format_idc);
    put_ue(&w, p->pic_width_in_luma_samples);
    put_ue(&w, p->pic_height_in_luma_samples);
    put_bit(&w, 0); /* conformance_window_flag */
    put_ue(&w, p->bit_depth_luma_minus8);
    put_ue(&w, p->bit_depth_chroma_minus8);
    put_ue(&w, p->log2_max_pic_order_cnt_lsb_minus4);
    ordering_info(&w, p);
    put_ue(&w, p->log2_min_luma_coding_block_size_minus3);
    put_ue(&w, p->log2_diff_max_min_luma_coding_block_size);
    put_ue(&w, p->log2_min_transform_block_size_minus2);
    put_ue(&w, p->log2_diff_max_min_transform_block_size);
    put_ue(&w, p->max_transform_hierarchy_depth_inter);
    put_ue(&w, p->max_transform_hierarchy_depth_intra);
    put_bit(&w, p->pic_fields.bits.scaling_list_enabled_flag);
    if (p->pic_fields.bits.scaling_list_enabled_flag) put_bit(&w, 0); /* sps_scaling_list_data_present_flag */
    put_bit(&w, p->pic_fields.bits.amp_enabled_flag);
    put_bit(&w, p->slice_parsing_fields.bits.sample_adaptive_offset_enabled_flag);
    put_bit(&w, p->pic_fields.bits.pcm_enabled_flag);
    if (p->pic_fields.bits.pcm_enabled_flag) {
        put(&w, 4, p->pcm_sample_bit_depth_luma_minus1);
        put(&w, 4, p->pcm_sample_bit_depth_chroma_minus1);
        put_ue(&w, p->log2_min_pcm_luma_coding_block_size_minus3);
        put_ue(&w, p->log2_diff_max_min_pcm_luma_coding_block_size);
        put_bit(&w, p->pic_fields.bits.pcm_loop_filter_disabled_flag);
    }
    put_ue(&w, 0); /* num_short_term_ref_pic_sets: slices spell theirs out */
    put_bit(&w, p->slice_parsing_fields.bits.long_term_ref_pics_present_flag);
    if (p->slice_parsing_fields.bits.long_term_ref_pics_present_flag) put_ue(&w, 0); /* num_long_term_ref_pics_sps */
    put_bit(&w, p->slice_parsing_fields.bits.sps_temporal_mvp_enabled_flag);
    put_bit(&w, p->pic_fields.bits.strong_intra_smoothing_enabled_flag);
    put_bit(&w, 0); /* vui_parameters_present_flag */
    put_bit(&w, 0); /* sps_extension_present_flag */
    trailing_bits(&w);
    *rbsp = w.buf;
}

/* 6.5.3: up-right diagonal scan of a size x size block, as raster positions. */
static void diagonal_scan(int size, uint8_t *scan) {
    int i = 0, x = 0, y = 0;
    while (i < size * size) {
        while (y >= 0) {
            if (x < size && y < size) scan[i++] = y * size + x;
            y--;
            x++;
        }
        y = x;
        x = 0;
    }
}

static void scaling_list(Bits *w, const uint8_t *list, const uint8_t *scan, int count, int dc) {
    put_bit(w, 1); /* scaling_list_pred_mode_flag: coded */
    int next = 8;
    if (dc >= 0) {
        put_se(w, dc - 8); /* scaling_list_dc_coef_minus8 */
        next = dc;
    }
    for (int i = 0; i < count; i++) {
        int delta = list[scan[i]] - next;
        if (delta > 127) delta -= 256;
        if (delta < -128) delta += 256;
        put_se(w, delta);
        next = list[scan[i]];
    }
}

static void scaling_list_data(Bits *w, const VAIQMatrixBufferHEVC *iq) {
    uint8_t scan4[16], scan8[64];
    diagonal_scan(4, scan4);
    diagonal_scan(8, scan8);
    for (int m = 0; m < 6; m++) scaling_list(w, iq->ScalingList4x4[m], scan4, 16, -1);
    for (int m = 0; m < 6; m++) scaling_list(w, iq->ScalingList8x8[m], scan8, 64, -1);
    for (int m = 0; m < 6; m++) scaling_list(w, iq->ScalingList16x16[m], scan8, 64, iq->ScalingListDC16x16[m]);
    for (int m = 0; m < 2; m++) scaling_list(w, iq->ScalingList32x32[m], scan8, 64, iq->ScalingListDC32x32[m]);
}

static void picture_parameter_set(const VAPictureParameterBufferHEVC *p, const VAIQMatrixBufferHEVC *iq, int id,
                                  Buf *rbsp) {
    Bits w = { 0 };
    put_ue(&w, id);
    put_ue(&w, 0); /* pps_seq_parameter_set_id */
    put_bit(&w, p->slice_parsing_fields.bits.dependent_slice_segments_enabled_flag);
    put_bit(&w, p->slice_parsing_fields.bits.output_flag_present_flag);
    put(&w, 3, p->num_extra_slice_header_bits);
    put_bit(&w, p->pic_fields.bits.sign_data_hiding_enabled_flag);
    put_bit(&w, p->slice_parsing_fields.bits.cabac_init_present_flag);
    put_ue(&w, p->num_ref_idx_l0_default_active_minus1);
    put_ue(&w, p->num_ref_idx_l1_default_active_minus1);
    put_se(&w, p->init_qp_minus26);
    put_bit(&w, p->pic_fields.bits.constrained_intra_pred_flag);
    put_bit(&w, p->pic_fields.bits.transform_skip_enabled_flag);
    put_bit(&w, p->pic_fields.bits.cu_qp_delta_enabled_flag);
    if (p->pic_fields.bits.cu_qp_delta_enabled_flag) put_ue(&w, p->diff_cu_qp_delta_depth);
    put_se(&w, p->pps_cb_qp_offset);
    put_se(&w, p->pps_cr_qp_offset);
    put_bit(&w, p->slice_parsing_fields.bits.pps_slice_chroma_qp_offsets_present_flag);
    put_bit(&w, p->pic_fields.bits.weighted_pred_flag);
    put_bit(&w, p->pic_fields.bits.weighted_bipred_flag);
    put_bit(&w, p->pic_fields.bits.transquant_bypass_enabled_flag);
    put_bit(&w, p->pic_fields.bits.tiles_enabled_flag);
    put_bit(&w, p->pic_fields.bits.entropy_coding_sync_enabled_flag);
    if (p->pic_fields.bits.tiles_enabled_flag) {
        put_ue(&w, p->num_tile_columns_minus1);
        put_ue(&w, p->num_tile_rows_minus1);
        put_bit(&w, 0); /* uniform_spacing_flag: sizes given */
        for (int i = 0; i < p->num_tile_columns_minus1; i++) put_ue(&w, p->column_width_minus1[i]);
        for (int i = 0; i < p->num_tile_rows_minus1; i++) put_ue(&w, p->row_height_minus1[i]);
        put_bit(&w, p->pic_fields.bits.loop_filter_across_tiles_enabled_flag);
    }
    put_bit(&w, p->pic_fields.bits.pps_loop_filter_across_slices_enabled_flag);
    put_bit(&w, 1); /* deblocking_filter_control_present_flag */
    put_bit(&w, p->slice_parsing_fields.bits.deblocking_filter_override_enabled_flag);
    put_bit(&w, p->slice_parsing_fields.bits.pps_disable_deblocking_filter_flag);
    if (!p->slice_parsing_fields.bits.pps_disable_deblocking_filter_flag) {
        put_se(&w, p->pps_beta_offset_div2);
        put_se(&w, p->pps_tc_offset_div2);
    }
    const int lists = p->pic_fields.bits.scaling_list_enabled_flag && iq;
    put_bit(&w, lists); /* pps_scaling_list_data_present_flag */
    if (lists) scaling_list_data(&w, iq);
    put_bit(&w, p->slice_parsing_fields.bits.lists_modification_present_flag);
    put_ue(&w, p->log2_parallel_merge_level_minus2);
    put_bit(&w, p->slice_parsing_fields.bits.slice_segment_header_extension_present_flag);
    put_bit(&w, 0); /* pps_extension_present_flag */
    trailing_bits(&w);
    *rbsp = w.buf;
}

static void send_if_changed(Buf *out, Buf *sent, int type, Buf *rbsp) {
    if (!rbsp->failed && (rbsp->size != sent->size || memcmp(rbsp->data, sent->data, rbsp->size) != 0)) {
        const uint8_t header[2] = { type << 1, 1 }; /* nuh_layer_id 0, nuh_temporal_id_plus1 1 */
        add_nal(out, header, 2, rbsp);
        free(sent->data);
        *sent = *rbsp;
    } else {
        free(rbsp->data);
    }
}

/* The PPS a slice segment names, or -1. */
static int pps_of(const uint8_t *nal, size_t size) {
    if (size < 3) return -1;
    const int type = nal[0] >> 1 & 0x3f;
    Reader r = { .data = nal + 2, .size = size - 2 };
    get_bit(&r); /* first_slice_segment_in_pic_flag */
    if (type >= 16 && type <= 23) get_bit(&r); /* no_output_of_prior_pics_flag */
    const uint32_t id = get_ue(&r);
    return r.failed || id >= PPS_COUNT ? -1 : (int)id;
}

typedef struct {
    uint32_t lsb;
    int used, msb_present;
    uint32_t msb_cycle; /* DeltaPocMsbCycleLt */
} LongTerm;

/*
 * Writes the slice segment header of an independent slice again with its
 * reference pictures spelled out, into h->unit: NAL unit header, the new
 * header, then the slice data as it was.
 */
static int rewrite_slice(Hevc *h, const VAPictureParameterBufferHEVC *p, const HevcSlice *s, const uint8_t *nal,
                         const char **error) {
    const int type = nal[0] >> 1 & 0x3f;
    const uint32_t header_size = s->parameters.slice_data_byte_offset; /* without emulation prevention, NAL header on */
    /* The header without emulation prevention bytes, and where the slice
     * data starts in the NAL unit. */
    h->header.size = 0;
    h->header.failed = 0;
    size_t data_start = 2;
    for (int zeros = 0; data_start < s->size && h->header.size + 2 < header_size; data_start++) {
        uint8_t c = nal[data_start];
        if (zeros >= 2 && c == 3) {
            zeros = 0;
            continue;
        }
        buf_add(&h->header, &c, 1);
        zeros = c ? 0 : zeros + 1;
    }
    if (h->header.failed || h->header.size + 2 != header_size || header_size < 3) {
        *error = "bad slice header";
        return -1;
    }
    const uint8_t *hd = h->header.data;
    Reader r = { .data = hd, .size = h->header.size, .raw = 1 };
    const int ctb_log2 = p->log2_min_luma_coding_block_size_minus3 + 3 + p->log2_diff_max_min_luma_coding_block_size;
    const uint32_t ctbs = ((p->pic_width_in_luma_samples + (1u << ctb_log2) - 1) >> ctb_log2) *
                          ((p->pic_height_in_luma_samples + (1u << ctb_log2) - 1) >> ctb_log2);
    const int first = get_bit(&r);
    if (type >= 16 && type <= 23) get_bit(&r);
    get_ue(&r); /* slice_pic_parameter_set_id */
    if (!first) {
        if (p->slice_parsing_fields.bits.dependent_slice_segments_enabled_flag && get_bit(&r)) {
            *error = "dependent slice segment";
            return -1;
        }
        get(&r, ceil_log2(ctbs)); /* slice_segment_address */
    }
    get(&r, p->num_extra_slice_header_bits);
    get_ue(&r); /* slice_type */
    if (p->slice_parsing_fields.bits.output_flag_present_flag) get_bit(&r);
    const uint32_t max_lsb = 1u << (p->log2_max_pic_order_cnt_lsb_minus4 + 4);
    get(&r, p->log2_max_pic_order_cnt_lsb_minus4 + 4); /* slice_pic_order_cnt_lsb */
    const size_t rps_start = r.bit;
    /* short-term: the SPS's (by number) or the slice's own */
    if (!get_bit(&r)) {
        for (uint32_t i = 0; i < p->st_rps_bits; i++) get_bit(&r);
    } else if (p->num_short_term_ref_pic_sets > 1) {
        get(&r, ceil_log2(p->num_short_term_ref_pic_sets));
    }
    LongTerm lt[REFS];
    int lt_count = 0, lt_sps = 0;
    if (p->slice_parsing_fields.bits.long_term_ref_pics_present_flag) {
        if (p->num_long_term_ref_pic_sps > 0) lt_sps = get_ue(&r);
        uint32_t pics = get_ue(&r);
        if (lt_sps + pics > REFS) {
            *error = "too many long-term references";
            return -1;
        }
        lt_count = lt_sps + pics;
        for (int i = 0; i < lt_count; i++) {
            LongTerm *l = &lt[i];
            if (i < lt_sps) {
                if (p->num_long_term_ref_pic_sps > 1) get(&r, ceil_log2(p->num_long_term_ref_pic_sps)); /* lt_idx_sps */
            } else {
                l->lsb = get(&r, p->log2_max_pic_order_cnt_lsb_minus4 + 4);
                l->used = get_bit(&r);
            }
            l->msb_present = get_bit(&r);
            uint32_t delta = l->msb_present ? get_ue(&r) : 0;
            l->msb_cycle = i == 0 || i == lt_sps ? delta : delta + lt[i - 1].msb_cycle;
        }
    }
    const size_t rest = r.bit;
    /* The header ends in byte_alignment(): a one, then zeros. */
    size_t end = (size_t)h->header.size * 8;
    while (end > rest && !((hd[(end - 1) >> 3] >> (7 - ((end - 1) & 7))) & 1)) end--;
    if (r.failed || end <= rest) {
        *error = "bad slice header";
        return -1;
    }
    end--;

    /* The reference pictures as the picture parameters list them. */
    const int cur = p->CurrPic.pic_order_cnt;
    int before[REFS], after[REFS], nb = 0, na = 0;
    int before_used[REFS], after_used[REFS];
    int long_terms[REFS], nl = 0;
    for (int i = 0; i < REFS; i++) {
        const VAPictureHEVC *f = &p->ReferenceFrames[i];
        if (f->flags & VA_PICTURE_HEVC_INVALID || f->picture_id == VA_INVALID_SURFACE) continue;
        if (f->flags & VA_PICTURE_HEVC_LONG_TERM_REFERENCE) {
            long_terms[nl++] = i;
        } else if (f->pic_order_cnt < cur) {
            before[nb] = f->pic_order_cnt;
            before_used[nb++] = (f->flags & VA_PICTURE_HEVC_RPS_ST_CURR_BEFORE) != 0;
        } else {
            after[na] = f->pic_order_cnt;
            after_used[na++] = (f->flags & VA_PICTURE_HEVC_RPS_ST_CURR_AFTER) != 0;
        }
    }
    /* Closest first. */
    for (int i = 1; i < nb; i++)
        for (int j = i; j > 0 && before[j] > before[j - 1]; j--) {
            int t = before[j]; before[j] = before[j - 1]; before[j - 1] = t;
            t = before_used[j]; before_used[j] = before_used[j - 1]; before_used[j - 1] = t;
        }
    for (int i = 1; i < na; i++)
        for (int j = i; j > 0 && after[j] < after[j - 1]; j--) {
            int t = after[j]; after[j] = after[j - 1]; after[j - 1] = t;
            t = after_used[j]; after_used[j] = after_used[j - 1]; after_used[j - 1] = t;
        }
    /* Long-term pictures given by the SPS's number: the ones left over,
     * in order; their lsb and use come from the picture parameters. */
    int taken[REFS] = { 0 };
    for (int i = lt_sps; i < lt_count; i++)
        for (int k = 0; k < nl; k++) {
            const VAPictureHEVC *f = &p->ReferenceFrames[long_terms[k]];
            if (!taken[k] && ((uint32_t)f->pic_order_cnt & (max_lsb - 1)) == lt[i].lsb) {
                taken[k] = 1;
                break;
            }
        }
    for (int i = 0, k = 0; i < lt_sps; i++) {
        while (k < nl && taken[k]) k++;
        if (k == nl) {
            *error = "long-term reference not found";
            return -1;
        }
        const VAPictureHEVC *f = &p->ReferenceFrames[long_terms[k]];
        taken[k] = 1;
        lt[i].lsb = (uint32_t)f->pic_order_cnt & (max_lsb - 1);
        lt[i].used = (f->flags & VA_PICTURE_HEVC_RPS_LT_CURR) != 0;
    }

    Bits w = { .buf = h->rbsp };
    w.buf.size = 0;
    w.buf.failed = 0;
    copy_bits(&w, hd, 0, rps_start);
    put_bit(&w, 0); /* short_term_ref_pic_set_sps_flag */
    put_ue(&w, nb); /* num_negative_pics */
    put_ue(&w, na); /* num_positive_pics */
    for (int i = 0, prev = cur; i < nb; i++) {
        put_ue(&w, prev - before[i] - 1);
        put_bit(&w, before_used[i]);
        prev = before[i];
    }
    for (int i = 0, prev = cur; i < na; i++) {
        put_ue(&w, after[i] - prev - 1);
        put_bit(&w, after_used[i]);
        prev = after[i];
    }
    if (p->slice_parsing_fields.bits.long_term_ref_pics_present_flag) {
        put_ue(&w, lt_count); /* num_long_term_pics */
        /* DeltaPocMsbCycleLt now chains through all of them. */
        uint32_t chain = 0;
        for (int i = 0; i < lt_count; i++) {
            put(&w, p->log2_max_pic_order_cnt_lsb_minus4 + 4, lt[i].lsb);
            put_bit(&w, lt[i].used);
            put_bit(&w, lt[i].msb_present);
            if (!lt[i].msb_present) continue;
            if (lt[i].msb_cycle < chain) {
                h->rbsp = w.buf;
                *error = "long-term references out of order";
                return -1;
            }
            put_ue(&w, lt[i].msb_cycle - chain);
            chain = lt[i].msb_cycle;
        }
    }
    copy_bits(&w, hd, rest, end);
    put_bit(&w, 1); /* byte_alignment() */
    while (w.bits) put_bit(&w, 0);
    h->rbsp = w.buf;

    static const uint8_t start[4] = { 0, 0, 0, 1 };
    buf_add(&h->unit, start, 4);
    buf_add(&h->unit, nal, 2);
    add_escaped(&h->unit, h->rbsp.data, h->rbsp.size);
    if (h->rbsp.failed) h->unit.failed = 1;
    buf_add(&h->unit, nal + data_start, s->size - data_start);
    return 0;
}

Hevc *hevc_new(void) { return calloc(1, sizeof(Hevc)); }

void hevc_free(Hevc *h) {
    if (!h) return;
    free(h->vps_sent.data);
    free(h->sps_sent.data);
    for (int i = 0; i < PPS_COUNT; i++) free(h->pps_sent[i].data);
    free(h->unit.data);
    free(h->header.data);
    free(h->rbsp.data);
    free(h);
}

int hevc_picture(Hevc *h, const VAPictureParameterBufferHEVC *p, const VAIQMatrixBufferHEVC *iq,
                 const HevcSlice *slices, int count, const uint8_t *data, const uint8_t **unit, size_t *size,
                 const char **error) {
    *error = NULL;
    if (p->pic_fields.bits.chroma_format_idc != 1 || (p->bit_depth_luma_minus8 != 0 && p->bit_depth_luma_minus8 != 2) ||
        p->bit_depth_chroma_minus8 != p->bit_depth_luma_minus8) {
        *error = "only 8-bit and 10-bit 4:2:0 video (Main and Main 10 profiles)";
        return -1;
    }
    h->unit.size = 0;
    h->unit.failed = 0;
    int ids[count > 0 ? count : 1];
    for (int i = 0; i < count; i++) {
        if ((ids[i] = pps_of(data + slices[i].offset, slices[i].size)) < 0) {
            *error = "bad slice header";
            return -1;
        }
    }
    Buf rbsp;
    video_parameter_set(p, &rbsp);
    send_if_changed(&h->unit, &h->vps_sent, NAL_VPS, &rbsp);
    sequence_parameter_set(p, &rbsp);
    send_if_changed(&h->unit, &h->sps_sent, NAL_SPS, &rbsp);
    for (int i = 0; i < count; i++) {
        int id = ids[i], seen = 0;
        for (int j = 0; j < i; j++) seen |= ids[j] == id;
        if (seen) continue;
        picture_parameter_set(p, iq, id, &rbsp);
        send_if_changed(&h->unit, &h->pps_sent[id], NAL_PPS, &rbsp);
    }
    /* Headers name SPS reference pictures (or may predict from them) only
     * if the stream's SPS has any; IDR pictures have none. */
    const int sps_refs = p->num_short_term_ref_pic_sets > 0 || p->num_long_term_ref_pic_sps > 0;
    static const uint8_t start[4] = { 0, 0, 0, 1 };
    for (int i = 0; i < count; i++) {
        const uint8_t *nal = data + slices[i].offset;
        const int type = nal[0] >> 1 & 0x3f;
        if (sps_refs && type != NAL_IDR_W_RADL && type != NAL_IDR_N_LP &&
            !slices[i].parameters.LongSliceFlags.fields.dependent_slice_segment_flag) {
            if (rewrite_slice(h, p, &slices[i], nal, error) != 0) return -1;
        } else {
            buf_add(&h->unit, start, 4);
            buf_add(&h->unit, nal, slices[i].size);
        }
    }
    if (h->unit.failed) {
        *error = "out of memory";
        return -1;
    }
    *unit = h->unit.data;
    *size = h->unit.size;
    return 0;
}
