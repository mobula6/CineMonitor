/*
 * test_zoom_controller.c - Host tests for CMZoomController (P1-13) + CMCameraState helpers (P1-7/P2-1/P2-4)
 *
 * Objective-C test source with .c extension per contract tool list. Build & run on macOS:
 *   clang -x objective-c -fobjc-arc -fblocks -O1 -g -Wall -Wextra -Werror \
 *     -Wno-unused-parameter -Wno-nullability-completeness \
 *     -I CineMonitor/Protocol -c tools/test_zoom_controller.c -o /tmp/test_zoom_controller.o
 *   clang -x objective-c -fobjc-arc -fblocks -O1 -g -Wall -Wextra -Werror \
 *     -Wno-unused-parameter -Wno-nullability-completeness \
 *     -I CineMonitor/Protocol -c CineMonitor/Protocol/CMZoomController.m -o /tmp/CMZoomController.o
 *   clang -x objective-c -fobjc-arc -fblocks -O1 -g -Wall -Wextra -Werror \
 *     -Wno-unused-parameter -Wno-nullability-completeness \
 *     -I CineMonitor/Protocol -c CineMonitor/Protocol/CMCameraState.m -o /tmp/CMCameraState.o
 *   clang -std=c99 -O1 -g -Wall -Wextra -Werror -I CineMonitor/Protocol \
 *     -c CineMonitor/Protocol/CMProtobufCodec.c -o /tmp/CMProtobufCodec.o
 *   clang /tmp/test_zoom_controller.o /tmp/CMZoomController.o /tmp/CMCameraState.o \
 *     /tmp/CMProtobufCodec.o -framework Foundation -framework QuartzCore -o /tmp/test_zoom_controller
 *   /tmp/test_zoom_controller
 */

#import <Foundation/Foundation.h>
#import <QuartzCore/QuartzCore.h>
#import "CMZoomController.h"
#import "CMCameraState.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <unistd.h>

@interface MockZoomTransport : NSObject <CMZoomControllerTransport>
@property (nonatomic, assign) BOOL connected;
@property (nonatomic, assign) BOOL sendResult;
@property (nonatomic, assign) int sendCount;
@property (nonatomic, assign) float lastZoom;
@property (nonatomic, assign) uint64_t lastMsgId;
@property (nonatomic, assign) uint64_t lastSentMsgId;
@property (nonatomic, assign) int selectCamCount;
@property (nonatomic, copy) NSString *lastSelectCamId;
@property (nonatomic, assign) int readCount;
@property (nonatomic, assign) BOOL lastReadFull;
@property (nonatomic, assign) int abandonCount;
@property (nonatomic, copy) NSMutableArray<NSNumber *> *zoomLog;
@end

@implementation MockZoomTransport
- (instancetype)init {
    self = [super init];
    if (self) {
        _connected = YES;
        _sendResult = YES;
        _zoomLog = [NSMutableArray array];
    }
    return self;
}
- (BOOL)zoomControllerIsConnected:(CMZoomController *)controller {
    return self.connected;
}
- (void)zoomController:(CMZoomController *)controller sendSelectCameraId:(NSString *)cameraId isAuto:(BOOL)isAuto {
    self.selectCamCount++;
    self.lastSelectCamId = cameraId;
}
- (BOOL)zoomController:(CMZoomController *)controller sendZoomFactor:(float)globalZoom messageId:(uint64_t)msgId {
    if (!self.connected || !self.sendResult) return NO;
    self.sendCount++;
    self.lastZoom = globalZoom;
    self.lastMsgId = msgId;
    self.lastSentMsgId = msgId;
    [self.zoomLog addObject:@(globalZoom)];
    return YES;
}
- (void)zoomController:(CMZoomController *)controller readLightweightZoomState:(BOOL)includeFullCapabilities {
    self.readCount++;
    self.lastReadFull = includeFullCapabilities;
}
- (void)zoomController:(CMZoomController *)controller zoomWriteAbandonedWithMessageId:(uint64_t)msgId {
    self.abandonCount++;
}
@end

@interface MockZoomDelegate : NSObject <CMZoomControllerDelegate>
@property (nonatomic, assign) int notifyCount;
@end

@implementation MockZoomDelegate
- (void)zoomControllerDidUpdateState:(CMZoomController *)controller {
    self.notifyCount++;
}
@end

static void flush_queue(dispatch_queue_t q) {
    dispatch_sync(q, ^{});
}
static void wait_ms(dispatch_queue_t q, int ms) {
    usleep((useconds_t)ms * 1000);
    flush_queue(q);
}
static void pump_main(double seconds) {
    [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:seconds]];
}

static CMCameraLens *makeLens(NSString *cid, int32_t type, uint32_t focal, float optical, float zmin, float zmax) {
    CMCameraLens *l = [[CMCameraLens alloc] init];
    l.cameraId = cid;
    l.lensType = type;
    l.focalLengthMM = focal;
    l.opticalZoomFactor = optical;
    l.maxAperture = 1.8f;
    l.zoomMin = zmin;
    l.zoomMax = zmax;
    return l;
}

static CMCameraState *makeCameraState(void) {
    CMCameraState *cam = [[CMCameraState alloc] init];
    CMCameraLens *ultra = makeLens(@"Lens13mm", 1, 13, 0.5f, 0.5f, 2.0f);
    CMCameraLens *wide = makeLens(@"Lens26mm", 2, 26, 1.0f, 1.0f, 10.0f);
    CMCameraLens *tele = makeLens(@"Lens52mm", 3, 52, 2.0f, 2.0f, 10.0f);
    cam.availableLenses = @[ultra, wide, tele];
    cam.activeCameraId = @"Lens26mm";
    cam.zoomFactor = 1.0f;
    return cam;
}

