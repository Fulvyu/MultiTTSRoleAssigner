package com.multitts.assigner.engine

import com.multitts.assigner.data.model.AgeGroup
import com.multitts.assigner.data.model.Gender

/**
 * 称谓别名 -> 真实人名自动归并器（如「张道长」<->「张道流」、「王道士」<->「王也」、「李队长」<->「李追远」、「老王」<->「王小明」）。
 *
 * 多层防误合策略：
 * 1. 精确解析「单姓/复姓 + 称谓」与「老/小/大/阿 + 姓氏」，绝不误把 3 字真名拆成称谓；
 * 2. 性别与年龄硬过滤（如「张道长(男)」绝不并入「张丽(女)」）；
 * 3. 同句互动否决（若上下文出现「张道长对张伟说 / 张道长和张伟」等，说明是两个不同的人，一票否决）；
 * 4. 直连同位语强证据优先（如「张道流道长」「道长张道流」「张道长名叫张道流」「贫道张道流」），即使同姓多人也可高置信直合并；
 * 5. 同姓唯一性别兼容真名直接合并；同姓多人且规则无法决断时，输出 ambiguousCandidates 交给端侧小模型二选一，绝不盲猜。
 */
object TitleAliasResolver {

    data class ParsedTitleAlias(
        val rawName: String,
        val surname: String,
        val title: String,
        val expectedGender: Gender,
        val expectedAgeGroup: AgeGroup,
        val isPrefixStyle: Boolean
    )

    data class RoleSnapshot(
        val name: String,
        val gender: Gender = Gender.UNKNOWN,
        val ageGroup: AgeGroup = AgeGroup.YOUNG,
        val dialogueCount: Int = 0,
        val totalCount: Int = 0,
        val contexts: List<String> = emptyList()
    )

    data class ResolutionResult(
        /** 高置信度自动合并映射：aliasName -> canonicalFullName */
        val autoMerges: Map<String, String>,
        /** 同姓多候选、需端侧小模型二次裁决的列表：aliasName -> 候选真名列表 */
        val ambiguousCandidates: Map<String, List<String>>
    )

    private val extraMultiCharTitles: Map<String, Pair<Gender, AgeGroup>> = mapOf(
        "道长" to (Gender.MALE to AgeGroup.MATURE),
        "道士" to (Gender.MALE to AgeGroup.YOUNG),
        "道人" to (Gender.MALE to AgeGroup.MATURE),
        "真人" to (Gender.MALE to AgeGroup.MATURE),
        "真君" to (Gender.MALE to AgeGroup.MATURE),
        "天师" to (Gender.MALE to AgeGroup.MATURE),
        "法师" to (Gender.MALE to AgeGroup.MATURE),
        "大师" to (Gender.MALE to AgeGroup.MATURE),
        "和尚" to (Gender.MALE to AgeGroup.YOUNG),
        "禅师" to (Gender.MALE to AgeGroup.ELDER),
        "居士" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "神父" to (Gender.MALE to AgeGroup.MATURE),
        "牧师" to (Gender.MALE to AgeGroup.MATURE),
        "师太" to (Gender.FEMALE to AgeGroup.ELDER),
        "仙子" to (Gender.FEMALE to AgeGroup.YOUNG),
        "道姑" to (Gender.FEMALE to AgeGroup.YOUNG),
        "警官" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "队长" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "主任" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "局长" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "院长" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "校长" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "经理" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "总裁" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "医生" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "大夫" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "教授" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "博士" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "律师" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "老师" to (Gender.UNKNOWN to AgeGroup.YOUNG),
        "先生" to (Gender.MALE to AgeGroup.YOUNG),
        "女士" to (Gender.FEMALE to AgeGroup.YOUNG),
        "小姐" to (Gender.FEMALE to AgeGroup.YOUNG),
        "姑娘" to (Gender.FEMALE to AgeGroup.YOUNG),
        "太太" to (Gender.FEMALE to AgeGroup.MATURE),
        "夫人" to (Gender.FEMALE to AgeGroup.MATURE),
        "老板" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "掌柜" to (Gender.MALE to AgeGroup.MATURE),
        "掌门" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "宗主" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "长老" to (Gender.UNKNOWN to AgeGroup.ELDER),
        "阁主" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "峰主" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "堂主" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "教主" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "前辈" to (Gender.UNKNOWN to AgeGroup.ELDER),
        "师傅" to (Gender.MALE to AgeGroup.MATURE),
        "师父" to (Gender.MALE to AgeGroup.MATURE),
        "师兄" to (Gender.MALE to AgeGroup.YOUNG),
        "师姐" to (Gender.FEMALE to AgeGroup.YOUNG),
        "师弟" to (Gender.MALE to AgeGroup.YOUNG),
        "师妹" to (Gender.FEMALE to AgeGroup.YOUNG),
        "将军" to (Gender.MALE to AgeGroup.MATURE),
        "大人" to (Gender.UNKNOWN to AgeGroup.MATURE),
        "公子" to (Gender.MALE to AgeGroup.YOUNG),
        "少爷" to (Gender.MALE to AgeGroup.YOUNG),
        "大爷" to (Gender.MALE to AgeGroup.ELDER),
        "老头" to (Gender.MALE to AgeGroup.ELDER),
        "老爷子" to (Gender.MALE to AgeGroup.ELDER),
        "大妈" to (Gender.FEMALE to AgeGroup.ELDER),
        "阿姨" to (Gender.FEMALE to AgeGroup.MATURE),
        "婆婆" to (Gender.FEMALE to AgeGroup.ELDER),
        "大叔" to (Gender.MALE to AgeGroup.MATURE),
        "大哥" to (Gender.MALE to AgeGroup.YOUNG),
        "大姐" to (Gender.FEMALE to AgeGroup.YOUNG)
    )

