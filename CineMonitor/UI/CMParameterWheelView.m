//
//  CMParameterWheelView.m
//  CineMonitor
//

#import "CMParameterWheelView.h"
#import "CMZoomRulerView.h"
#import "CMWBGradientView.h"
#import "CMTheme.h"
#import "CMLocalization.h"
#import "CMAnimation.h"
#import "CMCompatibility.h"
#import <QuartzCore/QuartzCore.h>
#import <math.h>

static const NSTimeInterval kCMGenericEmitIntervalSec = 0.033;   // ~30Hz

static NSString *CMFormatAngleDegrees(double deg) {
    // Round half-up to 1 decimal (11.25 -> 11.3° matches the contract label list).
    double r = floor(deg * 10.0 + 0.5) / 10.0;
    return [NSString stringWithFormat:@"%.1f°", r];
}

#pragma mark - Linear / Angle / Log Continuous Tick Ruler

typedef NS_ENUM(NSInteger, CMRulerMapping) {
    CMRulerMappingLinear = 0,
    CMRulerMappingAngle,
    CMRulerMappingLog
};

@interface CMTickRulerControl : UIControl
@property (nonatomic, assign) CMRulerMapping mapping;
@property (nonatomic, assign) double minValue;
@property (nonatomic, assign) double maxValue;
@property (nonatomic, assign) double stepValue;
@property (nonatomic, assign) double value;
@property (nonatomic, assign, readonly) BOOL dragging;
@property (nonatomic, copy, nullable) void (^onInteractionBegan)(void);
@property (nonatomic, copy, nullable) void (^onValueChanged)(double value, BOOL isFinal);
@property (nonatomic, copy, nullable) void (^onInteractionEnded)(void);
- (void)configureWithMapping:(CMRulerMapping)mapping
                    minValue:(double)minValue
                    maxValue:(double)maxValue
                   stepValue:(double)stepValue
                       value:(double)value;
@end

@implementation CMTickRulerControl {
    CGFloat _offset;
    CGFloat _trackLength;
    CGFloat _sidePad;
    CGFloat _startX;
    CGFloat _startOffset;
    BOOL _moved;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme chromeBgColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderWidth = kCMHairlineWidth;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.clipsToBounds = YES;
    self.opaque = YES;
    _mapping = CMRulerMappingLinear;
    _minValue = 0.0;
    _maxValue = 100.0;
    _stepValue = 1.0;
    _value = 0.0;
    return self;
}

- (void)configureWithMapping:(CMRulerMapping)mapping
                    minValue:(double)minValue
                    maxValue:(double)maxValue
                   stepValue:(double)stepValue
                       value:(double)value {
    _mapping = mapping;
    _minValue = MIN(minValue, maxValue);
    _maxValue = MAX(minValue, maxValue);
    _stepValue = (stepValue > 0.0 && isfinite(stepValue)) ? stepValue : 0.0;
    _value = [self clampAndSnap:value];
    _offset = 0.0;
    [self recomputeGeometry];
    [self setNeedsDisplay];
}

- (double)clampAndSnap:(double)v {
    if (!(v == v)) v = _minValue;
    if (v < _minValue) v = _minValue;
    if (v > _maxValue) v = _maxValue;
    if (_mapping != CMRulerMappingLog && _stepValue > 0.0) {
        // Snap to the absolute step grid (so 45.0/90.0/180.0 angles are always reachable),
        // keeping the exact minimum (e.g. 11.25°) reachable near the lower edge.
        if (v <= _minValue + _stepValue * 0.25) {
            v = _minValue;
        } else {
            double snapped = round(v / _stepValue) * _stepValue;
            if (snapped < _minValue) snapped = _minValue;
            if (snapped > _maxValue) snapped = _maxValue;
            v = snapped;
        }
    }
    return v;
}

- (double)normalizedForValue:(double)v {
    if (_mapping == CMRulerMappingLog) {
        double lo = MAX(1e-6, _minValue);
        double hi = MAX(lo * 1.0001, _maxValue);
        double c = MAX(lo, MIN(hi, v));
        return log(c / lo) / log(hi / lo);
    }
    double span = _maxValue - _minValue;
    if (span < 1e-9) return 0.0;
    return MAX(0.0, MIN(1.0, (v - _minValue) / span));
}

- (double)valueForNormalized:(double)t {
    t = MAX(0.0, MIN(1.0, t));
    if (_mapping == CMRulerMappingLog) {
        double lo = MAX(1e-6, _minValue);
        double hi = MAX(lo * 1.0001, _maxValue);
        double raw = lo * pow(hi / lo, t);
        return MAX(_minValue, MIN(_maxValue, raw));
    }
    double raw = _minValue + (_maxValue - _minValue) * t;
    return [self clampAndSnap:raw];
}

- (void)recomputeGeometry {
    CGFloat w = self.bounds.size.width;
    _sidePad = w * 0.5;
    if (_mapping == CMRulerMappingLog) {
        _trackLength = MAX(w * 3.2, 900.0);
    } else {
        double steps = (_stepValue > 0.0) ? ((_maxValue - _minValue) / _stepValue) : 64.0;
        CGFloat len = (CGFloat)steps * 12.0;
        len = MAX(len, w * 2.2);
        len = MIN(len, w * 4.4);
        if (len < 60.0) len = 60.0;
        _trackLength = len;
    }
    if (!_dragging) {
        _offset = (CGFloat)[self normalizedForValue:_value] * _trackLength;
    }
}

- (void)layoutSubviews {
    [super layoutSubviews];
    [self recomputeGeometry];
    [self setNeedsDisplay];
}

- (void)setValue:(double)value {
    double v = [self clampAndSnap:value];
    _value = v;
    if (!_dragging && _trackLength > 0.0) {
        _offset = (CGFloat)[self normalizedForValue:v] * _trackLength;
    }
    [self setNeedsDisplay];
}

- (void)setEnabled:(BOOL)enabled {
    [super setEnabled:enabled];
    if (!enabled && _dragging) {
        _dragging = NO;
        self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    }
    self.userInteractionEnabled = enabled;
    [self setNeedsDisplay];
}

- (CGFloat)screenXForValue:(double)v {
    return _sidePad + (CGFloat)[self normalizedForValue:v] * _trackLength - _offset;
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    if (w < 4.0 || h < 4.0) return;

    if (_trackLength < 1 || _maxValue <= _minValue) return;
    BOOL tall = h >= 76;
    CGFloat base = h - 5;
    CGFloat majorH = tall ? floor(h * .40) : floor(h * .35);
    CGFloat minorH = floor(majorH * .52);
    CGFloat labelMid = tall ? (base - majorH - 13) : (base - majorH) * .5;
    NSDictionary *attrs = @{
        NSFontAttributeName: [UIFont monospacedDigitSystemFontOfSize:tall ? 14 : 13 weight:UIFontWeightMedium],
        NSForegroundColorAttributeName: [CMTheme textSecondaryColor]
    };
    UIColor *minor = [[CMTheme textSecondaryColor] colorWithAlphaComponent:.57];
    UIColor *major = [CMTheme textPrimaryColor];
    void (^mark)(CGFloat, BOOL, NSString *) = ^(CGFloat x, BOOL strong, NSString *label) {
        if (x < 2 || x > w - 2) return;
        CGFloat len = strong ? majorH : minorH;
        [strong ? major : minor setFill];
        CGContextFillRect(ctx, CGRectMake(round(x*2)/2 - .5, base-len, strong ? 1.5 : 1, len));
        if (!label) return;
        CGSize sz = [label sizeWithAttributes:attrs];
        CGFloat clearance = MIN(x, w-x) - sz.width/2;
        CGFloat distance = fabs(x - w/2);
        // The live readout already identifies the center landmark.
        clearance = MIN(clearance, tall ? distance-4 : distance-46-sz.width/2);
        if (clearance <= 0) return;
        CGContextSetAlpha(ctx, MIN(1, clearance/12));
        [label drawAtPoint:CGPointMake(x-sz.width/2, floor(labelMid-sz.height/2)) withAttributes:attrs];
        CGContextSetAlpha(ctx, 1);
    };

    // Anchor subdivisions to the scale, never to the viewport. Off-screen
    // landmarks still participate in spacing so labels don't jump on entry.
    if (_mapping == CMRulerMappingLog) {
        const int stops[] = {1,2,3,4,5,6,8,10,12,15,20,24,25,30,40,48,50,60,70,80,90,
            100,120,144,160,180,200,240,250,300,350,400,450,500,600,700,800,900,
            1000,1200,1500,1800,2000,2500,3000,3500,4000,5000,6000,7000,8000,
            10000,12000,16000,20000,24000,32000,48000,64000};
        CGFloat last = [self screenXForValue:_minValue];
        mark(last, YES, [NSString stringWithFormat:@"1/%.0f", _minValue]);
        for (NSUInteger i=0; i<=sizeof(stops)/sizeof(stops[0]); i++) {
            BOOL end = i == sizeof(stops)/sizeof(stops[0]) || stops[i] >= _maxValue;
            double den = end ? _maxValue : stops[i];
            if (den <= _minValue) continue;
            CGFloat x = [self screenXForValue:den];
            CGFloat spacing = den >= 10000 ? 80 : (den >= 1000 ? 68 : 51);
            // Leave room for standard shutter settings ahead of nearby subdivisions.
            if (!end) {
                const int preferred[] = {25, 50, 60, 100, 120, 250, 500, 1000, 2000, 4000, 8000};
                BOOL skip = NO;
                for (NSUInteger j=0; j<sizeof(preferred)/sizeof(preferred[0]); j++) {
                    if (preferred[j] < den) continue;
                    skip = preferred[j] > den && preferred[j] <= _maxValue &&
                        [self screenXForValue:preferred[j]] - x < spacing;
                    break;
                }
                if (skip) continue;
            }
            if (!end && (x-last < spacing || [self screenXForValue:_maxValue]-x < spacing)) continue;
            if (x >= 0 && last < w) {
                NSInteger n = MAX(1, lround((x-last)/11));
                for (NSInteger j=1; j<n; j++) mark(last+(x-last)*j/n, NO, nil);
                mark(x, YES, x-last >= spacing ? [NSString stringWithFormat:@"1/%.0f", den] : nil);
            }
            last = x;
            if (end || x >= w) break;
        }
    } else {
        BOOL angle = _mapping == CMRulerMappingAngle;
        double pitch = _trackLength / (_maxValue-_minValue);
        double majorStep = angle ? 15 : MAX(1, _stepValue);
        if (angle) {
            if (majorStep*pitch < 62) majorStep = 30;
            if (majorStep*pitch < 62) majorStep = 45;
        } else {
            double target = MAX(majorStep, 64/pitch);
            double decade = pow(10, floor(log10(target)));
            majorStep = decade * (target <= decade ? 1 : target <= 2*decade ? 2 : target <= 5*decade ? 5 : 10);
        }
        int divisions = angle ? (majorStep == 45 ? 9 : 6) : 5;
        double step = majorStep/divisions;
        double first = _minValue + MAX(0, _offset-w/2)/pitch;
        double last = MIN(_maxValue, _minValue + (_offset+w/2)/pitch);
        for (NSInteger i=ceil(first/step-1e-6); i<=floor(last/step+1e-6); i++) {
            double v = step*i;
            BOOL strong = i%divisions == 0;
            NSString *s = strong ? (angle ? CMFormatAngleDegrees(v) : [NSString stringWithFormat:@"%.0f", v]) : nil;
            mark([self screenXForValue:v], strong, s);
        }
    }
    [[CMTheme paramAmberColor] setFill];
    CGContextFillRect(ctx, CGRectMake(w/2-1, base-majorH-3, 2, majorH+4));
}

- (void)applyOffset:(CGFloat)rawOffset emitFinal:(BOOL)isFinal {
    if (_trackLength <= 0.01) return;
    CGFloat clampedOffset = MAX(0.0, MIN(_trackLength, rawOffset));
    double t = (double)(clampedOffset / _trackLength);
    double v = [self valueForNormalized:t];
    if (!isFinal || _mapping == CMRulerMappingLog) {
        _offset = clampedOffset;
    } else {
        _offset = (CGFloat)[self normalizedForValue:v] * _trackLength;
    }
    BOOL changed = (fabs(v - _value) > 1e-9) || isFinal;
    _value = v;
    [self setNeedsDisplay];
    if (changed && self.onValueChanged) self.onValueChanged(v, isFinal);
}

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!self.enabled) return NO;
    CGPoint p = [touch locationInView:self];
    _dragging = YES;
    _moved = NO;
    _startX = p.x;
    _startOffset = _offset;
    self.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    if (self.onInteractionBegan) self.onInteractionBegan();
    return YES;
}

- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!self.enabled) return NO;
    CGPoint p = [touch locationInView:self];
    CGFloat dx = p.x - _startX;
    if (!_moved && fabs(dx) > 2.0) _moved = YES;
    if (_moved) {
        [self applyOffset:(_startOffset - dx) emitFinal:NO];
    }
    return YES;
}

- (void)endTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!self.enabled) return;
    CGPoint p = touch ? [touch locationInView:self] : CGPointZero;
    if (_moved) {
        [self applyOffset:(_startOffset - (p.x - _startX)) emitFinal:YES];
    } else if (touch) {
        // Tap-to-jump: bring the value under the finger to the center pointer.
        CGFloat rawOffset = _offset + (p.x - _sidePad);
        rawOffset = MAX(0.0, MIN(_trackLength, rawOffset));
        double v = [self valueForNormalized:(_trackLength > 0.01 ? (double)(rawOffset / _trackLength) : 0.0)];
        _offset = (_mapping == CMRulerMappingLog) ? rawOffset : (CGFloat)[self normalizedForValue:v] * _trackLength;
        _value = v;
        [self setNeedsDisplay];
        if (self.onValueChanged) self.onValueChanged(v, YES);
    }
    [self finishInteraction];
}

- (void)cancelTrackingWithEvent:(UIEvent *)event {
    if (!self.enabled) return;
    if (_moved) {
        if (self.onValueChanged) self.onValueChanged(_value, YES);
    }
    [self finishInteraction];
}

- (void)finishInteraction {
    _dragging = NO;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self setNeedsDisplay];
    if (self.onInteractionEnded) self.onInteractionEnded();
}

