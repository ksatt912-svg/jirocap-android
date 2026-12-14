package com.jirocap.app.engine.tts

import com.jirocap.app.engine.ai.HttpClientProvider

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * Exact Kotlin port of upstream rany2/edge-tts Sec-MS-GEC v2 DRM token generator
 * (CS64 + adjusted SHA-256), plus clock-skew sync and SSML/voice helpers.
 */
object EdgeTtsDrm {
    const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    const val SEC_MS_GEC_VERSION = "2-143.0.3650.75"
    const val CHROMIUM_FULL_VERSION = "143.0.3650.75"
    const val EDGE_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36 Edg/143.0.0.0"
    const val EDGE_ORIGIN = "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold"
    const val WSS_BASE_URL =
        "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1"

    private const val WIN_EPOCH = 11644473600.0
    private const val S_TO_100NS = 10_000_000.0
    private const val U32_MASK = 0xFFFFFFFFL

    @Volatile
    var clockSkewSeconds: Double = 0.0

    fun generateMuid(): String =
        UUID.randomUUID().toString().replace("-", "").uppercase(Locale.US)

    fun generateConnectionId(): String =
        UUID.randomUUID().toString().replace("-", "")

    /**
     * Converts short voice ID like "my-MM-NilarNeural" into the full SSML name
     * expected by Microsoft Edge TTS:
     * "Microsoft Server Speech Text to Speech Voice (my-MM, NilarNeural)".
     */
    fun formatVoiceName(voiceId: String): String {
        val trimmed = voiceId.trim()
        if (trimmed.startsWith("Microsoft Server Speech Text to Speech Voice")) {
            return trimmed
        }
        val m = Regex("""^([a-zA-Z]{2,3}-[a-zA-Z0-9]{2,4})-(.+)$""").matchEntire(trimmed)
        if (m != null) {
            return "Microsoft Server Speech Text to Speech Voice (${m.groupValues[1]}, ${m.groupValues[2]})"
        }
        return trimmed
    }

    fun formatEdgeTimestamp(epochMillis: Long = System.currentTimeMillis()): String {
        val adjustedMs = epochMillis + (clockSkewSeconds * 1000.0).toLong()
        val sdf = SimpleDateFormat(
            "EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'",
            Locale.US
        ).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return sdf.format(Date(adjustedMs))
    }

