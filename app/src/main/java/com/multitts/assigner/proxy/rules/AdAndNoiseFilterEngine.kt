package com.multitts.assigner.proxy.rules

import com.multitts.assigner.proxy.compat.ProxySettings
import kotlinx.serialization.Serializable
import java.util.regex.Pattern

/** 广告与非正文过滤最终裁决动作 */
@Serializable
enum class NoiseAction(val label: String) {
    /** 保留原文正常朗读 */
    KEEP("保留原文"),
    /** 整段跳过不朗读 */
    SKIP("整段跳过"),
    /** 仅剥离段内广告/噪声/标题尾巴，保留剩余正文 */
    TRIM("局部删减")
}

/** 识别置信层级 */
@Serializable
enum class NoiseConfidence {
    NONE,
    HIGH,
    SUSPECT
}

/** 命中的噪声类别 */
@Serializable
enum class NoiseCategory(val label: String) {
    NONE("正常正文"),
    URL_AD("网址/推广广告"),
    AUTHOR_NOTE("作者话术/求票"),
    TITLE_SUFFIX("标题感谢/加更后缀"),
    CUSTOM_BLOCK("自定义屏蔽"),
    WHITELIST("白名单保护"),
    SCRIPT_DIRECTIVE("预标注裁决"),
    LOCAL_LLM("本地模型复核")
}

/** 用户自定义屏蔽规则（支持纯文本或正则，可选整段跳过或仅删匹配片段） */
@Serializable
data class CustomAdFilterRule(
    val id: String,
    val name: String,
    val pattern: String,
    val isRegex: Boolean = false,
    val wholeParagraph: Boolean = false,
    val enabled: Boolean = true
)

/** 用户白名单条目（命中后永不自动删除，防止剧情文本误杀） */
@Serializable
data class AdWhitelistEntry(
    val id: String,
    val phrase: String,
    val isRegex: Boolean = false,
    val enabled: Boolean = true
)

/**
 * 预标注剧本（Schema v2 字段 `c`）或本地 LLM 产出的段落级清洗指令。
 * - KEEP：明确属于正文，保护不被本地规则误删
 * - SKIP：整段跳过
 * - TRIM：若 replacementText 非空则直接替换为该正文；否则按 deleteSubstrings 精准删除子串
 */
@Serializable
data class ScriptCleanDirective(
    val action: NoiseAction,
    val deleteSubstrings: List<String> = emptyList(),
    val replacementText: String? = null,
    val source: String = "SCRIPT"
)

/** 单段文本评估结果 */
data class NoiseFilterResult(
    val rawText: String,
    val cleanedText: String,
    val action: NoiseAction,
    val confidence: NoiseConfidence,
    val category: NoiseCategory,
    val reason: String = "",
    val matchedSnippets: List<String> = emptyList(),
    val isSuspectForReview: Boolean = false,
    val suspectReason: String = ""
)

/** 最近实时拦截/删减日志条目（供 UI 查看并支持一键加白） */
@Serializable
data class AdFilterLogEntry(
    val id: Long,
    val timestampMs: Long,
    val bookName: String,
    val rawText: String,
    val cleanedText: String,
    val action: NoiseAction,
    val category: NoiseCategory,
    val source: String,
    val reason: String
)

/**
 * 多形态广告、作者非剧情话术与章节标题后缀智能过滤引擎（纯 Kotlin 无 Android 依赖）：
 *   1. 支持标准 URL、无协议裸域名、全角/空格/符号拆字/“点com”反爬虫混淆域名，以及各类盗版阅读站引流句；
 *   2. 支持文章末尾整段跳过，也支持正文中间/结尾夹杂广告时的子句级精准剥离，保留前后正常剧情；
 *   3. 专项净化章节标题括号内外附加的「感谢盟主/白银盟/礼物/打赏/求月票/加更/二合一」尾巴；
 *   4. 对引号对话内出现网址、章首/章尾疑似作者碎碎念等难分清场景，不盲目硬删，输出 `isSuspectForReview = true`
 *      供外部大模型预标注或端侧本地 GGUF 复核。
 */
object AdAndNoiseFilterEngine {

    private val INVISIBLE_AND_SPACES = Regex("""[\u200B-\u200F\u202A-\u202E\u2060\uFEFF\u00A0]""")

    /** 常见顶级域名后缀（覆盖网文盗版站高频 TLD） */
    private const val TLD_GROUP =
        "com|cn|net|org|cc|vip|xyz|top|la|me|tw|info|io|co|tv|wang|xin|ink|icu|site|club|app|mobi|us|pw|pro|ltd|fun|online|store|live|cloud|asia|hk|jp|uk|so|bz|im|to|gg|sh|ac|work|pub|red|kim|win|bid|ren|biz|name|tech|space|link|one|cx|gs|ms|vc|sx|cm|in|tk|ml|ga|cf|gq|de|fr|ru"

    private val PROTOCOL_URL_REGEX = Regex(
        """(?i)(?:https?|ftp)://[a-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]{4,}"""
    )

    private val WWW_OR_MOBILE_DOMAIN_REGEX = Regex(
        """(?i)(?<![a-z0-9])(?:www|m|wap|3g|book|read|xs|txt|bqg|biquge)\.[a-z0-9\-]{2,32}\.(?:$TLD_GROUP)(?:/[a-z0-9\-._~/%?=&+#]*)?(?![a-z0-9])"""
    )

    private val BARE_DOMAIN_REGEX = Regex(
        """(?i)(?<![a-z0-9@.])([a-z0-9][a-z0-9\-]{1,28}\.(?:$TLD_GROUP))(?:/[a-z0-9\-._~/%?=&+#]*)?(?![a-z0-9])"""
    )

    /** 明显带有反爬拆字/干扰符混淆的域名（强制要求字母或点之间存在空格/星号/中点/斜杠，不误伤正常标准域名） */
    private val OBFUSCATED_DOMAIN_REGEX = Regex(
        """(?i)(?:w(?:\s+|[*·•_/\\]+)w(?:\s*|[*·•_/\\]*)w|w(?:\s*|[*·•_/\\]*)w(?:\s+|[*·•_/\\]+)w|m\s*[*·•_/\\]+)[a-z0-9\s*·•._\-/\\点。，,、]{2,40}(?:\.|点|。)\s*(?:$TLD_GROUP)(?![a-z0-9])"""
    )

    private val FULLWIDTH_LATIN_OR_DOT_REGEX = Regex("""[\uFF0E\uFF10-\uFF19\uFF21-\uFF3A\uFF41-\uFF5A]""")

