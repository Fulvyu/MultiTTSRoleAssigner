package com.multitts.assigner.voicepack

import com.multitts.assigner.data.model.Gender
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoiceTier
import com.multitts.assigner.engine.VoicePackImporter

/**
 * 市面主流开源语音包音色内置映射与自动分池推导器：
 *   1. 内置 Kokoro v1.0 / v1.1-zh 全量中/英/日等多语种音色清单、中文可读名、性别与 8 大年龄池；
 *   2. 识别 MeloTTS / AISHELL3 / Piper / Kitten / Pocket / Supertonic 等开源音色命名规则；
 *   3. 对纯编号或无性别信息音色，按索引奇偶轮询归入 `YOUNG_MALE` / `YOUNG_FEMALE`，导入即立刻可用并支持用户在界面随时修改。
 */
object KokoroAndOpenSourceVoiceCatalog {

    data class BuiltinSpeakerMeta(
        val speakerId: Int,
        val code: String,
        val displayName: String,
        val desc: String,
        val gender: Gender,
        val pool: VoicePool,
        val tier: VoiceTier = VoiceTier.S,
        val score: Double = 94.0
    )

    /** Kokoro v1.1-zh 官方 103 说话人常见编码顺序（与 voices.bin index 对应），并兼容 v1.0 常见子集 */
    val KOKORO_V11_ZH_SPEAKERS: List<BuiltinSpeakerMeta> = listOf(
        // 美式英语女声 (af_*)
        meta(0, "af_alloy", "Alloy (美式女)", "en-US 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(1, "af_aoede", "Aoede (美式女)", "en-US 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(2, "af_bella", "Bella (美式女)", "en-US 热门女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE, score = 95.5),
        meta(3, "af_heart", "Heart (美式女)", "en-US 高拟真女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE, score = 96.0),
        meta(4, "af_jessica", "Jessica (美式女)", "en-US 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(5, "af_kore", "Kore (美式女)", "en-US 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(6, "af_nicole", "Nicole (美式女)", "en-US 温柔女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(7, "af_nova", "Nova (美式女)", "en-US 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(8, "af_river", "River (美式女)", "en-US 中性女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(9, "af_sarah", "Sarah (美式女)", "en-US 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(10, "af_sky", "Sky (美式女)", "en-US 清亮女声", Gender.FEMALE, VoicePool.GIRL_FEMALE),
        // 美式英语男声 (am_*)
        meta(11, "am_adam", "Adam (美式男)", "en-US 沉稳男声", Gender.MALE, VoicePool.MATURE_MALE),
        meta(12, "am_echo", "Echo (美式男)", "en-US 男声", Gender.MALE, VoicePool.YOUNG_MALE),
        meta(13, "am_eric", "Eric (美式男)", "en-US 男声", Gender.MALE, VoicePool.YOUNG_MALE),
        meta(14, "am_fenrir", "Fenrir (美式男)", "en-US 厚重男声", Gender.MALE, VoicePool.MATURE_MALE),
        meta(15, "am_liam", "Liam (美式男)", "en-US 男声", Gender.MALE, VoicePool.YOUNG_MALE),
        meta(16, "am_michael", "Michael (美式男)", "en-US 旁白男声", Gender.MALE, VoicePool.MATURE_MALE),
        meta(17, "am_onyx", "Onyx (美式男)", "en-US 低沉男声", Gender.MALE, VoicePool.ELDER_MALE),
        meta(18, "am_puck", "Puck (美式男)", "en-US 少年男声", Gender.MALE, VoicePool.BOY_MALE),
        meta(19, "am_santa", "Santa (美式老男)", "en-US 老年男声", Gender.MALE, VoicePool.ELDER_MALE),
        // 英式英语男女 (bf_* / bm_*)
        meta(20, "bf_alice", "Alice (英式女)", "en-GB 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(21, "bf_emma", "Emma (英式女)", "en-GB 女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE),
        meta(22, "bf_isabella", "Isabella (英式女)", "en-GB 成熟女声", Gender.FEMALE, VoicePool.MATURE_FEMALE),
        meta(23, "bf_lily", "Lily (英式女)", "en-GB 少女", Gender.FEMALE, VoicePool.GIRL_FEMALE),
        meta(24, "bm_daniel", "Daniel (英式男)", "en-GB 男声", Gender.MALE, VoicePool.YOUNG_MALE),
        meta(25, "bm_fable", "Fable (英式男)", "en-GB 叙事男声", Gender.MALE, VoicePool.YOUNG_MALE),
        meta(26, "bm_george", "George (英式大叔)", "en-GB 成熟男声", Gender.MALE, VoicePool.MATURE_MALE),
        meta(27, "bm_lewis", "Lewis (英式男)", "en-GB 男声", Gender.MALE, VoicePool.YOUNG_MALE),
        // 中文女声 (zf_*) & 中文男声 (zm_*) — v1.0 基础 8 位与 v1.1-zh 扩展中文女男声
        meta(28, "zf_xiaobei", "小贝 (中文女)", "Kokoro 中文活泼女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE, score = 96.5),
        meta(29, "zf_xiaoni", "小妮 (中文女)", "Kokoro 中文温柔女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE, score = 96.4),
        meta(30, "zf_xiaoxiao", "小晓 (中文女)", "Kokoro 中文标准女声", Gender.FEMALE, VoicePool.YOUNG_FEMALE, score = 96.8),
        meta(31, "zf_xiaoyi", "小艺 (中文女)", "Kokoro 中文知性女声", Gender.FEMALE, VoicePool.MATURE_FEMALE, score = 96.2),
        meta(32, "zm_yunjian", "云健 (中文男)", "Kokoro 中文磁性男声", Gender.MALE, VoicePool.MATURE_MALE, score = 96.5),
        meta(33, "zm_yunxi", "云希 (中文男)", "Kokoro 中文青年男声", Gender.MALE, VoicePool.YOUNG_MALE, score = 96.8),
        meta(34, "zm_yunxia", "云夏 (中文少年)", "Kokoro 中文阳光少年", Gender.MALE, VoicePool.BOY_MALE, score = 96.0),
        meta(35, "zm_yunyang", "云扬 (中文旁白男)", "Kokoro 中文播音男声", Gender.MALE, VoicePool.MATURE_MALE, score = 96.6)
    )

    private val kokoroByCode = KOKORO_V11_ZH_SPEAKERS.associateBy { it.code.lowercase() }

    private fun meta(
        sid: Int,
        code: String,
        displayName: String,
        desc: String,
        gender: Gender,
        pool: VoicePool,
        tier: VoiceTier = VoiceTier.S,
        score: Double = 94.0
    ) = BuiltinSpeakerMeta(sid, code, displayName, desc, gender, pool, tier, score)

    /** 构建 Kokoro 说话人清单（支持从 voices.bin 探测到的总说话人数自动补齐扩展编号音色） */
    fun resolveKokoroSpeakers(detectedCount: Int, packLabel: String): List<BuiltinSpeakerMeta> {
        val count = detectedCount.coerceIn(1, 200)
        // 若是常见的中文 v1.1 103 说话人或 v1.0 54 说话人，尽量匹配常见中文前缀 zf_ / zm_
        val list = ArrayList<BuiltinSpeakerMeta>(count)
        for (sid in 0 until count) {
            val known = KOKORO_V11_ZH_SPEAKERS.getOrNull(sid)
            if (known != null) {
                list.add(known)
            } else {
                // v1.1-zh 大部分 36~99 为 zf_001..zf_099 中文女/男音色；奇数偏男、偶数偏女以便自动配角
                val isMale = (sid % 2 == 1)
                val gender = if (isMale) Gender.MALE else Gender.FEMALE
                val pool = if (isMale) VoicePool.YOUNG_MALE else VoicePool.YOUNG_FEMALE
                val prefix = if (isMale) "zm" else "zf"
                val code = "${prefix}_spk_${sid.toString().padStart(3, '0')}"
                list.add(
                    BuiltinSpeakerMeta(
                        speakerId = sid,
                        code = code,
                        displayName = "${packLabel.take(10)}#${sid + 1} (${if (isMale) "男" else "女"})",
                        desc = "Kokoro 离线说话人 #$sid",
                        gender = gender,
                        pool = pool,
                        tier = VoiceTier.A,
                        score = 89.0 - (sid * 0.01)
                    )
                )
            }
        }
        return list
    }

    /** 根据编码/名称/描述推导性别与 8 大音色池；纯编号兜底轮询男女池 */
    fun inferGenderAndPool(
        engineCode: String,
        speakerCode: String,
        displayName: String,
        desc: String,
        rawGender: Gender? = null,
        indexForRoundRobin: Int = 0
    ): Pair<Gender, VoicePool> {
        kokoroByCode[speakerCode.lowercase()]?.let { return it.gender to it.pool }

        val combined = "$speakerCode $displayName $desc".lowercase()
        val explicitGender = when {
            rawGender == Gender.MALE || rawGender == Gender.FEMALE -> rawGender
            Regex("""(^|[_\-])(af|bf|jf|zf|ef|hf|if|pf)(_|$)""").containsMatchIn(speakerCode.lowercase()) -> Gender.FEMALE
            Regex("""(^|[_\-])(am|bm|jm|zm|em|hm|im|pm)(_|$)""").containsMatchIn(speakerCode.lowercase()) -> Gender.MALE
            combined.contains("female") || combined.contains("woman") || combined.contains("girl") ||
                combined.contains("女") || combined.contains("娘") || combined.contains("姐") ||
                combined.contains("妹") || combined.contains("婆") || combined.contains("妈") ||
                combined.contains("姑") || combined.contains("姨") || combined.contains("萝莉") ||
                combined.contains("少女") -> Gender.FEMALE
            combined.contains("male") || combined.contains("man") || combined.contains("boy") ||
                combined.contains("男") || combined.contains("叔") || combined.contains("爷") ||
                combined.contains("哥") || combined.contains("弟") || combined.contains("伯") ||
                combined.contains("少") || combined.contains("正太") -> Gender.MALE
            else -> if (indexForRoundRobin % 2 == 0) Gender.FEMALE else Gender.MALE
        }

        val pool = VoicePackImporter.classifyPool(
            engineCode = engineCode,
            speakerCode = speakerCode,
            displayName = displayName,
            desc = desc,
            gender = explicitGender
        )
        return explicitGender to pool
    }
}
