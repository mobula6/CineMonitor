/*
 * cm_sdp.c — Pure C99 SDP Offer parser + Unified Plan Answer builder.
 * Faithful port of CMWebRTCEngine.m cm_parse_offer_sdp / handleRemoteOfferSDP.
 */
#include "cm_sdp.h"

#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

const char *const CM_SDP_EMPTY_ANSWER =
    "v=0\r\n"
    "o=- 1 0 IN IP4 0.0.0.0\r\n"
    "s=-\r\n"
    "t=0 0\r\n"
    "a=group:BUNDLE\r\n";

static bool is_trim_char(char c) {
    return c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\f' || c == '\v';
}

static void copy_bounded(char *dst, size_t cap, const char *src) {
    if (cap == 0) return;
    if (!src) { dst[0] = '\0'; return; }
    size_t n = strlen(src);
    if (n >= cap) n = cap - 1;
    memcpy(dst, src, n);
    dst[n] = '\0';
}

static int parse_int(const char *s) {
    if (!s) return 0;
    return atoi(s);
}

/* Find next whitespace-delimited token inside [p, end). Returns token start/len. */
static bool next_token(const char **p, const char *end, const char **tok, size_t *tok_len) {
    const char *s = *p;
    while (s < end && (*s == ' ' || *s == '\t')) s++;
    if (s >= end) { *p = s; return false; }
    const char *b = s;
    while (s < end && *s != ' ' && *s != '\t') s++;
    *tok = b;
    *tok_len = (size_t)(s - b);
    *p = s;
    return true;
}

static void copy_token(char *dst, size_t cap, const char *tok, size_t len) {
    if (cap == 0) return;
    if (len >= cap) len = cap - 1;
    memcpy(dst, tok, len);
    dst[len] = '\0';
}

bool cm_sdp_section_rejected(const CMSdpMediaSection *sec) {
    if (!sec) return true;
    return sec->inactive || (sec->port == 0 && !sec->bundle_only);
}

