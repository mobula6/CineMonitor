//
//  test_render_anim.m
//  CineMonitor (v0.4.5, contract §2.1 / §2.5 / §5 P1-9 / §7 P2-2 / §8)
//
//  Pure-logic Objective-C tests (host macOS, no Metal/UIKit needed) for:
//    - CMRenderConfig defaults / normalize / clean-feed copy (P1-9)
//    - CMRenderUniforms layout & MSL shader source consistency (P2-2)
//    - CMRenderAnimation.h timing state machine (180/220/160/120ms, latched flags)
//
//  Build & run (macOS):
//    clang -fobjc-arc -Wall -Wextra -I CineMonitor/Render tools/test_render_anim.m \
//          -framework Foundation -framework CoreGraphics -o /tmp/test_render_anim && /tmp/test_render_anim
//

#import <Foundation/Foundation.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <math.h>

#import "CMRenderConfig.h"
#import "CMCleanFeedConfig.h"
#import "CMRenderAnimation.h"
#import "CMMetalShaders.h"

static int gChecks = 0;
static int gFailures = 0;

static void check_near(double actual, double expected, double tol, const char *expr, int line) {
    gChecks++;
    if (isnan(actual) || fabs(actual - expected) > tol) {
        gFailures++;
        fprintf(stderr, "FAIL line %d: %s -> actual %.6f expected %.6f (tol %.6f)\n",
                line, expr, actual, expected, tol);
    }
}

static void check_true(bool cond, const char *expr, int line) {
    gChecks++;
    if (!cond) {
        gFailures++;
        fprintf(stderr, "FAIL line %d: %s\n", line, expr);
    }
}

#define CHECK_NEAR(a, e, tol) check_near((double)(a), (double)(e), (tol), #a, __LINE__)
#define CHECK_TRUE(c)         check_true((c), #c, __LINE__)

static CMRenderConfig configWithAllFX(void) {
    CMRenderConfig cfg = CMRenderConfigDefault();
    cfg.peakingEnabled = YES;
    cfg.peakingColor = CMPeakingColorGreen;
    cfg.peakingSensitivity = CMPeakingSensitivityHigh;
    cfg.peakingMonoBackground = YES;
    cfg.zebraEnabled = YES;
    cfg.zebraHighThreshold = 1.0f;
    cfg.zebraMidEnabled = YES;
    cfg.zebraMidThreshold = 0.65f;
    cfg.falseColorEnabled = YES;
    cfg.lutEnabled = YES;
    cfg.frameGuideAspect = CMFrameGuideAspect239;
    cfg.frameMatteOpacity = 0.75f;
    cfg.ruleOfThirdsEnabled = YES;
    cfg.centerCrossEnabled = YES;
    cfg.safeAreaEnabled = YES;
    cfg.peakingMix = 0.5f;
    cfg.safeAreaAspectNum = 4;
    cfg.safeAreaAspectDen = 3;
    cfg.safeAreaWidthPercent = 80.0f;
    cfg.rotation = CMVideoRotation90;
    cfg.mirrorHorizontal = YES;
    cfg.flipVertical = YES;
    cfg.zoomScale = 2.0f;
    cfg.panOffset = CGPointMake(0.1, -0.2);
    cfg.scopeMode = CMScopeModeHistogramLuma;
    cfg.isRecording = YES;
    cfg.isSignalLost = NO;
    cfg.isFullRangeYUV = YES;
    return cfg;
}