- (void)finishInteractionIfNeeded {
    if (_dragging) {
        if (_moved) {
            if (self.onValueChanged) self.onValueChanged(_value, YES);
        }
        [self finishInteraction];
    }
}

@end

#pragma mark - Custom 2-Segment Control (iOS 10..27 consistent styling)

@interface CMSegmentControl : UIControl
@property (nonatomic, copy) NSArray<NSString *> *items;
@property (nonatomic, assign) NSInteger selectedIndex;
@property (nonatomic, copy, nullable) void (^onSelectionChanged)(NSInteger index);
- (instancetype)initWithItems:(NSArray<NSString *> *)items;
- (void)setTitle:(NSString *)title forSegmentAtIndex:(NSInteger)index;
- (void)setEnabled:(BOOL)enabled forSegmentAtIndex:(NSInteger)index;
- (BOOL)isSegmentEnabled:(NSInteger)index;
@end

@implementation CMSegmentControl {
    NSMutableArray<NSNumber *> *_segEnabled;
}

- (instancetype)initWithItems:(NSArray<NSString *> *)items {
    self = [super initWithFrame:CGRectZero];
    if (!self) return nil;
    _items = [items copy] ?: @[];
    _selectedIndex = 0;
    _segEnabled = [NSMutableArray array];
    for (NSUInteger i = 0; i < _items.count; i++) [_segEnabled addObject:@YES];
    self.backgroundColor = [UIColor clearColor];
    self.layer.cornerRadius = 3.0;
    self.contentMode = UIViewContentModeRedraw;
    return self;
}

- (void)setItems:(NSArray<NSString *> *)items {
    _items = [items copy] ?: @[];
    while (_segEnabled.count < _items.count) [_segEnabled addObject:@YES];
    while (_segEnabled.count > _items.count) [_segEnabled removeLastObject];
    if (_selectedIndex >= (NSInteger)_items.count) _selectedIndex = MAX(0, (NSInteger)_items.count - 1);
    [self setNeedsDisplay];
}

- (void)setTitle:(NSString *)title forSegmentAtIndex:(NSInteger)index {
    if (index < 0 || index >= (NSInteger)_items.count) return;
    NSMutableArray *m = [_items mutableCopy];
    m[(NSUInteger)index] = title ?: @"";
    _items = [m copy];
    [self setNeedsDisplay];
}

- (void)setEnabled:(BOOL)enabled forSegmentAtIndex:(NSInteger)index {
    if (index < 0 || index >= (NSInteger)_segEnabled.count) return;
    _segEnabled[(NSUInteger)index] = @(enabled);
    if (!enabled && _selectedIndex == index) {
        _selectedIndex = 0;
    }
    [self setNeedsDisplay];
}

- (BOOL)isSegmentEnabled:(NSInteger)index {
    if (index < 0 || index >= (NSInteger)_segEnabled.count) return NO;
    return [_segEnabled[(NSUInteger)index] boolValue];
}

- (void)setSelectedIndex:(NSInteger)selectedIndex {
    if (selectedIndex < 0 || selectedIndex >= (NSInteger)_items.count) return;
    _selectedIndex = selectedIndex;
    [self setNeedsDisplay];
}

- (CGRect)rowAtIndex:(NSInteger)i {
    CGFloat h = (self.bounds.size.height-8)/2;
    return CGRectMake(0, i*(h+8), self.bounds.size.width, h);
}

- (NSInteger)segmentIndexForPoint:(CGPoint)p {
    for (NSInteger i=0; i<(NSInteger)_items.count; i++)
        if (CGRectContainsPoint([self rowAtIndex:i],p)) return i;
    return -1;
}

- (void)drawRect:(CGRect)rect {
    for (NSInteger i=0; i<(NSInteger)_items.count; i++) {
        CGRect r = [self rowAtIndex:i];
        BOOL sel = i == _selectedIndex;
        UIBezierPath *path = [UIBezierPath bezierPathWithRoundedRect:r cornerRadius:3];
        [sel ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor] setFill];
        [path fill];
        if (sel) {
            [[CMTheme selectedInkColor] setFill];
            UIRectFill(CGRectMake(floor(CGRectGetMidX(r))-10,CGRectGetMaxY(r)-5,20,2));
        }
        NSString *s = _items[i];
        CGFloat size = r.size.width >= 96 ? 15 : 13;
        UIColor *fg = sel ? [CMTheme selectedInkColor] : [CMTheme textSecondaryColor];
        NSDictionary *attrs;
        CGSize sz;
        do {
            attrs = @{NSFontAttributeName:[UIFont systemFontOfSize:size weight:UIFontWeightSemibold],
                      NSForegroundColorAttributeName:[self isSegmentEnabled:i] ? fg : [fg colorWithAlphaComponent:.4]};
            sz = [s sizeWithAttributes:attrs];
            size -= .5;
        } while (sz.width > r.size.width-6 && size >= 10);
        [s drawAtPoint:CGPointMake(round(CGRectGetMidX(r)-sz.width/2),floor(CGRectGetMidY(r)-sz.height/2)) withAttributes:attrs];
    }
}

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!self.enabled) return NO;
    CGPoint p = [touch locationInView:self];
    NSInteger idx = [self segmentIndexForPoint:p];
    if (![self isSegmentEnabled:idx]) return NO;
    if (idx != _selectedIndex) {
        _selectedIndex = idx;
        [self setNeedsDisplay];
        if (self.onSelectionChanged) self.onSelectionChanged(idx);
        [self sendActionsForControlEvents:UIControlEventValueChanged];
    }
    return YES;
}

@end

#pragma mark - CMParameterWheelView

typedef NS_ENUM(NSInteger, CMWheelMode) {
    CMWheelModeNone = 0,
    CMWheelModeISO,
    CMWheelModeWB,
    CMWheelModeDiscreteFPS,
    CMWheelModeShutter,
    CMWheelModeLens
};

typedef NS_ENUM(NSInteger, CMWBSubMode) {
    CMWBSubModeTemperature = 0,
    CMWBSubModeTint = 1
};

// A slow swipe may start on an already highlighted UIButton. UIScrollView's
// default policy lets UIControl retain that touch, preventing horizontal pan.
@interface CMChoiceScrollView : UIScrollView
@end
@implementation CMChoiceScrollView
- (BOOL)touchesShouldCancelInContentView:(UIView *)view {
    return [view isKindOfClass:[UIButton class]] || [super touchesShouldCancelInContentView:view];
}
@end

// A control can receive movement before the scroll recognizer wins on iOS 10.
// Track in the fixed parent coordinate space. Once the scroll view takes
// ownership it cancels the control and native deceleration continues.
@interface CMChoiceButton : UIButton
@property (nonatomic) CGFloat preferredWidth;
@end
@implementation CMChoiceButton {
    CGFloat _startX, _startOffset;
    BOOL _panning;
}
- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    UIScrollView *list = (UIScrollView *)self.superview;
    _panning = NO;
    _startX = [touch locationInView:list.superview].x;
    _startOffset = list.contentOffset.x;
    return [super beginTrackingWithTouch:touch withEvent:event];
}
- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    UIScrollView *list = (UIScrollView *)self.superview;
    CGFloat limit = list.contentSize.width - list.bounds.size.width;
    CGFloat dx = [touch locationInView:list.superview].x - _startX;
    if (limit > 0 && (_panning || fabs(dx) > 7)) {
        _panning = YES;
        self.highlighted = NO;
        if (!list.dragging) list.contentOffset = CGPointMake(MAX(0, MIN(limit, _startOffset - dx)), 0);
        return YES;
    }
    return [super continueTrackingWithTouch:touch withEvent:event];
}
- (void)sendAction:(SEL)action to:(id)target forEvent:(UIEvent *)event {
    if (_panning && action == @selector(handlePresetTap:)) return;
    [super sendAction:action to:target forEvent:event];
}
@end

@interface CMParameterWheelView () <UIGestureRecognizerDelegate, UIScrollViewDelegate>
@property (nonatomic, assign, readwrite) CMTopParamSlot activeSlot;
@property (nonatomic, assign, readwrite) BOOL isZoomInteracting;
@property (nonatomic, assign, readwrite) CMShutterDisplayMode shutterDisplayMode;
@property (nonatomic, assign, readwrite) BOOL isTintMode;
@property (nonatomic, assign) CMWheelMode mode;
@property (nonatomic, assign) CMWBSubMode wbSubMode;
@property (nonatomic, assign) CMTopParamSlot configuredSlot;

// Editor panel & chrome
@property (nonatomic, strong) UIView *editorPanel;
@property (nonatomic, strong) CAGradientLayer *panelFinish;
@property (nonatomic, strong) UIView *headerContainer;
@property (nonatomic, strong) UIView *contentContainer;
@property (nonatomic, strong) UILabel *titleLabel;
@property (nonatomic, strong) UILabel *liveValueLabel;
@property (nonatomic, strong) UIButton *autoButton;
@property (nonatomic, strong) UIButton *doneButton;
@property (nonatomic, strong) UIView *bottomDivider;
@property (nonatomic, assign) BOOL revealSelectedFPS;
@property (nonatomic, strong) UIScrollView *presetScrollView;
@property (nonatomic, strong) CAGradientLayer *leadingFade, *trailingFade;
@property (nonatomic, strong) NSArray<UIButton *> *presetButtons;
@property (nonatomic, strong) CMTickRulerControl *ruler;
@property (nonatomic, strong) CMWBGradientView *wbGradient;
@property (nonatomic, strong) CMSegmentControl *shutterSegment;
@property (nonatomic, strong) CMSegmentControl *wbSegment;
@property (nonatomic, strong) UILabel *discreteHintLabel;
@property (nonatomic, strong) UILabel *zoomCenterReadoutLabel;
@property (nonatomic, strong) UILabel *zoomCenterLensBadge;
@property (nonatomic, strong) CMZoomRulerView *zoomRulerView;
@property (nonatomic, strong) UILabel *placeholderLabel;
@property (nonatomic, strong) UITapGestureRecognizer *panelTapGR;
@property (nonatomic, strong) UITapGestureRecognizer *outsideTapGR;

// Editor animation state
@property (nonatomic, assign) BOOL editorVisible;
@property (nonatomic, assign) BOOL pendingOpenAnimation;
@property (nonatomic, assign) BOOL closing;
@property (nonatomic, assign) CGFloat editorWidth;
@property (nonatomic, strong, nullable) CADisplayLink *panelLink;
@property (nonatomic) CGRect clipStart;
@property (nonatomic) CGRect clipEnd;
@property (nonatomic) CFTimeInterval clipTime;
@property (nonatomic) CGFloat clipOpacity;
@property (nonatomic) BOOL fadeOnly;
@property (nonatomic, weak, nullable) CMTopBarView *discoveredTopBar;

// Generic parameter state (ISO / WB / Shutter)
@property (nonatomic, assign) BOOL rangeUnavailable;
@property (nonatomic, assign) double minValue;
@property (nonatomic, assign) double maxValue;
@property (nonatomic, assign) double stepValue;
@property (nonatomic, assign) double currentValue;
@property (nonatomic, assign) BOOL isAuto;
@property (nonatomic, assign) BOOL supportsAuto;
@property (nonatomic, strong) NSArray<NSNumber *> *presetValues;
@property (nonatomic, strong) NSArray<NSString *> *presetTitles;

// ISO range
@property (nonatomic, assign) double isoMin;
@property (nonatomic, assign) double isoMax;
@property (nonatomic, assign) double isoStep;

// WB range/state (CCT + Tint sub-mode)
@property (nonatomic, assign) double wbMin;
@property (nonatomic, assign) double wbMax;
@property (nonatomic, assign) double wbStep;
@property (nonatomic, assign) double wbKelvin;
@property (nonatomic, assign) BOOL wbAuto;
@property (nonatomic, strong) NSArray<NSNumber *> *wbPresetValues;
@property (nonatomic, strong) NSArray<NSString *> *wbPresetTitles;
@property (nonatomic, assign) BOOL tintAvailable;
@property (nonatomic, assign) double tintMin;
@property (nonatomic, assign) double tintMax;
@property (nonatomic, assign) double tintValue;
@property (nonatomic, assign) BOOL tintAuto;
@property (nonatomic, strong) NSArray<NSNumber *> *tintPresetValues;
@property (nonatomic, strong) NSArray<NSString *> *tintPresetTitles;

// Discrete FPS
@property (nonatomic, assign) BOOL fpsRecordingLocked;
@property (nonatomic, copy) NSArray<CMShootingFrameRateOption *> *fpsOptions;
@property (nonatomic, assign) uint32_t activeFPSNum;
@property (nonatomic, assign) uint32_t activeFPSDen;

// Shutter
@property (nonatomic, assign) CMShutterDisplayMode shutterModeInternal;
@property (nonatomic, assign) BOOL shutterAuto;
@property (nonatomic, assign) double shutterAngleMin;
@property (nonatomic, assign) double shutterAngleMax;
@property (nonatomic, assign) double shutterSpeedMinDen;
@property (nonatomic, assign) double shutterSpeedMaxDen;
@property (nonatomic, assign) double shutterAngle;
@property (nonatomic, assign) double shutterSpeedDenValue;

// Lens
@property (nonatomic, assign) BOOL lensPickerMode;
@property (nonatomic, copy) NSArray<CMCameraLens *> *dynamicLenses;
@property (nonatomic, copy, nullable) NSString *activeLensCameraId;
@property (nonatomic, assign) BOOL isLensLocked;
@property (nonatomic, assign) BOOL hasAutoChip;
@property (nonatomic, assign) BOOL zoomInteractionActive;

// Emission
@property (nonatomic, assign) CFTimeInterval lastUpdateEmitTime;
@property (nonatomic, assign) BOOL rulerActive;
@property (nonatomic, assign) BOOL gradientActive;
@end