typedef struct {
    CMCameraState *cam;
    MockZoomTransport *transport;
    MockZoomDelegate *del;
    CMZoomController *zc;
    dispatch_queue_t queue;
} zoom_fixture_t;

static zoom_fixture_t make_fixture_with_cam(CMCameraState *cam) {
    zoom_fixture_t f;
    f.cam = cam;
    f.transport = [[MockZoomTransport alloc] init];
    f.del = [[MockZoomDelegate alloc] init];
    f.queue = dispatch_queue_create("test.cinemonitor.zoom.state", DISPATCH_QUEUE_SERIAL);
    f.zc = [[CMZoomController alloc] initWithCameraState:f.cam stateQueue:f.queue];
    f.zc.transport = f.transport;
    f.zc.delegate = f.del;
    return f;
}

static zoom_fixture_t make_fixture(void) {
    return make_fixture_with_cam(makeCameraState());
}

static void test_interaction_update_end_settle(void) {
    zoom_fixture_t f = make_fixture();
    CMCameraState *cam = f.cam;
    MockZoomTransport *t = f.transport;
    CMZoomController *zc = f.zc;

    [zc beginZoomInteraction];
    flush_queue(f.queue);
    assert(zc.isInteracting == YES);
    assert(fabsf(zc.userTargetGlobalZoom - 1.0f) < 1e-4f);

    // First update sends immediately (throttle elapsed since init).
    [zc updateTargetGlobalZoom:1.2f];
    flush_queue(f.queue);
    assert(t.sendCount == 1);
    assert(fabsf(t.lastZoom - 1.2f) < 1e-4f);
    assert(zc.hasInFlightZoomWrite == YES);
    assert(zc.machineState == CMZoomMachineStateSendingZoom);
    assert(zc.hasPendingTarget == NO);
    uint64_t firstMsgId = t.lastSentMsgId;

    // Updates while in-flight only update latest pending (no new send).
    [zc updateTargetGlobalZoom:1.3f];
    [zc updateTargetGlobalZoom:1.35f];
    flush_queue(f.queue);
    assert(t.sendCount == 1);
    assert(zc.hasPendingTarget == YES);
    assert(fabsf(zc.pendingTargetGlobalZoom - 1.35f) < 1e-4f);
    assert(zc.isTargetAuthoritative == YES);

    // Finger lift with final target while in-flight: pending final waits for ACK.
    [zc endZoomInteractionWithFinalGlobalZoom:1.4f];
    flush_queue(f.queue);
    assert(zc.isInteracting == NO);
    assert(zc.hasPendingTarget == YES);
    assert(fabsf(zc.pendingTargetGlobalZoom - 1.4f) < 1e-4f);
    assert(t.sendCount == 1);

    // Stale ACK with wrong msgId is ignored.
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:firstMsgId + 77 success:YES];
    });
    flush_queue(f.queue);
    assert(zc.hasInFlightZoomWrite == YES);
    assert(t.sendCount == 1);

    // Matching ACK -> final pending is sent immediately.
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:firstMsgId success:YES];
    });
    flush_queue(f.queue);
    assert(zc.hasInFlightZoomWrite == YES);
    assert(t.sendCount == 2);
    assert(fabsf(t.lastZoom - 1.4f) < 1e-4f);
    uint64_t finalMsgId = t.lastSentMsgId;
    assert(zc.isSettling == NO); // still awaiting final write ACK

    // Old CAM_ZOOM readback while final write in flight must not overwrite target.
    cam.zoomFactor = 1.2f;
    dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
    flush_queue(f.queue);
    assert(fabsf(zc.userTargetGlobalZoom - 1.4f) < 1e-4f);
    assert(zc.isSettling == NO);

    // Final ACK success -> enter settle (600ms deadline).
    NSTimeInterval beforeAck = CACurrentMediaTime();
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:finalMsgId success:YES];
    });
    flush_queue(f.queue);
    assert(zc.hasInFlightZoomWrite == NO);
    assert(zc.isSettling == YES);
    assert(zc.isTargetAuthoritative == YES);
    assert(zc.settlementDeadline >= beforeAck + 0.5);
    assert(zc.settlementDeadline <= CACurrentMediaTime() + 0.65);

    // Stale readback inside settle window (diff > 0.03) must not overwrite target.
    cam.zoomFactor = 1.2f;
    dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
    flush_queue(f.queue);
    assert(zc.isSettling == YES);
    assert(fabsf(zc.userTargetGlobalZoom - 1.4f) < 1e-4f);

    // Old read response with mismatched msgId is discarded.
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:firstMsgId success:YES];
    });
    flush_queue(f.queue);
    assert(zc.isSettling == YES);

    // Camera readback within 0.03 confirms settle and cancels timer.
    cam.zoomFactor = 1.42f;
    dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
    flush_queue(f.queue);
    assert(zc.isSettling == NO);
    assert(fabsf(zc.userTargetGlobalZoom - 1.4f) < 1e-4f);
    assert(fabs(zc.settlementDeadline) < 1e-9);

    // After settle timeout (no readback), userTarget adopts cameraActual.
    [zc jumpToGlobalZoom:1.5f];
    flush_queue(f.queue);
    assert(t.sendCount == 3);
    uint64_t jumpMsgId = t.lastSentMsgId;
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:jumpMsgId success:YES];
    });
    flush_queue(f.queue);
    assert(zc.isSettling == YES);
    cam.zoomFactor = 1.48f; // camera actual, no readback event delivered
    wait_ms(f.queue, 650);
    assert(zc.isSettling == NO);
    assert(fabsf(zc.userTargetGlobalZoom - 1.48f) < 1e-4f);
    assert(fabs(zc.settlementDeadline) < 1e-9);

    printf("[PASS] test_interaction_update_end_settle\n");
}

