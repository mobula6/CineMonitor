//
//  CMRemoteController.m
//  CineMonitor - Protocol Layer
//

#import "CMRemoteController.h"
#import "CMWebSocketClient.h"
#import "CMRemoteAuth.h"
#import <QuartzCore/QuartzCore.h>
#include <float.h>
#include <math.h>
#include <string.h>

// P1-14 parameter write coalescer constants (contract §P1-14 / P1-7)
static NSTimeInterval CMWriteInterval(cm_pb_property_id_t prop) {
    return prop == CM_PB_PROP_CAM_FOCUS ? 1.0 / 30.0 : 0.066;
}
static const NSTimeInterval kParamWriteTTLSec = 2.000;       // in-flight write TTL
static const NSTimeInterval kParamSettleWindowSec = 0.300;   // readback settle window
static const NSTimeInterval kShutterAngleFallbackSec = 0.300; // angle write fallback if no response
static const NSTimeInterval kExtendedReadTimeoutSec = 2.000;  // extended property read watchdog

typedef BOOL (^CMParamEncoderBlock)(cm_pb_buf_t *buf, uint64_t msgId);

/// Per-property latest-wins write coalescer state (all access on stateQueue).
@interface CMParameterWriteState : NSObject
@property (nonatomic, assign) cm_pb_property_id_t propId;
@property (nonatomic, copy) NSString *paramKey;

// Latest pending target
@property (nonatomic, assign) BOOL hasPending;
@property (nonatomic, assign) BOOL pendingIsFinal;
@property (nonatomic, assign) BOOL pendingFocusLock;
@property (nonatomic, assign) BOOL inFlightFocusLock;
@property (nonatomic, assign) uint64_t focusCheckId;
@property (nonatomic, assign) BOOL pendingIsAuto;
@property (nonatomic, copy, nullable) NSNumber *pendingTargetValue;
@property (nonatomic, copy, nullable) NSNumber *pendingRangeMin;
@property (nonatomic, copy, nullable) NSNumber *pendingRangeMax;
@property (nonatomic, copy, nullable) CMParamEncoderBlock pendingEncoder;
@property (nonatomic, copy, nullable) CMParamEncoderBlock pendingFallbackEncoder;
@property (nonatomic, assign) BOOL pendingIsShutterAngle;
@property (nonatomic, assign) float pendingShutterAngleDeg;
@property (nonatomic, assign) uint32_t pendingFallbackDen;
@property (nonatomic, assign) BOOL fallbackConsumed;

// In-flight write
@property (nonatomic, assign) BOOL hasInFlight;
@property (nonatomic, assign) uint64_t inFlightMsgId;
@property (nonatomic, assign) NSTimeInterval inFlightSentAt;
@property (nonatomic, assign) NSTimeInterval lastSentAt;
@property (nonatomic, copy, nullable) NSNumber *inFlightTargetValue;
@property (nonatomic, copy, nullable) NSNumber *inFlightRangeMin;
@property (nonatomic, copy, nullable) NSNumber *inFlightRangeMax;
@property (nonatomic, assign) BOOL inFlightIsAuto;
@property (nonatomic, assign) BOOL inFlightIsShutterAngle;
@property (nonatomic, assign) float inFlightAngleDeg;
@property (nonatomic, copy, nullable) CMParamEncoderBlock inFlightFallbackEncoder;
@property (nonatomic, assign) uint32_t inFlightFallbackDen;
@property (nonatomic, assign) BOOL inFlightFallbackConsumed;

// Timers
@property (nonatomic, assign) uint64_t trailingSeq;
@property (nonatomic, assign) uint64_t ttlSeq;
@property (nonatomic, assign) uint64_t angleFallbackSeq;
@property (nonatomic, assign) BOOL sendAfterAck;

// Post-ACK settle (300ms readback protection)
@property (nonatomic, assign) BOOL hasSettle;
@property (nonatomic, assign) NSTimeInterval settleDeadline;
@property (nonatomic, copy, nullable) NSNumber *settleTargetValue;
@property (nonatomic, assign) BOOL settleIsAuto;
@property (nonatomic, assign) BOOL settleIsShutterAngle;
@property (nonatomic, assign) uint64_t settleSeq;
@end

@implementation CMParameterWriteState
- (instancetype)init {
    self = [super init];
    if (self) {
        _lastSentAt = -1000.0;
        _inFlightSentAt = -1000.0;
    }
    return self;
}
@end

static NSString * const kEmptySDPAnswer =
    @"v=0\r\no=- 1 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE\r\n";

static const cm_pb_property_id_t kCorePropertyIds[] = {
    CM_PB_PROP_BATTERY,
    CM_PB_PROP_ACTIVE_STORAGE,
    CM_PB_PROP_ACTIVE_CAM,
    CM_PB_PROP_AVAILABLE_CAMS,
    CM_PB_PROP_CAM_FRAMERATE,
    CM_PB_PROP_CAM_FRAME_RATE_RANGE,
    CM_PB_PROP_CAM_SHUTTER,
    CM_PB_PROP_CAM_SHUTTER_RANGE,
    CM_PB_PROP_CAM_SENSIBILITY,
    CM_PB_PROP_CAM_SENSIBILITY_RANGE,
    CM_PB_PROP_CAM_EXPOSURE_COMP,
    CM_PB_PROP_CAM_EXPOSURE_COMP_RANGE,
    CM_PB_PROP_CAM_WHITE_BALANCE,
    CM_PB_PROP_CAM_WHITE_BALANCE_RANGE,
    CM_PB_PROP_CAM_TINT,
    CM_PB_PROP_CAM_TINT_RANGE,
    CM_PB_PROP_CAM_FOCUS,
    CM_PB_PROP_CAM_FOCUS_RANGE,
    CM_PB_PROP_CAM_ZOOM,
    CM_PB_PROP_CAM_APERTURE,
    CM_PB_PROP_CAM_ORIENTATION,
    CM_PB_PROP_CAM_STABILIZATION,
    CM_PB_PROP_RECORDING_STATE,
    CM_PB_PROP_RECORDING_FORMAT,
    CM_PB_PROP_AUDIO_SOURCE,
    CM_PB_PROP_CAM_LIGHT,
    CM_PB_PROP_AVAILABLE_LUTS,
    CM_PB_PROP_LUT,
};

// P2-4 extended property read list (2s watchdog -> unsupported markers, never blocks connect).
// Real-device finding (Xiaomi M2101K9G / Blackmagic Camera 3.3.2.0001, v0.4.5 gate):
// PropertyId 43 (CONTINUOUS_RECORDING) and 44 (FLICKER_FREE_SHUTTER) are outside the
// camera app's generated PropertyId enum. Sending READ requests for them crashes the
// camera process with IllegalArgumentException (CameraControl$PropertyId.getNumber in
// Subordinate$...didReceiveDataChannelMessage), tearing down the session.
// Phase-0 probe v3 confirmed the camera answers enum values 2..42 only; 43/44 are never
// sent and are marked unsupported locally (Camera Extras shows "相机未提供").
static const cm_pb_property_id_t kExtendedPropertyIds[] = {
    CM_PB_PROP_SLATE,
    CM_PB_PROP_CAM_FOCUS_MARKERS,
    CM_PB_PROP_STATE,
    CM_PB_PROP_CLOUD_STATE,
    CM_PB_PROP_CAM_APERTURE_VALUES,
    CM_PB_PROP_CAM_STABILIZATION_VALUES,
    CM_PB_PROP_AVAILABLE_SETTINGS_PRESETS,
    CM_PB_PROP_SETTINGS_PRESET,
    CM_PB_PROP_CAM_ZOOM_TRANSITION,
    CM_PB_PROP_AVAILABLE_AUTO_EXPOSURE_PREFERENCES,
    CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE,
};

// Properties that must never be requested from the camera (unknown enum values -> camera crash).
static inline BOOL CMPropertyIsUnsafeToRequest(cm_pb_property_id_t propId) {
    return (propId == CM_PB_PROP_CONTINUOUS_RECORDING || propId == CM_PB_PROP_FLICKER_FREE_SHUTTER);
}

@implementation CMWriteFailureInfo
@end

@interface CMRemoteController () <CMWebSocketClientDelegate, CMZoomControllerTransport> {
    struct {
        uint64_t totalMessages;
        uint64_t readPropResp;
        uint64_t propChanged;
        uint64_t sdpRequests;
        uint64_t framesDroppedEvents;
        uint64_t lastFramesDropped;
        uint64_t recordingStateMsgs;
        uint64_t recordingFormatMsgs;
        uint64_t otherPropMsgs;
        uint64_t propertyHistogram[64];
        uint64_t unmatchedWriteResponses;
        uint64_t controllerIdMissingMatches;
    } _diag;
    BOOL _diagEnabled;
}

@property (nonatomic, copy) NSString *controllerName;
@property (nonatomic, copy) NSString *controllerUUID;
@property (nonatomic, strong) dispatch_queue_t stateQueue;

@property (nonatomic, strong, readwrite) CMCameraState *cameraState;
@property (nonatomic, strong, readwrite) CMZoomController *zoomController;
@property (nonatomic, assign, readwrite) CMSessionState sessionState;
@property (nonatomic, assign, readwrite) BOOL isSwitchingPreviewProfile;
@property (nonatomic, assign) CMPreviewProfile previousPreviewProfile;
@property (nonatomic, assign) CMPreviewProfile pendingPreviewProfile;
@property (nonatomic, assign) uint64_t previewSwitchSeq;
@property (nonatomic, assign) BOOL previewSwitchIsRollback;
@property (nonatomic, assign) BOOL awaitingStopPreviewResponse;

@property (nonatomic, copy, nullable) NSString *targetHost;
@property (nonatomic, assign) uint16_t targetPort;
@property (nonatomic, copy, nullable) NSString *targetPIN;
@property (nonatomic, assign) BOOL wantConnected;

@property (nonatomic, strong, nullable) CMWebSocketClient *ws;
@property (nonatomic, assign) BOOL wsAuthorized;
@property (nonatomic, assign) BOOL dcOpen;
@property (nonatomic, assign) BOOL helloCompleted;
@property (nonatomic, assign) BOOL recCommandInFlight;
@property (nonatomic, assign) BOOL recCommandIsStart;
@property (nonatomic, assign) uint64_t recCommandSeq;
@property (nonatomic, assign) uint64_t nextMsgId;
@property (nonatomic, assign) uint64_t sessionGen;
// The media engine is reused. Finish physical teardown before attaching a new session.
@property (nonatomic, assign) BOOL drainingTransport;
@property (nonatomic, assign) uint64_t pendingStartGeneration;
@property (nonatomic, assign) BOOL switchingTarget;

@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSNumber *> *pendingWritePropByMsgId;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, CMParameterWriteState *> *paramWriteStates;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, CMParameterWriteState *> *paramWriteByMsgId;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSNumber *> *zoomExternalMsgIdByWireMsgId;
@property (nonatomic, strong) NSMutableArray<NSDictionary *> *deferredControlPackets;
@property (nonatomic, assign) BOOL deferredFlushScheduled;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSDictionary *> *pendingReadByMsgId;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSNumber *> *propWriteGen;
@property (atomic, copy) NSSet<NSNumber *> *readOnlyPropsSnapshot;
@property (nonatomic, assign) uint64_t extendedReadSeq;
@property (nonatomic, strong) NSMutableSet<NSNumber *> *extendedRepliedProps;

@property (nonatomic, strong, nullable) dispatch_source_t heartbeatTimer;
@property (nonatomic, assign) NSTimeInterval lastRxMonotonic;
@property (nonatomic, assign) NSTimeInterval connectedAtMonotonic;
@property (nonatomic, assign) NSTimeInterval reconnectBackoff;

@end

static void cm_subordinate_trampoline(const cm_pb_subordinate_msg_t *msg, void *userdata);

@implementation CMRemoteController

- (instancetype)initWithControllerName:(NSString *)controllerName {
    self = [super init];
    if (self) {
        _controllerName = [controllerName copy] ?: @"CineMonitor";
        _controllerUUID = [[NSUUID UUID] UUIDString];
        _stateQueue = dispatch_queue_create("com.cinemonitor.protocol.state", DISPATCH_QUEUE_SERIAL);
        _cameraState = [[CMCameraState alloc] init];
        _zoomController = [[CMZoomController alloc] initWithCameraState:_cameraState stateQueue:_stateQueue];
        _zoomController.transport = self;
        _sessionState = CMSessionStateIdle;
        _autoReconnect = YES;
        _pendingWritePropByMsgId = [NSMutableDictionary dictionary];
        _paramWriteStates = [NSMutableDictionary dictionary];
        _paramWriteByMsgId = [NSMutableDictionary dictionary];
        _zoomExternalMsgIdByWireMsgId = [NSMutableDictionary dictionary];
        _deferredControlPackets = [NSMutableArray array];
        _deferredFlushScheduled = NO;
        _pendingReadByMsgId = [NSMutableDictionary dictionary];
        _propWriteGen = [NSMutableDictionary dictionary];
        _extendedRepliedProps = [NSMutableSet set];
        _readOnlyPropsSnapshot = [NSSet set];
        _reconnectBackoff = 2.0;
        NSDictionary<NSString *, NSString *> *env = [NSProcessInfo processInfo].environment;
        _diagEnabled = [env[@"CM_REC_DIAG"] isEqualToString:@"1"] || [env[@"CM_DEBUG_RECORD_DIAG"] isEqualToString:@"1"];
    }
    return self;
}

- (void)dealloc {
    [self stopHeartbeatTimer];
}

- (void)setWebrtcTransport:(id<CMWebRTCTransport>)webrtcTransport {
    _webrtcTransport = webrtcTransport;
    _webrtcTransport.transportDelegate = self;
}

#pragma mark - Connection Lifecycle

- (void)connectToHost:(NSString *)host port:(uint16_t)port pin:(NSString *)pin {
    dispatch_async(self.stateQueue, ^{
        if (!self.drainingTransport && (self.dcOpen || self.ws || self.wsAuthorized)) {
            self.switchingTarget = YES;
            [self teardownSessionClean:YES scheduleReconnect:NO];
            self.switchingTarget = NO;
        }
        self.targetHost = [host copy];
        self.targetPort = (port > 0) ? port : 2222;
        self.targetPIN = [pin copy];
        self.wantConnected = YES;
        self.reconnectBackoff = 2.0;
        self.sessionGen++;
        [self startAttemptForGeneration:self.sessionGen];
    });
}

- (void)startAttemptForGeneration:(uint64_t)gen {
    if (gen != self.sessionGen || !self.wantConnected) return;
    if (self.drainingTransport) {
        self.pendingStartGeneration = gen;
        return;
    }
    [self stopHeartbeatTimer];
    [self.ws close];
    self.ws = nil;
    self.wsAuthorized = NO;
    self.dcOpen = NO;
    self.helloCompleted = NO;
    self.recCommandInFlight = NO;
    [self resetParameterWriteStateForTeardown];

    [self updateSessionState:CMSessionStateConnecting
                      detail:[NSString stringWithFormat:@"%@:%u", self.targetHost, (unsigned)self.targetPort]];

    CMWebSocketClient *ws = [[CMWebSocketClient alloc] init];
    ws.delegate = self;
    self.ws = ws;
    [ws connectToHost:self.targetHost port:self.targetPort path:@"/" timeout:10.0];
    // A WebSocket can authorize while the ICE/DataChannel handshake stalls.
    // The initial UI timeout alone does not cover reconnections.
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 12 * NSEC_PER_SEC), self.stateQueue, ^{
        CMRemoteController *s = weakSelf;
        if (!s || s.sessionGen != gen || s.ws != ws || s.helloCompleted || !s.wantConnected) return;
        [s teardownSessionClean:NO scheduleReconnect:YES];
    });
}

