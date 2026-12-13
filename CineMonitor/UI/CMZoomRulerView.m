//
//  CMZoomRulerView.m
//  CineMonitor
//

#import "CMZoomRulerView.h"
#import "CMTheme.h"
#import <math.h>

@interface CMZoomRulerView () <UIScrollViewDelegate>
@property (nonatomic, assign, readwrite) CMZoomRulerOrientation orientation;
@property (nonatomic, assign, readwrite) float minZoom;
@property (nonatomic, assign, readwrite) float maxZoom;
@property (nonatomic, assign, readwrite) float currentZoom;
@property (nonatomic, assign, readwrite) BOOL isInteracting;

@property (nonatomic, strong) UIScrollView *scrollView;
@property (nonatomic, strong) UIView *trackContainer;
@property (nonatomic, strong) CAShapeLayer *minorTicksLayer;
@property (nonatomic, strong) CAShapeLayer *majorTicksLayer;
@property (nonatomic, strong) CAShapeLayer *opticalStopsLayer;
@property (nonatomic, strong) NSMutableArray<CATextLayer *> *stopLabels;
@property (nonatomic, strong) UIView *needleView;

@property (nonatomic, copy) NSArray<NSNumber *> *opticalStops;
@property (nonatomic, assign) CGFloat trackLength;
@property (nonatomic, assign) CGFloat leadPadding;
@property (nonatomic, assign) BOOL programmaticScroll;
@property (nonatomic, assign) CGSize lastLayoutSize;
@end

@implementation CMZoomRulerView

- (instancetype)initWithOrientation:(CMZoomRulerOrientation)orientation {
    self = [super initWithFrame:CGRectZero];
    if (!self) return nil;

    _orientation = orientation;
    _minZoom = 0.5f;
    _maxZoom = 15.0f;
    _currentZoom = 1.0f;
    _opticalStops = @[@0.5, @1.0];
    _trackLength = (orientation == CMZoomRulerOrientationHorizontal) ? 580.0 : 380.0;
    _stopLabels = [NSMutableArray array];

    self.backgroundColor = [CMTheme chromeBgColor];
    self.layer.cornerRadius = 3.0;
    self.layer.borderWidth = kCMHairlineWidth;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.clipsToBounds = YES;

    _scrollView = [[UIScrollView alloc] init];
    _scrollView.showsHorizontalScrollIndicator = NO;
    _scrollView.showsVerticalScrollIndicator = NO;
    _scrollView.bounces = YES;
    _scrollView.alwaysBounceHorizontal = (orientation == CMZoomRulerOrientationHorizontal);
    _scrollView.alwaysBounceVertical = (orientation == CMZoomRulerOrientationVertical);
    _scrollView.decelerationRate = UIScrollViewDecelerationRateFast;
    _scrollView.delegate = self;
    [self addSubview:_scrollView];

    _trackContainer = [[UIView alloc] init];
    _trackContainer.backgroundColor = [UIColor clearColor];
    _trackContainer.userInteractionEnabled = NO;
    [_scrollView addSubview:_trackContainer];

    _minorTicksLayer = [CAShapeLayer layer];
    _minorTicksLayer.strokeColor = [[CMTheme textSecondaryColor] colorWithAlphaComponent:0.50].CGColor;
    _minorTicksLayer.fillColor = [UIColor clearColor].CGColor;
    _minorTicksLayer.lineWidth = 1.0;
    [_trackContainer.layer addSublayer:_minorTicksLayer];

    _majorTicksLayer = [CAShapeLayer layer];
    _majorTicksLayer.strokeColor = [[CMTheme textPrimaryColor] colorWithAlphaComponent:0.85].CGColor;
    _majorTicksLayer.fillColor = [UIColor clearColor].CGColor;
    _majorTicksLayer.lineWidth = 1.5;
    [_trackContainer.layer addSublayer:_majorTicksLayer];

    _opticalStopsLayer = [CAShapeLayer layer];
    _opticalStopsLayer.strokeColor = [CMTheme paramAmberColor].CGColor;
    _opticalStopsLayer.fillColor = [UIColor clearColor].CGColor;
    _opticalStopsLayer.lineWidth = 2.0;
    [_trackContainer.layer addSublayer:_opticalStopsLayer];

    // Fixed center indicator needle
    _needleView = [[UIView alloc] init];
    _needleView.backgroundColor = [CMTheme paramAmberColor];
    _needleView.userInteractionEnabled = NO;
    [self addSubview:_needleView];

    return self;
}

