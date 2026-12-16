package com.multitts.assigner.proxy.compat

import com.multitts.assigner.engine.VoicePackImporter
import kotlinx.serialization.json.Json
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * MultiTTS 语音包双向兼容解析器（委托 VoicePackImporter 统一解析，杜绝逻辑重复）：
 *   1. 支持从本地大体积 / ZIP64 语音包 .zip 毫秒直读 engines.yaml / config.yaml / voice_pool.yaml；
 *   2. 支持从普通 InputStream (.zip / config.yaml / voice_pool.yaml) 导入；
 *   3. 保留 loadCatalogJson 以兼容离线夹具测试及合并转发器 /voices。
 */
object VoicePackCodec {

    private val json = Json { ignoreUnknownKeys = true }

    /** 解析测试夹具或外部 JSON 清单 */
    fun loadCatalogJson(inputStream: InputStream): List<VoiceSpeaker> {
        val text = inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        return json.decodeFromString<VoiceCatalogFile>(text).voices.map { it.toVoiceSpeaker() }
    }

    /** 高速直读本地 .zip 语音包（支持 ZIP64 >4GB，跳过 GB 级语音数据） */
    fun importFromZipFile(zipFile: File): List<VoiceSpeaker> {
        RandomAccessFile(zipFile, "r").use { raf ->
            raf.channel.use { ch ->
                val pack = runCatching { VoicePackImporter.importPackFromChannelOrNull(zipFile.name, ch) }.getOrNull()
                if (pack != null) {
                    return pack.voices.map { it.toVoiceSpeaker() }
                }
            }
        }
        return zipFile.inputStream().use { importFromStream(zipFile.name, it) }
    }

    /** 从任意输入流（.zip / config.yaml / voice_pool.yaml）解析发音人列表 */
    fun importFromStream(fileName: String, inputStream: InputStream): List<VoiceSpeaker> {
        return VoicePackImporter.importPackFromStream(fileName, inputStream).voices.map { it.toVoiceSpeaker() }
    }

    /** 解析 engines.yaml + config.yaml 文本对 */
    fun parseYamlPair(enginesText: String?, configText: String): List<VoiceSpeaker> {
        return VoicePackImporter.parseYamlPairRich(enginesText, configText).voices.map { it.toVoiceSpeaker() }
    }

    /** 统一音色归池（复用 VoicePackImporter.classifyPool） */
    internal fun classifyPool(
        engineCode: String,
        displayName: String,
        desc: String,
        gender: Gender
    ): VoicePool = VoicePackImporter.classifyPool(engineCode, "", displayName, desc, gender)

    /** 将多个发音人列表合并去重，优先保留自定义导入与高精度信息 */
    fun mergeVoices(base: List<VoiceSpeaker>, incoming: List<VoiceSpeaker>): List<VoiceSpeaker> {
        val map = LinkedHashMap<String, VoiceSpeaker>(base.size + incoming.size)
        for (v in base) {
            map[v.id] = v
        }
        for (v in incoming) {
            map[v.id] = v
        }
        return map.values.sortedByDescending { it.naturalnessScore }
    }
}
