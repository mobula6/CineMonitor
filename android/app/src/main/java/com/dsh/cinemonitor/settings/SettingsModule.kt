package com.dsh.cinemonitor.settings

import android.content.Context

/**
 * 设置模块工厂（唯一装配点）。设置工程师只需维护本文件返回的实现。
 */
object SettingsModule {
    fun createSettings(context: Context): AppSettings =
        SharedPrefsAppSettings(context.applicationContext)

    fun createPinStore(context: Context): PinStore =
        KeyStorePinStore(context.applicationContext)
}
