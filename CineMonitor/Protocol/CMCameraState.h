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

NS_ASSUME_NONNULL_BEGIN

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
@property (nonatomic, assign, readonly) float minZoomFactor;
@property (nonatomic, assign, readonly) float maxZoomFactor;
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
@property (nonatomic, assign) float zoomFactor;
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
