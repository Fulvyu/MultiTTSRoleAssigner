package com.multitts.assigner.data.repo

import android.content.Context
import android.content.SharedPreferences
import com.multitts.assigner.data.model.BookshelfLayoutMode
import com.multitts.assigner.data.model.LegadoConnectionMode
import com.multitts.assigner.data.model.SortMetric
import com.multitts.assigner.data.model.ThemeMode
import com.multitts.assigner.data.model.TierCutoffs
import com.multitts.assigner.data.model.VoiceDisplayOptions
import com.multitts.assigner.data.model.VoicePool
import com.multitts.assigner.data.model.VoicePoolCustomConfig
import com.multitts.assigner.data.model.VoiceSourceScope
import com.multitts.assigner.engine.LlmConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

data class AppSettings(
    val defaultSortMetric: SortMetric = SortMetric.DIALOGUE_COUNT,
    val defaultMinSpeakThreshold: Int = 2,
    val defaultExclusiveHeroCount: Int = 15,
    val defaultIncludeGenericRoles: Boolean = true,
    val excludeAllNarrators: Boolean = true,
    val enableIntervalRecycle: Boolean = true,
    val recycleSafeGapChars: Int = 100_000,
    val tierCutoffs: TierCutoffs = TierCutoffs(),
    val themeMode: ThemeMode = ThemeMode.LIGHT,
    val llmBaseUrl: String = "https://api.deepseek.com/v1",
    val llmApiKey: String = "",
    val llmModel: String = "deepseek-chat",
    val legadoMode: LegadoConnectionMode = LegadoConnectionMode.PROVIDER,
    val legadoCustomPackage: String = "",
    val legadoHttpBaseUrl: String = "http://127.0.0.1:1122",
    val defaultVoiceSourceScope: VoiceSourceScope = VoiceSourceScope.ALL,
    val multiTtsDirUri: String = "",
    val multiTtsDirName: String = "",
    val lastMultiTtsSyncMs: Long = 0L,
    val scanThreadCount: Int = 1,
    val bookshelfLayoutMode: BookshelfLayoutMode = BookshelfLayoutMode.LIST,
    val lastBooksSubTab: Int = 0,
    val showVoiceDecorativeSymbols: Boolean = false,
    val showVoiceSource: Boolean = false,
    val voicePoolConfigs: Map<VoicePool, VoicePoolCustomConfig> = emptyMap()
) {
    /** 聚合后的音色名称与分类显示选项 */
    val voiceDisplayOptions: VoiceDisplayOptions
        get() = VoiceDisplayOptions(
            showDecorativeSymbols = showVoiceDecorativeSymbols,
            showVoiceSource = showVoiceSource,
            poolConfigs = voicePoolConfigs
        )
}

