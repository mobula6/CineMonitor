package com.dsh.cinemonitor.ui

import android.app.Activity

/**
 * 界面模块工厂（唯一装配点）。返回真实监看界面实现 [MonitorUiImpl]；
 * Activity / App 层无需改动。
 */
object UiModule {
    fun create(activity: Activity, listener: MonitorUi.Listener): MonitorUi =
        MonitorUiImpl(activity, listener)
}
