//
//  CMTopBarView.m
//  CineMonitor
//

#import "CMTopBarView.h"
#import "CMTheme.h"
#import "CMVectorIcons.h"
#import "CMLocalization.h"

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
    t.codecBadgeText = @"HEVC";
    t.colorSpaceBadgeText = @"Rec.709";
    t.isRecording = NO;
    return t;
}

@end

@interface CMTopParamButton : UIControl
@property (nonatomic, assign) CMTopParamSlot slot;
@property (nonatomic, strong) UILabel *microLabel;
@property (nonatomic, strong) UILabel *valueLabel;
@property (nonatomic, strong) UILabel *subValueLabel;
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
    [self addSubview:_microLabel];

    _valueLabel = [[UILabel alloc] init];
    _valueLabel.font = [CMTheme paramValueFont];
    _valueLabel.textColor = [CMTheme textPrimaryColor];
    _valueLabel.textAlignment = NSTextAlignmentCenter;
    _valueLabel.adjustsFontSizeToFitWidth = YES;
    _valueLabel.minimumScaleFactor = 0.78;
    [self addSubview:_valueLabel];

    _subValueLabel = [[UILabel alloc] init];
    _subValueLabel.font = [CMTheme scaleTickFont];
    _subValueLabel.textColor = [CMTheme textSecondaryColor];
    _subValueLabel.textAlignment = NSTextAlignmentCenter;
    [self addSubview:_subValueLabel];

    _activeBar = [[UIView alloc] init];
    _activeBar.backgroundColor = [CMTheme paramAmberColor];
    _activeBar.hidden = YES;
    [self addSubview:_activeBar];

    return self;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    _microLabel.frame = CGRectMake(4, 13, w - 8, 13);
    _valueLabel.frame = CGRectMake(4, 29, w - 8, 24);
    _subValueLabel.frame = CGRectMake(4, 53, w - 8, 13);
    _activeBar.frame = CGRectMake(12, h - 2.5, w - 24, 2.5);
}

- (void)setHighlighted:(BOOL)highlighted {
    [super setHighlighted:highlighted];
    self.backgroundColor = highlighted ? [CMTheme surfaceHighlightColor] : [UIColor clearColor];
}

- (void)setSlotSelected:(BOOL)selected {
    _activeBar.hidden = !selected;
    _valueLabel.textColor = selected ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor];
    self.backgroundColor = selected ? [CMTheme surfaceColor] : [UIColor clearColor];
}

@end

@interface CMTopBarView ()
// Status bar (28pt)
@property (nonatomic, strong) UIView *statusDot;
@property (nonatomic, strong) UIButton *deviceButton;
@property (nonatomic, strong) UIImageView *batteryIconView;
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

@property (nonatomic, strong) UIView *timecodeContainer;
@property (nonatomic, strong) UIView *recDotView;
@property (nonatomic, strong) UILabel *timecodeLabel;
@property (nonatomic, strong) UILabel *formatSubLabel;
@property (nonatomic, strong) UILabel *reconnectCapsule;

@property (nonatomic, strong) UIView *codecContainer;
@property (nonatomic, strong) UILabel *codecTopLabel;
@property (nonatomic, strong) UILabel *codecBottomLabel;

@property (nonatomic, strong) NSArray<UIView *> *slotSeparators;
@property (nonatomic, strong) UIView *bottomDivider;
@end

@implementation CMTopBarView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme chromeBgColor];
    _activeSlot = CMTopParamSlotNone;
    [self setupStatusRow];
    [self setupParamRow];
    [self updateWithTelemetry:[CMCameraHUDTelemetry defaultStandbyTelemetry]];
    return self;
}

