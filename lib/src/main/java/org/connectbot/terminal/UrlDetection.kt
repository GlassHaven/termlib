/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import kotlin.math.abs

private val TRAILING_DETECTED_URL_PUNCTUATION = setOf('.', ',', ';', ':', '!')

/** Pure horizontal box-drawing strokes: no vertical arm. */
private const val BOX_HORIZONTALS = "─━═╌╍┄┅┈┉╴╶╸╺╼╾"

/** Block-element strokes used for pane scrollbars (e.g. herdr). */
private const val BLOCK_VERTICAL_STROKES = "▏▕▐▌"

/**
 * Regex matching TUI scrollbox truncation / pagination indicators immediately below a
 * viewport-clipped block, e.g. `(1-20 of 30 lines)`, `[20/30]`, `more lines`, or `…`.
 */
private val TUI_CLIP_INDICATOR_REGEX = Regex(
    """\(\d+\s*-\s*\d+\s+of\s+\d+\b|\b\d+\s+more\s+lines?\b""",
    RegexOption.IGNORE_CASE,
)

/**
 * True if the character commonly appears in URLs.
 *
 * Quotes are deliberately excluded (#791): prose wraps URLs in `'` and `"`
 * far more often than a URL contains one. RFC 3986 does allow `'` as a
 * sub-delim, but real-world URLs carrying it are rarer than quoted-URL prose;
 * balanced `()` and `[]` are allowed and any unmatched trailing `)` or `]`
 * from surrounding prose (`Bash(curl https://...)`, `[label](https://...)`)
 * is stripped by [trimDetectedUrl].
 */
internal fun Char.isUrlSafe(): Boolean = isLetterOrDigit() || this in "/:@!$&()*+,;=-._~%?#[]"

internal fun Char.isUrlPrefixDecoration(): Boolean = this in "|│├└┌┬┼`>•●⎿\""

internal fun Char.isBlankOrNul(): Boolean = this == '\u0000' || isWhitespace()

/**
 * True when [this] can form a vertical pane, box, or table column boundary when repeated
 * across adjacent rows. Quotes, parentheses, brackets, and prose punctuation are excluded
 * so aligned code/JSON literals on adjacent rows never masquerade as box borders.
 */
internal fun Char.isVerticalFrameBorder(): Boolean = this == '|' ||
    this == '+' ||
    this in BLOCK_VERTICAL_STROKES ||
    (code in 0x2500..0x257F && this !in BOX_HORIZONTALS)

/**
 * True when EVERY column of a row is URL-safe — the signature of a row that a
 * wrapped URL ran straight through, edge to edge, with no room for anything
 * else.
 */
internal inline fun isSaturatedUrlRow(cols: Int, charAt: (Int) -> Char): Boolean {
    if (cols <= 0) return false
    for (c in 0 until cols) {
        if (!charAt(c).isUrlSafe()) return false
    }
    return true
}

/**
 * True when a row's non-whitespace, non-decoration body within `[frameLeft, frameRight)`
 * is a single unbroken URL-safe run spanning a wide block. Any internal space or
 * sentence-punctuated pure-word line disqualifies the row so prose never matches.
 */
