//
//  CMMeterSmoother.c
//  CineMonitor - Media Layer
//
//  P2-3 pure C99 audio meter ballistics implementation (contract §4.3 E / §7 P2-3).
//  Mirrors Android ui/AudioMeterSmoother.kt.
//

#include "CMMeterSmoother.h"
#include <math.h>

#define CM_METER_EPS_DB 0.01

static float CMClampMeterDb(double v) {
    if (!(v == v)) return (float)CM_METER_FLOOR_DB; // NaN -> floor
    if (v < CM_METER_FLOOR_DB) return (float)CM_METER_FLOOR_DB;
    if (v > 0.0) return 0.0f;
    return (float)v;
}

static double CMClampMeterDtMs(double dtMs) {
    if (!(dtMs == dtMs)) return 1.0;
    if (dtMs < 1.0) return 1.0;
    if (dtMs > 200.0) return 200.0;
    return dtMs;
}

static void CMWriteOutput(const cm_meter_smoother_t *s, cm_meter_output_t *out) {
    if (!out) return;
    out->leftDb = s->leftDb;
    out->rightDb = s->rightDb;
    out->peakLeftDb = s->peakLeftDb;
    out->peakRightDb = s->peakRightDb;
    out->clippedLeft = s->clippedLeft;
    out->clippedRight = s->clippedRight;
}

static float CMApproach(float cur, float target, double dtMs) {
    if (target == cur) return cur;
    double tau = (target > cur) ? CM_METER_ATTACK_MS : CM_METER_RELEASE_MS;
    double alpha = 1.0 - exp(-dtMs / tau);
    double next = (double)cur + ((double)target - (double)cur) * alpha;
    return CMClampMeterDb(next);
}

static void CMSyncPublicDeadlines(cm_meter_smoother_t *s) {
    s->peakHoldUntilSec = (s->peakLeftHoldUntilSec > s->peakRightHoldUntilSec)
        ? s->peakLeftHoldUntilSec : s->peakRightHoldUntilSec;
    s->clipUntilSec = (s->clipLeftUntilSec > s->clipRightUntilSec)
        ? s->clipLeftUntilSec : s->clipRightUntilSec;
}

// Decay peaks after their individual hold deadlines at 18 dB/s (floor -60).
static void CMAdvancePeaks(cm_meter_smoother_t *s, double now) {
    if (s->lastPeakAdvanceSec <= 0.0) {
        s->lastPeakAdvanceSec = now;
        return;
    }
    double prev = s->lastPeakAdvanceSec;
    if (now > prev) {
        double refL = (prev > s->peakLeftHoldUntilSec) ? prev : s->peakLeftHoldUntilSec;
        if (now > refL) {
            double decay = CM_METER_PEAK_DECAY_DB_PER_SEC * (now - refL);
            s->peakLeftDb = CMClampMeterDb((double)s->peakLeftDb - decay);
        }
        double refR = (prev > s->peakRightHoldUntilSec) ? prev : s->peakRightHoldUntilSec;
        if (now > refR) {
            double decay = CM_METER_PEAK_DECAY_DB_PER_SEC * (now - refR);
            s->peakRightDb = CMClampMeterDb((double)s->peakRightDb - decay);
        }
        s->lastPeakAdvanceSec = now;
    }
}

void cm_meter_smoother_init(cm_meter_smoother_t *s) {
    if (!s) return;
    s->leftDb = (float)CM_METER_FLOOR_DB;
    s->rightDb = (float)CM_METER_FLOOR_DB;
    s->peakLeftDb = (float)CM_METER_FLOOR_DB;
    s->peakRightDb = (float)CM_METER_FLOOR_DB;
    s->clippedLeft = false;
    s->clippedRight = false;
    s->lastSampleTsSec = 0.0;
    s->peakHoldUntilSec = 0.0;
    s->clipUntilSec = 0.0;
    s->lastSampleWallSec = 0.0;
    s->lastTickSec = 0.0;
    s->lastPeakAdvanceSec = 0.0;
    s->peakLeftHoldUntilSec = 0.0;
    s->peakRightHoldUntilSec = 0.0;
    s->clipLeftUntilSec = 0.0;
    s->clipRightUntilSec = 0.0;
    s->hasSample = false;
}

void cm_meter_smoother_reset(cm_meter_smoother_t *s) {
    cm_meter_smoother_init(s);
}

