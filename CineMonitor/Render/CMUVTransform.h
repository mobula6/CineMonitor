//
//  CMUVTransform.h
//  CineMonitor
//
//  Pure C99 column-major UV transform builder shared by CMMetalRenderer and
//  tools/test_guide_math.c (P1-9 contain/AspectFit regression tests).
//

#ifndef CMUVTransform_h
#define CMUVTransform_h

#include <math.h>
#include <stdbool.h>

// Builds the 4x4 (column-major, 16 floats) UV transform used by the vertex shader:
//   videoUV = M * (uv - 0.5) + 0.5
// Semantics (kept identical to the pre-v0.4.5 ObjC implementation):
//   1) AspectFit (contain) scaling of non-16:9 inputs -> black bars, never cropped.
//   2) Zoom clamp 1..4, mirror / flip sign flip.
//   3) Rotation around viewport center.
//   4) Pan offset added in NDC after rotation/scale/zoom.
static inline void CMBuildUVTransformColumns(float outColumns[16],
                                             float videoW,
                                             float videoH,
                                             float viewW,
                                             float viewH,
                                             int rotationDegrees,
                                             bool mirrorHorizontal,
                                             bool flipVertical,
                                             float zoomScale,
                                             float panX,
                                             float panY) {
    bool swapAxes = (rotationDegrees == 90 || rotationDegrees == 270);
    float effVideoW = swapAxes ? videoH : videoW;
    float effVideoH = swapAxes ? videoW : videoH;
    float videoAspect = (effVideoH > 0.0f) ? (effVideoW / effVideoH) : (16.0f / 9.0f);
    float viewAspect = (viewH > 0.0f) ? (viewW / viewH) : (16.0f / 9.0f);

    float fitX = 1.0f;
    float fitY = 1.0f;
    if (viewAspect > videoAspect) {
        fitX = viewAspect / videoAspect;
    } else if (viewAspect < videoAspect) {
        fitY = videoAspect / viewAspect;
    }

    float zoom = fmaxf(1.0f, fminf(4.0f, zoomScale));
    float invZoom = 1.0f / zoom;
    float sx = fitX * invZoom * (mirrorHorizontal ? -1.0f : 1.0f);
    float sy = fitY * invZoom * (flipVertical ? -1.0f : 1.0f);

    float rad = (float)rotationDegrees * 0.01745329251994329577f; // pi / 180
    float c = cosf(rad);
    float s = sinf(rad);

    // Column-major layout: columns 0..3
    outColumns[0]  = c * sx;   outColumns[1]  = s * sx;   outColumns[2]  = 0.0f; outColumns[3]  = 0.0f;
    outColumns[4]  = -s * sy;  outColumns[5]  = c * sy;   outColumns[6]  = 0.0f; outColumns[7]  = 0.0f;
    outColumns[8]  = 0.0f;     outColumns[9]  = 0.0f;     outColumns[10] = 1.0f; outColumns[11] = 0.0f;
    outColumns[12] = panX;     outColumns[13] = panY;     outColumns[14] = 0.0f; outColumns[15] = 1.0f;
}

#endif /* CMUVTransform_h */
