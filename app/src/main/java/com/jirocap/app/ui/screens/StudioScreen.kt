package com.jirocap.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jirocap.app.data.local.DubAudioMixMode
import com.jirocap.app.data.local.NarratorPov
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.RecapBudgetMode
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.SegmentEntity
import com.jirocap.app.data.local.SynthesisFlowMode
import com.jirocap.app.data.local.TellingStyleMode
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.engine.ai.DubbingStudioEngine
import com.jirocap.app.engine.ai.OcrScriptLanguage
import com.jirocap.app.engine.ai.StoryMemoryBridge
import com.jirocap.app.engine.tts.TtsOrchestrator
import com.jirocap.app.engine.tts.VoicePreviewManager
import com.jirocap.app.engine.tts.VoicePreviewPhase
import com.jirocap.app.engine.tts.VoicePreviewUiState
import com.jirocap.app.ui.MainViewModel
import com.jirocap.app.ui.components.DiagnosticsLogBox
import com.jirocap.app.ui.components.InteractivePreviewStage
import com.jirocap.app.ui.components.VisualFinishPanels
import com.jirocap.app.ui.i18n.JiroStrings
import com.jirocap.app.util.DiagnosticsLogger
import kotlin.math.roundToInt

@Composable
fun StudioScreen(
    viewModel: MainViewModel,
    lang: String
) {
    val project by viewModel.activeProject.collectAsState()
    val allProjects by viewModel.projects.collectAsState()
    val segments by viewModel.activeSegments.collectAsState()
    val renderCfg by viewModel.activeRenderConfig.collectAsState()
    val voices by viewModel.voiceProfiles.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val previewState by viewModel.voicePreviewState.collectAsState()
    val progress by viewModel.orchestrator.progress.collectAsState()
    val isPipelinePaused by viewModel.isPipelinePaused.collectAsState()
    val selectedPartIndex by viewModel.selectedPartIndex.collectAsState()
    val autoTenMinEnabled by viewModel.autoTenMinEnabled.collectAsState()
    val saveEachPartToGallery by viewModel.saveEachPartToGallery.collectAsState()
    val autoMergeParts by viewModel.autoMergeParts.collectAsState()
    val navigateToStep by viewModel.navigateToStudioStep.collectAsState()
    val logs by DiagnosticsLogger.logs.collectAsState()
    val seekMs by viewModel.previewSeekMs.collectAsState()
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current

    val activeProject = project
    if (activeProject == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                JiroStrings.pick(lang, "Project မရွေးရသေးပါ။ Home မှာ ဗီဒီယိုတစ်ခု အရင်ရွေးပါ။", "No active project. Select or create a project in Home."),
                style = MaterialTheme.typography.bodyLarge
            )
            Spacer(Modifier.height(12.dp))
            Button(onClick = { viewModel.selectTab(0) }) {
                Text(JiroStrings.pick(lang, "Home သို့သွားမည်", "Go to Home"))
            }
        }
        return
    }

    val cfg = renderCfg ?: RenderConfigEntity(activeProject.id)
    var currentStep by remember(activeProject.id) { mutableIntStateOf(activeProject.currentStep.coerceIn(0, 4)) }
    LaunchedEffect(navigateToStep) {
        if (navigateToStep != null) {
            currentStep = navigateToStep!!.coerceIn(0, 4)
            viewModel.consumeStudioStepNavigation()
        }
    }
    var selectedBoxId by remember(activeProject.id) { mutableStateOf<String?>(null) }
    var isPreviewDragging by remember { mutableStateOf(false) }
    var fontPickerForTitle by remember { mutableStateOf(false) }

    val srtPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            if (activeProject.mode() == WorkflowMode.ORIGINAL_RECAP) {
                viewModel.importReferenceSrtUri(uri)
            } else {
                viewModel.importSrtUri(uri)
            }
        }
    }
    val referenceSrtCount by viewModel.referenceSrtCueCount.collectAsState()
    LaunchedEffect(activeProject.id) {
        viewModel.refreshReferenceSrtCount(activeProject.id)
    }
    val memoryPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) viewModel.importStoryMemoryUri(uri)
    }
    val ownVoicePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) viewModel.importOwnVoiceAudioUri(uri)
    }
    val bgmPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) viewModel.importBgmUri(uri)
    }
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) viewModel.importCustomFontUri(uri, forTitle = fontPickerForTitle)
    }
    val logoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) viewModel.importLogoImageUri(uri)
    }

    val stepLabels = listOf(
        JiroStrings.pick(lang, "၁။ Video", "1. Import"),
        JiroStrings.pick(lang, "၂။ ဖတ်/ခွဲ", "2. Extract"),
        JiroStrings.pick(lang, "၃။ Script", "3. Script"),
        JiroStrings.pick(lang, "၄။ အသံ", "4. Voice"),
        JiroStrings.pick(lang, "၅။ Render", "5. Visual")
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState(), enabled = !isPreviewDragging)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header + Stepper
        Text(
            text = "${activeProject.title} · ${JiroStrings.pick(lang, activeProject.mode().labelMm, activeProject.mode().labelEn)}",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            stepLabels.forEachIndexed { idx, label ->
                FilterChip(
                    selected = currentStep == idx,
                    onClick = { currentStep = idx },
                    label = { Text(label) }
                )
            }
        }

        val totalPartCount = remember(activeProject.sourceDurationMs) {
            StoryMemoryBridge.computePartCount(activeProject.sourceDurationMs)
        }
        val completedParts = remember(activeProject.contextMemoryJson) {
            StoryMemoryBridge.readCompletedParts(activeProject.contextMemoryJson)
        }
        val nextPendingPart = remember(activeProject.sourceDurationMs, completedParts) {
            StoryMemoryBridge.nextPendingPartIndex(activeProject.sourceDurationMs, completedParts)
        }
        val autoButtonLabel = when {
            totalPartCount > 1 && autoTenMinEnabled && selectedPartIndex == null && completedParts.isNotEmpty() && nextPendingPart != null ->
                JiroStrings.pick(lang, "Auto ဆက် (${nextPendingPart + 1}/$totalPartCount)", "Resume (${nextPendingPart + 1}/$totalPartCount)")
            totalPartCount > 1 && autoTenMinEnabled && selectedPartIndex == null ->
                JiroStrings.pick(lang, "Auto 10m အကုန်", "Auto 10m All")
            else ->
                JiroStrings.pick(lang, "Auto အကုန်ထုတ်", "Auto Run All")
        }

        // Quick 2-Mode Run Bar: Auto All (with Auto 10-Min) vs Review Script Then Render
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Button(
                onClick = { viewModel.runAutoAll() },
                enabled = !progress.isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text(
                    autoButtonLabel,
                    maxLines = 1
                )
            }
            OutlinedButton(
                onClick = { viewModel.runReviewScriptFirst() },
                enabled = !progress.isRunning,
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.EditNote, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.size(4.dp))
                Text(
                    JiroStrings.pick(lang, "Script စစ်ပြီးထုတ်", "Review Script"),
                    maxLines = 1
                )
            }
        }

        // Auto 10-Minute Part-by-Part & Story Continuity Memory Card (Steps 1 & 2)
        if (currentStep <= 1) {
            PartAndMemoryCard(
                lang = lang,
                activeProject = activeProject,
                otherProjects = allProjects.filter { it.id != activeProject.id && (it.castRegistryJson != "[]" || it.continuityLedgerJson != "[]") },
                autoTenMinEnabled = autoTenMinEnabled,
                saveEachPartToGallery = saveEachPartToGallery,
                autoMergeParts = autoMergeParts,
                selectedPartIndex = selectedPartIndex,
                completedParts = completedParts,
                isBusy = progress.isRunning,
                onToggleAutoTenMin = { viewModel.setAutoTenMinEnabled(it) },
                onToggleSaveEachPart = { viewModel.setSaveEachPartToGallery(it) },
                onToggleAutoMerge = { viewModel.setAutoMergeParts(it) },
                onSelectPart = { viewModel.selectPartIndex(it) },
                onResetAutoParts = { viewModel.resetAutoPartsProgress() },
                onLinkProjectMemory = { viewModel.linkPreviousProjectMemory(it) },
                onImportMemoryJson = { memoryPicker.launch("*/*") },
                onExportMemoryJson = {
                    viewModel.exportStoryMemoryJson { json ->
                        clipboard.setText(AnnotatedString(json))
                    }
                }
            )
        }

        if (progress.isRunning || progress.error != null) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (progress.error != null) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.ErrorOutline,
                                contentDescription = "Pipeline Error",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = JiroStrings.pick(lang, "အမှားဖြစ်ပွားပါသည်", "Pipeline Error"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        Text(
                            text = progress.error.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { viewModel.retryLastPipelineAction() }) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(4.dp))
                                Text(JiroStrings.pick(lang, "ပြန်ကြိုးစားမည်", "Retry"))
                            }
                            TextButton(onClick = { viewModel.dismissPipelineError() }) {
                                Text(JiroStrings.pick(lang, "ပိတ်မည်", "Dismiss"))
                            }
                        }
                    } else {
                        Text(
                            text = if (isPipelinePaused) {
                                JiroStrings.pick(lang, "ခဏရပ်ထားသည်: ${progress.message} (${progress.percent}%)", "Paused: ${progress.message} (${progress.percent}%)")
                            } else {
                                "${progress.message} (${progress.percent}%)"
                            },
                            color = MaterialTheme.colorScheme.onSurface,
                            style = MaterialTheme.typography.bodySmall
                        )
                        LinearProgressIndicator(
                            progress = { (progress.percent / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.togglePausePipeline() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (isPipelinePaused) Icons.Default.PlayArrow else Icons.Default.Pause,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.size(4.dp))
                                Text(JiroStrings.pick(lang, if (isPipelinePaused) "ပြန်ဆက်မည်" else "ခဏရပ်မည်", if (isPipelinePaused) "Resume" else "Pause"))
                            }
                            OutlinedButton(
                                onClick = { viewModel.cancelPipeline() },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Stop,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.size(4.dp))
                                Text(
                                    JiroStrings.pick(lang, "ရပ်/Cancel", "Stop / Cancel"),
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }

        // Live Log Box right inside Studio so users always see API rotation, TTS & Render details
        DiagnosticsLogBox(
            lang = lang,
            logs = logs,
            collapsible = true,
            initiallyExpanded = progress.isRunning || progress.error != null,
            maxHeightDp = 170,
            onCopied = { viewModel.showBanner("Logs copied to clipboard") }
        )

        // Interactive WYSIWYG Preview Stage (always available in Steps 2..4 so tapping script jumps video!)
        if (currentStep >= 2) {
            InteractivePreviewStage(
                videoPath = activeProject.sourceVideoPath,
                srcWidth = activeProject.sourceWidth,
                srcHeight = activeProject.sourceHeight,
                renderConfig = cfg,
                seekToMs = seekMs,
                onSeekConsumed = { viewModel.consumePreviewSeek() },
                selectedBoxId = selectedBoxId,
                onSelectBox = { selectedBoxId = it },
                onUpdateBoxes = { viewModel.updateDelogoBoxes(it) },
                onUpdatePanZoom = { z, px, py ->
                    viewModel.updateActiveRenderConfig { it.copy(zoom = z, panX = px, panY = py) }
                },
                onUpdateTitlePos = { x, y ->
                    viewModel.updateActiveRenderConfig { c ->
                        val next = c.toTitleConfig().copy(posX = x, posY = y)
                        c.copy(titleConfigJson = RenderConfigEntity.encodeTitleConfig(next))
                    }
                },
                onUpdateLogoPos = { x, y ->
                    viewModel.updateActiveRenderConfig { c ->
                        val next = c.toLogoConfig().copy(posX = x, posY = y)
                        c.copy(logoConfigJson = RenderConfigEntity.encodeLogoConfig(next))
                    }
                },
                onUpdateSubtitleY = { y ->
                    viewModel.updateActiveRenderConfig { it.copy(subtitlePosY = y) }
                },
                onDragActiveChanged = { dragging -> isPreviewDragging = dragging },
                sampleSubtitle = segments.firstOrNull { it.burmeseText.isNotBlank() }?.burmeseText.orEmpty()
            )
        }

        when (currentStep) {
            0 -> Step1ImportPanel(lang, activeProject, onPickBgm = { bgmPicker.launch("audio/*") }, onSwitchMode = { mode ->
                viewModel.updateActiveProject { it.copy(workflowMode = mode.id) }
            }, onNext = { currentStep = 1 })

            1 -> Step2ExtractPanel(
                lang = lang,
                project = activeProject,
                segmentCount = segments.size,
                referenceSrtCount = referenceSrtCount,
                isBusy = progress.isRunning,
                onAudioTranscribe = { viewModel.runExtract(useOcr = false) },
                onOcrExtract = { ocrLang -> viewModel.runExtract(useOcr = true, lang = ocrLang) },
                onImportSrt = { srtPicker.launch("*/*") },
                onPasteTranscript = { raw ->
                    if (activeProject.mode() == WorkflowMode.ORIGINAL_RECAP) {
                        viewModel.importReferenceSrtText(raw)
                    } else {
                        viewModel.importTranscriptText(raw)
                    }
                },
                onClearReferenceSrt = { viewModel.clearReferenceSrt() },
                onRunOriginalRecap4Stage = { force -> viewModel.runScript(forceReanalyze = force) },
                onNext = { currentStep = 2 }
            )

            2 -> Step3ScriptPanel(
                lang = lang,
                project = activeProject,
                segments = segments,
                isBusy = progress.isRunning,
                onUpdateProject = { viewModel.updateActiveProject(it) },
                onGenerateScript = { viewModel.runScript(forceReanalyze = false) },
                onUpdateSegment = { viewModel.updateSegment(it) },
                onJumpVideo = { viewModel.seekPreviewTo(it) },
                onVoiceAndRender = { viewModel.runVoiceAndRender() },
                onNext = { currentStep = 3 }
            )

            3 -> Step4VoicePanel(
                lang = lang,
                project = activeProject,
                renderConfig = cfg,
                voices = voices,
                voxServerUrl = settings.voxCpmEndpointUrl,
                previewState = previewState,
                isBusy = progress.isRunning,
                onUpdateProject = { viewModel.updateActiveProject(it) },
                onUpdateConfig = { viewModel.updateActiveRenderConfig(it) },
                onPreviewVoice = { profile -> viewModel.previewVoice(profile, cfg.ttsRatePercent, cfg.ttsPitchHz) },
                onPlayVoxRef = { profile -> viewModel.playVoxReferenceClip(profile) },
                onStopPreview = { viewModel.stopVoicePreview() },
                onSynthesize = { viewModel.runVoice() },
                onImportOwnVoice = { ownVoicePicker.launch("audio/*") },
                onNext = { currentStep = 4 }
            )

            4 -> VisualFinishPanels(
                lang = lang,
                mode = activeProject.mode(),
                renderConfig = cfg,
                selectedBoxId = selectedBoxId,
                onSelectBox = { selectedBoxId = it },
                onAddDelogoBox = { viewModel.addDelogoBox() },
                onUpdateBoxes = { viewModel.updateDelogoBoxes(it) },
                onUpdateConfig = { viewModel.updateActiveRenderConfig(it) },
                onPickCustomFont = { forTitle ->
                    fontPickerForTitle = forTitle
                    fontPicker.launch("*/*")
                },
                onPickLogoImage = { logoPicker.launch("image/*") },
                onRenderExport = { viewModel.runRender() },
                isRendering = progress.isRunning
            )
        }

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun Step1ImportPanel(
    lang: String,
    project: ProjectEntity,
    onPickBgm: () -> Unit,
    onSwitchMode: (WorkflowMode) -> Unit,
    onNext: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("${JiroStrings.pick(lang, "ဗီဒီယို", "Source Video")}: ${project.title} (${project.sourceDurationMs / 1000}s · ${project.sourceWidth}x${project.sourceHeight})", fontWeight = FontWeight.SemiBold)
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                WorkflowMode.entries.forEach { m ->
                    FilterChip(
                        selected = project.mode() == m,
                        onClick = { onSwitchMode(m) },
                        label = { Text(JiroStrings.pick(lang, m.labelMm, m.labelEn)) }
                    )
                }
            }
            OutlinedButton(onClick = onPickBgm) {
                Text(JiroStrings.pick(lang, "နောက်ခံ BGM MP3/WAV ထည့်မည် (မထည့်လည်းရ)", "Import Optional BGM (MP3/WAV)"))
            }
            Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                Text(JiroStrings.pick(lang, "အဆင့် ၂ ဆက်သွားမည်", "Continue to Step 2"))
            }
        }
    }
}