    private val CN_DOT_DOMAIN_REGEX = Regex(
        """(?i)(?<![a-z0-9])[a-z0-9\-]{2,26}\s*(?:点|。|·|．)\s*(?:com|cn|net|org|cc|vip|xyz|top|la|me|tw|info|io|co|tv|wang|xin|ink|icu)(?![a-z0-9])"""
    )

    /** 盗版/推广强引导关键词（只要与域名组合，或独立成句即 100% 为广告） */
    private val STRONG_SITE_CONTEXT_REGEX = Regex(
        """(?i)(?:请记住本书|记住本书|本书首发|首发域名|首发网址|最新域名|最新网址|备用域名|永久域名|手机版阅读|电脑版阅读|阅读网址|阅读地址|移动端阅读|访问网址|官方网址|最新章节请|无弹窗|免费阅读|无错小说|全网最快|更新速度|更新最快|笔趣阁|顶点小说|飘天文学|八一中文|新笔趣阁|69书吧|书趣阁|铅笔小说|黄金屋|奇书网|UU看书|uu看书|起点中文网|纵横中文网|番茄小说|七猫|一秒记住|天才一秒|请百度搜索|百度搜索|浏览器搜索|手机用户请浏览|网页版章节内容慢|下载.*?(?:app|APP|客户端)|加入书签|保存好书签|把本站分享|本书由.*?整理|声明[：:]\s*本书|更多(?:精彩|TXT|txt|免费)小说|章节错误.*?举报|本章未完.*?(?:下一页|继续阅读)|阅读体验更佳|喜欢.*?请大家收藏|请大家收藏|看最新章节|扫码关注|微信公众号|关注公众号|正版订阅在|支持正版请到)"""
    )

    /** 即使完全不含域名也 100% 确定是盗版爬虫/阅读站注入广告的固定模式 */
    private val STRONG_PIRACY_PHRASE_REGEXES = listOf(
        Regex("""(?i)请记住本书(?:首发)?(?:域名|网址|地址)[^。！？\n]*"""),
        Regex("""(?i)[^。！？\n]{0,24}(?:手机版|电脑版|移动端|wap版?)(?:阅读)?(?:网址|地址|域名)[：:\s]*[^。！？\n]*"""),
        Regex("""(?i)(?:天才)?一秒记住[^。！？\n]{0,30}(?:小说|中文|文学|书屋|书阁|阅读|免费|无弹窗|域名|网址)[^。！？\n]*"""),
        Regex("""(?i)本章未完[，,\s]*(?:请点击下一页|点击下一页|请翻页)[^。！？\n]*"""),
        Regex("""(?i)网页版章节内容慢[^。！？\n]{0,30}(?:下载|app|APP)[^。！？\n]*"""),
        Regex("""(?i)手机用户请浏览[^。！？\n]{0,30}(?:阅读|体验更佳)[^。！？\n]*"""),
        Regex("""(?i)(?:最新章节|无弹窗(?:免费)?阅读|全网最快更新)[^。！？\n]{0,28}(?:请访问|尽在|就在|请搜索|百度搜索|笔趣阁|小说网)[^。！？\n]*"""),
        Regex("""(?i)喜欢《?[^。！？\n]{1,24}》?请大家收藏[^。！？\n]*"""),
        Regex("""(?i)为了您下次还能(?:查看|找到)到?本书的最新章节[^。！？\n]*"""),
        Regex("""(?i)章节错误[，,\s]*(?:点此举报|请举报|免注册)[^。！？\n]*"""),
        Regex("""(?i)加入书签[，,\s]*方便(?:下次)?阅读[^。！？\n]*"""),
        Regex("""(?i)请(?:务必)?保存好?书签[^。！？\n]*"""),
        Regex("""(?i)(?:请)?(?:使用|用)?百度搜索[^。！？\n]{0,20}(?:阅读|最新章节|免费|观看)[^。！？\n]*"""),
        Regex("""(?i)(?:免费)?下载[^。！？\n]{0,16}(?:阅读器|小说app|APP)[^。！？\n]{0,16}(?:无广告|免费看|最新章节)[^。！？\n]*"""),
        Regex("""(?i)(?:请)?支持正版[^。！？\n]{0,20}(?:起点|纵横|晋江|番茄|创世|刺猬猫|飞卢|订阅)[^。！？\n]*"""),
        Regex("""(?i)(?:本书由|声明[：:]\s*本书由)[^。！？\n]{1,24}(?:整理|制作|上传|提供|首发)[^。！？\n]*"""),
        Regex("""(?i)笔趣阁[^。！？\n]{0,16}(?:最快更新|最新章节|免费阅读|无弹窗|手机版)[^。！？\n]*"""),
        Regex("""(?i)更多精彩小说[^。！？\n]{0,20}(?:请访问|尽在|下载|搜索)[^。！？\n]*""")
    )

    /** 括号包裹的高置信广告/作者标记（可从段中直接精准剥离） */
    private val BRACKET_HIGH_CONF_NOISE_REGEX = Regex(
        """(?i)[（(\[【][^）)\]】\r\n]{1,90}[）)\]】]"""
    )

    private val BRACKET_AD_OR_AUTHOR_INNER_REGEX = Regex(
        """(?i)(?:本章完|未完待续|全书完|完本感言|求月票|求推荐票?|求订阅|求全订|求首订|求打赏|求收藏|求追读|求票票?|求保底|求双倍|求支持|感谢.{0,24}(?:盟主|白银盟|黄金盟|打赏|礼物|万赏|月票|推荐|订阅|大佬|书友|支持)|为.{0,20}(?:盟主|白银盟|黄金盟|打赏|月票).{0,10}加更|PS\s*[：:]|P\.S\.?\s*[：:]|作者(?:有话说|的话|菌|君|注|感言)|书友群|QQ群|VIP群|全订群|粉丝群|首发域名|阅读网址|手机版|无弹窗|笔趣阁|免费阅读|最新章节|点击下一页|二合一|三合一|四合一|万字大章|大章求|防盗章|正版订阅|未完待续|(?:\d+|[一二三四五六七八九十])更求|补更|加更|催更|https?://|www\.[a-z0-9\-]+\.[a-z]{2,})"""
    )

