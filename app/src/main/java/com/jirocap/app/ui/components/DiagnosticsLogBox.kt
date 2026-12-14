package com.jirocap.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.jirocap.app.ui.i18n.JiroStrings
import com.jirocap.app.util.DiagnosticsLogger

/**
 * Live scrollable Log Box showing real-time API rotation, TTS, and GPU Render diagnostics.
 * Includes Copy All, Clear, and auto-scrolls to newest entry.
 */
@Composable
fun DiagnosticsLogBox(
    lang: String,
    logs: List<String>,
    modifier: Modifier = Modifier,
    collapsible: Boolean = false,
    initiallyExpanded: Boolean = true,
    maxHeightDp: Int = 220,
    onCopied: (() -> Unit)? = null
) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    val vScroll = rememberScrollState()
    val visibleLogs = remember(logs) { logs.takeLast(80) }

    LaunchedEffect(visibleLogs.size, expanded) {
        if (expanded && visibleLogs.isNotEmpty()) {
            vScroll.animateScrollTo(vScroll.maxValue)
        }
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = modifier
            .fillMaxWidth()
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.55f), RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .let { if (collapsible) it.clickable { expanded = !expanded } else it },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        Icons.Default.Terminal,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = JiroStrings.pick(lang, "Live Log Box (${logs.size})", "Live Log Box (${logs.size})"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            if (logs.isNotEmpty()) {
                                clipboard.setText(AnnotatedString(logs.joinToString("\n")))
                                onCopied?.invoke()
                            }
                        },
                        enabled = logs.isNotEmpty(),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "Copy Logs", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = { DiagnosticsLogger.clear() },
                        enabled = logs.isNotEmpty(),
                        modifier = Modifier.size(44.dp)
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "Clear Logs", modifier = Modifier.size(18.dp))
                    }
                    if (collapsible) {
                        IconButton(
                            onClick = { expanded = !expanded },
                            modifier = Modifier.size(44.dp)
                        ) {
                            Icon(
                                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = if (expanded) "Collapse Logs" else "Expand Logs"
                            )
                        }
                    }
                }
            }

            if (expanded) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 72.dp, max = maxHeightDp.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF060A14))
                        .border(1.dp, Color(0xFF334155), RoundedCornerShape(8.dp))
                        .padding(10.dp)
                        .verticalScroll(vScroll)
                        .horizontalScroll(rememberScrollState())
                ) {
                    if (visibleLogs.isEmpty()) {
                        Text(
                            text = JiroStrings.pick(
                                lang,
                                "Log မရှိသေးပါ — အလုပ်စတင်တာနဲ့ ဒီနေရာမှာ အသေးစိတ် တိုက်ရိုက်ပေါ်လာပါမယ်။",
                                "No log entries yet — live pipeline, API rotation, and render status will appear here."
                            ),
                            color = Color(0xFF94A3B8),
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            visibleLogs.forEach { line ->
                                val lineColor = when {
                                    line.contains("] ERR:") || line.contains("error", ignoreCase = true) -> Color(0xFFF87171)
                                    line.contains("] WARN:") || line.contains("429") || line.contains("503") -> Color(0xFFFBBF24)
                                    line.contains("] OK:") -> Color(0xFF4ADE80)
                                    else -> Color(0xFFCBD5E1)
                                }
                                Text(
                                    text = line,
                                    color = lineColor,
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                }
            } else if (visibleLogs.isNotEmpty()) {
                val latest = visibleLogs.last()
                Text(
                    text = latest,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (latest.contains("ERR:")) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2
                )
            }
        }
    }
}
