//
//  CMRTPDepacketizer.c
//  CineMonitor - Pure C99 RTP Depacketizer (RFC 6184 H.264 & RFC 7587 Opus) + RTCP PLI
//

#include "CMRTPDepacketizer.h"
#include <stdlib.h>
#include <string.h>

#define CM_H264_AU_CAPACITY      (2 * 1024 * 1024)  // 2MB max single access unit
#define CM_H264_NAL_CAPACITY     (1024 * 1024)      // 1MB max single fragmented NAL
#define CM_H264_PARAM_MAX        256
#define CM_PLI_MIN_INTERVAL_MS   1000               // Avoid keyframe bitrate storm on minor Wi-Fi loss
#define CM_LOSS_HOLE_PLI_MS      20                 // Blackmagic GStreamer has no generic NACK

static inline uint16_t read_be16(const uint8_t *p) {
    return (uint16_t)((p[0] << 8) | p[1]);
}

static inline uint32_t read_be32(const uint8_t *p) {
    return ((uint32_t)p[0] << 24) |
           ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8)  |
           ((uint32_t)p[3]);
}

static inline void write_be32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)((v >> 24) & 0xFF);
    p[1] = (uint8_t)((v >> 16) & 0xFF);
    p[2] = (uint8_t)((v >> 8)  & 0xFF);
    p[3] = (uint8_t)(v & 0xFF);
}

bool cm_rtp_parse_header(const uint8_t *packet, size_t len, CMRTPHeader *out_hdr) {
    if (!packet || !out_hdr || len < 12) {
        return false;
    }

    uint8_t b0 = packet[0];
    uint8_t version = (b0 >> 6) & 0x03;
    if (version != 2) {
        return false;
    }

    bool padding    = ((b0 >> 5) & 0x01) != 0;
    bool extension  = ((b0 >> 4) & 0x01) != 0;
    uint8_t csrc    = b0 & 0x0F;

    uint8_t b1      = packet[1];
    bool marker     = ((b1 >> 7) & 0x01) != 0;
    uint8_t pt      = b1 & 0x7F;

    size_t hdr_len  = 12 + (size_t)csrc * 4;
    if (hdr_len > len) {
        return false;
    }

    if (extension) {
        if (hdr_len + 4 > len) {
            return false;
        }
        uint16_t ext_words = read_be16(packet + hdr_len + 2);
        hdr_len += 4 + (size_t)ext_words * 4;
        if (hdr_len > len) {
            return false;
        }
    }

    size_t pad_len = 0;
    if (padding) {
        pad_len = packet[len - 1];
        if (pad_len == 0 || hdr_len + pad_len > len) {
            return false;
        }
    }

    out_hdr->version      = version;
    out_hdr->padding      = padding;
    out_hdr->extension    = extension;
    out_hdr->csrc_count   = csrc;
    out_hdr->marker       = marker;
    out_hdr->payload_type = pt;
    out_hdr->seq          = read_be16(packet + 2);
    out_hdr->timestamp    = read_be32(packet + 4);
    out_hdr->ssrc         = read_be32(packet + 8);
    out_hdr->header_len   = hdr_len;
    out_hdr->payload_len  = len - hdr_len - pad_len;
    return true;
}

size_t cm_rtcp_build_pli(uint8_t *buf, size_t buf_len,
                         uint32_t sender_ssrc, uint32_t media_ssrc) {
    if (!buf || buf_len < 12) {
        return 0;
    }
    // V=2 (0x80) | P=0 | FMT=1 (PLI) = 0x81, PT=206 (PSFB), length=2 (32-bit words - 1)
    buf[0] = 0x81;
    buf[1] = 206;
    buf[2] = 0x00;
    buf[3] = 0x02;
    write_be32(buf + 4, sender_ssrc);
    write_be32(buf + 8, media_ssrc);
    return 12;
}

size_t cm_rtcp_build_rr(uint8_t *buf, size_t buf_len,
                        uint32_t sender_ssrc,
                        uint32_t media_ssrc,
                        uint8_t fraction_lost,
                        uint32_t cumulative_lost,
                        uint32_t ext_highest_seq,
                        uint32_t jitter,
                        uint32_t lsr,
                        uint32_t dlsr) {
    if (!buf || buf_len < 32) {
        return 0;
    }
    // V=2 | P=0 | RC=1 = 0x81, PT=201 (RR), length=7 (32 bytes / 4 - 1)
    buf[0] = 0x81;
    buf[1] = 201;
    buf[2] = 0x00;
    buf[3] = 0x07;
    write_be32(buf + 4, sender_ssrc);
    write_be32(buf + 8, media_ssrc);
    uint32_t lost_word = ((uint32_t)fraction_lost << 24) | (cumulative_lost & 0x00FFFFFF);
    write_be32(buf + 12, lost_word);
    write_be32(buf + 16, ext_highest_seq);
    write_be32(buf + 20, jitter);
    write_be32(buf + 24, lsr);
    write_be32(buf + 28, dlsr);
    return 32;
}

