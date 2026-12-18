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
        val service = serviceTypeWithDot.trimEnd('.').lowercase(Locale.ROOT)
        val out = ByteArrayOutputStream(64)
        // Header: id, flags=0, qd=1, an=0, ns=0, ar=0
        writeU16(out, transactionId and 0xFFFF)
        writeU16(out, 0)
        writeU16(out, 1)
        writeU16(out, 0)
        writeU16(out, 0)
        writeU16(out, 0)
        writeName(out, "$service.local")
        writeU16(out, TYPE_PTR)
        writeU16(out, 0x8000 or CLASS_IN) // QU bit: unicast response requested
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
        // 跳过问题区
        repeat(qd) {
            reader.name() ?: return null
            reader.u16() ?: return null
            reader.u16() ?: return null
        }
        val records = ArrayList<Record>(an + ns + ar)
        val total = an + ns + ar
        repeat(total) {
            val rec = reader.record() ?: return@repeat
            records.add(rec)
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
            if (bytes.size > 63) return
            out.write(bytes.size)
            out.write(bytes)
        }
        out.write(0)
    }

    private class Reader(private val data: ByteArray) {
        private var pos = 0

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
        fun name(): String? {
            val sb = StringBuilder()
            var cursor = pos
            var jumped = false
            var guard = 0
            var readBytes = 0
            while (true) {
                if (cursor >= data.size || guard++ > 128) return null
                val len = data[cursor].toInt() and 0xFF
                if (len == 0) {
                    if (!jumped) pos = cursor + 1
                    break
                }
                if ((len and 0xC0) == 0xC0) {
                    if (cursor + 1 >= data.size) return null
                    val ptr = ((len and 0x3F) shl 8) or (data[cursor + 1].toInt() and 0xFF)
                    if (!jumped) {
                        pos = cursor + 2
                        jumped = true
                    }
                    cursor = ptr
                    continue
                }
                if ((len and 0xC0) != 0) return null
                if (cursor + 1 + len > data.size) return null
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(data, cursor + 1, len, Charsets.UTF_8))
                cursor += 1 + len
                readBytes += 1 + len
                if (readBytes > 4096) return null
            }
            return sb.toString().trimEnd('.')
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
            var rec: Record? = null
            when (type) {
                TYPE_PTR -> {
                    val target = name()
                    rec = Record(name, type, cls, ttl, targetName = target)
                }
                TYPE_SRV -> {
                    val prio = u16() ?: return null
                    val weight = u16() ?: return null
                    val port = u16() ?: return null
                    val target = name()
                    rec = Record(
                        name, type, cls, ttl,
                        targetName = target, srvPort = port, srvPriority = prio, srvWeight = weight,
                    )
                }
                TYPE_TXT -> {
                    val entries = ArrayList<String>()
                    var p = rdStart
                    while (p < rdEnd) {
                        val l = data[p].toInt() and 0xFF
                        p++
                        if (p + l > rdEnd) break
                        entries.add(String(data, p, l, Charsets.UTF_8))
                        p += l
                    }
                    rec = Record(name, type, cls, ttl, txtEntries = entries)
                }
                TYPE_A -> {
                    if (rdlen == 4) {
                        val ip = "${data[rdStart].toInt() and 0xFF}.${data[rdStart + 1].toInt() and 0xFF}." +
                            "${data[rdStart + 2].toInt() and 0xFF}.${data[rdStart + 3].toInt() and 0xFF}"
                        rec = Record(name, type, cls, ttl, ipv4 = ip)
                    } else {
                        rec = Record(name, type, cls, ttl)
                    }
                }
                else -> rec = Record(name, type, cls, ttl)
            }
            pos = rdEnd
            return rec
        }
    }
}
