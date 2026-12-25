package com.multitts.assigner.data.repo

import com.multitts.assigner.data.db.DecisionHistoryDao
import com.multitts.assigner.data.db.DialogueDecisionLogEntity
import com.multitts.assigner.data.db.ListeningSessionEntity
import com.multitts.assigner.proxy.compat.AttributionLogItem
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 听书记录（一级）与对话判定记录（二级）持久化仓库：
 *   1. 按「日期 yyyy-MM-dd + 书名」聚合生成一级听书记录，持久统计判定对话次数与人工修正次数；
 *   2. 收录全部非旁白对话（包含带 xxx道/xxx说 的显式对话、心理独白、系统提示）；
 *   3. 自动清理超过 60 天的旧听书记录（通过外键 CASCADE 级联清理明细），支持手动单条删除或清空全部。
 */
class DecisionHistoryRepository(
    private val dao: DecisionHistoryDao
) {
    private val writeMutex = Mutex()

    @Volatile
    private var lastPurgeAtMs: Long = 0L

    fun observeSessions(): Flow<List<ListeningSessionEntity>> = dao.observeAllSessions()

    fun observeLogsForSession(sessionId: Long): Flow<List<AttributionLogItem>> =
        dao.observeLogsBySession(sessionId).map { list -> list.map { it.toLogItem() } }

    fun observeRecentLogs(limit: Int = 50): Flow<List<AttributionLogItem>> =
        dao.observeRecentLogs(limit).map { list -> list.map { it.toLogItem() } }

    suspend fun getSessionById(sessionId: Long): ListeningSessionEntity? =
        dao.getSessionById(sessionId)

    suspend fun recordDecision(item: AttributionLogItem): AttributionLogItem = writeMutex.withLock {
        val nowMs = item.timestampMs.takeIf { it > 0L } ?: System.currentTimeMillis()
        maybePurgeExpiredLocked(nowMs)

        val safeBook = item.bookName.trim().ifEmpty { "默认小说" }
        val dateStr = formatDateKey(nowMs)

        val sessionId = ensureSessionLocked(dateStr, safeBook, nowMs)
        val insertedId = dao.insertLog(
            DialogueDecisionLogEntity(
                sessionId = sessionId,
                timestampMs = nowMs,
                bookName = safeBook,
                segmentType = item.segmentType.name,
                utteranceText = item.utteranceText,
                contextSnippet = item.contextSnippet,
                speakerName = item.speakerName,
                speakerKey = item.speakerKey,
                assignedVoiceId = item.assignedVoiceId,
                assignedVoiceName = item.assignedVoiceName,
                confidence = item.confidence,
                tierUsed = item.tierUsed.name,
                reason = item.reason,
                isAmbiguous = item.isAmbiguous,
                latencyMs = item.latencyMs,
                isDifficultCase = item.isDifficultCase,
                charOffset = item.charOffset,
                isManuallyCorrected = item.isManuallyCorrected
            )
        )
        dao.syncSessionCounts(sessionId, nowMs)
        item.copy(id = insertedId, sessionId = sessionId, bookName = safeBook, timestampMs = nowMs)
    }

    suspend fun recordManualCorrection(
        logId: Long,
        sessionIdHint: Long,
        newSpeakerName: String,
        newVoiceName: String,
        newVoiceId: String
    ): Boolean = writeMutex.withLock {
        val existing = dao.getLogById(logId)
        val targetSessionId = existing?.sessionId ?: sessionIdHint
        val updatedRows = dao.markLogManuallyCorrected(
            logId = logId,
            speakerName = newSpeakerName,
            speakerKey = newSpeakerName,
            assignedVoiceId = newVoiceId,
            assignedVoiceName = newVoiceName,
            reason = "人工已纠偏"
        )
        if (updatedRows > 0 && targetSessionId > 0L) {
            // 仅刷新统计计数，不篡改该次听书记录原本的最后听书时间戳
            dao.syncSessionCounts(targetSessionId, 0L)
            true
        } else {
            false
        }
    }

    suspend fun deleteSession(sessionId: Long) = writeMutex.withLock {
        dao.deleteSessionById(sessionId)
    }

    suspend fun clearAllHistory() = writeMutex.withLock {
        dao.deleteAllSessions()
    }

    suspend fun purgeExpiredSessions(nowMs: Long = System.currentTimeMillis()): Int = writeMutex.withLock {
        val cutoffMs = nowMs - RETENTION_DAYS * MILLIS_PER_DAY
        lastPurgeAtMs = nowMs
        dao.deleteSessionsOlderThan(cutoffMs)
    }

    private suspend fun ensureSessionLocked(dateStr: String, bookName: String, nowMs: Long): Long {
        dao.findSessionByDateAndBook(dateStr, bookName)?.let { return it.id }
        val inserted = dao.insertSession(
            ListeningSessionEntity(
                sessionDate = dateStr,
                bookName = bookName,
                dialogueCount = 0,
                manualCorrectionCount = 0,
                createdAtMs = nowMs,
                lastUpdatedAtMs = nowMs
            )
        )
        if (inserted > 0L) return inserted
        return dao.findSessionByDateAndBook(dateStr, bookName)?.id
            ?: error("无法创建听书记录($dateStr / $bookName)")
    }

    private suspend fun maybePurgeExpiredLocked(nowMs: Long) {
        if (lastPurgeAtMs > 0L && nowMs - lastPurgeAtMs < PURGE_INTERVAL_MS) return
        lastPurgeAtMs = nowMs
        val cutoffMs = nowMs - RETENTION_DAYS * MILLIS_PER_DAY
        runCatching { dao.deleteSessionsOlderThan(cutoffMs) }
    }

    companion object {
        const val RETENTION_DAYS = 60L
        private const val MILLIS_PER_DAY = 24L * 60L * 60L * 1000L
        private const val PURGE_INTERVAL_MS = 12L * 60L * 60L * 1000L
        private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

        fun formatDateKey(timestampMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
            val localDate: LocalDate = Instant.ofEpochMilli(timestampMs).atZone(zoneId).toLocalDate()
            return localDate.format(DATE_FORMATTER)
        }
    }
}
