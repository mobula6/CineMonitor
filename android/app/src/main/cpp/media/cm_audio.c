/*
 * cm_audio.c — Opus decoder + lock-free SPSC ring + AAudio output + Peak/RMS dBFS metering.
 * Port of CMAudioEngine.m.
 */
#include "cm_audio.h"

#include <aaudio/AAudio.h>
#include <math.h>
#include <opus.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define CM_AUDIO_RING_FRAMES     16384u  /* ~341 ms @ 48 kHz */
#define CM_AUDIO_RING_MASK       (CM_AUDIO_RING_FRAMES - 1u)
#define CM_AUDIO_MAX_DECODE_FRM  5760    /* 120 ms @ 48 kHz */
#define CM_AUDIO_TARGET_MS       30
#define CM_AUDIO_HIGH_WATER_MS   65
#define CM_AUDIO_MAX_WATER_MS    120
#define CM_AUDIO_CHANNELS        2u
#define CM_AUDIO_SAMPLE_RATE     48000u

struct CMAudioEngine {
    float *samples; /* CM_AUDIO_RING_FRAMES * 2 interleaved float */
    uint32_t channels;
    uint32_t sample_rate;

    _Atomic uint32_t write_frame;
    _Atomic uint32_t read_frame;
    _Atomic bool muted;
    _Atomic float volume;
    _Atomic uint64_t frames_rx;
    _Atomic uint64_t underruns;
    _Atomic uint64_t overruns;

    float last_gain; /* render-path only (AAudio callback OR pull thread, never both) */

    OpusDecoder *decoder;
    float *decode_scratch;
    float *left_scratch;
    float *right_scratch;

    CMAudioLevelsCallback levels_cb;
    void *levels_user;

    AAudioStream *stream;
    _Atomic bool output_active;
    bool started;
};

static uint64_t audio_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)(ts.tv_nsec / 1000000LL);
}

static inline uint32_t ring_available(const CMAudioEngine *a) {
    uint32_t w = atomic_load_explicit(&a->write_frame, memory_order_acquire);
    uint32_t r = atomic_load_explicit(&a->read_frame, memory_order_relaxed);
    return w - r;
}

static void ring_push_frames(CMAudioEngine *a, const float *interleaved, uint32_t frame_count) {
    if (!a || !interleaved || frame_count == 0) return;

    uint32_t max_frames = (a->sample_rate * CM_AUDIO_MAX_WATER_MS) / 1000u;
    uint32_t target_frames = (a->sample_rate * CM_AUDIO_TARGET_MS) / 1000u;
    uint32_t avail = ring_available(a);
    if (avail > max_frames) {
        uint32_t skip = avail - target_frames;
        atomic_fetch_add_explicit(&a->read_frame, skip, memory_order_release);
        atomic_fetch_add_explicit(&a->overruns, 1, memory_order_relaxed);
    }

    uint32_t free_space = CM_AUDIO_RING_FRAMES - ring_available(a);
    if (frame_count > free_space) frame_count = free_space;

    uint32_t w = atomic_load_explicit(&a->write_frame, memory_order_relaxed);
    uint32_t ch = a->channels;
    for (uint32_t i = 0; i < frame_count; i++) {
        uint32_t idx = ((w + i) & CM_AUDIO_RING_MASK) * ch;
        const float *src = interleaved + (size_t)i * ch;
        for (uint32_t c = 0; c < ch; c++) {
            a->samples[idx + c] = src[c];
        }
    }
    atomic_store_explicit(&a->write_frame, w + frame_count, memory_order_release);
}

