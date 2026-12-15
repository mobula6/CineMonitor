#import "CMSessionCoordinator.h"
#import "../Protocol/CMBonjourDiscovery.h"
#import "../Protocol/CMRemoteController.h"
#import "../Protocol/CMZoomController.h"
#import "../Media/CMWebRTCEngine.h"
#import "../UI/CMDiagnosticLogger.h"
#import <mach/mach.h>
#import <QuartzCore/QuartzCore.h>
#import <stdio.h>

@interface CMSessionCoordinator () <CMBonjourDiscoveryDelegate,
                                    CMRemoteControllerDelegate,
                                    CMZoomControllerDelegate,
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
@property (nonatomic, strong, nullable) dispatch_source_t diagMainTimer;
@property (nonatomic, assign) uint64_t totalFramesRx;
@property (nonatomic, assign) uint64_t intervalFramesRx;
@property (nonatomic, assign) double intervalPushMsSum;
@property (nonatomic, assign) uint64_t intervalPushCount;
@property (nonatomic, assign) int lastVideoWidth;
@property (nonatomic, assign) int lastVideoHeight;
@property (nonatomic, assign) FILE *perfLogFile;
@property (nonatomic, assign) NSInteger writeFailCount;

// Recording-stutter diagnostics (opt-in via CM_REC_DIAG=1 / CM_DEBUG_RECORD_DIAG=1)
@property (nonatomic, assign) BOOL recDiagEnabled;
@property (nonatomic, assign) BOOL recordDiagAuto;
@property (nonatomic, assign) BOOL recordDiagStarted;
@property (nonatomic, assign) uint64_t recordDiagGen;
@property (nonatomic, assign) BOOL recordDiagWeStartedRecording;
@property (nonatomic, assign) BOOL recordDiagStopped;
@property (nonatomic, assign) BOOL lastRecDiagRecordingState;
@property (nonatomic, assign) uint64_t diagHudCalls;
@property (nonatomic, assign) double diagHudTotalMs;
@property (nonatomic, assign) double diagHudMaxMs;
@property (nonatomic, assign) double diagMainLagMaxMs;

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

    NSDictionary<NSString *, NSString *> *diagEnv = [NSProcessInfo processInfo].environment;
    _recDiagEnabled = [diagEnv[@"CM_REC_DIAG"] isEqualToString:@"1"] ||
                      [diagEnv[@"CM_DEBUG_RECORD_DIAG"] isEqualToString:@"1"];
    _recordDiagAuto = [diagEnv[@"CM_DEBUG_RECORD_DIAG"] isEqualToString:@"1"];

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
    _remoteController.zoomController.delegate = self;
    _remoteController.webrtcTransport = _webrtcEngine;
    _webrtcEngine.transportDelegate = _remoteController;

    if (_recDiagEnabled) {
        __weak typeof(self) weakSelf = self;
        _webrtcEngine.diagEventHandler = ^(NSString *message) {
            __strong typeof(weakSelf) s = weakSelf;
            if (s) [s logLine:message];
        };
        _remoteController.diagEventHandler = ^(NSString *message) {
            __strong typeof(weakSelf) s = weakSelf;
            if (s) [s logLine:message];
        };
        [self startDiagMainLagProbe];
    }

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
        NSDictionary<NSString *, NSString *> *bootEnv = [NSProcessInfo processInfo].environment;
        fprintf(_perfLogFile, "[BOOT] CineMonitor v0.4.3 recDiag=%d auto=%d envRec=%s envAuto=%s envHost=%d envPin=%d\n",
                _recDiagEnabled ? 1 : 0, _recordDiagAuto ? 1 : 0,
                bootEnv[@"CM_REC_DIAG"] ? "yes" : "no",
                bootEnv[@"CM_DEBUG_RECORD_DIAG"] ? "yes" : "no",
                bootEnv[@"CM_DEBUG_HOST"].length > 0 ? 1 : 0,
                bootEnv[@"CM_DEBUG_PIN"].length > 0 ? 1 : 0);
    }
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo
                                       category:@"App"
                                        message:@"CineMonitor v0.4.3 initialized"];
}

