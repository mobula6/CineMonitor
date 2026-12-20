//
//  CMMetalRenderer.m
//  CineMonitor
//
//  Zero-copy CVMetalTextureCache + Metal 1.2 single-pass cinema monitor renderer.
//

#import "CMMetalRenderer.h"
#import "CMMetalShaders.h"
#import "CMRenderAnimation.h"
#import "CMUVTransform.h"
#import <Metal/Metal.h>
#import <QuartzCore/CADisplayLink.h>
#import <math.h>
#import <pthread.h>
#import <string.h>

static const NSUInteger kCMHistogramBinCount  = 1024;          // 4 * 256
static const NSUInteger kCMWaveformGridCount  = 256 * 128;     // 256 cols * 128 rows
static const CFTimeInterval kCMScopeMinInterval = 1.0 / 30.0;  // 30Hz cap for scopes

// Fast IEEE-754 float32 -> float16 conversion for RGBA16Float 3D LUT upload
static inline uint16_t CMFloatToHalf(float f) {
    union { float f; uint32_t u; } v;
    v.f = f;
    uint32_t sign = (v.u >> 16) & 0x8000u;
    int32_t exp = (int32_t)((v.u >> 23) & 0xFFu) - 127 + 15;
    uint32_t mant = v.u & 0x007FFFFFu;
    if (exp <= 0) {
        if (exp < -10) return (uint16_t)sign;
        mant = (mant | 0x00800000u) >> (1 - exp);
        return (uint16_t)(sign | ((mant + 0x00001000u) >> 13));
    } else if (exp >= 31) {
        return (uint16_t)(sign | 0x7C00u);
    }
    return (uint16_t)(sign | ((uint32_t)exp << 10) | ((mant + 0x00001000u) >> 13));
}

@interface CMMetalRenderer () {
    CAMetalLayer *_metalLayer;
    id<MTLDevice> _device;
    id<MTLCommandQueue> _commandQueue;
    id<MTLRenderPipelineState> _renderPipeline;
    id<MTLComputePipelineState> _histogramPipeline;
    id<MTLComputePipelineState> _waveformPipeline;

    CVMetalTextureCacheRef _textureCache;
    id<MTLTexture> _dummyYTex;
    id<MTLTexture> _dummyCbCrTex;
    id<MTLTexture> _dummyVTex;
    id<MTLTexture> _dummyLUTTex;
    id<MTLTexture> _activeLUTTex;
    NSUInteger _activeLUTSize;

    // Persistent 2-slot YUV420P texture pool (zero per-frame allocation for FFmpeg HEVC NEON)
    id<MTLTexture> _yuvPoolY[2];
    id<MTLTexture> _yuvPoolU[2];
    id<MTLTexture> _yuvPoolV[2];
    int _yuvPoolWidth;
    int _yuvPoolHeight;
    int _yuvWriteSlot;
    int _yuvLastReadySlot;
    BOOL _hasYUV420PFrame;
    uint32_t _activePixelFormat; // 0 = NV12, 1 = YUV420P

    id<MTLBuffer> _histogramBuffer;
    id<MTLBuffer> _waveformBuffer;
    BOOL _scopeInFlight;
    CFTimeInterval _lastScopeTime;

    CVPixelBufferRef _lastPixelBuffer;
    dispatch_queue_t _renderQueue;
    dispatch_semaphore_t _inFlightSemaphore;

    CADisplayLink *_animDisplayLink;   // P2-2 shader fade ticker (60Hz while fading)
    CMRenderAnimator _animator;        // P2-2 shader fade state machine
    pthread_mutex_t _animMutex;        // guards _config, _animator, _drawableSize
    uint32_t _frameCounter;
    CGSize _drawableSize;
    double _lastRenderDurationMs;
    double _averageRenderDurationMs;
}

@property (nonatomic, copy, readwrite, nullable) NSString *loadedLUTName;
@property (nonatomic, readwrite) BOOL isReady;
@property (nonatomic, readwrite, nullable) NSError *initializationError;
@property (nonatomic, readwrite) double lastRenderDurationMs;
@property (nonatomic, readwrite) double averageRenderDurationMs;

@end

@implementation CMMetalRenderer

- (instancetype)initWithMetalLayer:(CAMetalLayer *)metalLayer {
    self = [super init];
    if (!self) return nil;

    _metalLayer = metalLayer;
    pthread_mutex_init(&_animMutex, NULL);
    _config = CMRenderConfigDefault();
    cm_render_animator_init(&_animator, _config, 0.0);
    _renderQueue = dispatch_queue_create("com.cinemonitor.metal.render", DISPATCH_QUEUE_SERIAL);
    _inFlightSemaphore = dispatch_semaphore_create(2);
    _drawableSize = CGSizeZero;

    [self setupMetal];
    return self;
}

