package com.smithofbits.voxsmith.speech

private const val MAX_INLINE_TERM = 40
private const val MAX_NATURAL_RUN = 80
private const val THINK_NAMES = "think|thinking|thought|reasoning|analysis"

private val HIDDEN_THINK = Regex("""(?is)<($THINK_NAMES)(?:\s[^>]*)?>.*?(?:</\1\s*>|\z)""")
private val HIDDEN_LEFTOVER = Regex("""(?i)</?(?:$THINK_NAMES)(?:\s[^>]*)?>""")
private val HTML_NOISE = Regex("""(?s)<!--.*?(?:-->|\z)|<(script|style|table)\b[^>]*>.*?(?:</\1\s*>|\z)""", RegexOption.IGNORE_CASE)
private val PEM_BLOCK = Regex("""(?is)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?(?:-----END [A-Z ]*PRIVATE KEY-----|\z)""")
private val IMAGE = Regex("""!\[[^\]\n]{0,300}\]\([^)\n]{0,16000}\)""")
private val LINK = Regex("""\[([^\]\n]{1,300})\]\([^)\n]{0,16000}\)""")
private val REF_LINK = Regex("""\[([^\]\n]{1,300})\]\[[^\]\n]{0,128}\]""")
private val SPECIAL_ANGLE = Regex("""(?i)<\|[^|>\n]{0,80}\|>|</?(?:s|pad|unk|mask|bos|eos|im_start|im_end|endoftext|eot_id)>|<<SYS>>|<</SYS>>""")
private val AUTOLINK = Regex("""(?i)<(?:(?:https?|ftp|mailto):[^>\s]+|www\.[^>\s]+|[^<>\s@]+@[^<>\s]+)>""")
private val HTML_TAG = Regex("""</?[A-Za-z][^>\n]{0,300}>""")
private val MODEL_BRACKET = Regex("""(?i)\[(?:cls|sep|pad|unk|mask|inst|/inst|s|/s|bos|eos|eot|sos)\]""")
private val URL = Regex("""(?i)(?:(?:(?:https?|ftp|file|wss?)://|www\.|mailto:)[^\s<>"'`]+|(?<![@\w.-])(?:[a-z0-9-]{1,63}\.){1,5}(?:com|org|net|io|dev|ai|app|co|gr|uk|de|edu|gov|info)\b(?:/[^\s<>"'`]*)?(?![\w-]))""")
private val SECRET_ASSIGNMENT_MARKER = Regex(
    """(?i)(?:"|')?\b(?:authorization|proxy-authorization|x-api-key|x-auth-token|api[\s_-]?key|access[\s_-]?token|refresh[\s_-]?token|client[\s_-]?secret|private[\s_-]?key|password|passwd|passphrase|secret|token|bearer|cookie|set-cookie)\b(?:"|')?\s*(?::|=)\s*"""
)
private val KNOWN_TOKENS = Regex(
    """(?i)\b(?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{4,}|gh[pousr]_[A-Za-z0-9_]{4,}|github_pat_[A-Za-z0-9_]{4,}|glpat-[A-Za-z0-9_-]{4,}|xox[baprs]-[A-Za-z0-9-]{4,}|AIza[A-Za-z0-9_-]{8,}|AKIA[A-Z0-9]{8,}|eyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_=-]{4,})"""
)
private val SPOKEN_SECRET_MARKER = Regex(
    """(?i)\b(?:"|')?(?:password|passwd|passphrase|api[\s_-]?key|access[\s_-]?token|refresh[\s_-]?token|client[\s_-]?secret|private[\s_-]?key|secret|token)\b(?:"|')?\s+is\s+"""
)
private val AUTH_SCHEMES = listOf("bearer", "basic", "digest")
private val BEARER = Regex("""(?i)\bbearer\s+(?!(?:of|the|a|an|to|for|with|and|or)\b)[^\s,;]{3,}""")
private val BASIC = Regex("""(?i:basic)\s+(?=[A-Za-z0-9+/=]{8,})(?=[A-Za-z0-9+/=]*[A-Z0-9+/=])[A-Za-z0-9+/=]{8,}""")
private val EMPHASIS = Regex("""\*\*|__|~~|\*""")
private val EDGE_UNDERSCORE = Regex("""(?<![A-Za-z0-9\u0370-\u03FF])_|_(?![A-Za-z0-9\u0370-\u03FF])""")
private val EMPTY_PAIRS = Regex("""\(\)|\[\]|\{\}|""|''""")
private val LOG_PREFIX = Regex("""^(?:\[?\d{4}-\d{2}-\d{2}|\d{2}:\d{2}:\d{2}\b|(?:INFO|WARN|WARNING|ERROR|DEBUG|TRACE|FATAL)\b)""")
private val EXCEPTION_LINE = Regex("""^[A-Za-z_][\w.$]*(?:Error|Exception|Warning):""")
private val ENV_ASSIGN = Regex("""^[A-Za-z_][A-Za-z0-9_]*\s*=""")
private val CALL_SHAPE = Regex("""(?<![A-Za-z0-9_$.])[A-Za-z_$][A-Za-z0-9_$]{0,32}(?:\.[A-Za-z_$][A-Za-z0-9_$]{0,32}){0,3}\([^()\n]{0,120}\)""")
private val ANNOTATION_LINE = Regex("""^@[A-Za-z_]""")
private val SHELL_COMMANDS = setOf(
    "apt", "apt-get", "bash", "brew", "cat", "cd", "chmod", "chown", "cp", "curl", "docker", "echo",
    "export", "git", "grep", "helm", "kubectl", "ls", "make", "mkdir", "mv", "npx", "npm", "pip",
    "pip3", "pnpm", "python", "python3", "rm", "rsync", "scp", "sh", "ssh", "sudo", "systemctl",
    "terraform", "wget", "yarn", "zsh",
)

