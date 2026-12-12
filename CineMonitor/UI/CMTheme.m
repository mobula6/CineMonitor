//
//  CMTheme.m
//  CineMonitor
//

#import "CMTheme.h"

static inline UIColor *CMHexColor(uint32_t hex, CGFloat alpha) {
    return [UIColor colorWithRed:((hex >> 16) & 0xFF) / 255.0
                           green:((hex >> 8)  & 0xFF) / 255.0
                            blue:( hex        & 0xFF) / 255.0
                           alpha:alpha];
}

@implementation CMTheme

+ (UIColor *)canvasBlackColor      { return CMHexColor(0x000000, 1.0); }
+ (UIColor *)chromeBgColor         { return CMHexColor(0x0D0E10, 1.0); }
+ (UIColor *)surfaceColor          { return CMHexColor(0x16181C, 1.0); }
+ (UIColor *)surfaceHighlightColor { return CMHexColor(0x1F2229, 1.0); }
+ (UIColor *)overlayBgColor        { return CMHexColor(0x0D0E10, 0.86); }
+ (UIColor *)hairlineColor         { return CMHexColor(0x262930, 1.0); }

+ (UIColor *)textPrimaryColor      { return CMHexColor(0xF2F4F7, 1.0); }
+ (UIColor *)textSecondaryColor    { return CMHexColor(0x8A909E, 1.0); }
+ (UIColor *)textDisabledColor     { return CMHexColor(0x4A4F59, 1.0); }

+ (UIColor *)recordRedColor        { return CMHexColor(0xE52521, 1.0); }
+ (UIColor *)paramAmberColor       { return CMHexColor(0xF5B800, 1.0); }
+ (UIColor *)assistCyanColor       { return CMHexColor(0x29C7FF, 1.0); }
+ (UIColor *)safeGreenColor        { return CMHexColor(0x22C55E, 1.0); }
+ (UIColor *)warnOrangeColor       { return CMHexColor(0xF59E0B, 1.0); }

+ (UIFont *)timecodeFont {
    return [UIFont monospacedDigitSystemFontOfSize:24.0 weight:UIFontWeightSemibold];
}

+ (UIFont *)paramValueFont {
    return [UIFont monospacedDigitSystemFontOfSize:18.0 weight:UIFontWeightMedium];
}

+ (UIFont *)paramLabelFont {
    return [UIFont systemFontOfSize:9.5 weight:UIFontWeightSemibold];
}

+ (UIFont *)telemetryFont {
    return [UIFont monospacedDigitSystemFontOfSize:11.0 weight:UIFontWeightMedium];
}

+ (UIFont *)toolLabelFont {
    return [UIFont systemFontOfSize:10.0 weight:UIFontWeightSemibold];
}

+ (UIFont *)scaleTickFont {
    return [UIFont monospacedDigitSystemFontOfSize:10.0 weight:UIFontWeightRegular];
}

+ (UIFont *)sectionTitleFont {
    return [UIFont systemFontOfSize:13.0 weight:UIFontWeightSemibold];
}

+ (NSAttributedString *)microLabelString:(NSString *)text color:(UIColor *)color {
    NSDictionary *attrs = @{
        NSFontAttributeName: [self paramLabelFont],
        NSForegroundColorAttributeName: color,
        NSKernAttributeName: @(0.9)
    };
    return [[NSAttributedString alloc] initWithString:(text ?: @"") attributes:attrs];
}

+ (void)animatePressFeedbackOnView:(UIView *)view pressed:(BOOL)pressed {
    [UIView animateWithDuration:0.06
                          delay:0.0
                        options:UIViewAnimationOptionBeginFromCurrentState | UIViewAnimationOptionAllowUserInteraction
                     animations:^{
                         view.transform = pressed ? CGAffineTransformMakeScale(0.93, 0.93) : CGAffineTransformIdentity;
                         view.alpha = pressed ? 0.82 : 1.0;
                     }
                     completion:nil];
}

@end
