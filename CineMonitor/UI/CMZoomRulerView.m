//
//  CMZoomRulerView.m
//  CineMonitor
//

#import "CMZoomRulerView.h"
#import "CMTheme.h"
#import <math.h>
#import <QuartzCore/QuartzCore.h>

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
@property (nonatomic) BOOL trackingTouch;
@property (nonatomic) CGFloat anchorTouch, anchorOffset, lastCoordinate, velocity;
@property (nonatomic) NSTimeInterval lastEvent;
@property (nonatomic, strong) CADisplayLink *settleLink;
@property (nonatomic) CGFloat settleStart, settleEnd;
@property (nonatomic) CFTimeInterval settleTime;
@property (nonatomic, assign) CGSize lastLayoutSize;
@property (nonatomic) BOOL railHorizontal;
@property (nonatomic, strong) CATextLayer *upperHint, *lowerHint;
@property (nonatomic, weak) CATextLayer *upperSource, *lowerSource;
@property (nonatomic, assign) CGPoint lastTapPoint;
@property (nonatomic, assign) NSTimeInterval lastTapTime;
@property (nonatomic, assign) BOOL hasLastTapPoint;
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
    _trackLength = (orientation == CMZoomRulerOrientationHorizontal) ? 960 : 680;
    _stopLabels = [NSMutableArray array];

    self.backgroundColor = orientation == CMZoomRulerOrientationVertical ? [CMTheme surfaceColor] : [CMTheme chromeBgColor];
    self.layer.cornerRadius = orientation == CMZoomRulerOrientationVertical ? 4 : 3;
    self.layer.borderWidth = kCMHairlineWidth;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    self.clipsToBounds = YES;

    _scrollView = [[UIScrollView alloc] init];
    _scrollView.showsHorizontalScrollIndicator = NO;
    _scrollView.showsVerticalScrollIndicator = NO;
    _scrollView.bounces = NO;
    _scrollView.directionalLockEnabled = YES;
    // Only the outer control owns the touch. No delayed pan recognition or
    // unbounded UIScrollView fling while operating a live camera.
    _scrollView.userInteractionEnabled = NO;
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
    _opticalStopsLayer.strokeColor = [CMTheme textPrimaryColor].CGColor;
    _opticalStopsLayer.fillColor = [UIColor clearColor].CGColor;
    _opticalStopsLayer.lineWidth = 2.0;
    [_trackContainer.layer addSublayer:_opticalStopsLayer];

    // Fixed center indicator needle
    _needleView = [[UIView alloc] init];
    _needleView.backgroundColor = _orientation == CMZoomRulerOrientationHorizontal ? [CMTheme paramAmberColor] : [CMTheme textPrimaryColor];
    _needleView.userInteractionEnabled = NO;
    [self addSubview:_needleView];

    return self;
}

- (void)setRailHorizontal:(BOOL)horizontal {
    if (_railHorizontal == horizontal) return;
    [self finishUserInteraction];
    _railHorizontal = horizontal;
    _orientation = horizontal ? CMZoomRulerOrientationHorizontal : CMZoomRulerOrientationVertical;
    _trackLength = horizontal ? 960 : 680;
    _lastLayoutSize = CGSizeZero;
    _hasLastTapPoint = NO;
    [self setNeedsLayout];
}

- (void)didMoveToWindow {
    [super didMoveToWindow];
    if (self.window == nil) {
        [self finishUserInteraction];
    }
}

- (void)setHidden:(BOOL)hidden {
    if (hidden) {
        [self finishUserInteraction];
    }
    [super setHidden:hidden];
}

- (void)endInteractionIfNeeded {
    [self finishUserInteraction];
}

