//
//  CMWebSocketClient.m
//  CineMonitor - Protocol Layer
//

#import "CMWebSocketClient.h"
#import <CommonCrypto/CommonDigest.h>
#import <Security/SecRandom.h>
#import <arpa/inet.h>
#import <errno.h>
#import <fcntl.h>
#import <netdb.h>
#import <netinet/tcp.h>
#import <poll.h>
#import <sys/socket.h>
#import <unistd.h>

static NSString * const kWSGUID = @"258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
static NSString * const kWSErrorDomain = @"CMWebSocketClient";

@interface CMWebSocketClient ()
@property (nonatomic, assign) int sockfd;
@property (nonatomic, assign, readwrite) BOOL isOpen;
@property (nonatomic, assign) BOOL closing;
@property (nonatomic, strong) dispatch_queue_t ioQueue;
@property (nonatomic, strong) dispatch_queue_t writeQueue;
@end

@implementation CMWebSocketClient

- (instancetype)init {
    self = [super init];
    if (self) {
        _sockfd = -1;
        _ioQueue = dispatch_queue_create("com.cinemonitor.ws.read", DISPATCH_QUEUE_SERIAL);
        _writeQueue = dispatch_queue_create("com.cinemonitor.ws.write", DISPATCH_QUEUE_SERIAL);
    }
    return self;
}

- (void)dealloc {
    [self closeSocketImmediate];
}

- (void)connectToHost:(NSString *)host
                 port:(uint16_t)port
                 path:(nullable NSString *)path
              timeout:(NSTimeInterval)timeout {
    NSString *resolvedPath = (path.length > 0) ? path : @"/";
    NSTimeInterval effectiveTimeout = (timeout > 0.5) ? timeout : 10.0;
    self.closing = NO;

    dispatch_async(self.ioQueue, ^{
        [self runConnectionToHost:host port:port path:resolvedPath timeout:effectiveTimeout];
    });
}

- (void)runConnectionToHost:(NSString *)host
                       port:(uint16_t)port
                       path:(NSString *)path
                    timeout:(NSTimeInterval)timeout {
    int fd = [self openTCPSocketToHost:host port:port timeout:timeout];
    if (fd < 0) {
        [self notifyErrorWithCode:-1 message:@"TCP connect failed"];
        return;
    }

    int one = 1;
    setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &one, sizeof(one));
    setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));

    self.sockfd = fd;

    // Generate 16-byte Sec-WebSocket-Key
    uint8_t keyBytes[16] = {0};
    if (SecRandomCopyBytes(kSecRandomDefault, sizeof(keyBytes), keyBytes) != errSecSuccess) {
        arc4random_buf(keyBytes, sizeof(keyBytes));
    }
    NSString *wsKey = [[NSData dataWithBytes:keyBytes length:sizeof(keyBytes)] base64EncodedStringWithOptions:0];

    NSString *handshake = [NSString stringWithFormat:
                           @"GET %@ HTTP/1.1\r\n"
                           @"Host: %@:%u\r\n"
                           @"Upgrade: websocket\r\n"
                           @"Connection: Upgrade\r\n"
                           @"Sec-WebSocket-Key: %@\r\n"
                           @"Sec-WebSocket-Version: 13\r\n\r\n",
                           path, host, (unsigned)port, wsKey];
    NSData *reqData = [handshake dataUsingEncoding:NSUTF8StringEncoding];
    if (![self writeAllBytes:reqData.bytes length:reqData.length toFD:fd]) {
        [self closeSocketImmediate];
        [self notifyErrorWithCode:-2 message:@"Failed to send WebSocket handshake"];
        return;
    }

    // Read HTTP response header until \r\n\r\n
    NSMutableData *readBuf = [NSMutableData dataWithCapacity:4096];
    NSData *headerDelim = [@"\r\n\r\n" dataUsingEncoding:NSASCIIStringEncoding];
    NSRange delimRange = NSMakeRange(NSNotFound, 0);
    uint8_t tmp[2048];

    while (delimRange.location == NSNotFound && readBuf.length < 16384) {
        ssize_t n = [self readWithTimeout:timeout fd:fd buffer:tmp maxLen:sizeof(tmp)];
        if (n <= 0) {
            [self closeSocketImmediate];
            [self notifyErrorWithCode:-3 message:@"WebSocket handshake timed out or closed"];
            return;
        }
        [readBuf appendBytes:tmp length:(NSUInteger)n];
        delimRange = [readBuf rangeOfData:headerDelim options:0 range:NSMakeRange(0, readBuf.length)];
    }

    if (delimRange.location == NSNotFound) {
        [self closeSocketImmediate];
        [self notifyErrorWithCode:-4 message:@"Malformed HTTP upgrade response"];
        return;
    }

    NSData *headerData = [readBuf subdataWithRange:NSMakeRange(0, delimRange.location)];
    NSString *headerStr = [[NSString alloc] initWithData:headerData encoding:NSISOLatin1StringEncoding];
    if (![headerStr containsString:@" 101 "]) {
        [self closeSocketImmediate];
        [self notifyErrorWithCode:-5 message:@"Server rejected WebSocket upgrade"];
        return;
    }

    // Validate Sec-WebSocket-Accept (best effort)
    NSString *expectedAccept = [self expectedAcceptForKey:wsKey];
    if (![headerStr.lowercaseString containsString:expectedAccept.lowercaseString]) {
        // Some embedded servers omit strict casing; still check case-insensitively above.
        [self closeSocketImmediate];
        [self notifyErrorWithCode:-6 message:@"Invalid Sec-WebSocket-Accept header"];
        return;
    }

    NSUInteger bodyStart = NSMaxRange(delimRange);
    NSMutableData *frameBuf = [NSMutableData data];
    if (bodyStart < readBuf.length) {
        [frameBuf appendBytes:((const uint8_t *)readBuf.bytes) + bodyStart
                       length:readBuf.length - bodyStart];
    }

    self.isOpen = YES;
    id<CMWebSocketClientDelegate> delegate = self.delegate;
    if (delegate) {
        [delegate webSocketDidOpen:self];
    }

    [self readLoopWithFD:fd buffer:frameBuf];
}

