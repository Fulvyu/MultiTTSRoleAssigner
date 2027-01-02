package com.multitts.assigner

import android.app.Application
import androidx.room.Room
import com.multitts.assigner.data.db.AppDatabase
import com.multitts.assigner.data.repo.AppRepository
import com.multitts.assigner.data.repo.OnlineEngineConfigStore
import com.multitts.assigner.data.repo.SettingsStore
import com.multitts.assigner.engine.NerModelData
import com.multitts.assigner.proxy.ProxyBridgeSync
import com.multitts.assigner.proxy.attribution.AttributionCoordinator
import com.multitts.assigner.proxy.attribution.ChapterDialoguePreloader
import com.multitts.assigner.proxy.attribution.CorrectionLearningEngine
import com.multitts.assigner.proxy.attribution.DialogueStateMachine
import com.multitts.assigner.proxy.attribution.RoleRegistry
import com.multitts.assigner.proxy.bridge.LegadoHttpTtsServer
import com.multitts.assigner.proxy.bridge.MultiTtsDownstreamClient
import com.multitts.assigner.proxy.bridge.OnlineTtsClient
import com.multitts.assigner.proxy.bridge.ProxyDiagnosticsTracker
import com.multitts.assigner.proxy.data.ProxySettingsStore
import com.multitts.assigner.proxy.inference.ModelLifecycleManager
import com.multitts.assigner.proxy.rules.AdFilterRepository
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
                AppDatabase.MIGRATION_4_5,
                AppDatabase.MIGRATION_5_6,
                AppDatabase.MIGRATION_6_7,
                AppDatabase.MIGRATION_7_8,
                AppDatabase.MIGRATION_8_9,
                AppDatabase.MIGRATION_9_10,
                AppDatabase.MIGRATION_10_11,
                AppDatabase.MIGRATION_11_12,
                AppDatabase.MIGRATION_12_13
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
        ModelLifecycleManager(applicationContext, nerModelData).apply {
            val st = proxySettingsStore.currentSettings()
            setInitialPausedState(st.modelsPaused)
            startIdleWatchdog(st.idleUnloadMinutes)
            onIdleUnloadComplete = {
                if (!httpServer.isRunning) {
                    downstreamClient.release()
                }
            }
        }
    }

    val onlineEngineConfigStore: OnlineEngineConfigStore by lazy {
        OnlineEngineConfigStore(applicationContext)
    }

    val repository: AppRepository by lazy {
        AppRepository(applicationContext, database, settingsStore, modelLifecycleManager, onlineEngineConfigStore).apply {
            proxySettingsProvider = { proxySettingsStore.currentSettings() }
        }
    }

    val roleRegistry: RoleRegistry by lazy {
        RoleRegistry(nerModelData, initialVoices = emptyList())
    }

    val soundAndRuleRepository: SoundAndRuleRepository by lazy {
        SoundAndRuleRepository(applicationContext)
    }

    val adFilterRepository: AdFilterRepository by lazy {
        AdFilterRepository(applicationContext)
    }

    val audioEffectDecoder: AudioEffectDecoder by lazy {
        AudioEffectDecoder()
    }

    val onlineTtsClient: OnlineTtsClient by lazy {
        OnlineTtsClient(onlineEngineConfigStore, audioEffectDecoder)
    }

    val correctionLearningEngine: CorrectionLearningEngine by lazy {
        CorrectionLearningEngine(database.correctionDao())
    }

    val decisionHistoryRepository: com.multitts.assigner.data.repo.DecisionHistoryRepository by lazy {
        com.multitts.assigner.data.repo.DecisionHistoryRepository(database.decisionHistoryDao())
    }

    val bookScriptStore: com.multitts.assigner.proxy.attribution.BookScriptStore by lazy {
        com.multitts.assigner.proxy.attribution.BookScriptStore(applicationContext)
    }

    val commonBigrams: Set<String> by lazy { loadCommonBigrams() }

    val bookScriptPreannotator: com.multitts.assigner.engine.BookScriptPreannotator by lazy {
        com.multitts.assigner.engine.BookScriptPreannotator(
            context = applicationContext,
            db = database,
            modelLifecycleManager = modelLifecycleManager,
            roleRegistry = roleRegistry,
            stateMachineModelData = nerModelData,
            bookScriptStore = bookScriptStore,
            commonBigrams = commonBigrams,
            learningEngine = correctionLearningEngine,
            adFilterRepository = adFilterRepository,
            bookGroupResolver = { requested -> proxyBridgeSync.resolveBookGroup(requested) }
        )
    }

    val backgroundTaskCoordinator: com.multitts.assigner.proxy.bridge.BackgroundTaskCoordinator by lazy {
        com.multitts.assigner.proxy.bridge.BackgroundTaskCoordinator(this)
    }

    val stateMachine: DialogueStateMachine by lazy {
        DialogueStateMachine(nerModelData, roleRegistry).apply {
            commonBigrams = this@MultiTtsApp.commonBigrams
            learningEngine = correctionLearningEngine
        }
    }

    val chapterPreloader: ChapterDialoguePreloader by lazy {
        ChapterDialoguePreloader(
            context = applicationContext,
            db = database,
            nerModelData = nerModelData,
            roleRegistry = roleRegistry,
            modelLifecycleManager = modelLifecycleManager,
            legadoConfigProvider = {
                val s = settingsStore.settings.value
                com.multitts.assigner.engine.LegadoConfig(
                    mode = s.legadoMode,
                    customPackage = s.legadoCustomPackage,
                    httpBaseUrl = s.legadoHttpBaseUrl
                )
            }
        )
    }

    val coordinator: AttributionCoordinator by lazy {
        AttributionCoordinator(
            roleRegistry = roleRegistry,
            stateMachine = stateMachine,
            modelLifecycleManager = modelLifecycleManager,
            soundAndRuleEngine = soundAndRuleRepository.engine,
            chapterPreloader = chapterPreloader,
            learningEngine = correctionLearningEngine,
            bookScriptStore = bookScriptStore,
            adFilterRepository = adFilterRepository,
            onDecisionLogged = { item ->
                appScope.launch {
                    runCatching { decisionHistoryRepository.recordDecision(item) }
                }
            }
        ).apply {
            bookGroupResolver = { requested -> proxyBridgeSync.resolveBookGroup(requested) }
        }
    }

    val diagnostics: ProxyDiagnosticsTracker by lazy {
        ProxyDiagnosticsTracker()
    }

    val downstreamClient: MultiTtsDownstreamClient by lazy {
        MultiTtsDownstreamClient(
            context = applicationContext,
            soundAndRuleRepository = soundAndRuleRepository,
            audioEffectDecoder = audioEffectDecoder,
            onlineEngineConfigStore = onlineEngineConfigStore,
            onlineTtsClient = onlineTtsClient
        )
    }

    val chapterAudioPreloader: com.multitts.assigner.proxy.bridge.ChapterAudioPreloader by lazy {
        com.multitts.assigner.proxy.bridge.ChapterAudioPreloader(
            context = applicationContext,
            db = database,
            coordinator = coordinator,
            downstream = downstreamClient,
            settingsProvider = { proxySettingsStore.currentSettings() },
            legadoConfigProvider = {
                val s = settingsStore.settings.value
                com.multitts.assigner.engine.LegadoConfig(
                    mode = s.legadoMode,
                    customPackage = s.legadoCustomPackage,
                    httpBaseUrl = s.legadoHttpBaseUrl
                )
            },
            rulesVersionProvider = { soundAndRuleRepository.currentRulesVersion() },
            adFilterVersionProvider = { adFilterRepository.currentVersion() }
        )
    }

    val httpServer: LegadoHttpTtsServer by lazy {
        LegadoHttpTtsServer(
            coordinator = coordinator,
            downstream = downstreamClient,
            diagnostics = diagnostics,
            audioPreloader = chapterAudioPreloader,
            onLiveTtsActivity = {
                com.multitts.assigner.proxy.bridge.SmartProxyForegroundService.notifyLiveTtsActivity(applicationContext)
            }
        ) { proxySettingsStore.currentSettings() }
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
        // 建立统一音色库、书库与听书代理的双向同步，并在后台加载用户已导入的音效与朗读规则
        appScope.launch {
            correctionLearningEngine.loadFromDbIfNeeded()
            runCatching { decisionHistoryRepository.purgeExpiredSessions() }
            soundAndRuleRepository.initializeAsync()
            adFilterRepository.initializeAsync()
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
