//
//  CMMonitorViewController.m
//  CineMonitor
//
//  v0.4.5 integration layer (I4):
//   P0-1  unified overlay coordinator (single active overlay, scrim, ESC, blank-tap dismiss)
//   P1-1  connection phases/steps, cancel, error banner, PIN close ordering
//   P1-3  monitor volume 0 + muted default, auto-unmute on volume > 0, QS mute + toast
//   P1-4  localization refresh across every panel
//   P1-5/P1-6/P1-7 inline parameter editor (wheel expands over the full top bar; viewport never relayouts)
//   P1-9  clean feed full-screen contain viewport + no aux layers + HUD non-interactive
//   P1-10/P1-11 guides short-tap rules, long-press guide/safe-area panel, scope videoSize
//   P1-13 zoom readback protection flag
//   P1-14 notifyParameterWriteFailedWithInfo toast + rollback without touching session state
//   P1-15 capability checks/version self-check log, local network hint, LUT import, prefs via CMPreferences
//   P2-1  real codec/backend telemetry
//   P2-3  audio levels provider wiring + reset
//   P2-4  camera extras panel entry/writes/read-only props
//

#import "CMMonitorViewController.h"
#import "../Protocol/CMBonjourDiscovery.h"
#import "CMTheme.h"
#import "CMWorkspaceLayout.h"
#import "../Render/CMUVTransform.h"
#import "CMLocalization.h"
#import "CMCompatibility.h"
#import "CMAnimation.h"
#import "CMPreferences.h"
#import "CMPinVault.h"
#import "CMBottomToolbarView.h"
#import "CMRightControlRail.h"
#import "CMCleanHoldGesture.h"
#import "CMThreeFingerDoubleTap.h"
#import "CMParameterWheelView.h"
#import "CMScopeOverlayView.h"
#import "CMGuideConfigPanel.h"
#import "CMCameraExtrasPanel.h"
#import "CMDiagnosticsViewController.h"
#import "../Render/CMMetalRenderer.h"
#import "../Render/CMCleanFeedConfig.h"
#import <objc/message.h>

#pragma mark - Shared Formatting Helpers

static NSString *CMColorSpaceTextForValue(int32_t colorSpace) {
    switch (colorSpace) {
        case 0: return @"Rec.709";
        case 1: return @"Rec.709"; // empirically determined SDR 3840x2160 (contract §3.2)
        case 2: return @"Rec.2020";
        case 3: return @"Rec.2020 HLG";
        case 4: return @"Rec.2020 PQ";
        default: return [NSString stringWithFormat:@"ColorSpace(%d)", colorSpace];
    }
}

static NSString *CMVideoProfileTextForCodec(CMRemoteVideoCodec codec) {
    switch (codec) {
        case CMRemoteVideoCodecH265Main: return @"Main";
        case CMRemoteVideoCodecH265Main10: return @"Main10";
        case CMRemoteVideoCodecH265Main422_10: return @"Main422-10";
        case CMRemoteVideoCodecH264: return @"";
        case CMRemoteVideoCodecUnspecified:
        default: return @"";
    }
}

static NSString *CMFormatParameterNumber(double v) {
    if (!isfinite(v)) return @"--";
    if (fabs(v - round(v)) < 0.001) return [NSString stringWithFormat:@"%.0f", round(v)];
    if (fabs(v * 10.0 - round(v * 10.0)) < 0.01) return [NSString stringWithFormat:@"%.1f", v];
    return [NSString stringWithFormat:@"%.2f", v];
}

static NSString *CMLocalizedParamName(NSString *paramKey) {
    if (paramKey.length == 0) return @"--";
    NSString *fullKey = [@"param." stringByAppendingString:paramKey];
    NSString *localized = CML(fullKey);
    if (localized.length > 0 && ![localized isEqualToString:fullKey]) return localized;
    return paramKey;
}

static NSInteger CMNearestIndexInArray(NSArray<NSNumber *> *values, double current) {
    NSInteger best = 0;
    double bestDiff = DBL_MAX;
    for (NSUInteger i = 0; i < values.count; i++) {
        double d = fabs(values[i].doubleValue - current);
        if (d < bestDiff) { bestDiff = d; best = (NSInteger)i; }
    }
    return best;
}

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

#pragma mark - Overlay Scrim (lets top bar controls receive taps while still dismissing on blank)

@interface CMOverlayScrimView : UIView
@property (nonatomic, weak, nullable) UIView *passthroughView;
@end

@implementation CMOverlayScrimView

- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event {
    UIView *pv = self.passthroughView;
    if (pv && !pv.hidden && pv.userInteractionEnabled && !self.hidden) {
        CGPoint p = [self convertPoint:point toView:pv];
        UIView *hit = [pv hitTest:p withEvent:event];
        // Taps on real controls inside the top bar (connect/settings/param slots) pass through so
        // e.g. tapping Connect while Quick Settings is open closes QS and opens the sheet in one tap.
        UIView *v = hit;
        BOOL interactive = NO;
        while (v && v != pv) {
            if ([v isKindOfClass:[UIControl class]] || v.gestureRecognizers.count > 0) {
                interactive = YES;
                break;
            }
            v = v.superview;
        }
        if (hit && hit != pv && interactive) return nil;
    }
    return [super hitTest:point withEvent:event];
}

@end

#pragma mark - Multi-Row Tool Mini Config Popover Bar

@interface CMToolMiniConfigBar : UIView
@property (nonatomic, copy, nullable) void (^onOptionSelected)(NSInteger row, NSInteger index);
- (void)configureWithTitle:(NSString *)title
                      rows:(NSArray<NSArray<NSString *> *> *)rows
           selectedIndices:(NSArray<NSIndexSet *> *)selectedIndices;
+ (CGFloat)preferredHeightForRowCount:(NSUInteger)rowCount;
@end

@implementation CMToolMiniConfigBar {
    UILabel *_titleLabel;
    NSArray<NSArray<UIButton *> *> *_rowButtons;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme surfaceColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderColor = [CMTheme selectedInkColor].CGColor;
    self.layer.borderWidth = 1.0;

    _titleLabel = [[UILabel alloc] init];
    _titleLabel.font = [CMTheme toolLabelFont];
    _titleLabel.textColor = [CMTheme selectedInkColor];
    [self addSubview:_titleLabel];
    _rowButtons = @[];
    return self;
}

+ (CGFloat)preferredHeightForRowCount:(NSUInteger)rowCount {
    NSUInteger rows = MAX((NSUInteger)1, rowCount);
    return 18.0 + (CGFloat)rows * 26.0 + (CGFloat)(rows - 1) * 4.0 + 8.0;
}

- (void)configureWithTitle:(NSString *)title
                      rows:(NSArray<NSArray<NSString *> *> *)rows
           selectedIndices:(NSArray<NSIndexSet *> *)selectedIndices {
    _titleLabel.text = title ?: @"";
    for (NSArray<UIButton *> *oldRow in _rowButtons) {
        for (UIButton *b in oldRow) [b removeFromSuperview];
    }

    NSMutableArray<NSArray<UIButton *> *> *allRows = [NSMutableArray array];
    for (NSUInteger r = 0; r < rows.count; r++) {
        NSArray<NSString *> *options = rows[r];
        NSIndexSet *sel = (r < selectedIndices.count) ? selectedIndices[r] : nil;
        NSMutableArray<UIButton *> *rowArr = [NSMutableArray array];
        for (NSUInteger i = 0; i < options.count; i++) {
            UIButton *b = [UIButton buttonWithType:UIButtonTypeCustom];
            b.tag = (NSInteger)(r * 100 + i);
            BOOL selected = (sel != nil && [sel containsIndex:i]);
            [self styleButton:b selected:selected];
            b.titleLabel.font = [CMTheme telemetryFont];
            [b setTitle:options[i] forState:UIControlStateNormal];
            [b addTarget:self action:@selector(handleOptionTap:) forControlEvents:UIControlEventTouchUpInside];
            CMAttachPressFeedback(b);
            [self addSubview:b];
            [rowArr addObject:b];
        }
        [allRows addObject:rowArr];
    }
    _rowButtons = allRows;
    [self setNeedsLayout];
}

- (void)styleButton:(UIButton *)b selected:(BOOL)selected {
    b.backgroundColor = selected ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor];
    b.layer.cornerRadius = 2.5;
    b.layer.borderWidth = kCMHairlineWidth;
    b.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [b setTitleColor:(selected ? [CMTheme textPrimaryColor] : [CMTheme textPrimaryColor]) forState:UIControlStateNormal];
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGFloat w = self.bounds.size.width;
    CGFloat h = self.bounds.size.height;
    _titleLabel.frame = CGRectMake(10, 4, w - 20, 12);
    CGFloat pad = 8.0, gap = 4.0, rowH = 26.0, rowGap = 4.0, y = 18.0;
    for (NSArray<UIButton *> *row in _rowButtons) {
        if (row.count == 0) continue;
        CGFloat bw = floor((w - pad * 2.0 - gap * (CGFloat)(row.count - 1)) / (CGFloat)row.count);
        for (NSUInteger i = 0; i < row.count; i++) {
            row[i].frame = CGRectMake(pad + (CGFloat)i * (bw + gap), y, bw, rowH);
        }
        y += rowH + rowGap;
    }
    (void)h;
}

- (void)handleOptionTap:(UIButton *)sender {
    NSInteger row = sender.tag / 100;
    NSInteger idx = sender.tag % 100;
    if (self.onOptionSelected) self.onOptionSelected(row, idx);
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
    CMGuideConfigPanelDelegate,
    CMCameraExtrasPanelDelegate,
    UIGestureRecognizerDelegate,
    UIDocumentPickerDelegate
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
@property (nonatomic, strong) CMGuideConfigPanel *guideConfigPanel;
@property (nonatomic, strong) CMCameraExtrasPanel *cameraExtrasPanel;
@property (nonatomic, strong) CMConnectionSheetView *connectionSheetView;
@property (nonatomic, strong) UIView *overlayScrim;
@property (nonatomic, strong) CMOverlayCoordinator *overlayCoordinator;
@property (nonatomic, assign) BOOL pendingOverlayAnimated;

@property (nonatomic, strong) UIScrollView *quickSettingsPanel;
@property (nonatomic, assign) CGSize decodedPicture;
@property (nonatomic, assign) CGSize previousDrawable;
@property (nonatomic, strong) UIScrollView *railScroll;
@property (nonatomic, strong) UILabel *qsTitleLabel;
@property (nonatomic, strong) UILabel *qsProfileLabel;
@property (nonatomic, strong) UISegmentedControl *qsProfileSegment;
@property (nonatomic, strong) UILabel *qsVolumeLabel;
@property (nonatomic, strong) UISlider *qsVolumeSlider;
@property (nonatomic, strong) UIButton *qsMuteButton;
@property (nonatomic, strong) UILabel *qsSafetyLabel;
@property (nonatomic, strong) UISwitch *qsSafetySwitch;
@property (nonatomic, strong) UILabel *qsAutoConnLabel;
@property (nonatomic, strong) UISwitch *qsAutoConnSwitch;
@property (nonatomic, strong) UILabel *qsInfoLabel;
@property (nonatomic, strong) UISwitch *qsInfoSwitch;
@property (nonatomic, strong) UILabel *qsLangLabel;
@property (nonatomic, strong) UISegmentedControl *qsLangSegment;
@property (nonatomic, strong) UIButton *qsDiagButton;
@property (nonatomic, strong) UIButton *qsExtrasButton;
@property (nonatomic, strong) UIButton *qsResetAssistButton;
@property (nonatomic, strong) UILabel *toastBannerLabel;
@property (nonatomic, strong) UIView *touchAFReticleView;
@property (nonatomic, strong, nullable) CMDiagnosticsViewController *diagnosticsVC;

@property (nonatomic, strong, nullable) CMCameraState *lastCameraState;
@property (nonatomic, assign) CMSessionState lastSessionState;
@property (nonatomic, assign, readwrite) CMPreviewProfile preferredPreviewProfile;
@property (nonatomic, assign) BOOL isLensLocked;
@property (nonatomic, assign) BOOL zoomTargetAuthoritative;
@property (nonatomic, assign) float zoomEffectiveMinGlobalZoom;
@property (nonatomic, assign) float zoomEffectiveMaxGlobalZoom;
@property (nonatomic, copy) NSSet<NSNumber *> *readOnlyProps;
@property (nonatomic, assign) CMShutterDisplayMode shutterDisplayMode;

@property (nonatomic, assign) BOOL cleanFeedActive;
@property (nonatomic, strong) CAGradientLayer *settingsFinish;
@property (nonatomic, assign) BOOL rightRailExpanded;
@property (nonatomic, assign, readwrite) BOOL audioMuted;
@property (nonatomic, assign, readwrite) float monitorVolume;
@property (nonatomic, assign, readwrite) BOOL autoConnectEnabled;
@property (nonatomic, assign) CFTimeInterval autoConnectDeadline;
@property (nonatomic, assign) BOOL recordSafetyLockEnabled;
@property (nonatomic, assign) BOOL cameraLutActive;
@property (nonatomic, copy, nullable) NSString *cameraLutName;
@property (nonatomic, copy, nullable) NSString *lastKnownDeviceName;
@property (nonatomic, assign) BOOL isConnectedToCamera;
@property (nonatomic, assign) CGFloat pinchStartScale;
@property (nonatomic, strong) CADisplayLink *viewportLink;
@property (nonatomic) CFTimeInterval returnStartTime;
@property (nonatomic) float returnStartZoom;
@property (nonatomic) CGPoint returnStartPan;
@property (nonatomic) BOOL viewportDirty;
@property (nonatomic, assign) CMMonitorToolType activeMiniConfigTool;
@property (nonatomic, assign) CGRect miniConfigAnchorFrame;
@property (nonatomic, assign) CGFloat miniConfigBarWidth;
@property (nonatomic, assign) NSUInteger miniConfigRowCount;
@property (nonatomic, copy, nullable) void (^miniConfigRebuildBlock)(void);


// P1-1 connection phase tracking
@property (nonatomic, assign) CMConnectionPhase connectionPhase;
@property (nonatomic, assign) CMConnectionStep connectionStep;
@property (nonatomic, copy, nullable) NSString *connectionHost;
@property (nonatomic, assign) uint16_t connectionPort;
@property (nonatomic, copy, nullable) NSString *connectionDeviceName;
@property (nonatomic, assign) BOOL connectingCardActive;
@property (nonatomic, copy, nullable) NSString *connectingCardHost;
@property (nonatomic, assign) NSTimeInterval connectionStartedAt;

// P1-15 local network hint
@property (nonatomic, assign) BOOL localNetworkHintShown;

// X-7 long-press AF confirmation (send on finger-up, cancel on movement)
@property (nonatomic, assign) NSUInteger reticleGeneration;
@property (nonatomic, strong) CMThreeFingerDoubleTap *enterCleanTap;
@property (nonatomic, strong) CMCleanHoldGesture *cleanHold;
@property (nonatomic, assign) BOOL holdPaused;
@property (nonatomic, assign) uint32_t holdStartSeconds;
@property (nonatomic, assign) BOOL longPressAFActive;
@property (nonatomic, assign) CGPoint longPressAFNormalizedPoint;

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

@synthesize audioLevelsProvider = _audioLevelsProvider;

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
    // P1-3: explicit defaults before loading preferences (0.0 volume + muted).
    _monitorVolume = 0.0f;
    _audioMuted = YES;
    _autoConnectEnabled = YES;
    _recordSafetyLockEnabled = YES;
    _preferredPreviewProfile = CMPreviewProfile1080p30;
    _shutterDisplayMode = CMShutterDisplayModeAngle;
    _connectionPhase = CMConnectionPhaseIdle;
    _connectionStep = CMConnectionStepNone;
    _connectionPort = 0;
    _lastSessionState = CMSessionStateIdle;
    _readOnlyProps = [NSSet set];
    _pendingOverlayAnimated = YES;
    __weak typeof(self) weakSelf = self;
    _overlayCoordinator = [[CMOverlayCoordinator alloc] initWithTransitionHandler:^(CMOverlayState *previous, CMOverlayState *next) {
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        if (next.kind != CMOverlayKindNone) [s.cleanHold cancelPending];
        [s.enterCleanTap clearTapHistory];
        [s handleOverlayTransitionFrom:previous to:next animated:s.pendingOverlayAnimated];
    }];

    [CMPreferences migrateIfNeeded];
    [self loadPersistedPreferences];
    return self;
}

- (void)dealloc {
    [[NSNotificationCenter defaultCenter] removeObserver:self];
    _overlayCoordinator.transitionHandler = nil;
    _miniConfigRebuildBlock = nil;
}

#pragma mark - Preferences (single entry point: CMPreferences)

- (void)loadPersistedPreferences {
    [CMPreferences migrateIfNeeded];
    _monitorVolume = [CMPreferences monitorVolume];
    _audioMuted = [CMPreferences audioMuted];
    _autoConnectEnabled = [CMPreferences autoConnect];
    _recordSafetyLockEnabled = [CMPreferences recordSafetyLock];
    _rightRailExpanded = [CMPreferences rightRailExpanded];
    _preferredPreviewProfile = [CMPreferences previewProfile];
    _renderConfig = [CMPreferences renderConfig];
}

- (void)savePersistedPreferences {
    _renderConfig = CMRenderConfigNormalize(_renderConfig);
    [CMPreferences setMonitorVolume:_monitorVolume];
    [CMPreferences setAudioMuted:_audioMuted];
    [CMPreferences setAutoConnect:_autoConnectEnabled];
    [CMPreferences setRecordSafetyLock:_recordSafetyLockEnabled];
    [CMPreferences setRightRailExpanded:_rightRailExpanded];
    [CMPreferences setPreviewProfile:_preferredPreviewProfile];
    [CMPreferences setRenderConfig:_renderConfig];
    [CMPreferences savePersistedPreferences];
}

- (void)logDiag:(CMDiagLogLevel)level category:(NSString *)category message:(NSString *)message {
    [[CMDiagnosticLogger sharedLogger] logLevel:level category:category message:message ?: @""];
}

#pragma mark - Status Bar / Orientation

- (BOOL)prefersStatusBarHidden {
    return YES;
}

- (UIInterfaceOrientationMask)supportedInterfaceOrientations {
    return UIInterfaceOrientationMaskAll;
}

#pragma mark - ESC Key Command (P0-1)

- (BOOL)canBecomeFirstResponder {
    return YES;
}

