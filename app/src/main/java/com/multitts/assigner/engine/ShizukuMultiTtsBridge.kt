package com.multitts.assigner.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.multitts.assigner.data.model.VoiceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 基于官方 Shizuku SDK (dev.rikka.shizuku:api + provider 13.1.5) 的直连原版 MultiTTS 桥接器：
 *   1. 通过官方 ShizukuProvider 与 Binder 回调机制，正常弹出系统 Shizuku 授权窗口并出现在 Shizuku 授权列表中；
 *   2. 授权后可直接读取 `/sdcard/Android/data/org.nobody.multitts/files/` 下的语音包与声音池；
 *   3. 若设备拥有 Root (`su`) 权限，也可作为备选提权通道；
 *   4. 支持将调音后的 [语速/音调/音量] 导出为兼容配置，并在授权后安全回写（自动备份 `.bak`）。
 */
object ShizukuMultiTtsBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 7740

    private val MULTITTS_CANDIDATE_DIRS = listOf(
        "/sdcard/Android/data/org.nobody.multitts/files",
        "/storage/emulated/0/Android/data/org.nobody.multitts/files",
        "/data/user/0/org.nobody.multitts/files"
    )

    private val listenersRegistered = AtomicBoolean(false)
    @Volatile
    private var onBinderChangedCallback: (() -> Unit)? = null
    @Volatile
    private var onPermissionResultCallback: ((Boolean) -> Unit)? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        onBinderChangedCallback?.invoke()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        onBinderChangedCallback?.invoke()
    }

    private val permissionResultListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val granted = grantResult == PackageManager.PERMISSION_GRANTED
            onPermissionResultCallback?.invoke(granted)
        }
    }

    /** 注册 Shizuku Binder 与授权结果回调（幂等，可重复调用以更新回调引用） */
    fun registerCallbacks(
        onBinderChanged: () -> Unit,
        onPermissionResult: (granted: Boolean) -> Unit
    ) {
        onBinderChangedCallback = onBinderChanged
        onPermissionResultCallback = onPermissionResult
        if (listenersRegistered.compareAndSet(false, true)) {
            runCatching {
                Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
                Shizuku.addBinderDeadListener(binderDeadListener)
                Shizuku.addRequestPermissionResultListener(permissionResultListener)
            }
        }
    }

    data class ShizukuStatus(
        val shizukuInstalled: Boolean,
        val shizukuRunning: Boolean,
        val shizukuAuthorized: Boolean,
        val rootAvailable: Boolean,
        val summary: String
    ) {
        val canDirectRead: Boolean get() = shizukuAuthorized || rootAvailable
    }

    data class ShizukuReadResult(
        val success: Boolean,
        val voices: List<VoiceProfile> = emptyList(),
        val scannedFiles: Int = 0,
        val sourceRoot: String = "",
        val message: String = ""
    )

    suspend fun inspectStatus(context: Context): ShizukuStatus = withContext(Dispatchers.IO) {
        val installed = runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PKG, 0)
            true
        }.getOrDefault(false)

        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        val authorized = if (running) {
            runCatching {
                !Shizuku.isPreV11() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
        } else {
            false
        }
        val rootOk = if (!authorized) probeRootShell() else false

        val summary = when {
            authorized -> "Shizuku 已运行并授权，可直接读取 MultiTTS 数据目录"
            running -> "Shizuku 服务已运行，点击「授权」即可弹出系统授权窗"
            rootOk -> "已检测到 Root (su) 权限，可直接读取 MultiTTS 数据目录"
            installed -> "已安装 Shizuku，请先打开 Shizuku 启动服务后再试"
            else -> "未检测到 Shizuku（可安装 Shizuku 后开启，或继续使用免 Root 目录同步）"
        }
        ShizukuStatus(
            shizukuInstalled = installed,
            shizukuRunning = running,
            shizukuAuthorized = authorized,
            rootAvailable = rootOk,
            summary = summary
        )
    }

    /** 触发官方 Shizuku 授权弹窗；若服务未运行则拉起 Shizuku 主界面 */
    suspend fun requestPermissionOrOpenManager(
        context: Context,
        requestCode: Int = PERMISSION_REQUEST_CODE
    ): Pair<Boolean, String> = withContext(Dispatchers.Main) {
        val running = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (running) {
            if (runCatching { Shizuku.isPreV11() }.getOrDefault(false)) {
                return@withContext false to "当前 Shizuku 版本过低（< v11），请升级 Shizuku 后重试"
            }
            val alreadyGranted = runCatching {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            }.getOrDefault(false)
            if (alreadyGranted) {
                return@withContext true to "Shizuku 已获得授权"
            }
            val requested = runCatching {
                Shizuku.requestPermission(requestCode)
                true
            }.getOrDefault(false)
            if (requested) {
                return@withContext true to "已向 Shizuku 发起授权请求，请在弹窗中点击「始终允许」"
            }
        }
        val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(launch) }
            false to "Shizuku 服务未就绪，已为你打开 Shizuku，请确认服务正在运行后返回重试"
        } else {
            false to "未安装 Shizuku，请先安装 Shizuku 或使用免 Root 目录同步模式"
        }
    }

    /** 通过 Shizuku / Root 直接扫描并解析原版 MultiTTS 私有目录中的音色列表 */
    suspend fun readMultiTtsVoices(context: Context): ShizukuReadResult = withContext(Dispatchers.IO) {
        val status = inspectStatus(context)
        if (!status.canDirectRead) {
            return@withContext ShizukuReadResult(
                success = false,
                message = status.summary
            )
        }

        val activeRoot = MULTITTS_CANDIDATE_DIRS.firstOrNull { dir ->
            val check = execPrivilegedShell("test -d '$dir' && echo OK")
            check.first == 0 && check.second.contains("OK")
        } ?: return@withContext ShizukuReadResult(
            success = false,
            message = "未找到原版 MultiTTS 数据目录，请确认已安装并至少打开过一次 MultiTTS"
        )

        val findCmd = "find '$activeRoot' -maxdepth 4 -type f \\( -name 'voice_pool.yaml' -o -name 'config.yaml' -o -name 'engines.yaml' \\) 2>/dev/null"
        val (rc, out) = execPrivilegedShell(findCmd)
        if (rc != 0 || out.isBlank()) {
            return@withContext ShizukuReadResult(
                success = false,
                sourceRoot = activeRoot,
                message = "已连接 $activeRoot，但未扫描到 voice_pool.yaml 或 config.yaml"
            )
        }

        val paths = out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val byParent = paths.groupBy { it.substringBeforeLast('/', "") }
        val discovered = LinkedHashMap<String, VoiceProfile>()
        var scannedCount = 0

        // 1. 优先解析 voice_pool.yaml（最接近 MultiTTS 界面当前声音列表）
        for (p in paths.filter { it.endsWith("voice_pool.yaml") }) {
            val content = execPrivilegedShell("cat '$p'").second
            if (content.isNotBlank()) {
                scannedCount++
                val parsed = runCatching {
                    VoicePackImporter.importFromStream(
                        "voice_pool.yaml",
                        ByteArrayInputStream(content.toByteArray(StandardCharsets.UTF_8))
                    )
                }.getOrDefault(emptyList())
                for (v in parsed) discovered.putIfAbsent(v.id, v)
            }
        }

        // 2. 补充扫描各引擎目录下的 config.yaml + engines.yaml
        for ((_, groupPaths) in byParent) {
            val cfgPath = groupPaths.firstOrNull { it.endsWith("/config.yaml") } ?: continue
            val engPath = groupPaths.firstOrNull { it.endsWith("/engines.yaml") }
            val cfgText = execPrivilegedShell("cat '$cfgPath'").second
            if (cfgText.isBlank()) continue
            val engText = engPath?.let { execPrivilegedShell("cat '$it'").second }
            scannedCount++
            val parsed = runCatching {
                VoicePackImporter.parseYamlPair(engText, cfgText)
            }.getOrDefault(emptyList())
            for (v in parsed) discovered.putIfAbsent(v.id, v)
        }

        if (discovered.isEmpty()) {
            return@withContext ShizukuReadResult(
                success = false,
                scannedFiles = scannedCount,
                sourceRoot = activeRoot,
                message = "读取了 $scannedCount 个配置文件，但未解析出有效音色"
            )
        }

        ShizukuReadResult(
            success = true,
            voices = discovered.values.toList(),
            scannedFiles = scannedCount,
            sourceRoot = activeRoot,
            message = "通过 Shizuku 直连从 MultiTTS 读取到 ${discovered.size} 个音色（扫描 $scannedCount 份配置）"
        )
    }

    /**
     * 生成包含 [语速/音调/音量] 的 MultiTTS 同步配置文本（可用于导出或 Shizuku 回写备份）。
     */
    fun buildAudioParamsYaml(
        voices: List<VoiceProfile>,
        globalSpeed: Float,
        globalPitch: Float,
        globalVolume: Float
    ): String {
        val sb = StringBuilder()
        sb.append("# MultiTTS 听书助手音色调音导出配置\n")
        sb.append("global:\n")
        sb.append("  speed: ").append(String.format(java.util.Locale.US, "%.2f", globalSpeed)).append('\n')
        sb.append("  pitch: ").append(String.format(java.util.Locale.US, "%.2f", globalPitch)).append('\n')
        sb.append("  volume: ").append(String.format(java.util.Locale.US, "%.2f", globalVolume)).append('\n')
        sb.append("voices:\n")
        for (v in voices) {
            val effSpeed = (v.speed * globalSpeed).coerceIn(0.4f, 2.5f)
            val effPitch = (v.pitch * globalPitch).coerceIn(0.5f, 2.0f)
            val effVol = (v.volume * globalVolume).coerceIn(0.2f, 2.0f)
            if (kotlin.math.abs(effSpeed - 1.0f) < 0.01f &&
                kotlin.math.abs(effPitch - 1.0f) < 0.01f &&
                kotlin.math.abs(effVol - 1.0f) < 0.01f
            ) continue
            sb.append("  - id: \"").append(v.id.replace("\"", "")).append("\"\n")
            sb.append("    name: \"").append(v.displayName.replace("\"", "")).append("\"\n")
            sb.append("    speed: ").append(String.format(java.util.Locale.US, "%.2f", effSpeed)).append('\n')
            sb.append("    pitch: ").append(String.format(java.util.Locale.US, "%.2f", effPitch)).append('\n')
            sb.append("    volume: ").append(String.format(java.util.Locale.US, "%.2f", effVol)).append('\n')
        }
        return sb.toString()
    }

    /** 在 Shizuku/Root 授权下，将调音配置安全写入 MultiTTS 目录（不破坏原配置，写入独立调音文件并同步备份） */
    suspend fun syncAudioParamsToMultiTtsDir(
        context: Context,
        yamlContent: String
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val status = inspectStatus(context)
        if (!status.canDirectRead) {
            return@withContext false to status.summary
        }
        val activeRoot = MULTITTS_CANDIDATE_DIRS.firstOrNull { dir ->
            val check = execPrivilegedShell("test -d '$dir' && echo OK")
            check.first == 0 && check.second.contains("OK")
        } ?: return@withContext false to "未找到 MultiTTS 数据目录"

        val b64 = android.util.Base64.encodeToString(
            yamlContent.toByteArray(StandardCharsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        val targetFile = "$activeRoot/assigner_audio_tuning.yaml"
        val cmd = "if [ -f '$targetFile' ]; then cp '$targetFile' '${targetFile}.bak'; fi && echo '$b64' | base64 -d > '$targetFile'"
        val (rc, err) = execPrivilegedShell(cmd)
        if (rc == 0) {
            true to "已通过权限直连同步调音配置至 $targetFile（同时本 App 代理已实时生效）"
        } else {
            false to "写入 MultiTTS 目录失败：${err.take(120)}"
        }
    }

    private fun execPrivilegedShell(shellCmd: String): Pair<Int, String> {
        val shizukuReady = runCatching {
            Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (shizukuReady) {
            val res = execViaShizuku(arrayOf("sh", "-c", shellCmd))
            if (res != null) return res
        }
        return execViaSu(shellCmd)
    }

    private fun execViaShizuku(cmd: Array<String>): Pair<Int, String>? {
        var proc: Process? = null
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            proc = method.invoke(null, cmd, null, null) as? Process ?: return null
            val outText = BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { it.readText() }
            val errText = BufferedReader(InputStreamReader(proc.errorStream, StandardCharsets.UTF_8)).use { it.readText() }
            val exitCode = proc.waitFor()
            exitCode to (outText.ifBlank { errText })
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    private fun probeRootShell(): Boolean {
        val (rc, out) = execViaSu("id")
        return rc == 0 && out.contains("uid=0")
    }

    private fun execViaSu(shellCmd: String): Pair<Int, String> {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", shellCmd).redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val code = proc.waitFor()
            code to text
        }.getOrElse { -1 to (it.message ?: "无权限执行") }
    }
}
