package com.jhh.myapptools.gif

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.jhh.myapptools.MainActivity
import com.jhh.myapptools.R
import com.jhh.myapptools.download.NotificationPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * GIF 转换前台服务：把进程保持在前台状态，使转码在 App 退到后台/锁屏时
 * 不被 Cached Apps Freezer 冻结、也不被系统回收（原因详见 [GifConvertCenter] 注释）。
 *
 * 与 [com.jhh.myapptools.download.DownloadService] 同构，但更简单：
 * GIF 转码没有断点续传，进程若被杀就彻底没了，因此 START_STICKY 重启后若发现没有
 * 正在跑的任务就安静退出（不留空通知）。
 *
 * 职责：① 显示/更新进度通知；② 结束时换结果通知；③ 进程保活。转码本身跑在
 * [GifConvertCenter] 的进程级作用域里。
 */
class GifConvertService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
        observeConvertState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // 系统重启（START_STICKY）：进程被杀后服务重建。GIF 无断点续传，
            // StateFlow 也回到初始态，没有可恢复的任务 → 安静退出，避免空前台通知。
            if (GifConvertCenter.state.value.phase != GifConvertPhase.RUNNING) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        // startForegroundService 之后必须在 5 秒内调用 startForeground，否则 ANR/崩溃
        promoteToForeground(GifConvertCenter.state.value)
        return START_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * 观察转换状态并驱动通知。进度每次都更新；终态只在阶段真正变化时处理一次
     * （StateFlow 在结果后可能还有日志更新，不去重会重复弹结果通知）。
     */
    private fun observeConvertState() {
        scope.launch {
            var lastPhase: GifConvertPhase? = null
            GifConvertCenter.state.collect { state ->
                val phaseChanged = state.phase != lastPhase
                lastPhase = state.phase
                when (state.phase) {
                    GifConvertPhase.RUNNING -> updateProgressNotification(state)

                    GifConvertPhase.SUCCESS -> if (phaseChanged) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        notifyResult(
                            title = "GIF 转换完成",
                            text = state.result?.file?.name ?: "GIF 已生成",
                            success = true,
                        )
                        stopSelf()
                    }

                    GifConvertPhase.FAILED -> if (phaseChanged) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        notifyResult(
                            title = "GIF 转换失败",
                            text = state.errorText ?: "请回到 App 查看诊断信息",
                            success = false,
                        )
                        stopSelf()
                    }

                    // 取消 / 空闲：安静退出，不打扰用户
                    GifConvertPhase.CANCELLED, GifConvertPhase.IDLE -> if (phaseChanged) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    // ---------- 前台服务 ----------

    private fun promoteToForeground(state: GifConvertUiState) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID_PROGRESS,
            buildProgressNotification(state),
            // Android 14+ 要求声明类型；转码属于"数据传输"
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun updateProgressNotification(state: GifConvertUiState) {
        if (!canPostNotifications()) return
        runCatching {
            NotificationManagerCompat.from(this)
                .notify(NOTIFICATION_ID_PROGRESS, buildProgressNotification(state))
        }
    }

    private fun buildProgressNotification(state: GifConvertUiState): Notification {
        val percent = (state.fraction * 100).toInt().coerceIn(0, 100)
        return NotificationCompat.Builder(this, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("正在转换 GIF")
            .setContentText(state.stage.ifBlank { "转码中…" })
            .setProgress(100, percent, state.fraction <= 0f)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openAppIntent())
            .build()
    }

    /** 结束后的结果通知（切出 App 也能知道结果） */
    private fun notifyResult(title: String, text: String, success: Boolean) {
        if (!canPostNotifications()) return
        // 复用下载模块的结果通知开关：用户关掉后不打扰
        if (!NotificationPrefs(this).isResultNotifyEnabled()) return

        val notification = NotificationCompat.Builder(this, CHANNEL_RESULT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .apply {
                if (!success) setSubText("可在 App 内查看诊断信息")
            }
            .build()
        runCatching {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID_RESULT, notification)
        }
    }

    /** 点击通知打开 App 的「视频转 GIF」页 */
    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_GIF)
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    // ---------- 通知渠道 ----------

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) createChannels()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_PROGRESS,
                "GIF 转换进度",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "显示正在进行的 GIF 转换进度（常驻、静音）"
                setShowBadge(false)
            }
        )
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_RESULT,
                "GIF 转换结果",
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply {
                description = "GIF 转换完成或失败时提醒"
            }
        )
    }

    /** Android 13+ 通知需运行时授权；未授权时服务仍可运行，只是通知不显示 */
    private fun canPostNotifications(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }

    companion object {
        private const val CHANNEL_PROGRESS = "gif_convert_progress"
        private const val CHANNEL_RESULT = "gif_convert_result"
        private const val NOTIFICATION_ID_PROGRESS = 2001
        private const val NOTIFICATION_ID_RESULT = 2002

        /** 启动前台服务（必须在 App 处于前台时调用，Android 12+ 的后台启动限制） */
        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, GifConvertService::class.java),
            )
        }
    }
}
