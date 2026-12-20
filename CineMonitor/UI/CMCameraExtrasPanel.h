//
//  CMCameraExtrasPanel.h
//  CineMonitor
//
//  P2-4 "Camera Extras" panel (v0.4.5): stabilization / aperture / light / AE preference /
//  read-only scene presets and format/audio/zoom-transition readouts.
//  Writable controls only emit requests through the delegate; displayed state always
//  follows the latest camera readback (no optimistic persistence).
//

#import <UIKit/UIKit.h>
#import "../Protocol/CMCameraState.h"

NS_ASSUME_NONNULL_BEGIN

@class CMCameraExtrasPanel;

@protocol CMCameraExtrasPanelDelegate <NSObject>
- (void)cameraExtrasPanelDidRequestDismiss:(CMCameraExtrasPanel *)panel;
- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetStabilization:(int32_t)level;
- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetAperture:(float)aperture;
- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetLightEnabled:(BOOL)enabled value:(uint32_t)value;
- (void)cameraExtrasPanel:(CMCameraExtrasPanel *)panel didRequestSetAutoExposurePreference:(int32_t)pref;
@end

@interface CMCameraExtrasPanel : UIView

@property (nonatomic, weak, nullable) id<CMCameraExtrasPanelDelegate> delegate;

- (void)configureWithCameraState:(CMCameraState *)state
                       connected:(BOOL)connected
                   readOnlyProps:(NSSet<NSNumber *> *)readOnlyProps;
- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
