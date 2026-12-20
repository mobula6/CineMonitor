package com.dsh.cinemonitor.media

/**
 * P2-1 解码器选择/遥测纯逻辑（无 Android 依赖，可在 JVM 单测直接覆盖）。
 *
 * - [orderCandidates]：preferred（hisi）→ 其它厂商/硬解 → google / c2.android 软解最后；
 * - [backendFlagsFor]：优先 `MediaCodecInfo.isSoftwareOnly / isHardwareAccelerated`（API 29+，由调用方查询并传入），
 *   查询失败/低版本传 null → 按解码器名回退（含 google / c2.android / sw.decoder → SOFT，其余 → HARD；
 *   空名 → NONE）。
 */
object DecoderPolicy {

    data class CodecListing(
        val name: String,
        val isEncoder: Boolean,
        val supportedMimeTypes: List<String>,
    )

    fun orderCandidates(preferred: List<String>, listings: List<CodecListing>, mime: String): List<String> {
        val hisi = ArrayList<String>()
        val others = ArrayList<String>()
        val soft = ArrayList<String>()
        for (c in listings) {
            if (c.isEncoder) continue
            if (c.supportedMimeTypes.none { it.equals(mime, ignoreCase = true) }) continue
            val n = c.name
            if (n.isEmpty()) continue
            val lower = n.lowercase()
            when {
                lower.contains("hisi") -> hisi.add(n)
                lower.startsWith("omx.google") || lower.startsWith("c2.android") -> soft.add(n)
                else -> others.add(n)
            }
        }
        val out = LinkedHashSet<String>()
        out.addAll(preferred)
        out.addAll(hisi)
        out.addAll(others)
        out.addAll(soft)
        return out.toList()
    }

    fun decodeBackendFor(
        decoderName: String,
        isSoftwareOnly: Boolean?,
        isHardwareAccelerated: Boolean?,
    ): DecodeBackend = MediaTelemetryMath.decodeBackendFor(decoderName, isSoftwareOnly, isHardwareAccelerated)

    data class BackendFlags(
        val isSoftwareOnly: Boolean,
        val isHardwareAccelerated: Boolean,
        val backend: DecodeBackend,
    )

    /** 由 codecInfo 查询结果（可为 null）与解码器名推导 Snapshot 布尔标志，确保与 [DecodeBackend] 自洽。 */
    fun backendFlagsFor(
        decoderName: String?,
        isSoftwareOnly: Boolean?,
        isHardwareAccelerated: Boolean?,
    ): BackendFlags {
        val name = decoderName ?: ""
        val backend = MediaTelemetryMath.decodeBackendFor(name, isSoftwareOnly, isHardwareAccelerated)
        return BackendFlags(
            isSoftwareOnly = backend == DecodeBackend.SOFT,
            isHardwareAccelerated = backend == DecodeBackend.HARD,
            backend = backend,
        )
    }
}

/** 从 WebRTC SDP Offer 提取视频 profile 文本（"Main" / "Main10" / "Main422-10" / "High" / ""），不猜测。 */
object SdpCodecProfile {

    private val HEVC_PROFILE_RE = Regex("profile-id\\s*=\\s*(\\d+)")
    private val H264_PROFILE_RE = Regex("profile-level-id\\s*=\\s*([0-9a-fA-F]{6})")

    fun isHevcSdp(sdp: String): Boolean {
        val lower = sdp.lowercase()
        return lower.contains("h265") || lower.contains("hevc")
    }

    fun isH264Sdp(sdp: String): Boolean {
        val lower = sdp.lowercase()
        return lower.contains("h264") || lower.contains("h.264")
    }

    /** 与协议层 StartPreview 偏好一致：同时出现时优先 H.264，其次 HEVC。 */
    fun videoProfileFromSdp(sdp: String): String {
        if (isH264Sdp(sdp)) {
            val hex = H264_PROFILE_RE.find(sdp)?.groupValues?.getOrNull(1)
            val idc = hex?.take(2)?.toIntOrNull(16)
            if (idc != null) {
                return when (idc) {
                    0x64 -> "High"
                    0x4d -> "Main"
                    else -> ""
                }
            }
        }
        if (isHevcSdp(sdp)) {
            val id = HEVC_PROFILE_RE.find(sdp)?.groupValues?.getOrNull(1)?.toIntOrNull()
            return when (id) {
                1 -> "Main"
                2 -> "Main10"
                4 -> "Main422-10"
                else -> ""
            }
        }
        return ""
    }
}
