//
//  CMProtobufCodec.c
//  CineMonitor - Protocol Layer
//
//  Pure C99 Protobuf v3 wire-format encoder & decoder for
//  Blackmagic Camera Remote Protocol v5.0.
//

#include "CMProtobufCodec.h"
#include <stdlib.h>
#include <string.h>

// Wire types
#define WT_VARINT 0
#define WT_64BIT  1
#define WT_LEN    2
#define WT_32BIT  5

// ---------------------------------------------------------------------------
// Buffer primitives
// ---------------------------------------------------------------------------

void cm_pb_buf_init(cm_pb_buf_t *b) {
    b->data = NULL;
    b->len = 0;
    b->cap = 0;
    b->oom = false;
}

void cm_pb_buf_free(cm_pb_buf_t *b) {
    free(b->data);
    b->data = NULL;
    b->len = 0;
    b->cap = 0;
    b->oom = false;
}

static bool buf_reserve(cm_pb_buf_t *b, size_t extra) {
    if (b->oom) return false;
    if (b->len + extra <= b->cap) return true;
    size_t new_cap = (b->cap == 0) ? 256 : b->cap * 2;
    while (new_cap < b->len + extra) new_cap *= 2;
    uint8_t *p = (uint8_t *)realloc(b->data, new_cap);
    if (!p) {
        b->oom = true;
        return false;
    }
    b->data = p;
    b->cap = new_cap;
    return true;
}

static void pb_write_bytes(cm_pb_buf_t *b, const void *src, size_t n) {
    if (n == 0) return;
    if (!buf_reserve(b, n)) return;
    memcpy(b->data + b->len, src, n);
    b->len += n;
}

static void pb_write_varint(cm_pb_buf_t *b, uint64_t v) {
    uint8_t tmp[10];
    size_t i = 0;
    while (v >= 0x80) {
        tmp[i++] = (uint8_t)((v & 0x7F) | 0x80);
        v >>= 7;
    }
    tmp[i++] = (uint8_t)v;
    pb_write_bytes(b, tmp, i);
}

static void pb_write_tag(cm_pb_buf_t *b, uint32_t field, uint32_t wt) {
    pb_write_varint(b, ((uint64_t)field << 3) | (wt & 7));
}

static void pb_write_uint64(cm_pb_buf_t *b, uint32_t field, uint64_t v) {
    pb_write_tag(b, field, WT_VARINT);
    pb_write_varint(b, v);
}

static void pb_write_int32(cm_pb_buf_t *b, uint32_t field, int32_t v) {
    pb_write_tag(b, field, WT_VARINT);
    pb_write_varint(b, (uint64_t)(int64_t)v);
}

static void pb_write_float(cm_pb_buf_t *b, uint32_t field, float f) {
    uint32_t bits = 0;
    memcpy(&bits, &f, sizeof(bits));
    uint8_t le[4] = {
        (uint8_t)(bits & 0xFF),
        (uint8_t)((bits >> 8) & 0xFF),
        (uint8_t)((bits >> 16) & 0xFF),
        (uint8_t)((bits >> 24) & 0xFF)
    };
    pb_write_tag(b, field, WT_32BIT);
    pb_write_bytes(b, le, 4);
}

static void pb_write_len_bytes(cm_pb_buf_t *b, uint32_t field, const void *src, size_t n) {
    pb_write_tag(b, field, WT_LEN);
    pb_write_varint(b, (uint64_t)n);
    pb_write_bytes(b, src, n);
}

static void pb_write_str(cm_pb_buf_t *b, uint32_t field, const char *s) {
    if (!s) return;
    size_t n = strlen(s);
    if (n == 0) return;
    pb_write_len_bytes(b, field, s, n);
}

static void pb_write_rational(cm_pb_buf_t *b, uint32_t field, uint32_t num, uint32_t den) {
    cm_pb_buf_t sub;
    cm_pb_buf_init(&sub);
    if (num) pb_write_uint64(&sub, 1, num);
    if (den) pb_write_uint64(&sub, 2, den);
    pb_write_len_bytes(b, field, sub.data, sub.len);
    cm_pb_buf_free(&sub);
}

// Wrap a single ControllerMessage into ControllerMessages { repeated ControllerMessage messages = 1 }
static bool wrap_controller_msg(cm_pb_buf_t *out, uint64_t msg_id,
                                bool has_sub_id, uint64_t sub_id,
                                uint32_t oneof_field, const uint8_t *body, size_t body_len) {
    cm_pb_buf_t cm;
    cm_pb_buf_init(&cm);
    if (msg_id) pb_write_uint64(&cm, 1, msg_id);
    if (has_sub_id) pb_write_uint64(&cm, 2, sub_id);
    pb_write_len_bytes(&cm, oneof_field, body, body_len);

    out->len = 0;
    pb_write_len_bytes(out, 1, cm.data, cm.len);
    bool ok = !cm.oom && !out->oom;
    cm_pb_buf_free(&cm);
    return ok;
}

