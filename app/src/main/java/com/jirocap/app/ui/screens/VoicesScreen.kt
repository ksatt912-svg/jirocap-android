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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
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
import com.jirocap.app.engine.tts.VoicePreviewManager
import com.jirocap.app.engine.tts.VoicePreviewPhase
import com.jirocap.app.engine.tts.VoicePreviewUiState
import com.jirocap.app.ui.i18n.JiroStrings
import java.io.File

@Composable
fun VoicesScreen(
    lang: String,
    voices: List<VoiceProfileEntity>,
    voxServerUrl: String,
    previewState: VoicePreviewUiState,
    onPreviewVoice: (VoiceProfileEntity) -> Unit,
    onPlayVoxRef: (VoiceProfileEntity) -> Unit,
    onStopPreview: () -> Unit,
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
                    "▶ နှိပ်ပြီး အသံတိုင်းကို တိုက်ရိုက်နားထောင်စမ်းသပ်နိုင်ပါတယ်။ Edge TTS 403 ဖြစ်ရင် Gemini TTS သို့ auto-fallback ပြောင်းပေးပါသည်။",
                    "Tap ▶ on any voice to audition a live Burmese sample. Edge TTS auto-falls back to Gemini TTS on 403."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (!previewState.message.isNullOrBlank()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            modifier = Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (previewState.phase == VoicePreviewPhase.LOADING) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                            } else {
                                Icon(Icons.Default.GraphicEq, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                            }
                            Text(
                                text = previewState.message,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        if (previewState.phase != VoicePreviewPhase.IDLE) {
                            OutlinedButton(onClick = onStopPreview) {
                                Icon(Icons.Default.Stop, contentDescription = "Stop", modifier = Modifier.size(16.dp))
                                Spacer(Modifier.size(4.dp))
                                Text("Stop")
                            }
                        }
                    }
                }
            }
        }

        items(voices, key = { it.id }) { v ->
            val engine = TtsEngineType.fromId(v.engineId)
            val sampleKey = VoicePreviewManager.sampleKey(v.id)
            val refKey = VoicePreviewManager.refKey(v.id)
            val isSampleLoading = previewState.activeKey == sampleKey && previewState.phase == VoicePreviewPhase.LOADING
            val isSamplePlaying = previewState.activeKey == sampleKey && previewState.phase == VoicePreviewPhase.PLAYING
            val isRefPlaying = previewState.activeKey == refKey && previewState.phase == VoicePreviewPhase.PLAYING
            val hasRefFile = v.referenceAudioPath?.let(::File)?.let { it.exists() && it.length() > 100L } == true

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(v.displayName, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${engine.label} · ${v.gender.uppercase()}" +
                                    if (engine == TtsEngineType.VOXCPM2 && hasRefFile) " · Ref Ready ✓" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Live ▶ Preview / ⏹ Stop button for Edge, Nara, Gemini
                            if (engine != TtsEngineType.VOXCPM2) {
                                FilledTonalIconButton(
                                    onClick = {
                                        if (isSampleLoading || isSamplePlaying) onStopPreview() else onPreviewVoice(v)
                                    }
                                ) {
                                    when {
                                        isSampleLoading -> CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                                        isSamplePlaying -> Icon(Icons.Default.Stop, contentDescription = "Stop Preview")
                                        else -> Icon(Icons.Default.PlayArrow, contentDescription = "Preview Voice")
                                    }
                                }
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
                                        Text(JiroStrings.pick(lang, "Ref အသံထည့်", "Pick Ref"))
                                    }
                                }
                                else -> Unit
                            }
                        }
                    }

                    // VoxCPM2 extra row: Play Reference Clip + Live Clone Sample (when server URL is configured)
                    if (engine == TtsEngineType.VOXCPM2) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = { if (isRefPlaying) onStopPreview() else onPlayVoxRef(v) },
                                enabled = hasRefFile,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (isRefPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.size(4.dp))
                                Text(JiroStrings.pick(lang, if (isRefPlaying) "Stop Ref" else "Ref နားထောင်", if (isRefPlaying) "Stop Ref" else "Play Ref"))
                            }
                            Button(
                                onClick = { if (isSampleLoading || isSamplePlaying) onStopPreview() else onPreviewVoice(v) },
                                enabled = hasRefFile && voxServerUrl.isNotBlank(),
                                modifier = Modifier.weight(1f)
                            ) {
                                when {
                                    isSampleLoading -> CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary
                                    )
                                    isSamplePlaying -> Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    else -> Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.size(4.dp))
                                Text(
                                    JiroStrings.pick(
                                        lang,
                                        if (isSamplePlaying) "Stop Clone" else "Clone စမ်းမည်",
                                        if (isSamplePlaying) "Stop Clone" else "Test Clone"
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}
