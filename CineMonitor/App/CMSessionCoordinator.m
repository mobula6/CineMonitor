#import "CMSessionCoordinator.h"
#import "../Protocol/CMBonjourDiscovery.h"
#import "../Protocol/CMRemoteController.h"
#import "../Media/CMWebRTCEngine.h"
#import <mach/mach.h>
#import <QuartzCore/QuartzCore.h>
#import <stdio.h>

@interface CMSessionCoordinator () <CMBonjourDiscoveryDelegate,
                                    CMRemoteControllerDelegate,
                                    CMMonitorControlDelegate>

@property (nonatomic, strong) CMMonitorViewController *monitorViewController;
@property (nonatomic, strong) CMBonjourDiscovery *bonjour;
@property (nonatomic, strong) CMWebRTCEngine *webrtcEngine;
@property (nonatomic, strong) CMRemoteController *remoteController;

@property (nonatomic, assign) CMMediaStats latestStats;
@property (nonatomic, assign) CMSessionState latestSessionState;
@property (nonatomic, assign) NSInteger reconnectAttempt;
@property (nonatomic, assign) BOOL previewRequestedForCurrentSession;
@property (nonatomic, copy, nullable) NSString *pendingHost;
@property (nonatomic, assign) uint16_t pendingPort;
@property (nonatomic, copy, nullable) NSString *pendingDeviceName;

@property (nonatomic, strong, nullable) dispatch_source_t perfTimer;
@property (nonatomic, assign) uint64_t totalFramesRx;
@property (nonatomic, assign) uint64_t intervalFramesRx;
@property (nonatomic, assign) double intervalPushMsSum;
@property (nonatomic, assign) uint64_t intervalPushCount;
@property (nonatomic, assign) int lastVideoWidth;
@property (nonatomic, assign) int lastVideoHeight;
@property (nonatomic, assign) FILE *perfLogFile;

@end

static double CMCurrentProcessRSSMB(void) {
    struct mach_task_basic_info info;
    mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
    if (task_info(mach_task_self(), MACH_TASK_BASIC_INFO, (task_info_t)&info, &count) == KERN_SUCCESS) {
        return (double)info.resident_size / (1024.0 * 1024.0);
    }
    return 0.0;
}

static double CMCurrentProcessCPUPercent(void) {
    thread_array_t threadList = NULL;
    mach_msg_type_number_t threadCount = 0;
    if (task_threads(mach_task_self(), &threadList, &threadCount) != KERN_SUCCESS) {
        return 0.0;
    }
    double totalCPU = 0.0;
    for (mach_msg_type_number_t i = 0; i < threadCount; i++) {
        thread_info_data_t thinfo;
        mach_msg_type_number_t infoCount = THREAD_INFO_MAX;
        if (thread_info(threadList[i], THREAD_BASIC_INFO, (thread_info_t)thinfo, &infoCount) == KERN_SUCCESS) {
            thread_basic_info_t basic = (thread_basic_info_t)thinfo;
            if (!(basic->flags & TH_FLAGS_IDLE)) {
                totalCPU += (double)basic->cpu_usage / (double)TH_USAGE_SCALE * 100.0;
            }
        }
    }
    vm_deallocate(mach_task_self(), (vm_address_t)threadList, threadCount * sizeof(thread_t));
    return totalCPU;
}

@implementation CMSessionCoordinator

- (instancetype)initWithMonitorViewController:(CMMonitorViewController *)monitorVC {
    self = [super init];
    if (!self) return nil;

    _monitorViewController = monitorVC;
    _monitorViewController.controlDelegate = self;

    _bonjour = [[CMBonjourDiscovery alloc] init];
    _bonjour.delegate = self;

    _webrtcEngine = [[CMWebRTCEngine alloc] init];
    _remoteController = [[CMRemoteController alloc] initWithControllerName:@"CineMonitor-iPad"];
    _remoteController.delegate = self;
    _remoteController.webrtcTransport = _webrtcEngine;
    _webrtcEngine.transportDelegate = _remoteController;

    [self openPerfLog];
    [self wireMediaCallbacks];
    [self startPerfTimer];

    return self;
}

