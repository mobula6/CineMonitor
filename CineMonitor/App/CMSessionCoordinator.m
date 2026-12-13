#import "CMSessionCoordinator.h"
#import "../Protocol/CMBonjourDiscovery.h"
#import "../Protocol/CMRemoteController.h"
#import "../Media/CMWebRTCEngine.h"
#import "../UI/CMDiagnosticLogger.h"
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

static NSString *CMSessionStateName(CMSessionState state) {
    switch (state) {
        case CMSessionStateIdle:           return @"Idle";
        case CMSessionStateConnecting:     return @"Connecting";
        case CMSessionStateAuthenticating: return @"Authenticating";
        case CMSessionStateNegotiating:    return @"Negotiating";
        case CMSessionStateConnected:      return @"Connected";
        case CMSessionStatePreviewing:     return @"Previewing";
        case CMSessionStateReconnecting:   return @"Reconnecting";
        case CMSessionStateDisconnected:   return @"Disconnected";
        case CMSessionStateError:          return @"Error";
    }
    return @"Unknown";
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
    _webrtcEngine.audioEngine.monitorVolume = monitorVC.monitorVolume;
    [_webrtcEngine setAudioMuted:monitorVC.audioMuted];
    // Default to proven A10X optimal 3T SLICE-only (60.4 fps offline, 0-frame thread latency)
    // unless overridden by runtime A/B env var CM_HEVC_THREAD_MODE.
    if ([NSProcessInfo processInfo].environment[@"CM_HEVC_THREAD_MODE"].length == 0) {
        _webrtcEngine.videoDecoder.hevcThreadCount = 3;
        _webrtcEngine.videoDecoder.hevcThreadMode = CMHEVCThreadModeSliceOnly;
    }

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
        fprintf(_perfLogFile, "[BOOT] CineMonitor v0.4.0 session coordinator initialized\n");
    }
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo
                                       category:@"App"
                                        message:@"CineMonitor v0.4.0 initialized"];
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

    // 4. 1Hz Unified Pipeline Telemetry
    _webrtcEngine.statsHandler = ^(CMMediaStats stats) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        strongSelf.latestStats = stats;
        dispatch_async(dispatch_get_main_queue(), ^{
            [strongSelf refreshHUD];
            [strongSelf publishDiagnosticSnapshot];
        });
    };

    _webrtcEngine.stateHandler = ^(CMWebRTCState state, NSError * _Nullable err) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        NSString *msg = [NSString stringWithFormat:@"[WEBRTC] state=%ld err=%@",
                         (long)state, err.localizedDescription ?: @""];
        [strongSelf logLine:msg];
        [[CMDiagnosticLogger sharedLogger] logLevel:(err ? CMDiagLogLevelError : CMDiagLogLevelInfo)
                                           category:@"WebRTC"
                                            message:msg];
    };
}

