package com.multitts.assigner.engine

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.multitts.assigner.data.model.VoiceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/**
 * 零外部依赖的 Shizuku / Root 直连原版 MultiTTS 桥接器：
 *   1. 通过标准 Shizuku Provider (`content://moe.shizuku.manager.api`) 探测并获取 Shizuku Binder，
 *      检查或发起授权，支持直接读取 `/sdcard/Android/data/org.nobody.multitts/files/` 下的语音包与声音池；
 *   2. 若设备拥有 Root (`su`) 权限，也可作为备选提权通道；
 *   3. 支持将调音后的 [语速/音调/音量] 导出为兼容配置，并在授权后安全回写（自动备份 `.bak`）。
 */
object ShizukuMultiTtsBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    private const val SHIZUKU_AUTHORITY = "moe.shizuku.manager.api"
    private const val SHIZUKU_DESCRIPTOR = "moe.shizuku.server.IShizukuService"
    private const val REMOTE_PROCESS_DESCRIPTOR = "moe.shizuku.server.IRemoteProcess"

    // Shizuku v13+ IShizukuService AIDL transaction codes
    private const val TRANSACT_GET_VERSION = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val TRANSACT_GET_UID = IBinder.FIRST_CALL_TRANSACTION + 3
    private const val TRANSACT_NEW_PROCESS = IBinder.FIRST_CALL_TRANSACTION + 7
    private const val TRANSACT_CHECK_SELF_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 14
    private const val TRANSACT_REQUEST_PERMISSION = IBinder.FIRST_CALL_TRANSACTION + 15

    // IRemoteProcess AIDL transaction codes
    private const val PROC_GET_INPUT_STREAM = IBinder.FIRST_CALL_TRANSACTION + 1
    private const val PROC_GET_ERROR_STREAM = IBinder.FIRST_CALL_TRANSACTION + 2
    private const val PROC_WAIT_FOR = IBinder.FIRST_CALL_TRANSACTION + 3
    private const val PROC_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 5

    private val MULTITTS_CANDIDATE_DIRS = listOf(
        "/sdcard/Android/data/org.nobody.multitts/files",
        "/storage/emulated/0/Android/data/org.nobody.multitts/files",
        "/data/user/0/org.nobody.multitts/files"
    )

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

        val binder = if (installed) acquireShizukuBinder(context) else null
        val running = binder != null && binder.pingBinder()
        val authorized = if (running && binder != null) checkShizukuPermission(binder) else false
        val rootOk = if (!authorized) probeRootShell() else false

        val summary = when {
            authorized -> "Shizuku 已运行并授权，可直接读取 MultiTTS 数据目录"
            running -> "Shizuku 服务已运行，点击「申请授权」即可直连 MultiTTS"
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

    /** 触发 Shizuku 授权弹窗；若服务未运行则尝试拉起 Shizuku 主界面 */
    suspend fun requestPermissionOrOpenManager(context: Context, requestCode: Int = 7740): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val binder = acquireShizukuBinder(context)
            if (binder != null && binder.pingBinder()) {
                if (checkShizukuPermission(binder)) {
                    return@withContext true to "Shizuku 已获得授权"
                }
                val sent = sendRequestPermission(binder, requestCode)
                if (sent) {
                    return@withContext true to "已向 Shizuku 发起授权请求，请在系统弹窗中点击「始终允许」"
                }
            }
            val launch = context.packageManager.getLaunchIntentForPackage(SHIZUKU_PKG)
            if (launch != null) {
                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(launch) }
                false to "已为你打开 Shizuku，请先启动服务并授权本应用"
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
            val check = execPrivilegedShell(context, "test -d '$dir' && echo OK")
            check.first == 0 && check.second.contains("OK")
        } ?: return@withContext ShizukuReadResult(
            success = false,
            message = "未找到原版 MultiTTS 数据目录，请确认已安装并至少打开过一次 MultiTTS"
        )

        val findCmd = "find '$activeRoot' -maxdepth 4 -type f \\( -name 'voice_pool.yaml' -o -name 'config.yaml' -o -name 'engines.yaml' \\) 2>/dev/null"
        val (rc, out) = execPrivilegedShell(context, findCmd)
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
            val content = execPrivilegedShell(context, "cat '$p'").second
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
            val cfgText = execPrivilegedShell(context, "cat '$cfgPath'").second
            if (cfgText.isBlank()) continue
            val engText = engPath?.let { execPrivilegedShell(context, "cat '$it'").second }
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
            message = "通过权限直连从 MultiTTS 读取到 ${discovered.size} 个音色（扫描 $scannedCount 份配置）"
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
            val effVol = (v.volume * globalVolume).coerceIn(0.2f, 1.5f)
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
            val check = execPrivilegedShell(context, "test -d '$dir' && echo OK")
            check.first == 0 && check.second.contains("OK")
        } ?: return@withContext false to "未找到 MultiTTS 数据目录"

        val b64 = android.util.Base64.encodeToString(
            yamlContent.toByteArray(StandardCharsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        val targetFile = "$activeRoot/assigner_audio_tuning.yaml"
        val cmd = "if [ -f '$targetFile' ]; then cp '$targetFile' '${targetFile}.bak'; fi && echo '$b64' | base64 -d > '$targetFile'"
        val (rc, err) = execPrivilegedShell(context, cmd)
        if (rc == 0) {
            true to "已通过权限直连同步调音配置至 $targetFile（同时本 App 代理已实时生效）"
        } else {
            false to "写入 MultiTTS 目录失败：${err.take(120)}"
        }
    }

    private fun acquireShizukuBinder(context: Context): IBinder? {
        return runCatching {
            val uri = Uri.parse("content://$SHIZUKU_AUTHORITY")
            val reply: Bundle? = context.contentResolver.call(uri, "getBinder", null, null)
            reply?.classLoader = Binder::class.java.classLoader
            @Suppress("DEPRECATION")
            val binderContainer = reply?.getParcelable<android.os.Parcelable>("moe.shizuku.privileged.api.intent.extra.BINDER")
            if (binderContainer != null) {
                val field = binderContainer.javaClass.getDeclaredField("binder").apply { isAccessible = true }
                field.get(binderContainer) as? IBinder
            } else {
                reply?.getBinder("moe.shizuku.privileged.api.intent.extra.BINDER")
            }
        }.getOrNull()
    }

    private fun checkShizukuPermission(binder: IBinder): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            binder.transact(TRANSACT_CHECK_SELF_PERMISSION, data, reply, 0)
            reply.readException()
            reply.readInt() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendRequestPermission(binder: IBinder, requestCode: Int): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            data.writeInt(requestCode)
            binder.transact(TRANSACT_REQUEST_PERMISSION, data, reply, 0)
            reply.readException()
            true
        } catch (_: Throwable) {
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun execPrivilegedShell(context: Context, shellCmd: String): Pair<Int, String> {
        val binder = acquireShizukuBinder(context)
        if (binder != null && binder.pingBinder() && checkShizukuPermission(binder)) {
            val res = execViaShizukuBinder(binder, arrayOf("sh", "-c", shellCmd))
            if (res != null) return res
        }
        return execViaSu(shellCmd)
    }

    private fun execViaShizukuBinder(binder: IBinder, cmd: Array<String>): Pair<Int, String>? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var procBinder: IBinder? = null
        return try {
            data.writeInterfaceToken(SHIZUKU_DESCRIPTOR)
            data.writeStringArray(cmd)
            data.writeStringArray(null)
            data.writeString(null)
            binder.transact(TRANSACT_NEW_PROCESS, data, reply, 0)
            reply.readException()
            procBinder = reply.readStrongBinder() ?: return null

            val stdoutPfd = readRemotePfd(procBinder, PROC_GET_INPUT_STREAM)
            val stderrPfd = readRemotePfd(procBinder, PROC_GET_ERROR_STREAM)
            val outText = stdoutPfd?.use { pfd ->
                BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pfd), StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            val errText = stderrPfd?.use { pfd ->
                BufferedReader(InputStreamReader(ParcelFileDescriptor.AutoCloseInputStream(pfd), StandardCharsets.UTF_8)).readText()
            }.orEmpty()
            val exitCode = waitRemoteProcess(procBinder)
            exitCode to (outText.ifBlank { errText })
        } catch (_: Throwable) {
            null
        } finally {
            procBinder?.let { destroyRemoteProcess(it) }
            data.recycle()
            reply.recycle()
        }
    }

    private fun readRemotePfd(procBinder: IBinder, code: Int): ParcelFileDescriptor? {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken(REMOTE_PROCESS_DESCRIPTOR)
            procBinder.transact(code, d, r, 0)
            r.readException()
            if (r.readInt() != 0) ParcelFileDescriptor.CREATOR.createFromParcel(r) else null
        } catch (_: Throwable) {
            null
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    private fun waitRemoteProcess(procBinder: IBinder): Int {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken(REMOTE_PROCESS_DESCRIPTOR)
            procBinder.transact(PROC_WAIT_FOR, d, r, 0)
            r.readException()
            r.readInt()
        } catch (_: Throwable) {
            -1
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    private fun destroyRemoteProcess(procBinder: IBinder) {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        try {
            d.writeInterfaceToken(REMOTE_PROCESS_DESCRIPTOR)
            procBinder.transact(PROC_DESTROY, d, r, 0)
        } catch (_: Throwable) {
        } finally {
            d.recycle()
            r.recycle()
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
