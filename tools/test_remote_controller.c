/*
 * test_remote_controller.c - Host tests for CMRemoteController P1-14 / P1-7 / P2-4 / P2-1
 *
 * Objective-C test source with .c extension. Build & run on macOS:
 *   clang -x objective-c -fobjc-arc -fblocks -O1 -g -Wall -Wextra -Werror \
 *     -Wno-unused-parameter -Wno-nullability-completeness \
 *     -I CineMonitor/Protocol \
 *     -c tools/test_remote_controller.c -o /tmp/test_remote_controller.o
 *   (compile CMRemoteController.m, CMZoomController.m, CMCameraState.m, CMWebSocketClient.m,
 *    CMRemoteAuth.m as Objective-C; CMProtobufCodec.c as C99; link with Foundation QuartzCore
 *    Security CFNetwork)
 */

#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#import "CMRemoteController.h"
#import "CMWebSocketClient.h"
#import "CMCameraState.h"
#import "CMZoomController.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

// ---------------------------------------------------------------------------
// Minimal protobuf writer helpers (test-side)
// ---------------------------------------------------------------------------

static size_t tv_put_varint(uint8_t *out, uint64_t v) {
    size_t n = 0;
    while (v >= 0x80) {
        out[n++] = (uint8_t)((v & 0x7F) | 0x80);
        v >>= 7;
    }
    out[n++] = (uint8_t)v;
    return n;
}

static size_t tv_put_tag(uint8_t *out, uint32_t field, uint32_t wt) {
    return tv_put_varint(out, ((uint64_t)field << 3) | (wt & 7));
}

static size_t tv_put_len(uint8_t *out, uint32_t field, const uint8_t *data, size_t len) {
    size_t n = 0;
    n += tv_put_tag(out + n, field, 2);
    n += tv_put_varint(out + n, len);
    if (len > 0) { memcpy(out + n, data, len); n += len; }
    return n;
}

static size_t tv_hex2bytes(const char *hex, uint8_t *out, size_t cap) {
    size_t len = strlen(hex);
    assert((len % 2) == 0);
    size_t n = len / 2;
    assert(n <= cap);
    for (size_t i = 0; i < n; i++) {
        unsigned v = 0;
        sscanf(hex + i * 2, "%2x", &v);
        out[i] = (uint8_t)v;
    }
    return n;
}

static NSData *tv_build_sub_packet(uint64_t message_id, uint64_t controller_msg_id,
                                   uint32_t kind, const uint8_t *body, size_t body_len) {
    uint8_t sub[2048];
    size_t slen = 0;
    if (message_id > 0) {
        slen += tv_put_tag(sub + slen, 1, 0);
        slen += tv_put_varint(sub + slen, message_id);
    }
    if (controller_msg_id > 0) {
        slen += tv_put_tag(sub + slen, 2, 0);
        slen += tv_put_varint(sub + slen, controller_msg_id);
    }
    slen += tv_put_len(sub + slen, kind, body, body_len);
    uint8_t out[2200];
    size_t olen = tv_put_len(out, 1, sub, slen);
    return [NSData dataWithBytes:out length:olen];
}

static NSData *tv_make_property_event(uint64_t message_id, uint64_t controller_msg_id,
                                      uint32_t kind, uint32_t prop_id, const char *val_hex) {
    uint8_t val[512];
    size_t vlen = tv_hex2bytes(val_hex, val, sizeof(val));
    uint8_t prop[700];
    size_t plen = 0;
    plen += tv_put_tag(prop + plen, 1, 0);
    plen += tv_put_varint(prop + plen, prop_id);
    if (val_hex && val_hex[0]) {
        plen += tv_put_len(prop + plen, prop_id, val, vlen);
    }
    uint8_t body[800];
    size_t blen = tv_put_len(body, 1, prop, plen); // event.property = field 1
    return tv_build_sub_packet(message_id, controller_msg_id, kind, body, blen);
}

static NSData *tv_make_write_response(uint64_t message_id, uint64_t controller_msg_id,
                                      int32_t status, BOOL has_echo, uint32_t echo_prop_id,
                                      const char *echo_val_hex) {
    uint8_t body[900];
    size_t blen = 0;
    blen += tv_put_tag(body + blen, 1, 0);
    blen += tv_put_varint(body + blen, (uint64_t)(int64_t)status);
    if (has_echo) {
        uint8_t val[512];
        size_t vlen = tv_hex2bytes(echo_val_hex ? echo_val_hex : "", val, sizeof(val));
        uint8_t prop[700];
        size_t plen = 0;
        plen += tv_put_tag(prop + plen, 1, 0);
        plen += tv_put_varint(prop + plen, echo_prop_id);
        plen += tv_put_len(prop + plen, echo_prop_id, val, vlen);
        blen += tv_put_len(body + blen, 4, prop, plen); // write_property_response.property = field 4
    }
    return tv_build_sub_packet(message_id, controller_msg_id, CM_PB_SUB_WRITE_PROPERTY_RESPONSE, body, blen);
}

// ---------------------------------------------------------------------------
// Sent ControllerMessages parser (test-side)
// ---------------------------------------------------------------------------

typedef struct {
    BOOL isWrite;
    BOOL isRead;
    BOOL isStartPreview;
    uint64_t msgId;
    uint32_t propId;
    const uint8_t *value;
    size_t valueLen;
    uint32_t startCodec;
} sent_msg_t;

static BOOL tv_rd_varint(const uint8_t **pp, const uint8_t *end, uint64_t *out) {
    uint64_t v = 0; int shift = 0;
    while (*pp < end) {
        uint8_t b = *(*pp)++;
        v |= (uint64_t)(b & 0x7F) << shift;
        if (!(b & 0x80)) { *out = v; return YES; }
        shift += 7;
    }
    return NO;
}