bool cm_meter_smoother_feed(cm_meter_smoother_t *s,
                            float leftRmsDb, float rightRmsDb,
                            float leftPeakDb, float rightPeakDb,
                            bool clippedLeft, bool clippedRight,
                            double sampleTsSec, double nowSec,
                            cm_meter_output_t *out) {
    if (!s) return false;
    if (!(nowSec > 0.0)) nowSec = (sampleTsSec > 0.0) ? sampleTsSec : 0.0;
    if (!(sampleTsSec > 0.0)) sampleTsSec = nowSec;

    // Snapshot previous emitted values for change detection.
    float prevLeft = s->leftDb, prevRight = s->rightDb;
    float prevPeakL = s->peakLeftDb, prevPeakR = s->peakRightDb;
    bool prevClipL = s->clippedLeft, prevClipR = s->clippedRight;

    CMAdvancePeaks(s, nowSec);

    double dtMs;
    if (!s->hasSample) {
        dtMs = 1.0; // first sample starts gently (clamped minimum)
    } else {
        dtMs = CMClampMeterDtMs((sampleTsSec - s->lastSampleTsSec) * 1000.0);
    }
    s->hasSample = true;
    s->lastSampleTsSec = sampleTsSec;
    s->lastSampleWallSec = nowSec;
    s->lastTickSec = nowSec;

    // Clipped channel drives level/peak target to 0 dBFS (contract P2-3 / parity with Android).
    float lTarget = clippedLeft ? 0.0f : CMClampMeterDb(leftRmsDb);
    float rTarget = clippedRight ? 0.0f : CMClampMeterDb(rightRmsDb);
    s->leftDb = CMApproach(s->leftDb, lTarget, dtMs);
    s->rightDb = CMApproach(s->rightDb, rTarget, dtMs);

    if (clippedLeft) s->clipLeftUntilSec = nowSec + CM_METER_CLIP_HOLD_MS / 1000.0;
    if (clippedRight) s->clipRightUntilSec = nowSec + CM_METER_CLIP_HOLD_MS / 1000.0;

    float lPeak = clippedLeft ? 0.0f : CMClampMeterDb(leftPeakDb);
    float rPeak = clippedRight ? 0.0f : CMClampMeterDb(rightPeakDb);
    if (lPeak >= s->peakLeftDb) {
        s->peakLeftDb = lPeak;
        s->peakLeftHoldUntilSec = nowSec + CM_METER_PEAK_HOLD_MS / 1000.0;
    }
    if (rPeak >= s->peakRightDb) {
        s->peakRightDb = rPeak;
        s->peakRightHoldUntilSec = nowSec + CM_METER_PEAK_HOLD_MS / 1000.0;
    }

    bool clippedL = (nowSec < s->clipLeftUntilSec);
    bool clippedR = (nowSec < s->clipRightUntilSec);
    s->clippedLeft = clippedL;
    s->clippedRight = clippedR;
    CMSyncPublicDeadlines(s);
    CMWriteOutput(s, out);

    bool changed =
        fabsf(s->leftDb - prevLeft) > (float)CM_METER_EPS_DB ||
        fabsf(s->rightDb - prevRight) > (float)CM_METER_EPS_DB ||
        fabsf(s->peakLeftDb - prevPeakL) > (float)CM_METER_EPS_DB ||
        fabsf(s->peakRightDb - prevPeakR) > (float)CM_METER_EPS_DB ||
        clippedL != prevClipL || clippedR != prevClipR;
    return changed;
}

bool cm_meter_smoother_tick(cm_meter_smoother_t *s, double nowSec, cm_meter_output_t *out) {
    if (!s) return false;

    float prevLeft = s->leftDb, prevRight = s->rightDb;
    float prevPeakL = s->peakLeftDb, prevPeakR = s->peakRightDb;
    bool prevClipL = s->clippedLeft, prevClipR = s->clippedRight;

    CMAdvancePeaks(s, nowSec);

    if (s->hasSample &&
        (nowSec - s->lastSampleWallSec) * 1000.0 > CM_METER_SILENCE_TIMEOUT_MS) {
        double prev = (s->lastTickSec > 0.0) ? s->lastTickSec : nowSec;
        double dtMs = (nowSec > prev) ? CMClampMeterDtMs((nowSec - prev) * 1000.0) : 1.0;
        s->leftDb = CMApproach(s->leftDb, (float)CM_METER_FLOOR_DB, dtMs);
        s->rightDb = CMApproach(s->rightDb, (float)CM_METER_FLOOR_DB, dtMs);
    }

    if (s->lastTickSec <= 0.0) {
        s->lastTickSec = nowSec;
    } else if (nowSec > s->lastTickSec) {
        s->lastTickSec = nowSec;
    }

    bool clippedL = (nowSec < s->clipLeftUntilSec);
    bool clippedR = (nowSec < s->clipRightUntilSec);
    s->clippedLeft = clippedL;
    s->clippedRight = clippedR;
    CMSyncPublicDeadlines(s);
    CMWriteOutput(s, out);

    bool changed =
        fabsf(s->leftDb - prevLeft) > (float)CM_METER_EPS_DB ||
        fabsf(s->rightDb - prevRight) > (float)CM_METER_EPS_DB ||
        fabsf(s->peakLeftDb - prevPeakL) > (float)CM_METER_EPS_DB ||
        fabsf(s->peakRightDb - prevPeakR) > (float)CM_METER_EPS_DB ||
        clippedL != prevClipL || clippedR != prevClipR;
    return changed;
}

void cm_meter_smoother_snapshot(const cm_meter_smoother_t *s, cm_meter_output_t *out) {
    if (!out) return;
    if (!s) {
        out->leftDb = (float)CM_METER_FLOOR_DB;
        out->rightDb = (float)CM_METER_FLOOR_DB;
        out->peakLeftDb = (float)CM_METER_FLOOR_DB;
        out->peakRightDb = (float)CM_METER_FLOOR_DB;
        out->clippedLeft = false;
        out->clippedRight = false;
        return;
    }
    CMWriteOutput(s, out);
}
