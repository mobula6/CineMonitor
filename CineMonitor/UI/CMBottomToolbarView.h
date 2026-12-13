//
//  CMBottomToolbarView.h
//  CineMonitor
//
//  104pt Bottom Monitoring Toolbar with 18pt anti-Control-Center bottom safe guard,
//  8 assist buttons (short tap toggle + long press mini config), dual-channel
//  peak-hold PPM/VU audio meter, and quick Clean/Rail/REC controls.
//

#import <UIKit/UIKit.h>
#import "../Render/CMRenderConfig.h"

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMMonitorToolType) {
    CMMonitorToolPeaking = 0,
    CMMonitorToolZebra,
    CMMonitorToolFalseColor,
    CMMonitorToolHistogram,
    CMMonitorToolWaveform,
    CMMonitorToolFrameGuide,
    CMMonitorToolLUT,
    CMMonitorToolTransform
};

@class CMBottomToolbarView;

@protocol CMBottomToolbarViewDelegate <NSObject>
- (void)bottomToolbar:(CMBottomToolbarView *)toolbar didTapTool:(CMMonitorToolType)tool anchorFrame:(CGRect)anchorFrame;
- (void)bottomToolbar:(CMBottomToolbarView *)toolbar didLongPressTool:(CMMonitorToolType)tool anchorFrame:(CGRect)anchorFrame;
- (void)bottomToolbarDidToggleAudioMute:(CMBottomToolbarView *)toolbar;
- (void)bottomToolbarDidTapCleanFeed:(CMBottomToolbarView *)toolbar;
- (void)bottomToolbarDidToggleRightRail:(CMBottomToolbarView *)toolbar;
- (void)bottomToolbarDidTapRecord:(CMBottomToolbarView *)toolbar;
@optional
- (void)bottomToolbarDidRequireHoldToStopHint:(CMBottomToolbarView *)toolbar;
@end

@interface CMBottomToolbarView : UIView

@property (nonatomic, weak, nullable) id<CMBottomToolbarViewDelegate> delegate;
@property (nonatomic, assign) BOOL audioMuted;
@property (nonatomic, assign) BOOL rightRailExpanded;
@property (nonatomic, assign) BOOL isRecording;
@property (nonatomic, assign) BOOL recordSafetyLockEnabled;

/// Sync active indicator bars on all 8 monitor assist buttons from CMRenderConfig.
- (void)syncWithRenderConfig:(CMRenderConfig)config;

/// Refresh all localized labels when language changes.
- (void)reloadLocalizedStrings;

/// Update dual-channel audio meter (levels in dBFS: -60.0 .. 0.0).
- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB;

@end

NS_ASSUME_NONNULL_END
