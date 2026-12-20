/*
 * test_protobuf_vectors.c - Golden wire vectors for CMProtobufCodec (contract P2-4 / P1-7 / P1-14)
 *
 * Build & run on macOS with ASan + UBSan:
 *   clang -std=c99 -O2 -g -fsanitize=address,undefined -Wall -Wextra -Werror \
 *     -I CineMonitor/Protocol CineMonitor/Protocol/CMProtobufCodec.c \
 *     tools/test_protobuf_vectors.c -o /tmp/test_protobuf_vectors && /tmp/test_protobuf_vectors
 *
 * Wire vectors come from real device probe out/phase0/device/43_bmd_probe_v3.json
 * and from the frozen dual-platform contract §6 (P2-4 golden vectors).
 */

#include "CMProtobufCodec.h"
#include <assert.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    int count;
    cm_pb_subordinate_msg_t last;
} vec_ctx_t;

static void on_msg(const cm_pb_subordinate_msg_t *msg, void *userdata) {
    vec_ctx_t *ctx = (vec_ctx_t *)userdata;
    ctx->count++;
    ctx->last = *msg;
}

static size_t put_varint(uint8_t *out, uint64_t v) {
    size_t n = 0;
    while (v >= 0x80) {
        out[n++] = (uint8_t)((v & 0x7F) | 0x80);
        v >>= 7;
    }
    out[n++] = (uint8_t)v;
    return n;
}

static size_t put_tag(uint8_t *out, uint32_t field, uint32_t wt) {
    return put_varint(out, ((uint64_t)field << 3) | (wt & 7));
}

static size_t put_len_field(uint8_t *out, uint32_t field, const uint8_t *data, size_t len) {
    size_t n = 0;
    n += put_tag(out + n, field, 2);
    n += put_varint(out + n, len);
    if (len > 0) {
        memcpy(out + n, data, len);
        n += len;
    }
    return n;
}

static size_t hex2bytes(const char *hex, uint8_t *out, size_t cap) {
    size_t len = strlen(hex);
    assert((len % 2) == 0);
    size_t n = len / 2;
    assert(n <= cap);
    for (size_t i = 0; i < n; i++) {
        unsigned v = 0;
        sscanf(hex + i * 2, "%2x", &v);
        out[i] = (uint8_t)v;
    }
    return n;
}

// Wrap a Property{id, value} into SubordinateMessages -> SubordinateMessage -> kind event.
static size_t build_property_packet(uint8_t *out, size_t cap,
                                    uint32_t prop_id, const uint8_t *val, size_t vlen,
                                    uint32_t kind, uint32_t *out_len) {
    uint8_t prop[1024];
    size_t plen = 0;
    plen += put_tag(prop + plen, 1, 0);
    plen += put_varint(prop + plen, prop_id);
    if (val) {
        plen += put_len_field(prop + plen, prop_id, val, vlen);
    }

    uint8_t ev[1024];
    size_t elen = put_len_field(ev, 1, prop, plen);

    uint8_t sub[1200];
    size_t slen = 0;
    slen += put_tag(sub + slen, 1, 0);
    slen += put_varint(sub + slen, 1);
    slen += put_len_field(sub + slen, kind, ev, elen);

    size_t total = put_len_field(out, 1, sub, slen);
    assert(total <= cap);
    if (out_len) *out_len = (uint32_t)total;
    return total;
}

static void decode_property_vector(uint32_t prop_id, const char *value_hex, cm_pb_subordinate_msg_t *outMsg) {
    uint8_t val[512];
    size_t vlen = hex2bytes(value_hex, val, sizeof(val));
    uint8_t pkt[1200];
    uint32_t plen = 0;
    build_property_packet(pkt, sizeof(pkt), prop_id, val, vlen, CM_PB_SUB_PROPERTY_CHANGED_EVENT, &plen);
    vec_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    assert(cm_pb_decode_subordinate_messages(pkt, plen, on_msg, &ctx));
    assert(ctx.count == 1);
    assert(ctx.last.kind == CM_PB_SUB_PROPERTY_CHANGED_EVENT);
    assert(ctx.last.has_property);
    assert((uint32_t)ctx.last.property.id == prop_id);
    if (outMsg) *outMsg = ctx.last;
}

