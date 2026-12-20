package com.multitts.assigner.engine

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.data.repo.OnlineEngineMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuLiveMirrorSyncTest {

    @Test
    fun parseConfigYamlSupportsPlainListItemsWithoutJavaClassTag() {
        val enginesYaml = """
            !!org.nobody.multitts.tts.engine.EngineConfig
            engines:
            - code: isstts
              name: IssTTS
              type: inner
        """.trimIndent()
        val configYaml = """
            isstts:
            - code: xiaoyan
              name: 小燕
              desc: 温柔女声
              gender: 0
              sampleRate: 16000
              type: 0
            - code: xiaoyu
              name: 小宇
              desc: 沉稳男声
              gender: 1
              sampleRate: 16000
              type: 0
        """.trimIndent()

        val pack = VoicePackImporter.parseYamlPairRich(enginesYaml, configYaml)
        assertEquals(2, pack.voices.size)
        assertEquals("isstts_xiaoyan", pack.voices[0].id)
        assertEquals("IssTTS", pack.voices[0].engineName)
        assertEquals("小燕", pack.voices[0].displayName)
        assertEquals(Gender.FEMALE, pack.voices[0].gender)
        assertEquals("isstts_xiaoyu", pack.voices[1].id)
        assertEquals(Gender.MALE, pack.voices[1].gender)
    }

    @Test
    fun liveMultiTtsVoicesStrictlyExcludeStaleGhostEnginesAndIncludeDisklessEngines() {
        // 磁盘上残留旧 voice_pool.yaml 里的幽灵在线音色（huoshan / xfpeiyin）
        val ghostPoolVoices = mapOf(
            "huoshan_bv001" to dummyVoice("huoshan_bv001", "huoshan", "huoshan", "bv001", "丹妮尔", isOnline = true),
            "xfpeiyin_x4" to dummyVoice("xfpeiyin_x4", "xfpeiyin", "xfpeiyin", "x4", "讯飞测试", isOnline = true)
        )
        // 磁盘 config.yaml 里有 BDeTTS 与搜狗，但没有 IssTTS（模拟导入后未保留 config.yaml）
        val diskConfigVoices = mapOf(
            "bdetts_along" to dummyVoice("bdetts_along", "bdetts", "BDeTTS", "along", "度阿龙"),
            "sougou_guishu" to dummyVoice("sougou_guishu", "sougou", "搜狗离线", "guishu", "深沉大叔")
        )
        val engineMeta = mapOf(
            "bdetts" to OnlineEngineMeta("bdetts", "BDeTTS", "inner", false),
            "sougou" to OnlineEngineMeta("sougou", "搜狗离线", "inner", false)
        )

        // MultiTTS 实时数据库 (TTSService.onGetVoices) 只返回真正安装的 BDeTTS、搜狗、IssTTS（以及一个应排除的 audios 音效）
        val liveSnapshots = listOf(
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot("bdetts_along", isNetworkRequired = false),
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot("sougou_guishu", isNetworkRequired = false),
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot(
                name = "isstts_xiaoyan",
                isNetworkRequired = false,
                features = setOf("name=小燕", "gender=0")
            ),
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot("audios_cough01", isNetworkRequired = false)
        )

        val merged = ShizukuMultiTtsBridge.mergeLiveVoicesWithDiskMetadata(
            liveVoices = liveSnapshots,
            configVoices = diskConfigVoices,
            poolMetaVoices = ghostPoolVoices,
            engineMetaByCode = engineMeta,
            rootDeclaredEngineCodes = emptySet()
        )

        val ids = merged.map { it.id }.toSet()
        assertEquals(3, merged.size)
        assertTrue(ids.contains("bdetts_along"))
        assertTrue(ids.contains("sougou_guishu"))
        assertTrue(ids.contains("isstts_xiaoyan"))
        assertFalse("旧 voice_pool 幽灵引擎绝不能混入", ids.contains("huoshan_bv001"))
        assertFalse("旧 voice_pool 幽灵引擎绝不能混入", ids.contains("xfpeiyin_x4"))
        assertFalse("Audios 音效绝不能混入", ids.contains("audios_cough01"))

        val iss = merged.first { it.id == "isstts_xiaoyan" }
        assertEquals("IssTTS", iss.engineName)
        assertEquals("小燕", iss.displayName)
        assertEquals(Gender.FEMALE, iss.gender)
        assertFalse(iss.isOnline)
    }

    @Test
    fun fallbackWhenLiveEnumEmptyUsesConfigAndNeverLetsVoicePoolOverwriteConfig() {
        val ghostPoolVoices = mapOf(
            "huoshan_bv001" to dummyVoice("huoshan_bv001", "huoshan", "huoshan", "bv001", "丹妮尔", isOnline = true)
        )
        val diskConfigVoices = mapOf(
            "isstts_xiaoyan" to dummyVoice("isstts_xiaoyan", "isstts", "IssTTS", "xiaoyan", "小燕"),
            "bdetts_along" to dummyVoice("bdetts_along", "bdetts", "BDeTTS", "along", "度阿龙"),
            "oldengine_x" to dummyVoice("oldengine_x", "oldengine", "oldengine", "x", "残留旧引擎")
        )

        val merged = ShizukuMultiTtsBridge.mergeLiveVoicesWithDiskMetadata(
            liveVoices = emptyList(),
            configVoices = diskConfigVoices,
            poolMetaVoices = ghostPoolVoices,
            engineMetaByCode = emptyMap(),
            rootDeclaredEngineCodes = setOf("isstts", "bdetts")
        )

        val ids = merged.map { it.id }.toSet()
        assertEquals(setOf("isstts_xiaoyan", "bdetts_along"), ids)
    }

    @Test
    fun filtersVirtualSetAndNamelessOpaqueIdsWhileExtractingPlainFeatures() {
        val liveSnapshots = listOf(
            // MultiTTS 硬编码虚拟“跟随设置”语音，必须过滤
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot(
                name = "SET",
                isNetworkRequired = false,
                features = setOf("跟随设置")
            ),
            // 音效/音频条目，必须过滤
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot(
                name = "4-1684922056958381",
                isNetworkRequired = false,
                features = setOf("敲门声", "音频", "未知")
            ),
            // 无有效中文名的纯数字时间戳内部 ID，必须过滤
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot(
                name = "4-1684922056958383",
                isNetworkRequired = false,
                features = setOf("离线", "男")
            ),
            // 带真实中文名的内部 ID（MultiTTS 原生纯字符串 HashSet features），应保留并还原中文名与性别
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot(
                name = "4-1684922056958389",
                isNetworkRequired = false,
                features = setOf("离线", "女", "沈瑶", "温柔御姐女声")
            ),
            // 无 config.yaml 的标准引擎，使用 MultiTTS 原生纯字符串 features 提取中文名与性别
            ShizukuMultiTtsBridge.LiveTtsVoiceSnapshot(
                name = "isstts_zhuoyuan",
                isNetworkRequired = false,
                features = setOf("离线", "男", "卓沅", "沉稳青年男声")
            )
        )

        val merged = ShizukuMultiTtsBridge.mergeLiveVoicesWithDiskMetadata(
            liveVoices = liveSnapshots,
            configVoices = emptyMap(),
            poolMetaVoices = emptyMap(),
            engineMetaByCode = emptyMap(),
            rootDeclaredEngineCodes = emptySet()
        )

        val ids = merged.map { it.id }.toSet()
        assertEquals(setOf("4-1684922056958389", "isstts_zhuoyuan"), ids)
        assertFalse(ids.contains("SET"))
        assertFalse(ids.contains("4-1684922056958381"))
        assertFalse(ids.contains("4-1684922056958383"))

        val shenYao = merged.first { it.id == "4-1684922056958389" }
        assertEquals("沈瑶", shenYao.displayName)
        assertEquals(Gender.FEMALE, shenYao.gender)
        assertEquals("温柔御姐女声", shenYao.desc)

        val zhuoYuan = merged.first { it.id == "isstts_zhuoyuan" }
        assertEquals("卓沅", zhuoYuan.displayName)
        assertEquals(Gender.MALE, zhuoYuan.gender)
        assertEquals("IssTTS", zhuoYuan.engineName)
    }

    private fun dummyVoice(
        id: String,
        engineCode: String,
        engineName: String,
        speakerCode: String,
        displayName: String,
        isOnline: Boolean = false
    ) = VoiceProfile(
        id = id,
        engineCode = engineCode,
        engineName = engineName,
        speakerCode = speakerCode,
        displayName = displayName,
        speakerName = "$engineName•$displayName",
        desc = "",
        sampleRate = 24000,
        gender = Gender.MALE,
        pool = VoicePool.YOUNG_MALE,
        isNarrator = false,
        isDuplicateLowQuality = false,
        tier = VoiceTier.C,
        naturalnessScore = 80.0,
        isCustomImported = true,
        isOnline = isOnline
    )
}
