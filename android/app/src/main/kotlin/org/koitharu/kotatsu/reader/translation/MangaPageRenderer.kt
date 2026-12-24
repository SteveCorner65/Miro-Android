package org.koitharu.kotatsu.reader.translation

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Renders only when the pixels around an OCR region look like a flat bubble/caption background.
 * Complex artwork is deliberately left untouched rather than covered by a bad rectangle.
 */
internal object MangaPageRenderer {

    data class RenderedPage(
        val bitmap: Bitmap,
        val translatedBlocks: Int,
        val skippedBlocks: Int,
        val totalBlocks: Int,
    )

    fun render(
        source: Bitmap,
        blocks: List<LocalMangaTranslationEngine.RecognizedBlock>,
        translations: List<String>,
    ): RenderedPage {
        require(!source.isRecycled) { "The source page bitmap has been recycled." }
        require(blocks.size == translations.size) { "OCR and translation results are out of sync." }
        if (source.width.toLong() * source.height.toLong() > MangaTranslationLimits.MAX_PAGE_PIXELS) {
            throw PageTooLargeException()
        }

        val readableSource = if (source.config == Bitmap.Config.HARDWARE) {
            source.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Could not read hardware page bitmap.")
        } else {
            source
        }
        val output = readableSource.copy(Bitmap.Config.ARGB_8888, true)
            ?: run {
                if (readableSource !== source) readableSource.recycle()
                throw IllegalStateException("Could not create a writable page image.")
            }
        val canvas = Canvas(output)
        val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        val processed = ArrayList<Rect>()
        var translatedCount = 0

        try {
            blocks.indices
                .sortedBy { blocks[it].bounds.top }
                .forEach { index ->
                    val text = normalizeDisplayText(translations[index])
                    if (text.isEmpty()) return@forEach

                    val sourceBounds = Rect(blocks[index].bounds)
                    if (!sourceBounds.intersect(0, 0, readableSource.width, readableSource.height)) return@forEach

                    val patch = expand(sourceBounds, readableSource.width, readableSource.height)
                    if (patch.width() < MIN_PATCH_SIZE || patch.height() < MIN_PATCH_SIZE) return@forEach
                    if (processed.any { Rect.intersects(it, patch) }) return@forEach

                    val background = estimateFlatBackground(readableSource, patch) ?: return@forEach
                    val content = RectF(patch).apply {
                        inset(patch.width() * CONTENT_INSET_X, patch.height() * CONTENT_INSET_Y)
                    }
                    val layout = createFittingLayout(text, content, background) ?: return@forEach

                    backgroundPaint.color = background
                    val corner = minOf(patch.width(), patch.height()) * CORNER_RADIUS_FACTOR
                    canvas.drawRoundRect(RectF(patch), corner, corner, backgroundPaint)

                    canvas.save()
                    canvas.translate(
                        content.left,
                        content.top + (content.height() - layout.height) / 2f,
                    )
                    layout.draw(canvas)
                    canvas.restore()

                    processed += patch
                    translatedCount++
                }

            return RenderedPage(
                bitmap = output,
                translatedBlocks = translatedCount,
                skippedBlocks = blocks.size - translatedCount,
                totalBlocks = blocks.size,
            )
        } catch (error: Throwable) {
            output.recycle()
            throw error
        } finally {
            if (readableSource !== source && !readableSource.isRecycled) {
                readableSource.recycle()
            }
        }
    }

    /** Joins single line breaks from original English OCR wrapping while keeping paragraph breaks. */
    internal fun normalizeOcrText(raw: String): String =
        raw.trim()
            .replace("\r\n", "\n")
            .replace(Regex("[ \\t]*\\n{2,}[ \\t]*"), "\n\n")
            .replace(Regex("(?<!\\n)\\n(?!\\n)"), " ")
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()

    internal fun normalizeDisplayText(raw: String): String =
        raw.trim()
            .replace("\r\n", "\n")
            .replace(Regex("[ \\t]+"), " ")
            .trim()

    private fun expand(bounds: Rect, imageWidth: Int, imageHeight: Int): Rect {
        val padX = max(MIN_PADDING, (bounds.width() * HORIZONTAL_PADDING).toInt())
        val padY = max(MIN_PADDING, (bounds.height() * VERTICAL_PADDING).toInt())
        return Rect(
            (bounds.left - padX).coerceAtLeast(0),
            (bounds.top - padY).coerceAtLeast(0),
            (bounds.right + padX).coerceAtMost(imageWidth),
            (bounds.bottom + padY).coerceAtMost(imageHeight),
        )
    }

