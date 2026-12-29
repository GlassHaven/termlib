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

import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import androidx.annotation.VisibleForTesting
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

private val logger = LoggerFactory.getLogger("org.connectbot.terminal.TerminalEmulator")

/**
 * URL discovered in terminal output.
 *
 * @property url The target URL.
 * @property source How the URL was discovered.
 */
data class TerminalUrl(
    val url: String,
    val source: TerminalUrlSource,
)

sealed class TerminalUrlSource {
    data object Osc8 : TerminalUrlSource()

    data object AutoDetected : TerminalUrlSource()
}

/**
 * Line range to scan for URLs.
 *
 * With the current terminal state model, both scopes scan primary scrollback
 * plus the visible primary screen while the primary screen is active. While the
 * alternate screen is active, both scopes scan only the alternate screen because
 * the alternate screen does not have scrollback.
 */
sealed class UrlScanScope {
    /**
     * Scan what users currently see as terminal output: primary scrollback plus
     * visible primary screen, or only the active alternate screen.
     */
    data object CurrentView : UrlScanScope()

    /**
     * Scan the currently active screen plus its scrollback, when that screen
     * has scrollback.
     */
    data object ScreenAndScrollback : UrlScanScope()
}

/**
 * Terminal emulator interface. This has no dependency on any UI framework
 * so it may be run in a Service on Android. It handles the management of
 * the terminal emulation state.
 */
sealed interface TerminalEmulator : AutoCloseable {
    /**
     * Release the native terminal.
     *
     * Until this existed the C++ terminal was freed only by a finalizer, which
     * is both non-deterministic — the memory stays held until the collector
     * gets round to it — and the mechanism behind #509's use-after-free, since
     * the collector will happily run while a native call is on the stack.
     *
     * Idempotent, safe from any thread, and safe to race: once closed, every
     * method on this interface becomes a no-op rather than throwing, because
     * the threads still calling in are transports delivering their last bytes
     * as the UI tears the screen down, and killing one of those is a worse
     * outcome than dropping output nobody will see.
     */
    override fun close()

    /**
     * Write data to the terminal (from PTY/transport).
     */
    fun writeInput(data: ByteArray, offset: Int = 0, length: Int = data.size)

    /**
     * Write data to the terminal using ByteBuffer (more efficient for large data).
     */
    fun writeInput(buffer: ByteBuffer, length: Int)

    /**
     * Resize the terminal.
     */
    fun resize(newRows: Int, newCols: Int)

    /**
     * Briefly widens an alternate-screen TUI/multiplexer session so a wrapped or
     * viewport-clipped URL redraws on one line, extracts the full URL, and
     * restores the original terminal dimensions. Returns [initialUrl] unchanged
     * when not on the alternate screen or if no longer URL redraws in time.
     */
    suspend fun probeUnwrappedUrlViaTemporaryResize(initialUrl: String): String = initialUrl

    /**
     * Positional overload of [probeUnwrappedUrlViaTemporaryResize] disambiguating
     * among multiple prefix-sharing URLs on the alternate screen via ([tapRow], [tapCol]).
     */
    suspend fun probeUnwrappedUrlViaTemporaryResize(
        initialUrl: String,
        tapRow: Int,
        tapCol: Int,
    ): String = probeUnwrappedUrlViaTemporaryResize(initialUrl)

    /**
     * True when [candidateUrl] matches an alternate-screen URL block that shows
     * on-screen signs of TUI scrollbox or viewport clipping (as opposed to ending
     * mid-line with trailing whitespace, #1006).
     */
    fun isAltScreenUrlPotentiallyClipped(candidateUrl: String): Boolean = false

    /**
     * Whether a rows-only grow backfills the top rows by popping scrollback
     * (history returns into view, live content shifts down).
     *
     * Default true — the shell behaviour: the prompt stays pinned to the
     * bottom and restored history is visible. Sessions whose app repaints
     * the whole frame from its own model on WINCH (the UML guest console
     * runs opencode under a launcher that re-signals it) should set this
     * false: an incremental line-diff renderer (Ink) skips writing lines its
     * model believes unchanged, so a backfilling grow — which reflows
     * content down under the app — strands the popped scrollback in every
     * line the diff skips. With the backfill off, a grow anchors the screen
     * at the top with blank rows at the bottom and the app's own repaint
     * fills them.
     */
    var backfillScrollbackOnGrow: Boolean

    /**
     * Dispatch a key event to the terminal.
     */
    fun dispatchKey(modifiers: Int, key: Int)

    /**
     * Dispatch a character to the terminal.
     */
    @Deprecated(
        message = "Use dispatchCharacter(modifiers, codepoint) for full Unicode code point support",
        replaceWith = ReplaceWith("dispatchCharacter(modifiers, ch.code)"),
    )
    fun dispatchCharacter(modifiers: Int, ch: Char) = dispatchCharacter(modifiers, ch.code)

    /**
     * Dispatch a character to the terminal.
     */
    fun dispatchCharacter(modifiers: Int, codepoint: Int)

    /**
     * Clears the terminal emulator screen.
     */
    fun clearScreen()

    /**
     * Set ANSI palette colors (indices 0-15).
     *
     * This configures the 16 ANSI colors used by terminal escape sequences.
     * Changing the palette triggers a full redraw with new colors.
     *
     * @param ansiColors IntArray of ARGB colors (size 16 for all ANSI colors)
     * @return Number of colors set, or -1 on error
     */
    fun setAnsiPalette(ansiColors: IntArray): Int

    /**
     * Set default terminal colors.
     *
     * These colors are used when terminal content explicitly requests
     * "default" foreground or background (different from ANSI color 7/0).
     * Changing default colors triggers a full redraw.
     *
     * @param foreground ARGB foreground color
     * @param background ARGB background color
     * @return 0 on success, -1 on error
     */
    fun setDefaultColors(foreground: Int, background: Int): Int

    /**
     * Apply a complete color scheme to the terminal.
     *
     * Convenience method that sets both ANSI palette and default colors
     * from a color scheme. This is the recommended way to apply themes.
     *
     * @param ansiColors IntArray of 16 ARGB colors for ANSI palette
     * @param defaultForeground ARGB color for default foreground
     * @param defaultBackground ARGB color for default background
     */
    fun applyColorScheme(
        ansiColors: IntArray,
        defaultForeground: Int,
        defaultBackground: Int,
    )

    val dimensions: TerminalDimensions

    /**
     * Whether plain-text URL auto-detection is enabled.
     *
     * When true, hyperlink hit-testing continuously scans visible line text for URLs
     * in addition to OSC 8 hyperlink segments. When false, hit-testing only uses OSC 8
     * segments. This does not affect [getUrls], which always performs an explicit
     * one-shot scan when called.
     */
    val autoDetectUrls: Boolean

    /**
     * Whether bold text using low-intensity ANSI colors (0–7) promotes to the
     * corresponding bright palette color (8–15), matching xterm's boldColors behavior.
     */
    val boldAsBright: Boolean

    /**
     * Whether to treat East Asian Ambiguous-width characters as double-width (2 cells).
     */
    val ambiwidth: Boolean

    /**
     * Get the text output of the last completed command.
     *
     * Uses OSC 133 semantic segments to find the boundaries of the most recent
     * completed command output. Requires shell integration (OSC 133) to be
     * enabled in the user's shell.
     *
     * @return The command output text, or null if no completed command is found
     */
    fun getLastCommandOutput(): String?

    /**
     * Extract URLs from terminal output.
     *
     * This always performs explicit OSC 8 and plain-text regex URL extraction,
     * independent of [autoDetectUrls]. Plain-text URL extraction includes URLs
     * split across wrapped adjacent rows.
     *
     * Primary-screen scans include scrollback before visible screen lines.
     * While the alternate screen is active, primary scrollback is not scanned.
     */
    fun getUrls(scope: UrlScanScope = UrlScanScope.CurrentView): List<TerminalUrl>

    /**
     * Plain-text lines of the current terminal snapshot. Public accessor
     * so consumers outside this module (notably Haven's SelectionToolbar
     * for smart copy and word expansion) can read line text without
     * reflecting into the internal `snapshot` StateFlow. Returns a fresh
     * list at call time.
     */
    fun getSnapshotLineTexts(): List<String>

    /**
     * True while the emulator is actually rendering the alternate screen
     * buffer. Distinct from byte-stream scanners (Haven's MouseModeTracker)
     * that see `ESC[?1049h` go past: when the emulator was built with
     * `enableAltScreen = false` (profile opt-out, `screen` session manager)
     * the sequence has no effect and this stays false. Gesture routing must
     * trust this, not the scanner, when deciding swipe-to-arrow-keys (#255).
     */
    fun isAltScreenActive(): Boolean

    /**
     * Reactive terminal window title (empty when the running program has
     * never set one). Fed by OSC 0 / OSC 2 — libvterm surfaces both as
     * VTERM_PROP_TITLE through [TerminalCallbacks.setTermProp]. OSC 1 is
     * the icon name and intentionally does not update this. Consumers
     * (e.g. Haven's tab label, #625) collect this instead of intercepting
     * the OSC sequences themselves — stripping them from the byte stream
     * would starve the emulator's own title tracking, which backs
     * [AgentSnapshot.terminalTitle].
     */
    val terminalTitle: StateFlow<String>

    /**
     * Build a primitive-typed snapshot of the current terminal state for
     * agent / automation transports. The internal `TerminalSnapshot`
     * (and its `TerminalLine` / `SemanticSegment` collaborators) stay
     * `internal` to termlib; this view is the public, stringly-typed
     * surface meant for crossing module boundaries.
     *
     * Callers pass [includeSemanticSegments] = true when they need OSC
     * 133 prompt markers (PROMPT / COMMAND_INPUT / COMMAND_OUTPUT /
     * COMMAND_FINISHED / ANNOTATION) to drive prompt-aware features
     * such as tap-to-position. [maxLines] caps how many top rows of
     * `lines` are returned; the cursor position and dimensions are
     * always present regardless of that cap.
     */
    fun buildAgentSnapshot(
        includeSemanticSegments: Boolean = false,
        maxLines: Int = Int.MAX_VALUE,
    ): AgentSnapshot

    /**
     * Public entry point for the OSC 133 tap-to-position-cursor logic
     * (the helper used by Terminal.kt's gesture handler when
     * `tapToPositionCursorOnPrompt = true`). Cross-module callers
     * (agent / MCP transport) use this to script the same code path
     * without going through a touch event. Returns true when the tap
     * landed on an OSC 133 input line and arrow-key dispatches were
     * issued (or zero-delta no-op); false when no prompt was detected
     * at the tap row.
     */
    fun tapToPositionCursorOnPrompt(tapRow: Int, tapCol: Int): Boolean

    /** Policy controlling whether incoming inline image commands are accepted. */
    val inlineImages: InlineImages

    /** Changing policy cancels in-progress and pending image uploads. */
    fun setInlineImages(inlineImages: InlineImages)

    /** Current ambiwidth mode controlling ambiguous character widths. */
    val ambiwidthMode: AmbiwidthMode

    /** Toggle East Asian Ambiguous-width characters as double-width. */
    fun setAmbiwidth(enabled: Boolean)

    /**
     * Set dynamic custom double-width codepoints measured from font inspection.
     * When set, this overrides [ambiwidth] for the specified characters.
     */
    fun setCustomWideCodepoints(codepoints: IntArray?)

    /**
     * Set the [AmbiwidthMode] and optional custom double-width codepoints.
     */
    fun setAmbiwidthMode(mode: AmbiwidthMode, codepoints: IntArray? = null)

    /** Physical cell dimensions used by image placement; defaults to 8 by 16 pixels. */
    fun setCellPixelSize(width: Int, height: Int)
}

/**
 * Primitive-typed view of [TerminalEmulator]'s state for cross-module
 * consumers (agent / MCP transport, accessibility services, tests
 * outside termlib). Mirrors fields from the internal `TerminalSnapshot`
 * but uses only public types so callers don't need access to termlib's
 * internal API.
 */
data class AgentSnapshot(
    val rows: Int,
    val cols: Int,
    val cursorRow: Int,
    val cursorCol: Int,
    val cursorVisible: Boolean,
    val terminalTitle: String,
    val scrollbackSize: Int,
    val lines: List<AgentLine>,
    val scrollbackEvictedCount: Long = 0L,
    val imageAssetCount: Int = 0,
    val imagePlacementCount: Int = 0,
)

data class AgentLine(
    val text: String,
    val softWrapped: Boolean,
    val semanticSegments: List<AgentSemanticSegment>,
    val images: List<AgentImageSlice> = emptyList(),
)

data class AgentImageSlice(
    val assetId: Long,
    val left: Int,
    val right: Int,
    val sourceRow: Int,
    val rows: Int,
    val sourceCol: Int,
    val columns: Int,
    val z: Int,
)

data class AgentSemanticSegment(
    val startCol: Int,
    val endCol: Int,
    /** One of: PROMPT, COMMAND_INPUT, COMMAND_OUTPUT, COMMAND_FINISHED, ANNOTATION. */
    val type: String,
    val promptId: Int,
    val metadata: String?,
)

