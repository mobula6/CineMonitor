package com.dsh.cinemonitor.render

import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/** 主渲染 Pass 的统一参数（由 [GlesMonitorRenderer.drawScene] 每帧构建）。 */
internal data class MainPassParams(
    val uvTransform: FloatArray,
    val peakingColor: FloatArray,
    val peakingThreshold: Float,
    val zebraHighThreshold: Float,
    val zebraMidThreshold: Float,
    val frameMatteOpacity: Float,
    val targetAspectRatio: Float,
    val viewportAspectRatio: Float,
    // P2-2 动效 uniform（由渲染器 RenderFxAnimator 每帧驱动；静态默认 1 = 无动效满强度）
    val peakingMix: Float = 1f,
    val reveal: Float = 1f,
    val falseColorMix: Float = 1f,
    val zebraMix: Float = 1f,
    val lutSize: Float,
    val flags: Int,
    val frameCounter: Int,
    val texelX: Float,
    val texelY: Float,
    val pixelFormat: Int,
    val viewportW: Float,
    val viewportH: Float,
    val hasVideo: Boolean,
    val sourceIsOes: Boolean,
    val oesMatrix: FloatArray?,
)

/**
 * GLES 3.0 场景资源与绘制（全部在渲染线程、EGL 上下文 current 时调用）。
 *
 * - 主 Pass：全屏四边形 + 单 Pass 融合片元着色器（平面/半平面 与 OES 两套程序）；
 * - 辅助线 Pass：像素坐标三角形 + 纯色混合；
 * - 纹理：Y 平面 R8、UV 半平面 RG8、U/V 分离 R8、3D LUT（RGBA16F，失败回退 RGBA8）、
 *   OES 外部纹理（SurfaceTexture），以及 1×1 占位纹理与 2×2×2 恒等 LUT 占位。
 */
internal class GlScene {

    private class Program(val id: Int, names: Array<String>) {
        val loc = HashMap<String, Int>(names.size * 2)
        init {
            for (n in names) loc[n] = GLES30.glGetUniformLocation(id, n)
        }
        fun u(name: String): Int = loc[name] ?: -1
    }

    private var guideProgram: Program? = null
    /** 按特性位缓存的裁剪版主着色器程序（key 见 [mainProgramKey]）。 */
    private val mainPrograms = HashMap<Int, Program>()
    private val failedProgramKeys = HashSet<Int>()

    private var quadVao = 0
    private var quadVbo = 0
    private var guideVao = 0
    private var guideVbo = 0
    private var guideVertexCount = 0

    private var dummyYTex = 0
    private var dummyCbCrTex = 0
    private var dummyUTex = 0
    private var dummyVTex = 0
    private var dummyLutTex = 0

    private var yTex = 0
    private var cbcrTex = 0
    private var uTex = 0
    private var vTex = 0
    private var texW = 0
    private var texH = 0

    private var activeLutTex = 0
    private var lutUseHalfFloat = true

    private var oesTex = 0
    var surfaceTexture: SurfaceTexture? = null
        private set

    private var yPack: ByteBuffer? = null
    private var uvPack: ByteBuffer? = null
    private var uPack: ByteBuffer? = null
    private var vPack: ByteBuffer? = null

    /** 最近一次成功上传的帧的着色器 pixelFormat（0=NV12 RG，1=YUV420P，3=NV21）。 */
    var uploadedPixelFormat: Int = 0
        private set

    var initialized: Boolean = false
        private set

    // ------------------------------------------------------------------
    // 初始化 / 销毁
    // ------------------------------------------------------------------