// Unwrap ControllerMessages -> ControllerMessage -> field6 write_property_request -> Property -> value bytes.
static int extract_write_property(const cm_pb_buf_t *buf, uint64_t expected_msg_id,
                                  uint32_t expected_prop_id,
                                  const uint8_t **val_ptr, size_t *val_len) {
    const uint8_t *p = buf->data;
    const uint8_t *end = buf->data + buf->len;
    uint64_t msg_id = 0;
    int found_write = 0;
    while (p < end) {
        uint64_t tag = 0; int shift = 0;
        while (p < end) {
            uint8_t b = *p++;
            tag |= (uint64_t)(b & 0x7F) << shift;
            if (!(b & 0x80)) break;
            shift += 7;
        }
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        if (wt != 2) return 0;
        uint64_t n = 0; shift = 0;
        while (p < end) {
            uint8_t b = *p++;
            n |= (uint64_t)(b & 0x7F) << shift;
            if (!(b & 0x80)) break;
            shift += 7;
        }
        if (n > (uint64_t)(end - p)) return 0;
        if (f == 1) {
            const uint8_t *cm = p;
            const uint8_t *cmEnd = p + n;
            while (cm < cmEnd) {
                uint64_t ctag = 0; shift = 0;
                while (cm < cmEnd) {
                    uint8_t b = *cm++;
                    ctag |= (uint64_t)(b & 0x7F) << shift;
                    if (!(b & 0x80)) break;
                    shift += 7;
                }
                uint32_t cf = (uint32_t)(ctag >> 3), cwt = (uint32_t)(ctag & 7);
                if (cwt == 0) {
                    uint64_t v = 0; shift = 0;
                    while (cm < cmEnd) {
                        uint8_t b = *cm++;
                        v |= (uint64_t)(b & 0x7F) << shift;
                        if (!(b & 0x80)) break;
                        shift += 7;
                    }
                    if (cf == 1) msg_id = v;
                } else if (cwt == 2) {
                    uint64_t ln = 0; shift = 0;
                    while (cm < cmEnd) {
                        uint8_t b = *cm++;
                        ln |= (uint64_t)(b & 0x7F) << shift;
                        if (!(b & 0x80)) break;
                        shift += 7;
                    }
                    if (ln > (uint64_t)(cmEnd - cm)) return 0;
                    if (cf == 6) {
                        found_write = 1;
                        const uint8_t *req = cm;
                        const uint8_t *reqEnd = cm + ln;
                        // WritePropertyRequest.property = field 1 (len)
                        while (req < reqEnd) {
                            uint64_t rtag = 0; shift = 0;
                            while (req < reqEnd) {
                                uint8_t b = *req++;
                                rtag |= (uint64_t)(b & 0x7F) << shift;
                                if (!(b & 0x80)) break;
                                shift += 7;
                            }
                            uint32_t rf = (uint32_t)(rtag >> 3), rwt = (uint32_t)(rtag & 7);
                            if (rwt != 2) return 0;
                            uint64_t rn = 0; shift = 0;
                            while (req < reqEnd) {
                                uint8_t b = *req++;
                                rn |= (uint64_t)(b & 0x7F) << shift;
                                if (!(b & 0x80)) break;
                                shift += 7;
                            }
                            if (rn > (uint64_t)(reqEnd - req)) return 0;
                            if (rf == 1) {
                                const uint8_t *pp = req;
                                const uint8_t *ppEnd = req + rn;
                                uint64_t prop_id = 0;
                                int have_id = 0;
                                const uint8_t *vptr = NULL;
                                size_t vlen = 0;
                                while (pp < ppEnd) {
                                    uint64_t ptag = 0; shift = 0;
                                    while (pp < ppEnd) {
                                        uint8_t b = *pp++;
                                        ptag |= (uint64_t)(b & 0x7F) << shift;
                                        if (!(b & 0x80)) break;
                                        shift += 7;
                                    }
                                    uint32_t pf = (uint32_t)(ptag >> 3), pwt = (uint32_t)(ptag & 7);
                                    if (pwt == 0) {
                                        uint64_t v = 0; shift = 0;
                                        while (pp < ppEnd) {
                                            uint8_t b = *pp++;
                                            v |= (uint64_t)(b & 0x7F) << shift;
                                            if (!(b & 0x80)) break;
                                            shift += 7;
                                        }
                                        if (pf == 1) { prop_id = v; have_id = 1; }
                                    } else if (pwt == 2) {
                                        uint64_t ln2 = 0; shift = 0;
                                        while (pp < ppEnd) {
                                            uint8_t b = *pp++;
                                            ln2 |= (uint64_t)(b & 0x7F) << shift;
                                            if (!(b & 0x80)) break;
                                            shift += 7;
                                        }
                                        if (ln2 > (uint64_t)(ppEnd - pp)) return 0;
                                        if (have_id && pf == prop_id) {
                                            vptr = pp;
                                            vlen = (size_t)ln2;
                                        }
                                        pp += ln2;
                                    } else {
                                        return 0;
                                    }
                                }
                                if (!have_id || prop_id != expected_prop_id || !vptr) return 0;
                                *val_ptr = vptr;
                                *val_len = vlen;
                                return (msg_id == expected_msg_id && found_write) ? 1 : 0;
                            }
                            req += rn;
                        }
                        return 0;
                    }
                    cm += ln;
                } else if (cwt == 1) {
                    cm += 8;
                } else if (cwt == 5) {
                    cm += 4;
                } else {
                    return 0;
                }
            }
            found_write = 0;
        }
        p += n;
    }
    return 0;
}

