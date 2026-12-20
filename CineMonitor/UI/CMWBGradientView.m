//
//  CMWBGradientView.m
//  CineMonitor
//

#import "CMWBGradientView.h"
#import "CMTheme.h"
#import "CMAnimation.h"
#import <QuartzCore/QuartzCore.h>
#import <math.h>

static const CGFloat kCMWBBarY = 20.0;
static const CGFloat kCMWBBarH = 10.0;

static UIColor *CMWBHex(uint32_t hex) {
    return [UIColor colorWithRed:((hex >> 16) & 0xFF) / 255.0
                           green:((hex >> 8) & 0xFF) / 255.0
                            blue:(hex & 0xFF) / 255.0
                           alpha:1.0];
}

static void CMLerpColor(const CGFloat *c0, const CGFloat *c1, CGFloat f, CGFloat out[3]) {
    for (int i = 0; i < 3; i++) out[i] = c0[i] + (c1[i] - c0[i]) * f;
}

static void CMRGBFromHex(uint32_t hex, CGFloat out[3]) {
    out[0] = ((hex >> 16) & 0xFF) / 255.0;
    out[1] = ((hex >> 8) & 0xFF) / 255.0;
    out[2] = (hex & 0xFF) / 255.0;
}

static UIColor *CMWBColorForKelvin(double kelvin) {
    static const double stopsK[5] = {2500.0, 4000.0, 5500.0, 6500.0, 10000.0};
    static const uint32_t stopsHex[5] = {0xFF9D4D, 0xFFD1A3, 0xFFF6E8, 0xEAF2FF, 0x9EC5FF};
    if (kelvin <= stopsK[0]) {
        CGFloat c[3]; CMRGBFromHex(stopsHex[0], c);
        return [UIColor colorWithRed:c[0] green:c[1] blue:c[2] alpha:1.0];
    }
    if (kelvin >= stopsK[4]) {
        CGFloat c[3]; CMRGBFromHex(stopsHex[4], c);
        return [UIColor colorWithRed:c[0] green:c[1] blue:c[2] alpha:1.0];
    }
    for (int i = 0; i < 4; i++) {
        if (kelvin >= stopsK[i] && kelvin <= stopsK[i + 1]) {
            CGFloat f = (CGFloat)((kelvin - stopsK[i]) / (stopsK[i + 1] - stopsK[i]));
            CGFloat c0[3], c1[3], out[3];
            CMRGBFromHex(stopsHex[i], c0);
            CMRGBFromHex(stopsHex[i + 1], c1);
            CMLerpColor(c0, c1, f, out);
            return [UIColor colorWithRed:out[0] green:out[1] blue:out[2] alpha:1.0];
        }
    }
    CGFloat c[3]; CMRGBFromHex(stopsHex[2], c);
    return [UIColor colorWithRed:c[0] green:c[1] blue:c[2] alpha:1.0];
}

static UIColor *CMWBColorForTint(double tint) {
    static const double stopsT[3] = {-50.0, 0.0, 50.0};
    static const uint32_t stopsHex[3] = {0x7BE38A, 0xE8EBF0, 0xE97BD8};
    if (tint <= stopsT[0]) {
        CGFloat c[3]; CMRGBFromHex(stopsHex[0], c);
        return [UIColor colorWithRed:c[0] green:c[1] blue:c[2] alpha:1.0];
    }
    if (tint >= stopsT[2]) {
        CGFloat c[3]; CMRGBFromHex(stopsHex[2], c);
        return [UIColor colorWithRed:c[0] green:c[1] blue:c[2] alpha:1.0];
    }
    if (tint <= 0.0) {
        CGFloat f = (CGFloat)((tint - stopsT[0]) / (stopsT[1] - stopsT[0]));
        CGFloat c0[3], c1[3], out[3];
        CMRGBFromHex(stopsHex[0], c0); CMRGBFromHex(stopsHex[1], c1);
        CMLerpColor(c0, c1, f, out);
        return [UIColor colorWithRed:out[0] green:out[1] blue:out[2] alpha:1.0];
    }
    CGFloat f = (CGFloat)((tint - stopsT[1]) / (stopsT[2] - stopsT[1]));
    CGFloat c0[3], c1[3], out[3];
    CMRGBFromHex(stopsHex[1], c0); CMRGBFromHex(stopsHex[2], c1);
    CMLerpColor(c0, c1, f, out);
    return [UIColor colorWithRed:out[0] green:out[1] blue:out[2] alpha:1.0];
}

