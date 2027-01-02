package com.multitts.assigner.engine

import com.multitts.assigner.data.db.VoiceProfileEntity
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
import com.multitts.assigner.ui.components.VoicePickerHelper
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertEquals("小艺", VoiceProfile.cleanShortName("BDeTTS•💕◉⦿小艺", "xiaoyi"))
        assertEquals("清妍", VoiceProfile.cleanShortName("◉清妍⦿💕", "qingyan"))
    }

    @Test
    fun formatDisplayTitleAndSourceRespectSwitchesAndCustomNamePriority() {
        // 默认关闭符号：隐藏 💕◉⦿★👸
        assertEquals(
            "清妍",
            VoiceProfile.formatDisplayTitle("百度离线•BDeTTS•💕◉⦿清妍", "qingyan", customName = "", showSymbols = false)
        )
        // 开启符号：剥离引擎前缀但保留原名自带符号
        assertEquals(
            "💕◉⦿清妍",
            VoiceProfile.formatDisplayTitle("百度离线•BDeTTS•💕◉⦿清妍", "qingyan", customName = "", showSymbols = true)
        )
        // 手动改名原样优先显示，不受关闭符号开关过滤
        assertEquals(
            "💕女主专用",
            VoiceProfile.formatDisplayTitle("百度离线•BDeTTS•清妍", "qingyan", customName = "💕女主专用", showSymbols = false)
        )

        val withSource = com.multitts.assigner.data.model.VoiceDisplayOptions(
            showDecorativeSymbols = false,
            showVoiceSource = true
        )
        assertEquals(
            "BDeTTS · 清妍",
            VoiceProfile.formatSingleLineLabel("BDeTTS•💕◉⦿清妍", "qingyan", customName = "", engineName = "BDeTTS", options = withSource)
        )
        val withoutSource = com.multitts.assigner.data.model.VoiceDisplayOptions(
            showDecorativeSymbols = false,
            showVoiceSource = false
        )
        assertEquals(
            "清妍",
            VoiceProfile.formatSingleLineLabel("BDeTTS•💕◉⦿清妍", "qingyan", customName = "", engineName = "BDeTTS", options = withoutSource)
        )
    }

    @Test
    fun excludedAutoAssignPoolIsSkippedByAssignerAndBorrowsSameGenderPool() {
        val voices = listOf(
            VoiceProfile(
                id = "dialect_mature_f", engineCode = "bytedance", engineName = "字节", speakerCode = "df",
                displayName = "东北大姨", speakerName = "字节•东北大姨",
                gender = Gender.FEMALE, pool = VoicePool.MATURE_FEMALE, tier = VoiceTier.S, naturalnessScore = 99.0
            ),
            VoiceProfile(
                id = "normal_young_f", engineCode = "bytedance", engineName = "字节", speakerCode = "yf",
                displayName = "温柔青女", speakerName = "字节•温柔青女",
                gender = Gender.FEMALE, pool = VoicePool.YOUNG_FEMALE, tier = VoiceTier.B, naturalnessScore = 75.0
            )
        )
        val roles = listOf(
            RoleItem(name = "王姨", dialogueCount = 30, totalCount = 50, gender = Gender.FEMALE, ageGroup = AgeGroup.MATURE)
        )
        val res = VoiceAssigner.assign(
            roles = roles,
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(
                enabledEngines = setOf("bytedance"),
                excludedAutoAssignPools = setOf(VoicePool.MATURE_FEMALE)
            )
        )
        assertEquals("关闭自动配音的分类应被跳过并顺延同性别开启分类", "normal_young_f", res.roles.first().speakerId)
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

    @Test
    fun singleRoleReassignAvoidsCurrentVoiceAndPreservesOthersAndLockState() {
        val voices = listOf(
            VoiceProfile(
                id = "m_s1", engineCode = "bytedance", engineName = "字节", speakerCode = "s1",
                displayName = "男S1", speakerName = "字节•男S1",
                gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.S, naturalnessScore = 96.0
            ),
            VoiceProfile(
                id = "m_s2", engineCode = "bytedance", engineName = "字节", speakerCode = "s2",
                displayName = "男S2", speakerName = "字节•男S2",
                gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.S, naturalnessScore = 95.0
            ),
            VoiceProfile(
                id = "m_a1", engineCode = "bytedance", engineName = "字节", speakerCode = "a1",
                displayName = "男A1", speakerName = "字节•男A1",
                gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.A, naturalnessScore = 88.0
            )
        )
        val hero = RoleItem(
            id = 1L, name = "男主", dialogueCount = 300, totalCount = 500,
            gender = Gender.MALE, ageGroup = AgeGroup.YOUNG,
            speakerId = "m_s1", speakerName = "字节•男S1", isLocked = true
        )
        val buddy = RoleItem(
            id = 2L, name = "男二", dialogueCount = 180, totalCount = 260,
            gender = Gender.MALE, ageGroup = AgeGroup.YOUNG,
            speakerId = "m_s2", speakerName = "字节•男S2", isLocked = false
        )

        // 1. 已锁定角色允许单独重分，避开原音色 m_s1 与他人已占用的 m_s2，落入 m_a1 且保持 isLocked=true
        val resHero = VoiceAssigner.reassignSingleRole(
            targetRole = hero,
            allRoles = listOf(hero, buddy),
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(exclusiveHeroCount = 2)
        )
        assertTrue(resHero.changed)
        assertEquals("m_a1", resHero.role.speakerId)
        assertTrue("已锁定角色单独重分后应保持锁定状态", resHero.role.isLocked)

        // 2. 未锁定角色单独重分后保持未锁定状态，且避开原音色 m_s2 和男主占用 m_s1
        val resBuddy = VoiceAssigner.reassignSingleRole(
            targetRole = buddy,
            allRoles = listOf(hero, buddy),
            voices = voices,
            preferences = emptyMap(),
            options = AssignOptions(exclusiveHeroCount = 2)
        )
        assertTrue(resBuddy.changed)
        assertEquals("m_a1", resBuddy.role.speakerId)
        assertFalse("未锁定角色单独重分后应保持未锁定状态", resBuddy.role.isLocked)
    }

    @Test
    fun singleRoleReassignWorksBelowThresholdAndFallsBackWhenOnlyOneVoiceExists() {
        val singleVoice = listOf(
            VoiceProfile(
                id = "only_m", engineCode = "bytedance", engineName = "字节", speakerCode = "only",
                displayName = "唯一男声", speakerName = "字节•唯一男声",
                gender = Gender.MALE, pool = VoicePool.YOUNG_MALE, tier = VoiceTier.A, naturalnessScore = 85.0
            )
        )
        val lowFreqRole = RoleItem(
            id = 10L, name = "低频路人", dialogueCount = 1, totalCount = 1,
            gender = Gender.MALE, ageGroup = AgeGroup.YOUNG,
            speakerId = null, speakerName = null, isLocked = false
        )
        val assigned = VoiceAssigner.reassignSingleRole(
            targetRole = lowFreqRole,
            allRoles = listOf(lowFreqRole),
            voices = singleVoice,
            preferences = emptyMap(),
            options = AssignOptions(minSpeakThreshold = 5)
        )
        assertTrue(assigned.changed)
        assertEquals("only_m", assigned.role.speakerId)

        // 池中仅剩当前音色时优雅保持原音色
        val fallback = VoiceAssigner.reassignSingleRole(
            targetRole = assigned.role,
            allRoles = listOf(assigned.role),
            voices = singleVoice,
            preferences = emptyMap(),
            options = AssignOptions(minSpeakThreshold = 5)
        )
        assertFalse(fallback.changed)
        assertEquals("only_m", fallback.role.speakerId)
    }

    @Test
    fun voicePickerFiltersUnavailableAndSortsStrictlyByTierWithoutTruncation() {
        fun entity(
            id: String,
            name: String,
            pool: VoicePool,
            tier: VoiceTier,
            engine: String = "bytedance",
            pinned: Boolean = false,
            blacklisted: Boolean = false,
            pending: Boolean = false,
            missing: Boolean = false
        ) = VoiceProfileEntity(
            id = id,
            engineCode = engine,
            engineName = engine,
            speakerCode = id,
            displayName = name,
            speakerName = "$engine•$name",
            desc = "",
            sampleRate = 24000,
            gender = pool.gender.name,
            pool = pool.name,
            isNarrator = false,
            isDuplicateLowQuality = false,
            tier = tier.name,
            naturalnessScore = 70.0,
            isCustomImported = false,
            isEnabled = true,
            isPinned = pinned,
            isBlacklisted = blacklisted,
            isNarratorExcluded = false,
            customBoost = 0.0,
            customOrder = -1,
            isPendingReview = pending,
            discoveredAtMs = 0L,
            isMissingInMultiTts = missing
        )

        val voices = mutableListOf(
            entity("d_match", "匹配D", VoicePool.YOUNG_FEMALE, VoiceTier.D),
            entity("s_other_gender", "男S", VoicePool.YOUNG_MALE, VoiceTier.S),
            entity("s_same_gender_other_age", "少女S", VoicePool.GIRL_FEMALE, VoiceTier.S),
            entity("s_match_normal", "青女S", VoicePool.YOUNG_FEMALE, VoiceTier.S),
            entity("s_match_pinned", "置顶青女S", VoicePool.YOUNG_FEMALE, VoiceTier.S, pinned = true),
            entity("a_match", "青女A", VoicePool.YOUNG_FEMALE, VoiceTier.A),
            entity("b_match", "青女B", VoicePool.YOUNG_FEMALE, VoiceTier.B),
            entity("c_match", "青女C", VoicePool.YOUNG_FEMALE, VoiceTier.C),
            // 不可用音色（均应被过滤）
            entity("x_blacklisted", "黑名单S", VoicePool.YOUNG_FEMALE, VoiceTier.S, blacklisted = true),
            entity("x_pending", "待审S", VoicePool.YOUNG_FEMALE, VoiceTier.S, pending = true),
            entity("x_missing", "未导入S", VoicePool.YOUNG_FEMALE, VoiceTier.S, missing = true),
            entity("x_disabled_engine", "关引擎S", VoicePool.YOUNG_FEMALE, VoiceTier.S, engine = "disabled_eng")
        )
        // 追加 90 个 C 级音色，验证取消 80 条上限
        repeat(90) { idx ->
            voices.add(entity("extra_c_$idx", "扩展$idx", VoicePool.YOUNG_MALE, VoiceTier.C))
        }

        val sortedAll = VoicePickerHelper.filterAndSort(
            voices = voices,
            enabledEngines = setOf("bytedance"),
            preferredPool = VoicePool.YOUNG_FEMALE,
            preferredGender = Gender.FEMALE
        )

        // 不可用音色全部过滤，且超过 80 条不截断（8 + 90 = 98）
        assertEquals(98, sortedAll.size)
        assertTrue(sortedAll.none { it.id.startsWith("x_") })

        // 前 4 个全为 S 级：匹配池置顶 → 匹配池普通 → 同性别其他年龄 → 异性
        assertEquals(
            listOf("s_match_pinned", "s_match_normal", "s_same_gender_other_age", "s_other_gender"),
            sortedAll.take(4).map { it.id }
        )
        // 严格单调按 S → A → B → C → D 排序
        val tierOrdinals = sortedAll.map { VoiceTierResolver.resolveEntityTier(it).ordinal }
        assertEquals(tierOrdinals.sorted(), tierOrdinals)
        assertEquals("a_match", sortedAll[4].id)
        assertEquals("b_match", sortedAll[5].id)
        assertEquals("d_match", sortedAll.last().id)

        // 验证按池（性别+年龄段）与梯队联合筛选
        val youngFemaleOnly = VoicePickerHelper.filterAndSort(
            voices = voices,
            enabledEngines = setOf("bytedance"),
            selectedPool = VoicePool.YOUNG_FEMALE,
            preferredPool = VoicePool.YOUNG_FEMALE,
            preferredGender = Gender.FEMALE
        )
        assertEquals(
            listOf("s_match_pinned", "s_match_normal", "a_match", "b_match", "c_match", "d_match"),
            youngFemaleOnly.map { it.id }
        )
        val youngFemaleS = VoicePickerHelper.filterAndSort(
            voices = voices,
            enabledEngines = setOf("bytedance"),
            selectedPool = VoicePool.YOUNG_FEMALE,
            selectedTier = VoiceTier.S,
            preferredPool = VoicePool.YOUNG_FEMALE,
            preferredGender = Gender.FEMALE
        )
        assertEquals(listOf("s_match_pinned", "s_match_normal"), youngFemaleS.map { it.id })
    }
}
