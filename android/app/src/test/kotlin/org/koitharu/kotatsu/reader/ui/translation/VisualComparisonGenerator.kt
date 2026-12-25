package org.koitharu.kotatsu.reader.ui.translation

import org.junit.Test
import java.awt.AlphaComposite
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Font
import java.awt.GradientPaint
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Generates side-by-side visual comparison PNGs:
 *   [1] Original comic panel
 *   [2] Legacy solid white/colored rounded-rectangle bug
 *   [3] New Miro ComicInpainter (exact balloon flood-fill + harmonic glyph inpainting)
 *
 * Output is written only when system property `miro.visualOut` is set (keeps normal unit tests clean).
 */
class VisualComparisonGenerator {

	private data class TestRegion(val box: PixelBox, val kind: TextKind, val label: String)

	@Test
	fun generateComparisonGalleryIfRequested() {
		val outDirPath = System.getProperty("miro.visualOut") ?: System.getenv("MIRO_VISUAL_OUT") ?: return
		val outDir = File(outDirPath).apply { mkdirs() }

		// Build a representative synthetic comic page containing all major real-world cases:
		// 1. White oval speech balloon over colored sky/art
		// 2. Dark oval speech balloon over light wall
		// 3. Soft gradient speech balloon
		// 4. Rectangular cream narration box
		// 5. Black stylized SFX ("BOOM!") over sunset gradient + speedlines
		// 6. White-outlined red SFX ("SLASH!") over dark forest art
		// 7. Short exclamation balloon
		// 8. Complex high-frequency checkerboard/chaotic art (tests graceful fallback)
		val pageW = 900
		val pageH = 1120
		val original = BufferedImage(pageW, pageH, BufferedImage.TYPE_INT_ARGB)
		val g = original.createGraphics()
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)

		// Panel 1: Blue sky + speedlines + white oval balloon + short balloon
		g.paint = GradientPaint(0f, 0f, Color(55, 110, 190), 0f, 320f, Color(145, 195, 240))
		g.fillRect(20, 20, 860, 280)
		g.color = Color(255, 255, 255, 65)
		g.stroke = BasicStroke(2f)
		for (i in 0..18) {
			g.drawLine(20 + i * 50, 20, 60 + i * 42, 300)
		}
		g.color = Color.BLACK
		g.stroke = BasicStroke(4f)
		g.drawRect(20, 20, 860, 280)

		// White oval balloon (long dialogue)
		drawBalloon(g, 60, 48, 430, 210, Color.WHITE, Color.BLACK, listOf("Wait a second!", "Are you sure we can", "survive that dungeon?"), Color.BLACK, 24)
		// Short white oval balloon
		drawBalloon(g, 560, 75, 250, 150, Color.WHITE, Color.BLACK, listOf("NO!"), Color.BLACK, 34)

		// Panel 2: Dark dramatic panel + dark speech balloon + red/white-outlined SFX
		g.paint = GradientPaint(0f, 320f, Color(22, 26, 44), 860f, 640f, Color(65, 35, 78))
		g.fillRect(20, 320, 860, 320)
		g.color = Color(200, 190, 180, 90)
		g.fillRect(40, 340, 400, 280) // light wall behind dark balloon
		g.color = Color.BLACK
		g.stroke = BasicStroke(4f)
		g.drawRect(20, 320, 860, 320)

		drawBalloon(g, 70, 365, 340, 205, Color(22, 22, 28), Color.WHITE, listOf("I never asked", "for your mercy..."), Color.WHITE, 26)

		// White-outlined red SFX ("SLASH!") over dark art
		g.font = Font("SansSerif", Font.BOLD, 56)
		drawOutlinedText(g, "SLASH!", 500, 505, Color(225, 45, 45), Color.WHITE, 5f)

		// Panel 3: Warm sunset gradient + speedlines + black SFX ("BOOM!") + narration box
		g.paint = GradientPaint(20f, 660f, Color(245, 165, 75), 880f, 920f, Color(190, 65, 95))
		g.fillRect(20, 660, 860, 260)
		g.color = Color(255, 240, 200, 90)
		g.stroke = BasicStroke(3f)
		for (i in 0..14) {
			g.drawLine(20, 680 + i * 16, 880, 660 + i * 18)
		}
		g.color = Color.BLACK
		g.stroke = BasicStroke(4f)
		g.drawRect(20, 660, 860, 260)

