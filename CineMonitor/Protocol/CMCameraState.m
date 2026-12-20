//
//  CMCameraState.m
//  CineMonitor - Protocol Layer
//

#import "CMCameraState.h"
#import <QuartzCore/QuartzCore.h>
#if __has_include(<UIKit/UIKit.h>)
#import "CMCompatibility.h"
#endif

static NSString * const kShutterDisplayModeDefaultsKey = @"com.cinemonitor.shutter_display_mode";

NSString *CMRemoteVideoCodecDisplayText(CMRemoteVideoCodec codec) {
    const char *text = cm_pb_video_codec_display_name((cm_pb_video_codec_t)codec);
    return text ? [NSString stringWithUTF8String:text] : @"--";
}

NSInteger CMDecodeBackendValueForRemoteVideoCodec(CMRemoteVideoCodec codec) {
    switch (codec) {
        case CMRemoteVideoCodecH264:
            return 1; // CMDecodeBackendHard (VideoToolbox)
        case CMRemoteVideoCodecH265Main:
        case CMRemoteVideoCodecH265Main10:
        case CMRemoteVideoCodecH265Main422_10:
            return 2; // CMDecodeBackendSoft (FFmpeg NEON)
        default:
            return 0; // CMDecodeBackendNone
    }
}

NSString *CMDecoderNameForRemoteVideoCodec(CMRemoteVideoCodec codec) {
    switch (codec) {
        case CMRemoteVideoCodecH264:
            return @"VideoToolbox H.264";
        case CMRemoteVideoCodecH265Main:
        case CMRemoteVideoCodecH265Main10:
        case CMRemoteVideoCodecH265Main422_10:
            return @"FFmpeg HEVC NEON";
        default:
            return @"";
    }
}

@implementation CMShootingFrameRateOption

- (instancetype)initWithNum:(uint32_t)num den:(uint32_t)den {
    self = [super init];
    if (self) {
        _num = num;
        _den = den ? den : 1;
        _value = (double)_num / (double)_den;
        if (_den == 1001 && _num == 24000) _displayLabel = @"23.976";
        else if (_den == 1001 && _num == 30000) _displayLabel = @"29.97";
        else if (_den == 1001 && _num == 60000) _displayLabel = @"59.94";
        else if (_den == 1) _displayLabel = [NSString stringWithFormat:@"%u", (unsigned)_num];
        else _displayLabel = [NSString stringWithFormat:@"%.2f", _value];
    }
    return self;
}

@end

@interface CMCameraState ()
@property (nonatomic, copy) NSArray<CMShootingFrameRateOption *> *protocolFrameRates;
@end

@implementation CMCameraLens

- (BOOL)isAutoLens {
    return [self.cameraId isEqualToString:@"LensAuto"];
}

- (BOOL)isFront {
    if (self.lensType == 4 || self.lensType == 7) return YES;
    NSString *lower = self.cameraId.lowercaseString;
    if ([lower containsString:@"front"] || [lower containsString:@"selfie"]) return YES;
    return NO;
}

- (CMCameraLensKind)lensKind {
    if (self.isAutoLens) return CMCameraLensKindAuto;
    switch (self.lensType) {
        case 1:
        case 5:
            return CMCameraLensKindUltraWide;
        case 2:
            return CMCameraLensKindWideMain;
        case 3:
        case 6:
            return CMCameraLensKindTelephoto;
        case 4:
        case 7:
            return CMCameraLensKindFront;
        default:
            if (self.isFront) return CMCameraLensKindFront;
            if (self.opticalZoomFactor > 0.0f && self.opticalZoomFactor < 0.85f) return CMCameraLensKindUltraWide;
            if (self.opticalZoomFactor >= 1.7f) return CMCameraLensKindTelephoto;
            if (self.opticalZoomFactor > 0.0f) return CMCameraLensKindWideMain;
            return CMCameraLensKindUnknown;
    }
}

- (uint32_t)equivalentFocalLengthMm {
    return self.focalLengthMM;
}

- (float)opticalZoomMappingBase {
    if (self.opticalZoomFactor > 0.05f) return self.opticalZoomFactor;
    if (self.zoomMin > 0.0f && self.zoomMin < 0.9f) return self.zoomMin;
    return 1.0f;
}

- (BOOL)usesLocalZoomScale {
    // LensAuto reports the camera's overall global range directly (e.g. Xiaomi 0.6..10).
    if (self.isAutoLens) return NO;
    if (self.zoomMin <= 0.0f || self.zoomMax <= 0.0f) return NO; // no metadata -> identity/global
    float opt = [self opticalZoomMappingBase];
    if (fabsf(self.zoomMin - opt) <= 0.05f) return NO; // zoom_min equals optical base -> global metadata
    if (self.zoomMin < 0.9f) return NO;                // sub-1x lower bound -> global metadata
    // Xiaomi-style: zoom_min == 1.0 on every physical lens while optical base differs (0.6 / 2.0).
    return YES;
}

- (float)localMinZoomFactor {
    if (self.zoomMin <= 0.0f) return 1.0f;
    if ([self usesLocalZoomScale]) return self.zoomMin;
    return MAX(0.01f, self.zoomMin / [self opticalZoomMappingBase]);
}