#pragma mark - Logarithmic Mapping (High Precision around 0.5x..3.0x)

- (float)normalizedForZoom:(float)z {
    float lo = fmaxf(0.25f, _minZoom);
    float hi = fmaxf(lo + 0.05f, _maxZoom);
    float c = fmaxf(lo, fminf(hi, z));
    return logf(c / lo) / logf(hi / lo);
}

- (float)zoomForNormalized:(float)norm {
    float lo = fmaxf(0.25f, _minZoom);
    float hi = fmaxf(lo + 0.05f, _maxZoom);
    float t = fmaxf(0.0f, fminf(1.0f, norm));
    float raw = lo * powf(hi / lo, t);
    // Ultra-smooth 0.02x micro-steps below 2.0x, 0.05x for 2..4x, 0.1x above 4x
    float step = (raw < 2.0f) ? 50.0f : ((raw < 4.0f) ? 20.0f : 10.0f);
    return fmaxf(lo, fminf(hi, roundf(raw * step) / step));
}

- (CGFloat)offsetForZoom:(float)z {
    float norm = [self normalizedForZoom:z];
    if (_orientation == CMZoomRulerOrientationHorizontal) {
        return (CGFloat)norm * _trackLength;
    } else {
        // Vertical: scrolling down pulls top (maxZoom) to center; scrolling up pulls bottom (minZoom)
        // So offset 0 = maxZoom (top), offset _trackLength = minZoom (bottom) -> intuitive drag up to zoom in!
        return (CGFloat)(1.0f - norm) * _trackLength;
    }
}

- (float)zoomForOffset:(CGFloat)offset {
    if (_trackLength <= 1.0) return _minZoom;
    float frac = (float)(offset / _trackLength);
    float norm = (_orientation == CMZoomRulerOrientationHorizontal) ? frac : (1.0f - frac);
    return [self zoomForNormalized:norm];
}

#pragma mark - Public API

- (void)configureMinZoom:(float)minZoom
                 maxZoom:(float)maxZoom
            opticalStops:(NSArray<NSNumber *> *)opticalStops {
    float newMin = fmaxf(0.25f, minZoom);
    float newMax = fmaxf(newMin + 0.05f, maxZoom);
    NSArray<NSNumber *> *stops = opticalStops.count ? opticalStops : @[@(newMin)];

    BOOL changed = (fabsf(newMin - _minZoom) > 0.01f) ||
                   (fabsf(newMax - _maxZoom) > 0.01f) ||
                   ![stops isEqualToArray:_opticalStops];
    if (!changed) return;

    _minZoom = newMin;
    _maxZoom = newMax;
    _opticalStops = [stops copy];
    _currentZoom = fmaxf(_minZoom, fminf(_maxZoom, _currentZoom));

    [self rebuildTickLayers];
    if (!_isInteracting) {
        [self scrollToZoom:_currentZoom animated:NO];
    }
}

- (void)setZoomFromCamera:(float)zoom animated:(BOOL)animated {
    if (_isInteracting) return; // Never fight user's finger during drag!
    float clamped = fmaxf(_minZoom, fminf(_maxZoom, zoom));
    if (fabsf(clamped - _currentZoom) < 0.02f) return;
    _currentZoom = clamped;
    [self scrollToZoom:clamped animated:animated];
}

- (void)setZoomFromUserAction:(float)zoom animated:(BOOL)animated {
    float clamped = fmaxf(_minZoom, fminf(_maxZoom, zoom));
    _currentZoom = clamped;
    [self scrollToZoom:clamped animated:animated];
}

