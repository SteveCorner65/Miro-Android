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
        require(source.width.toLong() * source.height.toLong() <= MAX_PIXELS) {
            "This page is too large to translate safely on this device."
        }

        val output = source.copy(Bitmap.Config.ARGB_8888, true)
            ?: throw IllegalStateException("Could not create a writable page image.")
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
                    val text = translations[index].trim()
                    if (text.isEmpty()) return@forEach

                    val sourceBounds = Rect(blocks[index].bounds)
                    if (!sourceBounds.intersect(0, 0, source.width, source.height)) return@forEach

                    val patch = expand(sourceBounds, source.width, source.height)
                    if (patch.width() < MIN_PATCH_SIZE || patch.height() < MIN_PATCH_SIZE) return@forEach
                    if (processed.any { Rect.intersects(it, patch) }) return@forEach

                    val background = estimateFlatBackground(source, patch) ?: return@forEach
                    val content = RectF(patch).apply {
                        inset(patch.width() * CONTENT_INSET_X, patch.height() * CONTENT_INSET_Y)
                    }
                    val layout = createFittingLayout(text, content) ?: return@forEach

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
        }
    }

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
     * A high-variance ring is rejected: it usually means artwork or a bubble border is nearby.
     */
    private fun estimateFlatBackground(bitmap: Bitmap, patch: Rect): Int? {
        val ring = 3
        val left = patch.left - ring
        val top = patch.top - ring
        val right = patch.right + ring
        val bottom = patch.bottom + ring
        if (left < 0 || top < 0 || right >= bitmap.width || bottom >= bitmap.height) return null

        val samples = ArrayList<Int>()
        val stepX = max(1, patch.width() / 28)
        val stepY = max(1, patch.height() / 28)

        var x = left
        while (x <= right) {
            samples += bitmap.getPixel(x, top)
            samples += bitmap.getPixel(x, bottom)
            x += stepX
        }
        var y = top
        while (y <= bottom) {
            samples += bitmap.getPixel(left, y)
            samples += bitmap.getPixel(right, y)
            y += stepY
        }
        if (samples.size < 8) return null

        val meanRed = samples.map(Color::red).average()
        val meanGreen = samples.map(Color::green).average()
        val meanBlue = samples.map(Color::blue).average()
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

    private fun createFittingLayout(text: String, bounds: RectF): StaticLayout? {
        val width = bounds.width().toInt().coerceAtLeast(1)
        val maxSize = minOf(bounds.height() * MAX_FONT_HEIGHT, bounds.width() * MAX_FONT_WIDTH)
        val minSize = max(MIN_FONT_SIZE, maxSize * MIN_FONT_SCALE)
        var size = maxSize

        while (size >= minSize) {
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                textSize = size
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                color = if (Color.luminance(estimatedBackgroundForText) > LIGHT_BACKGROUND_THRESHOLD) {
                    Color.rgb(24, 24, 28)
                } else {
                    Color.WHITE
                }
            }
            val layout = StaticLayout.Builder
                .obtain(text, 0, text.length, paint, width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setTextDirection(TextDirectionHeuristics.RTL)
                .setIncludePad(false)
                .setBreakStrategy(Layout.BREAK_STRATEGY_HIGH_QUALITY)
                .setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
                .build()
            if (layout.height <= bounds.height().toInt() && layout.lineCount <= MAX_LINES) {
                return layout
            }
            size -= FONT_STEP
        }
        return null
    }

    // Set for each region immediately before layout creation; kept local to this renderer call.
    private var estimatedBackgroundForText: Int = Color.WHITE

    private const val MAX_PIXELS = 14_000_000L
    private const val MIN_PATCH_SIZE = 24
    private const val MIN_PADDING = 4
    private const val HORIZONTAL_PADDING = 0.10f
    private const val VERTICAL_PADDING = 0.18f
    private const val CONTENT_INSET_X = 0.06f
    private const val CONTENT_INSET_Y = 0.05f
    private const val CORNER_RADIUS_FACTOR = 0.12f
    private const val MAX_BACKGROUND_DEVIATION = 22.0
    private const val MAX_FONT_HEIGHT = 0.78f
    private const val MAX_FONT_WIDTH = 0.18f
    private const val MIN_FONT_SCALE = 0.48f
    private const val MIN_FONT_SIZE = 8f
    private const val FONT_STEP = 1f
    private const val MAX_LINES = 5
    private const val LIGHT_BACKGROUND_THRESHOLD = 0.48f
}
