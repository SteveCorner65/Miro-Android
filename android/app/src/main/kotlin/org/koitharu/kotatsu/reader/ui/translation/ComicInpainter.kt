package org.koitharu.kotatsu.reader.ui.translation

import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin, zero-dependency manga/manhwa text cleaner and background reconstruction engine.
 *
 * Replaces ugly solid rectangular stickers with:
 * 1. Edge-aware interior flood fill for enclosed speech/thought balloons (stops EXACTLY at curved
 *    borders and emits both an alpha-masked cleaned patch AND an inscribed [BalloonShape]).
 * 2. Precise glyph stroke + outline halo masking (never erases panel borders or surrounding art).
 * 3. Fast distance-ordered propagation + Laplace/harmonic diffusion inpainting over masked glyph
 *    pixels so gradients, textures, speedlines, and artwork continue seamlessly behind translated text.
 * 4. Honest fallback to [InpaintMode.TRANSLUCENT_BACKDROP] (keeping artwork intact) when a region
 *    is too complex to separate text from background safely.
 */
object ComicInpainter {

	private const val SHAPE_ROWS = 16
	private const val MAX_PATCH_WORK_DIM = 520

	fun cleanRegion(
		sourcePixels: IntArray,
		srcWidth: Int,
		srcHeight: Int,
		box: PixelBox,
		kind: TextKind,
	): CleanedPatch {
		val padX = when {
			kind.isBalloon -> max(8, (box.width * 0.14f).toInt())
			kind.isBoxed -> max(6, (box.width * 0.08f).toInt())
			else -> max(4, (box.width * 0.06f).toInt())
		}
		val padY = when {
			kind.isBalloon -> max(8, (box.height * 0.14f).toInt())
			kind.isBoxed -> max(6, (box.height * 0.08f).toInt())
			else -> max(4, (box.height * 0.06f).toInt())
		}

		val x0 = (box.left.toInt() - padX).coerceIn(0, srcWidth - 1)
		val y0 = (box.top.toInt() - padY).coerceIn(0, srcHeight - 1)
		val x1 = (box.right.toInt() + padX).coerceIn(x0 + 1, srcWidth)
		val y1 = (box.bottom.toInt() + padY).coerceIn(y0 + 1, srcHeight)
		val w = x1 - x0
		val h = y1 - y0

		val crop = IntArray(w * h)
		for (row in 0 until h) {
			System.arraycopy(sourcePixels, (y0 + row) * srcWidth + x0, crop, row * w, w)
		}

		// Local box coordinates inside crop.
		val bx0 = (box.left.toInt() - x0).coerceIn(0, w - 1)
		val by0 = (box.top.toInt() - y0).coerceIn(0, h - 1)
		val bx1 = (box.right.toInt() - x0).coerceIn(bx0 + 1, w)
		val by1 = (box.bottom.toInt() - y0).coerceIn(by0 + 1, h)

		return cleanCrop(crop, w, h, bx0, by0, bx1, by1, kind)
	}

