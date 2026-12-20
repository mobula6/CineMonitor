#import "CMSessionCoordinator.h"
#import "../Protocol/CMBonjourDiscovery.h"
#import "../Protocol/CMRemoteController.h"
#import "../Protocol/CMZoomController.h"
#import "../Media/CMWebRTCEngine.h"
#import "../Media/CMAudioEngine.h"
#import "../UI/CMDiagnosticLogger.h"
#import "../UI/CMCompatibility.h"
#import "../UI/CMPreferences.h"
#import "../UI/CMConnectionSheetView.h"
#import "../UI/CMAnimation.h"
#import "../UI/CMLocalization.h"
#import <mach/mach.h>
#import <QuartzCore/QuartzCore.h>
#import <stdio.h>
#import <objc/message.h>
#import <unistd.h>

// Integration-only declaration of the P2-3 thread-safe audio snapshot API (contract §4.3 E).
// Guarded at runtime with respondsToSelector; falls back to -latestLevels when unavailable.
@interface CMAudioEngine (CMIntegrationSnapshot)
- (void)getLatestLevelsLeftRMS:(float *)leftRMS
                      rightRMS:(float *)rightRMS
                      peakLeft:(float *)peakLeft
                     peakRight:(float *)peakRight
                   clippedLeft:(BOOL *)clippedLeft
                  clippedRight:(BOOL *)clippedRight
                  timestamp:(NSTimeInterval *)timestampSec;
@end

static NSString *CMColorSpaceText(int32_t colorSpace) {
    switch (colorSpace) {
        case 0: return @"Rec.709";
        case 1: return @"Rec.709";
        case 2: return @"Rec.2020";
        case 3: return @"Rec.2020 HLG";
        case 4: return @"Rec.2020 PQ";
        default: return [NSString stringWithFormat:@"ColorSpace(%d)", colorSpace];
    }
}

static NSString *CMVideoProfileText(CMRemoteVideoCodec codec) {
    switch (codec) {
        case CMRemoteVideoCodecH265Main: return @"Main";
        case CMRemoteVideoCodecH265Main10: return @"Main10";
        case CMRemoteVideoCodecH265Main422_10: return @"Main422-10";
        case CMRemoteVideoCodecH264: return @"";
        case CMRemoteVideoCodecUnspecified:
        default: return @"";
    }
}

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
@property (nonatomic, assign) NSUInteger previewEpoch;
@property (nonatomic, assign) BOOL retriedMissingStream;
@property (nonatomic, copy, nullable) NSString *pendingHost;
@property (nonatomic, assign) uint16_t pendingPort;
@property (nonatomic, copy) NSString *pendingServiceKey;
@property (nonatomic, copy) NSString *pinToRemember;
@property (nonatomic, assign) CFTimeInterval lastBrowseAt;
@property (nonatomic, copy, nullable) NSString *pendingDeviceName;

// P1-1 connection phase / timeout / cancel state
@property (nonatomic, assign) CMConnectionPhase connectionPhase;
@property (nonatomic, assign) CMConnectionStep connectionStep;
@property (nonatomic, assign) uint64_t connectionAttemptGen;
@property (nonatomic, assign) NSTimeInterval connectionStartedAt;
@property (nonatomic, assign) BOOL userInitiatedDisconnect;
@property (nonatomic, assign) BOOL suppressNextDisconnectedError;
@property (nonatomic, assign) BOOL reconnectInProgress;
@property (nonatomic, copy, nullable) NSString *lastProtocolErrorMessage;

// P1-15 local network hint
@property (nonatomic, assign) BOOL localNetworkHintShown;
@property (nonatomic, assign) BOOL diagHeaderLogged;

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

static BOOL CMDidAuthFailWithDetail(NSString *detail) {
    if (detail.length == 0) return NO;
    NSString *lower = detail.lowercaseString;
    if ([lower containsString:@"auth"]) return YES;
    if ([lower containsString:@"password"]) return YES;
    if ([lower containsString:@"pin"]) return YES;
    if ([detail containsString:@"密码"]) return YES;
    return NO;
}

@implementation CMSessionCoordinator

- (instancetype)initWithMonitorViewController:(CMMonitorViewController *)monitorVC {
    self = [super init];
    if (!self) return nil;

    _monitorViewController = monitorVC;
    _monitorViewController.controlDelegate = self;
    _pendingPort = 2222;
    _connectionPhase = CMConnectionPhaseIdle;
    _connectionStep = CMConnectionStepNone;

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

    // P2-3: 15Hz audio meter pulls levels from CMAudioEngine via provider (no per-packet main dispatch).
    _monitorViewController.audioLevelsProvider = [self makeAudioLevelsProvider];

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

#pragma mark - P2-3 Audio Levels Provider

- (CMAudioLevelsProvider)makeAudioLevelsProvider {
    __weak CMAudioEngine *weakEngine = _webrtcEngine.audioEngine;
    return [^(float *leftRMS, float *rightRMS, float *peakLeft, float *peakRight, BOOL *clipLeft, BOOL *clipRight, NSTimeInterval *timestampSec) {
        CMAudioEngine *engine = weakEngine;
        if (!engine) {
            if (leftRMS) *leftRMS = -60.0f;
            if (rightRMS) *rightRMS = -60.0f;
            if (peakLeft) *peakLeft = -60.0f;
            if (peakRight) *peakRight = -60.0f;
            if (clipLeft) *clipLeft = NO;
            if (clipRight) *clipRight = NO;
            if (timestampSec) *timestampSec = 0.0;
            return;
        }
        SEL snapSel = NSSelectorFromString(@"getLatestLevelsLeftRMS:rightRMS:peakLeft:peakRight:clippedLeft:clippedRight:timestamp:");
        if ([engine respondsToSelector:snapSel]) {
            typedef void (*CMSnapshotFn)(id, SEL, float *, float *, float *, float *, BOOL *, BOOL *, NSTimeInterval *);
            CMSnapshotFn fn = (CMSnapshotFn)(void *)objc_msgSend;
            float l = -60.0f, r = -60.0f, pl = -60.0f, pr = -60.0f;
            BOOL cl = NO, cr = NO;
            NSTimeInterval ts = 0.0;
            fn(engine, snapSel, &l, &r, &pl, &pr, &cl, &cr, &ts);
            if (leftRMS) *leftRMS = l;
            if (rightRMS) *rightRMS = r;
            if (peakLeft) *peakLeft = pl;
            if (peakRight) *peakRight = pr;
            if (clipLeft) *clipLeft = cl;
            if (clipRight) *clipRight = cr;
            if (timestampSec) *timestampSec = ts;
        } else {
            CMAudioLevels lv = [engine latestLevels];
            if (leftRMS) *leftRMS = lv.leftRmsDB;
            if (rightRMS) *rightRMS = lv.rightRmsDB;
            if (peakLeft) *peakLeft = lv.leftPeakDB;
            if (peakRight) *peakRight = lv.rightPeakDB;
            if (clipLeft) *clipLeft = lv.leftClipped ? YES : NO;
            if (clipRight) *clipRight = lv.rightClipped ? YES : NO;
            if (timestampSec) *timestampSec = 0.0;
        }
    } copy];
}

- (void)resetAudioMeter {
    [self.monitorViewController resetAudioMeter];
}

- (void)openPerfLog {
    NSArray<NSString *> *docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES);
    NSString *logPath = [docs.firstObject stringByAppendingPathComponent:@"cinemonitor_perf.log"];
    _perfLogFile = fopen(logPath.UTF8String, "w");
    if (_perfLogFile) {
        setvbuf(_perfLogFile, NULL, _IOLBF, 0);
        NSDictionary<NSString *, NSString *> *bootEnv = [NSProcessInfo processInfo].environment;
        fprintf(_perfLogFile, "[BOOT] CineMonitor v0.5.4 recDiag=%d auto=%d envRec=%s envAuto=%s envHost=%d envPin=%d\n",
                _recDiagEnabled ? 1 : 0, _recordDiagAuto ? 1 : 0,
                bootEnv[@"CM_REC_DIAG"] ? "yes" : "no",
                bootEnv[@"CM_DEBUG_RECORD_DIAG"] ? "yes" : "no",
                bootEnv[@"CM_DEBUG_HOST"].length > 0 ? 1 : 0,
                bootEnv[@"CM_DEBUG_PIN"].length > 0 ? 1 : 0);
    }
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo
                                       category:@"App"
                                        message:@"CineMonitor v0.5.4 initialized"];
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

