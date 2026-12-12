//
//  CMVideoDecoder.h
//  CineMonitor - Dual-Engine Video Decoder (iOS 10.3.3 ARM64)
//
//  Engine 1 (H.264): Apple VideoToolbox VTDecompressionSession hardware decoder
//    - videoDecoderSpecification = NULL (iOS 10.3.3 default HW decode).
//    - Outputs NV12 CVPixelBufferRef (kCVPixelBufferMetalCompatibilityKey = @YES) -> frameHandler.
//  Engine 2 (HEVC / H.265): Built-in minimal FFmpeg libavcodec HEVC ARM64 NEON decoder
//    - Required for iPhone 13 Remote Camera (HEVC Main 8-bit 1080p30) on iOS 10.3.3
//      where VideoToolbox exposes no HEVC hardware decode API.
//    - thread_count = 3 (A10X 3 Hurricane cores), AV_CODEC_FLAG_LOW_DELAY, zero swscale.
//    - Outputs 3-plane YUV420P pointers directly -> yuv420pFrameHandler (for Metal R8Unorm upload).
//

#import <Foundation/Foundation.h>
#import <CoreVideo/CoreVideo.h>
#import "CMMediaTypes.h"

NS_ASSUME_NONNULL_BEGIN

@interface CMVideoDecoder : NSObject

/// Called for VideoToolbox H.264 NV12 zero-copy frames.
@property (nonatomic, copy, nullable) CMVideoFrameHandler frameHandler;

/// Called for FFmpeg HEVC NEON 3-plane YUV420P frames (zero swscale / zero CPU copy).
@property (nonatomic, copy, nullable) CMYUV420PFrameHandler yuv420pFrameHandler;

/// Called when a decoded HEVC frame has corruption flags and is suppressed (caller may send PLI).
@property (nonatomic, copy, nullable) void (^corruptFrameHandler)(void);

@property (nonatomic, readonly) CMMediaVideoCodec activeCodec;
@property (nonatomic, readonly) uint32_t videoWidth;
@property (nonatomic, readonly) uint32_t videoHeight;

/// Configure or reconfigure H.264 VideoToolbox session from raw SPS & PPS NAL units.
- (BOOL)configureH264WithSPS:(const uint8_t *)sps
                   spsLength:(size_t)spsLength
                         PPS:(const uint8_t *)pps
                   ppsLength:(size_t)ppsLength;

/// Decode a single H.264 Access Unit in AVCC format (4-byte big-endian length prefixed NALUs).
- (BOOL)decodeH264AVCCData:(const uint8_t *)avccData
                    length:(size_t)length
                     ptsUs:(uint64_t)ptsUs
                isKeyframe:(BOOL)isKeyframe;

/// Configure built-in FFmpeg HEVC ARM64 NEON low-latency decoder (thread_count=3).
- (BOOL)configureHEVC;

/// Decode a single H.265/HEVC Access Unit in Annex-B format (00 00 00 01 prefixed NALUs).
/// Delivers Y/U/V planes directly to `yuv420pFrameHandler`.
- (BOOL)decodeHEVCAnnexBData:(const uint8_t *)annexBData
                      length:(size_t)length
                       ptsUs:(uint64_t)ptsUs
                  isKeyframe:(BOOL)isKeyframe;

/// Flush pending frames and reset decoder state.
- (void)reset;

/// Tear down VideoToolbox & FFmpeg sessions and release resources.
- (void)invalidate;

@end

NS_ASSUME_NONNULL_END
