package com.dsh.cinemonitor.protocol

import android.content.Context
import com.dsh.cinemonitor.BuildConfig

/**
 * 协议模块工厂（唯一装配点）。
 * - [createEngine]：真实 [RemoteControllerEngine]（WS 信令 + SHA-256 双盐认证 + Protobuf v5.0 控制面 + 状态机/变焦）；
 * - [createDiscovery]：真实 [NsdCameraDiscovery]（NsdManager + MulticastLock + 组播 mDNS 回退）。
 *
 * 协议诊断计数/`[DIAG_EVT]` 仅在 debug 构建默认开启（对应 iPad 环境变量 `CM_REC_DIAG`；Android 用 debug-only
 * Intent extra 由集成层控制媒体诊断，协议层在 release 不统计以零开销运行）。
 */
object ProtocolModule {
    fun createEngine(listener: ProtocolEngine.Listener? = null): ProtocolEngine =
        RemoteControllerEngine(listener = listener, diagEnabled = BuildConfig.DEBUG)

    fun createDiscovery(context: Context): CameraDiscovery =
        NsdCameraDiscovery(context.applicationContext)
}
