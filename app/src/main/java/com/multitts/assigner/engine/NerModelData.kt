package com.multitts.assigner.engine

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream

@Serializable
data class ViterbiParams(
    val states: List<String> = listOf("B", "M", "E", "O"),
    val initLogProb: Map<String, Double> = emptyMap(),
    val transLogProb: Map<String, Map<String, Double>> = emptyMap(),
    val nameCharBonus: Double = 1.15,
    val boundaryPenalty: Double = -4.5,
    val defaultNameMidLog: Double = -0.45,
    val defaultOutLog: Double = -0.35
)

@Serializable
data class TitleMeta(
    val gender: String,
    val ageGroup: String,
    val weight: Double
)

@Serializable
data class ContextCues(
    val male: List<String> = emptyList(),
    val female: List<String> = emptyList(),
    val elder: List<String> = emptyList(),
    val mature: List<String> = emptyList(),
    val young: List<String> = emptyList(),
    val child: List<String> = emptyList()
)

@Serializable
data class NerModelData(
    val version: Int = 1,
    val commonSurnames: Map<String, Double> = emptyMap(),
    val compoundSurnames: List<String> = emptyList(),
    val maleNameChars: List<String> = emptyList(),
    val femaleNameChars: List<String> = emptyList(),
    val neutralNameChars: List<String> = emptyList(),
    val maleRegexChars: List<String> = emptyList(),
    val femaleRegexChars: List<String> = emptyList(),
    val swallowedTrailingChars: List<String> = emptyList(),
    val nonNameBoundaryChars: List<String> = emptyList(),
    val viterbiParams: ViterbiParams = ViterbiParams(),
    val speechVerbsBefore: List<String> = emptyList(),
    val speechVerbsAfter: List<String> = emptyList(),
    val listenerPrepositions: List<String> = emptyList(),
    val stopwords: List<String> = emptyList(),
    val titles: Map<String, TitleMeta> = emptyMap(),
    val contextCues: ContextCues = ContextCues()
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        /**
         * 从输入流加载 NER 统计模型，自动检测是否为 GZIP 压缩格式。
         */
        fun load(inputStream: InputStream): NerModelData {
            val buffered = BufferedInputStream(inputStream)
            buffered.mark(4)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val stream: InputStream = if (b0 == 0x1F && b1 == 0x8B) {
                GZIPInputStream(buffered)
            } else {
                buffered
            }
            val text = stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            return json.decodeFromString(serializer(), text)
        }
    }
}