@implementation CMParameterWheelView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    self.clipsToBounds = NO;
    _activeSlot = CMTopParamSlotNone;
    _configuredSlot = CMTopParamSlotNone;
    _shutterDisplayMode = CMShutterDisplayModeAngle;
    _shutterModeInternal = CMShutterDisplayModeAngle;
    _shutterAngleMin = 11.25;
    _shutterAngleMax = 360.0;
    _shutterSpeedMinDen = 1.0;
    _shutterSpeedMaxDen = 8000.0;
    _editorWidth = 360.0;
    _presetValues = @[];
    _presetTitles = @[];
    _wbPresetValues = @[];
    _wbPresetTitles = @[];
    _tintPresetValues = @[];
    _tintPresetTitles = @[];
    _fpsOptions = @[];
    _dynamicLenses = @[];

    // Panel that morphs from selected slot rect -> editor rect (strictly inside param row).
    _editorPanel = [[UIView alloc] init];
    _editorPanel.backgroundColor = [CMTheme chromeBgColor];
    _panelFinish = [CMTheme finish:CMPanel on:_editorPanel];
    _editorPanel.layer.borderWidth = kCMHairlineWidth;
    _editorPanel.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _editorPanel.clipsToBounds = YES;
    _editorPanel.hidden = YES;
    [self addSubview:_editorPanel];

    _headerContainer = [[UIView alloc] init];
    _headerContainer.backgroundColor = [UIColor clearColor];
    [_editorPanel addSubview:_headerContainer];

    _contentContainer = [[UIView alloc] init];
    _contentContainer.backgroundColor = [UIColor clearColor];
    [_editorPanel addSubview:_contentContainer];

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.font = [UIFont systemFontOfSize:10.0 weight:UIFontWeightSemibold];
    _titleLabel.textColor = [CMTheme textSecondaryColor];
    _titleLabel.textAlignment = NSTextAlignmentLeft;
    _titleLabel.lineBreakMode = NSLineBreakByTruncatingTail;
    [_headerContainer addSubview:_titleLabel];

    _liveValueLabel = [[UILabel alloc] init];
    _liveValueLabel.font = [UIFont monospacedDigitSystemFontOfSize:12.0 weight:UIFontWeightMedium];
    _liveValueLabel.textColor = [CMTheme paramAmberColor];
    _liveValueLabel.textAlignment = NSTextAlignmentLeft;
    _liveValueLabel.adjustsFontSizeToFitWidth = YES;
    _liveValueLabel.minimumScaleFactor = 0.75;


    _autoButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _autoButton.layer.cornerRadius = 2.5;
    _autoButton.layer.borderWidth = kCMHairlineWidth;
    _autoButton.titleLabel.font = [UIFont systemFontOfSize:15.0 weight:UIFontWeightSemibold];
    [_autoButton setTitle:CML(@"wheel.auto") forState:UIControlStateNormal];
    [_autoButton addTarget:self action:@selector(handleAutoTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_autoButton);
    [_headerContainer addSubview:_autoButton];

    _doneButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _doneButton.backgroundColor = [CMTheme surfaceColor];
    _doneButton.layer.cornerRadius = 2.5;
    _doneButton.layer.borderWidth = kCMHairlineWidth;
    _doneButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _doneButton.titleLabel.font = [UIFont systemFontOfSize:15.0 weight:UIFontWeightSemibold];
    [_doneButton setTitle:CML(@"wheel.done") forState:UIControlStateNormal];
    [_doneButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_doneButton addTarget:self action:@selector(handleDoneTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_doneButton);
    [_headerContainer addSubview:_doneButton];

    _presetScrollView = [[CMChoiceScrollView alloc] init];
    _presetScrollView.delaysContentTouches = NO;
    _presetScrollView.delegate = self;
    _leadingFade = [CAGradientLayer layer];
    _trailingFade = [CAGradientLayer layer];
    UIColor *edge = [CMTheme chromeBgColor];
    for (CAGradientLayer *fade in @[_leadingFade, _trailingFade]) {
        fade.startPoint = CGPointMake(fade == _leadingFade ? 0 : 1, .5);
        fade.endPoint = CGPointMake(1-fade.startPoint.x, .5);
        fade.colors = @[(id)edge.CGColor, (id)[edge colorWithAlphaComponent:0].CGColor];
        fade.hidden = YES;
    }
    _presetScrollView.showsHorizontalScrollIndicator = NO;
    _presetScrollView.showsVerticalScrollIndicator = NO;
    _presetScrollView.backgroundColor = [UIColor clearColor];
    _presetScrollView.alwaysBounceHorizontal = NO;
    _presetScrollView.alwaysBounceVertical = NO;
    [_contentContainer addSubview:_presetScrollView];
    [_contentContainer.layer addSublayer:_leadingFade];
    [_contentContainer.layer addSublayer:_trailingFade];

    _ruler = [[CMTickRulerControl alloc] init];
    _ruler.hidden = YES;
    __weak typeof(self) weakSelf = self;
    _ruler.onInteractionBegan = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [s beginContinuousInteraction];
    };
    _ruler.onValueChanged = ^(double value, BOOL isFinal) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [s handleRulerValueChanged:value isFinal:isFinal];
    };
    _ruler.onInteractionEnded = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [s endContinuousInteraction];
    };
    [_contentContainer addSubview:_ruler];

    _wbGradient = [[CMWBGradientView alloc] init];
    _wbGradient.hidden = YES;
    _wbGradient.onInteractionBegan = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s.gradientActive = YES;
        [s beginContinuousInteraction];
    };
    _wbGradient.onValueChanged = ^(double value, BOOL isFinal) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [s handleWBGradientValueChanged:value isFinal:isFinal];
    };
    _wbGradient.onInteractionEnded = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s.gradientActive = NO;
        [s endContinuousInteraction];
    };
    [_contentContainer addSubview:_wbGradient];

    _shutterSegment = [[CMSegmentControl alloc] initWithItems:@[CML(@"shutter.mode_angle"), CML(@"shutter.mode_speed")]];
    _shutterSegment.hidden = YES;
    _shutterSegment.onSelectionChanged = ^(NSInteger index) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [s handleShutterSegmentChangedToIndex:index];
    };
    [_contentContainer addSubview:_shutterSegment];

    _wbSegment = [[CMSegmentControl alloc] initWithItems:@[CML(@"param.wb"), CML(@"param.tint")]];
    _wbSegment.hidden = YES;
    _wbSegment.onSelectionChanged = ^(NSInteger index) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [s handleWBSegmentChangedToIndex:index];
    };
    [_contentContainer addSubview:_wbSegment];

    _discreteHintLabel = [[UILabel alloc] init];
    _discreteHintLabel.font = [UIFont systemFontOfSize:10.0 weight:UIFontWeightRegular];
    _discreteHintLabel.textColor = [CMTheme textSecondaryColor];
    _discreteHintLabel.textAlignment = NSTextAlignmentLeft;
    _discreteHintLabel.hidden = YES;
    [_contentContainer addSubview:_discreteHintLabel];

    _zoomCenterReadoutLabel = [[UILabel alloc] init];
    _zoomCenterReadoutLabel.font = [UIFont monospacedDigitSystemFontOfSize:18.0 weight:UIFontWeightBold];
    _zoomCenterReadoutLabel.textColor = [CMTheme paramAmberColor];
    _zoomCenterReadoutLabel.textAlignment = NSTextAlignmentLeft;
    _zoomCenterReadoutLabel.hidden = YES;
    [_contentContainer addSubview:_zoomCenterReadoutLabel];

    _zoomCenterLensBadge = [[UILabel alloc] init];
    _zoomCenterLensBadge.font = [UIFont systemFontOfSize:10.0 weight:UIFontWeightMedium];
    _zoomCenterLensBadge.textColor = [CMTheme textSecondaryColor];
    _zoomCenterLensBadge.textAlignment = NSTextAlignmentLeft;
    _zoomCenterLensBadge.adjustsFontSizeToFitWidth = YES;
    _zoomCenterLensBadge.minimumScaleFactor = 0.7;
    _zoomCenterLensBadge.hidden = YES;

    _zoomRulerView = [[CMZoomRulerView alloc] initWithOrientation:CMZoomRulerOrientationHorizontal];
    _zoomRulerView.hidden = YES;
    _zoomRulerView.onBeginInteraction = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s.zoomInteractionActive = YES;
        if ([s.delegate respondsToSelector:@selector(parameterWheelDidBeginZoomInteraction:)]) {
            [s.delegate parameterWheelDidBeginZoomInteraction:s];
        }
    };
    _zoomRulerView.onZoomChanged = ^(float targetZoom) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentValue = targetZoom;
        [s updateZoomDigits];
        if ([s.delegate respondsToSelector:@selector(parameterWheel:didUpdateTargetGlobalZoom:)]) {
            [s.delegate parameterWheel:s didUpdateTargetGlobalZoom:targetZoom];
        }
    };
    _zoomRulerView.onEndInteraction = ^(float finalZoom) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentValue = finalZoom;
        s.zoomInteractionActive = NO;
        [s updateZoomCenterReadout];
        if ([s.delegate respondsToSelector:@selector(parameterWheel:didEndZoomInteractionWithFinalZoom:)]) {
            [s.delegate parameterWheel:s didEndZoomInteractionWithFinalZoom:finalZoom];
        }
    };
    [_contentContainer addSubview:_zoomRulerView];

    _placeholderLabel = [[UILabel alloc] init];
    _placeholderLabel.font = [UIFont systemFontOfSize:12 weight:UIFontWeightMedium];
    _placeholderLabel.textColor = [CMTheme textSecondaryColor];
    _placeholderLabel.textAlignment = NSTextAlignmentCenter;
    _placeholderLabel.hidden = YES;
    [_contentContainer addSubview:_placeholderLabel];
    [_contentContainer addSubview:_liveValueLabel];
    [_contentContainer bringSubviewToFront:_zoomCenterReadoutLabel];
    [_headerContainer addSubview:_zoomCenterLensBadge];
    _zoomCenterLensBadge.lineBreakMode = NSLineBreakByTruncatingTail;

    _bottomDivider = [[UIView alloc] init];
    _bottomDivider.backgroundColor = [CMTheme hairlineColor];
    [_editorPanel addSubview:_bottomDivider];

    // Bare panel space dismisses the editor.
    _panelTapGR = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handlePanelBackgroundTap:)];
    _panelTapGR.delegate = self;
    _panelTapGR.cancelsTouchesInView = NO;
    [_editorPanel addGestureRecognizer:_panelTapGR];

    _outsideTapGR = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handleOutsidePanelTap:)];
    _outsideTapGR.delegate = self;
    _outsideTapGR.cancelsTouchesInView = NO;
    [self addGestureRecognizer:_outsideTapGR];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(reloadLocalizedStrings)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

#pragma mark - Public readonly helpers

- (BOOL)isDragging {
    return _presetScrollView.dragging || _presetScrollView.decelerating || _rulerActive || _gradientActive || (_lensPickerMode && (_zoomInteractionActive || _zoomRulerView.isInteracting));
}

- (BOOL)isZoomInteracting {
    return _lensPickerMode && _zoomRulerView.isInteracting;
}

- (CMShutterDisplayMode)shutterDisplayMode {
    return _shutterModeInternal;
}

- (BOOL)isTintMode {
    return (_mode == CMWheelModeWB && _wbSubMode == CMWBSubModeTint);
}

#pragma mark - Hit Testing / Gestures (pass through outside panel)

- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event {
    if (self.hidden || self.alpha < 0.01 || _closing) return nil;
    if (!_editorVisible) return nil;
    if (!CGRectContainsPoint(_editorPanel.frame, point)) {
        // Outside the editor panel but within the parameter row (other slot / blank area):
        // capture the tap ourselves to switch slots or close, per contract P1-5/P1-6.
        return self;
    }
    return [super hitTest:point withEvent:event];
}

- (BOOL)gestureRecognizer:(UIGestureRecognizer *)gestureRecognizer shouldReceiveTouch:(UITouch *)touch {
    if (gestureRecognizer == _panelTapGR) {
        // Only bare surfaces can dismiss. Buttons, scrolls and rulers own their gestures.
        if (touch.view != _editorPanel && touch.view != _contentContainer && touch.view != _headerContainer) {
            return NO;
        }
        return YES;
    }
    if (gestureRecognizer == _outsideTapGR) {
        return touch.view == self;
    }
    return YES;
}

- (void)handleOutsidePanelTap:(UITapGestureRecognizer *)gr {
    if (self.hidden || _closing || !_editorVisible) return;
    CGPoint p = [gr locationInView:self];
    CMTopBarView *tb = [self resolvedTopBar];
    CMTopParamSlot tappedSlot = CMTopParamSlotNone;
    NSArray<NSNumber *> *slots = @[@(CMTopParamSlotFPS), @(CMTopParamSlotShutter), @(CMTopParamSlotLens),
                                   @(CMTopParamSlotISO), @(CMTopParamSlotWB)];
    for (NSNumber *n in slots) {
        CMTopParamSlot s = (CMTopParamSlot)n.integerValue;
        CGRect sf = [self slotFrameForSlot:s];
        if (CGRectContainsPoint(CGRectInset(sf, -2.0, -2.0), p)) {
            tappedSlot = s;
            break;
        }
    }
    if (tappedSlot != CMTopParamSlotNone && tappedSlot != _activeSlot && tb) {
        if ([tb requestParamSlotSelection:tappedSlot]) {
            return; // Delegate reconfigures the wheel which morphs to the new slot.
        }
    }
    if ([self.delegate respondsToSelector:@selector(parameterWheelDidDismiss:)]) {
        [self.delegate parameterWheelDidDismiss:self];
    }
}

- (void)handlePanelBackgroundTap:(UITapGestureRecognizer *)gr {
    if ([self.delegate respondsToSelector:@selector(parameterWheelDidDismiss:)]) {
        [self.delegate parameterWheelDidDismiss:self];
    }
}

#pragma mark - Top Bar Discovery & Geometry

- (CMTopBarView *)resolvedTopBar {
    if (_topBarView) return _topBarView;
    UIView *sv = self.superview;
    if (sv) {
        for (UIView *v in sv.subviews) {
            if ([v isKindOfClass:[CMTopBarView class]]) {
                _discoveredTopBar = (CMTopBarView *)v;
                return _discoveredTopBar;
            }
        }
    }
    return _discoveredTopBar;
}

