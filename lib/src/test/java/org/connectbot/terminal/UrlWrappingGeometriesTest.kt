/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * First-principles regression coverage across multi-row URL wrapping geometries:
 * - G2: Multiplexer vertical split panes (`│` / `┃` / `║` column borders)
 * - G3: Centered / wide-margin TUI dialog boxes (> 4 columns from screen edge)
 * - G4: CLI hard-wraps mid-token (commit SHAs, UUIDs, filenames) with trailing prose
 * - Balanced parentheses across decorated wraps (`Bash(curl https://.../Foo_(bar))`)
 * - Visual underline (`getDetectedUrlRow`) === tap (`getHyperlinkUrlAt`) parity
 */
class UrlWrappingGeometriesTest {

    private fun screenState(cols: Int, lineTexts: List<String>): TerminalScreenState {
        val lines = lineTexts.mapIndexed { row, text ->
            TerminalLine(
                row = row,
                cells = text.padEnd(cols).take(cols).map { ch ->
                    TerminalLine.Cell(char = ch, fgColor = Color.White, bgColor = Color.Black)
                },
                softWrapped = false,
            )
        }
        return TerminalScreenState(
            TerminalSnapshot(
                lines = lines,
                scrollback = emptyList(),
                cursorRow = 0,
                cursorCol = 0,
                cursorVisible = true,
                cursorBlink = true,
                cursorShape = CursorShape.BLOCK,
                terminalTitle = "",
                rows = lines.size,
                cols = cols,
                timestamp = 0L,
                sequenceNumber = 1L,
            ),
        )
    }

    @Test
    fun `tmux vertical split pane unwraps and underlines 7-row OAuth URL inside left pane without leaking right`() {
        // 80-col screen split by `│` at col 39: left pane is cols 0..38 (width 39), right pane is cols 40..79 (width 40).
        // Notice rows 2 and 3 in the left pane are pure base64/alphanumeric with NO `/#?&=` characters!
        val leftUrlParts = listOf(
            "https://accounts.example.com/oauth2/au",
            "thorize?client_id=9d1c250ae61b44d988ed",
            "5944d1962f5e&code_challenge=TVz0xSGkvQ",
            "A3ysgwkLVqmyAmrHKoWG7636kwn5HRlKwAbCdE",
            "fGhIjKlMnOpQrStUvWxYz0123456789AbCdEfG",
            "hIjKlMnOpQrStUvWxYz&state=paneLeftDone",
        )
        // Pad each left piece except last to exact 39 cols (touching `│` at col 39).
        val leftRows = listOf(
            "https://accounts.example.com/oauth2/aut", // 39
            "horize?client_id=9d1c250ae61b44d988ed59", // 39
            "44d1962f5eAbCdEfGhIjKlMnOpQrStUvWxYz012", // 39 (pure alnum! No /#?&=)
            "3456789TVz0xSGkvQA3ysgwkLVqmyAmrHKoWG76", // 39 (pure alnum! No /#?&=)
            "36kwn5HRlKwAbCdEfGhIjKlMnOpQrStUvWxYz99", // 39 (pure alnum! No /#?&=)
            "8877665544332211&state=paneLeftComplete", // 39
            "TailEnd123                             ", // 10 chars + spaces
        )
        val expectedLeftUrl = leftRows.joinToString("") { it.trim() }
        val rightUrl = "https://right-pane.example.org/status"

        val screen = listOf(
            "${"left shell$".padEnd(39)}│${"right shell$".padEnd(40)}",
            "${leftRows[0]}│${" $rightUrl".padEnd(40)}",
            "${leftRows[1]}│${" normal log output on right".padEnd(40)}",
            "${leftRows[2]}│${" more right-pane prose".padEnd(40)}",
            "${leftRows[3]}│${" build green".padEnd(40)}",
            "${leftRows[4]}│${" waiting for input".padEnd(40)}",
            "${leftRows[5]}│${" ".padEnd(40)}",
            "${leftRows[6]}│${" ".padEnd(40)}",
        )
        assertEquals(leftUrlParts.isNotEmpty(), true)
        val state = screenState(80, screen)

        val tapFailures = mutableListOf<String>()
        val underlineFailures = mutableListOf<String>()
        for (r in 1..7) {
            val rowEndExclusive = if (r < 7) 39 else 10
            val detected = state.getDetectedUrlRow(r, autoDetectUrls = true)
            for (c in 0 until rowEndExclusive) {
                val tapped = state.getHyperlinkUrlAt(r, c, autoDetectUrls = true)
                if (tapped != expectedLeftUrl) {
                    tapFailures += "row=$r col=$c -> $tapped"
                    break
                }
                if (detected?.get(c) != expectedLeftUrl) {
                    underlineFailures += "row=$r col=$c -> ${detected?.get(c)}"
                    break
                }
            }
        }
        assertEquals("Left pane tap failures: $tapFailures", emptyList<String>(), tapFailures)
        assertEquals("Left pane underline failures: $underlineFailures", emptyList<String>(), underlineFailures)

        // Right pane URL resolves independently and border cell itself is not a link.
        assertNull(state.getHyperlinkUrlAt(1, 39, autoDetectUrls = true))
        assertEquals(rightUrl, state.getHyperlinkUrlAt(1, 45, autoDetectUrls = true))
    }

