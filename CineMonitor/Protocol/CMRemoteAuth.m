//
//  CMRemoteAuth.m
//  CineMonitor - Protocol Layer
//

#import "CMRemoteAuth.h"
#import <CommonCrypto/CommonDigest.h>
#import <Security/Security.h>

const int CMRemoteProtoMajor = 5;
const int CMRemoteProtoMinor = 0;

// Protocol interoperability salts for Blackmagic Camera Remote Protocol 5.0
static const uint8_t kBmdSalt1[8] = {0x0e, 0x7b, 0x97, 0xa6, 0x7b, 0xd5, 0xd0, 0xed};
static const uint8_t kBmdSalt2[8] = {0x55, 0x81, 0x3b, 0x67, 0x55, 0xc0, 0x37, 0xb1};

static NSString * const kKeychainService = @"com.cinemonitor.remote-pin";

@implementation CMRemoteAuth

+ (NSString *)hexStringFromBytes:(const uint8_t *)bytes length:(NSUInteger)length {
    static const char kHex[] = "0123456789abcdef";
    char *out = malloc(length * 2 + 1);
    if (!out) return @"";
    for (NSUInteger i = 0; i < length; i++) {
        out[i * 2]     = kHex[(bytes[i] >> 4) & 0x0F];
        out[i * 2 + 1] = kHex[bytes[i] & 0x0F];
    }
    out[length * 2] = '\0';
    NSString *result = [NSString stringWithUTF8String:out];
    free(out);
    return result;
}

+ (nullable NSData *)dataFromHexString:(NSString *)hex {
    if (hex.length == 0 || (hex.length % 2) != 0) return nil;
    NSUInteger byteCount = hex.length / 2;
    NSMutableData *data = [NSMutableData dataWithLength:byteCount];
    uint8_t *dst = data.mutableBytes;
    const char *src = hex.UTF8String;
    for (NSUInteger i = 0; i < byteCount; i++) {
        char hi = src[i * 2];
        char lo = src[i * 2 + 1];
        int hv = (hi >= '0' && hi <= '9') ? (hi - '0')
               : (hi >= 'a' && hi <= 'f') ? (hi - 'a' + 10)
               : (hi >= 'A' && hi <= 'F') ? (hi - 'A' + 10) : -1;
        int lv = (lo >= '0' && lo <= '9') ? (lo - '0')
               : (lo >= 'a' && lo <= 'f') ? (lo - 'a' + 10)
               : (lo >= 'A' && lo <= 'F') ? (lo - 'A' + 10) : -1;
        if (hv < 0 || lv < 0) return nil;
        dst[i] = (uint8_t)((hv << 4) | lv);
    }
    return data;
}

+ (NSString *)generateClientNonceHex {
    uint8_t nonce[32] = {0};
    if (SecRandomCopyBytes(kSecRandomDefault, sizeof(nonce), nonce) != errSecSuccess) {
        arc4random_buf(nonce, sizeof(nonce));
    }
    return [self hexStringFromBytes:nonce length:sizeof(nonce)];
}

