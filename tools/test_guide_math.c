//
//  test_guide_math.c
//  CineMonitor (v0.4.5, contract §1.4 / §5 P1-9/P1-11 / §8)
//
//  Pure C99 unit tests for Render/CMGuideMath.h and Render/CMUVTransform.h:
//    - CMAspectFitRect / AspectFit contain geometry (normal + clean full-screen viewports)
//    - CMSafeAreaRect (presets, follow-picture, width %, clamping, 2.39:1 in 16:9 viewport)
//    - CMBuildUVTransformColumns regression (AspectFit, rotation, mirror/flip, zoom, pan)
//
//  Build & run (macOS):
//    clang -std=c99 -Wall -Wextra -I CineMonitor/Render tools/test_guide_math.c \
//          -framework CoreGraphics -o /tmp/test_guide_math && /tmp/test_guide_math
//

#include <stdio.h>
#include <stdlib.h>
#include <math.h>
#include <stdbool.h>
#include <string.h>

#include "CMGuideMath.h"
#include "CMUVTransform.h"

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

static void check_rect(CGRect r, double x, double y, double w, double h, const char *name, int line) {
    char buf[160];
    snprintf(buf, sizeof(buf), "%s.x", name);      check_near(r.origin.x, x, 1e-3, buf, line);
    snprintf(buf, sizeof(buf), "%s.y", name);      check_near(r.origin.y, y, 1e-3, buf, line);
    snprintf(buf, sizeof(buf), "%s.w", name);      check_near(r.size.width, w, 1e-3, buf, line);
    snprintf(buf, sizeof(buf), "%s.h", name);      check_near(r.size.height, h, 1e-3, buf, line);
}

#define CHECK_NEAR(a, e, tol) check_near((double)(a), (double)(e), (tol), #a, __LINE__)
#define CHECK_TRUE(c)         check_true((c), #c, __LINE__)
#define CHECK_RECT(r, x, y, w, h) check_rect((r), (x), (y), (w), (h), #r, __LINE__)

// Apply UV transform (column-major) to a screen uv in [0,1]^2 -> video uv
static void apply_uv(const float cols[16], float uvx, float uvy, float *outVideoU, float *outVideoV) {
    float cx = uvx - 0.5f;
    float cy = uvy - 0.5f;
    float tx = cols[0] * cx + cols[4] * cy + cols[12];
    float ty = cols[1] * cx + cols[5] * cy + cols[13];
    *outVideoU = tx + 0.5f;
    *outVideoV = ty + 0.5f;
}

