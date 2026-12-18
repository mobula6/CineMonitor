package com.dsh.cinemonitor.media

/**
 * 纯 Kotlin 解析/计算工具（无 Android 依赖，可在 JVM 单元测试直接覆盖）。
 */
internal object NalParsing {

    class ParamSets(val vps: ByteArray?, val sps: ByteArray, val pps: ByteArray)

    /** 去除可能已有的 Annex-B 起始码，统一加 4 字节起始码 `00 00 00 01`。 */
    fun withStartCode(nal: ByteArray): ByteArray {
        var start = 0
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte()) {
            start = 4
        } else if (nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()) {
            start = 3
        }
        val bodyLen = nal.size - start
        val out = ByteArray(4 + bodyLen)
        out[3] = 1
        System.arraycopy(nal, start, out, 4, bodyLen)
        return out
    }

    fun concatAnnexB(nals: List<ByteArray>): ByteArray {
        val parts = nals.map { withStartCode(it) }
        var total = 0
        for (p in parts) total += p.size
        val out = ByteArray(total)
        var off = 0
        for (p in parts) {
            System.arraycopy(p, 0, out, off, p.size)
            off += p.size
        }
        return out
    }

    /** 扫描 Annex-B 流中的 NAL 单元（body 不含起始码）；回调返回 false 可提前停止。 */
    fun scanAnnexB(data: ByteArray, onNal: (type: Int, start: Int, end: Int) -> Boolean) {
        var i = 0
        var curStart = -1
        var curType = -1
        while (i + 2 < data.size) {
            val is3 = data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()
            val is4 = !is3 && i + 3 < data.size && data[i] == 0.toByte() && data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()
            if (is3 || is4) {
                val scLen = if (is4) 4 else 3
                if (curStart >= 0) {
                    if (!onNal(curType, curStart, i)) return
                }
                val nalStart = i + scLen
                if (nalStart >= data.size) return
                curStart = nalStart
                curType = (data[nalStart].toInt() ushr 1) and 0x3F /* HEVC nal_unit_type */
                i = nalStart + 1
            } else {
                i++
            }
        }
        if (curStart >= 0) onNal(curType, curStart, data.size)
    }

    /** 从 HEVC Annex-B AU 中提取 VPS(32)/SPS(33)/PPS(34) 原始 NAL（去掉起始码）。 */
    fun extractHevcParamSets(data: ByteArray): ParamSets? {
        var hasStartCode = false
        val limit = minOf(data.size - 2, 64)
        for (i in 0 until limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                hasStartCode = true
                break
            }
        }
        if (!hasStartCode) return null
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        scanAnnexB(data) { type, s, e ->
            when (type) {
                32 -> if (vps == null && e > s) vps = data.copyOfRange(s, e)
                33 -> if (sps == null && e > s) sps = data.copyOfRange(s, e)
                34 -> if (pps == null && e > s) pps = data.copyOfRange(s, e)
            }
            pps == null
        }
        val s = sps
        val p = pps
        return if (s != null && p != null) ParamSets(vps, s, p) else null
    }

    /** 从 H.264 AU（AVCC 4 字节长度前缀或 Annex-B）中提取 SPS(7)/PPS(8) 原始 NAL。 */
    fun extractAvcParamSets(data: ByteArray): ParamSets? {
        val annexB3 = data.size >= 3 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 1.toByte()
        val annexB4 = data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 1.toByte()
        if (annexB3 || annexB4) {
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            scanAnnexB(data) { _, s, e ->
                if (e > s) {
                    when (data[s].toInt() and 0x1F) {
                        7 -> if (sps == null) sps = data.copyOfRange(s, e)
                        8 -> if (pps == null) pps = data.copyOfRange(s, e)
                    }
                }
                pps == null
            }
            val sc = sps
            val pc = pps
            return if (sc != null && pc != null) ParamSets(null, sc, pc) else null
        }
        // AVCC: 4-byte big-endian length prefixed NAL units
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var i = 0
        while (i + 4 <= data.size) {
            val len = ((data[i].toInt() and 0xFF) shl 24) or ((data[i + 1].toInt() and 0xFF) shl 16) or
                ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF)
            if (len <= 0 || i + 4 + len > data.size) break
            val nalType = data[i + 4].toInt() and 0x1F
            if (nalType == 7 && sps == null) sps = data.copyOfRange(i + 4, i + 4 + len)
            if (nalType == 8 && pps == null) pps = data.copyOfRange(i + 4, i + 4 + len)
            i += 4 + len
        }
        val sc = sps
        val pc = pps
        return if (sc != null && pc != null) ParamSets(null, sc, pc) else null
    }
}

internal object MediaStatsMath {

    /** 1Hz 视频帧率：两次统计间隔 <=100ms 或帧数回退时返回 0。 */
    fun computeVideoFps(prevFramesOut: Long, framesOut: Long, prevMs: Long, nowMs: Long): Double {
        if (prevMs <= 0L) return 0.0
        val dtMs = nowMs - prevMs
        if (dtMs <= 100L) return 0.0
        val delta = framesOut - prevFramesOut
        if (delta <= 0L) return 0.0
        return delta * 1000.0 / dtMs
    }

    fun droppedFrames(incomplete: Long, waitingIrap: Long, backpressure: Long): Int {
        var total = 0L
        for (v in longArrayOf(incomplete, waitingIrap, backpressure)) {
            if (v <= 0L) continue
            if (v >= Int.MAX_VALUE.toLong() - total) return Int.MAX_VALUE
            total += v
        }
        return total.toInt()
    }

    fun clampToInt(v: Long): Int =
        if (v <= 0L) 0 else if (v >= Int.MAX_VALUE.toLong()) Int.MAX_VALUE else v.toInt()

    /** 与 iPad 一致的丢包百分比（seq gaps / (rx + gaps) * 100）。 */
    fun packetLossPercent(rtpPacketsRx: Long, rtpSeqGaps: Long): Double {
        val total = rtpPacketsRx + rtpSeqGaps
        return if (total > 0L) 100.0 * rtpSeqGaps.toDouble() / total.toDouble() else 0.0
    }
}