// A drag reversal before the next write deadline must not leave a stale
// timer that overrides the final value after acknowledgement.
static void test_reversal_commit_cancels_pending_tick(void) {
    zoom_fixture_t f = make_fixture();
    CMZoomController *zc = f.zc;
    MockZoomTransport *t = f.transport;
    [zc beginZoomInteraction];
    [zc updateTargetGlobalZoom:1.18f];
    flush_queue(f.queue);
    dispatch_sync(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:t.lastSentMsgId success:YES];
    });
    for (int i=0; i<48; i++) {
        [zc updateTargetGlobalZoom:1.2f+.01f*(24-abs(i-24))];
    }
    [zc endZoomInteractionWithFinalGlobalZoom:1.12f];
    flush_queue(f.queue);
    // An intermediate write may already be in flight on a slow test host.
    for (int i=0; i<2; i++) {
        dispatch_sync(f.queue, ^{
            if (zc.hasInFlightZoomWrite)
                [zc zoomController:zc zoomWriteCompletedWithMessageId:t.lastSentMsgId success:YES];
        });
    }
    int sent = t.sendCount;
    wait_ms(f.queue, 90);
    assert(sent >= 2 && t.sendCount == sent);
    assert(!zc.hasPendingTarget && !zc.isInteracting && !zc.hasInFlightZoomWrite);
    assert(fabsf(t.lastZoom - 1.12f) < .0001f);
    printf("[PASS] test_reversal_commit_cancels_pending_tick\n");
}

static void test_throttle_pending_latest_wins(void) {
    zoom_fixture_t f = make_fixture();
    MockZoomTransport *t = f.transport;
    CMZoomController *zc = f.zc;

    [zc beginZoomInteraction];
    [zc updateTargetGlobalZoom:1.1f];
    flush_queue(f.queue);
    assert(t.sendCount == 1);
    uint64_t mid = t.lastSentMsgId;
    // ACK immediately (within one throttle interval) then update again: must throttle with pending kept.
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:mid success:YES];
    });
    flush_queue(f.queue);
    assert(zc.isSettling == YES); // no pending at ACK -> settle
    [zc updateTargetGlobalZoom:1.25f];
    flush_queue(f.queue);
    // New interaction target during settle: pending may be throttled (no immediate send) or sent.
    // Either way within ~45ms the latest target must be sent.
    if (t.sendCount == 1) {
        assert(zc.hasPendingTarget == YES);
        assert(fabsf(zc.pendingTargetGlobalZoom - 1.25f) < 1e-4f);
    }
    wait_ms(f.queue, 60);
    assert(t.sendCount >= 2);
    assert(fabsf(t.lastZoom - 1.25f) < 1e-4f);
    // Rapid burst while in-flight keeps latest pending and doesn't send more.
    int before = t.sendCount;
    for (int i = 0; i < 30; i++) {
        [zc updateTargetGlobalZoom:1.25f + 0.005f * (float)(i + 1)];
    }
    flush_queue(f.queue);
    assert(t.sendCount == before);
    assert(zc.hasPendingTarget == YES);
    assert(fabsf(zc.pendingTargetGlobalZoom - 1.40f) < 1e-4f);
    // Finger lift final sends latest immediately after ACK.
    [zc endZoomInteractionWithFinalGlobalZoom:1.42f];
    flush_queue(f.queue);
    uint64_t inFlight = t.lastSentMsgId;
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:inFlight success:YES];
    });
    flush_queue(f.queue);
    assert(t.sendCount == before + 1);
    assert(fabsf(t.lastZoom - 1.42f) < 1e-4f);

    printf("[PASS] test_throttle_pending_latest_wins\n");
}

static void test_send_failure_and_disconnected(void) {
    {
        zoom_fixture_t f = make_fixture();
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        t.sendResult = NO; // transport returns NO (send failure)
        [zc jumpToGlobalZoom:1.3f];
        flush_queue(f.queue);
        assert(t.sendCount == 0);
        assert(zc.hasInFlightZoomWrite == NO);
        assert(zc.machineState == CMZoomMachineStateIdle);
        assert(zc.hasPendingTarget == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 1.0f) < 1e-4f); // rolled back to cameraActual
        assert(t.readCount >= 1);
    }
    {
        zoom_fixture_t f = make_fixture();
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        f.cam.zoomFactor = 1.2f;
        [zc beginZoomInteraction];
        flush_queue(f.queue);
        t.connected = NO; // DC closed mid-interaction
        [zc updateTargetGlobalZoom:1.5f];
        flush_queue(f.queue);
        assert(t.sendCount == 0);
        assert(zc.machineState == CMZoomMachineStateIdle); // never enters SendingZoom
        assert(zc.hasPendingTarget == YES); // interacting: pending target kept
        assert(t.readCount >= 1);
        [zc endZoomInteractionWithFinalGlobalZoom:1.5f];
        flush_queue(f.queue);
        assert(t.sendCount == 0);
        assert(zc.machineState == CMZoomMachineStateIdle);
        assert(zc.hasPendingTarget == NO); // non-interacting: rolled back to cameraActual
        assert(fabsf(zc.userTargetGlobalZoom - 1.2f) < 1e-4f);
        assert(t.readCount >= 2);
    }
    printf("[PASS] test_send_failure_and_disconnected\n");
}

