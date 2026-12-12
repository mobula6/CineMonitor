//
//  CMMonitorViewController.m
//  CineMonitor
//

#import "CMMonitorViewController.h"
#import "CMTheme.h"
#import "CMBottomToolbarView.h"
#import "CMRightControlRail.h"
#import "CMParameterWheelView.h"
#import "CMScopeOverlayView.h"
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

@property (nonatomic, assign) BOOL cleanFeedActive;
@property (nonatomic, assign) BOOL rightRailExpanded;
@property (nonatomic, assign) BOOL audioMuted;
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
    return self;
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
}

- (void)viewDidAppear:(BOOL)animated {
    [super viewDidAppear:animated];
    [UIApplication sharedApplication].idleTimerDisabled = YES;
}

- (void)viewWillDisappear:(BOOL)animated {
    [super viewWillDisappear:animated];
    [UIApplication sharedApplication].idleTimerDisabled = NO;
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
    [self.view addSubview:_bottomToolbarView];

    _rightControlRail = [[CMRightControlRail alloc] initWithFrame:CGRectZero];
    _rightControlRail.delegate = self;
    _rightControlRail.hidden = YES;
    [self.view addSubview:_rightControlRail];

    _toolMiniConfigBar = [[CMToolMiniConfigBar alloc] initWithFrame:CGRectZero];
    _toolMiniConfigBar.hidden = YES;
    [self.view addSubview:_toolMiniConfigBar];

    _connectionSheetView = [[CMConnectionSheetView alloc] initWithFrame:CGRectZero];
    _connectionSheetView.delegate = self;
    _connectionSheetView.hidden = YES;
    [self.view addSubview:_connectionSheetView];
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

    [_viewportView addGestureRecognizer:singleTap];
    [_viewportView addGestureRecognizer:doubleTap];
    [_viewportView addGestureRecognizer:pinch];
    [_viewportView addGestureRecognizer:pan];
}

#pragma mark - 4:3 (1112x834pt) Zero-Occlusion Layout

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGFloat W = self.view.bounds.size.width;
    CGFloat H = self.view.bounds.size.height;

    _topBarView.frame = CGRectMake(0, 0, W, kCMTopBarTotalHeight);
    _parameterWheelView.frame = CGRectMake(0, kCMTopStatusHeight, W, kCMTopParamHeight + 16.0);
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

    // Frame rate & resolution
    double camFPS = state.frameRate;
    if (camFPS > 0.1) {
        _cachedFPS = camFPS;
        t.fpsText = (fabs(camFPS - round(camFPS)) < 0.01)
            ? [NSString stringWithFormat:@"%.0f", camFPS]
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

    // Lens & aperture (matches iPhone 13 dual-lens Lens24mm / Lens13mm)
    _availableLenses = [state.availableLenses copy] ?: @[];
    CMLensInfo *activeLens = nil;
    for (CMLensInfo *l in _availableLenses) {
        if (state.activeCameraId.length && [l.cameraId isEqualToString:state.activeCameraId]) {
            activeLens = l;
            break;
        }
    }
    if (activeLens) {
        float ap = (state.aperture > 0.1f) ? state.aperture : activeLens.maxAperture;
        t.lensText = (ap > 0.1f)
            ? [NSString stringWithFormat:@"%umm f/%.1f", activeLens.focalLengthMM, ap]
            : activeLens.displayLabel;
    } else if (state.aperture > 0.1f) {
        t.lensText = [NSString stringWithFormat:@"%.1fx f/%.1f", MAX(0.5f, state.zoomFactor), state.aperture];
    } else {
        t.lensText = [NSString stringWithFormat:@"%.1fx", MAX(0.5f, state.zoomFactor)];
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
    t.colorSpaceBadgeText = state.selectedLUT.length ? state.selectedLUT : @"Rec.709";

    // Sync Right Control Rail focus & zoom
    if (state.zoomFactor > 0.1f) {
        _cachedZoomFactor = state.zoomFactor;
        _rightControlRail.currentZoomFactor = state.zoomFactor;
    }
    _rightControlRail.autoFocusEnabled = state.focusAuto;
    _rightControlRail.currentFocusNormalized = state.focusValue;

    [self updateTelemetry:t];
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
    [_parameterWheelView configureForSlot:slot currentValue:curVal isAuto:isAuto];
    _parameterWheelView.hidden = NO;
}

- (void)topBarViewDidTapConnectionOrSettings:(CMTopBarView *)topBar {
    [self presentConnectionSheet];
}

- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectSlot:(CMTopParamSlot)slot value:(double)value displayLabel:(NSString *)label {
    switch (slot) {
        case CMTopParamSlotFPS:     _cachedFPS = value; _currentTelemetry.fpsText = label; break;
        case CMTopParamSlotShutter: _cachedShutterAngle = value; _currentTelemetry.shutterText = label; break;
        case CMTopParamSlotLens:    _cachedZoomFactor = value; _currentTelemetry.lensText = label; break;
        case CMTopParamSlotISO:     _cachedISO = value; _currentTelemetry.isoText = label; break;
        case CMTopParamSlotWB:      _cachedWBKelvin = value; _currentTelemetry.wbText = label; break;
        default: break;
    }
    [_topBarView updateWithTelemetry:_currentTelemetry];
    if (slot == CMTopParamSlotLens && _availableLenses.count > 0) {
        // Match closest optical lens cameraId (e.g. Lens13mm for 0.5x, Lens24mm for 1.0x)
        CMLensInfo *bestLens = nil;
        float bestDiff = 999.0f;
        for (CMLensInfo *l in _availableLenses) {
            if (l.isDisabled || l.isUnavailable) continue;
            float diff = fabsf(l.opticalZoomFactor - (float)value);
            if (diff < bestDiff) {
                bestDiff = diff;
                bestLens = l;
            }
        }
        if (bestLens && bestDiff < 0.35f &&
            [self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectLensCameraId:)]) {
            [self.controlDelegate monitorViewController:self didSelectLensCameraId:bestLens.cameraId];
        }
    }
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didChangeCameraParam:value:)]) {
        [self.controlDelegate monitorViewController:self didChangeCameraParam:slot value:value];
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
            _renderConfig.lutEnabled = !_renderConfig.lutEnabled;
            break;
        case CMMonitorToolTransform:
            _renderConfig.mirrorHorizontal = !_renderConfig.mirrorHorizontal;
            break;
    }
    [self syncAllViewsWithRenderConfig];
}