static bool wrap_write_property(cm_pb_buf_t *out, uint64_t msg_id,
                                cm_pb_property_id_t prop_id,
                                const cm_pb_buf_t *val_buf) {
    cm_pb_buf_t prop, req;
    cm_pb_buf_init(&prop);
    cm_pb_buf_init(&req);

    pb_write_uint64(&prop, 1, (uint64_t)prop_id);
    pb_write_len_bytes(&prop, (uint32_t)prop_id, val_buf->data, val_buf->len);

    pb_write_len_bytes(&req, 1, prop.data, prop.len); // property = 1
    // override_confirm = 2 (false by default)

    bool ok = !prop.oom && !req.oom &&
              wrap_controller_msg(out, msg_id, false, 0, 6, req.data, req.len);
    cm_pb_buf_free(&prop);
    cm_pb_buf_free(&req);
    return ok;
}

// ---------------------------------------------------------------------------
// Public Encoders
// ---------------------------------------------------------------------------

bool cm_pb_encode_hello_request(cm_pb_buf_t *out, uint64_t msg_id, const char *device_model) {
    cm_pb_buf_t app, req;
    cm_pb_buf_init(&app);
    cm_pb_buf_init(&req);

    // Interoperability protocol identity expected by Blackmagic Camera app
    pb_write_str(&app, 1, "Blackmagic Camera");
    pb_write_str(&app, 2, "3.5.0");
    pb_write_uint64(&app, 3, 1); // APP_PLATFORM_IOS = 1
    pb_write_str(&app, 4, "10.3.3");
    pb_write_str(&app, 5, (device_model && device_model[0]) ? device_model : "iPad Pro");
    pb_write_str(&app, 6, "en");

    pb_write_len_bytes(&req, 1, app.data, app.len);
    bool ok = !app.oom && !req.oom &&
              wrap_controller_msg(out, msg_id, false, 0, 3, req.data, req.len);
    cm_pb_buf_free(&app);
    cm_pb_buf_free(&req);
    return ok;
}

bool cm_pb_encode_heartbeat_request(cm_pb_buf_t *out, uint64_t msg_id) {
    return wrap_controller_msg(out, msg_id, false, 0, 11, NULL, 0);
}

bool cm_pb_encode_heartbeat_response(cm_pb_buf_t *out, uint64_t msg_id, uint64_t sub_msg_id) {
    return wrap_controller_msg(out, msg_id, true, sub_msg_id, 12, NULL, 0);
}

bool cm_pb_encode_disconnect_event(cm_pb_buf_t *out, uint64_t msg_id) {
    return wrap_controller_msg(out, msg_id, false, 0, 4, NULL, 0);
}

bool cm_pb_encode_read_property(cm_pb_buf_t *out, uint64_t msg_id, cm_pb_property_id_t prop_id) {
    cm_pb_buf_t req;
    cm_pb_buf_init(&req);
    pb_write_uint64(&req, 1, (uint64_t)prop_id);
    bool ok = !req.oom && wrap_controller_msg(out, msg_id, false, 0, 5, req.data, req.len);
    cm_pb_buf_free(&req);
    return ok;
}

bool cm_pb_encode_start_preview(cm_pb_buf_t *out, uint64_t msg_id,
                                cm_pb_video_codec_t codec,
                                uint32_t fps_num, uint32_t fps_den,
                                uint32_t audio_channels) {
    cm_pb_buf_t req;
    cm_pb_buf_init(&req);
    pb_write_uint64(&req, 1, (uint64_t)codec);
    // frame_rate is MANDATORY (omitting crashes Blackmagic Camera app)
    pb_write_rational(&req, 2, fps_num ? fps_num : 30, fps_den ? fps_den : 1);
    if (audio_channels > 0) {
        pb_write_uint64(&req, 3, audio_channels);
    }
    bool ok = !req.oom && wrap_controller_msg(out, msg_id, false, 0, 7, req.data, req.len);
    cm_pb_buf_free(&req);
    return ok;
}

bool cm_pb_encode_stop_preview(cm_pb_buf_t *out, uint64_t msg_id) {
    return wrap_controller_msg(out, msg_id, false, 0, 8, NULL, 0);
}

bool cm_pb_encode_webrtc_sdp_response(cm_pb_buf_t *out, uint64_t msg_id,
                                      uint64_t sub_msg_id, const char *sdp, size_t sdp_len) {
    cm_pb_buf_t resp;
    cm_pb_buf_init(&resp);
    pb_write_len_bytes(&resp, 1, sdp, sdp_len);
    bool ok = !resp.oom && wrap_controller_msg(out, msg_id, true, sub_msg_id, 14, resp.data, resp.len);
    cm_pb_buf_free(&resp);
    return ok;
}

bool cm_pb_encode_start_recording(cm_pb_buf_t *out, uint64_t msg_id, bool dim_screen) {
    cm_pb_buf_t req;
    cm_pb_buf_init(&req);
    if (dim_screen) pb_write_uint64(&req, 1, 1);
    bool ok = !req.oom && wrap_controller_msg(out, msg_id, false, 0, 9, req.data, req.len);
    cm_pb_buf_free(&req);
    return ok;
}

