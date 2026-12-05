package org.connectbot.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.ui.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.ceil

@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class OpenTypeShapingTest {

    private fun load0xProtoTypeface(): Typeface {
        val candidates = listOf(
            File("../test-app/src/main/assets/fonts/0xProtoNerdFontMono-Regular.ttf"),
            File("test-app/src/main/assets/fonts/0xProtoNerdFontMono-Regular.ttf"),
            File("termlib/test-app/src/main/assets/fonts/0xProtoNerdFontMono-Regular.ttf"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("0xProtoNerdFontMono-Regular.ttf not found in ${candidates.map { it.absolutePath }}")
        return Typeface.createFromFile(file)
    }

    private fun buildLine(
        text: String,
        fg: Color = Color.White,
        bg: Color = Color.Black,
        colorAt: (Int) -> Color = { fg },
    ): TerminalLine {
        val cells = ArrayList<TerminalLine.Cell>(text.length)
        var i = 0
        var col = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            val cellColor = colorAt(col)
            if (charCount == 1) {
                cells.add(TerminalLine.Cell(char = text[i], fgColor = cellColor, bgColor = bg))
            } else {
                cells.add(
                    TerminalLine.Cell(
                        char = text[i],
                        combiningChars = listOf(text[i + 1]),
                        fgColor = cellColor,
                        bgColor = bg,
                    ),
                )
            }
            i += charCount
            col += 1
        }
        return TerminalLine(row = 0, cells = cells)
    }

    private fun cellEdges(line: TerminalLine, charWidth: Float): FloatArray {
        val edges = FloatArray(line.cells.size + 1)
        for (i in line.cells.indices) {
            edges[i + 1] = edges[i] + charWidth * line.cells[i].width
        }
        return edges
    }

    private fun renderPixels(width: Int, height: Int, block: (Canvas) -> Unit): IntArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bmp)
            block(canvas)
            val out = IntArray(width * height)
            bmp.getPixels(out, 0, width, 0, 0, width, height)
            return out
        } finally {
            bmp.recycle()
        }
    }

    @Test
    fun `renders OpenType calt programming ligatures and contextual letter alternates (#853)`() {
        val typeface = load0xProtoTypeface()
        val paint = TextPaint().apply {
            this.typeface = typeface
            textSize = 36f
            configureTerminalTextPaint(this)
        }
        assertTrue("subpixel text positioning must be enabled (#853)", paint.isSubpixelText)

        val charWidth = paint.measureText("M")
        val metrics = paint.fontMetrics
        val charHeight = ceil(metrics.descent - metrics.ascent).toInt().coerceAtLeast(1)
        val baseline = ceil(-metrics.ascent)

        // Check both programming ligatures ("!=", "->") and contextual letter alternates ("ill", "mim").
        for (sample in listOf("a != b -> c", "ill mim")) {
            val line = buildLine(sample)
            val edges = cellEdges(line, charWidth)
            val bmpW = ceil(edges.last() + charWidth).toInt().coerceAtLeast(1)

            val terminalPixels = renderPixels(bmpW, charHeight) { canvas ->
                drawTerminalLineText(
                    canvas = canvas,
                    line = line,
                    row = 0,
                    cellLeft = edges,
                    detectedUrlRow = null,
                    charWidth = charWidth,
                    baselineY = baseline,
                    textPaint = paint,
                    selectionManager = null,
                    autoDetectUrls = false,
                    selectionForegroundColor = Color.Black,
                )
            }

            // Reference cell-by-cell isolated rendering (broken pre-#853 behavior):
            val isolatedPixels = renderPixels(bmpW, charHeight) { canvas ->
                paint.color = android.graphics.Color.WHITE
                paint.isFakeBoldText = false
                paint.textSkewX = 0f
                paint.isUnderlineText = false
                paint.isStrikeThruText = false
                for (c in line.cells.indices) {
                    val s = line.cells[c].renderableText() ?: continue
                    canvas.drawText(s, edges[c], baseline, paint)
                }
            }

            // Reference word-by-word HarfBuzz-shaped rendering anchored at each token's column edge:
            val expectedShapedPixels = renderPixels(bmpW, charHeight) { canvas ->
                paint.color = android.graphics.Color.WHITE
                paint.isFakeBoldText = false
                paint.textSkewX = 0f
                paint.isUnderlineText = false
                paint.isStrikeThruText = false
                var idx = 0
                while (idx < sample.length) {
                    if (sample[idx] == ' ') {
                        idx++
                        continue
                    }
                    val start = idx
                    while (idx < sample.length && sample[idx] != ' ') idx++
                    canvas.drawText(sample.substring(start, idx), edges[start], baseline, paint)
                }
            }

            assertFalse(
                "OpenType calt shaping for '$sample' must differ from isolated per-cell rendering",
                terminalPixels.contentEquals(isolatedPixels),
            )
            assertArrayEquals(
                "Terminal line rendering for '$sample' must match HarfBuzz token shaping at exact column origins",
                expectedShapedPixels,
                terminalPixels,
            )
        }
    }

    @Test
    fun `isolates Nerd Font PUA and box drawing glyphs while preserving ligatures and column grid (#853)`() {
        val typeface = load0xProtoTypeface()
        val paint = TextPaint().apply {
            this.typeface = typeface
            textSize = 32f
            configureTerminalTextPaint(this)
        }
        val charWidth = paint.measureText("M")
        val metrics = paint.fontMetrics
        val charHeight = ceil(metrics.descent - metrics.ascent).toInt().coerceAtLeast(1)
        val baseline = ceil(-metrics.ascent)

        // Row mixes box-drawing U+2502, BMP PUA U+E0B0, supplementary PUA U+F00BA, and "->Z":
        val suppIcon = String(Character.toChars(0xF00BA))
        val lineText = "│\uE0B0$suppIcon->Z"
        val line = buildLine(lineText)
        assertEquals(6, line.cells.size)
        val edges = cellEdges(line, charWidth)
        val bmpW = ceil(edges.last() + charWidth).toInt().coerceAtLeast(1)

        val actualPixels = renderPixels(bmpW, charHeight) { canvas ->
            drawTerminalLineText(
                canvas = canvas,
                line = line,
                row = 0,
                cellLeft = edges,
                detectedUrlRow = null,
                charWidth = charWidth,
                baselineY = baseline,
                textPaint = paint,
                selectionManager = null,
                autoDetectUrls = false,
                selectionForegroundColor = Color.Black,
            )
        }

        // Expected: cols 0, 1, 2 drawn standalone at edges[0..2], and cols 3..5 ("->Z") shaped at edges[3]!
        val expectedPixels = renderPixels(bmpW, charHeight) { canvas ->
            paint.color = android.graphics.Color.WHITE
            canvas.drawText("│", edges[0], baseline, paint)
            canvas.drawText("\uE0B0", edges[1], baseline, paint)
            canvas.drawText(suppIcon, edges[2], baseline, paint)
            canvas.drawText("->Z", edges[3], baseline, paint)
        }

        assertArrayEquals(expectedPixels, actualPixels)
    }

    @Test
    fun `falls back to per-cell column coordinates if a proportional typeface fails monospace advance guard (#853)`() {
        val paint = TextPaint().apply {
            typeface = Typeface.SANS_SERIF // proportional Roboto: "iiii" is much narrower than 4 * 'M'
            textSize = 32f
            configureTerminalTextPaint(this)
        }
        val charWidth = paint.measureText("M")
        val metrics = paint.fontMetrics
        val charHeight = ceil(metrics.descent - metrics.ascent).toInt().coerceAtLeast(1)
        val baseline = ceil(-metrics.ascent)

        val line = buildLine("iiiiX")
        val edges = cellEdges(line, charWidth)
        val bmpW = ceil(edges.last() + charWidth).toInt().coerceAtLeast(1)

        val actualPixels = renderPixels(bmpW, charHeight) { canvas ->
            drawTerminalLineText(
                canvas = canvas,
                line = line,
                row = 0,
                cellLeft = edges,
                detectedUrlRow = null,
                charWidth = charWidth,
                baselineY = baseline,
                textPaint = paint,
                selectionManager = null,
                autoDetectUrls = false,
                selectionForegroundColor = Color.Black,
            )
        }

        val expectedPerCellPixels = renderPixels(bmpW, charHeight) { canvas ->
            paint.color = android.graphics.Color.WHITE
            for (c in line.cells.indices) {
                canvas.drawText(line.cells[c].renderableText()!!, edges[c], baseline, paint)
            }
        }

        assertArrayEquals(
            "Proportional typeface must fall back to per-cell edges so trailing 'X' stays on column 4",
            expectedPerCellPixels,
            actualPixels,
        )
    }

    @Test
    fun `splits shaping runs cleanly across color boundaries while shaping each span (#853)`() {
        val typeface = load0xProtoTypeface()
        val paint = TextPaint().apply {
            this.typeface = typeface
            textSize = 32f
            configureTerminalTextPaint(this)
        }
        val charWidth = paint.measureText("M")
        val metrics = paint.fontMetrics
        val charHeight = ceil(metrics.descent - metrics.ascent).toInt().coerceAtLeast(1)
        val baseline = ceil(-metrics.ascent)

        // Cols 0..1 ("!=") in Red, Cols 2..3 ("->") in Green: each 2-cell color span shapes its own ligature.
        val line = buildLine("!=->") { col -> if (col < 2) Color.Red else Color.Green }
        val edges = cellEdges(line, charWidth)
        val bmpW = ceil(edges.last() + charWidth).toInt().coerceAtLeast(1)

        val actualPixels = renderPixels(bmpW, charHeight) { canvas ->
            drawTerminalLineText(
                canvas = canvas,
                line = line,
                row = 0,
                cellLeft = edges,
                detectedUrlRow = null,
                charWidth = charWidth,
                baselineY = baseline,
                textPaint = paint,
                selectionManager = null,
                autoDetectUrls = false,
                selectionForegroundColor = Color.Black,
            )
        }

        val expectedPixels = renderPixels(bmpW, charHeight) { canvas ->
            paint.color = android.graphics.Color.RED
            canvas.drawText("!=", edges[0], baseline, paint)
            paint.color = android.graphics.Color.GREEN
            canvas.drawText("->", edges[2], baseline, paint)
        }

        assertArrayEquals(expectedPixels, actualPixels)
    }
}
