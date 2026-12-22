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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 按需前台听书代理服务（v8.0.2 极致省电架构）：
 *   1. 仅在听书代理实际运行时启用前台服务，未开代理绝不常驻后台；
 *   2. 「阻止休眠」仅在收到真实听书 /tts 请求时动态续期 5 分钟限时 PARTIAL_WAKE_LOCK，杜绝无超时永久持锁；
 *   3. 连续 5 分钟无听书请求自动进入深度休眠：释放 WakeLock、中止后台预读、卸载全部模型并解绑原版 MultiTTS，
 *      随后退出空闲检测协程，实现过夜待机零唤醒、零发热。
 */
class SmartProxyForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var wakeLock: PowerManager.WakeLock? = null
    private var idleSleepJob: Job? = null

    @Volatile
    private var lastLiveTtsActivityMs: Long = 0L

    @Volatile
    private var isInIdleSleep: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = applicationContext as? MultiTtsApp
        when (intent?.action) {
            ACTION_STOP, ACTION_STOP_PROXY -> {
                stopProxyAndReleaseAll(app)
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_KEEP_ALIVE -> {
                val settings = app?.proxySettingsStore?.currentSettings()
                if (app == null || settings == null || !app.httpServer.isRunning) {
                    // 极致省电：代理未运行时绝不白白常驻前台服务或持有唤醒锁
                    releaseWakeLock()
                    idleSleepJob?.cancel()
                    idleSleepJob = null
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!settings.preventCpuSleep) {
                    releaseWakeLock()
                } else if (lastLiveTtsActivityMs > 0L && (System.currentTimeMillis() - lastLiveTtsActivityMs) < IDLE_SLEEP_TIMEOUT_MS) {
                    acquireTimedWakeLock(IDLE_SLEEP_TIMEOUT_MS)
                }
                enterForeground(buildProxyRunningNotification(settings, idleSleeping = isInIdleSleep))
                return START_STICKY
            }
            ACTION_TTS_ACTIVITY -> {
                if (app != null && app.httpServer.isRunning) {
                    val settings = app.proxySettingsStore.currentSettings()
                    val wasSleeping = isInIdleSleep
                    lastLiveTtsActivityMs = System.currentTimeMillis()
                    isInIdleSleep = false
                    if (settings.preventCpuSleep) {
                        acquireTimedWakeLock(IDLE_SLEEP_TIMEOUT_MS)
                    } else {
                        releaseWakeLock()
                    }
                    scheduleIdleSleepMonitor(app)
                    if (wasSleeping) {
                        updateNotification(buildProxyRunningNotification(settings, idleSleeping = false))
                    }
                }
                return START_STICKY
            }
            else -> {
                // ACTION_START：启动本地 HTTP TTS 代理 + 前台通知（无听书请求前不抢先持有 WakeLock）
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
                    isInIdleSleep = false
                    releaseWakeLock()
                    enterForeground(buildProxyRunningNotification(settings, idleSleeping = false))
                }
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        val app = applicationContext as? MultiTtsApp
        stopProxyAndReleaseAll(app)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun stopProxyAndReleaseAll(app: MultiTtsApp?) {
        idleSleepJob?.cancel()
        idleSleepJob = null
        isInIdleSleep = false
        releaseWakeLock()
        if (app != null) {
            app.httpServer.stop()
            app.chapterAudioPreloader.pausePrebuildingForIdle()
            app.chapterPreloader.pauseForIdle()
            app.downstreamClient.release()
        }
    }

    /**
     * 仅在发生过真实听书请求后启动单次空闲监控：
     * 连续 5 分钟无新听书请求即释放 WakeLock、中止预读、卸载模型并解绑 MultiTTS，
     * 随后退出协程（待机期间 0 唤醒）。
     */
    private fun scheduleIdleSleepMonitor(app: MultiTtsApp) {
        if (idleSleepJob?.isActive == true) return
        idleSleepJob = serviceScope.launch {
            while (isActive && app.httpServer.isRunning) {
                val now = System.currentTimeMillis()
                val elapsed = now - lastLiveTtsActivityMs
                val remaining = IDLE_SLEEP_TIMEOUT_MS - elapsed
                if (remaining <= 0L) {
                    isInIdleSleep = true
                    releaseWakeLock()
                    app.chapterAudioPreloader.pausePrebuildingForIdle()
                    app.chapterPreloader.pauseForIdle()
                    val unloaded = app.modelLifecycleManager.unloadAllIfIdle("听书空闲 5 分钟自动卸载模型")
                    app.downstreamClient.release()
                    val st = app.proxySettingsStore.currentSettings()
                    if (app.httpServer.isRunning) {
                        updateNotification(
                            buildProxyRunningNotification(
                                st,
                                idleSleeping = true,
                                modelKeptForBackgroundTask = !unloaded
                            )
                        )
                    }
                    break
                }
                delay(remaining.coerceIn(15_000L, 60_000L))
            }
            idleSleepJob = null
        }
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

    private fun updateNotification(notif: Notification) {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, notif)
        }
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun buildProxyRunningNotification(
        settings: com.multitts.assigner.proxy.compat.ProxySettings,
        idleSleeping: Boolean,
        modelKeptForBackgroundTask: Boolean = false
    ): Notification {
        if (idleSleeping) {
            val modelNote = if (modelKeptForBackgroundTask) "后台任务保留模型" else "模型已卸载"
            return buildNotification(
                title = "MultiTTS 听书代理待机中（已深度省电）",
                text = "监听 127.0.0.1:${settings.httpServerPort} · $modelNote · 唤醒锁已释放",
                isProxyRunning = true
            )
        }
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
        val wakeTag = if (settings.preventCpuSleep && wakeLock?.isHeld == true) " · 听书防休眠" else ""
        return buildNotification(
            title = "MultiTTS 听书助手代理运行中",
            text = "监听 127.0.0.1:${settings.httpServerPort} · $modeName · $driveName$wakeTag",
            isProxyRunning = true
        )
    }

    /** 按限时窗口动态续期 PARTIAL_WAKE_LOCK，防止异常退出或停播后永久锁死 CPU */
    private fun acquireTimedWakeLock(timeoutMs: Long) {
        runCatching {
            val wl = wakeLock ?: run {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MultiTTSAssigner::ActivePlaybackWakeLock").also {
                    it.setReferenceCounted(false)
                    wakeLock = it
                }
            }
            wl.acquire(timeoutMs.coerceIn(60_000L, 10 * 60_000L))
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
                    "MultiTTS 听书代理服务",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "仅在开启听书代理时展示，空闲 5 分钟自动进入零唤醒深度省电"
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
        val actionLabel = if (isProxyRunning) "停止服务" else "关闭通知"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openIntent)
            .addAction(0, actionLabel, stopIntent)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "smart_proxy_channel_v2"
        const val NOTIF_ID = 18775
        const val IDLE_SLEEP_TIMEOUT_MS = 5 * 60_000L
        const val ACTION_START = "com.multitts.assigner.proxy.START"
        const val ACTION_KEEP_ALIVE = "com.multitts.assigner.proxy.KEEP_ALIVE"
        const val ACTION_TTS_ACTIVITY = "com.multitts.assigner.proxy.TTS_ACTIVITY"
        const val ACTION_STOP_PROXY = "com.multitts.assigner.proxy.STOP_PROXY"
        const val ACTION_STOP = "com.multitts.assigner.proxy.STOP"

        @Volatile
        private var lastActivityDispatchMs: Long = 0L

        fun start(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_START)
            startCompat(context, intent)
        }

        fun ensureKeepAlive(context: Context) {
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_KEEP_ALIVE)
            runCatching { context.startService(intent) }
        }

        /** 节流通知前台服务发生了真实听书请求（每 15 秒最多派发一次 Intent，兼顾零额外开销与动态续期） */
        fun notifyLiveTtsActivity(context: Context) {
            val app = context.applicationContext as? MultiTtsApp ?: return
            if (!app.httpServer.isRunning) return
            val now = System.currentTimeMillis()
            if (now - lastActivityDispatchMs < 15_000L) return
            lastActivityDispatchMs = now
            val intent = Intent(context, SmartProxyForegroundService::class.java).setAction(ACTION_TTS_ACTIVITY)
            runCatching { context.startService(intent) }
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