static void test_config_and_clean_copy(void) {
    CMRenderConfig def = CMRenderConfigDefault();
    CHECK_TRUE(def.peakingEnabled == NO);
    CHECK_TRUE(def.zebraEnabled == NO);
    CHECK_TRUE(def.zebraMidEnabled == NO);
    CHECK_TRUE(def.falseColorEnabled == NO);
    CHECK_TRUE(def.frameGuideAspect == CMFrameGuideAspectNone);
    CHECK_NEAR(def.frameMatteOpacity, 0.5f, 1e-6);
    CHECK_TRUE(def.ruleOfThirdsEnabled == NO);
    CHECK_TRUE(def.centerCrossEnabled == NO);
    CHECK_TRUE(def.safeAreaEnabled == NO);
    CHECK_NEAR(def.peakingMix, 1.0f, 1e-6);
    CHECK_TRUE(def.safeAreaAspectNum == 16);
    CHECK_TRUE(def.safeAreaAspectDen == 9);
    CHECK_NEAR(def.safeAreaWidthPercent, 90.0f, 1e-6);
    CHECK_NEAR(kCMGuideCenterCrossArm, 14.0, 1e-9);

    // Normalize / clamping (base layer contract §1.4 / §2.1)
    CMRenderConfig cfg = CMRenderConfigDefault();
    cfg.peakingMix = 2.0f;
    cfg.frameMatteOpacity = 0.8f;
    cfg.safeAreaAspectNum = -7;
    cfg.safeAreaAspectDen = 0;
    cfg.safeAreaWidthPercent = 10.0f;
    CMRenderConfig norm = CMRenderConfigNormalize(cfg);
    CHECK_NEAR(norm.peakingMix, 1.0f, 1e-6);
    CHECK_NEAR(norm.frameMatteOpacity, 0.75f, 1e-6);
    CHECK_TRUE(norm.safeAreaAspectNum == 0);
    CHECK_TRUE(norm.safeAreaAspectDen == 1);
    CHECK_NEAR(norm.safeAreaWidthPercent, 50.0f, 1e-6);

    // Clean-feed copy (P1-9): disables assist FX / guides / matte / scope, keeps LUT + transform
    CMRenderConfig all = configWithAllFX();
    CMRenderConfig clean = CMRenderConfigCleanFeedCopy(all);
    CHECK_TRUE(clean.peakingEnabled == NO);
    CHECK_TRUE(clean.zebraEnabled == NO);
    CHECK_TRUE(clean.zebraMidEnabled == NO);
    CHECK_TRUE(clean.falseColorEnabled == NO);
    CHECK_TRUE(clean.frameGuideAspect == CMFrameGuideAspectNone);
    CHECK_TRUE(clean.ruleOfThirdsEnabled == NO);
    CHECK_TRUE(clean.centerCrossEnabled == NO);
    CHECK_TRUE(clean.safeAreaEnabled == NO);
    CHECK_TRUE(clean.scopeMode == CMScopeModeOff);
    // preserved
    CHECK_TRUE(clean.lutEnabled == YES);
    CHECK_TRUE(clean.rotation == CMVideoRotation90);
    CHECK_TRUE(clean.mirrorHorizontal == YES);
    CHECK_TRUE(clean.flipVertical == YES);
    CHECK_NEAR(clean.zoomScale, 2.0f, 1e-6);
    CHECK_NEAR(clean.panOffset.x, 0.1, 1e-6);
    CHECK_NEAR(clean.panOffset.y, -0.2, 1e-6);
    CHECK_TRUE(clean.isFullRangeYUV == YES);
    // input config must not be mutated
    CHECK_TRUE(all.peakingEnabled == YES);
    CHECK_TRUE(all.frameGuideAspect == CMFrameGuideAspect239);
    CHECK_TRUE(all.scopeMode == CMScopeModeHistogramLuma);
}

