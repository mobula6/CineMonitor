//
//  CMRightControlRail.m
//  CineMonitor
//

#import "CMRightControlRail.h"
#import "CMZoomRulerView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"
#import "CMAnimation.h"
#import "CMRecordProtectionView.h"
#import <math.h>

static const CGFloat kCMFocusWheelNormalSensitivity = 0.0028;

#pragma mark - Vertical Physical Tick Focus Wheel

@interface CMVerticalFocusWheel : UIControl
@property (nonatomic, assign) float value; // 0.0 .. 1.0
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
    float next = fmaxf(0, fminf(1, value));
    if (_value == next) return;
    _value = next;
    [self setNeedsDisplay];
}

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    _lastTouchY = [touch locationInView:self].y;
    self.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    [self setNeedsDisplay];
    if (self.onInteractionChanged) self.onInteractionChanged(YES);
    return YES;
}

- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    CGFloat curY = [touch locationInView:self].y;
    CGFloat dy = _lastTouchY - curY;
    _lastTouchY = curY;

    float previous = _value;
    self.value = _value + (float)(dy * kCMFocusWheelNormalSensitivity);
    if (_value == previous) return YES;
    if (self.onValueChanged) self.onValueChanged(_value);
    return YES;
}

- (void)endTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self setNeedsDisplay];
    if (self.onInteractionChanged) self.onInteractionChanged(NO);
}

- (void)cancelTrackingWithEvent:(UIEvent *)event {
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self setNeedsDisplay];
    if (self.onInteractionChanged) self.onInteractionChanged(NO);
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;

    CGFloat w = rect.size.width;
    CGFloat h = rect.size.height;
    CGFloat midY = h * 0.5;

    CGFloat spacing = 8.0;
    // Tick travel in points is the reciprocal of the drag sensitivity.
    CGFloat origin = midY - _value / kCMFocusWheelNormalSensitivity;
    NSInteger first = (NSInteger)ceil(-origin / spacing);
    for (NSInteger tickIdx = first; ; tickIdx++) {
        CGFloat y = origin + tickIdx * spacing;
        if (y >= h) break;
        BOOL isMajor = (tickIdx % 5 == 0);
        UIColor *col = isMajor
            ? [[CMTheme textPrimaryColor] colorWithAlphaComponent:.85]
            : [[CMTheme textSecondaryColor] colorWithAlphaComponent:.5];
        [col setStroke];
        CGContextSetLineWidth(ctx, isMajor ? 1.5 : 1.0);
        CGFloat tickW = isMajor ? w * 0.52 : w * 0.28;
        CGContextMoveToPoint(ctx, (w - tickW) * 0.5, y);
        CGContextAddLineToPoint(ctx, (w + tickW) * 0.5, y);
        CGContextStrokePath(ctx);
    }

    [[CMTheme textPrimaryColor] setFill];
    CGContextFillRect(ctx, CGRectMake(2.0, midY - 1.0, w - 4.0, 2.0));
}

@end

#pragma mark - CMRightControlRail

@interface CMRightControlRail ()
@property (nonatomic, strong) CAGradientLayer *finishLayer;
@property (nonatomic, strong) UIView *leftDivider;
@property (nonatomic, strong) UIButton *cleanButton;
@property (nonatomic, strong) UIButton *recordButton;
@property (nonatomic, strong) UIView *recordCore;

// Continuous zoom and live readout
@property (nonatomic, strong) UILabel *zoomValueLabel;
@property (nonatomic, strong) CMZoomRulerView *zoomRuler;
@property (nonatomic, assign) BOOL isFrontActive;

// Focus
@property (nonatomic, strong) UIButton *afmfButton;
@property (nonatomic, strong) CMVerticalFocusWheel *focusWheel;
@property (nonatomic, strong) CMRecordProtectionView *recordProtection;
@property (nonatomic, assign) BOOL focusMoved;
@property (nonatomic, assign) CFTimeInterval focusReleaseUntil;
@property (nonatomic, assign) BOOL suppressNextRecordTap;
@end

