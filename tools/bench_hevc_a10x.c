//
//  bench_hevc_a10x.c
//  CineMonitor - Offline HEVC Pure-Decode Benchmark for iPad Pro 10.5 (A10X / iOS 10.3.3)
//
//  Cross-compile for iPad Pro 10.5 (arm64-apple-ios10.3):
//    xcrun clang -target arm64-apple-ios10.3 -isysroot ~/sdk/iPhoneOS10.3.sdk \
//      -O2 -I third_party/ios-arm64/include \
//      tools/bench_hevc_a10x.c \
//      third_party/ios-arm64/lib/libavcodec.a third_party/ios-arm64/lib/libavutil.a \
//      -lz -liconv -lpthread -Wl,-ld_classic -o build/bench_hevc_a10x
//    ldid -S build/bench_hevc_a10x
//
//  Run on iPad via SSH:
//    ./bench_hevc_a10x /path/to/capture.h265
//

#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <sys/resource.h>
#include <stdio.h>
#include <stdlib.h>
#include <stdint.h>
#include <string.h>

static double now_ms(void) {
    static mach_timebase_info_data_t tb = {0, 0};
    if (tb.denom == 0) mach_timebase_info(&tb);
    return ((double)mach_absolute_time() * (double)tb.numer / (double)tb.denom) / 1e6;
}

static double current_rss_mb(void) {
    struct mach_task_basic_info info;
    mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
    if (task_info(mach_task_self(), MACH_TASK_BASIC_INFO, (task_info_t)&info, &count) == KERN_SUCCESS) {
        return (double)info.resident_size / (1024.0 * 1024.0);
    }
    return 0.0;
}

static double cpu_time_ms(void) {
    struct rusage ru;
    getrusage(RUSAGE_SELF, &ru);
    double u = (double)ru.ru_utime.tv_sec * 1000.0 + (double)ru.ru_utime.tv_usec / 1000.0;
    double s = (double)ru.ru_stime.tv_sec * 1000.0 + (double)ru.ru_stime.tv_usec / 1000.0;
    return u + s;
}

static int cmp_double(const void *a, const void *b) {
    double da = *(const double *)a, db = *(const double *)b;
    return (da > db) - (da < db);
}