- (void)readLoopWithFD:(int)fd buffer:(NSMutableData *)buf {
    NSMutableData *fragPayload = [NSMutableData data];
    uint8_t fragOpcode = 0;

    while (!self.closing && self.sockfd == fd) {
        uint8_t header[2];
        if (![self readExact:2 into:header fromFD:fd buffer:buf]) {
            break;
        }

        BOOL fin = (header[0] & 0x80) != 0;
        uint8_t opcode = header[0] & 0x0F;
        BOOL masked = (header[1] & 0x80) != 0;
        uint64_t payloadLen = header[1] & 0x7F;

        if (payloadLen == 126) {
            uint8_t ext[2];
            if (![self readExact:2 into:ext fromFD:fd buffer:buf]) break;
            payloadLen = ((uint64_t)ext[0] << 8) | (uint64_t)ext[1];
        } else if (payloadLen == 127) {
            uint8_t ext[8];
            if (![self readExact:8 into:ext fromFD:fd buffer:buf]) break;
            payloadLen = 0;
            for (int i = 0; i < 8; i++) {
                payloadLen = (payloadLen << 8) | ext[i];
            }
        }

        if (payloadLen > (16ULL * 1024ULL * 1024ULL)) {
            break;
        }

        uint8_t maskKey[4] = {0};
        if (masked) {
            if (![self readExact:4 into:maskKey fromFD:fd buffer:buf]) break;
        }

        NSMutableData *payload = [NSMutableData dataWithLength:(NSUInteger)payloadLen];
        if (payloadLen > 0) {
            if (![self readExact:(NSUInteger)payloadLen into:payload.mutableBytes fromFD:fd buffer:buf]) {
                break;
            }
            if (masked) {
                uint8_t *bytes = payload.mutableBytes;
                for (NSUInteger i = 0; i < payloadLen; i++) {
                    bytes[i] ^= maskKey[i & 3];
                }
            }
        }

        if (opcode == 0x08) { // Close
            uint16_t code = 1000;
            NSString *reason = nil;
            if (payload.length >= 2) {
                const uint8_t *b = payload.bytes;
                code = (uint16_t)((b[0] << 8) | b[1]);
                if (payload.length > 2) {
                    reason = [[NSString alloc] initWithBytes:b + 2
                                                      length:payload.length - 2
                                                    encoding:NSUTF8StringEncoding];
                }
            }
            [self closeSocketImmediate];
            if ([self.delegate respondsToSelector:@selector(webSocket:didCloseWithCode:reason:)]) {
                [self.delegate webSocket:self didCloseWithCode:code reason:reason];
            }
            return;
        } else if (opcode == 0x09) { // Ping -> Pong
            [self sendFrameWithOpcode:0x0A payload:payload];
            continue;
        } else if (opcode == 0x0A) { // Pong
            continue;
        }

        if (opcode != 0x00) {
            fragOpcode = opcode;
            [fragPayload setLength:0];
        }
        [fragPayload appendData:payload];

        if (fin) {
            NSData *complete = [fragPayload copy];
            uint8_t finalOp = fragOpcode;
            [fragPayload setLength:0];
            fragOpcode = 0;

            if (finalOp == 0x01) {
                NSString *text = [[NSString alloc] initWithData:complete encoding:NSUTF8StringEncoding];
                if (text) {
                    [self.delegate webSocket:self didReceiveText:text];
                }
            } else if (finalOp == 0x02) {
                if ([self.delegate respondsToSelector:@selector(webSocket:didReceiveBinary:)]) {
                    [self.delegate webSocket:self didReceiveBinary:complete];
                }
            }
        }
    }

    BOOL wasClosing = self.closing;
    [self closeSocketImmediate];
    if (!wasClosing && [self.delegate respondsToSelector:@selector(webSocket:didCloseWithCode:reason:)]) {
        [self.delegate webSocket:self didCloseWithCode:1006 reason:@"Connection closed"];
    }
}

