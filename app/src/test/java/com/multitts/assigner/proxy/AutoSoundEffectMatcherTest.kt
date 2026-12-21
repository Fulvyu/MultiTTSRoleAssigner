package com.multitts.assigner.proxy

import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.rules.AudioEffectAssetEntry
import com.multitts.assigner.proxy.rules.AutoSoundEffectMatcher
import com.multitts.assigner.proxy.rules.SoundEffectMixMode
import com.multitts.assigner.proxy.rules.SoundEffectOverride
import com.multitts.assigner.proxy.rules.SoundEffectPlayStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoSoundEffectMatcherTest {

    private fun sampleAssets(): List<AudioEffectAssetEntry> = listOf(
        AudioEffectAssetEntry("sfx_01", "s01", "日常·推门声", "audio01.mp3"),
        AudioEffectAssetEntry("sfx_02", "s02", "动作·脚步声", "audio02.mp3"),
        AudioEffectAssetEntry("sfx_03", "s03", "天气·打雷", "audio03.mp3"),
        AudioEffectAssetEntry("sfx_04", "s04", "环境·暴雨", "audio04.mp3"),
        AudioEffectAssetEntry("sfx_05", "s05", "系统·叮提示音", "audio05.mp3")
    )

    @Test
    fun test_zero_rule_auto_matching_and_classification() {
        val matcher = AutoSoundEffectMatcher(sampleAssets())
        val settings = ProxySettings(
            enableSoundEffects = true,
            soundEffectOnlyInNarration = true,
            soundEffectCooldownParagraphs = 2,
            maxSoundEffectsPerParagraph = 3,
            soundEffectMixMode = SoundEffectMixMode.SMART_HYBRID
        )

        val p1 = matcher.advanceParagraph("book1")
        val hits = matcher.matchSegment(
            bookKey = "book1",
            paragraphIndex = p1,
            segmentType = SegmentType.NARRATION,
            text = "他轻轻推开木门走了进去，窗外正在下暴雨。",
            settings = settings
        )

        assertTrue("应同时触发推门(瞬态)和暴雨(环境)，实际: $hits", hits.size >= 2)
        val doorHit = hits.first { it.asset.speakerId == "sfx_01" }
        val rainHit = hits.first { it.asset.speakerId == "sfx_04" }
        assertEquals(SoundEffectPlayStyle.TRANSIENT, doorHit.playStyle)
        assertEquals(SoundEffectPlayStyle.AMBIENT, rainHit.playStyle)
    }

    @Test
    fun test_dialogue_isolation_negation_filter_and_cooldown() {
        val matcher = AutoSoundEffectMatcher(sampleAssets())
        val settings = ProxySettings(
            enableSoundEffects = true,
            soundEffectOnlyInNarration = true,
            soundEffectCooldownParagraphs = 2,
            soundEffectMixMode = SoundEffectMixMode.SMART_HYBRID
        )

        // 1. 对话内容不触发音效（避免人物台词聊到打雷就放雷声）
        val p1 = matcher.advanceParagraph("book1")
        val dlgHits = matcher.matchSegment(
            bookKey = "book1",
            paragraphIndex = p1,
            segmentType = SegmentType.DIALOGUE,
            text = "外头好像打雷了，还下着暴雨。",
            settings = settings
        )
        assertTrue("纯对话在旁白隔离开启下不应触发音效", dlgHits.isEmpty())

        // 2. 6 字窗口否定与静止语境过滤
        val p2 = matcher.advanceParagraph("book1")
        val negHits = matcher.matchSegment(
            bookKey = "book1",
            paragraphIndex = p2,
            segmentType = SegmentType.NARRATION,
            text = "今天没有打雷，走廊上也完全听不见脚步声。",
            settings = settings
        )
        assertTrue("否定语境不应误触打雷与脚步: $negHits", negHits.isEmpty())

        // 3. 冷却间隔测试：p3 命中打雷 -> p4/p5 冷却跳过 -> p6 (>2段间隔) 再次允许
        val p3 = matcher.advanceParagraph("book1")
        val hitP3 = matcher.matchSegment("book1", p3, SegmentType.NARRATION, "突然天空响起一阵打雷。", settings)
        assertEquals(1, hitP3.size)

        val p4 = matcher.advanceParagraph("book1")
        val hitP4 = matcher.matchSegment("book1", p4, SegmentType.NARRATION, "接着又是一声打雷。", settings)
        assertTrue("间隔 1 段在冷却 2 段内应跳过", hitP4.isEmpty())

        val p5 = matcher.advanceParagraph("book1")
        val hitP5 = matcher.matchSegment("book1", p5, SegmentType.NARRATION, "天空还在打雷。", settings)
        assertTrue("间隔 2 段在冷却 (>2) 内应跳过", hitP5.isEmpty())

        val p6 = matcher.advanceParagraph("book1")
        val hitP6 = matcher.matchSegment("book1", p6, SegmentType.NARRATION, "过了好一会再度打雷。", settings)
        assertEquals("超过冷却间隔后应恢复触发", 1, hitP6.size)
    }

    @Test
    fun test_global_mix_mode_and_user_single_effect_overrides() {
        val overrides = mapOf(
            // 停用脚步声
            "sfx_02" to SoundEffectOverride(speakerId = "sfx_02", enabled = false),
            // 为暴雨添加自定义关键词并强制改为插播模式
            "sfx_04" to SoundEffectOverride(
                speakerId = "sfx_04",
                enabled = true,
                customKeywords = listOf("台风夜"),
                playStyleOverride = SoundEffectPlayStyle.TRANSIENT
            )
        )
        val matcher = AutoSoundEffectMatcher(sampleAssets(), overrides)
        val hybridSettings = ProxySettings(
            enableSoundEffects = true,
            soundEffectMixMode = SoundEffectMixMode.SMART_HYBRID
        )

        val p1 = matcher.advanceParagraph("book2")
        val hits = matcher.matchSegment(
            bookKey = "book2",
            paragraphIndex = p1,
            segmentType = SegmentType.NARRATION,
            text = "台风夜的街角传来脚步声。",
            settings = hybridSettings
        )
        assertEquals(1, hits.size)
        assertEquals("sfx_04", hits[0].asset.speakerId)
        assertEquals("台风夜", hits[0].matchedKeyword)
        assertEquals(SoundEffectPlayStyle.TRANSIENT, hits[0].playStyle)

        // 全局强制仅背景叠音：即使是敲门/推门也转为 AMBIENT
        val overlayOnlySettings = hybridSettings.copy(soundEffectMixMode = SoundEffectMixMode.OVERLAY_BACKGROUND)
        val p2 = matcher.advanceParagraph("book2")
        val doorOverlay = matcher.matchSegment("book2", p2, SegmentType.NARRATION, "他推开门。", overlayOnlySettings)
        assertEquals(SoundEffectPlayStyle.AMBIENT, doorOverlay.first().playStyle)
    }
}
