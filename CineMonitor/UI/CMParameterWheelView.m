//
//  CMParameterWheelView.m
//  CineMonitor
//

#import "CMParameterWheelView.h"
#import "CMZoomRulerView.h"
#import "CMTheme.h"
#import "CMLocalization.h"

@interface CMHorizontalTickTrackView : UIView
@property (nonatomic, assign) NSInteger tickCount;
@property (nonatomic, assign) CGFloat tickSpacing;
@property (nonatomic, assign) CGFloat sidePadding;
@end

@implementation CMHorizontalTickTrackView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    self.opaque = NO;
    return self;
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx || _tickCount <= 0) return;

    CGFloat h = rect.size.height;
    for (NSInteger i = 0; i < _tickCount; i++) {
        CGFloat x = _sidePadding + i * _tickSpacing;
        BOOL major = (i % 5 == 0);
        UIColor *col = major ? [CMTheme textPrimaryColor] : [CMTheme textSecondaryColor];
        [col setStroke];
        CGContextSetLineWidth(ctx, major ? 1.5 : 1.0);
        CGFloat tickH = major ? h * 0.56 : h * 0.30;
        CGContextMoveToPoint(ctx, x, h - tickH - 4.0);
        CGContextAddLineToPoint(ctx, x, h - 4.0);
        CGContextStrokePath(ctx);
    }
}

@end

@interface CMParameterWheelView () <UIScrollViewDelegate>
@property (nonatomic, assign, readwrite) CMTopParamSlot activeSlot;

// Left summary (for non-lens params)
@property (nonatomic, strong) UILabel *titleLabel;
@property (nonatomic, strong) UIButton *autoButton;
@property (nonatomic, strong) UILabel *liveValueLabel;

// Center presets & standard ruler (FPS/Shutter/ISO/WB)
@property (nonatomic, strong) UIView *presetsContainer;
@property (nonatomic, strong) NSArray<UIButton *> *presetButtons;
@property (nonatomic, strong) UIScrollView *rulerScrollView;
@property (nonatomic, strong) CMHorizontalTickTrackView *tickTrack;
@property (nonatomic, strong) UIView *centerNeedle;

// Dedicated Lens/Zoom 120Hz ruler + directly-above-needle center readout
@property (nonatomic, strong) UILabel *zoomCenterReadoutLabel;
@property (nonatomic, strong) UILabel *zoomCenterLensBadge;
@property (nonatomic, strong) CMZoomRulerView *zoomRulerView;

@property (nonatomic, strong) UIButton *doneButton;
@property (nonatomic, strong) UIView *bottomDivider;

@property (nonatomic, strong) NSArray<NSNumber *> *presetValues;
@property (nonatomic, strong) NSArray<NSString *> *presetTitles;
@property (nonatomic, copy) NSArray<CMCameraLens *> *dynamicLenses;
@property (nonatomic, copy, nullable) NSString *activeLensCameraId;
@property (nonatomic, assign) BOOL lensPickerMode;
@property (nonatomic, assign) BOOL isLensLocked;
@property (nonatomic, assign) BOOL hasAutoChip;

@property (nonatomic, assign) double minValue;
@property (nonatomic, assign) double maxValue;
@property (nonatomic, assign) double stepValue;
@property (nonatomic, assign) double currentValue;
@property (nonatomic, assign) BOOL isAuto;
@property (nonatomic, assign) BOOL supportsAuto;
@property (nonatomic, assign) BOOL programmaticScroll;
@property (nonatomic, assign) CFTimeInterval lastEmitTime;
@end

@implementation CMParameterWheelView

