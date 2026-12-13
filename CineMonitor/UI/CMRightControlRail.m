//
//  CMRightControlRail.m
//  CineMonitor
//

#import "CMRightControlRail.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"
#import <math.h>

#pragma mark - Continuous Stepless Vertical Camera Zoom Slider (Logarithmic Feel)

@interface CMVerticalZoomSlider : UIControl
@property (nonatomic, assign) float minZoom;
@property (nonatomic, assign) float maxZoom;
@property (nonatomic, assign) float zoomValue;
@property (nonatomic, copy, nullable) void (^onZoomChanged)(float newZoom, BOOL isFinal);
@property (nonatomic, copy, nullable) void (^onInteractionChanged)(BOOL active);
@end

@implementation CMVerticalZoomSlider {
    BOOL _tracking;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    self.layer.cornerRadius = 4.0;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.layer.borderWidth = kCMHairlineWidth;
    self.clipsToBounds = YES;
    _minZoom = 0.5f;
    _maxZoom = 10.0f;
    _zoomValue = 1.0f;
    return self;
}

- (float)normalizedForZoom:(float)z {
    float lo = fmaxf(0.25f, _minZoom);
    float hi = fmaxf(lo + 0.1f, _maxZoom);
    float clamped = fmaxf(lo, fminf(hi, z));
    // Logarithmic scale gives cinema-grade precision around 0.5x..3.0x while reaching maxZoom
    return logf(clamped / lo) / logf(hi / lo);
}

- (float)zoomForNormalized:(float)t {
    float lo = fmaxf(0.25f, _minZoom);
    float hi = fmaxf(lo + 0.1f, _maxZoom);
    float ct = fmaxf(0.0f, fminf(1.0f, t));
    float raw = lo * powf(hi / lo, ct);
    // Round to 0.05x increments for clean display & stable camera commands
    return fmaxf(lo, fminf(hi, roundf(raw * 20.0f) / 20.0f));
}

- (void)setZoomValue:(float)zoomValue {
    if (_tracking) return; // Do not fight user finger while dragging
    _zoomValue = fmaxf(_minZoom, fminf(_maxZoom, zoomValue));
    [self setNeedsDisplay];
}

- (void)updateFromTouchY:(CGFloat)y isFinal:(BOOL)isFinal {
    CGFloat pad = 10.0;
    CGFloat usableH = MAX(10.0, self.bounds.size.height - pad * 2.0);
    // Top = maxZoom, Bottom = minZoom
    float norm = (float)(1.0 - ((y - pad) / usableH));
    float nextZoom = [self zoomForNormalized:norm];
    _zoomValue = nextZoom;
    [self setNeedsDisplay];
    if (self.onZoomChanged) self.onZoomChanged(nextZoom, isFinal);
}

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    _tracking = YES;
    self.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    if (self.onInteractionChanged) self.onInteractionChanged(YES);
    [self updateFromTouchY:[touch locationInView:self].y isFinal:NO];
    return YES;
}

- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    [self updateFromTouchY:[touch locationInView:self].y isFinal:NO];
    return YES;
}

- (void)endTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    _tracking = NO;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self updateFromTouchY:[touch locationInView:self].y isFinal:YES];
    if (self.onInteractionChanged) self.onInteractionChanged(NO);
}

- (void)cancelTrackingWithEvent:(UIEvent *)event {
    _tracking = NO;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    if (self.onZoomChanged) self.onZoomChanged(_zoomValue, YES);
    if (self.onInteractionChanged) self.onInteractionChanged(NO);
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;

    CGFloat w = rect.size.width;
    CGFloat h = rect.size.height;
    CGFloat pad = 10.0;
    CGFloat usableH = MAX(10.0, h - pad * 2.0);

    // Subtle track groove
    [[CMTheme canvasBlackColor] setFill];
    CGContextFillRect(ctx, CGRectMake(w * 0.5 - 2.0, pad, 4.0, usableH));

    // Tick marks along track
    [[[CMTheme textSecondaryColor] colorWithAlphaComponent:0.55] setStroke];
    CGContextSetLineWidth(ctx, 1.0);
    for (int i = 0; i <= 10; i++) {
        CGFloat ty = pad + (usableH * i / 10.0);
        BOOL major = (i % 5 == 0);
        CGFloat tw = major ? 16.0 : 8.0;
        CGContextMoveToPoint(ctx, (w - tw) * 0.5, ty);
        CGContextAddLineToPoint(ctx, (w + tw) * 0.5, ty);
    }
    CGContextStrokePath(ctx);

    // Active fill from bottom to thumb
    float norm = [self normalizedForZoom:_zoomValue];
    CGFloat thumbY = pad + (1.0 - norm) * usableH;
    [[[CMTheme paramAmberColor] colorWithAlphaComponent:0.35] setFill];
    CGContextFillRect(ctx, CGRectMake(w * 0.5 - 2.0, thumbY, 4.0, (pad + usableH) - thumbY));

    // Tactile amber thumb bar
    [[CMTheme paramAmberColor] setFill];
    UIBezierPath *thumb = [UIBezierPath bezierPathWithRoundedRect:CGRectMake(6.0, thumbY - 4.0, w - 12.0, 8.0) cornerRadius:2.0];
    [thumb fill];
}

