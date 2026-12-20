//
//  CMDiagnosticLogger.h
//  CineMonitor
//
//  Bounded (500-entry) thread-safe ring buffer logger with automatic secret
//  redaction and structured pipeline/system diagnostic report generation.
//  CMDiagnosticSnapshot field names/order match Android DiagnosticSnapshot (contract §3.1).
//

#import <Foundation/Foundation.h>
#import "CMCompatibility.h"

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMDiagLogLevel) {
    CMDiagLogLevelInfo  = 0,
    CMDiagLogLevelWarn  = 1,
    CMDiagLogLevelError = 2
};

@interface CMDiagnosticSnapshot : NSObject <NSCopying>
// Protocol & Codec
@property (nonatomic, copy) NSString *protocolPath;      // e.g. "Blackmagic Remote v5.0 (WS + WebRTC)"
@property (nonatomic, copy) NSString *codecPath;         // e.g. "HEVC Main (FFmpeg NEON) + Opus 48kHz"
@property (nonatomic, copy) NSString *cameraName;
@property (nonatomic, copy) NSString *cameraModel;       // camera model_name
@property (nonatomic, copy) NSString *cameraHost;
@property (nonatomic, copy) NSString *appVersion;        // @"0.4.5 (9)"
@property (nonatomic, copy) NSString *sessionStateText;

// P2-1 decode path telemetry (same names as Android)
@property (nonatomic, copy) NSString *videoCodec;            // "HEVC" / "H.264" / "HEVC 10bit" / "HEVC 422 10bit" / "--"
@property (nonatomic, assign) CMDecodeBackend decodeBackend; // None / Hard / Soft
@property (nonatomic, copy) NSString *videoDecoderName;      // e.g. "VideoToolbox H.264" / "FFmpeg HEVC NEON"
@property (nonatomic, assign) BOOL videoDecoderSoftware;
@property (nonatomic, assign) BOOL videoDecoderHardwareAccelerated;
@property (nonatomic, copy) NSString *videoProfile;
@property (nonatomic, copy) NSString *audioCodecName;
@property (nonatomic, assign) NSInteger audioSampleRate;
@property (nonatomic, assign) NSInteger audioChannels;
@property (nonatomic, copy) NSArray<NSString *> *supportedVideoCodecs;
@property (nonatomic, assign) NSInteger colorSpace;
@property (nonatomic, copy) NSString *colorSpaceText;
@property (nonatomic, assign) BOOL isOpenGate;

// Video & Audio Stream
@property (nonatomic, assign) int videoWidth;
@property (nonatomic, assign) int videoHeight;
@property (nonatomic, assign) double effectiveFPS;
@property (nonatomic, assign) double bitrateMbps;
@property (nonatomic, assign) NSInteger rttMs;

// Unified Pipeline Bucket Counters (existing names preserved)
@property (nonatomic, assign) uint64_t udpPacketsRx;
@property (nonatomic, assign) uint64_t srtpOk;
@property (nonatomic, assign) uint64_t srtpFail;
@property (nonatomic, assign) uint64_t rtpVideoRx;
@property (nonatomic, assign) uint64_t rtpSeqGaps;
@property (nonatomic, assign) uint64_t rtpReordered;
@property (nonatomic, assign) uint64_t rtpDuplicates;
@property (nonatomic, assign) uint64_t auAssembledOk;
@property (nonatomic, assign) uint64_t auDroppedIncomplete;
@property (nonatomic, assign) uint64_t auDroppedWaitingIrap;
@property (nonatomic, assign) uint64_t auDroppedBackpressure;
@property (nonatomic, assign) uint64_t hevcFramesSent;
@property (nonatomic, assign) uint64_t hevcFramesOut;
@property (nonatomic, assign) uint64_t hevcFramesCorrupt;
@property (nonatomic, assign) double hevcDecodeAvgMs;
@property (nonatomic, assign) double hevcDecodeP95Ms;
@property (nonatomic, assign) double hevcDecodeMaxMs;
@property (nonatomic, assign) double metalRenderAvgMs;
@property (nonatomic, assign) uint64_t pliSentCount;
@property (nonatomic, assign) uint64_t audioFramesRx;
@property (nonatomic, assign) uint64_t audioUnderruns;
@property (nonatomic, assign) uint64_t audioOverruns;

// P1-15 platform self-check (same names/order as Android; iPad-specific values documented)
@property (nonatomic, copy) NSString *osVersion;             // @"10.3.3"
@property (nonatomic, copy) NSString *osBuild;               // @"14G60"
@property (nonatomic, copy) NSString *deviceModel;           // @"iPad7,3"
@property (nonatomic, assign) NSInteger sdkInt;              // iOS major version (10..27); display only
@property (nonatomic, assign) NSInteger pageSizeBytes;       // sysconf(_SC_PAGESIZE)
@property (nonatomic, assign) BOOL is16KbPageDevice;
@property (nonatomic, assign) NSInteger targetSdk;           // 0 (not applicable on iPad)
@property (nonatomic, copy) NSString *backNavigationPath;    // @"UIKeyCommand Escape / 单窗生命周期"
@property (nonatomic, copy) NSString *foregroundServiceMode; // @"audio background mode"
@property (nonatomic, copy) NSString *lifecyclePath;         // @"Legacy AppDelegate UIWindow"
@property (nonatomic, assign) BOOL safeAreaActive;
@property (nonatomic, copy) NSString *capabilities;          // @"safeArea=YES;..."
@property (nonatomic, assign) BOOL localNetworkHintShown;    // §9.1 local network hint state
@end

@interface CMDiagnosticLogger : NSObject

+ (instancetype)sharedLogger;

/// Append a log line (auto-sanitizes PIN/password/secret patterns, bounded to 500 entries).
- (void)logLevel:(CMDiagLogLevel)level category:(NSString *)category message:(NSString *)message;

/// Update the current structured pipeline telemetry snapshot.
- (void)updateSnapshot:(CMDiagnosticSnapshot *)snapshot;
- (CMDiagnosticSnapshot *)currentSnapshot;

/// Update only the Metal render average time (called from CMMetalRenderer).
- (void)recordMetalRenderAvgMs:(double)avgMs;

/// Return all buffered log lines (oldest first).
- (NSArray<NSString *> *)allLogLines;

/// Clear the ring buffer.
- (void)clearLogs;

/// Generate a complete formatted diagnostic report (Chinese/English per CMLocalization).
- (NSString *)generateFormattedReport;

/// System resource helpers (iOS 10.3.3 Mach API).
+ (double)currentMemoryRSSMB;
+ (double)currentProcessCPUPercent;

@end

NS_ASSUME_NONNULL_END
