package com.dsh.cinemonitor.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** P1-7 快门连续映射/编解码向量单测（契约 §5 P1-7 / §8）。 */
class ShutterMathTest {

    private fun stateAtFps(num: Int, den: Int = 1): CameraState =
        CameraStateReducer.initialState().copy(fpsNum = num, fpsDen = den)

    @Test
    fun denominatorForAngleMatchesIPadFormulaAcrossFpsMatrix() {
        val fpsValues = listOf(
            24000 to 1001, // 23.976
            24 to 1,
            25 to 1,
            30000 to 1001, // 29.97
            30 to 1,
            50 to 1,
            60000 to 1001, // 59.94
            60 to 1,
        )
        val angles = listOf(11.25f, 45f, 90f, 144f, 172.8f, 180f, 270f, 360f)
        for ((num, den) in fpsValues) {
            val st = stateAtFps(num, den)
            val fps = num.toDouble() / den.toDouble()
            for (a in angles) {
                val expected = Math.round(360.0 * fps / a).toInt().coerceIn(st.shutterDenRange.first, st.shutterDenRange.last)
                val actual = st.shutterSpeedDenominatorForAngle(a)
                assertEquals("fps=$num/$den angle=$a", expected, actual)
                // ShutterMath 纯函数与 CameraState 一致
                assertEquals(expected, ShutterMath.denominatorForAngle(a.toDouble(), fps))
            }
        }
    }

    @Test
    fun knownAnchorValues() {
        assertEquals(48, stateAtFps(24).shutterSpeedDenominatorForAngle(180f))
        assertEquals(60, stateAtFps(30).shutterSpeedDenominatorForAngle(180f))
        assertEquals(120, stateAtFps(60).shutterSpeedDenominatorForAngle(180f))
        assertEquals(60, stateAtFps(60).shutterSpeedDenominatorForAngle(360f))
        assertEquals(1920, stateAtFps(60).shutterSpeedDenominatorForAngle(11.25f))
        assertEquals(200, stateAtFps(25).shutterSpeedDenominatorForAngle(45f))
        assertEquals(48, stateAtFps(24000, 1001).shutterSpeedDenominatorForAngle(180f))
        assertEquals(60, stateAtFps(30000, 1001).shutterSpeedDenominatorForAngle(180f))
        assertEquals(125, stateAtFps(50).shutterSpeedDenominatorForAngle(144f))
        assertEquals(125, stateAtFps(60000, 1001).shutterSpeedDenominatorForAngle(172.8f))
    }

    @Test
    fun denominatorClampsToCameraShutterRangeAndAngleBounds() {
        val st = stateAtFps(60)
        // 角度下限 1° / 上限 360°（与 iPad MAX(1,MIN(360,angle)) 一致）
        assertEquals(8000, st.shutterSpeedDenominatorForAngle(0.1f))
        assertEquals(60, st.shutterSpeedDenominatorForAngle(500f))
        // 快门范围钳制：60fps 最短 1/2000 / 最长 1/1000
        val narrow = st.copy(shutterMinDen = 1000, shutterMaxDen = 2000)
        assertEquals(1000, narrow.shutterSpeedDenominatorForAngle(360f))
        assertEquals(2000, narrow.shutterSpeedDenominatorForAngle(5f)) // 360*60/5=4320 → clamp 2000
        // 范围反向时排序
        val reversed = st.copy(shutterMinDen = 2000, shutterMaxDen = 1000)
        assertEquals(1000..2000, reversed.shutterDenRange)
        // 角度步进吸附 + clamp
        assertEquals(180.0, ShutterMath.snapAngle(179.8), 1e-9)
        assertEquals(11.25, ShutterMath.snapAngle(11.0), 1e-9)
        assertEquals(360.0, ShutterMath.snapAngle(400.0), 1e-9)
        assertEquals(11.25, ShutterMath.snapAngle(1.0), 1e-9)
    }

    @Test
    fun angleForDenInverseConversionErrorWithinOneDegree() {
        val fpsList = listOf(24.0, 25.0, 30.0, 50.0, 60.0, 23.976, 29.97, 59.94)
        val dens = listOf(24, 30, 48, 50, 60, 100, 120, 250, 500, 1000, 2000, 4000, 8000)
        for (fps in fpsList) {
            val st = stateAtFps((fps * 1000).toInt(), 1000)
            for (den in dens) {
                val rawAngle = 360.0 * fps / den
                val angle = ShutterMath.angleForDenominator(den, fps)
                assertEquals(st.shutterAngleForSpeedDenominator(den).toDouble(), angle, 1e-4)
                // 逆换算误差仅对未触及 [1°,360°] 钳制的区间成立（den < fps 时 360*25/24 = 375° 被钳到 360°）
                if (rawAngle in 11.25..360.0) {
                    val backDen = ShutterMath.denominatorForAngle(angle, fps)
                    assertTrue("fps=$fps den=$den back=$backDen", abs(backDen - den) <= maxOf(1.0, den * 0.02))
                }
            }
        }
        // 边界：den=0 → 180°；结果钳制 [1,360]
        assertEquals(180.0, ShutterMath.angleForDenominator(0, 30.0), 1e-9)
        assertEquals(360.0, ShutterMath.angleForDenominator(1, 30.0), 1e-9)
        assertEquals(1.0, ShutterMath.angleForDenominator(1_000_000, 30.0), 1e-9)
    }

    @Test
    fun frameRateZeroRejectsAngleRange() {
        val zero = stateAtFps(0, 1)
        assertEquals(0.0, zero.frameRate, 0.0)
        assertNull("frameRate<=0 时不可换算角度范围（拒绝写入）", zero.feasibleShutterAngleRange())
        // 非零帧率：24fps 范围 1/24–1/8000 → 角度 11.25°..360° 全可用
        val normal = stateAtFps(24).copy(shutterMinDen = 24, shutterMaxDen = 8000)
        val range = normal.feasibleShutterAngleRange()!!
        assertEquals(11.25f, range.start, 1e-4f)
        assertEquals(360.0f, range.endInclusive, 1e-4f)
        // 范围受快门范围约束：24fps 最快 1/100 → 角度不得小于 360*24/100 = 86.4°（最大 360°）
        val limited = normal.copy(shutterMaxDen = 100)
        val r2 = limited.feasibleShutterAngleRange()!!
        assertEquals(86.4f, r2.start, 1e-3f)
        assertEquals(360.0f, r2.endInclusive, 1e-3f)
    }

    @Test
    fun shutterEncoderVectorsMatchIPadBytes() {
        // 现有 C 生成向量（protocol_vectors.txt ENC）
        assertEquals(
            "0a120816320e0a0c08073a080802120408011030",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterSpeed(22, false, 48)),
        )
        assertEquals(
            "0a0c081732080a0608073a020801",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterSpeed(23, true, 48)),
        )
        assertEquals(
            "0a110819320d0a0b08073a0708021d00003443",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterAngle(25, false, 180.0f)),
        )
        assertEquals(
            "0a0c081a32080a0608073a020801",
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterAngle(26, true, 90.0f)),
        )
        // 角度 270.0f 编码 field3 float32（3C 43 87 00? → 270.0f = 0x43870000 → LE 00 00 87 43）
        val angle270 = ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterAngle(27, false, 270.0f))
        assertTrue(angle270, angle270.endsWith("1d00008743"))
        // Auto 两种编码器都只写 metering=AUTO
        assertEquals(
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterSpeed(28, true, 0)),
            ProtobufCodec.toHex(ProtobufCodec.encodeWriteShutterAngle(28, true, 180f)),
        )
    }
}
