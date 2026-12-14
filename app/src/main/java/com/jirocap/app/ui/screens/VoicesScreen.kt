package com.jirocap.app.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.ui.i18n.JiroStrings

@Composable
fun VoicesScreen(
    lang: String,
    voices: List<VoiceProfileEntity>,
    onDownloadNara: (String) -> Unit,
    onImportVoxRef: (String, android.net.Uri) -> Unit
) {
    var pendingVoxId by remember { mutableStateOf("voxcpm_custom") }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) onImportVoxRef(pendingVoxId, uri)
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text(
                JiroStrings.pick(lang, "အသံ စတူဒီယို (Edge · Nara · Gemini · VoxCPM2)", "Voice Studio (Edge · Nara · Gemini · VoxCPM2)"),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
            Text(
                JiroStrings.pick(
                    lang,
                    "Edge TTS 403 ပိတ်ခံရရင် Gemini TTS သို့ auto-fallback ပြောင်းထုတ်ပေးပါသည်။",
                    "Edge TTS automatically falls back to Gemini TTS on HTTP 403 blocks."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        items(voices, key = { it.id }) { v ->
            val engine = TtsEngineType.fromId(v.engineId)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(v.displayName, fontWeight = FontWeight.SemiBold)
                        Text(
                            "${engine.label} · ${v.gender.uppercase()}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    when (engine) {
                        TtsEngineType.NARA_OFFLINE -> {
                            Button(onClick = { onDownloadNara(v.voiceCode) }) {
                                Text(JiroStrings.pick(lang, if (v.isDownloaded) "Ready" else "ဒေါင်းမည် (~173MB)", if (v.isDownloaded) "Ready" else "Download"))
                            }
                        }
                        TtsEngineType.VOXCPM2 -> {
                            OutlinedButton(onClick = {
                                pendingVoxId = v.id
                                audioPicker.launch("audio/*")
                            }) {
                                Text(JiroStrings.pick(lang, "Ref အသံထည့်", "Pick Ref Clip"))
                            }
                        }
                        else -> {
                            Text("Ready", color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}