- (void)jumpAtPoint:(CGPoint)p {
    if (_isInteracting || _trackLength <= 1 || self.hidden) return;
    // BUG-6(d): rapid repeated taps must not ratchet the zoom to the range end. Coalesce taps
    // within a short lockout and make re-tapping the same spot idempotent until the user drags,
    // taps elsewhere, or the zoom is changed externally.
    NSTimeInterval now = CACurrentMediaTime();
    if (_hasLastTapPoint && hypot(p.x - _lastTapPoint.x, p.y - _lastTapPoint.y) <= 8.0) return;
    if (now - _lastTapTime < 0.60) return;
    _lastTapTime = now;
    _lastTapPoint = p;
    _hasLastTapPoint = YES;
    BOOL horizontal = (_orientation == CMZoomRulerOrientationHorizontal);
    CGFloat curOff = horizontal ? _scrollView.contentOffset.x : _scrollView.contentOffset.y;
    CGFloat delta = horizontal
        ? (p.x - self.bounds.size.width * 0.5)
        : (p.y - self.bounds.size.height * 0.5);
    CGFloat maxOff = horizontal
        ? MAX(0.0, _scrollView.contentSize.width - _scrollView.bounds.size.width)
        : MAX(0.0, _scrollView.contentSize.height - _scrollView.bounds.size.height);
    if (maxOff < 1.0) maxOff = _trackLength;
    CGFloat newOff = MAX(0.0, MIN(maxOff, curOff + delta));
    float nextZoom = [self zoomForOffset:newOff];

    // Tap = begin (current) -> jump -> finish; guarantees final commit exactly once.
    _isInteracting = YES;
    self.layer.borderColor = [CMTheme paramAmberColor].CGColor;
    if (self.onBeginInteraction) self.onBeginInteraction();
    _currentZoom = nextZoom;
    [self scrollToZoom:nextZoom animated:NO];
    if (self.onZoomChanged) self.onZoomChanged(nextZoom);
    [self finishUserInteraction];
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
    // Keep the logarithmic scale continuous on either side of 2x and 4x.
    // Only round for display. Camera writes are paced independently.
    return fmaxf(lo, fminf(hi, raw));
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
    _hasLastTapPoint = NO;

    [self rebuildTickLayers];
    if (!_isInteracting) {
        [self scrollToZoom:_currentZoom animated:NO];
    }
}

- (void)setZoomFromCamera:(float)zoom animated:(BOOL)animated {
    if (_isInteracting || self.tracking) return; // Never fight user's finger during drag!
    float clamped = fmaxf(_minZoom, fminf(_maxZoom, zoom));
    if (fabsf(clamped - _currentZoom) < 0.002f) return;
    _currentZoom = clamped;
    _hasLastTapPoint = NO;
    [self scrollToZoom:clamped animated:animated];
}

- (void)setZoomFromUserAction:(float)zoom animated:(BOOL)animated {
    float clamped = fmaxf(_minZoom, fminf(_maxZoom, zoom));
    _currentZoom = clamped;
    _hasLastTapPoint = NO;
    [self scrollToZoom:clamped animated:animated];
}

- (void)scrollToZoom:(float)zoom animated:(BOOL)animated {
    CGFloat off = [self offsetForZoom:zoom];
    CGPoint pt = (_orientation == CMZoomRulerOrientationHorizontal)
        ? CGPointMake(off, 0.0)
        : CGPointMake(0.0, off);
    if (fabs(_scrollView.contentOffset.x-pt.x) < .25 && fabs(_scrollView.contentOffset.y-pt.y) < .25) return;
    [_scrollView setContentOffset:pt animated:animated && !UIAccessibilityIsReduceMotionEnabled()];
}

#pragma mark - Layout & Pre-built CAShapeLayer Ticks