internal inline fun isFrameSaturatedUrlRow(
    frameLeft: Int,
    frameRight: Int,
    charAt: (Int) -> Char,
): Boolean {
    val frameWidth = frameRight - frameLeft
    if (frameWidth < 12) return false
    var first = frameLeft
    while (first < frameRight) {
        val ch = charAt(first)
        if (ch.isBlankOrNul() || ch.isUrlPrefixDecoration()) {
            first++
        } else {
            break
        }
    }
    var last = frameRight - 1
    while (last >= first) {
        val ch = charAt(last)
        if (ch.isBlankOrNul() || ch.isUrlPrefixDecoration()) {
            last--
        } else {
            break
        }
    }
    if (first > last) return false
    val runWidth = last - first + 1
    val nearEdges = (first - frameLeft) <= 4 && (frameRight - 1 - last) <= 4 &&
        runWidth >= (frameWidth - 8).coerceAtLeast(12)
    val wideBlock = runWidth >= minOf(40, (frameWidth - 8).coerceAtLeast(12))
    if (!nearEdges && !wideBlock) return false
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

internal inline fun isMarginSaturatedUrlRow(cols: Int, charAt: (Int) -> Char): Boolean {
    if (cols < 12) return false
    var first = 0
    while (first < cols) {
        val ch = charAt(first)
        if (ch.isBlankOrNul() || ch.isUrlPrefixDecoration()) {
            first++
        } else {
            break
        }
    }
    var last = cols - 1
    while (last >= first) {
        val ch = charAt(last)
        if (ch.isBlankOrNul() || ch.isUrlPrefixDecoration()) {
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

internal fun containsPercentHex(s: String): Boolean {
    var i = 0
    while (i + 2 < s.length) {
        if (s[i] == '%' && s[i + 1].isAsciiHexDigit() && s[i + 2].isAsciiHexDigit()) {
            return true
        }
        i++
    }
    return false
}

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
 * than the first word of a sentence? (#491)
 */
internal fun looksLikeWrappedFileTail(run: String): Boolean {
    val trimmed = run.trimDetectedUrl()
    val dot = trimmed.lastIndexOf('.')
    if (dot <= 0 || dot == trimmed.lastIndex) return false
    val extension = trimmed.substring(dot + 1)
    return extension.length in 2..4 && extension.all { it.isLetter() }
}

/**
 * Does [run] look like the tail of an opaque URL identifier (commit SHA, UUID,
 * base64url PKCE/state token) that a CLI hard-wrapped mid-token?
 *
 * Requires length >= 4, both ASCII letters and digits, and only identifier-safe
 * characters — a shape ordinary prose words (`and`, `flux`, `mechanics`) do not have.
 */
internal fun looksLikeOpaqueUrlTokenTail(run: String): Boolean {
    val trimmed = run.trimDetectedUrl()
    if (trimmed.length < 4) return false
    var hasLetter = false
    var hasDigit = false
    for (ch in trimmed) {
        if (ch.isLetter()) {
            hasLetter = true
        } else if (ch.isDigit()) {
            hasDigit = true
        } else if (ch != '-' && ch != '_' && ch != '~') {
            return false
        }
    }
    return hasLetter && hasDigit
}

internal fun looksLikeTuiClipIndicator(lineText: String): Boolean {
    val trimmed = lineText.trim { it.isBlankOrNul() }
    if (trimmed.isEmpty()) return false
    return trimmed.contains('…') || TUI_CLIP_INDICATOR_REGEX.containsMatchIn(trimmed)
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

/**
 * Compute a `rows x cols` mask marking cells that belong to vertical pane, table,
 * or box borders (a column of [isVerticalFrameBorder] characters spanning >= 2
 * adjacent rows).
 */
internal fun computeVerticalFrameMask(
    numRows: Int,
    cols: Int,
    charAt: (row: Int, col: Int) -> Char,
): Array<BooleanArray> {
    val mask = Array(numRows) { BooleanArray(cols) }
    if (numRows < 2 || cols <= 0) return mask
    for (c in 0 until cols) {
        var r = 0
        while (r < numRows) {
            if (!charAt(r, c).isVerticalFrameBorder()) {
                r++
                continue
            }
            var runEnd = r
            while (runEnd + 1 < numRows && charAt(runEnd + 1, c).isVerticalFrameBorder()) {
                runEnd++
            }
            if (runEnd - r >= 1) {
                for (rr in r..runEnd) {
                    mask[rr][c] = true
                }
            }
            r = runEnd + 1
        }
    }
    return mask
}

/**
 * One resolved single- or multi-row URL block on a terminal grid, produced by
 * [UrlGridResolver] and shared across visual underlines, tap hit-testing,
 * [TerminalEmulator.getUrls], selection word-expansion, and alt-screen clip gating.
 */
internal data class ResolvedUrlBlock(
    val anchorRow: Int,
    val anchorCol: Int,
    val url: String,
    /** Sorted row -> inclusive column range for the trimmed URL characters on each row. */
    val rowSpans: Map<Int, IntRange>,
    val lastRowFrameLeft: Int,
    val lastRowFrameRight: Int,
    /** Inclusive rightmost column where wrapped rows of this block broke. */
    val inferredWrapRightCol: Int,
) {
    fun contains(row: Int, col: Int): Boolean = rowSpans[row]?.contains(col) == true

    fun toSelectionRange(): SelectionRange? {
        val entries = rowSpans.entries.sortedBy { it.key }
        val first = entries.firstOrNull() ?: return null
        val last = entries.last()
        return SelectionRange(
            startRow = first.key,
            startCol = first.value.first,
            endRow = last.key,
            endCol = last.value.last,
        )
    }

    /**
     * True when this URL block shows on-screen evidence of possibly being cut off
     * by an alternate-screen TUI viewport or scrollbox (geometry G6), warranting
     * [TerminalEmulator.probeUnwrappedUrlViaTemporaryResize].
     *
     * A multi-row or single-row URL whose final row terminates well short of its
     * active right wrap margin and is followed by blank space or ordinary prose
     * has already finished on screen and does NOT need a PTY resize probe (#1006).
     */
    fun isPotentiallyClipped(
        numRows: Int,
        cols: Int,
        getLine: (Int) -> TerminalLine,
    ): Boolean {
        if (rowSpans.isEmpty() || numRows <= 0 || cols <= 0) return false
        val sortedRows = rowSpans.keys.sorted()
        val lastRow = sortedRows.last()
        val lastSpan = rowSpans[lastRow] ?: return false

        val nextRow = lastRow + 1
        if (nextRow < numRows) {
            val nextText = getLine(nextRow).columnText
            val frameStart = lastRowFrameLeft.coerceIn(0, nextText.length)
            val frameEnd = lastRowFrameRight.coerceIn(frameStart, nextText.length)
            val nextSlice = nextText.substring(frameStart, frameEnd)
            if (looksLikeTuiClipIndicator(nextSlice) || looksLikeTuiClipIndicator(nextText)) {
                return true
            }
            val nextInFrameBlank = nextSlice.all { it.isBlankOrNul() }
            if (nextInFrameBlank) {
                // An empty row immediately inside the same frame below the URL means the
                // TUI had room to print another wrapped row and did not — the URL ended.
                return false
            }
        }

        // Reached the active wrap margin on its final visible row (and either hit the bottom
        // of the viewport or immediately abuts non-blank TUI chrome / border on nextRow).
        val nearWrapEdge = lastSpan.last >= (inferredWrapRightCol - 4).coerceAtLeast(lastRowFrameLeft)
        return nearWrapEdge
    }
}

/**
 * Unified 2D static URL resolver over a grid of [TerminalLine]s.
 *
 * Handles all 5 on-screen human-readable wrap geometries in one pass:
 * - G1: Terminal soft-wraps (`TerminalLine.softWrapped`)
 * - G2: Multiplexer / split-pane hard-wraps bounded by vertical borders (`│`, `┃`, `║`, `|`)
 * - G3: Uniform-margin TUI box wraps at any consistent indentation (including centered modals)
 * - G4: CLI hanging-indent / prefix-decorated (`⎿`, `•`, `●`) / overflowing mid-token wraps
 * - G5: Markdown / box-drawn table-cell wraps
 */
internal object UrlGridResolver {
    private const val MAX_AMBIGUOUS_CONTINUATION_ROWS = 6

    fun resolve(
        numRows: Int,
        cols: Int,
        getLine: (Int) -> TerminalLine,
    ): List<ResolvedUrlBlock> {
        if (numRows <= 0 || cols <= 0) return emptyList()

        var hasAnyAnchor = false
        for (row in 0 until numRows) {
            if (getLine(row).autoDetectedUrls.isNotEmpty()) {
                hasAnyAnchor = true
                break
            }
        }
        if (!hasAnyAnchor) return emptyList()

        val frameMask = computeVerticalFrameMask(numRows, cols) { r, c ->
            val t = getLine(r).columnText
            if (c in t.indices) t[c] else ' '
        }
        val visited = Array(numRows) { BooleanArray(cols) }
        val results = ArrayList<ResolvedUrlBlock>()

        for (row in 0 until numRows) {
            val line = getLine(row)
            for ((anchorCol, _, _) in line.autoDetectedUrls) {
                if (anchorCol !in 0 until cols) continue
                if (visited[row][anchorCol]) continue

                val built = buildBlockSpans(
                    numRows = numRows,
                    cols = cols,
                    getLine = getLine,
                    frameMask = frameMask,
                    anchorRow = row,
                    anchorCol = anchorCol,
                ) ?: continue

                val joined = StringBuilder()
                for ((spanRow, rawSpan) in built.rawSpans) {
                    val text = getLine(spanRow).columnText
                    val end = (rawSpan.last + 1).coerceAtMost(text.length)
                    if (rawSpan.first < end) {
                        joined.append(text.substring(rawSpan.first, end))
                    }
                    for (c in rawSpan) {
                        if (spanRow in 0 until numRows && c in 0 until cols) {
                            visited[spanRow][c] = true
                        }
                    }
                }

                val trimmedUrl = TerminalLine.URL_REGEX.findAll(joined).firstOrNull()?.value?.trimDetectedUrl()
                if (trimmedUrl.isNullOrEmpty()) continue

                val trimmedSpans = trimSpansToLength(built.rawSpans, trimmedUrl.length)
                if (trimmedSpans.isEmpty()) continue

                val nonFinalSpans = if (trimmedSpans.size > 1) {
                    trimmedSpans.entries.toList().dropLast(1).map { it.value.last }
                } else {
                    emptyList()
                }
                val inferredWrapRight = nonFinalSpans.maxOrNull() ?: (built.lastFrameRight - 1)

                results.add(
                    ResolvedUrlBlock(
                        anchorRow = row,
                        anchorCol = anchorCol,
                        url = trimmedUrl,
                        rowSpans = trimmedSpans,
                        lastRowFrameLeft = built.lastFrameLeft,
                        lastRowFrameRight = built.lastFrameRight,
                        inferredWrapRightCol = inferredWrapRight,
                    ),
                )
            }
        }

        return results
    }

    private data class RawBlockSpans(
        val rawSpans: LinkedHashMap<Int, IntRange>,
        val lastFrameLeft: Int,
        val lastFrameRight: Int,
    )

    private fun trimSpansToLength(
        rawSpans: Map<Int, IntRange>,
        targetLength: Int,
    ): LinkedHashMap<Int, IntRange> {
        val result = LinkedHashMap<Int, IntRange>(rawSpans.size)
        var remaining = targetLength
        for ((row, span) in rawSpans) {
            if (remaining <= 0) break
            val spanLen = span.last - span.first + 1
            val take = minOf(remaining, spanLen)
            if (take > 0) {
                result[row] = span.first until (span.first + take)
                remaining -= take
            }
        }
        return result
    }

    private fun findFrameBounds(
        row: Int,
        startCol: Int,
        endColExclusive: Int,
        cols: Int,
        text: String,
        frameMask: Array<BooleanArray>,
    ): Pair<Int, Int> {
        val leftBorder = (startCol - 1 downTo 0).firstOrNull { frameMask[row][it] } ?: -1
        var scan = endColExclusive
        while (scan < cols && scan < text.length && text[scan].isBlankOrNul()) {
            scan++
        }
        val rightBorder = if (scan < cols && frameMask[row][scan]) scan else cols
        return (leftBorder + 1) to rightBorder
    }

    private fun buildBlockSpans(
        numRows: Int,
        cols: Int,
        getLine: (Int) -> TerminalLine,
        frameMask: Array<BooleanArray>,
        anchorRow: Int,
        anchorCol: Int,
    ): RawBlockSpans? {
        val anchorText = getLine(anchorRow).columnText
        if (anchorCol !in anchorText.indices || !anchorText[anchorCol].isUrlSafe()) return null

        // Measure anchor run, stopping at any vertical frame column so a URL touching a
        // split-pane border `│` or ASCII table pipe `|` never bleeds into the adjacent pane.
        var anchorEndCol = anchorCol
        while (anchorEndCol < anchorText.length &&
            anchorEndCol < cols &&
            !frameMask[anchorRow][anchorEndCol] &&
            anchorText[anchorEndCol].isUrlSafe()
        ) {
            anchorEndCol++
        }

        val (anchorFrameLeft, anchorFrameRight) = findFrameBounds(
            row = anchorRow,
            startCol = anchorCol,
            endColExclusive = anchorEndCol,
            cols = cols,
            text = anchorText,
            frameMask = frameMask,
        )
        val anchorFrameWidth = (anchorFrameRight - anchorFrameLeft).coerceAtLeast(1)
        val anchorFirstNonBlank = firstNonBlankInRange(anchorText, anchorFrameLeft, anchorFrameRight)
        val anchorTrimmedEnd = lastNonBlankEndInRange(anchorText, anchorFrameLeft, anchorFrameRight)
        val anchorWidth = anchorEndCol - anchorCol
        val minBoxWidth = minOf(40, (anchorFrameWidth - 8).coerceAtLeast(12))
        val anchorBoxWrapped = anchorCol == anchorFirstNonBlank &&
            anchorEndCol == anchorTrimmedEnd &&
            anchorWidth >= minBoxWidth

        val spans = LinkedHashMap<Int, IntRange>()
        var row = anchorRow
        var startCol = anchorCol
        var lastFrameLeft = anchorFrameLeft
        var lastFrameRight = anchorFrameRight
        var prevRowWasSaturated = false

        while (row < numRows &&
            ((row - anchorRow) < MAX_AMBIGUOUS_CONTINUATION_ROWS || prevRowWasSaturated)
        ) {
            val line = getLine(row)
            val text = line.columnText
            if (startCol !in text.indices || frameMask[row][startCol] || !text[startCol].isUrlSafe()) break

            var endCol = startCol
            val maxCol = if (row == anchorRow) anchorFrameRight else lastFrameRight.coerceAtMost(cols)
            while (endCol < text.length &&
                endCol < maxCol &&
                !frameMask[row][endCol] &&
                text[endCol].isUrlSafe()
            ) {
                endCol++
            }

            val (curFrameLeft, curFrameRight) = if (row == anchorRow) {
                anchorFrameLeft to anchorFrameRight
            } else {
                findFrameBounds(row, startCol, endCol, cols, text, frameMask)
            }
            lastFrameLeft = curFrameLeft
            lastFrameRight = curFrameRight

            val cont = continuationStart(
                numRows = numRows,
                cols = cols,
                getLine = getLine,
                frameMask = frameMask,
                anchorRow = anchorRow,
                anchorCol = anchorCol,
                anchorEndCol = anchorEndCol,
                anchorFirstNonBlank = anchorFirstNonBlank,
                anchorBoxWrapped = anchorBoxWrapped,
                previousRow = row,
                previousStartCol = startCol,
                previousEndCol = endCol,
                frameLeft = curFrameLeft,
                frameRight = curFrameRight,
            )

            if (cont != null) {
                spans[row] = startCol until endCol
                prevRowWasSaturated = cont.saturated
                row++
                startCol = cont.nextStartCol
            } else if (spans.isNotEmpty()) {
                // Multi-row block: keep raw URL-safe chars on the final row so balanced
                // delimiters opened on an earlier row (e.g. `Function_(mathe` + `matics))`)
                // are trimmed once against the full joined URL rather than per-row.
                spans[row] = startCol until endCol
                break
            } else {
                val trimmed = text.substring(startCol, endCol).trimDetectedUrl()
                if (trimmed.isNotEmpty()) {
                    spans[row] = startCol until (startCol + trimmed.length)
                }
                break
            }
        }

        return if (spans.isEmpty()) null else RawBlockSpans(spans, lastFrameLeft, lastFrameRight)
    }

    private data class ContinuationHit(
        val nextStartCol: Int,
        val saturated: Boolean,
    )

    private fun continuationStart(
        numRows: Int,
        cols: Int,
        getLine: (Int) -> TerminalLine,
        frameMask: Array<BooleanArray>,
        anchorRow: Int,
        anchorCol: Int,
        anchorEndCol: Int,
        anchorFirstNonBlank: Int,
        anchorBoxWrapped: Boolean,
        previousRow: Int,
        previousStartCol: Int,
        previousEndCol: Int,
        frameLeft: Int,
        frameRight: Int,
    ): ContinuationHit? {
        val nextRow = previousRow + 1
        if (nextRow >= numRows) return null

        val previousLine = getLine(previousRow)
        val previousText = previousLine.columnText
        val previousTrimmedEnd = lastNonBlankEndInRange(previousText, frameLeft, frameRight)
        if (previousTrimmedEnd <= frameLeft || previousEndCol < previousTrimmedEnd) return null

        val nextText = getLine(nextRow).columnText
        if (looksLikeTuiClipIndicator(nextText)) return null
        val start = firstUrlSafeAfterPrefixInRange(
            text = nextText,
            row = nextRow,
            start = frameLeft,
            endExclusive = frameRight,
            frameMask = frameMask,
        ) ?: return null
        // A bullet glyph before the candidate start marks a new list item,
        // not a wrap continuation: `http://host:8612/` followed by
        // `• Raw MJPEG stream: …` must not become `…/8612/Raw`. (Box-drawing
        // and `⎿` decorations are continuation markers, not bullets.)
        val nextFirstNonBlank = firstNonBlankInRange(nextText, frameLeft, frameRight)
        if (nextFirstNonBlank < start &&
            nextText[nextFirstNonBlank] in "•●"
        ) return null

        var end = start
        while (end < nextText.length &&
            end < frameRight &&
            !frameMask[nextRow][end] &&
            nextText[end].isUrlSafe()
        ) {
            end++
        }
        val run = nextText.substring(start, end)
        val trimmedRun = run.trimDetectedUrl()
        if (trimmedRun.isEmpty()) return null
        if (run.contains("://")) return null

        val frameWidth = (frameRight - frameLeft).coerceAtLeast(1)
        val nextTrimmedEnd = lastNonBlankEndInRange(nextText, frameLeft, frameRight)

        // Sentence-punctuated pure-letter word (e.g. `Done.`) is prose, not a box tail.
        val sentencePunctuatedWord = run.last() in TRAILING_DETECTED_URL_PUNCTUATION &&
            run.dropLast(1).let { it.isNotEmpty() && it.all(Char::isLetter) }

        val prevMatchesBoxRight = (frameRight - previousEndCol) in 0..4 ||
            abs(previousEndCol - anchorEndCol) <= 2
        val nextMatchesBoxRight = (frameRight - end) in 0..4 ||
            abs(end - anchorEndCol) <= 2
        val alignedBoxWrap = anchorBoxWrapped &&
            !sentencePunctuatedWord &&
            previousStartCol == anchorCol &&
            prevMatchesBoxRight &&
            start == anchorCol &&
            end == nextTrimmedEnd &&
            end <= maxOf(anchorEndCol + 2, frameRight) &&
            (
                nextMatchesBoxRight ||
                    previousRow > anchorRow ||
                    (frameRight - anchorEndCol) <= 4 ||
                    run.any { !it.isLetter() }
                )

        val edgeFilled = previousLine.softWrapped || previousEndCol >= frameRight
        val rowFilled = edgeFilled || alignedBoxWrap

        val prevLastChar = previousText[previousEndCol - 1]
        val prevEndsWithDelimiter = prevLastChar in "/?&=#" &&
            !(prevLastChar == '/' && run.startsWith('/'))
        val nextStartsWithQueryOrFragment = run[0] in "?&#"
        val splitPercentEscape = (
            prevLastChar == '%' &&
                run.length >= 2 &&
                run[0].isAsciiHexDigit() &&
                run[1].isAsciiHexDigit()
            ) || (
            previousEndCol - previousStartCol >= 2 &&
                previousText[previousEndCol - 2] == '%' &&
                prevLastChar.isAsciiHexDigit() &&
                run[0].isAsciiHexDigit()
            )

        val previousRun = previousText.substring(previousStartCol, previousEndCol)
        val previousWouldTrim = previousRun.trimDetectedUrl().length < previousRun.length
        val midBoxDotWrap = alignedBoxWrap &&
            (anchorCol > frameLeft || anchorEndCol < frameRight || previousRow > anchorRow)

        if (rowFilled) {
            val continues = !previousWouldTrim ||
                midBoxDotWrap ||
                prevEndsWithDelimiter ||
                nextStartsWithQueryOrFragment ||
                splitPercentEscape
            return if (continues) ContinuationHit(start, saturated = true) else null
        }

        // If the previous row ended with sentence punctuation without filling the row
        // (e.g. `https://example.com/path.` followed by another line), it ended a sentence.
        if (previousWouldTrim && !prevEndsWithDelimiter) return null

        val roomInFrame = (frameRight - previousEndCol).coerceAtLeast(0)
        val inExplicitFrame = frameLeft > 0 || frameRight < cols

        if (prevEndsWithDelimiter || nextStartsWithQueryOrFragment || splitPercentEscape) {
            return ContinuationHit(start, saturated = false)
        }

        val hasAlnum = run.any { it.isLetterOrDigit() }
        val hasUrlStructure = hasAlnum && (run.any { it in "/#?&=" } || containsPercentHex(run))
        if (hasUrlStructure) {
            // Haven #791: unindented col-0 `/1` that would have fitted on `previousRow`
            // is an explicit newline (`https://example.com\n/1`), not a forced wrap.
            if (!inExplicitFrame && start == 0 && run.length <= roomInFrame) {
                return null
            }
            return ContinuationHit(start, saturated = false)
        }

        // Slash-less hanging-indent tail sitting alone on its line (`iSpindlePlotter.gi\n     t`).
        val hangingIndentTail = start > frameLeft &&
            end == nextTrimmedEnd &&
            !sentencePunctuatedWord &&
            run.length in 1..(frameWidth / 2).coerceAtLeast(1) &&
            (start > anchorFirstNonBlank || roomInFrame <= 10)
        if (hangingIndentTail) {
            return ContinuationHit(start, saturated = false)
        }

        // Overflowing mid-token CLI wrap inside a filename (#491) or opaque identifier
        // (commit SHA, UUID, base64 token) that could not have fitted on `previousRow`.
        val overflowingTokenTail = run.length > roomInFrame &&
            (looksLikeWrappedFileTail(run) || looksLikeOpaqueUrlTokenTail(run))
        if (overflowingTokenTail) {
            return ContinuationHit(start, saturated = false)
        }

        return null
    }

    private fun firstNonBlankInRange(text: String, start: Int, endExclusive: Int): Int {
        val hi = endExclusive.coerceAtMost(text.length)
        for (i in start.coerceAtLeast(0) until hi) {
            if (!text[i].isBlankOrNul()) return i
        }
        return hi
    }

    private fun lastNonBlankEndInRange(text: String, start: Int, endExclusive: Int): Int {
        val lo = start.coerceAtLeast(0)
        val hi = endExclusive.coerceAtMost(text.length)
        for (i in hi - 1 downTo lo) {
            if (!text[i].isBlankOrNul()) return i + 1
        }
        return 0
    }

    private fun firstUrlSafeAfterPrefixInRange(
        text: String,
        row: Int,
        start: Int,
        endExclusive: Int,
        frameMask: Array<BooleanArray>,
    ): Int? {
        val lo = start.coerceAtLeast(0)
        val hi = endExclusive.coerceAtMost(text.length)
        for (index in lo until hi) {
            if (frameMask[row][index]) return null
            val ch = text[index]
            if (ch.isBlankOrNul()) continue
            if (ch.isUrlPrefixDecoration()) continue
            return if (ch.isUrlSafe()) index else null
        }
        return null
    }
}
