//
//  test_rtp_depacketizer.c
//  CineMonitor - Unit & Fuzz Test Suite for CMRTPDepacketizer (RFC 7798 H.265 & RFC 6184 H.264)
//
//  Build & run on macOS host:
//    clang -std=c99 -O2 -Wall -Wextra -Werror \
//      tools/test_rtp_depacketizer.c CineMonitor/Media/CMRTPDepacketizer.c \
//      -I CineMonitor/Media -o /tmp/test_rtp_depacketizer && /tmp/test_rtp_depacketizer
//

#include "CMRTPDepacketizer.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    int frames_ok;
    int keyframes_ok;
    int pli_count;
    size_t last_au_len;
    uint32_t last_ts;
    bool last_was_kf;
} TestCtx;

static void on_h265_frame(void *ctx, const uint8_t *data, size_t len, uint32_t ts, bool is_kf) {
    TestCtx *tc = (TestCtx *)ctx;
    assert(data != NULL && len >= 6);
    assert(data[0] == 0 && data[1] == 0 && data[2] == 0 && data[3] == 1);
    tc->frames_ok++;
    if (is_kf) tc->keyframes_ok++;
    tc->last_au_len = len;
    tc->last_ts = ts;
    tc->last_was_kf = is_kf;
}

static void on_pli(void *ctx, uint32_t ssrc) {
    (void)ssrc;
    TestCtx *tc = (TestCtx *)ctx;
    tc->pli_count++;
}

static size_t build_rtp(uint8_t *out, uint16_t seq, uint32_t ts, bool marker,
                        const uint8_t *payload, size_t plen) {
    out[0] = 0x80; // V=2
    out[1] = (uint8_t)((marker ? 0x80 : 0x00) | 123);
    out[2] = (uint8_t)(seq >> 8);
    out[3] = (uint8_t)(seq & 0xFF);
    out[4] = (uint8_t)(ts >> 24);
    out[5] = (uint8_t)((ts >> 16) & 0xFF);
    out[6] = (uint8_t)((ts >> 8) & 0xFF);
    out[7] = (uint8_t)(ts & 0xFF);
    out[8] = 0x11; out[9] = 0x22; out[10] = 0x33; out[11] = 0x44;
    memcpy(out + 12, payload, plen);
    return 12 + plen;
}

static void make_hevc_nal(uint8_t *buf, uint8_t nal_type, size_t body_len, uint8_t fill) {
    buf[0] = (uint8_t)((nal_type & 0x3F) << 1);
    buf[1] = 0x01; // TID=1
    memset(buf + 2, fill, body_len);
}

static void test_sprop_and_single_and_fu_and_ap(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    assert(dep != NULL);

    // Inject out-of-band sprop VPS/SPS/PPS
    uint8_t vps[8], sps[12], pps[6];
    make_hevc_nal(vps, 32, 6, 0xA1);
    make_hevc_nal(sps, 33, 10, 0xB2);
    make_hevc_nal(pps, 34, 4, 0xC3);
    cm_h265_depack_set_sprop(dep, vps, sizeof(vps), sps, sizeof(sps), pps, sizeof(pps));

    // 1. P-frame before first IRAP must be dropped (au_dropped_waiting_irap)
    uint8_t pkt[256], nal[64];
    make_hevc_nal(nal, 1, 20, 0x11); // TRAIL_R
    size_t n = build_rtp(pkt, 100, 90000, true, nal, 22);
    cm_h265_depack_push_rtp(dep, pkt, n, 1000);
    assert(tc.frames_ok == 0);

    // 2. Fragmented IDR (FU type 49, 3 fragments, orig_type=19 IDR_W_RADL)
    uint8_t fu[32];
    // Start fragment
    fu[0] = (uint8_t)(49 << 1); fu[1] = 0x01; fu[2] = (uint8_t)(0x80 | 19);
    memset(fu + 3, 0x55, 16);
    n = build_rtp(pkt, 101, 93000, false, fu, 19);
    cm_h265_depack_push_rtp(dep, pkt, n, 1010);
    // Middle fragment
    fu[2] = 19;
    memset(fu + 3, 0x66, 16);
    n = build_rtp(pkt, 102, 93000, false, fu, 19);
    cm_h265_depack_push_rtp(dep, pkt, n, 1011);
    // End fragment (Marker=1)
    fu[2] = (uint8_t)(0x40 | 19);
    memset(fu + 3, 0x77, 16);
    n = build_rtp(pkt, 103, 93000, true, fu, 19);
    cm_h265_depack_push_rtp(dep, pkt, n, 1012);

    assert(tc.frames_ok == 1);
    assert(tc.keyframes_ok == 1);
    // Expect sprop VPS(4+8) + SPS(4+12) + PPS(4+6) + IDR(4+2+48) = 92 bytes
    assert(tc.last_au_len == (4 + 8) + (4 + 12) + (4 + 6) + (4 + 2 + 48));

    // 3. AP (type 48) carrying two P-slices
    uint8_t ap[64];
    ap[0] = (uint8_t)(48 << 1); ap[1] = 0x01;
    uint8_t s1[10], s2[10];
    make_hevc_nal(s1, 1, 8, 0x21);
    make_hevc_nal(s2, 1, 8, 0x22);
    ap[2] = 0; ap[3] = 10; memcpy(ap + 4, s1, 10);
    ap[14] = 0; ap[15] = 10; memcpy(ap + 16, s2, 10);
    n = build_rtp(pkt, 104, 96000, true, ap, 26);
    cm_h265_depack_push_rtp(dep, pkt, n, 1045);
    assert(tc.frames_ok == 2);
    assert(tc.last_was_kf == false);

    CMDepackDetailedStats st;
    cm_h265_depack_get_detailed_stats(dep, &st);
    assert(st.au_assembled_ok == 2);
    assert(st.au_dropped_waiting_irap == 1);
    assert(st.rtp_seq_gaps == 0);
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_sprop_and_single_and_fu_and_ap\n");
}

