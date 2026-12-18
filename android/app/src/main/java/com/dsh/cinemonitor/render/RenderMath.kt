package com.dsh.cinemonitor.render

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** 着色器标志位，与 `CMMetalShaders.h:36-46`（CMShaderFlags）逐位一致。 */
object ShaderFlags {
    const val HAS_VIDEO = 1 shl 0
    const val FULL_RANGE = 1 shl 1
    const val LUT = 1 shl 2
    const val FALSE_COLOR = 1 shl 3
    const val ZEBRA_HIGH = 1 shl 4
    const val ZEBRA_MID = 1 shl 5
    const val PEAKING = 1 shl 6
    const val PEAKING_MONO = 1 shl 7
    const val SIGNAL_LOST = 1 shl 8
}

data class GuideRect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
}

data class ZoomPan(val zoom: Float, val panX: Float, val panY: Float)

/**
 * 监看渲染数学（纯 Kotlin，可单测）。逐条移植 iPad 版：
 * - UV 变换矩阵：`CMMetalRenderer.m:519-554`（buildUVTransformForVideoSize:viewportSize:）；
 * - 峰值颜色/阈值、伪色表、画幅比例：`CMRenderConfig.h:127-152`、`CMMetalShaders.h:109-121`；
 * - 辅助线几何：`CMScopeOverlayView.m:423-474`（rebuildGuidesPath）；
 * - 伪色图例：`CMScopeOverlayView.m:200-218`；
 * - 视口放大/平移/PiP：`CMMonitorViewController.m:956-1040`、`CMScopeOverlayView.m:409-421`。
 */
object RenderMath {
    const val MIN_ZOOM = 1.0f
    const val MAX_ZOOM = 4.0f
    /** 超过该值视为已放大（iOS：zoomScale > 1.05f）。 */
    const val ZOOM_ACTIVE_THRESHOLD = 1.05f
    /** 捏合结束回弹阈值（iOS：zoomScale < 1.08f 回到 1.0）。 */
    const val PINCH_SNAP_BACK_THRESHOLD = 1.08f
    const val DOUBLE_TAP_ZOOM = 2.0f
    /** 中心十字臂长（pt，对齐 CMScopeOverlayView arm = 14.0）。 */
    const val CENTER_CROSS_ARM_PT = 14.0f
    /** 辅助线颜色：CMTheme.textPrimaryColor #F2F4F7。 */
    const val GUIDE_R = 0.9490f
    const val GUIDE_G = 0.9569f
    const val GUIDE_B = 0.9686f
    const val GUIDE_A = 0.55f

    // ------------------------------------------------------------------
    // 调色 / 效果参数
    // ------------------------------------------------------------------

    /** 峰值对焦颜色，对齐 `CMPeakingColorRGB`（CMRenderConfig.h:127-134）。 */
    fun peakingColorRgb(color: PeakingColor): FloatArray = when (color) {
        PeakingColor.RED -> floatArrayOf(1.0f, 0.145f, 0.129f)
        PeakingColor.GREEN -> floatArrayOf(0.133f, 0.855f, 0.369f)
        PeakingColor.BLUE -> floatArrayOf(0.161f, 0.780f, 1.0f)
        PeakingColor.WHITE -> floatArrayOf(0.98f, 0.98f, 0.98f)
    }

    /** 画幅目标宽高比，对齐 `CMFrameGuideTargetRatio`（0 表示关闭）。 */
    fun frameGuideRatio(aspect: FrameGuideAspect): Float = aspect.ratio

    /** 组合着色器标志位，对齐 `CMMetalRenderer.m:645-655`。 */
    fun buildFlags(cfg: RenderConfig, hasVideo: Boolean, hasActiveLut: Boolean): Int {
        var f = 0
        if (hasVideo) f = f or ShaderFlags.HAS_VIDEO
        if (cfg.isFullRangeYuv) f = f or ShaderFlags.FULL_RANGE
        if (cfg.lutEnabled && hasActiveLut) f = f or ShaderFlags.LUT
        if (cfg.falseColorEnabled) f = f or ShaderFlags.FALSE_COLOR
        if (cfg.zebraEnabled) f = f or ShaderFlags.ZEBRA_HIGH
        if (cfg.zebraEnabled && cfg.zebraMidEnabled) f = f or ShaderFlags.ZEBRA_MID
        if (cfg.peakingEnabled) f = f or ShaderFlags.PEAKING
        if (cfg.peakingEnabled && cfg.peakingMonoBackground) f = f or ShaderFlags.PEAKING_MONO
        if (cfg.isSignalLost) f = f or ShaderFlags.SIGNAL_LOST
        return f
    }