		// Cream narration box
		g.color = Color(250, 245, 228)
		g.fillRect(50, 690, 390, 120)
		g.color = Color.BLACK
		g.stroke = BasicStroke(3f)
		g.drawRect(50, 690, 390, 120)
		g.font = Font("SansSerif", Font.BOLD, 22)
		g.drawString("THREE YEARS AFTER", 105, 742)
		g.drawString("THE FIRST GATE OPENED.", 82, 778)

		// Black SFX over sunset gradient
		g.font = Font("SansSerif", Font.BOLD, 66)
		g.color = Color.BLACK
		g.drawString("BOOM!", 510, 825)

		// Panel 4: Soft gradient balloon + complex chaotic texture test
		g.color = Color(110, 145, 115)
		g.fillRect(20, 940, 860, 160)
		g.color = Color.BLACK
		g.stroke = BasicStroke(4f)
		g.drawRect(20, 940, 860, 160)

		// Gradient balloon
		g.paint = GradientPaint(60f, 955f, Color(255, 232, 240), 420f, 1085f, Color(255, 200, 215))
		g.fillOval(60, 955, 380, 130)
		g.color = Color(120, 40, 60)
		g.stroke = BasicStroke(4f)
		g.drawOval(60, 955, 380, 130)
		g.font = Font("SansSerif", Font.BOLD, 24)
		g.color = Color(70, 20, 35)
		g.drawString("Thank you so much...", 115, 1028)

		// Chaotic high-frequency pattern (should gracefully avoid wiping art)
		for (y in 950 until 1090 step 8) {
			for (x in 520 until 850 step 8) {
				val bright = ((x / 8 + y / 8) % 2 == 0)
				g.color = if (bright) Color(210, 180, 110) else Color(40, 60, 85)
				g.fillRect(x, y, 8, 8)
			}
		}
		g.font = Font("SansSerif", Font.BOLD, 30)
		drawOutlinedText(g, "WHOOSH!", 575, 1030, Color.WHITE, Color.BLACK, 4f)
		g.dispose()

		val regions = listOf(
			TestRegion(PixelBox(95f, 74f, 455f, 232f), TextKind.SPEECH, "white_oval_long"),
			TestRegion(PixelBox(595f, 100f, 775f, 200f), TextKind.SPEECH, "white_oval_short"),
			TestRegion(PixelBox(105f, 392f, 375f, 542f), TextKind.SPEECH, "dark_balloon"),
			TestRegion(PixelBox(488f, 448f, 740f, 520f), TextKind.SFX, "sfx_outlined_dark_bg"),
			TestRegion(PixelBox(54f, 694f, 436f, 806f), TextKind.NARRATION, "narration_box"),
			TestRegion(PixelBox(498f, 762f, 765f, 842f), TextKind.SFX, "sfx_over_gradient"),
			TestRegion(PixelBox(98f, 976f, 404f, 1064f), TextKind.SPEECH, "gradient_balloon"),
			TestRegion(PixelBox(562f, 992f, 748f, 1044f), TextKind.SFX, "sfx_complex_bg"),
		)

		// Render Legacy solid rounded-rectangle patch version.
		val legacy = copyImage(original)
		val lg = legacy.createGraphics()
		lg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
		for (r in regions) {
			val x = r.box.left.toInt(); val y = r.box.top.toInt()
			val bw = r.box.width.toInt(); val bh = r.box.height.toInt()
			// Legacy dominant-border flat sticker bug:
			val sampled = original.getRGB(x + 4, y + 4)
			lg.color = Color(sampled, false)
			val rad = minOf(bw, bh) * 0.28f
			lg.fillRoundRect(x, y, bw, bh, rad.toInt(), rad.toInt())
		}
		lg.dispose()

		// Render NEW Miro ComicInpainter version.
		val cleaned = copyImage(original)
		val cg = cleaned.createGraphics()
		cg.composite = AlphaComposite.SrcOver
		val srcPixels = original.getRGB(0, 0, pageW, pageH, null, 0, pageW)
		val report = StringBuilder()

