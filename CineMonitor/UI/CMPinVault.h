//
//  CMPinVault.h
//  CineMonitor
//
//  Unified Keychain PIN vault (contract §4.2 / §4.3 E).
//  Service: com.cinemonitor.camera.pin
//  Accessibility: kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly
//  Legacy service com.cinemonitor.remote-pin is migrated lazily on read.
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

extern NSString * const kCMPinVaultService;        // @"com.cinemonitor.camera.pin"
extern NSString * const kCMPinVaultLegacyService;  // @"com.cinemonitor.remote-pin"
extern NSString * const kCMPinVaultErrorDomain;

@interface CMPinVault : NSObject

/// Lazily copies any items from the legacy service to the unified service.
/// Idempotent; safe to call from any thread.
+ (void)migrateLegacyIfNeeded;

/// Save (replace) the PIN for host/account key. All OSStatus failures populate error.
+ (BOOL)savePIN:(NSString *)pin forHost:(NSString *)host error:(NSError * _Nullable * _Nullable)error;

/// Look up a saved PIN (runs legacy migration first). Returns nil when absent/error.
+ (nullable NSString *)savedPINForHost:(NSString *)host;

/// Delete the saved PIN for host/account key (errSecItemNotFound counts as success).
+ (BOOL)deletePINForHost:(NSString *)host error:(NSError * _Nullable * _Nullable)error;

@end

NS_ASSUME_NONNULL_END