static void test_uniform_layout_and_shader_source(void) {
    CHECK_TRUE(sizeof(CMRenderUniforms) == 160);
    CHECK_TRUE(offsetof(CMRenderUniforms, uvTransform) == 0);
    CHECK_TRUE(offsetof(CMRenderUniforms, peakingColor) == 64);
    CHECK_TRUE(offsetof(CMRenderUniforms, peakingThreshold) == 80);
    CHECK_TRUE(offsetof(CMRenderUniforms, zebraHighThreshold) == 84);
    CHECK_TRUE(offsetof(CMRenderUniforms, zebraMidThreshold) == 88);
    CHECK_TRUE(offsetof(CMRenderUniforms, frameMatteOpacity) == 92);
    CHECK_TRUE(offsetof(CMRenderUniforms, targetAspectRatio) == 96);
    CHECK_TRUE(offsetof(CMRenderUniforms, viewportAspectRatio) == 100);
    CHECK_TRUE(offsetof(CMRenderUniforms, lutSize) == 104);
    CHECK_TRUE(offsetof(CMRenderUniforms, flags) == 108);
    CHECK_TRUE(offsetof(CMRenderUniforms, frameCounter) == 112);
    CHECK_TRUE(offsetof(CMRenderUniforms, texelSize) == 120);
    CHECK_TRUE(offsetof(CMRenderUniforms, pixelFormat) == 128);
    CHECK_TRUE(offsetof(CMRenderUniforms, peakingMix) == 132);
    CHECK_TRUE(offsetof(CMRenderUniforms, reveal) == 136);
    CHECK_TRUE(offsetof(CMRenderUniforms, falseColorMix) == 140);
    CHECK_TRUE(offsetof(CMRenderUniforms, zebraMix) == 144);

    const char *src = kCMMonitorMetalShaderSource.UTF8String;
    CHECK_TRUE(src != NULL);
    size_t len = strlen(src);

    // Shader entry points still present
    CHECK_TRUE(strstr(src, "vertex VertexOut cm_vertex_main") != NULL);
    CHECK_TRUE(strstr(src, "fragment float4 cm_fragment_main") != NULL);
    CHECK_TRUE(strstr(src, "kernel void cm_scope_histogram_kernel") != NULL);
    CHECK_TRUE(strstr(src, "kernel void cm_scope_waveform_kernel") != NULL);

    // MSL struct field order mirrors the ObjC struct
    const char *structStart = strstr(src, "struct CMRenderUniforms {");
    CHECK_TRUE(structStart != NULL);
    const char *structEnd = structStart ? strstr(structStart, "};") : NULL;
    CHECK_TRUE(structEnd != NULL);
    if (structStart && structEnd) {
        const char *fields[] = {
            "float4x4 uvTransform;", "float3 peakingColor;", "float peakingThreshold;",
            "float zebraHighThreshold;", "float zebraMidThreshold;", "float frameMatteOpacity;",
            "float targetAspectRatio;", "float viewportAspectRatio;", "float lutSize;",
            "uint flags;", "uint frameCounter;", "float2 texelSize;", "uint pixelFormat;",
            "float peakingMix;", "float reveal;", "float falseColorMix;", "float zebraMix;"
        };
        const char *cursor = structStart;
        for (size_t i = 0; i < sizeof(fields) / sizeof(fields[0]); i++) {
            const char *found = strstr(cursor, fields[i]);
            CHECK_TRUE(found != NULL && found < structEnd);
            if (found == NULL || found >= structEnd) break;
            cursor = found + strlen(fields[i]);
        }
        const char *padding = strstr(structStart, "padding");
        CHECK_TRUE(padding == NULL || padding > structEnd);
    }

    // P2-2 shader expressions (contract §7 P2-2)
    CHECK_TRUE(strstr(src, "length(centeredUV) / 0.70710678") != NULL);
    CHECK_TRUE(strstr(src, "u.reveal * 1.35 - revealDist") != NULL);
    CHECK_TRUE(strstr(src, "u.falseColorMix, 0.0, 1.0") != NULL);
    CHECK_TRUE(strstr(src, "u.zebraMix, 0.0, 1.0") != NULL);
    CHECK_TRUE(strstr(src, "u.peakingMix, 0.0, 1.0") != NULL);
    CHECK_TRUE(strstr(src, "strength * pMix * revealMask") != NULL);
    CHECK_TRUE(strstr(src, "mix(rgb, float3(luma * 0.42), pMix)") != NULL);
    CHECK_TRUE(strstr(src, "FLAG_FALSE_COLOR") != NULL);
    // false color branch must still precede / exclude zebra (false color overrides zebra)
    const char *fcBranch = strstr(src, "if ((u.flags & FLAG_FALSE_COLOR) != 0)");
    const char *zbBranch = strstr(src, "bool hitHigh =");
    CHECK_TRUE(fcBranch != NULL && zbBranch != NULL && fcBranch < zbBranch);

    // Balanced delimiters in the shader source
    int brace = 0, paren = 0, bracket = 0;
    for (size_t i = 0; i < len; i++) {
        char c = src[i];
        if (c == '{') brace++;
        else if (c == '}') brace--;
        else if (c == '(') paren++;
        else if (c == ')') paren--;
        else if (c == '[') bracket++;
        else if (c == ']') bracket--;
        if (brace < 0 || paren < 0 || bracket < 0) break;
    }
    CHECK_TRUE(brace == 0);
    CHECK_TRUE(paren == 0);
    CHECK_TRUE(bracket == 0);
}

