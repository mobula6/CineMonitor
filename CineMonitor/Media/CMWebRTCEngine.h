//
//  CMWebRTCEngine.h
//  CineMonitor - Lightweight Receive-Only C99 WebRTC Engine for iOS 10.3.3 ARM64
//
//  Conforms directly to Protocol/CMProtocolBridge.h's CMWebRTCTransport protocol.
//  Stack:
//  - ICE:          libjuice v1.5.2 (C99)
//  - DTLS-SRTP:    mbedtls 2.28.9 LTS (C99, RSA + X25519/P-256/P-384)
//  - SRTP/SRTCP:   Cisco libsrtp 2.6.0 (C99)
//  - DataChannel:  usrsctp 0.9.5.0 (C99, DCEP "signaling-channel")
//  - Media:        RFC 7798 H.265 -> FFmpeg NEON YUV420P (iPhone 13 default)
//                  RFC 6184 H.264 -> VideoToolbox NV12
//                  RFC 7587 Opus  -> libopus + AudioUnit RemoteIO + vDSP metering
//

#import <Foundation/Foundation.h>
#import "CMMediaTypes.h"
#import "CMVideoDecoder.h"
#import "CMAudioEngine.h"
#import "../Protocol/CMProtocolBridge.h"

NS_ASSUME_NONNULL_BEGIN

typedef void (^CMMediaDiagLogHandler)(NSString *message);

/// Per-second diagnostics snapshot for recording-stutter root-cause analysis (CM_REC_DIAG=1).
typedef struct {
    uint64_t ssrcChanges;
    uint64_t payloadTypeChanges;
    uint64_t seqResets;
    uint64_t srtpFailCount;
    uint64_t srtpReplayOldCount;
    uint64_t sdpRenegotiations;
    uint64_t decoderResets;
    uint64_t bpDrops;
    uint64_t enginePliSent;
    uint64_t resChanges;
    uint64_t mediaQueueSamples;
    double   mediaQueueWaitAvgMs;
    double   mediaQueueWaitMaxMs;
    double   videoArrivalGapMaxMs;
    uint32_t lastSsrc;
    int      lastSeq;
    int      lastVideoPt;
    uint32_t maxPending;
    uint32_t maxAuBytes;
    uint64_t auBytesSum;
    uint64_t auCount;
    uint32_t lastDropPending;
    uint32_t lastDropAuBytes;
} CMMediaDiagSnapshot;

@interface CMWebRTCEngine : NSObject <CMWebRTCTransport>

@property (nonatomic, weak, nullable) id<CMWebRTCTransportDelegate> transportDelegate;
@property (nonatomic, readonly) CMWebRTCState state;
@property (nonatomic, readonly) CMVideoDecoder *videoDecoder;
@property (nonatomic, readonly) CMAudioEngine *audioEngine;

/// NV12 zero-copy CVPixelBuffer callback (VideoToolbox H.264).
@property (nonatomic, copy, nullable) CMVideoFrameHandler videoFrameHandler;

/// YUV420P 3-plane callback (FFmpeg HEVC ARM64 NEON, zero swscale).
@property (nonatomic, copy, nullable) CMYUV420PFrameHandler yuv420pFrameHandler;

@property (nonatomic, copy, nullable) CMAudioLevelsHandler audioLevelsHandler;
@property (nonatomic, copy, nullable) CMMediaStatsHandler statsHandler;
@property (nonatomic, copy, nullable) CMDataChannelMessageHandler dataChannelMessageHandler;
@property (nonatomic, copy, nullable) CMDataChannelStateHandler dataChannelStateHandler;
@property (nonatomic, copy, nullable) CMICECandidateHandler iceCandidateHandler;
@property (nonatomic, copy, nullable) CMWebRTCStateHandler stateHandler;

/// Fired once when the first clean video frame decodes after a preview renegotiation (24P/30P/60P switch).
@property (nonatomic, copy, nullable) void (^previewStreamRecoveredHandler)(uint32_t width, uint32_t height);

/// Prepare media pipeline (depacketizer, inbound SRTP replay window, decoder buffers) for an
/// upcoming mid-session preview renegotiation without disconnecting the DataChannel or clearing
/// the last rendered Metal frame.
- (void)prepareForPreviewRenegotiation;

/// Synchronous helper (also invoked by CMWebRTCTransport's handleRemoteSDPOffer:forSubordinateMsgId:).
- (nullable NSString *)handleRemoteOfferSDP:(NSString *)offerSDP
                                      error:(NSError * _Nullable * _Nullable)error;

/// Signal that remote ICE gathering is complete.
- (void)setRemoteICEGatheringDone;

/// Send a Protobuf binary (or text) message over the open DataChannel ("signaling-channel").
- (BOOL)sendDataChannelData:(NSData *)data isBinary:(BOOL)isBinary;

/// Request an immediate keyframe (RTCP PLI) from the camera.
- (void)requestKeyFrame;

/// Mute or unmute monitor audio playback (level metering remains active).
- (void)setAudioMuted:(BOOL)muted;

/// Set independent monitor audio playback volume (0.0 to 1.0, zero extra latency).
- (void)setMonitorVolume:(float)volume;

/// Opt-in diagnostic event sink (only wired when CM_REC_DIAG=1 / CM_DEBUG_RECORD_DIAG=1).
@property (nonatomic, copy, nullable) CMMediaDiagLogHandler diagEventHandler;

/// Consume and reset the per-second media-layer diagnostics counters (thread-safe).
- (CMMediaDiagSnapshot)consumeDiagSnapshot;

@end

NS_ASSUME_NONNULL_END
