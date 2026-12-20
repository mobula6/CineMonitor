//
//  CMProtobufCodec.h
//  CineMonitor - Protocol Layer
//
//  Pure C99 lightweight Protobuf v3 wire-format encoder & decoder for
//  Blackmagic Camera Remote Protocol v5.0 (DataChannel "signaling-channel").
//  Zero external dependencies; 100% compatible with iOS 10.3.3 ARM64.
//

#ifndef CM_PROTOBUF_CODEC_H
#define CM_PROTOBUF_CODEC_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// ---------------------------------------------------------------------------
// Protocol Enums (wire values match Blackmagic Camera Remote Protocol v5.0)
// ---------------------------------------------------------------------------

typedef enum {
    CM_PB_CODEC_UNSPECIFIED = 0,
    CM_PB_CODEC_H264 = 1,
    CM_PB_CODEC_H265_MAIN = 2,
    CM_PB_CODEC_H265_MAIN_10 = 3,
    CM_PB_CODEC_H265_MAIN_422_10 = 4
} cm_pb_video_codec_t;

typedef enum {
    CM_PB_METERING_UNSPECIFIED = 0,
    CM_PB_METERING_AUTO = 1,
    CM_PB_METERING_MANUAL = 2,
    CM_PB_METERING_LOCKED = 3
} cm_pb_metering_mode_t;

typedef enum {
    CM_PB_PROP_UNSPECIFIED = 0,
    CM_PB_PROP_SLATE = 2,
    CM_PB_PROP_BATTERY = 3,
    CM_PB_PROP_ACTIVE_STORAGE = 4,
    CM_PB_PROP_ACTIVE_CAM = 5,
    CM_PB_PROP_CAM_FRAMERATE = 6,
    CM_PB_PROP_CAM_SHUTTER = 7,
    CM_PB_PROP_CAM_SENSIBILITY = 8,
    CM_PB_PROP_CAM_EXPOSURE_COMP = 9,
    CM_PB_PROP_CAM_WHITE_BALANCE = 10,
    CM_PB_PROP_CAM_TINT = 11,
    CM_PB_PROP_CAM_FOCUS = 12,
    CM_PB_PROP_CAM_ZOOM = 13,
    CM_PB_PROP_CAM_POINT_OF_INTEREST = 14,
    CM_PB_PROP_CAM_ORIENTATION = 15,
    CM_PB_PROP_CAM_STABILIZATION = 16,
    CM_PB_PROP_CAM_FOCUS_MARKERS = 17,
    CM_PB_PROP_RECORDING_STATE = 18,
    CM_PB_PROP_RECORDING_FORMAT = 19,
    CM_PB_PROP_STATE = 20,
    CM_PB_PROP_CLOUD_STATE = 21,
    CM_PB_PROP_AVAILABLE_CAMS = 22,
    CM_PB_PROP_PREVIEW_VISIBILITY = 23,
    CM_PB_PROP_AUDIO_SOURCE = 24,
    CM_PB_PROP_CAM_WHITE_BALANCE_RANGE = 25,
    CM_PB_PROP_CAM_TINT_RANGE = 26,
    CM_PB_PROP_CAM_SENSIBILITY_RANGE = 27,
    CM_PB_PROP_CAM_FRAME_RATE_RANGE = 28,
    CM_PB_PROP_CAM_SHUTTER_RANGE = 29,
    CM_PB_PROP_CAM_EXPOSURE_COMP_RANGE = 30,
    CM_PB_PROP_CAM_APERTURE_VALUES = 31,
    CM_PB_PROP_CAM_STABILIZATION_VALUES = 32,
    CM_PB_PROP_CAM_APERTURE = 33,
    CM_PB_PROP_CAM_FOCUS_RANGE = 34,
    CM_PB_PROP_AVAILABLE_SETTINGS_PRESETS = 35,
    CM_PB_PROP_SETTINGS_PRESET = 36,
    CM_PB_PROP_CAM_ZOOM_TRANSITION = 37,
    CM_PB_PROP_AVAILABLE_AUTO_EXPOSURE_PREFERENCES = 38,
    CM_PB_PROP_CAM_AUTO_EXPOSURE_PREFERENCE = 39,
    CM_PB_PROP_CAM_LIGHT = 40,
    CM_PB_PROP_AVAILABLE_LUTS = 41,
    CM_PB_PROP_LUT = 42,
    CM_PB_PROP_CONTINUOUS_RECORDING = 43,
    CM_PB_PROP_FLICKER_FREE_SHUTTER = 44
} cm_pb_property_id_t;

