//
//  CMVideoDecoder.m
//  CineMonitor - Dual-Engine Video Decoder (VideoToolbox H.264 + FFmpeg NEON HEVC)
//

#import "CMVideoDecoder.h"
#import <VideoToolbox/VideoToolbox.h>
#import <CoreMedia/CoreMedia.h>
#include <mach/mach_time.h>
#include <stdatomic.h>
#include <stdlib.h>

static double cm_dec_now_ms_f(void) {
    static mach_timebase_info_data_t tb = {0, 0};
    if (tb.denom == 0) {
        mach_timebase_info(&tb);
    }
    return ((double)mach_absolute_time() * (double)tb.numer / (double)tb.denom) / 1e6;
}

static int cm_cmp_double(const void *a, const void *b) {
    double da = *(const double *)a;
    double db = *(const double *)b;
    return (da > db) - (da < db);
}

#if __has_include(<libavcodec/avcodec.h>)
#define CM_HAS_FFMPEG_HEVC 1
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/pixfmt.h>
#else
#define CM_HAS_FFMPEG_HEVC 0
#endif

typedef struct {
    uint64_t ptsUs;
} CMDecodeFrameContext;

static void CMVideoDecoderOutputCallback(void *decompressionOutputRefCon,
                                         void *sourceFrameRefCon,
                                         OSStatus status,
                                         VTDecodeInfoFlags infoFlags,
                                         CVImageBufferRef imageBuffer,
                                         CMTime presentationTimeStamp,
                                         CMTime presentationDuration) {
    (void)presentationTimeStamp;
    (void)presentationDuration;

    CMDecodeFrameContext *frameCtx = (CMDecodeFrameContext *)sourceFrameRefCon;
    uint64_t ptsUs = frameCtx ? frameCtx->ptsUs : 0;
    if (frameCtx) {
        free(frameCtx);
    }

    if (status != noErr || !imageBuffer || (infoFlags & kVTDecodeInfo_FrameDropped)) {
        return;
    }

    CMVideoDecoder *decoder = (__bridge CMVideoDecoder *)decompressionOutputRefCon;
    CMVideoFrameHandler handler = decoder.frameHandler;
    if (!handler) {
        return;
    }

    uint32_t width  = (uint32_t)CVPixelBufferGetWidth(imageBuffer);
    uint32_t height = (uint32_t)CVPixelBufferGetHeight(imageBuffer);
    handler(imageBuffer, ptsUs, width, height);
}

@interface CMVideoDecoder () {
    // VideoToolbox H.264 state
    VTDecompressionSessionRef _session;
    CMVideoFormatDescriptionRef _formatDesc;
    NSData *_lastSPS;
    NSData *_lastPPS;
    _Atomic bool _needsKeyframe;

    // Rolling 64-frame decode latency ring + exact bucketed counters
    double   _latSamples[64];
    int      _latCount;
    int      _latHead;
    _Atomic uint64_t _framesSent;
    _Atomic uint64_t _framesOut;
    _Atomic uint64_t _framesCorrupt;

#if CM_HAS_FFMPEG_HEVC
    // FFmpeg HEVC ARM64 NEON state
    AVCodecContext *_hevcCtx;
    AVFrame        *_hevcFrame;
    AVPacket       *_hevcPkt;
#endif
}
@property (nonatomic, readwrite) CMMediaVideoCodec activeCodec;
@property (nonatomic, readwrite) uint32_t videoWidth;
@property (nonatomic, readwrite) uint32_t videoHeight;
@end

@implementation CMVideoDecoder

