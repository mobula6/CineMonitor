//
//  CMLocalization.h
//  CineMonitor
//
//  Lightweight native iOS 10.3.3 localization helper.
//  Defaults to Simplified Chinese (zh-Hans) with instant in-app English toggle.
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMAppLanguage) {
    CMAppLanguageSimplifiedChinese = 0, // Default
    CMAppLanguageEnglish           = 1
};

extern NSString * const CMAppLanguageDidChangeNotification;

@interface CMLocalization : NSObject

+ (CMAppLanguage)currentLanguage;
+ (void)setCurrentLanguage:(CMAppLanguage)language;
+ (NSString *)stringForKey:(NSString *)key;

@end

static inline NSString *CML(NSString *key) {
    return [CMLocalization stringForKey:key];
}

NS_ASSUME_NONNULL_END