class TerminalEmulatorFactory {
    companion object {
        /**
         * Creates the default implementation of TerminalEmulator.
         *
         * @param looper The Looper to use for callback handling (typically main looper)
         * @param initialRows Initial number of rows
         * @param initialCols Initial number of columns
         * @param defaultForeground Default foreground color
         * @param defaultBackground Default background color
         * @param onKeyboardInput Callback for keyboard output (to write to PTY)
         * @param onBell Optional callback for terminal bell
         * @param onResize Optional callback for terminal resize
         * @param onClipboardCopy Optional callback for OSC 52 clipboard copy operations.
         *                        The callback receives the decoded text to copy.
         * @param onProgressChange Optional callback for OSC 9;4 progress reporting.
         *                         The callback receives the progress state and percentage (0-100).
         * @param autoDetectUrls Whether to continuously scan visible terminal line text for
         *                       plain-text URLs and expose them via hit-testing as a fallback
         *                       when no OSC 8 hyperlink covers the column. Defaults to false.
         *                       [TerminalEmulator.getUrls] always performs its own one-shot
         *                       regex URL scan regardless of this setting.
         * @param boldAsBright Whether bold text using low-intensity ANSI colors (0–7) promotes to
         *                     the corresponding bright palette color (8–15), matching xterm's
         *                     default boldColors behavior. Defaults to true.
         * @param ambiwidth Whether to treat East Asian Ambiguous-width characters as double-width (2 cells).
         * @param maxScrollbackLines Maximum number of lines kept in the Kotlin-side scrollback
         *                           ring before the oldest entries are evicted. Defaults to 1000;
         *                           hosts that want a longer history (or want to expose the limit
         *                           to users) can override.
         * @param xtversion Identity reported by XTVERSION (CSI > 0 q), e.g. "Haven(5.89.18)".
         *                  Wrapping hosts should set this so multiplexers probing XTVERSION
         *                  (tmux, ssh_client) see the hosting terminal, not libvterm. Defaults
         *                  to null, which keeps the historical libvterm(0.3) reply.
         */
        fun create(
            looper: Looper = Looper.getMainLooper(),
            initialRows: Int = 24,
            initialCols: Int = 80,
            defaultForeground: Color = Color.White,
            defaultBackground: Color = Color.Black,
            onKeyboardInput: (ByteArray) -> Unit = {},
            onBell: (() -> Unit)? = null,
            onResize: ((TerminalDimensions) -> Unit)? = null,
            onClipboardCopy: ((String) -> Unit)? = null,
            onProgressChange: ((ProgressState, Int) -> Unit)? = null,
            enableAltScreen: Boolean = true,
            autoDetectUrls: Boolean = false,
            boldAsBright: Boolean = true,
            ambiwidth: Boolean = false,
            ambiwidthMode: AmbiwidthMode? = null,
            maxScrollbackLines: Int = 1000,
            inlineImages: InlineImages = InlineImages.Off,
            xtversion: String? = null,
        ): TerminalEmulator {
            val resolvedMode = ambiwidthMode ?: if (ambiwidth) AmbiwidthMode.WIDE else AmbiwidthMode.NARROW
            return TerminalEmulatorImpl(
                looper = looper,
                initialRows = initialRows,
                initialCols = initialCols,
                defaultForeground = defaultForeground,
                defaultBackground = defaultBackground,
                onKeyboardInput = onKeyboardInput,
                onBell = onBell,
                onResize = onResize,
                onClipboardCopy = onClipboardCopy,
                onProgressChange = onProgressChange,
                enableAltScreen = enableAltScreen,
                autoDetectUrls = autoDetectUrls,
                boldAsBright = boldAsBright,
                ambiwidthMode = resolvedMode,
                maxScrollbackLines = maxScrollbackLines,
                inlineImages = inlineImages,
                xtversion = xtversion,
            )
        }
    }
}

/**
 * Service-compatible terminal state manager.
 *
 * This class manages terminal state independently of the UI layer, making it
 * suitable for running in a background Android Service. It wraps the native
 * Terminal implementation and exposes state changes via StateFlow.
 *
 * Key features:
 * - No Compose dependencies (can run in background Service)
 * - Thread-safe callback handling with proper synchronization
 * - Snapshot-based state emission via StateFlow
 * - Accumulates damage and escapes native mutex before processing
 *
 * Threading model:
 * - JNI callbacks run on native thread and accumulate damage
 * - Handler posts to specified Looper to escape native mutex
 * - Snapshot building happens on Handler thread
 * - StateFlow emission is thread-safe
 *
 * @param looper The Looper to use for callback handling (typically main looper)
 * @param initialRows Initial number of rows
 * @param initialCols Initial number of columns
 * @param defaultForeground Default foreground color
 * @param defaultBackground Default background color
 * @param onKeyboardInput Callback for keyboard output (to write to PTY)
 * @param onBell Optional callback for terminal bell
 * @param onResize Optional callback for terminal resize
 * @param onClipboardCopy Optional callback for OSC 52 clipboard copy operations
 * @param onProgressChange Optional callback for OSC 9;4 progress reporting
 * @param xtversion Identity reported by XTVERSION (CSI > 0 q); null keeps libvterm's own reply
 */
