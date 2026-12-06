/*
 * ConnectBot Terminal
 * Copyright 2026 Kenny Root
 * SPDX-License-Identifier: Apache-2.0
 */
package org.connectbot.terminal

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class UrlResizeProbeTest {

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
    }
}