/* Real-time render: NO locks, NO allocations. Returns valid frames read from ring. */
static uint32_t render_frames(CMAudioEngine *a, float *out_buf, uint32_t frame_count) {
    if (!a || !out_buf || frame_count == 0) return 0;

    uint32_t ch = a->channels;
    bool is_muted = atomic_load_explicit(&a->muted, memory_order_relaxed);
    float vol = atomic_load_explicit(&a->volume, memory_order_relaxed);
    if (vol < 0.0f) vol = 0.0f;
    if (vol > 1.0f) vol = 1.0f;

    uint32_t w = atomic_load_explicit(&a->write_frame, memory_order_acquire);
    uint32_t r = atomic_load_explicit(&a->read_frame, memory_order_relaxed);
    uint32_t avail = w - r;
    uint32_t to_read = (avail < frame_count) ? avail : frame_count;
    float gain = a->last_gain;
    float target_gain = (is_muted || vol < 0.001f || avail < frame_count) ? 0.0f : vol;

    if (gain == 0.0f && target_gain == 0.0f) {
        if (to_read > 0) {
            atomic_store_explicit(&a->read_frame, r + to_read, memory_order_release);
        }
        memset(out_buf, 0, (size_t)frame_count * ch * sizeof(float));
        if (to_read < frame_count && atomic_load_explicit(&a->frames_rx, memory_order_relaxed) > 0) {
            atomic_fetch_add_explicit(&a->underruns, 1, memory_order_relaxed);
        }
        return to_read;
    }

    float step = (to_read > 0) ? ((target_gain - gain) / (float)to_read) : 0.0f;
    for (uint32_t i = 0; i < to_read; i++) {
        gain += step;
        uint32_t idx = ((r + i) & CM_AUDIO_RING_MASK) * ch;
        float *dst = out_buf + (size_t)i * ch;
        for (uint32_t c = 0; c < ch; c++) {
            dst[c] = a->samples[idx + c] * gain;
        }
    }
    if (to_read > 0) {
        atomic_store_explicit(&a->read_frame, r + to_read, memory_order_release);
    }
    if (to_read < frame_count) {
        memset(out_buf + (size_t)to_read * ch, 0, (size_t)(frame_count - to_read) * ch * sizeof(float));
        gain = 0.0f;
        if (atomic_load_explicit(&a->frames_rx, memory_order_relaxed) > 0) {
            atomic_fetch_add_explicit(&a->underruns, 1, memory_order_relaxed);
        }
    }
    a->last_gain = gain;
    return to_read;
}