static const CGFloat kCMTickSpacing = 12.0;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    _activeSlot = CMTopParamSlotNone;

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_titleLabel];

    _autoButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _autoButton.layer.cornerRadius = 3.0;
    _autoButton.layer.borderWidth = kCMHairlineWidth;
    _autoButton.titleLabel.font = [CMTheme toolLabelFont];
    [_autoButton addTarget:self action:@selector(handleAutoTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_autoButton];

    _liveValueLabel = [[UILabel alloc] init];
    _liveValueLabel.font = [CMTheme paramValueFont];
    _liveValueLabel.textColor = [CMTheme paramAmberColor];
    _liveValueLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_liveValueLabel];

    _presetsContainer = [[UIView alloc] init];
    [self addSubview:_presetsContainer];

    // Standard linear ruler (FPS/Shutter/ISO/WB)
    _rulerScrollView = [[UIScrollView alloc] init];
    _rulerScrollView.showsHorizontalScrollIndicator = NO;
    _rulerScrollView.showsVerticalScrollIndicator = NO;
    _rulerScrollView.decelerationRate = UIScrollViewDecelerationRateFast;
    _rulerScrollView.delegate = self;
    _rulerScrollView.backgroundColor = [CMTheme chromeBgColor];
    _rulerScrollView.layer.cornerRadius = 3.0;
    _rulerScrollView.layer.borderWidth = kCMHairlineWidth;
    _rulerScrollView.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [self addSubview:_rulerScrollView];

    _tickTrack = [[CMHorizontalTickTrackView alloc] init];
    _tickTrack.tickSpacing = kCMTickSpacing;
    [_rulerScrollView addSubview:_tickTrack];

    _centerNeedle = [[UIView alloc] init];
    _centerNeedle.backgroundColor = [CMTheme paramAmberColor];
    _centerNeedle.userInteractionEnabled = NO;
    [self addSubview:_centerNeedle];

    // Dedicated 120Hz Zoom Ruler + Center-Above-Needle Readout
    _zoomCenterReadoutLabel = [[UILabel alloc] init];
    _zoomCenterReadoutLabel.font = [UIFont monospacedDigitSystemFontOfSize:22.0 weight:UIFontWeightBold];
    _zoomCenterReadoutLabel.textColor = [CMTheme paramAmberColor];
    _zoomCenterReadoutLabel.textAlignment = NSTextAlignmentRight;
    _zoomCenterReadoutLabel.hidden = YES;
    [self addSubview:_zoomCenterReadoutLabel];

    _zoomCenterLensBadge = [[UILabel alloc] init];
    _zoomCenterLensBadge.font = [CMTheme telemetryFont];
    _zoomCenterLensBadge.textColor = [CMTheme textPrimaryColor];
    _zoomCenterLensBadge.textAlignment = NSTextAlignmentLeft;
    _zoomCenterLensBadge.hidden = YES;
    [self addSubview:_zoomCenterLensBadge];

    _zoomRulerView = [[CMZoomRulerView alloc] initWithOrientation:CMZoomRulerOrientationHorizontal];
    _zoomRulerView.hidden = YES;
    __weak typeof(self) weakSelf = self;
    _zoomRulerView.onBeginInteraction = ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (s && [s.delegate respondsToSelector:@selector(parameterWheelDidBeginZoomInteraction:)]) {
            [s.delegate parameterWheelDidBeginZoomInteraction:s];
        }
    };
    _zoomRulerView.onZoomChanged = ^(float targetZoom) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentValue = targetZoom;
        s->_zoomCenterReadoutLabel.text = [NSString stringWithFormat:@"%.2fx", targetZoom];
        if ([s.delegate respondsToSelector:@selector(parameterWheel:didUpdateTargetGlobalZoom:)]) {
            [s.delegate parameterWheel:s didUpdateTargetGlobalZoom:targetZoom];
        }
    };
    _zoomRulerView.onEndInteraction = ^(float finalZoom) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_currentValue = finalZoom;
        s->_zoomCenterReadoutLabel.text = [NSString stringWithFormat:@"%.2fx", finalZoom];
        if ([s.delegate respondsToSelector:@selector(parameterWheel:didEndZoomInteractionWithFinalZoom:)]) {
            [s.delegate parameterWheel:s didEndZoomInteractionWithFinalZoom:finalZoom];
        }
    };
    [self addSubview:_zoomRulerView];

    _doneButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _doneButton.backgroundColor = [CMTheme surfaceHighlightColor];
    _doneButton.layer.cornerRadius = 3.0;
    _doneButton.layer.borderWidth = kCMHairlineWidth;
    _doneButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _doneButton.titleLabel.font = [CMTheme toolLabelFont];
    [_doneButton setTitle:CML(@"wheel.done") forState:UIControlStateNormal];
    [_doneButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_doneButton addTarget:self action:@selector(handleDoneTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_doneButton];

    _bottomDivider = [[UIView alloc] init];
    _bottomDivider.backgroundColor = [CMTheme paramAmberColor];
    [self addSubview:_bottomDivider];

    return self;
}

- (BOOL)isZoomInteracting {
    return _lensPickerMode && _zoomRulerView.isInteracting;
}

