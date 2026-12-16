package com.multitts.assigner.proxy.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.multitts.assigner.MainActivity
import com.multitts.assigner.MultiTtsApp
import com.multitts.assigner.R
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.InferenceMode

/**
 * 前台保活服务：托管本地 HTTP TTS 服务端并防止长时间听书时被系统后台回收，同时驱动空闲模型自动释放。
 */
class SmartProxyForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val app = applicationContext as? MultiTtsApp
            app?.httpServer?.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val app = applicationContext as? MultiTtsApp
        if (app != null) {
            val settings = app.proxySettingsStore.currentSettings()
            runCatching {
                app.httpServer.start(settings.httpServerPort)
            }.onSuccess {
                app.diagnostics.recordServerError(null)
            }.onFailure { err ->
                app.diagnostics.recordServerError("端口 ${settings.httpServerPort} 启动失败: ${err.message}")
            }
            app.modelLifecycleManager.startIdleWatchdog(settings.idleUnloadMinutes)
            val modeName = if (settings.inferenceMode == InferenceMode.LIGHT_ONNX) "轻量档" else "增强档"
            val driveName = when (settings.downstreamMode) {
                DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH -> "MultiTTS <<标注>>直通"
                DownstreamMode.DIRECT_ANDROID_TTS -> "直控 MultiTTS 切音"
                DownstreamMode.HTTP_FORWARDER -> "HTTP 转发器"
                DownstreamMode.ANCHOR_COMPAT -> "隐形锚点兼容"
            }
            val notif = buildNotification("监听 127.0.0.1:${settings.httpServerPort} · $modeName · $driveName")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        val app = applicationContext as? MultiTtsApp
        app?.httpServer?.stop()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "MultiTTS 听书代理服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持本地 HTTP TTS 接口与对话上下文状态机在听书期间常驻"
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SmartProxyForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("MultiTTS 听书助手代理运行中")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "停止服务", stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "smart_proxy_channel"
        const val NOTIF_ID = 18775
        const val ACTION_START = "com.multitts.assigner.proxy.START"
        const val ACTION_STOP = "com.multitts.assigner.proxy.STOP"

        fun start(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