bool cm_sdp_parse_offer(const char *sdp, CMSdpParsedOffer *out) {
    if (!sdp || !out) return false;
    memset(out, 0, sizeof(*out));
    int cur_idx = -1;

    char line[2048];
    const char *p = sdp;
    while (*p) {
        const char *line_start = p;
        while (*p && *p != '\r' && *p != '\n') p++;
        size_t raw_len = (size_t)(p - line_start);
        /* skip newline chars */
        while (*p == '\r' || *p == '\n') p++;

        /* trim */
        size_t b = 0, e = raw_len;
        while (b < e && is_trim_char(line_start[b])) b++;
        while (e > b && is_trim_char(line_start[e - 1])) e--;
        size_t len = e - b;
        if (len == 0) continue;
        if (len >= sizeof(line)) len = sizeof(line) - 1;
        memcpy(line, line_start + b, len);
        line[len] = '\0';

        if (strncmp(line, "m=", 2) == 0) {
            if (out->section_count >= CM_SDP_MAX_SECTIONS) {
                cur_idx = -1;
                continue;
            }
            cur_idx = out->section_count++;
            CMSdpMediaSection *sec = &out->sections[cur_idx];
            memset(sec, 0, sizeof(*sec));
            sec->sctp_port = 5000;
            sec->h264_pt = -1;
            sec->h265_pt = -1;
            sec->opus_pt = -1;
            sec->first_pt = -1;

            const char *q = line + 2;
            const char *end = line + len;
            const char *tok;
            size_t tlen;
            int idx = 0;
            while (next_token(&q, end, &tok, &tlen)) {
                switch (idx) {
                    case 0:
                        copy_token(sec->media_name, sizeof(sec->media_name), tok, tlen);
                        if (tlen == 11 && memcmp(tok, "application", 11) == 0) sec->kind = CM_SDP_SECTION_APP;
                        else if (tlen == 5 && memcmp(tok, "video", 5) == 0) sec->kind = CM_SDP_SECTION_VIDEO;
                        else if (tlen == 5 && memcmp(tok, "audio", 5) == 0) sec->kind = CM_SDP_SECTION_AUDIO;
                        else sec->kind = CM_SDP_SECTION_OTHER;
                        break;
                    case 1: {
                        char tmp[32];
                        copy_token(tmp, sizeof(tmp), tok, tlen);
                        sec->port = parse_int(tmp);
                        break;
                    }
                    case 2:
                        copy_token(sec->proto, sizeof(sec->proto), tok, tlen);
                        break;
                    case 3: {
                        char tmp[32];
                        copy_token(tmp, sizeof(tmp), tok, tlen);
                        sec->first_pt = parse_int(tmp);
                        break;
                    }
                    default:
                        break;
                }
                idx++;
            }
            snprintf(sec->mid, sizeof(sec->mid), "%d", cur_idx);
        } else if (strncmp(line, "a=ice-ufrag:", 12) == 0) {
            if (out->remote_ice_ufrag[0] == '\0') {
                copy_bounded(out->remote_ice_ufrag, sizeof(out->remote_ice_ufrag), line + 12);
            }
        } else if (strncmp(line, "a=ice-pwd:", 10) == 0) {
            if (out->remote_ice_pwd[0] == '\0') {
                copy_bounded(out->remote_ice_pwd, sizeof(out->remote_ice_pwd), line + 10);
            }
        } else if (strncmp(line, "a=fingerprint:sha-256 ", 22) == 0) {
            if (out->remote_fingerprint[0] == '\0') {
                copy_bounded(out->remote_fingerprint, sizeof(out->remote_fingerprint), line + 22);
            }
        } else if (strncmp(line, "a=setup:", 8) == 0) {
            if (out->remote_setup[0] == '\0') {
                copy_bounded(out->remote_setup, sizeof(out->remote_setup), line + 8);
            }
        } else if (strncmp(line, "a=candidate:", 12) == 0) {
            if (out->inline_candidate_count < CM_SDP_MAX_INLINE_CANDS) {
                copy_bounded(out->inline_candidates[out->inline_candidate_count],
                             sizeof(out->inline_candidates[0]), line);
                out->inline_candidate_count++;
            }
        } else if (cur_idx >= 0) {
            CMSdpMediaSection *sec = &out->sections[cur_idx];
            if (strcmp(line, "a=bundle-only") == 0) {
                sec->bundle_only = true;
            } else if (strcmp(line, "a=inactive") == 0) {
                sec->inactive = true;
            } else if (strncmp(line, "a=mid:", 6) == 0) {
                copy_bounded(sec->mid, sizeof(sec->mid), line + 6);
            } else if (sec->kind == CM_SDP_SECTION_APP && strncmp(line, "a=sctp-port:", 12) == 0) {
                sec->sctp_port = parse_int(line + 12);
            } else if (sec->kind == CM_SDP_SECTION_VIDEO && strncmp(line, "a=rtpmap:", 9) == 0) {
                const char *q = line + 9;
                const char *end = line + len;
                const char *tok;
                size_t tlen;
                char ptbuf[32];
                if (next_token(&q, end, &tok, &tlen) && next_token(&q, end, &tok, &tlen)) {
                    char codec[64];
                    copy_token(codec, sizeof(codec), tok, tlen);
                    for (size_t i = 0; codec[i]; i++) {
                        if (codec[i] >= 'a' && codec[i] <= 'z') codec[i] = (char)(codec[i] - 'a' + 'A');
                    }
                    /* first token was PT; re-read from line+9 */
                    const char *q2 = line + 9;
                    if (next_token(&q2, end, &tok, &tlen)) {
                        copy_token(ptbuf, sizeof(ptbuf), tok, tlen);
                        int pt = parse_int(ptbuf);
                        if (strncmp(codec, "H264/", 5) == 0 && sec->h264_pt < 0) {
                            sec->h264_pt = pt;
                        } else if ((strncmp(codec, "H265/", 5) == 0 || strncmp(codec, "HEVC/", 5) == 0) && sec->h265_pt < 0) {
                            sec->h265_pt = pt;
                        }
                    }
                }
            } else if (sec->kind == CM_SDP_SECTION_VIDEO && strncmp(line, "a=fmtp:", 7) == 0) {
                const char *rest = line + 7;
                const char *sp = strchr(rest, ' ');
                if (sp) {
                    char ptbuf[32];
                    size_t ptlen = (size_t)(sp - rest);
                    copy_token(ptbuf, sizeof(ptbuf), rest, ptlen);
                    int pt = parse_int(ptbuf);
                    const char *params = sp + 1;
                    if (pt == sec->h264_pt) {
                        copy_bounded(sec->h264_fmtp, sizeof(sec->h264_fmtp), params);
                    } else if (pt == sec->h265_pt) {
                        copy_bounded(sec->h265_fmtp, sizeof(sec->h265_fmtp), params);
                    }
                }
            } else if (sec->kind == CM_SDP_SECTION_AUDIO && strncmp(line, "a=rtpmap:", 9) == 0) {
                const char *q = line + 9;
                const char *end = line + len;
                const char *tok;
                size_t tlen;
                char ptbuf[32];
                if (next_token(&q, end, &tok, &tlen)) {
                    copy_token(ptbuf, sizeof(ptbuf), tok, tlen);
                    int pt = parse_int(ptbuf);
                    if (next_token(&q, end, &tok, &tlen)) {
                        if (tlen >= 5 && (tok[0] == 'o' || tok[0] == 'O') &&
                            (tok[1] == 'p' || tok[1] == 'P') &&
                            (tok[2] == 'u' || tok[2] == 'U') &&
                            (tok[3] == 's' || tok[3] == 'S') && tok[4] == '/') {
                            sec->opus_pt = pt;
                        }
                    }
                }
            } else if (sec->kind == CM_SDP_SECTION_AUDIO && strncmp(line, "a=fmtp:", 7) == 0) {
                const char *rest = line + 7;
                const char *sp = strchr(rest, ' ');
                if (sp) {
                    char ptbuf[32];
                    size_t ptlen = (size_t)(sp - rest);
                    copy_token(ptbuf, sizeof(ptbuf), rest, ptlen);
                    int pt = parse_int(ptbuf);
                    if (pt == sec->opus_pt) {
                        copy_bounded(sec->opus_fmtp, sizeof(sec->opus_fmtp), sp + 1);
                    }
                }
            }
        }
    }
    return true;
}