- (instancetype)init {
    self = [super init];
    if (self) {
        _session = NULL;
        _formatDesc = NULL;
        _activeCodec = CMMediaVideoCodecUnknown;
        atomic_init(&_needsKeyframe, true);
        atomic_init(&_framesSent, 0);
        atomic_init(&_framesOut, 0);
        atomic_init(&_framesCorrupt, 0);
        // Production optimal default proven by A10X offline benchmark: 3T | SLICE (60.4 fps, 0 frame queue latency)
        _hevcThreadCount = 3;
        _hevcThreadMode  = CMHEVCThreadModeSliceOnly;

        NSDictionary<NSString *, NSString *> *env = [NSProcessInfo processInfo].environment;
        if (env[@"CM_HEVC_THREADS"].length > 0) {
            int t = env[@"CM_HEVC_THREADS"].intValue;
            if (t >= 1 && t <= 4) _hevcThreadCount = t;
        }
        NSString *modeStr = env[@"CM_HEVC_THREAD_MODE"].lowercaseString;
        if ([modeStr isEqualToString:@"frame"])           _hevcThreadMode = CMHEVCThreadModeFrameOnly;
        else if ([modeStr isEqualToString:@"slice"])      _hevcThreadMode = CMHEVCThreadModeSliceOnly;
        else if ([modeStr isEqualToString:@"frame+slice"]) _hevcThreadMode = CMHEVCThreadModeFrameAndSlice;
#if CM_HAS_FFMPEG_HEVC
        _hevcCtx = NULL;
        _hevcFrame = NULL;
        _hevcPkt = NULL;
#endif
    }
    return self;
}

- (void)dealloc {
    [self invalidate];
}

- (void)destroyVTSession {
    if (_session) {
        VTDecompressionSessionWaitForAsynchronousFrames(_session);
        VTDecompressionSessionInvalidate(_session);
        CFRelease(_session);
        _session = NULL;
    }
    if (_formatDesc) {
        CFRelease(_formatDesc);
        _formatDesc = NULL;
    }
}

- (void)destroyHEVCDecoder {
#if CM_HAS_FFMPEG_HEVC
    if (_hevcPkt) {
        av_packet_free(&_hevcPkt);
        _hevcPkt = NULL;
    }
    if (_hevcFrame) {
        av_frame_free(&_hevcFrame);
        _hevcFrame = NULL;
    }
    if (_hevcCtx) {
        avcodec_free_context(&_hevcCtx);
        _hevcCtx = NULL;
    }
#endif
}

// ============================================================================
// Engine 1: VideoToolbox H.264 Hardware Decoder
// ============================================================================

- (BOOL)configureH264WithSPS:(const uint8_t *)sps
                   spsLength:(size_t)spsLength
                         PPS:(const uint8_t *)pps
                   ppsLength:(size_t)ppsLength {
    if (!sps || spsLength == 0 || !pps || ppsLength == 0) {
        return NO;
    }

    NSData *spsData = [NSData dataWithBytes:sps length:spsLength];
    NSData *ppsData = [NSData dataWithBytes:pps length:ppsLength];
    if (_session && _formatDesc &&
        [_lastSPS isEqualToData:spsData] &&
        [_lastPPS isEqualToData:ppsData]) {
        return YES;
    }

    [self destroyVTSession];

    const uint8_t * const paramSetPointers[2] = { sps, pps };
    const size_t paramSetSizes[2] = { spsLength, ppsLength };

    OSStatus status = CMVideoFormatDescriptionCreateFromH264ParameterSets(
        kCFAllocatorDefault,
        2,
        paramSetPointers,
        paramSetSizes,
        4,
        &_formatDesc
    );
    if (status != noErr || !_formatDesc) {
        return NO;
    }

    CMVideoDimensions dims = CMVideoFormatDescriptionGetDimensions(_formatDesc);
    self.videoWidth  = (uint32_t)dims.width;
    self.videoHeight = (uint32_t)dims.height;

    NSDictionary *destAttrs = @{
        (id)kCVPixelBufferPixelFormatTypeKey: @(kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange),
        (id)kCVPixelBufferMetalCompatibilityKey: @YES,
        (id)kCVPixelBufferIOSurfacePropertiesKey: @{}
    };

    VTDecompressionOutputCallbackRecord callbackRecord;
    callbackRecord.decompressionOutputCallback = CMVideoDecoderOutputCallback;
    callbackRecord.decompressionOutputRefCon = (__bridge void *)self;

    // iOS 10.3.3: pass NULL for videoDecoderSpecification (HW H.264 is default)
    status = VTDecompressionSessionCreate(
        kCFAllocatorDefault,
        _formatDesc,
        NULL,
        (__bridge CFDictionaryRef)destAttrs,
        &callbackRecord,
        &_session
    );
    if (status != noErr || !_session) {
        [self destroyVTSession];
        return NO;
    }

    VTSessionSetProperty(_session, kVTDecompressionPropertyKey_RealTime, kCFBooleanTrue);

    _lastSPS = spsData;
    _lastPPS = ppsData;
    self.activeCodec = CMMediaVideoCodecH264;
    _needsKeyframe = YES;
    return YES;
}