static void test_lens_switch_finish_no_optimistic_update(void) {
    zoom_fixture_t f = make_fixture();
    CMCameraState *cam = f.cam;
    MockZoomTransport *t = f.transport;
    CMZoomController *zc = f.zc;

    [zc selectPhysicalLensCameraId:@"Lens52mm" lockLens:NO];
    flush_queue(f.queue);
    assert(t.selectCamCount == 1);
    assert(zc.machineState == CMZoomMachineStateSwitchingLens);
    assert(zc.hasPendingTarget == YES);
    assert(zc.isTargetAuthoritative == YES);
    assert(fabsf(cam.zoomFactor - 1.0f) < 1e-4f); // no optimistic zoom write

    // ACTIVE_CAM ACK success -> optimistic activeCameraId, finish after 160ms.
    dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
    flush_queue(f.queue);
    assert([cam.activeCameraId isEqualToString:@"Lens52mm"]);
    wait_ms(f.queue, 220);
    // Rule 8: no optimistic cameraState.zoomFactor=optBase; enters settle for optBase.
    assert(zc.machineState == CMZoomMachineStateIdle);
    assert(zc.hasPendingTarget == NO);
    assert(zc.isSettling == YES);
    assert(zc.isTargetAuthoritative == YES);
    assert(t.sendCount == 0); // target == optical base -> no CAM_ZOOM write
    assert(fabsf(cam.zoomFactor - 1.0f) < 1e-4f); // still old value until camera readback

    // Stale old-lens readback must not overwrite target while settling.
    dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
    flush_queue(f.queue);
    assert(zc.isSettling == YES);
    assert(fabsf(zc.userTargetGlobalZoom - 2.0f) < 1e-4f);

    // Camera readback 2.0 confirms settle.
    cam.zoomFactor = 2.0f;
    dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
    flush_queue(f.queue);
    assert(zc.isSettling == NO);
    assert(fabsf(zc.userTargetGlobalZoom - 2.0f) < 1e-4f);

    printf("[PASS] test_lens_switch_finish_no_optimistic_update\n");
}

static void test_lens_switch_pending_non_base_sends_zoom(void) {
    zoom_fixture_t f = make_fixture();
    MockZoomTransport *t = f.transport;
    CMZoomController *zc = f.zc;

    [zc selectPhysicalLensCameraId:@"Lens52mm" lockLens:NO];
    flush_queue(f.queue);
    // User drags to 3.0 during lens switch: pending kept, no CAM_ZOOM sent while switching.
    [zc updateTargetGlobalZoom:3.0f];
    flush_queue(f.queue);
    assert(t.sendCount == 0);
    assert(zc.hasPendingTarget == YES);
    assert(fabsf(zc.pendingTargetGlobalZoom - 3.0f) < 1e-4f);

    dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
    wait_ms(f.queue, 300); // lens settle (160ms) done, but post-switch CAM_ZOOM hold still active
    assert(zc.machineState == CMZoomMachineStateIdle);
    assert(zc.hasPendingTarget == YES);
    assert(t.sendCount == 0);
    wait_ms(f.queue, 420); // 160 + 500ms hold elapsed -> send
    assert(t.sendCount == 1);
    assert(fabsf(t.lastZoom - 3.0f) < 1e-4f);
    assert(zc.hasPendingTarget == NO);
    assert(zc.hasInFlightZoomWrite == YES);
    assert(zc.machineState == CMZoomMachineStateSendingZoom);
    assert(zc.isTargetAuthoritative == YES);

    printf("[PASS] test_lens_switch_pending_non_base_sends_zoom\n");
}

static void test_post_switch_ack_but_unapplied_zoom_retries(void) {
    // Camera ACKs CAM_ZOOM right after a lens switch but its readback stays at the optical base
    // (observed on Xiaomi BUG-6). Controller must retry the same target, not snap back to base.
    {
        zoom_fixture_t f = make_fixture();
        CMCameraState *cam = f.cam;
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        [zc selectPhysicalLensCameraId:@"Lens52mm" lockLens:NO];
        flush_queue(f.queue);
        [zc updateTargetGlobalZoom:5.0f];
        flush_queue(f.queue);
        dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
        wait_ms(f.queue, 720);
        assert(t.sendCount == 1);
        assert(fabsf(t.lastZoom - 5.0f) < 1e-4f);
        uint64_t mid1 = t.lastSentMsgId;
        dispatch_async(f.queue, ^{
            [zc zoomController:zc zoomWriteCompletedWithMessageId:mid1 success:YES];
        });
        flush_queue(f.queue);
        assert(zc.isSettling == YES);
        cam.zoomFactor = 1.0f; // camera did not apply; readback stays stale/base
        wait_ms(f.queue, 680); // settle timeout -> automatic retry, target kept
        assert(t.sendCount == 2);
        assert(fabsf(t.lastZoom - 5.0f) < 1e-4f);
        assert(zc.hasInFlightZoomWrite == YES);
        assert(zc.isTargetAuthoritative == YES);
        assert(fabsf(zc.userTargetGlobalZoom - 5.0f) < 1e-4f);
        uint64_t mid2 = t.lastSentMsgId;
        dispatch_async(f.queue, ^{
            [zc zoomController:zc zoomWriteCompletedWithMessageId:mid2 success:YES];
        });
        flush_queue(f.queue);
        assert(zc.isSettling == YES);
        cam.zoomFactor = 5.0f; // second write applied
        dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
        flush_queue(f.queue);
        assert(zc.isSettling == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 5.0f) < 1e-4f);
        assert(t.sendCount == 2);
    }
    // Retries are bounded: after 2 mismatched retries the controller falls back to camera actual.
    {
        zoom_fixture_t f = make_fixture();
        CMCameraState *cam = f.cam;
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        [zc selectPhysicalLensCameraId:@"Lens52mm" lockLens:NO];
        flush_queue(f.queue);
        [zc updateTargetGlobalZoom:5.0f];
        flush_queue(f.queue);
        dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
        wait_ms(f.queue, 720);
        assert(t.sendCount == 1);
        cam.zoomFactor = 1.0f;
        for (int i = 0; i < 3; i++) {
            uint64_t mid = t.lastSentMsgId;
            dispatch_async(f.queue, ^{
                [zc zoomController:zc zoomWriteCompletedWithMessageId:mid success:YES];
            });
            wait_ms(f.queue, 680);
        }
        assert(t.sendCount == 3); // initial + 2 retries, no more
        assert(zc.isSettling == NO);
        assert(zc.hasPendingTarget == NO);
        assert(zc.hasInFlightZoomWrite == NO);
        assert(fabsf(zc.userTargetGlobalZoom - zc.cameraActualGlobalZoom) < 1e-4f);
    }
    printf("[PASS] test_post_switch_ack_but_unapplied_zoom_retries\n");
}

