package com.dsh.cinemonitor.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import kotlin.math.abs

class CubeLutTest {

    private fun buildCube(size: Int, fn: (r: Int, g: Int, b: Int) -> Triple<Float, Float, Float>): String {
        val sb = StringBuilder()
        sb.append("# test cube\n")
        sb.append("TITLE \"unit-test\"\n")
        sb.append("LUT_3D_SIZE $size\n")
        sb.append("DOMAIN_MIN 0.0 0.0 0.0\n")
        sb.append("DOMAIN_MAX 1.0 1.0 1.0\n")
        val denom = (size - 1).toFloat()
        for (b in 0 until size) {
            for (g in 0 until size) {
                for (r in 0 until size) {
                    val (rv, gv, bv) = fn(r, g, b)
                    sb.append(String.format(java.util.Locale.ROOT, "%.6f %.6f %.6f\n", rv, gv, bv))
                    // silence unused warning for denom in closures relying on it
                }
            }
        }
        return sb.toString()
    }

    @Test
    fun parseIdentity2() {
        val lut = CubeLut.parseText(buildCube(2) { r, g, b -> Triple(r.toFloat(), g.toFloat(), b.toFloat()) })
        assertEquals(2, lut.size)
        assertEquals(8, lut.entryCount)
        assertEquals(8 * 4, lut.rgba.size)
        // red varies fastest: entry index 0=(0,0,0), 1=(1,0,0), 2=(0,1,0), 4=(0,0,1)
        assertEquals(1f, lut.rgba[1 * 4 + 0], 0f)
        assertEquals(0f, lut.rgba[1 * 4 + 1], 0f)
        assertEquals(1f, lut.rgba[2 * 4 + 1], 0f)
        assertEquals(1f, lut.rgba[4 * 4 + 2], 0f)
        assertEquals(1f, lut.rgba[3], 0f) // alpha
        val out = FloatArray(3)
        lut.sampleReference(0f, 0f, 0f, out)
        assertArray(out, floatArrayOf(0f, 0f, 0f))
        lut.sampleReference(1f, 1f, 1f, out)
        assertArray(out, floatArrayOf(1f, 1f, 1f))
        lut.sampleReference(0.5f, 0.25f, 0.75f, out)
        assertArray(out, floatArrayOf(0.5f, 0.25f, 0.75f))
        // clamp outside [0,1]
        lut.sampleReference(-1f, 2f, 0.5f, out)
        assertArray(out, floatArrayOf(0f, 1f, 0.5f))
    }

    @Test
    fun parse17And33Identity() {
        for (n in intArrayOf(17, 33)) {
            val denom = (n - 1).toFloat()
            val lut = CubeLut.parseText(buildCube(n) { r, g, b -> Triple(r / denom, g / denom, b / denom) })
            assertEquals(n, lut.size)
            assertEquals(n * n * n, lut.entryCount)
            val out = FloatArray(3)
            // 恒等 LUT 在任意输入（三线性插值）上都还原输入值
            for ((r, g, b) in listOf(
                Triple(0.1234f, 0.5678f, 0.9012f),
                Triple(0.0f, 0.5f, 1.0f),
                Triple(0.999f, 0.001f, 0.333f),
            )) {
                lut.sampleReference(r, g, b, out)
                assertEquals(r, out[0], 1e-4f)
                assertEquals(g, out[1], 1e-4f)
                assertEquals(b, out[2], 1e-4f)
            }
        }
    }

    @Test
    fun nonIdentityChannelOrderAndTrilinear() {
        // 输出 = (r*0.5, g*0.25, b*0.75)，验证 rgb 轴顺序与三线性插值
        val n = 3
        val denom = (n - 1).toFloat()
        val lut = CubeLut.parseText(buildCube(n) { r, g, b ->
            Triple(r / denom * 0.5f, g / denom * 0.25f, b / denom * 0.75f)
        })
        val out = FloatArray(3)
        lut.sampleReference(0.5f, 0.5f, 0.5f, out)
        assertEquals(0.25f, out[0], 1e-4f)
        assertEquals(0.125f, out[1], 1e-4f)
        assertEquals(0.375f, out[2], 1e-4f)
        lut.sampleReference(1f, 0f, 0.5f, out)
        assertEquals(0.5f, out[0], 1e-4f)
        assertEquals(0f, out[1], 1e-4f)
        assertEquals(0.375f, out[2], 1e-4f)
    }

