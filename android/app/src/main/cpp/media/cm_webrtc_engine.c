/*
 * cm_webrtc_engine.c — Receive-only C99 WebRTC engine for Android (port of CMWebRTCEngine.m).
 */
#include "cm_webrtc_engine.h"
#include "CMRTPDepacketizer.h"
#include "cm_audio.h"
#include "cm_sdp.h"

#include <arpa/inet.h>
#include <errno.h>
#include <juice/juice.h>
#include <mbedtls/ctr_drbg.h>
#include <mbedtls/entropy.h>
#include <mbedtls/error.h>
#include <mbedtls/pk.h>
#include <mbedtls/rsa.h>
#include <mbedtls/sha256.h>
#include <mbedtls/ssl.h>
#include <mbedtls/timing.h>
#include <mbedtls/x509_crt.h>
#include <pthread.h>
#include <srtp.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <usrsctp.h>

/* DCEP (RFC 8832) constants */
#define CM_SCTP_PPID_DCEP         50
#define CM_SCTP_PPID_STRING       51
#define CM_SCTP_PPID_BINARY       53
#define CM_DCEP_DATA_CHANNEL_ACK  0x02
#define CM_DCEP_DATA_CHANNEL_OPEN 0x03

#define CM_RING_CAP               1024
#define CM_RING_DATA              1760
#define CM_SCTP_RX_CAP            32
#define CM_SCTP_RX_DATA           8192
#define CM_DTLS_QUEUE_CAP         32
#define CM_OPUS_PLC_MAX_GAP       3

#define CM_DTLS_MTU               1380
#define CM_SCTP_PORT              5000

static uint64_t cm_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000LL);
}

/* ============================ event ring / command types ============================ */

enum {
    RING_RECV = 0,
    RING_STATE = 1,
    RING_CAND = 2
};

typedef struct {
    uint8_t kind;
    int32_t i0;
    uint16_t len;
    uint8_t data[CM_RING_DATA];
} CMRingItem;

typedef struct {
    uint32_t ppid;
    uint16_t sid;
    uint16_t len;
    uint8_t data[CM_SCTP_RX_DATA];
} CMSctpRxItem;

enum {
    CMD_NONE = 0,
    CMD_PREPARE,
    CMD_OFFER,
    CMD_ADD_CAND,
    CMD_SEND_DC,
    CMD_CLOSE_DC,
    CMD_CLOSE_PC,
    CMD_PREP_RENEG,
    CMD_REQ_KEYFRAME,
    CMD_FORCE_IRAP,
    CMD_SET_DEBUG,
    CMD_GET_STATS,
    CMD_GET_DIAG,
    CMD_DESTROY
};

typedef struct CMCommand {
    int type;
    const void *data;
    size_t len;
    int i0;
    int i1;
    uint64_t u64;
    bool sync;
    bool done;
    bool result_bool;
    char *result_str;
    double *stats_out;
    int64_t *diag_out;
    struct CMCommand *next;
} CMCommand;

typedef struct {
    uint8_t data[2048];
    size_t len;
} CMDTLSPacket;

typedef struct {
    CMDTLSPacket items[CM_DTLS_QUEUE_CAP];
    int head;
    int tail;
    int count;
} CMDTLSQueue;

struct CMWebRtcEngine {
    CMWebRtcCallbacks cb;

    /* event loop */
    pthread_t thread;
    bool thread_started;
    bool running;
    pthread_mutex_t mutex;
    pthread_cond_t cond;
    CMCommand *cmd_head;
    CMCommand *cmd_tail;
    CMRingItem *ring;
    int ring_head, ring_tail, ring_count;

    /* sctp rx (event thread only) */
    CMSctpRxItem *sctp_rx;
    int sctp_rx_head, sctp_rx_tail, sctp_rx_count;

    _Atomic int state;
    bool prepared;

    /* local identity */
    char local_fingerprint[128];
    char local_ufrag[128];
    char local_pwd[256];
    char primary_app_mid[48];
    uint64_t sdp_session_id;
    uint64_t sdp_answer_version;

    /* negotiated media */
    int video_pt;
    int audio_pt;
    uint32_t local_sender_ssrc;
    uint32_t remote_video_ssrc;
    int active_video_codec;
    uint64_t last_renegotiation_ms;
    bool renegotiation_needs_pli;

    /* depacketizers */
    CMH264Depacketizer *h264;
    CMH265Depacketizer *h265;
    CMOpusDepacketizer *opus;
    uint16_t opus_last_seq;
    bool opus_has_seq;

    /* audio */
    CMAudioEngine *audio;

    /* stats windows */
    uint64_t video_bytes_in_window;
    uint64_t audio_bytes_in_window;
    uint64_t last_stats_ms;

    /* transport counters */
    uint64_t dbg_udp_rtp_rx;
    uint64_t dbg_srtp_ok;
    uint64_t dbg_srtp_fail;
    uint32_t dbg_video_rtp_rx;
    uint32_t dbg_audio_rtp_rx;

    /* diag counters */
    uint64_t diag_ssrc_changes;
    uint64_t diag_payload_type_changes;
    uint64_t diag_seq_resets;
    uint64_t diag_srtp_fail_count;
    uint64_t diag_srtp_replay_old_count;
    uint64_t diag_sdp_renegotiations;
    uint64_t diag_engine_pli_sent;
    uint32_t diag_last_ssrc;
    int diag_last_video_pt;
    int diag_last_seq;
    uint32_t diag_max_au_bytes;
    uint64_t diag_au_bytes_sum;
    uint64_t diag_au_count;
    uint64_t diag_last_srtp_fail_log_ms;
    uint64_t diag_last_seq_reset_log_ms;

    /* DTLS / transport */
    bool dtls_connected;
    bool is_dtls_client;
    bool ssl_configured;
    bool data_channel_open;
    uint16_t signaling_stream_id;
    char signaling_label[64];

    bool mbedtls_initialized;
    juice_agent_t *juice;
    mbedtls_entropy_context entropy;
    mbedtls_ctr_drbg_context ctr_drbg;
    mbedtls_x509_crt cert;
    mbedtls_pk_context pkey;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config ssl_conf;
    mbedtls_timing_delay_context timer;
    CMDTLSQueue dtls_rx;

    uint8_t srtp_master_secret[48];
    uint8_t srtp_rand_bytes[64];
    int srtp_tls_prf_type;
    bool srtp_keys_exported;
    bool srtp_ready;
    srtp_t srtp_in;
    srtp_t srtp_out;
    uint8_t srtp_in_key[30];
    int srtp_in_profile;

    struct socket *sctp_sock;
    struct socket *sctp_listen_sock;
    bool sctp_registered;
    uint64_t last_sctp_tick_ms;
};

/* Thread-local marker: which engine's event thread are we on (enables inline execution). */
static __thread CMWebRtcEngine *tls_engine = NULL;

/* Global usrsctp runtime lock (shared by engines; enables single-process loopback tests). */
static pthread_mutex_t g_usrsctp_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_usrsctp_refs = 0;

void cm_engine_usrsctp_lock(void) { pthread_mutex_lock(&g_usrsctp_lock); }
void cm_engine_usrsctp_unlock(void) { pthread_mutex_unlock(&g_usrsctp_lock); }

/* Registry of engine instance addresses for the shared usrsctp conn_output callback. */
#define CM_MAX_ENGINES 4
static pthread_mutex_t g_engine_list_lock = PTHREAD_MUTEX_INITIALIZER;
static CMWebRtcEngine *g_engine_list[CM_MAX_ENGINES];
static CMUsrsctpForeignSendFn g_foreign_send_cb = NULL;

void cm_engine_set_foreign_send_cb(CMUsrsctpForeignSendFn fn) {
    pthread_mutex_lock(&g_engine_list_lock);
    g_foreign_send_cb = fn;
    pthread_mutex_unlock(&g_engine_list_lock);
}

static void engine_list_add(CMWebRtcEngine *e) {
    pthread_mutex_lock(&g_engine_list_lock);
    for (int i = 0; i < CM_MAX_ENGINES; i++) {
        if (!g_engine_list[i]) { g_engine_list[i] = e; break; }
    }
    pthread_mutex_unlock(&g_engine_list_lock);
}

static void engine_list_remove(CMWebRtcEngine *e) {
    pthread_mutex_lock(&g_engine_list_lock);
    for (int i = 0; i < CM_MAX_ENGINES; i++) {
        if (g_engine_list[i] == e) g_engine_list[i] = NULL;
    }
    pthread_mutex_unlock(&g_engine_list_lock);
}

static int engine_list_contains(CMWebRtcEngine *e) {
    int found = 0;
    pthread_mutex_lock(&g_engine_list_lock);
    for (int i = 0; i < CM_MAX_ENGINES; i++) {
        if (g_engine_list[i] == e) { found = 1; break; }
    }
    pthread_mutex_unlock(&g_engine_list_lock);
    return found;
}

static void diag_emit(CMWebRtcEngine *e, const char *fmt, ...) {
    if (!e || !e->cb.on_diag_event) return;
    char buf[512];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    e->cb.on_diag_event(e->cb.user, buf);
}

static void engine_set_state(CMWebRtcEngine *e, int new_state) {
    atomic_store_explicit(&e->state, new_state, memory_order_release);
    if (e->cb.on_state) e->cb.on_state(e->cb.user, new_state);
}

/* ============================ audio levels bridge ============================ */