- (NSArray<UIKeyCommand *> *)keyCommands {
    static NSArray<UIKeyCommand *> *sCommands = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        UIKeyCommand *esc = [UIKeyCommand keyCommandWithInput:UIKeyInputEscape
                                                modifierFlags:0
                                                       action:@selector(handleEscapeKey:)];
        SEL discSel = NSSelectorFromString(@"setDiscoverabilityTitle:");
        if ([esc respondsToSelector:discSel]) {
            typedef void (*CMSetDiscoverabilityFn)(id, SEL, NSString *);
            CMSetDiscoverabilityFn fn = (CMSetDiscoverabilityFn)(void *)objc_msgSend;
            fn(esc, discSel, @"Close");
        }
        sCommands = @[esc];
    });
    return sCommands;
}

- (void)handleEscapeKey:(UIKeyCommand *)cmd {
    if ([self dismissTopOverlayAnimated:YES]) return;
    if (_cleanFeedActive) {
        [self toggleCleanFeed];
    }
}

#pragma mark - View Lifecycle

- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [CMTheme canvasBlackColor];
    // iOS 10 equivalent of contentInsetAdjustmentBehavior = .never
    self.automaticallyAdjustsScrollViewInsets = NO;

    [self setupViewportAndMetal];
    [self setupHUDViews];
    [self setupGestures];
    [self restoreLastLUTIfNeeded];
    [self syncAllViewsWithRenderConfig];

    CMLogVersionSelfCheck();
    [self logDiag:CMDiagLogLevelInfo category:@"COMPAT" message:CMVersionSelfCheckLine()];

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
    [self becomeFirstResponder];
    [self updateIdleTimerForConnectionState];

    // P0-1: diagnostics presented modally is dismissed by its own Close button; clear the
    // coordinator state once the presenting VC is visible again.
    if (self.overlayCoordinator.current.kind == CMOverlayKindDiagnostics &&
        (_diagnosticsVC == nil || _diagnosticsVC.presentingViewController == nil)) {
        _diagnosticsVC = nil;
        [_overlayCoordinator reset];
    }
}

- (void)viewWillDisappear:(BOOL)animated {
    [super viewWillDisappear:animated];
    [_cleanHold cancelPending];
    [self cancelViewportReturn];
    [UIApplication sharedApplication].idleTimerDisabled = NO;
}

- (void)updateIdleTimerForConnectionState {
    [UIApplication sharedApplication].idleTimerDisabled = _isConnectedToCamera;
}

- (void)handleAppDidEnterBackground {
    [_cleanHold cancelPending];
    [UIApplication sharedApplication].idleTimerDisabled = NO;
    [self finishZoomInteractionIfNeeded];
    [self savePersistedPreferences];
    [_metalRenderer releaseTransientResources];
}

- (void)handleAppWillEnterForeground {
    [self updateIdleTimerForConnectionState];
    [self reloadQuickSettingsStrings];
    [_metalRenderer renderCurrentFrame];
}

- (void)handleLanguageChanged {
    [_topBarView reloadLocalizedStrings];
    [_bottomToolbarView reloadLocalizedStrings];
    [_rightControlRail reloadLocalizedStrings];
    [_parameterWheelView reloadLocalizedStrings];
    [_scopeOverlayView reloadLocalizedStrings];
    [_connectionSheetView reloadLocalizedStrings];
    [_guideConfigPanel reloadLocalizedStrings];
    [_cameraExtrasPanel reloadLocalizedStrings];
    [self reloadQuickSettingsStrings];
    if (_miniConfigRebuildBlock) _miniConfigRebuildBlock();
}

#pragma mark - P1-3 Audio Volume / Mute

- (void)setAudioMutedState:(BOOL)muted persist:(BOOL)persist notifyDelegate:(BOOL)notify showToast:(BOOL)showToast {
    BOOL changed = (_audioMuted != muted);
    _audioMuted = muted;
    if (persist) [CMPreferences setAudioMuted:muted];
    _bottomToolbarView.audioMuted = muted;
    if (changed && notify && [self.controlDelegate respondsToSelector:@selector(monitorViewController:didToggleAudioMute:)]) {
        [self.controlDelegate monitorViewController:self didToggleAudioMute:muted];
    }
    [self reloadQuickSettingsStrings];
    if (changed && showToast) {
        [self showNonBlockingToast:(muted ? CML(@"toast.audio_muted") : CML(@"toast.audio_unmuted")) isError:NO];
    }
}

- (void)resetAudioMeter {
    [_bottomToolbarView resetMeter];
}

