//
//  CMZoomController.m
//  CineMonitor - Protocol Layer
//
//  P1-13: readback protection with isSettling/pendingTarget, exact msgId write
//  tracking, 500ms write timeout, 600ms settle timer, silent post-switch retry
//  and rollback on failure. All state mutations occur on `stateQueue`.
//

#import "CMZoomController.h"
#import <QuartzCore/QuartzCore.h>

const NSTimeInterval CMZoomThrottleIntervalSec     = 1.0/30.0; // coalesce to the preview cadence
const NSTimeInterval CMZoomSettleWindowSec         = 0.600; // ACK -> settle window (contract P1-13)
const NSTimeInterval CMZoomWriteTimeoutSec         = 0.500; // in-flight write ACK timeout (contract P1-13)
const NSTimeInterval CMZoomPostReleaseCalibrateSec = 0.280; // lightweight readback after drag ends
const float CMZoomConfirmEpsilon                   = 0.030f; // camera readback confirms target within 0.03x

static const NSTimeInterval kLensSettleDelaySec      = 0.160; // Fast hardware AVCaptureDevice settle after ACTIVE_CAM ACK
static const NSTimeInterval kLensRetryDelaySec       = 0.120; // Silent retry delay if first post-switch zoom hits transient code=2
static const NSTimeInterval kLensSwitchTimeoutSec    = 0.650; // Safety watchdog if response drops
static const NSTimeInterval kPostSwitchZoomHoldSec   = 0.500; // Wait for camera lens module to finish its own reset after ACTIVE_CAM before CAM_ZOOM
static const NSTimeInterval kPostSwitchMismatchWinSec = 2.500; // Window in which ACKed-but-unapplied zoom is retried after a lens switch
static const int kPostSwitchMismatchMaxRetries       = 2;
static const NSTimeInterval kPostSwitchFailRetryWinSec = 1.500; // Transient write rejection window right after lens switch
static const float kDownwardSwitchHysteresis         = 0.03f; // e.g. 1.0x -> <0.97x switches down to UltraWide

@interface CMZoomController ()
@property (nonatomic, weak) CMCameraState *cameraState;
@property (nonatomic, strong) dispatch_queue_t stateQueue;

@property (nonatomic, assign, readwrite) CMZoomMachineState machineState;
@property (nonatomic, assign, readwrite) BOOL isInteracting;
@property (nonatomic, assign, readwrite) BOOL isLensLocked;
@property (nonatomic, assign, readwrite) float userTargetGlobalZoom;

@property (nonatomic, assign, readwrite) BOOL isSettling;
@property (nonatomic, assign, readwrite) BOOL hasPendingTarget;
@property (nonatomic, assign, readwrite) float pendingTargetGlobalZoom;
@property (nonatomic, assign, readwrite) NSTimeInterval settlementDeadline;
@property (nonatomic, assign, readwrite) BOOL hasInFlightZoomWrite;

@property (nonatomic, copy, nullable) NSString *lastRearCameraId;
@property (nonatomic, copy, nullable) NSString *switchingToCameraId;
@property (nonatomic, assign) BOOL pendingIsFinal;

@property (nonatomic, assign) NSTimeInterval lastZoomSentMonotonic;
@property (nonatomic, assign) NSTimeInterval lastLensSwitchFinishedMonotonic;
@property (nonatomic, assign) float lastZoomSentValue;
@property (nonatomic, assign) int postSwitchRetryCount;
@property (nonatomic, assign) int postSwitchMismatchRetryCount;
@property (nonatomic, assign) uint64_t switchSeq;
@property (nonatomic, assign) uint64_t throttleSeq;
@property (nonatomic, assign) uint64_t scheduledThrottleSeq;
@property (nonatomic, assign) uint64_t calibrateSeq;
@property (nonatomic, assign) uint64_t settleSeq;
@property (nonatomic, assign) uint64_t nextZoomMsgId;
@property (nonatomic, assign) uint64_t inFlightMsgId;
@property (nonatomic, assign) uint64_t inFlightTimeoutSeq;
@property (nonatomic, assign) float settleTarget;
@end

@implementation CMZoomController

