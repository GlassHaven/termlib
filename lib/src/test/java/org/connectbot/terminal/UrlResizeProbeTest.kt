/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class UrlResizeProbeTest {

    private fun finishAndClose(emulator: TerminalEmulatorImpl) {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        emulator.close()
    }

    @Test
    fun `temporary alt-screen resize unwraps TUI-clipped OAuth URL and restores dimensions`() = runBlocking {
        val fullUrl =
            "https://accounts.google.com/o/oauth2/auth?access_type=offline" +
                "&client_id=1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com" +
                "&code_challenge=STZVYiJHsXPLXFYsQwwul6vh9Jy2qcrgvO5F7v_jA3M" +
                "&code_challenge_method=S256&prompt=consent" +
                "&redirect_uri=https%3A%2F%2Fantigravity.google%2Foauth-callback" +
                "&response_type=code" +
                "&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fcloud-platform" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fuserinfo.email" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fuserinfo.profile" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fcclog" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fexperimentsandconfigs" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Faicode+openid" +
                "&state=Gfv4WTRIXFM69fVoQLxDqw"

        // In a 25x54 viewport (soft keyboard open), agy clips its scrollable box at row 19
        // (`(1-20 of 30 lines)`), cutting the URL off at `+https%3A%2F%2Fww`.
        val clippedUrlOnSmallViewport =
            "https://accounts.google.com/o/oauth2/auth?access_type=offline" +
                "&client_id=1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com" +
                "&code_challenge=STZVYiJHsXPLXFYsQwwul6vh9Jy2qcrgvO5F7v_jA3M" +
                "&code_challenge_method=S256&prompt=consent" +
                "&redirect_uri=https%3A%2F%2Fantigravity.google%2Foauth-callback" +
                "&response_type=code" +
                "&scope=https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fcloud-platform" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fuserinfo.email" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fuserinfo.profile" +
                "+https%3A%2F%2Fwww.googleapis.com%2Fauth%2Fcclog" +
                "+https%3A%2F%2Fww"

        lateinit var emulator: TerminalEmulatorImpl
        val observedResizes = mutableListOf<TerminalDimensions>()
        emulator = TerminalEmulatorFactory.create(
            initialRows = 25,
            initialCols = 54,
            onKeyboardInput = {},
            onResize = { dims ->
                observedResizes += dims
                if (dims.columns >= 1000) {
                    val wideScreen = "\u001b[2J\u001b[H Open the URL below in your browser:\r\n $fullUrl\r\n"
                    emulator.writeInput(wideScreen.toByteArray(Charsets.UTF_8))
                } else if (dims.rows == 25 && dims.columns == 54) {
                    val restored = "\u001b[2J\u001b[H Open the URL below:\r\n  (1-20 of 30 lines)\r\n"
                    emulator.writeInput(restored.toByteArray(Charsets.UTF_8))
                }
            },
        ) as TerminalEmulatorImpl

        // Enter alternate screen (as tmux and agy do) and draw the clipped 25x54 frame.
        emulator.writeInput(
            "\u001b[?1049h\u001b[2J\u001b[H $clippedUrlOnSmallViewport\r\n  (1-20 of 30 lines)\r\n"
                .toByteArray(Charsets.UTF_8),
        )
        emulator.processPendingUpdates()

        val resolved = emulator.probeUnwrappedUrlViaTemporaryResize(clippedUrlOnSmallViewport)

        assertEquals(fullUrl, resolved)
        assertEquals(TerminalDimensions(rows = 25, columns = 54), emulator.dimensions)
        assertFalse(emulator.urlProbeInFlight)
        assertEquals(
            listOf(
                TerminalDimensions(rows = 64, columns = 1024),
                TerminalDimensions(rows = 25, columns = 54),
            ),
            observedResizes,
        )
        assertEquals(54, emulator.snapshot.value.cols)
        assertEquals(25, emulator.snapshot.value.rows)
        finishAndClose(emulator)
    }

    @Test
    fun `issue 1006 - unclipped short wrapped URL skips PTY resize and forced probe still returns short URL`() = runBlocking {
        val base =
            "https://example.com/open/?vault=demo&file=Projects%2FExample%20Project" +
                "%2FMeeting%20Notes%2F2026%2F01-January%2F05-Monday%2FTeam%20Sync%2FFollow-ups%2F"
        val longUrl =
            base + "A%20much%20longer%20note%20title%20that%20wraps%20over%20several%20rows%20-%202026-01-05_09-00-00.md"
        val shortUrl = base + "Short%20note.md"

        fun renderReproFrame(cols: Int, clipIndicatorAfterShort: Boolean = false): String {
            val w = (cols - 4).coerceAtLeast(20)
            val sb = StringBuilder("\u001b[2J\u001b[H")
            sb.append("Mode: plain, wrap $w.\r\n\r\n")
            fun put(url: String, label: String, clipFooter: Boolean) {
                sb.append(label).append("\r\n")
                var i = 0
                while (i < url.length) {
                    val piece = url.substring(i, minOf(i + w, url.length))
                    sb.append("  ").append(piece).append("\r\n")
                    i += w
                }
                if (clipFooter) {
                    sb.append("  (1-10 of 25 lines)\r\n")
                } else {
                    sb.append("\r\n")
                }
            }
            put(longUrl, "1. LONG link", clipFooter = false)
            put(shortUrl, "2. SHORT link", clipFooter = clipIndicatorAfterShort)
            sb.append("Press Enter to exit.")
            return sb.toString()
        }

        val observedResizes = mutableListOf<TerminalDimensions>()
        lateinit var emulator: TerminalEmulatorImpl
        emulator = TerminalEmulatorFactory.create(
            initialRows = 27,
            initialCols = 112,
            autoDetectUrls = true,
            onKeyboardInput = {},
            onResize = { dims ->
                observedResizes += dims
                emulator.writeInput(renderReproFrame(dims.columns).toByteArray(Charsets.UTF_8))
            },
        ) as TerminalEmulatorImpl

        emulator.writeInput(("\u001b[?1049h" + renderReproFrame(112)).toByteArray(Charsets.UTF_8))
        emulator.processPendingUpdates()

        val state = TerminalScreenState(emulator.snapshot.value)
        assertEquals(shortUrl, state.getHyperlinkUrlAt(row = 8, col = 10, autoDetectUrls = true))
        assertEquals(shortUrl, state.getHyperlinkUrlAt(row = 9, col = 5, autoDetectUrls = true))

        // Gate 1: neither row of SHORT (nor LONG) is potentially clipped because both end mid-row
        // followed by a blank line -> tap handler and SmartCopy skip the PTY resize completely.
        assertFalse(state.isUrlPotentiallyClippedAt(row = 8, col = 10, autoDetectUrls = true))
        assertFalse(state.isUrlPotentiallyClippedAt(row = 9, col = 5, autoDetectUrls = true))
        assertFalse(emulator.isAltScreenUrlPotentiallyClipped(shortUrl))
        assertEquals(shortUrl, emulator.probeUnwrappedUrlViaTemporaryResize(shortUrl, tapRow = 8, tapCol = 10))
        assertEquals("unclipped URL must not send any PTY resize", emptyList<TerminalDimensions>(), observedResizes)

        // Gate 2: now place a TUI scrollbox clip indicator directly below SHORT so the 1024x64
        // PTY resize probe ACTUALLY fires, proving findMatchingUrlInSnapshot also refuses LONG.
        emulator.writeInput(
            renderReproFrame(112, clipIndicatorAfterShort = true).toByteArray(Charsets.UTF_8),
        )
        emulator.processPendingUpdates()
        assertTrue(emulator.isAltScreenUrlPotentiallyClipped(shortUrl))
        val probed = emulator.probeUnwrappedUrlViaTemporaryResize(shortUrl, tapRow = 9, tapCol = 5)
        assertTrue("expected temporary resize probe to execute when clip indicator is present", observedResizes.isNotEmpty())
        assertEquals(shortUrl, probed)
        finishAndClose(emulator)
    }

    @Test
    fun `probing short URL that is a strict prefix of a longer on-screen URL preserves short URL`() = runBlocking {
        val sharedBase =
            "https://example.com/workspace/projects/haven/documentation/architecture/2026/section-alpha/notes"
        val longerExtensionUrl = "$sharedBase/2026-12-23-detailed-appendix-and-follow-up.md"
        val strictPrefixShortUrl = sharedBase

        fun renderFrame(cols: Int, withClipFooter: Boolean): String {
            val w = (cols - 4).coerceAtLeast(20)
            val sb = StringBuilder("\u001b[2J\u001b[H")
            for ((idx, u) in listOf(longerExtensionUrl, strictPrefixShortUrl).withIndex()) {
                var i = 0
                while (i < u.length) {
                    sb.append("  ").append(u.substring(i, minOf(i + w, u.length))).append("\r\n")
                    i += w
                }
                if (withClipFooter && idx == 1) {
                    sb.append("  (1-8 of 20 lines)\r\n")
                } else {
                    sb.append("\r\n")
                }
            }
            return sb.toString()
        }

        val observedResizes = mutableListOf<TerminalDimensions>()
        lateinit var emulator: TerminalEmulatorImpl
        emulator = TerminalEmulatorFactory.create(
            initialRows = 20,
            initialCols = 60,
            autoDetectUrls = true,
            onKeyboardInput = {},
            onResize = { dims ->
                observedResizes += dims
                emulator.writeInput(renderFrame(dims.columns, withClipFooter = false).toByteArray(Charsets.UTF_8))
            },
        ) as TerminalEmulatorImpl

        emulator.writeInput(("\u001b[?1049h" + renderFrame(60, withClipFooter = true)).toByteArray(Charsets.UTF_8))
        emulator.processPendingUpdates()

        val resolved = emulator.probeUnwrappedUrlViaTemporaryResize(strictPrefixShortUrl)
        assertTrue("expected resize probe to run due to clip footer", observedResizes.isNotEmpty())
        assertEquals(strictPrefixShortUrl, resolved)
        finishAndClose(emulator)
    }

    @Test
    fun `two clipped URLs with identical visible prefix disambiguate by tap position and fall back when unpositioned`() = runBlocking {
        val clippedPrefix =
            "https://example.com/oauth/authorize?client_id=1071006060591&redirect_uri=https%3A%2F%2Fapp.example%2Fcb&state="
        val candidateFirstShort = clippedPrefix + "shortState123"
        val candidateSecondLong = clippedPrefix + "muchLongerStateValue9876543210"

        lateinit var emulator: TerminalEmulatorImpl
        emulator = TerminalEmulatorFactory.create(
            initialRows = 12,
            initialCols = 54,
            autoDetectUrls = true,
            onKeyboardInput = {},
            onResize = { dims ->
                if (dims.columns >= 1000) {
                    val wide = "\u001b[2J\u001b[H $candidateFirstShort\r\n $candidateSecondLong\r\n"
                    emulator.writeInput(wide.toByteArray(Charsets.UTF_8))
                } else {
                    val narrow =
                        "\u001b[2J\u001b[H $clippedPrefix\r\n  (1-3 of 10 lines)\r\n" +
                            " $clippedPrefix\r\n  (1-3 of 10 lines)\r\n"
                    emulator.writeInput(narrow.toByteArray(Charsets.UTF_8))
                }
            },
        ) as TerminalEmulatorImpl

        val initialNarrow =
            "\u001b[?1049h\u001b[2J\u001b[H $clippedPrefix\r\n  (1-3 of 10 lines)\r\n" +
                " $clippedPrefix\r\n  (1-3 of 10 lines)\r\n"
        emulator.writeInput(initialNarrow.toByteArray(Charsets.UTF_8))
        emulator.processPendingUpdates()

        // Positioned tap on the FIRST clipped URL resolves to the shorter first completion (not longest!).
        val firstResolved = emulator.probeUnwrappedUrlViaTemporaryResize(clippedPrefix, tapRow = 0, tapCol = 5)
        assertEquals(candidateFirstShort, firstResolved)

        // Positioned tap on the SECOND clipped URL resolves to the second completion.
        val stateAfterFirst = TerminalScreenState(emulator.snapshot.value)
        val secondAnchorRow = (2 until emulator.snapshot.value.rows).first { r ->
            stateAfterFirst.getHyperlinkUrlAt(r, 5, autoDetectUrls = true) == clippedPrefix
        }
        val secondResolved = emulator.probeUnwrappedUrlViaTemporaryResize(
            clippedPrefix,
            tapRow = secondAnchorRow,
            tapCol = 5,
        )
        assertEquals(candidateSecondLong, secondResolved)

        // Unpositioned call with two distinct completions falls back to initialUrl rather than guessing.
        val unpositioned = emulator.probeUnwrappedUrlViaTemporaryResize(clippedPrefix)
        assertEquals(clippedPrefix, unpositioned)
        finishAndClose(emulator)
    }
}
