//
//  CMScopeOverlayView.m
//  CineMonitor
//

#import "CMScopeOverlayView.h"
#import "CMTheme.h"
#import "CMLocalization.h"
#import "../Render/CMGuideMath.h"
#import <math.h>

#pragma mark - Draggable Floating Scope Canvas (Histogram / Luma Waveform)

@interface CMFloatingScopeWindow : UIView
@property (nonatomic, assign) CMScopeMode scopeMode;
@property (nonatomic, strong) UILabel *headerLabel;
@property (nonatomic, strong) UIImageView *waveformImageView;
- (void)updateHistogramBins:(const uint32_t *)bins rgbMode:(BOOL)rgbMode;
- (void)updateWaveformGrid:(const uint32_t *)grid;
@end

@implementation CMFloatingScopeWindow {
    uint32_t _histBins[1024];
    BOOL _hasHistData;
    BOOL _histRGBMode;
    uint8_t *_waveRGBA;
}

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme overlayBgColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.layer.borderWidth = kCMHairlineWidth;
    self.clipsToBounds = YES;

    _headerLabel = [[UILabel alloc] init];
    _headerLabel.font = [CMTheme toolLabelFont];
    _headerLabel.textColor = [CMTheme textSecondaryColor];
    _headerLabel.text = @"SCOPE";
    [self addSubview:_headerLabel];

    _waveformImageView = [[UIImageView alloc] init];
    _waveformImageView.contentMode = UIViewContentModeScaleToFill;
    _waveformImageView.hidden = YES;
    [self addSubview:_waveformImageView];

    _waveRGBA = (uint8_t *)calloc(256 * 128 * 4, sizeof(uint8_t));
    return self;
}

- (void)dealloc {
    if (_waveRGBA) {
        free(_waveRGBA);
        _waveRGBA = NULL;
    }
}

- (void)layoutSubviews {
    [super layoutSubviews];
    _headerLabel.frame = CGRectMake(8, 4, self.bounds.size.width - 16, 14);
    _waveformImageView.frame = CGRectMake(6, 20, self.bounds.size.width - 12, self.bounds.size.height - 26);
}

- (void)setScopeMode:(CMScopeMode)scopeMode {
    _scopeMode = scopeMode;
    switch (scopeMode) {
        case CMScopeModeHistogramLuma:
            _headerLabel.text = CML(@"scope.hist_luma");
            _waveformImageView.hidden = YES;
            break;
        case CMScopeModeHistogramRGB:
            _headerLabel.text = CML(@"scope.hist_rgb");
            _waveformImageView.hidden = YES;
            break;
        case CMScopeModeWaveformLuma:
            _headerLabel.text = CML(@"scope.wave_ire");
            _waveformImageView.hidden = NO;
            break;
        default:
            break;
    }
    [self setNeedsDisplay];
}

- (void)updateHistogramBins:(const uint32_t *)bins rgbMode:(BOOL)rgbMode {
    if (!bins) return;
    memcpy(_histBins, bins, sizeof(_histBins));
    _hasHistData = YES;
    _histRGBMode = rgbMode;
    [self setNeedsDisplay];
}

