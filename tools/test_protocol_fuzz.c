/*
 * test_protocol_fuzz.c - Regression & Fuzz test suite for CineMonitor Protocol C99 Codec
 *
 * Build & run on macOS with ASan + UBSan:
 *   clang -std=c99 -Wall -Wextra -Werror -fsanitize=address,undefined -g \
 *     -I CineMonitor/Protocol tools/test_protocol_fuzz.c CineMonitor/Protocol/CMProtobufCodec.c \
 *     -o /tmp/test_protocol_fuzz && /tmp/test_protocol_fuzz
 */

#include "CMProtobufCodec.h"
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    int count;
    cm_pb_subordinate_msg_t last;
} test_ctx_t;

static void on_msg(const cm_pb_subordinate_msg_t *msg, void *userdata) {
    test_ctx_t *ctx = (test_ctx_t *)userdata;
    ctx->count++;
    ctx->last = *msg;
}

static void test_encoders_valid(void) {
    cm_pb_buf_t b;
    cm_pb_buf_init(&b);

    assert(cm_pb_encode_hello_request(&b, 1, "iPad Pro 10.5") && b.len > 10);
    assert(cm_pb_encode_heartbeat_request(&b, 2) && b.len > 0);
    assert(cm_pb_encode_heartbeat_response(&b, 3, 99) && b.len > 0);
    assert(cm_pb_encode_disconnect_event(&b, 4) && b.len > 0);
    assert(cm_pb_encode_read_property(&b, 5, CM_PB_PROP_BATTERY) && b.len > 0);
    assert(cm_pb_encode_start_preview(&b, 6, CM_PB_CODEC_H265_MAIN, 30, 1, 2) && b.len > 0);
    assert(cm_pb_encode_stop_preview(&b, 7) && b.len > 0);
    assert(cm_pb_encode_start_recording(&b, 8, false) && b.len > 0);
    assert(cm_pb_encode_stop_recording(&b, 9) && b.len > 0);
    assert(cm_pb_encode_write_iso(&b, 10, false, 800) && b.len > 0);
    assert(cm_pb_encode_write_shutter_speed(&b, 11, false, 48) && b.len > 0);
    assert(cm_pb_encode_write_shutter_angle(&b, 12, false, 180.0f) && b.len > 0);
    assert(cm_pb_encode_write_white_balance(&b, 13, false, 5600) && b.len > 0);
    assert(cm_pb_encode_write_tint(&b, 14, false, -12) && b.len > 0);
    assert(cm_pb_encode_write_focus(&b, 15, false, 0.5f, false) && b.len > 0);
    assert(cm_pb_encode_write_zoom(&b, 16, 2.0f) && b.len > 0);
    assert(cm_pb_encode_write_active_cam(&b, 17, "Lens24mm", false) && b.len > 0);
    assert(cm_pb_encode_write_framerate(&b, 18, 24, 1) && b.len > 0);
    assert(cm_pb_encode_write_poi(&b, 19, CM_PB_POI_SINGLE_SHOT_AE_AF, 0.5f, 0.5f) && b.len > 0);
    assert(cm_pb_encode_webrtc_sdp_response(&b, 20, 42, "v=0\r\n", 5) && b.len > 5);

    cm_pb_buf_free(&b);
    printf("[PASS] test_encoders_valid\n");
}

static void test_decode_hello_and_properties(void) {
    // Hand-crafted SubordinateMessages containing HelloResponse with packed codecs [3, 2, 4]
    const uint8_t hello_pkt[] = {
        0x0A, 0x0B,       // SubordinateMessages.messages (len 11)
        0x08, 0x41,       // message_id = 65
        0x1A, 0x07,       // hello_response (field 3, len 7)
        0x12, 0x03, 0x03, 0x02, 0x04, // packed encoding_video_codecs = [H265_MAIN_10, H265_MAIN, H265_MAIN_422_10]
        0x10, 0x01        // unpacked encoding_video_codecs = H264
    };
    test_ctx_t ctx;
    memset(&ctx, 0, sizeof(ctx));
    assert(cm_pb_decode_subordinate_messages(hello_pkt, sizeof(hello_pkt), on_msg, &ctx));
    assert(ctx.count == 1);
    assert(ctx.last.kind == CM_PB_SUB_HELLO_RESPONSE);
    assert(ctx.last.message_id == 65);
    assert(ctx.last.codec_count == 4);
    assert(ctx.last.codecs[0] == CM_PB_CODEC_H265_MAIN_10);
    assert(ctx.last.codecs[1] == CM_PB_CODEC_H265_MAIN);
    assert(ctx.last.codecs[2] == CM_PB_CODEC_H265_MAIN_422_10);
    assert(ctx.last.codecs[3] == CM_PB_CODEC_H264);

    // WritePropertyResponse with status = WRITE_PROPERTY_STATUS_ERROR_READ_ONLY (3)
    const uint8_t write_err_pkt[] = {
        0x0A, 0x06,
        0x08, 0x09,
        0x3A, 0x02, // field 7 (write_property_response), len 2
        0x08, 0x03  // status = 3
    };
    memset(&ctx, 0, sizeof(ctx));
    assert(cm_pb_decode_subordinate_messages(write_err_pkt, sizeof(write_err_pkt), on_msg, &ctx));
    assert(ctx.count == 1);
    assert(ctx.last.kind == CM_PB_SUB_WRITE_PROPERTY_RESPONSE);
    assert(ctx.last.status_code == 3);
    assert(!ctx.last.has_property);

    printf("[PASS] test_decode_hello_and_properties\n");
}

