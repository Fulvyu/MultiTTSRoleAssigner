package com.multitts.assigner.data.model

import kotlinx.serialization.Serializable

/**
 * 角色性别枚举。
 */
@Serializable
enum class Gender(val label: String) {
    MALE("男"),
    FEMALE("女"),
    UNKNOWN("未知")
}

/**
 * 角色年龄段枚举。
 */
@Serializable
enum class AgeGroup(val label: String) {
    YOUNG("青年"),
    MATURE("中年/大叔/姨"),
    ELDER("老年"),
    CHILD("少年/儿童")
}

/**
 * 8 大音色分池，对应男女四个年龄层。
 */
@Serializable
enum class VoicePool(val label: String, val gender: Gender, val ageGroup: AgeGroup) {
    YOUNG_MALE("青中年男", Gender.MALE, AgeGroup.YOUNG),
    MATURE_MALE("大叔男", Gender.MALE, AgeGroup.MATURE),
    ELDER_MALE("老年男", Gender.MALE, AgeGroup.ELDER),
    BOY_MALE("少年/男童", Gender.MALE, AgeGroup.CHILD),
    YOUNG_FEMALE("青中年女", Gender.FEMALE, AgeGroup.YOUNG),
    MATURE_FEMALE("中年女/姨", Gender.FEMALE, AgeGroup.MATURE),
    ELDER_FEMALE("老年女", Gender.FEMALE, AgeGroup.ELDER),
    GIRL_FEMALE("少女/女童", Gender.FEMALE, AgeGroup.CHILD);

    companion object {
        fun from(gender: Gender, ageGroup: AgeGroup): VoicePool? {
            return when (gender) {
                Gender.MALE -> when (ageGroup) {
                    AgeGroup.YOUNG -> YOUNG_MALE
                    AgeGroup.MATURE -> MATURE_MALE
                    AgeGroup.ELDER -> ELDER_MALE
                    AgeGroup.CHILD -> BOY_MALE
                }
                Gender.FEMALE -> when (ageGroup) {
                    AgeGroup.YOUNG -> YOUNG_FEMALE
                    AgeGroup.MATURE -> MATURE_FEMALE
                    AgeGroup.ELDER -> ELDER_FEMALE
                    AgeGroup.CHILD -> GIRL_FEMALE
                }
                Gender.UNKNOWN -> null
            }
        }
    }
}

/**
 * 8 大音色池分类的自定义覆盖（自定义分类显示名 + 是否参与自动配音）。
 */
@Serializable
data class VoicePoolCustomConfig(
    val customLabel: String = "",
    val autoAssignEnabled: Boolean = true
)

/**
 * 全应用统一的音色名称与分类显示配置。
 */
data class VoiceDisplayOptions(
    val showDecorativeSymbols: Boolean = false,
    val showVoiceSource: Boolean = false,
    val poolConfigs: Map<VoicePool, VoicePoolCustomConfig> = emptyMap()
) {
    /** 解析音色分类的当前显示名称（优先使用用户自定义名，否则回退默认名） */
    fun labelFor(pool: VoicePool): String {
        return poolConfigs[pool]?.customLabel?.trim()?.takeIf { it.isNotEmpty() } ?: pool.label
    }

    /** 该音色分类是否参与批量与实时听书自动配音 */
    fun isAutoAssignEnabled(pool: VoicePool): Boolean {
        return poolConfigs[pool]?.autoAssignEnabled ?: true
    }

    /** 当前已关闭自动配音的分类集合 */
    val excludedAutoAssignPools: Set<VoicePool>
        get() = poolConfigs.entries
            .filter { !it.value.autoAssignEnabled }
            .mapTo(LinkedHashSet()) { it.key }
}

/**
 * 拟人度梯队评级。
 */
@Serializable
enum class VoiceTier(val badge: String, val desc: String) {
    S("S", "顶级拟人"),
    A("A", "高拟真精选"),
    B("B", "常规24k"),
    C("C", "16k精选/特色"),
    D("D", "兜底/重复沉底")
}

