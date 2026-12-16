package com.jirocap.app.data.local

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import java.util.UUID

enum class WorkflowMode(val id: String, val labelMm: String, val labelEn: String) {
    RECAP_TRANSLATE("recap_translate", "Recap ဘာသာပြန်", "Recap Translate"),
    DUBBING("dubbing", "Dubbing စတူဒီယို", "Dubbing Studio"),
    ORIGINAL_RECAP("original_recap", "Original Recap", "Original Recap");

    companion object {
        fun fromId(raw: String?): WorkflowMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: RECAP_TRANSLATE
    }
}

enum class TtsEngineType(val id: String, val label: String) {
    EDGE_TTS("edge_tts", "Edge TTS (Free Neural)"),
    NARA_OFFLINE("nara_offline", "Nara Offline (ONNX)"),
    GEMINI_TTS("gemini_tts", "Gemini TTS"),
    VOXCPM2("voxcpm2", "VoxCPM2 Voice Clone");

    companion object {
        fun fromId(raw: String?): TtsEngineType =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: EDGE_TTS
    }
}

enum class SynthesisFlowMode(val id: String, val labelMm: String, val labelEn: String) {
    CLASSIC("classic", "Classic (တစ်ကြောင်းချင်း)", "Classic (Line-by-Line)"),
    FLOW("flow", "Flow (တစ်ဆက်တည်း · All TTS)", "Flow (Continuous · All TTS)");

    companion object {
        fun fromId(raw: String?): SynthesisFlowMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: CLASSIC
    }
}

enum class DelogoMode(val id: String, val labelMm: String, val labelEn: String, val shaderCode: Int) {
    DELOGO("delogo", "Delogo (Pixel ညှိဖျောက်)", "Delogo (Edge Interpolate)", 0),
    GAUSSIAN_BLUR("gaussian_blur", "Real Blur (GPU Blur)", "Gaussian Blur", 1),
    MOSAIC("mosaic", "Mosaic (Pixelate)", "Mosaic Pixelate", 2),
    DARK_BAR("dark_bar", "အမည်းဘောင် (Dark Bar)", "Dark Cover Bar", 3);

    companion object {
        fun fromId(raw: String?): DelogoMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: DELOGO
    }
}

enum class AspectRatioMode(val id: String, val label: String, val ratioWidth: Int, val ratioHeight: Int) {
    ORIGINAL("original", "Original", 0, 0),
    LANDSCAPE_16_9("16_9", "16:9", 16, 9),
    PORTRAIT_9_16("9_16", "9:16", 9, 16),
    SQUARE_1_1("1_1", "1:1", 1, 1),
    PORTRAIT_4_5("4_5", "4:5", 4, 5);

    companion object {
        fun fromId(raw: String?): AspectRatioMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: ORIGINAL
    }
}

enum class ScaleFitMode(val id: String, val labelMm: String, val labelEn: String) {
    FILL_CROP("fill_crop", "Fill (ဖြတ်ညှိ)", "Fill / Crop"),
    FIT_BLUR("fit_blur", "Fit (Blur နောက်ခံ)", "Fit + Blur Backdrop"),
    FIT_SOLID("fit_solid", "Fit (အရောင်နောက်ခံ)", "Fit + Solid Color");

    companion object {
        fun fromId(raw: String?): ScaleFitMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: FILL_CROP
    }
}

enum class FrameStyleMode(val id: String, val label: String, val accentHex: Long) {
    NONE("none", "No Border", 0xFF64748BL),
    SOLID_BORDER("solid_border", "Solid Frame", 0xFF38BDF8L),
    ROUNDED_BORDER("rounded_border", "Rounded Frame", 0xFF2563EBL),
    JIROCAP_ELECTRIC("jirocap_electric", "JiroCap Electric Blue", 0xFF38BDF8L),
    GLASS_LIVING("glass_living", "Living Glass", 0xFFE2E8F0L),
    GLASS_FROSTED("glass_frosted", "Frosted Glass", 0xFF93C5FDL),
    GLASS_DARK("glass_dark", "Obsidian Glass", 0xFF94A3B8L),
    CINEMA_CLEAN("cinema_clean", "Cinema Letterbox", 0xFFE2D5B5L),
    GOLD_STRIPE("gold_stripe", "Gold Accent", 0xFFF59E0BL),
    CRIMSON_THRILLER("crimson_thriller", "Crimson Thriller", 0xFFEF4444L),
    EMERALD_STUDIO("emerald_studio", "Emerald Studio", 0xFF10B981L);

