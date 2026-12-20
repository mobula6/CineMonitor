//
//  CMRenderConfig.h
//  CineMonitor
//
//  Metal 1.2 rendering & cinema assist configuration (iOS 10.3.3+)
//

#ifndef CMRenderConfig_h
#define CMRenderConfig_h

#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#import <simd/simd.h>
#include <stdint.h>
#include <string.h>

// Shared guide / safe-area constants (frozen in dual-platform contract §2.1)
static const float kCMGuideDefaultMatteOpacity = 0.5f;
static const float kCMGuideMatteLight           = 0.50f;
static const float kCMGuideMatteMedium          = 0.75f;
static const float kCMGuideMatteDeep            = 1.00f;
static const int32_t kCMSafeAreaDefaultAspectNum = 16;
static const int32_t kCMSafeAreaDefaultAspectDen = 9;
static const float kCMSafeAreaDefaultWidthPct   = 90.0f;
static const float kCMSafeAreaMinWidthPct       = 50.0f;
static const float kCMSafeAreaMaxWidthPct       = 100.0f;
static const CGFloat kCMGuideCenterCrossArm     = 14.0;
static const float kCMDefaultPeakingMix         = 1.0f;

typedef NS_ENUM(NSInteger, CMPeakingColor) {
    CMPeakingColorRed   = 0,
    CMPeakingColorGreen = 1,
    CMPeakingColorBlue  = 2,
    CMPeakingColorWhite = 3
};

typedef NS_ENUM(NSInteger, CMPeakingSensitivity) {
    CMPeakingSensitivityLow    = 0,
    CMPeakingSensitivityMedium = 1,
    CMPeakingSensitivityHigh   = 2
};

typedef NS_ENUM(NSInteger, CMFrameGuideAspect) {
    CMFrameGuideAspectNone   = 0,
    CMFrameGuideAspect239    = 1, // 2.39:1 Anamorphic / Scope
    CMFrameGuideAspect200    = 2, // 2.00:1 Univisium
    CMFrameGuideAspect185    = 3, // 1.85:1 Flat
    CMFrameGuideAspect916    = 4  // 9:16 Vertical social
};

typedef NS_ENUM(NSInteger, CMScopeMode) {
    CMScopeModeOff           = 0,
    CMScopeModeHistogramLuma = 1,
    CMScopeModeHistogramRGB  = 2,
    CMScopeModeWaveformLuma  = 3
};

typedef NS_ENUM(NSInteger, CMVideoRotation) {
    CMVideoRotation0   = 0,
    CMVideoRotation90  = 90,
    CMVideoRotation180 = 180,
    CMVideoRotation270 = 270
};

typedef struct {
    // Focus Peaking (8-tap Sobel on raw Y plane)
    BOOL peakingEnabled;
    CMPeakingColor peakingColor;
    CMPeakingSensitivity peakingSensitivity;
    BOOL peakingMonoBackground;

    // Zebra Exposure Stripes
    BOOL zebraEnabled;
    float zebraHighThreshold; // e.g. 0.95f (95 IRE)
    BOOL zebraMidEnabled;
    float zebraMidThreshold;  // e.g. 0.70f (70 IRE skin tone)

    // False Color (IRE banded mapping)
    BOOL falseColorEnabled;

    // 3D LUT (.cube)
    BOOL lutEnabled;

    // Frame Guides & Aspect Matte
    CMFrameGuideAspect frameGuideAspect;
    float frameMatteOpacity;  // 0.5f (light), 0.75f (medium), 1.0f (deep)
    BOOL ruleOfThirdsEnabled;
    BOOL centerCrossEnabled;
    BOOL safeAreaEnabled;

    // P2-2 / P1-11 (v0.4.5 contract additions)
    float peakingMix;              // default 1.0f (0..1)
    int32_t safeAreaAspectNum;     // default 16; 0 = follow picture
    int32_t safeAreaAspectDen;     // default 9 (>= 1)
    float safeAreaWidthPercent;    // default 90.0f (50..100)

    // Geometry Transform & Focus Zoom
    CMVideoRotation rotation;
    BOOL mirrorHorizontal;
    BOOL flipVertical;
    float zoomScale;          // 1.0 .. 4.0
    CGPoint panOffset;        // Normalized [-0.5 .. 0.5]

    // Scopes (4x4 downsampled Compute Pass)
    CMScopeMode scopeMode;

    // Signal & Recording State
    BOOL isRecording;
    BOOL isSignalLost;
    BOOL isFullRangeYUV;      // NO = Rec.709 Video Range (16..235), YES = Full Range
} CMRenderConfig;

