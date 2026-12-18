/*
 * cm_sdp.h — Pure C99 SDP Offer parser + RFC 3264 Unified Plan Answer builder.
 *
 * Ported from iPad CineMonitor CMWebRTCEngine.m (cm_parse_offer_sdp + handleRemoteOfferSDP)
 * so that the exact m= section order/count, BUNDLE mids, rejected-section echo, H.265
 * sprop-vps/sps/pps and OPUS fmtp are preserved.
 */
#ifndef CM_SDP_H
#define CM_SDP_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define CM_SDP_MAX_SECTIONS      32
#define CM_SDP_MAX_INLINE_CANDS  16

typedef enum {
    CM_SDP_SECTION_APP = 0,
    CM_SDP_SECTION_VIDEO,
    CM_SDP_SECTION_AUDIO,
    CM_SDP_SECTION_OTHER
} CMSdpSectionKind;

typedef struct {
    CMSdpSectionKind kind;
    char media_name[32];
    char proto[64];
    char mid[48];
    int  port;
    bool bundle_only;
    bool inactive;
    int  sctp_port;
    int  first_pt;
    int  h264_pt;
    int  h265_pt;
    char h264_fmtp[256];
    char h265_fmtp[1024];
    int  opus_pt;
    char opus_fmtp[256];
} CMSdpMediaSection;

typedef struct {
    char remote_ice_ufrag[128];
    char remote_ice_pwd[256];
    char remote_fingerprint[128];
    char remote_setup[32];

    int section_count;
    CMSdpMediaSection sections[CM_SDP_MAX_SECTIONS];

    int  inline_candidate_count;
    char inline_candidates[CM_SDP_MAX_INLINE_CANDS][256];
} CMSdpParsedOffer;

typedef struct {
    uint64_t session_id;
    uint64_t answer_version;
    const char *local_ufrag;
    const char *local_pwd;
    const char *local_fingerprint;
    const char *local_setup; /* "active" or "passive" */
} CMSdpAnswerParams;

/* Minimal empty answer returned for an Offer with zero m= sections (Blackmagic initial offer). */
extern const char *const CM_SDP_EMPTY_ANSWER;

/* Parse a remote Offer SDP. Returns false only on NULL input. */
bool cm_sdp_parse_offer(const char *sdp, CMSdpParsedOffer *out);

/* True when section is rejected (a=inactive or m= port 0 without a=bundle-only). */
bool cm_sdp_section_rejected(const CMSdpMediaSection *sec);

/* Build Answer matching exact m= count/order of the parsed Offer. Returns malloc'ed string (caller frees). */
char *cm_sdp_build_answer(const CMSdpParsedOffer *offer, const CMSdpAnswerParams *params);

/* Find active application / video / audio section indices (-1 if none). */
void cm_sdp_find_active(const CMSdpParsedOffer *offer,
                        int *out_app_idx, int *out_video_idx, int *out_audio_idx);

/* Base64 decode helper (ignores whitespace / invalid chars, returns decoded length or 0). */
size_t cm_sdp_base64_decode(const char *in, size_t in_len, uint8_t *out, size_t out_cap);

/* Extract H.265 sprop-vps / sprop-sps / sprop-pps (base64) from fmtp string.
 * out_* point to caller buffers; *out_*_len set to decoded size (0 if absent). */
void cm_sdp_extract_hevc_sprop(const char *fmtp,
                               uint8_t *vps, size_t vps_cap, size_t *vps_len,
                               uint8_t *sps, size_t sps_cap, size_t *sps_len,
                               uint8_t *pps, size_t pps_cap, size_t *pps_len);

/* Extract H.264 sprop-parameter-sets=<b64sps>,<b64pps>. */
void cm_sdp_extract_h264_sprop(const char *fmtp,
                               uint8_t *sps, size_t sps_cap, size_t *sps_len,
                               uint8_t *pps, size_t pps_cap, size_t *pps_len);

#ifdef __cplusplus
}
#endif

#endif /* CM_SDP_H */