- (void)openPerfLog {
    NSArray<NSString *> *docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES);
    NSString *logPath = [docs.firstObject stringByAppendingPathComponent:@"cinemonitor_perf.log"];
    _perfLogFile = fopen(logPath.UTF8String, "w");
    if (_perfLogFile) {
        setvbuf(_perfLogFile, NULL, _IOLBF, 0);
        fprintf(_perfLogFile, "[BOOT] CineMonitor session coordinator initialized\n");
    }
}

- (void)logLine:(NSString *)line {
    if (_perfLogFile) {
        fprintf(_perfLogFile, "%s\n", line.UTF8String);
    }
    fprintf(stderr, "%s\n", line.UTF8String);
}

- (void)wireMediaCallbacks {
    __weak typeof(self) weakSelf = self;

    // 1. FFmpeg HEVC ARM64 NEON 3-plane YUV420P zero-copy-to-Metal path (iPhone 13 default)
    _webrtcEngine.yuv420pFrameHandler = ^(const uint8_t *planeY, int strideY,
                                          const uint8_t *planeU, int strideU,
                                          const uint8_t *planeV, int strideV,
                                          int width, int height,
                                          uint64_t ptsUs) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        CFTimeInterval t0 = CACurrentMediaTime();
        [strongSelf.monitorViewController pushYUV420PPlaneY:planeY strideY:strideY
                                                     planeU:planeU strideU:strideU
                                                     planeV:planeV strideV:strideV
                                                      width:width height:height];
        double pushMs = (CACurrentMediaTime() - t0) * 1000.0;
        strongSelf.totalFramesRx++;
        strongSelf.intervalFramesRx++;
        strongSelf.intervalPushMsSum += pushMs;
        strongSelf.intervalPushCount++;
        strongSelf.lastVideoWidth = width;
        strongSelf.lastVideoHeight = height;
    };

    // 2. VideoToolbox H.264 NV12 zero-copy CVPixelBuffer path
    _webrtcEngine.videoFrameHandler = ^(CVPixelBufferRef pixelBuffer,
                                        uint64_t ptsUs,
                                        uint32_t width,
                                        uint32_t height) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        CFTimeInterval t0 = CACurrentMediaTime();
        [strongSelf.monitorViewController pushVideoPixelBuffer:pixelBuffer];
        double pushMs = (CACurrentMediaTime() - t0) * 1000.0;
        strongSelf.totalFramesRx++;
        strongSelf.intervalFramesRx++;
        strongSelf.intervalPushMsSum += pushMs;
        strongSelf.intervalPushCount++;
        strongSelf.lastVideoWidth = (int)width;
        strongSelf.lastVideoHeight = (int)height;
    };

    // 3. Dual-channel audio Peak/RMS metering
    _webrtcEngine.audioLevelsHandler = ^(CMAudioLevels levels) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        dispatch_async(dispatch_get_main_queue(), ^{
            [strongSelf.monitorViewController updateAudioLevelLeftDB:levels.leftRmsDB
                                                             rightDB:levels.rightRmsDB
                                                          peakLeftDB:levels.leftPeakDB
                                                         peakRightDB:levels.rightPeakDB];
        });
    };

    // 4. 1Hz WebRTC & Decoder Telemetry
    _webrtcEngine.statsHandler = ^(CMMediaStats stats) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        strongSelf.latestStats = stats;
        dispatch_async(dispatch_get_main_queue(), ^{
            [strongSelf refreshHUD];
        });
    };

    _webrtcEngine.stateHandler = ^(CMWebRTCState state, NSError * _Nullable err) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        [strongSelf logLine:[NSString stringWithFormat:@"[WEBRTC] state=%ld err=%@",
                             (long)state, err.localizedDescription ?: @""]];
    };
}

