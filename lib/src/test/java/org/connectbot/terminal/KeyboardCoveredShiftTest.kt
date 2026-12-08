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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [keyboardCoveredShiftPx] — the upward render shift that keeps
 * the bottom-most content visible above the soft keyboard on the primary
 * buffer (issue #206 + the tmux/Claude-Code status-line crop follow-up).
 *
 * Geometry used throughout: charHeight = 20px. A 1060px keyboard-hidden
 * viewport holds 53 rows; with the keyboard up the viewport is 960px and
 * `covered` = 1060 - 960 = 100px (5 rows).
 */
class KeyboardCoveredShiftTest {

    private val ch = 20f

    private fun shift(
        covered: Float,
        altScreen: Boolean = false,
        scrollbackPosition: Int = 0,
        cursorRow: Int,
        lastContentRow: Int,
        availableHeight: Int = 960,
    ) = keyboardCoveredShiftPx(
        covered = covered,
        altScreen = altScreen,
        scrollbackPosition = scrollbackPosition,
        cursorRow = cursorRow,
        lastContentRow = lastContentRow,
        charHeight = ch,
        availableHeight = availableHeight,
    )

    @Test
    fun keyboardHidden_noShift() {
        assertEquals(0f, shift(covered = 0f, cursorRow = 48, lastContentRow = 52), 0f)
    }

    @Test
    fun alternateBuffer_noShift() {
        // Alt buffer reflows the PTY to the live height, so nothing to shift
        // even with the keyboard up.
        assertEquals(0f, shift(covered = 100f, altScreen = true, cursorRow = 48, lastContentRow = 52), 0f)
    }

    @Test
    fun scrolledIntoHistory_showsBottomOfWindow() {
        assertEquals(100f, shift(covered = 100f, scrollbackPosition = 5, cursorRow = 48, lastContentRow = 52), 0f)
    }

    @Test
    fun bottomShellPrompt_cursorAtBottom_shiftsFullCovered() {
        // Plain shell: cursor and last content are the same bottom row (49 of a
        // 50-row grid). Shift brings that row flush above the keyboard.
        assertEquals(
            100f,
            shift(covered = 100f, cursorRow = 49, lastContentRow = 49, availableHeight = 900),
            0f,
        )
    }

    @Test
    fun tmuxStatusLineBelowCursor_shiftsToShowStatusLine() {
        // The reported bug: Claude Code / a REPL inside tmux on the PRIMARY
        // buffer — cursor in the input box (row 48) but content (status line)
        // runs to row 52. Anchoring on the cursor alone shifted only 20px
        // (1 row), clipping rows 49-52. Anchoring on the last content row
        // shifts the full 100px so the status line sits above the keyboard.
        assertEquals(100f, shift(covered = 100f, cursorRow = 48, lastContentRow = 52), 0f)
    }

    @Test
    fun cursorAnchorAloneWouldUnderShift_regression() {
        // Documents the pre-fix value for the same inputs: the old cursor-only
        // anchor produced (48+1)*20 - 960 = 20px, leaving the bottom clipped.
        val cursorOnly = ((48 + 1) * ch) - 960
        assertEquals(20f, cursorOnly, 0f)
        // The fix produces a larger shift for the identical geometry.
        assertEquals(100f, shift(covered = 100f, cursorRow = 48, lastContentRow = 52), 0f)
    }

    @Test
    fun highCursorWithBottomContent_clampedSoCursorStaysOnScreen() {
        // Pathological: cursor near the top (row 2) but content to row 52.
        // Shifting the full 100px would scroll the cursor's row off the top
        // (2*20 - 100 = -60). The clamp limits the shift to cursorRow*charHeight
        // = 40px so the cursor's top edge lands exactly at the viewport top.
        assertEquals(40f, shift(covered = 100f, cursorRow = 2, lastContentRow = 52), 0f)
    }

    @Test
    fun cursorAtRowZero_neverShifts() {
        // Can't shift a row-0 cursor up without losing it entirely.
        assertEquals(0f, shift(covered = 100f, cursorRow = 0, lastContentRow = 52), 0f)
    }

    @Test
    fun contentAboveCursor_anchorsOnCursor() {
        // lastContentRow above the cursor (e.g. trailing blank rows) → anchor on
        // the cursor, same as the classic shell case.
        assertEquals(
            100f,
            shift(covered = 100f, cursorRow = 49, lastContentRow = 30, availableHeight = 900),
            0f,
        )
    }

    @Test
    fun cursorWellAboveFold_noShiftNeeded() {
        // Short content, cursor high in a tall viewport: desired shift is
        // negative, coerced to 0 — the cursor is already visible.
        assertEquals(0f, shift(covered = 100f, cursorRow = 10, lastContentRow = 10), 0f)
    }

    // shouldReflowToKeyboard: which sessions resize (reflow) vs render-shift on
    // a keyboard toggle. The reflow path skips the shift above entirely.

    @Test
    fun reflow_altScreenAlwaysReflowsByDefault() {
        // vim/less/htop and tmux-on-alt: the alt buffer reflows by default,
        // unless allowAltScreenReflow is explicitly disabled ("Never" mode).
        assertEquals(true, shouldReflowToKeyboard(altScreen = true, reflowOnKeyboard = false))
        assertEquals(true, shouldReflowToKeyboard(altScreen = true, reflowOnKeyboard = true))
        assertEquals(
            false,
            shouldReflowToKeyboard(altScreen = true, reflowOnKeyboard = false, allowAltScreenReflow = false),
        )
    }

    @Test
    fun shift_altScreenShiftsWhenKeyboardReflowDisabled() {
        // When the user disables keyboard reflow even for alt-screen/tmux
        // (allowAltScreenShift = true), keyboardCoveredShiftPx shifts the
        // viewport upward so the bottom tmux status bar + prompt stay visible
        // above the soft keyboard with zero SIGWINCH.
        assertEquals(
            100f,
            keyboardCoveredShiftPx(
                covered = 100f,
                altScreen = true,
                scrollbackPosition = 0,
                cursorRow = 48,
                lastContentRow = 52,
                charHeight = ch,
                availableHeight = 960,
                allowAltScreenShift = true,
            ),
            0f,
        )
    }

    @Test
    fun gesture_pinchZoomDefersResizeUntilFingerUp() {
        assertEquals(true, shouldDeferResizeForGesture(pinchZoomActive = true))
        assertEquals(false, shouldDeferResizeForGesture(pinchZoomActive = false))
    }

    @Test
    fun reflow_plainShell_doesNotReflow() {
        // The #206 case: a line-mode shell (no host hint, not on the alt screen)
        // keeps its row count and render-shifts, so a keyboard toggle never
        // SIGWINCHes it.
        assertEquals(false, shouldReflowToKeyboard(altScreen = false, reflowOnKeyboard = false))
    }

    @Test
    fun reflow_hostHintReflowsPrimaryBuffer() {
        // A PRIMARY-buffer full-screen TUI (tmux/screen, or mouse-tracking app)
        // that the host flagged: reflow so its TOP status row isn't shifted off
        // the top when the keyboard appears (the tmux-crop fix).
        assertEquals(true, shouldReflowToKeyboard(altScreen = false, reflowOnKeyboard = true))
    }

    // resizeDebounceMs (#554): a row grow while reflowed-to-keyboard is
    // keyboard-hide-shaped and must out-wait the hide→focus-loss gap of a
    // backgrounding; everything else keeps the short pen-leak debounce.

    @Test
    fun debounce_keyboardHideShapedGrowWaitsForFocusLoss() {
        assertEquals(
            KEYBOARD_HIDE_RESIZE_DEBOUNCE_MS,
            resizeDebounceMs(reflowToKeyboard = true, growingRows = true),
        )
        // The backgrounding IME hide precedes the pause by a few hundred ms
        // (#515); a debounce at or below that gap would commit the grow while
        // the window is still focused and defeat the hold.
        assertEquals(true, KEYBOARD_HIDE_RESIZE_DEBOUNCE_MS >= 400L)
    }

    @Test
    fun debounce_shrinkAndPrimaryBufferKeepShortDebounce() {
        // Shrinks (keyboard appearing / IME restore animation) and primary-
        // buffer resizes must stay fast: the restore animation cancels the
        // effect every step, and only a short trailing debounce keeps the
        // final size responsive.
        assertEquals(RESIZE_DEBOUNCE_MS, resizeDebounceMs(reflowToKeyboard = true, growingRows = false))
        assertEquals(RESIZE_DEBOUNCE_MS, resizeDebounceMs(reflowToKeyboard = false, growingRows = true))
        assertEquals(RESIZE_DEBOUNCE_MS, resizeDebounceMs(reflowToKeyboard = false, growingRows = false))
    }

    // effectiveKeyboardCoveredShiftPx (#911): vertical scrolling while the
    // keyboard is open tapers the upward render shift smoothly to 0 once
    // scrollOffset moves past scrollbackMaxPx, making row 0 / the oldest
    // scrollback rows reachable without dismissing the keyboard.

    @Test
    fun effectiveShift_keyboardHidden_alwaysZero() {
        assertEquals(
            0f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 0f, scrollOffsetPx = 0f, scrollbackMaxPx = 200f),
            0f,
        )
        assertEquals(
            0f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 0f, scrollOffsetPx = 200f, scrollbackMaxPx = 200f),
            0f,
        )
    }

    @Test
    fun effectiveShift_noScrollback_pansSmoothlyFromBaseShiftToZero() {
        // 30 lines on a 40-row screen with 160px keyboard shift and 0 scrollback lines.
        assertEquals(
            160f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 160f, scrollOffsetPx = 0f, scrollbackMaxPx = 0f),
            0f,
        )
        assertEquals(
            80f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 160f, scrollOffsetPx = 80f, scrollbackMaxPx = 0f),
            0f,
        )
        assertEquals(
            0f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 160f, scrollOffsetPx = 160f, scrollbackMaxPx = 0f),
            0f,
        )
    }

    @Test
    fun effectiveShift_withScrollback_staysAtBaseUntilTopThenTapersToZero() {
        // 100 scrollback lines (2000px) + 360px keyboard shift -> maxScroll = 2360px.
        assertEquals(
            360f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 360f, scrollOffsetPx = 0f, scrollbackMaxPx = 2000f),
            0f,
        )
        assertEquals(
            360f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 360f, scrollOffsetPx = 1000f, scrollbackMaxPx = 2000f),
            0f,
        )
        assertEquals(
            360f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 360f, scrollOffsetPx = 2000f, scrollbackMaxPx = 2000f),
            0f,
        )
        assertEquals(
            180f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 360f, scrollOffsetPx = 2180f, scrollbackMaxPx = 2000f),
            0f,
        )
        assertEquals(
            0f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 360f, scrollOffsetPx = 2360f, scrollbackMaxPx = 2000f),
            0f,
        )
    }

    @Test
    fun effectiveShift_clampsAtZeroPastMaxScroll() {
        assertEquals(
            0f,
            effectiveKeyboardCoveredShiftPx(baseShiftPx = 100f, scrollOffsetPx = 500f, scrollbackMaxPx = 200f),
            0f,
        )
    }

    @Test
    fun panViewport_cursorAtTopInTmux_pansDownToRevealBottomStatusBarBeforeOverflowing() {
        // Fresh tmux pane (#936 @AlphaDE): cursor at row 0 -> autoShiftPx = 0f,
        // while 400px (20 rows + bottom status bar) sit covered behind the soft keyboard.
        // Dragging finger UP (-250px) shifts the canvas UP to +250px with 0 overflow to tmux.
        val step1 = panKeyboardCoveredViewport(
            autoShiftPx = 0f,
            manualPanDeltaPx = 0f,
            maxCoveredPx = 400f,
            dragDeltaY = -250f,
        )
        assertEquals(250f, step1.newManualPanDeltaPx, 0f)
        assertEquals(0f, step1.leftoverDragDeltaY, 0f)

        // Dragging finger UP another -250px clamps at maxCoveredPx (400px -> status bar visible)
        // and passes the remaining -100px through to tmux / scrollback.
        val step2 = panKeyboardCoveredViewport(
            autoShiftPx = 0f,
            manualPanDeltaPx = step1.newManualPanDeltaPx,
            maxCoveredPx = 400f,
            dragDeltaY = -250f,
        )
        assertEquals(400f, step2.newManualPanDeltaPx, 0f)
        assertEquals(-100f, step2.leftoverDragDeltaY, 0f)
    }

    @Test
    fun panViewport_cursorAtBottomInTmux_pansUpToRevealTopRowBeforeEnteringCopyMode() {
        // Cursor at bottom of tmux -> autoShiftPx = 400f (top 20 rows shifted off-screen).
        // Dragging finger DOWN (+300px) shifts canvas back down to 100px with 0 overflow.
        val step1 = panKeyboardCoveredViewport(
            autoShiftPx = 400f,
            manualPanDeltaPx = 0f,
            maxCoveredPx = 400f,
            dragDeltaY = 300f,
        )
        assertEquals(-300f, step1.newManualPanDeltaPx, 0f)
        assertEquals(0f, step1.leftoverDragDeltaY, 0f)

        // Dragging finger DOWN another +220px reaches row 0 (shift 0px) and forwards +120px.
        val step2 = panKeyboardCoveredViewport(
            autoShiftPx = 400f,
            manualPanDeltaPx = step1.newManualPanDeltaPx,
            maxCoveredPx = 400f,
            dragDeltaY = 220f,
        )
        assertEquals(-400f, step2.newManualPanDeltaPx, 0f)
        assertEquals(120f, step2.leftoverDragDeltaY, 0f)
    }
}