- (void)applyModeVisibility {
    BOOL lens = _lensPickerMode;
    _titleLabel.hidden = lens;
    _liveValueLabel.hidden = lens;
    _autoButton.hidden = lens || !_supportsAuto;
    _rulerScrollView.hidden = lens;
    _centerNeedle.hidden = lens;

    _zoomCenterReadoutLabel.hidden = !lens;
    _zoomCenterLensBadge.hidden = !lens;
    _zoomRulerView.hidden = !lens;
}

- (void)configureForSlot:(CMTopParamSlot)slot currentValue:(double)currentValue isAuto:(BOOL)isAuto {
    _activeSlot = slot;
    _isAuto = isAuto;
    _lensPickerMode = NO;
    _dynamicLenses = @[];
    _hasAutoChip = NO;

    NSString *title = @"PARAM";
    switch (slot) {
        case CMTopParamSlotFPS:
            title = CML(@"wheel.title.fps");
            _presetValues = @[@23.976, @24.0, @25.0, @29.97, @30.0, @50.0, @60.0];
            _presetTitles = @[@"23.98", @"24", @"25", @"29.97", @"30", @"50", @"60"];
            _minValue = 23.976; _maxValue = 60.0; _stepValue = 1.0;
            _supportsAuto = NO;
            break;
        case CMTopParamSlotShutter:
            title = CML(@"wheel.title.shutter");
            _presetValues = @[@45.0, @90.0, @144.0, @172.8, @180.0, @270.0, @360.0];
            _presetTitles = @[@"45°", @"90°", @"144°", @"172.8°", @"180°", @"270°", @"360°"];
            _minValue = 11.25; _maxValue = 360.0; _stepValue = 5.0;
            _supportsAuto = YES;
            break;
        case CMTopParamSlotLens:
            [self configureForLensPickerWithLenses:@[]
                                    activeCameraId:nil
                                      isLensLocked:NO
                                        zoomFactor:(float)currentValue
                                           zoomMin:0.5f
                                           zoomMax:15.0f
                                      opticalStops:@[@0.5, @1.0]];
            return;
        case CMTopParamSlotISO:
            title = CML(@"wheel.title.iso");
            _presetValues = @[@50, @100, @200, @400, @800, @1600, @3200];
            _presetTitles = @[@"50", @"100", @"200", @"400", @"800", @"1600", @"3200"];
            _minValue = 50.0; _maxValue = 3200.0; _stepValue = 50.0;
            _supportsAuto = YES;
            break;
        case CMTopParamSlotWB:
            title = CML(@"wheel.title.wb");
            _presetValues = @[@3200, @4300, @5000, @5600, @6500, @7500];
            _presetTitles = @[@"3200K", @"4300K", @"5000K", @"5600K", @"6500K", @"7500K"];
            _minValue = 2500.0; _maxValue = 10000.0; _stepValue = 50.0;
            _supportsAuto = YES;
            break;
        case CMTopParamSlotNone:
            return;
    }

    _currentValue = fmax(_minValue, fmin(_maxValue, currentValue));
    _titleLabel.attributedText = [CMTheme microLabelString:title color:[CMTheme textSecondaryColor]];
    [self applyModeVisibility];
    [self updateAutoButtonStyle];
    [self rebuildPresetButtons];
    [self updateLiveValueText];
    [self setNeedsLayout];
    [self layoutIfNeeded];
    [self scrollRulerToValue:_currentValue animated:NO];
}

- (void)configureForLensPickerWithLenses:(NSArray<CMCameraLens *> *)lenses
                          activeCameraId:(nullable NSString *)activeCameraId
                            isLensLocked:(BOOL)isLensLocked
                              zoomFactor:(float)zoomFactor
                                 zoomMin:(float)zoomMin
                                 zoomMax:(float)zoomMax
                            opticalStops:(NSArray<NSNumber *> *)opticalStops {
    _activeSlot = CMTopParamSlotLens;
    _lensPickerMode = YES;
    _isAuto = NO;
    _supportsAuto = NO;
    _isLensLocked = isLensLocked;
    _dynamicLenses = [lenses copy] ?: @[];
    _activeLensCameraId = [activeCameraId copy];

    NSMutableArray<NSString *> *titles = [NSMutableArray array];
    NSMutableArray<NSNumber *> *vals = [NSMutableArray array];

    // First chip: Auto Cross-Lens Switching mode (distinct from locking a single lens)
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

    [self applyModeVisibility];
    [self rebuildPresetButtons];
    [self updateZoomCenterReadout];
    [self setNeedsLayout];
}