- (void)logDiagHeaderIfNeeded {
    if (_diagHeaderLogged) return;
    _diagHeaderLogged = YES;
    NSBundle *bundle = [NSBundle mainBundle];
    NSString *ver = [bundle objectForInfoDictionaryKey:@"CFBundleShortVersionString"] ?: @"0.5.4";
    NSString *build = [bundle objectForInfoDictionaryKey:@"CFBundleVersion"] ?: @"9";
    CMCameraState *cam = self.remoteController.cameraState;
    NSString *codec = cam.videoCodecText ?: @"--";
    NSString *decodePath = [NSString stringWithFormat:@"H264:VideoToolbox(Hard)/HEVC:FFmpeg NEON(Soft) active=%@", codec];
    long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) pageSize = 4096;
    NSString *line = [NSString stringWithFormat:@"[DIAG] app=%@ build=%@ ios=%@ lifecycle=Legacy decode=%@ device=%@ page=%ld",
                      ver, build, CMOSVersionString(), decodePath, CMDeviceModelString(), pageSize];
    [self logLine:line];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo category:@"DIAG" message:line];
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
        strongSelf.retriedMissingStream = NO;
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

    // 3. P2-3: Audio metering no longer dispatches to the main queue per packet. CMBottomToolbarView
    // pulls the latest thread-safe CMAudioEngine snapshot at 15Hz through audioLevelsProvider.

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
    CMCameraState *cam = self.remoteController.cameraState;

    CMDiagnosticSnapshot *snap = [[CMDiagnosticSnapshot alloc] init];
    snap.protocolPath = @"Blackmagic Remote v5.0 (WS + WebRTC)";
    snap.codecPath = (cam.activeVideoCodec == CMRemoteVideoCodecH264)
        ? @"H.264 (VideoToolbox HW) + Opus 48kHz"
        : @"HEVC Main (FFmpeg NEON) + Opus 48kHz";
    snap.cameraName = cam.deviceName ?: (self.pendingDeviceName ?: @"--");
    snap.cameraModel = cam.modelName ?: @"--";
    snap.cameraHost = self.pendingHost ?: @"--";
    snap.appVersion = CMAppVersionString();
    snap.sessionStateText = CMSessionStateName(self.latestSessionState);

    // P2-1 decode path telemetry (contract §3.1 / §3.2)
    snap.videoCodec = cam.videoCodecText ?: @"--";
    snap.decodeBackend = cam.decodeBackend;
    snap.videoDecoderName = cam.decoderName ?: @"";
    snap.videoDecoderSoftware = cam.videoDecoderSoftware;
    snap.videoDecoderHardwareAccelerated = cam.videoDecoderHardwareAccelerated;
    snap.videoProfile = CMVideoProfileText(cam.activeVideoCodec);
    snap.audioCodecName = @"Opus";
    snap.audioSampleRate = 48000;
    snap.audioChannels = cam.audioChannels > 0 ? (NSInteger)cam.audioChannels : 2;
    snap.supportedVideoCodecs = cam.supportedVideoCodecNames ?: @[];
    snap.colorSpace = (NSInteger)cam.colorSpace;
    snap.colorSpaceText = CMColorSpaceText(cam.colorSpace);
    snap.isOpenGate = cam.isOpenGate;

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

    // P1-15 platform self-check fields (same names/order as Android DiagnosticSnapshot)
    long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) pageSize = 4096;
    snap.osVersion = CMOSVersionString();
    snap.osBuild = CMOSBuildString();
    snap.deviceModel = CMDeviceModelString();
    snap.sdkInt = CMMajorSystemVersion();
    snap.pageSizeBytes = (NSInteger)pageSize;
    snap.is16KbPageDevice = (pageSize >= 16384);
    snap.targetSdk = 0; // not applicable on iPad
    snap.backNavigationPath = @"UIKeyCommand Escape / 单窗生命周期";
    snap.foregroundServiceMode = @"audio background mode";
    snap.lifecyclePath = @"Legacy AppDelegate UIWindow";
    snap.safeAreaActive = NO;
    snap.capabilities = CMCapabilitiesString();
    snap.localNetworkHintShown = self.localNetworkHintShown;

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
        CMCameraState *cam = s.remoteController.cameraState;

        NSString *line = [NSString stringWithFormat:
            @"[PERF] state=%ld fps=%llu stats_fps=%.1f res=%dx%d push_ms=%.2f bitrate=%.2f rss=%.1f cpu=%.1f "
             "codec=%@ backend=%@ decoder=%@ prof=%@ audio=%@/%ldHz/%ldch "
             "net(udp=%llu srtpOk=%llu srtpFail=%llu vRtp=%llu gaps=%llu reord=%llu dup=%llu wrap=%llu late=%llu saved=%llu) "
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
            cam.videoCodecText ?: @"--",
            CMDecodeBackendString(cam.decodeBackend),
            cam.decoderName.length ? cam.decoderName : @"--",
            CMVideoProfileText(cam.activeVideoCodec).length ? CMVideoProfileText(cam.activeVideoCodec) : @"--",
            @"Opus",
            (long)48000,
            (long)(cam.audioChannels > 0 ? cam.audioChannels : 2),
            (unsigned long long)p.udpPacketsRx,
            (unsigned long long)p.srtpOk,
            (unsigned long long)p.srtpFail,
            (unsigned long long)p.rtpVideoRx,
            (unsigned long long)p.rtpSeqGaps,
            (unsigned long long)p.rtpReordered,
            (unsigned long long)p.rtpDuplicates,
            (unsigned long long)p.rtpSeqWraps,
            (unsigned long long)p.rtpLate, (unsigned long long)p.rtpRescued,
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
    CMLogVersionSelfCheck();
    [self logDiagHeaderIfNeeded];
    self.remoteController.autoReconnect = [CMPreferences autoReconnect];

    // Optional runtime environment auto-connect for automated bench testing (never hardcoded).
    NSDictionary<NSString *, NSString *> *env = [NSProcessInfo processInfo].environment;
    NSString *debugHost = env[@"CM_DEBUG_HOST"];
    NSString *debugPin = env[@"CM_DEBUG_PIN"];
    NSString *debugPortStr = env[@"CM_DEBUG_PORT"];
    uint16_t debugPort = (debugPortStr.length > 0) ? (uint16_t)debugPortStr.integerValue : 2222;

    if (debugHost.length > 0 && debugPin.length > 0) {
        [self.bonjour startDiscovery];
        [self logLine:[NSString stringWithFormat:@"[AUTO] Connecting via runtime env to %@:%u", debugHost, debugPort]];
        self.pendingHost = debugHost;
        self.pendingPort = debugPort;
        self.pendingDeviceName = debugHost;
        self.previewRequestedForCurrentSession = NO;
        self.userInitiatedDisconnect = NO;
        self.suppressNextDisconnectedError = NO;
        self.reconnectInProgress = NO;
        self.connectionAttemptGen++;
        self.connectionPhase = CMConnectionPhaseConnecting;
        self.connectionStep = CMConnectionStepWebSocket;
        self.connectionStartedAt = CACurrentMediaTime();
        [self forwardConnectionPhase:CMConnectionPhaseConnecting step:CMConnectionStepWebSocket];
        [self scheduleConnectionTimeoutForGen:self.connectionAttemptGen];
        [self.remoteController connectToHost:debugHost port:debugPort pin:debugPin];
    } else {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self.monitorViewController presentConnectionSheet];
            [self.monitorViewController attemptAutoConnectLastCameraIfEnabled];
        });
    }
}