void cm_sdp_find_active(const CMSdpParsedOffer *offer,
                        int *out_app_idx, int *out_video_idx, int *out_audio_idx) {
    int app = -1, video = -1, audio = -1;
    if (offer) {
        for (int i = 0; i < offer->section_count; i++) {
            const CMSdpMediaSection *sec = &offer->sections[i];
            if (cm_sdp_section_rejected(sec)) continue;
            if (sec->kind == CM_SDP_SECTION_APP) {
                app = i;
            } else if (sec->kind == CM_SDP_SECTION_VIDEO) {
                if (sec->h264_pt >= 0 || sec->h265_pt >= 0) video = i;
            } else if (sec->kind == CM_SDP_SECTION_AUDIO) {
                if (sec->opus_pt >= 0) audio = i;
            }
        }
    }
    if (out_app_idx) *out_app_idx = app;
    if (out_video_idx) *out_video_idx = video;
    if (out_audio_idx) *out_audio_idx = audio;
}

/* ------------------------- dynamic string builder ------------------------- */
typedef struct {
    char *buf;
    size_t len;
    size_t cap;
    bool failed;
} CmStrBuf;

static void sb_init(CmStrBuf *sb, size_t cap) {
    sb->cap = cap;
    sb->len = 0;
    sb->failed = false;
    sb->buf = (char *)malloc(cap);
    if (!sb->buf) { sb->failed = true; sb->cap = 0; return; }
    sb->buf[0] = '\0';
}

static void sb_reserve(CmStrBuf *sb, size_t extra) {
    if (sb->failed) return;
    if (sb->len + extra + 1 <= sb->cap) return;
    size_t ncap = sb->cap ? sb->cap * 2 : 4096;
    while (ncap < sb->len + extra + 1) ncap *= 2;
    char *nb = (char *)realloc(sb->buf, ncap);
    if (!nb) { sb->failed = true; return; }
    sb->buf = nb;
    sb->cap = ncap;
}

static void sb_append(CmStrBuf *sb, const char *s) {
    if (sb->failed || !s) return;
    size_t n = strlen(s);
    sb_reserve(sb, n);
    if (sb->failed) return;
    memcpy(sb->buf + sb->len, s, n);
    sb->len += n;
    sb->buf[sb->len] = '\0';
}