- (BOOL)sendText:(NSString *)text {
    if (!self.isOpen || text == nil) return NO;
    NSData *data = [text dataUsingEncoding:NSUTF8StringEncoding];
    return [self sendFrameWithOpcode:0x01 payload:data];
}

- (BOOL)sendBinary:(NSData *)data {
    if (!self.isOpen || data == nil) return NO;
    return [self sendFrameWithOpcode:0x02 payload:data];
}

- (BOOL)sendFrameWithOpcode:(uint8_t)opcode payload:(NSData *)payload {
    int fd = self.sockfd;
    if (fd < 0) return NO;

    NSUInteger len = payload.length;
    NSMutableData *frame = [NSMutableData dataWithCapacity:len + 14];
    uint8_t b0 = (uint8_t)(0x80 | (opcode & 0x0F));
    [frame appendBytes:&b0 length:1];

    if (len < 126) {
        uint8_t b1 = (uint8_t)(0x80 | len);
        [frame appendBytes:&b1 length:1];
    } else if (len < 65536) {
        uint8_t b1 = 0x80 | 126;
        uint8_t ext[2] = { (uint8_t)((len >> 8) & 0xFF), (uint8_t)(len & 0xFF) };
        [frame appendBytes:&b1 length:1];
        [frame appendBytes:ext length:2];
    } else {
        uint8_t b1 = 0x80 | 127;
        uint8_t ext[8];
        uint64_t l64 = (uint64_t)len;
        for (int i = 7; i >= 0; i--) {
            ext[i] = (uint8_t)(l64 & 0xFF);
            l64 >>= 8;
        }
        [frame appendBytes:&b1 length:1];
        [frame appendBytes:ext length:8];
    }

    uint8_t mask[4];
    arc4random_buf(mask, sizeof(mask));
    [frame appendBytes:mask length:4];

    if (len > 0) {
        const uint8_t *src = payload.bytes;
        uint8_t *masked = malloc(len);
        if (!masked) return NO;
        for (NSUInteger i = 0; i < len; i++) {
            masked[i] = src[i] ^ mask[i & 3];
        }
        [frame appendBytes:masked length:len];
        free(masked);
    }

    __block BOOL ok = NO;
    dispatch_sync(self.writeQueue, ^{
        int curFD = self.sockfd;
        if (curFD >= 0) {
            ok = [self writeAllBytes:frame.bytes length:frame.length toFD:curFD];
        }
    });
    return ok;
}

- (void)close {
    self.closing = YES;
    if (self.isOpen && self.sockfd >= 0) {
        uint8_t closePayload[2] = {0x03, 0xE8}; // 1000 Normal Closure
        [self sendFrameWithOpcode:0x08 payload:[NSData dataWithBytes:closePayload length:2]];
    }
    [self closeSocketImmediate];
}

