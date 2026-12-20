//
//  CMRecordProtectionView.m
//  CineMonitor
//

#import "CMRecordProtectionView.h"
#import "CMTheme.h"
#import <QuartzCore/QuartzCore.h>
#import <math.h>

static NSString * const kCMRecordHoldAnimationKey = @"cm.record.protection.hold";
static NSString * const kCMRecordReboundAnimationKey = @"cm.record.protection.rebound";
static NSString * const kCMRecordStrokeAnimationKey = @"cm.record.protection.stroke";
static NSString * const kCMRecordCancelAnimationKey = @"cm.record.protection.cancel";
static NSString * const kCMRecordRingFadeAnimationKey = @"cm.record.protection.ringFade";

typedef NS_ENUM(NSInteger, CMRecordProtectionState) {
    CMRecordProtectionStateIdle = 0,
    CMRecordProtectionStateHolding,
    CMRecordProtectionStateCompleted
};

@interface CMRecordProtectionView ()
@property (nonatomic, strong) CAShapeLayer *trackLayer;
@property (nonatomic, strong) CAShapeLayer *progressLayer;
@property (nonatomic, assign) CMRecordProtectionState protectionState;
@end

@implementation CMRecordProtectionView

@synthesize eligible = _eligible;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.userInteractionEnabled = NO;
    self.backgroundColor = [UIColor clearColor];
    self.opaque = NO;
    self.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
    _holdDuration = 0.35;
    _protectionState = CMRecordProtectionStateIdle;

    _trackLayer = [CAShapeLayer layer];
    _trackLayer.fillColor = [UIColor clearColor].CGColor;
    _trackLayer.strokeColor = [[UIColor whiteColor] colorWithAlphaComponent:0.26].CGColor;
    _trackLayer.lineCap = kCALineCapRound;
    _trackLayer.opacity = 0.0f;
    [self.layer addSublayer:_trackLayer];

    _progressLayer = [CAShapeLayer layer];
    _progressLayer.fillColor = [UIColor clearColor].CGColor;
    _progressLayer.strokeColor = [UIColor whiteColor].CGColor;
    _progressLayer.lineCap = kCALineCapRound;
    _progressLayer.strokeEnd = 0.0;
    _progressLayer.opacity = 0.0f;
    [self.layer addSublayer:_progressLayer];
    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGRect bounds = self.bounds;
    CGFloat side = MIN(bounds.size.width, bounds.size.height);
    if (side <= 4.0f) return;

    CGFloat inset = MAX(5.0f, side * 0.085f);
    CGFloat radius = side * 0.5f - inset;
    if (radius <= 1.0f) return;
    UIBezierPath *path = [UIBezierPath bezierPathWithArcCenter:CGPointMake(CGRectGetMidX(bounds),
                                                                          CGRectGetMidY(bounds))
                                                        radius:radius
                                                    startAngle:-M_PI_2
                                                      endAngle:M_PI * 1.5f
                                                     clockwise:YES];
    CGFloat lineWidth = MAX(3.0f, MIN(4.2f, side * 0.06f));
    _trackLayer.frame = bounds;
    _trackLayer.path = path.CGPath;
    _trackLayer.lineWidth = lineWidth;
    _progressLayer.frame = bounds;
    _progressLayer.path = path.CGPath;
    _progressLayer.lineWidth = lineWidth;
}

- (void)setEligible:(BOOL)eligible {
    if (_eligible == eligible) return;
    _eligible = eligible;
    if (eligible) return;
    if (_protectionState == CMRecordProtectionStateHolding) {
        [self cancelProtection];
    } else if (_protectionState == CMRecordProtectionStateCompleted) {
        _protectionState = CMRecordProtectionStateIdle;
        [self fadeRingOutWithDuration:0.12];
    }
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    if (self.window == nil) [self resetProtection];
}

- (void)setHidden:(BOOL)hidden {
    [super setHidden:hidden];
    if (hidden) [self resetProtection];
}

- (CGFloat)presentedStrokeEnd {
    CAShapeLayer *presentation = (CAShapeLayer *)_progressLayer.presentationLayer;
    return presentation ? (CGFloat)presentation.strokeEnd : (CGFloat)_progressLayer.strokeEnd;
}

- (CGFloat)presentedCoreScale {
    UIView *core = self.coreView;
    if (!core) return 1.0f;
    CALayer *presentation = core.layer.presentationLayer;
    CATransform3D transform = presentation ? presentation.transform : core.layer.transform;
    CGFloat scale = sqrt(transform.m11 * transform.m11 + transform.m12 * transform.m12);
    return (isfinite(scale) && scale > 0.01f) ? scale : 1.0f;
}

- (void)removeCoreAnimations {
    UIView *core = self.coreView;
    if (!core) return;
    [core.layer removeAnimationForKey:kCMRecordHoldAnimationKey];
    [core.layer removeAnimationForKey:kCMRecordReboundAnimationKey];
    [core.layer removeAnimationForKey:kCMRecordCancelAnimationKey];
}