static void test_animator_peaking_and_reveal(void) {
    CMRenderAnimator anim;
    CMRenderShaderState st;
    CMRenderConfig cfg = CMRenderConfigDefault();

    cm_render_animator_init(&anim, cfg, 0.0);
    bool running = cm_render_animator_evaluate(&anim, cfg, 0.0, &st);
    CHECK_TRUE(!running);
    CHECK_NEAR(st.peakingMix, 0.0f, 1e-6);
    CHECK_NEAR(st.reveal, 0.0f, 1e-6);
    CHECK_NEAR(st.falseColorMix, 0.0f, 1e-6);
    CHECK_NEAR(st.zebraMix, 0.0f, 1e-6);
    CHECK_TRUE(!st.peakingActive && !st.falseColorActive && !st.zebraActive);

    // Enable peaking (mono) at t=10: uPeakingMix 0->1 in 180ms, uReveal 0->1 in 220ms
    cfg.peakingEnabled = YES;
    cfg.peakingMonoBackground = YES;
    cfg.peakingMix = 1.0f;
    running = cm_render_animator_set_config(&anim, cfg, 10.0);
    CHECK_TRUE(running);
    cm_render_animator_evaluate(&anim, cfg, 10.0, &st);
    CHECK_NEAR(st.peakingMix, 0.0f, 1e-6);
    CHECK_NEAR(st.reveal, 0.0f, 1e-6);
    CHECK_TRUE(st.peakingActive);
    CHECK_TRUE(st.peakingMonoActive);
    CHECK_TRUE(st.animating);

    cm_render_animator_evaluate(&anim, cfg, 10.09, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-4);
    CHECK_NEAR(st.reveal, 0.09 / 0.22, 1e-4);

    running = cm_render_animator_evaluate(&anim, cfg, 10.18, &st);
    CHECK_TRUE(running);
    CHECK_NEAR(st.peakingMix, 1.0f, 1e-5);
    CHECK_NEAR(st.reveal, 0.18 / 0.22, 1e-4);

    running = cm_render_animator_evaluate(&anim, cfg, 10.22, &st);
    CHECK_TRUE(!running);
    CHECK_NEAR(st.peakingMix, 1.0f, 1e-5);
    CHECK_NEAR(st.reveal, 1.0f, 1e-5);
    CHECK_TRUE(st.peakingActive);
    CHECK_TRUE(!st.animating);

    // Disable at t=20: fade out 120ms, flag stays latched until mix reaches 0
    cfg.peakingEnabled = NO;
    running = cm_render_animator_set_config(&anim, cfg, 20.0);
    CHECK_TRUE(running);
    cm_render_animator_evaluate(&anim, cfg, 20.0, &st);
    CHECK_NEAR(st.peakingMix, 1.0f, 1e-5);
    CHECK_TRUE(st.peakingActive);

    cm_render_animator_evaluate(&anim, cfg, 20.06, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-4);
    CHECK_TRUE(st.peakingActive);       // still latched during fade-out
    CHECK_TRUE(st.peakingMonoActive);
    CHECK_NEAR(st.reveal, 0.5f, 1e-4);

    running = cm_render_animator_evaluate(&anim, cfg, 20.12, &st);
    CHECK_TRUE(!running);
    CHECK_NEAR(st.peakingMix, 0.0f, 1e-6);
    CHECK_NEAR(st.reveal, 0.0f, 1e-6);
    CHECK_TRUE(!st.peakingActive);      // cleared only after mix -> 0
    CHECK_TRUE(!st.peakingMonoActive);

    // peakingMix strength 0.5 persists as target after 180ms fade-in
    cfg.peakingEnabled = YES;
    cfg.peakingMonoBackground = NO;
    cfg.peakingMix = 0.5f;
    cm_render_animator_set_config(&anim, cfg, 30.0);
    cm_render_animator_evaluate(&anim, cfg, 30.09, &st);
    CHECK_NEAR(st.peakingMix, 0.25f, 1e-4);
    cm_render_animator_evaluate(&anim, cfg, 30.18, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-5);
    CHECK_TRUE(!st.peakingMonoActive);
    cm_render_animator_evaluate(&anim, cfg, 30.22, &st);
    CHECK_NEAR(st.reveal, 1.0f, 1e-5);

    // Retarget mid-fade: disable from 0.5 -> target 0 over 120ms (not snapping)
    cm_render_animator_evaluate(&anim, cfg, 31.0, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-5);
    // Advance to 31.09 (0.09s into a hypothetical state) is not needed; disable at 31.0
    cfg.peakingEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 31.0);
    cm_render_animator_evaluate(&anim, cfg, 31.06, &st);
    CHECK_NEAR(st.peakingMix, 0.25f, 1e-4);
    cm_render_animator_evaluate(&anim, cfg, 31.12, &st);
    CHECK_NEAR(st.peakingMix, 0.0f, 1e-6);
    CHECK_TRUE(!st.peakingActive);
}