    @Test
    fun `centered wide-margin TUI dialog box wider than 4 cols from edges unwraps and underlines multi-row URL`() {
        // 100-col screen, centered modal with 20-col left/right margins (URL in cols 20..79, width 60).
        val margin = " ".repeat(20)
        val pieces = listOf(
            "https://login.example.com/device/authorize?client_id=haven99", // 60
            "&code_challenge=HWzHe69nhm5Y6jykHKMAY4PBt4v7pqoXBazmIdEY8Dc1", // 60
            "234567890AbCdEfGhIjKlMnOpQrStUvWxYzAbCdEfGhIjKlMnOpQrStUvWxY", // 60 (pure alnum)
            "z9876543210ZyXwVuTsRqPoNmLkJiHgFeDcBa9876543210AbCdEfGhIjKlM", // 60 (pure alnum)
            "nOpQrStUvWxYz012345&scope=profile+email&state=modalDone12345", // 60
            "FinalTailToken99".padEnd(60),
        )
        val expectedUrl = pieces.joinToString("") { it.trim() }
        val screen = buildList {
            add(" ".repeat(100))
            add("${margin}Open this link to sign in:${" ".repeat(54)}")
            for (p in pieces) add(margin + p + margin)
            add(" ".repeat(100))
        }
        val state = screenState(100, screen)

        for (r in 2..7) {
            val lastCol = if (r < 7) 79 else 20 + "FinalTailToken99".length - 1
            val detected = state.getDetectedUrlRow(r, autoDetectUrls = true)
            assertEquals("tap row $r", expectedUrl, state.getHyperlinkUrlAt(r, 25, autoDetectUrls = true))
            assertEquals("tap row $r end", expectedUrl, state.getHyperlinkUrlAt(r, lastCol, autoDetectUrls = true))
            assertEquals("underline row $r", expectedUrl, detected?.get(25))
            assertEquals("underline row $r end", expectedUrl, detected?.get(lastCol))
        }

        // Guard: a single-line 45-char indented URL followed by a single-word heading at the same indent must NOT glue.
        val nonWrappedUrl = "https://example.com/some/forty-five/char/path"
        val nonWrapScreen = listOf(
            margin + nonWrappedUrl.padEnd(80),
            margin + "Summary".padEnd(80),
        )
        val nonWrapState = screenState(100, nonWrapScreen)
        assertEquals(nonWrappedUrl, nonWrapState.getHyperlinkUrlAt(0, 25, autoDetectUrls = true))
        assertNull(nonWrapState.getHyperlinkUrlAt(1, 22, autoDetectUrls = true))
    }

