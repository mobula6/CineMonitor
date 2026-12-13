//
//  CMZoomController.m
//  CineMonitor - Protocol Layer
//

#import "CMZoomController.h"
#import <QuartzCore/QuartzCore.h>

static const NSTimeInterval kZoomThrottleIntervalSec = 0.036; // ~28Hz smooth continuous camera zoom
static const NSTimeInterval kLensSettleDelaySec      = 0.160; // Fast hardware AVCaptureDevice settle after ACTIVE_CAM ACK
static const NSTimeInterval kLensRetryDelaySec       = 0.120; // Silent retry delay if first post-switch zoom hits transient code=2
static const NSTimeInterval kLensSwitchTimeoutSec    = 0.650; // Safety watchdog if response drops
static const NSTimeInterval kPostReleaseCalibrateSec = 0.280; // Lightweight readback after drag ends
static const float kDownwardSwitchHysteresis         = 0.03f; // e.g. 1.0x -> <0.97x switches down to UltraWide

@interface CMZoomController ()
@property (nonatomic, weak) CMCameraState *cameraState;
@property (nonatomic, strong) dispatch_queue_t stateQueue;

@property (nonatomic, assign, readwrite) CMZoomMachineState machineState;
@property (nonatomic, assign, readwrite) BOOL isInteracting;
@property (nonatomic, assign, readwrite) BOOL isLensLocked;
@property (nonatomic, assign, readwrite) float userTargetGlobalZoom;

@property (nonatomic, copy, nullable) NSString *lastRearCameraId;
@property (nonatomic, copy, nullable) NSString *switchingToCameraId;
@property (nonatomic, assign) BOOL hasPendingTargetZoom;
@property (nonatomic, assign) float pendingTargetGlobalZoom;

@property (nonatomic, assign) NSTimeInterval lastZoomSentMonotonic;
@property (nonatomic, assign) NSTimeInterval lastLensSwitchFinishedMonotonic;
@property (nonatomic, assign) float lastZoomSentValue;
@property (nonatomic, assign) int postSwitchRetryCount;
@property (nonatomic, assign) uint64_t switchSeq;
@property (nonatomic, assign) uint64_t throttleSeq;
@property (nonatomic, assign) uint64_t calibrateSeq;
@end

@implementation CMZoomController

- (instancetype)initWithCameraState:(CMCameraState *)cameraState stateQueue:(dispatch_queue_t)stateQueue {
    self = [super init];
    if (self) {
        _cameraState = cameraState;
        _stateQueue = stateQueue;
        _machineState = CMZoomMachineStateIdle;
        _userTargetGlobalZoom = 1.0f;
    }
    return self;
}

#pragma mark - Derived State Properties

- (nullable NSString *)activeCameraId {
    return self.cameraState.activeCameraId;
}

- (BOOL)isFrontCamera {
    return self.cameraState.isFrontCameraActive;
}

- (float)cameraActualGlobalZoom {
    float z = self.cameraState.zoomFactor;
    return (z > 0.0f) ? z : 1.0f;
}

- (float)effectiveMinGlobalZoom {
    CMCameraLens *active = self.cameraState.activeLens;
    if (self.isLensLocked || (active && active.isFront)) {
        return active ? active.minZoomFactor : 1.0f;
    }
    return self.cameraState.currentZoomMin;
}

- (float)effectiveMaxGlobalZoom {
    CMCameraLens *active = self.cameraState.activeLens;
    if (self.isLensLocked || (active && active.isFront)) {
        return active ? active.maxZoomFactor : 1.0f;
    }
    return self.cameraState.currentZoomMax;
}

- (float)lensLocalZoomFactor {
    CMCameraLens *active = self.cameraState.activeLens;
    float base = (active && active.opticalZoomFactor > 0.0f) ? active.opticalZoomFactor : 1.0f;
    float cur = self.isInteracting ? self.userTargetGlobalZoom : self.cameraActualGlobalZoom;
    return MAX(1.0f, cur / base);
}

- (uint32_t)equivalentFocalLengthMm {
    CMCameraLens *active = self.cameraState.activeLens;
    uint32_t baseFl = active ? active.equivalentFocalLengthMm : 0;
    if (baseFl == 0) return 0;
    return (uint32_t)llroundf((float)baseFl * self.lensLocalZoomFactor);
}

#pragma mark - Rear Lens Resolution (100% Dynamic)