- (void)logLine:(NSString *)line {
    if (!line) return;
    @synchronized(self) {
        if (_perfLogFile) {
            fprintf(_perfLogFile, "%s\n", line.UTF8String);
        }
        fprintf(stderr, "%s\n", line.UTF8String);
    }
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

    _webrtcEngine.previewStreamRecoveredHandler = ^(uint32_t width, uint32_t height) {
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf) return;
        [strongSelf logLine:[NSString stringWithFormat:@"[PREVIEW_RECOVERED] res=%ux%u", width, height]];
        [strongSelf.remoteController notifyPreviewStreamRecovered];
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
        if (s.recDiagEnabled) {
            [s emitRecDiagLine];
        }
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
    if (_recordDiagWeStartedRecording && !_recordDiagStopped) {
        _recordDiagStopped = YES;
        [self logLine:@"[DIAG_SAFETY_STOP] shutdown_before_stop"];
        [self.remoteController stopRecording];
    }
    [self.bonjour stopDiscovery];
    [self.remoteController disconnectCleanly:YES];
    if (_diagMainTimer) {
        dispatch_source_cancel(_diagMainTimer);
        _diagMainTimer = nil;
    }
    if (_perfTimer) {
        dispatch_source_cancel(_perfTimer);
        _perfTimer = nil;
    }
    if (_perfLogFile) {
        fclose(_perfLogFile);
        _perfLogFile = NULL;
    }
}

- (void)startDiagMainLagProbe {
    if (!_recDiagEnabled || _diagMainTimer) return;
    dispatch_queue_t q = dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0);
    _diagMainTimer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, q);
    dispatch_source_set_timer(_diagMainTimer,
                              dispatch_time(DISPATCH_TIME_NOW, (int64_t)(100 * NSEC_PER_MSEC)),
                              (uint64_t)(100 * NSEC_PER_MSEC),
                              (uint64_t)(10 * NSEC_PER_MSEC));
    __weak typeof(self) weakSelf = self;
    dispatch_source_set_event_handler(_diagMainTimer, ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        CFTimeInterval t0 = CACurrentMediaTime();
        dispatch_async(dispatch_get_main_queue(), ^{
            double lagMs = (CACurrentMediaTime() - t0) * 1000.0;
            @synchronized(s) {
                if (lagMs > s.diagMainLagMaxMs) s.diagMainLagMaxMs = lagMs;
            }
        });
    });
    dispatch_resume(_diagMainTimer);
}

- (void)emitRecDiagLine {
    CMMediaDiagSnapshot m = [self.webrtcEngine consumeDiagSnapshot];
    CMProtocolDiagSnapshot p = [self.remoteController consumeDiagSnapshot];
    uint64_t hudCalls = 0;
    double hudAvgMs = 0.0, hudMaxMs = 0.0, mainLagMaxMs = 0.0;
    @synchronized(self) {
        hudCalls = _diagHudCalls;
        hudAvgMs = (_diagHudCalls > 0) ? (_diagHudTotalMs / (double)_diagHudCalls) : 0.0;
        hudMaxMs = _diagHudMaxMs;
        mainLagMaxMs = _diagMainLagMaxMs;
        _diagHudCalls = 0;
        _diagHudTotalMs = 0.0;
        _diagHudMaxMs = 0.0;
        _diagMainLagMaxMs = 0.0;
    }
    NSMutableString *hist = [NSMutableString string];
    for (int i = 0; i < 64; i++) {
        if (p.propertyHistogram[i] > 0) {
            [hist appendFormat:@"%d:%llu,", i, (unsigned long long)p.propertyHistogram[i]];
        }
    }
    double avgAuBytes = (m.auCount > 0) ? ((double)m.auBytesSum / (double)m.auCount) : 0.0;
    NSString *line = [NSString stringWithFormat:
        @"[DIAG] hud(calls=%llu avg_ms=%.2f max_ms=%.2f) main_lag_max_ms=%.2f "
         "dc(total=%llu read=%llu chg=%llu recState=%llu recFmt=%llu other=%llu framesDropEvt=%llu lastFramesDrop=%llu sdpReq=%llu) "
         "ph[%@] stream(ssrcChg=%llu ptChg=%llu seqReset=%llu srtpFail=%llu replayOld=%llu sdpReneg=%llu decReset=%llu bp=%llu engPli=%llu resChg=%llu) "
         "mq(samples=%llu avg_ms=%.2f max_ms=%.2f) au(cnt=%llu avgB=%.0f maxB=%u maxPending=%u lastDropPending=%u lastDropB=%u) "
         "now(ssrc=%u seq=%d pt=%d)",
        (unsigned long long)hudCalls, hudAvgMs, hudMaxMs, mainLagMaxMs,
        (unsigned long long)p.totalMessages, (unsigned long long)p.readPropResp, (unsigned long long)p.propChanged,
        (unsigned long long)p.recordingStateMsgs, (unsigned long long)p.recordingFormatMsgs, (unsigned long long)p.otherPropMsgs,
        (unsigned long long)p.framesDroppedEvents, (unsigned long long)p.lastFramesDropped, (unsigned long long)p.sdpRequests,
        hist.length ? hist : @"-",
        (unsigned long long)m.ssrcChanges, (unsigned long long)m.payloadTypeChanges, (unsigned long long)m.seqResets,
        (unsigned long long)m.srtpFailCount, (unsigned long long)m.srtpReplayOldCount, (unsigned long long)m.sdpRenegotiations,
        (unsigned long long)m.decoderResets, (unsigned long long)m.bpDrops, (unsigned long long)m.enginePliSent,
        (unsigned long long)m.resChanges, (unsigned long long)m.mediaQueueSamples, m.mediaQueueWaitAvgMs, m.mediaQueueWaitMaxMs,
        (unsigned long long)m.auCount, avgAuBytes, m.maxAuBytes, m.maxPending, m.lastDropPending, m.lastDropAuBytes,
        m.lastSsrc, m.lastSeq, m.lastVideoPt];
    [self logLine:line];
}