@end

#pragma mark - Vertical Physical Tick Focus Wheel

@interface CMVerticalFocusWheel : UIControl
@property (nonatomic, assign) float value; // 0.0 .. 1.0
@property (nonatomic, assign) BOOL fineMode;
@property (nonatomic, copy, nullable) void (^onValueChanged)(float newValue);
@property (nonatomic, copy, nullable) void (^onInteractionChanged)(BOOL active);
@end

@implementation CMVerticalFocusWheel {
    CGFloat _lastTouchY;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    self.layer.cornerRadius = 4.0;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.layer.borderWidth = kCMHairlineWidth;
    self.clipsToBounds = YES;
    _value = 0.5f;
    return self;
}

- (void)setValue:(float)value {
    _value = fmaxf(0.0f, fminf(1.0f, value));
    [self setNeedsDisplay];
}

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    _lastTouchY = [touch locationInView:self].y;
    self.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    if (self.onInteractionChanged) self.onInteractionChanged(YES);
    return YES;
}

- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    CGFloat curY = [touch locationInView:self].y;
    CGFloat dy = _lastTouchY - curY; // Drag up -> increase focus towards infinity
    _lastTouchY = curY;

    CGFloat sensitivity = _fineMode ? 0.0008 : 0.0028;
    self.value = _value + (float)(dy * sensitivity);
    if (self.onValueChanged) self.onValueChanged(_value);
    return YES;
}

- (void)endTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    if (self.onInteractionChanged) self.onInteractionChanged(NO);
}

- (void)cancelTrackingWithEvent:(UIEvent *)event {
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    if (self.onInteractionChanged) self.onInteractionChanged(NO);
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;

    CGFloat w = rect.size.width;
    CGFloat h = rect.size.height;
    CGFloat midY = h * 0.5;

    CGFloat spacing = 8.0;
    CGFloat phase = fmodf(_value * 400.0f, (float)spacing);
    NSInteger baseIndex = (NSInteger)floorf(_value * 400.0f / (float)spacing);

    for (CGFloat y = phase; y < h; y += spacing) {
        NSInteger tickIdx = baseIndex + (NSInteger)llround((midY - y) / spacing);
        BOOL isMajor = (tickIdx % 5 == 0);
        CGFloat distNorm = fabs(y - midY) / (h * 0.5);
        CGFloat alpha = MAX(0.15, 1.0 - distNorm * 0.78);
        UIColor *col = isMajor
            ? [[CMTheme textPrimaryColor] colorWithAlphaComponent:alpha]
            : [[CMTheme textSecondaryColor] colorWithAlphaComponent:alpha * 0.7];
        [col setStroke];
        CGContextSetLineWidth(ctx, isMajor ? 1.5 : 1.0);
        CGFloat tickW = isMajor ? w * 0.52 : w * 0.28;
        CGContextMoveToPoint(ctx, (w - tickW) * 0.5, y);
        CGContextAddLineToPoint(ctx, (w + tickW) * 0.5, y);
        CGContextStrokePath(ctx);
    }

    [[CMTheme paramAmberColor] setFill];
    CGContextFillRect(ctx, CGRectMake(2.0, midY - 1.0, w - 4.0, 2.0));
}

@end

#pragma mark - CMRightControlRail