/**
 * 角色顺延排序口径。
 */
@Serializable
enum class SortMetric(val label: String) {
    DIALOGUE_COUNT("对话发言次数"),
    TOTAL_COUNT("全文出现总次数")
}

/**
 * 角色自动配音时的音色来源范围（离线+在线 / 仅离线 / 仅在线）。
 */
@Serializable
enum class VoiceSourceScope(val label: String) {
    ALL("离线+在线"),
    OFFLINE_ONLY("仅离线"),
    ONLINE_ONLY("仅在线")
}

/**
 * 从 voice_catalog.json 反序列化的单个发音人定义。
 */
@Serializable
data class VoiceProfile(
    val id: String,
    val engineCode: String,
    val engineName: String,
    val speakerCode: String,
    val displayName: String,
    val speakerName: String,
    val desc: String = "",
    val sampleRate: Int = 24000,
    val gender: Gender,
    val pool: VoicePool,
    val isNarrator: Boolean = false,
    val isDuplicateLowQuality: Boolean = false,
    val tier: VoiceTier = VoiceTier.B,
    val naturalnessScore: Double = 70.0,
    val isCustomImported: Boolean = false,
    val isOnline: Boolean = false,
    val engineParam: String = "",
    val speed: Float = 1.0f,
    val pitch: Float = 1.0f,
    val volume: Float = 1.0f,
    val customName: String = ""
) {
    /** 纯净短人名（优先返回用户自定义名，否则去掉引擎前缀与装饰符号/表情，例如「百度离线•BDeTTS•★👸清妍」->「清妍」） */
    val shortName: String
        get() = customName.trim().takeIf { it.isNotEmpty() }
            ?: cleanShortName(displayName.ifBlank { speakerName }, speakerCode)

    companion object {
        private val DECORATIVE_SYMBOLS_REGEX = Regex(
            "[★☆✦✧✩✪✫✬✭✮✯✰❤♥♡♦♣♠•·※◉⦿●○◎◇◆□■△▲▽▼|｜/\\\\\\[\\]【】()（）<>《》♻️🌐🎙🔊🔇🔥❄⚡👑👸🤴👨👩👴👵🧓👦👧🏻🏼🏽🏾🏿\u200D\uFE0E\uFE0F\u20E3]"
        )

        /** 仅剥离语音名中的引擎前缀（如「百度离线•BDeTTS•💕清妍」->「💕清妍」），完整保留原名里的所有装饰符号与表情 */
        fun stripEnginePrefix(raw: String, fallback: String = ""): String {
            var s = raw.trim()
            if (s.contains('•')) {
                s = s.substringAfterLast('•').trim()
            }
            if (s.contains('·')) {
                val tail = s.substringAfterLast('·').trim()
                if (tail.length >= 2) s = tail
            }
            return s.ifBlank { fallback.ifBlank { raw.trim() } }
        }

        /** 清理语音名中的引擎前缀与所有装饰符号/表情（含 💕、◉、⦿、★、👸 等），仅保留简洁人名 */
        fun cleanShortName(raw: String, fallback: String = ""): String {
            val s = stripEnginePrefix(raw, fallback)
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                val charCount = Character.charCount(cp)
                val isDecorativeBlock = cp in 0x1F000..0x1FAFF ||
                    cp in 0x2600..0x27BF ||
                    cp in 0x2300..0x23FF ||
                    cp in 0x25A0..0x25FF ||
                    cp in 0x2980..0x29FF ||
                    cp in 0x2B00..0x2BFF ||
                    cp == 0xFE0E || cp == 0xFE0F || cp == 0x200D || cp == 0x20E3
                if (!isDecorativeBlock) {
                    sb.appendCodePoint(cp)
                }
                i += charCount
            }
            val cleaned = DECORATIVE_SYMBOLS_REGEX.replace(sb.toString(), "").trim()
            return cleaned.ifBlank { s.ifBlank { fallback.ifBlank { raw } } }
        }

        /**
         * 按全局设置格式化音色主标题：
         *   - 存在用户自定义名称时原样优先显示（不受隐藏符号开关过滤）；
         *   - 未改名时，开启 showSymbols 保留原名自带的全部装饰符号与表情，关闭则统一隐藏。
         */
        fun formatDisplayTitle(
            rawDisplayName: String,
            speakerCode: String = "",
            customName: String = "",
            showSymbols: Boolean = false
        ): String {
            val userNamed = customName.trim()
            if (userNamed.isNotEmpty()) return userNamed
            return if (showSymbols) {
                stripEnginePrefix(rawDisplayName, speakerCode)
            } else {
                cleanShortName(rawDisplayName, speakerCode)
            }
        }

        /**
         * 单行展示用音色标签（适用于角色卡片、听书记录、提示语等单行处）：
         * 开启「显示语音来源」且引擎名非空时拼为「来源 · 音色名」。
         */
        fun formatSingleLineLabel(
            rawDisplayName: String,
            speakerCode: String = "",
            customName: String = "",
            engineName: String = "",
            options: VoiceDisplayOptions = VoiceDisplayOptions()
        ): String {
            val title = formatDisplayTitle(
                rawDisplayName = rawDisplayName,
                speakerCode = speakerCode,
                customName = customName,
                showSymbols = options.showDecorativeSymbols
            )
            val src = engineName.trim()
            return if (options.showVoiceSource && src.isNotEmpty()) {
                "$src · $title"
            } else {
                title
            }
        }

        /**
         * 当仅持有历史存储的 `speakerName`（如「BDeTTS•💕清妍」）而音色库暂未找到实体时的格式化兜底。
         */
        fun formatFallbackSpeakerLabel(
            storedSpeakerName: String,
            speakerIdFallback: String = "",
            options: VoiceDisplayOptions = VoiceDisplayOptions()
        ): String {
            val raw = storedSpeakerName.trim()
            if (raw.isEmpty()) return speakerIdFallback
            val inferredEngine = if (raw.contains('•')) raw.substringBefore('•').trim() else ""
            return formatSingleLineLabel(
                rawDisplayName = raw,
                speakerCode = speakerIdFallback,
                customName = "",
                engineName = inferredEngine,
                options = options
            )
        }
    }
}

