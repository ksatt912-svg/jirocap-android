package com.jirocap.app.ui.screens

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoStories
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jirocap.app.R
import com.jirocap.app.data.local.ProjectEntity
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.ui.i18n.JiroStrings

@Composable
fun HomeScreen(
    settings: AppSettings,
    projects: List<ProjectEntity>,
    importingVideoName: String?,
    onToggleTheme: () -> Unit,
    onToggleLanguage: () -> Unit,
    onCreateProject: (WorkflowMode, Uri, String) -> Unit,
    onOpenProject: (String) -> Unit,
    onDeleteProject: (String) -> Unit
) {
    val context = LocalContext.current
    val lang = settings.uiLanguage
    var pendingMode by remember { mutableStateOf(WorkflowMode.RECAP_TRANSLATE) }
    var projectToDelete by remember { mutableStateOf<ProjectEntity?>(null) }

    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val name = queryDisplayName(context, uri) ?: "video.mp4"
            onCreateProject(pendingMode, uri, name)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_jirocap_logo),
                        contentDescription = "JiroCap Logo",
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                    )
                    Column {
                        Text(
                            text = "JiroCap",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = JiroStrings.pick(lang, "မြန်မာ Recap & Dubbing စတူဒီယို", "Burmese Recap & Dubbing Studio"),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(onClick = onToggleLanguage) {
                        Text(if (lang == "MY") "EN" else "MY")
                    }
                    IconButton(onClick = onToggleTheme) {
                        Icon(
                            imageVector = if (settings.darkTheme) Icons.Default.LightMode else Icons.Default.DarkMode,
                            contentDescription = "Toggle Theme"
                        )
                    }
                }
            }
        }

        item {
            WorkflowHeroCard(
                title = JiroStrings.pick(lang, "Original Recap (4-Stage AI)", "Original Recap (4-Stage AI)"),
                description = JiroStrings.pick(
                    lang,
                    "ဗီဒီယိုကို 55s အပိုင်းလိုက်ကြည့်ပြီး ဇာတ်ကောင် Registry + Continuity Ledger + Fair Use 1.5s pieces ဖြင့် မြန်မာဇာတ်ကြောင်းပြန် ဖန်တီးမည်။",
                    "4-Stage multimodal 55s beat analysis, Cross-Clip Cast Registry, 1-5 scoring, Written Continuity Ledger, and Fair Use 1.5s pieces."
                ),
                icon = Icons.Default.AutoStories,
                highlightPrimary = true,
                onClick = {
                    pendingMode = WorkflowMode.ORIGINAL_RECAP
                    videoPicker.launch("video/*")
                }
            )
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                WorkflowCompactCard(
                    title = JiroStrings.pick(lang, "Recap ဘာသာပြန်", "Recap Translate"),
                    subtitle = JiroStrings.pick(lang, "Whisper / OCR / SRT + Flow TTS", "Whisper / OCR / SRT + Flow TTS"),
                    icon = Icons.Default.Translate,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        pendingMode = WorkflowMode.RECAP_TRANSLATE
                        videoPicker.launch("video/*")
                    }
                )
                WorkflowCompactCard(
                    title = JiroStrings.pick(lang, "Dubbing စတူဒီယို", "Dubbing Studio"),
                    subtitle = JiroStrings.pick(lang, "ကျား/မ အသံခွဲ + Vocal Cancel", "Multi-Voice + Vocal Cancel"),
                    icon = Icons.Default.RecordVoiceOver,
                    modifier = Modifier.weight(1f),
                    onClick = {
                        pendingMode = WorkflowMode.DUBBING
                        videoPicker.launch("video/*")
                    }
                )
            }
        }

        if (!importingVideoName.isNullOrBlank()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = JiroStrings.pick(
                                lang,
                                "ဗီဒီယိုထည့်သွင်းနေသည်: $importingVideoName",
                                "Importing video: $importingVideoName"
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(4.dp))
            Text(
                text = JiroStrings.pick(lang, "လတ်တလော Project များ", "Recent Projects"),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }

        if (projects.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = JiroStrings.pick(
                            lang,
                            "Project မရှိသေးပါ။ အပေါ်က Workflow တစ်ခုကို နှိပ်ပြီး ဗီဒီယိုရွေးစတင်ပါ။",
                            "No projects yet. Pick a workflow above to import a video."
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(18.dp)
                    )
                }
            }
        } else {
            items(projects, key = { it.id }) { proj ->
                val mode = proj.mode()
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onOpenProject(proj.id) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(proj.title, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(2.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = RoundedCornerShape(6.dp)
                                ) {
                                    Text(
                                        text = JiroStrings.pick(lang, mode.labelMm, mode.labelEn),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                    )
                                }
                                Text(
                                    text = "${proj.sourceDurationMs / 1000}s · ${proj.sourceWidth}x${proj.sourceHeight}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        IconButton(onClick = { projectToDelete = proj }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete Project", tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.height(20.dp)) }
    }

    val confirmProj = projectToDelete
    if (confirmProj != null) {
        AlertDialog(
            onDismissRequest = { projectToDelete = null },
            title = {
                Text(JiroStrings.pick(lang, "Project ဖျက်မှာ သေချာပါသလား?", "Delete Project?"))
            },
            text = {
                Text(
                    JiroStrings.pick(
                        lang,
                        "\"${confirmProj.title}\" နှင့် ထုတ်ထားသည့် Script/Audio ဖိုင်များအားလုံး ဖျက်ပစ်ပါမည်။",
                        "Delete \"${confirmProj.title}\" and all its scripts, TTS audio, and temporary files?"
                    )
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        onDeleteProject(confirmProj.id)
                        projectToDelete = null
                    }
                ) {
                    Text(
                        JiroStrings.pick(lang, "ဖျက်မည်", "Delete"),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.Bold
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { projectToDelete = null }) {
                    Text(JiroStrings.pick(lang, "မဖျက်တော့ပါ", "Cancel"))
                }
            }
        )
    }
}

@Composable
private fun WorkflowHeroCard(
    title: String,
    description: String,
    icon: ImageVector,
    highlightPrimary: Boolean,
    onClick: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (highlightPrimary) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface
        ),
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

@Composable
private fun WorkflowCompactCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(14.dp),
        modifier = modifier.clickable(onClick = onClick)
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
            Text(subtitle, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun queryDisplayName(context: android.content.Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()
