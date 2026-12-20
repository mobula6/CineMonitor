//
//  CMGuideConfigPanel.m
//  CineMonitor
//

#import "CMGuideConfigPanel.h"
#import "CMTheme.h"
#import "CMLocalization.h"
#import "CMAnimation.h"

@interface CMGuideConfigPanel ()
@property (nonatomic, assign) CMRenderConfig config;
@property (nonatomic, strong) UIView *cardView;
@property (nonatomic, strong) UILabel *titleLabel;
@property (nonatomic, strong) UIButton *doneButton;
@property (nonatomic, strong) UIView *headerDivider;
@property (nonatomic, strong) UIScrollView *scrollView;
@property (nonatomic, strong) UIView *contentView;

// Section labels
@property (nonatomic, strong) UILabel *aspectSectionLabel;
@property (nonatomic, strong) UILabel *overlaySectionLabel;
@property (nonatomic, strong) UILabel *matteSectionLabel;
@property (nonatomic, strong) UILabel *safeSectionLabel;

// Section 1: Aspect chips (tag = CMFrameGuideAspect)
@property (nonatomic, strong) NSArray<UIButton *> *aspectChips;
// Section 2: Overlay chips (tag 0 thirds / 1 center cross / 2 safe area)
@property (nonatomic, strong) NSArray<UIButton *> *overlayChips;
// Section 3: Matte chips (tag 0 light / 1 medium / 2 deep)
@property (nonatomic, strong) NSArray<UIButton *> *matteChips;
@property (nonatomic, strong) UILabel *matteHintLabel;
// Section 4: Safe area
@property (nonatomic, strong) NSArray<UIButton *> *safeRatioChips; // tag 0..6 follow..custom
@property (nonatomic, strong) UILabel *widthLabel;
@property (nonatomic, strong) UIButton *widthMinusButton;
@property (nonatomic, strong) UIButton *widthPlusButton;
@property (nonatomic, strong) UILabel *widthValueLabel;

@property (nonatomic, strong) UILabel *customRatioLabel;
@property (nonatomic, strong) UILabel *customWLabel;
@property (nonatomic, strong) UIButton *customWMinusButton;
@property (nonatomic, strong) UIButton *customWPlusButton;
@property (nonatomic, strong) UILabel *customHLabel;
@property (nonatomic, strong) UIButton *customHMinusButton;
@property (nonatomic, strong) UIButton *customHPlusButton;

@property (nonatomic, assign) NSInteger safePresetIndex; // 0..6
@property (nonatomic, assign) int32_t lastCustomNum;
@property (nonatomic, assign) int32_t lastCustomDen;
@end

@implementation CMGuideConfigPanel

static const CGFloat kCMGuidePanelPad = 16.0;
static const CGFloat kCMGuideHeaderH = 42.0;
static const CGFloat kCMGuideChipH = 34.0;
static const CGFloat kCMGuideChipGap = 6.0;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    _config = CMRenderConfigDefault();
    _lastCustomNum = 16;
    _lastCustomDen = 9;
    _safePresetIndex = 1;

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
    _titleLabel.text = CML(@"tool.guide.title");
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

    [self buildControls];
    [self applyLocalizedTitles];
    [self updateControlStates];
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