- (void)syncLensStateFromCamera:(CMCameraState *)state isLensLocked:(BOOL)isLensLocked {
    if (!_lensPickerMode || !state) return;
    _isLensLocked = isLensLocked;
    _activeLensCameraId = [state.activeCameraId copy];

    [_zoomRulerView configureMinZoom:state.currentZoomMin
                             maxZoom:state.currentZoomMax
                        opticalStops:(state.isFrontCameraActive ? @[@1.0] : state.rearOpticalZoomStops)];

    if (!_zoomRulerView.isInteracting && state.zoomFactor > 0.1f) {
        _currentValue = state.zoomFactor;
        [_zoomRulerView setZoomFromCamera:state.zoomFactor animated:YES];
    }
    [self updateZoomCenterReadout];
    [self updatePresetHighlights];
}

- (void)updateZoomCenterReadout {
    _zoomCenterReadoutLabel.text = [NSString stringWithFormat:@"%.2fx", _currentValue];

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
        : [NSString stringWithFormat:@" · %@", _isLensLocked ? CML(@"lens.mode_locked") : CML(@"lens.mode_auto")];
    _zoomCenterLensBadge.text = [NSString stringWithFormat:@"%@%@", lensDesc, modeTag];
}

- (void)rebuildPresetButtons {
    for (UIButton *b in _presetButtons) {
        [b removeFromSuperview];
    }
    NSMutableArray *arr = [NSMutableArray array];
    for (NSUInteger i = 0; i < _presetTitles.count; i++) {
        UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
        b.tag = (NSInteger)i;
        b.backgroundColor = [CMTheme chromeBgColor];
        b.layer.cornerRadius = 3.0;
        b.layer.borderWidth = kCMHairlineWidth;
        b.layer.borderColor = [CMTheme hairlineColor].CGColor;
        b.titleLabel.font = [CMTheme telemetryFont];
        b.titleLabel.adjustsFontSizeToFitWidth = YES;
        b.titleLabel.minimumScaleFactor = 0.8;
        [b setTitle:_presetTitles[i] forState:UIControlStateNormal];
        [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
        [b addTarget:self action:@selector(handlePresetTap:) forControlEvents:UIControlEventTouchUpInside];
        [_presetsContainer addSubview:b];
        [arr addObject:b];
    }
    _presetButtons = arr;
    [self updatePresetHighlights];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    CGFloat rightW = 86.0;

    if (_lensPickerMode) {
        // Lens / Zoom Panel Layout:
        // Top row (y: 6..32): Dynamic physical lenses + Auto Switch chip
        // Middle row (y: 34..60): LARGE centered live zoom readout DIRECTLY above the center needle!
        // Bottom row (y: 62..H-6): Full-width 120Hz CMZoomRulerView
        CGFloat padX = 16.0;
        CGFloat contentW = W - padX - rightW - 18.0;

        _presetsContainer.frame = CGRectMake(padX, 6.0, contentW, 28.0);
        if (_presetButtons.count > 0) {
            CGFloat gap = 6.0;
            CGFloat btnW = floor((contentW - gap * (_presetButtons.count - 1)) / _presetButtons.count);
            for (NSUInteger i = 0; i < _presetButtons.count; i++) {
                _presetButtons[i].frame = CGRectMake(i * (btnW + gap), 0, btnW, 28.0);
            }
        }

        CGFloat rulerCenterX = padX + contentW * 0.5;
        _zoomCenterReadoutLabel.frame = CGRectMake(rulerCenterX - 110.0, 35.0, 96.0, 26.0);
        _zoomCenterLensBadge.frame = CGRectMake(rulerCenterX - 6.0, 38.0, 260.0, 22.0);

        CGFloat rulerY = 63.0;
        CGFloat rulerH = MAX(32.0, H - rulerY - 6.0);
        _zoomRulerView.frame = CGRectMake(padX, rulerY, contentW, rulerH);

        _doneButton.frame = CGRectMake(W - rightW - 10.0, (H - 44.0) * 0.5, rightW, 44.0);
        _bottomDivider.frame = CGRectMake(0, H - 1.5, W, 1.5);
        return;
    }

    // Standard Non-Lens Parameter Panel Layout
    CGFloat leftW = 136.0;
    CGFloat centerX = leftW + 8.0;
    CGFloat centerW = W - leftW - rightW - 24.0;

    _titleLabel.frame = CGRectMake(8, 10, leftW - 16, 12);
    _liveValueLabel.frame = CGRectMake(8, 24, leftW - 16, 24);
    _autoButton.frame = CGRectMake(24, 52, leftW - 48, 22);

    _presetsContainer.frame = CGRectMake(centerX, 8, centerW, 30);
    if (_presetButtons.count > 0) {
        CGFloat gap = 6.0;
        CGFloat btnW = floor((centerW - gap * (_presetButtons.count - 1)) / _presetButtons.count);
        for (NSUInteger i = 0; i < _presetButtons.count; i++) {
            _presetButtons[i].frame = CGRectMake(i * (btnW + gap), 0, btnW, 30);
        }
    }

    CGFloat rulerY = 44.0;
    CGFloat rulerH = H - rulerY - 8.0;
    _rulerScrollView.frame = CGRectMake(centerX, rulerY, centerW, rulerH);

    NSInteger steps = MAX(1, (NSInteger)llround((_maxValue - _minValue) / _stepValue));
    CGFloat sidePad = centerW * 0.5;
    CGFloat contentW = sidePad * 2.0 + steps * kCMTickSpacing;
    _rulerScrollView.contentSize = CGSizeMake(contentW, rulerH);
    _tickTrack.tickCount = steps + 1;
    _tickTrack.sidePadding = sidePad;
    _tickTrack.frame = CGRectMake(0, 0, contentW, rulerH);
    [_tickTrack setNeedsDisplay];

    _centerNeedle.frame = CGRectMake(centerX + centerW * 0.5 - 1.0, rulerY, 2.0, rulerH);
    _doneButton.frame = CGRectMake(W - rightW - 8.0, (H - 42.0) * 0.5, rightW, 42.0);
    _bottomDivider.frame = CGRectMake(0, H - 1.5, W, 1.5);
}

#pragma mark - Value Formatting & Sync

- (NSString *)formattedValue:(double)val {
    switch (_activeSlot) {
        case CMTopParamSlotFPS:     return [NSString stringWithFormat:@"%.2f", val];
        case CMTopParamSlotShutter: return [NSString stringWithFormat:@"%.1f°", val];
        case CMTopParamSlotLens:    return [NSString stringWithFormat:@"%.2fx", val];
        case CMTopParamSlotISO:     return [NSString stringWithFormat:@"%.0f", val];
        case CMTopParamSlotWB:      return [NSString stringWithFormat:@"%.0fK", val];
        default:                    return @"--";
    }
}

- (void)updateLiveValueText {
    _liveValueLabel.text = [self formattedValue:_currentValue];
}

- (void)reloadLocalizedStrings {
    [_doneButton setTitle:CML(@"wheel.done") forState:UIControlStateNormal];
    [self updateAutoButtonStyle];
    if (_lensPickerMode) {
        [self updateZoomCenterReadout];
        if (_hasAutoChip && _presetButtons.count > 0) {
            [_presetButtons[0] setTitle:CML(@"lens.auto_switch_chip") forState:UIControlStateNormal];
        }
    } else if (_activeSlot != CMTopParamSlotNone) {
        [self configureForSlot:_activeSlot currentValue:_currentValue isAuto:_isAuto];
    }
}

- (void)updateAutoButtonStyle {
    [_autoButton setTitle:(_isAuto ? CML(@"wheel.auto") : CML(@"wheel.manual")) forState:UIControlStateNormal];
    _autoButton.backgroundColor = _isAuto ? [CMTheme paramAmberColor] : [CMTheme chromeBgColor];
    [_autoButton setTitleColor:(_isAuto ? [CMTheme canvasBlackColor] : [CMTheme textSecondaryColor])
                      forState:UIControlStateNormal];
    _autoButton.layer.borderColor = _isAuto ? [CMTheme paramAmberColor].CGColor : [CMTheme hairlineColor].CGColor;
}

- (void)updatePresetHighlights {
    if (_lensPickerMode) {
        NSUInteger offset = _hasAutoChip ? 1 : 0;
        if (_hasAutoChip && _presetButtons.count > 0) {
            UIButton *autoChip = _presetButtons[0];
            BOOL autoOn = !_isLensLocked;
            autoChip.layer.borderColor = autoOn ? [CMTheme assistCyanColor].CGColor : [CMTheme hairlineColor].CGColor;
            [autoChip setTitleColor:(autoOn ? [CMTheme assistCyanColor] : [CMTheme textSecondaryColor])
                           forState:UIControlStateNormal];
        }
        for (NSUInteger i = 0; i < _dynamicLenses.count && (i + offset) < _presetButtons.count; i++) {
            CMCameraLens *lens = _dynamicLenses[i];
            BOOL match = (_activeLensCameraId.length > 0 && [lens.cameraId isEqualToString:_activeLensCameraId]);
            UIButton *b = _presetButtons[i + offset];
            b.layer.borderColor = match ? [CMTheme paramAmberColor].CGColor : [CMTheme hairlineColor].CGColor;
            [b setTitleColor:(match ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor]) forState:UIControlStateNormal];
        }
        return;
    }
    for (NSUInteger i = 0; i < _presetButtons.count; i++) {
        double pv = _presetValues[i].doubleValue;
        BOOL match = (fabs(pv - _currentValue) <= (_stepValue * 0.45));
        UIButton *b = _presetButtons[i];
        b.layer.borderColor = match ? [CMTheme paramAmberColor].CGColor : [CMTheme hairlineColor].CGColor;
        [b setTitleColor:(match ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor]) forState:UIControlStateNormal];
    }
}