internal class TerminalEmulatorImpl(
    private val looper: Looper = Looper.getMainLooper(),
    initialRows: Int = 24,
    initialCols: Int = 80,
    defaultForeground: Color = Color.White,
    defaultBackground: Color = Color.Black,
    private val onKeyboardInput: (ByteArray) -> Unit = {},
    private val onBell: (() -> Unit)? = null,
    private val onResize: ((TerminalDimensions) -> Unit)? = null,
    private val onClipboardCopy: ((String) -> Unit)? = null,
    private val onProgressChange: ((ProgressState, Int) -> Unit)? = null,
    private val enableAltScreen: Boolean = true,
    override val autoDetectUrls: Boolean = false,
    override val boldAsBright: Boolean = true,
    ambiwidth: Boolean = false,
    ambiwidthMode: AmbiwidthMode = if (ambiwidth) AmbiwidthMode.WIDE else AmbiwidthMode.NARROW,
    maxScrollbackLines: Int = 1000,
    inlineImages: InlineImages = InlineImages.Off,
    xtversion: String? = null,
) : TerminalEmulator,
    TerminalCallbacks {

    @Volatile
    override var ambiwidthMode: AmbiwidthMode = ambiwidthMode
        private set

    override val ambiwidth: Boolean
        get() = ambiwidthMode.fallbackWide

    // Handler for escaping native mutex
    private val handler = Handler(looper)

    override var backfillScrollbackOnGrow: Boolean = true

    /** #749 test seam — see call site in updateLine(). Never set in production. */
    @JvmField
    @VisibleForTesting
    var onCellRunFetchedForTesting: (() -> Unit)? = null

    /**
     * True while [probeUnwrappedUrlViaTemporaryResize] is temporarily widening
     * the alternate screen to read a full unwrapped URL before restoring the
     * user's viewport dimensions. UI observers skip intermediate frames while
     * set so the Canvas never flashes during the ~50-100ms probe.
     */
    @Volatile
    internal var urlProbeInFlight: Boolean = false
        private set

    private val urlProbeBusy = AtomicBoolean(false)

    override fun setCellPixelSize(width: Int, height: Int): Unit = synchronized(damageLock) {
        require(width > 0 && height > 0)
        imageStore.updateCellSize(width, height)
        propertyChanged = true
        requestProcessPendingUpdatesLocked()
    }

    override fun onImageFragment(kitty: Boolean, data: ByteArray, initial: Boolean, final: Boolean, row: Int, col: Int): Long = synchronized(damageLock) {
        val result = synchronized(imageStore) {
            imageProtocol.accept(kitty, data, initial, final, row, col)
        }
        propertyChanged = true
        requestProcessPendingUpdatesLocked()
        result
    }

    override fun onImageEdit(kind: Int, top: Int, bottom: Int, left: Int, right: Int, downward: Int, rightward: Int) {
        synchronized(damageLock) {
            synchronized(imageStore) {
                when (kind) {
                    0 -> imageStore.edit(TermRect(top, bottom, left, right))
                    1 -> imageStore.scroll(TermRect(top, bottom, left, right), downward, rightward)
                    2 -> imageStore.clearScreen()
                    3 -> imageStore.resizeImages(top != 0, downward, bottom, left)
                    4 -> imageProtocol.reset()
                }
            }
        }
    }

    override fun onImageQuery(query: Int) {
        val response = when (query) {
            14 -> "\u001b[4;${imageStore.rows.toLong() * imageStore.cellHeight};${imageStore.cols.toLong() * imageStore.cellWidth}t"
            16 -> "\u001b[6;${imageStore.cellHeight};${imageStore.cellWidth}t"
            18 -> "\u001b[8;${imageStore.rows};${imageStore.cols}t"
            else -> return
        }
        handler.post { onKeyboardInput.invoke(response.toByteArray(Charsets.US_ASCII)) }
    }

    // Default colors (can be updated via setDefaultColors)
    private var currentDefaultForeground: Color = defaultForeground
    private var currentDefaultBackground: Color = defaultBackground

    // Damage accumulation (thread-safe) - MUST be initialized before terminalNative.
    // Lock hierarchy (strict left-to-right):
    //   rebuildLock -> configLock -> terminalNative -> Terminal::mLock -> (g_unicode_lock | damageLock -> imageStore)
    private val rebuildLock = Any()
    private val configLock = Any()
    private var rebuildInProgress = false
    private val damageLock = Object()
    private val pendingDamageRegions = mutableListOf<DamageRegion>()
    private var damagePosted = false
    private var cursorMoved = false
    private var propertyChanged = false
    private var resizeGeneration = 0L

    // Inline images (#583) - MUST be initialized before terminalNative, because the
    // native callbacks (onImageFragment/onImageEdit) can fire on the first bytes.
    private fun limits(policy: InlineImages): InlineImageLimits = when (policy) {
        InlineImages.Off -> InlineImageLimits()
        is InlineImages.On -> policy.limits
        is InlineImages.Ask -> policy.limits
    }

    internal val imageStore = InlineImageStore(limits(inlineImages), handler).apply {
        rows = initialRows
        cols = initialCols
    }
    private val imageProtocol = InlineImageProtocol(
        imageStore,
        { data -> handler.post { onKeyboardInput.invoke(data) } },
        { payload, row, col -> onOscSequence(1337, payload, row, col) },
    ).apply {
        enabled = inlineImages !is InlineImages.Off
        consentGate = createConsentGate(inlineImages)
    }

    @Volatile private var imagePolicy: InlineImages = inlineImages

    override val inlineImages: InlineImages get() = imagePolicy

    override fun setAmbiwidth(enabled: Boolean) {
        setAmbiwidthMode(if (enabled) AmbiwidthMode.WIDE else AmbiwidthMode.NARROW, null)
    }

    @Volatile
    private var customWideCodepoints: IntArray? = null

    override fun setCustomWideCodepoints(codepoints: IntArray?) {
        val fallbackWide = synchronized(damageLock) { ambiwidthMode.fallbackWide }
        val mode = if (codepoints != null) {
            if (fallbackWide) AmbiwidthMode.AUTO_WIDE else AmbiwidthMode.AUTO_NARROW
        } else {
            if (fallbackWide) AmbiwidthMode.WIDE else AmbiwidthMode.NARROW
        }
        setAmbiwidthMode(mode, codepoints)
    }

    override fun setAmbiwidthMode(mode: AmbiwidthMode, codepoints: IntArray?): Unit = synchronized(configLock) {
        if (closed) return
        val explicitSorted = codepoints?.clone()?.apply { sort() }
        if (mode.isAuto && explicitSorted != null) {
            FontWidthProfiler.lastProfiledCodepoints = explicitSorted
        }
        val resolved = synchronized(damageLock) {
            ambiwidthMode = mode
            if (explicitSorted != null) {
                customWideCodepoints = explicitSorted
            } else if (!mode.isAuto) {
                customWideCodepoints = null
            }
            when {
                explicitSorted != null -> explicitSorted
                mode.isAuto -> customWideCodepoints ?: FontWidthProfiler.lastProfiledCodepoints ?: EMPTY_INT_ARRAY
                else -> null
            }
        }
        whenOpen("setAmbiwidthMode") {
            terminalNative.setCustomWideChars(resolved)
            terminalNative.setAmbiwidth(mode.fallbackWide)
        }
        invalidateDisplay()
    }

    override fun setInlineImages(inlineImages: InlineImages): Unit = synchronized(damageLock) {
        val oldLimits = imageStore.limits
        imageProtocol.consentGate?.reset()
        imageProtocol.reset()
        imagePolicy = inlineImages
        imageProtocol.enabled = inlineImages !is InlineImages.Off
        imageStore.limits = limits(inlineImages)
        imageProtocol.consentGate = createConsentGate(inlineImages)
        if (inlineImages is InlineImages.Off || oldLimits != imageStore.limits) imageStore.clear()
        propertyChanged = true
        requestProcessPendingUpdatesLocked()
    }

    // Upstream serialises the consent completion through its FIFO command queue.
    // This fork has no queue, and a handler post would leave the outcome invisible
    // to any caller that does not pump a loop again, so the completion runs
    // synchronously in resumeWith under the same locks the queue gave it.
    private fun createConsentGate(policy: InlineImages): InlineImageConsentGate? {
        if (policy !is InlineImages.Ask) return null
        return InlineImageConsentGate(policy.limits.maxImages) { request, completion ->
            handler.post {
                policy.confirm.startCoroutine(
                    request,
                    object : Continuation<Boolean> {
                        override val context = EmptyCoroutineContext
                        override fun resumeWith(result: Result<Boolean>) {
                            synchronized(damageLock) {
                                synchronized(imageStore) { completion(result.getOrDefault(false)) }
                                propertyChanged = true
                                requestProcessPendingUpdatesLocked()
                            }
                        }
                    },
                )
            }
        }
    }

    // Pending semantic segments to apply during processPendingUpdates
    private val pendingSemanticSegments = mutableListOf<PendingSemanticSegment>()
    private val movedSegmentRows = mutableSetOf<Int>()
    private val semanticSegmentTexts = mutableMapOf<SemanticSegmentKey, String>()

    // StateFlow for reactive state propagation
    private val _snapshot = MutableStateFlow(
        TerminalSnapshot.empty(initialRows, initialCols, currentDefaultForeground, currentDefaultBackground),
    )
    internal val snapshot: StateFlow<TerminalSnapshot> = _snapshot.asStateFlow()

    override fun getSnapshotLineTexts(): List<String> = _snapshot.value.lines.map { it.text }

    // Snapshot-derived (not the raw altScreenActive var) so it is safe to
    // read from the UI thread; at most one frame stale, which is fine for
    // gesture routing.
    override fun isAltScreenActive(): Boolean = _snapshot.value.altScreen

    // Sequence number for ordering snapshots
    private var sequenceNumber = 0L

    // Terminal window title (VTERM_PROP_TITLE). Emitted independently of the
    // snapshot so title-only changes (#625) reach consumers without a full
    // screen recomposition.
    private val _terminalTitle = MutableStateFlow("")
    override val terminalTitle: StateFlow<String> = _terminalTitle.asStateFlow()

    // Terminal dimensions
    override val dimensions: TerminalDimensions
        get() = synchronized(damageLock) { TerminalDimensions(rows = rows, columns = cols) }

    @Volatile
    private var rows = initialRows

    @Volatile
    private var cols = initialCols

    // Cursor state
    private var cursorRow = 0
    private var cursorCol = 0
    private var cursorVisible = true
    private var cursorShape = CursorShape.BLOCK
    private var cursorBlink = false

    // True while the alternate screen buffer is active (DECSET 1049 — set by
    // full-screen TUIs like tmux/vim/less). Surfaced on the snapshot so the
    // Compose layer can size the PTY to the live keyboard-shrunk viewport for
    // these apps (they reflow on SIGWINCH and have no scrollback), while the
    // primary buffer keeps the keyboard-independent #206 sizing.
    private var altScreenActive = false

    // DEC private mode 2026 synchronized update state: holds snapshot emission
    // between CSI ? 2026 h and CSI ? 2026 l (bounded by SYNC_UPDATE_TIMEOUT_MS)
    // so full-screen / transcript redraws retain the cached snapshot instead of
    // painting intermediate scroll states.
    private var synchronizedUpdateActive = false
    private val syncTimeoutRunnable = Runnable {
        val shouldFlush = synchronized(damageLock) {
            if (!synchronizedUpdateActive) {
                false
            } else {
                synchronizedUpdateActive = false
                true
            }
        }
        if (shouldFlush) {
            processPendingUpdates()
        }
    }

    // Post-resize alt-screen stream coalescing: when an alternate-screen
    // multiplexer (tmux/screen) receives SIGWINCH over SSH/VPN, the inner pane
    // app may stream hundreds of scrolled chunks before settling on the final
    // viewport. Coalesce consecutive incoming chunks into a quiet-window flush
    // (bounded by ALT_RESIZE_MAX_HOLD_MS) so the cached screen does not
    // frantically repaint every intermediate scroll step.
    private var altResizeBurstListenUntilMs = 0L
    private var altResizeHoldStartMs = 0L
    private var altResizeCoalescingActive = false
    private val altResizeSettleRunnable = Runnable {
        val shouldFlush = synchronized(damageLock) {
            if (!altResizeCoalescingActive) {
                false
            } else {
                altResizeCoalescingActive = false
                altResizeHoldStartMs = 0L
                altResizeBurstListenUntilMs = 0L
                true
            }
        }
        if (shouldFlush) {
            processPendingUpdates()
        }
    }

    // Automatic rapid scroll-flood coalescing: even when no local resize() fired
    // (e.g. tmux window-size=latest resizing a shared window on tab focus, or a
    // primary-screen CLI TUI reprinting thousands of lines), coalesce multi-screen
    // scroll floods (>= 2 * rows within SCROLL_BURST_DETECTION_WINDOW_MS) into a
    // quiet-window snapshot emission bounded by SCROLL_BURST_MAX_HOLD_MS.
    private var scrollBurstWindowStartMs = 0L
    private var scrollBurstWindowRows = 0
    private var scrollBurstHoldStartMs = 0L
    private var scrollBurstCoalescingActive = false
    private val scrollBurstSettleRunnable = Runnable {
        val shouldFlush = synchronized(damageLock) {
            if (!scrollBurstCoalescingActive) {
                false
            } else {
                scrollBurstCoalescingActive = false
                scrollBurstHoldStartMs = 0L
                scrollBurstWindowRows = 0
                scrollBurstWindowStartMs = 0L
                true
            }
        }
        if (shouldFlush) {
            processPendingUpdates()
        }
    }

    // Terminal properties
    private var terminalTitleText = ""

    // Scrollback buffer
    private val scrollback = mutableListOf<TerminalLine>()
    private val maxScrollbackLines: Int = maxScrollbackLines.coerceAtLeast(0)
    private var scrollbackEvictedCount: Long = 0L
    private var scrollbackPushGeneration: Long = 0L

    // Cached immutable copy of scrollback - only recreate when scrollback changes
    private var scrollbackSnapshot: List<TerminalLine> = emptyList()
    private var scrollbackDirty = false

    // Reusable CellRun pool for fetching a whole row's runs in one native
    // call (#749). Grown to the widest row seen; guarded by rebuildLock.
    private val rowRunPool = ArrayList<CellRun>()
    private var rowRunPoolArray: Array<CellRun> = emptyArray()

    private fun acquireRowRunPool(cols: Int, useSharedPool: Boolean): Array<CellRun> {
        val needed = cols.coerceAtLeast(0)
        if (!useSharedPool) {
            return Array(needed) { CellRun() }
        }
        if (rowRunPool.size < needed) {
            while (rowRunPool.size < needed) {
                rowRunPool.add(CellRun())
            }
            rowRunPoolArray = rowRunPool.toTypedArray()
        } else if (rowRunPoolArray.size < needed) {
            rowRunPoolArray = rowRunPool.toTypedArray()
        }
        return rowRunPoolArray
    }

    // Current screen lines cache
    private var currentLines = List(initialRows) { row ->
        TerminalLine.empty(row, initialCols, currentDefaultForeground, currentDefaultBackground)
    }

    // Native terminal instance - MUST be initialized AFTER damageLock and other state
    //
    // The delegate is held by name so [close] can ask whether it was ever
    // initialized. Touching `terminalNative` to close it would otherwise
    // *construct* a native terminal for the sole purpose of destroying it,
    // on an emulator that was created and dropped without being used.
    private val terminalNativeDelegate = lazy {
        TerminalNative(this, enableAltScreen, xtversion = xtversion).apply {
            resize(initialRows, initialCols)
            // Native starts on libvterm's stock colours; without this, output
            // before the first setDefaultColors resolves "default" to them, and
            // scrollback stores that RGB. Read currentDefault* so any theme
            // applied before lazy native init takes effect immediately.
            val (initFg, initBg) = synchronized(damageLock) {
                currentDefaultForeground.toArgb() to currentDefaultBackground.toArgb()
            }
            setDefaultColors(initFg, initBg)
            if (setBoldHighbright(boldAsBright) != 0) {
                logger.error("Failed to set boldAsBright=$boldAsBright")
            }
            val (initialCustomWide, initialFallbackWide) = synchronized(damageLock) {
                val effective = if (ambiwidthMode.isAuto) {
                    customWideCodepoints ?: FontWidthProfiler.lastProfiledCodepoints ?: EMPTY_INT_ARRAY
                } else {
                    customWideCodepoints
                }
                effective to ambiwidthMode.fallbackWide
            }
            setCustomWideChars(initialCustomWide)
            setAmbiwidth(initialFallbackWide)
        }
    }
    private val terminalNative by terminalNativeDelegate

    /**
     * Set by [close]. Volatile because the threads that observe it are the
     * transports feeding this emulator, not the one that closes it.
     */
    @Volatile
    private var closed = false

    /**
     * Run [block] unless the terminal has been closed.
     *
     * The `closed` check handles the ordinary case. The catch handles the race
     * the check cannot: [close] landing between the check and the native call.
     * `TerminalNative` throws exactly one `IllegalStateException`, "Terminal has
     * been closed", so this is narrow rather than a blanket swallow — and the
     * alternative is that exception unwinding an SSH reader thread and taking
     * the process with it, which is precisely the class of failure this whole
     * change exists to remove.
     */
    private inline fun whenOpen(what: String, block: () -> Unit) {
        if (closed) return
        try {
            block()
        } catch (closedUnderneathUs: IllegalStateException) {
            logger.debug("$what after close, ignoring: ${closedUnderneathUs.message}")
        }
    }

    override fun close() {
        // Ordered: stop new work being accepted, then drop what is queued, then
        // free. Freeing first would leave posted callbacks to find a dead
        // pointer, which is the bug this method exists to prevent.
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        if (terminalNativeDelegate.isInitialized()) {
            terminalNative.close()
        }
        logger.debug("Terminal emulator closed")
    }

    // Parser for OSC sequences
    private val oscParser = OscParser()

    // ================================================================================
    // Public API
    // ================================================================================

    /**
     * Write data to the terminal (from PTY/transport).
     */
    override fun writeInput(data: ByteArray, offset: Int, length: Int) {
        if (length > 0) noteAltResizeInputBurst()
        whenOpen("writeInput") { terminalNative.writeInput(data, offset, length) }
    }

    /**
     * Write data to the terminal using ByteBuffer (more efficient for large data).
     */
    override fun writeInput(buffer: ByteBuffer, length: Int) {
        if (length > 0) noteAltResizeInputBurst()
        whenOpen("writeInput") { terminalNative.writeInput(buffer, length) }
    }

    private fun noteAltResizeInputBurst() {
        var flushCapHit = false
        synchronized(damageLock) {
            val now = SystemClock.uptimeMillis()
            if (extendScrollBurstHoldLocked(now)) {
                flushCapHit = true
            }
            if (!altScreenActive) return@synchronized
            if (!altResizeCoalescingActive && now > altResizeBurstListenUntilMs) return@synchronized
            if (!altResizeCoalescingActive) {
                altResizeCoalescingActive = true
                altResizeHoldStartMs = now
            }
            val highVelocity = scrollBurstWindowRows >= (rows * 6).coerceAtLeast(32)
            val quietMs = if (highVelocity) SCROLL_BURST_HIGH_VELOCITY_QUIET_MS else ALT_RESIZE_QUIET_MS
            val maxHoldMs = if (highVelocity) SCROLL_BURST_HIGH_VELOCITY_MAX_HOLD_MS else ALT_RESIZE_MAX_HOLD_MS
            altResizeBurstListenUntilMs = now + quietMs
            if (now - altResizeHoldStartMs >= maxHoldMs) {
                altResizeCoalescingActive = false
                altResizeHoldStartMs = now
                handler.removeCallbacks(altResizeSettleRunnable)
                flushCapHit = true
            } else {
                handler.removeCallbacks(altResizeSettleRunnable)
                handler.postDelayed(altResizeSettleRunnable, quietMs)
            }
        }
        if (flushCapHit) {
            handler.post { processScheduledPendingUpdates() }
        }
    }

    private fun noteRapidScrollRowsLocked(scrolledRows: Int) {
        if (scrolledRows <= 0) return
        val now = SystemClock.uptimeMillis()
        if (scrollBurstCoalescingActive) {
            scrollBurstWindowRows += scrolledRows
            extendScrollBurstHoldLocked(now)
            return
        }
        if (now - scrollBurstWindowStartMs > SCROLL_BURST_DETECTION_WINDOW_MS) {
            scrollBurstWindowStartMs = now
            scrollBurstWindowRows = scrolledRows
        } else {
            scrollBurstWindowRows += scrolledRows
        }
        val threshold = (rows * 2).coerceAtLeast(8)
        if (scrollBurstWindowRows >= threshold) {
            scrollBurstCoalescingActive = true
            scrollBurstHoldStartMs = now
            val quietMs = if (scrollBurstWindowRows >= (rows * 6).coerceAtLeast(32)) {
                SCROLL_BURST_HIGH_VELOCITY_QUIET_MS
            } else {
                SCROLL_BURST_QUIET_MS
            }
            handler.removeCallbacks(scrollBurstSettleRunnable)
            handler.postDelayed(scrollBurstSettleRunnable, quietMs)
        }
    }

    private fun extendScrollBurstHoldLocked(now: Long): Boolean {
        if (!scrollBurstCoalescingActive) return false
        val highVelocity = scrollBurstWindowRows >= (rows * 6).coerceAtLeast(32)
        val maxHoldMs = if (highVelocity) SCROLL_BURST_HIGH_VELOCITY_MAX_HOLD_MS else SCROLL_BURST_MAX_HOLD_MS
        val quietMs = if (highVelocity) SCROLL_BURST_HIGH_VELOCITY_QUIET_MS else SCROLL_BURST_QUIET_MS
        if (now - scrollBurstHoldStartMs >= maxHoldMs) {
            scrollBurstCoalescingActive = false
            scrollBurstHoldStartMs = 0L
            scrollBurstWindowRows = 0
            scrollBurstWindowStartMs = 0L
            handler.removeCallbacks(scrollBurstSettleRunnable)
            return true
        }
        handler.removeCallbacks(scrollBurstSettleRunnable)
        handler.postDelayed(scrollBurstSettleRunnable, quietMs)
        return false
    }

    /**
     * Resize the terminal.
     */
    override fun resize(newRows: Int, newCols: Int) {
        resizeInternal(newRows, newCols, forUrlProbe = false)
    }

    private fun resizeInternal(
        newRows: Int,
        newCols: Int,
        forUrlProbe: Boolean,
    ) {
        val oldRows: Int
        val oldCols: Int
        synchronized(configLock) {
            if (closed) return
            val pushGenBefore = synchronized(damageLock) {
                if (!forUrlProbe && newCols > 0 && newCols != cols && scrollback.isNotEmpty()) {
                    reflowScrollbackLocked(newCols)
                }
                scrollbackPushGeneration
            }
            whenOpen("resize") { terminalNative.resize(newRows, newCols) }
            if (closed) return

            synchronized(damageLock) {
                oldRows = rows
                oldCols = cols
                if (!forUrlProbe && newCols > 0 && newCols != oldCols && scrollbackPushGeneration != pushGenBefore && scrollback.isNotEmpty()) {
                    reflowScrollbackLocked(newCols)
                }
                rows = newRows
                cols = newCols
                resizeGeneration++
                if (forUrlProbe) {
                    altResizeCoalescingActive = false
                    altResizeHoldStartMs = 0L
                    altResizeBurstListenUntilMs = 0L
                    handler.removeCallbacks(altResizeSettleRunnable)
                } else if (altScreenActive && (newRows != oldRows || newCols != oldCols)) {
                    val now = SystemClock.uptimeMillis()
                    altResizeBurstListenUntilMs = now + ALT_RESIZE_LISTEN_WINDOW_MS
                    // Latch the pre-SIGWINCH snapshot across the initial SSH RTT gap so
                    // Compose does not paint an intermediate locally-cropped frame before
                    // the remote TUI / tmux SIGWINCH redraw arrives (#936).
                    altResizeCoalescingActive = true
                    altResizeHoldStartMs = now
                    handler.removeCallbacks(altResizeSettleRunnable)
                    handler.postDelayed(altResizeSettleRunnable, ALT_RESIZE_INITIAL_LATCH_MS)
                }
                val currentDefaultFg = currentDefaultForeground
                val currentDefaultBg = currentDefaultBackground
                imageStore.rows = newRows
                imageStore.cols = newCols
                val oldLines = currentLines
                currentLines = List(newRows) { row ->
                    if (row < oldLines.size) {
                        if (newCols == oldCols) {
                            // Width unchanged (rows-only resize — height/keyboard/split changes):
                            // the old cells are still valid for this width, so keep the REAL
                            // content until invalidateDisplay()'s damage re-pull refreshes it.
                            oldLines[row]
                        } else {
                            // Width changed (pinch-zoom / rotation): clip or pad the cached
                            // cells to newCols so the screen retains its last visible content
                            // instead of flashing blank while the reflowed redraw arrives.
                            adaptCachedLineToCols(
                                oldLine = oldLines[row],
                                row = row,
                                newCols = newCols,
                                defaultFg = currentDefaultFg,
                                defaultBg = currentDefaultBg,
                            )
                        }
                    } else {
                        TerminalLine.empty(row, newCols, currentDefaultFg, currentDefaultBg)
                    }
                }
                if (newRows < oldLines.size) {
                    for (row in newRows until oldLines.size) {
                        removeStoredSegmentTexts(row)
                    }
                }
                pendingDamageRegions.clear()
                pendingDamageRegions.add(DamageRegion(0, newRows, 0, newCols, preserveSegments = true))
                requestProcessPendingUpdatesLocked()
            }
            // #272 diagnostics: correlate intermittent blanks with resizes.
            logger.debug("resize ${oldRows}x$oldCols -> ${newRows}x$newCols")
        }

        if (forUrlProbe) {
            processPendingUpdates()
            onResize?.invoke(TerminalDimensions(rows = newRows, columns = newCols))
        } else {
            // Resize callback - post to handler to avoid blocking native thread
            handler.post {
                onResize?.invoke(TerminalDimensions(rows = newRows, columns = newCols))
            }
        }
    }

    override fun isAltScreenUrlPotentiallyClipped(candidateUrl: String): Boolean {
        if (!isAltScreenActive() || candidateUrl.isBlank()) return false
        val snap = _snapshot.value
        if (snap.rows <= 0 || snap.cols <= 0 || snap.cols >= URL_PROBE_COLS) return false
        val normalized = normalizeUrlScheme(candidateUrl)
        val blocks = UrlGridResolver.resolve(snap.rows, snap.cols) { snap.lines[it] }
        val matching = blocks.filter { normalizeUrlScheme(it.url) == normalized }
        if (matching.isEmpty()) return false
        return matching.any { block ->
            block.isPotentiallyClipped(snap.rows, snap.cols) { snap.lines[it] }
        }
    }

    override suspend fun probeUnwrappedUrlViaTemporaryResize(initialUrl: String): String = probeUnwrappedUrlViaTemporaryResize(initialUrl, tapRow = -1, tapCol = -1)

    /**
     * Briefly widens an alternate-screen TUI/multiplexer session (`tmux`, `agy`,
     * `claude`, `opencode`, etc.) to [URL_PROBE_COLS] x `max(origRows, URL_PROBE_MIN_ROWS)`
     * so a TUI-viewport-clipped URL (e.g. `(1-20 of 30 lines)` when the soft keyboard
     * shrinks height) redraws intact on a single line, extracts the full URL, and
     * immediately restores the original viewport dimensions.
     */
    override suspend fun probeUnwrappedUrlViaTemporaryResize(
        initialUrl: String,
        tapRow: Int,
        tapCol: Int,
    ): String {
        if (!isAltScreenActive() || initialUrl.isBlank()) return initialUrl
        val origDims = dimensions
        val origRows = origDims.rows
        val origCols = origDims.columns
        val probeCols = URL_PROBE_COLS
        val probeRows = maxOf(origRows, URL_PROBE_MIN_ROWS)
        if (origCols >= probeCols || origRows <= 0 || origCols <= 0) return initialUrl

        val normalizedInitial = normalizeUrlScheme(initialUrl)
        val preSnap = _snapshot.value
        val preBlocks = if (preSnap.rows > 0 && preSnap.cols > 0) {
            UrlGridResolver.resolve(preSnap.rows, preSnap.cols) { preSnap.lines[it] }
        } else {
            emptyList()
        }
        val prePrefixBlocks = preBlocks.filter {
            normalizeUrlScheme(it.url).startsWith(normalizedInitial)
        }
        val tappedBlock = if (tapRow >= 0 && tapCol >= 0) {
            preBlocks.firstOrNull { it.contains(tapRow, tapCol) }
        } else {
            null
        }
        val targetOrdinal = if (tappedBlock != null) {
            prePrefixBlocks.indexOf(tappedBlock)
        } else {
            -1
        }

        // Skip resizing the remote PTY when the matched block(s) already terminated
        // cleanly on screen (e.g. mid-row followed by trailing blank space, #1006).
        val candidateBlocksToCheck = if (tappedBlock != null) {
            listOf(tappedBlock)
        } else {
            preBlocks.filter { normalizeUrlScheme(it.url) == normalizedInitial }
        }
        if (candidateBlocksToCheck.isNotEmpty() &&
            candidateBlocksToCheck.none { block ->
                block.isPotentiallyClipped(preSnap.rows, preSnap.cols) { preSnap.lines[it] }
            }
        ) {
            return initialUrl
        }

        if (!urlProbeBusy.compareAndSet(false, true)) return initialUrl

        var resolvedUrl: String? = null

        urlProbeInFlight = true
        try {
            resizeInternal(probeRows, probeCols, forUrlProbe = true)
            val seqAfterWiden = _snapshot.value.sequenceNumber

            withTimeoutOrNull(URL_PROBE_TIMEOUT_MS) {
                while (true) {
                    val syncActive = synchronized(damageLock) { synchronizedUpdateActive }
                    if (!syncActive) {
                        processPendingUpdates()
                    }
                    val snap = _snapshot.value
                    if (snap.cols == probeCols && snap.sequenceNumber > seqAfterWiden) {
                        val match = findMatchingUrlInSnapshot(
                            snap = snap,
                            normalizedInitial = normalizedInitial,
                            rawInitial = initialUrl,
                            preMatchCount = prePrefixBlocks.size,
                            targetOrdinal = targetOrdinal,
                        )
                        if (match != null) {
                            resolvedUrl = match
                            break
                        }
                    }
                    delay(URL_PROBE_POLL_MS)
                }
                // Allow one brief beat in case a large TUI redraw arrived across two slices.
                delay(URL_PROBE_SETTLE_MS)
                val syncActive = synchronized(damageLock) { synchronizedUpdateActive }
                if (!syncActive) {
                    processPendingUpdates()
                }
                val latest = _snapshot.value
                if (latest.cols == probeCols) {
                    val match = findMatchingUrlInSnapshot(
                        snap = latest,
                        normalizedInitial = normalizedInitial,
                        rawInitial = initialUrl,
                        preMatchCount = prePrefixBlocks.size,
                        targetOrdinal = targetOrdinal,
                    )
                    if (match != null) {
                        resolvedUrl = match
                    }
                }
            }
        } finally {
            try {
                resizeInternal(origRows, origCols, forUrlProbe = true)
                val seqAfterRestore = _snapshot.value.sequenceNumber
                withTimeoutOrNull(URL_PROBE_RESTORE_TIMEOUT_MS) {
                    while (true) {
                        val syncActive = synchronized(damageLock) { synchronizedUpdateActive }
                        if (!syncActive) {
                            processPendingUpdates()
                        }
                        val snap = _snapshot.value
                        if (snap.cols == origCols && snap.rows == origRows && snap.sequenceNumber > seqAfterRestore) {
                            break
                        }
                        delay(URL_PROBE_POLL_MS)
                    }
                    delay(URL_PROBE_SETTLE_MS)
                    val syncActive = synchronized(damageLock) { synchronizedUpdateActive }
                    if (!syncActive) {
                        processPendingUpdates()
                    }
                }
            } finally {
                urlProbeInFlight = false
                synchronized(rebuildLock) {
                    synchronized(configLock) {
                        if (!closed && terminalNativeDelegate.isInitialized()) {
                            synchronized(terminalNative) {
                                _snapshot.value = buildSnapshot()
                            }
                        }
                    }
                }
                urlProbeBusy.set(false)
            }
        }

        val best = resolvedUrl ?: return initialUrl
        return when {
            best == normalizedInitial -> initialUrl
            best.length > normalizedInitial.length -> best
            else -> initialUrl
        }
    }

    private fun normalizeUrlScheme(url: String): String = if (url.contains("://")) url else "https://$url"

    internal fun findMatchingUrlInSnapshot(
        snap: TerminalSnapshot,
        normalizedInitial: String,
        rawInitial: String,
        preMatchCount: Int,
        targetOrdinal: Int,
    ): String? {
        if (snap.rows <= 0 || snap.cols <= 0) return null
        val wideBlocks = UrlGridResolver.resolve(snap.rows, snap.cols) { snap.lines[it] }
        if (wideBlocks.isEmpty()) return null

        val wideCandidates = wideBlocks.map { normalizeUrlScheme(it.url) }
        val prefixMatches = wideCandidates.filter { it.startsWith(normalizedInitial) }.ifEmpty {
            if (!rawInitial.contains("://") && rawInitial.length >= 12) {
                wideCandidates.filter { it.contains(rawInitial) }
            } else {
                emptyList()
            }
        }
        if (prefixMatches.isEmpty()) return null

        // 1. When we know which ordinal among prefix-sharing URLs was tapped on the
        //    pre-probe screen and the widened screen preserves that count, pick the
        //    exact corresponding ordinal (never choosing by length alone, #1006).
        if (targetOrdinal >= 0 && prefixMatches.size == preMatchCount && targetOrdinal in prefixMatches.indices) {
            return prefixMatches[targetOrdinal]
        }

        // 2. If the full pre-probe URL itself exists verbatim as a standalone URL on
        //    the widened screen, keep it rather than substituting a longer extension URL.
        if (prefixMatches.contains(normalizedInitial)) {
            return normalizedInitial
        }

        // 3. `normalizedInitial` was genuinely clipped: accept only an unambiguous
        //    single completion; if several distinct URLs extend the clipped prefix,
        //    fall back to `normalizedInitial` rather than guessing.
        val distinctExtensions = prefixMatches.distinct()
        return if (distinctExtensions.size == 1) {
            distinctExtensions.single()
        } else {
            normalizedInitial
        }
    }

    /**
     * Dispatch a key event to the terminal.
     */
    override fun dispatchKey(modifiers: Int, key: Int) {
        whenOpen("dispatchKey") { terminalNative.dispatchKey(modifiers, key) }
    }

    /**
     * Dispatch a character to the terminal.
     */
    override fun dispatchCharacter(modifiers: Int, codepoint: Int) {
        whenOpen("dispatchCharacter") { terminalNative.dispatchCharacter(modifiers, codepoint) }
    }

    /**
     * Clears the terminal emulator screen.
     */
    override fun clearScreen() = writeInput("\u001B[2J\u001B[H".toByteArray())

    /**
     * Get the text output of the last completed command.
     */
    override fun getLastCommandOutput(): String? {
        val currentSnapshot = _snapshot.value
        val allLines = currentSnapshot.scrollback + currentSnapshot.lines
        return getLastCommandOutput(allLines)
    }

    override fun tapToPositionCursorOnPrompt(tapRow: Int, tapCol: Int): Boolean = dispatchTapToPositionCursor(this, _snapshot.value, tapRow, tapCol)

    override fun buildAgentSnapshot(
        includeSemanticSegments: Boolean,
        maxLines: Int,
    ): AgentSnapshot {
        val snap = _snapshot.value
        val (assetCount, placementCount) = synchronized(damageLock) {
            imageStore.assets.size to imageStore.placements.size
        }
        val cap = maxLines.coerceAtLeast(0)
        val take = if (cap == Int.MAX_VALUE) snap.lines.size else minOf(cap, snap.lines.size)
        val agentLines = snap.lines.take(take).map { line ->
            val segs = if (includeSemanticSegments) {
                line.semanticSegments.map { seg ->
                    AgentSemanticSegment(
                        startCol = seg.startCol,
                        endCol = seg.endCol,
                        type = seg.semanticType.name,
                        promptId = seg.promptId,
                        metadata = seg.metadata,
                    )
                }
            } else {
                emptyList()
            }
            val imgs = line.images.map { slice ->
                AgentImageSlice(
                    assetId = slice.asset.id,
                    left = slice.left,
                    right = slice.right,
                    sourceRow = slice.sourceRow,
                    rows = slice.rows,
                    sourceCol = slice.sourceCol,
                    columns = slice.columns,
                    z = slice.z,
                )
            }
            AgentLine(
                text = line.text,
                softWrapped = line.softWrapped,
                semanticSegments = segs,
                images = imgs,
            )
        }
        return AgentSnapshot(
            rows = snap.rows,
            cols = snap.cols,
            cursorRow = snap.cursorRow,
            cursorCol = snap.cursorCol,
            cursorVisible = snap.cursorVisible,
            terminalTitle = snap.terminalTitle,
            scrollbackSize = snap.scrollback.size,
            lines = agentLines,
            scrollbackEvictedCount = snap.scrollbackEvictedCount,
            imageAssetCount = assetCount,
            imagePlacementCount = placementCount,
        )
    }

    override fun getUrls(scope: UrlScanScope): List<TerminalUrl> {
        val currentSnapshot = _snapshot.value
        val altScreen = synchronized(damageLock) {
            altScreenActive
        }
        return extractUrls(currentSnapshot.linesForUrlScan(scope, altScreen))
    }

    /**
     * Set ANSI palette colors (indices 0-15).
     *
     * This configures the 16 ANSI colors used by terminal escape sequences.
     * Changing the palette triggers a full redraw with new colors.
     *
     * @param ansiColors IntArray of ARGB colors (size 16 for all ANSI colors)
     * @return Number of colors set, or -1 on error
     */
    override fun setAnsiPalette(ansiColors: IntArray): Int {
        require(ansiColors.size >= 16) {
            "ANSI palette must contain 16 colors"
        }
        // -1 is this API's existing "did not happen" value, so a closed
        // terminal reports the same thing a failed call always did.
        var result = -1
        whenOpen("setAnsiPalette") { result = terminalNative.setPaletteColors(ansiColors, 16) }
        invalidateDisplay()
        return result
    }

    /**
     * Set default terminal colors.
     *
     * These colors are used when terminal content explicitly requests
     * "default" foreground or background (different from ANSI color 7/0).
     * Changing default colors triggers a full redraw.
     *
     * @param foreground ARGB foreground color
     * @param background ARGB background color
     * @return 0 on success, -1 on error
     */
    override fun setDefaultColors(foreground: Int, background: Int): Int {
        synchronized(damageLock) {
            currentDefaultForeground = Color(foreground)
            currentDefaultBackground = Color(background)
        }
        var result = -1
        whenOpen("setDefaultColors") { result = terminalNative.setDefaultColors(foreground, background) }
        invalidateDisplay()
        return result
    }

    /**
     * Apply a complete color scheme to the terminal.
     *
     * Convenience method that sets both ANSI palette and default colors
     * from a color scheme. This is the recommended way to apply themes.
     *
     * @param ansiColors IntArray of 16 ARGB colors for ANSI palette
     * @param defaultForeground ARGB color for default foreground
     * @param defaultBackground ARGB color for default background
     */
    override fun applyColorScheme(
        ansiColors: IntArray,
        defaultForeground: Int,
        defaultBackground: Int,
    ) {
        require(ansiColors.size >= 16) {
            "Color scheme must provide 16 ANSI colors"
        }

        setAnsiPalette(ansiColors)
        setDefaultColors(defaultForeground, defaultBackground)
    }

    // ================================================================================
    // TerminalCallbacks implementation
    // ================================================================================

    override fun damage(startRow: Int, endRow: Int, startCol: Int, endCol: Int): Int {
        synchronized(damageLock) {
            if (altScreenActive &&
                (endRow - startRow) >= (rows - 2).coerceAtLeast(2) &&
                (endCol - startCol) >= (cols / 2).coerceAtLeast(1)
            ) {
                noteRapidScrollRowsLocked(endRow - startRow)
            }
            addDamageRegion(startRow, endRow, startCol, endCol)
            requestProcessPendingUpdatesLocked()
        }
        return 0
    }

    override fun moverect(dest: TermRect, src: TermRect): Int {
        // Treat moverect as display damage on the destination. Semantic segments
        // are shifted alongside the moved text elsewhere, so preserve them here.
        synchronized(damageLock) {
            if (src.startRow > dest.startRow &&
                (dest.endCol - dest.startCol) >= (cols / 2).coerceAtLeast(1)
            ) {
                noteRapidScrollRowsLocked(src.startRow - dest.startRow)
            }
            for (row in dest.startRow until dest.endRow) {
                movedSegmentRows.add(row)
            }
            addDamageRegion(dest.startRow, dest.endRow, dest.startCol, dest.endCol, preserveSegments = true)
            requestProcessPendingUpdatesLocked()
        }
        return 0
    }

    override fun moveCursor(pos: CursorPosition, oldPos: CursorPosition, visible: Boolean): Int {
        synchronized(damageLock) {
            cursorRow = pos.row
            cursorCol = pos.col
            cursorVisible = visible
            cursorMoved = true
            requestProcessPendingUpdatesLocked()
        }
        return 0
    }

    override fun setTermProp(prop: Int, value: TerminalProperty): Int {
        synchronized(damageLock) {
            when (value) {
                is TerminalProperty.StringValue -> {
                    // Property 4 is VTERM_PROP_TITLE (vterm.h:257; 7 is MOUSE)
                    if (prop == 4) {
                        terminalTitleText = value.value
                        _terminalTitle.value = value.value
                        propertyChanged = true
                    }
                }

                is TerminalProperty.BoolValue -> {
                    when (prop) {
                        // Property 1 is VTERM_PROP_CURSORVISIBLE (from vterm.h line 254)
                        1 -> {
                            cursorVisible = value.value
                            propertyChanged = true
                        }

                        // Property 2 is VTERM_PROP_CURSORBLINK (from vterm.h line 255)
                        2 -> {
                            cursorBlink = value.value
                            propertyChanged = true
                        }

                        // Property 3 is VTERM_PROP_ALTSCREEN. On the
                        // transition OFF (alt-screen → primary), force
                        // a full screen redamage so the renderer re-
                        // pulls every cell from libvterm — otherwise we
                        // sometimes inherit stale cached lines from
                        // before alt-screen activated, surfacing as
                        // "garbage in scrollback after nano exit"
                        // (#120). The transition ON path doesn't need
                        // it — alt-screen activation always paints a
                        // fresh buffer.
                        3 -> {
                            imageStore.switchScreen(value.value)
                            altScreenActive = value.value
                            if (!value.value) {
                                altResizeCoalescingActive = false
                                altResizeHoldStartMs = 0L
                                altResizeBurstListenUntilMs = 0L
                                handler.removeCallbacks(altResizeSettleRunnable)
                            }
                            propertyChanged = true
                            if (!value.value) {
                                pendingDamageRegions.clear()
                                addDamageRegion(0, rows, 0, cols)
                            }
                        }

                        // Property 10 is VTERM_PROP_SYNCUPDATE (DEC private mode 2026)
                        10 -> {
                            if (value.value) {
                                synchronizedUpdateActive = true
                                handler.removeCallbacks(syncTimeoutRunnable)
                                handler.postDelayed(syncTimeoutRunnable, SYNC_UPDATE_TIMEOUT_MS)
                            } else {
                                synchronizedUpdateActive = false
                                handler.removeCallbacks(syncTimeoutRunnable)
                                propertyChanged = true
                            }
                        }
                    }
                }

                is TerminalProperty.IntValue -> {
                    // Property 6 is VTERM_PROP_CURSORSHAPE (from vterm.h line 260)
                    if (prop == 6) {
                        cursorShape = when (value.value) {
                            1 -> CursorShape.BLOCK

                            // VTERM_PROP_CURSORSHAPE_BLOCK
                            2 -> CursorShape.UNDERLINE

                            // VTERM_PROP_CURSORSHAPE_UNDERLINE
                            3 -> CursorShape.BAR_LEFT

                            // VTERM_PROP_CURSORSHAPE_BAR_LEFT
                            else -> CursorShape.BLOCK
                        }
                        propertyChanged = true
                    }
                }

                else -> {
                    // Other properties not handled
                }
            }
            if (propertyChanged) {
                requestProcessPendingUpdatesLocked()
            }
        }
        return 0
    }

    override fun bell(): Int {
        // Bell callback - post to handler to avoid blocking native thread
        handler.post {
            onBell?.invoke()
        }
        return 0
    }

    override fun pushScrollbackLine(cols: Int, cells: Array<ScreenCell>, softWrapped: Boolean): Int = pushScrollbackLine(cols, cells, softWrapped, scrollEndRow = -1)

    override fun pushScrollbackLinePacked(
        cellCount: Int,
        chars: CharArray,
        cellMeta: ByteArray,
        fgColors: IntArray,
        bgColors: IntArray,
        styleFlags: IntArray,
        softWrapped: Boolean,
        scrollEndRow: Int,
    ): Int {
        val cellList = if (maxScrollbackLines <= 0) {
            emptyList()
        } else {
            val built = ArrayList<TerminalLine.Cell>(cellCount)
            var charOffset = 0
            for (idx in 0 until cellCount) {
                val meta = cellMeta[idx].toInt() and 0xFF
                val utf16Len = meta and 0x3F
                val width = (meta ushr 6).coerceIn(1, 2)
                if (utf16Len <= 0 || charOffset + utf16Len > chars.size) break
                val ch = chars[charOffset]
                val extra = if (utf16Len == 1) {
                    TerminalLine.EMPTY_COMBINING_CHARS
                } else {
                    ArrayList<Char>(utf16Len - 1).apply {
                        for (k in 1 until utf16Len) {
                            add(chars[charOffset + k])
                        }
                    }
                }
                charOffset += utf16Len
                val flags = styleFlags[idx]
                built.add(
                    TerminalLine.Cell(
                        char = ch,
                        combiningChars = extra,
                        fgColor = Color(fgColors[idx]),
                        bgColor = Color(bgColors[idx]),
                        bold = (flags and 1) != 0,
                        italic = (flags and 2) != 0,
                        underline = (flags ushr 8) and 0xFF,
                        reverse = (flags and 4) != 0,
                        strike = (flags and 8) != 0,
                        width = width,
                        isDefaultFg = (flags and 16) != 0,
                        isDefaultBg = (flags and 32) != 0,
                    ),
                )
            }
            built
        }
        appendScrollbackCells(cellList, softWrapped, scrollEndRow)
        return 0
    }

    override fun pushScrollbackLine(
        cols: Int,
        cells: Array<ScreenCell>,
        softWrapped: Boolean,
        scrollEndRow: Int,
    ): Int {
        // Convert ScreenCell array to TerminalLine
        val (defFg, defBg) = synchronized(damageLock) {
            currentDefaultForeground to currentDefaultBackground
        }
        val cellList = cells.take(cols).map { screenCell ->
            val defaultFg = screenCell.fgRed < 0
            val defaultBg = screenCell.bgRed < 0
            TerminalLine.Cell(
                char = screenCell.char,
                combiningChars = screenCell.combiningChars.filter { it != '\u0000' },
                fgColor = if (defaultFg) defFg else Color(screenCell.fgRed, screenCell.fgGreen, screenCell.fgBlue),
                bgColor = if (defaultBg) defBg else Color(screenCell.bgRed, screenCell.bgGreen, screenCell.bgBlue),
                bold = screenCell.bold,
                italic = screenCell.italic,
                underline = screenCell.underline,
                reverse = screenCell.reverse,
                strike = screenCell.strike,
                width = screenCell.width,
                isDefaultFg = defaultFg,
                isDefaultBg = defaultBg,
            )
        }
        appendScrollbackCells(cellList, softWrapped, scrollEndRow)
        return 0
    }

    private fun appendScrollbackCells(
        cellList: List<TerminalLine.Cell>,
        softWrapped: Boolean,
        scrollEndRow: Int,
    ) {
        synchronized(damageLock) {
            noteRapidScrollRowsLocked(1)
            val shiftEnd = if (scrollEndRow > 0) {
                scrollEndRow.coerceAtMost(currentLines.size)
            } else {
                currentLines.size
            }
            val scrolledOutHyperlink = oscParser.onScrollRegionUp(shiftEnd, cols)?.let { action ->
                SemanticSegment(
                    startCol = action.startCol,
                    endCol = action.endCol,
                    semanticType = action.type,
                    metadata = action.metadata,
                    promptId = action.promptId,
                )
            }
            // Preserve semantic segments from line 0 (the line being scrolled out)
            // before shifting remaining segments within the scroll region.
            val baseLine0Segments = if (currentLines.isNotEmpty()) {
                currentLines[0].semanticSegments.filter { scrolledOutTextStillMatches(it, cellList) }
            } else {
                emptyList()
            }
            val line0Segments = if (scrolledOutHyperlink != null) {
                (baseLine0Segments + scrolledOutHyperlink).sortedBy { it.startCol }
            } else {
                baseLine0Segments
            }

            if (maxScrollbackLines > 0) {
                val line = TerminalLine(row = -1, cells = cellList, softWrapped = softWrapped, semanticSegments = line0Segments)
                scrollback.add(line)
                scrollbackPushGeneration++
                if (scrollback.size > maxScrollbackLines) {
                    scrollback.removeAt(0)
                    scrollbackEvictedCount++
                    // The ring now holds exactly maxScrollbackLines history rows, so drop
                    // any image placement that can no longer be reached by a history
                    // line's snapshot query (row - size ≥ -maxScrollbackLines). #583
                    imageStore.trimHistory(maxScrollbackLines)
                }
                scrollbackDirty = true
            } else {
                scrollbackPushGeneration++
                scrollbackEvictedCount++
            }

            if (pendingSemanticSegments.isNotEmpty() && shiftEnd > 0) {
                val shiftedPending = ArrayList<PendingSemanticSegment>(pendingSemanticSegments.size)
                for (seg in pendingSemanticSegments) {
                    when {
                        seg.row == 0 -> Unit
                        seg.row in 1 until shiftEnd -> shiftedPending.add(seg.copy(row = seg.row - 1))
                        else -> shiftedPending.add(seg)
                    }
                }
                pendingSemanticSegments.clear()
                pendingSemanticSegments.addAll(shiftedPending)
            }

            // Under VTERM_DAMAGE_SCROLL, sb_pushline runs before moverect_user, so
            // use scrollEndRow passed directly from libvterm's moverect_internal /
            // resize_buffer. Only shift semanticSegments — never copy row+1's cells
            // onto row, which shifted undamaged lines below a DECSTBM region and
            // duplicated bottom cells before damage flushed.
            if (currentLines.size > 1 && currentLines.any { it.semanticSegments.isNotEmpty() }) {
                val newLines = currentLines.toMutableList()
                for (row in 0 until shiftEnd - 1) {
                    shiftStoredSegmentTexts(fromRow = row + 1, toRow = row)
                    val movedSegments = currentLines[row + 1].semanticSegments
                    if (currentLines[row].semanticSegments != movedSegments) {
                        newLines[row] = currentLines[row].copy(semanticSegments = movedSegments)
                    }
                }
                if (shiftEnd in 1..currentLines.size) {
                    removeStoredSegmentTexts(shiftEnd - 1)
                    if (currentLines[shiftEnd - 1].semanticSegments.isNotEmpty()) {
                        newLines[shiftEnd - 1] = currentLines[shiftEnd - 1].copy(
                            semanticSegments = emptyList(),
                        )
                    }
                }
                currentLines = newLines
            }

            propertyChanged = true
            requestProcessPendingUpdatesLocked()
        }
    }

    /**
     * Re-wrap [scrollback] chains to [newCols] display columns under [damageLock].
     *
     * Adjacent entries connected by [TerminalLine.softWrapped] are joined into a
     * single logical chain and re-split at [newCols] (honoring fullwidth glyphs
     * and preserving/coalescing [SemanticSegment] column ranges). If the final
     * entry in [scrollback] has `softWrapped = true` (its continuation tail lives
     * on row 0 of the active screen), that trailing `softWrapped = true` flag is
     * preserved on the re-wrapped tail chunk.
     */
    private fun reflowScrollbackLocked(newCols: Int) {
        if (newCols <= 0 || scrollback.isEmpty()) return
        val defaultBg = currentDefaultBackground
        val maxCellWidth = newCols.coerceIn(1, 2)

        fun TerminalLine.Cell.isTrailingBlank(): Boolean = char == ' ' &&
            combiningChars.isEmpty() &&
            !isImagePlaceholder &&
            (isDefaultBg || bgColor == defaultBg) &&
            !reverse &&
            !strike &&
            underline == 0

        val rebuilt = ArrayList<TerminalLine>(scrollback.size)
        var i = 0
        while (i < scrollback.size) {
            var chainEnd = i
            while (chainEnd < scrollback.size - 1 && scrollback[chainEnd].softWrapped) {
                chainEnd++
            }
            val chainTrailingSoftWrap = scrollback[chainEnd].softWrapped

            val chainCells = ArrayList<TerminalLine.Cell>()
            val chainSegments = ArrayList<SemanticSegment>()

            for (idx in i..chainEnd) {
                val srcLine = scrollback[idx]
                val effectiveCount = if (idx == chainEnd && !chainTrailingSoftWrap) {
                    val segMaxEnd = srcLine.semanticSegments
                        .maxOfOrNull { it.endCol }
                        ?.coerceIn(0, srcLine.cells.size)
                        ?: 0
                    val lastContent = srcLine.cells.indexOfLast { !it.isTrailingBlank() } + 1
                    lastContent.coerceAtLeast(segMaxEnd)
                } else {
                    srcLine.cells.size
                }

                val cellBase = chainCells.size
                if (effectiveCount > 0) {
                    chainCells.addAll(srcLine.cells.subList(0, effectiveCount))
                }
                for (seg in srcLine.semanticSegments) {
                    val s = seg.startCol.coerceIn(0, effectiveCount)
                    val e = seg.endCol.coerceIn(s, effectiveCount)
                    if (e > s || seg.startCol == seg.endCol) {
                        val mappedStart = cellBase + s
                        val mappedEnd = cellBase + e
                        val prev = chainSegments.lastOrNull()
                        if (prev != null &&
                            e > s &&
                            prev.endCol > prev.startCol &&
                            prev.endCol == mappedStart &&
                            prev.semanticType == seg.semanticType &&
                            prev.metadata == seg.metadata &&
                            prev.promptId == seg.promptId
                        ) {
                            chainSegments[chainSegments.lastIndex] = prev.copy(endCol = mappedEnd)
                        } else {
                            chainSegments.add(seg.copy(startCol = mappedStart, endCol = mappedEnd))
                        }
                    }
                }
            }

            if (chainCells.isEmpty()) {
                rebuilt.add(
                    TerminalLine(
                        row = -1,
                        cells = emptyList(),
                        softWrapped = chainTrailingSoftWrap,
                        semanticSegments = chainSegments,
                    ),
                )
            } else {
                val chunkBounds = ArrayList<IntRange>()
                var chunkStart = 0
                var colInChunk = 0
                for (cellIdx in chainCells.indices) {
                    val w = chainCells[cellIdx].width.coerceIn(1, maxCellWidth)
                    if (colInChunk + w > newCols && colInChunk > 0) {
                        chunkBounds.add(chunkStart until cellIdx)
                        chunkStart = cellIdx
                        colInChunk = 0
                    }
                    colInChunk += w
                }
                chunkBounds.add(chunkStart until chainCells.size)

                for ((chunkIdx, range) in chunkBounds.withIndex()) {
                    val cStart = range.first
                    val cEnd = range.last + 1
                    val isLastChunk = chunkIdx == chunkBounds.lastIndex
                    val chunkSegs = if (chainSegments.isEmpty()) {
                        emptyList()
                    } else {
                        chainSegments.mapNotNull { seg ->
                            if (seg.startCol < seg.endCol) {
                                if (seg.startCol < cEnd && cStart < seg.endCol) {
                                    seg.copy(
                                        startCol = (seg.startCol - cStart).coerceAtLeast(0),
                                        endCol = (seg.endCol - cStart).coerceAtMost(cEnd - cStart),
                                    )
                                } else {
                                    null
                                }
                            } else if (seg.startCol in cStart until cEnd || (isLastChunk && seg.startCol == cEnd)) {
                                val localPos = seg.startCol - cStart
                                seg.copy(startCol = localPos, endCol = localPos)
                            } else {
                                null
                            }
                        }
                    }
                    rebuilt.add(
                        TerminalLine(
                            row = -1,
                            cells = chainCells.subList(cStart, cEnd).toList(),
                            softWrapped = if (!isLastChunk) true else chainTrailingSoftWrap,
                            semanticSegments = chunkSegs,
                        ),
                    )
                }
            }

            i = chainEnd + 1
        }

        scrollback.clear()
        if (maxScrollbackLines == 0) {
            scrollbackEvictedCount += rebuilt.size
            imageStore.trimHistory(0)
        } else if (rebuilt.size > maxScrollbackLines) {
            val overflow = rebuilt.size - maxScrollbackLines
            scrollback.addAll(rebuilt.subList(overflow, rebuilt.size))
            scrollbackEvictedCount += overflow
            imageStore.trimHistory(maxScrollbackLines)
        } else {
            scrollback.addAll(rebuilt)
        }
        scrollbackDirty = true
        propertyChanged = true
    }

    override fun clearScrollback(): Int {
        synchronized(damageLock) {
            imageStore.trimHistory(0)
            scrollback.clear()
            scrollbackEvictedCount = 0L
            scrollbackDirty = true
            propertyChanged = true
            requestProcessPendingUpdatesLocked()
        }
        return 0
    }

    override fun popScrollbackLine(cols: Int, cells: Array<ScreenCell>): Int {
        val poppedSoftWrapped: Boolean
        synchronized(damageLock) {
            if (scrollback.isEmpty()) return 0
            if (!backfillScrollbackOnGrow) return 0

            var line = scrollback.removeAt(scrollback.size - 1)
            scrollbackDirty = true

            // #478: measure and split by DISPLAY columns (not cell count), since
            // invokePushScrollbackLine omits width-2 continuation placeholders and
            // libvterm's sb_popline loop indexes sb_buffer by display column
            // (`pos.col += sb_buffer[pos.col].width`).
            val lastContentIdx = line.cells.indexOfLast {
                it.char != ' ' || it.combiningChars.isNotEmpty()
            }
            val contentCells = if (lastContentIdx >= 0) {
                line.cells.subList(0, lastContentIdx + 1)
            } else {
                emptyList()
            }
            val maxCellWidth = cols.coerceIn(1, 2)
            val totalDisplayCols = contentCells.sumOf { it.width.coerceIn(1, maxCellWidth) }
            if (cols > 0 && totalDisplayCols > cols) {
                var chunkStartIdx = 0
                var colInChunk = 0
                for (idx in contentCells.indices) {
                    val w = contentCells[idx].width.coerceIn(1, maxCellWidth)
                    if (colInChunk + w > cols && colInChunk > 0) {
                        chunkStartIdx = idx
                        colInChunk = 0
                    }
                    colInChunk += w
                }
                if (chunkStartIdx > 0) {
                    scrollback.add(
                        line.copy(
                            cells = contentCells.subList(0, chunkStartIdx).toList(),
                            softWrapped = true,
                        ),
                    )
                    line = line.copy(cells = contentCells.subList(chunkStartIdx, contentCells.size).toList())
                }
            }
            poppedSoftWrapped = line.softWrapped

            fun blankScreenCell() = ScreenCell(
                char = '\u0000',
                fgRed = DEFAULT_COLOR,
                fgGreen = 0,
                fgBlue = 0,
                bgRed = DEFAULT_COLOR,
                bgGreen = 0,
                bgBlue = 0,
            )

            // Place each cell at its display column so wide glyphs advance by 2 columns
            // instead of having the following character skipped by libvterm.
            // A red channel of DEFAULT_COLOR hands native the terminal's default
            // colour so cells pushed with the default follow the current theme.
            val limit = minOf(cols, cells.size)
            var displayCol = 0
            for (cell in line.cells) {
                if (displayCol >= limit) break
                val w = if (cell.width == 2 && displayCol + 1 < limit) 2 else 1
                cells[displayCol] = ScreenCell(
                    char = cell.char,
                    combiningChars = cell.combiningChars,
                    fgRed = if (cell.isDefaultFg) DEFAULT_COLOR else (cell.fgColor.red * 255).toInt(),
                    fgGreen = (cell.fgColor.green * 255).toInt(),
                    fgBlue = (cell.fgColor.blue * 255).toInt(),
                    bgRed = if (cell.isDefaultBg) DEFAULT_COLOR else (cell.bgColor.red * 255).toInt(),
                    bgGreen = (cell.bgColor.green * 255).toInt(),
                    bgBlue = (cell.bgColor.blue * 255).toInt(),
                    bold = cell.bold,
                    italic = cell.italic,
                    underline = cell.underline,
                    reverse = cell.reverse,
                    strike = cell.strike,
                    width = w,
                )
                if (w == 2) {
                    cells[displayCol + 1] = blankScreenCell()
                }
                displayCol += w
            }
            while (displayCol < limit) {
                cells[displayCol] = blankScreenCell()
                displayCol++
            }

            propertyChanged = true
            requestProcessPendingUpdatesLocked()
        }
        return if (poppedSoftWrapped) 2 else 1
    }

    override fun onKeyboardInput(data: ByteArray): Int {
        // Keyboard output callback - post to handler
        handler.post {
            onKeyboardInput.invoke(data)
        }
        return 0
    }

    override fun onOscSequence(command: Int, payload: String, cursorRow: Int, cursorCol: Int): Int {
        // Use the native cursor position from libvterm for OSC sequence processing
        val actions = synchronized(damageLock) {
            oscParser.parse(command, payload, cursorRow, cursorCol, cols)
        }

        synchronized(damageLock) {
            for (action in actions) {
                when (action) {
                    is OscParser.Action.AddSegment -> {
                        addSemanticSegment(
                            action.row,
                            action.startCol,
                            action.endCol,
                            action.type,
                            action.metadata,
                            action.promptId,
                        )
                    }

                    is OscParser.Action.SetCursorShape -> {
                        cursorShape = action.shape
                        propertyChanged = true
                        requestProcessPendingUpdatesLocked()
                    }

                    is OscParser.Action.ClipboardCopy -> {
                        // Post clipboard copy to handler thread to avoid blocking native callback
                        handler.post {
                            onClipboardCopy?.invoke(action.data)
                        }
                    }

                    is OscParser.Action.SetProgress -> {
                        // Post progress change to handler thread to avoid blocking native callback
                        handler.post {
                            onProgressChange?.invoke(action.state, action.progress)
                        }
                    }
                }
            }
        }
        return 1
    }

    /**
     * Apply a semantic segment immediately to the current line.
     * Segments are applied immediately so they can be properly shifted during scroll.
     */
    private fun addSemanticSegment(
        row: Int,
        startCol: Int,
        endCol: Int,
        semanticType: SemanticType,
        metadata: String?,
        promptId: Int,
    ) {
        synchronized(damageLock) {
            // Apply immediately to currentLines so segments are shifted correctly during scroll
            if (row < 0 || row >= currentLines.size) {
                return
            }

            val line = currentLines[row]
            val newSegment = SemanticSegment(
                startCol = startCol,
                endCol = endCol,
                semanticType = semanticType,
                metadata = metadata,
                promptId = promptId,
            )

            val updatedSegments = (line.semanticSegments + newSegment).sortedBy { it.startCol }
            currentLines = currentLines.toMutableList().apply {
                this[row] = line.copy(semanticSegments = updatedSegments)
            }
            pendingSemanticSegments.add(
                PendingSemanticSegment(
                    row = row,
                    startCol = startCol,
                    endCol = endCol,
                    semanticType = semanticType,
                    metadata = metadata,
                    promptId = promptId,
                    // Read now: later output in the same batch can replace this text.
                    linkedText = if (semanticType == SemanticType.HYPERLINK) {
                        terminalNative.getCellText(row, startCol, endCol)
                    } else {
                        null
                    },
                ),
            )

            // Mark for update so processPendingUpdates runs
            propertyChanged = true
            requestProcessPendingUpdatesLocked()
        }
    }

    // ================================================================================
    // Internal snapshot building
    // ================================================================================

    @VisibleForTesting
    internal fun currentLineTextForTesting(row: Int): String = synchronized(damageLock) {
        currentLines.getOrNull(row)?.text ?: ""
    }

    private fun adaptCachedLineToCols(
        oldLine: TerminalLine,
        row: Int,
        newCols: Int,
        defaultFg: Color,
        defaultBg: Color,
    ): TerminalLine {
        if (newCols <= 0) {
            return TerminalLine.empty(row, 0, defaultFg, defaultBg)
        }
        val adaptedCells = ArrayList<TerminalLine.Cell>(newCols)
        var usedCols = 0
        for (cell in oldLine.cells) {
            val w = cell.width.coerceIn(1, 2)
            if (usedCols + w > newCols) break
            adaptedCells.add(cell)
            usedCols += w
        }
        while (usedCols < newCols) {
            adaptedCells.add(
                TerminalLine.Cell(
                    char = ' ',
                    fgColor = defaultFg,
                    bgColor = defaultBg,
                ),
            )
            usedCols++
        }
        val clampedSegments = oldLine.semanticSegments.mapNotNull { seg ->
            val s = seg.startCol.coerceIn(0, adaptedCells.size)
            val e = seg.endCol.coerceIn(s, adaptedCells.size)
            if (e > s || (seg.startCol == seg.endCol && s <= adaptedCells.size)) {
                seg.copy(startCol = s, endCol = e)
            } else {
                null
            }
        }
        return TerminalLine(
            row = row,
            cells = adaptedCells,
            softWrapped = oldLine.softWrapped,
            semanticSegments = clampedSegments,
        )
    }

    /**
     * Process pending updates and emit new snapshot.
     * This runs on the Handler thread, NOT in the JNI callback.
     */
    @VisibleForTesting
    fun processPendingUpdates() {
        synchronized(damageLock) {
            if (synchronizedUpdateActive) return
            if (altResizeCoalescingActive) {
                altResizeCoalescingActive = false
                altResizeHoldStartMs = 0L
                handler.removeCallbacks(altResizeSettleRunnable)
            }
            if (scrollBurstCoalescingActive) {
                scrollBurstCoalescingActive = false
                scrollBurstHoldStartMs = 0L
                scrollBurstWindowRows = 0
                scrollBurstWindowStartMs = 0L
                handler.removeCallbacks(scrollBurstSettleRunnable)
            }
        }
        // A frame callback posted before close() still fires: Choreographer
        // callbacks are not in the Handler queue that close() drains, and no
        // reference is kept to remove them with. The rebuild below reads cells
        // out of the native terminal, so this guard is what stops it reading a
        // terminal that has been freed.
        whenOpen("processPendingUpdates") { processPendingUpdatesInner() }
    }

    private fun processScheduledPendingUpdates() {
        synchronized(damageLock) {
            if (synchronizedUpdateActive || altResizeCoalescingActive || scrollBurstCoalescingActive) {
                damagePosted = false
                return
            }
        }
        whenOpen("processPendingUpdates") { processPendingUpdatesInner() }
    }

    private fun processPendingUpdatesInner(): Unit = synchronized(rebuildLock) {
        synchronized(configLock) {
            if (closed) return
            if (!terminalNativeDelegate.isInitialized()) {
                val hasPending = synchronized(damageLock) {
                    pendingDamageRegions.isNotEmpty() || cursorMoved || propertyChanged
                }
                if (!hasPending) return
            }
            val native = terminalNative
            synchronized(native) {
                if (closed) return
                val useSharedPool = !rebuildInProgress
                if (useSharedPool) {
                    rebuildInProgress = true
                }
                try {
                    // Collect pending changes atomically under damageLock while holding
                    // terminalNative, so no concurrent writeInput() on the SSH reader
                    // thread can interleave mid-batch and splice two native terminal
                    // states across rows or prematurely drain pendingSemanticSegments.
                    val damageRegions: List<DamageRegion>
                    val segmentsToApply: List<PendingSemanticSegment>
                    val needsUpdate: Boolean
                    val movedRows: Set<Int>
                    val batchResizeGen: Long
                    val batchRows: Int
                    synchronized(damageLock) {
                        damageRegions = pendingDamageRegions.toList()
                        pendingDamageRegions.clear()
                        segmentsToApply = pendingSemanticSegments.toList()
                        pendingSemanticSegments.clear()
                        movedRows = movedSegmentRows.toSet()
                        movedSegmentRows.clear()
                        damagePosted = false
                        needsUpdate = damageRegions.isNotEmpty() || segmentsToApply.isNotEmpty() || cursorMoved || propertyChanged
                        cursorMoved = false
                        propertyChanged = false
                        batchResizeGen = resizeGeneration
                        batchRows = rows
                    }

                    if (!needsUpdate) return

                    // Update damaged lines (safe to call getRowRuns now - not in callback)
                    val rebuiltRows = BooleanArray(batchRows.coerceAtLeast(0))
                    for (region in damageRegions) {
                        if (batchRows <= 0) break
                        // Ensure row is within bounds [0, batchRows)
                        val startRow = region.startRow.coerceIn(0, batchRows - 1)
                        val endRow = region.endRow.coerceIn(startRow, batchRows) // endRow is exclusive
                        for (row in startRow until endRow) {
                            val applied = updateLine(
                                row = row,
                                damageRegion = region,
                                preserveMovedSegments = row in movedRows,
                                rebuiltRowsInBatch = rebuiltRows,
                                expectedResizeGen = batchResizeGen,
                                useSharedPool = useSharedPool,
                            )
                            if (applied && row in rebuiltRows.indices) {
                                rebuiltRows[row] = true
                            }
                        }
                    }

                    for (segment in segmentsToApply) {
                        applySemanticSegment(segment)
                    }

                    // Build and emit new snapshot
                    val newSnapshot = buildSnapshot()
                    _snapshot.value = newSnapshot
                } finally {
                    if (useSharedPool) {
                        rebuildInProgress = false
                    }
                }
            }
        }
    }

    /**
     * Apply a semantic segment to a line.
     * This is called during processPendingUpdates when the actual text is available.
     */
    private fun applySemanticSegment(segment: PendingSemanticSegment) = synchronized(damageLock) {
        val row = segment.row

        // Ensure row is valid
        if (row < 0 || row >= currentLines.size) {
            return@synchronized
        }

        val line = currentLines[row]
        val newSegment = segment.toSemanticSegment()
        if (segment.semanticType == SemanticType.HYPERLINK) {
            if (!isValidCellRange(segment.startCol, segment.endCol, line.cells.size)) return@synchronized
            val linkedText = cellText(line.cells, segment.startCol, segment.endCol)
            // Other text, or none, took these cells after the link closed.
            if (linkedText.all { it == '\u0000' || it.isWhitespace() } || linkedText != segment.linkedText) {
                // addSemanticSegment() put it on the line before the redraw was read.
                currentLines = currentLines.toMutableList().apply {
                    this[row] = line.copy(semanticSegments = line.semanticSegments - newSegment)
                }
                return@synchronized
            }
        }

        if (newSegment in line.semanticSegments) {
            storeSegmentText(row, newSegment, line)
            return@synchronized
        }

        // Add to existing segments (sorted by startCol)
        val updatedSegments = (line.semanticSegments + newSegment)
            .sortedBy { it.startCol }

        // Update the line with new segments
        currentLines = currentLines.toMutableList().apply {
            this[row] = line.copy(semanticSegments = updatedSegments)
        }
        storeSegmentText(row, newSegment, line)
    }

    /**
     * Update a single line by fetching cell data from the terminal.
     */
    private fun updateLine(
        row: Int,
        damageRegion: DamageRegion,
        preserveMovedSegments: Boolean,
        rebuiltRowsInBatch: BooleanArray? = null,
        expectedResizeGen: Long,
        useSharedPool: Boolean = true,
    ): Boolean {
        // Capture geometry and default colors atomically under damageLock.
        val localCols: Int
        val currentDefaultFg: Color
        val currentDefaultBg: Color
        synchronized(damageLock) {
            if (resizeGeneration != expectedResizeGen || row !in 0..<rows) {
                return false
            }
            localCols = cols
            currentDefaultFg = currentDefaultForeground
            currentDefaultBg = currentDefaultBackground
        }

        val cells = ArrayList<TerminalLine.Cell>(localCols)
        val runs = acquireRowRunPool(localCols, useSharedPool)

        // #749: fetch the whole row in ONE native call. The previous loop
        // called getCellRun() once per style run, each call taking and
        // releasing the native lock independently, so a writeInput() from
        // the SSH reader thread could land between two runs of the same
        // rebuild and splice pre- and post-write cells into one cached row
        // (merged words, transposed chars, eaten leading spaces - permanent,
        // because the damage bookkeeping for the later write only re-damages
        // the rows IT touched, not the row that was stitched). getRowRuns()
        // reads the entire row under a single lock hold, so a concurrent
        // write is either fully before the fetch (its damage was drained
        // with this batch) or fully after (its damage re-damages and
        // rebuilds this row again). The row is never a mix of two states.
        val packedRuns = terminalNative.getRowRuns(row, runs)
        val fetchedRuns = packedRuns and TerminalNative.ROW_RUNS_COUNT_MASK
        val thisRowContinuation = (packedRuns and TerminalNative.ROW_RUNS_THIS_CONT_BIT) != 0
        val softWrapped = (packedRuns and TerminalNative.ROW_RUNS_NEXT_CONT_BIT) != 0
        // #749 test seam: fires after the atomic row fetch. A write
        // injected here lands entirely outside the fetch - the exact
        // interleaving that used to stitch the row when the fetch was
        // per-run. ScrollStitchRaceTest asserts the cached row is still a
        // single consistent native state.
        onCellRunFetchedForTesting?.invoke()

        var col = 0
        for (i in 0 until fetchedRuns) {
            val cellRun = runs[i]
            val runLength = cellRun.runLength

            // Convert CellRun colors to Compose Color
            val fgColor = Color(cellRun.fgRed, cellRun.fgGreen, cellRun.fgBlue)
            val bgColor = Color(cellRun.bgRed, cellRun.bgGreen, cellRun.bgBlue)

            // Reconstruct cells directly from libvterm's per-cell UTF-16 length and
            // display width captured under mLock, so pooled char array tails and
            // ICU/libvterm Unicode property differences can never shift cell boundaries.
            var charIndex = 0
            var cellsInRun = 0
            val cellCount = cellRun.cellCount

            if (cellCount > 0) {
                for (cellIdx in 0 until cellCount) {
                    val meta = cellRun.cellMeta[cellIdx].toInt() and 0xFF
                    val cellUtf16Len = meta and 0x3F
                    val width = (meta ushr 6).coerceIn(1, 2)
                    if (cellUtf16Len <= 0 || charIndex + cellUtf16Len > cellRun.chars.size) break

                    val char = cellRun.chars[charIndex]
                    val extraChars = if (cellUtf16Len == 1) {
                        TerminalLine.EMPTY_COMBINING_CHARS
                    } else {
                        val list = ArrayList<Char>(cellUtf16Len - 1)
                        for (k in 1 until cellUtf16Len) {
                            list.add(cellRun.chars[charIndex + k])
                        }
                        list
                    }
                    charIndex += cellUtf16Len

                    cells.add(
                        TerminalLine.Cell(
                            char = char,
                            combiningChars = extraChars,
                            fgColor = fgColor,
                            bgColor = bgColor,
                            bold = cellRun.bold,
                            italic = cellRun.italic,
                            underline = cellRun.underline,
                            blink = cellRun.blink,
                            reverse = cellRun.reverse,
                            strike = cellRun.strike,
                            width = width,
                            // #583: placeholder runs are isolated, so the run-level ids
                            // belong to this single cell.
                            imageId = cellRun.imageId.toLong(),
                            placementId = cellRun.placementId.toLong(),
                        ),
                    )
                    cellsInRun += width
                }
            } else {
                while (charIndex < cellRun.chars.size && cellsInRun < runLength) {
                    val char = cellRun.chars[charIndex]
                    if (char == 0.toChar()) break

                    var combiningChars: MutableList<Char>? = null
                    charIndex++

                    if (char.isHighSurrogate() && charIndex < cellRun.chars.size) {
                        val nextChar = cellRun.chars[charIndex]
                        if (nextChar.isLowSurrogate()) {
                            combiningChars = mutableListOf(nextChar)
                            charIndex++
                        }
                    }

                    while (charIndex < cellRun.chars.size && isCombiningCharacter(cellRun.chars[charIndex])) {
                        if (combiningChars == null) {
                            combiningChars = mutableListOf()
                        }
                        combiningChars.add(cellRun.chars[charIndex])
                        charIndex++
                    }

                    val extraChars = combiningChars ?: TerminalLine.EMPTY_COMBINING_CHARS
                    val width = if (extraChars.isNotEmpty() && extraChars[0].isLowSurrogate()) {
                        val codepoint = Character.toCodePoint(char, extraChars[0])
                        if (isFullwidthCodepoint(codepoint)) 2 else 1
                    } else {
                        if (isFullwidthCharacter(char)) 2 else 1
                    }

                    cells.add(
                        TerminalLine.Cell(
                            char = char,
                            combiningChars = extraChars,
                            fgColor = fgColor,
                            bgColor = bgColor,
                            bold = cellRun.bold,
                            italic = cellRun.italic,
                            underline = cellRun.underline,
                            blink = cellRun.blink,
                            reverse = cellRun.reverse,
                            strike = cellRun.strike,
                            width = width,
                            imageId = cellRun.imageId.toLong(),
                            placementId = cellRun.placementId.toLong(),
                        ),
                    )

                    cellsInRun++
                    if (width == 2) {
                        cellsInRun++
                    }
                }
            }

            col += cellsInRun
        }

        // A run shorter than the row means the native fetch stopped early
        // (defensive: it should always cover the full row). Fill the tail
        // with blanks so the cached line is always exactly `localCols` wide.
        while (col < localCols) {
            cells.add(
                TerminalLine.Cell(
                    char = ' ',
                    fgColor = currentDefaultFg,
                    bgColor = currentDefaultBg,
                ),
            )
            col++
        }

        // Update cached line, preserving existing semantic segments only when they
        // were not touched by terminal text damage. This prevents stale OSC 8
        // links from surviving line redraws while allowing display-only
        // invalidations, such as palette changes, to keep semantic metadata.
        // A resize or a palette change replaces the text damage queued before it,
        // so a kept link must still have its own text under it.
        // Must synchronize to ensure visibility of segments added by addSemanticSegment
        synchronized(damageLock) {
            if (resizeGeneration != expectedResizeGen || row !in currentLines.indices) {
                // A resize landed while this row rebuild was in flight. Discard
                // the pre-resize cells; resize() already replaced currentLines for
                // the new geometry and queued a fresh full-screen damage pass.
                return false
            }
            currentLines = currentLines.toMutableList().apply {
                val previousLine = this[row]
                val existingSegments = previousLine.semanticSegments
                val preservedSegments = if (damageRegion.preserveSegments || preserveMovedSegments) {
                    existingSegments.filter { segment ->
                        segment.endCol <= cells.size &&
                            (
                                (!preserveMovedSegments && segment.semanticType != SemanticType.HYPERLINK) ||
                                    segmentTextStillMatches(row, segment, cells)
                                )
                    }
                } else {
                    existingSegments.filter { segment ->
                        segment.endCol <= cells.size &&
                            !segment.overlaps(damageRegion.startCol, damageRegion.endCol)
                    }
                }
                replaceStoredSegmentTexts(row, preservedSegments)
                this[row] = TerminalLine(row, cells, softWrapped = softWrapped, semanticSegments = preservedSegments)
                if (row > 0 && row - 1 < size && (rebuiltRowsInBatch == null || row - 1 !in rebuiltRowsInBatch.indices || !rebuiltRowsInBatch[row - 1])) {
                    val prevRowLine = this[row - 1]
                    if (prevRowLine.softWrapped != thisRowContinuation) {
                        this[row - 1] = prevRowLine.copy(softWrapped = thisRowContinuation)
                    }
                }
            }
        }
        return true
    }

    /**
     * Build a complete snapshot of terminal state.
     */
    private fun buildSnapshot(): TerminalSnapshot {
        // Read all mutable state under damageLock to ensure cross-thread visibility
        // and internal geometry consistency (rows/cols matching lines/cells).
        val lines: List<TerminalLine>
        val scrollbackCopy: List<TerminalLine>
        val evictedCount: Long
        val snapCursorRow: Int
        val snapCursorCol: Int
        val snapCursorVisible: Boolean
        val snapCursorShape: CursorShape
        val snapCursorBlink: Boolean
        val snapTitle: String
        val snapRows: Int
        val snapCols: Int
        val snapAltScreen: Boolean
        val snapSeq: Long
        synchronized(damageLock) {
            if (scrollbackDirty) {
                scrollbackSnapshot = scrollback.toList()
                scrollbackDirty = false
            }
            lines = currentLines.toList() // Immutable copy (24 references)
            scrollbackCopy = scrollbackSnapshot // Reuse cached immutable copy
            evictedCount = scrollbackEvictedCount
            snapCursorRow = cursorRow
            snapCursorCol = cursorCol
            snapCursorVisible = cursorVisible
            snapCursorShape = cursorShape
            snapCursorBlink = cursorBlink
            snapTitle = terminalTitleText
            snapRows = rows
            snapCols = cols
            snapAltScreen = altScreenActive
            snapSeq = sequenceNumber++
        }

        val resolvedLines: List<TerminalLine>
        val resolvedScrollback: List<TerminalLine>
        synchronized(damageLock) {
            synchronized(imageStore) {
                val hasImages = imageStore.assets.isNotEmpty()
                if (hasImages) imageStore.preparePlaceholders(lines, scrollbackCopy)
                resolvedLines = if (!hasImages) {
                    lines
                } else {
                    lines.mapIndexed { row, line ->
                        val images = (imageStore.slices(row) + imageStore.placeholders(line.cells))
                            .sortedWith(compareBy<ImageSlice> { it.z }.thenBy { it.asset.id })
                        if (images.isEmpty()) line else line.copy(images = images)
                    }
                }
                resolvedScrollback = if (!hasImages) {
                    scrollbackCopy
                } else {
                    scrollbackCopy.mapIndexed { row, line ->
                        val images = imageStore.slices(row - scrollbackCopy.size, false) +
                            imageStore.placeholders(line.cells)
                        if (images.isEmpty()) line else line.copy(images = images)
                    }
                }
            }
        }
        return TerminalSnapshot(
            lines = resolvedLines,
            scrollback = resolvedScrollback,
            cursorRow = snapCursorRow,
            cursorCol = snapCursorCol,
            cursorVisible = snapCursorVisible,
            cursorShape = snapCursorShape,
            cursorBlink = snapCursorBlink,
            terminalTitle = snapTitle,
            rows = snapRows,
            cols = snapCols,
            altScreen = snapAltScreen,
            timestamp = System.currentTimeMillis(),
            sequenceNumber = snapSeq,
            scrollbackEvictedCount = evictedCount,
        )
    }

    private fun TerminalSnapshot.linesForUrlScan(
        scope: UrlScanScope,
        altScreenActive: Boolean,
    ): List<TerminalLine> {
        if (altScreenActive) return lines
        return when (scope) {
            UrlScanScope.CurrentView -> scrollback + lines
            UrlScanScope.ScreenAndScrollback -> scrollback + lines
        }
    }

    private fun extractUrls(lines: List<TerminalLine>): List<TerminalUrl> {
        if (lines.isEmpty()) return emptyList()
        val maxCols = lines.maxOfOrNull { it.cells.size } ?: 0
        val resolvedBlocks = UrlGridResolver.resolve(lines.size, maxCols) { lines[it] }
        val blocksByAnchorRow = resolvedBlocks.groupBy { it.anchorRow }

        val seenUrls = linkedSetOf<String>()
        val urls = mutableListOf<TerminalUrl>()

        lines.forEachIndexed { row, line ->
            val osc8Urls = line.getSegmentsOfType(SemanticType.HYPERLINK)
                .mapNotNull { segment ->
                    val url = segment.metadata
                    if (url.isNullOrEmpty() || segment.startCol < 0 || segment.endCol <= segment.startCol) {
                        null
                    } else {
                        segment.startCol to TerminalUrl(
                            url = url,
                            source = TerminalUrlSource.Osc8,
                        )
                    }
                }

            val autoDetectedUrls = blocksByAnchorRow[row].orEmpty()
                .mapNotNull { block ->
                    if (spansOverlapOsc8(lines, block.rowSpans)) {
                        null
                    } else {
                        block.anchorCol to TerminalUrl(
                            url = block.url,
                            source = TerminalUrlSource.AutoDetected,
                        )
                    }
                }

            val rowOrdered = (osc8Urls + autoDetectedUrls).sortedWith(
                compareBy<Pair<Int, TerminalUrl>> { it.first }
                    .thenBy { it.second.source.priority },
            )
            for ((_, terminalUrl) in rowOrdered) {
                if (seenUrls.add(terminalUrl.url)) {
                    urls.add(terminalUrl)
                }
            }
        }

        return urls
    }

    private val TerminalUrlSource.priority: Int
        get() = when (this) {
            TerminalUrlSource.Osc8 -> 0
            TerminalUrlSource.AutoDetected -> 1
        }

    private fun spansOverlapOsc8(lines: List<TerminalLine>, spans: Map<Int, IntRange>): Boolean = spans.any { (row, span) ->
        val endCol = span.last + 1
        lines.getOrNull(row)?.getSegmentsOfType(SemanticType.HYPERLINK)?.any {
            it.startCol < endCol && span.first < it.endCol
        } == true
    }

    // ================================================================================
    // Helper methods
    // ================================================================================

    /**
     * Trigger a full display redraw.
     * Used when global display properties change (colors, etc.).
     */
    private fun invalidateDisplay() {
        synchronized(damageLock) {
            pendingDamageRegions.clear()
            pendingDamageRegions.add(DamageRegion(0, rows, 0, cols, preserveSegments = true))
            requestProcessPendingUpdatesLocked()
        }
    }

    /**
     * Schedule snapshot work at display-frame cadence.
     *
     * libvterm can report many small damage/cursor callbacks while a single PTY read is
     * processed. Running updateLine/buildSnapshot for every callback burst can outpace
     * vsync and make Compose redraw the terminal multiple times for one displayed frame.
     *
     * MUST be called with damageLock held.
     */
    private fun requestProcessPendingUpdatesLocked() {
        if (synchronizedUpdateActive || altResizeCoalescingActive || scrollBurstCoalescingActive) return
        if (damagePosted) return
        damagePosted = true
        if (looper == Looper.getMainLooper()) {
            handler.post {
                Choreographer.getInstance().postFrameCallback {
                    processScheduledPendingUpdates()
                }
            }
        } else {
            handler.post {
                processScheduledPendingUpdates()
            }
        }
    }

    /**
     * Add a damage region, coalescing with existing regions where possible.
     *
     * This prevents unbounded growth of damage regions during rapid updates
     * (like cacafire). Regions are coalesced if they overlap or touch on row boundaries.
     *
     * MUST be called with damageLock held.
     */
    private fun addDamageRegion(
        startRow: Int,
        endRow: Int,
        startCol: Int,
        endCol: Int,
        preserveSegments: Boolean = false,
    ) {
        // If list is getting large, coalesce more aggressively
        if (pendingDamageRegions.size > 100) {
            // Just mark entire screen as damaged to avoid O(n²) coalescing
            pendingDamageRegions.clear()
            pendingDamageRegions.add(DamageRegion(0, rows, 0, cols, preserveSegments = preserveSegments))
            return
        }

        // Try to merge with existing regions
        var merged = false
        for (i in pendingDamageRegions.indices) {
            val existing = pendingDamageRegions[i]

            // Check if regions overlap or touch on row boundaries
            val rowsOverlap = !(endRow < existing.startRow || startRow > existing.endRow)

            if (rowsOverlap && existing.preserveSegments == preserveSegments) {
                // Merge the regions
                val newStartRow = minOf(startRow, existing.startRow)
                val newEndRow = maxOf(endRow, existing.endRow)
                val newStartCol = minOf(startCol, existing.startCol)
                val newEndCol = maxOf(endCol, existing.endCol)

                pendingDamageRegions[i] = DamageRegion(
                    newStartRow,
                    newEndRow,
                    newStartCol,
                    newEndCol,
                    preserveSegments = preserveSegments,
                )
                merged = true
                break
            }
        }

        if (!merged) {
            pendingDamageRegions.add(DamageRegion(startRow, endRow, startCol, endCol, preserveSegments = preserveSegments))
        }
    }

    private fun isCombiningCharacter(char: Char): Boolean = UCharacter.hasBinaryProperty(char.code, UProperty.GRAPHEME_EXTEND)

    private fun isFullwidthCharacter(char: Char): Boolean = isFullwidthCodepoint(char.code)

    private fun isFullwidthCodepoint(codepoint: Int): Boolean {
        val custom = customWideCodepoints
        if (custom != null) {
            if (custom.binarySearch(codepoint) >= 0) return true
            if (FontWidthProfiler.isProfiledAmbiguous(codepoint)) return false
        }
        val eastAsianWidth = UCharacter.getIntPropertyValue(codepoint, UProperty.EAST_ASIAN_WIDTH)
        return eastAsianWidth == UCharacter.EastAsianWidth.FULLWIDTH ||
            eastAsianWidth == UCharacter.EastAsianWidth.WIDE ||
            (ambiwidthMode.fallbackWide && eastAsianWidth == UCharacter.EastAsianWidth.AMBIGUOUS)
    }

    private fun storeSegmentText(row: Int, segment: SemanticSegment, line: TerminalLine) {
        synchronized(damageLock) {
            if (!isValidCellRange(segment.startCol, segment.endCol, line.cells.size)) return@synchronized
            semanticSegmentTexts[SemanticSegmentKey(row, segment)] = cellText(line.cells, segment.startCol, segment.endCol)
        }
    }

    private fun segmentTextStillMatches(row: Int, segment: SemanticSegment, cells: List<TerminalLine.Cell>): Boolean {
        return synchronized(damageLock) {
            val expected = semanticSegmentTexts[SemanticSegmentKey(row, segment)] ?: return@synchronized true
            if (!isValidCellRange(segment.startCol, segment.endCol, cells.size)) return@synchronized false
            val actual = cellText(cells, segment.startCol, segment.endCol)
            actual == expected
        }
    }

    /** Whether a segment of row 0 still belongs to that row's text as it enters the scrollback. */
    private fun scrolledOutTextStillMatches(segment: SemanticSegment, cells: List<TerminalLine.Cell>): Boolean {
        if (segment.semanticType != SemanticType.HYPERLINK) return true
        val expected = pendingSemanticSegments.lastOrNull { it.row == 0 && it.toSemanticSegment() == segment }?.linkedText
            ?: semanticSegmentTexts[SemanticSegmentKey(0, segment)]
            ?: return true
        // The pushed row has no blank cells at its end.
        return cellText(cells, segment.startCol, segment.endCol).trimEnd() == expected.trimEnd()
    }

    private fun isValidCellRange(startCol: Int, endCol: Int, cellCount: Int): Boolean = startCol >= 0 && endCol >= startCol && endCol <= cellCount

    private fun cellText(cells: List<TerminalLine.Cell>, startCol: Int, endCol: Int): String = buildString {
        var col = 0
        for (cell in cells) {
            if (col >= endCol) break
            if (col >= startCol) {
                append(cell.char)
                cell.combiningChars.forEach { append(it) }
            }
            col += cell.width
        }
    }

    private fun replaceStoredSegmentTexts(row: Int, segments: List<SemanticSegment>) {
        synchronized(damageLock) {
            val keep = segments.mapTo(mutableSetOf()) { SemanticSegmentKey(row, it) }
            semanticSegmentTexts.keys.removeAll { it.row == row && it !in keep }
        }
    }

    private fun removeStoredSegmentTexts(row: Int) {
        synchronized(damageLock) {
            semanticSegmentTexts.keys.removeAll { it.row == row }
        }
    }

    private fun shiftStoredSegmentTexts(fromRow: Int, toRow: Int) {
        synchronized(damageLock) {
            removeStoredSegmentTexts(toRow)
            val moved = semanticSegmentTexts.entries
                .filter { it.key.row == fromRow }
                .map { (key, value) -> key.copy(row = toRow) to value }
            removeStoredSegmentTexts(fromRow)
            semanticSegmentTexts.putAll(moved)
        }
    }

    companion object {
        private const val SYNC_UPDATE_TIMEOUT_MS = 250L
        private const val ALT_RESIZE_LISTEN_WINDOW_MS = 2_500L
        private const val ALT_RESIZE_INITIAL_LATCH_MS = 180L
        private const val ALT_RESIZE_QUIET_MS = 90L
        private const val ALT_RESIZE_MAX_HOLD_MS = 1_200L
        private const val SCROLL_BURST_DETECTION_WINDOW_MS = 80L
        private const val SCROLL_BURST_QUIET_MS = 90L
        private const val SCROLL_BURST_MAX_HOLD_MS = 1_200L
        private const val SCROLL_BURST_HIGH_VELOCITY_QUIET_MS = 160L
        private const val SCROLL_BURST_HIGH_VELOCITY_MAX_HOLD_MS = 2_400L
        internal const val URL_PROBE_COLS = 1024
        internal const val URL_PROBE_MIN_ROWS = 64
        private const val URL_PROBE_POLL_MS = 15L
        private const val URL_PROBE_SETTLE_MS = 25L
        private const val URL_PROBE_TIMEOUT_MS = 450L
        private const val URL_PROBE_RESTORE_TIMEOUT_MS = 200L
        private const val DEFAULT_COLOR = -1
        private val EMPTY_INT_ARRAY = IntArray(0)
    }
}