- (void)setupStatusRow {
    _statusDot = [[UIView alloc] init];
    _statusDot.layer.cornerRadius = 4.0;
    _statusDot.backgroundColor = [CMTheme textDisabledColor];
    [self addSubview:_statusDot];

    _deviceButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _deviceButton.contentHorizontalAlignment = UIControlContentHorizontalAlignmentLeft;
    _deviceButton.titleLabel.font = [CMTheme telemetryFont];
    [_deviceButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_deviceButton addTarget:self action:@selector(handleConnectionTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_deviceButton];

    _batteryIconView = [[UIImageView alloc] initWithImage:[CMVectorIcons iconOfType:CMVectorIconBattery
                                                                               size:CGSizeMake(16, 12)
                                                                              color:[CMTheme textSecondaryColor]]];
    [self addSubview:_batteryIconView];

    _batteryLabel = [[UILabel alloc] init];
    _batteryLabel.font = [CMTheme telemetryFont];
    _batteryLabel.textColor = [CMTheme textSecondaryColor];
    [self addSubview:_batteryLabel];

    _storageIconView = [[UIImageView alloc] initWithImage:[CMVectorIcons iconOfType:CMVectorIconStorage
                                                                               size:CGSizeMake(14, 12)
                                                                              color:[CMTheme textSecondaryColor]]];
    [self addSubview:_storageIconView];

    _storageLabel = [[UILabel alloc] init];
    _storageLabel.font = [CMTheme telemetryFont];
    _storageLabel.textColor = [CMTheme textSecondaryColor];
    [self addSubview:_storageLabel];

    _networkLabel = [[UILabel alloc] init];
    _networkLabel.font = [CMTheme telemetryFont];
    _networkLabel.textColor = [CMTheme textSecondaryColor];
    _networkLabel.textAlignment = NSTextAlignmentRight;
    [self addSubview:_networkLabel];

    _settingsButton = [UIButton buttonWithType:UIButtonTypeCustom];
    UIImage *gear = [CMVectorIcons iconOfType:CMVectorIconSettings size:CGSizeMake(14, 14) color:[CMTheme textPrimaryColor]];
    [_settingsButton setImage:gear forState:UIControlStateNormal];
    _settingsButton.titleLabel.font = [CMTheme toolLabelFont];
    [_settingsButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_settingsButton addTarget:self action:@selector(handleSettingsTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_settingsButton];

    _connectButton = [UIButton buttonWithType:UIButtonTypeCustom];
    UIImage *link = [CMVectorIcons iconOfType:CMVectorIconLink size:CGSizeMake(14, 14) color:[CMTheme assistCyanColor]];
    [_connectButton setImage:link forState:UIControlStateNormal];
    _connectButton.titleLabel.font = [CMTheme toolLabelFont];
    [_connectButton setTitleColor:[CMTheme assistCyanColor] forState:UIControlStateNormal];
    [_connectButton addTarget:self action:@selector(handleConnectionTap) forControlEvents:UIControlEventTouchUpInside];
    [self addSubview:_connectButton];

    _statusDivider = [[UIView alloc] init];
    _statusDivider.backgroundColor = [CMTheme hairlineColor];
    [self addSubview:_statusDivider];
}

- (void)setupParamRow {
    _fpsBtn     = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotFPS title:CML(@"hud.param.fps")];
    _shutterBtn = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotShutter title:CML(@"hud.param.shutter")];
    _lensBtn    = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotLens title:CML(@"hud.param.lens")];
    _isoBtn     = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotISO title:CML(@"hud.param.iso")];
    _wbBtn      = [[CMTopParamButton alloc] initWithSlot:CMTopParamSlotWB title:CML(@"hud.param.wb")];
    [self reloadLocalizedStrings];

    NSArray<CMTopParamButton *> *btns = @[_fpsBtn, _shutterBtn, _lensBtn, _isoBtn, _wbBtn];
    for (CMTopParamButton *b in btns) {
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

    // Rightmost Codec/ColorSpace read-only badge
    _codecContainer = [[UIView alloc] init];
    [self addSubview:_codecContainer];

    _codecTopLabel = [[UILabel alloc] init];
    _codecTopLabel.font = [CMTheme toolLabelFont];
    _codecTopLabel.textColor = [CMTheme textPrimaryColor];
    _codecTopLabel.textAlignment = NSTextAlignmentCenter;
    _codecTopLabel.backgroundColor = [CMTheme surfaceColor];
    _codecTopLabel.layer.cornerRadius = 2.0;
    _codecTopLabel.clipsToBounds = YES;
    [_codecContainer addSubview:_codecTopLabel];

    _codecBottomLabel = [[UILabel alloc] init];
    _codecBottomLabel.font = [CMTheme scaleTickFont];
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
    CGFloat W = self.bounds.size.width;
    CGFloat statusH = kCMTopStatusHeight;
    CGFloat paramY = statusH;
    CGFloat paramH = self.bounds.size.height - statusH;

    // 1. Status Row (28pt)
    _statusDot.frame = CGRectMake(16, (statusH - 8) * 0.5, 8, 8);
    _deviceButton.frame = CGRectMake(30, 0, 210, statusH);

    _batteryIconView.frame = CGRectMake(252, (statusH - 12) * 0.5, 16, 12);
    _batteryLabel.frame = CGRectMake(272, 0, 56, statusH);

    _storageIconView.frame = CGRectMake(336, (statusH - 12) * 0.5, 14, 12);
    _storageLabel.frame = CGRectMake(354, 0, 170, statusH);

    _settingsButton.frame = CGRectMake(W - 72, 0, 62, statusH);
    _connectButton.frame = CGRectMake(W - 140, 0, 62, statusH);
    _networkLabel.frame = CGRectMake(W - 412, 0, 264, statusH);
    _statusDivider.frame = CGRectMake(0, statusH - kCMHairlineWidth, W, kCMHairlineWidth);

    // 2. Parameter Row (76pt) — proportional scaling around 1112pt baseline
    CGFloat scale = W / 1112.0;
    CGFloat wFPS     = floor(110.0 * scale);
    CGFloat wShutter = floor(124.0 * scale);
    CGFloat wLens    = floor(146.0 * scale);
    CGFloat wCenter  = floor(272.0 * scale);
    CGFloat wISO     = floor(110.0 * scale);
    CGFloat wWB      = floor(136.0 * scale);
    CGFloat wCodec   = W - (wFPS + wShutter + wLens + wCenter + wISO + wWB);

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
    _slotSeparators[5].frame = CGRectMake(x, paramY + 12, kCMHairlineWidth, paramH - 24);

    _codecContainer.frame = CGRectMake(x, paramY, wCodec, paramH);

    // Center Timecode internal layout
    _timecodeLabel.frame = CGRectMake(18, 12, wCenter - 36, 30);
    _recDotView.frame = CGRectMake(14, 22, 9, 9);
    _formatSubLabel.frame = CGRectMake(8, 46, wCenter - 16, 16);
    _reconnectCapsule.frame = CGRectMake(18, 22, wCenter - 36, 26);

    // Codec badge internal layout
    _codecTopLabel.frame = CGRectMake(12, 18, wCodec - 24, 20);
    _codecBottomLabel.frame = CGRectMake(8, 43, wCodec - 16, 16);

    _bottomDivider.frame = CGRectMake(0, self.bounds.size.height - kCMHairlineWidth, W, kCMHairlineWidth);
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

- (void)reloadLocalizedStrings {
    [_settingsButton setTitle:[NSString stringWithFormat:@" %@", CML(@"hud.settings_button")] forState:UIControlStateNormal];
    [_connectButton setTitle:[NSString stringWithFormat:@" %@", CML(@"hud.cam_button")] forState:UIControlStateNormal];
    _fpsBtn.microLabel.attributedText = [CMTheme microLabelString:CML(@"hud.param.fps") color:[CMTheme textSecondaryColor]];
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

    // Connection dot & device name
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
    NSString *devTitle = t.deviceName.length ? t.deviceName : CML(@"hud.no_camera");
    [_deviceButton setTitle:devTitle forState:UIControlStateNormal];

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
    _wbBtn.subValueLabel.text = (t.tintText.length > 0 && ![t.tintText isEqualToString:@"0"])
        ? [NSString stringWithFormat:CML(@"hud.param.tint"), t.tintText]
        : @"";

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
        _formatSubLabel.text = CML(@"hud.status.waiting_hint");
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

    _codecTopLabel.text = t.codecBadgeText ?: @"HEVC";
    _codecBottomLabel.text = t.colorSpaceBadgeText ?: @"Rec.709";
}

#pragma mark - Actions

- (void)handleParamTap:(CMTopParamButton *)sender {
    [CMTheme animatePressFeedbackOnView:sender pressed:YES];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.07 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [CMTheme animatePressFeedbackOnView:sender pressed:NO];
    });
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