    /**
     * IRE 伪色映射，对齐 MSL `cm_false_color`（`CMMetalShaders.h:109-121`）的 11 段阈值。
     * 输出写入 [out]（长度 ≥3）。
     */
    fun falseColorForLuma(luma: Float, out: FloatArray): FloatArray {
        when {
            luma < 0.025f -> { out[0] = 0.32f; out[1] = 0.00f; out[2] = 0.55f }
            luma < 0.050f -> { out[0] = 0.00f; out[1] = 0.18f; out[2] = 0.85f }
            luma < 0.140f -> { out[0] = 0.00f; out[1] = 0.55f; out[2] = 0.85f }
            luma < 0.380f -> { out[0] = luma * 0.85f; out[1] = luma * 0.85f; out[2] = luma * 0.85f }
            luma < 0.440f -> { out[0] = 0.15f; out[1] = 0.78f; out[2] = 0.25f }
            luma < 0.520f -> { out[0] = luma * 0.90f; out[1] = luma * 0.90f; out[2] = luma * 0.90f }
            luma < 0.580f -> { out[0] = 0.95f; out[1] = 0.55f; out[2] = 0.68f }
            luma < 0.780f -> { out[0] = luma * 0.95f; out[1] = luma * 0.95f; out[2] = luma * 0.95f }
            luma < 0.920f -> { out[0] = 0.95f; out[1] = 0.85f; out[2] = 0.15f }
            luma < 0.980f -> { out[0] = 0.98f; out[1] = 0.50f; out[2] = 0.08f }
            else -> { out[0] = 0.95f; out[1] = 0.10f; out[2] = 0.10f }
        }
        return out
    }

    /** 伪色 IRE 图例（10 段，自上而下 = 100/95/85/70/55/42/25/10/4/0 IRE），对齐 `CMScopeOverlayView.m:201-212`。 */
    val FALSE_COLOR_LEGEND: List<Triple<Float, Float, Float>> = listOf(
        Triple(0.95f, 0.10f, 0.10f),
        Triple(0.98f, 0.50f, 0.08f),
        Triple(0.95f, 0.85f, 0.15f),
        Triple(0.75f, 0.75f, 0.75f),
        Triple(0.95f, 0.55f, 0.68f),
        Triple(0.15f, 0.78f, 0.25f),
        Triple(0.35f, 0.35f, 0.35f),
        Triple(0.00f, 0.55f, 0.85f),
        Triple(0.00f, 0.18f, 0.85f),
        Triple(0.32f, 0.00f, 0.55f),
    )

    // ------------------------------------------------------------------
    // UV 变换矩阵
    // ------------------------------------------------------------------

