package com.smithofbits.voxsmith.speech

import java.text.BreakIterator
import java.util.Locale

private const val TERMINATORS = ".!?\u2026\u037E\u0387"
private const val CLOSERS = "\"')]}»›”’"
private const val RISKY_CHARS = "`~#*_[]{}<>|=\$\\^@&+"
private const val GROUP_CHARS = 120
private const val GUARD_CHARS = 24

private val URL_HINT = Regex("""(?i)https?://|ftp://|www\.|mailto:""")
private val AUTH_WORDS = Regex(
    """(?i)\b(?:password|passwd|passphrase|authorization|proxy-authorization|x-api-key|x-auth-token|api[ _-]?key|access[ _-]?token|refresh[ _-]?token|client[ _-]?secret|private[ _-]?key|cookie|set-cookie|bearer|secret|token)\b|\bbasic\s+[A-Za-z0-9+/=]{8,}"""
)
private val TLD_COMPONENTS = setOf("com", "org", "net", "io", "dev", "ai", "app", "co", "gr", "uk", "de", "edu", "gov", "info")
private val ABBREVIATIONS = setOf(
    "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "eg", "ie", "cf", "al", "ca",
    "approx", "dept", "est", "fig", "no", "nos", "vol", "pp", "ch", "sec", "art", "eq", "ref",
    "tel", "inc", "ltd", "co", "corp", "jan", "feb", "mar", "apr", "jun", "jul", "aug", "sep",
    "sept", "oct", "nov", "dec", "mon", "tue", "tues", "wed", "thu", "thur", "thurs", "fri", "sat",
    "sun", "u.s", "u.k", "u.n", "e.u", "a.m", "p.m", "ph.d", "m.d", "b.a", "m.a", "b.sc", "m.sc",
    "π.χ", "πχ", "κ.λπ", "κλπ", "κ.ά", "κ.α", "κα", "δηλ", "κ.ο.κ", "κ.τ.λ", "μ.μ", "π.μ", "αρ",
    "σελ", "κεφ", "παρ", "χλμ", "εκ"
)

private data class CutResult(val cut: Int, val fallback: Int)

/**
 * Returns the cumulative prepared prefix that is safe to speak from a growing raw assistant
 * text snapshot. Only plain prose, Greek punctuation, and simple heading/list lines are
 * streamed; the first risky line or inline construct (Markdown/HTML/code/table/URL,
 * credentials/auth, technical output, or ambiguity) is deferred to settled speech. The
 * candidate is verified against [prepareSpeech] of the whole snapshot and is empty when
 * uncertain.
 */
internal fun stableSpeechPrefix(snapshot: String): String {
    val text = normalizeSnapshot(snapshot)
    if (text.isBlank()) return ""
    val snapshotPrepared = prepareSpeech(text)
    val result = findRawCut(text)
    for (rawCut in listOf(result.cut, result.fallback)) {
        val cut = graphemeSafeCut(text, rawCut)
        if (cut <= 0) continue
        val prepared = prepareSpeech(text.substring(0, cut))
        if (prepared.isNotBlank() && snapshotPrepared.startsWith(prepared)) return prepared
    }
    return ""
}

private fun normalizeSnapshot(text: String): String =
    text.replace("\r\n", "\n").replace('\r', '\n')
        .replace("\uFEFF", "")
        .replace('\u2028', '\n')
        .replace('\u2029', '\n')
        .filter { it == '\n' || it == '\t' || (it >= ' ' && it != '\u007F') }

private fun findRawCut(text: String): CutResult {
    var cut = 0
    var fallback = 0
    var lineStart = 0
    while (lineStart < text.length) {
        val newline = text.indexOf('\n', lineStart)
        val hasNewline = newline >= 0
        val lineEnd = if (hasNewline) newline else text.length
        val line = text.substring(lineStart, lineEnd)
        fallback = cut
        if (line.isBlank()) {
            if (hasNewline && cut == lineStart) cut = newline + 1
            if (!hasNewline) break
            lineStart = newline + 1
            continue
        }
        if (!hasNewline && lineStart > 0) return CutResult(cut, 0)
        val scanStart = contentStartIndex(line)
        if (isRiskyLine(line, scanStart)) return CutResult(fallback, 0)
        cut = scanBoundaries(line, scanStart, line.length, lineStart, hasNewline, cut)
        if (hasNewline) {
            if (!endsWithContinuation(line)) cut = maxOf(cut, newline + 1)
            lineStart = newline + 1
            continue
        }
        val segmentStart = maxOf(cut - lineStart, scanStart)
        val grouped = punctuationFreeCut(line, segmentStart)
        if (grouped > 0) cut = maxOf(cut, lineStart + grouped)
        break
    }
    return CutResult(cut, fallback)
}

private fun contentStartIndex(line: String): Int {
    var i = 0
    while (i < line.length && line[i].isWhitespace()) i++
    var h = i
    var hashes = 0
    while (h < line.length && line[h] == '#') { h++; hashes++ }
    if (hashes in 1..6 && (h == line.length || line[h].isWhitespace())) return h
    if (i + 1 < line.length && (line[i] == '-' || line[i] == '*' || line[i] == '+') && line[i + 1].isWhitespace()) {
        return i + 2
    }
    if (i < line.length && line[i].isDigit()) {
        var p = i
        while (p < line.length && p - i < 9 && line[p].isDigit()) p++
        if (p + 1 < line.length && (line[p] == '.' || line[p] == ')') && line[p + 1].isWhitespace()) {
            return p + 2
        }
    }
    return i
}

