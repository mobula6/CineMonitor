#import <Foundation/Foundation.h>
#import "../UI/CMMonitorViewController.h"

NS_ASSUME_NONNULL_BEGIN

@interface CMSessionCoordinator : NSObject

@property (nonatomic, strong, readonly) CMMonitorViewController *monitorViewController;

- (instancetype)initWithMonitorViewController:(CMMonitorViewController *)monitorVC NS_DESIGNATED_INITIALIZER;
- (instancetype)init NS_UNAVAILABLE;

/// Start Bonjour discovery and optionally trigger runtime-env debug auto-connect.
- (void)start;

/// Gracefully disconnect from camera (sends DisconnectEvent so camera does not wedge).
- (void)shutdownCleanly;

@end

NS_ASSUME_NONNULL_END
