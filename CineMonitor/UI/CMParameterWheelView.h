//
//  CMParameterWheelView.h
//  CineMonitor
//
//  Zero-occlusion in-place parameter adjustment bar anchored to top 76pt strip:
//  Left AUTO/MAN lock, center preset chips + 120Hz damped precision tick wheel, right DONE.
//

#import <UIKit/UIKit.h>
#import "CMTopBarView.h"

NS_ASSUME_NONNULL_BEGIN

@class CMParameterWheelView;

@protocol CMParameterWheelViewDelegate <NSObject>
- (void)parameterWheel:(CMParameterWheelView *)wheel didSelectSlot:(CMTopParamSlot)slot value:(double)value displayLabel:(NSString *)label;
- (void)parameterWheel:(CMParameterWheelView *)wheel didToggleAuto:(BOOL)isAuto forSlot:(CMTopParamSlot)slot;
- (void)parameterWheelDidDismiss:(CMParameterWheelView *)wheel;
@end

@interface CMParameterWheelView : UIView

@property (nonatomic, weak, nullable) id<CMParameterWheelViewDelegate> delegate;
@property (nonatomic, assign, readonly) CMTopParamSlot activeSlot;

/// Configure and display the wheel for a specific top parameter slot.
- (void)configureForSlot:(CMTopParamSlot)slot
            currentValue:(double)currentValue
                  isAuto:(BOOL)isAuto;

- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
