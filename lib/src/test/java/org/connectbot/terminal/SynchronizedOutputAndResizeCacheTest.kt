package org.connectbot.terminal

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.time.Duration

@RunWith(AndroidJUnit4::class)
class SynchronizedOutputAndResizeCacheTest {

    @Test
    fun decrqmMode2026ReportsSupportedResetAndSet() {
        val replies = mutableListOf<String>()
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 10,
            initialCols = 40,
            onKeyboardInput = { bytes -> replies.add(String(bytes, Charsets.UTF_8)) },
        )
        try {
            emulator.writeInput("\u001B[?2026\$p".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("\u001B[?2026;2\$y"), replies)

            replies.clear()
            emulator.writeInput("\u001B[?2026h\u001B[?2026\$p".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("\u001B[?2026;1\$y"), replies)

            replies.clear()
            emulator.writeInput("\u001B[?2026l\u001B[?2026\$p".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("\u001B[?2026;2\$y"), replies)
        } finally {
            emulator.close()
        }
    }

    @Test
    fun synchronizedUpdateHoldsCachedSnapshotUntilMode2026Reset() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 6, initialCols = 30) as TerminalEmulatorImpl
        try {
            emulator.writeInput("CACHED_FRAME".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()

            val seqBefore = emulator.snapshot.value.sequenceNumber
            assertTrue(emulator.snapshot.value.lines[0].text.startsWith("CACHED_FRAME"))

            // Begin DEC Mode 2026 synchronized update and stream intermediate scroll lines.
            emulator.writeInput("\u001B[?2026h\u001B[2J\u001B[H".toByteArray())
            for (i in 1..25) {
                emulator.writeInput("SCROLL_LINE_$i\r\n".toByteArray())
            }
            shadowOf(Looper.getMainLooper()).idle()

            // While Mode 2026 is active, the cached pre-redraw snapshot remains frozen.
            assertEquals(seqBefore, emulator.snapshot.value.sequenceNumber)
            assertTrue(
                "Expected cached frame during ?2026h, got '${emulator.snapshot.value.lines[0].text}'",
                emulator.snapshot.value.lines[0].text.startsWith("CACHED_FRAME"),
            )

            // End synchronized update with final frame content.
            emulator.writeInput("\u001B[2J\u001B[HFINAL_SETTLED_FRAME\u001B[?2026l".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()

            assertEquals(seqBefore + 1, emulator.snapshot.value.sequenceNumber)
            assertTrue(
                "Expected final frame after ?2026l, got '${emulator.snapshot.value.lines[0].text}'",
                emulator.snapshot.value.lines[0].text.startsWith("FINAL_SETTLED_FRAME"),
            )
        } finally {
            emulator.close()
        }
    }

    @Test
    fun synchronizedUpdateSafetyTimeoutFlushesIfResetNeverArrives() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 6, initialCols = 30) as TerminalEmulatorImpl
        try {
            emulator.writeInput("BEFORE_SYNC".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()

            emulator.writeInput("\u001B[?2026h\u001B[2J\u001B[HSTALLED_WITHOUT_RESET".toByteArray())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            assertTrue(emulator.snapshot.value.lines[0].text.startsWith("BEFORE_SYNC"))

            // Advance past safety timeout (300ms > 250ms cap) so stalled stream unblocks.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300))
            emulator.processPendingUpdates()
            assertTrue(
                "Expected safety timeout to flush stalled ?2026h stream, got '${emulator.snapshot.value.lines[0].text}'",
                emulator.snapshot.value.lines[0].text.startsWith("STALLED_WITHOUT_RESET"),
            )
        } finally {
            emulator.close()
        }
    }

    @Test
    fun widthResizePreservesCachedCellsAndCoalescesAltScreenRedrawStream() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 8, initialCols = 40) as TerminalEmulatorImpl
        try {
            // Enter alt-screen (like tmux) and render initial visible content.
            emulator.writeInput("\u001B[?1049h\u001B[HPROMPT_BEFORE_RESIZE_12345".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()
            assertTrue(emulator.snapshot.value.lines[0].text.startsWith("PROMPT_BEFORE_RESIZE_12345"))

            // Shrink width to 20 columns: cached cells should be adapted/clipped rather than blanked.
            emulator.resize(8, 20)
            val immediateCachedRow0 = emulator.currentLineTextForTesting(0)
            assertTrue(
                "Expected width-shrunk resize to retain clipped cached cells rather than blanking, got '$immediateCachedRow0'",
                immediateCachedRow0.startsWith("PROMPT_BEFORE_RESIZE"),
            )

            val seqAfterResize = emulator.snapshot.value.sequenceNumber
            // Simulate tmux streaming 40 intermediate scroll chunks 15ms apart (< quiet window) after SIGWINCH.
            for (i in 1..40) {
                emulator.writeInput("TMUX_SCROLL_$i\r\n".toByteArray())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(15))
            }
            emulator.writeInput("\u001B[2J\u001B[HFINAL_TMUX_PANE".toByteArray())

            // Before the quiet window expires, far fewer snapshots than 40 chunks should have emitted.
            val midEmissions = emulator.snapshot.value.sequenceNumber - seqAfterResize
            assertTrue("Expected post-resize stream coalescing (< 3 snapshots across 40 chunks), got $midEmissions", midEmissions < 3)

            // Once the stream settles past the quiet window, the final pane state is emitted.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
            emulator.processPendingUpdates()
            assertTrue(
                "Expected settled tmux pane text, got '${emulator.snapshot.value.lines[0].text}'",
                emulator.snapshot.value.lines[0].text.startsWith("FINAL_TMUX_PANE"),
            )
        } finally {
            emulator.close()
        }
    }

    @Test
    fun remoteTmuxScrollFloodWithoutLocalResizeCoalescesIntermediateFrames() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 8, initialCols = 40) as TerminalEmulatorImpl
        try {
            emulator.writeInput("\u001B[?1049h\u001B[HINITIAL_PANE_STATE".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()
            assertTrue(emulator.snapshot.value.lines[0].text.startsWith("INITIAL_PANE_STATE"))

            val seqBefore = emulator.snapshot.value.sequenceNumber
            // Simulate tmux resizing a shared window (window-size latest) on tab focus WITHOUT
            // a local resize() call, streaming 80 mini ?2026h..?2026l scroll chunks 5ms apart.
            for (i in 1..80) {
                val chunk = "\u001B[?2026h\u001B[1;7r\u001B[7S\u001B[1;1HSCROLL_STEP_$i\u001B[?2026l"
                emulator.writeInput(chunk.toByteArray())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5))
            }
            emulator.writeInput(
                "\u001B[?2026h\u001B[1;8r\u001B[2J\u001B[HSETTLED_BOTTOM_PROMPT\u001B[?2026l".toByteArray(),
            )

            val midEmissions = emulator.snapshot.value.sequenceNumber - seqBefore
            assertTrue(
                "Expected un-resized remote scroll flood to coalesce (< 4 snapshots across 80 sync scroll chunks), got $midEmissions",
                midEmissions < 4,
            )

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
            emulator.processPendingUpdates()
            assertTrue(
                "Expected settled bottom prompt after scroll flood, got '${emulator.snapshot.value.lines[0].text}'",
                emulator.snapshot.value.lines[0].text.startsWith("SETTLED_BOTTOM_PROMPT"),
            )
        } finally {
            emulator.close()
        }
    }

    @Test
    fun primaryScreenTranscriptFloodCoalescesAndPreservesScrollbackContent() {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 8,
            initialCols = 40,
            maxScrollbackLines = 500,
        ) as TerminalEmulatorImpl
        try {
            emulator.writeInput("BEFORE_FLOOD\r\n".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()

            val seqBefore = emulator.snapshot.value.sequenceNumber
            // Stream 300 scrolled lines across 30 rapid chunks (4ms apart) with ANSI color + emoji/combining.
            for (batch in 0 until 30) {
                val sb = StringBuilder()
                for (j in 0 until 10) {
                    val lineNum = batch * 10 + j
                    sb.append("\u001B[32mLine_%03d_e\u0301_\uD83D\uDE80\u001B[0m\r\n".format(lineNum))
                }
                emulator.writeInput(sb.toString().toByteArray())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(4))
            }

            val midEmissions = emulator.snapshot.value.sequenceNumber - seqBefore
            assertTrue(
                "Expected primary-screen transcript flood to coalesce (< 4 snapshots across 30 chunks), got $midEmissions",
                midEmissions < 4,
            )

            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(150))
            emulator.processPendingUpdates()

            val snap = emulator.snapshot.value
            assertTrue("Expected scrollback >= 290 lines, got ${snap.scrollback.size}", snap.scrollback.size >= 290)
            val joinedHistory = (snap.scrollback + snap.lines).joinToString("\n") { it.text }
            assertTrue("Expected Line_000 in scrollback", joinedHistory.contains("Line_000_e\u0301_\uD83D\uDE80"))
            assertTrue("Expected Line_299 on final screen", joinedHistory.contains("Line_299_e\u0301_\uD83D\uDE80"))
        } finally {
            emulator.close()
        }
    }

    @Test
    fun altScreenResizeLatchesPreSigwinchSnapshotAcrossSshRttUntilRemoteRedrawSettles() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 8, initialCols = 40) as TerminalEmulatorImpl
        try {
            emulator.writeInput("\u001B[?1049h\u001B[1;1HTOP_BAR\u001B[8;1HSTATUS_ROW_8".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()

            val seqBeforeResize = emulator.snapshot.value.sequenceNumber
            assertEquals(8, emulator.snapshot.value.rows)
            assertTrue(emulator.snapshot.value.lines[7].text.startsWith("STATUS_ROW_8"))

            // Keyboard pops up -> height shrinks 8 -> 5 rows; remote SSH SIGWINCH takes 100ms RTT.
            emulator.resize(5, 40)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

            // During the 100ms RTT (< 180ms latch), no intermediate cropped 5-row snapshot was emitted.
            assertEquals(seqBeforeResize, emulator.snapshot.value.sequenceNumber)

            // Remote TUI / tmux responds to SIGWINCH with the 5-row redraw.
            emulator.writeInput("\u001B[2J\u001B[1;1HTOP_BAR_5\u001B[5;1HSTATUS_ROW_5".toByteArray())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(110))

            assertEquals(5, emulator.snapshot.value.rows)
            assertTrue(emulator.snapshot.value.lines[0].text.startsWith("TOP_BAR_5"))
            assertTrue(emulator.snapshot.value.lines[4].text.startsWith("STATUS_ROW_5"))
            assertEquals(
                "Expected single atomic post-SIGWINCH snapshot emission",
                seqBeforeResize + 1,
                emulator.snapshot.value.sequenceNumber,
            )
        } finally {
            emulator.close()
        }
    }

    @Test
    fun sustainedHighVelocityAltScreenScrollDumpHoldsThrough120msFormattingPause() {
        val emulator = TerminalEmulatorFactory.create(initialRows = 8, initialCols = 40) as TerminalEmulatorImpl
        try {
            emulator.writeInput("\u001B[?1049h\u001B[HBEFORE_DUMP".toByteArray())
            shadowOf(Looper.getMainLooper()).idle()
            emulator.processPendingUpdates()

            val seqBefore = emulator.snapshot.value.sequenceNumber
            // Stream 15 chunks x 7 scrolled rows (= 105 rows >= 6 * 8 high-velocity threshold).
            for (i in 1..15) {
                val chunk = "\u001B[1;7r\u001B[7S\u001B[1;1HMID_DUMP_CHUNK_$i"
                emulator.writeInput(chunk.toByteArray())
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(10))
            }
            val seqBeforePause = emulator.snapshot.value.sequenceNumber
            assertTrue("Expected at most 1 pre-threshold emission across 15 chunks, got ${seqBeforePause - seqBefore}", seqBeforePause - seqBefore <= 1)

            // Simulate a 120ms markdown-rendering / SSH-window pause (> 90ms base quiet window,
            // < 160ms high-velocity quiet window): must NOT flush MID_DUMP_CHUNK_15 during the pause.
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(120))
            assertEquals(seqBeforePause, emulator.snapshot.value.sequenceNumber)
            assertTrue(!emulator.snapshot.value.lines[0].text.startsWith("MID_DUMP_CHUNK_15"))

            // Finish dump and let quiet window expire.
            emulator.writeInput("\u001B[1;8r\u001B[2J\u001B[HFINAL_SETTLED_PANE".toByteArray())
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(180))

            assertTrue(
                "Expected settled pane text, got '${emulator.snapshot.value.lines[0].text}'",
                emulator.snapshot.value.lines[0].text.startsWith("FINAL_SETTLED_PANE"),
            )
            assertEquals(seqBeforePause + 1, emulator.snapshot.value.sequenceNumber)
        } finally {
            emulator.close()
        }
    }
}
