//
//  CMMetalRenderer.h
//  CineMonitor
//
//  Zero-copy CVMetalTextureCache + Metal 1.2 single-pass cinema monitor renderer.
//  Compatible with iOS 10.3.3 (A10X Fusion, ProMotion 120Hz).
//

#import <Foundation/Foundation.h>
#import <UIKit/UIKit.h>
#import <QuartzCore/CAMetalLayer.h>
#import <CoreVideo/CoreVideo.h>
#import "CMRenderConfig.h"
#import "CMCleanFeedConfig.h"

NS_ASSUME_NONNULL_BEGIN

@class CMMetalRenderer;

@protocol CMMetalRendererScopeDelegate <NSObject>
@optional
/// Called on main queue at up to 30Hz when Histogram scope is active.
/// bins contains 1024 uint32_t values: [0..255]=R, [256..511]=G, [512..767]=B, [768..1023]=Luma.
- (void)metalRenderer:(CMMetalRenderer *)renderer didUpdateHistogramBins:(const uint32_t *)bins;

/// Called on main queue at up to 30Hz when Luma Waveform scope is active.
/// grid contains 256*128 uint32_t density counts (row 0 = 0 IRE, row 127 = 100 IRE).
- (void)metalRenderer:(CMMetalRenderer *)renderer didUpdateWaveformGrid:(const uint32_t *)grid;
@end

@interface CMMetalRenderer : NSObject

@property (nonatomic, weak, nullable) id<CMMetalRendererScopeDelegate> scopeDelegate;
/// Setting this property animates P2-2 shader fades (180ms peaking mix / 220ms reveal /
/// 160ms false-color & zebra, 120ms fade-out). Use -setConfig:animated: with NO to snap
/// (e.g. when entering clean feed, P1-9).
@property (nonatomic, assign) CMRenderConfig config;
@property (nonatomic, copy, readonly, nullable) NSString *loadedLUTName;
@property (nonatomic, readonly) BOOL isReady;
@property (nonatomic, readonly, nullable) NSError *initializationError;
@property (nonatomic, readonly) double lastRenderDurationMs;
@property (nonatomic, readonly) double averageRenderDurationMs;
/// YES while P2-2 shader effect fades are still running.
@property (nonatomic, readonly) BOOL isShaderAnimationRunning;

/// Initialize renderer bound to a CAMetalLayer.
- (instancetype)initWithMetalLayer:(CAMetalLayer *)metalLayer;

/// Update drawableSize when container bounds change (call from layoutSubviews).
/// Rendering stays AspectFit/contain for any viewport (normal 16:9 or full-screen clean feed);
/// it never crops.
- (void)updateDrawableSize:(CGSize)boundsSize contentScale:(CGFloat)scale;

/// Update render config. `animated == NO` snaps all P2-2 shader fades to their target
/// immediately instead of animating (contract P1-9 clean feed enter).
- (void)setConfig:(CMRenderConfig)config animated:(BOOL)animated;

/// Snap all running P2-2 shader fades to their current target and clear latched FX flags.
- (void)snapShaderAnimations;

/// P1-9 clean-feed config: disables peaking / zebra / false color / frame-guide matte /
/// thirds / center cross / safe area / scopes while keeping LUT and picture transform
/// (rotation / mirror / flip / zoom / pan). Does not mutate the passed config.
+ (CMRenderConfig)cleanFeedConfigFromConfig:(CMRenderConfig)config;

/// Push a decoded NV12 CVPixelBufferRef for zero-copy GPU presentation.
/// Thread-safe; retains buffer until render completes.
- (void)renderPixelBuffer:(CVPixelBufferRef)pixelBuffer;

/// Push a decoded 3-plane YUV420P frame (e.g. FFmpeg HEVC NEON output) directly
/// into persistent Metal R8Unorm textures without CPU UV interleaving or color conversion.
/// Synchronous upload on caller's decoder thread (pointers only need to stay valid during this call).
- (void)pushYUV420PPlaneY:(const uint8_t *)y
                  strideY:(int)sy
                   planeU:(const uint8_t *)u
                  strideU:(int)su
                   planeV:(const uint8_t *)v
                  strideV:(int)sv
                    width:(int)w
                   height:(int)h;

/// Re-render the most recent frame (or standby pattern) with updated CMRenderConfig.
- (void)renderCurrentFrame;

/// Parse and load a standard .cube 3D LUT file (17^3 or 33^3) into a 3D Metal texture.
- (BOOL)loadCubeLUTAtPath:(NSString *)filePath error:(NSError * _Nullable * _Nullable)error;

/// Unload current 3D LUT.
- (void)clearLUT;

/// Release cached CVPixelBuffer and flush texture cache.
- (void)resetVideoFrame;

/// Release transient GPU textures, cached frame and shader animation clock
/// (call when entering background, disconnecting, or pausing monitor).
- (void)releaseTransientResources;

@end

NS_ASSUME_NONNULL_END