// ============================================================================
// H.264 RFC 6184 Depacketizer
// ============================================================================

struct CMH264Depacketizer {
    void *ctx;
    CMH264FrameCallback on_frame;
    CMH264ParamSetCallback on_param_sets;
    CMRequestPLICallback on_request_pli;

    uint8_t *au_buf;
    size_t   au_len;
    size_t   au_cap;

    uint8_t *fu_buf;
    size_t   fu_len;
    size_t   fu_cap;
    bool     fu_active;
    bool     fu_corrupted;

    uint8_t  sps[CM_H264_PARAM_MAX];
    size_t   sps_len;
    uint8_t  pps[CM_H264_PARAM_MAX];
    size_t   pps_len;
    bool     param_sets_dirty;

    bool     has_seq;
    uint16_t last_seq;
    uint32_t current_ts;
    bool     has_ts;
    bool     current_au_corrupted;
    bool     current_au_is_keyframe;
    bool     waiting_for_idr;

    uint64_t loss_hole_start_ms;
    uint64_t last_pli_ms;

    uint32_t packets_rx;
    uint32_t packets_lost;
    uint32_t frames_dropped;
    uint32_t pli_requests;
};

static void maybe_trigger_pli(CMH264Depacketizer *dep, uint32_t ssrc, uint64_t now_ms) {
    if (!dep->on_request_pli) {
        return;
    }
    if (dep->last_pli_ms == 0 || (now_ms >= dep->last_pli_ms + CM_PLI_MIN_INTERVAL_MS)) {
        dep->last_pli_ms = now_ms;
        dep->pli_requests++;
        dep->on_request_pli(dep->ctx, ssrc);
    }
}

static void append_nal_to_au(CMH264Depacketizer *dep, const uint8_t *nal, size_t nal_len) {
    if (!nal || nal_len == 0) {
        return;
    }
    uint8_t nal_type = nal[0] & 0x1F;

    if (nal_type == 7) { // SPS
        if (nal_len <= CM_H264_PARAM_MAX) {
            if (dep->sps_len != nal_len || memcmp(dep->sps, nal, nal_len) != 0) {
                memcpy(dep->sps, nal, nal_len);
                dep->sps_len = nal_len;
                dep->param_sets_dirty = true;
            }
        }
        return; // SPS is delivered via CMVideoFormatDescription, not inside AVCC slice payload
    }
    if (nal_type == 8) { // PPS
        if (nal_len <= CM_H264_PARAM_MAX) {
            if (dep->pps_len != nal_len || memcmp(dep->pps, nal, nal_len) != 0) {
                memcpy(dep->pps, nal, nal_len);
                dep->pps_len = nal_len;
                dep->param_sets_dirty = true;
            }
        }
        return;
    }
    if (nal_type == 5) { // IDR slice
        dep->current_au_is_keyframe = true;
    }

    if (dep->param_sets_dirty && dep->sps_len > 0 && dep->pps_len > 0) {
        dep->param_sets_dirty = false;
        if (dep->on_param_sets) {
            dep->on_param_sets(dep->ctx, dep->sps, dep->sps_len, dep->pps, dep->pps_len);
        }
    }

    if (dep->au_len + 4 + nal_len > dep->au_cap) {
        dep->current_au_corrupted = true;
        return;
    }
    write_be32(dep->au_buf + dep->au_len, (uint32_t)nal_len);
    memcpy(dep->au_buf + dep->au_len + 4, nal, nal_len);
    dep->au_len += 4 + nal_len;
}

static void flush_current_au(CMH264Depacketizer *dep, uint32_t ssrc, uint64_t now_ms) {
    if (dep->au_len == 0) {
        dep->current_au_corrupted = false;
        dep->current_au_is_keyframe = false;
        return;
    }

    if (dep->current_au_corrupted) {
        dep->frames_dropped++;
        dep->waiting_for_idr = true;
        maybe_trigger_pli(dep, ssrc, now_ms);
    } else if (dep->waiting_for_idr && !dep->current_au_is_keyframe) {
        dep->frames_dropped++;
        maybe_trigger_pli(dep, ssrc, now_ms);
    } else {
        if (dep->current_au_is_keyframe) {
            dep->waiting_for_idr = false;
        }
        if (dep->on_frame && dep->sps_len > 0 && dep->pps_len > 0) {
            dep->on_frame(dep->ctx,
                          dep->au_buf,
                          dep->au_len,
                          dep->current_ts,
                          dep->current_au_is_keyframe);
        }
    }

    dep->au_len = 0;
    dep->current_au_corrupted = false;
    dep->current_au_is_keyframe = false;
}

