//
//  CMLocalization.m
//  CineMonitor
//

#import "CMLocalization.h"

NSString * const CMAppLanguageDidChangeNotification = @"CMAppLanguageDidChangeNotification";
static NSString * const kCMLanguageDefaultsKey = @"CM_AppLanguage";

@implementation CMLocalization

static CMAppLanguage sCurrentLanguage = CMAppLanguageSimplifiedChinese;
static BOOL sLoadedDefaults = NO;
static NSBundle *sActiveBundle = nil;

+ (void)ensureInitialized {
    if (sLoadedDefaults) return;
    sLoadedDefaults = YES;
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMLanguageDefaultsKey] != nil) {
        NSInteger saved = [ud integerForKey:kCMLanguageDefaultsKey];
        sCurrentLanguage = (saved == CMAppLanguageEnglish) ? CMAppLanguageEnglish : CMAppLanguageSimplifiedChinese;
    } else {
        sCurrentLanguage = CMAppLanguageSimplifiedChinese;
    }
    [self reloadActiveBundle];
}

+ (void)reloadActiveBundle {
    NSString *lproj = (sCurrentLanguage == CMAppLanguageEnglish) ? @"en" : @"zh-Hans";
    NSString *path = [[NSBundle mainBundle] pathForResource:lproj ofType:@"lproj"];
    sActiveBundle = path ? [NSBundle bundleWithPath:path] : [NSBundle mainBundle];
}

+ (CMAppLanguage)currentLanguage {
    [self ensureInitialized];
    return sCurrentLanguage;
}

+ (void)setCurrentLanguage:(CMAppLanguage)language {
    [self ensureInitialized];
    if (sCurrentLanguage == language) return;
    sCurrentLanguage = language;
    [[NSUserDefaults standardUserDefaults] setInteger:language forKey:kCMLanguageDefaultsKey];
    [self reloadActiveBundle];
    [[NSNotificationCenter defaultCenter] postNotificationName:CMAppLanguageDidChangeNotification object:nil];
}

+ (NSString *)stringForKey:(NSString *)key {
    [self ensureInitialized];
    if (key.length == 0) return @"";
    if (sActiveBundle) {
        NSString *val = [sActiveBundle localizedStringForKey:key value:nil table:@"Localizable"];
        if (val && ![val isEqualToString:key]) {
            return val;
        }
    }
    return [[NSBundle mainBundle] localizedStringForKey:key value:key table:@"Localizable"];
}

@end