static aaudio_data_callback_result_t aaudio_data_cb(AAudioStream *stream, void *user_data,
                                                    void *audio_data, int32_t num_frames) {
    CMAudioEngine *a = (CMAudioEngine *)user_data;
    if (!a || !audio_data || num_frames <= 0) {
        return AAUDIO_CALLBACK_RESULT_CONTINUE;
    }
    render_frames(a, (float *)audio_data, (uint32_t)num_frames);
    return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static void aaudio_error_cb(AAudioStream *stream, void *user_data, aaudio_result_t error) {
    (void)stream;
    (void)error;
    CMAudioEngine *a = (CMAudioEngine *)user_data;
    if (a && error != AAUDIO_OK) {
        atomic_store_explicit(&a->output_active, false, memory_order_release);
    }
}

CMAudioEngine *cm_audio_create(CMAudioLevelsCallback cb, void *user) {
    CMAudioEngine *a = (CMAudioEngine *)calloc(1, sizeof(CMAudioEngine));
    if (!a) return NULL;
    a->channels = CM_AUDIO_CHANNELS;
    a->sample_rate = CM_AUDIO_SAMPLE_RATE;
    a->samples = (float *)calloc((size_t)CM_AUDIO_RING_FRAMES * a->channels, sizeof(float));
    a->decode_scratch = (float *)calloc((size_t)CM_AUDIO_MAX_DECODE_FRM * a->channels, sizeof(float));
    a->left_scratch = (float *)calloc(CM_AUDIO_MAX_DECODE_FRM, sizeof(float));
    a->right_scratch = (float *)calloc(CM_AUDIO_MAX_DECODE_FRM, sizeof(float));
    if (!a->samples || !a->decode_scratch || !a->left_scratch || !a->right_scratch) {
        cm_audio_destroy(a);
        return NULL;
    }
    atomic_init(&a->write_frame, 0);
    atomic_init(&a->read_frame, 0);
    atomic_init(&a->muted, false);
    atomic_init(&a->volume, 1.0f);
    atomic_init(&a->frames_rx, 0);
    atomic_init(&a->underruns, 0);
    atomic_init(&a->overruns, 0);
    atomic_init(&a->output_active, false);
    a->last_gain = 0.0f;
    a->levels_cb = cb;
    a->levels_user = user;

    int err = OPUS_OK;
    a->decoder = opus_decoder_create((opus_int32)a->sample_rate, (int)a->channels, &err);
    if (err != OPUS_OK) {
        a->decoder = NULL;
    }
    return a;
}

void cm_audio_destroy(CMAudioEngine *a) {
    if (!a) return;
    cm_audio_stop(a);
    if (a->decoder) {
        opus_decoder_destroy(a->decoder);
        a->decoder = NULL;
    }
    free(a->samples);
    free(a->decode_scratch);
    free(a->left_scratch);
    free(a->right_scratch);
    free(a);
}

static int open_aaudio_stream(CMAudioEngine *a, aaudio_performance_mode_t mode) {
    AAudioStreamBuilder *builder = NULL;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return 0;
    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setPerformanceMode(builder, mode);
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_FLOAT);
    AAudioStreamBuilder_setChannelCount(builder, (int32_t)a->channels);
    AAudioStreamBuilder_setSampleRate(builder, (int32_t)a->sample_rate);
    AAudioStreamBuilder_setDataCallback(builder, aaudio_data_cb, a);
    AAudioStreamBuilder_setErrorCallback(builder, aaudio_error_cb, a);

    AAudioStream *stream = NULL;
    aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK || !stream) {
        return 0;
    }
    /* Low-latency buffer: 2x bursts to keep underruns low while staying < ~20ms */
    int32_t burst = AAudioStream_getFramesPerBurst(stream);
    if (burst > 0) {
        AAudioStream_setBufferSizeInFrames(stream, burst * 2);
    }
    if (AAudioStream_requestStart(stream) != AAUDIO_OK) {
        AAudioStream_close(stream);
        return 0;
    }
    a->stream = stream;
    return 1;
}