CMH264Depacketizer *cm_h264_depack_create(void *ctx,
                                          CMH264FrameCallback on_frame,
                                          CMH264ParamSetCallback on_param_sets,
                                          CMRequestPLICallback on_request_pli) {
    CMH264Depacketizer *dep = (CMH264Depacketizer *)calloc(1, sizeof(CMH264Depacketizer));
    if (!dep) {
        return NULL;
    }
    dep->au_buf = (uint8_t *)malloc(CM_H264_AU_CAPACITY);
    dep->fu_buf = (uint8_t *)malloc(CM_H264_NAL_CAPACITY);
    if (!dep->au_buf || !dep->fu_buf) {
        free(dep->au_buf);
        free(dep->fu_buf);
        free(dep);
        return NULL;
    }
    dep->au_cap = CM_H264_AU_CAPACITY;
    dep->fu_cap = CM_H264_NAL_CAPACITY;
    dep->ctx = ctx;
    dep->on_frame = on_frame;
    dep->on_param_sets = on_param_sets;
    dep->on_request_pli = on_request_pli;
    dep->waiting_for_idr = true;
    return dep;
}

void cm_h264_depack_destroy(CMH264Depacketizer *dep) {
    if (!dep) {
        return;
    }
    free(dep->au_buf);
    free(dep->fu_buf);
    free(dep);
}

void cm_h264_depack_reset(CMH264Depacketizer *dep) {
    if (!dep) {
        return;
    }
    dep->au_len = 0;
    dep->fu_len = 0;
    dep->fu_active = false;
    dep->fu_corrupted = false;
    dep->has_seq = false;
    dep->has_ts = false;
    dep->current_au_corrupted = false;
    dep->current_au_is_keyframe = false;
    dep->waiting_for_idr = true;
    dep->loss_hole_start_ms = 0;
}

