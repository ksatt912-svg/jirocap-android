package com.jirocap.app.engine.ai

object BurmeseGrammarAuditor {
    private val audienceEndingRegex = Regex("""(ခင်ဗျာ|ခင်ဗျ|ရှင့်|ရှင်|နော်)\s*[။!?]*$""")
    private val literaryTokens = listOf(
        "ထို့နောက်", "သို့သော်", "ထိုသို့", "ဖြစ်ကြောင်း", "ပြောကြားခဲ့သည်",
        "သည်။", "၏", "၌", "၍", "၎င်း"
    )
    private val cameraMetaTokens = listOf(
        "ပြထားပါတယ်", "ပြသထားပါတယ်", "မြင်ရပါတယ်", "တွေ့ရပါတယ်",
        "ဗီဒီယိုထဲမှာ", "ဒီမြင်ကွင်းမှာ"
    )
    private val foreignScriptRegex = Regex("""[\u0A80-\u0AFF\u1780-\u17FF\u0E00-\u0E7F\u4E00-\u9FFF]""")
    private val maleForbidden = listOf("ကျွန်မ", "ရှင်တို့", "ရှင့်", "ရှင်")
    private val femaleForbidden = listOf("ကျွန်တော်", "ခင်ဗျားတို့", "ခင်ဗျား", "ဗျ")

    fun auditRecapLine(text: String, previousLine: String? = null): List<String> {
        val issues = mutableListOf<String>()
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return listOf("empty burmese line")
        if (audienceEndingRegex.containsMatchIn(trimmed)) {
            issues += "banned audience-address ending"
        }
        literaryTokens.firstOrNull { trimmed.contains(it) }?.let {
            issues += "literary Burmese form: $it"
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
            maleForbidden.firstOrNull { trimmed.contains(it) }?.let {
                issues += "male speaker used female pronoun/particle: $it"
            }
        } else if (g == "female") {
            femaleForbidden.firstOrNull { trimmed.contains(it) }?.let {
                issues += "female speaker used male pronoun/particle: $it"
            }
        }
        return issues
    }
}