    private val singleCharTitles: Map<Char, Pair<Gender, AgeGroup>> = mapOf(
        '叔' to (Gender.MALE to AgeGroup.MATURE),
        '伯' to (Gender.MALE to AgeGroup.MATURE),
        '爷' to (Gender.MALE to AgeGroup.ELDER),
        '哥' to (Gender.MALE to AgeGroup.YOUNG),
        '兄' to (Gender.MALE to AgeGroup.YOUNG),
        '姐' to (Gender.FEMALE to AgeGroup.YOUNG),
        '妹' to (Gender.FEMALE to AgeGroup.YOUNG),
        '姨' to (Gender.FEMALE to AgeGroup.MATURE),
        '姑' to (Gender.FEMALE to AgeGroup.MATURE),
        '婆' to (Gender.FEMALE to AgeGroup.ELDER),
        '总' to (Gender.UNKNOWN to AgeGroup.MATURE),
        '工' to (Gender.UNKNOWN to AgeGroup.YOUNG),
        '老' to (Gender.MALE to AgeGroup.ELDER)
    )

    private val prefixModifiers: Map<Char, AgeGroup> = mapOf(
        '老' to AgeGroup.MATURE,
        '小' to AgeGroup.YOUNG,
        '大' to AgeGroup.YOUNG,
        '阿' to AgeGroup.YOUNG
    )

    /** 不可视为称谓合并目标的泛称/停用名 */
    private val genericNames = setOf(
        "旁白", "主角", "系统", "青年男", "中年男", "老年男", "男童",
        "青年女", "中年女", "老年女", "女童", "路人", "众人", "老道", "道长", "道士"
    )

    /**
     * 解析一个角色名是否为「姓氏+称谓」或「老/小/大/阿+姓氏」别名。
     * 若为正常真名（如「张道流」「王也」「杨间」），返回 null。
     */
    fun parseTitleAlias(name: String, auxModel: NerModelData): ParsedTitleAlias? {
        val clean = name.trim()
        if (clean.length !in 2..5 || clean in genericNames) return null

        val surnames = auxModel.commonSurnames.keys.mapNotNull { it.firstOrNull() }.toSet()
        val compounds = auxModel.compoundSurnames.toSet()

        // 1. 复姓 + 多字称谓（如「欧阳长老」「司马道长」）
        if (clean.length >= 4) {
            val prefix2 = clean.substring(0, 2)
            if (prefix2 in compounds) {
                val tail = clean.substring(2)
                lookupMultiTitle(tail, auxModel)?.let { (g, age) ->
                    return ParsedTitleAlias(clean, prefix2, tail, g, age, isPrefixStyle = false)
                }
            }
        }

        // 2. 复姓 + 单字称谓（如「欧阳叔」「司马总」）
        if (clean.length == 3) {
            val prefix2 = clean.substring(0, 2)
            if (prefix2 in compounds) {
                singleCharTitles[clean[2]]?.let { (g, age) ->
                    return ParsedTitleAlias(clean, prefix2, clean[2].toString(), g, age, isPrefixStyle = false)
                }
            }
        }

        // 3. 单姓 + 多字称谓（如「张道长」「王道士」「李队长」「陈先生」）
        if (clean.length in 3..4 && clean[0] in surnames) {
            val tail = clean.substring(1)
            lookupMultiTitle(tail, auxModel)?.let { (g, age) ->
                return ParsedTitleAlias(clean, clean[0].toString(), tail, g, age, isPrefixStyle = false)
            }
        }

        // 4. 单姓 + 单字称谓（如「秦叔」「林总」「罗工」「张老」）
        if (clean.length == 2 && clean[0] in surnames) {
            singleCharTitles[clean[1]]?.let { (g, age) ->
                return ParsedTitleAlias(clean, clean[0].toString(), clean[1].toString(), g, age, isPrefixStyle = false)
            }
        }

        // 5. 前缀修饰 + 单姓（如「老王」「小杨」「大刘」「阿陈」）
        if (clean.length == 2 && clean[0] in prefixModifiers && clean[1] in surnames) {
            val age = prefixModifiers[clean[0]] ?: AgeGroup.YOUNG
            return ParsedTitleAlias(
                rawName = clean,
                surname = clean[1].toString(),
                title = clean[0].toString(),
                expectedGender = Gender.UNKNOWN,
                expectedAgeGroup = age,
                isPrefixStyle = true
            )
        }

        return null
    }

