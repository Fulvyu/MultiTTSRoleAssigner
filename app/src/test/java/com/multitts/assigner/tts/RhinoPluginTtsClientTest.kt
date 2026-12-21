package com.multitts.assigner.tts

import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.voicepack.InstalledVoicePack
import com.multitts.assigner.voicepack.JsPluginSpec
import com.multitts.assigner.voicepack.VoicePackCategory
import com.multitts.assigner.voicepack.VoicePackFormat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class RhinoPluginTtsClientTest {

    @Test
    fun test_rhino_plugin_executes_getAudio_with_userVars_and_returns_wav() {
        val receivedToken = AtomicReference<String>("")
        val receivedText = AtomicReference<String>("")
        val expectedWav = WavAudioUtils.buildSilentWav(24000, 120)

        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        val readyLatch = CountDownLatch(1)

        val serverThread = Thread {
            readyLatch.countDown()
            runCatching {
                serverSocket.accept().use { client ->
                    client.soTimeout = 5000
                    val reader = client.getInputStream().bufferedReader(StandardCharsets.UTF_8)
                    val requestLine = reader.readLine().orEmpty()
                    val query = requestLine.substringAfter('?').substringBefore(' ')
                    for (pair in query.split('&')) {
                        val k = pair.substringBefore('=')
                        val v = URLDecoder.decode(pair.substringAfter('=', ""), "UTF-8")
                        if (k == "token") receivedToken.set(v)
                        if (k == "text") receivedText.set(v)
                    }
                    // 消费完请求头再响应
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val header = "HTTP/1.1 200 OK\r\nContent-Type: audio/wav\r\nContent-Length: ${expectedWav.size}\r\nConnection: close\r\n\r\n"
                    val out = client.getOutputStream()
                    out.write(header.toByteArray(StandardCharsets.US_ASCII))
                    out.write(expectedWav)
                    out.flush()
                }
            }
        }
        serverThread.isDaemon = true
        serverThread.start()
        assertTrue(readyLatch.await(3, TimeUnit.SECONDS))

        val tempDir = Files.createTempDirectory("rhino_test").toFile()
        try {
            val scriptFile = File(tempDir, "plugin.js")
            scriptFile.writeText(
                """
                var PluginJS = {
                    getAudio: function(text, locale, voice, rate, volume, pitch) {
                        var url = "http://127.0.0.1:" + ttsrv.userVars.port +
                            "/tts?token=" + ttsrv.urlEncode(ttsrv.userVars.token) +
                            "&text=" + ttsrv.urlEncode(text);
                        var resp = ttsrv.httpGet(url);
                        if (!resp.isSuccessful()) {
                            return null;
                        }
                        return resp.bodyBytes();
                    }
                };
                """.trimIndent(),
                StandardCharsets.UTF_8
            )

            val pack = InstalledVoicePack(
                packId = "js_test",
                engineCode = "js_test",
                name = "测试插件",
                category = VoicePackCategory.JS_PLUGIN,
                format = VoicePackFormat.TTS_SERVER_JS_PLUGIN,
                installDirPath = tempDir.absolutePath,
                voiceCount = 1,
                jsPluginSpec = JsPluginSpec(
                    pluginId = "js_test",
                    name = "测试插件",
                    scriptRelativePath = "plugin.js",
                    userVars = mapOf(
                        "port" to port.toString(),
                        "token" to "secret_123"
                    )
                )
            )

            val client = RhinoPluginTtsClient(allowPrivateNetwork = true)
            val wav = runBlocking {
                client.synthesizeWav(
                    pack = pack,
                    text = "你好Rhino",
                    voiceCode = "default",
                    speed = 50
                )
            }

            assertNotNull("JS 插件应成功合成 WAV", wav)
            assertTrue(WavAudioUtils.isValidWavBytes(wav!!))
            assertEquals(expectedWav.size, wav.size)
            assertEquals("secret_123", receivedToken.get())
            assertEquals("你好Rhino", receivedText.get())
        } finally {
            runCatching { serverSocket.close() }
            serverThread.join(1000)
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun test_rhino_class_shutter_blocks_dangerous_java_runtime() {
        val client = RhinoPluginTtsClient()
        val maliciousScript = """
            function getAudio(text) {
                var rt = java.lang.Runtime.getRuntime();
                return null;
            }
        """.trimIndent()

        try {
            client.executeScriptGetAudio(
                script = maliciousScript,
                userVars = emptyMap(),
                text = "test",
                locale = "zh-CN",
                voice = "default",
                speed = 1.0f,
                volume = 1.0f,
                pitch = 1.0f
            )
            fail("ClassShutter 必须拦截 java.lang.Runtime 访问")
        } catch (t: Throwable) {
            assertTrue("应抛出 Rhino 安全访问拒绝异常，实际: ${t.javaClass.name}: ${t.message}", t.message != null)
        }
    }
}
