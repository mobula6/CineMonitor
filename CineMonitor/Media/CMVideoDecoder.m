//
//  CMVideoDecoder.m
//  CineMonitor - Dual-Engine Video Decoder (VideoToolbox H.264 + FFmpeg NEON HEVC)
//

#import "CMVideoDecoder.h"
#import <VideoToolbox/VideoToolbox.h>
#import <CoreMedia/CoreMedia.h>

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
    BOOL _needsKeyframe;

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
        _needsKeyframe = YES;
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

    // Tuned for iPad Pro 10.5 A10X Fusion (3 Hurricane cores) + minimum latency
    _hevcCtx->thread_count    = 3;
    _hevcCtx->thread_type     = FF_THREAD_SLICE | FF_THREAD_FRAME;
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
    if (_needsKeyframe && !isKeyframe) {
        return NO;
    }

    av_packet_unref(_hevcPkt);
    if (av_new_packet(_hevcPkt, (int)length) != 0) {
        return NO;
    }
    memcpy(_hevcPkt->data, annexBData, length);
    _hevcPkt->pts = (int64_t)ptsUs;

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
            _needsKeyframe = YES;
            if (self.corruptFrameHandler) {
                self.corruptFrameHandler();
            }
            continue;
        }

        if (_hevcFrame->format == AV_PIX_FMT_YUV420P ||
            _hevcFrame->format == AV_PIX_FMT_YUVJ420P) {
            self.videoWidth  = (uint32_t)_hevcFrame->width;
            self.videoHeight = (uint32_t)_hevcFrame->height;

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
        _needsKeyframe = NO;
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

- (void)reset {
    _needsKeyframe = YES;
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
