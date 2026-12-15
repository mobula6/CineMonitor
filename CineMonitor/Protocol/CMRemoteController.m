//
//  CMRemoteController.m
//  CineMonitor - Protocol Layer
//

#import "CMRemoteController.h"
#import "CMWebSocketClient.h"
#import "CMRemoteAuth.h"
#import <QuartzCore/QuartzCore.h>
#include <string.h>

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

@property (nonatomic, strong) NSMutableArray<NSNumber *> *pendingWritePropIds;
@property (nonatomic, strong) NSMutableDictionary<NSNumber *, NSNumber *> *pendingWritePropByMsgId;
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
        _pendingWritePropIds = [NSMutableArray array];
        _pendingWritePropByMsgId = [NSMutableDictionary dictionary];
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

    [self stopHeartbeatTimer];
    [self.ws close];
    self.ws = nil;
    self.wsAuthorized = NO;
    self.dcOpen = NO;
    self.helloCompleted = NO;
    self.recCommandInFlight = NO;
    [self.pendingWritePropIds removeAllObjects];
    [self.pendingWritePropByMsgId removeAllObjects];

    [self updateSessionState:CMSessionStateConnecting
                      detail:[NSString stringWithFormat:@"%@:%u", self.targetHost, (unsigned)self.targetPort]];

    CMWebSocketClient *ws = [[CMWebSocketClient alloc] init];
    ws.delegate = self;
    self.ws = ws;
    [ws connectToHost:self.targetHost port:self.targetPort path:@"/" timeout:10.0];
}

- (void)disconnectCleanly:(BOOL)clean {
    dispatch_async(self.stateQueue, ^{
        self.wantConnected = NO;
        self.sessionGen++;
        [self teardownSessionClean:clean scheduleReconnect:NO];
    });
}