static void test_animator_fx_fades(void) {
    CMRenderAnimator anim;
    CMRenderShaderState st;
    CMRenderConfig cfg = CMRenderConfigDefault();
    cm_render_animator_init(&anim, cfg, 0.0);

    // False color: 160ms in / 120ms out, triggers reveal 220ms
    cfg.falseColorEnabled = YES;
    cm_render_animator_set_config(&anim, cfg, 40.0);
    cm_render_animator_evaluate(&anim, cfg, 40.08, &st);
    CHECK_NEAR(st.falseColorMix, 0.5f, 1e-4);
    CHECK_NEAR(st.reveal, 0.08 / 0.22, 1e-4);
    CHECK_TRUE(st.falseColorActive);
    cm_render_animator_evaluate(&anim, cfg, 40.16, &st);
    CHECK_NEAR(st.falseColorMix, 1.0f, 1e-5);
    CHECK_TRUE(st.animating); // reveal still running until 40.22
    cm_render_animator_evaluate(&anim, cfg, 40.22, &st);
    CHECK_NEAR(st.reveal, 1.0f, 1e-5);
    CHECK_TRUE(!st.animating);

    cfg.falseColorEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 41.0);
    cm_render_animator_evaluate(&anim, cfg, 41.06, &st);
    CHECK_NEAR(st.falseColorMix, 0.5f, 1e-4);
    CHECK_TRUE(st.falseColorActive);
    cm_render_animator_evaluate(&anim, cfg, 41.12, &st);
    CHECK_NEAR(st.falseColorMix, 0.0f, 1e-6);
    CHECK_TRUE(!st.falseColorActive);
    CHECK_TRUE(!st.animating);

    // Zebra high + mid: 160ms in / 120ms out
    cfg.zebraEnabled = YES;
    cfg.zebraMidEnabled = YES;
    cm_render_animator_set_config(&anim, cfg, 50.0);
    cm_render_animator_evaluate(&anim, cfg, 50.16, &st);
    CHECK_NEAR(st.zebraMix, 1.0f, 1e-5);
    CHECK_TRUE(st.zebraActive);
    CHECK_TRUE(st.zebraMidActive);
    // toggling mid off while high stays on clears mid flag immediately
    cfg.zebraMidEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 50.5);
    cm_render_animator_evaluate(&anim, cfg, 50.5, &st);
    CHECK_TRUE(st.zebraActive);
    CHECK_TRUE(!st.zebraMidActive);
    CHECK_NEAR(st.zebraMix, 1.0f, 1e-5);
    cfg.zebraEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 52.0);
    cm_render_animator_evaluate(&anim, cfg, 52.06, &st);
    CHECK_NEAR(st.zebraMix, 0.5f, 1e-4);
    CHECK_TRUE(st.zebraActive);
    cm_render_animator_evaluate(&anim, cfg, 52.12, &st);
    CHECK_NEAR(st.zebraMix, 0.0f, 1e-6);
    CHECK_TRUE(!st.zebraActive);

    // Reveal stays 1 when switching directly between FX (peaking on -> add zebra)
    cfg.peakingEnabled = YES;
    cfg.zebraEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 60.0);
    cm_render_animator_evaluate(&anim, cfg, 60.22, &st);
    CHECK_NEAR(st.reveal, 1.0f, 1e-5);
    cfg.zebraEnabled = YES;
    cm_render_animator_set_config(&anim, cfg, 61.0);
    cm_render_animator_evaluate(&anim, cfg, 61.0, &st);
    CHECK_NEAR(st.reveal, 1.0f, 1e-5);
    // Disable both: reveal fades 1 -> 0 in 120ms
    cfg.peakingEnabled = NO;
    cfg.zebraEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 62.0);
    cm_render_animator_evaluate(&anim, cfg, 62.06, &st);
    CHECK_NEAR(st.reveal, 0.5f, 1e-4);
    cm_render_animator_evaluate(&anim, cfg, 62.12, &st);
    CHECK_NEAR(st.reveal, 0.0f, 1e-6);
    CHECK_TRUE(!st.animating);
}

