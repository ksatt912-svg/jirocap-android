package com.jirocap.app.ui.screens

import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Verified
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jirocap.app.data.local.LlmProviderType
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.engine.ai.FetchedGeminiModels
import com.jirocap.app.engine.ai.GeminiModelCatalog
import com.jirocap.app.engine.ai.KeyTestSummary
import com.jirocap.app.ui.components.DiagnosticsLogBox
import com.jirocap.app.ui.i18n.JiroStrings
import com.jirocap.app.ui.theme.JiroColors
import com.jirocap.app.ui.theme.LocalJiroDarkTheme
import com.jirocap.app.util.DiagnosticsLogger

@Composable
fun SettingsScreen(
    settings: AppSettings,
    fetchedModels: FetchedGeminiModels?,
    isFetchingModels: Boolean,
    isTestingKeys: Boolean,
    keyTestSummary: KeyTestSummary?,
    settingsSavedAtMs: Long?,
    onSaveSettings: (AppSettings) -> Unit,
    onTestGeminiKeys: (rawKeys: String, textModel: String) -> Unit,
    onFetchAvailableModels: (rawKeys: String) -> Unit,
    onClearCache: () -> Unit,
    onCopiedLogs: () -> Unit
) {
    val lang = settings.uiLanguage
    val darkTheme = LocalJiroDarkTheme.current
    val logs by DiagnosticsLogger.logs.collectAsState()

    var draft by remember { mutableStateOf(settings) }
    LaunchedEffect(settings) {
        draft = settings
    }

    var showGeminiKeys by remember { mutableStateOf(false) }
    var showProviderKeys by remember { mutableStateOf(false) }

    val draftKeyCount = remember(draft.geminiKeysRaw) { draft.geminiKeyList().size }
    val savedKeyCount = remember(settings.geminiKeysRaw) { settings.geminiKeyList().size }
    val hasUnsavedChanges = draft != settings

    val successTextColor = JiroColors.successText(darkTheme)
    val successBgColor = JiroColors.successContainer(darkTheme)
    val warningTextColor = JiroColors.warningText(darkTheme)
    val warningBgColor = JiroColors.warningContainer(darkTheme)
    val errorBgColor = JiroColors.errorContainer(darkTheme)

    val textModelChoices = remember(fetchedModels) {
        val base = GeminiModelCatalog.curatedTextModels.map { it.id to it.label }.toMutableList()
        val seen = base.map { it.first }.toMutableSet()
        fetchedModels?.textModels?.forEach { m ->
            if (seen.add(m)) base.add(m to m)
        }
        base
    }

    val ttsModelChoices = remember(fetchedModels) {
        val base = GeminiModelCatalog.curatedTtsModels.map { it.id to it.label }.toMutableList()
        val seen = base.map { it.first }.toMutableSet()
        fetchedModels?.ttsModels?.forEach { m ->
            if (seen.add(m)) base.add(m to m)
        }
        base
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                JiroStrings.pick(lang, "ဆက်တင်များ (API Keys)", "Settings & API Keys"),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Surface(
                color = if (hasUnsavedChanges) warningBgColor else successBgColor,
                shape = RoundedCornerShape(20.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!hasUnsavedChanges) {
                        Icon(
                            Icons.Default.CheckCircle,
                            contentDescription = "Saved",
                            tint = successTextColor,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    Text(
                        text = if (hasUnsavedChanges) {
                            JiroStrings.pick(lang, "မသိမ်းရသေးပါ ($draftKeyCount keys)", "Unsaved ($draftKeyCount keys)")
                        } else {
                            JiroStrings.pick(lang, "Saved ($savedKeyCount keys)", "Saved ($savedKeyCount keys)")
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (hasUnsavedChanges) warningTextColor else successTextColor
                    )
                }
            }
        }

        // Gemini Unlimited API Keys & Active Models Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        JiroStrings.pick(
                            lang,
                            "Gemini API Keys (Unlimited · Auto-Rotate)",
                            "Gemini API Keys (Unlimited · Auto-Rotate)"
                        ),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { showGeminiKeys = !showGeminiKeys },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = if (showGeminiKeys) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (showGeminiKeys) "Hide Keys" else "Show Keys"
                        )
                    }
                }
                OutlinedTextField(
                    value = draft.geminiKeysRaw,
                    onValueChange = { v -> draft = draft.copy(geminiKeysRaw = v) },
                    label = {
                        Text(
                            JiroStrings.pick(
                                lang,
                                "AIza... သို့မဟုတ် AQ... ($draftKeyCount keys · Unlimited)",
                                "AIza... or AQ... ($draftKeyCount keys · Unlimited)"
                            )
                        )
                    },
                    visualTransformation = if (showGeminiKeys) VisualTransformation.None else PasswordVisualTransformation(),
                    minLines = 3,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = { onSaveSettings(draft) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(JiroStrings.pick(lang, "Save / သိမ်းမည်", "Save Settings"), fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            onSaveSettings(draft)
                            onTestGeminiKeys(draft.geminiKeysRaw, draft.geminiTextModel)
                        },
                        enabled = !isTestingKeys && draftKeyCount > 0,
                        modifier = Modifier.weight(1f)
                    ) {
                        if (isTestingKeys) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Verified, contentDescription = null, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.size(6.dp))
                        Text(JiroStrings.pick(lang, "Test Key စမ်းမည်", "Test Key"))
                    }
                }

                if (settingsSavedAtMs != null && !hasUnsavedChanges) {
                    Text(
                        text = JiroStrings.pick(
                            lang,
                            "API Key $savedKeyCount ခုနှင့် Model ဆက်တင်များ သိမ်းပြီးပါပြီ (Cooldown ရှင်းပြီး)",
                            "Saved $savedKeyCount API key(s) & model preferences (cooldowns reset)"
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = successTextColor
                    )
                }

                if (keyTestSummary != null) {
                    Text(
                        text = keyTestSummary.detail,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (keyTestSummary.success) successTextColor else MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                if (keyTestSummary.success) successBgColor else errorBgColor,
                                RoundedCornerShape(8.dp)
                            )
                            .padding(8.dp)
                    )
                }

                OutlinedButton(
                    onClick = {
                        onSaveSettings(draft)
                        onFetchAvailableModels(draft.geminiKeysRaw)
                    },
                    enabled = !isFetchingModels && draftKeyCount > 0,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isFetchingModels) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                    Spacer(Modifier.size(8.dp))
                    Text(
                        JiroStrings.pick(
                            lang,
                            if (fetchedModels != null) "Available Models ပြန်စစ်မည် (${fetchedModels.totalCount} တွေ့ထား)" else "Fetch Available Models (Google API မှ ဆွဲကြည့်မည်)",
                            if (fetchedModels != null) "Refresh Available Models (${fetchedModels.totalCount} found)" else "Fetch Available Models"
                        )
                    )
                }

                Text(
                    JiroStrings.pick(lang, "Gemini Text / Multimodal Model ရွေးပါ", "Gemini Text / Multimodal Model"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    textModelChoices.forEach { (modelId, label) ->
                        FilterChip(
                            selected = draft.geminiTextModel == modelId,
                            onClick = {
                                draft = draft.copy(geminiTextModel = modelId)
                                onSaveSettings(draft)
                            },
                            label = { Text(label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = draft.geminiTextModel,
                    onValueChange = { v -> draft = draft.copy(geminiTextModel = v) },
                    label = { Text("Primary Text Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = draft.geminiFallbackModel,
                    onValueChange = { v -> draft = draft.copy(geminiFallbackModel = v) },
                    label = { Text("Fallback Text Model (Auto-switch on 404/429/503)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            JiroStrings.pick(
                                lang,
                                "အဆင်ပြေသမျှ Gemini Model အားလုံး Auto-Fallback (${GeminiModelCatalog.defaultTextFallbackChain.size} ခု)",
                                "Auto-Fallback Across All ${GeminiModelCatalog.defaultTextFallbackChain.size} Working Models"
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            JiroStrings.pick(
                                lang,
                                "Primary + Fallback ၂ ခု ပြည့်သွားရင် ကျန် working Flash/Lite/Gemma model တွေဆီ အလိုအလျောက် ဆက်လှည့်သုံးမည်",
                                "Automatically rotates through all active Flash/Lite/Gemma models if primary models hit 429/503"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = draft.useAllGeminiModelsPool,
                        onCheckedChange = { enabled ->
                            draft = draft.copy(useAllGeminiModelsPool = enabled)
                            onSaveSettings(draft)
                        }
                    )
                }

                Text(
                    JiroStrings.pick(lang, "Gemini TTS Model ရွေးပါ", "Gemini TTS Model"),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ttsModelChoices.forEach { (modelId, label) ->
                        FilterChip(
                            selected = draft.geminiTtsModel == modelId,
                            onClick = {
                                draft = draft.copy(geminiTtsModel = modelId)
                                onSaveSettings(draft)
                            },
                            label = { Text(label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = draft.geminiTtsModel,
                    onValueChange = { v -> draft = draft.copy(geminiTtsModel = v) },
                    label = { Text("Gemini TTS Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        // Other LLM & Voice Clone Providers Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("LLM, Whisper & VoxCPM2 Providers", fontWeight = FontWeight.SemiBold)
                    IconButton(
                        onClick = { showProviderKeys = !showProviderKeys },
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(
                            imageVector = if (showProviderKeys) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (showProviderKeys) "Hide Provider Keys" else "Show Provider Keys"
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LlmProviderType.entries.forEach { p ->
                        FilterChip(
                            selected = draft.preferredLlmProvider == p.id,
                            onClick = {
                                draft = draft.copy(preferredLlmProvider = p.id)
                                onSaveSettings(draft)
                            },
                            label = { Text(p.label) }
                        )
                    }
                }
                val keyTransform = if (showProviderKeys) VisualTransformation.None else PasswordVisualTransformation()
                OutlinedTextField(
                    value = draft.groqApiKey,
                    onValueChange = { v -> draft = draft.copy(groqApiKey = v) },
                    label = { Text("Groq API Key (Fast Whisper + LLM)") },
                    visualTransformation = keyTransform,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draft.deepSeekApiKey,
                    onValueChange = { v -> draft = draft.copy(deepSeekApiKey = v) },
                    label = { Text("DeepSeek API Key") },
                    visualTransformation = keyTransform,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draft.openRouterApiKey,
                    onValueChange = { v -> draft = draft.copy(openRouterApiKey = v) },
                    label = { Text("OpenRouter API Key") },
                    visualTransformation = keyTransform,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = draft.voxCpmEndpointUrl,
                    onValueChange = { v -> draft = draft.copy(voxCpmEndpointUrl = v) },
                    label = { Text("VoxCPM2 Gradio/Modal/Space URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (hasUnsavedChanges) {
                    Button(
                        onClick = { onSaveSettings(draft) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(JiroStrings.pick(lang, "ပြင်ထားတာအားလုံး သိမ်းမည်", "Save All Changes"))
                    }
                }
            }
        }

        // Theme, Language & Cache Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            JiroStrings.pick(
                                lang,
                                "TTS Engine Auto-Fallback (အသံမရရင် တခြား Engine ပြောင်းသုံး)",
                                "TTS Engine Auto-Fallback"
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            JiroStrings.pick(
                                lang,
                                "ပိတ်ထားရင် ရွေးထားတဲ့ TTS Engine တစ်မျိုးတည်း (သီးသန့်) ပဲ သုံးပါမည် (အသံမရောပါ)",
                                "When OFF, each TTS engine stays strictly standalone with no cross-engine voice mixing"
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = draft.allowTtsEngineFallback,
                        onCheckedChange = { v ->
                            draft = draft.copy(allowTtsEngineFallback = v)
                            onSaveSettings(draft)
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(JiroStrings.pick(lang, "Dark Midnight Theme", "Dark Midnight Theme"))
                    Switch(
                        checked = draft.darkTheme,
                        onCheckedChange = { v ->
                            draft = draft.copy(darkTheme = v)
                            onSaveSettings(draft)
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(JiroStrings.pick(lang, "ဘာသာစကား (မြန်မာ / English)", "UI Language (MY / EN)"))
                    OutlinedButton(onClick = {
                        draft = draft.copy(uiLanguage = if (draft.uiLanguage == "MY") "EN" else "MY")
                        onSaveSettings(draft)
                    }) {
                        Text(draft.uiLanguage)
                    }
                }
                OutlinedButton(onClick = onClearCache, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, "Render Cache ရှင်းမည်", "Clear Temporary Render Cache"))
                }
            }
        }

        // Full Live Diagnostics Log Box with Copy & Clear
        DiagnosticsLogBox(
            lang = lang,
            logs = logs,
            collapsible = false,
            initiallyExpanded = true,
            maxHeightDp = 260,
            onCopied = onCopiedLogs
        )
        Spacer(Modifier.height(20.dp))
    }
}