@interface CMRightControlRail ()
@property (nonatomic, strong) UIView *leftDivider;
@property (nonatomic, strong) UIButton *cleanButton;
@property (nonatomic, strong) UIButton *recordButton;
@property (nonatomic, strong) UIView *recordCore;

// Dedicated Front/Rear + Continuous Stepless Zoom
@property (nonatomic, strong) UIButton *frontRearButton;
@property (nonatomic, strong) UILabel *zoomHeaderLabel;
@property (nonatomic, strong) UILabel *zoomValueLabel;
@property (nonatomic, strong) CMVerticalZoomSlider *zoomSlider;
@property (nonatomic, strong) UIView *quickStopsContainer;
@property (nonatomic, strong) NSArray<UIButton *> *quickStopButtons;
@property (nonatomic, copy) NSArray<NSNumber *> *opticalStops;
@property (nonatomic, assign) BOOL isFrontActive;
@property (nonatomic, assign) BOOL canFlipFrontRear;
@property (nonatomic, assign) CFTimeInterval lastZoomDispatchTime;

// Focus
@property (nonatomic, strong) UILabel *focusHeaderLabel;
@property (nonatomic, strong) UIButton *afmfButton;
@property (nonatomic, strong) UILabel *focusValueLabel;
@property (nonatomic, strong) CMVerticalFocusWheel *focusWheel;
@property (nonatomic, strong) UIButton *fineFocusButton;
@property (nonatomic, assign) CFTimeInterval lastFocusDispatchTime;
@end

