//
//  CMBonjourDiscovery.m
//  CineMonitor - Protocol Layer
//

#import "CMBonjourDiscovery.h"
#import <arpa/inet.h>
#import <netinet/in.h>
#import <unistd.h>
#import <sys/socket.h>

// Ask for a fresh SRV without the OS cache's known-answer list. Android can
// replace its listening port while retaining the same service UUID. The OS
// mDNS responder processes the multicast reply; we never trust raw datagrams.
static void CMRequestMulticastRecord(NSString *instance) {
    NSData *label = [instance dataUsingEncoding:NSUTF8StringEncoding];
    if (label.length > 63) return;
    uint8_t query[128] = {0};
    query[5] = 1;
    size_t n = 12;
    if (label.length) {
        query[n++] = (uint8_t)label.length;
        memcpy(query + n, label.bytes, label.length);
        n += label.length;
    }
    static const char suffix[] = "\020_bmd-cam-control\004_tcp\005local";
    memcpy(query + n, suffix, sizeof(suffix));
    n += sizeof(suffix);
    query[n++] = 0;
    query[n++] = label.length ? 33 : 12; // SRV / PTR
    query[n++] = 0;
    query[n++] = 1; // IN, QM (Android returns the answer to the whole group)
    struct sockaddr_in addr = {0};
    addr.sin_len = sizeof(addr);
    addr.sin_family = AF_INET;
    addr.sin_port = htons(5353);
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    int fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (fd < 0) return;
    int yes = 1;
    unsigned char ttl = 255;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, sizeof(yes));
    setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, sizeof(yes));
    setsockopt(fd, IPPROTO_IP, IP_MULTICAST_TTL, &ttl, sizeof(ttl));
    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0) {
        inet_pton(AF_INET, "224.0.0.251", &addr.sin_addr);
        sendto(fd, query, n, MSG_DONTWAIT, (struct sockaddr *)&addr, sizeof(addr));
    }
    close(fd);
}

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
@property (nonatomic) NSUInteger epoch;
@property (nonatomic) NSUInteger browseFailures;
@property (nonatomic, strong) NSMutableDictionary<NSString *, NSNumber *> *attempts;
@property (nonatomic, strong) NSMutableDictionary<NSString *, NSNumber *> *arrival;
@property (nonatomic) NSUInteger serial;
@end

@implementation CMBonjourDiscovery

- (instancetype)init {
    self = [super init];
    if (self) {
        _resolvingServices = [NSMutableArray array];
        _attempts = [NSMutableDictionary dictionary];
        _arrival = [NSMutableDictionary dictionary];
        _discoveredMap = [NSMutableDictionary dictionary];
        _manualMap = [NSMutableDictionary dictionary];
    }
    return self;
}

- (void)dealloc {
    [self stopDiscoveryInternal];
}

+ (BOOL)isSensitiveLabel:(NSString *)label {
    return label.length && [label rangeOfString:@"(密码|口令|pass(word|code)|pin)[^0-9]{0,8}[0-9]{4,}"
                                       options:NSRegularExpressionSearch | NSCaseInsensitiveSearch].location != NSNotFound;
}

+ (NSString *)normalizedCameraKeyFromServiceName:(NSString *)serviceName {
    if (serviceName.length == 0) return @"";
    // Only strip a numeric conflict suffix. Parentheses may be part of the actual name.
    NSRange suffixRange = [serviceName rangeOfString:@" [(][0-9]+[)]$" options:NSRegularExpressionSearch];
    NSString *base = suffixRange.location == NSNotFound ? serviceName : [serviceName substringToIndex:suffixRange.location];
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
    if (![NSThread isMainThread]) {
        dispatch_async(dispatch_get_main_queue(), ^{ [self startDiscovery]; });
        return;
    }
    [self stopDiscoveryInternal];
    self.browseFailures = 0;
    if (self.discoveredMap.count) {
        [self.discoveredMap removeAllObjects];
        [self notifyUpdated];
    }
    [self beginBrowse];
}

