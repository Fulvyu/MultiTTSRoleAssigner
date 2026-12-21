package com.multitts.assigner.tts

import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.voicepack.InstalledVoicePack
import com.multitts.assigner.voicepack.OfflineModelArchitecture
import com.multitts.assigner.voicepack.OfflineModelSpec
import com.multitts.assigner.voicepack.VoicePackCategory
import com.multitts.assigner.voicepack.VoicePackFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class SherpaLruPoolTest {

    private class FakeBackend : OfflineTtsBackend {
        var released = false
        var synthesizeCalls = 0

        override fun synthesize(text: String, speakerId: Int, speed: Float): ByteArray {
            synthesizeCalls++
            return WavAudioUtils.buildSilentWav(24000, 100)
        }

        override fun numSpeakers(): Int = 4
        override fun sampleRate(): Int = 24000
        override fun release() {
            released = true
        }
    }

    private fun fakePack(id: String): InstalledVoicePack = InstalledVoicePack(
        packId = id,
        engineCode = "offline_$id",
        name = "Pack-$id",
        category = VoicePackCategory.OFFLINE_MODEL,
        format = VoicePackFormat.SHERPA_KOKORO,
        installDirPath = "/tmp/$id",
        voiceCount = 4,
        modelSpec = OfflineModelSpec(architecture = OfflineModelArchitecture.KOKORO)
    )

    @Test
    fun test_lru_eviction_and_dynamic_capacity_adjustment() {
        val backends = ConcurrentHashMap<String, FakeBackend>()
        val manager = SherpaOnnxTtsManager { pack ->
            val fb = FakeBackend()
            backends[pack.packId] = fb
            fb
        }

        assertEquals(2, manager.getMaxLoadedModels())

        val pA = fakePack("A")
        val pB = fakePack("B")
        val pC = fakePack("C")
        val pD = fakePack("D")

        // 默认上限为 2：依次用 A -> B -> 再次用 A (刷新 LRU) -> 用 C，应当精准淘汰 B
        assertNotNull(manager.synthesizeWav(pA, 0, "第一句"))
        assertNotNull(manager.synthesizeWav(pB, 0, "第二句"))
        assertNotNull(manager.synthesizeWav(pA, 1, "再次用A刷新"))
        assertNotNull(manager.synthesizeWav(pC, 0, "第三句"))

        assertEquals(2, manager.loadedSummary().loadedCount)
        assertFalse("A 被刷新过，不应被淘汰", backends["A"]!!.released)
        assertTrue("B 是最久未用的，应已被 release 淘汰", backends["B"]!!.released)
        assertFalse("C 刚加载，不应被淘汰", backends["C"]!!.released)

        // 扩容至 4，再依次装满 4 个并立刻缩容至 1
        manager.setMaxLoadedModels(4)
        assertEquals(4, manager.getMaxLoadedModels())

        // 清空重新按 A, B, C, D 顺序装入
        manager.unloadAll()
        backends.clear()

        manager.synthesizeWav(pA, 0, "A")
        manager.synthesizeWav(pB, 0, "B")
        manager.synthesizeWav(pC, 0, "C")
        manager.synthesizeWav(pD, 0, "D")
        assertEquals(4, manager.loadedSummary().loadedCount)

        manager.setMaxLoadedModels(1)
        assertEquals(1, manager.getMaxLoadedModels())
        assertEquals(1, manager.loadedSummary().loadedCount)
        assertEquals(listOf("Pack-D"), manager.loadedSummary().loadedPackNames)
        assertTrue(backends["A"]!!.released)
        assertTrue(backends["B"]!!.released)
        assertTrue(backends["C"]!!.released)
        assertFalse(backends["D"]!!.released)

        // 手动卸载单包和全部包
        manager.unloadPack("D")
        assertTrue(backends["D"]!!.released)
        assertEquals(0, manager.loadedSummary().loadedCount)
    }
}