- (instancetype)initWithCameraState:(CMCameraState *)cameraState stateQueue:(dispatch_queue_t)stateQueue {
    self = [super init];
    if (self) {
        _cameraState = cameraState;
        _stateQueue = stateQueue;
        _machineState = CMZoomMachineStateIdle;
        _userTargetGlobalZoom = 1.0f;
        _pendingTargetGlobalZoom = 0.0f;
        _lastZoomSentMonotonic = -1000.0;
        _lastLensSwitchFinishedMonotonic = -1000.0;
        _lastZoomSentValue = 0.0f;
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
    if (!(z > 0.0f)) z = 1.0f;
    float g = [self.cameraState globalZoomForProtocolZoom:z];
    return (g > 0.0f) ? g : 1.0f;
}

- (BOOL)isTargetAuthoritative {
    return self.isInteracting || self.isSettling || self.hasPendingTarget ||
           self.hasInFlightZoomWrite || self.machineState != CMZoomMachineStateIdle;
}

- (float)effectiveMinGlobalZoom {
    CMCameraLens *active = self.cameraState.activeLens;
    float overallMin = self.cameraState.currentZoomMin;
    float overallMax = self.cameraState.currentZoomMax;
    if (self.isLensLocked || (active && active.isFront)) {
        if (!active) return 1.0f;
        float gmin = MAX(active.globalMinZoomFactor, overallMin);
        float gmax = MIN(active.globalMaxZoomFactor, overallMax);
        return (gmax >= gmin) ? gmin : active.globalMinZoomFactor;
    }
    return overallMin;
}

- (float)effectiveMaxGlobalZoom {
    CMCameraLens *active = self.cameraState.activeLens;
    float overallMin = self.cameraState.currentZoomMin;
    float overallMax = self.cameraState.currentZoomMax;
    if (self.isLensLocked || (active && active.isFront)) {
        if (!active) return 1.0f;
        float gmin = MAX(active.globalMinZoomFactor, overallMin);
        float gmax = MIN(active.globalMaxZoomFactor, overallMax);
        return (gmax >= gmin) ? gmax : active.globalMaxZoomFactor;
    }
    return overallMax;
}

- (float)lensLocalZoomFactor {
    CMCameraLens *active = self.cameraState.activeLens;
    float base = (active && active.opticalZoomFactor > 0.0f) ? active.opticalZoomFactor : 1.0f;
    float cur = self.isTargetAuthoritative ? self.userTargetGlobalZoom : self.cameraActualGlobalZoom;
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

    if (current && !current.isFront && !current.isAutoLens) {
        float curBase = (current.opticalZoomFactor > 0.0f) ? current.opticalZoomFactor : current.minZoomFactor;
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

    CMCameraLens *best = rear.firstObject;
    for (CMCameraLens *cand in rear) {
        float opt = (cand.opticalZoomFactor > 0.0f) ? cand.opticalZoomFactor : cand.minZoomFactor;
        if (targetGlobalZoom + 0.005f >= opt) {
            best = cand;
        }
    }
    return best;
}

#pragma mark - Settle Helpers (stateQueue)

- (void)cancelSettle {
    self.settleSeq++;
    self.isSettling = NO;
    self.settlementDeadline = 0;
    self.settleTarget = 0.0f;
}

- (void)finishSettleTimeoutWithSeq:(uint64_t)seq {
    if (self.settleSeq != seq || !self.isSettling) return;
    float settleTarget = self.settleTarget;
    float cameraActual = self.cameraActualGlobalZoom;
    NSTimeInterval sinceSwitch = CACurrentMediaTime() - self.lastLensSwitchFinishedMonotonic;
    // After a physical lens switch some cameras ACK CAM_ZOOM immediately but finish their own lens
    // reset afterwards, so the readback stays at the optical base. Retry the same target instead of
    // silently snapping the UI back to the base zoom (BUG-6 cross-lens non-base target).
    BOOL mismatch = fabsf(cameraActual - settleTarget) > CMZoomConfirmEpsilon;
    BOOL withinPostSwitchWindow = (sinceSwitch >= 0.0 && sinceSwitch <= kPostSwitchMismatchWinSec);
    if (mismatch && withinPostSwitchWindow &&
        self.machineState == CMZoomMachineStateIdle &&
        !self.hasPendingTarget && !self.hasInFlightZoomWrite &&
        self.postSwitchMismatchRetryCount < kPostSwitchMismatchMaxRetries &&
        self.lastZoomSentValue > 0.0f &&
        fabsf(self.lastZoomSentValue - settleTarget) <= 0.02f &&
        [self.transport zoomControllerIsConnected:self]) {
        self.postSwitchMismatchRetryCount++;
        self.isSettling = NO;
        self.settlementDeadline = 0;
        self.settleTarget = 0.0f;
        self.pendingTargetGlobalZoom = settleTarget;
        self.pendingIsFinal = YES;
        self.hasPendingTarget = YES;
        self.userTargetGlobalZoom = settleTarget;
        [self driveStateMachineImmediate:YES];
        [self notifyDelegate];
        return;
    }
    self.isSettling = NO;
    self.settlementDeadline = 0;
    self.settleTarget = 0.0f;
    if (self.machineState == CMZoomMachineStateIdle && !self.hasPendingTarget && !self.hasInFlightZoomWrite) {
        self.userTargetGlobalZoom = cameraActual;
    }
    [self notifyDelegate];
}

- (void)beginSettleWithTarget:(float)target {
    self.isSettling = YES;
    self.settleTarget = target;
    self.settlementDeadline = CACurrentMediaTime() + CMZoomSettleWindowSec;
    uint64_t seq = ++self.settleSeq;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(CMZoomSettleWindowSec * NSEC_PER_SEC)), self.stateQueue, ^{
        [self finishSettleTimeoutWithSeq:seq];
    });
}

