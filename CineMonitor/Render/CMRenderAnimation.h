//
//  CMRenderAnimation.h
//  CineMonitor
//
//  P2-2 shader-effect fade state machine (pure C, time supplied by caller so it
//  can be driven by CACurrentMediaTime in CMMetalRenderer and by synthetic
//  clocks in tools/test_render_anim.m).
//
//  Timing (contract §2.5):
//    peaking mix (uPeakingMix) : 0 -> cfg.peakingMix in 180ms, -> 0 in 120ms
//    radial reveal (uReveal)   : 0 -> 1 in 220ms, -> 0 in 120ms (any FX active)
//    false color / zebra mix   : 0 -> 1 in 160ms, -> 0 in 120ms
//  Flags stay latched while the corresponding mix fades out and are cleared only
//  after the mix reaches 0 ("关闭时撤销 flag 前先动画 mix→0").
//

#ifndef CMRenderAnimation_h
#define CMRenderAnimation_h

#import "CMRenderConfig.h"
#include <math.h>
#include <stdbool.h>
#include <string.h>

static const double kCMRenderPeakingFadeInSec  = 0.180;
static const double kCMRenderPeakingFadeOutSec = 0.120;
static const double kCMRenderRevealFadeInSec   = 0.220;
static const double kCMRenderRevealFadeOutSec  = 0.120;
static const double kCMRenderFXFadeInSec       = 0.160;
static const double kCMRenderFXFadeOutSec      = 0.120;

enum {
    CMRenderAnimChannelPeaking    = 0,
    CMRenderAnimChannelReveal     = 1,
    CMRenderAnimChannelFalseColor = 2,
    CMRenderAnimChannelZebra      = 3,
    CMRenderAnimChannelCount      = 4
};

typedef struct {
    float peakingMix;      // uPeakingMix
    float reveal;          // uReveal
    float falseColorMix;   // uFalseColorMix
    float zebraMix;        // uZebraMix
    bool peakingActive;    // FLAG_PEAKING (latched until fade-out completes)
    bool peakingMonoActive;// FLAG_PEAKING_MONO (latched with peaking)
    bool falseColorActive; // FLAG_FALSE_COLOR
    bool zebraActive;      // FLAG_ZEBRA_HIGH
    bool zebraMidActive;   // FLAG_ZEBRA_MID
    bool animating;        // any tween still in flight
} CMRenderShaderState;

typedef struct {
    float current[CMRenderAnimChannelCount];
    float target[CMRenderAnimChannelCount];
    float from[CMRenderAnimChannelCount];
    double startTime[CMRenderAnimChannelCount];
    double duration[CMRenderAnimChannelCount];
    bool active[CMRenderAnimChannelCount];
    bool latchedPeaking;
    bool latchedPeakingMono;
    bool latchedFalseColor;
    bool latchedZebra;
    bool latchedZebraMid;
    bool initialized;
} CMRenderAnimator;

static inline bool cm_render_anim_any_fx(CMRenderConfig cfg) {
    return cfg.peakingEnabled || cfg.falseColorEnabled || cfg.zebraEnabled;
}

static inline void cm_render_anim_targets(CMRenderConfig cfg, float outTargets[CMRenderAnimChannelCount]) {
    outTargets[CMRenderAnimChannelPeaking]    = cfg.peakingEnabled ? CMClampFloat(cfg.peakingMix, 0.0f, 1.0f) : 0.0f;
    outTargets[CMRenderAnimChannelReveal]     = cm_render_anim_any_fx(cfg) ? 1.0f : 0.0f;
    outTargets[CMRenderAnimChannelFalseColor] = cfg.falseColorEnabled ? 1.0f : 0.0f;
    outTargets[CMRenderAnimChannelZebra]      = cfg.zebraEnabled ? 1.0f : 0.0f;
}

static inline double cm_render_anim_duration(int channel, bool increasing) {
    switch (channel) {
        case CMRenderAnimChannelPeaking:
            return increasing ? kCMRenderPeakingFadeInSec : kCMRenderPeakingFadeOutSec;
        case CMRenderAnimChannelReveal:
            return increasing ? kCMRenderRevealFadeInSec : kCMRenderRevealFadeOutSec;
        case CMRenderAnimChannelFalseColor:
        case CMRenderAnimChannelZebra:
        default:
            return increasing ? kCMRenderFXFadeInSec : kCMRenderFXFadeOutSec;
    }
}

static inline void cm_render_animator_apply_latches(CMRenderAnimator *a, CMRenderConfig cfg) {
    // Turn latches on immediately when enabled; clear only once fade-out reached 0.
    if (cfg.peakingEnabled) {
        a->latchedPeaking = true;
        a->latchedPeakingMono = cfg.peakingMonoBackground;
    } else if (a->current[CMRenderAnimChannelPeaking] <= 0.0001f) {
        a->latchedPeaking = false;
        a->latchedPeakingMono = false;
    }

    if (cfg.falseColorEnabled) {
        a->latchedFalseColor = true;
    } else if (a->current[CMRenderAnimChannelFalseColor] <= 0.0001f) {
        a->latchedFalseColor = false;
    }

    if (cfg.zebraEnabled) {
        a->latchedZebra = true;
        a->latchedZebraMid = cfg.zebraMidEnabled;
    } else if (a->current[CMRenderAnimChannelZebra] <= 0.0001f) {
        a->latchedZebra = false;
        a->latchedZebraMid = false;
    }
}