	/** Exposed for direct unit testing and Android/JVM bitmap adapters. */
	fun cleanCrop(
		crop: IntArray,
		w: Int,
		h: Int,
		bx0: Int,
		by0: Int,
		bx1: Int,
		by1: Int,
		kind: TextKind,
	): CleanedPatch {
		if (w < 4 || h < 4) {
			val fallbackBg = 0xFFFFFFFF.toInt()
			return CleanedPatch(
				pixels = IntArray(w * h),
				width = w,
				height = h,
				mode = InpaintMode.TRANSLUCENT_BACKDROP,
				backgroundColor = fallbackBg,
				inkColor = 0xFF111111.toInt(),
				outlineColor = 0,
				shape = null,
				maskedFraction = 0f,
				backgroundVariance = 0f,
			)
		}

		val bgStats = estimateBackground(crop, w, h, bx0, by0, bx1, by1, kind)
		val inkStats = estimateInkAndOutline(crop, w, h, bx0, by0, bx1, by1, bgStats)

		// 1. Speech/thought balloons: try exact edge-aware interior flood fill first.
		if (kind.isBalloon) {
			val balloon = detectBalloonInterior(crop, w, h, bx0, by0, bx1, by1, bgStats)
			if (balloon != null) {
				val (interiorMask, shape) = balloon
				val output = IntArray(w * h) // alpha = 0 outside balloon!
				if (bgStats.isFlat) {
					// Clean interior fill strictly inside the curved balloon mask (never touching borders).
					// Leave a crisp 1px anti-aliased edge transition into the original balloon pixels.
					val bgColor = bgStats.medianArgb
					for (y in 0 until h) {
						val rowOff = y * w
						for (x in 0 until w) {
							val idx = rowOff + x
							if (interiorMask[idx]) {
								val distToBorder = minEdgeDist(interiorMask, w, h, x, y, 2)
								if (distToBorder >= 2) {
									output[idx] = bgColor or (0xFF shl 24)
								} else {
									// Blend softly near the curved balloon edge to preserve original anti-aliasing.
									output[idx] = blendArgb(crop[idx], bgColor, 0.72f)
								}
							}
						}
					}
					return CleanedPatch(
						pixels = output,
						width = w,
						height = h,
						mode = InpaintMode.BALLOON,
						backgroundColor = bgColor,
						inkColor = inkStats.inkArgb,
						outlineColor = 0,
						shape = shape,
						maskedFraction = maskFraction(interiorMask),
						backgroundVariance = bgStats.variance,
					)
				} else {
					// Gradient or lightly textured balloon: erode mask inward by 2px so dark balloon border
					// anti-aliasing is NEVER picked up and smudged into the gradient interior!
					val safeInterior = erodeMask(interiorMask, w, h, 2)
					val glyphMask = buildGlyphMask(crop, w, h, bx0, by0, bx1, by1, bgStats, safeInterior, dilateRadius = 2)
					val filled = inpaintHarmonic(crop, w, h, glyphMask, allowedBackground = safeInterior)
					for (i in output.indices) {
						if (glyphMask[i]) output[i] = filled[i] or (0xFF shl 24)
					}
					return CleanedPatch(
						pixels = output,
						width = w,
						height = h,
						mode = InpaintMode.BALLOON,
						backgroundColor = bgStats.medianArgb,
						inkColor = inkStats.inkArgb,
						outlineColor = 0,
						shape = shape,
						maskedFraction = maskFraction(glyphMask),
						backgroundVariance = bgStats.variance,
					)
				}
			}
		}

		// 2. Narration / caption / UI boxes: clean interior glyph removal inside box without erasing borders.
		if (kind.isBoxed && bgStats.variance < 38f) {
			val innerMask = BooleanArray(w * h)
			val ix0 = (bx0 + 1).coerceIn(0, w - 1)
			val iy0 = (by0 + 1).coerceIn(0, h - 1)
			val ix1 = (bx1 - 1).coerceIn(ix0 + 1, w)
			val iy1 = (by1 - 1).coerceIn(iy0 + 1, h)
			for (y in iy0 until iy1) {
				val off = y * w
				for (x in ix0 until ix1) innerMask[off + x] = true
			}
			val glyphMask = buildGlyphMask(crop, w, h, ix0, iy0, ix1, iy1, bgStats, innerMask, dilateRadius = 2)
			val frac = maskFraction(glyphMask, w, ix0, iy0, ix1, iy1)
			if (frac in 0.01f..0.72f) {
				val output = IntArray(w * h)
				if (bgStats.isFlat) {
					val bg = bgStats.medianArgb
					for (i in glyphMask.indices) {
						if (glyphMask[i]) output[i] = bg or (0xFF shl 24)
					}
				} else {
					val filled = inpaintHarmonic(crop, w, h, glyphMask, allowedBackground = null)
					for (i in glyphMask.indices) {
						if (glyphMask[i]) output[i] = filled[i] or (0xFF shl 24)
					}
				}
				return CleanedPatch(
					pixels = output,
					width = w,
					height = h,
					mode = InpaintMode.RECT_BOX,
					backgroundColor = bgStats.medianArgb,
					inkColor = inkStats.inkArgb,
					outlineColor = 0,
					shape = null,
					maskedFraction = frac,
					backgroundVariance = bgStats.variance,
				)
			}
		}

		// 3. SFX / signs / text over artwork / non-enclosed dialogue: precise per-pixel glyph masking +
		//    harmonic/Telea-inspired diffusion inpainting! Never draws a solid rectangle over artwork.
		val glyphMask = buildGlyphMask(
			crop, w, h, bx0, by0, bx1, by1, bgStats, restrictMask = null,
			dilateRadius = if (kind.isOverlayArt) 2 else 2,
			includeOutlineHalo = kind.isOverlayArt,
		)
		val frac = maskFraction(glyphMask, w, bx0, by0, bx1, by1)

		// Quality gate: if mask is empty or swallows too much of a high-variance scene, keep art untouched!
		val tooChaotic = bgStats.variance > 78f && frac > 0.56f
		val impossibleMask = frac > 0.78f || frac < 0.004f
		if (tooChaotic || impossibleMask) {
			return CleanedPatch(
				pixels = IntArray(w * h), // completely transparent: preserve original artwork!
				width = w,
				height = h,
				mode = InpaintMode.TRANSLUCENT_BACKDROP,
				backgroundColor = bgStats.medianArgb,
				inkColor = inkStats.inkArgb,
				outlineColor = inkStats.outlineArgb,
				shape = null,
				maskedFraction = frac,
				backgroundVariance = bgStats.variance,
			)
		}

		val filled = inpaintHarmonic(crop, w, h, glyphMask, allowedBackground = null)
		val output = IntArray(w * h)
		// Soft 1px feather around reconstructed glyph strokes for seamless blending into surrounding art.
		for (y in 0 until h) {
			val off = y * w
			for (x in 0 until w) {
				val idx = off + x
				if (glyphMask[idx]) {
					val alpha = if (isBoundaryMaskPixel(glyphMask, w, h, x, y)) 225 else 255
					output[idx] = (filled[idx] and 0x00FFFFFF) or (alpha shl 24)
				}
			}
		}

		return CleanedPatch(
			pixels = output,
			width = w,
			height = h,
			mode = InpaintMode.HARMONIC_GLYPHS,
			backgroundColor = bgStats.medianArgb,
			inkColor = inkStats.inkArgb,
			outlineColor = inkStats.outlineArgb,
			shape = null,
			maskedFraction = frac,
			backgroundVariance = bgStats.variance,
		)
	}