    /**
     * 判断一个名字是否为可接收称谓归并的「真实人名」（如「张道流」「王也」「杨间」「欧阳雪」）。
     */
    fun isRealFullName(name: String, auxModel: NerModelData): Boolean {
        val clean = name.trim()
        if (clean.length !in 2..4 || clean in genericNames) return false
        if (parseTitleAlias(clean, auxModel) != null) return false
        if (clean in auxModel.stopwords) return false
        val surname = extractSurname(clean, auxModel) ?: return false
        val givenLen = clean.length - surname.length
        return givenLen in 1..2
    }

    /** 提取真实人名的姓氏（优先匹配 2 字复姓，其次 1 字单姓） */
    fun extractSurname(name: String, auxModel: NerModelData): String? {
        val clean = name.trim()
        if (clean.length < 2) return null
        if (clean.length >= 3) {
            val two = clean.substring(0, 2)
            if (two in auxModel.compoundSurnames) return two
        }
        if (clean[0].toString() in auxModel.commonSurnames) {
            return clean[0].toString()
        }
        return null
    }

    /**
     * 批量解析称谓别名与真实人名的对应关系。
     */
    fun resolveAliases(
        roles: List<RoleSnapshot>,
        auxModel: NerModelData
    ): ResolutionResult {
        if (roles.size < 2) return ResolutionResult(emptyMap(), emptyMap())

        val realNamesBySurname = HashMap<String, MutableList<RoleSnapshot>>()
        val parsedAliases = ArrayList<Pair<RoleSnapshot, ParsedTitleAlias>>()

        for (role in roles) {
            val parsed = parseTitleAlias(role.name, auxModel)
            if (parsed != null) {
                parsedAliases.add(role to parsed)
            } else if (isRealFullName(role.name, auxModel)) {
                val surname = extractSurname(role.name, auxModel) ?: continue
                realNamesBySurname.getOrPut(surname) { ArrayList() }.add(role)
            }
        }

        if (parsedAliases.isEmpty() || realNamesBySurname.isEmpty()) {
            return ResolutionResult(emptyMap(), emptyMap())
        }

        val allContexts = roles.flatMap { it.contexts }
        val autoMerges = LinkedHashMap<String, String>()
        val ambiguous = LinkedHashMap<String, List<String>>()

        for ((aliasRole, parsed) in parsedAliases) {
            val sameSurname = realNamesBySurname[parsed.surname] ?: continue
            val aliasGender = if (parsed.expectedGender != Gender.UNKNOWN) parsed.expectedGender else aliasRole.gender

            // 1. 性别与年龄兼容过滤 + 同句互动一票否决
            val compatible = sameSurname.filter { cand ->
                isGenderCompatible(aliasGender, cand.gender) &&
                    isAgeCompatible(parsed.expectedAgeGroup, cand.ageGroup) &&
                    !hasMutualInteraction(aliasRole.name, cand.name, aliasRole.contexts + cand.contexts)
            }
            if (compatible.isEmpty()) continue

            // 2. 直连同位语/身份自报强证据（如「张道流道长」「道长张道流」「张道长名叫张道流」「贫道张道流」）
            val strongHits = compatible.filter { cand ->
                hasDirectIdentityEvidence(aliasRole.name, cand.name, parsed.title, allContexts)
            }
            if (strongHits.size == 1) {
                autoMerges[aliasRole.name] = strongHits.first().name
                continue
            }

            // 3. 过滤后全书同姓且性别兼容的真名唯一 -> 直接自动归并
            if (compatible.size == 1) {
                autoMerges[aliasRole.name] = compatible.first().name
                continue
            }

            // 4. 多候选同姓真名：检查无互动的同段共现证据
            val cooccurHits = compatible.filter { cand ->
                val combined = aliasRole.contexts + cand.contexts
                combined.any { ctx -> ctx.contains(aliasRole.name) && ctx.contains(cand.name) }
            }
            if (cooccurHits.size == 1) {
                autoMerges[aliasRole.name] = cooccurHits.first().name
                continue
            }

            // 5. 仍有多个同姓候选且无法决断 -> 绝不盲猜，交给端侧小模型二次裁决
            ambiguous[aliasRole.name] = compatible
                .sortedByDescending { it.dialogueCount * 3 + it.totalCount }
                .take(4)
                .map { it.name }
        }

        return ResolutionResult(autoMerges, ambiguous)
    }

