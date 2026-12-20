//
//  CMMeterSmoother.h
//  CineMonitor - Media Layer
//
//  P2-3 dual-channel audio level ballistics (contract §4.3 E / §7 P2-3):
//  pure C99, no Foundation/UIKit dependencies. Shared by CMBottomToolbarView (15Hz
//  timer) and tools/test_meter_smoother.c.
//
//  Semantics mirror Android ui/AudioMeterSmoother.kt:
//  - Attack 70ms / Release 150ms first-order exponential smoothing
//    (alpha = 1 - exp(-dt / tau), dt clamped to 1..200 ms; first sample dt = 1 ms)
//  - Peak hold 900ms, then decay at 18 dB/s (floor -60 dB)
//  - Clipped latch held 1000ms per channel; clipped channel level/peak target = 0 dBFS
//  - No new sample for >300ms: targets smoothly return to -60 dB (peaks decay after hold)
//  - Change threshold 0.01 dB / clipped flip -> feed/tick return false when unchanged
//

#ifndef CM_METER_SMOOTHER_H
#define CM_METER_SMOOTHER_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define CM_METER_ATTACK_MS               70.0
#define CM_METER_RELEASE_MS              150.0
#define CM_METER_PEAK_HOLD_MS            900.0
#define CM_METER_PEAK_DECAY_DB_PER_SEC   18.0
#define CM_METER_CLIP_HOLD_MS            1000.0
#define CM_METER_SILENCE_TIMEOUT_MS      300.0
#define CM_METER_FLOOR_DB                (-60.0)

typedef struct {
    float leftDb;
    float rightDb;
    float peakLeftDb;
    float peakRightDb;
    bool clippedLeft;
    bool clippedRight;
} cm_meter_output_t;

typedef struct {
    /* Frozen public state (contract §4.3 E) */
    float leftDb;
    float rightDb;
    float peakLeftDb;
    float peakRightDb;
    bool clippedLeft;
    bool clippedRight;
    double lastSampleTsSec;       // 0 = no sample yet
    double peakHoldUntilSec;      // shared peak hold deadline (max of per-channel holds)
    double clipUntilSec;          // shared clip deadline (max of per-channel clips)
    /* Internal trailing bookkeeping (not part of the frozen contract surface) */
    double lastSampleWallSec;     // nowSec of last feed (silence timeout reference)
    double lastTickSec;           // wall clock of last feed/tick (silence smoothing dt)
    double lastPeakAdvanceSec;    // last time peak decay was advanced
    double peakLeftHoldUntilSec;  // per-channel peak hold deadlines
    double peakRightHoldUntilSec;
    double clipLeftUntilSec;      // per-channel clipped latch deadlines
    double clipRightUntilSec;
    bool hasSample;               // true after the first feed (handles sampleTs == 0 edge)
} cm_meter_smoother_t;

void cm_meter_smoother_init(cm_meter_smoother_t *s);
void cm_meter_smoother_reset(cm_meter_smoother_t *s);

/// Feed a new sample. sampleTsSec <= 0 -> uses nowSec.
/// Smoothing dt = clamp((sampleTs-lastSampleTs)*1000, 1, 200) ms (first sample = 1 ms).
/// Peak hold / clipped hold are evaluated against nowSec.
/// Writes the latest output snapshot to *out. Returns true when the output changed.
bool cm_meter_smoother_feed(cm_meter_smoother_t *s,
                            float leftRmsDb, float rightRmsDb,
                            float leftPeakDb, float rightPeakDb,
                            bool clippedLeft, bool clippedRight,
                            double sampleTsSec, double nowSec,
                            cm_meter_output_t *out);

/// Advance without a new sample: decays peaks after hold expiry (18 dB/s), expires clipped,
/// and after >300 ms without samples smoothly steers levels back to -60 dB.
/// Returns true when the output changed.
bool cm_meter_smoother_tick(cm_meter_smoother_t *s, double nowSec, cm_meter_output_t *out);

/// Copy the current output fields (no time advancement).
void cm_meter_smoother_snapshot(const cm_meter_smoother_t *s, cm_meter_output_t *out);

#ifdef __cplusplus
}
#endif

#endif /* CM_METER_SMOOTHER_H */
