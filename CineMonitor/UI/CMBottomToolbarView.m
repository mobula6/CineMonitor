//
//  CMBottomToolbarView.m
//  CineMonitor
//

#import "CMBottomToolbarView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"

#pragma mark - Dual-Channel Peak-Hold Audio Meter

@interface CMAudioLevelMeterView : UIControl
@property (nonatomic, assign) float leftDB;
@property (nonatomic, assign) float rightDB;
@property (nonatomic, assign) float peakLeftDB;
@property (nonatomic, assign) float peakRightDB;
@property (nonatomic, assign) BOOL muted;
@end

@implementation CMAudioLevelMeterView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.layer.borderWidth = kCMHairlineWidth;
    _leftDB = -60.0f;
    _rightDB = -60.0f;
    _peakLeftDB = -60.0f;
    _peakRightDB = -60.0f;
    return self;
}

- (void)setMuted:(BOOL)muted {
    _muted = muted;
    [self setNeedsDisplay];
}

static inline CGFloat CMDBToNormalized(float db) {
    float clamped = fmaxf(-60.0f, fminf(0.0f, db));
    return (CGFloat)((clamped + 60.0f) / 60.0f);
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;

    CGFloat w = rect.size.width;
    CGFloat iconX = 8.0;
    UIImage *spIcon = [CMVectorIcons iconOfType:(_muted ? CMVectorIconAudioMuted : CMVectorIconAudioOn)
                                           size:CGSizeMake(16, 16)
                                          color:(_muted ? [CMTheme recordRedColor] : [CMTheme textSecondaryColor])];
    [spIcon drawAtPoint:CGPointMake(iconX, 14.0)];

    CGFloat meterX = 32.0;
    CGFloat meterW = w - meterX - 10.0;
    if (meterW < 40.0) return;

    CGFloat barH = 9.0;
    CGFloat yL = 12.0;
    CGFloat yR = 25.0;

    [self drawChannelBarInContext:ctx frame:CGRectMake(meterX, yL, meterW, barH) levelDB:_leftDB peakDB:_peakLeftDB];
    [self drawChannelBarInContext:ctx frame:CGRectMake(meterX, yR, meterW, barH) levelDB:_rightDB peakDB:_peakRightDB];

    // Scale labels (-48, -24, -12, -6, 0)
    NSDictionary *tickAttrs = @{
        NSFontAttributeName: [CMTheme scaleTickFont],
        NSForegroundColorAttributeName: [CMTheme textSecondaryColor]
    };
    const float ticks[5] = {-48.0f, -24.0f, -12.0f, -6.0f, 0.0f};
    NSArray<NSString *> *labels = @[@"-48", @"-24", @"-12", @"-6", @"0"];
    for (int i = 0; i < 5; i++) {
        CGFloat nx = CMDBToNormalized(ticks[i]);
        CGFloat tx = meterX + nx * meterW;
        if (i == 4) tx -= 8.0; else tx -= 9.0;
        [labels[i] drawAtPoint:CGPointMake(tx, 40.0) withAttributes:tickAttrs];
    }
}