void cm_h264_depack_push_rtp(CMH264Depacketizer *dep,
                             const uint8_t *packet,
                             size_t len,
                             uint64_t now_ms) {
    if (!dep || !packet) {
        return;
    }

    CMRTPHeader hdr;
    if (!cm_rtp_parse_header(packet, len, &hdr) || hdr.payload_len == 0) {
        return;
    }
    dep->packets_rx++;

    // Sequence continuity check (detect packet loss hole)
    if (dep->has_seq) {
        int16_t delta = (int16_t)(hdr.seq - dep->last_seq);
        if (delta <= 0) {
            // Out-of-order late or duplicate packet: drop in low-latency mode
            return;
        }
        if (delta > 1) {
            dep->packets_lost += (uint32_t)(delta - 1);
            dep->current_au_corrupted = true;
            if (dep->fu_active) {
                dep->fu_corrupted = true;
            }
            if (dep->loss_hole_start_ms == 0) {
                dep->loss_hole_start_ms = now_ms;
            } else if (now_ms >= dep->loss_hole_start_ms + CM_LOSS_HOLE_PLI_MS) {
                maybe_trigger_pli(dep, hdr.ssrc, now_ms);
                dep->loss_hole_start_ms = 0;
            }
        } else {
            dep->loss_hole_start_ms = 0;
        }
    }
    dep->has_seq = true;
    dep->last_seq = hdr.seq;

    // Timestamp transition flushes any previous un-marked AU
    if (dep->has_ts && hdr.timestamp != dep->current_ts) {
        dep->fu_active = false;
        dep->fu_len = 0;
        flush_current_au(dep, hdr.ssrc, now_ms);
    }
    dep->has_ts = true;
    dep->current_ts = hdr.timestamp;

    const uint8_t *payload = packet + hdr.header_len;
    size_t plen = hdr.payload_len;
    uint8_t nal_unit_type = payload[0] & 0x1F;

    if (nal_unit_type >= 1 && nal_unit_type <= 23) {
        // Single NAL unit packet
        dep->fu_active = false;
        append_nal_to_au(dep, payload, plen);
    } else if (nal_unit_type == 24) {
        // STAP-A (Single-Time Aggregation Packet)
        dep->fu_active = false;
        size_t offset = 1;
        while (offset + 2 <= plen) {
            uint16_t nalu_size = read_be16(payload + offset);
            offset += 2;
            if (nalu_size == 0 || offset + nalu_size > plen) {
                dep->current_au_corrupted = true;
                break;
            }
            append_nal_to_au(dep, payload + offset, nalu_size);
            offset += nalu_size;
        }
    } else if (nal_unit_type == 28) {
        // FU-A (Fragmentation Unit)
        if (plen < 2) {
            dep->current_au_corrupted = true;
            return;
        }
        uint8_t fu_indicator = payload[0];
        uint8_t fu_header    = payload[1];
        bool start_bit       = (fu_header & 0x80) != 0;
        bool end_bit         = (fu_header & 0x40) != 0;
        uint8_t orig_type    = fu_header & 0x1F;
        uint8_t reconstructed_nal_hdr = (fu_indicator & 0xE0) | orig_type;

        if (start_bit) {
            dep->fu_active = true;
            dep->fu_corrupted = false;
            dep->fu_len = 0;
            if (1 + (plen - 2) <= dep->fu_cap) {
                dep->fu_buf[0] = reconstructed_nal_hdr;
                memcpy(dep->fu_buf + 1, payload + 2, plen - 2);
                dep->fu_len = 1 + (plen - 2);
            } else {
                dep->fu_corrupted = true;
            }
        } else if (dep->fu_active && !dep->fu_corrupted) {
            if (dep->fu_len + (plen - 2) <= dep->fu_cap) {
                memcpy(dep->fu_buf + dep->fu_len, payload + 2, plen - 2);
                dep->fu_len += (plen - 2);
            } else {
                dep->fu_corrupted = true;
            }
        } else {
            dep->fu_corrupted = true;
            dep->current_au_corrupted = true;
        }

        if (end_bit && dep->fu_active) {
            if (!dep->fu_corrupted && dep->fu_len > 0) {
                append_nal_to_au(dep, dep->fu_buf, dep->fu_len);
            } else {
                dep->current_au_corrupted = true;
            }
            dep->fu_active = false;
            dep->fu_len = 0;
        }
    }

    // Immediate frame delivery on RTP Marker bit (M=1)
    if (hdr.marker) {
        flush_current_au(dep, hdr.ssrc, now_ms);
    }
}

void cm_h264_depack_get_stats(const CMH264Depacketizer *dep,
                              uint32_t *out_packets_rx,
                              uint32_t *out_packets_lost,
                              uint32_t *out_frames_dropped,
                              uint32_t *out_pli_requests) {
    if (!dep) {
        return;
    }
    if (out_packets_rx)     *out_packets_rx     = dep->packets_rx;
    if (out_packets_lost)   *out_packets_lost   = dep->packets_lost;
    if (out_frames_dropped) *out_frames_dropped = dep->frames_dropped;
    if (out_pli_requests)   *out_pli_requests   = dep->pli_requests;
}

// ============================================================================
// H.265 / HEVC RFC 7798 Depacketizer
// ============================================================================

#define CM_H265_AU_CAPACITY      (2 * 1024 * 1024)
#define CM_H265_NAL_CAPACITY     (1024 * 1024)
#define CM_H265_PARAM_MAX        512
#define CM_H265_REORDER_SLOTS    16
#define CM_H265_REORDER_MASK     (CM_H265_REORDER_SLOTS - 1)
#define CM_H265_REORDER_MAX_MS   12
#define CM_H265_REORDER_PKT_MAX  2048

typedef struct {
    bool     in_use;
    uint16_t seq;
    uint64_t arrival_ms;
    size_t   len;
    uint8_t  data[CM_H265_REORDER_PKT_MAX];
} CMH265ReorderSlot;

struct CMH265Depacketizer {
    void *ctx;
    CMH265FrameCallback on_frame;
    CMRequestPLICallback on_request_pli;

    uint8_t *au_buf;
    size_t   au_len;
    size_t   au_cap;

    uint8_t *fu_buf;
    size_t   fu_len;
    size_t   fu_cap;
    bool     fu_active;
    bool     fu_corrupted;

    CMH265ReorderSlot reorder[CM_H265_REORDER_SLOTS];
    bool     has_expected_seq;
    uint16_t expected_seq;
    uint64_t reorder_wait_start_ms;
    uint32_t packets_reordered;

    uint8_t  vps[CM_H265_PARAM_MAX];
    size_t   vps_len;
    uint8_t  sps[CM_H265_PARAM_MAX];
    size_t   sps_len;
    uint8_t  pps[CM_H265_PARAM_MAX];
    size_t   pps_len;

