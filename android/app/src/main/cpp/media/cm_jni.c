/*
 * cm_jni.c — JNI bridge for com.dsh.cinemonitor.media.NativeWebRtc.
 *
 * Threading: native engine callbacks are invoked on the engine event thread (attached once lazily)
 * and forwarded to static Kotlin methods on NativeWebRtc, which dispatch to the MediaEngine
 * implementation.
 */
#include <jni.h>
#include <mbedtls/version.h>
#include <opus.h>
#include <pthread.h>
#include <srtp.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#include "cm_sdp.h"
#include "cm_audio.h"
#include "cm_webrtc_engine.h"
#include "CMRTPDepacketizer.h"

#define CM_MEDIA_VERSION "0.4.4-media"

static JavaVM *g_vm = NULL;
static jclass g_cls = NULL;
static jmethodID g_onLocalIceCandidate = NULL;
static jmethodID g_onDcOpen = NULL;
static jmethodID g_onDcData = NULL;
static jmethodID g_onDcClose = NULL;
static jmethodID g_onState = NULL;
static jmethodID g_onVideoConfig = NULL;
static jmethodID g_onStreamReset = NULL;
static jmethodID g_onAccessUnit = NULL;
static jmethodID g_onAudioLevels = NULL;
static jmethodID g_onAudioOutputState = NULL;
static jmethodID g_onStatsTick = NULL;
static jmethodID g_onDiagEvent = NULL;

static pthread_mutex_t g_engine_lock = PTHREAD_MUTEX_INITIALIZER;
static CMWebRtcEngine *g_engine = NULL;
static int g_engine_token = 1;

static __thread bool tls_jni_attached = false;

static JNIEnv *jni_env(void) {
    if (!g_vm) return NULL;
    JNIEnv *env = NULL;
    jint rc = (*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6);
    if (rc == JNI_OK && env) return env;
    if (rc == JNI_EDETACHED) {
        if ((*g_vm)->AttachCurrentThread(g_vm, &env, NULL) == JNI_OK) {
            tls_jni_attached = true;
            return env;
        }
    }
    return NULL;
}

static void jni_clear_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
}

static jbyteArray jni_byte_array(JNIEnv *env, const uint8_t *data, size_t len) {
    if (len == 0) len = 0;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (!arr) return NULL;
    if (len > 0 && data) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
    }
    return arr;
}

/* ---------------------------- callbacks (event thread) ---------------------------- */

static void jni_on_local_candidate(void *user, const char *candidate, const char *mid, int mline) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onLocalIceCandidate) return;
    jstring jcand = (*env)->NewStringUTF(env, candidate ? candidate : "");
    jstring jmid = mid ? (*env)->NewStringUTF(env, mid) : NULL;
    if (jcand) {
        (*env)->CallStaticVoidMethod(env, g_cls, g_onLocalIceCandidate, jcand, jmid, (jint)mline);
        jni_clear_exception(env);
        (*env)->DeleteLocalRef(env, jcand);
    }
    if (jmid) (*env)->DeleteLocalRef(env, jmid);
}

static void jni_on_dc_open(void *user) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onDcOpen) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_onDcOpen);
    jni_clear_exception(env);
}

static void jni_on_dc_data(void *user, const uint8_t *data, size_t len) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onDcData) return;
    jbyteArray arr = jni_byte_array(env, data, len);
    if (!arr) { jni_clear_exception(env); return; }
    (*env)->CallStaticVoidMethod(env, g_cls, g_onDcData, arr);
    jni_clear_exception(env);
    (*env)->DeleteLocalRef(env, arr);
}

static void jni_on_dc_close(void *user) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onDcClose) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_onDcClose);
    jni_clear_exception(env);
}

static void jni_on_state(void *user, int state) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onState) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_onState, (jint)state);
    jni_clear_exception(env);
}

static void jni_on_video_config(void *user, int codec,
                                const uint8_t *vps, size_t vps_len,
                                const uint8_t *sps, size_t sps_len,
                                const uint8_t *pps, size_t pps_len) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onVideoConfig) return;
    jbyteArray jvps = (vps && vps_len > 0) ? jni_byte_array(env, vps, vps_len) : NULL;
    jbyteArray jsps = jni_byte_array(env, sps, sps_len);
    jbyteArray jpps = jni_byte_array(env, pps, pps_len);
    if (jsps && jpps) {
        (*env)->CallStaticVoidMethod(env, g_cls, g_onVideoConfig, (jint)codec, jvps, jsps, jpps);
        jni_clear_exception(env);
    }
    if (jvps) (*env)->DeleteLocalRef(env, jvps);
    if (jsps) (*env)->DeleteLocalRef(env, jsps);
    if (jpps) (*env)->DeleteLocalRef(env, jpps);
}