@Composable
private fun Step2ExtractPanel(
    lang: String,
    project: ProjectEntity,
    segmentCount: Int,
    referenceSrtCount: Int,
    isBusy: Boolean,
    onAudioTranscribe: () -> Unit,
    onOcrExtract: (OcrScriptLanguage) -> Unit,
    onImportSrt: () -> Unit,
    onPasteTranscript: (String) -> Unit,
    onClearReferenceSrt: () -> Unit,
    onRunOriginalRecap4Stage: (Boolean) -> Unit,
    onNext: () -> Unit
) {
    var showPasteDialog by remember { mutableStateOf(false) }
    var pasteBuffer by remember { mutableStateOf("") }

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = {
                Text(JiroStrings.pick(lang, "SRT / YouTube Transcript Paste ထည့်မည်", "Paste SRT / YouTube Transcript"))
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        JiroStrings.pick(
                            lang,
                            ".srt, .vtt သို့မဟုတ် [00:00:09] YouTube transcript ကို Copy ယူပြီး Paste ထည့်ပါ — ပြတ်နေသောစာကြောင်းများကို အလိုအလျောက် တွဲပေးပါမည်။",
                            "Paste .srt, .vtt, or [00:00:09] YouTube transcript — broken fragments auto-merge into full lines."
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    OutlinedTextField(
                        value = pasteBuffer,
                        onValueChange = { pasteBuffer = it },
                        placeholder = { Text("[00:00:02] Help! Is anyone there?\n[00:00:09] I'm tied up...") },
                        minLines = 6,
                        maxLines = 10,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        onPasteTranscript(pasteBuffer)
                        pasteBuffer = ""
                        showPasteDialog = false
                    },
                    enabled = pasteBuffer.isNotBlank()
                ) {
                    Text(JiroStrings.pick(lang, "ထည့်မည်", "Import"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) {
                    Text(JiroStrings.pick(lang, "ပိတ်မည်", "Cancel"))
                }
            }
        )
    }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (project.mode() == WorkflowMode.ORIGINAL_RECAP) {
                Text(
                    JiroStrings.pick(
                        lang,
                        "Original Recap: ဗီဒီယိုကို 55s အပိုင်းလိုက် Gemini ကြည့်ပြီး Cast Registry + Beat 1-5 + Continuity Narration ထုတ်ပါမည်။",
                        "Original Recap analyzes video in 55s windows with Cross-Clip Casting, 1-5 Beat Scoring, and Written Continuity Ledger."
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            if (referenceSrtCount > 0) {
                                JiroStrings.pick(
                                    lang,
                                    "Reference SRT ထည့်ပြီး ($referenceSrtCount ကြောင်း · Auto-Part 10m အလိုအလျောက် ဖြတ်ပေးမည်)",
                                    "Reference SRT loaded ($referenceSrtCount lines · Auto-Part 10m synced)"
                                )
                            } else {
                                JiroStrings.pick(
                                    lang,
                                    "Optional: .SRT / Transcript ထည့်ထားနိုင်သည် (နာမည်/စကားပြော ပိုတိကျ · Auto-Part အလိုအလျောက် ခွဲပေးမည်)",
                                    "Optional: Attach .SRT / Transcript reference (improves names & dialogue · Auto-Part synced)"
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (referenceSrtCount > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(onClick = onImportSrt, enabled = !isBusy, modifier = Modifier.weight(1f)) {
                                Text(JiroStrings.pick(lang, if (referenceSrtCount > 0) "SRT ပြောင်းမည်" else "SRT ဖိုင်ထည့်မည်", if (referenceSrtCount > 0) "Replace .SRT" else "Import .SRT"))
                            }
                            OutlinedButton(onClick = { showPasteDialog = true }, enabled = !isBusy, modifier = Modifier.weight(1f)) {
                                Text(JiroStrings.pick(lang, "Paste ထည့်မည်", "Paste SRT"))
                            }
                        }
                        if (referenceSrtCount > 0) {
                            TextButton(onClick = onClearReferenceSrt, enabled = !isBusy) {
                                Text(JiroStrings.pick(lang, "Reference SRT ဖယ်မည်", "Remove Reference SRT"))
                            }
                        }
                    }
                }
                Button(onClick = { onRunOriginalRecap4Stage(false) }, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, if (segmentCount > 0) "Smart Cache ဖြင့် Script ပြန်ရေးမည်" else "Original Recap 4-Stage စတင်မည်", if (segmentCount > 0) "Re-write Script (Smart Cache)" else "Start 4-Stage Original Recap"))
                }
                if (segmentCount > 0) {
                    OutlinedButton(onClick = { onRunOriginalRecap4Stage(true) }, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                        Text(JiroStrings.pick(lang, "ဗီဒီယို အစကနေ ပြန်ကြည့်မည် (Clear Cache)", "Re-watch Video from Scratch"))
                    }
                }
            } else {
                Text(JiroStrings.pick(lang, "စာသားထုတ်မည့် နည်းလမ်း ရွေးပါ ($segmentCount ကြောင်း ရှိပြီး)", "Extract Source Lines ($segmentCount ready)"), fontWeight = FontWeight.SemiBold)
                Button(onClick = onAudioTranscribe, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, "အသံနားထောင်ပြီး စာထုတ်မည် (Whisper / Gemini)", "Transcribe Audio (Whisper / Gemini)"))
                }
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OcrScriptLanguage.entries.forEach { ocrLang ->
                        OutlinedButton(onClick = { onOcrExtract(ocrLang) }, enabled = !isBusy) {
                            Text("OCR (${ocrLang.name})")
                        }
                    }
                }
                OutlinedButton(onClick = onImportSrt, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, "SRT / VTT / YT Transcript (.srt/.vtt/.txt) ဖိုင်ထည့်မည်", "Import .SRT / .VTT / YT Transcript (.txt)"))
                }
                OutlinedButton(onClick = { showPasteDialog = true }, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, "YT Transcript / SRT စာသား Paste ထည့်မည်", "Paste YT Transcript / SRT Text"))
                }
            }
            if (segmentCount > 0) {
                Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, "Script စစ်/ပြင်မည် ($segmentCount ကြောင်း)", "Review Script ($segmentCount lines)"))
                }
            }
        }
    }
}

