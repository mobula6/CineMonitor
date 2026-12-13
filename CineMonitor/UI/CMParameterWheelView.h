//
//  CMParameterWheelView.h
//  CineMonitor
//
//  Zero-occlusion in-place parameter adjustment bar anchored to top strip (v0.4.1):
//  - Non-lens params: preset chips + 120Hz horizontal tick ruler.
//  - Lens / Zoom mode: dynamic real physical lenses (Auto Switch + Locked lenses),
//    large live zoom readout & lens badge directly above center needle,
//    and native 120Hz CMZoomRulerView wired to unified CMZoomController state machine.
//

#import <UIKit/UIKit.h>
#import "CMTopBarView.h"
#import "../Protocol/CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

@class CMParameterWheelView;

@protocol CMParameterWheelViewDelegate <NSObject>
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectSlot:(CMTopParamSlot)slot value:(double)value displayLabel:(NSString *)label;
- (void)parameterWheel:(CMParameterWheelView *)wheel didToggleAuto:(BOOL)isAuto forSlot:(CMTopParamSlot)slot;
- (void)parameterWheelDidDismiss:(CMParameterWheelView *)wheel;
@optional
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens;
- (void)parameterWheelDidEnableAutoLensSwitching:(CMParameterWheelView *)wheel;
- (void)parameterWheelDidBeginZoomInteraction:(CMParameterWheelView *)wheel;
- (void)parameterWheel:(CMParameterWheelView *)wheel didUpdateTargetGlobalZoom:(float)globalZoom;
- (void)parameterWheel:(CMParameterWheelView *)wheel didEndZoomInteractionWithFinalZoom:(float)globalZoom;
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShootingFPSNum:(uint32_t)num den:(uint32_t)den;
- (void)parameterWheel:(CMParameterWheelView *)wheel didChangeShutterDisplayMode:(CMShutterDisplayMode)mode;
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterSpeedDen:(uint32_t)den;
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterAngle:(float)angleDegrees;
@end

@interface CMParameterWheelView : UIView

@property (nonatomic, weak, nullable) id<CMParameterWheelViewDelegate> delegate;
@property (nonatomic, assign, readonly) CMTopParamSlot activeSlot;
@property (nonatomic, assign, readonly) BOOL isZoomInteracting;

/// Configure and display the wheel for a standard parameter slot (ISO / WB).
- (void)configureForSlot:(CMTopParamSlot)slot
            currentValue:(double)currentValue
                  isAuto:(BOOL)isAuto;

/// Configure discrete fixed recording FPS buttons (NO continuous slider; decoupled from monitor FPS).
- (void)configureForDiscreteFPSWithOptions:(NSArray<CMShootingFrameRateOption *> *)options
                                currentNum:(uint32_t)curNum
                                currentDen:(uint32_t)curDen
                               isRecording:(BOOL)isRecording;

/// Configure dual-mode Shutter panel (Angle vs Speed segmented switch + filtered discrete options + Auto/Manual).
- (void)configureForShutterWithMode:(CMShutterDisplayMode)mode
                           speedDen:(uint32_t)speedDen
                              angle:(float)angle
                             isAuto:(BOOL)isAuto
                 availableSpeedDens:(NSArray<NSNumber *> *)speedDens
                    availableAngles:(NSArray<NSNumber *> *)angles;

/// Configure dynamic physical lens picker + 120Hz continuous zoom ruler from CMCameraState.
- (void)configureForLensPickerWithLenses:(NSArray<CMCameraLens *> *)lenses
                          activeCameraId:(nullable NSString *)activeCameraId
                            isLensLocked:(BOOL)isLensLocked
                              zoomFactor:(float)zoomFactor
                                 zoomMin:(float)zoomMin
                                 zoomMax:(float)zoomMax
                            opticalStops:(NSArray<NSNumber *> *)opticalStops;

/// Sync camera readback into open lens/zoom panel (automatically ignored while dragging).
- (void)syncLensStateFromCamera:(CMCameraState *)state isLensLocked:(BOOL)isLensLocked;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
