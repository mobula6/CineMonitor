//
//  CMWebRTCEngine.m
//  CineMonitor - Lightweight Receive-Only C99 WebRTC Engine for iOS 10.3.3 ARM64
//

#import "CMWebRTCEngine.h"
#import "CMRTPDepacketizer.h"
#include <mach/mach_time.h>
#include <stdatomic.h>
#include <string.h>
#include <stdlib.h>

#if __has_include(<juice/juice.h>) && __has_include(<mbedtls/ssl.h>) && __has_include(<srtp2/srtp.h>) && __has_include(<usrsctp.h>)
#define CM_HAS_WEBRTC_DEPS 1
#include <juice/juice.h>
#include <mbedtls/ssl.h>
#include <mbedtls/entropy.h>
#include <mbedtls/ctr_drbg.h>
#include <mbedtls/x509_crt.h>
#include <mbedtls/x509_csr.h>
#include <mbedtls/pk.h>
#include <mbedtls/rsa.h>
#include <mbedtls/sha256.h>
#include <mbedtls/timing.h>
#include <mbedtls/error.h>
#include <srtp2/srtp.h>
#include <usrsctp.h>
#else
#define CM_HAS_WEBRTC_DEPS 0
#endif

// DCEP (Data Channel Establishment Protocol, RFC 8832) constants
#define CM_SCTP_PPID_DCEP         50
#define CM_SCTP_PPID_STRING       51
#define CM_SCTP_PPID_BINARY       53
#define CM_DCEP_DATA_CHANNEL_ACK  0x02
#define CM_DCEP_DATA_CHANNEL_OPEN 0x03

static uint64_t cm_webrtc_now_ms(void) {
    static mach_timebase_info_data_t tb = {0, 0};
    if (tb.denom == 0) {
        mach_timebase_info(&tb);
    }
    uint64_t t = mach_absolute_time();
    return (t * tb.numer / tb.denom) / 1000000ULL;
}

static uint64_t cm_webrtc_now_us(void) {
    static mach_timebase_info_data_t tb = {0, 0};
    if (tb.denom == 0) {
        mach_timebase_info(&tb);
    }
    uint64_t t = mach_absolute_time();
    return (t * tb.numer / tb.denom) / 1000ULL;
}

static NSString *cm_state_string(CMWebRTCState st) {
    switch (st) {
        case CMWebRTCStateIdle:          return @"new";
        case CMWebRTCStateConnecting:    return @"connecting";
        case CMWebRTCStateICEConnected:  return @"ice-connected";
        case CMWebRTCStateDTLSConnected: return @"dtls-connected";
        case CMWebRTCStateReady:         return @"connected";
        case CMWebRTCStateDisconnected:  return @"disconnected";
        case CMWebRTCStateFailed:        return @"failed";
    }
    return @"unknown";
}

#define CM_MAX_SDP_SECTIONS 32

typedef enum {
    CMSDPSectionApp = 0,
    CMSDPSectionVideo,
    CMSDPSectionAudio,
    CMSDPSectionOther
} CMSDPSectionKind;

typedef struct {
    CMSDPSectionKind kind;
    char mediaName[32];   // "application", "video", "audio"
    char proto[64];       // e.g. "UDP/TLS/RTP/SAVPF" or "UDP/DTLS/SCTP"
    char mid[48];
    int  port;
    BOOL bundleOnly;
    BOOL inactive;
    int  sctpPort;
    int  firstPT;
    int  h264PT;
    int  h265PT;
    char h264Fmtp[256];
    char h265Fmtp[1024];
    int  opusPT;
    char opusFmtp[256];
} CMParsedMediaSection;

/// Parsed remote SDP Offer preserving EXACT Unified Plan m= section count and order (RFC 3264).
typedef struct {
    char remoteIceUfrag[128];
    char remoteIcePwd[256];
    char remoteFingerprint[128];
    char remoteSetup[32];

    int sectionCount;
    CMParsedMediaSection sections[CM_MAX_SDP_SECTIONS];
} CMParsedSDP;

static void cm_parse_offer_sdp(NSString *sdp, CMParsedSDP *out, NSMutableArray<NSString *> *inlineCandidates) {
    memset(out, 0, sizeof(*out));
    int curIdx = -1;

    NSArray<NSString *> *lines = [sdp componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]];
    for (NSString *rawLine in lines) {
        NSString *line = [rawLine stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
        if (line.length == 0) continue;

        if ([line hasPrefix:@"m="]) {
            if (out->sectionCount >= CM_MAX_SDP_SECTIONS) {
                curIdx = -1;
                continue;
            }
            curIdx = out->sectionCount++;
            CMParsedMediaSection *sec = &out->sections[curIdx];
            memset(sec, 0, sizeof(*sec));
            sec->sctpPort = 5000;
            sec->h264PT   = -1;
            sec->h265PT   = -1;
            sec->opusPT   = -1;
            sec->firstPT  = -1;

            NSArray<NSString *> *parts = [[line substringFromIndex:2] componentsSeparatedByString:@" "];
            if (parts.count >= 1) {
                strncpy(sec->mediaName, parts[0].UTF8String, sizeof(sec->mediaName) - 1);
                if ([parts[0] isEqualToString:@"application"])      sec->kind = CMSDPSectionApp;
                else if ([parts[0] isEqualToString:@"video"])       sec->kind = CMSDPSectionVideo;
                else if ([parts[0] isEqualToString:@"audio"])       sec->kind = CMSDPSectionAudio;
                else                                                sec->kind = CMSDPSectionOther;
            }
            if (parts.count >= 2) sec->port = parts[1].intValue;
            if (parts.count >= 3) strncpy(sec->proto, parts[2].UTF8String, sizeof(sec->proto) - 1);
            if (parts.count >= 4) sec->firstPT = parts[3].intValue;
            snprintf(sec->mid, sizeof(sec->mid), "%d", curIdx);
        } else if ([line hasPrefix:@"a=ice-ufrag:"]) {
            if (out->remoteIceUfrag[0] == '\0') {
                strncpy(out->remoteIceUfrag, [line substringFromIndex:12].UTF8String, sizeof(out->remoteIceUfrag) - 1);
            }
        } else if ([line hasPrefix:@"a=ice-pwd:"]) {
            if (out->remoteIcePwd[0] == '\0') {
                strncpy(out->remoteIcePwd, [line substringFromIndex:10].UTF8String, sizeof(out->remoteIcePwd) - 1);
            }
        } else if ([line hasPrefix:@"a=fingerprint:sha-256 "]) {
            if (out->remoteFingerprint[0] == '\0') {
                strncpy(out->remoteFingerprint, [line substringFromIndex:22].UTF8String, sizeof(out->remoteFingerprint) - 1);
            }
        } else if ([line hasPrefix:@"a=setup:"]) {
            if (out->remoteSetup[0] == '\0') {
                strncpy(out->remoteSetup, [line substringFromIndex:8].UTF8String, sizeof(out->remoteSetup) - 1);
            }
        } else if ([line hasPrefix:@"a=candidate:"]) {
            if (inlineCandidates) {
                [inlineCandidates addObject:line];
            }
        } else if (curIdx >= 0) {
            CMParsedMediaSection *sec = &out->sections[curIdx];
            if ([line isEqualToString:@"a=bundle-only"]) {
                sec->bundleOnly = YES;
            } else if ([line isEqualToString:@"a=inactive"]) {
                sec->inactive = YES;
            } else if ([line hasPrefix:@"a=mid:"]) {
                strncpy(sec->mid, [line substringFromIndex:6].UTF8String, sizeof(sec->mid) - 1);
            } else if (sec->kind == CMSDPSectionApp && [line hasPrefix:@"a=sctp-port:"]) {
                sec->sctpPort = [[line substringFromIndex:12] intValue];
            } else if (sec->kind == CMSDPSectionVideo && [line hasPrefix:@"a=rtpmap:"]) {
                NSString *rest = [line substringFromIndex:9];
                NSArray<NSString *> *parts = [rest componentsSeparatedByString:@" "];
                if (parts.count >= 2) {
                    int pt = parts[0].intValue;
                    NSString *codec = parts[1].uppercaseString;
                    if ([codec hasPrefix:@"H264/"] && sec->h264PT < 0) {
                        sec->h264PT = pt;
                    } else if (([codec hasPrefix:@"H265/"] || [codec hasPrefix:@"HEVC/"]) && sec->h265PT < 0) {
                        sec->h265PT = pt;
                    }
                }
            } else if (sec->kind == CMSDPSectionVideo && [line hasPrefix:@"a=fmtp:"]) {
                NSString *rest = [line substringFromIndex:7];
                NSRange sp = [rest rangeOfString:@" "];
                if (sp.location != NSNotFound) {
                    int pt = [rest substringToIndex:sp.location].intValue;
                    NSString *params = [rest substringFromIndex:sp.location + 1];
                    if (pt == sec->h264PT) {
                        strncpy(sec->h264Fmtp, params.UTF8String, sizeof(sec->h264Fmtp) - 1);
                    } else if (pt == sec->h265PT) {
                        strncpy(sec->h265Fmtp, params.UTF8String, sizeof(sec->h265Fmtp) - 1);
                    }
                }
            } else if (sec->kind == CMSDPSectionAudio && [line hasPrefix:@"a=rtpmap:"]) {
                NSString *rest = [line substringFromIndex:9];
                NSArray<NSString *> *parts = [rest componentsSeparatedByString:@" "];
                if (parts.count >= 2) {
                    int pt = parts[0].intValue;
                    if ([parts[1].lowercaseString hasPrefix:@"opus/"]) {
                        sec->opusPT = pt;
                    }
                }
            } else if (sec->kind == CMSDPSectionAudio && [line hasPrefix:@"a=fmtp:"]) {
                NSString *rest = [line substringFromIndex:7];
                NSRange sp = [rest rangeOfString:@" "];
                if (sp.location != NSNotFound) {
                    int pt = [rest substringToIndex:sp.location].intValue;
                    if (pt == sec->opusPT) {
                        strncpy(sec->opusFmtp, [rest substringFromIndex:sp.location + 1].UTF8String,
                                sizeof(sec->opusFmtp) - 1);
                    }
                }
            }
        }
    }
}