- (BOOL)decodeH264AVCCData:(const uint8_t *)avccData
                    length:(size_t)length
                     ptsUs:(uint64_t)ptsUs
                isKeyframe:(BOOL)isKeyframe {
    if (!avccData || length < 5 || !_session || !_formatDesc) {
        return NO;
    }

    if (_needsKeyframe && !isKeyframe) {
        return NO;
    }

    CMBlockBufferRef blockBuffer = NULL;
    OSStatus status = CMBlockBufferCreateWithMemoryBlock(
        kCFAllocatorDefault,
        NULL,
        length,
        kCFAllocatorDefault,
        NULL,
        0,
        length,
        kCMBlockBufferAssureMemoryNowFlag,
        &blockBuffer
    );
    if (status != kCMBlockBufferNoErr || !blockBuffer) {
        return NO;
    }

    status = CMBlockBufferReplaceDataBytes(avccData, blockBuffer, 0, length);
    if (status != kCMBlockBufferNoErr) {
        CFRelease(blockBuffer);
        return NO;
    }

    CMSampleBufferRef sampleBuffer = NULL;
    const size_t sampleSizeArray[1] = { length };
    CMSampleTimingInfo timingInfo;
    timingInfo.duration = kCMTimeInvalid;
    timingInfo.presentationTimeStamp = CMTimeMake((int64_t)ptsUs, 1000000);
    timingInfo.decodeTimeStamp = kCMTimeInvalid;

    status = CMSampleBufferCreateReady(
        kCFAllocatorDefault,
        blockBuffer,
        _formatDesc,
        1,
        1,
        &timingInfo,
        1,
        sampleSizeArray,
        &sampleBuffer
    );
    CFRelease(blockBuffer);

    if (status != noErr || !sampleBuffer) {
        return NO;
    }

    CMDecodeFrameContext *frameCtx = (CMDecodeFrameContext *)malloc(sizeof(CMDecodeFrameContext));
    if (frameCtx) {
        frameCtx->ptsUs = ptsUs;
    }

    VTDecodeInfoFlags infoFlagsOut = 0;
    status = VTDecompressionSessionDecodeFrame(_session, sampleBuffer, 0, frameCtx, &infoFlagsOut);
    CFRelease(sampleBuffer);

    if (status != noErr) {
        if (status == kVTInvalidSessionErr && _lastSPS && _lastPPS) {
            NSData *sps = _lastSPS;
            NSData *pps = _lastPPS;
            [self destroyVTSession];
            [self configureH264WithSPS:sps.bytes spsLength:sps.length PPS:pps.bytes ppsLength:pps.length];
        }
        _needsKeyframe = YES;
        return NO;
    }

    if (isKeyframe) {
        _needsKeyframe = NO;
    }
    return YES;
}

// ============================================================================
// Engine 2: Built-in FFmpeg HEVC ARM64 NEON Low-Latency Decoder
// ============================================================================

