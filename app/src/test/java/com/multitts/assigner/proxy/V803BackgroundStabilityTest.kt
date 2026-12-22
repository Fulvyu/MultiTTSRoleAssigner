package com.multitts.assigner.proxy

import com.multitts.assigner.engine.BookScriptPreannotator
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.engine.SmallModelVerifyOptions
import com.multitts.assigner.engine.VerifyScope
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.inference.BatchDialogueQuery
import com.multitts.assigner.proxy.inference.LocalLlamaServerBackend
import com.multitts.assigner.proxy.inference.LocalLlmBackend
import com.multitts.assigner.proxy.inference.ModelHealthState
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class V803BackgroundStabilityTest {

    @Test
    fun `long task lease prevents idle unload until released`() = runBlocking {
        val mgr = ModelLifecycleManager(context = null, nerModelData = NerModelData())
        var releasedCount = 0
        var loadedInMem = true
        mgr.customLlmFactory = {
            object : LocalLlmBackend {
                override suspend fun chooseSpeaker(
                    recentAnnotatedLines: List<String>,
                    targetUtterance: String,
                    candidates: List<Pair<String, String>>,
                    currentParagraph: String?,
                    allowBlockForLock: Boolean,
                    fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
                ): Pair<String, String>? = null

                override suspend fun probeReady(): Boolean = loadedInMem
                override fun isModelLoadedInMemory(): Boolean = loadedInMem
                override fun release() {
                    loadedInMem = false
                    releasedCount++
                }
            }
        }

        val st = ProxySettings(ggufModelPath = "dummy.gguf", ggufModelName = "dummy.gguf")
        assertNotNull(mgr.acquireLocalLlmOrNull(st))
        assertEquals(ModelHealthState.LOADED_READY, mgr.runtimeStatus.value.healthState)

        // 活跃长任务期间，空闲休眠请求绝不能卸载模型
        mgr.withActiveLongTask("离线剧本预标注") {
            assertTrue(mgr.hasActiveLongTask())
            val unloadedDuringTask = mgr.unloadAllIfIdle("听书空闲 5 分钟自动卸载模型")
            assertFalse("长任务运行期间严禁空闲卸载模型", unloadedDuringTask)
            assertEquals(0, releasedCount)
            assertTrue(mgr.runtimeStatus.value.localLlmLoadedInMemory)
        }

        // 长任务结束后应归零租约并恢复正常空闲卸载能力
        assertFalse(mgr.hasActiveLongTask())
        val unloadedAfterTask = mgr.unloadAllIfIdle("任务结束后空闲卸载")
        assertTrue("长任务结束后应允许正常空闲卸载", unloadedAfterTask)
        assertEquals(1, releasedCount)
        assertEquals(ModelHealthState.UNLOADED, mgr.runtimeStatus.value.healthState)
    }

    @Test
    fun `nested long task leases only release after outermost exits`() = runBlocking {
        val mgr = ModelLifecycleManager(context = null, nerModelData = NerModelData())
        mgr.beginLongTask("外层扫描")
        mgr.beginLongTask("内层复核")
        assertTrue(mgr.hasActiveLongTask())
        mgr.endLongTask()
        assertTrue("仍有外层长任务未结束，租约应继续保持", mgr.hasActiveLongTask())
        mgr.endLongTask()
        assertFalse(mgr.hasActiveLongTask())
    }

    @Test
    fun `chapter fetch retries transient errors and stops on cancellation`() = runBlocking {
        var attempts = 0
        val pulseCount = AtomicInteger(0)
        val recovered = BookScriptPreannotator.fetchParagraphsWithRetry(
            provider = {
                attempts++
                if (attempts < 3) emptyList() else listOf("第一段正文", "第二段正文")
            },
            isCancelled = { false },
            onPulse = { pulseCount.incrementAndGet() },
            maxRetries = 2,
            retryDelaysMs = listOf(1L, 1L)
        )
        assertEquals(3, attempts)
        assertEquals(3, pulseCount.get())
        assertEquals(listOf("第一段正文", "第二段正文"), recovered)

        // 取消时立刻终止重试
        var cancelAttempts = 0
        val cancelledRes = BookScriptPreannotator.fetchParagraphsWithRetry(
            provider = {
                cancelAttempts++
                emptyList()
            },
            isCancelled = { cancelAttempts >= 1 },
            maxRetries = 2,
            retryDelaysMs = listOf(1L, 1L)
        )
        assertEquals(1, cancelAttempts)
        assertTrue(cancelledRes.isEmpty())
    }

    @Test
    fun `batch inference honors cancellation and fires heartbeat pulse`() = runBlocking {
        val pulses = AtomicInteger(0)
        val calls = AtomicInteger(0)
        val fakeBackend = object : LocalLlmBackend {
            override suspend fun chooseSpeaker(
                recentAnnotatedLines: List<String>,
                targetUtterance: String,
                candidates: List<Pair<String, String>>,
                currentParagraph: String?,
                allowBlockForLock: Boolean,
                fewShotExamples: List<com.multitts.assigner.proxy.attribution.CorrectionLearningEngine.FewShotCorrectionExample>
            ): Pair<String, String>? {
                calls.incrementAndGet()
                return "林深" to "mock"
            }

            override suspend fun probeReady(): Boolean = true
            override fun release() {}
        }

        val items = listOf(
            BatchDialogueQuery(index = 0, utterance = "第一句"),
            BatchDialogueQuery(index = 1, utterance = "第二句"),
            BatchDialogueQuery(index = 2, utterance = "第三句")
        )
        val res = fakeBackend.chooseSpeakersBatch(
            items = items,
            recentAnnotatedLines = emptyList(),
            candidates = listOf("林深" to "男", "苏晴" to "女"),
            isCancelled = { calls.get() >= 2 },
            onProgressPulse = { pulses.incrementAndGet() }
        )
        assertEquals(2, res.size)
        assertEquals(2, pulses.get())
    }

    @Test
    fun `user facing prompts and descriptions use original fictional placeholders`() {
        val namePrompt = LocalLlamaServerBackend.buildNameVerificationPrompt(
            candidateName = "陈默道",
            contexts = listOf("陈默道：走吧。"),
            knownRoster = listOf("陈默")
        )
        val auditPrompt = LocalLlamaServerBackend.buildChapterRoleAuditPrompt(
            roleName = "周道长",
            chapterTitle = "第一章",
            excerpt = "周道长微微点头。",
            knownRoster = listOf("周明远"),
            titleCandidates = listOf("周明远"),
            options = SmallModelVerifyOptions()
        )
        val combined = buildString {
            append(namePrompt).append('\n')
            append(auditPrompt).append('\n')
            VerifyScope.entries.forEach { append(it.label).append(it.desc).append('\n') }
        }
        listOf("杨间", "刘小雨", "鬼婴", "周正", "敲门鬼", "王彬", "王海燕").forEach { forbidden ->
            assertFalse("用户可见文案与提示词不应包含旧小说专名: $forbidden", combined.contains(forbidden))
        }
    }
}
