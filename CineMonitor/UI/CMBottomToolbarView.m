//
//  CMBottomToolbarView.m
//  CineMonitor
//

#import "CMBottomToolbarView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"
#import "CMAnimation.h"
#import "CMRecordProtectionView.h"
#import "../Media/CMMeterSmoother.h"
#import <QuartzCore/QuartzCore.h>

#pragma mark - Dual-Channel Peak-Hold Audio Meter (P2-3)

@interface CMAudioLevelMeterView : UIControl
@property (nonatomic, assign) float leftDB;
@property (nonatomic, assign) float rightDB;
@property (nonatomic, assign) float peakLeftDB;
@property (nonatomic, assign) float peakRightDB;
@property (nonatomic, assign) BOOL clippedLeft;
@property (nonatomic, assign) BOOL clippedRight;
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
    self.isAccessibilityElement = YES;
    self.accessibilityTraits = UIAccessibilityTraitButton;
    self.accessibilityLabel = CML(muted ? @"settings.unmute" : @"settings.mute");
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
    UIImage *icon = [CMVectorIcons iconOfType:(_muted ? CMVectorIconAudioMuted : CMVectorIconAudioOn)
                                         size:CGSizeMake(22,22) color:[CMTheme textPrimaryColor]];
    [icon drawAtPoint:CGPointMake(floor((MIN(42,w)-22)/2),floor((rect.size.height-22)/2))];
    CGFloat meterX=44, meterW=w-meterX-14;
    if (meterW<36) return;
    CGFloat barH=8, yL=floor(rect.size.height/2)-17, yR=yL+11;
    [self drawChannelBarInContext:ctx
                            frame:CGRectMake(meterX, yL, meterW, barH)
                          levelDB:_leftDB
                           peakDB:_peakLeftDB
                          clipped:_clippedLeft];
    [self drawChannelBarInContext:ctx
                            frame:CGRectMake(meterX, yR, meterW, barH)
                          levelDB:_rightDB
                           peakDB:_peakRightDB
                          clipped:_clippedRight];

    // Scale labels (-48, -24, -12, -6, 0)
    NSDictionary *tickAttrs = @{
        NSFontAttributeName: [CMTheme scaleTickFont],
        NSForegroundColorAttributeName: [CMTheme textSecondaryColor]
    };
    const float ticks[5] = {-48.0f, -24.0f, -12.0f, -6.0f, 0.0f};
    NSArray<NSString *> *labels = @[@"-48", @"-24", @"-12", @"-6", @"0"];
    if (meterW < 54) return;
    CGFloat end = -100;
    for (int i = 0; i < 5; i++) {
        CGFloat nx = CMDBToNormalized(ticks[i]);
        CGFloat tx = meterX + nx * meterW;
        CGFloat tw = [labels[i] sizeWithAttributes:tickAttrs].width;
        tx -= tw/2;
        if (tx < end+3) continue;
        [labels[i] drawAtPoint:CGPointMake(round(tx), yR+10) withAttributes:tickAttrs];
        end = tx+tw;
    }
}