- (void)closeSocketImmediate {
    self.isOpen = NO;
    int fd = self.sockfd;
    if (fd >= 0) {
        self.sockfd = -1;
        shutdown(fd, SHUT_RDWR);
        close(fd);
    }
}

#pragma mark - Low-level Socket I/O

- (int)openTCPSocketToHost:(NSString *)host port:(uint16_t)port timeout:(NSTimeInterval)timeout {
    struct addrinfo hints;
    memset(&hints, 0, sizeof(hints));
    hints.ai_family = AF_UNSPEC;
    hints.ai_socktype = SOCK_STREAM;

    char portStr[16];
    snprintf(portStr, sizeof(portStr), "%u", (unsigned)port);

    struct addrinfo *res = NULL;
    if (getaddrinfo(host.UTF8String, portStr, &hints, &res) != 0 || res == NULL) {
        return -1;
    }

    int fd = -1;
    for (struct addrinfo *p = res; p != NULL; p = p->ai_next) {
        int s = socket(p->ai_family, p->ai_socktype, p->ai_protocol);
        if (s < 0) continue;

        int flags = fcntl(s, F_GETFL, 0);
        fcntl(s, F_SETFL, flags | O_NONBLOCK);

        int r = connect(s, p->ai_addr, p->ai_addrlen);
        if (r == 0) {
            fcntl(s, F_SETFL, flags);
            fd = s;
            break;
        }
        if (errno == EINPROGRESS) {
            struct pollfd pfd;
            pfd.fd = s;
            pfd.events = POLLOUT;
            int pr = poll(&pfd, 1, (int)(timeout * 1000.0));
            if (pr > 0) {
                int soErr = 0;
                socklen_t len = sizeof(soErr);
                if (getsockopt(s, SOL_SOCKET, SO_ERROR, &soErr, &len) == 0 && soErr == 0) {
                    fcntl(s, F_SETFL, flags);
                    fd = s;
                    break;
                }
            }
        }
        close(s);
    }

    freeaddrinfo(res);
    return fd;
}

- (ssize_t)readWithTimeout:(NSTimeInterval)timeout fd:(int)fd buffer:(uint8_t *)buf maxLen:(size_t)maxLen {
    struct pollfd pfd;
    pfd.fd = fd;
    pfd.events = POLLIN;
    int pr = poll(&pfd, 1, (int)(timeout * 1000.0));
    if (pr <= 0) return -1;
    return recv(fd, buf, maxLen, 0);
}

- (BOOL)readExact:(NSUInteger)count into:(uint8_t *)dst fromFD:(int)fd buffer:(NSMutableData *)buf {
    uint8_t tmp[4096];
    while (buf.length < count) {
        if (self.closing || self.sockfd != fd) return NO;
        ssize_t n = recv(fd, tmp, sizeof(tmp), 0);
        if (n <= 0) return NO;
        [buf appendBytes:tmp length:(NSUInteger)n];
    }
    memcpy(dst, buf.bytes, count);
    [buf replaceBytesInRange:NSMakeRange(0, count) withBytes:NULL length:0];
    return YES;
}

- (BOOL)writeAllBytes:(const uint8_t *)bytes length:(NSUInteger)length toFD:(int)fd {
    NSUInteger sent = 0;
    while (sent < length) {
        ssize_t n = send(fd, bytes + sent, length - sent, 0);
        if (n <= 0) {
            if (errno == EINTR) continue;
            return NO;
        }
        sent += (NSUInteger)n;
    }
    return YES;
}

- (NSString *)expectedAcceptForKey:(NSString *)key {
    NSString *combined = [key stringByAppendingString:kWSGUID];
    NSData *data = [combined dataUsingEncoding:NSASCIIStringEncoding];
    uint8_t digest[CC_SHA1_DIGEST_LENGTH];
    CC_SHA1(data.bytes, (CC_LONG)data.length, digest);
    return [[NSData dataWithBytes:digest length:sizeof(digest)] base64EncodedStringWithOptions:0];
}

- (void)notifyErrorWithCode:(NSInteger)code message:(NSString *)message {
    if (self.closing) return;
    NSError *err = [NSError errorWithDomain:kWSErrorDomain
                                       code:code
                                   userInfo:@{NSLocalizedDescriptionKey: message}];
    if ([self.delegate respondsToSelector:@selector(webSocket:didFailWithError:)]) {
        [self.delegate webSocket:self didFailWithError:err];
    }
}

@end
