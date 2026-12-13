//
//  CMMonitorViewController.m
//  CineMonitor
//

#import "CMMonitorViewController.h"
#import "CMTheme.h"
#import "CMLocalization.h"
#import "CMBottomToolbarView.h"
#import "CMRightControlRail.h"
#import "CMParameterWheelView.h"
#import "CMScopeOverlayView.h"
#import "CMDiagnosticsViewController.h"
#import "../Render/CMMetalRenderer.h"

#pragma mark - CAMetalLayer-backed Viewport View

@interface CMMetalViewportView : UIView
@property (nonatomic, readonly) CAMetalLayer *metalLayer;
@end

@implementation CMMetalViewportView

+ (Class)layerClass {
    return [CAMetalLayer class];
}

- (CAMetalLayer *)metalLayer {
    return (CAMetalLayer *)self.layer;
}

@end

#pragma mark - Mini Tool Config Popover Bar (Long-Press Bottom Tool)

@interface CMToolMiniConfigBar : UIView
@property (nonatomic, copy, nullable) void (^onOptionSelected)(NSInteger index);
- (void)configureWithTitle:(NSString *)title options:(NSArray<NSString *> *)options selectedIndex:(NSInteger)selectedIndex;
@end

@implementation CMToolMiniConfigBar {
    UILabel *_titleLabel;
    NSArray<UIButton *> *_buttons;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderColor = [CMTheme assistCyanColor].CGColor;
    self.layer.borderWidth = 1.0;

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.font = [CMTheme toolLabelFont];
    _titleLabel.textColor = [CMTheme assistCyanColor];
    [self addSubview:_titleLabel];
    return self;
}

- (void)configureWithTitle:(NSString *)title options:(NSArray<NSString *> *)options selectedIndex:(NSInteger)selectedIndex {
    _titleLabel.text = title;
    for (UIButton *b in _buttons) [b removeFromSuperview];

    NSMutableArray *arr = [NSMutableArray array];
    for (NSUInteger i = 0; i < options.count; i++) {
        UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
        b.tag = (NSInteger)i;
        BOOL sel = ((NSInteger)i == selectedIndex);
        b.backgroundColor = sel ? [CMTheme assistCyanColor] : [CMTheme chromeBgColor];
        b.layer.cornerRadius = 2.5;
        b.layer.borderWidth = kCMHairlineWidth;
        b.layer.borderColor = [CMTheme hairlineColor].CGColor;
        b.titleLabel.font = [CMTheme telemetryFont];
        [b setTitle:options[i] forState:UIControlStateNormal];
        [b setTitleColor:(sel ? [CMTheme canvasBlackColor] : [CMTheme textPrimaryColor]) forState:UIControlStateNormal];
        [b addTarget:self action:@selector(handleOptionTap:) forControlEvents:UIControlEventTouchUpInside];
        [self addSubview:b];
        [arr addObject:b];
    }
    _buttons = arr;
    [self setNeedsLayout];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    _titleLabel.frame = CGRectMake(10, 4, w - 20, 14);
    if (_buttons.count == 0) return;
    CGFloat pad = 8.0, gap = 6.0;
    CGFloat bw = floor((w - pad * 2.0 - gap * (_buttons.count - 1)) / _buttons.count);
    for (NSUInteger i = 0; i < _buttons.count; i++) {
        _buttons[i].frame = CGRectMake(pad + i * (bw + gap), 22.0, bw, h - 28.0);
    }
}

- (void)handleOptionTap:(UIButton *)sender {
    if (self.onOptionSelected) self.onOptionSelected(sender.tag);
}

@end

#pragma mark - CMMonitorViewController

@interface CMMonitorViewController () <
    CMTopBarViewDelegate,
    CMBottomToolbarViewDelegate,
    CMRightControlRailDelegate,
    CMParameterWheelViewDelegate,
    CMConnectionSheetViewDelegate,
    CMMetalRendererScopeDelegate,
    UIGestureRecognizerDelegate
>

@property (nonatomic, assign, readwrite) CMRenderConfig renderConfig;
@property (nonatomic, strong) CMCameraHUDTelemetry *currentTelemetry;

@property (nonatomic, strong) CMMetalViewportView *viewportView;
@property (nonatomic, strong) CMMetalRenderer *metalRenderer;
@property (nonatomic, strong) CMScopeOverlayView *scopeOverlayView;

@property (nonatomic, strong) CMTopBarView *topBarView;
@property (nonatomic, strong) CMBottomToolbarView *bottomToolbarView;
@property (nonatomic, strong) CMRightControlRail *rightControlRail;
@property (nonatomic, strong) CMParameterWheelView *parameterWheelView;
@property (nonatomic, strong) CMToolMiniConfigBar *toolMiniConfigBar;
@property (nonatomic, strong) CMConnectionSheetView *connectionSheetView;
@property (nonatomic, strong) UIView *quickSettingsPanel;
@property (nonatomic, strong) UILabel *qsTitleLabel;
@property (nonatomic, strong) UILabel *qsProfileLabel;
@property (nonatomic, strong) UISegmentedControl *qsProfileSegment;
@property (nonatomic, strong) UILabel *qsVolumeLabel;
@property (nonatomic, strong) UISlider *qsVolumeSlider;
@property (nonatomic, strong) UILabel *qsBrightnessLabel;
@property (nonatomic, strong) UISlider *qsBrightnessSlider;
@property (nonatomic, strong) UILabel *qsSafetyLabel;
@property (nonatomic, strong) UISwitch *qsSafetySwitch;
@property (nonatomic, strong) UILabel *qsAutoConnLabel;
@property (nonatomic, strong) UISwitch *qsAutoConnSwitch;
@property (nonatomic, strong) UILabel *qsLangLabel;
@property (nonatomic, strong) UISegmentedControl *qsLangSegment;
@property (nonatomic, strong) UIButton *qsDiagButton;
@property (nonatomic, strong) UIButton *qsResetAssistButton;
@property (nonatomic, strong) UILabel *toastBannerLabel;
@property (nonatomic, strong) UIView *touchAFReticleView;

@property (nonatomic, strong, nullable) CMCameraState *lastCameraState;
@property (nonatomic, assign, readwrite) CMPreviewProfile preferredPreviewProfile;
@property (nonatomic, assign) BOOL isLensLocked;

@property (nonatomic, assign) BOOL cleanFeedActive;
@property (nonatomic, assign) BOOL rightRailExpanded;
@property (nonatomic, assign, readwrite) BOOL audioMuted;
@property (nonatomic, assign, readwrite) float monitorVolume;
@property (nonatomic, assign, readwrite) BOOL autoConnectEnabled;
@property (nonatomic, assign) BOOL recordSafetyLockEnabled;
@property (nonatomic, assign) BOOL cameraLutActive;
@property (nonatomic, copy, nullable) NSString *cameraLutName;
@property (nonatomic, assign) BOOL isConnectedToCamera;
@property (nonatomic, assign) CGFloat pinchStartScale;
@property (nonatomic, assign) CMMonitorToolType activeMiniConfigTool;

// Cached numeric parameter values & available lenses for wheel initialization
@property (nonatomic, assign) double cachedFPS;
@property (nonatomic, assign) double cachedShutterAngle;
@property (nonatomic, assign) double cachedZoomFactor;
@property (nonatomic, assign) double cachedISO;
@property (nonatomic, assign) double cachedWBKelvin;
@property (nonatomic, assign) BOOL cachedShutterAuto;
@property (nonatomic, assign) BOOL cachedISOAuto;
@property (nonatomic, assign) BOOL cachedWBAuto;
@property (nonatomic, copy) NSArray<CMLensInfo *> *availableLenses;

@end

@implementation CMMonitorViewController

- (instancetype)init {
    self = [super initWithNibName:nil bundle:nil];
    if (!self) return nil;
    _renderConfig = CMRenderConfigDefault();
    _currentTelemetry = [CMCameraHUDTelemetry defaultStandbyTelemetry];
    _cachedFPS = 24.0;
    _cachedShutterAngle = 180.0;
    _cachedZoomFactor = 1.0;
    _cachedISO = 800.0;
    _cachedWBKelvin = 5600.0;
    _monitorVolume = 1.0f;
    _autoConnectEnabled = YES;
    _recordSafetyLockEnabled = YES;
    _preferredPreviewProfile = CMPreviewProfile1080p30;
    [self loadPersistedPreferences];
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
}

- (void)loadPersistedPreferences {
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:@"CM_RightRailExpanded"]) _rightRailExpanded = [ud boolForKey:@"CM_RightRailExpanded"];
    if ([ud objectForKey:@"CM_RecordSafetyLock"]) _recordSafetyLockEnabled = [ud boolForKey:@"CM_RecordSafetyLock"];
    if ([ud objectForKey:@"CM_AutoConnect"]) _autoConnectEnabled = [ud boolForKey:@"CM_AutoConnect"];
    if ([ud objectForKey:@"CM_MonitorVolume"]) _monitorVolume = fmaxf(0.0f, fminf(1.0f, [ud floatForKey:@"CM_MonitorVolume"]));
    if ([ud objectForKey:@"CM_AudioMuted"]) _audioMuted = [ud boolForKey:@"CM_AudioMuted"];
    if ([ud objectForKey:@"CM_PreviewProfile"]) _preferredPreviewProfile = (CMPreviewProfile)[ud integerForKey:@"CM_PreviewProfile"];

    if ([ud objectForKey:@"CM_PeakingEnabled"]) _renderConfig.peakingEnabled = [ud boolForKey:@"CM_PeakingEnabled"];
    if ([ud objectForKey:@"CM_PeakingColor"]) _renderConfig.peakingColor = (CMPeakingColor)[ud integerForKey:@"CM_PeakingColor"];
    if ([ud objectForKey:@"CM_ZebraEnabled"]) _renderConfig.zebraEnabled = [ud boolForKey:@"CM_ZebraEnabled"];
    if ([ud objectForKey:@"CM_ZebraHigh"]) _renderConfig.zebraHighThreshold = [ud floatForKey:@"CM_ZebraHigh"];
    if ([ud objectForKey:@"CM_FalseColorEnabled"]) _renderConfig.falseColorEnabled = [ud boolForKey:@"CM_FalseColorEnabled"];
    if ([ud objectForKey:@"CM_FrameGuideAspect"]) _renderConfig.frameGuideAspect = (CMFrameGuideAspect)[ud integerForKey:@"CM_FrameGuideAspect"];
    if ([ud objectForKey:@"CM_MirrorH"]) _renderConfig.mirrorHorizontal = [ud boolForKey:@"CM_MirrorH"];
    if ([ud objectForKey:@"CM_FlipV"]) _renderConfig.flipVertical = [ud boolForKey:@"CM_FlipV"];
}