static void test_write_failure_retry_rollback_timeout(void) {
    // 1. Normal failure -> immediate rollback + readback.
    {
        zoom_fixture_t f = make_fixture();
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        [zc jumpToGlobalZoom:1.2f];
        flush_queue(f.queue);
        assert(t.sendCount == 1);
        uint64_t mid = t.lastSentMsgId;
        dispatch_async(f.queue, ^{
            [zc zoomController:zc zoomWriteCompletedWithMessageId:mid success:NO];
        });
        flush_queue(f.queue);
        assert(zc.machineState == CMZoomMachineStateIdle);
        assert(zc.hasPendingTarget == NO);
        assert(zc.isSettling == NO);
        assert(zc.hasInFlightZoomWrite == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 1.0f) < 1e-4f);
        assert(t.readCount >= 1);
    }
    // 2. Post-switch silent retry once, then rollback on second failure.
    {
        zoom_fixture_t f = make_fixture();
        CMCameraState *cam = f.cam;
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        cam.activeCameraId = @"Lens26mm";
        [zc selectPhysicalLensCameraId:@"Lens52mm" lockLens:NO];
        flush_queue(f.queue);
        [zc updateTargetGlobalZoom:2.5f];
        flush_queue(f.queue);
        dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
        wait_ms(f.queue, 720); // 160ms lens settle + 500ms post-switch hold + margin
        assert(t.sendCount == 1);
        assert(fabsf(t.lastZoom - 2.5f) < 1e-4f);
        uint64_t mid1 = t.lastSentMsgId;
        __block BOOL retried = NO;
        dispatch_async(f.queue, ^{
            retried = [zc zoomController:zc zoomWriteCompletedWithMessageId:mid1 success:NO];
        });
        flush_queue(f.queue);
        assert(retried == YES); // suppressed toast, silent retry scheduled
        wait_ms(f.queue, 160);
        assert(t.sendCount == 2);
        assert(fabsf(t.lastZoom - 2.5f) < 1e-4f);
        uint64_t mid2 = t.lastSentMsgId;
        __block BOOL retried2 = YES;
        dispatch_async(f.queue, ^{
            retried2 = [zc zoomController:zc zoomWriteCompletedWithMessageId:mid2 success:NO];
        });
        flush_queue(f.queue);
        assert(retried2 == NO);
        assert(zc.machineState == CMZoomMachineStateIdle);
        assert(zc.hasPendingTarget == NO);
        assert(zc.isSettling == NO);
        assert(fabsf(zc.userTargetGlobalZoom - cam.zoomFactor) < 1e-4f);
    }
    // 3. 500ms write timeout -> rollback + readback + abandon notification.
    {
        zoom_fixture_t f = make_fixture();
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        [zc jumpToGlobalZoom:1.3f];
        flush_queue(f.queue);
        assert(t.sendCount == 1);
        assert(zc.hasInFlightZoomWrite == YES);
        wait_ms(f.queue, 560);
        assert(zc.hasInFlightZoomWrite == NO);
        assert(zc.machineState == CMZoomMachineStateIdle);
        assert(zc.hasPendingTarget == NO);
        assert(zc.isSettling == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 1.0f) < 1e-4f);
        assert(t.readCount >= 1);
        assert(t.abandonCount >= 1);
    }
    printf("[PASS] test_write_failure_retry_rollback_timeout\n");
}

static void test_settle_timer_notifies_once_without_readback(void) {
    zoom_fixture_t f = make_fixture();
    CMCameraState *cam = f.cam;
    MockZoomTransport *t = f.transport;
    CMZoomController *zc = f.zc;
    [zc jumpToGlobalZoom:1.3f];
    flush_queue(f.queue);
    assert(t.sendCount == 1);
    uint64_t mid = t.lastSentMsgId;
    dispatch_async(f.queue, ^{
        [zc zoomController:zc zoomWriteCompletedWithMessageId:mid success:YES];
    });
    flush_queue(f.queue);
    assert(zc.isSettling == YES);
    pump_main(0.08);
    f.del.notifyCount = 0;
    cam.zoomFactor = 1.27f; // camera actual, no CAM_ZOOM readback event delivered
    wait_ms(f.queue, 650);
    assert(zc.isSettling == YES || zc.isSettling == NO);
    assert(zc.isSettling == NO);
    assert(fabsf(zc.userTargetGlobalZoom - 1.27f) < 1e-4f);
    pump_main(0.08);
    assert(f.del.notifyCount == 1);
    printf("[PASS] test_settle_timer_notifies_once_without_readback\n");
}

