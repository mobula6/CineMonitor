/*
 * cm_mediacodec_probe.c — MediaCodec bring-up probe (NDK AMediaCodec) for Huawei MatePad 10.4 (Kirin 810, API 29).
 *
 * Uses the device's own HEVC encoder to synthesize a 1080p60 Annex-B stream, then decodes it with the
 * hardware HEVC decoder (OMX.hisi.video.decoder.hevc preferred), reporting output color format, stride,
 * slice height, crop, decode latency avg/p95/max and achieved fps. Also checks which AVC/HEVC decoders exist.
 */
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define WIDTH 1920
#define HEIGHT 1080
#define ENCODE_FRAMES 90

static int64_t now_us(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000LL + ts.tv_nsec / 1000LL;
}

static int cmp_double(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

static int try_codec_name(const char *name, const char *mime, int is_encoder) {
    AMediaCodec *c = AMediaCodec_createCodecByName(name);
    if (!c) {
        printf("  [codec] %-36s %s : NOT AVAILABLE\n", name, is_encoder ? "enc" : "dec");
        return 0;
    }
    AMediaFormat *f = AMediaFormat_new();
    AMediaFormat_setString(f, AMEDIAFORMAT_KEY_MIME, mime);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_WIDTH, WIDTH);
    AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_HEIGHT, HEIGHT);
    if (is_encoder) {
        AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_BIT_RATE, 8000000);
        AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_FRAME_RATE, 60);
        AMediaFormat_setInt32(f, AMEDIAFORMAT_KEY_COLOR_FORMAT, 0x7F420888); /* COLOR_FormatYUV420Flexible */
    }
    media_status_t st = AMediaCodec_configure(c, f, NULL, NULL, is_encoder ? AMEDIACODEC_CONFIGURE_FLAG_ENCODE : 0);
    printf("  [codec] %-36s %s : %s (configure=%d)\n", name, is_encoder ? "enc" : "dec",
           st == AMEDIA_OK ? "AVAILABLE" : "configure failed", (int)st);
    AMediaFormat_delete(f);
    AMediaCodec_delete(c);
    return st == AMEDIA_OK;
}

/* ------------------------------ encoder ------------------------------ */

typedef struct {
    uint8_t *data;
    size_t len;
    int64_t pts_us;
    int is_config;
} EncFrame;

typedef struct {
    uint8_t *csd0;
    size_t csd0_len;
    uint8_t *csd1;
    size_t csd1_len;
    uint8_t *csd2;
    size_t csd2_len;
    int color_format;
    int stride;
    int slice_height;
} EncOutput;

static void copy_format_buf(AMediaFormat *f, const char *key, uint8_t **out, size_t *out_len) {
    void *p = NULL;
    size_t sz = 0;
    if (AMediaFormat_getBuffer(f, key, &p, &sz) && p && sz > 0) {
        *out = (uint8_t *)malloc(sz);
        if (*out) {
            memcpy(*out, p, sz);
            *out_len = sz;
        }
    }
}

