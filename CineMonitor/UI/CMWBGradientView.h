//
//  CMWBGradientView.h
//  CineMonitor
//
//  P2-2 WB / Tint temperature gradient bar with 10pt rounded color bar,
//  2pt pointer + top triangle, tick labels below (9pt secondary),
//  220ms left->right highlight sweep, and continuous drag interaction.
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMWBGradientMode) {
    CMWBGradientModeTemperature = 0, // 2500K..10000K cold/warm gradient
    CMWBGradientModeTint = 1         // -50..+50 green -> neutral -> magenta
};

@interface CMWBGradientView : UIControl

@property (nonatomic, assign) CMWBGradientMode mode;
@property (nonatomic, assign) double minValue;
@property (nonatomic, assign) double maxValue;
@property (nonatomic, assign) double stepValue;   // <= 0 means continuous
@property (nonatomic, assign) double value;       // clamped current value

@property (nonatomic, copy, nullable) void (^onInteractionBegan)(void);
@property (nonatomic, copy, nullable) void (^onValueChanged)(double value, BOOL isFinal);
@property (nonatomic, copy, nullable) void (^onInteractionEnded)(void);

- (void)setValue:(double)value animated:(BOOL)animated;

/// P2-2: 220ms white highlight band sweeping left -> right once (alpha 0.25 -> 0).
- (void)playSweepAnimation;
- (void)stopSweepAnimation;

/// P1-13: idempotently finish an active drag (commits final value once) when the view is hidden.
- (void)finishInteractionIfNeeded;

@end

NS_ASSUME_NONNULL_END
