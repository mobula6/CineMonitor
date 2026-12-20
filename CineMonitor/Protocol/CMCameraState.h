//
//  CMCameraState.h
//  CineMonitor - Protocol Layer
//
//  Observable camera state model populated 100% dynamically from Protobuf v5.0.
//  Zero hardcoded iPhone model lens assumptions. 100% compatible with iOS 10.3.3.
//

#import <Foundation/Foundation.h>
#import "CMProtobufCodec.h"
#import "CMProtocolBridge.h"
#if __has_include(<UIKit/UIKit.h>)
#import "CMCompatibility.h"
#endif

NS_ASSUME_NONNULL_BEGIN

// MARK: - P2-1 Decode Path Telemetry Helpers (protocol/state → I4 diagnostics)

/// Display text for a protocol video codec: "H.264" / "HEVC" / "HEVC 10bit" /
/// "HEVC 422 10bit" / "--".
NSString *CMRemoteVideoCodecDisplayText(CMRemoteVideoCodec codec);
/// Numeric CMDecodeBackend value: 0 None, 1 Hard (H.264 VideoToolbox), 2 Soft (HEVC FFmpeg NEON).
NSInteger CMDecodeBackendValueForRemoteVideoCodec(CMRemoteVideoCodec codec);
/// Decoder implementation name: "VideoToolbox H.264" / "FFmpeg HEVC NEON" / @"".
NSString *CMDecoderNameForRemoteVideoCodec(CMRemoteVideoCodec codec);

@interface CMShootingFrameRateOption : NSObject
@property (nonatomic, assign, readonly) uint32_t num;
@property (nonatomic, assign, readonly) uint32_t den;
@property (nonatomic, assign, readonly) double value;
@property (nonatomic, copy, readonly) NSString *displayLabel;
- (instancetype)initWithNum:(uint32_t)num den:(uint32_t)den NS_DESIGNATED_INITIALIZER;
- (instancetype)init NS_UNAVAILABLE;
@end

typedef NS_ENUM(NSInteger, CMCameraLensKind) {
    CMCameraLensKindUnknown = 0,
    CMCameraLensKindUltraWide = 1, // Back Ultra Wide (e.g. 0.5x / 13mm)
    CMCameraLensKindWideMain  = 2, // Back Main Wide (e.g. 1.0x / 24-26mm)
    CMCameraLensKindTelephoto = 3, // Back Telephoto (only if physically reported by device)
    CMCameraLensKindFront     = 4, // Front Camera (main or wide)
    CMCameraLensKindAuto      = 5  // Virtual "LensAuto" cross-lens entry if reported
};

@interface CMCameraLens : NSObject

@property (nonatomic, copy) NSString *cameraId;
@property (nonatomic, assign) int32_t lensType; // Raw proto LensType (1..7)
@property (nonatomic, assign, readonly) CMCameraLensKind lensKind;
@property (nonatomic, assign, readonly) BOOL isFront;
@property (nonatomic, assign, readonly) BOOL isAutoLens;

@property (nonatomic, assign) uint32_t focalLengthMM;       // Equivalent focal length mm (0 if omitted)
@property (nonatomic, assign) float opticalZoomFactor;      // e.g. 0.5, 1.0, 2.0, 3.0
@property (nonatomic, assign) float maxAperture;            // e.g. 1.6, 2.4
@property (nonatomic, assign) float zoomMin;                // Protocol-reported min zoom
@property (nonatomic, assign) float zoomMax;                // Protocol-reported max zoom
@property (nonatomic, assign) BOOL isDisabled;
@property (nonatomic, assign) BOOL isUnavailable;

