//
//  CMCameraState.m
//  CineMonitor - Protocol Layer
//

#import "CMCameraState.h"
#import <QuartzCore/QuartzCore.h>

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

- (float)minZoomFactor {
    if (self.zoomMin > 0.0f) return self.zoomMin;
    return (self.opticalZoomFactor > 0.0f) ? self.opticalZoomFactor : 1.0f;
}

- (float)maxZoomFactor {
    if (self.zoomMax >= self.minZoomFactor && self.zoomMax > 0.0f) return self.zoomMax;
    return self.minZoomFactor;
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
        _availableLenses = @[];
        _availableLUTs = @[];
        _fpsNum = 30;
        _fpsDen = 1;
        _isoMin = 32;
        _isoMax = 6400;
        _wbMin = 2500;
        _wbMax = 10000;
        _tintMin = -50;
        _tintMax = 50;
        _evMin = -2.0f;
        _evMax = 2.0f;
        _focusMin = 0.0f;
        _focusMax = 1.0f;
        _zoomFactor = 1.0f;
        _batteryPercentage = -1.0f;
    }
    return self;
}

- (double)frameRate {
    if (self.fpsDen == 0) return 30.0;
    return (double)self.fpsNum / (double)self.fpsDen;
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

- (float)currentZoomMin {
    CMCameraLens *active = self.activeLens;
    if (active && active.isFront) {
        return active.minZoomFactor;
    }
    // For rear camera, expose the full rear physical range (e.g. 0.5x..15x on iPhone 13)
    // so dragging below 1.0x seamlessly hands off to the rear ultra-wide lens.
    float rearMin = 0.0f;
    for (CMCameraLens *lens in self.availableLenses) {
        if (!lens.isFront && !lens.isAutoLens && !lens.isDisabled && !lens.isUnavailable) {
            float m = lens.minZoomFactor;
            if (m > 0.0f && (rearMin <= 0.0f || m < rearMin)) {
                rearMin = m;
            }
        }
    }
    if (rearMin > 0.0f) return rearMin;
    return active ? active.minZoomFactor : 1.0f;
}

- (float)currentZoomMax {
    CMCameraLens *active = self.activeLens;
    if (active && active.isFront) {
        return active.maxZoomFactor;
    }
    float rearMax = 0.0f;
    for (CMCameraLens *lens in self.availableLenses) {
        if (!lens.isFront && !lens.isAutoLens && !lens.isDisabled && !lens.isUnavailable) {
            if (lens.maxZoomFactor > rearMax) {
                rearMax = lens.maxZoomFactor;
            }
        }
    }
    if (rearMax > 0.0f) return rearMax;
    return active ? active.maxZoomFactor : 1.0f;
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
    if (!prop || !prop->has_value) return;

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
            if (prop->has_shutter_angle && prop->shutter_angle > 0.0f) {
                self.shutterIsAngle = YES;
                self.shutterAngle = prop->shutter_angle;
            }
            if (prop->has_shutter_speed && prop->shutter_speed.den > 0) {
                self.shutterIsAngle = NO;
                self.shutterSpeedDen = prop->shutter_speed.den;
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
            if (prop->fps_min.num > 0) self.fpsMinNum = prop->fps_min.num;
            if (prop->fps_max.num > 0) self.fpsMaxNum = prop->fps_max.num;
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
    if (self.shutterAuto) return @"AUTO";
    if (self.shutterIsAngle && self.shutterAngle > 0.0f) {
        return [NSString stringWithFormat:@"%.0f°", self.shutterAngle];
    }
    if (self.shutterSpeedDen > 0) {
        return [NSString stringWithFormat:@"1/%u", (unsigned)self.shutterSpeedDen];
    }
    return @"--";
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
