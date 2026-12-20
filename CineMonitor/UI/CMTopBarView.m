//
//  CMTopBarView.m
//  CineMonitor
//

#import "CMTopBarView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"
#import "CMAnimation.h"

@implementation CMCameraHUDTelemetry

+ (instancetype)defaultStandbyTelemetry {
    CMCameraHUDTelemetry *t = [[CMCameraHUDTelemetry alloc] init];
    t.connectionStatus = CMConnectionStatusDisconnected;
    t.deviceName = CML(@"hud.no_camera");
    t.batteryPercent = -1;
    t.storageText = @"-- GB";
    t.networkRTTMs = 0;
    t.bitrateMbps = 0.0;
    t.receivedFPS = 0.0;
    t.fpsText = @"--";
    t.shutterText = @"--";
    t.lensText = @"--";
    t.timecodeText = @"00:00:00:00";
    t.formatSubtitle = CML(@"hud.status.waiting_hint");
    t.isoText = @"--";
    t.wbText = @"--";
    t.tintText = @"0";
    t.codecBadgeText = @"--";
    t.colorSpaceBadgeText = @"Rec.709";
    t.isRecording = NO;

    t.videoCodec = @"--";
    t.decodeBackend = CMDecodeBackendNone;
    t.decoderName = @"";
    t.videoProfile = @"";
    t.audioCodecName = @"";
    t.audioSampleRate = 0;
    t.audioChannels = 0;
    t.supportedVideoCodecs = @[];
    t.recordingColorSpace = 0;
    t.isOpenGate = NO;
    return t;
}

@end

@interface CMTopParamButton : UIControl
@property (nonatomic, assign) CMTopParamSlot slot;
@property (nonatomic, strong) UILabel *microLabel;
@property (nonatomic, strong) UILabel *valueLabel;

@property (nonatomic, strong) UIView *activeBar;
- (void)setSlotSelected:(BOOL)selected;
@end

@implementation CMTopParamButton

- (instancetype)initWithSlot:(CMTopParamSlot)slot title:(NSString *)title {
    self = [super initWithFrame:CGRectZero];
    if (!self) return nil;
    _slot = slot;
    self.backgroundColor = [UIColor clearColor];

    _microLabel = [[UILabel alloc] init];
    _microLabel.attributedText = [CMTheme microLabelString:title color:[CMTheme textSecondaryColor]];
    _microLabel.textAlignment = NSTextAlignmentCenter;
    _microLabel.adjustsFontSizeToFitWidth = YES;
    _microLabel.minimumScaleFactor = .78;
    [self addSubview:_microLabel];

    _valueLabel = [[UILabel alloc] init];
    _valueLabel.font = [CMTheme paramValueFont];
    _valueLabel.textColor = [CMTheme textPrimaryColor];
    _valueLabel.textAlignment = NSTextAlignmentCenter;
    _valueLabel.adjustsFontSizeToFitWidth = YES;
    _valueLabel.minimumScaleFactor = 0.78;
    [self addSubview:_valueLabel];

    _activeBar = [[UIView alloc] init];
    _activeBar.backgroundColor = [CMTheme paramAmberColor];
    _activeBar.hidden = YES;
    [self addSubview:_activeBar];

    // P1-8: unified TouchDown/Up/Outside/Cancel press feedback (held while pressed).
    CMAttachPressFeedbackToControl(self);

    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    CGFloat y = floor((h-44)*.5);
    _microLabel.frame = CGRectMake(2,y,w-4,16);
    _valueLabel.frame = CGRectMake(2,y+17,w-4,27);
    _activeBar.frame = CGRectMake(12, h - 2.5, w - 24, 2.5);
}

- (void)setHighlighted:(BOOL)highlighted {
    [super setHighlighted:highlighted];
    self.backgroundColor = highlighted ? [CMTheme surfaceHighlightColor] : (_activeBar.hidden ? [UIColor clearColor] : [CMTheme surfaceColor]);
}

- (void)setSlotSelected:(BOOL)selected {
    _activeBar.hidden = !selected;
    _valueLabel.textColor = selected ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor];
    self.backgroundColor = selected ? [CMTheme surfaceColor] : [UIColor clearColor];
}

@end

