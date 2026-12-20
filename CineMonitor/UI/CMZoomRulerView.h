//
//  CMZoomRulerView.h
//  CineMonitor
//
//  Direct manipulation of a logarithmic zoom ruler (Horizontal & Vertical).
//  Uses UIScrollView + pre-built CAShapeLayer ticks: 0 drawRect, 0 relayout during drag.
//  Strictly ignores remote readback updates while user is dragging to prevent jump-back.
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMZoomRulerOrientation) {
    CMZoomRulerOrientationHorizontal = 0,
    CMZoomRulerOrientationVertical   = 1
};

@interface CMZoomRulerView : UIControl

@property (nonatomic, assign, readonly) CMZoomRulerOrientation orientation;
@property (nonatomic, assign, readonly) float minZoom;
@property (nonatomic, assign, readonly) float maxZoom;
@property (nonatomic, assign, readonly) float currentZoom;
@property (nonatomic, assign, readonly) BOOL isInteracting;

/// Fired when user begins dragging the ruler.
@property (nonatomic, copy, nullable) void (^onBeginInteraction)(void);

/// Fired on touch updates and short settle frames (for local readout + throttled state machine).
@property (nonatomic, copy, nullable) void (^onZoomChanged)(float targetGlobalZoom);

/// Fired when drag + deceleration settles, guaranteeing final target zoom submission.
@property (nonatomic, copy, nullable) void (^onEndInteraction)(float finalGlobalZoom);

/// Switch the same rail between side column and bottom tray.
- (void)setRailHorizontal:(BOOL)horizontal;
- (instancetype)initWithOrientation:(CMZoomRulerOrientation)orientation;

/// Reconfigure real zoom bounds and physical optical stops (e.g. @[0.5, 1.0]).
/// Only rebuilds CAShapeLayer paths if bounds/stops actually changed.
- (void)configureMinZoom:(float)minZoom
                 maxZoom:(float)maxZoom
            opticalStops:(NSArray<NSNumber *> *)opticalStops;

/// Update displayed zoom from camera readback. Automatically ignored while isInteracting == YES.
- (void)setZoomFromCamera:(float)zoom animated:(BOOL)animated;

/// Immediately jump ruler to a user-selected preset (e.g. tapping 0.5x / 1x quick stop).
- (void)setZoomFromUserAction:(float)zoom animated:(BOOL)animated;

/// P1-13: idempotently finish any in-flight drag/deceleration and emit the final zoom once.
/// Call on clean-mode entry / app background / view controller stop.
- (void)endInteractionIfNeeded;

@end

NS_ASSUME_NONNULL_END