static BOOL tv_parse_sent(NSData *data, sent_msg_t *out) {
    memset(out, 0, sizeof(*out));
    const uint8_t *p = data.bytes;
    const uint8_t *end = p + data.length;
    while (p < end) {
        uint64_t tag = 0;
        if (!tv_rd_varint(&p, end, &tag)) return NO;
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        if (wt != 2) {
            if (wt == 0) { uint64_t dummy; if (!tv_rd_varint(&p, end, &dummy)) return NO; continue; }
            return NO;
        }
        uint64_t n = 0;
        if (!tv_rd_varint(&p, end, &n) || n > (uint64_t)(end - p)) return NO;
        if (f == 1) {
            const uint8_t *cm = p;
            const uint8_t *cmEnd = p + n;
            while (cm < cmEnd) {
                uint64_t ctag = 0;
                if (!tv_rd_varint(&cm, cmEnd, &ctag)) return NO;
                uint32_t cf = (uint32_t)(ctag >> 3), cwt = (uint32_t)(ctag & 7);
                if (cwt == 0) {
                    uint64_t v = 0;
                    if (!tv_rd_varint(&cm, cmEnd, &v)) return NO;
                    if (cf == 1) out->msgId = v;
                } else if (cwt == 2) {
                    uint64_t ln = 0;
                    if (!tv_rd_varint(&cm, cmEnd, &ln) || ln > (uint64_t)(cmEnd - cm)) return NO;
                    const uint8_t *body = cm;
                    const uint8_t *bEnd = cm + ln;
                    if (cf == 5) { // ReadPropertyRequest
                        out->isRead = YES;
                        while (body < bEnd) {
                            uint64_t rtag = 0;
                            if (!tv_rd_varint(&body, bEnd, &rtag)) break;
                            uint32_t rf = (uint32_t)(rtag >> 3), rwt = (uint32_t)(rtag & 7);
                            if (rwt == 0) { uint64_t v; if (!tv_rd_varint(&body, bEnd, &v)) break; if (rf == 1) out->propId = (uint32_t)v; }
                            else break;
                        }
                    } else if (cf == 6) { // WritePropertyRequest
                        out->isWrite = YES;
                        while (body < bEnd) {
                            uint64_t rtag = 0;
                            if (!tv_rd_varint(&body, bEnd, &rtag)) break;
                            uint32_t rf = (uint32_t)(rtag >> 3), rwt = (uint32_t)(rtag & 7);
                            if (rwt != 2) break;
                            uint64_t rn = 0;
                            if (!tv_rd_varint(&body, bEnd, &rn) || rn > (uint64_t)(bEnd - body)) break;
                            if (rf == 1) {
                                const uint8_t *pp = body;
                                const uint8_t *ppEnd = body + rn;
                                uint64_t propId = 0; BOOL haveId = NO;
                                while (pp < ppEnd) {
                                    uint64_t ptag = 0;
                                    if (!tv_rd_varint(&pp, ppEnd, &ptag)) break;
                                    uint32_t pf = (uint32_t)(ptag >> 3), pwt = (uint32_t)(ptag & 7);
                                    if (pwt == 0) {
                                        uint64_t v; if (!tv_rd_varint(&pp, ppEnd, &v)) break;
                                        if (pf == 1) { propId = v; haveId = YES; out->propId = (uint32_t)v; }
                                    } else if (pwt == 2) {
                                        uint64_t ln2 = 0;
                                        if (!tv_rd_varint(&pp, ppEnd, &ln2) || ln2 > (uint64_t)(ppEnd - pp)) break;
                                        if (haveId && pf == propId) { out->value = pp; out->valueLen = (size_t)ln2; }
                                        pp += ln2;
                                    } else break;
                                }
                            }
                            body += rn;
                        }
                    } else if (cf == 7) { // StartPreviewRequest
                        out->isStartPreview = YES;
                        while (body < bEnd) {
                            uint64_t rtag = 0;
                            if (!tv_rd_varint(&body, bEnd, &rtag)) break;
                            uint32_t rf = (uint32_t)(rtag >> 3), rwt = (uint32_t)(rtag & 7);
                            if (rwt == 0) { uint64_t v; if (!tv_rd_varint(&body, bEnd, &v)) break; if (rf == 1) out->startCodec = (uint32_t)v; }
                            else if (rwt == 2) {
                                uint64_t ln = 0; if (!tv_rd_varint(&body, bEnd, &ln) || ln > (uint64_t)(bEnd - body)) break; body += ln;
                            } else break;
                        }
                    }
                    cm += ln;
                } else if (cwt == 1) { cm += 8; }
                else if (cwt == 5) { cm += 4; }
                else return NO;
            }
        }
        p += n;
    }
    return YES;
}

static void tv_assert_value_hex(NSData *data, uint64_t expected_msg_id, uint32_t expected_prop, const char *expected_hex) {
    sent_msg_t sm;
    assert(tv_parse_sent(data, &sm));
    assert(sm.isWrite);
    assert(sm.msgId == expected_msg_id);
    assert(sm.propId == expected_prop);
    uint8_t exp[256];
    size_t exp_len = tv_hex2bytes(expected_hex, exp, sizeof(exp));
    if (sm.valueLen != exp_len || memcmp(sm.value, exp, exp_len) != 0) {
        fprintf(stderr, "vector mismatch prop=%u got=", expected_prop);
        for (size_t i = 0; i < sm.valueLen; i++) fprintf(stderr, "%02x", sm.value[i]);
        fprintf(stderr, " expected=%s\n", expected_hex);
        assert(0);
    }
}

// ---------------------------------------------------------------------------
// Mock transport & delegate
// ---------------------------------------------------------------------------

@interface HandoffSocket : CMWebSocketClient
@property (nonatomic, assign) int byes;
@property (nonatomic, assign) BOOL closed;
@end
@implementation HandoffSocket
- (BOOL)isOpen { return !_closed; }
- (void)close { _closed = YES; }
- (BOOL)sendText:(NSString *)text {
    if ([text containsString:@"bye_message"]) _byes++;
    return !_closed;
}
@end

@interface TestTransport : NSObject <CMWebRTCTransport>
@property (nonatomic, strong) NSMutableArray<NSData *> *sent;
@property (nonatomic, assign) BOOL sendResult;
@property (nonatomic, assign) int sendCalls;
@property (nonatomic, assign) int dcCloses;
@property (nonatomic, assign) int pcCloses;
@end

@implementation TestTransport
@synthesize transportDelegate = _transportDelegate;
- (instancetype)init {
    self = [super init];
    if (self) {
        _sent = [NSMutableArray array];
        _sendResult = YES;
    }
    return self;
}
- (BOOL)preparePeerConnectionWithError:(NSError **)error { return YES; }
- (void)handleRemoteSDPOffer:(NSString *)sdpOffer forSubordinateMsgId:(uint64_t)subordinateMsgId {}
- (void)addRemoteICECandidate:(NSString *)candidateSDP sdpMid:(NSString *)sdpMid sdpMLineIndex:(int)sdpMLineIndex {}
- (BOOL)sendDataChannelData:(NSData *)data {
    self.sendCalls++;
    if (!self.sendResult) return NO;
    [self.sent addObject:[data copy]];
    return YES;
}
- (void)closeDataChannel { _dcCloses++; }
- (void)closePeerConnection { _pcCloses++; }
@end

