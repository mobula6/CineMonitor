package com.dsh.cinemonitor.probe

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import com.dsh.cinemonitor.media.DecodedVideoFrame
import com.dsh.cinemonitor.media.FrameFormat
import com.dsh.cinemonitor.media.VideoFrame
import com.dsh.cinemonitor.render.ColorMath
import com.dsh.cinemonitor.render.FrameGuideAspect
import com.dsh.cinemonitor.render.GlesMonitorRenderer
import com.dsh.cinemonitor.render.MonitorRenderer
import com.dsh.cinemonitor.render.PeakingColor
import com.dsh.cinemonitor.render.PeakingSensitivity
import com.dsh.cinemonitor.render.RenderConfig
import com.dsh.cinemonitor.render.RenderModule
import com.dsh.cinemonitor.render.ScopeMode
import com.dsh.cinemonitor.render.VideoRotation
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 真机渲染探针：以 400×300 SurfaceView + 合成 YUV 帧驱动真实 GlesMonitorRenderer，
 * 通过 internal debugCaptureFrame（glReadPixels）逐像素断言，并把关键画面保存 PNG。
 */
class ProbeActivity : Activity(), SurfaceHolder.Callback, MonitorRenderer.Listener {

    private lateinit var renderer: GlesMonitorRenderer
    private lateinit var surfaceView: SurfaceView
    private var currentSurface: Surface? = null

    // ---- Listener state（主线程回调写入）----
    @Volatile private var histEvents = 0
    @Volatile private var waveEvents = 0
    @Volatile private var lastHist: IntArray? = null
    @Volatile private var lastWave: IntArray? = null
    @Volatile private var histOnMain = true
    @Volatile private var waveOnMain = true
    @Volatile private var lutFailMsg: String? = null
    @Volatile private var stateEvents = 0
    @Volatile private var lastStateReady = false
    @Volatile private var lastStateError: String? = null

