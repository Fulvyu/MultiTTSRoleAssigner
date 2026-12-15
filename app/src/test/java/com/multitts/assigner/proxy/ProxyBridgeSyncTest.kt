package com.multitts.assigner.proxy

import com.multitts.assigner.data.db.BookProjectEntity
import com.multitts.assigner.data.model.AgeGroup as AssignerAgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.compat.AgeGroup as ProxyAgeGroup
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.compat.toProxyAgeGroup
import com.multitts.assigner.proxy.compat.toVoiceSpeaker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProxyBridgeSyncTest {

    private fun loadNerModel(): NerModelData {
        val candidates = listOf(
            File("src/main/assets/ner_model.json"),
            File("app/src/main/assets/ner_model.json")
        )
        val file = candidates.first { it.exists() }
        return file.inputStream().use { NerModelData.load(it) }
    }

    @Test
    fun test_book_matching_and_active_book_fallback() {
        val books = listOf(
            BookProjectEntity(id = 1L, title = "神秘复苏", fileName = "smfs.txt", format = "TXT", totalChars = 100000L),
            BookProjectEntity(id = 2L, title = "诡秘之主", fileName = "gmzz.epub", format = "EPUB", totalChars = 200000L),
            BookProjectEntity(id = 3L, title = "道诡异仙（精校版）", fileName = "dgyx.txt", format = "TXT", totalChars = 150000L)
        )

        // 1. 精确匹配
        assertEquals("诡秘之主", ProxyBridgeSync.resolveBookGroupFromSnapshot("诡秘之主", books, activeBookId = 1L))
        // 2. 书名号与扩展名归一化匹配
        assertEquals("神秘复苏", ProxyBridgeSync.resolveBookGroupFromSnapshot("《神秘复苏》.txt", books, activeBookId = 2L))
        // 3. 子串包含模糊匹配
        assertEquals("道诡异仙（精校版）", ProxyBridgeSync.resolveBookGroupFromSnapshot("道诡异仙", books, activeBookId = 1L))
        // 4. 系统 TTS 占位符或未知书名时，准确回退到用户「设为当前听书」的 activeBookId
        assertEquals("诡秘之主", ProxyBridgeSync.resolveBookGroupFromSnapshot("系统TTS默认书", books, activeBookId = 2L))
        assertEquals("诡秘之主", ProxyBridgeSync.resolveBookGroupFromSnapshot("一本不存在的书", books, activeBookId = 2L))
        assertEquals("诡秘之主", ProxyBridgeSync.resolveBookGroupFromSnapshot("", books, activeBookId = 2L))
        // 5. 未设定 activeBookId 时兜底第一本
        assertEquals("神秘复苏", ProxyBridgeSync.resolveBookGroupFromSnapshot("系统TTS默认书", books, activeBookId = null))
    }

    @Test
    fun test_age_group_and_voice_profile_bidirectional_mapping() {
        assertEquals(ProxyAgeGroup.YOUTH, AssignerAgeGroup.YOUNG.toProxyAgeGroup())
        assertEquals(ProxyAgeGroup.MIDDLE, AssignerAgeGroup.MATURE.toProxyAgeGroup())
        assertEquals(ProxyAgeGroup.OLD, AssignerAgeGroup.ELDER.toProxyAgeGroup())
        assertEquals(ProxyAgeGroup.CHILD, AssignerAgeGroup.CHILD.toProxyAgeGroup())

        assertEquals(AssignerAgeGroup.YOUNG, ProxyAgeGroup.YOUTH.toAssignerAgeGroup())
        assertEquals(AssignerAgeGroup.YOUNG, ProxyAgeGroup.UNKNOWN.toAssignerAgeGroup())
        assertEquals(AssignerAgeGroup.MATURE, ProxyAgeGroup.MIDDLE.toAssignerAgeGroup())
        assertEquals(AssignerAgeGroup.ELDER, ProxyAgeGroup.OLD.toAssignerAgeGroup())
        assertEquals(AssignerAgeGroup.CHILD, ProxyAgeGroup.CHILD.toAssignerAgeGroup())

        val profile = VoiceProfile(
            id = "microsoft_zh-CN-YunxiNeural",
            engineCode = "microsoft",
            engineName = "微软离线",
            speakerCode = "zh-CN-YunxiNeural",
            displayName = "云希",
            speakerName = "微软离线•云希",
            desc = "标准旁白",
            sampleRate = 24000,
            gender = Gender.MALE,
            pool = VoicePool.YOUNG_MALE,
            isNarrator = true,
            tier = VoiceTier.S,
            naturalnessScore = 99.0
        )
        val speaker = profile.toVoiceSpeaker()
        assertEquals("zh-CN-YunxiNeural", speaker.effectiveVoiceKey())
        assertEquals(profile, speaker.toVoiceProfile())
    }

    @Test
    fun test_role_registry_replace_and_selectable_voice_constraints() {
        val model = loadNerModel()
        val narrator = VoiceSpeaker(
            id = "narrator_1",
            speakerCode = "narrator_code",
            displayName = "旁白大叔",
            speakerName = "引擎•旁白",
            gender = Gender.MALE,
            pool = VoicePool.YOUNG_MALE,
            isNarrator = true,
            naturalnessScore = 98.0
        )
        val disabledOrBlacklisted = VoiceSpeaker(
            id = "disabled_male",
            speakerCode = "disabled_code",
            displayName = "禁用男声",
            speakerName = "引擎•禁用",
            gender = Gender.MALE,
            pool = VoicePool.YOUNG_MALE,
            isNarrator = false,
            naturalnessScore = 97.0
        )
        val activeMale = VoiceSpeaker(
            id = "active_male",
            speakerCode = "active_code",
            displayName = "可用青男",
            speakerName = "引擎•可用青男",
            gender = Gender.MALE,
            pool = VoicePool.YOUNG_MALE,
            isNarrator = false,
            naturalnessScore = 90.0
        )

        val reg = RoleRegistry(model)
        reg.setVoices(
            voices = listOf(narrator, disabledOrBlacklisted, activeMale),
            selectableIds = setOf("active_male")
        )

        val settings = ProxySettings(narratorSpeakerId = "narrator_1")

        // 旁白即使未在 selectableIds，也必须可以被正常解析
        val narRes = reg.resolveOrAssignVoice("测试书", SpecialRoles.NARRATOR_KEY, settings)
        assertEquals("narrator_code", narRes.voiceCode)

        // 普通新角色应严格从 selectableIds 中选取，跳过 disabled_male 和 narrator_1
        val newChar = reg.resolveOrAssignVoice("测试书", "张三", settings, "他冷声说道。")
        assertEquals("active_code", newChar.voiceCode)
        assertNotEquals("disabled_code", newChar.voiceCode)

        // replaceBookRoles 原子替换不应触发 onRolePersisted 死循环，且旧角色会被清理
        var persistedCalls = 0
        reg.onRolePersisted = { persistedCalls++ }
        reg.replaceBookRoles(
            "测试书",
            listOf(
                RoleEntry(
                    name = "李四",
                    group = "测试书",
                    speakerId = "active_male",
                    speakerName = "引擎•可用青男",
                    gender = Gender.MALE
                )
            )
        )
        assertEquals(0, persistedCalls)
        assertEquals(listOf("李四"), reg.getRolesForBook("测试书").map { it.name })

        reg.removeBookGroup("测试书")
        assertTrue(reg.getRolesForBook("测试书").isEmpty())
        assertNull(ProxyBridgeSync.findMatchingBook("系统TTS默认书", emptyList()))
    }
}