- (void)drawChannelBarInContext:(CGContextRef)ctx
                          frame:(CGRect)f
                        levelDB:(float)db
                         peakDB:(float)peakDB
                        clipped:(BOOL)clipped {
    [[CMTheme canvasBlackColor] setFill];
    CGContextFillRect(ctx, f);

    CGFloat norm = CMDBToNormalized(db);
    CGFloat fillW = norm * f.size.width;
    if (fillW > 0.5) {
        if (_muted) {
            // Muted: draw real smoothed level dimly in TEXT_DISABLED (alpha 0.35); peak hidden.
            [[[CMTheme textDisabledColor] colorWithAlphaComponent:0.35] setFill];
            CGContextFillRect(ctx, CGRectMake(f.origin.x, f.origin.y, fillW, f.size.height));
        } else {
            // Green up to -12dB (0.80), Amber -12..-3dB (0.80..0.95), Red -3..0dB (0.95..1.0)
            CGFloat xGreenEnd = f.size.width * 0.80;
            CGFloat xAmberEnd = f.size.width * 0.95;

            CGFloat gW = MIN(fillW, xGreenEnd);
            if (gW > 0) {
                [[UIColor colorWithRed:.26 green:.79 blue:.46 alpha:1] setFill];
                CGContextFillRect(ctx, CGRectMake(f.origin.x, f.origin.y, gW, f.size.height));
            }
            if (fillW > xGreenEnd) {
                CGFloat aW = MIN(fillW, xAmberEnd) - xGreenEnd;
                [[UIColor colorWithRed:1 green:.73 blue:.24 alpha:1] setFill];
                CGContextFillRect(ctx, CGRectMake(f.origin.x + xGreenEnd, f.origin.y, aW, f.size.height));
            }
            if (fillW > xAmberEnd) {
                CGFloat rW = fillW - xAmberEnd;
                [[CMTheme recordRedColor] setFill];
                CGContextFillRect(ctx, CGRectMake(f.origin.x + xAmberEnd, f.origin.y, rW, f.size.height));
            }
        }
    }

    // Peak-hold cursor: same full width as fill (P2-3 fixes old width-2 offset bug).
    if (!_muted && peakDB > -58.0f) {
        CGFloat px = f.origin.x + CMDBToNormalized(peakDB) * f.size.width;
        px = MIN(px, f.origin.x + f.size.width - 2.0);
        px = MAX(f.origin.x, px);
        UIColor *peakColor = (peakDB >= -1.0f) ? [CMTheme recordRedColor] : [UIColor colorWithRed:247/255. green:251/255. blue:253/255. alpha:1];
        [peakColor setFill];
        CGContextFillRect(ctx, CGRectMake(px, f.origin.y, 2.0, f.size.height));
    }

    // Clipped LED dot
    if (clipped) {
        CGRect led = CGRectMake(f.origin.x + f.size.width + 4.0, CGRectGetMidY(f) - 2.5, 5.0, 5.0);
        [[CMTheme recordRedColor] setFill];
        CGContextFillEllipseInRect(ctx, led);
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
    _activeBar.backgroundColor = [CMTheme selectedInkColor];
    _activeBar.hidden = YES;
    [self addSubview:_activeBar];

    [self setToolActive:NO];
    // P1-8: unified press feedback without breaking the long-press gesture recognizer.
    CMAttachPressFeedbackToControl(self);
    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    CGFloat start = floor((h-44)*.5);
    _iconView.frame = CGRectMake(0, start, w, CMConsoleIcon);
    _titleLabel.frame = CGRectMake(1, start+28, w-2, CMConsoleLabelHeight);
    _activeBar.frame = CGRectMake(floor(w/2)-10,h-3,20,2);
}

- (void)setToolActive:(BOOL)toolActive {
    if (_toolActive == toolActive && _iconView.image) return;
    _toolActive = toolActive;
    UIColor *tint = toolActive ? [CMTheme selectedInkColor] : [CMTheme textSecondaryColor];
    _iconView.image = [CMVectorIcons iconOfType:_iconType size:CGSizeMake(CMConsoleIcon, CMConsoleIcon) color:tint];
    _titleLabel.textColor = toolActive ? [CMTheme textPrimaryColor] : [CMTheme textSecondaryColor];
    _activeBar.hidden = !toolActive;
    self.layer.borderWidth = 0;
    self.backgroundColor = toolActive ? [CMTheme surfaceHighlightColor] : [UIColor clearColor];
    self.layer.cornerRadius = 6;
}

@end

// Match the tool controls regardless of caption width or language.
@interface CMDockAction : UIButton
@end
@implementation CMDockAction
- (CGRect)imageRectForContentRect:(CGRect)r {
    return CGRectMake(round(CGRectGetMidX(r)-CMConsoleIcon/2),floor(CGRectGetMidY(r)-22),CMConsoleIcon,CMConsoleIcon);
}
- (CGRect)titleRectForContentRect:(CGRect)r {
    return CGRectMake(1,floor(CGRectGetMidY(r)-22)+28,CGRectGetWidth(r)-2,CMConsoleLabelHeight);
}
@end

#pragma mark - CMBottomToolbarView

@interface CMBottomToolbarView ()
@property (nonatomic, strong) CAGradientLayer *finishLayer;
@property (nonatomic, strong) UIView *topDivider;
@property (nonatomic, strong) UIView *railDivider;
@property (nonatomic, strong) UIImage *railFill;
@property (nonatomic, strong) UIButton *paletteButton;
@property (nonatomic, strong) UIView *palette;
@property (nonatomic, strong) NSArray<CMToolButton *> *toolButtons;
@property (nonatomic, strong) CMAudioLevelMeterView *audioMeter;
@property (nonatomic, strong) UIButton *cleanButton;
@property (nonatomic, strong) UIButton *railButton;
@property (nonatomic, strong) UIButton *recordButton;
@property (nonatomic, strong) UIView *recordInnerCore;
@property (nonatomic, strong) CMRecordProtectionView *recordProtection;
@property (nonatomic, assign) BOOL suppressNextToolTap;
@property (nonatomic, assign) CMMonitorToolType suppressedToolType;
@property (nonatomic, assign) BOOL suppressNextRecordTap;
@end

@implementation CMBottomToolbarView {
    cm_meter_smoother_t _meterSmoother;
    cm_meter_output_t _meterOut;
    NSTimer *_meterTimer;
    NSTimeInterval _lastSampleTimestamp;
    BOOL _hasSmoother;
}

@synthesize recordSafetyLockEnabled = _recordSafetyLockEnabled;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    _palette = [UIView new];
    _palette.backgroundColor = [CMTheme chromeBgColor];
    _palette.layer.cornerRadius = 8;
    _palette.layer.borderWidth = kCMHairlineWidth;
    _palette.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _palette.hidden = YES;
    [self addSubview:_palette];
    _paletteButton = [[CMDockAction alloc] initWithFrame:CGRectZero];
    UIGraphicsBeginImageContextWithOptions(CGSizeMake(24,24), NO, 0);
    [[CMTheme textPrimaryColor] setStroke];
    for (NSInteger n=0;n<4;n++) {
        UIBezierPath *tile=[UIBezierPath bezierPathWithRoundedRect:CGRectMake(3+(n%2)*11,3+(n/2)*11,7,7) cornerRadius:1];
        tile.lineWidth=1.5;
        [tile stroke];
    }
    [_paletteButton setImage:UIGraphicsGetImageFromCurrentImageContext() forState:UIControlStateNormal];
    UIGraphicsEndImageContext();
    _paletteButton.titleLabel.font = [CMTheme toolLabelFont];
    _paletteButton.titleLabel.textAlignment=NSTextAlignmentCenter;
    _paletteButton.backgroundColor = [CMTheme surfaceColor];
    _paletteButton.layer.cornerRadius = 5;
    _paletteButton.layer.borderWidth = kCMHairlineWidth;
    _paletteButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [_paletteButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_paletteButton addTarget:self action:@selector(togglePalette) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_paletteButton);
    [self addSubview:_paletteButton];
    [self refreshPaletteTitle];

    cm_meter_smoother_init(&_meterSmoother);
    cm_meter_smoother_snapshot(&_meterSmoother, &_meterOut);
    _hasSmoother = YES;
    _lastSampleTimestamp = 0.0;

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
        [b addTarget:self action:@selector(handleToolTouchDown:) forControlEvents:UIControlEventTouchDown];
        UILongPressGestureRecognizer *lp = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleToolLongPress:)];
        lp.minimumPressDuration = 0.35;
        // Keep UIControl press feedback held while long-pressing; suppress the trailing tap below.
        lp.cancelsTouchesInView = NO;
        [b addGestureRecognizer:lp];
        [_palette addSubview:b];
        [btns addObject:b];
    }
    _toolButtons = btns;

    _audioMeter = [[CMAudioLevelMeterView alloc] init];
    [_audioMeter addTarget:self action:@selector(handleAudioTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedbackToControl(_audioMeter);
    [self addSubview:_audioMeter];

    _cleanButton = [self makeActionButtonWithIcon:CMVectorIconCleanFeed title:CML(@"tool.clean") action:@selector(handleCleanTap)];
    [self addSubview:_cleanButton];

    _railButton = [self makeActionButtonWithIcon:CMVectorIconControlRail title:CML(@"tool.rail") action:@selector(handleRailTap)];
    [self addSubview:_railButton];
    _railDivider = [[UIView alloc] init];
    _railDivider.backgroundColor = [CMTheme hairlineColor];
    _railDivider.userInteractionEnabled = NO;
    [self addSubview:_railDivider];
    // UIButton owns the order of background image, glyph and caption.
    UIView *swatch = [[UIView alloc] initWithFrame:CGRectMake(0,0,16,64)];
    CAGradientLayer *fill = [CMTheme finish:CMSelected on:swatch];
    fill.frame = swatch.bounds;
    UIGraphicsBeginImageContextWithOptions(swatch.bounds.size, YES, 0);
    [fill renderInContext:UIGraphicsGetCurrentContext()];
    _railFill = UIGraphicsGetImageFromCurrentImageContext();
    UIGraphicsEndImageContext();
    _railButton.clipsToBounds = YES;

    // Large tactile bottom-right REC button (visible in Standard Zero-Occlusion mode)
    _recordButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _recordButton.backgroundColor = [CMTheme canvasBlackColor];
    _recordButton.layer.cornerRadius = 33.0;
    _recordButton.layer.borderWidth = 2.5;
    _recordButton.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    [_recordButton addTarget:self action:@selector(handleRecordTap) forControlEvents:UIControlEventTouchUpInside];
    [_recordButton addTarget:self action:@selector(handleRecordTouchDown) forControlEvents:UIControlEventTouchDown];
    [_recordButton addTarget:self action:@selector(handleRecordTouchCancel)
            forControlEvents:UIControlEventTouchUpOutside | UIControlEventTouchCancel | UIControlEventTouchDragExit];
    UILongPressGestureRecognizer *recHold = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleRecordLongPress:)];
    recHold.minimumPressDuration = 0.35;
    recHold.cancelsTouchesInView = NO;
    [_recordButton addGestureRecognizer:recHold];
    CMAttachPressFeedback(_recordButton);
    [self addSubview:_recordButton];

    _recordInnerCore = [[UIView alloc] init];
    _recordInnerCore.userInteractionEnabled = NO;
    _recordInnerCore.backgroundColor = [CMTheme recordRedColor];
    _recordInnerCore.layer.cornerRadius = 24.0;
    [_recordButton addSubview:_recordInnerCore];

    _recordProtection = [[CMRecordProtectionView alloc] initWithFrame:_recordButton.bounds];
    _recordProtection.coreView = _recordInnerCore;
    _recordProtection.eligible = (_isRecording && _recordSafetyLockEnabled);
    [_recordButton addSubview:_recordProtection];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(reloadLocalizedStrings)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    return self;
}

