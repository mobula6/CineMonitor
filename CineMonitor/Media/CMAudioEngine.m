//
//  CMAudioEngine.m
//  CineMonitor - Low-Latency Opus Decoder + AudioUnit RemoteIO + vDSP Peak/RMS Metering
//

#import "CMAudioEngine.h"
#import <AVFoundation/AVFoundation.h>
#import <AudioUnit/AudioUnit.h>
#import <Accelerate/Accelerate.h>
#include <stdatomic.h>
#include <math.h>
#include <mach/mach_time.h>

#if __has_include(<opus/opus.h>)
#include <opus/opus.h>
#define CM_HAS_LIBOPUS 1
#else
#define CM_HAS_LIBOPUS 0
#endif

// Power-of-two frame capacity for lock-free SPSC ring buffer (16384 stereo frames = ~341ms @ 48kHz)
#define CM_AUDIO_RING_FRAMES     16384
#define CM_AUDIO_RING_MASK       (CM_AUDIO_RING_FRAMES - 1)
#define CM_AUDIO_MAX_DECODE_FRM  5760   // Max Opus packet duration (120ms @ 48kHz)
#define CM_AUDIO_TARGET_MS       30     // Target watermark: 30ms
#define CM_AUDIO_HIGH_WATER_MS   65     // Begin gentle catchup
#define CM_AUDIO_MAX_WATER_MS    120    // Hard trim to prevent latency buildup

static uint64_t cm_audio_now_ms(void) {
    static mach_timebase_info_data_t tb = {0, 0};
    if (tb.denom == 0) {
        mach_timebase_info(&tb);
    }
    uint64_t t = mach_absolute_time();
    return (t * tb.numer / tb.denom) / 1000000ULL;
}

typedef struct {
    float            *samples;     // Interleaved stereo Float32 (CM_AUDIO_RING_FRAMES * channels)
    uint32_t          channels;
    uint32_t          sampleRate;
    _Atomic uint32_t  writeFrame;  // Monotonic frame index
    _Atomic uint32_t  readFrame;   // Monotonic frame index
    _Atomic bool      muted;
    _Atomic float     volume;      // 0.0 .. 1.0 independent monitor gain
    _Atomic uint64_t  framesRx;
    _Atomic uint64_t  underruns;
    _Atomic uint64_t  overruns;
    float             lastGain;    // For click-free fade-out/fade-in on underrun/mute/volume
} CMAudioRingBuffer;

static inline uint32_t ring_available_frames(const CMAudioRingBuffer *rb) {
    uint32_t w = atomic_load_explicit(&rb->writeFrame, memory_order_acquire);
    uint32_t r = atomic_load_explicit(&rb->readFrame, memory_order_relaxed);
    return w - r;
}

static inline uint32_t ring_free_frames(const CMAudioRingBuffer *rb) {
    return CM_AUDIO_RING_FRAMES - ring_available_frames(rb);
}

static void ring_push_frames(CMAudioRingBuffer *rb, const float *interleaved, uint32_t frameCount) {
    if (!rb || !interleaved || frameCount == 0) {
        return;
    }

    // Hard trim if latency accumulated beyond CM_AUDIO_MAX_WATER_MS
    uint32_t maxFrames    = (rb->sampleRate * CM_AUDIO_MAX_WATER_MS) / 1000;
    uint32_t targetFrames = (rb->sampleRate * CM_AUDIO_TARGET_MS) / 1000;
    uint32_t avail        = ring_available_frames(rb);
    if (avail > maxFrames) {
        uint32_t skip = avail - targetFrames;
        atomic_fetch_add_explicit(&rb->readFrame, skip, memory_order_release);
        atomic_fetch_add_explicit(&rb->overruns, 1, memory_order_relaxed);
    }

    uint32_t freeSpace = ring_free_frames(rb);
    if (frameCount > freeSpace) {
        frameCount = freeSpace;
    }

    uint32_t w = atomic_load_explicit(&rb->writeFrame, memory_order_relaxed);
    uint32_t ch = rb->channels;
    for (uint32_t i = 0; i < frameCount; i++) {
        uint32_t idx = ((w + i) & CM_AUDIO_RING_MASK) * ch;
        const float *src = interleaved + i * ch;
        for (uint32_t c = 0; c < ch; c++) {
            rb->samples[idx + c] = src[c];
        }
    }
    atomic_store_explicit(&rb->writeFrame, w + frameCount, memory_order_release);
}