/// Extract Base64-encoded sprop-vps / sprop-sps / sprop-pps from H.265 fmtp string.
static void cm_extract_hevc_sprop(const char *fmtp, CMH265Depacketizer *depack) {
    if (!fmtp || fmtp[0] == '\0' || !depack) return;

    NSString *str = [NSString stringWithUTF8String:fmtp];
    NSArray<NSString *> *tokens = [str componentsSeparatedByString:@";"];
    NSData *vps = nil, *sps = nil, *pps = nil;

    for (NSString *rawTok in tokens) {
        NSString *tok = [rawTok stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
        if ([tok hasPrefix:@"sprop-vps="]) {
            vps = [[NSData alloc] initWithBase64EncodedString:[tok substringFromIndex:10] options:NSDataBase64DecodingIgnoreUnknownCharacters];
        } else if ([tok hasPrefix:@"sprop-sps="]) {
            sps = [[NSData alloc] initWithBase64EncodedString:[tok substringFromIndex:10] options:NSDataBase64DecodingIgnoreUnknownCharacters];
        } else if ([tok hasPrefix:@"sprop-pps="]) {
            pps = [[NSData alloc] initWithBase64EncodedString:[tok substringFromIndex:10] options:NSDataBase64DecodingIgnoreUnknownCharacters];
        }
    }

    if (vps.length > 0 || sps.length > 0 || pps.length > 0) {
        cm_h265_depack_set_sprop(depack,
                                 (const uint8_t *)vps.bytes, vps.length,
                                 (const uint8_t *)sps.bytes, sps.length,
                                 (const uint8_t *)pps.bytes, pps.length);
    }
}

#if CM_HAS_WEBRTC_DEPS

#define CM_DTLS_QUEUE_CAP 32
typedef struct {
    uint8_t data[2048];
    size_t  len;
} CMDTLSPacket;

typedef struct {
    CMDTLSPacket items[CM_DTLS_QUEUE_CAP];
    int head;
    int tail;
    int count;
} CMDTLSQueue;

static BOOL dtls_queue_push(CMDTLSQueue *q, const uint8_t *data, size_t len) {
    if (q->count >= CM_DTLS_QUEUE_CAP || len > sizeof(q->items[0].data)) {
        return NO;
    }
    memcpy(q->items[q->tail].data, data, len);
    q->items[q->tail].len = len;
    q->tail = (q->tail + 1) % CM_DTLS_QUEUE_CAP;
    q->count++;
    return YES;
}

static int dtls_queue_pop(CMDTLSQueue *q, uint8_t *out, size_t maxLen) {
    if (q->count == 0) {
        return MBEDTLS_ERR_SSL_WANT_READ;
    }
    CMDTLSPacket *pkt = &q->items[q->head];
    size_t n = (pkt->len < maxLen) ? pkt->len : maxLen;
    memcpy(out, pkt->data, n);
    q->head = (q->head + 1) % CM_DTLS_QUEUE_CAP;
    q->count--;
    return (int)n;
}

static dispatch_once_t cm_sctp_once;
// AF_CONN uses the opaque address as part of the association identity. A camera
// restart must not reuse the previous association's address or its callbacks.
static NSMapTable<NSNumber *, CMWebRTCEngine *> *cm_sctp_owners;
static uintptr_t cm_next_sctp_address;

static CMWebRTCEngine *CMOwnerForSCTP(void *address) {
    @synchronized (cm_sctp_owners) {
        return [cm_sctp_owners objectForKey:@((uintptr_t)address)];
    }
}

#endif /* CM_HAS_WEBRTC_DEPS */

@interface CMWebRTCEngine () {
@public
    dispatch_queue_t _mediaQueue;
    dispatch_queue_t _decodeQueue;
    dispatch_source_t _statsTimer;
    _Atomic int32_t _pendingDecodeFrames;
    _Atomic bool    _awaitingRenegotiationFrame;
    BOOL            _renegotiationNeedsPLI;
    uint64_t        _lastRenegotiationMs;

    CMH264Depacketizer *_h264Depack;
    CMH265Depacketizer *_h265Depack;
    CMOpusDepacketizer *_opusDepack;

    NSString *_localFingerprint;
    NSString *_localIceUfrag;
    NSString *_localIcePwd;
    NSString *_primaryAppMid;
    uint64_t _sdpSessionId;
    uint64_t _sdpAnswerVersion;

    int _videoPayloadType;
    int _audioPayloadType;
    uint32_t _localSenderSSRC;
    uint32_t _remoteVideoSSRC;
    CMMediaVideoCodec _activeVideoCodec;

    uint32_t _framesInWindow;
    uint64_t _videoBytesInWindow;
    uint64_t _audioBytesInWindow;
    uint64_t _lastStatsMs;

    // 1Hz diagnostic counters for live debugging
    uint32_t _dbgUdpRtpRx;
    uint32_t _dbgSrtpOk;
    uint32_t _dbgSrtpFail;
    int      _dbgLastSrtpErr;
    uint32_t _dbgVideoRtpRx;
    uint32_t _dbgAudioRtpRx;
    int      _dbgLastPt;
    uint32_t _dbgH265AuOut;
    uint32_t _dbgHevcDecOk;
    uint32_t _dbgCorruptDec;
    uint64_t _auDroppedBackpressure;
    int      _dbgSrtpProfile;
    NSString *_dbgLogPath;
    FILE     *_hevcDumpFile;

    // Recording-stutter diagnostics (CM_REC_DIAG=1 / CM_DEBUG_RECORD_DIAG=1)
    uint64_t _diagSsrcChanges;
    uint64_t _diagPayloadTypeChanges;
    uint64_t _diagSeqResets;
    uint64_t _diagSrtpFailCount;
    uint64_t _diagSrtpReplayOldCount;
    uint64_t _diagSdpRenegotiations;
    uint64_t _diagDecoderResets;
    uint64_t _diagBpDrops;
    uint64_t _diagEnginePliSent;
    uint64_t _diagResChanges;
    uint64_t _diagMqSamples;
    double   _diagMqWaitSumMs;
    double   _diagMqWaitMaxMs;
    uint64_t _lastVideoArrivalUs, _maxVideoGapUs;
    uint32_t _diagMaxPending;
    uint32_t _diagMaxAuBytes;
    uint64_t _diagAuBytesSum;
    uint64_t _diagAuCount;
    uint32_t _diagLastSsrc;
    int      _diagLastVideoPt;
    int      _diagLastSeq;
    uint32_t _diagLastDropPending;
    uint32_t _diagLastDropAuBytes;
    uint32_t _diagLastResW;
    uint32_t _diagLastResH;
    uint64_t _diagLastSrtpFailLogMs;
    uint64_t _diagLastBpLogMs;
    uint64_t _diagLastSeqResetLogMs;

    // Backpressure tuning (fixes recording-induced 30->48/60fps transient false drops)
    int32_t _bpDropThreshold;
    int32_t _bpDropStreakNeeded;
    int32_t _bpOverStreak;

    BOOL _dtlsConnected;
    BOOL _isDTLSClient;
    BOOL _dataChannelOpen;
    uint16_t _signalingStreamId;
    NSString *_signalingLabel;

#if CM_HAS_WEBRTC_DEPS
    juice_agent_t *_juice;

    mbedtls_entropy_context _entropy;
    mbedtls_ctr_drbg_context _ctrDrbg;
    mbedtls_x509_crt _cert;
    mbedtls_pk_context _pkey;
    mbedtls_ssl_context _ssl;
    mbedtls_ssl_config _sslConf;
    mbedtls_timing_delay_context _timer;
    CMDTLSQueue _dtlsRxQueue;
    BOOL _mbedtlsInitialized;

    uint8_t _srtpMasterSecret[48];
    uint8_t _srtpRandBytes[64];
    int     _srtpTlsPrfType;
    BOOL    _srtpKeysExported;

    srtp_t  _srtpIn;
    srtp_t  _srtpOut;
    uint8_t _srtpInKey[30];
    int     _srtpInProfile;
    BOOL    _srtpReady;

    struct socket *_sctpSock;
    BOOL _sctpRegistered;
    void *_sctpAddress;
#endif
}
@property (nonatomic, readwrite) CMWebRTCState state;
@property (nonatomic, readwrite) CMVideoDecoder *videoDecoder;
@property (nonatomic, readwrite) CMAudioEngine *audioEngine;

- (void)notifyStateChange:(CMWebRTCState)newState error:(nullable NSError *)error;
- (void)onH264ParamSetsSPS:(const uint8_t *)sps spsLen:(size_t)spsLen
                       PPS:(const uint8_t *)pps ppsLen:(size_t)ppsLen;
- (void)onH264FrameAVCC:(const uint8_t *)avcc len:(size_t)len
                  rtpTS:(uint32_t)rtpTS isKeyframe:(BOOL)isKeyframe;
- (void)onH265FrameAnnexB:(const uint8_t *)annexb len:(size_t)len
                    rtpTS:(uint32_t)rtpTS isKeyframe:(BOOL)isKeyframe;
- (void)onRequestPLIForSSRC:(uint32_t)mediaSSRC;
- (void)onOpusPacket:(const uint8_t *)data len:(size_t)len;
- (void)diagEmitEvent:(NSString *)line;
#if CM_HAS_WEBRTC_DEPS
- (void)stepDTLSHandshake;
- (void)resetInboundSRTPForRenegotiation;
- (void)handleIncomingUDPPacket:(const uint8_t *)data length:(size_t)len enqueueUs:(uint64_t)enqueueUs;
#endif
@end

// ============================================================================
// C Callbacks bridging CMRTPDepacketizer -> CMWebRTCEngine
// ============================================================================

static void cm_on_h264_param_sets(void *ctx,
                                  const uint8_t *sps, size_t sps_len,
                                  const uint8_t *pps, size_t pps_len) {
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    [engine onH264ParamSetsSPS:sps spsLen:sps_len PPS:pps ppsLen:pps_len];
}

static void cm_on_h264_frame(void *ctx,
                             const uint8_t *avcc_data,
                             size_t avcc_len,
                             uint32_t rtp_timestamp,
                             bool is_keyframe) {
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    [engine onH264FrameAVCC:avcc_data len:avcc_len rtpTS:rtp_timestamp isKeyframe:is_keyframe ? YES : NO];
}

static void cm_on_h265_frame(void *ctx,
                             const uint8_t *annexb_data,
                             size_t annexb_len,
                             uint32_t rtp_timestamp,
                             bool is_keyframe) {
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    [engine onH265FrameAnnexB:annexb_data len:annexb_len rtpTS:rtp_timestamp isKeyframe:is_keyframe ? YES : NO];
}

static void cm_on_request_pli(void *ctx, uint32_t media_ssrc) {
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    [engine onRequestPLIForSSRC:media_ssrc];
}

static void cm_on_opus_packet(void *ctx,
                              const uint8_t *opus_data,
                              size_t opus_len,
                              uint32_t rtp_timestamp,
                              uint16_t seq) {
    (void)rtp_timestamp;
    (void)seq;
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    [engine onOpusPacket:opus_data len:opus_len];
}

#if CM_HAS_WEBRTC_DEPS

// ============================================================================
// C Callbacks for libjuice / mbedtls 2.28.9 / usrsctp
// ============================================================================

static int cm_mbedtls_bio_send(void *ctx, const unsigned char *buf, size_t len) {
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    if (!engine->_juice) {
        return MBEDTLS_ERR_SSL_INTERNAL_ERROR;
    }
    int rc = juice_send(engine->_juice, (const char *)buf, len);
    return (rc == 0) ? (int)len : MBEDTLS_ERR_SSL_WANT_WRITE;
}

static int cm_mbedtls_bio_recv(void *ctx, unsigned char *buf, size_t len) {
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)ctx;
    return dtls_queue_pop(&engine->_dtlsRxQueue, buf, len);
}

// Exact mbedtls 2.28.9 mbedtls_ssl_export_keys_ext_t signature
static int cm_mbedtls_export_keys_ext_cb(void *p_expkey,
                                         const unsigned char *ms,
                                         const unsigned char *kb,
                                         size_t maclen,
                                         size_t keylen,
                                         size_t ivlen,
                                         const unsigned char client_random[32],
                                         const unsigned char server_random[32],
                                         mbedtls_tls_prf_types tls_prf_type) {
    (void)kb;
    (void)maclen;
    (void)keylen;
    (void)ivlen;
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)p_expkey;
    memcpy(engine->_srtpMasterSecret, ms, 48);
    memcpy(engine->_srtpRandBytes, client_random, 32);
    memcpy(engine->_srtpRandBytes + 32, server_random, 32);
    engine->_srtpTlsPrfType = (int)tls_prf_type;
    engine->_srtpKeysExported = YES;
    return 0;
}