static void engine_audio_levels_cb(void *user,
                                   float l_peak, float r_peak, float l_rms, float r_rms,
                                   bool l_clip, bool r_clip, uint64_t ts_ms) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)user;
    if (e && e->cb.on_audio_levels) {
        e->cb.on_audio_levels(e->cb.user, l_peak, r_peak, l_rms, r_rms, l_clip, r_clip, ts_ms);
    }
}

/* ============================ forward declarations ============================ */

static void step_dtls_handshake(CMWebRtcEngine *e);
static void drain_dtls_app_data(CMWebRtcEngine *e);
static void reset_inbound_srtp_for_renegotiation(CMWebRtcEngine *e);
static void handle_incoming_udp_packet(CMWebRtcEngine *e, const uint8_t *data, size_t len);
static void engine_send_pli(CMWebRtcEngine *e, uint32_t media_ssrc);
static void close_peer_connection(CMWebRtcEngine *e);
static void build_stats(CMWebRtcEngine *e, double out[CM_STAT_COUNT]);
static void drain_sctp_rx(CMWebRtcEngine *e);
static void free_ssl_contexts(CMWebRtcEngine *e);

/* ============================ depacketizer callbacks ============================ */

static void cm_on_h264_param_sets(void *ctx,
                                  const uint8_t *sps, size_t sps_len,
                                  const uint8_t *pps, size_t pps_len) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    if (e && e->cb.on_video_config) {
        e->cb.on_video_config(e->cb.user, CM_CODEC_H264, NULL, 0, sps, sps_len, pps, pps_len);
    }
}

static void cm_on_h264_frame(void *ctx,
                             const uint8_t *avcc_data, size_t avcc_len,
                             uint32_t rtp_timestamp, bool is_keyframe) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    if (!e) return;
    uint64_t pts_us = ((uint64_t)rtp_timestamp * 1000000ULL) / 90000ULL;
    if (e->cb.on_access_unit) {
        e->cb.on_access_unit(e->cb.user, avcc_data, avcc_len, pts_us, is_keyframe, CM_CODEC_H264);
    }
}

static void cm_on_h265_frame(void *ctx,
                             const uint8_t *annexb_data, size_t annexb_len,
                             uint32_t rtp_timestamp, bool is_keyframe) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    if (!e) return;
    e->diag_au_count++;
    e->diag_au_bytes_sum += (uint64_t)annexb_len;
    if ((uint32_t)annexb_len > e->diag_max_au_bytes) e->diag_max_au_bytes = (uint32_t)annexb_len;
    uint64_t pts_us = ((uint64_t)rtp_timestamp * 1000000ULL) / 90000ULL;
    if (e->cb.on_access_unit) {
        e->cb.on_access_unit(e->cb.user, annexb_data, annexb_len, pts_us, is_keyframe, CM_CODEC_HEVC);
    }
}

static void cm_on_request_pli(void *ctx, uint32_t media_ssrc) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    if (!e) return;
    engine_send_pli(e, media_ssrc);
}

static void cm_on_opus_packet(void *ctx,
                              const uint8_t *opus_data, size_t opus_len,
                              uint32_t rtp_timestamp, uint16_t seq) {
    (void)rtp_timestamp;
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    if (!e || !e->audio) return;
    if (e->opus_has_seq) {
        int16_t delta = (int16_t)(seq - e->opus_last_seq);
        if (delta >= 2 && delta <= (CM_OPUS_PLC_MAX_GAP + 1)) {
            for (int i = 0; i < delta - 1; i++) {
                cm_audio_push_opus(e->audio, NULL, 0);
            }
        }
    }
    e->opus_has_seq = true;
    e->opus_last_seq = seq;
    cm_audio_push_opus(e->audio, opus_data, opus_len);
}

/* ============================ DTLS (mbedtls) callbacks ============================ */

static int dtls_queue_push(CMDTLSQueue *q, const uint8_t *data, size_t len) {
    if (q->count >= CM_DTLS_QUEUE_CAP || len > sizeof(q->items[0].data)) return 0;
    memcpy(q->items[q->tail].data, data, len);
    q->items[q->tail].len = len;
    q->tail = (q->tail + 1) % CM_DTLS_QUEUE_CAP;
    q->count++;
    return 1;
}

static int dtls_queue_pop(CMDTLSQueue *q, uint8_t *out, size_t max_len) {
    if (q->count == 0) return MBEDTLS_ERR_SSL_WANT_READ;
    CMDTLSPacket *pkt = &q->items[q->head];
    size_t n = (pkt->len < max_len) ? pkt->len : max_len;
    memcpy(out, pkt->data, n);
    q->head = (q->head + 1) % CM_DTLS_QUEUE_CAP;
    q->count--;
    return (int)n;
}

static int cm_mbedtls_bio_send(void *ctx, const unsigned char *buf, size_t len) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    if (!e->juice) return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
    int rc = juice_send(e->juice, (const char *)buf, len);
    return (rc == 0) ? (int)len : MBEDTLS_ERR_SSL_WANT_WRITE;
}

static int cm_mbedtls_bio_recv(void *ctx, unsigned char *buf, size_t len) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)ctx;
    return dtls_queue_pop(&e->dtls_rx, buf, len);
}

/* Exact mbedtls 2.28.9 mbedtls_ssl_export_keys_ext_t signature */
static int cm_mbedtls_export_keys_ext_cb(void *p_expkey,
                                         const unsigned char *ms,
                                         const unsigned char *kb,
                                         size_t maclen,
                                         size_t keylen,
                                         size_t ivlen,
                                         const unsigned char client_random[32],
                                         const unsigned char server_random[32],
                                         mbedtls_tls_prf_types tls_prf_type) {
    (void)kb;
    (void)maclen;
    (void)keylen;
    (void)ivlen;
    CMWebRtcEngine *e = (CMWebRtcEngine *)p_expkey;
    memcpy(e->srtp_master_secret, ms, 48);
    memcpy(e->srtp_rand_bytes, client_random, 32);
    memcpy(e->srtp_rand_bytes + 32, server_random, 32);
    e->srtp_tls_prf_type = (int)tls_prf_type;
    e->srtp_keys_exported = true;
    return 0;
}

/* ============================ usrsctp callbacks ============================ */

static int cm_usrsctp_send_cb(void *addr, void *buffer, size_t length, uint8_t tos, uint8_t set_df) {
    (void)tos;
    (void)set_df;
    CMWebRtcEngine *e = (CMWebRtcEngine *)addr;
    if (!e || !engine_list_contains(e)) {
        CMUsrsctpForeignSendFn fn = NULL;
        pthread_mutex_lock(&g_engine_list_lock);
        fn = g_foreign_send_cb;
        pthread_mutex_unlock(&g_engine_list_lock);
        if (fn) return fn(addr, buffer, length);
        return 0;
    }
    if (!e->dtls_connected) return 0;
    int ret = mbedtls_ssl_write(&e->ssl, (const unsigned char *)buffer, length);
    if (ret < 0) {
        diag_emit(e, "[DIAG_EVT] mbedtls_ssl_write_failed ret=-0x%04x len=%zu", -ret, length);
        return -1;
    }
    return 0;
}

static void sctp_rx_push(CMWebRtcEngine *e, uint32_t ppid, uint16_t sid,
                         const uint8_t *data, size_t datalen) {
    if (e->sctp_rx_count >= CM_SCTP_RX_CAP) return;
    if (datalen > CM_SCTP_RX_DATA) return;
    CMSctpRxItem *it = &e->sctp_rx[e->sctp_rx_tail];
    it->ppid = ppid;
    it->sid = sid;
    it->len = (uint16_t)datalen;
    if (datalen > 0) memcpy(it->data, data, datalen);
    e->sctp_rx_tail = (e->sctp_rx_tail + 1) % CM_SCTP_RX_CAP;
    e->sctp_rx_count++;
}

static int cm_usrsctp_recv_cb(struct socket *sock,
                              union sctp_sockstore addr,
                              void *data,
                              size_t datalen,
                              struct sctp_rcvinfo rcv,
                              int flags,
                              void *ulp_info) {
    (void)sock;
    (void)addr;
    CMWebRtcEngine *e = (CMWebRtcEngine *)ulp_info;
    if (!data || datalen == 0 || !e) {
        free(data);
        return 1;
    }
    if (flags & MSG_NOTIFICATION) {
        free(data);
        return 1;
    }
    uint32_t ppid = ntohl(rcv.rcv_ppid);
    uint16_t stream_id = rcv.rcv_sid;
    sctp_rx_push(e, ppid, stream_id, (const uint8_t *)data, datalen);
    free(data);
    return 1;
}

/* ============================ libjuice (POLL thread) callbacks ============================ */

static void ring_push(CMWebRtcEngine *e, uint8_t kind, int32_t i0, const uint8_t *data, size_t len) {
    if (!e || !e->ring) return;
    if (len > CM_RING_DATA) return;
    pthread_mutex_lock(&e->mutex);
    if (e->ring_count >= CM_RING_CAP || !e->running) {
        pthread_mutex_unlock(&e->mutex);
        return;
    }
    CMRingItem *it = &e->ring[e->ring_tail];
    it->kind = kind;
    it->i0 = i0;
    it->len = (uint16_t)len;
    if (len > 0 && data) memcpy(it->data, data, len);
    e->ring_tail = (e->ring_tail + 1) % CM_RING_CAP;
    e->ring_count++;
    pthread_cond_signal(&e->cond);
    pthread_mutex_unlock(&e->mutex);
}

static void cm_juice_state_cb(juice_agent_t *agent, juice_state_t state, void *user_ptr) {
    (void)agent;
    CMWebRtcEngine *e = (CMWebRtcEngine *)user_ptr;
    ring_push(e, RING_STATE, (int32_t)state, NULL, 0);
}