fun prepareSpeech(text: String): String {
    if (text.isEmpty()) return ""
    var input = normalizeInput(text)
    if (input.isBlank()) return ""
    input = HIDDEN_THINK.replace(input, " ")
    input = HIDDEN_LEFTOVER.replace(input, " ")
    input = HTML_NOISE.replace(input, " ")
    input = PEM_BLOCK.replace(input, " ")

    val lines = removeTables(removeFencedCode(input.split('\n')))
    val spoken = ArrayList<String>()
    var i = 0
    while (i < lines.size) {
        val raw = lines[i]
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            i++
            continue
        }
        if (looksLikeJsonBlockStart(trimmed)) {
            i = skipJsonBlock(lines, i)
            continue
        }
        if (isStructuralTechnicalLine(trimmed)) {
            i++
            continue
        }
        val heading = parseAtxHeading(raw)
        val listItem = if (heading == null) parseListItem(raw) else null
        val content = (heading ?: listItem ?: raw).trim()
        if (content.isNotEmpty() && !isStructuralTechnicalLine(content)) {
            val clean = cleanSpeech(sanitizeInline(content))
            if (clean.isNotEmpty() && !looksCodey(clean)) spoken.add(clean)
        }
        i++
    }
    return spoken.joinToString("\n")
}

private fun normalizeInput(text: String): String =
    text.replace("\r\n", "\n").replace('\r', '\n')
        .replace("\uFEFF", "").replace('\u2028', '\n').replace('\u2029', '\n')
        .filter { it == '\n' || it == '\t' || (it >= ' ' && it != '\u007F') }

private fun removeFencedCode(lines: List<String>): List<String> {
    val out = ArrayList<String>(lines.size)
    var i = 0
    while (i < lines.size) {
        val t = lines[i].trimStart()
        val marker = t.firstOrNull()
        var n = 0
        if (marker == '`' || marker == '~') while (n < t.length && t[n] == marker) n++
        if (n < 3) {
            out.add(lines[i++])
            continue
        }
        i++
        while (i < lines.size) {
            val q = lines[i].trim()
            var m = 0
            while (m < q.length && q[m] == marker) m++
            if (m >= n && q.substring(m).isBlank()) { i++; break }
            i++
        }
    }
    return out
}