- (void)dealloc {
    if (_animDisplayLink) {
        [_animDisplayLink invalidate];
        _animDisplayLink = nil;
    }
    if (_lastPixelBuffer) {
        CVPixelBufferRelease(_lastPixelBuffer);
        _lastPixelBuffer = NULL;
    }
    if (_textureCache) {
        CFRelease(_textureCache);
        _textureCache = NULL;
    }
    pthread_mutex_destroy(&_animMutex);
}

#pragma mark - Metal Setup

- (void)setupMetal {
    _device = MTLCreateSystemDefaultDevice();
    if (!_device) {
        self.initializationError = [NSError errorWithDomain:@"CMMetalRenderer"
                                                       code:-1
                                                   userInfo:@{NSLocalizedDescriptionKey: @"Metal device unavailable"}];
        return;
    }

    _metalLayer.device = _device;
    _metalLayer.pixelFormat = MTLPixelFormatBGRA8Unorm;
    _metalLayer.framebufferOnly = YES; // Hardware lossless compression on A10X
    _metalLayer.opaque = YES;

    _commandQueue = [_device newCommandQueue];
    if (!_commandQueue) {
        self.initializationError = [NSError errorWithDomain:@"CMMetalRenderer"
                                                       code:-2
                                                   userInfo:@{NSLocalizedDescriptionKey: @"Failed to create MTLCommandQueue"}];
        return;
    }

    // Runtime MSL 1.2 compilation (required since host CLT has no offline metal compiler)
    MTLCompileOptions *compileOpts = [[MTLCompileOptions alloc] init];
    compileOpts.fastMathEnabled = YES;
    NSError *err = nil;
    id<MTLLibrary> library = [_device newLibraryWithSource:kCMMonitorMetalShaderSource
                                                   options:compileOpts
                                                     error:&err];
    if (!library) {
        self.initializationError = err;
        return;
    }

    id<MTLFunction> vertFunc = [library newFunctionWithName:@"cm_vertex_main"];
    id<MTLFunction> fragFunc = [library newFunctionWithName:@"cm_fragment_main"];
    if (!vertFunc || !fragFunc) {
        self.initializationError = [NSError errorWithDomain:@"CMMetalRenderer"
                                                       code:-3
                                                   userInfo:@{NSLocalizedDescriptionKey: @"Missing Metal shader entry points"}];
        return;
    }

    MTLRenderPipelineDescriptor *pipeDesc = [[MTLRenderPipelineDescriptor alloc] init];
    pipeDesc.vertexFunction = vertFunc;
    pipeDesc.fragmentFunction = fragFunc;
    pipeDesc.colorAttachments[0].pixelFormat = _metalLayer.pixelFormat;

    _renderPipeline = [_device newRenderPipelineStateWithDescriptor:pipeDesc error:&err];
    if (!_renderPipeline) {
        self.initializationError = err;
        return;
    }

    // Optional Compute Pipelines for Histogram & Waveform
    id<MTLFunction> histFunc = [library newFunctionWithName:@"cm_scope_histogram_kernel"];
    if (histFunc) {
        _histogramPipeline = [_device newComputePipelineStateWithFunction:histFunc error:nil];
    }
    id<MTLFunction> waveFunc = [library newFunctionWithName:@"cm_scope_waveform_kernel"];
    if (waveFunc) {
        _waveformPipeline = [_device newComputePipelineStateWithFunction:waveFunc error:nil];
    }

    _histogramBuffer = [_device newBufferWithLength:kCMHistogramBinCount * sizeof(uint32_t)
                                            options:MTLResourceStorageModeShared];
    _waveformBuffer = [_device newBufferWithLength:kCMWaveformGridCount * sizeof(uint32_t)
                                           options:MTLResourceStorageModeShared];

    CVReturn cvStatus = CVMetalTextureCacheCreate(kCFAllocatorDefault, NULL, _device, NULL, &_textureCache);
    if (cvStatus != kCVReturnSuccess) {
        self.initializationError = [NSError errorWithDomain:@"CMMetalRenderer"
                                                       code:cvStatus
                                                   userInfo:@{NSLocalizedDescriptionKey: @"Failed to create CVMetalTextureCache"}];
        return;
    }

    [self createDummyTextures];
    self.isReady = YES;
}

