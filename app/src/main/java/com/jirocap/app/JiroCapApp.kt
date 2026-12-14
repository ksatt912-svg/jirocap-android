package com.jirocap.app

import android.app.Application
import com.jirocap.app.data.local.JiroCapDatabase
import com.jirocap.app.data.settings.SettingsStore
import com.jirocap.app.domain.PipelineOrchestrator
import com.jirocap.app.engine.tts.TtsOrchestrator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class JiroCapApp : Application() {
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    lateinit var database: JiroCapDatabase
        private set
    lateinit var settingsStore: SettingsStore
        private set
    lateinit var orchestrator: PipelineOrchestrator
        private set

    override fun onCreate() {
        super.onCreate()
        database = JiroCapDatabase.getInstance(this)
        settingsStore = SettingsStore(this)
        orchestrator = PipelineOrchestrator(this, database, settingsStore)

        appScope.launch {
            val dao = database.voiceProfileDao()
            val existing = dao.getAll()
            if (existing.any { it.id == "nara_default" || it.voiceCode == "nara_mini" }) {
                dao.deleteById("nara_default")
            }
            val existingIds = existing.map { it.id }.toSet()
            val missing = TtsOrchestrator.defaultVoiceCatalog().filterNot { it.id in existingIds }
            if (missing.isNotEmpty()) {
                dao.upsertAll(missing)
            }
        }
    }
}