- (void)drawChannelBarInContext:(CGContextRef)ctx frame:(CGRect)f levelDB:(float)db peakDB:(float)peakDB {
    [[CMTheme canvasBlackColor] setFill];
    CGContextFillRect(ctx, f);

    CGFloat norm = _muted ? 0.0 : CMDBToNormalized(db);
    CGFloat fillW = norm * f.size.width;
    if (fillW > 0.5) {
        // Green up to -12dB (0.80), Amber -12..-3dB (0.80..0.95), Red -3..0dB (0.95..1.0)
        CGFloat xGreenEnd = f.size.width * 0.80;
        CGFloat xAmberEnd = f.size.width * 0.95;

        CGFloat gW = MIN(fillW, xGreenEnd);
        if (gW > 0) {
            [[CMTheme safeGreenColor] setFill];
            CGContextFillRect(ctx, CGRectMake(f.origin.x, f.origin.y, gW, f.size.height));
        }
        if (fillW > xGreenEnd) {
            CGFloat aW = MIN(fillW, xAmberEnd) - xGreenEnd;
            [[CMTheme warnOrangeColor] setFill];
            CGContextFillRect(ctx, CGRectMake(f.origin.x + xGreenEnd, f.origin.y, aW, f.size.height));
        }
        if (fillW > xAmberEnd) {
            CGFloat rW = fillW - xAmberEnd;
            [[CMTheme recordRedColor] setFill];
            CGContextFillRect(ctx, CGRectMake(f.origin.x + xAmberEnd, f.origin.y, rW, f.size.height));
        }
    }

    // Peak-hold cursor
    if (!_muted && peakDB > -58.0f) {
        CGFloat px = f.origin.x + CMDBToNormalized(peakDB) * (f.size.width - 2.0);
        UIColor *peakColor = (peakDB >= -1.0f) ? [CMTheme recordRedColor] : [CMTheme textPrimaryColor];
        [peakColor setFill];
        CGContextFillRect(ctx, CGRectMake(px, f.origin.y, 2.0, f.size.height));
    }
}

@end

#pragma mark - Monitor Assist Button

@interface CMToolButton : UIControl
@property (nonatomic, assign) CMMonitorToolType toolType;
@property (nonatomic, assign) CMVectorIconType iconType;
@property (nonatomic, strong) UIImageView *iconView;
@property (nonatomic, strong) UILabel *titleLabel;
@property (nonatomic, strong) UIView *activeBar;
@property (nonatomic, assign) BOOL toolActive;
@end

@implementation CMToolButton

- (instancetype)initWithToolType:(CMMonitorToolType)toolType
                        iconType:(CMVectorIconType)iconType
                           title:(NSString *)title {
    self = [super initWithFrame:CGRectZero];
    if (!self) return nil;
    _toolType = toolType;
    _iconType = iconType;
    self.backgroundColor = [CMTheme surfaceColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderWidth = kCMHairlineWidth;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;

    _iconView = [[UIImageView alloc] init];
    _iconView.contentMode = UIViewContentModeCenter;
    [self addSubview:_iconView];

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.font = [CMTheme toolLabelFont];
    _titleLabel.text = title;
    _titleLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_titleLabel];

    _activeBar = [[UIView alloc] init];
    _activeBar.backgroundColor = [CMTheme assistCyanColor];
    _activeBar.hidden = YES;
    [self addSubview:_activeBar];

    [self setToolActive:NO];
    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    _iconView.frame = CGRectMake(0, 10, w, 26);
    _titleLabel.frame = CGRectMake(2, 42, w - 4, 14);
    _activeBar.frame = CGRectMake(8, h - 3.0, w - 16, 2.5);
}

- (void)setToolActive:(BOOL)toolActive {
    _toolActive = toolActive;
    UIColor *tint = toolActive ? [CMTheme assistCyanColor] : [CMTheme textSecondaryColor];
    _iconView.image = [CMVectorIcons iconOfType:_iconType size:CGSizeMake(22, 22) color:tint];
    _titleLabel.textColor = toolActive ? [CMTheme textPrimaryColor] : [CMTheme textSecondaryColor];
    _activeBar.hidden = !toolActive;
    self.layer.borderColor = toolActive ? [[CMTheme assistCyanColor] colorWithAlphaComponent:0.55].CGColor : [CMTheme hairlineColor].CGColor;
}

- (void)setHighlighted:(BOOL)highlighted {
    [super setHighlighted:highlighted];
    [CMTheme animatePressFeedbackOnView:self pressed:highlighted];
}

@end

#pragma mark - CMBottomToolbarView

@interface CMBottomToolbarView ()
@property (nonatomic, strong) UIView *topDivider;
@property (nonatomic, strong) NSArray<CMToolButton *> *toolButtons;
@property (nonatomic, strong) CMAudioLevelMeterView *audioMeter;
@property (nonatomic, strong) UIButton *cleanButton;
@property (nonatomic, strong) UIButton *railButton;
@property (nonatomic, strong) UIButton *recordButton;
@property (nonatomic, strong) UIView *recordInnerCore;
@end