@Composable
private fun Step3ScriptPanel(
    lang: String,
    project: ProjectEntity,
    segments: List<SegmentEntity>,
    isBusy: Boolean,
    onUpdateProject: ((ProjectEntity) -> ProjectEntity) -> Unit,
    onGenerateScript: () -> Unit,
    onUpdateSegment: (SegmentEntity) -> Unit,
    onJumpVideo: (Long) -> Unit,
    onVoiceAndRender: () -> Unit,
    onNext: () -> Unit
) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (project.mode() != WorkflowMode.DUBBING) {
                Text(JiroStrings.pick(lang, "ပြောဟန် (Telling Style)", "Telling Style"), fontWeight = FontWeight.SemiBold)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TellingStyleMode.entries.forEach { st ->
                        FilterChip(
                            selected = project.tellingStyleId == st.id,
                            onClick = { onUpdateProject { it.copy(tellingStyleId = st.id) } },
                            label = { Text(JiroStrings.pick(lang, st.labelMm, st.labelEn)) }
                        )
                    }
                }

                Text(JiroStrings.pick(lang, "အရှည် / Budget", "Recap Length & Budget"), fontWeight = FontWeight.SemiBold)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RecapBudgetMode.entries.forEach { b ->
                        FilterChip(
                            selected = project.budgetModeId == b.id,
                            onClick = { onUpdateProject { it.copy(budgetModeId = b.id) } },
                            label = { Text(JiroStrings.pick(lang, b.labelMm, b.labelEn)) }
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NarratorPov.entries.forEach { pov ->
                        FilterChip(
                            selected = project.narratorPovId == pov.id,
                            onClick = { onUpdateProject { it.copy(narratorPovId = pov.id) } },
                            label = { Text(JiroStrings.pick(lang, pov.labelMm, pov.labelEn)) }
                        )
                    }
                }

                OutlinedTextField(
                    value = project.customStyleNote,
                    onValueChange = { note -> onUpdateProject { it.copy(customStyleNote = note) } },
                    label = { Text(JiroStrings.pick(lang, "ကိုယ်ပိုင်မှတ်စု (ဥပမာ: စာကြောင်းတိုတို)", "Custom Style Note")) },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = project.referenceSample,
                    onValueChange = { ref -> onUpdateProject { it.copy(referenceSample = ref) } },
                    label = { Text(JiroStrings.pick(lang, "ကြိုက်တဲ့ narration နမူနာ စာပိုဒ် (ပြောဟန်ပဲ ယူမည်)", "Reference Narration Sample")) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            } else {
                Text(
                    JiroStrings.pick(lang, "Dubbing အသံအရေအတွက် (Speaker Mode)", "Dubbing Speaker Mode"),
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    FilterChip(
                        selected = !project.dubSplitVoices,
                        onClick = { onUpdateProject { p -> p.copy(dubSplitVoices = false) } },
                        label = { Text(JiroStrings.pick(lang, "1 Speaker (တစ်သံတည်း)", "1 Speaker (Single)")) }
                    )
                    FilterChip(
                        selected = project.dubSplitVoices,
                        onClick = { onUpdateProject { p -> p.copy(dubSplitVoices = true) } },
                        label = { Text(JiroStrings.pick(lang, "2 Speakers (ကျား/မ ၂ သံခွဲ)", "2 Speakers (Male/Female)")) }
                    )
                }
                if (segments.isNotEmpty()) {
                    val mCount = segments.count { it.speakerGender.equals("male", true) }
                    val fCount = segments.count { it.speakerGender.equals("female", true) }
                    val uCount = segments.size - mCount - fCount
                    Text(
                        text = if (project.dubSplitVoices) {
                            JiroStrings.pick(
                                lang,
                                "ကျား: $mCount ကြောင်း · မ: $fCount ကြောင်း · Unsure: $uCount ကြောင်း (စာကြောင်းပေါ်က ကျား/မ ခလုတ်ကို နှိပ်ပြင်နိုင်)",
                                "Male: $mCount · Female: $fCount · Unsure: $uCount (tap M/F badge on any line to override)"
                            )
                        } else {
                            JiroStrings.pick(
                                lang,
                                "1 Speaker Mode: စာကြောင်း ${segments.size} ကြောင်းလုံးကို Step 4 မှ ရွေးထားသည့် အသံတစ်သံတည်းဖြင့် ထုတ်ပေးမည်။",
                                "1 Speaker Mode: All ${segments.size} lines will use the single voice chosen in Step 4."
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Button(onClick = onGenerateScript, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                Text(JiroStrings.pick(lang, "မြန်မာ Script ရေး / ဘာသာပြန်မည်", "Generate / Translate Burmese Script"))
            }

            Text(
                JiroStrings.pick(lang, "စာကြောင်းကို နှိပ်ရင် မူရင်း Video နေရာသို့ ခုန်ပြပါမည် (${segments.size} ကြောင်း)", "Tap any line to jump video preview (${segments.size} lines)"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            val pageSize = 30
            val totalPages = ((segments.size + pageSize - 1) / pageSize).coerceAtLeast(1)
            var currentPage by remember(project.id, totalPages) { mutableIntStateOf(0) }
            val safePage = currentPage.coerceIn(0, totalPages - 1)
            val pageStart = safePage * pageSize
            val pageEnd = (pageStart + pageSize).coerceAtMost(segments.size)
            val pageItems = if (segments.isEmpty()) emptyList() else segments.subList(pageStart, pageEnd)

            if (totalPages > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { currentPage = (safePage - 1).coerceAtLeast(0) },
                        enabled = safePage > 0
                    ) {
                        Text(JiroStrings.pick(lang, "ရှေ့စာမျက်နှာ", "Prev"))
                    }
                    Text(
                        text = "${pageStart + 1}–$pageEnd / ${segments.size} (${safePage + 1}/$totalPages)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedButton(
                        onClick = { currentPage = (safePage + 1).coerceAtMost(totalPages - 1) },
                        enabled = safePage < totalPages - 1
                    ) {
                        Text(JiroStrings.pick(lang, "နောက်စာမျက်နှာ", "Next"))
                    }
                }
            }

            pageItems.forEach { seg ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onJumpVideo(seg.startMs) }
                ) {
                    Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "#${seg.orderIndex + 1} · ${seg.startMs / 1000.0}s - ${seg.endMs / 1000.0}s" +
                                    (if (seg.speakerId.isNotBlank()) " · ${seg.speakerId}" else "") +
                                    (if (seg.isSkipped) " · [SKIPPED]" else ""),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.weight(1f)
                            )
                            if (project.mode() == WorkflowMode.DUBBING && project.dubSplitVoices) {
                                val nextGender = when (seg.speakerGender.lowercase()) {
                                    "male" -> "female"
                                    "female" -> "unsure"
                                    else -> "male"
                                }
                                val badgeLabel = when (seg.speakerGender.lowercase()) {
                                    "male" -> JiroStrings.pick(lang, "♂ ကျား", "♂ Male")
                                    "female" -> JiroStrings.pick(lang, "♀ မ", "♀ Female")
                                    else -> "? Unsure"
                                }
                                FilterChip(
                                    selected = seg.speakerGender.equals("male", true) || seg.speakerGender.equals("female", true),
                                    onClick = {
                                        onUpdateSegment(
                                            seg.copy(
                                                speakerGender = nextGender,
                                                ttsAudioPath = null,
                                                ttsDurationMs = 0L
                                            )
                                        )
                                    },
                                    label = { Text(badgeLabel, style = MaterialTheme.typography.labelSmall) }
                                )
                            }
                        }
                        if (seg.originalText.isNotBlank()) {
                            Text(seg.originalText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedTextField(
                            value = seg.burmeseText,
                            onValueChange = { txt ->
                                onUpdateSegment(seg.copy(burmeseText = txt, ttsAudioPath = null, ttsDurationMs = 0L, isSkipped = txt.isBlank()))
                            },
                            modifier = Modifier.fillMaxWidth(),
                            placeholder = { Text(JiroStrings.pick(lang, "အလွတ်ထားရင် ကျော်မည်", "Leave empty to skip")) }
                        )
                    }
                }
            }

            Button(
                onClick = onVoiceAndRender,
                enabled = !isBusy && segments.any { !it.isSkipped && it.burmeseText.isNotBlank() },
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(6.dp))
                Text(JiroStrings.pick(lang, "Script စစ်ပြီးပြီ: အသံ + Video တန်းထုတ်မည်", "Script Approved: Voice + GPU Render"))
            }

            OutlinedButton(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                Text(JiroStrings.pick(lang, "အသံ Setting ချိန်ရန် (Step 4) သွားမည်", "Customize Voice Settings (Step 4)"))
            }
        }
    }
}

