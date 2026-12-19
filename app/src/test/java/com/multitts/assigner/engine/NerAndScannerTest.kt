package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.ScanMode
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NerAndScannerTest {

    private fun resolveAsset(relPath: String): File {
        val candidates = listOf(
            File("src/main/assets/$relPath"),
            File("app/src/main/assets/$relPath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("未找到测试资产文件: $relPath")
    }

    private fun loadAuxModel(): NerModelData {
        return resolveAsset("ner_model.json").inputStream().use { NerModelData.load(it) }
    }

    @Test
    fun realOnnxBertNerHandlesDifficultNovelSentencesAndPreventsSwallowing() {
        val aux = loadAuxModel()
        val modelFile = resolveAsset("ner/model.int8.onnx")
        val vocabFile = resolveAsset("ner/vocab.txt")
        val cfgFile = resolveAsset("ner/config.json")
        val bigramsFile = resolveAsset("ner/common_bigrams.txt")

        val bertNer = OnnxBertNer(
            modelFilePath = modelFile.absolutePath,
            vocabStream = vocabFile.inputStream(),
            configStream = cfgFile.inputStream(),
            auxModel = aux,
            numThreads = 2,
            commonBigramsStream = bigramsFile.inputStream()
        )

        bertNer.use { ner ->
            val scanner = DialogueScanner(aux, ner)
            val paragraphs = listOf(
                "杨间冷哼一声：“你算什么东西？”",
                "杨间正要开口：“别动。”",
                "杨间扫了一眼四周，说道：“没人。”",
                "杨间压低声音：“小心后面。”",
                "杨间眼神冰冷：“滚出去。”",
                "“别过来！”杨间后退两步，死死盯着走廊尽头。",
                "王小明推了推眼镜，淡淡开口：“这个方案可行。”",
                "王小明说道：“大家先准备一下。”",
                "杨雪站在门口，说道：“我先走了。”",
                "李追远皱了皱眉，对赵文说道：“这里水太深，别下去。”",
                "“我倒要看看。”李追远冷笑道。",
                "李追远走了进来，问道：“事情办妥了吗？”",
                "秦叔摸了摸胡须，沉声道：“先听山大爷的安排。”",
                "山大爷拄着拐杖，白发苍苍地叹道：“老了。”",
                "“前面有人！”欧阳雪惊呼道，她柳眉微蹙。",
                "众人议论纷纷：“怎么回事？”",
                "有人急忙问道：“谁在说话？”",
                "突然冷笑道：“你太天真了。”"
            )

            val roles = scanner.scanParagraphs(paragraphs, ScanMode.DIALOGUE_WINDOW)
            val byName = roles.associateBy { it.name }
            println("ONNX v3识别结果: " + roles.joinToString { "${it.name}(发言=${it.dialogueCount},总=${it.totalCount},${it.gender})" })

            // 核心痛点验证：绝对不可出现 杨间正 / 杨间扫 / 杨间压 / 杨间冷
            assertFalse("不应误切为杨间冷", byName.containsKey("杨间冷"))
            assertFalse("不应误切为杨间正", byName.containsKey("杨间正"))
            assertFalse("不应误切为杨间扫", byName.containsKey("杨间扫"))
            assertFalse("不应误切为杨间压", byName.containsKey("杨间压"))
            assertEquals("杨间 6 句发言应全数聚合", 6, byName["杨间"]?.dialogueCount)

            // 验证三字真名绝不被双字词库误切（如“王小明说道”“李追远走了”）
            assertFalse("真三字名王小明不应被误切", byName.containsKey("王小"))
            assertFalse("真三字名李追远不应被误切", byName.containsKey("李追"))
            assertEquals(2, byName["王小明"]?.dialogueCount)
            assertEquals(3, byName["李追远"]?.dialogueCount)
            assertEquals(1, byName["杨雪"]?.dialogueCount)
            assertEquals(1, byName["秦叔"]?.dialogueCount)
            assertEquals(1, byName["山大爷"]?.dialogueCount)
            assertEquals(1, byName["欧阳雪"]?.dialogueCount)

            assertFalse("听话人赵文不应计为说话人", byName.containsKey("赵文"))
            assertFalse("停用词众人不应识别为角色", byName.containsKey("众人"))
            assertFalse("停用词有人不应识别为角色", byName.containsKey("有人"))
            assertFalse("停用词突然不应识别为角色", byName.containsKey("突然"))

            assertEquals(Gender.FEMALE, byName["杨雪"]?.gender)
            assertEquals(Gender.FEMALE, byName["欧阳雪"]?.gender)
            assertEquals(Gender.MALE, byName["秦叔"]?.gender)
            assertEquals(AgeGroup.MATURE, byName["秦叔"]?.ageGroup)
            assertEquals(Gender.MALE, byName["山大爷"]?.gender)
            assertEquals(AgeGroup.ELDER, byName["山大爷"]?.ageGroup)

            // 验证 v4.0 人物出场区间追踪（杨间首段登场、欧阳雪靠后登场）
            val yj = byName["杨间"]!!
            val oyx = byName["欧阳雪"]!!
            assertTrue("杨间应有有效出场区间", yj.firstPos >= 0L && yj.lastPos >= yj.firstPos)
            assertTrue("欧阳雪应晚于杨间首次出场", oyx.firstPos > yj.firstPos)
        }
    }

    @Test
    fun globalNameCleanerMergesArbitraryMultiBranchTwoCharSwallowsWhileProtectingTitles() {
        val aux = loadAuxModel()
        val map = linkedMapOf(
            "杨间" to GlobalNameCleaner.CleanableStats("杨间", 120, 500, mutableListOf("杨间说道"), firstPos = 100L, lastPos = 1200L),
            "杨间正" to GlobalNameCleaner.CleanableStats("杨间正", 3, 38, mutableListOf("杨间正要开口"), firstPos = 50L, lastPos = 2400L),
            "杨间扫" to GlobalNameCleaner.CleanableStats("杨间扫", 23, 32, mutableListOf("杨间扫了一眼"), firstPos = 300L, lastPos = 1500L),
            "杨间压" to GlobalNameCleaner.CleanableStats("杨间压", 10, 27, mutableListOf("杨间压低声音"), firstPos = 500L, lastPos = 9000L),
            "杨间爸" to GlobalNameCleaner.CleanableStats("杨间爸", 4, 8, mutableListOf("杨间爸问道")),
            "欧阳" to GlobalNameCleaner.CleanableStats("欧阳", 15, 40, mutableListOf("欧阳笑道")),
            "欧阳雪" to GlobalNameCleaner.CleanableStats("欧阳雪", 2, 5, mutableListOf("欧阳雪说道"))
        )
        GlobalNameCleaner.clean(map, aux)

        assertFalse(map.containsKey("杨间正"))
        assertFalse(map.containsKey("杨间扫"))
        assertFalse(map.containsKey("杨间压"))
        assertEquals(120 + 3 + 23 + 10, map["杨间"]?.dialogueCount)
        assertEquals(500 + 38 + 32 + 27, map["杨间"]?.totalCount)
        assertEquals(50L, map["杨间"]?.firstPos)
        assertEquals(9000L, map["杨间"]?.lastPos)

        // 称谓白名单与复姓保护必须完好无损
        assertTrue("亲属称谓 杨间爸 应受保护不被合并", map.containsKey("杨间爸"))
        assertTrue("复姓姓名 欧阳雪 应受保护不被合并", map.containsKey("欧阳雪"))
    }

    @Test
    fun profileInfererUsesStrippedSurnameGradientFromRegexFile() {
        val aux = loadAuxModel()
        val inferer = ProfileInferer(aux)

        assertTrue(aux.maleRegexChars.size > 500)
        assertTrue(aux.femaleRegexChars.size > 300)

        assertEquals(Gender.FEMALE, inferer.infer("杨雪", emptyList()).gender)
        assertEquals(Gender.FEMALE, inferer.infer("张婷", emptyList()).gender)
        assertEquals(Gender.MALE, inferer.infer("林锴", emptyList()).gender)
        assertEquals(Gender.MALE, inferer.infer("陈策", emptyList()).gender)
    }

    @Test
    fun globalNameCleanerStripsTrailingSpeechVerbsLikeYangJianDao() {
        val aux = loadAuxModel()

        // 单条实时剥离验证
        val compounds = aux.compoundSurnames.toSet()
        assertEquals("杨间", GlobalNameCleaner.stripTrailingSpeechVerb("杨间道", "：“走吧。”", compounds))
        assertEquals("杨间", GlobalNameCleaner.stripTrailingSpeechVerb("杨间说", "：“别动。”", compounds))
        assertEquals("杨间", GlobalNameCleaner.stripTrailingSpeechVerb("杨间笑", "道", compounds))
        assertEquals("李追远", GlobalNameCleaner.stripTrailingSpeechVerb("李追远问", "：“怎么了？”", compounds))
        // 合法称谓与两字称呼不应被误切
        assertEquals("老道", GlobalNameCleaner.stripTrailingSpeechVerb("老道", "：", compounds))
        assertEquals("张道长", GlobalNameCleaner.stripTrailingSpeechVerb("张道长", "：", compounds))
        assertEquals("王道士", GlobalNameCleaner.stripTrailingSpeechVerb("王道士", "：", compounds))

        // Pass 0 全局清洗：即使独立前缀尚未入表，也能剥离并重命名；已入表则合并统计
        val map = linkedMapOf(
            "杨间" to GlobalNameCleaner.CleanableStats("杨间", 20, 50, mutableListOf("杨间说道")),
            "杨间道" to GlobalNameCleaner.CleanableStats("杨间道", 5, 8, mutableListOf("杨间道：“走吧。”")),
            "陈默问" to GlobalNameCleaner.CleanableStats("陈默问", 3, 4, mutableListOf("陈默问：“真的吗？”"))
        )
        GlobalNameCleaner.clean(map, aux)

        assertFalse("杨间道应被剥离并合并入杨间", map.containsKey("杨间道"))
        assertEquals(25, map["杨间"]?.dialogueCount)
        assertEquals(58, map["杨间"]?.totalCount)
        assertFalse("陈默问应被重命名为陈默", map.containsKey("陈默问"))
        assertTrue("陈默应保留在角色表中", map.containsKey("陈默"))
        assertEquals(3, map["陈默"]?.dialogueCount)
    }

    @Test
    fun localLlmNameVerificationReplyParserHandlesAllFormats() {
        assertEquals("KEEP", LocalLlamaServerBackend.parseNameVerificationReply("KEEP", "杨间"))
        assertEquals("DROP", LocalLlamaServerBackend.parseNameVerificationReply("DROP", "众人道"))
        assertEquals("FIX:杨间", LocalLlamaServerBackend.parseNameVerificationReply("FIX:杨间", "杨间道"))
        assertEquals("FIX:杨间", LocalLlamaServerBackend.parseNameVerificationReply("FIX：杨间", "杨间道"))
        assertEquals("KEEP", LocalLlamaServerBackend.parseNameVerificationReply("FIX:杨间", "杨间"))
        assertEquals("DROP", LocalLlamaServerBackend.parseNameVerificationReply("不是人名，建议删除", "冷笑道"))
    }

    @Test
    fun titleAliasResolverMergesZhangDaoZhangIntoZhangDaoLiuSafely() {
        val aux = loadAuxModel()

        // 1. 常规同姓唯一归并：张道长 -> 张道流，王道士 -> 王也，老李 -> 李追远
        val map = linkedMapOf(
            "张道流" to GlobalNameCleaner.CleanableStats("张道流", 18, 40, mutableListOf("张道流拂尘一摆：“无妨。”")),
            "张道长" to GlobalNameCleaner.CleanableStats("张道长", 7, 15, mutableListOf("张道长笑道：“贫道先走一步。”")),
            "王也" to GlobalNameCleaner.CleanableStats("王也", 12, 30, mutableListOf("王也打了个哈欠：“随缘吧。”")),
            "王道士" to GlobalNameCleaner.CleanableStats("王道士", 4, 9, mutableListOf("王道士摆手道：“别问我。”")),
            "张丽" to GlobalNameCleaner.CleanableStats("张丽", 9, 20, mutableListOf("张丽抿嘴笑道：“她先回去了。”"))
        )
        GlobalNameCleaner.clean(map, aux)

        assertFalse("张道长应自动并入张道流", map.containsKey("张道长"))
        assertEquals(25, map["张道流"]?.dialogueCount)
        assertTrue("张道流别名应包含张道长", map["张道流"]?.aliases?.contains("张道长") == true)
        assertFalse("王道士应自动并入王也", map.containsKey("王道士"))
        assertEquals(16, map["王也"]?.dialogueCount)
        assertTrue("王也别名应包含王道士", map["王也"]?.aliases?.contains("王道士") == true)
        assertTrue("女角色张丽应完整保留不被误合并", map.containsKey("张丽"))

        // 2. 同姓多人 + 同位语强证据：同时有张道流和张伟，但文中出现「张道流道长」-> 精准并入张道流
        val multiWithEvidence = TitleAliasResolver.resolveAliases(
            roles = listOf(
                TitleAliasResolver.RoleSnapshot("张道长", Gender.MALE, AgeGroup.MATURE, 6, 12, listOf("张道长点点头")),
                TitleAliasResolver.RoleSnapshot("张道流", Gender.MALE, AgeGroup.MATURE, 15, 30, listOf("众人纷纷向张道流道长行礼")),
                TitleAliasResolver.RoleSnapshot("张伟", Gender.MALE, AgeGroup.YOUNG, 10, 20, listOf("张伟推开门"))
            ),
            auxModel = aux
        )
        assertEquals("张道流", multiWithEvidence.autoMerges["张道长"])

        // 3. 同句互动一票否决：「张道长对张伟说」绝不合并
        val mutualVeto = TitleAliasResolver.resolveAliases(
            roles = listOf(
                TitleAliasResolver.RoleSnapshot("张道长", Gender.MALE, AgeGroup.MATURE, 5, 10, listOf("张道长对张伟说道：“小心。”")),
                TitleAliasResolver.RoleSnapshot("张伟", Gender.MALE, AgeGroup.YOUNG, 8, 15, listOf("张伟点头"))
            ),
            auxModel = aux
        )
        assertFalse("存在同句互动时绝不可合并", mutualVeto.autoMerges.containsKey("张道长"))

        // 4. 同姓多人且无区分证据：规则层不盲猜，输出给端侧小模型裁决
        val ambiguous = TitleAliasResolver.resolveAliases(
            roles = listOf(
                TitleAliasResolver.RoleSnapshot("张道长", Gender.MALE, AgeGroup.MATURE, 5, 10, listOf("张道长叹了口气")),
                TitleAliasResolver.RoleSnapshot("张道流", Gender.MALE, AgeGroup.MATURE, 10, 20, listOf("张道流走了进来")),
                TitleAliasResolver.RoleSnapshot("张伟", Gender.MALE, AgeGroup.YOUNG, 10, 20, listOf("张伟坐了下来"))
            ),
            auxModel = aux
        )
        assertFalse(ambiguous.autoMerges.containsKey("张道长"))
        assertTrue(ambiguous.ambiguousCandidates["张道长"]?.containsAll(listOf("张道流", "张伟")) == true)

        // 5. 小模型称谓裁决回复解析
        val cands = listOf("张道流", "张伟")
        assertEquals("张道流", LocalLlamaServerBackend.parseTitleAliasMatchReply("张道流", cands))
        assertEquals("张道流", LocalLlamaServerBackend.parseTitleAliasMatchReply("1", cands))
        assertEquals("NONE", LocalLlamaServerBackend.parseTitleAliasMatchReply("NONE", cands))
    }
}
