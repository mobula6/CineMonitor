//
//  CMPreferences.m
//  CineMonitor
//

#import "CMPreferences.h"

NSString * const kCMPrefsVersionKey               = @"CM_PrefsVersion";
NSString * const kCMPrefMonitorVolumeKey          = @"CM_MonitorVolume";
NSString * const kCMPrefAudioMutedKey             = @"CM_AudioMuted";
NSString * const kCMPrefAppLanguageKey            = @"CM_AppLanguage";
NSString * const kCMPrefAutoConnectKey            = @"CM_AutoConnect";
NSString * const kCMPrefAutoReconnectKey          = @"CM_AutoReconnect";
NSString * const kCMPrefRecordSafetyLockKey       = @"CM_RecordSafetyLock";
NSString * const kCMPrefRightRailExpandedKey      = @"CM_RightRailExpanded";
NSString * const kCMPrefPreviewProfileKey         = @"CM_PreviewProfile";
NSString * const kCMPrefLastCameraHostKey         = @"CM_LastCameraHost";
NSString * const kCMPrefLastCameraPortKey         = @"CM_LastCameraPort";
NSString * const kCMPrefLastCameraDeviceNameKey   = @"CM_LastCameraDeviceName";
NSString * const kCMPrefLastCameraModelNameKey    = @"CM_LastCameraModelName";
NSString * const kCMPrefLastManualHostKey         = @"CM_LastManualHost";
NSString * const kCMPrefLutNameKey                = @"CM_LutName";

// Legacy keys (v1) migrated and removed by migrateIfNeeded
static NSString * const kCMLegacyLastCameraDictKey = @"com.cinemonitor.last_connected_camera";
static NSString * const kCMLegacyLastCameraNameKey = @"CM_LastCameraName";

// Render config persisted keys (all read + written by +renderConfig / +setRenderConfig:)
static NSString * const kCMKeyPeakingEnabled        = @"CM_PeakingEnabled";
static NSString * const kCMKeyPeakingColor          = @"CM_PeakingColor";
static NSString * const kCMKeyPeakingSensitivity    = @"CM_PeakingSensitivity";
static NSString * const kCMKeyPeakingMonoBackground = @"CM_PeakingMonoBackground";
static NSString * const kCMKeyZebraEnabled          = @"CM_ZebraEnabled";
static NSString * const kCMKeyZebraHigh             = @"CM_ZebraHigh";
static NSString * const kCMKeyZebraMidEnabled       = @"CM_ZebraMidEnabled";
static NSString * const kCMKeyZebraMid              = @"CM_ZebraMid";
static NSString * const kCMKeyFalseColorEnabled     = @"CM_FalseColorEnabled";
static NSString * const kCMKeyLutEnabled            = @"CM_LutEnabled";
static NSString * const kCMKeyFrameGuideAspect      = @"CM_FrameGuideAspect";
static NSString * const kCMKeyFrameMatteOpacity     = @"CM_FrameMatteOpacity";
static NSString * const kCMKeyRuleOfThirds          = @"CM_RuleOfThirds";
static NSString * const kCMKeyCenterCross           = @"CM_CenterCross";
static NSString * const kCMKeySafeArea              = @"CM_SafeArea";
static NSString * const kCMKeyRotation              = @"CM_Rotation";
static NSString * const kCMKeyMirrorH               = @"CM_MirrorH";
static NSString * const kCMKeyFlipV                 = @"CM_FlipV";
static NSString * const kCMKeyPeakingMix            = @"CM_PeakingMix";
static NSString * const kCMKeySafeAreaAspectNum     = @"CM_SafeAreaAspectNum";
static NSString * const kCMKeySafeAreaAspectDen     = @"CM_SafeAreaAspectDen";
static NSString * const kCMKeySafeAreaWidthPercent  = @"CM_SafeAreaWidthPercent";

static inline float CMClampVolume(float v) {
    if (!(v == v)) return 0.0f;
    if (v < 0.0f) return 0.0f;
    if (v > 1.0f) return 1.0f;
    return v;
}

@implementation CMPreferences

+ (void)migrateIfNeeded {
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        [self performMigrationLocked];
    });
}