@interface TestDelegate : NSObject <CMRemoteControllerDelegate>
@property (nonatomic, strong) NSMutableArray<CMWriteFailureInfo *> *infos;
@property (nonatomic, strong) NSMutableArray<NSNumber *> *legacyStatuses;
@property (nonatomic, strong) NSMutableArray<NSNumber *> *legacyProps;
@property (nonatomic, assign) int updates;
@end

@implementation TestDelegate
- (instancetype)init {
    self = [super init];
    if (self) {
        _infos = [NSMutableArray array];
        _legacyStatuses = [NSMutableArray array];
        _legacyProps = [NSMutableArray array];
    }
    return self;
}
- (void)remoteController:(CMRemoteController *)controller didChangeState:(CMSessionState)state detail:(NSString *)detail {}
- (void)remoteController:(CMRemoteController *)controller didUpdateState:(CMCameraState *)cameraState propertyId:(cm_pb_property_id_t)propertyId {
    self.updates++;
}
- (void)remoteController:(CMRemoteController *)controller didFailWriteProperty:(cm_pb_property_id_t)propertyId statusCode:(int32_t)statusCode reason:(NSString *)reason {
    [self.legacyProps addObject:@((int)propertyId)];
    [self.legacyStatuses addObject:@(statusCode)];
}
- (void)remoteController:(CMRemoteController *)controller didFailWriteWithInfo:(CMWriteFailureInfo *)info {
    [self.infos addObject:info];
}
@end

// ---------------------------------------------------------------------------
// Fixture helpers
// ---------------------------------------------------------------------------

#define OPEN_FLUSH(f) do { [f.rc webrtcTransportDidOpenDataChannel:f.t]; dispatch_sync(f.sq, ^{}); } while (0)
#define FLUSH(f) do { dispatch_sync(f.sq, ^{}); } while (0)
#define FLUSH_PUMP(f) do { dispatch_sync(f.sq, ^{}); [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.06]]; dispatch_sync(f.sq, ^{}); } while (0)
#define CLEAR_SENT(f) do { [f.t.sent removeAllObjects]; } while (0)
#define INJECT(f, data) do { [f.rc webrtcTransport:(id)f.t didReceiveDataChannelData:(data)]; dispatch_sync(f.sq, ^{}); } while (0)

typedef struct {
    CMRemoteController *rc;
    CMZoomController *zc;
    CMCameraState *cam;
    TestTransport *t;
    TestDelegate *del;
    dispatch_queue_t sq;
    uint64_t lastMsgId;
    uint32_t lastPropId;
    NSData *lastWritePacket;
} rc_fixture_t;

static rc_fixture_t make_rc_fixture(void) {
    rc_fixture_t f;
    CMRemoteController *rc = [[CMRemoteController alloc] initWithControllerName:@"TestPad"];
    TestTransport *t = [[TestTransport alloc] init];
    TestDelegate *del = [[TestDelegate alloc] init];
    rc.webrtcTransport = t;
    rc.delegate = del;
    f.rc = rc;
    f.zc = rc.zoomController;
    f.cam = rc.cameraState;
    f.t = t;
    f.del = del;
    f.sq = (dispatch_queue_t)[rc valueForKey:@"stateQueue"];
    f.lastMsgId = 0;
    f.lastPropId = 0;
    f.lastWritePacket = nil;
    // The fixture skips TCP signaling and starts at an authenticated DataChannel.
    [rc setValue:@YES forKey:@"wantConnected"];
    [rc setValue:@YES forKey:@"wsAuthorized"];
    OPEN_FLUSH(f);
    CLEAR_SENT(f);
    return f;
}

// Find last write packet in sent log, parse it, remove it from log so next send starts clean.
static sent_msg_t take_last_write(rc_fixture_t *f, NSData **outData) {
    sent_msg_t sm;
    memset(&sm, 0, sizeof(sm));
    for (NSInteger i = (NSInteger)f->t.sent.count - 1; i >= 0; i--) {
        NSData *d = f->t.sent[(NSUInteger)i];
        sent_msg_t tmp;
        if (tv_parse_sent(d, &tmp) && tmp.isWrite) {
            sm = tmp;
            if (outData) *outData = d;
            return sm;
        }
    }
    assert(0 && "no write packet sent");
    return sm;
}

static int count_reads_for_prop(rc_fixture_t *f, uint32_t propId) {
    int n = 0;
    for (NSData *d in f->t.sent) {
        sent_msg_t sm;
        if (tv_parse_sent(d, &sm) && sm.isRead && sm.propId == propId) n++;
    }
    return n;
}

static int count_writes(rc_fixture_t *f) {
    int n = 0;
    for (NSData *d in f->t.sent) {
        sent_msg_t sm;
        if (tv_parse_sent(d, &sm) && sm.isWrite) n++;
    }
    return n;
}

static void clear_sent(rc_fixture_t *f) {
    [f->t.sent removeAllObjects];
    f->del.infos = [NSMutableArray array];
    f->del.legacyProps = [NSMutableArray array];
    f->del.legacyStatuses = [NSMutableArray array];
}

// ---------------------------------------------------------------------------
// Tests
// ---------------------------------------------------------------------------