- (void)handleAppDidBecomeActive {
    // P1-15: after returning from Settings (local network permission), retry browsing.
    if (self.bonjour.isSearching && CACurrentMediaTime() - self.lastBrowseAt > 1.0) {
        self.lastBrowseAt = CACurrentMediaTime();
        [self.bonjour startDiscovery];
    }
}

- (void)shutdownCleanly {
    if (_recordDiagWeStartedRecording && !_recordDiagStopped) {
        _recordDiagStopped = YES;
        [self logLine:@"[DIAG_SAFETY_STOP] shutdown_before_stop"];
        [self.remoteController stopRecording];
    }
    self.previewEpoch++;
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
         "mq(samples=%llu avg_ms=%.2f max_ms=%.2f) video_gap_ms=%.2f au(cnt=%llu avgB=%.0f maxB=%u maxPending=%u lastDropPending=%u lastDropB=%u) "
         "now(ssrc=%u seq=%d pt=%d)",
        (unsigned long long)hudCalls, hudAvgMs, hudMaxMs, mainLagMaxMs,
        (unsigned long long)p.totalMessages, (unsigned long long)p.readPropResp, (unsigned long long)p.propChanged,
        (unsigned long long)p.recordingStateMsgs, (unsigned long long)p.recordingFormatMsgs, (unsigned long long)p.otherPropMsgs,
        (unsigned long long)p.framesDroppedEvents, (unsigned long long)p.lastFramesDropped, (unsigned long long)p.sdpRequests,
        hist.length ? hist : @"-",
        (unsigned long long)m.ssrcChanges, (unsigned long long)m.payloadTypeChanges, (unsigned long long)m.seqResets,
        (unsigned long long)m.srtpFailCount, (unsigned long long)m.srtpReplayOldCount, (unsigned long long)m.sdpRenegotiations,
        (unsigned long long)m.decoderResets, (unsigned long long)m.bpDrops, (unsigned long long)m.enginePliSent,
        (unsigned long long)m.resChanges, (unsigned long long)m.mediaQueueSamples, m.mediaQueueWaitAvgMs, m.mediaQueueWaitMaxMs, m.videoArrivalGapMaxMs,
        (unsigned long long)m.auCount, avgAuBytes, m.maxAuBytes, m.maxPending, m.lastDropPending, m.lastDropAuBytes,
        m.lastSsrc, m.lastSeq, m.lastVideoPt];
    [self logLine:line];
    // P1-15: include platform self-check line in [DIAG] output alongside per-second buckets.
    [self logLine:CMVersionSelfCheckLine()];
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
    [self.monitorViewController updateReadOnlyProps:self.remoteController.readOnlyProps];
    if (_recDiagEnabled) {
        double ms = (CACurrentMediaTime() - diagT0) * 1000.0;
        @synchronized(self) {
            _diagHudCalls++;
            _diagHudTotalMs += ms;
            if (ms > _diagHudMaxMs) _diagHudMaxMs = ms;
        }
    }
}

#pragma mark - P1-1 Connection Phase / Step / Timeout / Cancel