typedef enum {
    CM_PB_SUB_NONE = 0,
    CM_PB_SUB_HELLO_RESPONSE = 3,
    CM_PB_SUB_DISCONNECT_EVENT = 4,
    CM_PB_SUB_ERROR_EVENT = 5,
    CM_PB_SUB_READ_PROPERTY_RESPONSE = 6,
    CM_PB_SUB_WRITE_PROPERTY_RESPONSE = 7,
    CM_PB_SUB_PROPERTY_CHANGED_EVENT = 8,
    CM_PB_SUB_START_PREVIEW_RESPONSE = 9,
    CM_PB_SUB_STOP_PREVIEW_RESPONSE = 10,
    CM_PB_SUB_START_RECORDING_RESPONSE = 11,
    CM_PB_SUB_STOP_RECORDING_RESPONSE = 12,
    CM_PB_SUB_HEARTBEAT_REQUEST = 13,
    CM_PB_SUB_HEARTBEAT_RESPONSE = 14,
    CM_PB_SUB_WEBRTC_SDP_REQUEST = 15,
    CM_PB_SUB_WEBRTC_SDP_RESPONSE = 16,
    CM_PB_SUB_FRAMES_DROPPED_EVENT = 18,
    CM_PB_SUB_IDENTIFY_RESPONSE = 19,
    CM_PB_SUB_PAUSE_RECORDING_RESPONSE = 23
} cm_pb_subordinate_kind_t;

typedef enum {
    CM_PB_POI_SINGLE_SHOT_AE = 1,
    CM_PB_POI_SINGLE_SHOT_AF = 2,
    CM_PB_POI_SINGLE_SHOT_AE_AF = 3,
    CM_PB_POI_LOCK_AE_AF = 4,
    CM_PB_POI_LOCK_WB = 5
} cm_pb_poi_type_t;

// ---------------------------------------------------------------------------
// Decoded Structures
// ---------------------------------------------------------------------------

typedef struct {
    uint32_t num;
    uint32_t den;
} cm_pb_rational_t;

typedef struct {
    uint32_t seconds;
    uint32_t frame_count;
} cm_pb_timecode_t;

typedef struct {
    char id[64];
    int32_t lens_type;
    uint32_t focal_length_mm;
    float optical_zoom_factor;
    float max_aperture;
    float zoom_min;
    float zoom_max;
    bool is_disabled;
    bool is_unavailable;
} cm_pb_camera_info_t;

