//
//  CMRemoteAuth.h
//  CineMonitor - Protocol Layer
//
//  Blackmagic Camera Remote Protocol v5.0 SHA-256 double-salt challenge-response
//  authentication + iOS Keychain helper for runtime PIN storage.
//  No PIN is ever hardcoded.
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

extern const int CMRemoteProtoMajor; // 5
extern const int CMRemoteProtoMinor; // 0

@interface CMRemoteAuth : NSObject

/// Generate a 32-byte cryptographically random client nonce encoded as 64 lowercase hex chars.
+ (NSString *)generateClientNonceHex;

/// Compute password hash for conn_request:
///   inner = SHA256(UTF8(password) || SALT1)
///   out   = hex(SHA256(nonce64 || inner || SALT2))
/// Returns nil if nonceHex is not 128 valid hex characters (64 bytes).
+ (nullable NSString *)passwordHashForPIN:(NSString *)pin nonceHex:(NSString *)nonceHex;

/// Build ParticipantInfo dictionary for hello_request.
+ (NSDictionary<NSString *, id> *)participantInfoWithUUID:(NSString *)uuidString
                                               deviceName:(NSString *)deviceName
                                                modelName:(NSString *)modelName
                                                slateName:(nullable NSString *)slateName;

#pragma mark - Keychain PIN Storage (Runtime Only)

+ (BOOL)savePIN:(NSString *)pin forCameraKey:(NSString *)cameraKey;
+ (nullable NSString *)loadPINForCameraKey:(NSString *)cameraKey;
+ (BOOL)deletePINForCameraKey:(NSString *)cameraKey;

#pragma mark - Last Connected Camera Memory (NSUserDefaults, No PIN Stored)

+ (void)saveLastConnectedCameraWithKey:(NSString *)cameraKey
                                  host:(NSString *)host
                                  port:(uint16_t)port
                            deviceName:(nullable NSString *)deviceName;
/// Returns dictionary with keys @"cameraKey", @"host", @"port", @"deviceName", or nil.
+ (nullable NSDictionary<NSString *, id> *)loadLastConnectedCamera;
+ (void)clearLastConnectedCamera;

@end

NS_ASSUME_NONNULL_END