- (void)refreshHUD {
    CFTimeInterval diagT0 = _recDiagEnabled ? CACurrentMediaTime() : 0.0;
    CMMediaStats st = self.latestStats;
    double bitrateMbps = (st.videoBitrateKbps + st.audioBitrateKbps) / 1000.0;
    [self.monitorViewController updateWithCameraState:self.remoteController.cameraState
                                         sessionState:self.latestSessionState
                                         networkRTTMs:(NSInteger)llround(st.rttMs)
                                          bitrateMbps:bitrateMbps
                                          receivedFPS:st.videoFps
                                     reconnectAttempt:self.reconnectAttempt];
    if (_recDiagEnabled) {
        double ms = (CACurrentMediaTime() - diagT0) * 1000.0;
        @synchronized(self) {
            _diagHudCalls++;
            _diagHudTotalMs += ms;
            if (ms > _diagHudMaxMs) _diagHudMaxMs = ms;
        }
    }
}

#pragma mark - Recording-stutter automated diagnostic sequence (CM_DEBUG_RECORD_DIAG=1)

- (void)maybeStartRecordDiagOnPreviewing {
    if (!_recordDiagAuto || _recordDiagStarted) return;
    _recordDiagStarted = YES;
    _recordDiagGen++;
    uint64_t gen = _recordDiagGen;
    [self logLine:[NSString stringWithFormat:@"[DIAG_PHASE] previewing_wait gen=%llu", (unsigned long long)gen]];
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(6.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [weakSelf recordDiagBeginIdleWithGen:gen];
    });
}

- (void)recordDiagBeginIdleWithGen:(uint64_t)gen {
    if (gen != _recordDiagGen) return;
    if (_latestSessionState != CMSessionStatePreviewing) {
        [self logLine:[NSString stringWithFormat:@"[DIAG_ABORT] not_previewing state=%ld", (long)_latestSessionState]];
        return;
    }
    if (self.remoteController.cameraState.isRecording) {
        [self logLine:@"[DIAG_ABORT] camera_already_recording"];
        return;
    }
    [self logLine:@"[DIAG_PHASE] idle_start"];
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(10.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        [weakSelf recordDiagBeginRecordingWithGen:gen];
    });
}

- (void)recordDiagBeginRecordingWithGen:(uint64_t)gen {
    if (gen != _recordDiagGen) return;
    if (_latestSessionState != CMSessionStatePreviewing) {
        [self logLine:[NSString stringWithFormat:@"[DIAG_ABORT] not_previewing_before_rec state=%ld", (long)_latestSessionState]];
        return;
    }
    if (self.remoteController.cameraState.isRecording) {
        [self logLine:@"[DIAG_ABORT] camera_already_recording_before_rec"];
        return;
    }
    [self logLine:@"[DIAG_PHASE] rec_start"];
    _recordDiagWeStartedRecording = YES;
    _recordDiagStopped = NO;
    [self.remoteController startRecordingWithDimScreen:NO];
    __weak typeof(self) weakSelf = self;
    // Safety net: never leave the phone recording if confirmation/stop path fails.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(25.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s || gen != s.recordDiagGen) return;
        if (s.recordDiagWeStartedRecording && !s.recordDiagStopped) {
            s.recordDiagStopped = YES;
            [s logLine:@"[DIAG_SAFETY_STOP] rec_safety_timeout"];
            [s.remoteController stopRecording];
        }
    });
    [self recordDiagWaitRecording:YES retries:20 gen:gen];
}