- (void)scrollToZoom:(float)zoom animated:(BOOL)animated {
    CGFloat off = [self offsetForZoom:zoom];
    CGPoint pt = (_orientation == CMZoomRulerOrientationHorizontal)
        ? CGPointMake(off, 0.0)
        : CGPointMake(0.0, off);
    _programmaticScroll = YES;
    [_scrollView setContentOffset:pt animated:animated];
    _programmaticScroll = NO;
}

#pragma mark - Layout & Pre-built CAShapeLayer Ticks

- (void)layoutSubviews {
    [super layoutSubviews];
    CGSize sz = self.bounds.size;
    if (sz.width < 1.0 || sz.height < 1.0) return;

    _scrollView.frame = self.bounds;
    if (_orientation == CMZoomRulerOrientationHorizontal) {
        _needleView.frame = CGRectMake(floor(sz.width * 0.5) - 1.0, 2.0, 2.0, sz.height - 4.0);
    } else {
        _needleView.frame = CGRectMake(2.0, floor(sz.height * 0.5) - 1.0, sz.width - 4.0, 2.0);
    }

    if (!CGSizeEqualToSize(sz, _lastLayoutSize)) {
        _lastLayoutSize = sz;
        [self rebuildTickLayers];
        if (!_isInteracting) {
            [self scrollToZoom:_currentZoom animated:NO];
        }
    }
}

- (void)rebuildTickLayers {
    CGSize sz = self.bounds.size;
    if (sz.width < 1.0 || sz.height < 1.0) return;

    for (CATextLayer *tl in _stopLabels) [tl removeFromSuperlayer];
    [_stopLabels removeAllObjects];

    UIBezierPath *minorPath = [UIBezierPath bezierPath];
    UIBezierPath *majorPath = [UIBezierPath bezierPath];
    UIBezierPath *stopPath  = [UIBezierPath bezierPath];

    CGFloat scale = [UIScreen mainScreen].scale;
    const NSInteger totalTicks = 72;

    if (_orientation == CMZoomRulerOrientationHorizontal) {
        _leadPadding = sz.width * 0.5;
        CGFloat contentW = _leadPadding * 2.0 + _trackLength;
        _scrollView.contentSize = CGSizeMake(contentW, sz.height);
        _trackContainer.frame = CGRectMake(0, 0, contentW, sz.height);

        for (NSInteger i = 0; i <= totalTicks; i++) {
            CGFloat x = _leadPadding + (_trackLength * i / (CGFloat)totalTicks);
            BOOL major = (i % 5 == 0);
            CGFloat tickH = major ? sz.height * 0.48 : sz.height * 0.26;
            UIBezierPath *p = major ? majorPath : minorPath;
            [p moveToPoint:CGPointMake(x, sz.height - tickH - 3.0)];
            [p addLineToPoint:CGPointMake(x, sz.height - 3.0)];
        }

        // Highlight real optical stops & integer marks
        for (NSNumber *stopNum in _opticalStops) {
            float sv = stopNum.floatValue;
            if (sv < _minZoom - 0.01f || sv > _maxZoom + 0.01f) continue;
            CGFloat x = _leadPadding + [self offsetForZoom:sv];
            [stopPath moveToPoint:CGPointMake(x, sz.height - sz.height * 0.60 - 3.0)];
            [stopPath addLineToPoint:CGPointMake(x, sz.height - 3.0)];

            CATextLayer *tl = [self makeStopLabelForZoom:sv scale:scale];
            tl.frame = CGRectMake(x - 16.0, 2.0, 32.0, 12.0);
            [_trackContainer.layer addSublayer:tl];
            [_stopLabels addObject:tl];
        }
    } else {
        _leadPadding = sz.height * 0.5;
        CGFloat contentH = _leadPadding * 2.0 + _trackLength;
        _scrollView.contentSize = CGSizeMake(sz.width, contentH);
        _trackContainer.frame = CGRectMake(0, 0, sz.width, contentH);

        for (NSInteger i = 0; i <= totalTicks; i++) {
            CGFloat y = _leadPadding + (_trackLength * i / (CGFloat)totalTicks);
            BOOL major = (i % 5 == 0);
            CGFloat tickW = major ? sz.width * 0.46 : sz.width * 0.24;
            UIBezierPath *p = major ? majorPath : minorPath;
            [p moveToPoint:CGPointMake((sz.width - tickW) * 0.5, y)];
            [p addLineToPoint:CGPointMake((sz.width + tickW) * 0.5, y)];
        }

        for (NSNumber *stopNum in _opticalStops) {
            float sv = stopNum.floatValue;
            if (sv < _minZoom - 0.01f || sv > _maxZoom + 0.01f) continue;
            CGFloat y = _leadPadding + [self offsetForZoom:sv];
            CGFloat tickW = sz.width * 0.68;
            [stopPath moveToPoint:CGPointMake((sz.width - tickW) * 0.5, y)];
            [stopPath addLineToPoint:CGPointMake((sz.width + tickW) * 0.5, y)];
        }
    }

    _minorTicksLayer.path = minorPath.CGPath;
    _majorTicksLayer.path = majorPath.CGPath;
    _opticalStopsLayer.path = stopPath.CGPath;
}

