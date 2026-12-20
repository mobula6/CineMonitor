//
//  CMRemoteController.h
//  CineMonitor - Protocol Layer
//
//  Full Blackmagic Camera Remote Protocol v5.0 session controller.
//  Manages WS signaling, SHA-256 challenge-response auth, WebRTC handoff,
//  DataChannel Protobuf control, iOS write readback, clean disconnect, and
//  exponential backoff auto-reconnect.
//

#import <Foundation/Foundation.h>
#import "CMProtocolBridge.h"
#import "CMCameraState.h"
#import "CMZoomController.h"

NS_ASSUME_NONNULL_BEGIN

@class CMRemoteController;

typedef void (^CMProtocolDiagLogHandler)(NSString *message);

/// P1-14 write error classification (shared by protocol delegate + UI toasts).
typedef NS_ENUM(NSInteger, CMWriteErrorCode) {
    CMWriteErrorCodeUnknown = 0,
    CMWriteErrorCodeInvalidValue,
    CMWriteErrorCodeOutOfRange,
    CMWriteErrorCodeReadOnly,
    CMWriteErrorCodeTimeout,
    CMWriteErrorCodeDisconnected,
    CMWriteErrorCodeSendFailed
};

/// Detailed parameter write failure info delivered via didFailWriteWithInfo:.
@interface CMWriteFailureInfo : NSObject
@property (nonatomic, assign) cm_pb_property_id_t propertyId;
@property (nonatomic, copy) NSString *paramKey;           // iso/wb/tint/shutter/focus/ev/stabilization/aperture/light/ae_pref
@property (nonatomic, copy, nullable) NSNumber *targetValue;
@property (nonatomic, copy, nullable) NSNumber *rangeMin;
@property (nonatomic, copy, nullable) NSNumber *rangeMax;
@property (nonatomic, assign) BOOL isAuto;
@property (nonatomic, assign) CMWriteErrorCode errorCode;
@property (nonatomic, assign) int32_t statusCode;          // camera status code; -1 for local failure
@property (nonatomic, copy) NSString *reason;
@end

/// Per-second DataChannel/property diagnostics for recording-stutter analysis.
typedef struct {
    uint64_t totalMessages;
    uint64_t readPropResp;
    uint64_t propChanged;
    uint64_t sdpRequests;
    uint64_t framesDroppedEvents;
    uint64_t lastFramesDropped;
    uint64_t recordingStateMsgs;
    uint64_t recordingFormatMsgs;
    uint64_t otherPropMsgs;
    uint64_t propertyHistogram[64];
    uint64_t unmatchedWriteResponses;
    uint64_t controllerIdMissingMatches;
} CMProtocolDiagSnapshot;

@protocol CMRemoteControllerDelegate <NSObject>
- (void)remoteController:(CMRemoteController *)controller
          didChangeState:(CMSessionState)state
                  detail:(nullable NSString *)detail;
- (void)remoteController:(CMRemoteController *)controller
          didUpdateState:(CMCameraState *)cameraState
              propertyId:(cm_pb_property_id_t)propertyId;
@optional
- (void)remoteController:(CMRemoteController *)controller
     didReceiveErrorCode:(int32_t)errorCode
                 message:(NSString *)message;
/// Invoked when the camera rejects a parameter write (state is automatically read back/rolled back).
- (void)remoteController:(CMRemoteController *)controller
    didFailWriteProperty:(cm_pb_property_id_t)propertyId
              statusCode:(int32_t)statusCode
                  reason:(NSString *)reason;
/// P1-14 detailed parameter write failure callback (preferred by UI; legacy callback above is also invoked).
- (void)remoteController:(CMRemoteController *)controller didFailWriteWithInfo:(CMWriteFailureInfo *)info;
/// Invoked when a start/stop/pause recording command fails on the camera.
- (void)remoteController:(CMRemoteController *)controller
 didFailRecordingCommand:(BOOL)isStart
              statusCode:(int32_t)statusCode
                  reason:(NSString *)reason;
/// Invoked when monitor preview profile switching begins (UI keeps last frame & shows switching banner).
- (void)remoteController:(CMRemoteController *)controller
didBeginSwitchingPreviewProfile:(CMPreviewProfile)targetProfile;
/// Invoked when preview profile switching finishes (either new stream recovered, or rolled back on timeout/failure).
- (void)remoteController:(CMRemoteController *)controller
didCompleteSwitchingPreviewProfile:(CMPreviewProfile)effectiveProfile
                 success:(BOOL)success
                  reason:(nullable NSString *)reason;
@end

@interface CMRemoteController : NSObject <CMWebRTCTransportDelegate>

@property (nonatomic, weak, nullable) id<CMRemoteControllerDelegate> delegate;
@property (nonatomic, strong, nullable) id<CMWebRTCTransport> webrtcTransport;

@property (nonatomic, strong, readonly) CMCameraState *cameraState;
@property (nonatomic, strong, readonly) CMZoomController *zoomController;
@property (nonatomic, assign, readonly) CMSessionState sessionState;
/// Property IDs that the camera rejected with status 3 (READ_ONLY) in this session.
@property (nonatomic, copy, readonly) NSSet<NSNumber *> *readOnlyProps;
@property (nonatomic, assign) BOOL autoReconnect; // Default YES
@property (nonatomic, assign) CMPreviewProfile previewProfile; // Default CMPreviewProfileAutoCap30
@property (nonatomic, assign, readonly) BOOL isSwitchingPreviewProfile;