static void test_reorder_wrap_and_duplicates(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    cm_h265_depack_configure(dep, 32, 20);

    uint8_t pkt[128], nal[20];
    // Start near 16-bit wraparound: seq 65534 (IDR), 65535 (P), 0 (P), 1 (P)
    make_hevc_nal(nal, 19, 10, 0xAA);
    size_t n = build_rtp(pkt, 65534, 1000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 100);
    assert(tc.frames_ok == 1);

    // Send seq 0 and seq 1 BEFORE seq 65535 (out-of-order across 65535->0 wrap!)
    make_hevc_nal(nal, 1, 10, 0xBB);
    n = build_rtp(pkt, 0, 4000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 102);
    n = build_rtp(pkt, 1, 7000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 103);
    // Duplicate seq 0
    n = build_rtp(pkt, 0, 4000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 104);
    assert(tc.frames_ok == 1); // Waiting for 65535

    // Now seq 65535 arrives within 6ms -> should flush 65535, 0, 1 with ZERO loss!
    n = build_rtp(pkt, 65535, 2500, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 106);
    assert(tc.frames_ok == 4);

    CMDepackDetailedStats st;
    cm_h265_depack_get_detailed_stats(dep, &st);
    assert(st.rtp_seq_gaps == 0);
    assert(st.rtp_reordered == 2);
    assert(st.rtp_duplicates == 1);
    assert(st.rtp_seq_wraps == 1);
    assert(st.au_assembled_ok == 4);
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_reorder_wrap_and_duplicates\n");
}

static void test_loss_timeout_and_force_wait_irap(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    cm_h265_depack_configure(dep, 16, 15);

    uint8_t pkt[128], nal[20];
    make_hevc_nal(nal, 19, 10, 0x10);
    size_t n = build_rtp(pkt, 10, 1000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 500);
    assert(tc.frames_ok == 1);

    // Skip seq 11 (true network loss), send seq 12 at t=505, seq 13 at t=525 (>15ms timeout)
    make_hevc_nal(nal, 1, 10, 0x12);
    n = build_rtp(pkt, 12, 4000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 505);
    n = build_rtp(pkt, 13, 7000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 525);

    // Clean IRAP at seq 14, t=600 -> recovery ~75ms
    make_hevc_nal(nal, 19, 10, 0x14);
    n = build_rtp(pkt, 14, 10000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 600);
    assert(tc.frames_ok == 2);
    assert(tc.keyframes_ok == 2);

    // Simulate downstream backpressure forcing wait_irap
    cm_h265_depack_force_wait_irap(dep, 610);
    make_hevc_nal(nal, 1, 10, 0x15);
    n = build_rtp(pkt, 15, 13000, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, 620);
    assert(tc.frames_ok == 2); // Dropped P-frame!

    CMDepackDetailedStats st;
    cm_h265_depack_get_detailed_stats(dep, &st);
    assert(st.rtp_seq_gaps == 1);
    assert(st.au_dropped_incomplete >= 1);
    assert(st.au_dropped_waiting_irap >= 1);
    assert(st.keyframe_recovery_max_ms > 0.0);
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_loss_timeout_and_force_wait_irap\n");
}

static void test_fuzz_malformed_packets(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    uint32_t rng = 0xC0FFEE42u;
    uint8_t buf[2200];

    for (int i = 0; i < 10000; i++) {
        rng = rng * 1664525u + 1013904223u;
        size_t len = (rng % 2100);
        for (size_t j = 0; j < len; j++) {
            rng = rng * 1664525u + 1013904223u;
            buf[j] = (uint8_t)(rng >> 24);
        }
        // Half the time force valid RTP v2 header to exercise FU/AP/NAL parsers deeply
        if ((i & 1) && len >= 16) {
            buf[0] = 0x80;
            buf[1] = (uint8_t)((i % 3 == 0 ? 0x80 : 0x00) | 123);
        }
        cm_h265_depack_push_rtp(dep, buf, len, (uint64_t)(1000 + i));
    }
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_fuzz_malformed_packets (10,000 iterations, 0 crashes)\n");
}