// Aliases / derived capabilities for UI clarity
@property (nonatomic, assign, readonly) uint32_t equivalentFocalLengthMm;
/// Global zoom range of this lens (relative to the 1x wide baseline, e.g. 0.6..6.0 for an
/// ultra-wide lens with local range 1..10, or identical to protocol values on global-scale cameras).
@property (nonatomic, assign, readonly) float minZoomFactor;
@property (nonatomic, assign, readonly) float maxZoomFactor;
/// YES when the camera reports CAM_ZOOM / AVAILABLE_CAMS zoom_min..zoom_max relative to this
/// lens's own optical base (Xiaomi Blackmagic Camera: every physical lens reports zoom_min=1.0
/// while optical_zoom_factor is 0.6 / 1.0 / 2.0). NO for global-scale metadata (iPhone-style,
/// where zoom_min equals the optical base or is a sub-1x global bound).
@property (nonatomic, assign, readonly) BOOL usesLocalZoomScale;
@property (nonatomic, assign, readonly) float globalMinZoomFactor;
@property (nonatomic, assign, readonly) float globalMaxZoomFactor;
@property (nonatomic, assign, readonly) float localMinZoomFactor;
@property (nonatomic, assign, readonly) float localMaxZoomFactor;
/// Convert between global zoom (0.6x..Nx relative to wide main) and the camera's CAM_ZOOM wire value.
- (float)protocolZoomForGlobalZoom:(float)globalZoom;
- (float)globalZoomForProtocolZoom:(float)protocolZoom;
@property (nonatomic, assign, readonly) BOOL supportsContinuousZoom;
@property (nonatomic, assign, readonly) BOOL supportsManualFocus;

/// Localized/concise display name (e.g. "超广角 0.5x", "广角 1x", "前置").
@property (nonatomic, copy, readonly) NSString *displayName;
/// Short top-bar badge label (e.g. "13mm", "26mm", "前置").
@property (nonatomic, copy, readonly) NSString *displayLabel;

@end

/// Backwards-compatible alias for earlier callers.
typedef CMCameraLens CMLensInfo;

@interface CMCameraState : NSObject

// Identity
@property (nonatomic, copy, nullable) NSString *deviceName;
@property (nonatomic, copy, nullable) NSString *modelName;
@property (nonatomic, copy, nullable) NSString *slateName;
@property (nonatomic, copy, nullable) NSString *appVersion;
@property (nonatomic, copy) NSArray<NSNumber *> *supportedVideoCodecs; // NSNumber of CMRemoteVideoCodec

// P2-1 decode path telemetry (derived from the negotiated StartPreview codec).
@property (nonatomic, assign) CMRemoteVideoCodec activeVideoCodec; // Unspecified until StartPreview / after stop
@property (nonatomic, copy, readonly) NSString *videoCodecText; // "H.264"/"HEVC"/"HEVC 10bit"/"HEVC 422 10bit"/"--"
#if __has_include(<UIKit/UIKit.h>)
@property (nonatomic, assign, readonly) CMDecodeBackend decodeBackend; // None/Hard/Soft
#endif
@property (nonatomic, assign, readonly) NSInteger decodeBackendValue; // 0=None, 1=Hard, 2=Soft
@property (nonatomic, copy, readonly) NSString *decoderName; // "VideoToolbox H.264"/"FFmpeg HEVC NEON"/@""
@property (nonatomic, assign, readonly) BOOL videoDecoderSoftware;
@property (nonatomic, assign, readonly) BOOL videoDecoderHardwareAccelerated;
@property (nonatomic, copy, readonly) NSArray<NSString *> *supportedVideoCodecNames;

// Recording & Timecode
@property (nonatomic, assign) BOOL isRecording;
@property (nonatomic, assign) BOOL isWritingToStorage;
@property (nonatomic, assign) BOOL isRecordingPaused;
@property (nonatomic, assign) uint32_t recordingStartSystemSeconds;
@property (nonatomic, assign) uint32_t recordingStartFrameCount;
@property (nonatomic, assign) uint32_t lastRecordedDurationSeconds;
@property (nonatomic, assign) uint32_t lastRecordedDurationFrames;
@property (nonatomic, assign) NSTimeInterval localRecordStartedMonotonic;

// Format & FPS
@property (nonatomic, assign) uint32_t videoWidth;
@property (nonatomic, assign) uint32_t videoHeight;
@property (nonatomic, assign) int32_t colorSpace;
@property (nonatomic, assign) BOOL isOpenGate;
@property (nonatomic, assign) uint32_t fpsNum;
@property (nonatomic, assign) uint32_t fpsDen;
@property (nonatomic, assign) uint32_t fpsMinNum;
@property (nonatomic, assign) uint32_t fpsMaxNum;
@property (nonatomic, assign, readonly) double frameRate;
/// Discrete valid shooting frame rates (decoupled from monitor preview FPS).
@property (nonatomic, copy, readonly) NSArray<CMShootingFrameRateOption *> *availableShootingFrameRates;
@property (nonatomic, copy, readonly) NSString *formattedShootingFrameRate;

