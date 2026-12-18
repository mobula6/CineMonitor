package com.dsh.cinemonitor.render

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStreamReader
import java.io.Reader
import java.io.StringReader
import java.security.InvalidParameterException
import kotlin.math.floor
import kotlin.math.min

/**
 * `.cube` 3D LUT 解析错误（中文 message 可直接用于 UI toast）。
 */
class CubeLutException(message: String) : Exception(message)

/**
 * 标准 Adobe `.cube` 3D LUT（17³ / 33³ 等，支持 2..65）。
 *
 * 解析规则逐条对齐 iPad 版 `CMMetalRenderer.m:428-506`（loadCubeLUTAtPath:error:）：
 * - 逐行读取，去除首尾空白；空行与 `#` 注释跳过；
 * - `LUT_3D_SIZE n`（2 <= n <= 65）确定尺寸，其后需要恰好 n³ 行 "r g b"（每行至少 3 个浮点数，多余 token 忽略）；
 * - `TITLE` / `DOMAIN_MIN` / `DOMAIN_MAX` 行跳过（与 iOS 相同，不做 domain 重映射）；
 * - `LUT_3D_SIZE` 之前的数据行、无法解析为 3 个浮点数的行被忽略（与 sscanf == 3 行为一致）；
 * - 最终条目数不足/超出（按 iOS 逻辑只读取前 n³ 条）均判为无效。
 *
 * 数据布局：`rgba` 长度为 n³×4，文件顺序即 GL 3D 纹理顺序 —— 红轴变化最快（x=r, y=g, z=b），
 * alpha 恒为 1.0f。GPU 上传见 [GlScene.uploadLut]（GL_TEXTURE_3D，RGBA16F，线性过滤）。
 */
