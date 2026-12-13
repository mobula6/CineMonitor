//
//  CMRightControlRail.h
//  CineMonitor
//
//  88pt Collapsible Right High-Frequency Control Rail (v0.4.1):
//  Clean Feed, Tactile REC button, Dedicated Front/Rear Camera toggle,
//  Native 120Hz Vertical CMZoomRulerView + Live Readout + Lens Badge +
//  Dynamic Physical Optical Stops wired to unified CMZoomController,
//  and Physical Manual Focus Wheel.
//

#import <UIKit/UIKit.h>
#import "../Protocol/CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

@class CMRightControlRail;

@protocol CMRightControlRailDelegate <NSObject>
- (void)rightControlRailDidTriggerRecord:(CMRightControlRail *)rail;
- (void)rightControlRailDidToggleFrontRearCamera:(CMRightControlRail *)rail;
- (void)rightControlRailDidBeginZoomInteraction:(CMRightControlRail *)rail;
- (void)rightControlRail:(CMRightControlRail *)rail didUpdateTargetGlobalZoom:(float)globalZoom;
- (void)rightControlRail:(CMRightControlRail *)rail didEndZoomInteractionWithFinalZoom:(float)globalZoom;
- (void)rightControlRail:(CMRightControlRail *)rail didJumpToGlobalZoom:(float)globalZoom;
- (void)rightControlRail:(CMRightControlRail *)rail didChangeFocusNormalized:(float)focusValue;
- (void)rightControlRail:(CMRightControlRail *)rail didToggleAutoFocus:(BOOL)autoFocus;
- (void)rightControlRailDidTapCleanFeed:(CMRightControlRail *)rail;
- (void)rightControlRail:(CMRightControlRail *)rail didChangeInteractiveGestureActive:(BOOL)active;
@optional
- (void)rightControlRailDidRequireHoldToStopHint:(CMRightControlRail *)rail;
@end

@interface CMRightControlRail : UIView

@property (nonatomic, weak, nullable) id<CMRightControlRailDelegate> delegate;
@property (nonatomic, assign) BOOL isRecording;
@property (nonatomic, assign) BOOL recordSafetyLockEnabled;
@property (nonatomic, assign) BOOL autoFocusEnabled;
@property (nonatomic, assign) float currentZoomFactor;
@property (nonatomic, assign) float currentFocusNormalized;
@property (nonatomic, assign, readonly) BOOL isZoomInteracting;

/// Sync front/rear state, dynamic optical stops, real min/max zoom bounds, and focus from CMCameraState.
- (void)syncWithCameraState:(CMCameraState *)state;

/// Update local zoom readout immediately when top zoom ruler is being dragged.
- (void)mirrorLiveZoomFromPeer:(float)zoomFactor;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
