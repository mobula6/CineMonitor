//
//  CMConnectionSheetView.h
//  CineMonitor
//
//  Two-column dark professional camera discovery & connection sheet:
//  Bonjour device list + Manual IP:Port + connecting loading card + PIN modal
//  (Keychain-backed via CMPinVault, last camera via CMPreferences).
//

#import <UIKit/UIKit.h>

NS_ASSUME_NONNULL_BEGIN

/// Connection phase enum (single definition for iPad, mirrors Android BaseTypes.ConnectionPhase).
typedef NS_ENUM(NSInteger, CMConnectionPhase) {
    CMConnectionPhaseIdle = 0,
    CMConnectionPhaseScanning,
    CMConnectionPhaseConnecting,
    CMConnectionPhaseAuthenticating,
    CMConnectionPhaseNegotiating,
    CMConnectionPhaseError
};

/// Connection step enum (mirrors Android BaseTypes.ConnectionStep).
typedef NS_ENUM(NSInteger, CMConnectionStep) {
    CMConnectionStepNone = 0,
    CMConnectionStepWebSocket,
    CMConnectionStepHello,
    CMConnectionStepPIN,
    CMConnectionStepSDP,
    CMConnectionStepICE,
    CMConnectionStepDTLS,
    CMConnectionStepDataChannel,
    CMConnectionStepProtocolHello,
    CMConnectionStepPreview
};

@interface CMDiscoveredCameraItem : NSObject
@property (nonatomic, copy, nullable) NSString *serviceKey;
@property (nonatomic, copy, nullable) NSString *modelName;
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
@optional
/// P1-1: user tapped Cancel on the connecting loading card (or cancelled the PIN prompt
/// while a connection attempt is in progress) -> I4 sends CancelConnect / disconnects and resets.
- (void)connectionSheetDidRequestCancelConnection:(CMConnectionSheetView *)sheet;
/// P1-15: local-network privacy hint "Open Settings" button.
- (void)connectionSheetDidRequestOpenSettings:(CMConnectionSheetView *)sheet;
/// User requested disconnect from the active connected or previewing camera.
- (void)connectionSheetDidRequestDisconnect:(CMConnectionSheetView *)sheet;
@end

@interface CMConnectionSheetView : UIView

@property (nonatomic, weak, nullable) id<CMConnectionSheetViewDelegate> delegate;
@property (nonatomic, assign, readonly) CMConnectionPhase connectionPhase;
@property (nonatomic, assign, readonly) CMConnectionStep connectionStep;

/// Show or hide the disconnect action for an active connected/previewing camera.
- (void)setDisconnectAvailable:(BOOL)available;

/// Refresh Bonjour discovered camera list.
- (void)animatePanelIn;
- (void)updateDiscoveredCameras:(NSArray<CMDiscoveredCameraItem *> *)cameras;

// MARK: - P1-1 Connecting loading card

/// Present the connecting loading card for host:port with the current connection step.
/// Disables/dims device list & manual connect controls, shows spinner + step text + slow hint + Cancel.
- (void)presentConnectingForHost:(NSString *)host
                            port:(uint16_t)port
                      deviceName:(nullable NSString *)name
                            step:(CMConnectionStep)step;

/// Update the displayed step; elapsed > 5s reveals the slow-connection hint.
- (void)updateConnectingStep:(CMConnectionStep)step elapsed:(NSTimeInterval)elapsed;

/// Return to idle browsing state (hides loading card, restores controls).
- (void)resetToIdle;

/// P1-15: show/hide local network privacy hint (conn.local_network_hint) with settings button.
- (void)setLocalNetworkHintVisible:(BOOL)visible;

// MARK: - PIN modal

/// Display PIN challenge modal for a host (triggered when remote camera requires pairing PIN).
- (void)presentPINPromptForHost:(NSString *)host
                           port:(uint16_t)port
                     deviceName:(nullable NSString *)name
                   errorMessage:(nullable NSString *)errorMsg;

/// Shake PIN box on invalid PIN without dismissing modal.
- (void)notifyPINAuthFailedWithMessage:(NSString *)message;

/// Dismiss PIN modal on success (or cancel).
- (void)dismissPINPrompt;

// MARK: - Error banner

/// Display a non-blocking error banner with one-tap Retry & Re-pair actions.
- (void)showConnectionError:(NSString *)reason
                    forHost:(nullable NSString *)host
                       port:(uint16_t)port
                 deviceName:(nullable NSString *)name;

/// Clear any displayed error banner.
- (void)clearConnectionError;

/// Refresh localized labels when language changes.
- (void)reloadLocalizedStrings;

/// Keychain helpers for saving/loading/clearing pairing PINs at runtime (thin wrappers over CMPinVault).
+ (void)savePIN:(NSString *)pin forHost:(NSString *)host;
+ (nullable NSString *)savedPINForHost:(NSString *)host;
+ (void)deletePINForHost:(NSString *)host;

/// Persist and query last connected camera (thin wrappers over CMPreferences).
+ (void)saveLastConnectedCameraHost:(NSString *)host port:(uint16_t)port deviceName:(nullable NSString *)name;
+ (nullable NSString *)lastConnectedCameraHost;
+ (uint16_t)lastConnectedCameraPort;
+ (nullable NSString *)lastConnectedCameraName;

@end

NS_ASSUME_NONNULL_END
