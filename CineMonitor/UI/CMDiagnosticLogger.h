//
//  CMDiagnosticLogger.h
//  CineMonitor
//
//  Bounded (500-entry) thread-safe ring buffer logger with automatic secret
//  redaction and structured pipeline/system diagnostic report generation.
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMDiagLogLevel) {
    CMDiagLogLevelInfo  = 0,
    CMDiagLogLevelWarn  = 1,
    CMDiagLogLevelError = 2
};

@interface CMDiagnosticSnapshot : NSObject <NSCopying>
// Protocol & Codec
@property (nonatomic, copy) NSString *protocolPath;      // e.g. "Blackmagic Remote WS + WebRTC"
@property (nonatomic, copy) NSString *codecPath;         // e.g. "HEVC Main (FFmpeg NEON) + Opus 48kHz"
@property (nonatomic, copy) NSString *cameraName;
@property (nonatomic, copy) NSString *cameraHost;
@property (nonatomic, copy) NSString *sessionStateText;

// Video & Audio Stream
@property (nonatomic, assign) int videoWidth;
@property (nonatomic, assign) int videoHeight;
@property (nonatomic, assign) double effectiveFPS;
@property (nonatomic, assign) double bitrateMbps;
@property (nonatomic, assign) NSInteger rttMs;

// Unified Pipeline Bucket Counters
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
