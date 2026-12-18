package com.dsh.cinemonitor.protocol

import android.content.Context
import android.content.SharedPreferences
import java.util.Locale

/** 上次成功连接的相机元数据（不含 PIN；对齐 iPad `CMRemoteAuth` 的 NSUserDefaults 字典）。 */
data class LastCameraRecord(
    val cameraKey: String,
    val host: String,
    val port: Int,
    val deviceName: String,
)

/**
 * 上次相机记忆（对应 iPad `CMRemoteAuth.m:153-186` 的 `saveLastConnectedCameraWithKey:...`，
 * iPad 使用 NSUserDefaults 保存非敏感元数据，PIN 不在此处）。
 *
 * Android 侧：
 * - 与设置模块 `AppSettings.lastCamera` 使用同一组键 `CM_LastCameraHost/Port/DeviceName`（prefs `cinemonitor_prefs`），
 *   保证「上次连接」标记与自动连接读取一致；额外写入 `CM_LastCameraKey` 保留 iPad 的 cameraKey 语义。
 * - 真实实现为 [SharedPrefsLastCameraMemory]；协议引擎只通过本接口在 HelloResponse 后记录（默认注入 null 时不落盘，
 *   由 App 的 `SessionController` 在 CONNECTED 时写入 `prefs.lastCamera`）。
 * - PIN 的安全存储由设置模块 `PinStore`（AndroidKeyStore AES-256-GCM）负责，协议层绝不落盘 PIN。
 */
interface LastCameraMemory {
    fun save(cameraKey: String, host: String, port: Int, deviceName: String?)
    fun load(): LastCameraRecord?
    fun clear()
}

class InMemoryLastCameraMemory : LastCameraMemory {
    @Volatile
    private var record: LastCameraRecord? = null

    override fun save(cameraKey: String, host: String, port: Int, deviceName: String?) {
        if (host.isEmpty()) return
        val resolvedPort = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        val resolvedKey = if (cameraKey.isNotEmpty()) cameraKey
        else "manual-${host.lowercase(Locale.ROOT)}:$resolvedPort"
        record = LastCameraRecord(
            cameraKey = resolvedKey,
            host = host,
            port = resolvedPort,
            deviceName = if (!deviceName.isNullOrEmpty()) deviceName else host,
        )
    }

    override fun load(): LastCameraRecord? = record

    override fun clear() {
        record = null
    }
}

class SharedPrefsLastCameraMemory(
    context: Context,
    prefsName: String = PREFS_NAME,
) : LastCameraMemory {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    @Synchronized
    override fun save(cameraKey: String, host: String, port: Int, deviceName: String?) {
        if (host.isEmpty()) return
        val resolvedPort = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        val resolvedKey = if (cameraKey.isNotEmpty()) cameraKey
        else "manual-${host.lowercase(Locale.ROOT)}:$resolvedPort"
        val name = if (!deviceName.isNullOrEmpty()) deviceName else host
        prefs.edit()
            .putString(KEY_LAST_CAMERA_KEY, resolvedKey)
            .putString(KEY_LAST_CAMERA_HOST, host)
            .putInt(KEY_LAST_CAMERA_PORT, resolvedPort)
            .putString(KEY_LAST_CAMERA_NAME, name)
            .apply()
    }

    @Synchronized
    override fun load(): LastCameraRecord? {
        val host = prefs.getString(KEY_LAST_CAMERA_HOST, null) ?: return null
        if (host.isEmpty()) return null
        val port = prefs.getInt(KEY_LAST_CAMERA_PORT, CameraDiscovery.DEFAULT_PORT)
        val resolvedPort = if (port > 0) port else CameraDiscovery.DEFAULT_PORT
        val key = prefs.getString(KEY_LAST_CAMERA_KEY, null)
            ?.takeIf { it.isNotEmpty() }
            ?: "manual-${host.lowercase(Locale.ROOT)}:$resolvedPort"
        return LastCameraRecord(
            cameraKey = key,
            host = host,
            port = resolvedPort,
            deviceName = prefs.getString(KEY_LAST_CAMERA_NAME, null)?.takeIf { it.isNotEmpty() } ?: host,
        )
    }

    @Synchronized
    override fun clear() {
        prefs.edit()
            .remove(KEY_LAST_CAMERA_KEY)
            .remove(KEY_LAST_CAMERA_HOST)
            .remove(KEY_LAST_CAMERA_PORT)
            .remove(KEY_LAST_CAMERA_NAME)
            .apply()
    }

    companion object {
        const val PREFS_NAME = "cinemonitor_prefs"
        const val KEY_LAST_CAMERA_KEY = "CM_LastCameraKey"
        const val KEY_LAST_CAMERA_HOST = "CM_LastCameraHost"
        const val KEY_LAST_CAMERA_PORT = "CM_LastCameraPort"
        const val KEY_LAST_CAMERA_NAME = "CM_LastCameraDeviceName"
    }
}