static void test_aspect_fit(void) {
    // 16:9 video in normal 1112x626 viewport (626 slightly taller than 625.5 -> 0.25pt bars)
    CGRect fit = CMAspectFitRect(CGSizeMake(1112, 626), CGSizeMake(1920, 1080));
    CHECK_RECT(fit, 0.0, 0.25, 1112.0, 625.5);

    // 16:9 video in clean full-screen 1112x834 viewport (contain, bars 104.25 top/bottom)
    fit = CMAspectFitRect(CGSizeMake(1112, 834), CGSizeMake(1920, 1080));
    CHECK_RECT(fit, 0.0, 104.25, 1112.0, 625.5);

    // 2.39:1 video in clean full-screen 1112x834 -> 1112 x 465.30 centered
    fit = CMAspectFitRect(CGSizeMake(1112, 834), CGSizeMake(2390, 1000));
    CHECK_NEAR(fit.origin.x, 0.0, 1e-3);
    CHECK_NEAR(fit.size.width, 1112.0, 1e-3);
    CHECK_NEAR(fit.size.height, 1112.0 / 2.39, 1e-3);
    CHECK_NEAR(fit.origin.y, (834.0 - 1112.0 / 2.39) * 0.5, 1e-3);

    // 2.39:1 video in normal 1112x626 -> 1112 x 465.30 centered
    fit = CMAspectFitRect(CGSizeMake(1112, 626), CGSizeMake(2390, 1000));
    CHECK_NEAR(fit.size.width, 1112.0, 1e-3);
    CHECK_NEAR(fit.size.height, 1112.0 / 2.39, 1e-3);
    CHECK_NEAR(fit.origin.y, (626.0 - 1112.0 / 2.39) * 0.5, 1e-3);

    // 9:16 video in full-screen 1112x834 -> 469.125 x 834 centered
    fit = CMAspectFitRect(CGSizeMake(1112, 834), CGSizeMake(1080, 1920));
    CHECK_RECT(fit, 321.4375, 0.0, 469.125, 834.0);

    // 4:3 video in full-screen 1112x834 (same aspect) -> full viewport
    fit = CMAspectFitRect(CGSizeMake(1112, 834), CGSizeMake(1440, 1080));
    CHECK_RECT(fit, 0.0, 0.0, 1112.0, 834.0);

    // 4:3 video in full-screen 1000x600 -> 800 x 600 centered (pillarbox 100 each side)
    fit = CMAspectFitRect(CGSizeMake(1000, 600), CGSizeMake(1440, 1080));
    CHECK_RECT(fit, 100.0, 0.0, 800.0, 600.0);

    // 16:9 video in full-screen 1000x600 -> 1000 x 562.5 centered (bars 18.75)
    fit = CMAspectFitRect(CGSizeMake(1000, 600), CGSizeMake(1920, 1080));
    CHECK_RECT(fit, 0.0, 18.75, 1000.0, 562.5);

    // 2.39:1 video in full-screen 1000x600 -> 1000 x 418.41 centered
    fit = CMAspectFitRect(CGSizeMake(1000, 600), CGSizeMake(2390, 1000));
    CHECK_NEAR(fit.size.width, 1000.0, 1e-3);
    CHECK_NEAR(fit.size.height, 1000.0 / 2.39, 1e-3);
    CHECK_NEAR(fit.origin.y, (600.0 - 1000.0 / 2.39) * 0.5, 1e-3);

    // 9:16 video in full-screen 1000x600 -> 337.5 x 600 centered
    fit = CMAspectFitRect(CGSizeMake(1000, 600), CGSizeMake(1080, 1920));
    CHECK_RECT(fit, 331.25, 0.0, 337.5, 600.0);

    // Unknown video size -> full viewport
    fit = CMAspectFitRect(CGSizeMake(1112, 834), CGSizeZero);
    CHECK_RECT(fit, 0.0, 0.0, 1112.0, 834.0);

    // Degenerate viewport -> zero rect
    fit = CMAspectFitRect(CGSizeMake(0, 834), CGSizeMake(1920, 1080));
    CHECK_TRUE(CGRectIsEmpty(fit));
}