static int encode_hevc(EncFrame **out_frames, int *out_count, EncOutput *eo) {
    memset(eo, 0, sizeof(*eo));
    *out_count = 0;
    *out_frames = NULL;

    AMediaCodec *enc = AMediaCodec_createEncoderByType("video/hevc");
    if (!enc) {
        printf("[ENC] createEncoderByType(video/hevc) failed\n");
        return 0;
    }
    char *name = NULL;
    if (AMediaCodec_getName(enc, &name) == AMEDIA_OK && name) {
        printf("[ENC] using codec: %s\n", name);
        AMediaCodec_releaseName(enc, name);
    }

    int cf = 0x7F420888; /* COLOR_FormatYUV420Flexible */
    AMediaFormat *fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "video/hevc");
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, WIDTH);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, HEIGHT);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_COLOR_FORMAT, cf);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_BIT_RATE, 10000000);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_FRAME_RATE, 60);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_I_FRAME_INTERVAL, 1);
    media_status_t st = AMediaCodec_configure(enc, fmt, NULL, NULL, AMEDIACODEC_CONFIGURE_FLAG_ENCODE);
    printf("[ENC] configure rc=%d color=0x%x %dx%d\n", (int)st, cf, WIDTH, HEIGHT);
    AMediaFormat_delete(fmt);
    if (st != AMEDIA_OK) {
        AMediaCodec_delete(enc);
        return 0;
    }
    st = AMediaCodec_start(enc);
    if (st != AMEDIA_OK) {
        printf("[ENC] start failed %d\n", (int)st);
        AMediaCodec_delete(enc);
        return 0;
    }

    EncFrame frames[256];
    memset(frames, 0, sizeof(frames));
    int frame_count = 0;

    /* Probe input buffer size to infer the flexible layout (NV12 with aligned slice height). */
    int32_t stride = WIDTH;
    int32_t slice_h = HEIGHT;
    ssize_t in_idx = AMediaCodec_dequeueInputBuffer(enc, 2000000);
    size_t in_size = 0;
    uint8_t *in_buf = NULL;
    if (in_idx >= 0) {
        in_buf = AMediaCodec_getInputBuffer(enc, (size_t)in_idx, &in_size);
        printf("[ENC] input buffer size=%zu bytes\n", in_size);
        if (in_buf && in_size >= (size_t)WIDTH * HEIGHT * 3 / 2) {
            size_t est_h1088 = (size_t)WIDTH * 1088 * 3 / 2;
            if (in_size == est_h1088 || (in_size % ((size_t)WIDTH * 3 / 2)) == 0) {
                int32_t ph = (int32_t)(in_size / ((size_t)WIDTH * 3 / 2));
                if (ph >= HEIGHT && ph <= 1152) slice_h = ph;
            }
        }
        printf("[ENC] assumed layout: NV12 stride=%d slice=%d\n", stride, slice_h);
    }

    int sent = 0;
    int64_t deadline = now_us() + 12000000LL;
    int in_hand = (in_idx >= 0);
    AMediaCodecBufferInfo info;
    while (now_us() < deadline && (sent < ENCODE_FRAMES || frame_count < ENCODE_FRAMES)) {
        if (!in_hand && sent < ENCODE_FRAMES) {
            in_idx = AMediaCodec_dequeueInputBuffer(enc, 10000);
            if (in_idx >= 0) {
                in_buf = AMediaCodec_getInputBuffer(enc, (size_t)in_idx, &in_size);
                in_hand = (in_buf != NULL);
            }
        }
        if (in_hand) {
            if (in_buf && in_size >= (size_t)stride * slice_h * 3 / 2) {
                uint8_t *y = in_buf;
                uint8_t *uv = in_buf + (size_t)stride * slice_h;
                /* moving vertical bar pattern so encoder produces real motion/residuals */
                int bar = (sent * 19) % WIDTH;
                for (int row = 0; row < slice_h; row++) {
                    uint8_t *dst = y + (size_t)row * stride;
                    if (row < HEIGHT) {
                        for (int col = 0; col < WIDTH; col++) {
                            int d = col - bar;
                            if (d < 0) d = -d;
                            dst[col] = (uint8_t)(d < 80 ? 235 : (40 + ((row + sent * 3) & 0x7F)));
                        }
                    } else {
                        memset(dst, 16, (size_t)stride);
                    }
                }
                for (size_t i = 0; i < (size_t)(stride / 2) * (slice_h / 2) * 2; i++) uv[i] = 128;
            }
            int64_t pts = (int64_t)sent * (1000000LL / 60);
            media_status_t qst = AMediaCodec_queueInputBuffer(enc, (size_t)in_idx, 0,
                                                              (size_t)stride * slice_h * 3 / 2, pts, 0);
            if (qst == AMEDIA_OK) sent++;
            in_hand = 0;
        }
        ssize_t oi = AMediaCodec_dequeueOutputBuffer(enc, &info, 5000);
        if (oi == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            AMediaFormat *of = AMediaCodec_getOutputFormat(enc);
            AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_COLOR_FORMAT, &eo->color_format);
            AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_STRIDE, &eo->stride);
            AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_SLICE_HEIGHT, &eo->slice_height);
            copy_format_buf(of, "csd-0", &eo->csd0, &eo->csd0_len);
            copy_format_buf(of, "csd-1", &eo->csd1, &eo->csd1_len);
            copy_format_buf(of, "csd-2", &eo->csd2, &eo->csd2_len);
            printf("[ENC] output format: color=0x%x stride=%d slice=%d csd-0=%zu csd-1=%zu csd-2=%zu\n",
                   eo->color_format, eo->stride, eo->slice_height, eo->csd0_len, eo->csd1_len, eo->csd2_len);
            AMediaFormat_delete(of);
        } else if (oi >= 0) {
            size_t osz = 0;
            uint8_t *ob = AMediaCodec_getOutputBuffer(enc, (size_t)oi, &osz);
            size_t off = (size_t)info.offset;
            size_t len = (size_t)info.size;
            if (ob && len > 0 && frame_count < 256) {
                EncFrame *ef = &frames[frame_count];
                ef->data = (uint8_t *)malloc(len);
                if (ef->data) {
                    memcpy(ef->data, ob + off, len);
                    ef->len = len;
                    ef->pts_us = info.presentationTimeUs;
                    ef->is_config = (info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) != 0;
                    frame_count++;
                }
            }
            AMediaCodec_releaseOutputBuffer(enc, (size_t)oi, false);
        } else if (oi == AMEDIACODEC_INFO_TRY_AGAIN_LATER) {
            if (sent >= ENCODE_FRAMES && frame_count > 0) {
                /* send EOS once */
                ssize_t ei = AMediaCodec_dequeueInputBuffer(enc, 10000);
                if (ei >= 0) {
                    AMediaCodec_queueInputBuffer(enc, (size_t)ei, 0, 0, (int64_t)ENCODE_FRAMES * 16666LL,
                                                 AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM);
                    sent = ENCODE_FRAMES + 1;
                }
            }
        }
        if (frame_count > 0 && info.flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) break;
    }

    printf("[ENC] encoded frames=%d (queued=%d)\n", frame_count, sent);
    AMediaCodec_stop(enc);
    AMediaCodec_delete(enc);

    int valid = 0;
    for (int i = 0; i < frame_count; i++) {
        if (!frames[i].is_config && frames[i].len > 0) valid++;
    }
    *out_frames = (EncFrame *)malloc(sizeof(EncFrame) * (size_t)(frame_count > 0 ? frame_count : 1));
    if (*out_frames) {
        memcpy(*out_frames, frames, sizeof(EncFrame) * (size_t)frame_count);
    }
    *out_count = frame_count;
    return valid > 0;
}

