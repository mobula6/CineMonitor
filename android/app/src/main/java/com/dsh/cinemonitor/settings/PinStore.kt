package com.dsh.cinemonitor.settings

/**
 * 相机配对 PIN 安全存储契约（实现方：设置工程师；默认实现 [KeyStorePinStore]）。
 *
 * 与 iPad 版对齐：Keychain service = `com.cinemonitor.camera.pin`，**account = host**（见
 * `CMConnectionSheetView.m:554-591` 的 `savedPINForHost:`）。iPad 版另有一处 `CMRemoteAuth.m` 以
 * cameraKey 为 account 的 `com.cinemonitor.remote-pin`；Android 统一规范化为 **小写去空白后的 host**，
 * 发现列表、重试、重新配对、自动连接全部使用同一 key，避免两套键对不上。
 *
 * 安全要求：PIN 不以明文落盘；使用 AndroidKeyStore AES-256-GCM；任何日志/诊断输出不得包含 PIN。
 */
interface PinStore {
    /** 保存/覆盖 host 的 PIN；pin 为空则忽略。 */
    fun savePin(host: String, pin: String)

    /** 读取 host 的 PIN；不存在或解密失败返回 null。 */
    fun getPin(host: String): String?

    fun hasPin(host: String): Boolean

    fun deletePin(host: String)

    /** 清除全部已保存 PIN（用于「重置配对」/应用数据清理）。 */
    fun clearAll()

    companion object {
        fun normalizeHost(host: String): String = host.trim().lowercase()
    }
}