- (void)publishDiagnosticSnapshot {
    CMMediaStats st = self.latestStats;
    CMMediaPipelineStats p = st.pipeline;

    CMDiagnosticSnapshot *snap = [[CMDiagnosticSnapshot alloc] init];
    snap.protocolPath = @"Blackmagic Remote v5.0 (WS + WebRTC)";
    snap.codecPath = (st.activeVideoCodec == CMMediaVideoCodecH264)
        ? @"H.264 (VideoToolbox HW) + Opus 48kHz"
        : @"HEVC Main (FFmpeg NEON) + Opus 48kHz";
    snap.cameraName = self.remoteController.cameraState.deviceName ?: (self.pendingDeviceName ?: @"--");
    snap.cameraHost = self.pendingHost ?: @"--";
    snap.sessionStateText = CMSessionStateName(self.latestSessionState);

    snap.videoWidth = (int)(st.videoWidth > 0 ? st.videoWidth : self.lastVideoWidth);
    snap.videoHeight = (int)(st.videoHeight > 0 ? st.videoHeight : self.lastVideoHeight);
    snap.effectiveFPS = st.videoFps;
    snap.bitrateMbps = (st.videoBitrateKbps + st.audioBitrateKbps) / 1000.0;
    snap.rttMs = (NSInteger)llround(st.rttMs);

    snap.udpPacketsRx = p.udpPacketsRx;
    snap.srtpOk = p.srtpOk;
    snap.srtpFail = p.srtpFail;
    snap.rtpVideoRx = p.rtpVideoRx;
    snap.rtpSeqGaps = p.rtpSeqGaps;
    snap.rtpReordered = p.rtpReordered;
    snap.rtpDuplicates = p.rtpDuplicates;
    snap.auAssembledOk = p.auAssembledOk;
    snap.auDroppedIncomplete = p.auDroppedIncomplete;
    snap.auDroppedWaitingIrap = p.auDroppedWaitingIrap;
    snap.auDroppedBackpressure = p.auDroppedBackpressure;
    snap.hevcFramesSent = p.hevcFramesSent;
    snap.hevcFramesOut = p.hevcFramesOut;
    snap.hevcFramesCorrupt = p.hevcFramesCorrupt;
    snap.hevcDecodeAvgMs = p.hevcDecodeAvgMs;
    snap.hevcDecodeP95Ms = p.hevcDecodeP95Ms;
    snap.hevcDecodeMaxMs = p.hevcDecodeMaxMs;
    snap.pliSentCount = p.pliSentCount;
    snap.audioFramesRx = p.audioFramesRx;
    snap.audioUnderruns = p.audioUnderruns;
    snap.audioOverruns = p.audioOverruns;

    [self.monitorViewController updateDiagnosticSnapshot:snap];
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

        double rssMB = [CMDiagnosticLogger currentMemoryRSSMB];
        double cpuPct = [CMDiagnosticLogger currentProcessCPUPercent];
        CMMediaStats st = s.latestStats;
        CMMediaPipelineStats p = st.pipeline;
        double bitrateMbps = (st.videoBitrateKbps + st.audioBitrateKbps) / 1000.0;

        NSString *line = [NSString stringWithFormat:
            @"[PERF] state=%ld fps=%llu stats_fps=%.1f res=%dx%d push_ms=%.2f bitrate=%.2f rss=%.1f cpu=%.1f "
             "net(udp=%llu srtpOk=%llu srtpFail=%llu vRtp=%llu gaps=%llu reord=%llu dup=%llu wrap=%llu) "
             "au(ok=%llu inc=%llu irap=%llu bp=%llu) "
             "dec(sent=%llu out=%llu corrupt=%llu avg=%.2f p95=%.2f max=%.2f q=%d) "
             "recov(pli=%llu avg=%.0f max=%.0f) aud(rx=%llu und=%llu ovr=%llu)",
            (long)s.latestSessionState,
            (unsigned long long)fps,
            st.videoFps,
            s.lastVideoWidth, s.lastVideoHeight,
            avgPushMs,
            bitrateMbps,
            rssMB,
            cpuPct,
            (unsigned long long)p.udpPacketsRx,
            (unsigned long long)p.srtpOk,
            (unsigned long long)p.srtpFail,
            (unsigned long long)p.rtpVideoRx,
            (unsigned long long)p.rtpSeqGaps,
            (unsigned long long)p.rtpReordered,
            (unsigned long long)p.rtpDuplicates,
            (unsigned long long)p.rtpSeqWraps,
            (unsigned long long)p.auAssembledOk,
            (unsigned long long)p.auDroppedIncomplete,
            (unsigned long long)p.auDroppedWaitingIrap,
            (unsigned long long)p.auDroppedBackpressure,
            (unsigned long long)p.hevcFramesSent,
            (unsigned long long)p.hevcFramesOut,
            (unsigned long long)p.hevcFramesCorrupt,
            p.hevcDecodeAvgMs, p.hevcDecodeP95Ms, p.hevcDecodeMaxMs, p.decodeQueueDepth,
            (unsigned long long)p.pliSentCount,
            p.keyframeRecoveryAvgMs, p.keyframeRecoveryMaxMs,
            (unsigned long long)p.audioFramesRx,
            (unsigned long long)p.audioUnderruns,
            (unsigned long long)p.audioOverruns];
        [s logLine:line];
    });
    dispatch_resume(_perfTimer);
}

- (void)start {
    [self.bonjour startDiscovery];

    // Optional runtime environment auto-connect for automated bench testing (never hardcoded).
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
            if (![self.monitorViewController attemptAutoConnectLastCameraIfEnabled]) {
                [self.monitorViewController presentConnectionSheet];
            }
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
    NSString *msg = [NSString stringWithFormat:@"[SESSION] state=%ld(%@) detail=%@",
                     (long)state, CMSessionStateName(state), detail ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo category:@"Session" message:msg];

    if (state == CMSessionStateReconnecting) {
        self.reconnectAttempt++;
        self.previewRequestedForCurrentSession = NO;
    } else if (state == CMSessionStateDisconnected || state == CMSessionStateError) {
        self.previewRequestedForCurrentSession = NO;
    } else if (state == CMSessionStateConnected) {
        self.reconnectAttempt = 0;
        if (!self.previewRequestedForCurrentSession) {
            self.previewRequestedForCurrentSession = YES;
            [self logLine:@"[SESSION] Connected -> requesting preview stream per profile"];
            [controller startPreviewWithFPS:0 audioChannels:2];

            if ([[NSProcessInfo processInfo].environment[@"CM_DEBUG_VERIFY_LENS_ZOOM"] isEqualToString:@"1"]) {
                [self scheduleLensAndZoomVerification];
            }
        }
    }

    dispatch_async(dispatch_get_main_queue(), ^{
        if (state == CMSessionStateConnected || state == CMSessionStatePreviewing) {
            [self.monitorViewController dismissConnectionSheet];
        } else if (state == CMSessionStateError) {
            if ([detail.lowercaseString containsString:@"auth"] || [detail containsString:@"密码"] || [detail containsString:@"PIN"]) {
                [self.monitorViewController notifyPINAuthFailed:detail ?: @"PIN 认证失败"];
            } else {
                [self.monitorViewController notifyConnectionFailedWithReason:detail ?: @"连接失败"
                                                                        host:self.pendingHost
                                                                        port:self.pendingPort
                                                                  deviceName:self.pendingDeviceName];
            }
        }
        [self refreshHUD];
        [self publishDiagnosticSnapshot];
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
    NSString *msg = [NSString stringWithFormat:@"[PROTO_ERR] code=%d msg=%@", errorCode, message ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Protocol" message:msg];
}

- (void)remoteController:(CMRemoteController *)controller
    didFailWriteProperty:(cm_pb_property_id_t)propertyId
              statusCode:(int32_t)statusCode
                  reason:(NSString *)reason {
    NSString *msg = [NSString stringWithFormat:@"[WRITE_FAIL] prop=%d code=%d reason=%@",
                     (int)propertyId, statusCode, reason ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Control" message:msg];
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController notifyParameterWriteFailedWithReason:reason
                                                             revertState:controller.cameraState];
    });
}

- (void)remoteController:(CMRemoteController *)controller
 didFailRecordingCommand:(BOOL)isStart
              statusCode:(int32_t)statusCode
                  reason:(NSString *)reason {
    NSString *msg = [NSString stringWithFormat:@"[REC_FAIL] start=%d code=%d reason=%@",
                     isStart ? 1 : 0, statusCode, reason ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelError category:@"Record" message:msg];
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController showNonBlockingToast:reason isError:YES];
        [self refreshHUD];
    });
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
    [self.remoteController selectCameraId:cameraId];
}