    /** 编译着色器、创建占位纹理与四边形 VBO。成功返回 null，失败返回错误描述。 */
    fun init(): String? {
        if (initialized) destroy()
        // 预编译最简基础程序（平面 + OES）以尽早暴露 GLSL 编译错误；带辅助特性的变体按需懒编译并缓存
        val basePlanar = getOrCreateMainProgram(0)
        if (basePlanar == null) return lastError.ifEmpty { "主着色器（平面基础路径）编译失败" }
        val baseOes = getOrCreateMainProgram(KEY_OES)
        if (baseOes == null) return lastError.ifEmpty { "主着色器（OES 基础路径）编译失败" }
        val guideId = buildProgram(MonitorShaders.GUIDE_VERTEX, MonitorShaders.GUIDE_FRAGMENT)
        if (guideId == 0) return lastError.ifEmpty { "辅助线着色器编译失败" }
        guideProgram = Program(guideId, GUIDE_UNIFORMS)

        createQuad()
        createGuideBuffers()
        createDummyTextures()
        createDummyLut()

        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) {
            destroy()
            return "GL 资源初始化失败 (0x${Integer.toHexString(err)})"
        }
        initialized = true
        return null
    }

    /** 取得（或懒编译）指定特性组合的主着色器程序。 */
    private fun getOrCreateMainProgram(key: Int): Program? {
        mainPrograms[key]?.let { return it }
        if (key in failedProgramKeys) return null
        val oes = (key and KEY_OES) != 0
        val lut = (key and KEY_LUT) != 0
        val falseColor = (key and KEY_FALSE_COLOR) != 0
        val zebra = (key and KEY_ZEBRA) != 0
        val peaking = (key and KEY_PEAKING) != 0
        val src = MonitorShaders.fragmentSource(oes, lut, falseColor, zebra, peaking)
        val id = buildProgram(MonitorShaders.MAIN_VERTEX, src)
        if (id == 0) {
            failedProgramKeys.add(key)
            return null
        }
        val p = Program(id, MAIN_UNIFORMS)
        GLES30.glUseProgram(id)
        if (oes) {
            GLES30.glUniform1i(p.u("uOesTex"), 0)
        } else {
            GLES30.glUniform1i(p.u("uYTex"), 0)
            GLES30.glUniform1i(p.u("uCbCrTex"), 1)
            GLES30.glUniform1i(p.u("uUTex"), 2)
            GLES30.glUniform1i(p.u("uVTex"), 3)
        }
        if (lut) GLES30.glUniform1i(p.u("uLutTex"), 4)
        GLES30.glUseProgram(0)
        mainPrograms[key] = p
        return p
    }

    fun destroy() {
        releaseOes()
        destroyVideoTextures()
        destroyLut()
        deleteTexture(dummyYTex); dummyYTex = 0
        deleteTexture(dummyCbCrTex); dummyCbCrTex = 0
        deleteTexture(dummyUTex); dummyUTex = 0
        deleteTexture(dummyVTex); dummyVTex = 0
        deleteTexture(dummyLutTex); dummyLutTex = 0
        if (quadVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(quadVbo), 0)
        if (quadVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(quadVao), 0)
        if (guideVbo != 0) GLES30.glDeleteBuffers(1, intArrayOf(guideVbo), 0)
        if (guideVao != 0) GLES30.glDeleteVertexArrays(1, intArrayOf(guideVao), 0)
        quadVbo = 0; quadVao = 0; guideVbo = 0; guideVao = 0; guideVertexCount = 0
        for (p in mainPrograms.values) {
            GLES30.glDeleteProgram(p.id)
        }
        mainPrograms.clear()
        failedProgramKeys.clear()
        guideProgram?.let { GLES30.glDeleteProgram(it.id) }
        guideProgram = null
        initialized = false
    }

    /** 释放瞬态视频纹理（releaseTransientResources 调用；LUT/占位纹理保留）。 */
    fun destroyVideoTextures() {
        deleteTexture(yTex); yTex = 0
        deleteTexture(cbcrTex); cbcrTex = 0
        deleteTexture(uTex); uTex = 0
        deleteTexture(vTex); vTex = 0
        texW = 0; texH = 0
    }

    // ------------------------------------------------------------------
    // 着色器与缓冲构建
    // ------------------------------------------------------------------

    private var lastError = ""

    private fun buildProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vsSrc)
        if (vs == 0) return 0
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fsSrc)
        if (fs == 0) {
            GLES30.glDeleteShader(vs)
            return 0
        }
        val prog = GLES30.glCreateProgram()
        if (prog == 0) {
            GLES30.glDeleteShader(vs); GLES30.glDeleteShader(fs)
            lastError = "glCreateProgram 失败"
            return 0
        }
        GLES30.glAttachShader(prog, vs)
        GLES30.glAttachShader(prog, fs)
        GLES30.glLinkProgram(prog)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(prog, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            lastError = "着色器链接失败：${GLES30.glGetProgramInfoLog(prog)}"
            GLES30.glDeleteProgram(prog)
            return 0
        }
        return prog
    }

    private fun compileShader(type: Int, src: String): Int {
        val sh = GLES30.glCreateShader(type)
        if (sh == 0) {
            lastError = "glCreateShader 失败"
            return 0
        }
        GLES30.glShaderSource(sh, src)
        GLES30.glCompileShader(sh)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(sh, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            lastError = "着色器编译失败：${GLES30.glGetShaderInfoLog(sh)}"
            GLES30.glDeleteShader(sh)
            return 0
        }
        return sh
    }

    private fun createQuad() {
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0); quadVao = ids[0]
        GLES30.glGenBuffers(1, ids, 0); quadVbo = ids[0]
        // 顶点：pos(x,y) + screenUV(u,v，左上原点 y 向下)
        val verts = floatArrayOf(
            -1f, 1f, 0f, 0f,   // 左上
            -1f, -1f, 0f, 1f,  // 左下
            1f, 1f, 1f, 0f,    // 右上
            1f, -1f, 1f, 1f,   // 右下
        )
        GLES30.glBindVertexArray(quadVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, FloatBuffer.wrap(verts), GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, 8)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun createGuideBuffers() {
        val ids = IntArray(1)
        GLES30.glGenVertexArrays(1, ids, 0); guideVao = ids[0]
        GLES30.glGenBuffers(1, ids, 0); guideVbo = ids[0]
        GLES30.glBindVertexArray(guideVao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, guideVbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glBindVertexArray(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    private fun createDummyTextures() {
        dummyYTex = allocTex2D(GLES30.GL_R8, 1, 1, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
        uploadSolid(dummyYTex, GLES30.GL_RED, byteArrayOf(16))
        dummyCbCrTex = allocTex2D(GLES30.GL_RG8, 1, 1, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE)
        uploadSolid(dummyCbCrTex, GLES30.GL_RG, byteArrayOf(128.toByte(), 128.toByte()))
        dummyUTex = allocTex2D(GLES30.GL_R8, 1, 1, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
        uploadSolid(dummyUTex, GLES30.GL_RED, byteArrayOf(128.toByte()))
        dummyVTex = allocTex2D(GLES30.GL_R8, 1, 1, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
        uploadSolid(dummyVTex, GLES30.GL_RED, byteArrayOf(128.toByte()))
    }

    private fun uploadSolid(tex: Int, format: Int, bytes: ByteArray) {
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        buf.put(bytes)
        buf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 1, 1, format, GLES30.GL_UNSIGNED_BYTE, buf)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    private fun createDummyLut() {
        // 2×2×2 恒等 3D LUT 占位（对齐 iOS _dummyLUTTex）
        val data = FloatArray(2 * 2 * 2 * 4)
        var i = 0
        for (b in 0..1) {
            for (g in 0..1) {
                for (r in 0..1) {
                    data[i++] = r.toFloat()
                    data[i++] = g.toFloat()
                    data[i++] = b.toFloat()
                    data[i++] = 1f
                }
            }
        }
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        dummyLutTex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, dummyLutTex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        drainGlErrors()
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, 2, 2, 2, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, FloatBuffer.wrap(data))
        lutUseHalfFloat = GLES30.glGetError() == GLES30.GL_NO_ERROR
        if (!lutUseHalfFloat) {
            // 极少数驱动不支持 RGBA16F 线性过滤时回退 RGBA8（精度 8bit，已在文档记录）
            uploadLut8(dummyLutTex, data, 2)
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
    }

    private fun uploadLut8(tex: Int, rgba: FloatArray, size: Int) {
        val n = size * size * size * 4
        val bytes = ByteArray(n)
        for (k in 0 until n) {
            val v = (rgba[k].coerceIn(0f, 1f) * 255f + 0.5f).toInt().coerceIn(0, 255)
            bytes[k] = v.toByte()
        }
        val buf = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
        buf.put(bytes); buf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8, size, size, size, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
    }

    // ------------------------------------------------------------------
    // 视频纹理与帧上传
    // ------------------------------------------------------------------

    private fun allocTex2D(internalFormat: Int, w: Int, h: Int, format: Int, type: Int): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val t = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, type, null)
        return t
    }

    private fun ensureVideoTextureSize(w: Int, h: Int) {
        if (w == texW && h == texH && yTex != 0) return
        destroyVideoTextures()
        val cw = maxOf(1, w / 2)
        val ch = maxOf(1, h / 2)
        yTex = allocTex2D(GLES30.GL_R8, w, h, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
        cbcrTex = allocTex2D(GLES30.GL_RG8, cw, ch, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE)
        uTex = allocTex2D(GLES30.GL_R8, cw, ch, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
        vTex = allocTex2D(GLES30.GL_R8, cw, ch, GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE)
        texW = w
        texH = h
    }

    private fun ensurePack(old: ByteBuffer?, need: Int): ByteBuffer {
        if (old != null && old.capacity() >= need) return old
        return ByteBuffer.allocateDirect(maxOf(need, 4096)).order(ByteOrder.nativeOrder())
    }

    /**
     * 上传一帧 YUV（无 CPU 色彩转换）。
     * 直接路径：原 ByteBuffer + GL_UNPACK_ROW_LENGTH 零拷贝上传；否则拷贝到复用的直接缓冲区再上传。
     * 成功后 [uploadedPixelFormat] 更新为该帧的着色器分量格式。
     */
    fun uploadFrame(reader: FrameReader): Boolean {
        if (!reader.isValid) return false
        ensureVideoTextureSize(reader.width, reader.height)
        drainGlErrors()
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)

        // ---- Y 平面 ----
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, yTex)
        if (reader.canUploadYDirect) {
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, reader.yRowStride)
            val dup = reader.yBuf.duplicate()
            dup.position(reader.yBase)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.width, reader.height,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, dup)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
        } else {
            val need = reader.width * reader.height
            val buf = ensurePack(yPack, need)
            yPack = buf
            reader.packY(buf)
            buf.position(0); buf.limit(need)
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.width, reader.height,
                GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, buf)
        }

        // ---- 色度平面 ----
        if (reader.interleaved) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cbcrTex)
            if (reader.canUploadChromaDirect) {
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, reader.uRowStride / 2)
                val dup = reader.uBuf.duplicate()
                dup.position(reader.uvBase)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.cw, reader.ch,
                    GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, dup)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
            } else {
                val need = reader.cw * reader.ch * 2
                val buf = ensurePack(uvPack, need)
                uvPack = buf
                reader.packChromaInterleaved(buf)
                buf.position(0); buf.limit(need)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.cw, reader.ch,
                    GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, buf)
            }
        } else {
            if (reader.canUploadChromaDirect) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, uTex)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, reader.uRowStride)
                val du = reader.uBuf.duplicate()
                du.position(reader.uBase)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.cw, reader.ch,
                    GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, du)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, vTex)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, reader.vRowStride)
                val dv = reader.vBuf.duplicate()
                dv.position(reader.vBase)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.cw, reader.ch,
                    GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, dv)
                GLES30.glPixelStorei(GLES30.GL_UNPACK_ROW_LENGTH, 0)
            } else {
                val need = reader.cw * reader.ch
                val bu = ensurePack(uPack, need)
                val bv = ensurePack(vPack, need)
                uPack = bu; vPack = bv
                reader.packChromaPlanar(bu, bv)
                bu.position(0); bu.limit(need)
                bv.position(0); bv.limit(need)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, uTex)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.cw, reader.ch,
                    GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, bu)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, vTex)
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, reader.cw, reader.ch,
                    GLES30.GL_RED, GLES30.GL_UNSIGNED_BYTE, bv)
            }
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)

        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) return false
        // 回退打包路径统一输出 (Cb, Cr) 顺序（NV12 语义），直接路径保留 NV21 由着色器 .gr 交换
        uploadedPixelFormat = if (reader.interleaved && !reader.canUploadChromaDirect) {
            FrameReader.PIXEL_FORMAT_NV12_RG
        } else {
            reader.pixelFormatForGl
        }
        return true
    }

    // ------------------------------------------------------------------
    // 3D LUT
    // ------------------------------------------------------------------

    /** 上传 3D LUT 到 GL_TEXTURE_3D；成功替换当前 LUT 并返回 true，失败保留旧 LUT 并返回 false。 */
    fun uploadLut(lut: CubeLut): Boolean {
        val n = lut.size
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val tex = ids[0]
        if (tex == 0) return false
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        drainGlErrors()
        if (lutUseHalfFloat) {
            GLES30.glTexImage3D(GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F, n, n, n, 0,
                GLES30.GL_RGBA, GLES30.GL_FLOAT, FloatBuffer.wrap(lut.rgba))
        } else {
            uploadLut8(tex, lut.rgba, n)
        }
        val err = GLES30.glGetError()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        if (err != GLES30.GL_NO_ERROR) {
            GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
            return false
        }
        if (activeLutTex != 0) deleteTexture(activeLutTex)
        activeLutTex = tex
        return true
    }

    fun destroyLut() {
        if (activeLutTex != 0) {
            deleteTexture(activeLutTex)
            activeLutTex = 0
        }
    }

    // ------------------------------------------------------------------
    // OES 外部纹理
    // ------------------------------------------------------------------

    /** 创建（或复用）OES 纹理对应的 SurfaceTexture；需在 GL 线程调用。 */
    fun createOes(widthHint: Int, heightHint: Int): SurfaceTexture? {
        releaseOes()
        if (oesTex == 0) {
            val ids = IntArray(1)
            GLES30.glGenTextures(1, ids, 0)
            oesTex = ids[0]
            if (oesTex == 0) return null
        }
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        val st = SurfaceTexture(oesTex)
        if (widthHint > 0 && heightHint > 0) st.setDefaultBufferSize(widthHint, heightHint)
        surfaceTexture = st
        return st
    }

    fun releaseOes() {
        surfaceTexture?.let {
            try { it.setOnFrameAvailableListener(null) } catch (_: Throwable) {}
            try { it.release() } catch (_: Throwable) {}
        }
        surfaceTexture = null
        if (oesTex != 0) {
            GLES30.glDeleteTextures(1, intArrayOf(oesTex), 0)
            oesTex = 0
        }
    }

    // ------------------------------------------------------------------
    // 辅助线叠层
    // ------------------------------------------------------------------

    /** 更新辅助线顶点（像素坐标 x,y 交替；GL_TRIANGLES）。空数组表示关闭叠加。 */
    fun updateGuides(vertices: FloatArray) {
        val count = vertices.size / 2
        guideVertexCount = count
        if (count == 0 || !initialized) return
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, guideVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, vertices.size * 4, FloatBuffer.wrap(vertices), GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    // ------------------------------------------------------------------
    // 绘制
    // ------------------------------------------------------------------

    fun drawMain(params: MainPassParams) {
        val useOes = params.sourceIsOes && oesTex != 0
        val lutEnabled = (params.flags and ShaderFlags.LUT) != 0
        val falseColor = (params.flags and ShaderFlags.FALSE_COLOR) != 0
        val zebra = (params.flags and (ShaderFlags.ZEBRA_HIGH or ShaderFlags.ZEBRA_MID)) != 0
        val peaking = (params.flags and ShaderFlags.PEAKING) != 0
        var key = if (useOes) KEY_OES else 0
        if (lutEnabled) key = key or KEY_LUT
        if (falseColor) key = key or KEY_FALSE_COLOR
        if (zebra && !falseColor) key = key or KEY_ZEBRA
        if (peaking) key = key or KEY_PEAKING
        val prog = getOrCreateMainProgram(key) ?: return

        // 纹理单元绑定：Y=0, CbCr=1, U=2, V=3, LUT=4；OES=0, LUT=4
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + 4)
        if (lutEnabled) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, if (activeLutTex != 0) activeLutTex else dummyLutTex)
        }

        if (useOes) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        } else {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (params.hasVideo && yTex != 0) yTex else dummyYTex)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + 1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (params.hasVideo && cbcrTex != 0) cbcrTex else dummyCbCrTex)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + 2)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (params.hasVideo && uTex != 0) uTex else dummyUTex)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + 3)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (params.hasVideo && vTex != 0) vTex else dummyVTex)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        GLES30.glUseProgram(prog.id)
        GLES30.glUniformMatrix4fv(prog.u("uUvTransform"), 1, false, params.uvTransform, 0)
        if (peaking) {
            GLES30.glUniform3f(prog.u("uPeakingColor"), params.peakingColor[0], params.peakingColor[1], params.peakingColor[2])
            GLES30.glUniform1f(prog.u("uPeakingThreshold"), params.peakingThreshold)
            GLES30.glUniform2f(prog.u("uTexelSize"), params.texelX, params.texelY)
        }
        if (zebra && !falseColor) {
            GLES30.glUniform1f(prog.u("uZebraHighThreshold"), params.zebraHighThreshold)
            GLES30.glUniform1f(prog.u("uZebraMidThreshold"), params.zebraMidThreshold)
            GLES30.glUniform1i(prog.u("uFrameCounter"), params.frameCounter)
            GLES30.glUniform2f(prog.u("uViewportSize"), params.viewportW, params.viewportH)
        }
        if (lutEnabled) {
            GLES30.glUniform1f(prog.u("uLutSize"), params.lutSize)
        }
        GLES30.glUniform1f(prog.u("uFrameMatteOpacity"), params.frameMatteOpacity)
        GLES30.glUniform1f(prog.u("uTargetAspectRatio"), params.targetAspectRatio)
        GLES30.glUniform1f(prog.u("uViewportAspectRatio"), params.viewportAspectRatio)
        GLES30.glUniform1f(prog.u("uPeakingMix"), params.peakingMix)
        GLES30.glUniform1f(prog.u("uReveal"), params.reveal)
        GLES30.glUniform1f(prog.u("uFalseColorMix"), params.falseColorMix)
        GLES30.glUniform1f(prog.u("uZebraMix"), params.zebraMix)
        GLES30.glUniform1i(prog.u("uFlags"), params.flags)
        if (useOes) {
            val m = params.oesMatrix ?: IDENTITY4
            GLES30.glUniformMatrix4fv(prog.u("uOesTransform"), 1, false, m, 0)
        } else {
            GLES30.glUniform1i(prog.u("uPixelFormat"), params.pixelFormat)
        }

        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glViewport(0, 0, params.viewportW.toInt().coerceAtLeast(1), params.viewportH.toInt().coerceAtLeast(1))
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glBindVertexArray(quadVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glBindVertexArray(0)
    }

    fun drawGuides(viewportW: Float, viewportH: Float) {
        if (guideVertexCount <= 0) return
        val prog = guideProgram ?: return
        GLES30.glUseProgram(prog.id)
        GLES30.glUniform2f(prog.u("uViewportSize"), viewportW, viewportH)
        GLES30.glUniform4f(prog.u("uColor"), RenderMath.GUIDE_R, RenderMath.GUIDE_G, RenderMath.GUIDE_B, RenderMath.GUIDE_A)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glBindVertexArray(guideVao)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, guideVertexCount)
        GLES30.glBindVertexArray(0)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glUseProgram(0)
    }

    private fun deleteTexture(tex: Int) {
        if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
    }

    /**
     * 调试用微基准：用最简纯色着色器（guideProgram）在当前帧缓冲绘制 N 次全屏四边形，
     * 返回 [提交均耗时 ms, 含 glFinish 均耗时 ms]。用于区分「驱动/填充率」与「主着色器」成本。
     */
    fun debugBenchmarkSolidQuad(
        viewportW: Float,
        viewportH: Float,
        iterations: Int,
        swapFn: (() -> Unit)? = null,
    ): DoubleArray {
        val prog = guideProgram ?: return doubleArrayOf(-1.0, -1.0, -1.0)
        val ids = IntArray(2)
        GLES30.glGenVertexArrays(1, ids, 0)
        val vao = ids[0]
        GLES30.glGenBuffers(1, ids, 0)
        val vbo = ids[0]
        val verts = floatArrayOf(
            0f, 0f, viewportW, 0f, 0f, viewportH,
            viewportW, 0f, viewportW, viewportH, 0f, viewportH,
        )
        GLES30.glBindVertexArray(vao)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, verts.size * 4, FloatBuffer.wrap(verts), GLES30.GL_STATIC_DRAW)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glUseProgram(prog.id)
        GLES30.glUniform2f(prog.u("uViewportSize"), viewportW, viewportH)
        GLES30.glUniform4f(prog.u("uColor"), 0.2f, 0.4f, 0.6f, 1f)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glViewport(0, 0, viewportW.toInt(), viewportH.toInt())
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glFinish()
        var swapNs = 0L
        val t0 = System.nanoTime()
        for (i in 0 until iterations) {
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 6)
            if (swapFn != null) {
                val s = System.nanoTime()
                swapFn()
                swapNs += System.nanoTime() - s
            }
        }
        val t1 = System.nanoTime()
        GLES30.glFinish()
        val t2 = System.nanoTime()
        GLES30.glBindVertexArray(0)
        GLES30.glDeleteBuffers(1, intArrayOf(vbo), 0)
        GLES30.glDeleteVertexArrays(1, intArrayOf(vao), 0)
        GLES30.glUseProgram(0)
        return doubleArrayOf(
            (t1 - t0) / 1e6 / iterations,
            (t2 - t0) / 1e6 / iterations,
            swapNs / 1e6 / iterations,
        )
    }

    private fun drainGlErrors() {
        var e = GLES30.glGetError()
        var guard = 0
        while (e != GLES30.GL_NO_ERROR && guard++ < 16) e = GLES30.glGetError()
    }

    companion object {
        private const val KEY_OES = 1
        private const val KEY_LUT = 2
        private const val KEY_FALSE_COLOR = 4
        private const val KEY_ZEBRA = 8
        private const val KEY_PEAKING = 16

        /** 主着色器可能出现的全部 uniform 名（不存在的 location 为 -1，glUniform* 会安全忽略）。 */
        private val MAIN_UNIFORMS = arrayOf(
            "uUvTransform", "uPeakingColor", "uPeakingThreshold", "uZebraHighThreshold", "uZebraMidThreshold",
            "uFrameMatteOpacity", "uTargetAspectRatio", "uViewportAspectRatio", "uLutSize", "uFlags",
            "uPeakingMix", "uReveal", "uFalseColorMix", "uZebraMix",
            "uFrameCounter", "uTexelSize", "uViewportSize", "uPixelFormat", "uOesTransform",
            "uYTex", "uCbCrTex", "uUTex", "uVTex", "uOesTex", "uLutTex",
        )
        private val GUIDE_UNIFORMS = arrayOf("uViewportSize", "uColor")

        private val IDENTITY4 = floatArrayOf(
            1f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f,
            0f, 0f, 1f, 0f,
            0f, 0f, 0f, 1f,
        )
    }
}
