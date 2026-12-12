//
//  CMWebSocketClient.h
//  CineMonitor - Protocol Layer
//
//  Minimal RFC 6455 plain WebSocket client using POSIX sockets.
//  Zero external dependencies; 100% compatible with iOS 10.3.3 ARM64.
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

@class CMWebSocketClient;

@protocol CMWebSocketClientDelegate <NSObject>
- (void)webSocketDidOpen:(CMWebSocketClient *)client;
- (void)webSocket:(CMWebSocketClient *)client didReceiveText:(NSString *)text;
@optional
- (void)webSocket:(CMWebSocketClient *)client didReceiveBinary:(NSData *)data;
- (void)webSocket:(CMWebSocketClient *)client didCloseWithCode:(uint16_t)code reason:(nullable NSString *)reason;
- (void)webSocket:(CMWebSocketClient *)client didFailWithError:(NSError *)error;
@end

@interface CMWebSocketClient : NSObject

@property (nonatomic, weak, nullable) id<CMWebSocketClientDelegate> delegate;
@property (nonatomic, assign, readonly) BOOL isOpen;

/// Connect to ws://<host>:<port><path> (default path @"/").
- (void)connectToHost:(NSString *)host
                 port:(uint16_t)port
                 path:(nullable NSString *)path
              timeout:(NSTimeInterval)timeout;

/// Send a UTF-8 text frame (masked per RFC 6455 client requirement).
- (BOOL)sendText:(NSString *)text;

/// Send a binary frame.
- (BOOL)sendBinary:(NSData *)data;

/// Send a Close frame and shut down the socket.
- (void)close;

@end

NS_ASSUME_NONNULL_END
