package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class MdnsPacketTest {

    private fun writeU16(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Long) {
        out.write(((v ushr 24) and 0xFF).toInt())
        out.write(((v ushr 16) and 0xFF).toInt())
        out.write(((v ushr 8) and 0xFF).toInt())
        out.write((v and 0xFF).toInt())
    }

    private fun writeName(out: ByteArrayOutputStream, name: String) {
        for (label in name.split('.')) {
            val b = label.toByteArray(Charsets.UTF_8)
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
    }

    private fun writeTxt(out: ByteArrayOutputStream, entries: List<String>) {
        for (e in entries) {
            val b = e.toByteArray(Charsets.UTF_8)
            out.write(b.size)
            out.write(b)
        }
    }

    @Test
    fun parseQueryBuild() {
        val q = MdnsPacket.buildPtrQuery("_bmd-cam-control._tcp.", 0x1234)
        assertEquals(0x12, q[0].toInt() and 0xFF)
        assertEquals(0x34, q[1].toInt() and 0xFF)
        assertEquals(0, q[2].toInt())
        assertEquals(0, q[3].toInt())
        assertEquals(1, q[5].toInt()) // QDCOUNT = 1
        val msg = MdnsPacket.parse(q)
        assertNotNull(msg)
        assertFalse(msg!!.isResponse)
        assertTrue(msg.records.isEmpty())
        // 问题区名称与类型
        val expectedName = byteArrayOf(16) + "_bmd-cam-control".toByteArray() + byteArrayOf(4) + "_tcp".toByteArray() +
            byteArrayOf(5) + "local".toByteArray() + byteArrayOf(0)
        val nameStart = 12
        for (i in expectedName.indices) assertEquals("name byte $i", expectedName[i], q[nameStart + i])
        val typeOff = nameStart + expectedName.size
        assertEquals(0, q[typeOff].toInt())
        assertEquals(12, q[typeOff + 1].toInt()) // PTR
        assertEquals(0x80, q[typeOff + 2].toInt() and 0xFF) // QU bit
        assertEquals(1, q[typeOff + 3].toInt())
    }

    @Test
    fun parsesResponseWithCompressionPointers() {
        val out = ByteArrayOutputStream()
        writeU16(out, 0) // id
        writeU16(out, 0x8400) // response + AA
        writeU16(out, 0) // qd
        writeU16(out, 3) // an: PTR + SRV + TXT
        writeU16(out, 0) // ns
        writeU16(out, 1) // ar: A

        val serviceName = "_bmd-cam-control._tcp.local"
        val instanceName = "Blackmagic Camera._bmd-cam-control._tcp.local"
        // PTR
        writeName(out, serviceName)
        writeU16(out, MdnsPacket.TYPE_PTR)
        writeU16(out, MdnsPacket.CLASS_IN)
        writeU32(out, 120)
        val ptrRdata = ByteArrayOutputStream().also { writeName(it, instanceName) }.toByteArray()
        writeU16(out, ptrRdata.size)
        val instanceOffset = out.size()
        out.write(ptrRdata)

        // SRV（name 用压缩指针指向 PTR rdata 的实例名）
        writeU16(out, 0xC000 or instanceOffset)
        writeU16(out, MdnsPacket.TYPE_SRV)
        writeU16(out, MdnsPacket.CLASS_IN)
        writeU32(out, 120)
        val srvRdata = ByteArrayOutputStream()
        writeU16(srvRdata, 0); writeU16(srvRdata, 0); writeU16(srvRdata, 2222)
        val hostname = "camera.local"
        writeName(srvRdata, hostname)
        val srvBytes = srvRdata.toByteArray()
        writeU16(out, srvBytes.size)
        val srvOffset = out.size()
        out.write(srvBytes)
        val hostOffset = srvOffset + 6

        // TXT
        writeU16(out, 0xC000 or instanceOffset)
        writeU16(out, MdnsPacket.TYPE_TXT)
        writeU16(out, MdnsPacket.CLASS_IN)
        writeU32(out, 120)
        val txt = ByteArrayOutputStream().also {
            writeTxt(it, listOf("name=Camera A", "model_name=iPhone 13", "slate_name=A"))
        }.toByteArray()
        writeU16(out, txt.size)
        out.write(txt)

        // A（name 用压缩指针指向 SRV target 主机名）
        writeU16(out, 0xC000 or hostOffset)
        writeU16(out, MdnsPacket.TYPE_A)
        writeU16(out, MdnsPacket.CLASS_IN)
        writeU32(out, 120)
        writeU16(out, 4)
        out.write(byteArrayOf(192.toByte(), 168.toByte(), 1, 50))

        val msg = MdnsPacket.parse(out.toByteArray())
        assertNotNull(msg)
        assertTrue(msg!!.isResponse)
        assertEquals(4, msg.records.size)

        val ptr = msg.records[0]
        assertEquals(serviceName, ptr.name)
        assertEquals(MdnsPacket.TYPE_PTR, ptr.type)
        assertEquals(instanceName, ptr.targetName)
        assertEquals(120L, ptr.ttl)

        val srv = msg.records[1]
        assertEquals(instanceName, srv.name)
        assertEquals(MdnsPacket.TYPE_SRV, srv.type)
        assertEquals(2222, srv.srvPort)
        assertEquals(hostname, srv.targetName)

        val txtRec = msg.records[2]
        assertEquals(instanceName, txtRec.name)
        assertEquals(listOf("name=Camera A", "model_name=iPhone 13", "slate_name=A"), txtRec.txtEntries)

        val a = msg.records[3]
        assertEquals(hostname, a.name)
        assertEquals("192.168.1.50", a.ipv4)
    }

    @Test
    fun malformedPacketsDoNotCrash() {
        assertNull(MdnsPacket.parse(ByteArray(0)))
        assertNull(MdnsPacket.parse(ByteArray(5)))
        // 头部声称 1 条记录但数据截断
        val out = ByteArrayOutputStream()
        writeU16(out, 0); writeU16(out, 0x8400); writeU16(out, 0); writeU16(out, 1); writeU16(out, 0); writeU16(out, 0)
        out.write(3)
        out.write("abc".toByteArray())
        out.write(0)
        writeU16(out, 1)
        writeU16(out, 1)
        val msg = MdnsPacket.parse(out.toByteArray())
        assertNotNull(msg)
        assertTrue(msg!!.records.isEmpty())
    }
}
