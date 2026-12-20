//
//  CMTheme.h
//  CineMonitor
//
//  Professional cinema monitor color palette, monospaced typography,
//  and iPad Pro 10.5 (4:3 1112x834pt, iOS 10.3.3) layout constants.
//

#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>

NS_ASSUME_NONNULL_BEGIN

// Exact 4:3 (1112 x 834 pt) zero-occlusion layout constants
static const CGFloat kCMTopStatusHeight       = 44.0;
static const CGFloat kCMTopParamHeight        = 76.0;
static const CGFloat kCMTopBarTotalHeight     = 120.0;
static const CGFloat kCMBottomBarTotalHeight  = 88.0;
static const CGFloat kCMBottomSafeGuardHeight = 18.0;  // Anti iOS 10 Control Center swipe band
static const CGFloat kCMRightRailWidth        = 104.0;
static const CGFloat kCMHairlineWidth         = 0.5;   // 1 physical px @2x

// Shared optical grid for the status bar, dock and rail.
static const CGFloat CMConsoleInset = 8;
static const CGFloat CMConsoleIcon = 24;
static const CGFloat CMConsoleLabelHeight = 16;

typedef NS_ENUM(NSInteger, CMFinish) { CMHeader, CMDock, CMRail, CMSelected, CMPanel };
@interface CMTheme : NSObject
+ (CAGradientLayer *)finish:(CMFinish)kind on:(UIView *)view;

// Colors (hardcoded sRGB; iOS 10 has no Asset Catalog Named Colors or Dark Mode traits)
+ (UIColor *)canvasBlackColor;      // #000000
+ (UIColor *)chromeBgColor;         // #181818
+ (UIColor *)surfaceColor;          // #242424
+ (UIColor *)surfaceHighlightColor; // #343434
+ (UIColor *)overlayBgColor;        // #181818 @ 86%
+ (UIColor *)hairlineColor;         // #454545

+ (UIColor *)textPrimaryColor;      // #EEEEEE
+ (UIColor *)textSecondaryColor;    // #B8B8B8
+ (UIColor *)textDisabledColor;     // #818181

+ (UIColor *)recordRedColor;        // #FF495A
+ (UIColor *)paramAmberColor;       // #FFB84D
+ (UIColor *)selectedInkColor;       // #FFFFFF
+ (UIColor *)safeGreenColor;        // #53C479
+ (UIColor *)warnOrangeColor;       // #FF9A77

// Typography (monospacedDigitSystemFontOfSize prevents numeric jitter)
+ (UIFont *)timecodeFont;           // 24pt Semibold monospaced digits
+ (UIFont *)paramValueFont;         // 18pt Medium monospaced digits
+ (UIFont *)paramLabelFont;         // 12pt Semibold
+ (UIFont *)telemetryFont;          // 12pt Medium monospaced digits
+ (UIFont *)toolLabelFont;          // 12pt Medium
+ (UIFont *)scaleTickFont;          // 11pt Medium monospaced digits
+ (UIFont *)sectionTitleFont;       // 13pt Semibold

+ (NSAttributedString *)microLabelString:(NSString *)text color:(UIColor *)color;

// Tactile visual press feedback (compensates for lack of Taptic Engine on iPad Pro 10.5)
// P1-8 / contract §2.5: press-in 90ms ease-out to scale 0.94 / alpha 0.88 (held while
// pressed); release 180ms keyframe overshoot (0.94 -> 1.055 -> 1.0, alpha -> 1.0).
+ (void)animatePressFeedbackOnView:(UIView *)view pressed:(BOOL)pressed;
// Release-only convenience (same 180ms overshoot path as pressed:NO).
+ (void)animateReleaseFeedbackOnView:(UIView *)view;

@end

NS_ASSUME_NONNULL_END
