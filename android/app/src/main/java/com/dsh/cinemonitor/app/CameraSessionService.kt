package com.dsh.cinemonitor.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.Build
import android.os.IBinder
import com.dsh.cinemonitor.R
import com.dsh.cinemonitor.ui.UiAction

/**
 * 连接期间的前台服务（Android 10+ 保活 WebSocket 与媒体线程；常驻通知显示相机名并提供「断开」入口）。
 *
 * - 通知渠道 `cm_session`（IMPORTANCE_LOW，不吐司/不响铃），通知 ID 1001；
 * - 通知「断开」→ [ACTION_STOP] → `SessionController...RequestDisconnect`（`protocol.disconnect(clean=true)` 优雅退场：
 *   DisconnectEvent → 150ms → 关 DC → 100ms → 关 PC，避免相机端单控制器占用 -101）；
 * - `onTaskRemoved`（从最近任务划掉）→ 同样尽力走优雅断连后停止服务；
 * - `START_NOT_STICKY`：进程被系统强杀后不自动复活（无法通知相机，由 UI 提示用户重新开关相机 Remote Camera）；
 * - 前台服务类型 `connectedDevice|dataSync`（Manifest 声明；Android 14+ 已声明 `FOREGROUND_SERVICE_CONNECTED_DEVICE`）。
 */
class CameraSessionService : Service() {

    override fun onCreate() {
        super.onCreate()
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.app_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "CineMonitor camera session"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        } catch (_: Throwable) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try {
                SessionController.get(application).logAppEvent("Service", "notification disconnect action")
                SessionController.get(application).onUiAction(UiAction.RequestDisconnect)
            } catch (_: Throwable) {
            }
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }
            ?: getString(R.string.app_name)

        val openIntent = Intent(this, MonitorActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopPi = PendingIntent.getService(
            this, 1, Intent(this, CameraSessionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val disconnectAction = Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_stat_monitor),
            getString(R.string.x_disconnect_btn),
            stopPi,
        ).build()

        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_monitor)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(openPi)
            .addAction(disconnectAction)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (t: Throwable) {
            try {
                SessionController.get(application).logAppEvent("Service", "startForeground failed: ${t.message}")
            } catch (_: Throwable) {
            }
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 从最近任务划掉：尽力走优雅断连（DisconnectEvent→150ms→关 DC→100ms→关 PC）。
        try {
            SessionController.get(application).logAppEvent("Service", "onTaskRemoved -> graceful disconnect")
            SessionController.get(application).onUiAction(UiAction.RequestDisconnect)
        } catch (_: Throwable) {
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        try {
            SessionController.get(application).logAppEvent("Service", "CameraSessionService destroyed")
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "cm_session"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "com.dsh.cinemonitor.action.STOP_SESSION"
        const val EXTRA_TITLE = "camera_title"

        /** 启动/更新前台服务通知（已运行时会调用 onStartCommand 刷新标题）。 */
        fun start(context: Context, cameraTitle: String) {
            try {
                val i = Intent(context, CameraSessionService::class.java).putExtra(EXTRA_TITLE, cameraTitle)
                context.startForegroundService(i)
            } catch (_: Throwable) {
                // 后台启动限制（Android 12+）或权限缺失时忽略：UI 仍由 Activity 前台维持。
            }
        }

        fun updateTitle(context: Context, cameraTitle: String) = start(context, cameraTitle)

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, CameraSessionService::class.java))
            } catch (_: Throwable) {
            }
        }
    }
}