/* ------------------------------ decoder ------------------------------ */

static int decode_hevc(const char *codec_name, EncFrame *frames, int frame_count, EncOutput *eo) {
    AMediaCodec *dec = NULL;
    if (codec_name) {
        dec = AMediaCodec_createCodecByName(codec_name);
    } else {
        dec = AMediaCodec_createDecoderByType("video/hevc");
    }
    if (!dec) {
        printf("[DEC] %s: create failed\n", codec_name ? codec_name : "(default)");
        return 0;
    }
    char *name = NULL;
    if (AMediaCodec_getName(dec, &name) == AMEDIA_OK && name) {
        printf("[DEC] using codec: %s\n", name);
        AMediaCodec_releaseName(dec, name);
    }

    AMediaFormat *fmt = AMediaFormat_new();
    AMediaFormat_setString(fmt, AMEDIAFORMAT_KEY_MIME, "video/hevc");
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_WIDTH, WIDTH);
    AMediaFormat_setInt32(fmt, AMEDIAFORMAT_KEY_HEIGHT, HEIGHT);
    AMediaFormat_setInt32(fmt, "operating-rate", 60);
    AMediaFormat_setInt32(fmt, "priority", 0);
    if (eo->csd0 && eo->csd0_len) AMediaFormat_setBuffer(fmt, "csd-0", eo->csd0, eo->csd0_len);
    if (eo->csd1 && eo->csd1_len) AMediaFormat_setBuffer(fmt, "csd-1", eo->csd1, eo->csd1_len);
    if (eo->csd2 && eo->csd2_len) AMediaFormat_setBuffer(fmt, "csd-2", eo->csd2, eo->csd2_len);

    media_status_t st = AMediaCodec_configure(dec, fmt, NULL, NULL, 0);
    AMediaFormat_delete(fmt);
    if (st != AMEDIA_OK) {
        printf("[DEC] configure failed rc=%d\n", (int)st);
        AMediaCodec_delete(dec);
        return 0;
    }
    if (AMediaCodec_start(dec) != AMEDIA_OK) {
        printf("[DEC] start failed\n");
        AMediaCodec_delete(dec);
        return 0;
    }

    double lat[256];
    int lat_n = 0;
    int decoded = 0;
    int corrupt = 0;
    int64_t t_start = now_us();
    int64_t first_out_us = 0;
    int64_t last_out_us = 0;
    int64_t total_wait_us = 0;
    int64_t qtime[512];
    for (int i = 0; i < 512; i++) qtime[i] = 0;

    int next = 0;
    int64_t deadline = now_us() + 15000000LL;
    AMediaCodecBufferInfo info;
    int eof = 0;
    int64_t feed_next_us = now_us();
    while (now_us() < deadline && !eof) {
        /* pace feed at 60 fps (16.667 ms) to emulate a real-time 1080p60 stream */
        int skip_cfg = 1;
        while (skip_cfg && next < frame_count && frames[next].is_config) next++;
        skip_cfg = 0;
        if (next < frame_count && now_us() >= feed_next_us) {
            ssize_t ii = AMediaCodec_dequeueInputBuffer(dec, 0);
            if (ii >= 0) {
                size_t isz = 0;
                uint8_t *ib = AMediaCodec_getInputBuffer(dec, (size_t)ii, &isz);
                if (ib && frames[next].len <= isz) {
                    memcpy(ib, frames[next].data, frames[next].len);
                    qtime[next] = now_us();
                    if (AMediaCodec_queueInputBuffer(dec, (size_t)ii, 0, frames[next].len, frames[next].pts_us, 0) == AMEDIA_OK) {
                        next++;
                        feed_next_us += 16667;
                        if (feed_next_us < now_us()) feed_next_us = now_us();
                    } else {
                        qtime[next] = 0;
                    }
                }
            }
        }
        /* drain every available output buffer */
        int got_out = 0;
        for (;;) {
            ssize_t oi = AMediaCodec_dequeueOutputBuffer(dec, &info, got_out == 0 ? 2000 : 0);
            if (oi == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                AMediaFormat *of = AMediaCodec_getOutputFormat(dec);
                int32_t cf = 0, w = 0, h = 0, stride = 0, slice = 0;
                int32_t cl = 0, ct = 0, cr = 0, cb = 0;
                AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_COLOR_FORMAT, &cf);
                AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_WIDTH, &w);
                AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_HEIGHT, &h);
                AMediaFormat_getInt32(of, AMEDIAFORMAT_KEY_STRIDE, &stride);
                AMediaFormat_getInt32(of, "slice-height", &slice);
                AMediaFormat_getInt32(of, "crop-left", &cl);
                AMediaFormat_getInt32(of, "crop-top", &ct);
                AMediaFormat_getInt32(of, "crop-right", &cr);
                AMediaFormat_getInt32(of, "crop-bottom", &cb);
                printf("[DEC] output format: color=0x%x %dx%d stride=%d slice=%d crop=[%d,%d - %d,%d]\n",
                       cf, w, h, stride, slice, cl, ct, cr, cb);
                AMediaFormat_delete(of);
                continue;
            }
            if (oi >= 0) {
                int64_t t_out = now_us();
                got_out++;
                if (decoded == 0) first_out_us = t_out;
                last_out_us = t_out;
                if (!(info.flags & AMEDIACODEC_BUFFER_FLAG_CODEC_CONFIG) && info.size > 0) {
                    decoded++;
                    int64_t best = 0;
                    for (int i = 0; i < frame_count && i < 512; i++) {
                        if (qtime[i] > 0 && frames[i].pts_us == info.presentationTimeUs) { best = qtime[i]; break; }
                    }
                    if (best > 0 && lat_n < 256) lat[lat_n++] = (double)(t_out - best) / 1000.0;
                }
                int flags = info.flags;
                AMediaCodec_releaseOutputBuffer(dec, (size_t)oi, false);
                if (flags & AMEDIACODEC_BUFFER_FLAG_END_OF_STREAM) { eof = 1; break; }
                continue;
            }
            if (oi == AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) continue;
            break; /* TRY_AGAIN_LATER */
        }
        if (next >= frame_count && got_out == 0) {
            if (last_out_us > 0 && (now_us() - last_out_us) > 200000) break;
            if (last_out_us == 0 && (now_us() - t_start) > 4000000LL) break;
        }
    }
    int64_t span_us = last_out_us - first_out_us;
    double fps = (span_us > 0 && decoded > 1) ? (double)(decoded - 1) * 1000000.0 / (double)span_us : 0.0;
    double avg = 0, p95 = 0, max = 0;
    if (lat_n > 0) {
        qsort(lat, (size_t)lat_n, sizeof(double), cmp_double);
        double sum = 0;
        for (int i = 0; i < lat_n; i++) sum += lat[i];
        avg = sum / lat_n;
        p95 = lat[(int)((lat_n - 1) * 0.95)];
        max = lat[lat_n - 1];
    }
    printf("[DEC] decoded=%d queued=%d latency avg=%.2fms p95=%.2fms max=%.2fms output_fps=%.1f (span=%.1fms)\n",
           decoded, next, avg, p95, max, fps, (double)span_us / 1000.0);
    AMediaCodec_stop(dec);
    AMediaCodec_delete(dec);
    return decoded >= 30;
}

