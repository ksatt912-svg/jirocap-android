package com.jirocap.app.engine.tts

import com.jirocap.app.engine.ai.HttpClientProvider

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tanh

data class NaraVoiceSpec(
    val voiceKey: String,
    val profileId: String,
    val displayName: String,
    val gender: String,
    val downloadUrl: String
)

/**
 * On-device Nara Mini Burmese Offline ONNX TTS client (ported from DubStudio 5000 APK).
 * Auto-detects existing local .nara packs / folders or downloads once (~173 MB), then runs 100% offline.
 */
class NaraTtsClient(private val context: Context) {
    private val appContext = context.applicationContext
    private val synthMutex = Mutex()
    private val downloadMutex = Mutex()

    private var loadedDir: String = ""
    private var ortEnv: OrtEnvironment? = null
    private var encoderSession: OrtSession? = null
    private var decoderSession: OrtSession? = null
    private var voiceJson: JSONObject? = null

    private val modelsRoot: File
        get() = File(appContext.filesDir, "nara_models").apply { mkdirs() }

    fun isVoiceInstalled(voiceKey: String): Boolean {
        val dir = File(modelsRoot, voiceKey)
        if (hasCompleteModelDir(dir)) return true
        for (base in LOCAL_SEARCH_DIRS) {
            runCatching {
                if (hasCompleteModelDir(File(base, voiceKey))) return true
                val matches = base.listFiles { f ->
                    f.isFile && f.name.startsWith(voiceKey) && f.name.endsWith(".nara") && f.length() > 1_000_000L
                }
                if (!matches.isNullOrEmpty()) return true
            }
        }
        return false
    }

    fun installedVoiceKeys(): Set<String> {
        val result = VOICE_CATALOG.keys.filter { isVoiceInstalled(it) }.toMutableSet()
        modelsRoot.listFiles()?.forEach { dir ->
            if (dir.isDirectory && !dir.name.startsWith(".") && hasCompleteModelDir(dir)) {
                result.add(dir.name)
            }
        }
        return result
    }

    suspend fun importCustomNaraArchive(archiveFile: File, voiceKey: String): File = withContext(Dispatchers.IO) {
        val cleanKey = voiceKey.lowercase().replace(Regex("[^a-z0-9_-]"), "_").ifBlank { "custom_nara" }
        val targetDir = File(modelsRoot, cleanKey)
        downloadMutex.withLock {
            modelsRoot.mkdirs()
            extractNaraArchive(archiveFile, targetDir)
            DiagnosticsLogger.success("NaraTTS", "Imported custom .nara pack: $cleanKey")
            targetDir
        }
    }