@implementation CMBottomToolbarView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme chromeBgColor];

    _topDivider = [[UIView alloc] init];
    _topDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_topDivider];

    NSArray *defs = @[
        @[@(CMMonitorToolPeaking),    @(CMVectorIconPeaking),    @"tool.peak"],
        @[@(CMMonitorToolZebra),      @(CMVectorIconZebra),      @"tool.zebra"],
        @[@(CMMonitorToolFalseColor), @(CMVectorIconFalseColor), @"tool.false_color"],
        @[@(CMMonitorToolHistogram),  @(CMVectorIconHistogram),  @"tool.histogram"],
        @[@(CMMonitorToolWaveform),   @(CMVectorIconWaveform),   @"tool.waveform"],
        @[@(CMMonitorToolFrameGuide), @(CMVectorIconFrameGuide), @"tool.frame"],
        @[@(CMMonitorToolLUT),        @(CMVectorIconLUT),        @"tool.lut"],
        @[@(CMMonitorToolTransform),  @(CMVectorIconTransform),  @"tool.transform"]
    ];

    NSMutableArray<CMToolButton *> *btns = [NSMutableArray arrayWithCapacity:defs.count];
    for (NSArray *d in defs) {
        CMToolButton *b = [[CMToolButton alloc] initWithToolType:[d[0] integerValue]
                                                        iconType:[d[1] integerValue]
                                                           title:CML(d[2])];
        [b addTarget:self action:@selector(handleToolTap:) forControlEvents:UIControlEventTouchUpInside];
        UILongPressGestureRecognizer *lp = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleToolLongPress:)];
        lp.minimumPressDuration = 0.35;
        [b addGestureRecognizer:lp];
        [self addSubview:b];
        [btns addObject:b];
    }
    _toolButtons = btns;

    _audioMeter = [[CMAudioLevelMeterView alloc] init];
    [_audioMeter addTarget:self action:@selector(handleAudioTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_audioMeter];

    _cleanButton = [self makeActionButtonWithIcon:CMVectorIconCleanFeed title:CML(@"tool.clean") action:@selector(handleCleanTap)];
    [self addSubview:_cleanButton];

    _railButton = [self makeActionButtonWithIcon:CMVectorIconControlRail title:CML(@"tool.rail") action:@selector(handleRailTap)];
    [self addSubview:_railButton];

    // Large tactile bottom-right REC button (visible in Standard Zero-Occlusion mode)
    _recordButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _recordButton.backgroundColor = [CMTheme canvasBlackColor];
    _recordButton.layer.cornerRadius = 33.0;
    _recordButton.layer.borderWidth = 2.5;
    _recordButton.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    [_recordButton addTarget:self action:@selector(handleRecordTap) forControlEvents:UIControlEventTouchUpInside];
    UILongPressGestureRecognizer *recHold = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleRecordLongPress:)];
    recHold.minimumPressDuration = 0.35;
    [_recordButton addGestureRecognizer:recHold];
    [self addSubview:_recordButton];

    _recordInnerCore = [[UIView alloc] init];
    _recordInnerCore.userInteractionEnabled = NO;
    _recordInnerCore.backgroundColor = [CMTheme recordRedColor];
    _recordInnerCore.layer.cornerRadius = 24.0;
    [_recordButton addSubview:_recordInnerCore];

    return self;
}