    /**
     * 检测两称呼之间是否存在明确同句对话/并列互动（若存在说明绝非同一人）。
     */
    fun hasMutualInteraction(nameA: String, nameB: String, contexts: List<String>): Boolean {
        if (nameA == nameB || contexts.isEmpty()) return false
        val patterns = listOf(
            "${nameA}对${nameB}", "${nameB}对${nameA}",
            "${nameA}向${nameB}", "${nameB}向${nameA}",
            "${nameA}朝${nameB}", "${nameB}朝${nameA}",
            "${nameA}问${nameB}", "${nameB}问${nameA}",
            "${nameA}和${nameB}", "${nameB}和${nameA}",
            "${nameA}与${nameB}", "${nameB}与${nameA}",
            "${nameA}跟${nameB}", "${nameB}跟${nameA}",
            "${nameA}看着${nameB}", "${nameB}看着${nameA}",
            "${nameA}望向${nameB}", "${nameB}望向${nameA}",
            "${nameA}拍了拍${nameB}", "${nameB}拍了拍${nameA}"
        )
        return contexts.any { ctx ->
            ctx.contains(nameA) && ctx.contains(nameB) && patterns.any { p -> ctx.contains(p) }
        }
    }

    /**
     * 检测上下文中是否出现直连同位语或身份揭示（如「张道流道长」「道长张道流」「张道长名叫张道流」「贫道张道流」）。
     */
    fun hasDirectIdentityEvidence(
        aliasName: String,
        fullName: String,
        title: String,
        contexts: List<String>
    ): Boolean {
        if (contexts.isEmpty()) return false
        val directTokens = buildList {
            if (title.length >= 2) {
                add("$fullName$title")         // 张道流道长 / 王也道士
                add("$title$fullName")         // 道长张道流 / 道士王也
                add("${title}名叫$fullName")
                add("${title}本名$fullName")
                add("${title}便是$fullName")
                add("${title}就是$fullName")
            }
            add("$aliasName$fullName")         // 张道长张道流
            add("$fullName$aliasName")
            add("${aliasName}名叫$fullName")
            add("${aliasName}本名$fullName")
            add("${aliasName}原名$fullName")
            add("${aliasName}全名$fullName")
            add("${aliasName}就是$fullName")
            add("${aliasName}便是$fullName")
            add("${aliasName}正是$fullName")
            add("${aliasName}，名$fullName")
            add("${aliasName}叫$fullName")
            if (title in setOf("道长", "道士", "道人", "真人", "真君", "天师")) {
                add("贫道$fullName")
                add("老道$fullName")
                add("小道$fullName")
            }
            if (title in setOf("和尚", "大师", "禅师", "法师")) {
                add("贫僧$fullName")
                add("老衲$fullName")
            }
        }
        return contexts.any { ctx -> directTokens.any { token -> ctx.contains(token) } }
    }

    fun isGenderCompatible(a: Gender, b: Gender): Boolean {
        if (a == Gender.UNKNOWN || b == Gender.UNKNOWN) return true
        return a == b
    }

    private fun isAgeCompatible(titleAge: AgeGroup, candidateAge: AgeGroup): Boolean {
        if (titleAge == AgeGroup.ELDER && candidateAge == AgeGroup.CHILD) return false
        if (titleAge == AgeGroup.CHILD && candidateAge == AgeGroup.ELDER) return false
        return true
    }

    private fun lookupMultiTitle(tail: String, auxModel: NerModelData): Pair<Gender, AgeGroup>? {
        extraMultiCharTitles[tail]?.let { return it }
        val meta = auxModel.titles[tail] ?: return null
        if (tail.length < 2) return null
        val gender = runCatching { Gender.valueOf(meta.gender.uppercase()) }.getOrDefault(Gender.UNKNOWN)
        val age = runCatching { AgeGroup.valueOf(meta.ageGroup.uppercase()) }.getOrDefault(AgeGroup.YOUNG)
        return gender to age
    }
}