- (NSArray<CMCameraLens *> *)rearPhysicalLensesSorted {
    NSMutableArray<CMCameraLens *> *rear = [NSMutableArray array];
    for (CMCameraLens *lens in self.cameraState.availableLenses) {
        if (!lens.isFront && !lens.isAutoLens && !lens.isDisabled && !lens.isUnavailable) {
            [rear addObject:lens];
        }
    }
    [rear sortUsingComparator:^NSComparisonResult(CMCameraLens *a, CMCameraLens *b) {
        float za = (a.opticalZoomFactor > 0.0f) ? a.opticalZoomFactor : a.minZoomFactor;
        float zb = (b.opticalZoomFactor > 0.0f) ? b.opticalZoomFactor : b.minZoomFactor;
        if (fabsf(za - zb) > 0.01f) return (za < zb) ? NSOrderedAscending : NSOrderedDescending;
        return [a.cameraId compare:b.cameraId];
    }];
    return rear;
}

- (nullable CMCameraLens *)lensForCameraId:(NSString *)cameraId {
    if (cameraId.length == 0) return nil;
    for (CMCameraLens *lens in self.cameraState.availableLenses) {
        if ([lens.cameraId isEqualToString:cameraId]) return lens;
    }
    return nil;
}

/// Choose the optimal rear physical lens for `targetGlobalZoom` in bidirectional auto mode.
/// - Switches UP as soon as `targetGlobalZoom >= longerLens.opticalZoomFactor` (e.g. >= 1.00x -> Lens24mm).
/// - Switches DOWN when `targetGlobalZoom < currentLens.opticalZoomFactor - 0.03` (e.g. < 0.97x -> Lens13mm).
- (nullable CMCameraLens *)desiredRearLensForGlobalZoom:(float)targetGlobalZoom {
    NSArray<CMCameraLens *> *rear = [self rearPhysicalLensesSorted];
    if (rear.count == 0) return self.cameraState.activeLens;

    CMCameraLens *current = self.cameraState.activeLens;
    if (self.isLensLocked && current && !current.isFront) {
        return current;
    }

    // Check hysteresis: if we're currently on a rear lens and barely below its optical base
    // (within 0.03x deadband), stay on it to avoid rapid chatter while hovering near 1.0x.
    if (current && !current.isFront && !current.isAutoLens) {
        float curBase = (current.opticalZoomFactor > 0.0f) ? current.opticalZoomFactor : current.minZoomFactor;
        // Find next longer lens if any
        CMCameraLens *nextLonger = nil;
        for (CMCameraLens *cand in rear) {
            float opt = (cand.opticalZoomFactor > 0.0f) ? cand.opticalZoomFactor : cand.minZoomFactor;
            if (opt > curBase + 0.05f) {
                nextLonger = cand;
                break;
            }
        }
        BOOL shouldSwitchUp = (nextLonger != nil && targetGlobalZoom >= ((nextLonger.opticalZoomFactor > 0.0f ? nextLonger.opticalZoomFactor : nextLonger.minZoomFactor) - 0.005f));
        BOOL shouldSwitchDown = (targetGlobalZoom < (curBase - kDownwardSwitchHysteresis));
        if (!shouldSwitchUp && !shouldSwitchDown &&
            targetGlobalZoom >= current.minZoomFactor - 0.005f &&
            targetGlobalZoom <= current.maxZoomFactor + 0.005f) {
            return current;
        }
    }

    // Pick the longest rear physical lens whose optical base <= targetGlobalZoom + 0.005.
    CMCameraLens *best = rear.firstObject;
    for (CMCameraLens *cand in rear) {
        float opt = (cand.opticalZoomFactor > 0.0f) ? cand.opticalZoomFactor : cand.minZoomFactor;
        if (targetGlobalZoom + 0.005f >= opt) {
            best = cand;
        }
    }
    return best;
}

#pragma mark - Public Control Actions

- (void)beginZoomInteraction {
    dispatch_async(self.stateQueue, ^{
        self.isInteracting = YES;
        self.calibrateSeq++; // Cancel any pending post-release calibration
        self.userTargetGlobalZoom = self.cameraActualGlobalZoom;
        [self notifyDelegate];
    });
}

- (void)updateTargetGlobalZoom:(float)globalZoom {
    dispatch_async(self.stateQueue, ^{
        float clamped = MAX(self.effectiveMinGlobalZoom, MIN(self.effectiveMaxGlobalZoom, globalZoom));
        self.userTargetGlobalZoom = clamped;
        self.pendingTargetGlobalZoom = clamped;
        self.hasPendingTargetZoom = YES;
        [self driveStateMachineImmediate:NO];
    });
}