    @Test
    fun `CLI hard-wrap mid-commit-SHA followed by prose joins and underlines SHA tail without gluing English words`() {
        val fullShaUrl = "https://github.com/GlassHaven/Haven/commit/b85366a4f315c37442505a3fa463f4d63d1d6dd0"
        // 80-col screen, CLI wraps paragraph at ~74 cols:
        val screen = listOf(
            "  Landed in https://github.com/GlassHaven/Haven/commit/b85366a4f315c374425", // ends at col 74 (6 cols left)
            "  05a3fa463f4d63d1d6dd0 to guard remote backup pushes.",
        )
        val state = screenState(80, screen)

        assertEquals(fullShaUrl, state.getHyperlinkUrlAt(0, 20, autoDetectUrls = true))
        assertEquals(fullShaUrl, state.getHyperlinkUrlAt(1, 5, autoDetectUrls = true))
        assertNull(state.getHyperlinkUrlAt(1, 26, autoDetectUrls = true))

        // Underlines match tap boundaries on both rows!
        val row0Detected = state.getDetectedUrlRow(0, autoDetectUrls = true)
        val row1Detected = state.getDetectedUrlRow(1, autoDetectUrls = true)
        assertEquals(fullShaUrl, row0Detected?.get(12))
        assertEquals(fullShaUrl, row1Detected?.get(2))
        assertEquals(fullShaUrl, row1Detected?.get(22))
        assertNull(row1Detected?.get(23))

        // Guard: ordinary English words after a URL at the end of a line must NEVER glue.
        val proseScreen = listOf(
            "  Updated https://github.com/GlassHaven/Haven/tree/main/feature/terminal",
            "  and verified unit tests pass.",
        )
        val proseState = screenState(80, proseScreen)
        assertEquals(
            "https://github.com/GlassHaven/Haven/tree/main/feature/terminal",
            proseState.getHyperlinkUrlAt(0, 20, autoDetectUrls = true),
        )
        assertNull(proseState.getHyperlinkUrlAt(1, 3, autoDetectUrls = true))
    }

    @Test
    fun `wrapped URL containing balanced parentheses inside Bash tool call preserves parens and underlines both rows`() {
        val expected = "https://en.wikipedia.org/wiki/Function_(mathematics)"
        val screen = listOf(
            "● Bash(curl https://en.wikipedia.org/wiki/Function_(mathe",
            "  ⎿  matics))",
        )
        val state = screenState(80, screen)

        assertEquals(expected, state.getHyperlinkUrlAt(0, 20, autoDetectUrls = true))
        assertEquals(expected, state.getHyperlinkUrlAt(1, 6, autoDetectUrls = true))
        assertEquals(expected, state.getDetectedUrlRow(0, autoDetectUrls = true)?.get(20))
        assertEquals(expected, state.getDetectedUrlRow(1, autoDetectUrls = true)?.get(6))
        // The outer closing `)` of `Bash(...)` at col 12 of row 1 must NOT be underlined.
        assertNull(state.getDetectedUrlRow(1, autoDetectUrls = true)?.get(12))
    }

    @Test
    fun `mid-filename hard wrap (#491) underlines continuation row as well as resolving tap`() {
        val expected = "https://glassontin.github.io/sufficit/cases-recorded/gs-equilibrium.html"
        val screen = listOf(
            "  at https://glassontin.github.io/sufficit/cases-recorded/gs-e ",
            "  quilibrium.html, flux surfaces and all.                      ",
        )
        val state = screenState(63, screen)

        assertEquals(expected, state.getHyperlinkUrlAt(0, 10, autoDetectUrls = true))
        assertEquals(expected, state.getHyperlinkUrlAt(1, 5, autoDetectUrls = true))
        assertEquals(expected, state.getDetectedUrlRow(0, autoDetectUrls = true)?.get(10))
        assertEquals(expected, state.getDetectedUrlRow(1, autoDetectUrls = true)?.get(2))
        assertEquals(expected, state.getDetectedUrlRow(1, autoDetectUrls = true)?.get(16))
        // Trailing comma at col 17 and prose after it must not be underlined.
        assertNull(state.getDetectedUrlRow(1, autoDetectUrls = true)?.get(17))
    }
}