- (BOOL)configureHEVC {
#if CM_HAS_FFMPEG_HEVC
    if (_hevcCtx) {
        self.activeCodec = CMMediaVideoCodecHEVC;
        return YES;
    }

    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
    if (!codec) {
        return NO;
    }

    _hevcCtx = avcodec_alloc_context3(codec);
    if (!_hevcCtx) {
        return NO;
    }

    // Tuned for iPad Pro 10.5 A10X Fusion (3 Hurricane cores) + runtime A/B overrides
    int threads = (_hevcThreadCount >= 1 && _hevcThreadCount <= 4) ? _hevcThreadCount : 3;
    _hevcCtx->thread_count = threads;
    if (_hevcThreadMode == CMHEVCThreadModeFrameOnly) {
        _hevcCtx->thread_type = FF_THREAD_FRAME;
    } else if (_hevcThreadMode == CMHEVCThreadModeSliceOnly) {
        _hevcCtx->thread_type = FF_THREAD_SLICE;
    } else {
        _hevcCtx->thread_type = FF_THREAD_SLICE | FF_THREAD_FRAME;
    }
    _hevcCtx->flags          |= AV_CODEC_FLAG_LOW_DELAY;
    _hevcCtx->flags2         |= AV_CODEC_FLAG2_FAST;
    _hevcCtx->err_recognition = AV_EF_CAREFUL;

    if (avcodec_open2(_hevcCtx, codec, NULL) < 0) {
        [self destroyHEVCDecoder];
        return NO;
    }

    _hevcFrame = av_frame_alloc();
    _hevcPkt   = av_packet_alloc();
    if (!_hevcFrame || !_hevcPkt) {
        [self destroyHEVCDecoder];
        return NO;
    }

    self.activeCodec = CMMediaVideoCodecHEVC;
    _needsKeyframe = YES;
    return YES;
#else
    return NO;
#endif
}

- (BOOL)decodeHEVCAnnexBData:(const uint8_t *)annexBData
                      length:(size_t)length
                       ptsUs:(uint64_t)ptsUs
                  isKeyframe:(BOOL)isKeyframe {
#if CM_HAS_FFMPEG_HEVC
    if (!annexBData || length < 4) {
        return NO;
    }
    if (!_hevcCtx && ![self configureHEVC]) {
        return NO;
    }
    if (atomic_load_explicit(&_needsKeyframe, memory_order_relaxed) && !isKeyframe) {
        return NO;
    }

    av_packet_unref(_hevcPkt);
    if (av_new_packet(_hevcPkt, (int)length) != 0) {
        return NO;
    }
    memcpy(_hevcPkt->data, annexBData, length);
    _hevcPkt->pts = (int64_t)ptsUs;

    double t0 = cm_dec_now_ms_f();
    atomic_fetch_add_explicit(&_framesSent, 1, memory_order_relaxed);
    int ret = avcodec_send_packet(_hevcCtx, _hevcPkt);
    av_packet_unref(_hevcPkt);
    if (ret < 0) {
        return NO;
    }

    BOOL emitted = NO;
    while (ret >= 0) {
        ret = avcodec_receive_frame(_hevcCtx, _hevcFrame);
        if (ret == AVERROR(EAGAIN) || ret == AVERROR_EOF) {
            break;
        }
        if (ret < 0) {
            return NO;
        }

        BOOL isCorrupt = ((_hevcFrame->flags & AV_FRAME_FLAG_CORRUPT) != 0) ||
                         (_hevcFrame->decode_error_flags != 0);
        if (isCorrupt) {
            av_frame_unref(_hevcFrame);
            atomic_fetch_add_explicit(&_framesCorrupt, 1, memory_order_relaxed);
            atomic_store_explicit(&_needsKeyframe, true, memory_order_relaxed);
            if (self.corruptFrameHandler) {
                self.corruptFrameHandler();
            }
            continue;
        }

        if (_hevcFrame->format == AV_PIX_FMT_YUV420P ||
            _hevcFrame->format == AV_PIX_FMT_YUVJ420P) {
            self.videoWidth  = (uint32_t)_hevcFrame->width;
            self.videoHeight = (uint32_t)_hevcFrame->height;

            double dtMs = cm_dec_now_ms_f() - t0;
            _latSamples[_latHead] = dtMs;
            _latHead = (_latHead + 1) & 63;
            if (_latCount < 64) _latCount++;
            atomic_fetch_add_explicit(&_framesOut, 1, memory_order_relaxed);

            CMYUV420PFrameHandler handler = self.yuv420pFrameHandler;
            if (handler && _hevcFrame->data[0] && _hevcFrame->data[1] && _hevcFrame->data[2]) {
                uint64_t outPts = (_hevcFrame->pts != AV_NOPTS_VALUE) ? (uint64_t)_hevcFrame->pts : ptsUs;
                handler(_hevcFrame->data[0], _hevcFrame->linesize[0],
                        _hevcFrame->data[1], _hevcFrame->linesize[1],
                        _hevcFrame->data[2], _hevcFrame->linesize[2],
                        _hevcFrame->width, _hevcFrame->height,
                        outPts);
                emitted = YES;
            }
        }
        av_frame_unref(_hevcFrame);
    }

    if (isKeyframe) {
        atomic_store_explicit(&_needsKeyframe, false, memory_order_relaxed);
    }
    return emitted;
#else
    (void)annexBData;
    (void)length;
    (void)ptsUs;
    (void)isKeyframe;
    return NO;
#endif
}