    /** 独立行/子句的高置信作者话术前缀 */
    private val AUTHOR_PREFIX_REGEX = Regex(
        """(?i)^(?:PS\d*|P\.S\.?|作者有话说|作者的话|作者感言|作者菌说|题外话|上架感言|完本感言|防盗说明|请假条|单章感谢|推书|新书推荐|盟主加更说明)\s*[：:，,、]?\s*.*"""
    )

    /** 明确的非剧情求票/感谢打赏/加群子句（非引号内触发） */
    private val AUTHOR_HIGH_CONF_CLAUSE_REGEX = Regex(
        """(?i)(?:(?:求|跪求|拜求|顺便求|顺手求|最后求|顺带求|记得投|投点|投一下|多投).{0,8}(?:月票|推荐票|订阅|全订|首订|打赏|收藏|追读|票票|保底月票|双倍月票|红票|鲜花|评价票|催更票|免费礼物|用爱发电)|(?:感谢|多谢|谢谢|拜谢).{0,26}(?:打赏|盟主|白银盟|黄金盟|万赏|舵主|堂主|护法|长老|掌门|宗师|礼物|大神认证|催更符|用爱发电|月票支持|推荐票|大佬们?的(?:打赏|月票|礼物|支持))|(?:书友群|交流群|VIP群|全订群|粉丝群|QQ群|扣扣群|企鹅群)(?:号)?\s*[：:是]?\s*\d{5,12}|^(?:本章完|未完待续|全书完|待续)[。！!.…~\s]*$)"""
    )

    /** 章节标题识别正则 */
    private val CHAPTER_TITLE_REGEX = Regex(
        """^(?:(?:正文|卷[一二三四五六七八九十百千万\d]+)\s+)?(?:第\s*[零一二三四五六七八九十百千万两〇0-9]+\s*[章节回卷集篇部幕]|Chapter\s*\d+|\d{1,5}[、.．\s]+[\u4E00-\u9FFFA-Za-z]).*""",
        RegexOption.IGNORE_CASE
    )

    /** 章节标题括号内附加后缀（感谢/礼物/打赏/盟主/加更/求票/合章等） */
    private val TITLE_BRACKET_SUFFIX_REGEX = Regex(
        """(?i)\s*[（(\[【][^）)\]】\r\n]{1,70}(?:感谢|多谢|谢谢|盟主|白银盟|黄金盟|礼物|打赏|万赏|加更|补更|更求|求月票|求推荐|求订阅|求首订|求全订|求追读|求打赏|求票|求支持|二合一|三合一|四合一|大章|万字|防盗|已修|修改|第[一二三四五六七八九十\d]+更|[一二三四五六七八九十\d]+/\d+|月票|推荐票|订阅|催更|生日快乐|大佬|书友|冠名|为.{0,14}加)[^）)\]】\r\n]{0,40}[）)\]】]"""
    )

    /** 章节标题无括号尾部附加信息（紧跟在章名之后的感谢/求票/加更尾巴，兼容句末标点） */
    private val TITLE_TAIL_UNBRACKETED_REGEX = Regex(
        """(?i)(?:[\s，,、！!。·\-—/|]+(?:(?:感谢|多谢|谢谢|拜谢)[^，。！？\n]{1,40}(?:盟主|白银盟|黄金盟|礼物|打赏|万赏|月票|推荐|订阅|大佬|书友|支持|认证|加更)?|(?:为|给)[^，。！？\n]{1,28}(?:盟主|白银盟|黄金盟|大佬|打赏|礼物|月票)[^，。！？\n]{0,16}(?:加更|补更)|(?:求|跪求)(?:月票|推荐票?|订阅|全订|首订|追读|打赏|票票|支持)[^，。！？\n]{0,16}|(?:二合一|三合一|四合一|万字大章|大章求票|[一二三四五六七八九十\d]+更求(?:月票|订阅|推荐|票)|(?:第?[一二三四五六七八九十\d]+更|加更|补更)(?:\s*求[^，。！？\n]{0,12})?))[！!。.~…\s]*)+$"""
    )

    /** 剥离标题尾巴后用于核验是否仍保留合法章节前缀 */
    private val CHAPTER_PREFIX_VALID_REGEX = Regex(
        """^(?:(?:正文|卷[一二三四五六七八九十百千万\d]+)\s+)?(?:第\s*[零一二三四五六七八九十百千万两〇0-9]+\s*[章节回卷集篇部幕]|Chapter\s*\d+|\d{1,5}[、.．\s]+[\u4E00-\u9FFFA-Za-z])""",
        RegexOption.IGNORE_CASE
    )

    /** 灰色可疑区（难分清是正文还是广告/作者碎碎念）弱线索词 */
    private val SUSPECT_WEAK_AD_REGEX = Regex(
        """(?i)(?:免费阅读|无广告|全文阅读|手机阅读|在线阅读|最新章节|关注微信|公众号|防盗章|替换正文|稍后刷新|刷新重试|点此|点击阅读|收藏本站|推荐本书|支持作者|正版阅读|盗版网站|书评区|本章说|粉丝值|加群|书友群|扣扣群|企鹅群|VIP群|打赏|盟主|白银盟|黄金盟|月票|推荐票|追读|首订|全订|均订|催更|加更|补更|请假|断更|卡文|爆更|上架|推书|用爱发电|大神认证)"""
    )

    /** 仅在章节开头/结尾边界附近触发的较柔和作者碎碎念线索 */
    private val SUSPECT_BOUNDARY_CHAT_REGEX = Regex(
        """(?i)(?:各位读者|各位书友|书友们|大佬们|感谢大家|感谢各位|谢谢大家|不好意思.*?(?:更新|迟了|晚了|请假|明天)|明天.*?(?:加更|补更|双更|三更|恢复更新)|今天.*?(?:两更|三更|一更|写完|状态不好|身体不适|有点事|请假)|这一章|下一章|下章|明天见|大家晚安|祝大家|求个|投个|票子|防盗|字数补齐)"""
    )

    /** 对白引号块匹配（用于判断某段网址/词是否位于角色对话内部） */
    private val DIALOGUE_QUOTE_SPAN_REGEX = Regex("""[“「『"][^”」』"\r\n]+[”」』"]""")

    /** 按句末标点或换行切分子句（保留分隔符以便还原标点） */
    private val CLAUSE_SPLIT_REGEX = Regex("""(?<=[。！？!?；;\n])""")

