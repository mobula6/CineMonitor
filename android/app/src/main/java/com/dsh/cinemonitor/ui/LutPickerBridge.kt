package com.dsh.cinemonitor.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri

/**
 * SAF `.cube` LUT 选择桥（`ACTION_OPEN_DOCUMENT`）。
 *
 * 限制说明（如实记录，见 文档/接口-界面.md）：`MonitorActivity` 为纯 `android.app.Activity` 且未重写
 * `onActivityResult`，界面层无法直接接收系统文件选择器返回结果。需集成层在 `MonitorActivity.onActivityResult`
 * 中调用一次 [onActivityResult]（一行转发）后，`导入 .cube…` 即可闭环；未转发时仍可把 `.cube` 通过
 * `adb push` 放入应用私有 `files/LUTs/` 目录，再由长按 LUT 面板选择导入。
 */
object LutPickerBridge {
    const val REQUEST_CODE_IMPORT_CUBE = 4301

    private var pending: ((Uri?) -> Unit)? = null

    fun hasPending(): Boolean = pending != null

    /** 启动系统文档选择器；返回 false 表示无可用文件选择器（异常/未找到 Activity）。 */
    fun launch(activity: Activity, onResult: (Uri?) -> Unit): Boolean {
        pending = onResult
        return try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "text/plain", "application/x-cube", "*/*"))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            activity.startActivityForResult(intent, REQUEST_CODE_IMPORT_CUBE)
            true
        } catch (_: Throwable) {
            pending = null
            false
        }
    }

    /**
     * 集成层转发入口：在 `MonitorActivity.onActivityResult(requestCode, resultCode, data)` 中调用。
     * @return true 表示本请求已由 LUT 选择器消费。
     */
    @JvmStatic
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_CODE_IMPORT_CUBE) return false
        val cb = pending
        pending = null
        val uri = if (resultCode == Activity.RESULT_OK) data?.data else null
        cb?.invoke(uri)
        return true
    }
}