static void test_renegotiation_reset_and_new_stream(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    uint8_t pkt[128], nal[24];

    // Stream 1 (30P): seq 5000 (IDR), seq 5001 (P)
    make_hevc_nal(nal, 19, 12, 0x31);
    size_t n = build_rtp(pkt, 5000, 900000, true, nal, 14);
    cm_h265_depack_push_rtp(dep, pkt, n, 1000);
    make_hevc_nal(nal, 1, 12, 0x32);
    n = build_rtp(pkt, 5001, 903000, true, nal, 14);
    cm_h265_depack_push_rtp(dep, pkt, n, 1033);
    assert(tc.frames_ok == 2);

    // Mid-session renegotiation (30P -> 60P): reset depacketizer + inject new sprop
    cm_h265_depack_reset_for_renegotiation(dep, 1100);
    uint8_t vps[8], sps[12], pps[6];
    make_hevc_nal(vps, 32, 6, 0xD1);
    make_hevc_nal(sps, 33, 10, 0xD2);
    make_hevc_nal(pps, 34, 4, 0xD3);
    cm_h265_depack_set_sprop(dep, vps, sizeof(vps), sps, sizeof(sps), pps, sizeof(pps));

    // Stream 2 (60P) starts with seq=1 (reset lower than 5001!)
    // First P-frame must be skipped and immediately trigger PLI (cooldown was cleared)
    make_hevc_nal(nal, 1, 12, 0x61);
    n = build_rtp(pkt, 1, 1500, true, nal, 14);
    cm_h265_depack_push_rtp(dep, pkt, n, 1110);
    assert(tc.frames_ok == 2);
    assert(tc.pli_count >= 1);

    // New IRAP arrives at seq=2 -> must decode cleanly with sprop prepended
    make_hevc_nal(nal, 19, 12, 0x62);
    n = build_rtp(pkt, 2, 3000, true, nal, 14);
    cm_h265_depack_push_rtp(dep, pkt, n, 1126);
    assert(tc.frames_ok == 3);
    assert(tc.keyframes_ok == 2);
    assert(tc.last_ts == 3000);

    CMDepackDetailedStats st;
    cm_h265_depack_get_detailed_stats(dep, &st);
    assert(st.rtp_seq_gaps == 0);
    assert(st.au_assembled_ok == 3);
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_renegotiation_reset_and_new_stream\n");
}


static void feed(CMH265Depacketizer *dep, uint16_t seq, int type, uint64_t t) {
    uint8_t pkt[128], nal[20];
    make_hevc_nal(nal, type, 10, 0x21);
    size_t n = build_rtp(pkt, seq, seq * 3000u, true, nal, 12);
    cm_h265_depack_push_rtp(dep, pkt, n, t);
}

static void test_burst_deadlines_and_pli(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    cm_h265_depack_configure(dep, 128, 40);
    feed(dep, 100, 19, 0);
    assert(tc.frames_ok == 1);
    for (int i=102; i<=181; ++i) feed(dep, i, 1, 1);
    feed(dep, 101, 1, 8);
    CMDepackDetailedStats st;
    cm_h265_depack_get_detailed_stats(dep,&st);
    printf("80 reordered packets, 8ms: %d frames, %llu gaps\n",tc.frames_ok,(unsigned long long)st.rtp_seq_gaps);
#ifndef CM_COMPARE_LEGACY
    assert(tc.frames_ok == 82 && tc.pli_count == 0 && st.rtp_seq_gaps == 0);
#endif
    cm_h265_depack_destroy(dep);

    tc = (TestCtx){0};
    dep = cm_h265_depack_create(&tc, on_h265_frame, on_pli);
    cm_h265_depack_configure(dep,128,40);
    feed(dep, 1, 19, 100);
    feed(dep, 3, 1, 101);
    feed(dep, 5, 1, 101);
    feed(dep, 7, 1, 101);
    feed(dep, 8, 1, 141);
    cm_h265_depack_get_detailed_stats(dep,&st);
    printf("3 simultaneous holes, 40ms: %llu gaps resolved\n",(unsigned long long)st.rtp_seq_gaps);
#ifndef CM_COMPARE_LEGACY
    assert(tc.pli_count == 1 && st.rtp_seq_gaps == 3 && tc.frames_ok==1);
#endif
    int retry = 0;
    for(int ms=10;ms<=3000;ms+=10) {
        feed(dep, 8+ms/10, 1, 141+ms);
        if (!retry && tc.pli_count>=2) retry=ms;
    }
    printf("loss: retry %d ms, %d requests in 3s\n",retry,tc.pli_count);
#ifndef CM_COMPARE_LEGACY
    assert(retry==250 && tc.pli_count<=6 && tc.frames_ok==1);
#endif
    feed(dep,309,19,3200);
    assert(tc.last_was_kf && tc.frames_ok==2);
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_burst_deadlines_and_pli\n");
}