- (CGRect)slotFrameForSlot:(CMTopParamSlot)slot {
    if (slot == CMTopParamSlotNone) return CGRectZero;
    CMTopBarView *tb = [self resolvedTopBar];
    if (tb && tb.bounds.size.width > 1.0) {
        CGRect r = [tb slotRectForParamSlot:slot];
        if (r.size.width > 0.5 && r.size.height > 0.5) {
            CGRect converted = [self convertRect:r fromView:tb];
            if (converted.size.width > 0.5) return converted;
        }
    }
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    if (W < 1.0) W = 1112.0;
    if (H < 1.0) H = kCMTopParamHeight;
    CGFloat scale = W / 1112.0;
    CGFloat wFPS = floor(110.0 * scale);
    CGFloat wShutter = floor(124.0 * scale);
    CGFloat wLens = floor(146.0 * scale);
    CGFloat wCenter = floor(272.0 * scale);
    CGFloat wISO = floor(110.0 * scale);
    CGFloat wWB = floor(136.0 * scale);
    switch (slot) {
        case CMTopParamSlotFPS:     return CGRectMake(0.0, 0.0, wFPS, H);
        case CMTopParamSlotShutter: return CGRectMake(wFPS, 0.0, wShutter, H);
        case CMTopParamSlotLens:    return CGRectMake(wFPS + wShutter, 0.0, wLens, H);
        case CMTopParamSlotISO:     return CGRectMake(wFPS + wShutter + wLens + wCenter, 0.0, wISO, H);
        case CMTopParamSlotWB:      return CGRectMake(wFPS + wShutter + wLens + wCenter + wISO, 0.0, wWB, H);
        default:                    return CGRectZero;
    }
}

- (CGFloat)computedEditorWidth {
    CGFloat W = self.bounds.size.width;
    if (W < 1.0) W = 1112.0;
    return W;
}

- (CGRect)editorFrameForSlot:(CMTopParamSlot)slot {
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    if (W < 1.0) W = 1112.0;
    if (H < 1.0) H = kCMTopParamHeight;
    (void)slot;
    return CGRectMake(0, 0, W, H);
}

#pragma mark - Configuration Entry Points

- (void)configureForSlot:(CMTopParamSlot)slot
            currentValue:(double)currentValue
                  isAuto:(BOOL)isAuto
                minValue:(double)minValue
                maxValue:(double)maxValue
               stepValue:(double)stepValue
            presetValues:(NSArray<NSNumber *> *)presetValues
            presetTitles:(NSArray<NSString *> *)presetTitles {
    _lensPickerMode = NO;
    _fpsRecordingLocked = NO;

    if (slot == CMTopParamSlotISO) {
        if (!(maxValue > minValue) || !isfinite(minValue) || !isfinite(maxValue)) {
            [self showRangeUnavailableForSlot:slot];
            return;
        }
        _mode = CMWheelModeISO;
        _activeSlot = slot;
        _rangeUnavailable = NO;
        _supportsAuto = YES;
        _isoMin = minValue;
        _isoMax = maxValue;
        _isoStep = (stepValue > 0.0) ? stepValue : MAX(1.0, round((maxValue - minValue) / 64.0));
        _minValue = minValue;
        _maxValue = maxValue;
        _stepValue = _isoStep;
        _isAuto = isAuto;
        if (isAuto) {
            // AUTO may report values outside [lo, hi] (e.g. 3204); display as reported.
            _currentValue = (currentValue > 1.0) ? currentValue : minValue;
        } else {
            _currentValue = [self snap:((currentValue > 1.0) ? currentValue : minValue) lo:minValue hi:maxValue step:_isoStep];
        }
        _presetValues = presetValues.count ? [presetValues copy] : [self defaultISOPresetsMin:minValue max:maxValue];
        _presetTitles = (presetTitles.count == _presetValues.count) ? [presetTitles copy] : [self titlesForValues:_presetValues slot:slot];
        [self configureRulerForCurrentSlot];
    } else if (slot == CMTopParamSlotWB) {
        if (!(maxValue > minValue) || !isfinite(minValue) || !isfinite(maxValue)) {
            [self showRangeUnavailableForSlot:slot];
            return;
        }
        _mode = CMWheelModeWB;
        _activeSlot = slot;
        _rangeUnavailable = NO;
        _supportsAuto = YES;
        _wbSubMode = CMWBSubModeTemperature;
        _wbMin = minValue;
        _wbMax = maxValue;
        _wbStep = (stepValue > 0.0) ? stepValue : ((maxValue - minValue > 4000.0) ? 50.0 : 25.0);
        _wbAuto = isAuto;
        double wbIn = (currentValue > 1.0) ? currentValue : minValue;
        _wbKelvin = isAuto ? wbIn : [self clamp:wbIn lo:minValue hi:maxValue];
        if (!isAuto) _wbKelvin = [self snap:_wbKelvin lo:minValue hi:maxValue step:_wbStep];
        if (presetValues.count) {
            _wbPresetValues = [presetValues copy];
            _wbPresetTitles = (presetTitles.count == presetValues.count) ? [presetTitles copy] : [self titlesForValues:_wbPresetValues slot:slot];
        } else {
            _wbPresetValues = [self defaultCCTPresetsMin:minValue max:maxValue];
            _wbPresetTitles = [self titlesForValues:_wbPresetValues slot:slot];
        }
        [self applyWBSubModeToCurrentState];
        [self configureWBGradientForCurrentState];
    } else if (slot == CMTopParamSlotFPS) {
        // Generic discrete FPS fallback
        NSMutableArray<CMShootingFrameRateOption *> *opts = [NSMutableArray array];
        NSArray<NSNumber *> *vals = presetValues.count ? presetValues : @[@23.976, @24.0, @25.0, @29.97, @30.0, @50.0, @60.0];
        for (NSNumber *n in vals) {
            double v = n.doubleValue;
            uint32_t num = (uint32_t)llround(v * 1000.0);
            uint32_t den = 1000;
            if (fabs(v - round(v)) < 0.02) { num = (uint32_t)llround(v); den = 1; }
            [opts addObject:[[CMShootingFrameRateOption alloc] initWithNum:num den:den]];
        }
        [self configureForDiscreteFPSWithOptions:opts
                                      currentNum:(uint32_t)llround(currentValue * 1000.0)
                                      currentDen:1000
                                     isRecording:NO];
        return;
    } else if (slot == CMTopParamSlotShutter) {
        [self configureForShutterWithMode:_shutterModeInternal
                                  speedDen:(uint32_t)llround(currentValue > 0 ? currentValue : 48.0)
                                     angle:(float)currentValue
                                    isAuto:isAuto
                        availableSpeedDens:@[]
                           availableAngles:@[]];
        return;
    } else if (slot == CMTopParamSlotLens) {
        [self configureForLensPickerWithLenses:@[]
                                activeCameraId:nil
                                  isLensLocked:NO
                                    zoomFactor:(float)currentValue
                                       zoomMin:0.5f
                                       zoomMax:15.0f
                                  opticalStops:@[@0.5, @1.0]];
        return;
    } else {
        return;
    }

    [self commitConfigurationForSlot:slot];
}

- (void)showRangeUnavailableForSlot:(CMTopParamSlot)slot {
    _lensPickerMode = NO;
    _fpsRecordingLocked = NO;
    _activeSlot = slot;
    if (slot == CMTopParamSlotWB) {
        _mode = CMWheelModeWB;
        _wbSubMode = CMWBSubModeTemperature;
        _supportsAuto = YES;
    } else if (slot == CMTopParamSlotShutter) {
        _mode = CMWheelModeShutter;
        _supportsAuto = YES;
    } else {
        _mode = CMWheelModeISO;
        _supportsAuto = YES;
    }
    _rangeUnavailable = YES;
    _isAuto = NO;
    _currentValue = NAN;
    _presetValues = @[];
    _presetTitles = @[];
    [self commitConfigurationForSlot:slot];
}

#pragma mark - Range / Preset Helpers

- (double)clamp:(double)v lo:(double)lo hi:(double)hi {
    if (!(v == v)) return lo;
    return MAX(lo, MIN(hi, v));
}

- (double)snap:(double)v lo:(double)lo hi:(double)hi step:(double)step {
    v = [self clamp:v lo:lo hi:hi];
    if (step > 0.0) {
        if (v <= lo + step * 0.25) {
            v = lo;
        } else {
            double snapped = round(v / step) * step;
            if (snapped < lo) snapped = lo;
            if (snapped > hi) snapped = hi;
            v = snapped;
        }
    }
    return v;
}

- (NSArray<NSNumber *> *)defaultISOPresetsMin:(double)lo max:(double)hi {
    NSArray<NSNumber *> *candidates = @[@(lo), @100, @200, @400, @800, @1600, @3200, @6400, @(hi)];
    NSMutableArray<NSNumber *> *out = [NSMutableArray array];
    for (NSNumber *n in candidates) {
        double v = n.doubleValue;
        if (v >= lo - 0.01 && v <= hi + 0.01 && ![out containsObject:@(round(v))]) {
            [out addObject:@(round(v))];
        }
    }
    [out sortUsingSelector:@selector(compare:)];
    if (out.count == 0) return @[@(lo), @(hi)];
    return out;
}

- (NSArray<NSNumber *> *)defaultCCTPresetsMin:(double)lo max:(double)hi {
    NSArray<NSNumber *> *candidates = @[@3200, @4300, @5000, @5600, @6500, @7500];
    NSMutableArray<NSNumber *> *out = [NSMutableArray array];
    for (NSNumber *n in candidates) {
        double v = n.doubleValue;
        if (v >= lo - 0.01 && v <= hi + 0.01) [out addObject:n];
    }
    if (out.count == 0) return @[@(lo), @(hi)];
    return out;
}

- (NSArray<NSNumber *> *)defaultTintPresetsMin:(double)lo max:(double)hi {
    NSArray<NSNumber *> *candidates = @[@(-50), @(-25), @0, @25, @50];
    NSMutableArray<NSNumber *> *out = [NSMutableArray array];
    for (NSNumber *n in candidates) {
        double v = n.doubleValue;
        if (v >= lo - 0.01 && v <= hi + 0.01) [out addObject:n];
    }
    if (out.count == 0) {
        out = [NSMutableArray arrayWithObjects:@(lo), @(hi), nil];
    }
    return out;
}

- (NSArray<NSString *> *)titlesForValues:(NSArray<NSNumber *> *)values slot:(CMTopParamSlot)slot {
    NSMutableArray<NSString *> *titles = [NSMutableArray arrayWithCapacity:values.count];
    for (NSNumber *n in values) {
        double v = n.doubleValue;
        NSString *t = @"";
        if (slot == CMTopParamSlotISO) {
            t = [NSString stringWithFormat:@"%.0f", v];
        } else if (slot == CMTopParamSlotWB) {
            if (_wbSubMode == CMWBSubModeTint) {
                long iv = lround(v);
                t = (iv > 0) ? [NSString stringWithFormat:@"+%ld", iv] : [NSString stringWithFormat:@"%ld", iv];
            } else {
                t = [NSString stringWithFormat:@"%.0fK", v];
            }
        } else if (slot == CMTopParamSlotShutter) {
            t = (_shutterModeInternal == CMShutterDisplayModeSpeed)
                ? [NSString stringWithFormat:@"1/%.0f", v]
                : CMFormatAngleDegrees(v);
        } else {
            t = [NSString stringWithFormat:@"%.0f", v];
        }
        [titles addObject:t];
    }
    return titles;
}

#pragma mark - P1-14 Camera Sync

- (void)syncISOStateFromCamera:(CMCameraState *)state {
    if (!state || _activeSlot != CMTopParamSlotISO) return;
    if (self.isDragging) return;
    if (!state.hasIsoRange) {
        if (!_rangeUnavailable) [self showRangeUnavailableForSlot:CMTopParamSlotISO];
        return;
    }
    double lo = (double)state.isoMin;
    double hi = (double)state.isoMax;
    double step = (hi <= 1600.0) ? 10.0 : ((hi <= 6400.0) ? 25.0 : 50.0);
    NSArray<NSNumber *> *presets = [self defaultISOPresetsMin:lo max:hi];
    double cur = state.isoAuto ? (double)state.iso : [self clamp:(double)state.iso lo:lo hi:hi];
    BOOL rangeChanged = (_rangeUnavailable ||
                         (fabs(_isoMin - lo) > 0.001 || fabs(_isoMax - hi) > 0.001 ||
                          fabs(_isoStep - step) > 0.001 || ![_presetValues isEqualToArray:presets] ||
                          _mode != CMWheelModeISO));
    if (rangeChanged) {
        [self configureForSlot:CMTopParamSlotISO
                  currentValue:cur
                        isAuto:state.isoAuto
                      minValue:lo
                      maxValue:hi
                     stepValue:step
                  presetValues:presets
                  presetTitles:[self titlesForValues:presets slot:CMTopParamSlotISO]];
        return;
    }
    double oldVal = _currentValue;
    BOOL oldAuto = _isAuto;
    _currentValue = [self snap:cur lo:lo hi:hi step:step];
    if (state.isoAuto) _currentValue = cur;
    _isAuto = state.isoAuto;
    if (fabs(oldVal - _currentValue) > 1e-6 || oldAuto != _isAuto) {
        _ruler.value = _currentValue;
        [self updateLiveValueText];
        [self updateAutoButtonStyle];
        [self updatePresetHighlights];
    }
}

