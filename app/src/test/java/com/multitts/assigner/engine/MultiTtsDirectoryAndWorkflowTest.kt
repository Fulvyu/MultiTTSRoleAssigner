package com.multitts.assigner.engine

import com.multitts.assigner.data.db.VoiceProfileEntity
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePreference
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiTtsDirectoryAndWorkflowTest {

    private fun sampleProfile(
        id: String,
        code: String,
        name: String,
        pool: VoicePool = VoicePool.YOUNG_MALE,
        gender: Gender = Gender.MALE
    ): VoiceProfile = VoiceProfile(
        id = id,
        engineCode = "edge",
        engineName = "测试引擎",
        speakerCode = code,
        displayName = name,
        speakerName = "测试引擎•$name",
        desc = "测试音色",
        sampleRate = 24000,
        gender = gender,
        pool = pool,
        isNarrator = false,
        isDuplicateLowQuality = false,
        tier = VoiceTier.A,
        naturalnessScore = 85.0,
        isCustomImported = true
    )

    @Test
    fun diffAndMergeVoices_detectsNewVoicesAndPreservesUserRegroupingAndBlacklist() {
        val oldKept = VoiceProfileEntity.fromProfile(
            sampleProfile("edge_v1", "v1", "老张", VoicePool.YOUNG_MALE, Gender.MALE)
        ).copy(
            pool = VoicePool.ELDER_MALE.name,
            gender = Gender.MALE.name,
            isUserRegrouped = true,
            isPinned = true,
            sourceRelativePath = "edge/config.yaml"
        )
        val oldExcluded = VoiceProfileEntity.fromProfile(
            sampleProfile("edge_v2", "v2", "刺耳音", VoicePool.YOUNG_FEMALE, Gender.FEMALE)
        ).copy(
            isBlacklisted = true,
            sourceRelativePath = "edge/config.yaml"
        )
        val oldDeleted = VoiceProfileEntity.fromProfile(
            sampleProfile("edge_v3", "v3", "已删音色", VoicePool.YOUNG_MALE, Gender.MALE)
        ).copy(
            sourceRelativePath = "edge/config.yaml"
        )
        val manualUnlinked = VoiceProfileEntity.fromProfile(
            sampleProfile("manual_v9", "v9", "手动音色", VoicePool.YOUNG_FEMALE, Gender.FEMALE)
        )

        val scanned = listOf(
            MultiTtsDirectorySync.ScannedVoiceItem(
                sampleProfile("edge_v1", "v1", "老张", VoicePool.YOUNG_MALE, Gender.MALE),
                "edge/config.yaml"
            ),
            MultiTtsDirectorySync.ScannedVoiceItem(
                sampleProfile("edge_v2", "v2", "刺耳音", VoicePool.YOUNG_FEMALE, Gender.FEMALE),
                "edge/config.yaml"
            ),
            MultiTtsDirectorySync.ScannedVoiceItem(
                sampleProfile("edge_v4", "v4", "新导入音色", VoicePool.MATURE_FEMALE, Gender.FEMALE),
                "edge/config.yaml"
            )
        )

        val diff = MultiTtsDirectorySync.diffAndMergeVoices(
            scannedVoices = scanned,
            existingVoices = listOf(oldKept, oldExcluded, oldDeleted, manualUnlinked),
            markNewAsPending = true,
            nowMs = 123456L,
            strictSync = true
        )

        assertEquals(listOf("edge_v4"), diff.newVoiceIds)
        assertEquals(listOf("edge_v3", "manual_v9"), diff.removedVoiceIds)

        // 非严格模式仍保留无 sourceRelativePath 的独立条目
        val nonStrictDiff = MultiTtsDirectorySync.diffAndMergeVoices(
            scannedVoices = scanned,
            existingVoices = listOf(oldKept, oldExcluded, oldDeleted, manualUnlinked),
            markNewAsPending = true,
            nowMs = 123456L,
            strictSync = false
        )
        assertEquals(listOf("edge_v3"), nonStrictDiff.removedVoiceIds)

        // 文件夹清空时，严格同步应清空所有旧音色
        val emptyDirDiff = MultiTtsDirectorySync.diffAndMergeVoices(
            scannedVoices = emptyList(),
            existingVoices = listOf(oldKept, oldExcluded, manualUnlinked),
            markNewAsPending = true,
            nowMs = 123456L,
            strictSync = true
        )
        assertTrue(emptyDirDiff.mergedEntities.isEmpty())
        assertEquals(listOf("edge_v1", "edge_v2", "manual_v9"), emptyDirDiff.removedVoiceIds)

        val mergedV1 = diff.mergedEntities.first { it.id == "edge_v1" }
        assertEquals(VoicePool.ELDER_MALE.name, mergedV1.pool)
        assertTrue(mergedV1.isUserRegrouped)
        assertTrue(mergedV1.isPinned)
        assertFalse(mergedV1.isPendingReview)

        val mergedV2 = diff.mergedEntities.first { it.id == "edge_v2" }
        assertTrue(mergedV2.isBlacklisted)
        assertFalse(mergedV2.isPendingReview)

        val mergedV4 = diff.mergedEntities.first { it.id == "edge_v4" }
        assertTrue(mergedV4.isPendingReview)
        assertEquals(123456L, mergedV4.discoveredAtMs)
    }

    @Test
    fun removeSpeakerFromConfigYaml_removesOnlyMatchingBlock() {
        val yaml = """
            speakers:
              - name: 青年甲
                code: spk_001
                gender: 1
              - name: 待删音色
                code: spk_002
                gender: 0
              - name: 老年乙
                code: spk_003
                gender: 1
        """.trimIndent()

        val updated = MultiTtsDirectorySync.removeSpeakerFromConfigYaml(yaml, "spk_002", "待删音色")
        assertNotNull(updated)
        assertTrue(updated!!.contains("spk_001"))
        assertFalse(updated.contains("spk_002"))
        assertTrue(updated.contains("spk_003"))
    }

    @Test
    fun voiceAssigner_excludesPendingNewVoicesFromAutoAssignment() {
        val approved = sampleProfile("edge_ok", "ok", "已审青年", VoicePool.YOUNG_MALE, Gender.MALE)
        val pendingNew = sampleProfile("edge_new", "new", "待审新音", VoicePool.YOUNG_MALE, Gender.MALE)

        val ranked = VoiceAssigner.filterAndRankVoices(
            voices = listOf(approved, pendingNew),
            preferences = mapOf(
                "edge_ok" to VoicePreference("edge_ok", isPendingReview = false),
                "edge_new" to VoicePreference("edge_new", isPendingReview = true)
            ),
            options = AssignOptions(enabledEngines = setOf("edge"))
        )

        assertEquals(1, ranked.size)
        assertEquals("edge_ok", ranked.first().profile.id)
    }

    @Test
    fun nearbySpeakersWindow_includesBothBeforeAndAfter5000CharsSortedByDistance() = runBlocking {
        val nerData = NerModelData()
        val voices = listOf(
            VoiceSpeaker(id = "e_1", engineCode = "e", engineName = "e", speakerCode = "1", displayName = "男1", gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, naturalnessScore = 90.0),
            VoiceSpeaker(id = "e_2", engineCode = "e", engineName = "e", speakerCode = "2", displayName = "女1", gender = Gender.FEMALE, pool = VoicePool.YOUNG_FEMALE, naturalnessScore = 90.0),
            VoiceSpeaker(id = "e_3", engineCode = "e", engineName = "e", speakerCode = "3", displayName = "男2", gender = Gender.MALE, pool = VoicePool.MATURE_MALE, naturalnessScore = 88.0)
        )
        val reg = RoleRegistry(
            modelData = nerData,
            initialVoices = voices,
            initialRoles = listOf(
                RoleEntry(name = "远古路人", group = "测试书", speakerId = "e_1", gender = Gender.MALE),
                RoleEntry(name = "林凡", group = "测试书", speakerId = "e_1", gender = Gender.MALE),
                RoleEntry(name = "苏婉", group = "测试书", speakerId = "e_2", gender = Gender.FEMALE),
                RoleEntry(name = "后续角色", group = "测试书", speakerId = "e_3", gender = Gender.MALE)
            )
        )
        val sm = DialogueStateMachine(nerData, reg)
        val lifecycle = ModelLifecycleManager(null, nerData)
        val coord = AttributionCoordinator(reg, sm, lifecycle)
        val settings = ProxySettings()

        // 0: 远古路人（之后再填充 6000 字，超出前 5000 字窗口）
        coord.attributeParagraph("测试书", "远古路人道：“我很早就出场了。”", settings)
        val filler = "这是一段纯粹用于拉开字数距离的环境描写。".repeat(320) // > 6000 chars
        coord.attributeParagraph("测试书", filler, settings)

        // 前 5000 字内：林凡
        coord.attributeParagraph("测试书", "林凡皱眉道：“情况不对。”", settings)
        // 目标疑难句（无显式说话人）
        coord.attributeParagraph("测试书", "“别急，先看看。”", settings)
        // 后 5000 字内：苏婉、后续角色
        coord.attributeParagraph("测试书", "苏婉轻声道：“我来探路。”", settings)
        coord.attributeParagraph("测试书", "后续角色点头表示同意。", settings)

        val targetLog = coord.liveLogs.value.first { it.utteranceText.contains("别急") }
        val nearby = coord.getNearbySpeakersForLog(targetLog, windowChars = 5000)

        assertTrue("应包含前5000字内的林凡", nearby.contains("林凡"))
        assertTrue("应包含后5000字内的苏婉", nearby.contains("苏婉"))
        assertTrue("应包含后5000字内旁白提及的后续角色", nearby.contains("后续角色"))
        assertTrue("林凡和苏婉应排在超出5000字窗口的远古路人之前", nearby.indexOf("林凡") < nearby.indexOf("远古路人"))
    }

    @Test
    fun downstreamClient_buildsInlineVoiceTagAndForwarderCandidates() {
        val client = MultiTtsDownstreamClient(context = null)
        val candidates = client.buildForwarderVoiceCandidates(
            voiceId = "edge_zh-CN-YunxiNeural",
            voiceCode = "zh-CN-YunxiNeural",
            voiceDisplayName = "云希"
        )
        assertEquals(listOf("zh-CN-YunxiNeural", "edge_zh-CN-YunxiNeural", "云希"), candidates)

        val tag = client.pickInlineVoiceTag("云希", "zh-CN-YunxiNeural", "edge_zh-CN-YunxiNeural")
        assertEquals("[voice=\"云希\"]你好世界", client.buildInlineVoiceTagPayload("你好世界", tag))
    }
}