- (void)refreshPortForHost:(NSString *)host port:(uint16_t)port {
    dispatch_async(self.stateQueue, ^{
        if (!self.wantConnected || !port || ![host isEqualToString:self.targetHost] ||
            self.sessionState != CMSessionStateReconnecting || self.targetPort == port) return;
        self.targetPort = port;
        // Invalidate the queued backoff and immediately use the new endpoint.
        self.sessionGen++;
        self.reconnectBackoff = 2.0;
        [self startAttemptForGeneration:self.sessionGen];
    });
}

- (void)retryMissingStream {
    dispatch_async(self.stateQueue, ^{
        if (!self.wantConnected || !self.dcOpen || self.drainingTransport ||
            self.cameraState.isRecording || self.cameraState.isRecordingPaused || self.recCommandInFlight) return;
        ++self.sessionGen;
        // The camera needs about 8 seconds from StopPreview to listening again.
        self.reconnectBackoff = 11.0;
        [self teardownSessionClean:YES scheduleReconnect:YES];
    });
}

- (void)disconnectCleanly:(BOOL)clean {
    dispatch_async(self.stateQueue, ^{
        self.wantConnected = NO;
        self.sessionGen++;
        [self teardownSessionClean:clean scheduleReconnect:NO];
    });
}

- (BOOL)sendHandoffBye:(CMWebSocketClient *)ws {
    if (!ws.isOpen) return NO;
    NSDictionary *bye = @{@"type": @"bye_message", @"data": @{@"reason": @"app_suspended"}};
    NSData *data = [NSJSONSerialization dataWithJSONObject:bye options:0 error:nil];
    return data && [ws sendText:[[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding]];
}

- (BOOL)sendDisconnectOn:(id<CMWebRTCTransport>)transport {
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    BOOL sent = NO;
    if (cm_pb_encode_disconnect_event(&buf, ++self.nextMsgId)) {
        sent = [transport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
    }
    cm_pb_buf_free(&buf);
    return sent;
}

- (void)finishDraining:(id<CMWebRTCTransport>)transport {
    [transport closePeerConnection];
    self.drainingTransport = NO;
    uint64_t next = self.pendingStartGeneration;
    self.pendingStartGeneration = 0;
    if (next) [self startAttemptForGeneration:next];
}

- (void)teardownSessionClean:(BOOL)clean scheduleReconnect:(BOOL)shouldReconnect {
    if (self.drainingTransport) {
        if (!self.wantConnected) {
            self.pendingStartGeneration = 0;
            [self updateSessionState:CMSessionStateDisconnected detail:nil];
        }
        return;
    }
    [self stopHeartbeatTimer];
    BOOL wasOpenDC = self.dcOpen;
    BOOL wasAuthWS = self.wsAuthorized && self.ws.isOpen;
    CMWebSocketClient *ws = self.ws;
    id<CMWebRTCTransport> transport = self.webrtcTransport;

    self.dcOpen = NO;
    self.helloCompleted = NO;
    self.wsAuthorized = NO;
    self.recCommandInFlight = NO;
    self.isSwitchingPreviewProfile = NO;
    self.previewSwitchSeq++;
    self.ws = nil;
    [self resetParameterWriteStateForTeardown];
    [self.zoomController resetForDisconnect];

    // Reset backoff if previous session was healthy > 30s
    if (self.connectedAtMonotonic > 0 && (CACurrentMediaTime() - self.connectedAtMonotonic) > 30.0) {
        self.reconnectBackoff = 2.0;
    }
    self.connectedAtMonotonic = 0;

    if (!wasOpenDC && wasAuthWS) {
        // Pre-DataChannel teardown: send bye_message so phone resets its listener
        [self sendWSJSON:@{@"type": @"bye_message", @"data": @{@"reason": @"app_suspended"}} onWS:ws];
        self.drainingTransport = YES;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 300 * NSEC_PER_MSEC), self.stateQueue, ^{
            [ws close];
            [self finishDraining:transport];
        });
    } else if (wasOpenDC && transport && clean) {
        self.drainingTransport = YES;
        // Xiaomi 3.3.2 keeps signaling open. DisconnectEvent can also withdraw
        // its listener. Stop the monitor stream first, then release via signaling.
        BOOL signalHandoff = wasAuthWS &&
            ([self.cameraState.deviceName.lowercaseString hasPrefix:@"xiaomi"] ||
             [self.cameraState.modelName.lowercaseString hasPrefix:@"xiaomi"]);
        if (signalHandoff) {
            cm_pb_buf_t stop;
            cm_pb_buf_init(&stop);
            if (cm_pb_encode_stop_preview(&stop, ++self.nextMsgId)) {
                [transport sendDataChannelData:[NSData dataWithBytes:stop.data length:stop.len]];
            }
            cm_pb_buf_free(&stop);
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 2 * NSEC_PER_SEC), self.stateQueue, ^{
                if (![self sendHandoffBye:ws]) [self sendDisconnectOn:transport];
            });
        } else if (![self sendDisconnectOn:transport] && wasAuthWS) {
            [self sendHandoffBye:ws];
        }
        // Never let a new session cancel the physical close of the old transport.
        int64_t holdMs = signalHandoff ? 2400 : 400;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, holdMs * NSEC_PER_MSEC), self.stateQueue, ^{
            [ws close];
            [transport closeDataChannel];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 800 * NSEC_PER_MSEC), self.stateQueue, ^{
                [self finishDraining:transport];
            });
        });
    } else {
        [ws close];
        [transport closePeerConnection];
    }

    if (self.switchingTarget) return;
    if (shouldReconnect && self.wantConnected && self.autoReconnect) {
        NSTimeInterval delay = clean ? MAX(11.0, self.reconnectBackoff) : self.reconnectBackoff;
        self.reconnectBackoff = MIN(self.reconnectBackoff * 2.0, 15.0);
        uint64_t gen = self.sessionGen;
        [self updateSessionState:CMSessionStateReconnecting
                          detail:[NSString stringWithFormat:@"Reconnecting in %.0fs", delay]];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), self.stateQueue, ^{
            [self startAttemptForGeneration:gen];
        });
    } else {
        [self updateSessionState:CMSessionStateDisconnected detail:nil];
    }
}

#pragma mark - WebSocket Signaling (CMWebSocketClientDelegate)

- (void)webSocketDidOpen:(CMWebSocketClient *)client {
    dispatch_async(self.stateQueue, ^{
        if (client != self.ws) return;
        [self updateSessionState:CMSessionStateAuthenticating detail:@"Handshake"];
        NSDictionary *info = [CMRemoteAuth participantInfoWithUUID:self.controllerUUID
                                                        deviceName:self.controllerName
                                                         modelName:@"iPad Pro"
                                                         slateName:self.controllerName];
        NSString *nonceHex = [CMRemoteAuth generateClientNonceHex];
        [self sendWSJSON:@{
            @"type": @"hello_request",
            @"data": @{@"info": info, @"nonce": nonceHex}
        } onWS:client];
    });
}

- (void)webSocket:(CMWebSocketClient *)client didReceiveText:(NSString *)text {
    dispatch_async(self.stateQueue, ^{
        if (client != self.ws) return;
        NSData *data = [text dataUsingEncoding:NSUTF8StringEncoding];
        NSDictionary *msg = [NSJSONSerialization JSONObjectWithData:data options:0 error:nil];
        if (![msg isKindOfClass:[NSDictionary class]]) return;

        NSString *type = msg[@"type"];
        NSDictionary *payload = [msg[@"data"] isKindOfClass:[NSDictionary class]] ? msg[@"data"] : @{};
        if (_diagEnabled && [type isKindOfClass:[NSString class]] &&
            ([type isEqualToString:@"sdp_offer"] || [type isEqualToString:@"bye_message"])) {
            id sdpVal = payload[@"value"];
            NSUInteger sdpLen = [sdpVal isKindOfClass:[NSString class]] ? [(NSString *)sdpVal length] : 0;
            [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] ws_%@ len=%lu", type, (unsigned long)sdpLen]];
        }

        if ([type isEqualToString:@"hello_response"]) {
            NSDictionary *remoteInfo = [payload[@"info"] isKindOfClass:[NSDictionary class]] ? payload[@"info"] : @{};
            self.cameraState.deviceName = remoteInfo[@"device_name"];
            self.cameraState.modelName = remoteInfo[@"model_name"];
            self.cameraState.slateName = remoteInfo[@"slate_name"];

            if ([payload[@"status"] isEqualToString:@"busy"]) {
                [self notifyErrorCode:-101 message:@"Camera is already controlled by another device"];
                self.wantConnected = NO;
                [self teardownSessionClean:NO scheduleReconnect:NO];
                return;
            }
            NSString *nonceHex = payload[@"nonce"];
            NSString *pwHash = [CMRemoteAuth passwordHashForPIN:(self.targetPIN ?: @"") nonceHex:nonceHex];
            if (!pwHash) {
                [self notifyErrorCode:-102 message:@"Invalid server nonce"];
                [self teardownSessionClean:NO scheduleReconnect:NO];
                return;
            }
            [self sendWSJSON:@{@"type": @"conn_request", @"data": @{@"password": pwHash}} onWS:client];
        } else if ([type isEqualToString:@"conn_response"]) {
            NSString *status = payload[@"status"];
            if ([status isEqualToString:@"authorized"]) {
                self.wsAuthorized = YES;
                [self updateSessionState:CMSessionStateNegotiating detail:self.cameraState.deviceName];
                NSError *err = nil;
                if (self.webrtcTransport && ![self.webrtcTransport preparePeerConnectionWithError:&err]) {
                    [self notifyErrorCode:-103 message:err.localizedDescription ?: @"WebRTC init failed"];
                    [self teardownSessionClean:NO scheduleReconnect:YES];
                }
            } else if ([status isEqualToString:@"busy"]) {
                [self notifyErrorCode:-101 message:@"Camera is busy"];
                self.wantConnected = NO;
                [self teardownSessionClean:NO scheduleReconnect:NO];
            } else {
                // Wrong PIN: do NOT auto-reconnect with wrong password
                self.wantConnected = NO;
                [self updateSessionState:CMSessionStateError detail:@"Authentication failed (wrong PIN)"];
                [self notifyErrorCode:-100 message:@"Authentication failed (wrong PIN)"];
                [self teardownSessionClean:NO scheduleReconnect:NO];
            }
        } else if ([type isEqualToString:@"sdp_offer"]) {
            NSString *sdp = payload[@"value"];
            if (![sdp isKindOfClass:[NSString class]]) return;
            // Phone sometimes sends an initial empty offer (no m= lines)
            if ([sdp rangeOfString:@"\nm="].location == NSNotFound) {
                [self sendWSJSON:@{@"type": @"sdp_answer", @"data": @{@"value": kEmptySDPAnswer}} onWS:client];
                return;
            }
            [self.webrtcTransport handleRemoteSDPOffer:sdp forSubordinateMsgId:0];
        } else if ([type isEqualToString:@"ice_candidate"]) {
            NSString *cand = payload[@"value"];
            if ([cand isKindOfClass:[NSString class]] && [cand hasPrefix:@"candidate:"]) {
                [self.webrtcTransport addRemoteICECandidate:cand sdpMid:nil sdpMLineIndex:0];
            }
        } else if ([type isEqualToString:@"bye_message"]) {
            if (!self.dcOpen) {
                [self teardownSessionClean:NO scheduleReconnect:YES];
            }
        }
    });
}

- (void)webSocket:(CMWebSocketClient *)client didCloseWithCode:(uint16_t)code reason:(nullable NSString *)reason {
    dispatch_async(self.stateQueue, ^{
        if (client != self.ws) return;
        // Normal: phone closes WS once WebRTC DataChannel is up.
        if (!self.dcOpen && self.wantConnected) {
            [self teardownSessionClean:NO scheduleReconnect:YES];
        }
    });
}

- (void)webSocket:(CMWebSocketClient *)client didFailWithError:(NSError *)error {
    dispatch_async(self.stateQueue, ^{
        if (client != self.ws) return;
        if (!self.dcOpen && self.wantConnected) {
            [self notifyErrorCode:(int32_t)error.code message:error.localizedDescription ?: @"Signaling error"];
            [self teardownSessionClean:NO scheduleReconnect:YES];
        }
    });
}

- (void)sendWSJSON:(NSDictionary *)obj onWS:(nullable CMWebSocketClient *)ws {
    if (!ws || !ws.isOpen) return;
    NSData *jsonData = [NSJSONSerialization dataWithJSONObject:obj options:0 error:nil];
    if (!jsonData) return;
    NSString *text = [[NSString alloc] initWithData:jsonData encoding:NSUTF8StringEncoding];
    if (text) [ws sendText:text];
}

#pragma mark - CMWebRTCTransportDelegate

- (void)webrtcTransport:(id)transport
     didCreateSDPAnswer:(NSString *)sdpAnswer
    forSubordinateMsgId:(uint64_t)subordinateMsgId {
    dispatch_async(self.stateQueue, ^{
        if (subordinateMsgId == 0) {
            [self sendWSJSON:@{@"type": @"sdp_answer", @"data": @{@"value": sdpAnswer}} onWS:self.ws];
        } else if (self.dcOpen) {
            NSData *utf8 = [sdpAnswer dataUsingEncoding:NSUTF8StringEncoding];
            cm_pb_buf_t buf;
            cm_pb_buf_init(&buf);
            if (cm_pb_encode_webrtc_sdp_response(&buf, ++self.nextMsgId, subordinateMsgId,
                                                 (const char *)utf8.bytes, utf8.length)) {
                [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
            }
            cm_pb_buf_free(&buf);
        }
    });
}

- (void)webrtcTransport:(id)transport
 didGatherICECandidate:(NSString *)candidateSDP
                sdpMid:(nullable NSString *)sdpMid
         sdpMLineIndex:(int)sdpMLineIndex {
    dispatch_async(self.stateQueue, ^{
        if (self.ws && self.ws.isOpen && candidateSDP.length > 0) {
            [self sendWSJSON:@{@"type": @"ice_candidate", @"data": @{@"value": candidateSDP}} onWS:self.ws];
        }
    });
}

- (void)webrtcTransportDidOpenDataChannel:(id)transport {
    dispatch_async(self.stateQueue, ^{
        if (!self.wantConnected || self.drainingTransport || !self.wsAuthorized || transport != self.webrtcTransport) return;
        self.dcOpen = YES;
        self.lastRxMonotonic = CACurrentMediaTime();

        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_hello_request(&buf, ++self.nextMsgId, self.controllerName.UTF8String)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);
    });
}