// Real-time AudioUnit RemoteIO render callback: NO locks, NO ObjC, NO allocations!
static OSStatus CMAudioRenderCallback(void *inRefCon,
                                      AudioUnitRenderActionFlags *ioActionFlags,
                                      const AudioTimeStamp *inTimeStamp,
                                      UInt32 inBusNumber,
                                      UInt32 inNumberFrames,
                                      AudioBufferList *ioData) {
    (void)ioActionFlags;
    (void)inTimeStamp;
    (void)inBusNumber;

    CMAudioRingBuffer *rb = (CMAudioRingBuffer *)inRefCon;
    if (!rb || !ioData || ioData->mNumberBuffers == 0) {
        return noErr;
    }

    float *outBuf = (float *)ioData->mBuffers[0].mData;
    uint32_t ch = rb->channels;
    if (!outBuf) {
        return noErr;
    }

    bool isMuted = atomic_load_explicit(&rb->muted, memory_order_relaxed);
    float vol    = atomic_load_explicit(&rb->volume, memory_order_relaxed);
    if (vol < 0.0f) vol = 0.0f;
    if (vol > 1.0f) vol = 1.0f;

    uint32_t w = atomic_load_explicit(&rb->writeFrame, memory_order_acquire);
    uint32_t r = atomic_load_explicit(&rb->readFrame, memory_order_relaxed);
    uint32_t avail = w - r;

    uint32_t toRead = (avail < inNumberFrames) ? avail : inNumberFrames;
    float gain = rb->lastGain;
    float targetGain = (isMuted || vol < 0.001f || avail < inNumberFrames) ? 0.0f : vol;

    // Zero-cost fast path when already silent & muted/zero-volume
    if (gain == 0.0f && targetGain == 0.0f) {
        if (toRead > 0) {
            atomic_store_explicit(&rb->readFrame, r + toRead, memory_order_release);
        }
        memset(outBuf, 0, (size_t)inNumberFrames * ch * sizeof(float));
        if (toRead < inNumberFrames && atomic_load_explicit(&rb->framesRx, memory_order_relaxed) > 0) {
            atomic_fetch_add_explicit(&rb->underruns, 1, memory_order_relaxed);
        }
        return noErr;
    }

    float step = (toRead > 0) ? ((targetGain - gain) / (float)toRead) : 0.0f;

    for (uint32_t i = 0; i < toRead; i++) {
        gain += step;
        uint32_t idx = ((r + i) & CM_AUDIO_RING_MASK) * ch;
        float *dst = outBuf + i * ch;
        for (uint32_t c = 0; c < ch; c++) {
            dst[c] = rb->samples[idx + c] * gain;
        }
    }
    if (toRead > 0) {
        atomic_store_explicit(&rb->readFrame, r + toRead, memory_order_release);
    }

    // Zero-fill remainder on underrun
    if (toRead < inNumberFrames) {
        memset(outBuf + toRead * ch, 0, (size_t)(inNumberFrames - toRead) * ch * sizeof(float));
        gain = 0.0f;
        if (atomic_load_explicit(&rb->framesRx, memory_order_relaxed) > 0) {
            atomic_fetch_add_explicit(&rb->underruns, 1, memory_order_relaxed);
        }
    }
    rb->lastGain = gain;
    return noErr;
}

@interface CMAudioEngine () {
    double _sampleRate;
    uint32_t _channels;
    AudioUnit _audioUnit;
    CMAudioRingBuffer _ring;

#if CM_HAS_LIBOPUS
    OpusDecoder *_opusDecoder;
#endif
    float *_decodeScratch;      // Interleaved stereo decode buffer
    float *_leftScratch;        // De-interleaved L channel for vDSP metering
    float *_rightScratch;       // De-interleaved R channel for vDSP metering