bool cm_pb_encode_stop_recording(cm_pb_buf_t *out, uint64_t msg_id) {
    return wrap_controller_msg(out, msg_id, false, 0, 10, NULL, 0);
}

bool cm_pb_encode_pause_recording(cm_pb_buf_t *out, uint64_t msg_id) {
    return wrap_controller_msg(out, msg_id, false, 0, 19, NULL, 0);
}

bool cm_pb_encode_identify(cm_pb_buf_t *out, uint64_t msg_id) {
    return wrap_controller_msg(out, msg_id, false, 0, 16, NULL, 0);
}

bool cm_pb_encode_write_iso(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, uint32_t iso) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_uint64(&v, 1, is_auto ? CM_PB_METERING_AUTO : CM_PB_METERING_MANUAL);
    if (!is_auto) pb_write_uint64(&v, 2, iso);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_SENSIBILITY, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_shutter_speed(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, uint32_t den) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_uint64(&v, 1, is_auto ? CM_PB_METERING_AUTO : CM_PB_METERING_MANUAL);
    if (!is_auto && den > 0) pb_write_rational(&v, 2, 1, den);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_SHUTTER, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_shutter_angle(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, float angle_deg) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_uint64(&v, 1, is_auto ? CM_PB_METERING_AUTO : CM_PB_METERING_MANUAL);
    if (!is_auto) pb_write_float(&v, 3, angle_deg);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_SHUTTER, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_white_balance(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, uint32_t kelvin) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_uint64(&v, 1, is_auto ? CM_PB_METERING_AUTO : CM_PB_METERING_MANUAL);
    if (!is_auto) pb_write_uint64(&v, 2, kelvin);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_WHITE_BALANCE, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_tint(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, int32_t tint) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_uint64(&v, 1, is_auto ? CM_PB_METERING_AUTO : CM_PB_METERING_MANUAL);
    if (!is_auto) pb_write_int32(&v, 2, tint);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_TINT, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_exposure_comp(cm_pb_buf_t *out, uint64_t msg_id, float stops) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_uint64(&v, 1, CM_PB_METERING_AUTO);
    pb_write_float(&v, 2, stops);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_EXPOSURE_COMP, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_focus(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, float focus_value, bool is_locked) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    if (is_auto) pb_write_uint64(&v, 1, 1);
    if (!is_auto) pb_write_float(&v, 2, focus_value);
    if (is_locked) pb_write_uint64(&v, 4, 1);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_FOCUS, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_zoom(cm_pb_buf_t *out, uint64_t msg_id, float zoom_factor) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_float(&v, 1, zoom_factor);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_ZOOM, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_active_cam(cm_pb_buf_t *out, uint64_t msg_id, const char *camera_id, bool is_auto) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_str(&v, 1, camera_id);
    if (is_auto) pb_write_uint64(&v, 2, 1);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_ACTIVE_CAM, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_framerate(cm_pb_buf_t *out, uint64_t msg_id, uint32_t num, uint32_t den) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_rational(&v, 1, num, den ? den : 1);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_FRAMERATE, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_poi(cm_pb_buf_t *out, uint64_t msg_id, cm_pb_poi_type_t type, float x, float y) {
    cm_pb_buf_t pt, v;
    cm_pb_buf_init(&pt);
    cm_pb_buf_init(&v);
    pb_write_float(&pt, 1, x);
    pb_write_float(&pt, 2, y);
    pb_write_uint64(&v, 1, (uint64_t)type);
    pb_write_len_bytes(&v, 2, pt.data, pt.len);
    bool ok = !pt.oom && !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_POINT_OF_INTEREST, &v);
    cm_pb_buf_free(&pt);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_stabilization(cm_pb_buf_t *out, uint64_t msg_id, int32_t level) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_int32(&v, 1, level);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_STABILIZATION, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_light(cm_pb_buf_t *out, uint64_t msg_id, bool enabled, uint32_t value) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    if (enabled) pb_write_uint64(&v, 1, 1);
    pb_write_uint64(&v, 3, value);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_LIGHT, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_lut(cm_pb_buf_t *out, uint64_t msg_id, const char *lut_name, bool display_lut, bool record_lut) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    if (lut_name && lut_name[0]) pb_write_str(&v, 1, lut_name);
    if (display_lut) pb_write_uint64(&v, 2, 1);
    if (record_lut) pb_write_uint64(&v, 3, 1);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_LUT, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_aperture(cm_pb_buf_t *out, uint64_t msg_id, float aperture) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_float(&v, 1, aperture);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_APERTURE, &v);
    cm_pb_buf_free(&v);
    return ok;
}

bool cm_pb_encode_write_auto_exposure_preference(cm_pb_buf_t *out, uint64_t msg_id, int32_t pref) {
    cm_pb_buf_t v;
    cm_pb_buf_init(&v);
    pb_write_int32(&v, 1, pref);
    bool ok = !v.oom && wrap_write_property(out, msg_id, CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE, &v);
    cm_pb_buf_free(&v);
    return ok;
}