- (void)startPerfTimer {
    dispatch_queue_t q = dispatch_get_global_queue(QOS_CLASS_UTILITY, 0);
    _perfTimer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, q);
    dispatch_source_set_timer(_perfTimer,
                              dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1 * NSEC_PER_SEC)),
                              (uint64_t)(1 * NSEC_PER_SEC),
                              (uint64_t)(100 * NSEC_PER_MSEC));
    __weak typeof(self) weakSelf = self;
    dispatch_source_set_event_handler(_perfTimer, ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        uint64_t fps = s.intervalFramesRx;
        s.intervalFramesRx = 0;
        double avgPushMs = (s.intervalPushCount > 0) ? (s.intervalPushMsSum / (double)s.intervalPushCount) : 0.0;
        s.intervalPushMsSum = 0.0;
        s.intervalPushCount = 0;

        double rssMB = CMCurrentProcessRSSMB();
        double cpuPct = CMCurrentProcessCPUPercent();
        CMMediaStats st = s.latestStats;
        double bitrateMbps = (st.videoBitrateKbps + st.audioBitrateKbps) / 1000.0;

        NSString *line = [NSString stringWithFormat:
            @"[PERF] state=%ld fps=%llu stats_fps=%.1f res=%dx%d push_ms=%.2f bitrate_mbps=%.2f rtt_ms=%.0f rss_mb=%.1f cpu_pct=%.1f frames_rx=%llu frames_dropped=%u pli=%u codec=%ld",
            (long)s.latestSessionState,
            (unsigned long long)fps,
            st.videoFps,
            s.lastVideoWidth, s.lastVideoHeight,
            avgPushMs,
            bitrateMbps,
            st.rttMs,
            rssMB,
            cpuPct,
            (unsigned long long)s.totalFramesRx,
            st.droppedFrames,
            st.pliCount,
            (long)st.activeVideoCodec];
        [s logLine:line];
    });
    dispatch_resume(_perfTimer);
}

- (void)start {
    [self.bonjour startDiscovery];

    // Optional runtime environment auto-connect for automated field/bench testing.
    // PIN is never hardcoded in source or Info.plist.
    NSDictionary<NSString *, NSString *> *env = [NSProcessInfo processInfo].environment;
    NSString *debugHost = env[@"CM_DEBUG_HOST"];
    NSString *debugPin = env[@"CM_DEBUG_PIN"];
    NSString *debugPortStr = env[@"CM_DEBUG_PORT"];
    uint16_t debugPort = (debugPortStr.length > 0) ? (uint16_t)debugPortStr.integerValue : 2222;

    if (debugHost.length > 0 && debugPin.length > 0) {
        [self logLine:[NSString stringWithFormat:@"[AUTO] Connecting via runtime env to %@:%u", debugHost, debugPort]];
        self.pendingHost = debugHost;
        self.pendingPort = debugPort;
        self.pendingDeviceName = debugHost;
        self.previewRequestedForCurrentSession = NO;
        [self.remoteController connectToHost:debugHost port:debugPort pin:debugPin];
    } else {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self.monitorViewController presentConnectionSheet];
        });
    }
}

- (void)shutdownCleanly {
    [self.bonjour stopDiscovery];
    [self.remoteController disconnectCleanly:YES];
    if (_perfTimer) {
        dispatch_source_cancel(_perfTimer);
        _perfTimer = nil;
    }
    if (_perfLogFile) {
        fclose(_perfLogFile);
        _perfLogFile = NULL;
    }
}

- (void)refreshHUD {
    CMMediaStats st = self.latestStats;
    double bitrateMbps = (st.videoBitrateKbps + st.audioBitrateKbps) / 1000.0;
    [self.monitorViewController updateWithCameraState:self.remoteController.cameraState
                                         sessionState:self.latestSessionState
                                         networkRTTMs:(NSInteger)llround(st.rttMs)
                                          bitrateMbps:bitrateMbps
                                          receivedFPS:st.videoFps
                                     reconnectAttempt:self.reconnectAttempt];
}

#pragma mark - CMBonjourDiscoveryDelegate

