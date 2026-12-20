//
//  test_meter_smoother.c
//  CineMonitor - standalone C99 test for Media/CMMeterSmoother.c (contract §8 P2-3).
//  Build: clang -std=c99 -Wall -Wextra tools/test_meter_smoother.c CineMonitor/Media/CMMeterSmoother.c -lm -o /tmp/test_meter_smoother && /tmp/test_meter_smoother
//

#include <math.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include "../CineMonitor/Media/CMMeterSmoother.h"

static int g_failures = 0;
static int g_checks = 0;

#define CHECK_NEAR(actual, expected, tol, label) do { \
    double _a = (double)(actual), _e = (double)(expected), _t = (double)(tol); \
    g_checks++; \
    if (!(fabs(_a - _e) <= _t)) { \
        g_failures++; \
        printf("FAIL %s: actual=%.4f expected=%.4f tol=%.4f\n", (label), _a, _e, _t); \
    } \
} while (0)

#define CHECK_TRUE(cond, label) do { \
    g_checks++; \
    if (!(cond)) { g_failures++; printf("FAIL %s\n", (label)); } \
} while (0)

static bool feed_simple(cm_meter_smoother_t *s, float l, float r, float pl, float pr,
                        bool cl, bool cr, double ts, double now, cm_meter_output_t *out) {
    return cm_meter_smoother_feed(s, l, r, pl, pr, cl, cr, ts, now, out);
}

static void test_attack_time_constant(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    // First dt = 1ms, then 10ms steps up to 70ms (total equivalent 71ms).
    feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, 1.000, 1.000, &out);
    double t = 1.000;
    for (int i = 1; i <= 7; i++) {
        t += 0.010;
        feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, t, t, &out);
    }
    cm_meter_smoother_snapshot(&s, &out);
    double expected = -60.0 + 60.0 * (1.0 - exp(-71.0 / 70.0)); // ~ -21.75 dB (63.7% reached)
    CHECK_NEAR(out.leftDb, expected, 0.3, "attack left 70ms ~63%");
    CHECK_NEAR(out.rightDb, expected, 0.3, "attack right 70ms ~63%");
}

static void test_release_time_constant(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    double t = 1.000;
    feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, t, t, &out);
    for (int i = 0; i < 150; i++) {
        t += 0.010;
        feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, t, t, &out);
    }
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.leftDb > -0.5f, "release warmup near 0 dBFS");

    feed_simple(&s, -60.f, -60.f, -60.f, -60.f, false, false, t, t, &out);
    for (int i = 1; i <= 15; i++) {
        t += 0.010;
        feed_simple(&s, -60.f, -60.f, -60.f, -60.f, false, false, t, t, &out);
    }
    cm_meter_smoother_snapshot(&s, &out);
    double expected = -60.0 * (1.0 - exp(-1.0));
    CHECK_NEAR(out.leftDb, expected, 0.6, "release left 150ms");
    CHECK_NEAR(out.rightDb, expected, 0.6, "release right 150ms");
}

static void test_peak_hold_and_decay(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    feed_simple(&s, -60.f, -60.f, 0.f, 0.f, false, false, 1.000, 1.000, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.peakLeftDb, 0.0, 1e-3, "peak initial left");
    CHECK_NEAR(out.peakRightDb, 0.0, 1e-3, "peak initial right");

    cm_meter_smoother_tick(&s, 1.900, &out); // hold until 1.0+0.9=1.9
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.peakLeftDb, 0.0, 1e-3, "peak held at 900ms");

    cm_meter_smoother_tick(&s, 2.900, &out); // 1s after hold -> -18 dB
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.peakLeftDb, -18.0, 0.05, "peak decay 1s left");
    CHECK_NEAR(out.peakRightDb, -18.0, 0.05, "peak decay 1s right");

    cm_meter_smoother_tick(&s, 3.900, &out); // another 1s -> -36 dB
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.peakLeftDb, -36.0, 0.05, "peak decay 2s");

    cm_meter_smoother_tick(&s, 5.500, &out); // clamps to -60
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.peakLeftDb, -60.0, 1e-3, "peak decay floor");
}