+ (void)performMigrationLocked {
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    NSInteger version = [ud objectForKey:kCMPrefsVersionKey] != nil
        ? [ud integerForKey:kCMPrefsVersionKey] : 0;
    if (version >= (NSInteger)kCMPrefsCurrentVersion) {
        return; // Already migrated: never reset again.
    }

    // 1) One-time reset of monitor volume / audio muted.
    //    CM_AppLanguage is intentionally never reset.
    [ud setFloat:0.0f forKey:kCMPrefMonitorVolumeKey];
    [ud setBool:YES forKey:kCMPrefAudioMutedKey];

    // 2) Migrate legacy last-connected-camera storage (iPad only).
    id legacyDictObj = [ud objectForKey:kCMLegacyLastCameraDictKey];
    BOOL hasCanonicalHost = ([ud objectForKey:kCMPrefLastCameraHostKey] != nil);
    if ([legacyDictObj isKindOfClass:[NSDictionary class]]) {
        NSDictionary *dict = (NSDictionary *)legacyDictObj;
        if (!hasCanonicalHost) {
            id hostObj = dict[@"host"];
            if ([hostObj isKindOfClass:[NSString class]] && [(NSString *)hostObj length] > 0) {
                NSString *host = (NSString *)hostObj;
                [ud setObject:host forKey:kCMPrefLastCameraHostKey];

                NSInteger port = kCMPrefsDefaultCameraPort;
                id portObj = dict[@"port"];
                if ([portObj isKindOfClass:[NSNumber class]] || [portObj isKindOfClass:[NSString class]]) {
                    NSInteger parsed = [portObj integerValue];
                    if (parsed > 0 && parsed <= 65535) port = parsed;
                }
                [ud setInteger:port forKey:kCMPrefLastCameraPortKey];

                id nameObj = dict[@"deviceName"];
                if ([nameObj isKindOfClass:[NSString class]] && [(NSString *)nameObj length] > 0) {
                    [ud setObject:(NSString *)nameObj forKey:kCMPrefLastCameraDeviceNameKey];
                }
                id modelObj = dict[@"modelName"];
                if ([modelObj isKindOfClass:[NSString class]] && [(NSString *)modelObj length] > 0) {
                    [ud setObject:(NSString *)modelObj forKey:kCMPrefLastCameraModelNameKey];
                }
            }
        }
    }
    // b) Old CM_LastCameraName -> CM_LastCameraDeviceName when canonical missing.
    if ([ud objectForKey:kCMPrefLastCameraDeviceNameKey] == nil) {
        id oldName = [ud objectForKey:kCMLegacyLastCameraNameKey];
        if ([oldName isKindOfClass:[NSString class]] && [(NSString *)oldName length] > 0) {
            [ud setObject:(NSString *)oldName forKey:kCMPrefLastCameraDeviceNameKey];
        }
    }
    // c) Remove legacy keys; CM_LastManualHost is kept as manual prefill fallback.
    [ud removeObjectForKey:kCMLegacyLastCameraDictKey];
    [ud removeObjectForKey:kCMLegacyLastCameraNameKey];

    // 3) New render keys fall back to defaults via +renderConfig when absent.
    [ud setInteger:(NSInteger)kCMPrefsCurrentVersion forKey:kCMPrefsVersionKey];
    [ud synchronize];
}

+ (NSInteger)prefsVersion {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefsVersionKey] == nil) return 0;
    return [ud integerForKey:kCMPrefsVersionKey];
}

// MARK: - Audio

+ (float)monitorVolume {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefMonitorVolumeKey] == nil) return 0.0f;
    return CMClampVolume([ud floatForKey:kCMPrefMonitorVolumeKey]);
}

+ (void)setMonitorVolume:(float)v {
    [self migrateIfNeeded];
    [[NSUserDefaults standardUserDefaults] setFloat:CMClampVolume(v) forKey:kCMPrefMonitorVolumeKey];
}

+ (BOOL)audioMuted {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefAudioMutedKey] == nil) return YES;
    return [ud boolForKey:kCMPrefAudioMutedKey];
}

+ (void)setAudioMuted:(BOOL)m {
    [self migrateIfNeeded];
    [[NSUserDefaults standardUserDefaults] setBool:!!m forKey:kCMPrefAudioMutedKey];
}

// MARK: - Language

+ (CMAppLanguage)language {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefAppLanguageKey] == nil) return CMAppLanguageSimplifiedChinese;
    NSInteger saved = [ud integerForKey:kCMPrefAppLanguageKey];
    return (saved == CMAppLanguageEnglish) ? CMAppLanguageEnglish : CMAppLanguageSimplifiedChinese;
}

+ (void)setLanguage:(CMAppLanguage)lang {
    [self migrateIfNeeded];
    NSInteger stored = (lang == CMAppLanguageEnglish) ? CMAppLanguageEnglish : CMAppLanguageSimplifiedChinese;
    [[NSUserDefaults standardUserDefaults] setInteger:stored forKey:kCMPrefAppLanguageKey];
}