- (void)bottomToolbar:(CMBottomToolbarView *)toolbar didLongPressTool:(CMMonitorToolType)tool anchorFrame:(CGRect)anchorFrame {
    _activeMiniConfigTool = tool;
    __weak typeof(self) weakSelf = self;
    CGFloat barW = 290.0;

    switch (tool) {
        case CMMonitorToolPeaking: {
            [_toolMiniConfigBar configureWithTitle:@"PEAKING COLOR"
                                           options:@[@"RED", @"GREEN", @"BLUE", @"WHITE", @"MONO"]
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
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolZebra: {
            [_toolMiniConfigBar configureWithTitle:@"ZEBRA IRE THRESHOLD"
                                           options:@[@"70%", @"85%", @"95%", @"100%"]
                                     selectedIndex:2];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                const float vals[4] = {0.70f, 0.85f, 0.95f, 0.99f};
                s->_renderConfig.zebraEnabled = YES;
                s->_renderConfig.zebraHighThreshold = vals[idx];
                s->_toolMiniConfigBar.hidden = YES;
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolHistogram: {
            barW = 220.0;
            [_toolMiniConfigBar configureWithTitle:@"HISTOGRAM MODE"
                                           options:@[@"LUMA", @"RGB"]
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
            [_toolMiniConfigBar configureWithTitle:@"FRAME GUIDES"
                                           options:@[@"OFF", @"2.39:1", @"2.00:1", @"1.85:1", @"9:16"]
                                     selectedIndex:(NSInteger)_renderConfig.frameGuideAspect];
            _toolMiniConfigBar.onOptionSelected = ^(NSInteger idx) {
                __strong typeof(weakSelf) s = weakSelf;
                if (!s) return;
                s->_renderConfig.frameGuideAspect = (CMFrameGuideAspect)idx;
                s->_toolMiniConfigBar.hidden = YES;
                [s syncAllViewsWithRenderConfig];
            };
            break;
        }
        case CMMonitorToolTransform: {
            barW = 300.0;
            [_toolMiniConfigBar configureWithTitle:@"TRANSFORM"
                                           options:@[@"MIRROR", @"FLIP", @"ROT 180°", @"RESET"]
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
                [s syncAllViewsWithRenderConfig];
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

#pragma mark - CMRightControlRailDelegate

- (void)rightControlRailDidTriggerRecord:(CMRightControlRail *)rail {
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewControllerDidToggleRecord:)]) {
        [self.controlDelegate monitorViewControllerDidToggleRecord:self];
    }
}

- (void)rightControlRail:(CMRightControlRail *)rail didSelectZoomPreset:(float)zoomFactor {
    _cachedZoomFactor = zoomFactor;
    for (CMLensInfo *l in _availableLenses) {
        if (!l.isDisabled && !l.isUnavailable && fabsf(l.opticalZoomFactor - zoomFactor) < 0.25f) {
            if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectLensCameraId:)]) {
                [self.controlDelegate monitorViewController:self didSelectLensCameraId:l.cameraId];
            }
            break;
        }
    }
    if ([self.controlDelegate respondsToSelector:@selector(monitorViewController:didSelectZoomFactor:)]) {
        [self.controlDelegate monitorViewController:self didSelectZoomFactor:zoomFactor];
    }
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
