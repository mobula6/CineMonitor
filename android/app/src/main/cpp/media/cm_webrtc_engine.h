/*
 * cm_webrtc_engine.h — Receive-only C99 WebRTC engine (Android port of CMWebRTCEngine.m).
 *
 * Stack:
 *  - ICE:        libjuice 1.5.2 (POLL mode, IPv4 host candidates only via bind 0.0.0.0)
 *  - DTLS-SRTP:  mbedtls 2.28.9 LTS (RSA 2048 self-signed, X25519/P-256/P-384, MTU 1380, EXPORT_KEYS)
 *  - SRTP/SRTCP: libsrtp 2.6.0 (AES128_CM_HMAC_SHA1_80 / _32)
 *  - DataChannel: usrsctp 0.9.5.0 (AF_CONN, fixed port 5000, SCTP_MAXSEG=1000, NODELAY)
 *  - Media:      CMRTPDepacketizer.c (RFC 7798 H.265 / RFC 6184 H.264 / RFC 7587 Opus) + cm_audio.c (Opus)
 *
 * Threading: one internal event thread owns all engine state and all callbacks. Public API functions
 * are thread-safe: they post commands to the event thread and block until completion (or execute
 * inline when already on the event thread, matching -runOnMediaQueueSync semantics).
 */
#ifndef CM_WEBRTC_ENGINE_H
#define CM_WEBRTC_ENGINE_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct CMWebRtcEngine CMWebRtcEngine;

/* WebRtcState ordinal (matches Kotlin com.dsh.cinemonitor.media.WebRtcState) */
enum {
    CM_STATE_IDLE = 0,
    CM_STATE_CONNECTING = 1,
    CM_STATE_ICE_CONNECTED = 2,
    CM_STATE_DTLS_CONNECTED = 3,
    CM_STATE_READY = 4,
    CM_STATE_DISCONNECTED = 5,
    CM_STATE_FAILED = 6
};

/* Video codec ids (match Kotlin MediaVideoCodec ordinal) */
enum {
    CM_CODEC_UNKNOWN = 0,
    CM_CODEC_H264 = 1,
    CM_CODEC_HEVC = 2
};

/* Pipeline stats array layout returned by cm_engine_get_pipeline_stats / on_stats_tick (27 doubles). */
enum {
    CM_STAT_UDP_RX = 0,
    CM_STAT_SRTP_OK = 1,
    CM_STAT_SRTP_FAIL = 2,
    CM_STAT_RTP_VIDEO_RX = 3,
    CM_STAT_RTP_SEQ_GAPS = 4,
    CM_STAT_RTP_REORDERED = 5,
    CM_STAT_RTP_DUPLICATES = 6,
    CM_STAT_RTP_SEQ_WRAPS = 7,
    CM_STAT_AU_ASSEMBLED_OK = 8,
    CM_STAT_AU_DROPPED_INCOMPLETE = 9,
    CM_STAT_AU_DROPPED_WAITING_IRAP = 10,
    CM_STAT_PLI_SENT = 11,
    CM_STAT_KEYFRAME_RECOVERY_AVG_MS = 12,
    CM_STAT_KEYFRAME_RECOVERY_MAX_MS = 13,
    CM_STAT_AUDIO_FRAMES_RX = 14,
    CM_STAT_AUDIO_UNDERRUNS = 15,
    CM_STAT_AUDIO_OVERRUNS = 16,
    CM_STAT_VIDEO_FPS = 17,
    CM_STAT_VIDEO_BITRATE_KBPS = 18,
    CM_STAT_AUDIO_BITRATE_KBPS = 19,
    CM_STAT_RTT_MS = 20,
    CM_STAT_PACKET_LOSS_PERCENT = 21,
    CM_STAT_AUDIO_BUFFER_MS = 22,
    CM_STAT_ACTIVE_VIDEO_CODEC = 23,
    CM_STAT_AUDIO_OUTPUT_ACTIVE = 24,
    CM_STAT_VIDEO_WIDTH = 25,
    CM_STAT_VIDEO_HEIGHT = 26,
    CM_STAT_COUNT = 27
};