private fun removeTables(lines: List<String>): List<String> {
    val out = ArrayList<String>(lines.size)
    var i = 0
    while (i < lines.size) {
        val t = lines[i].trim()
        if (t.contains('|') && i + 1 < lines.size && isTableDelimiter(lines[i + 1])) {
            i += 2
            while (i < lines.size && lines[i].contains('|')) i++
        } else if ((t.length >= 3 && t.startsWith("|") && t.endsWith("|")) || isTableDelimiter(t)) i++
        else out.add(lines[i++])
    }
    return out
}

private fun isTableDelimiter(line: String): Boolean {
    val t = line.trim()
    if (!t.contains('|')) return false
    val body = t.removePrefix("|").removeSuffix("|")
    if (body.isEmpty()) return false
    return body.split('|').all { cell ->
        val c = cell.trim().removePrefix(":").removeSuffix(":")
        c.isNotEmpty() && c.all { it == '-' }
    }
}

private fun parseAtxHeading(line: String): String? {
    val t = line.trimStart()
    var n = 0
    while (n < t.length && t[n] == '#') n++
    if (n == 0 || n > 6 || (n < t.length && !t[n].isWhitespace())) return null
    return t.substring(n).trim().trim('#').trim()
}

private fun parseListItem(line: String): String? {
    val t = line.trimStart()
    if (t.length < 2) return null
    if (t[0] == '-' || t[0] == '*' || t[0] == '+') {
        return if (t[1].isWhitespace()) t.substring(2).trimStart() else null
    }
    if (!t[0].isDigit()) return null
    var p = 0
    while (p < t.length && p < 9 && t[p].isDigit()) p++
    val ok = p + 1 < t.length && (t[p] == '.' || t[p] == ')') && t[p + 1].isWhitespace()
    return if (ok) t.substring(p + 2).trimStart() else null
}

private fun looksLikeJsonBlockStart(t: String): Boolean {
    if (t.startsWith("{")) {
        return t == "{" || t == "{}" || t.startsWith("{\"") || t.startsWith("{'") ||
            ((t.contains('"') || t.contains('\'')) && t.contains(':'))
    }
    if (!t.startsWith("[")) return false
    return t == "[" || t == "[]" || t.startsWith("[{") || t.startsWith("[[") ||
        t.startsWith("[\"") || t.startsWith("['") || (t.contains(',') && t.contains(']'))
}

private fun skipJsonBlock(lines: List<String>, start: Int): Int {
    var depth = 0
    var seen = false
    var inString = false
    var quote = '"'
    var escaped = false
    var i = start
    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) return if (depth > 0) i else i + 1
        for (c in line) {
            if (inString) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) inString = false
            } else when (c) {
                '"', '\'' -> { inString = true; quote = c }
                '{', '[' -> { depth++; seen = true }
                '}', ']' -> if (seen) { depth--; if (depth <= 0) return i + 1 }
            }
        }
        i++
    }
    return i
}

private fun isShellCommand(t: String): Boolean {
    if (t.startsWith("$ ") || t == "$" || t.startsWith(">>> ") || t.startsWith("PS>")) return true
    if (t.startsWith("PS ") && t.indexOf('>') in 0 until 32) return true
    if (t.length >= 3 && t[0].isLetter() && t[1] == ':' && (t[2] == '\\' || t[2] == '/') &&
        t.indexOf('>') in 0 until 48
    ) return true
    val prompt = t.substringBefore(' ')
    if (prompt.contains('@') && (prompt.endsWith("$") || prompt.endsWith("#"))) return true
    if (t.startsWith("./") || t.startsWith("../")) return true
    val split = t.indexOfAny(charArrayOf(' ', '\t'))
    val first = (if (split < 0) t else t.substring(0, split)).lowercase()
    if (first !in SHELL_COMMANDS) return false
    if (first == "sudo") return true
    val rest = if (split < 0) "" else t.substring(split).trim()
    if (rest.isEmpty()) return first in setOf("pwd", "ls", "whoami")
    if (rest.any { it == '|' || it == '>' || it == '<' || it == '=' } || rest.contains("$(")) return true
    for (token in rest.split(' ', '\t')) {
        val x = token.trim('(', ')', '[', ']', '"', '\'', ',', '.')
        if ((x.startsWith("-") && x.length > 1) || x.startsWith("/") || x.startsWith("./") ||
            x.startsWith("~/") || x.contains("/") || x.contains("://") ||
            (x.contains('.') && x.substringAfterLast('.').length in 1..5)) return true
    }
    val endsSentence = rest.endsWith(".") || rest.endsWith("!") || rest.endsWith("?")
    return !endsSentence && rest.split(' ', '\t').size <= 4
}