- (float)localMaxZoomFactor {
    float lmin = [self localMinZoomFactor];
    if (self.zoomMax <= 0.0f) return lmin;
    if ([self usesLocalZoomScale]) return MAX(lmin, self.zoomMax);
    return MAX(lmin, self.zoomMax / [self opticalZoomMappingBase]);
}

- (float)globalMinZoomFactor {
    float opt = [self opticalZoomMappingBase];
    if (self.zoomMin <= 0.0f) return opt;
    if ([self usesLocalZoomScale]) return opt * self.zoomMin;
    return self.zoomMin;
}

- (float)globalMaxZoomFactor {
    float gmin = [self globalMinZoomFactor];
    float opt = [self opticalZoomMappingBase];
    if (self.zoomMax <= 0.0f) return gmin;
    if ([self usesLocalZoomScale]) return MAX(gmin, opt * self.zoomMax);
    return MAX(gmin, self.zoomMax);
}

- (float)minZoomFactor {
    return [self globalMinZoomFactor];
}

- (float)maxZoomFactor {
    return [self globalMaxZoomFactor];
}

- (float)protocolZoomForGlobalZoom:(float)globalZoom {
    if (![self usesLocalZoomScale]) return globalZoom;
    float opt = [self opticalZoomMappingBase];
    if (opt <= 0.01f) return globalZoom;
    return globalZoom / opt;
}

- (float)globalZoomForProtocolZoom:(float)protocolZoom {
    if (![self usesLocalZoomScale]) return protocolZoom;
    float opt = [self opticalZoomMappingBase];
    return protocolZoom * opt;
}

- (BOOL)supportsContinuousZoom {
    return (self.maxZoomFactor > self.minZoomFactor + 0.05f);
}

- (BOOL)supportsManualFocus {
    return !self.isFront;
}

- (NSString *)formattedZoomBadge {
    float z = (self.opticalZoomFactor > 0.0f) ? self.opticalZoomFactor : self.minZoomFactor;
    if (fabsf(z - roundf(z)) < 0.05f) {
        return [NSString stringWithFormat:@"%.0fx", z];
    }
    return [NSString stringWithFormat:@"%.1fx", z];
}

- (NSString *)displayName {
    switch (self.lensKind) {
        case CMCameraLensKindUltraWide:
            return self.focalLengthMM > 0
                ? [NSString stringWithFormat:@"超广角 %@ (%umm)", [self formattedZoomBadge], (unsigned)self.focalLengthMM]
                : [NSString stringWithFormat:@"超广角 %@", [self formattedZoomBadge]];
        case CMCameraLensKindWideMain:
            return self.focalLengthMM > 0
                ? [NSString stringWithFormat:@"广角主摄 %@ (%umm)", [self formattedZoomBadge], (unsigned)self.focalLengthMM]
                : [NSString stringWithFormat:@"广角主摄 %@", [self formattedZoomBadge]];
        case CMCameraLensKindTelephoto:
            return self.focalLengthMM > 0
                ? [NSString stringWithFormat:@"长焦 %@ (%umm)", [self formattedZoomBadge], (unsigned)self.focalLengthMM]
                : [NSString stringWithFormat:@"长焦 %@", [self formattedZoomBadge]];
        case CMCameraLensKindFront:
            return self.focalLengthMM > 0
                ? [NSString stringWithFormat:@"前置 (%umm)", (unsigned)self.focalLengthMM]
                : @"前置摄像头";
        case CMCameraLensKindAuto:
            return @"自动镜头";
        default:
            return self.cameraId ?: @"镜头";
    }
}

- (NSString *)displayLabel {
    if (self.isFront) return @"前置";
    if (self.isAutoLens) return @"AUTO";
    if (self.focalLengthMM > 0) {
        return [NSString stringWithFormat:@"%umm", (unsigned)self.focalLengthMM];
    }
    if (self.opticalZoomFactor > 0.0f) {
        return [self formattedZoomBadge];
    }
    return self.cameraId ?: @"--";
}

@end

@implementation CMCameraState

- (instancetype)init {
    self = [super init];
    if (self) {
        _supportedVideoCodecs = @[];
        _activeVideoCodec = CMRemoteVideoCodecUnspecified;
        _availableLenses = @[];
        _availableLUTs = @[];
        _availableApertures = @[];
        _availableStabilizationLevels = @[];
        _availableSettingsPresets = @[];
        _availableAutoExposurePreferences = @[];
        _protocolFrameRates = @[];
        _fpsNum = 30;
        _fpsDen = 1;
        _fpsMinNum = 24;
        _fpsMaxNum = 60;
        _shutterMinDen = 24;
        _shutterMaxDen = 8000;
        NSInteger savedShutterMode = [[NSUserDefaults standardUserDefaults] integerForKey:kShutterDisplayModeDefaultsKey];
        _shutterDisplayMode = (savedShutterMode == CMShutterDisplayModeAngle) ? CMShutterDisplayModeAngle : CMShutterDisplayModeSpeed;
        _shutterIsAngle = (_shutterDisplayMode == CMShutterDisplayModeAngle);
        // Ranges are only valid once reported by the camera (properties 25/26/27/30/34).
        // Never expose hard-coded fallback ranges to the UI or protocol validation.
        _isoMin = 0;
        _isoMax = 0;
        _wbMin = 0;
        _wbMax = 0;
        _tintMin = 0;
        _tintMax = 0;
        _evMin = 0.0f;
        _evMax = 0.0f;
        _focusMin = 0.0f;
        _focusMax = 0.0f;
        _zoomFactor = 1.0f;
        _batteryPercentage = -1.0f;
    }
    return self;
}