// ---------------------------------------------------------------------------
// Pure helpers
// ---------------------------------------------------------------------------

uint32_t CMClampIso(uint32_t iso, uint32_t min_iso, uint32_t max_iso) {
    if (min_iso == 0 || max_iso < min_iso) return iso;
    if (iso < min_iso) return min_iso;
    if (iso > max_iso) return max_iso;
    return iso;
}

const char *cm_pb_video_codec_display_name(cm_pb_video_codec_t codec) {
    switch (codec) {
        case CM_PB_CODEC_H264: return "H.264";
        case CM_PB_CODEC_H265_MAIN: return "HEVC";
        case CM_PB_CODEC_H265_MAIN_10: return "HEVC 10bit";
        case CM_PB_CODEC_H265_MAIN_422_10: return "HEVC 422 10bit";
        default: return "--";
    }
}

// ---------------------------------------------------------------------------
// Decoder primitives
// ---------------------------------------------------------------------------

typedef struct {
    const uint8_t *p;
    const uint8_t *end;
} pb_reader_t;

static bool rd_varint(pb_reader_t *r, uint64_t *out) {
    uint64_t v = 0;
    int shift = 0;
    int count = 0;
    while (r->p < r->end && count < 10) {
        uint8_t b = *r->p++;
        count++;
        if (count == 10 && b > 1) {
            return false; // Overflow beyond 64-bit unsigned integer
        }
        v |= (uint64_t)(b & 0x7F) << shift;
        if ((b & 0x80) == 0) {
            *out = v;
            return true;
        }
        shift += 7;
    }
    return false;
}

static bool rd_float(pb_reader_t *r, float *out) {
    if ((size_t)(r->end - r->p) < 4) return false;
    uint32_t bits = (uint32_t)r->p[0]
                  | ((uint32_t)r->p[1] << 8)
                  | ((uint32_t)r->p[2] << 16)
                  | ((uint32_t)r->p[3] << 24);
    r->p += 4;
    memcpy(out, &bits, sizeof(*out));
    return true;
}

static bool rd_len(pb_reader_t *r, const uint8_t **ptr, size_t *len) {
    uint64_t n = 0;
    if (!rd_varint(r, &n)) return false;
    if (n > (uint64_t)(r->end - r->p)) return false;
    *ptr = r->p;
    *len = (size_t)n;
    r->p += n;
    return true;
}

static bool rd_skip(pb_reader_t *r, uint32_t wt) {
    uint64_t dummy = 0;
    const uint8_t *p = NULL;
    size_t l = 0;
    switch (wt) {
        case WT_VARINT: return rd_varint(r, &dummy);
        case WT_64BIT:  if ((size_t)(r->end - r->p) < 8) return false; r->p += 8; return true;
        case WT_LEN:    return rd_len(r, &p, &l);
        case WT_32BIT:  if ((size_t)(r->end - r->p) < 4) return false; r->p += 4; return true;
        default: return false;
    }
}

static void copy_str_field(char *dst, size_t dst_cap, const uint8_t *src, size_t len) {
    if (dst_cap == 0) return;
    size_t n = (len < dst_cap - 1) ? len : (dst_cap - 1);
    memcpy(dst, src, n);
    dst[n] = '\0';
}

// Packed float32 (little-endian) decoder; ignores trailing partial bytes.
static void decode_packed_f32(const uint8_t *data, size_t len, float *out, size_t cap, size_t *count) {
    size_t n = len / 4;
    for (size_t i = 0; i < n && *count < cap; i++) {
        const uint8_t *p = data + i * 4;
        uint32_t bits = (uint32_t)p[0] | ((uint32_t)p[1] << 8) |
                        ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
        float f = 0.0f;
        memcpy(&f, &bits, sizeof(f));
        out[(*count)++] = f;
    }
}

// Packed varint int32 decoder; stops on malformed varint.
static void decode_packed_i32(const uint8_t *data, size_t len, int32_t *out, size_t cap, size_t *count) {
    pb_reader_t r = {data, data + len};
    uint64_t v = 0;
    while (r.p < r.end && *count < cap && rd_varint(&r, &v)) {
        out[(*count)++] = (int32_t)v;
    }
}

static void decode_rational(const uint8_t *data, size_t len, cm_pb_rational_t *out) {
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        uint64_t v = 0;
        if (f == 1 && wt == WT_VARINT && rd_varint(&r, &v)) out->num = (uint32_t)v;
        else if (f == 2 && wt == WT_VARINT && rd_varint(&r, &v)) out->den = (uint32_t)v;
        else if (!rd_skip(&r, wt)) break;
    }
}

static void decode_timecode(const uint8_t *data, size_t len, cm_pb_timecode_t *out) {
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        uint64_t v = 0;
        if (f == 1 && wt == WT_VARINT && rd_varint(&r, &v)) out->seconds = (uint32_t)v;
        else if (f == 2 && wt == WT_VARINT && rd_varint(&r, &v)) out->frame_count = (uint32_t)v;
        else if (!rd_skip(&r, wt)) break;
    }
}

