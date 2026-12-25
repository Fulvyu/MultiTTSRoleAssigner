package com.multitts.assigner.proxy

import com.multitts.assigner.data.db.DecisionHistoryDao
import com.multitts.assigner.data.db.DialogueDecisionLogEntity
import com.multitts.assigner.data.db.ListeningSessionEntity
import com.multitts.assigner.data.repo.DecisionHistoryRepository
import com.multitts.assigner.proxy.bridge.LongSentenceProsodyStabilizer
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.bridge.SonicAudioProcessor
import com.multitts.assigner.proxy.bridge.WavAudioUtils
import com.multitts.assigner.proxy.compat.AttributionDecision
import com.multitts.assigner.proxy.compat.AttributionLogItem
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.Gender
import com.multitts.assigner.proxy.compat.InferenceTier
import com.multitts.assigner.proxy.compat.ProxySettings
import com.multitts.assigner.proxy.compat.SegmentType
import com.multitts.assigner.proxy.compat.UtteranceSegment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class V807DecisionHistoryAndProsodyTest {

    @Test
    fun shortSentenceAndDisabledModeAreNotSplit() {
        val shortText = "我还要考虑一下，至少要等到把几率提高一些。"
        val chunks = LongSentenceProsodyStabilizer.splitForOfflineTts(
            text = shortText,
            enabled = true,
            thresholdChars = 45
        )
        assertEquals(1, chunks.size)
        assertEquals(shortText, chunks[0].text)
        assertFalse(chunks[0].convertedFromComma)

        val longText = "驾驭第二只鬼的方法成功率还是很低，不足百分之二十的几率，你敢尝试，我还要考虑一下，至少要等到把几率提高一些我才会去冒险尝试。"
        val disabledChunks = LongSentenceProsodyStabilizer.splitForOfflineTts(
            text = longText,
            enabled = false,
            thresholdChars = 45
        )
        assertEquals(1, disabledChunks.size)
        assertEquals(longText, disabledChunks[0].text)
    }

    @Test
    fun videoLongCommaSentencesSplitBalancedAndConvertCommaToPeriod() {
        val sentence1 = "驾驭第二只鬼的方法成功率还是很低，不足百分之二十的几率，你敢尝试，我还要考虑一下，至少要等到把几率提高一些我才会去冒险尝试。"
        val chunks1 = LongSentenceProsodyStabilizer.splitForOfflineTts(
            text = sentence1,
            enabled = true,
            thresholdChars = 45
        )
        assertEquals("62字连串逗号句在45字阈值下应仅切1刀分为2片", 2, chunks1.size)
        assertTrue("片1长度应 <= 45，实际=${chunks1[0].text.length}", chunks1[0].text.length <= 45)
        assertTrue("片2长度应 <= 45，实际=${chunks1[1].text.length}", chunks1[1].text.length <= 45)
        assertTrue("片1逗号切点应转为句号收尾", chunks1[0].text.endsWith("。"))
        assertTrue(chunks1[0].convertedFromComma)
        assertTrue(chunks1[0].pauseAfterMs > 0)
        assertFalse(chunks1[1].convertedFromComma)
        assertEquals(0, chunks1[1].pauseAfterMs)
        assertTrue("我还要考虑一下应在片2前半段安全位置", chunks1[1].text.startsWith("我还要考虑一下"))

        val sentence2 = "而且我暂时等一下还是能行的，反正名额在那里，那个王小明也不会不认账，你先去试试水，回头告诉我一下具体的过程，事后我会根据自身的情况，去考虑什么时候去……"
        val chunks2 = LongSentenceProsodyStabilizer.splitForOfflineTts(
            text = sentence2,
            enabled = true,
            thresholdChars = 45
        )
        assertEquals("78字连串逗号句在45字阈值下应仅切1刀分为2片", 2, chunks2.size)
        assertTrue("片1长度应 <= 45，实际=${chunks2[0].text.length}", chunks2[0].text.length <= 45)
        assertTrue("片2长度应 <= 45，实际=${chunks2[1].text.length}", chunks2[1].text.length <= 45)
        assertTrue("片1逗号切点应转为句号收尾", chunks2[0].text.endsWith("。"))
        assertTrue(chunks2[0].convertedFromComma)
        assertTrue("具体的过程应在片2前半段安全位置", chunks2[1].text.contains("具体的过程"))

        // 精细 35 字阈值下应分为 3 片，每片 <= 35 字
        val fineChunks2 = LongSentenceProsodyStabilizer.splitForOfflineTts(
            text = sentence2,
            enabled = true,
            thresholdChars = 35
        )
        assertEquals(3, fineChunks2.size)
        assertTrue(fineChunks2.all { it.text.length <= 35 })
    }

    @Test
    fun naturalSentenceBoundaryPreservesOriginalPunctuationAndMarkupUntouched() {
        val multiSentence = "今天晚上的风很大，路上的行人都裹紧外套匆匆往家赶。杨间站在路口沉默了一会儿，然后缓缓转身走向了小区深处。"
        val chunks = LongSentenceProsodyStabilizer.splitForOfflineTts(multiSentence, enabled = true, thresholdChars = 45)
        assertEquals(2, chunks.size)
        assertFalse("天然句号切分不应标为逗号转换", chunks[0].convertedFromComma)
        assertTrue(chunks[0].text.endsWith("。"))

        val markupText = "杨间道：“<<杨间>>驾驭第二只鬼的方法成功率还是很低，不足百分之二十的几率，你敢尝试，我还要考虑一下，至少要等到把几率提高一些我才会去冒险尝试。”"
        val markupChunks = LongSentenceProsodyStabilizer.splitForOfflineTts(markupText, enabled = true, thresholdChars = 45)
        assertEquals("含 <<角色名>> 整段标注文本不应在拆片器里被硬拆", 1, markupChunks.size)
    }

    @Test
    fun batchRoutingPlanFallsBackToSegmentedWhenLongSentenceProtectionTriggers() {
        val downstream = MultiTtsDownstreamClient(context = null)
        val longDialogue = "驾驭第二只鬼的方法成功率还是很低，不足百分之二十的几率，你敢尝试，我还要考虑一下，至少要等到把几率提高一些我才会去冒险尝试。"
        val dec = AttributionDecision(
            segment = UtteranceSegment(0, SegmentType.DIALOGUE, longDialogue, "“$longDialogue”", 0, longDialogue.length + 2),
            speakerKey = "杨间",
            speakerDisplayName = "杨间",
            assignedVoiceId = "bdetts_qiyi",
            assignedVoiceName = "祁煜",
            gender = Gender.MALE,
            confidence = 0.99,
            tierUsed = InferenceTier.STATE_MACHINE,
            reason = "L1前置显式说话人(杨间道)"
        )
        val settingsOn = ProxySettings(
            downstreamMode = DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH,
            enableLongSentenceProsodyProtection = true,
            longSentenceSplitThreshold = 45
        )
        val settingsOff = settingsOn.copy(enableLongSentenceProsodyProtection = false)

        assertEquals(
            MultiTtsDownstreamClient.BatchRoutingPlan.SEGMENTED_HYBRID_ROUTING,
            downstream.inspectBatchRoutingPlan(listOf(dec), settingsOn, null, "杨间道：“$longDialogue”")
        )
        assertEquals(
            MultiTtsDownstreamClient.BatchRoutingPlan.WHOLE_PARAGRAPH_MARKUP_PASSTHROUGH,
            downstream.inspectBatchRoutingPlan(listOf(dec), settingsOff, null, "杨间道：“$longDialogue”")
        )
    }

    @Test
    fun trimSilenceForSeamlessJoinCutsExcessPaddingAndPreservesVoiceBody() {
        val sampleRate = 24000
        val leadSilence = sampleRate * 300 / 1000
        val voiceSamples = sampleRate * 400 / 1000
        val tailSilence = sampleRate * 500 / 1000
        val total = leadSilence + voiceSamples + tailSilence
        val pcm = ByteArray(total * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until voiceSamples) {
            val s = (sin(2.0 * PI * 220.0 * i / sampleRate) * 14000.0).toInt().toShort()
            bb.putShort((leadSilence + i) * 2, s)
        }
        val wav = WavAudioUtils.wrapPcmAsWav(pcm, sampleRate, 1, 16)

        val trimmedTail = WavAudioUtils.trimTrailingSilenceForSeamlessJoin(wav, keepTailMs = 45, fadeOutMs = 4)
        val parsedTail = WavAudioUtils.parseWavOrNull(trimmedTail)!!
        val tailSamplesCount = parsedTail.pcmBytes.size / 2
        val expectedAfterTailTrim = leadSilence + voiceSamples + (sampleRate * 45 / 1000)
        assertTrue(
            "尾部500ms静音应被裁至约45ms，actual=$tailSamplesCount expected=$expectedAfterTailTrim",
            abs(tailSamplesCount - expectedAfterTailTrim) <= 4
        )
        // 检查末样本淡出归零防咔嗒声
        val lastSample = ByteBuffer.wrap(parsedTail.pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            .getShort((tailSamplesCount - 1) * 2).toInt()
        assertEquals(0, lastSample)

        val trimmedLead = WavAudioUtils.trimLeadingSilenceForSeamlessJoin(trimmedTail, keepHeadMs = 20, fadeInMs = 4)
        val parsedBoth = WavAudioUtils.parseWavOrNull(trimmedLead)!!
        val bothSamplesCount = parsedBoth.pcmBytes.size / 2
        val expectedFinal = (sampleRate * 20 / 1000) + voiceSamples + (sampleRate * 45 / 1000)
        assertTrue(
            "片首300ms静音应被裁至约20ms，actual=$bothSamplesCount expected=$expectedFinal",
            abs(bothSamplesCount - expectedFinal) <= 4
        )
    }

    @Test
    fun sonic48kHzLoudLowPitchDoesNotOverflowInt() {
        val sampleRate = 48000
        val count = sampleRate / 2 // 0.5s
        val pcm = ByteArray(count * 2)
        val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        // 80Hz 大振幅正弦波在 48kHz 下周期=600，旧 Int 乘法会溢出
        for (i in 0 until count) {
            val s = (sin(2.0 * PI * 80.0 * i / sampleRate) * 30000.0).toInt().toShort()
            bb.putShort(i * 2, s)
        }
        val out = SonicAudioProcessor.processMono16(pcm, sampleRate, speed = 1.35f, pitch = 1.0f)
        val outSamples = out.size / 2
        val expectedSamples = (count / 1.35f).toInt()
        assertTrue(
            "48kHz 1.35x 变速输出长度应接近预期，actual=$outSamples expected=$expectedSamples",
            abs(outSamples - expectedSamples) < sampleRate / 10
        )
    }

    @Test
    fun decisionHistoryRepositoryAggregatesByDateAndBookAndCountsCorrectionsOnce() = runBlocking {
        val fakeDao = InMemoryDecisionHistoryDao()
        val repo = DecisionHistoryRepository(fakeDao)

        val day1T1 = 1_766_620_800_000L // 固定时间戳
        val day1T2 = day1T1 + 60_000L
        val day2T1 = day1T1 + 25L * 60 * 60 * 1000L

        val loggedExplicit = repo.recordDecision(
            sampleLog("神秘复苏", "我还要考虑一下", "杨间", "L1前置显式说话人(杨间道)", isDifficult = false, ts = day1T1)
        )
        val loggedDifficult = repo.recordDecision(
            sampleLog("神秘复苏", "你，为什么之前要拒绝？", "张韩", "智能切换→精准小LLM裁决", isDifficult = true, ts = day1T2)
        )
        // 同日另一本书 -> 应另起一条一级听书记录
        repo.recordDecision(
            sampleLog("诡秘之主", "赞美愚者。", "克莱恩", "L1前置显式说话人(克莱恩道)", isDifficult = false, ts = day1T2 + 1000L)
        )
        // 隔日同一本书 -> 应另起一条一级听书记录
        repo.recordDecision(
            sampleLog("神秘复苏", "回头告诉我一下具体的过程", "杨间", "L1前置显式说话人(杨间道)", isDifficult = false, ts = day2T1)
        )

        val sessions = repo.observeSessions().first()
        assertEquals("应聚合为 3 条一级听书记录（同日两书 + 隔日一书）", 3, sessions.size)
        val day1Mysterious = sessions.first { it.id == loggedExplicit.sessionId }
        assertEquals(loggedExplicit.sessionId, loggedDifficult.sessionId)
        assertEquals("同一天同一本书的两条对话（含 xxx道）应全部计入", 2, day1Mysterious.dialogueCount)
        assertEquals(0, day1Mysterious.manualCorrectionCount)

        // 对同一条对话人工纠偏两次，人工修正次数应按修正条数精确统计为 1
        repo.recordManualCorrection(loggedDifficult.id, loggedDifficult.sessionId, "杨间", "祁煜", "bdetts_qiyi")
        repo.recordManualCorrection(loggedDifficult.id, loggedDifficult.sessionId, "张韩", "青年男", "bytedance_BV123_24k")

        val updatedSession = repo.getSessionById(loggedExplicit.sessionId)!!
        assertEquals(2, updatedSession.dialogueCount)
        assertEquals(1, updatedSession.manualCorrectionCount)

        val detailLogs = repo.observeLogsForSession(loggedExplicit.sessionId).first()
        assertEquals(2, detailLogs.size)
        assertTrue(detailLogs.any { it.id == loggedExplicit.id && !it.isDifficultCase })
        assertTrue(detailLogs.any { it.id == loggedDifficult.id && it.isManuallyCorrected && it.reason == "人工已纠偏" })

        // 验证 60 天过期清理
        val deleted = repo.purgeExpiredSessions(nowMs = day1T1 + 61L * 24 * 60 * 60 * 1000L)
        assertEquals("61天后早于截止时间的2条旧记录应被清理", 2, deleted)
        val remaining = repo.observeSessions().first()
        assertEquals(1, remaining.size)
    }

    private fun sampleLog(
        book: String,
        utterance: String,
        speaker: String,
        reason: String,
        isDifficult: Boolean,
        ts: Long
    ): AttributionLogItem = AttributionLogItem(
        id = 0L,
        timestampMs = ts,
        bookName = book,
        segmentType = SegmentType.DIALOGUE,
        utteranceText = utterance,
        contextSnippet = utterance,
        speakerName = speaker,
        speakerKey = speaker,
        assignedVoiceId = "v1",
        assignedVoiceName = "音色1",
        confidence = 0.95,
        tierUsed = InferenceTier.STATE_MACHINE,
        reason = reason,
        isAmbiguous = isDifficult,
        latencyMs = 5L,
        isDifficultCase = isDifficult
    )

    private class InMemoryDecisionHistoryDao : DecisionHistoryDao {
        private var nextSessionId = 1L
        private var nextLogId = 1L
        private val sessionsFlow = MutableStateFlow<List<ListeningSessionEntity>>(emptyList())
        private val logsFlow = MutableStateFlow<List<DialogueDecisionLogEntity>>(emptyList())

        override fun observeAllSessions(): Flow<List<ListeningSessionEntity>> =
            sessionsFlow.map { list -> list.sortedWith(compareByDescending<ListeningSessionEntity> { it.lastUpdatedAtMs }.thenByDescending { it.id }) }

        override suspend fun findSessionByDateAndBook(sessionDate: String, bookName: String): ListeningSessionEntity? =
            sessionsFlow.value.firstOrNull { it.sessionDate == sessionDate && it.bookName == bookName }

        override suspend fun getSessionById(sessionId: Long): ListeningSessionEntity? =
            sessionsFlow.value.firstOrNull { it.id == sessionId }

        override suspend fun insertSession(entity: ListeningSessionEntity): Long {
            if (findSessionByDateAndBook(entity.sessionDate, entity.bookName) != null) return -1L
            val id = nextSessionId++
            sessionsFlow.value = sessionsFlow.value + entity.copy(id = id)
            return id
        }

        override suspend fun syncSessionCounts(sessionId: Long, updatedAtMs: Long) {
            val sessionLogs = logsFlow.value.filter { it.sessionId == sessionId }
            val total = sessionLogs.size
            val corrected = sessionLogs.count { it.isManuallyCorrected }
            sessionsFlow.value = sessionsFlow.value.map { s ->
                if (s.id == sessionId) {
                    s.copy(
                        dialogueCount = total,
                        manualCorrectionCount = corrected,
                        lastUpdatedAtMs = maxOf(s.lastUpdatedAtMs, updatedAtMs)
                    )
                } else s
            }
        }

        override fun observeLogsBySession(sessionId: Long): Flow<List<DialogueDecisionLogEntity>> =
            logsFlow.map { list ->
                list.filter { it.sessionId == sessionId }
                    .sortedWith(compareByDescending<DialogueDecisionLogEntity> { it.timestampMs }.thenByDescending { it.id })
            }

        override fun observeRecentLogs(limit: Int): Flow<List<DialogueDecisionLogEntity>> =
            logsFlow.map { list ->
                list.sortedWith(compareByDescending<DialogueDecisionLogEntity> { it.timestampMs }.thenByDescending { it.id })
                    .take(limit)
            }

        override suspend fun getLogById(logId: Long): DialogueDecisionLogEntity? =
            logsFlow.value.firstOrNull { it.id == logId }

        override suspend fun insertLog(entity: DialogueDecisionLogEntity): Long {
            val id = nextLogId++
            logsFlow.value = logsFlow.value + entity.copy(id = id)
            return id
        }

        override suspend fun markLogManuallyCorrected(
            logId: Long,
            speakerName: String,
            speakerKey: String,
            assignedVoiceId: String,
            assignedVoiceName: String,
            reason: String
        ): Int {
            var count = 0
            logsFlow.value = logsFlow.value.map { l ->
                if (l.id == logId) {
                    count++
                    l.copy(
                        speakerName = speakerName,
                        speakerKey = speakerKey,
                        assignedVoiceId = assignedVoiceId,
                        assignedVoiceName = assignedVoiceName,
                        reason = reason,
                        isAmbiguous = false,
                        confidence = 1.0,
                        isManuallyCorrected = true
                    )
                } else l
            }
            return count
        }

        override suspend fun deleteSessionById(sessionId: Long) {
            sessionsFlow.value = sessionsFlow.value.filterNot { it.id == sessionId }
            logsFlow.value = logsFlow.value.filterNot { it.sessionId == sessionId }
        }

        override suspend fun deleteAllSessions() {
            sessionsFlow.value = emptyList()
            logsFlow.value = emptyList()
        }

        override suspend fun deleteSessionsOlderThan(cutoffMs: Long): Int {
            val expiredIds = sessionsFlow.value.filter { it.lastUpdatedAtMs < cutoffMs }.map { it.id }.toSet()
            sessionsFlow.value = sessionsFlow.value.filterNot { it.id in expiredIds }
            logsFlow.value = logsFlow.value.filterNot { it.sessionId in expiredIds }
            return expiredIds.size
        }
    }
}