    /**
     * 生成传给顶点着色器的列主序 4×4 `uvTransform`，逐行对齐 `CMMetalRenderer.m:519-554`：
     * 1) 按旋转后的有效视频宽高做 AspectFit（非 16:9 输入居中留黑边）；
     * 2) zoom 钳制到 1.0–4.0 并取倒数缩放，镜像/翻转取负号；
     * 3) 旋转（角度制）；
     * 4) 平移 panOffset。
     *
     * 变换作用在 `(screenUV - 0.5, 0, 1)` 上，输出 `.xy + 0.5` 即 videoUV（左上原点，y 向下）。
     * 非 90° 旋转（0/180）不交换宽高。
     */
    fun buildUvTransform(
        videoWidth: Float,
        videoHeight: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        cfg: RenderConfig,
    ): FloatArray {
        val swapAxes = cfg.rotation == VideoRotation.ROTATION_90 || cfg.rotation == VideoRotation.ROTATION_270
        val effVideoW = if (swapAxes) videoHeight else videoWidth
        val effVideoH = if (swapAxes) videoWidth else videoHeight
        val videoAspect = if (effVideoH > 0f) effVideoW / effVideoH else (16f / 9f)
        val viewAspect = if (viewportHeight > 0f) viewportWidth / viewportHeight else (16f / 9f)

        var fitX = 1f
        var fitY = 1f
        if (viewAspect > videoAspect) {
            fitX = viewAspect / videoAspect
        } else if (viewAspect < videoAspect) {
            fitY = videoAspect / viewAspect
        }

        val zoom = cfg.zoomScale.coerceIn(MIN_ZOOM, MAX_ZOOM)
        val invZoom = 1f / zoom
        val sx = fitX * invZoom * (if (cfg.mirrorHorizontal) -1f else 1f)
        val sy = fitY * invZoom * (if (cfg.flipVertical) -1f else 1f)

        val rad = cfg.rotation.degrees.toFloat() * (PI.toFloat() / 180f)
        val c = cos(rad)
        val s = sin(rad)

        // 列主序：col0=(c*sx, s*sx, 0, 0)，col1=(-s*sy, c*sy, 0, 0)，col2=(0,0,1,0)，col3=(panX, panY, 0, 1)
        return floatArrayOf(
            c * sx, s * sx, 0f, 0f,
            -s * sy, c * sy, 0f, 0f,
            0f, 0f, 1f, 0f,
            cfg.panOffsetX, cfg.panOffsetY, 0f, 1f,
        )
    }

    // ------------------------------------------------------------------
    // 辅助线叠层几何（像素坐标，左上原点 y 向下）
    // ------------------------------------------------------------------

    /**
     * 生成辅助线三角形列表（GL_TRIANGLES，顶点为像素坐标 x,y 交替），对齐
     * `CMScopeOverlayView.m:423-474`：
     * - 画幅辅助框（2.39/2.00/1.85/9:16）：按 viewport 比例居中裁剪的矩形边框；
     * - 三分线：1/3、2/3 处两条竖线 + 两条横线；
     * - 中心十字：中心 ±(14pt × density) 的十字线；
     * - 90% 安全框：四边各内缩 5% 宽/高的矩形边框；
     * 线宽 = 1pt × density（iOS CAShapeLayer lineWidth 1.0），颜色 #F2F4F7 alpha 0.55。
     */
    fun buildGuideTriangles(viewW: Float, viewH: Float, cfg: RenderConfig, density: Float): FloatArray {
        if (viewW <= 1f || viewH <= 1f) return FloatArray(0)
        val t = max(1f, density) // 1pt 线宽 → px
        val rects = ArrayList<FloatArray>(24)

        fun addRectBorder(x0: Float, y0: Float, x1: Float, y1: Float, stroke: Float) {
            // 描边沿路径居中：向外扩 stroke/2，再画内部 4 条不重叠边
            val l = x0 - stroke * 0.5f
            val tp = y0 - stroke * 0.5f
            val r = x1 + stroke * 0.5f
            val b = y1 + stroke * 0.5f
            val w = r - l
            val h = b - tp
            if (w <= 0f || h <= 0f) return
            val s = min(stroke, min(w, h))
            rects.add(floatArrayOf(l, tp, w, s)) // top
            rects.add(floatArrayOf(l, b - s, w, s)) // bottom
            val innerH = h - 2f * s
            if (innerH > 0f) {
                rects.add(floatArrayOf(l, tp + s, s, innerH)) // left
                rects.add(floatArrayOf(r - s, tp + s, s, innerH)) // right
            }
        }

        fun addHLine(x0: Float, x1: Float, cy: Float, stroke: Float) {
            rects.add(floatArrayOf(x0, cy - stroke * 0.5f, x1 - x0, stroke))
        }

        fun addVLine(cx: Float, y0: Float, y1: Float, stroke: Float) {
            rects.add(floatArrayOf(cx - stroke * 0.5f, y0, stroke, y1 - y0))
        }

        // 1) 画幅辅助框
        val targetRatio = frameGuideRatio(cfg.frameGuideAspect)
        if (targetRatio > 0.01f) {
            val viewRatio = viewW / viewH
            if (targetRatio > viewRatio) {
                val h = viewW / targetRatio
                addRectBorder(0f, (viewH - h) * 0.5f, viewW, (viewH + h) * 0.5f, t)
            } else {
                val w = viewH * targetRatio
                addRectBorder((viewW - w) * 0.5f, 0f, (viewW + w) * 0.5f, viewH, t)
            }
        }

        // 2) 三分线（横线在竖线处断开，避免同一像素重复混合导致交点更亮）
        if (cfg.ruleOfThirdsEnabled) {
            val x1 = viewW / 3f
            val x2 = viewW * 2f / 3f
            addVLine(x1, 0f, viewH, t)
            addVLine(x2, 0f, viewH, t)
            val half = t * 0.5f
            val segs = arrayOf(0f to (x1 - half), (x1 + half) to (x2 - half), (x2 + half) to viewW)
            val ys = floatArrayOf(viewH / 3f, viewH * 2f / 3f)
            for (y in ys) {
                for ((a, b) in segs) {
                    if (b - a > 0.5f) addHLine(a, b, y, t)
                }
            }
        }

        // 3) 中心十字（横线在中心竖线处断开，中心点只混合一次）
        if (cfg.centerCrossEnabled) {
            val cx = viewW * 0.5f
            val cy = viewH * 0.5f
            val arm = CENTER_CROSS_ARM_PT * max(1f, density)
            val half = t * 0.5f
            if (cx - arm < cx - half) addHLine(cx - arm, cx - half, cy, t)
            if (cx + half < cx + arm) addHLine(cx + half, cx + arm, cy, t)
            addVLine(cx, cy - arm, cy + arm, t)
        }

        // 4) 90% 动作安全框
        if (cfg.safeAreaEnabled) {
            val insetX = viewW * 0.05f
            val insetY = viewH * 0.05f
            addRectBorder(insetX, insetY, viewW - insetX, viewH - insetY, t)
        }

        if (rects.isEmpty()) return FloatArray(0)
        val out = FloatArray(rects.size * 6 * 2)
        var o = 0
        for (r in rects) {
            val x0 = r[0]
            val y0 = r[1]
            val x1 = x0 + r[2]
            val y1 = y0 + r[3]
            // 两个三角形：TL, TR, BL / TR, BR, BL
            out[o++] = x0; out[o++] = y0
            out[o++] = x1; out[o++] = y0
            out[o++] = x0; out[o++] = y1
            out[o++] = x1; out[o++] = y0
            out[o++] = x1; out[o++] = y1
            out[o++] = x0; out[o++] = y1
        }
        return out
    }

