package com.multitts.assigner.proxy.data

import android.content.Context
import com.multitts.assigner.proxy.compat.DownstreamMode
import com.multitts.assigner.proxy.compat.InferenceMode
import com.multitts.assigner.proxy.compat.ProxySettings
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 听书代理配置持久化仓库（独立 SharedPreferences 存储，与配角扫描设置互不干扰）。
 */
class ProxySettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("smart_proxy_prefs", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val _flow = MutableStateFlow(loadInitial())
    val settingsFlow: StateFlow<ProxySettings> = _flow.asStateFlow()

    fun currentSettings(): ProxySettings = _flow.value

    fun update(transform: (ProxySettings) -> ProxySettings) {
        val next = transform(_flow.value)
        _flow.value = next
        prefs.edit().putString(KEY_JSON, json.encodeToString(next)).apply()
    }

    fun setInferenceMode(mode: InferenceMode) {
        update { it.copy(inferenceMode = mode) }
    }

    private fun loadInitial(): ProxySettings {
        val raw = prefs.getString(KEY_JSON, null)
            ?: return ProxySettings(markupModeMigratedV62 = true, directModeMigratedV72 = true)
        val parsed = runCatching { json.decodeFromString<ProxySettings>(raw) }
            .getOrDefault(ProxySettings(markupModeMigratedV62 = true, directModeMigratedV72 = true))
        if (!parsed.directModeMigratedV72) {
            val migratedMode = if (parsed.downstreamMode == DownstreamMode.MULTITTS_MARKUP_PASSTHROUGH) {
                DownstreamMode.DIRECT_ANDROID_TTS
            } else {
                parsed.downstreamMode
            }
            val updated = parsed.copy(
                downstreamMode = migratedMode,
                useDownstreamForwarder = true,
                markupModeMigratedV62 = true,
                directModeMigratedV72 = true
            )
            prefs.edit().putString(KEY_JSON, json.encodeToString(updated)).apply()
            return updated
        }
        return parsed
    }

    companion object {
        private const val KEY_JSON = "proxy_settings_json"
    }
}