private fun isStructuralTechnicalLine(t: String): Boolean {
    if (t.isEmpty()) return false
    if (isShellCommand(t) || LOG_PREFIX.containsMatchIn(t) || EXCEPTION_LINE.containsMatchIn(t) ||
        ENV_ASSIGN.containsMatchIn(t) || ANNOTATION_LINE.containsMatchIn(t)) return true
    if (t.startsWith("Traceback ") || t.startsWith("File \"") || t.startsWith("Caused by:") ||
        t.startsWith("Exception ") || t.startsWith("diff --") || t.startsWith("@@ ") ||
        t.startsWith("--- a/") || t.startsWith("+++ b/") ||
        (t.startsWith("at ") && t.contains('(') && t.contains('.')) ||
        (t.startsWith("\"") && t.contains("\":")) || t.startsWith("{") || t.startsWith("}") ||
        (t.startsWith("[") && (t.startsWith("[{") || t.startsWith("[[") ||
            t.startsWith("[\"") || t.startsWith("['") || t == "["))) return true
    if (t.startsWith("<") && t.contains('>') &&
        (t.count { it == '<' } >= 2 || t.startsWith("<?") || t.startsWith("<!"))) return true
    return false
}

private fun looksCodey(t: String): Boolean {
    var hard = 0
    var nonSpace = 0
    for (c in t) {
        if (!c.isWhitespace()) {
            nonSpace++
            if (c in "[]()=<>|&$/\\*+^~") hard++
        }
    }
    if (t.any { it == '{' || it == '}' } || listOf("=>", "::", ":=", "->", "&&", "||", "==", "!=").any { t.contains(it) }) return true
    if (t.startsWith("//") || t.startsWith("/*") || t.startsWith("#!") || t.startsWith("#include")) return true
    if ((t.endsWith(";") && t.none { it in '\u0370'..'\u03FF' }) || t.endsWith("{") || t.endsWith("}")) return true
    if (CALL_SHAPE.containsMatchIn(t)) return true
    if (t.contains('=') && !t.endsWith(".") && !t.endsWith("!") && !t.endsWith("?") && !t.contains(". ")) return true
    return hard >= 4 && hard * 100 >= nonSpace * 30
}

private fun sanitizeInline(text: String): String {
    var s = IMAGE.replace(text, " ")
    s = LINK.replace(s, " $1 ")
    s = REF_LINK.replace(s, " $1 ")
    s = stripCodeSpans(s)
    s = SPECIAL_ANGLE.replace(s, " ")
    s = AUTOLINK.replace(s, " ")
    s = HTML_TAG.replace(s, " ")
    s = MODEL_BRACKET.replace(s, " ")
    s = stripUrls(s)
    s = stripSecrets(s)
    s = EMPHASIS.replace(s, "")
    s = EDGE_UNDERSCORE.replace(s, "")
    return stripLongOpaqueRuns(s)
}

private fun stripLongOpaqueRuns(text: String): String {
    var out: StringBuilder? = null
    var i = 0
    while (i < text.length) {
        if (text[i].isWhitespace()) {
            val builder = out
            if (builder != null) builder.append(text[i])
            i++
            continue
        }
        var j = i + 1
        while (j < text.length && !text[j].isWhitespace()) j++
        val opaque = j - i > MAX_NATURAL_RUN && isOpaqueLongRun(text, i, j)
        if (opaque) {
            var builder = out
            if (builder == null) {
                builder = StringBuilder(text.length)
                builder.append(text, 0, i)
                out = builder
            }
            builder.append(' ')
        } else {
            val builder = out
            if (builder != null) builder.append(text, i, j)
        }
        i = j
    }
    return out?.toString() ?: text
}