    fun parseRfc2616DateSeconds(dateHeader: String?): Double? {
        val raw = dateHeader?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val patterns = listOf(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
            "EEEE, dd-MMM-yy HH:mm:ss zzz",
            "EEE MMM d HH:mm:ss yyyy"
        )
        for (pattern in patterns) {
            try {
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                    isLenient = true
                }
                val parsed = sdf.parse(raw)
                if (parsed != null) return parsed.time / 1000.0
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun adjustClockSkewFromDateHeader(
        dateHeader: String?,
        clientUnixSeconds: Double = System.currentTimeMillis() / 1000.0
    ): Boolean {
        val serverSeconds = parseRfc2616DateSeconds(dateHeader) ?: return false
        clockSkewSeconds = serverSeconds - clientUnixSeconds
        return true
    }

    fun fallbackBurmeseVoice(voiceId: String): String {
        val femaleHints = listOf("Female", "Nilar", "Ava", "Emma", "Vivienne", "Thalita", "Premwadee")
        return if (femaleHints.any { voiceId.contains(it, ignoreCase = true) }) {
            "my-MM-NilarNeural"
        } else {
            "my-MM-ThihaNeural"
        }
    }

    private val sha256Initial = longArrayOf(
        0x6A09E667L, 0xBB67AE85L, 0x3C6EF372L, 0xA54FF53AL,
        0x510E527FL, 0x9B05688CL, 0x1F83D9ABL, 0x5BE0CD19L
    )

    private val sha256State = longArrayOf(
        0xFD9FBEA2L, 0x91243CE7L, 0xBE499094L, 0xCD2E1E0AL,
        0x6C006F49L, 0x04BD35ABL, 0xFEB0A7E4L, 0x03EFFBD2L
    )

    private val sha256Schedule = longArrayOf(
        0xEB24BF9EL, 0x1558691FL, 0xA0C09EE2L, 0x0CFA32BAL,
        0xA622EE8CL, 0xD1DD9491L, 0xC0DD25A0L, 0xF9E70AB6L,
        0xF0C31573L, 0x7058CE4EL, 0x7188E606L, 0x00E5AB33L,
        0xD258B060L, 0x72766564L
    )

    private val sha256RoundConstants = longArrayOf(
        0x428A2F98L, 0x71374491L, 0xB5C0FBCFL, 0xE9B5DBA5L,
        0x3956C25BL, 0x59F111F1L, 0x923F82A4L, 0xAB1C5ED5L,
        0xD807AA98L, 0x12835B01L, 0x243185BEL, 0x550C7DC3L,
        0x72BE5D74L, 0x80DEB1FEL, 0x9BDC06A7L, 0xC19BF174L,
        0xE49B69C1L, 0xEFBE4786L, 0x0FC19DC6L, 0x240CA1CCL,
        0x2DE92C6FL, 0x4A7484AAL, 0x5CB0A9DCL, 0x76F988DAL,
        0x983E5152L, 0xA831C66DL, 0xB00327C8L, 0xBF597FC7L,
        0xC6E00BF3L, 0xD5A79147L, 0x06CA6351L, 0x14292967L,
        0x27B70A85L, 0x2E1B2138L, 0x4D2C6DFCL, 0x53380D13L,
        0x650A7354L, 0x766A0ABBL, 0x81C2C92EL, 0x92722C85L,
        0xA2BFE8A1L, 0xA81A664BL, 0xC24B8B70L, 0xC76C51A3L,
        0xD192E819L, 0xD6990624L, 0xF40E3585L, 0x106AA070L,
        0x19A4C116L, 0x1E376C08L, 0x2748774CL, 0x34B0BCB5L,
        0x391C0CB3L, 0x4ED8AA4AL, 0x5B9CCA4FL, 0x682E6FF3L,
        0x748F82EEL, 0x78A5636FL, 0x84C87814L, 0x8CC70208L,
        0x90BEFFFAL, 0xA4506CEBL, 0xBEF9A3F7L, 0xC67178F2L
    )

    private const val SHA256_ADJUSTMENT = 0xC9DC06A7L
    private val sha256BlockConstants = LongArray(64) { i ->
        if (i == 14) SHA256_ADJUSTMENT else sha256RoundConstants[i]
    }
    private const val SHA256_SIGMA0_ADJUSTMENT = 0x059C0B80L
    private const val SHA256_SIGMA1_ADJUSTMENT = 0x000B92C0L

    private val cs64Coefficients = arrayOf(
        0xE82E91B1L to 0xB32700D0L,
        0x44DE24C6L to 0x88DFF51DL,
        0x3BEB65BCL to 0x29514038L,
        0xC89C5933L to 0xB328CBDFL,
        0x8D1EC211L to 0xD405B4D5L,
        0x314EF5D5L to 0x26E55F3CL,
        0xE92491B1L to 0x607801C6L,
        0xF0A5B9D5L to 0x82B2C1FBL,
        0x06064CF3L to 0xFA51A3DAL,
        0xDA79FA60L to 0x207CC464L,
        0xBED20560L to 0x3C3C74F3L,
        0x89F9C9F8L to 0xD2D14B61L,
        0x35FA38C6L to 0xBB04A2C1L,
        0xCB49E3C6L to 0xC5626167L
    )
    private const val CS64_FACTOR = 0x82893933L
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1AL
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000L

    fun generateSecMsGecV2(
        unixTimestampSeconds: Double = System.currentTimeMillis() / 1000.0,
        clockSkewSeconds: Double = this.clockSkewSeconds
    ): String {
        var ticks = unixTimestampSeconds + clockSkewSeconds
        ticks += WIN_EPOCH
        ticks -= (ticks % 300.0)
        ticks *= S_TO_100NS
        val strToHash = String.format(Locale.US, "%.0f%s", ticks, TRUSTED_CLIENT_TOKEN)
        val data = strToHash.toByteArray(Charsets.US_ASCII)
        val digest = sha256Digest(data)
        val (csA, csB) = cs64Digest(data, digest)
        val csBytes = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putInt((csA and U32_MASK).toInt())
            .putInt((csB and U32_MASK).toInt())
            .array()
        return "${toHexUpper(csBytes)}-${toHexUpper(digest)}"
    }

    private fun rotr(x: Long, n: Int): Long {
        val v = x and U32_MASK
        return ((v ushr n) or (v shl (32 - n))) and U32_MASK
    }

    private fun rol16(x: Long): Long {
        val v = x and U32_MASK
        return ((v shl 16) or (v ushr 16)) and U32_MASK
    }

    private fun sigma0(x: Long): Long {
        return (rotr(x, 7) xor rotr(x, 18) xor ((x and U32_MASK) ushr 3)) and U32_MASK
    }

    private fun sigma1(x: Long): Long {
        return (rotr(x, 17) xor rotr(x, 19) xor ((x and U32_MASK) ushr 10)) and U32_MASK
    }

    private fun capSigma0(x: Long): Long {
        return (rotr(x, 2) xor rotr(x, 13) xor rotr(x, 22)) and U32_MASK
    }

    private fun capSigma1(x: Long): Long {
        return (rotr(x, 6) xor rotr(x, 11) xor rotr(x, 25)) and U32_MASK
    }

    private fun sha256Rounds(state: LongArray, words: LongArray, firstRound: Int = 0): LongArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) sha256BlockConstants else sha256RoundConstants
        for (i in firstRound until 64) {
            val ch = (e and f) xor ((e.inv() and U32_MASK) and g)
            val maj = (a and b) xor (a and c) xor (b and c)
            val t1 = (h + capSigma1(e) + ch + constants[i] + words[i]) and U32_MASK
            val t2 = (capSigma0(a) + maj) and U32_MASK
            h = g
            g = f
            f = e
            e = (d + t1) and U32_MASK
            d = c
            c = b
            b = a
            a = (t1 + t2) and U32_MASK
        }
        return longArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun expandSchedule(words: LongArray, firstWord: Int = 16) {
        for (i in firstWord until 64) {
            words[i] = (sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]) and U32_MASK
        }
    }

