package com.smithofbits.voxsmith.speech

import java.text.BreakIterator
import java.util.Locale

private const val SENTENCE_TERMINATORS = ".!?;\u2026\u037E\u0387"
private const val CLOSING_MARKS = "\"')]}»›”’"

/**
 * Lazily splits [text] into nonblank chunks of at most [maxChars] UTF-16 code units.
 *
 * Concatenating the chunks in order reproduces [text] exactly when separators can fit.
 * Whitespace-only input produces no chunks; excess whitespace that cannot attach to a
 * nonblank chunk is skipped. Boundaries prefer line/list and English/Greek sentence endings
 * (including closing quotes), then whitespace, then a grapheme-safe split.
 */
internal fun speechChunks(text: String, maxChars: Int): Sequence<String> {
    require(maxChars > 0) { "maxChars must be positive" }
    if (text.isEmpty()) return emptySequence()
    return sequence {
        val lastContent = text.indexOfLast { !it.isWhitespace() }
        if (lastContent >= 0) {
            val breakIterator = BreakIterator.getCharacterInstance(Locale.ROOT)
            var start = 0
            while (start < text.length) {
                if (text.length - start <= maxChars) {
                    val tail = text.substring(start)
                    if (tail.isNotBlank()) yield(tail)
                    break
                }
                val windowEnd = start + maxChars
                var cut = chooseChunkEnd(text, start, windowEnd, lastContent)
                if (cut <= start) {
                    val preferredLimit = minOf(windowEnd, lastContent)
                    if (preferredLimit > start) {
                        val grapheme = graphemeCut(text, start, preferredLimit, breakIterator)
                        if (grapheme > start && hasContent(text, start, grapheme)) cut = grapheme
                    }
                }
                if (cut <= start) {
                    val codePoint = codePointSafeCut(text, start, windowEnd)
                    if (codePoint > start && hasContent(text, start, codePoint)) cut = codePoint
                }
                if (cut > start) {
                    yield(text.substring(start, cut))
                    start = cut
                    continue
                }
                val nextContent = nextContentIndex(text, start)
                if (nextContent < 0) {
                    start = text.length
                    continue
                }
                val cpSize = Character.charCount(text.codePointAt(nextContent))
                if (cpSize > maxChars) {
                    throw IllegalArgumentException(
                        "maxChars=$maxChars cannot fit code point at index $nextContent"
                    )
                }
                if (nextContent == start) {
                    yield(text.substring(start, start + cpSize))
                    start += cpSize
                } else {
                    val newStart = if (text.length - nextContent <= maxChars) {
                        text.length - maxChars
                    } else {
                        nextContent + cpSize - maxChars
                    }
                    start = maxOf(start + 1, newStart)
                }
            }
        }
    }
}

private fun chooseChunkEnd(text: String, start: Int, windowEnd: Int, lastContent: Int): Int {
    var strongEnd = -1
    var whitespaceEnd = -1
    var sawContent = false
    var i = start
    while (i < windowEnd) {
        val c = text[i]
        if (c.isWhitespace()) {
            var j = i + 1
            var lineBreak = isLineBreak(c)
            while (j < windowEnd && text[j].isWhitespace()) {
                if (isLineBreak(text[j])) lineBreak = true
                j++
            }
            if (sawContent && j <= lastContent) {
                whitespaceEnd = j
                if (lineBreak) strongEnd = j
            }
            i = j
            continue
        }
        sawContent = true
        if (c in SENTENCE_TERMINATORS) {
            var j = i + 1
            while (j < windowEnd && (text[j] in SENTENCE_TERMINATORS || text[j] in CLOSING_MARKS)) j++
            val boundary = j == text.length || text[j].isWhitespace()
            if (boundary) {
                var k = j
                while (k < windowEnd && text[k].isWhitespace()) k++
                if (k <= lastContent) strongEnd = k
                i = k
            } else {
                i = j
            }
            continue
        }
        i++
    }
    return when {
        strongEnd > start -> strongEnd
        whitespaceEnd > start -> whitespaceEnd
        else -> start
    }
}

private fun graphemeCut(text: String, start: Int, limit: Int, iterator: BreakIterator): Int {
    if (limit <= start) return start
    var probeEnd = if (limit >= text.length - 2) text.length else limit + 2
    if (probeEnd < text.length &&
        Character.isHighSurrogate(text[probeEnd - 1]) &&
        Character.isLowSurrogate(text[probeEnd])
    ) {
        probeEnd++
    }
    iterator.setText(text.substring(start, probeEnd))
    val boundary = iterator.preceding(limit - start + 1)
    if (boundary == BreakIterator.DONE || boundary <= 0) return start
    val cut = start + boundary
    return if (cut > limit) start else cut
}

private fun codePointSafeCut(text: String, start: Int, limit: Int): Int {
    var cut = minOf(limit, text.length)
    if (cut > start && cut < text.length &&
        Character.isHighSurrogate(text[cut - 1]) &&
        Character.isLowSurrogate(text[cut])
    ) {
        cut--
    }
    return if (cut > start) cut else start
}

private fun hasContent(text: String, start: Int, end: Int): Boolean {
    for (i in start until end) {
        if (!text[i].isWhitespace()) return true
    }
    return false
}

private fun nextContentIndex(text: String, start: Int): Int {
    var i = start
    while (i < text.length && text[i].isWhitespace()) i++
    return if (i < text.length) i else -1
}

private fun isLineBreak(c: Char): Boolean =
    c == '\n' || c == '\r' || c == '\u2028' || c == '\u2029' || c == '\u000B' || c == '\u000C'