- (UIButton *)makeActionButtonWithIcon:(CMVectorIconType)iconType title:(NSString *)title action:(SEL)sel {
    UIButton *btn = [UIButton buttonWithType:UIButtonTypeCustom];
    btn.backgroundColor = [CMTheme surfaceColor];
    btn.layer.cornerRadius = 3.0;
    btn.layer.borderWidth = kCMHairlineWidth;
    btn.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [btn setImage:[CMVectorIcons iconOfType:iconType size:CGSizeMake(20, 20) color:[CMTheme textPrimaryColor]]
         forState:UIControlStateNormal];
    [btn setTitle:title forState:UIControlStateNormal];
    btn.titleLabel.font = [CMTheme toolLabelFont];
    [btn setTitleColor:[CMTheme textSecondaryColor] forState:UIControlStateNormal];
    btn.imageEdgeInsets = UIEdgeInsetsMake(-16, 16, 0, 0);
    btn.titleEdgeInsets = UIEdgeInsetsMake(28, -20, 0, 0);
    [btn addTarget:self action:sel forControlEvents:UIControlEventTouchUpInside];
    return btn;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    // Leave 18pt bottom safe guard against iOS 10 Control Center swipe-up gesture
    CGFloat usableH = self.bounds.size.height - kCMBottomSafeGuardHeight;
    CGFloat btnH = MIN(68.0, usableH - 12.0);
    CGFloat btnY = floor((usableH - btnH) * 0.5) + 2.0;

    _topDivider.frame = CGRectMake(0, 0, W, kCMHairlineWidth);

    // 8 Assist Tool buttons on left
    CGFloat leftPad = 12.0;
    CGFloat gap = 6.0;
    CGFloat rightControlW = _rightRailExpanded ? 128.0 : 206.0;
    CGFloat audioW = MAX(170.0, MIN(240.0, W - rightControlW - 560.0));
    CGFloat toolsAvailW = W - leftPad - rightControlW - audioW - 28.0;
    CGFloat toolW = floor((toolsAvailW - gap * 7.0) / 8.0);
    toolW = MAX(52.0, MIN(68.0, toolW));

    CGFloat x = leftPad;
    for (CMToolButton *b in _toolButtons) {
        b.frame = CGRectMake(x, btnY, toolW, btnH);
        x += toolW + gap;
    }

    // Audio meter in center-right
    _audioMeter.frame = CGRectMake(x + 8.0, btnY + 4.0, audioW, btnH - 8.0);

    // Right controls
    CGFloat rx = W - 14.0;
    if (!_rightRailExpanded) {
        _recordButton.hidden = NO;
        CGFloat recSize = 66.0;
        _recordButton.frame = CGRectMake(rx - recSize, floor((usableH - recSize) * 0.5) + 2.0, recSize, recSize);
        _recordButton.layer.cornerRadius = recSize * 0.5;
        [self layoutRecordCore];
        rx -= (recSize + 10.0);
    } else {
        _recordButton.hidden = YES;
    }

    CGFloat ctrlW = 54.0;
    _railButton.frame = CGRectMake(rx - ctrlW, btnY, ctrlW, btnH);
    rx -= (ctrlW + 6.0);
    _cleanButton.frame = CGRectMake(rx - ctrlW, btnY, ctrlW, btnH);
}

- (void)layoutRecordCore {
    CGFloat s = _recordButton.bounds.size.width;
    if (_isRecording) {
        CGFloat core = 24.0;
        _recordInnerCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordInnerCore.layer.cornerRadius = 5.0;
    } else {
        CGFloat core = 48.0;
        _recordInnerCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordInnerCore.layer.cornerRadius = core * 0.5;
    }
}

#pragma mark - State Sync

- (void)reloadLocalizedStrings {
    NSArray<NSString *> *keys = @[
        @"tool.peak", @"tool.zebra", @"tool.false_color", @"tool.histogram",
        @"tool.waveform", @"tool.frame", @"tool.lut", @"tool.transform"
    ];
    for (NSUInteger i = 0; i < _toolButtons.count && i < keys.count; i++) {
        _toolButtons[i].titleLabel.text = CML(keys[i]);
    }
    [_cleanButton setTitle:CML(@"tool.clean") forState:UIControlStateNormal];
    [_railButton setTitle:CML(@"tool.rail") forState:UIControlStateNormal];
}

