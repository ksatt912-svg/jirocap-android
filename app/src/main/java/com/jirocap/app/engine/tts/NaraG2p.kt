package com.jirocap.app.engine.tts

import com.jirocap.app.engine.ai.HttpClientProvider

import android.content.Context

/**
 * Pure Kotlin port of Nara Mini Burmese G2P (nara_names + g2p_my + to_train_text + nara_frontend).
 * Converts Burmese and mixed Burmese/English narration into compact ONNX phoneme pieces (<= 480 chars).
 */
class NaraG2p(
    lexiconLines: List<String>,
    minedRuleLines: List<String>
) {
    private val lexicon: Map<String, String>
    private val lexiconKeysDesc: List<String>
    private val minedVoicing: Set<Pair<String, String>>
    private val minedSchwa: Set<Pair<String, String>>

    init {
        val lex = LinkedHashMap<String, String>()
        for (rawLine in lexiconLines) {
            if (rawLine.isEmpty() || rawLine.startsWith("#")) continue
            val parts = rawLine.split('\t')
            if (parts.size < 2) continue
            val k = normalize(parts[0]).replace("ော်", "\uE001").replace("ေါ်", "\uE001")
            lex[k] = parts[1]
        }
        lexicon = lex
        lexiconKeysDesc = lex.keys.sortedByDescending { it.length }

        val vSet = HashSet<Pair<String, String>>()
        val sSet = HashSet<Pair<String, String>>()
        for (rawLine in minedRuleLines) {
            if (rawLine.isEmpty() || rawLine.startsWith("#")) continue
            val parts = rawLine.split('\t')
            if (parts.size < 3) continue
            val pair = parts[1] to parts[2]
            if (parts[0] == "voicing") vSet.add(pair) else sSet.add(pair)
        }
        minedVoicing = vSet
        minedSchwa = sSet
    }

    fun splitIntoPieces(text: String, maxChars: Int = 420): List<String> {
        val safeCap = maxChars.coerceIn(80, 480)
        val cleaned = text.trim().replace(WHITESPACE_RE, " ")
        if (cleaned.isEmpty()) return emptyList()

        val rawClauses = CLAUSE_SPLIT_RE.split(cleaned)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .ifEmpty { listOf(cleaned) }

        val pieces = ArrayList<String>()
        var curClause = ""
        for (cl in rawClauses) {
            val cand = if (curClause.isNotEmpty()) "$curClause $cl".trim() else cl
            if (curClause.isNotEmpty() && cand.length > 180) {
                val ph = phonemize(replaceNames(curClause))
                if (ph.isNotEmpty()) {
                    pieces.addAll(splitLongPhonemes(ph, safeCap))
                }
                curClause = cl
            } else {
                curClause = cand
            }
        }
        if (curClause.isNotEmpty()) {
            val ph = phonemize(replaceNames(curClause))
            if (ph.isNotEmpty()) {
                pieces.addAll(splitLongPhonemes(ph, safeCap))
            }
        }
        if (pieces.isEmpty()) {
            val ph = phonemize(replaceNames(cleaned))
            if (ph.isNotEmpty()) {
                pieces.addAll(splitLongPhonemes(ph, safeCap))
            }
        }
        return pieces.filter { it.isNotBlank() }
    }

    fun phonemize(text: String): String {
        val (phon, _) = g2p(text)
        val out = ArrayList<String>()
        for (tok in phon.split(' ').filter { it.isNotEmpty() }) {
            try {
                when {
                    tok in PUNCT_TOKENS -> out.add(tok)
                    tok.contains('-') || tok in RHYME_SPLIT -> {
                        out.add(if (tok.contains('-')) sylToChars(tok) else tok)
                    }
                    EN_OR_IPA_RE.containsMatchIn(tok) -> out.add(tok)
                    startsWithWordNonDigit(tok) -> out.add(sylToChars(tok))
                }
            } catch (_: Exception) {
            }
        }
        return out.joinToString(" ")
    }

    fun g2p(rawText: String): Pair<String, List<String>> {
        val text = normalize(rawText).replace("ော်", "\uE001").replace("ေါ်", "\uE001")
        val out = ArrayList<String>()
        val errors = ArrayList<String>()

        val chunks = ArrayList<Pair<Boolean, String>>() // true = PHON, false = RAW
        var i = 0
        val n = text.length
        while (i < n) {
            var hit: String? = null
            for (k in lexiconKeysDesc) {
                if (text.startsWith(k, i)) {
                    val j = i + k.length
                    if (j < n && text[j] in MIDSYL_CHARS) continue
                    hit = k
                    break
                }
            }
            if (hit != null) {
                chunks.add(true to lexicon.getValue(hit))
                i += hit.length
            } else {
                chunks.add(false to text[i].toString())
                i += 1
            }
        }

        fun flush(buf: String) {
            val syls = splitSyllables(buf)
            val runSyl = ArrayList<String>()

            fun closeRun() {
                if (runSyl.isEmpty()) return
                val parses = ArrayList<String?>(runSyl.size)
                for (s in runSyl) {
                    try {
                        when {
                            s == "\uE001" -> parses.add("ʔ-ɔ-˧")
                            s.contains('\uE001') -> {
                                val p = parseSyllable(s.replace("\uE001", "ော"))
                                parses.add(p.replace(Regex("ɔ-˥$"), "ɔ-˧"))
                            }
                            else -> parses.add(parseSyllable(s))
                        }
                    } catch (_: SylParseException) {
                        parses.add(null)
                        errors.add(s)
                    }
                }
                for (p in applyMined(runSyl, parses)) {
                    if (p != null) out.add(p)
                }
                runSyl.clear()
            }

            for (syl in syls) {
                val firstCh = syl.firstOrNull()
                if ((firstCh != null && isConsOrIndep(firstCh)) || syl.contains('\uE001')) {
                    runSyl.add(syl)
                } else {
                    closeRun()
                    val mappedPunct = PUNCT_MAP[syl]
                    when {
                        mappedPunct != null -> out.add(mappedPunct)
                        syl.trim().isNotEmpty() -> out.add(syl)
                        else -> out.add(" ")
                    }
                }
            }
            closeRun()
        }

        val rawBuf = StringBuilder()
        for ((isPhon, value) in chunks) {
            if (!isPhon) {
                rawBuf.append(value)
            } else {
                if (rawBuf.isNotEmpty()) {
                    flush(rawBuf.toString())
                    rawBuf.setLength(0)
                }
                out.add(value)
            }
        }
        if (rawBuf.isNotEmpty()) {
            flush(rawBuf.toString())
        }

        fun isEnToken(tok: String): Boolean =
            !tok.contains('-') && EN_OR_IPA_RE.containsMatchIn(tok)

        val merged = ArrayList<String>()
        for (idx in out.indices) {
            val tok = out[idx]
            if (tok == " ") {
                var nxt: String? = null
                for (k in (idx + 1) until out.size) {
                    if (out[k] != " ") {
                        nxt = out[k]
                        break
                    }
                }
                if (
                    merged.isNotEmpty() &&
                    merged.last() !in PUNCT_TOKENS &&
                    !isEnToken(merged.last()) &&
                    (nxt == null || !isEnToken(nxt))
                ) {
                    merged.add(",")
                }
            } else if (tok in PUNCT_TOKENS) {
                if (merged.isNotEmpty() && merged.last() == ",") {
                    merged[merged.lastIndex] = tok
                } else if (merged.isNotEmpty() && merged.last() in END_PUNCT) {
                    if (tok != merged.last()) merged.add(tok)
                } else {
                    merged.add(tok)
                }
            } else {
                merged.add(tok)
            }
        }

        while (merged.isNotEmpty() && merged.last() == ",") merged.removeAt(merged.lastIndex)
        while (merged.isNotEmpty() && merged.first() in PUNCT_TOKENS) merged.removeAt(0)
        return merged.joinToString(" ") to errors
    }

    private fun applyMined(chunk: List<String>, parses: List<String?>): List<String?> {
        val out = parses.toMutableList()
        for (i in chunk.indices) {
            val syl = chunk[i]
            val p = out[i] ?: continue
            val parts = p.split('-').toMutableList()
            if (syl == "တစ်" && i + 1 < chunk.size && titReduces(chunk, i)) {
                out[i] = "t-ə"
                continue
            }
            if (i > 0 && (chunk[i - 1] to syl) in minedVoicing) {
                val voiced = VOICE_MAP[parts[0]]
                if (voiced != null) {
                    parts[0] = voiced
                    out[i] = parts.joinToString("-")
                }
            }
            if (i + 1 < chunk.size && (chunk[i + 1] to syl) in minedSchwa) {
                out[i] = "${parts[0]}-ə"
            }
        }
        return out
    }

    private fun titReduces(chunk: List<String>, i: Int): Boolean {
        val nxt = chunk[i + 1]
        if (nxt in CLASSIFIERS) return true
        if (i > 0) {
            val prev = chunk[i - 1]
            val cur = chunk[i]
            if (i + 2 < chunk.size && chunk[i + 1] == prev && chunk[i + 2] == cur) return false
            if (i >= 3 && chunk[i - 3] == prev && chunk[i - 2] == cur) return false
            if (prev == nxt) return false
        }
        return true
    }

    private class SylParseException(msg: String) : Exception(msg)

    companion object {
        @Volatile
        private var cachedInstance: NaraG2p? = null

        fun getInstance(context: Context): NaraG2p {
            return cachedInstance ?: synchronized(this) {
                cachedInstance ?: run {
                    val am = context.applicationContext.assets
                    val lexLines = am.open("nara_g2p/lexicon_exceptions.tsv")
                        .bufferedReader(Charsets.UTF_8).use { it.readLines() }
                    val minedLines = am.open("nara_g2p/mined_rules.tsv")
                        .bufferedReader(Charsets.UTF_8).use { it.readLines() }
                    NaraG2p(lexLines, minedLines).also { cachedInstance = it }
                }
            }
        }

        private const val ASAT = '\u103A'
        private const val MARK_CHARS = "ါာိီုူေဲံ့း်ျြွှ\uE001"
        private const val MIDSYL_CHARS = "ါာိီုူေဲံ့း်ျြွှ"
        private const val VOWEL_SORT_ORDER = "ေိီုူာဲ"
        private const val CONS_CLASS = "က-အ"

        private val STACK_RE = Regex("([\u1000-\u1021])\u1039")
        private val LATIN_RUN_RE = Regex("[A-Za-z][A-Za-z']*")
        private val WHITESPACE_RE = Regex("\\s+")
        private val CLAUSE_SPLIT_RE = Regex("(?<=[။\\.\\?\\!])\\s*|(?<=[၊,])\\s+")
        private val EN_OR_IPA_RE = Regex("[A-Za-zæðθŋʒɐ-ʯᵻˈˌː]")
        internal fun startsWithWordNonDigit(token: String): Boolean {
            if (token.isEmpty()) return false
            val cp = token.codePointAt(0)
            if (Character.isDigit(cp)) return false
            if (Character.isLetter(cp) || cp == '_'.code) return true
            val type = Character.getType(cp)
            return type == Character.LETTER_NUMBER.toInt() || type == Character.OTHER_NUMBER.toInt()
        }
        private val NAME_WORD_RE = Regex("\\b[A-Z][a-z]+\\b|\\bU\\b")
        private val SYL_REGEX = Regex(
            "^([$CONS_CLASS])([ျြွှ]*)([ါာိီုူေဲ]*)(?:([$CONS_CLASS])်)?(ံ?)(့?)(း?)(့?)$"
        )

        private val PUNCT_TOKENS = setOf(",", ".", "?", "!")
        private val END_PUNCT = setOf(".", "?", "!")

        private val INDEP_TO_A = listOf(
            "ဣ" to "အိ",
            "ဤ" to "အီ",
            "ဥ" to "အု",
            "ဦ" to "အူ",
            "ဧ" to "အေ",
            "ဩ" to "အော",
            "ဪ" to "အော်"
        )

        private val NAME_MAP = mapOf(
            "ma" to "ma→", "daw" to "dɔ→", "ko" to "ko→", "u" to "ʔu↗",
            "tin" to "tiɴ→", "shwe" to "ʃwe→", "aung" to "ʔaʊɴ→", "kyaw" to "ʧɔ→",
            "zaw" to "zɔ→", "hla" to "ʰla→", "htet" to "tʰɛʔ", "naing" to "naɪɴ→",
            "thu" to "θu→", "moe" to "mo↗", "myat" to "mjaʔ", "min" to "miɴ→",
            "nyunt" to "ɲʊɴ↓", "khin" to "kʰiɴ→", "mya" to "mja↗", "hnin" to "ʰniɴ→",
            "su" to "su→", "phyo" to "pʰjo↗", "htun" to "tʰʊɴ→", "tun" to "tʊɴ→",
            "oo" to "ʔu↗", "zin" to "ziɴ→", "thet" to "θɛʔ", "nay" to "ne→",
            "lin" to "liɴ→", "kaung" to "kaʊɴ→", "shein" to "ʃeɪɴ→", "hein" to "heɪɴ→",
            "myo" to "mjo↗", "thant" to "θaɴ↓", "san" to "saɴ↗", "win" to "wɪɴ→",
            "may" to "me→", "soe" to "so↗", "ye" to "jɛ↗", "wai" to "we→",
            "thida" to "θi→ də ɡa→"
        )
        private val AMBIG_NAMES = setOf("may", "ye", "u", "win", "ma", "san", "so", "tin", "soe")

        private val ONSET = mapOf(
            "က" to "k", "ခ" to "kʰ", "ဂ" to "g", "ဃ" to "g", "င" to "ŋ",
            "စ" to "s", "ဆ" to "sʰ", "ဇ" to "z", "ဈ" to "z", "ည" to "ɲ",
            "ဉ" to "ɲ", "ဋ" to "t", "ဌ" to "tʰ", "ဍ" to "d", "ဎ" to "d",
            "ဏ" to "n", "တ" to "t", "ထ" to "tʰ", "ဒ" to "d", "ဓ" to "d",
            "န" to "n", "ပ" to "p", "ဖ" to "pʰ", "ဗ" to "b", "ဘ" to "b",
            "မ" to "m", "ယ" to "j", "ရ" to "j", "လ" to "l", "ဝ" to "w",
            "သ" to "θ", "ဟ" to "h", "ဠ" to "l", "အ" to "ʔ"
        )

        private val VELAR_PAL = mapOf("k" to "tɕ", "kʰ" to "tɕʰ", "g" to "dʑ")
        private val ASPIRATE = mapOf(
            "m" to "m̥", "n" to "n̥", "ɲ" to "ɲ̥", "ŋ" to "ŋ̊",
            "l" to "l̥", "j" to "ʃ", "w" to "w̥"
        )
        private val INDEP_SYL = mapOf(
            "ဣ" to Triple("ʔ", "i", "ˀ"),
            "ဤ" to Triple("ʔ", "i", "˧"),
            "ဥ" to Triple("ʔ", "u", "ˀ"),
            "ဦ" to Triple("ʔ", "u", "˧"),
            "ဧ" to Triple("ʔ", "e", "˧"),
            "ဩ" to Triple("ʔ", "ɔ", "˥"),
            "ဪ" to Triple("ʔ", "ɔ", "˧")
        )
        private val OPEN_VOWELS = mapOf(
            "" to ("a" to "ˀ"),
            "ာ" to ("a" to "˧"),
            "ိ" to ("i" to "ˀ"),
            "ီ" to ("i" to "˧"),
            "ု" to ("u" to "ˀ"),
            "ူ" to ("u" to "˧"),
            "ေ" to ("e" to "˧"),
            "ဲ" to ("ɛ" to "˥"),
            "ော" to ("ɔ" to "˥"),
            "ို" to ("o" to "˧")
        )
        private val RHYME_CLOSED = mapOf(
            ("" to "F_K") to "ɛʔ",
            ("" to "F_S") to "ɪʔ",
            ("" to "F_T") to "aʔ",
            ("ိ" to "F_T") to "eɪʔ",
            ("ု" to "F_T") to "oʊʔ",
            ("ွ" to "F_T") to "ʊʔ",
            ("ို" to "F_K") to "aɪʔ",
            ("ော" to "F_K") to "aʊʔ",
            ("ွ" to "F_S") to "ɪʔ",
            ("ိ" to "F_S") to "ɪʔ",
            ("ု" to "F_S") to "ʊʔ",
            ("" to "F_NG") to "ɪɴ",
            ("" to "F_NY") to "ɪɴ",
            ("" to "F_N") to "aɴ",
            ("ာ" to "F_T") to "aʔ",
            ("ာ" to "F_N") to "aɴ",
            ("ေ" to "F_T") to "ɪʔ",
            ("ု" to "F_K") to "oʊʔ",
            ("ာ" to "F_NY") to "ɪɴ",
            ("ိ" to "F_K") to "eɪʔ",
            ("ိ" to "F_NG") to "eɪɴ",
            ("ို" to "F_N") to "aɪɴ",
            ("ိ" to "F_N") to "eɪɴ",
            ("ု" to "F_N") to "oʊɴ",
            ("ွ" to "F_N") to "ʊɴ",
            ("ို" to "F_NG") to "aɪɴ",
            ("ော" to "F_NG") to "aʊɴ"
        )
        private val PUNCT_MAP = mapOf(
            "၊" to ",", "။" to ".", "," to ",", "." to ".", "?" to "?", "!" to "!", " " to " "
        )
        private val VOICE_MAP = mapOf(
            "k" to "g", "kʰ" to "g", "s" to "z", "sʰ" to "z",
            "t" to "d", "tʰ" to "d", "p" to "b", "pʰ" to "b",
            "tɕ" to "dʑ", "tɕʰ" to "dʑ", "θ" to "ð"
        )
        private val CLASSIFIERS = setOf(
            "လ", "ဖက်", "ဆူ", "ရက်", "ပတ်", "နာရီ", "နှစ်", "ခါ", "ခန်း", "ခွန်း",
            "ယောက်", "ခေါက်", "စီး", "ပါး", "အုပ်", "ပင်", "ပုဒ်", "မိနစ်", "ဦး",
            "စု", "ခု", "သျှူး", "လုံး", "ဝိုင်း", "နေ့", "ကြိမ်", "ချက်", "ချောင်",
            "လှမ်း", "ချောင်း", "ရွက်", "မျိုး", "တန်း", "စောင်", "လက်", "ကောင်", "ထည်"
        )
        private val CHAR_MAP = mapOf(
            "k" to "k", "g" to "ɡ", "ŋ" to "ŋ", "s" to "s", "z" to "z", "ɲ" to "ɲ",
            "t" to "t", "d" to "d", "n" to "n", "p" to "p", "b" to "b", "m" to "m",
            "j" to "j", "r" to "r", "l" to "l", "w" to "w", "θ" to "θ", "ð" to "ð",
            "h" to "h", "ʔ" to "ʔ", "ʃ" to "ʃ", "f" to "f",
            "kʰ" to "kʰ", "sʰ" to "sʰ", "tʰ" to "tʰ", "pʰ" to "pʰ",
            "tɕ" to "ʧ", "tɕʰ" to "ʧʰ", "dʑ" to "ʤ",
            "m̥" to "ʰm", "n̥" to "ʰn", "ɲ̥" to "ʰɲ", "ŋ̊" to "ʰŋ", "l̥" to "ʰl", "w̥" to "w",
            "a" to "a", "i" to "i", "u" to "u", "e" to "e", "ɛ" to "ɛ", "ɔ" to "ɔ", "o" to "o", "ə" to "ə",
            "ɴ" to "ɴ", "ʔfin" to "ʔ",
            "eɪ" to "A", "oʊ" to "O", "aɪ" to "I", "aʊ" to "W",
            "˧" to "→", "˥" to "↗", "ˀ" to "↓"
        )
        private val RHYME_SPLIT = mapOf(
            "ɪɴ" to listOf("i", "ɴ"),
            "aɴ" to listOf("a", "ɴ"),
            "eɪɴ" to listOf("A", "ɴ"),
            "oʊɴ" to listOf("O", "ɴ"),
            "ʊɴ" to listOf("u", "ɴ"),
            "aɪɴ" to listOf("I", "ɴ"),
            "aʊɴ" to listOf("W", "ɴ"),
            "ɪʔ" to listOf("i", "ʔ"),
            "ʊʔ" to listOf("u", "ʔ"),
            "aʔ" to listOf("a", "ʔ"),
            "ɛʔ" to listOf("ɛ", "ʔ"),
            "eɪʔ" to listOf("A", "ʔ"),
            "oʊʔ" to listOf("O", "ʔ"),
            "aɪʔ" to listOf("I", "ʔ"),
            "aʊʔ" to listOf("W", "ʔ"),
            "a" to listOf("a"),
            "i" to listOf("i"),
            "u" to listOf("u"),
            "e" to listOf("e"),
            "ɛ" to listOf("ɛ"),
            "ɔ" to listOf("ɔ"),
            "o" to listOf("o"),
            "ə" to listOf("ə")
        )

        private fun isConsOrIndep(ch: Char): Boolean {
            return (ch in '\u1000'..'\u1021') ||
                (ch in '\u1023'..'\u1027') ||
                ch == '\u1029' ||
                ch == '\u102A'
        }

        private fun finalClass(c: String): String? {
            if (c.length != 1) return null
            return when {
                c in "ကဂ" -> "F_K"
                c in "စဇ" -> "F_S"
                c in "တဒပဗဋဍသ" -> "F_T"
                c in "နမဏ" -> "F_N"
                c == "င" -> "F_NG"
                c == "ဉ" -> "F_NY"
                else -> null
            }
        }

        fun normalize(input: String): String {
            var text = input.replace("\u200B", "").replace("\uFEFF", "")
            text = text.replace("့်", "့်")
            text = text.replace("သြော်", "ဪ")
            text = text.replace("သြ", "ဩ")
            for ((a, b) in INDEP_TO_A) {
                text = text.replace(a, b)
            }
            text = text.replace("င်္", "င်")
            text = STACK_RE.replace(text, "$1်")
            text = text.replace("ဿ", "သ်သ")
            text = text.replace("၎င်း", "လည်းကောင်း")
            text = text.replace("၌", "နှိုက်").replace("၍", "ရွေ့").replace("၏", "အိ")
            return text
        }

        fun replaceNames(text: String): String {
            val matches = NAME_WORD_RE.findAll(text).toList()
            if (matches.isEmpty()) return text
            val keep = HashSet<Int>()
            for (i in matches.indices) {
                val m = matches[i]
                val w = m.value.lowercase()
                if (w !in NAME_MAP) continue
                if (w in AMBIG_NAMES) {
                    val prevOk = i > 0 &&
                        matches[i - 1].value.lowercase() in NAME_MAP &&
                        text.substring(matches[i - 1].range.last + 1, m.range.first).trim().isEmpty()
                    val nxtOk = i + 1 < matches.size &&
                        matches[i + 1].value.lowercase() in NAME_MAP &&
                        text.substring(m.range.last + 1, matches[i + 1].range.first).trim().isEmpty()
                    if (!prevOk && !nxtOk) continue
                }
                keep.add(i)
            }
            val sb = StringBuilder()
            var last = 0
            for (i in matches.indices) {
                if (i in keep) {
                    val m = matches[i]
                    sb.append(text, last, m.range.first)
                    sb.append(NAME_MAP.getValue(m.value.lowercase()))
                    last = m.range.last + 1
                }
            }
            sb.append(text, last, text.length)
            return sb.toString()
        }

        fun splitSyllables(text: String): List<String> {
            val out = ArrayList<String>()
            val cur = StringBuilder()
            var i = 0
            val n = text.length
            while (i < n) {
                val ch = text[i]
                when {
                    isConsOrIndep(ch) -> {
                        val isFinal = (i + 1 < n) && (text[i + 1] == ASAT)
                        if (cur.isNotEmpty() && !isFinal) {
                            out.add(cur.toString())
                            cur.setLength(0)
                            cur.append(ch)
                        } else {
                            cur.append(ch)
                        }
                        i += 1
                    }
                    ch in MARK_CHARS -> {
                        cur.append(ch)
                        i += 1
                    }
                    else -> {
                        if (cur.isNotEmpty()) {
                            out.add(cur.toString())
                            cur.setLength(0)
                        }
                        val latin = LATIN_RUN_RE.matchAt(text, i)
                        if (latin != null) {
                            out.add(latin.value)
                            i = latin.range.last + 1
                        } else {
                            out.add(ch.toString())
                            i += 1
                        }
                    }
                }
            }
            if (cur.isNotEmpty()) out.add(cur.toString())
            return out
        }

        private fun parseSyllable(s: String): String {
            INDEP_SYL[s]?.let { (o, r, t) -> return "$o-$r-$t" }
            val m = SYL_REGEX.matchEntire(s) ?: throw SylParseException(s)
            val base = m.groupValues[1]
            val meds = m.groupValues[2]
            val vowsRaw = m.groupValues[3]
            val fin = m.groupValues[4]
            val anusvara = m.groupValues[5]
            val dot1 = m.groupValues[6]
            val visarga = m.groupValues[7]
            val dot2 = m.groupValues[8]
            val dot = dot1.isNotEmpty() || dot2.isNotEmpty()

            var onset = ONSET[base] ?: throw SylParseException(s)
            var medial = ""
            if ('ှ' in meds) {
                onset = ASPIRATE[onset] ?: onset
            }
            if ('ျ' in meds || 'ြ' in meds) {
                when {
                    onset in VELAR_PAL -> onset = VELAR_PAL.getValue(onset)
                    onset == "ŋ" -> onset = "ɲ"
                    onset == "ʃ" || onset == "j" -> Unit
                    else -> medial = "j"
                }
            }
            var hasW = 'ွ' in meds
            val vows = vowsRaw.replace("ါ", "ာ")
            val vkey = vows.toList().sortedBy { VOWEL_SORT_ORDER.indexOf(it) }.joinToString("")

            val rhyme: String
            var tone: String?
            if (fin.isNotEmpty() || anusvara.isNotEmpty()) {
                val fc = if (anusvara.isNotEmpty()) "F_N" else finalClass(fin)
                when {
                    fin == "ယ" -> {
                        rhyme = if (vkey == "ို") "o" else "ɛ"
                        tone = "˧"
                    }
                    fin == "လ" || fin == "ဟ" -> {
                        val vt = OPEN_VOWELS[vkey] ?: throw SylParseException(s)
                        rhyme = vt.first
                        tone = "˧"
                    }
                    fin == "ည" -> {
                        rhyme = if (vkey == "ေ") "ɛ" else "e"
                        tone = "˧"
                    }
                    fc != null -> {
                        val wkey = if (hasW && ("ွ" to fc) in RHYME_CLOSED && vkey.isEmpty()) "ွ" else vkey
                        if (wkey == "ွ") hasW = false
                        var closedRhyme = RHYME_CLOSED[wkey to fc] ?: throw SylParseException(s)
                        if (base == "ဝ" && vkey.isEmpty()) {
                            closedRhyme = when (closedRhyme) {
                                "ʊʔ" -> "aʔ"
                                "ʊɴ" -> "aɴ"
                                else -> closedRhyme
                            }
                        }
                        rhyme = closedRhyme
                        tone = if (rhyme.endsWith("ʔ")) null else "˧"
                    }
                    else -> throw SylParseException(s)
                }
            } else {
                val vt = OPEN_VOWELS[vkey] ?: throw SylParseException(s)
                rhyme = vt.first
                tone = vt.second
            }

            if (tone != null) {
                if (visarga.isNotEmpty()) {
                    tone = "˥"
                } else if (dot) {
                    tone = "ˀ"
                }
            }

            val parts = ArrayList<String>(4)
            parts.add(onset)
            if (hasW) {
                medial = if (medial.isNotEmpty()) "${medial}w" else "w"
            }
            if (medial.isNotEmpty()) parts.add(medial)
            parts.add(rhyme)
            if (tone != null) parts.add(tone)
            return parts.joinToString("-")
        }

        private fun sylToChars(syl: String): String {
            val parts = syl.split('-')
            val hasTone = parts.lastOrNull() in setOf("˧", "˥", "ˀ")
            val tone = if (hasTone) parts.last() else null
            val core = if (hasTone) parts.dropLast(1) else parts
            val onset = core.first()
            val meds = if (core.size > 2) core.subList(1, core.size - 1) else emptyList()
            val rhyme = core.last()

            val sb = StringBuilder()
            sb.append(CHAR_MAP.getValue(onset))
            for (m in meds) sb.append(CHAR_MAP.getValue(m))
            for (c in RHYME_SPLIT.getValue(rhyme)) {
                sb.append(CHAR_MAP[c] ?: c)
            }
            if (tone != null) sb.append(CHAR_MAP.getValue(tone))
            return sb.toString()
        }

        private fun splitLongPhonemes(phon: String, maxChars: Int): List<String> {
            if (phon.length <= maxChars) {
                return if (phon.isNotBlank()) listOf(phon) else emptyList()
            }
            val pieces = ArrayList<String>()
            var cur = ""
            for (tok in phon.split(' ').filter { it.isNotEmpty() }) {
                val cand = if (cur.isNotEmpty()) "$cur $tok".trim() else tok
                if (cand.length <= maxChars) {
                    cur = cand
                } else {
                    if (cur.isNotEmpty()) pieces.add(cur)
                    if (tok.length > maxChars) {
                        var pos = 0
                        while (pos < tok.length) {
                            val sub = tok.substring(pos, minOf(pos + maxChars, tok.length)).trim()
                            if (sub.isNotEmpty()) pieces.add(sub)
                            pos += maxChars
                        }
                        cur = ""
                    } else {
                        cur = tok
                    }
                }
            }
            if (cur.isNotEmpty()) pieces.add(cur)
            return pieces
        }
    }
}
