package com.jirocap.app.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.jirocap.app.JiroCapApp
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.ApiKeyRotator
import com.jirocap.app.engine.ai.FetchedGeminiModels
import com.jirocap.app.engine.ai.GeminiModelCatalog
import com.jirocap.app.engine.ai.HttpClientProvider
import com.jirocap.app.engine.ai.KeyTestSummary
import com.jirocap.app.engine.ai.OcrScriptLanguage
import com.jirocap.app.engine.ai.StoryMemoryBridge
import com.jirocap.app.engine.tts.NaraTtsClient
import com.jirocap.app.engine.tts.VoicePreviewManager
import com.jirocap.app.engine.tts.VoicePreviewUiState
import com.jirocap.app.engine.video.VideoOrientationUtils
import com.jirocap.app.util.DiagnosticsLogger
import com.jirocap.app.util.StoragePreflightChecker
import com.jirocap.app.util.TaskPauseController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as JiroCapApp
    private val db = app.database
    private val settingsStore = app.settingsStore
    val orchestrator = app.orchestrator

    val settings: StateFlow<AppSettings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AppSettings())

    val projects: StateFlow<List<ProjectEntity>> = db.projectDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val voiceProfiles: StateFlow<List<VoiceProfileEntity>> = db.voiceProfileDao().observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedProjectId = MutableStateFlow<String?>(null)
    val selectedProjectId: StateFlow<String?> = _selectedProjectId.asStateFlow()

    val activeProject: StateFlow<ProjectEntity?> = _selectedProjectId.flatMapLatest { id ->
        if (id == null) flowOf(null) else db.projectDao().observeById(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeSegments: StateFlow<List<SegmentEntity>> = _selectedProjectId.flatMapLatest { id ->
        if (id == null) flowOf(emptyList()) else db.segmentDao().observeByProject(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeRenderConfig: StateFlow<RenderConfigEntity?> = _selectedProjectId.flatMapLatest { id ->
        if (id == null) flowOf(null) else db.renderConfigDao().observeByProject(id)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _activeTab = MutableStateFlow(0)
    val activeTab: StateFlow<Int> = _activeTab.asStateFlow()

    private val _previewSeekMs = MutableStateFlow<Long?>(null)
    val previewSeekMs: StateFlow<Long?> = _previewSeekMs.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _importingVideoName = MutableStateFlow<String?>(null)
    val importingVideoName: StateFlow<String?> = _importingVideoName.asStateFlow()

    private val _referenceSrtCueCount = MutableStateFlow(0)
    val referenceSrtCueCount: StateFlow<Int> = _referenceSrtCueCount.asStateFlow()

    data class NaraDownloadState(
        val activeVoiceKey: String? = null,
        val percent: Int = 0,
        val message: String? = null,
        val error: String? = null
    )

    private val _naraDownloadState = MutableStateFlow(NaraDownloadState())
    val naraDownloadState: StateFlow<NaraDownloadState> = _naraDownloadState.asStateFlow()

    private var lastPipelineAction: (() -> Unit)? = null
    private var activePipelineJob: Job? = null

    private val _isPipelinePaused = MutableStateFlow(false)
    val isPipelinePaused: StateFlow<Boolean> = _isPipelinePaused.asStateFlow()

    // null = Auto (or Full when Auto 10-Min is OFF); >= 0 = Manual single-part override
    private val _selectedPartIndex = MutableStateFlow<Int?>(null)
    val selectedPartIndex: StateFlow<Int?> = _selectedPartIndex.asStateFlow()

    // Default ON: automatically processes long videos (>10m) in sequential 10-minute parts with memory carryover
    private val _autoTenMinEnabled = MutableStateFlow(true)
    val autoTenMinEnabled: StateFlow<Boolean> = _autoTenMinEnabled.asStateFlow()

    private val _saveEachPartToGallery = MutableStateFlow(true)
    val saveEachPartToGallery: StateFlow<Boolean> = _saveEachPartToGallery.asStateFlow()

    private val _autoMergeParts = MutableStateFlow(true)
    val autoMergeParts: StateFlow<Boolean> = _autoMergeParts.asStateFlow()

    private val _navigateToStudioStep = MutableStateFlow<Int?>(null)
    val navigateToStudioStep: StateFlow<Int?> = _navigateToStudioStep.asStateFlow()

    fun selectPartIndex(partIndex: Int?) {
        _selectedPartIndex.value = partIndex
    }

    fun setAutoTenMinEnabled(enabled: Boolean) {
        _autoTenMinEnabled.value = enabled
        if (enabled) _selectedPartIndex.value = null
    }

    fun setSaveEachPartToGallery(enabled: Boolean) {
        _saveEachPartToGallery.value = enabled
    }

    fun setAutoMergeParts(enabled: Boolean) {
        _autoMergeParts.value = enabled
    }

    fun resetAutoPartsProgress() {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            orchestrator.resetAutoPartsProgress(pid)
            _selectedPartIndex.value = null
            _statusBanner.value = "Auto 10-Min progress reset (Part 1 မှ ပြန်စနိုင်ပါပြီ)"
        }
    }

    private fun resolveTargetPartIndexForManualOrReview(project: ProjectEntity): Int? {
        val manual = _selectedPartIndex.value
        if (manual != null) return manual
        val partCount = StoryMemoryBridge.computePartCount(project.sourceDurationMs)
        if (partCount <= 1 || !_autoTenMinEnabled.value) return null
        val completed = StoryMemoryBridge.readCompletedParts(project.contextMemoryJson)
        return StoryMemoryBridge.nextPendingPartIndex(project.sourceDurationMs, completed) ?: 0
    }

    fun consumeStudioStepNavigation() {
        _navigateToStudioStep.value = null
    }

    private val voicePreviewManager = VoicePreviewManager(app, viewModelScope)
    val voicePreviewState: StateFlow<VoicePreviewUiState> = voicePreviewManager.state

    private val _fetchedGeminiModels = MutableStateFlow<FetchedGeminiModels?>(null)
    val fetchedGeminiModels: StateFlow<FetchedGeminiModels?> = _fetchedGeminiModels.asStateFlow()

    private val _isFetchingModels = MutableStateFlow(false)
    val isFetchingModels: StateFlow<Boolean> = _isFetchingModels.asStateFlow()

    private val _isTestingKeys = MutableStateFlow(false)
    val isTestingKeys: StateFlow<Boolean> = _isTestingKeys.asStateFlow()

    private val _keyTestSummary = MutableStateFlow<KeyTestSummary?>(null)
    val keyTestSummary: StateFlow<KeyTestSummary?> = _keyTestSummary.asStateFlow()

    private val _settingsSavedAtMs = MutableStateFlow<Long?>(null)
    val settingsSavedAtMs: StateFlow<Long?> = _settingsSavedAtMs.asStateFlow()

    fun selectTab(index: Int) {
        _activeTab.value = index.coerceIn(0, 3)
    }

    fun openProject(projectId: String) {
        _selectedProjectId.value = projectId
        _selectedPartIndex.value = null
        _activeTab.value = 1
        refreshReferenceSrtCount(projectId)
    }

    fun refreshReferenceSrtCount(projectId: String? = _selectedProjectId.value) {
        if (projectId == null) {
            _referenceSrtCueCount.value = 0
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _referenceSrtCueCount.value = orchestrator.loadReferenceSrtCues(projectId).size
        }
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    fun showBanner(message: String) {
        _statusBanner.value = message
    }

    fun seekPreviewTo(ms: Long) {
        _previewSeekMs.value = ms.coerceAtLeast(0L)
    }

    fun consumePreviewSeek() {
        _previewSeekMs.value = null
    }

    fun createProjectFromUri(mode: WorkflowMode, uri: Uri, displayName: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _importingVideoName.value = displayName
            try {
                val id = UUID.randomUUID().toString()
                val dir = File(app.filesDir, "projects/$id").apply { mkdirs() }
                val srcBytes = runCatching {
                    app.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
                }.getOrDefault(0L)
                if (srcBytes > 0L) {
                    StoragePreflightChecker.requireSpace(
                        dir = dir,
                        requiredBytes = srcBytes + StoragePreflightChecker.SAFETY_MARGIN_BYTES,
                        operationLabel = "Video Import"
                    )
                }
                val dest = File(dir, "source.mp4")
                app.contentResolver.openInputStream(uri)?.use { inp ->
                    dest.outputStream().use { out -> inp.copyTo(out) }
                } ?: error("Cannot read selected video file")

                val meta = VideoOrientationUtils.probeDisplayMeta(dest.absolutePath)
                val dur = meta.durationMs
                val w = meta.displayWidth
                val h = meta.displayHeight

                val snap = settingsStore.getSnapshot()
                val cleanTitle = displayName.substringBeforeLast(".").ifBlank { "JiroCap_${id.take(5)}" }
                val project = ProjectEntity(
                    id = id,
                    title = cleanTitle,
                    workflowMode = mode.id,
                    sourceVideoPath = dest.absolutePath,
                    sourceDurationMs = dur,
                    sourceWidth = w,
                    sourceHeight = h,
                    currentStep = 1
                )
                val renderCfg = RenderConfigEntity(
                    projectId = id,
                    ttsEngineId = snap.defaultTtsEngine,
                    fairUseKeepPercent = snap.defaultFairUseKeepPercent,
                    exportResolutionId = snap.defaultExportResolution
                )
                db.projectDao().upsert(project)
                db.renderConfigDao().upsert(renderCfg)
                _selectedProjectId.value = id
                _activeTab.value = 1
                DiagnosticsLogger.success("Import", "Loaded $cleanTitle (${dur / 1000}s, ${w}x$h, rot=${meta.rotationDegrees}°)")
            } catch (t: Throwable) {
                _statusBanner.value = "Video import failed: ${t.message}"
                DiagnosticsLogger.error("Import", "Video import failed", t)
            } finally {
                _importingVideoName.value = null
            }
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            if (_selectedProjectId.value == projectId) _selectedProjectId.value = null
            db.projectDao().deleteById(projectId)
            File(app.filesDir, "projects/$projectId").deleteRecursively()
        }
    }

    fun updateActiveProject(transform: (ProjectEntity) -> ProjectEntity) {
        val current = activeProject.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            db.projectDao().update(transform(current).copy(updatedAtMs = System.currentTimeMillis()))
        }
    }

    fun updateActiveRenderConfig(transform: (RenderConfigEntity) -> RenderConfigEntity) {
        val id = _selectedProjectId.value ?: return
        val current = activeRenderConfig.value ?: RenderConfigEntity(id)
        viewModelScope.launch(Dispatchers.IO) {
            db.renderConfigDao().upsert(transform(current))
        }
    }

    fun updateSegment(segment: SegmentEntity) {
        viewModelScope.launch(Dispatchers.IO) {
            // Invalidate cached TTS for this segment if Burmese text changed
            db.segmentDao().upsert(segment)
        }
    }

    fun addDelogoBox() {
        updateActiveRenderConfig { cfg ->
            val list = cfg.toDelogoBoxes().toMutableList()
            if (list.size < 4) {
                val offset = list.size * 0.06f
                list += DelogoBox(
                    x = (0.08f + offset).coerceAtMost(0.65f),
                    y = (0.08f + offset).coerceAtMost(0.75f),
                    w = 0.28f,
                    h = 0.12f
                )
            }
            cfg.copy(delogoBoxesJson = RenderConfigEntity.encodeDelogoBoxes(list))
        }
    }

    fun updateDelogoBoxes(boxes: List<DelogoBox>) {
        updateActiveRenderConfig { cfg ->
            cfg.copy(delogoBoxesJson = RenderConfigEntity.encodeDelogoBoxes(boxes))
        }
    }

    fun importSrtUri(uri: Uri) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val text = app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            importTranscriptTextInternal(pid, text)
        }
    }

    fun importTranscriptText(rawText: String) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            importTranscriptTextInternal(pid, rawText)
        }
    }

    fun importReferenceSrtUri(uri: Uri) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val text = app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            importReferenceSrtInternal(pid, text)
        }
    }

    fun importReferenceSrtText(rawText: String) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            importReferenceSrtInternal(pid, rawText)
        }
    }

    fun clearReferenceSrt() {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            orchestrator.clearReferenceSrt(pid)
            _referenceSrtCueCount.value = 0
            _statusBanner.value = "Cleared optional reference SRT"
        }
    }

    private suspend fun importReferenceSrtInternal(projectId: String, rawText: String) {
        if (rawText.isBlank()) {
            _statusBanner.value = "Subtitle / Transcript is empty"
            return
        }
        val count = orchestrator.importReferenceSrt(projectId, rawText)
        _referenceSrtCueCount.value = count
        _statusBanner.value = if (count > 0) {
            "Attached $count reference SRT lines (Auto-Part synced)"
        } else {
            "No timestamps found (.srt, .vtt, or [00:00:09] text)"
        }
    }

    private suspend fun importTranscriptTextInternal(projectId: String, rawText: String) {
        if (rawText.isBlank()) {
            _statusBanner.value = "Subtitle / Transcript is empty"
            return
        }
        val count = orchestrator.importSrt(projectId, rawText)
        _referenceSrtCueCount.value = count
        _statusBanner.value = if (count > 0) {
            "Imported $count timed lines (smart-merged · Auto-Part ready)"
        } else {
            "No timestamps found (.srt, .vtt, or [00:00:09] text)"
        }
    }

    fun importOwnVoiceAudioUri(uri: Uri) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "projects/$pid").apply { mkdirs() }
            val dest = File(dir, "imported_own_voice.audio")
            app.contentResolver.openInputStream(uri)?.use { inp -> dest.outputStream().use { out -> inp.copyTo(out) } }
            orchestrator.runOwnVoiceSmartSplit(pid, dest)
        }
    }

    fun importBgmUri(uri: Uri) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "projects/$pid").apply { mkdirs() }
            val dest = File(dir, "bgm.audio")
            app.contentResolver.openInputStream(uri)?.use { inp -> dest.outputStream().use { out -> inp.copyTo(out) } }
            updateActiveProject { it.copy(bgmAudioPath = dest.absolutePath) }
            _statusBanner.value = "BGM loaded"
        }
    }

    fun importCustomFontUri(uri: Uri, forTitle: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "custom_fonts").apply { mkdirs() }
            val dest = File(dir, "font_${System.currentTimeMillis()}.ttf")
            app.contentResolver.openInputStream(uri)?.use { inp -> dest.outputStream().use { out -> inp.copyTo(out) } }
            updateActiveRenderConfig { cfg ->
                if (forTitle) {
                    val t = cfg.toTitleConfig().copy(customFontPath = dest.absolutePath)
                    cfg.copy(titleConfigJson = RenderConfigEntity.encodeTitleConfig(t))
                } else {
                    cfg.copy(subtitleCustomFontPath = dest.absolutePath)
                }
            }
            _statusBanner.value = "Custom font loaded"
        }
    }

    fun importLogoImageUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "logos").apply { mkdirs() }
            val dest = File(dir, "logo_${System.currentTimeMillis()}.png")
            app.contentResolver.openInputStream(uri)?.use { inp -> dest.outputStream().use { out -> inp.copyTo(out) } }
                ?: error("Cannot read selected logo image")
            updateActiveRenderConfig { cfg ->
                val next = cfg.toLogoConfig().copy(
                    enabled = true,
                    imagePath = dest.absolutePath
                )
                cfg.copy(logoConfigJson = RenderConfigEntity.encodeLogoConfig(next))
            }
            _statusBanner.value = "Logo image loaded"
        }
    }

    fun importVoxCpmReferenceUri(profileId: String, uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val dir = File(app.filesDir, "voxcpm_refs").apply { mkdirs() }
            val dest = File(dir, "ref_${profileId}.wav")
            app.contentResolver.openInputStream(uri)?.use { inp -> dest.outputStream().use { out -> inp.copyTo(out) } }
            val profile = db.voiceProfileDao().getAll().firstOrNull { it.id == profileId } ?: return@launch
            db.voiceProfileDao().upsert(profile.copy(referenceAudioPath = dest.absolutePath))
            _statusBanner.value = "VoxCPM2 reference audio saved"
        }
    }

    fun downloadNaraVoicePack(voiceKey: String) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                _naraDownloadState.value = NaraDownloadState(
                    activeVoiceKey = voiceKey,
                    percent = 1,
                    message = "Preparing $voiceKey download...",
                    error = null
                )
                val client = NaraTtsClient(app)
                client.ensureModelDownloaded(voiceKey) { pct, msg ->
                    _naraDownloadState.value = NaraDownloadState(
                        activeVoiceKey = voiceKey,
                        percent = pct.coerceIn(0, 100),
                        message = msg,
                        error = null
                    )
                }
                val current = db.voiceProfileDao().getAll().firstOrNull { it.voiceCode == voiceKey }
                if (current != null) db.voiceProfileDao().upsert(current.copy(isDownloaded = true))
                _naraDownloadState.value = NaraDownloadState()
                _statusBanner.value = "Nara Offline ready ($voiceKey)"
            } catch (t: Throwable) {
                DiagnosticsLogger.error("NaraTTS", "Download failed ($voiceKey)", t)
                _naraDownloadState.value = NaraDownloadState(
                    activeVoiceKey = voiceKey,
                    percent = 0,
                    message = null,
                    error = t.message ?: "Nara download failed"
                )
            }
        }
    }

    fun clearNaraDownloadError() {
        _naraDownloadState.value = NaraDownloadState()
    }

    fun runExtract(useOcr: Boolean, lang: OcrScriptLanguage = OcrScriptLanguage.CHINESE) {
        val pid = _selectedProjectId.value ?: return
        val proj = activeProject.value
        val partIdx = proj?.let { resolveTargetPartIndexForManualOrReview(it) } ?: _selectedPartIndex.value
        lastPipelineAction = { runExtract(useOcr, lang) }
        launchPipelineTask { orchestrator.runExtractAudioOrOcr(pid, useOcr, lang, partIndex = partIdx) }
    }

    fun runScript(forceReanalyze: Boolean = false) {
        val pid = _selectedProjectId.value ?: return
        val proj = activeProject.value
        val partIdx = proj?.let { resolveTargetPartIndexForManualOrReview(it) } ?: _selectedPartIndex.value
        lastPipelineAction = { runScript(forceReanalyze) }
        launchPipelineTask { orchestrator.runScriptGeneration(pid, forceReanalyze, partIndex = partIdx) }
    }

    fun runVoice() {
        val pid = _selectedProjectId.value ?: return
        lastPipelineAction = { runVoice() }
        launchPipelineTask { orchestrator.runVoiceSynthesis(pid) }
    }

    fun runRender() {
        val pid = _selectedProjectId.value ?: return
        val proj = activeProject.value
        val partIdx = proj?.let { resolveTargetPartIndexForManualOrReview(it) } ?: _selectedPartIndex.value
        lastPipelineAction = { runRender() }
        launchPipelineTask { orchestrator.runRenderAndExport(pid, saveToGallery = true, partIndex = partIdx) }
    }

    fun runAutoAll() {
        val pid = _selectedProjectId.value ?: return
        val proj = activeProject.value
        val partCount = proj?.let { StoryMemoryBridge.computePartCount(it.sourceDurationMs) } ?: 1
        val manualPartIdx = _selectedPartIndex.value
        val useAutoTenMin = partCount > 1 && _autoTenMinEnabled.value && manualPartIdx == null
        val saveEach = _saveEachPartToGallery.value
        val autoMerge = _autoMergeParts.value
        lastPipelineAction = { runAutoAll() }
        launchPipelineTask {
            if (useAutoTenMin) {
                orchestrator.runAutoTenMinPartsPipeline(
                    projectId = pid,
                    saveEachPartToGallery = saveEach,
                    autoMergeFullVideo = autoMerge
                )
            } else {
                orchestrator.runAutoFullPipeline(pid, partIndex = manualPartIdx)
            }
        }
    }

    fun runReviewScriptFirst() {
        val pid = _selectedProjectId.value ?: return
        val proj = activeProject.value
        val partIdx = proj?.let { resolveTargetPartIndexForManualOrReview(it) } ?: _selectedPartIndex.value
        lastPipelineAction = { runReviewScriptFirst() }
        launchPipelineTask {
            val ok = orchestrator.runScriptForReview(pid, partIndex = partIdx)
            if (ok) {
                _navigateToStudioStep.value = 2 // Open Step 3 (Script Review) automatically
            }
        }
    }

    fun runVoiceAndRender() {
        val pid = _selectedProjectId.value ?: return
        val proj = activeProject.value
        val partIdx = proj?.let { resolveTargetPartIndexForManualOrReview(it) } ?: _selectedPartIndex.value
        lastPipelineAction = { runVoiceAndRender() }
        launchPipelineTask { orchestrator.runVoiceAndRender(pid, partIndex = partIdx) }
    }

    fun linkPreviousProjectMemory(sourceProjectId: String) {
        val targetId = _selectedProjectId.value ?: return
        if (targetId == sourceProjectId) return
        viewModelScope.launch(Dispatchers.IO) {
            val src = db.projectDao().getById(sourceProjectId) ?: return@launch
            val srcSegments = db.segmentDao().getByProject(sourceProjectId)
            val target = db.projectDao().getById(targetId) ?: return@launch
            val snapshot = StoryMemoryBridge.extractFromProject(src, srcSegments)
            if (snapshot.isEmpty) {
                _statusBanner.value = "Selected project has no Story Memory yet"
                return@launch
            }
            db.projectDao().update(StoryMemoryBridge.applyToProject(target, snapshot).copy(updatedAtMs = System.currentTimeMillis()))
            DiagnosticsLogger.success("Memory", "Imported Story Memory from ${src.title} (cast=${snapshot.cast.size}, ledger=${snapshot.ledger.size})")
            _statusBanner.value = "Memory linked from ${src.title} (${snapshot.cast.size} cast)"
        }
    }

    fun importStoryMemoryUri(uri: Uri) {
        val targetId = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val raw = app.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
            val snapshot = StoryMemoryBridge.decodeSnapshotJson(raw)
            if (snapshot == null) {
                _statusBanner.value = "Invalid JiroCap Story Memory (.json) file"
                return@launch
            }
            val target = db.projectDao().getById(targetId) ?: return@launch
            db.projectDao().update(StoryMemoryBridge.applyToProject(target, snapshot).copy(updatedAtMs = System.currentTimeMillis()))
            DiagnosticsLogger.success("Memory", "Imported Story Memory JSON (${snapshot.sourceTitle}, cast=${snapshot.cast.size})")
            _statusBanner.value = "Imported Story Memory (${snapshot.cast.size} cast)"
        }
    }

    fun exportStoryMemoryJson(onJsonReady: (String) -> Unit) {
        val pid = _selectedProjectId.value ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val proj = db.projectDao().getById(pid) ?: return@launch
            val segs = db.segmentDao().getByProject(pid)
            val label = StoryMemoryBridge.formatPartLabel(proj.sourceDurationMs, _selectedPartIndex.value)
            val snapshot = StoryMemoryBridge.extractFromProject(proj, segs, label)
            if (snapshot.isEmpty) {
                _statusBanner.value = "Generate script first before exporting Story Memory"
                return@launch
            }
            val json = StoryMemoryBridge.encodeSnapshotJson(snapshot)
            val outFile = File(app.filesDir, "projects/$pid/story_memory_${label.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.json")
            outFile.parentFile?.mkdirs()
            outFile.writeText(json)
            withContext(Dispatchers.Main) {
                onJsonReady(json)
                _statusBanner.value = "Story Memory saved & copied (${snapshot.cast.size} cast, ${snapshot.ledger.size} ledger)"
            }
        }
    }

    private fun launchPipelineTask(block: suspend () -> Unit) {
        activePipelineJob?.cancel()
        TaskPauseController.resume()
        _isPipelinePaused.value = false
        activePipelineJob = viewModelScope.launch {
            try {
                block()
            } finally {
                TaskPauseController.resume()
                _isPipelinePaused.value = false
            }
        }
    }

    fun togglePausePipeline() {
        if (_isPipelinePaused.value) {
            TaskPauseController.resume()
            _isPipelinePaused.value = false
            DiagnosticsLogger.info("Pipeline", "Resumed")
        } else {
            TaskPauseController.pause()
            _isPipelinePaused.value = true
            DiagnosticsLogger.warn("Pipeline", "Paused by user")
        }
    }

    fun cancelPipeline() {
        TaskPauseController.resume()
        _isPipelinePaused.value = false
        activePipelineJob?.cancel()
        activePipelineJob = null
        HttpClientProvider.evictAllPools()
        orchestrator.markCancelled()
    }

    fun dismissPipelineError() {
        orchestrator.clearError()
    }

    fun retryLastPipelineAction() {
        orchestrator.clearError()
        lastPipelineAction?.invoke()
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch(Dispatchers.IO) { settingsStore.update(transform) }
    }

    fun saveSettingsExplicit(nextSettings: AppSettings) {
        viewModelScope.launch(Dispatchers.IO) {
            settingsStore.update { nextSettings }
            ApiKeyRotator.clearCooldowns()
            val count = nextSettings.geminiKeyList().size
            _settingsSavedAtMs.value = System.currentTimeMillis()
            DiagnosticsLogger.success("Settings", "Saved settings ($count Gemini keys)")
        }
    }

    fun testGeminiApiKeys(rawKeys: String, textModel: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _isTestingKeys.value = true
            _keyTestSummary.value = null
            try {
                val parsed = AppSettings(geminiKeysRaw = rawKeys).geminiKeyList()
                val result = GeminiModelCatalog.testApiKeys(parsed, textModel)
                _keyTestSummary.value = result
                DiagnosticsLogger.info("Settings", "Key test: ${result.detail}")
            } catch (t: Throwable) {
                _keyTestSummary.value = KeyTestSummary(false, 0, 0, "Test error: ${t.message}")
            } finally {
                _isTestingKeys.value = false
            }
        }
    }

    fun fetchAvailableGeminiModels(rawKeys: String) {
        viewModelScope.launch(Dispatchers.IO) {
            _isFetchingModels.value = true
            try {
                val parsed = AppSettings(geminiKeysRaw = rawKeys).geminiKeyList()
                val fetched = GeminiModelCatalog.fetchAvailableModels(parsed)
                _fetchedGeminiModels.value = fetched
                _statusBanner.value = "Loaded ${fetched.textModels.size} text & ${fetched.ttsModels.size} TTS models"
                DiagnosticsLogger.success(
                    "Settings",
                    "Fetched ${fetched.totalCount} models via key #${fetched.usedKeyIndex}"
                )
            } catch (t: Throwable) {
                _statusBanner.value = "Fetch models failed: ${t.message}"
                DiagnosticsLogger.warn("Settings", "Fetch models failed: ${t.message}")
            } finally {
                _isFetchingModels.value = false
            }
        }
    }

    fun previewVoice(profile: VoiceProfileEntity, ratePercent: Int = 0, pitchHz: Int = 0) {
        voicePreviewManager.previewVoice(
            profile = profile,
            settings = settings.value,
            ratePercent = ratePercent,
            pitchHz = pitchHz
        )
    }

    fun playVoxReferenceClip(profile: VoiceProfileEntity) {
        voicePreviewManager.playReferenceClip(profile)
    }

    fun stopVoicePreview() {
        voicePreviewManager.stop()
    }

    override fun onCleared() {
        super.onCleared()
        voicePreviewManager.release()
    }

    fun clearRenderCache() {
        viewModelScope.launch(Dispatchers.IO) {
            var freedBytes = 0L
            File(app.filesDir, "projects").listFiles()?.forEach { dir ->
                val work = File(dir, "render_work")
                if (work.exists()) {
                    freedBytes += work.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    work.deleteRecursively()
                }
            }
            withContext(Dispatchers.Main) {
                _statusBanner.value = "Cleared ${freedBytes / (1024 * 1024)} MB render cache"
            }
        }
    }
}