    suspend fun ensureModelDownloaded(
        voiceKey: String,
        onProgress: ((percent: Int, message: String) -> Unit)? = null
    ): File = withContext(Dispatchers.IO) {
        val targetDir = File(modelsRoot, voiceKey)
        if (hasCompleteModelDir(targetDir)) return@withContext targetDir
        val spec = VOICE_CATALOG[voiceKey]
            ?: error("Unknown Nara offline voice: $voiceKey (import .nara pack first)")

        downloadMutex.withLock {
            if (hasCompleteModelDir(targetDir)) return@withLock targetDir
            modelsRoot.mkdirs()

            // 1. Check pre-existing local model folders or .nara packs on device storage
            for (base in LOCAL_SEARCH_DIRS) {
                runCatching {
                    if (!base.exists()) return@runCatching
                    val candDir = File(base, voiceKey)
                    if (hasCompleteModelDir(candDir)) {
                        onProgress?.invoke(50, "Found local Nara model ($voiceKey), copying...")
                        val tmpDir = File(modelsRoot, ".${voiceKey}.copy_${System.currentTimeMillis()}")
                        tmpDir.deleteRecursively()
                        tmpDir.mkdirs()
                        for (fn in REQ_FILES) {
                            File(candDir, fn).copyTo(File(tmpDir, fn), overwrite = true)
                        }
                        targetDir.deleteRecursively()
                        if (!tmpDir.renameTo(targetDir)) {
                            tmpDir.copyRecursively(targetDir, overwrite = true)
                            tmpDir.deleteRecursively()
                        }
                        return@withLock targetDir
                    }
                    val zips = base.listFiles { f ->
                        f.isFile && f.name.startsWith(voiceKey) && f.name.endsWith(".nara") && f.length() > 1_000_000L
                    }?.sortedBy { it.name }.orEmpty()
                    if (zips.isNotEmpty()) {
                        onProgress?.invoke(60, "Extracting local ${zips.first().name}...")
                        extractNaraArchive(zips.first(), targetDir)
                        return@withLock targetDir
                    }
                }
            }

            // 2. Download once from Nara Mini CDN (~173 MB), then run 100% offline forever
            val tmpZip = File(modelsRoot, ".${voiceKey}.nara.part")
            onProgress?.invoke(1, "Downloading ${spec.displayName} (~173 MB)...")
            DiagnosticsLogger.log("NaraTTS", "Downloading Nara voice pack: $voiceKey")
            var lastErr: Throwable? = null
            for (attempt in 1..3) {
                tmpZip.delete()
                val client = if (attempt >= 3) {
                    HttpClientProvider.http11LongRunning
                } else {
                    HttpClientProvider.streamingDownload
                }
                try {
                    val req = Request.Builder()
                        .url(spec.downloadUrl)
                        .header("User-Agent", HttpClientProvider.BROWSER_USER_AGENT)
                        .get()
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            error("Nara download HTTP ${resp.code}")
                        }
                        val body = resp.body ?: error("Empty Nara download body")
                        val totalBytes = body.contentLength()
                        var downloaded = 0L
                        var lastPct = -1
                        body.byteStream().use { input ->
                            FileOutputStream(tmpZip).use { output ->
                                val buf = ByteArray(128 * 1024)
                                while (true) {
                                    val read = input.read(buf)
                                    if (read < 0) break
                                    output.write(buf, 0, read)
                                    downloaded += read
                                    if (totalBytes > 0) {
                                        val pct = ((downloaded * 90L) / totalBytes).toInt().coerceIn(1, 90)
                                        if (pct != lastPct) {
                                            lastPct = pct
                                            val mbDone = downloaded / (1024 * 1024)
                                            val mbTot = totalBytes / (1024 * 1024)
                                            onProgress?.invoke(pct, "Downloading $voiceKey ($mbDone / $mbTot MB)")
                                        }
                                    }
                                }
                            }
                        }
                    }
                    onProgress?.invoke(94, "Extracting $voiceKey ONNX model...")
                    extractNaraArchive(tmpZip, targetDir)
                    onProgress?.invoke(100, "$voiceKey offline model ready")
                    DiagnosticsLogger.log("NaraTTS", "Installed Nara voice pack: $voiceKey")
                    lastErr = null
                    break
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Throwable) {
                    lastErr = err
                    DiagnosticsLogger.warn(
                        "NaraTTS",
                        "Download attempt $attempt/3 failed for $voiceKey: ${err.message ?: err.javaClass.simpleName}"
                    )
                    HttpClientProvider.evictAllPools()
                    if (attempt < 3) {
                        onProgress?.invoke(1, "Retrying $voiceKey download (${attempt + 1}/3)...")
                        delay(2_000L * attempt)
                    }
                } finally {
                    tmpZip.delete()
                }
            }
            lastErr?.let { throw it }
            targetDir
        }
    }

    suspend fun synthesizeToWav(
        text: String,
        voiceKey: String,
        speed: Float = 1.05f,
        outWavFile: File,
        styleIndexOverride: Int? = null,
        styleBlend: Float = 0.5f,
        pauseGapMs: Int? = null,
        onDownloadProgress: ((percent: Int, message: String) -> Unit)? = null
    ): File = withContext(Dispatchers.IO) {
        val modelDir = ensureModelDownloaded(voiceKey, onDownloadProgress)
        val g2p = NaraG2p.getInstance(appContext)
        val pieces = g2p.splitIntoPieces(text)
        if (pieces.isEmpty()) {
            error("No speakable Burmese text for Nara Offline TTS")
        }

        synthMutex.withLock {
            ensureLoaded(modelDir)
            runInferenceToWav(
                pieces = pieces,
                speed = speed.coerceIn(0.65f, 1.65f),
                outWavFile = outWavFile,
                styleCap = 4,
                styleIndexOverride = styleIndexOverride,
                styleBlend = styleBlend.coerceIn(0f, 1f),
                pauseGapMs = pauseGapMs?.coerceIn(60, 350)
            )
        }
        outWavFile
    }

    private fun ensureLoaded(modelDir: File) {
        val dirPath = modelDir.absolutePath
        if (loadedDir == dirPath && encoderSession != null && decoderSession != null && voiceJson != null) {
            return
        }
        closeSessions()

        val jsonFile = File(modelDir, "voice.json")
        val encFile = File(modelDir, "encoder.onnx")
        val decFile = File(modelDir, "decoder.onnx")
        if (!jsonFile.isFile || !encFile.isFile || !decFile.isFile) {
            error("Nara model files missing in $dirPath")
        }

        val meta = JSONObject(jsonFile.readText(Charsets.UTF_8))
        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        val threads = min(4, Runtime.getRuntime().availableProcessors().coerceAtLeast(2))

        try {
            val encOpts = OrtSession.SessionOptions()
            try {
                encOpts.setIntraOpNumThreads(threads)
                encOpts.setInterOpNumThreads(1)
                encOpts.addConfigEntry("session.intra_op.allow_spinning", "0")
                runCatching {
                    encOpts.addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
                }
                encoderSession = env.createSession(encFile.absolutePath, encOpts)
            } finally {
                runCatching { encOpts.close() }
            }

            val decOpts = OrtSession.SessionOptions()
            try {
                decOpts.setIntraOpNumThreads(threads)
                decOpts.setInterOpNumThreads(1)
                decOpts.addConfigEntry("session.intra_op.allow_spinning", "0")
                decoderSession = env.createSession(decFile.absolutePath, decOpts)
            } finally {
                runCatching { decOpts.close() }
            }

            voiceJson = meta
            loadedDir = dirPath
        } catch (err: Throwable) {
            closeSessions()
            DiagnosticsLogger.error("NaraTTS", "Failed to initialize Nara ONNX session in $dirPath", err)
            throw err
        }
    }

    private fun runInferenceToWav(
        pieces: List<String>,
        speed: Float,
        outWavFile: File,
        styleCap: Int,
        styleIndexOverride: Int? = null,
        styleBlend: Float = 0.5f,
        pauseGapMs: Int? = null
    ) {
        val env = ortEnv ?: error("OrtEnvironment not initialized")
        val enc = encoderSession ?: error("Nara encoder session missing")
        val dec = decoderSession ?: error("Nara decoder session missing")
        val meta = voiceJson ?: error("Nara voice.json not loaded")

        val vocab = meta.getJSONObject("vocab")
        val centers = meta.getJSONArray("centers")
        val styles = meta.getJSONArray("styles")
        val sampleRate = meta.optInt("sample_rate", 24000).coerceAtLeast(8000)

        val pcmOut = ByteArrayOutputStream()
        val gapSec = (pauseGapMs ?: 160) / 1000f
        val gapSamples = (sampleRate * gapSec).roundToInt().coerceAtLeast(1)
        val gapBytes = ByteArray(gapSamples * 2)

        for (piece in pieces) {
            if (piece.isBlank()) continue
            val innerIndices = ArrayList<Long>(piece.length)
            val cps = piece.codePoints().toArray()
            for (cp in cps) {
                if (innerIndices.size >= 508) break
                val ch = String(Character.toChars(cp))
                if (vocab.has(ch)) {
                    innerIndices.add(vocab.getInt(ch).toLong())
                }
            }
            if (innerIndices.isEmpty()) continue

            val tokens = LongArray(innerIndices.size + 2)
            tokens[0] = 0L
            for (i in innerIndices.indices) tokens[i + 1] = innerIndices[i]
            tokens[innerIndices.size + 1] = 0L

            var bestCenterIdx = 0
            var bestDist = Double.MAX_VALUE
            for (i in 0 until centers.length()) {
                val d = abs(centers.getDouble(i) - innerIndices.size.toDouble())
                if (d < bestDist) {
                    bestDist = d
                    bestCenterIdx = i
                }
            }
            val maxStyleIdx = (styles.length() - 1).coerceAtLeast(0)
            val styleIdx = if (styleCap >= 0) {
                min(bestCenterIdx, min(styleCap, maxStyleIdx))
            } else {
                min(bestCenterIdx, maxStyleIdx)
            }

            val styleArr = styles.getJSONArray(styleIdx)
            val styleVec = FloatArray(256)
            val copyLen = min(256, styleArr.length())
            for (i in 0 until copyLen) {
                styleVec[i] = styleArr.getDouble(i).toFloat()
            }
            if (styleIndexOverride != null && styles.length() > 0) {
                val targetIdx = styleIndexOverride.coerceIn(0, styles.length() - 1)
                val targetArr = styles.getJSONArray(targetIdx)
                val tLen = min(256, targetArr.length())
                val w = styleBlend.coerceIn(0f, 1f)
                for (i in 0 until tLen) {
                    styleVec[i] = styleVec[i] * (1f - w) + targetArr.getDouble(i).toFloat() * w
                }
            }

            val tokensTensor = OnnxTensor.createTensor(
                env, LongBuffer.wrap(tokens), longArrayOf(1L, tokens.size.toLong())
            )
            val styleTensor = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(styleVec), longArrayOf(1L, 256L)
            )
            try {
                val encRes = enc.run(mapOf("tokens" to tokensTensor, "style" to styleTensor))
                val rawDurations: LongArray
                val prosody: Array<FloatArray>
                val textEnc: Array<FloatArray>
                try {
                    @Suppress("UNCHECKED_CAST")
                    rawDurations = (encRes.get("durations").get().value as Array<LongArray>)[0]
                    @Suppress("UNCHECKED_CAST")
                    prosody = (encRes.get("prosody").get().value as Array<Array<FloatArray>>)[0]
                    @Suppress("UNCHECKED_CAST")
                    textEnc = (encRes.get("text").get().value as Array<Array<FloatArray>>)[0]
                } finally {
                    runCatching { encRes.close() }
                }

                // Natural pitch-preserving speed adjustment by scaling predicted phoneme durations
                val durations = if (abs(speed - 1.0f) > 0.02f) {
                    LongArray(rawDurations.size) { idx ->
                        val d = rawDurations[idx].coerceAtLeast(0L)
                        if (d == 0L) 0L else (d.toFloat() / speed).roundToInt().coerceAtLeast(1).toLong()
                    }
                } else {
                    rawDurations
                }

                var totalFramesLong = 0L
                for (d in durations) totalFramesLong += d.coerceAtLeast(0L)
                if (totalFramesLong !in 1L..20000L) {
                    error("Invalid Nara predicted duration: $totalFramesLong")
                }
                val totalFrames = totalFramesLong.toInt()

                val alignedProsody = alignFeatures(totalFrames, durations, prosody)
                val alignedText = alignFeatures(totalFrames, durations, textEnc)

                val pTensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(alignedProsody), longArrayOf(1L, prosody.size.toLong(), totalFrames.toLong())
                )
                val tTensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(alignedText), longArrayOf(1L, textEnc.size.toLong(), totalFrames.toLong())
                )
                try {
                    val decRes = dec.run(
                        mapOf("prosody" to pTensor, "text" to tTensor, "style" to styleTensor)
                    )
                    try {
                        val audio = decRes.get(0).value as FloatArray
                        if (audio.size > 1200) {
                            val mastered = masterAudioPcm(audio, sampleRate)
                            if (pcmOut.size() > 0) pcmOut.write(gapBytes)
                            pcmOut.write(mastered)
                        }
                    } finally {
                        runCatching { decRes.close() }
                    }
                } finally {
                    runCatching { pTensor.close() }
                    runCatching { tTensor.close() }
                }
            } finally {
                runCatching { tokensTensor.close() }
                runCatching { styleTensor.close() }
            }
        }

        val pcmBytes = pcmOut.toByteArray()
        if (pcmBytes.size <= 2400) {
            error("No usable audio generated by Nara model")
        }

        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + pcmBytes.size)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1.toShort())
            putShort(1.toShort())
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2.toShort())
            putShort(16.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(pcmBytes.size)
        }.array()

        outWavFile.parentFile?.mkdirs()
        FileOutputStream(outWavFile).use { fos ->
            fos.write(header)
            fos.write(pcmBytes)
        }
    }

    /**
     * Gentle high-pass (~90 Hz DC/rumble cleanup), soft noise gate, peak normalization,
     * soft limiter, and 8ms fade-in to eliminate clicks/mud on Nara ONNX audio.
     */
    private fun masterAudioPcm(audio: FloatArray, sampleRate: Int): ByteArray {
        val n = audio.size
        val filtered = FloatArray(n)
        // First-order 90 Hz high-pass filter
        val rc = 1.0 / (2.0 * PI * 90.0)
        val dt = 1.0 / sampleRate.toDouble()
        val alpha = (rc / (rc + dt)).toFloat()
        var prevX = 0f
        var prevY = 0f
        var maxAbs = 0f
        for (i in 0 until n) {
            val x = audio[i]
            val y = alpha * (prevY + x - prevX)
            prevX = x
            prevY = y
            filtered[i] = y
            val a = abs(y)
            if (a > maxAbs) maxAbs = a
        }

        val targetGain = if (maxAbs > 1e-4f) (0.92f / maxAbs).coerceIn(0.6f, 1.8f) else 1.0f
        val fadeInSamples = (sampleRate * 0.008f).roundToInt().coerceAtMost(n)
        val bb = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            var s = filtered[i] * targetGain
            if (i < fadeInSamples) {
                s *= (i.toFloat() / fadeInSamples.toFloat())
            }
            // Soft tanh limiter to prevent harsh digital clipping
            val limited = if (abs(s) > 0.88f) tanh(s.toDouble()).toFloat() else s
            val pcmSample = (limited.coerceIn(-1.0f, 1.0f) * 32767.0f).roundToInt().toShort()
            bb.putShort(pcmSample)
        }
        return bb.array()
    }

    private fun alignFeatures(
        totalFrames: Int,
        durations: LongArray,
        matrix: Array<FloatArray>
    ): FloatArray {
        val channels = matrix.size
        val out = FloatArray(channels * totalFrames)
        for (c in 0 until channels) {
            val row = matrix[c]
            val nTok = min(durations.size, row.size)
            var dst = c * totalFrames
            val limit = dst + totalFrames
            for (t in 0 until nTok) {
                val rep = durations[t].toInt().coerceAtLeast(0)
                val v = row[t]
                for (k in 0 until rep) {
                    if (dst < limit) out[dst++] = v
                }
            }
        }
        return out
    }

    private fun extractNaraArchive(archiveFile: File, targetDir: File) {
        val tmpDir = File(modelsRoot, ".${targetDir.name}.tmp_${System.currentTimeMillis()}")
        tmpDir.deleteRecursively()
        tmpDir.mkdirs()
        try {
            val extracted = HashSet<String>()
            ZipInputStream(BufferedInputStream(FileInputStream(archiveFile))).use { zis ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val entry = zis.nextEntry ?: break
                    val baseName = File(entry.name).name
                    if (!entry.isDirectory && baseName in REQ_FILES) {
                        FileOutputStream(File(tmpDir, baseName)).use { fos ->
                            while (true) {
                                val r = zis.read(buf)
                                if (r < 0) break
                                fos.write(buf, 0, r)
                            }
                        }
                        extracted.add(baseName)
                    }
                    zis.closeEntry()
                }
            }
            if (!hasCompleteModelDir(tmpDir)) {
                error("Invalid .nara archive (${archiveFile.name}): missing ${REQ_FILES - extracted}")
            }
            targetDir.deleteRecursively()
            if (!tmpDir.renameTo(targetDir)) {
                tmpDir.copyRecursively(targetDir, overwrite = true)
                tmpDir.deleteRecursively()
            }
        } catch (err: Throwable) {
            tmpDir.deleteRecursively()
            throw err
        }
    }

    private fun hasCompleteModelDir(dir: File): Boolean =
        dir.isDirectory && REQ_FILES.all { fn ->
            val f = File(dir, fn)
            f.isFile && f.length() > 128L
        }

    fun closeSessions() {
        runCatching { encoderSession?.close() }
        runCatching { decoderSession?.close() }
        encoderSession = null
        decoderSession = null
        voiceJson = null
        loadedDir = ""
    }

    fun release() {
        closeSessions()
    }

    companion object {
        private val REQ_FILES = setOf("encoder.onnx", "decoder.onnx", "voice.json")
        private val LOCAL_SEARCH_DIRS = listOf(
            File("/storage/emulated/0/Documents/NaraModels"),
            File("/storage/emulated/0/Download")
        )

        val VOICE_CATALOG: Map<String, NaraVoiceSpec> = linkedMapOf(
            "shoon" to NaraVoiceSpec(
                voiceKey = "shoon",
                profileId = "nara_shoon",
                displayName = "♀ ရွှန်း (Shoon) · Nara Offline",
                gender = "female",
                downloadUrl = "https://downloads.naraaudio.app/mini-v1/voices/shoon-e31d74e809b4129d976c261105a8f9faa7c4cf772738c66f34d0e9cd0e978ce4.nara"
            ),
            "thazin" to NaraVoiceSpec(
                voiceKey = "thazin",
                profileId = "nara_thazin",
                displayName = "♀ သဇင် (Thazin) · Nara Offline",
                gender = "female",
                downloadUrl = "https://downloads.naraaudio.app/mini-v1/voices/thazin-7a5ebd0fada86a1c603d644a1964b41602593a59d337ab2b5380fc26225854ea.nara"
            ),
            "ko-banyar" to NaraVoiceSpec(
                voiceKey = "ko-banyar",
                profileId = "nara_kobanyar",
                displayName = "♂ ကိုဗညား (Ko Banyar) · Nara Offline",
                gender = "male",
                downloadUrl = "https://downloads.naraaudio.app/mini-v1/voices/ko-banyar-dbddc4d0f17787ac4f29806d0c0a05317bc1560acaaf23f5fd56a25e65b31f73.nara"
            ),
            "htet-myat" to NaraVoiceSpec(
                voiceKey = "htet-myat",
                profileId = "nara_htetmyat",
                displayName = "♂ ထက်မြတ် (Htet Myat) · Nara Offline",
                gender = "male",
                downloadUrl = "https://downloads.naraaudio.app/mini-v1/voices/htet-myat-e8eb76f4f08e5f5863ecb0153e7bde346e54b3eb5478c37c08ce4eb0a773a919.nara"
            )
        )
    }
}