#ifndef CM_COMPARE_LEGACY

static void test_fragmented_refresh_cannot_preempt_repair(void) {
    // A missing start, middle, or end of a refresh does not justify
    // sacrificing still recoverable earlier access units.
    for (int lost=0;lost<3;lost++) {
        TestCtx tc={0};
        CMH265Depacketizer *dep=cm_h265_depack_create(&tc,on_h265_frame,on_pli);
        cm_h265_depack_configure(dep,128,40);
        cm_h265_depack_enable_repair(dep,true);
        feed(dep,1,19,100);
        feed(dep,3,1,110);
        uint8_t pkt[64],fu[]={98,1,19,0x90,0x81};
        uint8_t part[]={0x80,0,0x40};
        for (int i=0;i<3;i++) {
            if(i==lost) continue;
            fu[2]=part[i]|19;
            size_t n=build_rtp(pkt,4+i,12000,i==2,fu,sizeof(fu));
            cm_h265_depack_push_rtp(dep,pkt,n,155+i);
        }
        feed(dep,2,1,175);
        assert(tc.frames_ok==3);
        fu[2]=part[lost]|19;
        size_t n=build_rtp(pkt,4+lost,12000,lost==2,fu,sizeof(fu));
        cm_h265_depack_push_rtp(dep,pkt,n,180);
        assert(tc.frames_ok==4 && tc.keyframes_ok==2);
        cm_h265_depack_destroy(dep);
    }
    printf("[PASS] test_fragmented_refresh_cannot_preempt_repair\n");
}

static void test_repair_while_waiting_for_refresh(void) {
    TestCtx tc = {0};
    CMH265Depacketizer *dep = cm_h265_depack_create(&tc,on_h265_frame,on_pli);
    cm_h265_depack_configure(dep,128,40);
    feed(dep,1,19,100);
    feed(dep,1,19,101); // genuine duplicate must not change the deadline
    feed(dep,3,1,105);
    feed(dep,4,1,145);
    assert(tc.pli_count==1 && tc.frames_ok==1);
    feed(dep,2,1,155); // confirmed late
    cm_h265_depack_enable_repair(dep,true);
    feed(dep,5,19,163);
    feed(dep,7,1,480);
    feed(dep,8,1,520);
    assert(tc.pli_count==2 && tc.frames_ok==2); // feedback is not delayed
    feed(dep,9,1,575);
    feed(dep,6,1,601); // original packet returns 121ms into the hole
    assert(tc.frames_ok==6 && tc.last_ts==27000);
    CMDepackDetailedStats st;
    cm_h265_depack_get_detailed_stats(dep,&st);
    assert(st.late_packets==1 && st.rescued_runs==1 && st.rtp_seq_gaps==1);
    feed(dep,11,1,700);
    feed(dep,12,1,740);
    feed(dep,13,19,745); // independent picture preempts retained packets
    assert(tc.frames_ok==7 && tc.last_was_kf);
    feed(dep,15,1,930);
    feed(dep,16,1,1079);
    cm_h265_depack_get_detailed_stats(dep,&st);
    assert(st.rtp_seq_gaps==2);
    feed(dep,17,1,1080); // 150ms bound
    cm_h265_depack_get_detailed_stats(dep,&st);
    assert(st.rtp_seq_gaps==3);
    feed(dep,18,19,1100);
    assert(tc.frames_ok==8);
    for (int k=19;k<519;k++) {
        feed(dep,(uint16_t)k,1,1100+(uint64_t)k*33);
        assert(tc.frames_ok==k-10); // zero-frame steady-state delay
    }
    cm_h265_depack_destroy(dep);
    printf("[PASS] test_repair_while_waiting_for_refresh\n");
}
#endif

int main(void) {
#ifndef CM_COMPARE_LEGACY
    test_fragmented_refresh_cannot_preempt_repair();
    test_repair_while_waiting_for_refresh();
#endif
    test_burst_deadlines_and_pli();
    test_sprop_and_single_and_fu_and_ap();
    test_reorder_wrap_and_duplicates();
    test_loss_timeout_and_force_wait_irap();
    test_renegotiation_reset_and_new_stream();
    test_fuzz_malformed_packets();
    printf("ALL RTP DEPACKETIZER TESTS PASSED.\n");
    return 0;
}