- (void)scrollRulerToValue:(double)val animated:(BOOL)animated {
    if (_stepValue <= 0) return;
    double idx = (val - _minValue) / _stepValue;
    CGFloat offsetX = (CGFloat)(idx * kCMTickSpacing);
    _programmaticScroll = YES;
    [_rulerScrollView setContentOffset:CGPointMake(offsetX, 0) animated:animated];
    _programmaticScroll = NO;
}

#pragma mark - UIScrollViewDelegate (Standard Non-Lens Ruler)

- (void)scrollViewDidScroll:(UIScrollView *)scrollView {
    if (_programmaticScroll || _lensPickerMode || _stepValue <= 0) return;
    if (!scrollView.isDragging && !scrollView.isDecelerating) return;
    double stepIdx = round(scrollView.contentOffset.x / kCMTickSpacing);
    double val = fmax(_minValue, fmin(_maxValue, _minValue + stepIdx * _stepValue));
    if (fabs(val - _currentValue) < 1e-4) return;

    _currentValue = val;
    if (_isAuto && _supportsAuto) {
        _isAuto = NO;
        [self updateAutoButtonStyle];
    }
    [self updateLiveValueText];
    [self updatePresetHighlights];

    CFTimeInterval now = CACurrentMediaTime();
    if (now - _lastEmitTime >= (1.0 / 15.0)) {
        _lastEmitTime = now;
        [self emitCurrentValue];
    }
}

