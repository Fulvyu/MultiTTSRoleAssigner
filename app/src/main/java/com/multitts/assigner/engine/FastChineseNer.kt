package com.multitts.assigner.engine

/**
 * 抽取出的单个人名实体。
 */
data class NerEntity(
    val name: String,
    val start: Int,
    val end: Int,
    val score: Double,
    val isTitleBased: Boolean = false
)

/**
 * 超轻量中文统计 NER 引擎：
 * 结合 BMES 4 状态 Viterbi 解码器与中文称谓后缀补全器，专门针对小说人名与说话人抽取优化。
 */
class FastChineseNer(val model: NerModelData) {

    private val surnameWeights: Map<Char, Double> = model.commonSurnames
        .entries
        .filter { it.key.length == 1 }
        .associate { it.key[0] to it.value }

    private val compoundSet: Set<String> = model.compoundSurnames.toHashSet()
    private val maleCharSet: Set<Char> = model.maleNameChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val femaleCharSet: Set<Char> = model.femaleNameChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val neutralCharSet: Set<Char> = model.neutralNameChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val allNameCharSet: Set<Char> = maleCharSet + femaleCharSet + neutralCharSet
    private val boundaryCharSet: Set<Char> = model.nonNameBoundaryChars.mapNotNull { it.firstOrNull() }.toHashSet()
    private val stopwordSet: Set<String> = model.stopwords.toHashSet()

    // 按长度降序排列的称谓词表，确保长称谓（如“老爷子”、“老婆婆”）优先于短称谓（“老头”）匹配
    private val orderedTitles: List<String> = model.titles.keys.sortedWith(
        compareByDescending<String> { it.length }.thenBy { it }
    )

    // 允许与称谓拼接的前缀修饰字（如 小张哥、老陈头、四叔、胖师傅、大刘）
    private val titlePrefixModifiers = setOf(
        '老', '小', '大', '阿', '胖', '瘦', '傻', '疯', '矮', '高',
        '一', '二', '三', '四', '五', '六', '七', '八', '九', '十',
        '么', '幺', '黑', '白', '红', '灰', '黄', '瞎', '瘸', '哑'
    )

    // 禁止作为强称谓修饰前缀的指示/量词/泛称字（防 那位大爷、一个师傅）
    private val titleInvalidPrefixChars = setOf(
        '那', '这', '位', '个', '名', '只', '群', '些', '别', '众', '全', '每', '哪', '几', '有', '无', '某', '旁', '他', '她', '我', '你', '它'
    )

    // 绝对不可作为姓名任意位置的虚词/高频非人名汉字
    private val hardInvalidNameChars = setOf(
        '的', '了', '着', '过', '得', '地', '吗', '呢', '吧', '啊', '呀', '哦', '嗯', '哼', '哈',
        '在', '从', '向', '对', '朝', '给', '把', '被', '让', '由', '跟', '和', '与', '及', '而', '但', '却', '虽', '因', '所',
        '这', '那', '哪', '谁', '怎', '几', '每', '各', '某', '此', '其',
        '我', '你', '他', '她', '它', '们', '咱',
        '不', '没', '很', '太', '都', '就', '才', '又', '也', '还', '更', '最', '只', '竟', '却', '刚', '正', '已', '曾'
    )

    // 转移概率数组索引：0=B, 1=M, 2=E, 3=O
    private val initP = DoubleArray(4) { s ->
        val key = model.viterbiParams.states[s]
        model.viterbiParams.initLogProb[key] ?: -99.0
    }
    private val transP = Array(4) { from ->
        val fromKey = model.viterbiParams.states[from]
        val row = model.viterbiParams.transLogProb[fromKey].orEmpty()
        DoubleArray(4) { to ->
            val toKey = model.viterbiParams.states[to]
            row[toKey] ?: -99.0
        }
    }