/**
 * 音色池 S/A/B/C/D 动态等级百分比切线配置（累计占池内可用音色的前 X%）。
 */
@Serializable
data class TierCutoffs(
    val sPercent: Int = 10,
    val aPercent: Int = 30,
    val bPercent: Int = 65,
    val cPercent: Int = 85
) {
    /** 规范化切线，严格保证 S < A < B < C 且每档至少预留 5% 区间。 */
    fun normalized(): TierCutoffs {
        val s = sPercent.coerceIn(5, 55)
        val a = aPercent.coerceIn(s + 5, 75)
        val b = bPercent.coerceIn(a + 5, 90)
        val c = cPercent.coerceIn(b + 5, 95)
        return TierCutoffs(sPercent = s, aPercent = a, bPercent = b, cPercent = c)
    }

    fun withUpdatedS(value: Int): TierCutoffs {
        val newS = value.coerceIn(5, 55)
        return copy(sPercent = newS).normalized()
    }

    fun withUpdatedA(value: Int): TierCutoffs {
        val newA = value.coerceIn(10, 75)
        val newS = minOf(sPercent, newA - 5).coerceIn(5, 55)
        val finalA = maxOf(newA, newS + 5).coerceIn(newS + 5, 75)
        return copy(sPercent = newS, aPercent = finalA).normalized()
    }

    fun withUpdatedB(value: Int): TierCutoffs {
        val newB = value.coerceIn(15, 90)
        val newA = minOf(aPercent, newB - 5).coerceIn(10, 75)
        val newS = minOf(sPercent, newA - 5).coerceIn(5, 55)
        val finalA = maxOf(newA, newS + 5).coerceIn(newS + 5, 75)
        val finalB = maxOf(newB, finalA + 5).coerceIn(finalA + 5, 90)
        return copy(sPercent = newS, aPercent = finalA, bPercent = finalB).normalized()
    }

    fun withUpdatedC(value: Int): TierCutoffs {
        val newC = value.coerceIn(20, 95)
        val newB = minOf(bPercent, newC - 5).coerceIn(15, 90)
        val newA = minOf(aPercent, newB - 5).coerceIn(10, 75)
        val newS = minOf(sPercent, newA - 5).coerceIn(5, 55)
        val finalA = maxOf(newA, newS + 5).coerceIn(newS + 5, 75)
        val finalB = maxOf(newB, finalA + 5).coerceIn(finalA + 5, 90)
        val finalC = maxOf(newC, finalB + 5).coerceIn(finalB + 5, 95)
        return TierCutoffs(sPercent = newS, aPercent = finalA, bPercent = finalB, cPercent = finalC)
    }
}