- (NSString *)videoCodecText {
    return CMRemoteVideoCodecDisplayText(self.activeVideoCodec);
}

- (NSInteger)decodeBackendValue {
    return CMDecodeBackendValueForRemoteVideoCodec(self.activeVideoCodec);
}

#if __has_include(<UIKit/UIKit.h>)
- (CMDecodeBackend)decodeBackend {
    return (CMDecodeBackend)self.decodeBackendValue;
}
#endif

- (NSString *)decoderName {
    return CMDecoderNameForRemoteVideoCodec(self.activeVideoCodec);
}

- (BOOL)videoDecoderSoftware {
    return self.decodeBackendValue == 2;
}

- (BOOL)videoDecoderHardwareAccelerated {
    return self.decodeBackendValue == 1;
}

- (NSArray<NSString *> *)supportedVideoCodecNames {
    NSMutableArray<NSString *> *out = [NSMutableArray arrayWithCapacity:self.supportedVideoCodecs.count];
    for (NSNumber *n in self.supportedVideoCodecs) {
        [out addObject:CMRemoteVideoCodecDisplayText((CMRemoteVideoCodec)n.integerValue)];
    }
    return [out copy];
}

- (BOOL)hasIsoRange {
    return self.isoMin > 0 && self.isoMax >= self.isoMin;
}

- (BOOL)hasWBRange {
    return self.wbMin > 0 && self.wbMax >= self.wbMin;
}

- (BOOL)hasTintRange {
    return self.tintMax > self.tintMin || self.tintMin != 0 || self.tintMax != 0;
}

- (BOOL)hasEVRange {
    return self.evMax > self.evMin || self.evMin != 0.0f || self.evMax != 0.0f;
}

- (BOOL)hasFocusRange {
    return self.focusMax > self.focusMin || self.focusMin != 0.0f || self.focusMax != 0.0f;
}

- (double)frameRate {
    if (self.fpsDen == 0) return 30.0;
    return (double)self.fpsNum / (double)self.fpsDen;
}

- (void)setShutterDisplayMode:(CMShutterDisplayMode)shutterDisplayMode {
    _shutterDisplayMode = shutterDisplayMode;
    _shutterIsAngle = (shutterDisplayMode == CMShutterDisplayModeAngle);
    [[NSUserDefaults standardUserDefaults] setInteger:shutterDisplayMode forKey:kShutterDisplayModeDefaultsKey];
}

- (uint32_t)shutterSpeedDenominatorForAngle:(float)angleDegrees {
    double fps = MAX(self.frameRate, 1.0);
    double ang = MAX(1.0, MIN(360.0, (double)angleDegrees));
    // Exposure = angle / (360 * actualShootingFPS) => den = 360 * fps / angle
    uint32_t den = (uint32_t)llround((360.0 * fps) / ang);
    uint32_t minD = self.shutterMinDen > 0 ? self.shutterMinDen : (uint32_t)llround(fps);
    uint32_t maxD = self.shutterMaxDen > 0 ? self.shutterMaxDen : 8000;
    if (minD > maxD) { uint32_t t = minD; minD = maxD; maxD = t; }
    return MAX(minD, MIN(maxD, den));
}

- (float)shutterAngleForSpeedDenominator:(uint32_t)den {
    if (den == 0) return 180.0f;
    double fps = MAX(self.frameRate, 1.0);
    double ang = (360.0 * fps) / (double)den;
    return (float)MAX(1.0, MIN(360.0, ang));
}

- (NSArray<NSNumber *> *)availableShutterSpeedDens {
    static const uint32_t kStdDens[] = {24, 25, 30, 48, 50, 60, 96, 100, 120, 180, 200, 240, 250, 500, 1000, 2000, 4000, 8000};
    double fps = MAX(self.frameRate, 1.0);
    uint32_t lo = self.shutterMaxDen > 0 ? MIN(self.shutterMinDen ?: (uint32_t)llround(fps), self.shutterMaxDen) : (uint32_t)llround(fps);
    uint32_t hi = self.shutterMaxDen > 0 ? MAX(self.shutterMinDen ?: 8000, self.shutterMaxDen) : 8000;
    lo = MAX(lo, (uint32_t)floor(fps));
    NSMutableArray<NSNumber *> *res = [NSMutableArray array];
    size_t n = sizeof(kStdDens) / sizeof(kStdDens[0]);
    for (size_t i = 0; i < n; i++) {
        if (kStdDens[i] >= lo && kStdDens[i] <= hi) {
            [res addObject:@(kStdDens[i])];
        }
    }
    return res;
}