- (void)savePersistedPreferences {
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    [ud setBool:_rightRailExpanded forKey:@"CM_RightRailExpanded"];
    [ud setBool:_recordSafetyLockEnabled forKey:@"CM_RecordSafetyLock"];
    [ud setBool:_autoConnectEnabled forKey:@"CM_AutoConnect"];
    [ud setFloat:_monitorVolume forKey:@"CM_MonitorVolume"];
    [ud setBool:_audioMuted forKey:@"CM_AudioMuted"];
    [ud setInteger:_preferredPreviewProfile forKey:@"CM_PreviewProfile"];

    [ud setBool:_renderConfig.peakingEnabled forKey:@"CM_PeakingEnabled"];
    [ud setInteger:_renderConfig.peakingColor forKey:@"CM_PeakingColor"];
    [ud setBool:_renderConfig.zebraEnabled forKey:@"CM_ZebraEnabled"];
    [ud setFloat:_renderConfig.zebraHighThreshold forKey:@"CM_ZebraHigh"];
    [ud setBool:_renderConfig.falseColorEnabled forKey:@"CM_FalseColorEnabled"];
    [ud setInteger:_renderConfig.frameGuideAspect forKey:@"CM_FrameGuideAspect"];
    [ud setBool:_renderConfig.mirrorHorizontal forKey:@"CM_MirrorH"];
    [ud setBool:_renderConfig.flipVertical forKey:@"CM_FlipV"];
}

- (BOOL)prefersStatusBarHidden {
    return YES;
}

- (UIInterfaceOrientationMask)supportedInterfaceOrientations {
    return UIInterfaceOrientationMaskLandscape;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [CMTheme canvasBlackColor];
    // iOS 10 equivalent of contentInsetAdjustmentBehavior = .never
    self.automaticallyAdjustsScrollViewInsets = NO;

    [self setupViewportAndMetal];
    [self setupHUDViews];
    [self setupGestures];
    [self syncAllViewsWithRenderConfig];

    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleLanguageChanged)
                                                 name:CMAppLanguageDidChangeNotification
                                               object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleAppDidEnterBackground)
                                                 name:UIApplicationDidEnterBackgroundNotification
                                               object:nil];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(handleAppWillEnterForeground)
                                                 name:UIApplicationWillEnterForegroundNotification
                                               object:nil];
}

- (void)viewDidAppear:(BOOL)animated {
    [super viewDidAppear:animated];
    [self updateIdleTimerForConnectionState];
}

- (void)viewWillDisappear:(BOOL)animated {
    [super viewWillDisappear:animated];
    [UIApplication sharedApplication].idleTimerDisabled = NO;
}

- (void)updateIdleTimerForConnectionState {
    [UIApplication sharedApplication].idleTimerDisabled = _isConnectedToCamera;
}

- (void)handleAppDidEnterBackground {
    [UIApplication sharedApplication].idleTimerDisabled = NO;
    [_metalRenderer releaseTransientResources];
}

- (void)handleAppWillEnterForeground {
    [self updateIdleTimerForConnectionState];
    [_metalRenderer renderCurrentFrame];
}

- (void)handleLanguageChanged {
    [_topBarView reloadLocalizedStrings];
    [_bottomToolbarView reloadLocalizedStrings];
    [_rightControlRail reloadLocalizedStrings];
    [_parameterWheelView reloadLocalizedStrings];
    [_scopeOverlayView reloadLocalizedStrings];
    [_connectionSheetView reloadLocalizedStrings];
    [self reloadQuickSettingsStrings];
}

#pragma mark - View Setup

- (void)setupViewportAndMetal {
    _viewportView = [[CMMetalViewportView alloc] initWithFrame:CGRectZero];
    _viewportView.backgroundColor = [CMTheme canvasBlackColor];
    [self.view addSubview:_viewportView];

    _metalRenderer = [[CMMetalRenderer alloc] initWithMetalLayer:_viewportView.metalLayer];
    _metalRenderer.scopeDelegate = self;
    _metalRenderer.config = _renderConfig;

    _scopeOverlayView = [[CMScopeOverlayView alloc] initWithFrame:CGRectZero];
    [self.view addSubview:_scopeOverlayView];
}