@Serializable
data class VoiceCatalogFile(
    val version: Int = 1,
    val totalCount: Int = 0,
    val voices: List<VoiceProfile> = emptyList()
)

/**
 * 用户对单个音色的自定义控制状态。
 */
data class VoicePreference(
    val voiceId: String,
    val isEnabled: Boolean = true,
    val isPinned: Boolean = false,
    val isBlacklisted: Boolean = false,
    val isNarratorExcluded: Boolean = false,
    val customBoost: Double = 0.0,
    val customOrder: Int = -1,
    val isPendingReview: Boolean = false,
    val isMissingInMultiTts: Boolean = false
)

/**
 * 外观主题模式枚举。
 */
@Serializable
enum class ThemeMode(val label: String) {
    LIGHT("晴朗浅色"),
    DARK("深色夜间"),
    SYSTEM("跟随系统")
}

/**
 * 书库首页视图模式枚举。
 */
@Serializable
enum class BookshelfLayoutMode(val label: String) {
    LIST("列表视图"),
    GRID("宫格视图")
}

/**
 * 带有效得分和用户状态的音色视图对象。
 */
data class RankedVoice(
    val profile: VoiceProfile,
    val pref: VoicePreference,
    val effectiveScore: Double
)

/**
 * NER 与对话扫描出的候选人物统计信息。
 */
data class RoleCandidate(
    val name: String,
    val aliases: List<String> = emptyList(),
    val dialogueCount: Int = 0,
    val totalCount: Int = 0,
    val gender: Gender = Gender.UNKNOWN,
    val ageGroup: AgeGroup = AgeGroup.YOUNG,
    val confidence: Double = 0.0,
    val sampleContexts: List<String> = emptyList(),
    val firstPos: Long = -1L,
    val lastPos: Long = -1L
)

/**
 * 分配引擎输入与界面展示用的角色记录。
 */
data class RoleItem(
    val id: Long = 0,
    val bookId: Long = 0,
    val name: String,
    val aliases: List<String> = emptyList(),
    val dialogueCount: Int = 0,
    val totalCount: Int = 0,
    val gender: Gender = Gender.UNKNOWN,
    val ageGroup: AgeGroup = AgeGroup.YOUNG,
    val sampleContexts: List<String> = emptyList(),
    val speakerId: String? = null,
    val speakerName: String? = null,
    val isLocked: Boolean = false,
    val isHidden: Boolean = false,
    val isDynamic: Boolean = false,
    val firstPos: Long = -1L,
    val lastPos: Long = -1L
) {
    /** 生成兼容 MultiTTS 的正则匹配串，单名直接返回，含别名返回 `(主名|别名1|别名2)` */
    fun buildRegex(): String {
        val cleanAliases = aliases
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != name }
            .distinct()
        return if (cleanAliases.isEmpty()) {
            name
        } else {
            val all = listOf(name) + cleanAliases
            "(${all.joinToString("|")})"
        }
    }
}

/**
 * 自动分配引擎的可调策略参数。
 */
