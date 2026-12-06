package org.connectbot.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rows a grow backfills from scrollback must come back in the terminal's
 * default colours, not as solid rectangles.
 *
 * Scrollback stores resolved RGB, so a default-coloured blank line went out as
 * whatever RGB the default was at push time and came back as an explicit
 * colour. The renderer paints any background that differs from the current
 * default, so the restored rows showed as a block whenever that RGB no longer
 * matched: always for output that arrived before the first setDefaultColors
 * (native started on libvterm's stock black), and after any theme change.
 * Seen on RouterOS: its login scrolls blank lines off the 80x24 connect-time
 * grid, and the tab-mount grow restored them as an 80-column black block.
 */
@RunWith(AndroidJUnit4::class)
class BackfillDefaultColorTest {

    private val schemeFg = Color(0xFFC0C0C0.toInt())
    private val schemeBg = Color(0xFF1A1B2E.toInt())

    private fun settledLines(e: TerminalEmulatorImpl): List<TerminalLine> {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        e.processPendingUpdates()
        return e.snapshot.value.lines
    }

    /** 23x51 grid in the scheme colours; 20 blank lines go to scrollback, then a prompt. */
    private fun emulatorWithBlankScrollback(): TerminalEmulatorImpl {
        val e = TerminalEmulatorFactory.create(
            initialRows = 23,
            initialCols = 51,
            defaultForeground = schemeFg,
            defaultBackground = schemeBg,
        ) as TerminalEmulatorImpl
        e.writeInput(("\r\n".repeat(42) + "> ").toByteArray())
        settledLines(e)
        assertEquals("precondition: 20 lines in scrollback", 20, e.snapshot.value.scrollback.size)
        return e
    }

    private fun assertNoPaintedRows(lines: List<TerminalLine>, background: Color) {
        val painted = lines.indices.filter { row -> lines[row].cells.any { it.bgColor != background } }
        assertEquals("rows with a non-default background", emptyList<Int>(), painted)
    }

    @Test
    fun `backfilled rows keep the default background from construction`() {
        val e = emulatorWithBlankScrollback()

        e.resize(40, 51)

        assertNoPaintedRows(settledLines(e), schemeBg)
    }

    @Test
    fun `backfilled rows follow a theme applied after they were pushed`() {
        val e = emulatorWithBlankScrollback()
        val themedBg = Color(0xFF002B36.toInt())
        e.setDefaultColors(schemeFg.toArgb(), themedBg.toArgb())

        e.resize(40, 51)

        assertNoPaintedRows(settledLines(e), themedBg)
    }

    @Test
    fun `backfilled rows follow a theme applied after width reflow`() {
        val e = emulatorWithBlankScrollback()
        val themedBg = Color(0xFF002B36.toInt())
        e.setDefaultColors(schemeFg.toArgb(), themedBg.toArgb())

        // Width reflow rewrites scrollback lines via reflowScrollbackLocked before growing height.
        e.resize(23, 30)
        e.resize(40, 60)

        assertNoPaintedRows(settledLines(e), themedBg)
    }

    @Test
    fun `explicit RGB matching initial default background is preserved across theme change`() {
        val e = TerminalEmulatorFactory.create(
            initialRows = 5,
            initialCols = 20,
            defaultForeground = schemeFg,
            defaultBackground = schemeBg,
        ) as TerminalEmulatorImpl
        // Paint explicit 24-bit RGB (26, 27, 46 == 0x1A1B2E == schemeBg) on line 0 and scroll it into scrollback.
        e.writeInput("\u001b[48;2;26;27;46mEXP\u001b[0m\r\n1\r\n2\r\n3\r\n4\r\n5".toByteArray())
        settledLines(e)

        val themedBg = Color(0xFF002B36.toInt())
        e.setDefaultColors(schemeFg.toArgb(), themedBg.toArgb())
        e.resize(8, 20)

        val lines = settledLines(e)
        val expRow = lines.first { it.text.startsWith("EXP") }
        assertEquals("explicit RGB cell keeps 0x1A1B2E", schemeBg, expRow.cells[0].bgColor)
        assertEquals("unpainted trailing cell follows new theme", themedBg, expRow.cells[5].bgColor)
    }
}
