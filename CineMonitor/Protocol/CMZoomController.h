//
//  CMZoomController.h
//  CineMonitor - Protocol Layer
//
//  Unified bidirectional cross-lens & stepless zoom state machine.
//  Shared by top-bar lens picker, right-rail vertical zoom ruler, and quick stops.
//  Prevents out-of-range zoom writes during lens switching and guarantees
//  latest-target-wins coalescing with zero drag interference.
//

#import <Foundation/Foundation.h>
#import "CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMZoomMachineState) {
    CMZoomMachineStateIdle = 0,
    CMZoomMachineStateSwitchingLens = 1,
    CMZoomMachineStateSendingZoom = 2
};

@class CMZoomController;

/// Low-level transport hooks implemented by CMRemoteController.
@protocol CMZoomControllerTransport <NSObject>
- (BOOL)zoomControllerIsConnected:(CMZoomController *)controller;
- (void)zoomController:(CMZoomController *)controller sendSelectCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto;
- (void)zoomController:(CMZoomController *)controller sendZoomFactor:(float)globalZoom;
- (void)zoomController:(CMZoomController *)controller readLightweightZoomState:(BOOL)includeFullCapabilities;
@end

/// Observable state notifications for UI (always delivered on main queue).
@protocol CMZoomControllerDelegate <NSObject>
@optional
- (void)zoomControllerDidUpdateState:(CMZoomController *)controller;
@end

@interface CMZoomController : NSObject

@property (nonatomic, weak, nullable) id<CMZoomControllerTransport> transport;
@property (nonatomic, weak, nullable) id<CMZoomControllerDelegate> delegate;

@property (nonatomic, assign, readonly) CMZoomMachineState machineState;
@property (nonatomic, assign, readonly) BOOL isInteracting;
@property (nonatomic, assign, readonly) BOOL isLensLocked;

@property (nonatomic, copy, readonly, nullable) NSString *activeCameraId;
@property (nonatomic, assign, readonly) BOOL isFrontCamera;
@property (nonatomic, assign, readonly) float userTargetGlobalZoom;
@property (nonatomic, assign, readonly) float cameraActualGlobalZoom;
@property (nonatomic, assign, readonly) float effectiveMinGlobalZoom;
@property (nonatomic, assign, readonly) float effectiveMaxGlobalZoom;
/// Zoom factor relative to the active physical lens's optical base (e.g. 1.0x at 0.5x on UltraWide).
@property (nonatomic, assign, readonly) float lensLocalZoomFactor;
/// Effective equivalent focal length in mm (base focal length * lensLocalZoomFactor).
@property (nonatomic, assign, readonly) uint32_t equivalentFocalLengthMm;

- (instancetype)initWithCameraState:(CMCameraState *)cameraState
                         stateQueue:(dispatch_queue_t)stateQueue NS_DESIGNATED_INITIALIZER;
- (instancetype)init NS_UNAVAILABLE;

#pragma mark - Unified Control Actions (Called from UI / RemoteController)

/// Call when user touches down on any zoom ruler (suppresses full readbacks during drag).
- (void)beginZoomInteraction;

/// Call continuously during drag (120Hz safe; latest-target-wins, 0 queuing).
- (void)updateTargetGlobalZoom:(float)globalZoom;

/// Call on finger lift; guarantees final target is committed and calibrates 250ms later.
- (void)endZoomInteractionWithFinalGlobalZoom:(float)globalZoom;

/// Quick jump (e.g. 0.5x / 1x button): runs through exact bidirectional cross-lens state machine.
- (void)jumpToGlobalZoom:(float)globalZoom;

/// Explicitly select a physical lens. If lockLens == YES, continuous zoom stays clamped to that lens.
- (void)selectPhysicalLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens;

/// Return to default bidirectional automatic cross-lens switching on rear cameras.
- (void)enableAutoLensSwitching;

/// Independent front/rear camera switching (remembers last rear cameraId).
- (void)switchToFrontCamera:(BOOL)front;
- (void)toggleFrontRearCamera;

#pragma mark - Camera Feedback Hooks (Called on stateQueue by CMRemoteController)

- (void)handleCameraPropertyUpdated:(cm_pb_property_id_t)propId;
- (void)handleActiveCamWriteCompletedSuccess:(BOOL)success;
/// Returns YES if a transient post-switch zoom error was silently retried (caller should suppress error toast).
- (BOOL)handleZoomWriteCompletedSuccess:(BOOL)success;
- (void)resetForDisconnect;

@end

NS_ASSUME_NONNULL_END
