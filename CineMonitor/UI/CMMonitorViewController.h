//
//  CMMonitorViewController.h
//  CineMonitor
//
//  Main cinema monitor view controller for iPad (iOS 10+; primary device iPad Pro 10.5
//  1112x834pt, iOS 10.3.3). Orchestrates Metal 1.2 zero-copy viewport, 4:3 zero-occlusion HUD,
//  unified overlay coordination (contract P0-1), inline parameter editor (P1-5/P1-6/P1-7),
//  clean feed full-screen (P1-9), guides/safe-area (P1-10/P1-11), audio/language
//  preferences (P1-2/P1-3/P1-4), connection phases (P1-1), telemetry (P2-1) and camera extras (P2-4).
//

#import <UIKit/UIKit.h>
#import <CoreVideo/CoreVideo.h>
#import "../Render/CMRenderConfig.h"
#import "../Protocol/CMCameraState.h"
#import "../Protocol/CMProtocolBridge.h"
#import "../Protocol/CMRemoteController.h"
#import "CMTopBarView.h"
#import "CMConnectionSheetView.h"
#import "CMOverlayCoordinator.h"
#import "CMBottomToolbarView.h"
#import "CMDiagnosticLogger.h"

NS_ASSUME_NONNULL_BEGIN

@class CMMonitorViewController;

@protocol CMMonitorControlDelegate <NSObject>
@optional
// Connection & Discovery
- (void)monitorViewControllerDidRequestRefreshDiscovery:(CMMonitorViewController *)vc;
- (void)monitorViewController:(CMMonitorViewController *)vc
        didRequestConnectHost:(NSString *)host
                         port:(uint16_t)port
                   deviceName:(nullable NSString *)deviceName
                          pin:(nullable NSString *)pin;

/// P1-1: user tapped Cancel on the connecting loading card / PIN cancelling while connecting.
- (void)monitorViewControllerDidRequestCancelConnection:(CMMonitorViewController *)vc;
/// User requested disconnect from the active connected or previewing camera.
- (void)monitorViewControllerDidRequestDisconnect:(CMMonitorViewController *)vc;

// Camera Controls (forwarded to Blackmagic Remote Camera DataChannel)
- (void)monitorViewControllerDidToggleRecord:(CMMonitorViewController *)vc;
- (void)monitorViewController:(CMMonitorViewController *)vc setRecording:(BOOL)recording;
- (void)monitorViewController:(CMMonitorViewController *)vc
         didChangeCameraParam:(CMTopParamSlot)slot
                        value:(double)value;
- (void)monitorViewController:(CMMonitorViewController *)vc
          didToggleAutoForParam:(CMTopParamSlot)slot
                       isAuto:(BOOL)isAuto;

// P1-7 / P1-14 continuous + final named setters (value units per contract §4.3 E).
- (void)monitorViewController:(CMMonitorViewController *)vc
                     didSetISO:(uint32_t)iso
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal;
- (void)monitorViewController:(CMMonitorViewController *)vc
        didSetShutterSpeedDen:(uint32_t)den
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal;
- (void)monitorViewController:(CMMonitorViewController *)vc
           didSetShutterAngle:(float)angleDegrees
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal;
- (void)monitorViewController:(CMMonitorViewController *)vc
   didSetWhiteBalanceKelvin:(uint32_t)kelvin
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal;
- (void)monitorViewController:(CMMonitorViewController *)vc
                    didSetTint:(int32_t)tint
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal;

// P2-4 camera extras panel writes (validated/merged by CMRemoteController).
- (void)monitorViewController:(CMMonitorViewController *)vc
  didRequestSetStabilizationLevel:(int32_t)level;
- (void)monitorViewController:(CMMonitorViewController *)vc
         didRequestSetAperture:(float)aperture;
- (void)monitorViewController:(CMMonitorViewController *)vc
   didRequestSetLightEnabled:(BOOL)enabled
                        value:(uint32_t)value;
- (void)monitorViewController:(CMMonitorViewController *)vc
didRequestSetAutoExposurePreference:(int32_t)pref;

