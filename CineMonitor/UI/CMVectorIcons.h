//
//  CMVectorIcons.h
//  CineMonitor
//
//  CoreGraphics vector icon generator for iOS 10.3.3 (zero SF Symbols dependency).
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMVectorIconType) {
    CMVectorIconPeaking = 0,
    CMVectorIconZebra,
    CMVectorIconFalseColor,
    CMVectorIconHistogram,
    CMVectorIconWaveform,
    CMVectorIconFrameGuide,
    CMVectorIconLUT,
    CMVectorIconTransform,
    CMVectorIconCleanFeed,
    CMVectorIconControlRail,
    CMVectorIconSettings,
    CMVectorIconAudioOn,
    CMVectorIconAudioMuted,
    CMVectorIconBattery,
    CMVectorIconStorage,
    CMVectorIconLink,
    CMVectorIconLock
};

@interface CMVectorIcons : NSObject

/// Renders a crisp @2x/@3x vector icon tinted with the specified color.
+ (UIImage *)iconOfType:(CMVectorIconType)type size:(CGSize)size color:(UIColor *)color;

@end

NS_ASSUME_NONNULL_END