    val isGlassShader: Boolean
        get() = this == GLASS_LIVING || this == GLASS_FROSTED || this == GLASS_DARK

    companion object {
        fun fromId(raw: String?): FrameStyleMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: NONE
    }
}

enum class TellingStyleMode(val id: String, val labelMm: String, val labelEn: String, val promptGuidance: String) {
    NATURAL(
        "natural",
        "ပုံမှန် / သဘာဝ",
        "Natural Storyteller",
        "Natural spoken Burmese movie-recap storyteller tone: fluent, vivid, easy to follow by ear."
    ),
    LIGHT_FRIENDLY(
        "light_friendly",
        "သူငယ်ချင်းပြောသလို",
        "Light & Friendly",
        "Light and friendly, like telling a friend the story: short simple sentences, everyday words."
    ),
    GRIPPING_TENSE(
        "gripping_tense",
        "ရင်ခုန်စရာ",
        "Gripping & Tense",
        "Gripping and tense: short punchy sentences in fights and danger, build the suspense, let a reveal land."
    ),
    A_LITTLE_PLAYFUL(
        "playful",
        "နည်းနည်းရယ်စရာ",
        "A Little Playful",
        "A little playful: the narrator's tone may smile at the funny moments (a dry remark now and then), never mocking and never adding jokes the story does not have."
    ),
    CALM_CLEAR(
        "calm_clear",
        "အေးဆေးရှင်းလင်း",
        "Calm & Clear",
        "Calm and clear, like a steady explainer: an even pace, plain words, no hype."
    );

    companion object {
        fun fromId(raw: String?): TellingStyleMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: NATURAL
    }
}

enum class RecapBudgetMode(val id: String, val labelMm: String, val labelEn: String, val minImportanceScore: Int) {
    CONDENSED("condensed", "အတိုချုပ် (Condensed ~50%)", "Condensed Story (~50%)", 4),
    TO_THE_POINT("to_the_point", "တိုတိုထိထိ (To The Point)", "To The Point", 3),
    MEDIUM_DETAIL("medium_detail", "အလယ်အလတ် (Medium Detail)", "Medium Detail (1.4x)", 2),
    FULL_SMART_SYNC("full_smart_sync", "အပြည့်အစုံ (Full Story)", "Full Story (Smart Sync)", 1);

    companion object {
        fun fromId(raw: String?): RecapBudgetMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: TO_THE_POINT
    }
}

enum class NarratorPov(val id: String, val labelMm: String, val labelEn: String) {
    THIRD_PERSON("third_person", "တတိယလူ ဇာတ်ကြောင်းပြောသူ", "Third Person Storyteller"),
    FIRST_PERSON("first_person", "ကိုယ်တိုင်ကြုံခဲ့သူ (ကျွန်တော်/ကျွန်မ)", "First Person (Lived It)");

    companion object {
        fun fromId(raw: String?): NarratorPov =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: THIRD_PERSON
    }
}

enum class ExportResolution(val id: String, val label: String, val longEdgePx: Int) {
    HD_720P("720p", "720p HD (1280p)", 1280),
    FHD_1080P("1080p", "1080p Full HD (1920p)", 1920);

    companion object {
        fun fromId(raw: String?): ExportResolution =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: HD_720P
    }
}

enum class LlmProviderType(val id: String, val label: String) {
    GEMINI("gemini", "Google Gemini"),
    DEEPSEEK("deepseek", "DeepSeek"),
    OPENROUTER("openrouter", "OpenRouter"),
    GROQ("groq", "Groq");

    companion object {
        fun fromId(raw: String?): LlmProviderType =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: GEMINI
    }
}

enum class DubAudioMixMode(val id: String, val labelMm: String, val labelEn: String) {
    MUTE_ORIGINAL("mute", "မူရင်းအသံ ပိတ်မည်", "Mute Original"),
    VOCAL_ATTENUATE_DUCK("vocal_duck", "Vocal ဖြုတ် + BGM ထားမည်", "Vocal Cancel + Auto-Duck"),
    LOW_ORIGINAL_DUCK("low_duck", "မူရင်းအသံ တိုးထားမည်", "Auto-Duck Original");