@interface CMWBGradientView () <CAAnimationDelegate>
@property (nonatomic, strong) CAGradientLayer *sweepLayer;
@property (nonatomic, assign) BOOL dragging;
@property (nonatomic, assign) BOOL lastFinalEmitted;
@end

@implementation CMWBGradientView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    self.opaque = NO;
    self.contentMode = UIViewContentModeRedraw;
    _mode = CMWBGradientModeTemperature;
    _minValue = 2500.0;
    _maxValue = 10000.0;
    _stepValue = 25.0;
    _value = 5600.0;

    _sweepLayer = [CAGradientLayer layer];
    _sweepLayer.startPoint = CGPointMake(0.0, 0.5);
    _sweepLayer.endPoint = CGPointMake(1.0, 0.5);
    _sweepLayer.colors = @[
        (__bridge id)[[UIColor colorWithWhite:1.0 alpha:0.0] CGColor],
        (__bridge id)[[UIColor colorWithWhite:1.0 alpha:1.0] CGColor],
        (__bridge id)[[UIColor colorWithWhite:1.0 alpha:0.0] CGColor]
    ];
    _sweepLayer.locations = @[@0.0, @0.5, @1.0];
    _sweepLayer.cornerRadius = 3.0;
    _sweepLayer.masksToBounds = YES;
    _sweepLayer.opacity = 0.0;
    _sweepLayer.hidden = YES;
    [self.layer addSublayer:_sweepLayer];

    return self;
}

- (void)setMode:(CMWBGradientMode)mode {
    if (_mode == mode) return;
    _mode = mode;
    [self setNeedsDisplay];
}

- (void)setMinValue:(double)minValue {
    _minValue = minValue;
    [self setNeedsDisplay];
}

- (void)setMaxValue:(double)maxValue {
    _maxValue = maxValue;
    [self setNeedsDisplay];
}

- (void)setValue:(double)value {
    [self setValue:value animated:NO];
}

- (double)clampValue:(double)v {
    double lo = MIN(_minValue, _maxValue);
    double hi = MAX(_minValue, _maxValue);
    if (!(v == v)) v = lo;
    if (v < lo) v = lo;
    if (v > hi) v = hi;
    if (_stepValue > 0.0) {
        double snapped = lo + round((v - lo) / _stepValue) * _stepValue;
        if (snapped < lo) snapped = lo;
        if (snapped > hi) snapped = hi;
        v = snapped;
    }
    return v;
}

- (double)normalizedForValue:(double)value {
    double lo = MIN(_minValue, _maxValue);
    double hi = MAX(_minValue, _maxValue);
    if (hi - lo < 1e-9) return 0.0;
    double t = (value - lo) / (hi - lo);
    if (!(t == t)) t = 0.0;
    return MAX(0.0, MIN(1.0, t));
}

- (double)valueForNormalized:(double)t {
    double lo = MIN(_minValue, _maxValue);
    double hi = MAX(_minValue, _maxValue);
    t = MAX(0.0, MIN(1.0, t));
    return [self clampValue:lo + (hi - lo) * t];
}

- (void)setValue:(double)value animated:(BOOL)animated {
    double clamped = [self clampValue:value];
    _value = clamped;
    (void)animated;
    [self setNeedsDisplay];
}

- (void)setEnabled:(BOOL)enabled {
    [super setEnabled:enabled];
    if (!enabled && _dragging) {
        _dragging = NO;
        CMAnimateGrabFeedback(self, NO);
    }
    [self setNeedsDisplay];
}