- (instancetype)initWithControllerName:(NSString *)controllerName NS_DESIGNATED_INITIALIZER;
- (instancetype)init NS_UNAVAILABLE;

/// Connect to a Blackmagic Camera Remote Camera endpoint.
/// Password (PIN) is supplied at runtime (from UI/Keychain), never hardcoded.
- (void)connectToHost:(NSString *)host port:(uint16_t)port pin:(NSString *)pin;

/// Update the next attempt only for the same camera while waiting to reconnect.
- (void)refreshPortForHost:(NSString *)host port:(uint16_t)port;

/// Cleanly disconnect (sends DisconnectEvent -> closes DataChannel -> closes PeerConnection)
/// so the phone listener does not wedge for 20s.
- (void)disconnectCleanly:(BOOL)clean;
/// One media recovery attempt after the coordinator exhausts local first-frame retries.
- (void)retryMissingStream;

/// Request live preview stream (auto-prefers H.264 if advertised by phone, else H.265 Main).
/// Passing fps == 0 resolves the target preview FPS from `previewProfile`.
- (void)startPreviewWithFPS:(uint32_t)fps audioChannels:(uint32_t)audioChannels;
- (void)stopPreview;

/// Switch real protocol-backed preview frame rate profile (does NOT alter iPhone local recording FPS).
/// Keeps control channel alive and last video frame visible; auto-rolls back if new stream fails to recover.
- (void)applyPreviewProfile:(CMPreviewProfile)profile;

/// Called by SessionCoordinator/Media layer when the first decoded frame of the new preview stream arrives.
- (void)notifyPreviewStreamRecovered;

/// Refresh all core camera properties.
- (void)readAllProperties;

#pragma mark - Camera Controls

- (void)startRecordingWithDimScreen:(BOOL)dimScreen;
- (void)stopRecording;
- (void)pauseRecording;
- (void)identifyCamera;

/// P1-7/P1-14 named final entry points (old no-final methods below forward with final:YES).
- (void)setISO:(uint32_t)iso isAuto:(BOOL)isAuto final:(BOOL)isFinal;
- (void)setShutterDisplayMode:(CMShutterDisplayMode)mode;
- (void)setShutterSpeedDenominator:(uint32_t)den isAuto:(BOOL)isAuto final:(BOOL)isFinal;
- (void)setShutterAngle:(float)angleDegrees isAuto:(BOOL)isAuto final:(BOOL)isFinal;
- (void)setWhiteBalanceKelvin:(uint32_t)kelvin isAuto:(BOOL)isAuto final:(BOOL)isFinal;
- (void)setTint:(int32_t)tint isAuto:(BOOL)isAuto final:(BOOL)isFinal;
- (void)setExposureCompensation:(float)stops final:(BOOL)isFinal;
- (void)setFocusValue:(float)value isAuto:(BOOL)isAuto final:(BOOL)isFinal;
- (void)setAperture:(float)aperture;
- (void)setAutoExposurePreference:(int32_t)pref;

// Legacy convenience entry points (final:YES).
- (void)setISO:(uint32_t)iso isAuto:(BOOL)isAuto;
- (void)setShutterSpeedDenominator:(uint32_t)den isAuto:(BOOL)isAuto;
- (void)setShutterAngle:(float)angleDegrees isAuto:(BOOL)isAuto;
- (void)setWhiteBalanceKelvin:(uint32_t)kelvin isAuto:(BOOL)isAuto;
- (void)setTint:(int32_t)tint isAuto:(BOOL)isAuto;
- (void)setExposureCompensation:(float)stops;
- (void)setFocusValue:(float)value isAuto:(BOOL)isAuto;
- (void)setFocusLocked:(BOOL)locked;
- (void)tapFocusAtNormalizedPointX:(float)x y:(float)y;
- (void)lockExposureAndFocusAtNormalizedPointX:(float)x y:(float)y;
- (void)unlockFocusAndExposure;

/// Unified bidirectional zoom & lens interaction API (delegates to `zoomController`).
- (void)beginZoomInteraction;
- (void)updateTargetGlobalZoom:(float)globalZoom;
- (void)endZoomInteractionWithFinalGlobalZoom:(float)globalZoom;
- (void)jumpToGlobalZoom:(float)globalZoom;
- (void)selectPhysicalLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens;
- (void)enableAutoLensSwitching;

/// Convenience single-shot zoom (forwards to `zoomController jumpToGlobalZoom:`).
- (void)setZoomFactor:(float)zoomFactor;

/// Switch to a specific physical cameraId from `cameraState.availableLenses`.
- (void)selectCameraId:(NSString *)cameraId;
- (void)setActiveCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto;

/// Independent front/rear camera switching (remembers last active rear lens).
- (void)switchToFrontCamera:(BOOL)front;
- (void)toggleFrontRearCamera;

- (void)setFrameRateNum:(uint32_t)num den:(uint32_t)den;
- (void)setStabilizationLevel:(int32_t)level;
- (void)setTorchEnabled:(BOOL)enabled level:(uint32_t)level;
- (void)setLUTName:(nullable NSString *)lutName display:(BOOL)display record:(BOOL)record;

/// Opt-in diagnostic event sink (wired only when CM_REC_DIAG=1 / CM_DEBUG_RECORD_DIAG=1).
@property (nonatomic, copy, nullable) CMProtocolDiagLogHandler diagEventHandler;

/// Consume and reset the per-second protocol-layer diagnostics counters (thread-safe).
- (CMProtocolDiagSnapshot)consumeDiagSnapshot;

@end

NS_ASSUME_NONNULL_END