@interface CMTopBarView ()
@property (nonatomic, strong) CAGradientLayer *finishLayer;
// Status bar (44pt)
@property (nonatomic, strong) UIView *statusDot;
@property (nonatomic, strong) UIButton *deviceButton;
@property (nonatomic, strong) UIImageView *batteryIconView;
@property (nonatomic, strong) UIView *batteryCharge;
@property (nonatomic, strong) UIView *actionDivider;
@property (nonatomic, strong) UILabel *batteryLabel;
@property (nonatomic, strong) UIImageView *storageIconView;
@property (nonatomic, strong) UILabel *storageLabel;
@property (nonatomic, strong) UILabel *networkLabel;
@property (nonatomic, strong) UIButton *settingsButton;
@property (nonatomic, strong) UIButton *connectButton;
@property (nonatomic, strong) UIView *statusDivider;
@property (nonatomic, strong) CMCameraHUDTelemetry *lastTelemetry;

// Parameter strip (76pt)
@property (nonatomic, strong) CMTopParamButton *fpsBtn;
@property (nonatomic, strong) CMTopParamButton *shutterBtn;
@property (nonatomic, strong) CMTopParamButton *lensBtn;
@property (nonatomic, strong) CMTopParamButton *isoBtn;
@property (nonatomic, strong) CMTopParamButton *wbBtn;
@property (nonatomic, strong) NSArray<CMTopParamButton *> *paramButtons;
@property (nonatomic, assign, readwrite) CMTopParamSlot editorChromeSlot;

@property (nonatomic, strong) UIView *timecodeContainer;
@property (nonatomic, strong) UIView *recDotView;
@property (nonatomic, strong) UILabel *timecodeLabel;
@property (nonatomic, strong) UILabel *formatSubLabel;
@property (nonatomic, strong) UILabel *reconnectCapsule;

@property (nonatomic, strong) UIView *codecContainer;
@property (nonatomic, strong) UILabel *resolutionLabel;
@property (nonatomic, strong) UILabel *codecTopLabel;
@property (nonatomic, strong) UILabel *codecBottomLabel;

@property (nonatomic, strong) NSArray<UIView *> *slotSeparators;
@property (nonatomic, strong) UIView *bottomDivider;
@end

@interface CMHeaderAction : UIButton
@end
@implementation CMHeaderAction
- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w=self.bounds.size.width, y=floor((self.bounds.size.height-42)/2);
    self.imageView.frame=CGRectMake((w-26)/2,y,26,26);
    self.titleLabel.frame=CGRectMake(0,y+27,w,15);
    self.titleLabel.textAlignment=NSTextAlignmentCenter;
}
@end

