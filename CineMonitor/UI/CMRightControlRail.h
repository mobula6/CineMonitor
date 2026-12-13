//
//  CMRightControlRail.h
//  CineMonitor
//
//  88pt Collapsible Right High-Frequency Control Rail:
//  Tactile REC button, Zoom presets & rocker, Manual Focus wheel, Clean Feed toggle.
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

@class CMRightControlRail;

@protocol CMRightControlRailDelegate <NSObject>
- (void)rightControlRailDidTriggerRecord:(CMRightControlRail *)rail;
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
@property (nonatomic, assign) float currentZoomFactor;      // e.g. 0.5, 1.0, 2.0
@property (nonatomic, assign) float currentFocusNormalized; // 0.0 .. 1.0

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
