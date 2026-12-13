//
//  CMRemoteController.m
//  CineMonitor - Protocol Layer
//

#import "CMRemoteController.h"
#import "CMWebSocketClient.h"
#import "CMRemoteAuth.h"
#import <QuartzCore/QuartzCore.h>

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

@interface CMRemoteController () <CMWebSocketClientDelegate>

@property (nonatomic, copy) NSString *controllerName;
@property (nonatomic, copy) NSString *controllerUUID;
@property (nonatomic, strong) dispatch_queue_t stateQueue;

@property (nonatomic, strong, readwrite) CMCameraState *cameraState;
@property (nonatomic, assign, readwrite) CMSessionState sessionState;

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
@property (nonatomic, strong, nullable) dispatch_source_t heartbeatTimer;
@property (nonatomic, assign) NSTimeInterval lastRxMonotonic;
@property (nonatomic, assign) NSTimeInterval connectedAtMonotonic;
@property (nonatomic, assign) NSTimeInterval reconnectBackoff;

// Lens memory & stepless zoom coalescing
@property (nonatomic, copy, nullable) NSString *lastRearCameraId;
@property (nonatomic, assign) NSTimeInterval lastZoomSentMonotonic;
@property (nonatomic, assign) BOOL hasPendingZoom;
@property (nonatomic, assign) float pendingZoomFactor;
@property (nonatomic, assign) uint64_t zoomFlushSeq;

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
        _sessionState = CMSessionStateIdle;
        _autoReconnect = YES;
        _pendingWritePropIds = [NSMutableArray array];
        _reconnectBackoff = 2.0;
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
    self.ws = nil;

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
            if (m->has_property) {
                [self.cameraState applyDecodedProperty:&m->property];
                if (m->property.id == CM_PB_PROP_ACTIVE_CAM) {
                    CMCameraLens *active = self.cameraState.activeLens;
                    if (active && !active.isFront && !active.isAutoLens) {
                        self.lastRearCameraId = active.cameraId;
                    }
                }
                [self notifyPropertyUpdate:m->property.id];
            }
            break;
        }

        case CM_PB_SUB_WRITE_PROPERTY_RESPONSE: {
            NSNumber *writtenPropNum = nil;
            if (self.pendingWritePropIds.count > 0) {
                writtenPropNum = self.pendingWritePropIds.firstObject;
                [self.pendingWritePropIds removeObjectAtIndex:0];
            }
            if (m->status_code != 0 && m->status_code != 1) {
                // Write rejected/failed on camera -> always roll back via ReadPropertyRequest and report reason.
                cm_pb_property_id_t pid = writtenPropNum ? (cm_pb_property_id_t)writtenPropNum.intValue : CM_PB_PROP_UNSPECIFIED;
                if (m->has_property) {
                    [self.cameraState applyDecodedProperty:&m->property];
                    [self notifyPropertyUpdate:m->property.id];
                } else if (pid != CM_PB_PROP_UNSPECIFIED) {
                    [self sendReadProperty:pid];
                }
                [self notifyWriteFailureForProperty:pid statusCode:m->status_code];
            } else if (m->has_property) {
                [self.cameraState applyDecodedProperty:&m->property];
                [self notifyPropertyUpdate:m->property.id];
            } else if (writtenPropNum != nil) {
                // iOS Blackmagic Camera applies writes without echoing current_value or
                // sending PropertyChangedEvent — explicitly read back the real value.
                [self sendReadProperty:(cm_pb_property_id_t)writtenPropNum.intValue];
            }
            break;
        }

        case CM_PB_SUB_WEBRTC_SDP_REQUEST: {
            if (m->sdp_ptr && m->sdp_len > 0) {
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
        self.previewProfile = profile;
        if (!self.dcOpen) return;
        BOOL wasPreviewing = (self.sessionState == CMSessionStatePreviewing);
        uint64_t gen = self.sessionGen;
        if (wasPreviewing) {
            cm_pb_buf_t stopBuf;
            cm_pb_buf_init(&stopBuf);
            if (cm_pb_encode_stop_preview(&stopBuf, ++self.nextMsgId)) {
                [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:stopBuf.data length:stopBuf.len]];
            }
            cm_pb_buf_free(&stopBuf);
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(200 * NSEC_PER_MSEC)), self.stateQueue, ^{
                if (self.sessionGen != gen || !self.dcOpen) return;
                uint32_t num = [self resolvedPreviewFPSForExplicitFPS:0];
                cm_pb_buf_t startBuf;
                cm_pb_buf_init(&startBuf);
                if (cm_pb_encode_start_preview(&startBuf, ++self.nextMsgId,
                                               [self preferredVideoCodecForIOS10], num, 1, 2)) {
                    [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:startBuf.data length:startBuf.len]];
                }
                cm_pb_buf_free(&startBuf);
            });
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