		val regionModes = ArrayList<InpaintMode>(regions.size)
		for (r in regions) {
			val t0 = System.nanoTime()
			val patch = ComicInpainter.cleanRegion(srcPixels, pageW, pageH, r.box, r.kind)
			regionModes += patch.mode
			val ms = (System.nanoTime() - t0) / 1_000_000.0
			report.append("${r.label}: mode=${patch.mode.wireName}, masked=${"%.1f".format(patch.maskedFraction * 100)}%, var=${"%.1f".format(patch.backgroundVariance)}, time=${"%.1f".format(ms)}ms, shape=${patch.shape != null}\n")

			val padX = when {
				r.kind.isBalloon -> maxOf(8, (r.box.width * 0.14f).toInt())
				r.kind.isBoxed -> maxOf(6, (r.box.width * 0.08f).toInt())
				else -> maxOf(4, (r.box.width * 0.06f).toInt())
			}
			val padY = when {
				r.kind.isBalloon -> maxOf(8, (r.box.height * 0.14f).toInt())
				r.kind.isBoxed -> maxOf(6, (r.box.height * 0.08f).toInt())
				else -> maxOf(4, (r.box.height * 0.06f).toInt())
			}
			val px0 = (r.box.left.toInt() - padX).coerceIn(0, pageW - 1)
			val py0 = (r.box.top.toInt() - padY).coerceIn(0, pageH - 1)
			val pImg = BufferedImage(patch.width, patch.height, BufferedImage.TYPE_INT_ARGB)
			pImg.setRGB(0, 0, patch.width, patch.height, patch.pixels, 0, patch.width)
			cg.drawImage(pImg, px0, py0, null)
		}