static void test_adversarial_and_malformed(void) {
    test_ctx_t ctx;

    // 1. Null / empty inputs
    assert(!cm_pb_decode_subordinate_messages(NULL, 0, on_msg, &ctx));
    const uint8_t one = 0x00;
    assert(!cm_pb_decode_subordinate_messages(&one, 0, on_msg, &ctx));
    assert(!cm_pb_decode_subordinate_messages(&one, 1, NULL, &ctx));

    // 2. Overlong varint (>10 bytes, all MSB set)
    uint8_t overlong_varint[16];
    memset(overlong_varint, 0xFF, sizeof(overlong_varint));
    assert(!cm_pb_decode_subordinate_messages(overlong_varint, sizeof(overlong_varint), on_msg, &ctx));

    // 3. 10th byte overflow (>1 in 64-bit varint)
    const uint8_t overflow_u64[] = {0x08, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x80, 0x02};
    assert(!cm_pb_decode_subordinate_messages(overflow_u64, sizeof(overflow_u64), on_msg, &ctx));

    // 4. Huge length prefix (0xFFFFFFFFFFFFFF7F)
    const uint8_t huge_len[] = {0x0A, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0x7F, 0x00};
    assert(!cm_pb_decode_subordinate_messages(huge_len, sizeof(huge_len), on_msg, &ctx));

    // 5. Invalid wire types (3, 4, 6, 7)
    const uint8_t bad_wt3[] = {0x0B, 0x01};
    const uint8_t bad_wt4[] = {0x0C, 0x01};
    const uint8_t bad_wt6[] = {0x0E, 0x01};
    const uint8_t bad_wt7[] = {0x0F, 0x01};
    assert(!cm_pb_decode_subordinate_messages(bad_wt3, sizeof(bad_wt3), on_msg, &ctx));
    assert(!cm_pb_decode_subordinate_messages(bad_wt4, sizeof(bad_wt4), on_msg, &ctx));
    assert(!cm_pb_decode_subordinate_messages(bad_wt6, sizeof(bad_wt6), on_msg, &ctx));
    assert(!cm_pb_decode_subordinate_messages(bad_wt7, sizeof(bad_wt7), on_msg, &ctx));

    // 6. Truncated fixed32 / fixed64 inside Property
    const uint8_t trunc_f32[] = {0x0A, 0x08, 0x42, 0x06, 0x0A, 0x04, 0x1A, 0x02, 0x0D, 0xAA};
    memset(&ctx, 0, sizeof(ctx));
    cm_pb_decode_subordinate_messages(trunc_f32, sizeof(trunc_f32), on_msg, &ctx);

    // 7. Oversized string field (> 64 bytes) -> must safely truncate and null-terminate
    uint8_t long_str[160];
    long_str[0] = 0x0A; long_str[1] = 150;
    long_str[2] = 0x42; long_str[3] = 148; // property_changed_event
    long_str[4] = 0x0A; long_str[5] = 146; // property
    long_str[6] = 0x08; long_str[7] = CM_PB_PROP_LUT;
    long_str[8] = (uint8_t)((CM_PB_PROP_LUT << 3) | 2); // tag requires 2 bytes since 42*8=336
    // Build properly with tag varint for field 42: (42<<3)|2 = 338 = 0xD2 0x02
    size_t pos = 0;
    long_str[pos++] = 0x0A; long_str[pos++] = 140;
    long_str[pos++] = 0x42; long_str[pos++] = 138;
    long_str[pos++] = 0x0A; long_str[pos++] = 136;
    long_str[pos++] = 0x08; long_str[pos++] = 42;
    long_str[pos++] = 0xD2; long_str[pos++] = 0x02; long_str[pos++] = 128; // len 128 (2-byte varint!)
    // Actually use 120 bytes (< 128) for 1-byte varint clarity
    pos = 0;
    long_str[pos++] = 0x0A; long_str[pos++] = 114;
    long_str[pos++] = 0x42; long_str[pos++] = 112;
    long_str[pos++] = 0x0A; long_str[pos++] = 110;
    long_str[pos++] = 0x08; long_str[pos++] = 42;
    long_str[pos++] = 0xD2; long_str[pos++] = 0x02; long_str[pos++] = 105;
    long_str[pos++] = 0x0A; long_str[pos++] = 103;
    memset(long_str + pos, 'A', 103);
    pos += 103;
    memset(&ctx, 0, sizeof(ctx));
    assert(cm_pb_decode_subordinate_messages(long_str, pos, on_msg, &ctx));
    assert(ctx.count == 1 && ctx.last.has_property);
    assert(strlen(ctx.last.property.selected_lut) == 63);

    // 8. Deterministic pseudo-random fuzzing (50,000 iterations, sizes 1..256)
    uint32_t rng = 0xC1AE1033u;
    uint8_t fuzz[256];
    for (int iter = 0; iter < 50000; iter++) {
        rng = rng * 1664525u + 1013904223u;
        size_t n = (rng % sizeof(fuzz)) + 1;
        for (size_t i = 0; i < n; i++) {
            rng = rng * 1664525u + 1013904223u;
            fuzz[i] = (uint8_t)(rng >> 24);
        }
        memset(&ctx, 0, sizeof(ctx));
        (void)cm_pb_decode_subordinate_messages(fuzz, n, on_msg, &ctx);
    }

    printf("[PASS] test_adversarial_and_malformed (50,000 fuzz iterations)\n");
}

int main(void) {
    test_encoders_valid();
    test_decode_hello_and_properties();
    test_adversarial_and_malformed();
    printf("=== ALL PROTOCOL FUZZ & REGRESSION TESTS PASSED ===\n");
    return 0;
}
