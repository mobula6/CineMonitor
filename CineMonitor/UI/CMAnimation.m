//
//  CMAnimation.m
//  CineMonitor
//

#import "CMAnimation.h"
#import <objc/runtime.h>
#import <math.h>

static char kCMPressFeedbackTargetKey;

static CGFloat CMPresentationScaleOfView(UIView *view) {
    CALayer *layer = view.layer;
    CALayer *presentation = layer.presentationLayer;
    if (presentation) {
        CATransform3D t = presentation.transform;
        CGFloat sx = sqrt(t.m11 * t.m11 + t.m12 * t.m12);
        CGFloat sy = sqrt(t.m21 * t.m21 + t.m22 * t.m22);
        CGFloat s = (sx + sy) * 0.5;
        if (isfinite(s) && s > 0.01) return s;
    }
    CATransform3D model = layer.transform;
    CGFloat msx = sqrt(model.m11 * model.m11 + model.m12 * model.m12);
    CGFloat msy = sqrt(model.m21 * model.m21 + model.m22 * model.m22);
    CGFloat ms = (msx + msy) * 0.5;
    if (isfinite(ms) && ms > 0.01) return ms;
    return 1.0;
}

static CGFloat CMPresentationAlphaOfView(UIView *view) {
    CALayer *presentation = view.layer.presentationLayer;
    if (presentation) return (CGFloat)presentation.opacity;
    return view.alpha;
}

static void CMRemovePressLayerAnimations(UIView *view) {
    [view.layer removeAnimationForKey:@"cm.feed.release"];
    [view.layer removeAnimationForKey:@"cm.feed.alpha"];
}

void CMAnimatePressFeedback(UIView *view, BOOL pressed) {
    if (!view) return;
    if (pressed) {
        CMRemovePressLayerAnimations(view);
        [UIView animateWithDuration:kCMFeedPressInSec
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                         animations:^{
                             view.transform = UIAccessibilityIsReduceMotionEnabled() ? CGAffineTransformIdentity : CGAffineTransformMakeScale(kCMFeedPressScale, kCMFeedPressScale);
                             view.alpha = kCMFeedPressAlpha;
                         }
                         completion:nil];
        return;
    }

    CGFloat fromScale = CMPresentationScaleOfView(view);
    CGFloat fromAlpha = CMPresentationAlphaOfView(view);
    CMRemovePressLayerAnimations(view);

    // Snap the model back to rest; the layer keyframe supplies the visible overshoot.
    view.transform = CGAffineTransformIdentity;
    view.alpha = 1.0;
    if (UIAccessibilityIsReduceMotionEnabled()) return;
    if (fromScale > 0.999 && fromAlpha > 0.999) fromScale = 0.979;

    CALayer *layer = view.layer;
    CAKeyframeAnimation *scaleAnim = [CAKeyframeAnimation animationWithKeyPath:@"transform.scale"];
    scaleAnim.values = @[@(fromScale), @(kCMFeedReleaseOvershootScale), @(1.0)];
    scaleAnim.keyTimes = @[@(0.0), @(0.55), @(1.0)];
    scaleAnim.timingFunctions = @[
        [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut],
        [CAMediaTimingFunction functionWithControlPoints:0.2f :0.8f :0.2f :1.0f]
    ];
    scaleAnim.duration = kCMFeedPressOutSec;
    scaleAnim.removedOnCompletion = YES;
    [layer addAnimation:scaleAnim forKey:@"cm.feed.release"];

    CABasicAnimation *alphaAnim = [CABasicAnimation animationWithKeyPath:@"opacity"];
    alphaAnim.fromValue = @(fromAlpha);
    alphaAnim.toValue = @(1.0);
    alphaAnim.duration = kCMFeedPressOutSec;
    alphaAnim.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
    alphaAnim.removedOnCompletion = YES;
    [layer addAnimation:alphaAnim forKey:@"cm.feed.alpha"];
}

void CMAnimateGrabFeedback(UIView *view, BOOL grabbed) {
    if (!view) return;
    if (grabbed) {
        CMRemovePressLayerAnimations(view);
        [view.layer removeAnimationForKey:@"cm.grab.release"];
        [UIView animateWithDuration:kCMFeedPressInSec
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                         animations:^{
                             view.transform = CGAffineTransformMakeScale(kCMFeedGrabScale, kCMFeedGrabScale);
                         }
                         completion:nil];
        return;
    }
    CGFloat fromScale = CMPresentationScaleOfView(view);
    [view.layer removeAnimationForKey:@"cm.grab.release"];
    view.transform = CGAffineTransformIdentity;
    if (fabs(fromScale - 1.0) < 0.001) return;
    CABasicAnimation *anim = [CABasicAnimation animationWithKeyPath:@"transform.scale"];
    anim.fromValue = @(fromScale);
    anim.toValue = @(1.0);
    anim.duration = kCMFeedPressOutSec;
    anim.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
    anim.removedOnCompletion = YES;
    [view.layer addAnimation:anim forKey:@"cm.grab.release"];
}