    bool     au_has_vps;
    bool     au_has_sps;
    bool     au_has_pps;

    bool     has_seq;
    uint16_t last_seq;
    uint32_t current_ts;
    bool     has_ts;
    bool     current_au_corrupted;
    bool     current_au_is_keyframe;
    bool     waiting_for_irap;

    uint64_t loss_hole_start_ms;
    uint64_t last_pli_ms;

    uint32_t packets_rx;
    uint32_t packets_lost;
    uint32_t frames_dropped;
    uint32_t pli_requests;
};

static void h265_maybe_trigger_pli(CMH265Depacketizer *dep, uint32_t ssrc, uint64_t now_ms) {
    if (!dep->on_request_pli) return;
    if (dep->last_pli_ms == 0 || (now_ms >= dep->last_pli_ms + CM_PLI_MIN_INTERVAL_MS)) {
        dep->last_pli_ms = now_ms;
        dep->pli_requests++;
        dep->on_request_pli(dep->ctx, ssrc);
    }
}

static void h265_append_annexb_nal(CMH265Depacketizer *dep, const uint8_t *nal, size_t nal_len) {
    if (!nal || nal_len < 2) return;
    uint8_t nal_type = (nal[0] >> 1) & 0x3F;

    if (nal_type == 32) { // VPS
        if (nal_len <= CM_H265_PARAM_MAX) {
            memcpy(dep->vps, nal, nal_len);
            dep->vps_len = nal_len;
        }
        dep->au_has_vps = true;
    } else if (nal_type == 33) { // SPS
        if (nal_len <= CM_H265_PARAM_MAX) {
            memcpy(dep->sps, nal, nal_len);
            dep->sps_len = nal_len;
        }
        dep->au_has_sps = true;
    } else if (nal_type == 34) { // PPS
        if (nal_len <= CM_H265_PARAM_MAX) {
            memcpy(dep->pps, nal, nal_len);
            dep->pps_len = nal_len;
        }
        dep->au_has_pps = true;
    } else if (nal_type >= 16 && nal_type <= 21) { // IRAP: BLA / IDR / CRA
        dep->current_au_is_keyframe = true;
        // Ensure VPS/SPS/PPS precede IRAP if they came out-of-band (SDP sprop)
        static const uint8_t sc[4] = {0, 0, 0, 1};
        if (!dep->au_has_vps && dep->vps_len > 0 && dep->au_len + 4 + dep->vps_len <= dep->au_cap) {
            memcpy(dep->au_buf + dep->au_len, sc, 4);
            memcpy(dep->au_buf + dep->au_len + 4, dep->vps, dep->vps_len);
            dep->au_len += 4 + dep->vps_len;
            dep->au_has_vps = true;
        }
        if (!dep->au_has_sps && dep->sps_len > 0 && dep->au_len + 4 + dep->sps_len <= dep->au_cap) {
            memcpy(dep->au_buf + dep->au_len, sc, 4);
            memcpy(dep->au_buf + dep->au_len + 4, dep->sps, dep->sps_len);
            dep->au_len += 4 + dep->sps_len;
            dep->au_has_sps = true;
        }
        if (!dep->au_has_pps && dep->pps_len > 0 && dep->au_len + 4 + dep->pps_len <= dep->au_cap) {
            memcpy(dep->au_buf + dep->au_len, sc, 4);
            memcpy(dep->au_buf + dep->au_len + 4, dep->pps, dep->pps_len);
            dep->au_len += 4 + dep->pps_len;
            dep->au_has_pps = true;
        }
    }

    if (dep->au_len + 4 + nal_len > dep->au_cap) {
        dep->current_au_corrupted = true;
        return;
    }
    dep->au_buf[dep->au_len + 0] = 0x00;
    dep->au_buf[dep->au_len + 1] = 0x00;
    dep->au_buf[dep->au_len + 2] = 0x00;
    dep->au_buf[dep->au_len + 3] = 0x01;
    memcpy(dep->au_buf + dep->au_len + 4, nal, nal_len);
    dep->au_len += 4 + nal_len;
}

