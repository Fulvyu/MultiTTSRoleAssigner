package com.multitts.assigner.engine

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.tts.TextToSpeech
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.OnlineEngineMeta
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

    /** 从原版 MultiTTS 的 Android TextToSpeechService 实时读取的单个活跃音色快照 */
    data class LiveTtsVoiceSnapshot(
        val name: String,
        val isNetworkRequired: Boolean = false,
        val features: Set<String> = emptySet()
    )

    /**
     * 通过「原版 MultiTTS 实时活体接口 (TTSService.onGetVoices -> AppDatabase) + Shizuku/Root 磁盘配置元信息」
     * 执行真正与 MultiTTS 主界面 100% 一致的镜像同步：
     *   1. 优先绑定 org.nobody.multitts 读取其 AppDatabase 当前真正存活的全部 Voice 列表：
     *      - 彻底杜绝残留旧 voice_pool.yaml 或已卸载目录里的幽灵引擎（如旧残留的在线配置）混入；
     *      - 彻底杜绝已装在 MultiTTS 数据库里但 files/ 下无 config.yaml 的引擎（如 IssTTS/Samsung/Vocalizer 等）漏导；
     *   2. 用 Shizuku 扫描到的 engines.yaml + config.yaml 为活体音色补全中文名、描述、采样率、性别与文件路径；
     *   3. 仅当 Binder 1MB 上限或进程休眠导致实时枚举为空时，回退到 config.yaml（若有根 engines.yaml 则以其声明引擎为准），
     *      绝不再让旧 voice_pool.yaml 覆盖丢弃 config.yaml！
     */
    suspend fun readMultiTtsVoices(context: Context): ShizukuReadResult = withContext(Dispatchers.IO) {
        val status = inspectStatus(context)
        val liveTtsVoices = queryLiveMultiTtsVoices(context)

        val activeRoot = if (status.canDirectRead) findActiveMultiTtsRoot() else null
        val engineMetaByCode = LinkedHashMap<String, OnlineEngineMeta>()
        val onlineIds = LinkedHashSet<String>()
        val voiceParams = LinkedHashMap<String, String>()
        val voiceSourcePaths = LinkedHashMap<String, String>()
        val configVoices = LinkedHashMap<String, VoiceProfile>()
        val poolMetaVoices = LinkedHashMap<String, VoiceProfile>()
        val rootDeclaredEngineCodes = LinkedHashSet<String>()
        var scannedCount = 0

        if (activeRoot != null) {
            val safeRoot = shellQuote(activeRoot)
            val findCmd = "find $safeRoot -maxdepth 5 -type f \\( -name 'voice_pool.yaml' -o -name 'config.yaml' -o -name 'engines.yaml' \\) 2>/dev/null"
            val (rc, out) = execPrivilegedShell(findCmd)
            if (rc == 0 && out.isNotBlank()) {
                val allPaths = out.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !isExcludedMultiTtsPath(it) && isSafeSubpath(it, activeRoot) }
                    .toList()

                // 先读根目录 engines.yaml（如果存在，用于记录 MultiTTS 引擎管理的正式声明）
                val rootEnginesPath = allPaths.firstOrNull { it == "$activeRoot/engines.yaml" }
                if (rootEnginesPath != null) {
                    val rootEngText = execPrivilegedShell("cat ${shellQuote(rootEnginesPath)}").second
                    if (rootEngText.isNotBlank()) {
                        scannedCount++
                        val decls = runCatching {
                            VoicePackImporter.parseAllEngineHeaders(rootEngText, "")
                        }.getOrDefault(emptyList())
                        for (d in decls) {
                            if (d.code.equals("audios", ignoreCase = true)) continue
                            rootDeclaredEngineCodes.add(d.code.lowercase())
                            val isOnline = OnlineEngineConfigStore.inferIsOnline(d.code, d.type, null, d.param)
                            engineMetaByCode[d.code] = VoicePackImporter.buildOnlineEngineMeta(d, isOnline)
                        }
                    }
                }

                // Step 1: 扫描非音效目录的全部 engines.yaml + config.yaml，拿到真实引擎名、中文名、在线属性与源路径
                val byParent = allPaths.groupBy { it.substringBeforeLast('/', "") }
                for ((_, groupPaths) in byParent) {
                    val cfgPath = groupPaths.firstOrNull { it.endsWith("/config.yaml") } ?: continue
                    val engPath = groupPaths.firstOrNull { it.endsWith("/engines.yaml") }
                    val cfgText = execPrivilegedShell("cat ${shellQuote(cfgPath)}").second
                    if (cfgText.isBlank()) continue
                    val engText = engPath?.let { execPrivilegedShell("cat ${shellQuote(it)}").second }
                    scannedCount++
                    val pack = runCatching {
                        VoicePackImporter.parseYamlPairRich(engText, cfgText)
                    }.getOrNull() ?: continue

                    for (meta in pack.engines) {
                        if (meta.engineCode.equals("audios", ignoreCase = true)) continue
                        engineMetaByCode.putIfAbsent(meta.engineCode, meta)
                    }
                    voiceParams.putAll(pack.voiceParams)
                    for (v in pack.voices) {
                        if (v.engineCode.equals("audios", ignoreCase = true)) continue
                        if (v.isOnline) onlineIds.add(v.id)
                        voiceSourcePaths.putIfAbsent(v.id, cfgPath)
                        configVoices.putIfAbsent(v.id, v)
                    }
                }

                // Step 2: voice_pool.yaml 仅作为次级展示名/描述补全字典，绝不作为主名单覆盖 config.yaml 或活体数据库
                val poolPaths = allPaths.filter { it.endsWith("/voice_pool.yaml") || it == "$activeRoot/voice_pool.yaml" }
                for (p in poolPaths) {
                    val content = execPrivilegedShell("cat ${shellQuote(p)}").second
                    if (content.isBlank()) continue
                    scannedCount++
                    val pack = runCatching {
                        VoicePackImporter.parseVoicePoolYamlRich(content)
                    }.getOrNull() ?: continue
                    for (v in pack.voices) {
                        if (v.engineCode.equals("audios", ignoreCase = true)) continue
                        poolMetaVoices.putIfAbsent(v.id, v)
                    }
                }
            }
        }

        if (liveTtsVoices.isEmpty() && configVoices.isEmpty() && !status.canDirectRead) {
            return@withContext ShizukuReadResult(
                success = false,
                message = status.summary
            )
        }

        val merged = mergeLiveVoicesWithDiskMetadata(
            liveVoices = liveTtsVoices,
            configVoices = configVoices,
            poolMetaVoices = poolMetaVoices,
            engineMetaByCode = engineMetaByCode,
            rootDeclaredEngineCodes = rootDeclaredEngineCodes
        )

        if (merged.isEmpty()) {
            return@withContext ShizukuReadResult(
                success = false,
                scannedFiles = scannedCount,
                sourceRoot = activeRoot.orEmpty(),
                message = if (activeRoot == null && liveTtsVoices.isEmpty()) {
                    "未读取到原版 MultiTTS 活跃音色，请先打开一次 MultiTTS 确认已有音色后重试"
                } else {
                    "读取了 $scannedCount 个配置文件，但未解析出有效音色"
                }
            )
        }

        val activeEngineCodes = merged.map { it.engineCode }.toSet()
        val finalEngines = activeEngineCodes.map { code ->
            engineMetaByCode[code] ?: OnlineEngineMeta(
                engineCode = code,
                engineName = merged.firstOrNull { it.engineCode == code }?.engineName ?: code,
                engineType = if (merged.any { it.engineCode == code && it.isOnline }) "online" else "inner",
                isOnline = merged.any { it.engineCode == code && it.isOnline }
            )
        }
        val finalOnlineIds = merged.filter { it.isOnline }.mapTo(LinkedHashSet()) { it.id }

        val sourceLabel = if (liveTtsVoices.isNotEmpty()) {
            "已与 MultiTTS 实时数据库镜像同步 ${merged.size} 个活跃音色（${activeEngineCodes.size} 个引擎）"
        } else {
            "已从 MultiTTS 配置同步 ${merged.size} 个音色（${activeEngineCodes.size} 个引擎，自动排除音效库）"
        }

        ShizukuReadResult(
            success = true,
            voices = merged,
            onlineEngines = finalEngines,
            onlineVoiceIds = finalOnlineIds,
            voiceParams = voiceParams.filterKeys { k -> merged.any { it.id == k } },
            voiceSourcePaths = voiceSourcePaths.filterKeys { k -> merged.any { it.id == k } },
            scannedFiles = scannedCount,
            sourceRoot = activeRoot.orEmpty(),
            message = sourceLabel
        )
    }

    /**
     * 核心对账逻辑（纯函数，便于单元测试）：
     *   - 当 MultiTTS 实时活体音色列表（TTSService.onGetVoices）非空时，严格以活体名单为唯一真源：
     *     既自动剔除磁盘残留的已卸载/旧 voice_pool 幽灵引擎，又确保所有数据库内活跃引擎（含无 config.yaml 的引擎）100% 不漏导；
     *   - 当实时枚举为空（如超 1MB Binder 上限）时，以 config.yaml 为主（若有根 engines.yaml 声明则按声明引擎过滤），绝不让旧 voice_pool.yaml 覆盖 config.yaml。
     */
    internal fun mergeLiveVoicesWithDiskMetadata(
        liveVoices: List<LiveTtsVoiceSnapshot>,
        configVoices: Map<String, VoiceProfile>,
        poolMetaVoices: Map<String, VoiceProfile>,
        engineMetaByCode: Map<String, OnlineEngineMeta>,
        rootDeclaredEngineCodes: Set<String>
    ): List<VoiceProfile> {
        val configByLowerId = configVoices.values.associateBy { it.id.lowercase() }
        val poolByLowerId = poolMetaVoices.values.associateBy { it.id.lowercase() }
        val engineMetaByLowerCode = engineMetaByCode.entries.associate { it.key.lowercase() to it.value }

        if (liveVoices.isNotEmpty()) {
            val out = LinkedHashMap<String, VoiceProfile>()
            for (lv in liveVoices) {
                val rawName = lv.name.trim()
                if (rawName.isBlank()) continue
                // 过滤 MultiTTS TTSService.onGetVoices 硬编码的虚拟“跟随设置”条目（非真实发音人）
                if (isVirtualMultiTtsVoice(rawName)) continue

                val splitIdx = rawName.indexOf('_')
                val parsedEngineCode = if (splitIdx > 0) rawName.substring(0, splitIdx) else "multitts"
                val parsedSpeakerCode = if (splitIdx > 0) rawName.substring(splitIdx + 1) else rawName
                if (parsedEngineCode.equals("audios", ignoreCase = true) ||
                    parsedEngineCode.equals("audio", ignoreCase = true) ||
                    parsedEngineCode.equals("sfx", ignoreCase = true) ||
                    parsedEngineCode.equals("sound", ignoreCase = true) ||
                    parsedEngineCode.equals("sounds", ignoreCase = true) ||
                    parsedEngineCode.equals("effects", ignoreCase = true)
                ) continue

                val parsedFeatures = parseMultiTtsVoiceFeatures(lv.features, rawName)
                if (parsedFeatures.isAudioEffect) continue

                val diskHit = configByLowerId[rawName.lowercase()]
                    ?: poolByLowerId[rawName.lowercase()]
                val meta = engineMetaByLowerCode[parsedEngineCode.lowercase()]

                if (diskHit != null) {
                    val realEngineName = meta?.engineName?.takeIf { it.isNotBlank() }
                        ?: diskHit.engineName.takeIf { it.isNotBlank() && !it.equals(parsedEngineCode, ignoreCase = true) }
                        ?: VoicePackImporter.resolveReadableEngineName(parsedEngineCode)
                    val realOnline = diskHit.isOnline || lv.isNetworkRequired || parsedFeatures.isOnline || (meta?.isOnline == true)
                    out.putIfAbsent(
                        diskHit.id,
                        diskHit.copy(
                            engineName = realEngineName,
                            speakerName = "$realEngineName•${diskHit.displayName}",
                            isOnline = realOnline
                        )
                    )
                } else {
                    // 磁盘上没有对应 config.yaml（如 IssTTS/Samsung/Vocalizer 或自定义/内置条目），从活体 Voice.features 提取真实信息
                    val extractedName = parsedFeatures.displayName?.takeIf { it.isNotBlank() && !isOpaqueInternalId(it) }
                    // 对无标准引擎前缀的纯数字/时间戳内部 ID（如 4-1684922056958383），若无法提取出真实可读名称则过滤
                    if (isOpaqueInternalId(rawName) && extractedName == null) continue

                    val displayName = extractedName ?: parsedSpeakerCode
                    val desc = parsedFeatures.desc.orEmpty()
                    val engineName = meta?.engineName?.takeIf { it.isNotBlank() }
                        ?: VoicePackImporter.resolveReadableEngineName(parsedEngineCode)
                    val isOnline = lv.isNetworkRequired ||
                        parsedFeatures.isOnline ||
                        (meta?.isOnline == true) ||
                        OnlineEngineConfigStore.inferIsOnline(parsedEngineCode, "", null, "")
                    val gender = parsedFeatures.gender
                        ?: VoicePackImporter.inferGenderFromDesc(displayName, desc)
                    val pool = VoicePackImporter.classifyPool(parsedEngineCode, parsedSpeakerCode, displayName, desc, gender)
                    val isNarrator = displayName.contains("🎙") || desc.contains("旁白")
                    out.putIfAbsent(
                        rawName,
                        VoiceProfile(
                            id = rawName,
                            engineCode = parsedEngineCode,
                            engineName = engineName,
                            speakerCode = parsedSpeakerCode,
                            displayName = displayName,
                            speakerName = "$engineName•$displayName",
                            desc = desc,
                            sampleRate = 24000,
                            gender = gender,
                            pool = pool,
                            isNarrator = isNarrator,
                            isDuplicateLowQuality = false,
                            tier = VoiceTier.C,
                            naturalnessScore = 80.0,
                            isCustomImported = true,
                            isOnline = isOnline
                        )
                    )
                }
            }
            if (out.isNotEmpty()) {
                return out.values.toList()
            }
        }

        // 兜底：实时枚举不可用时，严格以 config.yaml 为主（若有根 engines.yaml 声明则按声明引擎过滤，绝不让旧 voice_pool.yaml 覆盖）
        if (configVoices.isNotEmpty()) {
            val filtered = if (rootDeclaredEngineCodes.isNotEmpty()) {
                val matched = configVoices.values.filter { it.engineCode.lowercase() in rootDeclaredEngineCodes }
                if (matched.isNotEmpty()) matched else configVoices.values.toList()
            } else {
                configVoices.values.toList()
            }
            return filtered.map { v ->
                val meta = engineMetaByLowerCode[v.engineCode.lowercase()]
                val realEngineName = meta?.engineName?.takeIf { it.isNotBlank() }
                    ?: v.engineName.takeIf { it.isNotBlank() && !it.equals(v.engineCode, ignoreCase = true) }
                    ?: VoicePackImporter.resolveReadableEngineName(v.engineCode)
                v.copy(
                    engineName = realEngineName,
                    speakerName = "$realEngineName•${v.displayName}"
                )
            }
        }

        return emptyList()
    }

    private data class ParsedLiveFeatures(
        val displayName: String? = null,
        val desc: String? = null,
        val gender: Gender? = null,
        val isOnline: Boolean = false,
        val isAudioEffect: Boolean = false
    )

    private val OPAQUE_NUMERIC_ID_REGEX = Regex("""^(\d+-\d{6,}|\d{6,}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})$""")

    private val AUDIO_EFFECT_FEATURE_TOKENS = setOf(
        "音频", "音效", "音频文件", "本地音频", "audio", "audios", "sfx", "sound", "effect", "effects"
    )

    private val ENGINE_TYPE_FEATURE_TOKENS = setOf(
        "离线", "在线", "本地", "网络", "系统", "插件", "外置", "内置", "默认", "跟随设置", "跟随软件设置",
        "offline", "online", "local", "network", "system", "plugin", "inner", "default", "set"
    )

    private val FEMALE_FEATURE_TOKENS = setOf("女", "女性", "女声", "female", "f", "0")
    private val MALE_FEATURE_TOKENS = setOf("男", "男性", "男声", "male", "m", "1")
    private val NEUTRAL_GENDER_FEATURE_TOKENS = setOf("未知", "中性", "不限", "unknown", "neutral")

    private fun isVirtualMultiTtsVoice(rawName: String): Boolean {
        val trimmed = rawName.trim()
        return trimmed.equals("SET", ignoreCase = true) ||
            trimmed.equals("DEFAULT", ignoreCase = true)
    }

    private fun isOpaqueInternalId(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty() || trimmed.contains('_')) return false
        return OPAQUE_NUMERIC_ID_REGEX.matches(trimmed)
    }

    /**
     * 解析 MultiTTS TTSService.onGetVoices 返回的 Voice.features：
     *   - 兼容 key=value 格式（如 name=小燕、gender=0、desc=温柔女声、type=4）；
     *   - 兼容原版 MultiTTS Speaker.getFeatures() 的纯字符串 HashSet（包含 speaker.name、类型文案、性别文案、可选 desc）。
     */
    private fun parseMultiTtsVoiceFeatures(features: Set<String>, rawVoiceName: String): ParsedLiveFeatures {
        if (features.isEmpty()) return ParsedLiveFeatures()

        val kvName = extractFeatureValue(features, listOf("name=", "displayName=", "speakerName="))
        val kvDesc = extractFeatureValue(features, listOf("desc=", "description=", "group="))
        val kvGender = extractFeatureValue(features, listOf("gender="))
        val kvType = extractFeatureValue(features, listOf("type="))

        var gender: Gender? = when (kvGender?.lowercase()) {
            "0", "female", "女", "女性" -> Gender.FEMALE
            "1", "male", "男", "男性" -> Gender.MALE
            else -> null
        }
        var isOnline = kvType?.lowercase() in setOf("1", "online", "在线", "网络")
        var isAudioEffect = kvType?.lowercase() in setOf("4", "audio", "audios", "sfx", "音频", "音效")

        val plainCandidates = ArrayList<String>()
        for (raw in features) {
            val token = raw.trim()
            if (token.isEmpty() || token.contains('=')) continue
            val lower = token.lowercase()
            when {
                lower in AUDIO_EFFECT_FEATURE_TOKENS -> isAudioEffect = true
                lower in FEMALE_FEATURE_TOKENS -> if (gender == null) gender = Gender.FEMALE
                lower in MALE_FEATURE_TOKENS -> if (gender == null) gender = Gender.MALE
                lower in NEUTRAL_GENDER_FEATURE_TOKENS -> Unit
                lower in ENGINE_TYPE_FEATURE_TOKENS -> {
                    if (lower == "在线" || lower == "网络" || lower == "online" || lower == "network") {
                        isOnline = true
                    }
                }
                token.equals(rawVoiceName, ignoreCase = true) -> Unit
                else -> plainCandidates.add(token)
            }
        }

        var resolvedName = kvName?.takeIf { it.isNotBlank() }
        var resolvedDesc = kvDesc?.takeIf { it.isNotBlank() }

        if (resolvedName == null && plainCandidates.isNotEmpty()) {
            // HashSet 无序：通常 speaker.name 比 desc 更短（1~14 字且不含长句标点），优先取较短项作为展示名
            val sorted = plainCandidates.sortedWith(
                compareBy<String>({ it.length > 16 }, { it.length }, { it })
            )
            resolvedName = sorted.first()
            if (resolvedDesc == null && sorted.size > 1) {
                resolvedDesc = sorted.drop(1).joinToString(" · ")
            }
        } else if (resolvedDesc == null && plainCandidates.isNotEmpty()) {
            resolvedDesc = plainCandidates.firstOrNull { !it.equals(resolvedName, ignoreCase = true) }
        }

        return ParsedLiveFeatures(
            displayName = resolvedName,
            desc = resolvedDesc,
            gender = gender,
            isOnline = isOnline,
            isAudioEffect = isAudioEffect
        )
    }

    private fun extractFeatureValue(features: Set<String>, prefixes: List<String>): String? {
        for (p in prefixes) {
            val hit = features.firstOrNull { it.startsWith(p, ignoreCase = true) }
            if (hit != null) return hit.substring(p.length).trim()
        }
        return null
    }

    /** 直接绑定原版 org.nobody.multitts 的 TextToSpeechService，获取其 AppDatabase 实时活跃音色表 */
    private suspend fun queryLiveMultiTtsVoices(context: Context): List<LiveTtsVoiceSnapshot> {
        return queryLiveMultiTtsVoicesWithStatus(context).second
    }

    private suspend fun queryLiveMultiTtsVoicesWithStatus(
        context: Context
    ): Pair<Boolean, List<LiveTtsVoiceSnapshot>> {
        val installed = runCatching {
            context.packageManager.getPackageInfo("org.nobody.multitts", 0)
            true
        }.getOrDefault(false)
        if (!installed) return false to emptyList()

        val ready = CompletableDeferred<Boolean>()
        var tts: TextToSpeech? = null
        return try {
            tts = TextToSpeech(
                context.applicationContext,
                { status -> ready.complete(status == TextToSpeech.SUCCESS) },
                "org.nobody.multitts"
            )
            val ok = withTimeoutOrNull(6000L) { ready.await() } == true
            if (!ok) return false to emptyList()
            val rawVoices = runCatching { tts.voices }.getOrNull().orEmpty()
            true to rawVoices.map { v ->
                LiveTtsVoiceSnapshot(
                    name = v.name.orEmpty(),
                    isNetworkRequired = v.isNetworkConnectionRequired,
                    features = v.features.orEmpty()
                )
            }
        } catch (_: Throwable) {
            false to emptyList()
        } finally {
            runCatching { tts?.shutdown() }
        }
    }

    /**
     * 轻量检测原版 MultiTTS 当前真正存在的音色 ID 集合（优先活体 TTSService，其次 Shizuku/Root 磁盘）。
     * 若既无法绑定 MultiTTS 又无法直读磁盘（如未安装或无权限），返回 null 以避免误标已有音色。
     */
    suspend fun queryInstalledMultiTtsVoiceIds(context: Context): Set<String>? = withContext(Dispatchers.IO) {
        val (boundOk, liveSnapshots) = queryLiveMultiTtsVoicesWithStatus(context)
        if (boundOk && liveSnapshots.isNotEmpty()) {
            val filtered = LinkedHashSet<String>()
            for (lv in liveSnapshots) {
                val rawName = lv.name.trim()
                if (rawName.isBlank() || isVirtualMultiTtsVoice(rawName)) continue
                val enginePrefix = rawName.substringBefore('_', "")
                if (enginePrefix.equals("audios", ignoreCase = true) ||
                    enginePrefix.equals("audio", ignoreCase = true) ||
                    enginePrefix.equals("sfx", ignoreCase = true) ||
                    enginePrefix.equals("sound", ignoreCase = true) ||
                    enginePrefix.equals("sounds", ignoreCase = true) ||
                    enginePrefix.equals("effects", ignoreCase = true)
                ) continue
                val parsedFeatures = parseMultiTtsVoiceFeatures(lv.features, rawName)
                if (parsedFeatures.isAudioEffect) continue
                val extractedName = parsedFeatures.displayName?.takeIf { it.isNotBlank() && !isOpaqueInternalId(it) }
                if (isOpaqueInternalId(rawName) && extractedName == null) continue
                filtered.add(rawName)
            }
            return@withContext filtered
        }

        val status = inspectStatus(context)
        val activeRoot = if (status.canDirectRead) findActiveMultiTtsRoot() else null
        if (activeRoot != null) {
            val safeRoot = shellQuote(activeRoot)
            val findCmd = "find $safeRoot -maxdepth 5 -type f \\( -name 'voice_pool.yaml' -o -name 'config.yaml' \\) 2>/dev/null"
            val (rc, out) = execPrivilegedShell(findCmd)
            if (rc == 0 && out.isNotBlank()) {
                val ids = LinkedHashSet<String>()
                var scannedFiles = 0
                val allPaths = out.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() && !isExcludedMultiTtsPath(it) && isSafeSubpath(it, activeRoot) }
                    .toList()
                for (path in allPaths) {
                    val content = execPrivilegedShell("cat ${shellQuote(path)}").second
                    if (content.isBlank()) continue
                    scannedFiles++
                    val pack = runCatching {
                        if (path.endsWith("voice_pool.yaml")) {
                            VoicePackImporter.parseVoicePoolYamlRich(content)
                        } else {
                            VoicePackImporter.parseYamlPairRich(null, content)
                        }
                    }.getOrNull() ?: continue
                    for (v in pack.voices) {
                        if (!v.engineCode.equals("audios", ignoreCase = true)) {
                            ids.add(v.id)
                        }
                    }
                }
                if (scannedFiles > 0) {
                    return@withContext ids
                }
            }
        }
        null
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

        val findCmd = "find ${shellQuote(activeRoot)} -maxdepth 4 -type f \\( -name 'voice_pool.yaml' -o -name 'config.yaml' \\) 2>/dev/null"
        val (rc, out) = execPrivilegedShell(findCmd)
        if (rc != 0 || out.isBlank()) {
            return@withContext false to "未扫描到 MultiTTS 配置文件"
        }

        val candidatePaths = out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !isExcludedMultiTtsPath(it) && isSafeSubpath(it, activeRoot) }
            .toMutableList()
        if (isSafeSubpath(sourceHintPath, activeRoot) && sourceHintPath !in candidatePaths) {
            candidatePaths.add(0, sourceHintPath)
        }

        var modifiedFiles = 0
        val engineDirsToCheck = LinkedHashSet<String>()

        for (path in candidatePaths) {
            val content = execPrivilegedShell("cat ${shellQuote(path)}").second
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

        // 清理同目录下独立命名的模型文件（严格白名单校验 speakerCode 与子路径，防止注入与通配符误删）
        val safeCode = speakerCode.trim()
        if (isSafeSpeakerCodeForDeletion(safeCode)) {
            for (dir in engineDirsToCheck) {
                if (!isSafeSubpath(dir, activeRoot)) continue
                val baseQuoted = shellQuote("$dir/$safeCode")
                execPrivilegedShell(
                    "for ext in bin onnx pt wav mp3; do " +
                        "f=$baseQuoted.\$ext; " +
                        "if [ -f \"\$f\" ]; then rm -f \"\$f\"; fi; " +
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
            val check = execPrivilegedShell("test -d ${shellQuote(dir)} && echo OK")
            check.first == 0 && check.second.contains("OK")
        }
    }

    private val SAFE_SPEAKER_CODE_REGEX = Regex("^[A-Za-z0-9._-]{1,128}$")

    internal fun shellQuote(arg: String): String {
        return "'${arg.replace("'", "'\\''")}'"
    }

    internal fun isSafeSubpath(path: String, rootDir: String): Boolean {
        val clean = path.trim()
        val cleanRoot = rootDir.trimEnd('/')
        if (clean.isEmpty() || cleanRoot.isEmpty()) return false
        if (clean.contains('\u0000') || clean.contains('\n') || clean.contains('\r')) return false
        if (clean.split('/').any { it == ".." }) return false
        return clean == cleanRoot || clean.startsWith("$cleanRoot/")
    }

    internal fun isSafeSpeakerCodeForDeletion(code: String): Boolean {
        val trimmed = code.trim()
        if (!SAFE_SPEAKER_CODE_REGEX.matches(trimmed)) return false
        return !trimmed.contains("..")
    }

    private fun writeTextWithBackup(targetPath: String, content: String): Boolean {
        val b64 = android.util.Base64.encodeToString(
            content.toByteArray(StandardCharsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        // 为避免超长参数触发 ARG_MAX，采用标准输入喂给 base64 -d
        val quotedTarget = shellQuote(targetPath)
        val quotedBackup = shellQuote("${targetPath}.bak")
        val cmd = "if [ -f $quotedTarget ]; then cp $quotedTarget $quotedBackup; fi && base64 -d > $quotedTarget"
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