- (void)syncWBStateFromCamera:(CMCameraState *)state {
    if (!state || _activeSlot != CMTopParamSlotWB) return;
    if (self.isDragging) return;
    if (!state.hasWBRange) {
        if (!_rangeUnavailable) [self showRangeUnavailableForSlot:CMTopParamSlotWB];
        return;
    }
    double lo = (double)state.wbMin;
    double hi = (double)state.wbMax;
    double step = (hi - lo > 4000.0) ? 50.0 : 25.0;
    NSArray<NSNumber *> *presets = [self defaultCCTPresetsMin:lo max:hi];
    double kelvin = state.whiteBalanceAuto ? (double)state.whiteBalanceKelvin : [self clamp:(double)state.whiteBalanceKelvin lo:lo hi:hi];
    if (kelvin <= 0.0) kelvin = lo;
    BOOL rangeChanged = (_rangeUnavailable || fabs(_wbMin - lo) > 0.001 || fabs(_wbMax - hi) > 0.001 || fabs(_wbStep - step) > 0.001 || ![_wbPresetValues isEqualToArray:presets] || _mode != CMWheelModeWB);
    if (rangeChanged) {
        // Update CCT model in place (preserve tint state/sub-mode).
        if (_wbSubMode == CMWBSubModeTint && !_tintAvailable) {
            _wbSubMode = CMWBSubModeTemperature;
        }
        CMWBSubMode keepSub = _wbSubMode;
        BOOL hadTint = _tintAvailable;
        double tMin = _tintMin, tMax = _tintMax, tVal = _tintValue;
        BOOL tAuto = _tintAuto;
        NSArray *tPresets = _tintPresetValues;
        NSArray *tTitles = _tintPresetTitles;
        [self configureForSlot:CMTopParamSlotWB currentValue:kelvin isAuto:state.whiteBalanceAuto minValue:lo maxValue:hi stepValue:step presetValues:presets presetTitles:@[]];
        _tintAvailable = hadTint;
        _tintMin = tMin; _tintMax = tMax; _tintValue = tVal; _tintAuto = tAuto;
        _tintPresetValues = tPresets; _tintPresetTitles = tTitles;
        if (keepSub == CMWBSubModeTint && hadTint) {
            _wbSubMode = CMWBSubModeTint;
            [self applyWBSubModeToCurrentState];
            [self configureWBGradientForCurrentState];
            _wbSegment.selectedIndex = 1;
            [self updateSegmentEnablement];
            [self rebuildPresetButtons];
            [self applyModeVisibility];
            [self updateLiveValueText];
            [self updateAutoButtonStyle];
            [self updatePresetHighlights];
            [self layoutEditorContent];
        } else {
            [self updateSegmentEnablement];
        }
        return;
    }
    double oldK = _wbKelvin;
    BOOL oldAuto = _wbAuto;
    _wbKelvin = [self snap:kelvin lo:lo hi:hi step:step];
    if (state.whiteBalanceAuto) _wbKelvin = kelvin;
    _wbAuto = state.whiteBalanceAuto;
    if (_wbSubMode == CMWBSubModeTemperature) {
        _currentValue = _wbKelvin;
        _isAuto = _wbAuto;
        if (fabs(oldK - _wbKelvin) > 1e-6 || oldAuto != _isAuto) {
            _wbGradient.value = _currentValue;
            [self updateLiveValueText];
            [self updateAutoButtonStyle];
            [self updatePresetHighlights];
        }
    }
}

- (void)syncTintStateFromCamera:(CMCameraState *)state {
    if (!state || _activeSlot != CMTopParamSlotWB) return;
    if (self.isDragging) return;
    BOOL available = state.hasTintRange;
    BOOL changed = (_tintAvailable != available);
    if (available) {
        double lo = (double)state.tintMin;
        double hi = (double)state.tintMax;
        if (lo > hi) { double t = lo; lo = hi; hi = t; }
        NSArray<NSNumber *> *presets = [self defaultTintPresetsMin:lo max:hi];
        double val = [self clamp:(double)state.tint lo:lo hi:hi];
        BOOL rangeChanged = changed || fabs(_tintMin - lo) > 0.001 || fabs(_tintMax - hi) > 0.001 || ![_tintPresetValues isEqualToArray:presets];
        _tintAvailable = YES;
        _tintMin = lo;
        _tintMax = hi;
        _tintValue = val;
        _tintAuto = state.tintAuto;
        _tintPresetValues = presets;
        _tintPresetTitles = [self titlesForValues:presets slot:CMTopParamSlotWB];
        if (rangeChanged) {
            if (_wbSubMode == CMWBSubModeTint) {
                [self applyWBSubModeToCurrentState];
                [self configureWBGradientForCurrentState];
                [self refreshPresetsForCurrentSubMode];
                [self applyModeVisibility];
                [self updateLiveValueText];
                [self updateAutoButtonStyle];
                [self updatePresetHighlights];
                [self layoutEditorContent];
            }
        } else if (_wbSubMode == CMWBSubModeTint) {
            double oldVal = _currentValue;
            BOOL oldAuto = _isAuto;
            _currentValue = _tintValue;
            _isAuto = _tintAuto;
            if (fabs(oldVal - _currentValue) > 1e-6 || oldAuto != _isAuto) {
                _wbGradient.value = _currentValue;
                [self updateLiveValueText];
                [self updateAutoButtonStyle];
                [self updatePresetHighlights];
            }
        }
    } else {
        BOOL wasTint = (_wbSubMode == CMWBSubModeTint);
        _tintAvailable = NO;
        if (wasTint) {
            _wbSubMode = CMWBSubModeTemperature;
            [self applyWBSubModeToCurrentState];
            [self configureWBGradientForCurrentState];
            [self refreshPresetsForCurrentSubMode];
            [self applyModeVisibility];
            [self updateLiveValueText];
            [self updateAutoButtonStyle];
            [self updatePresetHighlights];
            [self layoutEditorContent];
        }
    }
    [self updateSegmentEnablement];
}

#pragma mark - WB sub-mode helpers

- (void)applyWBSubModeToCurrentState {
    if (_wbSubMode == CMWBSubModeTint) {
        _minValue = MIN(_tintMin, _tintMax);
        _maxValue = MAX(_tintMin, _tintMax);
        _stepValue = 1.0;
        if (_rangeUnavailable) {
            _currentValue = NAN;
        } else {
            _currentValue = [self snap:_tintValue lo:_minValue hi:_maxValue step:1.0];
        }
        _isAuto = _tintAuto;
        _presetValues = _tintPresetValues ?: @[];
        _presetTitles = _tintPresetTitles ?: @[];
    } else {
        _minValue = _wbMin;
        _maxValue = _wbMax;
        _stepValue = _wbStep;
        _currentValue = _rangeUnavailable ? NAN : _wbKelvin;
        _isAuto = _wbAuto;
        _presetValues = _wbPresetValues ?: @[];
        _presetTitles = _wbPresetTitles ?: @[];
    }
}

- (void)refreshPresetsForCurrentSubMode {
    if (_mode != CMWheelModeWB) return;
    _presetValues = (_wbSubMode == CMWBSubModeTint) ? (_tintPresetValues ?: @[]) : (_wbPresetValues ?: @[]);
    _presetTitles = (_wbSubMode == CMWBSubModeTint) ? (_tintPresetTitles ?: @[]) : (_wbPresetTitles ?: @[]);
    [self rebuildPresetButtons];
}

- (void)configureWBGradientForCurrentState {
    if (_mode != CMWheelModeWB) return;
    _wbGradient.mode = (_wbSubMode == CMWBSubModeTint) ? CMWBGradientModeTint : CMWBGradientModeTemperature;
    _wbGradient.minValue = _minValue;
    _wbGradient.maxValue = _maxValue;
    _wbGradient.stepValue = _stepValue;
    if (isfinite(_currentValue)) {
        [_wbGradient setValue:_currentValue animated:NO];
    }
}

- (void)configureRulerForCurrentSlot {
    if (_mode == CMWheelModeISO) {
        [_ruler configureWithMapping:CMRulerMappingLinear minValue:_minValue maxValue:_maxValue stepValue:_stepValue value:isfinite(_currentValue) ? _currentValue : _minValue];
    } else if (_mode == CMWheelModeShutter) {
        if (_shutterModeInternal == CMShutterDisplayModeSpeed) {
            [_ruler configureWithMapping:CMRulerMappingLog minValue:_shutterSpeedMinDen maxValue:_shutterSpeedMaxDen stepValue:0.0 value:_currentValue];
        } else {
            [_ruler configureWithMapping:CMRulerMappingAngle minValue:_shutterAngleMin maxValue:_shutterAngleMax stepValue:0.5 value:_currentValue];
        }
    }
}

#pragma mark - Discrete FPS / Shutter / Lens Configuration

- (void)configureForDiscreteFPSWithOptions:(NSArray<CMShootingFrameRateOption *> *)options
                                currentNum:(uint32_t)curNum
                                currentDen:(uint32_t)curDen
                               isRecording:(BOOL)isRecording {
    _mode = CMWheelModeDiscreteFPS;
    _activeSlot = CMTopParamSlotFPS;
    _lensPickerMode = NO;
    _rangeUnavailable = NO;
    _supportsAuto = NO;
    _isAuto = NO;
    _fpsRecordingLocked = isRecording;
    _activeFPSNum = curNum;
    _activeFPSDen = (curDen > 0) ? curDen : 1;
    _fpsOptions = [options copy] ?: @[];

    NSMutableArray<NSString *> *titles = [NSMutableArray array];
    NSMutableArray<NSNumber *> *vals = [NSMutableArray array];
    for (CMShootingFrameRateOption *opt in _fpsOptions) {
        [titles addObject:(opt.displayLabel.length ? opt.displayLabel : [NSString stringWithFormat:@"%.2f", opt.value])];
        [vals addObject:@(opt.value)];
    }
    _presetTitles = titles;
    _presetValues = vals;
    _currentValue = (curDen > 0) ? ((double)curNum / (double)curDen) : (double)curNum;
    _discreteHintLabel.text = CML(@"wheel.fps_locked_recording");
    [self commitConfigurationForSlot:CMTopParamSlotFPS];
}

- (void)configureForShutterWithMode:(CMShutterDisplayMode)mode
                           speedDen:(uint32_t)speedDen
                              angle:(float)angle
                             isAuto:(BOOL)isAuto
                 availableSpeedDens:(NSArray<NSNumber *> *)speedDens
                    availableAngles:(NSArray<NSNumber *> *)angles {
    _mode = CMWheelModeShutter;
    _activeSlot = CMTopParamSlotShutter;
    _lensPickerMode = NO;
    _rangeUnavailable = NO;
    _supportsAuto = YES;
    _shutterModeInternal = (mode == CMShutterDisplayModeSpeed) ? CMShutterDisplayModeSpeed : CMShutterDisplayModeAngle;
    _shutterDisplayMode = _shutterModeInternal;
    _shutterAuto = isAuto;
    _isAuto = isAuto;

    NSNumber *minDenN = speedDens.firstObject;
    NSNumber *maxDenN = speedDens.lastObject;
    double minDen = minDenN ? minDenN.doubleValue : 1.0;
    double maxDen = maxDenN ? maxDenN.doubleValue : 8000.0;
    if (maxDen < minDen) { double t = minDen; minDen = maxDen; maxDen = t; }
    minDen = MAX(1.0, minDen);
    maxDen = MAX(minDen + 0.001, MIN(8000.0, maxDen));
    _shutterSpeedMinDen = minDen;
    _shutterSpeedMaxDen = maxDen;

    NSNumber *minAngN = angles.firstObject;
    NSNumber *maxAngN = angles.lastObject;
    double minAng = minAngN ? minAngN.doubleValue : 11.25;
    double maxAng = maxAngN ? maxAngN.doubleValue : 360.0;
    if (maxAng < minAng) { double t = minAng; minAng = maxAng; maxAng = t; }
    minAng = MAX(11.25, minAng);
    maxAng = MIN(360.0, MAX(minAng + 0.5, maxAng));
    _shutterAngleMin = minAng;
    _shutterAngleMax = maxAng;

    double den = (speedDen > 0) ? (double)speedDen : 48.0;
    _shutterSpeedDenValue = fmax(_shutterSpeedMinDen, fmin(_shutterSpeedMaxDen, den));
    double ang = (angle > 0.1f) ? (double)angle : 180.0;
    ang = fmax(_shutterAngleMin, fmin(_shutterAngleMax, ang));
    ang = [self snap:ang lo:_shutterAngleMin hi:_shutterAngleMax step:0.5];
    _shutterAngle = fmax(_shutterAngleMin, fmin(_shutterAngleMax, ang));

    _currentValue = (_shutterModeInternal == CMShutterDisplayModeSpeed) ? _shutterSpeedDenValue : _shutterAngle;
    _shutterSegment.selectedIndex = (_shutterModeInternal == CMShutterDisplayModeSpeed) ? 1 : 0;
    _presetValues = @[];
    _presetTitles = @[];
    [self configureRulerForCurrentSlot];
    [self commitConfigurationForSlot:CMTopParamSlotShutter];
}

- (void)configureForLensPickerWithLenses:(NSArray<CMCameraLens *> *)lenses
                          activeCameraId:(nullable NSString *)activeCameraId
                            isLensLocked:(BOOL)isLensLocked
                              zoomFactor:(float)zoomFactor
                                 zoomMin:(float)zoomMin
                                 zoomMax:(float)zoomMax
                            opticalStops:(NSArray<NSNumber *> *)opticalStops {
    _mode = CMWheelModeLens;
    _activeSlot = CMTopParamSlotLens;
    _lensPickerMode = YES;
    _rangeUnavailable = NO;
    _supportsAuto = NO;
    _isAuto = NO;
    _isLensLocked = isLensLocked;
    _dynamicLenses = [lenses copy] ?: @[];
    _activeLensCameraId = [activeCameraId copy];

    NSMutableArray<NSString *> *titles = [NSMutableArray array];
    NSMutableArray<NSNumber *> *vals = [NSMutableArray array];
    _hasAutoChip = (_dynamicLenses.count > 1);
    if (_hasAutoChip) {
        [titles addObject:CML(@"lens.auto_switch_chip")];
        [vals addObject:@(0.0)];
    }
    for (CMCameraLens *lens in _dynamicLenses) {
        [titles addObject:(lens.displayName.length ? lens.displayName : lens.displayLabel)];
        [vals addObject:@(lens.opticalZoomFactor > 0.05f ? lens.opticalZoomFactor : 1.0f)];
    }
    _presetTitles = titles;
    _presetValues = vals;

    [_zoomRulerView configureMinZoom:zoomMin maxZoom:zoomMax opticalStops:opticalStops];
    _currentValue = fmax(zoomMin, fmin(zoomMax, zoomFactor));
    [_zoomRulerView setZoomFromUserAction:(float)_currentValue animated:NO];
    [self updateZoomCenterReadout];
    [self commitConfigurationForSlot:CMTopParamSlotLens];
}

- (void)syncLensStateFromCamera:(CMCameraState *)state isLensLocked:(BOOL)isLensLocked {
    if (!_lensPickerMode || !state) return;
    if (_suppressReadback) return;
    BOOL lensChanged = _isLensLocked != isLensLocked || ![(_activeLensCameraId ?: @"") isEqualToString:(state.activeCameraId ?: @"")];
    _isLensLocked = isLensLocked;
    if (lensChanged) _activeLensCameraId = [state.activeCameraId copy];

    [_zoomRulerView configureMinZoom:state.currentZoomMin
                             maxZoom:state.currentZoomMax
                        opticalStops:(state.isFrontCameraActive ? @[@1.0] : state.rearOpticalZoomStops)];

    float readbackGlobalZoom = state.globalZoomFactor;
    if (!lensChanged && fabs(readbackGlobalZoom-_currentValue) < .0001) return;
    if (!_zoomRulerView.isInteracting && !_zoomInteractionActive && readbackGlobalZoom > 0.1f) {
        _currentValue = readbackGlobalZoom;
        // Single animated readback call (contract P1-13 §12).
        [_zoomRulerView setZoomFromCamera:readbackGlobalZoom animated:YES];
    }
    [self updateZoomCenterReadout];
    if (lensChanged) [self updatePresetHighlights];
}

