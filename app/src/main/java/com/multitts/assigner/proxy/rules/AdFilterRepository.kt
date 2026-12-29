package com.multitts.assigner.proxy.rules

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 广告与非正文过滤配置仓库：
 *   1. 持久化用户的自定义屏蔽规则与防误杀白名单（`filesDir/ad_filter/`）；
 *   2. 维护内存环形拦截日志流（最近 80 条），支持在 UI 随时回看并一键「误杀加白」；
 *   3. 暴露单调递增的规则版本号，用于通知音频预读缓存自动失效。
 */
class AdFilterRepository(
    private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val baseDir: File by lazy {
        File(context.filesDir, "ad_filter").apply { mkdirs() }
    }

    private val _customRules = MutableStateFlow<List<CustomAdFilterRule>>(emptyList())
    val customRules: StateFlow<List<CustomAdFilterRule>> = _customRules.asStateFlow()

    private val _whitelist = MutableStateFlow<List<AdWhitelistEntry>>(emptyList())
    val whitelist: StateFlow<List<AdWhitelistEntry>> = _whitelist.asStateFlow()

    private val _recentLogs = MutableStateFlow<List<AdFilterLogEntry>>(emptyList())
    val recentLogs: StateFlow<List<AdFilterLogEntry>> = _recentLogs.asStateFlow()

    private val logIdGen = AtomicLong(1L)
    private val logDeque = ArrayDeque<AdFilterLogEntry>(MAX_RECENT_LOGS + 4)
    private val versionCounter = AtomicLong(1L)

    fun currentVersion(): Long = versionCounter.get()

    fun currentCustomRules(): List<CustomAdFilterRule> = _customRules.value

    fun currentWhitelist(): List<AdWhitelistEntry> = _whitelist.value

    fun initializeAsync() {
        scope.launch {
            reloadFromDisk()
        }
    }

    suspend fun reloadFromDisk() = withContext(Dispatchers.IO) {
        val loadedRules = readListOrEmpty<CustomAdFilterRule>(File(baseDir, CUSTOM_RULES_FILE))
        val loadedWhite = readListOrEmpty<AdWhitelistEntry>(File(baseDir, WHITELIST_FILE))
        _customRules.value = loadedRules
        _whitelist.value = loadedWhite
        versionCounter.incrementAndGet()
    }

    suspend fun addCustomRule(
        name: String,
        pattern: String,
        isRegex: Boolean,
        wholeParagraph: Boolean
    ): CustomAdFilterRule = withContext(Dispatchers.IO) {
        val cleanPat = pattern.trim()
        require(cleanPat.isNotEmpty()) { "屏蔽内容不能为空" }
        if (isRegex) {
            runCatching { Regex(cleanPat) }.getOrElse { e ->
                throw IllegalArgumentException("正则表达式语法有误：${e.message}")
            }
        }
        val item = CustomAdFilterRule(
            id = "ad_${UUID.randomUUID().toString().take(8)}",
            name = name.trim().ifBlank { cleanPat.take(20) },
            pattern = cleanPat,
            isRegex = isRegex,
            wholeParagraph = wholeParagraph,
            enabled = true
        )
        val next = listOf(item) + _customRules.value
        persistCustomRules(next)
        item
    }

    suspend fun updateCustomRule(updated: CustomAdFilterRule) = withContext(Dispatchers.IO) {
        val cleanPat = updated.pattern.trim()
        require(cleanPat.isNotEmpty()) { "屏蔽内容不能为空" }
        if (updated.isRegex) {
            runCatching { Regex(cleanPat) }.getOrElse { e ->
                throw IllegalArgumentException("正则表达式语法有误：${e.message}")
            }
        }
        val next = _customRules.value.map {
            if (it.id == updated.id) updated.copy(
                name = updated.name.trim().ifBlank { cleanPat.take(20) },
                pattern = cleanPat
            ) else it
        }
        persistCustomRules(next)
    }

    suspend fun toggleCustomRule(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val next = _customRules.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        persistCustomRules(next)
    }

    suspend fun deleteCustomRule(id: String) = withContext(Dispatchers.IO) {
        val next = _customRules.value.filterNot { it.id == id }
        persistCustomRules(next)
    }

    suspend fun addWhitelistEntry(phrase: String, isRegex: Boolean = false): AdWhitelistEntry =
        withContext(Dispatchers.IO) {
            val clean = phrase.trim()
            require(clean.isNotEmpty()) { "白名单内容不能为空" }
            if (isRegex) {
                runCatching { Regex(clean) }.getOrElse { e ->
                    throw IllegalArgumentException("正则表达式语法有误：${e.message}")
                }
            }
            val existing = _whitelist.value.firstOrNull {
                it.phrase.equals(clean, ignoreCase = true) && it.isRegex == isRegex
            }
            if (existing != null) {
                if (!existing.enabled) {
                    toggleWhitelistEntry(existing.id, true)
                }
                return@withContext existing.copy(enabled = true)
            }
            val item = AdWhitelistEntry(
                id = "wl_${UUID.randomUUID().toString().take(8)}",
                phrase = clean,
                isRegex = isRegex,
                enabled = true
            )
            val next = listOf(item) + _whitelist.value
            persistWhitelist(next)
            item
        }

    suspend fun toggleWhitelistEntry(id: String, enabled: Boolean) = withContext(Dispatchers.IO) {
        val next = _whitelist.value.map { if (it.id == id) it.copy(enabled = enabled) else it }
        persistWhitelist(next)
    }

    suspend fun deleteWhitelistEntry(id: String) = withContext(Dispatchers.IO) {
        val next = _whitelist.value.filterNot { it.id == id }
        persistWhitelist(next)
    }

    /** 供应用备份恢复时一次性导入 */
    suspend fun replaceAllFromBackup(
        rules: List<CustomAdFilterRule>,
        whitelistEntries: List<AdWhitelistEntry>
    ) = withContext(Dispatchers.IO) {
        persistCustomRules(rules)
        persistWhitelist(whitelistEntries)
    }

    fun recordFilterLog(
        bookName: String,
        result: NoiseFilterResult,
        source: String
    ) {
        if (result.action == NoiseAction.KEEP) return
        val entry = AdFilterLogEntry(
            id = logIdGen.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            bookName = bookName.ifBlank { "默认小说" },
            rawText = result.rawText.trim().take(240),
            cleanedText = result.cleanedText.trim().take(240),
            action = result.action,
            category = result.category,
            source = source,
            reason = result.reason
        )
        synchronized(logDeque) {
            // 避免极短时间内同一段预读+实播重复刷屏
            val dup = logDeque.lastOrNull()
            if (dup != null && dup.rawText == entry.rawText && dup.action == entry.action &&
                (entry.timestampMs - dup.timestampMs) < 3_000L
            ) {
                return
            }
            if (logDeque.size >= MAX_RECENT_LOGS) {
                logDeque.removeFirst()
            }
            logDeque.addLast(entry)
            _recentLogs.value = logDeque.reversed()
        }
    }

    fun clearRecentLogs() {
        synchronized(logDeque) {
            logDeque.clear()
            _recentLogs.value = emptyList()
        }
    }

    private fun persistCustomRules(list: List<CustomAdFilterRule>) {
        writeAtomic(File(baseDir, CUSTOM_RULES_FILE), json.encodeToString(list))
        _customRules.value = list
        versionCounter.incrementAndGet()
    }

    private fun persistWhitelist(list: List<AdWhitelistEntry>) {
        writeAtomic(File(baseDir, WHITELIST_FILE), json.encodeToString(list))
        _whitelist.value = list
        versionCounter.incrementAndGet()
    }

    private fun writeAtomic(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, StandardCharsets.UTF_8)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            target.writeText(content, StandardCharsets.UTF_8)
            tmp.delete()
        }
    }

    private inline fun <reified T> readListOrEmpty(file: File): List<T> {
        if (!file.exists() || !file.isFile) return emptyList()
        return runCatching {
            json.decodeFromString<List<T>>(file.readText(StandardCharsets.UTF_8))
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val CUSTOM_RULES_FILE = "custom_ad_rules.json"
        private const val WHITELIST_FILE = "ad_whitelist.json"
        private const val MAX_RECENT_LOGS = 80
    }
}