    CMAudioLevels _latestLevels;
    _Atomic uint32_t _levelsSeq;
}
@property (nonatomic, readwrite) BOOL isRunning;
@end

@implementation CMAudioEngine

- (instancetype)init {
    return [self initWithSampleRate:48000.0 channels:2];
}

- (instancetype)initWithSampleRate:(double)sampleRate channels:(uint32_t)channels {
    self = [super init];
    if (self) {
        _sampleRate = (sampleRate > 0) ? sampleRate : 48000.0;
        _channels   = (channels == 1 || channels == 2) ? channels : 2;
        _audioUnit  = NULL;

        _ring.channels   = _channels;
        _ring.sampleRate = (uint32_t)_sampleRate;
        _ring.samples    = (float *)calloc((size_t)CM_AUDIO_RING_FRAMES * _channels, sizeof(float));
        atomic_init(&_ring.writeFrame, 0);
        atomic_init(&_ring.readFrame, 0);
        atomic_init(&_ring.muted, false);
        atomic_init(&_ring.volume, 1.0f);
        atomic_init(&_ring.framesRx, 0);
        atomic_init(&_ring.underruns, 0);
        atomic_init(&_ring.overruns, 0);
        _ring.lastGain   = 0.0f;
        _monitorVolume   = 1.0f;

        _decodeScratch = (float *)calloc((size_t)CM_AUDIO_MAX_DECODE_FRM * _channels, sizeof(float));
        _leftScratch   = (float *)calloc((size_t)CM_AUDIO_MAX_DECODE_FRM, sizeof(float));
        _rightScratch  = (float *)calloc((size_t)CM_AUDIO_MAX_DECODE_FRM, sizeof(float));

        _latestLevels.leftPeakDB  = -60.0f;
        _latestLevels.rightPeakDB = -60.0f;
        _latestLevels.leftRmsDB   = -60.0f;
        _latestLevels.rightRmsDB  = -60.0f;
        atomic_init(&_levelsSeq, 0);

#if CM_HAS_LIBOPUS
        int err = OPUS_OK;
        _opusDecoder = opus_decoder_create((opus_int32)_sampleRate, (int)_channels, &err);
        if (err != OPUS_OK) {
            _opusDecoder = NULL;
        }
#endif
    }
    return self;
}

- (void)dealloc {
    [self stop];
#if CM_HAS_LIBOPUS
    if (_opusDecoder) {
        opus_decoder_destroy(_opusDecoder);
        _opusDecoder = NULL;
    }
#endif
    free(_ring.samples);
    free(_decodeScratch);
    free(_leftScratch);
    free(_rightScratch);
}

- (void)setMuted:(BOOL)muted {
    _muted = muted;
    atomic_store_explicit(&_ring.muted, muted ? true : false, memory_order_relaxed);
}

- (void)setMonitorVolume:(float)monitorVolume {
    if (monitorVolume < 0.0f) monitorVolume = 0.0f;
    if (monitorVolume > 1.0f) monitorVolume = 1.0f;
    _monitorVolume = monitorVolume;
    atomic_store_explicit(&_ring.volume, monitorVolume, memory_order_relaxed);
}

- (uint64_t)audioFramesRx {
    return atomic_load_explicit(&_ring.framesRx, memory_order_relaxed);
}

- (uint64_t)audioUnderruns {
    return atomic_load_explicit(&_ring.underruns, memory_order_relaxed);
}

- (uint64_t)audioOverruns {
    return atomic_load_explicit(&_ring.overruns, memory_order_relaxed);
}

- (int32_t)currentBufferMs {
    uint32_t frames = ring_available_frames(&_ring);
    return (int32_t)((frames * 1000ULL) / _ring.sampleRate);
}