- (void)updateZoomDigits {
    NSString *value = [NSString stringWithFormat:@"%.2fx", _currentValue];
    if (![_zoomCenterReadoutLabel.text isEqualToString:value]) _zoomCenterReadoutLabel.text = value;
}

- (void)updateZoomCenterReadout {
    [self updateZoomDigits];

    CMCameraLens *activeLens = nil;
    for (CMCameraLens *l in _dynamicLenses) {
        if (_activeLensCameraId.length && [l.cameraId isEqualToString:_activeLensCameraId]) {
            activeLens = l;
            break;
        }
    }
    NSString *lensDesc = @"--";
    if (activeLens) {
        if (activeLens.isFront) {
            lensDesc = CML(@"lens.front_camera");
        } else if (activeLens.equivalentFocalLengthMm > 0) {
            NSString *kindName = (activeLens.lensKind == CMCameraLensKindUltraWide) ? CML(@"lens.ultra_wide")
                : ((activeLens.lensKind == CMCameraLensKindTelephoto) ? CML(@"lens.tele") : CML(@"lens.wide"));
            lensDesc = [NSString stringWithFormat:@"%@ · %umm", kindName, activeLens.equivalentFocalLengthMm];
        } else {
            lensDesc = activeLens.displayLabel;
        }
    }
    NSString *modeTag = (activeLens && activeLens.isFront)
        ? @""
        : [NSString stringWithFormat:@"\n%@", _isLensLocked ? CML(@"lens.mode_locked") : CML(@"lens.mode_auto")];
    _zoomCenterLensBadge.text = [NSString stringWithFormat:@"%@%@", lensDesc, modeTag];
}

#pragma mark - commitConfigurationForSlot

- (void)commitConfigurationForSlot:(CMTopParamSlot)slot {
    BOOL sameSlot = (_configuredSlot == slot);
    _configuredSlot = slot;
    _editorWidth = [self computedEditorWidth];
    _titleLabel.text = [self titleForCurrentMode];

    if (_mode == CMWheelModeWB) {
        _wbSegment.selectedIndex = (_wbSubMode == CMWBSubModeTint) ? 1 : 0;
        [self updateSegmentEnablement];
    }
    [self rebuildPresetButtons];
    [self applyModeVisibility];
    [self updateAutoButtonStyle];
    [self updateLiveValueText];
    [self layoutEditorContent];

    if (!self.isHidden) {
        if (_closing || !_editorVisible || !sameSlot) [self startOpenAnimationFromCurrentState];
    } else {
        _pendingOpenAnimation = YES;
        _editorPanel.hidden = YES;
        _editorPanel.userInteractionEnabled = YES;
    }
}

#pragma mark - Visibility / Animation (P1-5 / P1-6)

- (void)setHidden:(BOOL)hidden {
    if (hidden) {
        // P1-13 rule 10: visibility change finishes any in-flight continuous interaction once.
        [_ruler finishInteractionIfNeeded];
        [_wbGradient finishInteractionIfNeeded];
        [_zoomRulerView endInteractionIfNeeded];
        if (_closing) return;
        if (_editorVisible && self.window != nil) {
            [self startCloseAnimation];
            return;
        }
        // Immediate hide (never shown or off-window).
        [self stopPanelAnimationAndFreeze];
        _pendingOpenAnimation = NO;
        _editorVisible = NO;
        _closing = NO;
        _editorPanel.hidden = YES;
        _editorPanel.userInteractionEnabled = YES;
        CMTopBarView *tb = [self resolvedTopBar];
        if (tb && tb.editorChromeSlot != CMTopParamSlotNone) {
            [tb setParameterEditorActiveSlot:CMTopParamSlotNone animated:NO];
        }
        [super setHidden:YES];
        return;
    }
    [super setHidden:NO];
    if (self.bounds.size.width >= 1.0 && self.bounds.size.height >= 1.0) {
        [self layoutIfNeeded];
        // layoutSubviews may already have consumed the pending open.
        if (_closing || _pendingOpenAnimation) {
            [self startOpenAnimationFromCurrentState];
        }
    }
    // Otherwise layoutSubviews will start the pending open once bounds are valid.
}

- (CGRect)presentationFrameOfPanel {
    CALayer *pl = _editorPanel.layer.presentationLayer;
    if (!pl) return _editorPanel.frame;
    CGRect b = pl.bounds;
    CGPoint pos = pl.position;
    CGFloat ax = pl.anchorPoint.x;
    CGFloat ay = pl.anchorPoint.y;
    return CGRectMake(pos.x - b.size.width * ax, pos.y - b.size.height * ay, b.size.width, b.size.height);
}

- (void)stopPanelAnimationAndFreeze {
    [_panelLink invalidate];
    _panelLink = nil;
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    if (!self.window && _panelLink) [self finishPanelTransition];
}

// Moving the bounds origin together with the layer position reveals the
// strip in place. Ruler ticks and text never travel across the display.
- (void)setPanelClip:(CGRect)clip {
    _editorPanel.bounds = clip;
    _editorPanel.center = CGPointMake(CGRectGetMidX(clip), CGRectGetMidY(clip));
}

- (void)revealControls:(BOOL)fresh {
    if (fresh) {
        _headerContainer.alpha = 0;
        _contentContainer.alpha = 0;
    }
    [UIView animateWithDuration:UIAccessibilityIsReduceMotionEnabled() ? .10 : kCMEditorControlsInSec
                          delay:0
                        options:UIViewAnimationOptionBeginFromCurrentState |
                                UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                     animations:^{
        self->_headerContainer.alpha = 1;
        self->_contentContainer.alpha = 1;
    } completion:nil];
}

// Short-lived UI clock. Do not present the last Metal video frame on UI ticks.
- (void)transitionToClip:(CGRect)clip {
    _fadeOnly = UIAccessibilityIsReduceMotionEnabled();
    _clipStart = _editorPanel.bounds;
    _clipEnd = clip;
    _clipTime = CACurrentMediaTime();
    _clipOpacity = _editorPanel.alpha;
    if (_fadeOnly && !_closing) [self setPanelClip:clip];
    if (!self.window) { [self finishPanelTransition]; return; }
    _panelLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(stepPanel:)];
    _panelLink.preferredFramesPerSecond = 120;
    [_panelLink addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
}

- (void)stepPanel:(CADisplayLink *)link {
    if (link != _panelLink) return;
    double duration = _fadeOnly ? .10 : (_closing ? kCMEditorCloseSec : kCMEditorOpenSec);
    double t = MAX(0,(link.targetTimestamp-_clipTime)/duration);
    if (t >= 1) { [self finishPanelTransition]; return; }
    double u = 1-t;
    CGFloat left = _closing ? u*u : u*u*u;
    if (!_fadeOnly) {
        CGRect a = _clipStart, b = _clipEnd;
        [self setPanelClip:CGRectMake(b.origin.x+(a.origin.x-b.origin.x)*left,
                                      b.origin.y+(a.origin.y-b.origin.y)*left,
                                      b.size.width+(a.size.width-b.size.width)*left,
                                      b.size.height+(a.size.height-b.size.height)*left)];
    }
    _editorPanel.alpha = _closing ? _clipOpacity*u : 1-(1-_clipOpacity)*left;
}

- (void)finishPanelTransition {
    [self stopPanelAnimationAndFreeze];
    if (!_closing) {
        [self setPanelClip:[self editorFrameForSlot:_activeSlot]];
        _editorPanel.alpha = 1;
        return;
    }
    _closing = NO;
    _editorVisible = NO;
    _editorPanel.hidden = YES;
    _editorPanel.alpha = 0;
    _editorPanel.userInteractionEnabled = YES;
    _wbGradient.hidden = YES;
    [_wbGradient stopSweepAnimation];
    [super setHidden:YES];
}

- (void)startOpenAnimationFromCurrentState {
    BOOL resuming = _editorVisible || _closing;
    CGRect start = resuming ? [self presentationFrameOfPanel] : [self slotFrameForSlot:_activeSlot];
    CGRect target = [self editorFrameForSlot:_activeSlot];
    _closing = NO;
    _editorVisible = YES;
    _pendingOpenAnimation = NO;
    [[self resolvedTopBar] setParameterEditorActiveSlot:_activeSlot animated:!UIAccessibilityIsReduceMotionEnabled()];
    [self stopPanelAnimationAndFreeze];
    _editorPanel.hidden = NO;
    _editorPanel.userInteractionEnabled = YES;
    if (!resuming) _editorPanel.alpha = 1;
    [self setPanelClip:start];
    [self transitionToClip:target];
    [self revealControls:!resuming];
    if (_mode == CMWheelModeWB && !_rangeUnavailable && !UIAccessibilityIsReduceMotionEnabled()) {
        [_wbGradient playSweepAnimation];
    }
}

- (void)startCloseAnimation {
    if (!_editorVisible || _closing) return;
    _closing = YES;

    CGRect cur = [self presentationFrameOfPanel];
    [self stopPanelAnimationAndFreeze];
    [self setPanelClip:cur];
    _editorPanel.userInteractionEnabled = NO;

    CMTopBarView *tb = [self resolvedTopBar];
    [tb setParameterEditorActiveSlot:CMTopParamSlotNone animated:!UIAccessibilityIsReduceMotionEnabled()];

    CGRect target = [self slotFrameForSlot:_activeSlot];
    [self transitionToClip:target];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    if (W < 1.0 || H < 1.0) return;
    _editorWidth = [self computedEditorWidth];
    [self layoutEditorContent];
    if (_editorVisible && !_closing) {
        // Keep panel frame in sync with layout unless an animation is in flight.
        if (!_panelLink) {
            BOOL hasLayerAnim = (_editorPanel.layer.animationKeys.count > 0);
            if (!hasLayerAnim) {
                [self setPanelClip:[self editorFrameForSlot:_activeSlot]];
            }
        }
    } else if (self.isHidden == NO && _pendingOpenAnimation && !_closing) {
        [self startOpenAnimationFromCurrentState];
    }
}

#pragma mark - Layout Content

- (NSString *)titleForCurrentMode {
    switch (_mode) {
        case CMWheelModeISO:         return CML(@"wheel.title.iso");
        case CMWheelModeWB:          return CML(@"wheel.title.wb");
        case CMWheelModeDiscreteFPS: return CML(@"wheel.title.record_fps");
        case CMWheelModeShutter:     return CML(@"param.shutter");
        case CMWheelModeLens:        return CML(@"wheel.title.lens");
        case CMWheelModeNone:
        default:                     return @"";
    }
}

- (void)applyModeVisibility {
    BOOL iso = (_mode == CMWheelModeISO);
    BOOL wb = (_mode == CMWheelModeWB);
    BOOL fps = (_mode == CMWheelModeDiscreteFPS);
    BOOL shutter = (_mode == CMWheelModeShutter);
    BOOL lens = (_mode == CMWheelModeLens);

    _titleLabel.hidden = !fps || _editorWidth < 480;
    _liveValueLabel.hidden = lens || wb;
    _leadingFade.hidden = _trailingFade.hidden = YES;
    _autoButton.hidden = !(_supportsAuto && (iso || wb || shutter));
    _doneButton.hidden = NO;

    _presetScrollView.hidden = (_presetButtons.count == 0);
    _ruler.hidden = !(iso || shutter);
    _wbGradient.hidden = !wb;
    _shutterSegment.hidden = !shutter;
    _wbSegment.hidden = !wb;
    _discreteHintLabel.hidden = !(fps && _fpsRecordingLocked);
    _zoomCenterReadoutLabel.hidden = !lens;
    _zoomCenterLensBadge.hidden = !lens;
    _zoomRulerView.hidden = !lens;
    _placeholderLabel.hidden = !(lens && _dynamicLenses.count == 0 && _presetButtons.count == 0);

    BOOL disabled = _rangeUnavailable;
    _ruler.enabled = !disabled;
    _ruler.alpha = disabled ? 0.40 : 1.0;
    _wbGradient.enabled = !disabled;
    _wbGradient.alpha = disabled ? 0.40 : 1.0;
    _presetScrollView.alpha = disabled ? 0.40 : 1.0;
    _presetScrollView.userInteractionEnabled = !disabled;
    _autoButton.enabled = !disabled;
    _autoButton.alpha = disabled ? 0.40 : 1.0;
    _shutterSegment.enabled = !disabled;
    _shutterSegment.alpha = disabled ? 0.40 : 1.0;
    _wbSegment.enabled = !disabled;
    _wbSegment.alpha = disabled ? 0.40 : 1.0;
    _discreteHintLabel.textColor = [CMTheme textSecondaryColor];

    _titleLabel.text = [self titleForCurrentMode];

    // Placeholder text for empty lens list
    _placeholderLabel.text = CML(@"wheel.title.lens");
}

- (void)updateSegmentEnablement {
    if (_mode != CMWheelModeWB) return;
    BOOL tintOK = (_tintAvailable && !_rangeUnavailable);
    [_wbSegment setEnabled:tintOK forSegmentAtIndex:1];
    [_wbSegment setEnabled:!_rangeUnavailable forSegmentAtIndex:0];
    _wbSegment.selectedIndex = (_wbSubMode == CMWBSubModeTint) ? 1 : 0;
    [_wbSegment setNeedsDisplay];
}