@implementation CMRightControlRail

@synthesize recordSafetyLockEnabled = _recordSafetyLockEnabled;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    _finishLayer = [CMTheme finish:CMRail on:self];
    self.backgroundColor = [CMTheme chromeBgColor];
    _currentZoomFactor = 1.0f;
    _currentFocusNormalized = 0.5f;
    _autoFocusEnabled = YES;

    _leftDivider = [[UIView alloc] init];
    _leftDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_leftDivider];

    _cleanButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _cleanButton.backgroundColor = [CMTheme surfaceColor];
    _cleanButton.layer.cornerRadius = 3.0;
    _cleanButton.layer.borderWidth = kCMHairlineWidth;
    _cleanButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [_cleanButton setImage:[CMVectorIcons iconOfType:CMVectorIconCleanFeed size:CGSizeMake(CMConsoleIcon, CMConsoleIcon) color:[CMTheme textPrimaryColor]]
                  forState:UIControlStateNormal];
    [_cleanButton addTarget:self action:@selector(handleCleanTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_cleanButton);
    [self addSubview:_cleanButton];

    // Large tactile REC button (60x60pt)
    _recordButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _recordButton.backgroundColor = [CMTheme canvasBlackColor];
    _recordButton.layer.cornerRadius = 30.0;
    _recordButton.layer.borderWidth = 2.5;
    _recordButton.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    [_recordButton addTarget:self action:@selector(handleRecordTap) forControlEvents:UIControlEventTouchUpInside];
    [_recordButton addTarget:self action:@selector(handleRecordTouchDown) forControlEvents:UIControlEventTouchDown];
    [_recordButton addTarget:self action:@selector(handleRecordTouchCancel)
            forControlEvents:UIControlEventTouchUpOutside | UIControlEventTouchCancel | UIControlEventTouchDragExit];
    CMAttachPressFeedback(_recordButton);
    UILongPressGestureRecognizer *holdRec = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleRecordLongPress:)];
    holdRec.minimumPressDuration = 0.35;
    [_recordButton addGestureRecognizer:holdRec];
    [self addSubview:_recordButton];

    _recordCore = [[UIView alloc] init];
    _recordCore.userInteractionEnabled = NO;
    _recordCore.backgroundColor = [CMTheme recordRedColor];
    _recordCore.layer.cornerRadius = 22.0;
    [_recordButton addSubview:_recordCore];

    _recordProtection = [[CMRecordProtectionView alloc] initWithFrame:_recordButton.bounds];
    _recordProtection.coreView = _recordCore;
    _recordProtection.eligible = (_isRecording && _recordSafetyLockEnabled);
    [_recordButton addSubview:_recordProtection];

    _zoomValueLabel = [[UILabel alloc] init];
    _zoomValueLabel.font = [UIFont monospacedDigitSystemFontOfSize:16.0 weight:UIFontWeightBold];
    _zoomValueLabel.textColor = [CMTheme textPrimaryColor];
    _zoomValueLabel.textAlignment = NSTextAlignmentCenter;
    _zoomValueLabel.text = @"1.00×";
    [self addSubview:_zoomValueLabel];

    // Native 120Hz Continuous Vertical Zoom Ruler (0 drawRect, 0 Metal 120Hz overhead)
    _zoomRuler = [[CMZoomRulerView alloc] initWithOrientation:CMZoomRulerOrientationVertical];
    __weak typeof(self) weakSelf = self;
    _zoomRuler.onBeginInteraction = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (s && [s.delegate respondsToSelector:@selector(rightControlRailDidBeginZoomInteraction:)]) {
            [s.delegate rightControlRailDidBeginZoomInteraction:s];
        }
    };
    _zoomRuler.onZoomChanged = ^(float targetZoom) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentZoomFactor = targetZoom;
        s->_zoomValueLabel.text = [NSString stringWithFormat:@"%.2f×", targetZoom];
        if ([s.delegate respondsToSelector:@selector(rightControlRail:didUpdateTargetGlobalZoom:)]) {
            [s.delegate rightControlRail:s didUpdateTargetGlobalZoom:targetZoom];
        }
    };
    _zoomRuler.onEndInteraction = ^(float finalZoom) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentZoomFactor = finalZoom;
        s->_zoomValueLabel.text = [NSString stringWithFormat:@"%.2f×", finalZoom];
        if ([s.delegate respondsToSelector:@selector(rightControlRail:didEndZoomInteractionWithFinalZoom:)]) {
            [s.delegate rightControlRail:s didEndZoomInteractionWithFinalZoom:finalZoom];
        }
    };
    [self addSubview:_zoomRuler];

    // Combined AF/MF toggle + live focus value key
    _afmfButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _afmfButton.backgroundColor = [CMTheme surfaceColor];
    _afmfButton.layer.cornerRadius = 3.0;
    _afmfButton.layer.borderWidth = kCMHairlineWidth;
    _afmfButton.titleLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _afmfButton.titleLabel.numberOfLines = 1;
    _afmfButton.titleLabel.lineBreakMode = NSLineBreakByClipping;
    [_afmfButton addTarget:self action:@selector(handleAFMFTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_afmfButton);
    [self addSubview:_afmfButton];

    _focusWheel = [[CMVerticalFocusWheel alloc] init];
    _focusWheel.onValueChanged = ^(float newVal) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentFocusNormalized = newVal;
        s->_focusMoved = YES;
        if (s->_autoFocusEnabled) s.autoFocusEnabled = NO;
        [s updateAFMFAppearance];
        if ([s.delegate respondsToSelector:@selector(rightControlRail:didChangeFocusNormalized:final:)]) {
            [s.delegate rightControlRail:s didChangeFocusNormalized:newVal final:NO];
        }
    };
    _focusWheel.onInteractionChanged = ^(BOOL active) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        if (active) s->_focusMoved = NO;
        if (!active && s->_focusMoved) {
            s->_focusMoved = NO;
            s->_focusReleaseUntil = CACurrentMediaTime() + 0.30;
            if ([s.delegate respondsToSelector:@selector(rightControlRail:didChangeFocusNormalized:final:)]) {
                [s.delegate rightControlRail:s didChangeFocusNormalized:s->_currentFocusNormalized final:YES];
            }
        }
    };
    [self addSubview:_focusWheel];

    [self updateAFMFAppearance];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(reloadLocalizedStrings)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (void)setHidden:(BOOL)hidden {
    if (hidden) [_zoomRuler endInteractionIfNeeded];
    if (hidden) [_recordProtection resetProtection];
    [super setHidden:hidden];
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    if (self.window == nil) {
        [_zoomRuler endInteractionIfNeeded];
        [_recordProtection resetProtection];
    } else {
        _recordProtection.eligible = (_isRecording && _recordSafetyLockEnabled);
    }
}