- (void)setAudioLevelsProvider:(CMAudioLevelsProvider)audioLevelsProvider {
    _audioLevelsProvider = [audioLevelsProvider copy];
    _bottomToolbarView.levelsProvider = _audioLevelsProvider;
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
    // Contract §2.3 z-order:
    // viewport -> scopeOverlay -> topBar -> parameterWheel -> rightRail -> bottomToolbar ->
    // overlayScrim -> miniConfig -> guideConfig -> quickSettings -> cameraExtras ->
    // connectionSheet -> toastBanner
    _topBarView = [[CMTopBarView alloc] initWithFrame:CGRectZero];
    _topBarView.delegate = self;
    [self.view addSubview:_topBarView];
    [self.view addSubview:_topBarView.telemetryBand];

    _parameterWheelView = [[CMParameterWheelView alloc] initWithFrame:CGRectZero];
    _parameterWheelView.delegate = self;
    _parameterWheelView.topBarView = _topBarView;
    _parameterWheelView.hidden = YES;
    [self.view addSubview:_parameterWheelView];

    _rightControlRail = [[CMRightControlRail alloc] initWithFrame:CGRectZero];
    _rightControlRail.delegate = self;
    _rightControlRail.recordSafetyLockEnabled = _recordSafetyLockEnabled;
    _rightControlRail.hidden = !_rightRailExpanded;
    _railScroll = [[UIScrollView alloc] init];
    _railScroll.delaysContentTouches = NO;
    [_railScroll addSubview:_rightControlRail];
    [self.view addSubview:_railScroll];

    _bottomToolbarView = [[CMBottomToolbarView alloc] initWithFrame:CGRectZero];
    _bottomToolbarView.delegate = self;
    _bottomToolbarView.rightRailExpanded = _rightRailExpanded;
    _bottomToolbarView.recordSafetyLockEnabled = _recordSafetyLockEnabled;
    _bottomToolbarView.audioMuted = _audioMuted;
    if (_audioLevelsProvider) _bottomToolbarView.levelsProvider = _audioLevelsProvider;
    [self.view addSubview:_bottomToolbarView];
    [self.view bringSubviewToFront:_parameterWheelView];

    _overlayScrim = [[CMOverlayScrimView alloc] initWithFrame:CGRectZero];
    ((CMOverlayScrimView *)_overlayScrim).passthroughView = _topBarView;
    _overlayScrim.backgroundColor = [UIColor clearColor];
    _overlayScrim.hidden = YES;
    _overlayScrim.userInteractionEnabled = YES;
    UITapGestureRecognizer *scrimTap = [[UITapGestureRecognizer alloc] initWithTarget:self action:@selector(handleOverlayScrimTap:)];
    [_overlayScrim addGestureRecognizer:scrimTap];
    [self.view addSubview:_overlayScrim];

    _toolMiniConfigBar = [[CMToolMiniConfigBar alloc] initWithFrame:CGRectZero];
    _toolMiniConfigBar.hidden = YES;
    [self.view addSubview:_toolMiniConfigBar];

    _guideConfigPanel = [[CMGuideConfigPanel alloc] initWithFrame:CGRectZero];
    _guideConfigPanel.delegate = self;
    _guideConfigPanel.hidden = YES;
    [self.view addSubview:_guideConfigPanel];

    // Quick Settings panel sits above guide panel and below camera extras (z-order contract §2.3).
    [self setupQuickSettingsPanel];

    _cameraExtrasPanel = [[CMCameraExtrasPanel alloc] initWithFrame:CGRectZero];
    _cameraExtrasPanel.delegate = self;
    _cameraExtrasPanel.hidden = YES;
    [self.view addSubview:_cameraExtrasPanel];

    _connectionSheetView = [[CMConnectionSheetView alloc] initWithFrame:CGRectZero];
    _connectionSheetView.delegate = self;
    _connectionSheetView.hidden = YES;
    [self.view addSubview:_connectionSheetView];
    [self syncConnectionSheetDisconnectAvailability];

    _toastBannerLabel = [[UILabel alloc] init];
    _toastBannerLabel.numberOfLines = 2;
    _toastBannerLabel.font = [UIFont systemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _toastBannerLabel.textColor = [CMTheme textPrimaryColor];
    _toastBannerLabel.backgroundColor = [CMTheme surfaceHighlightColor];
    _toastBannerLabel.textAlignment = NSTextAlignmentCenter;
    _toastBannerLabel.layer.cornerRadius = 3.0;
    _toastBannerLabel.clipsToBounds = YES;
    _toastBannerLabel.hidden = YES;
    _toastBannerLabel.userInteractionEnabled = NO;
    [self.view addSubview:_toastBannerLabel];

    // The recording tally belongs to the whole display, including clean feed.
    // A root layer border stays above controls and follows bounds without a hit target.
    self.view.layer.borderColor = [CMTheme recordRedColor].CGColor;
}

- (void)setupQuickSettingsPanel {
    _quickSettingsPanel = [[UIScrollView alloc] init];
    _quickSettingsPanel.delaysContentTouches = NO;
    _quickSettingsPanel.alwaysBounceVertical = NO;
    _quickSettingsPanel.backgroundColor = [CMTheme chromeBgColor];
    _quickSettingsPanel.layer.cornerRadius = 12.0;
    _quickSettingsPanel.clipsToBounds = YES;
    _settingsFinish = [CMTheme finish:CMPanel on:_quickSettingsPanel];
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
    [self styleSettingSegments:_qsProfileSegment];
    if (_preferredPreviewProfile == CMPreviewProfile1080p24) _qsProfileSegment.selectedSegmentIndex = 0;
    else if (_preferredPreviewProfile == CMPreviewProfile1080p60) _qsProfileSegment.selectedSegmentIndex = 2;
    else _qsProfileSegment.selectedSegmentIndex = 1;
    [_qsProfileSegment addTarget:self action:@selector(handleProfileSegmentChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsProfileSegment];

    _touchAFReticleView = [[UIView alloc] initWithFrame:CGRectMake(0, 0, 56, 56)];
    _touchAFReticleView.backgroundColor = [UIColor clearColor];
    _touchAFReticleView.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    _touchAFReticleView.layer.borderWidth = 1.5;
    _touchAFReticleView.hidden = YES;
    _touchAFReticleView.userInteractionEnabled = NO;
    [_viewportView addSubview:_touchAFReticleView];

    _qsVolumeLabel = [[UILabel alloc] init];
    _qsVolumeLabel.font = [CMTheme telemetryFont];
    _qsVolumeLabel.textColor = [CMTheme textSecondaryColor];
    [_quickSettingsPanel addSubview:_qsVolumeLabel];

    _qsMuteButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _qsMuteButton.layer.cornerRadius = 3.0;
    _qsMuteButton.layer.borderWidth = 1.0;
    _qsMuteButton.titleLabel.font = [CMTheme telemetryFont];
    [_qsMuteButton addTarget:self action:@selector(handleMuteButtonTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_qsMuteButton);
    [_quickSettingsPanel addSubview:_qsMuteButton];

    _qsVolumeSlider = [[UISlider alloc] init];
    _qsVolumeSlider.minimumValue = 0.0f;
    _qsVolumeSlider.maximumValue = 1.0f;
    _qsVolumeSlider.value = _monitorVolume;
    _qsVolumeSlider.minimumTrackTintColor = [CMTheme selectedInkColor];
    [_qsVolumeSlider addTarget:self action:@selector(handleVolumeSliderChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsVolumeSlider];

    _qsSafetyLabel = [[UILabel alloc] init];
    _qsSafetyLabel.font = [CMTheme telemetryFont];
    _qsSafetyLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsSafetyLabel];

    _qsSafetySwitch = [[UISwitch alloc] init];
    _qsSafetySwitch.onTintColor = [UIColor colorWithWhite:.47 alpha:1];
    _qsSafetySwitch.on = _recordSafetyLockEnabled;
    [_qsSafetySwitch addTarget:self action:@selector(handleSafetySwitchChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsSafetySwitch];

    _qsAutoConnLabel = [[UILabel alloc] init];
    _qsAutoConnLabel.font = [CMTheme telemetryFont];
    _qsAutoConnLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsAutoConnLabel];

    _qsAutoConnSwitch = [[UISwitch alloc] init];
    _qsAutoConnSwitch.onTintColor = _qsSafetySwitch.onTintColor;
    _qsAutoConnSwitch.on = _autoConnectEnabled;
    [_qsAutoConnSwitch addTarget:self action:@selector(handleAutoConnSwitchChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsAutoConnSwitch];
    _qsInfoLabel=[UILabel new];
    _qsInfoLabel.font=[CMTheme telemetryFont];
    _qsInfoLabel.textColor=[CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsInfoLabel];
    _qsInfoSwitch=[UISwitch new];
    _qsInfoSwitch.onTintColor=_qsSafetySwitch.onTintColor;
    _qsInfoSwitch.on=[[NSUserDefaults standardUserDefaults] boolForKey:@"monitor.cleanInfo"];
    [_qsInfoSwitch addTarget:self action:@selector(cleanInfoChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsInfoSwitch];

    _qsLangLabel = [[UILabel alloc] init];
    _qsLangLabel.font = [CMTheme telemetryFont];
    _qsLangLabel.textColor = [CMTheme textPrimaryColor];
    [_quickSettingsPanel addSubview:_qsLangLabel];

    _qsLangSegment = [[UISegmentedControl alloc] initWithItems:@[CML(@"settings.lang_zh"), CML(@"settings.lang_en")]];
    _qsLangSegment.selectedSegmentIndex = ([CMLocalization currentLanguage] == CMAppLanguageEnglish) ? 1 : 0;
    [self styleSettingSegments:_qsLangSegment];
    [_qsLangSegment addTarget:self action:@selector(handleLanguageSegmentChanged:) forControlEvents:UIControlEventValueChanged];
    [_quickSettingsPanel addSubview:_qsLangSegment];

    _qsDiagButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _qsDiagButton.backgroundColor = [CMTheme surfaceColor];
    _qsDiagButton.layer.cornerRadius = 3.0;
    _qsDiagButton.layer.borderWidth = 1.0;
    _qsDiagButton.layer.borderColor = [CMTheme selectedInkColor].CGColor;
    _qsDiagButton.titleLabel.font = [CMTheme telemetryFont];
    [_qsDiagButton setTitleColor:[CMTheme selectedInkColor] forState:UIControlStateNormal];
    [_qsDiagButton addTarget:self action:@selector(handleOpenDiagnosticsTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_qsDiagButton);
    [_quickSettingsPanel addSubview:_qsDiagButton];

    _qsExtrasButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _qsExtrasButton.backgroundColor = [CMTheme surfaceColor];
    _qsExtrasButton.layer.cornerRadius = 3.0;
    _qsExtrasButton.layer.borderWidth = 1.0;
    _qsExtrasButton.layer.borderColor = [CMTheme selectedInkColor].CGColor;
    _qsExtrasButton.titleLabel.font = [CMTheme telemetryFont];
    [_qsExtrasButton setTitleColor:[CMTheme selectedInkColor] forState:UIControlStateNormal];
    [_qsExtrasButton addTarget:self action:@selector(handleOpenCameraExtrasTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_qsExtrasButton);
    [_quickSettingsPanel addSubview:_qsExtrasButton];

    _qsResetAssistButton = [UIButton buttonWithType:UIButtonTypeCustom];
    _qsResetAssistButton.backgroundColor = [CMTheme surfaceColor];
    _qsResetAssistButton.layer.cornerRadius = 3.0;
    _qsResetAssistButton.layer.borderWidth = kCMHairlineWidth;
    _qsResetAssistButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _qsResetAssistButton.titleLabel.font = [CMTheme telemetryFont];
    [_qsResetAssistButton setTitleColor:[CMTheme textSecondaryColor] forState:UIControlStateNormal];
    [_qsResetAssistButton addTarget:self action:@selector(handleResetAssistTap) forControlEvents:UIControlEventTouchUpInside];
    CMAttachPressFeedback(_qsResetAssistButton);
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
    _qsVolumeSlider.value = _monitorVolume;

    // Mute toggle mirrors the single audioMuted source of truth (P1-3).
    [_qsMuteButton setTitle:(_audioMuted ? CML(@"settings.unmute") : CML(@"settings.mute")) forState:UIControlStateNormal];
    _qsMuteButton.backgroundColor = _audioMuted ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor];
    _qsMuteButton.layer.borderColor = [CMTheme hairlineColor].CGColor;
    [_qsMuteButton setTitleColor:(_audioMuted ? [CMTheme textPrimaryColor] : [CMTheme textSecondaryColor]) forState:UIControlStateNormal];

    _qsSafetyLabel.text = CML(@"settings.rec_safety_lock");
    _qsAutoConnLabel.text = CML(@"settings.auto_connect");
    _qsInfoLabel.text = CML(@"settings.clean_info");
    _qsLangLabel.text = CML(@"settings.language");
    _qsLangSegment.selectedSegmentIndex = ([CMLocalization currentLanguage] == CMAppLanguageEnglish) ? 1 : 0;
    [_qsDiagButton setTitle:CML(@"settings.open_diagnostics") forState:UIControlStateNormal];
    [_qsExtrasButton setTitle:CML(@"settings.camera_ext") forState:UIControlStateNormal];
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
    // X-7: movement threshold prevents panning while zoomed from firing a POI write.
    touchAF.allowableMovement = 12.0;
    touchAF.delegate = self;

    [_viewportView addGestureRecognizer:singleTap];
    [_viewportView addGestureRecognizer:doubleTap];
    [_viewportView addGestureRecognizer:pinch];
    [_viewportView addGestureRecognizer:pan];
    [_viewportView addGestureRecognizer:touchAF];
    // Keep the shortcut above the preview and the parameter-editor scrim.
    _enterCleanTap = [[CMThreeFingerDoubleTap alloc] initWithTarget:self action:@selector(enterCleanFromTap:)];
    _enterCleanTap.delegate = self;
    _enterCleanTap.delaysTouchesEnded = NO;
    [self.view addGestureRecognizer:_enterCleanTap];

    _viewportView.multipleTouchEnabled = YES;
    _cleanHold = [[CMCleanHoldGesture alloc] initWithTarget:nil action:NULL];
    _cleanHold.enabled = NO;
    __weak typeof(self) weakSelf = self;
    _cleanHold.canBegin = ^BOOL(NSUInteger count, CGPoint loc) {
        return [weakSelf armCleanHold:count at:loc];
    };
    _cleanHold.commit = ^(NSUInteger count, CGPoint loc) {
        [weakSelf completeCleanHold:count at:loc];
    };
    [_viewportView addGestureRecognizer:_cleanHold];
    [singleTap requireGestureRecognizerToFail:_cleanHold];
    [doubleTap requireGestureRecognizerToFail:_cleanHold];
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(cancelCleanHold:)
                                                name:UIApplicationWillResignActiveNotification object:nil];
}

#pragma mark - Layout (P1-5 / P1-9 / P0-1)

- (CGRect)workspaceBounds:(CGRect)bounds {
    // Runtime selector keeps the iOS 10 SDK usable.
    if ([self.view respondsToSelector:NSSelectorFromString(@"safeAreaInsets")]) {
        NSValue *value = [self.view valueForKey:@"safeAreaInsets"];
        if (value) return UIEdgeInsetsInsetRect(bounds, value.UIEdgeInsetsValue);
    }
    return bounds;
}

- (CMWorkspaceLayout)workspaceForBounds:(CGRect)bounds {
    CGSize size = self.decodedPicture;
    if (size.width <= 0 || size.height <= 0) size = _scopeOverlayView.videoSize;
    CGFloat a = size.width > 0 && size.height > 0 ? size.width / size.height : 16.0/9.0;
    if (_renderConfig.rotation == CMVideoRotation90 || _renderConfig.rotation == CMVideoRotation270) a = 1.0/a;
    return CMPreviewWorkspace([self workspaceBounds:bounds],a,_rightRailExpanded);
}

- (void)styleSettingSegments:(UISegmentedControl *)control {
    control.tintColor = [CMTheme hairlineColor];
    for (NSNumber *key in @[@(UIControlStateNormal), @(UIControlStateSelected)]) {
        UIControlState state = key.unsignedIntegerValue;
        BOOL selected = state == UIControlStateSelected;
        UIGraphicsBeginImageContextWithOptions(CGSizeMake(1,1), YES, 0);
        [selected ? [CMTheme surfaceHighlightColor] : [CMTheme surfaceColor] setFill];
        UIRectFill(CGRectMake(0,0,1,1));
        UIImage *image = UIGraphicsGetImageFromCurrentImageContext();
        UIGraphicsEndImageContext();
        [control setBackgroundImage:image forState:state barMetrics:UIBarMetricsDefault];
        [control setTitleTextAttributes:@{NSForegroundColorAttributeName:selected ? [CMTheme selectedInkColor] : [CMTheme textSecondaryColor]} forState:state];
    }
}

- (void)cleanInfoChanged:(UISwitch *)sender {
    [[NSUserDefaults standardUserDefaults] setBool:sender.on forKey:@"monitor.cleanInfo"];
}

- (void)layoutInfoBand:(CMWorkspaceLayout)m {
    CGRect area = [self workspaceBounds:self.view.bounds];
    CGRect slot = _cleanFeedActive ? area : CGRectMake(m.video.origin.x,CGRectGetMaxY(m.top),m.video.size.width,32);
    if (_cleanFeedActive && m.video.size.height > 0) {
        CGFloat aspect = m.video.size.width / m.video.size.height;
        CGRect bounds = self.view.bounds;
        CGFloat w = MIN(bounds.size.width, bounds.size.height * aspect);
        CGFloat h = w / aspect;
        slot = CGRectIntersection(area, CGRectMake(CGRectGetMidX(bounds)-w/2, CGRectGetMidY(bounds)-h/2, w, h));
        if (CGRectIsNull(slot)) slot = area;
    }
    // Use the natural upper letterbox when possible. Otherwise float directly on the picture.
    CGFloat gap = m.video.origin.y - CGRectGetMaxY(m.top);
    slot.origin.y = _cleanFeedActive ? slot.origin.y+4 :
        (gap >= 32 ? CGRectGetMaxY(m.top)+floor((MIN(gap,72)-30)/2) : m.video.origin.y+4);
    [_topBarView positionTelemetryInArea:slot clean:_cleanFeedActive];
    _topBarView.telemetryBand.hidden=_cleanFeedActive && !_qsInfoSwitch.on;
}

- (CGRect)normalViewportFrameForBounds:(CGRect)bounds {
    return [self workspaceForBounds:bounds].video;
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGRect area = [self workspaceBounds:self.view.bounds];
    CGFloat W = area.size.width, H = area.size.height;
    CMWorkspaceLayout m = [self workspaceForBounds:self.view.bounds];
    _topBarView.frame = m.top;
    [self layoutInfoBand:m];
    _parameterWheelView.frame = m.editor;
    _bottomToolbarView.sideDock = m.side;
    _bottomToolbarView.horizontalRail = m.rail.size.width > kCMRightRailWidth;
    _bottomToolbarView.inlineTools = m.dock.size.width >= 836 &&
        (m.dock.origin.y + m.dock.size.height - CGRectGetMaxY(m.video) >= 56);
    _bottomToolbarView.frame = m.dock;
    _railScroll.frame = m.rail;
    _railScroll.hidden = !_rightRailExpanded || _cleanFeedActive;
    BOOL tray = m.rail.size.width > kCMRightRailWidth;
    CGSize railContent = CGSizeMake(m.rail.size.width, tray ? m.rail.size.height : MAX(508, m.rail.size.height));
    _railScroll.scrollEnabled = railContent.height > m.rail.size.height+.5;
    _railScroll.contentSize = railContent;
    _rightControlRail.frame = (CGRect){CGPointZero, railContent};
    CGRect vp = _cleanFeedActive ? self.view.bounds : m.video;
    _viewportView.frame = vp;
    _scopeOverlayView.frame = vp;
    CGFloat margin = (tray ? CGRectGetMinY(m.rail) : CGRectGetMaxY(m.rail)) - CGRectGetMaxY(vp);
    _scopeOverlayView.scopeGutter = (!_cleanFeedActive && margin >= 144) ? MIN(margin,188) : 0;
    if (!CGSizeEqualToSize(self.previousDrawable, vp.size)) {
        self.previousDrawable = vp.size;
        [_metalRenderer updateDrawableSize:vp.size contentScale:[UIScreen mainScreen].scale];
    }
    _overlayScrim.frame = self.view.bounds;
    _connectionSheetView.frame = area;
    CGFloat qsW = MIN(392, W-16), qsH = MIN(434,H-56);
    CGFloat qsY = MIN(CGRectGetMaxY(m.top)+4, CGRectGetMaxY(area)-qsH-8);
    _quickSettingsPanel.frame = CGRectMake(CGRectGetMaxX(area)-qsW-8,qsY,qsW,qsH);
    _quickSettingsPanel.contentSize = CGSizeMake(qsW,434);
    _settingsFinish.frame = CGRectMake(0,0,qsW,MAX(qsH,434));
    _qsTitleLabel.frame = CGRectMake(16, 12, qsW - 32, 20);
    _qsProfileLabel.frame = CGRectMake(16, 40, qsW - 32, 16);
    _qsProfileSegment.frame = CGRectMake(16, 58, qsW - 32, 30);
    _qsVolumeLabel.frame = CGRectMake(16, 102, qsW - 130, 16);
    _qsMuteButton.frame = CGRectMake(qsW - 118, 95, 102, 30);
    _qsVolumeSlider.frame = CGRectMake(16, 122, qsW - 32, 28);
    _qsSafetyLabel.frame = CGRectMake(16, 162, qsW - 84, 24);
    _qsSafetySwitch.frame = CGRectMake(qsW - 66, 158, 51, 31);
    _qsAutoConnLabel.frame = CGRectMake(16, 204, qsW - 84, 24);
    _qsAutoConnSwitch.frame = CGRectMake(qsW - 66, 200, 51, 31);
    _qsLangLabel.frame = CGRectMake(16, 246, 110, 24);
    _qsLangSegment.frame = CGRectMake(qsW - 196, 242, 180, 30);
    CGFloat halfBtnW = floor((qsW - 42) * 0.5);
    _qsDiagButton.frame = CGRectMake(16, 288, halfBtnW, 40);
    _qsExtrasButton.frame = CGRectMake(CGRectGetMaxX(_qsDiagButton.frame) + 10, 288, qsW - 32 - halfBtnW - 10, 40);
    _qsResetAssistButton.frame = CGRectMake(16, 338, qsW - 32, 40);
    _qsInfoLabel.frame=CGRectMake(16,391,qsW-84,24);
    _qsInfoSwitch.frame=CGRectMake(qsW-66,387,51,31);

    _guideConfigPanel.frame = area;
    _cameraExtrasPanel.frame = area;
    if (!_toolMiniConfigBar.hidden) [self relayoutMiniConfigBar];
    CGFloat toastWidth = MIN(480, W-24);
    _toastBannerLabel.frame = CGRectMake(CGRectGetMidX(area)-toastWidth/2, CGRectGetMaxY(m.top)+8, toastWidth, 38);
}

#pragma mark - P0-1 Unified Overlay Coordination

- (CMOverlayKind)activeOverlay {
    return self.overlayCoordinator.current.kind;
}

- (void)handleOverlayScrimTap:(UITapGestureRecognizer *)gr {
    [self dismissTopOverlayAnimated:YES];
}

- (void)updateOverlayScrimVisibility {
    CMOverlayKind kind = self.overlayCoordinator.current.kind;
    BOOL show = (kind == CMOverlayKindQuickSettings ||
                 kind == CMOverlayKindMiniConfig ||
                 kind == CMOverlayKindGuideConfig ||
                 kind == CMOverlayKindCameraExtras);
    _overlayScrim.hidden = !show;
}

- (void)handleOverlayTransitionFrom:(CMOverlayState *)prev to:(CMOverlayState *)next animated:(BOOL)animated {
    if (next.kind != CMOverlayKindNone) _bottomToolbarView.paletteOpen=NO;
    // ConnectionSheet pinVisible sub-state change keeps the sheet visible.
    if (prev.kind == CMOverlayKindConnectionSheet && next.kind == CMOverlayKindConnectionSheet) {
        if (!next.pinVisible) {
            [_connectionSheetView dismissPINPrompt];
        }
        [self updateOverlayScrimVisibility];
        return;
    }
    // ParamEditor slot switch / MiniConfig tool switch: wheel morphs internally; mini bar content
    // is configured by the caller before opening.
    if (prev.kind == next.kind && prev.kind != CMOverlayKindNone) {
        if (next.kind == CMOverlayKindMiniConfig) {
            [self relayoutMiniConfigBar];
            _toolMiniConfigBar.hidden = NO;
            CMApplyOverlayEnterAnimation(_toolMiniConfigBar, animated);
        }
        [self updateOverlayScrimVisibility];
        return;
    }
    if (prev.kind != CMOverlayKindNone) {
        [self closeOverlayViewForKind:prev.kind animated:animated];
    }
    if (next.kind != CMOverlayKindNone) {
        [self openOverlayViewForKind:next.kind animated:animated];
    }
    [self updateOverlayScrimVisibility];
}

- (void)openOverlayViewForKind:(CMOverlayKind)kind animated:(BOOL)animated {
    switch (kind) {
        case CMOverlayKindParamEditor: {
            // Wheel closes/opens/morphs itself; configuring happened before state open.
            _parameterWheelView.alpha = 1.0;
            if (_parameterWheelView.hidden) {
                _parameterWheelView.hidden = NO;
            }
            break;
        }
        case CMOverlayKindMiniConfig: {
            [self relayoutMiniConfigBar];
            _toolMiniConfigBar.hidden = NO;
            CMApplyOverlayEnterAnimation(_toolMiniConfigBar, animated);
            break;
        }
        case CMOverlayKindGuideConfig: {
            _guideConfigPanel.hidden = NO;
            CMApplyOverlayEnterAnimation(_guideConfigPanel, animated);
            break;
        }
        case CMOverlayKindCameraExtras: {
            _cameraExtrasPanel.hidden = NO;
            CMApplyOverlayEnterAnimation(_cameraExtrasPanel, animated);
            break;
        }
        case CMOverlayKindQuickSettings: {
            _quickSettingsPanel.hidden = NO;
            CMApplyOverlayEnterAnimation(_quickSettingsPanel, animated);
            break;
        }
        case CMOverlayKindConnectionSheet: {
            _connectionSheetView.hidden = NO;
            [_connectionSheetView setLocalNetworkHintVisible:_localNetworkHintShown];
            if (animated) {
                [_connectionSheetView animatePanelIn];
                _connectionSheetView.alpha = 0.0;
                [UIView animateWithDuration:0.18
                                      delay:0.0
                                    options:UIViewAnimationOptionCurveEaseOut | UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                                 animations:^{
                    self->_connectionSheetView.alpha = 1.0;
                } completion:nil];
            } else {
                _connectionSheetView.alpha = 1.0;
            }
            break;
        }
        case CMOverlayKindDiagnostics: {
            [self presentDiagnosticsViewControllerAnimated:animated];
            break;
        }
        case CMOverlayKindNone:
        default:
            break;
    }
}

- (void)closeOverlayViewForKind:(CMOverlayKind)kind animated:(BOOL)animated {
    switch (kind) {
        case CMOverlayKindParamEditor: {
            // Wheel starts its 180ms close morph back to the slot rect and restores top bar chrome.
            _parameterWheelView.hidden = YES;
            _topBarView.activeSlot = CMTopParamSlotNone;
            break;
        }
        case CMOverlayKindMiniConfig: {
            [self dismissOverlayView:_toolMiniConfigBar ifStillKind:CMOverlayKindMiniConfig animated:animated];
            break;
        }
        case CMOverlayKindGuideConfig: {
            [self dismissOverlayView:_guideConfigPanel ifStillKind:CMOverlayKindGuideConfig animated:animated];
            break;
        }
        case CMOverlayKindCameraExtras: {
            [self dismissOverlayView:_cameraExtrasPanel ifStillKind:CMOverlayKindCameraExtras animated:animated];
            break;
        }
        case CMOverlayKindQuickSettings: {
            [self dismissOverlayView:_quickSettingsPanel ifStillKind:CMOverlayKindQuickSettings animated:animated];
            break;
        }
        case CMOverlayKindConnectionSheet: {
            [self dismissConnectionSheetViewAnimated:animated];
            break;
        }
        case CMOverlayKindDiagnostics: {
            [self closeDiagnosticsViewAnimated:animated];
            break;
        }
        case CMOverlayKindNone:
        default:
            break;
    }
}

- (void)dismissOverlayView:(UIView *)view ifStillKind:(CMOverlayKind)kind animated:(BOOL)animated {
    if (view.hidden) return;
    __weak typeof(self) weakSelf = self;
    CMApplyOverlayExitAnimation(view, animated, ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        if (s.overlayCoordinator.current.kind != kind) {
            view.hidden = YES;
            view.transform = CGAffineTransformIdentity;
            view.alpha = 1.0;
        }
    });
}

- (void)dismissConnectionSheetViewAnimated:(BOOL)animated {
    _autoConnectDeadline = 0;
    [_connectionSheetView dismissPINPrompt];
    if (animated) {
        [UIView animateWithDuration:kCMOverlayOutSec
                              delay:0.0
                            options:UIViewAnimationOptionCurveEaseIn | UIViewAnimationOptionBeginFromCurrentState
                         animations:^{
            self->_connectionSheetView.alpha = 0.0;
        } completion:^(BOOL finished) {
            if (self.overlayCoordinator.current.kind != CMOverlayKindConnectionSheet) {
                self->_connectionSheetView.hidden = YES;
                self->_connectionSheetView.alpha = 1.0;
            }
        }];
    } else {
        _connectionSheetView.hidden = YES;
        _connectionSheetView.alpha = 1.0;
    }
}

- (void)presentDiagnosticsViewControllerAnimated:(BOOL)animated {
    [[CMDiagnosticLogger sharedLogger] recordMetalRenderAvgMs:_metalRenderer.averageRenderDurationMs];
    [self logDiag:CMDiagLogLevelInfo category:@"COMPAT" message:CMVersionSelfCheckLine()];
    CMDiagnosticsViewController *diagVC = [[CMDiagnosticsViewController alloc] init];
    diagVC.modalPresentationStyle = UIModalPresentationFullScreen;
    _diagnosticsVC = diagVC;
    [self presentViewController:diagVC animated:animated completion:nil];
}

- (void)closeDiagnosticsViewAnimated:(BOOL)animated {
    CMDiagnosticsViewController *vc = _diagnosticsVC;
    _diagnosticsVC = nil;
    if (vc && vc.presentingViewController) {
        [vc dismissViewControllerAnimated:animated completion:nil];
    }
}

- (void)presentOverlay:(CMOverlayKind)kind
             paramSlot:(CMTopParamSlot)slot
                  tool:(CMMonitorToolType)tool
              animated:(BOOL)animated {
    if (kind == CMOverlayKindNone) {
        [self dismissAllTransientOverlaysAnimated:animated];
        return;
    }
    // Clear a self-dismissed diagnostics modal before showing anything else.
    if (self.overlayCoordinator.current.kind == CMOverlayKindDiagnostics &&
        (_diagnosticsVC == nil || _diagnosticsVC.presentingViewController == nil)) {
        _diagnosticsVC = nil;
        [_overlayCoordinator reset];
    }
    _pendingOverlayAnimated = animated;
    switch (kind) {
        case CMOverlayKindParamEditor: {
            if (self.overlayCoordinator.current.kind == CMOverlayKindParamEditor &&
                self.overlayCoordinator.activeParamSlot == (NSInteger)slot) {
                return; // toggle is the caller's decision
            }
            [self configureParameterEditorForSlot:slot];
            _topBarView.activeSlot = slot;
            _parameterWheelView.alpha = 1.0;
            [_overlayCoordinator open:[CMOverlayState paramEditorStateWithSlot:(NSInteger)slot]];
            return;
        }
        case CMOverlayKindMiniConfig: {
            _activeMiniConfigTool = tool;
            if (self.overlayCoordinator.current.kind == CMOverlayKindMiniConfig) {
                if (self.overlayCoordinator.activeMiniConfigTool == (NSInteger)tool) {
                    [self relayoutMiniConfigBar];
                    return;
                }
                [_overlayCoordinator open:[CMOverlayState miniConfigStateWithTool:(NSInteger)tool]];
                return;
            }
            [_overlayCoordinator open:[CMOverlayState miniConfigStateWithTool:(NSInteger)tool]];
            return;
        }
        case CMOverlayKindGuideConfig: {
            if (self.overlayCoordinator.current.kind == CMOverlayKindGuideConfig) return;
            [_guideConfigPanel configureWithRenderConfig:_renderConfig];
            [_overlayCoordinator open:[CMOverlayState guideConfigState]];
            return;
        }
        case CMOverlayKindCameraExtras: {
            if (self.overlayCoordinator.current.kind == CMOverlayKindCameraExtras) return;
            [_cameraExtrasPanel configureWithCameraState:_lastCameraState
                                               connected:_isConnectedToCamera
                                           readOnlyProps:_readOnlyProps];
            [_overlayCoordinator open:[CMOverlayState cameraExtrasState]];
            return;
        }
        case CMOverlayKindQuickSettings: {
            if (self.overlayCoordinator.current.kind == CMOverlayKindQuickSettings) return;
            [self reloadQuickSettingsStrings];
            [_overlayCoordinator open:[CMOverlayState quickSettingsState]];
            return;
        }
        case CMOverlayKindConnectionSheet: {
            if (self.overlayCoordinator.current.kind == CMOverlayKindConnectionSheet) {
                _connectionSheetView.hidden = NO;
                _connectionSheetView.alpha = 1.0;
                return;
            }
            [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:NO]];
            return;
        }
        case CMOverlayKindDiagnostics: {
            if (self.overlayCoordinator.current.kind == CMOverlayKindDiagnostics) return;
            [_overlayCoordinator open:[CMOverlayState diagnosticsState]];
            return;
        }
        case CMOverlayKindNone:
        default:
            return;
    }
}

- (void)dismissOverlay:(CMOverlayKind)kind animated:(BOOL)animated {
    if (kind == CMOverlayKindNone) return;
    if (self.overlayCoordinator.current.kind != kind) return;
    _pendingOverlayAnimated = animated;
    [_overlayCoordinator dismiss:kind];
}

- (void)dismissAllTransientOverlaysAnimated:(BOOL)animated {
    _pendingOverlayAnimated = animated;
    CMOverlayState *cur = self.overlayCoordinator.current;
    if (cur.kind == CMOverlayKindNone) return;
    if (cur.kind == CMOverlayKindDiagnostics) {
        [self closeDiagnosticsViewAnimated:animated];
        [_overlayCoordinator reset];
        [self updateOverlayScrimVisibility];
        return;
    }
    [_overlayCoordinator dismissAll];
}

- (BOOL)isConnectionInProgress {
    return (_connectionPhase == CMConnectionPhaseConnecting ||
            _connectionPhase == CMConnectionPhaseAuthenticating ||
            _connectionPhase == CMConnectionPhaseNegotiating);
}

- (void)forwardCancelConnectionRequest {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidRequestCancelConnection:)]) {
        [self.controlDelegate monitorViewControllerDidRequestCancelConnection:self];
    }
}