static void sb_appendf(CmStrBuf *sb, const char *fmt, ...) {
    if (sb->failed) return;
    char tmp[1400];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(tmp, sizeof(tmp), fmt, ap);
    va_end(ap);
    if (n < 0) { sb->failed = true; return; }
    if ((size_t)n < sizeof(tmp)) {
        sb_append(sb, tmp);
    } else {
        /* rare: fmtp longer than stack buffer */
        char *big = (char *)malloc((size_t)n + 1);
        if (!big) { sb->failed = true; return; }
        va_start(ap, fmt);
        vsnprintf(big, (size_t)n + 1, fmt, ap);
        va_end(ap);
        sb_append(sb, big);
        free(big);
    }
}

static const char *nonempty_or(const char *s, const char *fallback) {
    return (s && s[0]) ? s : fallback;
}

char *cm_sdp_build_answer(const CMSdpParsedOffer *offer, const CMSdpAnswerParams *params) {
    if (!offer || !params) return NULL;
    if (offer->section_count == 0) {
        char *empty = (char *)malloc(strlen(CM_SDP_EMPTY_ANSWER) + 1);
        if (empty) strcpy(empty, CM_SDP_EMPTY_ANSWER);
        return empty;
    }

    CmStrBuf sb;
    sb_init(&sb, 4096);

    sb_append(&sb, "v=0\r\n");
    sb_appendf(&sb, "o=- %llu %llu IN IP4 127.0.0.1\r\n",
               (unsigned long long)params->session_id,
               (unsigned long long)params->answer_version);
    sb_append(&sb, "s=-\r\n");
    sb_append(&sb, "t=0 0\r\n");

    /* BUNDLE mids (non-rejected app, or video with H264/H265, or audio with Opus) */
    int bundle_count = 0;
    for (int i = 0; i < offer->section_count; i++) {
        const CMSdpMediaSection *sec = &offer->sections[i];
        if (cm_sdp_section_rejected(sec)) continue;
        bool include = false;
        if (sec->kind == CM_SDP_SECTION_APP) include = true;
        else if (sec->kind == CM_SDP_SECTION_VIDEO && (sec->h264_pt >= 0 || sec->h265_pt >= 0)) include = true;
        else if (sec->kind == CM_SDP_SECTION_AUDIO && sec->opus_pt >= 0) include = true;
        if (include) bundle_count++;
    }
    if (bundle_count > 0) {
        sb_append(&sb, "a=group:BUNDLE");
        for (int i = 0; i < offer->section_count; i++) {
            const CMSdpMediaSection *sec = &offer->sections[i];
            if (cm_sdp_section_rejected(sec)) continue;
            bool include = false;
            if (sec->kind == CM_SDP_SECTION_APP) include = true;
            else if (sec->kind == CM_SDP_SECTION_VIDEO && (sec->h264_pt >= 0 || sec->h265_pt >= 0)) include = true;
            else if (sec->kind == CM_SDP_SECTION_AUDIO && sec->opus_pt >= 0) include = true;
            if (include) sb_appendf(&sb, " %s", sec->mid);
        }
        sb_append(&sb, "\r\n");
    }
    sb_append(&sb, "a=msid-semantic: WMS\r\n");

    const char *local_setup = nonempty_or(params->local_setup, "passive");

    for (int i = 0; i < offer->section_count; i++) {
        const CMSdpMediaSection *sec = &offer->sections[i];
        bool rejected = cm_sdp_section_rejected(sec);

        if (sec->kind == CM_SDP_SECTION_APP) {
            if (rejected) {
                sb_appendf(&sb, "m=application 0 %s webrtc-datachannel\r\n",
                           nonempty_or(sec->proto, "UDP/DTLS/SCTP"));
                sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
                sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
                sb_append(&sb, "a=inactive\r\n");
            } else {
                sb_append(&sb, "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n");
                sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
                sb_appendf(&sb, "a=ice-ufrag:%s\r\n", nonempty_or(params->local_ufrag, ""));
                sb_appendf(&sb, "a=ice-pwd:%s\r\n", nonempty_or(params->local_pwd, ""));
                sb_appendf(&sb, "a=fingerprint:sha-256 %s\r\n", nonempty_or(params->local_fingerprint, ""));
                sb_appendf(&sb, "a=setup:%s\r\n", local_setup);
                sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
                sb_appendf(&sb, "a=sctp-port:%d\r\n", sec->sctp_port);
                sb_append(&sb, "a=max-message-size:262144\r\n");
            }
        } else if (sec->kind == CM_SDP_SECTION_VIDEO) {
            int chosen_pt = (sec->h264_pt >= 0) ? sec->h264_pt
                          : ((sec->h265_pt >= 0) ? sec->h265_pt
                          : ((sec->first_pt >= 0) ? sec->first_pt : 96));
            if (rejected || (sec->h264_pt < 0 && sec->h265_pt < 0)) {
                sb_appendf(&sb, "m=video 0 %s %d\r\n",
                           nonempty_or(sec->proto, "UDP/TLS/RTP/SAVPF"), chosen_pt);
                sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
                sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
                sb_append(&sb, "a=inactive\r\n");
            } else {
                bool use_h264 = (sec->h264_pt >= 0);
                sb_appendf(&sb, "m=video 9 UDP/TLS/RTP/SAVPF %d\r\n", chosen_pt);
                sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
                sb_appendf(&sb, "a=ice-ufrag:%s\r\n", nonempty_or(params->local_ufrag, ""));
                sb_appendf(&sb, "a=ice-pwd:%s\r\n", nonempty_or(params->local_pwd, ""));
                sb_appendf(&sb, "a=fingerprint:sha-256 %s\r\n", nonempty_or(params->local_fingerprint, ""));
                sb_appendf(&sb, "a=setup:%s\r\n", local_setup);
                sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
                sb_append(&sb, "a=recvonly\r\n");
                sb_append(&sb, "a=rtcp-mux\r\n");
                sb_appendf(&sb, "a=rtpmap:%d %s/90000\r\n", chosen_pt, use_h264 ? "H264" : "H265");
                if (use_h264 && sec->h264_fmtp[0] != '\0') {
                    sb_appendf(&sb, "a=fmtp:%d %s\r\n", chosen_pt, sec->h264_fmtp);
                } else if (!use_h264 && sec->h265_fmtp[0] != '\0') {
                    sb_appendf(&sb, "a=fmtp:%d %s\r\n", chosen_pt, sec->h265_fmtp);
                }
                sb_appendf(&sb, "a=rtcp-fb:%d nack pli\r\n", chosen_pt);
            }
        } else if (sec->kind == CM_SDP_SECTION_AUDIO) {
            int chosen_pt = (sec->opus_pt >= 0) ? sec->opus_pt : ((sec->first_pt >= 0) ? sec->first_pt : 96);
            if (rejected || sec->opus_pt < 0) {
                sb_appendf(&sb, "m=audio 0 %s %d\r\n",
                           nonempty_or(sec->proto, "UDP/TLS/RTP/SAVPF"), chosen_pt);
                sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
                sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
                sb_append(&sb, "a=inactive\r\n");
            } else {
                sb_appendf(&sb, "m=audio 9 UDP/TLS/RTP/SAVPF %d\r\n", chosen_pt);
                sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
                sb_appendf(&sb, "a=ice-ufrag:%s\r\n", nonempty_or(params->local_ufrag, ""));
                sb_appendf(&sb, "a=ice-pwd:%s\r\n", nonempty_or(params->local_pwd, ""));
                sb_appendf(&sb, "a=fingerprint:sha-256 %s\r\n", nonempty_or(params->local_fingerprint, ""));
                sb_appendf(&sb, "a=setup:%s\r\n", local_setup);
                sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
                sb_append(&sb, "a=recvonly\r\n");
                sb_append(&sb, "a=rtcp-mux\r\n");
                sb_appendf(&sb, "a=rtpmap:%d opus/48000/2\r\n", chosen_pt);
                sb_appendf(&sb, "a=fmtp:%d minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1\r\n", chosen_pt);
            }
        } else {
            sb_appendf(&sb, "m=%s 0 %s %d\r\n",
                       nonempty_or(sec->media_name, "application"),
                       nonempty_or(sec->proto, "UDP/TLS/RTP/SAVPF"),
                       sec->first_pt >= 0 ? sec->first_pt : 0);
            sb_append(&sb, "c=IN IP4 0.0.0.0\r\n");
            sb_appendf(&sb, "a=mid:%s\r\n", sec->mid);
            sb_append(&sb, "a=inactive\r\n");
        }
    }

    if (sb.failed) {
        free(sb.buf);
        return NULL;
    }
    return sb.buf;
}

