//
//  CMDiagnosticLogger.m
//  CineMonitor
//

#import "CMDiagnosticLogger.h"
#import "CMLocalization.h"
#import "CMCompatibility.h"
#import <UIKit/UIKit.h>
#import <os/lock.h>
#import <mach/mach.h>
#import <sys/utsname.h>
#import <unistd.h>

static const NSUInteger kCMMaxDiagnosticLogEntries = 500;

@implementation CMDiagnosticSnapshot

- (instancetype)init {
    self = [super init];
    if (self) {
        _protocolPath = @"Blackmagic Remote WS + WebRTC";
        _codecPath = @"HEVC (FFmpeg NEON) + Opus";
        _cameraName = @"--";
        _cameraModel = @"--";
        _cameraHost = @"--";
        _appVersion = CMAppVersionString();
        _sessionStateText = @"Idle";

        _videoCodec = @"--";
        _decodeBackend = CMDecodeBackendNone;
        _videoDecoderName = @"";
        _videoDecoderSoftware = NO;
        _videoDecoderHardwareAccelerated = NO;
        _videoProfile = @"";
        _audioCodecName = @"Opus";
        _audioSampleRate = 48000;
        _audioChannels = 2;
        _supportedVideoCodecs = @[];
        _colorSpace = 0;
        _colorSpaceText = @"Rec.709";
        _isOpenGate = NO;

        long pageSize = sysconf(_SC_PAGESIZE);
        if (pageSize <= 0) pageSize = 4096;
        _osVersion = CMOSVersionString();
        _osBuild = CMOSBuildString();
        _deviceModel = CMDeviceModelString();
        _sdkInt = CMMajorSystemVersion();
        _pageSizeBytes = (NSInteger)pageSize;
        _is16KbPageDevice = (pageSize >= 16384);
        _targetSdk = 0;
        _backNavigationPath = @"UIKeyCommand Escape / 单窗生命周期";
        _foregroundServiceMode = @"audio background mode";
        _lifecyclePath = @"Legacy AppDelegate UIWindow";
        _safeAreaActive = NO;
        _capabilities = CMCapabilitiesString();
        _localNetworkHintShown = NO;
    }
    return self;
}

- (id)copyWithZone:(NSZone *)zone {
    CMDiagnosticSnapshot *c = [[CMDiagnosticSnapshot allocWithZone:zone] init];
    // Protocol / codec identity
    c.protocolPath = self.protocolPath;
    c.codecPath = self.codecPath;
    c.cameraName = self.cameraName;
    c.cameraModel = self.cameraModel;
    c.cameraHost = self.cameraHost;
    c.appVersion = self.appVersion;
    c.sessionStateText = self.sessionStateText;
    // P2-1 decode telemetry
    c.videoCodec = self.videoCodec;
    c.decodeBackend = self.decodeBackend;
    c.videoDecoderName = self.videoDecoderName;
    c.videoDecoderSoftware = self.videoDecoderSoftware;
    c.videoDecoderHardwareAccelerated = self.videoDecoderHardwareAccelerated;
    c.videoProfile = self.videoProfile;
    c.audioCodecName = self.audioCodecName;
    c.audioSampleRate = self.audioSampleRate;
    c.audioChannels = self.audioChannels;
    c.supportedVideoCodecs = self.supportedVideoCodecs;
    c.colorSpace = self.colorSpace;
    c.colorSpaceText = self.colorSpaceText;
    c.isOpenGate = self.isOpenGate;
    // Stream / pipeline
    c.videoWidth = self.videoWidth;
    c.videoHeight = self.videoHeight;
    c.effectiveFPS = self.effectiveFPS;
    c.bitrateMbps = self.bitrateMbps;
    c.rttMs = self.rttMs;
    c.udpPacketsRx = self.udpPacketsRx;
    c.srtpOk = self.srtpOk;
    c.srtpFail = self.srtpFail;
    c.rtpVideoRx = self.rtpVideoRx;
    c.rtpSeqGaps = self.rtpSeqGaps;
    c.rtpReordered = self.rtpReordered;
    c.rtpDuplicates = self.rtpDuplicates;
    c.auAssembledOk = self.auAssembledOk;
    c.auDroppedIncomplete = self.auDroppedIncomplete;
    c.auDroppedWaitingIrap = self.auDroppedWaitingIrap;
    c.auDroppedBackpressure = self.auDroppedBackpressure;
    c.hevcFramesSent = self.hevcFramesSent;
    c.hevcFramesOut = self.hevcFramesOut;
    c.hevcFramesCorrupt = self.hevcFramesCorrupt;
    c.hevcDecodeAvgMs = self.hevcDecodeAvgMs;
    c.hevcDecodeP95Ms = self.hevcDecodeP95Ms;
    c.hevcDecodeMaxMs = self.hevcDecodeMaxMs;
    c.metalRenderAvgMs = self.metalRenderAvgMs;
    c.pliSentCount = self.pliSentCount;
    c.audioFramesRx = self.audioFramesRx;
    c.audioUnderruns = self.audioUnderruns;
    c.audioOverruns = self.audioOverruns;
    // P1-15 platform self-check
    c.osVersion = self.osVersion;
    c.osBuild = self.osBuild;
    c.deviceModel = self.deviceModel;
    c.sdkInt = self.sdkInt;
    c.pageSizeBytes = self.pageSizeBytes;
    c.is16KbPageDevice = self.is16KbPageDevice;
    c.targetSdk = self.targetSdk;
    c.backNavigationPath = self.backNavigationPath;
    c.foregroundServiceMode = self.foregroundServiceMode;
    c.lifecyclePath = self.lifecyclePath;
    c.safeAreaActive = self.safeAreaActive;
    c.capabilities = self.capabilities;
    c.localNetworkHintShown = self.localNetworkHintShown;
    return c;
}

