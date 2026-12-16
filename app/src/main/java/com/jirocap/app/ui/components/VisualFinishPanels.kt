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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jirocap.app.data.local.AntiHashFilterMode
import com.jirocap.app.data.local.AspectRatioMode
import com.jirocap.app.data.local.DelogoBox
import com.jirocap.app.data.local.DelogoMode
import com.jirocap.app.data.local.ExportResolution
import com.jirocap.app.data.local.FrameStyleMode
import com.jirocap.app.data.local.RenderConfigEntity
import com.jirocap.app.data.local.ScaleFitMode
import com.jirocap.app.data.local.WorkflowMode
import com.jirocap.app.ui.i18n.JiroStrings
import kotlin.math.roundToInt

/**
 * Step 5 Visual Finishing & Export Panels:
 * Delogo (Multi-box GPU), Ratio Crop, Frame/Border, Title & Episode Tag, Subtitle & Custom Font, Fair Use & Export.
 */
@Composable
fun VisualFinishPanels(
    lang: String,
    mode: WorkflowMode,
    renderConfig: RenderConfigEntity,
    selectedBoxId: String?,
    onSelectBox: (String) -> Unit,
    onAddDelogoBox: () -> Unit,
    onUpdateBoxes: (List<DelogoBox>) -> Unit,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit,
    onPickCustomFont: (forTitle: Boolean) -> Unit,
    onPickLogoImage: () -> Unit,
    onRenderExport: () -> Unit,
    isRendering: Boolean
) {
    var activeSubTab by remember { mutableIntStateOf(0) }
    val subTabs = listOf(
        JiroStrings.pick(lang, "Delogo / Blur", "Delogo"),
        JiroStrings.pick(lang, "Ratio / Crop", "Ratio Crop"),
        JiroStrings.pick(lang, "ဘောင် (Frame)", "Frame"),
        JiroStrings.pick(lang, "ခေါင်းစဉ် (Title)", "Title"),
        JiroStrings.pick(lang, "Logo (တံဆိပ်)", "Logo"),
        JiroStrings.pick(lang, "စာတန်း (Sub)", "Subtitle"),
        JiroStrings.pick(lang, "Filter & Export", "Filter & Export")
    )

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            subTabs.forEachIndexed { idx, label ->
                FilterChip(
                    selected = activeSubTab == idx,
                    onClick = { activeSubTab = idx },
                    label = { Text(label) }
                )
            }
        }

        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when (activeSubTab) {
                    0 -> DelogoPanel(lang, renderConfig, selectedBoxId, onSelectBox, onAddDelogoBox, onUpdateBoxes)
                    1 -> RatioCropPanel(lang, renderConfig, onUpdateConfig)
                    2 -> FrameBorderPanel(lang, renderConfig, onUpdateConfig)
                    3 -> TitleBannerPanel(lang, renderConfig, onUpdateConfig) { onPickCustomFont(true) }
                    4 -> LogoBannerPanel(lang, renderConfig, onUpdateConfig, onPickLogoImage)
                    5 -> SubtitleStylePanel(lang, renderConfig, onUpdateConfig) { onPickCustomFont(false) }
                    6 -> FairUseExportPanel(lang, mode, renderConfig, onUpdateConfig)
                }
            }
        }

        Button(
            onClick = onRenderExport,
            enabled = !isRendering,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
        ) {
            Text(
                text = JiroStrings.pick(
                    lang,
                    if (isRendering) "GPU Render လုပ်နေသည်..." else "GPU Video ထုတ်ပြီး Gallery သိမ်းမည်",
                    if (isRendering) "Rendering on GPU..." else "Render & Save to Gallery"
                ),
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun DelogoPanel(
    lang: String,
    cfg: RenderConfigEntity,
    selectedBoxId: String?,
    onSelectBox: (String) -> Unit,
    onAddBox: () -> Unit,
    onUpdateBoxes: (List<DelogoBox>) -> Unit
) {
    val boxes = remember(cfg.delogoBoxesJson) { cfg.toDelogoBoxes() }
    val activeBox = boxes.firstOrNull { it.id == selectedBoxId } ?: boxes.firstOrNull()

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            JiroStrings.pick(lang, "GPU Delogo / Blur Boxes (${boxes.size}/4)", "GPU Delogo Boxes (${boxes.size}/4)"),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold
        )
        OutlinedButton(onClick = onAddBox, enabled = boxes.size < 4) {
            Text(JiroStrings.pick(lang, "+ Box ထည့်", "+ Add Box"))
        }
    }

    if (boxes.isEmpty()) {
        Text(
            JiroStrings.pick(
                lang,
                "Logo/စာတန်း ဖျောက်ချင်ရင် + Box ထည့် နှိပ်ပြီး Preview ပေါ်မှာ လက်နဲ့ဆွဲချိန်ပါ။",
                "Tap + Add Box, then drag and resize directly on the preview."
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            boxes.forEachIndexed { idx, b ->
                FilterChip(
                    selected = b.id == activeBox?.id,
                    onClick = { onSelectBox(b.id) },
                    label = { Text("Box ${idx + 1} (${b.mode.id})") }
                )
            }
        }

        if (activeBox != null) {
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DelogoMode.entries.forEach { m ->
                    FilterChip(
                        selected = activeBox.mode == m,
                        onClick = {
                            onUpdateBoxes(boxes.map { if (it.id == activeBox.id) it.copy(mode = m) else it })
                        },
                        label = { Text(JiroStrings.pick(lang, m.labelMm, m.labelEn)) }
                    )
                }
            }

            Text(
                "${JiroStrings.pick(lang, "အကျယ် (Width)", "Width")}: ${String.format("%.1f", activeBox.w * 100f)}% · ${JiroStrings.pick(lang, "အမြင့် (Height)", "Height")}: ${String.format("%.1f", activeBox.h * 100f)}%"
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Slider(
                    value = activeBox.w,
                    onValueChange = { v ->
                        onUpdateBoxes(boxes.map { if (it.id == activeBox.id) it.copy(w = v).clamped() else it })
                    },
                    valueRange = 0.03f..1.0f,
                    modifier = Modifier.weight(1f)
                )
                Slider(
                    value = activeBox.h,
                    onValueChange = { v ->
                        onUpdateBoxes(boxes.map { if (it.id == activeBox.id) it.copy(h = v).clamped() else it })
                    },
                    valueRange = 0.015f..0.80f,
                    modifier = Modifier.weight(1f)
                )
            }

            Text("${JiroStrings.pick(lang, "အား (Strength)", "Strength")}: ${(activeBox.strength * 100).roundToInt()}%")
            Slider(
                value = activeBox.strength,
                onValueChange = { v ->
                    onUpdateBoxes(boxes.map { if (it.id == activeBox.id) it.copy(strength = v) else it })
                },
                valueRange = 0.1f..1.0f
            )

            Text("${JiroStrings.pick(lang, "အနားသားချော (Feather)", "Edge Feather")}: ${(activeBox.feather * 100).roundToInt()}%")
            Slider(
                value = activeBox.feather,
                onValueChange = { v ->
                    onUpdateBoxes(boxes.map { if (it.id == activeBox.id) it.copy(feather = v) else it })
                },
                valueRange = 0.0f..0.35f
            )
        }
    }
}

