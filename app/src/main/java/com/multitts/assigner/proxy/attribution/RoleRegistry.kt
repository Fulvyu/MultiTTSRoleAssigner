package com.multitts.assigner.proxy.attribution

import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.compat.AgeGroup
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.RoleEntry
import com.multitts.assigner.proxy.compat.RolesZipCodec
import com.multitts.assigner.proxy.compat.SpecialRoles
import com.multitts.assigner.proxy.compat.VoicePool
import com.multitts.assigner.proxy.compat.VoiceSpeaker
import java.util.concurrent.ConcurrentHashMap

/**
 * 动态角色与音色映射注册表：
 *   1. 优先严格匹配并保留书库分析结果或外部导入 `roles.zip` 中的角色与配音；
 *   2. 遇到未收录的新角色时，根据姓名特征/语境推断性别与年龄段，并从已启用音色池稳定分配专属音色；
 *   3. 支持特殊固定角色（旁白、第一人称“我”、系统提示）、黑名单误判词过滤、全书原子替换及实时纠错回写。
 */
class RoleRegistry(
    private val modelData: NerModelData,
    initialVoices: List<VoiceSpeaker> = emptyList(),
    initialRoles: List<RoleEntry> = emptyList()
) {
    private val voiceMap = LinkedHashMap<String, VoiceSpeaker>()
    private val voiceBySpeakerCode = LinkedHashMap<String, VoiceSpeaker>()
    private var selectableVoiceIds: Set<String>? = null
    private val bookRoles = ConcurrentHashMap<String, LinkedHashMap<String, RoleEntry>>()
    private val aliasLookup = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()
    private val blacklistedWords = ConcurrentHashMap.newKeySet<String>()
    private val maleRegexChars = modelData.maleRegexChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val femaleRegexChars = modelData.femaleRegexChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val maleNameChars = modelData.maleNameChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val femaleNameChars = modelData.femaleNameChars.mapNotNull { it.firstOrNull() }.toHashSet()

    @Volatile
    var defaultVoiceSourceScope: VoiceSourceScope = VoiceSourceScope.ALL

    var onRolePersisted: ((RoleEntry) -> Unit)? = null
    var onBlacklistAdded: ((String) -> Unit)? = null

    init {
        setVoices(initialVoices)
        importRoles(initialRoles)
    }

    /**
     * 更新可用音色全集：
     * @param voices 全量音色（含旁白音色，确保 findVoice 能正常解析旁白/主角/系统/手动指定音色）；
     * @param selectableIds 允许自动为新角色抽选的音色 ID 集合；传 null 时默认除旁白和重复低质外全部可选。
     */
    @Synchronized
    fun setVoices(voices: List<VoiceSpeaker>, selectableIds: Set<String>? = null) {
        voiceMap.clear()
        voiceBySpeakerCode.clear()
        for (v in voices) {
            voiceMap[v.id] = v
            if (v.speakerCode.isNotBlank()) voiceBySpeakerCode[v.speakerCode] = v
        }
        selectableVoiceIds = selectableIds
    }

    @Synchronized
    fun getAllVoices(): List<VoiceSpeaker> = voiceMap.values.toList()

    @Synchronized
    fun findVoice(idOrCode: String): VoiceSpeaker? {
        return voiceMap[idOrCode] ?: voiceBySpeakerCode[idOrCode]
    }

    @Synchronized
    fun importRoles(roles: List<RoleEntry>, defaultGroup: String? = null) {
        for (r in roles) {
            val group = defaultGroup?.takeIf { it.isNotBlank() } ?: r.group.ifBlank { "默认小说" }
            val normalized = r.copy(group = group)
            val map = bookRoles.getOrPut(group) { LinkedHashMap() }
            map[normalized.name] = normalized
            rebuildAliasIndex(group)
        }
    }

    /**
     * 原子替换指定书籍的角色表（用于从 Room 书库同步最新状态，不触发回写避免死循环）。
     */
    @Synchronized
    fun replaceBookRoles(bookGroup: String, roles: List<RoleEntry>) {
        val group = bookGroup.ifBlank { "默认小说" }
        val map = LinkedHashMap<String, RoleEntry>(roles.size)
        for (r in roles) {
            val normalized = r.copy(group = group)
            map[normalized.name] = normalized
        }
        bookRoles[group] = map
        rebuildAliasIndex(group)
    }

    @Synchronized
    fun removeBookGroup(bookGroup: String) {
        bookRoles.remove(bookGroup)
        aliasLookup.remove(bookGroup)
    }

    @Synchronized
    fun setBlacklist(words: Collection<String>) {
        blacklistedWords.clear()
        blacklistedWords.addAll(words.map { it.trim() }.filter { it.isNotEmpty() })
    }

    fun isBlacklisted(name: String): Boolean = name.trim() in blacklistedWords

    @Synchronized
    fun addBlacklistWord(word: String, bookGroup: String? = null) {
        val clean = word.trim()
        if (clean.isEmpty()) return
        blacklistedWords.add(clean)
        if (bookGroup != null) {
            bookRoles[bookGroup]?.remove(clean)
            rebuildAliasIndex(bookGroup)
        } else {
            bookRoles.values.forEach { it.remove(clean) }
            bookRoles.keys.forEach { rebuildAliasIndex(it) }
        }
        onBlacklistAdded?.invoke(clean)
    }

    /** 将一个识别词规范化为角色主名（匹配书库别名或导入角色的正则别名） */
    @Synchronized
    fun canonicalizeName(bookGroup: String, rawName: String): String {
        val clean = rawName.trim()
        if (clean.isEmpty()) return clean
        val idx = aliasLookup[bookGroup]
        if (idx != null && idx.containsKey(clean)) {
            return idx[clean]!!
        }
        // 尝试从全局其他组查找别名兜底
        for (gMap in aliasLookup.values) {
            val hit = gMap[clean]
            if (hit != null) return hit
        }
        return clean
    }

    /** 返回当前书组中的所有已登记角色 */
    @Synchronized
    fun getRolesForBook(bookGroup: String): List<RoleEntry> {
        return bookRoles[bookGroup]?.values?.toList().orEmpty()
    }

    @Synchronized
    fun getAllRoles(): List<RoleEntry> {
        return bookRoles.values.flatMap { it.values }
    }

    @Synchronized
    fun getKnownNamesForBook(bookGroup: String): Set<String> {
        val out = LinkedHashSet<String>()
        bookRoles[bookGroup]?.values?.forEach { out.addAll(it.allSortedNames()) }
        return out
    }

    /** 解析角色对应的音色 ID 与显示名，若未分配则按性别/年龄从用户已审核音色库自动稳定分配并避开近场撞音 */
    @Synchronized
    fun resolveOrAssignVoice(
        bookGroup: String,
        speakerKey: String,
        settings: ProxySettings,
        hintContext: String = "",
        genderHint: Gender = Gender.UNKNOWN,
        nearbyUsedVoiceIds: Set<String> = emptySet()
    ): ResolvedVoice {
        when (speakerKey) {
            SpecialRoles.NARRATOR_KEY -> {
                val v = findVoice(settings.narratorSpeakerId) ?: pickFallbackVoice(Gender.MALE)
                return ResolvedVoice(
                    speakerKey = speakerKey,
                    displayName = SpecialRoles.NARRATOR_NAME,
                    voiceId = v?.id ?: settings.narratorSpeakerId,
                    voiceCode = v?.effectiveVoiceKey() ?: settings.narratorSpeakerId,
                    voiceDisplayName = v?.speakerName ?: settings.narratorSpeakerId,
                    gender = v?.gender ?: Gender.MALE
                )
            }
            SpecialRoles.PASSERBY_KEY -> {
                val groupMap = bookRoles.getOrPut(bookGroup) { LinkedHashMap() }
                val g = if (genderHint != Gender.UNKNOWN) genderHint else inferGender("路人", hintContext)
                val bucket = findImportedPasserbyBucket(groupMap, g, AgeGroup.UNKNOWN)
                val v = bucket?.let { findVoice(it.speakerId) }
                    ?: findVoice(if (g == Gender.FEMALE) settings.defaultFemaleSpeakerId else settings.defaultMaleSpeakerId)
                    ?: pickFallbackVoice(if (g == Gender.FEMALE) Gender.FEMALE else Gender.MALE)
                return ResolvedVoice(
                    speakerKey = speakerKey,
                    displayName = SpecialRoles.PASSERBY_NAME,
                    voiceId = v?.id ?: bucket?.speakerId ?: if (g == Gender.FEMALE) settings.defaultFemaleSpeakerId else settings.defaultMaleSpeakerId,
                    voiceCode = v?.effectiveVoiceKey() ?: bucket?.speakerId ?: settings.defaultMaleSpeakerId,
                    voiceDisplayName = v?.speakerName ?: bucket?.speakerName ?: "通用路人",
                    gender = v?.gender ?: g
                )
            }
            SpecialRoles.PROTAGONIST_KEY -> {
                val v = findVoice(settings.protagonistSpeakerId) ?: pickFallbackVoice(Gender.MALE)
                return ResolvedVoice(
                    speakerKey = speakerKey,
                    displayName = SpecialRoles.PROTAGONIST_NAME,
                    voiceId = v?.id ?: settings.protagonistSpeakerId,
                    voiceCode = v?.effectiveVoiceKey() ?: settings.protagonistSpeakerId,
                    voiceDisplayName = v?.speakerName ?: settings.protagonistSpeakerId,
                    gender = v?.gender ?: Gender.MALE
                )
            }
            SpecialRoles.SYSTEM_KEY -> {
                val v = findVoice(settings.systemSpeakerId) ?: pickFallbackVoice(Gender.FEMALE)
                return ResolvedVoice(
                    speakerKey = speakerKey,
                    displayName = SpecialRoles.SYSTEM_NAME,
                    voiceId = v?.id ?: settings.systemSpeakerId,
                    voiceCode = v?.effectiveVoiceKey() ?: settings.systemSpeakerId,
                    voiceDisplayName = v?.speakerName ?: settings.systemSpeakerId,
                    gender = v?.gender ?: Gender.FEMALE
                )
            }
        }

        val canonical = canonicalizeName(bookGroup, speakerKey)
        val groupMap = bookRoles.getOrPut(bookGroup) { LinkedHashMap() }
        val existing = groupMap[canonical] ?: findInOtherGroups(canonical)

        if (existing != null && existing.speakerId.isNotBlank()) {
            val v = findVoice(existing.speakerId)
            val resolvedGender = if (existing.gender != Gender.UNKNOWN) existing.gender else (v?.gender ?: Gender.UNKNOWN)
            val updated = existing.copy(
                group = bookGroup,
                gender = resolvedGender,
                dialogueCount = existing.dialogueCount + 1
            )
            groupMap[canonical] = updated
            return ResolvedVoice(
                speakerKey = canonical,
                displayName = canonical,
                voiceId = v?.id ?: existing.speakerId,
                voiceCode = v?.effectiveVoiceKey() ?: existing.speakerId,
                voiceDisplayName = existing.speakerName.ifBlank { v?.speakerName ?: existing.speakerId },
                gender = resolvedGender
            )
        }

        // 未收录的新角色：先检查能否与本书已有角色做双向「称谓 <-> 真名」自动同音色归并（如 张道长 <-> 张道流）
        val inferredGender = when {
            existing != null && existing.gender != Gender.UNKNOWN -> existing.gender
            genderHint != Gender.UNKNOWN -> genderHint
            else -> inferGender(canonical, hintContext)
        }
        val inferredAge = existing?.ageGroup?.takeIf { it != AgeGroup.UNKNOWN } ?: inferAge(canonical, hintContext)

        tryUnifyTitleAliasLive(
            bookGroup = bookGroup,
            canonical = canonical,
            inferredGender = inferredGender,
            hintContext = hintContext,
            groupMap = groupMap
        )?.let { unified ->
            return unified
        }

        // 优先从用户已审核/手工分组的音色库中挑选同池未占用音色，避免把所有新角色一股脑塞进单个路人桶；
        // 仅当目标池已全部用完时，再回落复用通用路人桶或避开近场 5000 字已用音色进行复用。
        val unusedCuratedVoice = pickVoiceForCharacter(
            bookGroup = bookGroup,
            name = canonical,
            gender = inferredGender,
            age = inferredAge,
            settings = settings,
            nearbyUsedVoiceIds = nearbyUsedVoiceIds,
            requireUnused = true
        )
        val bucketSpeaker = if (unusedCuratedVoice == null) {
            findImportedPasserbyBucket(groupMap, inferredGender, inferredAge)
        } else {
            null
        }
        val chosenVoice = unusedCuratedVoice
            ?: bucketSpeaker?.let { findVoice(it.speakerId) }
            ?: pickVoiceForCharacter(
                bookGroup = bookGroup,
                name = canonical,
                gender = inferredGender,
                age = inferredAge,
                settings = settings,
                nearbyUsedVoiceIds = nearbyUsedVoiceIds,
                requireUnused = false
            )

        val resolvedSpeakerId = chosenVoice?.id
            ?: bucketSpeaker?.speakerId
            ?: if (inferredGender == Gender.FEMALE) settings.defaultFemaleSpeakerId else settings.defaultMaleSpeakerId
        val resolvedSpeakerCode = chosenVoice?.effectiveVoiceKey()
            ?: bucketSpeaker?.speakerId
            ?: resolvedSpeakerId
        val resolvedSpeakerName = chosenVoice?.speakerName
            ?: bucketSpeaker?.speakerName?.takeIf { it.isNotBlank() }
            ?: "自动分配"

        val newEntry = RoleEntry(
            name = canonical,
            group = bookGroup,
            aliases = existing?.aliases ?: emptyList(),
            speakerId = resolvedSpeakerId,
            speakerName = resolvedSpeakerName,
            gender = inferredGender,
            ageGroup = inferredAge,
            activate = true,
            isLocked = false,
            isDynamic = true,
            dialogueCount = (existing?.dialogueCount ?: 0) + 1
        )
        groupMap[canonical] = newEntry
        rebuildAliasIndex(bookGroup)
        onRolePersisted?.invoke(newEntry)

        return ResolvedVoice(
            speakerKey = canonical,
            displayName = canonical,
            voiceId = chosenVoice?.id ?: newEntry.speakerId,
            voiceCode = resolvedSpeakerCode,
            voiceDisplayName = newEntry.speakerName,
            gender = inferredGender
        )
    }

    /**
     * 实时听书双向称谓归并：
     * - 方向 1：新出现「张道长」，书内已有唯一性别兼容同姓真名「张道流」-> 归入「张道流」别名，直接沿用其音色；
     * - 方向 2：新出现真名「张道流」，书内已有唯一性别兼容同姓动态称谓「张道长」-> 扶正「张道流」为主名并继承「张道长」音色，
     *   避免听书中途音色突变，同时自动合并为同一角色。
     */
    private fun tryUnifyTitleAliasLive(
        bookGroup: String,
        canonical: String,
        inferredGender: Gender,
        hintContext: String,
        groupMap: MutableMap<String, RoleEntry>
    ): ResolvedVoice? {
        if (canonical.startsWith("__") || groupMap.isEmpty()) return null
        val contexts = if (hintContext.isNotBlank()) listOf(hintContext) else emptyList()

        fun toEngineGender(g: Gender): com.multitts.assigner.data.model.Gender = when (g) {
            Gender.MALE -> com.multitts.assigner.data.model.Gender.MALE
            Gender.FEMALE -> com.multitts.assigner.data.model.Gender.FEMALE
            Gender.UNKNOWN -> com.multitts.assigner.data.model.Gender.UNKNOWN
        }

        val parsedAlias = com.multitts.assigner.engine.TitleAliasResolver.parseTitleAlias(canonical, modelData)
        if (parsedAlias != null) {
            val aliasEngGender = if (parsedAlias.expectedGender != com.multitts.assigner.data.model.Gender.UNKNOWN) {
                parsedAlias.expectedGender
            } else {
                toEngineGender(inferredGender)
            }
            val matches = groupMap.values.filter { entry ->
                entry.speakerId.isNotBlank() &&
                    entry.name != canonical &&
                    com.multitts.assigner.engine.TitleAliasResolver.isRealFullName(entry.name, modelData) &&
                    com.multitts.assigner.engine.TitleAliasResolver.extractSurname(entry.name, modelData) == parsedAlias.surname &&
                    com.multitts.assigner.engine.TitleAliasResolver.isGenderCompatible(aliasEngGender, toEngineGender(entry.gender)) &&
                    !com.multitts.assigner.engine.TitleAliasResolver.hasMutualInteraction(canonical, entry.name, contexts)
            }
            val target = matches.singleOrNull() ?: return null
            val mergedAliases = (target.aliases + canonical).distinct().filter { it != target.name }
            val updated = target.copy(
                aliases = mergedAliases,
                dialogueCount = target.dialogueCount + 1
            )
            groupMap[target.name] = updated
            rebuildAliasIndex(bookGroup)
            onRolePersisted?.invoke(updated)
            val v = findVoice(updated.speakerId)
            return ResolvedVoice(
                speakerKey = updated.name,
                displayName = updated.name,
                voiceId = v?.id ?: updated.speakerId,
                voiceCode = v?.effectiveVoiceKey() ?: updated.speakerId,
                voiceDisplayName = updated.speakerName.ifBlank { v?.speakerName ?: updated.speakerId },
                gender = updated.gender
            )
        }

        if (com.multitts.assigner.engine.TitleAliasResolver.isRealFullName(canonical, modelData)) {
            val surname = com.multitts.assigner.engine.TitleAliasResolver.extractSurname(canonical, modelData) ?: return null
            val fullEngGender = toEngineGender(inferredGender)
            val aliasMatches = groupMap.values.filter { entry ->
                entry.speakerId.isNotBlank() &&
                    entry.isDynamic &&
                    !entry.isLocked &&
                    entry.name != canonical &&
                    com.multitts.assigner.engine.TitleAliasResolver.parseTitleAlias(entry.name, modelData)?.let { p ->
                        val aliasG = if (p.expectedGender != com.multitts.assigner.data.model.Gender.UNKNOWN) p.expectedGender else toEngineGender(entry.gender)
                        p.surname == surname &&
                            com.multitts.assigner.engine.TitleAliasResolver.isGenderCompatible(aliasG, fullEngGender)
                    } == true &&
                    !com.multitts.assigner.engine.TitleAliasResolver.hasMutualInteraction(entry.name, canonical, contexts)
            }
            val aliasEntry = aliasMatches.singleOrNull() ?: return null
            groupMap.remove(aliasEntry.name)
            val mergedAliases = (aliasEntry.aliases + aliasEntry.name).distinct().filter { it != canonical }
            val promoted = aliasEntry.copy(
                name = canonical,
                aliases = mergedAliases,
                gender = if (inferredGender != Gender.UNKNOWN) inferredGender else aliasEntry.gender,
                dialogueCount = aliasEntry.dialogueCount + 1
            )
            groupMap[canonical] = promoted
            rebuildAliasIndex(bookGroup)
            onRolePersisted?.invoke(promoted)
            val v = findVoice(promoted.speakerId)
            return ResolvedVoice(
                speakerKey = promoted.name,
                displayName = promoted.name,
                voiceId = v?.id ?: promoted.speakerId,
                voiceCode = v?.effectiveVoiceKey() ?: promoted.speakerId,
                voiceDisplayName = promoted.speakerName.ifBlank { v?.speakerName ?: promoted.speakerId },
                gender = promoted.gender
            )
        }
        return null
    }

    private fun findImportedPasserbyBucket(
        groupMap: Map<String, RoleEntry>,
        gender: Gender,
        age: AgeGroup
    ): RoleEntry? {
        val candidates = when (gender to age) {
            Gender.FEMALE to AgeGroup.CHILD -> listOf("女童", "青年女")
            Gender.FEMALE to AgeGroup.OLD -> listOf("老年女", "中年女", "青年女")
            Gender.FEMALE to AgeGroup.MIDDLE -> listOf("中年女", "青年女")
            Gender.FEMALE to AgeGroup.YOUTH, Gender.FEMALE to AgeGroup.UNKNOWN -> listOf("青年女", "女童")
            Gender.MALE to AgeGroup.CHILD -> listOf("男童", "青年男")
            Gender.MALE to AgeGroup.OLD -> listOf("老年男", "中年男", "青年男")
            Gender.MALE to AgeGroup.MIDDLE -> listOf("中年男", "青年男")
            else -> listOf("青年男", "中年男")
        }
        for (title in candidates) {
            val hit = groupMap[title]
            if (hit != null && hit.speakerId.isNotBlank() && !hit.isDynamic) {
                return hit
            }
        }
        return null
    }

    /** 人工纠错：为角色锁死指定音色 */
    @Synchronized
    fun lockRoleVoice(bookGroup: String, roleName: String, voice: VoiceSpeaker) {
        val canonical = canonicalizeName(bookGroup, roleName)
        val map = bookRoles.getOrPut(bookGroup) { LinkedHashMap() }
        val prev = map[canonical] ?: RoleEntry(name = canonical, group = bookGroup, isDynamic = true)
        val updated = prev.copy(
            speakerId = voice.id,
            speakerName = voice.speakerName,
            gender = voice.gender,
            isLocked = true
        )
        map[canonical] = updated
        rebuildAliasIndex(bookGroup)
        onRolePersisted?.invoke(updated)
    }

    /** 单角色重分更新：仅替换音色，保留角色原有性别、年龄段与锁定状态 */
    @Synchronized
    fun updateRoleVoicePreservingLock(
        bookGroup: String,
        roleName: String,
        voice: VoiceSpeaker,
        persistToDb: Boolean = true
    ) {
        val canonical = canonicalizeName(bookGroup, roleName)
        val map = bookRoles.getOrPut(bookGroup) { LinkedHashMap() }
        val prev = map[canonical] ?: RoleEntry(name = canonical, group = bookGroup, isDynamic = true)
        val updated = prev.copy(
            speakerId = voice.id,
            speakerName = voice.speakerName
        )
        map[canonical] = updated
        rebuildAliasIndex(bookGroup)
        if (persistToDb) {
            onRolePersisted?.invoke(updated)
        }
    }

    /** 查找角色对应的零宽隐形锚点标签（与 RolesZipCodec.buildAnchorCompatPair 下标一一对应） */
    @Synchronized
    fun findAnchorTagForSpeaker(bookGroup: String, speakerKey: String): String? {
        if (speakerKey == SpecialRoles.NARRATOR_KEY) return null
        val canonical = if (speakerKey.startsWith("__")) speakerKey else canonicalizeName(bookGroup, speakerKey)
        val roles = getRolesForBook(bookGroup).filter { it.speakerId.isNotBlank() && it.name.isNotBlank() }
        val idx = roles.indexOfFirst { it.name == canonical }
        return if (idx >= 0) RolesZipCodec.anchorTagForIndex(idx + 1) else null
    }

    /** 人工纠错：将 wrongName 合并为 targetRoleName 的别名 */
    @Synchronized
    fun mergeAlias(bookGroup: String, wrongName: String, targetRoleName: String, settings: ProxySettings) {
        val target = canonicalizeName(bookGroup, targetRoleName)
        val map = bookRoles.getOrPut(bookGroup) { LinkedHashMap() }
        val wrongEntry = map.remove(wrongName)
        val base = map[target] ?: RoleEntry(
            name = target,
            group = bookGroup,
            speakerId = wrongEntry?.speakerId ?: "",
            speakerName = wrongEntry?.speakerName ?: "",
            gender = inferGender(target, ""),
            isDynamic = true
        )
        val mergedAliases = (base.aliases + wrongName + (wrongEntry?.aliases ?: emptyList()))
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != target }
            .distinct()
        val updated = base.copy(aliases = mergedAliases)
        map[target] = updated
        rebuildAliasIndex(bookGroup)
        if (updated.speakerId.isBlank()) {
            resolveOrAssignVoice(bookGroup, target, settings)
        } else {
            onRolePersisted?.invoke(updated)
        }
    }

    @Synchronized
    fun inferGenderForName(bookGroup: String, name: String, context: String = ""): Gender {
        val canonical = canonicalizeName(bookGroup, name)
        val entry = bookRoles[bookGroup]?.get(canonical) ?: findInOtherGroups(canonical)
        if (entry != null && entry.gender != Gender.UNKNOWN) return entry.gender
        return inferGender(canonical, context)
    }

    /** 查询书库是否显式存在某角色且非动态龙套（供 <<角色名>> 标注选择用真名或通用路人桶） */
    @Synchronized
    fun findExplicitBookRole(bookGroup: String, speakerKey: String): RoleEntry? {
        val canonical = canonicalizeName(bookGroup, speakerKey)
        val entry = bookRoles[bookGroup]?.get(canonical) ?: return null
        return if (!entry.isDynamic) entry else null
    }

    /** 推断角色年龄段（供动态角色回落通用路人桶时选用） */
    @Synchronized
    fun inferAgeGroupForName(bookGroup: String, name: String, context: String = ""): AgeGroup {
        val canonical = canonicalizeName(bookGroup, name)
        val entry = bookRoles[bookGroup]?.get(canonical) ?: findInOtherGroups(canonical)
        if (entry != null && entry.ageGroup != AgeGroup.UNKNOWN) return entry.ageGroup
        return inferAge(canonical, context)
    }

    /** 导出标准 MultiTTS `roles.zip` 字节 */
    @Synchronized
    fun exportRolesZipBytes(bookGroup: String): ByteArray {
        val roles = getRolesForBook(bookGroup)
        return RolesZipCodec.buildRolesZipBytes(bookGroup, roles, includeMasterCast = true)
    }

    private fun findInOtherGroups(name: String): RoleEntry? {
        return bookRoles.values.firstNotNullOfOrNull { it[name] }
    }

    private fun rebuildAliasIndex(bookGroup: String) {
        val map = bookRoles[bookGroup] ?: return
        val idx = ConcurrentHashMap<String, String>()
        for (entry in map.values) {
            idx[entry.name] = entry.name
            for (alias in entry.aliases) {
                if (alias.isNotBlank()) idx[alias] = entry.name
            }
        }
        aliasLookup[bookGroup] = idx
    }

    private fun pickVoiceForCharacter(
        bookGroup: String,
        name: String,
        gender: Gender,
        age: AgeGroup,
        settings: ProxySettings,
        nearbyUsedVoiceIds: Set<String> = emptySet(),
        requireUnused: Boolean = false
    ): VoiceSpeaker? {
        val usedIds = bookRoles[bookGroup]?.values?.map { it.speakerId }?.toHashSet().orEmpty()
        val reservedIds = setOf(
            findVoice(settings.narratorSpeakerId)?.id ?: settings.narratorSpeakerId,
            findVoice(settings.narratorSpeakerId)?.effectiveVoiceKey() ?: settings.narratorSpeakerId,
            findVoice(settings.protagonistSpeakerId)?.id ?: settings.protagonistSpeakerId,
            findVoice(settings.protagonistSpeakerId)?.effectiveVoiceKey() ?: settings.protagonistSpeakerId,
            findVoice(settings.systemSpeakerId)?.id ?: settings.systemSpeakerId,
            findVoice(settings.systemSpeakerId)?.effectiveVoiceKey() ?: settings.systemSpeakerId
        )

        val targetPools = when (gender to age) {
            Gender.FEMALE to AgeGroup.CHILD -> listOf(VoicePool.GIRL_FEMALE, VoicePool.YOUNG_FEMALE)
            Gender.FEMALE to AgeGroup.OLD -> listOf(VoicePool.ELDER_FEMALE, VoicePool.MATURE_FEMALE, VoicePool.YOUNG_FEMALE)
            Gender.FEMALE to AgeGroup.MIDDLE -> listOf(VoicePool.MATURE_FEMALE, VoicePool.YOUNG_FEMALE)
            Gender.FEMALE to AgeGroup.YOUTH, Gender.FEMALE to AgeGroup.UNKNOWN -> listOf(VoicePool.YOUNG_FEMALE, VoicePool.GIRL_FEMALE, VoicePool.MATURE_FEMALE)
            Gender.MALE to AgeGroup.CHILD -> listOf(VoicePool.BOY_MALE, VoicePool.YOUNG_MALE)
            Gender.MALE to AgeGroup.OLD -> listOf(VoicePool.ELDER_MALE, VoicePool.MATURE_MALE, VoicePool.YOUNG_MALE)
            Gender.MALE to AgeGroup.MIDDLE -> listOf(VoicePool.MATURE_MALE, VoicePool.YOUNG_MALE)
            else -> listOf(VoicePool.YOUNG_MALE, VoicePool.MATURE_MALE, VoicePool.BOY_MALE)
        }

        val allowedIds = selectableVoiceIds
        val baseList = if (allowedIds != null) {
            voiceMap.values.filter { it.id in allowedIds }
        } else {
            voiceMap.values.filter { !it.isNarrator && !it.isDuplicateLowQuality }
        }
        val all = baseList.filter { v ->
            when (defaultVoiceSourceScope) {
                VoiceSourceScope.ALL -> true
                VoiceSourceScope.OFFLINE_ONLY -> !v.isOnline
                VoiceSourceScope.ONLINE_ONLY -> v.isOnline
            }
        }.ifEmpty {
            baseList.ifEmpty { voiceMap.values.filter { !it.isNarrator && !it.isDuplicateLowQuality } }
        }

        for (pool in targetPools) {
            val unusedInPool = all.filter {
                it.pool == pool &&
                    it.effectiveVoiceKey() !in usedIds &&
                    it.effectiveVoiceKey() !in reservedIds &&
                    it.id !in usedIds &&
                    it.id !in reservedIds
            }.sortedByDescending { it.naturalnessScore }
            if (unusedInPool.isNotEmpty()) {
                return unusedInPool.first()
            }
        }
        if (requireUnused) return null

        // 若音色已用满，优先在同池/同性别中避开近 5000 字活跃角色的音色，防止同场对话撞音
        for (pool in targetPools) {
            val nonCollidingInPool = all.filter {
                it.pool == pool &&
                    it.effectiveVoiceKey() !in reservedIds &&
                    it.id !in reservedIds &&
                    it.effectiveVoiceKey() !in nearbyUsedVoiceIds &&
                    it.id !in nearbyUsedVoiceIds
            }.sortedByDescending { it.naturalnessScore }
            if (nonCollidingInPool.isNotEmpty()) {
                val idx = (name.hashCode() and 0x7FFFFFFF) % minOf(nonCollidingInPool.size, 6)
                return nonCollidingInPool[idx]
            }
        }

        val sameGender = all.filter {
            it.gender == (if (gender == Gender.UNKNOWN) Gender.MALE else gender) &&
                it.effectiveVoiceKey() !in reservedIds &&
                it.id !in reservedIds
        }.sortedByDescending { it.naturalnessScore }
        val nonCollidingGender = sameGender.filter {
            it.effectiveVoiceKey() !in nearbyUsedVoiceIds && it.id !in nearbyUsedVoiceIds
        }.ifEmpty { sameGender }
        if (nonCollidingGender.isNotEmpty()) {
            val idx = (name.hashCode() and 0x7FFFFFFF) % minOf(nonCollidingGender.size, 8)
            return nonCollidingGender[idx]
        }
        return pickFallbackVoice(gender)
    }

    private fun pickFallbackVoice(gender: Gender): VoiceSpeaker? {
        val target = if (gender == Gender.FEMALE) Gender.FEMALE else Gender.MALE
        return voiceMap.values
            .filter { it.gender == target && !it.isDuplicateLowQuality }
            .maxByOrNull { it.naturalnessScore }
            ?: voiceMap.values.firstOrNull()
    }

    fun inferGender(name: String, context: String): Gender {
        // 严格剔除引号内的对白内容，防止角色台词中提及第三方“他/她”污染说话人自身性别推断
        val narrationOnly = stripQuotedDialogue(context)
        if (narrationOnly.isNotBlank()) {
            val femaleCues = listOf("她", "少女", "姑娘", "女人", "女子", "秀眉", "俏脸", "玉手", "小姐", "女孩", "阿姨", "奶奶", "老婆婆")
            val maleCues = listOf("他", "少年", "男子", "男人", "大汉", "小伙", "胡子", "喉结", "大叔", "老爷子")
            val nameIdx = narrationOnly.indexOf(name)
            val localSlice = if (nameIdx >= 0) {
                narrationOnly.substring(nameIdx, minOf(narrationOnly.length, nameIdx + name.length + 18))
            } else {
                narrationOnly
            }
            val fHits = femaleCues.count { localSlice.contains(it) }
            val mHits = maleCues.count { localSlice.contains(it) }
            if (fHits > mHits) return Gender.FEMALE
            if (mHits > fHits) return Gender.MALE
        }
        val titleMeta = modelData.titles.entries.firstOrNull { name.endsWith(it.key) }?.value
        if (titleMeta != null) {
            if (titleMeta.gender == "FEMALE") return Gender.FEMALE
            if (titleMeta.gender == "MALE") return Gender.MALE
        }
        var maleScore = 0
        var femaleScore = 0
        for (ch in name.drop(1)) {
            if (ch in femaleNameChars || ch in femaleRegexChars) femaleScore++
            if (ch in maleNameChars || ch in maleRegexChars) maleScore++
        }
        if (femaleScore > maleScore) return Gender.FEMALE
        if (maleScore > femaleScore) return Gender.MALE
        return Gender.MALE
    }

    private fun stripQuotedDialogue(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var inDouble = false
        for (c in text) {
            when (c) {
                '“', '「' -> inDouble = true
                '”', '」' -> inDouble = false
                else -> if (!inDouble) sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun inferAge(name: String, context: String): AgeGroup {
        // 剔除引号内台词，避免年轻人喊“爷爷/前辈”被误判为老年
        val narrationOnly = stripQuotedDialogue(context)
        val nameIdx = if (name.isNotBlank()) narrationOnly.indexOf(name) else -1
        val localSlice = if (nameIdx >= 0) {
            val start = maxOf(0, nameIdx - 12)
            val end = minOf(narrationOnly.length, nameIdx + name.length + 22)
            narrationOnly.substring(start, end)
        } else {
            narrationOnly.take(60)
        }
        val combined = "$name $localSlice"
        val oldCues = listOf(
            "老头", "老者", "老夫", "爷爷", "奶奶", "婆婆", "老太太", "老爷子", "老妪",
            "老伯", "老丈", "老汉", "老翁", "老祖", "太上", "师祖", "前辈", "长老", "白发苍苍", "鹤发"
        )
        val childCues = listOf(
            "小女孩", "小男孩", "男童", "女童", "婴儿", "孩童", "幼童", "小童",
            "娃娃", "小丫头", "小家伙", "稚子", "童子", "奶声奶气"
        )
        val middleCues = listOf(
            "中年", "大叔", "大婶", "阿姨", "教授", "主任", "掌柜", "管事", "老板",
            "将军", "县令", "宗主", "掌门", "夫人", "伯父", "伯母", "叔父", "师叔", "大汉"
        )
        return when {
            oldCues.any { combined.contains(it) } -> AgeGroup.OLD
            childCues.any { combined.contains(it) } -> AgeGroup.CHILD
            middleCues.any { combined.contains(it) } -> AgeGroup.MIDDLE
            else -> AgeGroup.YOUTH
        }
    }

    data class ResolvedVoice(
        val speakerKey: String,
        val displayName: String,
        val voiceId: String,
        val voiceCode: String,
        val voiceDisplayName: String,
        val gender: Gender
    )
}