// Exposure & Color
@property (nonatomic, assign) BOOL isoAuto;
@property (nonatomic, assign) uint32_t iso;
@property (nonatomic, assign) uint32_t isoMin;
@property (nonatomic, assign) uint32_t isoMax;

@property (nonatomic, assign) BOOL shutterAuto;
@property (nonatomic, assign) CMShutterDisplayMode shutterDisplayMode;
@property (nonatomic, assign) BOOL shutterIsAngle;
@property (nonatomic, assign) uint32_t shutterSpeedDen; // 1/den
@property (nonatomic, assign) float shutterAngle;       // degrees (derived or direct)
@property (nonatomic, assign) uint32_t shutterMinDen;
@property (nonatomic, assign) uint32_t shutterMaxDen;
@property (nonatomic, copy, readonly) NSArray<NSNumber *> *availableShutterSpeedDens;
@property (nonatomic, copy, readonly) NSArray<NSNumber *> *availableShutterAngles;

/// Exact shutter conversions using actual camera shooting FPS (never monitor FPS).
- (uint32_t)shutterSpeedDenominatorForAngle:(float)angleDegrees;
- (float)shutterAngleForSpeedDenominator:(uint32_t)den;

@property (nonatomic, assign) BOOL whiteBalanceAuto;
@property (nonatomic, assign) uint32_t whiteBalanceKelvin;
@property (nonatomic, assign) uint32_t wbMin;
@property (nonatomic, assign) uint32_t wbMax;

@property (nonatomic, assign) BOOL tintAuto;
@property (nonatomic, assign) int32_t tint;
@property (nonatomic, assign) int32_t tintMin;
@property (nonatomic, assign) int32_t tintMax;

@property (nonatomic, assign) BOOL exposureBiasEnabled;
@property (nonatomic, assign) float exposureCompStops;
@property (nonatomic, assign) float evMin;
@property (nonatomic, assign) float evMax;

// Lens, Focus & Zoom (100% Dynamic, Single Source of Truth)
@property (nonatomic, copy, nullable) NSString *activeCameraId;
@property (nonatomic, assign) BOOL activeCameraAuto;
@property (nonatomic, assign) BOOL supportsAutoLensSwitching;
/// All usable physical lenses sorted: rear (widest -> longest), then front.
@property (nonatomic, copy) NSArray<CMCameraLens *> *availableLenses;
/// Currently active lens matched by activeCameraId (nil if not yet synced).
@property (nonatomic, strong, readonly, nullable) CMCameraLens *activeLens;
@property (nonatomic, assign, readonly) BOOL isFrontCameraActive;
@property (nonatomic, assign, readonly) BOOL hasFrontCamera;
@property (nonatomic, assign, readonly) BOOL hasRearCamera;
/// Effective continuous zoom bounds for the active side (rear spans across rear lenses; front uses front bounds).
@property (nonatomic, assign, readonly) float currentZoomMin;
@property (nonatomic, assign, readonly) float currentZoomMax;
/// Quick optical zoom stops derived strictly from rear physical lenses (e.g. @[0.5, 1.0] on iPhone 13).
@property (nonatomic, copy, readonly) NSArray<NSNumber *> *rearOpticalZoomStops;

@property (nonatomic, assign) float aperture;
/// Real camera optical/digital zoom factor (distinct from local monitor magnification).
/// Raw protocol CAM_ZOOM value (camera-local for lenses with usesLocalZoomScale == YES).
@property (nonatomic, assign) float zoomFactor;
/// zoomFactor converted to the global scale (optical base * local zoom when needed).
@property (nonatomic, assign, readonly) float globalZoomFactor;
/// Convert raw protocol CAM_ZOOM values for the currently active lens.
- (float)globalZoomForProtocolZoom:(float)protocolZoom;
- (float)protocolZoomForGlobalZoom:(float)globalZoom;
@property (nonatomic, assign) BOOL focusAuto;
@property (nonatomic, assign) BOOL focusLocked;
@property (nonatomic, assign) BOOL aeAfLocked;
@property (nonatomic, assign) float focusValue;
@property (nonatomic, assign) float focusMin;
@property (nonatomic, assign) float focusMax;
@property (nonatomic, assign) int32_t stabilizationLevel;