typedef struct {
    cm_pb_property_id_t id;
    bool has_value;

    // Battery (3)
    float battery_percentage;

    // ActiveStorage (4)
    char storage_name[64];
    bool storage_is_internal;
    uint64_t storage_total_bytes;
    uint64_t storage_free_bytes;
    uint64_t storage_runtime_secs;

    // ActiveCam (5)
    char active_cam_id[64];
    bool active_cam_is_auto;
    bool active_cam_is_disabled;

    // Framerate (6)
    cm_pb_rational_t playback_fps;
    bool off_speed_enabled;
    cm_pb_rational_t off_speed_fps;

    // Shutter (7)
    cm_pb_metering_mode_t shutter_metering;
    bool has_shutter_speed;
    cm_pb_rational_t shutter_speed;
    bool has_shutter_angle;
    float shutter_angle;

    // ISO (8)
    cm_pb_metering_mode_t iso_metering;
    uint32_t iso;

    // Exposure Comp (9)
    cm_pb_metering_mode_t ev_metering;
    float exposure_comp_stops;
    bool ev_bias_enabled;

    // White Balance (10)
    cm_pb_metering_mode_t wb_metering;
    uint32_t white_balance_kelvin;

    // Tint (11)
    cm_pb_metering_mode_t tint_metering;
    int32_t tint;

    // Focus (12)
    bool focus_is_auto;
    bool has_focus_value;
    float focus_value;
    bool focus_is_locked;

    // Zoom (13)
    float zoom_factor;

    // Orientation (15)
    int32_t orientation;
    bool is_vertical_video;

    // Stabilization (16)
    int32_t stabilization_level;

    // Recording State (18)
    bool is_recording;
    bool is_writing_to_storage;
    bool is_recording_paused;
    int32_t timecode_mode;
    bool has_system_timecode;
    cm_pb_timecode_t system_timecode;
    bool has_recorded_duration;
    cm_pb_timecode_t recorded_duration;

    // Focus Markers (17)
    float focus_marker_pos;
    int32_t focus_marker_state;

    // State (20)
    int32_t camera_state_code;

    // Recording Format (19)
    uint32_t width;
    uint32_t height;
    int32_t color_space;
    bool is_open_gate;

    // Available Cams (22)
    cm_pb_camera_info_t cameras[8];
    size_t camera_count;
    bool available_cams_auto_supported;

    // Audio Source (24)
    char audio_source_name[64];
    uint32_t audio_num_channels;

    // Ranges (25..30, 34)
    uint32_t wb_min, wb_max;
    int32_t tint_min, tint_max;
    uint32_t iso_min, iso_max;
    cm_pb_rational_t fps_min, fps_max;
    cm_pb_rational_t fps_values[16];
    size_t fps_value_count;
    cm_pb_rational_t shutter_min, shutter_max;
    float ev_min, ev_max;
    float focus_min, focus_max;

    // Aperture (33)
    float aperture;

    // Aperture Values (31): lens name + packed float32 values
    char aperture_lens_name[64];
    float aperture_values[16];
    size_t aperture_value_count;

    // Stabilization Values (32): lens name + packed varint levels
    char stabilization_lens_name[64];
    int32_t stabilization_values[16];
    size_t stabilization_value_count;

    // Settings Presets (35) / Settings Preset (36)
    char available_settings_presets[16][64];
    size_t available_settings_preset_count;
    char settings_preset[64];
    bool has_settings_preset;

    // Zoom Transition (37)
    float zoom_transition;

    // Auto Exposure Preferences (38, 39)
    int32_t auto_exposure_preferences[16];
    size_t auto_exposure_preference_count;
    int32_t auto_exposure_preference;

    // Light (40)
    bool light_enabled;
    uint32_t light_value;

    // Available LUTs (41)
    char available_luts[16][64];
    size_t available_lut_count;

    // LUT (42)
    char selected_lut[64];
    bool is_display_lut;
    bool is_record_lut;
} cm_pb_property_t;

typedef struct {
    uint64_t message_id;
    uint64_t controller_message_id;
    cm_pb_subordinate_kind_t kind;

    // HelloResponse (3)
    char app_name[64];
    char app_version[32];
    char device_model[64];
    cm_pb_video_codec_t codecs[8];
    size_t codec_count;

    // Status / Error (5, 7, 9, 11, 12, 23)
    int32_t status_code;

    // Property (6, 7, 8)
    bool has_property;
    cm_pb_property_t property;

    // WebRtcSdpRequest/Response (15, 16) - pointer into caller's input buffer (not null-terminated)
    const char *sdp_ptr;
    size_t sdp_len;

    // FramesDroppedEvent (18)
    uint64_t frames_dropped;
} cm_pb_subordinate_msg_t;

typedef void (*cm_pb_subordinate_cb)(const cm_pb_subordinate_msg_t *msg, void *userdata);

// ---------------------------------------------------------------------------
// Dynamic Buffer Helper
// ---------------------------------------------------------------------------

typedef struct {
    uint8_t *data;
    size_t len;
    size_t cap;
    bool oom;
} cm_pb_buf_t;

void cm_pb_buf_init(cm_pb_buf_t *b);
void cm_pb_buf_free(cm_pb_buf_t *b);

// ---------------------------------------------------------------------------
// Encoders (wrap into ControllerMessages { repeated ControllerMessage messages = 1 })
// ---------------------------------------------------------------------------

bool cm_pb_encode_hello_request(cm_pb_buf_t *out, uint64_t msg_id, const char *device_model);
bool cm_pb_encode_heartbeat_request(cm_pb_buf_t *out, uint64_t msg_id);
bool cm_pb_encode_heartbeat_response(cm_pb_buf_t *out, uint64_t msg_id, uint64_t sub_msg_id);
bool cm_pb_encode_disconnect_event(cm_pb_buf_t *out, uint64_t msg_id);
bool cm_pb_encode_read_property(cm_pb_buf_t *out, uint64_t msg_id, cm_pb_property_id_t prop_id);

