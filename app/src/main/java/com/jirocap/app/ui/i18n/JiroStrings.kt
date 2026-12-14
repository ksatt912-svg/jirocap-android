package com.jirocap.app.ui.i18n

object JiroStrings {
    fun pick(lang: String, mm: String, en: String): String =
        if (lang.equals("MY", ignoreCase = true)) mm else en
}
