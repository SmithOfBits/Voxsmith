package com.smithofbits.voxsmith.voice

import java.util.Locale

/**
 * Pure policy shared by the Android voice adapters. Keeping these rules free of Android
 * framework calls lets unit tests cover fail-closed language/rate/timeout decisions.
 */
internal object VoicePolicy {
    const val MIN_RATE = 0.5f
    const val MAX_RATE = 2.0f

    const val SUPPORT_CHECK_TIMEOUT_MS = 5_000L
    const val CAPTURE_TIMEOUT_MS = 60_000L
    const val INIT_TIMEOUT_MS = 10_000L
    const val MAX_SPEECH_CHUNK_CHARS = 600

    const val SPEAK_TIMEOUT_BASE_MS = 15_000L
    const val SPEAK_TIMEOUT_PER_CHAR_MS = 100L
    const val SPEAK_TIMEOUT_MAX_MS = 180_000L

    fun supportedLanguage(language: String): String? {
        val normalized = normalizeTag(language) ?: return null
        return when (normalized) {
            "en-US", "en-GB", "el-GR", "en", "el" -> normalized
            else -> null
        }
    }

    fun normalizeTag(tag: String): String? {
        val cleaned = tag.trim()
        if (cleaned.isEmpty()) return null
        val parts = cleaned.replace('_', '-').split('-').filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val language = parts[0].lowercase(Locale.ROOT)
        if (language.isEmpty() || !language.all { it in 'a'..'z' }) return null
        if (parts.size == 1) return language
        val region = parts[1].uppercase(Locale.ROOT)
        if (region.length != 2 || !region.all { it in 'A'..'Z' }) return null
        return "$language-$region"
    }

    /**
     * On-device recognition reports installed locales either as full tags (for example
     * "en-US") or as language-only tags (for example "en"). A full requested locale must
     * match its region or a language-only entry; a language-only request accepts any
     * installed variant of that language.
     */
    fun installedSupportsLocale(installed: List<String>, requested: String): Boolean {
        val canonical = supportedLanguage(requested) ?: return false
        val requestedLanguage = canonical.substringBefore('-')
        val requestedRegion = canonical.substringAfter('-', "")
        for (raw in installed) {
            val tag = normalizeTag(raw) ?: continue
            val language = tag.substringBefore('-')
            if (language != requestedLanguage) continue
            val region = tag.substringAfter('-', "")
            if (region.isEmpty()) return true
            if (requestedRegion.isEmpty() || region == requestedRegion) return true
        }
        return false
    }

    fun voiceMatchesLanguage(voiceLanguage: String, voiceCountry: String, requested: String): Boolean {
        val canonical = supportedLanguage(requested) ?: return false
        val requestedLanguage = canonical.substringBefore('-')
        val requestedRegion = canonical.substringAfter('-', "")
        val language = voiceLanguage.trim().lowercase(Locale.ROOT)
        if (language != requestedLanguage) return false
        val country = voiceCountry.trim().uppercase(Locale.ROOT)
        if (requestedRegion.isEmpty()) return true
        if (country.isEmpty()) return true
        return country == requestedRegion
    }

    fun isSupportedRate(rate: Float): Boolean =
        rate.isFinite() && rate >= MIN_RATE && rate <= MAX_RATE

    fun speakTimeoutMs(textLength: Int): Long {
        val length = textLength.coerceAtLeast(0).toLong()
        return (SPEAK_TIMEOUT_BASE_MS + length * SPEAK_TIMEOUT_PER_CHAR_MS)
            .coerceAtMost(SPEAK_TIMEOUT_MAX_MS)
    }

    fun displayName(canonical: String): String = when (canonical) {
        "en-US" -> "English (US)"
        "en-GB" -> "English (UK)"
        "el-GR" -> "Greek"
        "en" -> "English"
        "el" -> "Greek"
        else -> canonical
    }
}