// MARK: - Toggles

+ (BOOL)autoConnect {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefAutoConnectKey] == nil) return YES; // iPad legacy default
    return [ud boolForKey:kCMPrefAutoConnectKey];
}

+ (void)setAutoConnect:(BOOL)v {
    [self migrateIfNeeded];
    [[NSUserDefaults standardUserDefaults] setBool:!!v forKey:kCMPrefAutoConnectKey];
}

+ (BOOL)autoReconnect {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefAutoReconnectKey] == nil) return YES;
    return [ud boolForKey:kCMPrefAutoReconnectKey];
}

+ (void)setAutoReconnect:(BOOL)v {
    [self migrateIfNeeded];
    [[NSUserDefaults standardUserDefaults] setBool:!!v forKey:kCMPrefAutoReconnectKey];
}

+ (BOOL)recordSafetyLock {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefRecordSafetyLockKey] == nil) return YES;
    return [ud boolForKey:kCMPrefRecordSafetyLockKey];
}

+ (void)setRecordSafetyLock:(BOOL)v {
    [self migrateIfNeeded];
    [[NSUserDefaults standardUserDefaults] setBool:!!v forKey:kCMPrefRecordSafetyLockKey];
}

+ (BOOL)rightRailExpanded {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefRightRailExpandedKey] == nil) return NO;
    return [ud boolForKey:kCMPrefRightRailExpandedKey];
}

+ (void)setRightRailExpanded:(BOOL)v {
    [self migrateIfNeeded];
    [[NSUserDefaults standardUserDefaults] setBool:!!v forKey:kCMPrefRightRailExpandedKey];
}

+ (CMPreviewProfile)previewProfile {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefPreviewProfileKey] == nil) return CMPreviewProfile1080p30;
    NSInteger value = [ud integerForKey:kCMPrefPreviewProfileKey];
    if (value < CMPreviewProfileAutoCap30 || value > CMPreviewProfile1080p60) {
        return CMPreviewProfile1080p30;
    }
    return (CMPreviewProfile)value;
}

+ (void)setPreviewProfile:(CMPreviewProfile)p {
    [self migrateIfNeeded];
    NSInteger value = (NSInteger)p;
    if (value < CMPreviewProfileAutoCap30 || value > CMPreviewProfile1080p60) {
        value = CMPreviewProfile1080p30;
    }
    [[NSUserDefaults standardUserDefaults] setInteger:value forKey:kCMPrefPreviewProfileKey];
}

// MARK: - Render config

