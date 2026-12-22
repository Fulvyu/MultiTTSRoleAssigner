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
import androidx.core.content.ContextCompat
import com.multitts.assigner.MainActivity
import com.multitts.assigner.R
import com.multitts.assigner.data.model.ScanProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * 后台低占用文本扫描与离线剧本预标注前台服务：
 * - 在通知栏实时展示任务阶段、进度条与已发现角色数，并提供“停止并保留”快捷按钮；
 * - 任务运行期间持有动态分段续期的 PARTIAL_WAKE_LOCK，保障长时间后台推理与息屏场景下 CPU 持续调度；
 * - 服务已处前台态时直接进程内刷新通知与唤醒锁，避免 Android 12+ 切后台后重复调起 startForegroundService 被系统拦截；
 * - 任务完成/取消/销毁时立即释放唤醒锁并退出前台，保持空闲待机零耗电。
 */
class BookScanForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeKeepAliveJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        activeInstance = this
        when (intent?.action) {
            ACTION_STOP_SCAN -> {
                onStopRequested?.invoke()
                stopSelfSafely()
                return START_NOT_STICKY
            }
            ACTION_FINISH -> {
                stopSelfSafely()
                return START_NOT_STICKY
            }
            else -> {
                val reqGen = intent?.getLongExtra(EXTRA_SESSION_GEN, -1L) ?: -1L
                val isStaleSession = reqGen >= 0L && reqGen < activeSessionGen.get()
                val stage = intent?.getStringExtra(EXTRA_STAGE).orEmpty().ifBlank { "后台任务运行中" }
                val detail = intent?.getStringExtra(EXTRA_DETAIL).orEmpty()
                val progressPct = intent?.getIntExtra(EXTRA_PROGRESS_PCT, 0)?.coerceIn(0, 100) ?: 0
                val roles = intent?.getIntExtra(EXTRA_ROLES, 0) ?: 0
                val notification = buildNotification(stage, detail, progressPct, roles)
                if (!isForeground) {
                    runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            startForeground(
                                NOTIFICATION_ID,
                                notification,
                                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                            )
                        } else {
                            startForeground(NOTIFICATION_ID, notification)
                        }
                        isForeground = true
                    }
                } else if (!isStaleSession) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    runCatching { nm.notify(NOTIFICATION_ID, notification) }
                }
                if (isStaleSession) {
                    // 任务已在 startForegroundService 排队期间结束，满足系统前台契约后立即停止，防止残留常驻
                    stopSelfSafely()
                    return START_NOT_STICKY
                }
                renewWakeLockWindow()
                ensureWakeKeepAliveLoop()
            }
        }
        return START_NOT_STICKY
    }

    private fun updateLiveNotification(stage: String, detail: String, progressPct: Int, roles: Int) {
        if (!isForeground) return
        renewWakeLockWindow()
        ensureWakeKeepAliveLoop()
        val notification = buildNotification(stage, detail, progressPct, roles)
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.notify(NOTIFICATION_ID, notification) }
    }

    /** 分段续期限时 PARTIAL_WAKE_LOCK，防止异常退出导致永久锁死 CPU */
    private fun renewWakeLockWindow() {
        runCatching {
            val wl = wakeLock ?: run {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).also {
                    it.setReferenceCounted(false)
                    wakeLock = it
                }
            }
            wl.acquire(WAKE_LOCK_WINDOW_MS)
        }
    }

    private fun ensureWakeKeepAliveLoop() {
        if (wakeKeepAliveJob?.isActive == true) return
        wakeKeepAliveJob = serviceScope.launch {
            while (isActive && isForeground) {
                delay(WAKE_LOCK_RENEW_INTERVAL_MS)
                if (isForeground) {
                    renewWakeLockWindow()
                }
            }
        }
    }

    private fun releaseWakeLock() {
        wakeKeepAliveJob?.cancel()
        wakeKeepAliveJob = null
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun stopSelfSafely() {
        isForeground = false
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val existing = nm.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "后台扫描与小模型复核进度",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "在系统通知栏实时展示小说扫描与端侧小模型复核进度，防止切后台被杀进程"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun buildNotification(
        stage: String,
        detail: String,
        progressPct: Int,
        roles: Int
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            201,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, BookScanForegroundService::class.java).apply {
            action = ACTION_STOP_SCAN
        }
        val stopPending = PendingIntent.getService(
            this,
            202,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (roles > 0) "$stage · 已发现 $roles 人" else stage
        val sub = detail.ifBlank { "低占用后台运行中，不影响其他应用" }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(title)
            .setContentText(sub)
            .setProgress(100, progressPct, progressPct <= 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPending)
            .addAction(0, "停止并保留", stopPending)
            .build()
    }

    override fun onDestroy() {
        isForeground = false
        releaseWakeLock()
        serviceScope.cancel()
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "book_scan_channel_v2"
        private const val NOTIFICATION_ID = 18776
        private const val WAKE_LOCK_TAG = "MultiTTSAssigner::BackgroundTaskWakeLock"
        private const val WAKE_LOCK_WINDOW_MS = 15 * 60_000L
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 10 * 60_000L
        private const val ACTION_UPDATE = "com.multitts.assigner.action.BOOK_SCAN_UPDATE"
        private const val ACTION_STOP_SCAN = "com.multitts.assigner.action.BOOK_SCAN_STOP"
        private const val ACTION_FINISH = "com.multitts.assigner.action.BOOK_SCAN_FINISH"
        private const val EXTRA_STAGE = "extra_stage"
        private const val EXTRA_DETAIL = "extra_detail"
        private const val EXTRA_PROGRESS_PCT = "extra_progress_pct"
        private const val EXTRA_ROLES = "extra_roles"
        private const val EXTRA_SESSION_GEN = "extra_session_gen"

        @Volatile
        private var isForeground: Boolean = false

        @Volatile
        private var activeInstance: BookScanForegroundService? = null

        private val activeSessionGen = java.util.concurrent.atomic.AtomicLong(0L)

        @Volatile
        var onStopRequested: (() -> Unit)? = null

        fun startOrUpdate(context: Context, progress: ScanProgress) {
            val stage = progress.stage.ifBlank { "后台任务运行中" }
            val detail = progress.detail
            val pct = (progress.progress.coerceIn(0f, 1f) * 100f).roundToInt()
            val roles = progress.discoveredRoles

            val running = activeInstance
            if (running != null && isForeground) {
                running.updateLiveNotification(stage, detail, pct, roles)
                return
            }

            val gen = activeSessionGen.get()
            val intent = Intent(context, BookScanForegroundService::class.java).apply {
                action = ACTION_UPDATE
                putExtra(EXTRA_STAGE, stage)
                putExtra(EXTRA_DETAIL, detail)
                putExtra(EXTRA_PROGRESS_PCT, pct)
                putExtra(EXTRA_ROLES, roles)
                putExtra(EXTRA_SESSION_GEN, gen)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        /** 后台推理心跳续期：轻量刷新唤醒锁窗口而不重复发送 Service Intent */
        fun pulseWakeLock() {
            val running = activeInstance
            if (running != null && isForeground) {
                running.renewWakeLockWindow()
            }
        }

        fun stop(context: Context) {
            activeSessionGen.incrementAndGet()
            val running = activeInstance
            if (running != null) {
                runCatching { running.stopSelfSafely() }
            }
            val intent = Intent(context, BookScanForegroundService::class.java).apply {
                action = ACTION_FINISH
            }
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
