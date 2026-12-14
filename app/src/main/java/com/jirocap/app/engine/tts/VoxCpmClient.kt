package com.jirocap.app.engine.tts

import com.jirocap.app.engine.ai.HttpClientProvider

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.jirocap.app.util.DiagnosticsLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap

/** Diffusion-step tiers for VoxCPM2. More steps cost GPU time but remove the metallic edge. */
enum class VoxCpmQuality(val inferenceTimesteps: Int) {
    PREVIEW(10),
    FINAL(14),
    MAX(18)
}

/**
 * Gradio 4/5 client for VoxCPM2 Cloud Voice Cloning (compatible with Kaggle, Colab,
 * Modal, and Hugging Face Spaces such as openbmb/VoxCPM-Demo).
 */
object VoxCpmClient {
    private val gson = Gson()
    private val spaceSlugRegex = Regex("""^[a-zA-Z0-9._-]+/[a-zA-Z0-9._-]+$""")
    private val infoCache = ConcurrentHashMap<String, Pair<String, JsonObject>>()
    private val uploadCache = ConcurrentHashMap<String, JsonObject>()
    private val fastModeCache = ConcurrentHashMap<String, Boolean>()
    private val fastRefCache = ConcurrentHashMap<String, String>()
    private val fastDetectMutex = Mutex()
    private val fastUploadMutex = Mutex()
    internal const val FAST_INFERENCE_TIMESTEPS = 14
    const val MAX_REFERENCE_BYTES = 10L * 1024L * 1024L

    /** Clears per-server detection and upload caches, e.g. when the server URL changes in Settings. */
    fun resetCaches() {
        infoCache.clear()
        uploadCache.clear()
        fastModeCache.clear()
        fastRefCache.clear()
    }

    internal fun buildFastTtsPayload(
        text: String,
        refId: String,
        styleInstruction: String,
        cfgValue: Float,
        inferenceTimesteps: Int = FAST_INFERENCE_TIMESTEPS
    ): JsonObject = JsonObject().apply {
        addProperty("text", text)
        addProperty("ref_id", refId)
        addProperty("style_instruction", styleInstruction)
        addProperty("cfg_value", cfgValue)
        addProperty("inference_timesteps", inferenceTimesteps.coerceIn(10, 20))
    }

    internal fun isFastHealthPayload(body: String): Boolean {
        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull() ?: return false
        return runCatching { obj.get("fast_tts")?.asBoolean == true }.getOrDefault(false)
    }

    internal fun computeRecommendedWorkers(
        usesEdgeOnly: Boolean,
        usesVoxCpmOnly: Boolean,
        serverUrl: String,
        configuredConcurrency: Int
    ): Int {
        if (usesEdgeOnly) return 6
        if (usesVoxCpmOnly) {
            val normalized = normalizeServerUrl(serverUrl).orEmpty()
            return if (normalized.contains(".modal.run", ignoreCase = true)) {
                configuredConcurrency.coerceIn(1, 6)
            } else {
                configuredConcurrency.coerceIn(1, 2)
            }
        }
        return 1
    }