static inline CMRenderConfig CMRenderConfigDefault(void) {
    CMRenderConfig cfg;
    memset(&cfg, 0, sizeof(CMRenderConfig));
    cfg.peakingEnabled = NO;
    cfg.peakingColor = CMPeakingColorRed;
    cfg.peakingSensitivity = CMPeakingSensitivityMedium;
    cfg.peakingMonoBackground = NO;

    cfg.zebraEnabled = NO;
    cfg.zebraHighThreshold = 0.95f;
    cfg.zebraMidEnabled = NO;
    cfg.zebraMidThreshold = 0.70f;

    cfg.falseColorEnabled = NO;
    cfg.lutEnabled = NO;

    cfg.frameGuideAspect = CMFrameGuideAspectNone;
    cfg.frameMatteOpacity = kCMGuideDefaultMatteOpacity;
    cfg.ruleOfThirdsEnabled = NO;
    cfg.centerCrossEnabled = NO;
    cfg.safeAreaEnabled = NO;

    cfg.peakingMix = kCMDefaultPeakingMix;
    cfg.safeAreaAspectNum = kCMSafeAreaDefaultAspectNum;
    cfg.safeAreaAspectDen = kCMSafeAreaDefaultAspectDen;
    cfg.safeAreaWidthPercent = kCMSafeAreaDefaultWidthPct;

    cfg.rotation = CMVideoRotation0;
    cfg.mirrorHorizontal = NO;
    cfg.flipVertical = NO;
    cfg.zoomScale = 1.0f;
    cfg.panOffset = CGPointZero;

    cfg.scopeMode = CMScopeModeOff;
    cfg.isRecording = NO;
    cfg.isSignalLost = NO;
    cfg.isFullRangeYUV = NO;
    return cfg;
}


// Clamp a frame-matte opacity to the frozen legal set {0.5, 0.75, 1.0} (nearest).
static inline float CMGuideNormalizeMatteOpacity(float opacity) {
    if (!(opacity == opacity)) return kCMGuideDefaultMatteOpacity; // NaN
    if (opacity <= (kCMGuideMatteLight + kCMGuideMatteMedium) * 0.5f) return kCMGuideMatteLight;
    if (opacity <= (kCMGuideMatteMedium + kCMGuideMatteDeep) * 0.5f) return kCMGuideMatteMedium;
    return kCMGuideMatteDeep;
}

static inline float CMClampFloat(float v, float lo, float hi) {
    if (!(v == v)) return lo; // NaN -> lo
    if (v < lo) return lo;
    if (v > hi) return hi;
    return v;
}

// Normalize/validate every persisted render-config field (contract §1.4 / §2.1):
//   peakingMix 0..1; frameMatteOpacity in {0.5, 0.75, 1.0};
//   safeAreaAspectNum < 0 -> 0; safeAreaAspectDen <= 0 -> 1 (when num > 0 den forced >= 1);
//   safeAreaWidthPercent clamped to 50..100.
static inline CMRenderConfig CMRenderConfigNormalize(CMRenderConfig cfg) {
    cfg.peakingMix = CMClampFloat(cfg.peakingMix, 0.0f, 1.0f);
    cfg.frameMatteOpacity = CMGuideNormalizeMatteOpacity(cfg.frameMatteOpacity);
    cfg.zebraHighThreshold = CMClampFloat(cfg.zebraHighThreshold, 0.0f, 1.0f);
    cfg.zebraMidThreshold = CMClampFloat(cfg.zebraMidThreshold, 0.0f, 1.0f);
    if (cfg.safeAreaAspectNum < 0) cfg.safeAreaAspectNum = 0;
    if (cfg.safeAreaAspectDen <= 0) cfg.safeAreaAspectDen = 1;
    if (cfg.safeAreaAspectNum > 0 && cfg.safeAreaAspectDen <= 0) cfg.safeAreaAspectDen = 1;
    cfg.safeAreaWidthPercent = CMClampFloat(cfg.safeAreaWidthPercent, kCMSafeAreaMinWidthPct, kCMSafeAreaMaxWidthPct);
    return cfg;
}

static inline vector_float3 CMPeakingColorRGB(CMPeakingColor color) {
    switch (color) {
        case CMPeakingColorRed:   return (vector_float3){1.0f, 0.145f, 0.129f};
        case CMPeakingColorGreen: return (vector_float3){0.133f, 0.855f, 0.369f};
        case CMPeakingColorBlue:  return (vector_float3){0.161f, 0.780f, 1.0f};
        case CMPeakingColorWhite: return (vector_float3){0.98f, 0.98f, 0.98f};
    }
}

static inline float CMPeakingThresholdValue(CMPeakingSensitivity sensitivity) {
    switch (sensitivity) {
        case CMPeakingSensitivityLow:    return 0.55f;
        case CMPeakingSensitivityMedium: return 0.34f;
        case CMPeakingSensitivityHigh:   return 0.20f;
    }
}

static inline float CMFrameGuideTargetRatio(CMFrameGuideAspect aspect) {
    switch (aspect) {
        case CMFrameGuideAspectNone: return 0.0f;
        case CMFrameGuideAspect239:  return 2.39f;
        case CMFrameGuideAspect200:  return 2.00f;
        case CMFrameGuideAspect185:  return 1.85f;
        case CMFrameGuideAspect916:  return 9.0f / 16.0f;
    }
}

#endif /* CMRenderConfig_h */