- (void)dealloc {
    [_meterTimer invalidate];
    _meterTimer = nil;
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    if (self.window != nil) {
        _recordProtection.eligible = (_isRecording && _recordSafetyLockEnabled);
        [self startMeterTimerIfNeeded];
    } else {
        [_recordProtection resetProtection];
        [self stopMeterTimer];
    }
}

- (UIButton *)makeActionButtonWithIcon:(CMVectorIconType)iconType title:(NSString *)title action:(SEL)sel {
    UIButton *btn = [[CMDockAction alloc] initWithFrame:CGRectZero];
    btn.backgroundColor = [CMTheme surfaceColor];
    btn.layer.cornerRadius = 6;
    btn.layer.borderWidth = kCMHairlineWidth;
    btn.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [btn setImage:[CMVectorIcons iconOfType:iconType size:CGSizeMake(CMConsoleIcon, CMConsoleIcon) color:[CMTheme textPrimaryColor]]
         forState:UIControlStateNormal];
    [btn setTitle:title forState:UIControlStateNormal];
    btn.titleLabel.font = [CMTheme toolLabelFont];
    [btn setTitleColor:[CMTheme textSecondaryColor] forState:UIControlStateNormal];
    btn.titleLabel.textAlignment = NSTextAlignmentCenter;
    [btn addTarget:self action:sel forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(btn);
    return btn;
}

#pragma mark - P2-3 15Hz Meter Timer + Smoother

- (void)startMeterTimerIfNeeded {
    if (_meterTimer) return;
    __weak typeof(self) weakSelf = self;
    _meterTimer = [NSTimer scheduledTimerWithTimeInterval:(1.0 / 15.0)
                                                  repeats:YES
                                                    block:^(NSTimer * _Nonnull timer) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) {
            [timer invalidate];
            return;
        }
        [s meterTimerFired];
    }];
    [[NSRunLoop mainRunLoop] addTimer:_meterTimer forMode:NSRunLoopCommonModes];
}