+ (CMRenderConfig)renderConfig {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    CMRenderConfig cfg = CMRenderConfigDefault();

    if ([ud objectForKey:kCMKeyPeakingEnabled] != nil)        cfg.peakingEnabled = [ud boolForKey:kCMKeyPeakingEnabled];
    if ([ud objectForKey:kCMKeyPeakingColor] != nil)          cfg.peakingColor = (CMPeakingColor)[ud integerForKey:kCMKeyPeakingColor];
    if ([ud objectForKey:kCMKeyPeakingSensitivity] != nil)    cfg.peakingSensitivity = (CMPeakingSensitivity)[ud integerForKey:kCMKeyPeakingSensitivity];
    if ([ud objectForKey:kCMKeyPeakingMonoBackground] != nil) cfg.peakingMonoBackground = [ud boolForKey:kCMKeyPeakingMonoBackground];

    if ([ud objectForKey:kCMKeyZebraEnabled] != nil)          cfg.zebraEnabled = [ud boolForKey:kCMKeyZebraEnabled];
    if ([ud objectForKey:kCMKeyZebraHigh] != nil)             cfg.zebraHighThreshold = [ud floatForKey:kCMKeyZebraHigh];
    if ([ud objectForKey:kCMKeyZebraMidEnabled] != nil)       cfg.zebraMidEnabled = [ud boolForKey:kCMKeyZebraMidEnabled];
    if ([ud objectForKey:kCMKeyZebraMid] != nil)              cfg.zebraMidThreshold = [ud floatForKey:kCMKeyZebraMid];

    if ([ud objectForKey:kCMKeyFalseColorEnabled] != nil)     cfg.falseColorEnabled = [ud boolForKey:kCMKeyFalseColorEnabled];
    if ([ud objectForKey:kCMKeyLutEnabled] != nil)            cfg.lutEnabled = [ud boolForKey:kCMKeyLutEnabled];

    if ([ud objectForKey:kCMKeyFrameGuideAspect] != nil)      cfg.frameGuideAspect = (CMFrameGuideAspect)[ud integerForKey:kCMKeyFrameGuideAspect];
    if ([ud objectForKey:kCMKeyFrameMatteOpacity] != nil)     cfg.frameMatteOpacity = [ud floatForKey:kCMKeyFrameMatteOpacity];
    if ([ud objectForKey:kCMKeyRuleOfThirds] != nil)          cfg.ruleOfThirdsEnabled = [ud boolForKey:kCMKeyRuleOfThirds];
    if ([ud objectForKey:kCMKeyCenterCross] != nil)           cfg.centerCrossEnabled = [ud boolForKey:kCMKeyCenterCross];
    if ([ud objectForKey:kCMKeySafeArea] != nil)              cfg.safeAreaEnabled = [ud boolForKey:kCMKeySafeArea];

    if ([ud objectForKey:kCMKeyRotation] != nil)              cfg.rotation = (CMVideoRotation)[ud integerForKey:kCMKeyRotation];
    if ([ud objectForKey:kCMKeyMirrorH] != nil)               cfg.mirrorHorizontal = [ud boolForKey:kCMKeyMirrorH];
    if ([ud objectForKey:kCMKeyFlipV] != nil)                 cfg.flipVertical = [ud boolForKey:kCMKeyFlipV];

    if ([ud objectForKey:kCMKeyPeakingMix] != nil)            cfg.peakingMix = [ud floatForKey:kCMKeyPeakingMix];
    if ([ud objectForKey:kCMKeySafeAreaAspectNum] != nil)     cfg.safeAreaAspectNum = (int32_t)[ud integerForKey:kCMKeySafeAreaAspectNum];
    if ([ud objectForKey:kCMKeySafeAreaAspectDen] != nil)     cfg.safeAreaAspectDen = (int32_t)[ud integerForKey:kCMKeySafeAreaAspectDen];
    if ([ud objectForKey:kCMKeySafeAreaWidthPercent] != nil)  cfg.safeAreaWidthPercent = [ud floatForKey:kCMKeySafeAreaWidthPercent];

    // Transient fields (zoomScale, panOffset, scopeMode, isRecording, isSignalLost,
    // isFullRangeYUV) are intentionally not persisted: keep defaults.
    return CMRenderConfigNormalize(cfg);
}

+ (void)setRenderConfig:(CMRenderConfig)cfg {
    [self migrateIfNeeded];
    CMRenderConfig n = CMRenderConfigNormalize(cfg);
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];

    [ud setBool:n.peakingEnabled forKey:kCMKeyPeakingEnabled];
    [ud setInteger:(NSInteger)n.peakingColor forKey:kCMKeyPeakingColor];
    [ud setInteger:(NSInteger)n.peakingSensitivity forKey:kCMKeyPeakingSensitivity];
    [ud setBool:n.peakingMonoBackground forKey:kCMKeyPeakingMonoBackground];

    [ud setBool:n.zebraEnabled forKey:kCMKeyZebraEnabled];
    [ud setFloat:n.zebraHighThreshold forKey:kCMKeyZebraHigh];
    [ud setBool:n.zebraMidEnabled forKey:kCMKeyZebraMidEnabled];
    [ud setFloat:n.zebraMidThreshold forKey:kCMKeyZebraMid];

    [ud setBool:n.falseColorEnabled forKey:kCMKeyFalseColorEnabled];
    [ud setBool:n.lutEnabled forKey:kCMKeyLutEnabled];

    [ud setInteger:(NSInteger)n.frameGuideAspect forKey:kCMKeyFrameGuideAspect];
    [ud setFloat:n.frameMatteOpacity forKey:kCMKeyFrameMatteOpacity];
    [ud setBool:n.ruleOfThirdsEnabled forKey:kCMKeyRuleOfThirds];
    [ud setBool:n.centerCrossEnabled forKey:kCMKeyCenterCross];
    [ud setBool:n.safeAreaEnabled forKey:kCMKeySafeArea];

    [ud setInteger:(NSInteger)n.rotation forKey:kCMKeyRotation];
    [ud setBool:n.mirrorHorizontal forKey:kCMKeyMirrorH];
    [ud setBool:n.flipVertical forKey:kCMKeyFlipV];

    [ud setFloat:n.peakingMix forKey:kCMKeyPeakingMix];
    [ud setInteger:(NSInteger)n.safeAreaAspectNum forKey:kCMKeySafeAreaAspectNum];
    [ud setInteger:(NSInteger)n.safeAreaAspectDen forKey:kCMKeySafeAreaAspectDen];
    [ud setFloat:n.safeAreaWidthPercent forKey:kCMKeySafeAreaWidthPercent];
}