- (void)webrtcTransport:(id)transport didReceiveDataChannelData:(NSData *)data {
    if (data.length == 0) return;
    NSData *copied = [data copy];
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen || self.drainingTransport || transport != self.webrtcTransport) return;
        self.lastRxMonotonic = CACurrentMediaTime();
        cm_pb_decode_subordinate_messages((const uint8_t *)copied.bytes, copied.length,
                                          cm_subordinate_trampoline, (__bridge void *)self);
    });
}

- (void)webrtcTransportDidCloseDataChannel:(id)transport {
    dispatch_async(self.stateQueue, ^{
        if (self.dcOpen) {
            [self teardownSessionClean:NO scheduleReconnect:self.wantConnected];
        }
    });
}

- (void)webrtcTransport:(id)transport didChangeConnectionState:(NSString *)state {
    dispatch_async(self.stateQueue, ^{
        if ([state isEqualToString:@"failed"] || [state isEqualToString:@"closed"]) {
            if (self.dcOpen || self.wsAuthorized) {
                [self teardownSessionClean:NO scheduleReconnect:self.wantConnected];
            }
        }
    });
}

#pragma mark - Protobuf Message Dispatch

static void cm_subordinate_trampoline(const cm_pb_subordinate_msg_t *msg, void *userdata) {
    CMRemoteController *self = (__bridge CMRemoteController *)userdata;
    [self handleSubordinateMessage:msg];
}

- (void)handleSubordinateMessage:(const cm_pb_subordinate_msg_t *)m {
    if (_diagEnabled) {
        @synchronized(self) { _diag.totalMessages++; }
    }
    switch (m->kind) {
        case CM_PB_SUB_HEARTBEAT_REQUEST: {
            cm_pb_buf_t buf;
            cm_pb_buf_init(&buf);
            if (cm_pb_encode_heartbeat_response(&buf, ++self.nextMsgId, m->message_id)) {
                [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
            }
            cm_pb_buf_free(&buf);
            break;
        }

        case CM_PB_SUB_HELLO_RESPONSE: {
            self.helloCompleted = YES;
            self.connectedAtMonotonic = CACurrentMediaTime();
            if (m->app_version[0]) {
                self.cameraState.appVersion = [NSString stringWithUTF8String:m->app_version];
            }
            if (m->device_model[0] && self.cameraState.modelName.length == 0) {
                self.cameraState.modelName = [NSString stringWithUTF8String:m->device_model];
            }
            NSMutableArray<NSNumber *> *codecs = [NSMutableArray arrayWithCapacity:m->codec_count];
            for (size_t i = 0; i < m->codec_count; i++) {
                [codecs addObject:@(m->codecs[i])];
            }
            self.cameraState.supportedVideoCodecs = codecs;

            // Remember last connected camera metadata (PIN stays strictly in Keychain).
            if (self.targetHost.length > 0) {
                NSString *camKey = [NSString stringWithFormat:@"manual-%@:%u",
                                    self.targetHost.lowercaseString, (unsigned)self.targetPort];
                [CMRemoteAuth saveLastConnectedCameraWithKey:camKey
                                                        host:self.targetHost
                                                        port:self.targetPort
                                                  deviceName:self.cameraState.deviceName];
            }

            [self startHeartbeatTimer];
            [self readAllPropertiesInternal];
            [self updateSessionState:CMSessionStateConnected detail:self.cameraState.deviceName];
            break;
        }

        case CM_PB_SUB_READ_PROPERTY_RESPONSE:
        case CM_PB_SUB_PROPERTY_CHANGED_EVENT: {
            if (_diagEnabled) {
                @synchronized(self) {
                    if (m->kind == CM_PB_SUB_READ_PROPERTY_RESPONSE) _diag.readPropResp++;
                    else _diag.propChanged++;
                    if (m->has_property) {
                        int pid = (int)m->property.id;
                        if (pid >= 0 && pid < 64) _diag.propertyHistogram[pid]++;
                        if (pid == CM_PB_PROP_RECORDING_STATE) _diag.recordingStateMsgs++;
                        else if (pid == CM_PB_PROP_RECORDING_FORMAT) _diag.recordingFormatMsgs++;
                        else _diag.otherPropMsgs++;
                    }
                }
            }
            if (m->has_property) {
                [self handleIncomingCameraProperty:&m->property
                                              kind:m->kind
                               controllerMessageId:m->controller_message_id];
            }
            break;
        }

        case CM_PB_SUB_WRITE_PROPERTY_RESPONSE: {
            BOOL ok = (m->status_code == 0 || m->status_code == 1);
            cm_pb_property_id_t pid = CM_PB_PROP_UNSPECIFIED;
            uint64_t matchedMsgId = 0;
            CMParameterWriteState *paramState = nil;
            BOOL matched = [self resolveWriteResponseControllerId:m->controller_message_id
                                                    echoProperty:(m->has_property ? &m->property : NULL)
                                                            propId:&pid
                                                           msgId:&matchedMsgId
                                                           state:&paramState];
            if (!matched) {
                // Contract P1-14: missing/0/unmatched controller_message_id NEVER guesses FIFO
                // and NEVER clears the pending table. Log + count only; TTL resolves in-flight writes.
                @synchronized(self) { _diag.unmatchedWriteResponses++; }
                NSLog(@"[WRITE] unmatched write response controller_message_id=%llu status=%d",
                      (unsigned long long)m->controller_message_id, m->status_code);
                break;
            }

            if (pid == CM_PB_PROP_CAM_ZOOM) {
                uint64_t zoomMsgId = [self consumeZoomExternalMsgIdForWireMsgId:matchedMsgId];
                BOOL silentlyRetried = [self.zoomController zoomController:self.zoomController
                                       zoomWriteCompletedWithMessageId:zoomMsgId
                                                            success:ok];
                if (ok) {
                    if (m->has_property) {
                        [self applyCameraEchoProperty:&m->property];
                    }
                    // Rule 9: successful zoom write without echo property does NOT immediately
                    // read back CAM_ZOOM; the 280ms post-release calibration (or failure) does.
                    break;
                }
                if (silentlyRetried) {
                    break;
                }
                // Rollback + readback are handled inside CMZoomController; report failure.
                if (m->has_property) {
                    [self applyCameraEchoProperty:&m->property];
                }
                [self notifyFailureForPropId:CM_PB_PROP_CAM_ZOOM
                                    paramKey:@"zoom"
                                      target:nil
                                    rangeMin:nil
                                    rangeMax:nil
                                      isAuto:NO
                                   errorCode:[self errorCodeForCameraStatus:m->status_code
                                                                     rangeMin:nil
                                                                     rangeMax:nil]
                                  statusCode:m->status_code];
                break;
            }

            if (pid == CM_PB_PROP_ACTIVE_CAM) {
                [self.zoomController handleActiveCamWriteCompletedSuccess:ok];
                if (!ok) {
                    if (m->has_property) {
                        [self applyCameraEchoProperty:&m->property];
                    } else {
                        [self sendReadProperty:pid];
                    }
                    [self notifyFailureForPropId:pid
                                        paramKey:@"lens"
                                          target:nil
                                        rangeMin:nil
                                        rangeMax:nil
                                          isAuto:NO
                                       errorCode:[self errorCodeForCameraStatus:m->status_code
                                                                         rangeMin:nil
                                                                         rangeMax:nil]
                                      statusCode:m->status_code];
                } else if (m->has_property) {
                    [self applyCameraEchoProperty:&m->property];
                }
                break;
            }

            if (paramState != nil) {
                [self handleParamWriteResponseForState:paramState
                                            statusCode:m->status_code
                                          echoProperty:(m->has_property ? &m->property : NULL)
                                                 msgId:matchedMsgId];
                break;
            }

            // Fallback for any direct (non-coalesced) property write.
            if (!ok) {
                if (m->has_property) {
                    [self applyCameraEchoProperty:&m->property];
                } else if (pid != CM_PB_PROP_UNSPECIFIED) {
                    [self sendReadProperty:pid];
                }
                if (pid != CM_PB_PROP_UNSPECIFIED) {
                    [self notifyFailureForPropId:pid
                                        paramKey:[self paramKeyForPropertyId:pid]
                                          target:nil
                                        rangeMin:nil
                                        rangeMax:nil
                                          isAuto:NO
                                       errorCode:[self errorCodeForCameraStatus:m->status_code
                                                                         rangeMin:nil
                                                                         rangeMax:nil]
                                      statusCode:m->status_code];
                } else {
                    [self notifyWriteFailureForProperty:pid statusCode:m->status_code];
                }
            } else if (m->has_property) {
                [self applyCameraEchoProperty:&m->property];
            } else if (pid != CM_PB_PROP_UNSPECIFIED) {
                [self sendReadProperty:pid];
            }
            break;
        }

        case CM_PB_SUB_START_PREVIEW_RESPONSE: {
            // status_code == 2 (START_PREVIEW_STATUS_FAILED) during a preview profile switch -> auto-rollback.
            if (m->status_code != 0 && m->status_code != 1 && self.isSwitchingPreviewProfile) {
                [self handlePreviewSwitchFailureReason:@"相机拒绝该监看帧率，已恢复上一档位"];
            }
            break;
        }

        case CM_PB_SUB_STOP_PREVIEW_RESPONSE: {
            if (self.isSwitchingPreviewProfile && self.awaitingStopPreviewResponse) {
                self.awaitingStopPreviewResponse = NO;
                uint64_t gen = self.sessionGen;
                uint64_t swSeq = self.previewSwitchSeq;
                dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(120 * NSEC_PER_MSEC)), self.stateQueue, ^{
                    [self sendStartPreviewForSwitchGen:gen seq:swSeq];
                });
            }
            break;
        }

        case CM_PB_SUB_WEBRTC_SDP_REQUEST: {
            if (m->sdp_ptr && m->sdp_len > 0) {
                if (_diagEnabled) {
                    @synchronized(self) { _diag.sdpRequests++; }
                    [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] dc_sdp_request msgid=%llu len=%zu", (unsigned long long)m->message_id, m->sdp_len]];
                }
                NSString *sdp = [[NSString alloc] initWithBytes:m->sdp_ptr
                                                         length:m->sdp_len
                                                       encoding:NSUTF8StringEncoding];
                if (sdp) {
                    [self.webrtcTransport handleRemoteSDPOffer:sdp forSubordinateMsgId:m->message_id];
                    [self updateSessionState:CMSessionStatePreviewing detail:self.cameraState.deviceName];
                }
            }
            break;
        }

        case CM_PB_SUB_FRAMES_DROPPED_EVENT: {
            if (_diagEnabled) {
                @synchronized(self) {
                    _diag.framesDroppedEvents++;
                    _diag.lastFramesDropped = m->frames_dropped;
                }
                [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] frames_dropped_event count=%llu", (unsigned long long)m->frames_dropped]];
            }
            break;
        }

        case CM_PB_SUB_START_RECORDING_RESPONSE:
        case CM_PB_SUB_STOP_RECORDING_RESPONSE:
        case CM_PB_SUB_PAUSE_RECORDING_RESPONSE: {
            BOOL wasStart = (m->kind == CM_PB_SUB_START_RECORDING_RESPONSE);
            self.recCommandInFlight = NO;
            if (m->status_code != 0 && m->status_code != 1) {
                [self notifyRecordingFailureIsStart:wasStart statusCode:m->status_code];
            }
            // Always read back authoritative recording state from camera (never optimistic).
            [self sendReadProperty:CM_PB_PROP_RECORDING_STATE];
            break;
        }

        case CM_PB_SUB_DISCONNECT_EVENT:
            [self teardownSessionClean:NO scheduleReconnect:self.wantConnected];
            break;

        case CM_PB_SUB_ERROR_EVENT:
            [self notifyErrorCode:m->status_code
                          message:[NSString stringWithFormat:@"Camera error event (%d)", m->status_code]];
            break;

        default:
            break;
    }
}

#pragma mark - Heartbeat

- (void)startHeartbeatTimer {
    [self stopHeartbeatTimer];
    dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, self.stateQueue);
    dispatch_source_set_timer(timer,
                              dispatch_time(DISPATCH_TIME_NOW, (int64_t)(2.0 * NSEC_PER_SEC)),
                              (uint64_t)(2.0 * NSEC_PER_SEC),
                              (uint64_t)(0.2 * NSEC_PER_SEC));
    __weak typeof(self) weakSelf = self;
    dispatch_source_set_event_handler(timer, ^{
        __strong typeof(weakSelf) strongSelf = weakSelf;
        if (!strongSelf || !strongSelf.dcOpen) return;
        if ((CACurrentMediaTime() - strongSelf.lastRxMonotonic) > 12.0) {
            [strongSelf teardownSessionClean:YES scheduleReconnect:strongSelf.wantConnected];
            return;
        }
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_heartbeat_request(&buf, ++strongSelf.nextMsgId)) {
            [strongSelf.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);
    });
    dispatch_resume(timer);
    self.heartbeatTimer = timer;
}

- (void)stopHeartbeatTimer {
    if (self.heartbeatTimer) {
        dispatch_source_cancel(self.heartbeatTimer);
        self.heartbeatTimer = nil;
    }
}

#pragma mark - Preview & Property Reads

- (cm_pb_video_codec_t)preferredVideoCodecForIOS10 {
    // Prefer H.264 if the phone advertises it (iOS 10.3.3 has hardware VideoToolbox decode for H.264 only).
    for (NSNumber *n in self.cameraState.supportedVideoCodecs) {
        if (n.intValue == CM_PB_CODEC_H264) {
            return CM_PB_CODEC_H264;
        }
    }
    return CM_PB_CODEC_H265_MAIN;
}

- (uint32_t)resolvedPreviewFPSForExplicitFPS:(uint32_t)fps {
    if (fps > 0) return fps;
    switch (self.previewProfile) {
        case CMPreviewProfile1080p24: return 24;
        case CMPreviewProfile1080p30: return 30;
        case CMPreviewProfile1080p60: return 60;
        case CMPreviewProfileAutoCap30:
        default: {
            uint32_t camFps = (self.cameraState.fpsDen > 0)
                ? (self.cameraState.fpsNum / self.cameraState.fpsDen) : 30;
            if (camFps == 0) camFps = 30;
            return (camFps > 30) ? 30 : camFps;
        }
    }
}

- (void)startPreviewWithFPS:(uint32_t)fps audioChannels:(uint32_t)audioChannels {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        uint32_t num = [self resolvedPreviewFPSForExplicitFPS:fps];
        uint32_t den = 1;
        cm_pb_video_codec_t codec = [self preferredVideoCodecForIOS10];
        // P2-1: expose negotiated preview codec for decode-path telemetry (I4).
        self.cameraState.activeVideoCodec = (CMRemoteVideoCodec)codec;
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_start_preview(&buf, ++self.nextMsgId,
                                       codec,
                                       num, den, audioChannels ? audioChannels : 2)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);
    });
}

