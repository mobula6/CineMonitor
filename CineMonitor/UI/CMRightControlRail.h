//
//  CMRightControlRail.h
//  CineMonitor
//
//  88pt Collapsible Right High-Frequency Control Rail (v0.4.0):
//  Clean Feed, Tactile REC button, Dedicated Front/Rear Camera toggle,
//  Continuous Stepless Vertical Zoom Slider + Dynamic Optical Stops,
//  and Physical Manual Focus Wheel.
//

#import <UIKit/UIKit.h>
#import "../Protocol/CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

@class CMRightControlRail;

@protocol CMRightControlRailDelegate <NSObject>
- (void)rightControlRailDidTriggerRecord:(CMRightControlRail *)rail;
- (void)rightControlRailDidToggleFrontRearCamera:(CMRightControlRail *)rail;
- (void)rightControlRail:(CMRightControlRail *)rail didSelectZoomPreset:(float)zoomFactor;
- (void)rightControlRail:(CMRightControlRail *)rail didChangeFocusNormalized:(float)focusValue; // 0.0 (near) .. 1.0 (inf)
- (void)rightControlRail:(CMRightControlRail *)rail didToggleAutoFocus:(BOOL)autoFocus;
- (void)rightControlRailDidTapCleanFeed:(CMRightControlRail *)rail;
- (void)rightControlRail:(CMRightControlRail *)rail didChangeInteractiveGestureActive:(BOOL)active;
@optional
- (void)rightControlRailDidRequireHoldToStopHint:(CMRightControlRail *)rail;
@end

@interface CMRightControlRail : UIView

@property (nonatomic, weak, nullable) id<CMRightControlRailDelegate> delegate;
@property (nonatomic, assign) BOOL isRecording;
@property (nonatomic, assign) BOOL recordSafetyLockEnabled; // Require 0.35s hold to stop when YES
@property (nonatomic, assign) BOOL autoFocusEnabled;
@property (nonatomic, assign) float currentZoomFactor;      // Real camera zoom factor
@property (nonatomic, assign) float currentFocusNormalized; // 0.0 .. 1.0

/// Sync front/rear state, dynamic optical stops, real min/max zoom bounds, and focus from CMCameraState.
- (void)syncWithCameraState:(CMCameraState *)state;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