- (UIButton *)makeStepButtonWithTitle:(NSString *)title action:(SEL)action {
    UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
    b.backgroundColor = [CMTheme surfaceColor];
    b.layer.cornerRadius = 4.0;
    b.layer.borderWidth = kCMHairlineWidth;
    b.layer.borderColor = [CMTheme hairlineColor].CGColor;
    b.titleLabel.font = [UIFont monospacedDigitSystemFontOfSize:15.0 weight:UIFontWeightSemibold];
    [b setTitle:title forState:UIControlStateNormal];
    [b setTitleColor:[CMTheme textPrimaryColor] forState:UIControlStateNormal];
    [b addTarget:self action:action forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(b);
    [_contentView addSubview:b];
    return b;
}

- (void)buildControls {
    _aspectSectionLabel = [self makeSectionLabel];
    _overlaySectionLabel = [self makeSectionLabel];
    _matteSectionLabel = [self makeSectionLabel];
    _safeSectionLabel = [self makeSectionLabel];
    [_contentView addSubview:_aspectSectionLabel];
    [_contentView addSubview:_overlaySectionLabel];
    [_contentView addSubview:_matteSectionLabel];
    [_contentView addSubview:_safeSectionLabel];

    NSMutableArray *aspect = [NSMutableArray array];
    for (NSInteger i = CMFrameGuideAspectNone; i <= CMFrameGuideAspect916; i++) {
        [aspect addObject:[self makeChipWithTag:i action:@selector(handleAspectTap:)]];
    }
    _aspectChips = aspect;

    NSMutableArray *overlay = [NSMutableArray array];
    for (NSInteger i = 0; i < 3; i++) {
        [overlay addObject:[self makeChipWithTag:i action:@selector(handleOverlayTap:)]];
    }
    _overlayChips = overlay;

    NSMutableArray *matte = [NSMutableArray array];
    for (NSInteger i = 0; i < 3; i++) {
        [matte addObject:[self makeChipWithTag:i action:@selector(handleMatteTap:)]];
    }
    _matteChips = matte;

    _matteHintLabel = [[UILabel alloc] init];
    _matteHintLabel.font = [UIFont systemFontOfSize:10.0 weight:UIFontWeightRegular];
    _matteHintLabel.textColor = [CMTheme textSecondaryColor];
    [_contentView addSubview:_matteHintLabel];

    NSMutableArray *ratios = [NSMutableArray array];
    for (NSInteger i = 0; i < 7; i++) {
        [ratios addObject:[self makeChipWithTag:i action:@selector(handleSafeRatioTap:)]];
    }
    _safeRatioChips = ratios;

    _widthLabel = [[UILabel alloc] init];
    _widthLabel.font = [UIFont systemFontOfSize:11.0 weight:UIFontWeightMedium];
    _widthLabel.textColor = [CMTheme textSecondaryColor];
    [_contentView addSubview:_widthLabel];
    _widthMinusButton = [self makeStepButtonWithTitle:@"−" action:@selector(handleWidthMinusTap)];
    _widthPlusButton = [self makeStepButtonWithTitle:@"+" action:@selector(handleWidthPlusTap)];
    _widthValueLabel = [[UILabel alloc] init];
    _widthValueLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _widthValueLabel.textColor = [CMTheme textPrimaryColor];
    _widthValueLabel.textAlignment = NSTextAlignmentCenter;
    [_contentView addSubview:_widthValueLabel];

    _customRatioLabel = [[UILabel alloc] init];
    _customRatioLabel.font = [UIFont systemFontOfSize:11.0 weight:UIFontWeightMedium];
    _customRatioLabel.textColor = [CMTheme textSecondaryColor];
    [_contentView addSubview:_customRatioLabel];

    _customWLabel = [[UILabel alloc] init];
    _customWLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _customWLabel.textColor = [CMTheme textPrimaryColor];
    _customWLabel.textAlignment = NSTextAlignmentCenter;
    [_contentView addSubview:_customWLabel];

    _customWMinusButton = [self makeStepButtonWithTitle:@"−" action:@selector(handleCustomWMinusTap)];
    _customWPlusButton = [self makeStepButtonWithTitle:@"+" action:@selector(handleCustomWPlusTap)];

    _customHLabel = [[UILabel alloc] init];
    _customHLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _customHLabel.textColor = [CMTheme textPrimaryColor];
    _customHLabel.textAlignment = NSTextAlignmentCenter;
    [_contentView addSubview:_customHLabel];

    _customHMinusButton = [self makeStepButtonWithTitle:@"−" action:@selector(handleCustomHMinusTap)];
    _customHPlusButton = [self makeStepButtonWithTitle:@"+" action:@selector(handleCustomHPlusTap)];
}

- (UILabel *)makeSectionLabel {
    UILabel *l = [[UILabel alloc] init];
    l.font = [UIFont systemFontOfSize:11.0 weight:UIFontWeightSemibold];
    l.textColor = [CMTheme textSecondaryColor];
    return l;
}

- (void)applyLocalizedTitles {
    _titleLabel.text = CML(@"tool.guide.title");
    [_doneButton setTitle:CML(@"tool.guide.done") forState:UIControlStateNormal];
    _aspectSectionLabel.text = CML(@"tool.guide.section.aspect");
    _overlaySectionLabel.text = CML(@"tool.guide.section.overlay");
    _matteSectionLabel.text = CML(@"tool.guide.section.matte");
    _safeSectionLabel.text = CML(@"tool.guide.section.safe_area");

    NSArray<NSString *> *aspectTitles = @[CML(@"tool.cfg.off"), @"2.39:1", @"2.00:1", @"1.85:1", @"9:16"];
    for (NSUInteger i = 0; i < _aspectChips.count && i < aspectTitles.count; i++) {
        [_aspectChips[i] setTitle:aspectTitles[i] forState:UIControlStateNormal];
    }
    NSArray<NSString *> *overlayTitles = @[CML(@"guide.thirds"), CML(@"guide.center_cross"), CML(@"guide.safe_area")];
    for (NSUInteger i = 0; i < _overlayChips.count && i < overlayTitles.count; i++) {
        [_overlayChips[i] setTitle:overlayTitles[i] forState:UIControlStateNormal];
    }
    NSArray<NSString *> *matteTitles = @[CML(@"guide.matte.light"), CML(@"guide.matte.medium"), CML(@"guide.matte.deep")];
    for (NSUInteger i = 0; i < _matteChips.count && i < matteTitles.count; i++) {
        [_matteChips[i] setTitle:matteTitles[i] forState:UIControlStateNormal];
    }
    _matteHintLabel.text = CML(@"guide.matte.hint");
    NSArray<NSString *> *ratioTitles = @[CML(@"guide.safe.follow"), @"16:9", @"4:3", @"1:1", @"2.39:1", @"9:16", CML(@"guide.safe.custom")];
    for (NSUInteger i = 0; i < _safeRatioChips.count && i < ratioTitles.count; i++) {
        [_safeRatioChips[i] setTitle:ratioTitles[i] forState:UIControlStateNormal];
    }
    _widthLabel.text = CML(@"guide.safe.width");
    _customRatioLabel.text = CML(@"guide.safe.ratio_wh");
    [self updateCustomLabels];
}

#pragma mark - Config Sync

- (void)configureWithRenderConfig:(CMRenderConfig)config {
    _config = CMRenderConfigNormalize(config);
    // Derive safe-area preset index
    int32_t n = _config.safeAreaAspectNum;
    int32_t d = (_config.safeAreaAspectDen > 0) ? _config.safeAreaAspectDen : 1;
    if (n == 0) {
        _safePresetIndex = 0;
    } else if (n == 16 && d == 9) {
        _safePresetIndex = 1;
    } else if (n == 4 && d == 3) {
        _safePresetIndex = 2;
    } else if (n == 1 && d == 1) {
        _safePresetIndex = 3;
    } else if (n == 239 && d == 100) {
        _safePresetIndex = 4;
    } else if (n == 9 && d == 16) {
        _safePresetIndex = 5;
    } else {
        _safePresetIndex = 6;
    }
    if (n > 0) {
        _lastCustomNum = MAX(1, MIN(300, n));
        _lastCustomDen = MAX(1, MIN(300, d));
    }
    [self updateControlStates];
    [self setNeedsLayout];
}

- (void)reloadLocalizedStrings {
    [self applyLocalizedTitles];
    [self updateControlStates];
    [self setNeedsLayout];
}

- (void)updateCustomLabels {
    long w = (long)MAX(1, MIN(300, _config.safeAreaAspectNum > 0 ? _config.safeAreaAspectNum : _lastCustomNum));
    long h = (long)MAX(1, MIN(300, _config.safeAreaAspectDen > 0 ? _config.safeAreaAspectDen : _lastCustomDen));
    _customWLabel.text = [NSString stringWithFormat:@"W %ld", w];
    _customHLabel.text = [NSString stringWithFormat:@"H %ld", h];
    _widthValueLabel.text = [NSString stringWithFormat:@"%.0f%%", _config.safeAreaWidthPercent];
}

- (void)styleChip:(UIButton *)chip selected:(BOOL)selected {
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

- (void)updateControlStates {
    // 1. Frame reference
    for (UIButton *b in _aspectChips) {
        [self styleChip:b selected:(b.tag == (NSInteger)_config.frameGuideAspect)];
    }
    // 2. Overlays
    [_overlayChips[0] setTitleColor:([CMTheme textPrimaryColor]) forState:UIControlStateNormal];
    [self styleChip:_overlayChips[0] selected:_config.ruleOfThirdsEnabled];
    [self styleChip:_overlayChips[1] selected:_config.centerCrossEnabled];
    [self styleChip:_overlayChips[2] selected:_config.safeAreaEnabled];

    // 3. Matte density (disabled when frame guide is Off; value preserved)
    BOOL matteEnabled = (_config.frameGuideAspect != CMFrameGuideAspectNone);
    float op = CMGuideNormalizeMatteOpacity(_config.frameMatteOpacity);
    NSInteger matteIdx = (op <= 0.6f) ? 0 : ((op <= 0.85f) ? 1 : 2);
    _matteSectionLabel.alpha = matteEnabled ? 1.0 : 0.40;
    _matteHintLabel.alpha = matteEnabled ? 1.0 : 0.40;
    for (NSUInteger i = 0; i < _matteChips.count; i++) {
        UIButton *b = _matteChips[i];
        [self styleChip:b selected:(matteEnabled && (NSInteger)i == matteIdx)];
        b.enabled = matteEnabled;
        b.userInteractionEnabled = matteEnabled;
        b.alpha = matteEnabled ? 1.0 : 0.40;
    }

    // 4. Safe area (dimmed but still configurable when safe-area overlay is OFF)
    for (NSUInteger i = 0; i < _safeRatioChips.count; i++) {
        [self styleChip:_safeRatioChips[i] selected:((NSInteger)i == _safePresetIndex)];
    }
    BOOL safeDim = !_config.safeAreaEnabled;
    CGFloat sectionAlpha = safeDim ? 0.55 : 1.0;
    _safeSectionLabel.alpha = sectionAlpha;
    for (UIButton *b in _safeRatioChips) b.alpha = sectionAlpha;
    _widthLabel.alpha = sectionAlpha;
    _widthValueLabel.alpha = sectionAlpha;
    _widthMinusButton.alpha = sectionAlpha;
    _widthPlusButton.alpha = sectionAlpha;
    BOOL custom = (_safePresetIndex == 6);
    _customRatioLabel.hidden = !custom;
    _customWLabel.hidden = !custom;
    _customWMinusButton.hidden = !custom;
    _customWPlusButton.hidden = !custom;
    _customHLabel.hidden = !custom;
    _customHMinusButton.hidden = !custom;
    _customHPlusButton.hidden = !custom;
    _customRatioLabel.alpha = sectionAlpha;
    _customWLabel.alpha = sectionAlpha;
    _customWMinusButton.alpha = sectionAlpha;
    _customWPlusButton.alpha = sectionAlpha;
    _customHLabel.alpha = sectionAlpha;
    _customHMinusButton.alpha = sectionAlpha;
    _customHPlusButton.alpha = sectionAlpha;

    [self updateCustomLabels];
}

- (void)notifyConfigChanged {
    _config = CMRenderConfigNormalize(_config);
    [self updateControlStates];
    if ([self.delegate respondsToSelector:@selector(guideConfigPanel:didChangeRenderConfig:)]) {
        [self.delegate guideConfigPanel:self didChangeRenderConfig:_config];
    }
}

#pragma mark - Actions

- (void)handleDoneTap {
    if ([self.delegate respondsToSelector:@selector(guideConfigPanelDidRequestDismiss:)]) {
        [self.delegate guideConfigPanelDidRequestDismiss:self];
    }
}

- (void)handleAspectTap:(UIButton *)sender {
    _config.frameGuideAspect = (CMFrameGuideAspect)sender.tag;
    [self notifyConfigChanged];
}

- (void)handleOverlayTap:(UIButton *)sender {
    switch (sender.tag) {
        case 0: _config.ruleOfThirdsEnabled = !_config.ruleOfThirdsEnabled; break;
        case 1: _config.centerCrossEnabled = !_config.centerCrossEnabled; break;
        case 2: _config.safeAreaEnabled = !_config.safeAreaEnabled; break;
        default: break;
    }
    [self notifyConfigChanged];
}

- (void)handleMatteTap:(UIButton *)sender {
    if (_config.frameGuideAspect == CMFrameGuideAspectNone) return;
    switch (sender.tag) {
        case 0: _config.frameMatteOpacity = kCMGuideMatteLight; break;
        case 1: _config.frameMatteOpacity = kCMGuideMatteMedium; break;
        case 2: default: _config.frameMatteOpacity = kCMGuideMatteDeep; break;
    }
    [self notifyConfigChanged];
}

- (void)handleSafeRatioTap:(UIButton *)sender {
    switch (sender.tag) {
        case 0: _config.safeAreaAspectNum = 0; _config.safeAreaAspectDen = 1; break;
        case 1: _config.safeAreaAspectNum = 16; _config.safeAreaAspectDen = 9; break;
        case 2: _config.safeAreaAspectNum = 4; _config.safeAreaAspectDen = 3; break;
        case 3: _config.safeAreaAspectNum = 1; _config.safeAreaAspectDen = 1; break;
        case 4: _config.safeAreaAspectNum = 239; _config.safeAreaAspectDen = 100; break;
        case 5: _config.safeAreaAspectNum = 9; _config.safeAreaAspectDen = 16; break;
        case 6: default: {
            int32_t n = (_config.safeAreaAspectNum > 0) ? _config.safeAreaAspectNum : _lastCustomNum;
            int32_t d = (_config.safeAreaAspectNum > 0 && _config.safeAreaAspectDen > 0) ? _config.safeAreaAspectDen : _lastCustomDen;
            n = MAX(1, MIN(300, n));
            d = MAX(1, MIN(300, d));
            _config.safeAreaAspectNum = n;
            _config.safeAreaAspectDen = d;
            _lastCustomNum = n;
            _lastCustomDen = d;
            break;
        }
    }
    _safePresetIndex = sender.tag;
    [self notifyConfigChanged];
    [self setNeedsLayout];
}

- (void)handleWidthMinusTap {
    float v = roundf(_config.safeAreaWidthPercent / 5.0f) * 5.0f;
    v = MAX(kCMSafeAreaMinWidthPct, MIN(kCMSafeAreaMaxWidthPct, v - 5.0f));
    _config.safeAreaWidthPercent = v;
    [self notifyConfigChanged];
}

- (void)handleWidthPlusTap {
    float v = roundf(_config.safeAreaWidthPercent / 5.0f) * 5.0f;
    v = MAX(kCMSafeAreaMinWidthPct, MIN(kCMSafeAreaMaxWidthPct, v + 5.0f));
    _config.safeAreaWidthPercent = v;
    [self notifyConfigChanged];
}

- (void)adjustCustomW:(int32_t)delta {
    if (_safePresetIndex != 6) return;
    int32_t w = (_config.safeAreaAspectNum > 0) ? _config.safeAreaAspectNum : _lastCustomNum;
    w = MAX(1, MIN(300, w + delta));
    _config.safeAreaAspectNum = w;
    _lastCustomNum = w;
    if (_config.safeAreaAspectDen <= 0) _config.safeAreaAspectDen = MAX(1, _lastCustomDen);
    [self notifyConfigChanged];
    [self setNeedsLayout];
}

- (void)adjustCustomH:(int32_t)delta {
    if (_safePresetIndex != 6) return;
    int32_t h = (_config.safeAreaAspectDen > 0) ? _config.safeAreaAspectDen : _lastCustomDen;
    h = MAX(1, MIN(300, h + delta));
    _config.safeAreaAspectDen = h;
    _lastCustomDen = h;
    if (_config.safeAreaAspectNum <= 0) _config.safeAreaAspectNum = MAX(1, _lastCustomNum);
    [self notifyConfigChanged];
    [self setNeedsLayout];
}

- (void)handleCustomWMinusTap { [self adjustCustomW:-1]; }
- (void)handleCustomWPlusTap  { [self adjustCustomW:1]; }
- (void)handleCustomHMinusTap { [self adjustCustomH:-1]; }
- (void)handleCustomHPlusTap  { [self adjustCustomH:1]; }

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
            y += kCMGuideChipH + kCMGuideChipGap;
        }
        if (apply) {
            b.frame = CGRectMake(x, y, bw, kCMGuideChipH);
        }
        x += bw + kCMGuideChipGap;
        rowH = kCMGuideChipH;
    }
    return y + rowH;
}

