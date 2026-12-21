package com.multitts.assigner.security

import com.multitts.assigner.data.backup.AppBackupManager
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.repo.OnlineEngineMeta
import com.multitts.assigner.data.repo.OnlineEngineRegistrySnapshot
import com.multitts.assigner.engine.LlmConfig
import com.multitts.assigner.engine.LlmRefiner
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.ShizukuMultiTtsBridge
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.LegadoHttpTtsServer
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket

class SecurityHardeningTest {

    @Test
    fun `shizuku shell escaping and path validation prevent command injection and wildcard deletion`() {
        val maliciousPath = "/sdcard/Android/data/org.nobody.multitts/files/'; rm -rf /; '"
        val quoted = ShizukuMultiTtsBridge.shellQuote(maliciousPath)
        assertEquals("'/sdcard/Android/data/org.nobody.multitts/files/'\\''; rm -rf /; '\\'''", quoted)

        val root = "/sdcard/Android/data/org.nobody.multitts/files"
        assertTrue(ShizukuMultiTtsBridge.isSafeSubpath("$root/microsoft/config.yaml", root))
        assertFalse(ShizukuMultiTtsBridge.isSafeSubpath("$root/../evil/config.yaml", root))
        assertFalse(ShizukuMultiTtsBridge.isSafeSubpath("/data/local/tmp/evil.yaml", root))
        assertFalse(ShizukuMultiTtsBridge.isSafeSubpath("$root/test\nrm -rf /", root))

        assertTrue(ShizukuMultiTtsBridge.isSafeSpeakerCodeForDeletion("BV119_24k-v2.0"))
        assertFalse(ShizukuMultiTtsBridge.isSafeSpeakerCodeForDeletion("*"))
        assertFalse(ShizukuMultiTtsBridge.isSafeSpeakerCodeForDeletion("a;rm -rf /"))
        assertFalse(ShizukuMultiTtsBridge.isSafeSpeakerCodeForDeletion("../secret"))
    }

    @Test
    fun `llm refiner rejects public cleartext http endpoints to protect apiKey`() = runTest {
        val roles = listOf(RoleItem(id = 1L, bookId = 1L, name = "林动", dialogueCount = 10))
        val res = LlmRefiner.refineRoles(
            config = LlmConfig(
                baseUrl = "http://api.example.com/v1",
                apiKey = "sk-plaintext-leak-test",
                model = "gpt-4o-mini"
            ),
            roles = roles
        )
        assertTrue(res.isFailure)
        val err = res.exceptionOrNull()
        assertTrue(err is SecurityException)
        assertTrue(err?.message.orEmpty().contains("https://"))
    }

    @Test
    fun `http proxy rejects browser Origin requests and omits wildcard CORS header`() {
        val nerData = NerModelData()
        val registry = RoleRegistry(nerData, emptyList())
        val sm = DialogueStateMachine(nerData, registry)
        val coordinator = AttributionCoordinator(
            roleRegistry = registry,
            stateMachine = sm,
            modelLifecycleManager = ModelLifecycleManager(null, nerData)
        )
        val downstream = MultiTtsDownstreamClient(context = null)
        val server = LegadoHttpTtsServer(coordinator, downstream) { ProxySettings() }

        val freePort = ServerSocket(0).use { it.localPort }
        server.start(freePort)
        try {
            val http = OkHttpClient()

            // 1. 正常原生请求（不带 Origin）放行且不带 Access-Control-Allow-Origin
            val normalReq = Request.Builder()
                .url("http://127.0.0.1:$freePort/health")
                .get()
                .build()
            http.newCall(normalReq).execute().use { resp ->
                assertEquals(200, resp.code)
                assertEquals(null, resp.header("Access-Control-Allow-Origin"))
            }

            // 2. 带跨站浏览器 Origin 头请求应返回 403 Forbidden
            val crossSiteReq = Request.Builder()
                .url("http://127.0.0.1:$freePort/tts?text=test")
                .header("Origin", "https://evil.example")
                .get()
                .build()
            http.newCall(crossSiteReq).execute().use { resp ->
                assertEquals(403, resp.code)
                assertEquals(null, resp.header("Access-Control-Allow-Origin"))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun `backup sanitization strips secrets on export preserves local secrets on import and rejects file uris`() {
        val meta = OnlineEngineMeta(
            engineCode = "custom_tts",
            engineName = "自定义在线引擎",
            isOnline = true,
            urlTemplate = "https://tts.example.com/api",
            headers = mapOf(
                "Authorization" to "Bearer sk-secret-123456",
                "X-API-Key" to "my-private-key",
                "User-Agent" to "MultiTTS/8.0.1"
            )
        )
        val localSnap = OnlineEngineRegistrySnapshot(
            engines = mapOf("custom_tts" to meta),
            onlineVoiceIds = setOf("custom_tts_v1")
        )

        // 导出脱敏
        val sanitized = AppBackupManager.sanitizeOnlineEnginesForBackup(localSnap)
        val expHeaders = sanitized.engines["custom_tts"]!!.headers
        assertEquals("", expHeaders["Authorization"])
        assertEquals("", expHeaders["X-API-Key"])
        assertEquals("MultiTTS/8.0.1", expHeaders["User-Agent"])

        // 导回时保留本机原本的非空敏感头
        val merged = AppBackupManager.mergeBackupOnlineEnginesWithLocalSecrets(
            backupSnap = sanitized,
            localSnap = localSnap
        )
        val mergedHeaders = merged.engines["custom_tts"]!!.headers
        assertEquals("Bearer sk-secret-123456", mergedHeaders["Authorization"])
        assertEquals("my-private-key", mergedHeaders["X-API-Key"])
        assertEquals("MultiTTS/8.0.1", mergedHeaders["User-Agent"])

        // URI 协议安全校验
        assertTrue(AppBackupManager.isAllowedContentUriString("content://com.android.externalstorage.documents/document/book.txt"))
        assertFalse(AppBackupManager.isAllowedContentUriString("file:///data/data/com.multitts.assigner/shared_prefs/multitts_assigner_prefs.xml"))
        assertFalse(AppBackupManager.isAllowedContentUriString("/data/local/tmp/test.txt"))
    }
}