    fun normalizeServerUrl(raw: String): String? {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
            return trimmed
        }
        if (spaceSlugRegex.matches(trimmed)) {
            val slug = trimmed.replace("/", "-").replace("_", "-").lowercase()
            return "https://$slug.hf.space"
        }
        return "https://$trimmed"
    }

    /**
     * Quick health probe. Returns a human-readable reason ONLY when the server is definitively
     * unusable (Modal workspace disabled/out of credits, app stopped/not deployed). Cold starts,
     * timeouts and network blips return null so normal retries still apply.
     */
    suspend fun preflightUnavailableReason(serverUrl: String): String? = withContext(Dispatchers.IO) {
        val baseUrl = normalizeServerUrl(serverUrl) ?: return@withContext null
        if (!baseUrl.contains(".modal.run", ignoreCase = true)) return@withContext null
        runCatching {
            val req = Request.Builder().url("$baseUrl/api/health").get().build()
            HttpClientProvider.standard.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty().trim()
                val low = body.lowercase()
                if (resp.isSuccessful) return@use null
                when {
                    "workspace" in low && "disabled" in low ->
                        "Modal workspace is disabled (credits/billing). Re-enable it on modal.com. [$body]"
                    resp.code == 404 && "modal-http" in low ->
                        "Modal app is stopped or not deployed. Redeploy voxcpm2-fast. [${body.take(120)}]"
                    resp.code == 402 || resp.code == 403 && "modal" in low ->
                        "Modal access refused (HTTP ${resp.code}). [${body.take(120)}]"
                    else -> null
                }
            }
        }.getOrNull()
    }

    suspend fun synthesizeClone(
        serverUrl: String,
        text: String,
        referenceAudioFile: File,
        styleInstruction: String = "",
        gender: String = "female",
        cfgValue: Float = 2.0f,
        denoise: Boolean = true,
        hfTokens: List<String> = emptyList(),
        quality: VoxCpmQuality = VoxCpmQuality.FINAL,
        outFile: File
    ): File = withContext(Dispatchers.IO) {
        val baseUrl = normalizeServerUrl(serverUrl)
            ?: error("VoxCPM2 server URL is not configured in Settings")
        require(referenceAudioFile.exists() && referenceAudioFile.length() > 100) {
            "Reference voice audio file is missing"
        }
        require(referenceAudioFile.length() <= MAX_REFERENCE_BYTES) {
            "Reference voice audio must be 10 MB or smaller (15-30 seconds of clean speech is ideal)"
        }

        preflightUnavailableReason(baseUrl)?.let { reason ->
            error("VoxCPM2 server unavailable: $reason")
        }

        val isHfHost = baseUrl.contains(".hf.space", ignoreCase = true)
        val tokenCandidates = if (isHfHost && hfTokens.isNotEmpty()) {
            hfTokens.filter { it.isNotBlank() } + listOf("")
        } else {
            listOf("")
        }

        val uploadKey = "$baseUrl|${referenceAudioFile.absolutePath}|${referenceAudioFile.lastModified()}|${referenceAudioFile.length()}"

        // Fast single-round-trip REST path for StudioMax voxcpm2-fast Modal server (6x parallel GPU)
        if (!isHfHost && isFastServer(baseUrl)) {
            return@withContext synthesizeFastRest(
                baseUrl = baseUrl,
                text = text,
                referenceAudioFile = referenceAudioFile,
                uploadKey = uploadKey,
                styleInstruction = styleInstruction,
                cfgValue = cfgValue,
                inferenceTimesteps = quality.inferenceTimesteps,
                outFile = outFile
            )
        }

        var lastError = "VoxCPM2 synthesis failed"
        val maxRetriesPerToken = if (isHfHost) 2 else 4
        val retryDelaysMs = longArrayOf(3_000L, 6_000L, 12_000L)

        for (token in tokenCandidates) {
            for (attempt in 0 until maxRetriesPerToken) {
                try {
                    val (apiPrefix, infoObj) = infoCache[baseUrl] ?: detectApiPrefixAndInfo(baseUrl, token).also {
                        infoCache[baseUrl] = it
                    }
                    val refFileData = uploadCache[uploadKey] ?: uploadFile(baseUrl, apiPrefix, referenceAudioFile, token).also {
                        uploadCache[uploadKey] = it
                    }
                    val (endpoint, payload) = buildEndpointPayload(
                        infoObj = infoObj,
                        text = text,
                        refFileData = refFileData,
                        styleInstruction = styleInstruction,
                        cfgValue = cfgValue,
                        denoise = denoise,
                        gender = gender,
                        inferenceTimesteps = quality.inferenceTimesteps
                    )
                    val eventId = submitCall(baseUrl, apiPrefix, endpoint, payload, token)
                    val resultData = awaitSseResult(baseUrl, apiPrefix, endpoint, eventId, token)
                    val audioUrl = extractAudioUrl(baseUrl, apiPrefix, resultData)
                    downloadAudioFile(audioUrl, token, outFile)
                    return@withContext outFile
                } catch (ce: CancellationException) {
                    throw ce
                } catch (err: Exception) {
                    uploadCache.remove(uploadKey)
                    infoCache.remove(baseUrl)
                    lastError = err.message ?: err.javaClass.simpleName
                    DiagnosticsLogger.log("VoxCPM", "Attempt ${attempt + 1}/$maxRetriesPerToken failed on $baseUrl", err)
                    if (attempt < maxRetriesPerToken - 1) {
                        val waitMs = retryDelaysMs.getOrElse(attempt) { 12_000L }
                        delay(waitMs)
                    }
                }
            }
        }
        error("VoxCPM2 error: $lastError")
    }

    private suspend fun isFastServer(baseUrl: String): Boolean {
        fastModeCache[baseUrl]?.let { return it }
        return fastDetectMutex.withLock {
            fastModeCache[baseUrl]?.let { return@withLock it }
            val detected = runCatching {
                val req = Request.Builder().url("$baseUrl/api/health").get().build()
                HttpClientProvider.standard.newCall(req).execute().use { resp ->
                    resp.isSuccessful && isFastHealthPayload(resp.body?.string().orEmpty())
                }
            }.getOrDefault(false)
            fastModeCache[baseUrl] = detected
            if (detected) {
                DiagnosticsLogger.info("VoxCPM", "Fast REST GPU mode active on $baseUrl")
            }
            detected
        }
    }

    private suspend fun ensureFastRefUploaded(
        baseUrl: String,
        referenceAudioFile: File,
        uploadKey: String,
        forceReupload: Boolean = false,
        useHttp11: Boolean = false
    ): String {
        if (!forceReupload) {
            fastRefCache[uploadKey]?.let { return it }
        }
        return fastUploadMutex.withLock {
            if (!forceReupload) {
                fastRefCache[uploadKey]?.let { return@withLock it }
            }
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart(
                    "file",
                    referenceAudioFile.name,
                    referenceAudioFile.asRequestBody("audio/wav".toMediaType())
                )
                .build()
            val req = Request.Builder()
                .url("$baseUrl/api/upload_ref")
                .post(body)
                .build()
            val client = if (useHttp11) HttpClientProvider.voxCpmFastHttp11 else HttpClientProvider.voxCpmFast
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) error("Fast ref upload HTTP ${resp.code}: ${raw.take(140)}")
                val refId = JsonParser.parseString(raw).asJsonObject.get("ref_id").asString
                fastRefCache[uploadKey] = refId
                refId
            }
        }
    }

    private suspend fun synthesizeFastRest(
        baseUrl: String,
        text: String,
        referenceAudioFile: File,
        uploadKey: String,
        styleInstruction: String,
        cfgValue: Float,
        inferenceTimesteps: Int,
        outFile: File
    ): File {
        var lastError = "VoxCPM2 fast synthesis failed"
        val retryDelaysMs = longArrayOf(1_500L, 4_000L)
        var forceUpload = false
        var useHttp11 = false

        for (attempt in 0 until 3) {
            try {
                val refId = ensureFastRefUploaded(
                    baseUrl = baseUrl,
                    referenceAudioFile = referenceAudioFile,
                    uploadKey = uploadKey,
                    forceReupload = forceUpload,
                    useHttp11 = useHttp11
                )
                forceUpload = false
                val payload = buildFastTtsPayload(
                    text = text,
                    refId = refId,
                    styleInstruction = styleInstruction,
                    cfgValue = cfgValue,
                    inferenceTimesteps = inferenceTimesteps
                )
                val req = Request.Builder()
                    .url("$baseUrl/api/tts_fast")
                    .post(gson.toJson(payload).toRequestBody("application/json".toMediaType()))
                    .build()
                val client = if (useHttp11) HttpClientProvider.voxCpmFastHttp11 else HttpClientProvider.voxCpmFast
                client.newCall(req).execute().use { resp ->
                    if (resp.code == 409) {
                        fastRefCache.remove(uploadKey)
                        forceUpload = true
                        error("REF_MISSING on container, re-uploading reference audio")
                    }
                    if (!resp.isSuccessful) {
                        val errBody = resp.body?.string().orEmpty().take(160)
                        error("Fast TTS HTTP ${resp.code}: $errBody")
                    }
                    val bytes = resp.body?.bytes() ?: error("Empty fast TTS audio response")
                    if (bytes.size < 100) error("Invalid fast TTS WAV (${bytes.size} bytes)")
                    outFile.parentFile?.mkdirs()
                    outFile.writeBytes(bytes)
                    return outFile
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (err: Exception) {
                lastError = err.message ?: err.javaClass.simpleName
                // Evict stale VPN/HTTP2 sockets immediately and switch to HTTP/1.1 on retry
                HttpClientProvider.evictAllPools()
                useHttp11 = true
                DiagnosticsLogger.warn("VoxCPM", "Fast attempt ${attempt + 1}/3 failed (retrying HTTP/1.1): $lastError")
                if (attempt < 2) {
                    delay(retryDelaysMs.getOrElse(attempt) { 4_000L })
                }
            }
        }
        error("VoxCPM2 fast error: $lastError")
    }

    private fun detectApiPrefixAndInfo(baseUrl: String, token: String): Pair<String, JsonObject> {
        var lastCause = "no response"
        val prefixes = if (baseUrl.contains(".modal.run", ignoreCase = true)) {
            listOf("/gradio_api")
        } else {
            listOf("/gradio_api", "/api", "")
        }
        for (prefix in prefixes) {
            val reqBuilder = Request.Builder().url("$baseUrl$prefix/info").get()
            if (token.isNotBlank()) reqBuilder.header("Authorization", "Bearer $token")
            try {
                HttpClientProvider.longRunning.newCall(reqBuilder.build()).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val body = resp.body?.string().orEmpty()
                        val obj = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
                        if (obj != null && obj.has("named_endpoints")) {
                            return prefix to obj
                        }
                        lastCause = "HTTP ${resp.code} non-Gradio payload"
                    } else {
                        lastCause = "HTTP ${resp.code}"
                    }
                }
            } catch (err: Exception) {
                lastCause = "${err.javaClass.simpleName}: ${err.message ?: "network error"}"
            }
        }
        error("Could not read Gradio /info metadata from $baseUrl ($lastCause)")
    }

    private fun uploadFile(baseUrl: String, apiPrefix: String, file: File, token: String): JsonObject {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("files", file.name, file.asRequestBody("audio/wav".toMediaType()))
            .build()
        val reqBuilder = Request.Builder()
            .url("$baseUrl$apiPrefix/upload")
            .post(body)
        if (token.isNotBlank()) reqBuilder.header("Authorization", "Bearer $token")

        HttpClientProvider.longRunning.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Upload HTTP ${resp.code}: ${raw.take(140)}")
            val arr = JsonParser.parseString(raw).asJsonArray
            val path = arr.first().asString
            return JsonObject().apply {
                addProperty("path", path)
                add("meta", JsonObject().apply { addProperty("_type", "gradio.FileData") })
            }
        }
    }

    private fun buildEndpointPayload(
        infoObj: JsonObject,
        text: String,
        refFileData: JsonObject,
        styleInstruction: String,
        cfgValue: Float,
        denoise: Boolean,
        gender: String,
        inferenceTimesteps: Int
    ): Pair<String, JsonArray> {
        val eps = infoObj.getAsJsonObject("named_endpoints") ?: JsonObject()
        if (eps.has("/generate")) {
            val params = eps.getAsJsonObject("/generate").getAsJsonArray("parameters") ?: JsonArray()
            if (params.size() >= 8) {
                val arr = JsonArray().apply {
                    add(text)
                    add(styleInstruction)
                    add(refFileData)
                    add(false)
                    add("")
                    add(cfgValue)
                    add(false)
                    add(denoise)
                }
                return "generate" to arr
            }
        }
        if (eps.has("/generate_clone")) {
            val arr = JsonArray().apply {
                add(refFileData)
                add("")
                add(text)
            }
            return "generate_clone" to arr
        }
        if (eps.has("/synthesize")) {
            val arr = JsonArray().apply {
                add(text)
                add(refFileData)
                add("")
            }
            return "synthesize" to arr
        }
        if (eps.has("/tts")) {
            val arr = JsonArray().apply {
                add(text)
                add("")
                add(gender)
                add(refFileData)
                add(cfgValue)
                add(inferenceTimesteps)
            }
            return "tts" to arr
        }
        error("Unsupported VoxCPM2 endpoints: ${eps.keySet()}")
    }

    private fun submitCall(
        baseUrl: String,
        apiPrefix: String,
        endpoint: String,
        data: JsonArray,
        token: String
    ): String {
        val payload = JsonObject().apply { add("data", data) }
        val reqBuilder = Request.Builder()
            .url("$baseUrl$apiPrefix/call/$endpoint")
            .post(gson.toJson(payload).toRequestBody("application/json".toMediaType()))
        if (token.isNotBlank()) reqBuilder.header("Authorization", "Bearer $token")

        HttpClientProvider.longRunning.newCall(reqBuilder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Call submit HTTP ${resp.code}: ${raw.take(150)}")
            return JsonParser.parseString(raw).asJsonObject.get("event_id").asString
        }
    }

    private fun awaitSseResult(
        baseUrl: String,
        apiPrefix: String,
        endpoint: String,
        eventId: String,
        token: String
    ): JsonArray {
        val reqBuilder = Request.Builder()
            .url("$baseUrl$apiPrefix/call/$endpoint/$eventId")
            .get()
        if (token.isNotBlank()) reqBuilder.header("Authorization", "Bearer $token")

        HttpClientProvider.longRunning.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("SSE stream HTTP ${resp.code}")
            val stream = resp.body?.byteStream() ?: error("Empty SSE stream")
            val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
            var currentEvent = ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.startsWith("event:")) {
                    currentEvent = line.removePrefix("event:").trim()
                } else if (line.startsWith("data:")) {
                    val dataStr = line.removePrefix("data:").trim()
                    if (currentEvent == "complete") {
                        return JsonParser.parseString(dataStr).asJsonArray
                    } else if (currentEvent == "error") {
                        error("Remote VoxCPM2 error: $dataStr")
                    }
                }
            }
        }
        error("VoxCPM2 SSE stream closed without completion")
    }

    private fun extractAudioUrl(baseUrl: String, apiPrefix: String, result: JsonArray): String {
        for (i in result.size() - 1 downTo 0) {
            val item = result[i]
            if (item.isJsonObject) {
                val obj = item.asJsonObject
                val url = obj.get("url")?.asString?.trim().orEmpty()
                if (url.startsWith("http://") || url.startsWith("https://")) return url
                val path = obj.get("path")?.asString?.trim().orEmpty()
                if (path.isNotEmpty()) return "$baseUrl$apiPrefix/file=$path"
            } else if (item.isJsonPrimitive && item.asJsonPrimitive.isString) {
                val s = item.asString.trim()
                if (s.startsWith("http://") || s.startsWith("https://")) return s
                if (s.startsWith("/")) return "$baseUrl$apiPrefix/file=$s"
            }
        }
        error("No downloadable audio URL returned by VoxCPM2")
    }

    private fun downloadAudioFile(url: String, token: String, outFile: File) {
        outFile.parentFile?.mkdirs()
        val reqBuilder = Request.Builder().url(url).get()
        if (token.isNotBlank()) reqBuilder.header("Authorization", "Bearer $token")
        HttpClientProvider.longRunning.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("Download audio HTTP ${resp.code}")
            val bytes = resp.body?.bytes() ?: error("Empty downloaded audio")
            outFile.writeBytes(bytes)
        }
    }
}
