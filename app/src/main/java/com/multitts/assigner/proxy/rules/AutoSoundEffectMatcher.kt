package com.multitts.assigner.proxy.rules

import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

/** 单条音效在混音时的播放模式 */
@Serializable
enum class SoundEffectPlayStyle(val label: String) {
    TRANSIENT("短促插播"),
    AMBIENT("背景叠音")
}

/** 全局音效混音模式 */
@Serializable
enum class SoundEffectMixMode(val label: String) {
    SMART_HYBRID("智能双模（推荐）"),
    SERIAL_INSERT("仅串行插播"),
    OVERLAY_BACKGROUND("仅背景叠音")
}

/** 单条音效的用户自定义覆盖（开关 / 自定义触发词 / 播放模式覆盖） */
@Serializable
data class SoundEffectOverride(
    val speakerId: String,
    val enabled: Boolean = true,
    val customKeywords: List<String> = emptyList(),
    val playStyleOverride: SoundEffectPlayStyle? = null
)

/** 自主索引中的单条音效触发规则 */
data class IndexedSoundEffect(
    val asset: AudioEffectAssetEntry,
    val category: String,
    val keywords: List<String>,
    val playStyle: SoundEffectPlayStyle,
    val enabled: Boolean = true
)

/** 自主匹配命中的音效结果 */
data class AutoMatchedSoundEffect(
    val asset: AudioEffectAssetEntry,
    val matchedKeyword: String,
    val playStyle: SoundEffectPlayStyle
)

/**
 * 音效包零规则开箱自主触发引擎：
 *   1. 从任意已导入的音效包（MultiTTS Audios 或普通 MP3/WAV/OGG 文件夹）自动提取名称与分类；
 *   2. 结合中文有声剧动作/环境/拟声词同义扩展库建触发索引，并自动区分「短促瞬态插播」与「持续环境背景叠音」；
 *   3. 运行时执行旁白隔离防误触、6 字窗口否定/静止语境过滤、同音效段落冷却与用户单条微调覆盖。
 */