static void decode_lens(const uint8_t *data, size_t len, cm_pb_camera_info_t *cam) {
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        uint64_t v = 0;
        float fv = 0.0f;
        if (f == 1 && wt == WT_VARINT && rd_varint(&r, &v)) cam->lens_type = (int32_t)v;
        else if (f == 2 && wt == WT_VARINT && rd_varint(&r, &v)) cam->focal_length_mm = (uint32_t)v;
        else if (f == 3 && wt == WT_32BIT && rd_float(&r, &fv)) cam->optical_zoom_factor = fv;
        else if (f == 4 && wt == WT_32BIT && rd_float(&r, &fv)) cam->max_aperture = fv;
        else if (f == 5 && wt == WT_32BIT && rd_float(&r, &fv)) cam->zoom_min = fv;
        else if (f == 6 && wt == WT_32BIT && rd_float(&r, &fv)) cam->zoom_max = fv;
        else if (f == 10 && wt == WT_VARINT && rd_varint(&r, &v)) cam->is_unavailable = (v != 0);
        else if (!rd_skip(&r, wt)) break;
    }
}

static void decode_camera_info(const uint8_t *data, size_t len, cm_pb_camera_info_t *cam) {
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        const uint8_t *sp = NULL; size_t sl = 0; uint64_t v = 0;
        if (f == 1 && wt == WT_LEN && rd_len(&r, &sp, &sl)) copy_str_field(cam->id, sizeof(cam->id), sp, sl);
        else if (f == 2 && wt == WT_LEN && rd_len(&r, &sp, &sl)) decode_lens(sp, sl, cam);
        else if (f == 13 && wt == WT_VARINT && rd_varint(&r, &v)) cam->is_disabled = (v != 0);
        else if (!rd_skip(&r, wt)) break;
    }
}