+ (nullable NSString *)lutName {
    [self migrateIfNeeded];
    id obj = [[NSUserDefaults standardUserDefaults] objectForKey:kCMPrefLutNameKey];
    if ([obj isKindOfClass:[NSString class]] && [(NSString *)obj length] > 0) return (NSString *)obj;
    return nil;
}

+ (void)setLutName:(nullable NSString *)name {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if (name.length > 0) {
        [ud setObject:name forKey:kCMPrefLutNameKey];
    } else {
        [ud removeObjectForKey:kCMPrefLutNameKey];
    }
}

// MARK: - Last connected camera

+ (nullable NSString *)lastCameraHost {
    [self migrateIfNeeded];
    id obj = [[NSUserDefaults standardUserDefaults] objectForKey:kCMPrefLastCameraHostKey];
    if ([obj isKindOfClass:[NSString class]] && [(NSString *)obj length] > 0) return (NSString *)obj;
    return nil;
}

+ (uint16_t)lastCameraPort {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if ([ud objectForKey:kCMPrefLastCameraPortKey] == nil) return kCMPrefsDefaultCameraPort;
    NSInteger p = [ud integerForKey:kCMPrefLastCameraPortKey];
    return (p > 0 && p <= 65535) ? (uint16_t)p : kCMPrefsDefaultCameraPort;
}

+ (nullable NSString *)lastCameraDeviceName {
    [self migrateIfNeeded];
    id obj = [[NSUserDefaults standardUserDefaults] objectForKey:kCMPrefLastCameraDeviceNameKey];
    if ([obj isKindOfClass:[NSString class]] && [(NSString *)obj length] > 0) return (NSString *)obj;
    return nil;
}

+ (nullable NSString *)lastCameraModelName {
    [self migrateIfNeeded];
    id obj = [[NSUserDefaults standardUserDefaults] objectForKey:kCMPrefLastCameraModelNameKey];
    if ([obj isKindOfClass:[NSString class]] && [(NSString *)obj length] > 0) return (NSString *)obj;
    return nil;
}

+ (void)saveLastCameraHost:(NSString *)host
                      port:(uint16_t)port
                deviceName:(nullable NSString *)name
                 modelName:(nullable NSString *)model {
    [self migrateIfNeeded];
    if (host.length == 0) return;
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    [ud setObject:host forKey:kCMPrefLastCameraHostKey];
    uint16_t resolvedPort = (port > 0) ? port : kCMPrefsDefaultCameraPort;
    [ud setInteger:(NSInteger)resolvedPort forKey:kCMPrefLastCameraPortKey];
    if (name.length > 0) {
        [ud setObject:name forKey:kCMPrefLastCameraDeviceNameKey];
    } else {
        [ud removeObjectForKey:kCMPrefLastCameraDeviceNameKey];
    }
    if (model.length > 0) {
        [ud setObject:model forKey:kCMPrefLastCameraModelNameKey];
    } else {
        [ud removeObjectForKey:kCMPrefLastCameraModelNameKey];
    }
}

+ (void)clearLastCamera {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    [ud removeObjectForKey:kCMPrefLastCameraHostKey];
    [ud removeObjectForKey:kCMPrefLastCameraPortKey];
    [ud removeObjectForKey:kCMPrefLastCameraDeviceNameKey];
    [ud removeObjectForKey:kCMPrefLastCameraModelNameKey];
    [ud synchronize];
}

// MARK: - Manual host

+ (nullable NSString *)lastManualHost {
    [self migrateIfNeeded];
    id obj = [[NSUserDefaults standardUserDefaults] objectForKey:kCMPrefLastManualHostKey];
    if ([obj isKindOfClass:[NSString class]] && [(NSString *)obj length] > 0) return (NSString *)obj;
    return nil;
}

+ (void)setLastManualHost:(nullable NSString *)host {
    [self migrateIfNeeded];
    NSUserDefaults *ud = [NSUserDefaults standardUserDefaults];
    if (host.length > 0) {
        [ud setObject:host forKey:kCMPrefLastManualHostKey];
    } else {
        [ud removeObjectForKey:kCMPrefLastManualHostKey];
    }
}

// MARK: - Legacy-named helpers

+ (void)loadPersistedPreferences {
    [self migrateIfNeeded];
}

+ (void)savePersistedPreferences {
    [[NSUserDefaults standardUserDefaults] synchronize];
}

@end