@implementation CMTopBarView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    _finishLayer = [CMTheme finish:CMHeader on:self];
    self.backgroundColor = [CMTheme chromeBgColor];
    _activeSlot = CMTopParamSlotNone;
    _editorChromeSlot = CMTopParamSlotNone;
    [self setupStatusRow];
    [self setupParamRow];
    _resolutionLabel = [UILabel new];
    _resolutionLabel.font = [CMTheme paramLabelFont];
    _resolutionLabel.textColor = [CMTheme textSecondaryColor];
    _resolutionLabel.textAlignment = NSTextAlignmentCenter;
    _telemetryBand = [UIView new];
    [_telemetryBand addSubview:_resolutionLabel];
    _telemetryBand.backgroundColor = [UIColor clearColor];
    for (UILabel *v in @[_deviceButton.titleLabel, _batteryLabel, _storageLabel, _networkLabel, _resolutionLabel, _codecTopLabel, _codecBottomLabel]) {
        v.shadowColor = [UIColor colorWithWhite:0 alpha:.8];
        v.shadowOffset = CGSizeMake(0,1);
    }
    _telemetryBand.userInteractionEnabled=NO;
    for (UIView *v in @[_statusDot,_deviceButton,_batteryIconView,_batteryLabel,_storageIconView,_storageLabel,_networkLabel,_codecContainer]) [_telemetryBand addSubview:v];
    _statusDivider.hidden=YES;
    [self updateWithTelemetry:[CMCameraHUDTelemetry defaultStandbyTelemetry]];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(reloadLocalizedStrings)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (void)setupStatusRow {
    _statusDot = [[UIView alloc] init];
    _statusDot.layer.cornerRadius = 4.0;
    _statusDot.backgroundColor = [CMTheme textDisabledColor];
    [self addSubview:_statusDot];

    _deviceButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _deviceButton.contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeft;
    _deviceButton.titleLabel.font = [UIFont monospacedDigitSystemFontOfSize:13 weight:UIFontWeightMedium];
    _deviceButton.titleLabel.lineBreakMode = NSLineBreakByTruncatingTail;
    _deviceButton.titleLabel.numberOfLines = 1;
    [_deviceButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_deviceButton addTarget:self action:@selector(handleConnectionTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_deviceButton);
    [self addSubview:_deviceButton];

    _batteryIconView = [[UIImageView alloc] initWithImage:[CMVectorIcons iconOfType:CMVectorIconBattery
                                                                               size:CGSizeMake(28, 24)
                                                                              color:[CMTheme textSecondaryColor]]];
    [self addSubview:_batteryIconView];
    _batteryCharge = [UIView new];
    _batteryCharge.layer.cornerRadius = 1;
    [_batteryIconView addSubview:_batteryCharge];
    _actionDivider = [UIView new];
    _actionDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_actionDivider];

    _batteryLabel = [[UILabel alloc] init];
    _batteryLabel.font = [UIFont monospacedDigitSystemFontOfSize:13 weight:UIFontWeightMedium];
    _batteryLabel.textColor = [CMTheme textSecondaryColor];
    [self addSubview:_batteryLabel];

    _storageIconView = [[UIImageView alloc] initWithImage:[CMVectorIcons iconOfType:CMVectorIconStorage
                                                                               size:CGSizeMake(22, 22)
                                                                              color:[CMTheme textSecondaryColor]]];
    [self addSubview:_storageIconView];

    _storageLabel = [[UILabel alloc] init];
    _storageLabel.font = _batteryLabel.font;
    _storageLabel.textAlignment = NSTextAlignmentLeft;
    _storageLabel.textColor = [CMTheme textSecondaryColor];
    [self addSubview:_storageLabel];

    _networkLabel = [[UILabel alloc] init];
    _networkLabel.font = _batteryLabel.font;
    _networkLabel.textColor = [CMTheme textSecondaryColor];
    _networkLabel.textAlignment = NSTextAlignmentRight;
    [self addSubview:_networkLabel];

    _settingsButton = [CMHeaderAction new];
    UIImage *gear = [CMVectorIcons iconOfType:CMVectorIconSettings size:CGSizeMake(26,26) color:[CMTheme textPrimaryColor]];
    [_settingsButton setImage:gear forState:UIControlStateNormal];
    [_settingsButton addTarget:self action:@selector(handleSettingsTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_settingsButton);
    [self addSubview:_settingsButton];

    _connectButton = [CMHeaderAction new];
    UIImage *link = [CMVectorIcons iconOfType:CMVectorIconLink size:CGSizeMake(26,26) color:[CMTheme selectedInkColor]];
    [_connectButton setImage:link forState:UIControlStateNormal];
    [_connectButton addTarget:self action:@selector(handleConnectionTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_connectButton);
    [self addSubview:_connectButton];
    for (UIButton *button in @[_connectButton, _settingsButton]) {
        button.titleLabel.font = [CMTheme toolLabelFont];
        button.titleLabel.adjustsFontSizeToFitWidth = YES;
        [button setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
        button.imageView.contentMode = UIViewContentModeScaleAspectFit;
        button.contentHorizontalAlignment = UIControlContentHorizontalAlignmentCenter;
        button.contentVerticalAlignment = UIControlContentVerticalAlignmentCenter;
        button.adjustsImageWhenHighlighted = NO;
    }

    _statusDivider = [[UIView alloc] init];
    _statusDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_statusDivider];
}

- (void)setupParamRow {
    _fpsBtn     = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotFPS title:@"FPS"];
    _shutterBtn = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotShutter title:CML(@"hud.param.shutter")];
    _lensBtn    = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotLens title:CML(@"hud.param.lens")];
    _isoBtn     = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotISO title:CML(@"hud.param.iso")];
    _wbBtn      = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotWB title:CML(@"hud.param.wb")];
    _paramButtons = @[_fpsBtn, _shutterBtn, _lensBtn, _isoBtn, _wbBtn];
    [self reloadLocalizedStrings];

    for (CMTopParamButton *b in _paramButtons) {
        [b addTarget:self action:@selector(handleParamTap:) forControlEvents:UIControlEventTouchUpInside];
        [self addSubview:b];
    }

    // Center Timecode Slot
    _timecodeContainer = [[UIView alloc] init];
    [self addSubview:_timecodeContainer];

    _recDotView = [[UIView alloc] init];
    _recDotView.layer.cornerRadius = 4.5;
    _recDotView.backgroundColor = [CMTheme recordRedColor];
    _recDotView.hidden = YES;
    [_timecodeContainer addSubview:_recDotView];

    _timecodeLabel = [[UILabel alloc] init];
    _timecodeLabel.font = [CMTheme timecodeFont];
    _timecodeLabel.textColor = [CMTheme textPrimaryColor];
    _timecodeLabel.textAlignment = NSTextAlignmentCenter;
    [_timecodeContainer addSubview:_timecodeLabel];

    _formatSubLabel = [[UILabel alloc] init];
    _formatSubLabel.font = [CMTheme toolLabelFont];
    _formatSubLabel.textColor = [CMTheme textSecondaryColor];
    _formatSubLabel.textAlignment = NSTextAlignmentCenter;
    for (UILabel *text in @[_timecodeLabel, _formatSubLabel]) {
        text.adjustsFontSizeToFitWidth = YES;
        text.minimumScaleFactor = .75;
    }
    [_timecodeContainer addSubview:_formatSubLabel];

    _reconnectCapsule = [[UILabel alloc] init];
    _reconnectCapsule.font = [CMTheme toolLabelFont];
    _reconnectCapsule.textColor = [CMTheme canvasBlackColor];
    _reconnectCapsule.backgroundColor = [CMTheme warnOrangeColor];
    _reconnectCapsule.textAlignment = NSTextAlignmentCenter;
    _reconnectCapsule.layer.cornerRadius = 3.0;
    _reconnectCapsule.clipsToBounds = YES;
    _reconnectCapsule.hidden = YES;
    [_timecodeContainer addSubview:_reconnectCapsule];

    // Rightmost Codec/Decode badge (P2-1: two lines — real codec + hard/soft decode)
    _codecContainer = [[UIView alloc] init];
    _codecContainer.isAccessibilityElement = YES;
    [self addSubview:_codecContainer];

    _codecTopLabel = [[UILabel alloc] init];
    _codecTopLabel.font = [CMTheme paramLabelFont];
    _codecTopLabel.textColor = [CMTheme textPrimaryColor];
    _codecTopLabel.textAlignment = NSTextAlignmentCenter;
    _codecTopLabel.backgroundColor = [UIColor clearColor];
    _codecTopLabel.layer.cornerRadius = 2.0;
    _codecTopLabel.clipsToBounds = YES;
    _codecTopLabel.adjustsFontSizeToFitWidth = YES;
    _codecTopLabel.minimumScaleFactor = 0.7;
    [_codecContainer addSubview:_codecTopLabel];

    _codecBottomLabel = [[UILabel alloc] init];
    _codecBottomLabel.font = [CMTheme toolLabelFont];
    _codecBottomLabel.textColor = [CMTheme textSecondaryColor];
    _codecBottomLabel.textAlignment = NSTextAlignmentCenter;
    [_codecContainer addSubview:_codecBottomLabel];

    NSMutableArray *seps = [NSMutableArray array];
    for (int i = 0; i < 6; i++) {
        UIView *s = [[UIView alloc] init];
        s.backgroundColor = [CMTheme hairlineColor];
        [self addSubview:s];
        [seps addObject:s];
    }
    _slotSeparators = seps;

    _bottomDivider = [[UIView alloc] init];
    _bottomDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_bottomDivider];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    _finishLayer.frame = self.bounds;
    CGFloat W = self.bounds.size.width;
    BOOL stack = self.bounds.size.height > 90;
    CGFloat action = W >= 700 ? 52 : 46;
    CGFloat paramY = stack ? 48 : 0, paramH = self.bounds.size.height-paramY;
    CGFloat connectX = W - 2*action;
    _actionDivider.frame=CGRectMake(connectX,0,kCMHairlineWidth,stack?48:paramH);
    _settingsButton.frame=CGRectMake(W-action,0,action,stack?48:paramH);
    _connectButton.frame=CGRectMake(connectX,0,action,stack?48:paramH);
    CGFloat rowW=stack ? W : connectX;
    CGFloat wCenter = stack || W<565 ? 0 : MIN(270,floor(rowW*.26));
    // Align the clock to the screen centre and keep the lens cell wide enough for both readouts.
    CGFloat left = wCenter>0 ? floor((W-wCenter)/2) : floor(rowW*.60);
    CGFloat right = rowW-wCenter-left;
    CGFloat wFPS=round(left*.26), wShutter=round(left*.32), wLens=left-wFPS-wShutter;
    CGFloat wISO=round(right*.44), wWB=right-wISO;
    CGFloat x = 0;
    _fpsBtn.frame = CGRectMake(x, paramY, wFPS, paramH); x += wFPS;
    _slotSeparators[0].frame = CGRectMake(x, paramY + 12, kCMHairlineWidth, paramH - 24);

    _shutterBtn.frame = CGRectMake(x, paramY, wShutter, paramH); x += wShutter;
    _slotSeparators[1].frame = CGRectMake(x, paramY + 12, kCMHairlineWidth, paramH - 24);

    _lensBtn.frame = CGRectMake(x, paramY, wLens, paramH); x += wLens;
    _slotSeparators[2].frame = CGRectMake(x, paramY + 12, kCMHairlineWidth, paramH - 24);

    _timecodeContainer.frame = CGRectMake(x, paramY, wCenter, paramH); x += wCenter;
    _slotSeparators[3].frame = CGRectMake(x, paramY + 12, kCMHairlineWidth, paramH - 24);

    _isoBtn.frame = CGRectMake(x, paramY, wISO, paramH); x += wISO;
    _slotSeparators[4].frame = CGRectMake(x, paramY + 12, kCMHairlineWidth, paramH - 24);

    _wbBtn.frame = CGRectMake(x, paramY, wWB, paramH); x += wWB;
    _slotSeparators[5].frame = CGRectMake(x, paramY, kCMHairlineWidth, paramH);

    _slotSeparators[5].hidden = YES;
    if (stack) {
        wCenter=connectX;
        _timecodeContainer.frame=CGRectMake(0,0,wCenter,48);
    }
    CGFloat cy=MAX(0,floor(((stack?48:paramH)-44)/2));
    _formatSubLabel.frame=CGRectMake(3,cy,MAX(0,wCenter-6),16);
    _timecodeLabel.frame=CGRectMake(10,cy+16,MAX(0,wCenter-20),27);
    _recDotView.frame=CGRectMake(3,cy+26,7,7);
    _reconnectCapsule.frame=CGRectMake(8,cy+9,MAX(0,wCenter-16),26);
    _timecodeContainer.hidden = wCenter<=0;
    _bottomDivider.frame = CGRectMake(0, self.bounds.size.height - kCMHairlineWidth, W, kCMHairlineWidth);
}