#pragma mark - Public Control Actions

- (void)beginZoomInteraction {
    dispatch_async(self.stateQueue, ^{
        self.isInteracting = YES;
        self.calibrateSeq++; // Cancel any pending post-release calibration
        [self cancelSettle]; // Rule 1: new interaction ends any active settle
        self.userTargetGlobalZoom = self.cameraActualGlobalZoom;
        [self notifyDelegate];
    });
}

- (void)updateTargetGlobalZoom:(float)globalZoom {
    dispatch_async(self.stateQueue, ^{
        float clamped = MAX(self.effectiveMinGlobalZoom, MIN(self.effectiveMaxGlobalZoom, globalZoom));
        self.userTargetGlobalZoom = clamped;
        self.pendingTargetGlobalZoom = clamped;
        self.pendingIsFinal = NO;
        self.hasPendingTarget = YES;
        [self driveStateMachineImmediate:NO];
    });
}

- (void)endZoomInteractionWithFinalGlobalZoom:(float)globalZoom {
    dispatch_async(self.stateQueue, ^{
        float clamped = MAX(self.effectiveMinGlobalZoom, MIN(self.effectiveMaxGlobalZoom, globalZoom));
        self.isInteracting = NO;
        self.userTargetGlobalZoom = clamped;
        self.pendingTargetGlobalZoom = clamped;
        self.pendingIsFinal = YES;
        self.hasPendingTarget = YES;
        self.throttleSeq++; // Cancel pending throttle timer; commit immediately
        [self driveStateMachineImmediate:YES];
        [self schedulePostReleaseCalibration];
        [self notifyDelegate];
    });
}