static void test_down_up_no_move_commits_once(void) {
    zoom_fixture_t f = make_fixture();
    MockZoomTransport *t = f.transport;
    CMZoomController *zc = f.zc;
    [zc beginZoomInteraction];
    flush_queue(f.queue);
    assert(zc.isInteracting == YES);
    [zc endZoomInteractionWithFinalGlobalZoom:1.0f];
    flush_queue(f.queue);
    assert(zc.isInteracting == NO);
    assert(t.sendCount == 1); // final CAM_ZOOM sent even with no movement
    assert(fabsf(t.lastZoom - 1.0f) < 1e-4f);
    assert(zc.isTargetAuthoritative == YES);
    printf("[PASS] test_down_up_no_move_commits_once\n");
}

static void test_camera_state_helpers(void) {
    CMCameraState *cam = [[CMCameraState alloc] init];
    // Ranges not reported yet -> not ready (no hard-coded fallback).
    assert(cam.hasIsoRange == NO);
    assert(cam.hasWBRange == NO);
    assert(cam.hasTintRange == NO);
    assert(cam.hasEVRange == NO);
    assert(cam.hasFocusRange == NO);
    assert(cam.isoMin == 0 && cam.isoMax == 0);
    assert(cam.wbMin == 0 && cam.wbMax == 0);
    assert(cam.tintMin == 0 && cam.tintMax == 0);

    // P2-1 telemetry helpers
    assert([cam.videoCodecText isEqualToString:@"--"]);
    assert(cam.decodeBackendValue == 0);
    assert([cam.decoderName isEqualToString:@""]);
    assert(cam.videoDecoderSoftware == NO);
    assert(cam.videoDecoderHardwareAccelerated == NO);
    cam.supportedVideoCodecs = @[@(CMRemoteVideoCodecH265Main), @(CMRemoteVideoCodecH264)];
    assert(cam.supportedVideoCodecNames.count == 2);
    assert([cam.supportedVideoCodecNames[0] isEqualToString:@"HEVC"]);
    assert([cam.supportedVideoCodecNames[1] isEqualToString:@"H.264"]);
    cam.activeVideoCodec = CMRemoteVideoCodecH265Main;
    assert([cam.videoCodecText isEqualToString:@"HEVC"]);
    assert(cam.decodeBackendValue == 2);
    assert([cam.decoderName isEqualToString:@"FFmpeg HEVC NEON"]);
    assert(cam.videoDecoderSoftware == YES);
    assert(cam.videoDecoderHardwareAccelerated == NO);
    cam.activeVideoCodec = CMRemoteVideoCodecH264;
    assert([cam.videoCodecText isEqualToString:@"H.264"]);
    assert(cam.decodeBackendValue == 1);
    assert([cam.decoderName isEqualToString:@"VideoToolbox H.264"]);
    assert(cam.videoDecoderHardwareAccelerated == YES);
    cam.activeVideoCodec = CMRemoteVideoCodecH265Main10;
    assert([cam.videoCodecText isEqualToString:@"HEVC 10bit"]);
    assert(cam.decodeBackendValue == 2);

    // Shutter math (P1-7)
    cam.fpsNum = 24; cam.fpsDen = 1;
    cam.shutterMinDen = 24; cam.shutterMaxDen = 8000;
    assert([cam shutterSpeedDenominatorForAngle:180.0f] == 48);
    assert([cam shutterSpeedDenominatorForAngle:90.0f] == 96);
    assert([cam shutterSpeedDenominatorForAngle:360.0f] == 24);
    assert([cam shutterSpeedDenominatorForAngle:11.25f] == 768);
    assert([cam shutterSpeedDenominatorForAngle:720.0f] == 24); // clamp to 360°
    assert([cam shutterSpeedDenominatorForAngle:1.0f] == 8000);  // clamp to min den 24? see formula
    float ang = [cam shutterAngleForSpeedDenominator:48];
    assert(fabsf(ang - 180.0f) < 0.05f);
    cam.fpsNum = 30000; cam.fpsDen = 1001; // 29.97
    uint32_t den2997 = [cam shutterSpeedDenominatorForAngle:180.0f];
    assert(den2997 == 60); // round(360*29.97/180)=60
    float back = [cam shutterAngleForSpeedDenominator:den2997];
    assert(fabsf(back - 180.0f) < 0.6f);

    // Full P1-7 matrix: fps x angle -> den in range, inverse conversion error bounded.
    const double fpsList[] = {24000.0 / 1001.0, 24.0, 25.0, 30000.0 / 1001.0, 30.0, 50.0, 60000.0 / 1001.0, 60.0};
    const double angleList[] = {11.25, 45.0, 90.0, 144.0, 172.8, 180.0, 270.0, 360.0};
    for (size_t fi = 0; fi < sizeof(fpsList) / sizeof(fpsList[0]); fi++) {
        cam.fpsNum = (uint32_t)llround(fpsList[fi] * 1000.0);
        cam.fpsDen = 1000;
        cam.shutterMinDen = 24;
        cam.shutterMaxDen = 8000;
        for (size_t ai = 0; ai < sizeof(angleList) / sizeof(angleList[0]); ai++) {
            uint32_t den = [cam shutterSpeedDenominatorForAngle:(float)angleList[ai]];
            assert(den >= 24 && den <= 8000);
            float inv = [cam shutterAngleForSpeedDenominator:den];
            assert(fabs((double)inv - angleList[ai]) < 3.0); // den rounding at low den values
        }
    }
    // Clamp to camera-reported shutter range.
    cam.fpsNum = 24; cam.fpsDen = 1;
    cam.shutterMinDen = 48; cam.shutterMaxDen = 1000;
    assert([cam shutterSpeedDenominatorForAngle:360.0f] == 48);
    assert([cam shutterSpeedDenominatorForAngle:11.25f] == 768);

    printf("[PASS] test_camera_state_helpers\n");
}

