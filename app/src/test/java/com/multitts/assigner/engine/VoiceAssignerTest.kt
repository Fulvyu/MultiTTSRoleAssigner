package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.AssignOptions
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.RoleItem
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoiceCatalogFile
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePreference
import com.multitts.assigner.data.model.VoiceProfile
import com.multitts.assigner.data.model.VoiceTier
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VoiceAssignerTest {

    private fun loadCatalog(): List<VoiceProfile> {
        val candidates = listOf(
            File("src/test/resources/fixtures/voice_catalog.json"),
            File("app/src/test/resources/fixtures/voice_catalog.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("未找到测试夹具 voice_catalog.json")
        val json = Json { ignoreUnknownKeys = true }
        val catalog = json.decodeFromString<VoiceCatalogFile>(file.readText(Charsets.UTF_8))
        assertEquals(302, catalog.voices.size)
        return catalog.voices
    }

    @Test
    fun heroVoicesMatchTopNaturalnessAndAvoidNarrators() {
        val voices = loadCatalog()
        val voiceMap = voices.associateBy { it.id }

        val roles = listOf(
            RoleItem(name = "男主", dialogueCount = 500, totalCount = 900, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG),
            RoleItem(name = "男二", dialogueCount = 300, totalCount = 500, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG),
            RoleItem(name = "女主", dialogueCount = 450, totalCount = 800, gender = Gender.FEMALE, ageGroup = AgeGroup.YOUNG),
            RoleItem(name = "龙套", dialogueCount = 1, totalCount = 1, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG)
        )

        val result = VoiceAssigner.assign(
            roles = roles,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(minSpeakThreshold = 2, excludeAllNarrators = true)
        )

        val assignedMap = result.roles.associateBy { it.name }
        val male1Voice = assignedMap["男主"]?.speakerId?.let { voiceMap[it] }
        val male2Voice = assignedMap["男二"]?.speakerId?.let { voiceMap[it] }
        val femaleVoice = assignedMap["女主"]?.speakerId?.let { voiceMap[it] }
        assertNotNull(male1Voice)
        assertNotNull(male2Voice)
        assertNotNull(femaleVoice)
        assertEquals(VoiceTier.S, male1Voice?.tier)
        assertEquals(VoiceTier.S, male2Voice?.tier)
        assertEquals(VoiceTier.S, femaleVoice?.tier)
        assertFalse("男主与男二不应撞声", male1Voice?.id == male2Voice?.id)
        // 低于阈值的龙套暂不分配
        assertEquals(null, assignedMap["龙套"]?.speakerId)

        // 不允许任何角色分配到旁白音色
        for (r in result.roles) {
            val vp = r.speakerId?.let { voiceMap[it] }
            if (vp != null) {
                assertFalse("角色 ${r.name} 不应分配到旁白音色 ${vp.speakerName}", vp.isNarrator)
            }
        }
    }

    @Test
    fun elderPoolOverflowBorrowsMaturePoolWithoutHeroCollision() {
        val voices = loadCatalog()

        // 构造 12 个老年男（ELDER_MALE 池共 8 个，第 9~12 个应向 MATURE_MALE 借调且不撞音）
        val elders = (1..12).map { i ->
            RoleItem(
                name = "长老$i",
                dialogueCount = 100 - i,
                totalCount = 150 - i,
                gender = Gender.MALE,
                ageGroup = AgeGroup.ELDER
            )
        }

        val res = VoiceAssigner.assign(
            roles = elders,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(minSpeakThreshold = 2, exclusiveHeroCount = 10)
        )

        val used = res.roles.mapNotNull { it.speakerId }
        assertEquals(12, used.size)
        assertEquals(12, used.distinct().size)
    }

    @Test
    fun massiveRolesProtectHeroExclusiveVoicesFromReuse() {
        val voices = loadCatalog()
        // 制造 200 个男性青年角色（远超全库所有可用男声总和），测试主角独占机制
        val manyMales = (1..200).map { i ->
            RoleItem(
                name = "男角$i",
                dialogueCount = 1000 - i,
                totalCount = 1200 - i,
                gender = Gender.MALE,
                ageGroup = AgeGroup.YOUNG
            )
        }

        val res = VoiceAssigner.assign(
            roles = manyMales,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(minSpeakThreshold = 2, exclusiveHeroCount = 15)
        )

        assertEquals(200, res.assignedCount)
        assertTrue(res.reusedCount > 0)

        val heroVoiceIds = res.roles.take(15).mapNotNull { it.speakerId }
        assertEquals(15, heroVoiceIds.distinct().size)

        val lowRankVoiceIds = res.roles.drop(15).mapNotNull { it.speakerId }.toSet()
        for (hv in heroVoiceIds) {
            assertFalse("主角独占音色 $hv 绝不可被低频角色复用", hv in lowRankVoiceIds)
        }
    }

    @Test
    fun lockedVoiceIsPreservedAcrossReassign() {
        val voices = loadCatalog()
        val roles = listOf(
            RoleItem(
                name = "男主",
                dialogueCount = 200,
                totalCount = 300,
                gender = Gender.MALE,
                ageGroup = AgeGroup.YOUNG,
                speakerId = "bytedance_BV107_24k",
                speakerName = "字节跳动•★儒雅大叔",
                isLocked = true
            ),
            RoleItem(
                name = "男配",
                dialogueCount = 180,
                totalCount = 250,
                gender = Gender.MALE,
                ageGroup = AgeGroup.MATURE
            )
        )

        val res = VoiceAssigner.assign(roles, voices, emptyMap(), AssignOptions())
        val byName = res.roles.associateBy { it.name }
        assertEquals("bytedance_BV107_24k", byName["男主"]?.speakerId)
        assertNotNull(byName["男配"]?.speakerId)
        assertFalse("男配不应撞到男主手动锁定的音色", byName["男配"]?.speakerId == "bytedance_BV107_24k")
    }

    @Test
    fun explicitTierPriorityAndPinnedVoicesPrecedence() {
        val voices = buildTestPoolVoices()
        val roles = listOf(
            RoleItem(name = "男一", dialogueCount = 300, totalCount = 500, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG),
            RoleItem(name = "男二", dialogueCount = 200, totalCount = 400, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG),
            RoleItem(name = "男三", dialogueCount = 100, totalCount = 200, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG),
            RoleItem(name = "男四", dialogueCount = 50, totalCount = 100, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG)
        )
        val res = VoiceAssigner.assign(roles, voices, emptyMap(), AssignOptions())
        val byName = res.roles.associateBy { it.name }
        // 按 S → A → B → C 严格优先级分配
        assertEquals("test_s", byName["男一"]?.speakerId)
        assertEquals("test_a", byName["男二"]?.speakerId)
        assertEquals("test_b", byName["男三"]?.speakerId)
        assertEquals("test_c", byName["男四"]?.speakerId)
    }

    @Test
    fun cleanShortNameStripsEnginePrefixesAndEmojis() {
        assertEquals("清妍", VoiceProfile.cleanShortName("百度离线•BDeTTS•★👸清妍", "bdetts_qingyan111"))
        assertEquals("芷嫣", VoiceProfile.cleanShortName("百度离线•BDeTTS•★👸芷嫣", "bdetts_zhiyan"))
        assertEquals("云希", VoiceProfile.cleanShortName("微软语音•云希", "yunxi"))
    }

    private fun buildTestPoolVoices(): List<VoiceProfile> = listOf(
        VoiceProfile(
            id = "test_s", engineCode = "bytedance", engineName = "字节", speakerCode = "s",
            displayName = "顶级男声", speakerName = "字节•顶级男声",
            gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.S, naturalnessScore = 95.0
        ),
        VoiceProfile(
            id = "test_a", engineCode = "bytedance", engineName = "字节", speakerCode = "a",
            displayName = "优质男声", speakerName = "字节•优质男声",
            gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.A, naturalnessScore = 88.0
        ),
        VoiceProfile(
            id = "test_b", engineCode = "bytedance", engineName = "字节", speakerCode = "b",
            displayName = "常规男声", speakerName = "字节•常规男声",
            gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.B, naturalnessScore = 72.0
        ),
        VoiceProfile(
            id = "test_c", engineCode = "bytedance", engineName = "字节", speakerCode = "c",
            displayName = "兜底男声", speakerName = "字节•兜底男声",
            gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.C, naturalnessScore = 55.0
        )
    )

    @Test
    fun earlyExitingRoleHighTierVoiceRecycledForLateNonOverlappingRole() {
        val voices = buildTestPoolVoices()
        val cutoffs = TierCutoffs(sPercent = 25, aPercent = 50, bPercent = 75, cPercent = 90)
        val roles = listOf(
            RoleItem(name = "男主", dialogueCount = 300, totalCount = 600, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG, firstPos = 0L, lastPos = 300_000L),
            RoleItem(name = "前期男配", dialogueCount = 30, totalCount = 50, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG, firstPos = 1_000L, lastPos = 10_000L),
            RoleItem(name = "后期男配", dialogueCount = 15, totalCount = 25, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG, firstPos = 200_000L, lastPos = 220_000L)
        )
        val res = VoiceAssigner.assign(
            roles = roles,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(
                exclusiveHeroCount = 1,
                enableIntervalRecycle = true,
                recycleSafeGapChars = 50_000,
                bookTotalChars = 300_000L,
                tierCutoffs = cutoffs
            )
        )
        val byName = res.roles.associateBy { it.name }
        assertEquals("test_s", byName["男主"]?.speakerId)
        assertEquals("test_a", byName["前期男配"]?.speakerId)
        assertEquals("前期退出超过安全间隔后，后期角色应优先回收 A 级优质音色而非提前降级 B/C 级", "test_a", byName["后期男配"]?.speakerId)
    }

    @Test
    fun overlappingSameArcRolesNeverShareVoiceAndRespondToSliderGap() {
        val voices = buildTestPoolVoices()
        val cutoffs = TierCutoffs(sPercent = 25, aPercent = 50, bPercent = 75, cPercent = 90)
        val roles = listOf(
            RoleItem(name = "男主", dialogueCount = 300, totalCount = 600, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG, firstPos = 0L, lastPos = 300_000L),
            RoleItem(name = "同卷甲", dialogueCount = 30, totalCount = 50, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG, firstPos = 1_000L, lastPos = 10_000L),
            RoleItem(name = "同卷乙", dialogueCount = 15, totalCount = 25, gender = Gender.MALE, ageGroup = AgeGroup.YOUNG, firstPos = 20_000L, lastPos = 30_000L)
        )

        // 间隔仅 10,000 字 < 安全间隔 50,000 字：绝不可撞声
        val strictRes = VoiceAssigner.assign(
            roles = roles,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(
                exclusiveHeroCount = 1,
                enableIntervalRecycle = true,
                recycleSafeGapChars = 50_000,
                bookTotalChars = 300_000L,
                tierCutoffs = cutoffs
            )
        ).roles.associateBy { it.name }
        assertEquals("test_a", strictRes["同卷甲"]?.speakerId)
        assertEquals("test_b", strictRes["同卷乙"]?.speakerId)

        // 手动把滑块安全间隔缩小到 5,000 字（< 10,000）：触发回收复用 A 级音色
        val relaxedRes = VoiceAssigner.assign(
            roles = roles,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(
                exclusiveHeroCount = 1,
                enableIntervalRecycle = true,
                recycleSafeGapChars = 5_000,
                bookTotalChars = 300_000L,
                tierCutoffs = cutoffs
            )
        ).roles.associateBy { it.name }
        assertEquals("test_a", relaxedRes["同卷甲"]?.speakerId)
        assertEquals("test_a", relaxedRes["同卷乙"]?.speakerId)
    }

    @Test
    fun heroExclusiveVoicesNeverRecycledEvenWhenNonOverlapping() {
        val voices = loadCatalog()
        val earlyHeroes = (1..5).map { i ->
            RoleItem(
                name = "主角$i",
                dialogueCount = 500 - i,
                totalCount = 800 - i,
                gender = Gender.MALE,
                ageGroup = AgeGroup.YOUNG,
                firstPos = 0L,
                lastPos = 5_000L
            )
        }
        val lateSupports = (1..40).map { i ->
            RoleItem(
                name = "后期配角$i",
                dialogueCount = 60 - (i % 20),
                totalCount = 90 - i,
                gender = Gender.MALE,
                ageGroup = AgeGroup.YOUNG,
                firstPos = 250_000L,
                lastPos = 300_000L
            )
        }
        val res = VoiceAssigner.assign(
            roles = earlyHeroes + lateSupports,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(
                exclusiveHeroCount = 5,
                enableIntervalRecycle = true,
                recycleSafeGapChars = 50_000,
                bookTotalChars = 400_000L
            )
        )
        val byName = res.roles.associateBy { it.name }
        val heroIds = (1..5).mapNotNull { byName["主角$it"]?.speakerId }.toSet()
        assertEquals(5, heroIds.size)
        for (i in 1..40) {
            val sid = byName["后期配角$i"]?.speakerId
            assertFalse("前5主角独占音色 $sid 绝不可在后期被回收复用", sid in heroIds)
        }
    }

    @Test
    fun dynamicTierCutoffsAndTargetInsertIndexWorkAccurately() {
        val cutoffs = TierCutoffs(sPercent = 10, aPercent = 30, bPercent = 65, cPercent = 85)
        val bounds = VoiceTierResolver.computeBounds(total = 20, cutoffs = cutoffs)
        assertEquals(0, bounds.sStart)
        assertEquals(2, bounds.aStart)
        assertEquals(6, bounds.bStart)
        assertEquals(13, bounds.cStart)
        assertEquals(17, bounds.dStart)

        assertEquals(VoiceTier.S, VoiceTierResolver.resolveTierForIndex(1, 20, cutoffs))
        assertEquals(VoiceTier.A, VoiceTierResolver.resolveTierForIndex(2, 20, cutoffs))
        assertEquals(VoiceTier.C, VoiceTierResolver.resolveTierForIndex(13, 20, cutoffs))
        assertEquals(VoiceTier.D, VoiceTierResolver.resolveTierForIndex(18, 20, cutoffs))

        // 验证滑块防交叉规范化
        val pushed = cutoffs.withUpdatedS(40)
        assertTrue(pushed.sPercent == 40 && pushed.aPercent >= 45 && pushed.bPercent >= 50 && pushed.cPercent >= 55)

        // 验证点击目标等级插队后确实落入目标梯队
        val ids = (0 until 20).map { "v_$it" }.toMutableList()
        val insertIdx = VoiceTierResolver.targetInsertIndexForTier(VoiceTier.B, ids.size, cutoffs)
        ids.remove("v_19")
        ids.add(insertIdx, "v_19")
        val finalIdx = ids.indexOf("v_19")
        assertEquals(VoiceTier.B, VoiceTierResolver.resolveTierForIndex(finalIdx, ids.size, cutoffs))
    }
}