@implementation CMRightControlRail

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme chromeBgColor];
    _currentZoomFactor = 1.0f;
    _currentFocusNormalized = 0.5f;
    _autoFocusEnabled = YES;
    _opticalStops = @[@1.0];

    _leftDivider = [[UIView alloc] init];
    _leftDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_leftDivider];

    _cleanButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _cleanButton.backgroundColor = [CMTheme surfaceColor];
    _cleanButton.layer.cornerRadius = 3.0;
    _cleanButton.layer.borderWidth = kCMHairlineWidth;
    _cleanButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [_cleanButton setImage:[CMVectorIcons iconOfType:CMVectorIconCleanFeed size:CGSizeMake(16, 16) color:[CMTheme textPrimaryColor]]
                  forState:UIControlStateNormal];
    [_cleanButton addTarget:self action:@selector(handleCleanTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_cleanButton];

    // Large tactile REC button (62x62pt)
    _recordButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _recordButton.backgroundColor = [CMTheme canvasBlackColor];
    _recordButton.layer.cornerRadius = 31.0;
    _recordButton.layer.borderWidth = 2.5;
    _recordButton.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    [_recordButton addTarget:self action:@selector(handleRecordTap) forControlEvents:UIControlEventTouchUpInside];
    UILongPressGestureRecognizer *holdRec = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleRecordLongPress:)];
    holdRec.minimumPressDuration = 0.35;
    [_recordButton addGestureRecognizer:holdRec];
    [self addSubview:_recordButton];

    _recordCore = [[UIView alloc] init];
    _recordCore.userInteractionEnabled = NO;
    _recordCore.backgroundColor = [CMTheme recordRedColor];
    _recordCore.layer.cornerRadius = 22.0;
    [_recordButton addSubview:_recordCore];

    // Dedicated Front/Rear Camera Flip Button
    _frontRearButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _frontRearButton.backgroundColor = [CMTheme surfaceColor];
    _frontRearButton.layer.cornerRadius = 3.0;
    _frontRearButton.layer.borderWidth = kCMHairlineWidth;
    _frontRearButton.layer.borderColor = [CMTheme assistCyanColor].CGColor;
    _frontRearButton.titleLabel.font = [CMTheme toolLabelFont];
    [_frontRearButton setTitleColor:[CMTheme assistCyanColor] forState:UIControlStateNormal];
    [_frontRearButton addTarget:self action:@selector(handleFrontRearTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_frontRearButton];

    // Continuous Camera Zoom Section
    _zoomHeaderLabel = [[UILabel alloc] init];
    _zoomHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.zoom") color:[CMTheme textSecondaryColor]];
    _zoomHeaderLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_zoomHeaderLabel];

    _zoomValueLabel = [[UILabel alloc] init];
    _zoomValueLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _zoomValueLabel.textColor = [CMTheme paramAmberColor];
    _zoomValueLabel.textAlignment = NSTextAlignmentCenter;
    _zoomValueLabel.text = @"1.0x";
    [self addSubview:_zoomValueLabel];

    _zoomSlider = [[CMVerticalZoomSlider alloc] init];
    __weak typeof(self) weakSelf = self;
    _zoomSlider.onZoomChanged = ^(float newZoom, BOOL isFinal) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentZoomFactor = newZoom;
        s->_zoomValueLabel.text = [NSString stringWithFormat:@"%.1fx", newZoom];
        [s updateQuickStopHighlights];
        CFTimeInterval now = CACurrentMediaTime();
        if (isFinal || (now - s->_lastZoomDispatchTime >= (1.0 / 15.0))) {
            s->_lastZoomDispatchTime = now;
            if ([s.delegate respondsToSelector:@selector(rightControlRail:didSelectZoomPreset:)]) {
                [s.delegate rightControlRail:s didSelectZoomPreset:newZoom];
            }
        }
    };
    _zoomSlider.onInteractionChanged = ^(BOOL active) {
        __strong typeof(weakSelf) s = weakSelf;
        if (s && [s.delegate respondsToSelector:@selector(rightControlRail:didChangeInteractiveGestureActive:)]) {
            [s.delegate rightControlRail:s didChangeInteractiveGestureActive:active];
        }
    };
    [self addSubview:_zoomSlider];

    _quickStopsContainer = [[UIView alloc] init];
    [self addSubview:_quickStopsContainer];

    // Focus Section
    _focusHeaderLabel = [[UILabel alloc] init];
    _focusHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.focus") color:[CMTheme textSecondaryColor]];
    _focusHeaderLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_focusHeaderLabel];

    _afmfButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _afmfButton.backgroundColor = [CMTheme surfaceColor];
    _afmfButton.layer.cornerRadius = 3.0;
    _afmfButton.layer.borderWidth = kCMHairlineWidth;
    _afmfButton.titleLabel.font = [CMTheme toolLabelFont];
    [_afmfButton addTarget:self action:@selector(handleAFMFTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_afmfButton];

    _focusValueLabel = [[UILabel alloc] init];
    _focusValueLabel.font = [CMTheme telemetryFont];
    _focusValueLabel.textColor = [CMTheme textPrimaryColor];
    _focusValueLabel.textAlignment = NSTextAlignmentCenter;
    _focusValueLabel.text = @"0.50";
    [self addSubview:_focusValueLabel];

    _focusWheel = [[CMVerticalFocusWheel alloc] init];
    _focusWheel.onValueChanged = ^(float newVal) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentFocusNormalized = newVal;
        if (s->_autoFocusEnabled) {
            s.autoFocusEnabled = NO;
            if ([s.delegate respondsToSelector:@selector(rightControlRail:didToggleAutoFocus:)]) {
                [s.delegate rightControlRail:s didToggleAutoFocus:NO];
            }
        }
        s->_focusValueLabel.text = [NSString stringWithFormat:@"%.2f", newVal];
        CFTimeInterval now = CACurrentMediaTime();
        if (now - s->_lastFocusDispatchTime >= (1.0 / 15.0)) {
            s->_lastFocusDispatchTime = now;
            if ([s.delegate respondsToSelector:@selector(rightControlRail:didChangeFocusNormalized:)]) {
                [s.delegate rightControlRail:s didChangeFocusNormalized:newVal];
            }
        }
    };
    _focusWheel.onInteractionChanged = ^(BOOL active) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        if (!active && [s.delegate respondsToSelector:@selector(rightControlRail:didChangeFocusNormalized:)]) {
            [s.delegate rightControlRail:s didChangeFocusNormalized:s->_currentFocusNormalized];
        }
        if ([s.delegate respondsToSelector:@selector(rightControlRail:didChangeInteractiveGestureActive:)]) {
            [s.delegate rightControlRail:s didChangeInteractiveGestureActive:active];
        }
    };
    [self addSubview:_focusWheel];

    _fineFocusButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _fineFocusButton.backgroundColor = [CMTheme surfaceColor];
    _fineFocusButton.layer.cornerRadius = 3.0;
    _fineFocusButton.layer.borderWidth = kCMHairlineWidth;
    _fineFocusButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _fineFocusButton.titleLabel.font = [CMTheme toolLabelFont];
    [_fineFocusButton setTitle:CML(@"rail.fine") forState:UIControlStateNormal];
    [_fineFocusButton setTitleColor:[CMTheme textSecondaryColor] forState:UIControlStateNormal];
    [_fineFocusButton addTarget:self action:@selector(handleFineTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_fineFocusButton];

    [self rebuildQuickStopButtons];
    [self updateFrontRearAppearance];
    [self updateAFMFAppearance];
    return self;
}

