#import "AppDelegate.h"
#import <Metal/Metal.h>
#import <QuartzCore/CAMetalLayer.h>
#import <QuartzCore/QuartzCore.h>
#import <signal.h>

#if !defined(CM_SMOKE_ONLY)
#import "CMSessionCoordinator.h"
#import "../UI/CMMonitorViewController.h"
#import "../UI/CMCompatibility.h"
#import "../UI/CMPreferences.h"
#endif

#if defined(CM_SMOKE_ONLY)

#pragma mark - Metal 1.2 Runtime Smoke View (Used only in --smoke builds)

static NSString *const kCMSmokeMetalSource =
@"#include <metal_stdlib>\n"
 "using namespace metal;\n"
 "struct VertexOut { float4 position [[position]]; float2 uv; };\n"
 "vertex VertexOut cm_smoke_vert(uint vid [[vertex_id]]) {\n"
 "    const float2 pos[4] = { float2(-1,-1), float2(1,-1), float2(-1,1), float2(1,1) };\n"
 "    const float2 uv[4]  = { float2(0,1), float2(1,1), float2(0,0), float2(1,0) };\n"
 "    VertexOut out; out.position = float4(pos[vid], 0.0, 1.0); out.uv = uv[vid]; return out;\n"
 "}\n"
 "fragment float4 cm_smoke_frag(VertexOut in [[stage_in]], constant float &phase [[buffer(0)]]) {\n"
 "    if (in.uv.y < 0.75) {\n"
 "        int bar = clamp(int(floor(in.uv.x * 7.0)), 0, 6);\n"
 "        float3 colors[7] = {\n"
 "            float3(0.75,0.75,0.75), float3(0.75,0.75,0.0), float3(0.0,0.75,0.75),\n"
 "            float3(0.0,0.75,0.0), float3(0.75,0.0,0.75), float3(0.75,0.0,0.0), float3(0.0,0.0,0.75)\n"
 "        };\n"
 "        return float4(colors[bar], 1.0);\n"
 "    }\n"
 "    float ramp = fract(in.uv.x + phase * 0.05);\n"
 "    return float4(ramp, ramp, ramp, 1.0);\n"
 "}\n";

@interface CMMetalSmokeView : UIView
@property (nonatomic, readonly) CAMetalLayer *metalLayer;
@end
@implementation CMMetalSmokeView
+ (Class)layerClass { return [CAMetalLayer class]; }
- (CAMetalLayer *)metalLayer { return (CAMetalLayer *)self.layer; }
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
- (BOOL)prefersStatusBarHidden { return YES; }
- (UIInterfaceOrientationMask)supportedInterfaceOrientations { return UIInterfaceOrientationMaskAll; }
- (void)viewDidLoad {
    [super viewDidLoad];
    self.view.backgroundColor = [UIColor blackColor];
    self.metalView = [[CMMetalSmokeView alloc] initWithFrame:CGRectZero];
    [self.view addSubview:self.metalView];
    self.statusLabel = [[UILabel alloc] initWithFrame:CGRectZero];
    self.statusLabel.backgroundColor = [UIColor colorWithRed:13.0/255.0 green:14.0/255.0 blue:16.0/255.0 alpha:1.0];
    self.statusLabel.textColor = [UIColor whiteColor];
    self.statusLabel.font = [UIFont monospacedDigitSystemFontOfSize:13.0 weight:UIFontWeightMedium];
    self.statusLabel.textAlignment = NSTextAlignmentCenter;
    [self.view addSubview:self.statusLabel];

    self.device = MTLCreateSystemDefaultDevice();
    CAMetalLayer *layer = self.metalView.metalLayer;
    layer.device = self.device;
    layer.pixelFormat = MTLPixelFormatBGRA8Unorm;
    layer.framebufferOnly = YES;
    layer.contentsScale = [UIScreen mainScreen].scale;
    self.commandQueue = [self.device newCommandQueue];
    MTLCompileOptions *opts = [[MTLCompileOptions alloc] init];
    opts.languageVersion = MTLLanguageVersion1_2;
    id<MTLLibrary> lib = [self.device newLibraryWithSource:kCMSmokeMetalSource options:opts error:nil];
    MTLRenderPipelineDescriptor *desc = [[MTLRenderPipelineDescriptor alloc] init];
    desc.vertexFunction = [lib newFunctionWithName:@"cm_smoke_vert"];
    desc.fragmentFunction = [lib newFunctionWithName:@"cm_smoke_frag"];
    desc.colorAttachments[0].pixelFormat = MTLPixelFormatBGRA8Unorm;
    self.pipelineState = [self.device newRenderPipelineStateWithDescriptor:desc error:nil];
    self.statusLabel.text = [NSString stringWithFormat:@"CineMonitor Smoke OK | GPU: %@", self.device.name ?: @"Metal"];
    self.displayLink = [CADisplayLink displayLinkWithTarget:self selector:@selector(renderFrame:)];
    self.displayLink.preferredFramesPerSecond = 60;
    [self.displayLink addToRunLoop:[NSRunLoop mainRunLoop] forMode:NSRunLoopCommonModes];
}
- (void)viewDidLayoutSubviews {
    [super viewDidLayoutSubviews];
    CGRect b = self.view.bounds;
    self.statusLabel.frame = CGRectMake(0, 0, b.size.width, 44.0);
    CGFloat h = floor(b.size.width * 9.0 / 16.0);
    self.metalView.frame = CGRectMake(0, floor((b.size.height - h) * 0.5), b.size.width, h);
    CGFloat s = [UIScreen mainScreen].scale;
    self.metalView.metalLayer.drawableSize = CGSizeMake(b.size.width * s, h * s);
}
- (void)renderFrame:(CADisplayLink *)link {
    self.phase += (float)link.duration;
    @autoreleasepool {
        id<CAMetalDrawable> d = [self.metalView.metalLayer nextDrawable];
        if (!d) return;
        MTLRenderPassDescriptor *p = [MTLRenderPassDescriptor renderPassDescriptor];
        p.colorAttachments[0].texture = d.texture;
        p.colorAttachments[0].loadAction = MTLLoadActionClear;
        p.colorAttachments[0].storeAction = MTLStoreActionStore;
        id<MTLCommandBuffer> cb = [self.commandQueue commandBuffer];
        id<MTLRenderCommandEncoder> enc = [cb renderCommandEncoderWithDescriptor:p];
        [enc setRenderPipelineState:self.pipelineState];
        [enc setFragmentBytes:&_phase length:sizeof(float) atIndex:0];
        [enc drawPrimitives:MTLPrimitiveTypeTriangleStrip vertexStart:0 vertexCount:4];
        [enc endEncoding];
        [cb presentDrawable:d];
        [cb commit];
    }
}
- (void)dealloc { [self.displayLink invalidate]; }
@end

