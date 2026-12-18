/*
 * cm_device_selftest.c — On-device loopback self-test for the native media stack.
 *
 * Runs on the real Android device (arm64-v8a, API 29) and exercises:
 *   libjuice ICE host connect <-> mbedtls DTLS 1.2 (RSA client / EC server) <-> DTLS-SRTP key export
 *   <-> libsrtp2 SRTP/SRTCP <-> usrsctp DataChannel (DCEP OPEN/ACK + binary >1000B fragmentation)
 *   <-> CMRTPDepacketizer H.265 (sprop + IDR + P + reorder) + Opus (libopus encoder -> engine decoder)
 *   <-> cm_audio ring / metering <-> RTCP PLI <-> renegotiation keeping the DataChannel open <-> stats/diag.
 *
 * Build with scripts/build_media_device_test.sh, push to /data/local/tmp and run via adb shell.
 */
#include "cm_sdp.h"
#include "cm_webrtc_engine.h"
#include "CMRTPDepacketizer.h"
#include "cm_audio.h"

#include <arpa/inet.h>
#include <assert.h>
#include <juice/juice.h>
#include <math.h>
#include <mbedtls/ctr_drbg.h>
#include <mbedtls/debug.h>
#include <mbedtls/ecp.h>
#include <mbedtls/entropy.h>
#include <mbedtls/pk.h>
#include <mbedtls/rsa.h>
#include <mbedtls/sha256.h>
#include <mbedtls/ssl.h>
#include <mbedtls/timing.h>
#include <mbedtls/x509_crt.h>
#include <opus.h>
#include <pthread.h>
#include <srtp.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <usrsctp.h>

#define VIDEO_PT 96
#define AUDIO_PT 111
#define VIDEO_SSRC 0x11112222u
#define AUDIO_SSRC 0x33334444u

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000LL);
}

static void sleep_ms(int ms) {
    struct timespec ts = { ms / 1000, (long)(ms % 1000) * 1000000L };
    nanosleep(&ts, NULL);
}

/* ============================ engine harness ============================ */

typedef struct {
    pthread_mutex_t m;
    char cands[16][256];
    int cand_count;
    int state;
    int saw_ice, saw_dtls, saw_ready, saw_dc_open, saw_dc_close, saw_disconnected, saw_failed;
    int stream_reset_count;

    uint8_t dc_rx[8192];
    size_t dc_rx_len;
    int dc_rx_count;

    int vid_cfg_count;
    int vid_cfg_codec;
    uint8_t vid_cfg_vps[64];
    size_t vid_cfg_vps_len;
    uint8_t vid_cfg_sps[64];
    size_t vid_cfg_sps_len;
    uint8_t vid_cfg_pps[64];
    size_t vid_cfg_pps_len;

    int au_count;
    int kf_count;
    int au_codec;
    uint8_t last_au[4096];
    size_t last_au_len;
    uint64_t last_au_pts;
    uint64_t au_total_bytes;

    int audio_level_count;
    float last_l_peak, last_r_peak, last_l_rms, last_r_rms;

    int audio_out_active;
    int stats_tick_count;
    double last_stats[CM_STAT_COUNT];
    int diag_event_count;
} Harness;

static void h_on_local_candidate(void *user, const char *cand, const char *mid, int mline) {
    (void)mid;
    (void)mline;
    Harness *h = (Harness *)user;
    if (!cand) return;
    pthread_mutex_lock(&h->m);
    if (h->cand_count < 16) {
        snprintf(h->cands[h->cand_count], sizeof(h->cands[0]), "%s", cand);
        h->cand_count++;
    }
    pthread_mutex_unlock(&h->m);
}

static void h_on_dc_open(void *user) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->saw_dc_open = 1;
    pthread_mutex_unlock(&h->m);
}

static void h_on_dc_data(void *user, const uint8_t *data, size_t len) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->dc_rx_count++;
    size_t n = len < sizeof(h->dc_rx) ? len : sizeof(h->dc_rx);
    memcpy(h->dc_rx, data, n);
    h->dc_rx_len = n;
    pthread_mutex_unlock(&h->m);
}

static void h_on_dc_close(void *user) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->saw_dc_close = 1;
    pthread_mutex_unlock(&h->m);
}

static void h_on_state(void *user, int state) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->state = state;
    if (state == CM_STATE_ICE_CONNECTED) h->saw_ice = 1;
    if (state == CM_STATE_DTLS_CONNECTED) h->saw_dtls = 1;
    if (state == CM_STATE_READY) h->saw_ready = 1;
    if (state == CM_STATE_DISCONNECTED) h->saw_disconnected = 1;
    if (state == CM_STATE_FAILED) h->saw_failed = 1;
    pthread_mutex_unlock(&h->m);
}

static void h_on_video_config(void *user, int codec,
                              const uint8_t *vps, size_t vps_len,
                              const uint8_t *sps, size_t sps_len,
                              const uint8_t *pps, size_t pps_len) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->vid_cfg_count++;
    h->vid_cfg_codec = codec;
    h->vid_cfg_vps_len = vps_len < sizeof(h->vid_cfg_vps) ? vps_len : 0;
    if (vps && h->vid_cfg_vps_len) memcpy(h->vid_cfg_vps, vps, h->vid_cfg_vps_len);
    h->vid_cfg_sps_len = sps_len < sizeof(h->vid_cfg_sps) ? sps_len : 0;
    if (sps && h->vid_cfg_sps_len) memcpy(h->vid_cfg_sps, sps, h->vid_cfg_sps_len);
    h->vid_cfg_pps_len = pps_len < sizeof(h->vid_cfg_pps) ? pps_len : 0;
    if (pps && h->vid_cfg_pps_len) memcpy(h->vid_cfg_pps, pps, h->vid_cfg_pps_len);
    pthread_mutex_unlock(&h->m);
}

static void h_on_stream_reset(void *user) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->stream_reset_count++;
    pthread_mutex_unlock(&h->m);
}

static void h_on_access_unit(void *user, const uint8_t *data, size_t len,
                             uint64_t pts_us, bool keyframe, int codec) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->au_count++;
    if (keyframe) h->kf_count++;
    h->au_codec = codec;
    size_t n = len < sizeof(h->last_au) ? len : sizeof(h->last_au);
    memcpy(h->last_au, data, n);
    h->last_au_len = len;
    h->last_au_pts = pts_us;
    h->au_total_bytes += len;
    pthread_mutex_unlock(&h->m);
}

static void h_on_audio_levels(void *user, float lp, float rp, float lr, float rr,
                              bool lc, bool rc, uint64_t ts_ms) {
    (void)lc;
    (void)rc;
    (void)ts_ms;
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->audio_level_count++;
    h->last_l_peak = lp;
    h->last_r_peak = rp;
    h->last_l_rms = lr;
    h->last_r_rms = rr;
    pthread_mutex_unlock(&h->m);
}

static void h_on_audio_output_state(void *user, bool active) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->audio_out_active = active ? 1 : 0;
    pthread_mutex_unlock(&h->m);
}

static void h_on_stats_tick(void *user, const double *stats) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->stats_tick_count++;
    memcpy(h->last_stats, stats, sizeof(h->last_stats));
    pthread_mutex_unlock(&h->m);
}

static void h_on_diag_event(void *user, const char *message) {
    Harness *h = (Harness *)user;
    pthread_mutex_lock(&h->m);
    h->diag_event_count++;
    pthread_mutex_unlock(&h->m);
    printf("  [ENGINE_DIAG] %s\n", message);
}

/* ============================ camera peer (offerer) ============================ */

#define CAM_Q_CAP 256
#define CAM_Q_DATA 1800
#define CAM_DQ_CAP 32

typedef struct {
    uint8_t kind; /* 0 recv, 1 state, 2 cand */
    int32_t i0;
    uint16_t len;
    uint8_t data[CAM_Q_DATA];
} CamItem;