    /**
     * 在一个分句中提取所有人名与带姓称谓实体（按出现顺序与综合得分返回）。
     * @param clause 待识别文本（通常已剥离结尾的说话动词）
     * @param hasSpeechVerbAfterClause 如果该分句紧随说话动词，句尾主语位置将获得更高先验分
     */
    fun extractEntities(clause: String, hasSpeechVerbAfterClause: Boolean = false): List<NerEntity> {
        if (clause.length < 2) return emptyList()
        val results = ArrayList<NerEntity>()

        // 1. 先运行称谓拼接识别（如 秦叔、山大爷、田老头、李长老、四叔、令长老）
        val titleEntities = extractTitleEntities(clause)
        results.addAll(titleEntities)

        // 2. 运行 BMES Viterbi 统计解码识别常规姓名（含单姓/复姓，2~4字）
        val viterbiEntities = decodeViterbi(clause, hasSpeechVerbAfterClause)
        for (ent in viterbiEntities) {
            val overlapped = results.any { existing ->
                maxOf(existing.start, ent.start) < minOf(existing.end, ent.end)
            }
            if (!overlapped) {
                results.add(ent)
            }
        }

        // 3. 过滤明显噪声（停用词、包含非法虚词、非汉字等）
        return results
            .filter { isValidCandidate(it.name, it.isTitleBased) }
            .sortedBy { it.start }
    }

    fun extractTitleEntitiesPublic(text: String): List<NerEntity> = extractTitleEntities(text)

    private fun extractTitleEntities(text: String): List<NerEntity> {
        val found = ArrayList<NerEntity>()
        val occupied = BooleanArray(text.length)

        for (title in orderedTitles) {
            var idx = text.indexOf(title)
            while (idx >= 0) {
                val end = idx + title.length
                val alreadyUsed = (idx until end).any { occupied[it] }
                if (!alreadyUsed && idx > 0) {
                    val c1 = text[idx - 1]
                    val c2 = if (idx >= 2) text[idx - 2] else '\u0000'
                    var start = -1

                    // 优先检查二字复姓 + 称谓（如 东方长老、欧阳大叔）
                    if (idx >= 2) {
                        val two = text.substring(idx - 2, idx)
                        if (two in compoundSet) {
                            start = idx - 2
                        }
                    }

                    // 其次检查单姓或前缀 + 称谓：
                    // - 对于 2 字及以上强称谓（如 大爷、老头、真君、长老、师傅），允许前接 1~2 字常规非虚词前缀（如 山大爷、普渡真君）
                    // - 对于 1 字短称谓（如 叔、哥、姐），严格要求前接姓氏或特定修饰字（如 秦叔、四叔）
                    if (start < 0 && isChineseChar(c1) && c1 !in hardInvalidNameChars && c1 !in titleInvalidPrefixChars) {
                        val isStrongTitle = title.length >= 2
                        val isSurnameOrMod = (c1 in surnameWeights) || (c1 in titlePrefixModifiers)
                        val prev2IsStartOrBoundary = (idx - 2 < 0) ||
                            !isChineseChar(c2) ||
                            c2 in hardInvalidNameChars ||
                            c2 in boundaryCharSet
                        val prev3IsStartOrBoundary = (idx - 3 < 0) ||
                            !isChineseChar(text[idx - 3]) ||
                            text[idx - 3] in hardInvalidNameChars ||
                            text[idx - 3] in boundaryCharSet

                        if (isSurnameOrMod) {
                            if (idx >= 2 && (c2 == '老' || c2 == '小' || c2 == '大' || c2 == '阿') &&
                                c1 in surnameWeights && prev3IsStartOrBoundary
                            ) {
                                start = idx - 2
                            } else if (prev2IsStartOrBoundary || isStrongTitle) {
                                start = idx - 1
                            }
                        } else if (isStrongTitle && c1 !in boundaryCharSet) {
                            if (prev2IsStartOrBoundary) {
                                // 单字非常规前缀 + 强称谓（如 山大爷）
                                start = idx - 1
                            } else if (idx >= 2 && isChineseChar(c2) &&
                                c2 !in hardInvalidNameChars &&
                                c2 !in boundaryCharSet &&
                                c2 !in titleInvalidPrefixChars &&
                                prev3IsStartOrBoundary
                            ) {
                                // 两字修饰名 + 强称谓（如 普渡真君、守门真君）
                                start = idx - 2
                            }
                        }
                    }

                    if (start >= 0 && (end - start) in 2..5) {
                        val entityStr = text.substring(start, end)
                        if (isValidCandidate(entityStr, isTitleBased = true)) {
                            for (p in start until end) occupied[p] = true
                            val weight = (model.titles[title]?.weight ?: 7.0) + if (text[start] in surnameWeights) 1.5 else 0.5
                            found.add(
                                NerEntity(
                                    name = entityStr,
                                    start = start,
                                    end = end,
                                    score = weight,
                                    isTitleBased = true
                                )
                            )
                        }
                    }
                }
                idx = text.indexOf(title, idx + 1)
            }
        }
        return found
    }