- (void)updateWaveformGrid:(const uint32_t *)grid {
    if (!grid || !_waveRGBA) return;
    // Row 127 = 100 IRE (top of image), Row 0 = 0 IRE (bottom of image)
    for (int row = 0; row < 128; row++) {
        int imgRow = 127 - row;
        const uint32_t *srcRow = grid + row * 256;
        uint8_t *dstRow = _waveRGBA + imgRow * 256 * 4;
        for (int col = 0; col < 256; col++) {
            uint32_t count = srcRow[col];
            uint8_t *px = dstRow + col * 4;
            if (count == 0) {
                px[0] = 0; px[1] = 0; px[2] = 0; px[3] = 0;
            } else {
                // Logarithmic phosphor intensity curve
                float intensity = fminf(1.0f, log2f((float)count + 1.0f) * 0.24f);
                uint8_t g = (uint8_t)(intensity * 255.0f);
                uint8_t r = (uint8_t)(intensity * 130.0f);
                uint8_t b = (uint8_t)(intensity * 210.0f);
                px[0] = r; px[1] = g; px[2] = b; px[3] = (uint8_t)(fminf(1.0f, intensity + 0.25f) * 255.0f);
            }
        }
    }

    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef bmp = CGBitmapContextCreate(_waveRGBA, 256, 128, 8, 256 * 4, cs,
                                             kCGImageAlphaPremultipliedLast | kCGBitmapByteOrder32Big);
    if (bmp) {
        CGImageRef cgImg = CGBitmapContextCreateImage(bmp);
        if (cgImg) {
            _waveformImageView.image = [UIImage imageWithCGImage:cgImg];
            CGImageRelease(cgImg);
        }
        CGContextRelease(bmp);
    }
    CGColorSpaceRelease(cs);
    [self setNeedsDisplay];
}

- (void)drawRect:(CGRect)rect {
    CGContextRef ctx = UIGraphicsGetCurrentContext();
    if (!ctx) return;

    CGRect plot = CGRectMake(6, 20, rect.size.width - 12, rect.size.height - 26);
    if (plot.size.width <= 10 || plot.size.height <= 10) return;

    // Graticule lines (0, 25, 50, 75, 100 IRE)
    [[UIColor colorWithRed:93/255. green:118/255. blue:132/255. alpha:0.8] setStroke];
    CGContextSetLineWidth(ctx, 0.5);
    for (int i = 0; i <= 4; i++) {
        CGFloat y = plot.origin.y + plot.size.height * (i / 4.0);
        CGContextMoveToPoint(ctx, plot.origin.x, y);
        CGContextAddLineToPoint(ctx, CGRectGetMaxX(plot), y);
    }
    CGContextStrokePath(ctx);

    if (_scopeMode == CMScopeModeWaveformLuma || !_hasHistData) return;

    // Draw 256-bin Histogram
    if (_histRGBMode) {
        [self drawHistogramChannel:ctx plot:plot bins:&_histBins[0]   color:[UIColor colorWithRed:0.95 green:0.22 blue:0.22 alpha:0.65]];
        [self drawHistogramChannel:ctx plot:plot bins:&_histBins[256] color:[UIColor colorWithRed:0.18 green:0.85 blue:0.38 alpha:0.65]];
        [self drawHistogramChannel:ctx plot:plot bins:&_histBins[512] color:[UIColor colorWithRed:0.20 green:0.62 blue:1.00 alpha:0.65]];
    } else {
        [self drawHistogramChannel:ctx plot:plot bins:&_histBins[768] color:[[UIColor colorWithRed:247/255. green:251/255. blue:253/255. alpha:1] colorWithAlphaComponent:0.82]];
    }
}

- (void)drawHistogramChannel:(CGContextRef)ctx plot:(CGRect)plot bins:(const uint32_t *)bins color:(UIColor *)color {
    uint32_t maxVal = 1;
    for (int i = 2; i < 254; i++) { // Ignore extreme 0/255 clip spikes for scale
        if (bins[i] > maxVal) maxVal = bins[i];
    }
    CGFloat logMax = log2((double)maxVal + 1.0);

    UIBezierPath *path = [UIBezierPath bezierPath];
    [path moveToPoint:CGPointMake(plot.origin.x, CGRectGetMaxY(plot))];
    for (int i = 0; i < 256; i++) {
        CGFloat x = plot.origin.x + (i / 255.0) * plot.size.width;
        CGFloat norm = MIN(1.0, log2((double)bins[i] + 1.0) / logMax);
        CGFloat y = CGRectGetMaxY(plot) - norm * plot.size.height;
        [path addLineToPoint:CGPointMake(x, y)];
    }
    [path addLineToPoint:CGPointMake(CGRectGetMaxX(plot), CGRectGetMaxY(plot))];
    [path closePath];
    [color setFill];
    [path fill];
}

