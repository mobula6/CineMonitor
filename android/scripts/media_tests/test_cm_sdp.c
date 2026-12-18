/*
 * test_cm_sdp.c — Host unit tests for cm_sdp.c (offer parse / answer build / sprop extraction).
 */
#include "cm_sdp.h"

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int has_line(const char *text, const char *line) {
    /* match a full CRLF-delimited line */
    const char *p = text;
    size_t n = strlen(line);
    while ((p = strstr(p, line)) != NULL) {
        bool at_start = (p == text) || (p[-1] == '\n');
        bool at_end = (p[n] == '\r' || p[n] == '\n' || p[n] == '\0');
        if (at_start && at_end) return 1;
        p += n;
    }
    return 0;
}

static void test_empty_offer(void) {
    const char *offer =
        "v=0\r\n"
        "o=- 1 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n";
    CMSdpParsedOffer parsed;
    assert(cm_sdp_parse_offer(offer, &parsed));
    assert(parsed.section_count == 0);
    CMSdpAnswerParams params = { 123, 2, "u", "p", "AA:BB", "active" };
    char *ans = cm_sdp_build_answer(&parsed, &params);
    assert(ans != NULL);
    assert(strcmp(ans, "v=0\r\no=- 1 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE\r\n") == 0);
    free(ans);
    printf("[PASS] test_empty_offer\n");
}