- (void)bonjourDiscovery:(CMBonjourDiscovery *)discovery
        didUpdateCameras:(NSArray<CMDiscoveredCamera *> *)cameras {
    NSMutableArray<CMDiscoveredCameraItem *> *items = [NSMutableArray arrayWithCapacity:cameras.count];
    for (CMDiscoveredCamera *cam in cameras) {
        CMDiscoveredCameraItem *item = [[CMDiscoveredCameraItem alloc] init];
        item.name = cam.displayName ?: cam.host;
        item.host = cam.host;
        item.port = cam.port;
        item.online = YES;
        item.previouslyPaired = ([CMConnectionSheetView savedPINForHost:cam.host].length > 0);
        [items addObject:item];
    }
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController updateDiscoveredCameras:items];
    });
}

#pragma mark - CMRemoteControllerDelegate

- (void)remoteController:(CMRemoteController *)controller
          didChangeState:(CMSessionState)state
                  detail:(nullable NSString *)detail {
    self.latestSessionState = state;
    [self logLine:[NSString stringWithFormat:@"[SESSION] state=%ld detail=%@", (long)state, detail ?: @""]];

    if (state == CMSessionStateReconnecting) {
        self.reconnectAttempt++;
        self.previewRequestedForCurrentSession = NO;
    } else if (state == CMSessionStateDisconnected || state == CMSessionStateError) {
        self.previewRequestedForCurrentSession = NO;
    } else if (state == CMSessionStateConnected) {
        self.reconnectAttempt = 0;
        if (!self.previewRequestedForCurrentSession) {
            self.previewRequestedForCurrentSession = YES;
            [self logLine:@"[SESSION] Connected -> requesting 30fps stereo preview stream"];
            [controller startPreviewWithFPS:30 audioChannels:2];

            if ([[NSProcessInfo processInfo].environment[@"CM_DEBUG_VERIFY_CTRL"] isEqualToString:@"1"]) {
                __weak typeof(self) weakSelf = self;
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3 * NSEC_PER_SEC)),
                               dispatch_get_main_queue(), ^{
                    __strong typeof(weakSelf) s = weakSelf;
                    if (!s) return;
                    CMCameraState *st = s.remoteController.cameraState;
                    [s logLine:[NSString stringWithFormat:@"[CTRL_TEST] before: iso=%u(auto=%d) wb=%uK(auto=%d) lens=%@ zoom=%.2f",
                                st.iso, st.isoAuto, st.whiteBalanceKelvin, st.whiteBalanceAuto, st.activeCameraId ?: @"", st.zoomFactor]];
                    [s.remoteController setWhiteBalanceKelvin:5600 isAuto:NO];
                    [s logLine:@"[CTRL_TEST] sent setWhiteBalanceKelvin:5600 isAuto:NO"];
                    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(2 * NSEC_PER_SEC)),
                                   dispatch_get_main_queue(), ^{
                        CMCameraState *st2 = s.remoteController.cameraState;
                        [s logLine:[NSString stringWithFormat:@"[CTRL_TEST] after_wb5600: wb=%uK(auto=%d)",
                                    st2.whiteBalanceKelvin, st2.whiteBalanceAuto]];
                        [s.remoteController setWhiteBalanceKelvin:5600 isAuto:YES];
                        [s logLine:@"[CTRL_TEST] restored WB Auto"];
                    });
                });
            }
        }
    }

    dispatch_async(dispatch_get_main_queue(), ^{
        if (state == CMSessionStateConnected || state == CMSessionStatePreviewing) {
            [self.monitorViewController dismissConnectionSheet];
        } else if (state == CMSessionStateError && [detail.lowercaseString containsString:@"auth"]) {
            [self.monitorViewController notifyPINAuthFailed:detail ?: @"PIN 认证失败"];
        }
        [self refreshHUD];
    });
}

- (void)remoteController:(CMRemoteController *)controller
          didUpdateState:(CMCameraState *)cameraState
              propertyId:(cm_pb_property_id_t)propertyId {
    dispatch_async(dispatch_get_main_queue(), ^{
        [self refreshHUD];
    });
}