- (void)jumpToGlobalZoom:(float)globalZoom {
    dispatch_async(self.stateQueue, ^{
        if (![self.transport zoomControllerIsConnected:self]) return;
        if (!self.isFrontCamera) {
            self.isLensLocked = NO;
        }
        float clamped = MAX(self.effectiveMinGlobalZoom, MIN(self.effectiveMaxGlobalZoom, globalZoom));
        self.userTargetGlobalZoom = clamped;
        self.pendingTargetGlobalZoom = clamped;
        self.pendingIsFinal = YES;
        self.hasPendingTarget = YES;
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

        [self cancelSettle];
        float baseZoom = (target.opticalZoomFactor > 0.0f) ? target.opticalZoomFactor : target.minZoomFactor;
        self.userTargetGlobalZoom = baseZoom;
        self.throttleSeq++;

        if ([self.cameraState.activeCameraId isEqualToString:target.cameraId]) {
            self.hasPendingTarget = NO;
            if (fabsf(self.cameraActualGlobalZoom - baseZoom) > 0.02f) {
                self.pendingTargetGlobalZoom = baseZoom;
                self.pendingIsFinal = YES;
                self.hasPendingTarget = YES;
                [self driveStateMachineImmediate:YES];
            }
            [self notifyDelegate];
            return;
        }

        // Keep the optical base target pending across the lens switch so finishLensSwitchForSeq
        // enters settle (rule 8) instead of optimistically overwriting cameraState.zoomFactor.
        self.pendingTargetGlobalZoom = baseZoom;
        self.pendingIsFinal = YES;
        self.hasPendingTarget = YES;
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
        self.throttleSeq++;
        float baseZoom = (target.opticalZoomFactor > 0.0f) ? target.opticalZoomFactor : target.minZoomFactor;
        self.userTargetGlobalZoom = baseZoom;
        self.pendingTargetGlobalZoom = baseZoom;
        self.pendingIsFinal = YES;
        self.hasPendingTarget = YES;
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

- (void)notifyTransportAbandonedZoomMsgId:(uint64_t)msgId {
    if (msgId == 0) return;
    id<CMZoomControllerTransport> t = self.transport;
    if ([t respondsToSelector:@selector(zoomController:zoomWriteAbandonedWithMessageId:)]) {
        [t zoomController:self zoomWriteAbandonedWithMessageId:msgId];
    }
}

- (void)startLensSwitchToLens:(CMCameraLens *)target {
    [self cancelSettle];
    // Abandon any in-flight CAM_ZOOM response from the old lens; its late response will be ignored by msgId.
    if (self.hasInFlightZoomWrite) {
        [self notifyTransportAbandonedZoomMsgId:self.inFlightMsgId];
    }
    self.inFlightTimeoutSeq++;
    self.hasInFlightZoomWrite = NO;
    self.inFlightMsgId = 0;
    self.throttleSeq++;

    self.machineState = CMZoomMachineStateSwitchingLens;
    self.switchingToCameraId = target.cameraId;
    if (!target.isFront && !target.isAutoLens) {
        self.lastRearCameraId = target.cameraId;
    }
    uint64_t seq = ++self.switchSeq;

    // Send ONLY ACTIVE_CAM. NEVER send CAM_ZOOM until the physical switch settles!
    [self.transport zoomController:self sendSelectCameraId:target.cameraId isAuto:target.isAutoLens];

    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensSwitchTimeoutSec * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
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
    self.postSwitchMismatchRetryCount = 0;
    if (self.hasPendingTarget) {
        CMCameraLens *active = self.cameraState.activeLens;
        float optBase = (active && active.opticalZoomFactor > 0.0f) ? active.opticalZoomFactor : 1.0f;
        if (active && fabsf(self.pendingTargetGlobalZoom - optBase) <= 0.02f) {
            // Rule 8: no optimistic cameraState.zoomFactor update. Keep pending cleared and wait
            // for the camera readback in settle (isTargetAuthoritative stays YES).
            float settleTarget = self.pendingTargetGlobalZoom;
            self.hasPendingTarget = NO;
            self.pendingIsFinal = NO;
            self.userTargetGlobalZoom = settleTarget;
            [self beginSettleWithTarget:optBase];
        } else {
            [self driveStateMachineImmediate:YES];
        }
    }
    [self notifyDelegate];
}

- (void)rollbackPendingAfterSendFailure {
    if (!self.isInteracting) {
        self.hasPendingTarget = NO;
        self.pendingIsFinal = NO;
        self.pendingTargetGlobalZoom = self.cameraActualGlobalZoom;
        self.userTargetGlobalZoom = self.cameraActualGlobalZoom;
    }
    self.machineState = CMZoomMachineStateIdle;
    [self.transport zoomController:self readLightweightZoomState:NO];
    [self notifyDelegate];
}

- (void)driveStateMachineImmediate:(BOOL)immediate {
    if (![self.transport zoomControllerIsConnected:self]) {
        // Rule 7: DC closed -> never enter SendingZoom; roll back pending when not interacting.
        if (!self.isInteracting && self.hasPendingTarget) {
            [self rollbackPendingAfterSendFailure];
        } else if (self.hasPendingTarget) {
            self.machineState = CMZoomMachineStateIdle;
            [self.transport zoomController:self readLightweightZoomState:NO];
            [self notifyDelegate];
        }
        return;
    }
    if (!self.hasPendingTarget) return;

    // While a lens switch is in flight, NEVER send CAM_ZOOM — latest target is already saved in pendingTargetGlobalZoom.
    if (self.machineState == CMZoomMachineStateSwitchingLens) {
        return;
    }
    // Rule 3: wait for the previous CAM_ZOOM write ACK (or its 500ms timeout).
    if (self.hasInFlightZoomWrite) {
        return;
    }

    float targetZoom = self.pendingTargetGlobalZoom;
    CMCameraLens *active = self.cameraState.activeLens;
    CMCameraLens *desired = (active && active.isFront) ? active : [self desiredRearLensForGlobalZoom:targetZoom];

    if (desired && active && ![desired.cameraId isEqualToString:active.cameraId]) {
        // Bidirectional cross-lens switch required. Keep hasPendingTarget=YES so once the new lens
        // settles we apply targetZoom.
        [self startLensSwitchToLens:desired];
        return;
    }

    // Same lens: clamp strictly to active lens's hardware range to prevent ERROR_INVALID_VALUE.
    // targetZoom is GLOBAL; cameras with lens-local CAM_ZOOM scale (Xiaomi: every lens zoom_min=1.0
    // while optical base is 0.6/1.0/2.0) receive the converted local value (e.g. global 2.0x on
    // Lens49mm -> wire 1.0). Global-scale cameras (iPhone-style metadata) are sent unchanged.
    CMCameraLens *lens = desired ?: active;
    float safeGlobalZoom = targetZoom;
    float protocolZoom = targetZoom;
    if (lens) {
        safeGlobalZoom = MAX(lens.globalMinZoomFactor, MIN(lens.globalMaxZoomFactor, targetZoom));
        if ([lens usesLocalZoomScale]) {
            float local = [lens protocolZoomForGlobalZoom:safeGlobalZoom];
            local = MAX(lens.localMinZoomFactor, MIN(lens.localMaxZoomFactor, local));
            protocolZoom = local;
            safeGlobalZoom = [lens globalZoomForProtocolZoom:local];
        } else {
            protocolZoom = safeGlobalZoom;
        }
    }

    NSTimeInterval now = CACurrentMediaTime();
    NSTimeInterval sinceSwitch = now - self.lastLensSwitchFinishedMonotonic;
    if (sinceSwitch >= 0.0 && sinceSwitch < kPostSwitchZoomHoldSec) {
        // BUG-6: right after ACTIVE_CAM the camera lens module is still finishing its own reset and
        // would ACK (but drop) an immediate CAM_ZOOM. Hold the pending target briefly, then send.
        uint64_t seq = ++self.throttleSeq;
        NSTimeInterval delay = kPostSwitchZoomHoldSec - sinceSwitch;
        __weak typeof(self) weakSelf = self;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), self.stateQueue, ^{
            __strong typeof(weakSelf) self = weakSelf;
            if (!self) return;
            if (self.throttleSeq == seq && self.hasPendingTarget && !self.hasInFlightZoomWrite &&
                self.machineState != CMZoomMachineStateSwitchingLens) {
                [self driveStateMachineImmediate:YES];
            }
        });
        return;
    }
    NSTimeInterval elapsed = now - self.lastZoomSentMonotonic;
    if (!immediate && elapsed < CMZoomThrottleIntervalSec) {
        // One deadline per accepted write. Faster gestures update the pending
        // target, never the deadline. Final commits invalidate this generation.
        if (self.scheduledThrottleSeq != 0 && self.scheduledThrottleSeq == self.throttleSeq) return;
        uint64_t seq = ++self.throttleSeq;
        self.scheduledThrottleSeq = seq;
        NSTimeInterval delay = CMZoomThrottleIntervalSec - elapsed;
        __weak typeof(self) weakSelf = self;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)ceil(delay*NSEC_PER_SEC)), self.stateQueue, ^{
            __strong typeof(weakSelf) self = weakSelf;
            if (!self || self.throttleSeq != seq) return;
            self.scheduledThrottleSeq = 0;
            if (self.hasPendingTarget && !self.hasInFlightZoomWrite) [self driveStateMachineImmediate:NO];
        });
        return;
    }

    // Cancel settle / pending throttle, then send. pending is cleared ONLY after transport accepts.
    [self cancelSettle];
    self.throttleSeq++;
    uint64_t msgId = ++self.nextZoomMsgId;
    BOOL isFinalTarget = self.pendingIsFinal;
    self.machineState = CMZoomMachineStateSendingZoom;

    BOOL sent = [self.transport zoomController:self sendZoomFactor:protocolZoom messageId:msgId];
    if (!sent) {
        [self rollbackPendingAfterSendFailure];
        return;
    }

    self.lastZoomSentMonotonic = now;
    self.lastZoomSentValue = safeGlobalZoom;
    self.hasPendingTarget = NO;
    self.pendingIsFinal = NO;
    self.hasInFlightZoomWrite = YES;
    self.inFlightMsgId = msgId;
    (void)isFinalTarget;

    uint64_t tseq = ++self.inFlightTimeoutSeq;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(CMZoomWriteTimeoutSec * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
        if (self.inFlightTimeoutSeq != tseq || !self.hasInFlightZoomWrite || self.inFlightMsgId != msgId) return;
        self.hasInFlightZoomWrite = NO;
        self.inFlightMsgId = 0;
        if (self.machineState == CMZoomMachineStateSendingZoom) {
            self.machineState = CMZoomMachineStateIdle;
        }
        [self notifyTransportAbandonedZoomMsgId:msgId];
        (void)[self handleZoomWriteFailure];
    });
}