/* Diag counters array layout (17 int64) returned by cm_engine_consume_diag. */
enum {
    CM_DIAG_SSRC_CHANGES = 0,
    CM_DIAG_PAYLOAD_TYPE_CHANGES = 1,
    CM_DIAG_SEQ_RESETS = 2,
    CM_DIAG_SRTP_FAIL_COUNT = 3,
    CM_DIAG_SRTP_REPLAY_OLD_COUNT = 4,
    CM_DIAG_SDP_RENEGOTIATIONS = 5,
    CM_DIAG_DECODER_RESETS = 6,   /* filled on Kotlin side (0 from native) */
    CM_DIAG_BP_DROPS = 7,         /* filled on Kotlin side (0 from native) */
    CM_DIAG_ENGINE_PLI_SENT = 8,
    CM_DIAG_RES_CHANGES = 9,      /* filled on Kotlin side (0 from native) */
    CM_DIAG_LAST_SSRC = 10,
    CM_DIAG_LAST_SEQ = 11,
    CM_DIAG_LAST_VIDEO_PT = 12,
    CM_DIAG_MAX_PENDING = 13,     /* filled on Kotlin side (0 from native) */
    CM_DIAG_MAX_AU_BYTES = 14,
    CM_DIAG_AU_BYTES_SUM = 15,
    CM_DIAG_AU_COUNT = 16,
    CM_DIAG_COUNT = 17
};

typedef struct {
    void *user;
    void (*on_local_candidate)(void *user, const char *candidate, const char *mid, int mline);
    void (*on_dc_open)(void *user);
    void (*on_dc_data)(void *user, const uint8_t *data, size_t len);
    void (*on_dc_close)(void *user);
    void (*on_state)(void *user, int state);
    void (*on_video_config)(void *user, int codec,
                            const uint8_t *vps, size_t vps_len,
                            const uint8_t *sps, size_t sps_len,
                            const uint8_t *pps, size_t pps_len);
    /* Offer with active video section processed (preview stream reset / awaiting first clean frame). */
    void (*on_stream_reset)(void *user);
    void (*on_access_unit)(void *user, const uint8_t *data, size_t len,
                           uint64_t pts_us, bool keyframe, int codec);
    void (*on_audio_levels)(void *user, float l_peak, float r_peak, float l_rms, float r_rms,
                            bool l_clip, bool r_clip, uint64_t ts_ms);
    void (*on_audio_output_state)(void *user, bool active);
    void (*on_stats_tick)(void *user, const double *stats);
    void (*on_diag_event)(void *user, const char *message);
    /* Invoked once at end of the event thread right before it exits (JNI detach hook). */
    void (*on_thread_exit)(void *user);
} CMWebRtcCallbacks;

CMWebRtcEngine *cm_engine_create(const CMWebRtcCallbacks *cbs);
void cm_engine_destroy(CMWebRtcEngine *e);

bool cm_engine_prepare_peer(CMWebRtcEngine *e);
/* Returns malloc'ed Answer string (caller frees) or NULL on empty/invalid offer. */
char *cm_engine_handle_offer(CMWebRtcEngine *e, const char *offer_sdp, uint64_t sub_id);
void cm_engine_add_ice_candidate(CMWebRtcEngine *e, const char *candidate, const char *mid, int mline);
bool cm_engine_send_dc(CMWebRtcEngine *e, const uint8_t *data, size_t len);
void cm_engine_close_dc(CMWebRtcEngine *e);
void cm_engine_close_pc(CMWebRtcEngine *e);
void cm_engine_prepare_renegotiation(CMWebRtcEngine *e);
void cm_engine_request_keyframe(CMWebRtcEngine *e);
void cm_engine_force_wait_irap(CMWebRtcEngine *e);
void cm_engine_set_audio_muted(CMWebRtcEngine *e, bool muted);
void cm_engine_set_monitor_volume(CMWebRtcEngine *e, float volume);
int  cm_engine_is_audio_output_active(CMWebRtcEngine *e);
uint32_t cm_engine_read_audio(CMWebRtcEngine *e, float *out, uint32_t frames);
void cm_engine_get_pipeline_stats(CMWebRtcEngine *e, double out[CM_STAT_COUNT]);
void cm_engine_consume_diag(CMWebRtcEngine *e, int64_t out[CM_DIAG_COUNT]);
void cm_engine_set_debug_config(CMWebRtcEngine *e, int reorder_slots, int reorder_ms);
void cm_engine_force_wait_irap_now(CMWebRtcEngine *e);
int  cm_engine_get_state(CMWebRtcEngine *e);

/* Test-harness helpers: serialize all usrsctp API access (loopback camera peer shares the runtime). */
void cm_engine_usrsctp_lock(void);
void cm_engine_usrsctp_unlock(void);
/* Optional dispatcher for usrsctp conn_output addresses that do not belong to a CMWebRtcEngine
 * (used by the in-process loopback test peer; not used by the Android app). */
typedef int (*CMUsrsctpForeignSendFn)(void *addr, void *buffer, size_t length);
void cm_engine_set_foreign_send_cb(CMUsrsctpForeignSendFn fn);

#ifdef __cplusplus
}
#endif

#endif /* CM_WEBRTC_ENGINE_H */
