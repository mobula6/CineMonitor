//
//  CMRightControlRail.h
//  CineMonitor
//
//  Continuous optical zoom with live readout, AF/MF and focus wheel.

#import <UIKit/UIKit.h>
#import "../Protocol/CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

@class CMRightControlRail;

@protocol CMRightControlRailDelegate <NSObject>
- (void)rightControlRailDidTriggerRecord:(CMRightControlRail *)rail;
- (void)rightControlRailDidBeginZoomInteraction:(CMRightControlRail *)rail;
- (void)rightControlRail:(CMRightControlRail *)rail didUpdateTargetGlobalZoom:(float)globalZoom;
- (void)rightControlRail:(CMRightControlRail *)rail didEndZoomInteractionWithFinalZoom:(float)globalZoom;
- (void)rightControlRail:(CMRightControlRail *)rail didChangeFocusNormalized:(float)focusValue final:(BOOL)isFinal;
- (void)rightControlRail:(CMRightControlRail *)rail didToggleAutoFocus:(BOOL)autoFocus;
- (void)rightControlRailDidTapCleanFeed:(CMRightControlRail *)rail;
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
/// P1-13: when YES, syncWithCameraState skips zoom readback (I4 sets while zoom target is authoritative).
@property (nonatomic, assign) BOOL suppressZoomReadback;

/// Sync front/rear state, dynamic optical stops, real min/max zoom bounds, and focus from CMCameraState.
- (void)syncWithCameraState:(CMCameraState *)state;

/// Update local zoom readout immediately when top zoom ruler is being dragged.
- (void)mirrorLiveZoomFromPeer:(float)zoomFactor;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