- (void)remoteController:(CMRemoteController *)controller
     didReceiveErrorCode:(int32_t)errorCode
                 message:(NSString *)message {
    [self logLine:[NSString stringWithFormat:@"[PROTO_ERR] code=%d msg=%@", errorCode, message ?: @""]];
}

#pragma mark - CMMonitorControlDelegate

- (void)monitorViewControllerDidRequestRefreshDiscovery:(CMMonitorViewController *)vc {
    [self.bonjour stopDiscovery];
    [self.bonjour startDiscovery];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
        didRequestConnectHost:(NSString *)host
                         port:(uint16_t)port
                   deviceName:(nullable NSString *)deviceName
                          pin:(nullable NSString *)pin {
    self.pendingHost = host;
    self.pendingPort = port ?: 2222;
    self.pendingDeviceName = deviceName ?: host;

    NSString *effectivePin = pin;
    if (effectivePin.length == 0) {
        effectivePin = [CMConnectionSheetView savedPINForHost:host];
    }
    if (effectivePin.length == 0) {
        [vc promptForPINOnHost:host port:self.pendingPort deviceName:self.pendingDeviceName errorMessage:nil];
        return;
    }

    [CMConnectionSheetView savePIN:effectivePin forHost:host];
    self.previewRequestedForCurrentSession = NO;
    [self.remoteController connectToHost:host port:self.pendingPort pin:effectivePin];
}

- (void)monitorViewControllerDidToggleRecord:(CMMonitorViewController *)vc {
    if (self.remoteController.cameraState.isRecording) {
        [self.remoteController stopRecording];
    } else {
        [self.remoteController startRecordingWithDimScreen:NO];
    }
}

- (void)monitorViewController:(CMMonitorViewController *)vc
         didChangeCameraParam:(CMTopParamSlot)slot
                        value:(double)value {
    switch (slot) {
        case CMTopParamSlotISO:
            [self.remoteController setISO:(uint32_t)llround(value) isAuto:NO];
            break;
        case CMTopParamSlotShutter:
            if (value > 0.0 && value <= 360.0 && self.remoteController.cameraState.shutterIsAngle) {
                [self.remoteController setShutterAngle:(float)value isAuto:NO];
            } else {
                [self.remoteController setShutterSpeedDenominator:(uint32_t)llround(value) isAuto:NO];
            }
            break;
        case CMTopParamSlotWB:
            [self.remoteController setWhiteBalanceKelvin:(uint32_t)llround(value) isAuto:NO];
            break;
        case CMTopParamSlotFPS:
            [self.remoteController setFrameRateNum:(uint32_t)llround(value) den:1];
            break;
        default:
            break;
    }
}

- (void)monitorViewController:(CMMonitorViewController *)vc
        didToggleAutoForParam:(CMTopParamSlot)slot
                       isAuto:(BOOL)isAuto {
    CMCameraState *st = self.remoteController.cameraState;
    switch (slot) {
        case CMTopParamSlotISO:
            [self.remoteController setISO:(st.iso > 0 ? st.iso : 400) isAuto:isAuto];
            break;
        case CMTopParamSlotShutter:
            [self.remoteController setShutterSpeedDenominator:(st.shutterSpeedDen > 0 ? st.shutterSpeedDen : 60) isAuto:isAuto];
            break;
        case CMTopParamSlotWB:
            [self.remoteController setWhiteBalanceKelvin:(st.whiteBalanceKelvin > 0 ? st.whiteBalanceKelvin : 5600) isAuto:isAuto];
            break;
        default:
            break;
    }
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectZoomFactor:(float)zoomFactor {
    [self.remoteController setZoomFactor:zoomFactor];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectLensCameraId:(NSString *)cameraId {
    [self.remoteController setActiveCameraId:cameraId isAuto:NO];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didChangeFocusNormalized:(float)focusValue {
    [self.remoteController setFocusValue:focusValue isAuto:NO];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAutoFocus:(BOOL)autoFocus {
    [self.remoteController setFocusValue:self.remoteController.cameraState.focusValue isAuto:autoFocus];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAudioMute:(BOOL)muted {
    [self.webrtcEngine setAudioMuted:muted];
}

@end
