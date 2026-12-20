//
//  CMBonjourDiscovery.h
//  CineMonitor - Protocol Layer
//
//  Discovers Blackmagic Camera "Remote Camera" services (_bmd-cam-control._tcp)
//  on the local network via NSNetServiceBrowser (iOS 10.3.3 compatible).
//

#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

extern NSString * const CMBonjourServiceType; // @"_bmd-cam-control._tcp."
extern uint16_t const CMBonjourDefaultPort;   // 2222

@interface CMDiscoveredCamera : NSObject <NSCopying>

/// Stable lowercase camera key (strips Android/iOS duplicate " (2)" suffix).
@property (nonatomic, copy, readonly) NSString *cameraKey;
@property (nonatomic, copy, readonly) NSString *serviceName;
@property (nonatomic, copy, readonly) NSString *displayName;
@property (nonatomic, copy, readonly, nullable) NSString *modelName;
@property (nonatomic, copy, readonly, nullable) NSString *slateName;
@property (nonatomic, copy, readonly) NSString *host;
@property (nonatomic, assign, readonly) uint16_t port;
@property (nonatomic, assign, readonly) BOOL isManual;

- (instancetype)initWithCameraKey:(NSString *)cameraKey
                      serviceName:(NSString *)serviceName
                      displayName:(NSString *)displayName
                        modelName:(nullable NSString *)modelName
                        slateName:(nullable NSString *)slateName
                             host:(NSString *)host
                             port:(uint16_t)port
                         isManual:(BOOL)isManual NS_DESIGNATED_INITIALIZER;

+ (instancetype)manualCameraWithHost:(NSString *)host port:(uint16_t)port name:(nullable NSString *)name;

- (instancetype)init NS_UNAVAILABLE;

@end

@class CMBonjourDiscovery;

@protocol CMBonjourDiscoveryDelegate <NSObject>
- (void)bonjourDiscovery:(CMBonjourDiscovery *)discovery
        didUpdateCameras:(NSArray<CMDiscoveredCamera *> *)cameras;
@optional
- (void)bonjourDiscovery:(CMBonjourDiscovery *)discovery
        didFailWithError:(NSError *)error;
@end

@interface CMBonjourDiscovery : NSObject

@property (nonatomic, weak, nullable) id<CMBonjourDiscoveryDelegate> delegate;
@property (nonatomic, copy, readonly) NSArray<CMDiscoveredCamera *> *cameras;
@property (nonatomic, assign, readonly) BOOL isSearching;

- (void)startDiscovery;
- (void)stopDiscovery;
- (void)requestFreshRecord:(nullable NSString *)instance;

/// Add or remove a manual IP camera entry (merged into the discovered list).
- (CMDiscoveredCamera *)addManualCameraWithHost:(NSString *)host port:(uint16_t)port name:(nullable NSString *)name;
- (void)removeManualCameraWithKey:(NSString *)cameraKey;

/// Strip duplicate mDNS suffix such as " (2)" for stable camera identity.
+ (BOOL)isSensitiveLabel:(nullable NSString *)label;
+ (NSString *)normalizedCameraKeyFromServiceName:(NSString *)serviceName;

@end

NS_ASSUME_NONNULL_END