    private fun sha256Init(head7: ByteArray): LongArray {
        val words = LongArray(64)
        words[14] = ((head7[0].toLong() and 0xFF) shl 16) or
            ((head7[1].toLong() and 0xFF) shl 8) or
            (head7[2].toLong() and 0xFF)
        words[15] = ((head7[3].toLong() and 0xFF) shl 24) or
            ((head7[4].toLong() and 0xFF) shl 16) or
            ((head7[5].toLong() and 0xFF) shl 8) or
            (head7[6].toLong() and 0xFF)

        for (i in 16 until 30) {
            var v = sha256Schedule[i - 16]
            if (i - 2 >= 14) {
                val s1 = sigma1(words[i - 2])
                v += if (i == 16) (s1 xor SHA256_SIGMA1_ADJUSTMENT) else s1
            }
            if (i - 7 >= 14) {
                v += words[i - 7]
            }
            if (i - 15 >= 14) {
                val s0 = sigma0(words[i - 15])
                v += if (i == 29) (s0 xor SHA256_SIGMA0_ADJUSTMENT) else s0
            }
            words[i] = v and U32_MASK
        }
        words[30] = (
            sigma1(words[28]) +
                words[23] +
                sigma0(words[15]) +
                words[14] +
                SHA256_ADJUSTMENT -
                sha256RoundConstants[14]
            ) and U32_MASK

        expandSchedule(words, 31)
        val working = sha256Rounds(sha256State, words, 14)
        return LongArray(8) { i -> (sha256Initial[i] + working[i]) and U32_MASK }
    }

    private fun sha256Digest(data: ByteArray): ByteArray {
        require(data.size >= 7) { "Token salt must contain at least 7 bytes" }
        val totalLen = 57L + data.size
        val tail = data.copyOfRange(7, data.size)
        val zeroCount = ((55L - totalLen) % 64L + 64L) % 64L
        val padded = ByteArray(tail.size + 1 + zeroCount.toInt() + 8)
        System.arraycopy(tail, 0, padded, 0, tail.size)
        padded[tail.size] = 0x80.toByte()
        val bitLen = totalLen * 8L
        val bb = ByteBuffer.wrap(padded, padded.size - 8, 8).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(bitLen)

        val state = sha256Init(data.copyOfRange(0, 7))
        val words = LongArray(64)
        var offset = 0
        while (offset < padded.size) {
            val blockBuf = ByteBuffer.wrap(padded, offset, 64).order(ByteOrder.BIG_ENDIAN)
            for (i in 0 until 16) {
                words[i] = blockBuf.getInt().toLong() and U32_MASK
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            for (i in 0 until 8) {
                state[i] = (state[i] + working[i]) and U32_MASK
            }
            offset += 64
        }

        val out = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
        for (s in state) out.putInt((s and U32_MASK).toInt())
        return out.array()
    }

    private fun wordsLe4Even(data: ByteArray): LongArray {
        val padLen = (4 - (data.size % 4)) % 4
        val padded = ByteArray(data.size + padLen)
        System.arraycopy(data, 0, padded, 0, data.size)
        val wordCount = padded.size / 4
        val evenCount = if (wordCount % 2 != 0) wordCount + 1 else wordCount
        val out = LongArray(evenCount)
        val buf = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until wordCount) {
            out[i] = buf.getInt().toLong() and U32_MASK
        }
        return out
    }

