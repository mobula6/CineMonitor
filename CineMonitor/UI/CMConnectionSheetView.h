//
//  CMConnectionSheetView.h
//  CineMonitor
//
//  Two-column dark professional camera discovery & connection sheet:
//  Bonjour device list + Manual IP:Port + PIN modal (Keychain-backed, zero hardcoded secrets).
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

@interface CMDiscoveredCameraItem : NSObject
@property (nonatomic, copy) NSString *name;
@property (nonatomic, copy) NSString *host;
@property (nonatomic, assign) uint16_t port;
@property (nonatomic, assign) BOOL online;
@property (nonatomic, assign) BOOL previouslyPaired;
@end

@class CMConnectionSheetView;

@protocol CMConnectionSheetViewDelegate <NSObject>
- (void)connectionSheetDidRequestRefreshDiscovery:(CMConnectionSheetView *)sheet;
- (void)connectionSheet:(CMConnectionSheetView *)sheet
     didRequestConnectHost:(NSString *)host
                      port:(uint16_t)port
                deviceName:(nullable NSString *)deviceName
                       pin:(nullable NSString *)pin;
- (void)connectionSheetDidDismiss:(CMConnectionSheetView *)sheet;
@end

@interface CMConnectionSheetView : UIView

@property (nonatomic, weak, nullable) id<CMConnectionSheetViewDelegate> delegate;

/// Refresh Bonjour discovered camera list.
- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras;

/// Display PIN challenge modal for a host (triggered when remote camera requires pairing PIN).
- (void)presentPINPromptForHost:(NSString *)host port:(uint16_t)port deviceName:(nullable NSString *)name errorMessage:(nullable NSString *)errorMsg;

/// Shake PIN box on invalid PIN without dismissing modal.
- (void)notifyPINAuthFailedWithMessage:(NSString *)message;

/// Dismiss PIN modal on success.
- (void)dismissPINPrompt;

/// Display a non-blocking error banner with one-tap Retry & Re-pair actions.
- (void)showConnectionError:(NSString *)reason
                    forHost:(nullable NSString *)host
                       port:(uint16_t)port
                 deviceName:(nullable NSString *)name;

/// Clear any displayed error banner.
- (void)clearConnectionError;

/// Refresh localized labels when language changes.
- (void)reloadLocalizedStrings;

/// Keychain helpers for saving/loading/clearing pairing PINs at runtime (never hardcoded).
+ (void)savePIN:(NSString *)pin forHost:(NSString *)host;
+ (nullable NSString *)savedPINForHost:(NSString *)host;
+ (void)deletePINForHost:(NSString *)host;

/// Persist and query last connected camera for launch auto-connect.
+ (void)saveLastConnectedCameraHost:(NSString *)host port:(uint16_t)port deviceName:(nullable NSString *)name;
+ (nullable NSString *)lastConnectedCameraHost;
+ (uint16_t)lastConnectedCameraPort;
+ (nullable NSString *)lastConnectedCameraName;

@end

NS_ASSUME_NONNULL_END
