package com.multitts.assigner.data

import com.multitts.assigner.data.backup.AppBackupPayload
import com.multitts.assigner.data.backup.BackupBookEntry
import com.multitts.assigner.data.backup.BackupCorrectionEntry
import com.multitts.assigner.data.backup.BackupEngineEntry
import com.multitts.assigner.data.backup.BackupProxyVoicePrefs
import com.multitts.assigner.data.backup.BackupRoleEntry
import com.multitts.assigner.data.backup.BackupVoiceDisplayPrefs
import com.multitts.assigner.data.backup.BackupVoiceEntry
import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePoolCustomConfig
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.VoiceAssigner
import com.multitts.assigner.engine.VoiceTierResolver
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppBackupAndMissingVoiceTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Test
    fun `backup payload preserves voice ratings tuning and book roles without novel text`() {
        val voice = BackupVoiceEntry(
            id = "bytedance_BV119_24k",
            engineCode = "bytedance",
            engineName = "火山引擎",
            speakerCode = "BV119_24k",
            displayName = "火山-云舟",
            speakerName = "云舟",
            desc = "清朗青年",
            gender = Gender.MALE.name,
            pool = VoicePool.YOUNG_MALE.name,
            tier = VoiceTier.S.name,
            naturalnessScore = 96.5,
            isPinned = true,
            isUserRegrouped = true,
            speed = 1.15f,
            pitch = 0.92f,
            volume = 1.1f
        )
        val role = BackupRoleEntry(
            name = "林动",
            aliasesJson = "[\"小动\"]",
            dialogueCount = 128,
            totalCount = 310,
            gender = Gender.MALE.name,
            ageGroup = AgeGroup.YOUNG.name,
            speakerId = "bytedance_BV119_24k",
            speakerName = "云舟",
            isLocked = true
        )
        val book = BackupBookEntry(
            title = "武动乾坤",
            fileName = "武动乾坤.txt",
            format = "阅读联动",
            totalChars = 500_000L,
            legadoBookUrl = "https://example.com/book/123",
            legadoLastChapterIndex = 42,
            roles = listOf(role)
        )
        val payload = AppBackupPayload(
            schemaVersion = 1,
            appVersion = "8.0.0",
            voices = listOf(voice),
            engines = listOf(BackupEngineEntry("bytedance", "火山引擎", isEnabled = true, voiceCount = 1)),
            books = listOf(book),
            blacklistWords = listOf("说道", "问道"),
            correctionSamples = listOf(
                BackupCorrectionEntry(
                    bookKey = "武动乾坤",
                    utteranceText = "林动冷笑一声",
                    correctedSpeaker = "林动"
                )
            ),
            proxyVoicePrefs = BackupProxyVoicePrefs(
                narratorSpeakerId = "microsoft_zh-CN-YunxiNeural",
                globalVoiceSpeed = 1.08f,
                activeBookTitle = "武动乾坤"
            )
        )

        val raw = json.encodeToString(payload)
        val decoded = json.decodeFromString<AppBackupPayload>(raw)

        assertEquals("8.0.0", decoded.appVersion)
        assertEquals(1, decoded.voices.size)
        val dv = decoded.voices.first()
        assertEquals("S", dv.tier)
        assertTrue(dv.isPinned)
        assertTrue(dv.isUserRegrouped)
        assertEquals(1.15f, dv.speed, 0.001f)
        assertEquals(0.92f, dv.pitch, 0.001f)
        assertEquals(1.1f, dv.volume, 0.001f)

        val dbBook = decoded.books.first()
        assertEquals("https://example.com/book/123", dbBook.legadoBookUrl)
        assertEquals(42, dbBook.legadoLastChapterIndex)
        assertEquals("bytedance_BV119_24k", dbBook.roles.first().speakerId)
        assertTrue(dbBook.roles.first().isLocked)
        assertEquals(1.08f, decoded.proxyVoicePrefs.globalVoiceSpeed, 0.001f)
    }

    @Test
    fun `missing voice in MultiTTS is preserved with tuning and excluded from assignment`() {
        val missingEntity = VoiceProfileEntity(
            id = "missing_s_tier",
            engineCode = "microsoft",
            engineName = "微软",
            speakerCode = "s1",
            displayName = "微软-缺失高音",
            speakerName = "缺失高音",
            desc = "本地未导",
            sampleRate = 24000,
            gender = Gender.MALE.name,
            pool = VoicePool.YOUNG_MALE.name,
            isNarrator = false,
            isDuplicateLowQuality = false,
            tier = VoiceTier.S.name,
            naturalnessScore = 99.0,
            isPinned = true,
            isUserRegrouped = true,
            speed = 1.2f,
            pitch = 0.95f,
            volume = 1.05f,
            isMissingInMultiTts = true
        )
        val availableEntity = VoiceProfileEntity(
            id = "available_b_tier",
            engineCode = "microsoft",
            engineName = "微软",
            speakerCode = "s2",
            displayName = "微软-在线可用",
            speakerName = "可用青男",
            desc = "正常音色",
            sampleRate = 24000,
            gender = Gender.MALE.name,
            pool = VoicePool.YOUNG_MALE.name,
            isNarrator = false,
            isDuplicateLowQuality = false,
            tier = VoiceTier.B.name,
            naturalnessScore = 76.0,
            isMissingInMultiTts = false
        )

        // 校验 VoiceTierResolver 排除缺失音色
        val engines = setOf("microsoft")
        assertFalse(VoiceTierResolver.isEntityEligible(missingEntity, engines, excludeAllNarrators = true))
        assertTrue(VoiceTierResolver.isEntityEligible(availableEntity, engines, excludeAllNarrators = true))

        // 校验 VoiceAssigner 自动分配绝不会选用 [未导入Multitts] 音色
        val voices = listOf(missingEntity.toProfile(), availableEntity.toProfile())
        val prefs = mapOf(
            missingEntity.id to missingEntity.toPreference(),
            availableEntity.id to availableEntity.toPreference()
        )
        val roles = listOf(
            RoleItem(id = 1L, bookId = 1L, name = "萧炎", dialogueCount = 50, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG)
        )
        val result = VoiceAssigner.assign(
            roles = roles,
            voices = voices,
            preferences = prefs,
            options = AssignOptions(enabledEngines = engines)
        )
        assertEquals("available_b_tier", result.roles.first().speakerId)

        // 校验当缺失音色后来补导进 MultiTTS 并执行目录合并时，自动摘除缺失标记且无损保留原评级与调音
        val recoveredEntity = VoiceProfileEntity.fromProfile(
            profile = missingEntity.toProfile().copy(tier = VoiceTier.C, speed = 1.0f),
            pref = missingEntity.toPreference(),
            existing = missingEntity,
            isMissingInMultiTtsOverride = false
        )
        assertFalse(recoveredEntity.isMissingInMultiTts)
        assertEquals(VoiceTier.S.name, recoveredEntity.tier)
        assertEquals(1.2f, recoveredEntity.speed, 0.001f)
        assertTrue(recoveredEntity.isPinned)
    }

    @Test
    fun `backup preserves voice customName and display pool prefs while staying compatible with legacy json`() {
        val voice = BackupVoiceEntry(
            id = "bdetts_qingyan",
            engineCode = "bdetts",
            engineName = "BDeTTS",
            speakerCode = "qingyan",
            displayName = "💕◉⦿清妍",
            speakerName = "BDeTTS•💕◉⦿清妍",
            customName = "温柔女主音",
            gender = Gender.FEMALE.name,
            pool = VoicePool.MATURE_FEMALE.name,
            tier = VoiceTier.S.name
        )
        val payload = AppBackupPayload(
            schemaVersion = 1,
            appVersion = "8.10.2",
            voices = listOf(voice),
            voiceDisplayPrefs = BackupVoiceDisplayPrefs(
                showVoiceDecorativeSymbols = true,
                showVoiceSource = true,
                voicePoolConfigs = mapOf(
                    VoicePool.MATURE_FEMALE.name to VoicePoolCustomConfig(
                        customLabel = "方言/特色",
                        autoAssignEnabled = false
                    )
                )
            )
        )
        val decoded = json.decodeFromString<AppBackupPayload>(json.encodeToString(payload))
        assertEquals("温柔女主音", decoded.voices.first().customName)
        assertEquals(true, decoded.voiceDisplayPrefs?.showVoiceDecorativeSymbols)
        assertEquals(true, decoded.voiceDisplayPrefs?.showVoiceSource)
        val matureCfg = decoded.voiceDisplayPrefs?.voicePoolConfigs?.get(VoicePool.MATURE_FEMALE.name)
        assertEquals("方言/特色", matureCfg?.customLabel)
        assertEquals(false, matureCfg?.autoAssignEnabled)

        // 目录刷新合并时应无损保留用户自定义音色名称
        val existingEntity = voice.toEntity()
        val refreshed = VoiceProfileEntity.fromProfile(
            profile = existingEntity.toProfile().copy(displayName = "💕◉⦿清妍", customName = ""),
            existing = existingEntity
        )
        assertEquals("温柔女主音", refreshed.customName)

        // 旧版不含 voiceDisplayPrefs 和 customName 的 JSON 备份反序列化完全兼容
        val legacyJson = """{"schemaVersion":1,"appVersion":"8.10.1","voices":[{"id":"v1","engineCode":"e","engineName":"E","speakerCode":"s","displayName":"原名","speakerName":"E•原名"}]}"""
        val legacyDecoded = json.decodeFromString<AppBackupPayload>(legacyJson)
        assertEquals("", legacyDecoded.voices.first().customName)
        assertEquals(null, legacyDecoded.voiceDisplayPrefs)
        assertEquals(null, legacyDecoded.proxyVoicePrefs.localLlmTimeoutMs)
        assertEquals(null, legacyDecoded.proxyVoicePrefs.localLlmOfflineTimeoutMs)
        assertTrue(legacyDecoded.customReadingRules.isEmpty())

        // 新版全量备份保留双端侧超时与用户自定义朗读规则
        val v8102Payload = AppBackupPayload(
            schemaVersion = 1,
            appVersion = "8.10.2",
            proxyVoicePrefs = BackupProxyVoicePrefs(
                localLlmTimeoutMs = 8_500L,
                localLlmOfflineTimeoutMs = 120_000L
            ),
            customReadingRules = listOf(
                com.multitts.assigner.proxy.rules.CustomReadingRule(
                    id = "c1",
                    name = "自定义多音",
                    source = "重来",
                    target = "崇来",
                    isRegex = false,
                    enabled = true
                )
            )
        )
        val v8102Decoded = json.decodeFromString<AppBackupPayload>(json.encodeToString(v8102Payload))
        assertEquals(8_500L, v8102Decoded.proxyVoicePrefs.localLlmTimeoutMs)
        assertEquals(120_000L, v8102Decoded.proxyVoicePrefs.localLlmOfflineTimeoutMs)
        assertEquals(1, v8102Decoded.customReadingRules.size)
        assertEquals("崇来", v8102Decoded.customReadingRules.first().target)
    }
}