    private val lines = ArrayList<String>()
    private var pass = 0
    private var fail = 0
    private var capW = 0
    private var capH = 0
    private var runnerStarted = false
    @Volatile private var surfaceResized = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        renderer = RenderModule.createRenderer(this) as GlesMonitorRenderer
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        surfaceView = SurfaceView(this)
        surfaceView.holder.setFixedSize(CAP_W, CAP_H)
        surfaceView.holder.addCallback(this)
        val lp = FrameLayout.LayoutParams(CAP_W, CAP_H, Gravity.CENTER)
        root.addView(surfaceView, lp)
        setContentView(root)
    }

    override fun onDestroy() {
        try { renderer.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    // ---- MonitorRenderer.Listener ----
    override fun onHistogramUpdated(bins: IntArray) {
        histOnMain = histOnMain && (Looper.myLooper() == Looper.getMainLooper())
        lastHist = bins
        histEvents++
    }

    override fun onWaveformUpdated(grid: IntArray) {
        waveOnMain = waveOnMain && (Looper.myLooper() == Looper.getMainLooper())
        lastWave = grid
        waveEvents++
    }

    override fun onLutLoadFailed(message: String) {
        lutFailMsg = message
    }

    override fun onRendererStateChanged(ready: Boolean, error: String?) {
        stateEvents++
        lastStateReady = ready
        lastStateError = error
        Log.i(TAG, "onRendererStateChanged ready=$ready error=$error")
    }

    // ---- SurfaceHolder.Callback ----
    override fun surfaceCreated(holder: SurfaceHolder) {}

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        currentSurface = holder.surface
        if (!runnerStarted) {
            runnerStarted = true
            renderer.attachSurface(holder.surface, width, height)
            val t = HandlerThread("probe-runner").apply { start() }
            Handler(t.looper).post { runAll() }
        } else {
            surfaceResized = true
            renderer.attachSurface(holder.surface, width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        renderer.detachSurface()
    }

    // ==================================================================
    // 工具
    // ==================================================================

    private fun log(msg: String) {
        Log.i(TAG, msg)
        synchronized(lines) { lines.add(msg) }
    }

    private fun pass(name: String) {
        pass++
        log("PASS $name")
    }

    private fun fail(name: String, msg: String) {
        fail++
        log("FAIL $name: $msg")
    }

    private fun test(name: String, body: () -> Unit) {
        try {
            body()
            pass(name)
        } catch (t: Throwable) {
            fail(name, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun requireTrue(cond: Boolean, msg: String) {
        if (!cond) throw AssertionError(msg)
    }

    private fun rgbOf(y: Int, cb: Int, cr: Int, fullRange: Boolean): IntArray {
        val out = FloatArray(3)
        ColorMath.yuvToRgb(y / 255f, cb / 255f, cr / 255f, fullRange, out)
        return intArrayOf((out[0] * 255f).roundToInt(), (out[1] * 255f).roundToInt(), (out[2] * 255f).roundToInt())
    }

    private fun makePlanar(
        w: Int, h: Int,
        yFn: (Int, Int) -> Int,
        cbFn: (Int, Int) -> Int = { _, _ -> 128 },
        crFn: (Int, Int) -> Int = { _, _ -> 128 },
        onRelease: (() -> Unit)? = null,
    ): DecodedVideoFrame {
        val cw = w / 2
        val ch = h / 2
        val y = ByteBuffer.allocateDirect(w * h)
        for (yy in 0 until h) for (xx in 0 until w) y.put(yy * w + xx, yFn(xx, yy).toByte())
        y.position(0); y.limit(w * h)
        val u = ByteBuffer.allocateDirect(cw * ch)
        val v = ByteBuffer.allocateDirect(cw * ch)
        for (yy in 0 until ch) for (xx in 0 until cw) {
            u.put(yy * cw + xx, cbFn(xx, yy).toByte())
            v.put(yy * cw + xx, crFn(xx, yy).toByte())
        }
        u.position(0); u.limit(cw * ch)
        v.position(0); v.limit(cw * ch)
        return DecodedVideoFrame(
            width = w, height = h, format = FrameFormat.YUV420_PLANAR,
            y = y, yRowStride = w,
            u = u, uRowStride = cw, uPixelStride = 1,
            v = v, vRowStride = cw, vPixelStride = 1,
            onRelease = onRelease,
        )
    }

    private fun makeSemiPlanar(w: Int, h: Int, yVal: Int, cb: Int, cr: Int, nv21: Boolean): DecodedVideoFrame {
        val cw = w / 2
        val ch = h / 2
        val y = ByteBuffer.allocateDirect(w * h)
        for (i in 0 until w * h) y.put(i, yVal.toByte())
        y.position(0); y.limit(w * h)
        val uv = ByteBuffer.allocateDirect(cw * ch * 2)
        for (i in 0 until cw * ch) {
            uv.put(i * 2, (if (nv21) cr else cb).toByte())
            uv.put(i * 2 + 1, (if (nv21) cb else cr).toByte())
        }
        uv.position(0); uv.limit(cw * ch * 2)
        return DecodedVideoFrame(
            width = w, height = h, format = if (nv21) FrameFormat.NV21 else FrameFormat.NV12,
            y = y, yRowStride = w,
            u = uv, uRowStride = cw * 2, uPixelStride = 2,
            v = uv, vRowStride = cw * 2, vPixelStride = 2,
        )
    }

    private fun solid(yVal: Int): DecodedVideoFrame = makePlanar(CAP_W, CAP_H, { _, _ -> yVal })

    private fun push(config: RenderConfig, frame: VideoFrame?, settleMs: Long = 70) {
        renderer.applyConfig(config)
        if (frame != null) renderer.onVideoFrame(frame)
        Thread.sleep(settleMs)
    }

    private fun capture(): IntArray {
        val latch = CountDownLatch(1)
        val ref = AtomicReference<IntArray?>()
        val wRef = AtomicInteger(0)
        val hRef = AtomicInteger(0)
        renderer.debugCaptureFrame { pixels, w, h ->
            ref.set(pixels)
            wRef.set(w)
            hRef.set(h)
            latch.countDown()
        }
        if (!latch.await(3, TimeUnit.SECONDS)) throw AssertionError("capture timeout")
        val p = ref.get() ?: throw AssertionError("capture returned null")
        capW = wRef.get()
        capH = hRef.get()
        return p
    }

    private fun px(p: IntArray, x: Int, y: Int): IntArray {
        val v = p[y * capW + x]
        return intArrayOf((v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
    }

    private fun near(name: String, p: IntArray, x: Int, y: Int, e: IntArray, tol: Int = 3) {
        val c = px(p, x, y)
        if (abs(c[0] - e[0]) > tol || abs(c[1] - e[1]) > tol || abs(c[2] - e[2]) > tol) {
            throw AssertionError("$name: ($x,$y) got=(${c[0]},${c[1]},${c[2]}) expected=(${e[0]},${e[1]},${e[2]}) tol=$tol")
        }
    }

    private fun savePng(name: String, pixels: IntArray) {
        try {
            val bmp = Bitmap.createBitmap(pixels, capW, capH, Bitmap.Config.ARGB_8888)
            val dir = File(getExternalFilesDir(null), "captures").apply { mkdirs() }
            File(dir, "$name.png").outputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bmp.recycle()
        } catch (t: Throwable) {
            log("WARN savePng $name failed: ${t.message}")
        }
    }

    private fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return true
            Thread.sleep(5)
        }
        return cond()
    }

    // ==================================================================
    // 测试用例
    // ==================================================================

    private fun runAll() {
        try {
            if (!waitUntil(3000) { renderer.isReady }) throw AssertionError("renderer not ready")
            Thread.sleep(150)
            requireTrue(!renderer.debugIsGuideOverlayInGl(), "GL guide overlay must default to false (UI overlay owns guides)")
            renderer.setGuideOverlayInGl(true)
            Thread.sleep(80)
            requireTrue(renderer.debugIsGuideOverlayInGl(), "setGuideOverlayInGl(true) failed")
            log("=== probe start @ ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())} ===")
            testStandby()
            testYuvLimitedFullPlanar()
            testNv12Nv21()
            testFalseColor()
            testZebra()
            testPeaking()
            testLut()
            testMatteAndGuides()
            testTransform()
            testSignalLost()
            testScopes()
            testLifecycleAndStats()
            testOes()
            testPerf1080p()
            log("=== SUMMARY pass=$pass fail=$fail ===")
        } catch (t: Throwable) {
            fail("probe-runner", "${t.javaClass.simpleName}: ${t.message}")
            log("=== SUMMARY pass=$pass fail=$fail ===")
        } finally {
            try {
                val f = File(getExternalFilesDir(null), "probe_result.txt")
                f.writeText(lines.joinToString("\n"))
                log("result file: ${f.absolutePath}")
            } catch (t: Throwable) {
                log("WARN write result failed: ${t.message}")
            }
        }
    }

    private fun testStandby() = test("standby_pattern+aspectfit") {
        push(RenderConfig.DEFAULT, null)
        renderer.resetVideoFrame()
        Thread.sleep(80)
        val p = capture()
        requireTrue(capW == CAP_W && capH == CAP_H, "capture size ${capW}x$capH")
        savePng("01_standby", p)
        // 默认 16:9 视频在 4:3 视口：fitY=1.3333，上下黑边
        near("standby bar0", p, 20, 100, intArrayOf(71, 71, 71), 3)
        near("standby bar1", p, 100, 100, intArrayOf(71, 71, 10), 3)
        near("standby midband", p, 200, 208, intArrayOf(18, 19, 22), 3)
        near("standby ramp", p, 200, 228, intArrayOf(28, 28, 28), 3)
        near("standby outside", p, 200, 10, intArrayOf(0, 0, 0), 2)
    }

    private fun testYuvLimitedFullPlanar() = test("yuv_limited_full_chroma_planar") {
        push(RenderConfig.DEFAULT, solid(235))
        var p = capture()
        savePng("02_white_limited", p)
        near("limited white", p, 200, 150, intArrayOf(255, 255, 255), 2)

        push(RenderConfig.DEFAULT, solid(16))
        p = capture()
        near("limited black", p, 200, 150, intArrayOf(0, 0, 0), 2)

        val expLimited = rgbOf(126, 100, 200, false)
        push(RenderConfig.DEFAULT, makePlanar(CAP_W, CAP_H, { _, _ -> 126 }, { _, _ -> 100 }, { _, _ -> 200 }))
        p = capture()
        savePng("03_chroma_limited", p)
        near("chroma limited center", p, 200, 150, expLimited, 3)
        near("chroma limited corner", p, 5, 5, expLimited, 3)
        log("  chroma limited expected=${expLimited.contentToString()}")

        val expFull = rgbOf(126, 100, 200, true)
        push(RenderConfig.DEFAULT.copy(isFullRangeYuv = true), makePlanar(CAP_W, CAP_H, { _, _ -> 126 }, { _, _ -> 100 }, { _, _ -> 200 }))
        p = capture()
        near("chroma full center", p, 200, 150, expFull, 3)
        log("  chroma full expected=${expFull.contentToString()}")
        requireTrue(expLimited[0] != expFull[0], "limited/full should differ")
    }

    private fun testNv12Nv21() = test("nv12_nv21_semiplanar") {
        val exp = rgbOf(126, 90, 240, false)
        push(RenderConfig.DEFAULT, makeSemiPlanar(CAP_W, CAP_H, 126, 90, 240, nv21 = false))
        var p = capture()
        savePng("04_nv12", p)
        near("nv12 center", p, 200, 150, exp, 3)
        near("nv12 corner", p, 10, 10, exp, 3)

        push(RenderConfig.DEFAULT, makeSemiPlanar(CAP_W, CAP_H, 126, 90, 240, nv21 = true))
        p = capture()
        savePng("05_nv21", p)
        near("nv21 center", p, 200, 150, exp, 3)
        near("nv21 corner", p, 10, 10, exp, 3)
    }

    private fun testFalseColor() = test("false_color_bands") {
        val cfg = RenderConfig.DEFAULT.copy(falseColorEnabled = true)
        data class Case(val y: Int, val exp: IntArray, val label: String)
        val cases = listOf(
            Case(18, intArrayOf(82, 0, 140), "purple<2.5IRE"),
            Case(104, intArrayOf(38, 199, 64), "green_midgray"),
            Case(136, intArrayOf(242, 140, 173), "pink_skin"),
            Case(233, intArrayOf(242, 26, 26), "red_clipped"),
        )
        for (c in cases) {
            push(cfg, solid(c.y))
            val p = capture()
            if (c.label == "green_midgray") savePng("06_false_color_green", p)
            near("falsecolor ${c.label}", p, 200, 150, c.exp, 4)
            near("falsecolor ${c.label} corner", p, 20, 20, c.exp, 4)
        }
    }

    private fun testZebra() = test("zebra_high_and_mid") {
        // 高阈值斑马：白场（limited Y=235 → luma≈1.0）
        push(RenderConfig.DEFAULT.copy(zebraEnabled = true, zebraHighThreshold = 0.95f), solid(235))
        var p = capture()
        savePng("07_zebra_high", p)
        // 预测条纹：dark iff ((x + y + 1 + counter) & 15) < 5（左上原点坐标换算）
        var bestPhase = -1
        for (phase in 0 until 16) {
            var ok = true
            var y = 0
            outer@ while (y < capH && ok) {
                var x = 0
                while (x < capW) {
                    val v = p[y * capW + x]
                    val lum = ((v shr 16) and 0xFF)
                    val dark = lum < 140
                    val predDark = (((x + y + 1 + phase) and 15) < 5)
                    if (dark != predDark) { ok = false; break@outer }
                    x += 5
                }
                y += 5
            }
            if (ok) { bestPhase = phase; break }
        }
        requireTrue(bestPhase in 0..15, "zebra diagonal pattern not matched for any phase")
        log("  zebra high phase=$bestPhase")
        // 统计条纹占比 ≈ 5/16
        var darkCount = 0
        var total = 0
        for (i in p.indices) {
            val r = (p[i] shr 16) and 0xFF
            if (r < 140) darkCount++
            total++
        }
        val frac = darkCount.toFloat() / total
        requireTrue(frac in 0.27f..0.36f, "zebra dark fraction=$frac (expect ~0.3125)")
        // 颜色：mix(white, 0.04, 0.82) ≈ 0.2128 → 54
        var foundDark = false
        for (i in p.indices) {
            val r = (p[i] shr 16) and 0xFF
            if (r < 140) {
                near("zebra dark color", p, i % capW, i / capW, intArrayOf(54, 54, 54), 4)
                foundDark = true
                break
            }
        }
        requireTrue(foundDark, "no dark stripe found")

        // 中阈值斑马：Y=169 → luma≈0.6986（|luma-0.70|<=0.025）
        push(
            RenderConfig.DEFAULT.copy(zebraEnabled = true, zebraMidEnabled = true, zebraHighThreshold = 0.95f, zebraMidThreshold = 0.70f),
            solid(169),
        )
        p = capture()
        savePng("08_zebra_mid", p)
        val bg = rgbOf(169, 128, 128, false)
        val expStripe = intArrayOf(
            ((bg[0] / 255f) * 0.35f + 0.95f * 0.65f).times(255).roundToInt(),
            ((bg[1] / 255f) * 0.35f + 0.85f * 0.65f).times(255).roundToInt(),
            ((bg[2] / 255f) * 0.35f + 0.20f * 0.65f).times(255).roundToInt(),
        )
        var stripeCount = 0
        for (i in p.indices) {
            val r = (p[i] shr 16) and 0xFF
            val g = (p[i] shr 8) and 0xFF
            val b = p[i] and 0xFF
            val diff = abs(r - bg[0]) + abs(g - bg[1]) + abs(b - bg[2])
            if (diff > 30) {
                stripeCount++
                if (stripeCount == 1) near("zebra mid stripe color", p, i % capW, i / capW, expStripe, 6)
            }
        }
        val midFrac = stripeCount.toFloat() / total
        requireTrue(midFrac in 0.27f..0.36f, "mid zebra fraction=$midFrac (expect ~0.3125)")
        log("  zebra mid bg=${bg.contentToString()} stripe=${expStripe.contentToString()} frac=$midFrac")
    }

    private fun testPeaking() = test("peaking_sobel_colors_mono") {
        // 左半 Y=40，右半 Y=200（有限范围），垂直阶跃边
        fun edgeFrame(l: Int, r: Int) = makePlanar(CAP_W, CAP_H, { x, _ -> if (x < 200) l else r })
        val baseCfg = RenderConfig.DEFAULT.copy(peakingEnabled = true, peakingColor = PeakingColor.RED, peakingSensitivity = PeakingSensitivity.MEDIUM)
        push(baseCfg, edgeFrame(40, 200))
        var p = capture()
        savePng("09_peaking_red", p)
        val leftGray = rgbOf(40, 128, 128, false)
        val rightGray = rgbOf(200, 128, 128, false)
        near("peaking far-left", p, 100, 150, leftGray, 4)
        near("peaking far-right", p, 300, 150, rightGray, 4)
        near("peaking edge x=200", p, 200, 150, intArrayOf(255, 37, 33), 6)
        near("peaking edge x=199", p, 199, 150, intArrayOf(255, 37, 33), 6)
        log("  peaking gray left=${leftGray.contentToString()} right=${rightGray.contentToString()}")

        // GREEN
        push(baseCfg.copy(peakingColor = PeakingColor.GREEN), edgeFrame(40, 200))
        p = capture()
        savePng("10_peaking_green", p)
        near("peaking green edge", p, 200, 150, intArrayOf(34, 218, 94), 6)

        // 单色底
        push(baseCfg.copy(peakingMonoBackground = true), edgeFrame(40, 200))
        p = capture()
        savePng("11_peaking_mono", p)
        val lumaL = ColorMath.luma709(leftGray[0] / 255f, leftGray[1] / 255f, leftGray[2] / 255f)
        val lumaR = ColorMath.luma709(rightGray[0] / 255f, rightGray[1] / 255f, rightGray[2] / 255f)
        near("peaking mono left", p, 100, 150, intArrayOf((lumaL * 0.42f * 255f).roundToInt(), (lumaL * 0.42f * 255f).roundToInt(), (lumaL * 0.42f * 255f).roundToInt()), 4)
        near("peaking mono right", p, 300, 150, intArrayOf((lumaR * 0.42f * 255f).roundToInt(), (lumaR * 0.42f * 255f).roundToInt(), (lumaR * 0.42f * 255f).roundToInt()), 4)
        near("peaking mono edge", p, 200, 150, intArrayOf(255, 37, 33), 6)

        // 弱边缘 + LOW 灵敏度：threshold=0.55 → 部分混合
        val weakCfg = baseCfg.copy(peakingSensitivity = PeakingSensitivity.LOW)
        push(weakCfg, edgeFrame(100, 150))
        p = capture()
        val bg = rgbOf(150, 128, 128, false)
        val delta = (150f - 100f) / 255f
        val edgeVal = 4f * delta // Sobel 每侧权重和 = 1+2+1 = 4
        val strength = ((edgeVal - 0.55f) * 3f).coerceIn(0f, 1f)
        val expMix = intArrayOf(
            (bg[0] + (255 - bg[0]) * strength).roundToInt(),
            (bg[1] + (37 - bg[1]) * strength).roundToInt(),
            (bg[2] + (33 - bg[2]) * strength).roundToInt(),
        )
        log("  peaking weak edgeVal=$edgeVal strength=$strength bg=${bg.contentToString()} exp=${expMix.contentToString()}")
        near("peaking LOW weak edge", p, 200, 150, expMix, 10)
    }

    private fun writeCube(file: File, size: Int, fn: (Int, Int, Int) -> Triple<Float, Float, Float>) {
        val denom = (size - 1).toFloat()
        file.bufferedWriter().use { w ->
            w.write("TITLE \"probe\"\n")
            w.write("LUT_3D_SIZE $size\n")
            for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                val (rv, gv, bv) = fn(r, g, b)
                w.write(String.format(Locale.ROOT, "%.6f %.6f %.6f\n", rv / denom, gv / denom, bv / denom))
            }
        }
    }

    private fun testLut() = test("lut_cube_parse_upload_render") {
        val dir = File(filesDir, "probe_luts").apply { mkdirs() }
        val swap = File(dir, "probe_swap.cube")
        // 交换 R/B：输出=(b, g, r)
        writeCube(swap, 2) { r, g, b -> Triple(b.toFloat(), g.toFloat(), r.toFloat()) }
        val handle = renderer
        requireTrue(handle.loadCubeLutFile("probe_swap.cube", swap), "loadCubeLutFile(swap) returned false")
        requireTrue(waitUntil(1500) { renderer.loadedLutName == "probe_swap" }, "loadedLutName=${renderer.loadedLutName}")
        log("  swap LUT loaded: ${renderer.loadedLutName}")

        val orig = rgbOf(100, 80, 170, true)
        val swapped = intArrayOf(orig[2], orig[1], orig[0])
        val frameCfg = RenderConfig.DEFAULT.copy(isFullRangeYuv = true)
        val frameFn = { makePlanar(CAP_W, CAP_H, { _, _ -> 100 }, { _, _ -> 80 }, { _, _ -> 170 }) }

        push(frameCfg.copy(lutEnabled = true), frameFn())
        var p = capture()
        savePng("12_lut_swap", p)
        near("lut swap", p, 200, 150, swapped, 3)
        log("  orig=${orig.contentToString()} swapped=${swapped.contentToString()}")

        push(frameCfg.copy(lutEnabled = false), frameFn())
        p = capture()
        near("lut disabled passthrough", p, 200, 150, orig, 3)

        val ident = File(dir, "probe_ident17.cube")
        writeCube(ident, 17) { r, g, b -> Triple(r.toFloat(), g.toFloat(), b.toFloat()) }
        requireTrue(renderer.loadCubeLutFile("probe_ident17.cube", ident), "loadCubeLutFile(ident17) returned false")
        requireTrue(waitUntil(2000) { renderer.loadedLutName == "probe_ident17" }, "ident17 not loaded: ${renderer.loadedLutName}")
        push(frameCfg.copy(lutEnabled = true), frameFn())
        p = capture()
        near("lut identity17", p, 200, 150, orig, 3)

        // 畸形文件
        val bad = File(dir, "bad.cube")
        bad.writeText("not a lut file\n1 2 3\n")
        lutFailMsg = null
        requireTrue(!renderer.loadCubeLutFile("bad.cube", bad), "bad cube should fail")
        requireTrue(waitUntil(800) { lutFailMsg != null }, "onLutLoadFailed not called")
        log("  bad LUT message: $lutFailMsg")
        requireTrue(lutFailMsg!!.contains("LUT"), "unexpected message $lutFailMsg")
        requireTrue(renderer.loadedLutName == "probe_ident17", "loadedLutName changed after failed load: ${renderer.loadedLutName}")

        renderer.clearLut()
        requireTrue(waitUntil(800) { renderer.loadedLutName == null }, "clearLut did not clear name")
        push(frameCfg.copy(lutEnabled = true), frameFn())
        p = capture()
        near("lut cleared still enabled flag → passthrough", p, 200, 150, orig, 3)
    }

    private fun testMatteAndGuides() = test("matte_and_guides_overlay") {
        // 白场 + 2.00 画幅遮罩 0.5
        val whiteCfg = RenderConfig.DEFAULT.copy(frameGuideAspect = FrameGuideAspect.RATIO_200, frameMatteOpacity = 0.5f)
        push(whiteCfg, solid(235))
        var p = capture()
        savePng("13_matte_200", p)
        near("matte center", p, 200, 150, intArrayOf(255, 255, 255), 2)
        near("matte outside top", p, 200, 20, intArrayOf(127, 127, 127), 3)
        near("matte outside bottom", p, 200, 280, intArrayOf(127, 127, 127), 3)
        // 2.00 在 4:3 视口：h=200 → 边界 y=50,250，guide 线叠在白底上（亮白）
        var lineTop = 0
        for (y in 47..53) {
            val c = px(p, 100, y)
            if (c[0] in 240..252 && c[1] in 240..253) lineTop++
        }
        requireTrue(lineTop in 1..3, "frame guide top line not found near y=50 (found $lineTop)")

        // opacity=0：遮罩关闭但辅助线仍在（iOS 行为）
        push(whiteCfg.copy(frameMatteOpacity = 0f), solid(235))
        p = capture()
        near("matte opacity0 outside", p, 200, 20, intArrayOf(255, 255, 255), 2)

        // 黑场 + 全部辅助线
        val allCfg = RenderConfig.DEFAULT.copy(
            frameGuideAspect = FrameGuideAspect.RATIO_200, frameMatteOpacity = 0.5f,
            ruleOfThirdsEnabled = true, centerCrossEnabled = true, safeAreaEnabled = true,
        )
        push(allCfg, solid(16))
        p = capture()
        savePng("14_guides_all", p)
        val guide = intArrayOf((0.949f * 0.55f * 255f).roundToInt(), (0.9569f * 0.55f * 255f).roundToInt(), (0.9686f * 0.55f * 255f).roundToInt())
        log("  guide expected=${guide.contentToString()}")
        near("guide clean area", p, 190, 130, intArrayOf(0, 0, 0), 2)
        // 三分线 x≈133.33 (px 132,133)
        var found = false
        for (x in 131..135) if (abs(px(p, x, 150)[0] - guide[0]) <= 6) found = true
        requireTrue(found, "thirds vertical x≈133 not found")
        found = false
        for (y in 98..102) if (abs(px(p, 50, y)[0] - guide[0]) <= 6) found = true
        requireTrue(found, "thirds horizontal y=100 not found")
        // 中心十字
        near("center cross center", p, 200, 150, guide, 6)
        near("center cross arm", p, 215, 150, guide, 6)
        near("center cross vertical", p, 200, 140, guide, 6)
        // 安全框 x=20
        found = false
        for (x in 18..22) if (abs(px(p, x, 150)[0] - guide[0]) <= 6) found = true
        requireTrue(found, "safe area x=20 not found")
        // 画幅框 y=50
        found = false
        for (y in 48..52) if (abs(px(p, 100, y)[0] - guide[0]) <= 6) found = true
        requireTrue(found, "frame guide y=50 not found")
    }

    private fun testTransform() = test("transform_mirror_flip_rot180_zoom_pan") {
        // 左右分半：左 Y=40(暗≈28)，右 Y=235(白 255)
        val lr = { makePlanar(CAP_W, CAP_H, { x, _ -> if (x < 200) 40 else 235 }) }
        push(RenderConfig.DEFAULT, lr())
        var p = capture()
        near("base left", p, 50, 150, intArrayOf(28, 28, 28), 4)
        near("base right", p, 350, 150, intArrayOf(255, 255, 255), 2)

        push(RenderConfig.DEFAULT.copy(mirrorHorizontal = true), lr())
        p = capture()
        savePng("15_mirror", p)
        near("mirror left", p, 50, 150, intArrayOf(255, 255, 255), 2)
        near("mirror right", p, 350, 150, intArrayOf(28, 28, 28), 4)

        push(RenderConfig.DEFAULT.copy(rotation = VideoRotation.ROTATION_180), lr())
        p = capture()
        near("rot180 left", p, 50, 150, intArrayOf(255, 255, 255), 2)
        near("rot180 right", p, 350, 150, intArrayOf(28, 28, 28), 4)

        // 上下分半
        val tb = { makePlanar(CAP_W, CAP_H, { _, y -> if (y < 150) 40 else 235 }) }
        push(RenderConfig.DEFAULT, tb())
        p = capture()
        near("tb top", p, 200, 50, intArrayOf(28, 28, 28), 4)
        near("tb bottom", p, 200, 250, intArrayOf(255, 255, 255), 2)
        push(RenderConfig.DEFAULT.copy(flipVertical = true), tb())
        p = capture()
        savePng("16_flipv", p)
        near("flip top", p, 200, 50, intArrayOf(255, 255, 255), 2)
        near("flip bottom", p, 200, 250, intArrayOf(28, 28, 28), 4)

        // 监看放大 2x + 平移
        push(RenderConfig.DEFAULT.copy(zoomScale = 2f, panOffsetX = 0.15f), lr())
        p = capture()
        savePng("17_zoom2_pan", p)
        near("zoom2 pan left-dark", p, 50, 150, intArrayOf(28, 28, 28), 4)
        near("zoom2 pan mid-white", p, 150, 150, intArrayOf(255, 255, 255), 2)
    }

    private fun testSignalLost() = test("signal_lost_dim") {
        push(RenderConfig.DEFAULT, solid(235))
        var p = capture()
        near("normal white", p, 200, 150, intArrayOf(255, 255, 255), 2)
        push(RenderConfig.DEFAULT.copy(isSignalLost = true), solid(235))
        p = capture()
        savePng("18_signal_lost", p)
        near("signal lost dim", p, 200, 150, intArrayOf(166, 166, 166), 3)
    }

    private fun testScopes() = test("scopes_histogram_waveform_30hz") {
        histEvents = 0; waveEvents = 0; lastHist = null; lastWave = null
        // 直方图：400×300 → 100×75 = 7500 采样点，全白（limited Y=235）
        push(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.HISTOGRAM_LUMA), solid(235), 180)
        requireTrue(waitUntil(1500) { histEvents > 0 && lastHist != null }, "no histogram callback")
        val bins = lastHist!!
        requireTrue(bins.size == 1024, "hist size ${bins.size}")
        nearInt("hist R255", bins[255], 7500)
        nearInt("hist G255", bins[256 + 255], 7500)
        nearInt("hist B255", bins[512 + 255], 7500)
        nearInt("hist L255", bins[768 + 255], 7500)
        nearInt("hist total", bins.sum(), 7500 * 4)
        requireTrue(histOnMain, "histogram callback not on main thread")

        // 波形：Y=126 limited → luma=0.50228 → row 64
        waveEvents = 0; lastWave = null
        push(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.WAVEFORM_LUMA), solid(126), 180)
        requireTrue(waitUntil(1500) { waveEvents > 0 && lastWave != null }, "no waveform callback")
        val grid = lastWave!!
        requireTrue(grid.size == 32768, "wave grid size ${grid.size}")
        val expected = IntArray(32768)
        for (px in 0 until CAP_W step 4) {
            val col = minOf((px * 256) / CAP_W, 255)
            expected[64 * 256 + col] += 75
        }
        for (i in 0 until 32768) {
            if (expected[i] != grid[i]) throw AssertionError("wave grid mismatch at $i: expected=${expected[i]} actual=${grid[i]}")
        }
        requireTrue(waveOnMain, "waveform callback not on main thread")

        // 30Hz 节流：连续推 4 帧（无间隔）事件数应显著小于帧数
        waveEvents = 0
        renderer.applyConfig(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.WAVEFORM_LUMA))
        for (k in 0 until 4) renderer.onVideoFrame(solid(100))
        Thread.sleep(60)
        val evAfterBurst = waveEvents
        log("  scope burst events=$evAfterBurst (4 frames)")
        requireTrue(evAfterBurst in 1..3, "expected 1..3 scope callbacks for burst, got $evAfterBurst")
        Thread.sleep(60)
        waveEvents = 0
        renderer.onVideoFrame(solid(100))
        Thread.sleep(120)
        requireTrue(waveEvents >= 1, "no waveform callback after interval")

        // OFF 不再回调
        renderer.applyConfig(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.OFF))
        Thread.sleep(60)
        waveEvents = 0; histEvents = 0
        renderer.onVideoFrame(solid(100))
        Thread.sleep(120)
        requireTrue(waveEvents == 0 && histEvents == 0, "scope callbacks while OFF: h=$histEvents w=$waveEvents")
    }

    private fun nearInt(name: String, actual: Int, expected: Int) {
        requireTrue(actual == expected, "$name: actual=$actual expected=$expected")
    }

    private fun testLifecycleAndStats() = test("lifecycle_transient_reattach_stats") {
        push(RenderConfig.DEFAULT, solid(235))
        capture()
        val st = renderer.stats()
        log("  stats: frames=${st.framesRendered} last=${"%.2f".format(Locale.ROOT, st.lastRenderMs)}ms avg=${"%.2f".format(Locale.ROOT, st.avgRenderMs)}ms ready=${st.isReady}")
        requireTrue(st.isReady, "stats.isReady false")
        requireTrue(st.framesRendered > 0, "framesRendered == 0")
        requireTrue(st.avgRenderMs > 0.0 && st.avgRenderMs < 100.0, "avgRenderMs=${st.avgRenderMs}")
        requireTrue(stateEvents > 0 && lastStateReady, "ready state callback missing: events=$stateEvents ready=$lastStateReady err=$lastStateError")

        // releaseTransientResources：释放 EGLSurface 与视频纹理，保留线程/LUT/配置
        renderer.releaseTransientResources()
        requireTrue(waitUntil(1000) { !renderer.debugIsSurfaceAttached() }, "surface still attached after releaseTransientResources")
        val surf = currentSurface ?: throw AssertionError("no surface ref")
        // 重新 attach：应回到待机彩条（帧缓存已释放）
        renderer.attachSurface(surf, CAP_W, CAP_H)
        Thread.sleep(150)
        var p = capture()
        near("after transient reattach standby", p, 20, 100, intArrayOf(71, 71, 71), 3)

        // detachSurface → 不再渲染，capture 返回 null
        renderer.detachSurface()
        Thread.sleep(80)
        requireTrue(!renderer.debugIsSurfaceAttached(), "still attached after detachSurface")
        val latch = CountDownLatch(1)
        val ref = AtomicReference<IntArray?>()
        renderer.debugCaptureFrame { pixels, _, _ -> ref.set(pixels); latch.countDown() }
        requireTrue(latch.await(1, TimeUnit.SECONDS) && ref.get() == null, "capture after detach should be null")

        // detach 后 onVideoFrame 必须立刻 release
        val released = AtomicBoolean(false)
        val f = makePlanar(CAP_W, CAP_H, { _, _ -> 100 }, onRelease = { released.set(true) })
        renderer.onVideoFrame(f)
        requireTrue(released.get(), "frame not released while detached")

        // 重新 attach → 正常显示新帧
        renderer.attachSurface(surf, CAP_W, CAP_H)
        Thread.sleep(100)
        push(RenderConfig.DEFAULT, solid(235))
        p = capture()
        near("after reattach white", p, 200, 150, intArrayOf(255, 255, 255), 2)

        // 重复 detach/attach 幂等
        renderer.detachSurface()
        renderer.detachSurface()
        Thread.sleep(40)
        renderer.releaseTransientResources()
        renderer.releaseTransientResources()
        Thread.sleep(40)
        renderer.attachSurface(surf, CAP_W, CAP_H)
        Thread.sleep(120)
        p = capture()
        near("after double lifecycle standby", p, 20, 100, intArrayOf(71, 71, 71), 3)

        // updateSurfaceSize 改变视口（质量冒烟）
        renderer.updateSurfaceSize(CAP_W, CAP_H)
        Thread.sleep(60)
        capture()

        // 交互 tick 冒烟：setInteractive(true) 连续重绘后帧计数增长
        val f0 = renderer.stats().framesRendered
        renderer.setInteractive(true)
        Thread.sleep(260)
        renderer.setInteractive(false)
        Thread.sleep(50)
        val f1 = renderer.stats().framesRendered
        log("  interactive frames delta=${f1 - f0} in ~260ms")
        requireTrue(f1 - f0 >= 5, "interactive tick too slow: ${f1 - f0} frames")
    }

    private fun testOes() = test("oes_external_texture_optional") {
        val surf = renderer.createVideoSurface(CAP_W, CAP_H)
        requireTrue(surf != null, "createVideoSurface returned null")
        try {
            var drew = false
            try {
                val canvas: Canvas? = surf!!.lockCanvas(null)
                if (canvas != null) {
                    canvas.drawColor(Color.rgb(255, 0, 0))
                    surf.unlockCanvasAndPost(canvas)
                    drew = true
                }
            } catch (t: Throwable) {
                log("  OES canvas draw failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            requireTrue(drew, "could not draw into OES Surface via Canvas")
            renderer.updateExternalVideoSize(CAP_W, CAP_H)
            renderer.applyConfig(RenderConfig.DEFAULT)
            Thread.sleep(300)
            renderer.renderCurrentFrame()
            Thread.sleep(150)
            val p = capture()
            savePng("19_oes_red", p)
            near("oes red center", p, 200, 150, intArrayOf(255, 0, 0), 12)
            near("oes red corner", p, 20, 20, intArrayOf(255, 0, 0), 12)
        } finally {
            renderer.releaseVideoSurface()
            surf?.release()
        }
    }

    private fun resizeSurface(w: Int, h: Int) {
        runOnUiThread {
            surfaceView.holder.setFixedSize(w, h)
            surfaceView.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            surfaceView.requestLayout()
        }
    }

    /** 1080p 输入帧在 800×600 Surface 上的上传/渲染/示波器耗时（统计口径：不含 swap 等待）。 */
    private fun testPerf1080p() = test("perf_1080p_input_800x600_surface") {
        // 1) 放大 Surface 到 800×600（触发 surfaceChanged → attachSurface）
        surfaceResized = false
        resizeSurface(800, 600)
        requireTrue(waitUntil(2500) { surfaceResized }, "surface resize to 800x600 not delivered")
        Thread.sleep(200)
        // 预热一帧并确认捕获尺寸
        val frame = makePlanar(1920, 1080, { x, y -> (x * 7 + y * 3) % 256 })
        push(RenderConfig.DEFAULT, frame, 150)
        capture()
        requireTrue(capW == 800 && capH == 600, "resized capture=${capW}x$capH")

        // 2) 无示波器：约 60fps 节奏连续 120 帧 1080p YUV420P
        val s0 = renderer.stats()
        var callNs = 0L
        var pushes = 0
        var upMs = 0.0; var drMs = 0.0; var swMs = 0.0; var samples = 0
        val tStart = System.nanoTime()
        while (System.nanoTime() - tStart < 2_000_000_000L && pushes < 120) {
            val a = System.nanoTime()
            renderer.onVideoFrame(frame)
            callNs += System.nanoTime() - a
            pushes++
            val d = renderer.debugPerfSnapshot()
            upMs += d[1]; drMs += d[2]; swMs += d[3]; samples++
            Thread.sleep(8)
        }
        Thread.sleep(120)
        val s1 = renderer.stats()
        val frames1 = s1.framesRendered - s0.framesRendered
        val callUs = if (pushes > 0) (callNs / pushes) / 1000.0 else -1.0
        val n = samples.coerceAtLeast(1)
        log("  perf[no scope] pushes=$pushes framesRendered=$frames1 last=${"%.2f".format(Locale.ROOT, s1.lastRenderMs)}ms avg=${"%.2f".format(Locale.ROOT, s1.avgRenderMs)}ms onVideoFrame=${"%.1f".format(Locale.ROOT, callUs)}us/frame | breakdown upload=${"%.2f".format(Locale.ROOT, upMs / n)} draw=${"%.2f".format(Locale.ROOT, drMs / n)} swap=${"%.2f".format(Locale.ROOT, swMs / n)}")
        requireTrue(frames1 > 30, "too few frames rendered: $frames1")

        // 2b) 真实渲染成本（无 swap 节流）：按配置逐项基准（800×600 视口 + 1080p 纹理）
        fun benchConfig(label: String, cfg: RenderConfig) {
            renderer.applyConfig(cfg)
            Thread.sleep(60)
            val b = renderer.debugBenchmarkMainPass(40)
            log("  bench[${label}] submit=${"%.2f".format(Locale.ROOT, b[0])}ms/frame finish=${"%.2f".format(Locale.ROOT, b[1])}ms/frame")
        }
        benchConfig("base", RenderConfig.DEFAULT)
        benchConfig("peaking_red_medium", RenderConfig.DEFAULT.copy(peakingEnabled = true))
        benchConfig("false_color", RenderConfig.DEFAULT.copy(falseColorEnabled = true))
        benchConfig("zebra_high_mid", RenderConfig.DEFAULT.copy(zebraEnabled = true, zebraMidEnabled = true))
        benchConfig("guides_matte", RenderConfig.DEFAULT.copy(frameGuideAspect = FrameGuideAspect.RATIO_239, ruleOfThirdsEnabled = true, centerCrossEnabled = true, safeAreaEnabled = true))
        benchConfig("peaking+zebra+guides", RenderConfig.DEFAULT.copy(peakingEnabled = true, zebraEnabled = true, frameGuideAspect = FrameGuideAspect.RATIO_200, ruleOfThirdsEnabled = true))
        val perfLut = File(filesDir, "perf_ident17.cube")
        writeCube(perfLut, 17) { r, g, b -> Triple(r.toFloat(), g.toFloat(), b.toFloat()) }
        renderer.loadCubeLutFile("perf_ident17.cube", perfLut)
        waitUntil(1500) { renderer.loadedLutName == "perf_ident17" }
        benchConfig("lut17_enabled", RenderConfig.DEFAULT.copy(lutEnabled = true))
        renderer.clearLut()
        Thread.sleep(80)
        renderer.applyConfig(RenderConfig.DEFAULT)
        Thread.sleep(60)

        // 3) 开启亮度波形示波器（CPU 4×4，30Hz 节流）
        waveEvents = 0
        renderer.applyConfig(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.WAVEFORM_LUMA))
        val s2 = renderer.stats()
        val t2 = System.nanoTime()
        var pushes2 = 0
        var up2 = 0.0; var dr2 = 0.0; var n2 = 0
        while (System.nanoTime() - t2 < 2_000_000_000L && pushes2 < 120) {
            renderer.onVideoFrame(frame)
            pushes2++
            val d = renderer.debugPerfSnapshot()
            up2 += d[1]; dr2 += d[2]; n2++
            Thread.sleep(8)
        }
        Thread.sleep(150)
        val s3 = renderer.stats()
        val frames2 = s3.framesRendered - s2.framesRendered
        val nn2 = n2.coerceAtLeast(1)
        log("  perf[waveform] pushes=$pushes2 framesRendered=$frames2 last=${"%.2f".format(Locale.ROOT, s3.lastRenderMs)}ms avg=${"%.2f".format(Locale.ROOT, s3.avgRenderMs)}ms waveCallbacks=$waveEvents | avg upload=${"%.2f".format(Locale.ROOT, up2 / nn2)} draw=${"%.2f".format(Locale.ROOT, dr2 / nn2)}")
        requireTrue(waveEvents >= 12, "waveform callbacks too few: $waveEvents (expect ~20-30/s)")
        val wb = renderer.debugBenchmarkMainPass(30)
        log("  bench[waveform] submit=${"%.2f".format(Locale.ROOT, wb[0])}ms/frame finish=${"%.2f".format(Locale.ROOT, wb[1])}ms/frame")

        // 4) 直方图（RGB 模式同样走 histogram 回调）
        renderer.applyConfig(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.HISTOGRAM_RGB))
        histEvents = 0; lastHist = null
        val t3 = System.nanoTime()
        while (System.nanoTime() - t3 < 1_200_000_000L) {
            renderer.onVideoFrame(frame)
            Thread.sleep(8)
        }
        Thread.sleep(150)
        log("  perf[histogram_rgb] histCallbacks=$histEvents lastSum=${lastHist?.sum() ?: -1}")
        requireTrue(histEvents >= 5, "histogram callbacks too few: $histEvents")
        requireTrue((lastHist?.sum() ?: 0) == 4 * 480 * 270, "histogram total != 4*129600")
        val hb = renderer.debugBenchmarkMainPass(30)
        log("  bench[histogram_rgb] submit=${"%.2f".format(Locale.ROOT, hb[0])}ms/frame finish=${"%.2f".format(Locale.ROOT, hb[1])}ms/frame")
        renderer.applyConfig(RenderConfig.DEFAULT.copy(scopeMode = ScopeMode.OFF))

        // 5) 固定 3 秒窗口的 1080p 输入 → 800×600 输出实际帧率（含 vsync/BufferQueue 节流）
        Thread.sleep(120)
        val f0 = renderer.stats().framesRendered
        val tw0 = System.nanoTime()
        var pushes3 = 0
        while (System.nanoTime() - tw0 < 3_000_000_000L) {
            renderer.onVideoFrame(frame)
            pushes3++
            Thread.sleep(11)
        }
        val windowSec = (System.nanoTime() - tw0) / 1e9
        Thread.sleep(120)
        val f1 = renderer.stats().framesRendered
        val fps = (f1 - f0) / windowSec
        log("  perf[fixed 3s window] pushes=$pushes3 framesRendered=${f1 - f0} fps=${"%.1f".format(Locale.ROOT, fps)} window=${"%.2f".format(Locale.ROOT, windowSec)}s statsAvg=${"%.2f".format(Locale.ROOT, renderer.stats().avgRenderMs)}ms")
        requireTrue(fps >= 50.0, "fps below 50: $fps")

        // 6) 60Hz 节奏（17ms 推帧）2 秒：验证无积压时 stats.avgRenderMs 反映真实单帧耗时
        Thread.sleep(150)
        val p0 = renderer.stats().framesRendered
        val tp0 = System.nanoTime()
        var pushes4 = 0
        while (System.nanoTime() - tp0 < 2_000_000_000L) {
            renderer.onVideoFrame(frame)
            pushes4++
            Thread.sleep(17)
        }
        val pacedSec = (System.nanoTime() - tp0) / 1e9
        Thread.sleep(120)
        val ps = renderer.stats()
        val pacedFps = (ps.framesRendered - p0) / pacedSec
        log("  perf[paced 60Hz window] pushes=$pushes4 framesRendered=${ps.framesRendered - p0} fps=${"%.1f".format(Locale.ROOT, pacedFps)} statsAvg=${"%.2f".format(Locale.ROOT, ps.avgRenderMs)}ms statsLast=${"%.2f".format(Locale.ROOT, ps.lastRenderMs)}ms")
        requireTrue(pacedFps >= 45.0, "paced fps too low: $pacedFps")
        requireTrue(ps.avgRenderMs < 8.0, "paced stats avg too high: ${ps.avgRenderMs}ms")

        // 7) 真实视口尺寸（1392×784 = 696×392dp @2x）基准与帧率
        surfaceResized = false
        resizeSurface(1392, 784)
        requireTrue(waitUntil(2500) { surfaceResized }, "surface resize to 1392x784 not delivered")
        Thread.sleep(250)
        push(RenderConfig.DEFAULT, frame, 200)
        capture()
        requireTrue(capW == 1392 && capH == 784, "real-viewport capture=${capW}x$capH")
        benchConfig("real1392x784_base", RenderConfig.DEFAULT)
        benchConfig("real1392x784_peaking", RenderConfig.DEFAULT.copy(peakingEnabled = true))
        benchConfig("real1392x784_false_color", RenderConfig.DEFAULT.copy(falseColorEnabled = true))
        benchConfig("real1392x784_zebra", RenderConfig.DEFAULT.copy(zebraEnabled = true, zebraMidEnabled = true))
        benchConfig("real1392x784_guides_matte", RenderConfig.DEFAULT.copy(frameGuideAspect = FrameGuideAspect.RATIO_239, ruleOfThirdsEnabled = true, centerCrossEnabled = true, safeAreaEnabled = true))
        benchConfig("real1392x784_peaking+zebra+guides", RenderConfig.DEFAULT.copy(peakingEnabled = true, zebraEnabled = true, frameGuideAspect = FrameGuideAspect.RATIO_200, ruleOfThirdsEnabled = true))
        renderer.loadCubeLutFile("perf_ident17.cube", perfLut)
        waitUntil(1500) { renderer.loadedLutName == "perf_ident17" }
        benchConfig("real1392x784_lut17", RenderConfig.DEFAULT.copy(lutEnabled = true))
        renderer.clearLut()
        Thread.sleep(80)
        renderer.applyConfig(RenderConfig.DEFAULT)
        Thread.sleep(100)
        val r0 = renderer.stats().framesRendered
        val tr0 = System.nanoTime()
        while (System.nanoTime() - tr0 < 2_000_000_000L) {
            renderer.onVideoFrame(frame)
            Thread.sleep(17)
        }
        val realSec = (System.nanoTime() - tr0) / 1e9
        Thread.sleep(120)
        val rs = renderer.stats()
        val realFps = (rs.framesRendered - r0) / realSec
        log("  perf[real1392x784 paced 60Hz 2s] fps=${"%.1f".format(Locale.ROOT, realFps)} framesRendered=${rs.framesRendered - r0} statsAvg=${"%.2f".format(Locale.ROOT, rs.avgRenderMs)}ms")
        requireTrue(realFps >= 45.0, "real viewport fps too low: $realFps")
    }

    companion object {
        private const val TAG = "CMProbe"
        private const val CAP_W = 400
        private const val CAP_H = 300
    }
}