typedef struct {
    juice_agent_t *juice;
    pthread_mutex_t m;
    pthread_cond_t cv;
    CamItem q[CAM_Q_CAP];
    int qh, qt, qc;
    char cands[8][256];
    int cand_count;
    int juice_state;

    mbedtls_entropy_context entropy;
    mbedtls_ctr_drbg_context ctr_drbg;
    mbedtls_x509_crt cert;
    mbedtls_pk_context pkey;
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config conf;
    mbedtls_timing_delay_context timer;
    int ssl_configured;
    int handshake_done;
    char fingerprint[128];

    uint8_t dtls_q[CAM_DQ_CAP][2048];
    size_t dtls_len[CAM_DQ_CAP];
    int dq_h, dq_t, dq_c;

    uint8_t master_secret[48];
    uint8_t rand_bytes[64];
    int prf_type;
    int keys_exported;
    int srtp_ready;
    int srtp_profile;
    srtp_t srtp_in;
    srtp_t srtp_out;
    uint8_t in_key[30];
    uint8_t out_key[30];

    struct socket *listen_sock;
    struct socket *conn_sock;
    int sctp_started;
    int dc_open_sent;
    int dc_ack_received;
    int rx_packets;
    uint8_t rx_data[8192];
    size_t rx_len;

    uint32_t rtp_seq;
    uint32_t rtp_ts;
    int pli_count;
    int rtp_video_rx;
    int rtp_audio_rx;
    uint64_t last_sctp_tick_ms;
} Camera;

static void cam_q_push(Camera *c, uint8_t kind, int32_t i0, const uint8_t *data, size_t len) {
    if (len > CAM_Q_DATA) return;
    pthread_mutex_lock(&c->m);
    if (c->qc < CAM_Q_CAP) {
        CamItem *it = &c->q[c->qt];
        it->kind = kind;
        it->i0 = i0;
        it->len = (uint16_t)len;
        if (len > 0 && data) memcpy(it->data, data, len);
        c->qt = (c->qt + 1) % CAM_Q_CAP;
        c->qc++;
        pthread_cond_signal(&c->cv);
    }
    pthread_mutex_unlock(&c->m);
}

static void cam_juice_state_cb(juice_agent_t *a, juice_state_t st, void *user) {
    (void)a;
    cam_q_push((Camera *)user, 1, (int32_t)st, NULL, 0);
}

static void cam_juice_cand_cb(juice_agent_t *a, const char *sdp, void *user) {
    (void)a;
    Camera *c = (Camera *)user;
    if (!sdp) return;
    cam_q_push(c, 2, 0, (const uint8_t *)sdp, strlen(sdp));
}

static void cam_juice_recv_cb(juice_agent_t *a, const char *data, size_t size, void *user) {
    (void)a;
    if (!data || size == 0) return;
    cam_q_push((Camera *)user, 0, 0, (const uint8_t *)data, size);
}

static int cam_bio_send(void *ctx, const unsigned char *buf, size_t len) {
    Camera *c = (Camera *)ctx;
    int rc = juice_send(c->juice, (const char *)buf, len);
    return (rc == 0) ? (int)len : MBEDTLS_ERR_SSL_WANT_WRITE;
}

static int cam_bio_recv(void *ctx, unsigned char *buf, size_t len) {
    Camera *c = (Camera *)ctx;
    if (c->dq_c == 0) return MBEDTLS_ERR_SSL_WANT_READ;
    uint8_t *pkt = c->dtls_q[c->dq_h];
    size_t n = c->dtls_len[c->dq_h];
    if (n > len) n = len;
    memcpy(buf, pkt, n);
    c->dq_h = (c->dq_h + 1) % CAM_DQ_CAP;
    c->dq_c--;
    return (int)n;
}

static int cam_export_keys_cb(void *p_expkey,
                              const unsigned char *ms,
                              const unsigned char *kb,
                              size_t maclen, size_t keylen, size_t ivlen,
                              const unsigned char client_random[32],
                              const unsigned char server_random[32],
                              mbedtls_tls_prf_types tls_prf_type) {
    (void)kb; (void)maclen; (void)keylen; (void)ivlen;
    Camera *c = (Camera *)p_expkey;
    memcpy(c->master_secret, ms, 48);
    memcpy(c->rand_bytes, client_random, 32);
    memcpy(c->rand_bytes + 32, server_random, 32);
    c->prf_type = (int)tls_prf_type;
    c->keys_exported = 1;
    return 0;
}

static Camera g_cam;
static int cam_send_dispatch(void *addr, void *buffer, size_t length) {
    Camera *c = (Camera *)addr;
    if (c != &g_cam || !c->handshake_done) return 0;
    int ret = mbedtls_ssl_write(&c->ssl, (const unsigned char *)buffer, length);
    if (ret < 0) printf("  [CAM] mbedtls_ssl_write failed -0x%04x\n", -ret);
    return (ret < 0) ? -1 : 0;
}

static int cam_recv_cb(struct socket *sock, union sctp_sockstore addr, void *data,
                       size_t datalen, struct sctp_rcvinfo rcv, int flags, void *ulp_info) {
    (void)sock; (void)addr; (void)rcv;
    Camera *c = (Camera *)ulp_info;
    if (!data || datalen == 0 || !c) { free(data); return 1; }
    if (flags & MSG_NOTIFICATION) { free(data); return 1; }
    uint32_t ppid = ntohl(rcv.rcv_ppid);
    const uint8_t *b = (const uint8_t *)data;
    if (ppid == 50 && datalen >= 1) {
        if (b[0] == 0x02) c->dc_ack_received = 1;
    } else if (ppid == 53 || ppid == 51) {
        c->rx_packets++;
        size_t n = datalen < sizeof(c->rx_data) ? datalen : sizeof(c->rx_data);
        memcpy(c->rx_data, b, n);
        c->rx_len = n;
    }
    free(data);
    return 1;
}

static void cam_hex_fp(const unsigned char hash[32], char out[128]) {
    static const char hex[] = "0123456789ABCDEF";
    size_t p = 0;
    for (int i = 0; i < 32; i++) {
        if (i) out[p++] = ':';
        out[p++] = hex[(hash[i] >> 4) & 15];
        out[p++] = hex[hash[i] & 15];
    }
    out[p] = 0;
}

static void cam_dbg(void *ctx, int level, const char *file, int line, const char *str) {
    (void)ctx;
    if (level <= 3) printf("[MBEDTLS %d] %s:%d: %s", level, file, line, str);
}