- (BOOL)startWithError:(NSError * _Nullable * _Nullable)error {
    if (self.isRunning) {
        return YES;
    }

    AVAudioSession *session = [AVAudioSession sharedInstance];
    NSError *sessionErr = nil;
    [session setCategory:AVAudioSessionCategoryPlayback
             withOptions:AVAudioSessionCategoryOptionMixWithOthers
                   error:&sessionErr];
    if (sessionErr) {
        if (error) *error = sessionErr;
        return NO;
    }
    [session setPreferredSampleRate:_sampleRate error:nil];
    [session setPreferredIOBufferDuration:0.005 error:nil]; // 5ms low-latency IO
    [session setActive:YES error:&sessionErr];
    if (sessionErr) {
        if (error) *error = sessionErr;
        return NO;
    }

    AudioComponentDescription desc = {0};
    desc.componentType         = kAudioUnitType_Output;
    desc.componentSubType      = kAudioUnitSubType_RemoteIO;
    desc.componentManufacturer = kAudioUnitManufacturer_Apple;

    AudioComponent comp = AudioComponentFindNext(NULL, &desc);
    if (!comp) {
        if (error) {
            *error = [NSError errorWithDomain:@"CMAudioEngine" code:-1
                                     userInfo:@{NSLocalizedDescriptionKey: @"RemoteIO component not found"}];
        }
        return NO;
    }

    OSStatus status = AudioComponentInstanceNew(comp, &_audioUnit);
    if (status != noErr || !_audioUnit) {
        if (error) {
            *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:status userInfo:nil];
        }
        return NO;
    }

    UInt32 enableOutput = 1;
    AudioUnitSetProperty(_audioUnit,
                         kAudioOutputUnitProperty_EnableIO,
                         kAudioUnitScope_Output,
                         0,
                         &enableOutput,
                         sizeof(enableOutput));

    AudioStreamBasicDescription asbd = {0};
    asbd.mSampleRate       = _sampleRate;
    asbd.mFormatID         = kAudioFormatLinearPCM;
    asbd.mFormatFlags      = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    asbd.mFramesPerPacket  = 1;
    asbd.mChannelsPerFrame = _channels;
    asbd.mBitsPerChannel   = 32;
    asbd.mBytesPerFrame    = _channels * sizeof(float);
    asbd.mBytesPerPacket   = asbd.mBytesPerFrame;

    status = AudioUnitSetProperty(_audioUnit,
                                  kAudioUnitProperty_StreamFormat,
                                  kAudioUnitScope_Input,
                                  0,
                                  &asbd,
                                  sizeof(asbd));
    if (status != noErr) {
        [self stop];
        if (error) *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:status userInfo:nil];
        return NO;
    }

    AURenderCallbackStruct cb = {0};
    cb.inputProc       = CMAudioRenderCallback;
    cb.inputProcRefCon = &_ring;
    AudioUnitSetProperty(_audioUnit,
                         kAudioUnitProperty_SetRenderCallback,
                         kAudioUnitScope_Input,
                         0,
                         &cb,
                         sizeof(cb));

    status = AudioUnitInitialize(_audioUnit);
    if (status == noErr) {
        status = AudioOutputUnitStart(_audioUnit);
    }
    if (status != noErr) {
        [self stop];
        if (error) *error = [NSError errorWithDomain:NSOSStatusErrorDomain code:status userInfo:nil];
        return NO;
    }

    atomic_store_explicit(&_ring.writeFrame, 0, memory_order_relaxed);
    atomic_store_explicit(&_ring.readFrame, 0, memory_order_relaxed);
    self.isRunning = YES;
    return YES;
}

- (void)stop {
    if (_audioUnit) {
        AudioOutputUnitStop(_audioUnit);
        AudioUnitUninitialize(_audioUnit);
        AudioComponentInstanceDispose(_audioUnit);
        _audioUnit = NULL;
    }
    atomic_store_explicit(&_ring.writeFrame, 0, memory_order_relaxed);
    atomic_store_explicit(&_ring.readFrame, 0, memory_order_relaxed);
    self.isRunning = NO;
}

static inline float linear_to_dbfs(float mag) {
    if (mag < 1e-6f) {
        return -60.0f;
    }
    float db = 20.0f * log10f(mag);
    if (db < -60.0f) return -60.0f;
    if (db > 0.0f)   return 0.0f;
    return db;
}