// Xiaomi Blackmagic Camera (M2101K9G / 3.3.2.0001) metadata (phase0 probe 43_bmd_probe_v3.json):
// every physical lens reports zoom_min=1.0, zoom_max=10.0 (LOCAL to that lens) while
// optical_zoom_factor is 0.6 (Lens15mm) / 1.0 (Lens25mm) / 2.0 (Lens49mm);
// LensAuto reports global 0.6..10.0. BUG-6 regression coverage.
static CMCameraState *makeXiaomiLocalZoomCameraState(void) {
    CMCameraState *cam = [[CMCameraState alloc] init];
    CMCameraLens *uw = makeLens(@"Lens15mm", 1, 15, 0.6f, 1.0f, 10.0f);
    CMCameraLens *wide = makeLens(@"Lens25mm", 5, 25, 1.0f, 1.0f, 10.0f);
    CMCameraLens *tele = makeLens(@"Lens49mm", 3, 49, 2.0f, 1.0f, 10.0f);
    CMCameraLens *autoLens = makeLens(@"LensAuto", 2, 25, 1.0f, 0.6f, 10.0f);
    cam.availableLenses = @[uw, wide, tele, autoLens];
    cam.activeCameraId = @"Lens25mm";
    cam.zoomFactor = 1.0f; // raw protocol/local value
    return cam;
}