class AutoSoundEffectMatcher(
    initialAssets: List<AudioEffectAssetEntry> = emptyList(),
    initialOverrides: Map<String, SoundEffectOverride> = emptyMap()
) {
    private class Snapshot(
        val items: List<IndexedSoundEffect>,
        val keywordLookup: Map<String, List<IndexedSoundEffect>>,
        val sortedKeywords: List<String>
    )

    @Volatile
    private var snapshot: Snapshot = buildSnapshot(initialAssets, initialOverrides)

    // 按 bookKey + speakerId 记录最近触发的段落序号，用于冷却防刷屏
    private val lastTriggeredParagraphByBook = ConcurrentHashMap<String, MutableMap<String, Long>>()
    private val paragraphSeqByBook = ConcurrentHashMap<String, Long>()

    @Synchronized
    fun rebuild(
        assets: List<AudioEffectAssetEntry>,
        overrides: Map<String, SoundEffectOverride>
    ) {
        snapshot = buildSnapshot(assets, overrides)
    }

    fun getIndexedItems(): List<IndexedSoundEffect> = snapshot.items

    fun clearCooldownState() {
        lastTriggeredParagraphByBook.clear()
        paragraphSeqByBook.clear()
    }

    /** 为整段推进一次段落计数（应在每段开始判定时调用一次） */
    fun advanceParagraph(bookKey: String): Long {
        val next = (paragraphSeqByBook[bookKey] ?: 0L) + 1L
        paragraphSeqByBook[bookKey] = next
        return next
    }

    /**
     * 对单个已切分的语音片段自主判断是否触发音效（不依赖任何外部正则包）：
     *   - segmentType 默认仅放行 NARRATION / SYSTEM（当 soundEffectOnlyInNarration=true）；
     *   - 过滤否定词与静止语境（如“没有打雷”“听不见脚步声”）；
     *   - 应用同音效冷却间隔与段落上限控制。
     */
    fun matchSegment(
        bookKey: String,
        paragraphIndex: Long,
        segmentType: SegmentType,
        text: String,
        settings: ProxySettings,
        alreadyMatchedIdsInParagraph: Set<String> = emptySet(),
        respectCooldown: Boolean = true
    ): List<AutoMatchedSoundEffect> {
        if (!settings.enableSoundEffects || text.isBlank()) return emptyList()
        if (settings.soundEffectOnlyInNarration &&
            segmentType != SegmentType.NARRATION &&
            segmentType != SegmentType.SYSTEM
        ) {
            return emptyList()
        }

        val snap = snapshot
        if (snap.sortedKeywords.isEmpty()) return emptyList()

        val hits = ArrayList<AutoMatchedSoundEffect>()
        val usedIds = HashSet<String>(alreadyMatchedIdsInParagraph)
        val cooldownMap = lastTriggeredParagraphByBook.getOrPut(bookKey) { HashMap() }

        for (kw in snap.sortedKeywords) {
            var searchFrom = 0
            while (searchFrom < text.length) {
                val pos = text.indexOf(kw, startIndex = searchFrom)
                if (pos < 0) break
                searchFrom = pos + kw.length

                // 检查命中位置前 6 个字符是否包含否定或静止语境
                val prefixWindow = text.substring((pos - 6).coerceAtLeast(0), pos)
                if (NEGATION_REGEX.containsMatchIn(prefixWindow)) continue

                val candidates = snap.keywordLookup[kw] ?: continue
                val chosen = candidates.firstOrNull { item ->
                    item.enabled && item.asset.speakerId !in usedIds && (!respectCooldown || isOutOfCooldown(
                        lastPara = cooldownMap[item.asset.speakerId],
                        currentPara = paragraphIndex,
                        cooldownGap = settings.soundEffectCooldownParagraphs
                    ))
                } ?: continue

                usedIds.add(chosen.asset.speakerId)
                if (respectCooldown) {
                    cooldownMap[chosen.asset.speakerId] = paragraphIndex
                }
                hits.add(
                    AutoMatchedSoundEffect(
                        asset = chosen.asset,
                        matchedKeyword = kw,
                        playStyle = resolveEffectivePlayStyle(chosen.playStyle, settings.soundEffectMixMode)
                    )
                )
                val limit = settings.maxSoundEffectsPerParagraph
                if (limit > 0 && hits.size + alreadyMatchedIdsInParagraph.size >= limit) {
                    return hits
                }
            }
        }
        return hits
    }

    private fun isOutOfCooldown(lastPara: Long?, currentPara: Long, cooldownGap: Int): Boolean {
        if (cooldownGap <= 0 || lastPara == null) return true
        return (currentPara - lastPara) > cooldownGap
    }

    companion object {
        private val NEGATION_REGEX = Regex("""(没有|并未|未曾|不再|停下|停止|消失|安静|寂静|无声|鸦雀无声|听不见|听不到|没听见|别|勿|不要|莫)""")
        private val DECORATION_CLEANER = Regex("""[^\u4E00-\u9FFFa-zA-Z0-9·\s]""")

        // 环境持续音关键词：出现任一词自动归类为 AMBIENT（叠加到旁白下方），其余短动作归为 TRANSIENT（插播）
        private val AMBIENT_HINTS = listOf(
            "雷", "雨", "风", "雪", "风暴", "暴雨", "狂风", "火", "燃烧", "海", "浪", "流水", "溪流",
            "瀑布", "河", "脚步", "走路", "奔跑", "跑", "人群", "喧闹", "嘈杂", "集市", "街道",
            "蝉", "虫", "蛙", "鸟", "风铃", "钟声", "心跳", "呼吸", "喘息", "哭泣", "掌声",
            "鼓掌", "车流", "引擎", "马蹄", "背景", "氛围", "环境", "音乐", "警笛"
        )

        // 中文有声剧高频场景同义词族：提升零规则开箱召回率
        private val SCENE_SYNONYM_FAMILIES: List<Pair<List<String>, List<String>>> = listOf(
            listOf("打雷", "雷声", "惊雷", "雷鸣") to listOf("打雷", "雷声", "轰隆", "惊雷", "雷鸣", "雷电交加", "霹雳"),
            listOf("闪电", "雷电") to listOf("闪电", "劈下", "电闪"),
            listOf("下雨", "雨声", "暴雨", "大雨", "小雨") to listOf("下雨", "雨声", "暴雨", "瓢泼大雨", "雨点", "淅淅沥沥", "大雨滂沱"),
            listOf("刮风", "风声", "狂风", "寒风") to listOf("刮风", "风声", "狂风", "呼啸", "阵风", "劲风", "阴风"),
            listOf("开门", "推门", "拉门", "木门", "铁门") to listOf("推开门", "推开木门", "推开房门", "推开大门", "打开门", "门开了", "吱呀", "推门而入"),
            listOf("关门", "摔门", "闭门") to listOf("关上门", "甩上门", "摔门", "重重关上"),
            listOf("敲门", "叩门", "拍门") to listOf("敲门", "叩门", "敲了敲门", "拍打着门", "咚咚咚"),
            listOf("脚步", "走路", "走来", "皮鞋", "高跟鞋") to listOf("脚步声", "踩在", "踏步", "踏踏", "急促的脚步", "走近"),
            listOf("奔跑", "跑步", "疾跑", "逃跑") to listOf("奔跑", "狂奔", "撒腿就跑", "飞奔"),
            listOf("拔剑", "拔刀", "出鞘", "剑鸣") to listOf("拔剑", "拔出长剑", "长剑出鞘", "抽刀", "剑鸣", "铿锵"),
            listOf("刀剑", "劈砍", "打斗", "交锋", "兵器") to listOf("交锋", "劈砍", "刀光剑影", "兵器相撞", "挥剑", "斩下"),
            listOf("拳脚", "巴掌", "耳光", "扇脸") to listOf("一巴掌", "甩了一耳光", "啪的一声", "挥拳", "重重打在"),
            listOf("拍桌", "拍案", "摔杯", "砸碎", "破碎") to listOf("拍案而起", "一拍桌子", "拍桌", "摔碎", "咔嚓", "碎裂"),
            listOf("枪声", "开枪", "射击", "子弹") to listOf("开枪", "枪声", "扣动扳机", "砰的一声枪响", "枪响"),
            listOf("爆炸", "轰炸", "炸裂", "炮火") to listOf("爆炸", "轰然炸开", "炸裂", "炸响", "剧烈爆炸"),
            listOf("火焰", "起火", "燃烧", "篝火") to listOf("熊熊燃烧", "火光冲天", "火焰", "噼啪燃烧"),
            listOf("电话", "来电", "手机铃", "铃声", "微信", "短信", "提示音") to listOf("手机响了", "电话响", "铃声响起", "叮咚", "提示音", "来电铃"),
            listOf("系统", "叮", "提示", "电子音") to listOf("【叮", "叮！", "系统提示", "叮的一声"),
            listOf("警笛", "警车", "救护车", "警报") to listOf("警笛", "警报响起", "拉响警报", "呜哇"),
            listOf("汽车", "刹车", "鸣笛", "喇叭", "引擎") to listOf("急刹车", "按喇叭", "鸣笛", "引擎轰鸣", "发动汽车"),
            listOf("马蹄", "骑马", "战马", "骏马") to listOf("马蹄声", "策马", "快马加鞭", "骏马嘶鸣"),
            listOf("水流", "海浪", "落水", "溅水", "溪水") to listOf("扑通落水", "海浪", "浪花拍打", "水流潺潺", "溅起水花"),
            listOf("鸟叫", "乌鸦", "鸡鸣", "狗叫", "狼嚎") to listOf("乌鸦啼叫", "鸦雀", "狼嚎", "犬吠", "鸡鸣", "鸟鸣"),
            listOf("笑声", "大笑", "冷笑", "狂笑", "嬉笑") to listOf("哈哈大笑", "仰天大笑", "发出狂笑", "阴森冷笑"),
            listOf("哭声", "哭泣", "抽泣", "嚎啕") to listOf("嚎啕大哭", "呜咽", "抽泣声", "哭了出来"),
            listOf("咳嗽", "干咳", "清嗓") to listOf("咳嗽了一声", "剧烈咳嗽", "干咳两声"),
            listOf("心跳", "心脏", "怦怦") to listOf("心跳加速", "扑通扑通", "心脏狂跳"),
            listOf("钟声", "敲钟", "闹钟") to listOf("钟声敲响", "闹钟响", "古钟长鸣"),
            listOf("锁门", "开锁", "钥匙") to listOf("咔哒锁门", "钥匙插进", "铁锁打开"),
            listOf("翻书", "书页", "写字", "键盘") to listOf("翻动书页", "沙沙写字", "敲击键盘")
        )

        fun resolveEffectivePlayStyle(
            intrinsicStyle: SoundEffectPlayStyle,
            mixMode: SoundEffectMixMode
        ): SoundEffectPlayStyle {
            return when (mixMode) {
                SoundEffectMixMode.SERIAL_INSERT -> SoundEffectPlayStyle.TRANSIENT
                SoundEffectMixMode.OVERLAY_BACKGROUND -> SoundEffectPlayStyle.AMBIENT
                SoundEffectMixMode.SMART_HYBRID -> intrinsicStyle
            }
        }

        fun classifyDefaultPlayStyle(displayName: String, category: String = ""): SoundEffectPlayStyle {
            val combined = "$displayName $category"
            return if (AMBIENT_HINTS.any { combined.contains(it) }) {
                SoundEffectPlayStyle.AMBIENT
            } else {
                SoundEffectPlayStyle.TRANSIENT
            }
        }

        fun deriveDefaultKeywords(displayName: String, category: String = ""): List<String> {
            val cleaned = DECORATION_CLEANER.replace(displayName, " ").trim()
            val tokens = cleaned.split(Regex("""[\s·•_\-|/]+"""))
                .map { it.trim() }
                .filter { it.length >= 2 }

            val baseTerms = LinkedHashSet<String>()
            for (tok in tokens) {
                baseTerms.add(tok)
                val stripped = tok
                    .removeSuffix("音效")
                    .removeSuffix("声音")
                    .removeSuffix("声")
                    .trim()
                if (stripped.length >= 2) baseTerms.add(stripped)
            }
            // 如果是单纯单字名（如 "雷" / "风" / "叮"）不放裸单字避免高频误触，从同义族中扩展 2 字以上精确词
            val fullClean = cleaned.replace(" ", "")
            val out = LinkedHashSet<String>()
            out.addAll(baseTerms.filter { it.length >= 2 })

            val matchSource = "$fullClean $category"
            for ((triggers, synonyms) in SCENE_SYNONYM_FAMILIES) {
                if (triggers.any { matchSource.contains(it) }) {
                    out.addAll(synonyms)
                }
            }
            return out.filter { it.length >= 2 }.sortedByDescending { it.length }
        }

        private fun buildSnapshot(
            assets: List<AudioEffectAssetEntry>,
            overrides: Map<String, SoundEffectOverride>
        ): Snapshot {
            val items = ArrayList<IndexedSoundEffect>(assets.size)
            val lookup = HashMap<String, MutableList<IndexedSoundEffect>>(assets.size * 3)

            for (asset in assets) {
                val ov = overrides[asset.speakerId]
                val enabled = ov?.enabled ?: true
                val category = asset.displayName.substringBefore('·', "").let {
                    if (it != asset.displayName && it.length in 1..12) it else "默认音效"
                }
                val baseTitle = asset.displayName.substringAfter('·').trim()
                val kws = LinkedHashSet<String>()
                ov?.customKeywords?.filter { it.trim().length >= 2 }?.forEach { kws.add(it.trim()) }
                if (kws.isEmpty()) {
                    kws.addAll(deriveDefaultKeywords(baseTitle, category))
                } else {
                    kws.addAll(deriveDefaultKeywords(baseTitle, category))
                }
                val style = ov?.playStyleOverride ?: classifyDefaultPlayStyle(baseTitle, category)
                val indexed = IndexedSoundEffect(
                    asset = asset,
                    category = category,
                    keywords = kws.toList(),
                    playStyle = style,
                    enabled = enabled
                )
                items.add(indexed)
                if (enabled) {
                    for (kw in indexed.keywords) {
                        lookup.getOrPut(kw) { ArrayList(2) }.add(indexed)
                    }
                }
            }

            // 按关键词长度降序排，确保长精准词优先匹配（如“暴雨”先于“雨”）
            val sortedKws = lookup.keys.sortedWith(compareByDescending<String> { it.length }.thenBy { it })
            return Snapshot(items = items, keywordLookup = lookup, sortedKeywords = sortedKws)
        }
    }
}
