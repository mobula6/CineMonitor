//
//  CMAudioEngine.h
//  CineMonitor - Low-Latency Opus Decoder + AudioUnit RemoteIO + vDSP Peak/RMS Metering
//
//  Design:
//  - libopus 48kHz stereo decoder -> Lock-free SPSC ring buffer -> AudioUnit RemoteIO (5ms IO).
//  - Real-time dual-channel Peak/RMS dBFS computed via Accelerate/vDSP on decode thread
//    (zero locks / zero allocations inside real-time AURenderCallback).
//  - Automatic crystal-drift & latency-accumulation protection (±0.5% micro-adjustment
//    and overflow trimming to maintain ~30ms target buffer watermark).
//

#import <Foundation/Foundation.h>
#import "CMMediaTypes.h"

NS_ASSUME_NONNULL_BEGIN

@interface CMAudioEngine : NSObject

@property (nonatomic, copy, nullable) CMAudioLevelsHandler levelsHandler;
@property (nonatomic, assign) BOOL muted;
/// Independent monitor playback gain (0.0 to 1.0, default 1.0). Applied in real-time AudioUnit callback.
@property (nonatomic, assign) float monitorVolume;
@property (nonatomic, readonly) BOOL isRunning;
@property (nonatomic, readonly) int32_t currentBufferMs;
@property (nonatomic, readonly) uint64_t audioFramesRx;
@property (nonatomic, readonly) uint64_t audioUnderruns;
@property (nonatomic, readonly) uint64_t audioOverruns;

/// Initialize audio engine for given sample rate (default 48000) and channels (default 2).
- (instancetype)initWithSampleRate:(double)sampleRate channels:(uint32_t)channels;

/// Configure AVAudioSession and start AudioUnit RemoteIO output.
- (BOOL)startWithError:(NSError * _Nullable * _Nullable)error;

/// Stop AudioUnit output and clear ring buffer.
- (void)stop;

/// Decode a single Opus RTP payload (RFC 7587) and push PCM to the lock-free ring buffer.
/// Pass NULL / length 0 to invoke Opus PLC (Packet Loss Concealment) for a missing packet.
- (void)pushOpusPacket:(nullable const uint8_t *)opusData
                length:(size_t)length;

/// Read the latest dual-channel Peak/RMS levels snapshot (thread-safe, lock-free).
- (CMAudioLevels)latestLevels;

@end

NS_ASSUME_NONNULL_END