static void test_iso_coalesce_throttle_final_and_zero_id_ack(void) {
    rc_fixture_t f = make_rc_fixture();
    f.cam.isoMin = 50;
    f.cam.isoMax = 3200;

    // 100 rapid non-final updates without ACK: single in-flight, sends <= ceil(duration/66ms)+2.
    NSTimeInterval start = CACurrentMediaTime();
    for (int i = 0; i < 100; i++) {
        uint32_t iso = (uint32_t)(100 + i); // 100..199
        [f.rc setISO:iso isAuto:NO final:NO];
    }
    FLUSH(f);
    NSTimeInterval elapsed = CACurrentMediaTime() - start;
    int sentNoAck = count_writes(&f);
    int bound = (int)ceil(elapsed / 0.066) + 2;
    assert(sentNoAck >= 1);
    assert(sentNoAck <= bound);
    assert(sentNoAck == 1); // in-flight gate holds until ACK or 2000ms TTL
    sent_msg_t first = take_last_write(&f, NULL);
    assert(first.propId == CM_PB_PROP_CAM_SENSIBILITY);
    // First sent value was iso=100 manual: 08021064
    tv_assert_value_hex(f.t.sent.lastObject, first.msgId, CM_PB_PROP_CAM_SENSIBILITY, "08021064");

    // Final commit while in-flight: must be sent immediately after ACK, value = last target 800.
    clear_sent(&f);
    [f.rc setISO:800 isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 0); // still waiting for ACK of first write

    // Real Xiaomi firmware omits controller_message_id (0) and echoes no property: single
    // outstanding write must match unambiguously and trigger final resend.
    INJECT(f, tv_make_write_response(500, 0, 1, NO, 0, NULL));
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t finalMsg = take_last_write(&f, NULL);
    assert(finalMsg.propId == CM_PB_PROP_CAM_SENSIBILITY);
    // 800 manual = 080210a006
    tv_assert_value_hex(f.t.sent.lastObject, finalMsg.msgId, CM_PB_PROP_CAM_SENSIBILITY, "080210a006");

    // Exact controller_message_id match on final ACK -> enters settle and issues readback.
    clear_sent(&f);
    INJECT(f, tv_make_write_response(501, finalMsg.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    assert(count_writes(&f) == 0);

    // Zero-id fallback matches single outstanding write; check diag counters.
    CMProtocolDiagSnapshot snap = [f.rc consumeDiagSnapshot];
    assert(snap.controllerIdMissingMatches == 1);
    assert(snap.unmatchedWriteResponses == 0);

    // New write after ACK within 66ms throttle: latest wins, trailing sends.
    clear_sent(&f);
    [f.rc setISO:400 isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t m400 = take_last_write(&f, NULL);
    // exact ACK
    INJECT(f, tv_make_write_response(600, m400.msgId, 1, NO, 0, NULL));
    clear_sent(&f);
    // immediately set non-final 500 (inside throttle window) -> pending, no immediate send
    [f.rc setISO:500 isAuto:NO final:NO];
    FLUSH(f);
    assert(count_writes(&f) == 0);
    // final 600 while pending cancels trailing and sends immediately
    [f.rc setISO:600 isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t m600 = take_last_write(&f, NULL);
    // 600 = 0x258 -> varint d8 04 => 080210d804
    tv_assert_value_hex(f.t.sent.lastObject, m600.msgId, CM_PB_PROP_CAM_SENSIBILITY, "080210d804");

    // Unmatched nonzero controller_message_id: counted, never clears in-flight, never FIFO.
    clear_sent(&f);
    INJECT(f, tv_make_write_response(700, m600.msgId + 999, 1, NO, 0, NULL));
    FLUSH(f);
    CMProtocolDiagSnapshot snap2 = [f.rc consumeDiagSnapshot];
    assert(snap2.unmatchedWriteResponses == 1);
    // Real ACK still resolves the write afterwards.
    INJECT(f, tv_make_write_response(701, m600.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    CMProtocolDiagSnapshot snap3 = [f.rc consumeDiagSnapshot];
    assert(snap3.unmatchedWriteResponses == 0);

    printf("[PASS] test_iso_coalesce_throttle_final_and_zero_id_ack\n");
}

static void test_range_validation_and_failure_info(void) {
    rc_fixture_t f = make_rc_fixture();
    // Range not reported yet -> ISO/WB/Tint writes rejected with OUT_OF_RANGE, not sent.
    [f.rc setISO:400 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1);
    CMWriteFailureInfo *info = f.del.infos[0];
    assert(info.propertyId == CM_PB_PROP_CAM_SENSIBILITY);
    assert([info.paramKey isEqualToString:@"iso"]);
    assert(info.targetValue.unsignedIntValue == 400);
    assert(info.errorCode == CMWriteErrorCodeOutOfRange);
    assert(info.statusCode == -1);
    assert(info.isAuto == NO);
    assert(f.del.legacyProps.count == 1 && f.del.legacyProps[0].intValue == CM_PB_PROP_CAM_SENSIBILITY);

    // Range reported 50..3200: out-of-range rejected locally with rangeMin/rangeMax.
    f.cam.isoMin = 50;
    f.cam.isoMax = 3200;
    clear_sent(&f);
    [f.rc setISO:4000 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1);
    info = f.del.infos[0];
    assert(info.errorCode == CMWriteErrorCodeOutOfRange);
    assert(info.rangeMin.intValue == 50);
    assert(info.rangeMax.intValue == 3200);
    assert(info.targetValue.unsignedIntValue == 4000);

    // In-range manual ISO 400 -> sends; camera status 2 without echo -> readback + OUT_OF_RANGE.
    clear_sent(&f);
    [f.rc setISO:400 isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t isoMsg = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, isoMsg.msgId, CM_PB_PROP_CAM_SENSIBILITY, "0802109003");
    clear_sent(&f);
    INJECT(f, tv_make_write_response(800, isoMsg.msgId, 2, NO, 0, NULL));
    FLUSH_PUMP(f);
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_SENSIBILITY) == 1);
    assert(f.del.infos.count == 1);
    info = f.del.infos[0];
    assert(info.propertyId == CM_PB_PROP_CAM_SENSIBILITY);
    assert([info.paramKey isEqualToString:@"iso"]);
    assert(info.targetValue.unsignedIntValue == 400);
    assert(info.rangeMin.intValue == 50 && info.rangeMax.intValue == 3200);
    assert(info.errorCode == CMWriteErrorCodeOutOfRange);
    assert(info.statusCode == 2);
    assert(f.del.legacyStatuses.count == 1 && f.del.legacyStatuses[0].intValue == 2);

    // Failure with echo property -> echo applied, NO extra ReadPropertyRequest.
    clear_sent(&f);
    [f.rc setISO:800 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t isoMsg2 = take_last_write(&f, NULL);
    clear_sent(&f);
    INJECT(f, tv_make_write_response(801, isoMsg2.msgId, 2, YES, CM_PB_PROP_CAM_SENSIBILITY, "0802109003"));
    FLUSH_PUMP(f);
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_SENSIBILITY) == 0);
    assert(f.cam.iso == 400);
    assert(f.del.infos.count == 1);

    // AUTO write: metering-only bytes 0801, no range validation.
    clear_sent(&f);
    [f.rc setISO:0 isAuto:YES final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t autoMsg = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, autoMsg.msgId, CM_PB_PROP_CAM_SENSIBILITY, "0801");
    INJECT(f, tv_make_write_response(810, autoMsg.msgId, 1, NO, 0, NULL));
    FLUSH(f);

    // WB range readiness + out-of-range validation.
    clear_sent(&f);
    [f.rc setWhiteBalanceKelvin:5600 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);
    f.cam.wbMin = 2500;
    f.cam.wbMax = 10000;
    clear_sent(&f);
    [f.rc setWhiteBalanceKelvin:5600 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t wbMsg = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, wbMsg.msgId, CM_PB_PROP_CAM_WHITE_BALANCE, "080210e02b");
    INJECT(f, tv_make_write_response(820, wbMsg.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    clear_sent(&f);
    [f.rc setWhiteBalanceKelvin:1500 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].rangeMin.intValue == 2500 && f.del.infos[0].rangeMax.intValue == 10000);

    // Tint range + write.
    f.cam.tintMin = -50;
    f.cam.tintMax = 50;
    clear_sent(&f);
    [f.rc setTint:-12 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t tintMsg = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, tintMsg.msgId, CM_PB_PROP_CAM_TINT, "080210f4ffffffffffffffff01");
    INJECT(f, tv_make_write_response(821, tintMsg.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    clear_sent(&f);
    [f.rc setTint:60 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);

    // EV + Focus range validation.
    f.cam.evMin = -4.0f; f.cam.evMax = 4.0f;
    clear_sent(&f);
    [f.rc setExposureCompensation:5.0f final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);
    clear_sent(&f);
    [f.rc setExposureCompensation:0.5f final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    f.cam.focusMin = 0.0f; f.cam.focusMax = 10.0f;
    clear_sent(&f);
    [f.rc setFocusValue:11.0f isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);

    printf("[PASS] test_range_validation_and_failure_info\n");
}

static void test_status3_readonly_and_settle_filter(void) {
    rc_fixture_t f = make_rc_fixture();
    f.cam.wbMin = 2500; f.cam.wbMax = 10000;
    f.cam.isoMin = 50; f.cam.isoMax = 3200;

    // status 3 -> READ_ONLY + readOnlyProps records prop id.
    [f.rc setWhiteBalanceKelvin:5600 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t wbMsg = take_last_write(&f, NULL);
    clear_sent(&f);
    INJECT(f, tv_make_write_response(900, wbMsg.msgId, 3, NO, 0, NULL));
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 1);
    assert(f.del.infos[0].errorCode == CMWriteErrorCodeReadOnly);
    assert(f.del.infos[0].statusCode == 3);
    assert([[f.rc readOnlyProps] containsObject:@(CM_PB_PROP_CAM_WHITE_BALANCE)]);
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_WHITE_BALANCE) == 1);

    // Success + settle: matching readback confirmed, mismatching readback ignored within 300ms.
    clear_sent(&f);
    [f.rc setWhiteBalanceKelvin:5000 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t wb2 = take_last_write(&f, NULL);
    clear_sent(&f);
    INJECT(f, tv_make_write_response(901, wb2.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    // Auto readback request sent after success without echo.
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_WHITE_BALANCE) >= 1);
    // Mismatching push inside 300ms window ignored.
    INJECT(f, tv_make_property_event(902, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_WHITE_BALANCE, "080110a01f")); // 4000K
    FLUSH(f);
    assert(f.cam.whiteBalanceKelvin != 4000);
    // Matching push confirms and applies 5000K: field1=2 meter manual? 0802 10 88 27 (5000=0x1388 -> 88 27)
    INJECT(f, tv_make_property_event(903, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_WHITE_BALANCE, "0802108827"));
    FLUSH(f);
    assert(f.cam.whiteBalanceKelvin == 5000);

    // After 300ms settle window, camera push becomes authoritative again.
    clear_sent(&f);
    [f.rc setWhiteBalanceKelvin:5200 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t wb3 = take_last_write(&f, NULL);
    clear_sent(&f);
    INJECT(f, tv_make_write_response(904, wb3.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    INJECT(f, tv_make_property_event(905, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_WHITE_BALANCE, "080110a01f")); // 4000K mismatch
    FLUSH(f);
    assert(f.cam.whiteBalanceKelvin != 4000);
    usleep(340 * 1000);
    FLUSH(f); // settle expiry readback + timers
    INJECT(f, tv_make_property_event(906, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_WHITE_BALANCE, "080110a01f"));
    FLUSH(f);
    assert(f.cam.whiteBalanceKelvin == 4000);

    // Read-property-response with unmatched controller_message_id is dropped.
    clear_sent(&f);
    INJECT(f, tv_make_property_event(907, 12345, CM_PB_SUB_READ_PROPERTY_RESPONSE, CM_PB_PROP_CAM_WHITE_BALANCE, "080110b004")); // 600K nonsense
    FLUSH(f);
    assert(f.cam.whiteBalanceKelvin == 4000);

    printf("[PASS] test_status3_readonly_and_settle_filter\n");
}

static void test_focus_missing_ack(void) {
    rc_fixture_t f = make_rc_fixture();
    clear_sent(&f);
    [f.rc setFocusValue:0.5f isAuto:NO final:NO];
    FLUSH(f);
    sent_msg_t first = take_last_write(&f, NULL);
    [f.rc setFocusValue:0.6f isAuto:NO final:NO];
    [f.rc setFocusValue:0.75f isAuto:NO final:YES];
    usleep(210 * 1000);
    FLUSH_PUMP(f);
    sent_msg_t check;
    assert(tv_parse_sent(f.t.sent.lastObject, &check) && check.isRead && check.propId == CM_PB_PROP_CAM_FOCUS);
    INJECT(f, tv_make_property_event(901, check.msgId + 10, CM_PB_SUB_READ_PROPERTY_RESPONSE, CM_PB_PROP_CAM_FOCUS, "150000003f"));
    FLUSH(f);
    assert(count_writes(&f) == 1);
    INJECT(f, tv_make_property_event(902, check.msgId, CM_PB_SUB_READ_PROPERTY_RESPONSE, CM_PB_PROP_CAM_FOCUS, "150000003f"));
    FLUSH(f);
    assert(count_writes(&f) == 2);
    sent_msg_t last = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, last.msgId, CM_PB_PROP_CAM_FOCUS, "150000403f");
    INJECT(f, tv_make_write_response(903, first.msgId, 2, NO, 0, NULL));
    INJECT(f, tv_make_write_response(904, last.msgId, 1, NO, 0, NULL));
    INJECT(f, tv_make_property_event(905, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_FOCUS, "150000403f"));
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 0 && fabsf(f.cam.focusValue - 0.75f) < .001f);
    printf("[PASS] test_focus_missing_ack\n");
}

static void test_ttl_timeout_and_read_only_session_state(void) {
    rc_fixture_t f = make_rc_fixture();
    f.cam.isoMin = 50; f.cam.isoMax = 3200;
    f.cam.iso = 100;
    [f.rc setISO:800 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t m = take_last_write(&f, NULL);
    (void)m;
    clear_sent(&f);
    CMSessionState stateBefore = f.rc.sessionState;
    // No response -> 2000ms TTL timeout -> TIMEOUT failure + readback; session state untouched.
    usleep(2100 * 1000);
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 1);
    CMWriteFailureInfo *info = f.del.infos[0];
    assert(info.errorCode == CMWriteErrorCodeTimeout);
    assert(info.statusCode == -1);
    assert(info.targetValue.unsignedIntValue == 800);
    assert(info.rangeMin.intValue == 50 && info.rangeMax.intValue == 3200);
    assert([info.paramKey isEqualToString:@"iso"]);
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_SENSIBILITY) >= 1);
    assert(f.rc.sessionState == stateBefore);
    assert(f.rc.zoomController.isInteracting == NO);

    printf("[PASS] test_ttl_timeout_and_read_only_session_state\n");
}

static void test_shutter_angle_write_fallback_and_validation(void) {
    rc_fixture_t f = make_rc_fixture();
    f.cam.fpsNum = 24; f.cam.fpsDen = 1;
    f.cam.shutterMinDen = 24; f.cam.shutterMaxDen = 8000;

    // Angle mode writes field3 float angle first (not converted speed).
    [f.rc setShutterAngle:180.0f isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t angMsg = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, angMsg.msgId, CM_PB_PROP_CAM_SHUTTER, "08021d00003443");

    // status 2 -> silent one-time fallback to speed field2 1/48.
    clear_sent(&f);
    INJECT(f, tv_make_write_response(1000, angMsg.msgId, 2, NO, 0, NULL));
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 0); // no failure surfaced yet
    assert(count_writes(&f) == 1);
    sent_msg_t fbMsg = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, fbMsg.msgId, CM_PB_PROP_CAM_SHUTTER, "0802120408011030");

    // Fallback failure status 2 -> OUT_OF_RANGE reported with target angle and range.
    clear_sent(&f);
    INJECT(f, tv_make_write_response(1001, fbMsg.msgId, 2, NO, 0, NULL));
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 1);
    CMWriteFailureInfo *info = f.del.infos[0];
    assert(info.propertyId == CM_PB_PROP_CAM_SHUTTER);
    assert([info.paramKey isEqualToString:@"shutter"]);
    assert(fabsf(info.targetValue.floatValue - 180.0f) < 0.01f);
    assert(info.errorCode == CMWriteErrorCodeOutOfRange);
    assert(info.statusCode == 2);

    // 300ms no-response fallback also triggers once.
    clear_sent(&f);
    [f.rc setShutterAngle:90.0f isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t a90 = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, a90.msgId, CM_PB_PROP_CAM_SHUTTER, "08021d0000b442");
    clear_sent(&f);
    usleep(340 * 1000);
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t fb90 = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, fb90.msgId, CM_PB_PROP_CAM_SHUTTER, "0802120408011060");
    // Finish the fallback write so state is clean.
    INJECT(f, tv_make_write_response(1002, fb90.msgId, 1, NO, 0, NULL));

    // Speed mode writes field2 directly and validates den range.
    clear_sent(&f);
    [f.rc setShutterSpeedDenominator:48 isAuto:NO final:YES];
    FLUSH(f);
    sent_msg_t spd = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, spd.msgId, CM_PB_PROP_CAM_SHUTTER, "0802120408011030");
    clear_sent(&f);
    [f.rc setShutterSpeedDenominator:20000 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);
    // Angle below 11.25 deg rejected locally.
    clear_sent(&f);
    [f.rc setShutterAngle:5.0f isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);
    // frameRate <= 0 rejects writes.
    f.cam.fpsNum = 0; f.cam.fpsDen = 1;
    clear_sent(&f);
    [f.rc setShutterSpeedDenominator:48 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeInvalidValue);

    printf("[PASS] test_shutter_angle_write_fallback_and_validation\n");
}