private fun isOpaqueLongRun(text: String, start: Int, end: Int): Boolean {
    var from = start
    var to = end
    while (from < to && isOuterPunctuation(text[from])) from++
    while (to > from && isOuterPunctuation(text[to - 1])) to--
    if (from >= to) return true
    val first = text[from]
    val otherIndex = (from + 1 until to).firstOrNull { text[it] != first }
    if (otherIndex == null) return first.code < 128
    val second = text[otherIndex]
    if ((from until to).all { text[it] == first || text[it] == second } &&
        first.isLetterOrDigit() != second.isLetterOrDigit()
    ) return true
    var hex = true
    var base64 = true
    var flags = 0
    for (i in from until to) {
        val c = text[i]
        if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') hex = false
        if (c !in 'A'..'Z' && c !in 'a'..'z' && c !in '0'..'9' && c != '+' && c != '/' && c != '=') base64 = false
        if (c in '0'..'9') flags = flags or 1
        if (c in 'A'..'Z') flags = flags or 2
        if (c in 'a'..'z') flags = flags or 4
        if (c == '+' || c == '/' || c == '=') flags = flags or 8
        if (c in "{}[]()<>|=_\\/;+*&$`") return true
    }
    return (hex && (flags and 1) != 0) ||
        (base64 && ((flags and 8) != 0 || ((flags and 1) != 0 && (flags and 2) != 0 && (flags and 4) != 0)))
}

private fun isOuterPunctuation(c: Char): Boolean =
    c in ".,!?;:\u037E\u0387\u2026\"'“”‘’«»()[]{}–—"

private fun stripCodeSpans(text: String): String {
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (text[i] != '`') { out.append(text[i++]); continue }
        var n = 1
        while (i + n < text.length && text[i + n] == '`') n++
        val close = text.indexOf("`".repeat(n), i + n)
        if (close < 0) break
        val raw = text.substring(i + n, close).trim()
        out.append(if (n < 3) shortInlineTerm(raw) ?: " " else " ")
        i = close + n
    }
    return out.toString()
}

private fun shortInlineTerm(raw: String): String? {
    if (raw.isEmpty() || raw.length > MAX_INLINE_TERM || raw.startsWith("/") ||
        raw.startsWith("./") || raw.startsWith("~/") || raw.contains('\\') ||
        raw.contains("://") || raw.startsWith("www.") || stripSecrets(raw).trim() != raw ||
        isShellCommand(raw)
    ) {
        return null
    }
    var spaces = 0
    var word = false
    for (c in raw) {
        when {
            c.isLetterOrDigit() -> word = true
            c == ' ' -> spaces++
            c == '_' || c == '-' || c == '.' || c == '+' || c == '#' || c == '\'' -> Unit
            else -> return null
        }
    }
    return if (word && spaces <= 3) raw else null
}

private fun stripUrls(text: String): String = URL.replace(text) { m ->
    var end = m.value.length
    while (end > 0 && m.value[end - 1] in ".,;:!?)]}") end--
    " " + m.value.substring(end)
}

private fun stripSecrets(text: String): String {
    var s = PEM_BLOCK.replace(text, " ")
    s = redactSecretMatches(s, SECRET_ASSIGNMENT_MARKER, spoken = false)
    s = redactSecretMatches(s, SPOKEN_SECRET_MARKER, spoken = true)
    s = KNOWN_TOKENS.replace(s, " ")
    s = BEARER.replace(s, " ")
    return BASIC.replace(s, " ")
}

private data class SecretValue(
    val start: Int,
    val end: Int,
    val quoted: Boolean = false,
    val incompleteQuote: Boolean = false,
)