- (CGFloat)layoutSectionsInWidth:(CGFloat)width apply:(BOOL)apply {
    CGFloat y = 0.0;
    const CGFloat sectionLabelH = 13.0;
    const CGFloat labelGap = 3.0;
    const CGFloat sectionGap = 5.0;

    // 1. Frame Reference
    if (apply) _aspectSectionLabel.frame = CGRectMake(0, y, width, sectionLabelH);
    y += sectionLabelH + labelGap;
    y = [self layoutChips:_aspectChips topY:y width:width apply:apply];
    y += sectionGap;

    // 2. Overlays
    if (apply) _overlaySectionLabel.frame = CGRectMake(0, y, width, sectionLabelH);
    y += sectionLabelH + labelGap;
    y = [self layoutChips:_overlayChips topY:y width:width apply:apply];
    y += sectionGap;

    // 3. Matte Density + hint
    if (apply) _matteSectionLabel.frame = CGRectMake(0, y, width, sectionLabelH);
    y += sectionLabelH + labelGap;
    y = [self layoutChips:_matteChips topY:y width:width apply:apply];
    y += 2.0;
    if (apply) _matteHintLabel.frame = CGRectMake(0, y, width, 10.0);
    y += 10.0 + sectionGap;

    // 4. Safe Area
    if (apply) _safeSectionLabel.frame = CGRectMake(0, y, width, sectionLabelH);
    y += sectionLabelH + labelGap;
    y = [self layoutChips:_safeRatioChips topY:y width:width apply:apply];
    y += 3.0;

    // Width row: label + [-] [90%] [+]
    BOOL narrowWidthRow = (width < 230.0);
    CGFloat widthLabelW = narrowWidthRow ? 68.0 : 96.0;
    CGFloat widthBx = narrowWidthRow ? 74.0 : 100.0;
    CGFloat stepW = narrowWidthRow ? 30.0 : 34.0;
    CGFloat valueW = narrowWidthRow ? 44.0 : 50.0;
    if (apply) {
        _widthLabel.frame = CGRectMake(0, y, widthLabelW, kCMGuideChipH);
        _widthMinusButton.frame = CGRectMake(widthBx, y, stepW, kCMGuideChipH);
        _widthValueLabel.frame = CGRectMake(widthBx + stepW + 2.0, y, valueW, kCMGuideChipH);
        _widthPlusButton.frame = CGRectMake(widthBx + stepW + valueW + 6.0, y, stepW, kCMGuideChipH);
    }
    y += kCMGuideChipH;
    if (_safePresetIndex == 6) {
        y += 3.0;
        BOOL wrappedCustom = (width < 380.0);
        if (wrappedCustom) {
            CGFloat bx = 74.0;
            if (apply) {
                _customRatioLabel.frame = CGRectMake(0, y, 70.0, kCMGuideChipH);
                _customWMinusButton.frame = CGRectMake(bx, y, 34.0, kCMGuideChipH);
                _customWLabel.frame = CGRectMake(bx + 38.0, y, 52.0, kCMGuideChipH);
                _customWPlusButton.frame = CGRectMake(bx + 94.0, y, 34.0, kCMGuideChipH);
            }
            y += kCMGuideChipH + 2.0;
            if (apply) {
                _customHMinusButton.frame = CGRectMake(bx, y, 34.0, kCMGuideChipH);
                _customHLabel.frame = CGRectMake(bx + 38.0, y, 52.0, kCMGuideChipH);
                _customHPlusButton.frame = CGRectMake(bx + 94.0, y, 34.0, kCMGuideChipH);
            }
            y += kCMGuideChipH;
        } else {
            if (apply) {
                _customRatioLabel.frame = CGRectMake(0, y, 96.0, kCMGuideChipH);
                CGFloat bx = 100.0;
                _customWMinusButton.frame = CGRectMake(bx, y, 34.0, kCMGuideChipH);
                _customWLabel.frame = CGRectMake(bx + 38.0, y, 52.0, kCMGuideChipH);
                _customWPlusButton.frame = CGRectMake(bx + 94.0, y, 34.0, kCMGuideChipH);
                CGFloat cx = bx + 136.0;
                _customHMinusButton.frame = CGRectMake(cx, y, 34.0, kCMGuideChipH);
                _customHLabel.frame = CGRectMake(cx + 38.0, y, 52.0, kCMGuideChipH);
                _customHPlusButton.frame = CGRectMake(cx + 94.0, y, 34.0, kCMGuideChipH);
            }
            y += kCMGuideChipH;
        }
    }
    return y;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat W = self.bounds.size.width;
    CGFloat H = self.bounds.size.height;
    if (W < 10.0 || H < 10.0) return;

    BOOL containerMode = (W > 820.0 || H > 560.0);
    CGFloat cardW = containerMode ? MIN(760.0, MAX(0.0, W - 32.0)) : W;
    CGFloat contentW = MAX(120.0, cardW - kCMGuidePanelPad * 2.0);

    // Dry-run to measure natural content height.
    CGFloat contentH = [self layoutSectionsInWidth:contentW apply:NO];
    CGFloat naturalCardH = kCMGuideHeaderH + contentH + kCMGuidePanelPad + 10.0;
    CGFloat maxCardH = containerMode ? MIN(520.0, MAX(0.0, H - 32.0)) : H;
    CGFloat cardH = containerMode ? MIN(naturalCardH, maxCardH) : H;
    CGFloat cardX = containerMode ? floor((W - cardW) * 0.5) : 0.0;
    CGFloat cardY = containerMode ? floor((H - cardH) * 0.5) : 0.0;
    _cardView.frame = CGRectMake(cardX, cardY, cardW, cardH);

    CGFloat pad = kCMGuidePanelPad;
    CGFloat innerW = cardW - pad * 2.0;
    _titleLabel.frame = CGRectMake(pad, floor((kCMGuideHeaderH - 24.0) * 0.5) + 2.0, MAX(0.0, innerW - 84.0), 24.0);
    _doneButton.frame = CGRectMake(cardW - pad - 72.0, 5.0, 72.0, 32.0);
    _headerDivider.frame = CGRectMake(0.0, kCMGuideHeaderH, cardW, kCMHairlineWidth);

    CGFloat scrollY = kCMGuideHeaderH + 8.0;
    CGFloat scrollH = MAX(0.0, cardH - scrollY - 6.0);
    _scrollView.frame = CGRectMake(0.0, scrollY, cardW, scrollH);
    _contentView.frame = CGRectMake(pad, 0.0, innerW, contentH);

    contentW = innerW;
    [self layoutSectionsInWidth:contentW apply:YES];
    _scrollView.contentSize = CGSizeMake(innerW, contentH + 10.0);
}

- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event {
    if (self.hidden) return nil;
    BOOL containerMode = (self.bounds.size.width > 820.0 || self.bounds.size.height > 560.0);
    if (containerMode && !CGRectContainsPoint(_cardView.frame, point)) {
        return nil; // Let the VC's full-screen scrim handle outside taps.
    }
    return [super hitTest:point withEvent:event];
}

@end