- (void)layoutPresetScrollViewInFrame:(CGRect)frame
                        minChipWidth:(CGFloat)minChipW
                                 gap:(CGFloat)gap {
    _presetScrollView.frame = frame;
    CGFloat fadeW = MIN(frame.size.width*.2, 30);
    _leadingFade.frame = CGRectMake(frame.origin.x,frame.origin.y,fadeW,frame.size.height);
    _trailingFade.frame = CGRectMake(CGRectGetMaxX(frame)-fadeW,frame.origin.y,fadeW,frame.size.height);
    CGFloat viewportW = MAX(0.0, CGRectGetWidth(frame));
    CGFloat chipH = MAX(0.0, CGRectGetHeight(frame));
    NSUInteger count = _presetButtons.count;
    if (count == 0) {
        _presetScrollView.contentSize = CGSizeMake(0.0, chipH);
        _presetScrollView.contentOffset = CGPointZero;
        return;
    }

    UIFont *chipFont = [UIFont monospacedDigitSystemFontOfSize:(_mode == CMWheelModeDiscreteFPS ? 17 : (_editorWidth >= 720 ? 15 : 13)) weight:UIFontWeightMedium];
    NSDictionary *chipAttrs = @{NSFontAttributeName: chipFont};
    CGFloat totalNatural = 0.0;
    for (UIButton *b in _presetButtons) {
        NSString *title = [b titleForState:UIControlStateNormal] ?: @"";
        CGSize sz = [title sizeWithAttributes:chipAttrs];
        CGFloat naturalW = MAX(minChipW, ceil(sz.width) + 16.0);
        ((CMChoiceButton *)b).preferredWidth = naturalW;
        totalNatural += naturalW;
        b.titleLabel.font = chipFont;
    }

    CGFloat totalGaps = gap * (CGFloat)(count - 1);
    CGFloat extra = MAX(0.0, viewportW - totalNatural - totalGaps);
    CGFloat extraPerButton = floor(extra / (CGFloat)count);
    CGFloat remainder = extra - extraPerButton * (CGFloat)count;
    CGFloat x = 0.0;
    for (NSUInteger i = 0; i < count; i++) {
        UIButton *b = _presetButtons[i];
        CGFloat naturalW = ((CMChoiceButton *)b).preferredWidth;
        CGFloat bw = naturalW + extraPerButton + ((CGFloat)i < remainder ? 1.0 : 0.0);
        b.frame = CGRectMake(floor(x), 0.0, floor(bw), chipH);
        x += floor(bw) + gap;
    }
    CGFloat contentW = MAX(0.0, x - gap);
    _presetScrollView.contentSize = CGSizeMake(contentW, chipH);
    [self scrollViewDidScroll:_presetScrollView];
    CGFloat maxOffset = MAX(0.0, contentW - viewportW);
    if (_revealSelectedFPS && viewportW > 0 && chipH > 0) {
        _revealSelectedFPS = NO;
        for (NSUInteger i = 0; i < count && i < _fpsOptions.count; i++) {
            CMShootingFrameRateOption *option = _fpsOptions[i];
            if (fabs(option.value - _currentValue) >= 0.015) continue;
            CGFloat center = CGRectGetMidX(_presetButtons[i].frame);
            _presetScrollView.contentOffset = CGPointMake(MIN(maxOffset, MAX(0, center - viewportW / 2)), 0);
            break;
        }
    }
    CGFloat currentX = _presetScrollView.contentOffset.x;
    if (currentX < 0.0 || currentX > maxOffset) {
        _presetScrollView.contentOffset = CGPointMake(MIN(MAX(0.0, currentX), maxOffset), 0.0);
    }
}

- (void)scrollViewDidScroll:(UIScrollView *)scroll {
    CGFloat end = scroll.contentSize.width - scroll.bounds.size.width;
    BOOL none = scroll.hidden || end <= .5 || scroll.bounds.size.width < 1;
    BOOL hideLeft = none || scroll.contentOffset.x <= .5;
    BOOL hideRight = none || scroll.contentOffset.x >= end-.5;
    if (hideLeft == _leadingFade.hidden && hideRight == _trailingFade.hidden) return;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    _leadingFade.hidden = hideLeft;
    _trailingFade.hidden = hideRight;
    [CATransaction commit];
}

- (void)layoutEditorContent {
    CGFloat EW = _editorWidth > 0 ? _editorWidth : [self computedEditorWidth];
    CGFloat EH = self.bounds.size.height > 0 ? self.bounds.size.height : kCMTopParamHeight;
    BOOL wide = EW >= 720, fps = _mode == CMWheelModeDiscreteFPS;
    BOOL iso = _mode == CMWheelModeISO, lens = _mode == CMWheelModeLens;
    BOOL shutter = _mode == CMWheelModeShutter;
    CGFloat pad = wide ? 12 : 6, gap = wide ? 10 : 6;
    CGFloat top = MAX(3, MIN(8, floor((EH-96)/2)));
    CGFloat full = EH-2*top, row = (full-8)/2, bottom = top+row+8;
    CGFloat side = MIN(116, MAX(62, floor(EW*.15)));
    CGFloat actionX = EW-pad-side;
    CGFloat start = (iso || lens || (fps && EW < 480)) ? pad : pad+side+gap;
    CGFloat width = MAX(1, actionX-gap-start);
    CGFloat chipH = fps ? MIN(66, full-(_discreteHintLabel.hidden ? 0 : 22)) : row;
    CGFloat chipY = fps ? floor((EH-chipH-(_discreteHintLabel.hidden ? 0 : 22))/2) : top;
    CGRect upper = CGRectMake(start,chipY,width,chipH);
    CGRect lower = CGRectMake(start,bottom,width,row);
    _panelFinish.frame = CGRectMake(0,0,EW,EH);
    _headerContainer.frame = CGRectMake(0,0,EW,EH);
    _contentContainer.frame = CGRectMake(0,0,actionX-gap,EH);
    _bottomDivider.frame = CGRectMake(0,EH-1.5,EW,1.5);
    _autoButton.frame = CGRectMake(actionX,top,side,row);
    _doneButton.frame = CGRectMake(actionX,fps ? chipY : bottom,side,chipH);
    if (iso && _autoButton.hidden) _doneButton.frame = CGRectMake(actionX,top,side,full);
    _titleLabel.hidden = !fps || EW < 480;
    _titleLabel.textAlignment = NSTextAlignmentCenter;
    _titleLabel.font = [UIFont systemFontOfSize:14 weight:UIFontWeightMedium];
    _titleLabel.adjustsFontSizeToFitWidth = YES;
    _titleLabel.minimumScaleFactor = .72;
    _titleLabel.frame = CGRectMake(pad, floor(EH/2)-25,side,20);
    _liveValueLabel.textAlignment = NSTextAlignmentCenter;
    _liveValueLabel.hidden = lens || (fps && EW < 480) || _mode == CMWheelModeWB;
    _liveValueLabel.font = [UIFont monospacedDigitSystemFontOfSize:shutter ? 23 : 18 weight:UIFontWeightSemibold];
    _liveValueLabel.frame = CGRectMake(start,shutter ? top+1 : bottom,width,shutter ? 30 : 23);
    if (!shutter) [self layoutPresetScrollViewInFrame:upper minChipWidth:fps ? 60 : 52 gap:wide ? 8 : 5];
    CGRect modes = CGRectMake(pad,top,side,full);
    if (shutter) {
        _shutterSegment.frame = modes;
        _ruler.frame = CGRectMake(start,top,width,full);
    } else if (iso) {
        _ruler.frame = lower;
    } else if (fps) {
        _liveValueLabel.frame = CGRectMake(pad,floor(EH/2)-4,side,26);
        _discreteHintLabel.frame = CGRectMake(start,chipY+chipH,width,22);
    } else if (lens) {
        _placeholderLabel.frame = upper;
        _zoomRulerView.frame = lower;
        _zoomCenterReadoutLabel.textAlignment = NSTextAlignmentCenter;
        _zoomCenterReadoutLabel.backgroundColor = [CMTheme chromeBgColor];
        _zoomCenterReadoutLabel.frame = CGRectMake(start+width/2-39,bottom+1,78,22);
        _zoomCenterLensBadge.textAlignment = NSTextAlignmentCenter;
        _zoomCenterLensBadge.font = [UIFont systemFontOfSize:wide ? 12 : 11 weight:UIFontWeightMedium];
        _zoomCenterLensBadge.numberOfLines = 2;
        _zoomCenterLensBadge.frame = CGRectMake(actionX,top,side,row);
    } else {
        _wbSegment.frame = modes;
        _wbGradient.frame = lower;
    }
}

#pragma mark - Presets & Styling