- (void)createDummyTextures {
    MTLTextureDescriptor *yDesc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR8Unorm
                                                                                     width:1
                                                                                    height:1
                                                                                 mipmapped:NO];
    yDesc.usage = MTLTextureUsageShaderRead;
    _dummyYTex = [_device newTextureWithDescriptor:yDesc];
    uint8_t yZero = 16;
    [_dummyYTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 withBytes:&yZero bytesPerRow:1];

    MTLTextureDescriptor *cDesc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatRG8Unorm
                                                                                     width:1
                                                                                    height:1
                                                                                 mipmapped:NO];
    cDesc.usage = MTLTextureUsageShaderRead;
    _dummyCbCrTex = [_device newTextureWithDescriptor:cDesc];
    uint8_t cMid[2] = {128, 128};
    [_dummyCbCrTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 withBytes:cMid bytesPerRow:2];

    _dummyVTex = [_device newTextureWithDescriptor:yDesc];
    uint8_t vMid = 128;
    [_dummyVTex replaceRegion:MTLRegionMake2D(0, 0, 1, 1) mipmapLevel:0 withBytes:&vMid bytesPerRow:1];

    // 2x2x2 identity 3D LUT fallback
    MTLTextureDescriptor *lutDesc = [[MTLTextureDescriptor alloc] init];
    lutDesc.textureType = MTLTextureType3D;
    lutDesc.pixelFormat = MTLPixelFormatRGBA16Float;
    lutDesc.width = 2;
    lutDesc.height = 2;
    lutDesc.depth = 2;
    lutDesc.usage = MTLTextureUsageShaderRead;
    _dummyLUTTex = [_device newTextureWithDescriptor:lutDesc];
    uint16_t identity[2 * 2 * 2 * 4];
    NSUInteger idx = 0;
    for (int b = 0; b < 2; b++) {
        for (int g = 0; g < 2; g++) {
            for (int r = 0; r < 2; r++) {
                identity[idx++] = CMFloatToHalf((float)r);
                identity[idx++] = CMFloatToHalf((float)g);
                identity[idx++] = CMFloatToHalf((float)b);
                identity[idx++] = CMFloatToHalf(1.0f);
            }
        }
    }
    [_dummyLUTTex replaceRegion:MTLRegionMake3D(0, 0, 0, 2, 2, 2)
                    mipmapLevel:0
                          slice:0
                      withBytes:identity
                    bytesPerRow:2 * 4 * sizeof(uint16_t)
                  bytesPerImage:2 * 2 * 4 * sizeof(uint16_t)];
}

#pragma mark - Public API

- (void)updateDrawableSize:(CGSize)boundsSize contentScale:(CGFloat)scale {
    if (boundsSize.width <= 0 || boundsSize.height <= 0) return;
    CGFloat w = floor(boundsSize.width * scale);
    CGFloat h = floor(boundsSize.height * scale);
    // Align to even pixel counts for crisp 16:9 sampling
    if (((int)w & 1) != 0) w += 1.0;
    if (((int)h & 1) != 0) h += 1.0;
    CGSize newDrawableSize = CGSizeMake(w, h);
    pthread_mutex_lock(&_animMutex);
    _drawableSize = newDrawableSize;
    pthread_mutex_unlock(&_animMutex);
    _metalLayer.contentsScale = scale;
    _metalLayer.drawableSize = newDrawableSize;
    [self renderCurrentFrame];
}

- (void)setConfig:(CMRenderConfig)config {
    [self setConfig:config animated:YES];
}

- (void)setConfig:(CMRenderConfig)config animated:(BOOL)animated {
    CMRenderConfig normalized = CMRenderConfigNormalize(config);
    double now = CACurrentMediaTime();
    BOOL running = NO;
    pthread_mutex_lock(&_animMutex);
    _config = normalized;
    if (animated) {
        running = cm_render_animator_set_config(&_animator, normalized, now);
    } else {
        cm_render_animator_snap(&_animator, normalized, now, NULL);
        running = NO;
    }
    pthread_mutex_unlock(&_animMutex);

    [self renderCurrentFrame];
    if (running) {
        [self startAnimationTickerIfNeeded];
    } else {
        [self stopAnimationTicker];
    }
}

- (BOOL)isShaderAnimationRunning {
    double now = CACurrentMediaTime();
    pthread_mutex_lock(&_animMutex);
    CMRenderConfig cfg = _config;
    BOOL running = cm_render_animator_evaluate(&_animator, cfg, now, NULL);
    pthread_mutex_unlock(&_animMutex);
    return running;
}

- (void)snapShaderAnimations {
    double now = CACurrentMediaTime();
    pthread_mutex_lock(&_animMutex);
    CMRenderConfig cfg = _config;
    cm_render_animator_snap(&_animator, cfg, now, NULL);
    pthread_mutex_unlock(&_animMutex);
    [self stopAnimationTicker];
    [self renderCurrentFrame];
}

+ (CMRenderConfig)cleanFeedConfigFromConfig:(CMRenderConfig)config {
    return CMRenderConfigCleanFeedCopy(config);
}

- (void)startAnimationTickerIfNeeded {
    if (![NSThread isMainThread]) {
        __weak typeof(self) weakSelf = self;
        dispatch_async(dispatch_get_main_queue(), ^{
            [weakSelf startAnimationTickerIfNeeded];
        });
        return;
    }
    if (_animDisplayLink) return;
    _animDisplayLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(handleAnimationTick:)];
    // iOS 10+ API; ProMotion 120Hz interactive link uses the same property.
    _animDisplayLink.preferredFramesPerSecond = 60;
    [_animDisplayLink addToRunLoop:[NSRunLoop mainRunLoop] forMode:NSRunLoopCommonModes];
}

