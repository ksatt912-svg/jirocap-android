package com.jirocap.app.engine.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import com.jirocap.app.data.local.TtsEngineType
import com.jirocap.app.data.local.VoiceProfileEntity
import com.jirocap.app.data.settings.AppSettings
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class VoicePreviewPhase {
    IDLE,
    LOADING,
    PLAYING
}

data class VoicePreviewUiState(
    val activeKey: String? = null,
    val phase: VoicePreviewPhase = VoicePreviewPhase.IDLE,
    val message: String? = null
)

/**
 * Live TTS & Voice Clone preview player for VoicesScreen and StudioScreen Step 4.
 * Supports Edge TTS (all 12 voices, with Gemini/Nara fallback on 403 or socket reset),
 * Nara Offline (4 voices, releasing ONNX sessions cleanly), Gemini TTS (4 voices),
 * and VoxCPM2 (Reference clip playback + live Server Clone sample).
 */
class VoicePreviewManager(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private val appContext = context.applicationContext
    private val previewDir: File
        get() = File(appContext.cacheDir, "voice_previews").apply { mkdirs() }

    private val _state = MutableStateFlow(VoicePreviewUiState())
    val state: StateFlow<VoicePreviewUiState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private var mediaPlayer: MediaPlayer? = null

    fun stop() {
        activeJob?.cancel()
        activeJob = null
        releasePlayer()
        _state.value = VoicePreviewUiState()
    }

    fun playReferenceClip(profile: VoiceProfileEntity) {
        val key = refKey(profile.id)
        if (_state.value.activeKey == key && _state.value.phase != VoicePreviewPhase.IDLE) {
            stop()
            return
        }
        stop()
        val refFile = profile.referenceAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 100L }
        if (refFile == null) {
            _state.value = VoicePreviewUiState(
                activeKey = null,
                phase = VoicePreviewPhase.IDLE,
                message = "Reference အသံဖိုင် မထည့်ရသေးပါ။ Ref အသံထည့် ခလုတ်နဲ့ အရင်ရွေးပါ။"
            )
            return
        }
        startPlayback(key, refFile, "Playing Reference: ${profile.displayName}")
    }

    fun previewVoice(
        profile: VoiceProfileEntity,
        settings: AppSettings,
        ratePercent: Int = 0,
        pitchHz: Int = 0
    ) {
        val key = sampleKey(profile.id)
        if (_state.value.activeKey == key && _state.value.phase != VoicePreviewPhase.IDLE) {
            stop()
            return
        }
        stop()

        val engine = TtsEngineType.fromId(profile.engineId)
        activeJob = scope.launch {
            _state.value = VoicePreviewUiState(
                activeKey = key,
                phase = VoicePreviewPhase.LOADING,
                message = "Generating preview (${profile.displayName})..."
            )
            try {
                val outFile = withContext(Dispatchers.IO) {
                    synthesizePreviewAudio(profile, engine, settings, ratePercent, pitchHz)
                }
                startPlayback(key, outFile, "Playing: ${profile.displayName}")
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                DiagnosticsLogger.warn("VoicePreview", "Preview failed for ${profile.displayName}: ${t.message}")
                _state.value = VoicePreviewUiState(
                    activeKey = null,
                    phase = VoicePreviewPhase.IDLE,
                    message = t.message ?: "Preview failed"
                )
            }
        }
    }

    private suspend fun synthesizePreviewAudio(
        profile: VoiceProfileEntity,
        engine: TtsEngineType,
        settings: AppSettings,
        ratePercent: Int,
        pitchHz: Int
    ): File {
        val sampleText = SAMPLE_BURMESE_TEXT
        return when (engine) {
            TtsEngineType.EDGE_TTS -> {
                val hash = "${profile.voiceCode}|$ratePercent|$pitchHz".hashCode().toUInt().toString(16)
                val mp3 = File(previewDir, "edge_$hash.mp3")
                if (mp3.exists() && mp3.length() > 1200L) return mp3
                try {
                    EdgeTtsClient.synthesizeToMp3(
                        text = sampleText,
                        voiceName = profile.voiceCode,
                        ratePercent = ratePercent,
                        pitchHz = pitchHz,
                        enableWordBoundary = false,
                        outputFile = mp3
                    )
                    mp3
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    if (!settings.allowTtsEngineFallback || !TtsOrchestrator.shouldFallbackFromEdge(err)) throw err
                    if (settings.geminiKeyList().isNotEmpty()) {
                        try {
                            val wav = File(previewDir, "edge_fallback_${profile.voiceCode.hashCode().toUInt().toString(16)}.wav")
                            return GeminiTtsClient.synthesizeToWav(
                                text = sampleText,
                                voiceName = TtsOrchestrator.fallbackGeminiVoiceFor(profile.voiceCode, profile.gender),
                                settings = settings,
                                outputWav = wav
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (gemErr: Throwable) {
                            DiagnosticsLogger.warn("VoicePreview", "Gemini fallback preview failed: ${gemErr.message}")
                        }
                    }

                    val naraClient = NaraTtsClient(appContext)
                    try {
                        val installed = naraClient.installedVoiceKeys()
                        if (installed.isNotEmpty()) {
                            val naraKey = TtsOrchestrator.pickNaraFallbackVoice(installed, profile.voiceCode, profile.gender)
                            val speed = (1.0f + (ratePercent / 100f)).coerceIn(0.75f, 1.35f)
                            val wav = File(previewDir, "edge_nara_fallback_${naraKey}_$ratePercent.wav")
                            return naraClient.synthesizeToWav(
                                text = sampleText,
                                voiceKey = naraKey,
                                speed = speed,
                                outWavFile = wav
                            )
                        }
                    } finally {
                        runCatching { naraClient.release() }
                    }
                    throw err
                }
            }

            TtsEngineType.NARA_OFFLINE -> {
                val client = NaraTtsClient(appContext)
                try {
                    if (!client.isVoiceInstalled(profile.voiceCode)) {
                        error("Nara Offline (${profile.displayName}) ကို အရင် Download ဆွဲပေးပါ။")
                    }
                    val speed = (1.0f + (ratePercent / 100f)).coerceIn(0.75f, 1.35f)
                    val hash = "${profile.voiceCode}|$ratePercent".hashCode().toUInt().toString(16)
                    val wav = File(previewDir, "nara_$hash.wav")
                    if (wav.exists() && wav.length() > 2000L) return wav
                    client.synthesizeToWav(
                        text = sampleText,
                        voiceKey = profile.voiceCode,
                        speed = speed,
                        outWavFile = wav
                    )
                } finally {
                    runCatching { client.release() }
                }
            }

            TtsEngineType.GEMINI_TTS -> {
                if (settings.geminiKeyList().isEmpty()) {
                    error("Gemini TTS စမ်းဖို့ Settings ထဲမှာ Gemini API Key အရင်ထည့်ပါ။")
                }
                val hash = "${profile.voiceCode}|${settings.geminiTtsModel}".hashCode().toUInt().toString(16)
                val wav = File(previewDir, "gemini_$hash.wav")
                if (wav.exists() && wav.length() > 2000L) return wav
                GeminiTtsClient.synthesizeToWav(
                    text = sampleText,
                    voiceName = profile.voiceCode,
                    settings = settings,
                    outputWav = wav
                )
            }

            TtsEngineType.VOXCPM2 -> {
                val refFile = profile.referenceAudioPath?.let(::File)?.takeIf { it.exists() && it.length() > 100L }
                    ?: error("VoxCPM2 အတွက် Reference အသံဖိုင် အရင်ရွေးထည့်ပါ။")
                val serverUrl = settings.voxCpmEndpointUrl.trim()
                if (serverUrl.isBlank()) {
                    error("VoxCPM2 Clone စမ်းဖို့ Settings မှာ Server URL ထည့်ပါ (သို့မဟုတ် Ref Play ကို နှိပ်နားထောင်ပါ)။")
                }
                val wav = File(previewDir, "vox_clone_${profile.id}_${refFile.lastModified()}.wav")
                VoxCpmClient.synthesizeClone(
                    serverUrl = serverUrl,
                    text = sampleText,
                    referenceAudioFile = refFile,
                    styleInstruction = profile.referenceTranscript.orEmpty(),
                    gender = profile.gender.ifBlank { "female" },
                    quality = VoxCpmQuality.PREVIEW,
                    outFile = wav
                )
            }
        }
    }

    private fun startPlayback(key: String, audioFile: File, playingLabel: String) {
        releasePlayer()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                setDataSource(audioFile.absolutePath)
                setOnCompletionListener {
                    releasePlayer()
                    if (_state.value.activeKey == key) {
                        _state.value = VoicePreviewUiState()
                    }
                }
                setOnErrorListener { _, what, extra ->
                    releasePlayer()
                    _state.value = VoicePreviewUiState(
                        activeKey = null,
                        phase = VoicePreviewPhase.IDLE,
                        message = "Audio playback error ($what/$extra)"
                    )
                    true
                }
                prepare()
                start()
            }
            mediaPlayer = mp
            _state.value = VoicePreviewUiState(
                activeKey = key,
                phase = VoicePreviewPhase.PLAYING,
                message = playingLabel
            )
        } catch (t: Throwable) {
            releasePlayer()
            _state.value = VoicePreviewUiState(
                activeKey = null,
                phase = VoicePreviewPhase.IDLE,
                message = "Playback failed: ${t.message}"
            )
        }
    }

    private fun releasePlayer() {
        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
    }

    fun release() {
        stop()
    }

    companion object {
        const val SAMPLE_BURMESE_TEXT =
            "မင်္ဂလာပါ၊ JiroCap အသံစမ်းသပ်နားထောင်နေပါတယ်။ ဒီအသံကို ဇာတ်လမ်းပြောဖို့ သုံးလို့အဆင်ပြေပါတယ်။"

        fun sampleKey(profileId: String): String = "sample:$profileId"
        fun refKey(profileId: String): String = "ref:$profileId"
    }
}
