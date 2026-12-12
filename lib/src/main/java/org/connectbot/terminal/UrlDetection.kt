/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

private val TRAILING_DETECTED_URL_PUNCTUATION = setOf('.', ',', ';', ':', '!')

/**
 * True if the character commonly appears in URLs.
 *
 * Quotes are deliberately excluded (#791): prose wraps URLs in `'` and `"`
 * far more often than a URL contains one. RFC 3986 does allow `'` as a
 * sub-delim, but real-world URLs carrying it are rarer than quoted-URL prose;
 * same trade-off the blob detector already makes for `()[]{}`.
 */
internal fun Char.isUrlSafe(): Boolean = isLetterOrDigit() || this in "/:@!$&()*+,;=-._~%?#[]"

internal fun Char.isUrlPrefixDecoration(): Boolean = this in "|│├└┌┬┼`>•●⎿\""

/**
 * True when EVERY column of a row is URL-safe — the signature of a row that a
 * wrapped URL ran straight through, edge to edge, with no room for anything
 * else.
 *
 * This is the one unambiguous continuation signal available when the emitting
 * program hard-wraps at its own width and the emulator therefore records no
 * soft-wrap flag. Prose cannot look like this: [Char.isUrlSafe] excludes the
 * space, so a single space anywhere in the row disqualifies it. That is what
 * makes it safe to keep walking past the row caps, which exist to stop
 * unrelated rows being glued into an invented URL.
 *
 * Deliberately strict — a row one column short does not qualify. The final row
 * of a wrap is padded and so never saturated, which is correct: it is the row
 * that ends the walk.
 */
internal inline fun isSaturatedUrlRow(cols: Int, charAt: (Int) -> Char): Boolean {
    if (cols <= 0) return false
    for (c in 0 until cols) {
        if (!charAt(c).isUrlSafe()) return false
    }
    return true
}

/**
 * True when a row's non-whitespace, non-decoration body is a single unbroken
 * URL-safe run spanning the row within narrow TUI margins (0..4 cols on either
 * side) — e.g. an OAuth URL rendered inside a 1-space-padded TUI box (`cols=49`,
 * URL occupying `1..47`). Any internal space or trailing sentence punctuation
 * disqualifies the row so prose never matches.
 */
internal inline fun isMarginSaturatedUrlRow(cols: Int, charAt: (Int) -> Char): Boolean {
    if (cols < 12) return false
    var first = 0
    while (first < cols) {
        val ch = charAt(first)
        if (ch == '\u0000' || ch.isWhitespace() || ch.isUrlPrefixDecoration()) {
            first++
        } else {
            break
        }
    }
    var last = cols - 1
    while (last >= first) {
        val ch = charAt(last)
        if (ch == '\u0000' || ch.isWhitespace() || ch.isUrlPrefixDecoration()) {
            last--
        } else {
            break
        }
    }
    if (first > last) return false
    if (first > 4 || (cols - 1 - last) > 4) return false
    if (last - first + 1 < (cols - 8).coerceAtLeast(12)) return false
    if (charAt(last) in TRAILING_DETECTED_URL_PUNCTUATION &&
        (first until last).all { charAt(it).isLetter() }
    ) {
        return false
    }
    for (c in first..last) {
        if (!charAt(c).isUrlSafe()) return false
    }
    return true
}

internal fun Char.isAsciiHexDigit(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * Regexes intentionally match URL-ish spans broadly; trim punctuation that is
 * usually prose around a URL rather than part of it.
 */
internal fun String.trimDetectedUrl(): String {
    var end = length
    while (end > 0) {
        val ch = this[end - 1]
        val shouldTrim = ch in TRAILING_DETECTED_URL_PUNCTUATION ||
            (ch == ')' && countOpenLessThanClose(this, end, '(', ')')) ||
            (ch == ']' && countOpenLessThanClose(this, end, '[', ']'))
        if (!shouldTrim) break
        end--
    }
    return substring(0, end)
}

/**
 * Does [run] look like the tail of a URL broken inside a *filename*, rather
 * than the first word of a sentence?
 *
 * A tool that hard-wraps at its own width can break a URL anywhere, including
 * mid-filename, and the continuation then carries none of the `/#?&=` that
 * otherwise marks a row as continuing a URL — `.../cases-recorded/gs-e` +
 * `quilibrium.html, flux surfaces and all.` being the case that prompted this.
 * A trailing extension is the one signal left: prose does not begin with a
 * bare `word.ext` token often, and `i think this is prose` has nothing that
 * resembles one.
 *
 * Deliberately narrow — two to four *letters* after the final dot. That takes
 * `.html`, `.php`, `.md` and rejects version numbers like `1.2.3`, initials,
 * and a sentence ending in a full stop.
 */
internal fun looksLikeWrappedFileTail(run: String): Boolean {
    val trimmed = run.trimDetectedUrl()
    val dot = trimmed.lastIndexOf('.')
    if (dot <= 0 || dot == trimmed.lastIndex) return false
    val extension = trimmed.substring(dot + 1)
    return extension.length in 2..4 && extension.all { it.isLetter() }
}

private fun countOpenLessThanClose(s: String, end: Int, openChar: Char, closeChar: Char): Boolean {
    var openCount = 0
    var closeCount = 0
    for (i in 0 until end) {
        if (s[i] == openChar) {
            openCount++
        } else if (s[i] == closeChar) {
            closeCount++
        }
    }
    return openCount < closeCount
}
