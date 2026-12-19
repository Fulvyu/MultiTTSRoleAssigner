package com.multitts.assigner.proxy.inference

import android.content.Context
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream

/**
 * 全应用统一互斥模型生命周期管理器：
 *   1. 由「书库配角扫描」与「听书智能代理」共同复用单份 12 层 ONNX BERT 实例，杜绝内存双倍占用；
 *   2. 严格保证轻量档 (ONNX BERT) 与增强档 (端侧小 LLM) 互斥驻留内存，切换档位时立刻释放旧引擎；
 *   3. 监听空闲时间，超过配置分钟数（默认 3 分钟）自动卸载大模型释放 RAM，防止多进程同驻被系统查杀。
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
    @Volatile
    private var lastActivityMs: Long = System.currentTimeMillis()
    @Volatile
    private var idleLimitMs: Long = 5 * 60_000L
    private var watchdogJob: Job? = null

    /** 可注入测试用的自定义 LocalLlmBackend */
    var customLlmFactory: ((ProxySettings) -> LocalLlmBackend)? = null

    fun touchActivity() {
        lastActivityMs = System.currentTimeMillis()
    }

    fun startIdleWatchdog(idleMinutes: Int) {
        idleLimitMs = (idleMinutes.coerceAtLeast(1)) * 60_000L
        if (watchdogJob?.isActive == true) return
        watchdogJob = scope.launch {
            while (isActive) {
                delay(30_000L)
                if (System.currentTimeMillis() - lastActivityMs >= idleLimitMs) {
                    unloadAll()
                }
            }
        }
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
                // 16GB 手机智能切换模式：允许 ONNX (~100MB) 与 0.5B GGUF (~550MB) 协同常驻，闲置 5 分钟后统一自动释放
                touchActivity()
            }
            InferenceMode.ENHANCED_LOCAL_LLM -> {
                runCatching { onnxNer?.close() }
                onnxNer = null
                runCatching { onnxAttributor?.close() }
                onnxAttributor = null
            }
        }
    }

    private var currentOnnxThreads: Int = -1

    @Synchronized
    fun releaseOnnxNerNow() {
        runCatching { onnxNer?.close() }
        onnxNer = null
        currentOnnxThreads = -1
    }

    @Synchronized
    fun acquireOnnxNerOrNull(
        onProgress: ((ScanProgress) -> Unit)? = null,
        preferredThreads: Int? = null,
        allowCoResideWithLlm: Boolean = false
    ): OnnxBertNer? {
        touchActivity()
        if (!allowCoResideWithLlm && localLlm != null) {
            runCatching { localLlm?.release() }
            localLlm = null
            currentLlmKey = ""
        }
        val targetThreads = (preferredThreads ?: (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
            .coerceIn(1, 4)
        if (onnxNer != null && currentOnnxThreads == targetThreads) {
            return onnxNer
        }
        if (onnxNer != null) {
            runCatching { onnxNer?.close() }
            onnxNer = null
        }
        val ctx = context ?: return null

        return runCatching {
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
    }

    /** 按需加载轻量离线 12 层双向 RoBERTa 对白与心理归属 ONNX 分类器 */
    @Synchronized
    fun acquireOnnxAttributorOrNull(
        allowCoResideWithLlm: Boolean = false
    ): OnnxDialogueAttributor? {
        touchActivity()
        if (!allowCoResideWithLlm && localLlm != null) {
            runCatching { localLlm?.release() }
            localLlm = null
            currentLlmKey = ""
        }
        onnxAttributor?.let { return it }
        val ctx = context ?: return null
        val targetThreads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
        return runCatching {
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
    }

    @Synchronized
    fun acquireLocalLlmOrNull(
        settings: ProxySettings,
        allowCoResideWithOnnx: Boolean = false
    ): LocalLlmBackend? {
        touchActivity()
        if (!allowCoResideWithOnnx && settings.inferenceMode != InferenceMode.SMART_HYBRID) {
            if (onnxNer != null) {
                runCatching { onnxNer?.close() }
                onnxNer = null
            }
            if (onnxAttributor != null) {
                runCatching { onnxAttributor?.close() }
                onnxAttributor = null
            }
        }
        val factory = customLlmFactory
        val key = "${settings.localLlmEndpoint}|${settings.ggufModelPath}|${settings.localLlmTimeoutMs}"
        if (localLlm != null && currentLlmKey == key) {
            return localLlm
        }
        runCatching { localLlm?.release() }
        localLlm = if (factory != null) {
            factory(settings)
        } else {
            LocalLlamaServerBackend(
                endpointBaseUrl = settings.localLlmEndpoint,
                ggufModelPath = settings.ggufModelPath,
                timeoutMs = settings.localLlmTimeoutMs
            )
        }
        currentLlmKey = key
        return localLlm
    }

    @Synchronized
    fun unloadAll() {
        runCatching { onnxNer?.close() }
        onnxNer = null
        runCatching { onnxAttributor?.close() }
        onnxAttributor = null
        runCatching { localLlm?.release() }
        localLlm = null
        currentLlmKey = ""
    }

    fun activeEngineSummary(): String = when {
        (onnxNer != null || onnxAttributor != null) && localLlm?.isModelLoadedInMemory() == true ->
            "智能协同常驻：ONNX + GGUF（闲置自动释放）"
        onnxNer != null && onnxAttributor != null -> "双 ONNX 轻量引擎已加载 (~190MB)"
        onnxNer != null -> "网文专精 ONNX NER 已加载 (~100MB)"
        onnxAttributor != null -> "轻量 ONNX 对白归属已加载 (~100MB)"
        localLlm?.isModelLoadedInMemory() == true -> "内置 llama.cpp 已加载 GGUF"
        localLlm != null -> "端侧 LLM 已配置（按需自动加载）"
        else -> "当前按需待命 (0MB 模型驻留)"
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