static void jni_on_stream_reset(void *user) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onStreamReset) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_onStreamReset);
    jni_clear_exception(env);
}

static void jni_on_access_unit(void *user, const uint8_t *data, size_t len,
                               uint64_t pts_us, bool keyframe, int codec) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onAccessUnit || !data || len == 0) return;
    uint8_t *copy = (uint8_t *)malloc(len);
    if (!copy) return;
    memcpy(copy, data, len);
    jobject buf = (*env)->NewDirectByteBuffer(env, copy, (jlong)len);
    if (!buf) {
        free(copy);
        jni_clear_exception(env);
        return;
    }
    (*env)->CallStaticVoidMethod(env, g_cls, g_onAccessUnit, buf, (jlong)pts_us,
                                 (jboolean)(keyframe ? JNI_TRUE : JNI_FALSE), (jint)codec);
    if ((*env)->ExceptionCheck(env)) {
        /* Kotlin callback threw before taking ownership: free to avoid leak. */
        (*env)->ExceptionClear(env);
        free(copy);
    }
    (*env)->DeleteLocalRef(env, buf);
}

static void jni_on_audio_levels(void *user, float l_peak, float r_peak, float l_rms, float r_rms,
                                bool l_clip, bool r_clip, uint64_t ts_ms) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onAudioLevels) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_onAudioLevels,
                                 (jfloat)l_peak, (jfloat)r_peak, (jfloat)l_rms, (jfloat)r_rms,
                                 (jboolean)(l_clip ? JNI_TRUE : JNI_FALSE),
                                 (jboolean)(r_clip ? JNI_TRUE : JNI_FALSE),
                                 (jlong)ts_ms);
    jni_clear_exception(env);
}

static void jni_on_audio_output_state(void *user, bool active) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onAudioOutputState) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_onAudioOutputState,
                                 (jboolean)(active ? JNI_TRUE : JNI_FALSE));
    jni_clear_exception(env);
}

static void jni_on_stats_tick(void *user, const double *stats) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onStatsTick) return;
    jdoubleArray arr = (*env)->NewDoubleArray(env, CM_STAT_COUNT);
    if (!arr) { jni_clear_exception(env); return; }
    (*env)->SetDoubleArrayRegion(env, arr, 0, CM_STAT_COUNT, (const jdouble *)stats);
    (*env)->CallStaticVoidMethod(env, g_cls, g_onStatsTick, arr);
    jni_clear_exception(env);
    (*env)->DeleteLocalRef(env, arr);
}

static void jni_on_diag_event(void *user, const char *message) {
    (void)user;
    JNIEnv *env = jni_env();
    if (!env || !g_cls || !g_onDiagEvent || !message) return;
    jstring jmsg = (*env)->NewStringUTF(env, message);
    if (!jmsg) { jni_clear_exception(env); return; }
    (*env)->CallStaticVoidMethod(env, g_cls, g_onDiagEvent, jmsg);
    jni_clear_exception(env);
    (*env)->DeleteLocalRef(env, jmsg);
}

static void jni_on_thread_exit(void *user) {
    (void)user;
    if (g_vm && tls_jni_attached) {
        (*g_vm)->DetachCurrentThread(g_vm);
        tls_jni_attached = false;
    }
}

static CMWebRtcEngine *create_engine_locked(void) {
    CMWebRtcCallbacks cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.user = &g_engine_token;
    cbs.on_local_candidate = jni_on_local_candidate;
    cbs.on_dc_open = jni_on_dc_open;
    cbs.on_dc_data = jni_on_dc_data;
    cbs.on_dc_close = jni_on_dc_close;
    cbs.on_state = jni_on_state;
    cbs.on_video_config = jni_on_video_config;
    cbs.on_stream_reset = jni_on_stream_reset;
    cbs.on_access_unit = jni_on_access_unit;
    cbs.on_audio_levels = jni_on_audio_levels;
    cbs.on_audio_output_state = jni_on_audio_output_state;
    cbs.on_stats_tick = jni_on_stats_tick;
    cbs.on_diag_event = jni_on_diag_event;
    cbs.on_thread_exit = jni_on_thread_exit;
    return cm_engine_create(&cbs);
}