- (void)applyPreviewProfile:(CMPreviewProfile)profile {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) {
            self.previewProfile = profile;
            return;
        }
        BOOL wasPreviewing = (self.sessionState == CMSessionStatePreviewing);
        if (!wasPreviewing) {
            self.previewProfile = profile;
            return;
        }
        if (self.isSwitchingPreviewProfile && self.pendingPreviewProfile == profile) {
            return;
        }

        if (!self.isSwitchingPreviewProfile) {
            self.previousPreviewProfile = self.previewProfile;
        }
        self.pendingPreviewProfile = profile;
        self.previewProfile = profile;
        self.isSwitchingPreviewProfile = YES;
        self.previewSwitchIsRollback = NO;
        [self notifyBeginSwitchingPreviewProfile:profile];
        [self executePreviewRenegotiationForProfile:profile isRollback:NO];
    });
}

- (void)sendStartPreviewForSwitchGen:(uint64_t)gen seq:(uint64_t)swSeq {
    if (self.sessionGen != gen || self.previewSwitchSeq != swSeq || !self.dcOpen) return;
    self.awaitingStopPreviewResponse = NO;
    uint32_t num = [self resolvedPreviewFPSForExplicitFPS:0];
    cm_pb_video_codec_t codec = [self preferredVideoCodecForIOS10];
    self.cameraState.activeVideoCodec = (CMRemoteVideoCodec)codec;
    cm_pb_buf_t startBuf;
    cm_pb_buf_init(&startBuf);
    if (cm_pb_encode_start_preview(&startBuf, ++self.nextMsgId,
                                   codec, num, 1, 2)) {
        [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:startBuf.data length:startBuf.len]];
    }
    cm_pb_buf_free(&startBuf);
}

- (void)executePreviewRenegotiationForProfile:(CMPreviewProfile)profile isRollback:(BOOL)isRollback {
    uint64_t gen = self.sessionGen;
    uint64_t swSeq = ++self.previewSwitchSeq;
    self.awaitingStopPreviewResponse = YES;

    // Notify Media layer to prepare depacketizer/decoder reset while keeping last frame on screen.
    if ([self.webrtcTransport respondsToSelector:@selector(prepareForPreviewRenegotiation)]) {
        [self.webrtcTransport prepareForPreviewRenegotiation];
    }

    cm_pb_buf_t stopBuf;
    cm_pb_buf_init(&stopBuf);
    if (cm_pb_encode_stop_preview(&stopBuf, ++self.nextMsgId)) {
        [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:stopBuf.data length:stopBuf.len]];
    }
    cm_pb_buf_free(&stopBuf);

    // Wait for StopPreviewResponse (handled above) with 450ms fallback if phone omits response.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(450 * NSEC_PER_MSEC)), self.stateQueue, ^{
        if (self.awaitingStopPreviewResponse) {
            [self sendStartPreviewForSwitchGen:gen seq:swSeq];
        }
    });

    // 4.5s recovery watchdog: if no new frame decodes, auto-rollback to previousPreviewProfile.
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(4.5 * NSEC_PER_SEC)), self.stateQueue, ^{
        if (self.sessionGen != gen || self.previewSwitchSeq != swSeq || !self.isSwitchingPreviewProfile) return;
        if (!isRollback) {
            [self handlePreviewSwitchFailureReason:@"切换监看帧率超时，已自动回退至上一档位"];
        } else {
            self.isSwitchingPreviewProfile = NO;
            [self notifyCompleteSwitchingPreviewProfile:self.previewProfile
                                                success:NO
                                                 reason:@"监看流恢复超时，请检查网络连接"];
        }
    });
}

- (void)handlePreviewSwitchFailureReason:(NSString *)reason {
    if (!self.isSwitchingPreviewProfile) return;
    if (self.previewSwitchIsRollback) {
        self.isSwitchingPreviewProfile = NO;
        [self notifyCompleteSwitchingPreviewProfile:self.previewProfile success:NO reason:reason];
        return;
    }
    self.previewSwitchIsRollback = YES;
    CMPreviewProfile fallback = self.previousPreviewProfile;
    self.previewProfile = fallback;
    self.pendingPreviewProfile = fallback;
    [self notifyCompleteSwitchingPreviewProfile:fallback success:NO reason:reason];
    [self executePreviewRenegotiationForProfile:fallback isRollback:YES];
}

- (void)notifyPreviewStreamRecovered {
    dispatch_async(self.stateQueue, ^{
        if (!self.isSwitchingPreviewProfile) return;
        self.isSwitchingPreviewProfile = NO;
        self.previewSwitchSeq++;
        BOOL wasRollback = self.previewSwitchIsRollback;
        self.previewSwitchIsRollback = NO;
        if (!wasRollback) {
            [self notifyCompleteSwitchingPreviewProfile:self.previewProfile success:YES reason:nil];
        }
    });
}

- (void)stopPreview {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_stop_preview(&buf, ++self.nextMsgId)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);
        self.cameraState.activeVideoCodec = CMRemoteVideoCodecUnspecified;
        if (self.sessionState == CMSessionStatePreviewing) {
            [self updateSessionState:CMSessionStateConnected detail:self.cameraState.deviceName];
        }
    });
}

- (void)readAllProperties {
    dispatch_async(self.stateQueue, ^{
        [self readAllPropertiesInternal];
    });
}

- (void)readAllPropertiesInternal {
    if (!self.dcOpen) return;
    size_t count = sizeof(kCorePropertyIds) / sizeof(kCorePropertyIds[0]);
    for (size_t i = 0; i < count; i++) {
        [self sendReadProperty:kCorePropertyIds[i]];
    }
    // P2-4: extended properties are read asynchronously with a 2s watchdog. 43/44 are outside
    // the camera app's PropertyId enum and crash it if requested (see kExtendedPropertyIds note);
    // mark them unsupported locally without ever sending a read.
    [self.extendedRepliedProps removeAllObjects];
    if (!self.cameraState.continuousRecordingUnsupported || !self.cameraState.flickerFreeShutterUnsupported) {
        self.cameraState.continuousRecordingUnsupported = YES;
        self.cameraState.flickerFreeShutterUnsupported = YES;
        [self notifyPropertyUpdate:CM_PB_PROP_CONTINUOUS_RECORDING];
        [self notifyPropertyUpdate:CM_PB_PROP_FLICKER_FREE_SHUTTER];
    }
    uint64_t extSeq = ++self.extendedReadSeq;
    size_t extCount = sizeof(kExtendedPropertyIds) / sizeof(kExtendedPropertyIds[0]);
    for (size_t i = 0; i < extCount; i++) {
        [self sendReadProperty:kExtendedPropertyIds[i]];
    }
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kExtendedReadTimeoutSec * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self || self.extendedReadSeq != extSeq) return;
        // Defensive: keep unsupported markers set if the state was reset meanwhile.
        if (![self.extendedRepliedProps containsObject:@((int)CM_PB_PROP_CONTINUOUS_RECORDING)] &&
            !self.cameraState.continuousRecordingUnsupported) {
            self.cameraState.continuousRecordingUnsupported = YES;
            [self notifyPropertyUpdate:CM_PB_PROP_CONTINUOUS_RECORDING];
        }
        if (![self.extendedRepliedProps containsObject:@((int)CM_PB_PROP_FLICKER_FREE_SHUTTER)] &&
            !self.cameraState.flickerFreeShutterUnsupported) {
            self.cameraState.flickerFreeShutterUnsupported = YES;
            [self notifyPropertyUpdate:CM_PB_PROP_FLICKER_FREE_SHUTTER];
        }
    });
}

- (void)sendReadProperty:(cm_pb_property_id_t)propId {
    if (!self.dcOpen) return;
    if (CMPropertyIsUnsafeToRequest(propId)) {
        // Never send unknown PropertyId enum values to the camera (fatal camera crash, BUG-1).
        return;
    }
    uint64_t msgId = ++self.nextMsgId;
    uint64_t gen = [self.propWriteGen[@((int)propId)] unsignedLongLongValue];
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    if (cm_pb_encode_read_property(&buf, msgId, propId)) {
        NSData *payload = [NSData dataWithBytes:buf.data length:buf.len];
        BOOL sent = [self.webrtcTransport sendDataChannelData:payload];
        if (sent) {
            self.pendingReadByMsgId[@(msgId)] = @{@"prop": @((int)propId), @"gen": @(gen)};
            if (self.pendingReadByMsgId.count > 256) {
                [self.pendingReadByMsgId removeAllObjects];
            }
        }
    }
    cm_pb_buf_free(&buf);
}

#pragma mark - Camera Controls

- (void)recordPendingWriteMsgId:(uint64_t)msgId propId:(cm_pb_property_id_t)propId {
    self.pendingWritePropByMsgId[@(msgId)] = @(propId);
}

- (NSSet<NSNumber *> *)readOnlyProps {
    NSSet<NSNumber *> *snap = self.readOnlyPropsSnapshot;
    return snap ?: [NSSet set];
}

#pragma mark - P1-14 Parameter Write Coalescer (always on stateQueue)

- (CMWriteErrorCode)errorCodeForCameraStatus:(int32_t)status
                                    rangeMin:(nullable NSNumber *)rangeMin
                                    rangeMax:(nullable NSNumber *)rangeMax {
    switch (status) {
        case 0:
        case 1:
            return CMWriteErrorCodeUnknown; // success
        case 2:
            return (rangeMin != nil && rangeMax != nil) ? CMWriteErrorCodeOutOfRange : CMWriteErrorCodeInvalidValue;
        case 3:
            return CMWriteErrorCodeReadOnly;
        default:
            return CMWriteErrorCodeUnknown;
    }
}

- (NSString *)reasonForWriteErrorCode:(CMWriteErrorCode)code statusCode:(int32_t)statusCode {
    switch (code) {
        case CMWriteErrorCodeInvalidValue: return @"参数值无效";
        case CMWriteErrorCodeOutOfRange: return @"参数值超出范围或当前镜头不支持，已恢复真实值";
        case CMWriteErrorCodeReadOnly: return @"当前模式下该参数为只读，无法修改";
        case CMWriteErrorCodeTimeout: return @"参数写入超时，已恢复相机值";
        case CMWriteErrorCodeDisconnected: return @"连接已断开，参数写入失败";
        case CMWriteErrorCodeSendFailed: return @"参数写入发送失败";
        case CMWriteErrorCodeUnknown:
        default:
            switch (statusCode) {
                case 2: return @"参数值超出范围或当前镜头不支持，已恢复真实值";
                case 3: return @"当前模式下该参数为只读，无法修改";
                case 4: return @"参数修改存在告警，已回读相机状态";
                case 5: return @"该修改需要在相机端确认";
                default: return @"相机拒绝修改参数，已恢复真实值";
            }
    }
}

- (NSString *)paramKeyForPropertyId:(cm_pb_property_id_t)propId {
    switch (propId) {
        case CM_PB_PROP_CAM_SENSIBILITY: return @"iso";
        case CM_PB_PROP_CAM_WHITE_BALANCE: return @"wb";
        case CM_PB_PROP_CAM_TINT: return @"tint";
        case CM_PB_PROP_CAM_SHUTTER: return @"shutter";
        case CM_PB_PROP_CAM_FOCUS: return @"focus";
        case CM_PB_PROP_CAM_EXPOSURE_COMP: return @"ev";
        case CM_PB_PROP_CAM_STABILIZATION: return @"stabilization";
        case CM_PB_PROP_CAM_APERTURE: return @"aperture";
        case CM_PB_PROP_CAM_LIGHT: return @"light";
        case CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE: return @"ae_pref";
        case CM_PB_PROP_CAM_FRAMERATE: return @"fps";
        case CM_PB_PROP_CAM_ZOOM: return @"zoom";
        case CM_PB_PROP_ACTIVE_CAM: return @"lens";
        case CM_PB_PROP_LUT: return @"lut";
        case CM_PB_PROP_CAM_POINT_OF_INTEREST: return @"poi";
        default: return @"param";
    }
}

- (void)applyCameraEchoProperty:(const cm_pb_property_t *)prop {
    if (!prop || !prop->has_value) return;
    [self.cameraState applyDecodedProperty:prop];
    [self.zoomController handleCameraPropertyUpdated:prop->id];
    [self notifyPropertyUpdate:prop->id];
}

- (void)markPropertyReadOnly:(cm_pb_property_id_t)propId {
    NSMutableSet<NSNumber *> *set = self.readOnlyPropsSnapshot ?
        [self.readOnlyPropsSnapshot mutableCopy] : [NSMutableSet set];
    [set addObject:@((int)propId)];
    self.readOnlyPropsSnapshot = [set copy];
}

- (void)resetParameterWriteStateForTeardown {
    for (CMParameterWriteState *st in self.paramWriteStates.allValues) {
        st.trailingSeq++;
        st.ttlSeq++;
        st.angleFallbackSeq++;
        st.settleSeq++;
        st.hasPending = NO;
        st.hasInFlight = NO;
        st.hasSettle = NO;
        st.pendingIsFinal = NO;
        st.pendingIsAuto = NO;
        st.pendingEncoder = nil;
        st.pendingFallbackEncoder = nil;
        st.pendingTargetValue = nil;
        st.pendingRangeMin = nil;
        st.pendingRangeMax = nil;
        st.inFlightFallbackEncoder = nil;
        st.inFlightMsgId = 0;
        st.settleTargetValue = nil;
        st.sendAfterAck = NO;
    }
    [self.paramWriteStates removeAllObjects];
    [self.paramWriteByMsgId removeAllObjects];
    [self.zoomExternalMsgIdByWireMsgId removeAllObjects];
    [self.deferredControlPackets removeAllObjects];
    self.deferredFlushScheduled = NO;
    [self.pendingWritePropByMsgId removeAllObjects];
    [self.pendingReadByMsgId removeAllObjects];
    [self.propWriteGen removeAllObjects];
    self.extendedReadSeq++;
    [self.extendedRepliedProps removeAllObjects];
    self.readOnlyPropsSnapshot = [NSSet set];
    self.cameraState.activeVideoCodec = CMRemoteVideoCodecUnspecified;
}

- (CMParameterWriteState *)writeStateForPropId:(cm_pb_property_id_t)propId paramKey:(NSString *)paramKey {
    NSNumber *key = @((int)propId);
    CMParameterWriteState *st = self.paramWriteStates[key];
    if (!st) {
        st = [[CMParameterWriteState alloc] init];
        st.propId = propId;
        self.paramWriteStates[key] = st;
    }
    if (paramKey.length > 0) st.paramKey = paramKey;
    return st;
}

- (BOOL)hasOtherParamWriteInFlightThan:(CMParameterWriteState *)state {
    for (CMParameterWriteState *st in self.paramWriteStates.allValues) {
        if (st != state && st.hasInFlight) return YES;
    }
    return NO;
}

- (void)clearSettleForState:(CMParameterWriteState *)st {
    st.hasSettle = NO;
    st.settleDeadline = 0;
    st.settleTargetValue = nil;
    st.settleIsAuto = NO;
    st.settleIsShutterAngle = NO;
    st.settleSeq++;
}

- (void)beginSettleForState:(CMParameterWriteState *)st {
    st.hasSettle = YES;
    st.settleDeadline = CACurrentMediaTime() + kParamSettleWindowSec;
    st.settleTargetValue = st.inFlightTargetValue;
    st.settleIsAuto = st.inFlightIsAuto;
    st.settleIsShutterAngle = st.inFlightIsShutterAngle;
    uint64_t seq = ++st.settleSeq;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)((kParamSettleWindowSec + 0.020) * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
        if (self.paramWriteStates[@((int)st.propId)] != st) return;
        if (st.settleSeq != seq || !st.hasSettle) return;
        // Settle window elapsed: camera is authoritative again; request a fresh readback.
        st.settleDeadline = CACurrentMediaTime() - 1.0;
        [self sendReadProperty:st.propId];
    });
}