static int cm_usrsctp_send_cb(void *addr, void *buffer, size_t length, uint8_t tos, uint8_t set_df) {
    (void)tos;
    (void)set_df;
    CMWebRTCEngine *engine = CMOwnerForSCTP(addr);
    if (!engine || !engine->_dtlsConnected) {
        return 0;
    }
    int ret = mbedtls_ssl_write(&engine->_ssl, (const unsigned char *)buffer, length);
    if (ret < 0) {
        fprintf(stderr, "[MEDIA_DBG] mbedtls_ssl_write failed: ret=-0x%04x len=%zu\n", -ret, length);
        if (engine->_dbgLogPath) {
            NSString *line = [NSString stringWithFormat:@"[MEDIA_DBG] mbedtls_ssl_write failed: ret=-0x%04x len=%zu\n", -ret, length];
            NSFileHandle *fh = [NSFileHandle fileHandleForWritingAtPath:engine->_dbgLogPath];
            if (fh) {
                [fh seekToEndOfFile];
                [fh writeData:[line dataUsingEncoding:NSUTF8StringEncoding]];
                [fh closeFile];
            }
        }
        return -1;
    }
    return 0;
}

static int cm_usrsctp_recv_cb(struct socket *sock,
                              union sctp_sockstore addr,
                              void *data,
                              size_t datalen,
                              struct sctp_rcvinfo rcv,
                              int flags,
                              void *ulp_info) {
    (void)sock;
    (void)addr;
    CMWebRTCEngine *engine = CMOwnerForSCTP(ulp_info);
    if (!engine || !data || datalen == 0) {
        free(data);
        return 1;
    }
    if (flags & MSG_NOTIFICATION) {
        free(data);
        return 1;
    }

    uint32_t ppid = ntohl(rcv.rcv_ppid);
    uint16_t streamId = rcv.rcv_sid;
    const uint8_t *bytes = (const uint8_t *)data;

    if (ppid == CM_SCTP_PPID_DCEP && datalen >= 1) {
        uint8_t msgType = bytes[0];
        if (msgType == CM_DCEP_DATA_CHANNEL_OPEN && datalen >= 12) {
            uint16_t labelLen = (uint16_t)((bytes[8] << 8) | bytes[9]);
            NSString *label = @"signaling-channel";
            if (12 + labelLen <= datalen && labelLen > 0) {
                label = [[NSString alloc] initWithBytes:bytes + 12 length:labelLen encoding:NSUTF8StringEncoding] ?: @"signaling-channel";
            }
            engine->_signalingStreamId = streamId;
            engine->_signalingLabel = label;

            uint8_t ack = CM_DCEP_DATA_CHANNEL_ACK;
            struct sctp_sndinfo snd = {0};
            snd.snd_sid  = streamId;
            snd.snd_ppid = htonl(CM_SCTP_PPID_DCEP);
            usrsctp_sendv(engine->_sctpSock, &ack, 1, NULL, 0,
                          &snd, sizeof(snd), SCTP_SENDV_SNDINFO, 0);

            engine->_dataChannelOpen = YES;
            [engine notifyStateChange:CMWebRTCStateReady error:nil];

            CMDataChannelStateHandler dcHandler = engine.dataChannelStateHandler;
            if (dcHandler) dcHandler(label, YES);
            id<CMWebRTCTransportDelegate> del = engine.transportDelegate;
            if (del) [del webrtcTransportDidOpenDataChannel:engine];
        }
    } else if (ppid == CM_SCTP_PPID_BINARY || ppid == CM_SCTP_PPID_STRING) {
        NSData *payload = [NSData dataWithBytes:bytes length:datalen];
        BOOL isBinary = (ppid == CM_SCTP_PPID_BINARY);

        CMDataChannelMessageHandler msgHandler = engine.dataChannelMessageHandler;
        if (msgHandler) msgHandler(payload, isBinary);
        id<CMWebRTCTransportDelegate> del = engine.transportDelegate;
        if (del) [del webrtcTransport:engine didReceiveDataChannelData:payload];
    }

    free(data);
    return 1;
}

static void cm_juice_state_cb(juice_agent_t *agent, juice_state_t state, void *user_ptr) {
    (void)agent;
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)user_ptr;
    dispatch_async(engine->_mediaQueue, ^{
        if (engine->_juice != agent) return;
        if (state == JUICE_STATE_CONNECTED || state == JUICE_STATE_COMPLETED) {
            if (engine.state < CMWebRTCStateICEConnected) {
                [engine notifyStateChange:CMWebRTCStateICEConnected error:nil];
            }
            if (!engine->_dtlsConnected) {
                [engine stepDTLSHandshake];
            }
        } else if (state == JUICE_STATE_DISCONNECTED || state == JUICE_STATE_FAILED) {
            CMWebRTCState newSt = (state == JUICE_STATE_FAILED) ? CMWebRTCStateFailed : CMWebRTCStateDisconnected;
            [engine notifyStateChange:newSt error:nil];
        }
    });
}

static void cm_juice_candidate_cb(juice_agent_t *agent, const char *sdp, void *user_ptr) {
    (void)agent;
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)user_ptr;
    NSString *cand = [NSString stringWithUTF8String:sdp];
    if (cand.length == 0) return;

    NSString *mid = engine->_primaryAppMid ?: @"application0";
    CMICECandidateHandler handler = engine.iceCandidateHandler;
    if (handler) handler(cand, mid, 0);

    id<CMWebRTCTransportDelegate> del = engine.transportDelegate;
    if (del) [del webrtcTransport:engine didGatherICECandidate:cand sdpMid:mid sdpMLineIndex:0];
}

static void cm_juice_recv_cb(juice_agent_t *agent, const char *data, size_t size, void *user_ptr) {
    (void)agent;
    if (!data || size == 0) return;
    CMWebRTCEngine *engine = (__bridge CMWebRTCEngine *)user_ptr;
    uint64_t enqueueUs = cm_webrtc_now_us();
    NSData *pkt = [NSData dataWithBytes:data length:size];
    dispatch_async(engine->_mediaQueue, ^{
        if (engine->_juice != agent) return;
        [engine handleIncomingUDPPacket:(const uint8_t *)pkt.bytes length:pkt.length enqueueUs:enqueueUs];
    });
}

#endif /* CM_HAS_WEBRTC_DEPS */

static void * const kCMMediaQueueKey = (void *)&kCMMediaQueueKey;

@implementation CMWebRTCEngine

- (instancetype)init {
    self = [super init];
    if (self) {
        _mediaQueue = dispatch_queue_create("com.cinemonitor.webrtc.media",
            dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL, QOS_CLASS_USER_INITIATED, 0));
        dispatch_queue_set_specific(_mediaQueue, kCMMediaQueueKey, kCMMediaQueueKey, NULL);
        dispatch_queue_attr_t decAttr = dispatch_queue_attr_make_with_qos_class(DISPATCH_QUEUE_SERIAL,
                                                                               QOS_CLASS_USER_INTERACTIVE,
                                                                               0);
        _decodeQueue = dispatch_queue_create("com.cinemonitor.webrtc.decode", decAttr);
        atomic_init(&_pendingDecodeFrames, 0);
        atomic_init(&_awaitingRenegotiationFrame, false);
        _videoDecoder = [[CMVideoDecoder alloc] init];
        __weak typeof(self) weakSelf = self;
        _videoDecoder.corruptFrameHandler = ^{
            __strong typeof(self) s = weakSelf;
            if (!s) return;
            s->_dbgCorruptDec++;
            dispatch_async(s->_mediaQueue, ^{
                cm_h265_depack_force_wait_irap(s->_h265Depack, cm_webrtc_now_ms());
                [s requestKeyFrame];
            });
        };
        _audioEngine  = [[CMAudioEngine alloc] initWithSampleRate:48000.0 channels:2];
        _state = CMWebRTCStateIdle;
        _videoPayloadType = -1;
        _audioPayloadType = -1;
        _localSenderSSRC  = arc4random();
        _sdpSessionId     = ((uint64_t)arc4random() << 32) | (uint64_t)arc4random();
        _sdpAnswerVersion = 1;
        _activeVideoCodec = CMMediaVideoCodecUnknown;
        _primaryAppMid    = @"application0";
        _dbgLastPt        = -1;
        _diagLastVideoPt  = -1;
        _diagLastSeq      = -1;
        _bpDropThreshold  = 12;
        _bpDropStreakNeeded = 3;
        _bpOverStreak     = 0;

        // Only open 1Hz disk debug log when explicitly opted-in via CM_MEDIA_DBG_LOG=1
        // (avoids unnecessary 1Hz NAND flash wakeups during multi-hour production shoots).
        NSDictionary<NSString *, NSString *> *initEnv = [NSProcessInfo processInfo].environment;
        if ([initEnv[@"CM_MEDIA_DBG_LOG"] isEqualToString:@"1"]) {
            NSArray<NSString *> *docs = NSSearchPathForDirectoriesInDomains(NSDocumentDirectory, NSUserDomainMask, YES);
            if (docs.count > 0) {
                _dbgLogPath = [docs.firstObject stringByAppendingPathComponent:@"cinemonitor_media_dbg.log"];
                [@"" writeToFile:_dbgLogPath atomically:YES encoding:NSUTF8StringEncoding error:nil];
            }
        }

        _h264Depack = cm_h264_depack_create((__bridge void *)self,
                                            cm_on_h264_frame,
                                            cm_on_h264_param_sets,
                                            cm_on_request_pli);
        _h265Depack = cm_h265_depack_create((__bridge void *)self,
                                            cm_on_h265_frame,
                                            cm_on_request_pli);
        _opusDepack = cm_opus_depack_create((__bridge void *)self, cm_on_opus_packet);

        // Runtime A/B configuration via environment variables
        NSDictionary<NSString *, NSString *> *env = [NSProcessInfo processInfo].environment;
        uint32_t reorderSlots = 128;
        uint32_t reorderMs    = 40;
        if (env[@"CM_REORDER_SLOTS"].length > 0) reorderSlots = (uint32_t)env[@"CM_REORDER_SLOTS"].intValue;
        if (env[@"CM_REORDER_MS"].length > 0)    reorderMs    = (uint32_t)env[@"CM_REORDER_MS"].intValue;
        cm_h265_depack_configure(_h265Depack, reorderSlots, reorderMs);
        cm_h265_depack_enable_repair(_h265Depack, !env[@"CM_REORDER_MS"] && !env[@"CM_REORDER_SLOTS"]);

        if (env[@"CM_BP_MAX_PENDING"].length > 0) {
            int v = env[@"CM_BP_MAX_PENDING"].intValue;
            if (v >= 4 && v <= 32) _bpDropThreshold = v;
        }
        if (env[@"CM_BP_DROP_STREAK"].length > 0) {
            int v = env[@"CM_BP_DROP_STREAK"].intValue;
            if (v >= 1 && v <= 10) _bpDropStreakNeeded = v;
        }

        NSString *dumpPath = env[@"CM_DUMP_HEVC_PATH"];
        if (dumpPath.length > 0) {
            _hevcDumpFile = fopen(dumpPath.UTF8String, "wb");
        }
    }
    return self;
}

- (void)dealloc {
    [self closePeerConnection];
    cm_h264_depack_destroy(_h264Depack);
    cm_h265_depack_destroy(_h265Depack);
    cm_opus_depack_destroy(_opusDepack);
}

- (void)setVideoFrameHandler:(CMVideoFrameHandler)videoFrameHandler {
    _videoFrameHandler = [videoFrameHandler copy];
    _videoDecoder.frameHandler = _videoFrameHandler;
}

- (void)setYuv420pFrameHandler:(CMYUV420PFrameHandler)yuv420pFrameHandler {
    _yuv420pFrameHandler = [yuv420pFrameHandler copy];
    _videoDecoder.yuv420pFrameHandler = _yuv420pFrameHandler;
}