@end

@implementation CMDiagnosticLogger {
    os_unfair_lock _lock;
    NSMutableArray<NSString *> *_ringBuffer;
    CMDiagnosticSnapshot *_snapshot;
    NSDateFormatter *_timeFormatter;
    NSRegularExpression *_secretRegex;
}

+ (instancetype)sharedLogger {
    static CMDiagnosticLogger *sInstance = nil;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        sInstance = [[CMDiagnosticLogger alloc] init];
    });
    return sInstance;
}

- (instancetype)init {
    self = [super init];
    if (!self) return nil;
    _lock = OS_UNFAIR_LOCK_INIT;
    _ringBuffer = [NSMutableArray arrayWithCapacity:kCMMaxDiagnosticLogEntries];
    _snapshot = [[CMDiagnosticSnapshot alloc] init];

    _timeFormatter = [[NSDateFormatter alloc] init];
    _timeFormatter.dateFormat = @"HH:mm:ss.SSS";

    // Automatically redact any pin/password/token/secret key-value pairs
    _secretRegex = [NSRegularExpression regularExpressionWithPattern:@"(?i)(pin|password|passwd|token|secret|challenge_resp)\\s*[:=]\\s*[^\\s,;}\"']+"
                                                             options:0
                                                               error:nil];
    return self;
}

- (NSString *)sanitizeMessage:(NSString *)raw {
    if (raw.length == 0 || !_secretRegex) return raw ?: @"";
    return [_secretRegex stringByReplacingMatchesInString:raw
                                                  options:0
                                                    range:NSMakeRange(0, raw.length)
                                             withTemplate:@"$1=[REDACTED]"];
}

- (void)logLevel:(CMDiagLogLevel)level category:(NSString *)category message:(NSString *)message {
    NSString *lvl = (level == CMDiagLogLevelError) ? @"ERR" : (level == CMDiagLogLevelWarn ? @"WRN" : @"INF");
    NSString *safeMsg = [self sanitizeMessage:message];

    os_unfair_lock_lock(&_lock);
    NSString *ts = [_timeFormatter stringFromDate:[NSDate date]];
    NSString *line = [NSString stringWithFormat:@"[%@][%@][%@] %@", ts, lvl, (category ?: @"APP"), safeMsg];
    if (_ringBuffer.count >= kCMMaxDiagnosticLogEntries) {
        [_ringBuffer removeObjectAtIndex:0];
    }
    [_ringBuffer addObject:line];
    os_unfair_lock_unlock(&_lock);
}

