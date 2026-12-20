//
//  CMGuideConfigPanel.h
//  CineMonitor
//
//  P1-10 / P1-11 "Guides & Safe Area" bottom-anchored floating panel (v0.4.5):
//  - Frame Reference: Off / 2.39:1 / 2.00:1 / 1.85:1 / 9:16
//  - Overlays: Thirds / Center Cross / Safe Area
//  - Matte Density: Light / Medium / Deep (0.50 / 0.75 / 1.00) + hint (disabled when aspect Off)
//  - Safe Area: Follow Picture / 16:9 / 4:3 / 1:1 / 2.39:1 / 9:16 / Custom (W:H 1..300),
//    Width 50–100% (step 5%, default 90%)
//  Every change is applied immediately through the delegate (panel stays open; Done/outside closes).
//

#import <UIKit/UIKit.h>
#import "../Render/CMRenderConfig.h"

NS_ASSUME_NONNULL_BEGIN

@class CMGuideConfigPanel;

@protocol CMGuideConfigPanelDelegate <NSObject>
- (void)guideConfigPanel:(CMGuideConfigPanel *)panel didChangeRenderConfig:(CMRenderConfig)config;
- (void)guideConfigPanelDidRequestDismiss:(CMGuideConfigPanel *)panel;
@end

@interface CMGuideConfigPanel : UIView

@property (nonatomic, weak, nullable) id<CMGuideConfigPanelDelegate> delegate;

- (void)configureWithRenderConfig:(CMRenderConfig)config;
- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
