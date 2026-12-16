package com.multitts.assigner

import android.app.Application
import androidx.room.Room
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.repo.AppRepository
import com.multitts.assigner.data.repo.SettingsStore
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.ProxyBridgeSync
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.LegadoHttpTtsServer
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.bridge.ProxyDiagnosticsTracker
import com.multitts.assigner.proxy.compat.VoicePackCodec
import com.multitts.assigner.proxy.data.ProxySettingsStore
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.proxy.rules.AudioEffectDecoder
import com.multitts.assigner.proxy.rules.SoundAndRuleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class MultiTtsApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val database: AppDatabase by lazy {
        Room.databaseBuilder(
            applicationContext,
            AppDatabase::class.java,
            "multitts_assigner.db"
        )
            .addMigrations(
                AppDatabase.MIGRATION_1_2,
                AppDatabase.MIGRATION_2_3,
                AppDatabase.MIGRATION_3_4,
                AppDatabase.MIGRATION_4_5
            )
            .build()
    }

    val settingsStore: SettingsStore by lazy {
        SettingsStore(applicationContext)
    }

    val proxySettingsStore: ProxySettingsStore by lazy {
        ProxySettingsStore(applicationContext)
    }

    val nerModelData: NerModelData by lazy {
        applicationContext.assets.open("ner_model.json").use { NerModelData.load(it) }
    }

    val modelLifecycleManager: ModelLifecycleManager by lazy {
        ModelLifecycleManager(applicationContext, nerModelData)
    }

    val repository: AppRepository by lazy {
        AppRepository(applicationContext, database, settingsStore, modelLifecycleManager)
    }

    val roleRegistry: RoleRegistry by lazy {
        val defaultVoices = runCatching {
            applicationContext.assets.open("voice_catalog.json").use { VoicePackCodec.loadCatalogJson(it) }
        }.getOrDefault(emptyList())
        RoleRegistry(nerModelData, initialVoices = defaultVoices)
    }

    val soundAndRuleRepository: SoundAndRuleRepository by lazy {
        SoundAndRuleRepository(applicationContext)
    }

    val audioEffectDecoder: AudioEffectDecoder by lazy {
        AudioEffectDecoder()
    }

    val stateMachine: DialogueStateMachine by lazy {
        DialogueStateMachine(nerModelData, roleRegistry).apply {
            commonBigrams = loadCommonBigrams()
        }
    }

    val coordinator: AttributionCoordinator by lazy {
        AttributionCoordinator(
            roleRegistry = roleRegistry,
            stateMachine = stateMachine,
            modelLifecycleManager = modelLifecycleManager,
            soundAndRuleEngine = soundAndRuleRepository.engine
        ).apply {
            bookGroupResolver = { requested -> proxyBridgeSync.resolveBookGroup(requested) }
        }
    }

    val diagnostics: ProxyDiagnosticsTracker by lazy {
        ProxyDiagnosticsTracker()
    }

    val downstreamClient: MultiTtsDownstreamClient by lazy {
        MultiTtsDownstreamClient(applicationContext, soundAndRuleRepository, audioEffectDecoder)
    }

    val httpServer: LegadoHttpTtsServer by lazy {
        LegadoHttpTtsServer(coordinator, downstreamClient, diagnostics) { proxySettingsStore.currentSettings() }
    }

    val proxyBridgeSync: ProxyBridgeSync by lazy {
        ProxyBridgeSync(
            context = applicationContext,
            db = database,
            repository = repository,
            proxySettingsStore = proxySettingsStore,
            roleRegistry = roleRegistry,
            appScope = appScope
        )
    }

    override fun onCreate() {
        super.onCreate()
        // 确保启动时建立统一音色库、书库与听书代理的双向同步，并在后台加载内置音效与朗读规则
        appScope.launch {
            soundAndRuleRepository.initializeAsync()
            repository.ensureSeeded()
            proxyBridgeSync.initialSyncAndObserve()
        }
    }

    private fun loadCommonBigrams(): Set<String> {
        return runCatching {
            val set = HashSet<String>(48000)
            applicationContext.assets.open("ner/common_bigrams.txt").bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { w ->
                    val t = w.trim()
                    if (t.length == 2) set.add(t)
                }
            }
            set
        }.getOrDefault(emptySet())
    }
}
