//
//  CMCameraExtrasPanel.m
//  CineMonitor
//

#import "CMCameraExtrasPanel.h"
#import "CMTheme.h"
#import "CMLocalization.h"
#import "CMAnimation.h"

@interface CMCameraExtrasPanel ()
@property (nonatomic, strong) UIView *cardView;
@property (nonatomic, strong) UILabel *titleLabel;
@property (nonatomic, strong) UIButton *doneButton;
@property (nonatomic, strong) UIView *headerDivider;
@property (nonatomic, strong) UIScrollView *scrollView;
@property (nonatomic, strong) UIView *contentView;

// Snapshot of camera state
@property (nonatomic, assign) BOOL connected;
@property (nonatomic, copy) NSSet<NSNumber *> *readOnlyProps;
@property (nonatomic, assign) int32_t stabilizationLevel;
@property (nonatomic, copy) NSArray<NSNumber *> *availableStabilizationLevels;
@property (nonatomic, assign) float aperture;
@property (nonatomic, copy) NSArray<NSNumber *> *availableApertures;
@property (nonatomic, assign) BOOL lightEnabled;
@property (nonatomic, assign) uint32_t lightValue;
@property (nonatomic, assign) int32_t autoExposurePreference;
@property (nonatomic, copy) NSArray<NSNumber *> *availableAutoExposurePreferences;
@property (nonatomic, copy) NSArray<NSString *> *availableSettingsPresets;
@property (nonatomic, copy, nullable) NSString *settingsPreset;
@property (nonatomic, assign) uint32_t videoWidth;
@property (nonatomic, assign) uint32_t videoHeight;
@property (nonatomic, assign) int32_t colorSpace;
@property (nonatomic, assign) BOOL isOpenGate;
@property (nonatomic, copy, nullable) NSString *audioSourceName;
@property (nonatomic, assign) uint32_t audioChannels;
@property (nonatomic, assign) float zoomTransition;
@property (nonatomic, assign) BOOL flickerFreeUnsupported;
@property (nonatomic, assign) BOOL continuousUnsupported;

// Static labels
@property (nonatomic, strong) UILabel *disconnectedLabel;
@property (nonatomic, strong) UILabel *stabSectionLabel;
@property (nonatomic, strong) UILabel *stabReadOnlyLabel;
@property (nonatomic, strong) UILabel *stabEmptyLabel;
@property (nonatomic, strong) UILabel *apertureSectionLabel;
@property (nonatomic, strong) UILabel *apertureReadOnlyLabel;
@property (nonatomic, strong) UILabel *apertureEmptyLabel;
@property (nonatomic, strong) UILabel *lightSectionLabel;
@property (nonatomic, strong) UILabel *lightReadOnlyLabel;
@property (nonatomic, strong) UISwitch *lightSwitch;
@property (nonatomic, strong) UILabel *lightLevelLabel;
@property (nonatomic, strong) UILabel *aeSectionLabel;
@property (nonatomic, strong) UILabel *aeReadOnlyLabel;
@property (nonatomic, strong) UILabel *aeEmptyLabel;
@property (nonatomic, strong) UILabel *presetsSectionLabel;
@property (nonatomic, strong) UILabel *presetsValueLabel;
@property (nonatomic, strong) UILabel *readOnlySectionLabel;
@property (nonatomic, strong) UILabel *formatLine;
@property (nonatomic, strong) UILabel *audioLine;
@property (nonatomic, strong) UILabel *zoomLine;
@property (nonatomic, strong) UILabel *unsupportedLine;

// Dynamic chip arrays
@property (nonatomic, strong) NSArray<UIButton *> *stabChips;
@property (nonatomic, strong) NSArray<UIButton *> *apertureChips;
@property (nonatomic, strong) NSArray<UIButton *> *lightChips;
@property (nonatomic, strong) NSArray<UIButton *> *aeChips;
@property (nonatomic, strong) NSArray<UIButton *> *presetChips;
@end

@implementation CMCameraExtrasPanel