- (BOOL)isZoomInteracting {
    return _zoomRuler.isInteracting;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    _finishLayer.frame = self.bounds;
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    const CGFloat pad = CMConsoleInset, width = W-2*pad;
    _cleanButton.hidden = _recordButton.hidden = YES;
    [_zoomRuler setRailHorizontal:W >= 320];
    if (W >= 320) {
        CGFloat key = MAX(44.0, floor((H-24)/2)), y1 = 8, y2 = y1+key+8;
        CGFloat left = 80, length = W-left-8;
        _leftDivider.frame = CGRectMake(0,0,W,kCMHairlineWidth);
        _zoomValueLabel.frame = CGRectMake(4,y1,left-8,key);
        _afmfButton.frame = CGRectMake(4,y2,left-8,key);
        _zoomRuler.frame = CGRectMake(left,y1,length,key);
        _focusWheel.transform = CGAffineTransformMakeRotation(M_PI_2);
        _focusWheel.bounds = CGRectMake(0,0,key,length);
        _focusWheel.center = CGPointMake(left+length/2,y2+key/2);
        return;
    }
    _focusWheel.transform = CGAffineTransformIdentity;
    const CGFloat gap = H >= 376 ? 6 : 4, key = 44, label = H >= 376 ? 32 : 28;
    const CGFloat rulerSpace = MAX(0.0, H - (2*pad + label + key + 3*gap));
    const CGFloat zoomHeight = floor(rulerSpace/2);
    _leftDivider.frame = CGRectMake(0,0,kCMHairlineWidth,H);
    _zoomValueLabel.frame = CGRectMake(pad,pad,width,label);
    _zoomRuler.frame = CGRectMake(pad,pad+label+gap,width,zoomHeight);
    _afmfButton.frame = CGRectMake(pad,CGRectGetMaxY(_zoomRuler.frame)+gap,width,key);
    _focusWheel.frame = CGRectMake(pad,CGRectGetMaxY(_afmfButton.frame)+gap,width,rulerSpace-zoomHeight);
}

