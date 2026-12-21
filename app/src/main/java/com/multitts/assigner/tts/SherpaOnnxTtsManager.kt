package com.multitts.assigner.tts

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.voicepack.InstalledVoicePack
import com.multitts.assigner.voicepack.OfflineModelArchitecture
import java.io.File

/**
 * 离线语音模型推理抽象（便于 JVM 单元测试注入 Fake 后端验证 LRU 淘汰与并发隔离）。
 */
interface OfflineTtsBackend {
    fun synthesize(text: String, speakerId: Int, speed: Float): ByteArray?
    fun numSpeakers(): Int
    fun sampleRate(): Int
    fun release()
}

data class LoadedOfflineModelsSnapshot(
    val loadedCount: Int,
    val maxCapacity: Int,
    val loadedPackNames: List<String>,
    val estimatedNativeMb: Int
)

/**
 * Sherpa-ONNX 离线 TTS 推理与可调节内存池管理器：
 *   1. 支持全部 7 种开源架构（Kokoro / Matcha / VITS / Piper / Kitten / Pocket / Supertonic）；
 *   2. 内置线程安全 LRU 常驻缓存池，最大同时常驻离线模型数量可自由调节（1..6，默认 2）；
 *   3. 缩容或超限立即释放最久未用模型的原生内存，并与 ModelLifecycleManager 空闲看门狗联动卸载。
 */