- (void)monitorViewControllerDidToggleFrontRearCamera:(CMMonitorViewController *)vc {
    [self.remoteController toggleFrontRearCamera];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didTapFocusAtNormalizedPoint:(CGPoint)normalizedPoint {
    [self.remoteController tapFocusAtNormalizedPointX:(float)normalizedPoint.x y:(float)normalizedPoint.y];
}

- (void)scheduleLensAndZoomVerification {
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        CMCameraState *st = s.remoteController.cameraState;
        NSMutableArray<NSString *> *desc = [NSMutableArray array];
        for (CMCameraLens *l in st.availableLenses) {
            [desc addObject:[NSString stringWithFormat:@"%@(%@,front=%d,opt=%.1fx,z=%.1f..%.1f)",
                             l.cameraId, l.displayName, l.isFront ? 1 : 0,
                             l.opticalZoomFactor, l.minZoomFactor, l.maxZoomFactor]];
        }
        [s logLine:[NSString stringWithFormat:@"[LENS_TEST] lenses=%@ | stops=%@ | active=%@(front=%d) zoom=%.2fx range=%.2f..%.2f",
                    [desc componentsJoinedByString:@", "],
                    [st.rearOpticalZoomStops componentsJoinedByString:@"/"],
                    st.activeCameraId ?: @"", st.isFrontCameraActive ? 1 : 0,
                    st.zoomFactor, st.currentZoomMin, st.currentZoomMax]];

        // Step 1: Continuous zoom 0.5x -> 0.8x -> 1.0x -> 1.5x -> 2.0x (verify 1.0x NEVER switches to front)
        NSArray<NSNumber *> *zoomSteps = @[@0.5, @0.8, @1.0, @1.5, @2.0, @1.0];
        for (NSUInteger i = 0; i < zoomSteps.count; i++) {
            float targetZ = zoomSteps[i].floatValue;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((i * 2 + 1) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                [s.remoteController setZoomFactor:targetZ];
            });
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((i * 2 + 2) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                CMCameraState *cur = s.remoteController.cameraState;
                [s logLine:[NSString stringWithFormat:@"[ZOOM_TEST] target=%.2fx -> actual=%.2fx active=%@ front=%d",
                            targetZ, cur.zoomFactor, cur.activeCameraId ?: @"", cur.isFrontCameraActive ? 1 : 0]];
            });
        }

        // Step 2: Front <-> Rear toggle test
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(14 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController toggleFrontRearCamera];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(16 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *cur = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[FRONT_TEST] after toggle1 -> active=%@ front=%d zoom=%.2fx",
                        cur.activeCameraId ?: @"", cur.isFrontCameraActive ? 1 : 0, cur.zoomFactor]];
            [s.remoteController toggleFrontRearCamera];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(18 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *cur = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[FRONT_TEST] after toggle2 -> active=%@ front=%d zoom=%.2fx",
                        cur.activeCameraId ?: @"", cur.isFrontCameraActive ? 1 : 0, cur.zoomFactor]];
        });
    });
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

- (void)monitorViewController:(CMMonitorViewController *)vc didChangeMonitorVolume:(float)volume {
    self.webrtcEngine.audioEngine.monitorVolume = volume;
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectPreviewProfile:(CMPreviewProfile)profile {
    [self.remoteController applyPreviewProfile:profile];
}

@end