- (void)stopAnimationTicker {
    if (![NSThread isMainThread]) {
        __weak typeof(self) weakSelf = self;
        dispatch_async(dispatch_get_main_queue(), ^{
            [weakSelf stopAnimationTicker];
        });
        return;
    }
    if (_animDisplayLink) {
        [_animDisplayLink invalidate];
        _animDisplayLink = nil;
    }
}

- (void)handleAnimationTick:(CADisplayLink *)link {
    double now = CACurrentMediaTime();
    BOOL running = NO;
    pthread_mutex_lock(&_animMutex);
    CMRenderConfig cfg = _config;
    running = cm_render_animator_evaluate(&_animator, cfg, now, NULL);
    pthread_mutex_unlock(&_animMutex);
    if (!running) {
        [self stopAnimationTicker];
    }
    [self renderCurrentFrame];
}

- (void)renderPixelBuffer:(CVPixelBufferRef)pixelBuffer {
    if (!self.isReady || !pixelBuffer) return;
    CVPixelBufferRetain(pixelBuffer);
    dispatch_async(_renderQueue, ^{
        if (self->_lastPixelBuffer) {
            CVPixelBufferRelease(self->_lastPixelBuffer);
        }
        self->_lastPixelBuffer = pixelBuffer;
        self->_activePixelFormat = 0; // NV12
        [self drawCurrentSourceOnRenderQueue];
    });
}

- (void)ensureYUV420PPoolForWidth:(int)w height:(int)h {
    if (_yuvPoolWidth == w && _yuvPoolHeight == h && _yuvPoolY[0] && _yuvPoolY[1]) {
        return;
    }
    int cw = MAX(1, w >> 1);
    int ch = MAX(1, h >> 1);
    MTLTextureDescriptor *yDesc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR8Unorm
                                                                                     width:(NSUInteger)w
                                                                                    height:(NSUInteger)h
                                                                                 mipmapped:NO];
    yDesc.usage = MTLTextureUsageShaderRead;
    yDesc.storageMode = MTLStorageModeShared;

    MTLTextureDescriptor *cDesc = [MTLTextureDescriptor texture2DDescriptorWithPixelFormat:MTLPixelFormatR8Unorm
                                                                                     width:(NSUInteger)cw
                                                                                    height:(NSUInteger)ch
                                                                                 mipmapped:NO];
    cDesc.usage = MTLTextureUsageShaderRead;
    cDesc.storageMode = MTLStorageModeShared;

    for (int i = 0; i < 2; i++) {
        _yuvPoolY[i] = [_device newTextureWithDescriptor:yDesc];
        _yuvPoolU[i] = [_device newTextureWithDescriptor:cDesc];
        _yuvPoolV[i] = [_device newTextureWithDescriptor:cDesc];
    }
    _yuvPoolWidth = w;
    _yuvPoolHeight = h;
    _yuvWriteSlot = 0;
    _yuvLastReadySlot = 0;
    _hasYUV420PFrame = NO;
}

- (void)pushYUV420PPlaneY:(const uint8_t *)y
                  strideY:(int)sy
                   planeU:(const uint8_t *)u
                  strideU:(int)su
                   planeV:(const uint8_t *)v
                  strideV:(int)sv
                    width:(int)w
                   height:(int)h {
    if (!self.isReady || !y || !u || !v || w <= 0 || h <= 0) return;

    // Audit Note (iOS 10.3.3 A10X):
    // MTLBuffer.newTextureWithDescriptor:offset:bytesPerRow: requires iOS 11+
    // minimumLinearTextureAlignmentForPixelFormat: and FFmpeg AVFrame planes are not
    // page-aligned for newBufferWithBytesNoCopy:. Using replaceRegion: into our persistent
    // 2-slot MTLStorageModeShared texture pool performs exactly 1 plane copy (~3.1MB/frame
    // @1080p, ~0.60-0.66ms total with Metal encode) with zero per-frame allocation.
    dispatch_sync(_renderQueue, ^{
        CFTimeInterval t0 = CACurrentMediaTime();
        [self ensureYUV420PPoolForWidth:w height:h];
        int slot = self->_yuvWriteSlot;
        int cw = MAX(1, w >> 1);
        int ch = MAX(1, h >> 1);

        [self->_yuvPoolY[slot] replaceRegion:MTLRegionMake2D(0, 0, (NSUInteger)w, (NSUInteger)h)
                                 mipmapLevel:0
                                   withBytes:y
                                 bytesPerRow:(NSUInteger)abs(sy)];
        [self->_yuvPoolU[slot] replaceRegion:MTLRegionMake2D(0, 0, (NSUInteger)cw, (NSUInteger)ch)
                                 mipmapLevel:0
                                   withBytes:u
                                 bytesPerRow:(NSUInteger)abs(su)];
        [self->_yuvPoolV[slot] replaceRegion:MTLRegionMake2D(0, 0, (NSUInteger)cw, (NSUInteger)ch)
                                 mipmapLevel:0
                                   withBytes:v
                                 bytesPerRow:(NSUInteger)abs(sv)];

        self->_yuvLastReadySlot = slot;
        self->_yuvWriteSlot = (slot + 1) & 1;
        self->_hasYUV420PFrame = YES;
        self->_activePixelFormat = 1; // YUV420P
        [self drawCurrentSourceOnRenderQueue];

        double elapsedMs = (CACurrentMediaTime() - t0) * 1000.0;
        self->_lastRenderDurationMs = elapsedMs;
        self->_averageRenderDurationMs = (self->_averageRenderDurationMs <= 0.001)
            ? elapsedMs
            : (self->_averageRenderDurationMs * 0.90 + elapsedMs * 0.10);
    });
}