static void expect_write_vector(const cm_pb_buf_t *buf, uint64_t msg_id, uint32_t prop_id, const char *expected_hex) {
    uint8_t exp[256];
    size_t exp_len = hex2bytes(expected_hex, exp, sizeof(exp));
    const uint8_t *vp = NULL;
    size_t vlen = 0;
    assert(extract_write_property(buf, msg_id, prop_id, &vp, &vlen));
    if (vlen != exp_len || (vlen > 0 && memcmp(vp, exp, vlen) != 0)) {
        fprintf(stderr, "vector mismatch prop=%u got=", prop_id);
        for (size_t i = 0; i < vlen; i++) fprintf(stderr, "%02x", vp[i]);
        fprintf(stderr, " expected=%s\n", expected_hex);
        assert(0);
    }
}

static void test_decode_extended_vectors(void) {
    cm_pb_subordinate_msg_t m;

    // 19 RECORDING_FORMAT: 3840, 2160, color_space 1, open gate false
    decode_property_vector(CM_PB_PROP_RECORDING_FORMAT, "08801e10f0101801", &m);
    assert(m.property.width == 3840);
    assert(m.property.height == 2160);
    assert(m.property.color_space == 1);
    assert(m.property.is_open_gate == false);

    // 24 AUDIO_SOURCE: "Default", 2 channels
    decode_property_vector(CM_PB_PROP_AUDIO_SOURCE, "0a0744656661756c741002", &m);
    assert(strcmp(m.property.audio_source_name, "Default") == 0);
    assert(m.property.audio_num_channels == 2);

    // 17 CAM_FOCUS_MARKERS: 0.5, 2
    decode_property_vector(CM_PB_PROP_CAM_FOCUS_MARKERS, "0d0000003f2802", &m);
    assert(fabsf(m.property.focus_marker_pos - 0.5f) < 1e-6f);
    assert(m.property.focus_marker_state == 2);

    // 20 STATE: 2
    decode_property_vector(CM_PB_PROP_STATE, "0802", &m);
    assert(m.property.camera_state_code == 2);

    // 37 CAM_ZOOM_TRANSITION: 1.0f
    decode_property_vector(CM_PB_PROP_CAM_ZOOM_TRANSITION, "0d0000803f", &m);
    assert(fabsf(m.property.zoom_transition - 1.0f) < 1e-6f);

    // 38 AVAILABLE_AUTO_EXPOSURE_PREFERENCES: [3]
    decode_property_vector(CM_PB_PROP_AVAILABLE_AUTO_EXPOSURE_PREFERENCES, "0a0103", &m);
    assert(m.property.auto_exposure_preference_count == 1);
    assert(m.property.auto_exposure_preferences[0] == 3);

    // 39 CAM_AUTO_EXPOSURE_PREFERENCE: 3
    decode_property_vector(CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE, "0803", &m);
    assert(m.property.auto_exposure_preference == 3);

    // 31 CAM_APERTURE_VALUES: lens "Lens25mm", [1.79]
    decode_property_vector(CM_PB_PROP_CAM_APERTURE_VALUES, "0a084c656e7332356d6d1204b81ee53f", &m);
    assert(strcmp(m.property.aperture_lens_name, "Lens25mm") == 0);
    assert(m.property.aperture_value_count == 1);
    assert(fabsf(m.property.aperture_values[0] - 1.79f) < 1e-4f);

    // 32 CAM_STABILIZATION_VALUES: lens "Lens25mm", [1,2]
    decode_property_vector(CM_PB_PROP_CAM_STABILIZATION_VALUES, "0a084c656e7332356d6d12020102", &m);
    assert(strcmp(m.property.stabilization_lens_name, "Lens25mm") == 0);
    assert(m.property.stabilization_value_count == 2);
    assert(m.property.stabilization_values[0] == 1);
    assert(m.property.stabilization_values[1] == 2);

    // 40 CAM_LIGHT: 1832 -> enabled=false, value=50
    decode_property_vector(CM_PB_PROP_CAM_LIGHT, "1832", &m);
    assert(m.property.light_enabled == false);
    assert(m.property.light_value == 50);

    // 16 CAM_STABILIZATION: 0801 -> level=1
    decode_property_vector(CM_PB_PROP_CAM_STABILIZATION, "0801", &m);
    assert(m.property.stabilization_level == 1);

    // 33 CAM_APERTURE: 1.79f
    decode_property_vector(CM_PB_PROP_CAM_APERTURE, "0db81ee53f", &m);
    assert(fabsf(m.property.aperture - 1.79f) < 1e-4f);

    // 27 CAM_SENSIBILITY_RANGE: 50..3200
    decode_property_vector(CM_PB_PROP_CAM_SENSIBILITY_RANGE, "0a084c656e7332356d6d1032188019", &m);
    assert(m.property.iso_min == 50);
    assert(m.property.iso_max == 3200);

    // 25 CAM_WHITE_BALANCE_RANGE: 2500..10000
    decode_property_vector(CM_PB_PROP_CAM_WHITE_BALANCE_RANGE, "0a084c656e7332356d6d10c41318904e", &m);
    assert(m.property.wb_min == 2500);
    assert(m.property.wb_max == 10000);

    // 26 CAM_TINT_RANGE: -50..50 (negative varint)
    decode_property_vector(CM_PB_PROP_CAM_TINT_RANGE, "0a084c656e7332356d6d10ceffffffffffffffff011832", &m);
    assert(m.property.tint_min == -50);
    assert(m.property.tint_max == 50);

    // 30 CAM_EXPOSURE_COMP_RANGE: -4..4
    decode_property_vector(CM_PB_PROP_CAM_EXPOSURE_COMP_RANGE, "0a084c656e7332356d6d15000080c01d00008040", &m);
    assert(fabsf(m.property.ev_min + 4.0f) < 1e-6f);
    assert(fabsf(m.property.ev_max - 4.0f) < 1e-6f);

    // 34 CAM_FOCUS_RANGE: max_focus=10 (only f3)
    decode_property_vector(CM_PB_PROP_CAM_FOCUS_RANGE, "1d00002041", &m);
    assert(fabsf(m.property.focus_max - 10.0f) < 1e-6f);

    // 35/36/43/44 empty value must decode without crash and has_value=true.
    for (uint32_t pid = 35; pid <= 44; pid++) {
        if (pid != 35 && pid != 36 && pid != 43 && pid != 44) continue;
        uint8_t pkt[512];
        uint32_t plen = 0;
        build_property_packet(pkt, sizeof(pkt), pid, NULL, 0, CM_PB_SUB_READ_PROPERTY_RESPONSE, &plen);
        vec_ctx_t ctx;
        memset(&ctx, 0, sizeof(ctx));
        assert(cm_pb_decode_subordinate_messages(pkt, plen, on_msg, &ctx));
        assert(ctx.count == 1);
        assert(ctx.last.has_property);
        assert((uint32_t)ctx.last.property.id == pid);
    }

    // Unknown property id 60 with arbitrary bytes: decode safely, skip fields.
    uint8_t unknown_val[8];
    size_t uvlen = hex2bytes("0a04deadbeef", unknown_val, sizeof(unknown_val));
    uint8_t pkt[512];
    uint32_t plen = 0;
    build_property_packet(pkt, sizeof(pkt), 60, unknown_val, uvlen, CM_PB_SUB_PROPERTY_CHANGED_EVENT, &plen);
    vec_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    assert(cm_pb_decode_subordinate_messages(pkt, plen, on_msg, &ctx));
    assert(ctx.count == 1 && (uint32_t)ctx.last.property.id == 60);

    printf("[PASS] test_decode_extended_vectors\n");
}

