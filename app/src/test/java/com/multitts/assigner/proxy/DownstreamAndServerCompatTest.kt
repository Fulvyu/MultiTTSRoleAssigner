package com.multitts.assigner.proxy

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.LegadoHttpTtsServer
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.bridge.ProxyDiagnosticsTracker
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets

class DownstreamAndServerCompatTest {

    private fun loadNerModel(): NerModelData {
        val candidates = listOf(
            File("src/main/assets/ner_model.json"),
            File("app/src/main/assets/ner_model.json")
        )
        val file = candidates.first { it.exists() }
        return file.inputStream().use { NerModelData.load(it) }
    }

    @Test
    fun test_full_voice_id_preserved_and_legacy_settings_migrated() {
        val model = loadNerModel()
        val voices = listOf(
            VoiceSpeaker(
                id = "microsoft_zh-CN-YunxiNeural",
                engineCode = "microsoft",
                speakerCode = "zh-CN-YunxiNeural",
                displayName = "云希",
                speakerName = "微软离线•云希",
                gender = Gender.MALE,
                pool = VoicePool.YOUNG_MALE,
                tier = VoiceTier.S,
                naturalnessScore = 99.0
            ),
            VoiceSpeaker(
                id = "bytedance_BV119_24k",
                engineCode = "bytedance",
                speakerCode = "BV119_24k",
                displayName = "武侠男声",
                speakerName = "字节跳动•武侠男声",
                gender = Gender.MALE,
                pool = VoicePool.YOUNG_MALE,
                tier = VoiceTier.S,
                naturalnessScore = 96.0
            ),
            VoiceSpeaker(
                id = "microsoft_zh-CN-XiaoxiaoNeural",
                engineCode = "microsoft",
                speakerCode = "zh-CN-XiaoxiaoNeural",
                displayName = "晓晓",
                speakerName = "微软离线•晓晓",
                gender = Gender.FEMALE,
                pool = VoicePool.YOUNG_FEMALE,
                tier = VoiceTier.S,
                naturalnessScore = 98.0
            )
        )
        val registry = RoleRegistry(model, initialVoices = voices)
        val sm = DialogueStateMachine(model, registry)
        val coordinator = AttributionCoordinator(registry, sm, ModelLifecycleManager(null, model))

        val decs = runBlocking {
            coordinator.attributeParagraph(
                bookName = "测试书",
                paragraph = "“你是谁？”林北问道。",
                settings = ProxySettings(),
                recordToLiveLog = true
            )
        }
        val dialogueDec = decs.first { it.speakerDisplayName == "林北" }
        assertTrue(
            "assignedVoiceId 必须保留完整 engineCode_speakerCode 以供 MultiTTS setVoice 识别",
            dialogueDec.assignedVoiceId.contains('_')
        )
        assertEquals("bytedance_BV119_24k", dialogueDec.assignedVoiceId)
        assertEquals("BV119_24k", dialogueDec.assignedVoiceCode)

        // 旧版配置（不含 downstreamMode 与 narratorFollowsMultiTtsDefault，且旧字段 useDownstreamForwarder=true）无损迁移
        val oldJson = """{"httpServerPort":18775,"useDownstreamForwarder":true,"activeBookTitle":"神秘复苏"}"""
        val migrated = Json { ignoreUnknownKeys = true }.decodeFromString<ProxySettings>(oldJson)
        assertEquals(DownstreamMode.DIRECT_ANDROID_TTS, migrated.downstreamMode)
        assertTrue(migrated.narratorFollowsMultiTtsDefault)
        assertEquals("神秘复苏", migrated.activeBookTitle)
    }

    @Test
    fun test_legado_speed_normalization_and_http_json_fields() {
        // 阅读 MD3 默认 speakSpeed = 10 -> 内部 50 (1.0x)；15 -> 75 (1.5x)
        assertEquals(50, LegadoHttpTtsServer.normalizeIncomingSpeed(10, "legado"))
        assertEquals(75, LegadoHttpTtsServer.normalizeIncomingSpeed(15, "legado"))
        assertEquals(50, LegadoHttpTtsServer.normalizeIncomingSpeed(10, null))
        assertEquals(80, LegadoHttpTtsServer.normalizeIncomingSpeed(80, null))
        assertEquals(50, LegadoHttpTtsServer.normalizeIncomingSpeed(null, null))

        val cfg = LegadoHttpTtsServer.buildLegadoHttpTtsJson(18775)
        assertTrue(cfg.contains("127.0.0.1:18775/tts"))
        assertTrue(cfg.contains("speakText"))
        assertTrue(cfg.contains("scale=legado"))
        assertTrue(cfg.contains("\"synthesisThreadCount\":1"))
        assertTrue(cfg.contains("\"lastUpdateTime\":"))
    }

