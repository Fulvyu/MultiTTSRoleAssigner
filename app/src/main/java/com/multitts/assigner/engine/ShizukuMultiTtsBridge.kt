package com.multitts.assigner.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.repo.OnlineEngineMeta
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
 *   2. 严格镜像读取原版 MultiTTS 活跃音色库（自动排除 Audios 音效库、缓存与备份目录，绝不误扫音效或把分组名当引擎名）；
 *   3. 支持双向删除：在本 App 删除音色时，通过 Shizuku 同步移除 MultiTTS 中的 voice_pool.yaml / config.yaml 条目及独立模型文件；
 *   4. 若设备拥有 Root (`su`) 权限，也可作为备选提权通道；
 *   5. 支持将调音后的 [语速/音调/音量] 导出并安全回写（自动备份 `.bak`）。
 */
object ShizukuMultiTtsBridge {

    private const val SHIZUKU_PKG = "moe.shizuku.privileged.api"
    const val PERMISSION_REQUEST_CODE = 7740

    private val MULTITTS_CANDIDATE_DIRS = listOf(
        "/sdcard/Android/data/org.nobody.multitts/files",
        "/storage/emulated/0/Android/data/org.nobody.multitts/files",
        "/data/user/0/org.nobody.multitts/files"
    )

    private val EXCLUDED_DIR_SEGMENTS = setOf(
        "audios", "audio", "sound", "sounds", "sfx", "effects",
        "cache", "tmp", "temp", "backup", "backups", "export", "exports", "logs"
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
        val onlineEngines: List<OnlineEngineMeta> = emptyList(),
        val onlineVoiceIds: Set<String> = emptySet(),
        val voiceParams: Map<String, String> = emptyMap(),
        val voiceSourcePaths: Map<String, String> = emptyMap(),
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
            authorized -> "Shizuku 已运行并授权，与 MultiTTS 实时镜像同步"
            running -> "Shizuku 服务已运行，点击「授权」即可弹出系统授权窗"
            rootOk -> "已检测到 Root (su) 权限，可直接同步 MultiTTS 数据目录"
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

    private fun isExcludedMultiTtsPath(path: String): Boolean {
        val segments = path.lowercase().split('/').filter { it.isNotBlank() }
        return segments.any { it in EXCLUDED_DIR_SEGMENTS }
    }

    /**
     * 通过 Shizuku / Root 精准读取原版 MultiTTS 的真实活跃音色库：
     *   - 彻底排除 Audios 音效库、cache、backup 等无关目录；
     *   - 先扫描非音效目录的 engines.yaml + config.yaml 获取真实引擎名、在线属性与源文件路径；
     *   - 若存在 voice_pool.yaml，则严格以 voice_pool.yaml 中的活跃音色为唯一镜像真源（与 MultiTTS 界面 100% 一致）；
     *   - 若不存在 voice_pool.yaml，则以扫描到的非音效 config.yaml 音色为镜像真源。
     */
    suspend fun readMultiTtsVoices(context: Context): ShizukuReadResult = withContext(Dispatchers.IO) {
        val status = inspectStatus(context)
        if (!status.canDirectRead) {
            return@withContext ShizukuReadResult(
                success = false,
                message = status.summary
            )
        }

        val activeRoot = findActiveMultiTtsRoot() ?: return@withContext ShizukuReadResult(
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

        val allPaths = out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isExcludedMultiTtsPath(it) }
            .toList()

        val byParent = allPaths.groupBy { it.substringBeforeLast('/', "") }
        val engineMetaByCode = LinkedHashMap<String, OnlineEngineMeta>()
        val onlineIds = LinkedHashSet<String>()
        val voiceParams = LinkedHashMap<String, String>()
        val voiceSourcePaths = LinkedHashMap<String, String>()
        val configVoices = LinkedHashMap<String, VoiceProfile>()
        var scannedCount = 0

        // Step 1: 扫描非音效目录的 engines.yaml + config.yaml，拿到真实引擎名、在线标识与源路径
        for ((_, groupPaths) in byParent) {
            val cfgPath = groupPaths.firstOrNull { it.endsWith("/config.yaml") } ?: continue
            val engPath = groupPaths.firstOrNull { it.endsWith("/engines.yaml") }
            val cfgText = execPrivilegedShell("cat '$cfgPath'").second
            if (cfgText.isBlank()) continue
            val engText = engPath?.let { execPrivilegedShell("cat '$it'").second }
            scannedCount++
            val pack = runCatching {
                VoicePackImporter.parseYamlPairRich(engText, cfgText)
            }.getOrNull() ?: continue

            for (meta in pack.engines) {
                if (meta.engineCode.equals("audios", ignoreCase = true)) continue
                engineMetaByCode[meta.engineCode] = meta
            }
            voiceParams.putAll(pack.voiceParams)
            for (v in pack.voices) {
                if (v.engineCode.equals("audios", ignoreCase = true)) continue
                if (v.isOnline) onlineIds.add(v.id)
                voiceSourcePaths.putIfAbsent(v.id, cfgPath)
                configVoices.putIfAbsent(v.id, v)
            }
        }

        // Step 2: 若存在 voice_pool.yaml，严格以它作为 MultiTTS 界面当前活跃音色的镜像真源
        val poolPaths = allPaths.filter { it.endsWith("/voice_pool.yaml") || it == "$activeRoot/voice_pool.yaml" }
        val poolVoices = LinkedHashMap<String, VoiceProfile>()
        for (p in poolPaths) {
            val content = execPrivilegedShell("cat '$p'").second
            if (content.isBlank()) continue
            scannedCount++
            val pack = runCatching {
                VoicePackImporter.parseVoicePoolYamlRich(content)
            }.getOrNull() ?: continue

            for (meta in pack.engines) {
                if (meta.engineCode.equals("audios", ignoreCase = true)) continue
                engineMetaByCode.putIfAbsent(meta.engineCode, meta)
            }
            for (v in pack.voices) {
                if (v.engineCode.equals("audios", ignoreCase = true)) continue
                val realMeta = engineMetaByCode[v.engineCode]
                val realEngineName = realMeta?.engineName?.takeIf { it.isNotBlank() } ?: v.engineName
                val realOnline = v.isOnline || (v.id in onlineIds) || (realMeta?.isOnline == true)
                if (realOnline) onlineIds.add(v.id)
                val enriched = v.copy(
                    engineName = realEngineName,
                    speakerName = "$realEngineName•${v.displayName}",
                    isOnline = realOnline
                )
                poolVoices.putIfAbsent(enriched.id, enriched)
                voiceSourcePaths.putIfAbsent(enriched.id, p)
            }
        }

        val finalVoices = if (poolVoices.isNotEmpty()) {
            poolVoices.values.toList()
        } else {
            configVoices.values.toList()
        }

        if (finalVoices.isEmpty()) {
            return@withContext ShizukuReadResult(
                success = false,
                scannedFiles = scannedCount,
                sourceRoot = activeRoot,
                message = "读取了 $scannedCount 个配置文件，但未解析出有效音色"
            )
        }

        ShizukuReadResult(
            success = true,
            voices = finalVoices,
            onlineEngines = engineMetaByCode.values.toList(),
            onlineVoiceIds = onlineIds,
            voiceParams = voiceParams,
            voiceSourcePaths = voiceSourcePaths,
            scannedFiles = scannedCount,
            sourceRoot = activeRoot,
            message = "已从 MultiTTS 读取 ${finalVoices.size} 个活跃音色（自动排除音效库）"
        )
    }

    /**
     * 通过 Shizuku / Root 从原版 MultiTTS 中同步删除指定音色：
     *   1. 从 voice_pool.yaml 中移除对应的 VoiceItem 块（自动备份 .bak）；
     *   2. 从对应引擎的 config.yaml 中移除该 speakerCode 条目（自动备份 .bak）；
     *   3. 若存在独立的单音色模型文件（如 <speakerCode>.bin/.onnx/.pt/.wav），一并清理。
     */
    suspend fun deleteVoiceFromMultiTts(
        context: Context,
        voiceId: String,
        speakerCode: String,
        sourceHintPath: String = ""
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val status = inspectStatus(context)
        if (!status.canDirectRead) {
            return@withContext false to "Shizuku/Root 未授权，仅删除本地记录"
        }
        val activeRoot = findActiveMultiTtsRoot()
            ?: return@withContext false to "未找到 MultiTTS 数据目录"

        val findCmd = "find '$activeRoot' -maxdepth 4 -type f \\( -name 'voice_pool.yaml' -o -name 'config.yaml' \\) 2>/dev/null"
        val (rc, out) = execPrivilegedShell(findCmd)
        if (rc != 0 || out.isBlank()) {
            return@withContext false to "未扫描到 MultiTTS 配置文件"
        }

        val candidatePaths = out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isExcludedMultiTtsPath(it) }
            .toMutableList()
        if (sourceHintPath.startsWith("/") && sourceHintPath !in candidatePaths) {
            candidatePaths.add(0, sourceHintPath)
        }

        var modifiedFiles = 0
        val engineDirsToCheck = LinkedHashSet<String>()

        for (path in candidatePaths) {
            val content = execPrivilegedShell("cat '$path'").second
            if (content.isBlank()) continue
            val isPool = path.endsWith("voice_pool.yaml")
            val updated = if (isPool) {
                removeVoiceFromVoicePoolYaml(content, voiceId, speakerCode)
            } else {
                removeSpeakerFromConfigYaml(content, speakerCode)
            }
            if (updated != null && updated != content) {
                val ok = writeTextWithBackup(path, updated)
                if (ok) {
                    modifiedFiles++
                    if (!isPool) {
                        engineDirsToCheck.add(path.substringBeforeLast('/', ""))
                    }
                }
            }
        }

        // 清理同目录下独立命名的模型文件（如 qingyan.bin / qingyan.onnx / qingyan.pt）
        val safeCode = speakerCode.trim()
        if (safeCode.isNotEmpty() && !safeCode.contains('/') && !safeCode.contains('\'')) {
            for (dir in engineDirsToCheck) {
                if (dir.isBlank()) continue
                execPrivilegedShell(
                    "for ext in bin onnx pt wav mp3; do " +
                        "if [ -f '$dir/$safeCode.'\$ext ]; then rm -f '$dir/$safeCode.'\$ext; fi; " +
                        "done"
                )
            }
        }

        if (modifiedFiles > 0) {
            true to "已同步从 MultiTTS 移除（更新 $modifiedFiles 份配置）"
        } else {
            false to "MultiTTS 配置中未找到该条目（可能已移除）"
        }
    }

