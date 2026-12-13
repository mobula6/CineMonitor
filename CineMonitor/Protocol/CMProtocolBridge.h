//
//  CMProtocolBridge.h
//  CineMonitor - Protocol Layer
//
//  Clean interface contract between Protocol (CMRemoteController),
//  Media (CMWebRTCEngine), and UI (CMMonitorViewController).
//  100% compatible with iOS 10.3.3 ARM64 (Objective-C + C99).
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMSessionState) {
    CMSessionStateIdle = 0,
    CMSessionStateConnecting,
    CMSessionStateAuthenticating,
    CMSessionStateNegotiating,
    CMSessionStateConnected,
    CMSessionStatePreviewing,
    CMSessionStateReconnecting,
    CMSessionStateDisconnected,
    CMSessionStateError
};

/// Remote Protocol v5.0 wire-level video codec enum (avoids colliding with both
/// CoreMedia's CMVideoCodecType and Media/CMMediaTypes.h's CMStreamVideoCodec).
typedef NS_ENUM(NSInteger, CMRemoteVideoCodec) {
    CMRemoteVideoCodecUnspecified = 0,
    CMRemoteVideoCodecH264 = 1,
    CMRemoteVideoCodecH265Main = 2,
    CMRemoteVideoCodecH265Main10 = 3,
    CMRemoteVideoCodecH265Main422_10 = 4
};

/// Real protocol-backed preview frame rate profile (StartPreviewRequest.frame_rate).
/// Note: Blackmagic Camera Remote Protocol v5.0 does NOT support changing preview resolution
/// (always 1080p on iPhone 13); only preview frame rate is independently controllable without
/// altering local recording FPS.
typedef NS_ENUM(NSInteger, CMPreviewProfile) {
    CMPreviewProfileAutoCap30 = 0, // Follow camera FPS up to 30fps (recommended for A10X)
    CMPreviewProfile1080p24   = 1, // Fixed 24fps preview (lowest CPU/thermal load)
    CMPreviewProfile1080p30   = 2, // Fixed 30fps preview
    CMPreviewProfile1080p60   = 3  // Fixed 60fps preview (high A10X soft-decode load)
};

typedef NS_ENUM(NSInteger, CMShutterDisplayMode) {
    CMShutterDisplayModeSpeed = 0, // e.g. 1/60, 1/120
    CMShutterDisplayModeAngle = 1  // e.g. 180°, 90°
};

/// Delegate callbacks from the WebRTC transport back into CMRemoteController.
@protocol CMWebRTCTransportDelegate <NSObject>

/// Called when the WebRTC engine generated an SDP answer for a signaling or renegotiation offer.
- (void)webrtcTransport:(id)transport
     didCreateSDPAnswer:(NSString *)sdpAnswer
    forSubordinateMsgId:(uint64_t)subordinateMsgId;

/// Called when a local ICE candidate is gathered (optional; LAN trickle or bundled in answer).
- (void)webrtcTransport:(id)transport
 didGatherICECandidate:(NSString *)candidateSDP
                sdpMid:(nullable NSString *)sdpMid
         sdpMLineIndex:(int)sdpMLineIndex;

/// Called when the "signaling-channel" DataChannel transitions to open.
- (void)webrtcTransportDidOpenDataChannel:(id)transport;

/// Called when the DataChannel receives binary Protobuf payload (SubordinateMessages).
- (void)webrtcTransport:(id)transport didReceiveDataChannelData:(NSData *)data;

/// Called when the DataChannel closes.
- (void)webrtcTransportDidCloseDataChannel:(id)transport;

/// Called when the WebRTC peer connection fails or closes unexpectedly.
- (void)webrtcTransport:(id)transport didChangeConnectionState:(NSString *)state;

@end

/// Transport interface implemented by Media layer (CMWebRTCEngine) and consumed by CMRemoteController.
@protocol CMWebRTCTransport <NSObject>

@property (nonatomic, weak, nullable) id<CMWebRTCTransportDelegate> transportDelegate;

/// Prepare a fresh PeerConnection (no STUN/TURN needed on LAN).
- (BOOL)preparePeerConnectionWithError:(NSError * _Nullable * _Nullable)error;

/// Apply a remote SDP Offer from the phone and produce an Answer asynchronously via delegate.
/// If subordinateMsgId == 0, this is the initial WS signaling offer; otherwise it is a DataChannel
/// WebRtcSdpRequest renegotiation offer carrying media (H.264/H.265 + Opus).
- (void)handleRemoteSDPOffer:(NSString *)sdpOffer
         forSubordinateMsgId:(uint64_t)subordinateMsgId;

/// Add a remote ICE candidate received over WebSocket signaling.
- (void)addRemoteICECandidate:(NSString *)candidateSDP
                       sdpMid:(nullable NSString *)sdpMid
                sdpMLineIndex:(int)sdpMLineIndex;

/// Send binary Protobuf payload (ControllerMessages) over the open "signaling-channel" DataChannel.
- (BOOL)sendDataChannelData:(NSData *)data;

/// Close the DataChannel first (required by Blackmagic Camera before closing PeerConnection).
- (void)closeDataChannel;

/// Close and tear down the PeerConnection completely.
- (void)closePeerConnection;

@optional
/// Prepare media receive path (RTP depacketizer / decoder) for an upcoming preview profile
/// renegotiation without tearing down the WebRTC DataChannel or clearing the last rendered frame.
- (void)prepareForPreviewRenegotiation;

@end

NS_ASSUME_NONNULL_END