	private class BgStats(
		val r: Int,
		val g: Int,
		val b: Int,
		val luma: Float,
		val variance: Float,
		val isFlat: Boolean,
	) {
		val medianArgb: Int get() = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
	}

	private class InkStats(
		val inkArgb: Int,
		val outlineArgb: Int,
	)

	private fun estimateBackground(
		crop: IntArray, w: Int, h: Int, bx0: Int, by0: Int, bx1: Int, by1: Int, kind: TextKind,
	): BgStats {
		val rs = ArrayList<Int>(256)
		val gs = ArrayList<Int>(256)
		val bs = ArrayList<Int>(256)

		fun sample(x: Int, y: Int) {
			val px = crop[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
			rs += (px shr 16) and 0xFF
			gs += (px shr 8) and 0xFF
			bs += px and 0xFF
		}

		if (kind.isBalloon || kind.isBoxed) {
			// Sample the balloon/box INTERIOR (inset margin + sparse grid), NOT outside on the black
			// border or surrounding artwork! Text strokes only cover ~10-25% so the dominant cluster
			// is always the true fill color.
			val padX = max(2, ((bx1 - bx0) * 0.08f).toInt())
			val padY = max(2, ((by1 - by0) * 0.08f).toInt())
			val lx = (bx0 + padX).coerceIn(0, w - 1)
			val ty = (by0 + padY).coerceIn(0, h - 1)
			val rx = (bx1 - padX - 1).coerceIn(lx, w - 1)
			val by = (by1 - padY - 1).coerceIn(ty, h - 1)
			val stepX = max(1, (rx - lx) / 14)
			val stepY = max(1, (by - ty) / 14)
			var y = ty
			while (y <= by) {
				var x = lx
				while (x <= rx) {
					sample(x, y)
					x += stepX
				}
				y += stepY
			}
		} else {
			// For tight SFX/sign boxes over artwork, sample the clean outer ring right outside the letters.
			val rings = listOf(
				intArrayOf(max(0, bx0 - 4), max(0, by0 - 4), min(w - 1, bx1 + 3), min(h - 1, by1 + 3)),
				intArrayOf(max(0, bx0 - 2), max(0, by0 - 2), min(w - 1, bx1 + 1), min(h - 1, by1 + 1)),
			)
			for (ring in rings) {
				val lx = ring[0]; val ty = ring[1]; val rx = ring[2]; val by = ring[3]
				val stepX = max(1, (rx - lx) / 20)
				val stepY = max(1, (by - ty) / 20)
				var x = lx
				while (x <= rx) {
					sample(x, ty)
					sample(x, by)
					x += stepX
				}
				var y = ty
				while (y <= by) {
					sample(lx, y)
					sample(rx, y)
					y += stepY
				}
			}
		}

		if (rs.isEmpty()) return BgStats(255, 255, 255, 255f, 0f, true)

		// Robust mode/median cluster: pick dominant quantized color bucket, then compute median & trimmed variance.
		val buckets = HashMap<Int, Int>()
		for (i in rs.indices) {
			val key = ((rs[i] shr 4) shl 8) or ((gs[i] shr 4) shl 4) or (bs[i] shr 4)
			buckets[key] = (buckets[key] ?: 0) + 1
		}
		val domKey = buckets.maxByOrNull { it.value }?.key
		val cr = ArrayList<Int>(rs.size)
		val cg = ArrayList<Int>(gs.size)
		val cb = ArrayList<Int>(bs.size)
		if (domKey != null) {
			val dr = ((domKey shr 8) and 0xF) * 16 + 8
			val dg = ((domKey shr 4) and 0xF) * 16 + 8
			val db = (domKey and 0xF) * 16 + 8
			for (i in rs.indices) {
				if (colorDist(rs[i], gs[i], bs[i], dr, dg, db) <= 46f) {
					cr += rs[i]; cg += gs[i]; cb += bs[i]
				}
			}
		}
		val useR = if (cr.size >= rs.size / 4) cr else rs
		val useG = if (cg.size >= gs.size / 4) cg else gs
		val useB = if (cb.size >= bs.size / 4) cb else bs

		val mr = median(useR)
		val mg = median(useG)
		val mb = median(useB)
		val ml = lumaOf(mr, mg, mb)

		val dists = rs.indices.map { colorDist(rs[it], gs[it], bs[it], mr, mg, mb) }.sorted()
		val trimEnd65 = (dists.size * 0.65f).toInt().coerceAtLeast(1)
		val trimVar = dists.take(trimEnd65).average().toFloat()
		// Measure background variance across the closest 80% so text ink inside balloons doesn't mark flat fill noisy.
		val trimEnd80 = (dists.size * 0.80f).toInt().coerceAtLeast(1)
		val bgVariance = if (kind.isBalloon || kind.isBoxed) {
			dists.take(trimEnd80).average().toFloat()
		} else {
			dists.average().toFloat()
		}

		val isFlat = trimVar <= 8.5f && bgVariance <= 16f
		return BgStats(mr, mg, mb, ml, bgVariance, isFlat)
	}

	private fun estimateInkAndOutline(
		crop: IntArray, w: Int, h: Int, bx0: Int, by0: Int, bx1: Int, by1: Int, bg: BgStats,
	): InkStats {
		var maxContrast = 0f
		var bestInk = if (bg.luma > 130f) 0xFF141414.toInt() else 0xFFFFFFFF.toInt()
		val stepX = max(1, (bx1 - bx0) / 18)
		val stepY = max(1, (by1 - by0) / 18)
		var y = by0
		while (y < by1) {
			var x = bx0
			while (x < bx1) {
				val px = crop[y * w + x]
				val r = (px shr 16) and 0xFF
				val g = (px shr 8) and 0xFF
				val b = px and 0xFF
				val d = colorDist(r, g, b, bg.r, bg.g, bg.b)
				if (d > maxContrast) {
					maxContrast = d
					bestInk = px or (0xFF shl 24)
				}
				x += stepX
			}
			y += stepY
		}
		val inkLuma = lumaOf((bestInk shr 16) and 0xFF, (bestInk shr 8) and 0xFF, bestInk and 0xFF)
		// Snap near-black/near-white ink cleanly for crisp Arabic readability.
		val finalInk = when {
			bg.luma > 150f && inkLuma < 85f -> 0xFF121212.toInt()
			bg.luma < 105f && inkLuma > 170f -> 0xFFFAFAFA.toInt()
			else -> bestInk
		}
		val outline = if (lumaOf((finalInk shr 16) and 0xFF, (finalInk shr 8) and 0xFF, finalInk and 0xFF) < 128f) {
			0xFFFFFFFF.toInt()
		} else {
			0xFF121212.toInt()
		}
		return InkStats(finalInk, outline)
	}

	/**
	 * Edge-aware interior flood fill for enclosed speech/thought balloons.
	 * Seeds from pixels inside the text box matching the dominant background color, stops cleanly
	 * at the balloon outline border, rejects open-background leaks, fills internal text holes,
	 * and extracts the inscribed horizontal chord shape for Arabic oval wrapping.
	 */
	private fun detectBalloonInterior(
		crop: IntArray, w: Int, h: Int, bx0: Int, by0: Int, bx1: Int, by1: Int, bg: BgStats,
	): Pair<BooleanArray, BalloonShape>? {
		val tol = if (bg.isFlat) 30f else 56f
		val total = w * h
		val visited = BooleanArray(total)
		val queue = ArrayDeque<Int>(total / 4)

		// Seed from interior pixels that closely match the balloon fill color.
		val sx0 = bx0 + ((bx1 - bx0) * 0.08f).toInt()
		val sx1 = bx1 - ((bx1 - bx0) * 0.08f).toInt()
		val sy0 = by0 + ((by1 - by0) * 0.08f).toInt()
		val sy1 = by1 - ((by1 - by0) * 0.08f).toInt()
		var seeded = 0
		val step = max(1, min(w, h) / 28)
		var y = sy0
		while (y < sy1) {
			var x = sx0
			while (x < sx1) {
				val idx = y * w + x
				if (!visited[idx] && colorClose(crop[idx], bg, tol * 0.85f)) {
					visited[idx] = true
					queue.addLast(idx)
					seeded++
				}
				x += step
			}
			y += step
		}
		if (seeded < 3) return null

		var filledCount = seeded
		while (queue.isNotEmpty()) {
			val idx = queue.removeFirst()
			val x = idx % w
			val cy = idx / w
			val px = crop[idx]
			fun tryVisit(nx: Int, ny: Int) {
				if (nx !in 0 until w || ny !in 0 until h) return
				val nIdx = ny * w + nx
				if (visited[nIdx]) return
				val npx = crop[nIdx]
				// Stop at EITHER a color deviation from the balloon fill OR a sharp local edge (outline stroke).
				if (colorClose(npx, bg, tol) && pixelDiff(px, npx) < 36f) {
					visited[nIdx] = true
					queue.addLast(nIdx)
					filledCount++
				}
			}
			tryVisit(x - 1, cy)
			tryVisit(x + 1, cy)
			tryVisit(x, cy - 1)
			tryVisit(x, cy + 1)
		}

		// Reject if the flood fill escaped heavily onto the outer crop edges (not a closed balloon).
		var edgeHits = 0
		val perimeter = 2 * (w + h)
		for (x in 0 until w) {
			if (visited[x]) edgeHits++
			if (visited[(h - 1) * w + x]) edgeHits++
		}
		for (row in 0 until h) {
			if (visited[row * w]) edgeHits++
			if (visited[row * w + (w - 1)]) edgeHits++
		}
		val edgeRatio = edgeHits.toFloat() / perimeter.coerceAtLeast(1)
		if (edgeRatio > 0.28f) return null

		val boxArea = (bx1 - bx0) * (by1 - by0)
		if (filledCount < boxArea * 0.28f) return null

		// Fill enclosed holes (i.e. text strokes and letter counters trapped inside the balloon interior!).
		// Any unvisited pixel NOT reachable from the crop border belongs inside the balloon.
		val outside = BooleanArray(total)
		val outQueue = ArrayDeque<Int>(perimeter)
		fun pushOut(nx: Int, ny: Int) {
			val nIdx = ny * w + nx
			if (!visited[nIdx] && !outside[nIdx]) {
				outside[nIdx] = true
				outQueue.addLast(nIdx)
			}
		}
		for (x in 0 until w) {
			pushOut(x, 0)
			pushOut(x, h - 1)
		}
		for (row in 0 until h) {
			pushOut(0, row)
			pushOut(w - 1, row)
		}
		while (outQueue.isNotEmpty()) {
			val idx = outQueue.removeFirst()
			val x = idx % w
			val cy = idx / w
			if (x > 0) pushOut(x - 1, cy)
			if (x + 1 < w) pushOut(x + 1, cy)
			if (cy > 0) pushOut(x, cy - 1)
			if (cy + 1 < h) pushOut(x, cy + 1)
		}

		// interior = pixels visited OR completely enclosed by visited balloon pixels.
		val interior = BooleanArray(total) { i -> visited[i] || !outside[i] }

		// Erode interior slightly when computing safe text chords (never touch the curved border ink!).
		val shape = extractBalloonShape(interior, w, h)
		return interior to shape
	}

	private fun extractBalloonShape(interior: BooleanArray, w: Int, h: Int): BalloonShape {
		val lefts = FloatArray(SHAPE_ROWS)
		val rights = FloatArray(SHAPE_ROWS)
		var minY = h
		var maxY = 0
		for (y in 0 until h) {
			val off = y * w
			for (x in 0 until w) {
				if (interior[off + x]) {
					if (y < minY) minY = y
					if (y > maxY) maxY = y
					break
				}
			}
		}
		val spanY = max(1, maxY - minY)
		for (r in 0 until SHAPE_ROWS) {
			val y = (minY + (spanY * (r + 0.5f) / SHAPE_ROWS).toInt()).coerceIn(0, h - 1)
			val off = y * w
			var lx = -1
			var rx = -1
			for (x in 0 until w) {
				if (interior[off + x]) { lx = x; break }
			}
			for (x in w - 1 downTo 0) {
				if (interior[off + x]) { rx = x; break }
			}
			if (lx >= 0 && rx > lx) {
				val inset = ((rx - lx) * 0.08f).toInt()
				lefts[r] = ((lx + inset).toFloat() / w).coerceIn(0f, 0.45f)
				rights[r] = ((rx - inset).toFloat() / w).coerceIn(0.55f, 1f)
			} else {
				lefts[r] = 0.2f
				rights[r] = 0.8f
			}
		}
		return BalloonShape(lefts, rights)
	}

	/**
	 * Builds a per-pixel mask targeting ONLY text glyph strokes (plus thin anti-aliased fringe and
	 * optional contrasting SFX outline halo). Connected components that touch the outer crop edge
	 * across a long span are excluded so panel borders and balloon outlines are NEVER erased.
	 */
	private fun buildGlyphMask(
		crop: IntArray,
		w: Int,
		h: Int,
		rx0: Int,
		ry0: Int,
		rx1: Int,
		ry1: Int,
		bg: BgStats,
		restrictMask: BooleanArray?,
		dilateRadius: Int,
		includeOutlineHalo: Boolean = false,
	): BooleanArray {
		val total = w * h
		val raw = BooleanArray(total)

		// Adaptive threshold based on background variance.
		val baseThreshold = when {
			bg.isFlat -> 24f
			bg.variance < 35f -> 36f
			else -> 48f
		}

		for (y in ry0 until ry1) {
			val off = y * w
			for (x in rx0 until rx1) {
				val idx = off + x
				if (restrictMask != null && !restrictMask[idx]) continue
				val px = crop[idx]
				val r = (px shr 16) and 0xFF
				val g = (px shr 8) and 0xFF
				val b = px and 0xFF
				val dist = colorDist(r, g, b, bg.r, bg.g, bg.b)
				val lumaDiff = abs(lumaOf(r, g, b) - bg.luma)
				if (dist > baseThreshold || lumaDiff > baseThreshold * 0.88f) {
					raw[idx] = true
				}
			}
		}

		// Filter out giant border components touching the outer frame of the text box heavily
		// and tiny 1px noise specks.
		val filtered = filterConnectedComponents(raw, w, h, rx0, ry0, rx1, ry1, includeOutlineHalo)

		// Dilate carefully to engulf anti-aliased JPEG ringing edges around letters.
		return if (dilateRadius > 0) dilateMask(filtered, w, h, dilateRadius, restrictMask) else filtered
	}

	private fun filterConnectedComponents(
		raw: BooleanArray,
		w: Int,
		h: Int,
		rx0: Int,
		ry0: Int,
		rx1: Int,
		ry1: Int,
		keepEdgeTouching: Boolean,
	): BooleanArray {
		val total = w * h
		val seen = BooleanArray(total)
		val keep = BooleanArray(total)
		val comp = ArrayList<Int>(64)
		val q = ArrayDeque<Int>(64)
		val boxW = max(1, rx1 - rx0)
		val boxH = max(1, ry1 - ry0)

		for (y in ry0 until ry1) {
			val off = y * w
			for (x in rx0 until rx1) {
				val start = off + x
				if (!raw[start] || seen[start]) continue
				comp.clear()
				seen[start] = true
				q.addLast(start)
				var minX = x; var maxX = x; var minY = y; var maxY = y
				var borderHits = 0
				while (q.isNotEmpty()) {
					val idx = q.removeFirst()
					comp += idx
					val cx = idx % w
					val cy = idx / w
					if (cx < minX) minX = cx
					if (cx > maxX) maxX = cx
					if (cy < minY) minY = cy
					if (cy > maxY) maxY = cy
					if (cx <= rx0 + 1 || cx >= rx1 - 2 || cy <= ry0 + 1 || cy >= ry1 - 2) borderHits++
					fun tryPush(nx: Int, ny: Int) {
						if (nx !in rx0 until rx1 || ny !in ry0 until ry1) return
						val nIdx = ny * w + nx
						if (raw[nIdx] && !seen[nIdx]) {
							seen[nIdx] = true
							q.addLast(nIdx)
						}
					}
					tryPush(cx - 1, cy)
					tryPush(cx + 1, cy)
					tryPush(cx, cy - 1)
					tryPush(cx, cy + 1)
				}
				val cw = maxX - minX + 1
				val ch = maxY - minY + 1
				// Drop pure single-pixel noise specks.
				if (comp.size < 2) continue
				// Drop long thin lines spanning almost the entire border (panel frames / balloon borders).
				val isGiantFrame = (cw > boxW * 0.9f && ch > boxH * 0.9f && borderHits > (boxW + boxH) * 0.45f)
				if (isGiantFrame && !keepEdgeTouching) continue
				val isHorizontalRule = cw > boxW * 0.85f && ch <= 6 && borderHits >= 2
				val isVerticalRule = ch > boxH * 0.85f && cw <= 6 && borderHits >= 2
				if (isHorizontalRule || isVerticalRule) continue

				for (idx in comp) keep[idx] = true
			}
		}
		return keep
	}

	private fun erodeMask(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
		val out = BooleanArray(mask.size)
		for (y in 0 until h) {
			val off = y * w
			for (x in 0 until w) {
				if (!mask[off + x]) continue
				var inside = true
				outer@ for (dy in -radius..radius) {
					val ny = y + dy
					if (ny !in 0 until h) { inside = false; break }
					val nOff = ny * w
					for (dx in -radius..radius) {
						val nx = x + dx
						if (nx !in 0 until w || !mask[nOff + nx]) { inside = false; break@outer }
					}
				}
				if (inside) out[off + x] = true
			}
		}
		return out
	}

	private fun dilateMask(
		mask: BooleanArray, w: Int, h: Int, radius: Int, restrictMask: BooleanArray?,
	): BooleanArray {
		val out = mask.copyOf()
		for (y in 0 until h) {
			val off = y * w
			for (x in 0 until w) {
				if (!mask[off + x]) continue
				val yStart = max(0, y - radius)
				val yEnd = min(h - 1, y + radius)
				val xStart = max(0, x - radius)
				val xEnd = min(w - 1, x + radius)
				for (ny in yStart..yEnd) {
					val nOff = ny * w
					for (nx in xStart..xEnd) {
						val dx = nx - x
						val dy = ny - y
						if (dx * dx + dy * dy <= radius * radius + 1) {
							val nIdx = nOff + nx
							if (restrictMask == null || restrictMask[nIdx]) {
								out[nIdx] = true
							}
						}
					}
				}
			}
		}
		return out
	}

	/**
	 * Fast Telea-inspired outward-to-inward marching initialization followed by Gauss-Seidel
	 * harmonic (Laplace PDE) diffusion strictly inside [mask].
	 *
	 * Preserves gradients, shading, skin tones, sky blends, and line continuations around removed
	 * text strokes without needing any external ML model or native library.
	 */
	internal fun inpaintHarmonic(
		src: IntArray,
		w: Int,
		h: Int,
		mask: BooleanArray,
		allowedBackground: BooleanArray?,
	): IntArray {
		val total = w * h
		val rBuf = FloatArray(total)
		val gBuf = FloatArray(total)
		val bBuf = FloatArray(total)
		val known = BooleanArray(total)

		for (i in 0 until total) {
			val px = src[i]
			rBuf[i] = ((px shr 16) and 0xFF).toFloat()
			gBuf[i] = ((px shr 8) and 0xFF).toFloat()
			bBuf[i] = (px and 0xFF).toFloat()
			known[i] = !mask[i] && (allowedBackground == null || allowedBackground[i])
		}

		// Phase 1: Onion-peel distance-ordered boundary propagation (Telea-style initialization).
		val frontier = ArrayDeque<Int>(total / 8)
		val nextFrontier = ArrayList<Int>(total / 8)
		val queued = BooleanArray(total)
		val maskIndices = ArrayList<Int>(total / 4)

		for (y in 0 until h) {
			val off = y * w
			for (x in 0 until w) {
				val idx = off + x
				if (!mask[idx]) continue
				maskIndices += idx
				if (hasKnownNeighbor4(known, w, h, x, y)) {
					frontier.addLast(idx)
					queued[idx] = true
				}
			}
		}

		while (frontier.isNotEmpty()) {
			nextFrontier.clear()
			val batchSize = frontier.size
			repeat(batchSize) {
				val idx = frontier.removeFirst()
				val x = idx % w
				val y = idx / w
				var rs = 0f; var gs = 0f; var bs = 0f; var ws = 0f
				for (dy in -1..1) {
					val ny = y + dy
					if (ny !in 0 until h) continue
					for (dx in -1..1) {
						if (dx == 0 && dy == 0) continue
						val nx = x + dx
						if (nx !in 0 until w) continue
						val nIdx = ny * w + nx
						if (known[nIdx]) {
							// 4-neighbors get higher weight than diagonals (Euclidean inverse distance).
							val wt = if (dx == 0 || dy == 0) 1.0f else 0.7071f
							rs += rBuf[nIdx] * wt
							gs += gBuf[nIdx] * wt
							bs += bBuf[nIdx] * wt
							ws += wt
						} else if (mask[nIdx] && !queued[nIdx]) {
							queued[nIdx] = true
							nextFrontier += nIdx
						}
					}
				}
				if (ws > 0f) {
					rBuf[idx] = rs / ws
					gBuf[idx] = gs / ws
					bBuf[idx] = bs / ws
					known[idx] = true
				}
			}
			for (nIdx in nextFrontier) frontier.addLast(nIdx)
		}

		// Phase 2: Iterative Gauss-Seidel harmonic smoothing to eliminate seam ridges inside wide strokes.
		val iterations = when {
			maskIndices.size < 2500 -> 18
			maskIndices.size < 12000 -> 12
			else -> 8
		}
		repeat(iterations) {
			for (idx in maskIndices) {
				val x = idx % w
				val y = idx / w
				var rs = 0f; var gs = 0f; var bs = 0f; var ws = 0f
				if (x > 0 && (known[idx - 1])) { rs += rBuf[idx - 1]; gs += gBuf[idx - 1]; bs += bBuf[idx - 1]; ws += 1f }
				if (x + 1 < w && (known[idx + 1])) { rs += rBuf[idx + 1]; gs += gBuf[idx + 1]; bs += bBuf[idx + 1]; ws += 1f }
				if (y > 0 && (known[idx - w])) { rs += rBuf[idx - w]; gs += gBuf[idx - w]; bs += bBuf[idx - w]; ws += 1f }
				if (y + 1 < h && (known[idx + w])) { rs += rBuf[idx + w]; gs += gBuf[idx + w]; bs += bBuf[idx + w]; ws += 1f }
				if (ws > 0f) {
					rBuf[idx] = rs / ws
					gBuf[idx] = gs / ws
					bBuf[idx] = bs / ws
				}
			}
		}

		val out = IntArray(total)
		for (i in 0 until total) {
			val r = rBuf[i].toInt().coerceIn(0, 255)
			val g = gBuf[i].toInt().coerceIn(0, 255)
			val b = bBuf[i].toInt().coerceIn(0, 255)
			out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
		}
		return out
	}

	private fun hasKnownNeighbor4(known: BooleanArray, w: Int, h: Int, x: Int, y: Int): Boolean {
		val idx = y * w + x
		if (x > 0 && known[idx - 1]) return true
		if (x + 1 < w && known[idx + 1]) return true
		if (y > 0 && known[idx - w]) return true
		if (y + 1 < h && known[idx + w]) return true
		return false
	}

	private fun isBoundaryMaskPixel(mask: BooleanArray, w: Int, h: Int, x: Int, y: Int): Boolean {
		val idx = y * w + x
		if (x == 0 || x == w - 1 || y == 0 || y == h - 1) return true
		return !mask[idx - 1] || !mask[idx + 1] || !mask[idx - w] || !mask[idx + w]
	}

	private fun minEdgeDist(mask: BooleanArray, w: Int, h: Int, x: Int, y: Int, maxDist: Int): Int {
		for (d in 1..maxDist) {
			if (x - d < 0 || x + d >= w || y - d < 0 || y + d >= h) return d
			if (!mask[y * w + (x - d)] || !mask[y * w + (x + d)] ||
				!mask[(y - d) * w + x] || !mask[(y + d) * w + x]
			) return d
		}
		return maxDist + 1
	}

	private fun blendArgb(base: Int, overlay: Int, amount: Float): Int {
		val inv = 1f - amount
		val r = (((base shr 16) and 0xFF) * inv + ((overlay shr 16) and 0xFF) * amount).toInt().coerceIn(0, 255)
		val g = (((base shr 8) and 0xFF) * inv + ((overlay shr 8) and 0xFF) * amount).toInt().coerceIn(0, 255)
		val b = ((base and 0xFF) * inv + (overlay and 0xFF) * amount).toInt().coerceIn(0, 255)
		return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
	}

	private fun maskFraction(mask: BooleanArray): Float {
		var count = 0
		for (b in mask) if (b) count++
		return count.toFloat() / mask.size.coerceAtLeast(1)
	}

	private fun maskFraction(mask: BooleanArray, stride: Int, x0: Int, y0: Int, x1: Int, y1: Int): Float {
		var count = 0
		var total = 0
		for (y in y0 until y1) {
			val off = y * stride
			if (off >= mask.size) break
			for (x in x0 until x1) {
				val idx = off + x
				if (idx < mask.size) {
					total++
					if (mask[idx]) count++
				}
			}
		}
		return if (total == 0) 0f else count.toFloat() / total
	}

	private fun colorClose(px: Int, bg: BgStats, tol: Float): Boolean {
		val r = (px shr 16) and 0xFF
		val g = (px shr 8) and 0xFF
		val b = px and 0xFF
		return colorDist(r, g, b, bg.r, bg.g, bg.b) <= tol
	}

	private fun pixelDiff(a: Int, b: Int): Float = colorDist(
		(a shr 16) and 0xFF, (a shr 8) and 0xFF, a and 0xFF,
		(b shr 16) and 0xFF, (b shr 8) and 0xFF, b and 0xFF,
	)

	private fun colorDist(r1: Int, g1: Int, b1: Int, r2: Int, g2: Int, b2: Int): Float {
		val dr = (r1 - r2).toFloat()
		val dg = (g1 - g2).toFloat()
		val db = (b1 - b2).toFloat()
		return sqrt(dr * dr * 0.299f + dg * dg * 0.587f + db * db * 0.114f) * 1.3f
	}

	private fun lumaOf(r: Int, g: Int, b: Int): Float = 0.299f * r + 0.587f * g + 0.114f * b

	private fun median(values: List<Int>): Int {
		if (values.isEmpty()) return 255
		val sorted = values.sorted()
		return sorted[sorted.size / 2]
	}
}