    /**
     * Estimates the background from a thin ring outside the replacement area.
     * In-bounds edges are sampled so captions close to the page border can still be translated,
     * while high-variance rings (artwork or bubble strokes) are rejected.
     */
    private fun estimateFlatBackground(bitmap: Bitmap, patch: Rect): Int? {
        val ring = 3
        val left = (patch.left - ring).coerceAtLeast(0)
        val top = (patch.top - ring).coerceAtLeast(0)
        val right = (patch.right + ring).coerceAtMost(bitmap.width - 1)
        val bottom = (patch.bottom + ring).coerceAtMost(bitmap.height - 1)
        if (right <= left || bottom <= top) return null

        val samples = ArrayList<Int>()
        val stepX = max(1, (right - left) / 28)
        val stepY = max(1, (bottom - top) / 28)

        if (patch.top - ring >= 0) {
            var x = left
            while (x <= right) {
                samples += bitmap.getPixel(x, top)
                x += stepX
            }
        }
        if (patch.bottom + ring < bitmap.height) {
            var x = left
            while (x <= right) {
                samples += bitmap.getPixel(x, bottom)
                x += stepX
            }
        }
        if (patch.left - ring >= 0) {
            var y = top
            while (y <= bottom) {
                samples += bitmap.getPixel(left, y)
                y += stepY
            }
        }
        if (patch.right + ring < bitmap.width) {
            var y = top
            while (y <= bottom) {
                samples += bitmap.getPixel(right, y)
                y += stepY
            }
        }
        if (samples.size < 8) return null

        val meanRed = samples.map { Color.red(it) }.average()
        val meanGreen = samples.map { Color.green(it) }.average()
        val meanBlue = samples.map { Color.blue(it) }.average()
        val variance = samples.map { color ->
            val dr = Color.red(color) - meanRed
            val dg = Color.green(color) - meanGreen
            val db = Color.blue(color) - meanBlue
            (dr * dr + dg * dg + db * db) / 3.0
        }.average()
        if (sqrt(variance) > MAX_BACKGROUND_DEVIATION) return null

        return Color.rgb(
            meanRed.toInt().coerceIn(0, 255),
            meanGreen.toInt().coerceIn(0, 255),
            meanBlue.toInt().coerceIn(0, 255),
        )
    }

    private fun createFittingLayout(text: String, bounds: RectF, background: Int): StaticLayout? {
        val width = bounds.width().toInt().coerceAtLeast(1)
        val maxHeight = bounds.height().toInt().coerceAtLeast(1)
        val maxSize = minOf(bounds.height() * MAX_FONT_HEIGHT, bounds.width() * MAX_FONT_WIDTH)
        val minSize = max(MIN_FONT_SIZE, maxSize * MIN_FONT_SCALE)
        var size = maxSize

        while (size >= minSize) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                textSize = size
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                color = if (Color.luminance(background) > LIGHT_BACKGROUND_THRESHOLD) {
                    Color.rgb(24, 24, 28)
                } else {
                    Color.WHITE
                }
            }
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
                .setIncludePad(false)
                .setLineSpacing(0f, LINE_SPACING_MULT)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
            if (layout.height <= maxHeight && layout.lineCount <= MAX_LINES) {
                return layout
            }
            size -= FONT_STEP
        }
        return null
    }

    private const val MIN_PATCH_SIZE = 24
    private const val MIN_PADDING = 4
    private const val HORIZONTAL_PADDING = 0.10f
    private const val VERTICAL_PADDING = 0.18f
    private const val CONTENT_INSET_X = 0.05f
    private const val CONTENT_INSET_Y = 0.04f
    private const val CORNER_RADIUS_FACTOR = 0.14f
    private const val MAX_BACKGROUND_DEVIATION = 28.0
    private const val MAX_FONT_HEIGHT = 0.78f
    private const val MAX_FONT_WIDTH = 0.22f
    private const val MIN_FONT_SCALE = 0.42f
    private const val MIN_FONT_SIZE = 8f
    private const val FONT_STEP = 1f
    private const val MAX_LINES = 8
    private const val LINE_SPACING_MULT = 1.05f
    private const val LIGHT_BACKGROUND_THRESHOLD = 0.48f
}

class PageTooLargeException : Exception("This page is too large to translate safely on this device.")