    private fun decodeViterbi(text: String, hasSpeechVerbAfterClause: Boolean): List<NerEntity> {
        val n = text.length
        if (n < 2) return emptyList()

        val emit = Array(n) { DoubleArray(4) }
        val vp = model.viterbiParams

        for (i in 0 until n) {
            val c = text[i]
            if (!isChineseChar(c)) {
                emit[i][0] = -99.0
                emit[i][1] = -99.0
                emit[i][2] = -99.0
                emit[i][3] = 2.5
                continue
            }

            if (c in hardInvalidNameChars || c in boundaryCharSet) {
                emit[i][0] = vp.boundaryPenalty
                emit[i][1] = vp.boundaryPenalty
                emit[i][2] = vp.boundaryPenalty
                emit[i][3] = 1.6
                continue
            }

            val isCompoundStart = i + 1 < n && text.substring(i, i + 2) in compoundSet
            val isCompoundSecond = i >= 1 && text.substring(i - 1, i + 1) in compoundSet
            val surnameW = surnameWeights[c]

            // 状态 B：优先高权重姓氏、复姓或小/老前缀
            var scoreB = when {
                isCompoundStart -> 3.4
                surnameW != null -> surnameW
                c in titlePrefixModifiers -> 1.15
                else -> -2.2
            }
            // 若在句首或紧接标点之后，首字作为主语起手可能性更高
            if (i == 0 || !isChineseChar(text[i - 1]) || text[i - 1] in hardInvalidNameChars) {
                scoreB += 0.35
            }

            // 状态 M：中间字
            var scoreM = vp.defaultNameMidLog
            if (isCompoundSecond) {
                scoreM += 2.6
            } else if (c in allNameCharSet) {
                scoreM += vp.nameCharBonus * 0.7
            }

            // 状态 E：尾字
            var scoreE = 0.10
            if (c in allNameCharSet) {
                scoreE += vp.nameCharBonus
            } else if (c in surnameWeights && !isCompoundSecond) {
                // 双字名尾字偶尔也是常用字，略微加分保持召回
                scoreE += 0.25
            }
            // 如果紧接着就是句子结尾（且后面跟着说话动词），大大提升尾字闭合得分
            val atClauseEnd = (i == n - 1) || !isChineseChar(text[i + 1])
            if (hasSpeechVerbAfterClause && atClauseEnd) {
                scoreE += 1.45
            }

            // 状态 O：非实体字
            val scoreO = vp.defaultOutLog

            emit[i][0] = scoreB
            emit[i][1] = scoreM
            emit[i][2] = scoreE
            emit[i][3] = scoreO
        }

        // 前向动态规划
        val dp = Array(n) { DoubleArray(4) { Double.NEGATIVE_INFINITY } }
        val back = Array(n) { IntArray(4) { 3 } }

        for (s in 0..3) {
            dp[0][s] = initP[s] + emit[0][s]
        }

        for (i in 1 until n) {
            for (cur in 0..3) {
                var bestVal = Double.NEGATIVE_INFINITY
                var bestPrev = 3
                for (prev in 0..3) {
                    val cand = dp[i - 1][prev] + transP[prev][cur]
                    if (cand > bestVal) {
                        bestVal = cand
                        bestPrev = prev
                    }
                }
                dp[i][cur] = bestVal + emit[i][cur]
                back[i][cur] = bestPrev
            }
        }

        // 回溯最优路径
        var bestEndState = 3
        var bestEndScore = Double.NEGATIVE_INFINITY
        for (s in intArrayOf(2, 3)) {
            if (dp[n - 1][s] > bestEndScore) {
                bestEndScore = dp[n - 1][s]
                bestEndState = s
            }
        }

        val path = IntArray(n)
        path[n - 1] = bestEndState
        for (i in n - 1 downTo 1) {
            path[i - 1] = back[i][path[i]]
        }

        // 切出所有 B -> M* -> E 序列
        val entities = ArrayList<NerEntity>()
        var i = 0
        while (i < n) {
            if (path[i] == 0) {
                val start = i
                var j = i + 1
                while (j < n && path[j] == 1) j++
                if (j < n && path[j] == 2) {
                    val end = j + 1
                    val len = end - start
                    if (len in 2..4) {
                        val word = text.substring(start, end)
                        val entityScore = computeEntityConfidence(word, start, end, text, hasSpeechVerbAfterClause)
                        entities.add(
                            NerEntity(
                                name = word,
                                start = start,
                                end = end,
                                score = entityScore,
                                isTitleBased = false
                            )
                        )
                    }
                    i = end
                    continue
                }
            }
            i++
        }
        return entities
    }