static void test_extended_properties_p2_4(void) {
    rc_fixture_t f = make_rc_fixture();

    // Extended property state application (decode -> CMCameraState) via push events.
    INJECT(f, tv_make_property_event(1100, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_APERTURE_VALUES, "0a084c656e7332356d6d1204b81ee53f"));
    INJECT(f, tv_make_property_event(1101, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_STABILIZATION_VALUES, "0a084c656e7332356d6d12020102"));
    INJECT(f, tv_make_property_event(1102, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_AVAILABLE_AUTO_EXPOSURE_PREFERENCES, "0a0103"));
    INJECT(f, tv_make_property_event(1103, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE, "0803"));
    INJECT(f, tv_make_property_event(1104, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_ZOOM_TRANSITION, "0d0000803f"));
    INJECT(f, tv_make_property_event(1105, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_STATE, "0802"));
    INJECT(f, tv_make_property_event(1106, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_FOCUS_MARKERS, "0d0000003f2802"));
    INJECT(f, tv_make_property_event(1107, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_RECORDING_FORMAT, "08801e10f0101801"));
    INJECT(f, tv_make_property_event(1108, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_AUDIO_SOURCE, "0a0744656661756c741002"));
    INJECT(f, tv_make_property_event(1109, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_LIGHT, "1832"));
    INJECT(f, tv_make_property_event(1110, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CLOUD_STATE, ""));
    FLUSH_PUMP(f);
    assert(f.cam.availableApertures.count == 1 && fabsf(f.cam.availableApertures[0].floatValue - 1.79f) < 1e-4f);
    assert([f.cam.apertureLensName isEqualToString:@"Lens25mm"]);
    assert(f.cam.availableStabilizationLevels.count == 2);
    assert(f.cam.availableStabilizationLevels[0].intValue == 1 && f.cam.availableStabilizationLevels[1].intValue == 2);
    assert(f.cam.availableAutoExposurePreferences.count == 1 && f.cam.availableAutoExposurePreferences[0].intValue == 3);
    assert(f.cam.autoExposurePreference == 3);
    assert(fabsf(f.cam.zoomTransition - 1.0f) < 1e-6f);
    assert(f.cam.cameraStateCode == 2);
    assert(fabsf(f.cam.focusMarkerPos - 0.5f) < 1e-6f && f.cam.focusMarkerState == 2);
    assert(f.cam.videoWidth == 3840 && f.cam.videoHeight == 2160 && f.cam.colorSpace == 1 && f.cam.isOpenGate == NO);
    assert([f.cam.audioSourceName isEqualToString:@"Default"] && f.cam.audioChannels == 2);
    assert(f.cam.lightEnabled == NO && f.cam.lightValue == 50);
    assert(f.cam.cloudStateRawPresent == YES);

    // Aperture write: valid -> field1 float32 1.79; readback 33 confirm; invalid -> pre-send failure.
    clear_sent(&f);
    [f.rc setAperture:1.79f];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t ap = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, ap.msgId, CM_PB_PROP_CAM_APERTURE, "0db81ee53f");
    clear_sent(&f);
    INJECT(f, tv_make_write_response(1200, ap.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_APERTURE) >= 1);
    INJECT(f, tv_make_property_event(1201, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_APERTURE, "0db81ee53f"));
    FLUSH(f);
    assert(fabsf(f.cam.aperture - 1.79f) < 1e-4f);
    clear_sent(&f);
    [f.rc setAperture:2.8f];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1);
    assert(f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);
    assert(f.del.infos[0].propertyId == CM_PB_PROP_CAM_APERTURE);
    assert([f.del.infos[0].paramKey isEqualToString:@"aperture"]);

    // AE preference write 3 -> 0803; status 3 marks read-only.
    clear_sent(&f);
    [f.rc setAutoExposurePreference:3];
    FLUSH(f);
    sent_msg_t ae = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, ae.msgId, CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE, "0803");
    clear_sent(&f);
    INJECT(f, tv_make_write_response(1202, ae.msgId, 3, NO, 0, NULL));
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 1);
    assert(f.del.infos[0].errorCode == CMWriteErrorCodeReadOnly);
    assert([[f.rc readOnlyProps] containsObject:@(CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE)]);
    // AE preference out of available list rejected.
    clear_sent(&f);
    [f.rc setAutoExposurePreference:2];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);

    // Stabilization write 2 -> 0802; out-of-list rejected.
    clear_sent(&f);
    [f.rc setStabilizationLevel:2];
    FLUSH(f);
    sent_msg_t stab = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, stab.msgId, CM_PB_PROP_CAM_STABILIZATION, "0802");
    clear_sent(&f);
    [f.rc setStabilizationLevel:5];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);

    // Light write enabled=true value=50 -> 08011832; level >100 rejected.
    clear_sent(&f);
    // finish previous stabilization write so serialization doesn't delay light: ACK it
    INJECT(f, tv_make_write_response(1203, stab.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    clear_sent(&f);
    [f.rc setTorchEnabled:YES level:50];
    FLUSH(f);
    sent_msg_t light = take_last_write(&f, NULL);
    tv_assert_value_hex(f.t.sent.lastObject, light.msgId, CM_PB_PROP_CAM_LIGHT, "08011832");
    clear_sent(&f);
    INJECT(f, tv_make_write_response(1204, light.msgId, 1, NO, 0, NULL));
    FLUSH(f);
    clear_sent(&f);
    [f.rc setTorchEnabled:YES level:150];
    FLUSH_PUMP(f);
    assert(count_writes(&f) == 0);
    assert(f.del.infos.count == 1 && f.del.infos[0].errorCode == CMWriteErrorCodeOutOfRange);

    // Extended read list includes 2/17/20/21/31/32/35/36/37/38/39 only.
    // Real-device BUG-1: PropertyId 43/44 are outside the camera app's enum and crash it if
    // requested, so they must NEVER be sent; they are marked unsupported locally instead.
    clear_sent(&f);
    f.cam.continuousRecordingUnsupported = NO;
    f.cam.flickerFreeShutterUnsupported = NO;
    [f.rc readAllProperties];
    FLUSH(f);
    const uint32_t expectedExt[] = {2, 17, 20, 21, 31, 32, 35, 36, 37, 38, 39};
    for (size_t i = 0; i < sizeof(expectedExt) / sizeof(expectedExt[0]); i++) {
        assert(count_reads_for_prop(&f, expectedExt[i]) >= 1);
    }
    assert(count_reads_for_prop(&f, 43) == 0);
    assert(count_reads_for_prop(&f, 44) == 0);
    assert(f.cam.continuousRecordingUnsupported == YES);
    assert(f.cam.flickerFreeShutterUnsupported == YES);
    usleep(2100 * 1000);
    FLUSH(f);
    assert(count_reads_for_prop(&f, 43) == 0);
    assert(count_reads_for_prop(&f, 44) == 0);
    assert(f.cam.continuousRecordingUnsupported == YES);
    assert(f.cam.flickerFreeShutterUnsupported == YES);

    printf("[PASS] test_extended_properties_p2_4\n");
}

static void test_p2_1_decode_telemetry_and_zoom_wire_msgid(void) {
    rc_fixture_t f = make_rc_fixture();
    f.cam.supportedVideoCodecs = @[@(CMRemoteVideoCodecH265Main)];

    clear_sent(&f);
    [f.rc startPreviewWithFPS:30 audioChannels:2];
    FLUSH(f);
    assert(f.cam.activeVideoCodec == CMRemoteVideoCodecH265Main);
    assert([f.cam.videoCodecText isEqualToString:@"HEVC"]);
    assert(f.cam.decodeBackendValue == 2);
    assert([f.cam.decoderName isEqualToString:@"FFmpeg HEVC NEON"]);
    assert(f.cam.videoDecoderSoftware == YES && f.cam.videoDecoderHardwareAccelerated == NO);
    // StartPreview sent with H265_MAIN codec.
    BOOL sawPreview = NO;
    for (NSData *d in f.t.sent) {
        sent_msg_t sm;
        if (tv_parse_sent(d, &sm) && sm.isStartPreview) {
            sawPreview = YES;
            assert(sm.startCodec == CM_PB_CODEC_H265_MAIN);
        }
    }
    assert(sawPreview);

    // When H.264 is advertised, iOS prefers H.264 -> VideoToolbox hard decode.
    f.cam.supportedVideoCodecs = @[@(CMRemoteVideoCodecH265Main), @(CMRemoteVideoCodecH264)];
    [f.rc startPreviewWithFPS:30 audioChannels:2];
    FLUSH(f);
    assert(f.cam.activeVideoCodec == CMRemoteVideoCodecH264);
    assert([f.cam.videoCodecText isEqualToString:@"H.264"]);
    assert(f.cam.decodeBackendValue == 1);
    assert([f.cam.decoderName isEqualToString:@"VideoToolbox H.264"]);
    assert(f.cam.videoDecoderHardwareAccelerated == YES && f.cam.videoDecoderSoftware == NO);
    assert([f.cam.supportedVideoCodecNames isEqualToArray:(@[@"HEVC", @"H.264"])]);

    [f.rc stopPreview];
    FLUSH(f);
    assert(f.cam.activeVideoCodec == CMRemoteVideoCodecUnspecified);
    assert([f.cam.videoCodecText isEqualToString:@"--"]);
    assert(f.cam.decodeBackendValue == 0);
    assert([f.cam.decoderName isEqualToString:@""]);

    // P1-13 controller-level: zoom write wire msgId namespace is owned by CMRemoteController,
    // zero-id write response maps back to the zoom controller's msgId via fallback.
    // CameraState default has no lenses -> effective range 1.0..1.0; force a lens for range.
    CMCameraLens *wide = [[CMCameraLens alloc] init];
    wide.cameraId = @"Lens26mm"; wide.lensType = 2; wide.focalLengthMM = 26;
    wide.opticalZoomFactor = 1.0f; wide.zoomMin = 1.0f; wide.zoomMax = 10.0f;
    f.cam.availableLenses = @[wide];
    f.cam.activeCameraId = @"Lens26mm";
    f.cam.zoomFactor = 1.0f;
    clear_sent(&f);
    [f.rc jumpToGlobalZoom:1.5f];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    sent_msg_t zm = take_last_write(&f, NULL);
    assert(zm.propId == CM_PB_PROP_CAM_ZOOM);
    tv_assert_value_hex(f.t.sent.lastObject, zm.msgId, CM_PB_PROP_CAM_ZOOM, "0d0000c03f"); // 1.5f
    assert(f.rc.zoomController.hasInFlightZoomWrite == YES);
    // No immediate readback should have been sent on zoom write success.
    clear_sent(&f);
    INJECT(f, tv_make_write_response(1300, 0, 1, NO, 0, NULL)); // real firmware zero-id
    FLUSH(f);
    assert(f.rc.zoomController.hasInFlightZoomWrite == NO);
    assert(f.rc.zoomController.isSettling == YES);
    assert(count_reads_for_prop(&f, CM_PB_PROP_CAM_ZOOM) == 0); // rule 9: no immediate readback
    // Stale readback within settle ignored; camera readback 1.5 confirms.
    f.cam.zoomFactor = 1.1f;
    INJECT(f, tv_make_property_event(1301, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_ZOOM, "0dcdcccc3f")); // 1.6? 0x3fcccccd=1.6
    FLUSH(f);
    assert(f.rc.zoomController.isSettling == YES);
    INJECT(f, tv_make_property_event(1302, 0, CM_PB_SUB_PROPERTY_CHANGED_EVENT, CM_PB_PROP_CAM_ZOOM, "0d0000c03f")); // 1.5
    FLUSH(f);
    assert(f.rc.zoomController.isSettling == NO);
    assert(fabsf(f.rc.zoomController.userTargetGlobalZoom - 1.5f) < 1e-4f);

    printf("[PASS] test_p2_1_decode_telemetry_and_zoom_wire_msgid\n");
}

static void test_concurrent_param_and_zoom_deferral(void) {
    rc_fixture_t f = make_rc_fixture();
    f.cam.isoMin = 50; f.cam.isoMax = 3200;
    CMCameraLens *wide = [[CMCameraLens alloc] init];
    wide.cameraId = @"Lens26mm"; wide.lensType = 2; wide.focalLengthMM = 26;
    wide.opticalZoomFactor = 1.0f; wide.zoomMin = 1.0f; wide.zoomMax = 10.0f;
    f.cam.availableLenses = @[wide];
    f.cam.activeCameraId = @"Lens26mm";
    f.cam.zoomFactor = 1.0f;

    clear_sent(&f);
    [f.rc setISO:400 isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    (void)take_last_write(&f, NULL);
    // Zoom write while ISO is in flight is deferred, not sent concurrently (keeps zero-id unambiguous).
    [f.rc jumpToGlobalZoom:1.5f];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    assert(f.rc.zoomController.hasInFlightZoomWrite == YES);
    // Zero-id response unambiguously matches ISO; then deferred zoom write is flushed.
    INJECT(f, tv_make_write_response(1400, 0, 1, NO, 0, NULL));
    FLUSH(f);
    usleep(40 * 1000);
    FLUSH(f);
    assert(count_writes(&f) >= 2);
    BOOL sawZoom = NO;
    for (NSData *d in f.t.sent) {
        sent_msg_t sm;
        if (tv_parse_sent(d, &sm) && sm.isWrite && sm.propId == CM_PB_PROP_CAM_ZOOM) sawZoom = YES;
    }
    assert(sawZoom);
    // Zero-id response now unambiguously matches the zoom write.
    INJECT(f, tv_make_write_response(1401, 0, 1, NO, 0, NULL));
    FLUSH(f);
    assert(f.rc.zoomController.hasInFlightZoomWrite == NO);
    assert(f.rc.zoomController.isSettling == YES);
    printf("[PASS] test_concurrent_param_and_zoom_deferral\n");
}

static void test_send_failure_keeps_pending(rc_fixture_t *unused) {
    (void)unused;
    rc_fixture_t f = make_rc_fixture();
    f.cam.isoMin = 50; f.cam.isoMax = 3200;
    f.t.sendResult = NO; // transport send exception/failure
    clear_sent(&f);
    [f.rc setISO:400 isAuto:NO final:YES];
    FLUSH_PUMP(f);
    assert(f.del.infos.count == 1);
    assert(f.del.infos[0].errorCode == CMWriteErrorCodeSendFailed);
    assert(f.del.infos[0].statusCode == -1);
    assert(f.del.infos[0].targetValue.unsignedIntValue == 400);
    // Pending target not lost: once transport recovers, next commit/update sends.
    f.t.sendResult = YES;
    clear_sent(&f);
    [f.rc setISO:400 isAuto:NO final:YES];
    FLUSH(f);
    assert(count_writes(&f) == 1);
    printf("[PASS] test_send_failure_keeps_pending\n");
}

static void test_handoff(void) {
    rc_fixture_t f = make_rc_fixture();
    HandoffSocket *ws = [HandoffSocket new];
    f.cam.deviceName = @"Xiaomi M2101K9G";
    [f.rc setValue:ws forKey:@"ws"];
    CLEAR_SENT(f);
    [f.rc disconnectCleanly:YES];
    FLUSH(f);
    assert(f.t.sent.count == 1 && ws.byes == 0 && !ws.closed);
    [f.rc disconnectCleanly:YES]; // A second request must not tear down the old transport early.
    [f.rc webrtcTransportDidOpenDataChannel:f.t]; // Late callback must not resurrect it.
    FLUSH(f);
    assert(f.t.sent.count == 1 && f.t.pcCloses == 0);
    [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:3.6]];
    FLUSH(f);
    assert(ws.byes == 1 && ws.closed && f.t.dcCloses == 1 && f.t.pcCloses == 1);
    assert(f.rc.sessionState == CMSessionStateDisconnected);
    printf("[PASS] test_handoff\n");
}

int main(void) {
    @autoreleasepool {
        test_handoff();
        test_iso_coalesce_throttle_final_and_zero_id_ack();
        test_range_validation_and_failure_info();
        test_status3_readonly_and_settle_filter();
        test_focus_missing_ack();
        test_ttl_timeout_and_read_only_session_state();
        test_shutter_angle_write_fallback_and_validation();
        test_extended_properties_p2_4();
        test_p2_1_decode_telemetry_and_zoom_wire_msgid();
        test_concurrent_param_and_zoom_deferral();
        test_send_failure_keeps_pending(NULL);
    }
    printf("=== ALL REMOTE CONTROLLER TESTS PASSED ===\n");
    return 0;
}
