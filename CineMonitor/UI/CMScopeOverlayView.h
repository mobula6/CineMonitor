//
//  CMScopeOverlayView.h
//  CineMonitor
//
//  Vector CAShapeLayer frame guides / False Color IRE legend,
//  draggable real-time Histogram & Luma Waveform scope window, and Focus Zoom PiP.
//

#import <UIKit/UIKit.h>
#import "../Render/CMRenderConfig.h"

NS_ASSUME_NONNULL_BEGIN

@interface CMScopeOverlayView : UIView

/// Current video frame size in pixels (e.g. 1920x1080), set by the view controller when
/// camera state updates. CGSizeZero when unknown -> safe area falls back to viewport size.
/// P1-11 / contract §1.4: the safe area is always computed from the AspectFit visible
/// video rect (black bars excluded), never from the raw viewport rect.
@property (nonatomic, assign) CGSize videoSize;
/// Usable space below the picture for scopes only. Guides stay in picture coordinates.
@property (nonatomic, assign) CGFloat scopeGutter;

/// Update frame guides, false color legend, zoom PiP, and scope visibility.
- (void)applyRenderConfig:(CMRenderConfig)config;
- (void)updateViewport:(CMRenderConfig)config;

/// Feed 1024-element histogram bins ([0..255]=R, [256..511]=G, [512..767]=B, [768..1023]=Luma).
- (void)updateHistogramBins:(const uint32_t *)bins rgbMode:(BOOL)rgbMode;

/// Feed 256x128 luma waveform density grid (row 0 = 0 IRE, row 127 = 100 IRE).
- (void)updateWaveformGrid:(const uint32_t *)grid;

/// Show or hide the gentle "Switching Preview FPS..." banner (distinct from reconnect frozen banner).
- (void)setSwitchingPreviewFPS:(BOOL)switching;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