- (void)layoutSubviews {
    [super layoutSubviews];
    CGSize sz = self.bounds.size;
    if (sz.width < 1.0 || sz.height < 1.0) return;

    _scrollView.frame = self.bounds;
    if (_orientation == CMZoomRulerOrientationHorizontal) {
        _needleView.frame = CGRectMake(floor(sz.width * 0.5) - 1.0, floor(sz.height*.5), 2.0, ceil(sz.height*.5)-4);
    } else {
        _needleView.frame = CGRectMake(3, floor(sz.height * .5)-1, sz.width-38, 2);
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
    const NSInteger totalTicks = lround(_trackLength/8);

    if (_orientation == CMZoomRulerOrientationHorizontal) {
        _leadPadding = sz.width * 0.5;
        CGFloat contentW = _leadPadding * 2.0 + _trackLength;
        _scrollView.contentSize = CGSizeMake(contentW, sz.height);
        _trackContainer.frame = CGRectMake(0, 0, contentW, sz.height);

        for (NSInteger i = 0; i <= totalTicks; i++) {
            CGFloat x = _leadPadding + (_trackLength * i / (CGFloat)totalTicks);
            BOOL major = (i % 5 == 0);
            CGFloat tickH = major ? sz.height * 0.35 : sz.height * 0.19;
            UIBezierPath *p = major ? majorPath : minorPath;
            [p moveToPoint:CGPointMake(x, sz.height - tickH - 3.0)];
            [p addLineToPoint:CGPointMake(x, sz.height - 3.0)];
        }

        // Highlight real optical stops & integer marks
        for (NSNumber *stopNum in _opticalStops) {
            float sv = stopNum.floatValue;
            if (sv < _minZoom - 0.01f || sv > _maxZoom + 0.01f) continue;
            CGFloat x = _leadPadding + [self offsetForZoom:sv];
            [stopPath moveToPoint:CGPointMake(x, sz.height - sz.height * 0.42 - 3.0)];
            [stopPath addLineToPoint:CGPointMake(x, sz.height - 3.0)];

            CATextLayer *tl = [self makeStopLabelForZoom:sv scale:scale];
            tl.frame = CGRectMake(x - 22, 3, 44, 18);
            tl.hidden = !_railHorizontal && fabs(x - _scrollView.contentOffset.x - sz.width/2) < 59;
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
            CGFloat tickW = sz.width * (major ? .52 : .28);
            UIBezierPath *p = major ? majorPath : minorPath;
            [p moveToPoint:CGPointMake((sz.width - tickW) * 0.5, y)];
            [p addLineToPoint:CGPointMake((sz.width + tickW) * 0.5, y)];
        }

        for (NSNumber *stopNum in _opticalStops) {
            float sv = stopNum.floatValue;
            if (sv < _minZoom - 0.01f || sv > _maxZoom + 0.01f) continue;
            CGFloat y = _leadPadding + [self offsetForZoom:sv];
            [stopPath moveToPoint:CGPointMake(6,y)];
            [stopPath addLineToPoint:CGPointMake(sz.width-38,y)];
            CATextLayer *tl = [self makeStopLabelForZoom:sv scale:scale];
            CGFloat textW = ceil([(NSString *)tl.string sizeWithAttributes:@{NSFontAttributeName:[UIFont systemFontOfSize:12]}].width)+3;
            tl.frame = CGRectMake(sz.width-5-textW,y-8,textW,15);
            tl.backgroundColor = self.backgroundColor.CGColor;
            [_trackContainer.layer addSublayer:tl];
            [_stopLabels addObject:tl];
        }
    }
    [_upperHint removeFromSuperlayer];
    [_lowerHint removeFromSuperlayer];
    _upperSource = _lowerSource = nil;
    if (_orientation == CMZoomRulerOrientationVertical) {
        _upperHint = [self makeStopLabelForZoom:1 scale:scale];
        _lowerHint = [self makeStopLabelForZoom:1 scale:scale];
        _upperHint.frame = CGRectMake(sz.width-48,2,43,15);
        _lowerHint.frame = CGRectMake(sz.width-48,sz.height-18,43,15);
        for (CATextLayer *hint in @[_upperHint,_lowerHint]) {
            hint.backgroundColor = self.backgroundColor.CGColor;
            hint.foregroundColor = [CMTheme textSecondaryColor].CGColor;
            hint.hidden = YES;
            [self.layer addSublayer:hint];
        }
        [self updateRailHints];
    }

    _minorTicksLayer.path = minorPath.CGPath;
    _majorTicksLayer.path = majorPath.CGPath;
    _opticalStopsLayer.path = stopPath.CGPath;
}

- (CATextLayer *)makeStopLabelForZoom:(float)z scale:(CGFloat)scale {
    CATextLayer *tl = [CATextLayer layer];
    tl.contentsScale = scale;
    tl.alignmentMode = kCAAlignmentCenter;
    tl.fontSize = _orientation == CMZoomRulerOrientationHorizontal ? 13 : 9.5;
    tl.foregroundColor = [CMTheme textPrimaryColor].CGColor;
    tl.string = (fabsf(z - roundf(z)) < 0.05f)
        ? [NSString stringWithFormat:@"%.0fx", z]
        : [NSString stringWithFormat:@"%.1fx", z];
    if (_orientation == CMZoomRulerOrientationVertical || _railHorizontal) {
        tl.string = [(NSString *)tl.string stringByReplacingOccurrencesOfString:@"x" withString:@"×"];
        tl.fontSize = 12;
        if (!_railHorizontal) tl.alignmentMode = kCAAlignmentRight;
    }
    return tl;
}

#pragma mark - Direct tracking

- (CGFloat)axis:(CGPoint)p {
    return _orientation == CMZoomRulerOrientationHorizontal ? p.x : p.y;
}

- (void)moveToOffset:(CGFloat)position {
    CGFloat offset = MIN(_trackLength, MAX(0, position));
    CGPoint pt = _orientation == CMZoomRulerOrientationHorizontal ? CGPointMake(offset,0) : CGPointMake(0,offset);
    _scrollView.contentOffset = pt;
    float next = [self zoomForOffset:offset];
    if (fabsf(next-_currentZoom) < .0001f) return;
    _currentZoom = next;
    if (self.onZoomChanged) self.onZoomChanged(next);
}

- (BOOL)beginTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    [_settleLink invalidate];
    _settleLink = nil;
    _velocity = 0;
    _lastEvent = touch.timestamp;
    _lastCoordinate = _anchorTouch = [self axis:[touch locationInView:self]];
    CGPoint position = _scrollView.contentOffset;
    CALayer *visible = _scrollView.layer.presentationLayer;
    if (visible && _scrollView.layer.animationKeys.count) position = visible.bounds.origin;
    [_scrollView setContentOffset:position animated:NO];
    _trackingTouch = YES;
    _anchorOffset = [self axis:position];
    return YES;
}

