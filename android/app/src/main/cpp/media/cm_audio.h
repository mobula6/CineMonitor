/*
 * cm_audio.h — Low-latency Opus 48 kHz stereo decoder + lock-free SPSC ring buffer
 * + AAudio low-latency output (with pull API for AudioTrack fallback) + Peak/RMS dBFS metering.
 *
 * Ported from iPad CMAudioEngine.m (same ring sizing / watermarks / metering math).
 */
#ifndef CM_AUDIO_H
#define CM_AUDIO_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct CMAudioEngine CMAudioEngine;

typedef void (*CMAudioLevelsCallback)(void *user,
                                      float left_peak_db, float right_peak_db,
                                      float left_rms_db, float right_rms_db,
                                      bool left_clipped, bool right_clipped,
                                      uint64_t timestamp_ms);

/* sample_rate fixed 48000, channels 2 (Opus 48 kHz stereo). */
CMAudioEngine *cm_audio_create(CMAudioLevelsCallback cb, void *user);
void cm_audio_destroy(CMAudioEngine *a);

/* Start AAudio low-latency output. Returns 1 if native output is active, 0 if unavailable
 * (caller may fall back to AudioTrack pulling via cm_audio_read_pcm). */
int cm_audio_start(CMAudioEngine *a);
void cm_audio_stop(CMAudioEngine *a);
int cm_audio_is_output_active(const CMAudioEngine *a);

/* Decode one Opus RTP payload and push PCM. data==NULL/len==0 performs Opus PLC. */
void cm_audio_push_opus(CMAudioEngine *a, const uint8_t *data, size_t len);

void cm_audio_set_muted(CMAudioEngine *a, bool muted);
void cm_audio_set_volume(CMAudioEngine *a, float volume); /* 0.0 .. 1.0 */

/* Pull path for AudioTrack fallback: fills `frames` stereo float frames (interleaved),
 * applying mute/volume with the same click-free gain ramp as the AAudio path.
 * Returns number of valid source frames copied (rest zero-filled). */
uint32_t cm_audio_read_pcm(CMAudioEngine *a, float *out, uint32_t frames);

uint64_t cm_audio_frames_rx(const CMAudioEngine *a);
uint64_t cm_audio_underruns(const CMAudioEngine *a);
uint64_t cm_audio_overruns(const CMAudioEngine *a);
int32_t  cm_audio_buffer_ms(const CMAudioEngine *a);

#ifdef __cplusplus
}
#endif

#endif /* CM_AUDIO_H */
