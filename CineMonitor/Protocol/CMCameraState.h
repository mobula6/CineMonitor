//
//  CMCameraState.h
//  CineMonitor - Protocol Layer
//
//  Observable camera state model populated from Protobuf v5.0 properties.
//  100% compatible with iOS 10.3.3.
//

#import <Foundation/Foundation.h>
#import "CMProtobufCodec.h"

NS_ASSUME_NONNULL_BEGIN

@interface CMLensInfo : NSObject
@property (nonatomic, copy) NSString *cameraId;
@property (nonatomic, assign) int32_t lensType;
@property (nonatomic, assign) uint32_t focalLengthMM;
@property (nonatomic, assign) float opticalZoomFactor;
@property (nonatomic, assign) float maxAperture;
@property (nonatomic, assign) float zoomMin;
@property (nonatomic, assign) float zoomMax;
@property (nonatomic, assign) BOOL isDisabled;
@property (nonatomic, assign) BOOL isUnavailable;
@property (nonatomic, copy, readonly) NSString *displayLabel;
@end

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

// Exposure & Color
@property (nonatomic, assign) BOOL isoAuto;
@property (nonatomic, assign) uint32_t iso;
@property (nonatomic, assign) uint32_t isoMin;
@property (nonatomic, assign) uint32_t isoMax;

@property (nonatomic, assign) BOOL shutterAuto;
@property (nonatomic, assign) BOOL shutterIsAngle;
@property (nonatomic, assign) uint32_t shutterSpeedDen; // 1/den
@property (nonatomic, assign) float shutterAngle;       // degrees
@property (nonatomic, assign) uint32_t shutterMinDen;
@property (nonatomic, assign) uint32_t shutterMaxDen;

@property (nonatomic, assign) BOOL whiteBalanceAuto;
@property (nonatomic, assign) uint32_t whiteBalanceKelvin;
@property (nonatomic, assign) uint32_t wbMin;
@property (nonatomic, assign) uint32_t wbMax;

@property (nonatomic, assign) BOOL tintAuto;
@property (nonatomic, assign) int32_t tint;
@property (nonatomic, assign) int32_t tintMin;
@property (nonatomic, assign) int32_t tintMax;

@property (nonatomic, assign) float exposureCompStops;
@property (nonatomic, assign) float evMin;
@property (nonatomic, assign) float evMax;

// Lens, Focus & Zoom
@property (nonatomic, copy, nullable) NSString *activeCameraId;
@property (nonatomic, assign) BOOL activeCameraAuto;
@property (nonatomic, copy) NSArray<CMLensInfo *> *availableLenses;
@property (nonatomic, assign) float aperture;
/// Real camera optical/digital zoom factor (distinct from local monitor magnification).
@property (nonatomic, assign) float zoomFactor;
@property (nonatomic, assign) BOOL focusAuto;
@property (nonatomic, assign) BOOL focusLocked;
@property (nonatomic, assign) float focusValue;
@property (nonatomic, assign) float focusMin;
@property (nonatomic, assign) float focusMax;
@property (nonatomic, assign) int32_t stabilizationLevel;

// Power, Storage & Audio
@property (nonatomic, assign) float batteryPercentage; // 0.0 .. 1.0 (or 0..100 normalized to 0..100 in batteryPercentInt)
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
@property (nonatomic, copy, nullable) NSString *selectedLUT;
@property (nonatomic, assign) BOOL isDisplayLUT;
@property (nonatomic, assign) BOOL isRecordLUT;
/// YES when the camera itself is actively applying a display or record LUT.
@property (nonatomic, assign, readonly) BOOL cameraLutEnabled;
/// Active camera-side LUT name if cameraLutEnabled is YES.
@property (nonatomic, copy, readonly, nullable) NSString *cameraLutName;

/// Apply a decoded Protobuf property update.
- (void)applyDecodedProperty:(const cm_pb_property_t *)prop;

/// Formatted running timecode string "HH:MM:SS:FF" (counts locally while recording).
- (NSString *)formattedTimecode;

/// Formatted shutter string ("1/48", "180°", "AUTO").
- (NSString *)formattedShutter;

/// Formatted storage remaining string ("2h 06m" or "18m").
- (NSString *)formattedRemainingStorage;

@end

NS_ASSUME_NONNULL_END