- (void)sendEncodedWriteForPropId:(cm_pb_property_id_t)propId
                          encoder:(BOOL (^)(cm_pb_buf_t *buf, uint64_t msgId))encoder {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (encoder(&buf, ++self.nextMsgId)) {
            [self.pendingWritePropIds addObject:@(propId)];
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

- (void)setShutterSpeedDenominator:(uint32_t)den isAuto:(BOOL)isAuto {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_SHUTTER encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_shutter_speed(buf, msgId, isAuto, den);
    }];
}

- (void)setShutterAngle:(float)angleDegrees isAuto:(BOOL)isAuto {
    [self sendEncodedWriteForPropId:CM_PB_PROP_CAM_SHUTTER encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_shutter_angle(buf, msgId, isAuto, angleDegrees);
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

- (void)commitZoomFactorInternal:(float)rawZoom {
    if (!self.dcOpen) return;
    float minZ = self.cameraState.currentZoomMin;
    float maxZ = self.cameraState.currentZoomMax;
    float clamped = MAX(minZ, MIN(maxZ, rawZoom));

    CMCameraLens *active = self.cameraState.activeLens;
    // If on rear camera and requested zoom falls below the active lens's minZoomFactor
    // (e.g., dragging from 1.0x down to 0.7x while on Lens24mm), hand off to the rear wide lens
    // that covers this zoom factor. NEVER touch front cameras.
    if (active && !active.isFront && clamped + 0.01f < active.minZoomFactor) {
        CMCameraLens *targetRear = nil;
        for (CMCameraLens *cand in self.cameraState.availableLenses) {
            if (cand.isFront || cand.isAutoLens || cand.isDisabled || cand.isUnavailable) continue;
            if (clamped >= cand.minZoomFactor - 0.01f && clamped <= cand.maxZoomFactor + 0.01f) {
                targetRear = cand;
                break;
            }
        }
        if (targetRear && ![targetRear.cameraId isEqualToString:active.cameraId]) {
            self.lastRearCameraId = targetRear.cameraId;
            cm_pb_buf_t lensBuf;
            cm_pb_buf_init(&lensBuf);
            if (cm_pb_encode_write_active_cam(&lensBuf, ++self.nextMsgId, targetRear.cameraId.UTF8String, false)) {
                [self.pendingWritePropIds addObject:@(CM_PB_PROP_ACTIVE_CAM)];
                [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:lensBuf.data length:lensBuf.len]];
            }
            cm_pb_buf_free(&lensBuf);
        }
    }

    cm_pb_buf_t zoomBuf;
    cm_pb_buf_init(&zoomBuf);
    if (cm_pb_encode_write_zoom(&zoomBuf, ++self.nextMsgId, clamped)) {
        [self.pendingWritePropIds addObject:@(CM_PB_PROP_CAM_ZOOM)];
        [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:zoomBuf.data length:zoomBuf.len]];
    }
    cm_pb_buf_free(&zoomBuf);
    self.lastZoomSentMonotonic = CACurrentMediaTime();
}