- (void)stopMeterTimer {
    [_meterTimer invalidate];
    _meterTimer = nil;
}

- (void)meterTimerFired {
    if (!_hasSmoother) return;
    if (self.window == nil || self.hidden) return;
    double now = CACurrentMediaTime();
    cm_meter_output_t out = _meterOut;
    bool changed = false;

    CMAudioLevelsProvider provider = self.levelsProvider;
    if (provider) {
        float l = -60.0f, r = -60.0f, pl = -60.0f, pr = -60.0f;
        BOOL cl = NO, cr = NO;
        NSTimeInterval ts = 0.0;
        provider(&l, &r, &pl, &pr, &cl, &cr, &ts);
        double sampleTs = (ts > 0.0) ? (double)ts : now;
        if (sampleTs != _lastSampleTimestamp) {
            _lastSampleTimestamp = sampleTs;
            changed = cm_meter_smoother_feed(&_meterSmoother, l, r, pl, pr, (bool)cl, (bool)cr, sampleTs, now, &out);
        } else {
            changed = cm_meter_smoother_tick(&_meterSmoother, now, &out);
        }
    } else {
        changed = cm_meter_smoother_tick(&_meterSmoother, now, &out);
    }
    if (changed) {
        _meterOut = out;
        [self applyMeterOutput:out];
    }
}