- (void)beginBrowse {
    NSNetServiceBrowser *browser = [[NSNetServiceBrowser alloc] init];
    browser.delegate = self;
    self.browser = browser;
    self.isSearching = YES;
    [browser searchForServicesOfType:CMBonjourServiceType inDomain:@"local."];
    [self scheduleRefresh:self.epoch];
    [self requestFreshRecord:nil];
}

// A resumed iOS 10 browser can stay silent after a Wi-Fi change. Restart an
// empty browse, and re-resolve existing SRV records without blanking the list.
- (void)scheduleRefresh:(NSUInteger)epoch {
    __weak typeof(self) weakSelf = self;
    NSTimeInterval delay = self.discoveredMap.count ? 15 : 6;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(delay * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        CMBonjourDiscovery *s = weakSelf;
        if (!s || s.epoch != epoch || !s.isSearching) return;
        if (!s.discoveredMap.count) {
            [s stopDiscoveryInternal];
            [s beginBrowse];
            return;
        }
        for (NSNetService *service in s.resolvingServices.copy) {
            if (s.attempts[service.name]) continue;
            [s resolveAgain:service];
        }
        [s scheduleRefresh:epoch];
    });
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
    self.epoch++;
    self.isSearching = NO;
    [self.attempts removeAllObjects];
    [self.arrival removeAllObjects];
    self.browser.delegate = nil;
    [self.browser stop];
    self.browser = nil;
    for (NSNetService *service in self.resolvingServices) {
        service.delegate = nil;
        [service stop];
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
    if (browser != self.browser || !self.isSearching || !service.name.length) return;
    self.browseFailures = 0;
    self.arrival[service.name] = @(++self.serial);
    for (NSNetService *old in self.resolvingServices.copy) {
        if ([service.name isEqualToString:old.name]) [self discard:old];
    }
    [self resolve:service];
    [self requestFreshRecord:service.name];
}

- (void)requestFreshRecord:(NSString *)instance {
    if (!self.isSearching) return;
    // DNS names are case insensitive. Retain the exact instance (including
    // Android's conflict suffix) on the wire and normalize only for matching.
    NSString *key = [CMBonjourDiscovery normalizedCameraKeyFromServiceName:instance];
    NSString *queryName = key.length ? (self.discoveredMap[key].serviceName ?: instance) : nil;
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        CMRequestMulticastRecord(queryName);
    });
    // NSNetService resolution is single-shot on older iOS. Re-read the cache
    // after the announcement, even if the service never disappeared.
    NSUInteger epoch = self.epoch;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 900 * NSEC_PER_MSEC), dispatch_get_main_queue(), ^{
        CMBonjourDiscovery *s = weakSelf;
        if (s.epoch != epoch || !s.isSearching) return;
        for (NSNetService *item in s.resolvingServices.copy) {
            if ((!key.length || [[CMBonjourDiscovery normalizedCameraKeyFromServiceName:item.name] isEqualToString:key]) && !s.attempts[item.name] &&
                s.discoveredMap[[CMBonjourDiscovery normalizedCameraKeyFromServiceName:item.name]])
                [s resolveAgain:item];
        }
    });
}

- (void)discard:(NSNetService *)service {
    service.delegate = nil;
    [service stop];
    [self.resolvingServices removeObjectIdenticalTo:service];
}

- (void)resolve:(NSNetService *)service {
    service.delegate = self;
    [self.resolvingServices addObject:service];
    [service resolveWithTimeout:3.0];
}

- (void)resolveAgain:(NSNetService *)service {
    if ([self.resolvingServices indexOfObjectIdenticalTo:service] == NSNotFound) return;
    NSNetService *next = [[NSNetService alloc] initWithDomain:service.domain type:service.type name:service.name];
    [self discard:service];
    [self resolve:next];
}