static void cm_juice_candidate_cb(juice_agent_t *agent, const char *sdp, void *user_ptr) {
    (void)agent;
    CMWebRtcEngine *e = (CMWebRtcEngine *)user_ptr;
    if (!e || !sdp || !sdp[0]) return;
    ring_push(e, RING_CAND, 0, (const uint8_t *)sdp, strlen(sdp));
}

static void cm_juice_recv_cb(juice_agent_t *agent, const char *data, size_t size, void *user_ptr) {
    (void)agent;
    if (!data || size == 0) return;
    CMWebRtcEngine *e = (CMWebRtcEngine *)user_ptr;
    ring_push(e, RING_RECV, 0, (const uint8_t *)data, size);
}

/* ============================ SDP helpers ============================ */

static void append_hex_fingerprint(const unsigned char hash[32], char out[128]) {
    static const char hex[] = "0123456789ABCDEF";
    size_t pos = 0;
    for (int i = 0; i < 32; i++) {
        if (i > 0) out[pos++] = ':';
        out[pos++] = hex[(hash[i] >> 4) & 0x0F];
        out[pos++] = hex[hash[i] & 0x0F];
    }
    out[pos] = '\0';
}

/* ============================ DTLS / SRTP / SCTP setup ============================ */

static int setup_self_signed_rsa_cert(CMWebRtcEngine *e) {
    mbedtls_entropy_init(&e->entropy);
    mbedtls_ctr_drbg_init(&e->ctr_drbg);
    mbedtls_x509_crt_init(&e->cert);
    mbedtls_pk_init(&e->pkey);
    mbedtls_ssl_init(&e->ssl);
    mbedtls_ssl_config_init(&e->ssl_conf);
    e->mbedtls_initialized = true;

    const char *pers = "cinemonitor_dtls";
    int ret = mbedtls_ctr_drbg_seed(&e->ctr_drbg, mbedtls_entropy_func, &e->entropy,
                                    (const unsigned char *)pers, strlen(pers));
    if (ret != 0) return ret;

    ret = mbedtls_pk_setup(&e->pkey, mbedtls_pk_info_from_type(MBEDTLS_PK_RSA));
    if (ret != 0) return ret;
    ret = mbedtls_rsa_gen_key(mbedtls_pk_rsa(e->pkey), mbedtls_ctr_drbg_random, &e->ctr_drbg, 2048, 65537);
    if (ret != 0) return ret;

    mbedtls_x509write_cert crt;
    mbedtls_x509write_crt_init(&crt);
    mbedtls_x509write_crt_set_version(&crt, MBEDTLS_X509_CRT_VERSION_3);
    mbedtls_x509write_crt_set_md_alg(&crt, MBEDTLS_MD_SHA256);
    mbedtls_x509write_crt_set_subject_key(&crt, &e->pkey);
    mbedtls_x509write_crt_set_issuer_key(&crt, &e->pkey);
    mbedtls_x509write_crt_set_subject_name(&crt, "CN=CineMonitor");
    mbedtls_x509write_crt_set_issuer_name(&crt, "CN=CineMonitor");
    mbedtls_mpi serial;
    mbedtls_mpi_init(&serial);
    mbedtls_mpi_read_string(&serial, 10, "1");
    mbedtls_x509write_crt_set_serial(&crt, &serial);
    mbedtls_x509write_crt_set_validity(&crt, "20200101000000", "20351231235959");

    unsigned char der_buf[2048];
    int der_len = mbedtls_x509write_crt_der(&crt, der_buf, sizeof(der_buf),
                                            mbedtls_ctr_drbg_random, &e->ctr_drbg);
    mbedtls_mpi_free(&serial);
    mbedtls_x509write_crt_free(&crt);
    if (der_len <= 0) return der_len ? der_len : -1;

    const unsigned char *der_start = der_buf + sizeof(der_buf) - (size_t)der_len;
    ret = mbedtls_x509_crt_parse_der(&e->cert, der_start, (size_t)der_len);
    if (ret != 0) return ret;

    unsigned char hash[32];
    mbedtls_sha256_ret(der_start, (size_t)der_len, hash, 0);
    append_hex_fingerprint(hash, e->local_fingerprint);
    return 0;
}

static void free_ssl_contexts(CMWebRtcEngine *e) {
    if (!e->mbedtls_initialized) return;
    mbedtls_ssl_free(&e->ssl);
    mbedtls_ssl_config_free(&e->ssl_conf);
    mbedtls_x509_crt_free(&e->cert);
    mbedtls_pk_free(&e->pkey);
    mbedtls_ctr_drbg_free(&e->ctr_drbg);
    mbedtls_entropy_free(&e->entropy);
    e->mbedtls_initialized = false;
    e->ssl_configured = false;
}

static void configure_dtls_session(CMWebRtcEngine *e, bool is_client) {
    int endpoint = is_client ? MBEDTLS_SSL_IS_CLIENT : MBEDTLS_SSL_IS_SERVER;
    mbedtls_ssl_config_defaults(&e->ssl_conf, endpoint,
                                MBEDTLS_SSL_TRANSPORT_DATAGRAM,
                                MBEDTLS_SSL_PRESET_DEFAULT);
    mbedtls_ssl_conf_authmode(&e->ssl_conf, MBEDTLS_SSL_VERIFY_OPTIONAL);
    mbedtls_ssl_conf_rng(&e->ssl_conf, mbedtls_ctr_drbg_random, &e->ctr_drbg);
    mbedtls_ssl_conf_own_cert(&e->ssl_conf, &e->cert, &e->pkey);
    mbedtls_ssl_conf_dtls_cookies(&e->ssl_conf, NULL, NULL, NULL); /* no HelloVerify cookie (DTLS-SRTP) */

    static const mbedtls_ecp_group_id curves[] = {
        MBEDTLS_ECP_DP_CURVE25519,
        MBEDTLS_ECP_DP_SECP256R1,
        MBEDTLS_ECP_DP_SECP384R1,
        MBEDTLS_ECP_DP_NONE
    };
    mbedtls_ssl_conf_curves(&e->ssl_conf, curves);

    static const mbedtls_ssl_srtp_profile srtp_profiles[] = {
        MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_80,
        MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32,
        MBEDTLS_TLS_SRTP_UNSET
    };
    mbedtls_ssl_conf_dtls_srtp_protection_profiles(&e->ssl_conf, srtp_profiles);
    mbedtls_ssl_conf_export_keys_ext_cb(&e->ssl_conf, cm_mbedtls_export_keys_ext_cb, e);

    mbedtls_ssl_setup(&e->ssl, &e->ssl_conf);
    mbedtls_ssl_set_mtu(&e->ssl, CM_DTLS_MTU);
    mbedtls_ssl_set_bio(&e->ssl, e, cm_mbedtls_bio_send, cm_mbedtls_bio_recv, NULL);
    mbedtls_ssl_set_timer_cb(&e->ssl, &e->timer, mbedtls_timing_set_delay, mbedtls_timing_get_delay);
    e->ssl_configured = true;
}

static void init_srtp_from_dtls(CMWebRtcEngine *e) {
    if (!e->srtp_keys_exported || e->srtp_ready) return;

    mbedtls_dtls_srtp_info srtp_info;
    memset(&srtp_info, 0, sizeof(srtp_info));
    mbedtls_ssl_get_dtls_srtp_negotiation_result(&e->ssl, &srtp_info);

    uint8_t key_mat[60] = {0};
    int ret = mbedtls_ssl_tls_prf((mbedtls_tls_prf_types)e->srtp_tls_prf_type,
                                  e->srtp_master_secret, sizeof(e->srtp_master_secret),
                                  "EXTRACTOR-dtls_srtp",
                                  e->srtp_rand_bytes, sizeof(e->srtp_rand_bytes),
                                  key_mat, sizeof(key_mat));
    if (ret != 0) return;

    uint8_t client_key[30], server_key[30];
    memcpy(client_key, key_mat, 16);
    memcpy(client_key + 16, key_mat + 32, 14);
    memcpy(server_key, key_mat + 16, 16);
    memcpy(server_key + 16, key_mat + 46, 14);

    srtp_policy_t in_pol, out_pol;
    memset(&in_pol, 0, sizeof(in_pol));
    memset(&out_pol, 0, sizeof(out_pol));
    if (srtp_info.chosen_dtls_srtp_profile == MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32) {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32(&in_pol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&in_pol.rtcp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32(&out_pol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&out_pol.rtcp);
    } else {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&in_pol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&in_pol.rtcp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&out_pol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&out_pol.rtcp);
    }
    in_pol.ssrc.type = ssrc_any_inbound;
    in_pol.key = e->is_dtls_client ? server_key : client_key;
    memcpy(e->srtp_in_key, in_pol.key, 30);
    e->srtp_in_profile = (int)srtp_info.chosen_dtls_srtp_profile;

    out_pol.ssrc.type = ssrc_any_outbound;
    out_pol.key = e->is_dtls_client ? client_key : server_key;

    if (srtp_create(&e->srtp_in, &in_pol) == srtp_err_status_ok &&
        srtp_create(&e->srtp_out, &out_pol) == srtp_err_status_ok) {
        e->srtp_ready = true;
    }
}

static void reset_inbound_srtp_for_renegotiation(CMWebRtcEngine *e) {
    if (!e->srtp_ready) return;
    srtp_policy_t in_pol;
    memset(&in_pol, 0, sizeof(in_pol));
    if (e->srtp_in_profile == MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32) {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32(&in_pol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&in_pol.rtcp);
    } else {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&in_pol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&in_pol.rtcp);
    }
    in_pol.ssrc.type = ssrc_any_inbound;
    in_pol.key = e->srtp_in_key;

    srtp_t fresh = NULL;
    if (srtp_create(&fresh, &in_pol) == srtp_err_status_ok && fresh) {
        if (e->srtp_in) srtp_dealloc(e->srtp_in);
        e->srtp_in = fresh;
    }
}