- (void)positionTelemetryInArea:(CGRect)area clean:(BOOL)clean {
    CGFloat w=MAX(0,area.size.width-16);
    CGFloat h=30, x=area.origin.x+8, y=area.origin.y;
    _telemetryBand.frame=CGRectMake(x,y,w,h);
    BOOL power=w>=198, storage=w>=396, network=w>=520, codec=w>=750;
    CGFloat netW=network?MIN(218,floor(w*.35)):0, codeW=codec?178:0;
    CGFloat nx=w-8-netW;
    CGFloat bx=MIN(140,MAX(112,w-8-netW-codeW-(storage?252:82)));
    _statusDot.frame=CGRectMake(10,11,8,8);
    _deviceButton.frame=CGRectMake(26,0,MAX(0,MIN(w-32,bx-32)),h);
    _batteryIconView.hidden=_batteryLabel.hidden=!power;
    _batteryIconView.frame=CGRectMake(bx,3,28,24);
    _batteryLabel.frame=CGRectMake(bx+32,0,48,h);
    _storageIconView.hidden=_storageLabel.hidden=!storage;
    _storageIconView.frame=CGRectMake(bx+84,4,22,22);
    _storageLabel.frame=CGRectMake(bx+111,0,MIN(194,MAX(0,nx-codeW-bx-115)),h);
    _storageLabel.adjustsFontSizeToFitWidth=YES;
    _storageLabel.minimumScaleFactor=.78;
    _networkLabel.frame=CGRectMake(nx,0,netW,h);
    _networkLabel.adjustsFontSizeToFitWidth=YES;
    _networkLabel.minimumScaleFactor=.78;
    _codecContainer.hidden=!codec;
    _resolutionLabel.hidden=!codec || !clean;
    _resolutionLabel.frame=CGRectMake(nx-codeW,0,86,h);
    _codecContainer.frame=CGRectMake(nx-92,0,92,h);
    _codecTopLabel.frame=CGRectMake(0,0,48,h);
    _codecBottomLabel.frame=CGRectMake(48,0,44,h);
}