- (BOOL)property:(const cm_pb_property_t *)prop matchesSettleState:(CMParameterWriteState *)st {
    if (st.settleIsAuto) {
        switch (st.propId) {
            case CM_PB_PROP_CAM_SENSIBILITY: return prop->iso_metering == CM_PB_METERING_AUTO;
            case CM_PB_PROP_CAM_WHITE_BALANCE: return prop->wb_metering == CM_PB_METERING_AUTO;
            case CM_PB_PROP_CAM_TINT: return prop->tint_metering == CM_PB_METERING_AUTO;
            case CM_PB_PROP_CAM_SHUTTER: return prop->shutter_metering == CM_PB_METERING_AUTO;
            case CM_PB_PROP_CAM_FOCUS: return prop->focus_is_auto;
            default: return YES;
        }
    }
    NSNumber *targetNum = st.settleTargetValue;
    if (targetNum == nil) return YES;
    double target = targetNum.doubleValue;
    switch (st.propId) {
        case CM_PB_PROP_CAM_SENSIBILITY:
            return fabs((double)prop->iso - target) <= 1.0;
        case CM_PB_PROP_CAM_WHITE_BALANCE:
            return fabs((double)prop->white_balance_kelvin - target) <= 1.0;
        case CM_PB_PROP_CAM_TINT:
            return (double)prop->tint == target;
        case CM_PB_PROP_CAM_SHUTTER: {
            if (st.settleIsShutterAngle) {
                if (prop->has_shutter_angle && fabs((double)prop->shutter_angle - target) <= 0.75) return YES;
                if (prop->has_shutter_speed && prop->shutter_speed.den > 0) {
                    float a = [self.cameraState shutterAngleForSpeedDenominator:prop->shutter_speed.den];
                    return fabs((double)a - target) <= 0.75;
                }
                return NO;
            }
            if (prop->has_shutter_speed && prop->shutter_speed.den > 0) {
                double d = (double)prop->shutter_speed.den;
                return fabs(d - target) <= MAX(1.0, target * 0.02);
            }
            if (prop->has_shutter_angle) {
                float a = [self.cameraState shutterAngleForSpeedDenominator:(uint32_t)llround(target)];
                return fabs((double)prop->shutter_angle - a) <= 0.75;
            }
            return NO;
        }
        case CM_PB_PROP_CAM_EXPOSURE_COMP:
            return fabs((double)prop->exposure_comp_stops - target) <= 0.05;
        case CM_PB_PROP_CAM_FOCUS:
            return !prop->focus_is_auto && prop->has_focus_value &&
                fabs((double)prop->focus_value - target) <= 0.005;
        case CM_PB_PROP_CAM_APERTURE:
            return fabs((double)prop->aperture - target) <= 0.01;
        case CM_PB_PROP_CAM_STABILIZATION:
            return (double)prop->stabilization_level == target;
        case CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE:
            return (double)prop->auto_exposure_preference == target;
        case CM_PB_PROP_CAM_LIGHT:
            return (double)prop->light_value == target;
        case CM_PB_PROP_CAM_FRAMERATE:
            if (prop->playback_fps.den == 0) return NO;
            return fabs(((double)prop->playback_fps.num / (double)prop->playback_fps.den) - target) <= 0.01;
        default:
            return YES;
    }
}

- (BOOL)shouldAcceptCameraProperty:(const cm_pb_property_t *)prop now:(NSTimeInterval)now {
    if (!prop) return NO;
    CMParameterWriteState *st = self.paramWriteStates[@((int)prop->id)];
    if (!st || !st.hasSettle) return YES;
    if (now >= st.settleDeadline) {
        [self clearSettleForState:st];
        return YES;
    }
    if ([self property:prop matchesSettleState:st]) {
        [self clearSettleForState:st];
        return YES;
    }
    return NO; // stale readback inside settle window -> ignore (contract P1-14)
}

- (void)handleIncomingCameraProperty:(const cm_pb_property_t *)prop
                                kind:(cm_pb_subordinate_kind_t)kind
                 controllerMessageId:(uint64_t)controllerMsgId {
    if (!prop) return;
    if (!prop->has_value && prop->id != CM_PB_PROP_CLOUD_STATE) return;
    cm_pb_property_id_t pid = prop->id;
    if (kind == CM_PB_SUB_READ_PROPERTY_RESPONSE && controllerMsgId != 0) {
        NSDictionary *entry = self.pendingReadByMsgId[@(controllerMsgId)];
        if (!entry) return; // unmatched read response -> discard (contract P1-14)
        [self.pendingReadByMsgId removeObjectForKey:@(controllerMsgId)];
        if ([entry[@"prop"] intValue] != (int)pid) return;
        uint64_t reqGen = [entry[@"gen"] unsignedLongLongValue];
        uint64_t curGen = [self.propWriteGen[@((int)pid)] unsignedLongLongValue];
        if (pid == CM_PB_PROP_CAM_FOCUS) {
            CMParameterWriteState *st = self.paramWriteStates[@((int)pid)];
            // A read explicitly issued for this write may verify the in-flight
            // value even if the finger has since queued a newer position.
            if (st.hasInFlight && st.focusCheckId == controllerMsgId) {
                st.focusCheckId = 0;
                if (prop->has_focus_value && !prop->focus_is_auto &&
                    prop->focus_is_locked == st.inFlightFocusLock &&
                    fabs(prop->focus_value - st.inFlightTargetValue.doubleValue) <= 0.005) {
                    uint64_t sent = st.inFlightMsgId;
                    [self.pendingWritePropByMsgId removeObjectForKey:@(sent)];
                    [self.paramWriteByMsgId removeObjectForKey:@(sent)];
                    [self handleParamWriteResponseForState:st statusCode:1 echoProperty:prop msgId:sent];
                }
                return;
            }
        }
        if (reqGen != curGen) return; // expired by a newer write -> discard
    }
    // Note: Blackmagic firmware observed on Xiaomi M2101K9G omits controller_message_id
    // (0) on read/write responses; those are handled as push/readback with settle filtering.
    if (![self shouldAcceptCameraProperty:prop now:CACurrentMediaTime()]) {
        return;
    }
    [self.extendedRepliedProps addObject:@((int)pid)];
    [self.cameraState applyDecodedProperty:prop];
    [self.zoomController handleCameraPropertyUpdated:pid];
    [self notifyPropertyUpdate:pid];
}

- (BOOL)resolveWriteResponseControllerId:(uint64_t)controllerMsgId
                            echoProperty:(const cm_pb_property_t * _Nullable)echoProp
                                  propId:(cm_pb_property_id_t *)outPropId
                                   msgId:(uint64_t *)outMsgId
                                   state:(CMParameterWriteState * _Nullable * _Nullable)outState {
    uint64_t matchedMsgId = 0;
    NSNumber *mapped = nil;
    if (controllerMsgId > 0) {
        mapped = self.pendingWritePropByMsgId[@(controllerMsgId)];
        if (!mapped) return NO; // exact match required; never guess FIFO
        matchedMsgId = controllerMsgId;
    } else {
        // Missing/0 controller_message_id: firmware compatibility fallback only when the
        // match is unambiguous (echo property id, or exactly one outstanding write).
        if (echoProp != NULL) {
            NSNumber *foundKey = nil;
            for (NSNumber *key in self.pendingWritePropByMsgId) {
                if ([self.pendingWritePropByMsgId[key] intValue] == (int)echoProp->id) {
                    foundKey = key;
                    break;
                }
            }
            if (foundKey) {
                matchedMsgId = foundKey.unsignedLongLongValue;
                mapped = self.pendingWritePropByMsgId[foundKey];
            }
        }
        if (!mapped && self.pendingWritePropByMsgId.count == 1) {
            NSNumber *onlyKey = self.pendingWritePropByMsgId.allKeys.firstObject;
            matchedMsgId = onlyKey.unsignedLongLongValue;
            mapped = self.pendingWritePropByMsgId[onlyKey];
        }
        if (!mapped) return NO; // ambiguous -> unmatched, never guess FIFO
        @synchronized(self) { _diag.controllerIdMissingMatches++; }
    }
    [self.pendingWritePropByMsgId removeObjectForKey:@(matchedMsgId)];
    CMParameterWriteState *st = self.paramWriteByMsgId[@(matchedMsgId)];
    if (st) {
        [self.paramWriteByMsgId removeObjectForKey:@(matchedMsgId)];
    }
    *outPropId = (cm_pb_property_id_t)mapped.intValue;
    *outMsgId = matchedMsgId;
    if (outState) *outState = st;
    return YES;
}

- (void)enqueueWriteForPropId:(cm_pb_property_id_t)propId
                     paramKey:(NSString *)paramKey
                       isAuto:(BOOL)isAuto
                        final:(BOOL)isFinal
                  targetValue:(nullable NSNumber *)targetValue
                     rangeMin:(nullable NSNumber *)rangeMin
                     rangeMax:(nullable NSNumber *)rangeMax
                      encoder:(CMParamEncoderBlock)encoder
              fallbackEncoder:(nullable CMParamEncoderBlock)fallbackEncoder
              isShutterAngle:(BOOL)isShutterAngle
               shutterAngleDeg:(float)angleDeg
                  fallbackDen:(uint32_t)fallbackDen {
    CMParameterWriteState *st = [self writeStateForPropId:propId paramKey:paramKey];
    // Bump write generation: any read response issued before this write is now expired.
    uint64_t gen = [self.propWriteGen[@((int)propId)] unsignedLongLongValue] + 1;
    self.propWriteGen[@((int)propId)] = @(gen);

    st.hasPending = YES;
    st.pendingIsFinal = isFinal || isAuto;
    st.pendingIsAuto = isAuto;
    st.pendingTargetValue = targetValue;
    st.pendingRangeMin = rangeMin;
    st.pendingRangeMax = rangeMax;
    st.pendingEncoder = encoder;
    st.pendingFallbackEncoder = fallbackEncoder;
    st.pendingIsShutterAngle = isShutterAngle;
    st.pendingShutterAngleDeg = angleDeg;
    st.pendingFallbackDen = fallbackDen;
    st.fallbackConsumed = NO;

    if (isAuto) {
        // AUTO metering write is never throttled; wait for in-flight ACK if any.
        st.trailingSeq++;
        st.sendAfterAck = YES;
        if (!st.hasInFlight) {
            [self drivePendingForState:st immediate:YES];
        }
        return;
    }
    if (st.hasInFlight) {
        if (isFinal) {
            st.sendAfterAck = YES;
            st.trailingSeq++;
        }
        return;
    }
    NSTimeInterval now = CACurrentMediaTime();
    NSTimeInterval elapsed = now - st.lastSentAt;
    if (isFinal || elapsed >= CMWriteInterval(st.propId)) {
        st.trailingSeq++;
        [self drivePendingForState:st immediate:YES];
    } else {
        [self scheduleTrailingForState:st delay:(CMWriteInterval(st.propId) - elapsed)];
    }
}

- (void)scheduleTrailingForState:(CMParameterWriteState *)st delay:(NSTimeInterval)delay {
    uint64_t seq = ++st.trailingSeq;
    NSTimeInterval d = MAX(0.005, delay);
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(d * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
        if (self.paramWriteStates[@((int)st.propId)] != st) return;
        if (st.trailingSeq != seq || !st.hasPending || st.hasInFlight) return;
        [self drivePendingForState:st immediate:st.pendingIsFinal];
    });
}

- (void)reportSendFailureForState:(CMParameterWriteState *)st errorCode:(CMWriteErrorCode)errorCode {
    // Keep pending target ("不丢 pending"); report failure.
    [self notifyFailureForPropId:st.propId
                        paramKey:st.paramKey.length ? st.paramKey : [self paramKeyForPropertyId:st.propId]
                          target:st.pendingTargetValue
                        rangeMin:st.pendingRangeMin
                        rangeMax:st.pendingRangeMax
                          isAuto:st.pendingIsAuto
                       errorCode:errorCode
                      statusCode:-1];
}

- (void)drivePendingForState:(CMParameterWriteState *)st immediate:(BOOL)immediate {
    if (!st.hasPending || st.hasInFlight) return;
    if (!self.dcOpen) {
        [self reportSendFailureForState:st errorCode:CMWriteErrorCodeDisconnected];
        return;
    }
    // Keep at most one outstanding property write so missing-controller_message_id firmware
    // responses remain unambiguous (never FIFO-guess). Serialize stateful writes.
    if (self.pendingWritePropByMsgId.count > 0 ||
        [self.zoomController hasInFlightZoomWrite] ||
        self.zoomController.machineState == CMZoomMachineStateSwitchingLens) {
        uint64_t seq = ++st.trailingSeq;
        __weak typeof(self) weakSelf = self;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.015 * NSEC_PER_SEC)), self.stateQueue, ^{
            __strong typeof(weakSelf) self = weakSelf;
            if (!self) return;
            if (self.paramWriteStates[@((int)st.propId)] != st) return;
            if (st.trailingSeq != seq || !st.hasPending || st.hasInFlight) return;
            [self drivePendingForState:st immediate:immediate];
        });
        return;
    }
    BOOL forceImmediate = immediate || st.pendingIsFinal || st.pendingIsAuto;
    if (!forceImmediate) {
        NSTimeInterval elapsed = CACurrentMediaTime() - st.lastSentAt;
        if (elapsed < CMWriteInterval(st.propId)) {
            [self scheduleTrailingForState:st delay:(CMWriteInterval(st.propId) - elapsed)];
            return;
        }
    }
    [self sendPendingNowForState:st];
}