int cm_audio_start(CMAudioEngine *a) {
    if (!a) return 0;
    if (a->started || a->stream) {
        return atomic_load_explicit(&a->output_active, memory_order_acquire) ? 1 : 0;
    }
    a->started = true;
    atomic_store_explicit(&a->read_frame, 0, memory_order_relaxed);
    atomic_store_explicit(&a->write_frame, 0, memory_order_relaxed);
    a->last_gain = 0.0f;

    int ok = open_aaudio_stream(a, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    if (!ok) {
        ok = open_aaudio_stream(a, AAUDIO_PERFORMANCE_MODE_NONE);
    }
    atomic_store_explicit(&a->output_active, ok ? true : false, memory_order_release);
    return ok;
}

void cm_audio_stop(CMAudioEngine *a) {
    if (!a) return;
    if (a->stream) {
        AAudioStream_requestStop(a->stream);
        AAudioStream_close(a->stream);
        a->stream = NULL;
    }
    a->started = false;
    atomic_store_explicit(&a->output_active, false, memory_order_release);
    atomic_store_explicit(&a->write_frame, 0, memory_order_relaxed);
    atomic_store_explicit(&a->read_frame, 0, memory_order_relaxed);
    a->last_gain = 0.0f;
}

int cm_audio_is_output_active(const CMAudioEngine *a) {
    if (!a) return 0;
    return atomic_load_explicit(&a->output_active, memory_order_acquire) ? 1 : 0;
}

void cm_audio_set_muted(CMAudioEngine *a, bool muted) {
    if (!a) return;
    atomic_store_explicit(&a->muted, muted, memory_order_relaxed);
}

void cm_audio_set_volume(CMAudioEngine *a, float volume) {
    if (!a) return;
    if (volume < 0.0f) volume = 0.0f;
    if (volume > 1.0f) volume = 1.0f;
    atomic_store_explicit(&a->volume, volume, memory_order_relaxed);
}

uint32_t cm_audio_read_pcm(CMAudioEngine *a, float *out, uint32_t frames) {
    return render_frames(a, out, frames);
}

uint64_t cm_audio_frames_rx(const CMAudioEngine *a) {
    return a ? atomic_load_explicit(&a->frames_rx, memory_order_relaxed) : 0;
}

uint64_t cm_audio_underruns(const CMAudioEngine *a) {
    return a ? atomic_load_explicit(&a->underruns, memory_order_relaxed) : 0;
}

uint64_t cm_audio_overruns(const CMAudioEngine *a) {
    return a ? atomic_load_explicit(&a->overruns, memory_order_relaxed) : 0;
}

int32_t cm_audio_buffer_ms(const CMAudioEngine *a) {
    if (!a) return 0;
    uint32_t frames = ring_available(a);
    return (int32_t)(((uint64_t)frames * 1000ULL) / a->sample_rate);
}

static inline float linear_to_dbfs(float mag) {
    if (mag < 1e-6f) return -60.0f;
    float db = 20.0f * log10f(mag);
    if (db < -60.0f) return -60.0f;
    if (db > 0.0f) return 0.0f;
    return db;
}

static void compute_and_emit_meters(CMAudioEngine *a, const float *pcm, uint32_t frames) {
    if (!a || frames == 0 || !pcm) return;
    float l_peak = 0.0f, r_peak = 0.0f;
    double l_sum = 0.0, r_sum = 0.0;
    for (uint32_t i = 0; i < frames; i++) {
        float l = pcm[i * 2];
        float r = pcm[i * 2 + 1];
        float al = fabsf(l);
        float ar = fabsf(r);
        if (al > l_peak) l_peak = al;
        if (ar > r_peak) r_peak = ar;
        l_sum += (double)l * (double)l;
        r_sum += (double)r * (double)r;
    }
    float l_rms = (float)sqrt(l_sum / (double)frames);
    float r_rms = (float)sqrt(r_sum / (double)frames);
    float l_peak_db = linear_to_dbfs(l_peak);
    float r_peak_db = linear_to_dbfs(r_peak);
    float l_rms_db = linear_to_dbfs(l_rms);
    float r_rms_db = linear_to_dbfs(r_rms);
    bool l_clip = (l_peak_db >= -0.5f);
    bool r_clip = (r_peak_db >= -0.5f);
    if (a->levels_cb) {
        a->levels_cb(a->levels_user, l_peak_db, r_peak_db, l_rms_db, r_rms_db, l_clip, r_clip, audio_now_ms());
    }
}

void cm_audio_push_opus(CMAudioEngine *a, const uint8_t *data, size_t len) {
    if (!a || !a->decoder || !a->decode_scratch) return;
    int decoded = opus_decode_float(a->decoder,
                                    data,
                                    (opus_int32)len,
                                    a->decode_scratch,
                                    CM_AUDIO_MAX_DECODE_FRM,
                                    0);
    if (decoded <= 0) return;
    uint32_t out_frames = (uint32_t)decoded;

    /* Gentle +0.5% drift catchup when buffer exceeds 65 ms (drop 1 frame every 200) */
    if (a->started && cm_audio_buffer_ms(a) > CM_AUDIO_HIGH_WATER_MS && out_frames > 200) {
        uint32_t write_idx = 0;
        for (uint32_t i = 0; i < out_frames; i++) {
            if ((i % 200u) == 199u) continue;
            if (write_idx != i) {
                for (uint32_t c = 0; c < a->channels; c++) {
                    a->decode_scratch[write_idx * a->channels + c] = a->decode_scratch[i * a->channels + c];
                }
            }
            write_idx++;
        }
        out_frames = write_idx;
    }

    atomic_fetch_add_explicit(&a->frames_rx, 1, memory_order_relaxed);
    compute_and_emit_meters(a, a->decode_scratch, out_frames);
    ring_push_frames(a, a->decode_scratch, out_frames);
}