static void h265_flush_current_au(CMH265Depacketizer *dep, uint32_t ssrc, uint64_t now_ms) {
    if (dep->au_len == 0) {
        dep->current_au_corrupted = false;
        dep->current_au_is_keyframe = false;
        dep->au_has_vps = dep->au_has_sps = dep->au_has_pps = false;
        return;
    }

    if (dep->current_au_corrupted) {
        dep->frames_dropped++;
        dep->waiting_for_irap = true;
        h265_maybe_trigger_pli(dep, ssrc, now_ms);
    } else if (dep->waiting_for_irap && !dep->current_au_is_keyframe) {
        dep->frames_dropped++;
        h265_maybe_trigger_pli(dep, ssrc, now_ms);
    } else {
        if (dep->current_au_is_keyframe) {
            dep->waiting_for_irap = false;
        }
        if (dep->on_frame) {
            dep->on_frame(dep->ctx,
                          dep->au_buf,
                          dep->au_len,
                          dep->current_ts,
                          dep->current_au_is_keyframe);
        }
    }

    dep->au_len = 0;
    dep->current_au_corrupted = false;
    dep->current_au_is_keyframe = false;
    dep->au_has_vps = dep->au_has_sps = dep->au_has_pps = false;
}

CMH265Depacketizer *cm_h265_depack_create(void *ctx,
                                          CMH265FrameCallback on_frame,
                                          CMRequestPLICallback on_request_pli) {
    CMH265Depacketizer *dep = (CMH265Depacketizer *)calloc(1, sizeof(CMH265Depacketizer));
    if (!dep) return NULL;
    dep->au_buf = (uint8_t *)malloc(CM_H265_AU_CAPACITY);
    dep->fu_buf = (uint8_t *)malloc(CM_H265_NAL_CAPACITY);
    if (!dep->au_buf || !dep->fu_buf) {
        free(dep->au_buf);
        free(dep->fu_buf);
        free(dep);
        return NULL;
    }
    dep->au_cap = CM_H265_AU_CAPACITY;
    dep->fu_cap = CM_H265_NAL_CAPACITY;
    dep->ctx = ctx;
    dep->on_frame = on_frame;
    dep->on_request_pli = on_request_pli;
    dep->waiting_for_irap = true;
    return dep;
}

void cm_h265_depack_destroy(CMH265Depacketizer *dep) {
    if (!dep) return;
    free(dep->au_buf);
    free(dep->fu_buf);
    free(dep);
}

void cm_h265_depack_reset(CMH265Depacketizer *dep) {
    if (!dep) return;
    dep->au_len = 0;
    dep->fu_len = 0;
    dep->fu_active = false;
    dep->fu_corrupted = false;
    memset(dep->reorder, 0, sizeof(dep->reorder));
    dep->has_expected_seq = false;
    dep->expected_seq = 0;
    dep->reorder_wait_start_ms = 0;
    dep->has_seq = false;
    dep->has_ts = false;
    dep->current_au_corrupted = false;
    dep->current_au_is_keyframe = false;
    dep->waiting_for_irap = true;
    dep->au_has_vps = dep->au_has_sps = dep->au_has_pps = false;
    dep->loss_hole_start_ms = 0;
}

void cm_h265_depack_set_sprop(CMH265Depacketizer *dep,
                              const uint8_t *vps, size_t vps_len,
                              const uint8_t *sps, size_t sps_len,
                              const uint8_t *pps, size_t pps_len) {
    if (!dep) return;
    if (vps && vps_len > 0 && vps_len <= CM_H265_PARAM_MAX) {
        memcpy(dep->vps, vps, vps_len);
        dep->vps_len = vps_len;
    }
    if (sps && sps_len > 0 && sps_len <= CM_H265_PARAM_MAX) {
        memcpy(dep->sps, sps, sps_len);
        dep->sps_len = sps_len;
    }
    if (pps && pps_len > 0 && pps_len <= CM_H265_PARAM_MAX) {
        memcpy(dep->pps, pps, pps_len);
        dep->pps_len = pps_len;
    }
}

