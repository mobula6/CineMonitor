//
//  CMRTPDepacketizer.h
//  CineMonitor - Pure C99 RTP Depacketizer (RFC 6184 H.264, RFC 7798 H.265/HEVC, RFC 7587 Opus) + RTCP PLI
//
//  v0.3.0 enhancements:
//  - Runtime-configurable H.265 reorder buffer (16 / 32 / 64 / 128 slots) and wait window (ms).
//  - Strict bucketed statistics (network gaps, reordered, duplicates, seq wraps,
//    AU assembled, AU incomplete, AU waiting IRAP, PLI count, keyframe recovery latency).
//  - Explicit force_wait_irap() API so downstream backpressure never feeds orphaned P-frames.
//

#ifndef CM_RTP_DEPACKETIZER_H
#define CM_RTP_DEPACKETIZER_H

#include <stdint.h>
#include <stddef.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

/// Parsed RTP header fields.
typedef struct {
    uint8_t  version;
    bool     padding;
    bool     extension;
    uint8_t  csrc_count;
    bool     marker;
    uint8_t  payload_type;
    uint16_t seq;
    uint32_t timestamp;
    uint32_t ssrc;
    size_t   header_len;
    size_t   payload_len;
} CMRTPHeader;

/// Bucketed depacketizer statistics (zero ambiguity across layers).
typedef struct {
    uint64_t rtp_packets_rx;
    uint64_t rtp_seq_gaps;
    uint64_t late_packets;
    uint64_t rescued_runs;
    uint64_t rtp_reordered;
    uint64_t rtp_duplicates;
    uint64_t rtp_seq_wraps;
    uint64_t au_assembled_ok;
    uint64_t au_dropped_incomplete;
    uint64_t au_dropped_waiting_irap;
    uint64_t pli_requests;
    double   keyframe_recovery_avg_ms;
    double   keyframe_recovery_max_ms;
} CMDepackDetailedStats;

typedef void (*CMH264FrameCallback)(void *ctx,
                                    const uint8_t *avcc_data,
                                    size_t avcc_len,
                                    uint32_t rtp_timestamp,
                                    bool is_keyframe);

typedef void (*CMH264ParamSetCallback)(void *ctx,
                                       const uint8_t *sps, size_t sps_len,
                                       const uint8_t *pps, size_t pps_len);

typedef void (*CMH265FrameCallback)(void *ctx,
                                    const uint8_t *annexb_data,
                                    size_t annexb_len,
                                    uint32_t rtp_timestamp,
                                    bool is_keyframe);

typedef void (*CMRequestPLICallback)(void *ctx, uint32_t media_ssrc);

typedef void (*CMOpusPacketCallback)(void *ctx,
                                     const uint8_t *opus_data,
                                     size_t opus_len,
                                     uint32_t rtp_timestamp,
                                     uint16_t seq);

bool cm_rtp_parse_header(const uint8_t *packet, size_t len, CMRTPHeader *out_hdr);

size_t cm_rtcp_build_pli(uint8_t *buf, size_t buf_len,
                         uint32_t sender_ssrc, uint32_t media_ssrc);

size_t cm_rtcp_build_rr(uint8_t *buf, size_t buf_len,
                        uint32_t sender_ssrc,
                        uint32_t media_ssrc,
                        uint8_t fraction_lost,
                        uint32_t cumulative_lost,
                        uint32_t ext_highest_seq,
                        uint32_t jitter,
                        uint32_t lsr,
                        uint32_t dlsr);

// ============================================================================
// H.264 RFC 6184 Depacketizer
// ============================================================================

typedef struct CMH264Depacketizer CMH264Depacketizer;

CMH264Depacketizer *cm_h264_depack_create(void *ctx,
                                          CMH264FrameCallback on_frame,
                                          CMH264ParamSetCallback on_param_sets,
                                          CMRequestPLICallback on_request_pli);

void cm_h264_depack_destroy(CMH264Depacketizer *dep);
void cm_h264_depack_reset(CMH264Depacketizer *dep);
void cm_h264_depack_push_rtp(CMH264Depacketizer *dep,
                             const uint8_t *packet,
                             size_t len,
                             uint64_t now_ms);
void cm_h264_depack_get_stats(const CMH264Depacketizer *dep,
                              uint32_t *out_packets_rx,
                              uint32_t *out_packets_lost,
                              uint32_t *out_frames_dropped,
                              uint32_t *out_pli_requests);

// ============================================================================
// H.265 / HEVC RFC 7798 Depacketizer
// ============================================================================

typedef struct CMH265Depacketizer CMH265Depacketizer;

CMH265Depacketizer *cm_h265_depack_create(void *ctx,
                                          CMH265FrameCallback on_frame,
                                          CMRequestPLICallback on_request_pli);

/// After signaling loss, allow blocked predictive frames to be repaired
/// until the next refresh picture or at most 150ms from the oldest arrival.
void cm_h265_depack_enable_repair(CMH265Depacketizer *dep, bool enable);
void cm_h265_depack_destroy(CMH265Depacketizer *dep);
void cm_h265_depack_reset(CMH265Depacketizer *dep);

/// Reset depacketizer state for mid-session SDP renegotiation (e.g. 30P <-> 60P <-> 24P).
/// Clears reorder buffer, seq/ts tracking, and PLI cooldown while preserving cumulative stats.
void cm_h265_depack_reset_for_renegotiation(CMH265Depacketizer *dep, uint64_t now_ms);

/// Configure reorder buffer capacity (clamped to 16, 32, 64, or 128) and max wait window in ms (default 32 slots, 20ms).
void cm_h265_depack_configure(CMH265Depacketizer *dep,
                              uint32_t reorder_slots,
                              uint32_t max_wait_ms);

/// Force waiting for the next clean IRAP keyframe (e.g. after downstream backpressure or corrupt decode).
void cm_h265_depack_force_wait_irap(CMH265Depacketizer *dep, uint64_t now_ms);

/// Inject out-of-band VPS / SPS / PPS decoded from SDP a=fmtp sprop-vps/sprop-sps/sprop-pps.
void cm_h265_depack_set_sprop(CMH265Depacketizer *dep,
                              const uint8_t *vps, size_t vps_len,
                              const uint8_t *sps, size_t sps_len,
                              const uint8_t *pps, size_t pps_len);

/// Feed a single decrypted RTP packet into the H.265 depacketizer.
void cm_h265_depack_push_rtp(CMH265Depacketizer *dep,
                             const uint8_t *packet,
                             size_t len,
                             uint64_t now_ms);

/// Query legacy summary counters.
void cm_h265_depack_get_stats(const CMH265Depacketizer *dep,
                              uint32_t *out_packets_rx,
                              uint32_t *out_packets_lost,
                              uint32_t *out_frames_dropped,
                              uint32_t *out_pli_requests);

/// Query full bucketed v0.3.0 statistics.
void cm_h265_depack_get_detailed_stats(const CMH265Depacketizer *dep,
                                       CMDepackDetailedStats *out_stats);

// ============================================================================
// Opus RFC 7587 Depacketizer
// ============================================================================

typedef struct CMOpusDepacketizer CMOpusDepacketizer;

CMOpusDepacketizer *cm_opus_depack_create(void *ctx, CMOpusPacketCallback on_packet);
void cm_opus_depack_destroy(CMOpusDepacketizer *dep);
void cm_opus_depack_push_rtp(CMOpusDepacketizer *dep,
                             const uint8_t *packet,
                             size_t len);

#ifdef __cplusplus
}
#endif

#endif /* CM_RTP_DEPACKETIZER_H */
