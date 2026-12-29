package org.connectbot.terminal

import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * An OSC 8 link must go when other text takes its cells, and stay when it is
 * drawn again. The frames copy the bytes that tmux 3.6 sends: each redraw is a
 * synchronized update that writes every row and ends it with an erase in line.
 */
@RunWith(AndroidJUnit4::class)
class StaleHyperlinkTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private val url = "https://a.example/603"
    private val link = "\u001B]8;id=tmux1;$url\u001B\\$url\u001B]8;;\u001B\\"
    private val chat = (0 until ROWS).map { if (it == LINK_ROW) "  $link. Run nothing else" else "chat line $it" }
    private val reply = (0 until ROWS).map { "${100 + it}. Biscotti are baked twice to become crunchy." }

    private fun frame(lines: List<String>): String = lines.joinToString(
        separator = "\r\n",
        prefix = "\u001B[?2026h\u001B[?25l\u001B[H",
        postfix = "\u001B[?25h\u001B[1;1H\u001B[?2026l",
    ) { "$it\u001B[K" }

    private fun terminal(alternateScreen: Boolean = true): TerminalEmulatorImpl {
        val emulator = TerminalEmulatorFactory.create(initialRows = ROWS, initialCols = COLS) as TerminalEmulatorImpl
        if (alternateScreen) emulator.write("\u001B[?1049h")
        return emulator
    }

    private fun TerminalEmulatorImpl.write(text: String) = writeInput(text.toByteArray())

    private fun TerminalEmulatorImpl.settled(): TerminalSnapshot {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        processPendingUpdates()
        return snapshot.value
    }

    /** The text under each link, by row. */
    private fun TerminalSnapshot.links(): Map<Int, String> = lines.withIndex().mapNotNull { (row, line) ->
        val cols = line.cells.indices.filter { line.getHyperlinkUrlAt(it) != null }
        if (cols.isEmpty()) null else row to cols.map { line.cells[it].char }.joinToString("").trimEnd()
    }.toMap()

    private fun showChat(alternateScreen: Boolean = true): TerminalEmulatorImpl {
        val emulator = terminal(alternateScreen)
        emulator.write(frame(chat))
        assertEquals(mapOf(LINK_ROW to url), emulator.settled().links())
        return emulator
    }

    @Test
    fun `text written over a link removes it`() {
        val emulator = showChat()
        emulator.write(frame(reply))
        assertEquals(emptyMap<Int, String>(), emulator.settled().links())
    }

    @Test
    fun `text written over a link in the same update removes it`() {
        val emulator = showChat()
        emulator.write(frame(chat))
        emulator.write(frame(reply))
        assertEquals(emptyMap<Int, String>(), emulator.settled().links())
    }

    @Test
    fun `text written over a link in the same write removes it`() {
        val emulator = terminal()
        emulator.write(frame(chat) + frame(reply))
        assertEquals(emptyMap<Int, String>(), emulator.settled().links())
    }

    @Test
    fun `erase and other text remove a link in the same write`() {
        for (erase in listOf("\u001B[${LINK_ROW + 1};1H\u001B[2K", "\u001B[2J", "\u001B[1;1H\u001B[J")) {
            val emulator = terminal()
            emulator.write(frame(chat) + erase + "\u001B[${LINK_ROW + 1};1Hplain words that are long enough")
            assertEquals(emptyMap<Int, String>(), emulator.settled().links())
        }
    }

    @Test
    fun `scroll region with new text removes a link`() {
        val scrollAndFill = "\u001B[1;${ROWS - 1}r\u001B[${ROWS - 1}S" + frame(reply) + "\u001B[1;${ROWS}r"
        for (sameUpdate in listOf(false, true)) {
            val emulator = showChat()
            if (sameUpdate) emulator.write(frame(chat))
            emulator.write(scrollAndFill)
            assertEquals(emptyMap<Int, String>(), emulator.settled().links())
        }
    }

    @Test
    fun `resize removes a link from the text that replaces it`() {
        for ((rows, cols) in listOf(ROWS - 4 to COLS, ROWS + 4 to COLS, ROWS to COLS - 10, ROWS to COLS + 10)) {
            val emulator = showChat()
            // The redraw can come before the resize or after it, always in one update.
            emulator.write(frame(reply))
            emulator.resize(rows, cols)
            assertEquals("$rows x $cols", emptyMap<Int, String>(), emulator.settled().links())

            val unsettled = terminal()
            unsettled.write(frame(chat) + frame(reply))
            unsettled.resize(rows, cols)
            assertEquals("$rows x $cols", emptyMap<Int, String>(), unsettled.settled().links())

            val redrawn = showChat()
            redrawn.resize(rows, cols)
            redrawn.write(frame(chat.take(rows)))
            redrawn.write(frame(reply.take(rows)))
            assertEquals("$rows x $cols", emptyMap<Int, String>(), redrawn.settled().links())
        }
    }

    @Test
    fun `color change does not keep a link under new text`() {
        val emulator = showChat()
        emulator.write(frame(reply))
        emulator.applyColorScheme(IntArray(16) { 0xFF000000.toInt() + it }, 0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        assertEquals(emptyMap<Int, String>(), emulator.settled().links())
    }

    @Test
    fun `text scrolled into history does not take an old link`() {
        for (sameUpdate in listOf(false, true)) {
            val emulator = showChat(alternateScreen = false)
            if (sameUpdate) emulator.write(frame(chat))
            emulator.write("\u001B[H\u001B[2J" + (1..3 * ROWS).joinToString("\r\n") { "$it. plain words that are long enough" })
            val snapshot = emulator.settled()
            val linked = (snapshot.scrollback + snapshot.lines)
                .filter { line -> line.semanticSegments.any { it.semanticType == SemanticType.HYPERLINK } }
                .map { it.text.trim() }
            assertEquals(emptyList<String>(), linked)
        }
    }

    @Test
    fun `a link drawn again stays`() {
        val emulator = showChat()
        emulator.write(frame(chat))
        assertEquals(mapOf(LINK_ROW to url), emulator.settled().links())
        emulator.write(frame(reply) + frame(chat))
        assertEquals(mapOf(LINK_ROW to url), emulator.settled().links())
        emulator.write(frame(reply))
        emulator.write(frame(chat))
        assertEquals(mapOf(LINK_ROW to url), emulator.settled().links())
    }

    @Test
    fun `a link that is not touched stays`() {
        val emulator = showChat()
        emulator.applyColorScheme(IntArray(16) { 0xFF000000.toInt() + it }, 0xFFFFFFFF.toInt(), 0xFF000000.toInt())
        assertEquals(mapOf(LINK_ROW to url), emulator.settled().links())
        for ((rows, cols) in listOf(ROWS + 4 to COLS, ROWS to COLS, ROWS to COLS + 10, ROWS to COLS)) {
            emulator.resize(rows, cols)
            assertEquals("$rows x $cols", mapOf(LINK_ROW to url), emulator.settled().links())
        }
        emulator.write("\u001B[${LINK_ROW + 3};1Hother row")
        assertEquals(mapOf(LINK_ROW to url), emulator.settled().links())
    }

    @Test
    fun `a link after wide characters stays when only the text after it changes`() {
        val emulator = terminal()
        emulator.write("你好 $link one\r\u001B[${5 + url.length + 2}Gtwo")
        assertEquals(1, emulator.settled().lines[0].getSegmentsOfType(SemanticType.HYPERLINK).size)
    }

    @Test
    fun `a link scrolled into history stays`() {
        val emulator = showChat(alternateScreen = false)
        emulator.write("\u001B[$ROWS;1H" + "\r\n".repeat(ROWS))
        val linked = emulator.settled().scrollback.filter { it.getHyperlinkUrlAt(2) == url }
        assertEquals(listOf("  $url. Run nothing else"), linked.map { it.text.trimEnd() })
    }

    @Test
    fun `a link ends with its text when the cursor moves before the link closes`() {
        val open = "\u001B]8;id=tmux1;$url\u001B\\"
        val close = "\u001B]8;;\u001B\\"
        for (move in listOf("\u001B[10;5H", "\u001B[4;40H", "\u001B[2;5H", "\u001B[4;1H", "\r\n")) {
            val emulator = terminal()
            emulator.write(frame(reply))
            emulator.settled()
            emulator.write("\u001B[4;3H${open}end link${move}${close}ok")
            assertEquals(move, mapOf(3 to "end link"), emulator.settled().links())
        }
        val emulator = terminal()
        emulator.write(frame(reply))
        emulator.write("\u001B[4;3H${open}\u001B[8;1H${close}text")
        assertEquals("no text", emptyMap<Int, String>(), emulator.settled().links())
    }

    @Test
    fun `a link at the end of a shell screen ends with its text after a scroll`() {
        val emulator = terminal(alternateScreen = false)
        emulator.write("\r\n".repeat(ROWS - 1) + "\u001B]8;;$url\u001B\\end link\r\n\u001B]8;;\u001B\\text")
        assertEquals(mapOf(ROWS - 2 to "end link"), emulator.settled().links())
    }

    @Test
    fun `tap on an answer reaches the question, not an old link`() {
        val opened = mutableListOf<String>()
        val taps = mutableListOf<Int>()
        val emulator = terminal()
        composeTestRule.setContent {
            Terminal(
                terminalEmulator = emulator,
                onHyperlinkClick = { opened += it },
                gestureCallback = object : TerminalGestureCallback {
                    override fun onTap(col: Int, row: Int): Boolean {
                        taps += row
                        return true
                    }
                },
            )
        }
        composeTestRule.waitForIdle()
        val size = emulator.dimensions
        fun screen(text: String) = frame(List(size.rows) { text })
        val linkRow = "\u001B]8;;$url\u001B\\${"x".repeat(size.columns - 1)}\u001B]8;;\u001B\\"

        // Positive control: the same tap opens a link that is on the screen.
        composeTestRule.runOnIdle {
            emulator.write(screen(linkRow))
            emulator.processPendingUpdates()
        }
        composeTestRule.onRoot().performTouchInput { click() }
        composeTestRule.runOnIdle { assertEquals(listOf(url) to emptyList<Int>(), opened.toList() to taps.toList()) }

        composeTestRule.runOnIdle {
            emulator.write(screen(linkRow))
            emulator.write(screen("1. " + "Round loaf ".repeat(20).take(size.columns - 4)))
            emulator.processPendingUpdates()
        }
        composeTestRule.onRoot().performTouchInput {
            advanceEventTime(1000)
            click()
        }
        composeTestRule.runOnIdle {
            assertEquals("The tap opened an old link", listOf(url), opened.toList())
            assertTrue("The tap did not reach the question", taps.isNotEmpty())
        }

        // A link above the answers, and a changed cell below them, leave the answers alone.
        val before = taps.size
        composeTestRule.runOnIdle {
            emulator.write("\u001B[1;1H\u001B]8;;$url\u001B\\a link\u001B[${size.rows};1H\u001B]8;;\u001B\\text")
            emulator.processPendingUpdates()
        }
        composeTestRule.onRoot().performTouchInput {
            advanceEventTime(1000)
            click()
        }
        composeTestRule.runOnIdle {
            assertEquals("The tap opened a link from another row", listOf(url), opened.toList())
            assertEquals("The tap did not reach the question", before + 1, taps.size)
        }
    }

    private companion object {
        const val ROWS = 12
        const val COLS = 60
        const val LINK_ROW = 7
    }
}