static void run_bench(const uint8_t *fileBuf, size_t fileSize,
                      int threads, int threadType, const char *modeName) {
    const AVCodec *codec = avcodec_find_decoder(AV_CODEC_ID_HEVC);
    AVCodecParserContext *parser = av_parser_init(AV_CODEC_ID_HEVC);
    AVCodecContext *ctx = avcodec_alloc_context3(codec);
    ctx->thread_count = threads;
    ctx->thread_type  = threadType;
    ctx->flags       |= AV_CODEC_FLAG_LOW_DELAY;
    ctx->flags2      |= AV_CODEC_FLAG2_FAST;

    if (avcodec_open2(ctx, codec, NULL) < 0) {
        fprintf(stderr, "Failed to open HEVC decoder (%dT %s)\n", threads, modeName);
        return;
    }

    AVFrame  *frame = av_frame_alloc();
    AVPacket *pkt   = av_packet_alloc();

    size_t maxSamples = 4096;
    double *latencies = (double *)malloc(maxSamples * sizeof(double));
    size_t framesOut = 0, corruptCount = 0;
    int width = 0, height = 0;

    double wallStart = now_ms();
    double cpuStart  = cpu_time_ms();

    const uint8_t *p = fileBuf;
    size_t rem = fileSize;
    while (rem > 0) {
        uint8_t *outData = NULL;
        int outSize = 0;
        int consumed = av_parser_parse2(parser, ctx, &outData, &outSize, p, (int)rem,
                                        AV_NOPTS_VALUE, AV_NOPTS_VALUE, 0);
        if (consumed < 0) break;
        p += consumed;
        rem -= (size_t)consumed;

        if (outSize > 0) {
            if (av_new_packet(pkt, outSize) == 0) {
                memcpy(pkt->data, outData, (size_t)outSize);
                double t0 = now_ms();
                if (avcodec_send_packet(ctx, pkt) == 0) {
                    while (avcodec_receive_frame(ctx, frame) == 0) {
                        double dt = now_ms() - t0;
                        width = frame->width;
                        height = frame->height;
                        if ((frame->flags & AV_FRAME_FLAG_CORRUPT) || frame->decode_error_flags) {
                            corruptCount++;
                        }
                        if (framesOut < maxSamples) latencies[framesOut] = dt;
                        framesOut++;
                        av_frame_unref(frame);
                    }
                }
                av_packet_unref(pkt);
            }
        }
    }

    // Flush delayed frames
    avcodec_send_packet(ctx, NULL);
    while (avcodec_receive_frame(ctx, frame) == 0) {
        framesOut++;
        av_frame_unref(frame);
    }

    double wallMs = now_ms() - wallStart;
    double cpuMs  = cpu_time_ms() - cpuStart;
    double fps    = (wallMs > 0.0) ? ((double)framesOut * 1000.0 / wallMs) : 0.0;
    double cpuPct = (wallMs > 0.0) ? (100.0 * cpuMs / wallMs) : 0.0;

    size_t n = (framesOut < maxSamples) ? framesOut : maxSamples;
    double avgMs = 0.0, p95Ms = 0.0, maxMs = 0.0;
    if (n > 0) {
        double sum = 0.0;
        for (size_t i = 0; i < n; i++) sum += latencies[i];
        qsort(latencies, n, sizeof(double), cmp_double);
        avgMs = sum / (double)n;
        p95Ms = latencies[(size_t)((n - 1) * 0.95)];
        maxMs = latencies[n - 1];
    }

    printf("| %dT | %-11s | %dx%d | %4zu | %6.1f fps | %5.2f ms | %5.2f ms | %5.2f ms | %5.1f%% | %5.1f MB | %zu |\n",
           threads, modeName, width, height, framesOut, fps, avgMs, p95Ms, maxMs,
           cpuPct, current_rss_mb(), corruptCount);

    free(latencies);
    av_packet_free(&pkt);
    av_frame_free(&frame);
    avcodec_free_context(&ctx);
    av_parser_close(parser);
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "Usage: %s <capture.h265>\n", argv[0]);
        return 1;
    }

    FILE *f = fopen(argv[1], "rb");
    if (!f) {
        perror("fopen");
        return 1;
    }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) {
        fprintf(stderr, "Empty file\n");
        fclose(f);
        return 1;
    }

    uint8_t *buf = (uint8_t *)malloc((size_t)sz + AV_INPUT_BUFFER_PADDING_SIZE);
    memset(buf + sz, 0, AV_INPUT_BUFFER_PADDING_SIZE);
    size_t rd = fread(buf, 1, (size_t)sz, f);
    fclose(f);

    printf("CineMonitor Offline HEVC A10X Benchmark | Input: %s (%.2f MB)\n",
           argv[1], (double)rd / (1024.0 * 1024.0));
    printf("| T  | Mode        | Res       | Frms | Speed      | Avg      | P95      | Max      | CPU    | RSS      | Corrupt |\n");
    printf("|----|-------------|-----------|------|------------|----------|----------|----------|--------|----------|---------|\n");

    const int threadCounts[] = {1, 2, 3, 4};
    for (int i = 0; i < 4; i++) {
        int t = threadCounts[i];
        run_bench(buf, rd, t, FF_THREAD_SLICE, "SLICE");
        run_bench(buf, rd, t, FF_THREAD_FRAME, "FRAME");
        run_bench(buf, rd, t, FF_THREAD_SLICE | FF_THREAD_FRAME, "FRAME|SLICE");
    }

    free(buf);
    return 0;
}