- (void)netServiceBrowser:(NSNetServiceBrowser *)browser
         didRemoveService:(NSNetService *)service
               moreComing:(BOOL)moreComing {
    if (browser != self.browser || !self.isSearching) return;
    NSString *key = [CMBonjourDiscovery normalizedCameraKeyFromServiceName:service.name];
    [self.attempts removeObjectForKey:service.name];
    [self.arrival removeObjectForKey:service.name];
    for (NSNetService *old in self.resolvingServices.copy) {
        if ([old.name isEqualToString:service.name]) [self discard:old];
    }
    // Goodbye for the old instance must not evict its newer "(2)" replacement.
    if ([self.discoveredMap[key].serviceName isEqualToString:service.name]) {
        [self.discoveredMap removeObjectForKey:key];
        [self notifyUpdated];
        for (NSNetService *other in self.resolvingServices.copy) {
            if ([[CMBonjourDiscovery normalizedCameraKeyFromServiceName:other.name] isEqualToString:key])
                [self resolveAgain:other];
        }
    }
}

- (void)netServiceBrowser:(NSNetServiceBrowser *)browser didNotSearch:(NSDictionary<NSString *,NSNumber *> *)errorDict {
    if (browser != self.browser) return;
    [self stopDiscoveryInternal];
    [self.discoveredMap removeAllObjects];
    [self notifyUpdated];
    NSUInteger epoch = self.epoch;
    NSUInteger delay = 1u << MIN(self.browseFailures, 4u);
    self.browseFailures++;
    __weak typeof(self) weakSelf = self;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, delay * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        if (weakSelf.epoch == epoch) [weakSelf beginBrowse];
    });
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
    if ([self.resolvingServices indexOfObjectIdenticalTo:sender] == NSNotFound) return;
    NSString *ipv4 = [self extractIPv4AddressFromAddresses:sender.addresses];
    if (!ipv4.length || sender.port < 1 || sender.port > UINT16_MAX) {
        [self netService:sender didNotResolve:@{}];
        return;
    }

    [self.attempts removeObjectForKey:sender.name];
    uint16_t port = (uint16_t)sender.port;
    NSDictionary<NSString *, NSData *> *txtDict = sender.TXTRecordData.length ? [NSNetService dictionaryFromTXTRecordData:sender.TXTRecordData] : @{};

    NSString *txtName = [self stringFromTXTData:txtDict[@"name"]];
    NSString *modelName = [self stringFromTXTData:txtDict[@"model_name"]];
    NSString *slateName = [self stringFromTXTData:txtDict[@"slate_name"]];

    if ([CMBonjourDiscovery isSensitiveLabel:slateName]) slateName = nil;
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
    CMDiscoveredCamera *previous = self.discoveredMap[key];
    if (previous && [self.arrival[previous.serviceName] unsignedIntegerValue] > [self.arrival[sender.name] unsignedIntegerValue]) return;
    self.discoveredMap[key] = camera;
    if ([previous isEqual:camera]) return;
    [self notifyUpdated];
}

- (void)netService:(NSNetService *)sender didNotResolve:(NSDictionary<NSString *,NSNumber *> *)errorDict {
    if ([self.resolvingServices indexOfObjectIdenticalTo:sender] == NSNotFound) return;
    NSUInteger attempt = [self.attempts[sender.name] unsignedIntegerValue] + 1;
    self.attempts[sender.name] = @(attempt);
    NSString *key = [CMBonjourDiscovery normalizedCameraKeyFromServiceName:sender.name];
    if (attempt >= 2 && [self.discoveredMap[key].serviceName isEqualToString:sender.name]) {
        [self.discoveredMap removeObjectForKey:key];
        [self notifyUpdated];
    }
    __weak typeof(self) weakSelf = self;
    NSUInteger epoch = self.epoch;
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, (int64_t)(MIN(8u, attempt) * NSEC_PER_SEC)), dispatch_get_main_queue(), ^{
        if (weakSelf.epoch == epoch && [weakSelf.attempts[sender.name] unsignedIntegerValue] == attempt)
            [weakSelf resolveAgain:sender];
    });
}

#pragma mark - Helpers

- (nullable NSString *)stringFromTXTData:(nullable NSData *)data {
    if (![data isKindOfClass:[NSData class]] || data.length == 0) return nil;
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
