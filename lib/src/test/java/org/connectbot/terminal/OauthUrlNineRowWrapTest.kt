/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A Claude Code OAuth URL as it actually appeared in a 54-column Haven tab:
 * hard-wrapped by the emitting CLI across **nine** rows, none marked
 * softWrapped. Reported from the device — tapping it opened an incomplete URL.
 *
 * Nine rows matters. [UrlBlobDetector] finds its anchor (the row carrying the
 * scheme) by walking UP from the tap, and that walk is capped, so a tap far
 * enough below the `https://` row cannot see it. Every row of a wrapped URL is
 * equally tappable to a user, so a cap on the upward walk is a cap on where you
 * are allowed to tap — which is not a distinction anyone makes when aiming at a
 * link.
 */
class OauthUrlNineRowWrapTest {

    private val cols = 54

    private val rows = listOf(
        "https://claude.com/cai/oauth/authorize?code=true&clien",
        "t_id=9d1c250a-e61b-44d9-88ed-5944d1962f5e&response_typ",
        "e=code&redirect_uri=https%3A%2F%2Fplatform.claude.com%",
        "2Foauth%2Fcode%2Fcallback&scope=org%3Acreate_api_key+u",
        "ser%3Aprofile+user%3Ainference+user%3Asessions%3Aclaud",
        "e_code+user%3Amcp_servers+user%3Afile_upload&code_chal",
        "lenge=TVz0xSGkvQA3ysgwkLVqmyAmrHKoWG7636kwn5HRlKw&code",
        "_challenge_method=S256&state=QE_KuxEbS0q-8vqCiat221D7i",
        "9Qt9KIPJNk34RB7NyQ",
    )

    private val fullUrl = rows.joinToString("").trim()