static void test_dt_clamp(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, 0.0, 1.0, &out);
    cm_meter_smoother_snapshot(&s, &out);
    double afterFirst = out.leftDb;
    double expectedFirst = -60.0 + 60.0 * (1.0 - exp(-1.0 / 70.0));
    CHECK_NEAR(afterFirst, expectedFirst, 0.05, "first feed dt=1ms");
    CHECK_TRUE(afterFirst < -55.0, "first feed does not jump to target");

    cm_meter_smoother_t s2;
    cm_meter_smoother_init(&s2);
    feed_simple(&s2, 0.f, 0.f, 0.f, 0.f, false, false, 0.0, 0.0, &out);
    feed_simple(&s2, 0.f, 0.f, 0.f, 0.f, false, false, 5.0, 5.0, &out);
    cm_meter_smoother_snapshot(&s2, &out);
    double db = out.leftDb;
    double expected = -60.0 + 60.0 * (1.0 - exp(-1.0 / 70.0) * exp(-200.0 / 70.0));
    CHECK_NEAR(db, expected, 0.5, "dt clamp upper 200ms");
    CHECK_TRUE(db > -6.0 && db < -1.0, "dt clamped to 200ms not 5000ms");

    double before = db;
    feed_simple(&s2, 0.f, 0.f, 0.f, 0.f, false, false, 5.0, 5.0, &out);
    cm_meter_smoother_snapshot(&s2, &out);
    double delta = out.leftDb - before;
    CHECK_TRUE(delta > 0.01 && delta < 0.5, "dt clamp lower 1ms");
}

static void test_silence_timeout(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    double t = 1.000;
    feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, t, t, &out);
    while (t < 3.000) {
        t += 0.010;
        feed_simple(&s, 0.f, 0.f, 0.f, 0.f, false, false, t, t, &out);
    }
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.leftDb > -0.5f, "silence warmup near 0 dBFS");

    t = 3.080;
    cm_meter_smoother_tick(&s, t, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.leftDb > -0.5f, "no decay within 300ms");

    t = 3.300;
    cm_meter_smoother_tick(&s, t, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.leftDb > -0.5f, "no decay exactly at 300ms");

    t = 3.366;
    cm_meter_smoother_tick(&s, t, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.leftDb < -5.0f, "decay starts after 300ms silence");

    while (t < 7.500) {
        t += 0.066;
        cm_meter_smoother_tick(&s, t, &out);
    }
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.leftDb, -60.0, 0.5, "silence left returns to floor");
    CHECK_NEAR(out.rightDb, -60.0, 0.5, "silence right returns to floor");
    CHECK_NEAR(out.peakLeftDb, -60.0, 0.01, "silence peak decays to floor");
}

static void test_clipped_hold_and_target(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    bool changed = feed_simple(&s, -30.f, -30.f, -30.f, -30.f, true, false, 1.000, 1.000, &out);
    CHECK_TRUE(changed, "first clipped feed reports change");
    CHECK_TRUE(out.clippedLeft, "left clipped set");
    CHECK_TRUE(!out.clippedRight, "right clipped clear");

    feed_simple(&s, -60.f, -60.f, -60.f, -60.f, false, false, 1.500, 1.500, &out);
    cm_meter_smoother_tick(&s, 1.999, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.clippedLeft, "clipped holds until 1000ms");
    cm_meter_smoother_tick(&s, 2.000, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(!out.clippedLeft, "clipped expires at 1000ms");

    cm_meter_smoother_t s2;
    cm_meter_smoother_init(&s2);
    double t = 1.000;
    feed_simple(&s2, -30.f, -30.f, -30.f, -30.f, true, false, t, t, &out);
    for (int i = 0; i < 200; i++) {
        t += 0.010;
        feed_simple(&s2, -30.f, -30.f, -30.f, -30.f, true, false, t, t, &out);
    }
    cm_meter_smoother_snapshot(&s2, &out);
    CHECK_NEAR(out.leftDb, 0.0, 0.25, "clipped channel level -> 0 dBFS");
    CHECK_NEAR(out.rightDb, -30.0, 0.3, "unclipped channel keeps own level");
    CHECK_NEAR(out.peakLeftDb, 0.0, 0.01, "clipped channel peak -> 0 dBFS");
}

static void test_reset_and_snapshot(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.leftDb, -60.0, 0.0, "initial left floor");
    CHECK_NEAR(out.rightDb, -60.0, 0.0, "initial right floor");
    CHECK_NEAR(out.peakLeftDb, -60.0, 0.0, "initial peak left floor");
    CHECK_NEAR(out.peakRightDb, -60.0, 0.0, "initial peak right floor");
    CHECK_TRUE(!out.clippedLeft && !out.clippedRight, "initial clipped clear");

    feed_simple(&s, 0.f, 0.f, 0.f, 0.f, true, true, 1.000, 1.000, &out);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_TRUE(out.leftDb > -59.5f, "feed raises level");
    CHECK_TRUE(out.clippedLeft && out.clippedRight, "clip latched");

    cm_meter_smoother_reset(&s);
    cm_meter_smoother_snapshot(&s, &out);
    CHECK_NEAR(out.leftDb, -60.0, 0.0, "reset left floor");
    CHECK_NEAR(out.rightDb, -60.0, 0.0, "reset right floor");
    CHECK_NEAR(out.peakLeftDb, -60.0, 0.0, "reset peak left floor");
    CHECK_NEAR(out.peakRightDb, -60.0, 0.0, "reset peak right floor");
    CHECK_TRUE(!out.clippedLeft && !out.clippedRight, "reset clipped clear");
    bool tickChanged = cm_meter_smoother_tick(&s, 2.000, &out);
    CHECK_TRUE(!tickChanged, "tick after reset reports no change");
}