- (void)setZoomFactor:(float)zoomFactor {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        NSTimeInterval now = CACurrentMediaTime();
        const NSTimeInterval kZoomThrottleSec = 0.08; // 12.5 Hz coalesced updates
        self.pendingZoomFactor = zoomFactor;
        if ((now - self.lastZoomSentMonotonic) >= kZoomThrottleSec) {
            self.hasPendingZoom = NO;
            self.zoomFlushSeq++;
            [self commitZoomFactorInternal:zoomFactor];
        } else {
            // Coalesce high-frequency drags and guarantee final value commit.
            self.hasPendingZoom = YES;
            uint64_t seq = ++self.zoomFlushSeq;
            NSTimeInterval delay = MAX(0.02, kZoomThrottleSec - (now - self.lastZoomSentMonotonic));
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), self.stateQueue, ^{
                if (self.zoomFlushSeq == seq && self.hasPendingZoom) {
                    self.hasPendingZoom = NO;
                    [self commitZoomFactorInternal:self.pendingZoomFactor];
                }
            });
        }
    });
}

- (void)selectCameraId:(NSString *)cameraId {
    if (cameraId.length == 0) return;
    BOOL isAuto = [cameraId isEqualToString:@"LensAuto"];
    [self setActiveCameraId:cameraId isAuto:isAuto];
}

- (void)setActiveCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto {
    NSString *cid = [cameraId copy];
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen || cid.length == 0) return;
        for (CMCameraLens *lens in self.cameraState.availableLenses) {
            if ([lens.cameraId isEqualToString:cid] && !lens.isFront && !lens.isAutoLens) {
                self.lastRearCameraId = cid;
                break;
            }
        }
        cm_pb_buf_t buf;
        cm_pb_buf_init(&buf);
        if (cm_pb_encode_write_active_cam(&buf, ++self.nextMsgId, cid.UTF8String, isAuto)) {
            [self.pendingWritePropIds addObject:@(CM_PB_PROP_ACTIVE_CAM)];
            [self.webrtcTransport sendDataChannelData:[NSData dataWithBytes:buf.data length:buf.len]];
        }
        cm_pb_buf_free(&buf);

        uint64_t gen = self.sessionGen;
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(220 * NSEC_PER_MSEC)), self.stateQueue, ^{
            if (self.sessionGen == gen && self.dcOpen) {
                [self readPostLensSwitchCapabilitiesInternal];
            }
        });
    });
}

- (void)switchToFrontCamera:(BOOL)front {
    dispatch_async(self.stateQueue, ^{
        if (!self.dcOpen) return;
        CMCameraLens *target = nil;
        if (front) {
            for (CMCameraLens *lens in self.cameraState.availableLenses) {
                if (lens.isFront && !lens.isDisabled && !lens.isUnavailable) {
                    target = lens;
                    break;
                }
            }
        } else {
            // Prefer last used rear lens, else back main wide, else first rear lens.
            if (self.lastRearCameraId.length > 0) {
                for (CMCameraLens *lens in self.cameraState.availableLenses) {
                    if ([lens.cameraId isEqualToString:self.lastRearCameraId] && !lens.isFront) {
                        target = lens;
                        break;
                    }
                }
            }
            if (!target) {
                for (CMCameraLens *lens in self.cameraState.availableLenses) {
                    if (!lens.isFront && lens.lensKind == CMCameraLensKindWideMain) {
                        target = lens;
                        break;
                    }
                }
            }
            if (!target) {
                for (CMCameraLens *lens in self.cameraState.availableLenses) {
                    if (!lens.isFront && !lens.isAutoLens) {
                        target = lens;
                        break;
                    }
                }
            }
        }
        if (target.cameraId.length > 0) {
            [self selectCameraId:target.cameraId];
        } else {
            [self notifyWriteFailureForProperty:CM_PB_PROP_ACTIVE_CAM statusCode:2];
        }
    });
}

- (void)toggleFrontRearCamera {
    BOOL wantFront = !self.cameraState.isFrontCameraActive;
    [self switchToFrontCamera:wantFront];
}

- (void)setLUTName:(nullable NSString *)lutName display:(BOOL)display record:(BOOL)record {
    NSString *nameCopy = [lutName copy] ?: @"";
    [self sendEncodedWriteForPropId:CM_PB_PROP_LUT encoder:^BOOL(cm_pb_buf_t *buf, uint64_t msgId) {
        return cm_pb_encode_write_lut(buf, msgId, nameCopy.UTF8String, display, record);
    }];
}

- (void)setFrameRateNum:(uint32_t)num den:(uint32_t)den {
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

@end
