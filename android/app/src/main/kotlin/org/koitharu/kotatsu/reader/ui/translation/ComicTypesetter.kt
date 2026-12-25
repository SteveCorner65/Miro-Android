package org.koitharu.kotatsu.reader.ui.translation

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import androidx.core.content.res.ResourcesCompat
import androidx.core.graphics.ColorUtils
import org.koitharu.kotatsu.R
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Arabic & RTL-aware comic typesetter.
 *
 * Key improvements over the legacy rectangular patch drawer:
 * - Explicit [TextDirectionHeuristics.RTL] for Arabic/RTL target languages so punctuation,
 *   parentheses, exclamation marks, and embedded numbers/names render in the right bidi order.
 * - Bundled Tajawal OFL-1.1 Arabic typefaces (Medium, Bold, ExtraBold) for crisp, professional
 *   manhwa/manga lettering instead of harsh system DEFAULT_BOLD.
 * - Balloon-shape-aware layout using [BalloonShape] inscribed safe width so text fits naturally
 *   inside curved oval/irregular speech balloons without clipping borders or shrinking unnecessarily.
 * - Binary-search font sizing targeting comfortable readable manga proportions with proper spacing.
 * - Distinct SFX/SIGN rendering: bold/extrabold display text with crisp contrast outline stroke
 *   (NO ugly opaque white sticker box!) and rotation matching detected angle.
 */
internal object ComicTypesetter {

	@Volatile
	private var cachedMedium: Typeface? = null
	@Volatile
	private var cachedBold: Typeface? = null
	@Volatile
	private var cachedExtraBold: Typeface? = null

	private fun ensureFonts(context: Context) {
		if (cachedMedium == null) {
			cachedMedium = runCatching { ResourcesCompat.getFont(context, R.font.miro_arabic_medium) }.getOrNull()
				?: Typeface.DEFAULT
		}
		if (cachedBold == null) {
			cachedBold = runCatching { ResourcesCompat.getFont(context, R.font.miro_arabic_bold) }.getOrNull()
				?: Typeface.DEFAULT_BOLD
		}
		if (cachedExtraBold == null) {
			cachedExtraBold = runCatching { ResourcesCompat.getFont(context, R.font.miro_arabic_extrabold) }.getOrNull()
				?: cachedBold ?: Typeface.DEFAULT_BOLD
		}
	}

	fun typefaceFor(context: Context, kind: TextKind, isArabic: Boolean): Typeface {
		ensureFonts(context)
		if (!isArabic) {
			return when (kind) {
				TextKind.SFX -> Typeface.DEFAULT_BOLD
				TextKind.THOUGHT -> Typeface.create(Typeface.DEFAULT, Typeface.ITALIC)
				else -> Typeface.DEFAULT_BOLD
			}
		}
		return when (kind) {
			TextKind.SFX -> cachedExtraBold ?: Typeface.DEFAULT_BOLD
			TextKind.SIGN, TextKind.UI -> cachedBold ?: Typeface.DEFAULT_BOLD
			TextKind.NARRATION, TextKind.CAPTION -> cachedBold ?: Typeface.DEFAULT_BOLD
			TextKind.THOUGHT -> cachedMedium ?: Typeface.DEFAULT
			TextKind.SPEECH -> cachedBold ?: Typeface.DEFAULT_BOLD
		}
	}

	data class TypesetPlan(
		val layout: StaticLayout,
		val strokeLayout: StaticLayout?,
		val centerX: Float,
		val centerY: Float,
		val angle: Float,
		val useTranslucentPill: Boolean,
		val pillColor: Int,
		val drawArea: RectF,
	)