- (void)markNeedsKeyframe {
    atomic_store_explicit(&_needsKeyframe, true, memory_order_relaxed);
}

- (void)getDecodeStatsSent:(uint64_t * _Nullable)outSent
                       out:(uint64_t * _Nullable)outEmitted
                   corrupt:(uint64_t * _Nullable)outCorrupt
                     avgMs:(double * _Nullable)outAvgMs
                     p95Ms:(double * _Nullable)outP95Ms
                     maxMs:(double * _Nullable)outMaxMs {
    if (outSent)    *outSent    = atomic_load_explicit(&_framesSent, memory_order_relaxed);
    if (outEmitted) *outEmitted = atomic_load_explicit(&_framesOut, memory_order_relaxed);
    if (outCorrupt) *outCorrupt = atomic_load_explicit(&_framesCorrupt, memory_order_relaxed);

    int n = _latCount;
    if (n <= 0) {
        if (outAvgMs) *outAvgMs = 0.0;
        if (outP95Ms) *outP95Ms = 0.0;
        if (outMaxMs) *outMaxMs = 0.0;
        return;
    }
    double tmp[64];
    double sum = 0.0;
    for (int i = 0; i < n; i++) {
        tmp[i] = _latSamples[i];
        sum += tmp[i];
    }
    qsort(tmp, (size_t)n, sizeof(double), cm_cmp_double);
    int p95Idx = (int)((n - 1) * 0.95);
    if (outAvgMs) *outAvgMs = sum / (double)n;
    if (outP95Ms) *outP95Ms = tmp[p95Idx];
    if (outMaxMs) *outMaxMs = tmp[n - 1];
}

- (void)reset {
    atomic_store_explicit(&_needsKeyframe, true, memory_order_relaxed);
    if (_session) {
        VTDecompressionSessionWaitForAsynchronousFrames(_session);
    }
#if CM_HAS_FFMPEG_HEVC
    if (_hevcCtx) {
        avcodec_flush_buffers(_hevcCtx);
    }
#endif
}

- (void)invalidate {
    [self destroyVTSession];
    [self destroyHEVCDecoder];
    _lastSPS = nil;
    _lastPPS = nil;
    _needsKeyframe = YES;
    self.activeCodec = CMMediaVideoCodecUnknown;
}

@end