- (void)computeMetersForInterleaved:(const float *)pcm frames:(uint32_t)frameCount {
    if (frameCount == 0 || !pcm) {
        return;
    }
    if (_channels == 2) {
        // De-interleave L/R for vDSP vectorized peak & RMS
        for (uint32_t i = 0; i < frameCount; i++) {
            _leftScratch[i]  = pcm[i * 2];
            _rightScratch[i] = pcm[i * 2 + 1];
        }
    } else {
        memcpy(_leftScratch, pcm, (size_t)frameCount * sizeof(float));
        memcpy(_rightScratch, pcm, (size_t)frameCount * sizeof(float));
    }

    float lPeak = 0.0f, rPeak = 0.0f, lRms = 0.0f, rRms = 0.0f;
    vDSP_maxmgv(_leftScratch,  1, &lPeak, frameCount);
    vDSP_maxmgv(_rightScratch, 1, &rPeak, frameCount);
    vDSP_rmsqv(_leftScratch,   1, &lRms,  frameCount);
    vDSP_rmsqv(_rightScratch,  1, &rRms,  frameCount);

    CMAudioLevels lv;
    lv.leftPeakDB   = linear_to_dbfs(lPeak);
    lv.rightPeakDB  = linear_to_dbfs(rPeak);
    lv.leftRmsDB    = linear_to_dbfs(lRms);
    lv.rightRmsDB   = linear_to_dbfs(rRms);
    lv.leftClipped  = (lv.leftPeakDB >= -0.5f);
    lv.rightClipped = (lv.rightPeakDB >= -0.5f);
    lv.timestampMs  = cm_audio_now_ms();

    // Seq-lock write for lock-free UI reads
    atomic_fetch_add_explicit(&_levelsSeq, 1, memory_order_release);
    _latestLevels = lv;
    atomic_fetch_add_explicit(&_levelsSeq, 1, memory_order_release);

    CMAudioLevelsHandler handler = self.levelsHandler;
    if (handler) {
        handler(lv);
    }
}

- (void)pushOpusPacket:(nullable const uint8_t *)opusData length:(size_t)length {
#if CM_HAS_LIBOPUS
    if (!_opusDecoder || !_decodeScratch) {
        return;
    }
    int decodedFrames = opus_decode_float(_opusDecoder,
                                          opusData,
                                          (opus_int32)length,
                                          _decodeScratch,
                                          CM_AUDIO_MAX_DECODE_FRM,
                                          0);
    if (decodedFrames <= 0) {
        return;
    }

    uint32_t outFrames = (uint32_t)decodedFrames;

    // Gentle +0.5% drift catchup when buffer exceeds CM_AUDIO_HIGH_WATER_MS (~65ms)
    if (self.currentBufferMs > CM_AUDIO_HIGH_WATER_MS && outFrames > 200) {
        // Drop 1 frame every 200 frames (~8 cents pitch shift, imperceptible)
        uint32_t writeIdx = 0;
        for (uint32_t i = 0; i < outFrames; i++) {
            if ((i % 200) == 199) continue;
            if (writeIdx != i) {
                for (uint32_t c = 0; c < _channels; c++) {
                    _decodeScratch[writeIdx * _channels + c] = _decodeScratch[i * _channels + c];
                }
            }
            writeIdx++;
        }
        outFrames = writeIdx;
    }

    atomic_fetch_add_explicit(&_ring.framesRx, 1, memory_order_relaxed);
    [self computeMetersForInterleaved:_decodeScratch frames:outFrames];
    ring_push_frames(&_ring, _decodeScratch, outFrames);
#else
    (void)opusData;
    (void)length;
#endif
}

- (CMAudioLevels)latestLevels {
    CMAudioLevels copy;
    uint32_t s1, s2;
    do {
        s1 = atomic_load_explicit(&_levelsSeq, memory_order_acquire);
        copy = _latestLevels;
        s2 = atomic_load_explicit(&_levelsSeq, memory_order_acquire);
    } while ((s1 & 1) != 0 || s1 != s2);
    return copy;
}

@end
