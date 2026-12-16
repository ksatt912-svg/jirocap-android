package com.jirocap.app.engine.ai

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit

object HttpClientProvider {
    const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 15; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Mobile Safari/537.36"

    val defaultClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val standard: OkHttpClient get() = defaultClient

    /**
     * Clean HTTP/1.1 fallback client used after HTTP/2 stream resets or VPN socket drops.
     */
    val defaultHttp11Client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Dedicated HTTP/1.1 WebSocket client with isolated connection pool and high-concurrency
     * dispatcher (matching RecapForge/StudioMax fast Edge TTS transport).
     */
    val webSocketClient: OkHttpClient by lazy {
        val wsDispatcher = Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 16
        }
        OkHttpClient.Builder()
            .dispatcher(wsDispatcher)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(0, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(12, 60, TimeUnit.SECONDS))
            .retryOnConnectionFailure(true)
            .build()
    }

    val longRunning: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val voxCpmFast: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(105, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val voxCpmFastHttp11: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(25, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(105, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val http11LongRunning: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(180, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    val streamingDownload: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(600, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun clientForAttempt(preferHttp11: Boolean, longRunningCall: Boolean = false): OkHttpClient =
        when {
            preferHttp11 && longRunningCall -> http11LongRunning
            preferHttp11 -> defaultHttp11Client
            longRunningCall -> longRunning
            else -> defaultClient
        }

    fun evictWebSocketPool() {
        runCatching { webSocketClient.connectionPool.evictAll() }
    }

    fun evictAllPools() {
        runCatching { defaultClient.connectionPool.evictAll() }
        runCatching { defaultHttp11Client.connectionPool.evictAll() }
        runCatching { webSocketClient.connectionPool.evictAll() }
        runCatching { longRunning.connectionPool.evictAll() }
        runCatching { voxCpmFast.connectionPool.evictAll() }
        runCatching { voxCpmFastHttp11.connectionPool.evictAll() }
        runCatching { http11LongRunning.connectionPool.evictAll() }
        runCatching { streamingDownload.connectionPool.evictAll() }
    }

    fun atomicMoveOrReplace(tmpFile: File, targetFile: File): File {
        targetFile.parentFile?.mkdirs()
        val src = tmpFile.toPath()
        val dst = targetFile.toPath()
        try {
            Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
            try {
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                tmpFile.copyTo(targetFile, overwrite = true)
                runCatching { tmpFile.delete() }
            }
        }
        return targetFile
    }

    inline fun writeToFileAtomically(targetFile: File, writer: (File) -> Unit): File {
        val parent = targetFile.parentFile?.apply { mkdirs() }
        val tmp = File(parent, ".${targetFile.name}.${UUID.randomUUID().toString().take(8)}.tmp")
        return try {
            writer(tmp)
            check(tmp.exists()) { "Atomic write did not produce temp file: ${tmp.name}" }
            atomicMoveOrReplace(tmp, targetFile)
        } finally {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
        }
    }

    fun writeBytesAtomically(targetFile: File, bytes: ByteArray): File =
        writeToFileAtomically(targetFile) { tmp ->
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
        }

    fun encodeBase64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    fun decodeBase64(data: String): ByteArray =
        Base64.getMimeDecoder().decode(data)
}