- (CATextLayer *)makeStopLabelForZoom:(float)z scale:(CGFloat)scale {
    CATextLayer *tl = [CATextLayer layer];
    tl.contentsScale = scale;
    tl.alignmentMode = kCAAlignmentCenter;
    tl.fontSize = 9.5;
    tl.foregroundColor = [CMTheme paramAmberColor].CGColor;
    tl.string = (fabsf(z - roundf(z)) < 0.05f)
        ? [NSString stringWithFormat:@"%.0fx", z]
        : [NSString stringWithFormat:@"%.1fx", z];
    return tl;
}

#pragma mark - UIScrollViewDelegate (Pure 120Hz ProMotion)

- (void)scrollViewWillBeginDragging:(UIScrollView *)scrollView {
    _isInteracting = YES;
    self.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    if (self.onBeginInteraction) self.onBeginInteraction();
}

- (void)scrollViewDidScroll:(UIScrollView *)scrollView {
    // Strictly ignore programmatic setContentOffset:animated:YES callbacks
    if (_programmaticScroll || !_isInteracting) return;
    CGFloat off = (_orientation == CMZoomRulerOrientationHorizontal)
        ? scrollView.contentOffset.x
        : scrollView.contentOffset.y;
    float nextZoom = [self zoomForOffset:off];
    if (fabsf(nextZoom - _currentZoom) < 0.001f) return;
    _currentZoom = nextZoom;
    if (self.onZoomChanged) self.onZoomChanged(nextZoom);
}

- (void)scrollViewWillEndDragging:(UIScrollView *)scrollView
                     withVelocity:(CGPoint)velocity
              targetContentOffset:(inout CGPoint *)targetContentOffset {
    // Gentle magnetic snap to physical optical stops when velocity is low
    CGFloat vel = (_orientation == CMZoomRulerOrientationHorizontal) ? fabs(velocity.x) : fabs(velocity.y);
    if (vel > 0.55) return;

    CGFloat targetOff = (_orientation == CMZoomRulerOrientationHorizontal) ? targetContentOffset->x : targetContentOffset->y;
    CGFloat snapThreshold = 7.5;
    for (NSNumber *stopNum in _opticalStops) {
        CGFloat stopOff = [self offsetForZoom:stopNum.floatValue];
        if (fabs(targetOff - stopOff) <= snapThreshold) {
            if (_orientation == CMZoomRulerOrientationHorizontal) {
                targetContentOffset->x = stopOff;
            } else {
                targetContentOffset->y = stopOff;
            }
            break;
        }
    }
}

- (void)scrollViewDidEndDragging:(UIScrollView *)scrollView willDecelerate:(BOOL)decelerate {
    if (!decelerate) {
        [self finishUserInteraction];
    }
}

- (void)scrollViewDidEndDecelerating:(UIScrollView *)scrollView {
    [self finishUserInteraction];
}

- (void)finishUserInteraction {
    _isInteracting = NO;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    if (self.onEndInteraction) self.onEndInteraction(_currentZoom);
}

@end
