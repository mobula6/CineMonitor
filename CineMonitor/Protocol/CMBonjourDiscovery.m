//
//  CMBonjourDiscovery.m
//  CineMonitor - Protocol Layer
//

#import "CMBonjourDiscovery.h"
#import <arpa/inet.h>
#import <netinet/in.h>

NSString * const CMBonjourServiceType = @"_bmd-cam-control._tcp.";
uint16_t const CMBonjourDefaultPort = 2222;

@implementation CMDiscoveredCamera

- (instancetype)initWithCameraKey:(NSString *)cameraKey
                      serviceName:(NSString *)serviceName
                      displayName:(NSString *)displayName
                        modelName:(nullable NSString *)modelName
                        slateName:(nullable NSString *)slateName
                             host:(NSString *)host
                             port:(uint16_t)port
                         isManual:(BOOL)isManual {
    self = [super init];
    if (self) {
        _cameraKey = [cameraKey copy];
        _serviceName = [serviceName copy];
        _displayName = [displayName copy];
        _modelName = [modelName copy];
        _slateName = [slateName copy];
        _host = [host copy];
        _port = port;
        _isManual = isManual;
    }
    return self;
}

+ (instancetype)manualCameraWithHost:(NSString *)host port:(uint16_t)port name:(nullable NSString *)name {
    uint16_t resolvedPort = (port > 0) ? port : CMBonjourDefaultPort;
    NSString *trimmedHost = [host stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    NSString *key = [NSString stringWithFormat:@"manual-%@:%u", trimmedHost.lowercaseString, (unsigned)resolvedPort];
    NSString *label = (name.length > 0) ? name : trimmedHost;
    return [[self alloc] initWithCameraKey:key
                               serviceName:label
                               displayName:label
                                 modelName:nil
                                 slateName:nil
                                      host:trimmedHost
                                      port:resolvedPort
                                  isManual:YES];
}

- (id)copyWithZone:(NSZone *)zone {
    return [[CMDiscoveredCamera allocWithZone:zone] initWithCameraKey:self.cameraKey
                                                          serviceName:self.serviceName
                                                          displayName:self.displayName
                                                            modelName:self.modelName
                                                            slateName:self.slateName
                                                                 host:self.host
                                                                 port:self.port
                                                             isManual:self.isManual];
}

- (BOOL)isEqual:(id)object {
    if (self == object) return YES;
    if (![object isKindOfClass:[CMDiscoveredCamera class]]) return NO;
    CMDiscoveredCamera *other = (CMDiscoveredCamera *)object;
    return [self.cameraKey isEqualToString:other.cameraKey] &&
           [self.host isEqualToString:other.host] &&
           self.port == other.port &&
           [self.displayName isEqualToString:other.displayName];
}

- (NSUInteger)hash {
    return self.cameraKey.hash ^ self.host.hash ^ (NSUInteger)self.port;
}

@end

@interface CMBonjourDiscovery () <NSNetServiceBrowserDelegate, NSNetServiceDelegate>
@property (nonatomic, strong, nullable) NSNetServiceBrowser *browser;
@property (nonatomic, strong) NSMutableArray<NSNetService *> *resolvingServices;
@property (nonatomic, strong) NSMutableDictionary<NSString *, CMDiscoveredCamera *> *discoveredMap;
@property (nonatomic, strong) NSMutableDictionary<NSString *, CMDiscoveredCamera *> *manualMap;
@property (nonatomic, assign, readwrite) BOOL isSearching;
@end

@implementation CMBonjourDiscovery

- (instancetype)init {
    self = [super init];
    if (self) {
        _resolvingServices = [NSMutableArray array];
        _discoveredMap = [NSMutableDictionary dictionary];
        _manualMap = [NSMutableDictionary dictionary];
    }
    return self;
}

- (void)dealloc {
    [self stopDiscovery];
}

+ (NSString *)normalizedCameraKeyFromServiceName:(NSString *)serviceName {
    if (serviceName.length == 0) return @"";
    NSRange suffixRange = [serviceName rangeOfString:@" ("];
    NSString *base = (suffixRange.location != NSNotFound)
        ? [serviceName substringToIndex:suffixRange.location]
        : serviceName;
    return [[base stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]] lowercaseString];
}

- (NSArray<CMDiscoveredCamera *> *)cameras {
    NSMutableDictionary<NSString *, CMDiscoveredCamera *> *merged = [NSMutableDictionary dictionaryWithDictionary:self.manualMap];
    [merged addEntriesFromDictionary:self.discoveredMap];
    NSArray<CMDiscoveredCamera *> *all = merged.allValues;
    return [all sortedArrayUsingComparator:^NSComparisonResult(CMDiscoveredCamera *a, CMDiscoveredCamera *b) {
        if (a.isManual != b.isManual) {
            return a.isManual ? NSOrderedDescending : NSOrderedAscending;
        }
        return [a.displayName localizedCaseInsensitiveCompare:b.displayName];
    }];
}

- (void)startDiscovery {
    dispatch_block_t work = ^{
        [self stopDiscoveryInternal];
        NSNetServiceBrowser *browser = [[NSNetServiceBrowser alloc] init];
        browser.delegate = self;
        self.browser = browser;
        self.isSearching = YES;
        [browser searchForServicesOfType:CMBonjourServiceType inDomain:@"local."];
    };
    if ([NSThread isMainThread]) {
        work();
    } else {
        dispatch_async(dispatch_get_main_queue(), work);
    }
}

- (void)stopDiscovery {
    if ([NSThread isMainThread]) {
        [self stopDiscoveryInternal];
    } else {
        dispatch_async(dispatch_get_main_queue(), ^{
            [self stopDiscoveryInternal];
        });
    }
}

