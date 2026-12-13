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
@end

@interface CMParameterWheelView : UIView

@property (nonatomic, weak, nullable) id<CMParameterWheelViewDelegate> delegate;
@property (nonatomic, assign, readonly) CMTopParamSlot activeSlot;
@property (nonatomic, assign, readonly) BOOL isZoomInteracting;

/// Configure and display the wheel for a non-lens top parameter slot (FPS/Shutter/ISO/WB).
- (void)configureForSlot:(CMTopParamSlot)slot
            currentValue:(double)currentValue
                  isAuto:(BOOL)isAuto;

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