- (void)endZoomInteractionWithFinalGlobalZoom:(float)globalZoom {
    dispatch_async(self.stateQueue, ^{
        float clamped = MAX(self.effectiveMinGlobalZoom, MIN(self.effectiveMaxGlobalZoom, globalZoom));
        self.isInteracting = NO;
        self.userTargetGlobalZoom = clamped;
        self.pendingTargetGlobalZoom = clamped;
        self.hasPendingTargetZoom = YES;
        self.throttleSeq++; // Cancel pending throttle timer; commit immediately
        [self driveStateMachineImmediate:YES];
        [self schedulePostReleaseCalibration];
        [self notifyDelegate];
    });
}

- (void)jumpToGlobalZoom:(float)globalZoom {
    dispatch_async(self.stateQueue, ^{
        if (![self.transport zoomControllerIsConnected:self]) return;
        // Quick stops (0.5x / 1x) are rear-camera optical jumps: unlock single-lens lock
        // so jumping from 0.5x <-> 1x always switches physical lenses cleanly.
        if (!self.isFrontCamera) {
            self.isLensLocked = NO;
        }
        float clamped = MAX(self.effectiveMinGlobalZoom, MIN(self.effectiveMaxGlobalZoom, globalZoom));
        self.userTargetGlobalZoom = clamped;
        self.pendingTargetGlobalZoom = clamped;
        self.hasPendingTargetZoom = YES;
        self.throttleSeq++;
        [self driveStateMachineImmediate:YES];
        [self schedulePostReleaseCalibration];
        [self notifyDelegate];
    });
}

- (void)selectPhysicalLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens {
    if (cameraId.length == 0) return;
    NSString *cid = [cameraId copy];
    dispatch_async(self.stateQueue, ^{
        if (![self.transport zoomControllerIsConnected:self]) return;
        CMCameraLens *target = [self lensForCameraId:cid];
        if (!target) return;

        self.isLensLocked = lockLens && !target.isFront && !target.isAutoLens;
        if (!target.isFront && !target.isAutoLens) {
            self.lastRearCameraId = target.cameraId;
        }

        // Target zoom resets cleanly to the chosen lens's optical base.
        float baseZoom = (target.opticalZoomFactor > 0.0f) ? target.opticalZoomFactor : target.minZoomFactor;
        self.userTargetGlobalZoom = baseZoom;
        self.hasPendingTargetZoom = NO;
        self.throttleSeq++;

        if ([self.cameraState.activeCameraId isEqualToString:target.cameraId]) {
            // Already on this lens: just reset to its optical base zoom if needed.
            if (fabsf(self.cameraActualGlobalZoom - baseZoom) > 0.02f) {
                self.pendingTargetGlobalZoom = baseZoom;
                self.hasPendingTargetZoom = YES;
                [self driveStateMachineImmediate:YES];
            }
            [self notifyDelegate];
            return;
        }

        [self startLensSwitchToLens:target];
        [self schedulePostReleaseCalibrationFull:YES];
        [self notifyDelegate];
    });
}

- (void)enableAutoLensSwitching {
    dispatch_async(self.stateQueue, ^{
        self.isLensLocked = NO;
        [self notifyDelegate];
    });
}

- (void)switchToFrontCamera:(BOOL)front {
    dispatch_async(self.stateQueue, ^{
        if (![self.transport zoomControllerIsConnected:self]) return;
        CMCameraLens *target = nil;
        if (front) {
            for (CMCameraLens *lens in self.cameraState.availableLenses) {
                if (lens.isFront && !lens.isDisabled && !lens.isUnavailable) {
                    target = lens;
                    break;
                }
            }
        } else {
            if (self.lastRearCameraId.length > 0) {
                CMCameraLens *saved = [self lensForCameraId:self.lastRearCameraId];
                if (saved && !saved.isFront && !saved.isDisabled && !saved.isUnavailable) {
                    target = saved;
                }
            }
            if (!target) {
                for (CMCameraLens *lens in [self rearPhysicalLensesSorted]) {
                    if (lens.lensKind == CMCameraLensKindWideMain) {
                        target = lens;
                        break;
                    }
                }
            }
            if (!target) {
                target = [self rearPhysicalLensesSorted].firstObject;
            }
        }

        if (!target) return;
        self.isLensLocked = NO;
        self.hasPendingTargetZoom = NO;
        self.throttleSeq++;
        float baseZoom = (target.opticalZoomFactor > 0.0f) ? target.opticalZoomFactor : target.minZoomFactor;
        self.userTargetGlobalZoom = baseZoom;
        [self startLensSwitchToLens:target];
        [self schedulePostReleaseCalibrationFull:YES];
        [self notifyDelegate];
    });
}