- (void)stopDiscoveryInternal {
    self.isSearching = NO;
    [self.browser stop];
    self.browser.delegate = nil;
    self.browser = nil;
    for (NSNetService *service in self.resolvingServices) {
        [service stop];
        service.delegate = nil;
    }
    [self.resolvingServices removeAllObjects];
}

- (CMDiscoveredCamera *)addManualCameraWithHost:(NSString *)host port:(uint16_t)port name:(nullable NSString *)name {
    CMDiscoveredCamera *cam = [CMDiscoveredCamera manualCameraWithHost:host port:port name:name];
    self.manualMap[cam.cameraKey] = cam;
    [self notifyUpdated];
    return cam;
}

- (void)removeManualCameraWithKey:(NSString *)cameraKey {
    if (cameraKey.length == 0) return;
    [self.manualMap removeObjectForKey:cameraKey];
    [self notifyUpdated];
}

- (void)notifyUpdated {
    NSArray<CMDiscoveredCamera *> *snapshot = self.cameras;
    id<CMBonjourDiscoveryDelegate> delegate = self.delegate;
    if ([NSThread isMainThread]) {
        [delegate bonjourDiscovery:self didUpdateCameras:snapshot];
    } else {
        dispatch_async(dispatch_get_main_queue(), ^{
            [delegate bonjourDiscovery:self didUpdateCameras:snapshot];
        });
    }
}

#pragma mark - NSNetServiceBrowserDelegate

- (void)netServiceBrowser:(NSNetServiceBrowser *)browser
           didFindService:(NSNetService *)service
               moreComing:(BOOL)moreComing {
    service.delegate = self;
    [self.resolvingServices addObject:service];
    [service resolveWithTimeout:5.0];
}

- (void)netServiceBrowser:(NSNetServiceBrowser *)browser
         didRemoveService:(NSNetService *)service
               moreComing:(BOOL)moreComing {
    NSString *key = [CMBonjourDiscovery normalizedCameraKeyFromServiceName:service.name];
    [self.discoveredMap removeObjectForKey:key];
    [self.resolvingServices removeObject:service];
    if (!moreComing) {
        [self notifyUpdated];
    }
}

- (void)netServiceBrowser:(NSNetServiceBrowser *)browser didNotSearch:(NSDictionary<NSString *,NSNumber *> *)errorDict {
    self.isSearching = NO;
    NSInteger code = [errorDict[NSNetServicesErrorCode] integerValue];
    NSError *err = [NSError errorWithDomain:@"CMBonjourDiscovery"
                                       code:code
                                   userInfo:@{NSLocalizedDescriptionKey: @"Bonjour service search failed"}];
    if ([self.delegate respondsToSelector:@selector(bonjourDiscovery:didFailWithError:)]) {
        [self.delegate bonjourDiscovery:self didFailWithError:err];
    }
}

#pragma mark - NSNetServiceDelegate

- (void)netServiceDidResolveAddress:(NSNetService *)sender {
    NSString *ipv4 = [self extractIPv4AddressFromAddresses:sender.addresses];
    if (ipv4.length == 0) {
        return;
    }

    uint16_t port = (sender.port > 0) ? (uint16_t)sender.port : CMBonjourDefaultPort;
    NSDictionary<NSString *, NSData *> *txtDict = [NSNetService dictionaryFromTXTRecordData:sender.TXTRecordData];

    NSString *txtName = [self stringFromTXTData:txtDict[@"name"]];
    NSString *modelName = [self stringFromTXTData:txtDict[@"model_name"]];
    NSString *slateName = [self stringFromTXTData:txtDict[@"slate_name"]];

    NSString *baseName = txtName.length > 0 ? txtName : (modelName.length > 0 ? modelName : ipv4);
    NSString *displayName = (slateName.length > 0 && ![slateName isEqualToString:baseName])
        ? [NSString stringWithFormat:@"%@ (%@)", baseName, slateName]
        : baseName;

    NSString *key = [CMBonjourDiscovery normalizedCameraKeyFromServiceName:sender.name];
    CMDiscoveredCamera *camera = [[CMDiscoveredCamera alloc] initWithCameraKey:key
                                                                   serviceName:sender.name
                                                                   displayName:displayName
                                                                     modelName:modelName
                                                                     slateName:slateName
                                                                          host:ipv4
                                                                          port:port
                                                                      isManual:NO];
    self.discoveredMap[key] = camera;
    [self notifyUpdated];
}

- (void)netService:(NSNetService *)sender didNotResolve:(NSDictionary<NSString *,NSNumber *> *)errorDict {
    [self.resolvingServices removeObject:sender];
}

#pragma mark - Helpers

- (nullable NSString *)stringFromTXTData:(nullable NSData *)data {
    if (data.length == 0) return nil;
    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding];
}

- (nullable NSString *)extractIPv4AddressFromAddresses:(NSArray<NSData *> *)addresses {
    for (NSData *addrData in addresses) {
        if (addrData.length < sizeof(struct sockaddr)) continue;
        const struct sockaddr *sa = (const struct sockaddr *)addrData.bytes;
        if (sa->sa_family == AF_INET) {
            const struct sockaddr_in *sin = (const struct sockaddr_in *)sa;
            char ipBuf[INET_ADDRSTRLEN] = {0};
            if (inet_ntop(AF_INET, &(sin->sin_addr), ipBuf, sizeof(ipBuf)) != NULL) {
                return [NSString stringWithUTF8String:ipBuf];
            }
        }
    }
    return nil;
}

@end