    private fun cs64Digest(data: ByteArray, digest: ByteArray): Pair<Long, Long> {
        val keyBuf = ByteBuffer.wrap(digest, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = (keyBuf.getInt().toLong() and U32_MASK) or 1L
        val keyB = (keyBuf.getInt().toLong() and U32_MASK) or 1L
        val factorA = (keyA * CS64_FACTOR) and U32_MASK
        val factorB = (keyB * CS64_FACTOR) and U32_MASK

        val dataWithPrefix = ByteArray(data.size + 1)
        dataWithPrefix[0] = 0
        System.arraycopy(data, 0, dataWithPrefix, 1, data.size)
        val extraWords = wordsLe4Even(dataWithPrefix)

        val terms = LongArray(cs64Coefficients.size + extraWords.size)
        val offsets = LongArray(cs64Coefficients.size + extraWords.size)

        for (i in cs64Coefficients.indices) {
            val (coeff, off) = cs64Coefficients[i]
            val f = if (i % 2 == 0) factorA else factorB
            terms[i] = (coeff * f) and U32_MASK
            offsets[i] = off
        }
        for (i in extraWords.indices) {
            val w = extraWords[i]
            var term = (w * (if (i % 2 == 0) keyA else keyB)) and U32_MASK
            var off = (rol16(w) * (if (i % 2 == 0) 0xEF0569FBL else 0xC31713DBL)) and U32_MASK
            if (i == 0) {
                term = (term + ((CS64_ADJUSTMENT0 * factorA) and U32_MASK)) and U32_MASK
                off = (off + CS64_ADJUSTMENT1) and U32_MASK
            }
            val pos = cs64Coefficients.size + i
            terms[pos] = term
            offsets[pos] = off
        }

        var swapAcc = 0L
        var swapLast = 0L
        var state = 0L
        var acc = 0L

        var i = 0
        while (i < terms.size) {
            val x = terms[i]
            val y = terms[i + 1]

            var t = rol16((offsets[i] + x) and U32_MASK)
            var q = (t * 0x76F50F34L) and U32_MASK
            swapAcc = (swapAcc + ((rol16(q) * 0xC3EFEA97L + q) and U32_MASK)) and U32_MASK

            t = rol16((offsets[i + 1] + y) and U32_MASK)
            q = (t * 0x1881CE3CL) and U32_MASK
            swapLast = (rol16(q) * 0x35BD1EC9L + q) and U32_MASK
            swapAcc = (swapAcc + swapLast) and U32_MASK

            state = (state * keyA + x) and U32_MASK
            state = (rol16(state) * 0xCF98B111L) and U32_MASK
            state = (rol16(state) * 0x87085B9FL) and U32_MASK
            state = (rol16(state) * 0x12CEB96DL) and U32_MASK
            state = (rol16(state) * 0x257E1D83L) and U32_MASK
            acc = (acc + state) and U32_MASK

            t = (state * keyB + y) and U32_MASK
            t = (rol16(t) * 0xA27416F5L) and U32_MASK
            t = (rol16(t) * 0xD38396FFL) and U32_MASK
            state = (rol16((rol16(t) * 0x7C932B89L) and U32_MASK) * 0xBFA49F69L) and U32_MASK
            acc = (acc + state) and U32_MASK

            i += 2
        }
        return (swapLast xor state) to (swapAcc xor acc)
    }

    private fun toHexUpper(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02X", b.toInt() and 0xFF))
        }
        return sb.toString()
    }
}
