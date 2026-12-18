package com.dsh.cinemonitor.protocol

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/**
 * Blackmagic Camera Remote Protocol v5.0 认证与 WebSocket 信令 JSON 构造
 * （对齐 iPad 版 `CMRemoteAuth.m` / `CMRemoteController.m` 的 hello/conn/sdp_answer/ice_candidate/bye_message）。
 *
 * - 盐值（协议固定常量，非密钥）：SALT1=`0e7b97a67bd5d0ed`，SALT2=`55813b6755c037b1`
 * - `inner = SHA256(UTF8(pin) || SALT1)`
 * - `password = hex(SHA256(nonce64B || inner || SALT2))`（64 个字节的 nonce，128 个十六进制字符）
 *
 * 安全说明：PIN 仅在此处参与内存哈希计算；本类不落盘、不打印 PIN 或哈希。
 * PIN 的安全存储由设置模块 `PinStore`（AndroidKeyStore AES-256-GCM）负责，由 App 在连接时传入
 * [ConnectionRequest]，协议层不持有任何永久 PIN 存储。
 */
object RemoteAuth {

    const val PROTO_MAJOR = ProtocolEngine.PROTO_MAJOR
    const val PROTO_MINOR = ProtocolEngine.PROTO_MINOR

    /** 与 `kEmptySDPAnswer` / `probe_bmd.py` 完全一致的最小空 SDP Answer。 */
    const val EMPTY_SDP_ANSWER = "v=0\r\no=- 1 0 IN IP4 0.0.0.0\r\ns=-\r\nt=0 0\r\na=group:BUNDLE\r\n"

    private val SALT1 = byteArrayOf(
        0x0e, 0x7b, 0x97.toByte(), 0xa6.toByte(), 0x7b, 0xd5.toByte(), 0xd0.toByte(), 0xed.toByte(),
    )
    private val SALT2 = byteArrayOf(
        0x55, 0x81.toByte(), 0x3b, 0x67, 0x55, 0xc0.toByte(), 0x37, 0xb1.toByte(),
    )

    private val HEX = "0123456789abcdef".toCharArray()
    private val secureRandom = SecureRandom()

    fun hexStringFromBytes(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(out)
    }

    /** 严格十六进制解析（同 `CMRemoteAuth dataFromHexString:`：奇数长度/非法字符返回 null）。 */
    fun dataFromHexString(hex: String): ByteArray? {
        val len = hex.length
        if (len == 0 || len % 2 != 0) return null
        val out = ByteArray(len / 2)
        for (i in out.indices) {
            val hi = hexVal(hex[i * 2])
            val lo = hexVal(hex[i * 2 + 1])
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /** 生成 32 字节密码学随机数并编码为 64 个小写十六进制字符（nonce256 = 64 字节 = 128 hex）。 */
    fun generateClientNonceHex(): String {
        val nonce = ByteArray(32)
        secureRandom.nextBytes(nonce)
        return hexStringFromBytes(nonce)
    }

    /**
     * 计算 `conn_request.password`：
     * `hex(SHA256(nonce64B || SHA256(UTF8(pin) || SALT1) || SALT2))`。
     * `nonceHex` 必须是 128 个合法十六进制字符（64 字节），否则返回 null（对应错误码 -102）。
     */
    fun passwordHashForPIN(pin: String, nonceHex: String?): String? {
        if (nonceHex == null) return null
        val nonceData = dataFromHexString(nonceHex) ?: return null
        if (nonceData.size != 64) return null
        val pinData = pin.toByteArray(Charsets.UTF_8)

        val innerDigest = MessageDigest.getInstance("SHA-256")
        innerDigest.update(pinData)
        innerDigest.update(SALT1)
        val inner = innerDigest.digest()

        val outerDigest = MessageDigest.getInstance("SHA-256")
        outerDigest.update(nonceData)
        outerDigest.update(inner)
        outerDigest.update(SALT2)
        val outer = outerDigest.digest()
        return hexStringFromBytes(outer)
    }

    /**
     * 构造 `hello_request.data.info`（字段顺序与 `CMRemoteAuth participantInfoWithUUID:...` 一致）。
     * `model_name` 缺省 `iPad Pro`，`device_name` 缺省 `CineMonitor`，`slate_name` 为空时回退 `device_name`。
     */
    fun participantInfo(
        uuid: String,
        deviceName: String?,
        modelName: String?,
        slateName: String?,
    ): Map<String, Any> {
        val dev = deviceName ?: "CineMonitor"
        val slate = if (!slateName.isNullOrEmpty()) slateName else dev
        val info = LinkedHashMap<String, Any>()
        info["uuid"] = uuid
        info["model_name"] = modelName ?: "iPad Pro"
        info["device_name"] = dev
        info["slate_name"] = slate
        info["proto_major"] = PROTO_MAJOR
        info["proto_minor"] = PROTO_MINOR
        return info
    }

    /** `{"type":"hello_request","data":{"info":{...},"nonce":"<64 hex>"}}`。 */
    fun helloRequestJson(info: Map<String, Any>, clientNonceHex: String): String {
        val data = LinkedHashMap<String, Any>()
        data["info"] = info
        data["nonce"] = clientNonceHex
        val msg = LinkedHashMap<String, Any>()
        msg["type"] = "hello_request"
        msg["data"] = data
        return MiniJson.serialize(msg)
    }

    /** `{"type":"conn_request","data":{"password":"<64 hex>"}}`。 */
    fun connRequestJson(passwordHash: String): String {
        val data = LinkedHashMap<String, Any>()
        data["password"] = passwordHash
        val msg = LinkedHashMap<String, Any>()
        msg["type"] = "conn_request"
        msg["data"] = data
        return MiniJson.serialize(msg)
    }

    /** `{"type":"sdp_answer","data":{"value":"<answer>"}}`。 */
    fun sdpAnswerJson(sdpAnswer: String): String {
        val data = LinkedHashMap<String, Any>()
        data["value"] = sdpAnswer
        val msg = LinkedHashMap<String, Any>()
        msg["type"] = "sdp_answer"
        msg["data"] = data
        return MiniJson.serialize(msg)
    }

    /** `{"type":"ice_candidate","data":{"value":"<candidate>"}}`。 */
    fun iceCandidateJson(candidateSdp: String): String {
        val data = LinkedHashMap<String, Any>()
        data["value"] = candidateSdp
        val msg = LinkedHashMap<String, Any>()
        msg["type"] = "ice_candidate"
        msg["data"] = data
        return MiniJson.serialize(msg)
    }

    /** `{"type":"bye_message","data":{"reason":"app_suspended"}}`。 */
    fun byeMessageJson(): String {
        val data = LinkedHashMap<String, Any>()
        data["reason"] = "app_suspended"
        val msg = LinkedHashMap<String, Any>()
        msg["type"] = "bye_message"
        msg["data"] = data
        return MiniJson.serialize(msg)
    }

    /** 生成与 iOS `NSUUID UUIDString` 同格式的大写 UUID 字符串。 */
    fun generateControllerUuid(): String = java.util.UUID.randomUUID().toString().uppercase(Locale.ROOT)
}