static void init_sctp_over_dtls(CMWebRtcEngine *e) {
    if (e->sctp_sock) return;
    pthread_mutex_lock(&g_usrsctp_lock);
    usrsctp_register_address(e);
    e->sctp_registered = true;

    e->sctp_sock = usrsctp_socket(AF_CONN, SOCK_STREAM, IPPROTO_SCTP,
                                  cm_usrsctp_recv_cb, NULL, 0, e);
    if (e->sctp_sock) {
        usrsctp_set_non_blocking(e->sctp_sock, 1);

        /* Cap SCTP segment size to 1000 B so large DataChannel messages fragment cleanly
         * below the 1380 B DTLS MTU. */
        struct sctp_assoc_value maxseg;
        memset(&maxseg, 0, sizeof(maxseg));
        maxseg.assoc_id = SCTP_FUTURE_ASSOC;
        maxseg.assoc_value = 1000;
        usrsctp_setsockopt(e->sctp_sock, IPPROTO_SCTP, SCTP_MAXSEG, &maxseg, sizeof(maxseg));

        uint32_t nodelay = 1;
        usrsctp_setsockopt(e->sctp_sock, IPPROTO_SCTP, SCTP_NODELAY, &nodelay, sizeof(nodelay));

        struct sockaddr_conn sconn;
        memset(&sconn, 0, sizeof(sconn));
        sconn.sconn_family = AF_CONN;
        sconn.sconn_port = htons(CM_SCTP_PORT);
        sconn.sconn_addr = e;
        int brc = usrsctp_bind(e->sctp_sock, (struct sockaddr *)&sconn, sizeof(sconn));
        diag_emit(e, "[DIAG_EVT] sctp_bind rc=%d client=%d", brc, e->is_dtls_client ? 1 : 0);

        if (e->is_dtls_client) {
            int crc = usrsctp_connect(e->sctp_sock, (struct sockaddr *)&sconn, sizeof(sconn));
            diag_emit(e, "[DIAG_EVT] sctp_connect rc=%d errno=%d", crc, errno);
        } else {
            /* One-to-one style: data is delivered on the socket returned by usrsctp_accept(). */
            usrsctp_listen(e->sctp_sock, 1);
            e->sctp_listen_sock = e->sctp_sock;
        }
    }
    pthread_mutex_unlock(&g_usrsctp_lock);
}

static void drain_dtls_app_data(CMWebRtcEngine *e) {
    uint8_t plain[4096];
    for (int iter = 0; iter < 16; iter++) {
        int n = mbedtls_ssl_read(&e->ssl, plain, sizeof(plain));
        if (n > 0) {
            if (e->sctp_sock) {
                pthread_mutex_lock(&g_usrsctp_lock);
                usrsctp_conninput(e, plain, (size_t)n, 0);
                pthread_mutex_unlock(&g_usrsctp_lock);
            }
        } else {
            break;
        }
    }
}

static void step_dtls_handshake(CMWebRtcEngine *e) {
    if (!e->ssl_configured) return;
    int ret = mbedtls_ssl_handshake(&e->ssl);
    if (ret == 0) {
        e->dtls_connected = true;
        engine_set_state(e, CM_STATE_DTLS_CONNECTED);
        init_srtp_from_dtls(e);
        init_sctp_over_dtls(e);
        /* Application data (e.g. SCTP INIT) may already be queued behind the final handshake flight. */
        drain_dtls_app_data(e);
    } else if (ret != MBEDTLS_ERR_SSL_WANT_READ && ret != MBEDTLS_ERR_SSL_WANT_WRITE) {
        diag_emit(e, "[DIAG_EVT] dtls_handshake_failed ret=-0x%04x", -ret);
        engine_set_state(e, CM_STATE_FAILED);
    }
}

/* ============================ PLI ============================ */

static void engine_send_pli(CMWebRtcEngine *e, uint32_t media_ssrc) {
    e->diag_engine_pli_sent++;
    if (!e->srtp_ready || !e->srtp_out || !e->juice) return;
    uint8_t rtcp_buf[64];
    size_t len_sz = cm_rtcp_build_pli(rtcp_buf, sizeof(rtcp_buf), e->local_sender_ssrc, media_ssrc);
    int len = (int)len_sz;
    if (len > 0 && srtp_protect_rtcp(e->srtp_out, rtcp_buf, &len) == srtp_err_status_ok) {
        juice_send(e->juice, (const char *)rtcp_buf, (size_t)len);
    }
}

/* ============================ SCTP RX drain (DCEP + DataChannel) ============================ */

static void drain_sctp_rx(CMWebRtcEngine *e) {
    while (e->sctp_rx_count > 0) {
        CMSctpRxItem item = e->sctp_rx[e->sctp_rx_head];
        e->sctp_rx_head = (e->sctp_rx_head + 1) % CM_SCTP_RX_CAP;
        e->sctp_rx_count--;

        if (item.ppid == CM_SCTP_PPID_DCEP && item.len >= 1) {
            const uint8_t *bytes = item.data;
            if (bytes[0] == CM_DCEP_DATA_CHANNEL_OPEN && item.len >= 12) {
                uint16_t label_len = (uint16_t)((bytes[8] << 8) | bytes[9]);
                char label[64];
                strcpy(label, "signaling-channel");
                if (12u + label_len <= item.len && label_len > 0 && label_len < sizeof(label)) {
                    memcpy(label, bytes + 12, label_len);
                    label[label_len] = '\0';
                }
                e->signaling_stream_id = item.sid;
                strncpy(e->signaling_label, label, sizeof(e->signaling_label) - 1);
                e->signaling_label[sizeof(e->signaling_label) - 1] = '\0';

                uint8_t ack = CM_DCEP_DATA_CHANNEL_ACK;
                struct sctp_sndinfo snd;
                memset(&snd, 0, sizeof(snd));
                snd.snd_sid = item.sid;
                snd.snd_ppid = htonl(CM_SCTP_PPID_DCEP);
                pthread_mutex_lock(&g_usrsctp_lock);
                if (e->sctp_sock) {
                    usrsctp_sendv(e->sctp_sock, &ack, 1, NULL, 0,
                                  &snd, sizeof(snd), SCTP_SENDV_SNDINFO, 0);
                }
                pthread_mutex_unlock(&g_usrsctp_lock);

                e->data_channel_open = true;
                engine_set_state(e, CM_STATE_READY);
                if (e->cb.on_dc_open) e->cb.on_dc_open(e->cb.user);
            }
        } else if (item.ppid == CM_SCTP_PPID_BINARY || item.ppid == CM_SCTP_PPID_STRING) {
            if (e->cb.on_dc_data) e->cb.on_dc_data(e->cb.user, item.data, item.len);
        }
    }
}

/* ============================ UDP demux / SRTP / RTP ============================ */