- (NSArray<NSNumber *> *)availableShutterAngles {
        static const float kStdAngles[] = {11.25f, 22.5f, 45.0f, 90.0f, 120.0f, 144.0f, 172.8f, 180.0f, 270.0f, 360.0f};
    double fps = MAX(self.frameRate, 1.0);
    uint32_t maxD = self.shutterMaxDen > 0 ? MAX(self.shutterMinDen ?: 8000, self.shutterMaxDen) : 8000;
    NSMutableArray<NSNumber *> *res = [NSMutableArray array];
    size_t n = sizeof(kStdAngles) / sizeof(kStdAngles[0]);
    for (size_t i = 0; i < n; i++) {
        double neededDen = (360.0 * fps) / (double)kStdAngles[i];
        if (neededDen <= (double)maxD + 1.0 && kStdAngles[i] <= 360.0f) {
            [res addObject:@(kStdAngles[i])];
        }
    }
    return res;
}

- (NSArray<CMShootingFrameRateOption *> *)availableShootingFrameRates {
    if (self.protocolFrameRates.count > 0) {
        return self.protocolFrameRates;
    }
    static const struct { uint32_t num; uint32_t den; } kStdRates[] = {
        {24000, 1001}, {24, 1}, {25, 1}, {30000, 1001}, {30, 1}, {50, 1}, {60000, 1001}, {60, 1}
    };
    double lo = (self.fpsMinNum > 0) ? (double)self.fpsMinNum : 23.0;
    double hi = (self.fpsMaxNum > 0) ? (double)self.fpsMaxNum : 60.0;
    NSMutableArray<CMShootingFrameRateOption *> *out = [NSMutableArray array];
    size_t n = sizeof(kStdRates) / sizeof(kStdRates[0]);
    for (size_t i = 0; i < n; i++) {
        double v = (double)kStdRates[i].num / (double)kStdRates[i].den;
        if (v >= lo - 0.1 && v <= hi + 0.1) {
            [out addObject:[[CMShootingFrameRateOption alloc] initWithNum:kStdRates[i].num den:kStdRates[i].den]];
        }
    }
    return out;
}

- (NSString *)formattedShootingFrameRate {
    CMShootingFrameRateOption *opt = [[CMShootingFrameRateOption alloc] initWithNum:(self.fpsNum ?: 30) den:(self.fpsDen ?: 1)];
    return opt.displayLabel;
}

- (NSInteger)batteryPercentInt {
    if (self.batteryPercentage < 0.0f) return -1;
    if (self.batteryPercentage <= 1.0f) {
        return (NSInteger)llroundf(self.batteryPercentage * 100.0f);
    }
    return (NSInteger)llroundf(self.batteryPercentage);
}

- (BOOL)cameraLutEnabled {
    return (self.selectedLUT.length > 0 && (self.isDisplayLUT || self.isRecordLUT));
}

- (nullable NSString *)cameraLutName {
    return self.cameraLutEnabled ? self.selectedLUT : nil;
}

- (nullable CMCameraLens *)activeLens {
    if (self.activeCameraId.length == 0) return self.availableLenses.firstObject;
    for (CMCameraLens *lens in self.availableLenses) {
        if ([lens.cameraId isEqualToString:self.activeCameraId]) {
            return lens;
        }
    }
    return nil;
}

- (BOOL)isFrontCameraActive {
    CMCameraLens *active = self.activeLens;
    if (active) return active.isFront;
    NSString *lower = self.activeCameraId.lowercaseString;
    return ([lower containsString:@"front"] || [lower containsString:@"selfie"]);
}

- (BOOL)hasFrontCamera {
    for (CMCameraLens *lens in self.availableLenses) {
        if (lens.isFront && !lens.isDisabled && !lens.isUnavailable) return YES;
    }
    return NO;
}

- (BOOL)hasRearCamera {
    for (CMCameraLens *lens in self.availableLenses) {
        if (!lens.isFront && !lens.isAutoLens && !lens.isDisabled && !lens.isUnavailable) return YES;
    }
    return NO;
}

- (float)globalZoomForProtocolZoom:(float)protocolZoom {
    CMCameraLens *active = self.activeLens;
    if (!active) return protocolZoom;
    return [active globalZoomForProtocolZoom:protocolZoom];
}

- (float)protocolZoomForGlobalZoom:(float)globalZoom {
    CMCameraLens *active = self.activeLens;
    if (!active) return globalZoom;
    return [active protocolZoomForGlobalZoom:globalZoom];
}

- (float)globalZoomFactor {
    float raw = self.zoomFactor;
    if (!(raw > 0.0f)) raw = 1.0f;
    float g = [self globalZoomForProtocolZoom:raw];
    return (g > 0.0f) ? g : raw;
}

