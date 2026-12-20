//
//  CMBottomToolbarView.h
//  CineMonitor
//
//  104pt Bottom Monitoring Toolbar with 18pt anti-Control-Center bottom safe guard,
//  8 assist buttons (short tap toggle + long press mini config), dual-channel
//  smoothed 15Hz audio meter (P2-3 via Media/CMMeterSmoother), and Clean/Rail/REC.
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

/// P2-3 frozen provider signature: pulls the latest audio levels + monotonic sample timestamp.
typedef void (^CMAudioLevelsProvider)(float *leftRMS, float *rightRMS, float *peakLeft, float *peakRight, BOOL *clipLeft, BOOL *clipRight, NSTimeInterval *timestampSec);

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
@property (nonatomic, assign) BOOL sideDock;
@property (nonatomic, assign) BOOL paletteOpen;
@property (nonatomic, assign) BOOL inlineTools;
@property (nonatomic, assign) BOOL horizontalRail;
@property (nonatomic, assign) BOOL isRecording;
@property (nonatomic, assign) BOOL recordSafetyLockEnabled;

/// P2-3: 15Hz timer pulls the latest levels through this provider (e.g. CMAudioEngine snapshot).
/// When nil, the smoother simply ticks (peak decay / silence timeout to -60 dB).
@property (nonatomic, copy, nullable) CMAudioLevelsProvider levelsProvider;

/// Sync active indicator bars on all 8 monitor assist buttons from CMRenderConfig.
- (void)syncWithRenderConfig:(CMRenderConfig)config;

/// Refresh all localized labels when language changes.
- (void)reloadLocalizedStrings;

/// P2-3: reset smoother + meter display to -60 dBFS (disconnect / stream stop / source switch).
- (void)resetMeter;

/// Legacy direct update (levels in dBFS: -60.0 .. 0.0). Kept for backwards compatibility;
/// new integration should set `levelsProvider` and call resetMeter on disconnect.
- (void)updateAudioLevelLeftDB:(float)leftDB
                       rightDB:(float)rightDB
                    peakLeftDB:(float)peakLeftDB
                   peakRightDB:(float)peakRightDB;

@end

NS_ASSUME_NONNULL_END