@end

#pragma mark - False Color IRE Legend Bar (18pt wide)

@interface CMFalseColorLegendView : UIView
@end

@implementation CMFalseColorLegendView

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [CMTheme overlayBgColor];
    self.layer.cornerRadius = 2.0;
    self.userInteractionEnabled = NO;
    return self;
}

- (void)drawRect:(CGRect)rect {
    NSArray<UIColor *> *colors = @[
        [UIColor colorWithRed:0.95 green:0.10 blue:0.10 alpha:1.0], // 100
        [UIColor colorWithRed:0.98 green:0.50 blue:0.08 alpha:1.0], // 95
        [UIColor colorWithRed:0.95 green:0.85 blue:0.15 alpha:1.0], // 85
        [UIColor colorWithRed:0.75 green:0.75 blue:0.75 alpha:1.0], // 70
        [UIColor colorWithRed:0.95 green:0.55 blue:0.68 alpha:1.0], // 55 Skin
        [UIColor colorWithRed:0.15 green:0.78 blue:0.25 alpha:1.0], // 42 Mid Gray
        [UIColor colorWithRed:0.35 green:0.35 blue:0.35 alpha:1.0], // 25
        [UIColor colorWithRed:0.00 green:0.55 blue:0.85 alpha:1.0], // 10
        [UIColor colorWithRed:0.00 green:0.18 blue:0.85 alpha:1.0], // 4
        [UIColor colorWithRed:0.32 green:0.00 blue:0.55 alpha:1.0]  // 0
    ];
    CGFloat segH = rect.size.height / colors.count;
    for (NSUInteger i = 0; i < colors.count; i++) {
        [colors[i] setFill];
        UIRectFill(CGRectMake(2, i * segH + 1, rect.size.width - 4, segH - 1));
    }
}

@end

#pragma mark - CMScopeOverlayView

@interface CMScopeOverlayView ()
@property (nonatomic, assign) CMRenderConfig config;
@property (nonatomic, strong) CAShapeLayer *guidesLayer;
@property (nonatomic, strong) CAShapeLayer *primaryGuideLayer;   // frame-guide + safe-area outline (1pt, #F2F4F7 @ 0.90)
@property (nonatomic, strong) CMFalseColorLegendView *falseColorLegend;
@property (nonatomic, strong) CMFloatingScopeWindow *scopeWindow;
@property (nonatomic, strong) UIView *zoomPiPContainer;
@property (nonatomic, strong) UIView *zoomPiPViewportBox;
@property (nonatomic, strong) UILabel *zoomBadgeLabel;
@property (nonatomic, strong) UILabel *frozenBannerLabel;
@property (nonatomic, strong) UILabel *switchingFPSBannerLabel;
@property (nonatomic, assign) BOOL switchingPreviewFPSActive;
@property (nonatomic, assign) CGPoint scopeCustomOrigin;
@property (nonatomic, assign) BOOL scopeManuallyPositioned;
@end

@implementation CMScopeOverlayView

@synthesize videoSize = _videoSize;