private fun isRiskyLine(line: String, scanStart: Int): Boolean {
    if (hasLongDottedRun(line)) return true
    if (prepareSpeech(line).isBlank()) return true
    if (URL_HINT.containsMatchIn(line) || AUTH_WORDS.containsMatchIn(line)) return true
    if (hasCallLike(line)) return true
    if (line.contains("-----") || line.contains("![") || line.contains("\":")) return true
    for (i in scanStart until line.length) {
        val c = line[i]
        if (c in RISKY_CHARS) return true
        if (c == '/' && !isNumericSlash(line, i)) return true
    }
    return false
}

private fun hasCallLike(line: String): Boolean {
    for (i in line.indices) {
        if (line[i] != '(') continue
        var p = i - 1
        var hasStart = false
        while (p >= 0) {
            val c = line[p]
            if (c.isLetterOrDigit() || c == '_' || c == '$' || c == '.') {
                if (c.isLetter() || c == '_' || c == '$') hasStart = true
                p--
            } else {
                break
            }
        }
        if (hasStart) return true
    }
    return false
}

private fun hasLongDottedRun(line: String): Boolean {
    var i = 0
    while (i < line.length) {
        while (i < line.length && line[i].isWhitespace()) i++
        val start = i
        var dots = 0
        while (i < line.length && !line[i].isWhitespace()) {
            if (line[i] == '.') dots++
            i++
        }
        if (i - start > 40 && dots >= 4) return true
    }
    return false
}

private fun isNumericSlash(line: String, index: Int): Boolean {
    if (index <= 0 || index + 1 >= line.length) return false
    return line[index - 1].isDigit() && line[index + 1].isDigit()
}

private fun scanBoundaries(
    line: String,
    scanStart: Int,
    lineEnd: Int,
    lineStart: Int,
    hasNewline: Boolean,
    initialCut: Int
): Int {
    var pos = scanStart.coerceIn(0, line.length)
    var best = initialCut
    val firstGreek = line.indexOfFirst { it in '\u0370'..'\u03FF' }
    while (pos < lineEnd) {
        val greekBefore = firstGreek in 0 until pos
        if (line[pos] !in TERMINATORS && !(line[pos] == ';' && greekBefore)) { pos++; continue }
        var runEnd = pos
        while (runEnd < line.length &&
            (line[runEnd] in TERMINATORS || (line[runEnd] == ';' && greekBefore))
        ) runEnd++
        var closeEnd = runEnd
        while (closeEnd < line.length && line[closeEnd] in CLOSERS) closeEnd++
        val confirmed = (closeEnd < line.length && line[closeEnd].isWhitespace()) ||
            (closeEnd == line.length && hasNewline)
        if (closeEnd <= lineEnd && confirmed && validBoundary(line, pos, runEnd)) {
            val candidate = lineStart + closeEnd
            if (candidate > best) best = candidate
        }
        pos = if (closeEnd > pos) closeEnd else pos + 1
    }
    return best
}

private fun validBoundary(line: String, termStart: Int, termEnd: Int): Boolean {
    val term = line.substring(termStart, termEnd)
    if (term != ".") return true
    var p = termStart - 1
    while (p >= 0 && (line[p].isLetterOrDigit() || line[p] == '.')) p--
    if (termStart - p - 1 > 32) return true
    val token = line.substring(p + 1, termStart).trimStart('.').lowercase(Locale.ROOT)
    return !isAbbreviation(token)
}

private fun isAbbreviation(token: String): Boolean {
    if (token.isEmpty() || token.length > 24) return false
    if (token in ABBREVIATIONS) return true
    if (token.length == 1 && token[0].isLetter()) return true
    return isDottedAbbreviation(token)
}

private fun isDottedAbbreviation(token: String): Boolean {
    if (token.length < 3 || token.length > 12) return false
    val parts = token.split('.')
    if (parts.size < 2) return false
    if (parts.any { it.isEmpty() || it.length > 2 || !it.all { c -> c.isLetter() } }) return false
    return token.substringAfterLast('.') !in TLD_COMPONENTS
}

private fun endsWithContinuation(line: String): Boolean {
    val t = line.trimEnd()
    if (t.isEmpty()) return false
    return when (t.last()) {
        ',', '-', '\u2013', '\u2014' -> true
        else -> false
    }
}

private fun punctuationFreeCut(line: String, start: Int): Int {
    var segStart = start.coerceIn(0, line.length)
    while (segStart < line.length && line[segStart].isWhitespace()) segStart++
    if (line.length - segStart < GROUP_CHARS + GUARD_CHARS) return -1
    val groups = (line.length - GUARD_CHARS - segStart) / GROUP_CHARS
    if (groups <= 0) return -1
    val target = segStart + groups * GROUP_CHARS
    var w = target
    while (w < line.length && !line[w].isWhitespace()) w++
    if (w >= line.length) return -1
    if (trailingTokens(line, w) < 1) return -1
    return w
}

private fun trailingTokens(line: String, from: Int): Int {
    var count = 0
    var i = from
    while (i < line.length && count < 2) {
        while (i < line.length && line[i].isWhitespace()) i++
        if (i >= line.length) break
        count++
        while (i < line.length && !line[i].isWhitespace()) i++
    }
    return count
}

private fun graphemeSafeCut(text: String, cut: Int): Int {
    if (cut <= 0 || cut >= text.length) return cut
    val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
    iterator.setText(text)
    var adjusted = cut
    while (adjusted > 0 && !iterator.isBoundary(adjusted)) adjusted--
    return adjusted
}
