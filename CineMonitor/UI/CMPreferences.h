//
//  CMPreferences.h
//  CineMonitor
//
//  Single source of truth for all NSUserDefaults keys (contract §2.2 / §4.3 E).
//  v0.4.5 preferences schema version 2. Includes one-time migration of:
//    - monitor volume -> 0.0f, audio muted -> true
//    - legacy last-camera keys/dictionary -> CM_LastCamera*
//    - language (CM_AppLanguage) is NEVER reset (default zh-Hans)
//
//  NOTE: CMLocalization.m must read/write CM_AppLanguage exclusively through
//  +[CMPreferences language] / +[CMPreferences setLanguage:].
//

#import <Foundation/Foundation.h>
#import <CoreGraphics/CoreGraphics.h>
#import "../Render/CMRenderConfig.h"
#import "../Protocol/CMProtocolBridge.h"
#import "CMLocalization.h"

NS_ASSUME_NONNULL_BEGIN

// Preference keys (kept identical to Android SharedPrefsAppSettings keys)
extern NSString * const kCMPrefsVersionKey;                 // @"CM_PrefsVersion" (int, current 2)
extern NSString * const kCMPrefMonitorVolumeKey;            // @"CM_MonitorVolume" (float 0..1)
extern NSString * const kCMPrefAudioMutedKey;               // @"CM_AudioMuted" (bool)
extern NSString * const kCMPrefAppLanguageKey;              // @"CM_AppLanguage" (int)
extern NSString * const kCMPrefAutoConnectKey;              // @"CM_AutoConnect" (bool, iPad default YES)
extern NSString * const kCMPrefAutoReconnectKey;            // @"CM_AutoReconnect" (bool, default YES)
extern NSString * const kCMPrefRecordSafetyLockKey;         // @"CM_RecordSafetyLock" (bool, default YES)
extern NSString * const kCMPrefRightRailExpandedKey;        // @"CM_RightRailExpanded" (bool, default NO)
extern NSString * const kCMPrefPreviewProfileKey;           // @"CM_PreviewProfile" (int, default 1080p30 = 2)
extern NSString * const kCMPrefLastCameraHostKey;           // @"CM_LastCameraHost"
extern NSString * const kCMPrefLastCameraPortKey;           // @"CM_LastCameraPort"
extern NSString * const kCMPrefLastCameraDeviceNameKey;     // @"CM_LastCameraDeviceName"
extern NSString * const kCMPrefLastCameraModelNameKey;      // @"CM_LastCameraModelName"
extern NSString * const kCMPrefLastManualHostKey;           // @"CM_LastManualHost"
extern NSString * const kCMPrefLutNameKey;                  // @"CM_LutName" (iPad optional)

static const NSInteger kCMPrefsCurrentVersion = 2;
static const uint16_t kCMPrefsDefaultCameraPort = 2222;

@interface CMPreferences : NSObject

/// Runs the one-time v1 -> v2 migration (idempotent, in-process once, skips when
/// CM_PrefsVersion >= 2). Every accessor below also calls this lazily.
+ (void)migrateIfNeeded;

/// Current schema version stored in CM_PrefsVersion (0 if absent).
+ (NSInteger)prefsVersion;
// MARK: - Audio
/// 0.0f..1.0f (default 0.0f; reset once by v1->v2 migration).
+ (float)monitorVolume;
+ (void)setMonitorVolume:(float)v;
/// Default YES (reset once by v1->v2 migration).
+ (BOOL)audioMuted;
+ (void)setAudioMuted:(BOOL)m;

// MARK: - Language (persisted CM_AppLanguage; default zh-Hans; never reset)
+ (CMAppLanguage)language;
+ (void)setLanguage:(CMAppLanguage)lang;

// MARK: - Session / UI toggles
+ (BOOL)autoConnect;
+ (void)setAutoConnect:(BOOL)v;
+ (BOOL)autoReconnect;
+ (void)setAutoReconnect:(BOOL)v;
+ (BOOL)recordSafetyLock;
+ (void)setRecordSafetyLock:(BOOL)v;
+ (BOOL)rightRailExpanded;
+ (void)setRightRailExpanded:(BOOL)v;
/// Default CMPreviewProfile1080p30 on iPad (platform-specific mapping kept).
+ (CMPreviewProfile)previewProfile;
+ (void)setPreviewProfile:(CMPreviewProfile)p;

// MARK: - Render config (full load/save of every persisted key; normalized)
+ (CMRenderConfig)renderConfig;
+ (void)setRenderConfig:(CMRenderConfig)cfg;
/// Optional: last LUT file name (CM_LutName).
+ (nullable NSString *)lutName;
+ (void)setLutName:(nullable NSString *)name;

// MARK: - Last connected camera (single read/write entry point)
+ (nullable NSString *)lastCameraHost;
+ (uint16_t)lastCameraPort;
+ (nullable NSString *)lastCameraDeviceName;
+ (nullable NSString *)lastCameraModelName;
+ (void)saveLastCameraHost:(NSString *)host
                      port:(uint16_t)port
                deviceName:(nullable NSString *)name
                 modelName:(nullable NSString *)model;
+ (void)clearLastCamera;

// MARK: - Manual host prefill fallback
+ (nullable NSString *)lastManualHost;
+ (void)setLastManualHost:(nullable NSString *)host;

// MARK: - Legacy-named helpers (kept so VC migration stays minimal)
/// Ensures migration has run and flushes defaults (equivalent to migrateIfNeeded).
+ (void)loadPersistedPreferences;
/// Flushes pending writes to disk (synchronize).
+ (void)savePersistedPreferences;

@end

NS_ASSUME_NONNULL_END
