package com.dsh.cinemonitor.ui

import android.app.Activity
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout

/** Activity 统一返回手势入口（契约 P0-1）：API<33 由根布局 KEYCODE_BACK 转发；API 33+ 由 OnBackInvokedDispatcher 直接调用。 */
interface BackGestureHost {
    fun handleBackGesture()
}

/**
 * 主界面根容器（FrameLayout）：
 * - API<33：拦截系统返回键——先隐藏 IME；否则 ACTION_UP 优先 `backHandler`（OverlayCoordinator.dismissTop / 纯净模式退出），
 *   未被消费时统一调用 Activity 的 [BackGestureHost.handleBackGesture]（录制提示 / 退出确认 / moveTaskToBack），
 *   不再直接 `activity.onBackPressed()` 后默认 finish；
 * - API 33+：返回事件走 `OnBackInvokedDispatcher`（Manifest `enableOnBackInvokedCallback=true`），本布局不再拦截；
 * - 所有子 View 的几何位置由 [MonitorUiImpl.relayout] 按 [ParamStripMetrics] 计算。
 */
class MonitorRootLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** 返回 true 表示已消费（关闭了某个浮层或退出纯净模式）；false 表示无浮层可关闭。 */
    var backHandler: (() -> Boolean)? = null

    internal var canEnterClean: (() -> Boolean)? = null
    internal var enterClean: (() -> Unit)? = null
    private val taps = ViewConfiguration.get(context).let {
        ThreeFingerDoubleTap(it.scaledTouchSlop.toFloat(), it.scaledDoubleTapSlop.toFloat(),
            ViewConfiguration.getDoubleTapTimeout().toLong())
    }
    private var observing = false
    private var captured = false

    internal fun cancelCleanShortcut() {
        observing = false
        taps.reset()
    }

    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelCleanShortcut()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        val action = ev.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            captured = false
            observing = hasWindowFocus() && canEnterClean?.invoke() == true
            if (observing) taps.begin(ev.eventTime, ev.getPointerId(0), ev.x, ev.y)
            else taps.reset()
        }
        if (action == MotionEvent.ACTION_CANCEL) cancelCleanShortcut()
        if (observing && action != MotionEvent.ACTION_DOWN) {
            if (action == MotionEvent.ACTION_POINTER_DOWN) {
                val i = ev.actionIndex
                taps.add(ev.getPointerId(i),ev.getX(i),ev.getY(i))
                if (ev.pointerCount == 3 && !captured) {
                    // Cancel children once, including touches split between the
                    // preview and toolbar. The rest of this sequence stays here.
                    captured = true
                    val cancel = MotionEvent.obtain(ev)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                }
            }
            for (i in 0 until ev.pointerCount) {
                val id = ev.getPointerId(i)
                for (j in 0 until ev.historySize) taps.sample(id,ev.getHistoricalX(i,j),ev.getHistoricalY(i,j))
                taps.sample(id,ev.getX(i),ev.getY(i))
            }
            if (action == MotionEvent.ACTION_POINTER_UP) taps.lift()
        }
        val consume = captured
        if (action == MotionEvent.ACTION_UP) {
            val matched = observing && taps.finish(ev.eventTime)
            observing = false
            if (consume && matched && canEnterClean?.invoke() == true) enterClean?.invoke()
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) captured = false
        return consume || super.dispatchTouchEvent(ev) || observing
    }

    private var backDownHidesIme = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // 契约 P0-1：仅 API<33 在此处理；API 33+ 由 Activity 的 OnBackInvokedDispatcher 统一处理。
        if (event.keyCode == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                if (imm != null && imm.isAcceptingText) {
                    imm.hideSoftInputFromWindow(windowToken, 0)
                    backDownHidesIme = true
                } else {
                    backDownHidesIme = false
                }
                return true
            }
            if (event.action == KeyEvent.ACTION_UP) {
                if (backDownHidesIme) {
                    backDownHidesIme = false
                    return true
                }
                if (backHandler?.invoke() == true) return true
                val host = context as? BackGestureHost
                if (host != null) {
                    host.handleBackGesture()
                } else {
                    @Suppress("DEPRECATION")
                    (context as? Activity)?.onBackPressed()
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