- (BOOL)continueTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!_trackingTouch) return NO;
    CGFloat coord = [self axis:[touch locationInView:self]];
    if (!_isInteracting) {
        if (fabs(coord-_anchorTouch) < 2) return YES;
        _isInteracting = YES;
        _hasLastTapPoint = NO;
        self.layer.borderColor = [CMTheme textPrimaryColor].CGColor;
        if (self.onBeginInteraction) self.onBeginInteraction();
    }
    CFTimeInterval dt = touch.timestamp-_lastEvent;
    if (dt > .001) {
        _velocity = dt > .08 ? 0 : .35*_velocity + .65*(_lastCoordinate-coord)/dt;
        _lastEvent = touch.timestamp;
        _lastCoordinate = coord;
    }
    CGFloat offset = _anchorOffset+_anchorTouch-coord;
    [self moveToOffset:offset];
    if (offset < 0 || offset > _trackLength) {
        _anchorTouch = coord;
        _anchorOffset = MAX(0, MIN(_trackLength, offset));
        _velocity = 0;
    }
    return YES;
}

- (void)endTrackingWithTouch:(UITouch *)touch withEvent:(UIEvent *)event {
    if (!_trackingTouch) return;
    if (!_isInteracting) {
        _trackingTouch = NO;
        if (touch) [self jumpAtPoint:[touch locationInView:self]];
        return;
    }
    if (touch && fabs([self axis:[touch locationInView:self]]-_lastCoordinate) > .25)
        [self continueTrackingWithTouch:touch withEvent:event];
    _trackingTouch = NO;
    if (!touch || touch.timestamp-_lastEvent > .05) _velocity = 0;
    _settleStart = [self axis:_scrollView.contentOffset];
    CGFloat coast = fabs(_velocity) < 150 ? 0 : MAX(-14, MIN(14, _velocity*.031));
    _settleEnd = MIN(_trackLength, MAX(0, _settleStart+coast));
    if (fabs(_velocity) < 150) {
        for (NSNumber *stop in _opticalStops) {
            CGFloat offset = [self offsetForZoom:stop.floatValue];
            if (fabs(offset-_settleStart) <= 4) { _settleEnd = offset; break; }
        }
    }
    if (UIAccessibilityIsReduceMotionEnabled() || fabs(_settleEnd-_settleStart) < .5) {
        [self finishUserInteraction];
        return;
    }
    _settleTime = CACurrentMediaTime();
    _settleLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(stepSettle:)];
    _settleLink.preferredFramesPerSecond = 120;
    [_settleLink addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
}