- (void)forwardDisconnectRequest {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidRequestDisconnect:)]) {
        [self.controlDelegate monitorViewControllerDidRequestDisconnect:self];
    }
}

- (void)syncConnectionSheetDisconnectAvailability {
    BOOL liveSession = (_lastSessionState == CMSessionStateConnected ||
                        _lastSessionState == CMSessionStatePreviewing);
    BOOL connecting = (_connectionPhase == CMConnectionPhaseConnecting ||
                       _connectionPhase == CMConnectionPhaseAuthenticating ||
                       _connectionPhase == CMConnectionPhaseNegotiating);
    [_connectionSheetView setDisconnectAvailable:(liveSession && !connecting)];
}

- (BOOL)dismissTopOverlayAnimated:(BOOL)animated {
    CMOverlayState *cur = self.overlayCoordinator.current;
    if (cur.kind == CMOverlayKindNone) return NO;
    _pendingOverlayAnimated = animated;

    if (cur.kind == CMOverlayKindConnectionSheet) {
        BOOL connecting = [self isConnectionInProgress];
        if (cur.pinVisible) {
            [_connectionSheetView dismissPINPrompt];
            if (connecting) {
                [self forwardCancelConnectionRequest];
            }
            _pendingOverlayAnimated = NO;
            [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:NO]];
            return YES;
        }
        if (connecting) {
            [self forwardCancelConnectionRequest];
            [self dismissOverlay:CMOverlayKindConnectionSheet animated:animated];
            return YES;
        }
        [self dismissOverlay:CMOverlayKindConnectionSheet animated:animated];
        return YES;
    }
    if (cur.kind == CMOverlayKindDiagnostics) {
        [self dismissOverlay:CMOverlayKindDiagnostics animated:animated];
        return YES;
    }
    BOOL changed = [_overlayCoordinator dismissTop];
    return changed;
}

#pragma mark - Connection Sheet Presentation Wrappers

- (void)presentConnectionSheet {
    if (self.overlayCoordinator.current.kind == CMOverlayKindConnectionSheet) {
        _connectionSheetView.hidden = NO;
        _connectionSheetView.alpha = 1.0;
    } else {
        [self presentOverlay:CMOverlayKindConnectionSheet paramSlot:-1 tool:0 animated:YES];
    }
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidRequestRefreshDiscovery:)]) {
        [self.controlDelegate monitorViewControllerDidRequestRefreshDiscovery:self];
    }
}

- (void)dismissConnectionSheet {
    if (self.overlayCoordinator.current.kind == CMOverlayKindConnectionSheet) {
        [self dismissOverlay:CMOverlayKindConnectionSheet animated:YES];
    } else {
        [_connectionSheetView dismissPINPrompt];
        _connectionSheetView.hidden = YES;
        _connectionSheetView.alpha = 1.0;
    }
}

- (void)promptForPINOnHost:(NSString *)host
                      port:(uint16_t)port
                deviceName:(nullable NSString *)deviceName
              errorMessage:(nullable NSString *)errorMsg {
    if (self.overlayCoordinator.current.kind != CMOverlayKindConnectionSheet) {
        [self presentOverlay:CMOverlayKindConnectionSheet paramSlot:-1 tool:0 animated:YES];
    }
    _connectionSheetView.hidden = NO;
    _connectionSheetView.alpha = 1.0;
    _pendingOverlayAnimated = NO;
    [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:YES]];
    [_connectionSheetView presentPINPromptForHost:host port:port deviceName:deviceName errorMessage:errorMsg];
}

- (void)notifyPINAuthFailed:(nullable NSString *)message {
    _connectingCardActive = NO;
    _connectingCardHost = nil;
    _connectionPhase = CMConnectionPhaseIdle;
    _connectionStep = CMConnectionStepNone;
    [_connectionSheetView resetToIdle];
    if (self.overlayCoordinator.current.kind != CMOverlayKindConnectionSheet) {
        [self presentOverlay:CMOverlayKindConnectionSheet paramSlot:-1 tool:0 animated:YES];
    }
    _connectionSheetView.hidden = NO;
    _connectionSheetView.alpha = 1.0;
    _pendingOverlayAnimated = NO;
    [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:YES]];
    [_connectionSheetView presentPINPromptForHost:_connectionHost port:_connectionPort
                                      deviceName:_connectionDeviceName errorMessage:message ?: CML(@"conn.pin_invalid")];
}

- (void)notifyConnectionFailedWithReason:(NSString *)reason
                                    host:(nullable NSString *)host
                                    port:(uint16_t)port
                              deviceName:(nullable NSString *)deviceName {
    [self logDiag:CMDiagLogLevelError category:@"CONN"
          message:[NSString stringWithFormat:@"Connect failed (%@:%u): %@", host ?: @"", (unsigned)port, reason ?: @""]];
    _connectingCardActive = NO;
    _connectingCardHost = nil;
    _connectionPhase = CMConnectionPhaseError;
    _connectionStep = CMConnectionStepNone;
    if (self.overlayCoordinator.current.kind != CMOverlayKindConnectionSheet) {
        [self presentOverlay:CMOverlayKindConnectionSheet paramSlot:-1 tool:0 animated:YES];
    } else if (self.overlayCoordinator.isPinVisible) {
        _pendingOverlayAnimated = NO;
        [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:NO]];
    }
    // X-1: always close PIN modal first so the error banner and Retry/Re-pair are visible.
    [_connectionSheetView dismissPINPrompt];
    _connectionSheetView.hidden = NO;
    _connectionSheetView.alpha = 1.0;
    [_connectionSheetView showConnectionError:reason forHost:host port:port deviceName:deviceName];
    [self showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.conn_failed"), reason.length ? reason : @"--"] isError:YES];
}

- (void)notifyConnectionCancelled {
    _connectingCardActive = NO;
    _connectingCardHost = nil;
    _connectionHost = nil;
    _connectionDeviceName = nil;
    _connectionPort = 0;
    _connectionPhase = CMConnectionPhaseIdle;
    _connectionStep = CMConnectionStepNone;
    [_connectionSheetView dismissPINPrompt];
    [_connectionSheetView resetToIdle];
    if (self.overlayCoordinator.current.kind == CMOverlayKindConnectionSheet &&
        self.overlayCoordinator.isPinVisible) {
        _pendingOverlayAnimated = NO;
        [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:NO]];
    }
    [self showNonBlockingToast:CML(@"conn.cancelled") isError:NO];
}

- (void)updateConnectionPhase:(CMConnectionPhase)phase
                         step:(CMConnectionStep)step
                         host:(nullable NSString *)host
                         port:(uint16_t)port
                   deviceName:(nullable NSString *)deviceName {
    if (host.length > 0) _connectionHost = [host copy];
    if (port > 0) _connectionPort = port;
    if (deviceName.length > 0) _connectionDeviceName = [deviceName copy];
    _connectionPhase = phase;
    _connectionStep = step;

    BOOL connectingPhase = (phase == CMConnectionPhaseConnecting ||
                            phase == CMConnectionPhaseAuthenticating ||
                            phase == CMConnectionPhaseNegotiating);
    if (connectingPhase) {
        if (self.overlayCoordinator.current.kind != CMOverlayKindConnectionSheet) {
            [self presentOverlay:CMOverlayKindConnectionSheet paramSlot:-1 tool:0 animated:YES];
        } else if (self.overlayCoordinator.isPinVisible) {
            // PIN was submitted (or auto-paired): the PIN modal is no longer the active sub-state.
            _pendingOverlayAnimated = NO;
            [_overlayCoordinator open:[CMOverlayState connectionSheetStateWithPinVisible:NO]];
        }
        NSString *dispName = _connectionDeviceName.length ? _connectionDeviceName : (_connectionHost ?: @"");
        NSString *hostKey = _connectionHost ?: @"";
        if (!_connectingCardActive || ![_connectingCardHost isEqualToString:hostKey]) {
            _connectingCardActive = YES;
            _connectingCardHost = [hostKey copy];
            _connectionStartedAt = CACurrentMediaTime();
            [_connectionSheetView presentConnectingForHost:hostKey
                                                     port:_connectionPort
                                               deviceName:dispName
                                                     step:step];
        } else {
            NSTimeInterval elapsed = MAX(0.0, CACurrentMediaTime() - _connectionStartedAt);
            [_connectionSheetView updateConnectingStep:step elapsed:elapsed];
        }
    } else if (phase == CMConnectionPhaseIdle) {
        _connectingCardActive = NO;
        _connectingCardHost = nil;
        [_connectionSheetView resetToIdle];
    } else if (phase == CMConnectionPhaseError) {
        _connectingCardActive = NO;
        _connectingCardHost = nil;
    }
    [self syncConnectionSheetDisconnectAvailability];
}