    @Test
    fun test_http_server_chunked_post_and_diagnostics() {
        val model = loadNerModel()
        val registry = RoleRegistry(model)
        val sm = DialogueStateMachine(model, registry)
        val coordinator = AttributionCoordinator(registry, sm, ModelLifecycleManager(null, model))
        val downstream = MultiTtsDownstreamClient(null)
        val diagnostics = ProxyDiagnosticsTracker()
        val server = LegadoHttpTtsServer(coordinator, downstream, diagnostics) { ProxySettings() }

        val freePort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        server.start(freePort)
        try {
            // 1. 发送 Transfer-Encoding: chunked 的 POST 请求
            val bodyPayload = "text=%E2%80%9C%E8%B0%81%E5%9C%A8%E9%82%A3%E9%87%8C%EF%BC%9F%E2%80%9D%E5%BC%A0%E4%B8%89%E9%97%AE%E9%81%93%E3%80%82&speed=10&scale=legado&book=%E6%B5%8B%E8%AF%95%E4%B9%A6"
            val chunkBytes = bodyPayload.toByteArray(StandardCharsets.UTF_8)
            val rawChunkedReq = buildString {
                append("POST /tts HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$freePort\r\n")
                append("Content-Type: application/x-www-form-urlencoded\r\n")
                append("Transfer-Encoding: chunked\r\n\r\n")
                append(Integer.toHexString(chunkBytes.size)).append("\r\n")
                append(bodyPayload).append("\r\n")
                append("0\r\n\r\n")
            }
            val respBytes = sendRawHttp(freePort, rawChunkedReq)
            val headerPart = String(respBytes.copyOfRange(0, minOf(respBytes.size, 256)), StandardCharsets.UTF_8)
            assertTrue("应返回 200 OK，实际: $headerPart", headerPart.startsWith("HTTP/1.1 200 OK"))
            assertTrue(headerPart.contains("audio/wav"))
            val bodyStart = findHeaderEnd(respBytes)
            assertTrue(bodyStart > 0 && respBytes.size > bodyStart + 44)
            assertEquals('R'.code.toByte(), respBytes[bodyStart])
            assertEquals('I'.code.toByte(), respBytes[bodyStart + 1])

            assertEquals(1L, diagnostics.current().totalRequests)
            assertEquals("阅读 HTTP 代理", diagnostics.current().lastChannel)
            assertTrue(coordinator.liveLogs.value.isNotEmpty())

            // 2. 发送含非法 %ZZ 的请求验证容错不崩溃
            val badForm = "text=测试100%ZZ完成“加油”&speed=10"
            val rawBadReq = buildString {
                append("POST /tts HTTP/1.1\r\n")
                append("Host: 127.0.0.1:$freePort\r\n")
                append("Content-Length: ").append(badForm.toByteArray(StandardCharsets.UTF_8).size).append("\r\n\r\n")
                append(badForm)
            }
            val resp2 = sendRawHttp(freePort, rawBadReq)
            val header2 = String(resp2.copyOfRange(0, minOf(resp2.size, 128)), StandardCharsets.UTF_8)
            assertTrue("畸形百分号不应引起 500 崩溃: $header2", header2.startsWith("HTTP/1.1 200 OK"))
            assertEquals(2L, diagnostics.current().totalRequests)
        } finally {
            server.stop()
        }
    }

    @Test
    fun test_audition_timeout_and_cancel_active_synthesis_safe() {
        assertTrue(
            "试听超时应显著短于默认听书超时，防止故障音色长时间卡死",
            MultiTtsDownstreamClient.AUDITION_SYNTH_TIMEOUT_MS < MultiTtsDownstreamClient.DEFAULT_SYNTH_TIMEOUT_MS
        )
        val downstream = MultiTtsDownstreamClient(null)
        // 空闲态调用 cancelActiveSynthesis 应安全无异常
        downstream.cancelActiveSynthesis()
        downstream.release()
    }

    private fun sendRawHttp(port: Int, rawRequest: String): ByteArray {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 10000
            sock.getOutputStream().write(rawRequest.toByteArray(StandardCharsets.UTF_8))
            sock.getOutputStream().flush()
            return sock.getInputStream().readBytes()
        }
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i + 4
            }
        }
        return -1
    }
}