@Composable
private fun RatioCropPanel(
    lang: String,
    cfg: RenderConfigEntity,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit
) {
    Text(JiroStrings.pick(lang, "Output Aspect Ratio", "Output Aspect Ratio"), fontWeight = FontWeight.SemiBold)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AspectRatioMode.entries.forEach { r ->
            FilterChip(
                selected = cfg.aspectRatioId == r.id,
                onClick = { onUpdateConfig { it.copy(aspectRatioId = r.id) } },
                label = { Text(r.label) }
            )
        }
    }

    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        ScaleFitMode.entries.forEach { s ->
            FilterChip(
                selected = cfg.scaleFitModeId == s.id,
                onClick = { onUpdateConfig { it.copy(scaleFitModeId = s.id) } },
                label = { Text(JiroStrings.pick(lang, s.labelMm, s.labelEn)) }
            )
        }
    }

    Text("Zoom: ${String.format("%.2f", cfg.zoom)}x")
    Slider(
        value = cfg.zoom,
        onValueChange = { z -> onUpdateConfig { it.copy(zoom = z) } },
        valueRange = 0.7f..2.5f
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "Mirror (ရုပ်ပဲ လှန်မည် · စာတန်းမလှန်)", "Mirror Video Only (Keep Text Normal)"))
        Switch(
            checked = cfg.mirrorVideoOnly,
            onCheckedChange = { checked -> onUpdateConfig { it.copy(mirrorVideoOnly = checked) } }
        )
    }

    OutlinedButton(onClick = {
        onUpdateConfig { it.copy(zoom = 1f, panX = 0f, panY = 0f, cropLeft = 0f, cropTop = 0f, cropRight = 1f, cropBottom = 1f) }
    }) {
        Text(JiroStrings.pick(lang, "Crop / Zoom ပြန် reset မည်", "Reset Crop & Zoom"))
    }
}