- (void)teardownSessionClean:(BOOL)clean scheduleReconnect:(BOOL)shouldReconnect {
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
    [self.zoomController resetForDisconnect];

    // Reset backoff if previous session was healthy > 30s
    if (self.connectedAtMonotonic > 0 && (CACurrentMediaTime() - self.connectedAtMonotonic) > 30.0) {
        self.reconnectBackoff = 2.0;
    }
    self.connectedAtMonotonic = 0;

    if (!wasOpenDC && wasAuthWS) {
        // Pre-DataChannel teardown: send bye_message so phone resets its listener
        [self sendWSJSON:@{@"type": @"bye_message", @"data": @{@"reason": @"app_suspended"}} onWS:ws];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(0.3 * NSEC_PER_SEC)), self.stateQueue, ^{
            [ws close];
            [transport closePeerConnection];
        });
    } else if (wasOpenDC && transport != nil) {
        // Post-DataChannel polite teardown:
        // DisconnectEvent -> 150ms flush -> close DC -> 100ms flush -> close PC (fits inside 300ms SIGTERM window).
        uint64_t teardownGen = self.sessionGen;
        if (clean) {
            cm_pb_buf_t buf;
            cm_pb_buf_init(&buf);
            if (cm_pb_encode_disconnect_event(&buf, ++self.nextMsgId)) {
                [transport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
            }
            cm_pb_buf_free(&buf);
        }
        [ws close];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(150 * NSEC_PER_MSEC)), self.stateQueue, ^{
            if (self.sessionGen != teardownGen) return;
            [transport closeDataChannel];
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(100 * NSEC_PER_MSEC)), self.stateQueue, ^{
                if (self.sessionGen != teardownGen) return;
                [transport closePeerConnection];
            });
        });
    } else {
        [ws close];
        [transport closePeerConnection];
    }

    if (shouldReconnect && self.wantConnected && self.autoReconnect) {
        NSTimeInterval delay = self.reconnectBackoff;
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
                [self teardownSessionClean:NO scheduleReconnect:YES];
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
                [self teardownSessionClean:NO scheduleReconnect:YES];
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
                [self.cameraState applyDecodedProperty:&m->property];
                [self.zoomController handleCameraPropertyUpdated:m->property.id];
                [self notifyPropertyUpdate:m->property.id];
            }
            break;
        }

        case CM_PB_SUB_WRITE_PROPERTY_RESPONSE: {
            cm_pb_property_id_t pid = CM_PB_PROP_UNSPECIFIED;
            if (m->controller_message_id > 0) {
                NSNumber *key = @(m->controller_message_id);
                NSNumber *mapped = self.pendingWritePropByMsgId[key];
                if (mapped != nil) {
                    pid = (cm_pb_property_id_t)mapped.intValue;
                    [self.pendingWritePropByMsgId removeObjectForKey:key];
                    NSUInteger idx = [self.pendingWritePropIds indexOfObject:mapped];
                    if (idx != NSNotFound) {
                        [self.pendingWritePropIds removeObjectAtIndex:idx];
                    }
                }
            }
            if (pid == CM_PB_PROP_UNSPECIFIED && self.pendingWritePropIds.count > 0) {
                NSNumber *writtenPropNum = self.pendingWritePropIds.firstObject;
                [self.pendingWritePropIds removeObjectAtIndex:0];
                pid = (cm_pb_property_id_t)writtenPropNum.intValue;
            }
            if (self.pendingWritePropByMsgId.count > 64) {
                [self.pendingWritePropByMsgId removeAllObjects];
                [self.pendingWritePropIds removeAllObjects];
            }
            BOOL ok = (m->status_code == 0 || m->status_code == 1);

            BOOL zoomSilentlyRetried = NO;
            if (pid == CM_PB_PROP_ACTIVE_CAM) {
                [self.zoomController handleActiveCamWriteCompletedSuccess:ok];
            } else if (pid == CM_PB_PROP_CAM_ZOOM) {
                zoomSilentlyRetried = [self.zoomController handleZoomWriteCompletedSuccess:ok];
            }

            if (!ok) {
                if (zoomSilentlyRetried) {
                    // Transient post-switch zoom error is being silently retried; do not flash UI error toast.
                    break;
                }
                // Write rejected/failed on camera -> always roll back via ReadPropertyRequest and report reason.
                if (m->has_property) {
                    [self.cameraState applyDecodedProperty:&m->property];
                    [self.zoomController handleCameraPropertyUpdated:m->property.id];
                    [self notifyPropertyUpdate:m->property.id];
                } else if (pid != CM_PB_PROP_UNSPECIFIED) {
                    [self sendReadProperty:pid];
                }
                [self notifyWriteFailureForProperty:pid statusCode:m->status_code];
            } else if (m->has_property) {
                [self.cameraState applyDecodedProperty:&m->property];
                [self.zoomController handleCameraPropertyUpdated:m->property.id];
                [self notifyPropertyUpdate:m->property.id];
            } else if (pid != CM_PB_PROP_UNSPECIFIED) {
                // During active drag on zoom ruler, skip redundant readback of CAM_ZOOM on every tick;
                // CMZoomController schedules a clean calibration readback 250ms after finger release.
                if (!(self.zoomController.isInteracting && pid == CM_PB_PROP_CAM_ZOOM)) {
                    [self sendReadProperty:pid];
                }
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
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_start_preview(&buf, ++self.nextMsgId,
                                       [self preferredVideoCodecForIOS10],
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
    cm_pb_buf_t startBuf;
    cm_pb_buf_init(&startBuf);
    if (cm_pb_encode_start_preview(&startBuf, ++self.nextMsgId,
                                   [self preferredVideoCodecForIOS10], num, 1, 2)) {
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
}

- (void)sendReadProperty:(cm_pb_property_id_t)propId {
    if (!self.dcOpen) return;
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    if (cm_pb_encode_read_property(&buf, ++self.nextMsgId, propId)) {
        [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
    }
    cm_pb_buf_free(&buf);
}

#pragma mark - Camera Controls

- (void)recordPendingWriteMsgId:(uint64_t)msgId propId:(cm_pb_property_id_t)propId {
    [self.pendingWritePropIds addObject:@(propId)];
    self.pendingWritePropByMsgId[@(msgId)] = @(propId);
}

- (void)sendEncodedWriteForPropId:(cm_pb_property_id_t)propId
                          encoder:(BOOL (^)(cm_pb_buf_t *buf, uint64_t msgId))encoder {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        uint64_t msgId = ++self.nextMsgId;
        if (encoder(&buf, msgId)) {
            [self recordPendingWriteMsgId:msgId propId:propId];
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);
    });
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

- (void)setISO:(uint32_t)iso isAuto:(BOOL)isAuto {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_SENSIBILITY encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_iso(buf, msgId, isAuto, iso);
    }];
}

- (void)setShutterDisplayMode:(CMShutterDisplayMode)mode {
    dispatch_async(self.stateQueue, ^{
        self.cameraState.shutterDisplayMode = mode;
        [self notifyPropertyUpdate:CM_PB_PROP_CAM_SHUTTER];
    });
}

- (void)setShutterSpeedDenominator:(uint32_t)den isAuto:(BOOL)isAuto {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_SHUTTER encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_shutter_speed(buf, msgId, isAuto, den);
    }];
}

