package com.jirocap.app.ui.screens

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jirocap.app.data.local.LlmProviderType
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.ui.i18n.JiroStrings
import com.jirocap.app.util.DiagnosticsLogger

@Composable
fun SettingsScreen(
    settings: AppSettings,
    onUpdateSettings: ((AppSettings) -> AppSettings) -> Unit,
    onClearCache: () -> Unit
) {
    val lang = settings.uiLanguage
    val logs by DiagnosticsLogger.logs.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            JiroStrings.pick(lang, "ဆက်တင်များ (API Keys & Preferences)", "Settings & API Keys"),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold
        )

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(JiroStrings.pick(lang, "Gemini API Keys (အများဆုံး 20 ခု · တစ်ကြောင်းတစ်ခု Rotate)", "Gemini API Keys (up to 20, one per line)"), fontWeight = FontWeight.SemiBold)
                OutlinedTextField(
                    value = settings.geminiKeysRaw,
                    onValueChange = { v -> onUpdateSettings { it.copy(geminiKeysRaw = v) } },
                    label = { Text("AIza... (${settings.geminiKeyList().size}/20)") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.geminiTextModel,
                    onValueChange = { v -> onUpdateSettings { it.copy(geminiTextModel = v) } },
                    label = { Text("Gemini Text/Multimodal Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.geminiTtsModel,
                    onValueChange = { v -> onUpdateSettings { it.copy(geminiTtsModel = v) } },
                    label = { Text("Gemini TTS Model") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("LLM & Whisper Providers", fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    LlmProviderType.entries.forEach { p ->
                        FilterChip(
                            selected = settings.preferredLlmProvider == p.id,
                            onClick = { onUpdateSettings { it.copy(preferredLlmProvider = p.id) } },
                            label = { Text(p.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = settings.groqApiKey,
                    onValueChange = { v -> onUpdateSettings { it.copy(groqApiKey = v) } },
                    label = { Text("Groq API Key (Fast Whisper + LLM)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.deepSeekApiKey,
                    onValueChange = { v -> onUpdateSettings { it.copy(deepSeekApiKey = v) } },
                    label = { Text("DeepSeek API Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.openRouterApiKey,
                    onValueChange = { v -> onUpdateSettings { it.copy(openRouterApiKey = v) } },
                    label = { Text("OpenRouter API Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = settings.voxCpmEndpointUrl,
                    onValueChange = { v -> onUpdateSettings { it.copy(voxCpmEndpointUrl = v) } },
                    label = { Text("VoxCPM2 Gradio/Space URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(JiroStrings.pick(lang, "Dark Midnight Theme", "Dark Midnight Theme"))
                    Switch(checked = settings.darkTheme, onCheckedChange = { v -> onUpdateSettings { it.copy(darkTheme = v) } })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(JiroStrings.pick(lang, "ဘာသာစကား (မြန်မာ / English)", "UI Language (MY / EN)"))
                    OutlinedButton(onClick = {
                        onUpdateSettings { it.copy(uiLanguage = if (it.uiLanguage == "MY") "EN" else "MY") }
                    }) {
                        Text(settings.uiLanguage)
                    }
                }
                OutlinedButton(onClick = onClearCache, modifier = Modifier.fillMaxWidth()) {
                    Text(JiroStrings.pick(lang, "Render Cache ရှင်းမည်", "Clear Temporary Render Cache"))
                }
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface), modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Diagnostics Log (${logs.size})", fontWeight = FontWeight.SemiBold)
                    OutlinedButton(onClick = { DiagnosticsLogger.clear() }) { Text("Clear") }
                }
                if (logs.isEmpty()) {
                    Text("No log entries yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    logs.takeLast(20).forEach { line ->
                        Text(line, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))
    }
}
