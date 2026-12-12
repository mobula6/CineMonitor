#import "AppDelegate.h"
#import <Metal/Metal.h>
#import <QuartzCore/CAMetalLayer.h>
#import <QuartzCore/QuartzCore.h>

#pragma mark - Metal 1.2 Runtime Smoke View (Fallback when CMMonitorViewController is absent)

static NSString *const kCMSmokeMetalSource =
@"#include <metal_stdlib>\n"
 "using namespace metal;\n"
 "struct VertexOut {\n"
 "    float4 position [[position]];\n"
 "    float2 uv;\n"
 "};\n"
 "vertex VertexOut cm_smoke_vert(uint vid [[vertex_id]]) {\n"
 "    const float2 pos[4] = {\n"
 "        float2(-1.0, -1.0), float2( 1.0, -1.0),\n"
 "        float2(-1.0,  1.0), float2( 1.0,  1.0)\n"
 "    };\n"
 "    const float2 uv[4] = {\n"
 "        float2(0.0, 1.0), float2(1.0, 1.0),\n"
 "        float2(0.0, 0.0), float2(1.0, 0.0)\n"
 "    };\n"
 "    VertexOut out;\n"
 "    out.position = float4(pos[vid], 0.0, 1.0);\n"
 "    out.uv = uv[vid];\n"
 "    return out;\n"
 "}\n"
 "fragment float4 cm_smoke_frag(VertexOut in [[stage_in]],\n"
 "                              constant float &phase [[buffer(0)]]) {\n"
 "    // 7-bar SMPTE-inspired color bars in top 75%, luma ramp in bottom 25%\n"
 "    if (in.uv.y < 0.75) {\n"
 "        int bar = clamp(int(floor(in.uv.x * 7.0)), 0, 6);\n"
 "        float3 colors[7] = {\n"
 "            float3(0.75, 0.75, 0.75), // Gray\n"
 "            float3(0.75, 0.75, 0.00), // Yellow\n"
 "            float3(0.00, 0.75, 0.75), // Cyan\n"
 "            float3(0.00, 0.75, 0.00), // Green\n"
 "            float3(0.75, 0.00, 0.75), // Magenta\n"
 "            float3(0.75, 0.00, 0.00), // Red\n"
 "            float3(0.00, 0.00, 0.75)  // Blue\n"
 "        };\n"
 "        return float4(colors[bar], 1.0);\n"
 "    } else {\n"
 "        float ramp = fract(in.uv.x + phase * 0.05);\n"
 "        return float4(ramp, ramp, ramp, 1.0);\n"
 "    }\n"
 "}\n";

@interface CMMetalSmokeView : UIView
@property (nonatomic, readonly) CAMetalLayer *metalLayer;
@end

@implementation CMMetalSmokeView
+ (Class)layerClass {
    return [CAMetalLayer class];
}
- (CAMetalLayer *)metalLayer {
    return (CAMetalLayer *)self.layer;
}
@end

@interface CMMetalSmokeViewController : UIViewController
@property (nonatomic, strong) CMMetalSmokeView *metalView;
@property (nonatomic, strong) UILabel *statusLabel;
@property (nonatomic, strong) id<MTLDevice> device;
@property (nonatomic, strong) id<MTLCommandQueue> commandQueue;
@property (nonatomic, strong) id<MTLRenderPipelineState> pipelineState;
@property (nonatomic, strong) CADisplayLink *displayLink;
@property (nonatomic, assign) float phase;
@end

@implementation CMMetalSmokeViewController

- (BOOL)prefersStatusBarHidden {
    return YES;
}

- (UIInterfaceOrientationMask)supportedInterfaceOrientations {
    return UIInterfaceOrientationMaskLandscape;
}

- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [UIColor blackColor];

    // 16:9 viewport centered in 1112x834 landscape canvas
    self.metalView = [[CMMetalSmokeView alloc] initWithFrame:CGRectZero];
    self.metalView.backgroundColor = [UIColor blackColor];
    [self.view addSubview:self.metalView];

    // Top telemetry strip (#0D0E10)
    self.statusLabel = [[UILabel alloc] initWithFrame:CGRectZero];
    self.statusLabel.backgroundColor = [UIColor colorWithRed:13.0/255.0 green:14.0/255.0 blue:16.0/255.0 alpha:1.0];
    self.statusLabel.textColor = [UIColor colorWithRed:242.0/255.0 green:244.0/255.0 blue:247.0/255.0 alpha:1.0];
    self.statusLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightMedium];
    self.statusLabel.textAlignment = NSTextAlignmentCenter;
    self.statusLabel.numberOfLines = 1;
    [self.view addSubview:self.statusLabel];

    [self setupMetal];
}