@interface CMPressFeedbackTarget : NSObject
@property (nonatomic, weak, nullable) UIView *targetView;
- (void)handleTouchDown:(id)sender;
- (void)handleTouchUp:(id)sender;
@end

@implementation CMPressFeedbackTarget

- (void)handleTouchDown:(id)sender {
    UIView *v = self.targetView;
    if (!v) return;
    if ([v isKindOfClass:[UIControl class]] && ![(UIControl *)v isEnabled]) return;
    CMAnimatePressFeedback(v, YES);
}

- (void)handleTouchUp:(id)sender {
    UIView *v = self.targetView;
    if (!v) return;
    CMAnimatePressFeedback(v, NO);
}

@end

void CMAttachPressFeedbackToControl(UIControl *control) {
    if (!control) return;
    if (objc_getAssociatedObject(control, &kCMPressFeedbackTargetKey) != nil) return;
    CMPressFeedbackTarget *target = [[CMPressFeedbackTarget alloc] init];
    target.targetView = control;
    objc_setAssociatedObject(control, &kCMPressFeedbackTargetKey, target, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    [control addTarget:target action:@selector(handleTouchDown:) forControlEvents:UIControlEventTouchDown];
    [control addTarget:target
                action:@selector(handleTouchUp:)
      forControlEvents:(UIControlEventTouchUpInside | UIControlEventTouchUpOutside | UIControlEventTouchCancel)];
}

void CMAttachPressFeedback(UIButton *button) {
    CMAttachPressFeedbackToControl(button);
}

void CMApplyOverlayEnterAnimation(UIView *view, BOOL animated) {
    if (!view) return;
    [view.layer removeAllAnimations];
    CGAffineTransform start = CGAffineTransformMakeScale(kCMOverlayInScaleFrom, kCMOverlayInScaleFrom);
    start.tx = 0.0;
    start.ty = kCMOverlayInTranslateY;
    view.transform = start;
    view.alpha = 0.0;
    if (!animated || UIAccessibilityIsReduceMotionEnabled()) {
        view.transform = CGAffineTransformIdentity;
        view.alpha = 1.0;
        return;
    }
    [UIView animateWithDuration:kCMOverlayInSec
                          delay:0.0
                        options:UIViewAnimationOptionCurveEaseOut | UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                     animations:^{
                         view.transform = CGAffineTransformIdentity;
                         view.alpha = 1.0;
                     }
                     completion:nil];
}

void CMApplyOverlayExitAnimation(UIView *view, BOOL animated, void (^completion)(void)) {
    if (!view) {
        if (completion) completion();
        return;
    }
    if (!animated || UIAccessibilityIsReduceMotionEnabled()) {
        view.alpha = 0.0;
        CGAffineTransform end = CGAffineTransformMakeScale(kCMOverlayOutScaleTo, kCMOverlayOutScaleTo);
        end.tx = 0.0;
        end.ty = kCMOverlayOutTranslateY;
        view.transform = end;
        if (completion) completion();
        return;
    }
    [UIView animateWithDuration:kCMOverlayOutSec
                          delay:0.0
                        options:UIViewAnimationOptionCurveEaseIn | UIViewAnimationOptionBeginFromCurrentState
                     animations:^{
                         CGAffineTransform end = CGAffineTransformMakeScale(kCMOverlayOutScaleTo, kCMOverlayOutScaleTo);
                         end.tx = 0.0;
                         end.ty = kCMOverlayOutTranslateY;
                         view.transform = end;
                         view.alpha = 0.0;
                     }
                     completion:^(BOOL finished) {
                         if (finished) {
                             view.transform = CGAffineTransformIdentity;
                         }
                         if (completion) completion();
                     }];
}

CAMediaTimingFunction *CMEditorTimingFunction(void) {
    static CAMediaTimingFunction *fn = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        fn = [CAMediaTimingFunction functionWithControlPoints:0.22f :0.9f :0.24f :1.0f];
    });
    return fn;
}

CAMediaTimingFunction *CMOverlayTimingFunction(void) {
    static CAMediaTimingFunction *fn = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        fn = [CAMediaTimingFunction functionWithControlPoints:0.2f :0.8f :0.2f :1.0f];
    });
    return fn;
}