static void test_safe_area(void) {
    CGRect vp = CGRectMake(0.0, 0.0, 1112.0, 626.0);

    // Default 16:9 / 90% with 16:9 video: visible 1112x625.5 -> 1000.8 x 562.95
    CGRect r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 90.0f);
    CHECK_NEAR(r.size.width, 1000.8, 1e-3);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);
    CHECK_NEAR(r.origin.x, 55.6, 1e-3);
    CHECK_NEAR(r.origin.y, 31.525, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    // 2.39:1 video in 16:9 viewport: visible 1112x(1112/2.39=465.27) -> base 16:9
    // 827.15x465.27 -> x0.9 744.44x418.74 centered (contract rounds to ~744.5x418.8)
    {
        double visH = 1112.0 / 2.39;
        double baseW = visH * (16.0 / 9.0);
        r = CMSafeAreaRect(vp, CGSizeMake(2390, 1000), 16, 9, 90.0f);
        CHECK_NEAR(r.size.width, baseW * 0.9, 1e-3);
        CHECK_NEAR(r.size.height, visH * 0.9, 1e-3);
        CHECK_NEAR(r.origin.x, (1112.0 - baseW * 0.9) * 0.5, 1e-3);
        CHECK_NEAR(r.origin.y, (626.0 - visH * 0.9) * 0.5, 1e-3);
    }
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    // Follow picture (num=0, den=1): base = visible rect -> visible * 0.9
    r = CMSafeAreaRect(vp, CGSizeMake(2390, 1000), 0, 1, 90.0f);
    CHECK_NEAR(r.size.width, 1112.0 * 0.9, 1e-3);
    CHECK_NEAR(r.size.height, (1112.0 / 2.39) * 0.9, 1e-3);
    CHECK_NEAR(r.origin.x, 55.6, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    // Width 50% / 100% boundaries
    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 50.0f);
    CHECK_RECT(r, 278.0, 156.625, 556.0, 312.75);
    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 100.0f);
    CHECK_RECT(r, 0.0, 0.25, 1112.0, 625.5);

    // Out-of-range width clamped 50..100
    CGRect rLow = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 10.0f);
    CGRect r50  = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 50.0f);
    CHECK_NEAR(rLow.size.width, r50.size.width, 1e-4);
    CHECK_NEAR(rLow.size.height, r50.size.height, 1e-4);
    CGRect rHigh = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 150.0f);
    CGRect r100 = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, 100.0f);
    CHECK_NEAR(rHigh.size.width, r100.size.width, 1e-4);
    CHECK_NEAR(rHigh.size.height, r100.size.height, 1e-4);

    // Presets on 16:9 video: 4:3, 1:1, 9:16, 2.39:1, custom 5:4
    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 4, 3, 90.0f);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);
    CHECK_NEAR(r.size.width, 625.5 * (4.0 / 3.0) * 0.9, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 1, 1, 90.0f);
    CHECK_NEAR(r.size.width, 562.95, 1e-3);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 9, 16, 90.0f);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);
    CHECK_NEAR(r.size.width, 625.5 * (9.0 / 16.0) * 0.9, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);

    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 239, 100, 90.0f);
    CHECK_NEAR(r.size.width, 1000.8, 1e-3);
    CHECK_NEAR(r.size.height, (1112.0 / 2.39) * 0.9, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 5, 4, 90.0f);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);
    CHECK_NEAR(r.size.width, 625.5 * 1.25 * 0.9, 1e-3);

    // 9:16 video in 16:9 viewport, 16:9 safe area: visible 352.125x626 -> base 352.125x198.07 -> x0.9
    r = CMSafeAreaRect(vp, CGSizeMake(1080, 1920), 16, 9, 90.0f);
    CHECK_NEAR(r.size.width, 352.125 * 0.9, 1e-3);
    CHECK_NEAR(r.size.height, (352.125 * 9.0 / 16.0) * 0.9, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 313.0, 1e-3);

    // Unknown video size -> visible = viewport; default 16:9/90% in 1112x626 -> base 1112x625.5
    r = CMSafeAreaRect(vp, CGSizeZero, 16, 9, 90.0f);
    CHECK_NEAR(r.size.width, 1112.0 * 0.9, 1e-3);
    CHECK_NEAR(r.size.height, (1112.0 * 9.0 / 16.0) * 0.9, 1e-3);

    // Invalid spec normalization: num < 0 -> 0 (follow), den <= 0 -> 1, NaN width -> 90
    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), -5, 9, 90.0f);
    CHECK_NEAR(r.size.width, 1112.0 * 0.9, 1e-3);
    CHECK_NEAR(r.size.height, 625.5 * 0.9, 1e-3);
    // den <= 0 -> 1: aspect 16:1 inside visible 1112x625.5 -> width 1112, height 69.5
    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 0, 90.0f);
    CHECK_NEAR(r.size.width, 1112.0 * 0.9, 1e-3);
    CHECK_NEAR(r.size.height, (1112.0 / 16.0) * 0.9, 1e-3);
    r = CMSafeAreaRect(vp, CGSizeMake(1920, 1080), 16, 9, NAN);
    CHECK_NEAR(r.size.width, 1000.8, 1e-3);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);

    // Clean full-screen viewport 1112x834: 16:9 video, safe 16:9/90 -> 1000.8 x 562.95 centered in 1112x834
    CGRect full = CGRectMake(0.0, 0.0, 1112.0, 834.0);
    r = CMSafeAreaRect(full, CGSizeMake(1920, 1080), 16, 9, 90.0f);
    CHECK_NEAR(r.size.width, 1000.8, 1e-3);
    CHECK_NEAR(r.size.height, 562.95, 1e-3);
    CHECK_NEAR(CGRectGetMidX(r), 556.0, 1e-3);
    CHECK_NEAR(CGRectGetMidY(r), 417.0, 1e-3);

    // Normalize helper directly
    int32_t num = -3, den = 0;
    float pct = 10.0f;
    CMGuideNormalizeSafeAreaSpec(&num, &den, &pct);
    CHECK_TRUE(num == 0);
    CHECK_TRUE(den == 1);
    CHECK_NEAR(pct, 50.0f, 1e-6);
    num = 16; den = 9; pct = 150.0f;
    CMGuideNormalizeSafeAreaSpec(&num, &den, &pct);
    CHECK_NEAR(pct, 100.0f, 1e-6);
}