static void handle_incoming_udp_packet(CMWebRtcEngine *e, const uint8_t *data, size_t len) {
    if (len < 1) return;
    uint8_t b0 = data[0];

    /* RFC 7983 demultiplexing: [20..63] -> DTLS, [128..191] -> RTP/RTCP */
    if (b0 >= 20 && b0 <= 63) {
        dtls_queue_push(&e->dtls_rx, data, len);
        if (!e->dtls_connected) {
            if (e->ssl_configured) step_dtls_handshake(e);
        } else {
            drain_dtls_app_data(e);
        }
        return;
    }

    if (b0 >= 128 && b0 <= 191 && len >= 12) {
        e->dbg_udp_rtp_rx++;
        if (!e->srtp_ready || !e->srtp_in) return;
        if (len > 2048) return;

        uint8_t buf[2048];
        memcpy(buf, data, len);
        int pkt_len = (int)len;

        /* RFC 5761: RTCP packet types are 192..223 in byte 1 (do not mask marker bit) */
        if (buf[1] >= 192 && buf[1] <= 223) {
            srtp_unprotect_rtcp(e->srtp_in, buf, &pkt_len);
            return;
        }

        srtp_err_status_t srtp_err = srtp_unprotect(e->srtp_in, buf, &pkt_len);
        if (srtp_err == srtp_err_status_replay_old &&
            e->last_renegotiation_ms > 0 &&
            cm_now_ms() <= e->last_renegotiation_ms + 3000) {
            reset_inbound_srtp_for_renegotiation(e);
            memcpy(buf, data, len);
            pkt_len = (int)len;
            srtp_err = srtp_unprotect(e->srtp_in, buf, &pkt_len);
        }
        if (srtp_err != srtp_err_status_ok || pkt_len < 12) {
            e->dbg_srtp_fail++;
            e->diag_srtp_fail_count++;
            if (srtp_err == srtp_err_status_replay_old) e->diag_srtp_replay_old_count++;
            uint64_t now_ms = cm_now_ms();
            if (now_ms >= e->diag_last_srtp_fail_log_ms + 1000) {
                e->diag_last_srtp_fail_log_ms = now_ms;
                diag_emit(e, "[DIAG_EVT] srtp_fail err=%d len=%zu", (int)srtp_err, len);
            }
            return;
        }
        e->dbg_srtp_ok++;

        CMRTPHeader hdr;
        if (!cm_rtp_parse_header(buf, (size_t)pkt_len, &hdr)) return;

        if (hdr.payload_type == e->video_pt) {
            e->dbg_video_rtp_rx++;
            bool ssrc_changed = (e->remote_video_ssrc != 0 && e->remote_video_ssrc != hdr.ssrc);
            if (ssrc_changed) {
                e->diag_ssrc_changes++;
                diag_emit(e, "[DIAG_EVT] ssrc_change old=%u new=%u seq=%u pt=%d",
                          e->remote_video_ssrc, hdr.ssrc, hdr.seq, hdr.payload_type);
            }
            if (e->diag_last_video_pt >= 0 && hdr.payload_type != e->diag_last_video_pt) {
                e->diag_payload_type_changes++;
                diag_emit(e, "[DIAG_EVT] payload_type_change old=%d new=%d",
                          e->diag_last_video_pt, hdr.payload_type);
            }
            e->diag_last_video_pt = hdr.payload_type;
            if (!ssrc_changed && e->diag_last_ssrc == hdr.ssrc && e->diag_last_seq >= 0) {
                int32_t seq_delta = (int32_t)hdr.seq - (int32_t)e->diag_last_seq;
                if (seq_delta < -256 || seq_delta > 1024) {
                    e->diag_seq_resets++;
                    uint64_t now_ms = cm_now_ms();
                    if (now_ms >= e->diag_last_seq_reset_log_ms + 1000) {
                        e->diag_last_seq_reset_log_ms = now_ms;
                        diag_emit(e, "[DIAG_EVT] seq_jump ssrc=%u prevSeq=%d seq=%u delta=%d",
                                  hdr.ssrc, e->diag_last_seq, hdr.seq, seq_delta);
                    }
                }
            }
            e->diag_last_ssrc = hdr.ssrc;
            e->diag_last_seq = hdr.seq;
            e->remote_video_ssrc = hdr.ssrc;
            if (e->renegotiation_needs_pli || ssrc_changed) {
                e->renegotiation_needs_pli = false;
                engine_send_pli(e, hdr.ssrc);
            }
            e->video_bytes_in_window += (uint64_t)pkt_len;
            uint64_t now_ms = cm_now_ms();
            if (e->active_video_codec == CM_CODEC_HEVC) {
                cm_h265_depack_push_rtp(e->h265, buf, (size_t)pkt_len, now_ms);
            } else if (e->active_video_codec == CM_CODEC_H264) {
                cm_h264_depack_push_rtp(e->h264, buf, (size_t)pkt_len, now_ms);
            }
        } else if (hdr.payload_type == e->audio_pt) {
            e->dbg_audio_rtp_rx++;
            e->audio_bytes_in_window += (uint64_t)pkt_len;
            cm_opus_depack_push_rtp(e->opus, buf, (size_t)pkt_len);
        }
    }
}

static void handle_ring_item(CMWebRtcEngine *e, const CMRingItem *it) {
    switch (it->kind) {
        case RING_STATE: {
            int st = it->i0;
            if (st == JUICE_STATE_CONNECTED || st == JUICE_STATE_COMPLETED) {
                if (atomic_load_explicit(&e->state, memory_order_relaxed) < CM_STATE_ICE_CONNECTED) {
                    engine_set_state(e, CM_STATE_ICE_CONNECTED);
                }
                if (!e->dtls_connected && e->ssl_configured) {
                    step_dtls_handshake(e);
                }
            } else if (st == JUICE_STATE_DISCONNECTED || st == JUICE_STATE_FAILED) {
                engine_set_state(e, st == JUICE_STATE_FAILED ? CM_STATE_FAILED : CM_STATE_DISCONNECTED);
            }
            break;
        }
        case RING_CAND: {
            char cand[CM_RING_DATA + 1];
            memcpy(cand, it->data, it->len);
            cand[it->len] = '\0';
            if (e->cb.on_local_candidate) {
                e->cb.on_local_candidate(e->cb.user, cand, e->primary_app_mid, 0);
            }
            break;
        }
        case RING_RECV:
            handle_incoming_udp_packet(e, it->data, it->len);
            break;
        default:
            break;
    }
}

/* ============================ stats / diag ============================ */

static void build_stats(CMWebRtcEngine *e, double out[CM_STAT_COUNT]) {
    memset(out, 0, sizeof(double) * CM_STAT_COUNT);
    CMDepackDetailedStats dstat;
    memset(&dstat, 0, sizeof(dstat));
    if (e->active_video_codec == CM_CODEC_HEVC && e->h265) {
        cm_h265_depack_get_detailed_stats(e->h265, &dstat);
    } else if (e->h264) {
        uint32_t pkts_rx = 0, pkts_lost = 0, dropped = 0, plis = 0;
        cm_h264_depack_get_stats(e->h264, &pkts_rx, &pkts_lost, &dropped, &plis);
        dstat.rtp_packets_rx = pkts_rx;
        dstat.rtp_seq_gaps = pkts_lost;
        dstat.au_dropped_incomplete = dropped;
        dstat.pli_requests = plis;
    }

    uint64_t now = cm_now_ms();
    double dt_sec = (now > e->last_stats_ms) ? (double)(now - e->last_stats_ms) / 1000.0 : 1.0;
    if (dt_sec < 0.1) dt_sec = 1.0;

    out[CM_STAT_UDP_RX] = (double)e->dbg_udp_rtp_rx;
    out[CM_STAT_SRTP_OK] = (double)e->dbg_srtp_ok;
    out[CM_STAT_SRTP_FAIL] = (double)e->dbg_srtp_fail;
    out[CM_STAT_RTP_VIDEO_RX] = (double)e->dbg_video_rtp_rx;
    out[CM_STAT_RTP_SEQ_GAPS] = (double)dstat.rtp_seq_gaps;
    out[CM_STAT_RTP_REORDERED] = (double)dstat.rtp_reordered;
    out[CM_STAT_RTP_DUPLICATES] = (double)dstat.rtp_duplicates;
    out[CM_STAT_RTP_SEQ_WRAPS] = (double)dstat.rtp_seq_wraps;
    out[CM_STAT_AU_ASSEMBLED_OK] = (double)dstat.au_assembled_ok;
    out[CM_STAT_AU_DROPPED_INCOMPLETE] = (double)dstat.au_dropped_incomplete;
    out[CM_STAT_AU_DROPPED_WAITING_IRAP] = (double)dstat.au_dropped_waiting_irap;
    out[CM_STAT_PLI_SENT] = (double)dstat.pli_requests;
    out[CM_STAT_KEYFRAME_RECOVERY_AVG_MS] = dstat.keyframe_recovery_avg_ms;
    out[CM_STAT_KEYFRAME_RECOVERY_MAX_MS] = dstat.keyframe_recovery_max_ms;
    out[CM_STAT_AUDIO_FRAMES_RX] = (double)cm_audio_frames_rx(e->audio);
    out[CM_STAT_AUDIO_UNDERRUNS] = (double)cm_audio_underruns(e->audio);
    out[CM_STAT_AUDIO_OVERRUNS] = (double)cm_audio_overruns(e->audio);
    out[CM_STAT_VIDEO_FPS] = 0.0; /* filled by Kotlin decoder */
    out[CM_STAT_VIDEO_BITRATE_KBPS] = ((double)e->video_bytes_in_window * 8.0) / (dt_sec * 1000.0);
    out[CM_STAT_AUDIO_BITRATE_KBPS] = ((double)e->audio_bytes_in_window * 8.0) / (dt_sec * 1000.0);
    out[CM_STAT_RTT_MS] = 0.0;
    out[CM_STAT_PACKET_LOSS_PERCENT] = (dstat.rtp_packets_rx + dstat.rtp_seq_gaps > 0)
        ? (100.0 * (double)dstat.rtp_seq_gaps / (double)(dstat.rtp_packets_rx + dstat.rtp_seq_gaps))
        : 0.0;
    out[CM_STAT_AUDIO_BUFFER_MS] = (double)cm_audio_buffer_ms(e->audio);
    out[CM_STAT_ACTIVE_VIDEO_CODEC] = (double)e->active_video_codec;
    out[CM_STAT_AUDIO_OUTPUT_ACTIVE] = (double)cm_audio_is_output_active(e->audio);
    out[CM_STAT_VIDEO_WIDTH] = 0.0;
    out[CM_STAT_VIDEO_HEIGHT] = 0.0;
}

static void consume_diag(CMWebRtcEngine *e, int64_t out[CM_DIAG_COUNT]) {
    memset(out, 0, sizeof(int64_t) * CM_DIAG_COUNT);
    out[CM_DIAG_SSRC_CHANGES] = (int64_t)e->diag_ssrc_changes;
    out[CM_DIAG_PAYLOAD_TYPE_CHANGES] = (int64_t)e->diag_payload_type_changes;
    out[CM_DIAG_SEQ_RESETS] = (int64_t)e->diag_seq_resets;
    out[CM_DIAG_SRTP_FAIL_COUNT] = (int64_t)e->diag_srtp_fail_count;
    out[CM_DIAG_SRTP_REPLAY_OLD_COUNT] = (int64_t)e->diag_srtp_replay_old_count;
    out[CM_DIAG_SDP_RENEGOTIATIONS] = (int64_t)e->diag_sdp_renegotiations;
    out[CM_DIAG_ENGINE_PLI_SENT] = (int64_t)e->diag_engine_pli_sent;
    out[CM_DIAG_LAST_SSRC] = (int64_t)e->diag_last_ssrc;
    out[CM_DIAG_LAST_SEQ] = (int64_t)e->diag_last_seq;
    out[CM_DIAG_LAST_VIDEO_PT] = (int64_t)e->diag_last_video_pt;
    out[CM_DIAG_MAX_AU_BYTES] = (int64_t)e->diag_max_au_bytes;
    out[CM_DIAG_AU_BYTES_SUM] = (int64_t)e->diag_au_bytes_sum;
    out[CM_DIAG_AU_COUNT] = (int64_t)e->diag_au_count;

    e->diag_ssrc_changes = 0;
    e->diag_payload_type_changes = 0;
    e->diag_seq_resets = 0;
    e->diag_srtp_fail_count = 0;
    e->diag_srtp_replay_old_count = 0;
    e->diag_sdp_renegotiations = 0;
    e->diag_engine_pli_sent = 0;
    e->diag_max_au_bytes = 0;
    e->diag_au_bytes_sum = 0;
    e->diag_au_count = 0;
}

