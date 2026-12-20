//
//  CMLocalization.m
//  CineMonitor
//
//  P1-4 / contract §1.3:
//  - CM_AppLanguage is read/written exclusively through CMPreferences.
//  - Default language is always zh-Hans (independent of system language).
//  - Lookup order: active lproj bundle -> zh-Hans lproj bundle -> return key.
//    (Never falls back to mainBundle's system-language resolution.)
//  - Initialisation is dispatch_once protected; cache reads/writes are locked.
//

#import "CMLocalization.h"
#import "CMPreferences.h"

NSString * const CMAppLanguageDidChangeNotification = @"CMAppLanguageDidChangeNotification";

@implementation CMLocalization

static CMAppLanguage sCurrentLanguage = CMAppLanguageSimplifiedChinese;
static NSBundle *sActiveBundle = nil;
static NSBundle *sZhHansBundle = nil;
static dispatch_once_t sInitOnce;

static NSBundle *CMBundleForLocale(NSString *lproj) {
    if (lproj.length == 0) return nil;
    NSString *path = [[NSBundle mainBundle] pathForResource:lproj ofType:@"lproj"];
    if (path.length == 0) return nil;
    return [NSBundle bundleWithPath:path];
}

+ (void)loadBundleCacheForLanguage:(CMAppLanguage)language {
    NSString *lproj = (language == CMAppLanguageEnglish) ? @"en" : @"zh-Hans";
    sActiveBundle = CMBundleForLocale(lproj) ?: CMBundleForLocale(@"zh-Hans");
    sZhHansBundle = CMBundleForLocale(@"zh-Hans");
}

+ (void)ensureInitialized {
    dispatch_once(&sInitOnce, ^{
        @synchronized(self) {
            sCurrentLanguage = [CMPreferences language];
            if (sCurrentLanguage != CMAppLanguageEnglish) {
                sCurrentLanguage = CMAppLanguageSimplifiedChinese;
            }
            [self loadBundleCacheForLanguage:sCurrentLanguage];
        }
    });
}

+ (CMAppLanguage)currentLanguage {
    [self ensureInitialized];
    @synchronized(self) {
        // If CMPreferences was updated externally, keep the cache coherent.
        CMAppLanguage persisted = [CMPreferences language];
        if (persisted != sCurrentLanguage) {
            sCurrentLanguage = persisted;
            [self loadBundleCacheForLanguage:sCurrentLanguage];
        }
        return sCurrentLanguage;
    }
}

+ (void)setCurrentLanguage:(CMAppLanguage)language {
    [self ensureInitialized];
    CMAppLanguage normalized = (language == CMAppLanguageEnglish) ? CMAppLanguageEnglish : CMAppLanguageSimplifiedChinese;
    @synchronized(self) {
        if (sCurrentLanguage == normalized) {
            // Still persist through CMPreferences to guarantee a single owner.
            [CMPreferences setLanguage:normalized];
            return;
        }
        sCurrentLanguage = normalized;
        [CMPreferences setLanguage:normalized];
        [self loadBundleCacheForLanguage:normalized];
    }
    [[NSNotificationCenter defaultCenter] postNotificationName:CMAppLanguageDidChangeNotification object:self];
}

+ (NSString *)stringForKey:(NSString *)key {
    [self ensureInitialized];
    if (key.length == 0) return @"";

    NSBundle *active = nil;
    NSBundle *zhHans = nil;
    @synchronized(self) {
        active = sActiveBundle;
        zhHans = sZhHansBundle;
    }

    if (active) {
        NSString *val = [active localizedStringForKey:key value:nil table:@"Localizable"];
        if (val && ![val isEqualToString:key]) {
            return val;
        }
    }
    if (zhHans && zhHans != active) {
        NSString *val = [zhHans localizedStringForKey:key value:nil table:@"Localizable"];
        if (val && ![val isEqualToString:key]) {
            return val;
        }
    }
    // Deliberately never resolve through mainBundle (would follow system language).
    return key;
}

@end