- (void)syncWithRenderConfig:(CMRenderConfig)config {
    _toolButtons[CMMonitorToolPeaking].toolActive    = config.peakingEnabled;
    _toolButtons[CMMonitorToolZebra].toolActive      = config.zebraEnabled;
    _toolButtons[CMMonitorToolFalseColor].toolActive = config.falseColorEnabled;
    _toolButtons[CMMonitorToolHistogram].toolActive  = (config.scopeMode == CMScopeModeHistogramLuma ||
                                                        config.scopeMode == CMScopeModeHistogramRGB);
    _toolButtons[CMMonitorToolWaveform].toolActive   = (config.scopeMode == CMScopeModeWaveformLuma);
    _toolButtons[CMMonitorToolFrameGuide].toolActive = (config.frameGuideAspect != CMFrameGuideAspectNone ||
                                                        config.ruleOfThirdsEnabled ||
                                                        config.centerCrossEnabled ||
                                                        config.safeAreaEnabled);
    _toolButtons[CMMonitorToolLUT].toolActive        = config.lutEnabled;
    _toolButtons[CMMonitorToolTransform].toolActive  = (config.mirrorHorizontal ||
                                                        config.flipVertical ||
                                                        config.rotation != CMVideoRotation0 ||
                                                        config.zoomScale > 1.01f);
}

- (void)setRightRailExpanded:(BOOL)rightRailExpanded {
    _rightRailExpanded = rightRailExpanded;
    _railButton.layer.borderColor = rightRailExpanded
        ? [CMTheme paramAmberColor].CGColor
        : [CMTheme hairlineColor].CGColor;
    [self setNeedsLayout];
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

- (void)setAudioMuted:(BOOL)audioMuted {
    _audioMuted = audioMuted;
    _audioMeter.muted = audioMuted;
}

- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB {
    _audioMeter.leftDB = leftDB;
    _audioMeter.rightDB = rightDB;
    _audioMeter.peakLeftDB = peakLeftDB;
    _audioMeter.peakRightDB = peakRightDB;
    [_audioMeter setNeedsDisplay];
}

#pragma mark - Actions

- (void)handleToolTap:(CMToolButton *)sender {
    if ([self.delegate respondsToSelector:@selector(bottomToolbar:didTapTool:anchorFrame:)]) {
        [self.delegate bottomToolbar:self didTapTool:sender.toolType anchorFrame:sender.frame];
    }
}

- (void)handleToolLongPress:(UILongPressGestureRecognizer *)gr {
    if (gr.state != UIGestureRecognizerStateBegan) return;
    CMToolButton *btn = (CMToolButton *)gr.view;
    if ([self.delegate respondsToSelector:@selector(bottomToolbar:didLongPressTool:anchorFrame:)]) {
        [self.delegate bottomToolbar:self didLongPressTool:btn.toolType anchorFrame:btn.frame];
    }
}

- (void)handleAudioTap {
    if ([self.delegate respondsToSelector:@selector(bottomToolbarDidToggleAudioMute:)]) {
        [self.delegate bottomToolbarDidToggleAudioMute:self];
    }
}

- (void)handleCleanTap {
    if ([self.delegate respondsToSelector:@selector(bottomToolbarDidTapCleanFeed:)]) {
        [self.delegate bottomToolbarDidTapCleanFeed:self];
    }
}

- (void)handleRailTap {
    if ([self.delegate respondsToSelector:@selector(bottomToolbarDidToggleRightRail:)]) {
        [self.delegate bottomToolbarDidToggleRightRail:self];
    }
}

- (void)handleRecordTap {
    [CMTheme animatePressFeedbackOnView:_recordButton pressed:YES];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.07 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [CMTheme animatePressFeedbackOnView:self->_recordButton pressed:NO];
    });
    if (_isRecording && _recordSafetyLockEnabled) {
        if ([self.delegate respondsToSelector:@selector(bottomToolbarDidRequireHoldToStopHint:)]) {
            [self.delegate bottomToolbarDidRequireHoldToStopHint:self];
        }
        return;
    }
    if ([self.delegate respondsToSelector:@selector(bottomToolbarDidTapRecord:)]) {
        [self.delegate bottomToolbarDidTapRecord:self];
    }
}

- (void)handleRecordLongPress:(UILongPressGestureRecognizer *)gr {
    if (gr.state == UIGestureRecognizerStateBegan && _isRecording && _recordSafetyLockEnabled) {
        if ([self.delegate respondsToSelector:@selector(bottomToolbarDidTapRecord:)]) {
            [self.delegate bottomToolbarDidTapRecord:self];
        }
    }
}

@end