- (void)setLocalNetworkHintVisible:(BOOL)visible {
    _localNetworkHintShown = visible;
    [_connectionSheetView setLocalNetworkHintVisible:visible];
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

- (void)applyStandbyTelemetryForSessionState:(CMSessionState)sessionState
                                     attempt:(NSInteger)attempt
                                       state:(CMCameraState *)state {
    CMCameraHUDTelemetry *t = [CMCameraHUDTelemetry defaultStandbyTelemetry];
    if (sessionState == CMSessionStateReconnecting) {
        t.connectionStatus = CMConnectionStatusReconnecting;
        t.deviceName = _lastKnownDeviceName.length ? _lastKnownDeviceName : CML(@"hud.no_camera");
    } else if (sessionState == CMSessionStateConnecting ||
               sessionState == CMSessionStateAuthenticating ||
               sessionState == CMSessionStateNegotiating) {
        t.connectionStatus = CMConnectionStatusConnecting;
        NSString *disp = _connectionDeviceName.length ? _connectionDeviceName
            : (_connectionHost.length ? _connectionHost : nil);
        if (disp.length == 0) disp = _lastKnownDeviceName;
        t.deviceName = disp.length ? disp : CML(@"hud.no_camera");
    } else {
        t.connectionStatus = CMConnectionStatusDisconnected;
        t.deviceName = CML(@"hud.no_camera");
    }
    t.reconnectAttempt = attempt;

    _scopeOverlayView.videoSize = CGSizeZero;
    self.decodedPicture = CGSizeZero;
    [self.view setNeedsLayout];
    BOOL wasConnected = _isConnectedToCamera;
    if (_isConnectedToCamera) {
        _isConnectedToCamera = NO;
        [self updateIdleTimerForConnectionState];
    }
    if (wasConnected && (sessionState == CMSessionStateDisconnected ||
                         sessionState == CMSessionStateIdle ||
                         sessionState == CMSessionStateError)) {
        [_metalRenderer releaseTransientResources];
    }
    if (self.overlayCoordinator.current.kind == CMOverlayKindCameraExtras) {
        [_cameraExtrasPanel configureWithCameraState:state connected:NO readOnlyProps:_readOnlyProps];
    }
    [self updateTelemetry:t];
}

- (void)updateWithCameraState:(CMCameraState *)state
                 sessionState:(CMSessionState)sessionState
                 networkRTTMs:(NSInteger)rttMs
                  bitrateMbps:(double)bitrateMbps
                  receivedFPS:(double)fps
             reconnectAttempt:(NSInteger)attempt {
    if (!state) return;
    _lastCameraState = state;
    _lastSessionState = sessionState;
    if (_cleanFeedActive && ![self cleanHoldStateMatches]) [_cleanHold cancelPending];

    // BUG-4: only Connected/Previewing carry a valid cameraState. For Idle/Disconnected/Error
    // (and during handshake / reconnect) show localized standby placeholders (未连接相机 / --)
    // instead of leaking CMCameraState defaults ("iPhone", 30fps, 1/8000, ISO 0 ...).
    BOOL hasLiveCameraState = (sessionState == CMSessionStateConnected || sessionState == CMSessionStatePreviewing);
    if (!hasLiveCameraState) {
        [self applyStandbyTelemetryForSessionState:sessionState attempt:attempt state:state];
        return;
    }
    NSString *liveName = state.deviceName.length ? state.deviceName : state.modelName;
    if (liveName.length > 0) _lastKnownDeviceName = [liveName copy];

    CMCameraHUDTelemetry *t = [[CMCameraHUDTelemetry alloc] init];
    t.connectionStatus = CMConnectionStatusConnected;

    NSString *name = liveName.length ? liveName : CML(@"hud.no_camera");
    if (state.slateName.length > 0 && ![CMBonjourDiscovery isSensitiveLabel:state.slateName]) {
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
    _shutterDisplayMode = state.shutterDisplayMode;
    if (state.shutterIsAngle && state.shutterAngle > 0.1f) {
        _cachedShutterAngle = state.shutterAngle;
    } else if (state.shutterSpeedDen > 0 && camFPS > 0.1) {
        _cachedShutterAngle = (camFPS / (double)state.shutterSpeedDen) * 360.0;
    }
    t.shutterText = [state formattedShutter];

    // Lens & zoom (100% dynamic single source of truth from CMCameraState; global scale display)
    _availableLenses = [state.availableLenses copy] ?: @[];
    CMCameraLens *activeLens = state.activeLens;
    float realZoom = (state.globalZoomFactor > 0.1f) ? state.globalZoomFactor : 1.0f;
    if (activeLens) {
        if (activeLens.isFront) {
            t.lensText = [NSString stringWithFormat:@"%@ %.2fx", CML(@"lens.front"), realZoom];
        } else if (activeLens.equivalentFocalLengthMm > 0) {
            t.lensText = [NSString stringWithFormat:@"%umm %.2fx", activeLens.equivalentFocalLengthMm, realZoom];
        } else {
            t.lensText = [NSString stringWithFormat:@"%@ %.2fx", activeLens.displayLabel, realZoom];
        }
    } else if (state.aperture > 0.1f) {
        t.lensText = [NSString stringWithFormat:@"%.2fx f/%.1f", realZoom, state.aperture];
    } else {
        t.lensText = [NSString stringWithFormat:@"%.2fx", realZoom];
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

    // Timecode & recording format subtitle (P2-1: real format/color space, no resolution guessing)
    t.isRecording = state.isRecording;
    t.timecodeText = [state formattedTimecode];
    NSString *resText = (state.videoWidth > 0 && state.videoHeight > 0)
        ? [NSString stringWithFormat:@"%u×%u", state.videoWidth, state.videoHeight]
        : @"--";
    NSString *csText = CMColorSpaceTextForValue(state.colorSpace);
    NSMutableString *formatSub = [NSMutableString stringWithFormat:@"%@ · %@",
                                  CML(state.isRecording ? @"hud.status.rec" : @"hud.status.stby"), resText];
    if (csText.length > 0) [formatSub appendFormat:@" · %@", csText];
    t.resolutionText = resText;
    t.formatSubtitle = formatSub;

    // P2-1 decode path telemetry (real negotiated codec / backend / decoder / audio)
    t.videoCodec = state.videoCodecText.length ? state.videoCodecText : @"--";
    t.decodeBackend = state.decodeBackend;
    t.decoderName = state.decoderName ?: @"";
    t.videoProfile = CMVideoProfileTextForCodec(state.activeVideoCodec);
    t.audioCodecName = @"Opus";
    t.audioSampleRate = 48000;
    t.audioChannels = state.audioChannels > 0 ? (NSInteger)state.audioChannels : 2;
    t.supportedVideoCodecs = state.supportedVideoCodecNames ?: @[];
    t.recordingColorSpace = state.colorSpace;
    t.isOpenGate = state.isOpenGate;
    t.codecBadgeText = t.videoCodec;
    t.colorSpaceBadgeText = csText;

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

    // P1-11: safe-area geometry uses the visible video rect (AspectFit) inside the viewport.
    CGSize requested = CGSizeMake(state.videoWidth, state.videoHeight);
    if (self.decodedPicture.width <= 0 && !CGSizeEqualToSize(requested, _scopeOverlayView.videoSize)) {
        _scopeOverlayView.videoSize = requested;
        [self.view setNeedsLayout];
    }

    // P1-13 rule 11: UI readback protection while zoom interaction / settle / pending target is active.
    _rightControlRail.suppressZoomReadback = _zoomTargetAuthoritative;
    if (!_zoomTargetAuthoritative && state.globalZoomFactor > 0.1f) _cachedZoomFactor = state.globalZoomFactor;
    [_rightControlRail syncWithCameraState:state];

    // P1-14: keep an open parameter editor in sync with camera readback (unless dragging).
    if (self.overlayCoordinator.current.kind == CMOverlayKindParamEditor) {
        CMTopParamSlot slot = (CMTopParamSlot)self.overlayCoordinator.activeParamSlot;
        if (slot == CMTopParamSlotISO) {
            if (state.hasIsoRange) {
                [_parameterWheelView syncISOStateFromCamera:state];
            } else if (!_parameterWheelView.isDragging) {
                [_parameterWheelView showRangeUnavailableForSlot:CMTopParamSlotISO];
            }
        } else if (slot == CMTopParamSlotWB) {
            if (state.hasWBRange) {
                [_parameterWheelView syncWBStateFromCamera:state];
            } else if (!_parameterWheelView.isDragging) {
                [_parameterWheelView showRangeUnavailableForSlot:CMTopParamSlotWB];
            }
            [_parameterWheelView syncTintStateFromCamera:state];
        } else if (slot == CMTopParamSlotLens && !_zoomTargetAuthoritative && !_parameterWheelView.isDragging) {
            [_parameterWheelView syncLensStateFromCamera:state isLensLocked:_isLensLocked];
        }
    }

    // P2-4: refresh camera extras panel from latest camera state.
    if (self.overlayCoordinator.current.kind == CMOverlayKindCameraExtras) {
        [_cameraExtrasPanel configureWithCameraState:state connected:nowConnected readOnlyProps:_readOnlyProps];
    }

    [self updateTelemetry:t];
}

- (void)setLensLocked:(BOOL)locked {
    _isLensLocked = locked;
    if (_lastCameraState && self.overlayCoordinator.current.kind == CMOverlayKindParamEditor &&
        self.overlayCoordinator.activeParamSlot == CMTopParamSlotLens && !_parameterWheelView.isDragging) {
        [_parameterWheelView syncLensStateFromCamera:_lastCameraState isLensLocked:_isLensLocked];
    }
}

- (void)setZoomTargetAuthoritative:(BOOL)authoritative {
    [self setZoomTargetAuthoritative:authoritative minGlobalZoom:_zoomEffectiveMinGlobalZoom maxGlobalZoom:_zoomEffectiveMaxGlobalZoom];
}

- (void)setZoomTargetAuthoritative:(BOOL)authoritative
                     minGlobalZoom:(float)minZoom
                     maxGlobalZoom:(float)maxZoom {
    BOOL was = _zoomTargetAuthoritative;
    _zoomTargetAuthoritative = authoritative;
    _rightControlRail.suppressZoomReadback = authoritative;
    if (minZoom > 0.05f) _zoomEffectiveMinGlobalZoom = minZoom;
    if (maxZoom > 0.05f) _zoomEffectiveMaxGlobalZoom = maxZoom;
    if (was && !authoritative) {
        // Protection released: adopt camera readback for rail + open lens editor once.
        if (_lastCameraState) {
            [_rightControlRail syncWithCameraState:_lastCameraState];
            if (self.overlayCoordinator.current.kind == CMOverlayKindParamEditor &&
                self.overlayCoordinator.activeParamSlot == CMTopParamSlotLens &&
                !_parameterWheelView.isDragging) {
                [_parameterWheelView syncLensStateFromCamera:_lastCameraState isLensLocked:_isLensLocked];
            }
        }
    }
}

- (void)updateReadOnlyProps:(NSSet<NSNumber *> *)readOnlyProps {
    NSSet<NSNumber *> *newSet = [readOnlyProps copy] ?: [NSSet set];
    BOOL changed = ![_readOnlyProps isEqualToSet:newSet];
    _readOnlyProps = newSet;
    if (changed && self.overlayCoordinator.current.kind == CMOverlayKindCameraExtras) {
        [_cameraExtrasPanel configureWithCameraState:_lastCameraState connected:_isConnectedToCamera readOnlyProps:_readOnlyProps];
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
            [CMPreferences setPreviewProfile:activeProfile];
            [CMPreferences savePersistedPreferences];
        } else {
            NSString *msg = [NSString stringWithFormat:CML(@"toast.preview_switch_failed"), reason.length ? reason : @"--"];
            [self showNonBlockingToast:msg isError:YES];
        }
    });
}

- (void)updateTelemetry:(CMCameraHUDTelemetry *)telemetry {
    if (!telemetry) return;
    _currentTelemetry = telemetry;
    CGFloat border = telemetry.connectionStatus == CMConnectionStatusConnected && telemetry.isRecording ? 4.0 : 0.0;
    if (self.view.layer.borderWidth != border) self.view.layer.borderWidth = border;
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
    [self syncConnectionSheetDisconnectAvailability];
}

- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB {
    [_bottomToolbarView updateAudioLevelLeftDB:leftDB rightDB:rightDB peakLeftDB:peakLeftDB peakRightDB:peakRightDB];
}

- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras {
    [_connectionSheetView updateDiscoveredCameras:cameras];
    if (!_autoConnectDeadline || CACurrentMediaTime() > _autoConnectDeadline ||
        self.overlayCoordinator.current.kind != CMOverlayKindConnectionSheet ||
        self.overlayCoordinator.current.pinVisible || [self isConnectionInProgress]) return;
    NSString *host = [CMPreferences lastCameraHost];
    NSString *key = [[NSUserDefaults standardUserDefaults] stringForKey:@"CM_LastServiceKey"];
    for (CMDiscoveredCameraItem *item in cameras) {
        if (!item.online || !item.previouslyPaired || ![item.host isEqualToString:host]) continue;
        // Pre-upgrade records have no service ID. Require a matching camera name or model too.
        BOOL matches = key.length ? [item.serviceKey isEqualToString:key] :
            ([item.modelName isEqualToString:[CMPreferences lastCameraModelName]] ||
             [item.name isEqualToString:[CMPreferences lastCameraDeviceName]] ||
             [item.modelName isEqualToString:[CMPreferences lastCameraDeviceName]]);
        if (!matches) continue;
        _autoConnectDeadline = 0;
        [self.controlDelegate monitorViewController:self didRequestConnectHost:item.host port:item.port
                                         deviceName:item.name pin:[CMConnectionSheetView savedPINForHost:item.host]];
        break;
    }
}

#pragma mark - P1-14 Write Failure Toast / Rollback

- (void)rollbackOpenEditorToCameraState {
    CMCameraState *st = _lastCameraState;
    if (!st) return;
    BOOL liveState = (_lastSessionState == CMSessionStateConnected || _lastSessionState == CMSessionStatePreviewing);
    if (liveState && self.overlayCoordinator.current.kind == CMOverlayKindParamEditor && !_parameterWheelView.isDragging) {
        CMTopParamSlot slot = (CMTopParamSlot)self.overlayCoordinator.activeParamSlot;
        if (slot == CMTopParamSlotISO) {
            if (st.hasIsoRange) [_parameterWheelView syncISOStateFromCamera:st];
            else [_parameterWheelView showRangeUnavailableForSlot:CMTopParamSlotISO];
        } else if (slot == CMTopParamSlotWB) {
            if (st.hasWBRange) [_parameterWheelView syncWBStateFromCamera:st];
            else [_parameterWheelView showRangeUnavailableForSlot:CMTopParamSlotWB];
            [_parameterWheelView syncTintStateFromCamera:st];
        } else if (slot == CMTopParamSlotShutter) {
            [self configureParameterEditorForSlot:CMTopParamSlotShutter];
        }
    }
    if (self.overlayCoordinator.current.kind == CMOverlayKindCameraExtras) {
        [_cameraExtrasPanel configureWithCameraState:st connected:liveState readOnlyProps:_readOnlyProps];
    }
    // Refresh HUD caches/labels from camera state WITHOUT touching session state (X-8 fixed).
    // When not connected this routes to the localized standby display (BUG-4).
    [self updateWithCameraState:st
                   sessionState:_lastSessionState
                   networkRTTMs:_currentTelemetry.networkRTTMs
                    bitrateMbps:_currentTelemetry.bitrateMbps
                    receivedFPS:_currentTelemetry.receivedFPS
               reconnectAttempt:_currentTelemetry.reconnectAttempt];
}

- (void)notifyParameterWriteFailedWithInfo:(CMWriteFailureInfo *)info {
    if (!info) return;
    [self logDiag:CMDiagLogLevelWarn category:@"CTRL"
          message:[NSString stringWithFormat:@"Write failed param=%@ target=%@ code=%ld status=%d reason=%@",
                   info.paramKey ?: @"--",
                   info.targetValue ? CMFormatParameterNumber(info.targetValue.doubleValue) : @"--",
                   (long)info.errorCode, info.statusCode, info.reason ?: @""]];

    NSString *name = CMLocalizedParamName(info.paramKey);
    NSString *target = info.targetValue ? CMFormatParameterNumber(info.targetValue.doubleValue) : @"--";
    NSString *minS = info.rangeMin ? CMFormatParameterNumber(info.rangeMin.doubleValue) : @"--";
    NSString *maxS = info.rangeMax ? CMFormatParameterNumber(info.rangeMax.doubleValue) : @"--";
    NSString *message = nil;
    switch (info.errorCode) {
        case CMWriteErrorCodeOutOfRange:
        case CMWriteErrorCodeInvalidValue:
            message = [NSString stringWithFormat:CML(@"toast.param_write_failed_range"), name, target, minS, maxS];
            break;
        case CMWriteErrorCodeReadOnly:
            message = [NSString stringWithFormat:CML(@"toast.param_write_failed_readonly"), name];
            break;
        case CMWriteErrorCodeTimeout:
            message = [info.paramKey isEqualToString:@"focus"] ? CML(@"toast.focus_unconfirmed")
                : [NSString stringWithFormat:CML(@"toast.param_write_failed_timeout"), name, target];
            break;
        case CMWriteErrorCodeDisconnected:
        case CMWriteErrorCodeSendFailed:
        case CMWriteErrorCodeUnknown:
        default:
            message = [NSString stringWithFormat:CML(@"toast.param_write_failed"),
                       info.reason.length ? info.reason : (info.paramKey ?: @"--")];
            break;
    }
    [self showNonBlockingToast:message isError:YES];
    if (![info.paramKey isEqualToString:@"focus"]) [self rollbackOpenEditorToCameraState];
}

- (void)notifyParameterWriteFailedWithReason:(NSString *)reason
                                 revertState:(nullable CMCameraState *)trueState {
    [self logDiag:CMDiagLogLevelWarn category:@"CTRL"
          message:[NSString stringWithFormat:@"Param write failed: %@", reason ?: @""]];
    [self showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.param_write_failed"), reason ?: @"--"] isError:YES];
    if (trueState) {
        _lastCameraState = trueState;
        [self rollbackOpenEditorToCameraState];
    }
}

- (void)showNonBlockingToast:(NSString *)message isError:(BOOL)isError {
    if (message.length == 0) return;
    dispatch_async(dispatch_get_main_queue(), ^{
        self->_toastBannerLabel.text = message;
        self->_toastBannerLabel.backgroundColor = isError ? [CMTheme recordRedColor] : [CMTheme surfaceHighlightColor];
        self->_toastBannerLabel.textColor = [CMTheme textPrimaryColor];
        self->_toastBannerLabel.hidden = NO;
        self->_toastBannerLabel.alpha = 1.0;
        [NSObject cancelPreviousPerformRequestsWithTarget:self selector:@selector(hideToastBanner) object:nil];
        [self performSelector:@selector(hideToastBanner) withObject:nil afterDelay:[message isEqualToString:CML(@"clean.record_hint")] ? 5.0 : 2.4];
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
    if (![NSThread isMainThread]) {
        dispatch_async(dispatch_get_main_queue(), ^{ [self updateDiagnosticSnapshot:snapshot]; });
        return;
    }
    CGSize stream = CGSizeMake(snapshot.videoWidth, snapshot.videoHeight);
    if (stream.width > 0 && stream.height > 0 && !CGSizeEqualToSize(stream, self.decodedPicture)) {
        self.decodedPicture = stream;
        _scopeOverlayView.videoSize = stream;
        [self.view setNeedsLayout];
    }
    if (snapshot.metalRenderAvgMs <= 0.001) {
        snapshot.metalRenderAvgMs = _metalRenderer.averageRenderDurationMs;
    }
    [[CMDiagnosticLogger sharedLogger] updateSnapshot:snapshot];
}

- (BOOL)attemptAutoConnectLastCameraIfEnabled {
    // Never cover another online camera with a modal for an unverified cached endpoint.
    if (!_autoConnectEnabled || ![CMPreferences lastCameraHost].length) return NO;
    _autoConnectDeadline = CACurrentMediaTime() + 15.0;
    return YES;
}

#pragma mark - LUT Loading / Import (P1-15, X-10)

- (BOOL)loadLUTAtPath:(NSString *)filePath error:(NSError * _Nullable __autoreleasing *)error {
    BOOL ok = [_metalRenderer loadCubeLUTAtPath:filePath error:error];
    if (ok) {
        _renderConfig.lutEnabled = YES;
        [CMPreferences setLutName:[filePath lastPathComponent]];
        [self savePersistedPreferences];
        [self syncAllViewsWithRenderConfig];
    }
    return ok;
}

- (void)restoreLastLUTIfNeeded {
    if (!_renderConfig.lutEnabled) return;
    NSString *lutName = [CMPreferences lutName];
    if (lutName.length == 0) {
        _renderConfig.lutEnabled = NO;
        return;
    }
    NSString *match = nil;
    for (NSString *p in [self discoverLocalCubeLUTPaths]) {
        if ([[p lastPathComponent] isEqualToString:lutName]) { match = p; break; }
    }
    if (!match || ![_metalRenderer loadCubeLUTAtPath:match error:nil]) {
        [self logDiag:CMDiagLogLevelInfo category:@"LUT"
              message:[NSString stringWithFormat:@"last LUT %@ unavailable; lutEnabled reset", lutName]];
        _renderConfig.lutEnabled = NO;
    }
}

- (void)presentLUTImporter {
    // UIDocumentPickerViewController old init is available iOS 8+ and still functional on iOS 14+.
    UIDocumentPickerViewController *picker = [[UIDocumentPickerViewController alloc] initWithDocumentTypes:@[@"public.data"]
                                                                                                   inMode:UIDocumentPickerModeImport];
    picker.delegate = self;
    picker.modalPresentationStyle = UIModalPresentationFormSheet;
    [self presentViewController:picker animated:YES completion:nil];
}

- (void)documentPicker:(UIDocumentPickerViewController *)controller didPickDocumentAtURL:(NSURL *)url {
    [self handleImportedLUTURL:url];
}

- (void)documentPicker:(UIDocumentPickerViewController *)controller didPickDocumentsAtURLs:(NSArray<NSURL *> *)urls {
    [self handleImportedLUTURL:urls.firstObject];
}

- (void)documentPickerWasCancelled:(UIDocumentPickerViewController *)controller {
    // no-op
}

- (void)handleImportedLUTURL:(NSURL *)url {
    if (!url) return;
    BOOL scoped = [url startAccessingSecurityScopedResource];
    NSFileManager *fm = [NSFileManager defaultManager];
    NSString *docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES).firstObject;
    NSString *lutDir = [docs stringByAppendingPathComponent:@"LUTs"];
    [fm createDirectoryAtPath:lutDir withIntermediateDirectories:YES attributes:nil error:nil];
    NSString *name = url.lastPathComponent ?: @"imported.cube";
    NSString *dst = [lutDir stringByAppendingPathComponent:name];
    if ([fm fileExistsAtPath:dst]) [fm removeItemAtPath:dst error:nil];
    NSError *copyErr = nil;
    BOOL copied = [fm copyItemAtPath:url.path toPath:dst error:&copyErr];
    if (scoped) [url stopAccessingSecurityScopedResource];
    if (!copied) {
        [self logDiag:CMDiagLogLevelWarn category:@"LUT"
              message:[NSString stringWithFormat:@"import copy failed: %@", copyErr.localizedDescription ?: @"--"]];
        [self showNonBlockingToast:CML(@"toast.lut_not_loaded") isError:YES];
        return;
    }
    NSError *loadErr = nil;
    if (![self loadLUTAtPath:dst error:&loadErr]) {
        [self logDiag:CMDiagLogLevelWarn category:@"LUT"
              message:[NSString stringWithFormat:@"import load failed: %@", loadErr.localizedDescription ?: @"--"]];
        [self showNonBlockingToast:CML(@"toast.lut_not_loaded") isError:YES];
    }
}

#pragma mark - Render Config Sync (P1-9 clean copy)

- (void)syncAllViewsWithRenderConfig {
    CMRenderConfig effective = _cleanFeedActive ? CMRenderConfigCleanFeedCopy(_renderConfig) : _renderConfig;
    _metalRenderer.config = effective;
    [_bottomToolbarView syncWithRenderConfig:_renderConfig];
    [_scopeOverlayView applyRenderConfig:effective];
}

#pragma mark - Viewport Gestures (Clean Feed, 1:1 Focus Zoom, Pinch/Pan)

// Use the exact screen-to-sensor transform used by Metal, including pan,
// rotation and mirroring. Letterbox taps never become edge focus requests.
- (BOOL)cameraPointAt:(CGPoint)loc result:(CGPoint *)point {
    if (_lastSessionState != CMSessionStatePreviewing) return NO;
    CGSize v = self.decodedPicture, b = _viewportView.bounds.size;
    if (v.width <= 0 || v.height <= 0) v = _scopeOverlayView.videoSize;
    if (b.width <= 0 || b.height <= 0 || v.width <= 0 || v.height <= 0) return NO;
    float uv[16];
    CMBuildUVTransformColumns(uv, v.width, v.height, b.width, b.height,
        _renderConfig.rotation, _renderConfig.mirrorHorizontal, _renderConfig.flipVertical,
        _renderConfig.zoomScale, _renderConfig.panOffset.x, _renderConfig.panOffset.y);
    CGFloat x = loc.x / b.width - .5, y = loc.y / b.height - .5;
    *point = CGPointMake(.5 + uv[0]*x + uv[4]*y + uv[12], .5 + uv[1]*x + uv[5]*y + uv[13]);
    return point->x >= 0 && point->x <= 1 && point->y >= 0 && point->y <= 1;
}

- (void)cancelCleanHold:(NSNotification *)note {
    [_enterCleanTap clearTapHistory];
    [_cleanHold cancelPending];
}

- (BOOL)cleanHoldStateMatches {
    return _lastSessionState == CMSessionStatePreviewing && _lastCameraState &&
        _cleanHold.stopping == _lastCameraState.isRecording &&
        _holdPaused == _lastCameraState.isRecordingPaused &&
        _holdStartSeconds == _lastCameraState.recordingStartSystemSeconds;
}

- (BOOL)armCleanHold:(NSUInteger)count at:(CGPoint)loc {
    if (!_cleanFeedActive || self.overlayCoordinator.current.kind != CMOverlayKindNone ||
        _lastSessionState != CMSessionStatePreviewing || !_lastCameraState) return NO;
    _cleanHold.stopping = _lastCameraState.isRecording;
    _holdPaused = _lastCameraState.isRecordingPaused;
    _holdStartSeconds = _lastCameraState.recordingStartSystemSeconds;
    CGPoint point;
    return count == 3 || [self cameraPointAt:loc result:&point];
}

- (void)completeCleanHold:(NSUInteger)count at:(CGPoint)loc {
    if (!_cleanFeedActive || self.overlayCoordinator.current.kind != CMOverlayKindNone ||
        ![self cleanHoldStateMatches]) return;
    if (count == 3) {
        if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:setRecording:)]) {
            [self.controlDelegate monitorViewController:self setRecording:!_cleanHold.stopping];
        }
    } else {
        CGPoint point;
        if ([self cameraPointAt:loc result:&point] &&
            [self.controlDelegate respondsToSelector:@selector(monitorViewController:didTapFocusAtNormalizedPoint:)]) {
            [self.controlDelegate monitorViewController:self didTapFocusAtNormalizedPoint:point];
        }
    }
}