static void test_encode_write_vectors(void) {
    cm_pb_buf_t b;
    cm_pb_buf_init(&b);

    // ISO
    assert(cm_pb_encode_write_iso(&b, 10, true, 0));
    expect_write_vector(&b, 10, CM_PB_PROP_CAM_SENSIBILITY, "0801");
    assert(cm_pb_encode_write_iso(&b, 10, false, 400));
    expect_write_vector(&b, 10, CM_PB_PROP_CAM_SENSIBILITY, "0802109003");
    assert(cm_pb_encode_write_iso(&b, 10, false, 50));
    expect_write_vector(&b, 10, CM_PB_PROP_CAM_SENSIBILITY, "08021032");
    assert(cm_pb_encode_write_iso(&b, 10, false, 3200));
    expect_write_vector(&b, 10, CM_PB_PROP_CAM_SENSIBILITY, "0802108019");

    // Shutter speed / angle (contract P1-7 + probe property 7 raw)
    assert(cm_pb_encode_write_shutter_speed(&b, 11, false, 50));
    expect_write_vector(&b, 11, CM_PB_PROP_CAM_SHUTTER, "0802120408011032");
    assert(cm_pb_encode_write_shutter_speed(&b, 11, true, 0));
    expect_write_vector(&b, 11, CM_PB_PROP_CAM_SHUTTER, "0801");
    assert(cm_pb_encode_write_shutter_angle(&b, 12, false, 180.0f));
    expect_write_vector(&b, 12, CM_PB_PROP_CAM_SHUTTER, "08021d00003443");
    assert(cm_pb_encode_write_shutter_angle(&b, 12, true, 0.0f));
    expect_write_vector(&b, 12, CM_PB_PROP_CAM_SHUTTER, "0801");

    // WB / Tint
    assert(cm_pb_encode_write_white_balance(&b, 13, false, 5600));
    expect_write_vector(&b, 13, CM_PB_PROP_CAM_WHITE_BALANCE, "080210e02b");
    assert(cm_pb_encode_write_white_balance(&b, 13, true, 5600));
    expect_write_vector(&b, 13, CM_PB_PROP_CAM_WHITE_BALANCE, "0801");
    assert(cm_pb_encode_write_tint(&b, 14, false, -12));
    expect_write_vector(&b, 14, CM_PB_PROP_CAM_TINT, "080210f4ffffffffffffffff01");
    assert(cm_pb_encode_write_tint(&b, 14, true, 0));
    expect_write_vector(&b, 14, CM_PB_PROP_CAM_TINT, "0801");

    // EV / Focus / Zoom / Framerate / POI
    assert(cm_pb_encode_write_exposure_comp(&b, 15, 0.0f));
    expect_write_vector(&b, 15, CM_PB_PROP_CAM_EXPOSURE_COMP, "08011500000000");
    assert(cm_pb_encode_write_focus(&b, 16, false, 0.5f, false));
    expect_write_vector(&b, 16, CM_PB_PROP_CAM_FOCUS, "150000003f");
    assert(cm_pb_encode_write_zoom(&b, 17, 1.0f));
    expect_write_vector(&b, 17, CM_PB_PROP_CAM_ZOOM, "0d0000803f");
    assert(cm_pb_encode_write_framerate(&b, 18, 24, 1));
    expect_write_vector(&b, 18, CM_PB_PROP_CAM_FRAMERATE, "0a0408181001");
    assert(cm_pb_encode_write_poi(&b, 19, CM_PB_POI_SINGLE_SHOT_AE_AF, 0.5f, 0.5f));
    expect_write_vector(&b, 19, CM_PB_PROP_CAM_POINT_OF_INTEREST, "0803120a0d0000003f150000003f");

    // P2-4 extended writers
    assert(cm_pb_encode_write_stabilization(&b, 20, 1));
    expect_write_vector(&b, 20, CM_PB_PROP_CAM_STABILIZATION, "0801");
    assert(cm_pb_encode_write_stabilization(&b, 20, 2));
    expect_write_vector(&b, 20, CM_PB_PROP_CAM_STABILIZATION, "0802");
    assert(cm_pb_encode_write_light(&b, 21, true, 50));
    expect_write_vector(&b, 21, CM_PB_PROP_CAM_LIGHT, "08011832");
    assert(cm_pb_encode_write_light(&b, 21, false, 50));
    expect_write_vector(&b, 21, CM_PB_PROP_CAM_LIGHT, "1832");
    assert(cm_pb_encode_write_aperture(&b, 22, 1.79f));
    expect_write_vector(&b, 22, CM_PB_PROP_CAM_APERTURE, "0db81ee53f");
    assert(cm_pb_encode_write_auto_exposure_preference(&b, 23, 3));
    expect_write_vector(&b, 23, CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE, "0803");

    // Encoder does NOT clamp: out-of-range ISO encodes as passed (contract P1-14).
    assert(cm_pb_encode_write_iso(&b, 24, false, 99999));
    expect_write_vector(&b, 24, CM_PB_PROP_CAM_SENSIBILITY, "0802109f8d06");

    cm_pb_buf_free(&b);
    printf("[PASS] test_encode_write_vectors\n");
}