// Unified v0.4.1 Bidirectional Cross-Lens & Continuous Zoom State Machine Hooks
- (void)monitorViewControllerDidBeginZoomInteraction:(CMMonitorViewController *)vc;
- (void)monitorViewController:(CMMonitorViewController *)vc didUpdateTargetGlobalZoom:(float)globalZoom;
- (void)monitorViewController:(CMMonitorViewController *)vc didEndZoomInteractionWithFinalZoom:(float)globalZoom;
/// P1-13 rule 10: idempotent finish of an in-flight zoom interaction (clean feed / background / detach).
- (void)monitorViewControllerDidRequestFinishZoomInteraction:(CMMonitorViewController *)vc;
- (void)monitorViewController:(CMMonitorViewController *)vc didJumpToGlobalZoom:(float)globalZoom;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectPhysicalLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens;
- (void)monitorViewControllerDidEnableAutoLensSwitching:(CMMonitorViewController *)vc;
- (void)monitorViewControllerDidToggleFrontRearCamera:(CMMonitorViewController *)vc;

// Backwards-compatible legacy aliases
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectZoomFactor:(float)zoomFactor;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectLensCameraId:(NSString *)cameraId;
- (void)monitorViewController:(CMMonitorViewController *)vc didChangeFocusNormalized:(float)focusValue final:(BOOL)isFinal;
- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAutoFocus:(BOOL)autoFocus;
- (void)monitorViewController:(CMMonitorViewController *)vc didTapFocusAtNormalizedPoint:(CGPoint)normalizedPoint;
- (void)monitorViewController:(CMMonitorViewController *)vc didChangeExposureComp:(float)evStops;
- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAudioMute:(BOOL)muted;
- (void)monitorViewController:(CMMonitorViewController *)vc didChangeMonitorVolume:(float)volume;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectPreviewProfile:(CMPreviewProfile)profile;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShootingFPSNum:(uint32_t)num den:(uint32_t)den;
- (void)monitorViewController:(CMMonitorViewController *)vc didChangeShutterDisplayMode:(CMShutterDisplayMode)mode;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShutterSpeedDen:(uint32_t)den;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShutterAngle:(float)angleDegrees;
@end

@interface CMMonitorViewController : UIViewController

@property (nonatomic, weak, nullable) id<CMMonitorControlDelegate> controlDelegate;
@property (nonatomic, assign, readonly) CMRenderConfig renderConfig;
@property (nonatomic, assign, readonly) BOOL autoConnectEnabled;
@property (nonatomic, assign, readonly) float monitorVolume;
@property (nonatomic, assign, readonly) BOOL audioMuted;
@property (nonatomic, assign, readonly) CMPreviewProfile preferredPreviewProfile;

/// P2-3: provider forwarded to CMBottomToolbarView's 15Hz audio meter (set by CMSessionCoordinator).
@property (nonatomic, copy, nullable) CMAudioLevelsProvider audioLevelsProvider;
/// P2-3: reset meter to -60 dBFS (disconnect / stream stop / source switch).
- (void)resetAudioMeter;

#pragma mark - P0-1 Unified Overlay Coordination (contract §2.3)

@property (nonatomic, assign, readonly) CMOverlayKind activeOverlay;

- (void)presentOverlay:(CMOverlayKind)kind
             paramSlot:(CMTopParamSlot)slot
                  tool:(CMMonitorToolType)tool
              animated:(BOOL)animated;
- (void)dismissOverlay:(CMOverlayKind)kind animated:(BOOL)animated;
- (void)dismissAllTransientOverlaysAnimated:(BOOL)animated;
/// Blank tap / ESC / back ordering: PIN -> ConnectionSheet -> Diagnostics -> CameraExtras ->
/// GuideConfig -> QuickSettings -> ParamEditor -> MiniConfig. Returns YES if consumed.
- (BOOL)dismissTopOverlayAnimated:(BOOL)animated;

// ESC key handling (UIKeyCommand, iOS 7+; discoverabilityTitle guarded for iOS 13+).
- (BOOL)canBecomeFirstResponder;
- (void)handleEscapeKey:(UIKeyCommand *)cmd;

#pragma mark - P1-1 Connection Phase / Steps (contract §4.3 E)

- (void)updateConnectionPhase:(CMConnectionPhase)phase
                         step:(CMConnectionStep)step
                         host:(nullable NSString *)host
                         port:(uint16_t)port
                   deviceName:(nullable NSString *)deviceName;
- (void)notifyConnectionCancelled;

#pragma mark - P1-14 Parameter Write Failure Rollback

