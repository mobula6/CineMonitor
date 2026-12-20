//
//  CMMediaTypes.h
//  CineMonitor - Media & WebRTC Layer (v0.3.0)
//
//  Strict iOS 10.3.3 ARM64 compatible Objective-C / C99 shared media types
//  with unified end-to-end bucketed pipeline telemetry.
//

#ifndef CM_MEDIA_TYPES_H
#define CM_MEDIA_TYPES_H

#import <Foundation/Foundation.h>
#import <CoreVideo/CoreVideo.h>
#include <stdint.h>
#include <stdbool.h>

NS_ASSUME_NONNULL_BEGIN

/// Video codec negotiated or detected on the stream.
/// Named CMMediaVideoCodec to avoid colliding with CoreMedia's CMVideoCodecType
/// and Protocol/CMProtocolBridge.h's CMRemoteVideoCodec.
typedef NS_ENUM(NSInteger, CMMediaVideoCodec) {
    CMMediaVideoCodecUnknown = 0,
    CMMediaVideoCodecH264    = 1,   // Hardware decoded via VideoToolbox on iOS 10.3.3
    CMMediaVideoCodecHEVC    = 2    // Decoded via minimal FFmpeg NEON on iOS 10.3.3
};

/// Audio codec negotiated or detected on the stream.
typedef NS_ENUM(NSInteger, CMMediaAudioCodec) {
    CMMediaAudioCodecUnknown = 0,
    CMMediaAudioCodecOpus    = 1,   // WebRTC Remote Camera default (48kHz stereo)
    CMMediaAudioCodecAAC     = 2    // SRT / MPEG-TS fallback (ADTS AAC)
};

/// FFmpeg HEVC decoder threading strategy (runtime configurable for A/B benchmarking).
typedef NS_ENUM(NSInteger, CMHEVCThreadMode) {
    CMHEVCThreadModeFrameAndSlice = 0, // FF_THREAD_SLICE | FF_THREAD_FRAME (default)
    CMHEVCThreadModeFrameOnly     = 1, // FF_THREAD_FRAME
    CMHEVCThreadModeSliceOnly     = 2  // FF_THREAD_SLICE
};

/// WebRTC peer connection lifecycle state.
typedef NS_ENUM(NSInteger, CMWebRTCState) {
    CMWebRTCStateIdle          = 0,
    CMWebRTCStateConnecting    = 1,
    CMWebRTCStateICEConnected  = 2,
    CMWebRTCStateDTLSConnected = 3,
    CMWebRTCStateReady         = 4,  // DataChannel open and/or media flowing
    CMWebRTCStateDisconnected  = 5,
    CMWebRTCStateFailed        = 6
};

/// Real-time dual-channel audio level metering (dBFS, typically -60.0 to 0.0).
typedef struct {
    float leftPeakDB;
    float rightPeakDB;
    float leftRmsDB;
    float rightRmsDB;
    bool  leftClipped;   // >= -0.5 dBFS
    bool  rightClipped;  // >= -0.5 dBFS
    uint64_t timestampMs;
} CMAudioLevels;

