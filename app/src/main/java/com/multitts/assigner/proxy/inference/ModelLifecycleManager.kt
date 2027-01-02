package com.multitts.assigner.proxy.inference

import android.content.Context
import android.os.Debug
import com.multitts.assigner.data.model.ScanProgress
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.OnnxBertNer
import com.multitts.assigner.engine.OnnxDialogueAttributor
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.ProxySettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger

enum class ModelHealthState {
    PAUSED,
    UNLOADED,
    LOADED_READY,
    ERROR
}

data class UnloadMemoryReport(
    val hadLoadedModels: Boolean,
    val beforeNativeMb: Int,
    val afterNativeMb: Int,
    val freedNativeMb: Int
)

data class ModelRuntimeStatus(
    val healthState: ModelHealthState = ModelHealthState.UNLOADED,
    val isPaused: Boolean = false,
    val onnxNerLoaded: Boolean = false,
    val onnxAttributorLoaded: Boolean = false,
    val localLlmConfigured: Boolean = false,
    val localLlmLoadedInMemory: Boolean = false,
    val lastLoadError: String? = null,
    val lastLoadMs: Long = 0L,
    val lastInferMs: Long = 0L,
    val lastActionNote: String = "所有模型未加载，当前 0MB 驻留",
    val lastUnloadReport: UnloadMemoryReport? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    val hasAnyModelInMemory: Boolean
        get() = onnxNerLoaded || onnxAttributorLoaded || localLlmLoadedInMemory
}

/**
 * 全应用统一互斥模型生命周期管理器：
 *   1. 由「书库配角扫描」与「听书智能代理」共同复用单份 12 层 ONNX BERT 实例，杜绝内存双倍占用；
 *   2. 支持手动「暂停模型」锁定（立即释放全部内存并阻止听书/预读/复核自动重载）；
 *   3. 任意入口加载模型后自动按需启动空闲看门狗，全部模型卸载完毕后看门狗立即退出，待机 0 唤醒；
 *   4. 暴露实时可观测的 [runtimeStatus]，支持前端精准确认是否已完全卸载与真实异常原因。
 */
