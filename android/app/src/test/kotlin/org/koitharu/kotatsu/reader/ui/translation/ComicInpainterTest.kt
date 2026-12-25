package org.koitharu.kotatsu.reader.ui.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import kotlin.math.abs

class ComicInpainterTest {

	private fun toPixels(img: BufferedImage): IntArray =
		img.getRGB(0, 0, img.width, img.height, null, 0, img.width)

	private fun luma(argb: Int): Double {
		val r = (argb shr 16) and 0xFF
		val g = (argb shr 8) and 0xFF
		val b = argb and 0xFF
		return 0.299 * r + 0.587 * g + 0.114 * b
	}

	@Test
	fun whiteOvalBalloonPreservesCurvedBorderAndOuterArtwork() {
		val w = 320
		val h = 220
		val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val g = img.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		// Colored artwork background outside the balloon.
		g.color = Color(70, 120, 185)
		g.fillRect(0, 0, w, h)
		// White oval speech balloon with black border.
		g.color = Color.WHITE
		g.fillOval(40, 30, 240, 160)
		g.color = Color.BLACK
		g.stroke = BasicStroke(5f)
		g.drawOval(40, 30, 240, 160)
		// English text inside.
		g.font = Font("SansSerif", Font.BOLD, 24)
		g.drawString("HELLO THERE!", 78, 118)
		g.dispose()

		val pixels = toPixels(img)
		val box = PixelBox(68f, 52f, 252f, 168f)
		val patch = ComicInpainter.cleanRegion(pixels, w, h, box, TextKind.SPEECH)

		assertEquals("Should detect enclosed balloon", InpaintMode.BALLOON, patch.mode)
		val shape = requireNotNull(patch.shape) { "Should extract oval BalloonShape" }
		// Oval shape must be narrower near top/bottom than in the center!
		val topSpan = shape.spanFor(0.05f, 0.12f).let { it.second - it.first }
		val midSpan = shape.spanFor(0.45f, 0.55f).let { it.second - it.first }
		assertTrue("Expected oval narrower at top ($topSpan) than middle ($midSpan)", topSpan < midSpan)

		// Verify NO opaque pixels leaked outside onto the blue artwork corners!
		assertEquals("Top-left artwork corner must stay alpha=0", 0, patch.pixels[0] ushr 24)
		assertEquals("Top-right artwork corner must stay alpha=0", 0, patch.pixels[patch.width - 1] ushr 24)

		// Verify the cleaned balloon interior has spotless white pixels covering text.
		var interiorCleaned = 0
		for (y in 0 until patch.height) {
			for (x in 0 until patch.width) {
				val px = patch.pixels[y * patch.width + x]
				if ((px ushr 24) > 200 && luma(px) > 235) interiorCleaned++
			}
		}
		assertTrue("Balloon interior should be cleaned to white (got $interiorCleaned)", interiorCleaned > 5000)
	}

	@Test
	fun darkSpeechBalloonCleansToDarkFillWithLightInk() {
		val w = 300
		val h = 180
		val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val g = img.createGraphics()
		g.color = Color(220, 210, 195)
		g.fillRect(0, 0, w, h)
		g.color = Color(24, 24, 30)
		g.fillOval(30, 20, 240, 140)
		g.color = Color(255, 255, 255)
		g.stroke = BasicStroke(4f)
		g.drawOval(30, 20, 240, 140)
		g.font = Font("SansSerif", Font.BOLD, 24)
		g.drawString("I KNOW...", 95, 98)
		g.dispose()

		val patch = ComicInpainter.cleanRegion(toPixels(img), w, h, PixelBox(58f, 40f, 242f, 140f), TextKind.SPEECH)
		assertEquals(InpaintMode.BALLOON, patch.mode)
		assertTrue("Background should be dark", luma(patch.backgroundColor) < 60)
		assertTrue("Ink should be light", luma(patch.inkColor) > 200)
	}

	@Test
	fun sfxOverGradientArtworkUsesHarmonicInpaintingNotSolidRectangle() {
		val w = 320
		val h = 160
		val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val g = img.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		g.paint = GradientPaint(0f, 0f, Color(40, 90, 180), w.toFloat(), h.toFloat(), Color(230, 120, 90))
		g.fillRect(0, 0, w, h)
		g.font = Font("SansSerif", Font.BOLD, 42)
		g.color = Color.BLACK
		g.drawString("BOOM!", 80, 96)
		g.dispose()

		val pixels = toPixels(img)
		val box = PixelBox(72f, 54f, 248f, 108f)
		val patch = ComicInpainter.cleanRegion(pixels, w, h, box, TextKind.SFX)

		assertEquals("SFX over art must use harmonic glyph inpainting", InpaintMode.HARMONIC_GLYPHS, patch.mode)
		assertTrue("Masked fraction should cover glyphs only, not full rectangle", patch.maskedFraction in 0.05f..0.75f)

		// Verify unmasked pixels in the crop stay alpha=0 (artwork untouched!).
		val transparentCount = patch.pixels.count { (it ushr 24) == 0 }
		assertTrue("Majority of artwork around glyphs should remain untouched", transparentCount > patch.pixels.size * 0.30)

		// Verify the black text stroke center was actually reconstructed closer to the gradient!
		var darkRemaining = 0
		for (y in 0 until patch.height) {
			for (x in 0 until patch.width) {
				val px = patch.pixels[y * patch.width + x]
				if ((px ushr 24) > 200 && luma(px) < 35) darkRemaining++
			}
		}
		assertTrue("Black SFX stroke pixels should be removed ($darkRemaining left)", darkRemaining < 25)
	}

	@Test
	fun narrationBoxRemovesGlyphsWithoutErasingBorder() {
		val w = 300
		val h = 140
		val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
		val g = img.createGraphics()
		g.color = Color(90, 90, 90)
		g.fillRect(0, 0, w, h)
		g.color = Color(248, 245, 232)
		g.fillRect(30, 25, 240, 90)
		g.color = Color.BLACK
		g.stroke = BasicStroke(3f)
		g.drawRect(30, 25, 240, 90)
		g.font = Font("SansSerif", Font.BOLD, 18)
		g.drawString("THREE YEARS LATER", 55, 76)
		g.dispose()

		val patch = ComicInpainter.cleanRegion(toPixels(img), w, h, PixelBox(34f, 29f, 266f, 111f), TextKind.NARRATION)
		assertEquals(InpaintMode.RECT_BOX, patch.mode)
		// Outer gray margin must stay alpha=0.
		assertEquals(0, patch.pixels[0] ushr 24)
		// Sample reconstructed center should be warm cream near (248, 245, 232).
		val br = (patch.backgroundColor shr 16) and 0xFF
		assertTrue("Expected cream narration bg, got R=$br", abs(br - 248) <= 15)
	}

	@Test
	fun harmonicInpaintingReconstructsSmoothGradientAccurately() {
		val w = 80
		val h = 60
		val src = IntArray(w * h)
		val mask = BooleanArray(w * h)
		for (y in 0 until h) {
			for (x in 0 until w) {
				val v = (x * 255 / (w - 1))
				src[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
				if (x in 30..50 && y in 20..40) {
					src[y * w + x] = 0xFF000000.toInt() // punched-out hole simulating black letter
					mask[y * w + x] = true
				}
			}
		}
		val filled = ComicInpainter.inpaintHarmonic(src, w, h, mask, null)
		// Center x=40 should smoothly interpolate close to ~128!
		val centerLuma = luma(filled[30 * w + 40])
		assertTrue("Expected smooth gradient midpoint ~128, got $centerLuma", abs(centerLuma - 128.0) < 18.0)
	}
}