- (void)rebuildQuickStopButtons {
    for (UIButton *b in _quickStopButtons) [b removeFromSuperview];
    NSMutableArray *arr = [NSMutableArray array];
    NSUInteger count = MIN((NSUInteger)3, _opticalStops.count);
    for (NSUInteger i = 0; i < count; i++) {
        float val = _opticalStops[i].floatValue;
        UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
        b.tag = (NSInteger)i;
        b.backgroundColor = [CMTheme surfaceColor];
        b.layer.cornerRadius = 2.5;
        b.layer.borderWidth = kCMHairlineWidth;
        b.layer.borderColor = [CMTheme hairlineColor].CGColor;
        b.titleLabel.font = [UIFont monospacedDigitSystemFontOfSize:10.0 weight:UIFontWeightSemibold];
        NSString *lbl = (fabsf(val - roundf(val)) < 0.05f)
            ? [NSString stringWithFormat:@"%.0fx", val]
            : [NSString stringWithFormat:@"%.1fx", val];
        [b setTitle:lbl forState:UIControlStateNormal];
        [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
        [b addTarget:self action:@selector(handleQuickStopTap:) forControlEvents:UIControlEventTouchUpInside];
        [_quickStopsContainer addSubview:b];
        [arr addObject:b];
    }
    _quickStopButtons = arr;
    [self updateQuickStopHighlights];
    [self setNeedsLayout];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    CGFloat pad = 9.0;
    CGFloat innerW = W - pad * 2.0;

    _leftDivider.frame = CGRectMake(0, 0, kCMHairlineWidth, H);

    CGFloat y = 8.0;
    _cleanButton.frame = CGRectMake(pad, y, innerW, 28.0);
    y += 36.0;

    CGFloat recSize = 60.0;
    _recordButton.frame = CGRectMake((W - recSize) * 0.5, y, recSize, recSize);
    _recordButton.layer.cornerRadius = recSize * 0.5;
    [self layoutRecordCore];
    y += recSize + 10.0;

    // Dedicated Front/Rear flip button
    _frontRearButton.frame = CGRectMake(pad, y, innerW, 28.0);
    y += 36.0;

    // Continuous Zoom section
    _zoomHeaderLabel.frame = CGRectMake(4, y, W - 8, 12);
    y += 14.0;
    _zoomValueLabel.frame = CGRectMake(4, y, W - 8, 16);
    y += 18.0;

    CGFloat sliderH = 136.0;
    _zoomSlider.frame = CGRectMake(pad + 6.0, y, innerW - 12.0, sliderH);
    y += sliderH + 6.0;

    CGFloat stopsH = (_quickStopButtons.count > 1 && !_isFrontActive) ? 24.0 : 0.0;
    _quickStopsContainer.frame = CGRectMake(pad, y, innerW, stopsH);
    _quickStopsContainer.hidden = (stopsH <= 0.1);
    if (stopsH > 0.1) {
        CGFloat gap = 4.0;
        CGFloat bw = floor((innerW - gap * (_quickStopButtons.count - 1)) / _quickStopButtons.count);
        for (NSUInteger i = 0; i < _quickStopButtons.count; i++) {
            _quickStopButtons[i].frame = CGRectMake(i * (bw + gap), 0, bw, stopsH);
        }
        y += stopsH + 10.0;
    } else {
        y += 6.0;
    }

    // Focus section
    _focusHeaderLabel.frame = CGRectMake(4, y, W - 8, 12);
    y += 14.0;
    _afmfButton.frame = CGRectMake(pad, y, innerW, 26.0);
    y += 28.0;
    _focusValueLabel.frame = CGRectMake(4, y, W - 8, 14.0);
    y += 16.0;

    CGFloat fineH = 24.0;
    CGFloat wheelH = MAX(72.0, H - y - fineH - 12.0);
    _focusWheel.frame = CGRectMake(pad + 2.0, y, innerW - 4.0, wheelH);
    y += wheelH + 6.0;
    _fineFocusButton.frame = CGRectMake(pad, y, innerW, fineH);
}

- (void)layoutRecordCore {
    CGFloat s = _recordButton.bounds.size.width;
    if (_isRecording) {
        CGFloat core = 22.0;
        _recordCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordCore.layer.cornerRadius = 5.0;
    } else {
        CGFloat core = 44.0;
        _recordCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordCore.layer.cornerRadius = core * 0.5;
    }
}

#pragma mark - State Sync (Single Source of Truth: CMCameraState)

- (void)syncWithCameraState:(CMCameraState *)state {
    if (!state) return;

    _isFrontActive = state.isFrontCameraActive;
    _canFlipFrontRear = (state.hasFrontCamera && state.hasRearCamera);
    _frontRearButton.enabled = _canFlipFrontRear;
    _frontRearButton.alpha = _canFlipFrontRear ? 1.0 : 0.45;
    [self updateFrontRearAppearance];

    // Strict real zoom bounds from active camera side
    float zMin = fmaxf(0.25f, state.currentZoomMin);
    float zMax = fmaxf(zMin + 0.1f, state.currentZoomMax);
    _zoomSlider.minZoom = zMin;
    _zoomSlider.maxZoom = zMax;
    if (state.zoomFactor > 0.1f) {
        self.currentZoomFactor = state.zoomFactor;
    }

    // Dynamic physical optical stops (e.g. @[0.5, 1.0] on iPhone 13)
    NSArray<NSNumber *> *newStops = state.rearOpticalZoomStops ?: @[@1.0];
    if (![newStops isEqualToArray:_opticalStops]) {
        _opticalStops = [newStops copy];
        [self rebuildQuickStopButtons];
    } else {
        [self setNeedsLayout];
    }

    self.autoFocusEnabled = state.focusAuto;
    self.currentFocusNormalized = state.focusValue;
}

- (void)setIsRecording:(BOOL)isRecording {
    _isRecording = isRecording;
    [UIView animateWithDuration:0.18 animations:^{
        [self layoutRecordCore];
        self->_recordButton.layer.borderColor = isRecording
            ? [CMTheme recordRedColor].CGColor
            : [CMTheme textPrimaryColor].CGColor;
    }];
}

- (void)setAutoFocusEnabled:(BOOL)autoFocusEnabled {
    _autoFocusEnabled = autoFocusEnabled;
    [self updateAFMFAppearance];
}

- (void)setCurrentZoomFactor:(float)currentZoomFactor {
    _currentZoomFactor = currentZoomFactor;
    _zoomSlider.zoomValue = currentZoomFactor;
    _zoomValueLabel.text = [NSString stringWithFormat:@"%.1fx", currentZoomFactor];
    [self updateQuickStopHighlights];
}

- (void)setCurrentFocusNormalized:(float)currentFocusNormalized {
    _currentFocusNormalized = fmaxf(0.0f, fminf(1.0f, currentFocusNormalized));
    _focusWheel.value = _currentFocusNormalized;
    _focusValueLabel.text = [NSString stringWithFormat:@"%.2f", _currentFocusNormalized];
}

- (void)updateFrontRearAppearance {
    NSString *title = _isFrontActive ? CML(@"lens.front") : CML(@"lens.rear");
    [_frontRearButton setTitle:title forState:UIControlStateNormal];
    UIColor *col = _isFrontActive ? [CMTheme paramAmberColor] : [CMTheme assistCyanColor];
    [_frontRearButton setTitleColor:col forState:UIControlStateNormal];
    _frontRearButton.layer.borderColor = [col colorWithAlphaComponent:0.75].CGColor;
}

- (void)updateQuickStopHighlights {
    for (NSUInteger i = 0; i < _quickStopButtons.count && i < _opticalStops.count; i++) {
        float val = _opticalStops[i].floatValue;
        BOOL sel = (fabsf(_currentZoomFactor - val) < 0.12f);
        UIButton *b = _quickStopButtons[i];
        b.layer.borderColor = sel ? [CMTheme paramAmberColor].CGColor : [CMTheme hairlineColor].CGColor;
        [b setTitleColor:(sel ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor]) forState:UIControlStateNormal];
    }
}