- (void)updateSnapshot:(CMDiagnosticSnapshot *)snapshot {
    if (!snapshot) return;
    CMDiagnosticSnapshot *copy = [snapshot copy];
    os_unfair_lock_lock(&_lock);
    double prevMetalMs = _snapshot.metalRenderAvgMs;
    _snapshot = copy;
    if (_snapshot.metalRenderAvgMs <= 0.001 && prevMetalMs > 0.0) {
        _snapshot.metalRenderAvgMs = prevMetalMs;
    }
    os_unfair_lock_unlock(&_lock);
}

- (void)recordMetalRenderAvgMs:(double)avgMs {
    os_unfair_lock_lock(&_lock);
    _snapshot.metalRenderAvgMs = avgMs;
    os_unfair_lock_unlock(&_lock);
}

- (CMDiagnosticSnapshot *)currentSnapshot {
    os_unfair_lock_lock(&_lock);
    CMDiagnosticSnapshot *copy = [_snapshot copy];
    os_unfair_lock_unlock(&_lock);
    return copy;
}

- (NSArray<NSString *> *)allLogLines {
    os_unfair_lock_lock(&_lock);
    NSArray<NSString *> *lines = [_ringBuffer copy];
    os_unfair_lock_unlock(&_lock);
    return lines;
}

- (void)clearLogs {
    os_unfair_lock_lock(&_lock);
    [_ringBuffer removeAllObjects];
    os_unfair_lock_unlock(&_lock);
}

#pragma mark - System Telemetry

+ (NSString *)hardwareModelIdentifier {
    struct utsname sysInfo;
    uname(&sysInfo);
    return [NSString stringWithUTF8String:sysInfo.machine] ?: @"iPad";
}

+ (double)currentMemoryRSSMB {
    struct mach_task_basic_info info;
    mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
    kern_return_t kr = task_info(mach_task_self(), MACH_TASK_BASIC_INFO, (task_info_t)&info, &count);
    if (kr != KERN_SUCCESS) return 0.0;
    return (double)info.resident_size / (1024.0 * 1024.0);
}

+ (double)currentProcessCPUPercent {
    thread_act_array_t threadList = NULL;
    mach_msg_type_number_t threadCount = 0;
    if (task_threads(mach_task_self(), &threadList, &threadCount) != KERN_SUCCESS) {
        return 0.0;
    }
    double totalCPU = 0.0;
    for (mach_msg_type_number_t i = 0; i < threadCount; i++) {
        thread_basic_info_data_t tInfo;
        mach_msg_type_number_t tCount = THREAD_BASIC_INFO_COUNT;
        if (thread_info(threadList[i], THREAD_BASIC_INFO, (thread_info_t)&tInfo, &tCount) == KERN_SUCCESS) {
            if (!(tInfo.flags & TH_FLAGS_IDLE)) {
                totalCPU += ((double)tInfo.cpu_usage / (double)TH_USAGE_SCALE) * 100.0;
            }
        }
    }
    vm_deallocate(mach_task_self(), (vm_address_t)threadList, threadCount * sizeof(thread_t));
    return totalCPU;
}

#pragma mark - Formatted Report

