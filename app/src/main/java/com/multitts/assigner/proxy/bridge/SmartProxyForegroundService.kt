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
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.multitts.assigner.MainActivity
import com.multitts.assigner.MultiTtsApp
import com.multitts.assigner.R
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.InferenceMode

/**
 * 系统通知栏前台保活与听书代理服务：
 *   1. 支持「通知保活」模式：开启后即刻常驻系统通知栏，即使未启动听书代理也防止切后台/跑小模型复核被系统回收；
 *   2. 支持「阻止休眠」开关：按需持有 PARTIAL_WAKE_LOCK 防止锁屏后 CPU 休眠断流；
 *   3. 托管本地 HTTP TTS 服务端并驱动空闲模型自动释放。
 */
class SmartProxyForegroundService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext as? MultiTtsApp
        when (intent?.action) {
            ACTION_STOP -> {
                app?.httpServer?.stop()
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_STOP_PROXY -> {
                app?.httpServer?.stop()
                val settings = app?.proxySettingsStore?.currentSettings()
                if (settings?.notificationKeepAlive == true) {
                    syncWakeLock(settings.preventCpuSleep)
                    val wakeTag = if (settings.preventCpuSleep) " · 防休眠已开" else ""
                    val notif = buildNotification(
                        title = "MultiTTS 听书助手后台保活中",
                        text = "已常驻系统通知栏，听书/扫描/小模型复核防杀后台$wakeTag",
                        isProxyRunning = false
                    )
                    enterForeground(notif)
                    return START_STICKY
                } else {
                    releaseWakeLock()
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            ACTION_KEEP_ALIVE -> {
                val settings = app?.proxySettingsStore?.currentSettings()
                if (settings != null) {
                    if (!settings.notificationKeepAlive && app.httpServer.isRunning.not()) {
                        releaseWakeLock()
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    syncWakeLock(settings.preventCpuSleep)
                    val notif = if (app.httpServer.isRunning) {
                        buildProxyRunningNotification(settings)
                    } else {
                        val wakeTag = if (settings.preventCpuSleep) " · 防休眠已开" else ""
                        buildNotification(
                            title = "MultiTTS 听书助手后台保活中",
                            text = "已常驻系统通知栏，听书/扫描/小模型复核防杀后台$wakeTag",
                            isProxyRunning = false
                        )
                    }
                    enterForeground(notif)
                }
                return START_STICKY
            }
            else -> {
                // ACTION_START：启动本地 HTTP TTS 代理 + 前台通知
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
                    syncWakeLock(settings.preventCpuSleep)
                    val notif = buildProxyRunningNotification(settings)
                    enterForeground(notif)
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        val app = applicationContext as? MultiTtsApp
        app?.httpServer?.stop()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun enterForeground(notif: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        }
    }

    private fun buildProxyRunningNotification(settings: com.multitts.assigner.proxy.compat.ProxySettings): Notification {
        val modeName = when (settings.inferenceMode) {
            InferenceMode.LIGHT_ONNX -> "轻量离线"
            InferenceMode.SMART_HYBRID -> "智能切换"
            InferenceMode.ENHANCED_LOCAL_LLM -> "增强精准"
        }
        val driveName = when (settings.downstreamMode) {
            DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH -> "MultiTTS <<标注>>直通"
            DownstreamMode.DIRECT_ANDROID_TTS -> "直控 MultiTTS 切音"
            DownstreamMode.HTTP_FORWARDER -> "HTTP 转发器"
            DownstreamMode.ANCHOR_COMPAT -> "隐形锚点兼容"
        }
        val wakeTag = if (settings.preventCpuSleep) " · 防休眠" else ""
        return buildNotification(
            title = "MultiTTS 听书助手代理运行中",
            text = "监听 127.0.0.1:${settings.httpServerPort} · $modeName · $driveName$wakeTag",
            isProxyRunning = true
        )
    }

    private fun syncWakeLock(enable: Boolean) {
        if (enable) {
            val current = wakeLock
            if (current != null && current.isHeld) return
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MultiTTSAssigner::KeepAliveWakeLock")
                wl.setReferenceCounted(false)
                wl.acquire()
                wakeLock = wl
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ID,
                    "MultiTTS 通知保活与听书代理",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "让应用常驻系统通知栏，保持听书代理、后台扫描与端侧小模型复核不被系统杀后台"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(title: String, text: String, isProxyRunning: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, SmartProxyForegroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val actionLabel = if (isProxyRunning) "停止服务" else "关闭保活"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(0, actionLabel, stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "smart_proxy_channel_v2"
        const val NOTIF_ID = 18775
        const val ACTION_START = "com.multitts.assigner.proxy.START"
        const val ACTION_KEEP_ALIVE = "com.multitts.assigner.proxy.KEEP_ALIVE"
        const val ACTION_STOP_PROXY = "com.multitts.assigner.proxy.STOP_PROXY"
        const val ACTION_STOP = "com.multitts.assigner.proxy.STOP"

        fun start(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_START)
            startCompat(context, intent)
        }

        fun ensureKeepAlive(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_KEEP_ALIVE)
            startCompat(context, intent)
        }

        fun stopProxyOnly(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_STOP_PROXY)
            runCatching { context.startService(intent) }
        }

        fun stop(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_STOP)
            runCatching { context.startService(intent) }
        }

        private fun startCompat(context: Context, intent: Intent) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