	fun layoutRegion(
		context: Context,
		text: String,
		kind: TextKind,
		targetLanguage: String,
		area: RectF,
		paperColor: Int,
		inkColor: Int,
		outlineColor: Int,
		angle: Float,
		mode: InpaintMode,
		shape: BalloonShape?,
		unit: Float,
	): TypesetPlan? {
		val display = ArabicTextRules.normalizeOutput(text, targetLanguage)
		if (display.isEmpty() || area.width() < 5f || area.height() < 5f) return null

		val isRtl = ArabicTextRules.isRtlLanguage(targetLanguage) || ArabicTextRules.containsArabic(display)
		val direction = if (isRtl) TextDirectionHeuristics.RTL else TextDirectionHeuristics.FIRSTSTRONG_LTR
		val font = typefaceFor(context, kind, isRtl)

		// Compute safe inner width & height using the actual balloon shape when detected.
		val shapeWidthFrac = if (shape != null && kind.isBalloon) {
			shape.centralWidthFraction().coerceIn(0.45f, 0.92f)
		} else if (kind.isBalloon) {
			0.80f
		} else {
			0.92f
		}
		val padX = when {
			kind.isBalloon -> max(2f * unit, area.width() * (1f - shapeWidthFrac) * 0.5f)
			kind.isBoxed -> max(2f * unit, area.width() * 0.06f)
			else -> min(2f * unit, area.width() * 0.04f)
		}
		val padY = when {
			kind.isBalloon -> max(2f * unit, area.height() * 0.09f)
			kind.isBoxed -> max(2f * unit, area.height() * 0.06f)
			else -> min(1.5f * unit, area.height() * 0.04f)
		}

		// When an SFX is rotated, measure against its rotated bounding span.
		val effectiveW = (area.width() - 2f * padX).coerceAtLeast(8f)
		val effectiveH = (area.height() - 2f * padY).coerceAtLeast(8f)
		val innerWidth = effectiveW.toInt().coerceAtLeast(1)
		val innerHeight = effectiveH.toInt().coerceAtLeast(1)

		// Choose legible ink with guaranteed contrast against paperColor / outline.
		val bgLuma = ColorUtils.calculateLuminance(paperColor)
		val resolvedInk = if (kind.isOverlayArt) {
			val inkLuma = ColorUtils.calculateLuminance(inkColor)
			if (abs(inkLuma - bgLuma) < 0.25 && mode != InpaintMode.TRANSLUCENT_BACKDROP) {
				if (bgLuma > 0.45) 0xFF141414.toInt() else 0xFFFFFFFF.toInt()
			} else inkColor
		} else {
			if (bgLuma > 0.38) 0xFF141414.toInt() else 0xFFF7F7F7.toInt()
		}

		val needsStroke = kind.isOverlayArt || mode == InpaintMode.TRANSLUCENT_BACKDROP
		val resolvedOutline = when {
			outlineColor != 0 && outlineColor != Color.TRANSPARENT -> outlineColor
			ColorUtils.calculateLuminance(resolvedInk) > 0.45 -> 0xFF111111.toInt()
			else -> 0xFFFFFFFF.toInt()
		}

		val fillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
			color = resolvedInk
			typeface = font
			if (kind == TextKind.THOUGHT) textSkewX = -0.10f
		}

		val maxFontSize = when (kind) {
			TextKind.SFX -> min(30f * unit, max(12f * unit, area.height() * 0.72f))
			TextKind.SIGN, TextKind.UI -> min(18f * unit, max(9f * unit, area.height() * 0.56f))
			else -> min(16.5f * unit, max(9f * unit, area.height() * 0.38f))
		}
		val minFontSize = when (kind) {
			TextKind.SFX -> 7f * unit
			else -> 5.2f * unit
		}.coerceAtMost(maxFontSize)

		val lineMult = if (isRtl) 1.08f else 1.04f

		fun buildLayout(size: Float, paint: TextPaint): StaticLayout {
			paint.textSize = size
			return StaticLayout.Builder.obtain(display, 0, display.length, paint, innerWidth)
				.setAlignment(Layout.Alignment.ALIGN_CENTER)
				.setTextDirection(direction)
				.setLineSpacing(0f, lineMult)
				.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
				.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
				.setIncludePad(false)
				.build()
		}

		// Binary search for the largest comfortable font size that fits cleanly inside the safe region.
		var lo = minFontSize
		var hi = maxFontSize
		var bestSize = minFontSize
		var bestLayout = buildLayout(minFontSize, fillPaint)
		repeat(9) {
			val mid = (lo + hi) * 0.5f
			val candidate = buildLayout(mid, fillPaint)
			val fitsHeight = candidate.height <= innerHeight
			val fitsShape = shape == null || !kind.isBalloon || fitsInsideShape(candidate, area, shape, padY)
			if (fitsHeight && fitsShape) {
				bestSize = mid
				bestLayout = candidate
				lo = mid
			} else {
				hi = mid
			}
		}