    private fun computeEntityConfidence(
        word: String,
        start: Int,
        end: Int,
        fullText: String,
        hasSpeechVerbAfterClause: Boolean
    ): Double {
        var score = 1.0
        val hasCompound = word.length >= 3 && word.substring(0, 2) in compoundSet
        if (hasCompound) {
            score += 3.5
        } else if (word[0] in surnameWeights) {
            score += surnameWeights[word[0]] ?: 1.8
        } else if (word[0] in titlePrefixModifiers && word.length == 2 && word[1] in surnameWeights) {
            // 如 老王、小李、阿陈
            score += 2.6
        }

        // 后字为人名常用字
        val givenStart = if (hasCompound) 2 else 1
        for (k in givenStart until word.length) {
            if (word[k] in allNameCharSet) score += 0.9
        }
        if (word.length == 4 && !hasCompound) {
            // 非复姓的四字常规名极其罕见，需大幅提高门槛防误切
            score -= 2.5
        }
        if (hasSpeechVerbAfterClause && end == fullText.length) {
            score += 2.0
        }
        if (start == 0) {
            score += 0.5
        }
        return score
    }

    fun isValidCandidate(name: String, isTitleBased: Boolean): Boolean {
        if (name.length < 2 || name.length > 5) return false
        if (!isTitleBased && name.length > 4) return false
        if (name in stopwordSet) return false
        if (name.any { !isChineseChar(it) || it in hardInvalidNameChars }) return false
        if (!isTitleBased) {
            // 常规人名不允许全由非人名边界字组成或以虚词结尾
            if (name.any { it in boundaryCharSet }) return false
            // 如果以“老/小/大/阿”开头，只允许长度 2~3 且次字是姓氏或常见亲昵字（防“大声”、“小声”）
            if (name[0] in titlePrefixModifiers && name[0] !in surnameWeights) {
                if (name.length == 2 && name[1] !in surnameWeights && name[1] !in allNameCharSet) {
                    return false
                }
            }
        }
        return true
    }

    companion object {
        fun isChineseChar(c: Char): Boolean = c in '\u4e00'..'\u9fa5'
    }
}