/* ---------------------------- JNI_OnLoad ---------------------------- */

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "com/dsh/cinemonitor/media/NativeWebRtc");
    if (cls) {
        g_cls = (jclass)(*env)->NewGlobalRef(env, cls);
        (*env)->DeleteLocalRef(env, cls);
    }
    if (g_cls) {
        g_onLocalIceCandidate = (*env)->GetStaticMethodID(env, g_cls, "onLocalIceCandidate", "(Ljava/lang/String;Ljava/lang/String;I)V");
        g_onDcOpen = (*env)->GetStaticMethodID(env, g_cls, "onDcOpen", "()V");
        g_onDcData = (*env)->GetStaticMethodID(env, g_cls, "onDcData", "([B)V");
        g_onDcClose = (*env)->GetStaticMethodID(env, g_cls, "onDcClose", "()V");
        g_onState = (*env)->GetStaticMethodID(env, g_cls, "onState", "(I)V");
        g_onVideoConfig = (*env)->GetStaticMethodID(env, g_cls, "onVideoConfig", "(I[B[B[B)V");
        g_onStreamReset = (*env)->GetStaticMethodID(env, g_cls, "onStreamReset", "()V");
        g_onAccessUnit = (*env)->GetStaticMethodID(env, g_cls, "onAccessUnit", "(Ljava/nio/ByteBuffer;JZI)V");
        g_onAudioLevels = (*env)->GetStaticMethodID(env, g_cls, "onAudioLevels", "(FFFFZZJ)V");
        g_onAudioOutputState = (*env)->GetStaticMethodID(env, g_cls, "onAudioOutputState", "(Z)V");
        g_onStatsTick = (*env)->GetStaticMethodID(env, g_cls, "onStatsTick", "([D)V");
        g_onDiagEvent = (*env)->GetStaticMethodID(env, g_cls, "onDiagEvent", "(Ljava/lang/String;)V");
        jni_clear_exception(env);
    }
    return JNI_VERSION_1_6;
}

/* ---------------------------- version / self-test ---------------------------- */

JNIEXPORT jstring JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, CM_MEDIA_VERSION);
}

JNIEXPORT jint JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeSelfTest(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    int rc = 0;

    /* 1. SDP: empty offer answer */
    CMSdpParsedOffer parsed;
    if (!cm_sdp_parse_offer("v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n", &parsed)) return -1;
    if (parsed.section_count != 0) return -2;
    CMSdpAnswerParams params = { 1, 2, "u", "p", "fp", "active" };
    char *ans = cm_sdp_build_answer(&parsed, &params);
    if (!ans || strcmp(ans, CM_SDP_EMPTY_ANSWER) != 0) rc = -3;
    free(ans);
    if (rc != 0) return rc;

    /* 2. depacketizer create/destroy */
    CMH265Depacketizer *h265 = cm_h265_depack_create(NULL, NULL, NULL);
    CMH264Depacketizer *h264 = cm_h264_depack_create(NULL, NULL, NULL, NULL);
    CMOpusDepacketizer *opus_dep = cm_opus_depack_create(NULL, NULL);
    if (!h265 || !h264 || !opus_dep) rc = -4;
    if (h265) cm_h265_depack_destroy(h265);
    if (h264) cm_h264_depack_destroy(h264);
    if (opus_dep) cm_opus_depack_destroy(opus_dep);
    if (rc != 0) return rc;

    /* 3. libopus decoder */
    int opus_err = 0;
    OpusDecoder *dec = opus_decoder_create(48000, 2, &opus_err);
    if (!dec || opus_err != OPUS_OK) rc = -5;
    if (dec) opus_decoder_destroy(dec);
    if (rc != 0) return rc;

    /* 4. libsrtp */
    if (srtp_init() != srtp_err_status_ok) return -6;

    /* 5. mbedtls version sanity */
    char vbuf[32];
    memset(vbuf, 0, sizeof(vbuf));
    mbedtls_version_get_string(vbuf);
    if (strncmp(vbuf, "2.28.9", 6) != 0) return -7;

    /* 6. audio engine create/destroy */
    CMAudioEngine *audio = cm_audio_create(NULL, NULL);
    if (!audio) return -8;
    cm_audio_destroy(audio);
    return 0;
}

/* ---------------------------- engine control ---------------------------- */