@Composable
private fun FrameBorderPanel(
    lang: String,
    cfg: RenderConfigEntity,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit
) {
    Text(JiroStrings.pick(lang, "ဘောင်ဒီဇိုင်း (Frame / Border)", "Frame & Border Style"), fontWeight = FontWeight.SemiBold)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        FrameStyleMode.entries.forEach { f ->
            FilterChip(
                selected = cfg.frameStyleId == f.id,
                onClick = { onUpdateConfig { it.copy(frameStyleId = f.id) } },
                label = { Text(f.label) }
            )
        }
    }
    val selectedFrame = FrameStyleMode.fromId(cfg.frameStyleId)
    if (selectedFrame.isGlassShader) {
        Text(
            JiroStrings.pick(
                lang,
                "3-Layer Living Glass Shader: အပြင် 1.0x ကြည်လင်အနား + အလယ် 1.32x 21-tap Blur ဖန်သားဘောင် + အတွင်း Rounded Window",
                "3-Layer Living Glass Shader: 1.0x crisp outer rim + 1.32x 21-tap Gaussian blur glass ring + rounded inner window"
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    } else if (selectedFrame != FrameStyleMode.NONE) {
        Text("${JiroStrings.pick(lang, "ဘောင်အထူ", "Border Thickness")}: ${cfg.frameBorderThicknessPx} px")
        Slider(
            value = cfg.frameBorderThicknessPx.toFloat(),
            onValueChange = { v -> onUpdateConfig { it.copy(frameBorderThicknessPx = v.roundToInt()) } },
            valueRange = 4f..36f
        )
        Text("${JiroStrings.pick(lang, "ထောင့်ဝိုင်း (Corner Radius)", "Corner Radius")}: ${cfg.frameCornerRadiusPx} px")
        Slider(
            value = cfg.frameCornerRadiusPx.toFloat(),
            onValueChange = { v -> onUpdateConfig { it.copy(frameCornerRadiusPx = v.roundToInt()) } },
            valueRange = 0f..56f
        )
    }
}

@Composable
private fun TitleBannerPanel(
    lang: String,
    cfg: RenderConfigEntity,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit,
    onPickCustomFont: () -> Unit
) {
    val t = remember(cfg.titleConfigJson) { cfg.toTitleConfig() }
    fun save(next: com.jirocap.app.data.local.TitleOverlayConfig) {
        onUpdateConfig { it.copy(titleConfigJson = RenderConfigEntity.encodeTitleConfig(next)) }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "Title ခေါင်းစဉ် ထည့်မည်", "Enable Title Banner"), fontWeight = FontWeight.SemiBold)
        Switch(checked = t.enabled, onCheckedChange = { save(t.copy(enabled = it)) })
    }

    OutlinedTextField(
        value = t.text,
        onValueChange = { save(t.copy(text = it)) },
        label = { Text(JiroStrings.pick(lang, "Title စာသား (Enter နှိပ်ပြီး ၂ ကြောင်းခွဲနိုင်သည်)", "Title Text (multi-line supported)")) },
        singleLine = false,
        minLines = 2,
        maxLines = 4,
        modifier = Modifier.fillMaxWidth()
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "အပိုင်းနံပါတ် Tag ({mm})", "Episode Tag ({mm})"))
        Switch(checked = t.showEpisodeTag, onCheckedChange = { save(t.copy(showEpisodeTag = it)) })
    }

    if (t.showEpisodeTag) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = t.episodeTagTemplate,
                onValueChange = { save(t.copy(episodeTagTemplate = it)) },
                label = { Text("Template ({mm}, {n})") },
                singleLine = true,
                modifier = Modifier.weight(1.4f)
            )
            OutlinedTextField(
                value = t.episodeNumber.toString(),
                onValueChange = { v -> v.toIntOrNull()?.let { save(t.copy(episodeNumber = it.coerceIn(1, 999))) } },
                label = { Text("Ep #") },
                singleLine = true,
                modifier = Modifier.weight(0.6f)
            )
        }
    }

    Text("${JiroStrings.pick(lang, "စာလုံးအရွယ်", "Font Size")}: ${t.fontSizeSp.roundToInt()} sp")
    Slider(
        value = t.fontSizeSp.coerceIn(10f, 36f),
        onValueChange = { save(t.copy(fontSizeSp = it)) },
        valueRange = 10f..36f
    )

    Text("${JiroStrings.pick(lang, "Box အကျယ်", "Max Box Width")}: ${(t.maxWidthFraction * 100).roundToInt()}%")
    Slider(
        value = t.maxWidthFraction.coerceIn(0.35f, 0.92f),
        onValueChange = { save(t.copy(maxWidthFraction = it)) },
        valueRange = 0.35f..0.92f
    )

    Text(JiroStrings.pick(lang, "စာသားညှိပုံ (Align) & အမြန်နေရာချ", "Align & Quick Position"), fontWeight = FontWeight.SemiBold)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf(
            "left" to JiroStrings.pick(lang, "ဘယ်ညှိ", "Left"),
            "center" to JiroStrings.pick(lang, "အလယ်ညှိ", "Center"),
            "right" to JiroStrings.pick(lang, "ညာညှိ", "Right")
        ).forEach { (alignId, label) ->
            FilterChip(
                selected = t.textAlign == alignId,
                onClick = { save(t.copy(textAlign = alignId)) },
                label = { Text(label) }
            )
        }
    }

    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf(
            Triple(0.38f, 0.10f, JiroStrings.pick(lang, "ဘယ်အပေါ်", "Top-Left")),
            Triple(0.50f, 0.10f, JiroStrings.pick(lang, "အပေါ်အလယ်", "Top-Center")),
            Triple(0.62f, 0.10f, JiroStrings.pick(lang, "ညာအပေါ်", "Top-Right")),
            Triple(0.50f, 0.50f, JiroStrings.pick(lang, "အလယ်", "Center")),
            Triple(0.50f, 0.78f, JiroStrings.pick(lang, "အောက်", "Lower"))
        ).forEach { (px, py, label) ->
            FilterChip(
                selected = kotlin.math.abs(t.posX - px) < 0.04f && kotlin.math.abs(t.posY - py) < 0.04f,
                onClick = { save(t.copy(posX = px, posY = py)) },
                label = { Text(label) }
            )
        }
    }

    Text("${JiroStrings.pick(lang, "ဘယ်-ညာ (X)", "Horizontal X")}: ${(t.posX * 100).roundToInt()}% · ${JiroStrings.pick(lang, "အပေါ်-အောက် (Y)", "Vertical Y")}: ${(t.posY * 100).roundToInt()}%")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Slider(
            value = t.posX.coerceIn(0.05f, 0.95f),
            onValueChange = { save(t.copy(posX = it)) },
            valueRange = 0.05f..0.95f,
            modifier = Modifier.weight(1f)
        )
        Slider(
            value = t.posY.coerceIn(0.05f, 0.95f),
            onValueChange = { save(t.copy(posY = it)) },
            valueRange = 0.05f..0.95f,
            modifier = Modifier.weight(1f)
        )
    }

    Text(JiroStrings.pick(lang, "စာသားအရောင် & Style", "Title Color & Style"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    FilterChip(
        selected = t.textColorHex == 0xFFF3FF53L && t.strokeColorHex == 0xFF000000L,
        onClick = { save(t.copy(textColorHex = 0xFFF3FF53L, strokeColorHex = 0xFF000000L, bgOpacity = 0f)) },
        label = { Text(JiroStrings.pick(lang, "Aa CapCut အဝါ + ဘောင်မည်း", "Aa CapCut Yellow + Stroke")) }
    )
    SubtitleColorSwatchRow(
        swatches = listOf(
            0xFFF3FF53L to JiroStrings.pick(lang, "CapCut အဝါ", "CapCut Yellow"),
            0xFFFFFFFFL to JiroStrings.pick(lang, "အဖြူ", "White"),
            0xFFFDE047L to JiroStrings.pick(lang, "အဝါနု", "Yellow"),
            0xFFFBBF24L to JiroStrings.pick(lang, "ရွှေရောင်", "Gold"),
            0xFF38BDF8L to JiroStrings.pick(lang, "မိုးပြာ", "Cyan")
        ),
        selectedHex = t.textColorHex,
        onSelect = { hex -> save(t.copy(textColorHex = hex)) }
    )

    Text(JiroStrings.pick(lang, "စာလုံးအနားသတ် (Outline)", "Outline Color"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
    SubtitleColorSwatchRow(
        swatches = listOf(
            0xFF000000L to JiroStrings.pick(lang, "အမည်း", "Black"),
            0xFF0A1020L to JiroStrings.pick(lang, "နက်ပြာ", "Navy"),
            0xFFFFFFFFL to JiroStrings.pick(lang, "အဖြူ", "White"),
            0x00000000L to JiroStrings.pick(lang, "မထည့်", "None")
        ),
        selectedHex = t.strokeColorHex,
        onSelect = { hex -> save(t.copy(strokeColorHex = hex)) }
    )

    Text("${JiroStrings.pick(lang, "နောက်ခံ Box မြင်သာမှု", "Background Opacity")}: ${(t.bgOpacity * 100).roundToInt()}%")
    Slider(value = t.bgOpacity, onValueChange = { save(t.copy(bgOpacity = it)) }, valueRange = 0f..1f)

    OutlinedButton(onClick = onPickCustomFont) {
        Text(JiroStrings.pick(lang, "ကိုယ်ပိုင် Font (.ttf/.otf) ရွေးမည်", "Import Custom Font (.ttf/.otf)"))
    }
}

@Composable
private fun LogoBannerPanel(
    lang: String,
    cfg: RenderConfigEntity,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit,
    onPickLogoImage: () -> Unit
) {
    val logo = remember(cfg.logoConfigJson) { cfg.toLogoConfig() }
    fun save(next: com.jirocap.app.data.local.LogoOverlayConfig) {
        onUpdateConfig { it.copy(logoConfigJson = RenderConfigEntity.encodeLogoConfig(next)) }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "Channel Logo ထည့်မည်", "Enable Channel Logo"), fontWeight = FontWeight.SemiBold)
        Switch(checked = logo.enabled, onCheckedChange = { save(logo.copy(enabled = it)) })
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Button(onClick = onPickLogoImage, modifier = Modifier.weight(1f)) {
            Text(JiroStrings.pick(lang, "Logo ပုံ (PNG/JPG) ရွေးမည်", "Pick Logo Image"))
        }
        if (!logo.imagePath.isNullOrBlank()) {
            OutlinedButton(onClick = { save(logo.copy(enabled = false, imagePath = null)) }) {
                Text(JiroStrings.pick(lang, "ဖယ်မည်", "Clear"))
            }
        }
    }

    val hasFile = !logo.imagePath.isNullOrBlank() && java.io.File(logo.imagePath).exists()
    Text(
        text = if (hasFile) {
            JiroStrings.pick(lang, "Logo တင်ပြီးပါပြီ — Preview ပေါ်မှာ လက်နဲ့ဆွဲရွှေ့နိုင်ပါသည်", "Logo loaded — drag directly on Preview or use presets below")
        } else {
            JiroStrings.pick(lang, "Transparent PNG logo ရွေးပြီး ထောင့်တစ်နေရာမှာ ချထားနိုင်ပါသည်", "Pick a PNG/JPG channel logo to place on the video")
        },
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Text("${JiroStrings.pick(lang, "Logo အရွယ်", "Logo Size")}: ${(logo.sizeFraction * 100).roundToInt()}%")
    Slider(
        value = logo.sizeFraction.coerceIn(0.06f, 0.34f),
        onValueChange = { save(logo.copy(sizeFraction = it)) },
        valueRange = 0.06f..0.34f
    )

    Text("${JiroStrings.pick(lang, "Logo ထင်ရှားမှု (Opacity)", "Logo Opacity")}: ${(logo.opacity * 100).roundToInt()}%")
    Slider(
        value = logo.opacity.coerceIn(0.15f, 1.0f),
        onValueChange = { save(logo.copy(opacity = it)) },
        valueRange = 0.15f..1.0f
    )

    Text(JiroStrings.pick(lang, "ထောင့်အမြန်ရွေး (Quick Corner)", "Quick Corner"), fontWeight = FontWeight.SemiBold)
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        listOf(
            Triple(0.87f, 0.10f, JiroStrings.pick(lang, "ညာအပေါ်", "Top-Right")),
            Triple(0.13f, 0.10f, JiroStrings.pick(lang, "ဘယ်အပေါ်", "Top-Left")),
            Triple(0.87f, 0.86f, JiroStrings.pick(lang, "ညာအောက်", "Bottom-Right")),
            Triple(0.13f, 0.86f, JiroStrings.pick(lang, "ဘယ်အောက်", "Bottom-Left"))
        ).forEach { (px, py, label) ->
            FilterChip(
                selected = kotlin.math.abs(logo.posX - px) < 0.04f && kotlin.math.abs(logo.posY - py) < 0.04f,
                onClick = { save(logo.copy(posX = px, posY = py)) },
                label = { Text(label) }
            )
        }
    }

    Text("${JiroStrings.pick(lang, "ဘယ်-ညာ (X)", "Horizontal X")}: ${(logo.posX * 100).roundToInt()}% · ${JiroStrings.pick(lang, "အပေါ်-အောက် (Y)", "Vertical Y")}: ${(logo.posY * 100).roundToInt()}%")
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        Slider(
            value = logo.posX.coerceIn(0.05f, 0.95f),
            onValueChange = { save(logo.copy(posX = it)) },
            valueRange = 0.05f..0.95f,
            modifier = Modifier.weight(1f)
        )
        Slider(
            value = logo.posY.coerceIn(0.05f, 0.95f),
            onValueChange = { save(logo.copy(posY = it)) },
            valueRange = 0.05f..0.95f,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun SubtitleStylePanel(
    lang: String,
    cfg: RenderConfigEntity,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit,
    onPickCustomFont: () -> Unit
) {
    val textColorSwatches = listOf(
        0xFFF3FF53L to JiroStrings.pick(lang, "CapCut အဝါ", "CapCut Yellow"),
        0xFFFFFFFFL to JiroStrings.pick(lang, "အဖြူ", "White"),
        0xFFFDE047L to JiroStrings.pick(lang, "အဝါနု", "Yellow"),
        0xFFFBBF24L to JiroStrings.pick(lang, "ရွှေရောင်", "Gold"),
        0xFF38BDF8L to JiroStrings.pick(lang, "မိုးပြာ", "Cyan"),
        0xFF4ADE80L to JiroStrings.pick(lang, "အစိမ်း", "Mint"),
        0xFFFB7185L to JiroStrings.pick(lang, "ပန်းရောင်", "Coral")
    )
    val outlineColorSwatches = listOf(
        0xFF000000L to JiroStrings.pick(lang, "အမည်း", "Black"),
        0xFF0A1020L to JiroStrings.pick(lang, "နက်ပြာ", "Navy"),
        0xFF7F1D1DL to JiroStrings.pick(lang, "အနီရင့်", "Crimson"),
        0x00000000L to JiroStrings.pick(lang, "မထည့်", "None")
    )
    val boxColorSwatches = listOf(
        0xFF0A1020L to JiroStrings.pick(lang, "နက်ပြာ", "Midnight"),
        0xFF000000L to JiroStrings.pick(lang, "အမည်း", "Black"),
        0xFF1E293BL to JiroStrings.pick(lang, "မီးခိုးရင့်", "Slate")
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "မြန်မာစာတန်း Burn ထည့်မည်", "Burn Burmese Subtitles"), fontWeight = FontWeight.SemiBold)
        Switch(checked = cfg.subtitleEnabled, onCheckedChange = { onUpdateConfig { c -> c.copy(subtitleEnabled = it) } })
    }

    Text(
        text = JiroStrings.pick(
            lang,
            "အများဆုံး 2 Line အလိုအလျောက်ခွဲပြီး TTS အသံနှင့် ကိုက်ညီစွာ ထုတ်ပေးမည် (16:9 / 9:16 Auto-Fit)",
            "Auto-splits to max 2 lines synced to TTS audio with responsive 16:9 & 9:16 fit."
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("Padauk-Bold.ttf" to "Padauk Bold", "MyanmarSansPro-Regular.ttf" to "Myanmar Sans").forEach { (asset, label) ->
            FilterChip(
                selected = cfg.subtitleFontName == asset && cfg.subtitleCustomFontPath == null,
                onClick = { onUpdateConfig { it.copy(subtitleFontName = asset, subtitleCustomFontPath = null) } },
                label = { Text(label) }
            )
        }
    }

    OutlinedButton(onClick = onPickCustomFont) {
        Text(JiroStrings.pick(lang, "ကိုယ်ပိုင် Font (.ttf/.otf) ထည့်မည်", "Import Custom Subtitle Font"))
    }

    Text(
        text = JiroStrings.pick(lang, "စာသားအရောင် (Text Color) & Preset", "Text Color & Preset"),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold
    )
    FilterChip(
        selected = cfg.subtitleTextColorHex == 0xFFF3FF53L &&
            cfg.subtitleOutlineColorHex == 0xFF000000L &&
            !cfg.subtitleBoxEnabled,
        onClick = {
            onUpdateConfig {
                it.copy(
                    subtitleTextColorHex = 0xFFF3FF53L,
                    subtitleOutlineColorHex = 0xFF000000L,
                    subtitleBoxEnabled = false
                )
            }
        },
        label = { Text(JiroStrings.pick(lang, "Aa CapCut အဝါ + ဘောင်မည်း", "Aa CapCut Yellow + Black Stroke")) }
    )
    SubtitleColorSwatchRow(
        swatches = textColorSwatches,
        selectedHex = cfg.subtitleTextColorHex,
        onSelect = { hex -> onUpdateConfig { it.copy(subtitleTextColorHex = hex) } }
    )

    Text(
        text = JiroStrings.pick(lang, "စာလုံးအနားသတ် (Outline Color)", "Outline Color"),
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold
    )
    SubtitleColorSwatchRow(
        swatches = outlineColorSwatches,
        selectedHex = cfg.subtitleOutlineColorHex,
        onSelect = { hex -> onUpdateConfig { it.copy(subtitleOutlineColorHex = hex) } }
    )

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "နောက်ခံ Box ထည့်မည်", "Background Box"), fontWeight = FontWeight.SemiBold)
        Switch(checked = cfg.subtitleBoxEnabled, onCheckedChange = { onUpdateConfig { c -> c.copy(subtitleBoxEnabled = it) } })
    }

    if (cfg.subtitleBoxEnabled) {
        SubtitleColorSwatchRow(
            swatches = boxColorSwatches,
            selectedHex = cfg.subtitleBoxColorHex,
            onSelect = { hex -> onUpdateConfig { it.copy(subtitleBoxColorHex = hex) } }
        )
        Text("${JiroStrings.pick(lang, "နောက်ခံ Box Opacity", "Box Opacity")}: ${(cfg.subtitleBoxOpacity * 100).roundToInt()}%")
        Slider(
            value = cfg.subtitleBoxOpacity,
            onValueChange = { v -> onUpdateConfig { it.copy(subtitleBoxOpacity = v) } },
            valueRange = 0f..1f
        )
    }

    Text("${JiroStrings.pick(lang, "စာတန်းအရွယ်", "Subtitle Size")}: ${cfg.subtitleFontSizeSp.roundToInt()} sp")
    Slider(
        value = cfg.subtitleFontSizeSp.coerceIn(14f, 30f),
        onValueChange = { v -> onUpdateConfig { it.copy(subtitleFontSizeSp = v) } },
        valueRange = 14f..30f
    )

    Text("${JiroStrings.pick(lang, "စာတန်းအမြင့်နေရာ", "Vertical Position")}: ${(cfg.subtitlePosY * 100).roundToInt()}%")
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        listOf(
            0.86f to JiroStrings.pick(lang, "အောက်ဘက်", "Bottom"),
            0.76f to JiroStrings.pick(lang, "အောက်အပေါ်နည်းနည်း", "Lower Third"),
            0.50f to JiroStrings.pick(lang, "အလယ်", "Center"),
            0.16f to JiroStrings.pick(lang, "အပေါ်ဘက်", "Top")
        ).forEach { (pos, label) ->
            FilterChip(
                selected = kotlin.math.abs(cfg.subtitlePosY - pos) < 0.03f,
                onClick = { onUpdateConfig { it.copy(subtitlePosY = pos) } },
                label = { Text(label) }
            )
        }
    }
    Slider(
        value = cfg.subtitlePosY.coerceIn(0.14f, 0.90f),
        onValueChange = { v -> onUpdateConfig { it.copy(subtitlePosY = v) } },
        valueRange = 0.14f..0.90f
    )
}