- (CGRect)barRect {
    CGFloat w = self.bounds.size.width;
    return CGRectMake(0.0, kCMWBBarY, w, kCMWBBarH);
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGRect bar = [self barRect];
    if (!_dragging && _sweepLayer.hidden) {
        _sweepLayer.frame = bar;
    }
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;

    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    if (w < 10.0) return;

    CGRect bar = [self barRect];
    if (bar.size.height > 0.5) {
        // Rounded gradient bar drawn with CoreGraphics so the pointer stays above it.
        CGContextSaveGState(ctx);
        UIBezierPath *barPath = [UIBezierPath bezierPathWithRoundedRect:bar cornerRadius:3.0];
        [barPath addClip];
        double loG = MIN(_minValue, _maxValue);
        double hiG = MAX(_minValue, _maxValue);
        const int kStops = 10;
        NSMutableArray *cgColors = [NSMutableArray arrayWithCapacity:kStops + 1];
        CGFloat locs[11];
        for (int i = 0; i <= kStops; i++) {
            double t = (double)i / (double)kStops;
            double v = loG + (hiG - loG) * t;
            UIColor *c = (_mode == CMWBGradientModeTint) ? CMWBColorForTint(v) : CMWBColorForKelvin(v);
            [cgColors addObject:(__bridge id)c.CGColor];
            locs[i] = (CGFloat)t;
        }
        CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
        CGGradientRef grad = CGGradientCreateWithColors(cs, (__bridge CFArrayRef)cgColors, locs);
        if (grad) {
            CGContextDrawLinearGradient(ctx, grad,
                                        CGPointMake(bar.origin.x, CGRectGetMidY(bar)),
                                        CGPointMake(CGRectGetMaxX(bar), CGRectGetMidY(bar)),
                                        kCGGradientDrawsBeforeStartLocation | kCGGradientDrawsAfterEndLocation);
            CGGradientRelease(grad);
        }
        CGColorSpaceRelease(cs);
        if (_dragging) {
            [[[UIColor whiteColor] colorWithAlphaComponent:0.10] setFill];
            CGContextFillRect(ctx, bar);
        }
        CGContextRestoreGState(ctx);
    }

    // Tick labels below the bar
    double lo = MIN(_minValue, _maxValue);
    double hi = MAX(_minValue, _maxValue);
    NSArray<NSNumber *> *candidates = nil;
    if (_mode == CMWBGradientModeTint) {
        candidates = @[@(-50), @(-25), @0, @25, @50];
    } else {
        candidates = @[@2500, @3000, @3500, @4000, @5000, @6000, @7000, @8000, @9000, @10000];
    }
    NSMutableArray<NSNumber *> *vals = [NSMutableArray array];
    for (NSNumber *n in candidates) {
        double v = n.doubleValue;
        if (v >= lo - 0.5 && v <= hi + 0.5) [vals addObject:n];
    }
    if (vals.count == 0) {
        [vals addObject:@(lo)];
        if (hi > lo + 1.0) [vals addObject:@(hi)];
    }

    NSDictionary *attrs = @{
        NSFontAttributeName: [UIFont monospacedDigitSystemFontOfSize:h >= 45 ? 12 : 10 weight:UIFontWeightMedium],
        NSForegroundColorAttributeName: [CMTheme textSecondaryColor]
    };
    CGFloat labelY = bar.origin.y + bar.size.height + 2.0;
    if (labelY + 11.0 > h) labelY = MAX(0.0, h - 11.0);
    CGFloat lastMaxX = -CGFLOAT_MAX;
    for (NSNumber *n in vals) {
        double v = n.doubleValue;
        CGFloat t = (CGFloat)[self normalizedForValue:v];
        CGFloat x = t * w;
        NSString *label = (_mode == CMWBGradientModeTint)
            ? ((v > 0.5) ? [NSString stringWithFormat:@"+%.0f", v] : [NSString stringWithFormat:@"%.0f", v])
            : [NSString stringWithFormat:@"%.0fK", v];
        CGSize sz = [label sizeWithAttributes:attrs];
        CGFloat drawX = x - sz.width * 0.5;
        if (drawX < 1.0) drawX = 1.0;
        if (drawX + sz.width > w - 1.0) drawX = w - 1.0 - sz.width;
        if (drawX < lastMaxX + 4.0) continue;
        [label drawAtPoint:CGPointMake(drawX, labelY) withAttributes:attrs];
        lastMaxX = drawX + sz.width;
    }

    // Pointer: 2pt vertical line + small top triangle
    CGFloat norm = (CGFloat)[self normalizedForValue:_value];
    CGFloat px = norm * w;
    px = MAX(1.0, MIN(w - 1.0, px));
    NSString *reading = !self.enabled ? @"--" : [NSString stringWithFormat:
        _mode == CMWBGradientModeTint ? (_value > 0 ? @"+%.0f" : @"%.0f") : @"%.0fK", _value];
    NSDictionary *live = @{NSFontAttributeName: [UIFont monospacedDigitSystemFontOfSize:15 weight:UIFontWeightSemibold],
                           NSForegroundColorAttributeName: [CMTheme paramAmberColor]};
    CGSize size = [reading sizeWithAttributes:live];
    [reading drawAtPoint:CGPointMake(MAX(0, MIN(w-size.width, px-size.width/2)), -1) withAttributes:live];
    CGFloat tip = bar.origin.y - 3;
    UIColor *pointerColor = [CMTheme textPrimaryColor];
    [pointerColor setFill];
    CGContextFillRect(ctx, CGRectMake(px - 1.0, tip, 2.0, bar.size.height + 5.0));

    CGContextMoveToPoint(ctx, px - 4.0, tip);
    CGContextAddLineToPoint(ctx, px + 4.0, tip);
    CGContextAddLineToPoint(ctx, px, tip+5);
    CGContextClosePath(ctx);
    CGContextFillPath(ctx);
}

