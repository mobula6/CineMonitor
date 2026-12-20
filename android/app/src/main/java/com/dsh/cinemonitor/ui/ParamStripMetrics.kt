package com.dsh.cinemonitor.ui

import android.graphics.Rect
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 顶栏/视口/参数行/紧凑轨几何结果（px）。字段与契约 §4.3 A2 完全一致。
 *
 * [vpRect] 由 [ParamStripMetrics] 用无参 [Rect] + 字段赋值构造（不调用 Rect 方法），
 * 以便在普通 JVM 单测（mockable android.jar）中可直接读取 left/top/right/bottom。
 */
data class ViewportMetrics(
    val topBarH: Int,
    val telemetryH: Int,
    val paramRowY: Int,
    val paramRowH: Int,
    val bottomBarH: Int,
    val midY: Int,
    val midH: Int,
    val shortTier: Boolean,
    val compactRail: Boolean,
    val railW: Int,
    val viewportShiftedByRail: Boolean,
    val vpRect: Rect,
    val sideDock: Boolean,
    val dockWidth: Int,
    val trayH: Int = 0,
    val singleColumn: Boolean = false,
    val cornerW: Int = 0,
    val cornerH: Int = 0,
    val stackedKeys: Boolean = false,
)

/** Only the header and the expanded rail reserve space. The bottom controls
 * can use spare room or float above the picture, keeping a stable REC target.
 * W and H are safe content dimensions in physical pixels.
 */
object ParamStripMetrics {
    const val TOP_BAR_NORMAL_H = 64f
    const val BOTTOM_BAR_NORMAL_H = 68f
    fun fullPicture(w: Int, h: Int, aspect: Float): Rect {
        val a = aspect.takeIf { it.isFinite() && it > 0 } ?: (16f / 9f)
        val pw = min(w.toFloat(),h*a).roundToInt()
        val ph = min(h.toFloat(),w/a).roundToInt()
        return Rect().apply {
            left=(w-pw)/2; top=(h-ph)/2; right=left+pw; bottom=top+ph
        }
    }

    // Floating controls no longer have to displace a full row of video.
    fun preview(w: Int, h: Int, density: Float, open: Boolean, source: Float = 16f/9f): ViewportMetrics {
        val d = density.takeIf { it.isFinite() && it > 0 } ?: 1f
        val a = source.takeIf { it.isFinite() && it > 0 } ?: 16f/9f
        fun px(v: Int) = (v*d).roundToInt()
        val short = h < px(520)
        val stack = w < px(570) && (h >= px(420) || w < px(450))
        val header = min(h,px(if (stack) 106 else if (short) 56 else TOP_BAR_NORMAL_H.toInt()))
        val lower = min(h-header,px(if (short) 56 else BOTTOM_BAR_NORMAL_H.toInt()))
        val rail = min(w/3,px(if (w < px(700)) 92 else 104))
        val excess = h-header-lower-(w/a).roundToInt()
        val trayPossible = w >= px(320) && excess >= px(164)
        val tray = if (open && trayPossible) min(excess,px(216)) else 0
        val span = w - if (open && tray==0) rail else 0
        // Keep REC fixed at the lower right even while the rail is folding.
        val stackedKeys = !trayPossible && h-header >= px(416) && w>=px(470)
        val cornerH = if (stackedKeys) px(134) else lower
        val room = h-header-tray
        val pw = min(span.toFloat(),room*a).roundToInt()
        val ph = min(room,(pw/a).roundToInt())
        val frame = Rect().apply {
            left = (span-pw)/2
            // Put spare rows above the image first. Neither rail nor transport
            // reserves a full-width bottom strip in landscape.
            val spare = room-ph
            val above = if(tray>0) ((spare-lower)/2).coerceAtLeast(0)
                else if (spare<=px(36)) spare else maxOf(px(36),spare/2)
            top = header + above
            right = left+pw
            bottom = top+ph
        }
        val y = if (stack) px(48) else 0
        return ViewportMetrics(header,header,y,header-y,lower,header,(h-header-cornerH).coerceAtLeast(0),
            short,tray==0,if (tray>0) 0 else rail,open && tray==0,frame,false,0,tray,cornerW=rail,cornerH=cornerH,stackedKeys=stackedKeys)
    }
}
