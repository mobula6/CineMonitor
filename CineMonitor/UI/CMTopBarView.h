//
//  CMTopBarView.h
//  CineMonitor
//
//  104pt Top HUD Bar (28pt system telemetry + 76pt 5-slot cinema parameter strip).
//

#import <UIKit/UIKit.h>
#import "CMCompatibility.h"

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMTopParamSlot) {
    CMTopParamSlotNone = -1,
    CMTopParamSlotFPS = 0,
    CMTopParamSlotShutter,
    CMTopParamSlotLens,
    CMTopParamSlotISO,
    CMTopParamSlotWB
};

typedef NS_ENUM(NSInteger, CMConnectionStatus) {
    CMConnectionStatusDisconnected = 0,
    CMConnectionStatusConnecting,
    CMConnectionStatusConnected,
    CMConnectionStatusReconnecting
};

@interface CMCameraHUDTelemetry : NSObject
@property (nonatomic, assign) CMConnectionStatus connectionStatus;
@property (nonatomic, copy) NSString *deviceName;
@property (nonatomic, assign) NSInteger reconnectAttempt;

@property (nonatomic, assign) NSInteger batteryPercent;     // 0..100, -1 unknown
@property (nonatomic, copy) NSString *storageText;          // e.g. "128GB · 01:42"
@property (nonatomic, assign) NSInteger networkRTTMs;
@property (nonatomic, assign) double bitrateMbps;
@property (nonatomic, assign) double receivedFPS;

@property (nonatomic, copy) NSString *fpsText;              // e.g. "24.00"
@property (nonatomic, copy) NSString *shutterText;          // e.g. "180.0°"
@property (nonatomic, copy) NSString *lensText;             // e.g. "24mm f/1.6"
@property (nonatomic, copy) NSString *timecodeText;         // e.g. "00:14:32:18"
@property (nonatomic, copy) NSString *resolutionText;
@property (nonatomic, copy) NSString *formatSubtitle;       // e.g. "STBY · 3840×2160 · Rec.709"
@property (nonatomic, copy) NSString *isoText;              // e.g. "800"
@property (nonatomic, copy) NSString *wbText;               // e.g. "5600K"
@property (nonatomic, copy) NSString *tintText;             // e.g. "+2"
@property (nonatomic, copy) NSString *codecBadgeText;       // legacy display fallback
@property (nonatomic, copy) NSString *colorSpaceBadgeText;  // e.g. "Rec.709"
@property (nonatomic, assign) BOOL isRecording;

// P2-1 decode path telemetry (contract §3.1 / §3.3)
@property (nonatomic, copy) NSString *videoCodec;            // @"HEVC" / @"H.264" / @"HEVC 10bit" / @"HEVC 422 10bit" / @"--"
@property (nonatomic, assign) CMDecodeBackend decodeBackend; // None / Hard / Soft
@property (nonatomic, copy) NSString *decoderName;           // @"VideoToolbox H.264" / @"FFmpeg HEVC NEON"
@property (nonatomic, copy) NSString *videoProfile;
@property (nonatomic, copy) NSString *audioCodecName;
@property (nonatomic, assign) NSInteger audioSampleRate;
@property (nonatomic, assign) NSInteger audioChannels;
@property (nonatomic, copy) NSArray<NSString *> *supportedVideoCodecs;
@property (nonatomic, assign) NSInteger recordingColorSpace; // protocol RECORDING_FORMAT.color_space
@property (nonatomic, assign) BOOL isOpenGate;

+ (instancetype)defaultStandbyTelemetry;
@end

@class CMTopBarView;

@protocol CMTopBarViewDelegate <NSObject>
- (void)topBarView:(CMTopBarView *)topBar didSelectParamSlot:(CMTopParamSlot)slot;
- (void)topBarViewDidTapConnectionOrSettings:(CMTopBarView *)topBar;
@optional
- (void)topBarViewDidTapSettings:(CMTopBarView *)topBar;
@end

@interface CMTopBarView : UIView

@property (nonatomic, weak, nullable) id<CMTopBarViewDelegate> delegate;
@property (nonatomic, assign) CMTopParamSlot activeSlot;
@property (nonatomic, strong, readonly) UIView *telemetryBand;
- (void)positionTelemetryInArea:(CGRect)area clean:(BOOL)clean;

- (void)updateWithTelemetry:(CMCameraHUDTelemetry *)telemetry;
- (void)reloadLocalizedStrings;

// MARK: - P1-5/P1-6 Parameter editor chrome coordination (driven by CMParameterWheelView)

/// Frame of a parameter slot button in this view's coordinate space (CGRectZero for invalid slot).
- (CGRect)slotRectForParamSlot:(CMTopParamSlot)slot;

/// While the inline parameter editor is open for `slot`, the other 4 slots compress/fade
/// toward the nearest edge (160ms) and the telemetry timecode fades out (140ms).
/// Pass CMTopParamSlotNone to restore everything (140ms restore).
- (void)setParameterEditorActiveSlot:(CMTopParamSlot)slot animated:(BOOL)animated;

/// Currently highlighted parameter slot for editor chrome (CMTopParamSlotNone when closed).
@property (nonatomic, assign, readonly) CMTopParamSlot editorChromeSlot;

/// Programmatically ask the delegate to select a slot (used by CMParameterWheelView when the
/// user taps a different faded slot while the editor is open -> slot-switch morph).
/// Returns YES when the delegate handled the request.
- (BOOL)requestParamSlotSelection:(CMTopParamSlot)slot;

@end

NS_ASSUME_NONNULL_END