- (void)schedulePostReleaseCalibration {
    [self schedulePostReleaseCalibrationFull:NO];
}

- (void)schedulePostReleaseCalibrationFull:(BOOL)full {
    uint64_t seq = ++self.calibrateSeq;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(CMZoomPostReleaseCalibrateSec * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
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
            __weak typeof(self) weakSelf = self;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensSettleDelaySec * NSEC_PER_SEC)), self.stateQueue, ^{
                __strong typeof(weakSelf) self = weakSelf;
                if (!self) return;
                [self finishLensSwitchForSeq:seq];
            });
        }
        [self notifyDelegate];
    } else if (propId == CM_PB_PROP_CAM_ZOOM) {
        // Rule 5: only adopt camera value when target is not authoritative.
        BOOL settleTimeoutNotified = NO;
        if (!self.isTargetAuthoritative) {
            self.userTargetGlobalZoom = self.cameraActualGlobalZoom;
        } else if (self.isSettling) {
            float camZoom = self.cameraActualGlobalZoom;
            if (fabsf(camZoom - self.settleTarget) <= CMZoomConfirmEpsilon) {
                float confirmed = self.settleTarget;
                [self cancelSettle];
                self.userTargetGlobalZoom = confirmed;
            } else if (CACurrentMediaTime() >= self.settlementDeadline) {
                [self finishSettleTimeoutWithSeq:self.settleSeq];
                settleTimeoutNotified = YES;
            }
        }
        if (!settleTimeoutNotified) [self notifyDelegate];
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
        self.hasPendingTarget = NO;
        self.pendingIsFinal = NO;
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
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensSettleDelaySec * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
        [self finishLensSwitchForSeq:seq];
    });
}