- (void)stepSettle:(CADisplayLink *)link {
    if (link != _settleLink) return;
    double t = MIN(1,MAX(0,(link.targetTimestamp-_settleTime)/.095));
    double remaining = (1-t)*(1-t)*(1-t);
    [self moveToOffset:_settleEnd + (_settleStart-_settleEnd)*remaining];
    if (t >= 1) [self finishUserInteraction];
}

- (void)cancelTrackingWithEvent:(UIEvent *)event {
    [self finishUserInteraction];
}

// Optical labels travel with the existing tick layer. Only update pinned
// edge hints when the nearest out-of-view optical stop changes.
- (void)updateRailHints {
    CGFloat h = self.bounds.size.height, offset = _scrollView.contentOffset.y;
    CGFloat first = h, last = 0;
    CATextLayer *above = nil, *below = nil;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    for (CATextLayer *label in _stopLabels) {
        CGFloat y = CGRectGetMinY(label.frame)+8-offset;
        BOOL hidden = YES;
        if (y < 8) {
            if (!above || label.position.y > above.position.y) above = label;
        } else if (y > h-8) {
            if (!below || label.position.y < below.position.y) below = label;
        } else if (first == h || y <= first-16 || y >= last+16) {
            hidden = NO;
            first = MIN(first,y);
            last = MAX(last,y);
        }
        if (label.hidden != hidden) label.hidden = hidden;
    }
    if (first < 26) above = nil;
    if (h-last < 26) below = nil;
    if (above != _upperSource) {
        _upperSource = above;
        _upperHint.hidden = !above;
        if (above) _upperHint.string = [@"↑" stringByAppendingString:above.string];
    }
    if (below != _lowerSource) {
        _lowerSource = below;
        _lowerHint.hidden = !below;
        if (below) _lowerHint.string = [@"↓" stringByAppendingString:below.string];
    }
    [CATransaction commit];
}

- (void)scrollViewDidScroll:(UIScrollView *)scrollView {
    if (_orientation == CMZoomRulerOrientationVertical) {
        [self updateRailHints];
        return;
    }
    if (_orientation == CMZoomRulerOrientationHorizontal) {
        CGFloat center = scrollView.contentOffset.x + self.bounds.size.width/2;
        for (CATextLayer *label in _stopLabels) {
            BOOL covered = !_railHorizontal && fabs(label.position.x-center) < 59;
            if (covered == label.hidden) continue;
            [CATransaction begin];
            [CATransaction setDisableActions:YES];
            label.hidden = covered;
            [CATransaction commit];
        }
    }
}

- (void)finishUserInteraction {
    [_settleLink invalidate];
    _settleLink = nil;
    _trackingTouch = NO;
    if (!_isInteracting) return; // idempotent (P1-13 §10)
    _isInteracting = NO;
    self.layer.borderColor = [CMTheme hairlineColor].CGColor;
    if (self.onEndInteraction) self.onEndInteraction(_currentZoom);
}

@end