- (BOOL)isConnectionInProgress {
    return (_connectionPhase == CMConnectionPhaseConnecting ||
            _connectionPhase == CMConnectionPhaseAuthenticating ||
            _connectionPhase == CMConnectionPhaseNegotiating);
}

- (void)forwardConnectionPhase:(CMConnectionPhase)phase step:(CMConnectionStep)step {
    NSString *host = self.pendingHost;
    uint16_t port = self.pendingPort;
    NSString *name = self.pendingDeviceName;
    CMMonitorViewController *vc = self.monitorViewController;
    dispatch_async(dispatch_get_main_queue(), ^{
        [vc updateConnectionPhase:phase step:step host:host port:port deviceName:name];
    });
}

- (void)scheduleConnectionTimeoutForGen:(uint64_t)gen {
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kCMConnectTimeoutSec * NSEC_PER_SEC)),
                   dispatch_get_main_queue(), ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        if (gen != s.connectionAttemptGen) return;
        if (![s isConnectionInProgress]) return;
        [s handleConnectionTimeout];
    });
}

- (void)handleConnectionTimeout {
    [self logLine:[NSString stringWithFormat:@"[CONN] timeout %.0fs host=%@", kCMConnectTimeoutSec, self.pendingHost ?: @"--"]];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelError category:@"CONN"
                                       message:[NSString stringWithFormat:@"Connection timeout (%.0fs) host=%@", kCMConnectTimeoutSec, self.pendingHost ?: @"--"]];
    self.connectionAttemptGen++;
    self.pinToRemember = nil;
    self.reconnectInProgress = NO;
    self.connectionPhase = CMConnectionPhaseError;
    self.connectionStep = CMConnectionStepNone;
    self.userInitiatedDisconnect = NO;
    self.suppressNextDisconnectedError = YES; // keep error banner; suppress follow-up Disconnected reset
    [self.remoteController disconnectCleanly:YES];

    NSString *reason = [self.lastProtocolErrorMessage isEqualToString:CML(@"conn.camera_busy")] ? self.lastProtocolErrorMessage : CML(@"conn.timeout");
    NSString *host = self.pendingHost;
    uint16_t port = self.pendingPort;
    NSString *name = self.pendingDeviceName;
    CMMonitorViewController *vc = self.monitorViewController;
    dispatch_async(dispatch_get_main_queue(), ^{
        [vc updateConnectionPhase:CMConnectionPhaseError step:CMConnectionStepNone host:host port:port deviceName:name];
        [vc notifyConnectionFailedWithReason:reason host:host port:port deviceName:name];
    });
}

- (void)handleCancelConnectionRequestFromVC:(CMMonitorViewController *)vc {
    [self logLine:@"[CONN] user cancelled connection"];
    self.connectionAttemptGen++;
    self.connectionPhase = CMConnectionPhaseIdle;
    self.connectionStep = CMConnectionStepNone;
    self.userInitiatedDisconnect = YES;
    self.suppressNextDisconnectedError = NO;
    self.reconnectInProgress = NO;
    self.pendingServiceKey = nil;
    self.pinToRemember = nil;
    self.pendingHost = nil;
    self.pendingDeviceName = nil;
    self.pendingPort = 2222;
    self.previewRequestedForCurrentSession = NO;
    [self.remoteController disconnectCleanly:YES];
    dispatch_async(dispatch_get_main_queue(), ^{
        [vc notifyConnectionCancelled];
        [self refreshHUD];
    });
}

- (void)handleStateUIChange:(CMSessionState)state
                     detail:(nullable NSString *)detail
                  authFailure:(BOOL)authFailure
       showDisconnectedError:(BOOL)showDisconnectedError {
    CMMonitorViewController *vc = self.monitorViewController;
    if (state == CMSessionStateConnected || state == CMSessionStatePreviewing) {
        // P1-1: auto close the connection sheet on success; reset to idle list state.
        [vc updateConnectionPhase:CMConnectionPhaseIdle
                             step:CMConnectionStepNone
                             host:self.pendingHost
                             port:self.pendingPort
                       deviceName:self.pendingDeviceName];
        [vc dismissConnectionSheet];
    } else if (state == CMSessionStateError) {
        if (authFailure) {
            [vc notifyPINAuthFailed:CML(@"conn.pin_invalid")];
        } else {
            [vc notifyConnectionFailedWithReason:(detail.length ? detail : CML(@"toast.conn_failed"))
                                            host:self.pendingHost
                                            port:self.pendingPort
                                      deviceName:self.pendingDeviceName];
        }
    } else if (state == CMSessionStateDisconnected && showDisconnectedError) {
        NSString *reason = detail.length ? detail
            : (self.lastProtocolErrorMessage.length ? self.lastProtocolErrorMessage : CML(@"toast.conn_failed"));
        [vc updateConnectionPhase:CMConnectionPhaseError step:CMConnectionStepNone
                             host:self.pendingHost port:self.pendingPort deviceName:self.pendingDeviceName];
        [vc presentConnectionSheet];
        [vc notifyConnectionFailedWithReason:reason
                                        host:self.pendingHost
                                        port:self.pendingPort
                                  deviceName:self.pendingDeviceName];
    }
    if (state == CMSessionStateConnected || state == CMSessionStatePreviewing || state == CMSessionStateDisconnected) {
        self.lastProtocolErrorMessage = nil;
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

- (void)updateEndpointIfNeeded:(CMDiscoveredCamera *)camera {
    if (self.latestSessionState != CMSessionStateReconnecting || !self.pendingServiceKey.length ||
        ![self.pendingServiceKey isEqualToString:camera.cameraKey] ||
        ![self.pendingHost isEqualToString:camera.host] || camera.port == self.pendingPort) return;
    [self logLine:[NSString stringWithFormat:@"[Bonjour] SRV changed %u -> %u", self.pendingPort, camera.port]];
    self.pendingPort = camera.port;
    [self.remoteController refreshPortForHost:camera.host port:camera.port];
}


- (void)bonjourDiscovery:(CMBonjourDiscovery *)discovery
        didUpdateCameras:(NSArray<CMDiscoveredCamera *> *)cameras {
    if (cameras.count > 0 && self.localNetworkHintShown) {
        self.localNetworkHintShown = NO;
        dispatch_async(dispatch_get_main_queue(), ^{
            [self.monitorViewController setLocalNetworkHintVisible:NO];
        });
    }
    NSMutableArray<CMDiscoveredCameraItem *> *items = [NSMutableArray arrayWithCapacity:cameras.count];
    for (CMDiscoveredCamera *cam in cameras) {
        CMDiscoveredCameraItem *item = [[CMDiscoveredCameraItem alloc] init];
        item.name = cam.displayName ?: cam.host;
        item.serviceKey = cam.cameraKey;
        item.modelName = cam.modelName;
        [self updateEndpointIfNeeded:cam];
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

- (void)bonjourDiscovery:(CMBonjourDiscovery *)discovery didFailWithError:(NSError *)error {
    NSString *msg = [NSString stringWithFormat:@"[BONJOUR] browse failed: %@ (%ld)",
                     error.localizedDescription ?: @"--", (long)error.code];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Bonjour" message:msg];
    // P1-15: iOS 14+ local-network permission denial -> show hint + Settings shortcut.
    if (CMLocalNetworkPermissionRequired()) {
        self.localNetworkHintShown = YES;
        dispatch_async(dispatch_get_main_queue(), ^{
            [self.monitorViewController setLocalNetworkHintVisible:YES];
        });
    }
}

// Control can connect without a media offer. Retry the preview only, never
// send a recording command. A cancelled or superseded session invalidates all work.
- (void)watchFirstFrame:(NSUInteger)epoch baseline:(uint64_t)baseline retry:(NSUInteger)retry {
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (retry ? 5 : 4) * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        CMSessionCoordinator *s = weakSelf;
        if (!s || epoch != s.previewEpoch || s.totalFramesRx != baseline || s.userInitiatedDisconnect ||
            s.remoteController.isSwitchingPreviewProfile ||
            (s.latestSessionState != CMSessionStateConnected && s.latestSessionState != CMSessionStatePreviewing)) return;
        if (retry == 2) {
            if (!s.retriedMissingStream && s.remoteController.autoReconnect &&
                !s.remoteController.cameraState.isRecording && !s.remoteController.cameraState.isRecordingPaused) {
                s.retriedMissingStream = YES;
                s.previewEpoch++;
                [s logLine:@"[PREVIEW] no frames after local retries; release once and refresh discovery"];
                [s.remoteController retryMissingStream];
                return;
            }
            [s logLine:@"[PREVIEW] first frame timeout"];
            s.lastProtocolErrorMessage = CML(@"conn.no_video");
            s.previewEpoch++;
            [s.remoteController disconnectCleanly:YES];
            return;
        }
        [s logLine:@"[PREVIEW] no first frame, retrying preview"];
        if (retry) [s.remoteController stopPreview];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 250 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
            if (epoch != s.previewEpoch || s.totalFramesRx != baseline || s.userInitiatedDisconnect) return;
            [s.remoteController startPreviewWithFPS:0 audioChannels:2];
            [s watchFirstFrame:epoch baseline:baseline retry:retry+1];
        });
    });
}