- (void)reloadLocalizedStrings {
    _zoomHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.zoom") color:[CMTheme textSecondaryColor]];
    _focusHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.focus") color:[CMTheme textSecondaryColor]];
    [_fineFocusButton setTitle:CML(@"rail.fine") forState:UIControlStateNormal];
    [self updateFrontRearAppearance];
    [self updateAFMFAppearance];
}

- (void)updateAFMFAppearance {
    if (_autoFocusEnabled) {
        [_afmfButton setTitle:CML(@"rail.af") forState:UIControlStateNormal];
        [_afmfButton setTitleColor:[CMTheme safeGreenColor] forState:UIControlStateNormal];
        _afmfButton.layer.borderColor = [[CMTheme safeGreenColor] colorWithAlphaComponent:0.6].CGColor;
    } else {
        [_afmfButton setTitle:CML(@"rail.mf") forState:UIControlStateNormal];
        [_afmfButton setTitleColor:[CMTheme paramAmberColor] forState:UIControlStateNormal];
        _afmfButton.layer.borderColor = [[CMTheme paramAmberColor] colorWithAlphaComponent:0.6].CGColor;
    }
}

#pragma mark - Actions

- (void)handleCleanTap {
    if ([self.delegate respondsToSelector:@selector(rightControlRailDidTapCleanFeed:)]) {
        [self.delegate rightControlRailDidTapCleanFeed:self];
    }
}