static void test_uv_transform(void) {
    float m[16];
    float u, v;

    // Exact 16:9 video in exact 16:9 viewport: identity
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 0, false, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], 1.0f, 1e-6);
    CHECK_NEAR(m[5], 1.0f, 1e-6);
    CHECK_NEAR(m[10], 1.0f, 1e-6);
    CHECK_NEAR(m[15], 1.0f, 1e-6);
    apply_uv(m, 0.0f, 0.0f, &u, &v);
    CHECK_NEAR(u, 0.0f, 1e-6);
    CHECK_NEAR(v, 0.0f, 1e-6);
    apply_uv(m, 1.0f, 1.0f, &u, &v);
    CHECK_NEAR(u, 1.0f, 1e-6);
    CHECK_NEAR(v, 1.0f, 1e-6);

    // Normal 1112x626 viewport: fitY = (16/9)/(1112/626) ~= 1.0008 (0.25pt letterbox)
    CMBuildUVTransformColumns(m, 1920, 1080, 1112, 626, 0, false, false, 1.0f, 0.0f, 0.0f);
    double fitY = (16.0 / 9.0) / (1112.0 / 626.0);
    CHECK_NEAR(m[0], 1.0f, 1e-6);
    CHECK_NEAR(m[5], fitY, 1e-6);
    apply_uv(m, 0.5f, 0.5f, &u, &v);
    CHECK_NEAR(u, 0.5f, 1e-6);
    CHECK_NEAR(v, 0.5f, 1e-6);

    // Clean full-screen 1112x834 contain: 16:9 video -> fitY = 4/3, visible height 625.5 (bars 104.25)
    CMBuildUVTransformColumns(m, 1920, 1080, 1112, 834, 0, false, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], 1.0f, 1e-6);
    CHECK_NEAR(m[5], 4.0 / 3.0, 1e-5);
    apply_uv(m, 0.5f, 1.0f, &u, &v); // top edge -> outside video (letterbox)
    CHECK_NEAR(u, 0.5f, 1e-6);
    CHECK_TRUE(v > 1.0f);
    CHECK_NEAR(v, 0.5 + 0.5 * (4.0 / 3.0), 1e-5);
    apply_uv(m, 0.5f, 0.0f, &u, &v);
    CHECK_TRUE(v < 0.0f);
    // Visible video vertical span in screen uv: [0.5 - 0.5/fitY, 0.5 + 0.5/fitY] -> height fraction 1/fitY
    CHECK_NEAR(834.0 / (4.0 / 3.0), 625.5, 1e-4);

    // Clean full-screen 1112x834 contain: 2.39:1 video -> fitY = 2.39 / (4/3) = 1.7925, visible 465.30
    CMBuildUVTransformColumns(m, 2390, 1000, 1112, 834, 0, false, false, 1.0f, 0.0f, 0.0f);
    double fit239 = 2.39 / (1112.0 / 834.0);
    CHECK_NEAR(m[5], fit239, 1e-5);
    CHECK_NEAR(834.0 / fit239, 465.272, 1e-3);

    // Clean full-screen 1000x600 contain: 16:9 -> fitY = (16/9)/(1000/600) = 1.066667
    CMBuildUVTransformColumns(m, 1920, 1080, 1000, 600, 0, false, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[5], (16.0 / 9.0) / (1000.0 / 600.0), 1e-5);
    CHECK_NEAR(600.0 / m[5], 562.5, 1e-3);

    // 9:16 video in 1112x834: fitX = (1112/834)/(9/16) ~= 2.37037, fitY = 1, visible width 469.125
    CMBuildUVTransformColumns(m, 1080, 1920, 1112, 834, 0, false, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], (1112.0 / 834.0) / (1080.0 / 1920.0), 1e-5);
    CHECK_NEAR(m[5], 1.0f, 1e-6);
    CHECK_NEAR(1112.0 / m[0], 469.125, 1e-3);

    // 4:3 video in 1000x600: fitX = 1.25, visible width 800
    CMBuildUVTransformColumns(m, 1440, 1080, 1000, 600, 0, false, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], 1.25f, 1e-5);
    CHECK_NEAR(m[5], 1.0f, 1e-6);

    // Rotation 180: negates x and y
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 180, false, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], -1.0f, 1e-5);
    CHECK_NEAR(m[5], -1.0f, 1e-5);
    apply_uv(m, 0.0f, 0.0f, &u, &v);
    CHECK_NEAR(u, 1.0f, 1e-5);
    CHECK_NEAR(v, 1.0f, 1e-5);

    // Mirror horizontal / flip vertical
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 0, true, false, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], -1.0f, 1e-6);
    CHECK_NEAR(m[5], 1.0f, 1e-6);
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 0, false, true, 1.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], 1.0f, 1e-6);
    CHECK_NEAR(m[5], -1.0f, 1e-6);

    // Rotation 90: swap axes (portrait video in landscape viewport -> visible width 506.25)
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 90, false, false, 1.0f, 0.0f, 0.0f);
    double fit90x = (1600.0 / 900.0) / (1080.0 / 1920.0);
    CHECK_NEAR(m[0], 0.0f, 1e-5);
    CHECK_NEAR(m[1], fit90x, 1e-4);
    CHECK_NEAR(m[4], -1.0f, 1e-5);
    CHECK_NEAR(m[5], 0.0f, 1e-5);
    CHECK_NEAR(1600.0 / fit90x, 506.25, 1e-3);

    // Zoom 2 + pan: center maps to pan offset, scale halves
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 0, false, false, 2.0f, 0.1f, -0.2f);
    CHECK_NEAR(m[0], 0.5f, 1e-6);
    CHECK_NEAR(m[5], 0.5f, 1e-6);
    CHECK_NEAR(m[12], 0.1f, 1e-6);
    CHECK_NEAR(m[13], -0.2f, 1e-6);
    apply_uv(m, 0.5f, 0.5f, &u, &v);
    CHECK_NEAR(u, 0.6f, 1e-6);
    CHECK_NEAR(v, 0.3f, 1e-6);

    // Zoom clamped to 1..4
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 0, false, false, 0.25f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], 1.0f, 1e-6);
    CMBuildUVTransformColumns(m, 1920, 1080, 1600, 900, 0, false, false, 99.0f, 0.0f, 0.0f);
    CHECK_NEAR(m[0], 0.25f, 1e-6);
    CHECK_NEAR(m[5], 0.25f, 1e-6);
}

int main(void) {
    test_aspect_fit();
    test_safe_area();
    test_uv_transform();
    printf("test_guide_math: %d checks, %d failures\n", gChecks, gFailures);
    if (gFailures != 0) {
        fprintf(stderr, "FAILED: %d check(s) failed\n", gFailures);
        return 1;
    }
    printf("PASS\n");
    return 0;
}