#pragma mark - CMRemoteControllerDelegate

- (void)remoteController:(CMRemoteController *)controller
          didChangeState:(CMSessionState)state
                  detail:(nullable NSString *)detail {
    self.latestSessionState = state;
    if (state != CMSessionStateConnected && state != CMSessionStatePreviewing) self.previewEpoch++;
    NSString *msg = [NSString stringWithFormat:@"[SESSION] state=%ld(%@) detail=%@",
                     (long)state, CMSessionStateName(state), detail ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo category:@"Session" message:msg];

    BOOL authFailure = CMDidAuthFailWithDetail(detail);
    BOOL wasUserInitiated = self.userInitiatedDisconnect;
    BOOL wasSuppressed = self.suppressNextDisconnectedError;
    BOOL showDisconnectedError = NO;

    if (state == CMSessionStateConnecting) {
        if (!self.reconnectInProgress && self.pendingHost.length > 0) {
            self.connectionPhase = CMConnectionPhaseConnecting;
            if (self.connectionStep == CMConnectionStepNone) self.connectionStep = CMConnectionStepWebSocket;
            [self forwardConnectionPhase:CMConnectionPhaseConnecting step:self.connectionStep];
        }
    } else if (state == CMSessionStateAuthenticating) {
        if (!self.reconnectInProgress) {
            self.connectionPhase = CMConnectionPhaseAuthenticating;
            self.connectionStep = CMConnectionStepHello;
            [self forwardConnectionPhase:CMConnectionPhaseAuthenticating step:CMConnectionStepHello];
        }
    } else if (state == CMSessionStateNegotiating) {
        if (!self.reconnectInProgress) {
            self.connectionPhase = CMConnectionPhaseNegotiating;
            self.connectionStep = CMConnectionStepSDP;
            [self forwardConnectionPhase:CMConnectionPhaseNegotiating step:CMConnectionStepSDP];
        }
    } else if (state == CMSessionStateConnected) {
        if (self.pendingHost.length && self.pinToRemember.length) {
            [CMConnectionSheetView savePIN:self.pinToRemember forHost:self.pendingHost];
            self.pinToRemember = nil;
        }
        [[NSUserDefaults standardUserDefaults] setObject:self.pendingServiceKey forKey:@"CM_LastServiceKey"];
        self.reconnectAttempt = 0;
        self.reconnectInProgress = NO;
        self.connectionAttemptGen++;
        self.connectionPhase = CMConnectionPhaseIdle;
        self.connectionStep = CMConnectionStepNone;
        if (self.pendingHost.length > 0) {
            [CMPreferences saveLastCameraHost:self.pendingHost
                                         port:self.pendingPort
                                   deviceName:(controller.cameraState.deviceName ?: self.pendingDeviceName)
                                    modelName:controller.cameraState.modelName];
        }
        if (!self.previewRequestedForCurrentSession) {
            self.previewRequestedForCurrentSession = YES;
            [self logLine:@"[SESSION] Connected -> requesting preview stream per profile"];
            [controller startPreviewWithFPS:0 audioChannels:2];
            [self watchFirstFrame:++self.previewEpoch baseline:self.totalFramesRx retry:0];

            if ([[NSProcessInfo processInfo].environment[@"CM_DEBUG_VERIFY_LENS_ZOOM"] isEqualToString:@"1"]) {
                [self scheduleLensAndZoomVerification];
            } else if ([[NSProcessInfo processInfo].environment[@"CM_DEBUG_VERIFY_V042"] isEqualToString:@"1"]) {
                [self scheduleV042Verification];
            }
        }
    } else if (state == CMSessionStatePreviewing) {
        self.connectionAttemptGen++;
        self.connectionPhase = CMConnectionPhaseIdle;
        self.connectionStep = CMConnectionStepNone;
        if (self.pendingHost.length > 0) {
            [CMPreferences saveLastCameraHost:self.pendingHost
                                         port:self.pendingPort
                                   deviceName:(controller.cameraState.deviceName ?: self.pendingDeviceName)
                                    modelName:controller.cameraState.modelName];
        }
    } else if (state == CMSessionStateReconnecting) {
        self.reconnectAttempt++;
        for (CMDiscoveredCamera *cam in self.bonjour.cameras) [self updateEndpointIfNeeded:cam];
        if (self.reconnectAttempt == 1 || self.reconnectAttempt % 3 == 0) [self.bonjour startDiscovery];
        if (self.pendingServiceKey.length) [self.bonjour requestFreshRecord:self.pendingServiceKey];
        self.previewRequestedForCurrentSession = NO;
        self.reconnectInProgress = YES;
        [self resetAudioMeter];
    } else if (state == CMSessionStateError) {
        self.pinToRemember = nil;
        self.connectionAttemptGen++;
        self.connectionPhase = CMConnectionPhaseError;
        self.connectionStep = CMConnectionStepNone;
        self.suppressNextDisconnectedError = YES; // Error UI (PIN modal or banner) shown right after
        self.reconnectInProgress = NO;
        self.userInitiatedDisconnect = NO;
    } else if (state == CMSessionStateDisconnected) {
        self.pinToRemember = nil;
        self.previewRequestedForCurrentSession = NO;
        [self resetAudioMeter];
        if (wasUserInitiated) {
            self.userInitiatedDisconnect = NO;
            self.suppressNextDisconnectedError = NO;
            self.reconnectInProgress = NO;
            if (!authFailure) {
                self.connectionPhase = CMConnectionPhaseIdle;
                self.connectionStep = CMConnectionStepNone;
                [self forwardConnectionPhase:CMConnectionPhaseIdle step:CMConnectionStepNone];
            }
        } else if (wasSuppressed) {
            self.suppressNextDisconnectedError = NO;
            self.reconnectInProgress = NO;
        } else {
            self.reconnectInProgress = NO;
            self.connectionPhase = CMConnectionPhaseError;
            self.connectionStep = CMConnectionStepNone;
            showDisconnectedError = YES;
        }
    }

    dispatch_async(dispatch_get_main_queue(), ^{
        [self handleStateUIChange:state detail:detail authFailure:authFailure showDisconnectedError:showDisconnectedError];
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
    if (message.length > 0) self.lastProtocolErrorMessage = errorCode == -101 ? CML(@"conn.camera_busy") : message;
    NSString *msg = [NSString stringWithFormat:@"[PROTO_ERR] code=%d msg=%@", errorCode, message ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Protocol" message:msg];
}

- (void)remoteController:(CMRemoteController *)controller
    didFailWriteProperty:(cm_pb_property_id_t)propertyId
              statusCode:(int32_t)statusCode
                  reason:(NSString *)reason {
    // Legacy callback kept for logging compatibility only; UI consumes didFailWriteWithInfo: once.
    self.writeFailCount++;
    NSString *msg = [NSString stringWithFormat:@"[WRITE_FAIL] prop=%d code=%d reason=%@",
                     (int)propertyId, statusCode, reason ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Control" message:msg];
}

- (void)remoteController:(CMRemoteController *)controller didFailWriteWithInfo:(CMWriteFailureInfo *)info {
    NSString *msg = [NSString stringWithFormat:@"[WRITE_FAIL_INFO] prop=%d key=%@ target=%@ range=[%@,%@] err=%ld status=%d reason=%@",
                     (int)info.propertyId, info.paramKey ?: @"--",
                     info.targetValue ? info.targetValue : @"--",
                     info.rangeMin ? info.rangeMin : @"--",
                     info.rangeMax ? info.rangeMax : @"--",
                     (long)info.errorCode, info.statusCode, info.reason ?: @""];
    [self logLine:msg];
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelWarn category:@"Control" message:msg];
    CMWriteFailureInfo *copyInfo = info;
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController updateReadOnlyProps:self.remoteController.readOnlyProps];
        [self.monitorViewController notifyParameterWriteFailedWithInfo:copyInfo];
        [self refreshHUD];
        [self publishDiagnosticSnapshot];
    });
}