static void test_unified_plan_offer(void) {
    const char *offer =
        "v=0\r\n"
        "o=- 4528564793656038957 2 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0 1 2 3 4\r\n"
        "a=msid-semantic: WMS\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=ice-ufrag:CamUfrag\r\n"
        "a=ice-pwd:CamPassword0123456789abcdef\r\n"
        "a=fingerprint:sha-256 AB:CD:EF:00:11:22\r\n"
        "a=setup:actpass\r\n"
        "a=mid:0\r\n"
        "a=sctp-port:5000\r\n"
        "a=max-message-size:262144\r\n"
        "a=candidate:1 1 udp 2122260223 192.168.1.50 54321 typ host generation 0\r\n"
        "m=video 0 UDP/TLS/RTP/SAVPF 96\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:1\r\n"
        "a=inactive\r\n"
        "m=audio 0 UDP/TLS/RTP/SAVPF 111\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:2\r\n"
        "a=inactive\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 96\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:3\r\n"
        "a=recvonly\r\n"
        "a=rtpmap:96 H265/90000\r\n"
        "a=fmtp:96 sprop-vps=QAEMAf//AWAAAAMAsAAAAwAAAwBdlAk=;sprop-sps=QgEBAWAAAAMAsAAAAwAAAwBdoAKAgC0WNrkky/AIAAADAAgAAAMBlCA=;sprop-pps=RAHBcrRiQA==\r\n"
        "a=rtcp-fb:96 nack pli\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:4\r\n"
        "a=recvonly\r\n"
        "a=rtpmap:111 opus/48000/2\r\n"
        "a=fmtp:111 minptime=10;useinbandfec=1\r\n";

    CMSdpParsedOffer p;
    assert(cm_sdp_parse_offer(offer, &p));
    assert(p.section_count == 5);
    assert(strcmp(p.remote_ice_ufrag, "CamUfrag") == 0);
    assert(strcmp(p.remote_ice_pwd, "CamPassword0123456789abcdef") == 0);
    assert(strcmp(p.remote_fingerprint, "AB:CD:EF:00:11:22") == 0);
    assert(strcmp(p.remote_setup, "actpass") == 0);
    assert(p.inline_candidate_count == 1);
    assert(strncmp(p.inline_candidates[0], "a=candidate:1 1 udp", 19) == 0);

    assert(p.sections[0].kind == CM_SDP_SECTION_APP);
    assert(p.sections[0].sctp_port == 5000);
    assert(strcmp(p.sections[0].mid, "0") == 0);
    assert(!cm_sdp_section_rejected(&p.sections[0]));

    assert(p.sections[1].kind == CM_SDP_SECTION_VIDEO);
    assert(p.sections[1].inactive);
    assert(cm_sdp_section_rejected(&p.sections[1]));
    assert(p.sections[1].h265_pt == -1);

    assert(p.sections[2].kind == CM_SDP_SECTION_AUDIO);
    assert(cm_sdp_section_rejected(&p.sections[2]));

    assert(p.sections[3].kind == CM_SDP_SECTION_VIDEO);
    assert(p.sections[3].h265_pt == 96);
    assert(p.sections[3].h264_pt == -1);
    assert(strstr(p.sections[3].h265_fmtp, "sprop-vps=") != NULL);

    assert(p.sections[4].kind == CM_SDP_SECTION_AUDIO);
    assert(p.sections[4].opus_pt == 111);
    assert(strcmp(p.sections[4].opus_fmtp, "minptime=10;useinbandfec=1") == 0);

    int app, vid, aud;
    cm_sdp_find_active(&p, &app, &vid, &aud);
    assert(app == 0 && vid == 3 && aud == 4);

    uint8_t vps[512], sps[512], pps[512];
    size_t vps_len, sps_len, pps_len;
    cm_sdp_extract_hevc_sprop(p.sections[3].h265_fmtp,
                              vps, sizeof(vps), &vps_len,
                              sps, sizeof(sps), &sps_len,
                              pps, sizeof(pps), &pps_len);
    assert(vps_len == 23);
    assert(vps[0] == 0x40 && vps[1] == 0x01);
    assert(sps_len == 41);
    assert(sps[0] == 0x42 && sps[1] == 0x01);
    assert(pps_len == 7);
    assert(pps[0] == 0x44 && pps[1] == 0x01);

    CMSdpAnswerParams params = { 7777ULL, 2, "LocUfrag", "LocPwd", "11:22:33", "active" };
    char *ans = cm_sdp_build_answer(&p, &params);
    assert(ans != NULL);
    assert(has_line(ans, "o=- 7777 2 IN IP4 127.0.0.1"));
    assert(has_line(ans, "a=group:BUNDLE 0 3 4"));
    assert(has_line(ans, "a=msid-semantic: WMS"));
    /* section 0 app */
    assert(has_line(ans, "m=application 9 UDP/DTLS/SCTP webrtc-datachannel"));
    assert(has_line(ans, "a=setup:active"));
    assert(has_line(ans, "a=mid:0"));
    assert(has_line(ans, "a=sctp-port:5000"));
    assert(has_line(ans, "a=max-message-size:262144"));
    assert(has_line(ans, "a=ice-ufrag:LocUfrag"));
    assert(has_line(ans, "a=ice-pwd:LocPwd"));
    assert(has_line(ans, "a=fingerprint:sha-256 11:22:33"));
    /* section 1 rejected video */
    assert(has_line(ans, "m=video 0 UDP/TLS/RTP/SAVPF 96"));
    assert(has_line(ans, "a=mid:1"));
    /* section 2 rejected audio */
    assert(has_line(ans, "m=audio 0 UDP/TLS/RTP/SAVPF 111"));
    assert(has_line(ans, "a=mid:2"));
    /* section 3 active video */
    assert(has_line(ans, "m=video 9 UDP/TLS/RTP/SAVPF 96"));
    assert(has_line(ans, "a=mid:3"));
    assert(has_line(ans, "a=recvonly"));
    assert(has_line(ans, "a=rtcp-mux"));
    assert(has_line(ans, "a=rtpmap:96 H265/90000"));
    assert(has_line(ans, "a=rtcp-fb:96 nack pli"));
    assert(strstr(ans, "sprop-vps=QAEMAf//AWAAAAMAsAAAAwAAAwBdlAk=") != NULL);
    /* section 4 active audio */
    assert(has_line(ans, "m=audio 9 UDP/TLS/RTP/SAVPF 111"));
    assert(has_line(ans, "a=mid:4"));
    assert(has_line(ans, "a=rtpmap:111 opus/48000/2"));
    assert(has_line(ans, "a=fmtp:111 minptime=10;useinbandfec=1;stereo=1;sprop-stereo=1"));

    /* count m= lines == offer's */
    int mcount = 0;
    for (char *q = ans; (q = strstr(q, "m=")) != NULL; q += 2) {
        if (q == ans || q[-1] == '\n') mcount++;
    }
    assert(mcount == 5);
    free(ans);
    printf("[PASS] test_unified_plan_offer\n");
}