    private fun state(): TerminalScreenState {
        val lines = rows.mapIndexed { i, text ->
            TerminalLine(
                row = i,
                cells = text.padEnd(cols).map { ch ->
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
                sequenceNumber = 0L,
            ),
        )
    }

    @Test
    fun `tapping the scheme row yields the whole url`() {
        val url = state().getHyperlinkUrlAt(row = 0, col = 10, autoDetectUrls = true)
        assertEquals(fullUrl, url)
    }

    /**
     * The report: a tap on any row of the wrapped URL must open the same URL.
     * Reported per-row so a failure names exactly which taps are broken rather
     * than just "not equal".
     */
    @Test
    fun `tapping any row of the wrapped url yields the whole url`() {
        val s = state()
        val broken = rows.indices.mapNotNull { row ->
            val got = s.getHyperlinkUrlAt(row = row, col = 5, autoDetectUrls = true)
            if (got == fullUrl) {
                null
            } else {
                "row $row -> " + (got?.let { "${it.length} of ${fullUrl.length} chars" } ?: "null")
            }
        }
        assertEquals("rows whose tap did not resolve the full URL: $broken", emptyList<String>(), broken)
    }

    @Test
    fun `padded 49-col 15-row Google OAuth URL in TUI box keeps full URL on every cell and underline row`() {
        val ceefaxCols = 49
        val ceefaxScreen = listOf(
            "                                                 ",
            "     ▄▀▀▄                                        ",
            "    ▀▀▀▀▀▀                                       ",
            "   ▀▀▀▀▀▀▀▀                                      ",
            "  ▄▀▀    ▀▀▄                                     ",
            " ▄▀▀      ▀▀▄                                    ",
            "                                                 ",
            " Open the URL below in your browser:             ",
            " ─────────────────────────────────────────────── ",
            " https://accounts.google.com/o/oauth2/auth?acces ",
            " s_type=offline&client_id=1071006060591-tmhssin2 ",
            " h21lcre235vtolojh4g403ep.apps.googleusercontent ",
            " .com&code_challenge=HWzHe69nhm5Y6jykHKMAY4PBt4v ",
            " 7pqoXBazmIdEY8Dc&code_challenge_method=S256&pro ",
            " mpt=consent&redirect_uri=https%3A%2F%2Fantigrav ",
            " ity.google%2Foauth-callback&response_type=code& ",
            " scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2 ",
            " Fcloud-platform+https%3A%2F%2Fwww.googleapis.co ",
            " m%2Fauth%2Fuserinfo.email+https%3A%2F%2Fwww.goo ",
            " gleapis.com%2Fauth%2Fuserinfo.profile+https%3A% ",
            " 2F%2Fwww.googleapis.com%2Fauth%2Fcclog+https%3A ",
            " %2F%2Fwww.googleapis.com%2Fauth%2Fexperimentsan ",
            " dconfigs+https%3A%2F%2Fwww.googleapis.com%2Faut ",
            " h%2Faicode+openid&state=y4reLZmWzes34syIVr_kVA  ",
            " ─────────────────────────────────────────────── ",
            "                                                 ",
            " After authenticating, copy the code displayed in",
            " the browser and paste it below:                 ",
            "                                                 ",
            " authorization code...                           ",
            "                                                 ",
            "                                                 ",
            "  shift+up/down Navigate                         ",
            "                                                 ",
            "                                                 ",
            "                                                 ",
            "[ceefax] 0:agy*        \"msi-z790\" 16:10 06-Dec-26",
        )
        val expectedUrl = ceefaxScreen.subList(9, 24).joinToString("") { it.trim() }
        val lines = ceefaxScreen.mapIndexed { i, text ->
            TerminalLine(
                row = i,
                cells = text.padEnd(ceefaxCols).map { ch ->
                    TerminalLine.Cell(char = ch, fgColor = Color.White, bgColor = Color.Black)
                },
                softWrapped = false,
            )
        }
        val screenState = TerminalScreenState(
            TerminalSnapshot(
                lines = lines,
                scrollback = emptyList(),
                cursorRow = 32,
                cursorCol = 24,
                cursorVisible = false,
                cursorBlink = true,
                cursorShape = CursorShape.BLOCK,
                terminalTitle = "ian@msi-z790: ~",
                rows = lines.size,
                cols = ceefaxCols,
                timestamp = 0L,
                sequenceNumber = 1L,
            ),
        )

        val tapFailures = mutableListOf<String>()
        val underlineFailures = mutableListOf<String>()
        for (r in 9..23) {
            val lastUrlCol = if (r == 23) 46 else 47
            val detectedRow = screenState.getDetectedUrlRow(r, autoDetectUrls = true)
            for (c in 1..lastUrlCol) {
                val tapped = screenState.getHyperlinkUrlAt(r, c, autoDetectUrls = true)
                if (tapped != expectedUrl) {
                    tapFailures += "row=$r col=$c -> ${tapped ?: "null"}"
                    break
                }
                if (detectedRow?.get(c) != expectedUrl) {
                    underlineFailures += "row=$r col=$c -> ${detectedRow?.get(c) ?: "null"}"
                    break
                }
            }
        }
        assertEquals("Tap failures: $tapFailures", emptyList<String>(), tapFailures)
        assertEquals("Underline cache failures: $underlineFailures", emptyList<String>(), underlineFailures)

        // Prose and separator rows around the box must never resolve to a URL.
        assertEquals(null, screenState.getHyperlinkUrlAt(7, 10, autoDetectUrls = true))
        assertEquals(null, screenState.getHyperlinkUrlAt(8, 10, autoDetectUrls = true))
        assertEquals(null, screenState.getHyperlinkUrlAt(24, 10, autoDetectUrls = true))
        assertEquals(null, screenState.getHyperlinkUrlAt(26, 10, autoDetectUrls = true))
    }

    @Test
    fun `ceefax 54-col screen resolves and underlines past row ending in hostname dot`() {
        val cols54 = 54
        // Live 43x54 "ceefax" viewport captured on physical device (CPH2655):
        // row 15 wraps right after the dot in `www.googleapis.` (`charAt(52) == '.'`),
        // and rows 11, 17, 18, 19 start with bare-domain substrings.
        val screen54 = listOf(
            "                                                      ",
            "     ▄▀▀▄                                             ",
            "    ▀▀▀▀▀▀                                            ",
            "   ▀▀▀▀▀▀▀▀                                           ",
            "  ▄▀▀    ▀▀▄                                          ",
            " ▄▀▀      ▀▀▄                                         ",
            "                                                      ",
            " Open the URL below in your browser:                  ",
            " ──────────────────────────────────────────────────── ",
            " https://accounts.google.com/o/oauth2/auth?access_typ ",
            " e=offline&client_id=1071006060591-tmhssin2h21lcre235 ",
            " vtolojh4g403ep.apps.googleusercontent.com&code_chall ",
            " enge=HWzHe69nhm5Y6jykHKMAY4PBt4v7pqoXBazmIdEY8Dc&cod ",
            " e_challenge_method=S256&prompt=consent&redirect_uri= ",
            " https%3A%2F%2Fantigravity.google%2Foauth-callback&re ",
            " sponse_type=code&scope=https%3A%2F%2Fwww.googleapis. ",
            " com%2Fauth%2Fcloud-platform+https%3A%2F%2Fwww.google ",
            " apis.com%2Fauth%2Fuserinfo.email+https%3A%2F%2Fwww.g ",
            " oogleapis.com%2Fauth%2Fuserinfo.profile+https%3A%2F% ",
            " 2Fwww.googleapis.com%2Fauth%2Fcclog+https%3A%2F%2Fww ",
            " w.googleapis.com%2Fauth%2Fexperimentsandconfigs+http ",
            " s%3A%2F%2Fwww.googleapis.com%2Fauth%2Faicode+openid& ",
            " state=y4reLZmWzes34syIVr_kVA                         ",
            " ──────────────────────────────────────────────────── ",
            "                                                      ",
            " After authenticating, copy the code displayed in the ",
            " browser and paste it below:                          ",
        )
        val expectedUrl = screen54.subList(9, 23).joinToString("") { it.trim() }
        val lines = screen54.mapIndexed { i, text ->
            TerminalLine(
                row = i,
                cells = text.padEnd(cols54).map { ch ->
                    TerminalLine.Cell(char = ch, fgColor = Color.White, bgColor = Color.Black)
                },
                softWrapped = false,
            )
        }
        val screenState = TerminalScreenState(
            TerminalSnapshot(
                lines = lines,
                scrollback = emptyList(),
                cursorRow = 26,
                cursorCol = 0,
                cursorVisible = false,
                cursorBlink = true,
                cursorShape = CursorShape.BLOCK,
                terminalTitle = "ian@msi-z790: ~",
                rows = lines.size,
                cols = cols54,
                timestamp = 0L,
                sequenceNumber = 1L,
            ),
        )

        val tapFailures = mutableListOf<String>()
        val underlineFailures = mutableListOf<String>()
        for (r in 9..22) {
            val lastUrlCol = screen54[r].indexOfLast { !it.isWhitespace() }
            val detectedRow = screenState.getDetectedUrlRow(r, autoDetectUrls = true)
            for (c in 1..lastUrlCol) {
                val tapped = screenState.getHyperlinkUrlAt(r, c, autoDetectUrls = true)
                if (tapped != expectedUrl) {
                    tapFailures += "row=$r col=$c -> ${tapped ?: "null"}"
                    break
                }
                if (detectedRow?.get(c) != expectedUrl) {
                    underlineFailures += "row=$r col=$c -> ${detectedRow?.get(c) ?: "null"}"
                    break
                }
            }
        }
        assertEquals("Tap failures: $tapFailures", emptyList<String>(), tapFailures)
        assertEquals("Underline cache failures: $underlineFailures", emptyList<String>(), underlineFailures)
    }
}