#pragma mark - Public Updates

- (void)setActiveSlot:(CMTopParamSlot)activeSlot {
    _activeSlot = activeSlot;
    [_fpsBtn setSlotSelected:(activeSlot == CMTopParamSlotFPS)];
    [_shutterBtn setSlotSelected:(activeSlot == CMTopParamSlotShutter)];
    [_lensBtn setSlotSelected:(activeSlot == CMTopParamSlotLens)];
    [_isoBtn setSlotSelected:(activeSlot == CMTopParamSlotISO)];
    [_wbBtn setSlotSelected:(activeSlot == CMTopParamSlotWB)];
}

#pragma mark - P1-5/P1-6 Parameter Editor Chrome

- (CGRect)slotRectForParamSlot:(CMTopParamSlot)slot {
    switch (slot) {
        case CMTopParamSlotFPS:     return _fpsBtn.frame;
        case CMTopParamSlotShutter: return _shutterBtn.frame;
        case CMTopParamSlotLens:    return _lensBtn.frame;
        case CMTopParamSlotISO:     return _isoBtn.frame;
        case CMTopParamSlotWB:      return _wbBtn.frame;
        case CMTopParamSlotNone:
        default:                    return CGRectZero;
    }
}

- (CGAffineTransform)compressedTransformForSlot:(CMTopParamSlot)slot {
    // Compress toward the adjacent outer edge: left-side slots squeeze left, right-side slots right.
    CGAffineTransform t = CGAffineTransformMakeScale(0.85, 1.0);
    CGFloat dx = (slot == CMTopParamSlotFPS || slot == CMTopParamSlotShutter || slot == CMTopParamSlotLens) ? -12.0 : 12.0;
    t.tx = dx;
    return t;
}