bool cm_pb_encode_start_preview(cm_pb_buf_t *out, uint64_t msg_id,
                                cm_pb_video_codec_t codec,
                                uint32_t fps_num, uint32_t fps_den,
                                uint32_t audio_channels);
bool cm_pb_encode_stop_preview(cm_pb_buf_t *out, uint64_t msg_id);

bool cm_pb_encode_webrtc_sdp_response(cm_pb_buf_t *out, uint64_t msg_id,
                                      uint64_t sub_msg_id, const char *sdp, size_t sdp_len);

bool cm_pb_encode_start_recording(cm_pb_buf_t *out, uint64_t msg_id, bool dim_screen);
bool cm_pb_encode_stop_recording(cm_pb_buf_t *out, uint64_t msg_id);
bool cm_pb_encode_pause_recording(cm_pb_buf_t *out, uint64_t msg_id);
bool cm_pb_encode_identify(cm_pb_buf_t *out, uint64_t msg_id);

// Property writers
bool cm_pb_encode_write_iso(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, uint32_t iso);
bool cm_pb_encode_write_shutter_speed(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, uint32_t den);
bool cm_pb_encode_write_shutter_angle(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, float angle_deg);
bool cm_pb_encode_write_white_balance(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, uint32_t kelvin);
bool cm_pb_encode_write_tint(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, int32_t tint);
bool cm_pb_encode_write_exposure_comp(cm_pb_buf_t *out, uint64_t msg_id, float stops);
bool cm_pb_encode_write_focus(cm_pb_buf_t *out, uint64_t msg_id, bool is_auto, float focus_value, bool is_locked);
bool cm_pb_encode_write_zoom(cm_pb_buf_t *out, uint64_t msg_id, float zoom_factor);
bool cm_pb_encode_write_active_cam(cm_pb_buf_t *out, uint64_t msg_id, const char *camera_id, bool is_auto);
bool cm_pb_encode_write_framerate(cm_pb_buf_t *out, uint64_t msg_id, uint32_t num, uint32_t den);
bool cm_pb_encode_write_poi(cm_pb_buf_t *out, uint64_t msg_id, cm_pb_poi_type_t type, float x, float y);
bool cm_pb_encode_write_stabilization(cm_pb_buf_t *out, uint64_t msg_id, int32_t level);
bool cm_pb_encode_write_light(cm_pb_buf_t *out, uint64_t msg_id, bool enabled, uint32_t value);
bool cm_pb_encode_write_lut(cm_pb_buf_t *out, uint64_t msg_id, const char *lut_name, bool display_lut, bool record_lut);
// Extended property writers (P2-4): field1 float32 aperture / field1 varint preference.
bool cm_pb_encode_write_aperture(cm_pb_buf_t *out, uint64_t msg_id, float aperture);
bool cm_pb_encode_write_auto_exposure_preference(cm_pb_buf_t *out, uint64_t msg_id, int32_t pref);

// ---------------------------------------------------------------------------
// Pure helpers (shared by protocol state layer + host unit tests)
// ---------------------------------------------------------------------------

/// Clamp ISO to [min_iso, max_iso]. Returns `iso` unchanged when range is not ready
/// (min_iso == 0 or max_iso < min_iso). Does NOT mutate the wire encoder input.
uint32_t CMClampIso(uint32_t iso, uint32_t min_iso, uint32_t max_iso);

/// Display text for protocol video codec enum: "H.264", "HEVC", "HEVC 10bit",
/// "HEVC 422 10bit"; unknown/unspecified -> "--".
const char *cm_pb_video_codec_display_name(cm_pb_video_codec_t codec);

// ---------------------------------------------------------------------------
// Decoder (parses SubordinateMessages and invokes cb for each SubordinateMessage)
// ---------------------------------------------------------------------------

bool cm_pb_decode_subordinate_messages(const uint8_t *data, size_t len,
                                       cm_pb_subordinate_cb cb, void *userdata);

#ifdef __cplusplus
}
#endif

#endif // CM_PROTOBUF_CODEC_H