static void test_h264_preferred_and_rejected_echo(void) {
    const char *offer =
        "v=0\r\n"
        "o=- 1 1 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "a=group:BUNDLE 0\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 99 102\r\n"
        "c=IN IP4 0.0.0.0\r\n"
        "a=mid:0\r\n"
        "a=setup:active\r\n"
        "a=ice-ufrag:U\r\n"
        "a=ice-pwd:P\r\n"
        "a=rtpmap:99 H265/90000\r\n"
        "a=rtpmap:102 H264/90000\r\n"
        "a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f;sprop-parameter-sets=Z0IAH5WoFAFuQA==,aM48gA==\r\n";
    CMSdpParsedOffer p;
    assert(cm_sdp_parse_offer(offer, &p));
    assert(p.section_count == 1);
    assert(p.sections[0].h265_pt == 99);
    assert(p.sections[0].h264_pt == 102);
    assert(strcmp(p.remote_setup, "active") == 0);

    uint8_t sps[128], pps[128];
    size_t sps_len = 0, pps_len = 0;
    cm_sdp_extract_h264_sprop(p.sections[0].h264_fmtp, sps, sizeof(sps), &sps_len, pps, sizeof(pps), &pps_len);
    assert(sps_len == 10);
    assert(pps_len == 4);
    assert(sps[0] == 0x67 && sps[1] == 0x42);
    assert(pps[0] == 0x68); /* 0x68 0xce 0x3c 0x80 */

    /* iOS prefers H264 when offered -> chosen PT 102 */
    CMSdpAnswerParams params = { 1, 2, "u", "p", "fp", "passive" };
    char *ans = cm_sdp_build_answer(&p, &params);
    assert(has_line(ans, "m=video 9 UDP/TLS/RTP/SAVPF 102"));
    assert(has_line(ans, "a=rtpmap:102 H264/90000"));
    assert(has_line(ans, "a=setup:passive"));
    assert(strstr(ans, "a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=42e01f;sprop-parameter-sets=Z0IAH5WoFAFuQA==,aM48gA==") != NULL);
    free(ans);
    printf("[PASS] test_h264_preferred_and_rejected_echo\n");
}

static void test_unknown_media_rejected(void) {
    const char *offer =
        "v=0\r\n"
        "o=- 1 1 IN IP4 127.0.0.1\r\n"
        "s=-\r\n"
        "t=0 0\r\n"
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n"
        "a=mid:0\r\n"
        "a=sctp-port:5100\r\n"
        "m=video 9 UDP/TLS/RTP/SAVPF 100\r\n"
        "a=mid:1\r\n"
        "a=rtpmap:100 VP8/90000\r\n"
        "m=audio 9 UDP/TLS/RTP/SAVPF 110\r\n"
        "a=mid:2\r\n"
        "a=rtpmap:110 PCMU/8000\r\n";
    CMSdpParsedOffer p;
    assert(cm_sdp_parse_offer(offer, &p));
    int app, vid, aud;
    cm_sdp_find_active(&p, &app, &vid, &aud);
    assert(app == 0 && vid == -1 && aud == -1);
    CMSdpAnswerParams params = { 1, 2, "u", "p", "fp", "active" };
    char *ans = cm_sdp_build_answer(&p, &params);
    assert(has_line(ans, "a=sctp-port:5100"));
    assert(has_line(ans, "m=video 0 UDP/TLS/RTP/SAVPF 100"));
    assert(has_line(ans, "m=audio 0 UDP/TLS/RTP/SAVPF 110"));
    assert(has_line(ans, "a=group:BUNDLE 0"));
    free(ans);
    printf("[PASS] test_unknown_media_rejected\n");
}

int main(void) {
    test_empty_offer();
    test_unified_plan_offer();
    test_h264_preferred_and_rejected_echo();
    test_unknown_media_rejected();
    printf("ALL SDP TESTS PASSED.\n");
    return 0;
}