- (void)notifyParameterWriteFailedWithInfo:(CMWriteFailureInfo *)info;

#pragma mark - P1-15 / P1-13 / P2-4 Integration Hooks

- (void)setLocalNetworkHintVisible:(BOOL)visible;
- (void)setZoomTargetAuthoritative:(BOOL)authoritative;
- (void)setZoomTargetAuthoritative:(BOOL)authoritative
                     minGlobalZoom:(float)minZoom
                     maxGlobalZoom:(float)maxZoom;
- (void)updateReadOnlyProps:(NSSet<NSNumber *> *)readOnlyProps;
#pragma mark - Existing Hooks

/// Push a decoded NV12 CVPixelBufferRef from VideoToolbox (thread-safe).
- (void)pushVideoPixelBuffer:(CVPixelBufferRef)pixelBuffer;

/// Push a decoded 3-plane YUV420P frame from FFmpeg HEVC NEON decoder (zero CPU conversion).
- (void)pushYUV420PPlaneY:(const uint8_t *)y
                  strideY:(int)sy
                   planeU:(const uint8_t *)u
                  strideU:(int)su
                   planeV:(const uint8_t *)v
                  strideV:(int)sv
                    width:(int)w
                   height:(int)h;

/// Directly bind Protocol layer CMCameraState + CMSessionState + Media telemetry into the HUD.
- (void)updateWithCameraState:(CMCameraState *)state
                 sessionState:(CMSessionState)sessionState
                 networkRTTMs:(NSInteger)rttMs
                  bitrateMbps:(double)bitrateMbps
                  receivedFPS:(double)fps
             reconnectAttempt:(NSInteger)attempt;

/// Update top HUD telemetry (FPS, Shutter, ISO, WB, Timecode, Battery, Storage, Network, Reconnect).
- (void)updateTelemetry:(CMCameraHUDTelemetry *)telemetry;

/// Update lens-locked state from CMZoomController (distinguishes Auto Switch vs Locked single lens).
- (void)setLensLocked:(BOOL)locked;

/// Notify UI that preview FPS hot-switch has begun (keeps last frame, shows gentle banner).
- (void)notifyDidBeginSwitchingPreviewProfile:(CMPreviewProfile)targetProfile;

/// Notify UI that preview FPS hot-switch completed (confirms highlight or rolls back + toast on failure).
- (void)notifyDidCompleteSwitchingPreviewProfile:(CMPreviewProfile)activeProfile
                                         success:(BOOL)success
                                          reason:(nullable NSString *)reason;

/// Update bottom dual-channel audio meter (dBFS: -60.0 .. 0.0). Legacy direct path.
- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB;

/// Update Bonjour discovered cameras inside the connection sheet.
- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras;

/// Present or dismiss connection sheet & PIN prompt.
- (void)presentConnectionSheet;
- (void)dismissConnectionSheet;
- (void)promptForPINOnHost:(NSString *)host
                      port:(uint16_t)port
                deviceName:(nullable NSString *)deviceName
              errorMessage:(nullable NSString *)errorMsg;
- (void)notifyPINAuthFailed:(nullable NSString *)message;

/// Show clear localized connection error with one-tap Retry / Re-pair inside connection sheet.
- (void)notifyConnectionFailedWithReason:(NSString *)reason
                                    host:(nullable NSString *)host
                                    port:(uint16_t)port
                              deviceName:(nullable NSString *)deviceName;

/// Notify parameter write failure with non-blocking toast and immediately revert HUD to true camera state.
- (void)notifyParameterWriteFailedWithReason:(NSString *)reason
                                 revertState:(nullable CMCameraState *)trueState;

/// Show a non-blocking cinema toast banner (isError = red, NO = amber).
- (void)showNonBlockingToast:(NSString *)message isError:(BOOL)isError;

/// Feed unified pipeline diagnostic snapshot into CMDiagnosticLogger (merges Metal render avg ms).
- (void)updateDiagnosticSnapshot:(CMDiagnosticSnapshot *)snapshot;

/// Attempt to auto-connect last remembered camera if user enabled launch auto-connect.
- (BOOL)attemptAutoConnectLastCameraIfEnabled;

/// Load a .cube 3D LUT file into the Metal renderer.
- (BOOL)loadLUTAtPath:(NSString *)filePath error:(NSError * _Nullable * _Nullable)error;

@end

NS_ASSUME_NONNULL_END
