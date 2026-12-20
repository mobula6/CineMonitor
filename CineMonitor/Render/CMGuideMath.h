//
//  CMGuideMath.h
//  CineMonitor
//
//  Shared aspect-fit / safe-area geometry (contract §1.4 / §2.1, v0.4.5).
//  Used by CMMetalRenderer (UV transform), CMScopeOverlayView (guide paths)
//  and tools/test_guide_math.c. Pure header-only C so it can be compiled from
//  both Objective-C and plain C99 test programs.
//

#ifndef CMGuideMath_h
#define CMGuideMath_h

#include <CoreGraphics/CoreGraphics.h>
#include <math.h>
#include <stdint.h>

// Normalize a safe-area aspect spec in place (mirrors CMRenderConfigNormalize):
//   num < 0 -> 0 (follow picture); den <= 0 -> 1; widthPercent clamped 50..100.
static inline void CMGuideNormalizeSafeAreaSpec(int32_t *aspectNum,
                                                int32_t *aspectDen,
                                                float *widthPercent) {
    int32_t num = aspectNum ? *aspectNum : 0;
    int32_t den = aspectDen ? *aspectDen : 1;
    float pct = widthPercent ? *widthPercent : 90.0f;
    if (num < 0) num = 0;
    if (den <= 0) den = 1;
    if (!(pct == pct)) pct = 90.0f;
    if (pct < 50.0f) pct = 50.0f;
    if (pct > 100.0f) pct = 100.0f;
    if (aspectNum) *aspectNum = num;
    if (aspectDen) *aspectDen = den;
    if (widthPercent) *widthPercent = pct;
}

// Largest rect with the video's aspect ratio that fits inside `viewport`
// (origin local to viewport at 0,0, centered). Unknown video size -> full viewport.
static inline CGRect CMAspectFitRect(CGSize viewport, CGSize video) {
    if (viewport.width <= 0.0 || viewport.height <= 0.0) return CGRectZero;
    if (video.width <= 0.0 || video.height <= 0.0) {
        return CGRectMake(0.0, 0.0, viewport.width, viewport.height);
    }
    CGFloat viewAspect = viewport.width / viewport.height;
    CGFloat videoAspect = video.width / video.height;
    CGFloat outW = 0.0;
    CGFloat outH = 0.0;
    if (videoAspect > viewAspect) {
        outW = viewport.width;
        outH = outW / videoAspect;
    } else {
        outH = viewport.height;
        outW = outH * videoAspect;
    }
    return CGRectMake((viewport.width - outW) * 0.5,
                      (viewport.height - outH) * 0.5,
                      outW, outH);
}

// Safe-area rectangle per contract §1.4:
//   1) visibleRect = AspectFit(video, viewport) (black bars excluded; unknown video -> viewport)
//   2) baseRect = visibleRect when num == 0, else largest centered rect inside visibleRect
//      with aspect num/den
//   3) result = baseRect scaled about its center by widthPercent / 100 (clamped 50..100)
static inline CGRect CMSafeAreaRect(CGRect viewport,
                                    CGSize videoSize,
                                    int32_t aspectNum,
                                    int32_t aspectDen,
                                    float widthPercent) {
    if (viewport.size.width <= 0.0 || viewport.size.height <= 0.0) return CGRectZero;

    CMGuideNormalizeSafeAreaSpec(&aspectNum, &aspectDen, &widthPercent);

    CGRect localViewport = CGRectMake(viewport.origin.x, viewport.origin.y,
                                      viewport.size.width, viewport.size.height);
    CGRect fit = CMAspectFitRect(viewport.size, videoSize);
    CGRect visible = CGRectOffset(fit, localViewport.origin.x, localViewport.origin.y);

    CGRect base = visible;
    if (aspectNum > 0 && aspectDen > 0 && visible.size.width > 0.0 && visible.size.height > 0.0) {
        CGFloat target = (CGFloat)aspectNum / (CGFloat)aspectDen;
        CGFloat visibleAspect = visible.size.width / visible.size.height;
        CGFloat outW = 0.0;
        CGFloat outH = 0.0;
        if (target > visibleAspect) {
            outW = visible.size.width;
            outH = outW / target;
        } else {
            outH = visible.size.height;
            outW = outH * target;
        }
        base = CGRectMake(CGRectGetMidX(visible) - outW * 0.5,
                          CGRectGetMidY(visible) - outH * 0.5,
                          outW, outH);
    }

    CGFloat scale = (CGFloat)widthPercent / 100.0f;
    CGFloat resultW = base.size.width * scale;
    CGFloat resultH = base.size.height * scale;
    return CGRectMake(CGRectGetMidX(base) - resultW * 0.5,
                      CGRectGetMidY(base) - resultH * 0.5,
                      resultW, resultH);
}

#endif /* CMGuideMath_h */