- (void)setAudioLevelsHandler:(CMAudioLevelsHandler)audioLevelsHandler {
    _audioLevelsHandler = [audioLevelsHandler copy];
    _audioEngine.levelsHandler = _audioLevelsHandler;
}

- (void)setAudioMuted:(BOOL)muted {
    _audioEngine.muted = muted;
}

- (void)setMonitorVolume:(float)volume {
    _audioEngine.monitorVolume = volume;
}

- (void)notifyStateChange:(CMWebRTCState)newState error:(nullable NSError *)error {
    self.state = newState;
    CMWebRTCStateHandler stHandler = self.stateHandler;
    if (stHandler) stHandler(newState, error);
    id<CMWebRTCTransportDelegate> del = self.transportDelegate;
    if (del) [del webrtcTransport:self didChangeConnectionState:cm_state_string(newState)];
}

// ============================================================================
// CMWebRTCTransport Conformance
// ============================================================================

- (BOOL)preparePeerConnectionWithError:(NSError * _Nullable * _Nullable)error {
    [self diagEmitEvent:@"[DIAG_EVT] peer_prepare_start"];
    _localIceUfrag = [NSString stringWithFormat:@"cm%08x", arc4random()];
    _localIcePwd   = [NSString stringWithFormat:@"%08x%08x%08x", arc4random(), arc4random(), arc4random()];
    _localFingerprint = @"00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00";

#if CM_HAS_WEBRTC_DEPS
    // The libraries own process-global state. Reinitializing while a closed SCTP
    // association is still draining can strand the next session.
    dispatch_once(&cm_sctp_once, ^{
        srtp_init();
        cm_sctp_owners = [NSMapTable strongToWeakObjectsMapTable];
        usrsctp_init(0, cm_usrsctp_send_cb, NULL);
        usrsctp_sysctl_set_sctp_ecn_enable(0);
    });

    if (![self setupSelfSignedRSACertificateWithError:error]) {
        [self diagEmitEvent:@"[DIAG_EVT] peer_prepare_cert_failed"];
        return NO;
    }
    [self diagEmitEvent:@"[DIAG_EVT] peer_prepare_cert_ok"];

    juice_config_t jcfg;
    memset(&jcfg, 0, sizeof(jcfg));
    jcfg.concurrency_mode   = JUICE_CONCURRENCY_MODE_POLL;
    jcfg.cb_state_changed   = cm_juice_state_cb;
    jcfg.cb_candidate       = cm_juice_candidate_cb;
    jcfg.cb_recv            = cm_juice_recv_cb;
    jcfg.user_ptr           = (__bridge void *)self;

    _juice = juice_create(&jcfg);
    if (!_juice) {
        if (error) {
            *error = [NSError errorWithDomain:@"CMWebRTCEngine" code:-10
                                     userInfo:@{NSLocalizedDescriptionKey: @"Failed to create libjuice ICE agent"}];
        }
        return NO;
    }

    char localDesc[2048] = {0};
    if (juice_get_local_description(_juice, localDesc, sizeof(localDesc)) == 0) {
        NSString *ld = [NSString stringWithUTF8String:localDesc];
        for (NSString *line in [ld componentsSeparatedByCharactersInSet:[NSCharacterSet newlineCharacterSet]]) {
            if ([line hasPrefix:@"a=ice-ufrag:"]) _localIceUfrag = [line substringFromIndex:12];
            if ([line hasPrefix:@"a=ice-pwd:"])   _localIcePwd   = [line substringFromIndex:10];
        }
    }
#else
    (void)error;
#endif

    [self startStatsTimer];
    [self diagEmitEvent:@"[DIAG_EVT] peer_prepare_ready"];
    return YES;
}

- (void)handleRemoteSDPOffer:(NSString *)sdpOffer
         forSubordinateMsgId:(uint64_t)subordinateMsgId {
    NSError *err = nil;
    NSString *answer = [self handleRemoteOfferSDP:sdpOffer error:&err];
    if (answer.length > 0) {
        id<CMWebRTCTransportDelegate> del = self.transportDelegate;
        if (del) {
            [del webrtcTransport:self didCreateSDPAnswer:answer forSubordinateMsgId:subordinateMsgId];
        }
    } else if (err) {
        [self notifyStateChange:CMWebRTCStateFailed error:err];
    }
}

- (void)addRemoteICECandidate:(NSString *)candidateSDP
                       sdpMid:(nullable NSString *)sdpMid
                sdpMLineIndex:(int)sdpMLineIndex {
    (void)sdpMid;
    (void)sdpMLineIndex;
#if CM_HAS_WEBRTC_DEPS
    if (_juice && candidateSDP.length > 0) {
        juice_add_remote_candidate(_juice, candidateSDP.UTF8String);
    }
#else
    (void)candidateSDP;
#endif
}

- (void)setRemoteICEGatheringDone {
#if CM_HAS_WEBRTC_DEPS
    if (_juice) {
        juice_set_remote_gathering_done(_juice);
    }
#endif
}

- (BOOL)sendDataChannelData:(NSData *)data {
    return [self sendDataChannelData:data isBinary:YES];
}

- (BOOL)sendDataChannelData:(NSData *)data isBinary:(BOOL)isBinary {
    // Keep SCTP sends on the same serial queue as receive and teardown.
    __block BOOL sent = NO;
    [self runOnMediaQueueSync:^{ sent = [self sendOnMediaQueue:data binary:isBinary]; }];
    return sent;
}

- (BOOL)sendOnMediaQueue:(NSData *)data binary:(BOOL)isBinary {
#if CM_HAS_WEBRTC_DEPS
    if (!_dataChannelOpen || !_sctpSock || data.length == 0) {
        return NO;
    }
    struct sctp_sndinfo snd = {0};
    snd.snd_sid  = _signalingStreamId;
    snd.snd_ppid = htonl(isBinary ? CM_SCTP_PPID_BINARY : CM_SCTP_PPID_STRING);
    ssize_t sent = usrsctp_sendv(_sctpSock, data.bytes, data.length,
                                 NULL, 0, &snd, sizeof(snd),
                                 SCTP_SENDV_SNDINFO, 0);
    return (sent == (ssize_t)data.length);
#else
    (void)data;
    (void)isBinary;
    return NO;
#endif
}

- (void)closeDataChannel {
    [self runOnMediaQueueSync:^{ [self releaseDataChannel]; }];
}

- (void)releaseDataChannel {
    BOOL wasOpen = _dataChannelOpen;
    _dataChannelOpen = NO;
#if CM_HAS_WEBRTC_DEPS
    if (_sctpSock) {
        struct linger abortOnClose = {1, 0};
        usrsctp_setsockopt(_sctpSock, SOL_SOCKET, SO_LINGER, &abortOnClose, sizeof(abortOnClose));
        usrsctp_close(_sctpSock);
        _sctpSock = NULL;
    }
#endif
    if (wasOpen) {
        CMDataChannelStateHandler dcHandler = self.dataChannelStateHandler;
        if (dcHandler) dcHandler(_signalingLabel ?: @"signaling-channel", NO);
        id<CMWebRTCTransportDelegate> del = self.transportDelegate;
        if (del) [del webrtcTransportDidCloseDataChannel:self];
    }
}

- (void)closePeerConnection {
    [self runOnMediaQueueSync:^{ [self releasePeerResources]; }];
}

- (void)releasePeerResources {
    _dtlsConnected = NO;
    if (_statsTimer) {
        dispatch_source_cancel(_statsTimer);
        _statsTimer = nil;
    }

    [self closeDataChannel];
    [_audioEngine stop];
    if (_decodeQueue) {
        dispatch_sync(_decodeQueue, ^{
            [self->_videoDecoder invalidate];
        });
    } else {
        [_videoDecoder invalidate];
    }

#if CM_HAS_WEBRTC_DEPS
    if (_sctpRegistered) {
        @synchronized (cm_sctp_owners) {
            [cm_sctp_owners removeObjectForKey:@((uintptr_t)_sctpAddress)];
        }
        usrsctp_deregister_address(_sctpAddress);
        _sctpAddress = NULL;
        _sctpRegistered = NO;
    }
    if (_srtpIn) {
        srtp_dealloc(_srtpIn);
        _srtpIn = NULL;
    }
    if (_srtpOut) {
        srtp_dealloc(_srtpOut);
        _srtpOut = NULL;
    }
    _srtpReady = NO;

    if (_mbedtlsInitialized) {
        mbedtls_ssl_free(&_ssl);
        mbedtls_ssl_config_free(&_sslConf);
        mbedtls_x509_crt_free(&_cert);
        mbedtls_pk_free(&_pkey);
        mbedtls_ctr_drbg_free(&_ctrDrbg);
        mbedtls_entropy_free(&_entropy);
        _mbedtlsInitialized = NO;
    }
    if (_juice) {
        juice_destroy(_juice);
        _juice = NULL;
    }
    memset(&_dtlsRxQueue, 0, sizeof(_dtlsRxQueue));
    _srtpKeysExported = NO;
    _remoteVideoSSRC = 0;
    _videoPayloadType = _audioPayloadType = -1;
    _activeVideoCodec = CMMediaVideoCodecUnknown;
    _primaryAppMid = nil;
    _sdpAnswerVersion = 0;
#endif

    if (_hevcDumpFile) {
        fflush(_hevcDumpFile);
        fclose(_hevcDumpFile);
        _hevcDumpFile = NULL;
    }

    _dtlsConnected = NO;
    [self notifyStateChange:CMWebRTCStateDisconnected error:nil];
}

- (void)runOnMediaQueueSync:(dispatch_block_t)block {
    if (!block) return;
    if (dispatch_get_specific(kCMMediaQueueKey) == kCMMediaQueueKey) {
        block();
    } else {
        dispatch_sync(_mediaQueue, block);
    }
}

- (void)prepareForPreviewRenegotiation {
    [self runOnMediaQueueSync:^{
        uint64_t nowMs = cm_webrtc_now_ms();
        self->_lastRenegotiationMs = nowMs;
        self->_diagDecoderResets++;
        [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] preview_renegotiation_prepare nowMs=%llu", (unsigned long long)nowMs]];
        self->_remoteVideoSSRC = 0;
        self->_renegotiationNeedsPLI = YES;
        atomic_store_explicit(&self->_awaitingRenegotiationFrame, true, memory_order_relaxed);
        cm_h265_depack_reset_for_renegotiation(self->_h265Depack, nowMs);
        cm_h264_depack_reset(self->_h264Depack);
#if CM_HAS_WEBRTC_DEPS
        [self resetInboundSRTPForRenegotiation];
#endif
        dispatch_async(self->_decodeQueue, ^{
            [self->_videoDecoder reset];
        });
    }];
}

// ============================================================================
// SDP Offer Handling & Answer Generation
// ============================================================================