#pragma mark - CMZoomControllerDelegate

- (void)zoomControllerDidUpdateState:(CMZoomController *)controller {
    BOOL authoritative = controller.isTargetAuthoritative;
    float minZ = controller.effectiveMinGlobalZoom;
    float maxZ = controller.effectiveMaxGlobalZoom;
    BOOL locked = controller.isLensLocked;
    dispatch_async(dispatch_get_main_queue(), ^{
        [self.monitorViewController setLensLocked:locked];
        [self.monitorViewController setZoomTargetAuthoritative:authoritative minGlobalZoom:minZ maxGlobalZoom:maxZ];
        [self refreshHUD];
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
    self.lastBrowseAt = CACurrentMediaTime();
    [self.bonjour startDiscovery];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
        didRequestConnectHost:(NSString *)host
                         port:(uint16_t)port
                   deviceName:(nullable NSString *)deviceName
                          pin:(nullable NSString *)pin {
    // P1-1: idempotent while a connection attempt is in progress.
    if ([self isConnectionInProgress]) {
        [self logLine:@"[CONN] connect ignored (already in progress)"];
        return;
    }
    self.retriedMissingStream = NO;
    self.pendingServiceKey = nil;
    self.pinToRemember = nil;
    self.lastProtocolErrorMessage = nil;
    for (CMDiscoveredCamera *cam in self.bonjour.cameras) {
        if (![cam.host isEqualToString:host] || cam.isManual) continue;
        // A scan may have completed while the user was entering the PIN.
        if (cam.port == port || [cam.displayName isEqualToString:deviceName]) {
            self.pendingServiceKey = cam.cameraKey;
            port = cam.port;
            break;
        }
    }
    self.pendingHost = host;
    self.pendingPort = port ?: 2222;
    self.pendingDeviceName = deviceName ?: host;
    self.userInitiatedDisconnect = NO;
    self.suppressNextDisconnectedError = NO;
    self.reconnectInProgress = NO;

    NSString *effectivePin = pin;
    if (effectivePin.length == 0) {
        effectivePin = [CMConnectionSheetView savedPINForHost:host];
    }
    if (effectivePin.length == 0) {
        [vc promptForPINOnHost:host port:self.pendingPort deviceName:self.pendingDeviceName errorMessage:nil];
        return;
    }

    self.pinToRemember = effectivePin;
    [[CMDiagnosticLogger sharedLogger] logLevel:CMDiagLogLevelInfo category:@"COMPAT" message:CMVersionSelfCheckLine()];
    self.previewRequestedForCurrentSession = NO;
    self.connectionAttemptGen++;
    self.connectionPhase = CMConnectionPhaseConnecting;
    self.connectionStep = CMConnectionStepWebSocket;
    self.connectionStartedAt = CACurrentMediaTime();
    [self forwardConnectionPhase:CMConnectionPhaseConnecting step:CMConnectionStepWebSocket];
    [self scheduleConnectionTimeoutForGen:self.connectionAttemptGen];
    [self.remoteController connectToHost:host port:self.pendingPort pin:effectivePin];
}

- (void)monitorViewControllerDidRequestDisconnect:(CMMonitorViewController *)vc {
    self.previewEpoch++;
    self.connectionAttemptGen++;
    self.userInitiatedDisconnect = YES;
    self.suppressNextDisconnectedError = NO;
    self.reconnectInProgress = NO;
    self.previewRequestedForCurrentSession = NO;
    self.connectionPhase = CMConnectionPhaseIdle;
    self.connectionStep = CMConnectionStepNone;
    self.pendingHost = nil;
    self.pendingServiceKey = nil;
    self.pinToRemember = nil;
    [self.remoteController disconnectCleanly:YES];
    [self.bonjour startDiscovery];
    [self logLine:@"[CONN] released controller by user request"];
}

- (void)monitorViewControllerDidRequestCancelConnection:(CMMonitorViewController *)vc {
    [self handleCancelConnectionRequestFromVC:vc];
}

- (void)monitorViewControllerDidToggleRecord:(CMMonitorViewController *)vc {
    [self monitorViewController:vc setRecording:!self.remoteController.cameraState.isRecording];
}

- (void)monitorViewController:(CMMonitorViewController *)vc setRecording:(BOOL)recording {
    // A change on the camera during a hold must never invert the requested action.
    if (self.remoteController.cameraState.isRecording == recording) return;
    if (!recording) {
        [self.remoteController stopRecording];
    } else {
        [self.remoteController startRecordingWithDimScreen:NO];
    }
}

// P1-7: legacy path no longer guesses Shutter units (continuous/final go through named setters).
- (void)monitorViewController:(CMMonitorViewController *)vc
         didChangeCameraParam:(CMTopParamSlot)slot
                        value:(double)value {
    switch (slot) {
        case CMTopParamSlotISO:
            [self.remoteController setISO:(uint32_t)llround(value) isAuto:NO final:YES];
            break;
        case CMTopParamSlotWB:
            [self.remoteController setWhiteBalanceKelvin:(uint32_t)llround(value) isAuto:NO final:YES];
            break;
        case CMTopParamSlotFPS:
            [self.remoteController setFrameRateNum:(uint32_t)llround(value) den:1];
            break;
        default:
            break;
    }
}

- (void)monitorViewController:(CMMonitorViewController *)vc
                     didSetISO:(uint32_t)iso
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal {
    [self.remoteController setISO:iso isAuto:isAuto final:isFinal];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
        didSetShutterSpeedDen:(uint32_t)den
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal {
    [self.remoteController setShutterSpeedDenominator:den isAuto:isAuto final:isFinal];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
           didSetShutterAngle:(float)angleDegrees
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal {
    [self.remoteController setShutterAngle:angleDegrees isAuto:isAuto final:isFinal];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
   didSetWhiteBalanceKelvin:(uint32_t)kelvin
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal {
    [self.remoteController setWhiteBalanceKelvin:kelvin isAuto:isAuto final:isFinal];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
                    didSetTint:(int32_t)tint
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal {
    [self.remoteController setTint:tint isAuto:isAuto final:isFinal];
}

- (void)monitorViewController:(CMMonitorViewController *)vc
        didToggleAutoForParam:(CMTopParamSlot)slot
                       isAuto:(BOOL)isAuto {
    CMCameraState *st = self.remoteController.cameraState;
    switch (slot) {
        case CMTopParamSlotISO:
            [self.remoteController setISO:(st.iso > 0 ? st.iso : (st.isoMin > 0 ? st.isoMin : 100))
                                    isAuto:isAuto
                                     final:YES];
            break;
        case CMTopParamSlotShutter: {
            CMShutterDisplayMode mode = st.shutterDisplayMode;
            if (mode == CMShutterDisplayModeAngle) {
                float angle = st.shutterAngle > 0.1f ? st.shutterAngle : 180.0f;
                [self.remoteController setShutterAngle:angle isAuto:isAuto final:YES];
            } else {
                uint32_t den = st.shutterSpeedDen > 0 ? st.shutterSpeedDen : 60;
                [self.remoteController setShutterSpeedDenominator:den isAuto:isAuto final:YES];
            }
            break;
        }
        case CMTopParamSlotWB:
            [self.remoteController setWhiteBalanceKelvin:(st.whiteBalanceKelvin > 0 ? st.whiteBalanceKelvin : 5600)
                                                  isAuto:isAuto
                                                   final:YES];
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

- (void)monitorViewControllerDidRequestFinishZoomInteraction:(CMMonitorViewController *)vc {
    CMZoomController *zc = self.remoteController.zoomController;
    if (zc.isInteracting) {
        [self.remoteController endZoomInteractionWithFinalGlobalZoom:zc.userTargetGlobalZoom];
    }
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

- (void)monitorViewController:(CMMonitorViewController *)vc didRequestSetStabilizationLevel:(int32_t)level {
    [self.remoteController setStabilizationLevel:level];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didRequestSetAperture:(float)aperture {
    [self.remoteController setAperture:aperture];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didRequestSetLightEnabled:(BOOL)enabled value:(uint32_t)value {
    [self.remoteController setTorchEnabled:enabled level:value];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didRequestSetAutoExposurePreference:(int32_t)pref {
    [self.remoteController setAutoExposurePreference:pref];
}

- (void)scheduleLensAndZoomVerification {
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        CMCameraState *st = s.remoteController.cameraState;
        NSMutableArray<NSString *> *desc = [NSMutableArray array];
        for (CMCameraLens *l in st.availableLenses) {
            [desc addObject:[NSString stringWithFormat:@"%@(%@,front=%d,opt=%.1fx,z=%.2f..%.2f,local=%d)",
                             l.cameraId, l.displayName, l.isFront ? 1 : 0,
                             l.opticalZoomFactor, l.globalMinZoomFactor, l.globalMaxZoomFactor,
                             l.usesLocalZoomScale ? 1 : 0]];
        }
        [s logLine:[NSString stringWithFormat:@"[LENS_TEST] lenses=%@ | stops=%@ | active=%@(front=%d) zoom=%.2fx raw=%.2fx range=%.2f..%.2f",
                    [desc componentsJoinedByString:@", "],
                    [st.rearOpticalZoomStops componentsJoinedByString:@"/"],
                    st.activeCameraId ?: @"", st.isFrontCameraActive ? 1 : 0,
                    st.globalZoomFactor, st.zoomFactor, st.currentZoomMin, st.currentZoomMax]];

        // Helper to log current cameraId + global zoom + raw protocol zoom + writeFailCount
        void (^logZoomStep)(NSString *tag, float target) = ^(NSString *tag, float target) {
            CMCameraState *cur = s.remoteController.cameraState;
            CMZoomController *zc = s.remoteController.zoomController;
            [s logLine:[NSString stringWithFormat:@"[%@] target=%.2fx -> actual=%.2fx (raw=%.2fx) active=%@ front=%d locked=%d eq=%umm writeFails=%ld",
                        tag, target, cur.globalZoomFactor, cur.zoomFactor, cur.activeCameraId ?: @"",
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
        // Extended RAPID_DRAG observation past the 2.5s post-switch retry window so convergence/rollback is unambiguous.
        void (^logRapidState)(NSString *phase) = ^(NSString *phase) {
            CMCameraState *cur = s.remoteController.cameraState;
            CMZoomController *zc = s.remoteController.zoomController;
            [s logLine:[NSString stringWithFormat:@"[RAPID_DRAG_STATE:%@] target=1.25x actual=%.2fx raw=%.2fx active=%@ machine=%ld pending=%.2fx hasPending=%d settling=%d inFlight=%d userTarget=%.2fx writeFails=%ld",
                        phase, cur.globalZoomFactor, cur.zoomFactor, cur.activeCameraId ?: @"",
                        (long)zc.machineState, zc.pendingTargetGlobalZoom,
                        zc.hasPendingTarget ? 1 : 0, zc.isSettling ? 1 : 0,
                        zc.hasInFlightZoomWrite ? 1 : 0, zc.userTargetGlobalZoom,
                        (long)s.writeFailCount]];
        };
        const double rapidObs[] = {1.3, 2.2, 2.6, 3.0, 3.6, 4.2};
        for (size_t oi = 0; oi < sizeof(rapidObs) / sizeof(rapidObs[0]); oi++) {
            double obsT = t + rapidObs[oi];
            NSString *phase = [NSString stringWithFormat:@"+%.1fs", rapidObs[oi]];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(obsT * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
                logRapidState(phase);
            });
        }
        t += 4.6; // Keep next case from preempting the extended RAPID_DRAG observation.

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

- (void)monitorViewController:(CMMonitorViewController *)vc didChangeFocusNormalized:(float)focusValue final:(BOOL)isFinal {
    [self.remoteController setFocusValue:focusValue isAuto:NO final:isFinal];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAutoFocus:(BOOL)autoFocus {
    [self.remoteController setFocusValue:self.remoteController.cameraState.focusValue isAuto:autoFocus final:YES];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAudioMute:(BOOL)muted {
    [self.webrtcEngine setAudioMuted:muted];
    [self logLine:[NSString stringWithFormat:@"[AUDIO] mute=%d", muted ? 1 : 0]];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didChangeMonitorVolume:(float)volume {
    [self.webrtcEngine setMonitorVolume:volume];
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
    [self.remoteController setShutterSpeedDenominator:den isAuto:NO final:YES];
}

- (void)monitorViewController:(CMMonitorViewController *)vc didSelectShutterAngle:(float)angleDegrees {
    [self.remoteController setShutterAngle:angleDegrees isAuto:NO final:YES];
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
                    st.activeCameraId ?: @"", st.globalZoomFactor]];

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
                        c.globalZoomFactor, c.activeCameraId ?: @"", (long)s.writeFailCount]];
            [s.remoteController jumpToGlobalZoom:1.0f];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(26 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_ZOOM_UP] target=1.00x -> actual=%.2fx active=%@ writeFails=%ld",
                        c.globalZoomFactor, c.activeCameraId ?: @"", (long)s.writeFailCount]];
        });

        // Phase 3: Shutter Angle <-> Speed dual-mode + restore
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(27 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            [s.remoteController setShutterDisplayMode:CMShutterDisplayModeAngle];
            [s.remoteController setShutterAngle:180.0f isAuto:NO final:YES];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(29 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_SHUTTER_ANGLE] target=180deg -> formatted=%@ speedDen=%u angle=%.1f auto=%d",
                        c.formattedShutter ?: @"", c.shutterSpeedDen, c.shutterAngle, c.shutterAuto ? 1 : 0]];
            [s.remoteController setShutterDisplayMode:CMShutterDisplayModeSpeed];
            [s.remoteController setShutterSpeedDenominator:120 isAuto:NO final:YES];
        });
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(31 * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
            CMCameraState *c = s.remoteController.cameraState;
            [s logLine:[NSString stringWithFormat:@"[V042_SHUTTER_SPEED] target=1/120 -> formatted=%@ speedDen=%u angle=%.1f auto=%d",
                        c.formattedShutter ?: @"", c.shutterSpeedDen, c.shutterAngle, c.shutterAuto ? 1 : 0]];
            // Restore original shutter
            [s.remoteController setShutterDisplayMode:origShutterMode];
            [s.remoteController setShutterSpeedDenominator:origShutterDen isAuto:origShutterAuto final:YES];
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
                        c.activeCameraId ?: @"", c.globalZoomFactor, (long)s.writeFailCount]];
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