- (void)beginProtection {
    if (!_eligible || _holdDuration <= 0.0) return;

    [self removeCoreAnimations];
    [_progressLayer removeAnimationForKey:kCMRecordStrokeAnimationKey];
    [_progressLayer removeAnimationForKey:kCMRecordCancelAnimationKey];
    [_progressLayer removeAnimationForKey:kCMRecordRingFadeAnimationKey];
    [_trackLayer removeAnimationForKey:kCMRecordRingFadeAnimationKey];

    _protectionState = CMRecordProtectionStateHolding;
    _progressLayer.opacity = 1.0f;
    _trackLayer.opacity = 1.0f;
    _progressLayer.strokeEnd = 1.0;

    CABasicAnimation *stroke = [CABasicAnimation animationWithKeyPath:@"strokeEnd"];
    stroke.fromValue = @(0.0);
    stroke.toValue = @(1.0);
    stroke.duration = _holdDuration;
    stroke.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionLinear];
    stroke.removedOnCompletion = YES;
    [_progressLayer addAnimation:stroke forKey:kCMRecordStrokeAnimationKey];

    if (!UIAccessibilityIsReduceMotionEnabled()) {
        UIView *core = self.coreView;
        if (core) {
            CABasicAnimation *contract = [CABasicAnimation animationWithKeyPath:@"transform.scale"];
            contract.fromValue = @([self presentedCoreScale]);
            contract.toValue = @(0.74);
            contract.duration = _holdDuration;
            contract.timingFunction = [CAMediaTimingFunction functionWithControlPoints:0.22f :0.8f :0.2f :1.0f];
            contract.fillMode = kCAFillModeForwards;
            contract.removedOnCompletion = NO;
            [core.layer addAnimation:contract forKey:kCMRecordHoldAnimationKey];
        }
    }
}

- (void)completeProtection {
    if (_protectionState != CMRecordProtectionStateHolding) return;
    _protectionState = CMRecordProtectionStateCompleted;

    [_progressLayer removeAnimationForKey:kCMRecordStrokeAnimationKey];
    _progressLayer.strokeEnd = 1.0;
    _progressLayer.opacity = 1.0f;
    _trackLayer.opacity = 1.0f;

    UIView *core = self.coreView;
    if (core) {
        [core.layer removeAnimationForKey:kCMRecordHoldAnimationKey];
        [core.layer removeAnimationForKey:kCMRecordReboundAnimationKey];
        if (!UIAccessibilityIsReduceMotionEnabled()) {
            CAKeyframeAnimation *rebound = [CAKeyframeAnimation animationWithKeyPath:@"transform.scale"];
            rebound.values = @[@(0.74), @(1.12), @(1.0)];
            rebound.keyTimes = @[@(0.0), @(0.42), @(1.0)];
            rebound.timingFunctions = @[
                [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut],
                [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut]
            ];
            rebound.duration = 0.21;
            rebound.removedOnCompletion = YES;
            [core.layer addAnimation:rebound forKey:kCMRecordReboundAnimationKey];
        }
    }
}

- (void)fadeRingOutWithDuration:(NSTimeInterval)duration {
    [_progressLayer removeAnimationForKey:kCMRecordRingFadeAnimationKey];
    [_trackLayer removeAnimationForKey:kCMRecordRingFadeAnimationKey];
    CGFloat progressOpacity = _progressLayer.opacity;
    CGFloat trackOpacity = _trackLayer.opacity;
    _progressLayer.opacity = 0.0f;
    _trackLayer.opacity = 0.0f;

    CABasicAnimation *progressFade = [CABasicAnimation animationWithKeyPath:@"opacity"];
    progressFade.fromValue = @(progressOpacity);
    progressFade.toValue = @(0.0);
    progressFade.duration = duration;
    progressFade.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
    [_progressLayer addAnimation:progressFade forKey:kCMRecordRingFadeAnimationKey];

    CABasicAnimation *trackFade = [CABasicAnimation animationWithKeyPath:@"opacity"];
    trackFade.fromValue = @(trackOpacity);
    trackFade.toValue = @(0.0);
    trackFade.duration = duration;
    trackFade.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
    [_trackLayer addAnimation:trackFade forKey:kCMRecordRingFadeAnimationKey];
}

- (void)cancelProtection {
    if (_protectionState == CMRecordProtectionStateIdle) return;
    if (_protectionState == CMRecordProtectionStateCompleted) {
        _protectionState = CMRecordProtectionStateIdle;
        [self fadeRingOutWithDuration:0.13];
        return;
    }

    _protectionState = CMRecordProtectionStateIdle;
    CGFloat currentStroke = [self presentedStrokeEnd];
    [_progressLayer removeAnimationForKey:kCMRecordStrokeAnimationKey];
    _progressLayer.strokeEnd = 0.0;
    CABasicAnimation *resetStroke = [CABasicAnimation animationWithKeyPath:@"strokeEnd"];
    resetStroke.fromValue = @(currentStroke);
    resetStroke.toValue = @(0.0);
    resetStroke.duration = 0.12;
    resetStroke.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
    [_progressLayer addAnimation:resetStroke forKey:kCMRecordCancelAnimationKey];
    [self fadeRingOutWithDuration:0.12];

    UIView *core = self.coreView;
    if (core) {
        CGFloat currentScale = [self presentedCoreScale];
        [core.layer removeAnimationForKey:kCMRecordHoldAnimationKey];
        if (!UIAccessibilityIsReduceMotionEnabled() && fabs(currentScale - 1.0f) > 0.005f) {
            CABasicAnimation *restore = [CABasicAnimation animationWithKeyPath:@"transform.scale"];
            restore.fromValue = @(currentScale);
            restore.toValue = @(1.0);
            restore.duration = 0.12;
            restore.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseOut];
            [core.layer addAnimation:restore forKey:kCMRecordCancelAnimationKey];
        }
    }
}

- (void)resetProtection {
    _protectionState = CMRecordProtectionStateIdle;
    [_progressLayer removeAllAnimations];
    [_trackLayer removeAllAnimations];
    _progressLayer.strokeEnd = 0.0;
    _progressLayer.opacity = 0.0f;
    _trackLayer.opacity = 0.0f;
    UIView *core = self.coreView;
    if (core) {
        [core.layer removeAnimationForKey:kCMRecordHoldAnimationKey];
        [core.layer removeAnimationForKey:kCMRecordReboundAnimationKey];
        [core.layer removeAnimationForKey:kCMRecordCancelAnimationKey];
    }
}

@end