    companion object {
        fun fromId(raw: String?): DubAudioMixMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: VOCAL_ATTENUATE_DUCK
    }
}

enum class AntiHashFilterMode(
    val id: String,
    val labelMm: String,
    val labelEn: String,
    val microScale: Float,
    val contrast: Float,
    val saturation: Float,
    val brightness: Float,
    val grain: Float,
    val redShift: Float,
    val greenShift: Float,
    val blueShift: Float,
    val curveMix: Float
) {
    OFF(
        id = "off",
        labelMm = "ပိတ် (Original)",
        labelEn = "Off (Original)",
        microScale = 1.0f,
        contrast = 1.0f,
        saturation = 1.0f,
        brightness = 0.0f,
        grain = 0.0f,
        redShift = 0.0f,
        greenShift = 0.0f,
        blueShift = 0.0f,
        curveMix = 0.0f
    ),
    SUBTLE(
        id = "subtle",
        labelMm = "နည်းနည်း (Pixel Hash ဖျက်)",
        labelEn = "Subtle (Hash Break)",
        microScale = 1.015f,
        contrast = 1.035f,
        saturation = 1.05f,
        brightness = 0.008f,
        grain = 0.0045f,
        redShift = 0.006f,
        greenShift = 0.001f,
        blueShift = -0.005f,
        curveMix = 0.14f
    ),
    CRISP_VIVID(
        id = "vivid",
        labelMm = "ကြည်တောက် (Vivid + Hash)",
        labelEn = "Crisp Vivid (+ Hash)",
        microScale = 1.024f,
        contrast = 1.07f,
        saturation = 1.11f,
        brightness = 0.012f,
        grain = 0.0065f,
        redShift = 0.004f,
        greenShift = 0.006f,
        blueShift = 0.002f,
        curveMix = 0.22f
    ),
    WARM_CINEMA(
        id = "warm",
        labelMm = "နွေးနွေးလေး (Warm + Hash)",
        labelEn = "Warm Film (+ Hash)",
        microScale = 1.022f,
        contrast = 1.055f,
        saturation = 1.08f,
        brightness = 0.006f,
        grain = 0.006f,
        redShift = 0.018f,
        greenShift = 0.005f,
        blueShift = -0.015f,
        curveMix = 0.20f
    );

    companion object {
        fun fromId(raw: String?): AntiHashFilterMode =
            entries.firstOrNull { it.id.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?: SUBTLE
    }
}

enum class SegmentStatus {
    PENDING,
    TRANSCRIBED,
    TRANSLATED,
    TTS_READY,
    ERROR
}

data class DelogoBox(
    val id: String = UUID.randomUUID().toString().take(8),
    val x: Float = 0.05f,
    val y: Float = 0.80f,
    val w: Float = 0.90f,
    val h: Float = 0.14f,
    val mode: DelogoMode = DelogoMode.DELOGO,
    val strength: Float = 0.70f,
    val feather: Float = 0.12f
) {
    fun clamped(): DelogoBox {
        val cw = w.coerceIn(0.03f, 1.0f)
        val ch = h.coerceIn(0.015f, 1.0f)
        val cx = x.coerceIn(0f, (1f - cw).coerceAtLeast(0f))
        val cy = y.coerceIn(0f, (1f - ch).coerceAtLeast(0f))
        return copy(
            x = cx,
            y = cy,
            w = cw,
            h = ch,
            strength = strength.coerceIn(0.1f, 1.0f),
            feather = feather.coerceIn(0.0f, 0.35f)
        )
    }
}

data class CropConfig(
    val aspectRatio: AspectRatioMode = AspectRatioMode.ORIGINAL,
    val scaleMode: ScaleFitMode = ScaleFitMode.FILL_CROP,
    val bgColorHex: Long = 0xFF0A1020L,
    val zoom: Float = 1.0f,
    val panX: Float = 0.0f,
    val panY: Float = 0.0f,
    val cropLeft: Float = 0.0f,
    val cropTop: Float = 0.0f,
    val cropRight: Float = 1.0f,
    val cropBottom: Float = 1.0f,
    val mirrorVideoOnly: Boolean = false
)

data class TitleOverlayConfig(
    val enabled: Boolean = false,
    val text: String = "",
    val episodeTagTemplate: String = "အပိုင်း {mm}",
    val episodeNumber: Int = 1,
    val totalEpisodes: Int = 1,
    val showEpisodeTag: Boolean = false,
    val fontName: String = "Padauk-Bold.ttf",
    val customFontPath: String? = null,
    val fontSizeSp: Float = 16f,
    val textColorHex: Long = 0xFFF3FF53L,
    val strokeColorHex: Long = 0xFF000000L,
    val bgColorHex: Long = 0xFF0F172AL,
    val bgOpacity: Float = 0.72f,
    val posX: Float = 0.5f,
    val posY: Float = 0.09f,
    val maxWidthFraction: Float = 0.72f,
    val textAlign: String = "center", // left | center | right
    val autoFit: Boolean = true
) {
    fun formatEpisodeTag(): String {
        val mm = toMyanmarDigits(episodeNumber)
        return episodeTagTemplate
            .replace("{mm}", mm)
            .replace("{n}", episodeNumber.toString())
            .replace("{total}", totalEpisodes.toString())
    }

    fun sanitized(): TitleOverlayConfig = copy(
        fontSizeSp = (if (fontSizeSp.isFinite() && fontSizeSp > 1f) fontSizeSp else 16f).coerceIn(10f, 40f),
        bgOpacity = (if (bgOpacity.isFinite()) bgOpacity else 0.72f).coerceIn(0f, 1f),
        posX = (if (posX.isFinite()) posX else 0.5f).coerceIn(0.04f, 0.96f),
        posY = (if (posY.isFinite()) posY else 0.09f).coerceIn(0.04f, 0.96f),
        maxWidthFraction = (if (maxWidthFraction.isFinite() && maxWidthFraction > 0.1f) maxWidthFraction else 0.72f).coerceIn(0.35f, 0.92f),
        textAlign = when (textAlign as String?) {
            "left", "center", "right" -> textAlign
            else -> "center"
        }
    )

    companion object {
        private val MYANMAR_DIGITS = charArrayOf('၀', '၁', '၂', '၃', '၄', '၅', '၆', '၇', '၈', '၉')
        fun toMyanmarDigits(number: Int): String =
            number.toString().map { ch ->
                if (ch in '0'..'9') MYANMAR_DIGITS[ch - '0'] else ch
            }.joinToString("")
    }
}

data class LogoOverlayConfig(
    val enabled: Boolean = false,
    val imagePath: String? = null,
    val sizeFraction: Float = 0.14f,
    val opacity: Float = 0.94f,
    val posX: Float = 0.87f,
    val posY: Float = 0.09f
) {
    fun clamped(): LogoOverlayConfig = copy(
        sizeFraction = (if (sizeFraction.isFinite() && sizeFraction > 0.001f) sizeFraction else 0.14f).coerceIn(0.06f, 0.34f),
        opacity = (if (opacity.isFinite() && opacity > 0.001f) opacity else 0.94f).coerceIn(0.15f, 1.0f),
        posX = (if (posX.isFinite()) posX else 0.87f).coerceIn(0.04f, 0.96f),
        posY = (if (posY.isFinite()) posY else 0.09f).coerceIn(0.04f, 0.96f)
    )
}

data class FairUseConfig(
    val enabled: Boolean = false,
    val pieceDurationMs: Long = 1500L,
    val keepPercent: Int = 55,
    val autoFreezeEnabled: Boolean = false,
    val freezeMaxSlowMo: Float = 1.35f,
    val localRecapMaxSpeed: Float = 1.25f
) {
    val shouldWarnHighKeepPercent: Boolean
        get() = keepPercent > 65
}

data class CastCharacter(
    val castId: String,
    val name: String = "",
    val nameMy: String = "",
    val otherNames: List<String> = emptyList(),
    val gender: String = "unknown",
    val look: String = "",
    val role: String = ""
)

data class ContinuityState(
    val recap: String = "",
    val endState: String = "",
    val newFacts: List<String> = emptyList(),
    val openThreads: List<String> = emptyList()
)

data class ScriptWritingConfig(
    val tellingStyle: TellingStyleMode = TellingStyleMode.NATURAL,
    val budgetMode: RecapBudgetMode = RecapBudgetMode.TO_THE_POINT,
    val pov: NarratorPov = NarratorPov.THIRD_PERSON,
    val customStyleNote: String = "",
    val referenceSample: String = "",
    val runContextMemory: Boolean = true,
    val runTranslationAuditor: Boolean = true,
    val dubOutputLanguage: String = "Burmese"
)

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val title: String,
    val workflowMode: String = WorkflowMode.RECAP_TRANSLATE.id,
    val sourceVideoPath: String,
    val sourceDurationMs: Long = 0L,
    val sourceWidth: Int = 1280,
    val sourceHeight: Int = 720,
    val currentStep: Int = 0,
    val tellingStyleId: String = TellingStyleMode.NATURAL.id,
    val budgetModeId: String = RecapBudgetMode.TO_THE_POINT.id,
    val narratorPovId: String = NarratorPov.THIRD_PERSON.id,
    val customStyleNote: String = "",
    val referenceSample: String = "",
    val dubOutputLanguage: String = "Burmese",
    val dubSplitVoices: Boolean = true,
    val dubUnsureVoiceId: String = "my-MM-NilarNeural",
    val dubMaleVoiceId: String = "",
    val dubFemaleVoiceId: String = "",
    val castRegistryJson: String = "[]",
    val continuityLedgerJson: String = "[]",
    val contextMemoryJson: String = "{}",
    val stage1CacheHash: String = "",
    val customAudioPath: String? = null,
    val bgmAudioPath: String? = null,
    val outputVideoPath: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun mode(): WorkflowMode = WorkflowMode.fromId(workflowMode)

    fun toScriptWritingConfig(): ScriptWritingConfig = ScriptWritingConfig(
        tellingStyle = TellingStyleMode.fromId(tellingStyleId),
        budgetMode = RecapBudgetMode.fromId(budgetModeId),
        pov = NarratorPov.fromId(narratorPovId),
        customStyleNote = customStyleNote,
        referenceSample = referenceSample,
        dubOutputLanguage = dubOutputLanguage
    )
}