size_t cm_sdp_base64_decode(const char *in, size_t in_len, uint8_t *out, size_t out_cap) {
    if (!in || !out) return 0;
    int val = 0, valb = -8;
    size_t olen = 0;
    for (size_t i = 0; i < in_len; i++) {
        unsigned char c = (unsigned char)in[i];
        if (c == '=') break;
        int d;
        if (c >= 'A' && c <= 'Z') d = c - 'A';
        else if (c >= 'a' && c <= 'z') d = c - 'a' + 26;
        else if (c >= '0' && c <= '9') d = c - '0' + 52;
        else if (c == '+') d = 62;
        else if (c == '/') d = 63;
        else continue; /* ignore unknown chars (mirrors NSDataBase64DecodingIgnoreUnknownCharacters) */
        val = (val << 6) + d;
        valb += 6;
        if (valb >= 0) {
            if (olen >= out_cap) return olen;
            out[olen++] = (uint8_t)((val >> valb) & 0xFF);
            valb -= 8;
        }
    }
    return olen;
}

static void trim_range(const char **s, size_t *len) {
    while (*len > 0 && is_trim_char((*s)[0])) { (*s)++; (*len)--; }
    while (*len > 0 && is_trim_char((*s)[*len - 1])) { (*len)--; }
}

void cm_sdp_extract_hevc_sprop(const char *fmtp,
                               uint8_t *vps, size_t vps_cap, size_t *vps_len,
                               uint8_t *sps, size_t sps_cap, size_t *sps_len,
                               uint8_t *pps, size_t pps_cap, size_t *pps_len) {
    if (vps_len) *vps_len = 0;
    if (sps_len) *sps_len = 0;
    if (pps_len) *pps_len = 0;
    if (!fmtp || !fmtp[0]) return;

    const char *p = fmtp;
    while (*p) {
        const char *semi = strchr(p, ';');
        const char *tok = p;
        size_t tlen = semi ? (size_t)(semi - p) : strlen(p);
        trim_range(&tok, &tlen);
        if (tlen > 10 && memcmp(tok, "sprop-vps=", 10) == 0 && vps && vps_len) {
            *vps_len = cm_sdp_base64_decode(tok + 10, tlen - 10, vps, vps_cap);
        } else if (tlen > 10 && memcmp(tok, "sprop-sps=", 10) == 0 && sps && sps_len) {
            *sps_len = cm_sdp_base64_decode(tok + 10, tlen - 10, sps, sps_cap);
        } else if (tlen > 10 && memcmp(tok, "sprop-pps=", 10) == 0 && pps && pps_len) {
            *pps_len = cm_sdp_base64_decode(tok + 10, tlen - 10, pps, pps_cap);
        }
        if (!semi) break;
        p = semi + 1;
    }
}