private fun redactSecretMatches(
    text: String,
    marker: Regex,
    spoken: Boolean,
): String {
    var out: StringBuilder? = null
    var cursor = 0
    var search = 0
    while (search < text.length) {
        val match = marker.find(text, search) ?: break
        val markerEnd = match.range.last + 1
        var value = readSecretValue(text, markerEnd)
        if (!spoken) {
            val afterScheme = authSchemeEnd(text, markerEnd)
            if (afterScheme > markerEnd) {
                val schemeValue = readSecretValue(text, afterScheme)
                if (schemeValue != null) value = schemeValue
            }
        }
        if (value == null) {
            search = markerEnd
            continue
        }
        val keep = spoken && !value.incompleteQuote && !shouldDropSpokenSecret(text, value)
        if (keep) {
            search = value.end
            continue
        }
        var builder = out
        if (builder == null) {
            builder = StringBuilder(text.length)
            out = builder
        }
        builder.append(text, cursor, match.range.first)
        builder.append(' ')
        cursor = value.end
        search = value.end
    }
    val builder = out ?: return text
    builder.append(text, cursor, text.length)
    return builder.toString()
}

private fun authSchemeEnd(text: String, start: Int): Int {
    for (scheme in AUTH_SCHEMES) {
        if (!text.regionMatches(start, scheme, 0, scheme.length, ignoreCase = true)) continue
        var i = start + scheme.length
        if (i >= text.length || !text[i].isWhitespace()) continue
        while (i < text.length && text[i].isWhitespace()) i++
        return i
    }
    return start
}

private fun readSecretValue(text: String, start: Int): SecretValue? {
    if (start >= text.length) return null
    val first = text[start]
    if (first == '"' || first == '\'') {
        var i = start + 1
        while (i < text.length) {
            val c = text[i]
            if (c == '\r' || c == '\n') {
                return SecretValue(start, i, quoted = true, incompleteQuote = true)
            }
            if (c == '\\') {
                i += if (i + 1 < text.length && text[i + 1] != '\r' && text[i + 1] != '\n') 2 else 1
                continue
            }
            if (c == first) return SecretValue(start, i + 1, quoted = true)
            i++
        }
        return SecretValue(start, text.length, quoted = true, incompleteQuote = true)
    }
    if (first.isWhitespace() || first == ',' || first == ';') return null
    var i = start + 1
    while (i < text.length) {
        val c = text[i]
        if (c.isWhitespace() || c == ',' || c == ';') break
        i++
    }
    return SecretValue(start, i)
}

private fun shouldDropSpokenSecret(text: String, value: SecretValue): Boolean {
    val raw = text.substring(value.start, value.end)
    if (looksSpokenSecret(raw)) return true
    if (!value.quoted) return false
    val inner = raw.substring(1, raw.length - 1).trim()
    return inner.any { it.isWhitespace() }
}

private fun looksSpokenSecret(value: String): Boolean {
    val v = value.trim().trim('"', '\'').trimEnd('.', '!', '?', ',', ';', ':')
    if (v.length < 4 || v.lowercase() in setOf(
            "required", "optional", "missing", "invalid", "correct", "incorrect", "strong", "weak",
            "changed", "updated", "stored", "encrypted", "protected", "configured", "accepted",
            "rejected", "unknown", "empty", "blank", "valid", "secure", "safe", "hidden", "redacted",
            "needed", "reset", "expired", "disabled", "enabled", "case", "sensitive", "out", "kindness"
        )
    ) return false
    if (v.any { it.isDigit() } || v.any { it in "_-./@+=!$#%^&*" }) return true
    return (v.any { it in 'A'..'Z' } && v.any { it in 'a'..'z' }) || v.length >= 12
}

private fun cleanSpeech(text: String): String {
    var s = normalizeSpacing(text)
    repeat(4) {
        val before = s
        s = EMPTY_PAIRS.replace(s, "")
        if (s == before) return@repeat
    }
    s = normalizeSpacing(s).trimStart { it == ',' || it == ';' || it == ':' || it == '!' || it == '?' || it == '.' }
    s = normalizeSpacing(s)
    return if (s.any { it.isLetterOrDigit() }) s else ""
}

private fun normalizeSpacing(text: String): String {
    val out = StringBuilder(text.length)
    var space = false
    for (c in text) {
        if (c.isWhitespace()) {
            space = true
            continue
        }
        if (space && out.isNotEmpty() && out.last() !in "([{" && c !in ".,;:!?)]}%") out.append(' ')
        out.append(c)
        space = false
    }
    return out.toString().trim()
}