- (void)recordDiagWaitRecording:(BOOL)want retries:(int)retries gen:(uint64_t)gen {
    if (gen != _recordDiagGen) return;
    BOOL actual = self.remoteController.cameraState.isRecording;
    if (actual == want) {
        __weak typeof(self) weakSelf = self;
        if (want) {
            [self logLine:@"[DIAG_PHASE] rec_confirmed"];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(15.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                [weakSelf recordDiagEndRecordingWithGen:gen];
            });
        } else {
            _recordDiagStopped = YES;
            [self logLine:@"[DIAG_PHASE] stop_confirmed"];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(5.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                __strong typeof(weakSelf) s = weakSelf;
                if (!s || gen != s.recordDiagGen) return;
                [s logLine:@"[DIAG_PHASE] diag_done"];
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1.0 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                    [s.remoteController disconnectCleanly:YES];
                });
            });
        }
        return;
    }
    if (retries <= 0) {
        if (want) {
            [self logLine:@"[DIAG_ABORT] rec_confirm_timeout"];
            if (!_recordDiagStopped) {
                _recordDiagStopped = YES;
                [self.remoteController stopRecording];
            }
        } else {
            [self logLine:@"[DIAG_ABORT] stop_confirm_timeout"];
            _recordDiagStopped = YES;
        }
        return;
    }
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(250 * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
        [weakSelf recordDiagWaitRecording:want retries:retries - 1 gen:gen];
    });
}

- (void)recordDiagEndRecordingWithGen:(uint64_t)gen {
    if (gen != _recordDiagGen) return;
    if (!_recordDiagWeStartedRecording || _recordDiagStopped) return;
    [self logLine:@"[DIAG_PHASE] rec_end"];
    _recordDiagStopped = YES;
    [self.remoteController stopRecording];
    [self recordDiagWaitRecording:NO retries:20 gen:gen];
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
            } else if ([[NSProcessInfo processInfo].environment[@"CM_DEBUG_VERIFY_V042"] isEqualToString:@"1"]) {
                [self scheduleV042Verification];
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
        if (state == CMSessionStatePreviewing) {
            [self maybeStartRecordDiagOnPreviewing];
        }
    });
}

- (void)remoteController:(CMRemoteController *)controller
          didUpdateState:(CMCameraState *)cameraState
              propertyId:(cm_pb_property_id_t)propertyId {
    if (_recDiagEnabled && cameraState.isRecording != _lastRecDiagRecordingState) {
        _lastRecDiagRecordingState = cameraState.isRecording;
        [self logLine:[NSString stringWithFormat:@"[DIAG_EVT] rec_state isRecording=%d timecode=%@",
                       cameraState.isRecording ? 1 : 0, cameraState.formattedTimecode ?: @"--"]];
    }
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
    self.writeFailCount++;
    NSString *msg = [NSString stringWithFormat:@"[WRITE_FAIL] prop=%d code=%d reason=%@",
                     (int)propertyId, statusCode, reason ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Control" message:msg];
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController notifyParameterWriteFailedWithReason:reason
                                                             revertState:controller.cameraState];
    });
}

#pragma mark - CMZoomControllerDelegate

- (void)zoomControllerDidUpdateState:(CMZoomController *)controller {
    [self.monitorViewController setLensLocked:controller.isLensLocked];
    [self refreshHUD];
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

- (void)remoteController:(CMRemoteController *)controller
didBeginSwitchingPreviewProfile:(CMPreviewProfile)targetProfile {
    NSString *msg = [NSString stringWithFormat:@"[PREVIEW_SWITCH_BEGIN] targetProfile=%ld", (long)targetProfile];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo category:@"Preview" message:msg];
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController notifyDidBeginSwitchingPreviewProfile:targetProfile];
    });
}