- (void)setupHUDViews {
    _topBarView = [[CMTopBarView alloc] initWithFrame:CGRectZero];
    _topBarView.delegate = self;
    [self.view addSubview:_topBarView];

    _parameterWheelView = [[CMParameterWheelView alloc] initWithFrame:CGRectZero];
    _parameterWheelView.delegate = self;
    _parameterWheelView.hidden = YES;
    [self.view addSubview:_parameterWheelView];

    _bottomToolbarView = [[CMBottomToolbarView alloc] initWithFrame:CGRectZero];
    _bottomToolbarView.delegate = self;
    _bottomToolbarView.rightRailExpanded = _rightRailExpanded;
    _bottomToolbarView.recordSafetyLockEnabled = _recordSafetyLockEnabled;
    _bottomToolbarView.audioMuted = _audioMuted;
    [self.view addSubview:_bottomToolbarView];

    _rightControlRail = [[CMRightControlRail alloc] initWithFrame:CGRectZero];
    _rightControlRail.delegate = self;
    _rightControlRail.recordSafetyLockEnabled = _recordSafetyLockEnabled;
    _rightControlRail.hidden = !_rightRailExpanded;
    [self.view addSubview:_rightControlRail];

    _toolMiniConfigBar = [[CMToolMiniConfigBar alloc] initWithFrame:CGRectZero];
    _toolMiniConfigBar.hidden = YES;
    [self.view addSubview:_toolMiniConfigBar];

    [self setupQuickSettingsPanel];

    _toastBannerLabel = [[UILabel alloc] init];
    _toastBannerLabel.font = [UIFont systemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _toastBannerLabel.textColor = [CMTheme canvasBlackColor];
    _toastBannerLabel.backgroundColor = [CMTheme paramAmberColor];
    _toastBannerLabel.textAlignment = NSTextAlignmentCenter;
    _toastBannerLabel.layer.cornerRadius = 3.0;
    _toastBannerLabel.clipsToBounds = YES;
    _toastBannerLabel.hidden = YES;
    _toastBannerLabel.userInteractionEnabled = NO;
    [self.view addSubview:_toastBannerLabel];

    _connectionSheetView = [[CMConnectionSheetView alloc] initWithFrame:CGRectZero];
    _connectionSheetView.delegate = self;
    _connectionSheetView.hidden = YES;
    [self.view addSubview:_connectionSheetView];
}

- (void)setupQuickSettingsPanel {
    _quickSettingsPanel = [[UIView alloc] init];
    _quickSettingsPanel.backgroundColor = [CMTheme chromeBgColor];
    _quickSettingsPanel.layer.cornerRadius = 4.0;
    _quickSettingsPanel.layer.borderWidth = 1.0;
    _quickSettingsPanel.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _quickSettingsPanel.hidden = YES;
    [self.view addSubview:_quickSettingsPanel];

    _qsTitleLabel = [[UILabel alloc] init];
    _qsTitleLabel.font = [CMTheme sectionTitleFont];
    _qsTitleLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsTitleLabel];

    _qsProfileLabel = [[UILabel alloc] init];
    _qsProfileLabel.font = [CMTheme telemetryFont];
    _qsProfileLabel.textColor = [CMTheme textSecondaryColor];
    [_quickSettingsPanel addSubview:_qsProfileLabel];

    _qsProfileSegment = [[UISegmentedControl alloc] initWithItems:@[CML(@"settings.profile_24"), CML(@"settings.profile_30"), CML(@"settings.profile_60")]];
    _qsProfileSegment.tintColor = [CMTheme paramAmberColor];
    if (_preferredPreviewProfile == CMPreviewProfile1080p24) _qsProfileSegment.selectedSegmentIndex = 0;
    else if (_preferredPreviewProfile == CMPreviewProfile1080p60) _qsProfileSegment.selectedSegmentIndex = 2;
    else _qsProfileSegment.selectedSegmentIndex = 1;
    [_qsProfileSegment addTarget:self action:@selector(handleProfileSegmentChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsProfileSegment];

    _touchAFReticleView = [[UIView alloc] initWithFrame:CGRectMake(0, 0, 56, 56)];
    _touchAFReticleView.backgroundColor = [UIColor clearColor];
    _touchAFReticleView.layer.borderColor = [CMTheme safeGreenColor].CGColor;
    _touchAFReticleView.layer.borderWidth = 1.5;
    _touchAFReticleView.hidden = YES;
    _touchAFReticleView.userInteractionEnabled = NO;
    [_viewportView addSubview:_touchAFReticleView];

    _qsVolumeLabel = [[UILabel alloc] init];
    _qsVolumeLabel.font = [CMTheme telemetryFont];
    _qsVolumeLabel.textColor = [CMTheme textSecondaryColor];
    [_quickSettingsPanel addSubview:_qsVolumeLabel];

    _qsVolumeSlider = [[UISlider alloc] init];
    _qsVolumeSlider.minimumValue = 0.0f;
    _qsVolumeSlider.maximumValue = 1.0f;
    _qsVolumeSlider.value = _monitorVolume;
    _qsVolumeSlider.minimumTrackTintColor = [CMTheme assistCyanColor];
    [_qsVolumeSlider addTarget:self action:@selector(handleVolumeSliderChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsVolumeSlider];

    _qsBrightnessLabel = [[UILabel alloc] init];
    _qsBrightnessLabel.font = [CMTheme telemetryFont];
    _qsBrightnessLabel.textColor = [CMTheme textSecondaryColor];
    [_quickSettingsPanel addSubview:_qsBrightnessLabel];

    _qsBrightnessSlider = [[UISlider alloc] init];
    _qsBrightnessSlider.minimumValue = 0.05f;
    _qsBrightnessSlider.maximumValue = 1.0f;
    _qsBrightnessSlider.value = (float)[UIScreen mainScreen].brightness;
    _qsBrightnessSlider.minimumTrackTintColor = [CMTheme paramAmberColor];
    [_qsBrightnessSlider addTarget:self action:@selector(handleBrightnessSliderChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsBrightnessSlider];

    _qsSafetyLabel = [[UILabel alloc] init];
    _qsSafetyLabel.font = [CMTheme telemetryFont];
    _qsSafetyLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsSafetyLabel];

    _qsSafetySwitch = [[UISwitch alloc] init];
    _qsSafetySwitch.onTintColor = [CMTheme paramAmberColor];
    _qsSafetySwitch.on = _recordSafetyLockEnabled;
    [_qsSafetySwitch addTarget:self action:@selector(handleSafetySwitchChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsSafetySwitch];

    _qsAutoConnLabel = [[UILabel alloc] init];
    _qsAutoConnLabel.font = [CMTheme telemetryFont];
    _qsAutoConnLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsAutoConnLabel];

    _qsAutoConnSwitch = [[UISwitch alloc] init];
    _qsAutoConnSwitch.onTintColor = [CMTheme assistCyanColor];
    _qsAutoConnSwitch.on = _autoConnectEnabled;
    [_qsAutoConnSwitch addTarget:self action:@selector(handleAutoConnSwitchChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsAutoConnSwitch];

    _qsLangLabel = [[UILabel alloc] init];
    _qsLangLabel.font = [CMTheme telemetryFont];
    _qsLangLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsLangLabel];

    _qsLangSegment = [[UISegmentedControl alloc] initWithItems:@[CML(@"settings.lang_zh"), CML(@"settings.lang_en")]];
    _qsLangSegment.selectedSegmentIndex = ([CMLocalization currentLanguage] == CMAppLanguageEnglish) ? 1 : 0;
    _qsLangSegment.tintColor = [CMTheme assistCyanColor];
    [_qsLangSegment addTarget:self action:@selector(handleLanguageSegmentChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsLangSegment];

    _qsDiagButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _qsDiagButton.backgroundColor = [CMTheme surfaceColor];
    _qsDiagButton.layer.cornerRadius = 3.0;
    _qsDiagButton.layer.borderWidth = 1.0;
    _qsDiagButton.layer.borderColor = [CMTheme assistCyanColor].CGColor;
    _qsDiagButton.titleLabel.font = [CMTheme telemetryFont];
    [_qsDiagButton setTitleColor:[CMTheme assistCyanColor] forState:UIControlStateNormal];
    [_qsDiagButton addTarget:self action:@selector(handleOpenDiagnosticsTap) forControlEvents:UIControlEventTouchUpInside];
    [_quickSettingsPanel addSubview:_qsDiagButton];

    _qsResetAssistButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _qsResetAssistButton.backgroundColor = [CMTheme surfaceColor];
    _qsResetAssistButton.layer.cornerRadius = 3.0;
    _qsResetAssistButton.layer.borderWidth = kCMHairlineWidth;
    _qsResetAssistButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _qsResetAssistButton.titleLabel.font = [CMTheme telemetryFont];
    [_qsResetAssistButton setTitleColor:[CMTheme textSecondaryColor] forState:UIControlStateNormal];
    [_qsResetAssistButton addTarget:self action:@selector(handleResetAssistTap) forControlEvents:UIControlEventTouchUpInside];
    [_quickSettingsPanel addSubview:_qsResetAssistButton];

    [self reloadQuickSettingsStrings];
}

- (void)reloadQuickSettingsStrings {
    _qsTitleLabel.text = CML(@"settings.title");
    _qsProfileLabel.text = CML(@"settings.preview_profile");
    [_qsProfileSegment setTitle:CML(@"settings.profile_24") forSegmentAtIndex:0];
    [_qsProfileSegment setTitle:CML(@"settings.profile_30") forSegmentAtIndex:1];
    [_qsProfileSegment setTitle:CML(@"settings.profile_60") forSegmentAtIndex:2];
    _qsVolumeLabel.text = [NSString stringWithFormat:@"%@: %d%%", CML(@"settings.monitor_volume"), (int)roundf(_monitorVolume * 100.0f)];
    _qsBrightnessLabel.text = [NSString stringWithFormat:@"%@: %d%%", CML(@"settings.screen_brightness"), (int)roundf((float)[UIScreen mainScreen].brightness * 100.0f)];
    _qsSafetyLabel.text = CML(@"settings.rec_safety_lock");
    _qsAutoConnLabel.text = CML(@"settings.auto_connect");
    _qsLangLabel.text = CML(@"settings.language");
    [_qsDiagButton setTitle:CML(@"settings.open_diagnostics") forState:UIControlStateNormal];
    [_qsResetAssistButton setTitle:CML(@"settings.reset_assist") forState:UIControlStateNormal];
}

- (void)setupGestures {
    UITapGestureRecognizer *singleTap = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handleViewportSingleTap:)];
    singleTap.numberOfTapsRequired = 1;

    UITapGestureRecognizer *doubleTap = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handleViewportDoubleTap:)];
    doubleTap.numberOfTapsRequired = 2;
    [singleTap requireGestureRecognizerToFail:doubleTap];

    UIPinchGestureRecognizer *pinch = [[UIPinchGestureRecognizer alloc] initWithTarget:self action:@selector(handleViewportPinch:)];
    UIPanGestureRecognizer *pan = [[UIPanGestureRecognizer alloc] initWithTarget:self action:@selector(handleViewportPan:)];
    pan.maximumNumberOfTouches = 1;
    pan.delegate = self;

    UILongPressGestureRecognizer *touchAF = [[UILongPressGestureRecognizer alloc] initWithTarget:self action:@selector(handleViewportLongPressAF:)];
    touchAF.minimumPressDuration = 0.45;

    [_viewportView addGestureRecognizer:singleTap];
    [_viewportView addGestureRecognizer:doubleTap];
    [_viewportView addGestureRecognizer:pinch];
    [_viewportView addGestureRecognizer:pan];
    [_viewportView addGestureRecognizer:touchAF];
}

#pragma mark - 4:3 (1112x834pt) Zero-Occlusion Layout

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGFloat W = self.view.bounds.size.width;
    CGFloat H = self.view.bounds.size.height;

    _topBarView.frame = CGRectMake(0, 0, W, kCMTopBarTotalHeight);
    _parameterWheelView.frame = CGRectMake(0, kCMTopStatusHeight, W, kCMTopParamHeight + 34.0);
    _bottomToolbarView.frame = CGRectMake(0, H - kCMBottomBarTotalHeight, W, kCMBottomBarTotalHeight);

    CGFloat midY = kCMTopBarTotalHeight;
    CGFloat midH = H - kCMTopBarTotalHeight - kCMBottomBarTotalHeight; // 626pt on 1112x834

    // Right Control Rail (88pt wide when expanded)
    _rightControlRail.frame = CGRectMake(W - kCMRightRailWidth, midY, kCMRightRailWidth, midH);

    // 16:9 Zero-Occlusion Viewport Geometry
    CGRect vpFrame;
    if (_rightRailExpanded && !_cleanFeedActive) {
        // Shrink 16:9 smoothly to 1024x576 centered vertically so zero pixels are occluded
        CGFloat availW = W - kCMRightRailWidth;
        CGFloat vpW = availW;
        CGFloat vpH = floor(vpW * 9.0 / 16.0);
        if (vpH > midH) {
            vpH = midH;
            vpW = floor(vpH * 16.0 / 9.0);
        }
        vpFrame = CGRectMake(floor((availW - vpW) * 0.5), midY + floor((midH - vpH) * 0.5), vpW, vpH);
    } else {
        // Full-width 1112x626pt (2224x1252px @2x)
        CGFloat vpW = W;
        CGFloat vpH = floor(vpW * 9.0 / 16.0);
        if (fabs(vpH - midH) <= 2.0) vpH = midH; // Snap 625.5 -> 626pt even pixel alignment
        if (vpH > midH) {
            vpH = midH;
            vpW = floor(vpH * 16.0 / 9.0);
        }
        vpFrame = CGRectMake(floor((W - vpW) * 0.5), midY + floor((midH - vpH) * 0.5), vpW, vpH);
    }

    _viewportView.frame = vpFrame;
    _scopeOverlayView.frame = vpFrame;
    [_metalRenderer updateDrawableSize:vpFrame.size contentScale:[UIScreen mainScreen].scale];

    // Quick Settings Panel anchored top-right below status bar
    CGFloat qsW = 368.0, qsH = 418.0;
    _quickSettingsPanel.frame = CGRectMake(W - qsW - 14.0, kCMTopStatusHeight + 6.0, qsW, qsH);
    _qsTitleLabel.frame = CGRectMake(16, 14, qsW - 32, 20);
    _qsProfileLabel.frame = CGRectMake(16, 44, qsW - 32, 16);
    _qsProfileSegment.frame = CGRectMake(16, 64, qsW - 32, 30);
    _qsVolumeLabel.frame = CGRectMake(16, 104, qsW - 32, 16);
    _qsVolumeSlider.frame = CGRectMake(16, 122, qsW - 32, 28);
    _qsBrightnessLabel.frame = CGRectMake(16, 156, qsW - 32, 16);
    _qsBrightnessSlider.frame = CGRectMake(16, 174, qsW - 32, 28);
    _qsSafetyLabel.frame = CGRectMake(16, 216, qsW - 84, 24);
    _qsSafetySwitch.frame = CGRectMake(qsW - 66, 212, 51, 31);
    _qsAutoConnLabel.frame = CGRectMake(16, 258, qsW - 84, 24);
    _qsAutoConnSwitch.frame = CGRectMake(qsW - 66, 254, 51, 31);
    _qsLangLabel.frame = CGRectMake(16, 302, 110, 24);
    _qsLangSegment.frame = CGRectMake(qsW - 196, 298, 180, 30);
    _qsDiagButton.frame = CGRectMake(16, 354, (qsW - 42) * 0.56, 40);
    _qsResetAssistButton.frame = CGRectMake(CGRectGetMaxX(_qsDiagButton.frame) + 10, 354, (qsW - 42) * 0.44, 40);

    _toastBannerLabel.frame = CGRectMake((W - 460.0) * 0.5, kCMTopBarTotalHeight + 12.0, 460.0, 34.0);
    _connectionSheetView.frame = self.view.bounds;
}