static void test_animator_retarget_and_snap(void) {
    CMRenderAnimator anim;
    CMRenderShaderState st;
    CMRenderConfig cfg = CMRenderConfigDefault();
    cm_render_animator_init(&anim, cfg, 0.0);

    // Retarget mid fade-in: peaking 0 -> 1 over 180ms, at 90ms value 0.5; disable then
    // fades 0.5 -> 0 over 120ms (no jump).
    cfg.peakingEnabled = YES;
    cm_render_animator_set_config(&anim, cfg, 70.0);
    cm_render_animator_evaluate(&anim, cfg, 70.09, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-4);
    cfg.peakingEnabled = NO;
    cm_render_animator_set_config(&anim, cfg, 70.09);
    cm_render_animator_evaluate(&anim, cfg, 70.09, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-4);
    cm_render_animator_evaluate(&anim, cfg, 70.15, &st);
    CHECK_NEAR(st.peakingMix, 0.25f, 1e-4);
    cm_render_animator_evaluate(&anim, cfg, 70.21, &st);
    CHECK_NEAR(st.peakingMix, 0.0f, 1e-6);

    // Clean-feed snap: active FX fade immediately to 0 and flags clear
    CMRenderConfig all = configWithAllFX();
    cm_render_animator_set_config(&anim, all, 80.0);
    cm_render_animator_evaluate(&anim, all, 80.05, &st);
    CHECK_TRUE(st.animating);
    CHECK_TRUE(st.peakingActive && st.falseColorActive && st.zebraActive);
    CMRenderConfig clean = CMRenderConfigCleanFeedCopy(all);
    cm_render_animator_snap(&anim, clean, 80.05, &st);
    CHECK_NEAR(st.peakingMix, 0.0f, 1e-6);
    CHECK_NEAR(st.reveal, 0.0f, 1e-6);
    CHECK_NEAR(st.falseColorMix, 0.0f, 1e-6);
    CHECK_NEAR(st.zebraMix, 0.0f, 1e-6);
    CHECK_TRUE(!st.peakingActive && !st.peakingMonoActive);
    CHECK_TRUE(!st.falseColorActive && !st.zebraActive && !st.zebraMidActive);
    CHECK_TRUE(!st.animating);

    // Restoring config from clean snaps normally (non-animated) or animates (animated)
    bool running = cm_render_animator_set_config(&anim, all, 81.0);
    CHECK_TRUE(running);
    cm_render_animator_evaluate(&anim, all, 81.22, &st);
    CHECK_NEAR(st.peakingMix, 0.5f, 1e-5); // config peakingMix = 0.5
    CHECK_NEAR(st.reveal, 1.0f, 1e-5);
    CHECK_NEAR(st.falseColorMix, 1.0f, 1e-5);
    CHECK_NEAR(st.zebraMix, 1.0f, 1e-5);
    CHECK_TRUE(st.peakingActive && st.peakingMonoActive && st.falseColorActive);
    CHECK_TRUE(st.zebraActive && st.zebraMidActive);
    CHECK_TRUE(!st.animating);
}

int main(void) {
    @autoreleasepool {
        test_config_and_clean_copy();
        test_uniform_layout_and_shader_source();
        test_animator_peaking_and_reveal();
        test_animator_fx_fades();
        test_animator_retarget_and_snap();
    }
    printf("test_render_anim: %d checks, %d failures\n", gChecks, gFailures);
    if (gFailures != 0) {
        fprintf(stderr, "FAILED: %d check(s) failed\n", gFailures);
        return 1;
    }
    printf("PASS\n");
    return 0;
}