    // ------------------------------------------------------------------
    // 视口放大 / 平移 / PiP（与相机变焦无关）
    // ------------------------------------------------------------------

    fun clampedPanOffset(panX: Float, panY: Float, zoom: Float): Pair<Float, Float> {
        val maxOff = max(0f, 0.5f - (0.5f / max(1f, zoom)))
        return panX.coerceIn(-maxOff, maxOff) to panY.coerceIn(-maxOff, maxOff)
    }

    /**
     * 双击切换：已放大（>1.05x）→ 重置 1.0x/无平移；否则以双击点为中心放大到 2.0x。
     * 对齐 `CMMonitorViewController.m:956-967`。
     * @param tapNormX/tapNormY 双击点在视口中的归一化坐标（0..1，左上原点）
     */
    fun doubleTapZoom(currentZoom: Float, tapNormX: Float, tapNormY: Float): ZoomPan {
        if (currentZoom > ZOOM_ACTIVE_THRESHOLD) return ZoomPan(1.0f, 0f, 0f)
        val nx = tapNormX - 0.5f
        val ny = tapNormY - 0.5f
        val (px, py) = clampedPanOffset(nx * 0.5f, ny * 0.5f, DOUBLE_TAP_ZOOM)
        return ZoomPan(DOUBLE_TAP_ZOOM, px, py)
    }

    /** 捏合过程：`next = clamp(startZoom * scale, 1, 4)`，并钳制现有平移。对齐 iOS 970-984 行。 */
    fun pinchUpdate(startZoom: Float, scale: Float, panX: Float, panY: Float): ZoomPan {
        val next = (startZoom * scale).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val (px, py) = clampedPanOffset(panX, panY, next)
        return ZoomPan(next, px, py)
    }