#pragma mark - Public Feed & State Methods

- (void)pushVideoPixelBuffer:(CVPixelBufferRef)pixelBuffer {
    [_metalRenderer renderPixelBuffer:pixelBuffer];
}

- (void)pushYUV420PPlaneY:(const uint8_t *)y
                  strideY:(int)sy
                   planeU:(const uint8_t *)u
                  strideU:(int)su
                   planeV:(const uint8_t *)v
                  strideV:(int)sv
                    width:(int)w
                   height:(int)h {
    [_metalRenderer pushYUV420PPlaneY:y strideY:sy planeU:u strideU:su planeV:v strideV:sv width:w height:h];
}

- (void)updateWithCameraState:(CMCameraState *)state
                 sessionState:(CMSessionState)sessionState
                 networkRTTMs:(NSInteger)rttMs
                  bitrateMbps:(double)bitrateMbps
                  receivedFPS:(double)fps
             reconnectAttempt:(NSInteger)attempt {
    if (!state) return;
    _lastCameraState = state;

    CMCameraHUDTelemetry *t = [[CMCameraHUDTelemetry alloc] init];
    switch (sessionState) {
        case CMSessionStateConnected:
        case CMSessionStatePreviewing:
            t.connectionStatus = CMConnectionStatusConnected;
            break;
        case CMSessionStateConnecting:
        case CMSessionStateAuthenticating:
        case CMSessionStateNegotiating:
            t.connectionStatus = CMConnectionStatusConnecting;
            break;
        case CMSessionStateReconnecting:
            t.connectionStatus = CMConnectionStatusReconnecting;
            break;
        default:
            t.connectionStatus = CMConnectionStatusDisconnected;
            break;
    }

    NSString *name = state.deviceName.length ? state.deviceName : (state.modelName.length ? state.modelName : @"iPhone");
    if (state.slateName.length > 0) {
        t.deviceName = [NSString stringWithFormat:@"%@ · %@", state.slateName, name];
    } else {
        t.deviceName = name;
    }
    t.reconnectAttempt = attempt;
    t.batteryPercent = state.batteryPercentInt;

    // Storage: free GB + formatted runtime
    double freeGB = (double)state.storageFreeBytes / (1024.0 * 1024.0 * 1024.0);
    NSString *remTime = [state formattedRemainingStorage];
    if (state.storageFreeBytes > 0 && remTime.length > 0) {
        t.storageText = [NSString stringWithFormat:@"%.0fGB · %@", freeGB, remTime];
    } else if (state.storageFreeBytes > 0) {
        t.storageText = [NSString stringWithFormat:@"%.0fGB", freeGB];
    } else {
        t.storageText = remTime.length ? remTime : @"-- GB";
    }

    t.networkRTTMs = rttMs;
    t.bitrateMbps = bitrateMbps;
    t.receivedFPS = fps;

    // Frame rate & resolution (use CMCameraState formattedShootingFrameRate for exact 23.976/29.97/59.94)
    double camFPS = state.frameRate;
    if (camFPS > 0.1) {
        _cachedFPS = camFPS;
        t.fpsText = state.formattedShootingFrameRate.length
            ? state.formattedShootingFrameRate
            : [NSString stringWithFormat:@"%.2f", camFPS];
    } else {
        t.fpsText = @"--";
    }

    // Shutter
    _cachedShutterAuto = state.shutterAuto;
    if (state.shutterIsAngle && state.shutterAngle > 0.1f) {
        _cachedShutterAngle = state.shutterAngle;
    } else if (state.shutterSpeedDen > 0 && camFPS > 0.1) {
        _cachedShutterAngle = (camFPS / (double)state.shutterSpeedDen) * 360.0;
    }
    t.shutterText = [state formattedShutter];

    // Lens & zoom (100% dynamic single source of truth from CMCameraState)
    _availableLenses = [state.availableLenses copy] ?: @[];
    CMCameraLens *activeLens = state.activeLens;
    float realZoom = (state.zoomFactor > 0.1f) ? state.zoomFactor : 1.0f;
    if (activeLens) {
        if (activeLens.isFront) {
            t.lensText = [NSString stringWithFormat:@"%@ %.1fx", CML(@"lens.front"), realZoom];
        } else if (activeLens.equivalentFocalLengthMm > 0) {
            t.lensText = [NSString stringWithFormat:@"%umm %.1fx", activeLens.equivalentFocalLengthMm, realZoom];
        } else {
            t.lensText = [NSString stringWithFormat:@"%@ %.1fx", activeLens.displayLabel, realZoom];
        }
    } else if (state.aperture > 0.1f) {
        t.lensText = [NSString stringWithFormat:@"%.1fx f/%.1f", realZoom, state.aperture];
    } else {
        t.lensText = [NSString stringWithFormat:@"%.1fx", realZoom];
    }

    // ISO & WB
    _cachedISOAuto = state.isoAuto;
    if (state.iso > 0) _cachedISO = state.iso;
    t.isoText = state.isoAuto
        ? (state.iso > 0 ? [NSString stringWithFormat:@"A %u", state.iso] : @"AUTO")
        : [NSString stringWithFormat:@"%u", state.iso];

    _cachedWBAuto = state.whiteBalanceAuto;
    if (state.whiteBalanceKelvin > 0) _cachedWBKelvin = state.whiteBalanceKelvin;
    t.wbText = state.whiteBalanceAuto
        ? (state.whiteBalanceKelvin > 0 ? [NSString stringWithFormat:@"A %uK", state.whiteBalanceKelvin] : @"AUTO")
        : [NSString stringWithFormat:@"%uK", state.whiteBalanceKelvin];
    t.tintText = (state.tint > 0)
        ? [NSString stringWithFormat:@"+%d", state.tint]
        : [NSString stringWithFormat:@"%d", state.tint];

    // Timecode & recording format subtitle
    t.isRecording = state.isRecording;
    t.timecodeText = [state formattedTimecode];
    NSString *resTag = (state.videoWidth >= 3800 || state.videoHeight >= 3800) ? @"4K" :
                       ((state.videoWidth >= 1900 || state.videoHeight >= 1900) ? @"1080p" : @"HD");
    t.formatSubtitle = [NSString stringWithFormat:@"%@ · %@ %@",
                        state.isRecording ? @"REC" : @"STBY",
                        resTag,
                        t.fpsText];

    t.codecBadgeText = @"HEVC";
    t.colorSpaceBadgeText = state.cameraLutName.length ? state.cameraLutName : (state.selectedLUT.length ? state.selectedLUT : @"Rec.709");
    _cameraLutActive = state.cameraLutEnabled;
    _cameraLutName = state.cameraLutName ?: state.selectedLUT;

    // Track connection state for idleTimerDisabled & transient GPU cleanup
    BOOL nowConnected = (sessionState == CMSessionStateConnected || sessionState == CMSessionStatePreviewing);
    if (_isConnectedToCamera != nowConnected) {
        _isConnectedToCamera = nowConnected;
        [self updateIdleTimerForConnectionState];
        if (!nowConnected && sessionState == CMSessionStateDisconnected) {
            [_metalRenderer releaseTransientResources];
        }
    }

    // Sync Right Control Rail & open Parameter Wheel (automatically ignores active drags)
    if (state.zoomFactor > 0.1f) {
        _cachedZoomFactor = state.zoomFactor;
    }
    [_rightControlRail syncWithCameraState:state];
    if (!_parameterWheelView.hidden && _parameterWheelView.activeSlot == CMTopParamSlotLens) {
        [_parameterWheelView syncLensStateFromCamera:state isLensLocked:_isLensLocked];
    }

    [self updateTelemetry:t];
}

- (void)setLensLocked:(BOOL)locked {
    _isLensLocked = locked;
    if (_lastCameraState && !_parameterWheelView.hidden && _parameterWheelView.activeSlot == CMTopParamSlotLens) {
        [_parameterWheelView syncLensStateFromCamera:_lastCameraState isLensLocked:_isLensLocked];
    }
}

- (void)syncProfileSegmentToProfile:(CMPreviewProfile)profile {
    if (profile == CMPreviewProfile1080p24) _qsProfileSegment.selectedSegmentIndex = 0;
    else if (profile == CMPreviewProfile1080p60) _qsProfileSegment.selectedSegmentIndex = 2;
    else _qsProfileSegment.selectedSegmentIndex = 1;
}

- (void)notifyDidBeginSwitchingPreviewProfile:(CMPreviewProfile)targetProfile {
    dispatch_async(dispatch_get_main_queue(), ^{
        [self->_scopeOverlayView setSwitchingPreviewFPS:YES];
        self->_qsProfileSegment.enabled = NO;
    });
}

- (void)notifyDidCompleteSwitchingPreviewProfile:(CMPreviewProfile)activeProfile
                                         success:(BOOL)success
                                          reason:(nullable NSString *)reason {
    dispatch_async(dispatch_get_main_queue(), ^{
        [self->_scopeOverlayView setSwitchingPreviewFPS:NO];
        self->_qsProfileSegment.enabled = YES;
        self->_preferredPreviewProfile = activeProfile;
        [self syncProfileSegmentToProfile:activeProfile];
        if (success) {
            [self savePersistedPreferences];
        } else {
            NSString *msg = [NSString stringWithFormat:CML(@"toast.preview_switch_failed"), reason.length ? reason : @"--"];
            [self showNonBlockingToast:msg isError:YES];
        }
    });
}