data class AssignOptions(
    val sortMetric: SortMetric = SortMetric.DIALOGUE_COUNT,
    val minSpeakThreshold: Int = 2,
    val exclusiveHeroCount: Int = 15,
    val includeGenericRoles: Boolean = true,
    val excludeAllNarrators: Boolean = true,
    val enabledEngines: Set<String> = setOf("microsoft", "bytedance", "bdetts", "sougou"),
    val enableIntervalRecycle: Boolean = true,
    val recycleSafeGapChars: Int = 100_000,
    val bookTotalChars: Long = 0L,
    val tierCutoffs: TierCutoffs = TierCutoffs(),
    val voiceSourceScope: VoiceSourceScope = VoiceSourceScope.ALL,
    val excludedAutoAssignPools: Set<VoicePool> = emptySet()
)

/**
 * 小说深度学习 NER 扫描范围模式。
 */
@Serializable
enum class ScanMode(val label: String, val desc: String) {
    DIALOGUE_WINDOW("智能对话窗口（推荐）", "扫全书所有引号对话前后叙述句，覆盖发言人且速度较快"),
    FULL_TEXT("全书逐段深度扫描", "每一自然段均跑 12 层 BERT，不错过任何未发言配角（耗时较长）"),
    FAST_SAMPLE("快速抽样（前15万字）", "快速试配百万字长篇的前期主角阵容")
}

/**
 * 扫描进度回调模型。
 */
data class ScanProgress(
    val stage: String,
    val progress: Float,
    val detail: String = "",
    val discoveredRoles: Int = 0,
    val canStopEarly: Boolean = false
)

/**
 * 与 Legado 阅读软件的连接通道模式。
 */
@Serializable
enum class LegadoConnectionMode(val label: String) {
    PROVIDER("免配置直连（推荐）"),
    HTTP("HTTP Web服务")
}

/**
 * 从 Legado 阅读书架读取到的书籍摘要信息。
 */
data class LegadoBookInfo(
    val bookUrl: String,
    val name: String,
    val author: String = "",
    val origin: String = "",
    val originName: String = "",
    val totalChapterNum: Int = 0,
    val durChapterIndex: Int = 0,
    val durChapterTitle: String = "",
    val durChapterTime: Long = 0L,
    val latestChapterTitle: String = "",
    val type: Int = 0,
    val coverUrl: String = "",
    val customCoverUrl: String = ""
) {
    /** 本地导入书籍在 Legado 中的 origin 固定为 loc_book（或以 ::loc_book 标识） */
    val isLocal: Boolean
        get() = origin == "loc_book" || origin.startsWith("loc_book")

    /** 解析优先显示的封面地址（优先自定义封面，其次书源封面） */
    fun resolvedCoverUrl(): String = customCoverUrl.trim().ifBlank { coverUrl.trim() }
}

/**
 * 从 Legado 目录接口获取的单章元数据。
 */
data class LegadoChapterInfo(
    val index: Int,
    val title: String,
    val url: String = "",
    val isVolume: Boolean = false
)

/**
 * 从阅读书架提取正文时的章节范围预设。
 */
enum class LegadoRangeMode(val label: String, val desc: String) {
    INCREMENTAL("增量追更", "仅拉取上次已扫之后的最新章节并保留老角色音色"),
    AROUND_CURRENT("围绕当前进度（推荐）", "前20章 ~ 后50章，开听即用且不易触发书源限流"),
    READ_SO_FAR("已读进度全部", "第1章 ~ 当前阅读章节，完整覆盖至今人物"),
    CUSTOM("自定义起止章", "手动输入起始与结束章节号"),
    FULL_BOOK("全书所有章节", "适合本地书或已全本缓存的网文")
}

/**
 * 阅读联动页面状态。
 */
data class LegadoBridgeState(
    val isLoading: Boolean = false,
    val connectedLabel: String? = null,
    val errorMessage: String? = null,
    val books: List<LegadoBookInfo> = emptyList()
)