- (void)scrollViewDidEndDragging:(UIScrollView *)scrollView willDecelerate:(BOOL)decelerate {
    if (!_lensPickerMode && !decelerate) {
        [self scrollRulerToValue:_currentValue animated:YES];
        [self emitCurrentValue];
    }
}

- (void)scrollViewDidEndDecelerating:(UIScrollView *)scrollView {
    if (!_lensPickerMode) {
        [self scrollRulerToValue:_currentValue animated:YES];
        [self emitCurrentValue];
    }
}

- (void)emitCurrentValue {
    if ([self.delegate respondsToSelector:@selector(parameterWheel:didSelectSlot:value:displayLabel:)]) {
        [self.delegate parameterWheel:self didSelectSlot:_activeSlot value:_currentValue displayLabel:[self formattedValue:_currentValue]];
    }
}

#pragma mark - Actions

- (void)handlePresetTap:(UIButton *)sender {
    if (_lensPickerMode) {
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

    if (sender.tag < 0 || (NSUInteger)sender.tag >= _presetValues.count) return;
    _currentValue = _presetValues[sender.tag].doubleValue;
    if (_isAuto && _supportsAuto) {
        _isAuto = NO;
        [self updateAutoButtonStyle];
    }
    [self updateLiveValueText];
    [self updatePresetHighlights];
    [self scrollRulerToValue:_currentValue animated:YES];
    [self emitCurrentValue];
}

- (void)handleAutoTap {
    _isAuto = !_isAuto;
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

@end