- (void)updateTelemetry:(CMCameraHUDTelemetry *)telemetry {
    if (!telemetry) return;
    _currentTelemetry = telemetry;
    [_topBarView updateWithTelemetry:telemetry];

    _bottomToolbarView.isRecording = telemetry.isRecording;
    _rightControlRail.isRecording = telemetry.isRecording;

    BOOL needRenderSync = (_renderConfig.isRecording != telemetry.isRecording) ||
                          (_renderConfig.isSignalLost != (telemetry.connectionStatus == CMConnectionStatusReconnecting));
    _renderConfig.isRecording = telemetry.isRecording;
    _renderConfig.isSignalLost = (telemetry.connectionStatus == CMConnectionStatusReconnecting);
    if (needRenderSync) {
        [self syncAllViewsWithRenderConfig];
    }
}

- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB {
    [_bottomToolbarView updateAudioLevelLeftDB:leftDB rightDB:rightDB peakLeftDB:peakLeftDB peakRightDB:peakRightDB];
}

- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras {
    [_connectionSheetView updateDiscoveredCameras:cameras];
}

- (void)presentConnectionSheet {
    _connectionSheetView.hidden = NO;
    _connectionSheetView.alpha = 0.0;
    [UIView animateWithDuration:0.18 animations:^{
        self->_connectionSheetView.alpha = 1.0;
    }];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidRequestRefreshDiscovery:)]) {
        [self.controlDelegate monitorViewControllerDidRequestRefreshDiscovery:self];
    }
}

- (void)dismissConnectionSheet {
    [_connectionSheetView dismissPINPrompt];
    [UIView animateWithDuration:0.16 animations:^{
        self->_connectionSheetView.alpha = 0.0;
    } completion:^(BOOL finished) {
        self->_connectionSheetView.hidden = YES;
    }];
}

- (void)promptForPINOnHost:(NSString *)host port:(uint16_t)port deviceName:(NSString *)deviceName errorMessage:(NSString *)errorMsg {
    _connectionSheetView.hidden = NO;
    _connectionSheetView.alpha = 1.0;
    [_connectionSheetView presentPINPromptForHost:host port:port deviceName:deviceName errorMessage:errorMsg];
}

- (void)notifyPINAuthFailed:(NSString *)message {
    [_connectionSheetView notifyPINAuthFailedWithMessage:message];
}

- (void)notifyConnectionFailedWithReason:(NSString *)reason
                                    host:(NSString *)host
                                    port:(uint16_t)port
                              deviceName:(NSString *)deviceName {
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelError
                                       category:@"CONN"
                                        message:[NSString stringWithFormat:@"Connect failed (%@:%u): %@", host ?: @"", (unsigned)port, reason ?: @""]];
    [_connectionSheetView showConnectionError:reason forHost:host port:port deviceName:deviceName];
    [self showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.conn_failed"), reason ?: @"--"] isError:YES];
}

- (void)notifyParameterWriteFailedWithReason:(NSString *)reason
                                 revertState:(CMCameraState *)trueState {
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn
                                       category:@"CTRL"
                                        message:[NSString stringWithFormat:@"Param write failed: %@", reason ?: @""]];
    [self showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.param_write_failed"), reason ?: @"--"] isError:YES];
    if (trueState) {
        [self updateWithCameraState:trueState
                       sessionState:CMSessionStatePreviewing
                       networkRTTMs:_currentTelemetry.networkRTTMs
                        bitrateMbps:_currentTelemetry.bitrateMbps
                        receivedFPS:_currentTelemetry.receivedFPS
                   reconnectAttempt:0];
    }
}

- (void)showNonBlockingToast:(NSString *)message isError:(BOOL)isError {
    if (message.length == 0) return;
    dispatch_async(dispatch_get_main_queue(), ^{
        self->_toastBannerLabel.text = message;
        self->_toastBannerLabel.backgroundColor = isError ? [CMTheme recordRedColor] : [CMTheme paramAmberColor];
        self->_toastBannerLabel.textColor = isError ? [CMTheme textPrimaryColor] : [CMTheme canvasBlackColor];
        self->_toastBannerLabel.hidden = NO;
        self->_toastBannerLabel.alpha = 1.0;
        [NSObject cancelPreviousPerformRequestsWithTarget:self selector:@selector(hideToastBanner) object:nil];
        [self performSelector:@selector(hideToastBanner) withObject:nil afterDelay:2.4];
    });
}

- (void)hideToastBanner {
    [UIView animateWithDuration:0.22 animations:^{
        self->_toastBannerLabel.alpha = 0.0;
    } completion:^(BOOL finished) {
        if (self->_toastBannerLabel.alpha < 0.05) {
            self->_toastBannerLabel.hidden = YES;
        }
    }];
}

- (void)updateDiagnosticSnapshot:(CMDiagnosticSnapshot *)snapshot {
    if (!snapshot) return;
    if (snapshot.metalRenderAvgMs <= 0.001) {
        snapshot.metalRenderAvgMs = _metalRenderer.averageRenderDurationMs;
    }
    [[CMDiagnosticLogger sharedLogger] updateSnapshot:snapshot];
}

- (BOOL)attemptAutoConnectLastCameraIfEnabled {
    if (!_autoConnectEnabled) return NO;
    NSString *host = [CMConnectionSheetView lastConnectedCameraHost];
    if (host.length == 0) return NO;
    uint16_t port = [CMConnectionSheetView lastConnectedCameraPort];
    NSString *name = [CMConnectionSheetView lastConnectedCameraName];
    NSString *pin = [CMConnectionSheetView savedPINForHost:host];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.controlDelegate monitorViewController:self
                              didRequestConnectHost:host
                                               port:port
                                         deviceName:name
                                                pin:pin];
        return YES;
    }
    return NO;
}

- (BOOL)loadLUTAtPath:(NSString *)filePath error:(NSError * _Nullable __autoreleasing *)error {
    BOOL ok = [_metalRenderer loadCubeLUTAtPath:filePath error:error];
    if (ok) {
        _renderConfig.lutEnabled = YES;
        [self syncAllViewsWithRenderConfig];
    }
    return ok;
}

#pragma mark - Render Config Sync

- (void)syncAllViewsWithRenderConfig {
    _metalRenderer.config = _renderConfig;
    [_bottomToolbarView syncWithRenderConfig:_renderConfig];
    [_scopeOverlayView applyRenderConfig:_renderConfig];
}

#pragma mark - Viewport Gestures (Clean Feed, 1:1 Focus Zoom, Pinch/Pan)

- (void)handleViewportSingleTap:(UITapGestureRecognizer *)gr {
    if (!_quickSettingsPanel.hidden) {
        _quickSettingsPanel.hidden = YES;
        return;
    }
    if (!_parameterWheelView.hidden) {
        [self dismissParameterWheel];
        return;
    }
    if (!_toolMiniConfigBar.hidden) {
        _toolMiniConfigBar.hidden = YES;
        return;
    }
    [self toggleCleanFeed];
}

- (void)handleViewportDoubleTap:(UITapGestureRecognizer *)gr {
    if (_renderConfig.zoomScale > 1.05f) {
        _renderConfig.zoomScale = 1.0f;
        _renderConfig.panOffset = CGPointZero;
    } else {
        CGPoint loc = [gr locationInView:_viewportView];
        CGFloat nx = (loc.x / MAX(1.0, _viewportView.bounds.size.width)) - 0.5;
        CGFloat ny = (loc.y / MAX(1.0, _viewportView.bounds.size.height)) - 0.5;
        _renderConfig.zoomScale = 2.0f;
        _renderConfig.panOffset = [self clampedPanOffset:CGPointMake(nx * 0.5, ny * 0.5) forZoom:2.0f];
    }
    [self syncAllViewsWithRenderConfig];
}

- (void)handleViewportPinch:(UIPinchGestureRecognizer *)gr {
    if (gr.state == UIGestureRecognizerStateBegan) {
        _pinchStartScale = _renderConfig.zoomScale;
        [_metalRenderer setInteractiveHighRefreshEnabled:YES];
    } else if (gr.state == UIGestureRecognizerStateChanged) {
        float next = fmaxf(1.0f, fminf(4.0f, (float)(_pinchStartScale * gr.scale)));
        _renderConfig.zoomScale = next;
        _renderConfig.panOffset = [self clampedPanOffset:_renderConfig.panOffset forZoom:next];
        [self syncAllViewsWithRenderConfig];
    } else {
        [_metalRenderer setInteractiveHighRefreshEnabled:NO];
        if (_renderConfig.zoomScale < 1.08f) {
            _renderConfig.zoomScale = 1.0f;
            _renderConfig.panOffset = CGPointZero;
            [self syncAllViewsWithRenderConfig];
        }
    }
}

- (void)handleViewportPan:(UIPanGestureRecognizer *)gr {
    if (_renderConfig.zoomScale <= 1.05f) return;
    if (gr.state == UIGestureRecognizerStateBegan) {
        [_metalRenderer setInteractiveHighRefreshEnabled:YES];
    } else if (gr.state == UIGestureRecognizerStateChanged) {
        CGPoint tr = [gr translationInView:_viewportView];
        [gr setTranslation:CGPointZero inView:_viewportView];
        CGFloat dx = -(tr.x / MAX(1.0, _viewportView.bounds.size.width)) / _renderConfig.zoomScale;
        CGFloat dy = -(tr.y / MAX(1.0, _viewportView.bounds.size.height)) / _renderConfig.zoomScale;
        CGPoint next = CGPointMake(_renderConfig.panOffset.x + dx, _renderConfig.panOffset.y + dy);
        _renderConfig.panOffset = [self clampedPanOffset:next forZoom:_renderConfig.zoomScale];
        [self syncAllViewsWithRenderConfig];
    } else {
        [_metalRenderer setInteractiveHighRefreshEnabled:NO];
    }
}