- (void)applyMeterOutput:(cm_meter_output_t)out {
    _audioMeter.leftDB = out.leftDb;
    _audioMeter.rightDB = out.rightDb;
    _audioMeter.peakLeftDB = out.peakLeftDb;
    _audioMeter.peakRightDB = out.peakRightDb;
    _audioMeter.clippedLeft = out.clippedLeft;
    _audioMeter.clippedRight = out.clippedRight;
    [_audioMeter setNeedsDisplay];
}

- (void)resetMeter {
    cm_meter_smoother_reset(&_meterSmoother);
    cm_meter_smoother_snapshot(&_meterSmoother, &_meterOut);
    _lastSampleTimestamp = 0.0;
    [self applyMeterOutput:_meterOut];
}

- (void)refreshPaletteTitle {
    NSString *title=CML(@"tool.palette");
    [_paletteButton setTitle:title forState:UIControlStateNormal];
    _paletteButton.accessibilityLabel=title;
}

- (void)setInlineTools:(BOOL)inlineTools {
    if (_inlineTools == inlineTools) return;
    _inlineTools = inlineTools;
    self.paletteOpen=NO;
    _paletteButton.hidden=inlineTools;
    _palette.hidden=!inlineTools;
    _palette.backgroundColor = inlineTools ? [UIColor clearColor] : [CMTheme chromeBgColor];
    _palette.layer.borderWidth = inlineTools ? 0 : kCMHairlineWidth;
    self.backgroundColor=inlineTools ? [CMTheme chromeBgColor] : [UIColor clearColor];
    [self setNeedsLayout];
}

- (void)togglePalette { self.paletteOpen=!self.paletteOpen; }