- (NSString *)generateFormattedReport {
    CMDiagnosticSnapshot *s = [self currentSnapshot];
    NSArray<NSString *> *logs = [self allLogLines];

    NSDictionary *info = [NSBundle mainBundle].infoDictionary;
    NSString *ver = info[@"CFBundleShortVersionString"] ?: @"0.4.5";
    NSString *build = info[@"CFBundleVersion"] ?: @"9";
    NSString *hw = [CMDiagnosticLogger hardwareModelIdentifier];
    NSString *sysVer = [UIDevice currentDevice].systemVersion ?: @"10.3.3";
    double rssMB = [CMDiagnosticLogger currentMemoryRSSMB];
    double cpuPct = [CMDiagnosticLogger currentProcessCPUPercent];
    NSString *supportedCodecs = (s.supportedVideoCodecs.count > 0)
        ? [s.supportedVideoCodecs componentsJoinedByString:@","] : @"--";

    BOOL isZH = ([CMLocalization currentLanguage] == CMAppLanguageSimplifiedChinese);
    NSMutableString *out = [NSMutableString stringWithCapacity:6144];

    // Contract §9.1: [DIAG] header line first in the report.
    [out appendFormat:@"[DIAG] app=%@ build=%@ ios=%@ lifecycle=Legacy decode=%@ backend=%@\n",
     ver, build, sysVer, s.videoCodec ?: @"--", CMDecodeBackendString(s.decodeBackend)];

    if (isZH) {
        [out appendString:@"=== CineMonitor 专业监看诊断报告 ===\n"];
        [out appendFormat:@"应用版本：v%@ (Build %@)\n", ver, build];
        [out appendFormat:@"设备信息：%@ · iOS %@\n", hw, sysVer];
        [out appendFormat:@"系统资源：RSS 内存 %.1f MB · 进程 CPU %.1f%%\n", rssMB, cpuPct];
        [out appendFormat:@"连接状态：%@ · 相机：%@ (%@)\n", s.sessionStateText, s.cameraName, s.cameraHost];
        [out appendFormat:@"相机型号：%@\n", s.cameraModel ?: @"--"];
        [out appendFormat:@"协议与编解码：%@ | %@\n", s.protocolPath, s.codecPath];
        [out appendString:@"\n--- 解码路径 ---\n"];
        [out appendFormat:@"videoCodec=%@\n", s.videoCodec ?: @"--"];
        [out appendFormat:@"decodeBackend=%@\n", CMDecodeBackendString(s.decodeBackend)];
        [out appendFormat:@"videoDecoderName=%@\n", s.videoDecoderName.length ? s.videoDecoderName : @"--"];
        [out appendFormat:@"videoDecoderSoftware=%@\n", s.videoDecoderSoftware ? @"YES" : @"NO"];
        [out appendFormat:@"videoDecoderHardwareAccelerated=%@\n", s.videoDecoderHardwareAccelerated ? @"YES" : @"NO"];
        [out appendFormat:@"videoProfile=%@\n", s.videoProfile.length ? s.videoProfile : @"--"];
        [out appendFormat:@"supportedVideoCodecs=%@\n", supportedCodecs];
        [out appendFormat:@"audioCodecName=%@\n", s.audioCodecName ?: @"--"];
        [out appendFormat:@"audioSampleRate=%ld\n", (long)s.audioSampleRate];
        [out appendFormat:@"audioChannels=%ld\n", (long)s.audioChannels];
        [out appendFormat:@"colorSpace=%ld\n", (long)s.colorSpace];
        [out appendFormat:@"colorSpaceText=%@\n", s.colorSpaceText ?: @"--"];
        [out appendFormat:@"isOpenGate=%@\n", s.isOpenGate ? @"YES" : @"NO"];
        [out appendString:@"\n--- 平台与兼容 ---\n"];
        [out appendFormat:@"osVersion=%@\n", s.osVersion ?: @"--"];
        [out appendFormat:@"osBuild=%@\n", s.osBuild ?: @"--"];
        [out appendFormat:@"deviceModel=%@\n", s.deviceModel ?: @"--"];
        [out appendFormat:@"appVersion=%@\n", s.appVersion ?: @"--"];
        [out appendFormat:@"sdkInt=%ld\n", (long)s.sdkInt];
        [out appendFormat:@"pageSizeBytes=%ld\n", (long)s.pageSizeBytes];
        [out appendFormat:@"is16KbPageDevice=%@\n", s.is16KbPageDevice ? @"YES" : @"NO"];
        [out appendFormat:@"targetSdk=%ld\n", (long)s.targetSdk];
        [out appendFormat:@"backNavigationPath=%@\n", s.backNavigationPath ?: @"--"];
        [out appendFormat:@"foregroundServiceMode=%@\n", s.foregroundServiceMode ?: @"--"];
        [out appendFormat:@"lifecyclePath=%@\n", s.lifecyclePath ?: @"--"];
        [out appendFormat:@"safeAreaActive=%@\n", s.safeAreaActive ? @"YES" : @"NO"];
        [out appendFormat:@"capabilities=%@\n", s.capabilities ?: @"--"];
        [out appendFormat:@"localNetworkHintShown=%@\n", s.localNetworkHintShown ? @"YES" : @"NO"];
        [out appendFormat:@"\n视频流：%dx%d · 有效帧率 %.1f fps · 码率 %.2f Mbps · RTT %ld ms\n",
         s.videoWidth, s.videoHeight, s.effectiveFPS, s.bitrateMbps, (long)s.rttMs];
        [out appendString:@"\n--- 全链路分桶统计 ---\n"];
        [out appendFormat:@"网络/SRTP：UDP收包=%llu | SRTP成功=%llu 失败=%llu | 视频RTP=%llu\n",
         s.udpPacketsRx, s.srtpOk, s.srtpFail, s.rtpVideoRx];
        [out appendFormat:@"RTP 质量：真丢包(SeqGap)=%llu | 乱序重排=%llu | 重复包=%llu | PLI请求=%llu\n",
         s.rtpSeqGaps, s.rtpReordered, s.rtpDuplicates, s.pliSentCount];
        [out appendFormat:@"解包组装：成功AU=%llu | 残帧丢弃=%llu | 等关键帧丢弃=%llu | 背压丢弃=%llu\n",
         s.auAssembledOk, s.auDroppedIncomplete, s.auDroppedWaitingIrap, s.auDroppedBackpressure];
        [out appendFormat:@"解码与渲染：送解=%llu 出帧=%llu 坏帧=%llu | 解码耗时 Avg %.2f / P95 %.2f / Max %.2f ms | Metal渲染 %.2f ms\n",
         s.hevcFramesSent, s.hevcFramesOut, s.hevcFramesCorrupt,
         s.hevcDecodeAvgMs, s.hevcDecodeP95Ms, s.hevcDecodeMaxMs, s.metalRenderAvgMs];
        [out appendFormat:@"音频链路：Opus收帧=%llu | 欠载(Underrun)=%llu | 溢出(Overrun)=%llu\n",
         s.audioFramesRx, s.audioUnderruns, s.audioOverruns];
        [out appendFormat:@"\n--- 最近运行日志（共 %lu 条，已自动脱敏）---\n", (unsigned long)logs.count];
    } else {
        [out appendString:@"=== CineMonitor Diagnostic Report ===\n"];
        [out appendFormat:@"App: v%@ (Build %@) | Device: %@ iOS %@\n", ver, build, hw, sysVer];
        [out appendFormat:@"System: RSS %.1f MB | CPU %.1f%%\n", rssMB, cpuPct];
        [out appendFormat:@"Session: %@ | Camera: %@ (%@)\n", s.sessionStateText, s.cameraName, s.cameraHost];
        [out appendFormat:@"Camera model: %@\n", s.cameraModel ?: @"--"];
        [out appendFormat:@"Pipeline: %@ | %@\n", s.protocolPath, s.codecPath];
        [out appendString:@"\n--- Decode Path ---\n"];
        [out appendFormat:@"videoCodec=%@\n", s.videoCodec ?: @"--"];
        [out appendFormat:@"decodeBackend=%@\n", CMDecodeBackendString(s.decodeBackend)];
        [out appendFormat:@"videoDecoderName=%@\n", s.videoDecoderName.length ? s.videoDecoderName : @"--"];
        [out appendFormat:@"videoDecoderSoftware=%@\n", s.videoDecoderSoftware ? @"YES" : @"NO"];
        [out appendFormat:@"videoDecoderHardwareAccelerated=%@\n", s.videoDecoderHardwareAccelerated ? @"YES" : @"NO"];
        [out appendFormat:@"videoProfile=%@\n", s.videoProfile.length ? s.videoProfile : @"--"];
        [out appendFormat:@"supportedVideoCodecs=%@\n", supportedCodecs];
        [out appendFormat:@"audioCodecName=%@\n", s.audioCodecName ?: @"--"];
        [out appendFormat:@"audioSampleRate=%ld\n", (long)s.audioSampleRate];
        [out appendFormat:@"audioChannels=%ld\n", (long)s.audioChannels];
        [out appendFormat:@"colorSpace=%ld\n", (long)s.colorSpace];
        [out appendFormat:@"colorSpaceText=%@\n", s.colorSpaceText ?: @"--"];
        [out appendFormat:@"isOpenGate=%@\n", s.isOpenGate ? @"YES" : @"NO"];
        [out appendString:@"\n--- Platform & Compatibility ---\n"];
        [out appendFormat:@"osVersion=%@\n", s.osVersion ?: @"--"];
        [out appendFormat:@"osBuild=%@\n", s.osBuild ?: @"--"];
        [out appendFormat:@"deviceModel=%@\n", s.deviceModel ?: @"--"];
        [out appendFormat:@"appVersion=%@\n", s.appVersion ?: @"--"];
        [out appendFormat:@"sdkInt=%ld\n", (long)s.sdkInt];
        [out appendFormat:@"pageSizeBytes=%ld\n", (long)s.pageSizeBytes];
        [out appendFormat:@"is16KbPageDevice=%@\n", s.is16KbPageDevice ? @"YES" : @"NO"];
        [out appendFormat:@"targetSdk=%ld\n", (long)s.targetSdk];
        [out appendFormat:@"backNavigationPath=%@\n", s.backNavigationPath ?: @"--"];
        [out appendFormat:@"foregroundServiceMode=%@\n", s.foregroundServiceMode ?: @"--"];
        [out appendFormat:@"lifecyclePath=%@\n", s.lifecyclePath ?: @"--"];
        [out appendFormat:@"safeAreaActive=%@\n", s.safeAreaActive ? @"YES" : @"NO"];
        [out appendFormat:@"capabilities=%@\n", s.capabilities ?: @"--"];
        [out appendFormat:@"localNetworkHintShown=%@\n", s.localNetworkHintShown ? @"YES" : @"NO"];
        [out appendFormat:@"\nVideo: %dx%d | %.1f fps | %.2f Mbps | RTT %ld ms\n",
         s.videoWidth, s.videoHeight, s.effectiveFPS, s.bitrateMbps, (long)s.rttMs];
        [out appendFormat:@"Network: udp=%llu srtpOk=%llu srtpFail=%llu rtpV=%llu gaps=%llu reord=%llu dup=%llu pli=%llu\n",
         s.udpPacketsRx, s.srtpOk, s.srtpFail, s.rtpVideoRx, s.rtpSeqGaps, s.rtpReordered, s.rtpDuplicates, s.pliSentCount];
        [out appendFormat:@"Depack/Dec: auOk=%llu incomp=%llu waitIrap=%llu backp=%llu sent=%llu out=%llu corrupt=%llu\n",
         s.auAssembledOk, s.auDroppedIncomplete, s.auDroppedWaitingIrap, s.auDroppedBackpressure,
         s.hevcFramesSent, s.hevcFramesOut, s.hevcFramesCorrupt];
        [out appendFormat:@"Timing: decode Avg=%.2f P95=%.2f Max=%.2f ms | Metal=%.2f ms\n",
         s.hevcDecodeAvgMs, s.hevcDecodeP95Ms, s.hevcDecodeMaxMs, s.metalRenderAvgMs];
        [out appendFormat:@"Audio: rx=%llu underrun=%llu overrun=%llu\n",
         s.audioFramesRx, s.audioUnderruns, s.audioOverruns];
        [out appendFormat:@"\n--- Recent Sanitized Logs (%lu) ---\n", (unsigned long)logs.count];
    }

    for (NSString *line in logs) {
        [out appendString:line];
        [out appendString:@"\n"];
    }
    return out;
}

@end
