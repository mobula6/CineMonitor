//
//  CMTopBarView.h
//  CineMonitor
//
//  104pt Top HUD Bar (28pt system telemetry + 76pt 7-slot cinema parameter strip).
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

typedef NS_ENUM(NSInteger, CMTopParamSlot) {
    CMTopParamSlotNone = -1,
    CMTopParamSlotFPS = 0,
    CMTopParamSlotShutter,
    CMTopParamSlotLens,
    CMTopParamSlotISO,
    CMTopParamSlotWB
};

typedef NS_ENUM(NSInteger, CMConnectionStatus) {
    CMConnectionStatusDisconnected = 0,
    CMConnectionStatusConnecting,
    CMConnectionStatusConnected,
    CMConnectionStatusReconnecting
};

@interface CMCameraHUDTelemetry : NSObject
@property (nonatomic, assign) CMConnectionStatus connectionStatus;
@property (nonatomic, copy) NSString *deviceName;
@property (nonatomic, assign) NSInteger reconnectAttempt;

@property (nonatomic, assign) NSInteger batteryPercent;     // 0..100, -1 unknown
@property (nonatomic, copy) NSString *storageText;          // e.g. "128GB · 01:42"
@property (nonatomic, assign) NSInteger networkRTTMs;
@property (nonatomic, assign) double bitrateMbps;
@property (nonatomic, assign) double receivedFPS;

@property (nonatomic, copy) NSString *fpsText;              // e.g. "24.00"
@property (nonatomic, copy) NSString *shutterText;          // e.g. "180.0°"
@property (nonatomic, copy) NSString *lensText;             // e.g. "24mm f/1.6"
@property (nonatomic, copy) NSString *timecodeText;         // e.g. "00:14:32:18"
@property (nonatomic, copy) NSString *formatSubtitle;       // e.g. "STBY · 4K 24" or "REC · 4K 24"
@property (nonatomic, copy) NSString *isoText;              // e.g. "800"
@property (nonatomic, copy) NSString *wbText;               // e.g. "5600K"
@property (nonatomic, copy) NSString *tintText;             // e.g. "+2"
@property (nonatomic, copy) NSString *codecBadgeText;       // e.g. "ProRes 422"
@property (nonatomic, copy) NSString *colorSpaceBadgeText;  // e.g. "Apple Log"
@property (nonatomic, assign) BOOL isRecording;

+ (instancetype)defaultStandbyTelemetry;
@end

@class CMTopBarView;

@protocol CMTopBarViewDelegate <NSObject>
- (void)topBarView:(CMTopBarView *)topBar didSelectParamSlot:(CMTopParamSlot)slot;
- (void)topBarViewDidTapConnectionOrSettings:(CMTopBarView *)topBar;
@optional
- (void)topBarViewDidTapSettings:(CMTopBarView *)topBar;
@end

@interface CMTopBarView : UIView

@property (nonatomic, weak, nullable) id<CMTopBarViewDelegate> delegate;
@property (nonatomic, assign) CMTopParamSlot activeSlot;

- (void)updateWithTelemetry:(CMCameraHUDTelemetry *)telemetry;
- (void)reloadLocalizedStrings;

@end

NS_ASSUME_NONNULL_END