- (void)renderCurrentFrame {
    if (!self.isReady) return;
    dispatch_async(_renderQueue, ^{
        [self drawCurrentSourceOnRenderQueue];
    });
}

- (void)resetVideoFrame {
    dispatch_async(_renderQueue, ^{
        if (self->_lastPixelBuffer) {
            CVPixelBufferRelease(self->_lastPixelBuffer);
            self->_lastPixelBuffer = NULL;
        }
        self->_hasYUV420PFrame = NO;
        if (self->_textureCache) {
            CVMetalTextureCacheFlush(self->_textureCache, 0);
        }
        [self drawCurrentSourceOnRenderQueue];
    });
}

- (void)releaseTransientResources {
    [self stopAnimationTicker];
    dispatch_async(_renderQueue, ^{
        if (self->_lastPixelBuffer) {
            CVPixelBufferRelease(self->_lastPixelBuffer);
            self->_lastPixelBuffer = NULL;
        }
        for (int i = 0; i < 2; i++) {
            self->_yuvPoolY[i] = nil;
            self->_yuvPoolU[i] = nil;
            self->_yuvPoolV[i] = nil;
        }
        self->_yuvPoolWidth = 0;
        self->_yuvPoolHeight = 0;
        self->_hasYUV420PFrame = NO;
        if (self->_textureCache) {
            CVMetalTextureCacheFlush(self->_textureCache, 0);
        }
    });
}

#pragma mark - .cube 3D LUT Loader

- (BOOL)loadCubeLUTAtPath:(NSString *)filePath error:(NSError * _Nullable __autoreleasing *)error {
    if (!self.isReady) return NO;
    NSString *content = [NSString stringWithContentsOfFile:filePath encoding:NSUTF8StringEncoding error:error];
    if (!content) return NO;

    NSUInteger lutSize = 0;
    NSMutableData *halfData = nil;
    uint16_t *dst = NULL;
    NSUInteger entryCount = 0;
    NSUInteger expectedEntries = 0;

    NSArray<NSString *> *lines = [content componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]];
    for (NSString *rawLine in lines) {
        NSString *line = [rawLine stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceCharacterSet]];
        if (line.length == 0 || [line hasPrefix:@"#"]) continue;

        if ([line hasPrefix:@"LUT_3D_SIZE"]) {
            NSScanner *scanner = [NSScanner scannerWithString:[line substringFromIndex:11]];
            NSInteger parsed = 0;
            if ([scanner scanInteger:&parsed] && parsed >= 2 && parsed <= 65) {
                lutSize = (NSUInteger)parsed;
                expectedEntries = lutSize * lutSize * lutSize;
                halfData = [NSMutableData dataWithLength:expectedEntries * 4 * sizeof(uint16_t)];
                dst = (uint16_t *)halfData.mutableBytes;
            }
            continue;
        }
        if ([line hasPrefix:@"TITLE"] || [line hasPrefix:@"DOMAIN_MIN"] || [line hasPrefix:@"DOMAIN_MAX"]) {
            continue;
        }
        if (lutSize > 0 && entryCount < expectedEntries) {
            float r = 0, g = 0, b = 0;
            if (sscanf(line.UTF8String, "%f %f %f", &r, &g, &b) == 3) {
                NSUInteger base = entryCount * 4;
                dst[base + 0] = CMFloatToHalf(r);
                dst[base + 1] = CMFloatToHalf(g);
                dst[base + 2] = CMFloatToHalf(b);
                dst[base + 3] = CMFloatToHalf(1.0f);
                entryCount++;
            }
        }
    }

    if (lutSize < 2 || entryCount != expectedEntries) {
        if (error) {
            *error = [NSError errorWithDomain:@"CMMetalRenderer"
                                         code:-10
                                     userInfo:@{NSLocalizedDescriptionKey: @"Invalid .cube 3D LUT file"}];
        }
        return NO;
    }

    MTLTextureDescriptor *desc = [[MTLTextureDescriptor alloc] init];
    desc.textureType = MTLTextureType3D;
    desc.pixelFormat = MTLPixelFormatRGBA16Float;
    desc.width = lutSize;
    desc.height = lutSize;
    desc.depth = lutSize;
    desc.usage = MTLTextureUsageShaderRead;
    id<MTLTexture> tex = [_device newTextureWithDescriptor:desc];
    if (!tex) return NO;

    NSUInteger bytesPerRow = lutSize * 4 * sizeof(uint16_t);
    NSUInteger bytesPerImage = bytesPerRow * lutSize;
    [tex replaceRegion:MTLRegionMake3D(0, 0, 0, lutSize, lutSize, lutSize)
           mipmapLevel:0
                 slice:0
             withBytes:halfData.bytes
           bytesPerRow:bytesPerRow
         bytesPerImage:bytesPerImage];

    dispatch_async(_renderQueue, ^{
        self->_activeLUTTex = tex;
        self->_activeLUTSize = lutSize;
        self.loadedLUTName = [[filePath lastPathComponent] stringByDeletingPathExtension];
        [self drawCurrentSourceOnRenderQueue];
    });
    return YES;
}