- (void)setParameterEditorActiveSlot:(CMTopParamSlot)slot animated:(BOOL)animated {
    _editorChromeSlot = slot;
    BOOL active = (slot != CMTopParamSlotNone);

    void (^slotAnimations)(void) = ^{
        for (CMTopParamButton *b in self.paramButtons) {
            BOOL isOther = active && (b.slot != slot);
            if (isOther) {
                b.transform = [self compressedTransformForSlot:b.slot];
                b.alpha = 0.0;
            } else {
                b.transform = CGAffineTransformIdentity;
                b.alpha = 1.0;
            }
        }
        self.timecodeContainer.alpha = active ? 0.0 : 1.0;
    };
    void (^slotCompletion)(BOOL) = ^(BOOL finished) {
        for (CMTopParamButton *b in self.paramButtons) {
            BOOL isOther = active && (b.slot != slot);
            b.userInteractionEnabled = !isOther;
        }
    };

    if (!animated) {
        for (CMTopParamButton *b in self.paramButtons) {
            BOOL isOther = active && (b.slot != slot);
            [b.layer removeAllAnimations];
            b.userInteractionEnabled = !isOther;
        }
        [_timecodeContainer.layer removeAllAnimations];
        slotAnimations();
        return;
    }

    // Compress/fade other 4 slots in 0–160ms; timecode fades 0–140ms (restores in 140ms).
    for (CMTopParamButton *b in self.paramButtons) {
        BOOL isOther = active && (b.slot != slot);
        b.userInteractionEnabled = !isOther;
        [UIView animateWithDuration:kCMEditorOthersCompressSec
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                         animations:^{
            if (isOther) {
                b.transform = [self compressedTransformForSlot:b.slot];
                b.alpha = 0.0;
            } else {
                b.transform = CGAffineTransformIdentity;
                b.alpha = 1.0;
            }
        } completion:nil];
    }

    if (active) {
        [UIView animateWithDuration:kCMEditorTimecodeHideSec
                              delay:0.0
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                         animations:^{
            self.timecodeContainer.alpha = 0.0;
        } completion:nil];
    } else {
        // Closing timeline: timecode restores over 140ms (delayed 40ms so it lands at 180ms).
        [UIView animateWithDuration:kCMEditorTimecodeHideSec
                              delay:0.04
                            options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction | UIViewAnimationOptionCurveEaseOut
                         animations:^{
            self.timecodeContainer.alpha = 1.0;
        } completion:nil];
    }
    (void)slotCompletion;
}

#pragma mark - Formatting Helpers (P2-1)

- (void)updateDeviceButtonForTelemetry:(CMCameraHUDTelemetry *)t {
    NSString *devName = t.deviceName.length ? t.deviceName : CML(@"hud.no_camera");
    if ([_deviceButton.currentAttributedTitle.string isEqualToString:devName]) return;
    [self setNeedsLayout];
    UIFont *font = [UIFont systemFontOfSize:14 weight:UIFontWeightSemibold];
    NSMutableAttributedString *attr = [[NSMutableAttributedString alloc] initWithString:devName
                                                                             attributes:@{
        NSFontAttributeName: font,
        NSForegroundColorAttributeName: [CMTheme textPrimaryColor]
    }];
    [_deviceButton setAttributedTitle:attr forState:UIControlStateNormal];
}