#pragma mark - Sweep Animation (P2-2)

- (void)playSweepAnimation {
    [self stopSweepAnimation];
    CGRect bar = [self barRect];
    if (bar.size.width < 4.0) return;
    CGFloat bandW = MAX(60.0, bar.size.width * 0.34);
    _sweepLayer.hidden = NO;
    _sweepLayer.frame = CGRectMake(-bandW, bar.origin.y, bandW, bar.size.height);

    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    _sweepLayer.position = CGPointMake(-bandW * 0.5, bar.origin.y + bar.size.height * 0.5);
    _sweepLayer.opacity = 0.25f;
    [CATransaction commit];

    CABasicAnimation *move = [CABasicAnimation animationWithKeyPath:@"position.x"];
    move.fromValue = @(-bandW * 0.5);
    move.toValue = @(bar.size.width + bandW * 0.5);
    move.duration = kCMWBSweepSec;
    move.timingFunction = [CAMediaTimingFunction functionWithName:kCAMediaTimingFunctionEaseInEaseOut];

    CABasicAnimation *fade = [CABasicAnimation animationWithKeyPath:@"opacity"];
    fade.fromValue = @(0.25f);
    fade.toValue = @(0.0f);
    fade.duration = kCMWBSweepSec;

    CAAnimationGroup *group = [CAAnimationGroup animation];
    group.animations = @[move, fade];
    group.duration = kCMWBSweepSec;
    group.removedOnCompletion = YES;
    group.delegate = self;
    group.fillMode = kCAFillModeForwards;
    _sweepLayer.opacity = 0.0f;
    [_sweepLayer addAnimation:group forKey:@"cm.wb.sweep"];
}

- (void)stopSweepAnimation {
    [_sweepLayer removeAnimationForKey:@"cm.wb.sweep"];
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    _sweepLayer.opacity = 0.0f;
    _sweepLayer.hidden = YES;
    _sweepLayer.frame = [self barRect];
    [CATransaction commit];
}

- (void)animationDidStop:(CAAnimation *)anim finished:(BOOL)flag {
    if (_sweepLayer.hidden) return;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    _sweepLayer.opacity = 0.0f;
    _sweepLayer.hidden = YES;
    _sweepLayer.frame = [self barRect];
    [CATransaction commit];
}

#pragma mark - Touch Tracking

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!self.enabled) return NO;
    _dragging = YES;
    _lastFinalEmitted = NO;
    CMAnimateGrabFeedback(self, YES);
    if (self.onInteractionBegan) self.onInteractionBegan();
    CGPoint p = [touch locationInView:self];
    double v = [self valueForNormalized:(p.x / MAX(1.0, self.bounds.size.width))];
    _value = v;
    [self setNeedsDisplay];
    if (self.onValueChanged) self.onValueChanged(v, NO);
    return YES;
}

- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!self.enabled) return NO;
    CGPoint p = [touch locationInView:self];
    double v = [self valueForNormalized:(p.x / MAX(1.0, self.bounds.size.width))];
    if (fabs(v - _value) < 1e-9) return YES;
    _value = v;
    [self setNeedsDisplay];
    if (self.onValueChanged) self.onValueChanged(v, NO);
    return YES;
}

- (void)endTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (_dragging) {
        if (touch) {
            CGPoint p = [touch locationInView:self];
            double v = [self valueForNormalized:(p.x / MAX(1.0, self.bounds.size.width))];
            _value = v;
        }
        [self finishDragAndEmitFinal];
    }
}

- (void)cancelTrackingWithEvent:(UIEvent *)event {
    if (_dragging) {
        [self finishDragAndEmitFinal];
    }
}

- (void)finishInteractionIfNeeded {
    if (_dragging) {
        [self finishDragAndEmitFinal];
    }
}

- (void)finishDragAndEmitFinal {
    _dragging = NO;
    CMAnimateGrabFeedback(self, NO);
    [self setNeedsDisplay];
    if (!_lastFinalEmitted && self.onValueChanged) {
        _lastFinalEmitted = YES;
        self.onValueChanged(_value, YES);
    }
    if (self.onInteractionEnded) self.onInteractionEnded();
}

@end
