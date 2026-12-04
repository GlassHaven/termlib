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
}