static int cam_dtls_setup(Camera *c) {
    mbedtls_entropy_init(&c->entropy);
    mbedtls_ctr_drbg_init(&c->ctr_drbg);
    mbedtls_x509_crt_init(&c->cert);
    mbedtls_pk_init(&c->pkey);
    mbedtls_ssl_init(&c->ssl);
    mbedtls_ssl_config_init(&c->conf);

    const char *pers = "cine_cam_peer";
    int ret = mbedtls_ctr_drbg_seed(&c->ctr_drbg, mbedtls_entropy_func, &c->entropy,
                                    (const unsigned char *)pers, strlen(pers));
    if (ret) return ret;
    ret = mbedtls_pk_setup(&c->pkey, mbedtls_pk_info_from_type(MBEDTLS_PK_ECKEY));
    if (ret) return ret;
    ret = mbedtls_ecp_gen_key(MBEDTLS_ECP_DP_SECP256R1, mbedtls_pk_ec(c->pkey),
                              mbedtls_ctr_drbg_random, &c->ctr_drbg);
    if (ret) return ret;

    mbedtls_x509write_cert crt;
    mbedtls_x509write_crt_init(&crt);
    mbedtls_x509write_crt_set_version(&crt, MBEDTLS_X509_CRT_VERSION_3);
    mbedtls_x509write_crt_set_md_alg(&crt, MBEDTLS_MD_SHA256);
    mbedtls_x509write_crt_set_subject_key(&crt, &c->pkey);
    mbedtls_x509write_crt_set_issuer_key(&crt, &c->pkey);
    mbedtls_x509write_crt_set_subject_name(&crt, "CN=CameraPeer");
    mbedtls_x509write_crt_set_issuer_name(&crt, "CN=CameraPeer");
    mbedtls_mpi serial;
    mbedtls_mpi_init(&serial);
    mbedtls_mpi_read_string(&serial, 10, "2");
    mbedtls_x509write_crt_set_serial(&crt, &serial);
    mbedtls_x509write_crt_set_validity(&crt, "20200101000000", "20351231235959");
    unsigned char der[2048];
    int der_len = mbedtls_x509write_crt_der(&crt, der, sizeof(der), mbedtls_ctr_drbg_random, &c->ctr_drbg);
    mbedtls_mpi_free(&serial);
    mbedtls_x509write_crt_free(&crt);
    if (der_len <= 0) return -1;
    const unsigned char *der_start = der + sizeof(der) - (size_t)der_len;
    ret = mbedtls_x509_crt_parse_der(&c->cert, der_start, (size_t)der_len);
    if (ret) return ret;
    unsigned char hash[32];
    mbedtls_sha256_ret(der_start, (size_t)der_len, hash, 0);
    cam_hex_fp(hash, c->fingerprint);

    mbedtls_ssl_config_defaults(&c->conf, MBEDTLS_SSL_IS_SERVER,
                                MBEDTLS_SSL_TRANSPORT_DATAGRAM, MBEDTLS_SSL_PRESET_DEFAULT);
    mbedtls_ssl_conf_authmode(&c->conf, MBEDTLS_SSL_VERIFY_OPTIONAL);
    mbedtls_ssl_conf_rng(&c->conf, mbedtls_ctr_drbg_random, &c->ctr_drbg);
    mbedtls_ssl_conf_own_cert(&c->conf, &c->cert, &c->pkey);
    mbedtls_ssl_conf_dtls_cookies(&c->conf, NULL, NULL, NULL);
    if (getenv("CAM_DBG")) {
        mbedtls_ssl_conf_dbg(&c->conf, cam_dbg, NULL);
        mbedtls_debug_set_threshold(4);
    }
    static const mbedtls_ecp_group_id curves[] = {
        MBEDTLS_ECP_DP_CURVE25519, MBEDTLS_ECP_DP_SECP256R1, MBEDTLS_ECP_DP_SECP384R1, MBEDTLS_ECP_DP_NONE
    };
    mbedtls_ssl_conf_curves(&c->conf, curves);
    static const mbedtls_ssl_srtp_profile profiles[] = {
        MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_80, MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32, MBEDTLS_TLS_SRTP_UNSET
    };
    mbedtls_ssl_conf_dtls_srtp_protection_profiles(&c->conf, profiles);
    mbedtls_ssl_conf_export_keys_ext_cb(&c->conf, cam_export_keys_cb, c);
    mbedtls_ssl_setup(&c->ssl, &c->conf);
    mbedtls_ssl_set_mtu(&c->ssl, 1380);
    mbedtls_ssl_set_bio(&c->ssl, c, cam_bio_send, cam_bio_recv, NULL);
    mbedtls_ssl_set_timer_cb(&c->ssl, &c->timer, mbedtls_timing_set_delay, mbedtls_timing_get_delay);
    c->ssl_configured = 1;
    return 0;
}

