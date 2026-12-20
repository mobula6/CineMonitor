//
//  CMTheme.m
//  CineMonitor
//

#import "CMTheme.h"
#import "CMAnimation.h"

static inline UIColor *CMHexColor(uint32_t hex, CGFloat alpha) {
    return [UIColor colorWithRed:((hex >> 16) & 0xFF) / 255.0
                           green:((hex >> 8)  & 0xFF) / 255.0
                            blue:( hex        & 0xFF) / 255.0
                           alpha:alpha];
}

@implementation CMTheme
// Existing callers own the layer frame and visibility. Use a single solid fill.
+ (CAGradientLayer *)finish:(CMFinish)kind on:(UIView *)view {
    CAGradientLayer *layer = [CAGradientLayer layer];
    layer.backgroundColor = (kind == CMSelected ? self.surfaceHighlightColor : self.chromeBgColor).CGColor;
    layer.actions = @{@"position": NSNull.null, @"bounds": NSNull.null, @"hidden": NSNull.null};
    [view.layer insertSublayer:layer atIndex:0];
    return layer;
}

+ (UIColor *)canvasBlackColor      { return CMHexColor(0x000000, 1.0); }
+ (UIColor *)chromeBgColor         { return CMHexColor(0x181818, 1.0); }
+ (UIColor *)surfaceColor          { return CMHexColor(0x242424, 1.0); }
+ (UIColor *)surfaceHighlightColor { return CMHexColor(0x343434, 1.0); }
+ (UIColor *)overlayBgColor        { return CMHexColor(0x181818, 0.86); }
+ (UIColor *)hairlineColor         { return CMHexColor(0x454545, 1.0); }

+ (UIColor *)textPrimaryColor      { return CMHexColor(0xEEEEEE, 1.0); }
+ (UIColor *)textSecondaryColor    { return CMHexColor(0xB8B8B8, 1.0); }
+ (UIColor *)textDisabledColor     { return CMHexColor(0x818181, 1.0); }

+ (UIColor *)recordRedColor        { return CMHexColor(0xFF495A, 1.0); }
+ (UIColor *)paramAmberColor       { return CMHexColor(0xFFB84D, 1.0); }
+ (UIColor *)selectedInkColor       { return CMHexColor(0xFFFFFF, 1.0); }
+ (UIColor *)safeGreenColor        { return CMHexColor(0x53C479, 1.0); }
+ (UIColor *)warnOrangeColor       { return CMHexColor(0xFF9A77, 1.0); }

+ (UIFont *)timecodeFont {
    return [UIFont monospacedDigitSystemFontOfSize:24.0 weight:UIFontWeightSemibold];
}

+ (UIFont *)paramValueFont {
    return [UIFont monospacedDigitSystemFontOfSize:18.0 weight:UIFontWeightMedium];
}

+ (UIFont *)paramLabelFont {
    return [UIFont systemFontOfSize:12 weight:UIFontWeightSemibold];
}

+ (UIFont *)telemetryFont {
    return [UIFont monospacedDigitSystemFontOfSize:12.0 weight:UIFontWeightMedium];
}

+ (UIFont *)toolLabelFont {
    return [UIFont systemFontOfSize:12.0 weight:UIFontWeightMedium];
}

+ (UIFont *)scaleTickFont {
    return [UIFont monospacedDigitSystemFontOfSize:11.0 weight:UIFontWeightMedium];
}

+ (UIFont *)sectionTitleFont {
    return [UIFont systemFontOfSize:13.0 weight:UIFontWeightSemibold];
}

+ (NSAttributedString *)microLabelString:(NSString *)text color:(UIColor *)color {
    NSDictionary *attrs = @{
        NSFontAttributeName: [self paramLabelFont],
        NSForegroundColorAttributeName: color,
        NSKernAttributeName: @(0.45)
    };
    return [[NSAttributedString alloc] initWithString:(text ?: @"") attributes:attrs];
}

+ (void)animatePressFeedbackOnView:(UIView *)view pressed:(BOOL)pressed {
    CMAnimatePressFeedback(view, pressed);
}

+ (void)animateReleaseFeedbackOnView:(UIView *)view {
    CMAnimatePressFeedback(view, NO);
}

@end