- (void)handleViewportSingleTap:(UITapGestureRecognizer *)gr {
    if (_bottomToolbarView.paletteOpen) { _bottomToolbarView.paletteOpen=NO; return; }
    if ([self dismissTopOverlayAnimated:YES]) return;
    if (_cleanFeedActive) { [self toggleCleanFeed]; return; }
    CGPoint loc = [gr locationInView:_viewportView], point;
    if (![self cameraPointAt:loc result:&point]) return;
    if (![self.controlDelegate respondsToSelector:@selector(monitorViewController:didTapFocusAtNormalizedPoint:)]) return;
    [self.controlDelegate monitorViewController:self didTapFocusAtNormalizedPoint:point];
    [self showFocusTarget:loc];
    [self fadeTouchAFReticleAfterDelay:0.55];
}

- (void)showFocusTarget:(CGPoint)loc {
    _reticleGeneration++;
    [_touchAFReticleView.layer removeAllAnimations];
    _touchAFReticleView.center = loc;
    _touchAFReticleView.hidden = NO;
    _touchAFReticleView.alpha = 1;
    _touchAFReticleView.transform = CGAffineTransformMakeScale(1.22, 1.22);
    [UIView animateWithDuration:0.16 animations:^{
        self->_touchAFReticleView.transform = CGAffineTransformIdentity;
    }];
}

// Setting the renderer config already requests a draw. Submit at most one
// transform per refresh instead of also redrawing on a second periodic link.
- (void)applyViewport {
    _viewportDirty = NO;
    CMRenderConfig effective = _cleanFeedActive ? CMRenderConfigCleanFeedCopy(_renderConfig) : _renderConfig;
    _metalRenderer.config = effective;
    [_scopeOverlayView updateViewport:effective];
    [_bottomToolbarView syncWithRenderConfig:_renderConfig];
}

- (void)cancelViewportReturn {
    [_viewportLink invalidate];
    _viewportLink = nil;
    _returnStartTime = 0;
    if (_viewportDirty) [self applyViewport];
}

- (void)requestViewportFrame {
    _viewportDirty = YES;
    if (_viewportLink) return;
    _viewportLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(stepViewport:)];
    _viewportLink.preferredFramesPerSecond = 120;
    [_viewportLink addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
}

- (void)stepViewport:(CADisplayLink *)link {
    if (link != _viewportLink) return;
    if (_returnStartTime > 0) {
        double duration = _returnStartZoom < 1.1 ? .105 : .19;
        double t = MIN(1,MAX(0,(link.targetTimestamp-_returnStartTime)/duration));
        double left = (1-t)*(1-t)*(1-t);
        _renderConfig.zoomScale = 1+(_returnStartZoom-1)*left;
        _renderConfig.panOffset = CGPointMake(_returnStartPan.x*left,_returnStartPan.y*left);
        if (t >= 1) _returnStartTime = 0;
    }
    [self applyViewport];
    if (_returnStartTime == 0) [self cancelViewportReturn];
}

- (void)returnToNativeScale {
    if (_renderConfig.zoomScale <= 1.001f || UIAccessibilityIsReduceMotionEnabled()) {
        _viewportDirty = NO;
        [self cancelViewportReturn];
        _renderConfig.zoomScale = 1;
        _renderConfig.panOffset = CGPointZero;
        [self applyViewport];
        return;
    }
    _returnStartTime = CACurrentMediaTime();
    _returnStartZoom = _renderConfig.zoomScale;
    _returnStartPan = _renderConfig.panOffset;
    [self requestViewportFrame];
}

- (void)handleViewportDoubleTap:(UITapGestureRecognizer *)gr {
    BOOL reversing = _returnStartTime > 0;
    [self cancelViewportReturn];
    if (!reversing && _renderConfig.zoomScale > 1.05f) {
        [self returnToNativeScale];
        return;
    }
    CGPoint loc = [gr locationInView:_viewportView];
    CGFloat nx = loc.x / MAX(1, _viewportView.bounds.size.width) - .5;
    CGFloat ny = loc.y / MAX(1, _viewportView.bounds.size.height) - .5;
    _renderConfig.zoomScale = 2;
    _renderConfig.panOffset = [self clampedPanOffset:CGPointMake(nx*.5,ny*.5) forZoom:2];
    [self applyViewport];
}

- (void)handleViewportPinch:(UIPinchGestureRecognizer *)gr {
    if (gr.state == UIGestureRecognizerStateBegan) {
        [self cancelViewportReturn];
        _pinchStartScale = _renderConfig.zoomScale;
    } else if (gr.state == UIGestureRecognizerStateChanged) {
        float next = fmaxf(1, fminf(4, _pinchStartScale * gr.scale));
        if (_renderConfig.zoomScale == next) return;
        _renderConfig.zoomScale = next;
        _renderConfig.panOffset = [self clampedPanOffset:_renderConfig.panOffset forZoom:next];
        [self requestViewportFrame];
    } else if (_renderConfig.zoomScale < 1.08f) {
        [self returnToNativeScale];
    }
}

- (void)handleViewportPan:(UIPanGestureRecognizer *)gr {
    if (_renderConfig.zoomScale <= 1.05f) return;
    if (gr.state == UIGestureRecognizerStateBegan) {
        [self cancelViewportReturn];
    } else if (gr.state == UIGestureRecognizerStateChanged) {
        CGPoint tr = [gr translationInView:_viewportView];
        [gr setTranslation:CGPointZero inView:_viewportView];
        CGFloat dx = -(tr.x / MAX(1, _viewportView.bounds.size.width)) / _renderConfig.zoomScale;
        CGFloat dy = -(tr.y / MAX(1, _viewportView.bounds.size.height)) / _renderConfig.zoomScale;
        CGPoint next = CGPointMake(_renderConfig.panOffset.x + dx, _renderConfig.panOffset.y + dy);
        _renderConfig.panOffset = [self clampedPanOffset:next forZoom:_renderConfig.zoomScale];
        [self requestViewportFrame];
    }
}

// X-7: long-press shows the AF reticle; focus POI is confirmed on finger-up and cancelled when
// the finger moves beyond the threshold or the gesture is cancelled (never fired during pan).
- (void)handleViewportLongPressAF:(UILongPressGestureRecognizer *)gr {
    if (gr.state == UIGestureRecognizerStateBegan) {
        if (self.overlayCoordinator.current.kind != CMOverlayKindNone) {
            [self dismissTopOverlayAnimated:YES];
            _longPressAFActive = NO;
            return;
        }
        if (_cleanFeedActive) {
            _longPressAFActive = NO;
            return;
        }
        CGPoint loc = [gr locationInView:_viewportView];
        _longPressAFActive = [self cameraPointAt:loc result:&_longPressAFNormalizedPoint];
        if (_longPressAFActive) [self showFocusTarget:loc];
    } else if (gr.state == UIGestureRecognizerStateChanged) {
        // Movement after recognition beyond the threshold cancels the POI confirmation.
        if (!_longPressAFActive) return;
        CGPoint loc = [gr locationInView:_viewportView];
        if (hypot(loc.x - _touchAFReticleView.center.x, loc.y - _touchAFReticleView.center.y) > 24.0) {
            _longPressAFActive = NO;
            [self fadeTouchAFReticleAfterDelay:0.05];
        }
    } else if (gr.state == UIGestureRecognizerStateEnded) {
        if (!_longPressAFActive) return;
        _longPressAFActive = NO;
        if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didTapFocusAtNormalizedPoint:)]) {
            [self.controlDelegate monitorViewController:self didTapFocusAtNormalizedPoint:_longPressAFNormalizedPoint];
        }
        [self fadeTouchAFReticleAfterDelay:0.45];
    } else if (gr.state == UIGestureRecognizerStateCancelled || gr.state == UIGestureRecognizerStateFailed) {
        _longPressAFActive = NO;
        [self fadeTouchAFReticleAfterDelay:0.05];
    }
}

- (void)fadeTouchAFReticleAfterDelay:(NSTimeInterval)delay {
    NSUInteger generation = _reticleGeneration;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s || generation != s->_reticleGeneration || s->_longPressAFActive) return;
        [UIView animateWithDuration:0.25 animations:^{
            s->_touchAFReticleView.alpha = 0.0;
        } completion:^(BOOL done) {
            if (generation == s->_reticleGeneration && !s->_longPressAFActive) s->_touchAFReticleView.hidden = YES;
        }];
    });
}

- (BOOL)canEnterCleanFromTap {
    CMOverlayKind kind = self.overlayCoordinator.current.kind;
    return !_cleanFeedActive && !self.presentedViewController &&
           (kind == CMOverlayKindNone || kind == CMOverlayKindParamEditor || kind == CMOverlayKindMiniConfig);
}

- (BOOL)gestureRecognizer:(UIGestureRecognizer *)gr shouldReceiveTouch:(UITouch *)touch {
    return gr != _enterCleanTap || [self canEnterCleanFromTap];
}

- (void)enterCleanFromTap:(CMThreeFingerDoubleTap *)gr {
    if (gr.state == UIGestureRecognizerStateEnded && [self canEnterCleanFromTap]) {
        [self toggleCleanFeed];
    }
}

- (BOOL)gestureRecognizerShouldBegin:(UIGestureRecognizer *)gestureRecognizer {
    if ([gestureRecognizer isKindOfClass:[UIPanGestureRecognizer class]]) {
        return (_renderConfig.zoomScale > 1.05f);
    }
    if ([gestureRecognizer isKindOfClass:[UILongPressGestureRecognizer class]]) {
        if (_cleanFeedActive) return NO;
        if (self.overlayCoordinator.current.kind != CMOverlayKindNone) return NO;
        return YES;
    }
    return YES;
}

- (BOOL)gestureRecognizer:(UIGestureRecognizer *)gestureRecognizer
shouldRecognizeSimultaneouslyWithGestureRecognizer:(UIGestureRecognizer *)otherGestureRecognizer {
    return NO;
}

- (CGPoint)clampedPanOffset:(CGPoint)offset forZoom:(float)zoom {
    CGFloat maxOff = MAX(0.0, 0.5 - (0.5 / MAX(1.0f, zoom)));
    return CGPointMake(MAX(-maxOff, MIN(maxOff, offset.x)),
                       MAX(-maxOff, MIN(maxOff, offset.y)));
}

#pragma mark - P1-9 Clean Feed (Full-Screen Contain, No Aux Layers)

- (void)finishZoomInteractionIfNeeded {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidRequestFinishZoomInteraction:)]) {
        [self.controlDelegate monitorViewControllerDidRequestFinishZoomInteraction:self];
    }
}

- (NSTimeInterval)cleanResizeDuration {
    CGSize normal = [self normalViewportFrameForBounds:self.view.bounds].size;
    CGSize full = self.view.bounds.size;
    if (normal.width <= 0 || normal.height <= 0 || UIAccessibilityIsReduceMotionEnabled()) return 0;
    CGFloat scale = MIN(full.width / normal.width, full.height / normal.height);
    return scale > 1.03 ? kCMCleanViewportSec : 0;
}

- (void)toggleCleanFeed {
    _bottomToolbarView.paletteOpen=NO;
    __weak typeof(self) weakSelf = self;

    if (!_cleanFeedActive) {
        // P0-1: entering clean feed dismisses every transient overlay first.
        [self dismissAllTransientOverlaysAnimated:NO];
        // Ensure the parameter editor (which may be playing its 180ms close morph) is fully
        // invisible in clean mode; alpha is restored when the editor next opens.
        _parameterWheelView.alpha = 0.0;
        [self finishZoomInteractionIfNeeded];

        _cleanFeedActive = YES;
        [_enterCleanTap clearTapHistory];
        _enterCleanTap.enabled = NO;
        _cleanHold.enabled = YES;
        NSUserDefaults *defaults = [NSUserDefaults standardUserDefaults];
        if (![defaults boolForKey:@"CM_CleanHoldHintSeen"]) {
            [self showNonBlockingToast:CML(@"clean.record_hint") isError:NO];
            [defaults setBool:YES forKey:@"CM_CleanHoldHintSeen"];
        }
        [self layoutInfoBand:[self workspaceForBounds:self.view.bounds]];
        _longPressAFActive = NO;
        _touchAFReticleView.hidden = YES;

        // P1-9: no auxiliary layers are drawn while clean; renderer uses clean config copy
        // (disables peaking/zebra/falseColor/guides/matte/scopes but keeps LUT + transform).
        [_scopeOverlayView.layer removeAllAnimations];
        _scopeOverlayView.hidden = YES;
        CMRenderConfig cleanCfg = CMRenderConfigCleanFeedCopy(_renderConfig);
        [_metalRenderer setConfig:cleanCfg animated:NO];
        [_scopeOverlayView applyRenderConfig:cleanCfg];

        CGRect fullBounds = self.view.bounds;
        [_metalRenderer updateDrawableSize:fullBounds.size contentScale:[UIScreen mainScreen].scale];

        // Viewport/preview layers animate to full screen over 240ms (AspectFit contain).
        [UIView animateWithDuration:[self cleanResizeDuration]
                              delay:0.0
                            options:UIViewAnimationOptionCurveEaseInOut | UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                         animations:^{
            __strong typeof(weakSelf) s = weakSelf;
            if (!s) return;
            s->_viewportView.frame = fullBounds;
            s->_scopeOverlayView.frame = fullBounds;
        } completion:nil];

        // HUD fades out over 200ms, then becomes hidden + non-interactive.
        [UIView animateWithDuration:kCMCleanFadeSec
                              delay:0.0
                            options:UIViewAnimationOptionCurveEaseOut | UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                         animations:^{
            __strong typeof(weakSelf) s = weakSelf;
            if (!s) return;
            s->_topBarView.alpha = 0.0;
            s->_bottomToolbarView.alpha = 0.0;
            s->_rightControlRail.alpha = 0.0;
        } completion:^(BOOL finished) {
            __strong typeof(weakSelf) s = weakSelf;
            if (!s || !s->_cleanFeedActive) return;
            s->_topBarView.hidden = YES;
            s->_topBarView.userInteractionEnabled = NO;
            s->_bottomToolbarView.hidden = YES;
            s->_bottomToolbarView.userInteractionEnabled = NO;
            s->_rightControlRail.hidden = YES;
            s->_railScroll.hidden = YES;
            s->_rightControlRail.userInteractionEnabled = NO;
        }];
        return;
    }

    // Exit clean feed: restore full config + HUD + normal 16:9 viewport.
    [_cleanHold cancelPending];
    _cleanHold.enabled = NO;
    if ([_toastBannerLabel.text isEqualToString:CML(@"clean.record_hint")]) [self hideToastBanner];
    _cleanFeedActive = NO;
    _enterCleanTap.enabled = YES;
    [self layoutInfoBand:[self workspaceForBounds:self.view.bounds]];
    [_scopeOverlayView.layer removeAllAnimations];
    _scopeOverlayView.hidden = NO;
    [_scopeOverlayView applyRenderConfig:_renderConfig];
    [_metalRenderer setConfig:_renderConfig animated:YES];

    _topBarView.alpha = 0.0;
    _topBarView.hidden = NO;
    _topBarView.userInteractionEnabled = YES;
    _bottomToolbarView.alpha = 0.0;
    _bottomToolbarView.hidden = NO;
    _bottomToolbarView.userInteractionEnabled = YES;
    _rightControlRail.userInteractionEnabled = YES;
    if (_rightRailExpanded) {
        _rightControlRail.alpha = 0.0;
        _railScroll.hidden = NO;
        _rightControlRail.hidden = NO;
    } else {
        _rightControlRail.alpha = 1.0;
        _rightControlRail.hidden = YES;
    }

    CGRect normalFrame = [self normalViewportFrameForBounds:self.view.bounds];
    [_metalRenderer updateDrawableSize:normalFrame.size contentScale:[UIScreen mainScreen].scale];

    [UIView animateWithDuration:[self cleanResizeDuration]
                          delay:0.0
                        options:UIViewAnimationOptionCurveEaseInOut | UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                     animations:^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_viewportView.frame = normalFrame;
        s->_scopeOverlayView.frame = normalFrame;
    } completion:nil];

    [UIView animateWithDuration:kCMCleanFadeSec
                          delay:0.0
                        options:UIViewAnimationOptionCurveEaseOut | UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                     animations:^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        s->_topBarView.alpha = 1.0;
        s->_bottomToolbarView.alpha = 1.0;
        if (s->_rightRailExpanded) s->_rightControlRail.alpha = 1.0;
        [s.view setNeedsLayout];
    } completion:nil];
}

#pragma mark - Parameter Editor (P1-5 / P1-6 / P1-7 / P1-14)

- (NSArray<NSNumber *> *)isoPresetValuesForMin:(double)lo max:(double)hi {
    NSArray<NSNumber *> *candidates = @[@(lo), @100, @200, @400, @800, @1600, @3200, @6400, @(hi)];
    NSMutableArray<NSNumber *> *out = [NSMutableArray array];
    for (NSNumber *n in candidates) {
        double v = n.doubleValue;
        if (v >= lo - 0.01 && v <= hi + 0.01 && ![out containsObject:@(round(v))]) {
            [out addObject:@(round(v))];
        }
    }
    [out sortUsingSelector:@selector(compare:)];
    if (out.count == 0) return @[@(lo), @(hi)];
    return out;
}

- (NSArray<NSNumber *> *)wbPresetValuesForMin:(double)lo max:(double)hi {
    NSArray<NSNumber *> *candidates = @[@3200, @4300, @5000, @5600, @6500, @7500];
    NSMutableArray<NSNumber *> *out = [NSMutableArray array];
    for (NSNumber *n in candidates) {
        if (n.doubleValue >= lo - 0.01 && n.doubleValue <= hi + 0.01) [out addObject:n];
    }
    if (out.count == 0) return @[@(lo), @(hi)];
    return out;
}