static void test_pure_helpers(void) {
    assert(CMClampIso(400, 50, 3200) == 400);
    assert(CMClampIso(10, 50, 3200) == 50);
    assert(CMClampIso(9999, 50, 3200) == 3200);
    assert(CMClampIso(50, 50, 3200) == 50);
    assert(CMClampIso(3200, 50, 3200) == 3200);
    assert(CMClampIso(400, 0, 0) == 400);       // range not ready -> unchanged
    assert(CMClampIso(400, 3200, 50) == 400);   // invalid range -> unchanged

    assert(strcmp(cm_pb_video_codec_display_name(CM_PB_CODEC_H264), "H.264") == 0);
    assert(strcmp(cm_pb_video_codec_display_name(CM_PB_CODEC_H265_MAIN), "HEVC") == 0);
    assert(strcmp(cm_pb_video_codec_display_name(CM_PB_CODEC_H265_MAIN_10), "HEVC 10bit") == 0);
    assert(strcmp(cm_pb_video_codec_display_name(CM_PB_CODEC_H265_MAIN_422_10), "HEVC 422 10bit") == 0);
    assert(strcmp(cm_pb_video_codec_display_name(CM_PB_CODEC_UNSPECIFIED), "--") == 0);
    assert(strcmp(cm_pb_video_codec_display_name((cm_pb_video_codec_t)99), "--") == 0);
    printf("[PASS] test_pure_helpers\n");
}

int main(void) {
    test_decode_extended_vectors();
    test_encode_write_vectors();
    test_pure_helpers();
    printf("=== ALL PROTOBUF VECTOR TESTS PASSED ===\n");
    return 0;
}