- (void)sendPendingNowForState:(CMParameterWriteState *)st {
    if (!st.hasPending || st.hasInFlight) return;
    if (!self.dcOpen) {
        [self reportSendFailureForState:st errorCode:CMWriteErrorCodeDisconnected];
        return;
    }
    if (!self.webrtcTransport) {
        [self reportSendFailureForState:st errorCode:CMWriteErrorCodeSendFailed];
        return;
    }
    st.trailingSeq++;
    uint64_t msgId = ++self.nextMsgId;
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    CMParamEncoderBlock enc = st.pendingEncoder;
    BOOL encoded = enc ? enc(&buf, msgId) : NO;
    if (!encoded || buf.len == 0) {
        cm_pb_buf_free(&buf);
        [self reportSendFailureForState:st errorCode:CMWriteErrorCodeSendFailed];
        return;
    }
    NSData *payload = [NSData dataWithBytes:buf.data length:buf.len];
    cm_pb_buf_free(&buf);
    BOOL sent = [self.webrtcTransport sendDataChannelData:payload];
    if (!sent) {
        [self reportSendFailureForState:st errorCode:CMWriteErrorCodeSendFailed];
        return;
    }
    NSTimeInterval now = CACurrentMediaTime();
    st.hasInFlight = YES;
    st.inFlightMsgId = msgId;
    st.inFlightSentAt = now;
    st.inFlightFocusLock = st.pendingFocusLock;
    st.focusCheckId = 0;
    st.lastSentAt = now;
    st.inFlightTargetValue = st.pendingTargetValue;
    st.inFlightRangeMin = st.pendingRangeMin;
    st.inFlightRangeMax = st.pendingRangeMax;
    st.inFlightIsAuto = st.pendingIsAuto;
    st.inFlightIsShutterAngle = st.pendingIsShutterAngle;
    st.inFlightAngleDeg = st.pendingShutterAngleDeg;
    st.inFlightFallbackEncoder = st.pendingFallbackEncoder;
    st.inFlightFallbackDen = st.pendingFallbackDen;
    st.inFlightFallbackConsumed = st.fallbackConsumed;

    st.hasPending = NO;
    st.pendingIsFinal = NO;
    st.pendingIsAuto = NO;
    st.sendAfterAck = NO;
    st.pendingTargetValue = nil;
    st.pendingRangeMin = nil;
    st.pendingRangeMax = nil;
    st.pendingEncoder = nil;
    st.pendingFallbackEncoder = nil;
    st.pendingIsShutterAngle = NO;

    [self clearSettleForState:st];
    self.pendingWritePropByMsgId[@(msgId)] = @((int)st.propId);
    self.paramWriteByMsgId[@(msgId)] = st;

    // TTL 2000ms: timeout -> readback + WriteFailureInfo(TIMEOUT).
    uint64_t tseq = ++st.ttlSeq;
    __weak typeof(self) weakSelf = self;
    if (st.propId == CM_PB_PROP_CAM_FOCUS && !st.inFlightIsAuto && st.inFlightTargetValue) {
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 150 * NSEC_PER_MSEC), self.stateQueue, ^{
            __strong typeof(weakSelf) self = weakSelf;
            if (!self || self.paramWriteByMsgId[@(msgId)] != st || st.ttlSeq != tseq) return;
            [self sendReadProperty:st.propId];
            st.focusCheckId = self.nextMsgId;
        });
    }
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kParamWriteTTLSec * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
        if (self.paramWriteByMsgId[@(msgId)] != st) return;
        if (st.ttlSeq != tseq || !st.hasInFlight || st.inFlightMsgId != msgId) return;
        [self handleWriteTimeoutForState:st msgId:msgId];
    });

    // P1-7: shutter angle writes fall back once to speed field2 if no response within 300ms.
    if (st.inFlightIsShutterAngle && !st.inFlightIsAuto && st.inFlightFallbackEncoder && !st.inFlightFallbackConsumed) {
        uint64_t fseq = ++st.angleFallbackSeq;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(kShutterAngleFallbackSec * NSEC_PER_SEC)), self.stateQueue, ^{
            __strong typeof(weakSelf) self = weakSelf;
            if (!self) return;
            if (self.paramWriteByMsgId[@(msgId)] != st) return;
            if (st.angleFallbackSeq != fseq || !st.hasInFlight || st.inFlightMsgId != msgId) return;
            if (st.inFlightFallbackConsumed) return;
            [self performShutterAngleFallbackForState:st];
        });
    }
}

- (void)performShutterAngleFallbackForState:(CMParameterWriteState *)st {
    if (!st.hasInFlight || st.inFlightFallbackConsumed || !st.inFlightFallbackEncoder) return;
    if (st.fallbackConsumed) return;
    uint64_t oldMsgId = st.inFlightMsgId;
    uint32_t fallbackDen = st.inFlightFallbackDen;
    CMParamEncoderBlock fallback = st.inFlightFallbackEncoder;

    [self.pendingWritePropByMsgId removeObjectForKey:@(oldMsgId)];
    [self.paramWriteByMsgId removeObjectForKey:@(oldMsgId)];
    st.ttlSeq++;
    st.angleFallbackSeq++;
    st.hasInFlight = NO;
    st.inFlightMsgId = 0;
    st.fallbackConsumed = YES;

    st.hasPending = YES;
    st.pendingIsFinal = YES;
    st.pendingIsAuto = NO;
    st.pendingTargetValue = st.inFlightTargetValue;
    st.pendingRangeMin = st.inFlightRangeMin;
    st.pendingRangeMax = st.inFlightRangeMax;
    st.pendingEncoder = fallback;
    st.pendingFallbackEncoder = nil;
    st.pendingIsShutterAngle = YES; // settle still compares angle / equivalent speed
    st.pendingFallbackDen = fallbackDen;

    NSLog(@"[SHUTTER] angle write fallback den=%u", (unsigned)fallbackDen);
    [self drivePendingForState:st immediate:YES];
}

- (void)handleParamWriteResponseForState:(CMParameterWriteState *)st
                              statusCode:(int32_t)statusCode
                            echoProperty:(const cm_pb_property_t * _Nullable)echoProp
                                   msgId:(uint64_t)msgId {
    if (!st.hasInFlight || st.inFlightMsgId != msgId) return; // stale response
    BOOL ok = (statusCode == 0 || statusCode == 1);
    NSTimeInterval now = CACurrentMediaTime();
    st.ttlSeq++;
    st.angleFallbackSeq++;

    if (ok) {
        st.hasInFlight = NO;
        st.inFlightMsgId = 0;
        if (echoProp) {
            [self applyCameraEchoProperty:echoProp];
        }
        if (st.hasPending) {
            BOOL immediate = st.pendingIsFinal || st.sendAfterAck;
            st.sendAfterAck = NO;
            st.trailingSeq++;
            if (!immediate) {
                NSTimeInterval elapsed = now - st.lastSentAt;
                if (elapsed >= CMWriteInterval(st.propId)) {
                    immediate = YES;
                } else {
                    [self scheduleTrailingForState:st delay:(CMWriteInterval(st.propId) - elapsed)];
                    return;
                }
            }
            [self drivePendingForState:st immediate:immediate];
            return;
        }
        [self beginSettleForState:st];
        if (echoProp && [self property:echoProp matchesSettleState:st]) {
            [self clearSettleForState:st]; // write echo confirmed target
        } else if (!echoProp) {
            [self sendReadProperty:st.propId];
        }
        return;
    }

    // P1-7 special case: shutter angle write rejected with status 2 -> fallback once to speed.
    if (statusCode == 2 && st.inFlightIsShutterAngle && !st.inFlightFallbackConsumed &&
        st.inFlightFallbackEncoder && !st.fallbackConsumed) {
        [self performShutterAngleFallbackForState:st];
        return;
    }

    st.hasInFlight = NO;
    st.inFlightMsgId = 0;
    [self clearSettleForState:st];
    if (statusCode == 3) {
        [self markPropertyReadOnly:st.propId];
    }
    if (echoProp) {
        [self applyCameraEchoProperty:echoProp];
    } else {
        [self sendReadProperty:st.propId];
    }
    CMWriteErrorCode code = [self errorCodeForCameraStatus:statusCode
                                                 rangeMin:st.inFlightRangeMin
                                                 rangeMax:st.inFlightRangeMax];
    [self notifyFailureForPropId:st.propId
                        paramKey:st.paramKey.length ? st.paramKey : [self paramKeyForPropertyId:st.propId]
                          target:st.inFlightTargetValue
                        rangeMin:st.inFlightRangeMin
                        rangeMax:st.inFlightRangeMax
                          isAuto:st.inFlightIsAuto
                       errorCode:code
                      statusCode:statusCode];
    // Newer pending (user kept dragging) is NOT overwritten; drive it now.
    if (st.hasPending) {
        st.trailingSeq++;
        [self drivePendingForState:st immediate:YES];
    }
}

- (void)handleWriteTimeoutForState:(CMParameterWriteState *)st msgId:(uint64_t)msgId {
    if (self.paramWriteByMsgId[@(msgId)] != st) return;
    if (!st.hasInFlight || st.inFlightMsgId != msgId) return;
    [self.pendingWritePropByMsgId removeObjectForKey:@(msgId)];
    [self.paramWriteByMsgId removeObjectForKey:@(msgId)];
    st.hasInFlight = NO;
    st.inFlightMsgId = 0;
    st.ttlSeq++;
    st.angleFallbackSeq++;
    [self clearSettleForState:st];
    if (st.propId == CM_PB_PROP_CAM_FOCUS && st.hasPending && !st.inFlightIsAuto) {
        // Do not roll the UI back for a superseded drag sample. The newest
        // value has its own verification and full timeout.
        [self drivePendingForState:st immediate:YES];
        return;
    }
    [self sendReadProperty:st.propId];
    [self notifyFailureForPropId:st.propId
                        paramKey:st.paramKey.length ? st.paramKey : [self paramKeyForPropertyId:st.propId]
                          target:st.inFlightTargetValue
                        rangeMin:st.inFlightRangeMin
                        rangeMax:st.inFlightRangeMax
                          isAuto:st.inFlightIsAuto
                       errorCode:CMWriteErrorCodeTimeout
                      statusCode:-1];
    if (st.hasPending) {
        st.trailingSeq++;
        [self drivePendingForState:st immediate:YES];
    }
}

- (void)armRecordingInFlightGuardIsStart:(BOOL)isStart {
    self.recCommandInFlight = YES;
    self.recCommandIsStart = isStart;
    uint64_t seq = ++self.recCommandSeq;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(5.0 * NSEC_PER_SEC)), self.stateQueue, ^{
        if (self.recCommandInFlight && self.recCommandSeq == seq) {
            self.recCommandInFlight = NO;
            [self sendReadProperty:CM_PB_PROP_RECORDING_STATE];
        }
    });
}

- (void)startRecordingWithDimScreen:(BOOL)dimScreen {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen || self.recCommandInFlight || self.cameraState.isRecording) return;
        [self armRecordingInFlightGuardIsStart:YES];
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_start_recording(&buf, ++self.nextMsgId, dimScreen)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        } else {
            self.recCommandInFlight = NO;
        }
        cm_pb_buf_free(&buf);
    });
}

- (void)stopRecording {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen || self.recCommandInFlight) return;
        [self armRecordingInFlightGuardIsStart:NO];
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_stop_recording(&buf, ++self.nextMsgId)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        } else {
            self.recCommandInFlight = NO;
        }
        cm_pb_buf_free(&buf);
    });
}

- (void)pauseRecording {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen || self.recCommandInFlight) return;
        [self armRecordingInFlightGuardIsStart:NO];
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_pause_recording(&buf, ++self.nextMsgId)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        } else {
            self.recCommandInFlight = NO;
        }
        cm_pb_buf_free(&buf);
    });
}

- (void)identifyCamera {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_identify(&buf, ++self.nextMsgId)) {
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);
    });
}

- (BOOL)shutterDenRangeMin:(uint32_t *)outMin max:(uint32_t *)outMax {
    double fps = self.cameraState.frameRate;
    if (self.cameraState.fpsNum == 0 || self.cameraState.fpsDen == 0 || fps <= 0.0) {
        return NO;
    }
    uint32_t minD = self.cameraState.shutterMinDen;
    uint32_t maxD = self.cameraState.shutterMaxDen;
    if (minD == 0) minD = (uint32_t)llround(MAX(fps, 1.0));
    if (maxD == 0) maxD = 8000;
    if (minD > maxD) { uint32_t t = minD; minD = maxD; maxD = t; }
    if (outMin) *outMin = minD;
    if (outMax) *outMax = maxD;
    return YES;
}

- (void)setISO:(uint32_t)iso isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        if (!isAuto) {
            if (!self.cameraState.hasIsoRange ||
                iso < self.cameraState.isoMin || iso > self.cameraState.isoMax) {
                uint32_t lo = self.cameraState.isoMin;
                uint32_t hi = self.cameraState.isoMax;
                [self notifyFailureForPropId:CM_PB_PROP_CAM_SENSIBILITY
                                    paramKey:@"iso"
                                      target:@(iso)
                                    rangeMin:@(lo)
                                    rangeMax:@(hi)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
        }
        uint32_t lo = self.cameraState.isoMin;
        uint32_t hi = self.cameraState.isoMax;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_SENSIBILITY
                           paramKey:@"iso"
                             isAuto:isAuto
                              final:isFinal
                        targetValue:(isAuto ? nil : @(iso))
                           rangeMin:(isAuto ? nil : @(lo))
                           rangeMax:(isAuto ? nil : @(hi))
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_iso(buf, msgId, isAuto, iso);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setISO:(uint32_t)iso isAuto:(BOOL)isAuto {
    [self setISO:iso isAuto:isAuto final:YES];
}

- (void)setShutterDisplayMode:(CMShutterDisplayMode)mode {
    dispatch_async(self.stateQueue, ^{
        self.cameraState.shutterDisplayMode = mode;
        [self notifyPropertyUpdate:CM_PB_PROP_CAM_SHUTTER];
    });
}

- (void)setShutterSpeedDenominator:(uint32_t)den isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        uint32_t minD = 0, maxD = 0;
        if (!isAuto) {
            if (![self shutterDenRangeMin:&minD max:&maxD]) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_SHUTTER
                                    paramKey:@"shutter"
                                      target:@(den)
                                    rangeMin:nil
                                    rangeMax:nil
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeInvalidValue
                                  statusCode:-1];
                return;
            }
            if (den < minD || den > maxD) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_SHUTTER
                                    paramKey:@"shutter"
                                      target:@(den)
                                    rangeMin:@(minD)
                                    rangeMax:@(maxD)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_SHUTTER
                           paramKey:@"shutter"
                             isAuto:isAuto
                              final:isFinal
                        targetValue:(isAuto ? nil : @(den))
                           rangeMin:(isAuto ? nil : @(minD))
                           rangeMax:(isAuto ? nil : @(maxD))
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_shutter_speed(buf, msgId, isAuto, den);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setShutterSpeedDenominator:(uint32_t)den isAuto:(BOOL)isAuto {
    [self setShutterSpeedDenominator:den isAuto:isAuto final:YES];
}

- (void)setShutterAngle:(float)angleDegrees isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        uint32_t minD = 0, maxD = 0;
        uint32_t equivDen = 0;
        double rangeMinA = 11.25, rangeMaxA = 360.0;
        if (!isAuto) {
            if (![self shutterDenRangeMin:&minD max:&maxD]) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_SHUTTER
                                    paramKey:@"shutter"
                                      target:@(angleDegrees)
                                    rangeMin:nil
                                    rangeMax:nil
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeInvalidValue
                                  statusCode:-1];
                return;
            }
            double fps = self.cameraState.frameRate;
            double loByDen = 360.0 * fps / (double)maxD;
            double hiByDen = 360.0 * fps / (double)minD;
            rangeMinA = MAX(11.25, loByDen);
            rangeMaxA = MIN(360.0, hiByDen);
            if (rangeMinA > rangeMaxA) { rangeMinA = 11.25; rangeMaxA = 360.0; }
            if (angleDegrees < 11.25f || angleDegrees > 360.0f ||
                (double)angleDegrees < rangeMinA - 0.05 || (double)angleDegrees > rangeMaxA + 0.05) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_SHUTTER
                                    paramKey:@"shutter"
                                      target:@(angleDegrees)
                                    rangeMin:@(rangeMinA)
                                    rangeMax:@(rangeMaxA)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
            double rawDen = 360.0 * fps / (double)angleDegrees;
            uint32_t rounded = (uint32_t)llround(rawDen);
            if (rounded < minD || rounded > maxD) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_SHUTTER
                                    paramKey:@"shutter"
                                      target:@(angleDegrees)
                                    rangeMin:@(rangeMinA)
                                    rangeMax:@(rangeMaxA)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
            equivDen = [self.cameraState shutterSpeedDenominatorForAngle:angleDegrees];
        }
        CMParamEncoderBlock fallback = nil;
        if (!isAuto && equivDen > 0) {
            uint32_t denForFallback = equivDen;
            fallback = ^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                return cm_pb_encode_write_shutter_speed(buf, msgId, NO, denForFallback);
            };
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_SHUTTER
                           paramKey:@"shutter"
                             isAuto:isAuto
                              final:isFinal
                        targetValue:(isAuto ? nil : @(angleDegrees))
                           rangeMin:(isAuto ? nil : @(rangeMinA))
                           rangeMax:(isAuto ? nil : @(rangeMaxA))
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_shutter_angle(buf, msgId, isAuto, angleDegrees);
                            }
                    fallbackEncoder:fallback
                    isShutterAngle:YES
                     shutterAngleDeg:angleDegrees
                        fallbackDen:equivDen];
    });
}