class SherpaOnnxTtsManager(
    private val backendFactory: (InstalledVoicePack) -> OfflineTtsBackend = ::createSherpaBackend
) {
    private class PoolEntry(
        val packId: String,
        val packName: String,
        val estimatedMb: Int,
        val backend: OfflineTtsBackend
    )

    private val lock = Any()
    private val lruMap = LinkedHashMap<String, PoolEntry>(8, 0.75f, true)

    @Volatile
    private var maxLoadedModels: Int = 2

    fun getMaxLoadedModels(): Int = maxLoadedModels

    /** 动态调整最大同时常驻的离线模型数（1..6），超出部分立刻释放 */
    fun setMaxLoadedModels(limit: Int) {
        val clamped = limit.coerceIn(MIN_CAPACITY, MAX_CAPACITY)
        val toRelease = ArrayList<PoolEntry>()
        synchronized(lock) {
            maxLoadedModels = clamped
            while (lruMap.size > maxLoadedModels) {
                val eldestKey = lruMap.keys.firstOrNull() ?: break
                lruMap.remove(eldestKey)?.let { toRelease.add(it) }
            }
        }
        toRelease.forEach { runCatching { it.backend.release() } }
    }

    /** 合成离线人声为标准 16-bit WAV */
    fun synthesizeWav(
        pack: InstalledVoicePack,
        speakerIndex: Int,
        text: String,
        speed: Float = 1.0f
    ): ByteArray? {
        if (text.isBlank()) return null
        val entry = acquireOrLoadEntry(pack) ?: return null
        return synchronized(entry.backend) {
            val safeSid = speakerIndex.coerceAtLeast(0).let { sid ->
                val n = runCatching { entry.backend.numSpeakers() }.getOrDefault(1)
                if (n > 0 && sid >= n) 0 else sid
            }
            val safeSpeed = speed.coerceIn(0.4f, 2.5f)
            runCatching { entry.backend.synthesize(text, safeSid, safeSpeed) }.getOrNull()
        }
    }

    fun unloadPack(packId: String) {
        val removed = synchronized(lock) { lruMap.remove(packId) }
        if (removed != null) {
            runCatching { removed.backend.release() }
        }
    }

    fun unloadAll() {
        val all = synchronized(lock) {
            val copy = lruMap.values.toList()
            lruMap.clear()
            copy
        }
        all.forEach { runCatching { it.backend.release() } }
    }

    fun loadedSummary(): LoadedOfflineModelsSnapshot {
        synchronized(lock) {
            return LoadedOfflineModelsSnapshot(
                loadedCount = lruMap.size,
                maxCapacity = maxLoadedModels,
                loadedPackNames = lruMap.values.map { it.packName },
                estimatedNativeMb = lruMap.values.sumOf { it.estimatedMb }
            )
        }
    }

    private fun acquireOrLoadEntry(pack: InstalledVoicePack): PoolEntry? {
        synchronized(lock) {
            lruMap[pack.packId]?.let { return it }
        }

        val backend = runCatching { backendFactory(pack) }.getOrNull() ?: return null
        val estMb = ((pack.diskSizeBytes / (1024L * 1024L)).toInt()).coerceIn(24, 380)
        val newEntry = PoolEntry(
            packId = pack.packId,
            packName = pack.name,
            estimatedMb = estMb,
            backend = backend
        )

        val evicted = ArrayList<PoolEntry>()
        var duplicateBackend: OfflineTtsBackend? = null
        synchronized(lock) {
            val existing = lruMap[pack.packId]
            if (existing != null) {
                duplicateBackend = backend
                return existing
            }
            while (lruMap.size >= maxLoadedModels) {
                val eldestKey = lruMap.keys.firstOrNull() ?: break
                lruMap.remove(eldestKey)?.let { evicted.add(it) }
            }
            lruMap[pack.packId] = newEntry
        }
        duplicateBackend?.let { runCatching { it.release() } }
        evicted.forEach { runCatching { it.backend.release() } }
        return newEntry
    }

    companion object {
        const val MIN_CAPACITY = 1
        const val MAX_CAPACITY = 6

        fun createSherpaBackend(pack: InstalledVoicePack): OfflineTtsBackend {
            val spec = pack.modelSpec
                ?: throw IllegalStateException("离线语音包 ${pack.name} 缺少 modelSpec")
            val root = File(pack.installDirPath)
            fun abs(rel: String): String = if (rel.isBlank()) "" else File(root, rel).absolutePath

            val lexiconJoined = spec.lexiconFiles
                .mapNotNull { rel -> abs(rel).takeIf { it.isNotBlank() && File(it).exists() } }
                .joinToString(",")
            val fstsJoined = spec.ruleFsts
                .mapNotNull { rel -> abs(rel).takeIf { it.isNotBlank() && File(it).exists() } }
                .joinToString(",")

            val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)

            val modelConfig = when (spec.architecture) {
                OfflineModelArchitecture.KOKORO -> OfflineTtsModelConfig(
                    kokoro = OfflineTtsKokoroModelConfig(
                        model = abs(spec.modelFile),
                        voices = abs(spec.voicesFile),
                        tokens = abs(spec.tokensFile),
                        dataDir = abs(spec.dataDir),
                        lexicon = lexiconJoined,
                        lang = spec.lang,
                        dictDir = abs(spec.dictDir),
                        lengthScale = 1.0f
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                OfflineModelArchitecture.MATCHA -> OfflineTtsModelConfig(
                    matcha = OfflineTtsMatchaModelConfig(
                        acousticModel = abs(spec.acousticModelFile),
                        vocoder = abs(spec.vocoderFile),
                        lexicon = lexiconJoined,
                        tokens = abs(spec.tokensFile),
                        dataDir = abs(spec.dataDir),
                        dictDir = abs(spec.dictDir),
                        noiseScale = 1.0f,
                        lengthScale = 1.0f
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                OfflineModelArchitecture.VITS, OfflineModelArchitecture.PIPER -> OfflineTtsModelConfig(
                    vits = OfflineTtsVitsModelConfig(
                        model = abs(spec.modelFile),
                        lexicon = lexiconJoined,
                        tokens = abs(spec.tokensFile),
                        dataDir = abs(spec.dataDir),
                        dictDir = abs(spec.dictDir),
                        noiseScale = 0.667f,
                        noiseScaleW = 0.8f,
                        lengthScale = 1.0f
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                OfflineModelArchitecture.KITTEN -> OfflineTtsModelConfig(
                    kitten = OfflineTtsKittenModelConfig(
                        model = abs(spec.modelFile),
                        voices = abs(spec.voicesFile),
                        tokens = abs(spec.tokensFile),
                        dataDir = abs(spec.dataDir),
                        lengthScale = 1.0f,
                        lexicon = lexiconJoined
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                OfflineModelArchitecture.POCKET -> OfflineTtsModelConfig(
                    pocket = OfflineTtsPocketModelConfig(
                        lmFlow = abs(spec.lmFlowFile),
                        lmMain = abs(spec.lmMainFile),
                        encoder = abs(spec.encoderFile),
                        decoder = abs(spec.decoderFile),
                        textConditioner = abs(spec.textConditionerFile),
                        vocabJson = abs(spec.vocabJsonFile),
                        tokenScoresJson = abs(spec.tokenScoresJsonFile),
                        voiceEmbeddingCacheCapacity = 4
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
                OfflineModelArchitecture.SUPERTONIC -> OfflineTtsModelConfig(
                    supertonic = OfflineTtsSupertonicModelConfig(
                        durationPredictor = abs(spec.durationPredictorFile),
                        textEncoder = abs(spec.textEncoderFile),
                        vectorEstimator = abs(spec.vectorEstimatorFile),
                        vocoder = abs(spec.vocoderFile),
                        ttsJson = abs(spec.ttsJsonFile),
                        unicodeIndexer = abs(spec.unicodeIndexerFile),
                        voiceStyle = abs(spec.voiceStyleFile)
                    ),
                    numThreads = threads,
                    debug = false,
                    provider = "cpu"
                )
            }

            val config = OfflineTtsConfig(
                model = modelConfig,
                ruleFsts = fstsJoined,
                ruleFars = "",
                maxNumSentences = 1,
                silenceScale = 0.2f
            )
            val tts = OfflineTts(assetManager = null, config = config)

            return object : OfflineTtsBackend {
                override fun synthesize(text: String, speakerId: Int, speed: Float): ByteArray? {
                    val audio = tts.generate(text = text, sid = speakerId, speed = speed)
                    if (audio.samples.isEmpty()) return null
                    return WavAudioUtils.floatPcmToWav(audio.samples, audio.sampleRate)
                }

                override fun numSpeakers(): Int = tts.numSpeakers()
                override fun sampleRate(): Int = tts.sampleRate()
                override fun release() {
                    tts.release()
                }
            }
        }
    }
}