// Power, Storage & Audio
@property (nonatomic, assign) float batteryPercentage;
@property (nonatomic, assign, readonly) NSInteger batteryPercentInt;
@property (nonatomic, copy, nullable) NSString *storageName;
@property (nonatomic, assign) uint64_t storageTotalBytes;
@property (nonatomic, assign) uint64_t storageFreeBytes;
@property (nonatomic, assign) uint64_t storageRuntimeSeconds;
@property (nonatomic, copy, nullable) NSString *audioSourceName;
@property (nonatomic, assign) uint32_t audioChannels;

// Misc & Camera-Side LUT State (for double-LUT warning)
@property (nonatomic, assign) int32_t orientation;
@property (nonatomic, assign) BOOL isVerticalVideo;
@property (nonatomic, assign) BOOL lightEnabled;
@property (nonatomic, assign) uint32_t lightValue;
@property (nonatomic, copy) NSArray<NSString *> *availableLUTs;
@property (nonatomic, copy, nullable) NSString *selectedLUT;
@property (nonatomic, assign) BOOL isDisplayLUT;
@property (nonatomic, assign) BOOL isRecordLUT;
@property (nonatomic, assign, readonly) BOOL cameraLutEnabled;
@property (nonatomic, copy, readonly, nullable) NSString *cameraLutName;

// P2-4 Extended camera properties (from property matrix / probe v3)
@property (nonatomic, assign) float focusMarkerPos;            // 17 f1 float (e.g. 0.5)
@property (nonatomic, assign) int32_t focusMarkerState;        // 17 f5 varint (e.g. 2)
@property (nonatomic, assign) int32_t cameraStateCode;         // 20 f1 varint (e.g. 2)
@property (nonatomic, assign) BOOL cloudStateRawPresent;       // 21 present (empty value in probe)
@property (nonatomic, copy) NSArray<NSNumber *> *availableApertures;        // 31 f2 packed float32 (e.g. [1.79])
@property (nonatomic, copy, nullable) NSString *apertureLensName;           // 31 f1 string
@property (nonatomic, copy) NSArray<NSNumber *> *availableStabilizationLevels; // 32 f2 packed varint (e.g. [1,2])
@property (nonatomic, copy, nullable) NSString *stabilizationLensName;      // 32 f1 string
@property (nonatomic, copy) NSArray<NSString *> *availableSettingsPresets;  // 35 list (empty on probe)
@property (nonatomic, copy, nullable) NSString *settingsPreset;             // 36 string (empty on probe)
@property (nonatomic, assign) float zoomTransition;            // 37 f1 float32 (e.g. 1.0)
@property (nonatomic, copy) NSArray<NSNumber *> *availableAutoExposurePreferences; // 38 packed varint ([3])
@property (nonatomic, assign) int32_t autoExposurePreference;  // 39 f1 varint (3)
@property (nonatomic, assign) BOOL continuousRecordingUnsupported; // 43 no response within 2s
@property (nonatomic, assign) BOOL flickerFreeShutterUnsupported;  // 44 no response within 2s

/// Convenience range readiness checks (P1-14: ranges only from camera-reported properties).
@property (nonatomic, assign, readonly) BOOL hasIsoRange;
@property (nonatomic, assign, readonly) BOOL hasWBRange;
@property (nonatomic, assign, readonly) BOOL hasTintRange;
@property (nonatomic, assign, readonly) BOOL hasEVRange;
@property (nonatomic, assign, readonly) BOOL hasFocusRange;

/// Apply a decoded Protobuf property update.
- (void)applyDecodedProperty:(const cm_pb_property_t *)prop;

/// Formatted running timecode string "HH:MM:SS:FF".
- (NSString *)formattedTimecode;

/// Formatted shutter string ("1/48", "180°", "AUTO").
- (NSString *)formattedShutter;

/// Formatted storage remaining string ("2h 06m" or "18m").
- (NSString *)formattedRemainingStorage;

@end

NS_ASSUME_NONNULL_END
