package com.dsh.cinemonitor.app

import android.content.Context
import com.dsh.cinemonitor.diag.DiagModule
import com.dsh.cinemonitor.diag.DiagnosticLogger
import com.dsh.cinemonitor.media.MediaEngine
import com.dsh.cinemonitor.media.MediaModule
import com.dsh.cinemonitor.protocol.CameraDiscovery
import com.dsh.cinemonitor.protocol.ProtocolEngine
import com.dsh.cinemonitor.protocol.ProtocolModule
import com.dsh.cinemonitor.render.MonitorRenderer
import com.dsh.cinemonitor.render.RenderModule
import com.dsh.cinemonitor.settings.AppSettings
import com.dsh.cinemonitor.settings.PinStore
import com.dsh.cinemonitor.settings.SettingsModule

/**
 * 依赖装配根（轻量手工 DI，不引入框架）。
 * 每个模块只通过自己的 `*Module` 工厂创建；各模块工程师只改自己包的 Module 工厂文件，互不冲突。
 * 生命周期：进程级单例，由 [CineMonitorApp] 安装。
 */
class AppGraph private constructor(context: Context) {

    private val appContext: Context = context.applicationContext

    val settings: AppSettings by lazy { SettingsModule.createSettings(appContext) }
    val pinStore: PinStore by lazy { SettingsModule.createPinStore(appContext) }
    val diagnostics: DiagnosticLogger by lazy { DiagModule.create(appContext) }

    fun createProtocolEngine(): ProtocolEngine = ProtocolModule.createEngine()
    fun createMediaEngine(): MediaEngine = MediaModule.createEngine()
    fun createRenderer(): MonitorRenderer = RenderModule.createRenderer()
    fun createDiscovery(): CameraDiscovery = ProtocolModule.createDiscovery(appContext)

    companion object {
        @Volatile
        private var instance: AppGraph? = null

        fun install(context: Context): AppGraph =
            AppGraph(context.applicationContext).also { instance = it }

        fun get(context: Context): AppGraph =
            instance ?: synchronized(this) { instance ?: install(context) }
    }
}