void cm_sdp_extract_h264_sprop(const char *fmtp,
                               uint8_t *sps, size_t sps_cap, size_t *sps_len,
                               uint8_t *pps, size_t pps_cap, size_t *pps_len) {
    if (sps_len) *sps_len = 0;
    if (pps_len) *pps_len = 0;
    if (!fmtp || !fmtp[0]) return;

    const char *p = fmtp;
    while (*p) {
        const char *semi = strchr(p, ';');
        const char *tok = p;
        size_t tlen = semi ? (size_t)(semi - p) : strlen(p);
        trim_range(&tok, &tlen);
        if (tlen > 21 && memcmp(tok, "sprop-parameter-sets=", 21) == 0) {
            const char *val = tok + 21;
            size_t vlen = tlen - 21;
            const char *comma = memchr(val, ',', vlen);
            if (comma) {
                if (sps && sps_len) {
                    *sps_len = cm_sdp_base64_decode(val, (size_t)(comma - val), sps, sps_cap);
                }
                if (pps && pps_len) {
                    const char *pstart = comma + 1;
                    size_t plen = vlen - (size_t)(pstart - val);
                    *pps_len = cm_sdp_base64_decode(pstart, plen, pps, pps_cap);
                }
            }
            break;
        }
        if (!semi) break;
        p = semi + 1;
    }
}