class ModelLifecycleManager(
    private val context: Context?,
    private val nerModelData: NerModelData
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var onnxNer: OnnxBertNer? = null
    private var onnxAttributor: OnnxDialogueAttributor? = null
    private var localLlm: LocalLlmBackend? = null
    private var currentLlmKey: String = ""
    private var currentCustomFactory: ((ProxySettings) -> LocalLlmBackend)? = null
    @Volatile
    private var lastActivityMs: Long = System.currentTimeMillis()
    @Volatile
    private var idleLimitMs: Long = 3 * 60_000L
    @Volatile
    private var modelsPaused: Boolean = false
    private var watchdogJob: Job? = null
    private var currentOnnxThreads: Int = -1
    private val activeLongTaskCount = AtomicInteger(0)
    @Volatile
    private var activeLongTaskLabel: String = ""

    private val _runtimeStatus = MutableStateFlow(ModelRuntimeStatus())
    val runtimeStatus: StateFlow<ModelRuntimeStatus> = _runtimeStatus.asStateFlow()

    /** 可注入测试用的自定义 LocalLlmBackend */
    var customLlmFactory: ((ProxySettings) -> LocalLlmBackend)? = null

    /** 空闲自动全部卸载完成时的可选回调（供外部联动释放其他资源） */
    var onIdleUnloadComplete: (() -> Unit)? = null

    fun isModelPaused(): Boolean = modelsPaused

    /** 检测本机是否真实安装了本地小模型（.gguf 文件存在且非空，或测试注入了 customLlmFactory） */
    fun hasInstalledLocalLlm(settings: ProxySettings): Boolean {
        if (customLlmFactory != null) return true
        val path = settings.ggufModelPath.trim()
        if (path.isEmpty()) return false
        val f = File(path)
        return f.exists() && f.isFile && f.length() > 0L
    }

    fun setInitialPausedState(paused: Boolean) {
        modelsPaused = paused
        publishStatus(
            note = if (paused) "端侧模型已暂停（已锁定禁止自动加载）" else "模型按需待命 (0MB 驻留)"
        )
    }

    fun touchActivity() {
        lastActivityMs = System.currentTimeMillis()
    }

    /** 是否存在正在运行的离线长任务（剧本预标注、小模型复核、全书扫描等） */
    fun hasActiveLongTask(): Boolean = activeLongTaskCount.get() > 0

    /** 登记长任务租约：期间禁止空闲看门狗与听书空闲休眠自动卸载端侧模型 */
    fun beginLongTask(label: String = "后台推理任务") {
        activeLongTaskCount.incrementAndGet()
        if (label.isNotBlank()) {
            activeLongTaskLabel = label
        }
        touchActivity()
    }

    /** 释放长任务租约：全部长任务结束后重新按需激活空闲自动卸载计时 */
    fun endLongTask() {
        val remaining = activeLongTaskCount.updateAndGet { cur -> if (cur > 0) cur - 1 else 0 }
        if (remaining == 0) {
            activeLongTaskLabel = ""
        }
        touchActivity()
        if (remaining == 0 && hasAnyActiveModelOrHandle()) {
            ensureWatchdogRunning()
        }
    }

    /** 在长任务保护租约内执行挂起代码块，确保任意异常/取消路径都会成对释放租约 */
    suspend inline fun <T> withActiveLongTask(label: String, block: () -> T): T {
        beginLongTask(label)
        return try {
            block()
        } finally {
            endLongTask()
        }
    }

    /** 仅当当前无活跃长任务时执行空闲卸载，避免听书空闲休眠误杀正在进行的预标注/复核模型 */
    @Synchronized
    fun unloadAllIfIdle(reason: String): Boolean {
        if (hasActiveLongTask()) {
            touchActivity()
            return false
        }
        unloadAllInternal(reason)
        return true
    }

    /** 配置空闲卸载时长；仅在当前已有模型驻留时按需启动看门狗，无模型时不空转唤醒 CPU */
    fun startIdleWatchdog(idleMinutes: Int) {
        idleLimitMs = (idleMinutes.coerceAtLeast(1)) * 60_000L
        if (hasAnyActiveModelOrHandle()) {
            ensureWatchdogRunning()
        }
    }

    @Synchronized
    private fun hasAnyActiveModelOrHandle(): Boolean =
        onnxNer != null || onnxAttributor != null || localLlm != null

    @Synchronized
    private fun ensureWatchdogRunning() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(30_000L)
                if (!hasAnyActiveModelOrHandle()) {
                    // 已无任何常驻模型或句柄，立刻退出看门狗实现待机 0 唤醒
                    break
                }
                if (hasActiveLongTask()) {
                    // 后台预标注/扫描/复核任务进行中，持续刷新活动时间戳，绝不中途卸载模型
                    touchActivity()
                    continue
                }
                if (System.currentTimeMillis() - lastActivityMs >= idleLimitMs) {
                    if (hasActiveLongTask()) {
                        touchActivity()
                        continue
                    }
                    unloadAllWithReport(reason = "空闲超时自动卸载全部模型")
                    runCatching { onIdleUnloadComplete?.invoke() }
                    break
                }
            }
            synchronized(this@ModelLifecycleManager) {
                if (watchdogJob?.isActive != true) {
                    watchdogJob = null
                }
            }
        }
    }

    @Synchronized
    private fun stopWatchdogIfIdle() {
        if (!hasAnyActiveModelOrHandle()) {
            watchdogJob?.cancel()
            watchdogJob = null
        }
    }

    /** 手动暂停所有端侧模型：立即卸载内存并锁定，阻止一切后台/听书/预读自动重新加载 */
    @Synchronized
    fun pauseAllModels(): UnloadMemoryReport {
        modelsPaused = true
        return unloadAllInternal(reason = "已暂停端侧模型并释放内存（不会自动重载）")
    }

    /** 恢复端侧模型按需加载能力，并重置此前的加载失败熔断 */
    @Synchronized
    fun resumeModels() {
        modelsPaused = false
        runCatching { localLlm?.resetLoadFailureCircuitBreaker() }
        publishStatus(note = "已恢复端侧模型，将按需自动加载")
    }

    /** 刷新当前实时运行快照（供自检、推理完成或界面进入前台时同步状态） */
    @Synchronized
    fun refreshRuntimeStatus(note: String? = null) {
        publishStatus(note = note)
    }

    /** 切换模式时主动清理不再需要的引擎内存；SMART_HYBRID 模式允许 ONNX 与 GGUF 协同常驻 */
    @Synchronized
    fun onModeChanged(newMode: InferenceMode) {
        when (newMode) {
            InferenceMode.LIGHT_ONNX -> {
                runCatching { localLlm?.release() }
                localLlm = null
                currentLlmKey = ""
            }
            InferenceMode.SMART_HYBRID -> {
                touchActivity()
            }
            InferenceMode.ENHANCED_LOCAL_LLM -> {
                runCatching { onnxNer?.close() }
                onnxNer = null
                currentOnnxThreads = -1
                runCatching { onnxAttributor?.close() }
                onnxAttributor = null
            }
        }
        stopWatchdogIfIdle()
        publishStatus()
    }

    @Synchronized
    fun releaseOnnxNerNow() {
        runCatching { onnxNer?.close() }
        onnxNer = null
        currentOnnxThreads = -1
        stopWatchdogIfIdle()
        publishStatus()
    }

    @Synchronized
    fun acquireOnnxNerOrNull(
        onProgress: ((ScanProgress) -> Unit)? = null,
        preferredThreads: Int? = null,
        allowCoResideWithLlm: Boolean = false
    ): OnnxBertNer? {
        if (modelsPaused) return null
        touchActivity()
        if (!allowCoResideWithLlm && localLlm != null) {
            runCatching { localLlm?.release() }
            localLlm = null
            currentLlmKey = ""
        }
        val targetThreads = (preferredThreads ?: (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
            .coerceIn(1, 4)
        if (onnxNer != null && currentOnnxThreads == targetThreads) {
            ensureWatchdogRunning()
            return onnxNer
        }
        if (onnxNer != null) {
            runCatching { onnxNer?.close() }
            onnxNer = null
        }
        val ctx = context ?: return null

        val created = runCatching {
            val modelFile = ensureAssetCopied(ctx, "ner/model.int8.onnx", "model.int8.onnx", onProgress)
            onProgress?.invoke(
                ScanProgress(
                    stage = "加载 12 层网文专精 NER 引擎",
                    progress = 0.05f,
                    detail = "正在构建 ${targetThreads} 线程低占用推理会话..."
                )
            )
            ctx.assets.open("ner/vocab.txt").use { vocabStream ->
                ctx.assets.open("ner/config.json").use { cfgStream ->
                    runCatching { ctx.assets.open("ner/common_bigrams.txt") }.getOrNull().use { bigramsStream ->
                        OnnxBertNer(
                            modelFilePath = modelFile.absolutePath,
                            vocabStream = vocabStream,
                            configStream = cfgStream,
                            auxModel = nerModelData,
                            numThreads = targetThreads,
                            commonBigramsStream = bigramsStream
                        ).also {
                            onnxNer = it
                            currentOnnxThreads = targetThreads
                        }
                    }
                }
            }
        }.getOrNull()
        if (created != null) {
            ensureWatchdogRunning()
        }
        publishStatus()
        return created
    }

    /** 按需加载轻量离线 12 层双向 RoBERTa 对白与心理归属 ONNX 分类器 */
    @Synchronized
    fun acquireOnnxAttributorOrNull(
        allowCoResideWithLlm: Boolean = false
    ): OnnxDialogueAttributor? {
        if (modelsPaused) return null
        touchActivity()
        if (!allowCoResideWithLlm && localLlm != null) {
            runCatching { localLlm?.release() }
            localLlm = null
            currentLlmKey = ""
        }
        onnxAttributor?.let {
            ensureWatchdogRunning()
            return it
        }
        val ctx = context ?: return null
        val targetThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        val created = runCatching {
            val modelFile = ensureAssetCopied(ctx, "attribution/speaker_cls.int8.onnx", "speaker_cls.int8.onnx", null)
            ctx.assets.open("attribution/vocab.txt").use { vocabStream ->
                OnnxDialogueAttributor(
                    modelFilePath = modelFile.absolutePath,
                    vocabStream = vocabStream,
                    numThreads = targetThreads
                ).also {
                    onnxAttributor = it
                }
            }
        }.getOrNull()
        if (created != null) {
            ensureWatchdogRunning()
        }
        publishStatus()
        return created
    }

    @Synchronized
    fun acquireLocalLlmOrNull(
        settings: ProxySettings,
        allowCoResideWithOnnx: Boolean = false,
        ignorePauseForDiagnostic: Boolean = false
    ): LocalLlmBackend? {
        if (modelsPaused && !ignorePauseForDiagnostic) return null
        touchActivity()
        if (!allowCoResideWithOnnx && settings.inferenceMode != InferenceMode.SMART_HYBRID) {
            if (onnxNer != null) {
                runCatching { onnxNer?.close() }
                onnxNer = null
                currentOnnxThreads = -1
            }
            if (onnxAttributor != null) {
                runCatching { onnxAttributor?.close() }
                onnxAttributor = null
            }
        }
        val factory = customLlmFactory
        val key = "${settings.localLlmEndpoint}|${settings.ggufModelPath}"
        if (localLlm != null && currentLlmKey == key && currentCustomFactory === factory) {
            localLlm!!.updateTimeouts(
                realtimeTimeoutMs = settings.localLlmTimeoutMs,
                offlineTimeoutMs = settings.localLlmOfflineTimeoutMs
            )
            ensureWatchdogRunning()
            publishStatus()
            return localLlm
        }
        runCatching { localLlm?.release() }
        localLlm = if (factory != null) {
            factory(settings)
        } else {
            LocalLlamaServerBackend(
                endpointBaseUrl = settings.localLlmEndpoint,
                ggufModelPath = settings.ggufModelPath,
                timeoutMs = settings.localLlmTimeoutMs,
                offlineTimeoutMs = settings.localLlmOfflineTimeoutMs,
                onActivityPulse = { touchActivity() }
            )
        }
        currentLlmKey = key
        currentCustomFactory = factory
        ensureWatchdogRunning()
        publishStatus()
        return localLlm
    }

    /** 热更新已驻留内存的端侧大模型超时配置（0 重载，立即生效） */
    @Synchronized
    fun updateLocalLlmTimeouts(realtimeTimeoutMs: Long, offlineTimeoutMs: Long) {
        localLlm?.updateTimeouts(realtimeTimeoutMs, offlineTimeoutMs)
    }

    @Synchronized
    fun unloadAll() {
        unloadAllInternal(reason = "已卸载全部端侧模型，当前 0MB 驻留")
    }

    @Synchronized
    fun unloadAllWithReport(reason: String = "已手动卸载全部端侧模型"): UnloadMemoryReport {
        return unloadAllInternal(reason)
    }

    private fun unloadAllInternal(reason: String): UnloadMemoryReport {
        val hadLoaded = onnxNer != null || onnxAttributor != null || localLlm?.isModelLoadedInMemory() == true
        val beforeMb = readNativeAllocatedMbSafe()
        runCatching { onnxNer?.close() }
        onnxNer = null
        currentOnnxThreads = -1
        runCatching { onnxAttributor?.close() }
        onnxAttributor = null
        runCatching { localLlm?.release() }
        localLlm = null
        currentLlmKey = ""
        currentCustomFactory = null
        stopWatchdogIfIdle()
        val afterMb = readNativeAllocatedMbSafe()
        val freed = (beforeMb - afterMb).coerceAtLeast(0)
        val report = UnloadMemoryReport(
            hadLoadedModels = hadLoaded,
            beforeNativeMb = beforeMb,
            afterNativeMb = afterMb,
            freedNativeMb = freed
        )
        val detailNote = if (hadLoaded) {
            if (freed > 0) "$reason（Native 内存 ${beforeMb}MB → ${afterMb}MB，释放约 ${freed}MB）"
            else "$reason（Native 句柄已全部释放，当前 ${afterMb}MB）"
        } else {
            if (modelsPaused) "已暂停端侧模型（本就未驻留内存，0MB）"
            else "当前无常驻模型，已确认 0MB 驻留"
        }
        publishStatus(note = detailNote, unloadReport = report)
        return report
    }

    fun activeEngineSummary(): String = when {
        modelsPaused -> "已手动暂停 (0MB 模型驻留)"
        (onnxNer != null || onnxAttributor != null) && localLlm?.isModelLoadedInMemory() == true ->
            "智能协同常驻：ONNX + GGUF（闲置自动释放）"
        onnxNer != null && onnxAttributor != null -> "双 ONNX 轻量引擎已加载 (~190MB)"
        onnxNer != null -> "网文专精 ONNX NER 已加载 (~100MB)"
        onnxAttributor != null -> "轻量 ONNX 对白归属已加载 (~100MB)"
        localLlm?.isModelLoadedInMemory() == true -> "内置 llama.cpp 已加载 GGUF"
        localLlm?.lastLoadError() != null -> "模型加载异常（点此查看详情）"
        localLlm != null -> "端侧 LLM 已配置（按需自动加载）"
        else -> "已完全卸载 / 按需待命 (0MB 驻留)"
    }

    private fun publishStatus(
        note: String? = null,
        unloadReport: UnloadMemoryReport? = _runtimeStatus.value.lastUnloadReport
    ) {
        val nerLoaded = onnxNer != null
        val attrLoaded = onnxAttributor != null
        val llmInst = localLlm
        val llmLoaded = llmInst?.isModelLoadedInMemory() == true
        val llmErr = llmInst?.lastLoadError()
        val health = when {
            modelsPaused -> ModelHealthState.PAUSED
            !llmErr.isNullOrBlank() && !llmLoaded -> ModelHealthState.ERROR
            nerLoaded || attrLoaded || llmLoaded -> ModelHealthState.LOADED_READY
            else -> ModelHealthState.UNLOADED
        }
        val prev = _runtimeStatus.value
        _runtimeStatus.value = ModelRuntimeStatus(
            healthState = health,
            isPaused = modelsPaused,
            onnxNerLoaded = nerLoaded,
            onnxAttributorLoaded = attrLoaded,
            localLlmConfigured = llmInst != null,
            localLlmLoadedInMemory = llmLoaded,
            lastLoadError = llmErr,
            lastLoadMs = llmInst?.lastLoadMs() ?: prev.lastLoadMs,
            lastInferMs = llmInst?.lastInferenceMs() ?: prev.lastInferMs,
            lastActionNote = note ?: prev.lastActionNote,
            lastUnloadReport = unloadReport,
            updatedAtMs = System.currentTimeMillis()
        )
    }

    private fun readNativeAllocatedMbSafe(): Int {
        return runCatching {
            (Debug.getNativeHeapAllocatedSize() / (1024L * 1024L)).toInt().coerceAtLeast(0)
        }.getOrDefault(0)
    }

    private fun ensureAssetCopied(
        ctx: Context,
        assetPath: String,
        fileName: String,
        onProgress: ((ScanProgress) -> Unit)?
    ): File {
        val dir = File(ctx.filesDir, "models").apply { mkdirs() }
        val out = File(dir, fileName)
        val assetSize = runCatching {
            ctx.assets.openFd(assetPath).use { it.length }
        }.getOrDefault(-1L)

        val sizeMatched = out.exists() && if (assetSize > 0L) out.length() == assetSize else out.length() > 1024L
        if (!sizeMatched) {
            onProgress?.invoke(
                ScanProgress(
                    stage = "初始化 12 层深度学习模型",
                    progress = 0.03f,
                    detail = "首次加载正在准备本地神经网络权重 (~98MB)..."
                )
            )
            val tmp = File(dir, "$fileName.tmp")
            ctx.assets.open(assetPath).use { input ->
                FileOutputStream(tmp).use { fos ->
                    input.copyTo(fos, bufferSize = 256 * 1024)
                }
            }
            if (out.exists()) out.delete()
            tmp.renameTo(out)
        }
        return out
    }
}
