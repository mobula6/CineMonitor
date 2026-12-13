//
//  CMRightControlRail.m
//  CineMonitor
//

#import "CMRightControlRail.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"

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

    // Scrolling physical follow-focus ruler ticks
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

    // Center fixed amber reference needle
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
@property (nonatomic, strong) UILabel *zoomHeaderLabel;
@property (nonatomic, strong) NSArray<UIButton *> *zoomButtons;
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

    _leftDivider = [[UIView alloc] init];
    _leftDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_leftDivider];

    // Clean Feed top button
    _cleanButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _cleanButton.backgroundColor = [CMTheme surfaceColor];
    _cleanButton.layer.cornerRadius = 3.0;
    _cleanButton.layer.borderWidth = kCMHairlineWidth;
    _cleanButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [_cleanButton setImage:[CMVectorIcons iconOfType:CMVectorIconCleanFeed size:CGSizeMake(18, 18) color:[CMTheme textPrimaryColor]]
                  forState:UIControlStateNormal];
    [_cleanButton addTarget:self action:@selector(handleCleanTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_cleanButton];

    // Large tactile REC button (66x66pt)
    _recordButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _recordButton.backgroundColor = [CMTheme canvasBlackColor];
    _recordButton.layer.cornerRadius = 33.0;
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
    _recordCore.layer.cornerRadius = 24.0;
    [_recordButton addSubview:_recordCore];

    // Zoom section
    _zoomHeaderLabel = [[UILabel alloc] init];
    _zoomHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.zoom") color:[CMTheme textSecondaryColor]];
    _zoomHeaderLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_zoomHeaderLabel];

    NSArray<NSNumber *> *presets = @[@(0.5f), @(1.0f), @(2.0f)];
    NSArray<NSString *> *titles = @[@"0.5x", @"1x", @"2x"];
    NSMutableArray *zBtns = [NSMutableArray array];
    for (NSUInteger i = 0; i < presets.count; i++) {
        UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
        b.tag = (NSInteger)i;
        b.backgroundColor = [CMTheme surfaceColor];
        b.layer.cornerRadius = 3.0;
        b.layer.borderWidth = kCMHairlineWidth;
        b.layer.borderColor = [CMTheme hairlineColor].CGColor;
        b.titleLabel.font = [CMTheme telemetryFont];
        [b setTitle:titles[i] forState:UIControlStateNormal];
        [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
        [b addTarget:self action:@selector(handleZoomTap:) forControlEvents:UIControlEventTouchUpInside];
        [self addSubview:b];
        [zBtns addObject:b];
    }
    _zoomButtons = zBtns;

    // Focus section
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
    __weak typeof(self) weakSelf = self;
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

    [self updateZoomHighlights];
    [self updateAFMFAppearance];
    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    CGFloat pad = 10.0;
    CGFloat innerW = W - pad * 2.0;

    _leftDivider.frame = CGRectMake(0, 0, kCMHairlineWidth, H);

    CGFloat y = 12.0;
    _cleanButton.frame = CGRectMake(pad, y, innerW, 34.0);
    y += 46.0;

    CGFloat recSize = 66.0;
    _recordButton.frame = CGRectMake((W - recSize) * 0.5, y, recSize, recSize);
    _recordButton.layer.cornerRadius = recSize * 0.5;
    [self layoutRecordCore];
    y += recSize + 20.0;

    // Zoom section
    _zoomHeaderLabel.frame = CGRectMake(4, y, W - 8, 12);
    y += 16.0;
    for (UIButton *b in _zoomButtons) {
        b.frame = CGRectMake(pad, y, innerW, 32.0);
        y += 37.0;
    }
    y += 10.0;

    // Focus section
    _focusHeaderLabel.frame = CGRectMake(4, y, W - 8, 12);
    y += 16.0;
    _afmfButton.frame = CGRectMake(pad, y, innerW, 28.0);
    y += 32.0;
    _focusValueLabel.frame = CGRectMake(4, y, W - 8, 15.0);
    y += 18.0;

    CGFloat fineH = 26.0;
    CGFloat wheelH = MAX(100.0, H - y - fineH - 18.0);
    _focusWheel.frame = CGRectMake(pad + 2.0, y, innerW - 4.0, wheelH);
    y += wheelH + 6.0;
    _fineFocusButton.frame = CGRectMake(pad, y, innerW, fineH);
}

- (void)layoutRecordCore {
    CGFloat s = _recordButton.bounds.size.width;
    if (_isRecording) {
        CGFloat core = 24.0;
        _recordCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordCore.layer.cornerRadius = 5.0;
    } else {
        CGFloat core = 48.0;
        _recordCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordCore.layer.cornerRadius = core * 0.5;
    }
}

#pragma mark - State Updates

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
    [self updateZoomHighlights];
}

- (void)setCurrentFocusNormalized:(float)currentFocusNormalized {
    _currentFocusNormalized = fmaxf(0.0f, fminf(1.0f, currentFocusNormalized));
    _focusWheel.value = _currentFocusNormalized;
    _focusValueLabel.text = [NSString stringWithFormat:@"%.2f", _currentFocusNormalized];
}

- (void)updateZoomHighlights {
    const float vals[3] = {0.5f, 1.0f, 2.0f};
    for (NSUInteger i = 0; i < _zoomButtons.count; i++) {
        BOOL sel = (fabsf(_currentZoomFactor - vals[i]) < 0.15f);
        UIButton *b = _zoomButtons[i];
        b.layer.borderColor = sel ? [CMTheme paramAmberColor].CGColor : [CMTheme hairlineColor].CGColor;
        [b setTitleColor:(sel ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor]) forState:UIControlStateNormal];
    }
}

- (void)reloadLocalizedStrings {
    _zoomHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.zoom") color:[CMTheme textSecondaryColor]];
    _focusHeaderLabel.attributedText = [CMTheme microLabelString:CML(@"rail.focus") color:[CMTheme textSecondaryColor]];
    [_fineFocusButton setTitle:CML(@"rail.fine") forState:UIControlStateNormal];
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

- (void)handleRecordTap {
    // If safety lock is enabled while recording, require 0.35s long press to stop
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

- (void)handleZoomTap:(UIButton *)sender {
    const float vals[3] = {0.5f, 1.0f, 2.0f};
    if (sender.tag >= 0 && sender.tag < 3) {
        self.currentZoomFactor = vals[sender.tag];
        if ([self.delegate respondsToSelector:@selector(rightControlRail:didSelectZoomPreset:)]) {
            [self.delegate rightControlRail:self didSelectZoomPreset:vals[sender.tag]];
        }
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
