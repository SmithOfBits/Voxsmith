package com.smithofbits.voxsmith.speech

private const val MAX_INPUT_CHARS = 32_768
private const val MAX_SPEECH_CHARS = 1_200
private const val MAX_INLINE_TERM = 40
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
private val SECRET_ASSIGNMENT = Regex(
    """(?i)(?:"|')?\b(?:authorization|proxy-authorization|x-api-key|x-auth-token|api[\s_-]?key|access[\s_-]?token|refresh[\s_-]?token|client[\s_-]?secret|private[\s_-]?key|password|passwd|passphrase|secret|token|bearer|cookie|set-cookie)\b(?:"|')?\s*(?::|=)\s*(?:(?:bearer|basic|digest)\s+)?(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s,;]+)"""
)
private val KNOWN_TOKENS = Regex(
    """(?i)\b(?:sk-(?:proj-|ant-)?[A-Za-z0-9_-]{4,}|gh[pousr]_[A-Za-z0-9_]{4,}|github_pat_[A-Za-z0-9_]{4,}|glpat-[A-Za-z0-9_-]{4,}|xox[baprs]-[A-Za-z0-9-]{4,}|AIza[A-Za-z0-9_-]{8,}|AKIA[A-Z0-9]{8,}|eyJ[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_=-]{4,})"""
)
private val SPOKEN_SECRET = Regex(
    """(?i)\b(?:"|')?(?:password|passwd|passphrase|api[\s_-]?key|access[\s_-]?token|refresh[\s_-]?token|client[\s_-]?secret|private[\s_-]?key|secret|token)\b(?:"|')?\s+is\s+("[^"\r\n]*"|'[^'\r\n]*'|[^\s,;]+)"""
)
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
    var input = boundedInput(text)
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
    return if (spoken.isEmpty()) "" else limitSpeech(spoken.joinToString("\n"))
}

private fun boundedInput(text: String): String =
    text.substring(0, minOf(text.length, MAX_INPUT_CHARS)).replace("\r\n", "\n").replace('\r', '\n')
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
    var run = 0
    var maxRun = 0
    var hard = 0
    var nonSpace = 0
    for (c in t) {
        if (c.isWhitespace()) run = 0 else {
            run++; if (run > maxRun) maxRun = run; nonSpace++
            if (c in "[]()=<>|&$/\\*+^~") hard++
        }
    }
    if (maxRun > 80) return true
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
    return EDGE_UNDERSCORE.replace(s, "")
}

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
    s = KNOWN_TOKENS.replace(s, " ")
    s = SECRET_ASSIGNMENT.replace(s, " ")
    s = SPOKEN_SECRET.replace(s) { m -> if (looksSpokenSecret(m.groupValues[1])) " " else m.value }
    s = BEARER.replace(s, " ")
    return BASIC.replace(s, " ")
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

private fun limitSpeech(text: String): String {
    val t = text.trim()
    if (t.length <= MAX_SPEECH_CHARS) return t
    val sentenceEnd = lastSentenceEnd(t, MAX_SPEECH_CHARS)
    if (sentenceEnd > 0) return t.substring(0, sentenceEnd).trimEnd()
    val budget = MAX_SPEECH_CHARS - 1
    val limit = minOf(budget, t.length)
    val head = t.substring(0, limit)
    var cut = head.lastIndexOf('\n')
    if (cut <= 0) cut = head.indexOfLast { it in ",;:\u2014\u2013" }
    if (cut <= 0) cut = head.indexOfLast { it.isWhitespace() }
    if (cut <= 0) cut = limit
    var base = t.substring(0, cut).trimEnd().trimEnd(',', ';', ':', '-', '\u2014', '\u2013')
    if (base.isEmpty()) return ""
    if (base.last() in ".!?\u2026") return base
    if (base.length > budget) {
        var end = minOf(budget, base.length)
        if (base[end - 1] in '\uD800'..'\uDBFF') end--
        base = base.substring(0, end).trimEnd()
    }
    return base + "\u2026"
}

private fun lastSentenceEnd(t: String, limit: Int): Int {
    for (i in minOf(limit, t.length) - 1 downTo 0) {
        val c = t[i]
        if (c != '.' && c != '!' && c != '?' && c != '\u2026' &&
            !(c == ';' && i > 0 && t[i - 1] in '\u0370'..'\u03FF')
        ) {
            continue
        }
        var end = i + 1
        while (end < t.length && end < limit && t[end] in "\"')]}") end++
        if (end >= t.length || t[end].isWhitespace()) return end
    }
    return -1
}