static void test_identical_values_no_repeat(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out;
    cm_meter_smoother_init(&s);
    bool c1 = feed_simple(&s, -60.f, -60.f, -60.f, -60.f, false, false, 0.0, 1.0, &out);
    CHECK_TRUE(!c1, "identical default feed 1 no output");
    bool c2 = feed_simple(&s, -60.f, -60.f, -60.f, -60.f, false, false, 1.066, 1.066, &out);
    CHECK_TRUE(!c2, "identical default feed 2 no output");
    bool c3 = cm_meter_smoother_tick(&s, 1.100, &out);
    CHECK_TRUE(!c3, "tick while identical silent no output");

    bool first = feed_simple(&s, -20.f, -20.f, -10.f, -10.f, false, false, 1.000, 1.000, &out);
    CHECK_TRUE(first, "steady level first feed outputs change");
    double ts = 1.000;
    int nullCount = 0;
    for (int i = 0; i < 120; i++) {
        ts += 0.010;
        bool c = feed_simple(&s, -20.f, -20.f, -10.f, -10.f, false, false, ts, ts, &out);
        if (!c) nullCount++;
    }
    CHECK_TRUE(nullCount > 0, "steady values stop emitting changes");
    CHECK_TRUE(nullCount < 120, "initial steady values still emit changes");
}

static void test_null_safety_and_snapshot_no_advance(void) {
    cm_meter_smoother_t s;
    cm_meter_output_t out1, out2;
    cm_meter_smoother_init(&s);
    cm_meter_smoother_init(NULL);
    cm_meter_smoother_reset(NULL);
    CHECK_TRUE(!cm_meter_smoother_feed(NULL, 0, 0, 0, 0, false, false, 1, 1, &out1), "null feed");
    CHECK_TRUE(!cm_meter_smoother_tick(NULL, 1, &out1), "null tick");
    cm_meter_smoother_snapshot(NULL, &out1);
    CHECK_NEAR(out1.leftDb, -60.0, 0.0, "null snapshot floor");
    feed_simple(&s, -10.f, -10.f, -5.f, -5.f, false, false, 1.000, 1.000, &out1);
    cm_meter_smoother_snapshot(&s, &out1);
    cm_meter_smoother_snapshot(&s, &out2);
    CHECK_NEAR(out1.leftDb, out2.leftDb, 0.0, "snapshot does not advance state");
    CHECK_NEAR(out1.peakLeftDb, out2.peakLeftDb, 0.0, "snapshot peak stable");
}

int main(void) {
    test_attack_time_constant();
    test_release_time_constant();
    test_peak_hold_and_decay();
    test_dt_clamp();
    test_silence_timeout();
    test_clipped_hold_and_target();
    test_reset_and_snapshot();
    test_identical_values_no_repeat();
    test_null_safety_and_snapshot_no_advance();

    printf("test_meter_smoother: %d checks, %d failures\n", g_checks, g_failures);
    return g_failures == 0 ? 0 : 1;
}
