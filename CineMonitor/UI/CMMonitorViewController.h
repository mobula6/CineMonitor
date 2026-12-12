//
//  CMMonitorViewController.h
//  CineMonitor
//
//  Main cinema monitor view controller for iPad Pro 10.5 (4:3, 1112x834pt, iOS 10.3.3).
//  Orchestrates Metal 1.2 zero-copy viewport, 4:3 zero-occlusion HUD, gestures,
//  and clean delegate hooks for Protocol & Media layers.
//

#import <UIKit/UIKit.h>
#import <CoreVideo/CoreVideo.h>
#import "../Render/CMRenderConfig.h"
#import "../Protocol/CMCameraState.h"
#import "../Protocol/CMProtocolBridge.h"
#import "CMTopBarView.h"
#import "CMConnectionSheetView.h"

NS_ASSUME_NONNULL_BEGIN

@class CMMonitorViewController;

@protocol CMMonitorControlDelegate <NSObject>
@optional
// Connection & Discovery
- (void)monitorViewControllerDidRequestRefreshDiscovery:(CMMonitorViewController *)vc;
- (void)monitorViewController:(CMMonitorViewController *)vc
        didRequestConnectHost:(NSString *)host
                         port:(uint16_t)port
                   deviceName:(nullable NSString *)deviceName
                          pin:(nullable NSString *)pin;

// Camera Controls (forwarded to Blackmagic Remote Camera DataChannel)
- (void)monitorViewControllerDidToggleRecord:(CMMonitorViewController *)vc;
- (void)monitorViewController:(CMMonitorViewController *)vc
         didChangeCameraParam:(CMTopParamSlot)slot
                        value:(double)value;
- (void)monitorViewController:(CMMonitorViewController *)vc
          didToggleAutoForParam:(CMTopParamSlot)slot
                       isAuto:(BOOL)isAuto;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectZoomFactor:(float)zoomFactor;
- (void)monitorViewController:(CMMonitorViewController *)vc didSelectLensCameraId:(NSString *)cameraId;
- (void)monitorViewController:(CMMonitorViewController *)vc didChangeFocusNormalized:(float)focusValue;
- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAutoFocus:(BOOL)autoFocus;
- (void)monitorViewController:(CMMonitorViewController *)vc didToggleAudioMute:(BOOL)muted;
@end

@interface CMMonitorViewController : UIViewController

@property (nonatomic, weak, nullable) id<CMMonitorControlDelegate> controlDelegate;
@property (nonatomic, assign, readonly) CMRenderConfig renderConfig;

/// Push a decoded NV12 CVPixelBufferRef from VideoToolbox (thread-safe).
- (void)pushVideoPixelBuffer:(CVPixelBufferRef)pixelBuffer;

/// Push a decoded 3-plane YUV420P frame from FFmpeg HEVC NEON decoder (zero CPU conversion).
- (void)pushYUV420PPlaneY:(const uint8_t *)y
                  strideY:(int)sy
                   planeU:(const uint8_t *)u
                  strideU:(int)su
                   planeV:(const uint8_t *)v
                  strideV:(int)sv
                    width:(int)w
                   height:(int)h;

/// Directly bind Protocol layer CMCameraState + CMSessionState + Media telemetry into the HUD.
- (void)updateWithCameraState:(CMCameraState *)state
                 sessionState:(CMSessionState)sessionState
                 networkRTTMs:(NSInteger)rttMs
                  bitrateMbps:(double)bitrateMbps
                  receivedFPS:(double)fps
             reconnectAttempt:(NSInteger)attempt;

/// Update top HUD telemetry (FPS, Shutter, ISO, WB, Timecode, Battery, Storage, Network, Reconnect).
- (void)updateTelemetry:(CMCameraHUDTelemetry *)telemetry;

/// Update bottom dual-channel audio meter (dBFS: -60.0 .. 0.0).
- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB;

/// Update Bonjour discovered cameras inside the connection sheet.
- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras;

/// Present or dismiss connection sheet & PIN prompt.
- (void)presentConnectionSheet;
- (void)dismissConnectionSheet;
- (void)promptForPINOnHost:(NSString *)host
                      port:(uint16_t)port
                deviceName:(nullable NSString *)deviceName
              errorMessage:(nullable NSString *)errorMsg;
- (void)notifyPINAuthFailed:(nullable NSString *)message;

/// Load a .cube 3D LUT file into the Metal renderer.
- (BOOL)loadLUTAtPath:(NSString *)filePath error:(NSError * _Nullable * _Nullable)error;

@end

NS_ASSUME_NONNULL_END