    internal fun removeVoiceFromVoicePoolYaml(
        yaml: String,
        voiceId: String,
        speakerCode: String
    ): String? {
        val eol = if (yaml.contains("\r\n")) "\r\n" else "\n"
        val lines = yaml.replace("\r\n", "\n").split("\n")
        val blocks = ArrayList<List<String>>()
        val header = ArrayList<String>()
        var currentBlock: ArrayList<String>? = null

        for (line in lines) {
            val trimmed = line.trim()
            val isNewItem = trimmed.startsWith("- !!org.nobody.multitts") ||
                trimmed.startsWith("!!org.nobody.multitts") ||
                (line.startsWith("- ") && !trimmed.startsWith("- #"))
            if (isNewItem) {
                currentBlock?.let { blocks.add(it) }
                currentBlock = arrayListOf(line)
            } else if (currentBlock != null) {
                currentBlock.add(line)
            } else {
                header.add(line)
            }
        }
        currentBlock?.let { blocks.add(it) }

        var removed = false
        val kept = blocks.filter { block ->
            val matches = block.any { l ->
                val t = l.trim()
                if (!t.startsWith("value:")) return@any false
                val v = t.removePrefix("value:").trim().trim('"', '\'')
                v.equals(voiceId, ignoreCase = true) ||
                    (speakerCode.isNotBlank() && v.endsWith("_$speakerCode", ignoreCase = true))
            }
            if (matches) removed = true
            !matches
        }
        if (!removed) return null

        val outLines = ArrayList<String>(lines.size)
        outLines.addAll(header)
        for (b in kept) outLines.addAll(b)
        return outLines.joinToString(eol)
    }

