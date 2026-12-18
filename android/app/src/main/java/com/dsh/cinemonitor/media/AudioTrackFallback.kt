package com.dsh.cinemonitor.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * AAudio 不可用时的兜底音频输出：低延迟 AudioTrack（ENCODING_PCM_FLOAT、48 kHz 立体声）
 * 从 native 环形缓冲拉取 PCM（增益/静音/欠载零填充由 native 完成，与 AAudio 路径一致）。
 */
internal class AudioTrackFallback {

    @Volatile
    private var running = false
    private var thread: Thread? = null
    @Volatile
    private var track: AudioTrack? = null

    val isRunning: Boolean
        get() = running

    fun start() {
        if (running) return
        running = true
        thread = Thread({ runLoop() }, "cm-audio-track").also { it.start() }
    }

    fun stop() {
        running = false
        val t = thread
        thread = null
        if (t != null) {
            try {
                t.join(500)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun runLoop() {
        val framesPerChunk = 480 // 10 ms @ 48 kHz
        val bytesPerChunk = framesPerChunk * 2 * 4
        val direct = ByteBuffer.allocateDirect(bytesPerChunk).order(ByteOrder.nativeOrder())
        var t: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                48000,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT,
            )
            val trackBuf = maxOf(minBuf, bytesPerChunk * 4)
            t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(trackBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
            track = t
            t.play()
            while (running) {
                direct.clear()
                NativeWebRtc.nativeReadAudio(direct, framesPerChunk)
                direct.limit(bytesPerChunk)
                val written = t.write(direct, bytesPerChunk, AudioTrack.WRITE_BLOCKING)
                if (written < 0) break
            }
            try {
                t.stop()
            } catch (_: Throwable) {
            }
        } catch (_: Throwable) {
        } finally {
            val local = t
            track = null
            if (local != null) {
                try {
                    local.release()
                } catch (_: Throwable) {
                }
            }
        }
    }
}