- (void)updateCodecBadgeForTelemetry:(CMCameraHUDTelemetry *)t {
    NSString *codec = t.videoCodec.length ? t.videoCodec : (t.codecBadgeText.length ? t.codecBadgeText : @"--");
    if (codec.length == 0) codec = @"--";
    _codecTopLabel.text = [codec isEqualToString:@"--"] ? @"" : codec;

    BOOL connected = (t.connectionStatus == CMConnectionStatusConnected);
    NSString *decodeText = @"";
    UIColor *decodeColor = [CMTheme textSecondaryColor];
    if (connected && t.decodeBackend == CMDecodeBackendHard) {
        decodeText = CML(@"hud.decode.hw");
        decodeColor = [CMTheme textSecondaryColor];
    } else if (connected && t.decodeBackend == CMDecodeBackendSoft) {
        decodeText = CML(@"hud.decode.sw");
        decodeColor = [CMTheme textSecondaryColor];
    }
    _codecBottomLabel.text = decodeText;
    _codecBottomLabel.textColor = decodeColor;

    NSString *a11y = [NSString stringWithFormat:@"%@ %@ %@", codec, decodeText, t.colorSpaceBadgeText ?: @""];
    _codecContainer.accessibilityLabel = a11y;
}

- (void)reloadLocalizedStrings {
    [_connectButton setTitle:CML(@"hud.cam_button") forState:UIControlStateNormal];
    [_settingsButton setTitle:CML(@"hud.settings_button") forState:UIControlStateNormal];
    _settingsButton.accessibilityLabel = CML(@"hud.settings_button");
    _connectButton.accessibilityLabel = CML(@"hud.cam_button");
    _fpsBtn.microLabel.attributedText = [CMTheme microLabelString:@"FPS" color:[CMTheme textSecondaryColor]];
    _shutterBtn.microLabel.attributedText = [CMTheme microLabelString:CML(@"hud.param.shutter") color:[CMTheme textSecondaryColor]];
    _lensBtn.microLabel.attributedText = [CMTheme microLabelString:CML(@"hud.param.lens") color:[CMTheme textSecondaryColor]];
    _isoBtn.microLabel.attributedText = [CMTheme microLabelString:CML(@"hud.param.iso") color:[CMTheme textSecondaryColor]];
    _wbBtn.microLabel.attributedText = [CMTheme microLabelString:CML(@"hud.param.wb") color:[CMTheme textSecondaryColor]];
    if (_lastTelemetry) {
        [self updateWithTelemetry:_lastTelemetry];
    }
}