    internal fun removeSpeakerFromConfigYaml(
        yaml: String,
        speakerCode: String
    ): String? {
        if (speakerCode.isBlank()) return null
        val eol = if (yaml.contains("\r\n")) "\r\n" else "\n"
        val lines = yaml.replace("\r\n", "\n").split("\n")
        val out = ArrayList<String>(lines.size)
        var i = 0
        var removed = false

        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed.startsWith("- ")) {
                val baseIndent = line.indexOf('-')
                val block = ArrayList<String>()
                block.add(line)
                var j = i + 1
                while (j < lines.size) {
                    val next = lines[j]
                    val nextTrim = next.trim()
                    if (nextTrim.isEmpty()) {
                        block.add(next)
                        j++
                        continue
                    }
                    val nextIndent = next.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }
                    if (nextIndent <= baseIndent) break
                    block.add(next)
                    j++
                }
                val isTarget = block.any { l ->
                    val t = l.trim().removePrefix("- ").trim()
                    if (!t.startsWith("code:")) return@any false
                    val c = t.removePrefix("code:").trim().trim('"', '\'')
                    c.equals(speakerCode, ignoreCase = true)
                }
                if (isTarget) {
                    removed = true
                } else {
                    out.addAll(block)
                }
                i = j
            } else {
                out.add(line)
                i++
            }
        }
        return if (removed) out.joinToString(eol) else null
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
            sb.append("    name: \"").append(v.shortName.replace("\"", "")).append("\"\n")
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
        val activeRoot = findActiveMultiTtsRoot()
            ?: return@withContext false to "未找到 MultiTTS 数据目录"

        val targetFile = "$activeRoot/assigner_audio_tuning.yaml"
        val ok = writeTextWithBackup(targetFile, yamlContent)
        if (ok) {
            true to "已通过权限直连同步调音配置至 $targetFile（同时本 App 代理已实时生效）"
        } else {
            false to "写入 MultiTTS 目录失败"
        }
    }

    private fun findActiveMultiTtsRoot(): String? {
        return MULTITTS_CANDIDATE_DIRS.firstOrNull { dir ->
            val check = execPrivilegedShell("test -d '$dir' && echo OK")
            check.first == 0 && check.second.contains("OK")
        }
    }

    private fun writeTextWithBackup(targetPath: String, content: String): Boolean {
        val b64 = android.util.Base64.encodeToString(
            content.toByteArray(StandardCharsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        // 为避免超长参数触发 ARG_MAX，采用标准输入喂给 base64 -d
        val safePath = targetPath.replace("'", "'\\''")
        val cmd = "if [ -f '$safePath' ]; then cp '$safePath' '${safePath}.bak'; fi && base64 -d > '$safePath'"
        val (rc, _) = execPrivilegedShellWithStdin(cmd, b64)
        return rc == 0
    }

    private fun execPrivilegedShell(shellCmd: String): Pair<Int, String> {
        val shizukuReady = runCatching {
            Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (shizukuReady) {
            val res = execViaShizuku(arrayOf("sh", "-c", shellCmd), null)
            if (res != null) return res
        }
        return execViaSu(shellCmd, null)
    }

    private fun execPrivilegedShellWithStdin(shellCmd: String, stdinText: String): Pair<Int, String> {
        val shizukuReady = runCatching {
            Shizuku.pingBinder() &&
                !Shizuku.isPreV11() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        if (shizukuReady) {
            val res = execViaShizuku(arrayOf("sh", "-c", shellCmd), stdinText)
            if (res != null) return res
        }
        return execViaSu(shellCmd, stdinText)
    }

    private fun execViaShizuku(cmd: Array<String>, stdinText: String?): Pair<Int, String>? {
        var proc: Process? = null
        return try {
            val method = Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
            proc = method.invoke(null, cmd, null, null) as? Process ?: return null
            if (stdinText != null) {
                proc.outputStream.use { os ->
                    os.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                    os.flush()
                }
            }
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
        val (rc, out) = execViaSu("id", null)
        return rc == 0 && out.contains("uid=0")
    }

    private fun execViaSu(shellCmd: String, stdinText: String?): Pair<Int, String> {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", shellCmd).redirectErrorStream(true).start()
            if (stdinText != null) {
                proc.outputStream.use { os ->
                    os.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                    os.flush()
                }
            }
            val text = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
            val code = proc.waitFor()
            code to text
        }.getOrElse { -1 to (it.message ?: "无权限执行") }
    }
}