static void cam_export_srtp(Camera *c) {
    mbedtls_dtls_srtp_info info;
    memset(&info, 0, sizeof(info));
    mbedtls_ssl_get_dtls_srtp_negotiation_result(&c->ssl, &info);
    c->srtp_profile = (int)info.chosen_dtls_srtp_profile;
    uint8_t km[60] = {0};
    int ret = mbedtls_ssl_tls_prf((mbedtls_tls_prf_types)c->prf_type,
                                  c->master_secret, sizeof(c->master_secret),
                                  "EXTRACTOR-dtls_srtp", c->rand_bytes, sizeof(c->rand_bytes),
                                  km, sizeof(km));
    if (ret != 0) {
        printf("camera key export failed -0x%04x\n", -ret);
        return;
    }
    uint8_t client_key[30], server_key[30];
    memcpy(client_key, km, 16);
    memcpy(client_key + 16, km + 32, 14);
    memcpy(server_key, km + 16, 16);
    memcpy(server_key + 16, km + 46, 14);
    /* camera is DTLS server (passive): inbound = client key, outbound = server key */
    memcpy(c->in_key, client_key, 30);
    memcpy(c->out_key, server_key, 30);

    srtp_policy_t in_pol, out_pol;
    memset(&in_pol, 0, sizeof(in_pol));
    memset(&out_pol, 0, sizeof(out_pol));
    if (info.chosen_dtls_srtp_profile == MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32) {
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
    in_pol.key = c->in_key;
    out_pol.ssrc.type = ssrc_any_outbound;
    out_pol.key = c->out_key;
    if (srtp_create(&c->srtp_in, &in_pol) == srtp_err_status_ok &&
        srtp_create(&c->srtp_out, &out_pol) == srtp_err_status_ok) {
        c->srtp_ready = 1;
    }
}

static void cam_init_sctp(Camera *c) {
    if (c->sctp_started) return;
    c->sctp_started = 1;
    cm_engine_usrsctp_lock();
    usrsctp_register_address(c);
    c->listen_sock = usrsctp_socket(AF_CONN, SOCK_STREAM, IPPROTO_SCTP, cam_recv_cb, NULL, 0, c);
    if (c->listen_sock) {
        usrsctp_set_non_blocking(c->listen_sock, 1);
        struct sctp_assoc_value mseg;
        memset(&mseg, 0, sizeof(mseg));
        mseg.assoc_id = SCTP_FUTURE_ASSOC;
        mseg.assoc_value = 1000;
        usrsctp_setsockopt(c->listen_sock, IPPROTO_SCTP, SCTP_MAXSEG, &mseg, sizeof(mseg));
        uint32_t nodelay = 1;
        usrsctp_setsockopt(c->listen_sock, IPPROTO_SCTP, SCTP_NODELAY, &nodelay, sizeof(nodelay));
        struct sockaddr_conn sconn;
        memset(&sconn, 0, sizeof(sconn));
        sconn.sconn_family = AF_CONN;
        sconn.sconn_port = htons(5000);
        sconn.sconn_addr = c;
        int brc = usrsctp_bind(c->listen_sock, (struct sockaddr *)&sconn, sizeof(sconn));
        int lrc = usrsctp_listen(c->listen_sock, 1);
        printf("  [CAM] sctp sock=%p bind=%d listen=%d errno=%d\n", (void*)c->listen_sock, brc, lrc, errno);
    }
    cm_engine_usrsctp_unlock();
    c->last_sctp_tick_ms = now_ms();
}

static void cam_drain_app(Camera *c) {
    uint8_t plain[4096];
    for (int iter = 0; iter < 16; iter++) {
        int n = mbedtls_ssl_read(&c->ssl, plain, sizeof(plain));
        if (n > 0) {
            printf("  [CAM] dtls plaintext %d bytes (sctp_started=%d)\n", n, c->sctp_started);
            if (c->sctp_started) {
                cm_engine_usrsctp_lock();
                usrsctp_conninput(c, plain, (size_t)n, 0);
                cm_engine_usrsctp_unlock();
            }
        } else {
            break;
        }
    }
}

static void cam_step_dtls(Camera *c) {
    if (!c->ssl_configured || c->handshake_done) return;
    int ret = mbedtls_ssl_handshake(&c->ssl);
    if (ret == 0) {
        c->handshake_done = 1;
        cam_export_srtp(c);
        cam_init_sctp(c);
        cam_drain_app(c);
    } else if (ret != MBEDTLS_ERR_SSL_WANT_READ && ret != MBEDTLS_ERR_SSL_WANT_WRITE) {
        printf("camera dtls handshake error -0x%04x\n", -ret);
    }
}

static void cam_handle_udp(Camera *c, const uint8_t *data, size_t len) {
    if (len < 1) return;
    uint8_t b0 = data[0];
    if (b0 >= 20 && b0 <= 63) {
        if (len <= 2048 && c->dq_c < CAM_DQ_CAP) {
            memcpy(c->dtls_q[c->dq_t], data, len);
            c->dtls_len[c->dq_t] = len;
            c->dq_t = (c->dq_t + 1) % CAM_DQ_CAP;
            c->dq_c++;
        }
        if (!c->handshake_done) {
            cam_step_dtls(c);
        } else {
            cam_drain_app(c);
        }
        return;
    }
    if (b0 >= 128 && b0 <= 191 && len >= 12 && c->srtp_ready) {
        uint8_t buf[2048];
        if (len > sizeof(buf)) return;
        memcpy(buf, data, len);
        int plen = (int)len;
        if (buf[1] >= 192 && buf[1] <= 223) {
            if (srtp_unprotect_rtcp(c->srtp_in, buf, &plen) == srtp_err_status_ok && plen >= 8) {
                if (buf[1] == 206) c->pli_count++;
            }
            return;
        }
        if (srtp_unprotect(c->srtp_in, buf, &plen) == srtp_err_status_ok) {
            CMRTPHeader hdr;
            if (cm_rtp_parse_header(buf, (size_t)plen, &hdr)) {
                if (hdr.payload_type == VIDEO_PT) c->rtp_video_rx++;
                if (hdr.payload_type == AUDIO_PT) c->rtp_audio_rx++;
            }
        }
    }
}

static void cam_send_dcep_open(Camera *c) {
    if (!c->conn_sock) return;
    uint8_t open[12 + 32];
    memset(open, 0, sizeof(open));
    const char *label = "signaling-channel";
    size_t lab = strlen(label);
    open[0] = 0x03; /* DATA_CHANNEL_OPEN */
    open[1] = 0x00;
    open[8] = (uint8_t)((lab >> 8) & 0xFF);
    open[9] = (uint8_t)(lab & 0xFF);
    memcpy(open + 12, label, lab);
    struct sctp_sndinfo snd;
    memset(&snd, 0, sizeof(snd));
    snd.snd_sid = 0;
    snd.snd_ppid = htonl(50);
    cm_engine_usrsctp_lock();
    usrsctp_sendv(c->conn_sock, open, 12 + lab, NULL, 0, &snd, sizeof(snd), SCTP_SENDV_SNDINFO, 0);
    cm_engine_usrsctp_unlock();
    c->dc_open_sent = 1;
}

static int cam_send_dc(Camera *c, const uint8_t *data, size_t len) {
    if (!c->conn_sock) return 0;
    struct sctp_sndinfo snd;
    memset(&snd, 0, sizeof(snd));
    snd.snd_sid = 0;
    snd.snd_ppid = htonl(53);
    cm_engine_usrsctp_lock();
    ssize_t sent = usrsctp_sendv(c->conn_sock, data, len, NULL, 0, &snd, sizeof(snd), SCTP_SENDV_SNDINFO, 0);
    cm_engine_usrsctp_unlock();
    return sent == (ssize_t)len;
}

static void cam_send_rtp(Camera *c, uint8_t pt, bool marker, uint32_t ts, uint32_t ssrc,
                         const uint8_t *payload, size_t plen) {
    uint8_t pkt[1500];
    if (plen + 12 > 1400) return;
    pkt[0] = 0x80;
    pkt[1] = (uint8_t)((marker ? 0x80 : 0) | (pt & 0x7F));
    uint32_t seq = c->rtp_seq++;
    pkt[2] = (uint8_t)((seq >> 8) & 0xFF);
    pkt[3] = (uint8_t)(seq & 0xFF);
    pkt[4] = (uint8_t)((ts >> 24) & 0xFF);
    pkt[5] = (uint8_t)((ts >> 16) & 0xFF);
    pkt[6] = (uint8_t)((ts >> 8) & 0xFF);
    pkt[7] = (uint8_t)(ts & 0xFF);
    pkt[8] = (uint8_t)((ssrc >> 24) & 0xFF);
    pkt[9] = (uint8_t)((ssrc >> 16) & 0xFF);
    pkt[10] = (uint8_t)((ssrc >> 8) & 0xFF);
    pkt[11] = (uint8_t)(ssrc & 0xFF);
    memcpy(pkt + 12, payload, plen);
    int len = (int)(12 + plen);
    if (c->srtp_ready) {
        int prc = (int)srtp_protect(c->srtp_out, pkt, &len);
        if (prc != srtp_err_status_ok) {
            printf("  [CAM] srtp_protect failed rc=%d seq=%u\n", prc, seq);
            return;
        }
    }
    juice_send(c->juice, (const char *)pkt, (size_t)len);
}

/* Poll camera events once (blocking up to timeout_ms). */
static void cam_poll_once(Camera *c, int timeout_ms) {
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_nsec += (long)timeout_ms * 1000000L;
    if (ts.tv_nsec >= 1000000000L) { ts.tv_sec += 1; ts.tv_nsec -= 1000000000L; }
    pthread_mutex_lock(&c->m);
    if (c->qc == 0) pthread_cond_timedwait(&c->cv, &c->m, &ts);
    CamItem items[16];
    int n = 0;
    while (c->qc > 0 && n < 16) {
        items[n++] = c->q[c->qh];
        c->qh = (c->qh + 1) % CAM_Q_CAP;
        c->qc--;
    }
    pthread_mutex_unlock(&c->m);

    for (int i = 0; i < n; i++) {
        CamItem *it = &items[i];
        if (it->kind == 1) {
            c->juice_state = it->i0;
            if ((it->i0 == JUICE_STATE_CONNECTED || it->i0 == JUICE_STATE_COMPLETED) &&
                c->ssl_configured && !c->handshake_done) {
                cam_step_dtls(c);
            }
        } else if (it->kind == 2) {
            if (c->cand_count < 8) {
                memcpy(c->cands[c->cand_count], it->data, it->len);
                c->cands[c->cand_count][it->len] = 0;
                c->cand_count++;
            }
        } else if (it->kind == 0) {
            cam_handle_udp(c, it->data, it->len);
        }
    }

    /* DTLS retransmission timer */
    if (c->ssl_configured && !c->handshake_done && mbedtls_timing_get_delay(&c->timer) == 2) {
        cam_step_dtls(c);
    }

    /* SCTP server: accept + timers + DCEP OPEN */
    if (c->sctp_started) {
        cm_engine_usrsctp_lock();
        if (c->listen_sock && !c->conn_sock) {
            struct socket *accepted = usrsctp_accept(c->listen_sock, NULL, NULL);
            if (accepted) c->conn_sock = accepted;
        }
        uint64_t now = now_ms();
        uint32_t elapsed = (uint32_t)(now - c->last_sctp_tick_ms);
        if (elapsed > 100) elapsed = 100;
        if (elapsed > 0) {
            usrsctp_handle_timers(elapsed);
            c->last_sctp_tick_ms = now;
        }
        cm_engine_usrsctp_unlock();
        if (c->conn_sock && !c->dc_open_sent) {
            cam_send_dcep_open(c);
        }
    }
}

/* ============================ offer builder ============================ */

static void b64_encode(const uint8_t *in, size_t len, char *out, size_t out_cap) {
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t pos = 0;
    size_t i = 0;
    while (i + 3 <= len && pos + 5 < out_cap) {
        uint32_t v = ((uint32_t)in[i] << 16) | ((uint32_t)in[i + 1] << 8) | in[i + 2];
        out[pos++] = tbl[(v >> 18) & 63];
        out[pos++] = tbl[(v >> 12) & 63];
        out[pos++] = tbl[(v >> 6) & 63];
        out[pos++] = tbl[v & 63];
        i += 3;
    }
    if (i < len && pos + 5 < out_cap) {
        uint32_t v = (uint32_t)in[i] << 16;
        if (i + 1 < len) v |= (uint32_t)in[i + 1] << 8;
        out[pos++] = tbl[(v >> 18) & 63];
        out[pos++] = tbl[(v >> 12) & 63];
        out[pos++] = (i + 1 < len) ? tbl[(v >> 6) & 63] : '=';
        out[pos++] = '=';
    }
    out[pos] = 0;
}

static void cam_local_ice(Camera *c, char *ufrag, size_t ufrag_cap, char *pwd, size_t pwd_cap) {
    char desc[2048];
    memset(desc, 0, sizeof(desc));
    ufrag[0] = 0;
    pwd[0] = 0;
    if (juice_get_local_description(c->juice, desc, sizeof(desc)) != 0) return;
    const char *p = desc;
    while (*p) {
        const char *nl = strchr(p, '\n');
        size_t l = nl ? (size_t)(nl - p) : strlen(p);
        while (l > 0 && (p[l - 1] == '\r' || p[l - 1] == '\n')) l--;
        if (l > 12 && strncmp(p, "a=ice-ufrag:", 12) == 0) {
            size_t n = l - 12;
            if (n >= ufrag_cap) n = ufrag_cap - 1;
            memcpy(ufrag, p + 12, n);
            ufrag[n] = 0;
        } else if (l > 10 && strncmp(p, "a=ice-pwd:", 10) == 0) {
            size_t n = l - 10;
            if (n >= pwd_cap) n = pwd_cap - 1;
            memcpy(pwd, p + 10, n);
            pwd[n] = 0;
        }
        if (!nl) break;
        p = nl + 1;
    }
}

static void build_offer(Camera *c, const char *vps_b64, const char *sps_b64, const char *pps_b64,
                        char *out, size_t out_cap) {
    char ufrag[128], pwd[256];
    cam_local_ice(c, ufrag, sizeof(ufrag), pwd, sizeof(pwd));
    int pos = 0;
    pos += snprintf(out + pos, out_cap - pos,
        "v=0\r\n"
        "o=- 123456789 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0 1 2\r\n"
        "a=msid-semantic: WMS\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=ice-ufrag:%s\r\n"
        "a=ice-pwd:%s\r\n"
        "a=fingerprint:sha-256 %s\r\n"
        "a=setup:actpass\r\n"
        "a=mid:0\r\n"
        "a=sctp-port:5000\r\n"
        "a=max-message-size:262144\r\n",
        ufrag, pwd, c->fingerprint);
    for (int i = 0; i < c->cand_count && pos < (int)out_cap - 600; i++) {
        pos += snprintf(out + pos, out_cap - pos, "%s\r\n", c->cands[i]);
    }
    pos += snprintf(out + pos, out_cap - pos,
        "m=video 9 UDP/TLS/RTP/SAVPF %d\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:1\r\n"
        "a=recvonly\r\n"
        "a=rtcp-mux\r\n"
        "a=rtpmap:%d H265/90000\r\n"
        "a=fmtp:%d sprop-vps=%s;sprop-sps=%s;sprop-pps=%s\r\n"
        "a=rtcp-fb:%d nack pli\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF %d\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:2\r\n"
        "a=recvonly\r\n"
        "a=rtcp-mux\r\n"
        "a=rtpmap:%d opus/48000/2\r\n"
        "a=fmtp:%d minptime=10;useinbandfec=1\r\n",
        VIDEO_PT, VIDEO_PT, VIDEO_PT, vps_b64, sps_b64, pps_b64, VIDEO_PT,
        AUDIO_PT, AUDIO_PT, AUDIO_PT);
    (void)pos;
}

static void answer_remote_ice(const char *answer, char *ufrag, size_t ufrag_cap, char *pwd, size_t pwd_cap) {
    ufrag[0] = 0;
    pwd[0] = 0;
    const char *p = answer;
    while (p && *p) {
        const char *nl = strchr(p, '\n');
        size_t l = nl ? (size_t)(nl - p) : strlen(p);
        while (l > 0 && (p[l - 1] == '\r' || p[l - 1] == '\n')) l--;
        if (l > 12 && strncmp(p, "a=ice-ufrag:", 12) == 0) {
            size_t n = l - 12;
            if (n >= ufrag_cap) n = ufrag_cap - 1;
            memcpy(ufrag, p + 12, n);
            ufrag[n] = 0;
        } else if (l > 10 && strncmp(p, "a=ice-pwd:", 10) == 0) {
            size_t n = l - 10;
            if (n >= pwd_cap) n = pwd_cap - 1;
            memcpy(pwd, p + 10, n);
            pwd[n] = 0;
        }
        if (!nl) break;
        p = nl + 1;
    }
}

/* ============================ test steps ============================ */

static Harness g_h;

typedef int (*PredFn)(void);

static int cam_wait(PredFn pred, int timeout_ms, const char *what) {
    uint64_t deadline = now_ms() + (uint64_t)timeout_ms;
    while (now_ms() < deadline) {
        /* move engine local candidates to camera */
        for (;;) {
            char cand[256];
            int have = 0;
            pthread_mutex_lock(&g_h.m);
            if (g_h.cand_count > 0) {
                strcpy(cand, g_h.cands[0]);
                for (int i = 1; i < g_h.cand_count; i++) strcpy(g_h.cands[i - 1], g_h.cands[i]);
                g_h.cand_count--;
                have = 1;
            }
            pthread_mutex_unlock(&g_h.m);
            if (!have) break;
            juice_add_remote_candidate(g_cam.juice, cand);
            printf("  [ICE] added engine candidate to camera: %.40s...\n", cand);
        }
        cam_poll_once(&g_cam, 5);
        if (pred()) {
            printf("[PASS] %s\n", what);
            return 1;
        }
    }
    printf("[FAIL] timeout waiting for %s (state=%d ice=%d dtls=%d ready=%d dc_open=%d)\n",
           what, g_h.state, g_h.saw_ice, g_h.saw_dtls, g_h.saw_ready, g_h.saw_dc_open);
    return 0;
}

static int pred_dc_open(void) {
    pthread_mutex_lock(&g_h.m);
    int r = g_h.saw_dc_open && g_cam.dc_ack_received;
    pthread_mutex_unlock(&g_h.m);
    return r;
}

static int pred_dc_rx_count_ge(int n) {
    pthread_mutex_lock(&g_h.m);
    int r = g_h.dc_rx_count >= n;
    pthread_mutex_unlock(&g_h.m);
    return r;
}

static int g_target_au = 0;
static int pred_au_ge(void) {
    pthread_mutex_lock(&g_h.m);
    int r = g_h.au_count >= g_target_au;
    pthread_mutex_unlock(&g_h.m);
    return r;
}

static int pred_vid_cfg(void) {
    pthread_mutex_lock(&g_h.m);
    int r = g_h.vid_cfg_count >= 1;
    pthread_mutex_unlock(&g_h.m);
    return r;
}

static int g_target_audio = 0;
static int pred_audio_ge(void) {
    pthread_mutex_lock(&g_h.m);
    int r = g_h.audio_level_count >= g_target_audio;
    pthread_mutex_unlock(&g_h.m);
    return r;
}

static uint8_t g_expected_dc1[1234];
static int pred_dc1(void) {
    pthread_mutex_lock(&g_h.m);
    int r = g_h.dc_rx_count >= 1 && g_h.dc_rx_len == sizeof(g_expected_dc1) &&
            memcmp(g_h.dc_rx, g_expected_dc1, sizeof(g_expected_dc1)) == 0;
    pthread_mutex_unlock(&g_h.m);
    return r;
}

static int pred_cam_rx_ge(size_t len) {
    return g_cam.rx_len >= len;
}

int main(void) {
    setbuf(stdout, NULL);
    printf("=== cm_device_selftest (loopback WebRTC/Opus/H265) ===\n");
    memset(&g_h, 0, sizeof(g_h));
    memset(&g_cam, 0, sizeof(g_cam));
    pthread_mutex_init(&g_h.m, NULL);
    pthread_mutex_init(&g_cam.m, NULL);
    pthread_cond_init(&g_cam.cv, NULL);

    CMWebRtcCallbacks cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.user = &g_h;
    cbs.on_local_candidate = h_on_local_candidate;
    cbs.on_dc_open = h_on_dc_open;
    cbs.on_dc_data = h_on_dc_data;
    cbs.on_dc_close = h_on_dc_close;
    cbs.on_state = h_on_state;
    cbs.on_video_config = h_on_video_config;
    cbs.on_stream_reset = h_on_stream_reset;
    cbs.on_access_unit = h_on_access_unit;
    cbs.on_audio_levels = h_on_audio_levels;
    cbs.on_audio_output_state = h_on_audio_output_state;
    cbs.on_stats_tick = h_on_stats_tick;
    cbs.on_diag_event = h_on_diag_event;

    cm_engine_set_foreign_send_cb(cam_send_dispatch);
    CMWebRtcEngine *eng = cm_engine_create(&cbs);
    if (!eng) { printf("[FAIL] cm_engine_create\n"); return 1; }
    cm_engine_set_monitor_volume(eng, 0.0f); /* keep test silent on speaker */

    uint64_t t0 = now_ms();
    if (!cm_engine_prepare_peer(eng)) { printf("[FAIL] prepare_peer\n"); return 1; }
    printf("[PASS] prepare_peer (%llu ms, RSA 2048 cert + libjuice agent)\n",
           (unsigned long long)(now_ms() - t0));

    /* --- camera agent --- */
    juice_config_t jc;
    memset(&jc, 0, sizeof(jc));
    jc.concurrency_mode = JUICE_CONCURRENCY_MODE_POLL;
    jc.bind_address = "0.0.0.0";
    jc.cb_state_changed = cam_juice_state_cb;
    jc.cb_candidate = cam_juice_cand_cb;
    jc.cb_recv = cam_juice_recv_cb;
    jc.user_ptr = &g_cam;
    g_cam.juice = juice_create(&jc);
    if (!g_cam.juice) { printf("[FAIL] camera juice_create\n"); return 1; }
    if (cam_dtls_setup(&g_cam) != 0) { printf("[FAIL] camera dtls setup\n"); return 1; }

    juice_gather_candidates(g_cam.juice);
    uint64_t gdeadline = now_ms() + 3000;
    while (g_cam.cand_count == 0 && now_ms() < gdeadline) cam_poll_once(&g_cam, 10);
    printf("camera candidates: %d (%s)\n", g_cam.cand_count, g_cam.cand_count ? g_cam.cands[0] : "none");
    if (g_cam.cand_count == 0) { printf("[FAIL] camera candidates empty\n"); return 1; }

    /* HEVC parameter set NALs (raw, no start code) */
    uint8_t vps[] = { 0x40, 0x01, 0x0C, 0x01, 0xFF, 0xFF, 0x01, 0x60 };
    uint8_t sps[] = { 0x42, 0x01, 0x01, 0x01, 0x60, 0x00, 0x00, 0x03 };
    uint8_t pps[] = { 0x44, 0x01, 0xC1, 0x72, 0xB4, 0x62 };
    char vps_b64[64], sps_b64[64], pps_b64[64];
    b64_encode(vps, sizeof(vps), vps_b64, sizeof(vps_b64));
    b64_encode(sps, sizeof(sps), sps_b64, sizeof(sps_b64));
    b64_encode(pps, sizeof(pps), pps_b64, sizeof(pps_b64));

    char offer[8192];
    build_offer(&g_cam, vps_b64, sps_b64, pps_b64, offer, sizeof(offer));

    char *answer = cm_engine_handle_offer(eng, offer, 0);
    if (!answer) { printf("[FAIL] handle_offer returned NULL\n"); return 1; }
    printf("--- ANSWER ---\n%s--- END ANSWER ---\n", answer);
    if (!strstr(answer, "a=setup:active") || !strstr(answer, "a=recvonly") ||
        !strstr(answer, "a=rtpmap:96 H265/90000") || !strstr(answer, "a=rtpmap:111 opus/48000/2") ||
        !strstr(answer, "a=sctp-port:5000") || !strstr(answer, "a=group:BUNDLE 0 1 2") ||
        !strstr(answer, vps_b64) || !strstr(answer, " 2 IN IP4 127.0.0.1")) {
        printf("[FAIL] SDP answer content mismatch\n");
        return 1;
    }
    printf("[PASS] SDP answer content (setup:active, BUNDLE 0 1 2, H265 sprop echo, OPUS, version 2)\n");

    /* verify on_video_config was emitted from offer sprop */
    if (!pred_vid_cfg()) { printf("[FAIL] on_video_config not fired\n"); return 1; }
    pthread_mutex_lock(&g_h.m);
    int cfg_ok = g_h.vid_cfg_codec == 2 && g_h.vid_cfg_vps_len == sizeof(vps) &&
                 memcmp(g_h.vid_cfg_vps, vps, sizeof(vps)) == 0 &&
                 g_h.vid_cfg_sps_len == sizeof(sps) && memcmp(g_h.vid_cfg_sps, sps, sizeof(sps)) == 0 &&
                 g_h.vid_cfg_pps_len == sizeof(pps) && memcmp(g_h.vid_cfg_pps, pps, sizeof(pps)) == 0;
    pthread_mutex_unlock(&g_h.m);
    if (!cfg_ok) { printf("[FAIL] video config mismatch\n"); return 1; }
    printf("[PASS] on_video_config HEVC sprop (vps=%zu sps=%zu pps=%zu)\n", sizeof(vps), sizeof(sps), sizeof(pps));

    /* camera applies answer ICE credentials + engine candidates; engine got camera inline candidates */
    char rem_ufrag[128], rem_pwd[256];
    answer_remote_ice(answer, rem_ufrag, sizeof(rem_ufrag), rem_pwd, sizeof(rem_pwd));
    char rdesc[512];
    snprintf(rdesc, sizeof(rdesc), "a=ice-ufrag:%s\r\na=ice-pwd:%s\r\n", rem_ufrag, rem_pwd);
    juice_set_remote_description(g_cam.juice, rdesc);
    free(answer);

    if (!cam_wait(pred_dc_open, 12000, "ICE + DTLS + SCTP + DCEP DataChannel open")) {
        printf("  cam state=%d handshake=%d sctp=%d conn_sock=%d ack=%d engine state=%d\n",
               g_cam.juice_state, g_cam.handshake_done, g_cam.sctp_started,
               g_cam.conn_sock != NULL, g_cam.dc_ack_received, g_h.state);
        return 1;
    }

    /* --- DataChannel payload tests --- */
    for (size_t i = 0; i < sizeof(g_expected_dc1); i++) g_expected_dc1[i] = (uint8_t)(i * 7 + 3);
    if (!cam_send_dc(&g_cam, g_expected_dc1, sizeof(g_expected_dc1))) { printf("[FAIL] cam_send_dc\n"); return 1; }
    if (!cam_wait(pred_dc1, 4000, "camera -> engine DataChannel 1234B (fragmented > SCTP_MAXSEG 1000)")) return 1;

    uint8_t eng_msg[2500];
    for (size_t i = 0; i < sizeof(eng_msg); i++) eng_msg[i] = (uint8_t)(i * 13 + 1);
    if (!cm_engine_send_dc(eng, eng_msg, sizeof(eng_msg))) { printf("[FAIL] cm_engine_send_dc\n"); return 1; }
    uint64_t dl = now_ms() + 3000;
    while (g_cam.rx_len != sizeof(eng_msg) && now_ms() < dl) cam_poll_once(&g_cam, 5);
    if (g_cam.rx_len != sizeof(eng_msg) || memcmp(g_cam.rx_data, eng_msg, sizeof(eng_msg)) != 0) {
        printf("[FAIL] engine -> camera DataChannel 2500B (rx_len=%zu)\n", g_cam.rx_len);
        return 1;
    }
    printf("[PASS] engine -> camera DataChannel 2500B (fragmented, byte-exact)\n");
    if (!cm_engine_send_dc(eng, (const uint8_t *)"PING", 4)) { printf("[FAIL] send small\n"); return 1; }
    dl = now_ms() + 3000;
    while (g_cam.rx_len != 4 && now_ms() < dl) cam_poll_once(&g_cam, 5);
    if (g_cam.rx_len != 4 || memcmp(g_cam.rx_data, "PING", 4) != 0) { printf("[FAIL] PING not received\n"); return 1; }
    printf("[PASS] engine -> camera DataChannel small message\n");

    /* --- H.265 RTP -> AU --- */
    uint8_t idr[18];
    idr[0] = (uint8_t)(19 << 1);
    idr[1] = 0x01;
    for (int i = 2; i < 18; i++) idr[i] = (uint8_t)(0xA0 + i);
    g_cam.rtp_ts = 90000;
    cam_send_rtp(&g_cam, VIDEO_PT, true, g_cam.rtp_ts, VIDEO_SSRC, idr, sizeof(idr));
    g_target_au = 1;
    if (!cam_wait(pred_au_ge, 3000, "H.265 IDR RTP -> AU assembled")) return 1;

    pthread_mutex_lock(&g_h.m);
    size_t expect_len = (4 + sizeof(vps)) + (4 + sizeof(sps)) + (4 + sizeof(pps)) + (4 + sizeof(idr));
    int au_ok = g_h.au_codec == 2 && g_h.kf_count == 1 && g_h.last_au_len == expect_len &&
                g_h.last_au[0] == 0 && g_h.last_au[1] == 0 && g_h.last_au[2] == 0 && g_h.last_au[3] == 1 &&
                g_h.last_au[4] == vps[0] &&
                memcmp(g_h.last_au + 4 + sizeof(vps), (const uint8_t *)"\x00\x00\x00\x01", 4) == 0 &&
                memcmp(g_h.last_au + 8 + sizeof(vps), sps, sizeof(sps)) == 0 &&
                memcmp(g_h.last_au + 8 + sizeof(vps) + 4 + sizeof(sps), pps, sizeof(pps)) == 0 &&
                memcmp(g_h.last_au + expect_len - sizeof(idr), idr, sizeof(idr)) == 0 &&
                g_h.last_au_pts == 1000000ULL;
    pthread_mutex_unlock(&g_h.m);
    if (!au_ok) {
        pthread_mutex_lock(&g_h.m);
        printf("[FAIL] HEVC AU content (len=%zu expect=%zu codec=%d kf=%d pts=%llu)\n",
               g_h.last_au_len, expect_len, g_h.au_codec, g_h.kf_count, (unsigned long long)g_h.last_au_pts);
        for (size_t z = 0; z < g_h.last_au_len && z < 64; z++) printf("%02x%s", g_h.last_au[z], (z % 16 == 15) ? "\n" : " ");
        printf("\n");
        pthread_mutex_unlock(&g_h.m);
        return 1;
    }
    printf("[PASS] H.265 IDR AU = sprop(VPS+SPS+PPS) + IDR Annex-B, len=%zu, keyframe, pts=1s\n", expect_len);

    /* P frame */
    uint8_t pnal[14];
    pnal[0] = (uint8_t)(1 << 1);
    pnal[1] = 0x01;
    for (int i = 2; i < 14; i++) pnal[i] = (uint8_t)(0x50 + i);
    g_cam.rtp_ts = 93000;
    cam_send_rtp(&g_cam, VIDEO_PT, true, g_cam.rtp_ts, VIDEO_SSRC, pnal, sizeof(pnal));
    g_target_au = 2;
    if (!cam_wait(pred_au_ge, 2000, "H.265 P-frame AU")) return 1;
    pthread_mutex_lock(&g_h.m);
    int p_ok = g_h.kf_count == 1 && g_h.last_au_len == 4 + sizeof(pnal) &&
               memcmp(g_h.last_au + 4, pnal, sizeof(pnal)) == 0;
    pthread_mutex_unlock(&g_h.m);
    if (!p_ok) { printf("[FAIL] P-frame AU mismatch\n"); return 1; }
    printf("[PASS] H.265 P-frame AU (no sprop, non-keyframe)\n");

    /* Reordered pair: send seq N+1 before seq N */
    uint32_t next_seq = g_cam.rtp_seq;
    uint8_t pa[14], pb[14];
    pa[0] = pb[0] = (uint8_t)(1 << 1);
    pa[1] = pb[1] = 0x01;
    for (int i = 2; i < 14; i++) { pa[i] = (uint8_t)(0x10 + i); pb[i] = (uint8_t)(0x20 + i); }
    g_cam.rtp_seq = next_seq + 1;
    cam_send_rtp(&g_cam, VIDEO_PT, true, 100000, VIDEO_SSRC, pb, sizeof(pb));
    g_cam.rtp_seq = next_seq;
    cam_send_rtp(&g_cam, VIDEO_PT, true, 97000, VIDEO_SSRC, pa, sizeof(pa));
    g_cam.rtp_seq = next_seq + 2;
    g_target_au = 4;
    if (!cam_wait(pred_au_ge, 3000, "reordered RTP pair recovered")) return 1;
    pthread_mutex_lock(&g_h.m);
    int reorder_ok = g_h.last_au_pts == (100000ULL * 1000000ULL) / 90000ULL &&
                     memcmp(g_h.last_au + 4, pb, sizeof(pb)) == 0 && g_h.kf_count == 1;
    pthread_mutex_unlock(&g_h.m);
    if (!reorder_ok) { printf("[FAIL] reordered AU order/content (pts=%llu)\n", (unsigned long long)g_h.last_au_pts); return 1; }
    printf("[PASS] reordered RTP pair delivered in sequence (A then B)\n");

    /* --- PLI --- */
    for (int i = 0; i < 100 && g_cam.pli_count == 0; i++) {
        cm_engine_request_keyframe(eng);
        cam_poll_once(&g_cam, 10);
    }
    if (g_cam.pli_count < 1) { printf("[FAIL] PLI not received by camera\n"); return 1; }
    printf("[PASS] RTCP PLI protected (SRTCP) and received by camera (count=%d)\n", g_cam.pli_count);

    /* --- Opus audio --- */
    int oerr = 0;
    OpusEncoder *enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &oerr);
    if (!enc || oerr != OPUS_OK) { printf("[FAIL] opus encoder\n"); return 1; }
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(64000));
    float pcm[960 * 2];
    uint8_t opkt[512];
    g_cam.rtp_ts = 500000;
    for (int f = 0; f < 8; f++) {
        for (int i = 0; i < 960; i++) {
            double t = (double)(f * 960 + i) / 48000.0;
            pcm[i * 2] = (float)(0.1 * sin(2.0 * 3.14159265358979 * 440.0 * t));
            pcm[i * 2 + 1] = (float)(0.1 * sin(2.0 * 3.14159265358979 * 660.0 * t));
        }
        int n = opus_encode_float(enc, pcm, 960, opkt, (opus_int32)sizeof(opkt));
        if (n <= 0) { printf("[FAIL] opus encode\n"); return 1; }
        cam_send_rtp(&g_cam, AUDIO_PT, true, g_cam.rtp_ts, AUDIO_SSRC, opkt, (size_t)n);
        g_cam.rtp_ts += 960;
    }
    opus_encoder_destroy(enc);
    g_target_audio = 8;
    if (!cam_wait(pred_audio_ge, 3000, "Opus RTP -> decode -> audio levels")) return 1;
    pthread_mutex_lock(&g_h.m);
    float lpeak = g_h.last_l_peak, rpeak = g_h.last_r_peak, lrms = g_h.last_l_rms, rrms = g_h.last_r_rms;
    pthread_mutex_unlock(&g_h.m);
    printf("  audio levels: L peak=%.1f dBFS rms=%.1f | R peak=%.1f dBFS rms=%.1f\n", lpeak, lrms, rpeak, rrms);
    if (lpeak < -40.0f || rpeak < -40.0f || lrms < -50.0f || rrms < -50.0f) {
        printf("[FAIL] audio levels too low / silent\n");
        return 1;
    }
    printf("[PASS] Opus 48kHz stereo decode + Peak/RMS dBFS metering\n");

    /* --- stats / diag --- */
    double stats[CM_STAT_COUNT];
    cm_engine_get_pipeline_stats(eng, stats);
    printf("  stats: udp=%.0f srtpOk=%.0f srtpFail=%.0f rtpVideo=%.0f gaps=%.0f reord=%.0f dup=%.0f | auOk=%.0f auInc=%.0f auWait=%.0f pli=%.0f | audioRx=%.0f und=%.0f ovr=%.0f | vKbps=%.1f aKbps=%.1f codec=%.0f\n",
           stats[CM_STAT_UDP_RX], stats[CM_STAT_SRTP_OK], stats[CM_STAT_SRTP_FAIL],
           stats[CM_STAT_RTP_VIDEO_RX], stats[CM_STAT_RTP_SEQ_GAPS], stats[CM_STAT_RTP_REORDERED],
           stats[CM_STAT_RTP_DUPLICATES], stats[CM_STAT_AU_ASSEMBLED_OK],
           stats[CM_STAT_AU_DROPPED_INCOMPLETE], stats[CM_STAT_AU_DROPPED_WAITING_IRAP],
           stats[CM_STAT_PLI_SENT], stats[CM_STAT_AUDIO_FRAMES_RX], stats[CM_STAT_AUDIO_UNDERRUNS],
           stats[CM_STAT_AUDIO_OVERRUNS], stats[CM_STAT_VIDEO_BITRATE_KBPS],
           stats[CM_STAT_AUDIO_BITRATE_KBPS], stats[CM_STAT_ACTIVE_VIDEO_CODEC]);
    if (stats[CM_STAT_UDP_RX] < 10 || stats[CM_STAT_SRTP_OK] < 10 || stats[CM_STAT_SRTP_FAIL] != 0 ||
        stats[CM_STAT_RTP_VIDEO_RX] < 4 || stats[CM_STAT_RTP_REORDERED] < 1 ||
        stats[CM_STAT_AU_ASSEMBLED_OK] < 4 || stats[CM_STAT_AUDIO_FRAMES_RX] < 8 ||
        stats[CM_STAT_ACTIVE_VIDEO_CODEC] != 2) {
        printf("[FAIL] pipeline stats unexpected\n");
        return 1;
    }
    int64_t diag[CM_DIAG_COUNT];
    cm_engine_consume_diag(eng, diag);
    if (diag[CM_DIAG_AU_COUNT] < 4 || diag[CM_DIAG_MAX_AU_BYTES] < 10) {
        printf("[FAIL] diag snapshot unexpected\n");
        return 1;
    }
    printf("[PASS] pipeline stats + diag snapshot (auCount=%lld maxAuBytes=%lld)\n",
           (long long)diag[CM_DIAG_AU_COUNT], (long long)diag[CM_DIAG_MAX_AU_BYTES]);

    /* --- renegotiation keeping DataChannel open --- */
    cm_engine_prepare_renegotiation(eng);
    cam_poll_once(&g_cam, 5);
    /* re-send same offer (as camera would for 30P->60P switch) */
    char offer2[8192];
    build_offer(&g_cam, vps_b64, sps_b64, pps_b64, offer2, sizeof(offer2));
    char *answer2 = cm_engine_handle_offer(eng, offer2, 4242);
    if (!answer2) { printf("[FAIL] renegotiation answer NULL\n"); return 1; }
    if (!strstr(answer2, " 3 IN IP4 127.0.0.1")) {
        printf("[FAIL] renegotiation answer version not incremented\n");
        free(answer2);
        return 1;
    }
    free(answer2);
    pthread_mutex_lock(&g_h.m);
    int reset_seen = g_h.stream_reset_count >= 1;
    pthread_mutex_unlock(&g_h.m);
    if (!reset_seen) { printf("[FAIL] on_stream_reset not fired\n"); return 1; }
    /* DC must still work after renegotiation */
    g_cam.rx_len = 0;
    if (!cm_engine_send_dc(eng, (const uint8_t *)"POST_RENEG", 10)) { printf("[FAIL] send after reneg\n"); return 1; }
    dl = now_ms() + 3000;
    while (g_cam.rx_len != 10 && now_ms() < dl) cam_poll_once(&g_cam, 5);
    if (g_cam.rx_len != 10 || memcmp(g_cam.rx_data, "POST_RENEG", 10) != 0) {
        printf("[FAIL] DataChannel broken after renegotiation (rx_len=%zu)\n", g_cam.rx_len);
        return 1;
    }
    /* new stream with reset seq=1 and an IDR */
    g_cam.rtp_seq = 1;
    uint8_t idr2[20];
    idr2[0] = (uint8_t)(19 << 1);
    idr2[1] = 0x01;
    for (int i = 2; i < 20; i++) idr2[i] = (uint8_t)(0x77 + i);
    int au_before;
    pthread_mutex_lock(&g_h.m);
    au_before = g_h.au_count;
    pthread_mutex_unlock(&g_h.m);
    cam_send_rtp(&g_cam, VIDEO_PT, true, 150000, 0x55556666u, idr2, sizeof(idr2));
    uint64_t rdl = now_ms() + 3000;
    while (now_ms() < rdl) {
        cam_poll_once(&g_cam, 5);
        pthread_mutex_lock(&g_h.m);
        int got = g_h.au_count > au_before;
        pthread_mutex_unlock(&g_h.m);
        if (got) break;
    }
    pthread_mutex_lock(&g_h.m);
    int reneg_au = g_h.au_count > au_before && g_h.kf_count >= 2;
    pthread_mutex_unlock(&g_h.m);
    if (!reneg_au) {
        double rs[CM_STAT_COUNT];
        cm_engine_get_pipeline_stats(eng, rs);
        int64_t rd[CM_DIAG_COUNT];
        cm_engine_consume_diag(eng, rd);
        printf("[FAIL] new stream IDR after renegotiation not assembled: au_before=%d au_now=%d kf=%d | udp=%.0f srtpOk=%.0f srtpFail=%.0f rtpVideo=%.0f gaps=%.0f auOk=%.0f auWait=%.0f | diagSrtpFail=%lld replayOld=%lld ssrcChg=%lld\n",
               au_before, g_h.au_count, g_h.kf_count, rs[CM_STAT_UDP_RX], rs[CM_STAT_SRTP_OK], rs[CM_STAT_SRTP_FAIL],
               rs[CM_STAT_RTP_VIDEO_RX], rs[CM_STAT_RTP_SEQ_GAPS], rs[CM_STAT_AU_ASSEMBLED_OK], rs[CM_STAT_AU_DROPPED_WAITING_IRAP],
               (long long)rd[CM_DIAG_SRTP_FAIL_COUNT], (long long)rd[CM_DIAG_SRTP_REPLAY_OLD_COUNT], (long long)rd[CM_DIAG_SSRC_CHANGES]);
        return 1;
    }
    printf("[PASS] renegotiation: answer version 3, stream reset, DC kept open, new IDR assembled\n");

    /* --- close --- */
    cm_engine_close_dc(eng);
    pthread_mutex_lock(&g_h.m);
    int dc_closed = g_h.saw_dc_close;
    pthread_mutex_unlock(&g_h.m);
    if (!dc_closed) { printf("[FAIL] on_dc_close not fired\n"); return 1; }
    cm_engine_close_pc(eng);
    pthread_mutex_lock(&g_h.m);
    int disc = g_h.saw_disconnected;
    pthread_mutex_unlock(&g_h.m);
    if (!disc) { printf("[FAIL] DISCONNECTED state not fired\n"); return 1; }
    cm_engine_destroy(eng);

    cm_engine_usrsctp_lock();
    if (g_cam.conn_sock) usrsctp_close(g_cam.conn_sock);
    if (g_cam.listen_sock) usrsctp_close(g_cam.listen_sock);
    cm_engine_usrsctp_unlock();
    juice_destroy(g_cam.juice);
    printf("[PASS] close DataChannel -> close PeerConnection -> destroy\n");

    printf("=== DEVICE SELFTEST PASSED ===\n");
    return 0;
}