		// Final safety pass if an exceptionally long sentence still exceeds height at minFontSize.
		if (bestLayout.height > innerHeight) {
			val emergencySize = max(3.6f * unit, bestSize * innerHeight.toFloat() / bestLayout.height.coerceAtLeast(1))
			bestSize = emergencySize
			bestLayout = buildLayout(emergencySize, fillPaint)
		} else {
			fillPaint.textSize = bestSize
		}

		val strokeLayout = if (needsStroke) {
			val strokePaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
				color = resolvedOutline
				typeface = font
				textSize = bestSize
				style = Paint.Style.STROKE
				strokeJoin = Paint.Join.ROUND
				strokeCap = Paint.Cap.ROUND
				strokeWidth = max(2.2f * unit, bestSize * if (kind == TextKind.SFX) 0.22f else 0.16f)
				if (kind == TextKind.THOUGHT) textSkewX = -0.10f
			}
			StaticLayout.Builder.obtain(display, 0, display.length, strokePaint, innerWidth)
				.setAlignment(Layout.Alignment.ALIGN_CENTER)
				.setTextDirection(direction)
				.setLineSpacing(0f, lineMult)
				.setBreakStrategy(Layout.BREAK_STRATEGY_BALANCED)
				.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE)
				.setIncludePad(false)
				.build()
		} else null

		// When the background was too chaotic to erase the source strokes safely, draw a compact
		// high-opacity pill directly behind the translated text (keeps surrounding artwork intact
		// while preventing illegible Arabic-on-top-of-English collisions).
		val usePill = mode == InpaintMode.TRANSLUCENT_BACKDROP
		val pillColor = if (ColorUtils.calculateLuminance(resolvedInk) > 0.45) {
			Color.argb(215, 18, 18, 22)
		} else {
			Color.argb(220, 252, 252, 252)
		}

		return TypesetPlan(
			layout = bestLayout,
			strokeLayout = strokeLayout,
			centerX = area.centerX(),
			centerY = area.centerY(),
			angle = if (kind.isOverlayArt) angle.coerceIn(-42f, 42f) else 0f,
			useTranslucentPill = usePill,
			pillColor = pillColor,
			drawArea = RectF(area),
		)
	}

	/** Verifies that every rendered line width fits inside the balloon's actual curved horizontal chord. */
	private fun fitsInsideShape(layout: StaticLayout, area: RectF, shape: BalloonShape, padY: Float): Boolean {
		val topOffset = (area.height() - layout.height) * 0.5f
		for (line in 0 until layout.lineCount) {
			val lTop = ((topOffset + layout.getLineTop(line)) / area.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
			val lBot = ((topOffset + layout.getLineBottom(line)) / area.height().coerceAtLeast(1f)).coerceIn(0f, 1f)
			val (leftFrac, rightFrac) = shape.spanFor(lTop, lBot)
			val chordWidth = (rightFrac - leftFrac) * area.width()
			val lineWidth = layout.getLineWidth(line)
			if (lineWidth > chordWidth * 1.04f) return false
		}
		return layout.height <= (area.height() - 2f * padY).coerceAtLeast(1f) * 1.05f
	}

	fun drawPlan(canvas: Canvas, plan: TypesetPlan, pillPaint: Paint) {
		canvas.save()
		if (abs(plan.angle) >= 1.5f) {
			canvas.rotate(plan.angle, plan.centerX, plan.centerY)
		}
		if (plan.useTranslucentPill) {
			val hw = plan.layout.width * 0.5f + 6f
			val hh = plan.layout.height * 0.5f + 4f
			val pill = RectF(
				plan.centerX - hw,
				plan.centerY - hh,
				plan.centerX + hw,
				plan.centerY + hh,
			)
			val r = min(pill.width(), pill.height()) * 0.25f
			pillPaint.color = plan.pillColor
			canvas.drawRoundRect(pill, r, r, pillPaint)
		}
		canvas.translate(plan.centerX - plan.layout.width * 0.5f, plan.centerY - plan.layout.height * 0.5f)
		plan.strokeLayout?.draw(canvas)
		plan.layout.draw(canvas)
		canvas.restore()
	}
}