class CubeLut private constructor(
    val size: Int,
    val rgba: FloatArray,
) {
    init {
        require(size in MIN_SIZE..MAX_SIZE) { "LUT size out of range: $size" }
        require(rgba.size == size * size * size * 4) { "LUT data size mismatch" }
    }

    val entryCount: Int get() = size * size * size

    /**
     * CPU 参考采样（三线性插值，clamp 到 [0,1]），与片元着色器 `(clamp(rgb,0,1)*(n-1)+0.5)/n`
     * + 线性过滤的数学结果一致；仅用于单测/校验，不参与渲染热路径。
     */
    fun sampleReference(r: Float, g: Float, b: Float, out: FloatArray = FloatArray(3)): FloatArray {
        val n = size
        val pr = clamp01(r) * (n - 1)
        val pg = clamp01(g) * (n - 1)
        val pb = clamp01(b) * (n - 1)
        val r0 = floor(pr).toInt().coerceIn(0, n - 1)
        val g0 = floor(pg).toInt().coerceIn(0, n - 1)
        val b0 = floor(pb).toInt().coerceIn(0, n - 1)
        val r1 = min(r0 + 1, n - 1)
        val g1 = min(g0 + 1, n - 1)
        val b1 = min(b0 + 1, n - 1)
        val fr = pr - r0
        val fg = pg - g0
        val fb = pb - b0
        out[0] = 0f; out[1] = 0f; out[2] = 0f
        for (ci in 0..2) {
            val c000 = at(r0, g0, b0, ci)
            val c100 = at(r1, g0, b0, ci)
            val c010 = at(r0, g1, b0, ci)
            val c110 = at(r1, g1, b0, ci)
            val c001 = at(r0, g0, b1, ci)
            val c101 = at(r1, g0, b1, ci)
            val c011 = at(r0, g1, b1, ci)
            val c111 = at(r1, g1, b1, ci)
            val c00 = c000 + (c100 - c000) * fr
            val c10 = c010 + (c110 - c010) * fr
            val c01 = c001 + (c101 - c001) * fr
            val c11 = c011 + (c111 - c011) * fr
            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg
            out[ci] = c0 + (c1 - c0) * fb
        }
        return out
    }

    private fun at(r: Int, g: Int, b: Int, channel: Int): Float =
        rgba[((b * size + g) * size + r) * 4 + channel]

    companion object {
        const val MIN_SIZE = 2
        const val MAX_SIZE = 65
        /** 与 iOS 一致的上限保护：> 64MB 的文件直接拒绝，避免解析 OOM。 */
        private const val MAX_FILE_BYTES = 64L * 1024 * 1024

        /** 解析 `.cube` 文件；失败抛出 [CubeLutException]（message 为简体中文原因）。 */
        @Throws(CubeLutException::class)
        fun parse(file: File): CubeLut {
            if (!file.exists() || !file.isFile) throw CubeLutException("无法读取 LUT 文件：文件不存在")
            if (file.length() > MAX_FILE_BYTES) throw CubeLutException("LUT 文件过大（超过 64 MB）")
            try {
                FileInputStream(file).use { input ->
                    return parseReader(InputStreamReader(input, Charsets.UTF_8))
                }
            } catch (e: CubeLutException) {
                throw e
            } catch (e: IOException) {
                throw CubeLutException("无法读取 LUT 文件：${e.message ?: "I/O 错误"}")
            } catch (e: SecurityException) {
                throw CubeLutException("无法读取 LUT 文件：权限不足")
            }
        }

        /** 从字符串解析（单测/内置数据用）。 */
        @Throws(CubeLutException::class)
        fun parseText(text: String): CubeLut = parseReader(StringReader(text))

        @Throws(CubeLutException::class)
        private fun parseReader(reader: Reader): CubeLut {
            var lutSize = 0
            var data: FloatArray? = null
            var expected = 0
            var entryCount = 0
            var firstLine = true
            BufferedReader(reader, 16 * 1024).use { br ->
                while (true) {
                    var line = br.readLine() ?: break
                    if (firstLine) {
                        firstLine = false
                        // 容忍 UTF-8 BOM（iOS 未处理；仅放宽，不影响标准文件）
                        if (line.isNotEmpty() && line[0] == '\uFEFF') line = line.substring(1)
                    }
                    line = line.trim()
                    if (line.isEmpty() || line.startsWith("#")) continue

                    if (line.startsWith("LUT_3D_SIZE")) {
                        val token = line.substring(11).trim().split(WHITESPACE, limit = 2).firstOrNull()
                        val parsed = token?.toIntOrNull()
                        if (parsed != null && parsed in MIN_SIZE..MAX_SIZE) {
                            lutSize = parsed
                            expected = lutSize * lutSize * lutSize
                            data = FloatArray(expected * 4)
                        }
                        continue
                    }
                    if (line.startsWith("TITLE") || line.startsWith("DOMAIN_MIN") || line.startsWith("DOMAIN_MAX")) {
                        continue
                    }
                    if (lutSize > 0 && entryCount < expected) {
                        val arr = data!!
                        val tokens = line.split(WHITESPACE)
                        if (tokens.size >= 3) {
                            val r = tokens[0].toFloatOrNull()
                            val g = tokens[1].toFloatOrNull()
                            val b = tokens[2].toFloatOrNull()
                            if (r != null && g != null && b != null && r.isFinite() && g.isFinite() && b.isFinite()) {
                                val base = entryCount * 4
                                arr[base] = r
                                arr[base + 1] = g
                                arr[base + 2] = b
                                arr[base + 3] = 1.0f
                                entryCount++
                            }
                        }
                    }
                }
            }
            if (lutSize < MIN_SIZE) {
                throw CubeLutException("无效的 .cube 文件：缺少有效的 LUT_3D_SIZE（支持 2–65）")
            }
            if (entryCount != expected) {
                throw CubeLutException("无效的 .cube 文件：3D LUT 条目数不匹配（期望 $expected，实际 $entryCount）")
            }
            return CubeLut(lutSize, data!!)
        }

        private val WHITESPACE = Regex("\\s+")

        /** 恒等 3D LUT（尺寸 2..65），用于单测与 2×2×2 占位纹理之外的校验。 */
        fun identity(size: Int = 2): CubeLut {
            if (size !in MIN_SIZE..MAX_SIZE) throw InvalidParameterException("size out of range: $size")
            val n = size
            val arr = FloatArray(n * n * n * 4)
            val denom = (n - 1).toFloat()
            var idx = 0
            for (b in 0 until n) {
                for (g in 0 until n) {
                    for (r in 0 until n) {
                        arr[idx++] = r / denom
                        arr[idx++] = g / denom
                        arr[idx++] = b / denom
                        arr[idx++] = 1.0f
                    }
                }
            }
            return CubeLut(n, arr)
        }

        private fun clamp01(v: Float): Float = if (v < 0f) 0f else if (v > 1f) 1f else v
    }
}