static inline bool cm_render_animator_animating(const CMRenderAnimator *a) {
    for (int i = 0; i < CMRenderAnimChannelCount; i++) {
        if (a->active[i]) return true;
    }
    return false;
}

static inline void cm_render_animator_advance(CMRenderAnimator *a, double now) {
    for (int i = 0; i < CMRenderAnimChannelCount; i++) {
        if (!a->active[i]) {
            a->current[i] = a->target[i];
            continue;
        }
        double elapsed = now - a->startTime[i];
        if (elapsed <= 0.0) {
            a->current[i] = a->from[i];
        } else if (a->duration[i] <= 0.0 || elapsed >= a->duration[i] - 1e-9) {
            a->current[i] = a->target[i];
            a->active[i] = false;
        } else {
            float p = (float)(elapsed / a->duration[i]);
            a->current[i] = a->from[i] + (a->target[i] - a->from[i]) * p;
        }
    }
}

static inline void cm_render_animator_fill_state(const CMRenderAnimator *a, CMRenderShaderState *out) {
    if (!out) return;
    out->peakingMix = a->current[CMRenderAnimChannelPeaking];
    out->reveal = a->current[CMRenderAnimChannelReveal];
    out->falseColorMix = a->current[CMRenderAnimChannelFalseColor];
    out->zebraMix = a->current[CMRenderAnimChannelZebra];
    out->peakingActive = a->latchedPeaking;
    out->peakingMonoActive = a->latchedPeaking && a->latchedPeakingMono;
    out->falseColorActive = a->latchedFalseColor;
    out->zebraActive = a->latchedZebra;
    out->zebraMidActive = a->latchedZebra && a->latchedZebraMid;
    out->animating = cm_render_animator_animating(a);
}

static inline void cm_render_animator_init(CMRenderAnimator *a, CMRenderConfig cfg, double now) {
    memset(a, 0, sizeof(*a));
    float targets[CMRenderAnimChannelCount];
    cm_render_anim_targets(cfg, targets);
    for (int i = 0; i < CMRenderAnimChannelCount; i++) {
        a->current[i] = targets[i];
        a->target[i] = targets[i];
        a->from[i] = targets[i];
        a->startTime[i] = now;
        a->duration[i] = 0.0;
        a->active[i] = false;
    }
    a->latchedPeaking = cfg.peakingEnabled;
    a->latchedPeakingMono = cfg.peakingEnabled && cfg.peakingMonoBackground;
    a->latchedFalseColor = cfg.falseColorEnabled;
    a->latchedZebra = cfg.zebraEnabled;
    a->latchedZebraMid = cfg.zebraEnabled && cfg.zebraMidEnabled;
    a->initialized = true;
}

// Call when the render config changes. Starts/retargets tweens from the current
// evaluated values. Returns true while any tween is running (ticker needed).
static inline bool cm_render_animator_set_config(CMRenderAnimator *a, CMRenderConfig cfg, double now) {
    if (!a->initialized) {
        cm_render_animator_init(a, cfg, now);
        return false;
    }
    cm_render_animator_advance(a, now);
    float targets[CMRenderAnimChannelCount];
    cm_render_anim_targets(cfg, targets);
    for (int i = 0; i < CMRenderAnimChannelCount; i++) {
        if (fabsf(targets[i] - a->target[i]) > 1e-6f) {
            float cur = a->current[i];
            a->from[i] = cur;
            a->target[i] = targets[i];
            a->startTime[i] = now;
            if (fabsf(targets[i] - cur) <= 1e-6f) {
                a->current[i] = targets[i];
                a->duration[i] = 0.0;
                a->active[i] = false;
            } else {
                a->duration[i] = cm_render_anim_duration(i, targets[i] > cur);
                a->active[i] = true;
            }
        }
    }
    cm_render_animator_apply_latches(a, cfg);
    return cm_render_animator_animating(a);
}

// Evaluate at `now` (analytic, frame-rate independent). Returns true while any
// tween is still in flight. Safe to call repeatedly with the same `now`.
static inline bool cm_render_animator_evaluate(CMRenderAnimator *a,
                                               CMRenderConfig cfg,
                                               double now,
                                               CMRenderShaderState *out) {
    cm_render_animator_advance(a, now);
    cm_render_animator_apply_latches(a, cfg);
    cm_render_animator_fill_state(a, out);
    return cm_render_animator_animating(a);
}

// Snap immediately to the config's steady state (clean feed enter / non-animated set).
static inline void cm_render_animator_snap(CMRenderAnimator *a,
                                           CMRenderConfig cfg,
                                           double now,
                                           CMRenderShaderState *out) {
    cm_render_animator_init(a, cfg, now);
    cm_render_animator_fill_state(a, out);
}

#endif /* CMRenderAnimation_h */
