package com.multitts.assigner.voicepack

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.proxy.rules.MultiTtsRuleCodec
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UniversalVoicePackImporterTest {

    private lateinit var tempBaseDir: File
    private lateinit var store: InstalledVoicePackStore

    @Before
    fun setUp() {
        tempBaseDir = Files.createTempDirectory("universal_importer_test").toFile()
        store = InstalledVoicePackStore(tempBaseDir)
    }

    @After
    fun tearDown() {
        tempBaseDir.deleteRecursively()
    }

    private fun buildZipFile(name: String, entries: Map<String, ByteArray>): File {
        val file = File(tempBaseDir, name)
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((path, data) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return file
    }

    @Test
    fun test_offline_kokoro_matcha_vits_kitten_pocket_supertonic_adaptation() {
        // 1. Sherpa Kokoro
        val kokoroZip = buildZipFile(
            "kokoro-multi-lang-v1_0.zip",
            mapOf(
                "kokoro-v1.0/model.onnx" to byteArrayOf(0x08, 0x08),
                "kokoro-v1.0/voices.bin" to ByteArray(64),
                "kokoro-v1.0/tokens.txt" to "a 0\n".toByteArray(StandardCharsets.UTF_8)
            )
        )
        val kokoroRes = UniversalVoicePackImporter.importFromFile(kokoroZip.name, kokoroZip, store)
        assertEquals(VoicePackFormat.SHERPA_KOKORO, kokoroRes.installedPack.format)
        assertEquals(VoicePackCategory.OFFLINE_MODEL, kokoroRes.installedPack.category)
        assertEquals(54, kokoroRes.voices.size)
        assertTrue(kokoroRes.voices.any { it.gender == Gender.FEMALE && it.pool == VoicePool.YOUNG_FEMALE })
        assertTrue(kokoroRes.voices.any { it.gender == Gender.MALE && it.pool == VoicePool.YOUNG_MALE })

        // 2. Sherpa Matcha-TTS
        val matchaZip = buildZipFile(
            "matcha-icefall-zh-baker.zip",
            mapOf(
                "model-steps-3.onnx" to byteArrayOf(0x08, 0x08),
                "vocos-22khz-univ.onnx" to byteArrayOf(0x08, 0x08),
                "tokens.txt" to "n 0\n".toByteArray(StandardCharsets.UTF_8)
            )
        )
        val matchaRes = UniversalVoicePackImporter.importFromFile(matchaZip.name, matchaZip, store)
        assertEquals(VoicePackFormat.SHERPA_MATCHA, matchaRes.installedPack.format)
        assertEquals(OfflineModelArchitecture.MATCHA, matchaRes.installedPack.modelSpec?.architecture)

        // 3. Sherpa VITS / MeloTTS
        val vitsZip = buildZipFile(
            "vits-melo-tts-zh_en.zip",
            mapOf(
                "model.onnx" to byteArrayOf(0x08, 0x08),
                "tokens.txt" to "b 1\n".toByteArray(StandardCharsets.UTF_8),
                "lexicon.txt" to "ni n i3\n".toByteArray(StandardCharsets.UTF_8)
            )
        )
        val vitsRes = UniversalVoicePackImporter.importFromFile(vitsZip.name, vitsZip, store)
        assertEquals(VoicePackFormat.SHERPA_VITS, vitsRes.installedPack.format)
        assertEquals(OfflineModelArchitecture.VITS, vitsRes.installedPack.modelSpec?.architecture)

        // 4. KittenTTS
        val kittenZip = buildZipFile(
            "kitten-nano-en-v0_1.zip",
            mapOf(
                "kitten-nano.onnx" to byteArrayOf(0x08, 0x08),
                "voices.bin" to ByteArray(32),
                "tokens.txt" to "x 0\n".toByteArray(StandardCharsets.UTF_8)
            )
        )
        val kittenRes = UniversalVoicePackImporter.importFromFile(kittenZip.name, kittenZip, store)
        assertEquals(VoicePackFormat.SHERPA_KITTEN, kittenRes.installedPack.format)
        assertEquals(8, kittenRes.voices.size)

        // 5. PocketTTS
        val pocketZip = buildZipFile(
            "pocket-tts-zh.zip",
            mapOf(
                "lm_flow.onnx" to byteArrayOf(0x08, 0x08),
                "lm_main.onnx" to byteArrayOf(0x08, 0x08),
                "vocab.json" to "{}".toByteArray(StandardCharsets.UTF_8)
            )
        )
        val pocketRes = UniversalVoicePackImporter.importFromFile(pocketZip.name, pocketZip, store)
        assertEquals(VoicePackFormat.SHERPA_POCKET, pocketRes.installedPack.format)

        // 6. Supertonic
        val superZip = buildZipFile(
            "supertonic-v1.zip",
            mapOf(
                "duration_predictor.onnx" to byteArrayOf(0x08, 0x08),
                "text_encoder.onnx" to byteArrayOf(0x08, 0x08),
                "tts.json" to "{}".toByteArray(StandardCharsets.UTF_8)
            )
        )
        val superRes = UniversalVoicePackImporter.importFromFile(superZip.name, superZip, store)
        assertEquals(VoicePackFormat.SHERPA_SUPERTONIC, superRes.installedPack.format)
    }

    @Test
    fun test_raw_huggingface_piper_auto_generates_tokens_and_patches_onnx_metadata_idempotently() {
        val piperJson = """
            {
              "audio": {"sample_rate": 22050},
              "espeak": {"voice": "cmn"},
              "num_speakers": 2,
              "speaker_id_map": {"华严女声": 0, "沉稳男声": 1},
              "phoneme_id_map": {"_": [0], "a": [1], "b": [2]}
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        // 最小合法 protobuf ONNX 骨架 (field 1 ir_version=8)
        val piperZip = buildZipFile(
            "zh_CN-huayan-medium.zip",
            mapOf(
                "zh_CN-huayan-medium.onnx" to byteArrayOf(0x08, 0x08),
                "zh_CN-huayan-medium.onnx.json" to piperJson
            )
        )

        val res = UniversalVoicePackImporter.importFromFile(piperZip.name, piperZip, store)
        assertEquals(VoicePackFormat.PIPER_HF_RAW, res.installedPack.format)
        assertEquals(2, res.voices.size)
        assertEquals("华严女声", res.voices[0].displayName)
        assertEquals("沉稳男声", res.voices[1].displayName)

        val installDir = File(res.installedPack.installDirPath)
        val spec = res.installedPack.modelSpec!!
        val tokensFile = File(installDir, spec.tokensFile)
        assertTrue("应自动生成 tokens.txt", tokensFile.exists() && tokensFile.length() > 0)
        val tokensText = tokensFile.readText(StandardCharsets.UTF_8)
        assertTrue(tokensText.contains("a 1"))

        val onnxFile = File(installDir, spec.modelFile)
        val metaKeys = PiperOnnxMetadataPatcher.readExistingMetadataKeys(onnxFile)
        assertTrue(metaKeys.containsAll(listOf("model_type", "comment", "sample_rate", "num_speakers", "voice", "has_espeak")))

        // 验证重复补写具备幂等性（不再追加重复 key）
        val sizeAfterFirstPatch = onnxFile.length()
        val repatch = PiperOnnxMetadataPatcher.patchPiperModelInPlace(
            onnxFile = onnxFile,
            jsonFile = File(installDir, "zh_CN-huayan-medium.onnx.json"),
            tokensOutFile = tokensFile,
            hasEspeakData = false
        )
        assertTrue("重复执行应无新增缺失键", repatch.appendedMetadataKeys.isEmpty())
        assertEquals("文件大小应保持不变", sizeAfterFirstPatch, onnxFile.length())
    }

    @Test
    fun test_multitts_online_legado_openai_js_and_sound_effect_packs() {
        // 1. MultiTTS 微软在线 + extendUI + 头像
        val mstransEngines = """
            - !!org.nobody.multitts.tts.engine.Engine
              code: 'mstrans'
              name: '微软在线'
              type: 'inner'
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val mstransConfig = """
            mstrans:
            - !!org.nobody.multitts.tts.speaker.Speaker
              code: 'zh-CN-XiaoxiaoNeural'
              name: '晓晓'
              gender: 0
              avatar: 'xiaoxiao.png'
              speed: 1.05
              extendUI: '[{"code":"style","value":"cheerful","candidate":{"cheerful":"欢快","sad":"悲伤"}}]'
              sampleRate: 24000
              type: 1
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val msZip = buildZipFile(
            "微软在线92.zip",
            mapOf(
                "engines.yaml" to mstransEngines,
                "config.yaml" to mstransConfig,
                "mstrans/avatar/xiaoxiao.png" to byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            )
        )
        val msRes = UniversalVoicePackImporter.importFromFile(msZip.name, msZip, store)
        assertEquals(VoicePackFormat.MULTITTS_ONLINE_MSTRANS, msRes.installedPack.format)
        assertEquals(VoicePackCategory.ONLINE_ENGINE, msRes.installedPack.category)
        assertTrue(msRes.voices.first().isOnline)
        val styleMeta = msRes.voiceStyleMetas["mstrans_zh-CN-XiaoxiaoNeural"]!!
        assertEquals("cheerful", styleMeta.defaultStyle)
        assertTrue(styleMeta.avatarRelativePath.endsWith("xiaoxiao.png"))

        // 2. Legado httpTTS.json
        val legadoJson = """
            [{"name":"云端阅读源","url":"https://tts.example.com/speak?text={{speakText}}&speed={{speakSpeed}}","contentType":"audio/mpeg"}]
        """.trimIndent()
        val legadoRes = UniversalVoicePackImporter.importFromStream(
            "legado_source.json",
            legadoJson.byteInputStream(StandardCharsets.UTF_8),
            store
        )
        assertEquals(VoicePackFormat.LEGADO_HTTP_TTS, legadoRes.installedPack.format)
        assertEquals(1, legadoRes.voices.size)

        // 3. OpenAI TTS JSON
        val openAiJson = """
            {"name":"本地Kokoro-FastAPI","baseUrl":"http://127.0.0.1:8880/v1/audio/speech","model":"kokoro","voices":["zf_xiaobei","zm_yunxi"]}
        """.trimIndent()
        val openAiRes = UniversalVoicePackImporter.importFromStream(
            "openai_tts.json",
            openAiJson.byteInputStream(StandardCharsets.UTF_8),
            store
        )
        assertEquals(VoicePackFormat.OPENAI_COMPATIBLE, openAiRes.installedPack.format)
        assertEquals(2, openAiRes.voices.size)

        // 4. TTS-Server JS 插件 (.json)
        val jsPluginJson = """
            {
              "id": "demo_plugin",
              "name": "示例JS插件",
              "author": "Tester",
              "vars": {"token": {"label": "访问密钥", "default": "abc"}},
              "code": "var PluginJS = { getAudio: function(text) { return ttsrv.httpGetBytes('http://127.0.0.1/' + text); } };"
            }
        """.trimIndent()
        val jsRes = UniversalVoicePackImporter.importFromStream(
            "demo_plugin.json",
            jsPluginJson.byteInputStream(StandardCharsets.UTF_8),
            store
        )
        assertEquals(VoicePackFormat.TTS_SERVER_JS_PLUGIN, jsRes.installedPack.format)
        assertEquals("abc", jsRes.installedPack.jsPluginSpec?.userVars?.get("token"))

        // 5. Audios 音效包
        val audiosZip = buildZipFile(
            "Audios音效.zip",
            mapOf(
                "engines.yaml" to "- code: 'audio'\n  name: 'Audios'\n".toByteArray(StandardCharsets.UTF_8),
                "config.yaml" to """
                    audio:
                    - !!org.nobody.multitts.tts.speaker.Speaker
                      code: 'audio01'
                      name: '木门推开'
                      param: 'audio01.mp3'
                      sampleRate: 48000
                """.trimIndent().toByteArray(StandardCharsets.UTF_8),
                "audio/audio01.mp3" to byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x10)
            )
        )
        val audiosRes = UniversalVoicePackImporter.importFromFile(audiosZip.name, audiosZip, store)
        assertEquals(VoicePackFormat.MULTITTS_AUDIOS_SFX, audiosRes.installedPack.format)
        assertEquals(VoicePackCategory.SOUND_EFFECT, audiosRes.installedPack.category)
        assertEquals(1, audiosRes.soundEffects.size)

        // 6. 普通音频文件夹作为通用音效包直接导入
        val rawSfxDir = File(tempBaseDir, "自建有声剧音效包").apply { mkdirs() }
        File(rawSfxDir, "环境音").mkdirs()
        File(rawSfxDir, "环境音/暴雨声.mp3").writeBytes(byteArrayOf(1, 2, 3))
        File(rawSfxDir, "01_敲门.wav").writeBytes(byteArrayOf(4, 5, 6))
        val genericSfxRes = UniversalVoicePackImporter.importFromDirectory(rawSfxDir.name, rawSfxDir, store)
        assertEquals(VoicePackFormat.GENERIC_AUDIO_SFX, genericSfxRes.installedPack.format)
        assertEquals(VoicePackCategory.SOUND_EFFECT, genericSfxRes.installedPack.category)
        assertEquals(2, genericSfxRes.soundEffects.size)
        assertTrue(genericSfxRes.soundEffects.any { it.displayName.contains("暴雨声") })
    }

    @Test
    fun test_commercial_closed_offline_packs_are_cleanly_blocked_before_unpacking() {
        val blockedSamples = listOf(
            "字节离线.zip" to mapOf("bytedance/BV119/data.licbag" to byteArrayOf(1)),
            "微软离线.zip" to mapOf("microsoft/AppxSignature.p7x" to byteArrayOf(1), "microsoft/am_v5_encoder.bin" to byteArrayOf(1)),
            "搜狗离线.zip" to mapOf("sougou/acoustic/model.bin" to byteArrayOf(1)),
            "百度离线.zip" to mapOf("bdetts/licence.dat" to byteArrayOf(1))
        )

        val beforeCount = store.listAllPacks().size
        for ((zipName, entries) in blockedSamples) {
            val zip = buildZipFile(zipName, entries)
            try {
                UniversalVoicePackImporter.importFromFile(zip.name, zip, store)
                fail("应拦截商业闭源包：$zipName")
            } catch (e: UnsupportedCommercialOfflinePackException) {
                assertTrue(e.message!!.contains("商业闭源"))
            }
        }
        assertEquals("被拦截的包绝不应写入注册表", beforeCount, store.listAllPacks().size)
        assertEquals("被拦截后不应在 packsRootDir 留下残余目录", 0, store.packsRootDir.listFiles()?.size ?: 0)
    }
}