static void h265_process_ordered_rtp(CMH265Depacketizer *dep,
                                     const uint8_t *packet,
                                     size_t len,
                                     uint64_t now_ms) {
    CMRTPHeader hdr;
    if (!cm_rtp_parse_header(packet, len, &hdr) || hdr.payload_len < 2) {
        return;
    }

    if (dep->has_seq) {
        int16_t delta = (int16_t)(hdr.seq - dep->last_seq);
        if (delta <= 0) {
            return; // Late or duplicate
        }
        if (delta > 1) {
            dep->packets_lost += (uint32_t)(delta - 1);
            dep->current_au_corrupted = true;
            if (dep->fu_active) {
                dep->fu_corrupted = true;
            }
            if (dep->loss_hole_start_ms == 0) {
                dep->loss_hole_start_ms = now_ms;
            } else if (now_ms >= dep->loss_hole_start_ms + CM_LOSS_HOLE_PLI_MS) {
                h265_maybe_trigger_pli(dep, hdr.ssrc, now_ms);
                dep->loss_hole_start_ms = 0;
            }
        } else {
            dep->loss_hole_start_ms = 0;
        }
    }
    dep->has_seq = true;
    dep->last_seq = hdr.seq;

    if (dep->has_ts && hdr.timestamp != dep->current_ts) {
        dep->fu_active = false;
        dep->fu_len = 0;
        h265_flush_current_au(dep, hdr.ssrc, now_ms);
    }
    dep->has_ts = true;
    dep->current_ts = hdr.timestamp;

    const uint8_t *payload = packet + hdr.header_len;
    size_t plen = hdr.payload_len;
    uint8_t nal_type = (payload[0] >> 1) & 0x3F;

    if (nal_type < 48) {
        // Single NAL Unit Packet (RFC 7798 Section 4.4.1)
        dep->fu_active = false;
        h265_append_annexb_nal(dep, payload, plen);
    } else if (nal_type == 48) {
        // Aggregation Packet (AP, RFC 7798 Section 4.4.2)
        dep->fu_active = false;
        size_t offset = 2;
        while (offset + 2 <= plen) {
            uint16_t nalu_size = read_be16(payload + offset);
            offset += 2;
            if (nalu_size == 0 || offset + nalu_size > plen) {
                dep->current_au_corrupted = true;
                break;
            }
            h265_append_annexb_nal(dep, payload + offset, nalu_size);
            offset += nalu_size;
        }
    } else if (nal_type == 49) {
        // Fragmentation Unit (FU, RFC 7798 Section 4.4.3)
        if (plen < 3) {
            dep->current_au_corrupted = true;
            return;
        }
        uint8_t fu_hdr = payload[2];
        bool start_bit = (fu_hdr & 0x80) != 0;
        bool end_bit   = (fu_hdr & 0x40) != 0;
        uint8_t orig_type = fu_hdr & 0x3F;

        if (start_bit) {
            dep->fu_active = true;
            dep->fu_corrupted = false;
            dep->fu_len = 0;
            size_t frag_len = plen - 3;
            if (2 + frag_len <= dep->fu_cap) {
                dep->fu_buf[0] = (uint8_t)((payload[0] & 0x81) | (orig_type << 1));
                dep->fu_buf[1] = payload[1];
                memcpy(dep->fu_buf + 2, payload + 3, frag_len);
                dep->fu_len = 2 + frag_len;
            } else {
                dep->fu_corrupted = true;
            }
        } else if (dep->fu_active && !dep->fu_corrupted) {
            size_t frag_len = plen - 3;
            if (dep->fu_len + frag_len <= dep->fu_cap) {
                memcpy(dep->fu_buf + dep->fu_len, payload + 3, frag_len);
                dep->fu_len += frag_len;
            } else {
                dep->fu_corrupted = true;
            }
        } else {
            dep->fu_corrupted = true;
            dep->current_au_corrupted = true;
        }

        if (end_bit && dep->fu_active) {
            if (!dep->fu_corrupted && dep->fu_len >= 2) {
                h265_append_annexb_nal(dep, dep->fu_buf, dep->fu_len);
            } else {
                dep->current_au_corrupted = true;
            }
            dep->fu_active = false;
            dep->fu_len = 0;
        }
    }

    if (hdr.marker) {
        h265_flush_current_au(dep, hdr.ssrc, now_ms);
    }
}

static void h265_drain_reorder_contiguous(CMH265Depacketizer *dep, uint64_t now_ms) {
    for (int i = 0; i < CM_H265_REORDER_SLOTS; i++) {
        CMH265ReorderSlot *slot = &dep->reorder[dep->expected_seq & CM_H265_REORDER_MASK];
        if (!slot->in_use || slot->seq != dep->expected_seq) {
            break;
        }
        slot->in_use = false;
        dep->expected_seq = (uint16_t)(dep->expected_seq + 1);
        h265_process_ordered_rtp(dep, slot->data, slot->len, now_ms);
    }
}

static void h265_flush_reorder_past_gap(CMH265Depacketizer *dep, uint64_t now_ms) {
    // Advance expected_seq to the earliest occupied slot in the 16-slot window
    for (int step = 1; step < CM_H265_REORDER_SLOTS; step++) {
        uint16_t cand = (uint16_t)(dep->expected_seq + step);
        CMH265ReorderSlot *slot = &dep->reorder[cand & CM_H265_REORDER_MASK];
        if (slot->in_use && slot->seq == cand) {
            dep->expected_seq = cand;
            dep->reorder_wait_start_ms = 0;
            h265_drain_reorder_contiguous(dep, now_ms);
            return;
        }
    }
    dep->reorder_wait_start_ms = 0;
}

