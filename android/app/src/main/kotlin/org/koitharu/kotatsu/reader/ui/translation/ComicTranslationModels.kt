package org.koitharu.kotatsu.reader.ui.translation

/** Semantic classification of a detected comic text region. */
enum class TextKind(val wireName: String) {
	SPEECH("speech"),
	THOUGHT("thought"),
	NARRATION("narration"),
	CAPTION("caption"),
	SIGN("sign"),
	SFX("sfx"),
	UI("ui");

	val isBalloon: Boolean get() = this == SPEECH || this == THOUGHT
	val isBoxed: Boolean get() = this == NARRATION || this == CAPTION || this == UI
	val isOverlayArt: Boolean get() = this == SFX || this == SIGN

	companion object {
		fun fromWire(value: String?): TextKind = when (value?.trim()?.lowercase()) {
			"speech", "dialogue", "talk" -> SPEECH
			"thought", "thinking", "internal" -> THOUGHT
			"narration", "narrator", "box" -> NARRATION
			"caption", "subtitle", "note" -> CAPTION
			"sign", "label", "device", "screen" -> SIGN
			"sfx", "sound", "sound_effect", "onomatopoeia" -> SFX
			"ui", "system", "status", "window" -> UI
			else -> SPEECH
		}
	}
}

/** How the original source text was cleaned/removed behind a translated region. */
enum class InpaintMode(val wireName: String) {
	/** Interior flood-fill of an enclosed speech/thought balloon preserving curved borders. */
	BALLOON("balloon"),
	/** Clean fill/gradient reconstruction inside a rectangular narration/caption box. */
	RECT_BOX("rect_box"),
	/** Per-pixel glyph stroke masking + harmonic/Telea diffusion over artwork or SFX. */
	HARMONIC_GLYPHS("harmonic_glyphs"),
	/** Background too complex to erase safely; original art kept intact with outlined text. */
	TRANSLUCENT_BACKDROP("translucent_backdrop");

	companion object {
		fun fromWire(value: String?): InpaintMode = entries.firstOrNull {
			it.wireName.equals(value?.trim(), ignoreCase = true)
		} ?: BALLOON
	}
}

/**
 * Normalized horizontal safe spans per vertical slice of a detected speech balloon interior.
 * Lets the Arabic typesetter wrap text inside curved oval/irregular balloons instead of a rigid rectangle.
 */
class BalloonShape(
	val leftFractions: FloatArray,
	val rightFractions: FloatArray,
) {
	val rows: Int get() = leftFractions.size

	init {
		require(leftFractions.size == rightFractions.size && leftFractions.isNotEmpty())
	}

	/** Returns the safe [left, right] width fraction spanning [topFrac..bottomFrac] inclusive. */
	fun spanFor(topFrac: Float, bottomFrac: Float): Pair<Float, Float> {
		val r0 = (topFrac * (rows - 1)).toInt().coerceIn(0, rows - 1)
		val r1 = (bottomFrac * (rows - 1)).toInt().coerceIn(r0, rows - 1)
		var l = 0f
		var r = 1f
		for (i in r0..r1) {
			if (leftFractions[i] > l) l = leftFractions[i]
			if (rightFractions[i] < r) r = rightFractions[i]
		}
		if (r - l < 0.2f) {
			// Fallback to average row span if extreme tip was hit.
			val mid = ((r0 + r1) / 2).coerceIn(0, rows - 1)
			return leftFractions[mid] to rightFractions[mid]
		}
		return l to r
	}

	/** Average usable width fraction across the central body of the balloon. */
	fun centralWidthFraction(): Float {
		val start = rows / 5
		val end = (rows * 4) / 5
		if (end <= start) return (rightFractions[0] - leftFractions[0]).coerceIn(0.2f, 1f)
		var sum = 0f
		var count = 0
		for (i in start..end) {
			sum += (rightFractions[i] - leftFractions[i]).coerceAtLeast(0f)
			count++
		}
		return (if (count > 0) sum / count else 0.7f).coerceIn(0.25f, 1f)
	}
}

/** Pure JVM-friendly rectangle matching normalized or pixel coordinates. */
data class PixelBox(
	val left: Float,
	val top: Float,
	val right: Float,
	val bottom: Float,
) {
	val width: Float get() = (right - left).coerceAtLeast(0f)
	val height: Float get() = (bottom - top).coerceAtLeast(0f)
	val centerX: Float get() = (left + right) * 0.5f
	val centerY: Float get() = (top + bottom) * 0.5f
	val isEmpty: Boolean get() = right <= left || bottom <= top
}

/** One detected text block returned by AI Vision or OCR+Translation before/after layout. */
data class DetectedBlock(
	val box: PixelBox,
	val text: String,
	val original: String = "",
	val kind: TextKind = TextKind.SPEECH,
	val angle: Float = 0f,
	/** Optional speaker name or short descriptor identified from visual/dialogue context. */
	val speaker: String = "",
	/** "male", "female", or "unknown" (never guess when evidence is missing). */
	val speakerGender: String = "unknown",
	/** "male", "female", or "unknown" for the addressee (drives Arabic أنت/أنتِ agreement). */
	val listenerGender: String = "unknown",
	/** Optional emotional tone cue (e.g., "angry", "sarcastic", "polite", "whisper"). */
	val tone: String = "",
)

/** Result of validation for one translated block. */
data class ValidationIssue(
	val index: Int,
	val code: IssueCode,
	val detail: String,
) {
	enum class IssueCode {
		EMPTY,
		PLACEHOLDER_LEAK,
		UNTRANSLATED_SOURCE,
		MIXED_SCRIPT,
		DUPLICATE_SUSPECT,
	}
}

/** Outcome of cleaning one cropped text region on an ARGB IntArray pixel buffer. */
class CleanedPatch(
	/** ARGB premultiplied-safe pixels; alpha=0 keeps original image pixels completely untouched. */
	val pixels: IntArray,
	val width: Int,
	val height: Int,
	val mode: InpaintMode,
	val backgroundColor: Int,
	val inkColor: Int,
	val outlineColor: Int,
	val shape: BalloonShape?,
	val maskedFraction: Float,
	val backgroundVariance: Float,
)