- (void)handleViewportLongPressAF:(UILongPressGestureRecognizer *)gr {
    if (gr.state != UIGestureRecognizerStateBegan) return;
    CGPoint loc = [gr locationInView:_viewportView];
    CGFloat nx = MAX(0.0, MIN(1.0, loc.x / MAX(1.0, _viewportView.bounds.size.width)));
    CGFloat ny = MAX(0.0, MIN(1.0, loc.y / MAX(1.0, _viewportView.bounds.size.height)));

    _touchAFReticleView.center = loc;
    _touchAFReticleView.hidden = NO;
    _touchAFReticleView.alpha = 1.0;
    _touchAFReticleView.transform = CGAffineTransformMakeScale(1.25, 1.25);
    [UIView animateWithDuration:0.18 animations:^{
        self->_touchAFReticleView.transform = CGAffineTransformIdentity;
    } completion:^(BOOL finished) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1.2 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [UIView animateWithDuration:0.25 animations:^{
                self->_touchAFReticleView.alpha = 0.0;
            } completion:^(BOOL done) {
                self->_touchAFReticleView.hidden = YES;
            }];
        });
    }];

    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didTapFocusAtNormalizedPoint:)]) {
        [self.controlDelegate monitorViewController:self didTapFocusAtNormalizedPoint:CGPointMake(nx, ny)];
    }
}

- (BOOL)gestureRecognizerShouldBegin:(UIGestureRecognizer *)gestureRecognizer {
    if ([gestureRecognizer isKindOfClass:[UIPanGestureRecognizer class]]) {
        return (_renderConfig.zoomScale > 1.05f);
    }
    return YES;
}

- (CGPoint)clampedPanOffset:(CGPoint)offset forZoom:(float)zoom {
    CGFloat maxOff = MAX(0.0, 0.5 - (0.5 / MAX(1.0f, zoom)));
    return CGPointMake(MAX(-maxOff, MIN(maxOff, offset.x)),
                       MAX(-maxOff, MIN(maxOff, offset.y)));
}

- (void)toggleCleanFeed {
    _cleanFeedActive = !_cleanFeedActive;
    _toolMiniConfigBar.hidden = YES;
    _quickSettingsPanel.hidden = YES;
    [self dismissParameterWheel];
    [UIView animateWithDuration:0.20
                          delay:0.0
                        options:UIViewAnimationOptionCurveEaseOut
                     animations:^{
                         CGFloat targetAlpha = self->_cleanFeedActive ? 0.0 : 1.0;
                         self->_topBarView.alpha = targetAlpha;
                         self->_bottomToolbarView.alpha = targetAlpha;
                         self->_rightControlRail.alpha = targetAlpha;
                         [self.view setNeedsLayout];
                         [self.view layoutIfNeeded];
                     }
                     completion:nil];
}

#pragma mark - CMTopBarViewDelegate & CMParameterWheelViewDelegate

- (void)topBarView:(CMTopBarView *)topBar didSelectParamSlot:(CMTopParamSlot)slot {
    _toolMiniConfigBar.hidden = YES;
    if (!_parameterWheelView.hidden && _parameterWheelView.activeSlot == slot) {
        [self dismissParameterWheel];
        return;
    }
    double curVal = 0.0;
    BOOL isAuto = NO;
    switch (slot) {
        case CMTopParamSlotFPS:     curVal = _cachedFPS; break;
        case CMTopParamSlotShutter: curVal = _cachedShutterAngle; isAuto = _cachedShutterAuto; break;
        case CMTopParamSlotLens:    curVal = _cachedZoomFactor; break;
        case CMTopParamSlotISO:     curVal = _cachedISO; isAuto = _cachedISOAuto; break;
        case CMTopParamSlotWB:      curVal = _cachedWBKelvin; isAuto = _cachedWBAuto; break;
        default: break;
    }
    _topBarView.activeSlot = slot;
    if (slot == CMTopParamSlotFPS) {
        NSArray<CMShootingFrameRateOption *> *opts = (_lastCameraState && _lastCameraState.availableShootingFrameRates.count > 0)
            ? _lastCameraState.availableShootingFrameRates
            : @[
                [[CMShootingFrameRateOption alloc] initWithNum:24000 den:1001],
                [[CMShootingFrameRateOption alloc] initWithNum:24 den:1],
                [[CMShootingFrameRateOption alloc] initWithNum:25 den:1],
                [[CMShootingFrameRateOption alloc] initWithNum:30000 den:1001],
                [[CMShootingFrameRateOption alloc] initWithNum:30 den:1],
                [[CMShootingFrameRateOption alloc] initWithNum:50 den:1],
                [[CMShootingFrameRateOption alloc] initWithNum:60000 den:1001],
                [[CMShootingFrameRateOption alloc] initWithNum:60 den:1]
            ];
        [_parameterWheelView configureForDiscreteFPSWithOptions:opts
                                                     currentNum:(_lastCameraState ? _lastCameraState.fpsNum : 24)
                                                     currentDen:(_lastCameraState ? _lastCameraState.fpsDen : 1)
                                                    isRecording:(_lastCameraState ? _lastCameraState.isRecording : NO)];
    } else if (slot == CMTopParamSlotShutter) {
        CMShutterDisplayMode mode = _lastCameraState ? _lastCameraState.shutterDisplayMode : CMShutterDisplayModeAngle;
        uint32_t speedDen = (_lastCameraState && _lastCameraState.shutterSpeedDen > 0) ? _lastCameraState.shutterSpeedDen : 48;
        float angle = (_lastCameraState && _lastCameraState.shutterAngle > 0.1f) ? _lastCameraState.shutterAngle : (float)_cachedShutterAngle;
        [_parameterWheelView configureForShutterWithMode:mode
                                                speedDen:speedDen
                                                   angle:angle
                                                  isAuto:isAuto
                                      availableSpeedDens:(_lastCameraState ? _lastCameraState.availableShutterSpeedDens : @[])
                                         availableAngles:(_lastCameraState ? _lastCameraState.availableShutterAngles : @[])];
    } else if (slot == CMTopParamSlotLens && _lastCameraState && _lastCameraState.availableLenses.count > 0) {
        NSArray<NSNumber *> *stops = _lastCameraState.isFrontCameraActive
            ? @[@1.0]
            : (_lastCameraState.rearOpticalZoomStops ?: @[@0.5, @1.0]);
        [_parameterWheelView configureForLensPickerWithLenses:_lastCameraState.availableLenses
                                               activeCameraId:_lastCameraState.activeCameraId
                                                 isLensLocked:_isLensLocked
                                                   zoomFactor:(_lastCameraState.zoomFactor > 0.1f ? _lastCameraState.zoomFactor : (float)_cachedZoomFactor)
                                                      zoomMin:_lastCameraState.currentZoomMin
                                                      zoomMax:_lastCameraState.currentZoomMax
                                                 opticalStops:stops];
    } else {
        [_parameterWheelView configureForSlot:slot currentValue:curVal isAuto:isAuto];
    }
    _parameterWheelView.hidden = NO;
}

- (void)topBarViewDidTapConnectionOrSettings:(CMTopBarView *)topBar {
    _quickSettingsPanel.hidden = YES;
    [self presentConnectionSheet];
}

- (void)topBarViewDidTapSettings:(CMTopBarView *)topBar {
    _toolMiniConfigBar.hidden = YES;
    [self dismissParameterWheel];
    _qsBrightnessSlider.value = (float)[UIScreen mainScreen].brightness;
    [self reloadQuickSettingsStrings];
    _quickSettingsPanel.hidden = !_quickSettingsPanel.hidden;
}

#pragma mark - Quick Settings Actions

- (void)handleProfileSegmentChanged:(UISegmentedControl *)seg {
    CMPreviewProfile profile = CMPreviewProfile1080p30;
    if (seg.selectedSegmentIndex == 0) profile = CMPreviewProfile1080p24;
    else if (seg.selectedSegmentIndex == 2) profile = CMPreviewProfile1080p60;
    // Do NOT persist yet when connected — wait for notifyDidCompleteSwitchingPreviewProfile:success:YES
    if (!_isConnectedToCamera) {
        _preferredPreviewProfile = profile;
        [self savePersistedPreferences];
    }
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectPreviewProfile:)]) {
        [self.controlDelegate monitorViewController:self didSelectPreviewProfile:profile];
    }
}

- (void)handleVolumeSliderChanged:(UISlider *)slider {
    _monitorVolume = slider.value;
    _qsVolumeLabel.text = [NSString stringWithFormat:@"%@: %d%%", CML(@"settings.monitor_volume"), (int)roundf(_monitorVolume * 100.0f)];
    [self savePersistedPreferences];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeMonitorVolume:)]) {
        [self.controlDelegate monitorViewController:self didChangeMonitorVolume:_monitorVolume];
    }
}

- (void)handleBrightnessSliderChanged:(UISlider *)slider {
    [UIScreen mainScreen].brightness = (CGFloat)slider.value;
    _qsBrightnessLabel.text = [NSString stringWithFormat:@"%@: %d%%", CML(@"settings.screen_brightness"), (int)roundf(slider.value * 100.0f)];
}

- (void)handleSafetySwitchChanged:(UISwitch *)sw {
    _recordSafetyLockEnabled = sw.on;
    _bottomToolbarView.recordSafetyLockEnabled = sw.on;
    _rightControlRail.recordSafetyLockEnabled = sw.on;
    [self savePersistedPreferences];
}

- (void)handleAutoConnSwitchChanged:(UISwitch *)sw {
    _autoConnectEnabled = sw.on;
    [self savePersistedPreferences];
}

- (void)handleLanguageSegmentChanged:(UISegmentedControl *)seg {
    CMAppLanguage lang = (seg.selectedSegmentIndex == 1) ? CMAppLanguageEnglish : CMAppLanguageSimplifiedChinese;
    [CMLocalization setCurrentLanguage:lang];
}

- (void)handleOpenDiagnosticsTap {
    _quickSettingsPanel.hidden = YES;
    [[CMDiagnosticLogger sharedLogger] recordMetalRenderAvgMs:_metalRenderer.averageRenderDurationMs];
    CMDiagnosticsViewController *diagVC = [[CMDiagnosticsViewController alloc] init];
    diagVC.modalPresentationStyle = UIModalPresentationFullScreen;
    [self presentViewController:diagVC animated:YES completion:nil];
}