- (void)handleFrontRearTap {
    [CMTheme animatePressFeedbackOnView:_frontRearButton pressed:YES];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.07 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [CMTheme animatePressFeedbackOnView:self->_frontRearButton pressed:NO];
    });
    if ([self.delegate respondsToSelector:@selector(rightControlRailDidToggleFrontRearCamera:)]) {
        [self.delegate rightControlRailDidToggleFrontRearCamera:self];
    }
}

- (void)handleRecordTap {
    if (_isRecording && _recordSafetyLockEnabled) {
        [CMTheme animatePressFeedbackOnView:_recordButton pressed:YES];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.1 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [CMTheme animatePressFeedbackOnView:self->_recordButton pressed:NO];
        });
        if ([self.delegate respondsToSelector:@selector(rightControlRailDidRequireHoldToStopHint:)]) {
            [self.delegate rightControlRailDidRequireHoldToStopHint:self];
        }
        return;
    }
    if ([self.delegate respondsToSelector:@selector(rightControlRailDidTriggerRecord:)]) {
        [self.delegate rightControlRailDidTriggerRecord:self];
    }
}

- (void)handleRecordLongPress:(UILongPressGestureRecognizer *)gr {
    if (gr.state == UIGestureRecognizerStateBegan && _isRecording && _recordSafetyLockEnabled) {
        if ([self.delegate respondsToSelector:@selector(rightControlRailDidTriggerRecord:)]) {
            [self.delegate rightControlRailDidTriggerRecord:self];
        }
    }
}

- (void)handleQuickStopTap:(UIButton *)sender {
    if (sender.tag < 0 || (NSUInteger)sender.tag >= _opticalStops.count) return;
    float targetZoom = _opticalStops[(NSUInteger)sender.tag].floatValue;
    self.currentZoomFactor = targetZoom;
    if ([self.delegate respondsToSelector:@selector(rightControlRail:didSelectZoomPreset:)]) {
        [self.delegate rightControlRail:self didSelectZoomPreset:targetZoom];
    }
}

- (void)handleAFMFTap {
    self.autoFocusEnabled = !_autoFocusEnabled;
    if ([self.delegate respondsToSelector:@selector(rightControlRail:didToggleAutoFocus:)]) {
        [self.delegate rightControlRail:self didToggleAutoFocus:_autoFocusEnabled];
    }
}

- (void)handleFineTap {
    _focusWheel.fineMode = !_focusWheel.fineMode;
    _fineFocusButton.layer.borderColor = _focusWheel.fineMode ? [CMTheme assistCyanColor].CGColor : [CMTheme hairlineColor].CGColor;
    [_fineFocusButton setTitleColor:(_focusWheel.fineMode ? [CMTheme assistCyanColor] : [CMTheme textSecondaryColor])
                           forState:UIControlStateNormal];
}

@end
