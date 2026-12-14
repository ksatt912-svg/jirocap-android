package com.jirocap.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.jirocap.app.ui.i18n.JiroStrings
import com.jirocap.app.ui.screens.HomeScreen
import com.jirocap.app.ui.screens.SettingsScreen
import com.jirocap.app.ui.screens.StudioScreen
import com.jirocap.app.ui.screens.VoicesScreen

@Composable
fun JiroCapRoot(viewModel: MainViewModel) {
    val activeTab by viewModel.activeTab.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val projects by viewModel.projects.collectAsState()
    val voices by viewModel.voiceProfiles.collectAsState()
    val banner by viewModel.statusBanner.collectAsState()
    val importingVideoName by viewModel.importingVideoName.collectAsState()
    val naraDownloadState by viewModel.naraDownloadState.collectAsState()
    val previewState by viewModel.voicePreviewState.collectAsState()
    val fetchedModels by viewModel.fetchedGeminiModels.collectAsState()
    val isFetchingModels by viewModel.isFetchingModels.collectAsState()
    val isTestingKeys by viewModel.isTestingKeys.collectAsState()
    val keyTestSummary by viewModel.keyTestSummary.collectAsState()
    val settingsSavedAtMs by viewModel.settingsSavedAtMs.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val lang = settings.uiLanguage

    LaunchedEffect(banner) {
        val msg = banner
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearBanner()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { viewModel.selectTab(0) },
                    icon = { Icon(Icons.Default.Home, contentDescription = "Home") },
                    label = { Text(JiroStrings.pick(lang, "ပင်မ", "Home")) }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = { viewModel.selectTab(1) },
                    icon = { Icon(Icons.Default.Movie, contentDescription = "Studio") },
                    label = { Text("Studio") }
                )
                NavigationBarItem(
                    selected = activeTab == 2,
                    onClick = { viewModel.selectTab(2) },
                    icon = { Icon(Icons.Default.GraphicEq, contentDescription = "Voices") },
                    label = { Text(JiroStrings.pick(lang, "အသံ", "Voices")) }
                )
                NavigationBarItem(
                    selected = activeTab == 3,
                    onClick = { viewModel.selectTab(3) },
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                    label = { Text(JiroStrings.pick(lang, "ဆက်တင်", "Settings")) }
                )
            }
        }
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            when (activeTab) {
                0 -> HomeScreen(
                    settings = settings,
                    projects = projects,
                    importingVideoName = importingVideoName,
                    onToggleTheme = { viewModel.updateSettings { it.copy(darkTheme = !it.darkTheme) } },
                    onToggleLanguage = {
                        viewModel.updateSettings { it.copy(uiLanguage = if (it.uiLanguage == "MY") "EN" else "MY") }
                    },
                    onCreateProject = { mode, uri, name -> viewModel.createProjectFromUri(mode, uri, name) },
                    onOpenProject = { viewModel.openProject(it) },
                    onDeleteProject = { viewModel.deleteProject(it) }
                )
                1 -> StudioScreen(viewModel = viewModel, lang = lang)
                2 -> VoicesScreen(
                    lang = lang,
                    voices = voices,
                    voxServerUrl = settings.voxCpmEndpointUrl,
                    previewState = previewState,
                    naraDownloadState = naraDownloadState,
                    onPreviewVoice = { viewModel.previewVoice(it) },
                    onPlayVoxRef = { viewModel.playVoxReferenceClip(it) },
                    onStopPreview = { viewModel.stopVoicePreview() },
                    onDownloadNara = { viewModel.downloadNaraVoicePack(it) },
                    onDismissNaraError = { viewModel.clearNaraDownloadError() },
                    onImportVoxRef = { id, uri -> viewModel.importVoxCpmReferenceUri(id, uri) }
                )
                3 -> SettingsScreen(
                    settings = settings,
                    fetchedModels = fetchedModels,
                    isFetchingModels = isFetchingModels,
                    isTestingKeys = isTestingKeys,
                    keyTestSummary = keyTestSummary,
                    settingsSavedAtMs = settingsSavedAtMs,
                    onSaveSettings = { viewModel.saveSettingsExplicit(it) },
                    onTestGeminiKeys = { raw, model -> viewModel.testGeminiApiKeys(raw, model) },
                    onFetchAvailableModels = { raw -> viewModel.fetchAvailableGeminiModels(raw) },
                    onClearCache = { viewModel.clearRenderCache() },
                    onCopiedLogs = { viewModel.showBanner("Logs copied to clipboard") }
                )
            }
        }
    }
}
