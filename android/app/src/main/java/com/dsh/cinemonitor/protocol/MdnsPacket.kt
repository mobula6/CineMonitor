package com.dsh.cinemonitor.protocol

import java.io.ByteArrayOutputStream
import java.util.Locale

/**
 * 纯 Kotlin 的 mDNS(DNS-SD) 报文编解码（用于 `NsdManager` 失败/无响应时的组播回退发现）。
 *
 * 仅实现发现 `_bmd-cam-control._tcp` 相机所需子集：PTR / SRV / TXT / A 记录 + RFC 1035 名称压缩指针。
 * 无 Android 依赖，可在 JVM 单测中验证。
 */
object MdnsPacket {

    const val TYPE_A = 1
    const val TYPE_PTR = 12
    const val TYPE_TXT = 16
    const val TYPE_AAAA = 28
    const val TYPE_SRV = 33
    const val TYPE_ANY = 255
    const val CLASS_IN = 1

    const val MDNS_GROUP = "224.0.0.251"
    const val MDNS_PORT = 5353
    private const val MAX_RECORD_COUNT = 4096
    private const val MAX_NAME_BYTES = 4096

    data class Record(
        val name: String,
        val type: Int,
        val recordClass: Int,
        val ttl: Long,
        /** PTR 目标名 / SRV 目标主机名（小写无尾点由调用方归一化）。 */
        val targetName: String? = null,
        // SRV
        val srvPort: Int = 0,
        val srvPriority: Int = 0,
        val srvWeight: Int = 0,
        // TXT（原始 key=value 条目）
        val txtEntries: List<String> = emptyList(),
        // A
        val ipv4: String? = null,
        /** mDNS 唯一记录（SRV/TXT/A）的 cache-flush 位。 */
        val cacheFlush: Boolean = false,
    )

    data class Message(
        val id: Int,
        val flags: Int,
        val records: List<Record>,
    ) {
        val isResponse: Boolean get() = (flags and 0x8000) != 0
    }

    /** 构造 `_bmd-cam-control._tcp.local` 的 PTR 查询（QU 位置 1 请求单播响应，源端口非 5353 时也能收到应答）。 */
    fun buildPtrQuery(serviceTypeWithDot: String, transactionId: Int): ByteArray {
        val service = qualifiedServiceName(serviceTypeWithDot)
        return buildQuestionQuery(service, TYPE_PTR, transactionId, requestUnicast = true)
    }

    /**
     * 构造精确实例名的 SRV 查询（QM，transactionId=0），用于 NSD 系统缓存给出旧端口时
     * 主动刷新该服务的 SRV 记录。只查询单个已知实例，不枚举其它主机。
     */
    fun buildSrvQuery(
        instanceName: String,
        serviceTypeWithDot: String,
        transactionId: Int = 0,
    ): ByteArray {
        val instance = instanceName.trim().trimEnd('.')
        require(instance.isNotEmpty()) { "Service instance name is empty" }
        val suffix = qualifiedServiceName(serviceTypeWithDot)
        val bareService = suffix.removeSuffix(".local")
        val lower = instance.lowercase(Locale.ROOT)
        val fullName = when {
            lower.endsWith(".$suffix") -> instance
            lower.endsWith(".$bareService") -> "$instance.local"
            lower.endsWith(".local") -> instance
            else -> "$instance.$suffix"
        }
        return buildQuestionQuery(fullName, TYPE_SRV, transactionId, requestUnicast = false)
    }

    private fun qualifiedServiceName(serviceTypeWithDot: String): String {
        val service = serviceTypeWithDot.trim().trimEnd('.').lowercase(Locale.ROOT)
        return if (service.endsWith(".local")) service else "$service.local"
    }

    private fun buildQuestionQuery(
        fullName: String,
        type: Int,
        transactionId: Int,
        requestUnicast: Boolean,
    ): ByteArray {
        val out = ByteArrayOutputStream(64)
        // Header: id, flags=0, qd=1, an=0, ns=0, ar=0
        writeU16(out, transactionId and 0xFFFF)
        writeU16(out, 0)
        writeU16(out, 1)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        writeName(out, fullName)
        writeU16(out, type)
        writeU16(out, if (requestUnicast) 0x8000 or CLASS_IN else CLASS_IN)
        return out.toByteArray()
    }

    fun parse(data: ByteArray): Message? {
        if (data.size < 12) return null
        val reader = Reader(data)
        val id = reader.u16() ?: return null
        val flags = reader.u16() ?: return null
        val qd = reader.u16() ?: return null
        val an = reader.u16() ?: return null
        val ns = reader.u16() ?: return null
        val ar = reader.u16() ?: return null
        if (qd > reader.remaining() / 5) return null
        // 跳过问题区
        repeat(qd) {
            reader.name() ?: return null
            reader.u16() ?: return null
            reader.u16() ?: return null
        }
        val total = an.toLong() + ns.toLong() + ar.toLong()
        if (total > MAX_RECORD_COUNT) return null
        val records = ArrayList<Record>(total.toInt())
        repeat(total.toInt()) {
            val record = reader.record() ?: return Message(id, flags, records)
            records.add(record)
        }
        return Message(id, flags, records)
    }

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (label in name.split('.')) {
            if (label.isEmpty()) continue
            val bytes = label.toByteArray(Charsets.UTF_8)
            require(bytes.size <= 63) { "DNS label exceeds 63 bytes" }
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }

    private class Reader(private val data: ByteArray) {
        private var pos = 0

        fun remaining(): Int = data.size - pos

        fun u8(): Int? {
            if (pos >= data.size) return null
            return data[pos++].toInt() and 0xFF
        }

        fun u16(): Int? {
            val a = u8() ?: return null
            val b = u8() ?: return null
            return (a shl 8) or b
        }

        fun u32(): Long? {
            val a = u16() ?: return null
            val b = u16() ?: return null
            return ((a.toLong() shl 16) or b.toLong()) and 0xFFFFFFFFL
        }

        /** 读取可能带压缩指针的名称；保留原始大小写、去尾点。 */
        fun name(limit: Int = data.size): String? {
            if (limit > data.size || pos >= limit) return null
            val sb = StringBuilder()
            var cursor = pos
            var jumped = false
            var nextPos = pos
            var steps = 0
            var readBytes = 0
            val visitedPointers = HashSet<Int>()
            while (true) {
                if (cursor < 0 || cursor >= data.size || steps++ > 128) return null
                val len = data[cursor].toInt() and 0xFF
                if (len == 0) {
                    if (!jumped) {
                        if (cursor + 1 > limit) return null
                        nextPos = cursor + 1
                    }
                    pos = nextPos
                    return sb.toString().trimEnd('.')
                }
                if ((len and 0xC0) == 0xC0) {
                    if (cursor + 1 >= data.size) return null
                    if (!jumped && cursor + 2 > limit) return null
                    val ptr = ((len and 0x3F) shl 8) or (data[cursor + 1].toInt() and 0xFF)
                    if (ptr >= data.size) return null
                    if (!jumped) {
                        nextPos = cursor + 2
                        jumped = true
                    }
                    if (!visitedPointers.add(cursor)) return null
                    cursor = ptr
                    continue
                }
                if ((len and 0xC0) != 0) return null
                if (cursor + 1 + len > data.size) return null
                if (!jumped && cursor + 1 + len > limit) return null
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(data, cursor + 1, len, Charsets.UTF_8))
                cursor += 1 + len
                readBytes += len + 1
                if (readBytes > MAX_NAME_BYTES || sb.length > MAX_NAME_BYTES) return null
            }
        }

        fun record(): Record? {
            val name = name() ?: return null
            val type = u16() ?: return null
            val cls = u16() ?: return null
            val ttl = u32() ?: return null
            val rdlen = u16() ?: return null
            if (pos + rdlen > data.size) return null
            val rdStart = pos
            val rdEnd = pos + rdlen
            val cacheFlush = (cls and 0x8000) != 0
            val recordClass = cls
            var rec: Record? = null
            when (type) {
                TYPE_PTR -> {
                    val target = name(rdEnd) ?: return null
                    if (pos != rdEnd) return null
                    rec = Record(name, type, recordClass, ttl, targetName = target, cacheFlush = cacheFlush)
                }
                TYPE_SRV -> {
                    if (rdlen < 7) return null
                    val prio = u16() ?: return null
                    val weight = u16() ?: return null
                    val port = u16() ?: return null
                    val target = name(rdEnd) ?: return null
                    if (pos != rdEnd) return null
                    rec = Record(
                        name, type, recordClass, ttl,
                        targetName = target, srvPort = port, srvPriority = prio, srvWeight = weight,
                        cacheFlush = cacheFlush,
                    )
                }
                TYPE_TXT -> {
                    val entries = ArrayList<String>()
                    var p = rdStart
                    while (p < rdEnd) {
                        val l = data[p].toInt() and 0xFF
                        p++
                        if (p + l > rdEnd) return null
                        entries.add(String(data, p, l, Charsets.UTF_8))
                        p += l
                    }
                    rec = Record(name, type, recordClass, ttl, txtEntries = entries, cacheFlush = cacheFlush)
                }
                TYPE_A -> {
                    if (rdlen != 4) return null
                    val ip = "${data[rdStart].toInt() and 0xFF}.${data[rdStart + 1].toInt() and 0xFF}." +
                        "${data[rdStart + 2].toInt() and 0xFF}.${data[rdStart + 3].toInt() and 0xFF}"
                    rec = Record(name, type, recordClass, ttl, ipv4 = ip, cacheFlush = cacheFlush)
                }
                else -> rec = Record(name, type, recordClass, ttl, cacheFlush = cacheFlush)
            }
            pos = rdEnd
            return rec
        }
    }
}