JNIEXPORT jboolean JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativePreparePeer(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&g_engine_lock);
    if (g_engine) {
        cm_engine_destroy(g_engine);
        g_engine = NULL;
    }
    g_engine = create_engine_locked();
    bool ok = g_engine ? cm_engine_prepare_peer(g_engine) : false;
    pthread_mutex_unlock(&g_engine_lock);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeHandleOffer(JNIEnv *env, jclass clazz,
                                                              jstring joffer, jlong sub_id) {
    (void)clazz;
    if (!joffer || !g_engine) return NULL;
    const char *offer = (*env)->GetStringUTFChars(env, joffer, NULL);
    if (!offer) return NULL;
    char *answer = cm_engine_handle_offer(g_engine, offer, (uint64_t)sub_id);
    (*env)->ReleaseStringUTFChars(env, joffer, offer);
    if (!answer) return NULL;
    jstring jans = (*env)->NewStringUTF(env, answer);
    free(answer);
    return jans;
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeAddIceCandidate(JNIEnv *env, jclass clazz,
                                                                   jstring jcandidate, jstring jmid,
                                                                   jint mline) {
    (void)clazz;
    (void)jmid;
    if (!jcandidate || !g_engine) return;
    const char *cand = (*env)->GetStringUTFChars(env, jcandidate, NULL);
    if (!cand) return;
    cm_engine_add_ice_candidate(g_engine, cand, NULL, (int)mline);
    (*env)->ReleaseStringUTFChars(env, jcandidate, cand);
}

JNIEXPORT jboolean JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeSendDc(JNIEnv *env, jclass clazz, jbyteArray jdata) {
    (void)clazz;
    if (!jdata || !g_engine) return JNI_FALSE;
    jsize len = (*env)->GetArrayLength(env, jdata);
    if (len <= 0) return JNI_FALSE;
    jbyte *bytes = (*env)->GetByteArrayElements(env, jdata, NULL);
    if (!bytes) return JNI_FALSE;
    bool ok = cm_engine_send_dc(g_engine, (const uint8_t *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, jdata, bytes, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeCloseDc(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_close_dc(g_engine);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeClosePc(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_close_pc(g_engine);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativePrepareRenegotiation(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_prepare_renegotiation(g_engine);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeRequestKeyFrame(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_request_keyframe(g_engine);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeForceWaitIrap(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_force_wait_irap(g_engine);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeSetDebugConfig(JNIEnv *env, jclass clazz,
                                                                 jint reorder_slots, jint reorder_ms) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_set_debug_config(g_engine, (int)reorder_slots, (int)reorder_ms);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeSetAudioMuted(JNIEnv *env, jclass clazz, jboolean muted) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_set_audio_muted(g_engine, muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeSetMonitorVolume(JNIEnv *env, jclass clazz, jfloat volume) {
    (void)env;
    (void)clazz;
    if (g_engine) cm_engine_set_monitor_volume(g_engine, (float)volume);
}

JNIEXPORT jboolean JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeIsAudioOutputActive(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (g_engine && cm_engine_is_audio_output_active(g_engine)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeReadAudio(JNIEnv *env, jclass clazz,
                                                             jobject jbuffer, jint frames) {
    (void)clazz;
    if (!g_engine || !jbuffer || frames <= 0) return 0;
    float *ptr = (float *)(*env)->GetDirectBufferAddress(env, jbuffer);
    jlong cap = (*env)->GetDirectBufferCapacity(env, jbuffer);
    if (!ptr || cap < (jlong)frames * 2) return 0;
    uint32_t n = cm_engine_read_audio(g_engine, ptr, (uint32_t)frames);
    return (jint)n;
}

JNIEXPORT jdoubleArray JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeGetStats(JNIEnv *env, jclass clazz) {
    (void)clazz;
    double stats[CM_STAT_COUNT];
    memset(stats, 0, sizeof(stats));
    if (g_engine) cm_engine_get_pipeline_stats(g_engine, stats);
    jdoubleArray arr = (*env)->NewDoubleArray(env, CM_STAT_COUNT);
    if (arr) (*env)->SetDoubleArrayRegion(env, arr, 0, CM_STAT_COUNT, (const jdouble *)stats);
    return arr;
}

JNIEXPORT jlongArray JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeConsumeDiagSnapshot(JNIEnv *env, jclass clazz) {
    (void)clazz;
    int64_t diag[CM_DIAG_COUNT];
    memset(diag, 0, sizeof(diag));
    if (g_engine) cm_engine_consume_diag(g_engine, diag);
    jlongArray arr = (*env)->NewLongArray(env, CM_DIAG_COUNT);
    if (arr) (*env)->SetLongArrayRegion(env, arr, 0, CM_DIAG_COUNT, (const jlong *)diag);
    return arr;
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeReleaseAuBuffer(JNIEnv *env, jclass clazz, jobject jbuffer) {
    (void)clazz;
    if (!jbuffer) return;
    void *ptr = (*env)->GetDirectBufferAddress(env, jbuffer);
    if (ptr) free(ptr);
}

JNIEXPORT void JNICALL
Java_com_dsh_cinemonitor_media_NativeWebRtc_nativeRelease(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    pthread_mutex_lock(&g_engine_lock);
    if (g_engine) {
        cm_engine_destroy(g_engine);
        g_engine = NULL;
    }
    pthread_mutex_unlock(&g_engine_lock);
}