/// Unified full-pipeline bucketed telemetry (cumulative counters + 1s rolling latency stats).
/// Eliminates any ambiguity between network loss, depacketizer drops, backpressure, and decoder output.
typedef struct {
    // 1. Network / Transport layer
    uint64_t udpPacketsRx;
    uint64_t srtpOk;
    uint64_t srtpFail;
    uint64_t rtpVideoRx;
    uint64_t rtpSeqGaps;         // Sequence holes at deadline, may include late packets
    uint64_t rtpLate, rtpRescued;
    uint64_t rtpReordered;       // Out-of-order packets successfully recovered by reorder buffer
    uint64_t rtpDuplicates;      // Duplicate / too-late packets ignored
    uint64_t rtpSeqWraps;        // 16-bit sequence wraparound events (65535 -> 0)

    // 2. Depacketizer / Access Unit layer
    uint64_t auAssembledOk;          // Complete AUs delivered to decode queue
    uint64_t auDroppedIncomplete;    // Corrupted / truncated AUs discarded
    uint64_t auDroppedWaitingIrap;   // Non-IRAP P-frames skipped while waiting for clean keyframe

    // 3. Decode Queue & Decoder layer
    uint64_t auDroppedBackpressure;  // AUs dropped due to decode queue saturation
    uint64_t hevcFramesSent;         // Packets submitted to FFmpeg/VT decoder
    uint64_t hevcFramesOut;          // Clean decoded frames emitted to Metal renderer
    uint64_t hevcFramesCorrupt;      // Corrupt decoded frames suppressed by AV_EF_CAREFUL
    double   hevcDecodeAvgMs;        // Rolling 1s average decode time (ms/frame)
    double   hevcDecodeP95Ms;        // Rolling 1s P95 decode time (ms/frame)
    double   hevcDecodeMaxMs;        // Rolling 1s max decode time (ms/frame)
    int32_t  decodeQueueDepth;       // Current queued frames awaiting decode

    // 4. Recovery & Audio layer
    uint64_t pliSentCount;
    double   keyframeRecoveryAvgMs;  // Avg ms from loss/PLI to clean IRAP AU
    double   keyframeRecoveryMaxMs;  // Max ms from loss/PLI to clean IRAP AU
    uint64_t audioFramesRx;
    uint64_t audioUnderruns;
    uint64_t audioOverruns;
} CMMediaPipelineStats;

/// Live media & transport telemetry snapshot for UI top bar & Diagnostics Center.
typedef struct {
    double   videoFps;
    double   videoBitrateKbps;
    double   audioBitrateKbps;
    double   rttMs;
    double   packetLossPercent;
    uint32_t videoWidth;
    uint32_t videoHeight;
    uint32_t droppedFrames;          // Equals pipeline.auDroppedIncomplete + auDroppedWaitingIrap + auDroppedBackpressure
    uint32_t pliCount;               // Equals (uint32_t)pipeline.pliSentCount
    int32_t  audioBufferMs;
    CMMediaVideoCodec activeVideoCodec;
    CMMediaPipelineStats pipeline;
} CMMediaStats;

/// Callback invoked on decode thread when a zero-copy NV12 CVPixelBuffer is ready (VideoToolbox H.264).
typedef void (^CMVideoFrameHandler)(CVPixelBufferRef pixelBuffer,
                                    uint64_t ptsUs,
                                    uint32_t width,
                                    uint32_t height);

/// Callback invoked on decode thread when a 3-plane YUV420P frame is ready (FFmpeg HEVC NEON).
typedef void (^CMYUV420PFrameHandler)(const uint8_t *planeY, int strideY,
                                      const uint8_t *planeU, int strideU,
                                      const uint8_t *planeV, int strideV,
                                      int width, int height,
                                      uint64_t ptsUs);

/// Callback invoked when audio levels are updated (~50Hz).
typedef void (^CMAudioLevelsHandler)(CMAudioLevels levels);

/// Callback invoked periodically (~1Hz) with transport/decoder stats.
typedef void (^CMMediaStatsHandler)(CMMediaStats stats);

/// Callback invoked when a binary/text message arrives on WebRTC DataChannel ("signaling-channel").
typedef void (^CMDataChannelMessageHandler)(NSData *payload, BOOL isBinary);

/// Callback invoked when the DataChannel opens or closes.
typedef void (^CMDataChannelStateHandler)(NSString *label, BOOL isOpen);

/// Callback invoked when a local ICE candidate is gathered (for trickle ICE over WS/DC).
typedef void (^CMICECandidateHandler)(NSString *candidateSdp, NSString *sdpMid, NSInteger sdpMLineIndex);

/// Callback invoked when WebRTC connection state changes.
typedef void (^CMWebRTCStateHandler)(CMWebRTCState state, NSError * _Nullable error);

NS_ASSUME_NONNULL_END

#endif /* CM_MEDIA_TYPES_H */