/**
 * 轻量本地配置存储，用于保存默认分配策略、声音区间回收间隔、动态等级切线、主题模式与可选 AI 精修接口配置（绝不硬编码任何 Key）。
 */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("multitts_assigner_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _settings = MutableStateFlow(read())
    val settings: StateFlow<AppSettings> = _settings.asStateFlow()

    private fun decodePoolConfigs(rawJson: String?): Map<VoicePool, VoicePoolCustomConfig> {
        if (rawJson.isNullOrBlank()) return emptyMap()
        val decoded = runCatching {
            json.decodeFromString<Map<String, VoicePoolCustomConfig>>(rawJson)
        }.getOrDefault(emptyMap())
        if (decoded.isEmpty()) return emptyMap()
        val out = LinkedHashMap<VoicePool, VoicePoolCustomConfig>(decoded.size)
        for ((key, cfg) in decoded) {
            val pool = runCatching { VoicePool.valueOf(key) }.getOrNull() ?: continue
            val cleanLabel = cfg.customLabel.trim().take(24)
            if (cleanLabel.isNotEmpty() || !cfg.autoAssignEnabled) {
                out[pool] = VoicePoolCustomConfig(
                    customLabel = cleanLabel,
                    autoAssignEnabled = cfg.autoAssignEnabled
                )
            }
        }
        return out
    }

    private fun normalizePoolConfigs(raw: Map<VoicePool, VoicePoolCustomConfig>): Map<VoicePool, VoicePoolCustomConfig> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<VoicePool, VoicePoolCustomConfig>(raw.size)
        for ((pool, cfg) in raw) {
            val cleanLabel = cfg.customLabel.trim().take(24).let { if (it == pool.label) "" else it }
            if (cleanLabel.isNotEmpty() || !cfg.autoAssignEnabled) {
                out[pool] = VoicePoolCustomConfig(
                    customLabel = cleanLabel,
                    autoAssignEnabled = cfg.autoAssignEnabled
                )
            }
        }
        return out
    }

    private fun read(): AppSettings {
        val sortStr = prefs.getString("defaultSortMetric", SortMetric.DIALOGUE_COUNT.name)
            ?: SortMetric.DIALOGUE_COUNT.name
        val sort = runCatching { SortMetric.valueOf(sortStr) }.getOrDefault(SortMetric.DIALOGUE_COUNT)
        val themeStr = prefs.getString("themeMode", ThemeMode.LIGHT.name) ?: ThemeMode.LIGHT.name
        val theme = runCatching { ThemeMode.valueOf(themeStr) }.getOrDefault(ThemeMode.LIGHT)
        val legadoModeStr = prefs.getString("legadoMode", LegadoConnectionMode.PROVIDER.name)
            ?: LegadoConnectionMode.PROVIDER.name
        val legadoMode = runCatching { LegadoConnectionMode.valueOf(legadoModeStr) }
            .getOrDefault(LegadoConnectionMode.PROVIDER)
        val scopeStr = prefs.getString("defaultVoiceSourceScope", VoiceSourceScope.ALL.name)
            ?: VoiceSourceScope.ALL.name
        val sourceScope = runCatching { VoiceSourceScope.valueOf(scopeStr) }
            .getOrDefault(VoiceSourceScope.ALL)
        val layoutStr = prefs.getString("bookshelfLayoutMode", "LIST") ?: "LIST"
        val layoutMode = when (layoutStr.trim().uppercase()) {
            "GRID" -> BookshelfLayoutMode.GRID
            else -> BookshelfLayoutMode.LIST
        }
        val cutoffs = TierCutoffs(
            sPercent = prefs.getInt("tierSPercent", 10),
            aPercent = prefs.getInt("tierAPercent", 30),
            bPercent = prefs.getInt("tierBPercent", 65),
            cPercent = prefs.getInt("tierCPercent", 85)
        ).normalized()
        return AppSettings(
            defaultSortMetric = sort,
            defaultMinSpeakThreshold = prefs.getInt("defaultMinSpeakThreshold", 2),
            defaultExclusiveHeroCount = prefs.getInt("defaultExclusiveHeroCount", 15),
            defaultIncludeGenericRoles = prefs.getBoolean("defaultIncludeGenericRoles", true),
            excludeAllNarrators = prefs.getBoolean("excludeAllNarrators", true),
            enableIntervalRecycle = prefs.getBoolean("enableIntervalRecycle", true),
            recycleSafeGapChars = prefs.getInt("recycleSafeGapChars", 100_000).coerceIn(10_000, 500_000),
            tierCutoffs = cutoffs,
            themeMode = theme,
            llmBaseUrl = prefs.getString("llmBaseUrl", "https://api.deepseek.com/v1") ?: "https://api.deepseek.com/v1",
            llmApiKey = prefs.getString("llmApiKey", "") ?: "",
            llmModel = prefs.getString("llmModel", "deepseek-chat") ?: "deepseek-chat",
            legadoMode = legadoMode,
            legadoCustomPackage = prefs.getString("legadoCustomPackage", "") ?: "",
            legadoHttpBaseUrl = prefs.getString("legadoHttpBaseUrl", "http://127.0.0.1:1122") ?: "http://127.0.0.1:1122",
            defaultVoiceSourceScope = sourceScope,
            multiTtsDirUri = prefs.getString("multiTtsDirUri", "") ?: "",
            multiTtsDirName = prefs.getString("multiTtsDirName", "") ?: "",
            lastMultiTtsSyncMs = prefs.getLong("lastMultiTtsSyncMs", 0L),
            scanThreadCount = prefs.getInt("scanThreadCount", 1).coerceIn(1, 4),
            bookshelfLayoutMode = layoutMode,
            lastBooksSubTab = prefs.getInt("lastBooksSubTab", 0).coerceIn(0, 1),
            showVoiceDecorativeSymbols = prefs.getBoolean("showVoiceDecorativeSymbols", false),
            showVoiceSource = prefs.getBoolean("showVoiceSource", false),
            voicePoolConfigs = decodePoolConfigs(prefs.getString("voicePoolConfigsJson", null))
        )
    }

    @Synchronized
    fun update(transform: (AppSettings) -> AppSettings) {
        val raw = transform(_settings.value)
        val normalizedPoolConfigs = normalizePoolConfigs(raw.voicePoolConfigs)
        val next = raw.copy(
            defaultMinSpeakThreshold = raw.defaultMinSpeakThreshold.coerceIn(1, 20),
            defaultExclusiveHeroCount = raw.defaultExclusiveHeroCount.coerceIn(0, 100),
            recycleSafeGapChars = raw.recycleSafeGapChars.coerceIn(10_000, 500_000),
            tierCutoffs = raw.tierCutoffs.normalized(),
            llmBaseUrl = raw.llmBaseUrl.trim(),
            llmApiKey = raw.llmApiKey.trim(),
            llmModel = raw.llmModel.trim(),
            legadoCustomPackage = raw.legadoCustomPackage.trim(),
            legadoHttpBaseUrl = raw.legadoHttpBaseUrl.trim().trimEnd('/').ifEmpty { "http://127.0.0.1:1122" },
            scanThreadCount = raw.scanThreadCount.coerceIn(1, 4),
            lastBooksSubTab = raw.lastBooksSubTab.coerceIn(0, 1),
            voicePoolConfigs = normalizedPoolConfigs
        )
        val layoutKey = if (next.bookshelfLayoutMode == BookshelfLayoutMode.GRID) "GRID" else "LIST"
        val poolConfigsJson = if (normalizedPoolConfigs.isEmpty()) {
            ""
        } else {
            json.encodeToString(normalizedPoolConfigs.mapKeys { it.key.name })
        }
        prefs.edit()
            .putString("defaultSortMetric", next.defaultSortMetric.name)
            .putInt("defaultMinSpeakThreshold", next.defaultMinSpeakThreshold)
            .putInt("defaultExclusiveHeroCount", next.defaultExclusiveHeroCount)
            .putBoolean("defaultIncludeGenericRoles", next.defaultIncludeGenericRoles)
            .putBoolean("excludeAllNarrators", next.excludeAllNarrators)
            .putBoolean("enableIntervalRecycle", next.enableIntervalRecycle)
            .putInt("recycleSafeGapChars", next.recycleSafeGapChars)
            .putInt("tierSPercent", next.tierCutoffs.sPercent)
            .putInt("tierAPercent", next.tierCutoffs.aPercent)
            .putInt("tierBPercent", next.tierCutoffs.bPercent)
            .putInt("tierCPercent", next.tierCutoffs.cPercent)
            .putString("themeMode", next.themeMode.name)
            .putString("llmBaseUrl", next.llmBaseUrl)
            .putString("llmApiKey", next.llmApiKey)
            .putString("llmModel", next.llmModel)
            .putString("legadoMode", next.legadoMode.name)
            .putString("legadoCustomPackage", next.legadoCustomPackage)
            .putString("legadoHttpBaseUrl", next.legadoHttpBaseUrl)
            .putString("defaultVoiceSourceScope", next.defaultVoiceSourceScope.name)
            .putString("multiTtsDirUri", next.multiTtsDirUri)
            .putString("multiTtsDirName", next.multiTtsDirName)
            .putLong("lastMultiTtsSyncMs", next.lastMultiTtsSyncMs)
            .putInt("scanThreadCount", next.scanThreadCount)
            .putString("bookshelfLayoutMode", layoutKey)
            .putInt("lastBooksSubTab", next.lastBooksSubTab)
            .putBoolean("showVoiceDecorativeSymbols", next.showVoiceDecorativeSymbols)
            .putBoolean("showVoiceSource", next.showVoiceSource)
            .putString("voicePoolConfigsJson", poolConfigsJson)
            .apply()
        _settings.value = next
    }

    fun currentLlmConfig(): LlmConfig {
        val s = _settings.value
        return LlmConfig(
            baseUrl = s.llmBaseUrl,
            apiKey = s.llmApiKey,
            model = s.llmModel
        )
    }
}