- (void)rebuildPresetButtons {
    for (UIButton *b in _presetButtons) {
        [b removeFromSuperview];
    }
    NSMutableArray<UIButton *> *arr = [NSMutableArray array];
    for (NSUInteger i = 0; i < _presetTitles.count; i++) {
        UIButton *b = [[CMChoiceButton alloc] initWithFrame:CGRectZero];
        b.tag = (NSInteger)i;
        b.backgroundColor = [CMTheme surfaceColor];
        b.layer.cornerRadius = 3.0;
        b.layer.borderWidth = kCMHairlineWidth;
        b.layer.borderColor = [CMTheme hairlineColor].CGColor;
        b.titleLabel.font = [CMTheme telemetryFont];
        b.titleLabel.adjustsFontSizeToFitWidth = YES;
        b.titleLabel.minimumScaleFactor = 0.75;
        [b setTitle:_presetTitles[i] forState:UIControlStateNormal];
        [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
        [b addTarget:self action:@selector(handlePresetTap:) forControlEvents:UIControlEventTouchUpInside];
        if (_mode != CMWheelModeLens) CMAttachPressFeedback(b);
        [_presetScrollView addSubview:b];
        [arr addObject:b];
    }
    _presetButtons = arr;
    _revealSelectedFPS = (_mode == CMWheelModeDiscreteFPS);
    _presetScrollView.contentOffset = CGPointZero;
    [self updatePresetHighlights];
}

- (void)applyChipSelected:(UIButton *)b selected:(BOOL)selected {
    if (b.selected == selected) return;
    b.selected = selected;
    if (selected) {
        b.backgroundColor = [CMTheme surfaceHighlightColor];
        b.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
        [b setTitleColor:[CMTheme selectedInkColor] forState:UIControlStateNormal];
    } else {
        b.backgroundColor = [CMTheme surfaceColor];
        b.layer.borderColor = [CMTheme hairlineColor].CGColor;
        [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    }
}

- (void)updatePresetHighlights {
    if (_mode == CMWheelModeLens) {
        NSUInteger offset = _hasAutoChip ? 1 : 0;
        if (_hasAutoChip && _presetButtons.count > 0) {
            UIButton *autoChip = _presetButtons[0];
            BOOL autoOn = !_isLensLocked;
            autoChip.backgroundColor = autoOn ? [CMTheme surfaceHighlightColor] : [CMTheme chromeBgColor];
            autoChip.layer.borderColor = autoOn ? [CMTheme selectedInkColor].CGColor : [CMTheme hairlineColor].CGColor;
            [autoChip setTitleColor:(autoOn ? [CMTheme selectedInkColor] : [CMTheme textSecondaryColor]) forState:UIControlStateNormal];
        }
        for (NSUInteger i = 0; i < _dynamicLenses.count && (i + offset) < _presetButtons.count; i++) {
            CMCameraLens *lens = _dynamicLenses[i];
            BOOL match = (_activeLensCameraId.length > 0 && [lens.cameraId isEqualToString:_activeLensCameraId]);
            [self applyChipSelected:_presetButtons[i + offset] selected:match];
        }
        return;
    }
    if (_mode == CMWheelModeDiscreteFPS) {
        for (NSUInteger i = 0; i < _presetButtons.count && i < _fpsOptions.count; i++) {
            CMShootingFrameRateOption *opt = _fpsOptions[i];
            BOOL match = (opt.num == _activeFPSNum && opt.den == ((_activeFPSDen > 0) ? _activeFPSDen : 1));
            if (!match) match = (fabs(opt.value - _currentValue) < 0.02);
            [self applyChipSelected:_presetButtons[i] selected:match];
        }
        return;
    }
    for (NSUInteger i = 0; i < _presetButtons.count && i < _presetValues.count; i++) {
        double pv = _presetValues[i].doubleValue;
        double tol;
        if (_mode == CMWheelModeISO) tol = MAX(0.5, _stepValue * 0.1);
        else if (_mode == CMWheelModeWB && _wbSubMode == CMWBSubModeTint) tol = 0.5;
        else tol = MAX(0.5, _stepValue * 0.5);
        BOOL match = (!_rulerActive && !_gradientActive && !_isAuto && isfinite(_currentValue) && fabs(pv - _currentValue) <= tol);
        [self applyChipSelected:_presetButtons[i] selected:match];
    }
}

- (void)updateAutoButtonStyle {
    BOOL enabled = _supportsAuto && !_rangeUnavailable;
    [_autoButton setTitle:CML(@"wheel.auto") forState:UIControlStateNormal];
    _autoButton.backgroundColor = _isAuto ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor];
    [_autoButton setTitleColor:(_isAuto ? [CMTheme selectedInkColor] : [CMTheme textSecondaryColor]) forState:UIControlStateNormal];
    _autoButton.layer.borderColor = _isAuto ? [CMTheme selectedInkColor].CGColor : [CMTheme hairlineColor].CGColor;
    _autoButton.enabled = enabled;
    _autoButton.alpha = enabled ? 1.0 : 0.40;
}

- (NSString *)formattedValue:(double)val {
    if (_rangeUnavailable || !isfinite(val)) return @"--";
    switch (_mode) {
        case CMWheelModeISO:
            return [NSString stringWithFormat:@"%.0f", val];
        case CMWheelModeWB: {
            if (_wbSubMode == CMWBSubModeTint) {
                long iv = lround(val);
                return (iv > 0) ? [NSString stringWithFormat:@"+%ld", iv] : [NSString stringWithFormat:@"%ld", iv];
            }
            return [NSString stringWithFormat:@"%.0fK", val];
        }
        case CMWheelModeShutter:
            if (_shutterModeInternal == CMShutterDisplayModeSpeed) {
                return [NSString stringWithFormat:@"1/%.0f", round(val)];
            }
            return CMFormatAngleDegrees(val);
        case CMWheelModeDiscreteFPS: {
            for (CMShootingFrameRateOption *opt in _fpsOptions) {
                if (opt.num == _activeFPSNum && opt.den == ((_activeFPSDen > 0) ? _activeFPSDen : 1)) {
                    return opt.displayLabel;
                }
            }
            return (fabs(val - round(val)) < 0.02) ? [NSString stringWithFormat:@"%.0f", val] : [NSString stringWithFormat:@"%.2f", val];
        }
        case CMWheelModeLens:
            return [NSString stringWithFormat:@"%.2fx", val];
        case CMWheelModeNone:
        default:
            return @"--";
    }
}

- (void)updateLiveValueText {
    NSString *text = [self formattedValue:_currentValue];
    if (_mode == CMWheelModeISO) text = [@"ISO " stringByAppendingString:text];
    if ([_liveValueLabel.text isEqualToString:text]) return;
    _liveValueLabel.text = text;
    if (_mode == CMWheelModeDiscreteFPS && !self.isDragging && !_closing) {
        _liveValueLabel.transform = CGAffineTransformMakeTranslation(0.0, 3.0);
        [UIView animateWithDuration:0.16
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                         animations:^{
            self->_liveValueLabel.transform = CGAffineTransformIdentity;
        } completion:nil];
    }
}

#pragma mark - Continuous Interaction Handlers

- (void)beginContinuousInteraction {
    _rulerActive = YES;
    if (_mode == CMWheelModeISO) [self updatePresetHighlights];
    _lastUpdateEmitTime = 0.0;
    if (_supportsAuto && _isAuto) {
        _isAuto = NO;
        if (_mode == CMWheelModeWB) {
            if (_wbSubMode == CMWBSubModeTint) _tintAuto = NO; else _wbAuto = NO;
        } else if (_mode == CMWheelModeShutter) {
            _shutterAuto = NO;
        }
        [self updateAutoButtonStyle];
    }
}

- (void)endContinuousInteraction {
    _rulerActive = NO;
    _gradientActive = NO;
    [self updatePresetHighlights];
}

- (void)handleRulerValueChanged:(double)value isFinal:(BOOL)isFinal {
    if (_rangeUnavailable) return;
    if (_mode == CMWheelModeISO) {
        double snapped = [self snap:value lo:_isoMin hi:_isoMax step:_isoStep];
        _currentValue = snapped;
        if (_isAuto) { _isAuto = NO; [self updateAutoButtonStyle]; }
        [self updateLiveValueText];
        if (isFinal) {
            _rulerActive = NO;
            [self emitCommitValue:snapped];
        } else {
            [self emitUpdateValue:snapped];
        }
    } else if (_mode == CMWheelModeShutter) {
        if (_shutterModeInternal == CMShutterDisplayModeSpeed) {
            double den = [self clamp:value lo:_shutterSpeedMinDen hi:_shutterSpeedMaxDen];
            _shutterSpeedDenValue = den;
            _currentValue = den;
        } else {
            double ang = [self snap:value lo:_shutterAngleMin hi:_shutterAngleMax step:0.5];
            _shutterAngle = ang;
            _currentValue = ang;
        }
        if (_isAuto) { _isAuto = NO; _shutterAuto = NO; [self updateAutoButtonStyle]; }
        [self updateLiveValueText];
        if (isFinal) {
            _rulerActive = NO;
            [self emitCommitValue:_currentValue];
        } else {
            [self emitUpdateValue:_currentValue];
        }
    }
}

- (void)handleWBGradientValueChanged:(double)value isFinal:(BOOL)isFinal {
    if (_rangeUnavailable || _mode != CMWheelModeWB) return;
    if (_wbSubMode == CMWBSubModeTint) {
        double snapped = [self snap:value lo:_tintMin hi:_tintMax step:1.0];
        _tintValue = snapped;
        _currentValue = snapped;
        if (_isAuto) { _isAuto = NO; _tintAuto = NO; [self updateAutoButtonStyle]; }
        [self updateLiveValueText];
        [self updatePresetHighlights];
        if (isFinal) {
            _gradientActive = NO;
            [self emitCommitValue:snapped];
        } else {
            [self emitUpdateValue:snapped];
        }
    } else {
        double snapped = [self snap:value lo:_wbMin hi:_wbMax step:_wbStep];
        _wbKelvin = snapped;
        _currentValue = snapped;
        if (_isAuto) { _isAuto = NO; _wbAuto = NO; [self updateAutoButtonStyle]; }
        [self updateLiveValueText];
        [self updatePresetHighlights];
        if (isFinal) {
            _gradientActive = NO;
            [self emitCommitValue:snapped];
        } else {
            [self emitUpdateValue:snapped];
        }
    }
}

- (void)emitUpdateValue:(double)value {
    CFTimeInterval now = CACurrentMediaTime();
    if (now - _lastUpdateEmitTime < kCMGenericEmitIntervalSec) return;
    _lastUpdateEmitTime = now;
    if ([self.delegate respondsToSelector:@selector(parameterWheel:didUpdateSlot:value:isAuto:)]) {
        [self.delegate parameterWheel:self didUpdateSlot:_activeSlot value:value isAuto:_isAuto];
    }
}

- (void)emitCommitValue:(double)value {
    _lastUpdateEmitTime = 0.0;
    _rulerActive = NO;
    _gradientActive = NO;
    if ([self.delegate respondsToSelector:@selector(parameterWheel:didCommitSlot:value:isAuto:)]) {
        [self.delegate parameterWheel:self didCommitSlot:_activeSlot value:value isAuto:_isAuto];
    }
    if ([self.delegate respondsToSelector:@selector(parameterWheel:didSelectSlot:value:displayLabel:)]) {
        [self.delegate parameterWheel:self didSelectSlot:_activeSlot value:value displayLabel:[self formattedValue:value]];
    }
}

#pragma mark - Actions

- (void)handleAutoTap {
    if (_rangeUnavailable || !_supportsAuto) return;
    _isAuto = !_isAuto;
    if (_mode == CMWheelModeWB) {
        if (_wbSubMode == CMWBSubModeTint) _tintAuto = _isAuto; else _wbAuto = _isAuto;
    } else if (_mode == CMWheelModeShutter) {
        _shutterAuto = _isAuto;
    }
    [self updateAutoButtonStyle];
    if ([self.delegate respondsToSelector:@selector(parameterWheel:didToggleAuto:forSlot:)]) {
        [self.delegate parameterWheel:self didToggleAuto:_isAuto forSlot:_activeSlot];
    }
}

- (void)handleDoneTap {
    if ([self.delegate respondsToSelector:@selector(parameterWheelDidDismiss:)]) {
        [self.delegate parameterWheelDidDismiss:self];
    }
}

- (void)handlePresetTap:(UIButton *)sender {
    if (_rangeUnavailable) return;

    if (_mode == CMWheelModeLens) {
        if (_hasAutoChip && sender.tag == 0) {
            _isLensLocked = NO;
            [self updateZoomCenterReadout];
            [self updatePresetHighlights];
            if ([self.delegate respondsToSelector:@selector(parameterWheelDidEnableAutoLensSwitching:)]) {
                [self.delegate parameterWheelDidEnableAutoLensSwitching:self];
            }
            return;
        }
        NSInteger lensIdx = sender.tag - (_hasAutoChip ? 1 : 0);
        if (lensIdx < 0 || (NSUInteger)lensIdx >= _dynamicLenses.count) return;
        CMCameraLens *lens = _dynamicLenses[(NSUInteger)lensIdx];
        _activeLensCameraId = [lens.cameraId copy];
        _isLensLocked = !lens.isFront;
        [self updateZoomCenterReadout];
        [self updatePresetHighlights];
        if ([self.delegate respondsToSelector:@selector(parameterWheel:didSelectLensCameraId:lockLens:)]) {
            [self.delegate parameterWheel:self didSelectLensCameraId:lens.cameraId lockLens:!lens.isFront];
        }
        return;
    }

    if (_mode == CMWheelModeDiscreteFPS) {
        if (_fpsRecordingLocked || sender.tag < 0 || (NSUInteger)sender.tag >= _fpsOptions.count) return;
        CMShootingFrameRateOption *opt = _fpsOptions[(NSUInteger)sender.tag];
        _activeFPSNum = opt.num;
        _activeFPSDen = opt.den;
        _currentValue = opt.value;
        [self updateLiveValueText];
        [self updatePresetHighlights];
        if ([self.delegate respondsToSelector:@selector(parameterWheel:didSelectShootingFPSNum:den:)]) {
            [self.delegate parameterWheel:self didSelectShootingFPSNum:opt.num den:opt.den];
        }
        if ([self.delegate respondsToSelector:@selector(parameterWheel:didSelectSlot:value:displayLabel:)]) {
            [self.delegate parameterWheel:self didSelectSlot:CMTopParamSlotFPS value:opt.value displayLabel:opt.displayLabel];
        }
        return;
    }

    if (sender.tag < 0 || (NSUInteger)sender.tag >= _presetValues.count) return;

    if (_mode == CMWheelModeISO) {
        double val = _presetValues[(NSUInteger)sender.tag].doubleValue;
        _currentValue = [self snap:val lo:_isoMin hi:_isoMax step:_isoStep];
        _isAuto = NO;
        [self updateAutoButtonStyle];
        [self updateLiveValueText];
        [self updatePresetHighlights];
        _ruler.value = _currentValue;
        [self emitCommitValue:_currentValue];
        return;
    }

    if (_mode == CMWheelModeWB) {
        double val = _presetValues[(NSUInteger)sender.tag].doubleValue;
        _isAuto = NO;
        if (_wbSubMode == CMWBSubModeTint) {
            _currentValue = [self snap:val lo:_tintMin hi:_tintMax step:1.0];
            _tintValue = _currentValue;
            _tintAuto = NO;
        } else {
            _currentValue = [self snap:val lo:_wbMin hi:_wbMax step:_wbStep];
            _wbKelvin = _currentValue;
            _wbAuto = NO;
        }
        [self updateAutoButtonStyle];
        [self updateLiveValueText];
        [self updatePresetHighlights];
        _wbGradient.value = _currentValue;
        [self emitCommitValue:_currentValue];
        return;
    }
}

- (void)handleShutterSegmentChangedToIndex:(NSInteger)index {
    if (_rangeUnavailable || _mode != CMWheelModeShutter) return;
    CMShutterDisplayMode newMode = (index == 1) ? CMShutterDisplayModeSpeed : CMShutterDisplayModeAngle;
    if (newMode == _shutterModeInternal) return;
    _shutterModeInternal = newMode;
    _shutterDisplayMode = newMode;
    _currentValue = (newMode == CMShutterDisplayModeSpeed) ? _shutterSpeedDenValue : _shutterAngle;
    [self configureRulerForCurrentSlot];
    [self layoutEditorContent];
    [self updateLiveValueText];
    [self updatePresetHighlights];
    if ([self.delegate respondsToSelector:@selector(parameterWheel:didChangeShutterDisplayMode:)]) {
        [self.delegate parameterWheel:self didChangeShutterDisplayMode:newMode];
    }
}

- (void)handleWBSegmentChangedToIndex:(NSInteger)index {
    if (_rangeUnavailable || _mode != CMWheelModeWB) return;
    CMWBSubMode newSub = (index == 1) ? CMWBSubModeTint : CMWBSubModeTemperature;
    if (newSub == CMWBSubModeTint && !_tintAvailable) {
        _wbSegment.selectedIndex = 0;
        return;
    }
    if (newSub == _wbSubMode) return;
    _wbSubMode = newSub;
    [self applyWBSubModeToCurrentState];
    [self configureWBGradientForCurrentState];
    [self refreshPresetsForCurrentSubMode];
    [self applyModeVisibility];
    [self updateAutoButtonStyle];
    [self updateLiveValueText];
    [self updatePresetHighlights];
    [self layoutEditorContent];
    [_wbGradient playSweepAnimation];
}

- (void)reloadLocalizedStrings {
    [_doneButton setTitle:CML(@"wheel.done") forState:UIControlStateNormal];
    [_autoButton setTitle:CML(@"wheel.auto") forState:UIControlStateNormal];
    [_shutterSegment setTitle:CML(@"shutter.mode_angle") forSegmentAtIndex:0];
    [_shutterSegment setTitle:CML(@"shutter.mode_speed") forSegmentAtIndex:1];
    [_wbSegment setTitle:CML(@"param.wb") forSegmentAtIndex:0];
    [_wbSegment setTitle:CML(@"param.tint") forSegmentAtIndex:1];
    _discreteHintLabel.text = CML(@"wheel.fps_locked_recording");
    _placeholderLabel.text = CML(@"wheel.title.lens");
    [self updateAutoButtonStyle];
    if (_mode == CMWheelModeLens) {
        [self updateZoomCenterReadout];
        if (_hasAutoChip && _presetButtons.count > 0) {
            [_presetButtons[0] setTitle:CML(@"lens.auto_switch_chip") forState:UIControlStateNormal];
        }
    } else if (_mode == CMWheelModeWB) {
        [self rebuildPresetButtons];
        [self updatePresetHighlights];
    } else if (_mode == CMWheelModeDiscreteFPS) {
        _titleLabel.text = CML(@"wheel.title.record_fps");
    } else if (_mode == CMWheelModeISO) {
        _titleLabel.text = CML(@"wheel.title.iso");
    } else if (_mode == CMWheelModeShutter) {
        _titleLabel.text = CML(@"param.shutter");
    }
    [self layoutEditorContent];
    [self setNeedsLayout];
}

#pragma mark - Legacy configuration convenience

- (void)configureForSlot:(CMTopParamSlot)slot currentValue:(double)currentValue isAuto:(BOOL)isAuto {
    if (slot == CMTopParamSlotISO) {
        // Never invent a fallback ISO range; wait for camera-reported range (P1-14).
        [self showRangeUnavailableForSlot:slot];
        return;
    }
    if (slot == CMTopParamSlotWB) {
        [self showRangeUnavailableForSlot:slot];
        return;
    }
    if (slot == CMTopParamSlotFPS) {
        NSArray<NSNumber *> *vals = @[@23.976, @24.0, @25.0, @29.97, @30.0, @50.0, @60.0];
        [self configureForSlot:slot currentValue:currentValue isAuto:isAuto minValue:23.976 maxValue:60.0 stepValue:1.0 presetValues:vals presetTitles:@[@"23.98", @"24", @"25", @"29.97", @"30", @"50", @"60"]];
        return;
    }
    if (slot == CMTopParamSlotShutter) {
        [self configureForShutterWithMode:_shutterModeInternal
                                  speedDen:(uint32_t)llround(currentValue > 0 ? currentValue : 48.0)
                                     angle:(float)currentValue
                                    isAuto:isAuto
                        availableSpeedDens:@[]
                           availableAngles:@[]];
        return;
    }
    if (slot == CMTopParamSlotLens) {
        [self configureForLensPickerWithLenses:@[] activeCameraId:nil isLensLocked:NO zoomFactor:(float)currentValue zoomMin:0.5f zoomMax:15.0f opticalStops:@[@0.5, @1.0]];
    }
}

@end
