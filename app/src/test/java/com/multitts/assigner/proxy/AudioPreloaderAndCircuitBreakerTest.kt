package com.multitts.assigner.proxy

import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.bridge.TwoTierWavCache
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.VoiceSwitchStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import kotlin.io.path.createTempDirectory

class AudioPreloaderAndCircuitBreakerTest {

    private fun dummyWav(payloadSize: Int = 128, seed: Byte = 0x2A): ByteArray {
        val total = 44 + payloadSize
        val arr = ByteArray(total)
        "RIFF".toByteArray().copyInto(arr, 0)
        "WAVE".toByteArray().copyInto(arr, 8)
        for (i in 44 until total) arr[i] = ((seed + i) and 0x7F).toByte()
        return arr
    }

    @Test
    fun `two tier cache falls back to L2 disk on L1 eviction and matches fuzzy 85pct text`() {
        val dir = createTempDirectory("wav_cache_test").toFile()
        try {
            // L1 仅容许 1200 字节，迫使第一条写入后被淘汰到仅留 L2 磁盘
            val cache = TwoTierWavCache(diskDir = dir, l1MaxEntries = 2, l1MaxBytes = 1200L)
            val wav1 = dummyWav(payloadSize = 800, seed = 11)
            val wav2 = dummyWav(payloadSize = 800, seed = 22)

            cache.put(
                key = "k1",
                bookKey = "诡秘之主",
                normText = "你觉得今天晚上的红月看起来是不是特别诡异啊",
                voiceSig = "sigA",
                wavBytes = wav1,
                preloadChapters = 5
            )
            cache.put(
                key = "k2",
                bookKey = "诡秘之主",
                normText = "克莱恩默默叹了口气转过身望向窗外漆黑的夜空",
                voiceSig = "sigA",
                wavBytes = wav2,
                preloadChapters = 5
            )

            // 1. 精确命中 k1（已被挤出 L1，应无缝从 L2 磁盘回读）
            val hit1 = cache.lookup("k1", "诡秘之主", "你觉得今天晚上的红月看起来是不是特别诡异啊", "sigA")
            assertNotNull(hit1)
            assertArrayEquals(wav1, hit1)

            // 2. 模糊 >= 85% 包含匹配（略去句尾一个字/标点差）
            val hitFuzzy = cache.lookup("miss_exact", "诡秘之主", "你觉得今天晚上的红月看起来是不是特别诡异", "sigA")
            assertNotNull(hitFuzzy)
            assertArrayEquals(wav1, hitFuzzy)

            // 3. 不同调音签名不应误命中
            assertNull(cache.lookup("miss_exact", "诡秘之主", "你觉得今天晚上的红月看起来是不是特别诡异", "sigB"))

            // 4. 不足 6 字短句不做模糊匹配防串音
            assertNull(cache.lookup("miss_short", "诡秘之主", "诡异", "sigA"))

            cache.invalidate()
            assertNull(cache.lookup("k1", "诡秘之主", "你觉得今天晚上的红月看起来是不是特别诡异啊", "sigA"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `forwarder circuit breaker trips immediately on ConnectException and yields for live playback`() = runTest {
        val downstream = MultiTtsDownstreamClient(context = null)

        // 获取一个当前必然未监听的本地空闲端口
        val closedPort = ServerSocket(0).use { it.localPort }
        val settings = ProxySettings(
            downstreamMode = DownstreamMode.HTTP_FORWARDER,
            useDownstreamForwarder = true,
            downstreamHost = "127.0.0.1",
            downstreamPort = closedPort
        )

        // 1. 首次请求应仅发起 1 次 HTTP 尝试即检测到 ConnectException 熔断（不再重试全部候选 key）
        val first = downstream.synthesizeSegmentWithDiagnostics(
            text = "这是一条测试转发器熔断的对白句子。",
            voiceId = "bytedance_BV119_24k",
            voiceCode = "BV119_24k",
            voiceDisplayName = "云舟",
            settings = settings
        )
        assertEquals(VoiceSwitchStatus.SILENT_FALLBACK, first.status)
        assertTrue(downstream.isForwarderInCooldown())
        assertEquals(1L, downstream.forwarderHttpAttemptsForTest)

        // 2. 60s 冷却期内第二次请求不应再消耗网络/连接超时尝试
        downstream.synthesizeSegmentWithDiagnostics(
            text = "第二句应直接命中冷却熔断跳过请求。",
            voiceId = "bytedance_BV119_24k",
            voiceCode = "BV119_24k",
            voiceDisplayName = "云舟",
            settings = settings
        )
        assertEquals(1L, downstream.forwarderHttpAttemptsForTest)

        // 3. 冷却时间窗测试与重置验证
        downstream.markForwarderDead(nowMs = 1_000L, cooldownMs = 60_000L)
        assertTrue(downstream.isForwarderInCooldown(30_000L))
        assertFalse(downstream.isForwarderInCooldown(62_000L))
        downstream.resetForwarderCooldown()
        assertFalse(downstream.isForwarderInCooldown(30_000L))

        // 4. 实时听书请求抢占后台预读验证
        downstream.notifyLiveRequestStart()
        val preempted = downstream.synthesizeSegmentWithDiagnostics(
            text = "后台预读句子",
            voiceId = "bytedance_BV119_24k",
            isBackgroundPreload = true,
            settings = settings
        )
        assertEquals(0, preempted.wavBytes.size)
        assertEquals(VoiceSwitchStatus.SILENT_FALLBACK, preempted.status)
        assertTrue(preempted.detail.contains("让步"))
        downstream.notifyLiveRequestEnd()
    }
}