#endif

#pragma mark - AppDelegate

@interface AppDelegate ()
#if !defined(CM_SMOKE_ONLY)
@property (nonatomic, strong) CMSessionCoordinator *sessionCoordinator;
@property (nonatomic, weak) CMMonitorViewController *monitorViewController;
@property (nonatomic, strong) dispatch_source_t sigtermSource;
#endif
@end

@implementation AppDelegate

- (BOOL)application:(UIApplication *)application didFinishLaunchingWithOptions:(NSDictionary *)launchOptions {
    application.idleTimerDisabled = YES;

    self.window = [[UIWindow alloc] initWithFrame:[UIScreen mainScreen].bounds];
    self.window.backgroundColor = [UIColor blackColor];

#if defined(CM_SMOKE_ONLY)
    self.window.rootViewController = [[CMMetalSmokeViewController alloc] init];
#else
    // P1-15: iOS 10-compatible lifecycle self-check + version/capability logging.
    // Legacy AppDelegate + strong UIWindow is used on every iOS version (no UIApplicationSceneManifest);
    // iOS 13+ dark style is applied only when the API is present at runtime.
    CMLogVersionSelfCheck();
    CMApplyDarkInterfaceStyleIfAvailable(self.window);

    CMMonitorViewController *monitorVC = [[CMMonitorViewController alloc] init];
    self.monitorViewController = monitorVC;
    self.sessionCoordinator = [[CMSessionCoordinator alloc] initWithMonitorViewController:monitorVC];
    self.window.rootViewController = monitorVC;

    // Handle SIGTERM cleanly (e.g., before dev redeploys) so DisconnectEvent is sent to the camera.
    signal(SIGTERM, SIG_IGN);
    self.sigtermSource = dispatch_source_create(DISPATCH_SOURCE_TYPE_SIGNAL, SIGTERM, 0, dispatch_get_main_queue());
    __weak typeof(self) weakSelf = self;
    dispatch_source_set_event_handler(self.sigtermSource, ^{
        __strong typeof(weakSelf) s = weakSelf;
        if (!s) return;
        [CMPreferences savePersistedPreferences];
        [s.sessionCoordinator shutdownCleanly];
        dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(3550 * NSEC_PER_MSEC)),
                       dispatch_get_main_queue(), ^{
            exit(0);
        });
    });
    dispatch_resume(self.sigtermSource);
#endif

    [self.window makeKeyAndVisible];

#if !defined(CM_SMOKE_ONLY)
    [self.sessionCoordinator start];
#endif
    return YES;
}

- (void)applicationDidBecomeActive:(UIApplication *)application {
#if !defined(CM_SMOKE_ONLY)
    // P1-15: retry discovery after returning from Settings (local network permission on iOS 14+).
    [self.sessionCoordinator handleAppDidBecomeActive];
#endif
}

- (void)applicationWillTerminate:(UIApplication *)application {
#if !defined(CM_SMOKE_ONLY)
    [CMPreferences savePersistedPreferences];
    [self.sessionCoordinator shutdownCleanly];
#endif
}

- (UIInterfaceOrientationMask)application:(UIApplication *)application
  supportedInterfaceOrientationsForWindow:(UIWindow *)window {
    return UIInterfaceOrientationMaskAll;
}

@end