- (void)layoutRecordCore {
    CGFloat s = _recordButton.bounds.size.width;
    if (_isRecording) {
        CGFloat core = 21.0;
        _recordCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordCore.layer.cornerRadius = 5.0;
    } else {
        CGFloat core = 42.0;
        _recordCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordCore.layer.cornerRadius = core * 0.5;
    }
}

#pragma mark - State Sync (Single Source of Truth: CMCameraState)

- (void)syncWithCameraState:(CMCameraState *)state {
    if (!state) return;

    BOOL frontChanged = (_isFrontActive != state.isFrontCameraActive);
    _isFrontActive = state.isFrontCameraActive;
    NSArray<NSNumber *> *stops = _isFrontActive ? @[@1.0] : (state.rearOpticalZoomStops ?: @[@1.0]);
    [_zoomRuler configureMinZoom:state.currentZoomMin
                         maxZoom:state.currentZoomMax
                    opticalStops:stops];

    // Never yank readout or ruler while user is actively dragging or target is authoritative
    float readbackGlobalZoom = state.globalZoomFactor;
    if (!_suppressZoomReadback && !_zoomRuler.isInteracting && readbackGlobalZoom > 0.1f && (frontChanged || fabsf(readbackGlobalZoom-_currentZoomFactor) > .0001f)) {
        _currentZoomFactor = readbackGlobalZoom;
        [_zoomRuler setZoomFromCamera:readbackGlobalZoom animated:YES];
        _zoomValueLabel.text = [NSString stringWithFormat:@"%.2f×", readbackGlobalZoom];
    }

    if (!_focusWheel.tracking && CACurrentMediaTime() >= _focusReleaseUntil) {
        self.autoFocusEnabled = state.focusAuto;
        self.currentFocusNormalized = state.focusValue;
    }
}

- (void)mirrorLiveZoomFromPeer:(float)zoomFactor {
    if (_zoomRuler.isInteracting || self.hidden || fabsf(_currentZoomFactor-zoomFactor)<.0001f) return;
    _currentZoomFactor = zoomFactor;
    _zoomValueLabel.text = [NSString stringWithFormat:@"%.2f×", zoomFactor];
    [_zoomRuler setZoomFromUserAction:zoomFactor animated:NO];
}

- (void)setIsRecording:(BOOL)isRecording {
    if (_isRecording == isRecording) return;
    _isRecording = isRecording;
    _recordProtection.eligible = (_isRecording && _recordSafetyLockEnabled);
    [UIView animateWithDuration:0.18 animations:^{
        [self layoutRecordCore];
        self->_recordButton.layer.borderColor = isRecording
            ? [CMTheme recordRedColor].CGColor
            : [CMTheme textPrimaryColor].CGColor;
    }];
}

- (void)setRecordSafetyLockEnabled:(BOOL)recordSafetyLockEnabled {
    _recordSafetyLockEnabled = recordSafetyLockEnabled;
    _recordProtection.eligible = (_isRecording && _recordSafetyLockEnabled);
}