    /** 全角转半角 + 清理零宽，用于反混淆域名扫描 */
    internal fun normalizeForDomainScan(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            when {
                ch in '\u200B'..'\u200F' || ch in '\u202A'..'\u202E' || ch == '\u2060' || ch == '\uFEFF' -> Unit
                ch == '\u3000' || ch == '\u00A0' -> sb.append(' ')
                ch in '\uFF01'..'\uFF5E' -> sb.append((ch.code - 0xFEE0).toChar())
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** 尝试去混淆还原拆字/全角/汉字点域名（如 `w w w . r u l i a n s h i . c c` / `ｗｗｗ．xxx．cc` / `rulianshi点cc`），不误判标准域名 */
    internal fun hasObfuscatedDomain(normalizedText: String, rawText: String = normalizedText): Boolean {
        if (OBFUSCATED_DOMAIN_REGEX.containsMatchIn(normalizedText)) return true
        if (CN_DOT_DOMAIN_REGEX.containsMatchIn(normalizedText)) return true
        // 原始文本使用全角拉丁/全角点伪装网址（正常小说剧情不会全角拼域名）
        if (FULLWIDTH_LATIN_OR_DOT_REGEX.containsMatchIn(rawText) &&
            (WWW_OR_MOBILE_DOMAIN_REGEX.containsMatchIn(normalizedText) ||
                (STRONG_SITE_CONTEXT_REGEX.containsMatchIn(normalizedText) && BARE_DOMAIN_REGEX.containsMatchIn(normalizedText)))
        ) {
            return true
        }
        // 仅当去除标准域名后，把字母/点号间的空格与干扰符压紧才出现新域名，才视为拆字混淆
        val withoutNormalDomains = WWW_OR_MOBILE_DOMAIN_REGEX.replace(
            PROTOCOL_URL_REGEX.replace(normalizedText, " "),
            " "
        )
        val compactLatin = withoutNormalDomains
            .replace(Regex("""(?i)([a-z0-9])\s*[*·•_\-]\s*([a-z0-9.])"""), "$1$2")
            .replace(Regex("""(?i)(?<=[a-z0-9.])\s+(?=[a-z0-9.])"""), "")
            .replace("点", ".")
        if (compactLatin != withoutNormalDomains) {
            if (WWW_OR_MOBILE_DOMAIN_REGEX.containsMatchIn(compactLatin)) return true
            if (STRONG_SITE_CONTEXT_REGEX.containsMatchIn(normalizedText) &&
                BARE_DOMAIN_REGEX.containsMatchIn(compactLatin)
            ) {
                return true
            }
        }
        return false
    }

    /** 判断文本是否包含高置信域名或 URL */
    internal fun findDomainMatches(normalizedText: String): List<String> {
        val hits = LinkedHashSet<String>()
        PROTOCOL_URL_REGEX.findAll(normalizedText).forEach { hits.add(it.value) }
        WWW_OR_MOBILE_DOMAIN_REGEX.findAll(normalizedText).forEach { hits.add(it.value) }
        OBFUSCATED_DOMAIN_REGEX.findAll(normalizedText).forEach { hits.add(it.value) }
        CN_DOT_DOMAIN_REGEX.findAll(normalizedText).forEach { hits.add(it.value) }
        BARE_DOMAIN_REGEX.findAll(normalizedText).forEach { m ->
            val v = m.groupValues[1]
            // 排除常见版本号或人名缩写误判（如 a.m / p.m / dr.cn 不太可能，主要过滤纯数字小数如 3.14）
            if (!v.all { it.isDigit() || it == '.' }) {
                hits.add(v)
            }
        }
        return hits.toList()
    }

    /**
     * 核心单段评估入口：
     * @param isChapterBoundary 若在全章扫描/预标注时已知位于章首前 2 段或章尾最后 3 段，可传 true 提升灰色作者碎碎念检出率
     * @param scriptDirective 来自预标注剧本（Schema v2 `c` 字段）的显式指令，拥有最高优先级
     */
    fun evaluateParagraph(
        rawParagraph: String,
        settings: ProxySettings = ProxySettings(),
        customRules: List<CustomAdFilterRule> = emptyList(),
        whitelist: List<AdWhitelistEntry> = emptyList(),
        scriptDirective: ScriptCleanDirective? = null,
        isChapterBoundary: Boolean = false
    ): NoiseFilterResult {
        val trimmedRaw = INVISIBLE_AND_SPACES.replace(rawParagraph, "").trim()
        if (trimmedRaw.isEmpty()) {
            return NoiseFilterResult(
                rawText = rawParagraph,
                cleanedText = "",
                action = NoiseAction.KEEP,
                confidence = NoiseConfidence.NONE,
                category = NoiseCategory.NONE
            )
        }

        // 0. 最高优先级：预标注剧本显式指令（KEEP / SKIP / TRIM）
        if (scriptDirective != null) {
            return applyScriptDirective(rawParagraph, trimmedRaw, scriptDirective)
        }

        // 总开关关闭时直接放行
        if (!settings.enableAdAndNoiseFilter) {
            return NoiseFilterResult(
                rawText = rawParagraph,
                cleanedText = rawParagraph,
                action = NoiseAction.KEEP,
                confidence = NoiseConfidence.NONE,
                category = NoiseCategory.NONE
            )
        }

        // 1. 用户白名单保护：命中即放行
        for (entry in whitelist) {
            if (!entry.enabled || entry.phrase.isBlank()) continue
            val hit = if (entry.isRegex) {
                runCatching { Regex(entry.phrase).containsMatchIn(trimmedRaw) }.getOrDefault(false)
            } else {
                trimmedRaw.contains(entry.phrase, ignoreCase = true)
            }
            if (hit) {
                return NoiseFilterResult(
                    rawText = rawParagraph,
                    cleanedText = rawParagraph,
                    action = NoiseAction.KEEP,
                    confidence = NoiseConfidence.HIGH,
                    category = NoiseCategory.WHITELIST,
                    reason = "命中白名单(${entry.phrase})"
                )
            }
        }

        var working = trimmedRaw
        val removedSnippets = ArrayList<String>()
        val reasons = ArrayList<String>()
        var hitCategory = NoiseCategory.NONE

        // 2. 用户自定义屏蔽规则
        for (rule in customRules) {
            if (!rule.enabled || rule.pattern.isBlank()) continue
            val matchedText = if (rule.isRegex) {
                runCatching {
                    val m = Pattern.compile(rule.pattern).matcher(working)
                    if (m.find()) m.group() else null
                }.getOrNull()
            } else {
                if (working.contains(rule.pattern, ignoreCase = true)) rule.pattern else null
            }
            if (matchedText != null) {
                if (rule.wholeParagraph) {
                    return NoiseFilterResult(
                        rawText = rawParagraph,
                        cleanedText = "",
                        action = NoiseAction.SKIP,
                        confidence = NoiseConfidence.HIGH,
                        category = NoiseCategory.CUSTOM_BLOCK,
                        reason = "自定义规则整段跳过(${rule.name.ifBlank { rule.pattern }})",
                        matchedSnippets = listOf(matchedText)
                    )
                } else {
                    val next = if (rule.isRegex) {
                        runCatching { Pattern.compile(rule.pattern).matcher(working).replaceAll("") }
                            .getOrDefault(working)
                    } else {
                        working.replace(rule.pattern, "", ignoreCase = true)
                    }
                    if (next != working) {
                        removedSnippets.add(matchedText)
                        reasons.add("自定义规则(${rule.name.ifBlank { rule.pattern }})")
                        hitCategory = NoiseCategory.CUSTOM_BLOCK
                        working = cleanupAfterTrim(next)
                        if (working.isEmpty()) {
                            return NoiseFilterResult(
                                rawText = rawParagraph,
                                cleanedText = "",
                                action = NoiseAction.SKIP,
                                confidence = NoiseConfidence.HIGH,
                                category = NoiseCategory.CUSTOM_BLOCK,
                                reason = reasons.joinToString("；"),
                                matchedSnippets = removedSnippets
                            )
                        }
                    }
                }
            }
        }

        // 3. 章节标题专项后缀净化（感谢盟主/白银盟/礼物/打赏/加更/求票/二合一）
        if (settings.enableChapterTitleSuffixFilter && isLikelyChapterTitleLine(working)) {
            val (cleanedTitle, titleRemoved) = stripChapterTitleNoiseSuffixes(working)
            if (titleRemoved.isNotEmpty() && cleanedTitle.isNotBlank() && CHAPTER_PREFIX_VALID_REGEX.containsMatchIn(cleanedTitle)) {
                removedSnippets.addAll(titleRemoved)
                reasons.add("章节标题后缀净化")
                if (hitCategory == NoiseCategory.NONE) hitCategory = NoiseCategory.TITLE_SUFFIX
                working = cleanedTitle
            }
        }

        // 4. 括号内的高置信广告/作者标记局部剥离（如 “正文内容。（求月票）” / “（本章完）” / “【请记住www.xxx.cc】”）
        if (settings.enableAdUrlFilter || settings.enableAuthorNoteFilter) {
            val (afterBracket, bracketRemoved, bracketCat) = stripHighConfBrackets(working, settings)
            if (bracketRemoved.isNotEmpty()) {
                removedSnippets.addAll(bracketRemoved)
                reasons.add("括号广告/作者标注剥离")
                if (hitCategory == NoiseCategory.NONE) hitCategory = bracketCat
                working = cleanupAfterTrim(afterBracket)
                if (working.isEmpty()) {
                    return NoiseFilterResult(
                        rawText = rawParagraph,
                        cleanedText = "",
                        action = NoiseAction.SKIP,
                        confidence = NoiseConfidence.HIGH,
                        category = hitCategory,
                        reason = reasons.joinToString("；"),
                        matchedSnippets = removedSnippets
                    )
                }
            }
        }

        // 5. 整段作者前缀话术（PS：/作者有话说：/请假条：等）
        if (settings.enableAuthorNoteFilter &&
            !startsInsideDialogue(working) &&
            AUTHOR_PREFIX_REGEX.matches(working)
        ) {
            return NoiseFilterResult(
                rawText = rawParagraph,
                cleanedText = "",
                action = NoiseAction.SKIP,
                confidence = NoiseConfidence.HIGH,
                category = NoiseCategory.AUTHOR_NOTE,
                reason = "作者非剧情前缀整段跳过",
                matchedSnippets = removedSnippets + working
            )
        }

        // 6. 句级精准分析：剥离段内夹杂的盗版网址广告与高置信作者求票/感谢句，保护正常剧情前后文
        val quoteSpans = findDialogueQuoteSpans(working)
        val clauses = splitClausesKeepingDelimiters(working)
        val keptClauses = ArrayList<String>(clauses.size)
        var cursorOffset = 0
        var anyClauseRemoved = false
        var suspectFlag = false
        val suspectReasons = ArrayList<String>()

        for (clause in clauses) {
            val clauseStart = cursorOffset
            val clauseEnd = cursorOffset + clause.length
            cursorOffset = clauseEnd

            val trimmedClause = clause.trim()
            if (trimmedClause.isEmpty()) continue

            val insideDialogue = isRangeMostlyInsideQuotes(clauseStart, clauseEnd, quoteSpans)
            val normClause = normalizeForDomainScan(trimmedClause)

            // 6a. 高置信盗版推广固定句式（无论是否在正文中间，都 100% 是爬虫注入广告）
            if (settings.enableAdUrlFilter) {
                val strongPiracyHit = STRONG_PIRACY_PHRASE_REGEXES.firstOrNull { it.containsMatchIn(normClause) }
                if (strongPiracyHit != null) {
                    val afterStrip = stripPiracyPhrasesInClause(trimmedClause, normClause)
                    if (afterStrip.isBlank()) {
                        removedSnippets.add(trimmedClause)
                        reasons.add("盗版站推广句式")
                        if (hitCategory == NoiseCategory.NONE) hitCategory = NoiseCategory.URL_AD
                        anyClauseRemoved = true
                        continue
                    } else if (afterStrip != trimmedClause) {
                        removedSnippets.add(trimmedClause)
                        reasons.add("段内盗版广告局部剥离")
                        if (hitCategory == NoiseCategory.NONE) hitCategory = NoiseCategory.URL_AD
                        anyClauseRemoved = true
                        keptClauses.add(afterStrip)
                        continue
                    }
                }

                // 6b. 域名 / 混淆域名检测
                val domainMatches = findDomainMatches(normClause)
                val obfDomain = hasObfuscatedDomain(normClause, trimmedClause)
                val hasStrongSiteContext = STRONG_SITE_CONTEXT_REGEX.containsMatchIn(normClause)
                val hasWwwOrProtocol = PROTOCOL_URL_REGEX.containsMatchIn(normClause) ||
                    WWW_OR_MOBILE_DOMAIN_REGEX.containsMatchIn(normClause)
                val domainInsideDialogue = insideDialogue ||
                    isAnyDomainInsideQuotes(working, clauseStart, clauseEnd, domainMatches, quoteSpans)

                if (domainMatches.isNotEmpty() || obfDomain) {
                    val isDefiniteUrlAd = when {
                        // 有强盗版引导语 + 域名 → 即使不小心贴近引号也是盗版注入广告
                        hasStrongSiteContext -> true
                        // 明显全角/拆字/中文点混淆域名（正常小说剧情几乎不会把网址拆成 w w w 点 cc）
                        obfDomain -> true
                        // 非对话旁白中直接出现 www./m./http:// 网址，且该句较短或几乎就是网址/站点名
                        !domainInsideDialogue && hasWwwOrProtocol && isLikelyStandaloneOrAdUrlClause(normClause, domainMatches) -> true
                        else -> false
                    }
                    if (isDefiniteUrlAd) {
                        val stripped = stripInlineUrlClause(trimmedClause, normClause, domainMatches)
                        if (stripped.isBlank()) {
                            removedSnippets.add(trimmedClause)
                            reasons.add("网址/域名广告(${domainMatches.firstOrNull() ?: "混淆域名"})")
                            if (hitCategory == NoiseCategory.NONE) hitCategory = NoiseCategory.URL_AD
                            anyClauseRemoved = true
                            continue
                        } else if (stripped != trimmedClause) {
                            removedSnippets.add(trimmedClause)
                            reasons.add("段内网址广告剥离(${domainMatches.firstOrNull() ?: "混淆域名"})")
                            if (hitCategory == NoiseCategory.NONE) hitCategory = NoiseCategory.URL_AD
                            anyClauseRemoved = true
                            keptClauses.add(stripped)
                            continue
                        }
                    } else {
                        // 出现在对话内部或长叙事中的网址/裸域名 → 归入灰色难分清区（防止都市/灵异剧情误杀）
                        suspectFlag = true
                        suspectReasons.add(
                            if (domainInsideDialogue) {
                                "对话内出现疑似网址(${domainMatches.firstOrNull() ?: "域名"})"
                            } else {
                                "正文叙事含疑似网址(${domainMatches.firstOrNull() ?: "域名"})"
                            }
                        )
                    }
                }
            }

            // 6c. 作者非剧情求票 / 感谢打赏 / 加群子句
            if (settings.enableAuthorNoteFilter && AUTHOR_HIGH_CONF_CLAUSE_REGEX.containsMatchIn(normClause)) {
                if (!insideDialogue && isLikelyNonStoryAuthorClause(trimmedClause, working.length)) {
                    removedSnippets.add(trimmedClause)
                    reasons.add("作者求票/感谢/加群话术")
                    if (hitCategory == NoiseCategory.NONE) hitCategory = NoiseCategory.AUTHOR_NOTE
                    anyClauseRemoved = true
                    continue
                } else {
                    suspectFlag = true
                    suspectReasons.add(
                        if (insideDialogue) "对话内含求票/感谢/加群词" else "长段正文含疑似作者话术"
                    )
                }
            }

            keptClauses.add(trimmedClause)
        }

        if (anyClauseRemoved) {
            working = cleanupAfterTrim(keptClauses.joinToString(""))
            if (working.isEmpty()) {
                return NoiseFilterResult(
                    rawText = rawParagraph,
                    cleanedText = "",
                    action = NoiseAction.SKIP,
                    confidence = NoiseConfidence.HIGH,
                    category = if (hitCategory == NoiseCategory.NONE) NoiseCategory.URL_AD else hitCategory,
                    reason = reasons.distinct().joinToString("；"),
                    matchedSnippets = removedSnippets
                )
            }
        }

        // 若已经通过确定性高置信规则做了局部删减（如去除了标题尾巴或段尾广告），直接返回 TRIM
        if (working != trimmedRaw) {
            // 删完高置信部分后，如果剩余文本本身还有灰色可疑特征，一并标注以便预标注审查
            val remainSuspect = detectSuspectReason(working, settings, isChapterBoundary)
            return NoiseFilterResult(
                rawText = rawParagraph,
                cleanedText = working,
                action = NoiseAction.TRIM,
                confidence = NoiseConfidence.HIGH,
                category = if (hitCategory == NoiseCategory.NONE) NoiseCategory.URL_AD else hitCategory,
                reason = reasons.distinct().joinToString("；"),
                matchedSnippets = removedSnippets,
                isSuspectForReview = suspectFlag || remainSuspect != null,
                suspectReason = (suspectReasons + listOfNotNull(remainSuspect)).distinct().joinToString("；")
            )
        }

        // 7. 未命中高置信删除，检查是否属于「灰色难分清区」
        val extraSuspect = detectSuspectReason(working, settings, isChapterBoundary)
        if (extraSuspect != null) {
            suspectFlag = true
            suspectReasons.add(extraSuspect)
        }

        return NoiseFilterResult(
            rawText = rawParagraph,
            cleanedText = rawParagraph,
            action = NoiseAction.KEEP,
            confidence = if (suspectFlag) NoiseConfidence.SUSPECT else NoiseConfidence.NONE,
            category = NoiseCategory.NONE,
            reason = if (suspectFlag) "疑似非正文，保守保留" else "",
            isSuspectForReview = suspectFlag,
            suspectReason = suspectReasons.distinct().joinToString("；")
        )
    }

    /** 仅检测章节标题是否含可剥离后缀，供章节列表/电子书导出直接调用 */
    fun cleanChapterTitle(
        rawTitle: String,
        settings: ProxySettings = ProxySettings()
    ): String {
        val trimmed = INVISIBLE_AND_SPACES.replace(rawTitle, "").trim()
        if (trimmed.isEmpty()) return rawTitle
        if (!settings.enableAdAndNoiseFilter || !settings.enableChapterTitleSuffixFilter) return trimmed
        val (cleaned, removed) = stripChapterTitleNoiseSuffixes(trimmed)
        return if (removed.isNotEmpty() && cleaned.isNotBlank()) cleaned else trimmed
    }

    /** 应用来自预标注剧本或本地 LLM 的三态指令 */
    fun applyScriptDirective(
        rawParagraph: String,
        trimmedRaw: String,
        directive: ScriptCleanDirective
    ): NoiseFilterResult {
        val cat = if (directive.source == "LOCAL_LLM") NoiseCategory.LOCAL_LLM else NoiseCategory.SCRIPT_DIRECTIVE
        val srcLabel = if (directive.source == "LOCAL_LLM") "本地模型复核" else "预标注剧本"
        return when (directive.action) {
            NoiseAction.KEEP -> NoiseFilterResult(
                rawText = rawParagraph,
                cleanedText = rawParagraph,
                action = NoiseAction.KEEP,
                confidence = NoiseConfidence.HIGH,
                category = cat,
                reason = "${srcLabel}确认为正文"
            )
            NoiseAction.SKIP -> NoiseFilterResult(
                rawText = rawParagraph,
                cleanedText = "",
                action = NoiseAction.SKIP,
                confidence = NoiseConfidence.HIGH,
                category = cat,
                reason = "${srcLabel}判定整段跳过",
                matchedSnippets = listOf(trimmedRaw)
            )
            NoiseAction.TRIM -> {
                val rep = directive.replacementText?.trim()
                if (rep != null) {
                    val cleaned = cleanupAfterTrim(rep)
                    if (cleaned.isEmpty()) {
                        NoiseFilterResult(
                            rawText = rawParagraph,
                            cleanedText = "",
                            action = NoiseAction.SKIP,
                            confidence = NoiseConfidence.HIGH,
                            category = cat,
                            reason = "${srcLabel}删减后无正文，整段跳过",
                            matchedSnippets = listOf(trimmedRaw)
                        )
                    } else {
                        NoiseFilterResult(
                            rawText = rawParagraph,
                            cleanedText = cleaned,
                            action = if (cleaned == trimmedRaw) NoiseAction.KEEP else NoiseAction.TRIM,
                            confidence = NoiseConfidence.HIGH,
                            category = cat,
                            reason = "${srcLabel}局部删减",
                            matchedSnippets = directive.deleteSubstrings
                        )
                    }
                } else {
                    var cur = trimmedRaw
                    val actuallyRemoved = ArrayList<String>()
                    for (sub in directive.deleteSubstrings) {
                        val s = sub.trim()
                        if (s.isEmpty()) continue
                        if (cur.contains(s)) {
                            cur = cur.replace(s, "")
                            actuallyRemoved.add(s)
                        } else {
                            // 兼容全角/空白细微差异的回退移除
                            val normSub = normalizeForDomainScan(s)
                            val normCur = normalizeForDomainScan(cur)
                            val idx = normCur.indexOf(normSub, ignoreCase = true)
                            if (idx >= 0 && idx + normSub.length <= cur.length) {
                                cur = cur.removeRange(idx, idx + normSub.length)
                                actuallyRemoved.add(s)
                            }
                        }
                    }
                    cur = cleanupAfterTrim(cur)
                    when {
                        cur.isEmpty() -> NoiseFilterResult(
                            rawText = rawParagraph,
                            cleanedText = "",
                            action = NoiseAction.SKIP,
                            confidence = NoiseConfidence.HIGH,
                            category = cat,
                            reason = "${srcLabel}局部删减后无正文，整段跳过",
                            matchedSnippets = actuallyRemoved
                        )
                        actuallyRemoved.isEmpty() -> NoiseFilterResult(
                            rawText = rawParagraph,
                            cleanedText = rawParagraph,
                            action = NoiseAction.KEEP,
                            confidence = NoiseConfidence.HIGH,
                            category = cat,
                            reason = "${srcLabel}指定删减片段未在当前段落出现，保留原文"
                        )
                        else -> NoiseFilterResult(
                            rawText = rawParagraph,
                            cleanedText = cur,
                            action = NoiseAction.TRIM,
                            confidence = NoiseConfidence.HIGH,
                            category = cat,
                            reason = "${srcLabel}局部删减(${actuallyRemoved.size}处)",
                            matchedSnippets = actuallyRemoved
                        )
                    }
                }
            }
        }
    }

    private fun isLikelyChapterTitleLine(text: String): Boolean {
        if (text.length > 100) return false
        if (text.contains('“') || text.contains('”') || text.contains('「')) return false
        return CHAPTER_TITLE_REGEX.matches(text)
    }

    private fun stripChapterTitleNoiseSuffixes(title: String): Pair<String, List<String>> {
        var cur = title
        val removed = ArrayList<String>()

        // 1. 先剥离括号内感谢/盟主/礼物/加更/求票等块
        val bracketMatches = TITLE_BRACKET_SUFFIX_REGEX.findAll(cur).toList()
        if (bracketMatches.isNotEmpty()) {
            bracketMatches.forEach { removed.add(it.value.trim()) }
            cur = TITLE_BRACKET_SUFFIX_REGEX.replace(cur, "").trim()
        }

        // 2. 再剥离无括号的尾部感谢/求票/加更后缀
        val tailMatch = TITLE_TAIL_UNBRACKETED_REGEX.find(cur)
        if (tailMatch != null && tailMatch.range.first > 0) {
            val candidate = cur.substring(0, tailMatch.range.first).trimEnd(' ', '　', '，', ',', '、', '-', '—', '/', '|', '！', '!')
            if (candidate.isNotBlank() && CHAPTER_PREFIX_VALID_REGEX.containsMatchIn(candidate)) {
                removed.add(tailMatch.value.trim())
                cur = candidate
            }
        }

        cur = cur.replace(Regex("""\s{2,}"""), " ").trim()
        return cur to removed
    }

    private fun stripHighConfBrackets(
        text: String,
        settings: ProxySettings
    ): Triple<String, List<String>, NoiseCategory> {
        val removed = ArrayList<String>()
        var cat = NoiseCategory.NONE
        val sb = StringBuilder(text.length)
        var last = 0
        for (m in BRACKET_HIGH_CONF_NOISE_REGEX.findAll(text)) {
            val inner = m.value.substring(1, m.value.length - 1).trim()
            val normInner = normalizeForDomainScan(inner)
            val isUrlAd = settings.enableAdUrlFilter && (
                findDomainMatches(normInner).isNotEmpty() ||
                    hasObfuscatedDomain(normInner, inner) ||
                    STRONG_SITE_CONTEXT_REGEX.containsMatchIn(normInner)
                )
            val isAuthorBracket = settings.enableAuthorNoteFilter &&
                BRACKET_AD_OR_AUTHOR_INNER_REGEX.containsMatchIn(normInner)
            if (isUrlAd || isAuthorBracket) {
                sb.append(text, last, m.range.first)
                removed.add(m.value)
                if (cat == NoiseCategory.NONE) {
                    cat = if (isUrlAd) NoiseCategory.URL_AD else NoiseCategory.AUTHOR_NOTE
                }
                last = m.range.last + 1
            }
        }
        if (removed.isEmpty()) return Triple(text, emptyList(), NoiseCategory.NONE)
        sb.append(text, last, text.length)
        return Triple(sb.toString(), removed, cat)
    }

    private fun stripPiracyPhrasesInClause(rawClause: String, normClause: String): String {
        // 如果全句几乎都是广告（超过 45% 字符属于盗版模板，或整句含首发/阅读网址），直接整句清零
        for (rx in STRONG_PIRACY_PHRASE_REGEXES) {
            val m = rx.find(normClause) ?: continue
            val matchRatio = m.value.length.toFloat() / normClause.length.coerceAtLeast(1).toFloat()
            if (matchRatio >= 0.45f || normClause.length <= 65) {
                return ""
            }
            // 超长段内没有标点隔开时，按位置安全截掉匹配子串
            if (m.range.first in rawClause.indices && m.range.last < rawClause.length) {
                return cleanupAfterTrim(rawClause.removeRange(m.range.first, m.range.last + 1))
            }
        }
        return ""
    }

    private fun stripInlineUrlClause(rawClause: String, normClause: String, domainMatches: List<String>): String {
        // 典型网文广告子句（例如“入殓师灵异录手机版阅读网址：m.rulianshi.cc。”或“请记住本书首发域名：www.rulianshi.cc。”）整子句移除
        if (normClause.length <= 80 || STRONG_SITE_CONTEXT_REGEX.containsMatchIn(normClause)) {
            return ""
        }
        // 超长无标点段落夹带了裸网址：仅删掉 URL 本身，避免把百字正文连带吞掉
        var cur = rawClause
        for (d in domainMatches) {
            cur = cur.replace(d, "", ignoreCase = true)
        }
        return cleanupAfterTrim(cur)
    }

    private fun isLikelyStandaloneOrAdUrlClause(normClause: String, domainMatches: List<String>): Boolean {
        val totalDomainLen = domainMatches.sumOf { it.length }
        // 网址占子句比例高，或子句本身很短且不像叙事句（如 "www.rulianshi.cc。"、"m.bqg.com 最新章节"）
        if (totalDomainLen * 100 >= normClause.length * 35) return true
        if (normClause.length <= 42 && !normClause.contains("看着") && !normClause.contains("打开了") && !normClause.contains("输入")) {
            return true
        }
        return false
    }

    private fun isLikelyNonStoryAuthorClause(clause: String, wholeParagraphLen: Int): Boolean {
        // 防止长剧情叙述（如主播主角说求打赏）误伤：仅当段本身较短（<= 120字）或子句本身像作者直接喊话
        if (wholeParagraphLen <= 120) return true
        return clause.length <= 45 && !clause.contains("他") && !clause.contains("她") && !clause.contains("主角")
    }

    private fun detectSuspectReason(
        text: String,
        settings: ProxySettings,
        isChapterBoundary: Boolean
    ): String? {
        if (!settings.enableAdUrlFilter && !settings.enableAuthorNoteFilter) return null
        val norm = normalizeForDomainScan(text)

        if (settings.enableAdUrlFilter) {
            val domains = findDomainMatches(norm)
            if (domains.isNotEmpty()) {
                return "含疑似网址/域名(${domains.first()})"
            }
            if (STRONG_SITE_CONTEXT_REGEX.containsMatchIn(norm)) {
                return "含疑似站点/引流关键词"
            }
        }

        if (settings.enableAuthorNoteFilter) {
            if (SUSPECT_WEAK_AD_REGEX.containsMatchIn(norm)) {
                // 避免在超长纯叙事段落里高频误报：过长段只对强相关词入灰区
                if (text.length <= 160 || isChapterBoundary) {
                    return "含疑似作者话术/推广词"
                }
            }
            if (isChapterBoundary && text.length <= 180 && SUSPECT_BOUNDARY_CHAT_REGEX.containsMatchIn(norm)) {
                return "章首/章尾疑似作者感言或更新说明"
            }
        }
        return null
    }

    private fun startsInsideDialogue(text: String): Boolean {
        val first = text.firstOrNull() ?: return false
        return first == '“' || first == '「' || first == '『' || first == '"'
    }

    private fun findDialogueQuoteSpans(text: String): List<IntRange> {
        return DIALOGUE_QUOTE_SPAN_REGEX.findAll(text).map { it.range }.toList()
    }

    private fun isRangeMostlyInsideQuotes(start: Int, end: Int, spans: List<IntRange>): Boolean {
        if (spans.isEmpty() || end <= start) return false
        val len = end - start
        var covered = 0
        for (sp in spans) {
            val ovStart = maxOf(start, sp.first)
            val ovEnd = minOf(end, sp.last + 1)
            if (ovEnd > ovStart) covered += (ovEnd - ovStart)
        }
        return covered * 2 >= len
    }

    private fun isAnyDomainInsideQuotes(
        working: String,
        clauseStart: Int,
        clauseEnd: Int,
        domainMatches: List<String>,
        spans: List<IntRange>
    ): Boolean {
        if (spans.isEmpty() || domainMatches.isEmpty()) return false
        val slice = working.substring(clauseStart, clauseEnd)
        for (d in domainMatches) {
            val localIdx = slice.indexOf(d, ignoreCase = true)
            if (localIdx < 0) continue
            val absStart = clauseStart + localIdx
            val absEnd = absStart + d.length
            if (spans.any { sp -> absStart >= sp.first && absEnd <= sp.last + 1 }) {
                return true
            }
        }
        return false
    }

    private fun splitClausesKeepingDelimiters(text: String): List<String> {
        return text.split(CLAUSE_SPLIT_REGEX).filter { it.isNotEmpty() }
    }

    private fun cleanupAfterTrim(text: String): String {
        var cur = text
            .replace(Regex("""[（(\[【]\s*[）)\]】]"""), "")
            .replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex("""\n{2,}"""), "\n")
            .trim()
        // 若剥离后只剩孤立标点或空白，视为空
        if (cur.all { it.isWhitespace() || it in "。，,！!？?；;：:、…—-~·.()（）[]【】“”\"'‘’《》/\\|*" }) {
            return ""
        }
        // 清理首尾因剥离残留的多余分隔符（保留合法开/闭引号与句末标点）
        cur = cur.trimStart(' ', '\t', '　', ',', '，', '、', ';', '；', ':', '：', '|', '/', '\\')
            .trimEnd(' ', '\t', '　', '|', '/', '\\')
        return cur
    }
}