    @Test
    fun ignoresCommentsTitleDomainExtraTokensAndBom() {
        val text = "\uFEFF# comment\r\n" +
            "TITLE \"demo\"\r\n" +
            "DOMAIN_MIN 0 0 0\r\n" +
            "DOMAIN_MAX 1 1 1\r\n" +
            "LUT_3D_SIZE 2\r\n" +
            "0 0 0 0.5\r\n" + // extra token ignored
            "1 0 0\r\n" +
            "\r\n" +
            "0 1 0\r\n" +
            "1 1 0\r\n" +
            "0 0 1\r\n" +
            "1 0 1\r\n" +
            "0 1 1\r\n" +
            "1 1 1\r\n" +
            "extra trailing line ignored after full count 1 2 3\r\n"
        val lut = CubeLut.parseText(text)
        assertEquals(2, lut.size)
        assertEquals(8, lut.entryCount)
    }

    @Test
    fun dataBeforeSizeIsIgnoredLikeIos() {
        val text = "0.1 0.2 0.3\nLUT_3D_SIZE 2\n" +
            "0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1 1\n"
        val lut = CubeLut.parseText(text)
        assertEquals(2, lut.size)
        assertEquals(8, lut.entryCount)
    }

    @Test
    fun invalidMissingSize() {
        try {
            CubeLut.parseText("0 0 0\n1 0 0\n")
            fail("expected CubeLutException")
        } catch (e: CubeLutException) {
            assertTrue(e.message!!.contains("LUT_3D_SIZE"))
        }
    }

    @Test
    fun invalidSizeOutOfRange() {
        for (bad in listOf("1", "66", "abc", "-3")) {
            val text = "LUT_3D_SIZE $bad\n" + "0 0 0\n".repeat(8)
            try {
                CubeLut.parseText(text)
                fail("expected CubeLutException for size $bad")
            } catch (e: CubeLutException) {
                assertTrue(e.message!!.contains("LUT_3D_SIZE"))
            }
        }
    }

    @Test
    fun invalidEntryCountTooFew() {
        val text = "LUT_3D_SIZE 2\n" + "0 0 0\n".repeat(7)
        try {
            CubeLut.parseText(text)
            fail("expected CubeLutException")
        } catch (e: CubeLutException) {
            assertTrue(e.message!!.contains("条目数不匹配"))
            assertTrue(e.message!!.contains("期望 8"))
            assertTrue(e.message!!.contains("实际 7"))
        }
    }

    @Test
    fun malformedLineIsSkippedLikeSscanf() {
        val text = "LUT_3D_SIZE 2\n" +
            "0 0 0\n1 0 0\n0 1 0\n1 1 0\n0 0 1\n1 0 1\n0 1 1\n1 1\n" // last line only 2 floats
        try {
            CubeLut.parseText(text)
            fail("expected CubeLutException")
        } catch (e: CubeLutException) {
            assertTrue(e.message!!.contains("实际 7"))
        }
    }

    @Test
    fun parseFromFileAndMissingFile() {
        val tmp = File.createTempFile("cm_lut_test", ".cube")
        try {
            tmp.writeText(buildCube(2) { r, g, b -> Triple(r.toFloat(), g.toFloat(), b.toFloat()) })
            val lut = CubeLut.parse(tmp)
            assertEquals(2, lut.size)
            assertEquals(8, lut.entryCount)
        } finally {
            tmp.delete()
        }
        try {
            CubeLut.parse(File(tmp.parentFile, "definitely_missing_${System.nanoTime()}.cube"))
            fail("expected CubeLutException")
        } catch (e: CubeLutException) {
            assertTrue(e.message!!.contains("无法读取 LUT 文件"))
        }
    }

    @Test
    fun identityFactory() {
        val lut = CubeLut.identity(5)
        assertEquals(5, lut.size)
        assertEquals(125, lut.entryCount)
        val out = FloatArray(3)
        lut.sampleReference(0.3f, 0.6f, 0.9f, out)
        assertEquals(0.3f, out[0], 1e-4f)
        assertEquals(0.6f, out[1], 1e-4f)
        assertEquals(0.9f, out[2], 1e-4f)
        assertNotNull(lut.rgba)
        // 尺寸越界
        try {
            CubeLut.identity(1)
            fail("expected exception")
        } catch (_: Exception) {
        }
    }

    private fun assertArray(actual: FloatArray, expected: FloatArray) {
        for (i in expected.indices) {
            assertTrue("idx $i actual=${actual[i]} expected=${expected[i]}", abs(actual[i] - expected[i]) < 1e-4f)
        }
    }
}