- (void)remoteController:(CMRemoteController *)controller
didCompleteSwitchingPreviewProfile:(CMPreviewProfile)effectiveProfile
                 success:(BOOL)success
                  reason:(nullable NSString *)reason {
    NSString *msg = [NSString stringWithFormat:@"[PREVIEW_SWITCH_DONE] effectiveProfile=%ld success=%d reason=%@",
                     (long)effectiveProfile, success ? 1 : 0, reason ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:success ? CMDiagLogLevelInfo : CMDiagLogLevelWarn
                                       category:@"Preview"
                                        message:msg];
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController notifyDidCompleteSwitchingPreviewProfile:effectiveProfile
                                                                     success:success
                                                                      reason:reason];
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

- (void)monitorViewControllerDidBeginZoomInteraction:(CMMonitorViewController *)vc {
    [self.remoteController beginZoomInteraction];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didUpdateTargetGlobalZoom:(float)globalZoom {
    [self.remoteController updateTargetGlobalZoom:globalZoom];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didEndZoomInteractionWithFinalZoom:(float)globalZoom {
    [self.remoteController endZoomInteractionWithFinalGlobalZoom:globalZoom];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didJumpToGlobalZoom:(float)globalZoom {
    [self.remoteController jumpToGlobalZoom:globalZoom];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectPhysicalLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens {
    [self.remoteController selectPhysicalLensCameraId:cameraId lockLens:lockLens];
    [self.monitorViewController setLensLocked:self.remoteController.zoomController.isLensLocked];
}

- (void)monitorViewControllerDidEnableAutoLensSwitching:(CMMonitorViewController *)vc {
    [self.remoteController enableAutoLensSwitching];
    [self.monitorViewController setLensLocked:NO];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectZoomFactor:(float)zoomFactor {
    [self.remoteController jumpToGlobalZoom:zoomFactor];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectLensCameraId:(NSString *)cameraId {
    [self.remoteController selectPhysicalLensCameraId:cameraId lockLens:NO];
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

        // Helper to log current cameraId + zoom + writeFailCount
        void (^logZoomStep)(NSString *tag, float target) = ^(NSString *tag, float target) {
            CMCameraState *cur = s.remoteController.cameraState;
            CMZoomController *zc = s.remoteController.zoomController;
            [s logLine:[NSString stringWithFormat:@"[%@] target=%.2fx -> actual=%.2fx active=%@ front=%d locked=%d eq=%umm writeFails=%ld",
                        tag, target, cur.zoomFactor, cur.activeCameraId ?: @"",
                        cur.isFrontCameraActive ? 1 : 0, zc.isLensLocked ? 1 : 0,
                        zc.equivalentFocalLengthMm, (long)s.writeFailCount]];
        };

        // Case 1: Up-switch 0.5 -> 0.8 -> 1.0 -> 1.5 -> 2.0 (Lens13mm -> Lens24mm)
        NSArray<NSNumber *> *upSteps = @[@0.5, @0.8, @1.0, @1.5, @2.0];
        double t = 1.0;
        for (NSNumber *n in upSteps) {
            float z = n.floatValue;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(t * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                [s.remoteController jumpToGlobalZoom:z];
            });
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 1.3) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                logZoomStep(@"UP_SWITCH", z);
            });
            t += 1.6;
        }

        // Case 2: Down-switch 2.0 -> 1.0 -> 0.8 -> 0.55 -> 0.5 (Lens24mm -> Lens13mm, 0 out-of-range errors!)
        NSArray<NSNumber *> *downSteps = @[@1.0, @0.8, @0.55, @0.5];
        for (NSNumber *n in downSteps) {
            float z = n.floatValue;
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(t * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                [s.remoteController jumpToGlobalZoom:z];
            });
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 1.3) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                logZoomStep(@"DOWN_SWITCH", z);
            });
            t += 1.6;
        }

        // Case 3: Critical 0.55x -> 1.0x re-up-switch (MUST switch back to Lens24mm!)
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(t * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController jumpToGlobalZoom:0.55f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 1.4) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"REUP_PRE", 0.55f);
            [s.remoteController jumpToGlobalZoom:1.0f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 2.8) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"REUP_POST", 1.0f);
        });
        t += 3.2;

        // Case 4: Rapid bidirectional drag burst (begin -> 8 updates @ 45ms -> end at 1.25x)
        NSArray<NSNumber *> *burst = @[@0.55, @0.72, @0.91, @1.12, @1.45, @0.85, @0.60, @1.25];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(t * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController beginZoomInteraction];
            for (NSUInteger i = 0; i < burst.count; i++) {
                float bz = burst[i].floatValue;
                BOOL isLast = (i + 1 == burst.count);
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((i * 45) * NSEC_PER_MSEC)), dispatch_get_main_queue(), ^{
                    if (isLast) {
                        [s.remoteController endZoomInteractionWithFinalGlobalZoom:bz];
                    } else {
                        [s.remoteController updateTargetGlobalZoom:bz];
                    }
                });
            }
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 1.8) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"RAPID_DRAG", 1.25f);
        });
        t += 2.2;

        // Case 5: Quick buttons (0.5x & 1x) + Front <-> Rear toggle
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(t * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController jumpToGlobalZoom:0.5f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 1.4) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"QUICK_0.5X", 0.5f);
            [s.remoteController jumpToGlobalZoom:1.0f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 2.8) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"QUICK_1.0X", 1.0f);
            [s.remoteController toggleFrontRearCamera];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 4.4) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"FRONT_ON", 1.0f);
            [s.remoteController toggleFrontRearCamera];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((t + 6.0) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            logZoomStep(@"FRONT_OFF", 1.0f);
            [s logLine:[NSString stringWithFormat:@"[VERIFY_DONE] totalWriteFails=%ld", (long)s.writeFailCount]];
            if ([[NSProcessInfo processInfo].environment[@"CM_DEBUG_OPEN_TOP_ZOOM"] isEqualToString:@"1"]) {
                if ([s.monitorViewController respondsToSelector:@selector(topBarView:didSelectParamSlot:)]) {
                    [(id<CMTopBarViewDelegate>)s.monitorViewController topBarView:(CMTopBarView *)[NSNull null]
                                                               didSelectParamSlot:CMTopParamSlotLens];
                }
            }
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

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShootingFPSNum:(uint32_t)num den:(uint32_t)den {
    [self.remoteController setFrameRateNum:num den:den];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didChangeShutterDisplayMode:(CMShutterDisplayMode)mode {
    [self.remoteController setShutterDisplayMode:mode];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShutterSpeedDen:(uint32_t)den {
    [self.remoteController setShutterSpeedDenominator:den isAuto:NO];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShutterAngle:(float)angleDegrees {
    [self.remoteController setShutterAngle:angleDegrees isAuto:NO];
}

- (void)scheduleV042Verification {
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        CMCameraState *st = s.remoteController.cameraState;
        uint32_t origFpsNum = st.fpsNum ?: 60;
        uint32_t origFpsDen = st.fpsDen ?: 1;
        BOOL origShutterAuto = st.shutterAuto;
        uint32_t origShutterDen = st.shutterSpeedDen ?: 60;
        CMShutterDisplayMode origShutterMode = st.shutterDisplayMode;

        NSMutableArray<NSString *> *fpsLabels = [NSMutableArray array];
        for (CMShootingFrameRateOption *opt in st.availableShootingFrameRates) {
            [fpsLabels addObject:opt.displayLabel];
        }
        [s logLine:[NSString stringWithFormat:@"[V042_INIT] origFPS=%u/%u availFPS=[%@] origShutter=%@(auto=%d,mode=%ld) activeCam=%@ zoom=%.2fx",
                    origFpsNum, origFpsDen, [fpsLabels componentsJoinedByString:@","],
                    st.formattedShutter ?: @"", origShutterAuto ? 1 : 0, (long)origShutterMode,
                    st.activeCameraId ?: @"", st.zoomFactor]];

        // Phase 1: Preview FPS hot-switch 30P -> 60P -> 30P -> 24P -> 30P
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(1 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s logLine:@"[V042_STEP] Switching preview profile -> 60P"];
            [s.remoteController applyPreviewProfile:CMPreviewProfile1080p60];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(7 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s logLine:[NSString stringWithFormat:@"[V042_60P_CHECK] profile=%ld stats_fps=%.1f dec_avg=%.2fms",
                        (long)s.remoteController.previewProfile, s.latestStats.videoFps, s.latestStats.pipeline.hevcDecodeAvgMs]];
            [s logLine:@"[V042_STEP] Switching preview profile -> 30P"];
            [s.remoteController applyPreviewProfile:CMPreviewProfileAutoCap30];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(12 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s logLine:[NSString stringWithFormat:@"[V042_30P_CHECK] profile=%ld stats_fps=%.1f",
                        (long)s.remoteController.previewProfile, s.latestStats.videoFps]];
            [s logLine:@"[V042_STEP] Switching preview profile -> 24P"];
            [s.remoteController applyPreviewProfile:CMPreviewProfile1080p24];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(17 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s logLine:[NSString stringWithFormat:@"[V042_24P_CHECK] profile=%ld stats_fps=%.1f",
                        (long)s.remoteController.previewProfile, s.latestStats.videoFps]];
            [s logLine:@"[V042_STEP] Switching preview profile -> 30P"];
            [s.remoteController applyPreviewProfile:CMPreviewProfileAutoCap30];
        });

        // Phase 2: Fast Lens24mm -> Lens13mm down-switch & return (0.55x -> 1.0x)
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(22 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController jumpToGlobalZoom:0.55f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(24 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_ZOOM_DOWN] target=0.55x -> actual=%.2fx active=%@ writeFails=%ld",
                        c.zoomFactor, c.activeCameraId ?: @"", (long)s.writeFailCount]];
            [s.remoteController jumpToGlobalZoom:1.0f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(26 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_ZOOM_UP] target=1.00x -> actual=%.2fx active=%@ writeFails=%ld",
                        c.zoomFactor, c.activeCameraId ?: @"", (long)s.writeFailCount]];
        });

        // Phase 3: Shutter Angle <-> Speed dual-mode + restore
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(27 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController setShutterDisplayMode:CMShutterDisplayModeAngle];
            [s.remoteController setShutterAngle:180.0f isAuto:NO];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(29 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_SHUTTER_ANGLE] target=180deg -> formatted=%@ speedDen=%u angle=%.1f auto=%d",
                        c.formattedShutter ?: @"", c.shutterSpeedDen, c.shutterAngle, c.shutterAuto ? 1 : 0]];
            [s.remoteController setShutterDisplayMode:CMShutterDisplayModeSpeed];
            [s.remoteController setShutterSpeedDenominator:120 isAuto:NO];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(31 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_SHUTTER_SPEED] target=1/120 -> formatted=%@ speedDen=%u angle=%.1f auto=%d",
                        c.formattedShutter ?: @"", c.shutterSpeedDen, c.shutterAngle, c.shutterAuto ? 1 : 0]];
            // Restore original shutter
            [s.remoteController setShutterDisplayMode:origShutterMode];
            [s.remoteController setShutterSpeedDenominator:origShutterDen isAuto:origShutterAuto];
        });

        // Phase 4: Discrete Shooting FPS switch + restore
        uint32_t testFps = (origFpsNum == 30 && origFpsDen == 1) ? 24 : 30;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(32 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController setFrameRateNum:testFps den:1];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(34 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_SHOOT_FPS] target=%u -> actual=%u/%u formatted=%@",
                        testFps, c.fpsNum, c.fpsDen, c.formattedShootingFrameRate ?: @""]];
            // Restore original shooting FPS
            [s.remoteController setFrameRateNum:origFpsNum den:origFpsDen];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(36 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_RESTORED] fps=%u/%u shutter=%@(auto=%d) active=%@ zoom=%.2fx totalWriteFails=%ld",
                        c.fpsNum, c.fpsDen, c.formattedShutter ?: @"", c.shutterAuto ? 1 : 0,
                        c.activeCameraId ?: @"", c.zoomFactor, (long)s.writeFailCount]];
            NSString *panel = [NSProcessInfo processInfo].environment[@"CM_DEBUG_OPEN_PANEL"];
            if ([panel isEqualToString:@"fps"] && [s.monitorViewController respondsToSelector:@selector(topBarView:didSelectParamSlot:)]) {
                [(id<CMTopBarViewDelegate>)s.monitorViewController topBarView:(CMTopBarView *)[NSNull null]
                                                           didSelectParamSlot:CMTopParamSlotFPS];
            } else if ([panel isEqualToString:@"shutter"] && [s.monitorViewController respondsToSelector:@selector(topBarView:didSelectParamSlot:)]) {
                [(id<CMTopBarViewDelegate>)s.monitorViewController topBarView:(CMTopBarView *)[NSNull null]
                                                           didSelectParamSlot:CMTopParamSlotShutter];
            }
        });
    });
}

@end
