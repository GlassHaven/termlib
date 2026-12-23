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

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OscSequenceTest {
    private fun getSnapshot(impl: TerminalEmulatorImpl): TerminalSnapshot {
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        impl.processPendingUpdates()
        return impl.snapshot.value
    }

    @Test
    fun testOscSequenceCallback() = runBlocking {
        var receivedCommand = -1
        var receivedPayload = ""
        var callbackInvoked = false

        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Access the internal implementation to verify callback
        val impl = emulator as TerminalEmulatorImpl

        // Send OSC 133;A sequence (shell prompt marker)
        // ESC ] 133 ; A ESC \
        val oscSequence = "\u001B]133;A\u001B\\".toByteArray()
        emulator.writeInput(oscSequence)

        // Allow some time for processing
        delay(100)

        // Phase 0: Just verify no crash occurs
        // The stub implementation logs but doesn't modify state
        // In Phase 4, we'll verify semantic metadata is set
    }

    @Test
    fun testOscSequenceWithPayload() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // OSC 1337 with annotation
        // ESC ] 1337 ; AddAnnotation=Test ESC \
        val oscSequence = "\u001B]1337;AddAnnotation=Test\u001B\\".toByteArray()
        emulator.writeInput(oscSequence)

        delay(100)

        // Phase 0: Verify no crash
        // Phase 4 will verify annotation is stored
    }

    @Test
    fun testMultipleOscSequences() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Send multiple OSC sequences in sequence
        val sequences = listOf(
            "\u001B]133;A\u001B\\", // Prompt start
            "\u001B]133;B\u001B\\", // Command input start
            "\u001B]133;C\u001B\\", // Command output start
            "\u001B]133;D;0\u001B\\", // Command finished with exit code 0
        )

        for (seq in sequences) {
            emulator.writeInput(seq.toByteArray())
            delay(50)
        }

        // Phase 0: Verify no crash with multiple sequences
    }

    @Test
    fun testOscSequenceWithMixedContent() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Mix normal text with OSC sequences
        val mixedContent = "Hello\u001B]133;A\u001B\\ World\u001B]133;B\u001B\\".toByteArray()
        emulator.writeInput(mixedContent)

        delay(100)

        // Verify terminal still works with mixed content
        val impl = emulator as TerminalEmulatorImpl
        val snapshot = impl.snapshot.value

        // Should have text rendered
        assertTrue(snapshot.lines.isNotEmpty())
    }

    @Test
    fun testInvalidOscSequence() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Send invalid OSC sequence (should be handled gracefully)
        val invalidOsc = "\u001B]999;InvalidCommand\u001B\\".toByteArray()
        emulator.writeInput(invalidOsc)

        delay(100)

        // Phase 0: Verify no crash on invalid sequence
    }

    @Test
    fun testOscSequencePartialData() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Send OSC in parts (simulating slow data arrival)
        val part1 = "\u001B]133".toByteArray()
        val part2 = ";A\u001B\\".toByteArray()

        emulator.writeInput(part1)
        delay(50)
        emulator.writeInput(part2)
        delay(50)

        // Phase 0: Verify buffering works correctly
    }

    @Test
    fun testOsc8HyperlinkBasic() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Send OSC 8 hyperlink sequence with text
        // ESC ] 8 ; ; URL ESC \ <text> ESC ] 8 ; ; ESC \
        val hyperlinkSequence = "\u001B]8;;https://example.com\u001B\\Click here\u001B]8;;\u001B\\".toByteArray()
        emulator.writeInput(hyperlinkSequence)

        val impl = emulator as TerminalEmulatorImpl
        val snapshot = getSnapshot(impl)
        assertTrue(snapshot.lines.isNotEmpty())

        // Verify the text content is rendered
        val line = snapshot.lines[0]
        val text = line.cells.take(10).map { it.char }.joinToString("")
        assertEquals("Click here", text)
    }

    @Test
    fun testOsc8HyperlinkWithId() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Send OSC 8 hyperlink with id parameter
        val hyperlinkSequence = "\u001B]8;id=link1;https://example.com\u001B\\Link\u001B]8;;\u001B\\".toByteArray()
        emulator.writeInput(hyperlinkSequence)

        delay(100)

        // Verify no crash and text is rendered
        val impl = emulator as TerminalEmulatorImpl
        val snapshot = impl.snapshot.value
        assertTrue(snapshot.lines.isNotEmpty())
    }

    @Test
    fun testOsc8MultipleHyperlinks() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Send multiple hyperlinks on same line
        val sequence = (
            "\u001B]8;;https://first.com\u001B\\First\u001B]8;;\u001B\\ " +
                "\u001B]8;;https://second.com\u001B\\Second\u001B]8;;\u001B\\"
            ).toByteArray()
        emulator.writeInput(sequence)

        val impl = emulator as TerminalEmulatorImpl
        val snapshot = getSnapshot(impl)
        assertTrue(snapshot.lines.isNotEmpty())

        val line = snapshot.lines[0]
        val text = line.cells.take(12).map { it.char }.joinToString("")
        assertEquals("First Second", text)
    }

    @Test
    fun testOsc8HyperlinkWithMixedContent() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Mix hyperlink with regular text
        val mixedContent = "Hello \u001B]8;;https://example.com\u001B\\World\u001B]8;;\u001B\\ today".toByteArray()
        emulator.writeInput(mixedContent)

        val impl = emulator as TerminalEmulatorImpl
        val snapshot = getSnapshot(impl)

        // Verify text is rendered correctly
        assertTrue(snapshot.lines.isNotEmpty())
        val line = snapshot.lines[0]
        val text = line.cells.take(17).map { it.char }.joinToString("")
        assertEquals("Hello World today", text)
    }

    @Test
    fun testOsc8HyperlinkAccessibility() = runBlocking {
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 24,
            initialCols = 80,
        )

        // Test that hyperlink text is rendered (URL should not appear in visible text)
        val sequence = "\u001B]8;;https://github.com/connectbot\u001B\\ConnectBot Project\u001B]8;;\u001B\\".toByteArray()
        emulator.writeInput(sequence)

        val impl = emulator as TerminalEmulatorImpl
        val snapshot = getSnapshot(impl)
        assertTrue(snapshot.lines.isNotEmpty())

        // The visible text should be the link text, not the URL
        val line = snapshot.lines[0]
        val text = line.cells.take(17).map { it.char }.joinToString("")
        assertEquals("ConnectBot Projec", text) // First 17 chars of "ConnectBot Project"
    }

    @Test
    fun testOsc8FullWidthRowIncludesRightmostPhantomColumn() = runBlocking {
        val cols = 40
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 6,
            initialCols = cols,
            autoDetectUrls = true,
        )
        val impl = emulator as TerminalEmulatorImpl
        val targetUrl = "https://example.com/osc8/full-row-target"
        val display = "X".repeat(cols)
        // Mirrors tmux / TUI per-row OSC 8 emission filling all `cols` cells before closing OSC 8.
        val seq = "\u001B]8;id=r0;$targetUrl\u001B\\$display\u001B]8;;\u001B\\".toByteArray()
        emulator.writeInput(seq)

        val snapshot = getSnapshot(impl)
        val line = snapshot.lines[0]
        assertEquals("first col should carry OSC 8 URL", targetUrl, line.getHyperlinkUrlAt(0))
        assertEquals(
            "rightmost col (cols - 1) must also carry OSC 8 URL despite libvterm at_phantom",
            targetUrl,
            line.getHyperlinkUrlAt(cols - 1),
        )
    }

    @Test
    fun testOsc8SingleHyperlinkSoftWrappingAcrossMultipleRows() = runBlocking {
        val cols = 30
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 6,
            initialCols = cols,
            autoDetectUrls = true,
        )
        val impl = emulator as TerminalEmulatorImpl
        val targetUrl = "https://example.com/osc8/multi-row-soft-wrap"
        // Starts at col 5 of row 0, spans 70 chars -> row 0 (5..29 = 25), row 1 (0..29 = 30), row 2 (0..14 = 15).
        val display = "L".repeat(70)
        val seq = "Lead \u001B]8;;$targetUrl\u001B\\$display\u001B]8;;\u001B\\ tail".toByteArray()
        emulator.writeInput(seq)

        val snapshot = getSnapshot(impl)
        assertEquals(null, snapshot.lines[0].getHyperlinkUrlAt(4))
        for (c in 5 until cols) {
            assertEquals("row 0 col $c", targetUrl, snapshot.lines[0].getHyperlinkUrlAt(c))
        }
        for (c in 0 until cols) {
            assertEquals("row 1 col $c", targetUrl, snapshot.lines[1].getHyperlinkUrlAt(c))
        }
        for (c in 0 until 15) {
            assertEquals("row 2 col $c", targetUrl, snapshot.lines[2].getHyperlinkUrlAt(c))
        }
        assertEquals(null, snapshot.lines[2].getHyperlinkUrlAt(15))
    }

    @Test
    fun testOsc8MultiRowHyperlinkSurvivesBottomScrollIntoScrollback() = runBlocking {
        val cols = 20
        val emulator = TerminalEmulatorFactory.create(
            initialRows = 3,
            initialCols = cols,
            maxScrollbackLines = 20,
            autoDetectUrls = true,
        )
        val impl = emulator as TerminalEmulatorImpl
        val targetUrl = "https://example.com/osc8/scrolled-wrap"
        // Advance to bottom row (row 2), then emit a 45-char OSC 8 link (spans 3 rows, pushing 2 into scrollback).
        emulator.writeInput("row0\r\nrow1\r\n".toByteArray())
        val seq = "\u001B]8;;$targetUrl\u001B\\${"S".repeat(45)}\u001B]8;;\u001B\\".toByteArray()
        emulator.writeInput(seq)

        val snapshot = getSnapshot(impl)
        // 2 rows were pushed earlier or during wrap: total lines with link = last scrollback row(s) + live rows.
        val allLines = snapshot.scrollback + snapshot.lines
        val linkedCells = allLines.sumOf { line ->
            (0 until cols).count { col -> line.getHyperlinkUrlAt(col) == targetUrl }
        }
        assertEquals("all 45 display cells across scrollback + screen should keep OSC 8 link", 45, linkedCells)
    }
}