- (float)currentZoomMin {
    CMCameraLens *active = self.activeLens;
    if (active && active.isFront) {
        return active.globalMinZoomFactor;
    }
    // Prefer the camera's LensAuto global lower bound when advertised (e.g. Xiaomi 0.6x),
    // otherwise expose the widest rear physical lens global lower bound (e.g. iPhone 0.5x).
    for (CMCameraLens *lens in self.availableLenses) {
        if (lens.isAutoLens && !lens.isFront && !lens.isDisabled && !lens.isUnavailable) {
            float gmin = lens.globalMinZoomFactor;
            if (gmin > 0.0f) return gmin;
        }
    }
    float rearMin = 0.0f;
    for (CMCameraLens *lens in self.availableLenses) {
        if (!lens.isFront && !lens.isAutoLens && !lens.isDisabled && !lens.isUnavailable) {
            float m = lens.globalMinZoomFactor;
            if (m > 0.0f && (rearMin <= 0.0f || m < rearMin)) {
                rearMin = m;
            }
        }
    }
    if (rearMin > 0.0f) return rearMin;
    return active ? active.globalMinZoomFactor : 1.0f;
}

- (float)currentZoomMax {
    CMCameraLens *active = self.activeLens;
    if (active && active.isFront) {
        return active.globalMaxZoomFactor;
    }
    for (CMCameraLens *lens in self.availableLenses) {
        if (lens.isAutoLens && !lens.isFront && !lens.isDisabled && !lens.isUnavailable) {
            float gmax = lens.globalMaxZoomFactor;
            if (gmax > 0.0f) return gmax;
        }
    }
    float rearMax = 0.0f;
    for (CMCameraLens *lens in self.availableLenses) {
        if (!lens.isFront && !lens.isAutoLens && !lens.isDisabled && !lens.isUnavailable) {
            if (lens.globalMaxZoomFactor > rearMax) {
                rearMax = lens.globalMaxZoomFactor;
            }
        }
    }
    if (rearMax > 0.0f) return rearMax;
    return active ? active.globalMaxZoomFactor : 1.0f;
}

- (NSArray<NSNumber *> *)rearOpticalZoomStops {
    NSMutableArray<NSNumber *> *stops = [NSMutableArray array];
    for (CMCameraLens *lens in self.availableLenses) {
        if (lens.isFront || lens.isAutoLens || lens.isDisabled || lens.isUnavailable) continue;
        float z = (lens.opticalZoomFactor > 0.0f) ? lens.opticalZoomFactor : lens.minZoomFactor;
        if (z <= 0.0f) continue;
        BOOL exists = NO;
        for (NSNumber *n in stops) {
            if (fabsf(n.floatValue - z) < 0.05f) { exists = YES; break; }
        }
        if (!exists) [stops addObject:@(z)];
    }
    [stops sortUsingSelector:@selector(compare:)];
    return stops;
}