int main(void) {
    setbuf(stdout, NULL);
    printf("=== cm_mediacodec_probe (Kirin 810 / API 29) ===\n");
    printf("-- codec availability --\n");
    try_codec_name("OMX.hisi.video.decoder.hevc", "video/hevc", 0);
    try_codec_name("OMX.hisi.video.decoder.avc", "video/avc", 0);
    try_codec_name("OMX.hisi.video.encoder.hevc", "video/hevc", 1);
    try_codec_name("OMX.google.hevc.decoder", "video/hevc", 0);
    try_codec_name("OMX.google.h264.decoder", "video/avc", 0);

    EncFrame *frames = NULL;
    int frame_count = 0;
    EncOutput eo;
    printf("-- HEVC encoder (synthetic 1080p60) --\n");
    if (!encode_hevc(&frames, &frame_count, &eo)) {
        printf("[RESULT] encoder failed: cannot synthesize HEVC bitstream on this device\n");
        return 2;
    }
    int config_frames = 0;
    size_t total_bytes = 0;
    for (int i = 0; i < frame_count; i++) {
        if (frames[i].is_config) config_frames++;
        total_bytes += frames[i].len;
    }
    printf("[ENC] frames=%d config=%d total=%zu bytes (avg %.0f B/frame)\n",
           frame_count, config_frames, total_bytes, (double)total_bytes / (frame_count > 0 ? frame_count : 1));

    printf("-- HEVC hardware decoder --\n");
    int ok = decode_hevc("OMX.hisi.video.decoder.hevc", frames, frame_count, &eo);
    if (!ok) {
        printf("-- retry with system default decoder --\n");
        ok = decode_hevc(NULL, frames, frame_count, &eo);
    }
    for (int i = 0; i < frame_count; i++) free(frames[i].data);
    free(frames);
    free(eo.csd0);
    free(eo.csd1);
    free(eo.csd2);

    printf("[RESULT] %s\n", ok ? "MEDIACODEC PROBE PASSED" : "MEDIACODEC PROBE FAILED");
    return ok ? 0 : 1;
}
