//
//  CMPinVault.m
//  CineMonitor
//

#import "CMPinVault.h"
#import <Security/Security.h>

NSString * const kCMPinVaultService       = @"com.cinemonitor.camera.pin";
NSString * const kCMPinVaultLegacyService = @"com.cinemonitor.remote-pin";
NSString * const kCMPinVaultErrorDomain   = @"com.cinemonitor.CMPinVault";

static NSError *CMPinVaultMakeError(OSStatus status, NSString *message) {
    NSMutableDictionary *info = [NSMutableDictionary dictionary];
    info[NSLocalizedDescriptionKey] = message ?: @"Keychain error";
    info[@"OSStatus"] = @(status);
    return [NSError errorWithDomain:kCMPinVaultErrorDomain code:(NSInteger)status userInfo:info];
}

@implementation CMPinVault

+ (void)migrateLegacyIfNeeded {
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        [self performLegacyMigration];
    });
}

+ (nullable NSString *)rawPINForHost:(NSString *)host {
    if (host.length == 0) return nil;
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMPinVaultService,
        (__bridge id)kSecAttrAccount: host,
        (__bridge id)kSecReturnData: @YES,
        (__bridge id)kSecMatchLimit: (__bridge id)kSecMatchLimitOne,
    };
    CFTypeRef result = NULL;
    OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &result);
    if (status != errSecSuccess || result == NULL) {
        if (status != errSecItemNotFound) {
            NSLog(@"[PINVAULT] read failed host=%@ status=%d", host, (int)status);
        }
        return nil;
    }
    NSData *data = (__bridge_transfer NSData *)result;
    if (![data isKindOfClass:[NSData class]]) return nil;
    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

+ (void)performLegacyMigration {
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMPinVaultLegacyService,
        (__bridge id)kSecReturnAttributes: @YES,
        (__bridge id)kSecReturnData: @YES,
        (__bridge id)kSecMatchLimit: (__bridge id)kSecMatchLimitAll,
    };
    CFTypeRef result = NULL;
    OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &result);
    if (status == errSecItemNotFound) return;
    if (status != errSecSuccess || result == NULL) {
        NSLog(@"[PINVAULT] legacy migration query failed status=%d", (int)status);
        return;
    }

    id raw = (__bridge_transfer id)result;
    NSArray *items = nil;
    if ([raw isKindOfClass:[NSArray class]]) {
        items = (NSArray *)raw;
    } else if ([raw isKindOfClass:[NSDictionary class]]) {
        items = @[(NSDictionary *)raw];
    }
    if (items.count == 0) return;

    NSUInteger migrated = 0;
    for (id entry in items) {
        if (![entry isKindOfClass:[NSDictionary class]]) continue;
        NSDictionary *attrs = (NSDictionary *)entry;
        id accountObj = attrs[(__bridge id)kSecAttrAccount];
        id dataObj = attrs[(__bridge id)kSecValueData];
        if (![accountObj isKindOfClass:[NSString class]] || [(NSString *)accountObj length] == 0) continue;
        if (![dataObj isKindOfClass:[NSData class]]) continue;
        NSString *account = (NSString *)accountObj;
        NSData *secret = (NSData *)dataObj;

        NSDictionary *deleteLegacy = @{
            (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
            (__bridge id)kSecAttrService: kCMPinVaultLegacyService,
            (__bridge id)kSecAttrAccount: account,
        };

        // Already present in the new service: drop the legacy copy.
        if ([self rawPINForHost:account] != nil) {
            SecItemDelete((__bridge CFDictionaryRef)deleteLegacy);
            continue;
        }

        NSDictionary *add = @{
            (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
            (__bridge id)kSecAttrService: kCMPinVaultService,
            (__bridge id)kSecAttrAccount: account,
            (__bridge id)kSecValueData: secret,
            (__bridge id)kSecAttrAccessible: (__bridge id)kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly,
        };
        OSStatus addStatus = SecItemAdd((__bridge CFDictionaryRef)add, NULL);
        if (addStatus == errSecSuccess || addStatus == errSecDuplicateItem) {
            SecItemDelete((__bridge CFDictionaryRef)deleteLegacy);
            migrated++;
        } else {
            NSLog(@"[PINVAULT] legacy migration add failed account=%@ status=%d", account, (int)addStatus);
        }
    }
    NSLog(@"[PINVAULT] legacy migration complete items=%lu", (unsigned long)migrated);
}

+ (BOOL)savePIN:(NSString *)pin forHost:(NSString *)host error:(NSError * _Nullable * _Nullable)error {
    if (pin.length == 0 || host.length == 0) {
        if (error) *error = CMPinVaultMakeError(errSecParam, @"CMPinVault: empty PIN or host");
        return NO;
    }
    [self migrateLegacyIfNeeded];

    NSData *secret = [pin dataUsingEncoding:NSUTF8StringEncoding];
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMPinVaultService,
        (__bridge id)kSecAttrAccount: host,
    };
    OSStatus deleteStatus = SecItemDelete((__bridge CFDictionaryRef)query);
    if (deleteStatus != errSecSuccess && deleteStatus != errSecItemNotFound) {
        NSLog(@"[PINVAULT] replace delete failed host=%@ status=%d", host, (int)deleteStatus);
        if (error) *error = CMPinVaultMakeError(deleteStatus, @"CMPinVault: failed to replace existing PIN");
        return NO;
    }

    NSMutableDictionary *add = [query mutableCopy];
    add[(__bridge id)kSecValueData] = secret;
    add[(__bridge id)kSecAttrAccessible] = (__bridge id)kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly;
    OSStatus addStatus = SecItemAdd((__bridge CFDictionaryRef)add, NULL);
    if (addStatus != errSecSuccess) {
        NSLog(@"[PINVAULT] save failed host=%@ status=%d", host, (int)addStatus);
        if (error) *error = CMPinVaultMakeError(addStatus, @"CMPinVault: SecItemAdd failed");
        return NO;
    }
    return YES;
}

+ (nullable NSString *)savedPINForHost:(NSString *)host {
    if (host.length == 0) return nil;
    [self migrateLegacyIfNeeded];
    return [self rawPINForHost:host];
}

+ (BOOL)deletePINForHost:(NSString *)host error:(NSError * _Nullable * _Nullable)error {
    if (host.length == 0) {
        if (error) *error = CMPinVaultMakeError(errSecParam, @"CMPinVault: empty host");
        return NO;
    }
    [self migrateLegacyIfNeeded];
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kCMPinVaultService,
        (__bridge id)kSecAttrAccount: host,
    };
    OSStatus status = SecItemDelete((__bridge CFDictionaryRef)query);
    if (status == errSecSuccess || status == errSecItemNotFound) return YES;
    NSLog(@"[PINVAULT] delete failed host=%@ status=%d", host, (int)status);
    if (error) *error = CMPinVaultMakeError(status, @"CMPinVault: SecItemDelete failed");
    return NO;
}

@end