- (void)setShutterAngle:(float)angleDegrees isAuto:(BOOL)isAuto {
    // Convert angle to exact equivalent shutter speed using actual camera shooting FPS
    // (Blackmagic Camera iOS always accepts shutter_speed 1/den cleanly across all modes).
    if (isAuto) {
        [self setShutterSpeedDenominator:0 isAuto:YES];
        return;
    }
    uint32_t equivDen = [self.cameraState shutterSpeedDenominatorForAngle:angleDegrees];
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_SHUTTER encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_shutter_speed(buf, msgId, NO, equivDen);
    }];
}

- (void)setWhiteBalanceKelvin:(uint32_t)kelvin isAuto:(BOOL)isAuto {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_WHITE_BALANCE encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_white_balance(buf, msgId, isAuto, kelvin);
    }];
}

- (void)setTint:(int32_t)tint isAuto:(BOOL)isAuto {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_TINT encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_tint(buf, msgId, isAuto, tint);
    }];
}

- (void)setExposureCompensation:(float)stops {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_EXPOSURE_COMP encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_exposure_comp(buf, msgId, stops);
    }];
}

- (void)setFocusValue:(float)value isAuto:(BOOL)isAuto {
    BOOL locked = self.cameraState.focusLocked;
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_FOCUS encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_focus(buf, msgId, isAuto, value, locked);
    }];
}

- (void)setFocusLocked:(BOOL)locked {
    BOOL isAuto = self.cameraState.focusAuto;
    float focusVal = self.cameraState.focusValue;
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_FOCUS encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_focus(buf, msgId, isAuto, focusVal, locked);
    }];
}

- (void)tapFocusAtNormalizedPointX:(float)x y:(float)y {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_POINT_OF_INTEREST encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_poi(buf, msgId, CM_PB_POI_SINGLE_SHOT_AE_AF, x, y);
    }];
}

- (void)lockExposureAndFocusAtNormalizedPointX:(float)x y:(float)y {
    dispatch_async(self.stateQueue, ^{
        self.cameraState.aeAfLocked = YES;
    });
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_POINT_OF_INTEREST encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_poi(buf, msgId, CM_PB_POI_LOCK_AE_AF, x, y);
    }];
}

- (void)unlockFocusAndExposure {
    dispatch_async(self.stateQueue, ^{
        self.cameraState.aeAfLocked = NO;
    });
    [self setFocusValue:0.0f isAuto:YES];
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

- (void)zoomController:(CMZoomController *)controller sendSelectCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto {
    if (!self.dcOpen || cameraId.length == 0) return;
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    uint64_t msgId = ++self.nextMsgId;
    if (cm_pb_encode_write_active_cam(&buf, msgId, cameraId.UTF8String, isAuto)) {
        [self recordPendingWriteMsgId:msgId propId:CM_PB_PROP_ACTIVE_CAM];
        [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
    }
    cm_pb_buf_free(&buf);
}

- (void)zoomController:(CMZoomController *)controller sendZoomFactor:(float)globalZoom {
    if (!self.dcOpen) return;
    cm_pb_buf_t buf;
    cm_pb_buf_init(&buf);
    uint64_t msgId = ++self.nextMsgId;
    if (cm_pb_encode_write_zoom(&buf, msgId, globalZoom)) {
        [self recordPendingWriteMsgId:msgId propId:CM_PB_PROP_CAM_ZOOM];
        [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
    }
    cm_pb_buf_free(&buf);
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
    [self sendEncodedWriteForPropId:CM_PB_PROP_LUT encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_lut(buf, msgId, nameCopy.UTF8String, display, record);
    }];
}

- (void)setFrameRateNum:(uint32_t)num den:(uint32_t)den {
    if (self.cameraState.isRecording) {
        dispatch_async(dispatch_get_main_queue(), ^{
            id<CMRemoteControllerDelegate> del = self.delegate;
            if ([del respondsToSelector:@selector(remoteController:didFailWriteProperty:statusCode:reason:)]) {
                [del remoteController:self
                 didFailWriteProperty:CM_PB_PROP_CAM_FRAMERATE
                           statusCode:3
                               reason:@"录制过程中无法修改拍摄帧率"];
            }
        });
        return;
    }
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_FRAMERATE encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_framerate(buf, msgId, num, den);
    }];
}

- (void)setStabilizationLevel:(int32_t)level {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_STABILIZATION encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_stabilization(buf, msgId, level);
    }];
}

- (void)setTorchEnabled:(BOOL)enabled level:(uint32_t)level {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_LIGHT encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_light(buf, msgId, enabled, level);
    }];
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