    /** 捏合结束：若 `< 1.08x` 回弹到 1.0x 并清零平移。 */
    fun pinchEnd(zoom: Float, panX: Float, panY: Float): ZoomPan {
        return if (zoom < PINCH_SNAP_BACK_THRESHOLD) ZoomPan(1.0f, 0f, 0f) else ZoomPan(zoom, panX, panY)
    }

    /**
     * 单指拖拽平移（仅 zoom > 1.05 时生效）。dxPx/dyPx 为本次手势的像素增量（视口坐标）。
     * iOS：`dx = -(tr.x / max(1,w)) / zoom`。对齐 `CMMonitorViewController.m:989-1003`。
     */
    fun panBy(panX: Float, panY: Float, dxPx: Float, dyPx: Float, viewW: Float, viewH: Float, zoom: Float): ZoomPan {
        if (zoom <= ZOOM_ACTIVE_THRESHOLD) return ZoomPan(zoom, panX, panY)
        val dx = -(dxPx / max(1f, viewW)) / zoom
        val dy = -(dyPx / max(1f, viewH)) / zoom
        val (px, py) = clampedPanOffset(panX + dx, panY + dy, zoom)
        return ZoomPan(zoom, px, py)
    }

    /** 是否处于监看放大状态（显示 PiP 导航框与放大徽标）。 */
    fun isZoomed(zoom: Float): Boolean = zoom > ZOOM_ACTIVE_THRESHOLD

    /** 放大徽标文本（模板来自 `viewport.monitor_zoom_badge` = "监看放大 %.1fx"）。 */
    fun formatZoomBadge(template: String, zoom: Float): String =
        try {
            String.format(Locale.ROOT, template, zoom)
        } catch (t: Throwable) {
            String.format(Locale.ROOT, "%.1fx", zoom)
        }

    /**
     * PiP 导航框（在 PiP 容器坐标系内），对齐 `CMScopeOverlayView.m:409-421`：
     * box = (pipW/z, pipH/z)，中心 = (pipW*(0.5+panX), pipH*(0.5+panY))，钳制在容器内。
     */
    fun zoomPipBox(pipW: Float, pipH: Float, zoom: Float, panX: Float, panY: Float): GuideRect {
        val z = max(1f, zoom)
        val boxW = pipW / z
        val boxH = pipH / z
        val cx = pipW * (0.5f + panX)
        val cy = pipH * (0.5f + panY)
        var x = cx - boxW * 0.5f
        var y = cy - boxH * 0.5f
        x = x.coerceIn(0f, max(0f, pipW - boxW))
        y = y.coerceIn(0f, max(0f, pipH - boxH))
        return GuideRect(x, y, x + boxW, y + boxH)
    }

    /** 对焦/点测准星位置（归一化），对齐 `CMMonitorViewController.m:1006-1011`：0..1 钳制。 */
    fun normalizedTouch(xPx: Float, yPx: Float, viewW: Float, viewH: Float): Pair<Float, Float> {
        val nx = (xPx / max(1f, viewW)).coerceIn(0f, 1f)
        val ny = (yPx / max(1f, viewH)).coerceIn(0f, 1f)
        return nx to ny
    }

    /** 画幅裁剪矩形（与辅助线同算法），供 UI 叠加层复用；无画幅时返回 null。 */
    fun frameGuideRect(viewW: Float, viewH: Float, aspect: FrameGuideAspect): GuideRect? {
        val ratio = frameGuideRatio(aspect)
        if (ratio <= 0.01f) return null
        val viewRatio = viewW / viewH
        return if (ratio > viewRatio) {
            val h = viewW / ratio
            GuideRect(0f, (viewH - h) * 0.5f, viewW, (viewH + h) * 0.5f)
        } else {
            val w = viewH * ratio
            GuideRect((viewW - w) * 0.5f, 0f, (viewW + w) * 0.5f, viewH)
        }
    }

    /** 供单测/调试：判断浮点近似相等。 */
    internal fun approx(a: Float, b: Float, eps: Float = 1e-4f): Boolean = abs(a - b) <= eps
}