- (void)applyDecodedProperty:(const cm_pb_property_t *)prop {
    if (!prop) return;
    // CLOUD_STATE (21) may arrive as an empty property (no value field); presence itself is the signal.
    if (!prop->has_value && prop->id != CM_PB_PROP_CLOUD_STATE) return;

    switch (prop->id) {
        case CM_PB_PROP_BATTERY:
            self.batteryPercentage = prop->battery_percentage;
            break;

        case CM_PB_PROP_ACTIVE_STORAGE:
            if (prop->storage_name[0]) {
                self.storageName = [NSString stringWithUTF8String:prop->storage_name];
            }
            self.storageTotalBytes = prop->storage_total_bytes;
            self.storageFreeBytes = prop->storage_free_bytes;
            self.storageRuntimeSeconds = prop->storage_runtime_secs;
            break;

        case CM_PB_PROP_ACTIVE_CAM:
            if (prop->active_cam_id[0]) {
                self.activeCameraId = [NSString stringWithUTF8String:prop->active_cam_id];
            }
            self.activeCameraAuto = prop->active_cam_is_auto;
            break;

        case CM_PB_PROP_CAM_FRAMERATE:
            if (prop->playback_fps.num > 0) {
                self.fpsNum = prop->playback_fps.num;
                self.fpsDen = prop->playback_fps.den ? prop->playback_fps.den : 1;
            }
            break;

        case CM_PB_PROP_CAM_SHUTTER:
            self.shutterAuto = (prop->shutter_metering == CM_PB_METERING_AUTO);
            if (prop->has_shutter_speed && prop->shutter_speed.den > 0) {
                self.shutterSpeedDen = prop->shutter_speed.den;
            }
            if (prop->has_shutter_angle && prop->shutter_angle > 0.0f) {
                self.shutterAngle = prop->shutter_angle;
            } else if (prop->has_shutter_speed && prop->shutter_speed.den > 0) {
                self.shutterAngle = [self shutterAngleForSpeedDenominator:prop->shutter_speed.den];
            }
            if (!prop->has_shutter_speed && prop->has_shutter_angle && prop->shutter_angle > 0.0f) {
                self.shutterSpeedDen = [self shutterSpeedDenominatorForAngle:prop->shutter_angle];
            }
            break;

        case CM_PB_PROP_CAM_SENSIBILITY:
            self.isoAuto = (prop->iso_metering == CM_PB_METERING_AUTO);
            if (prop->iso > 0) self.iso = prop->iso;
            break;

        case CM_PB_PROP_CAM_EXPOSURE_COMP:
            self.exposureCompStops = prop->exposure_comp_stops;
            self.exposureBiasEnabled = prop->ev_bias_enabled;
            break;

        case CM_PB_PROP_CAM_WHITE_BALANCE:
            self.whiteBalanceAuto = (prop->wb_metering == CM_PB_METERING_AUTO);
            if (prop->white_balance_kelvin > 0) self.whiteBalanceKelvin = prop->white_balance_kelvin;
            break;

        case CM_PB_PROP_CAM_TINT:
            self.tintAuto = (prop->tint_metering == CM_PB_METERING_AUTO);
            self.tint = prop->tint;
            break;

        case CM_PB_PROP_CAM_FOCUS:
            self.focusAuto = prop->focus_is_auto;
            self.focusLocked = prop->focus_is_locked;
            if (!prop->focus_is_locked) self.aeAfLocked = NO;
            if (prop->has_focus_value) self.focusValue = prop->focus_value;
            break;

        case CM_PB_PROP_CAM_ZOOM:
            if (prop->zoom_factor > 0.0f) self.zoomFactor = prop->zoom_factor;
            break;

        case CM_PB_PROP_CAM_ORIENTATION:
            self.orientation = prop->orientation;
            self.isVerticalVideo = prop->is_vertical_video;
            break;

        case CM_PB_PROP_CAM_FOCUS_MARKERS:
            self.focusMarkerPos = prop->focus_marker_pos;
            self.focusMarkerState = prop->focus_marker_state;
            break;

        case CM_PB_PROP_STATE:
            self.cameraStateCode = prop->camera_state_code;
            break;

        case CM_PB_PROP_CLOUD_STATE:
            self.cloudStateRawPresent = YES;
            break;

        case CM_PB_PROP_CAM_STABILIZATION:
            self.stabilizationLevel = prop->stabilization_level;
            break;

        case CM_PB_PROP_RECORDING_STATE: {
            BOOL wasRecording = self.isRecording;
            self.isRecording = prop->is_recording;
            self.isWritingToStorage = prop->is_writing_to_storage;
            self.isRecordingPaused = prop->is_recording_paused;
            if (prop->has_system_timecode) {
                self.recordingStartSystemSeconds = prop->system_timecode.seconds;
                self.recordingStartFrameCount = prop->system_timecode.frame_count;
            }
            if (prop->has_recorded_duration) {
                self.lastRecordedDurationSeconds = prop->recorded_duration.seconds;
                self.lastRecordedDurationFrames = prop->recorded_duration.frame_count;
            }
            if (prop->is_recording && !wasRecording) {
                self.localRecordStartedMonotonic = CACurrentMediaTime();
            } else if (!prop->is_recording) {
                self.localRecordStartedMonotonic = 0;
            }
            break;
        }

        case CM_PB_PROP_RECORDING_FORMAT:
            if (prop->width > 0) self.videoWidth = prop->width;
            if (prop->height > 0) self.videoHeight = prop->height;
            self.colorSpace = prop->color_space;
            self.isOpenGate = prop->is_open_gate;
            break;

        case CM_PB_PROP_AVAILABLE_CAMS: {
            self.supportsAutoLensSwitching = prop->available_cams_auto_supported;
            NSMutableArray<CMCameraLens *> *lenses = [NSMutableArray arrayWithCapacity:prop->camera_count];
            for (size_t i = 0; i < prop->camera_count; i++) {
                const cm_pb_camera_info_t *c = &prop->cameras[i];
                if (c->is_disabled || c->is_unavailable || c->id[0] == '\0') continue;
                CMCameraLens *info = [[CMCameraLens alloc] init];
                info.cameraId = [NSString stringWithUTF8String:c->id];
                info.lensType = c->lens_type;
                info.focalLengthMM = c->focal_length_mm;
                info.opticalZoomFactor = c->optical_zoom_factor;
                info.maxAperture = c->max_aperture;
                info.zoomMin = c->zoom_min;
                info.zoomMax = c->zoom_max;
                info.isDisabled = c->is_disabled;
                info.isUnavailable = c->is_unavailable;
                [lenses addObject:info];
            }
            // Stable order: Rear physical lenses (widest -> longest), then Front lenses, then Auto.
            [lenses sortUsingComparator:^NSComparisonResult(CMCameraLens *a, CMCameraLens *b) {
                int rankA = a.isAutoLens ? 2 : (a.isFront ? 1 : 0);
                int rankB = b.isAutoLens ? 2 : (b.isFront ? 1 : 0);
                if (rankA != rankB) return (rankA < rankB) ? NSOrderedAscending : NSOrderedDescending;
                float za = (a.opticalZoomFactor > 0.0f) ? a.opticalZoomFactor : a.minZoomFactor;
                float zb = (b.opticalZoomFactor > 0.0f) ? b.opticalZoomFactor : b.minZoomFactor;
                if (fabsf(za - zb) > 0.01f) return (za < zb) ? NSOrderedAscending : NSOrderedDescending;
                return [a.cameraId compare:b.cameraId];
            }];
            self.availableLenses = lenses;
            break;
        }

        case CM_PB_PROP_AUDIO_SOURCE:
            if (prop->audio_source_name[0]) {
                self.audioSourceName = [NSString stringWithUTF8String:prop->audio_source_name];
            }
            self.audioChannels = prop->audio_num_channels;
            break;

        case CM_PB_PROP_CAM_WHITE_BALANCE_RANGE:
            if (prop->wb_min > 0 && prop->wb_max >= prop->wb_min) {
                self.wbMin = prop->wb_min;
                self.wbMax = prop->wb_max;
            }
            break;

        case CM_PB_PROP_CAM_TINT_RANGE:
            if (prop->tint_max >= prop->tint_min) {
                self.tintMin = prop->tint_min;
                self.tintMax = prop->tint_max;
            }
            break;

        case CM_PB_PROP_CAM_SENSIBILITY_RANGE:
            if (prop->iso_min > 0 && prop->iso_max >= prop->iso_min) {
                self.isoMin = prop->iso_min;
                self.isoMax = prop->iso_max;
            }
            break;

        case CM_PB_PROP_CAM_FRAME_RATE_RANGE:
            if (prop->fps_min.num > 0) self.fpsMinNum = prop->fps_min.num / (prop->fps_min.den ?: 1);
            if (prop->fps_max.num > 0) self.fpsMaxNum = prop->fps_max.num / (prop->fps_max.den ?: 1);
            if (prop->fps_value_count > 0) {
                NSMutableArray<CMShootingFrameRateOption *> *list = [NSMutableArray arrayWithCapacity:prop->fps_value_count];
                for (size_t i = 0; i < prop->fps_value_count; i++) {
                    if (prop->fps_values[i].num > 0) {
                        [list addObject:[[CMShootingFrameRateOption alloc] initWithNum:prop->fps_values[i].num
                                                                                   den:(prop->fps_values[i].den ?: 1)]];
                    }
                }
                self.protocolFrameRates = list;
            }
            break;

        case CM_PB_PROP_CAM_SHUTTER_RANGE:
            if (prop->shutter_min.den > 0) self.shutterMinDen = prop->shutter_min.den;
            if (prop->shutter_max.den > 0) self.shutterMaxDen = prop->shutter_max.den;
            break;

        case CM_PB_PROP_CAM_EXPOSURE_COMP_RANGE:
            if (prop->ev_max >= prop->ev_min) {
                self.evMin = prop->ev_min;
                self.evMax = prop->ev_max;
            }
            break;

        case CM_PB_PROP_CAM_APERTURE:
            if (prop->aperture > 0.0f) self.aperture = prop->aperture;
            break;

        case CM_PB_PROP_CAM_APERTURE_VALUES: {
            if (prop->aperture_lens_name[0]) {
                self.apertureLensName = [NSString stringWithUTF8String:prop->aperture_lens_name];
            }
            NSMutableArray<NSNumber *> *vals = [NSMutableArray arrayWithCapacity:prop->aperture_value_count];
            for (size_t i = 0; i < prop->aperture_value_count; i++) {
                [vals addObject:@(prop->aperture_values[i])];
            }
            self.availableApertures = vals;
            break;
        }

        case CM_PB_PROP_CAM_STABILIZATION_VALUES: {
            if (prop->stabilization_lens_name[0]) {
                self.stabilizationLensName = [NSString stringWithUTF8String:prop->stabilization_lens_name];
            }
            NSMutableArray<NSNumber *> *levels = [NSMutableArray arrayWithCapacity:prop->stabilization_value_count];
            for (size_t i = 0; i < prop->stabilization_value_count; i++) {
                [levels addObject:@(prop->stabilization_values[i])];
            }
            self.availableStabilizationLevels = levels;
            break;
        }

        case CM_PB_PROP_AVAILABLE_SETTINGS_PRESETS: {
            NSMutableArray<NSString *> *presets = [NSMutableArray arrayWithCapacity:prop->available_settings_preset_count];
            for (size_t i = 0; i < prop->available_settings_preset_count; i++) {
                if (prop->available_settings_presets[i][0]) {
                    [presets addObject:[NSString stringWithUTF8String:prop->available_settings_presets[i]]];
                }
            }
            self.availableSettingsPresets = presets;
            break;
        }

        case CM_PB_PROP_SETTINGS_PRESET:
            if (prop->has_settings_preset && prop->settings_preset[0]) {
                self.settingsPreset = [NSString stringWithUTF8String:prop->settings_preset];
            } else {
                self.settingsPreset = nil;
            }
            break;

        case CM_PB_PROP_CAM_ZOOM_TRANSITION:
            self.zoomTransition = prop->zoom_transition;
            break;

        case CM_PB_PROP_AVAILABLE_AUTO_EXPOSURE_PREFERENCES: {
            NSMutableArray<NSNumber *> *prefs = [NSMutableArray arrayWithCapacity:prop->auto_exposure_preference_count];
            for (size_t i = 0; i < prop->auto_exposure_preference_count; i++) {
                [prefs addObject:@(prop->auto_exposure_preferences[i])];
            }
            self.availableAutoExposurePreferences = prefs;
            break;
        }

        case CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE:
            self.autoExposurePreference = prop->auto_exposure_preference;
            break;

        case CM_PB_PROP_CONTINUOUS_RECORDING:
            self.continuousRecordingUnsupported = NO;
            break;

        case CM_PB_PROP_FLICKER_FREE_SHUTTER:
            self.flickerFreeShutterUnsupported = NO;
            break;

        case CM_PB_PROP_CAM_FOCUS_RANGE:
            if (prop->focus_max >= prop->focus_min) {
                self.focusMin = prop->focus_min;
                self.focusMax = prop->focus_max;
            }
            break;

        case CM_PB_PROP_CAM_LIGHT:
            self.lightEnabled = prop->light_enabled;
            self.lightValue = prop->light_value;
            break;

        case CM_PB_PROP_AVAILABLE_LUTS: {
            NSMutableArray<NSString *> *luts = [NSMutableArray arrayWithCapacity:prop->available_lut_count];
            for (size_t i = 0; i < prop->available_lut_count; i++) {
                if (prop->available_luts[i][0]) {
                    [luts addObject:[NSString stringWithUTF8String:prop->available_luts[i]]];
                }
            }
            self.availableLUTs = luts;
            break;
        }

        case CM_PB_PROP_LUT:
            if (prop->selected_lut[0]) {
                self.selectedLUT = [NSString stringWithUTF8String:prop->selected_lut];
            } else {
                self.selectedLUT = nil;
            }
            self.isDisplayLUT = prop->is_display_lut;
            self.isRecordLUT = prop->is_record_lut;
            break;

        default:
            break;
    }
}