- (nullable NSString *)handleRemoteOfferSDP:(NSString *)offerSDP
                                      error:(NSError * _Nullable * _Nullable)error {
    if (offerSDP.length == 0) {
        if (error) {
            *error = [NSError errorWithDomain:@"CMWebRTCEngine" code:-20
                                     userInfo:@{NSLocalizedDescriptionKey: @"Empty remote Offer SDP"}];
        }
        return nil;
    }

    CMParsedSDP parsed;
    NSMutableArray<NSString *> *inlineCandidates = [NSMutableArray array];
    cm_parse_offer_sdp(offerSDP, &parsed, inlineCandidates);

    // 1. Handle Blackmagic Camera's initial empty SDP Offer (zero m= sections)
    if (parsed.sectionCount == 0) {
        return @"v=0\r\n"
               @"o=- 1 0 IN IP4 0.0.0.0\r\n"
               @"s=-\r\n"
               @"t=0 0\r\n"
               @"a=group:BUNDLE\r\n";
    }

    // Locate the active application, video, and audio sections (Unified Plan may accumulate
    // multiple rejected m=video 0 / m=audio 0 sections across 30P -> 60P -> 24P switches).
    int activeVideoIdx = -1;
    int activeAudioIdx = -1;
    for (int i = 0; i < parsed.sectionCount; i++) {
        CMParsedMediaSection *sec = &parsed.sections[i];
        BOOL rejected = sec->inactive || (sec->port == 0 && !sec->bundleOnly);
        if (sec->kind == CMSDPSectionApp && !rejected) {
            _primaryAppMid = [NSString stringWithUTF8String:sec->mid];
        } else if (sec->kind == CMSDPSectionVideo && !rejected && (sec->h264PT >= 0 || sec->h265PT >= 0)) {
            activeVideoIdx = i;
        } else if (sec->kind == CMSDPSectionAudio && !rejected && sec->opusPT >= 0) {
            activeAudioIdx = i;
        }
    }

    // 2. Update media pipeline state on _mediaQueue (thread-safe, preserves DataChannel & last Metal frame)
    [self runOnMediaQueueSync:^{
        uint64_t nowMs = cm_webrtc_now_ms();
        BOOL isRenegotiation = self->_dtlsConnected;
        if (isRenegotiation) {
            self->_diagSdpRenegotiations++;
            [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] sdp_offer_received sections=%d activeVideoIdx=%d codec=%ld", parsed.sectionCount, activeVideoIdx, (long)self->_activeVideoCodec]];
        }
        if (activeVideoIdx >= 0) {
            const CMParsedMediaSection *vsec = &parsed.sections[activeVideoIdx];
            self->_lastRenegotiationMs = nowMs;
            self->_diagDecoderResets++;
            self->_remoteVideoSSRC = 0;
            self->_renegotiationNeedsPLI = YES;
            atomic_store_explicit(&self->_awaitingRenegotiationFrame, true, memory_order_relaxed);
            if (vsec->h264PT >= 0) {
                self->_videoPayloadType = vsec->h264PT;
                self->_activeVideoCodec = CMMediaVideoCodecH264;
                cm_h264_depack_reset(self->_h264Depack);
            } else if (vsec->h265PT >= 0) {
                self->_videoPayloadType = vsec->h265PT;
                self->_activeVideoCodec = CMMediaVideoCodecHEVC;
                cm_h265_depack_reset_for_renegotiation(self->_h265Depack, nowMs);
                cm_extract_hevc_sprop(vsec->h265Fmtp, self->_h265Depack);
                dispatch_async(self->_decodeQueue, ^{
                    [self->_videoDecoder configureHEVC];
                    [self->_videoDecoder reset];
                });
            }
#if CM_HAS_WEBRTC_DEPS
            if (isRenegotiation) {
                [self resetInboundSRTPForRenegotiation];
            }
#endif
        } else if (isRenegotiation) {
            self->_videoPayloadType = -1;
            self->_diagDecoderResets++;
            cm_h265_depack_reset_for_renegotiation(self->_h265Depack, nowMs);
            dispatch_async(self->_decodeQueue, ^{
                [self->_videoDecoder reset];
            });
        }

        if (activeAudioIdx >= 0) {
            self->_audioPayloadType = parsed.sections[activeAudioIdx].opusPT;
            [self->_audioEngine startWithError:nil];
        } else if (isRenegotiation) {
            self->_audioPayloadType = -1;
        }
    }];

    BOOL remoteIsActiveOnly = (strcmp(parsed.remoteSetup, "active") == 0);
    if (!_dtlsConnected) {
        _isDTLSClient = !remoteIsActiveOnly;
    }
    NSString *localSetup = _isDTLSClient ? @"active" : @"passive";

#if CM_HAS_WEBRTC_DEPS
    if (!_dtlsConnected && _juice) {
        NSMutableString *remoteIceDesc = [NSMutableString stringWithFormat:
                                          @"a=ice-ufrag:%s\r\na=ice-pwd:%s\r\n",
                                          parsed.remoteIceUfrag, parsed.remoteIcePwd];
        juice_set_remote_description(_juice, remoteIceDesc.UTF8String);
        for (NSString *cand in inlineCandidates) {
            juice_add_remote_candidate(_juice, cand.UTF8String);
        }
        [self configureDTLSSessionAsClient:_isDTLSClient];
        juice_gather_candidates(_juice);
        [self notifyStateChange:CMWebRTCStateConnecting error:nil];
    }
#endif

    // 4. Build RFC 3264 Unified Plan SDP Answer matching EXACT m= count and order of the Offer!
    _sdpAnswerVersion++;

    NSMutableArray<NSString *> *bundleMids = [NSMutableArray array];
    for (int i = 0; i < parsed.sectionCount; i++) {
        CMParsedMediaSection *sec = &parsed.sections[i];
        BOOL rejected = sec->inactive || (sec->port == 0 && !sec->bundleOnly);
        if (rejected) continue;
        if (sec->kind == CMSDPSectionApp ||
            (sec->kind == CMSDPSectionVideo && (sec->h264PT >= 0 || sec->h265PT >= 0)) ||
            (sec->kind == CMSDPSectionAudio && sec->opusPT >= 0)) {
            [bundleMids addObject:[NSString stringWithUTF8String:sec->mid]];
        }
    }

    NSMutableString *ans = [NSMutableString string];
    [ans appendString:@"v=0\r\n"];
    [ans appendFormat:@"o=- %llu %llu IN IP4 127.0.0.1\r\n",
     (unsigned long long)_sdpSessionId, (unsigned long long)_sdpAnswerVersion];
    [ans appendString:@"s=-\r\n"];
    [ans appendString:@"t=0 0\r\n"];
    if (bundleMids.count > 0) {
        [ans appendFormat:@"a=group:BUNDLE %@\r\n", [bundleMids componentsJoinedByString:@" "]];
    }
    [ans appendString:@"a=msid-semantic: WMS\r\n"];

    for (int i = 0; i < parsed.sectionCount; i++) {
        CMParsedMediaSection *sec = &parsed.sections[i];
        BOOL rejected = sec->inactive || (sec->port == 0 && !sec->bundleOnly);

        if (sec->kind == CMSDPSectionApp) {
            if (rejected) {
                [ans appendFormat:@"m=application 0 %s webrtc-datachannel\r\n",
                 sec->proto[0] ? sec->proto : "UDP/DTLS/SCTP"];
                [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
                [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
                [ans appendString:@"a=inactive\r\n"];
            } else {
                [ans appendString:@"m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"];
                [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
                [ans appendFormat:@"a=ice-ufrag:%@\r\n", _localIceUfrag];
                [ans appendFormat:@"a=ice-pwd:%@\r\n", _localIcePwd];
                [ans appendFormat:@"a=fingerprint:sha-256 %@\r\n", _localFingerprint];
                [ans appendFormat:@"a=setup:%@\r\n", localSetup];
                [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
                [ans appendFormat:@"a=sctp-port:%d\r\n", sec->sctpPort];
                [ans appendString:@"a=max-message-size:262144\r\n"];
            }
        } else if (sec->kind == CMSDPSectionVideo) {
            int chosenPT = (sec->h264PT >= 0) ? sec->h264PT : ((sec->h265PT >= 0) ? sec->h265PT : (sec->firstPT >= 0 ? sec->firstPT : 96));
            if (rejected || (sec->h264PT < 0 && sec->h265PT < 0)) {
                [ans appendFormat:@"m=video 0 %s %d\r\n",
                 sec->proto[0] ? sec->proto : "UDP/TLS/RTP/SAVPF", chosenPT];
                [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
                [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
                [ans appendString:@"a=inactive\r\n"];
            } else {
                BOOL useH264 = (sec->h264PT >= 0);
                [ans appendFormat:@"m=video 9 UDP/TLS/RTP/SAVPF %d\r\n", chosenPT];
                [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
                [ans appendFormat:@"a=ice-ufrag:%@\r\n", _localIceUfrag];
                [ans appendFormat:@"a=ice-pwd:%@\r\n", _localIcePwd];
                [ans appendFormat:@"a=fingerprint:sha-256 %@\r\n", _localFingerprint];
                [ans appendFormat:@"a=setup:%@\r\n", localSetup];
                [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
                [ans appendString:@"a=recvonly\r\n"];
                [ans appendString:@"a=rtcp-mux\r\n"];
                [ans appendFormat:@"a=rtpmap:%d %@/90000\r\n", chosenPT, useH264 ? @"H264" : @"H265"];
                if (useH264 && sec->h264Fmtp[0] != '\0') {
                    [ans appendFormat:@"a=fmtp:%d %s\r\n", chosenPT, sec->h264Fmtp];
                } else if (!useH264 && sec->h265Fmtp[0] != '\0') {
                    [ans appendFormat:@"a=fmtp:%d %s\r\n", chosenPT, sec->h265Fmtp];
                }
                [ans appendFormat:@"a=rtcp-fb:%d nack pli\r\n", chosenPT];
            }
        } else if (sec->kind == CMSDPSectionAudio) {
            int chosenPT = (sec->opusPT >= 0) ? sec->opusPT : (sec->firstPT >= 0 ? sec->firstPT : 96);
            if (rejected || sec->opusPT < 0) {
                [ans appendFormat:@"m=audio 0 %s %d\r\n",
                 sec->proto[0] ? sec->proto : "UDP/TLS/RTP/SAVPF", chosenPT];
                [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
                [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
                [ans appendString:@"a=inactive\r\n"];
            } else {
                [ans appendFormat:@"m=audio 9 UDP/TLS/RTP/SAVPF %d\r\n", chosenPT];
                [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
                [ans appendFormat:@"a=ice-ufrag:%@\r\n", _localIceUfrag];
                [ans appendFormat:@"a=ice-pwd:%@\r\n", _localIcePwd];
                [ans appendFormat:@"a=fingerprint:sha-256 %@\r\n", _localFingerprint];
                [ans appendFormat:@"a=setup:%@\r\n", localSetup];
                [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
                [ans appendString:@"a=recvonly\r\n"];
                [ans appendString:@"a=rtcp-mux\r\n"];
                [ans appendFormat:@"a=rtpmap:%d opus/48000/2\r\n", chosenPT];
                [ans appendFormat:@"a=fmtp:%d minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1\r\n", chosenPT];
            }
        } else {
            [ans appendFormat:@"m=%s 0 %s %d\r\n",
             sec->mediaName[0] ? sec->mediaName : "application",
             sec->proto[0] ? sec->proto : "UDP/TLS/RTP/SAVPF",
             sec->firstPT >= 0 ? sec->firstPT : 0];
            [ans appendString:@"c=IN IP4 0.0.0.0\r\n"];
            [ans appendFormat:@"a=mid:%s\r\n", sec->mid];
            [ans appendString:@"a=inactive\r\n"];
        }
    }

    if (_dbgLogPath) {
        NSString *sdpLog = [NSString stringWithFormat:@"[SDP_NEGOT v=%llu videoPT=%d audioPT=%d codec=%ld]\n--- OFFER ---\n%@\n--- ANSWER ---\n%@\n",
                            (unsigned long long)_sdpAnswerVersion, _videoPayloadType, _audioPayloadType,
                            (long)_activeVideoCodec, offerSDP, ans];
        NSFileHandle *fh = [NSFileHandle fileHandleForWritingAtPath:_dbgLogPath];
        if (fh) {
            [fh seekToEndOfFile];
            [fh writeData:[sdpLog dataUsingEncoding:NSUTF8StringEncoding]];
            [fh closeFile];
        }
    }

    return ans;
}

- (void)requestKeyFrame {
    if (_remoteVideoSSRC != 0) {
        [self onRequestPLIForSSRC:_remoteVideoSSRC];
    }
}

// ============================================================================
// Internal Depacketizer Callbacks
// ============================================================================

- (void)onH264ParamSetsSPS:(const uint8_t *)sps spsLen:(size_t)spsLen
                       PPS:(const uint8_t *)pps ppsLen:(size_t)ppsLen {
    [_videoDecoder configureH264WithSPS:sps spsLength:spsLen PPS:pps ppsLength:ppsLen];
}

- (void)onH264FrameAVCC:(const uint8_t *)avcc len:(size_t)len
                  rtpTS:(uint32_t)rtpTS isKeyframe:(BOOL)isKeyframe {
    uint64_t ptsUs = ((uint64_t)rtpTS * 1000000ULL) / 90000ULL;
    if ([_videoDecoder decodeH264AVCCData:avcc length:len ptsUs:ptsUs isKeyframe:isKeyframe]) {
        _framesInWindow++;
    }
}

- (void)diagEmitEvent:(NSString *)line {
    CMMediaDiagLogHandler handler = self.diagEventHandler;
    if (handler) handler(line);
}

- (void)onH265FrameAnnexB:(const uint8_t *)annexb len:(size_t)len
                    rtpTS:(uint32_t)rtpTS isKeyframe:(BOOL)isKeyframe {
    _dbgH265AuOut++;
    _diagAuCount++;
    _diagAuBytesSum += (uint64_t)len;
    if ((uint32_t)len > _diagMaxAuBytes) _diagMaxAuBytes = (uint32_t)len;
    if (_hevcDumpFile && annexb && len > 0) {
        fwrite(annexb, 1, len, _hevcDumpFile);
    }
    // Latency-safe backpressure: recording start can transiently switch the camera preview
    // from 30fps/6Mbps to ~48-60fps/9-10Mbps (and emit large IDR frames). The old pending>=4
    // rule fired on the first transient burst and forced wait-IRAP + PLI, collapsing the preview
    // to ~4fps in a self-sustaining loop. Allow a bounded queue (default 12 frames) and require
    // several consecutive over-threshold AUs before treating it as genuine sustained overload.
    int32_t pending = atomic_load_explicit(&_pendingDecodeFrames, memory_order_relaxed);
    if ((uint32_t)pending > _diagMaxPending) _diagMaxPending = (uint32_t)pending;
    if (!isKeyframe && pending >= _bpDropThreshold) {
        _bpOverStreak++;
    } else {
        _bpOverStreak = 0;
    }
    if (!isKeyframe && pending >= _bpDropThreshold && _bpOverStreak >= _bpDropStreakNeeded) {
        _bpOverStreak = 0;
        _auDroppedBackpressure++;
        _diagBpDrops++;
        _diagLastDropPending = (uint32_t)pending;
        _diagLastDropAuBytes = (uint32_t)len;
        uint64_t nowMs = cm_webrtc_now_ms();
        if (nowMs >= _diagLastBpLogMs + 1000) {
            _diagLastBpLogMs = nowMs;
            [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] bp_drop pending=%d threshold=%d streak=%d isKey=%d auBytes=%zu", pending, _bpDropThreshold, _bpDropStreakNeeded, isKeyframe ? 1 : 0, len]];
        }
        cm_h265_depack_force_wait_irap(_h265Depack, nowMs);
        [_videoDecoder markNeedsKeyframe];
        [self requestKeyFrame];
        return;
    }
    NSData *auCopy = [NSData dataWithBytes:annexb length:len];
    uint64_t ptsUs = ((uint64_t)rtpTS * 1000000ULL) / 90000ULL;
    atomic_fetch_add_explicit(&_pendingDecodeFrames, 1, memory_order_relaxed);
    dispatch_async(_decodeQueue, ^{
        BOOL ok = [self->_videoDecoder decodeHEVCAnnexBData:(const uint8_t *)auCopy.bytes
                                                     length:auCopy.length
                                                      ptsUs:ptsUs
                                                 isKeyframe:isKeyframe];
        atomic_fetch_sub_explicit(&self->_pendingDecodeFrames, 1, memory_order_relaxed);
        if (ok) {
            self->_framesInWindow++;
            self->_dbgHevcDecOk++;
            bool expected = true;
            if (atomic_compare_exchange_strong_explicit(&self->_awaitingRenegotiationFrame, &expected, false,
                                                        memory_order_acq_rel, memory_order_relaxed)) {
                void (^recHandler)(uint32_t, uint32_t) = self.previewStreamRecoveredHandler;
                if (recHandler) {
                    recHandler(self->_videoDecoder.videoWidth, self->_videoDecoder.videoHeight);
                }
            }
        }
    });
}

- (void)onRequestPLIForSSRC:(uint32_t)mediaSSRC {
#if CM_HAS_WEBRTC_DEPS
    _diagEnginePliSent++;
    if (!_srtpReady || !_srtpOut || !_juice) {
        return;
    }
    uint8_t rtcpBuf[64];
    int len = (int)cm_rtcp_build_pli(rtcpBuf, sizeof(rtcpBuf), _localSenderSSRC, mediaSSRC);
    if (len > 0 && srtp_protect_rtcp(_srtpOut, rtcpBuf, &len) == srtp_err_status_ok) {
        juice_send(_juice, (const char *)rtcpBuf, (size_t)len);
    }
#else
    (void)mediaSSRC;
#endif
}

- (void)onOpusPacket:(const uint8_t *)data len:(size_t)len {
    [_audioEngine pushOpusPacket:data length:len];
}

// ============================================================================
// Telemetry Timer (1Hz)
// ============================================================================

- (void)startStatsTimer {
    if (_statsTimer) return;
    _lastStatsMs = cm_webrtc_now_ms();
    _statsTimer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, _mediaQueue);
    dispatch_source_set_timer(_statsTimer,
                              dispatch_time(DISPATCH_TIME_NOW, 1 * NSEC_PER_SEC),
                              1 * NSEC_PER_SEC,
                              100 * NSEC_PER_MSEC);
    __weak typeof(self) weakSelf = self;
    dispatch_source_set_event_handler(_statsTimer, ^{
        __strong typeof(self) strongSelf = weakSelf;
        if (!strongSelf) return;

        uint64_t nowMs = cm_webrtc_now_ms();
        double dtSec = (double)(nowMs - strongSelf->_lastStatsMs) / 1000.0;
        if (dtSec < 0.1) dtSec = 1.0;

        CMDepackDetailedStats dstat = {0};
        if (strongSelf->_activeVideoCodec == CMMediaVideoCodecHEVC) {
            cm_h265_depack_get_detailed_stats(strongSelf->_h265Depack, &dstat);
        } else {
            uint32_t pktsRx = 0, pktsLost = 0, dropped = 0, plis = 0;
            cm_h264_depack_get_stats(strongSelf->_h264Depack, &pktsRx, &pktsLost, &dropped, &plis);
            dstat.rtp_packets_rx = pktsRx;
            dstat.rtp_seq_gaps = pktsLost;
            dstat.au_dropped_incomplete = dropped;
            dstat.pli_requests = plis;
        }

        uint64_t decSent = 0, decOut = 0, decCorrupt = 0;
        double decAvgMs = 0.0, decP95Ms = 0.0, decMaxMs = 0.0;
        [strongSelf->_videoDecoder getDecodeStatsSent:&decSent
                                                  out:&decOut
                                              corrupt:&decCorrupt
                                                avgMs:&decAvgMs
                                                p95Ms:&decP95Ms
                                                maxMs:&decMaxMs];

        CMMediaPipelineStats pipe = {0};
        pipe.udpPacketsRx          = strongSelf->_dbgUdpRtpRx;
        pipe.srtpOk                = strongSelf->_dbgSrtpOk;
        pipe.srtpFail              = strongSelf->_dbgSrtpFail;
        pipe.rtpVideoRx            = strongSelf->_dbgVideoRtpRx;
        pipe.rtpSeqGaps            = dstat.rtp_seq_gaps;
        pipe.rtpLate = dstat.late_packets;
        pipe.rtpRescued = dstat.rescued_runs;
        pipe.rtpReordered          = dstat.rtp_reordered;
        pipe.rtpDuplicates         = dstat.rtp_duplicates;
        pipe.rtpSeqWraps           = dstat.rtp_seq_wraps;
        pipe.auAssembledOk         = dstat.au_assembled_ok;
        pipe.auDroppedIncomplete   = dstat.au_dropped_incomplete;
        pipe.auDroppedWaitingIrap  = dstat.au_dropped_waiting_irap;
        pipe.auDroppedBackpressure = strongSelf->_auDroppedBackpressure;
        pipe.hevcFramesSent        = decSent;
        pipe.hevcFramesOut         = decOut;
        pipe.hevcFramesCorrupt     = decCorrupt;
        pipe.hevcDecodeAvgMs       = decAvgMs;
        pipe.hevcDecodeP95Ms       = decP95Ms;
        pipe.hevcDecodeMaxMs       = decMaxMs;
        pipe.decodeQueueDepth      = atomic_load_explicit(&strongSelf->_pendingDecodeFrames, memory_order_relaxed);
        pipe.pliSentCount          = dstat.pli_requests;
        pipe.keyframeRecoveryAvgMs = dstat.keyframe_recovery_avg_ms;
        pipe.keyframeRecoveryMaxMs = dstat.keyframe_recovery_max_ms;
        pipe.audioFramesRx         = strongSelf->_audioEngine.audioFramesRx;
        pipe.audioUnderruns        = strongSelf->_audioEngine.audioUnderruns;
        pipe.audioOverruns         = strongSelf->_audioEngine.audioOverruns;

        CMMediaStats st = {0};
        st.videoFps          = (double)strongSelf->_framesInWindow / dtSec;
        st.videoBitrateKbps  = ((double)strongSelf->_videoBytesInWindow * 8.0) / (dtSec * 1000.0);
        st.audioBitrateKbps  = ((double)strongSelf->_audioBytesInWindow * 8.0) / (dtSec * 1000.0);
        st.packetLossPercent = (dstat.rtp_packets_rx + dstat.rtp_seq_gaps > 0)
                               ? (100.0 * (double)dstat.rtp_seq_gaps / (double)(dstat.rtp_packets_rx + dstat.rtp_seq_gaps))
                               : 0.0;
        st.videoWidth        = strongSelf->_videoDecoder.videoWidth;
        st.videoHeight       = strongSelf->_videoDecoder.videoHeight;
        st.droppedFrames     = (uint32_t)(pipe.auDroppedIncomplete + pipe.auDroppedWaitingIrap + pipe.auDroppedBackpressure);
        st.pliCount          = (uint32_t)pipe.pliSentCount;
        st.audioBufferMs     = strongSelf->_audioEngine.currentBufferMs;
        st.activeVideoCodec  = strongSelf->_activeVideoCodec;
        st.pipeline          = pipe;

        uint32_t decW = strongSelf->_videoDecoder.videoWidth;
        uint32_t decH = strongSelf->_videoDecoder.videoHeight;
        if (decW > 0 && decH > 0) {
            if (strongSelf->_diagLastResW != 0 && (decW != strongSelf->_diagLastResW || decH != strongSelf->_diagLastResH)) {
                strongSelf->_diagResChanges++;
                [strongSelf diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] resolution_change %ux%u -> %ux%u", strongSelf->_diagLastResW, strongSelf->_diagLastResH, decW, decH]];
            }
            strongSelf->_diagLastResW = decW;
            strongSelf->_diagLastResH = decH;
        }

        strongSelf->_framesInWindow = 0;
        strongSelf->_videoBytesInWindow = 0;
        strongSelf->_audioBytesInWindow = 0;
        strongSelf->_lastStatsMs = nowMs;

        CMMediaStatsHandler handler = strongSelf.statsHandler;
        if (handler) handler(st);

        // Only format & emit 1Hz stderr/file debug line when _dbgLogPath is enabled
        if (strongSelf->_dbgLogPath) {
            NSString *dbgLine = [NSString stringWithFormat:
                                 @"[MEDIA_DBG] udp=%llu srtpOk=%llu srtpFail=%llu vRtp=%llu gaps=%llu reord=%llu dup=%llu wrap=%llu | auOk=%llu auInc=%llu auWait=%llu auBp=%llu | decSent=%llu decOut=%llu decCor=%llu decMs=%.2f/%.2f/%.2f q=%d | pli=%llu recMs=%.0f/%.0f | aRx=%llu aUnd=%llu aOvr=%llu\n",
                                 (unsigned long long)pipe.udpPacketsRx,
                                 (unsigned long long)pipe.srtpOk,
                                 (unsigned long long)pipe.srtpFail,
                                 (unsigned long long)pipe.rtpVideoRx,
                                 (unsigned long long)pipe.rtpSeqGaps,
                                 (unsigned long long)pipe.rtpReordered,
                                 (unsigned long long)pipe.rtpDuplicates,
                                 (unsigned long long)pipe.rtpSeqWraps,
                                 (unsigned long long)pipe.auAssembledOk,
                                 (unsigned long long)pipe.auDroppedIncomplete,
                                 (unsigned long long)pipe.auDroppedWaitingIrap,
                                 (unsigned long long)pipe.auDroppedBackpressure,
                                 (unsigned long long)pipe.hevcFramesSent,
                                 (unsigned long long)pipe.hevcFramesOut,
                                 (unsigned long long)pipe.hevcFramesCorrupt,
                                 pipe.hevcDecodeAvgMs, pipe.hevcDecodeP95Ms, pipe.hevcDecodeMaxMs,
                                 pipe.decodeQueueDepth,
                                 (unsigned long long)pipe.pliSentCount,
                                 pipe.keyframeRecoveryAvgMs, pipe.keyframeRecoveryMaxMs,
                                 (unsigned long long)pipe.audioFramesRx,
                                 (unsigned long long)pipe.audioUnderruns,
                                 (unsigned long long)pipe.audioOverruns];
            fprintf(stderr, "%s", dbgLine.UTF8String);
            NSFileHandle *fh = [NSFileHandle fileHandleForWritingAtPath:strongSelf->_dbgLogPath];
            if (fh) {
                [fh seekToEndOfFile];
                [fh writeData:[dbgLine dataUsingEncoding:NSUTF8StringEncoding]];
                [fh closeFile];
            }
        }
    });
    dispatch_resume(_statsTimer);
}

- (CMMediaDiagSnapshot)consumeDiagSnapshot {
    __block CMMediaDiagSnapshot snap;
    memset(&snap, 0, sizeof(snap));
    [self runOnMediaQueueSync:^{
        snap.ssrcChanges = self->_diagSsrcChanges;
        snap.payloadTypeChanges = self->_diagPayloadTypeChanges;
        snap.seqResets = self->_diagSeqResets;
        snap.srtpFailCount = self->_diagSrtpFailCount;
        snap.srtpReplayOldCount = self->_diagSrtpReplayOldCount;
        snap.sdpRenegotiations = self->_diagSdpRenegotiations;
        snap.decoderResets = self->_diagDecoderResets;
        snap.bpDrops = self->_diagBpDrops;
        snap.enginePliSent = self->_diagEnginePliSent;
        snap.resChanges = self->_diagResChanges;
        snap.mediaQueueSamples = self->_diagMqSamples;
        snap.mediaQueueWaitAvgMs = (self->_diagMqSamples > 0) ? (self->_diagMqWaitSumMs / (double)self->_diagMqSamples) : 0.0;
        snap.mediaQueueWaitMaxMs = self->_diagMqWaitMaxMs;
        snap.videoArrivalGapMaxMs = self->_maxVideoGapUs / 1000.0;
        self->_maxVideoGapUs = 0;
        snap.lastSsrc = self->_diagLastSsrc;
        snap.lastSeq = self->_diagLastSeq;
        snap.lastVideoPt = self->_diagLastVideoPt;
        snap.maxPending = self->_diagMaxPending;
        snap.maxAuBytes = self->_diagMaxAuBytes;
        snap.auBytesSum = self->_diagAuBytesSum;
        snap.auCount = self->_diagAuCount;
        snap.lastDropPending = self->_diagLastDropPending;
        snap.lastDropAuBytes = self->_diagLastDropAuBytes;

        self->_diagSsrcChanges = 0;
        self->_diagPayloadTypeChanges = 0;
        self->_diagSeqResets = 0;
        self->_diagSrtpFailCount = 0;
        self->_diagSrtpReplayOldCount = 0;
        self->_diagSdpRenegotiations = 0;
        self->_diagDecoderResets = 0;
        self->_diagBpDrops = 0;
        self->_diagEnginePliSent = 0;
        self->_diagResChanges = 0;
        self->_diagMqSamples = 0;
        self->_diagMqWaitSumMs = 0.0;
        self->_diagMqWaitMaxMs = 0.0;
        self->_diagMaxPending = 0;
        self->_diagMaxAuBytes = 0;
        self->_diagAuBytesSum = 0;
        self->_diagAuCount = 0;
    }];
    return snap;
}

#if CM_HAS_WEBRTC_DEPS

// ============================================================================
// DTLS 1.2 (mbedtls 2.28.9) / SRTP / SCTP Implementation
// ============================================================================

- (BOOL)setupSelfSignedRSACertificateWithError:(NSError * _Nullable * _Nullable)error {
    mbedtls_entropy_init(&_entropy);
    mbedtls_ctr_drbg_init(&_ctrDrbg);
    mbedtls_x509_crt_init(&_cert);
    mbedtls_pk_init(&_pkey);
    mbedtls_ssl_init(&_ssl);
    mbedtls_ssl_config_init(&_sslConf);
    _mbedtlsInitialized = YES;

    NSMutableString *fp = nil;
    const char *pers = "cinemonitor_dtls";
    int ret = mbedtls_ctr_drbg_seed(&_ctrDrbg, mbedtls_entropy_func, &_entropy,
                                    (const unsigned char *)pers, strlen(pers));
    if (ret != 0) goto fail;

    ret = mbedtls_pk_setup(&_pkey, mbedtls_pk_info_from_type(MBEDTLS_PK_RSA));
    if (ret != 0) goto fail;
    ret = mbedtls_rsa_gen_key(mbedtls_pk_rsa(_pkey), mbedtls_ctr_drbg_random, &_ctrDrbg, 2048, 65537);
    if (ret != 0) goto fail;

    mbedtls_x509write_cert crt;
    mbedtls_x509write_crt_init(&crt);
    mbedtls_x509write_crt_set_version(&crt, MBEDTLS_X509_CRT_VERSION_3);
    mbedtls_x509write_crt_set_md_alg(&crt, MBEDTLS_MD_SHA256);
    mbedtls_x509write_crt_set_subject_key(&crt, &_pkey);
    mbedtls_x509write_crt_set_issuer_key(&crt, &_pkey);
    mbedtls_x509write_crt_set_subject_name(&crt, "CN=CineMonitor");
    mbedtls_x509write_crt_set_issuer_name(&crt, "CN=CineMonitor");
    mbedtls_mpi serial;
    mbedtls_mpi_init(&serial);
    mbedtls_mpi_read_string(&serial, 10, "1");
    mbedtls_x509write_crt_set_serial(&crt, &serial);
    mbedtls_x509write_crt_set_validity(&crt, "20200101000000", "20351231235959");

    unsigned char derBuf[2048];
    int derLen = mbedtls_x509write_crt_der(&crt, derBuf, sizeof(derBuf),
                                           mbedtls_ctr_drbg_random, &_ctrDrbg);
    mbedtls_mpi_free(&serial);
    mbedtls_x509write_crt_free(&crt);
    if (derLen <= 0) {
        ret = derLen;
        goto fail;
    }

    const unsigned char *derStart = derBuf + sizeof(derBuf) - derLen;
    ret = mbedtls_x509_crt_parse_der(&_cert, derStart, (size_t)derLen);
    if (ret != 0) goto fail;

    unsigned char hash[32];
    mbedtls_sha256_ret(derStart, (size_t)derLen, hash, 0);
    fp = [NSMutableString stringWithCapacity:96];
    for (int i = 0; i < 32; i++) {
        [fp appendFormat:(i == 0) ? @"%02X" : @":%02X", hash[i]];
    }
    _localFingerprint = fp;
    return YES;

fail:
    if (error) {
        *error = [NSError errorWithDomain:@"CMWebRTCEngine.mbedtls" code:ret userInfo:nil];
    }
    return NO;
}

- (void)configureDTLSSessionAsClient:(BOOL)isClient {
    int endpoint = isClient ? MBEDTLS_SSL_IS_CLIENT : MBEDTLS_SSL_IS_SERVER;
    mbedtls_ssl_config_defaults(&_sslConf, endpoint,
                                MBEDTLS_SSL_TRANSPORT_DATAGRAM,
                                MBEDTLS_SSL_PRESET_DEFAULT);
    mbedtls_ssl_conf_authmode(&_sslConf, MBEDTLS_SSL_VERIFY_OPTIONAL);
    mbedtls_ssl_conf_rng(&_sslConf, mbedtls_ctr_drbg_random, &_ctrDrbg);
    mbedtls_ssl_conf_own_cert(&_sslConf, &_cert, &_pkey);

    static const mbedtls_ecp_group_id curves[] = {
        MBEDTLS_ECP_DP_CURVE25519,
        MBEDTLS_ECP_DP_SECP256R1,
        MBEDTLS_ECP_DP_SECP384R1,
        MBEDTLS_ECP_DP_NONE
    };
    mbedtls_ssl_conf_curves(&_sslConf, curves);

    static const mbedtls_ssl_srtp_profile srtpProfiles[] = {
        MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_80,
        MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32,
        MBEDTLS_TLS_SRTP_UNSET
    };
    mbedtls_ssl_conf_dtls_srtp_protection_profiles(&_sslConf, srtpProfiles);
    mbedtls_ssl_conf_export_keys_ext_cb(&_sslConf, cm_mbedtls_export_keys_ext_cb, (__bridge void *)self);

    mbedtls_ssl_setup(&_ssl, &_sslConf);
    mbedtls_ssl_set_mtu(&_ssl, 1380);
    mbedtls_ssl_set_bio(&_ssl, (__bridge void *)self,
                        cm_mbedtls_bio_send, cm_mbedtls_bio_recv, NULL);
    mbedtls_ssl_set_timer_cb(&_ssl, &_timer,
                             mbedtls_timing_set_delay, mbedtls_timing_get_delay);
}

- (void)stepDTLSHandshake {
    int ret = mbedtls_ssl_handshake(&_ssl);
    if (ret == 0) {
        _dtlsConnected = YES;
        [self notifyStateChange:CMWebRTCStateDTLSConnected error:nil];
        [self initSRTPFromDTLS];
        [self initSCTPOverDTLS];
    } else if (ret != MBEDTLS_ERR_SSL_WANT_READ && ret != MBEDTLS_ERR_SSL_WANT_WRITE) {
        [self notifyStateChange:CMWebRTCStateFailed
                          error:[NSError errorWithDomain:@"CMWebRTCEngine.DTLS" code:ret userInfo:nil]];
    }
}

- (void)initSRTPFromDTLS {
    if (!_srtpKeysExported || _srtpReady) return;

    mbedtls_dtls_srtp_info srtpInfo;
    memset(&srtpInfo, 0, sizeof(srtpInfo));
    mbedtls_ssl_get_dtls_srtp_negotiation_result(&_ssl, &srtpInfo);
    _dbgSrtpProfile = (int)srtpInfo.chosen_dtls_srtp_profile;

    uint8_t keyMat[60] = {0};
    int ret = mbedtls_ssl_tls_prf((mbedtls_tls_prf_types)_srtpTlsPrfType,
                                  _srtpMasterSecret, sizeof(_srtpMasterSecret),
                                  "EXTRACTOR-dtls_srtp",
                                  _srtpRandBytes, sizeof(_srtpRandBytes),
                                  keyMat, sizeof(keyMat));
    if (ret != 0) return;

    uint8_t clientKey[30], serverKey[30];
    memcpy(clientKey,      keyMat,      16);
    memcpy(clientKey + 16, keyMat + 32, 14);
    memcpy(serverKey,      keyMat + 16, 16);
    memcpy(serverKey + 16, keyMat + 46, 14);

    srtp_policy_t inPol, outPol;
    memset(&inPol,  0, sizeof(inPol));
    memset(&outPol, 0, sizeof(outPol));
    if (srtpInfo.chosen_dtls_srtp_profile == MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32) {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32(&inPol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&inPol.rtcp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32(&outPol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&outPol.rtcp);
    } else {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&inPol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&inPol.rtcp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&outPol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&outPol.rtcp);
    }
    inPol.ssrc.type = ssrc_any_inbound;
    inPol.key       = _isDTLSClient ? serverKey : clientKey;
    memcpy(_srtpInKey, inPol.key, 30);
    _srtpInProfile  = (int)srtpInfo.chosen_dtls_srtp_profile;

    outPol.ssrc.type = ssrc_any_outbound;
    outPol.key       = _isDTLSClient ? clientKey : serverKey;

    if (srtp_create(&_srtpIn, &inPol) == srtp_err_status_ok &&
        srtp_create(&_srtpOut, &outPol) == srtp_err_status_ok) {
        _srtpReady = YES;
    }
}

- (void)resetInboundSRTPForRenegotiation {
    if (!_srtpReady) return;
    srtp_policy_t inPol;
    memset(&inPol, 0, sizeof(inPol));
    if (_srtpInProfile == MBEDTLS_TLS_SRTP_AES128_CM_HMAC_SHA1_32) {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_32(&inPol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&inPol.rtcp);
    } else {
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&inPol.rtp);
        srtp_crypto_policy_set_aes_cm_128_hmac_sha1_80(&inPol.rtcp);
    }
    inPol.ssrc.type = ssrc_any_inbound;
    inPol.key       = _srtpInKey;

    srtp_t freshIn = NULL;
    if (srtp_create(&freshIn, &inPol) == srtp_err_status_ok && freshIn) {
        if (_srtpIn) {
            srtp_dealloc(_srtpIn);
        }
        _srtpIn = freshIn;
    }
}

- (void)initSCTPOverDTLS {
    if (_sctpSock) return;
    @synchronized (cm_sctp_owners) {
        _sctpAddress = (void *)(++cm_next_sctp_address);
        [cm_sctp_owners setObject:self forKey:@((uintptr_t)_sctpAddress)];
    }
    usrsctp_register_address(_sctpAddress);
    _sctpRegistered = YES;

    _sctpSock = usrsctp_socket(AF_CONN, SOCK_STREAM, IPPROTO_SCTP,
                               cm_usrsctp_recv_cb, NULL, 0, _sctpAddress);
    if (!_sctpSock) return;

    usrsctp_set_non_blocking(_sctpSock, 1);

    // Cap SCTP segment size to 1000B so large DataChannel messages (e.g. ~1220B SDP Answer)
    // always fragment cleanly below the 1380B DTLS MTU without MBEDTLS_ERR_SSL_BAD_INPUT_DATA.
    struct sctp_assoc_value maxseg = {0};
    maxseg.assoc_id    = SCTP_FUTURE_ASSOC;
    maxseg.assoc_value = 1000;
    usrsctp_setsockopt(_sctpSock, IPPROTO_SCTP, SCTP_MAXSEG, &maxseg, sizeof(maxseg));

    uint32_t nodelay = 1;
    usrsctp_setsockopt(_sctpSock, IPPROTO_SCTP, SCTP_NODELAY, &nodelay, sizeof(nodelay));

    struct sockaddr_conn sconn = {0};
    sconn.sconn_family = AF_CONN;
    sconn.sconn_port   = htons(5000);
    sconn.sconn_addr   = _sctpAddress;
    if (usrsctp_bind(_sctpSock, (struct sockaddr *)&sconn, sizeof(sconn)) < 0) {
        [self notifyStateChange:CMWebRTCStateFailed error:nil];
        return;
    }

    if (_isDTLSClient) {
        usrsctp_connect(_sctpSock, (struct sockaddr *)&sconn, sizeof(sconn));
    } else {
        usrsctp_listen(_sctpSock, 1);
    }
}

- (void)handleIncomingUDPPacket:(const uint8_t *)data length:(size_t)len enqueueUs:(uint64_t)enqueueUs {
    if (len < 1) return;
    if (enqueueUs > 0) {
        uint64_t nowUs = cm_webrtc_now_us();
        if (nowUs >= enqueueUs) {
            double waitMs = (double)(nowUs - enqueueUs) / 1000.0;
            _diagMqSamples++;
            _diagMqWaitSumMs += waitMs;
            if (waitMs > _diagMqWaitMaxMs) _diagMqWaitMaxMs = waitMs;
        }
    }
    uint8_t b0 = data[0];

    // RFC 7983 Demultiplexing: [20..63] -> DTLS, [128..191] -> RTP/RTCP
    if (b0 >= 20 && b0 <= 63) {
        dtls_queue_push(&_dtlsRxQueue, data, len);
        if (!_dtlsConnected) {
            [self stepDTLSHandshake];
        } else {
            uint8_t plain[4096];
            int n = mbedtls_ssl_read(&_ssl, plain, sizeof(plain));
            if (n > 0 && _sctpSock) {
                usrsctp_conninput(_sctpAddress, plain, (size_t)n, 0);
            }
        }
        return;
    }

    if (b0 >= 128 && b0 <= 191 && len >= 12) {
        _dbgUdpRtpRx++;
        if (!_srtpReady || !_srtpIn) return;

        uint8_t mutableBuf[2048];
        if (len > sizeof(mutableBuf)) return;
        memcpy(mutableBuf, data, len);
        int pktLen = (int)len;

        // RFC 5761: RTCP packet types are 192..223 in byte 1 (do NOT mask marker bit 0x80)
        if (mutableBuf[1] >= 192 && mutableBuf[1] <= 223) {
            srtp_unprotect_rtcp(_srtpIn, mutableBuf, &pktLen);
            return;
        }

        srtp_err_status_t srtpErr = srtp_unprotect(_srtpIn, mutableBuf, &pktLen);
        if (srtpErr == srtp_err_status_replay_old &&
            _lastRenegotiationMs > 0 &&
            (cm_webrtc_now_ms() <= _lastRenegotiationMs + 3000)) {
            // Auto-recover if remote restarted RTP seq on the same SSRC after renegotiation
            [self resetInboundSRTPForRenegotiation];
            memcpy(mutableBuf, data, len);
            pktLen = (int)len;
            srtpErr = srtp_unprotect(_srtpIn, mutableBuf, &pktLen);
        }
        if (srtpErr != srtp_err_status_ok || pktLen < 12) {
            _dbgSrtpFail++;
            _dbgLastSrtpErr = (int)srtpErr;
            _diagSrtpFailCount++;
            if (srtpErr == srtp_err_status_replay_old) _diagSrtpReplayOldCount++;
            uint64_t nowMs = cm_webrtc_now_ms();
            if (nowMs >= _diagLastSrtpFailLogMs + 1000) {
                _diagLastSrtpFailLogMs = nowMs;
                [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] srtp_fail err=%d len=%zu", (int)srtpErr, len]];
            }
            return;
        }
        _dbgSrtpOk++;

        CMRTPHeader hdr;
        if (!cm_rtp_parse_header(mutableBuf, (size_t)pktLen, &hdr)) {
            return;
        }
        _dbgLastPt = (int)hdr.payload_type;

        if (hdr.payload_type == _videoPayloadType) {
            _dbgVideoRtpRx++;
            BOOL ssrcChanged = (_remoteVideoSSRC != 0 && _remoteVideoSSRC != hdr.ssrc);
            if (ssrcChanged) {
                _diagSsrcChanges++;
                [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] ssrc_change old=%u new=%u seq=%u pt=%d", _remoteVideoSSRC, hdr.ssrc, hdr.seq, hdr.payload_type]];
            }
            if (_diagLastVideoPt >= 0 && hdr.payload_type != _diagLastVideoPt) {
                _diagPayloadTypeChanges++;
                [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] payload_type_change old=%d new=%d", _diagLastVideoPt, hdr.payload_type]];
            }
            _diagLastVideoPt = hdr.payload_type;
            if (!ssrcChanged && _diagLastSsrc == hdr.ssrc && _diagLastSeq >= 0) {
                int32_t seqDelta = (int32_t)hdr.seq - (int32_t)_diagLastSeq;
                if (seqDelta < -256 || seqDelta > 1024) {
                    _diagSeqResets++;
                    uint64_t nowMs = cm_webrtc_now_ms();
                    if (nowMs >= _diagLastSeqResetLogMs + 1000) {
                        _diagLastSeqResetLogMs = nowMs;
                        [self diagEmitEvent:[NSString stringWithFormat:@"[DIAG_EVT] seq_jump ssrc=%u prevSeq=%d seq=%u delta=%d", hdr.ssrc, _diagLastSeq, hdr.seq, seqDelta]];
                    }
                }
            }
            _diagLastSsrc = hdr.ssrc;
            _diagLastSeq = hdr.seq;
            _remoteVideoSSRC = hdr.ssrc;
            if (_renegotiationNeedsPLI || ssrcChanged) {
                _renegotiationNeedsPLI = NO;
                [self onRequestPLIForSSRC:hdr.ssrc];
            }
            // Timestamp at the UDP callback, before dispatch. Queue contention
            // must not count against the packet reorder deadline.
            if (_lastVideoArrivalUs && enqueueUs > _lastVideoArrivalUs)
                _maxVideoGapUs = MAX(_maxVideoGapUs, enqueueUs - _lastVideoArrivalUs);
            _lastVideoArrivalUs = enqueueUs;
            _videoBytesInWindow += (uint64_t)pktLen;
            if (_activeVideoCodec == CMMediaVideoCodecHEVC) {
                cm_h265_depack_push_rtp(_h265Depack, mutableBuf, (size_t)pktLen, enqueueUs ? enqueueUs / 1000 : cm_webrtc_now_ms());
            } else if (_activeVideoCodec == CMMediaVideoCodecH264) {
                cm_h264_depack_push_rtp(_h264Depack, mutableBuf, (size_t)pktLen, cm_webrtc_now_ms());
            }
        } else if (hdr.payload_type == _audioPayloadType) {
            _dbgAudioRtpRx++;
            _audioBytesInWindow += (uint64_t)pktLen;
            cm_opus_depack_push_rtp(_opusDepack, mutableBuf, (size_t)pktLen);
        }
    }
}

#endif /* CM_HAS_WEBRTC_DEPS */

@end