- (void)setShutterAngle:(float)angleDegrees isAuto:(BOOL)isAuto {
    [self setShutterAngle:angleDegrees isAuto:isAuto final:YES];
}

- (void)setWhiteBalanceKelvin:(uint32_t)kelvin isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        if (!isAuto) {
            if (!self.cameraState.hasWBRange ||
                kelvin < self.cameraState.wbMin || kelvin > self.cameraState.wbMax) {
                uint32_t lo = self.cameraState.wbMin;
                uint32_t hi = self.cameraState.wbMax;
                [self notifyFailureForPropId:CM_PB_PROP_CAM_WHITE_BALANCE
                                    paramKey:@"wb"
                                      target:@(kelvin)
                                    rangeMin:@(lo)
                                    rangeMax:@(hi)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
        }
        uint32_t lo = self.cameraState.wbMin;
        uint32_t hi = self.cameraState.wbMax;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_WHITE_BALANCE
                           paramKey:@"wb"
                             isAuto:isAuto
                              final:isFinal
                        targetValue:(isAuto ? nil : @(kelvin))
                           rangeMin:(isAuto ? nil : @(lo))
                           rangeMax:(isAuto ? nil : @(hi))
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_white_balance(buf, msgId, isAuto, kelvin);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setWhiteBalanceKelvin:(uint32_t)kelvin isAuto:(BOOL)isAuto {
    [self setWhiteBalanceKelvin:kelvin isAuto:isAuto final:YES];
}

- (void)setTint:(int32_t)tint isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        if (!isAuto) {
            if (!self.cameraState.hasTintRange ||
                tint < self.cameraState.tintMin || tint > self.cameraState.tintMax) {
                int32_t lo = self.cameraState.tintMin;
                int32_t hi = self.cameraState.tintMax;
                [self notifyFailureForPropId:CM_PB_PROP_CAM_TINT
                                    paramKey:@"tint"
                                      target:@(tint)
                                    rangeMin:@(lo)
                                    rangeMax:@(hi)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
        }
        int32_t lo = self.cameraState.tintMin;
        int32_t hi = self.cameraState.tintMax;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_TINT
                           paramKey:@"tint"
                             isAuto:isAuto
                              final:isFinal
                        targetValue:(isAuto ? nil : @(tint))
                           rangeMin:(isAuto ? nil : @(lo))
                           rangeMax:(isAuto ? nil : @(hi))
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_tint(buf, msgId, isAuto, tint);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setTint:(int32_t)tint isAuto:(BOOL)isAuto {
    [self setTint:tint isAuto:isAuto final:YES];
}

- (void)setExposureCompensation:(float)stops final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        BOOL hasRange = self.cameraState.hasEVRange;
        if (hasRange && (stops < self.cameraState.evMin - 0.0001f || stops > self.cameraState.evMax + 0.0001f)) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_EXPOSURE_COMP
                                paramKey:@"ev"
                                  target:@(stops)
                                rangeMin:@(self.cameraState.evMin)
                                rangeMax:@(self.cameraState.evMax)
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeOutOfRange
                              statusCode:-1];
            return;
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_EXPOSURE_COMP
                           paramKey:@"ev"
                             isAuto:NO
                              final:isFinal
                        targetValue:@(stops)
                           rangeMin:(hasRange ? @(self.cameraState.evMin) : nil)
                           rangeMax:(hasRange ? @(self.cameraState.evMax) : nil)
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_exposure_comp(buf, msgId, stops);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setExposureCompensation:(float)stops {
    [self setExposureCompensation:stops final:YES];
}

- (void)setFocusValue:(float)value isAuto:(BOOL)isAuto final:(BOOL)isFinal {
    dispatch_async(self.stateQueue, ^{
        BOOL hasRange = self.cameraState.hasFocusRange;
        if (!isAuto && hasRange &&
            (value < self.cameraState.focusMin - 0.0001f || value > self.cameraState.focusMax + 0.0001f)) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_FOCUS
                                paramKey:@"focus"
                                  target:@(value)
                                rangeMin:@(self.cameraState.focusMin)
                                rangeMax:@(self.cameraState.focusMax)
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeOutOfRange
                              statusCode:-1];
            return;
        }
        BOOL locked = self.cameraState.focusLocked;
        [self writeStateForPropId:CM_PB_PROP_CAM_FOCUS paramKey:@"focus"].pendingFocusLock = locked;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_FOCUS
                           paramKey:@"focus"
                             isAuto:isAuto
                              final:isFinal
                        targetValue:(isAuto ? nil : @(value))
                           rangeMin:(hasRange ? @(self.cameraState.focusMin) : nil)
                           rangeMax:(hasRange ? @(self.cameraState.focusMax) : nil)
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_focus(buf, msgId, isAuto, value, locked);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setFocusValue:(float)value isAuto:(BOOL)isAuto {
    [self setFocusValue:value isAuto:isAuto final:YES];
}

- (void)setFocusLocked:(BOOL)locked {
    dispatch_async(self.stateQueue, ^{
        BOOL isAuto = self.cameraState.focusAuto;
        float focusVal = self.cameraState.focusValue;
        BOOL hasRange = self.cameraState.hasFocusRange;
        [self writeStateForPropId:CM_PB_PROP_CAM_FOCUS paramKey:@"focus"].pendingFocusLock = locked;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_FOCUS
                           paramKey:@"focus"
                             isAuto:isAuto
                              final:YES
                        targetValue:(isAuto ? nil : @(focusVal))
                           rangeMin:(hasRange ? @(self.cameraState.focusMin) : nil)
                           rangeMax:(hasRange ? @(self.cameraState.focusMax) : nil)
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_focus(buf, msgId, isAuto, focusVal, locked);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)tapFocusAtNormalizedPointX:(float)x y:(float)y {
    dispatch_async(self.stateQueue, ^{
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_POINT_OF_INTEREST
                           paramKey:@"poi"
                             isAuto:NO
                              final:YES
                        targetValue:nil
                           rangeMin:nil
                           rangeMax:nil
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_poi(buf, msgId, CM_PB_POI_SINGLE_SHOT_AF, x, y);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)lockExposureAndFocusAtNormalizedPointX:(float)x y:(float)y {
    dispatch_async(self.stateQueue, ^{
        self.cameraState.aeAfLocked = YES;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_POINT_OF_INTEREST
                           paramKey:@"poi"
                             isAuto:NO
                              final:YES
                        targetValue:nil
                           rangeMin:nil
                           rangeMax:nil
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_poi(buf, msgId, CM_PB_POI_LOCK_AE_AF, x, y);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)unlockFocusAndExposure {
    dispatch_async(self.stateQueue, ^{
        self.cameraState.aeAfLocked = NO;
        [self setFocusValue:0.0f isAuto:YES final:YES];
    });
}

- (void)readPostLensSwitchCapabilitiesInternal {
    static const cm_pb_property_id_t kLensRefreshProps[] = {
        CM_PB_PROP_ACTIVE_CAM,
        CM_PB_PROP_CAM_ZOOM,
        CM_PB_PROP_CAM_APERTURE,
        CM_PB_PROP_CAM_FOCUS,
        CM_PB_PROP_CAM_FOCUS_RANGE,
        CM_PB_PROP_CAM_SENSIBILITY,
        CM_PB_PROP_CAM_SENSIBILITY_RANGE,
        CM_PB_PROP_CAM_SHUTTER,
        CM_PB_PROP_CAM_SHUTTER_RANGE,
        CM_PB_PROP_CAM_EXPOSURE_COMP,
        CM_PB_PROP_CAM_EXPOSURE_COMP_RANGE,
        CM_PB_PROP_CAM_FRAME_RATE_RANGE,
    };
    size_t n = sizeof(kLensRefreshProps) / sizeof(kLensRefreshProps[0]);
    for (size_t i = 0; i < n; i++) {
        [self sendReadProperty:kLensRefreshProps[i]];
    }
}

#pragma mark - CMZoomControllerTransport (Invoked on stateQueue)

- (BOOL)zoomControllerIsConnected:(CMZoomController *)controller {
    return self.dcOpen;
}

- (void)enqueueDeferredControlPacket:(NSData *)payload
                           wireMsgId:(uint64_t)wireMsgId
                              propId:(cm_pb_property_id_t)propId
                    externalZoomMsgId:(nullable NSNumber *)externalZoomMsgId {
    NSMutableDictionary *item = [NSMutableDictionary dictionary];
    item[@"payload"] = payload;
    item[@"wireMsgId"] = @(wireMsgId);
    item[@"propId"] = @((int)propId);
    item[@"enqueuedAt"] = @(CACurrentMediaTime());
    if (externalZoomMsgId) item[@"externalMsgId"] = externalZoomMsgId;
    [self.deferredControlPackets addObject:item];
    [self scheduleDeferredControlFlushIfNeeded];
}

- (void)scheduleDeferredControlFlushIfNeeded {
    if (self.deferredControlPackets.count == 0 || self.deferredFlushScheduled) return;
    self.deferredFlushScheduled = YES;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.010 * NSEC_PER_SEC)), self.stateQueue, ^{
        __strong typeof(weakSelf) self = weakSelf;
        if (!self) return;
        self.deferredFlushScheduled = NO;
        [self flushDeferredControlPackets];
    });
}

- (void)flushDeferredControlPackets {
    if (self.deferredControlPackets.count == 0) return;
    if (!self.dcOpen || !self.webrtcTransport) {
        [self.deferredControlPackets removeAllObjects];
        return;
    }
    while (self.deferredControlPackets.count > 0) {
        NSDictionary *item = self.deferredControlPackets.firstObject;
        NSTimeInterval waited = CACurrentMediaTime() - [item[@"enqueuedAt"] doubleValue];
        // Wait until the current outstanding write resolves; cap deferral at 300ms so
        // lens switches never stall past their watchdog.
        if (self.pendingWritePropByMsgId.count > 0 && waited < 0.300) break;
        [self.deferredControlPackets removeObjectAtIndex:0];
        uint64_t wireMsgId = [item[@"wireMsgId"] unsignedLongLongValue];
        cm_pb_property_id_t propId = (cm_pb_property_id_t)[item[@"propId"] intValue];
        NSData *payload = item[@"payload"];
        NSNumber *ext = item[@"externalMsgId"];
        [self recordPendingWriteMsgId:wireMsgId propId:propId];
        if (ext) self.zoomExternalMsgIdByWireMsgId[@(wireMsgId)] = ext;
        BOOL sent = [self.webrtcTransport sendDataChannelData:payload];
        if (!sent) {
            [self.pendingWritePropByMsgId removeObjectForKey:@(wireMsgId)];
            if (ext) {
                [self.zoomExternalMsgIdByWireMsgId removeObjectForKey:@(wireMsgId)];
                [self.zoomController zoomController:self.zoomController
       zoomWriteCompletedWithMessageId:ext.unsignedLongLongValue
                            success:NO];
            }
        }
        break; // one outstanding write at a time
    }
    if (self.deferredControlPackets.count > 0) {
        [self scheduleDeferredControlFlushIfNeeded];
    }
}

- (void)zoomController:(CMZoomController *)controller sendSelectCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto {
    if (!self.dcOpen || cameraId.length == 0) return;
    uint64_t wireMsgId = ++self.nextMsgId;
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    if (cm_pb_encode_write_active_cam(&buf, wireMsgId, cameraId.UTF8String, isAuto)) {
        NSData *payload = [NSData dataWithBytes:buf.data length:buf.len];
        if (self.pendingWritePropByMsgId.count > 0) {
            [self enqueueDeferredControlPacket:payload
                                     wireMsgId:wireMsgId
                                        propId:CM_PB_PROP_ACTIVE_CAM
                             externalZoomMsgId:nil];
        } else if ([self.webrtcTransport sendDataChannelData:payload]) {
            [self recordPendingWriteMsgId:wireMsgId propId:CM_PB_PROP_ACTIVE_CAM];
        }
    }
    cm_pb_buf_free(&buf);
}

- (void)zoomController:(CMZoomController *)controller zoomWriteAbandonedWithMessageId:(uint64_t)msgId {
    // Drop deferred control packet for an abandoned zoom write.
    for (NSInteger i = (NSInteger)self.deferredControlPackets.count - 1; i >= 0; i--) {
        NSDictionary *item = self.deferredControlPackets[(NSUInteger)i];
        NSNumber *ext = item[@"externalMsgId"];
        if (ext && ext.unsignedLongLongValue == msgId) {
            [self.deferredControlPackets removeObjectAtIndex:(NSUInteger)i];
        }
    }
    NSNumber *wireKey = nil;
    for (NSNumber *k in self.zoomExternalMsgIdByWireMsgId) {
        if ([self.zoomExternalMsgIdByWireMsgId[k] unsignedLongLongValue] == msgId) {
            wireKey = k;
            break;
        }
    }
    if (wireKey) {
        [self.pendingWritePropByMsgId removeObjectForKey:wireKey];
        [self.zoomExternalMsgIdByWireMsgId removeObjectForKey:wireKey];
    }
}

- (BOOL)zoomController:(CMZoomController *)controller sendZoomFactor:(float)globalZoom messageId:(uint64_t)msgId {
    if (!self.dcOpen || !self.webrtcTransport) return NO;
    // Drop any stale pending CAM_ZOOM mapping (only one zoom write may be live).
    for (NSNumber *k in self.pendingWritePropByMsgId.allKeys) {
        if ([self.pendingWritePropByMsgId[k] intValue] == (int)CM_PB_PROP_CAM_ZOOM) {
            [self.pendingWritePropByMsgId removeObjectForKey:k];
            [self.zoomExternalMsgIdByWireMsgId removeObjectForKey:k];
        }
    }
    // Controller owns the wire message_id namespace; remember the controller-side msgId so the
    // exact-match callback can report back using the zoom controller's own msgId.
    uint64_t wireMsgId = ++self.nextMsgId;
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    if (!cm_pb_encode_write_zoom(&buf, wireMsgId, globalZoom)) {
        cm_pb_buf_free(&buf);
        return NO;
    }
    NSData *payload = [NSData dataWithBytes:buf.data length:buf.len];
    cm_pb_buf_free(&buf);
    if (self.pendingWritePropByMsgId.count > 0) {
        // Wait for the other outstanding write (e.g. a parameter) to resolve so zero-id
        // firmware responses stay unambiguous. Zoom's own 500ms timeout still applies.
        [self enqueueDeferredControlPacket:payload
                                 wireMsgId:wireMsgId
                                    propId:CM_PB_PROP_CAM_ZOOM
                         externalZoomMsgId:@(msgId)];
        return YES;
    }
    [self recordPendingWriteMsgId:wireMsgId propId:CM_PB_PROP_CAM_ZOOM];
    self.zoomExternalMsgIdByWireMsgId[@(wireMsgId)] = @(msgId);
    BOOL sent = [self.webrtcTransport sendDataChannelData:payload];
    if (!sent) {
        [self.pendingWritePropByMsgId removeObjectForKey:@(wireMsgId)];
        [self.zoomExternalMsgIdByWireMsgId removeObjectForKey:@(wireMsgId)];
        return NO;
    }
    return YES;
}

- (uint64_t)consumeZoomExternalMsgIdForWireMsgId:(uint64_t)wireMsgId {
    NSNumber *ext = self.zoomExternalMsgIdByWireMsgId[@(wireMsgId)];
    if (ext) {
        [self.zoomExternalMsgIdByWireMsgId removeObjectForKey:@(wireMsgId)];
        return ext.unsignedLongLongValue;
    }
    return wireMsgId;
}

- (void)zoomController:(CMZoomController *)controller readLightweightZoomState:(BOOL)includeFullCapabilities {
    if (!self.dcOpen) return;
    [self sendReadProperty:CM_PB_PROP_ACTIVE_CAM];
    [self sendReadProperty:CM_PB_PROP_CAM_ZOOM];
    [self sendReadProperty:CM_PB_PROP_CAM_APERTURE];
    if (includeFullCapabilities) {
        [self readPostLensSwitchCapabilitiesInternal];
    }
}

#pragma mark - Unified Zoom & Lens Forwarding API

- (void)beginZoomInteraction {
    [self.zoomController beginZoomInteraction];
}

- (void)updateTargetGlobalZoom:(float)globalZoom {
    [self.zoomController updateTargetGlobalZoom:globalZoom];
}

- (void)endZoomInteractionWithFinalGlobalZoom:(float)globalZoom {
    [self.zoomController endZoomInteractionWithFinalGlobalZoom:globalZoom];
}

- (void)jumpToGlobalZoom:(float)globalZoom {
    [self.zoomController jumpToGlobalZoom:globalZoom];
}

- (void)selectPhysicalLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens {
    [self.zoomController selectPhysicalLensCameraId:cameraId lockLens:lockLens];
}

- (void)enableAutoLensSwitching {
    [self.zoomController enableAutoLensSwitching];
}

- (void)setZoomFactor:(float)zoomFactor {
    [self.zoomController jumpToGlobalZoom:zoomFactor];
}

- (void)selectCameraId:(NSString *)cameraId {
    [self.zoomController selectPhysicalLensCameraId:cameraId lockLens:NO];
}

- (void)setActiveCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto {
    if (isAuto) {
        [self.zoomController enableAutoLensSwitching];
    } else {
        [self.zoomController selectPhysicalLensCameraId:cameraId lockLens:NO];
    }
}

- (void)switchToFrontCamera:(BOOL)front {
    [self.zoomController switchToFrontCamera:front];
}

- (void)toggleFrontRearCamera {
    [self.zoomController toggleFrontRearCamera];
}

- (void)setLUTName:(nullable NSString *)lutName display:(BOOL)display record:(BOOL)record {
    NSString *nameCopy = [lutName copy] ?: @"";
    dispatch_async(self.stateQueue, ^{
        [self enqueueWriteForPropId:CM_PB_PROP_LUT
                           paramKey:@"lut"
                             isAuto:NO
                              final:YES
                        targetValue:nil
                           rangeMin:nil
                           rangeMax:nil
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_lut(buf, msgId, nameCopy.UTF8String, display, record);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setFrameRateNum:(uint32_t)num den:(uint32_t)den {
    dispatch_async(self.stateQueue, ^{
        if (self.cameraState.isRecording) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_FRAMERATE
                                paramKey:@"fps"
                                  target:nil
                                rangeMin:nil
                                rangeMax:nil
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeReadOnly
                              statusCode:3];
            return;
        }
        if (num == 0 || den == 0) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_FRAMERATE
                                paramKey:@"fps"
                                  target:nil
                                rangeMin:nil
                                rangeMax:nil
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeInvalidValue
                              statusCode:-1];
            return;
        }
        double value = (double)num / (double)den;
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_FRAMERATE
                           paramKey:@"fps"
                             isAuto:NO
                              final:YES
                        targetValue:@(value)
                           rangeMin:nil
                           rangeMax:nil
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_framerate(buf, msgId, num, den);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setStabilizationLevel:(int32_t)level {
    dispatch_async(self.stateQueue, ^{
        NSArray<NSNumber *> *levels = self.cameraState.availableStabilizationLevels;
        int32_t lo = 0, hi = 0;
        if (levels.count > 0) {
            BOOL found = NO;
            lo = INT32_MAX;
            hi = INT32_MIN;
            for (NSNumber *n in levels) {
                int32_t v = n.intValue;
                if (v < lo) lo = v;
                if (v > hi) hi = v;
                if (v == level) found = YES;
            }
            if (!found) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_STABILIZATION
                                    paramKey:@"stabilization"
                                      target:@(level)
                                    rangeMin:@(lo)
                                    rangeMax:@(hi)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_STABILIZATION
                           paramKey:@"stabilization"
                             isAuto:NO
                              final:YES
                        targetValue:@(level)
                           rangeMin:(levels.count > 0 ? @(lo) : nil)
                           rangeMax:(levels.count > 0 ? @(hi) : nil)
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_stabilization(buf, msgId, level);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setTorchEnabled:(BOOL)enabled level:(uint32_t)level {
    dispatch_async(self.stateQueue, ^{
        if (level > 100) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_LIGHT
                                paramKey:@"light"
                                  target:@(level)
                                rangeMin:@0
                                rangeMax:@100
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeOutOfRange
                              statusCode:-1];
            return;
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_LIGHT
                           paramKey:@"light"
                             isAuto:NO
                              final:YES
                        targetValue:@(level)
                           rangeMin:@0
                           rangeMax:@100
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_light(buf, msgId, enabled, level);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setAperture:(float)aperture {
    dispatch_async(self.stateQueue, ^{
        NSArray<NSNumber *> *available = self.cameraState.availableApertures;
        if (available.count == 0) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_APERTURE
                                paramKey:@"aperture"
                                  target:@(aperture)
                                rangeMin:nil
                                rangeMax:nil
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeOutOfRange
                              statusCode:-1];
            return;
        }
        float lo = FLT_MAX, hi = -FLT_MAX;
        BOOL found = NO;
        for (NSNumber *n in available) {
            float v = n.floatValue;
            if (v < lo) lo = v;
            if (v > hi) hi = v;
            if (fabsf(v - aperture) <= 0.01f) found = YES;
        }
        if (!found) {
            [self notifyFailureForPropId:CM_PB_PROP_CAM_APERTURE
                                paramKey:@"aperture"
                                  target:@(aperture)
                                rangeMin:@(lo)
                                rangeMax:@(hi)
                                  isAuto:NO
                               errorCode:CMWriteErrorCodeOutOfRange
                              statusCode:-1];
            return;
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_APERTURE
                           paramKey:@"aperture"
                             isAuto:NO
                              final:YES
                        targetValue:@(aperture)
                           rangeMin:@(lo)
                           rangeMax:@(hi)
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_aperture(buf, msgId, aperture);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

- (void)setAutoExposurePreference:(int32_t)pref {
    dispatch_async(self.stateQueue, ^{
        NSArray<NSNumber *> *available = self.cameraState.availableAutoExposurePreferences;
        int32_t lo = 0, hi = 0;
        if (available.count > 0) {
            BOOL found = NO;
            lo = INT32_MAX;
            hi = INT32_MIN;
            for (NSNumber *n in available) {
                int32_t v = n.intValue;
                if (v < lo) lo = v;
                if (v > hi) hi = v;
                if (v == pref) found = YES;
            }
            if (!found) {
                [self notifyFailureForPropId:CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE
                                    paramKey:@"ae_pref"
                                      target:@(pref)
                                    rangeMin:@(lo)
                                    rangeMax:@(hi)
                                      isAuto:NO
                                   errorCode:CMWriteErrorCodeOutOfRange
                                  statusCode:-1];
                return;
            }
        }
        [self enqueueWriteForPropId:CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE
                           paramKey:@"ae_pref"
                             isAuto:NO
                              final:YES
                        targetValue:@(pref)
                           rangeMin:(available.count > 0 ? @(lo) : nil)
                           rangeMax:(available.count > 0 ? @(hi) : nil)
                            encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
                                return cm_pb_encode_write_auto_exposure_preference(buf, msgId, pref);
                            }
                    fallbackEncoder:nil
                    isShutterAngle:NO
                     shutterAngleDeg:0.0f
                        fallbackDen:0];
    });
}

#pragma mark - Delegate Notifications

- (void)diagEmitEvent:(NSString *)line {
    CMProtocolDiagLogHandler handler = self.diagEventHandler;
    if (handler) handler(line);
}

- (CMProtocolDiagSnapshot)consumeDiagSnapshot {
    CMProtocolDiagSnapshot snap;
    memset(&snap, 0, sizeof(snap));
    @synchronized(self) {
        snap.totalMessages = _diag.totalMessages;
        snap.readPropResp = _diag.readPropResp;
        snap.propChanged = _diag.propChanged;
        snap.sdpRequests = _diag.sdpRequests;
        snap.framesDroppedEvents = _diag.framesDroppedEvents;
        snap.lastFramesDropped = _diag.lastFramesDropped;
        snap.recordingStateMsgs = _diag.recordingStateMsgs;
        snap.recordingFormatMsgs = _diag.recordingFormatMsgs;
        snap.otherPropMsgs = _diag.otherPropMsgs;
        memcpy(snap.propertyHistogram, _diag.propertyHistogram, sizeof(snap.propertyHistogram));
        snap.unmatchedWriteResponses = _diag.unmatchedWriteResponses;
        snap.controllerIdMissingMatches = _diag.controllerIdMissingMatches;
        memset(&_diag, 0, sizeof(_diag));
    }
    return snap;
}

- (void)updateSessionState:(CMSessionState)state detail:(nullable NSString *)detail {
    self.sessionState = state;
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    NSString *copyDetail = [detail copy];
    dispatch_async(dispatch_get_main_queue(), ^{
        [delegate remoteController:self didChangeState:state detail:copyDetail];
    });
}

- (void)notifyPropertyUpdate:(cm_pb_property_id_t)propId {
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    CMCameraState *state = self.cameraState;
    dispatch_async(dispatch_get_main_queue(), ^{
        [delegate remoteController:self didUpdateState:state propertyId:propId];
    });
}

- (void)notifyErrorCode:(int32_t)code message:(NSString *)message {
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    if ([delegate respondsToSelector:@selector(remoteController:didReceiveErrorCode:message:)]) {
        NSString *msgCopy = [message copy];
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate remoteController:self didReceiveErrorCode:code message:msgCopy];
        });
    }
}

- (void)notifyWriteFailureForProperty:(cm_pb_property_id_t)propId statusCode:(int32_t)statusCode {
    NSString *reason = @"相机拒绝修改参数，已恢复真实值";
    switch (statusCode) {
        case 2: reason = @"参数值超出范围或当前镜头不支持，已恢复真实值"; break;
        case 3: reason = @"当前模式下该参数为只读，无法修改"; break;
        case 4: reason = @"参数修改存在告警，已回读相机状态"; break;
        case 5: reason = @"该修改需要在相机端确认"; break;
        default: break;
    }
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    if ([delegate respondsToSelector:@selector(remoteController:didFailWriteProperty:statusCode:reason:)]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate remoteController:self didFailWriteProperty:propId statusCode:statusCode reason:reason];
        });
    }
}

- (void)notifyWriteFailureWithInfo:(CMWriteFailureInfo *)info {
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    if ([delegate respondsToSelector:@selector(remoteController:didFailWriteWithInfo:)]) {
        CMWriteFailureInfo *copyInfo = info;
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate remoteController:self didFailWriteWithInfo:copyInfo];
        });
    }
}

- (void)notifyFailureForPropId:(cm_pb_property_id_t)propId
                      paramKey:(NSString *)paramKey
                        target:(nullable NSNumber *)targetValue
                      rangeMin:(nullable NSNumber *)rangeMin
                      rangeMax:(nullable NSNumber *)rangeMax
                        isAuto:(BOOL)isAuto
                     errorCode:(CMWriteErrorCode)errorCode
                    statusCode:(int32_t)statusCode {
    CMWriteFailureInfo *info = [[CMWriteFailureInfo alloc] init];
    info.propertyId = propId;
    info.paramKey = paramKey ?: [self paramKeyForPropertyId:propId];
    info.targetValue = targetValue;
    info.rangeMin = rangeMin;
    info.rangeMax = rangeMax;
    info.isAuto = isAuto;
    info.errorCode = errorCode;
    info.statusCode = statusCode;
    info.reason = [self reasonForWriteErrorCode:errorCode statusCode:statusCode];
    [self notifyWriteFailureWithInfo:info];
    // Legacy callback retained for compatibility (old UI/log consumers).
    [self notifyWriteFailureForProperty:propId statusCode:statusCode];
}

- (void)notifyRecordingFailureIsStart:(BOOL)isStart statusCode:(int32_t)statusCode {
    NSString *reason = isStart ? @"开始录制失败" : @"停止录制失败";
    if (isStart && statusCode == 3) {
        reason = @"相机存储空间已满，无法开始录制";
    }
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    if ([delegate respondsToSelector:@selector(remoteController:didFailRecordingCommand:statusCode:reason:)]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate remoteController:self didFailRecordingCommand:isStart statusCode:statusCode reason:reason];
        });
    }
}

- (void)notifyBeginSwitchingPreviewProfile:(CMPreviewProfile)targetProfile {
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    if ([delegate respondsToSelector:@selector(remoteController:didBeginSwitchingPreviewProfile:)]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate remoteController:self didBeginSwitchingPreviewProfile:targetProfile];
        });
    }
}

- (void)notifyCompleteSwitchingPreviewProfile:(CMPreviewProfile)effectiveProfile
                                      success:(BOOL)success
                                       reason:(nullable NSString *)reason {
    id<CMRemoteControllerDelegate> delegate = self.delegate;
    NSString *copyReason = [reason copy];
    if ([delegate respondsToSelector:@selector(remoteController:didCompleteSwitchingPreviewProfile:success:reason:)]) {
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate remoteController:self
    didCompleteSwitchingPreviewProfile:effectiveProfile
                               success:success
                                reason:copyReason];
        });
    }
}

@end
