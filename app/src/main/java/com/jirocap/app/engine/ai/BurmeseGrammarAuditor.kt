package com.jirocap.app.engine.ai

object BurmeseGrammarAuditor {
    // Catches both sentence-internal and final audience-address particles without false-positiving ရှင်း / အသက်ရှင်
    private val audienceEndingRegex = Regex(
        """(?:ခင်ဗျာ|ခင်ဗျ|ရှင့်|(?<!အသက်)ရှင်(?!း|သန်|ဘုရင်|မင်း|တော်|ပြု|လောင်း|နေ)|နော်)(?=\s*[။!?]|$)"""
    )
    private val literaryTokens = listOf(
        "ထို့နောက်", "သို့သော်", "ထိုသို့", "ဖြစ်ကြောင်း", "ပြောကြားခဲ့သည်",
        "သည်။", "၏", "၌", "၍", "၎င်း"
    )
    // Standalone literary သည် (subject marker or formal verb ending) and demonstrative ထို (excluding ထိုင်/ထိုက်/ထိုး/ထို့)
    private val literaryTheeRegex = Regex(
        """(?:^|\s|သူ|သူမ|၎င်း|မင်း|ဘုရင်|အဖေ|အမေ|ခဲ့|နေ|လေ|ပြီ|မည်|နိုင်|ဖြစ်|ရှိ|သွား|လာ|ပြော|လုပ်)သည်(?=\s|[။!?]|$)"""
    )
    private val literaryHtoRegex = Regex(
        """(?:^|\s)ထို(?=[က-အ](?!\u103A))"""
    )
    private val cameraMetaTokens = listOf(
        "ပြထားပါတယ်", "ပြသထားပါတယ်", "မြင်ရပါတယ်", "တွေ့ရပါတယ်",
        "ဗီဒီယိုထဲမှာ", "ဒီမြင်ကွင်းမှာ"
    )
    private val foreignScriptRegex = Regex("""[\u0A80-\u0AFF\u1780-\u17FF\u0E00-\u0E7F\u4E00-\u9FFF]""")

    // Gender-specific dubbing pronoun regexes avoiding false positives like ရှင်းပြ / အသက်ရှင် / ဗျူဟာ
    private val maleForbiddenRegex = Regex(
        """ကျွန်မ|ရှင်တို့|ရှင့်|(?<!အသက်)ရှင်(?!း|သန်|ဘုရင်|မင်း|တော်|ပြု|လောင်း|နေ)"""
    )
    private val femaleForbiddenRegex = Regex(
        """ကျွန်တော်|ခင်ဗျားတို့|ခင်ဗျား|ခင်ဗျ|ဗျ(?!ူ|ာ)"""
    )

    fun auditRecapLine(text: String, previousLine: String? = null): List<String> {
        val issues = mutableListOf<String>()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return listOf("empty burmese line")
        if (audienceEndingRegex.containsMatchIn(trimmed)) {
            issues += "banned audience-address ending"
        }
        val litToken = literaryTokens.firstOrNull { trimmed.contains(it) }
        if (litToken != null) {
            issues += "literary Burmese form: $litToken"
        } else if (literaryTheeRegex.containsMatchIn(trimmed)) {
            issues += "literary Burmese form: သည်"
        } else if (literaryHtoRegex.containsMatchIn(trimmed)) {
            issues += "literary Burmese form: ထို"
        }
        cameraMetaTokens.firstOrNull { trimmed.contains(it) }?.let {
            issues += "camera/meta narration phrase: $it"
        }
        if (foreignScriptRegex.containsMatchIn(trimmed)) {
            issues += "mixed foreign script characters"
        }
        val endsWithParTal = trimmed.endsWith("ပါတယ်။") || trimmed.endsWith("ပါတယ်")
        val prevEndsWithParTal = previousLine?.trim()?.let {
            it.endsWith("ပါတယ်။") || it.endsWith("ပါတယ်")
        } == true
        if (endsWithParTal && prevEndsWithParTal) {
            issues += "consecutive sentences ending with ပါတယ်"
        }
        return issues
    }

    fun auditDubbingPronouns(text: String, speakerGender: String): List<String> {
        val issues = mutableListOf<String>()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return listOf("empty dubbing line")
        val g = speakerGender.lowercase()
        if (g == "male") {
            maleForbiddenRegex.find(trimmed)?.let { m ->
                issues += "male speaker used female pronoun/particle: ${m.value}"
            }
        } else if (g == "female") {
            femaleForbiddenRegex.find(trimmed)?.let { m ->
                issues += "female speaker used male pronoun/particle: ${m.value}"
            }
        }
        return issues
    }
}