void cm_h265_depack_push_rtp(CMH265Depacketizer *dep,
                             const uint8_t *packet,
                             size_t len,
                             uint64_t now_ms) {
    if (!dep || !packet || len > CM_H265_REORDER_PKT_MAX) return;

    CMRTPHeader hdr;
    if (!cm_rtp_parse_header(packet, len, &hdr) || hdr.payload_len < 2) {
        return;
    }
    dep->packets_rx++;

    // Fast path: first packet or exact expected sequence -> 0ms direct delivery
    if (!dep->has_expected_seq) {
        dep->has_expected_seq = true;
        dep->expected_seq = (uint16_t)(hdr.seq + 1);
        h265_process_ordered_rtp(dep, packet, len, now_ms);
        return;
    }

    int16_t delta = (int16_t)(hdr.seq - dep->expected_seq);
    if (delta == 0) {
        dep->expected_seq = (uint16_t)(hdr.seq + 1);
        dep->reorder_wait_start_ms = 0;
        h265_process_ordered_rtp(dep, packet, len, now_ms);
        h265_drain_reorder_contiguous(dep, now_ms);
        return;
    }

    if (delta < 0) {
        // Duplicate or too-old packet already skipped
        return;
    }

    // Out-of-order future packet within 16-slot window: buffer up to 12ms
    if (delta < CM_H265_REORDER_SLOTS) {
        CMH265ReorderSlot *slot = &dep->reorder[hdr.seq & CM_H265_REORDER_MASK];
        if (!slot->in_use || slot->seq != hdr.seq) {
            slot->in_use = true;
            slot->seq = hdr.seq;
            slot->arrival_ms = now_ms;
            slot->len = len;
            memcpy(slot->data, packet, len);
            dep->packets_reordered++;
        }
        if (dep->reorder_wait_start_ms == 0) {
            dep->reorder_wait_start_ms = now_ms;
        } else if (now_ms >= dep->reorder_wait_start_ms + CM_H265_REORDER_MAX_MS) {
            // Missing packet timed out (>12ms) -> skip gap and drain buffered packets
            h265_flush_reorder_past_gap(dep, now_ms);
        }
        return;
    }

    // Large forward jump (>=16 packets): flush all buffered slots and resync
    h265_flush_reorder_past_gap(dep, now_ms);
    memset(dep->reorder, 0, sizeof(dep->reorder));
    dep->expected_seq = (uint16_t)(hdr.seq + 1);
    dep->reorder_wait_start_ms = 0;
    h265_process_ordered_rtp(dep, packet, len, now_ms);
}

void cm_h265_depack_get_stats(const CMH265Depacketizer *dep,
                              uint32_t *out_packets_rx,
                              uint32_t *out_packets_lost,
                              uint32_t *out_frames_dropped,
                              uint32_t *out_pli_requests) {
    if (!dep) return;
    if (out_packets_rx)     *out_packets_rx     = dep->packets_rx;
    if (out_packets_lost)   *out_packets_lost   = dep->packets_lost;
    if (out_frames_dropped) *out_frames_dropped = dep->frames_dropped;
    if (out_pli_requests)   *out_pli_requests   = dep->pli_requests;
}

// ============================================================================
// Opus RFC 7587 Depacketizer
// ============================================================================

struct CMOpusDepacketizer {
    void *ctx;
    CMOpusPacketCallback on_packet;
};

CMOpusDepacketizer *cm_opus_depack_create(void *ctx, CMOpusPacketCallback on_packet) {
    CMOpusDepacketizer *dep = (CMOpusDepacketizer *)calloc(1, sizeof(CMOpusDepacketizer));
    if (!dep) {
        return NULL;
    }
    dep->ctx = ctx;
    dep->on_packet = on_packet;
    return dep;
}

void cm_opus_depack_destroy(CMOpusDepacketizer *dep) {
    free(dep);
}

void cm_opus_depack_push_rtp(CMOpusDepacketizer *dep,
                             const uint8_t *packet,
                             size_t len) {
    if (!dep || !packet || !dep->on_packet) {
        return;
    }
    CMRTPHeader hdr;
    if (!cm_rtp_parse_header(packet, len, &hdr) || hdr.payload_len == 0) {
        return;
    }
    dep->on_packet(dep->ctx,
                   packet + hdr.header_len,
                   hdr.payload_len,
                   hdr.timestamp,
                   hdr.seq);
}
