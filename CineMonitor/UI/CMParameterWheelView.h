//
//  CMParameterWheelView.h
//  CineMonitor
//
//  Inline parameter editor within the full top strip:
//  - Slot morph expansion: selected slot frame -> editor frame (240ms),
//    other 4 slots compress/fade, timecode hides, controls appear together.
//  - ISO: camera-range presets + continuous ruler (P1-14).
//  - WB: [CCT | Tint] segmented + gradient bar (CMWBGradientView) + presets + 220ms sweep.
//  - Shutter: [Angle | Speed] segmented + continuous ruler (11.25–360 step 0.5 / 1..8000 log).
//  - Discrete FPS: recording-locked chips + hint.
//  - Lens: Auto/physical lens chips + 120Hz zoom ruler + readout/badge.
//  - Selection commits immediately. Done or a background tap ends editing.
//

#import <UIKit/UIKit.h>
#import "CMTopBarView.h"
#import "../Protocol/CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

@class CMParameterWheelView;

@protocol CMParameterWheelViewDelegate <NSObject>
// Legacy display compatibility (I4 must NOT re-send ISO/WB/Shutter writes from didSelectSlot;
// it is only called on commit for HUD label/cache refresh).
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectSlot:(CMTopParamSlot)slot value:(double)value displayLabel:(NSString *)label;
- (void)parameterWheel:(CMParameterWheelView *)wheel didToggleAuto:(BOOL)isAuto forSlot:(CMTopParamSlot)slot;
- (void)parameterWheelDidDismiss:(CMParameterWheelView *)wheel;

// P1-7 / contract §4.3 E (required; I4 implements).
// Continuous drag (non-final): I4 calls setX...final:NO. Value units:
//   ISO -> ISO integer; WB -> Kelvin integer (or Tint integer when wheel.isTintMode == YES);
//   Shutter -> Angle mode: degrees (11.25..360, step 0.5); Speed mode: denominator Double (1..8000 log).
- (void)parameterWheel:(CMParameterWheelView *)wheel didUpdateSlot:(CMTopParamSlot)slot value:(double)value isAuto:(BOOL)isAuto;
// Release / preset chip / continuous commit (final): I4 calls setX...final:YES.
- (void)parameterWheel:(CMParameterWheelView *)wheel didCommitSlot:(CMTopParamSlot)slot value:(double)value isAuto:(BOOL)isAuto;
@optional
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectLensCameraId:(NSString *)cameraId lockLens:(BOOL)lockLens;
- (void)parameterWheelDidEnableAutoLensSwitching:(CMParameterWheelView *)wheel;
- (void)parameterWheelDidBeginZoomInteraction:(CMParameterWheelView *)wheel;
- (void)parameterWheel:(CMParameterWheelView *)wheel didUpdateTargetGlobalZoom:(float)globalZoom;
- (void)parameterWheel:(CMParameterWheelView *)wheel didEndZoomInteractionWithFinalZoom:(float)globalZoom;
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShootingFPSNum:(uint32_t)num den:(uint32_t)den;
- (void)parameterWheel:(CMParameterWheelView *)wheel didChangeShutterDisplayMode:(CMShutterDisplayMode)mode;
// Legacy discrete preset callbacks (kept for compatibility; continuous drags use didUpdateSlot/didCommitSlot).
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterSpeedDen:(uint32_t)den;
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectShutterAngle:(float)angleDegrees;
@end

@interface CMParameterWheelView : UIView

@property (nonatomic, weak, nullable) id<CMParameterWheelViewDelegate> delegate;
@property (nonatomic, assign, readonly) CMTopParamSlot activeSlot;
@property (nonatomic, assign, readonly) BOOL isZoomInteracting;
/// YES during any continuous drag (ISO / WB / Tint / Shutter / Lens zoom). NO after commit.
@property (nonatomic, assign, readonly) BOOL isDragging;
/// Current shutter display mode (I4 uses it to interpret SHUTTER didUpdate/Commit value units).
@property (nonatomic, assign, readonly) CMShutterDisplayMode shutterDisplayMode;
/// YES while the WB editor is showing its Tint sub-mode (WB slot value is then an integer tint).
@property (nonatomic, assign, readonly) BOOL isTintMode;

/// Optional explicit top bar reference for slot-morph chrome; when nil the view auto-discovers
/// a sibling CMTopBarView added by the view controller.
@property (nonatomic, weak, nullable) CMTopBarView *topBarView;

/// P1-13: while YES, syncLensStateFromCamera ignores camera zoom readback (I4 sets this from
/// zoomState.isTargetAuthoritative).
@property (nonatomic, assign) BOOL suppressReadback;

// MARK: - P1-14 dynamic-range configuration (frozen)

- (void)configureForSlot:(CMTopParamSlot)slot
            currentValue:(double)currentValue
                  isAuto:(BOOL)isAuto
                minValue:(double)minValue
                maxValue:(double)maxValue
               stepValue:(double)stepValue
            presetValues:(NSArray<NSNumber *> *)presetValues
            presetTitles:(NSArray<NSString *> *)presetTitles;

/// Range not yet reported by camera: title/live "--"; ruler/presets/AUTO disabled (alpha 0.4).
- (void)showRangeUnavailableForSlot:(CMTopParamSlot)slot;

- (void)syncISOStateFromCamera:(CMCameraState *)state;
- (void)syncWBStateFromCamera:(CMCameraState *)state;
- (void)syncTintStateFromCamera:(CMCameraState *)state;

// MARK: - Legacy / specialized configuration

- (void)configureForSlot:(CMTopParamSlot)slot
            currentValue:(double)currentValue
                  isAuto:(BOOL)isAuto;

- (void)configureForDiscreteFPSWithOptions:(NSArray<CMShootingFrameRateOption *> *)options
                                currentNum:(uint32_t)curNum
                                currentDen:(uint32_t)curDen
                               isRecording:(BOOL)isRecording;

- (void)configureForShutterWithMode:(CMShutterDisplayMode)mode
                           speedDen:(uint32_t)speedDen
                              angle:(float)angle
                             isAuto:(BOOL)isAuto
                 availableSpeedDens:(NSArray<NSNumber *> *)speedDens
                    availableAngles:(NSArray<NSNumber *> *)angles;

- (void)configureForLensPickerWithLenses:(NSArray<CMCameraLens *> *)lenses
                          activeCameraId:(nullable NSString *)activeCameraId
                            isLensLocked:(BOOL)isLensLocked
                              zoomFactor:(float)zoomFactor
                                 zoomMin:(float)zoomMin
                                 zoomMax:(float)zoomMax
                            opticalStops:(NSArray<NSNumber *> *)opticalStops;

- (void)syncLensStateFromCamera:(CMCameraState *)state isLensLocked:(BOOL)isLensLocked;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