- (BOOL)handleZoomWriteFailure {
    // If the user continued dragging while the failed write was in flight, keep the newer pending
    // target (latest-wins) and send it instead of rolling back.
    BOOL hasNewerPending = self.hasPendingTarget &&
        fabsf(self.pendingTargetGlobalZoom - self.lastZoomSentValue) > 0.0001f;
    if (hasNewerPending && self.machineState != CMZoomMachineStateSwitchingLens) {
        [self driveStateMachineImmediate:self.pendingIsFinal];
        return NO;
    }
    NSTimeInterval sinceSwitch = CACurrentMediaTime() - self.lastLensSwitchFinishedMonotonic;
    if (sinceSwitch < kPostSwitchFailRetryWinSec && self.postSwitchRetryCount < 1) {
        // Transient hardware settle rejection right after physical lens switch: silently retry once.
        self.postSwitchRetryCount++;
        if (!self.hasPendingTarget) {
            self.pendingTargetGlobalZoom = self.lastZoomSentValue;
            self.hasPendingTarget = YES;
        }
        self.pendingIsFinal = YES;
        uint64_t seq = ++self.throttleSeq;
        __weak typeof(self) weakSelf = self;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kLensRetryDelaySec * NSEC_PER_SEC)), self.stateQueue, ^{
            __strong typeof(weakSelf) self = weakSelf;
            if (!self) return;
            if (self.throttleSeq == seq && self.hasPendingTarget && !self.hasInFlightZoomWrite) {
                [self driveStateMachineImmediate:YES];
            }
        });
        return YES;
    }
    // Rule 6 rollback: Idle, clear pending/settle, restore userTarget to camera actual, read back.
    [self cancelSettle];
    self.machineState = CMZoomMachineStateIdle;
    self.hasPendingTarget = NO;
    self.pendingIsFinal = NO;
    self.pendingTargetGlobalZoom = self.cameraActualGlobalZoom;
    self.userTargetGlobalZoom = self.cameraActualGlobalZoom;
    [self.transport zoomController:self readLightweightZoomState:NO];
    [self notifyDelegate];
    return NO;
}