- (void)configureParameterEditorForSlot:(CMTopParamSlot)slot {
    CMCameraState *st = _lastCameraState;
    switch (slot) {
        case CMTopParamSlotFPS: {
            NSArray<CMShootingFrameRateOption *> *opts = (st && st.availableShootingFrameRates.count > 0)
                ? st.availableShootingFrameRates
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
                                                         currentNum:(st ? st.fpsNum : 24)
                                                         currentDen:(st ? st.fpsDen : 1)
                                                        isRecording:(st ? st.isRecording : NO)];
            break;
        }
        case CMTopParamSlotShutter: {
            CMShutterDisplayMode mode = st ? st.shutterDisplayMode : _shutterDisplayMode;
            _shutterDisplayMode = mode;
            uint32_t speedDen = (st && st.shutterSpeedDen > 0) ? st.shutterSpeedDen : 48;
            float angle = (st && st.shutterAngle > 0.1f) ? st.shutterAngle : (float)_cachedShutterAngle;
            BOOL isAuto = st ? st.shutterAuto : NO;
            [_parameterWheelView configureForShutterWithMode:mode
                                                    speedDen:speedDen
                                                       angle:angle
                                                      isAuto:isAuto
                                          availableSpeedDens:(st ? st.availableShutterSpeedDens : @[])
                                             availableAngles:(st ? st.availableShutterAngles : @[])];
            break;
        }
        case CMTopParamSlotLens: {
            if (st && st.availableLenses.count > 0) {
                NSArray<NSNumber *> *stops = st.isFrontCameraActive
                    ? @[@1.0]
                    : (st.rearOpticalZoomStops ?: @[@0.5, @1.0]);
                // P1-13 rule 11: use zoomState effective min/max when available.
                float zMin = (_zoomEffectiveMinGlobalZoom > 0.05f) ? _zoomEffectiveMinGlobalZoom : st.currentZoomMin;
                float zMax = (_zoomEffectiveMaxGlobalZoom > 0.05f) ? _zoomEffectiveMaxGlobalZoom : st.currentZoomMax;
                float zoom = _zoomTargetAuthoritative ? _cachedZoomFactor : ((st.globalZoomFactor > 0.1f) ? st.globalZoomFactor : (float)_cachedZoomFactor);
                [_parameterWheelView configureForLensPickerWithLenses:st.availableLenses
                                                     activeCameraId:st.activeCameraId
                                                       isLensLocked:_isLensLocked
                                                         zoomFactor:zoom
                                                            zoomMin:zMin
                                                            zoomMax:zMax
                                                       opticalStops:stops];
            } else {
                float zMin = (_zoomEffectiveMinGlobalZoom > 0.05f) ? _zoomEffectiveMinGlobalZoom : 0.5f;
                float zMax = (_zoomEffectiveMaxGlobalZoom > 0.05f) ? _zoomEffectiveMaxGlobalZoom : 15.0f;
                [_parameterWheelView configureForLensPickerWithLenses:@[]
                                                     activeCameraId:nil
                                                       isLensLocked:_isLensLocked
                                                         zoomFactor:(float)_cachedZoomFactor
                                                            zoomMin:zMin
                                                            zoomMax:zMax
                                                       opticalStops:@[@0.5, @1.0]];
            }
            break;
        }
        case CMTopParamSlotISO: {
            if (st && st.hasIsoRange) {
                double lo = (double)st.isoMin;
                double hi = (double)st.isoMax;
                double step = (hi <= 1600.0) ? 10.0 : ((hi <= 6400.0) ? 25.0 : 50.0);
                NSArray<NSNumber *> *presets = [self isoPresetValuesForMin:lo max:hi];
                NSMutableArray<NSString *> *titles = [NSMutableArray arrayWithCapacity:presets.count];
                for (NSNumber *n in presets) [titles addObject:[NSString stringWithFormat:@"%.0f", n.doubleValue]];
                double cur = (double)st.iso;
                [_parameterWheelView configureForSlot:CMTopParamSlotISO
                                         currentValue:cur
                                               isAuto:st.isoAuto
                                             minValue:lo
                                             maxValue:hi
                                            stepValue:step
                                         presetValues:presets
                                         presetTitles:titles];
            } else {
                [_parameterWheelView showRangeUnavailableForSlot:CMTopParamSlotISO];
            }
            break;
        }
        case CMTopParamSlotWB: {
            if (st && st.hasWBRange) {
                double lo = (double)st.wbMin;
                double hi = (double)st.wbMax;
                double step = (hi - lo > 4000.0) ? 50.0 : 25.0;
                NSArray<NSNumber *> *presets = [self wbPresetValuesForMin:lo max:hi];
                NSMutableArray<NSString *> *titles = [NSMutableArray arrayWithCapacity:presets.count];
                for (NSNumber *n in presets) [titles addObject:[NSString stringWithFormat:@"%.0fK", n.doubleValue]];
                double cur = MAX(1.0, (double)st.whiteBalanceKelvin);
                [_parameterWheelView configureForSlot:CMTopParamSlotWB
                                         currentValue:cur
                                               isAuto:st.whiteBalanceAuto
                                             minValue:lo
                                             maxValue:hi
                                            stepValue:step
                                         presetValues:presets
                                         presetTitles:titles];
                // Provide Tint range/sub-mode availability immediately.
                [_parameterWheelView syncTintStateFromCamera:st];
            } else {
                [_parameterWheelView showRangeUnavailableForSlot:CMTopParamSlotWB];
            }
            break;
        }
        case CMTopParamSlotNone:
        default:
            break;
    }
}

- (void)updateWheelDisplayCacheForSlot:(CMTopParamSlot)slot value:(double)value isAuto:(BOOL)isAuto {
    switch (slot) {
        case CMTopParamSlotISO:
            _cachedISO = value;
            _cachedISOAuto = isAuto;
            _currentTelemetry.isoText = isAuto ? [NSString stringWithFormat:@"A %.0f", value] : [NSString stringWithFormat:@"%.0f", value];
            break;
        case CMTopParamSlotWB:
            if (_parameterWheelView.isTintMode) {
                long iv = lround(value);
                _currentTelemetry.tintText = (iv > 0) ? [NSString stringWithFormat:@"+%ld", iv] : [NSString stringWithFormat:@"%ld", iv];
            } else {
                _cachedWBKelvin = value;
                _cachedWBAuto = isAuto;
                _currentTelemetry.wbText = isAuto ? [NSString stringWithFormat:@"A %.0fK", value] : [NSString stringWithFormat:@"%.0fK", value];
            }
            break;
        case CMTopParamSlotShutter:
            _cachedShutterAuto = isAuto;
            if (!isAuto) {
                if (_parameterWheelView.shutterDisplayMode == CMShutterDisplayModeAngle) {
                    _cachedShutterAngle = value;
                    _currentTelemetry.shutterText = [NSString stringWithFormat:@"%.1f°", value];
                } else {
                    _currentTelemetry.shutterText = [NSString stringWithFormat:@"1/%.0f", round(value)];
                }
            } else {
                _currentTelemetry.shutterText = @"AUTO";
            }
            break;
        case CMTopParamSlotLens:
            _cachedZoomFactor = value;
            break;
        case CMTopParamSlotFPS:
            _cachedFPS = value;
            break;
        default:
            break;
    }
    [_topBarView updateWithTelemetry:_currentTelemetry];
}

- (void)forwardWheelSlot:(CMTopParamSlot)slot value:(double)value isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    id<CMMonitorControlDelegate> d = self.controlDelegate;
    switch (slot) {
        case CMTopParamSlotISO: {
            if ([d respondsToSelector:@selector(monitorViewController:didSetISO:isAuto:final:)]) {
                uint32_t iso = (uint32_t)llround(MAX(0.0, value));
                [d monitorViewController:self didSetISO:iso isAuto:isAuto final:isFinal];
            }
            break;
        }
        case CMTopParamSlotWB: {
            if (_parameterWheelView.isTintMode) {
                if ([d respondsToSelector:@selector(monitorViewController:didSetTint:isAuto:final:)]) {
                    [d monitorViewController:self didSetTint:(int32_t)llround(value) isAuto:isAuto final:isFinal];
                }
            } else {
                if ([d respondsToSelector:@selector(monitorViewController:didSetWhiteBalanceKelvin:isAuto:final:)]) {
                    uint32_t kelvin = (uint32_t)llround(MAX(0.0, value));
                    [d monitorViewController:self didSetWhiteBalanceKelvin:kelvin isAuto:isAuto final:isFinal];
                }
            }
            break;
        }
        case CMTopParamSlotShutter: {
            if (_parameterWheelView.shutterDisplayMode == CMShutterDisplayModeAngle) {
                if ([d respondsToSelector:@selector(monitorViewController:didSetShutterAngle:isAuto:final:)]) {
                    [d monitorViewController:self didSetShutterAngle:(float)value isAuto:isAuto final:isFinal];
                }
            } else {
                if ([d respondsToSelector:@selector(monitorViewController:didSetShutterSpeedDen:isAuto:final:)]) {
                    uint32_t den = (uint32_t)llround(MAX(1.0, value));
                    [d monitorViewController:self didSetShutterSpeedDen:den isAuto:isAuto final:isFinal];
                }
            }
            break;
        }
        default:
            break;
    }
}

#pragma mark - CMTopBarViewDelegate

- (void)topBarView:(CMTopBarView *)topBar didSelectParamSlot:(CMTopParamSlot)slot {
    if (self.overlayCoordinator.current.kind == CMOverlayKindParamEditor &&
        self.overlayCoordinator.activeParamSlot == (NSInteger)slot) {
        [self dismissOverlay:CMOverlayKindParamEditor animated:YES];
        return;
    }
    [self presentOverlay:CMOverlayKindParamEditor paramSlot:slot tool:0 animated:YES];
}

- (void)topBarViewDidTapConnectionOrSettings:(CMTopBarView *)topBar {
    if (self.overlayCoordinator.current.kind == CMOverlayKindConnectionSheet) {
        [_connectionSheetView dismissPINPrompt];
        [self dismissOverlay:CMOverlayKindConnectionSheet animated:YES];
        return;
    }
    [self presentConnectionSheet];
}

- (void)topBarViewDidTapSettings:(CMTopBarView *)topBar {
    if (self.overlayCoordinator.current.kind == CMOverlayKindQuickSettings) {
        [self dismissOverlay:CMOverlayKindQuickSettings animated:YES];
        return;
    }
    [self presentOverlay:CMOverlayKindQuickSettings paramSlot:-1 tool:0 animated:YES];
}

#pragma mark - Quick Settings Actions

- (void)handleProfileSegmentChanged:(UISegmentedControl *)seg {
    CMPreviewProfile profile = CMPreviewProfile1080p30;
    if (seg.selectedSegmentIndex == 0) profile = CMPreviewProfile1080p24;
    else if (seg.selectedSegmentIndex == 2) profile = CMPreviewProfile1080p60;
    // Do NOT persist yet when connected — wait for notifyDidCompleteSwitchingPreviewProfile:success:YES
    if (!_isConnectedToCamera) {
        _preferredPreviewProfile = profile;
        [CMPreferences setPreviewProfile:profile];
        [CMPreferences savePersistedPreferences];
    }
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectPreviewProfile:)]) {
        [self.controlDelegate monitorViewController:self didSelectPreviewProfile:profile];
    }
}

- (void)handleVolumeSliderChanged:(UISlider *)slider {
    float v = MAX(0.0f, MIN(1.0f, slider.value));
    _monitorVolume = v;
    [CMPreferences setMonitorVolume:v];
    // P1-3: any source raising volume above 0 auto-unmutes immediately; volume == 0 never auto-mutes.
    if (_monitorVolume > 0.0001f && _audioMuted) {
        [self setAudioMutedState:NO persist:YES notifyDelegate:YES showToast:NO];
    }
    [self reloadQuickSettingsStrings];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeMonitorVolume:)]) {
        [self.controlDelegate monitorViewController:self didChangeMonitorVolume:_monitorVolume];
    }
}

- (void)handleMuteButtonTap {
    [self setAudioMutedState:!_audioMuted persist:YES notifyDelegate:YES showToast:YES];
}

- (void)handleSafetySwitchChanged:(UISwitch *)sw {
    _recordSafetyLockEnabled = sw.on;
    _bottomToolbarView.recordSafetyLockEnabled = sw.on;
    _rightControlRail.recordSafetyLockEnabled = sw.on;
    [CMPreferences setRecordSafetyLock:sw.on];
    [CMPreferences savePersistedPreferences];
}

- (void)handleAutoConnSwitchChanged:(UISwitch *)sw {
    _autoConnectEnabled = sw.on;
    [CMPreferences setAutoConnect:sw.on];
    [CMPreferences savePersistedPreferences];
}

- (void)handleLanguageSegmentChanged:(UISegmentedControl *)seg {
    CMAppLanguage lang = (seg.selectedSegmentIndex == 1) ? CMAppLanguageEnglish : CMAppLanguageSimplifiedChinese;
    [CMLocalization setCurrentLanguage:lang];
}

- (void)handleOpenDiagnosticsTap {
    [self dismissAllTransientOverlaysAnimated:NO];
    _pendingOverlayAnimated = YES;
    [_overlayCoordinator open:[CMOverlayState diagnosticsState]];
}

- (void)handleOpenCameraExtrasTap {
    // P2-4: QS closes automatically, camera extras opens as an independent panel.
    [self presentOverlay:CMOverlayKindCameraExtras paramSlot:-1 tool:0 animated:YES];
}

- (void)handleResetAssistTap {
    BOOL rec = _renderConfig.isRecording;
    BOOL lost = _renderConfig.isSignalLost;
    _renderConfig = CMRenderConfigDefault();
    _renderConfig.isRecording = rec;
    _renderConfig.isSignalLost = lost;
    [self savePersistedPreferences];
    [self syncAllViewsWithRenderConfig];
    [self dismissOverlay:CMOverlayKindQuickSettings animated:YES];
}

#pragma mark - CMParameterWheelViewDelegate

- (void)parameterWheel:(CMParameterWheelView *)wheel
        didUpdateSlot:(CMTopParamSlot)slot
                value:(double)value
               isAuto:(BOOL)isAuto {
    [self updateWheelDisplayCacheForSlot:slot value:value isAuto:isAuto];
    [self forwardWheelSlot:slot value:value isAuto:isAuto final:NO];
}

- (void)parameterWheel:(CMParameterWheelView *)wheel
        didCommitSlot:(CMTopParamSlot)slot
                value:(double)value
               isAuto:(BOOL)isAuto {
    [self updateWheelDisplayCacheForSlot:slot value:value isAuto:isAuto];
    [self forwardWheelSlot:slot value:value isAuto:isAuto final:YES];
}

// Legacy display compatibility only: NEVER re-send ISO/WB/Shutter writes from here.
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectSlot:(CMTopParamSlot)slot value:(double)value displayLabel:(NSString *)label {
    switch (slot) {
        case CMTopParamSlotFPS:     _cachedFPS = value; _currentTelemetry.fpsText = label; break;
        case CMTopParamSlotISO:     _cachedISO = value; _currentTelemetry.isoText = label; break;
        case CMTopParamSlotWB:
            if (!_parameterWheelView.isTintMode) { _cachedWBKelvin = value; _currentTelemetry.wbText = label; }
            break;
        case CMTopParamSlotShutter:
            if (_parameterWheelView.shutterDisplayMode == CMShutterDisplayModeAngle) _cachedShutterAngle = value;
            _currentTelemetry.shutterText = label;
            break;
        case CMTopParamSlotLens:    _cachedZoomFactor = value; break;
        default: break;
    }
    [_topBarView updateWithTelemetry:_currentTelemetry];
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
    _shutterDisplayMode = mode;
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeShutterDisplayMode:)]) {
        [self.controlDelegate monitorViewController:self didChangeShutterDisplayMode:mode];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterSpeedDen:(uint32_t)den {
    _currentTelemetry.shutterText = [NSString stringWithFormat:@"1/%u", den];
    [_topBarView updateWithTelemetry:_currentTelemetry];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectShutterSpeedDen:)]) {
        [self.controlDelegate monitorViewController:self didSelectShutterSpeedDen:den];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterAngle:(float)angleDegrees {
    _cachedShutterAngle = angleDegrees;
    _currentTelemetry.shutterText = [NSString stringWithFormat:@"%.1f°", angleDegrees];
    [_topBarView updateWithTelemetry:_currentTelemetry];
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectShutterAngle:)]) {
        [self.controlDelegate monitorViewController:self didSelectShutterAngle:angleDegrees];
    }
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didToggleAuto:(BOOL)isAuto forSlot:(CMTopParamSlot)slot {
    if (slot == CMTopParamSlotWB && _parameterWheelView.isTintMode) {
        // Tint AUTO toggles through the same final tint setter (metering only when isAuto).
        int32_t tint = _lastCameraState ? _lastCameraState.tint : (int32_t)llround(_cachedWBKelvin);
        if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSetTint:isAuto:final:)]) {
            [self.controlDelegate monitorViewController:self didSetTint:tint isAuto:isAuto final:YES];
        }
        return;
    }
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didToggleAutoForParam:isAuto:)]) {
        [self.controlDelegate monitorViewController:self didToggleAutoForParam:slot isAuto:isAuto];
    }
}

- (void)parameterWheelDidDismiss:(CMParameterWheelView *)wheel {
    if (self.overlayCoordinator.current.kind == CMOverlayKindParamEditor) {
        [self dismissOverlay:CMOverlayKindParamEditor animated:YES];
    }
}

#pragma mark - Tool Mini Config Bar

- (void)relayoutMiniConfigBar {
    CGFloat barW = _miniConfigBarWidth > 10.0 ? _miniConfigBarWidth : 320.0;
    NSUInteger rows = MAX((NSUInteger)1, _miniConfigRowCount);
    CGFloat barH = [CMToolMiniConfigBar preferredHeightForRowCount:rows];
    CGFloat W = self.view.bounds.size.width;
    CGFloat H = self.view.bounds.size.height;
    CGFloat anchorMidX = CGRectGetMidX(_miniConfigAnchorFrame);
    if (anchorMidX <= 0.0) anchorMidX = W * 0.5;
    CGFloat x = MAX(12.0, MIN(W - barW - 12.0, anchorMidX - barW * 0.5));
    CMWorkspaceLayout work = [self workspaceForBounds:self.view.bounds];
    CGFloat y = (work.side ? H : work.dock.origin.y) - barH - 6.0;
    _toolMiniConfigBar.frame = CGRectMake(floor(x), floor(y), barW, barH);
}