+ (nullable NSString *)passwordHashForPIN:(NSString *)pin nonceHex:(NSString *)nonceHex {
    NSData *nonceData = [self dataFromHexString:nonceHex];
    if (nonceData.length != 64) {
        return nil;
    }

    NSData *pinData = [pin dataUsingEncoding:NSUTF8StringEncoding];
    if (!pinData) return nil;

    // inner = SHA256(UTF8(pin) || SALT1)
    CC_SHA256_CTX ctx1;
    CC_SHA256_Init(&ctx1);
    CC_SHA256_Update(&ctx1, pinData.bytes, (CC_LONG)pinData.length);
    CC_SHA256_Update(&ctx1, kBmdSalt1, sizeof(kBmdSalt1));
    uint8_t inner[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256_Final(inner, &ctx1);

    // outer = SHA256(nonce64 || inner || SALT2)
    CC_SHA256_CTX ctx2;
    CC_SHA256_Init(&ctx2);
    CC_SHA256_Update(&ctx2, nonceData.bytes, (CC_LONG)nonceData.length);
    CC_SHA256_Update(&ctx2, inner, sizeof(inner));
    CC_SHA256_Update(&ctx2, kBmdSalt2, sizeof(kBmdSalt2));
    uint8_t outer[CC_SHA256_DIGEST_LENGTH];
    CC_SHA256_Final(outer, &ctx2);

    memset(inner, 0, sizeof(inner));
    return [self hexStringFromBytes:outer length:sizeof(outer)];
}

+ (NSDictionary<NSString *, id> *)participantInfoWithUUID:(NSString *)uuidString
                                               deviceName:(NSString *)deviceName
                                                modelName:(NSString *)modelName
                                                slateName:(nullable NSString *)slateName {
    return @{
        @"uuid": uuidString ?: @"",
        @"model_name": modelName ?: @"iPad Pro",
        @"device_name": deviceName ?: @"CineMonitor",
        @"slate_name": (slateName.length > 0) ? slateName : (deviceName ?: @"CineMonitor"),
        @"proto_major": @(CMRemoteProtoMajor),
        @"proto_minor": @(CMRemoteProtoMinor),
    };
}

#pragma mark - Keychain

+ (BOOL)savePIN:(NSString *)pin forCameraKey:(NSString *)cameraKey {
    if (cameraKey.length == 0 || pin == nil) return NO;
    NSData *secret = [pin dataUsingEncoding:NSUTF8StringEncoding];
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kKeychainService,
        (__bridge id)kSecAttrAccount: cameraKey,
    };
    SecItemDelete((__bridge CFDictionaryRef)query);
    NSMutableDictionary *add = [query mutableCopy];
    add[(__bridge id)kSecValueData] = secret;
    add[(__bridge id)kSecAttrAccessible] = (__bridge id)kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly;
    OSStatus status = SecItemAdd((__bridge CFDictionaryRef)add, NULL);
    return (status == errSecSuccess);
}

+ (nullable NSString *)loadPINForCameraKey:(NSString *)cameraKey {
    if (cameraKey.length == 0) return nil;
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kKeychainService,
        (__bridge id)kSecAttrAccount: cameraKey,
        (__bridge id)kSecReturnData: @YES,
        (__bridge id)kSecMatchLimit: (__bridge id)kSecMatchLimitOne,
    };
    CFTypeRef result = NULL;
    OSStatus status = SecItemCopyMatching((__bridge CFDictionaryRef)query, &result);
    if (status != errSecSuccess || result == NULL) return nil;
    NSData *data = (__bridge_transfer NSData *)result;
    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

+ (BOOL)deletePINForCameraKey:(NSString *)cameraKey {
    if (cameraKey.length == 0) return NO;
    NSDictionary *query = @{
        (__bridge id)kSecClass: (__bridge id)kSecClassGenericPassword,
        (__bridge id)kSecAttrService: kKeychainService,
        (__bridge id)kSecAttrAccount: cameraKey,
    };
    OSStatus status = SecItemDelete((__bridge CFDictionaryRef)query);
    return (status == errSecSuccess || status == errSecItemNotFound);
}

#pragma mark - Last Connected Camera Memory

static NSString * const kLastCameraDefaultsKey = @"com.cinemonitor.last_connected_camera";

+ (void)saveLastConnectedCameraWithKey:(NSString *)cameraKey
                                  host:(NSString *)host
                                  port:(uint16_t)port
                            deviceName:(nullable NSString *)deviceName {
    if (host.length == 0) return;
    NSString *resolvedKey = (cameraKey.length > 0)
        ? cameraKey
        : [NSString stringWithFormat:@"manual-%@:%u", host.lowercaseString, (unsigned)(port ?: 2222)];
    NSDictionary *info = @{
        @"cameraKey": resolvedKey,
        @"host": host,
        @"port": @(port ?: 2222),
        @"deviceName": (deviceName.length > 0) ? deviceName : host,
    };
    [[NSUserDefaults standardUserDefaults] setObject:info forKey:kLastCameraDefaultsKey];
}

+ (nullable NSDictionary<NSString *, id> *)loadLastConnectedCamera {
    id obj = [[NSUserDefaults standardUserDefaults] objectForKey:kLastCameraDefaultsKey];
    if (![obj isKindOfClass:[NSDictionary class]]) return nil;
    NSDictionary *dict = (NSDictionary *)obj;
    if (![dict[@"host"] isKindOfClass:[NSString class]] || [(NSString *)dict[@"host"] length] == 0) {
        return nil;
    }
    return dict;
}

+ (void)clearLastConnectedCamera {
    [[NSUserDefaults standardUserDefaults] removeObjectForKey:kLastCameraDefaultsKey];
}

@end