- (NSString *)formattedTimecode {
    double fps = MAX(self.frameRate, 1.0);
    uint32_t fpsInt = (uint32_t)llround(fps);
    if (fpsInt == 0) fpsInt = 30;

    if (self.isRecording) {
        double elapsed = 0.0;
        NSTimeInterval nowUnix = [[NSDate date] timeIntervalSince1970];
        if (self.recordingStartSystemSeconds > 1000000000 &&
            nowUnix >= (double)self.recordingStartSystemSeconds &&
            (nowUnix - (double)self.recordingStartSystemSeconds) < 86400.0) {
            elapsed = nowUnix - (double)self.recordingStartSystemSeconds;
        } else if (self.localRecordStartedMonotonic > 0.0) {
            elapsed = MAX(0.0, CACurrentMediaTime() - self.localRecordStartedMonotonic);
        }
        uint64_t totalFrames = (uint64_t)(elapsed * fps);
        uint32_t ff = (uint32_t)(totalFrames % fpsInt);
        uint64_t totalSecs = totalFrames / fpsInt;
        uint32_t ss = (uint32_t)(totalSecs % 60);
        uint32_t mm = (uint32_t)((totalSecs / 60) % 60);
        uint32_t hh = (uint32_t)((totalSecs / 3600) % 24);
        return [NSString stringWithFormat:@"%02u:%02u:%02u:%02u", hh, mm, ss, ff];
    }

    uint32_t secs = self.lastRecordedDurationSeconds;
    uint32_t ff = self.lastRecordedDurationFrames % fpsInt;
    uint32_t ss = secs % 60;
    uint32_t mm = (secs / 60) % 60;
    uint32_t hh = (secs / 3600) % 24;
    return [NSString stringWithFormat:@"%02u:%02u:%02u:%02u", hh, mm, ss, ff];
}