- (void)handleResetAssistTap {
    BOOL rec = _renderConfig.isRecording;
    BOOL lost = _renderConfig.isSignalLost;
    _renderConfig = CMRenderConfigDefault();
    _renderConfig.isRecording = rec;
    _renderConfig.isSignalLost = lost;
    [self savePersistedPreferences];
    [self syncAllViewsWithRenderConfig];
    _quickSettingsPanel.hidden = YES;
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectSlot:(CMTopParamSlot)slot value:(double)value displayLabel:(NSString *)label {
    switch (slot) {
        case CMTopParamSlotFPS:     _cachedFPS = value; _currentTelemetry.fpsText = label; break;
        case CMTopParamSlotShutter: _cachedShutterAngle = value; _currentTelemetry.shutterText = label; break;
        case CMTopParamSlotLens:    _cachedZoomFactor = value; _rightControlRail.currentZoomFactor = (float)value; break;
        case CMTopParamSlotISO:     _cachedISO = value; _currentTelemetry.isoText = label; break;
        case CMTopParamSlotWB:      _cachedWBKelvin = value; _currentTelemetry.wbText = label; break;
        default: break;
    }
    [_topBarView updateWithTelemetry:_currentTelemetry];
    if (slot == CMTopParamSlotLens) {
        // Continuous zoom only — never guess physical lens or touch front camera!
        if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
            [self.controlDelegate monitorViewController:self didSelectZoomFactor:(float)value];
        }
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeCameraParam:value:)]) {
        [self.controlDelegate monitorViewController:self didChangeCameraParam:slot value:value];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens {
    if (cameraId.length == 0) return;
    _isLensLocked = lockLens;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectPhysicalLensCameraId:lockLens:)]) {
        [self.controlDelegate monitorViewController:self didSelectPhysicalLensCameraId:cameraId lockLens:lockLens];
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectLensCameraId:)]) {
        [self.controlDelegate monitorViewController:self didSelectLensCameraId:cameraId];
    }
}

- (void)parameterWheelDidEnableAutoLensSwitching:(CMParameterWheelView *)wheel {
    _isLensLocked = NO;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidEnableAutoLensSwitching:)]) {
        [self.controlDelegate monitorViewControllerDidEnableAutoLensSwitching:self];
    }
}

- (void)parameterWheelDidBeginZoomInteraction:(CMParameterWheelView *)wheel {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidBeginZoomInteraction:)]) {
        [self.controlDelegate monitorViewControllerDidBeginZoomInteraction:self];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didUpdateTargetGlobalZoom:(float)globalZoom {
    _cachedZoomFactor = globalZoom;
    [_rightControlRail mirrorLiveZoomFromPeer:globalZoom];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didUpdateTargetGlobalZoom:)]) {
        [self.controlDelegate monitorViewController:self didUpdateTargetGlobalZoom:globalZoom];
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
        [self.controlDelegate monitorViewController:self didSelectZoomFactor:globalZoom];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didEndZoomInteractionWithFinalZoom:(float)globalZoom {
    _cachedZoomFactor = globalZoom;
    [_rightControlRail mirrorLiveZoomFromPeer:globalZoom];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didEndZoomInteractionWithFinalZoom:)]) {
        [self.controlDelegate monitorViewController:self didEndZoomInteractionWithFinalZoom:globalZoom];
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
        [self.controlDelegate monitorViewController:self didSelectZoomFactor:globalZoom];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShootingFPSNum:(uint32_t)num den:(uint32_t)den {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectShootingFPSNum:den:)]) {
        [self.controlDelegate monitorViewController:self didSelectShootingFPSNum:num den:den];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didChangeShutterDisplayMode:(CMShutterDisplayMode)mode {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeShutterDisplayMode:)]) {
        [self.controlDelegate monitorViewController:self didChangeShutterDisplayMode:mode];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterSpeedDen:(uint32_t)den {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectShutterSpeedDen:)]) {
        [self.controlDelegate monitorViewController:self didSelectShutterSpeedDen:den];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterAngle:(float)angleDegrees {
    _cachedShutterAngle = angleDegrees;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectShutterAngle:)]) {
        [self.controlDelegate monitorViewController:self didSelectShutterAngle:angleDegrees];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didToggleAuto:(BOOL)isAuto forSlot:(CMTopParamSlot)slot {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didToggleAutoForParam:isAuto:)]) {
        [self.controlDelegate monitorViewController:self didToggleAutoForParam:slot isAuto:isAuto];
    }
}

- (void)parameterWheelDidDismiss:(CMParameterWheelView *)wheel {
    [self dismissParameterWheel];
}

- (void)dismissParameterWheel {
    _parameterWheelView.hidden = YES;
    _topBarView.activeSlot = CMTopParamSlotNone;
}

#pragma mark - CMBottomToolbarViewDelegate

- (void)bottomToolbar:(CMBottomToolbarView *)toolbar didTapTool:(CMMonitorToolType)tool anchorFrame:(CGRect)anchorFrame {
    _toolMiniConfigBar.hidden = YES;
    switch (tool) {
        case CMMonitorToolPeaking:
            _renderConfig.peakingEnabled = !_renderConfig.peakingEnabled;
            break;
        case CMMonitorToolZebra:
            _renderConfig.zebraEnabled = !_renderConfig.zebraEnabled;
            break;
        case CMMonitorToolFalseColor:
            _renderConfig.falseColorEnabled = !_renderConfig.falseColorEnabled;
            break;
        case CMMonitorToolHistogram:
            _renderConfig.scopeMode = (_renderConfig.scopeMode == CMScopeModeHistogramLuma ||
                                       _renderConfig.scopeMode == CMScopeModeHistogramRGB)
                ? CMScopeModeOff : CMScopeModeHistogramLuma;
            break;
        case CMMonitorToolWaveform:
            _renderConfig.scopeMode = (_renderConfig.scopeMode == CMScopeModeWaveformLuma)
                ? CMScopeModeOff : CMScopeModeWaveformLuma;
            break;
        case CMMonitorToolFrameGuide:
            if (_renderConfig.frameGuideAspect == CMFrameGuideAspectNone && !_renderConfig.ruleOfThirdsEnabled) {
                _renderConfig.frameGuideAspect = CMFrameGuideAspect239;
                _renderConfig.ruleOfThirdsEnabled = YES;
            } else {
                _renderConfig.frameGuideAspect = CMFrameGuideAspectNone;
                _renderConfig.ruleOfThirdsEnabled = NO;
                _renderConfig.centerCrossEnabled = NO;
                _renderConfig.safeAreaEnabled = NO;
            }
            break;
        case CMMonitorToolLUT:
            if (!_renderConfig.lutEnabled) {
                if (!_metalRenderer.loadedLUTName) {
                    [self showNonBlockingToast:CML(@"toast.lut_not_loaded") isError:NO];
                    return;
                }
                if (_cameraLutActive) {
                    [self showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.double_lut_warn"), _cameraLutName ?: @"Camera"] isError:NO];
                }
            }
            _renderConfig.lutEnabled = !_renderConfig.lutEnabled;
            break;
        case CMMonitorToolTransform:
            _renderConfig.mirrorHorizontal = !_renderConfig.mirrorHorizontal;
            break;
    }
    [self savePersistedPreferences];
    [self syncAllViewsWithRenderConfig];
}

- (void)bottomToolbar:(CMBottomToolbarView *)toolbar didLongPressTool:(CMMonitorToolType)tool anchorFrame:(CGRect)anchorFrame {
    _activeMiniConfigTool = tool;
    __weak typeof(self) weakSelf = self;
    CGFloat barW = 290.0;

    switch (tool) {
        case CMMonitorToolPeaking: {
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.peaking_title")
                                           options:@[CML(@"tool.cfg.color_red"), CML(@"tool.cfg.color_green"), CML(@"tool.cfg.color_blue"), CML(@"tool.cfg.color_white"), CML(@"tool.cfg.peaking_mono")]
                                     selectedIndex:_renderConfig.peakingMonoBackground ? 4 : (NSInteger)_renderConfig.peakingColor];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.peakingEnabled = YES;
                if (idx == 4) {
                    s->_renderConfig.peakingMonoBackground = !s->_renderConfig.peakingMonoBackground;
                } else {
                    s->_renderConfig.peakingColor = (CMPeakingColor)idx;
                }
                s->_toolMiniConfigBar.hidden = YES;
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolZebra: {
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.zebra_title")
                                           options:@[@"70%", @"85%", @"95%", @"100%"]
                                     selectedIndex:2];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                const float vals[4] = {0.70f, 0.85f, 0.95f, 0.99f};
                s->_renderConfig.zebraEnabled = YES;
                s->_renderConfig.zebraHighThreshold = vals[idx];
                s->_toolMiniConfigBar.hidden = YES;
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolHistogram: {
            barW = 220.0;
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.hist_title")
                                           options:@[CML(@"tool.cfg.hist_luma"), CML(@"tool.cfg.hist_rgb")]
                                     selectedIndex:(_renderConfig.scopeMode == CMScopeModeHistogramRGB) ? 1 : 0];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.scopeMode = (idx == 1) ? CMScopeModeHistogramRGB : CMScopeModeHistogramLuma;
                s->_toolMiniConfigBar.hidden = YES;
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolFrameGuide: {
            barW = 320.0;
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.frame_title")
                                           options:@[CML(@"tool.cfg.off"), @"2.39:1", @"2.00:1", @"1.85:1", @"9:16"]
                                     selectedIndex:(NSInteger)_renderConfig.frameGuideAspect];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.frameGuideAspect = (CMFrameGuideAspect)idx;
                s->_toolMiniConfigBar.hidden = YES;
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolTransform: {
            barW = 320.0;
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.transform_title")
                                           options:@[CML(@"tool.cfg.mirror"), CML(@"tool.cfg.flip"), CML(@"tool.cfg.rot180"), CML(@"tool.cfg.reset")]
                                     selectedIndex:-1];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                if (idx == 0) s->_renderConfig.mirrorHorizontal = !s->_renderConfig.mirrorHorizontal;
                else if (idx == 1) s->_renderConfig.flipVertical = !s->_renderConfig.flipVertical;
                else if (idx == 2) s->_renderConfig.rotation = (s->_renderConfig.rotation == CMVideoRotation180) ? CMVideoRotation0 : CMVideoRotation180;
                else {
                    s->_renderConfig.mirrorHorizontal = NO;
                    s->_renderConfig.flipVertical = NO;
                    s->_renderConfig.rotation = CMVideoRotation0;
                    s->_renderConfig.zoomScale = 1.0f;
                    s->_renderConfig.panOffset = CGPointZero;
                }
                s->_toolMiniConfigBar.hidden = YES;
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolLUT: {
            NSArray<NSString *> *cubePaths = [self discoverLocalCubeLUTPaths];
            if (cubePaths.count == 0) {
                [self showNonBlockingToast:CML(@"toast.lut_folder_hint") isError:NO];
                return;
            }
            NSMutableArray<NSString *> *opts = [NSMutableArray arrayWithObject:CML(@"tool.cfg.lut_none")];
            NSUInteger maxItems = MIN((NSUInteger)4, cubePaths.count);
            NSInteger selIdx = 0;
            for (NSUInteger i = 0; i < maxItems; i++) {
                NSString *name = [[cubePaths[i] lastPathComponent] stringByDeletingPathExtension];
                [opts addObject:name];
                if (_renderConfig.lutEnabled && _metalRenderer.loadedLUTName && [name isEqualToString:_metalRenderer.loadedLUTName]) {
                    selIdx = (NSInteger)(i + 1);
                }
            }
            barW = MIN(420.0, MAX(260.0, opts.count * 84.0));
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.lut_title")
                                           options:opts
                                     selectedIndex:selIdx];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_toolMiniConfigBar.hidden = YES;
                if (idx == 0) {
                    s->_renderConfig.lutEnabled = NO;
                    [s syncAllViewsWithRenderConfig];
                } else if (idx - 1 < (NSInteger)cubePaths.count) {
                    if (s->_cameraLutActive) {
                        [s showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.double_lut_warn"), s->_cameraLutName ?: @"Camera"] isError:NO];
                    }
                    [s loadLUTAtPath:cubePaths[(NSUInteger)(idx - 1)] error:nil];
                }
            };
            break;
        }
        default:
            return;
    }

    CGFloat barH = 56.0;
    CGFloat x = MAX(12.0, MIN(self.view.bounds.size.width - barW - 12.0, CGRectGetMidX(anchorFrame) - barW * 0.5));
    CGFloat y = self.view.bounds.size.height - kCMBottomBarTotalHeight - barH - 6.0;
    _toolMiniConfigBar.frame = CGRectMake(x, y, barW, barH);
    _toolMiniConfigBar.hidden = NO;
}