- (void)setAutoFocusEnabled:(BOOL)autoFocusEnabled {
    if (_autoFocusEnabled == autoFocusEnabled) return;
    _autoFocusEnabled = autoFocusEnabled;
    [self updateAFMFAppearance];
}

- (void)setCurrentZoomFactor:(float)currentZoomFactor {
    _currentZoomFactor = currentZoomFactor;
    if (!_suppressZoomReadback && !_zoomRuler.isInteracting) {
        [_zoomRuler setZoomFromCamera:currentZoomFactor animated:NO];
        _zoomValueLabel.text = [NSString stringWithFormat:@"%.2f×", currentZoomFactor];
    }
}

- (void)setCurrentFocusNormalized:(float)currentFocusNormalized {
    float clamped = fmaxf(0.0f, fminf(1.0f, currentFocusNormalized));
    if (_currentFocusNormalized == clamped) return;
    _currentFocusNormalized = clamped;
    _focusWheel.value = _currentFocusNormalized;
    [self updateAFMFAppearance];
}

- (void)reloadLocalizedStrings {
    [self updateAFMFAppearance];
}

- (void)updateAFMFAppearance {
    NSString *mode = _autoFocusEnabled ? @"AF" : @"MF";
    NSString *value = [NSString stringWithFormat:@"%.2f", _currentFocusNormalized];
    UIFont *modeFont = [UIFont monospacedDigitSystemFontOfSize:12.0 weight:UIFontWeightSemibold];
    UIFont *valueFont = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightSemibold];
    UIColor *ink = [CMTheme textPrimaryColor];
    NSMutableAttributedString *title = [[NSMutableAttributedString alloc]
        initWithString:[mode stringByAppendingString:@" "]
            attributes:@{NSFontAttributeName: modeFont, NSForegroundColorAttributeName: ink}];
    [title appendAttributedString:[[NSAttributedString alloc]
        initWithString:value
            attributes:@{NSFontAttributeName: valueFont, NSForegroundColorAttributeName: ink}]];
    [_afmfButton setAttributedTitle:[title copy] forState:UIControlStateNormal];
    _afmfButton.layer.borderColor = [ink colorWithAlphaComponent:0.6].CGColor;
    _afmfButton.accessibilityLabel = _autoFocusEnabled ? CML(@"rail.af") : CML(@"rail.mf");
    _afmfButton.accessibilityValue = value;
    _afmfButton.accessibilityTraits = UIAccessibilityTraitButton;
}

#pragma mark - Actions

- (void)handleCleanTap {
    if ([self.delegate respondsToSelector:@selector(rightControlRailDidTapCleanFeed:)]) {
        [self.delegate rightControlRailDidTapCleanFeed:self];
    }
}

- (void)handleRecordTouchDown {
    _suppressNextRecordTap = NO;
    [_recordProtection beginProtection];
}

- (void)handleRecordTouchCancel {
    [_recordProtection cancelProtection];
}

- (void)handleRecordTap {
    [_recordProtection cancelProtection];
    if (_suppressNextRecordTap) {
        _suppressNextRecordTap = NO;
        return;
    }
    if (_isRecording && _recordSafetyLockEnabled) {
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
        _suppressNextRecordTap = YES;
        [_recordProtection completeProtection];
        if ([self.delegate respondsToSelector:@selector(rightControlRailDidTriggerRecord:)]) {
            [self.delegate rightControlRailDidTriggerRecord:self];
        }
    } else if (gr.state == UIGestureRecognizerStateBegan ||
               gr.state == UIGestureRecognizerStateEnded ||
               gr.state == UIGestureRecognizerStateCancelled ||
               gr.state == UIGestureRecognizerStateFailed) {
        [_recordProtection cancelProtection];
    }
}

- (void)handleAFMFTap {
    _focusReleaseUntil = 0;
    self.autoFocusEnabled = !_autoFocusEnabled;
    if ([self.delegate respondsToSelector:@selector(rightControlRail:didToggleAutoFocus:)]) {
        [self.delegate rightControlRail:self didToggleAutoFocus:_autoFocusEnabled];
    }
}

@end