- (BOOL)zoomController:(CMZoomController *)controller
zoomWriteCompletedWithMessageId:(uint64_t)msgId
               success:(BOOL)success {
    // Exact match by controller_message_id; stale/duplicate responses are ignored.
    if (!self.hasInFlightZoomWrite) return NO;
    if (msgId != 0 && self.inFlightMsgId != 0 && msgId != self.inFlightMsgId) return NO;

    self.hasInFlightZoomWrite = NO;
    self.inFlightMsgId = 0;
    self.inFlightTimeoutSeq++;
    if (self.machineState == CMZoomMachineStateSendingZoom) {
        self.machineState = CMZoomMachineStateIdle;
    }

    if (!success) {
        return [self handleZoomWriteFailure];
    }

    self.postSwitchRetryCount = 0;

    // Rule 4: pending target has priority; send it before entering settle.
    if (self.hasPendingTarget && self.machineState != CMZoomMachineStateSwitchingLens) {
        BOOL immediate = self.pendingIsFinal;
        [self driveStateMachineImmediate:immediate];
        if (self.hasPendingTarget || self.machineState != CMZoomMachineStateIdle) {
            return NO;
        }
    }

    if (self.machineState == CMZoomMachineStateIdle && !self.hasPendingTarget &&
        [self.transport zoomControllerIsConnected:self]) {
        // Enter settle waiting for CAM_ZOOM readback within 0.03x or 600ms timer timeout.
        [self beginSettleWithTarget:self.lastZoomSentValue];
    }
    return NO;
}

- (BOOL)handleZoomWriteCompletedSuccess:(BOOL)success {
    return [self zoomController:self zoomWriteCompletedWithMessageId:self.inFlightMsgId success:success];
}

- (void)resetForDisconnect {
    if (self.hasInFlightZoomWrite) {
        [self notifyTransportAbandonedZoomMsgId:self.inFlightMsgId];
    }
    [self cancelSettle];
    self.machineState = CMZoomMachineStateIdle;
    self.isInteracting = NO;
    self.switchingToCameraId = nil;
    self.hasPendingTarget = NO;
    self.pendingIsFinal = NO;
    self.pendingTargetGlobalZoom = self.cameraActualGlobalZoom;
    self.postSwitchRetryCount = 0;
    self.postSwitchMismatchRetryCount = 0;
    self.hasInFlightZoomWrite = NO;
    self.inFlightMsgId = 0;
    self.switchSeq++;
    self.throttleSeq++;
    self.calibrateSeq++;
    self.inFlightTimeoutSeq++;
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