- (void)setPaletteOpen:(BOOL)open {
    if (_paletteOpen==open) return;
    _paletteOpen=open;
    _palette.hidden=!open && !_inlineTools;
    _paletteButton.selected=open;
    _paletteButton.backgroundColor=open ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor];
    [self refreshPaletteTitle];
    if (open) CMApplyOverlayEnterAnimation(_palette,YES);
}

- (BOOL)pointInside:(CGPoint)point withEvent:(UIEvent *)event {
    return [super pointInside:point withEvent:event] || (_paletteOpen && CGRectContainsPoint(_palette.frame,point));
}

- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event {
    UIView *hit=[super hitTest:point withEvent:event];
    return hit==self ? nil : hit;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w=self.bounds.size.width, h=self.bounds.size.height, center=floor(h/2);
    CGFloat cell=w>=700?52:46, split=w-cell*2, key=MIN(56,h-4);
    CGFloat rec=MIN(56,h-6), recX=split-rec-(w>=430?20:10);
    _topDivider.hidden=_railDivider.hidden=!_inlineTools;
    _topDivider.frame=CGRectMake(0,0,w,kCMHairlineWidth);
    _railDivider.frame=CGRectMake(split,0,kCMHairlineWidth,h);
    _cleanButton.frame=CGRectMake(split+2,center-key/2,cell-4,key);
    _railButton.frame=CGRectMake(split+cell+2,center-key/2,cell-4,key);
    _recordButton.frame=CGRectMake(recX,center-rec/2,rec,rec);
    _recordButton.layer.cornerRadius=rec/2;
    [self layoutRecordCore];
    CGFloat end=recX-(w>=430?20:10), meterW=MIN(216,end-76);
    if (_inlineTools) meterW=MIN(meterW,end-8*64-20);
    _audioMeter.hidden=meterW<42;
    _audioMeter.frame=CGRectMake(end-meterW,center-key/2,MAX(0,meterW),key);
    _paletteButton.frame=CGRectMake(8,center-key/2,56,key);
    NSInteger cols=w>=508?8:4, rows=8/cols;
    CGFloat pw=_inlineTools ? end-meterW-20 : MIN(w-16,cols*72+12);
    CGFloat inset=_inlineTools?0:6, stride=(pw-2*inset)/cols;
    _palette.frame=_inlineTools ? CGRectMake(6,center-key/2,pw,key) : CGRectMake(8,-rows*60-10,pw,rows*60+8);
    for (NSInteger i=0;i<8;i++) {
        CGFloat x0=round((i%cols)*stride), x1=round((i%cols+1)*stride);
        _toolButtons[i].frame=CGRectMake(inset+x0+1,_inlineTools?0:6+(i/cols)*60,x1-x0-2,_inlineTools?key:56);
    }
}

- (void)layoutRecordCore {
    CGFloat s = _recordButton.bounds.size.width;
    if (_isRecording) {
        CGFloat core = 24.0;
        _recordInnerCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordInnerCore.layer.cornerRadius = 5.0;
    } else {
        CGFloat core = MIN(48.0,s*.74);
        _recordInnerCore.frame = CGRectMake((s - core) * 0.5, (s - core) * 0.5, core, core);
        _recordInnerCore.layer.cornerRadius = core * 0.5;
    }
}

#pragma mark - State Sync

- (void)reloadLocalizedStrings {
    [self refreshPaletteTitle];
    NSArray<NSString *> *keys = @[
        @"tool.peak", @"tool.zebra", @"tool.false_color", @"tool.histogram",
        @"tool.waveform", @"tool.frame", @"tool.lut", @"tool.transform"
    ];
    for (NSUInteger i = 0; i < _toolButtons.count && i < keys.count; i++) {
        _toolButtons[i].titleLabel.text = CML(keys[i]);
    }
    [_cleanButton setTitle:CML(@"tool.clean") forState:UIControlStateNormal];
    [_railButton setTitle:CML(@"tool.rail") forState:UIControlStateNormal];
    [_audioMeter setNeedsDisplay];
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
    if (_rightRailExpanded == rightRailExpanded) return;
    _rightRailExpanded = rightRailExpanded;
    if (rightRailExpanded) [_recordProtection resetProtection];
    [_railButton setBackgroundImage:rightRailExpanded ? _railFill : nil forState:UIControlStateNormal];
    _railButton.accessibilityTraits = UIAccessibilityTraitButton | (rightRailExpanded ? UIAccessibilityTraitSelected : 0);
    _railButton.layer.borderColor = (rightRailExpanded ? [CMTheme selectedInkColor] : [CMTheme hairlineColor]).CGColor;
    [_railButton setTitleColor:(rightRailExpanded ? [CMTheme textPrimaryColor] : [CMTheme textSecondaryColor]) forState:UIControlStateNormal];
    _railButton.backgroundColor = rightRailExpanded ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor];
    [self setNeedsLayout];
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