@Composable
private fun SubtitleColorSwatchRow(
    swatches: List<Pair<Long, String>>,
    selectedHex: Long,
    onSelect: (Long) -> Unit
) {
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        swatches.forEach { (hex, label) ->
            val isSelected = selectedHex == hex
            val isNone = hex == 0x00000000L
            val swatchColor = if (isNone) MaterialTheme.colorScheme.surfaceVariant else Color(hex.toInt())
            val iconTint = if (isNone) {
                MaterialTheme.colorScheme.onSurfaceVariant
            } else if (swatchColor.luminance() > 0.45f) {
                Color(0xFF0A1020)
            } else {
                Color.White
            }
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .semantics { contentDescription = label }
                    .clickable(role = Role.RadioButton) { onSelect(hex) },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(CircleShape)
                        .border(
                            width = if (isSelected) 2.5.dp else 1.25.dp,
                            color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                            shape = CircleShape
                        )
                        .padding(3.dp)
                        .clip(CircleShape)
                        .background(swatchColor),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        isNone -> Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(15.dp)
                        )
                        isSelected -> Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = null,
                            tint = iconTint,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun FairUseExportPanel(
    lang: String,
    mode: WorkflowMode,
    cfg: RenderConfigEntity,
    onUpdateConfig: ((RenderConfigEntity) -> RenderConfigEntity) -> Unit
) {
    if (mode != WorkflowMode.DUBBING) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(JiroStrings.pick(lang, "Fair Use (1.5s pieces · N%)", "Fair Use (1.5s pieces · N%)"), fontWeight = FontWeight.SemiBold)
            Switch(checked = cfg.fairUseEnabled, onCheckedChange = { onUpdateConfig { c -> c.copy(fairUseEnabled = it) } })
        }

        if (cfg.fairUseEnabled) {
            Text("${JiroStrings.pick(lang, "Fair Use Keep % (ပုံမှန် 55%)", "Keep Source % (Default 55%)")}: ${cfg.fairUseKeepPercent}%")
            Slider(
                value = cfg.fairUseKeepPercent.toFloat(),
                onValueChange = { v -> onUpdateConfig { it.copy(fairUseKeepPercent = v.roundToInt()) } },
                valueRange = 25f..100f
            )
            if (cfg.fairUseKeepPercent > 65) {
                Text(
                    text = JiroStrings.pick(
                        lang,
                        "သတိ: 65% ထက်များရင် ရုပ်ရပ်ထားတာ များနိုင်ပါသည်။",
                        "Warning: Above 65% may increase frozen frames."
                    ),
                    color = MaterialTheme.colorScheme.secondary,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(JiroStrings.pick(lang, "Auto Freeze (Default OFF)", "Auto Freeze (Default OFF)"))
                Text(
                    JiroStrings.pick(
                        lang,
                        "ပိတ်ထားရင် exact slow-mo; ဖွင့်ရင် 1.35x slow + freezedetect ငြိမ်နေရာ zoom",
                        "OFF = exact slow-mo; ON = 1.35x cap + freezedetect still-spot zoom"
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = cfg.autoFreezeEnabled, onCheckedChange = { onUpdateConfig { c -> c.copy(autoFreezeEnabled = it) } })
        }
    } else {
        Text(
            JiroStrings.pick(
                lang,
                "Dubbing mode မှာ မူရင်းဗီဒီယို timeline ကို 1:1 ထိန်းထားပြီး အသံကို duration-fit (<=1.25x) ညှိပေးပါမည်။",
                "Dubbing keeps source video locked 1:1 with bounded <=1.25x dialogue duration-fit."
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    Spacer(Modifier.height(4.dp))
    val activeFilter = AntiHashFilterMode.fromId(cfg.antiHashFilterId)
    Text(
        JiroStrings.pick(lang, "မူရင်း Pixel Hash ဖျက် Filter (Anti-Hash)", "Pixel Hash Break Filter (Anti-Hash)"),
        fontWeight = FontWeight.SemiBold
    )
    Text(
        JiroStrings.pick(
            lang,
            "အနည်းငယ် scale (1.5%), tonal curve နဲ့ micro grain ထည့်ပြီး မူရင်း pixel fingerprint မတူအောင် ပြောင်းပေးပါသည်။",
            "Applies subtle micro-overscan scale, tone curve, and LSB grain so exported frames break source pixel hashes without degrading quality."
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Row(
        modifier = Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        AntiHashFilterMode.entries.forEach { f ->
            FilterChip(
                selected = activeFilter == f,
                onClick = { onUpdateConfig { it.copy(antiHashFilterId = f.id) } },
                label = { Text(JiroStrings.pick(lang, f.labelMm, f.labelEn)) }
            )
        }
    }

    Spacer(Modifier.height(4.dp))
    Text(JiroStrings.pick(lang, "Export Resolution (24 fps)", "Export Resolution (24 fps)"), fontWeight = FontWeight.SemiBold)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ExportResolution.entries.forEach { res ->
            FilterChip(
                selected = cfg.exportResolutionId == res.id,
                onClick = { onUpdateConfig { it.copy(exportResolutionId = res.id) } },
                label = { Text(res.label) }
            )
        }
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(JiroStrings.pick(lang, "အသံ -18 LUFS ညှိမည် (Loudnorm)", "Normalize Audio (-18 LUFS)"))
        Switch(
            checked = cfg.normalizeMinus18Lufs,
            onCheckedChange = { onUpdateConfig { c -> c.copy(normalizeMinus18Lufs = it) } }
        )
    }
}