/* ============================ connection lifecycle (event thread) ============================ */

static void close_data_channel(CMWebRtcEngine *e) {
    bool was_open = e->data_channel_open;
    e->data_channel_open = false;
    struct socket *s1 = e->sctp_sock;
    struct socket *s2 = e->sctp_listen_sock;
    e->sctp_sock = NULL;
    e->sctp_listen_sock = NULL;
    if (s1 || s2) {
        pthread_mutex_lock(&g_usrsctp_lock);
        if (s1) usrsctp_close(s1);
        if (s2 && s2 != s1) usrsctp_close(s2);
        pthread_mutex_unlock(&g_usrsctp_lock);
    }
    if (was_open) {
        if (e->cb.on_dc_close) e->cb.on_dc_close(e->cb.user);
    }
}

static void release_usrsctp_ref(CMWebRtcEngine *e) {
    pthread_mutex_lock(&g_usrsctp_lock);
    if (e->sctp_registered) {
        usrsctp_deregister_address(e);
        e->sctp_registered = false;
    }
    if (g_usrsctp_refs > 0) {
        g_usrsctp_refs--;
        if (g_usrsctp_refs == 0) {
            usrsctp_finish();
        }
    }
    pthread_mutex_unlock(&g_usrsctp_lock);
}

static void close_peer_connection(CMWebRtcEngine *e) {
    close_data_channel(e);
    /* Stop native audio; fallback AudioTrack on the Kotlin side is stopped by its own close/state paths. */
    if (e->audio) {
        cm_audio_stop(e->audio);
    }

    if (e->srtp_in) {
        srtp_dealloc(e->srtp_in);
        e->srtp_in = NULL;
    }
    if (e->srtp_out) {
        srtp_dealloc(e->srtp_out);
        e->srtp_out = NULL;
    }
    e->srtp_ready = false;
    e->srtp_keys_exported = false;

    free_ssl_contexts(e);
    if (e->juice) {
        juice_destroy(e->juice);
        e->juice = NULL;
    }
    if (e->prepared) {
        release_usrsctp_ref(e);
    }
    e->dtls_connected = false;
    e->data_channel_open = false;
    e->sctp_rx_count = 0;
    e->sctp_rx_head = e->sctp_rx_tail = 0;
    e->dtls_rx.count = 0;
    e->dtls_rx.head = e->dtls_rx.tail = 0;
    e->prepared = false;
    engine_set_state(e, CM_STATE_DISCONNECTED);
}

static bool prepare_peer(CMWebRtcEngine *e) {
    diag_emit(e, "[DIAG_EVT] peer_prepare_start");
    snprintf(e->local_ufrag, sizeof(e->local_ufrag), "cm%08x", (unsigned)arc4random());
    snprintf(e->local_pwd, sizeof(e->local_pwd), "%08x%08x%08x",
             (unsigned)arc4random(), (unsigned)arc4random(), (unsigned)arc4random());
    strcpy(e->local_fingerprint, "00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00");

    srtp_init();

    pthread_mutex_lock(&g_usrsctp_lock);
    if (g_usrsctp_refs == 0) {
        usrsctp_init_nothreads(0, cm_usrsctp_send_cb, NULL);
        usrsctp_sysctl_set_sctp_ecn_enable(0);
    }
    g_usrsctp_refs++;
    pthread_mutex_unlock(&g_usrsctp_lock);
    e->last_sctp_tick_ms = cm_now_ms();

    if (setup_self_signed_rsa_cert(e) != 0) {
        release_usrsctp_ref(e);
        diag_emit(e, "[DIAG_EVT] peer_prepare_cert_failed");
        return false;
    }
    diag_emit(e, "[DIAG_EVT] peer_prepare_cert_ok");

    juice_config_t jcfg;
    memset(&jcfg, 0, sizeof(jcfg));
    jcfg.concurrency_mode = JUICE_CONCURRENCY_MODE_POLL;
    /* Explicit IPv4 any bind: avoids IPv6 host candidates (LAN-only, matches iPad behaviour). */
    jcfg.bind_address = "0.0.0.0";
    jcfg.cb_state_changed = cm_juice_state_cb;
    jcfg.cb_candidate = cm_juice_candidate_cb;
    jcfg.cb_recv = cm_juice_recv_cb;
    jcfg.user_ptr = e;

    e->juice = juice_create(&jcfg);
    if (!e->juice) {
        free_ssl_contexts(e);
        release_usrsctp_ref(e);
        diag_emit(e, "[DIAG_EVT] peer_prepare_juice_failed");
        return false;
    }

    char local_desc[2048];
    memset(local_desc, 0, sizeof(local_desc));
    if (juice_get_local_description(e->juice, local_desc, sizeof(local_desc)) == 0) {
        const char *p = local_desc;
        while (*p) {
            const char *line_end = strchr(p, '\n');
            size_t llen = line_end ? (size_t)(line_end - p) : strlen(p);
            while (llen > 0 && (p[llen - 1] == '\r' || p[llen - 1] == '\n')) llen--;
            if (llen > 12 && strncmp(p, "a=ice-ufrag:", 12) == 0) {
                size_t n = llen - 12;
                if (n >= sizeof(e->local_ufrag)) n = sizeof(e->local_ufrag) - 1;
                memcpy(e->local_ufrag, p + 12, n);
                e->local_ufrag[n] = '\0';
            } else if (llen > 10 && strncmp(p, "a=ice-pwd:", 10) == 0) {
                size_t n = llen - 10;
                if (n >= sizeof(e->local_pwd)) n = sizeof(e->local_pwd) - 1;
                memcpy(e->local_pwd, p + 10, n);
                e->local_pwd[n] = '\0';
            }
            if (!line_end) break;
            p = line_end + 1;
        }
    }

    /* per-session reset */
    e->video_pt = -1;
    e->audio_pt = -1;
    e->remote_video_ssrc = 0;
    e->active_video_codec = CM_CODEC_UNKNOWN;
    e->last_renegotiation_ms = 0;
    e->renegotiation_needs_pli = false;
    e->dtls_connected = false;
    e->is_dtls_client = false;
    e->ssl_configured = false;
    e->data_channel_open = false;
    e->signaling_stream_id = 0;
    strcpy(e->signaling_label, "signaling-channel");
    e->opus_has_seq = false;
    e->opus_last_seq = 0;
    e->video_bytes_in_window = 0;
    e->audio_bytes_in_window = 0;
    e->dbg_udp_rtp_rx = 0;
    e->dbg_srtp_ok = 0;
    e->dbg_srtp_fail = 0;
    e->dbg_video_rtp_rx = 0;
    e->dbg_audio_rtp_rx = 0;
    e->diag_last_ssrc = 0;
    e->diag_last_video_pt = -1;
    e->diag_last_seq = -1;
    e->diag_max_au_bytes = 0;
    e->diag_au_bytes_sum = 0;
    e->diag_au_count = 0;
    e->dtls_rx.count = 0;
    e->dtls_rx.head = e->dtls_rx.tail = 0;
    e->sctp_rx_count = 0;
    e->sctp_rx_head = e->sctp_rx_tail = 0;
    cm_h264_depack_reset(e->h264);
    cm_h265_depack_reset(e->h265);
    cm_h265_depack_reset_for_renegotiation(e->h265, cm_now_ms());

    e->prepared = true;
    e->last_stats_ms = cm_now_ms();
    atomic_store_explicit(&e->state, CM_STATE_IDLE, memory_order_release);
    diag_emit(e, "[DIAG_EVT] peer_prepare_ready");
    return true;
}