- (void)updateWithTelemetry:(CMCameraHUDTelemetry *)t {
    if (!t) return;
    _lastTelemetry = t;
    if (![_resolutionLabel.text isEqualToString:t.resolutionText]) _resolutionLabel.text = t.resolutionText;

    // Connection dot & device name (+ decode suffix)
    switch (t.connectionStatus) {
        case CMConnectionStatusConnected:
            _statusDot.backgroundColor = [CMTheme safeGreenColor];
            break;
        case CMConnectionStatusConnecting:
        case CMConnectionStatusReconnecting:
            _statusDot.backgroundColor = [CMTheme warnOrangeColor];
            break;
        case CMConnectionStatusDisconnected:
            _statusDot.backgroundColor = [CMTheme textDisabledColor];
            break;
    }
    [self updateDeviceButtonForTelemetry:t];

    // Battery
    if (t.batteryPercent >= 0) {
        _batteryLabel.text = [NSString stringWithFormat:@"%ld%%", (long)t.batteryPercent];
        if (t.batteryPercent <= 10) {
            _batteryLabel.textColor = [CMTheme recordRedColor];
        } else if (t.batteryPercent <= 20) {
            _batteryLabel.textColor = [CMTheme warnOrangeColor];
        } else {
            _batteryLabel.textColor = [CMTheme textSecondaryColor];
        }
    } else {
        _batteryLabel.text = @"--%";
        _batteryLabel.textColor = [CMTheme textDisabledColor];
    }

    _batteryCharge.hidden = t.batteryPercent <= 0;
    _batteryCharge.backgroundColor = _batteryLabel.textColor;
    _batteryCharge.frame = CGRectMake(3,8,MAX(2,round(MIN(100,t.batteryPercent)*.38)/2),8);

    // Storage
    _storageLabel.text = t.storageText.length ? t.storageText : @"-- GB";

    // Network telemetry
    if (t.connectionStatus == CMConnectionStatusConnected) {
        _networkLabel.text = [NSString stringWithFormat:@"%ldms · %.1fMbps · %.1ffps",
                              (long)t.networkRTTMs, t.bitrateMbps, t.receivedFPS];
        _networkLabel.textColor = (t.networkRTTMs > 250) ? [CMTheme warnOrangeColor] : [CMTheme textSecondaryColor];
    } else {
        _networkLabel.text = @"--ms · --Mbps · --fps";
        _networkLabel.textColor = [CMTheme textDisabledColor];
    }

    // Parameters
    _fpsBtn.valueLabel.text = t.fpsText ?: @"--";
    _shutterBtn.valueLabel.text = t.shutterText ?: @"--";
    _lensBtn.valueLabel.text = t.lensText ?: @"--";
    _isoBtn.valueLabel.text = t.isoText ?: @"--";
    _wbBtn.valueLabel.text = t.wbText ?: @"--";
    NSString *wb = CML(@"hud.param.wb");
    if (t.tintText.length && ![t.tintText isEqualToString:@"0"]) {
        wb = [NSString stringWithFormat:@"%@  ·  %@", wb, t.tintText];
    }
    if (![_wbBtn.microLabel.attributedText.string isEqualToString:wb])
        _wbBtn.microLabel.attributedText = [CMTheme microLabelString:wb color:[CMTheme textSecondaryColor]];

    // Timecode / Disconnected / Reconnecting capsule
    if (t.connectionStatus == CMConnectionStatusReconnecting) {
        _reconnectCapsule.hidden = NO;
        _reconnectCapsule.text = [NSString stringWithFormat:CML(@"hud.status.reconnecting_banner"),
                                  (long)MAX(1, t.reconnectAttempt)];
        _timecodeLabel.hidden = YES;
        _formatSubLabel.hidden = YES;
        _recDotView.hidden = YES;
    } else if (t.connectionStatus == CMConnectionStatusDisconnected) {
        _reconnectCapsule.hidden = YES;
        _timecodeLabel.hidden = NO;
        _formatSubLabel.hidden = NO;
        _timecodeLabel.text = CML(@"hud.status.waiting_camera");
        _timecodeLabel.font = [UIFont systemFontOfSize:16.0 weight:UIFontWeightSemibold];
        _timecodeLabel.textColor = [CMTheme textSecondaryColor];
        _recDotView.hidden = YES;
        _formatSubLabel.text = @"";
        _formatSubLabel.textColor = [CMTheme textDisabledColor];
    } else if (t.connectionStatus == CMConnectionStatusConnecting) {
        _reconnectCapsule.hidden = YES;
        _timecodeLabel.hidden = NO;
        _formatSubLabel.hidden = NO;
        _timecodeLabel.text = CML(@"hud.status.connecting");
        _timecodeLabel.font = [UIFont systemFontOfSize:16.0 weight:UIFontWeightSemibold];
        _timecodeLabel.textColor = [CMTheme warnOrangeColor];
        _recDotView.hidden = YES;
        _formatSubLabel.text = t.deviceName ?: @"";
        _formatSubLabel.textColor = [CMTheme textSecondaryColor];
    } else {
        _reconnectCapsule.hidden = YES;
        _timecodeLabel.hidden = NO;
        _formatSubLabel.hidden = NO;
        _timecodeLabel.font = [CMTheme timecodeFont];
        _timecodeLabel.text = t.timecodeText ?: @"00:00:00:00";
        _timecodeLabel.textColor = t.isRecording ? [CMTheme recordRedColor] : [CMTheme textPrimaryColor];
        _recDotView.hidden = !t.isRecording;
        _formatSubLabel.text = t.formatSubtitle ?: CML(@"hud.status.stby");
        _formatSubLabel.textColor = t.isRecording ? [CMTheme recordRedColor] : [CMTheme textSecondaryColor];
    }

    [self updateCodecBadgeForTelemetry:t];
}

#pragma mark - Actions

- (BOOL)requestParamSlotSelection:(CMTopParamSlot)slot {
    if (slot == CMTopParamSlotNone) return NO;
    if ([self.delegate respondsToSelector:@selector(topBarView:didSelectParamSlot:)]) {
        [self.delegate topBarView:self didSelectParamSlot:slot];
        return YES;
    }
    return NO;
}

- (void)handleParamTap:(CMTopParamButton *)sender {
    // P1-8: press feedback is driven by TouchDown/TouchUp/Cancel targets (CMAttachPressFeedbackToControl).
    if (_editorChromeSlot != CMTopParamSlotNone && _editorChromeSlot != sender.slot) {
        // Other slots are disabled while editor open; defensive guard.
        return;
    }
    if ([self.delegate respondsToSelector:@selector(topBarView:didSelectParamSlot:)]) {
        [self.delegate topBarView:self didSelectParamSlot:sender.slot];
    }
}

- (void)handleConnectionTap {
    if ([self.delegate respondsToSelector:@selector(topBarViewDidTapConnectionOrSettings:)]) {
        [self.delegate topBarViewDidTapConnectionOrSettings:self];
    }
}

- (void)handleSettingsTap {
    if ([self.delegate respondsToSelector:@selector(topBarViewDidTapSettings:)]) {
        [self.delegate topBarViewDidTapSettings:self];
    } else {
        [self handleConnectionTap];
    }
}

@end