- (void)configureMiniConfigForTool:(CMMonitorToolType)tool {
    _activeMiniConfigTool = tool;
    __weak typeof(self) weakSelf = self;

    switch (tool) {
        case CMMonitorToolPeaking: {
            _miniConfigBarWidth = 420.0;
            _miniConfigRowCount = 2;
            NSArray<NSNumber *> *mixValues = @[@0.5, @0.75, @1.0];
            NSInteger colorIdx = (NSInteger)_renderConfig.peakingColor;
            if (colorIdx < 0 || colorIdx > 3) colorIdx = 0;
            NSMutableIndexSet *row1 = [NSMutableIndexSet indexSet];
            if (_renderConfig.peakingMonoBackground) [row1 addIndex:0];
            [row1 addIndex:(NSUInteger)(1 + CMNearestIndexInArray(mixValues, (double)_renderConfig.peakingMix))];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger row, NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.peakingEnabled = YES;
                if (row == 0) {
                    if (idx >= 0 && idx <= 3) s->_renderConfig.peakingColor = (CMPeakingColor)idx;
                } else if (row == 1) {
                    if (idx == 0) {
                        s->_renderConfig.peakingMonoBackground = !s->_renderConfig.peakingMonoBackground;
                    } else if (idx >= 1 && idx <= 3) {
                        s->_renderConfig.peakingMix = mixValues[(NSUInteger)(idx - 1)].floatValue;
                    }
                }
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
                [s configureMiniConfigForTool:CMMonitorToolPeaking];
            };
            _miniConfigRebuildBlock = ^{
                __strong typeof(weakSelf) s = weakSelf;
                if (s && s->_activeMiniConfigTool == CMMonitorToolPeaking) [s configureMiniConfigForTool:CMMonitorToolPeaking];
            };
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.peaking_title")
                                             rows:@[@[CML(@"tool.cfg.color_red"), CML(@"tool.cfg.color_green"), CML(@"tool.cfg.color_blue"), CML(@"tool.cfg.color_white")],
                                                    @[CML(@"tool.cfg.peaking_mono"), @"50%", @"75%", @"100%"]]
                                  selectedIndices:@[[NSIndexSet indexSetWithIndex:(NSUInteger)colorIdx], row1]];
            break;
        }
        case CMMonitorToolZebra: {
            _miniConfigBarWidth = 440.0;
            _miniConfigRowCount = 2;
            NSArray<NSNumber *> *highVals = @[@0.70, @0.80, @0.85, @0.90, @0.95, @1.00];
            NSArray<NSNumber *> *midVals = @[@0.60, @0.65, @0.70, @0.75, @0.80];
            NSInteger highIdx = CMNearestIndexInArray(highVals, (double)_renderConfig.zebraHighThreshold);
            NSMutableIndexSet *row1 = [NSMutableIndexSet indexSet];
            if (_renderConfig.zebraMidEnabled) [row1 addIndex:(NSUInteger)CMNearestIndexInArray(midVals, (double)_renderConfig.zebraMidThreshold)];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger row, NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.zebraEnabled = YES;
                if (row == 0) {
                    if (idx >= 0 && idx < (NSInteger)highVals.count) {
                        s->_renderConfig.zebraHighThreshold = highVals[(NSUInteger)idx].floatValue;
                    }
                } else if (row == 1) {
                    if (idx >= 0 && idx < (NSInteger)midVals.count) {
                        float v = midVals[(NSUInteger)idx].floatValue;
                        if (s->_renderConfig.zebraMidEnabled && fabsf(s->_renderConfig.zebraMidThreshold - v) < 0.001f) {
                            s->_renderConfig.zebraMidEnabled = NO; // tap active mid chip -> disable mid threshold
                        } else {
                            s->_renderConfig.zebraMidEnabled = YES;
                            s->_renderConfig.zebraMidThreshold = v;
                        }
                    }
                }
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
                [s configureMiniConfigForTool:CMMonitorToolZebra];
            };
            _miniConfigRebuildBlock = ^{
                __strong typeof(weakSelf) s = weakSelf;
                if (s && s->_activeMiniConfigTool == CMMonitorToolZebra) [s configureMiniConfigForTool:CMMonitorToolZebra];
            };
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.zebra_title")
                                             rows:@[@[@"70%", @"80%", @"85%", @"90%", @"95%", @"100%"],
                                                    @[@"M 60%", @"M 65%", @"M 70%", @"M 75%", @"M 80%"]]
                                  selectedIndices:@[[NSIndexSet indexSetWithIndex:(NSUInteger)highIdx], row1]];
            break;
        }
        case CMMonitorToolHistogram: {
            _miniConfigBarWidth = 220.0;
            _miniConfigRowCount = 1;
            NSInteger sel = (_renderConfig.scopeMode == CMScopeModeHistogramRGB) ? 1 : 0;
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger row, NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.scopeMode = (idx == 1) ? CMScopeModeHistogramRGB : CMScopeModeHistogramLuma;
                [s syncAllViewsWithRenderConfig];
                [s configureMiniConfigForTool:CMMonitorToolHistogram];
            };
            _miniConfigRebuildBlock = ^{
                __strong typeof(weakSelf) s = weakSelf;
                if (s && s->_activeMiniConfigTool == CMMonitorToolHistogram) [s configureMiniConfigForTool:CMMonitorToolHistogram];
            };
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.hist_title")
                                             rows:@[@[CML(@"tool.cfg.hist_luma"), CML(@"tool.cfg.hist_rgb")]]
                                  selectedIndices:@[[NSIndexSet indexSetWithIndex:(NSUInteger)sel]]];
            break;
        }
        case CMMonitorToolTransform: {
            _miniConfigBarWidth = 340.0;
            _miniConfigRowCount = 1;
            NSMutableIndexSet *sel = [NSMutableIndexSet indexSet];
            if (_renderConfig.mirrorHorizontal) [sel addIndex:0];
            if (_renderConfig.flipVertical) [sel addIndex:1];
            if (_renderConfig.rotation == CMVideoRotation180) [sel addIndex:2];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger row, NSInteger idx) {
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
                [s savePersistedPreferences];
                [s syncAllViewsWithRenderConfig];
                [s configureMiniConfigForTool:CMMonitorToolTransform];
            };
            _miniConfigRebuildBlock = ^{
                __strong typeof(weakSelf) s = weakSelf;
                if (s && s->_activeMiniConfigTool == CMMonitorToolTransform) [s configureMiniConfigForTool:CMMonitorToolTransform];
            };
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.transform_title")
                                             rows:@[@[CML(@"tool.cfg.mirror"), CML(@"tool.cfg.flip"), CML(@"tool.cfg.rot180"), CML(@"tool.cfg.reset")]]
                                  selectedIndices:@[sel]];
            break;
        }
        case CMMonitorToolLUT: {
            NSArray<NSString *> *cubePaths = [self discoverLocalCubeLUTPaths];
            NSMutableArray<NSString *> *opts = [NSMutableArray arrayWithObject:CML(@"tool.cfg.lut_none")];
            NSUInteger maxItems = MIN((NSUInteger)8, cubePaths.count);
            NSInteger selIdx = 0;
            for (NSUInteger i = 0; i < maxItems; i++) {
                NSString *name = [[cubePaths[i] lastPathComponent] stringByDeletingPathExtension];
                [opts addObject:name];
                if (_renderConfig.lutEnabled && _metalRenderer.loadedLUTName && [name isEqualToString:_metalRenderer.loadedLUTName]) {
                    selIdx = (NSInteger)(i + 1);
                }
            }
            _miniConfigBarWidth = MIN(560.0, MAX(280.0, opts.count * 96.0));
            _miniConfigRowCount = 1;
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger row, NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                if (idx == 0) {
                    s->_renderConfig.lutEnabled = NO;
                    [s savePersistedPreferences];
                    [s syncAllViewsWithRenderConfig];
                } else if (idx - 1 < (NSInteger)cubePaths.count) {
                    if (s->_cameraLutActive) {
                        [s showNonBlockingToast:[NSString stringWithFormat:CML(@"toast.double_lut_warn"), s->_cameraLutName ?: @"Camera"] isError:NO];
                    }
                    if (![s loadLUTAtPath:cubePaths[(NSUInteger)(idx - 1)] error:nil]) {
                        [s showNonBlockingToast:CML(@"toast.lut_not_loaded") isError:YES];
                    }
                }
                [s configureMiniConfigForTool:CMMonitorToolLUT];
            };
            _miniConfigRebuildBlock = ^{
                __strong typeof(weakSelf) s = weakSelf;
                if (s && s->_activeMiniConfigTool == CMMonitorToolLUT) [s configureMiniConfigForTool:CMMonitorToolLUT];
            };
            [_toolMiniConfigBar configureWithTitle:CML(@"tool.cfg.lut_title")
                                             rows:@[opts]
                                  selectedIndices:@[[NSIndexSet indexSetWithIndex:(NSUInteger)selIdx]]];
            break;
        }
        case CMMonitorToolFalseColor:
        case CMMonitorToolWaveform:
        case CMMonitorToolFrameGuide:
        default:
            break;
    }
}

#pragma mark - CMBottomToolbarViewDelegate

- (void)bottomToolbar:(CMBottomToolbarView *)toolbar didTapTool:(CMMonitorToolType)tool anchorFrame:(CGRect)anchorFrame {
    // P0-1: if this tool's mini config is open, close it and execute the tool toggle.
    if (self.overlayCoordinator.current.kind == CMOverlayKindMiniConfig &&
        self.overlayCoordinator.activeMiniConfigTool == (NSInteger)tool) {
        [self dismissOverlay:CMOverlayKindMiniConfig animated:YES];
    } else if (self.overlayCoordinator.current.kind != CMOverlayKindNone) {
        [self dismissAllTransientOverlaysAnimated:YES];
    }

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
        case CMMonitorToolFrameGuide: {
            // P1-10 short-tap rule (contract §1.4):
            // no frame assist -> enable ONLY rule-of-thirds (aspect stays None);
            // any frame assist -> turn all off (matte opacity preserved).
            BOOL anyAssist = (_renderConfig.frameGuideAspect != CMFrameGuideAspectNone) ||
                             _renderConfig.ruleOfThirdsEnabled ||
                             _renderConfig.centerCrossEnabled ||
                             _renderConfig.safeAreaEnabled;
            if (!anyAssist) {
                _renderConfig.ruleOfThirdsEnabled = YES;
            } else {
                _renderConfig.frameGuideAspect = CMFrameGuideAspectNone;
                _renderConfig.ruleOfThirdsEnabled = NO;
                _renderConfig.centerCrossEnabled = NO;
                _renderConfig.safeAreaEnabled = NO;
            }
            break;
        }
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
    // P1-10: long-press FRAME_GUIDE opens the dedicated Guide & Safe Area panel.
    if (tool == CMMonitorToolFrameGuide) {
        [self presentOverlay:CMOverlayKindGuideConfig paramSlot:-1 tool:tool animated:YES];
        return;
    }
    // X-10: no local .cube files -> open importer so users can bring one in.
    if (tool == CMMonitorToolLUT) {
        NSArray<NSString *> *cubePaths = [self discoverLocalCubeLUTPaths];
        if (cubePaths.count == 0) {
            [self showNonBlockingToast:CML(@"toast.lut_folder_hint") isError:NO];
            [self presentLUTImporter];
            return;
        }
    }
    if (tool == CMMonitorToolFalseColor || tool == CMMonitorToolWaveform) {
        // No mini config for these tools; short tap is the only action.
        return;
    }
    if (tool == CMMonitorToolPeaking && !_renderConfig.peakingEnabled) {
        // P2-2: opening the peaking config enables peaking (renderer animates mix+reveal).
        _renderConfig.peakingEnabled = YES;
        [self savePersistedPreferences];
        [self syncAllViewsWithRenderConfig];
    }
    _miniConfigAnchorFrame = anchorFrame;
    [self configureMiniConfigForTool:tool];
    [self relayoutMiniConfigBar];
    if (self.overlayCoordinator.current.kind != CMOverlayKindMiniConfig) {
        _toolMiniConfigBar.hidden = YES;
    }
    [self presentOverlay:CMOverlayKindMiniConfig paramSlot:-1 tool:tool animated:YES];
}

- (void)bottomToolbarDidToggleAudioMute:(CMBottomToolbarView *)toolbar {
    // Raising the app volume already unmutes. Never raise it automatically.
    if (_monitorVolume <= .0001f) {
        [self presentOverlay:CMOverlayKindQuickSettings paramSlot:-1 tool:0 animated:YES];
        [_quickSettingsPanel setContentOffset:CGPointZero animated:NO];
        return;
    }
    [self setAudioMutedState:!_audioMuted persist:YES notifyDelegate:YES showToast:YES];
}

- (void)bottomToolbarDidTapCleanFeed:(CMBottomToolbarView *)toolbar {
    [self toggleCleanFeed];
}

- (void)bottomToolbarDidToggleRightRail:(CMBottomToolbarView *)toolbar {
    _rightRailExpanded = !_rightRailExpanded;
    _bottomToolbarView.rightRailExpanded = _rightRailExpanded;
    [CMPreferences setRightRailExpanded:_rightRailExpanded];
    if (_cleanFeedActive) {
        // Keep rail hidden while clean; restored on clean exit.
        _rightControlRail.hidden = YES;
        [CMPreferences savePersistedPreferences];
        return;
    }
    _rightControlRail.hidden = !_rightRailExpanded;
    _rightControlRail.alpha = 1.0;
    [CMPreferences savePersistedPreferences];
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

- (void)rightControlRailDidBeginZoomInteraction:(CMRightControlRail *)rail {
    if (self.overlayCoordinator.current.kind == CMOverlayKindParamEditor) {
        [self dismissOverlay:CMOverlayKindParamEditor animated:YES];
    }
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

- (void)rightControlRail:(CMRightControlRail *)rail didChangeFocusNormalized:(float)focusValue final:(BOOL)isFinal {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeFocusNormalized:final:)]) {
        [self.controlDelegate monitorViewController:self didChangeFocusNormalized:focusValue final:isFinal];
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

#pragma mark - CMGuideConfigPanelDelegate (P1-10 / P1-11)

- (void)guideConfigPanel:(CMGuideConfigPanel *)panel didChangeRenderConfig:(CMRenderConfig)config {
    CMRenderConfig normalized = CMRenderConfigNormalize(config);
    // Preserve session-transient fields owned by the view controller.
    normalized.isRecording = _renderConfig.isRecording;
    normalized.isSignalLost = _renderConfig.isSignalLost;
    normalized.zoomScale = _renderConfig.zoomScale;
    normalized.panOffset = _renderConfig.panOffset;
    normalized.scopeMode = _renderConfig.scopeMode;
    normalized.isFullRangeYUV = _renderConfig.isFullRangeYUV;
    _renderConfig = normalized;
    [self savePersistedPreferences];
    [self syncAllViewsWithRenderConfig];
}

- (void)guideConfigPanelDidRequestDismiss:(CMGuideConfigPanel *)panel {
    [self dismissOverlay:CMOverlayKindGuideConfig animated:YES];
}

#pragma mark - CMCameraExtrasPanelDelegate (P2-4)

- (void)cameraExtrasPanelDidRequestDismiss:(CMCameraExtrasPanel *)panel {
    [self dismissOverlay:CMOverlayKindCameraExtras animated:YES];
}

- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetStabilization:(int32_t)level {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didRequestSetStabilizationLevel:)]) {
        [self.controlDelegate monitorViewController:self didRequestSetStabilizationLevel:level];
    }
}

- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetAperture:(float)aperture {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didRequestSetAperture:)]) {
        [self.controlDelegate monitorViewController:self didRequestSetAperture:aperture];
    }
}

- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetLightEnabled:(BOOL)enabled value:(uint32_t)value {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didRequestSetLightEnabled:value:)]) {
        [self.controlDelegate monitorViewController:self didRequestSetLightEnabled:enabled value:value];
    }
}

- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetAutoExposurePreference:(int32_t)pref {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didRequestSetAutoExposurePreference:)]) {
        [self.controlDelegate monitorViewController:self didRequestSetAutoExposurePreference:pref];
    }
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
    _autoConnectDeadline = 0;
    [_connectionSheetView clearConnectionError];
    [self logDiag:CMDiagLogLevelInfo category:@"CONN"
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

- (void)connectionSheetDidRequestCancelConnection:(CMConnectionSheetView *)sheet {
    [self forwardCancelConnectionRequest];
}

- (void)connectionSheetDidRequestDisconnect:(CMConnectionSheetView *)sheet {
    BOOL liveSession = (_lastSessionState == CMSessionStateConnected ||
                        _lastSessionState == CMSessionStatePreviewing);
    if (!liveSession) return;

    BOOL recording = (_currentTelemetry.isRecording || _renderConfig.isRecording);
    if (!recording) {
        [self forwardDisconnectRequest];
        return;
    }
    if (self.presentedViewController) return;

    UIAlertController *alert = [UIAlertController alertControllerWithTitle:CML(@"conn.disconnect_recording_title")
                                                                   message:CML(@"conn.disconnect_recording_msg")
                                                            preferredStyle:UIAlertControllerStyleAlert];
    [alert addAction:[UIAlertAction actionWithTitle:CML(@"common.cancel")
                                              style:UIAlertActionStyleCancel
                                            handler:nil]];
    __weak typeof(self) weakSelf = self;
    [alert addAction:[UIAlertAction actionWithTitle:CML(@"conn.disconnect_confirm_btn")
                                              style:UIAlertActionStyleDestructive
                                            handler:^(UIAlertAction *action) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        BOOL stillLive = (strongSelf->_lastSessionState == CMSessionStateConnected ||
                          strongSelf->_lastSessionState == CMSessionStatePreviewing);
        if (stillLive) [strongSelf forwardDisconnectRequest];
    }]];
    [self presentViewController:alert animated:YES completion:nil];
}

- (void)connectionSheetDidRequestOpenSettings:(CMConnectionSheetView *)sheet {
    NSURL *url = [NSURL URLWithString:UIApplicationOpenSettingsURLString];
    if (!url) return;
    UIApplication *app = [UIApplication sharedApplication];
    if ([app respondsToSelector:@selector(openURL:options:completionHandler:)]) {
        [app openURL:url options:@{} completionHandler:nil];
    } else {
        [app openURL:url];
    }
}

#pragma mark - CMMetalRendererScopeDelegate

- (void)metalRenderer:(CMMetalRenderer *)renderer didUpdateHistogramBins:(const uint32_t *)bins {
    [_scopeOverlayView updateHistogramBins:bins rgbMode:(_renderConfig.scopeMode == CMScopeModeHistogramRGB)];
}

- (void)metalRenderer:(CMMetalRenderer *)renderer didUpdateWaveformGrid:(const uint32_t *)grid {
    [_scopeOverlayView updateWaveformGrid:grid];
}

@end