static char *handle_offer(CMWebRtcEngine *e, const char *offer_sdp) {
    if (!offer_sdp || !offer_sdp[0]) return NULL;

    CMSdpParsedOffer *parsed = (CMSdpParsedOffer *)calloc(1, sizeof(CMSdpParsedOffer));
    if (!parsed) return NULL;
    cm_sdp_parse_offer(offer_sdp, parsed);

    /* Blackmagic initial empty SDP Offer (zero m= sections) */
    if (parsed->section_count == 0) {
        char *ans = strdup(CM_SDP_EMPTY_ANSWER);
        free(parsed);
        return ans;
    }

    int app_idx = -1, video_idx = -1, audio_idx = -1;
    cm_sdp_find_active(parsed, &app_idx, &video_idx, &audio_idx);

    if (app_idx >= 0) {
        strncpy(e->primary_app_mid, parsed->sections[app_idx].mid, sizeof(e->primary_app_mid) - 1);
        e->primary_app_mid[sizeof(e->primary_app_mid) - 1] = '\0';
    }

    uint64_t now_ms = cm_now_ms();
    bool is_renegotiation = e->dtls_connected;
    if (is_renegotiation) {
        e->diag_sdp_renegotiations++;
        diag_emit(e, "[DIAG_EVT] sdp_offer_received sections=%d activeVideoIdx=%d codec=%d",
                  parsed->section_count, video_idx, e->active_video_codec);
    }

    if (video_idx >= 0) {
        const CMSdpMediaSection *vsec = &parsed->sections[video_idx];
        e->last_renegotiation_ms = now_ms;
        e->remote_video_ssrc = 0;
        e->renegotiation_needs_pli = true;
        if (vsec->h264_pt >= 0) {
            e->video_pt = vsec->h264_pt;
            e->active_video_codec = CM_CODEC_H264;
            cm_h264_depack_reset(e->h264);
            uint8_t sps[256], pps[256];
            size_t sps_len = 0, pps_len = 0;
            cm_sdp_extract_h264_sprop(vsec->h264_fmtp, sps, sizeof(sps), &sps_len, pps, sizeof(pps), &pps_len);
            if (sps_len > 0 && pps_len > 0 && e->cb.on_video_config) {
                e->cb.on_video_config(e->cb.user, CM_CODEC_H264, NULL, 0, sps, sps_len, pps, pps_len);
            }
        } else if (vsec->h265_pt >= 0) {
            e->video_pt = vsec->h265_pt;
            e->active_video_codec = CM_CODEC_HEVC;
            cm_h265_depack_reset_for_renegotiation(e->h265, now_ms);
            uint8_t vps[512], sps[512], pps[512];
            size_t vps_len = 0, sps_len = 0, pps_len = 0;
            cm_sdp_extract_hevc_sprop(vsec->h265_fmtp,
                                      vps, sizeof(vps), &vps_len,
                                      sps, sizeof(sps), &sps_len,
                                      pps, sizeof(pps), &pps_len);
            if (vps_len > 0 || sps_len > 0 || pps_len > 0) {
                cm_h265_depack_set_sprop(e->h265, vps, vps_len, sps, sps_len, pps, pps_len);
                if (e->cb.on_video_config) {
                    e->cb.on_video_config(e->cb.user, CM_CODEC_HEVC,
                                          vps, vps_len, sps, sps_len, pps, pps_len);
                }
            }
        }
        if (is_renegotiation) {
            reset_inbound_srtp_for_renegotiation(e);
        }
        if (e->cb.on_stream_reset) e->cb.on_stream_reset(e->cb.user);
    } else if (is_renegotiation) {
        e->video_pt = -1;
        cm_h265_depack_reset_for_renegotiation(e->h265, now_ms);
        if (e->cb.on_stream_reset) e->cb.on_stream_reset(e->cb.user);
    }

    if (audio_idx >= 0) {
        e->audio_pt = parsed->sections[audio_idx].opus_pt;
        int active = e->audio ? cm_audio_start(e->audio) : 0;
        if (e->cb.on_audio_output_state) e->cb.on_audio_output_state(e->cb.user, active != 0);
    } else if (is_renegotiation) {
        e->audio_pt = -1;
    }

    bool remote_is_active_only = (strcmp(parsed->remote_setup, "active") == 0);
    if (!e->dtls_connected) {
        e->is_dtls_client = !remote_is_active_only;
    }
    const char *local_setup = e->is_dtls_client ? "active" : "passive";

    if (!e->dtls_connected && e->juice) {
        char remote_desc[512];
        snprintf(remote_desc, sizeof(remote_desc), "a=ice-ufrag:%s\r\na=ice-pwd:%s\r\n",
                 parsed->remote_ice_ufrag, parsed->remote_ice_pwd);
        juice_set_remote_description(e->juice, remote_desc);
        for (int i = 0; i < parsed->inline_candidate_count; i++) {
            juice_add_remote_candidate(e->juice, parsed->inline_candidates[i]);
        }
        configure_dtls_session(e, e->is_dtls_client);
        juice_gather_candidates(e->juice);
        engine_set_state(e, CM_STATE_CONNECTING);
    }

    e->sdp_answer_version++;
    CMSdpAnswerParams params;
    params.session_id = e->sdp_session_id;
    params.answer_version = e->sdp_answer_version;
    params.local_ufrag = e->local_ufrag;
    params.local_pwd = e->local_pwd;
    params.local_fingerprint = e->local_fingerprint;
    params.local_setup = local_setup;
    char *answer = cm_sdp_build_answer(parsed, &params);
    free(parsed);
    return answer;
}

static void prepare_for_preview_renegotiation(CMWebRtcEngine *e) {
    uint64_t now_ms = cm_now_ms();
    e->last_renegotiation_ms = now_ms;
    diag_emit(e, "[DIAG_EVT] preview_renegotiation_prepare nowMs=%llu", (unsigned long long)now_ms);
    e->remote_video_ssrc = 0;
    e->renegotiation_needs_pli = true;
    cm_h265_depack_reset_for_renegotiation(e->h265, now_ms);
    cm_h264_depack_reset(e->h264);
    reset_inbound_srtp_for_renegotiation(e);
}

/* ============================ command processing / event loop ============================ */

static void process_command(CMWebRtcEngine *e, CMCommand *cmd) {
    switch (cmd->type) {
        case CMD_PREPARE:
            cmd->result_bool = prepare_peer(e);
            break;
        case CMD_OFFER:
            cmd->result_str = handle_offer(e, (const char *)cmd->data);
            break;
        case CMD_ADD_CAND:
            if (e->juice && cmd->data && ((const char *)cmd->data)[0]) {
                juice_add_remote_candidate(e->juice, (const char *)cmd->data);
            }
            break;
        case CMD_SEND_DC: {
            bool ok = false;
            if (e->data_channel_open && e->sctp_sock && cmd->len > 0) {
                struct sctp_sndinfo snd;
                memset(&snd, 0, sizeof(snd));
                snd.snd_sid = e->signaling_stream_id;
                snd.snd_ppid = htonl(CM_SCTP_PPID_BINARY);
                pthread_mutex_lock(&g_usrsctp_lock);
                ssize_t sent = usrsctp_sendv(e->sctp_sock, cmd->data, cmd->len,
                                             NULL, 0, &snd, sizeof(snd),
                                             SCTP_SENDV_SNDINFO, 0);
                pthread_mutex_unlock(&g_usrsctp_lock);
                ok = (sent == (ssize_t)cmd->len);
            }
            cmd->result_bool = ok;
            break;
        }
        case CMD_CLOSE_DC:
            close_data_channel(e);
            break;
        case CMD_CLOSE_PC:
            close_peer_connection(e);
            break;
        case CMD_PREP_RENEG:
            prepare_for_preview_renegotiation(e);
            break;
        case CMD_REQ_KEYFRAME:
            if (e->remote_video_ssrc != 0) engine_send_pli(e, e->remote_video_ssrc);
            break;
        case CMD_FORCE_IRAP:
            cm_h265_depack_force_wait_irap(e->h265, cm_now_ms());
            break;
        case CMD_SET_DEBUG:
            if (e->h265) {
                cm_h265_depack_enable_repair(e->h265, false);
                cm_h265_depack_configure(e->h265, (uint32_t)cmd->i0, (uint32_t)cmd->i1);
            }
            break;
        case CMD_GET_STATS:
            if (cmd->stats_out) build_stats(e, cmd->stats_out);
            break;
        case CMD_GET_DIAG:
            if (cmd->diag_out) consume_diag(e, cmd->diag_out);
            break;
        case CMD_DESTROY:
            close_peer_connection(e);
            e->running = false;
            pthread_cond_broadcast(&e->cond);
            break;
        default:
            break;
    }
}

static void do_housekeeping(CMWebRtcEngine *e, uint64_t now, uint64_t *next_stats_ms) {
    /* SCTP server role: accept the incoming association (non-blocking). */
    if (e->sctp_listen_sock && e->sctp_sock == e->sctp_listen_sock) {
        pthread_mutex_lock(&g_usrsctp_lock);
        struct socket *accepted = usrsctp_accept(e->sctp_listen_sock, NULL, NULL);
        if (accepted) {
            e->sctp_sock = accepted;
        }
        pthread_mutex_unlock(&g_usrsctp_lock);
    }
    /* usrsctp timers (nothreads mode) */
    if (e->prepared && now > e->last_sctp_tick_ms) {
        uint32_t elapsed = (uint32_t)(now - e->last_sctp_tick_ms);
        if (elapsed > 100) elapsed = 100;
        pthread_mutex_lock(&g_usrsctp_lock);
        usrsctp_handle_timers(elapsed);
        pthread_mutex_unlock(&g_usrsctp_lock);
        e->last_sctp_tick_ms = now;
    }
    /* DTLS retransmission timer */
    if (e->ssl_configured && !e->dtls_connected) {
        int delay = mbedtls_timing_get_delay(&e->timer);
        if (delay == 2) {
            step_dtls_handshake(e);
        }
    }
    /* 1 Hz stats callback */
    if (e->prepared && now >= *next_stats_ms) {
        *next_stats_ms = now + 1000;
        double stats[CM_STAT_COUNT];
        build_stats(e, stats);
        e->video_bytes_in_window = 0;
        e->audio_bytes_in_window = 0;
        e->last_stats_ms = now;
        if (e->cb.on_stats_tick) e->cb.on_stats_tick(e->cb.user, stats);
    }
}