static void decode_property(const uint8_t *data, size_t len, cm_pb_property_t *p) {
    memset(p, 0, sizeof(*p));
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        uint64_t v = 0;
        const uint8_t *sp = NULL; size_t sl = 0;
        if (f == 1 && wt == WT_VARINT && rd_varint(&r, &v)) {
            p->id = (cm_pb_property_id_t)v;
            continue;
        }
        if (wt != WT_LEN || !rd_len(&r, &sp, &sl)) {
            if (wt != WT_LEN && !rd_skip(&r, wt)) break;
            continue;
        }
        if (p->id == CM_PB_PROP_UNSPECIFIED) p->id = (cm_pb_property_id_t)f;
        p->has_value = true;

        pb_reader_t sr = {sp, sp + sl};
        uint64_t stag;
        while (sr.p < sr.end && rd_varint(&sr, &stag)) {
            uint32_t sf = (uint32_t)(stag >> 3), swt = (uint32_t)(stag & 7);
            uint64_t sv = 0; float sfv = 0.0f;
            const uint8_t *ssp = NULL; size_t ssl = 0;
            bool handled = true;

            switch (f) {
                case CM_PB_PROP_BATTERY:
                    if (sf == 1 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->battery_percentage = sfv;
                    else handled = false;
                    break;
                case CM_PB_PROP_ACTIVE_STORAGE:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        pb_reader_t dr = {ssp, ssp + ssl}; uint64_t dtag;
                        while (dr.p < dr.end && rd_varint(&dr, &dtag)) {
                            uint32_t df = (uint32_t)(dtag >> 3), dwt = (uint32_t)(dtag & 7);
                            uint64_t dv = 0; const uint8_t *dp = NULL; size_t dl = 0;
                            if (df == 1 && dwt == WT_LEN && rd_len(&dr, &dp, &dl)) copy_str_field(p->storage_name, sizeof(p->storage_name), dp, dl);
                            else if (df == 2 && dwt == WT_VARINT && rd_varint(&dr, &dv)) p->storage_is_internal = (dv != 0);
                            else if (df == 3 && dwt == WT_VARINT && rd_varint(&dr, &dv)) p->storage_total_bytes = dv;
                            else if (df == 4 && dwt == WT_VARINT && rd_varint(&dr, &dv)) p->storage_free_bytes = dv;
                            else if (df == 5 && dwt == WT_VARINT && rd_varint(&dr, &dv)) p->storage_runtime_secs = dv;
                            else if (!rd_skip(&dr, dwt)) break;
                        }
                    } else handled = false;
                    break;
                case CM_PB_PROP_ACTIVE_CAM:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) copy_str_field(p->active_cam_id, sizeof(p->active_cam_id), ssp, ssl);
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->active_cam_is_auto = (sv != 0);
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->active_cam_is_disabled = (sv != 0);
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_FRAMERATE:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) decode_rational(ssp, ssl, &p->playback_fps);
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->off_speed_enabled = (sv != 0);
                    else if (sf == 3 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) decode_rational(ssp, ssl, &p->off_speed_fps);
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_SHUTTER:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->shutter_metering = (cm_pb_metering_mode_t)sv;
                    else if (sf == 2 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) { p->has_shutter_speed = true; decode_rational(ssp, ssl, &p->shutter_speed); }
                    else if (sf == 3 && swt == WT_32BIT && rd_float(&sr, &sfv)) { p->has_shutter_angle = true; p->shutter_angle = sfv; }
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_SENSIBILITY:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->iso_metering = (cm_pb_metering_mode_t)sv;
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->iso = (uint32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_EXPOSURE_COMP:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->ev_metering = (cm_pb_metering_mode_t)sv;
                    else if (sf == 2 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->exposure_comp_stops = sfv;
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->ev_bias_enabled = (sv != 0);
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_WHITE_BALANCE:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->wb_metering = (cm_pb_metering_mode_t)sv;
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->white_balance_kelvin = (uint32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_TINT:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->tint_metering = (cm_pb_metering_mode_t)sv;
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->tint = (int32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_FOCUS:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->focus_is_auto = (sv != 0);
                    else if (sf == 2 && swt == WT_32BIT && rd_float(&sr, &sfv)) { p->has_focus_value = true; p->focus_value = sfv; }
                    else if (sf == 4 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->focus_is_locked = (sv != 0);
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_ZOOM:
                    if (sf == 1 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->zoom_factor = sfv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_ORIENTATION:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->orientation = (int32_t)sv;
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_vertical_video = (sv != 0);
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_FOCUS_MARKERS:
                    if (sf == 1 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->focus_marker_pos = sfv;
                    else if (sf == 5 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->focus_marker_state = (int32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_STATE:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->camera_state_code = (int32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_STABILIZATION:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->stabilization_level = (int32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_RECORDING_STATE:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_recording = (sv != 0);
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_writing_to_storage = (sv != 0);
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->timecode_mode = (int32_t)sv;
                    else if (sf == 4 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) { p->has_system_timecode = true; decode_timecode(ssp, ssl, &p->system_timecode); }
                    else if (sf == 5 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) { p->has_recorded_duration = true; decode_timecode(ssp, ssl, &p->recorded_duration); }
                    else if (sf == 7 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_recording_paused = (sv != 0);
                    else handled = false;
                    break;
                case CM_PB_PROP_RECORDING_FORMAT:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->width = (uint32_t)sv;
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->height = (uint32_t)sv;
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->color_space = (int32_t)sv;
                    else if (sf == 4 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_open_gate = (sv != 0);
                    else handled = false;
                    break;
                case CM_PB_PROP_AVAILABLE_CAMS:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        if (p->camera_count < 8) {
                            decode_camera_info(ssp, ssl, &p->cameras[p->camera_count++]);
                        }
                    } else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) {
                        p->available_cams_auto_supported = (sv != 0);
                    } else handled = false;
                    break;
                case CM_PB_PROP_AUDIO_SOURCE:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) copy_str_field(p->audio_source_name, sizeof(p->audio_source_name), ssp, ssl);
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->audio_num_channels = (uint32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_WHITE_BALANCE_RANGE:
                    if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->wb_min = (uint32_t)sv;
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->wb_max = (uint32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_TINT_RANGE:
                    if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->tint_min = (int32_t)sv;
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->tint_max = (int32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_SENSIBILITY_RANGE:
                    if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->iso_min = (uint32_t)sv;
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->iso_max = (uint32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_FRAME_RATE_RANGE:
                    if (sf == 2 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) decode_rational(ssp, ssl, &p->fps_min);
                    else if (sf == 3 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) decode_rational(ssp, ssl, &p->fps_max);
                    else if (sf == 4 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        if (p->fps_value_count < 16) {
                            decode_rational(ssp, ssl, &p->fps_values[p->fps_value_count++]);
                        }
                    } else handled = false;
                    break;
                case CM_PB_PROP_CAM_SHUTTER_RANGE:
                    if (sf == 2 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) decode_rational(ssp, ssl, &p->shutter_min);
                    else if (sf == 3 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) decode_rational(ssp, ssl, &p->shutter_max);
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_EXPOSURE_COMP_RANGE:
                    if (sf == 2 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->ev_min = sfv;
                    else if (sf == 3 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->ev_max = sfv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_APERTURE:
                    if (sf == 1 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->aperture = sfv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_APERTURE_VALUES:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        copy_str_field(p->aperture_lens_name, sizeof(p->aperture_lens_name), ssp, ssl);
                    } else if (sf == 2 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        decode_packed_f32(ssp, ssl, p->aperture_values, 16, &p->aperture_value_count);
                    } else if (sf == 2 && swt == WT_32BIT && rd_float(&sr, &sfv)) {
                        if (p->aperture_value_count < 16) p->aperture_values[p->aperture_value_count++] = sfv;
                    } else handled = false;
                    break;
                case CM_PB_PROP_CAM_STABILIZATION_VALUES:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        copy_str_field(p->stabilization_lens_name, sizeof(p->stabilization_lens_name), ssp, ssl);
                    } else if (sf == 2 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        decode_packed_i32(ssp, ssl, p->stabilization_values, 16, &p->stabilization_value_count);
                    } else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) {
                        if (p->stabilization_value_count < 16) p->stabilization_values[p->stabilization_value_count++] = (int32_t)sv;
                    } else handled = false;
                    break;
                case CM_PB_PROP_AVAILABLE_SETTINGS_PRESETS:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        if (p->available_settings_preset_count < 16) {
                            copy_str_field(p->available_settings_presets[p->available_settings_preset_count++], 64, ssp, ssl);
                        }
                    } else handled = false;
                    break;
                case CM_PB_PROP_SETTINGS_PRESET:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        copy_str_field(p->settings_preset, sizeof(p->settings_preset), ssp, ssl);
                        p->has_settings_preset = (ssl > 0);
                    } else handled = false;
                    break;
                case CM_PB_PROP_CAM_ZOOM_TRANSITION:
                    if (sf == 1 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->zoom_transition = sfv;
                    else handled = false;
                    break;
                case CM_PB_PROP_AVAILABLE_AUTO_EXPOSURE_PREFERENCES:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        decode_packed_i32(ssp, ssl, p->auto_exposure_preferences, 16, &p->auto_exposure_preference_count);
                    } else if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) {
                        if (p->auto_exposure_preference_count < 16) {
                            p->auto_exposure_preferences[p->auto_exposure_preference_count++] = (int32_t)sv;
                        }
                    } else handled = false;
                    break;
                case CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->auto_exposure_preference = (int32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_FOCUS_RANGE:
                    if (sf == 2 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->focus_min = sfv;
                    else if (sf == 3 && swt == WT_32BIT && rd_float(&sr, &sfv)) p->focus_max = sfv;
                    else handled = false;
                    break;
                case CM_PB_PROP_CAM_LIGHT:
                    if (sf == 1 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->light_enabled = (sv != 0);
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->light_value = (uint32_t)sv;
                    else handled = false;
                    break;
                case CM_PB_PROP_AVAILABLE_LUTS:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) {
                        if (p->available_lut_count < 16) {
                            copy_str_field(p->available_luts[p->available_lut_count++], 64, ssp, ssl);
                        }
                    } else handled = false;
                    break;
                case CM_PB_PROP_LUT:
                    if (sf == 1 && swt == WT_LEN && rd_len(&sr, &ssp, &ssl)) copy_str_field(p->selected_lut, sizeof(p->selected_lut), ssp, ssl);
                    else if (sf == 2 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_display_lut = (sv != 0);
                    else if (sf == 3 && swt == WT_VARINT && rd_varint(&sr, &sv)) p->is_record_lut = (sv != 0);
                    else handled = false;
                    break;
                default:
                    handled = false;
                    break;
            }
            if (!handled && !rd_skip(&sr, swt)) break;
        }
    }
}

static void decode_hello_response(const uint8_t *data, size_t len, cm_pb_subordinate_msg_t *m) {
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        const uint8_t *sp = NULL; size_t sl = 0; uint64_t v = 0;
        if (f == 1 && wt == WT_LEN && rd_len(&r, &sp, &sl)) {
            pb_reader_t ar = {sp, sp + sl}; uint64_t atag;
            while (ar.p < ar.end && rd_varint(&ar, &atag)) {
                uint32_t af = (uint32_t)(atag >> 3), awt = (uint32_t)(atag & 7);
                const uint8_t *ap = NULL; size_t al = 0;
                if (af == 1 && awt == WT_LEN && rd_len(&ar, &ap, &al)) copy_str_field(m->app_name, sizeof(m->app_name), ap, al);
                else if (af == 2 && awt == WT_LEN && rd_len(&ar, &ap, &al)) copy_str_field(m->app_version, sizeof(m->app_version), ap, al);
                else if (af == 5 && awt == WT_LEN && rd_len(&ar, &ap, &al)) copy_str_field(m->device_model, sizeof(m->device_model), ap, al);
                else if (!rd_skip(&ar, awt)) break;
            }
        } else if (f == 2 && wt == WT_VARINT && rd_varint(&r, &v)) {
            if (m->codec_count < 8) m->codecs[m->codec_count++] = (cm_pb_video_codec_t)v;
        } else if (f == 2 && wt == WT_LEN && rd_len(&r, &sp, &sl)) {
            // Proto3 packed repeated enum
            pb_reader_t pr = {sp, sp + sl};
            while (pr.p < pr.end && rd_varint(&pr, &v)) {
                if (m->codec_count < 8) m->codecs[m->codec_count++] = (cm_pb_video_codec_t)v;
            }
        } else if (!rd_skip(&r, wt)) {
            break;
        }
    }
}

static void decode_subordinate_msg(const uint8_t *data, size_t len, cm_pb_subordinate_msg_t *m) {
    memset(m, 0, sizeof(*m));
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end && rd_varint(&r, &tag)) {
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        uint64_t v = 0;
        const uint8_t *sp = NULL; size_t sl = 0;
        if (f == 1 && wt == WT_VARINT && rd_varint(&r, &v)) {
            m->message_id = v;
        } else if (f == 2 && wt == WT_VARINT && rd_varint(&r, &v)) {
            m->controller_message_id = v;
        } else if (wt == WT_LEN && rd_len(&r, &sp, &sl)) {
            m->kind = (cm_pb_subordinate_kind_t)f;
            pb_reader_t br = {sp, sp + sl};
            uint64_t btag;
            switch (f) {
                case CM_PB_SUB_HELLO_RESPONSE:
                    decode_hello_response(sp, sl, m);
                    break;
                case CM_PB_SUB_ERROR_EVENT:
                case CM_PB_SUB_START_PREVIEW_RESPONSE:
                case CM_PB_SUB_START_RECORDING_RESPONSE:
                case CM_PB_SUB_STOP_RECORDING_RESPONSE:
                case CM_PB_SUB_PAUSE_RECORDING_RESPONSE:
                    while (br.p < br.end && rd_varint(&br, &btag)) {
                        uint32_t bf = (uint32_t)(btag >> 3), bwt = (uint32_t)(btag & 7);
                        if (bf == 1 && bwt == WT_VARINT && rd_varint(&br, &v)) m->status_code = (int32_t)v;
                        else if (!rd_skip(&br, bwt)) break;
                    }
                    break;
                case CM_PB_SUB_READ_PROPERTY_RESPONSE:
                case CM_PB_SUB_PROPERTY_CHANGED_EVENT:
                    while (br.p < br.end && rd_varint(&br, &btag)) {
                        uint32_t bf = (uint32_t)(btag >> 3), bwt = (uint32_t)(btag & 7);
                        const uint8_t *pp = NULL; size_t pl = 0;
                        if (bf == 1 && bwt == WT_LEN && rd_len(&br, &pp, &pl)) {
                            m->has_property = true;
                            decode_property(pp, pl, &m->property);
                        } else if (!rd_skip(&br, bwt)) break;
                    }
                    break;
                case CM_PB_SUB_WRITE_PROPERTY_RESPONSE:
                    while (br.p < br.end && rd_varint(&br, &btag)) {
                        uint32_t bf = (uint32_t)(btag >> 3), bwt = (uint32_t)(btag & 7);
                        const uint8_t *pp = NULL; size_t pl = 0;
                        if (bf == 1 && bwt == WT_VARINT && rd_varint(&br, &v)) {
                            m->status_code = (int32_t)v;
                        } else if (bf == 4 && bwt == WT_LEN && rd_len(&br, &pp, &pl)) {
                            m->has_property = true;
                            decode_property(pp, pl, &m->property);
                        } else if (!rd_skip(&br, bwt)) break;
                    }
                    break;
                case CM_PB_SUB_WEBRTC_SDP_REQUEST:
                case CM_PB_SUB_WEBRTC_SDP_RESPONSE:
                    while (br.p < br.end && rd_varint(&br, &btag)) {
                        uint32_t bf = (uint32_t)(btag >> 3), bwt = (uint32_t)(btag & 7);
                        const uint8_t *pp = NULL; size_t pl = 0;
                        if (bf == 1 && bwt == WT_LEN && rd_len(&br, &pp, &pl)) {
                            m->sdp_ptr = (const char *)pp;
                            m->sdp_len = pl;
                        } else if (!rd_skip(&br, bwt)) break;
                    }
                    break;
                case CM_PB_SUB_FRAMES_DROPPED_EVENT:
                    while (br.p < br.end && rd_varint(&br, &btag)) {
                        uint32_t bf = (uint32_t)(btag >> 3), bwt = (uint32_t)(btag & 7);
                        if (bf == 1 && bwt == WT_VARINT && rd_varint(&br, &v)) m->frames_dropped = v;
                        else if (!rd_skip(&br, bwt)) break;
                    }
                    break;
                default:
                    break;
            }
        } else if (!rd_skip(&r, wt)) {
            break;
        }
    }
}

bool cm_pb_decode_subordinate_messages(const uint8_t *data, size_t len,
                                       cm_pb_subordinate_cb cb, void *userdata) {
    if (!data || len == 0 || !cb) return false;
    pb_reader_t r = {data, data + len};
    uint64_t tag;
    while (r.p < r.end) {
        if (!rd_varint(&r, &tag)) return false;
        uint32_t f = (uint32_t)(tag >> 3), wt = (uint32_t)(tag & 7);
        const uint8_t *mp = NULL; size_t ml = 0;
        if (f == 1 && wt == WT_LEN) {
            if (!rd_len(&r, &mp, &ml)) return false;
            cm_pb_subordinate_msg_t msg;
            decode_subordinate_msg(mp, ml, &msg);
            cb(&msg, userdata);
        } else if (!rd_skip(&r, wt)) {
            return false;
        }
    }
    return true;
}