@Entity(
    tableName = "segments",
    foreignKeys = [
        ForeignKey(
            entity = ProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["projectId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["projectId", "orderIndex"])]
)
data class SegmentEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val projectId: String,
    val orderIndex: Int,
    val beatId: String = "",
    val beatKind: String = "dialogue", // dialogue | visual | mixed
    val startMs: Long,
    val endMs: Long,
    val originalText: String = "",
    val dialogueMeaning: String = "",
    val visualAction: String = "",
    val actorsJson: String = "[]",
    val targetsJson: String = "[]",
    val speakerId: String = "",
    val speakerGender: String = "unknown",
    val importanceScore: Int = 3,
    val afterSkippedEvidence: String = "",
    val introduceCastIdsJson: String = "[]",
    val burmeseText: String = "",
    val assignedVoiceId: String = "",
    val ttsAudioPath: String? = null,
    val ttsDurationMs: Long = 0L,
    val status: String = SegmentStatus.PENDING.name,
    val isSkipped: Boolean = false
)

@Entity(
    tableName = "render_configs",
    foreignKeys = [
        ForeignKey(
            entity = ProjectEntity::class,
            parentColumns = ["id"],
            childColumns = ["projectId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class RenderConfigEntity(
    @PrimaryKey val projectId: String,
    val ttsEngineId: String = TtsEngineType.EDGE_TTS.id,
    val ttsVoiceId: String = "my-MM-NilarNeural",
    val synthesisFlowModeId: String = SynthesisFlowMode.CLASSIC.id,
    val ttsRatePercent: Int = 0,
    val ttsPitchHz: Int = 0,
    val dubMixModeId: String = DubAudioMixMode.VOCAL_ATTENUATE_DUCK.id,
    val originalAudioVolume: Float = 0.0f,
    val bgmVolume: Float = 0.22f,
    val normalizeMinus18Lufs: Boolean = true,
    val aspectRatioId: String = AspectRatioMode.ORIGINAL.id,
    val scaleFitModeId: String = ScaleFitMode.FILL_CROP.id,
    val canvasBgColorHex: Long = 0xFF0A1020L,
    val zoom: Float = 1.0f,
    val panX: Float = 0.0f,
    val panY: Float = 0.0f,
    val cropLeft: Float = 0.0f,
    val cropTop: Float = 0.0f,
    val cropRight: Float = 1.0f,
    val cropBottom: Float = 1.0f,
    val mirrorVideoOnly: Boolean = false,
    val frameStyleId: String = FrameStyleMode.NONE.id,
    val frameBorderThicknessPx: Int = 10,
    val frameBorderColorHex: Long = 0xFF38BDF8L,
    val frameCornerRadiusPx: Int = 22,
    val delogoBoxesJson: String = "[]",
    val titleConfigJson: String = "{}",
    val logoConfigJson: String = "{}",
    val subtitleEnabled: Boolean = true,
    val subtitleFontName: String = "Padauk-Bold.ttf",
    val subtitleCustomFontPath: String? = null,
    val subtitleFontSizeSp: Float = 20f,
    val subtitleTextColorHex: Long = 0xFFF3FF53L,
    val subtitleOutlineColorHex: Long = 0xFF000000L,
    val subtitleBoxEnabled: Boolean = false,
    val subtitleBoxColorHex: Long = 0xFF0A1020L,
    val subtitleBoxOpacity: Float = 0.65f,
    val subtitlePosY: Float = 0.86f,
    val antiHashFilterId: String = AntiHashFilterMode.SUBTLE.id,
    val fairUseEnabled: Boolean = false,
    val fairUsePieceMs: Long = 1500L,
    val fairUseKeepPercent: Int = 55,
    val autoFreezeEnabled: Boolean = false,
    val exportResolutionId: String = ExportResolution.HD_720P.id,
    val exportFps: Int = 24
) {
    fun toCropConfig(): CropConfig = CropConfig(
        aspectRatio = AspectRatioMode.fromId(aspectRatioId),
        scaleMode = ScaleFitMode.fromId(scaleFitModeId),
        bgColorHex = canvasBgColorHex,
        zoom = zoom,
        panX = panX,
        panY = panY,
        cropLeft = cropLeft,
        cropTop = cropTop,
        cropRight = cropRight,
        cropBottom = cropBottom,
        mirrorVideoOnly = mirrorVideoOnly
    )

    fun toFairUseConfig(): FairUseConfig = FairUseConfig(
        enabled = fairUseEnabled,
        pieceDurationMs = fairUsePieceMs,
        keepPercent = fairUseKeepPercent,
        autoFreezeEnabled = autoFreezeEnabled
    )

    fun toDelogoBoxes(): List<DelogoBox> = decodeDelogoBoxes(delogoBoxesJson)

    fun toTitleConfig(): TitleOverlayConfig = decodeTitleConfig(titleConfigJson)

    fun toLogoConfig(): LogoOverlayConfig = decodeLogoConfig(logoConfigJson)

    companion object {
        private val gson = Gson()
        private val boxListType = object : TypeToken<List<DelogoBox>>() {}.type

        fun encodeDelogoBoxes(boxes: List<DelogoBox>): String =
            gson.toJson(boxes.take(4).map { it.clamped() })

        fun decodeDelogoBoxes(raw: String?): List<DelogoBox> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val parsed: List<DelogoBox> = gson.fromJson(raw, boxListType) ?: emptyList()
                parsed.take(4).map { it.clamped() }
            }.getOrDefault(emptyList())
        }

        fun encodeTitleConfig(config: TitleOverlayConfig): String = gson.toJson(config.sanitized())

        fun decodeTitleConfig(raw: String?): TitleOverlayConfig {
            if (raw.isNullOrBlank() || raw == "{}") return TitleOverlayConfig()
            return runCatching { (gson.fromJson(raw, TitleOverlayConfig::class.java) ?: TitleOverlayConfig()).sanitized() }
                .getOrDefault(TitleOverlayConfig())
        }

        fun encodeLogoConfig(config: LogoOverlayConfig): String = gson.toJson(config.clamped())

        fun decodeLogoConfig(raw: String?): LogoOverlayConfig {
            if (raw.isNullOrBlank() || raw == "{}") return LogoOverlayConfig()
            return runCatching { (gson.fromJson(raw, LogoOverlayConfig::class.java) ?: LogoOverlayConfig()).clamped() }
                .getOrDefault(LogoOverlayConfig())
        }
    }
}

@Entity(tableName = "voice_profiles")
data class VoiceProfileEntity(
    @PrimaryKey val id: String,
    val engineId: String,
    val displayName: String,
    val gender: String = "female", // male | female | neutral
    val voiceCode: String,
    val referenceAudioPath: String? = null,
    val referenceTranscript: String? = null,
    val isDownloaded: Boolean = true
)