- (void)bottomToolbarDidToggleAudioMute:(CMBottomToolbarView *)toolbar {
    _audioMuted = !_audioMuted;
    _bottomToolbarView.audioMuted = _audioMuted;
    [self savePersistedPreferences];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didToggleAudioMute:)]) {
        [self.controlDelegate monitorViewController:self didToggleAudioMute:_audioMuted];
    }
}

- (void)bottomToolbarDidTapCleanFeed:(CMBottomToolbarView *)toolbar {
    [self toggleCleanFeed];
}

- (void)bottomToolbarDidToggleRightRail:(CMBottomToolbarView *)toolbar {
    _rightRailExpanded = !_rightRailExpanded;
    _bottomToolbarView.rightRailExpanded = _rightRailExpanded;
    _rightControlRail.hidden = !_rightRailExpanded;
    [self savePersistedPreferences];
    [UIView animateWithDuration:0.20 animations:^{
        [self.view setNeedsLayout];
        [self.view layoutIfNeeded];
    }];
}

- (void)bottomToolbarDidTapRecord:(CMBottomToolbarView *)toolbar {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidToggleRecord:)]) {
        [self.controlDelegate monitorViewControllerDidToggleRecord:self];
    }
}

- (void)bottomToolbarDidRequireHoldToStopHint:(CMBottomToolbarView *)toolbar {
    [self showNonBlockingToast:CML(@"toast.rec_hold_hint") isError:NO];
}

#pragma mark - CMRightControlRailDelegate

- (void)rightControlRailDidTriggerRecord:(CMRightControlRail *)rail {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidToggleRecord:)]) {
        [self.controlDelegate monitorViewControllerDidToggleRecord:self];
    }
}

- (void)rightControlRailDidRequireHoldToStopHint:(CMRightControlRail *)rail {
    [self showNonBlockingToast:CML(@"toast.rec_hold_hint") isError:NO];
}

- (void)rightControlRailDidToggleFrontRearCamera:(CMRightControlRail *)rail {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidToggleFrontRearCamera:)]) {
        [self.controlDelegate monitorViewControllerDidToggleFrontRearCamera:self];
    }
}

- (void)rightControlRailDidBeginZoomInteraction:(CMRightControlRail *)rail {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidBeginZoomInteraction:)]) {
        [self.controlDelegate monitorViewControllerDidBeginZoomInteraction:self];
    }
}

- (void)rightControlRail:(CMRightControlRail *)rail didUpdateTargetGlobalZoom:(float)globalZoom {
    _cachedZoomFactor = globalZoom;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didUpdateTargetGlobalZoom:)]) {
        [self.controlDelegate monitorViewController:self didUpdateTargetGlobalZoom:globalZoom];
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
        [self.controlDelegate monitorViewController:self didSelectZoomFactor:globalZoom];
    }
}

- (void)rightControlRail:(CMRightControlRail *)rail didEndZoomInteractionWithFinalZoom:(float)globalZoom {
    _cachedZoomFactor = globalZoom;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didEndZoomInteractionWithFinalZoom:)]) {
        [self.controlDelegate monitorViewController:self didEndZoomInteractionWithFinalZoom:globalZoom];
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
        [self.controlDelegate monitorViewController:self didSelectZoomFactor:globalZoom];
    }
}

- (void)rightControlRail:(CMRightControlRail *)rail didJumpToGlobalZoom:(float)globalZoom {
    _cachedZoomFactor = globalZoom;
    _isLensLocked = NO;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didJumpToGlobalZoom:)]) {
        [self.controlDelegate monitorViewController:self didJumpToGlobalZoom:globalZoom];
    } else if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
        [self.controlDelegate monitorViewController:self didSelectZoomFactor:globalZoom];
    }
}

- (NSArray<NSString *> *)discoverLocalCubeLUTPaths {
    NSMutableArray<NSString *> *paths = [NSMutableArray array];
    NSFileManager *fm = [NSFileManager defaultManager];
    NSString *docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
    NSArray<NSString *> *dirs = @[
        [docs stringByAppendingPathComponent:@"LUTs"],
        docs ?: @"",
        [[NSBundle mainBundle] resourcePath] ?: @""
    ];
    for (NSString *dir in dirs) {
        if (dir.length == 0) continue;
        NSArray<NSString *> *items = [fm contentsOfDirectoryAtPath:dir error:nil];
        for (NSString *item in items) {
            if ([[item.pathExtension lowercaseString] isEqualToString:@"cube"]) {
                [paths addObject:[dir stringByAppendingPathComponent:item]];
            }
        }
    }
    return paths;
}

- (void)rightControlRail:(CMRightControlRail *)rail didChangeFocusNormalized:(float)focusValue {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeFocusNormalized:)]) {
        [self.controlDelegate monitorViewController:self didChangeFocusNormalized:focusValue];
    }
}

- (void)rightControlRail:(CMRightControlRail *)rail didToggleAutoFocus:(BOOL)autoFocus {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didToggleAutoFocus:)]) {
        [self.controlDelegate monitorViewController:self didToggleAutoFocus:autoFocus];
    }
}

- (void)rightControlRailDidTapCleanFeed:(CMRightControlRail *)rail {
    [self toggleCleanFeed];
}

- (void)rightControlRail:(CMRightControlRail *)rail didChangeInteractiveGestureActive:(BOOL)active {
    [_metalRenderer setInteractiveHighRefreshEnabled:active];
}

#pragma mark - CMConnectionSheetViewDelegate

- (void)connectionSheetDidRequestRefreshDiscovery:(CMConnectionSheetView *)sheet {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidRequestRefreshDiscovery:)]) {
        [self.controlDelegate monitorViewControllerDidRequestRefreshDiscovery:self];
    }
}

- (void)connectionSheet:(CMConnectionSheetView *)sheet
  didRequestConnectHost:(NSString *)host
                   port:(uint16_t)port
             deviceName:(NSString *)deviceName
                    pin:(NSString *)pin {
    [CMConnectionSheetView saveLastConnectedCameraHost:host port:port deviceName:deviceName];
    [_connectionSheetView clearConnectionError];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo
                                       category:@"CONN"
                                        message:[NSString stringWithFormat:@"Request connect %@:%u (%@)", host, (unsigned)port, deviceName ?: @""]];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didRequestConnectHost:port:deviceName:pin:)]) {
        [self.controlDelegate monitorViewController:self
                              didRequestConnectHost:host
                                               port:port
                                         deviceName:deviceName
                                                pin:pin];
    }
}

- (void)connectionSheetDidDismiss:(CMConnectionSheetView *)sheet {
    [self dismissConnectionSheet];
}

#pragma mark - CMMetalRendererScopeDelegate

- (void)metalRenderer:(CMMetalRenderer *)renderer didUpdateHistogramBins:(const uint32_t *)bins {
    [_scopeOverlayView updateHistogramBins:bins rgbMode:(_renderConfig.scopeMode == CMScopeModeHistogramRGB)];
}

- (void)metalRenderer:(CMMetalRenderer *)renderer didUpdateWaveformGrid:(const uint32_t *)grid {
    [_scopeOverlayView updateWaveformGrid:grid];
}

@end
