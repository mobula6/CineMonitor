package com.dsh.cinemonitor.ui

import android.app.Activity
import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.FrameLayout

/**
 * 主界面根容器（FrameLayout）：
 * - 拦截系统返回键：优先关闭顶层浮层（诊断中心 / 连接页 / 快捷设置 / 参数滚轮 / 迷你配置 / 纯净模式），
 *   无浮层时调用 Activity.onBackPressed() 交还系统默认行为；
 * - 所有子 View 的几何位置由 [MonitorUiImpl.relayout] 按 1000×600dp 基准精确计算。
 */
class MonitorRootLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    /** 返回 true 表示已消费（关闭了某个浮层）；false 表示无浮层可关闭。 */
    var backHandler: (() -> Boolean)? = null

    private var backDownHidesIme = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_DOWN) {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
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
                @Suppress("DEPRECATION")
                (context as? Activity)?.onBackPressed()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