		// Render shaped Arabic RTL text using the bundled Tajawal fonts onto column 3!
		val arBoldFile = File("src/main/res/font/miro_arabic_bold.ttf")
		val arExtraFile = File("src/main/res/font/miro_arabic_extrabold.ttf")
		if (arBoldFile.isFile && arExtraFile.isFile) {
			cg.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
			cg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
			val baseBold = Font.createFont(Font.TRUETYPE_FONT, arBoldFile)
			val baseExtra = Font.createFont(Font.TRUETYPE_FONT, arExtraFile)
			val arSamples = listOf(
				Triple(regions[0], listOf("انتظر لحظة!", "هل أنت متأكد أننا", "سننجو من ذلك السجن؟"), Color(20, 20, 20)),
				Triple(regions[1], listOf("مستحيل!"), Color(20, 20, 20)),
				Triple(regions[2], listOf("لم أطلب", "رحمتك أبداً..."), Color(245, 245, 248)),
				Triple(regions[3], listOf("تقطيع!"), Color(225, 45, 45)),
				Triple(regions[4], listOf("بعد ثلاث سنوات", "من فتح البوابة الأولى."), Color(20, 20, 20)),
				Triple(regions[5], listOf("بوم!"), Color(18, 18, 22)),
				Triple(regions[6], listOf("شكراً جزيلاً لك..."), Color(70, 20, 35)),
				Triple(regions[7], listOf("ووش!"), Color.WHITE),
			)
			for ((idx, sample) in arSamples.withIndex()) {
				val (region, lines, color) = sample
				val mode = regionModes[idx]
				val isSfx = region.kind == TextKind.SFX
				val size = when {
					region.label == "sfx_over_gradient" -> 58f
					region.label == "sfx_outlined_dark_bg" -> 52f
					region.label == "sfx_complex_bg" -> 38f
					region.label == "white_oval_short" -> 34f
					else -> 24f
				}
				val font = (if (isSfx) baseExtra else baseBold).deriveFont(size)
				cg.font = font
				val fm = cg.fontMetrics
				val totalH = lines.size * fm.height
				if (mode == InpaintMode.TRANSLUCENT_BACKDROP) {
					val bw = (region.box.width * 0.92f).toInt()
					val bh = totalH + 16
					val bx = (region.box.centerX - bw / 2f).toInt()
					val by = (region.box.centerY - bh / 2f).toInt()
					cg.color = Color(18, 18, 22, 220)
					cg.fillRoundRect(bx, by, bw, bh, 22, 22)
				}
				var cy = region.box.centerY - totalH / 2f + fm.ascent
				for (rawLine in lines) {
					val line = ArabicTextRules.normalizeOutput(rawLine, "ar")
					val attrs = mapOf(
						java.awt.font.TextAttribute.FONT to font,
						java.awt.font.TextAttribute.RUN_DIRECTION to java.awt.font.TextAttribute.RUN_DIRECTION_RTL,
					)
					val attrStr = java.text.AttributedString(line, attrs)
					val layout = java.awt.font.TextLayout(attrStr.iterator, cg.fontRenderContext)
					val tx = region.box.centerX - layout.advance / 2f
					if (isSfx) {
						val outlineColor = if (region.label == "sfx_complex_bg") Color.BLACK else Color.WHITE
						val outlineShape = layout.getOutline(java.awt.geom.AffineTransform.getTranslateInstance(tx.toDouble(), cy.toDouble()))
						cg.color = outlineColor
						cg.stroke = BasicStroke(8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
						cg.draw(outlineShape)
						cg.color = color
						cg.fill(outlineShape)
					} else {
						cg.color = color
						layout.draw(cg, tx, cy)
					}
					cy += fm.height
				}
			}
		}
		cg.dispose()

		// Save individual + side-by-side comparison PNG!
		val gap = 24
		val sheetW = pageW * 3 + gap * 4
		val sheetH = pageH + 80
		val sheet = BufferedImage(sheetW, sheetH, BufferedImage.TYPE_INT_ARGB)
		val sg = sheet.createGraphics()
		sg.color = Color(24, 24, 28)
		sg.fillRect(0, 0, sheetW, sheetH)
		sg.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
		sg.font = Font("SansSerif", Font.BOLD, 28)
		sg.color = Color.WHITE
		sg.drawString("1. ORIGINAL PAGE", gap, 46)
		sg.drawString("2. LEGACY SOLID-RECTANGLE PATCHES (OLD)", gap * 2 + pageW, 46)
		sg.drawString("3. NEW MIRO INPAINTER + ARABIC TAJAWAL", gap * 3 + pageW * 2, 46)
		sg.drawImage(original, gap, 62, null)
		sg.drawImage(legacy, gap * 2 + pageW, 62, null)
		sg.drawImage(cleaned, gap * 3 + pageW * 2, 62, null)
		sg.dispose()

		ImageIO.write(sheet, "png", File(outDir, "inpaint_before_after.png"))
		File(outDir, "inpaint_report.txt").writeText(report.toString())
	}

	private fun copyImage(src: BufferedImage): BufferedImage {
		val dst = BufferedImage(src.width, src.height, BufferedImage.TYPE_INT_ARGB)
		val g = dst.createGraphics()
		g.drawImage(src, 0, 0, null)
		g.dispose()
		return dst
	}

	private fun drawBalloon(
		g: java.awt.Graphics2D, x: Int, y: Int, w: Int, h: Int,
		fill: Color, border: Color, lines: List<String>, textColor: Color, fontSize: Int,
	) {
		g.color = fill
		g.fillOval(x, y, w, h)
		g.color = border
		g.stroke = BasicStroke(5f)
		g.drawOval(x, y, w, h)
		g.color = textColor
		g.font = Font("SansSerif", Font.BOLD, fontSize)
		val fm = g.fontMetrics
		val totalH = lines.size * fm.height
		var cy = y + (h - totalH) / 2 + fm.ascent
		for (line in lines) {
			val tx = x + (w - fm.stringWidth(line)) / 2
			g.drawString(line, tx, cy)
			cy += fm.height
		}
	}

	private fun drawOutlinedText(
		g: java.awt.Graphics2D, text: String, x: Int, y: Int,
		fill: Color, outline: Color, strokeW: Float,
	) {
		val frc = g.fontRenderContext
		val shape = g.font.createGlyphVector(frc, text).getOutline(x.toFloat(), y.toFloat())
		g.color = outline
		g.stroke = BasicStroke(strokeW * 2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
		g.draw(shape)
		g.color = fill
		g.fill(shape)
	}
}