- (void)setupMetal {
    self.device = MTLCreateSystemDefaultDevice();
    if (!self.device) {
        self.statusLabel.text = @"CineMonitor Smoke | Metal Device UNAVAILABLE";
        return;
    }

    CAMetalLayer *layer = self.metalView.metalLayer;
    layer.device = self.device;
    layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
    layer.framebufferOnly = YES;
    layer.contentsScale = [UIScreen mainScreen].scale;

    self.commandQueue = [self.device newCommandQueue];

    CFTimeInterval t0 = CACurrentMediaTime();
    MTLCompileOptions *opts = [[MTLCompileOptions alloc] init];
    opts.languageVersion = MTLLanguageVersion1_2;
    NSError *compileErr = nil;
    id<MTLLibrary> lib = [self.device newLibraryWithSource:kCMSmokeMetalSource options:opts error:&compileErr];
    double compileMs = (CACurrentMediaTime() - t0) * 1000.0;

    if (!lib || compileErr) {
        self.statusLabel.text = [NSString stringWithFormat:@"CineMonitor | MSL Compile Error: %@",
                                 compileErr.localizedDescription ?: @"unknown"];
        return;
    }

    id<MTLFunction> vert = [lib newFunctionWithName:@"cm_smoke_vert"];
    id<MTLFunction> frag = [lib newFunctionWithName:@"cm_smoke_frag"];

    MTLRenderPipelineDescriptor *desc = [[MTLRenderPipelineDescriptor alloc] init];
    desc.vertexFunction = vert;
    desc.fragmentFunction = frag;
    desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;

    NSError *pipeErr = nil;
    self.pipelineState = [self.device newRenderPipelineStateWithDescriptor:desc error:&pipeErr];
    if (!self.pipelineState || pipeErr) {
        self.statusLabel.text = [NSString stringWithFormat:@"CineMonitor | Pipeline Error: %@",
                                 pipeErr.localizedDescription ?: @"unknown"];
        return;
    }

    CGSize screenPt = [UIScreen mainScreen].bounds.size;
    CGFloat scale = [UIScreen mainScreen].scale;
    self.statusLabel.text = [NSString stringWithFormat:
        @"CineMonitor Smoke OK | GPU: %@ | MSL 1.2 Runtime: %.1f ms | %.0fx%.0fpt @%.0fx | ProMotion 120Hz",
        self.device.name ?: @"Metal", compileMs, screenPt.width, screenPt.height, scale];

    self.displayLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(renderFrame:)];
    self.displayLink.preferredFramesPerSecond = 60;
    [self.displayLink addToRunLoop:[NSRunLoop mainRunLoop] forMode:NSRunLoopCommonModes];
}

- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGRect bounds = self.view.bounds;
    self.statusLabel.frame = CGRectMake(0.0, 0.0, bounds.size.width, 44.0);

    CGFloat targetH = floor(bounds.size.width * 9.0 / 16.0);
    if (targetH > bounds.size.height) {
        targetH = bounds.size.height;
    }
    CGFloat y = floor((bounds.size.height - targetH) * 0.5);
    self.metalView.frame = CGRectMake(0.0, y, bounds.size.width, targetH);

    CGFloat scale = [UIScreen mainScreen].scale;
    self.metalView.metalLayer.drawableSize = CGSizeMake(bounds.size.width * scale, targetH * scale);
}

- (void)renderFrame:(CADisplayLink *)link {
    if (!self.pipelineState || !self.commandQueue) return;
    self.phase += (float)link.duration;

    @autoreleasepool {
        id<CAMetalDrawable> drawable = [self.metalView.metalLayer nextDrawable];
        if (!drawable) return;

        MTLRenderPassDescriptor *pass = [MTLRenderPassDescriptor renderPassDescriptor];
        pass.colorAttachments[0].texture = drawable.texture;
        pass.colorAttachments[0].loadAction = MTLLoadActionClear;
        pass.colorAttachments[0].clearColor = MTLClearColorMake(0.0, 0.0, 0.0, 1.0);
        pass.colorAttachments[0].storeAction = MTLStoreActionStore;

        id<MTLCommandBuffer> cmdBuf = [self.commandQueue commandBuffer];
        id<MTLRenderCommandEncoder> enc = [cmdBuf renderCommandEncoderWithDescriptor:pass];
        [enc setRenderPipelineState:self.pipelineState];
        [enc setFragmentBytes:&_phase length:sizeof(float) atIndex:0];
        [enc drawPrimitives:MTLPrimitiveTypeTriangleStrip vertexStart:0 vertexCount:4];
        [enc endEncoding];

        [cmdBuf presentDrawable:drawable];
        [cmdBuf commit];
    }
}

- (void)dealloc {
    [self.displayLink invalidate];
}

@end

#pragma mark - AppDelegate

@implementation AppDelegate

- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)launchOptions {
    application.idleTimerDisabled = YES;

    self.window = [[UIWindow alloc] initWithFrame:[UIScreen mainScreen].bounds];
    self.window.backgroundColor = [UIColor blackColor];

    Class monitorClass = NSClassFromString(@"CMMonitorViewController");
    UIViewController *rootVC = monitorClass ? [[monitorClass alloc] init] : [[CMMetalSmokeViewController alloc] init];
    self.window.rootViewController = rootVC;
    [self.window makeKeyAndVisible];
    return YES;
}

- (UIInterfaceOrientationMask)application:(UIApplication *)application
  supportedInterfaceOrientationsForWindow:(UIWindow *)window {
    return UIInterfaceOrientationMaskLandscape;
}

@end