- (instancetype)initWithFrame:(CGRect)frame {
    self = [super initWithFrame:frame];
    if (!self) return nil;
    self.backgroundColor = [UIColor clearColor];
    self.opaque = NO;
    _config = CMRenderConfigDefault();

    _guidesLayer = [CAShapeLayer layer];
    _guidesLayer.fillColor = [UIColor clearColor].CGColor;
    _guidesLayer.strokeColor = [[CMTheme textPrimaryColor] colorWithAlphaComponent:0.55].CGColor;
    _guidesLayer.lineWidth = kCMHairlineWidth; // 1 physical px @2x
    [self.layer addSublayer:_guidesLayer];

    // 1pt solid #F2F4F7 alpha 0.90: frame guide rect + safe area rect (contract §1.4)
    _primaryGuideLayer = [CAShapeLayer layer];
    _primaryGuideLayer.fillColor = [UIColor clearColor].CGColor;
    _primaryGuideLayer.strokeColor = [[CMTheme textPrimaryColor] colorWithAlphaComponent:0.90].CGColor;
    _primaryGuideLayer.lineWidth = 1.0;
    [self.layer addSublayer:_primaryGuideLayer];

    _falseColorLegend = [[CMFalseColorLegendView alloc] init];
    _falseColorLegend.hidden = YES;
    [self addSubview:_falseColorLegend];

    _scopeWindow = [[CMFloatingScopeWindow alloc] initWithFrame:CGRectMake(14, 0, 240, 124)];
    _scopeWindow.hidden = YES;
    UIPanGestureRecognizer *pan = [[UIPanGestureRecognizer alloc] initWithTarget:self action:@selector(handleScopePan:)];
    [_scopeWindow addGestureRecognizer:pan];
    [self addSubview:_scopeWindow];

    // Focus Zoom PiP Navigator
    _zoomPiPContainer = [[UIView alloc] init];
    _zoomPiPContainer.backgroundColor = [CMTheme overlayBgColor];
    _zoomPiPContainer.layer.borderColor = [CMTheme hairlineColor].CGColor;
    _zoomPiPContainer.layer.borderWidth = 1.0;
    _zoomPiPContainer.hidden = YES;
    _zoomPiPContainer.userInteractionEnabled = NO;
    [self addSubview:_zoomPiPContainer];

    _zoomPiPViewportBox = [[UIView alloc] init];
    _zoomPiPViewportBox.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
    _zoomPiPViewportBox.layer.borderWidth = 1.5;
    _zoomPiPViewportBox.backgroundColor = [[CMTheme textPrimaryColor] colorWithAlphaComponent:0.15];
    [_zoomPiPContainer addSubview:_zoomPiPViewportBox];

    _zoomBadgeLabel = [[UILabel alloc] init];
    _zoomBadgeLabel.font = [CMTheme telemetryFont];
    _zoomBadgeLabel.textColor = [CMTheme canvasBlackColor];
    _zoomBadgeLabel.backgroundColor = [CMTheme textPrimaryColor];
    _zoomBadgeLabel.textAlignment = NSTextAlignmentCenter;
    _zoomBadgeLabel.layer.cornerRadius = 2.0;
    _zoomBadgeLabel.clipsToBounds = YES;
    _zoomBadgeLabel.hidden = YES;
    [self addSubview:_zoomBadgeLabel];

    _frozenBannerLabel = [[UILabel alloc] init];
    _frozenBannerLabel.font = [UIFont systemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _frozenBannerLabel.textColor = [CMTheme canvasBlackColor];
    _frozenBannerLabel.backgroundColor = [[CMTheme warnOrangeColor] colorWithAlphaComponent:0.92];
    _frozenBannerLabel.textAlignment = NSTextAlignmentCenter;
    _frozenBannerLabel.layer.cornerRadius = 3.0;
    _frozenBannerLabel.clipsToBounds = YES;
    _frozenBannerLabel.text = CML(@"viewport.frozen_banner");
    _frozenBannerLabel.hidden = YES;
    _frozenBannerLabel.userInteractionEnabled = NO;
    [self addSubview:_frozenBannerLabel];

    _switchingFPSBannerLabel = [[UILabel alloc] init];
    _switchingFPSBannerLabel.font = [UIFont systemFontOfSize:13.0 weight:UIFontWeightSemibold];
    _switchingFPSBannerLabel.textColor = [CMTheme textPrimaryColor];
    _switchingFPSBannerLabel.backgroundColor = [CMTheme overlayBgColor];
    _switchingFPSBannerLabel.textAlignment = NSTextAlignmentCenter;
    _switchingFPSBannerLabel.layer.cornerRadius = 3.0;
    _switchingFPSBannerLabel.layer.borderColor = [CMTheme selectedInkColor].CGColor;
    _switchingFPSBannerLabel.layer.borderWidth = 1.0;
    _switchingFPSBannerLabel.clipsToBounds = YES;
    _switchingFPSBannerLabel.text = CML(@"viewport.switching_fps_banner");
    _switchingFPSBannerLabel.hidden = YES;
    _switchingFPSBannerLabel.userInteractionEnabled = NO;
    [self addSubview:_switchingFPSBannerLabel];

    return self;
}

// Pass touches through everywhere except the draggable floating scope window
- (void)setScopeGutter:(CGFloat)gutter {
    if (_scopeGutter == gutter) return;
    _scopeGutter = gutter;
    [self setNeedsLayout];
}

- (UIView *)hitTest:(CGPoint)point withEvent:(UIEvent *)event {
    if (self.hidden || self.alpha < .01 || !self.userInteractionEnabled) return nil;
    if (!_scopeWindow.hidden) {
        CGPoint p = [self convertPoint:point toView:_scopeWindow];
        if ([_scopeWindow pointInside:p withEvent:event]) {
            return _scopeWindow;
        }
    }
    return nil;
}

- (void)layoutSubviews {
    [super layoutSubviews];
    CGRect b = self.bounds;
    _guidesLayer.frame = b;
    _primaryGuideLayer.frame = b;

    // Thirds / center cross: 1 physical px; safe area & frame guide: 1pt solid.
    CGFloat px = 1.0 / MAX(1.0, self.contentScaleFactor);
    _guidesLayer.lineWidth = px;
    _primaryGuideLayer.lineWidth = 1.0;

    // Left 18pt False Color IRE legend
    CGFloat legH = MIN(260.0, b.size.height - 40.0);
    _falseColorLegend.frame = CGRectMake(8.0, (b.size.height - legH) * 0.5, 18.0, legH);

    CGFloat areaH = b.size.height + _scopeGutter;
    CGFloat scopeW = MIN(_scopeGutter > 0 ? 354 : 240, MAX(0,b.size.width-28));
    CGFloat scopeH = MIN(_scopeGutter >= 178 ? 156 : 124, MAX(0,areaH-24));
    CGRect f = CGRectMake(14, areaH-scopeH-12, scopeW, scopeH);
    if (_scopeManuallyPositioned) {
        f.origin.x = MAX(8, MIN(b.size.width-scopeW-8, _scopeCustomOrigin.x));
        f.origin.y = MAX(8, MIN(areaH-scopeH-8, _scopeCustomOrigin.y));
    }
    _scopeWindow.frame = f;

    // Focus Zoom PiP top-right (widened for "监看放大 2.0x")
    CGFloat pipW = 96.0, pipH = 54.0;
    _zoomPiPContainer.frame = CGRectMake(b.size.width - pipW - 14.0, 14.0, pipW, pipH);
    _zoomBadgeLabel.frame = CGRectMake(b.size.width - 104.0 - 14.0, 14.0 + pipH + 6.0, 104.0, 22.0);
    _frozenBannerLabel.frame = CGRectMake((b.size.width - 280.0) * 0.5, 16.0, 280.0, 30.0);
    _switchingFPSBannerLabel.frame = CGRectMake((b.size.width - 240.0) * 0.5, 16.0, 240.0, 30.0);

    [self rebuildGuidesPath];
    [self updateZoomPiPBox];
}

- (void)applyRenderConfig:(CMRenderConfig)config {
    _config = config;
    _falseColorLegend.hidden = !config.falseColorEnabled;

    BOOL showScope = (config.scopeMode != CMScopeModeOff);
    _scopeWindow.hidden = !showScope;
    if (showScope) {
        _scopeWindow.scopeMode = config.scopeMode;
    }

    [self updateViewport:config];

    _frozenBannerLabel.hidden = (_switchingPreviewFPSActive || !config.isSignalLost);
    _frozenBannerLabel.text = CML(@"viewport.frozen_banner");
    _switchingFPSBannerLabel.hidden = !_switchingPreviewFPSActive;
    _switchingFPSBannerLabel.text = CML(@"viewport.switching_fps_banner");

    [self rebuildGuidesPath];
}

- (void)setSwitchingPreviewFPS:(BOOL)switching {
    _switchingPreviewFPSActive = switching;
    _switchingFPSBannerLabel.hidden = !switching;
    _switchingFPSBannerLabel.text = CML(@"viewport.switching_fps_banner");
    _frozenBannerLabel.hidden = (switching || !_config.isSignalLost);
}

- (void)reloadLocalizedStrings {
    [self applyRenderConfig:_config];
}

// The frame guides are screen-space references and do not change while
// panning. Keep continuous input away from path construction and tool layout.
- (void)updateViewport:(CMRenderConfig)config {
    _config.zoomScale = config.zoomScale;
    _config.panOffset = config.panOffset;
    BOOL zoomed = config.zoomScale > 1.05f;
    _zoomPiPContainer.hidden = !zoomed;
    _zoomBadgeLabel.hidden = !zoomed;
    if (!zoomed) return;
    CGFloat alpha = MIN(1, (config.zoomScale-1.05)*10);
    _zoomPiPContainer.alpha = _zoomBadgeLabel.alpha = alpha;
    NSString *text = [NSString stringWithFormat:CML(@"viewport.monitor_zoom_badge"), config.zoomScale];
    if (![_zoomBadgeLabel.text isEqualToString:text]) _zoomBadgeLabel.text = text;
    [self updateZoomPiPBox];
}

- (void)updateZoomPiPBox {
    CGFloat z = MAX(1.0f, _config.zoomScale);
    CGFloat pipW = _zoomPiPContainer.bounds.size.width;
    CGFloat pipH = _zoomPiPContainer.bounds.size.height;
    CGFloat boxW = pipW / z;
    CGFloat boxH = pipH / z;
    CGFloat cx = pipW * (0.5 + _config.panOffset.x);
    CGFloat cy = pipH * (0.5 + _config.panOffset.y);
    CGRect r = CGRectMake(cx - boxW * 0.5, cy - boxH * 0.5, boxW, boxH);
    r.origin.x = MAX(0, MIN(pipW - boxW, r.origin.x));
    r.origin.y = MAX(0, MIN(pipH - boxH, r.origin.y));
    _zoomPiPViewportBox.frame = r;
}

- (CGSize)videoSize {
    return _videoSize;
}

- (void)setVideoSize:(CGSize)videoSize {
    if (CGSizeEqualToSize(_videoSize, videoSize)) return;
    _videoSize = videoSize;
    [self rebuildGuidesPath];
}

- (void)rebuildGuidesPath {
    CGRect b = self.bounds;
    UIBezierPath *guidesPath = [UIBezierPath bezierPath];
    UIBezierPath *primaryPath = [UIBezierPath bezierPath];
    if (b.size.width <= 1 || b.size.height <= 1) {
        _guidesLayer.path = guidesPath.CGPath;
        _primaryGuideLayer.path = primaryPath.CGPath;
        return;
    }

    // Aspect ratio frame guide lines (1pt solid #F2F4F7 @ 0.90)
    float targetRatio = CMFrameGuideTargetRatio(_config.frameGuideAspect);
    if (targetRatio > 0.01f) {
        float viewRatio = (float)(b.size.width / b.size.height);
        CGRect cropRect = b;
        if (targetRatio > viewRatio) {
            CGFloat h = b.size.width / targetRatio;
            cropRect = CGRectMake(0, (b.size.height - h) * 0.5, b.size.width, h);
        } else {
            CGFloat w = b.size.height * targetRatio;
            cropRect = CGRectMake((b.size.width - w) * 0.5, 0, w, b.size.height);
        }
        [primaryPath appendPath:[UIBezierPath bezierPathWithRect:cropRect]];
    }

    // Rule of thirds (1 physical px, alpha 0.55)
    if (_config.ruleOfThirdsEnabled) {
        for (int i = 1; i <= 2; i++) {
            CGFloat x = b.size.width * i / 3.0;
            CGFloat y = b.size.height * i / 3.0;
            [guidesPath moveToPoint:CGPointMake(x, 0)];
            [guidesPath addLineToPoint:CGPointMake(x, b.size.height)];
            [guidesPath moveToPoint:CGPointMake(0, y)];
            [guidesPath addLineToPoint:CGPointMake(b.size.width, y)];
        }
    }

    // Center crosshair (shared 14pt arm constant, 1 physical px, alpha 0.55)
    if (_config.centerCrossEnabled) {
        CGFloat cx = b.size.width * 0.5;
        CGFloat cy = b.size.height * 0.5;
        CGFloat arm = kCMGuideCenterCrossArm;
        [guidesPath moveToPoint:CGPointMake(cx - arm, cy)];
        [guidesPath addLineToPoint:CGPointMake(cx + arm, cy)];
        [guidesPath moveToPoint:CGPointMake(cx, cy - arm)];
        [guidesPath addLineToPoint:CGPointMake(cx, cy + arm)];
    }

    // Safe area (P1-11): shared CMSafeAreaRect geometry based on AspectFit visible video rect.
    //   1pt solid #F2F4F7 alpha 0.90; aspectNum==0 follows picture; widthPercent clamped 50..100.
    if (_config.safeAreaEnabled) {
        CGRect safeRect = CMSafeAreaRect(b,
                                         _videoSize,
                                         _config.safeAreaAspectNum,
                                         _config.safeAreaAspectDen,
                                         _config.safeAreaWidthPercent);
        if (!CGRectIsEmpty(safeRect) && safeRect.size.width > 1.0 && safeRect.size.height > 1.0) {
            [primaryPath appendPath:[UIBezierPath bezierPathWithRect:safeRect]];
        }
    }

    _guidesLayer.path = guidesPath.CGPath;
    _primaryGuideLayer.path = primaryPath.CGPath;
}

- (void)updateHistogramBins:(const uint32_t *)bins rgbMode:(BOOL)rgbMode {
    [_scopeWindow updateHistogramBins:bins rgbMode:rgbMode];
}

- (void)updateWaveformGrid:(const uint32_t *)grid {
    [_scopeWindow updateWaveformGrid:grid];
}

#pragma mark - Scope Window Drag & Corner Snap

- (void)handleScopePan:(UIPanGestureRecognizer *)gr {
    CGPoint tr = [gr translationInView:self];
    [gr setTranslation:CGPointZero inView:self];

    CGRect f = _scopeWindow.frame;
    f.origin.x += tr.x;
    f.origin.y += tr.y;
    f.origin.x = MAX(8.0, MIN(self.bounds.size.width - f.size.width - 8.0, f.origin.x));
    f.origin.y = MAX(8.0, MIN(self.bounds.size.height + _scopeGutter - f.size.height - 8.0, f.origin.y));
    _scopeWindow.frame = f;
    _scopeCustomOrigin = f.origin;
    _scopeManuallyPositioned = YES;

    if (gr.state == UIGestureRecognizerStateEnded) {
        // Snap gently to nearest corner
        CGFloat midX = self.bounds.size.width * 0.5;
        CGFloat midY = (self.bounds.size.height + _scopeGutter) * 0.5;
        CGFloat targetX = (CGRectGetMidX(f) < midX) ? 14.0 : (self.bounds.size.width - f.size.width - 14.0);
        CGFloat targetY = (CGRectGetMidY(f) < midY) ? 14.0 : (self.bounds.size.height + _scopeGutter - f.size.height - 12.0);
        _scopeCustomOrigin = CGPointMake(targetX, targetY);
        [UIView animateWithDuration:0.20 animations:^{
            CGRect sf = self->_scopeWindow.frame;
            sf.origin = self->_scopeCustomOrigin;
            self->_scopeWindow.frame = sf;
        }];
    }
}

@end