- (NSString *)formattedShutter {
    if (self.shutterDisplayMode == CMShutterDisplayModeAngle) {
        float ang = (self.shutterAngle > 0.0f) ? self.shutterAngle : [self shutterAngleForSpeedDenominator:self.shutterSpeedDen];
        NSString *val = (fabsf(ang - roundf(ang)) < 0.05f)
            ? [NSString stringWithFormat:@"%.0f°", ang]
            : [NSString stringWithFormat:@"%.1f°", ang];
        return self.shutterAuto ? [NSString stringWithFormat:@"A %@", val] : val;
    }
    uint32_t den = self.shutterSpeedDen > 0 ? self.shutterSpeedDen : [self shutterSpeedDenominatorForAngle:self.shutterAngle];
    if (den > 0) {
        return self.shutterAuto
            ? [NSString stringWithFormat:@"A 1/%u", (unsigned)den]
            : [NSString stringWithFormat:@"1/%u", (unsigned)den];
    }
    return self.shutterAuto ? @"AUTO" : @"--";
}

- (NSString *)formattedRemainingStorage {
    if (self.storageRuntimeSeconds == 0) return @"--";
    uint64_t mins = self.storageRuntimeSeconds / 60;
    uint64_t hours = mins / 60;
    uint64_t remMins = mins % 60;
    if (hours > 0) {
        return [NSString stringWithFormat:@"%lluh %02llum", hours, remMins];
    }
    return [NSString stringWithFormat:@"%llum", remMins];
}

@end