static void *engine_thread_main(void *arg) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)arg;
    tls_engine = e;
    uint64_t last_tick_ms = cm_now_ms();
    uint64_t next_stats_ms = last_tick_ms + 1000;

    pthread_mutex_lock(&e->mutex);
    while (e->running) {
        if (e->cmd_head) {
            CMCommand *cmd = e->cmd_head;
            e->cmd_head = cmd->next;
            if (!e->cmd_head) e->cmd_tail = NULL;
            pthread_mutex_unlock(&e->mutex);
            process_command(e, cmd);
            pthread_mutex_lock(&e->mutex);
            cmd->done = true;
            pthread_cond_broadcast(&e->cond);
            continue;
        }
        if (e->ring_count > 0) {
            CMRingItem item = e->ring[e->ring_head];
            e->ring_head = (e->ring_head + 1) % CM_RING_CAP;
            e->ring_count--;
            pthread_mutex_unlock(&e->mutex);
            handle_ring_item(e, &item);
            drain_sctp_rx(e);
            pthread_mutex_lock(&e->mutex);
            continue;
        }
        if (e->sctp_rx_count > 0) {
            pthread_mutex_unlock(&e->mutex);
            drain_sctp_rx(e);
            pthread_mutex_lock(&e->mutex);
            continue;
        }
        uint64_t now = cm_now_ms();
        if (now - last_tick_ms >= 4) {
            pthread_mutex_unlock(&e->mutex);
            drain_sctp_rx(e);
            do_housekeeping(e, now, &next_stats_ms);
            last_tick_ms = now;
            pthread_mutex_lock(&e->mutex);
            continue;
        }
        struct timespec ts;
        clock_gettime(CLOCK_REALTIME, &ts);
        ts.tv_nsec += 4 * 1000000L;
        if (ts.tv_nsec >= 1000000000L) { ts.tv_sec += 1; ts.tv_nsec -= 1000000000L; }
        pthread_cond_timedwait(&e->cond, &e->mutex, &ts);
    }
    pthread_mutex_unlock(&e->mutex);

    if (e->cb.on_thread_exit) e->cb.on_thread_exit(e->cb.user);
    tls_engine = NULL;
    return NULL;
}

static void run_command(CMWebRtcEngine *e, CMCommand *cmd) {
    if (!e) return;
    if (tls_engine == e) {
        process_command(e, cmd);
        return;
    }
    cmd->sync = true;
    cmd->done = false;
    cmd->next = NULL;
    pthread_mutex_lock(&e->mutex);
    if (!e->running || !e->thread_started) {
        pthread_mutex_unlock(&e->mutex);
        return;
    }
    if (e->cmd_tail) e->cmd_tail->next = cmd; else e->cmd_head = cmd;
    e->cmd_tail = cmd;
    pthread_cond_signal(&e->cond);
    while (!cmd->done) {
        pthread_cond_wait(&e->cond, &e->mutex);
    }
    pthread_mutex_unlock(&e->mutex);
}

/* ============================ public API ============================ */

CMWebRtcEngine *cm_engine_create(const CMWebRtcCallbacks *cbs) {
    CMWebRtcEngine *e = (CMWebRtcEngine *)calloc(1, sizeof(CMWebRtcEngine));
    if (!e) return NULL;
    if (cbs) e->cb = *cbs;
    pthread_mutex_init(&e->mutex, NULL);
    pthread_cond_init(&e->cond, NULL);
    e->ring = (CMRingItem *)calloc(CM_RING_CAP, sizeof(CMRingItem));
    e->sctp_rx = (CMSctpRxItem *)calloc(CM_SCTP_RX_CAP, sizeof(CMSctpRxItem));
    if (!e->ring || !e->sctp_rx) {
        free(e->ring);
        free(e->sctp_rx);
        pthread_mutex_destroy(&e->mutex);
        pthread_cond_destroy(&e->cond);
        free(e);
        return NULL;
    }
    atomic_init(&e->state, CM_STATE_IDLE);
    e->sdp_session_id = ((uint64_t)arc4random() << 32) | (uint64_t)arc4random();
    e->sdp_answer_version = 1;
    e->video_pt = -1;
    e->audio_pt = -1;
    e->local_sender_ssrc = arc4random();
    e->active_video_codec = CM_CODEC_UNKNOWN;
    strcpy(e->primary_app_mid, "application0");
    strcpy(e->signaling_label, "signaling-channel");
    e->diag_last_video_pt = -1;
    e->diag_last_seq = -1;

    e->h264 = cm_h264_depack_create(e, cm_on_h264_frame, cm_on_h264_param_sets, cm_on_request_pli);
    e->h265 = cm_h265_depack_create(e, cm_on_h265_frame, cm_on_request_pli);
    e->opus = cm_opus_depack_create(e, cm_on_opus_packet);
    cm_h265_depack_configure(e->h265, 128, 40);
    cm_h265_depack_enable_repair(e->h265, true);
    e->audio = cm_audio_create(engine_audio_levels_cb, e);

    if (!e->h264 || !e->h265 || !e->opus || !e->audio) {
        cm_engine_destroy(e);
        return NULL;
    }

    engine_list_add(e);
    e->running = true;
    if (pthread_create(&e->thread, NULL, engine_thread_main, e) != 0) {
        engine_list_remove(e);
        e->running = false;
        cm_engine_destroy(e);
        return NULL;
    }
    e->thread_started = true;
    return e;
}

void cm_engine_destroy(CMWebRtcEngine *e) {
    if (!e) return;
    if (e->thread_started) {
        if (tls_engine != e) {
            CMCommand cmd;
            memset(&cmd, 0, sizeof(cmd));
            cmd.type = CMD_DESTROY;
            run_command(e, &cmd);
            pthread_join(e->thread, NULL);
        } else {
            e->running = false;
        }
        e->thread_started = false;
    }
    engine_list_remove(e);
    if (e->h264) cm_h264_depack_destroy(e->h264);
    if (e->h265) cm_h265_depack_destroy(e->h265);
    if (e->opus) cm_opus_depack_destroy(e->opus);
    if (e->audio) cm_audio_destroy(e->audio);
    free(e->ring);
    free(e->sctp_rx);
    pthread_mutex_destroy(&e->mutex);
    pthread_cond_destroy(&e->cond);
    free(e);
}

bool cm_engine_prepare_peer(CMWebRtcEngine *e) {
    if (!e) return false;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_PREPARE;
    run_command(e, &cmd);
    return cmd.result_bool;
}

char *cm_engine_handle_offer(CMWebRtcEngine *e, const char *offer_sdp, uint64_t sub_id) {
    (void)sub_id;
    if (!e) return NULL;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_OFFER;
    cmd.data = offer_sdp;
    run_command(e, &cmd);
    return cmd.result_str;
}

void cm_engine_add_ice_candidate(CMWebRtcEngine *e, const char *candidate, const char *mid, int mline) {
    (void)mid;
    (void)mline;
    if (!e || !candidate) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_ADD_CAND;
    cmd.data = candidate;
    run_command(e, &cmd);
}

bool cm_engine_send_dc(CMWebRtcEngine *e, const uint8_t *data, size_t len) {
    if (!e || !data || len == 0) return false;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_SEND_DC;
    cmd.data = data;
    cmd.len = len;
    run_command(e, &cmd);
    return cmd.result_bool;
}

void cm_engine_close_dc(CMWebRtcEngine *e) {
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_CLOSE_DC;
    run_command(e, &cmd);
}

void cm_engine_close_pc(CMWebRtcEngine *e) {
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_CLOSE_PC;
    run_command(e, &cmd);
}

void cm_engine_prepare_renegotiation(CMWebRtcEngine *e) {
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_PREP_RENEG;
    run_command(e, &cmd);
}

void cm_engine_request_keyframe(CMWebRtcEngine *e) {
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_REQ_KEYFRAME;
    run_command(e, &cmd);
}

void cm_engine_force_wait_irap(CMWebRtcEngine *e) {
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_FORCE_IRAP;
    run_command(e, &cmd);
}

void cm_engine_force_wait_irap_now(CMWebRtcEngine *e) {
    cm_engine_force_wait_irap(e);
}

void cm_engine_set_audio_muted(CMWebRtcEngine *e, bool muted) {
    if (e && e->audio) cm_audio_set_muted(e->audio, muted);
}

void cm_engine_set_monitor_volume(CMWebRtcEngine *e, float volume) {
    if (e && e->audio) cm_audio_set_volume(e->audio, volume);
}

int cm_engine_is_audio_output_active(CMWebRtcEngine *e) {
    if (!e || !e->audio) return 0;
    return cm_audio_is_output_active(e->audio);
}

uint32_t cm_engine_read_audio(CMWebRtcEngine *e, float *out, uint32_t frames) {
    if (!e || !e->audio || !out) return 0;
    return cm_audio_read_pcm(e->audio, out, frames);
}

void cm_engine_get_pipeline_stats(CMWebRtcEngine *e, double out[CM_STAT_COUNT]) {
    if (!out) return;
    memset(out, 0, sizeof(double) * CM_STAT_COUNT);
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_GET_STATS;
    cmd.stats_out = out;
    run_command(e, &cmd);
}

void cm_engine_consume_diag(CMWebRtcEngine *e, int64_t out[CM_DIAG_COUNT]) {
    if (!out) return;
    memset(out, 0, sizeof(int64_t) * CM_DIAG_COUNT);
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_GET_DIAG;
    cmd.diag_out = out;
    run_command(e, &cmd);
}

void cm_engine_set_debug_config(CMWebRtcEngine *e, int reorder_slots, int reorder_ms) {
    if (!e) return;
    CMCommand cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.type = CMD_SET_DEBUG;
    cmd.i0 = reorder_slots;
    cmd.i1 = reorder_ms;
    run_command(e, &cmd);
}

int cm_engine_get_state(CMWebRtcEngine *e) {
    if (!e) return CM_STATE_IDLE;
    return atomic_load_explicit(&e->state, memory_order_acquire);
}