- (void)clearLUT {
    dispatch_async(_renderQueue, ^{
        self->_activeLUTTex = nil;
        self->_activeLUTSize = 0;
        self.loadedLUTName = nil;
        [self drawCurrentSourceOnRenderQueue];
    });
}

#pragma mark - UV Matrix & Frame Rendering

- (matrix_float4x4)buildUVTransformForVideoSize:(CGSize)videoSize
                                  viewportSize:(CGSize)viewportSize
                                        config:(CMRenderConfig)cfg {
    float cols[16];
    CMBuildUVTransformColumns(cols,
                              (float)videoSize.width,
                              (float)videoSize.height,
                              (float)viewportSize.width,
                              (float)viewportSize.height,
                              (int)cfg.rotation,
                              cfg.mirrorHorizontal ? true : false,
                              cfg.flipVertical ? true : false,
                              cfg.zoomScale,
                              (float)cfg.panOffset.x,
                              (float)cfg.panOffset.y);

    matrix_float4x4 m = matrix_identity_float4x4;
    m.columns[0] = (vector_float4){cols[0], cols[1], cols[2], cols[3]};
    m.columns[1] = (vector_float4){cols[4], cols[5], cols[6], cols[7]};
    m.columns[2] = (vector_float4){cols[8], cols[9], cols[10], cols[11]};
    m.columns[3] = (vector_float4){cols[12], cols[13], cols[14], cols[15]};
    return m;
}

