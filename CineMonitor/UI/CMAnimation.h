//
//  CMAnimation.h
//  CineMonitor
//
//  Unified motion tokens (contract §2.5) and tactile press feedback helpers
//  (contract P1-8) for iOS 10+ (UIView / CoreAnimation only).
//

#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>

NS_ASSUME_NONNULL_BEGIN

// MARK: - Motion tokens (§2.5)

// Press feedback
static const NSTimeInterval kCMFeedPressInSec = 0.070;
static const NSTimeInterval kCMFeedPressOutSec = 0.180;
static const CGFloat kCMFeedPressScale = 0.955;
static const CGFloat kCMFeedPressAlpha = 0.88;
static const CGFloat kCMFeedReleaseOvershootScale = 1.018;
static const CGFloat kCMFeedGrabScale = 0.97;

// Overlay enter / exit
static const NSTimeInterval kCMOverlayInSec = 0.220;
static const NSTimeInterval kCMOverlayOutSec = 0.160;
static const CGFloat kCMOverlayInScaleFrom = 0.97;
static const CGFloat kCMOverlayOutScaleTo = 0.98;
static const CGFloat kCMOverlayInTranslateY = 8.0;
static const CGFloat kCMOverlayOutTranslateY = 4.0;

// Parameter editor open / close timeline
static const NSTimeInterval kCMEditorOpenSec = 0.240;
static const NSTimeInterval kCMEditorCloseSec = 0.180;
static const NSTimeInterval kCMEditorOthersCompressSec = 0.160;
static const NSTimeInterval kCMEditorTimecodeHideSec = 0.140;
static const NSTimeInterval kCMEditorControlsInSec = 0.155;

// Clean feed
static const NSTimeInterval kCMCleanViewportSec = 0.240;
static const NSTimeInterval kCMCleanFadeSec = 0.200;

// WB sweep
static const NSTimeInterval kCMWBSweepSec = 0.220;

// Shader effect fades
static const NSTimeInterval kCMPeakMixInSec = 0.180;
static const NSTimeInterval kCMPeakMixOutSec = 0.120;
static const NSTimeInterval kCMRevealInSec = 0.220;
static const NSTimeInterval kCMRevealOutSec = 0.120;
static const NSTimeInterval kCMFXFadeInSec = 0.160;
static const NSTimeInterval kCMFXFadeOutSec = 0.120;

// Connection phase timing
static const NSTimeInterval kCMConnectSlowHintSec = 5.0;
static const NSTimeInterval kCMConnectTimeoutSec = 20.0;

// MARK: - Press feedback helpers (P1-8)

/// 90ms ease-out to scale 0.94 / alpha 0.88 while pressed; 180ms keyframe
/// overshoot release (0.94 -> 1.055 -> 1.0, alpha -> 1.0) when released.
void CMAnimatePressFeedback(UIView * _Nullable view, BOOL pressed);

/// Drag-surface grab feedback: 90ms scale 0.97 in, 180ms ease-out back to 1.0.
void CMAnimateGrabFeedback(UIView * _Nullable view, BOOL grabbed);

/// Attach unified TouchDown / TouchUpInside / TouchUpOutside / TouchCancel press
/// feedback to a UIButton without replacing its existing targets or touch handling.
/// Idempotent; the helper target is retained via an associated object.
void CMAttachPressFeedback(UIButton * _Nullable button);

/// Same as CMAttachPressFeedback for arbitrary UIControls (segmented controls etc.).
void CMAttachPressFeedbackToControl(UIControl * _Nullable control);

// MARK: - Overlay enter / exit animation helpers

/// Sets the initial state (scale 0.97, translateY +8pt, alpha 0) then animates
/// to identity over kCMOverlayInSec (or snaps when animated == NO).
void CMApplyOverlayEnterAnimation(UIView * _Nullable view, BOOL animated);

/// Animates to scale 0.98, translateY +4pt, alpha 0 over kCMOverlayOutSec and
/// invokes completion on the main thread (immediately when animated == NO).
void CMApplyOverlayExitAnimation(UIView * _Nullable view, BOOL animated, void (^ _Nullable completion)(void));

// MARK: - Timing curves

/// cubic-bezier(0.22, 0.9, 0.24, 1.0) used by the parameter editor transform.
CAMediaTimingFunction *CMEditorTimingFunction(void);
/// cubic-bezier(0.2, 0.8, 0.2, 1.0) used by overlay / clean-feed transitions.
CAMediaTimingFunction *CMOverlayTimingFunction(void);

NS_ASSUME_NONNULL_END