- (void)toggleFrontRearCamera {
    dispatch_async(self.stateQueue, ^{
        BOOL wantFront = !self.isFrontCamera;
        [self switchToFrontCamera:wantFront];
    });
}

#pragma mark - Core State Machine (Always on stateQueue)

- (void)startLensSwitchToLens:(CMCameraLens *)target {
    self.machineState = CMZoomMachineStateSwitchingLens;
    self.switchingToCameraId = target.cameraId;
    if (!target.isFront && !target.isAutoLens) {
        self.lastRearCameraId = target.cameraId;
    }
    uint64_t seq = ++self.switchSeq;

    // Send ONLY ACTIVE_CAM. NEVER send CAM_ZOOM until the physical switch settles!
    [self.transport zoomController:self sendSelectCameraId:target.cameraId isAuto:target.isAutoLens];

    // Safety watchdog in case WritePropertyResponse is dropped.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensSwitchTimeoutSec * NSEC_PER_SEC)), self.stateQueue, ^{
        if (self.switchSeq == seq && self.machineState == CMZoomMachineStateSwitchingLens) {
            [self finishLensSwitchForSeq:seq];
        }
    });
}

- (void)finishLensSwitchForSeq:(uint64_t)seq {
    if (self.switchSeq != seq || self.machineState != CMZoomMachineStateSwitchingLens) return;
    self.machineState = CMZoomMachineStateIdle;
    self.switchingToCameraId = nil;
    self.lastLensSwitchFinishedMonotonic = CACurrentMediaTime();
    self.postSwitchRetryCount = 0;
    if (self.hasPendingTargetZoom) {
        // Switching physical lens on iPhone 13 automatically places the camera at that lens's
        // optical base (0.50x for Lens13mm, 1.00x for Lens24mm). Skip sending a redundant
        // CAM_ZOOM write if the pending target already equals the optical base!
        CMCameraLens *active = self.cameraState.activeLens;
        float optBase = (active && active.opticalZoomFactor > 0.0f) ? active.opticalZoomFactor : 1.0f;
        if (active && fabsf(self.pendingTargetGlobalZoom - optBase) <= 0.02f) {
            self.hasPendingTargetZoom = NO;
            self.cameraState.zoomFactor = optBase;
        } else {
            [self driveStateMachineImmediate:YES];
        }
    }
    [self notifyDelegate];
}

- (void)driveStateMachineImmediate:(BOOL)immediate {
    if (![self.transport zoomControllerIsConnected:self]) return;
    if (!self.hasPendingTargetZoom) return;

    // While a lens switch is in flight, NEVER send CAM_ZOOM — latest target is already saved in pendingTargetGlobalZoom.
    if (self.machineState == CMZoomMachineStateSwitchingLens) {
        return;
    }

    float targetZoom = self.pendingTargetGlobalZoom;
    CMCameraLens *active = self.cameraState.activeLens;
    CMCameraLens *desired = (active && active.isFront) ? active : [self desiredRearLensForGlobalZoom:targetZoom];

    if (desired && active && ![desired.cameraId isEqualToString:active.cameraId]) {
        // Bidirectional cross-lens switch required!
        // Keep hasPendingTargetZoom = YES so once the new lens settles, we apply targetZoom.
        [self startLensSwitchToLens:desired];
        return;
    }

    // Same lens: clamp strictly to active lens's hardware range to prevent ERROR_INVALID_VALUE.
    CMCameraLens *lens = desired ?: active;
    float safeZoom = targetZoom;
    if (lens) {
        safeZoom = MAX(lens.minZoomFactor, MIN(lens.maxZoomFactor, targetZoom));
    }

    NSTimeInterval now = CACurrentMediaTime();
    NSTimeInterval elapsed = now - self.lastZoomSentMonotonic;
    if (!immediate && elapsed < kZoomThrottleIntervalSec) {
        uint64_t seq = ++self.throttleSeq;
        NSTimeInterval delay = MAX(0.015, kZoomThrottleIntervalSec - elapsed);
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), self.stateQueue, ^{
            if (self.throttleSeq == seq && self.hasPendingTargetZoom) {
                [self driveStateMachineImmediate:YES];
            }
        });
        return;
    }

    self.hasPendingTargetZoom = NO;
    self.machineState = CMZoomMachineStateSendingZoom;
    self.lastZoomSentMonotonic = now;
    self.lastZoomSentValue = safeZoom;
    [self.transport zoomController:self sendZoomFactor:safeZoom];
}

- (void)schedulePostReleaseCalibration {
    [self schedulePostReleaseCalibrationFull:NO];
}