@Composable
private fun Step4VoicePanel(
    lang: String,
    project: ProjectEntity,
    renderConfig: RenderConfigEntity,
    voices: List<VoiceProfileEntity>,
    voxServerUrl: String,
    previewState: VoicePreviewUiState,
    isBusy: Boolean,
    onUpdateProject: ((ProjectEntity) -> ProjectEntity) -> Unit,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit,
    onPreviewVoice: (VoiceProfileEntity) -> Unit,
    onPlayVoxRef: (VoiceProfileEntity) -> Unit,
    onStopPreview: () -> Unit,
    onSynthesize: () -> Unit,
    onImportOwnVoice: () -> Unit,
    onNext: () -> Unit
) {
    val activeEngine = TtsEngineType.fromId(renderConfig.ttsEngineId)
    val isTwoSpeakerDub = project.mode() == WorkflowMode.DUBBING && project.dubSplitVoices
    val effectiveFlow = TtsOrchestrator.resolveEffectiveFlowMode(
        engine = activeEngine,
        requested = SynthesisFlowMode.fromId(renderConfig.synthesisFlowModeId),
        workflowMode = project.mode(),
        hasMultipleVoices = isTwoSpeakerDub
    )
    val filteredVoices = voices.filter { it.engineId == activeEngine.id }

    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(JiroStrings.pick(lang, "TTS အသံ Engine (4 မျိုး)", "TTS Engine (4 Engines)"), fontWeight = FontWeight.SemiBold)
            Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TtsEngineType.entries.forEach { eng ->
                    FilterChip(
                        selected = activeEngine == eng,
                        onClick = {
                            val defaultVoice = voices.firstOrNull { it.engineId == eng.id }?.voiceCode.orEmpty()
                            onUpdateConfig {
                                it.copy(
                                    ttsEngineId = eng.id,
                                    ttsVoiceId = defaultVoice.ifBlank { it.ttsVoiceId },
                                    synthesisFlowModeId = TtsOrchestrator.resolveEffectiveFlowMode(
                                        engine = eng,
                                        requested = SynthesisFlowMode.fromId(it.synthesisFlowModeId),
                                        workflowMode = project.mode(),
                                        hasMultipleVoices = isTwoSpeakerDub
                                    ).id
                                )
                            }
                        },
                        label = { Text(eng.label) }
                    )
                }
            }

            if (project.mode() == WorkflowMode.DUBBING) {
                Text(
                    JiroStrings.pick(lang, "Dubbing Speaker ရွေးချယ်မှု (1 vs 2 Speakers)", "Dubbing Speakers (1 vs 2)"),
                    fontWeight = FontWeight.SemiBold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !project.dubSplitVoices,
                        onClick = { onUpdateProject { p -> p.copy(dubSplitVoices = false) } },
                        label = { Text(JiroStrings.pick(lang, "1 Speaker (တစ်သံတည်း)", "1 Speaker")) }
                    )
                    FilterChip(
                        selected = project.dubSplitVoices,
                        onClick = { onUpdateProject { p -> p.copy(dubSplitVoices = true) } },
                        label = { Text(JiroStrings.pick(lang, "2 Speakers (ကျား/မ ၂ သံ)", "2 Speakers (M/F)")) }
                    )
                }
            }

            // Classic vs Flow toggle (Enabled for single-voice narration/1-speaker dub; Classic forced on 2-speaker Dubbing)
            Text(JiroStrings.pick(lang, "အသံထုတ်ပုံ (Classic vs Flow)", "Synthesis Mode (Classic vs Flow)"), fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SynthesisFlowMode.entries.forEach { fm ->
                    FilterChip(
                        selected = effectiveFlow == fm,
                        enabled = !(isTwoSpeakerDub && fm == SynthesisFlowMode.FLOW),
                        onClick = { onUpdateConfig { it.copy(synthesisFlowModeId = fm.id) } },
                        label = { Text(JiroStrings.pick(lang, fm.labelMm, fm.labelEn)) }
                    )
                }
            }
            Text(
                JiroStrings.pick(
                    lang,
                    when {
                        isTwoSpeakerDub -> "2 Speakers Dubbing မှာ ကျား/မ အသံမရောအောင် Classic (တစ်ကြောင်းချင်း) သုံးပေးပါမည်။"
                        effectiveFlow == SynthesisFlowMode.FLOW ->
                            "Flow ဖွင့်ထားသည်: Edge, Nara, VoxCPM2, Gemini အားလုံး စာပိုဒ်လိုက် တစ်ဆက်တည်း ပြောဟန်ချောချော ထုတ်ပေးမည်။"
                        else -> "Classic: တစ်ကြောင်းချင်းစီ သီးသန့်ထုတ်ပေးမည်။"
                    },
                    when {
                        isTwoSpeakerDub -> "2-Speaker Dubbing uses Classic (line-by-line) so Male & Female voices stay cleanly separated."
                        effectiveFlow == SynthesisFlowMode.FLOW ->
                            "Flow enabled: Continuous paragraph synthesis across Edge, Nara, VoxCPM2, and Gemini TTS."
                        else -> "Classic: Synthesizes each line individually."
                    }
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (filteredVoices.isNotEmpty()) {
                if (isTwoSpeakerDub) {
                    val (resolvedMale, resolvedFemale) = DubbingStudioEngine.resolvePreferredGenderVoices(
                        availableVoices = filteredVoices,
                        preferredMaleVoiceId = project.dubMaleVoiceId,
                        preferredFemaleVoiceId = project.dubFemaleVoiceId,
                        unsureFallbackVoiceId = renderConfig.ttsVoiceId
                    )
                    val maleChoices = filteredVoices.filter { it.gender.equals("male", true) }.ifEmpty { filteredVoices }
                    val femaleChoices = filteredVoices.filter { it.gender.equals("female", true) }.ifEmpty { filteredVoices }

                    Text(JiroStrings.pick(lang, "♂ ကျားအသံ ရွေးပါ (Male Speaker)", "♂ Male Voice"), fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        maleChoices.forEach { v ->
                            FilterChip(
                                selected = resolvedMale == v.voiceCode,
                                onClick = { onUpdateProject { p -> p.copy(dubMaleVoiceId = v.voiceCode) } },
                                label = { Text(v.displayName) }
                            )
                        }
                    }

                    Text(JiroStrings.pick(lang, "♀ မအသံ ရွေးပါ (Female Speaker)", "♀ Female Voice"), fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        femaleChoices.forEach { v ->
                            FilterChip(
                                selected = resolvedFemale == v.voiceCode,
                                onClick = { onUpdateProject { p -> p.copy(dubFemaleVoiceId = v.voiceCode) } },
                                label = { Text(v.displayName) }
                            )
                        }
                    }

                    val maleProfile = filteredVoices.firstOrNull { it.voiceCode == resolvedMale } ?: filteredVoices.first()
                    val femaleProfile = filteredVoices.firstOrNull { it.voiceCode == resolvedFemale } ?: filteredVoices.first()
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val mKey = VoicePreviewManager.sampleKey(maleProfile.id)
                        val mBusy = previewState.activeKey == mKey && previewState.phase != VoicePreviewPhase.IDLE
                        OutlinedButton(
                            onClick = { if (mBusy) onStopPreview() else onPreviewVoice(maleProfile) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(JiroStrings.pick(lang, if (mBusy) "⏹ ရပ်မည်" else "▶ ကျားအသံစမ်း", if (mBusy) "⏹ Stop" else "▶ Male"))
                        }
                        val fKey = VoicePreviewManager.sampleKey(femaleProfile.id)
                        val fBusy = previewState.activeKey == fKey && previewState.phase != VoicePreviewPhase.IDLE
                        OutlinedButton(
                            onClick = { if (fBusy) onStopPreview() else onPreviewVoice(femaleProfile) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(JiroStrings.pick(lang, if (fBusy) "⏹ ရပ်မည်" else "▶ မအသံစမ်း", if (fBusy) "⏹ Stop" else "▶ Female"))
                        }
                    }
                    if (!previewState.message.isNullOrBlank()) {
                        Text(
                            text = previewState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                } else {
                    val selectedProfile = filteredVoices.firstOrNull { it.voiceCode == renderConfig.ttsVoiceId }
                        ?: filteredVoices.first()
                    val sampleKey = VoicePreviewManager.sampleKey(selectedProfile.id)
                    val refKey = VoicePreviewManager.refKey(selectedProfile.id)
                    val isSampleLoading = previewState.activeKey == sampleKey && previewState.phase == VoicePreviewPhase.LOADING
                    val isSamplePlaying = previewState.activeKey == sampleKey && previewState.phase == VoicePreviewPhase.PLAYING
                    val isRefPlaying = previewState.activeKey == refKey && previewState.phase == VoicePreviewPhase.PLAYING

                    Text(JiroStrings.pick(lang, "အသံ ရွေးပါ", "Select Voice"), fontWeight = FontWeight.SemiBold)
                    Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        filteredVoices.forEach { v ->
                            FilterChip(
                                selected = renderConfig.ttsVoiceId == v.voiceCode,
                                onClick = { onUpdateConfig { it.copy(ttsVoiceId = v.voiceCode) } },
                                label = { Text(v.displayName) }
                            )
                        }
                    }

                    // Live ▶ Preview / ⏹ Stop audition bar right inside Step 4
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedButton(
                            onClick = {
                                if (isSampleLoading || isSamplePlaying) onStopPreview() else onPreviewVoice(selectedProfile)
                            },
                            enabled = activeEngine != TtsEngineType.VOXCPM2 || voxServerUrl.isNotBlank(),
                            modifier = Modifier.weight(1f)
                        ) {
                            when {
                                isSampleLoading -> CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                isSamplePlaying -> Icon(Icons.Default.Stop, contentDescription = "Stop", modifier = Modifier.size(16.dp))
                                else -> Icon(Icons.Default.PlayArrow, contentDescription = "Preview", modifier = Modifier.size(16.dp))
                            }
                            Spacer(Modifier.size(6.dp))
                            Text(
                                JiroStrings.pick(
                                    lang,
                                    if (isSamplePlaying) "⏹ ရပ်မည်" else if (activeEngine == TtsEngineType.VOXCPM2) "▶ Clone စမ်းနားထောင်" else "▶ အသံစမ်းနားထောင်",
                                    if (isSamplePlaying) "⏹ Stop Preview" else if (activeEngine == TtsEngineType.VOXCPM2) "▶ Preview Clone" else "▶ Preview Voice"
                                )
                            )
                        }
                        if (activeEngine == TtsEngineType.VOXCPM2) {
                            OutlinedButton(
                                onClick = { if (isRefPlaying) onStopPreview() else onPlayVoxRef(selectedProfile) },
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (isRefPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.size(4.dp))
                                Text(JiroStrings.pick(lang, if (isRefPlaying) "⏹ Stop Ref" else "▶ Ref နားထောင်", if (isRefPlaying) "⏹ Stop Ref" else "▶ Play Ref"))
                            }
                        }
                    }
                    if (!previewState.message.isNullOrBlank()) {
                        Text(
                            text = previewState.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Text("${JiroStrings.pick(lang, "အသံမြန်နှုန်း (Rate)", "Rate")}: ${renderConfig.ttsRatePercent}%")
            Slider(
                value = renderConfig.ttsRatePercent.toFloat(),
                onValueChange = { r -> onUpdateConfig { it.copy(ttsRatePercent = r.roundToInt()) } },
                valueRange = -25f..35f
            )

            if (project.mode() == WorkflowMode.DUBBING) {
                Text(JiroStrings.pick(lang, "Dubbing မူရင်းအသံ Mix", "Dubbing Audio Mix"), fontWeight = FontWeight.SemiBold)
                Row(modifier = Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DubAudioMixMode.entries.forEach { m ->
                        FilterChip(
                            selected = renderConfig.dubMixModeId == m.id,
                            onClick = { onUpdateConfig { it.copy(dubMixModeId = m.id) } },
                            label = { Text(JiroStrings.pick(lang, m.labelMm, m.labelEn)) }
                        )
                    }
                }
            }

            Button(onClick = onSynthesize, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                Text(JiroStrings.pick(lang, "TTS အသံ ထုတ်မည်", "Generate TTS Voiceover"))
            }

            OutlinedButton(onClick = onImportOwnVoice, enabled = !isBusy, modifier = Modifier.fillMaxWidth()) {
                Text(JiroStrings.pick(lang, "ကိုယ်ပိုင်အသံ (MP3/WAV) + Smart Split သုံးမည်", "Import Own Voice + Smart Split"))
            }

            Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) {
                Text(JiroStrings.pick(lang, "Delogo / Crop / Render (Step 5) သွားမည်", "Continue to Visual & Render (Step 5)"))
            }
        }
    }
}

@Composable
private fun PartAndMemoryCard(
    lang: String,
    activeProject: ProjectEntity,
    otherProjects: List<ProjectEntity>,
    autoTenMinEnabled: Boolean,
    saveEachPartToGallery: Boolean,
    autoMergeParts: Boolean,
    selectedPartIndex: Int?,
    completedParts: Set<Int>,
    isBusy: Boolean,
    onToggleAutoTenMin: (Boolean) -> Unit,
    onToggleSaveEachPart: (Boolean) -> Unit,
    onToggleAutoMerge: (Boolean) -> Unit,
    onSelectPart: (Int?) -> Unit,
    onResetAutoParts: () -> Unit,
    onLinkProjectMemory: (String) -> Unit,
    onImportMemoryJson: () -> Unit,
    onExportMemoryJson: () -> Unit
) {
    val partCount = remember(activeProject.sourceDurationMs) {
        StoryMemoryBridge.computePartCount(activeProject.sourceDurationMs)
    }
    val castCount = remember(activeProject.castRegistryJson) {
        StoryMemoryBridge.parseCast(activeProject.castRegistryJson).size
    }
    val ledgerCount = remember(activeProject.continuityLedgerJson) {
        StoryMemoryBridge.parseLedger(activeProject.continuityLedgerJson).size
    }
    val linkedFrom = remember(activeProject.contextMemoryJson) {
        StoryMemoryBridge.readLinkedSourceLabel(activeProject.contextMemoryJson)
    }
    val nextPending = remember(activeProject.sourceDurationMs, completedParts) {
        StoryMemoryBridge.nextPendingPartIndex(activeProject.sourceDurationMs, completedParts)
    }
    var showManualParts by remember(activeProject.id) { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                JiroStrings.pick(
                    lang,
                    "Auto 10-Min အပိုင်းလိုက် & ဇာတ်လမ်း Memory",
                    "Auto 10-Min Batch & Story Continuity Memory"
                ),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )

            if (partCount > 1) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(
                            JiroStrings.pick(
                                lang,
                                "Auto 10-Min သူ့ဘာသာ အပိုင်းလိုက်လုပ်မည်",
                                "Auto 10-Min Part-by-Part Loop"
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            JiroStrings.pick(
                                lang,
                                "စုစုပေါင်း $partCount ပိုင်း · တစ်ချက်နှိပ်ရုံနဲ့ Part 1 မှ Part $partCount ထိ Memory ဆက်ယူပြီး အလိုအလျောက် Render ထုတ်ပေးမည်။",
                                "$partCount parts total · One tap runs Part 1 to $partCount automatically with Story Memory carryover."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = autoTenMinEnabled,
                        enabled = !isBusy,
                        onCheckedChange = onToggleAutoTenMin
                    )
                }

                if (autoTenMinEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = saveEachPartToGallery,
                            enabled = !isBusy,
                            onClick = { onToggleSaveEachPart(!saveEachPartToGallery) },
                            label = { Text(JiroStrings.pick(lang, "အပိုင်းတိုင်း Gallery သိမ်း", "Save Each Part")) }
                        )
                        FilterChip(
                            selected = autoMergeParts,
                            enabled = !isBusy,
                            onClick = { onToggleAutoMerge(!autoMergeParts) },
                            label = { Text(JiroStrings.pick(lang, "ပြီးရင် ၁ ပုဒ်တည်း ပေါင်းသိမ်း", "Auto-Merge Full Video")) }
                        )
                    }
                }

                if (completedParts.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val statusText = if (nextPending != null) {
                            JiroStrings.pick(
                                lang,
                                "ပြီးစီးပြီး: ${completedParts.size}/$partCount ပိုင်း · နောက်ဆက်မည်: Part ${nextPending + 1}",
                                "Done: ${completedParts.size}/$partCount parts · Next: Part ${nextPending + 1}"
                            )
                        } else {
                            JiroStrings.pick(
                                lang,
                                "အားလုံးပြီးစီးပါပြီ ($partCount/$partCount ပိုင်း)",
                                "All $partCount/$partCount parts completed"
                            )
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = onResetAutoParts,
                            enabled = !isBusy
                        ) {
                            Text(JiroStrings.pick(lang, "Part 1 ပြန်စ", "Reset"))
                        }
                    }
                }

                // Optional manual single-part picker (tucked cleanly so default Auto 10-Min stays uncluttered)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val manualLabel = if (selectedPartIndex != null) {
                        JiroStrings.pick(
                            lang,
                            "ကိုယ်တိုင်ရွေးထား: ${StoryMemoryBridge.formatPartLabel(activeProject.sourceDurationMs, selectedPartIndex)}",
                            "Manual Part: ${StoryMemoryBridge.formatPartLabel(activeProject.sourceDurationMs, selectedPartIndex)}"
                        )
                    } else {
                        JiroStrings.pick(lang, "တစ်ပိုင်းချင်း ကိုယ်တိုင်ရွေးမည် (Optional)", "Pick Single Part Manually (Optional)")
                    }
                    Text(
                        text = manualLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (selectedPartIndex != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { showManualParts = !showManualParts }) {
                        Text(JiroStrings.pick(lang, if (showManualParts) "ပိတ်" else "ရွေးမည်", if (showManualParts) "Hide" else "Choose"))
                    }
                }

                if (showManualParts || selectedPartIndex != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        FilterChip(
                            selected = selectedPartIndex == null,
                            enabled = !isBusy,
                            onClick = { onSelectPart(null) },
                            label = {
                                Text(
                                    JiroStrings.pick(
                                        lang,
                                        if (autoTenMinEnabled) "Auto 10m (အားလုံး)" else "အပြည့် (Full)",
                                        if (autoTenMinEnabled) "Auto 10m (All)" else "Full Video"
                                    )
                                )
                            }
                        )
                        for (pIdx in 0 until partCount) {
                            val isDone = pIdx in completedParts
                            val lbl = StoryMemoryBridge.formatPartLabel(activeProject.sourceDurationMs, pIdx)
                            FilterChip(
                                selected = selectedPartIndex == pIdx,
                                enabled = !isBusy,
                                onClick = { onSelectPart(pIdx) },
                                label = { Text(if (isDone) "✓ $lbl" else lbl) }
                            )
                        }
                    }
                }
            }

            if (castCount > 0 || ledgerCount > 0 || !linkedFrom.isNullOrBlank()) {
                Text(
                    text = JiroStrings.pick(
                        lang,
                        "Memory Active: ဇာတ်ကောင် $castCount ဦး · Ledger $ledgerCount ခု" +
                            if (!linkedFrom.isNullOrBlank()) " (From: $linkedFrom)" else "",
                        "Memory Active: $castCount cast · $ledgerCount continuity entries" +
                            if (!linkedFrom.isNullOrBlank()) " (From: $linkedFrom)" else ""
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            if (otherProjects.isNotEmpty()) {
                Text(
                    JiroStrings.pick(lang, "အရင် Project မှ Memory တိုက်ရိုက်ယူမည်:", "Import Memory from Previous Project:"),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    otherProjects.take(6).forEach { prev ->
                        OutlinedButton(onClick = { onLinkProjectMemory(prev.id) }) {
                            Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.size(4.dp))
                            Text(prev.title.take(18))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onImportMemoryJson,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(JiroStrings.pick(lang, "Memory (.json) ထည့်", "Import Memory"))
                }
                OutlinedButton(
                    onClick = onExportMemoryJson,
                    enabled = castCount > 0 || ledgerCount > 0,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(JiroStrings.pick(lang, "Memory သိမ်း/Copy", "Export Memory"))
                }
            }
        }
    }
}