- (void)drawCurrentSourceOnRenderQueue {
    // Snapshot config + P2-2 shader animation state atomically at this frame's timestamp.
    double fxNow = CACurrentMediaTime();
    CMRenderConfig cfg;
    CMRenderShaderState fx;
    CGSize drawableSize;
    pthread_mutex_lock(&_animMutex);
    cfg = _config;
    cm_render_animator_evaluate(&_animator, cfg, fxNow, &fx);
    drawableSize = _drawableSize;
    pthread_mutex_unlock(&_animMutex);

    if (drawableSize.width < 1.0 || drawableSize.height < 1.0 ||
        _metalLayer.drawableSize.width < 1.0 || _metalLayer.drawableSize.height < 1.0 ||
        !_renderPipeline) {
        return;
    }
    if (dispatch_semaphore_wait(_inFlightSemaphore, DISPATCH_TIME_NOW) != 0) {
        return; // Drop redundant frame to keep latency minimal
    }

    @autoreleasepool {
        id<CAMetalDrawable> drawable = [_metalLayer nextDrawable];
        if (!drawable) {
            dispatch_semaphore_signal(_inFlightSemaphore);
            return;
        }

        CVMetalTextureRef cvYTex = NULL;
        CVMetalTextureRef cvCbCrTex = NULL;
        id<MTLTexture> yTex = _dummyYTex;
        id<MTLTexture> uOrCbCrTex = _dummyCbCrTex;
        id<MTLTexture> vTex = _dummyVTex;
        BOOL hasVideo = NO;
        uint32_t pixelFormat = 0;
        CGSize videoSize = CGSizeMake(1920.0, 1080.0);

        if (_activePixelFormat == 1 && _hasYUV420PFrame && _yuvPoolWidth > 0 && _yuvPoolHeight > 0) {
            int slot = _yuvLastReadySlot;
            if (_yuvPoolY[slot] && _yuvPoolU[slot] && _yuvPoolV[slot]) {
                yTex = _yuvPoolY[slot];
                uOrCbCrTex = _yuvPoolU[slot];
                vTex = _yuvPoolV[slot];
                hasVideo = YES;
                pixelFormat = 1; // YUV420P 3-plane
                videoSize = CGSizeMake((CGFloat)_yuvPoolWidth, (CGFloat)_yuvPoolHeight);
            }
        } else if (_lastPixelBuffer && _textureCache) {
            CVPixelBufferRef pixelBuffer = _lastPixelBuffer;
            size_t w = CVPixelBufferGetWidthOfPlane(pixelBuffer, 0);
            size_t h = CVPixelBufferGetHeightOfPlane(pixelBuffer, 0);
            size_t cw = CVPixelBufferGetWidthOfPlane(pixelBuffer, 1);
            size_t ch = CVPixelBufferGetHeightOfPlane(pixelBuffer, 1);
            if (w > 0 && h > 0 && cw > 0 && ch > 0) {
                CVReturn r0 = CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault,
                                                                        _textureCache,
                                                                        pixelBuffer,
                                                                        NULL,
                                                                        MTLPixelFormatR8Unorm,
                                                                        w, h, 0, &cvYTex);
                CVReturn r1 = CVMetalTextureCacheCreateTextureFromImage(kCFAllocatorDefault,
                                                                        _textureCache,
                                                                        pixelBuffer,
                                                                        NULL,
                                                                        MTLPixelFormatRG8Unorm,
                                                                        cw, ch, 1, &cvCbCrTex);
                if (r0 == kCVReturnSuccess && r1 == kCVReturnSuccess && cvYTex && cvCbCrTex) {
                    yTex = CVMetalTextureGetTexture(cvYTex);
                    uOrCbCrTex = CVMetalTextureGetTexture(cvCbCrTex);
                    hasVideo = YES;
                    pixelFormat = 0; // NV12 2-plane
                    videoSize = CGSizeMake((CGFloat)w, (CGFloat)h);
                }
            }
        }

        id<MTLCommandBuffer> cmdBuf = [_commandQueue commandBuffer];
        if (!cmdBuf) {
            if (cvYTex) CFRelease(cvYTex);
            if (cvCbCrTex) CFRelease(cvCbCrTex);
            dispatch_semaphore_signal(_inFlightSemaphore);
            return;
        }

        CMRenderUniforms u;
        memset(&u, 0, sizeof(u));
        u.uvTransform = [self buildUVTransformForVideoSize:videoSize viewportSize:drawableSize config:cfg];
        u.peakingColor = CMPeakingColorRGB(cfg.peakingColor);
        u.peakingThreshold = CMPeakingThresholdValue(cfg.peakingSensitivity);
        u.zebraHighThreshold = cfg.zebraHighThreshold;
        u.zebraMidThreshold = cfg.zebraMidThreshold;
        u.frameMatteOpacity = cfg.frameMatteOpacity;
        u.targetAspectRatio = CMFrameGuideTargetRatio(cfg.frameGuideAspect);
        u.viewportAspectRatio = (drawableSize.height > 0) ? (float)(drawableSize.width / drawableSize.height) : (16.0f / 9.0f);
        u.lutSize = (_activeLUTTex && cfg.lutEnabled) ? (float)_activeLUTSize : 0.0f;
        u.frameCounter = _frameCounter++;
        u.texelSize = (vector_float2){1.0f / (float)videoSize.width, 1.0f / (float)videoSize.height};
        u.pixelFormat = pixelFormat;
        // P2-2 animation uniforms (contract §7 P2-2)
        u.peakingMix = fx.peakingMix;
        u.reveal = fx.reveal;
        u.falseColorMix = fx.falseColorMix;
        u.zebraMix = fx.zebraMix;

        uint32_t flags = 0;
        if (hasVideo) flags |= CMShaderFlagHasVideoFrame;
        if (cfg.isFullRangeYUV) flags |= CMShaderFlagFullRangeYUV;
        if (cfg.lutEnabled && _activeLUTTex) flags |= CMShaderFlagLUTEnabled;
        // Latched FX flags stay set until their fade-out reaches 0 (contract P2-2)
        if (fx.falseColorActive) flags |= CMShaderFlagFalseColor;
        if (fx.zebraActive) flags |= CMShaderFlagZebraHigh;
        if (fx.zebraActive && fx.zebraMidActive) flags |= CMShaderFlagZebraMid;
        if (fx.peakingActive) flags |= CMShaderFlagPeaking;
        if (fx.peakingActive && fx.peakingMonoActive) flags |= CMShaderFlagPeakingMono;
        if (cfg.isSignalLost) flags |= CMShaderFlagSignalLost;
        u.flags = flags;

        // 1. Single Render Pass (main viewport)
        MTLRenderPassDescriptor *passDesc = [MTLRenderPassDescriptor renderPassDescriptor];
        passDesc.colorAttachments[0].texture = drawable.texture;
        passDesc.colorAttachments[0].loadAction = MTLLoadActionClear;
        passDesc.colorAttachments[0].clearColor = MTLClearColorMake(0.0, 0.0, 0.0, 1.0);
        passDesc.colorAttachments[0].storeAction = MTLStoreActionStore;

        id<MTLRenderCommandEncoder> enc = [cmdBuf renderCommandEncoderWithDescriptor:passDesc];
        [enc setRenderPipelineState:_renderPipeline];
        [enc setVertexBytes:&u length:sizeof(u) atIndex:0];
        [enc setFragmentBytes:&u length:sizeof(u) atIndex:0];
        [enc setFragmentTexture:yTex atIndex:0];
        [enc setFragmentTexture:uOrCbCrTex atIndex:1];
        [enc setFragmentTexture:vTex atIndex:2];
        [enc setFragmentTexture:(_activeLUTTex ?: _dummyLUTTex) atIndex:3];
        [enc drawPrimitives:MTLPrimitiveTypeTriangleStrip vertexStart:0 vertexCount:4];
        [enc endEncoding];

        // 2. Optional 4x4 Downsampled Compute Pass for Scopes (throttled to 30Hz)
        BOOL dispatchHist = NO;
        BOOL dispatchWave = NO;
        CFTimeInterval now = CACurrentMediaTime();
        if (hasVideo && cfg.scopeMode != CMScopeModeOff && !_scopeInFlight && (now - _lastScopeTime >= kCMScopeMinInterval)) {
            uint32_t fullRangeFlag = cfg.isFullRangeYUV ? 1u : 0u;
            vector_uint2 scopeFlags = (vector_uint2){fullRangeFlag, pixelFormat};
            NSUInteger sampleW = ((NSUInteger)videoSize.width + 3) / 4;
            NSUInteger sampleH = ((NSUInteger)videoSize.height + 3) / 4;
            MTLSize tgSize = MTLSizeMake(16, 16, 1);
            MTLSize gridSize = MTLSizeMake((sampleW + 15) / 16, (sampleH + 15) / 16, 1);

            if ((cfg.scopeMode == CMScopeModeHistogramLuma || cfg.scopeMode == CMScopeModeHistogramRGB) && _histogramPipeline) {
                memset(_histogramBuffer.contents, 0, kCMHistogramBinCount * sizeof(uint32_t));
                id<MTLComputeCommandEncoder> comp = [cmdBuf computeCommandEncoder];
                [comp setComputePipelineState:_histogramPipeline];
                [comp setTexture:yTex atIndex:0];
                [comp setTexture:uOrCbCrTex atIndex:1];
                [comp setTexture:vTex atIndex:2];
                [comp setBuffer:_histogramBuffer offset:0 atIndex:0];
                [comp setBytes:&scopeFlags length:sizeof(vector_uint2) atIndex:1];
                [comp dispatchThreadgroups:gridSize threadsPerThreadgroup:tgSize];
                [comp endEncoding];
                dispatchHist = YES;
            } else if (cfg.scopeMode == CMScopeModeWaveformLuma && _waveformPipeline) {
                memset(_waveformBuffer.contents, 0, kCMWaveformGridCount * sizeof(uint32_t));
                id<MTLComputeCommandEncoder> comp = [cmdBuf computeCommandEncoder];
                [comp setComputePipelineState:_waveformPipeline];
                [comp setTexture:yTex atIndex:0];
                [comp setBuffer:_waveformBuffer offset:0 atIndex:0];
                [comp setBytes:&fullRangeFlag length:sizeof(uint32_t) atIndex:1];
                [comp dispatchThreadgroups:gridSize threadsPerThreadgroup:tgSize];
                [comp endEncoding];
                dispatchWave = YES;
            }

            if (dispatchHist || dispatchWave) {
                _scopeInFlight = YES;
                _lastScopeTime = now;
            }
        }

        [cmdBuf presentDrawable:drawable];

        __weak typeof(self) weakSelf = self;
        [cmdBuf addCompletedHandler:^(id<MTLCommandBuffer> buffer) {
            if (cvYTex) CFRelease(cvYTex);
            if (cvCbCrTex) CFRelease(cvCbCrTex);
            __strong typeof(weakSelf) strongSelf = weakSelf;
            if (strongSelf) {
                dispatch_semaphore_signal(strongSelf->_inFlightSemaphore);
                if (dispatchHist || dispatchWave) {
                    NSData *copied = nil;
                    if (dispatchHist) {
                        copied = [NSData dataWithBytes:strongSelf->_histogramBuffer.contents
                                                length:kCMHistogramBinCount * sizeof(uint32_t)];
                    } else if (dispatchWave) {
                        copied = [NSData dataWithBytes:strongSelf->_waveformBuffer.contents
                                                length:kCMWaveformGridCount * sizeof(uint32_t)];
                    }
                    strongSelf->_scopeInFlight = NO;
                    dispatch_async(dispatch_get_main_queue(), ^{
                        id<CMMetalRendererScopeDelegate> del = strongSelf.scopeDelegate;
                        if (dispatchHist && [del respondsToSelector:@selector(metalRenderer:didUpdateHistogramBins:)]) {
                            [del metalRenderer:strongSelf didUpdateHistogramBins:(const uint32_t *)copied.bytes];
                        } else if (dispatchWave && [del respondsToSelector:@selector(metalRenderer:didUpdateWaveformGrid:)]) {
                            [del metalRenderer:strongSelf didUpdateWaveformGrid:(const uint32_t *)copied.bytes];
                        }
                    });
                }
            }
        }];

        [cmdBuf commit];
    }
}

@end