- (void)schedulePostReleaseCalibrationFull:(BOOL)full {
    uint64_t seq = ++self.calibrateSeq;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kPostReleaseCalibrateSec * NSEC_PER_SEC)), self.stateQueue, ^{
        if (self.calibrateSeq != seq || self.isInteracting) return;
        if (![self.transport zoomControllerIsConnected:self]) return;
        [self.transport zoomController:self readLightweightZoomState:full];
    });
}

#pragma mark - Camera Feedback Hooks (Called on stateQueue)

- (void)handleCameraPropertyUpdated:(cm_pb_property_id_t)propId {
    if (propId == CM_PB_PROP_ACTIVE_CAM) {
        CMCameraLens *active = self.cameraState.activeLens;
        if (active && !active.isFront && !active.isAutoLens) {
            self.lastRearCameraId = active.cameraId;
        }
        if (self.machineState == CMZoomMachineStateSwitchingLens &&
            self.switchingToCameraId.length > 0 &&
            [self.cameraState.activeCameraId isEqualToString:self.switchingToCameraId]) {
            uint64_t seq = self.switchSeq;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensSettleDelaySec * NSEC_PER_SEC)), self.stateQueue, ^{
                [self finishLensSwitchForSeq:seq];
            });
        }
        [self notifyDelegate];
    } else if (propId == CM_PB_PROP_CAM_ZOOM) {
        if (!self.isInteracting && self.machineState == CMZoomMachineStateIdle) {
            self.userTargetGlobalZoom = self.cameraActualGlobalZoom;
        }
        [self notifyDelegate];
    } else if (propId == CM_PB_PROP_AVAILABLE_CAMS) {
        [self notifyDelegate];
    }
}

- (void)handleActiveCamWriteCompletedSuccess:(BOOL)success {
    if (self.machineState != CMZoomMachineStateSwitchingLens) return;
    if (!success) {
        // Switch rejected: drop back to Idle and read authoritative state.
        self.machineState = CMZoomMachineStateIdle;
        self.switchingToCameraId = nil;
        self.hasPendingTargetZoom = NO;
        [self.transport zoomController:self readLightweightZoomState:NO];
        [self notifyDelegate];
        return;
    }
    // Optimistically update local activeCameraId to the switched lens if camera didn't echo it yet
    // (iOS Blackmagic Camera applies writes without echoing current_value), then wait settle delay.
    if (self.switchingToCameraId.length > 0) {
        self.cameraState.activeCameraId = self.switchingToCameraId;
    }
    uint64_t seq = self.switchSeq;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensSettleDelaySec * NSEC_PER_SEC)), self.stateQueue, ^{
        [self finishLensSwitchForSeq:seq];
    });
}

- (BOOL)handleZoomWriteCompletedSuccess:(BOOL)success {
    if (self.machineState == CMZoomMachineStateSendingZoom) {
        self.machineState = CMZoomMachineStateIdle;
    }
    if (!success) {
        NSTimeInterval sinceSwitch = CACurrentMediaTime() - self.lastLensSwitchFinishedMonotonic;
        if (sinceSwitch < 0.65 && self.postSwitchRetryCount < 1) {
            // Transient hardware settle rejection right after physical lens switch: silently retry once.
            self.postSwitchRetryCount++;
            if (!self.hasPendingTargetZoom) {
                self.pendingTargetGlobalZoom = self.lastZoomSentValue;
                self.hasPendingTargetZoom = YES;
            }
            uint64_t seq = ++self.throttleSeq;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensRetryDelaySec * NSEC_PER_SEC)), self.stateQueue, ^{
                if (self.throttleSeq == seq && self.hasPendingTargetZoom) {
                    [self driveStateMachineImmediate:YES];
                }
            });
            return YES;
        }
        return NO;
    }
    self.postSwitchRetryCount = 0;
    if (self.hasPendingTargetZoom) {
        [self driveStateMachineImmediate:NO];
    }
    return NO;
}

- (void)resetForDisconnect {
    self.machineState = CMZoomMachineStateIdle;
    self.isInteracting = NO;
    self.switchingToCameraId = nil;
    self.hasPendingTargetZoom = NO;
    self.switchSeq++;
    self.throttleSeq++;
    self.calibrateSeq++;
    [self notifyDelegate];
}

- (void)notifyDelegate {
    id<CMZoomControllerDelegate> del = self.delegate;
    if ([del respondsToSelector:@selector(zoomControllerDidUpdateState:)]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [del zoomControllerDidUpdateState:self];
        });
    }
}

@end