static void test_local_zoom_scale_xiaomi_camera(void) {
    CMCameraState *cam = makeXiaomiLocalZoomCameraState();
    CMCameraLens *uw = cam.availableLenses[0];
    CMCameraLens *wide = cam.availableLenses[1];
    CMCameraLens *tele = cam.availableLenses[2];
    CMCameraLens *autoLens = cam.availableLenses[3];

    assert([uw.cameraId isEqualToString:@"Lens15mm"]);
    assert(uw.usesLocalZoomScale == YES);
    assert(tele.usesLocalZoomScale == YES);
    assert(wide.usesLocalZoomScale == NO);
    assert(autoLens.usesLocalZoomScale == NO);
    assert(fabsf(uw.globalMinZoomFactor - 0.6f) < 1e-3f);
    assert(fabsf(uw.globalMaxZoomFactor - 6.0f) < 1e-3f);
    assert(fabsf(uw.localMinZoomFactor - 1.0f) < 1e-3f);
    assert(fabsf(uw.localMaxZoomFactor - 10.0f) < 1e-3f);
    assert(fabsf(tele.globalMinZoomFactor - 2.0f) < 1e-3f);
    assert(fabsf(tele.globalMaxZoomFactor - 20.0f) < 1e-3f);
    assert(fabsf(autoLens.globalMinZoomFactor - 0.6f) < 1e-3f);
    assert(fabsf(autoLens.globalMaxZoomFactor - 10.0f) < 1e-3f);
    // Overall rear range prefers LensAuto's global range 0.6..10.
    assert(fabsf(cam.currentZoomMin - 0.6f) < 1e-3f);
    assert(fabsf(cam.currentZoomMax - 10.0f) < 1e-3f);
    NSArray<NSNumber *> *stops = cam.rearOpticalZoomStops;
    assert(stops.count == 3);
    assert(fabsf(stops[0].floatValue - 0.6f) < 1e-3f);
    assert(fabsf(stops[1].floatValue - 1.0f) < 1e-3f);
    assert(fabsf(stops[2].floatValue - 2.0f) < 1e-3f);

    // Global conversion of raw readbacks.
    cam.activeCameraId = @"Lens25mm"; cam.zoomFactor = 1.0f;
    assert(fabsf(cam.globalZoomFactor - 1.0f) < 1e-3f);
    cam.activeCameraId = @"Lens49mm"; cam.zoomFactor = 1.0f;
    assert(fabsf(cam.globalZoomFactor - 2.0f) < 1e-3f);
    cam.activeCameraId = @"Lens15mm"; cam.zoomFactor = 1.0f;
    assert(fabsf(cam.globalZoomFactor - 0.6f) < 1e-3f);

    // 1) 0.8x on Lens25: switches to Lens15mm and sends protocol-local 0.8/0.6 = 1.3333.
    {
        zoom_fixture_t f = make_fixture_with_cam(makeXiaomiLocalZoomCameraState());
        CMCameraState *c = f.cam;
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        assert(fabsf(zc.effectiveMinGlobalZoom - 0.6f) < 1e-3f);
        assert(fabsf(zc.effectiveMaxGlobalZoom - 10.0f) < 1e-3f);

        [zc beginZoomInteraction];
        flush_queue(f.queue);
        [zc updateTargetGlobalZoom:0.8f];
        flush_queue(f.queue);
        assert(t.selectCamCount == 1);
        assert([t.lastSelectCamId isEqualToString:@"Lens15mm"]);
        assert(t.sendCount == 0); // never sends CAM_ZOOM before switch settles
        assert(fabsf(zc.pendingTargetGlobalZoom - 0.8f) < 1e-4f);

        dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
        flush_queue(f.queue);
        wait_ms(f.queue, 300); // lens settle done, post-switch CAM_ZOOM hold active
        assert(t.sendCount == 0);
        wait_ms(f.queue, 420); // 160ms settle + 500ms hold elapsed -> send
        assert(t.sendCount == 1);
        assert(fabsf(t.lastZoom - (0.8f / 0.6f)) < 2e-3f); // wire value is lens-local
        assert([c.activeCameraId isEqualToString:@"Lens15mm"]);

        uint64_t mid = t.lastSentMsgId;
        dispatch_async(f.queue, ^{
            [zc zoomController:zc zoomWriteCompletedWithMessageId:mid success:YES];
        });
        flush_queue(f.queue);
        assert(zc.isSettling == YES);

        // Camera confirms with raw local 1.3333 -> global 0.8x.
        c.zoomFactor = 0.8f / 0.6f;
        dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
        flush_queue(f.queue);
        assert(zc.isSettling == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 0.8f) < 0.03f);
        assert(fabsf(zc.cameraActualGlobalZoom - 0.8f) < 0.02f);
        assert(fabsf(zc.lensLocalZoomFactor - (0.8f / 0.6f)) < 0.02f);
        assert(zc.equivalentFocalLengthMm == 20); // 15mm * 1.333
    }

    // 2) Direct global 2.0x from Lens25: switches to Lens49mm (optical base 2.0); camera reports
    // raw local 1.0 which must be interpreted as global 2.0x and confirm settle without a write.
    {
        zoom_fixture_t f = make_fixture_with_cam(makeXiaomiLocalZoomCameraState());
        CMCameraState *c = f.cam;
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        [zc jumpToGlobalZoom:2.0f];
        flush_queue(f.queue);
        assert(t.selectCamCount == 1);
        assert([t.lastSelectCamId isEqualToString:@"Lens49mm"]);
        assert(t.sendCount == 0);
        dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
        flush_queue(f.queue);
        wait_ms(f.queue, 220);
        assert(zc.isSettling == YES);
        assert(t.sendCount == 0); // target equals optical base -> no CAM_ZOOM write
        assert(fabsf(c.globalZoomFactor - 2.0f) < 1e-3f);

        c.zoomFactor = 1.0f; // raw local readback
        dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
        flush_queue(f.queue);
        assert(zc.isSettling == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 2.0f) < 0.03f);
        assert(fabsf(zc.cameraActualGlobalZoom - 2.0f) < 1e-3f);
        assert(zc.equivalentFocalLengthMm == 49);

        // 3) 3.0x on Lens49mm -> wire zoom 1.5 (local). Wait out the post-switch CAM_ZOOM hold.
        [zc jumpToGlobalZoom:3.0f];
        flush_queue(f.queue);
        assert(t.sendCount == 0); // post-switch hold still active right after base confirmation
        wait_ms(f.queue, 560);
        assert(t.sendCount == 1);
        assert(fabsf(t.lastZoom - 1.5f) < 1e-3f);
        assert(fabsf(zc.lensLocalZoomFactor - 1.5f) < 1e-3f);
    }

    // 4) Quick stop 0.6x from Lens25: switches to Lens15mm; settle target 0.6 = optical base,
    // camera raw local 1.0 -> global 0.6x.
    {
        zoom_fixture_t f = make_fixture_with_cam(makeXiaomiLocalZoomCameraState());
        CMCameraState *c = f.cam;
        MockZoomTransport *t = f.transport;
        CMZoomController *zc = f.zc;
        [zc jumpToGlobalZoom:0.6f];
        flush_queue(f.queue);
        assert(t.selectCamCount == 1);
        assert([t.lastSelectCamId isEqualToString:@"Lens15mm"]);
        assert(t.sendCount == 0);
        dispatch_async(f.queue, ^{ [zc handleActiveCamWriteCompletedSuccess:YES]; });
        flush_queue(f.queue);
        wait_ms(f.queue, 220);
        assert(zc.isSettling == YES);
        assert(t.sendCount == 0);
        c.zoomFactor = 1.0f; // raw local base
        dispatch_async(f.queue, ^{ [zc handleCameraPropertyUpdated:CM_PB_PROP_CAM_ZOOM]; });
        flush_queue(f.queue);
        assert(zc.isSettling == NO);
        assert(fabsf(zc.userTargetGlobalZoom - 0.6f) < 0.03f);
        assert(fabsf(zc.cameraActualGlobalZoom - 0.6f) < 1e-3f);
        // Locked to Lens15mm: effective range is that lens's global range [0.6, 6.0] ∩ overall [0.6,10].
        [zc selectPhysicalLensCameraId:@"Lens15mm" lockLens:YES];
        flush_queue(f.queue);
        assert(fabsf(zc.effectiveMinGlobalZoom - 0.6f) < 1e-3f);
        assert(fabsf(zc.effectiveMaxGlobalZoom - 6.0f) < 1e-3f);
    }

    printf("[PASS] test_local_zoom_scale_xiaomi_camera\n");
}

int main(void) {
    @autoreleasepool {
        test_interaction_update_end_settle();
        test_throttle_pending_latest_wins();
        test_reversal_commit_cancels_pending_tick();
        test_send_failure_and_disconnected();
        test_lens_switch_finish_no_optimistic_update();
        test_lens_switch_pending_non_base_sends_zoom();
        test_post_switch_ack_but_unapplied_zoom_retries();
        test_write_failure_retry_rollback_timeout();
        test_settle_timer_notifies_once_without_readback();
        test_down_up_no_move_commits_once();
        test_camera_state_helpers();
        test_local_zoom_scale_xiaomi_camera();
    }
    printf("=== ALL ZOOM & CAMERA STATE TESTS PASSED ===\n");
    return 0;
}