static const CGFloat kCMExtrasPad = 16.0;
static const CGFloat kCMExtrasHeaderH = 42.0;
static const CGFloat kCMExtrasChipH = 34.0;
static const CGFloat kCMExtrasChipGap = 6.0;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    _readOnlyProps = [NSSet set];
    _availableStabilizationLevels = @[];
    _availableApertures = @[];
    _availableAutoExposurePreferences = @[];
    _availableSettingsPresets = @[];
    _stabChips = @[];
    _apertureChips = @[];
    _lightChips = @[];
    _aeChips = @[];
    _presetChips = @[];

    _cardView = [[UIView alloc] init];
    _cardView.backgroundColor = [CMTheme chromeBgColor];
    _cardView.layer.cornerRadius = 6.0;
    _cardView.layer.borderWidth = 1.0;
    _cardView.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _cardView.clipsToBounds = YES;
    [self addSubview:_cardView];

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.font = [UIFont systemFontOfSize:15.0 weight:UIFontWeightSemibold];
    _titleLabel.textColor = [CMTheme textPrimaryColor];
    _titleLabel.text = CML(@"settings.camera_ext");
    [_cardView addSubview:_titleLabel];

    _doneButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _doneButton.backgroundColor = [CMTheme surfaceHighlightColor];
    _doneButton.layer.cornerRadius = 4.0;
    _doneButton.layer.borderWidth = kCMHairlineWidth;
    _doneButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _doneButton.titleLabel.font = [CMTheme toolLabelFont];
    [_doneButton setTitle:CML(@"tool.guide.done") forState:UIControlStateNormal];
    [_doneButton setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [_doneButton addTarget:self action:@selector(handleDoneTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_doneButton);
    [_cardView addSubview:_doneButton];

    _headerDivider = [[UIView alloc] init];
    _headerDivider.backgroundColor = [CMTheme hairlineColor];
    [_cardView addSubview:_headerDivider];

    _scrollView = [[UIScrollView alloc] init];
    _scrollView.showsHorizontalScrollIndicator = NO;
    _scrollView.showsVerticalScrollIndicator = YES;
    _scrollView.alwaysBounceVertical = NO;
    _scrollView.backgroundColor = [UIColor clearColor];
    [_cardView addSubview:_scrollView];

    _contentView = [[UIView alloc] init];
    _contentView.backgroundColor = [UIColor clearColor];
    [_scrollView addSubview:_contentView];

    [self buildStaticControls];
    [self applyLocalizedTitles];
    [self rebuildDynamicControls];
    [self updateStates];
    [self setNeedsLayout];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(reloadLocalizedStrings)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (UILabel *)makeSectionLabel {
    UILabel *l = [[UILabel alloc] init];
    l.font = [UIFont systemFontOfSize:11.0 weight:UIFontWeightSemibold];
    l.textColor = [CMTheme textSecondaryColor];
    [_contentView addSubview:l];
    return l;
}

- (UILabel *)makeSmallLabelWithColor:(UIColor *)color {
    UILabel *l = [[UILabel alloc] init];
    l.font = [UIFont systemFontOfSize:10.0 weight:UIFontWeightMedium];
    l.textColor = color;
    l.textAlignment = NSTextAlignmentRight;
    [_contentView addSubview:l];
    return l;
}

- (UILabel *)makeInfoLine {
    UILabel *l = [[UILabel alloc] init];
    l.font = [CMTheme telemetryFont];
    l.textColor = [CMTheme textSecondaryColor];
    l.numberOfLines = 1;
    l.adjustsFontSizeToFitWidth = YES;
    l.minimumScaleFactor = 0.8;
    [_contentView addSubview:l];
    return l;
}

- (void)buildStaticControls {
    _disconnectedLabel = [[UILabel alloc] init];
    _disconnectedLabel.font = [UIFont systemFontOfSize:12.0 weight:UIFontWeightMedium];
    _disconnectedLabel.textColor = [CMTheme warnOrangeColor];
    _disconnectedLabel.text = CML(@"hud.no_camera");
    _disconnectedLabel.hidden = YES;
    [_contentView addSubview:_disconnectedLabel];

    _stabSectionLabel = [self makeSectionLabel];
    _stabReadOnlyLabel = [self makeSmallLabelWithColor:[CMTheme warnOrangeColor]];
    _stabReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _stabEmptyLabel = [self makeInfoLine];
    _stabEmptyLabel.textAlignment = NSTextAlignmentLeft;
    _stabEmptyLabel.text = @"--";

    _apertureSectionLabel = [self makeSectionLabel];
    _apertureReadOnlyLabel = [self makeSmallLabelWithColor:[CMTheme warnOrangeColor]];
    _apertureReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _apertureEmptyLabel = [self makeInfoLine];
    _apertureEmptyLabel.textAlignment = NSTextAlignmentLeft;
    _apertureEmptyLabel.text = @"--";

    _lightSectionLabel = [self makeSectionLabel];
    _lightReadOnlyLabel = [self makeSmallLabelWithColor:[CMTheme warnOrangeColor]];
    _lightReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _lightSwitch = [[UISwitch alloc] init];
    _lightSwitch.onTintColor = [UIColor colorWithWhite:.47 alpha:1];
    [_lightSwitch addTarget:self action:@selector(handleLightSwitchChanged:) forControlEvents:UIControlEventValueChanged];
    CMAttachPressFeedbackToControl(_lightSwitch);
    [_contentView addSubview:_lightSwitch];
    _lightLevelLabel = [[UILabel alloc] init];
    _lightLevelLabel.font = [UIFont systemFontOfSize:11.0 weight:UIFontWeightMedium];
    _lightLevelLabel.textColor = [CMTheme textSecondaryColor];
    [_contentView addSubview:_lightLevelLabel];

    _aeSectionLabel = [self makeSectionLabel];
    _aeReadOnlyLabel = [self makeSmallLabelWithColor:[CMTheme warnOrangeColor]];
    _aeReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _aeEmptyLabel = [self makeInfoLine];
    _aeEmptyLabel.textAlignment = NSTextAlignmentLeft;
    _aeEmptyLabel.text = @"--";

    _presetsSectionLabel = [self makeSectionLabel];
    _presetsValueLabel = [[UILabel alloc] init];
    _presetsValueLabel.font = [CMTheme telemetryFont];
    _presetsValueLabel.textColor = [CMTheme textSecondaryColor];
    _presetsValueLabel.numberOfLines = 2;
    [_contentView addSubview:_presetsValueLabel];

    _readOnlySectionLabel = [self makeSectionLabel];
    _formatLine = [self makeInfoLine];
    _audioLine = [self makeInfoLine];
    _zoomLine = [self makeInfoLine];
    _unsupportedLine = [self makeInfoLine];
}

- (void)applyLocalizedTitles {
    _titleLabel.text = CML(@"settings.camera_ext");
    [_doneButton setTitle:CML(@"tool.guide.done") forState:UIControlStateNormal];
    _disconnectedLabel.text = CML(@"hud.no_camera");
    _stabSectionLabel.text = CML(@"cam.ext.stabilization");
    _apertureSectionLabel.text = CML(@"cam.ext.aperture");
    _lightSectionLabel.text = CML(@"cam.ext.light");
    _lightLevelLabel.text = CML(@"cam.ext.light_level");
    _aeSectionLabel.text = CML(@"cam.ext.ae_pref");
    _presetsSectionLabel.text = CML(@"cam.ext.presets");
    _readOnlySectionLabel.text = CML(@"cam.ext.readonly");
    _stabReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _apertureReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _lightReadOnlyLabel.text = CML(@"cam.ext.readonly");
    _aeReadOnlyLabel.text = CML(@"cam.ext.readonly");
}

- (void)configureWithCameraState:(CMCameraState *)state
                       connected:(BOOL)connected
                   readOnlyProps:(NSSet<NSNumber *> *)readOnlyProps {
    _connected = connected;
    _readOnlyProps = [readOnlyProps copy] ?: [NSSet set];
    if (state) {
        _stabilizationLevel = (int32_t)state.stabilizationLevel;
        _availableStabilizationLevels = [state.availableStabilizationLevels copy] ?: @[];
        _aperture = state.aperture;
        _availableApertures = [state.availableApertures copy] ?: @[];
        _lightEnabled = state.lightEnabled;
        _lightValue = state.lightValue;
        _autoExposurePreference = state.autoExposurePreference;
        _availableAutoExposurePreferences = [state.availableAutoExposurePreferences copy] ?: @[];
        _availableSettingsPresets = [state.availableSettingsPresets copy] ?: @[];
        _settingsPreset = [state.settingsPreset copy];
        _videoWidth = state.videoWidth;
        _videoHeight = state.videoHeight;
        _colorSpace = state.colorSpace;
        _isOpenGate = state.isOpenGate;
        _audioSourceName = [state.audioSourceName copy];
        _audioChannels = state.audioChannels;
        _zoomTransition = state.zoomTransition;
        _flickerFreeUnsupported = state.flickerFreeShutterUnsupported;
        _continuousUnsupported = state.continuousRecordingUnsupported;
    } else {
        _stabilizationLevel = 0;
        _availableStabilizationLevels = @[];
        _aperture = 0.0f;
        _availableApertures = @[];
        _lightEnabled = NO;
        _lightValue = 0;
        _autoExposurePreference = 0;
        _availableAutoExposurePreferences = @[];
        _availableSettingsPresets = @[];
        _settingsPreset = nil;
        _videoWidth = 0;
        _videoHeight = 0;
        _colorSpace = 0;
        _isOpenGate = NO;
        _audioSourceName = nil;
        _audioChannels = 0;
        _zoomTransition = 0.0f;
        _flickerFreeUnsupported = NO;
        _continuousUnsupported = NO;
    }
    [self rebuildDynamicControls];
    [self updateStates];
    [self setNeedsLayout];
}

- (BOOL)isReadOnlyProp:(NSInteger)propId {
    return [_readOnlyProps containsObject:@(propId)];
}

#pragma mark - Dynamic Controls

- (UIButton *)makeChipWithTag:(NSInteger)tag action:(SEL)action {
    UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
    b.tag = tag;
    b.titleLabel.font = [UIFont systemFontOfSize:12.0 weight:UIFontWeightMedium];
    b.titleLabel.adjustsFontSizeToFitWidth = YES;
    b.titleLabel.minimumScaleFactor = 0.8;
    b.layer.cornerRadius = 4.0;
    b.layer.borderWidth = kCMHairlineWidth;
    b.backgroundColor = [CMTheme chromeBgColor];
    b.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [b addTarget:self action:action forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(b);
    [_contentView addSubview:b];
    return b;
}

- (void)removeChips:(NSArray<UIButton *> *)chips {
    for (UIButton *b in chips) [b removeFromSuperview];
}

- (void)rebuildDynamicControls {
    [self removeChips:_stabChips];
    [self removeChips:_apertureChips];
    [self removeChips:_lightChips];
    [self removeChips:_aeChips];
    [self removeChips:_presetChips];
    _stabChips = @[];
    _apertureChips = @[];
    _lightChips = @[];
    _aeChips = @[];
    _presetChips = @[];

    // Stabilization chips from camera-reported availableStabilizationLevels (prop 32)
    NSMutableArray<UIButton *> *stab = [NSMutableArray array];
    for (NSUInteger i = 0; i < _availableStabilizationLevels.count; i++) {
        int32_t level = _availableStabilizationLevels[i].intValue;
        UIButton *b = [self makeChipWithTag:(NSInteger)i action:@selector(handleStabChipTap:)];
        [b setTitle:[self stabilizationTitleForLevel:level] forState:UIControlStateNormal];
        [stab addObject:b];
    }
    _stabChips = stab;

    // Aperture chips from camera-reported availableApertures (prop 31)
    NSMutableArray<UIButton *> *ap = [NSMutableArray array];
    for (NSUInteger i = 0; i < _availableApertures.count; i++) {
        float f = _availableApertures[i].floatValue;
        UIButton *b = [self makeChipWithTag:(NSInteger)i action:@selector(handleApertureChipTap:)];
        [b setTitle:[NSString stringWithFormat:@"f/%.2f", f] forState:UIControlStateNormal];
        [ap addObject:b];
    }
    _apertureChips = ap;

    // Light level chips: fixed 0/25/50/75/100 (writes field3 while keeping enabled state)
    NSMutableArray<UIButton *> *light = [NSMutableArray array];
    NSArray<NSNumber *> *levels = @[@0, @25, @50, @75, @100];
    for (NSUInteger i = 0; i < levels.count; i++) {
        uint32_t lv = levels[i].unsignedIntValue;
        UIButton *b = [self makeChipWithTag:(NSInteger)lv action:@selector(handleLightChipTap:)];
        [b setTitle:[NSString stringWithFormat:@"%u%%", lv] forState:UIControlStateNormal];
        [light addObject:b];
    }
    _lightChips = light;

    // AE preference chips from camera-reported availableAutoExposurePreferences (prop 38)
    NSMutableArray<UIButton *> *ae = [NSMutableArray array];
    for (NSUInteger i = 0; i < _availableAutoExposurePreferences.count; i++) {
        int32_t pref = _availableAutoExposurePreferences[i].intValue;
        UIButton *b = [self makeChipWithTag:(NSInteger)i action:@selector(handleAEChipTap:)];
        [b setTitle:[self autoExposureTitleForPref:pref] forState:UIControlStateNormal];
        [ae addObject:b];
    }
    _aeChips = ae;

    // Scene presets (read-only; empty -> cam.ext.unsupported)
    NSMutableArray<UIButton *> *presets = [NSMutableArray array];
    for (NSUInteger i = 0; i < _availableSettingsPresets.count; i++) {
        UIButton *b = [self makeChipWithTag:(NSInteger)i action:@selector(handleNoopTap:)];
        [b setTitle:_availableSettingsPresets[i] forState:UIControlStateNormal];
        [presets addObject:b];
    }
    _presetChips = presets;
}

- (NSString *)stabilizationTitleForLevel:(int32_t)level {
    if (level == 1) return CML(@"cam.stab.level1");
    if (level == 2) return CML(@"cam.stab.level2");
    return [NSString stringWithFormat:CML(@"cam.stab.level_unknown"), (int)level];
}

- (NSString *)autoExposureTitleForPref:(int32_t)pref {
    if (pref == 1) return CML(@"cam.ae.speed");
    if (pref == 2) return CML(@"cam.ae.balanced");
    if (pref == 3) return CML(@"cam.ae.quality");
    return [NSString stringWithFormat:CML(@"cam.ae.unknown"), (int)pref];
}

- (NSString *)colorSpaceTextForValue:(int32_t)cs {
    switch (cs) {
        case 0:
        case 1: return @"Rec.709";
        case 2: return @"Rec.2020";
        case 3: return @"Rec.2020 HLG";
        case 4: return @"Rec.2020 PQ";
        default: return [NSString stringWithFormat:@"ColorSpace(%d)", (int)cs];
    }
}

- (void)styleChip:(UIButton *)chip selected:(BOOL)selected enabled:(BOOL)enabled {
    if (!enabled) {
        chip.backgroundColor = [CMTheme chromeBgColor];
        chip.layer.borderColor = [CMTheme hairlineColor].CGColor;
        [chip setTitleColor:[CMTheme textDisabledColor] forState:UIControlStateNormal];
        chip.enabled = NO;
        chip.alpha = 0.55;
        return;
    }
    chip.enabled = YES;
    chip.alpha = 1.0;
    if (selected) {
        chip.backgroundColor = [CMTheme surfaceHighlightColor];
        chip.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
        [chip setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    } else {
        chip.backgroundColor = [CMTheme chromeBgColor];
        chip.layer.borderColor = [CMTheme hairlineColor].CGColor;
        [chip setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    }
}

- (void)updateStates {
    BOOL connected = _connected;
    _disconnectedLabel.hidden = connected;

    BOOL stabRO = [self isReadOnlyProp:16];
    BOOL apRO = [self isReadOnlyProp:33];
    BOOL lightRO = [self isReadOnlyProp:40];
    BOOL aeRO = [self isReadOnlyProp:39];

    _stabReadOnlyLabel.hidden = !(connected && stabRO);
    _apertureReadOnlyLabel.hidden = !(connected && apRO);
    _lightReadOnlyLabel.hidden = !(connected && lightRO);
    _aeReadOnlyLabel.hidden = !(connected && aeRO);

    _stabEmptyLabel.hidden = (_stabChips.count > 0);
    _apertureEmptyLabel.hidden = (_apertureChips.count > 0);
    _aeEmptyLabel.hidden = (_aeChips.count > 0);

    BOOL stabEnabled = connected && !stabRO && _stabChips.count > 0;
    for (NSUInteger i = 0; i < _stabChips.count && i < _availableStabilizationLevels.count; i++) {
        int32_t lv = _availableStabilizationLevels[i].intValue;
        [self styleChip:_stabChips[i] selected:(lv == _stabilizationLevel) enabled:stabEnabled];
    }
    _stabSectionLabel.alpha = (connected && _stabChips.count > 0) ? 1.0 : 0.55;
    _stabEmptyLabel.alpha = 0.55;

    BOOL apEnabled = connected && !apRO && _apertureChips.count > 0;
    for (NSUInteger i = 0; i < _apertureChips.count && i < _availableApertures.count; i++) {
        float av = _availableApertures[i].floatValue;
        BOOL match = fabsf(av - _aperture) <= 0.02f;
        [self styleChip:_apertureChips[i] selected:match enabled:apEnabled];
    }
    _apertureSectionLabel.alpha = (connected && _apertureChips.count > 0) ? 1.0 : 0.55;

    BOOL lightEnabled = connected && !lightRO;
    _lightSwitch.enabled = lightEnabled;
    _lightSwitch.alpha = lightEnabled ? 1.0 : 0.55;
    _lightSwitch.on = _lightEnabled;
    _lightSectionLabel.alpha = lightEnabled ? 1.0 : 0.55;
    _lightLevelLabel.alpha = lightEnabled ? 1.0 : 0.55;
    for (UIButton *b in _lightChips) {
        uint32_t lv = (uint32_t)b.tag;
        BOOL match = (_lightValue == lv);
        [self styleChip:b selected:match enabled:lightEnabled];
    }

    BOOL aeEnabled = connected && !aeRO && _aeChips.count > 0;
    for (NSUInteger i = 0; i < _aeChips.count && i < _availableAutoExposurePreferences.count; i++) {
        int32_t pref = _availableAutoExposurePreferences[i].intValue;
        [self styleChip:_aeChips[i] selected:(pref == _autoExposurePreference) enabled:aeEnabled];
    }
    _aeSectionLabel.alpha = (connected && _aeChips.count > 0) ? 1.0 : 0.55;

    // Scene presets (read-only)
    if (_availableSettingsPresets.count == 0) {
        _presetsValueLabel.text = CML(@"cam.ext.unsupported");
        _presetsValueLabel.textColor = [CMTheme textDisabledColor];
    } else {
        _presetsValueLabel.text = [_availableSettingsPresets componentsJoinedByString:@" · "];
        _presetsValueLabel.textColor = [CMTheme textSecondaryColor];
    }
    for (UIButton *b in _presetChips) {
        [self styleChip:b selected:NO enabled:NO];
        b.alpha = 0.70;
    }

    // Read-only info block
    NSString *resText = (_videoWidth > 0 && _videoHeight > 0)
        ? [NSString stringWithFormat:@"%u×%u", _videoWidth, _videoHeight]
        : @"--";
    _formatLine.text = [NSString stringWithFormat:@"%@: %@ · %@ · OpenGate %@",
                        CML(@"cam.ext.format"), resText,
                        [self colorSpaceTextForValue:_colorSpace],
                        _isOpenGate ? @"ON" : @"OFF"];
    _audioLine.text = [NSString stringWithFormat:@"%@: %@ · %uch",
                       CML(@"cam.ext.audio_source"),
                       _audioSourceName.length ? _audioSourceName : @"--",
                       (unsigned)_audioChannels];
    _zoomLine.text = [NSString stringWithFormat:@"%@: %.2f",
                      CML(@"cam.ext.zoom_transition"), _zoomTransition];
    if (_flickerFreeUnsupported || _continuousUnsupported) {
        _unsupportedLine.hidden = NO;
        _unsupportedLine.text = [NSString stringWithFormat:@"Flicker-Free / Continuous: %@", CML(@"cam.ext.unsupported")];
        _unsupportedLine.textColor = [CMTheme textDisabledColor];
    } else {
        _unsupportedLine.hidden = YES;
    }
}

#pragma mark - Actions

- (void)handleDoneTap {
    if ([self.delegate respondsToSelector:@selector(cameraExtrasPanelDidRequestDismiss:)]) {
        [self.delegate cameraExtrasPanelDidRequestDismiss:self];
    }
}

- (void)handleNoopTap {
}

- (void)handleStabChipTap:(UIButton *)sender {
    if (!_connected || [self isReadOnlyProp:16]) return;
    if (sender.tag < 0 || (NSUInteger)sender.tag >= _availableStabilizationLevels.count) return;
    int32_t level = _availableStabilizationLevels[(NSUInteger)sender.tag].intValue;
    if ([self.delegate respondsToSelector:@selector(cameraExtrasPanel:didRequestSetStabilization:)]) {
        [self.delegate cameraExtrasPanel:self didRequestSetStabilization:level];
    }
}

- (void)handleApertureChipTap:(UIButton *)sender {
    if (!_connected || [self isReadOnlyProp:33]) return;
    if (sender.tag < 0 || (NSUInteger)sender.tag >= _availableApertures.count) return;
    float ap = _availableApertures[(NSUInteger)sender.tag].floatValue;
    if ([self.delegate respondsToSelector:@selector(cameraExtrasPanel:didRequestSetAperture:)]) {
        [self.delegate cameraExtrasPanel:self didRequestSetAperture:ap];
    }
}

- (void)handleLightSwitchChanged:(UISwitch *)sw {
    if (!_connected || [self isReadOnlyProp:40]) {
        sw.on = _lightEnabled;
        return;
    }
    uint32_t v = _lightValue;
    if (v > 100) v = 50;
    if ([self.delegate respondsToSelector:@selector(cameraExtrasPanel:didRequestSetLightEnabled:value:)]) {
        [self.delegate cameraExtrasPanel:self didRequestSetLightEnabled:sw.on value:v];
    }
}

- (void)handleLightChipTap:(UIButton *)sender {
    if (!_connected || [self isReadOnlyProp:40]) return;
    uint32_t v = (uint32_t)MAX(0, MIN(100, sender.tag));
    if ([self.delegate respondsToSelector:@selector(cameraExtrasPanel:didRequestSetLightEnabled:value:)]) {
        [self.delegate cameraExtrasPanel:self didRequestSetLightEnabled:_lightEnabled value:v];
    }
}

- (void)handleAEChipTap:(UIButton *)sender {
    if (!_connected || [self isReadOnlyProp:39]) return;
    if (sender.tag < 0 || (NSUInteger)sender.tag >= _availableAutoExposurePreferences.count) return;
    int32_t pref = _availableAutoExposurePreferences[(NSUInteger)sender.tag].intValue;
    if ([self.delegate respondsToSelector:@selector(cameraExtrasPanel:didRequestSetAutoExposurePreference:)]) {
        [self.delegate cameraExtrasPanel:self didRequestSetAutoExposurePreference:pref];
    }
}

- (void)reloadLocalizedStrings {
    [self applyLocalizedTitles];
    [self rebuildDynamicControls];
    [self updateStates];
    [self setNeedsLayout];
}

#pragma mark - Layout

- (CGFloat)layoutChips:(NSArray<UIButton *> *)chips
                  topY:(CGFloat)y
                 width:(CGFloat)width
                  apply:(BOOL)apply {
    if (chips.count == 0) return y;
    CGFloat x = 0.0;
    CGFloat rowH = 0.0;
    NSDictionary *attrs = @{NSFontAttributeName: [UIFont systemFontOfSize:12.0 weight:UIFontWeightMedium]};
    for (UIButton *b in chips) {
        NSString *t = [b titleForState:UIControlStateNormal] ?: @"";
        CGSize sz = [t sizeWithAttributes:attrs];
        CGFloat bw = MAX(48.0, ceil(sz.width) + 24.0);
        bw = MIN(bw, width);
        if (x > 0.0 && x + bw > width + 0.5) {
            x = 0.0;
            y += kCMExtrasChipH + kCMExtrasChipGap;
        }
        if (apply) b.frame = CGRectMake(x, y, bw, kCMExtrasChipH);
        x += bw + kCMExtrasChipGap;
        rowH = kCMExtrasChipH;
    }
    return y + rowH;
}

- (CGFloat)layoutSectionsInWidth:(CGFloat)width apply:(BOOL)apply {
    CGFloat y = 0.0;
    const CGFloat labelH = 16.0;
    const CGFloat labelGap = 6.0;
    const CGFloat sectionGap = 12.0;
    const CGFloat roW = MIN(96.0, MAX(56.0, width * 0.40));

    if (!_connected) {
        if (apply) _disconnectedLabel.frame = CGRectMake(0, y, width, 18.0);
        y += 18.0 + 8.0;
    }

    // Stabilization
    if (apply) {
        _stabSectionLabel.frame = CGRectMake(0, y, width - roW, labelH);
        _stabReadOnlyLabel.frame = CGRectMake(width - roW, y, roW, labelH);
    }
    y += labelH + labelGap;
    if (_stabChips.count > 0) {
        y = [self layoutChips:_stabChips topY:y width:width apply:apply];
    } else {
        if (apply) _stabEmptyLabel.frame = CGRectMake(0, y, 80.0, 18.0);
        y += 18.0;
    }
    y += sectionGap;

    // Aperture
    if (apply) {
        _apertureSectionLabel.frame = CGRectMake(0, y, width - roW, labelH);
        _apertureReadOnlyLabel.frame = CGRectMake(width - roW, y, roW, labelH);
    }
    y += labelH + labelGap;
    if (_apertureChips.count > 0) {
        y = [self layoutChips:_apertureChips topY:y width:width apply:apply];
    } else {
        if (apply) _apertureEmptyLabel.frame = CGRectMake(0, y, 80.0, 18.0);
        y += 18.0;
    }
    y += sectionGap;

    // Light: switch row + chips row
    if (apply) {
        _lightSectionLabel.frame = CGRectMake(0, y, width - roW, labelH);
        _lightReadOnlyLabel.frame = CGRectMake(width - roW, y, roW, labelH);
    }
    y += labelH + 4.0;
    if (apply) {
        _lightSwitch.frame = CGRectMake(0, y, 51.0, 31.0);
        _lightLevelLabel.frame = CGRectMake(60.0, y + 6.0, MAX(0.0, width - 60.0), 18.0);
    }
    y += 31.0 + 6.0;
    y = [self layoutChips:_lightChips topY:y width:width apply:apply];
    y += sectionGap;

    // AE Preference
    if (apply) {
        _aeSectionLabel.frame = CGRectMake(0, y, width - roW, labelH);
        _aeReadOnlyLabel.frame = CGRectMake(width - roW, y, roW, labelH);
    }
    y += labelH + labelGap;
    if (_aeChips.count > 0) {
        y = [self layoutChips:_aeChips topY:y width:width apply:apply];
    } else {
        if (apply) _aeEmptyLabel.frame = CGRectMake(0, y, 80.0, 18.0);
        y += 18.0;
    }
    y += sectionGap;

    // Scene presets (read-only)
    if (apply) _presetsSectionLabel.frame = CGRectMake(0, y, width, labelH);
    y += labelH + labelGap;
    if (apply) _presetsValueLabel.frame = CGRectMake(0, y, width, _availableSettingsPresets.count > 0 ? 34.0 : 18.0);
    y += (_availableSettingsPresets.count > 0 ? 34.0 : 18.0);
    y += sectionGap;

    // Read-only info block
    if (apply) _readOnlySectionLabel.frame = CGRectMake(0, y, width, labelH);
    y += labelH + labelGap;
    const CGFloat lineH = 18.0;
    if (apply) _formatLine.frame = CGRectMake(0, y, width, lineH);
    y += lineH;
    if (apply) _audioLine.frame = CGRectMake(0, y, width, lineH);
    y += lineH;
    if (apply) _zoomLine.frame = CGRectMake(0, y, width, lineH);
    y += lineH;
    if (!_unsupportedLine.hidden) {
        if (apply) _unsupportedLine.frame = CGRectMake(0, y, width, lineH);
        y += lineH;
    }
    return y;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    if (W < 10.0 || H < 10.0) return;

    // Full-viewport hosts get a centered card clamped to the window; callers that pass the
    // card frame directly still fill that frame. Vertical scrolling remains inside the card.
    BOOL containerMode = (W > 620.0 || H > 560.0);
    CGFloat cardW = containerMode ? MIN(560.0, MAX(0.0, W - 32.0)) : W;
    CGFloat maxCardH = containerMode ? MIN(520.0, MAX(0.0, H - 32.0)) : H;
    CGFloat contentW = MAX(0.0, cardW - kCMExtrasPad * 2.0);

    CGFloat contentH = [self layoutSectionsInWidth:contentW apply:NO];
    CGFloat naturalH = kCMExtrasHeaderH + contentH + kCMExtrasPad + 10.0;
    CGFloat cardH = containerMode ? MIN(naturalH, maxCardH) : H;
    CGFloat cardX = containerMode ? floor((W - cardW) * 0.5) : 0.0;
    CGFloat cardY = containerMode ? floor((H - cardH) * 0.5) : 0.0;
    _cardView.frame = CGRectMake(cardX, cardY, cardW, cardH);

    CGFloat pad = kCMExtrasPad;
    CGFloat innerW = MAX(0.0, cardW - pad * 2.0);
    _titleLabel.frame = CGRectMake(pad, floor((kCMExtrasHeaderH - 24.0) * 0.5) + 2.0, MAX(0.0, innerW - 84.0), 24.0);
    _doneButton.frame = CGRectMake(cardW - pad - 72.0, 5.0, 72.0, 32.0);
    _headerDivider.frame = CGRectMake(0.0, kCMExtrasHeaderH, cardW, kCMHairlineWidth);

    CGFloat scrollY = kCMExtrasHeaderH + 8.0;
    CGFloat scrollH = MAX(0.0, cardH - scrollY - 6.0);
    _scrollView.frame = CGRectMake(0.0, scrollY, cardW, scrollH);
    _contentView.frame = CGRectMake(pad, 0.0, innerW, contentH);

    [self layoutSectionsInWidth:innerW apply:YES];
    _scrollView.contentSize = CGSizeMake(innerW, contentH + 10.0);
}

- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event {
    if (self.hidden) return nil;
    BOOL containerMode = (self.bounds.size.width > 620.0 || self.bounds.size.height > 560.0);
    if (containerMode && !CGRectContainsPoint(_cardView.frame, point)) {
        return nil;
    }
    return [super hitTest:point withEvent:event];
}

@end
