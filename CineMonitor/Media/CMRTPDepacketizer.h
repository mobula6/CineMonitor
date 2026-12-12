//
//  CMRTPDepacketizer.h
//  CineMonitor - Pure C99 RTP Depacketizer (RFC 6184 H.264, RFC 7798 H.265/HEVC, RFC 7587 Opus) + RTCP PLI
//
//  Design goals:
//  - Zero dynamic allocation on hot packet path (pre-allocated AU assembly buffers).
//  - Immediate frame delivery on RTP Marker bit (M=1) for minimum latency.
//  - 20ms sequence hole detection -> triggers RTCP PLI (Blackmagic GStreamer webrtcbin
//    does not offer generic RTP NACK, only nack pli / fir).
//  - H.264 emits AVCC (4-byte big-endian length prefixed) access units for VideoToolbox.
//  - H.265 emits Annex-B (00 00 00 01 prefixed) access units with VPS/SPS/PPS prepended
//    before IRAP keyframes, ready for minimal FFmpeg NEON HEVC decoder.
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

/// Callback invoked when a complete H.264 Access Unit (AVCC 4-byte length-prefixed) is ready.
typedef void (*CMH264FrameCallback)(void *ctx,
                                    const uint8_t *avcc_data,
                                    size_t avcc_len,
                                    uint32_t rtp_timestamp,
                                    bool is_keyframe);

/// Callback invoked when H.264 SPS/PPS parameter sets are extracted or updated.
typedef void (*CMH264ParamSetCallback)(void *ctx,
                                       const uint8_t *sps, size_t sps_len,
                                       const uint8_t *pps, size_t pps_len);

/// Callback invoked when a complete H.265/HEVC Access Unit (Annex-B 00 00 00 01 prefixed) is ready.
typedef void (*CMH265FrameCallback)(void *ctx,
                                    const uint8_t *annexb_data,
                                    size_t annexb_len,
                                    uint32_t rtp_timestamp,
                                    bool is_keyframe);

/// Callback invoked when a packet loss hole persists >20ms or corruption occurs,
/// requesting the WebRTC engine to send an RTCP PLI to the iPhone.
typedef void (*CMRequestPLICallback)(void *ctx, uint32_t media_ssrc);

/// Callback invoked when an Opus RTP payload is ready for libopus decoding.
typedef void (*CMOpusPacketCallback)(void *ctx,
                                     const uint8_t *opus_data,
                                     size_t opus_len,
                                     uint32_t rtp_timestamp,
                                     uint16_t seq);

/// Parse a raw RTP packet header (RFC 3550). Returns true on valid RTP v2 packet.
bool cm_rtp_parse_header(const uint8_t *packet, size_t len, CMRTPHeader *out_hdr);

/// Build an RTCP PLI (Picture Loss Indication, RFC 4585 PT=206 FMT=1) packet (12 bytes).
size_t cm_rtcp_build_pli(uint8_t *buf, size_t buf_len,
                         uint32_t sender_ssrc, uint32_t media_ssrc);

/// Build a minimal RTCP Receiver Report (PT=201) with 1 report block (32 bytes).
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

void cm_h265_depack_destroy(CMH265Depacketizer *dep);
void cm_h265_depack_reset(CMH265Depacketizer *dep);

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

void cm_h265_depack_get_stats(const CMH265Depacketizer *dep,
                              uint32_t *out_packets_rx,
                              uint32_t *out_packets_lost,
                              uint32_t *out_frames_dropped,
                              uint32_t *out_pli_requests);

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
