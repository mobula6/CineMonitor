//
//  CMTheme.h
//  CineMonitor
//
//  Professional cinema monitor color palette, monospaced typography,
//  and iPad Pro 10.5 (4:3 1112x834pt, iOS 10.3.3) layout constants.
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

// Exact 4:3 (1112 x 834 pt) zero-occlusion layout constants
static const CGFloat kCMTopStatusHeight       = 28.0;
static const CGFloat kCMTopParamHeight        = 76.0;
static const CGFloat kCMTopBarTotalHeight     = 104.0;
static const CGFloat kCMBottomBarTotalHeight  = 104.0;
static const CGFloat kCMBottomSafeGuardHeight = 18.0;  // Anti iOS 10 Control Center swipe band
static const CGFloat kCMRightRailWidth        = 88.0;
static const CGFloat kCMHairlineWidth         = 0.5;   // 1 physical px @2x

@interface CMTheme : NSObject

// Colors (hardcoded sRGB; iOS 10 has no Asset Catalog Named Colors or Dark Mode traits)
+ (UIColor *)canvasBlackColor;      // #000000
+ (UIColor *)chromeBgColor;         // #0D0E10
+ (UIColor *)surfaceColor;          // #16181C
+ (UIColor *)surfaceHighlightColor; // #1F2229
+ (UIColor *)overlayBgColor;        // rgba(13, 14, 16, 0.86)
+ (UIColor *)hairlineColor;         // #262930

+ (UIColor *)textPrimaryColor;      // #F2F4F7
+ (UIColor *)textSecondaryColor;    // #8A909E
+ (UIColor *)textDisabledColor;     // #4A4F59

+ (UIColor *)recordRedColor;        // #E52521
+ (UIColor *)paramAmberColor;       // #F5B800
+ (UIColor *)assistCyanColor;       // #29C7FF
+ (UIColor *)safeGreenColor;        // #22C55E
+ (UIColor *)warnOrangeColor;       // #F59E0B

// Typography (monospacedDigitSystemFontOfSize prevents numeric jitter)
+ (UIFont *)timecodeFont;           // 24pt Semibold monospaced digits
+ (UIFont *)paramValueFont;         // 18pt Medium monospaced digits
+ (UIFont *)paramLabelFont;         // 9.5pt Semibold uppercase
+ (UIFont *)telemetryFont;          // 11pt Medium monospaced digits
+ (UIFont *)toolLabelFont;          // 10pt Semibold uppercase
+ (UIFont *)scaleTickFont;          // 10pt Regular monospaced digits
+ (UIFont *)sectionTitleFont;       // 13pt Semibold

+ (NSAttributedString *)microLabelString:(NSString *)text color:(UIColor *)color;

// Tactile visual press feedback (compensates for lack of Taptic Engine on iPad Pro 10.5)
+ (void)animatePressFeedbackOnView:(UIView *)view pressed:(BOOL)pressed;

@end

NS_ASSUME_NONNULL_END