/**
 * Represents a damaged region that needs updating.
 */
private data class DamageRegion(
    val startRow: Int,
    val endRow: Int,
    val startCol: Int,
    val endCol: Int,
    val preserveSegments: Boolean = false,
)

/**
 * Represents a semantic segment waiting to be applied to a line.
 * Segments are queued during OSC processing and applied during processPendingUpdates
 * when the actual text content is available.
 */
private data class PendingSemanticSegment(
    val row: Int,
    val startCol: Int,
    val endCol: Int,
    val semanticType: SemanticType,
    val metadata: String?,
    val promptId: Int,
    val linkedText: String? = null,
) {
    fun toSemanticSegment() = SemanticSegment(
        startCol = startCol,
        endCol = endCol,
        semanticType = semanticType,
        metadata = metadata,
        promptId = promptId,
    )
}

private data class SemanticSegmentKey(
    val row: Int,
    val startCol: Int,
    val endCol: Int,
    val semanticType: SemanticType,
    val metadata: String?,
    val promptId: Int,
) {
    constructor(row: Int, segment: SemanticSegment) : this(
        row = row,
        startCol = segment.startCol,
        endCol = segment.endCol,
        semanticType = segment.semanticType,
        metadata = segment.metadata,
        promptId = segment.promptId,
    )
}

/**
 * Represents the size of the terminal in characters.
 */
data class TerminalDimensions(
    val rows: Int,
    val columns: Int,
)