- (void)setAudioMuted:(BOOL)audioMuted {
    _audioMuted = audioMuted;
    _audioMeter.muted = audioMuted;
}

- (void)setLevelsProvider:(CMAudioLevelsProvider)levelsProvider {
    _levelsProvider = [levelsProvider copy];
    if (self.window != nil) {
        [self startMeterTimerIfNeeded];
    }
}

- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB {
    if (!_hasSmoother) return;
    double now = CACurrentMediaTime();
    cm_meter_output_t out = _meterOut;
    bool cl = (leftDB >= -0.5f);
    bool cr = (rightDB >= -0.5f);
    bool changed = cm_meter_smoother_feed(&_meterSmoother, leftDB, rightDB, peakLeftDB, peakRightDB, cl, cr, now, now, &out);
    _lastSampleTimestamp = now;
    if (changed) {
        _meterOut = out;
        [self applyMeterOutput:out];
    }
}

#pragma mark - Actions

- (void)handleToolTouchDown:(CMToolButton *)sender {
    _suppressNextToolTap = NO;
}

- (void)handleToolTap:(CMToolButton *)sender {
    if (_suppressNextToolTap && _suppressedToolType == sender.toolType) {
        _suppressNextToolTap = NO;
        return; // Long-press already handled this touch; do not also toggle the tool.
    }
    if ([self.delegate respondsToSelector:@selector(bottomToolbar:didTapTool:anchorFrame:)]) {
        [self.delegate bottomToolbar:self didTapTool:sender.toolType anchorFrame:[self convertRect:sender.bounds fromView:sender]];
    }
}

- (void)handleToolLongPress:(UILongPressGestureRecognizer *)gr {
    if (gr.state != UIGestureRecognizerStateBegan) return;
    CMToolButton *btn = (CMToolButton *)gr.view;
    _suppressNextToolTap = YES;
    _suppressedToolType = btn.toolType;
    if ([self.delegate respondsToSelector:@selector(bottomToolbar:didLongPressTool:anchorFrame:)]) {
        [self.delegate bottomToolbar:self didLongPressTool:btn.toolType anchorFrame:[self convertRect:btn.bounds fromView:btn]];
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

- (void)handleRecordTouchDown {
    _suppressNextRecordTap = NO;
    [_recordProtection beginProtection];
}

- (void)handleRecordTouchCancel {
    [_recordProtection cancelProtection];
}

- (void)handleRecordTap {
    [_recordProtection cancelProtection];
    // P1-8: press feedback is handled by TouchDown/Up/Cancel targets (held under long press).
    if (_suppressNextRecordTap) {
        _suppressNextRecordTap = NO;
        return; // Hold-to-stop already handled this touch.
    }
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
        _suppressNextRecordTap = YES;
        [_recordProtection completeProtection];
        if ([self.delegate respondsToSelector:@selector(bottomToolbarDidTapRecord:)]) {
            [self.delegate bottomToolbarDidTapRecord:self];
        }
    } else if (gr.state == UIGestureRecognizerStateBegan ||
               gr.state == UIGestureRecognizerStateEnded ||
               gr.state == UIGestureRecognizerStateCancelled ||
               gr.state == UIGestureRecognizerStateFailed) {
        [_recordProtection cancelProtection];
    }
}

@end
