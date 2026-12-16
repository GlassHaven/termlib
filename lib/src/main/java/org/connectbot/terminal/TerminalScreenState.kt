/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.connectbot.terminal

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/**
 * Compose-specific state adapter for terminal screen rendering.
 *
 * This class bridges the gap between the Service-layer TerminalEmulator (which
 * emits immutable snapshots via StateFlow) and the Compose UI layer. It manages
 * UI-only state such as scroll position while observing terminal state changes.
 *
 * Separation of concerns:
 * - Terminal state (lines, cursor, etc.): Owned by TerminalEmulator
 * - UI state (scroll position, zoom, etc.): Owned by TerminalScreenState
 * - Selection state: Owned by SelectionManager
 *
 * @property snapshot The current immutable terminal snapshot
 */
@Stable
internal class TerminalScreenState(
    initialSnapshot: TerminalSnapshot,
) {
    private data class DetectedUrl(
        val row: Int,
        val range: IntRange,
        val url: String,
    )

    private var cachedSequenceNumber = -1L
    private var cachedScrollbackPosition = -1
    private var cachedAutoDetect = false
    private var cachedHasAnyUrls = false
    private var cachedUrlGrid = Array(0) { arrayOfNulls<String>(0) }

    private companion object {
        val EMPTY_URL_ROW = emptyArray<String?>()
    }

    /**
     * The current immutable terminal snapshot.
     * Updated via updateSnapshot() to preserve scroll position across snapshot changes.
     */
    var snapshot by mutableStateOf(initialSnapshot)
        private set

    /**
     * Current scroll position in the scrollback buffer.
     * 0 = bottom (current screen), >0 = scrolled back in history
     */
    var scrollbackPosition by mutableStateOf(0)
        private set

    /**
     * Total number of lines (scrollback + visible screen).
     */
    val totalLines: Int get() = snapshot.scrollback.size + snapshot.rows

    /**
     * Get a line at the specified index from an already-captured [snap].
     */
    internal fun getLineFrom(snap: TerminalSnapshot, index: Int): TerminalLine = if (index < snap.scrollback.size) {
        snap.scrollback[index]
    } else {
        val screenIndex = index - snap.scrollback.size
        if (screenIndex in snap.lines.indices) {
            snap.lines[screenIndex]
        } else {
            TerminalLine.empty(
                row = screenIndex,
                cols = snap.cols,
                defaultFg = androidx.compose.ui.graphics.Color.White,
                defaultBg = androidx.compose.ui.graphics.Color.Black,
            )
        }
    }

    /**
     * Get a line at the specified index, accounting for scrollback.
     *
     * @param index Line index (0 = oldest scrollback, totalLines-1 = last visible line)
     * @return The terminal line at the specified index
     */
    fun getLine(index: Int): TerminalLine = getLineFrom(snapshot, index)

    /**
     * Get the visible line at [row] from already-captured [snap] and [scrollPos]
     * without re-reading Compose mutable state.
     */
    internal fun getVisibleLineFrom(snap: TerminalSnapshot, scrollPos: Int, row: Int): TerminalLine {
        if (scrollPos > 0) {
            val total = snap.scrollback.size + snap.rows
            val actualIndex = snap.scrollback.size - scrollPos + row
            return getLineFrom(snap, actualIndex.coerceIn(0, total - 1))
        }
        return if (row in snap.lines.indices) {
            snap.lines[row]
        } else {
            TerminalLine.empty(
                row = row,
                cols = snap.cols,
                defaultFg = androidx.compose.ui.graphics.Color.White,
                defaultBg = androidx.compose.ui.graphics.Color.Black,
            )
        }
    }

    /**
     * Get the visible line at the specified row, accounting for scroll position.
     *
     * @param row Row in the visible viewport (0-based)
     * @return The terminal line to display at this row
     */
    fun getVisibleLine(row: Int): TerminalLine = getVisibleLineFrom(snapshot, scrollbackPosition, row)

    /**
     * Get the hyperlink URL at a visible row/col.
     *
     * OSC 8 semantic hyperlinks always win. When [autoDetectUrls] is enabled,
     * plain-text URL detection also handles URLs split across adjacent visual
     * rows by terminal wrapping or tool-added continuation prefixes.
     */
    fun getHyperlinkUrlAt(row: Int, col: Int, autoDetectUrls: Boolean = false): String? {
        val snap = snapshot
        val scrollPos = scrollbackPosition
        if (row !in 0 until snap.rows || col !in 0 until snap.cols) return null

        val line = getVisibleLineFrom(snap, scrollPos, row)
        val osc8 = line.semanticSegments.firstOrNull {
            it.semanticType == SemanticType.HYPERLINK && it.contains(col)
        }?.metadata
        if (osc8 != null) return osc8

        if (!autoDetectUrls) return null

        if (snap.sequenceNumber != cachedSequenceNumber ||
            scrollPos != cachedScrollbackPosition ||
            autoDetectUrls != cachedAutoDetect
        ) {
            rebuildUrlCache(snap, scrollPos, autoDetect = true)
        }

        val cached = if (cachedHasAnyUrls && row in cachedUrlGrid.indices && col in cachedUrlGrid[row].indices) {
            cachedUrlGrid[row][col]
        } else {
            null
        }

        // Haven fallback: the grid's continuation heuristics require a filled
        // or soft-wrapped previous row, which misses CLI-hard-wrapped URLs
        // (a tool wraps at its own width < terminal cols and prints the
        // continuation as a separate short line, often behind a `⎿`/`│`
        // decoration or inside a markdown-table column). The 2D blob
        // detector handles those; it is anchor-gated on an explicit scheme
        // so it cannot invent URLs from prose. Tap-time only — never bulk.
        //
        // A grid hit can itself be a truncated single-row match, but only
        // when nothing except whitespace or frame/decoration characters
        // (│, ⎿, table borders …) follows it on the row — a URL followed by
        // real prose on the same row cannot be a wrap, so the grid answer
        // stands and the blob may not glue it to the next row's (possibly
        // unrelated) content.
        // "Follows it" means up to the next frame char: in a table row like
        // `| https://… | col3 |` the prose after the frame belongs to another
        // cell, and the URL still fills its own cell to the boundary.
        val truncatable = cached == null || !cached.contains("://") || run {
            val trimmed = line.text.trimEnd()
            line.autoDetectedUrls.any { hit ->
                col >= hit.first && col < hit.second &&
                    trimmed.drop(hit.second)
                        .takeWhile { !it.isUrlPrefixDecoration() }
                        .all { it.isWhitespace() }
            }
        }
        if (!truncatable) return cached

        val blob = UrlBlobDetector(this).detect(row, col)?.trimDetectedUrl()?.takeIf { it.isNotEmpty() }
        return when {
            cached == null -> blob
            blob != null && blob.length > cached.length -> blob
            else -> cached
        }
    }

    /**
     * Return the cached auto-detected URL grid for visible [row] (one entry per column,
     * non-null iff that cell belongs to an auto-detected single- or multi-line URL),
     * or `null` when [autoDetectUrls] is disabled or [row] is out of bounds.
     *
     * Shares the exact [cachedUrlGrid] computed for [getHyperlinkUrlAt], so visual
     * underlines stay aligned with tap-to-open link boundaries (Haven #791).
     */
    fun getDetectedUrlRow(row: Int, autoDetectUrls: Boolean): Array<String?>? = getDetectedUrlRow(snapshot, scrollbackPosition, row, autoDetectUrls)

    internal fun getDetectedUrlRow(
        snap: TerminalSnapshot,
        scrollPos: Int,
        row: Int,
        autoDetectUrls: Boolean,
    ): Array<String?>? {
        if (!autoDetectUrls || row !in 0 until snap.rows) return null

        if (snap.sequenceNumber != cachedSequenceNumber ||
            scrollPos != cachedScrollbackPosition ||
            autoDetectUrls != cachedAutoDetect
        ) {
            rebuildUrlCache(snap, scrollPos, autoDetect = true)
        }

        return when {
            !cachedHasAnyUrls -> EMPTY_URL_ROW
            row in cachedUrlGrid.indices -> cachedUrlGrid[row]
            else -> EMPTY_URL_ROW
        }
    }

    private fun rebuildUrlCache(
        snap: TerminalSnapshot,
        scrollPos: Int,
        autoDetect: Boolean,
    ) {
        cachedSequenceNumber = snap.sequenceNumber
        cachedScrollbackPosition = scrollPos
        cachedAutoDetect = autoDetect

        if (!autoDetect) {
            cachedHasAnyUrls = false
            return
        }

        val numRows = snap.rows
        val cols = snap.cols
        var hasAnyAnchor = false
        for (row in 0 until numRows) {
            if (getVisibleLineFrom(snap, scrollPos, row).autoDetectedUrls.isNotEmpty()) {
                hasAnyAnchor = true
                break
            }
        }
        if (!hasAnyAnchor) {
            cachedHasAnyUrls = false
            return
        }

        cachedHasAnyUrls = true
        if (cachedUrlGrid.size != numRows || (numRows > 0 && cachedUrlGrid[0].size != cols)) {
            cachedUrlGrid = Array(numRows) { arrayOfNulls<String>(cols) }
        } else {
            for (r in 0 until numRows) {
                cachedUrlGrid[r].fill(null)
            }
        }

        val list = mutableListOf<DetectedUrl>()
        val visited = Array(numRows) { BooleanArray(cols) }

        for (row in 0 until numRows) {
            val line = getVisibleLineFrom(snap, scrollPos, row)

            for ((anchorCol, _, _) in line.autoDetectedUrls) {
                if (anchorCol !in 0 until cols) continue
                if (visited[row][anchorCol]) continue

                val spans = buildWrappedUrlSpans(snap, scrollPos, row, anchorCol)
                if (spans.isNotEmpty()) {
                    val joined = StringBuilder()
                    for ((spanRow, span) in spans.toSortedMap()) {
                        joined.append(readUrlSpan(snap, scrollPos, spanRow, span))
                        for (c in span) {
                            if (spanRow in 0 until numRows && c in 0 until cols) {
                                visited[spanRow][c] = true
                            }
                        }
                    }

                    val trimmedUrl = TerminalLine.URL_REGEX.findAll(joined).firstOrNull()?.value?.trimDetectedUrl()
                    if (!trimmedUrl.isNullOrEmpty()) {
                        mapUrlToSpans(spans, trimmedUrl, list)
                    }
                }
            }
        }

        for (detected in list) {
            if (detected.row in 0 until numRows) {
                for (col in detected.range) {
                    if (col in 0 until cols) {
                        cachedUrlGrid[detected.row][col] = detected.url
                    }
                }
            }
        }
    }

    private fun mapUrlToSpans(spans: Map<Int, IntRange>, trimmedUrl: String, list: MutableList<DetectedUrl>) {
        var remainingLength = trimmedUrl.length
        for ((spanRow, span) in spans.toSortedMap()) {
            if (remainingLength <= 0) break
            val spanLength = span.last - span.first + 1
            val takeLength = minOf(remainingLength, spanLength)
            if (takeLength > 0) {
                val range = span.first until (span.first + takeLength)
                list.add(DetectedUrl(spanRow, range, trimmedUrl))
            }
            remainingLength -= takeLength
        }
    }

    private fun buildWrappedUrlSpans(
        snap: TerminalSnapshot,
        scrollPos: Int,
        anchorRow: Int,
        anchorCol: Int,
    ): Map<Int, IntRange> {
        val spans = linkedMapOf<Int, IntRange>()
        var row = anchorRow
        var startCol = anchorCol

        val anchorText = getVisibleLineFrom(snap, scrollPos, anchorRow).columnText
        var anchorEndCol = anchorCol
        while (anchorEndCol < anchorText.length && anchorText[anchorEndCol].isUrlSafe()) {
            anchorEndCol++
        }
        val anchorTrimmedEnd = anchorText.indexOfLast { it != '\u0000' && !it.isWhitespace() } + 1
        val anchorBoxWrapped = anchorCol in 0..4 &&
            (snap.cols - anchorEndCol) in 0..4 &&
            anchorEndCol == anchorTrimmedEnd &&
            anchorEndCol - anchorCol >= (snap.cols - 8).coerceAtLeast(12)

        // The row cap applies only to AMBIGUOUS continuations. A row that is
        // URL-safe in every column (or margin-to-margin inside a narrow TUI box)
        // was run straight through by the wrap and cannot be prose (a single
        // space would disqualify it), so walking past it costs none of the
        // safety the cap buys.
        while (row < snap.rows &&
            ((row - anchorRow) < MAX_URL_CONTINUATION_ROWS || isSaturatedRow(snap, scrollPos, row - 1))
        ) {
            val text = getVisibleLineFrom(snap, scrollPos, row).columnText
            if (startCol !in text.indices || !text[startCol].isUrlSafe()) break

            var endCol = startCol
            while (endCol < text.length && text[endCol].isUrlSafe()) {
                endCol++
            }

            val nextStart = continuationStart(
                snap = snap,
                scrollPos = scrollPos,
                anchorRow = anchorRow,
                previousRow = row,
                previousStartCol = startCol,
                previousEndCol = endCol,
                anchorCol = anchorCol,
                anchorEndCol = anchorEndCol,
                anchorBoxWrapped = anchorBoxWrapped,
            )
            if (nextStart != null) {
                spans[row] = startCol until endCol
                row++
                startCol = nextStart
            } else {
                val runStr = text.substring(startCol, endCol)
                val trimmed = runStr.trimDetectedUrl()
                if (trimmed.isNotEmpty()) {
                    spans[row] = startCol until (startCol + trimmed.length)
                }
                break
            }
        }

        return spans
    }

    /** See [isSaturatedUrlRow] / [isMarginSaturatedUrlRow] — a row the wrap filled edge to edge (or margin to margin). */
    private fun isSaturatedRow(snap: TerminalSnapshot, scrollPos: Int, row: Int): Boolean {
        if (row !in 0 until snap.rows) return false
        val text = getVisibleLineFrom(snap, scrollPos, row).columnText
        if (text.length < snap.cols) return false
        return isSaturatedUrlRow(snap.cols) { text[it] } ||
            isMarginSaturatedUrlRow(snap.cols) { text[it] }
    }

    private fun continuationStart(
        snap: TerminalSnapshot,
        scrollPos: Int,
        anchorRow: Int,
        previousRow: Int,
        previousStartCol: Int,
        previousEndCol: Int,
        anchorCol: Int,
        anchorEndCol: Int,
        anchorBoxWrapped: Boolean,
    ): Int? {
        if (previousRow + 1 >= snap.rows) return null

        val previousLine = getVisibleLineFrom(snap, scrollPos, previousRow)
        val previousText = previousLine.columnText

        val previousTrimmedEnd = previousText.indexOfLast { it != '\u0000' && !it.isWhitespace() } + 1
        if (previousTrimmedEnd <= 0 || previousEndCol < previousTrimmedEnd) return null

        val nextRow = previousRow + 1
        val nextText = getVisibleLineFrom(snap, scrollPos, nextRow).columnText
        val start = firstUrlSafeAfterPrefix(nextText) ?: return null

        var end = start
        while (end < nextText.length && nextText[end].isUrlSafe()) {
            end++
        }
        val run = nextText.substring(start, end)
        val trimmedRun = run.trimDetectedUrl()
        if (trimmedRun.isEmpty()) return null

        // A row carrying its own URL scheme is a new URL, never a
        // continuation — two independent URLs printed on adjacent rows must
        // not be joined even when the first row runs to the right margin.
        if (run.contains("://")) return null

        val nextTrimmedEnd = nextText.indexOfLast { it != '\u0000' && !it.isWhitespace() } + 1
        val alignedBoxWrap = anchorBoxWrapped &&
            previousStartCol == anchorCol &&
            (snap.cols - previousEndCol) in 0..4 &&
            start == anchorCol &&
            end == nextTrimmedEnd &&
            ((snap.cols - end) in 0..4 || run.any { !it.isLetter() })

        val rowFilled = previousEndCol >= snap.cols || previousLine.softWrapped || alignedBoxWrap

        val prevEndsWithDelimiter = previousEndCol > 0 &&
            previousText[previousEndCol - 1] in "/?&=#" &&
            !(previousText[previousEndCol - 1] == '/' && run.startsWith('/'))
        val nextStartsWithQueryOrFragment = run.isNotEmpty() && run[0] in "?&#"
        val previousRun = previousText.substring(0, previousEndCol)
        val previousWouldTrim = previousRun.trimDetectedUrl().length < previousRun.length
        val midBoxDotWrap = alignedBoxWrap &&
            (anchorCol > 0 || anchorEndCol < snap.cols || previousRow > anchorRow)
        val rowFilledContinuation = rowFilled &&
            (!previousWouldTrim || midBoxDotWrap || prevEndsWithDelimiter || nextStartsWithQueryOrFragment)
        val continues = rowFilledContinuation || prevEndsWithDelimiter || nextStartsWithQueryOrFragment

        return if (continues) start else null
    }

    private fun firstUrlSafeAfterPrefix(text: String): Int? {
        for (index in text.indices) {
            val ch = text[index]
            if (ch == '\u0000' || ch.isWhitespace()) continue
            if (ch.isUrlPrefixDecoration()) continue
            return if (ch.isUrlSafe()) index else null
        }
        return null
    }

    private fun readUrlSpan(snap: TerminalSnapshot, scrollPos: Int, row: Int, span: IntRange): String {
        val text = getVisibleLineFrom(snap, scrollPos, row).columnText
        val end = (span.last + 1).coerceAtMost(text.length)
        return if (span.first < end) text.substring(span.first, end) else ""
    }

    /**
     * Scroll to the bottom (current screen).
     */
    fun scrollToBottom() {
        scrollbackPosition = 0
    }

    /**
     * Scroll to the top (oldest scrollback).
     */
    fun scrollToTop() {
        scrollbackPosition = snapshot.scrollback.size
    }

    /**
     * Scroll by a relative amount.
     *
     * @param delta Lines to scroll (positive = up/back, negative = down/forward)
     */
    fun scrollBy(delta: Int) {
        scrollbackPosition = (scrollbackPosition + delta).coerceIn(0, snapshot.scrollback.size)
    }

    /**
     * Check if currently scrolled to the bottom.
     */
    fun isAtBottom(): Boolean = scrollbackPosition == 0

    /**
     * Update the snapshot while preserving UI state (scroll position).
     *
     * When a user is scrolled up reading history and new content arrives (or a
     * resize / reconnect changes the scrollback size), the content at their
     * current viewport must stay visible. That requires adjusting
     * [scrollbackPosition] by the delta between old and new scrollback sizes —
     * otherwise the visible lines shift with each update.
     *
     * A user already at the bottom ([scrollbackPosition] == 0) stays at the
     * bottom by definition and needs no adjustment.
     *
     * @param newSnapshot The new snapshot to use
     */
    internal fun updateSnapshot(newSnapshot: TerminalSnapshot) {
        val oldScrollbackSize = snapshot.scrollback.size
        val newScrollbackSize = newSnapshot.scrollback.size
        val oldEvicted = snapshot.scrollbackEvictedCount
        val newEvicted = newSnapshot.scrollbackEvictedCount
        snapshot = newSnapshot
        if (scrollbackPosition != 0) {
            val evictedDelta = (newEvicted - oldEvicted).coerceAtLeast(0L).toInt()
            val delta = (newScrollbackSize - oldScrollbackSize) + evictedDelta
            scrollbackPosition = (scrollbackPosition + delta).coerceIn(0, newScrollbackSize)
        }
    }
}

private const val MAX_URL_CONTINUATION_ROWS = 6

/**
 * Remember a TerminalScreenState that observes the given TerminalEmulator.
 *
 * This composable function creates a TerminalScreenState that automatically
 * updates when the TerminalEmulator emits new snapshots via StateFlow.
 *
 * @param terminalEmulator The terminal emulator to observe
 * @return A TerminalScreenState that tracks the current terminal snapshot
 */
@Composable
internal fun rememberTerminalScreenState(
    terminalEmulator: TerminalEmulatorImpl,
): TerminalScreenState {
    // Create state instance once per emulator, using the current value as initial
    val state = remember(terminalEmulator) {
        TerminalScreenState(terminalEmulator.snapshot.value)
    }

    // Collecting in a LaunchedEffect keeps this adapter composable stable instead of
    // recomposing it because of Flow collection in this function. Updates to
    // state.snapshot still invalidate/recompose any composables that read it.
    LaunchedEffect(terminalEmulator) {
        terminalEmulator.snapshot.collect { newSnapshot ->
            if (!terminalEmulator.urlProbeInFlight) {
                state.updateSnapshot(newSnapshot)
            }
        }
    }

    return state
}
