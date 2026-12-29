package org.koitharu.kotatsu.reader.ui

import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.util.LruCache
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.koitharu.kotatsu.core.prefs.ReaderMode
import org.koitharu.kotatsu.reader.ui.epub.NovelTranslationLanguages
import org.koitharu.kotatsu.reader.ui.translation.ArabicTextRules
import org.koitharu.kotatsu.reader.ui.translation.BalloonShape
import org.koitharu.kotatsu.reader.ui.translation.ComicInpainter
import org.koitharu.kotatsu.reader.ui.translation.ComicTypesetter
import org.koitharu.kotatsu.reader.ui.translation.DetectedBlock
import org.koitharu.kotatsu.reader.ui.translation.InpaintMode
import org.koitharu.kotatsu.reader.ui.translation.PixelBox
import org.koitharu.kotatsu.reader.ui.translation.RegionClassifier
import org.koitharu.kotatsu.reader.ui.translation.StandardTranslator
import org.koitharu.kotatsu.reader.ui.translation.TextKind
import org.koitharu.kotatsu.reader.ui.translation.TranslationContextMemory
import org.koitharu.kotatsu.reader.ui.translation.TranslationValidator
import org.koitharu.kotatsu.reader.ui.translation.ValidationIssue
import java.io.File
import java.security.MessageDigest
import java.util.WeakHashMap
import kotlin.math.max

internal class PageAssistance(private val activity: ReaderActivity) {
	companion object {
		private const val CACHE_VERSION = "miro-vision-v8"
		private const val MAX_PATCH_CACHE_KB = 24 * 1024 // 24 MB cap for cleaned patch bitmaps
		private const val MAX_INPAINT_WORK_EDGE = 520
		private const val MAX_AUTO_RETRIES = 3

		private val pages = WeakHashMap<SubsamplingScaleImageView, Long>()
		private val images = WeakHashMap<SubsamplingScaleImageView, Source>()

		fun ready(view: SubsamplingScaleImageView, uri: android.net.Uri?, crop: Rect?) {
			if (uri != null) images[view] = Source(uri, crop?.let { Rect(it) })
		}

		fun bind(view: SubsamplingScaleImageView, id: Long?) {
			if (id != pages[view]) images.remove(view)
			if (id == null) pages.remove(view) else pages[view] = id
		}
	}

	private data class Source(val uri: android.net.Uri, val crop: Rect?)
	private data class Band(val id: Long, val row: Int, val width: Int, val height: Int)

	private data class Bubble(
		val area: RectF,
		val text: String,
		val paper: Int,
		val original: String = "",
		val kind: TextKind = TextKind.SPEECH,
		val ink: Int = Color.BLACK,
		val outline: Int = Color.TRANSPARENT,
		val angle: Float = 0f,
		val inpaintMode: InpaintMode = InpaintMode.BALLOON,
		val shape: BalloonShape? = null,
		/** Page-coordinate rectangle where the alpha-masked cleaned patch bitmap is drawn. */
		val patchRect: RectF? = null,
		val patchKey: String? = null,
		val speaker: String = "",
		val speakerGender: String = "unknown",
		val listenerGender: String = "unknown",
		val tone: String = "",
	)

	private val prefs = activity.getSharedPreferences("reader_languages", 0)
	var active by mutableStateOf(false)
	var translating by mutableStateOf(false)
	var status by mutableStateOf<String?>(null)
	var detectedLanguage by mutableStateOf<String?>(null)
	var hasRetryableFailure by mutableStateOf(false)
	var activeProviderIsAi by mutableStateOf(false)
	var hasAiConfigured by mutableStateOf(false)
	var script = prefs.getString("script", "auto") ?: "auto"
	var language = prefs.getString("language", "en") ?: "en"
	var readingLayout = prefs.getString("layout", "auto") ?: "auto"

	private var job: Job? = null
	private var listening = false
	private var glossarySignature = ""
	@Volatile
	private var retryNonce = 0
	private val contextMemory = TranslationContextMemory()
	private val layers = mutableListOf<Pair<SubsamplingScaleImageView, Drawable>>()

	private val patchBitmaps = object : LruCache<String, Bitmap>(MAX_PATCH_CACHE_KB) {
		override fun sizeOf(key: String, value: Bitmap): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
	}

	fun clear() {
		job?.cancel()
		job = null
		if (listening) activity.closePageSpeech()
		listening = false
		layers.forEach { (v, d) -> v.overlay.remove(d) }
		layers.clear()
		patchBitmaps.evictAll()
		contextMemory.clear()
		status = null
		detectedLanguage = null
		hasRetryableFailure = false
		activeProviderIsAi = false
		active = false
		translating = false
	}

	/** Clears backoff timers and retries failed bands without restarting Translate or losing position. */
	fun retryFailed() {
		if (!active || !translating) return
		hasRetryableFailure = false
		status = "Retrying translation…"
		retryNonce++
	}

	/** One-tap switch to Standard fallback (or back to AI) without losing reading position or overwriting saved AI config. */
	fun restartWithMode(forceStandard: Boolean) {
		if (!active) return
		run(script, language, translate = true, layout = readingLayout, forceStandard = forceStandard)
	}

	private val promotion = Regex(
		"""(?i)\b(?:https?://|www\.|discord\s*\.\s*gg|[\w-]+\.(?:com|net|org|xyz|io|gg|me|to)\b|(?:join|visit) (?:our |us on )?discord|follow us on|support us on|download (?:our|the) app|read (?:more|ahead|early chapters|the latest chapters) (?:on|at)|scan (?:the |this )?qr code|paid advertisement|sponsored by)""",
	)

	fun configured(t: Boolean) = prefs.contains("script_$t")
	fun savedScript(t: Boolean) = prefs.getString("script_$t", prefs.getString("script", "auto")) ?: "auto"
	fun savedLanguage(t: Boolean) = prefs.getString("language_$t", prefs.getString("language", "en")) ?: "en"
	fun savedLayout(t: Boolean) = prefs.getString("layout_$t", prefs.getString("layout", "auto")) ?: "auto"
	fun startSaved(t: Boolean) = run(savedScript(t), savedLanguage(t), t, savedLayout(t))

	fun run(
		source: String,
		target: String,
		translate: Boolean,
		layout: String = readingLayout,
		forceStandard: Boolean = false,
	) {
		clear()
		script = source
		language = target
		readingLayout = layout
		prefs.edit()
			.putString("script_$translate", source)
			.putString("language_$translate", target)
			.putString("layout_$translate", layout)
			.apply()
		translating = translate
		active = true
		hasRetryableFailure = false
		status = "Reading text…"
		val seriesGlossary = if (translate) activity.pageTranslationGlossary() else null
		glossarySignature = if (translate) activity.pageTranslationGlossarySignature() else ""
		contextMemory.resetIfChanged("$source|$target|$glossarySignature|$layout", seriesGlossary)

		job = activity.lifecycleScope.launch {
			try {
				val loadedVision = ReaderVision.load(activity, translate)
				hasAiConfigured = loadedVision != null
				val vision = if (forceStandard) null else loadedVision
				activeProviderIsAi = vision != null && translate
				val providerSig = vision?.cacheSignature ?: "standard-google-v2"
				var speechFallback: String? = null
				val visionSlot = Semaphore(1)
				fun switchToLocal(reason: String) {
					if (speechFallback != null) return
					speechFallback = reason
					android.widget.Toast.makeText(activity, "$reason. Reading on device.", android.widget.Toast.LENGTH_LONG).show()
				}
				val localOcr = source != "auto" && source.substringBefore('-') in setOf(
					"en", "es", "fr", "de", "it", "pt", "nl", "tr", "id", "ms", "vi", "pl", "ro",
					"sv", "cs", "da", "fi", "no", "hu", "hr", "sk", "sl", "et", "lv", "lt", "mt",
					"is", "sq", "sw", "uz", "az", "ca", "eu", "gl", "af", "zu", "cy", "ga", "mi",
					"ja", "zh", "ko", "hi",
				)
				val reader = if (localOcr) recognizer(source.substringBefore('-')) else null
				val extraReader = when {
					localOcr -> null
					!translate -> recognizer((if (source == "auto") target else source).substringBefore('-'))
					source != "auto" -> null
					translate && activity.speechWebtoon -> recognizer("ko")
					else -> null
				}
				val cache = LruCache<Band, List<Bubble>>(24)
				val attached = mutableMapOf<Band, Pair<SubsamplingScaleImageView, Drawable>>()
				var read = emptySet<Triple<Long, Int, Int>>()
				var batch = 0
				var wasPaused = false
				val webScroll = activity.speechWebtoon
				// Serialize AI Vision calls (1 permit) so each band receives verified speakers, genders,
				// and dialogue context from the preceding band — also avoids 429/503 contention.
				val parallel = Semaphore(if (vision != null && translate) 1 else 3)
				val running = mutableMapOf<Band, Job>()
				val lookAhead = Semaphore(1)
				val retryAfter = mutableMapOf<Band, Long>()
				val failureCounts = mutableMapOf<Band, Int>()
				var lastSeenRetryNonce = retryNonce

				suspend fun settled() {
					do {
						val position = activity.speechPosition()
						delay(145)
					} while (!activity.speechReady() || position == null || position != activity.speechPosition())
				}

				try {
					do {
						if (retryNonce != lastSeenRetryNonce) {
							lastSeenRetryNonce = retryNonce
							retryAfter.clear()
							failureCounts.clear()
							hasRetryableFailure = false
						}
						if (!translate) settled()
						val words = mutableListOf<String>()
						val lineOffsets = mutableMapOf<Triple<Long, Int, Int>, Int>()
						val current = mutableSetOf<Triple<Long, Int, Int>>()
						val before = activity.speechPosition()
						var failed = false
						val screenHeight = activity.window.decorView.height
						val visible = pages.toList().filter { (v, _) ->
							if (!v.isReady || !v.isShown || v.rootView != activity.window.decorView) return@filter false
							if (v.getLocalVisibleRect(Rect())) return@filter true
							if (!webScroll) return@filter false
							val xy = IntArray(2)
							v.getLocationInWindow(xy)
							xy[1] in screenHeight until screenHeight * 2
						}.sortedBy { (v, _) -> IntArray(2).also { v.getLocationInWindow(it) }[1] }
						val seen = mutableSetOf<Band>()
						val speechJobs = mutableListOf<Job>()
						val lines = mutableListOf<Triple<Band, Float, Float>>()
						val preload = mutableListOf<() -> Unit>()

						for ((v, id) in visible) {
							val area = Rect()
							val offscreen = !v.getLocalVisibleRect(area)
							if (offscreen) area.set(0, 0, v.width, minOf(screenHeight, v.height))
							if (area.height() < 12 || pages[v] != id) continue
							val start = v.viewToSourceCoord(area.left.toFloat(), area.top.toFloat()) ?: continue
							val end = v.viewToSourceCoord(area.right.toFloat(), area.bottom.toFloat()) ?: continue
							val width = v.sWidth
							val height = v.sHeight
							if (width < 1 || height < 1) continue
							val step = 1800
							val lastVisible = minOf(height - 1, end.y.toInt()) / step
							val last = if (webScroll && !offscreen) minOf((height - 1) / step, lastVisible + 1) else lastVisible
							for (row in start.y.toInt().coerceAtLeast(0) / step..last) {
								val ahead = offscreen || row > lastVisible
								if (ahead && preload.size >= 2) continue
								val band = Band(id, row, width, height)
								seen.add(band)
								if (attached[band]?.first === v) continue
								if (!translate && !ahead) {
									val xy = IntArray(2)
									v.getLocationInWindow(xy)
									val cutoff = if (webScroll && activity.settings.isComicTtsAutoAdvance && activity.canScrollSpeech()) {
										v.viewToSourceCoord(0f, screenHeight * .72f - xy[1])?.y ?: end.y
									} else end.y
									lines += Triple(band, start.y, minOf(end.y, cutoff))
								}
								if (!translate && cache.get(band) != null) continue
								val top = row * step
								val slice = Rect(0, maxOf(0, top - 180), width, minOf(height, top + step + 180))

								suspend fun processBand() {
									if (pages[v] != id || !v.isShown) return
									try {
										var bubbles = cache.get(band)
										val bandCacheKey = "${band.id}:${band.row}"

										if (bubbles == null) {
											val cachedDisk = if (translate) loadPageBand(v, band, source, target, providerSig) else null
											val image = render(v, slice)
											try {
												if (pages[v] != id) return
												val sx = width.toFloat() / image.width
												val sy = slice.height().toFloat() / image.height

												if (cachedDisk != null) {
													// Rebuild local alpha-masked inpaint patches from cached boxes (zero API cost!).
													bubbles = if (cachedDisk.isEmpty()) emptyList() else withContext(Dispatchers.Default) {
														buildCleanedBubbles(image, cachedDisk, sx, sy, slice.top, bandCacheKey)
													}
													contextMemory.record(bandCacheKey, bubbles.map { it.toDetectedBlock() })
												} else {
													if (!ahead) status = if (vision != null) "Analyzing scene with AI…" else "Reading text…"
													suspend fun onDevice(): List<Bubble> =
														recognizePanel(image, reader ?: extraReader, null, true, sx, sy, slice, top, step)

													suspend fun fromModel(): List<Bubble> {
														val focus = RectF(
															0f,
															((top - slice.top).toFloat() / slice.height()).coerceIn(0f, 1f),
															1f,
															((minOf(height, top + step) - slice.top).toFloat() / slice.height()).coerceIn(0f, 1f),
														)
														val sceneCtx = if (translate) contextMemory.promptContext(excludeBandKey = bandCacheKey) else ""
														val rawDetected = checkNotNull(vision).read(
															image = image,
															source = source,
															target = if (translate) target else null,
															order = if (webScroll) "webtoon" else readingLayout,
															glossary = seriesGlossary,
															focusRegion = focus,
															sceneContext = sceneCtx,
															bandKey = bandCacheKey,
														).filter { block ->
															val cy = slice.top + block.box.centerY * sy
															cy >= top && cy < top + step &&
																!promotion.containsMatchIn(block.text) &&
																!promotion.containsMatchIn(block.original)
														}

														// Validate AI output and run one fast text-only repair pass for any mixed/untranslated/duplicate items.
														val repaired = if (translate && rawDetected.isNotEmpty()) {
															val issues = TranslationValidator.validate(rawDetected, target, seriesGlossary)
															val repairIds = issues.filter {
																it.code == ValidationIssue.IssueCode.EMPTY ||
																	it.code == ValidationIssue.IssueCode.PLACEHOLDER_LEAK ||
																	it.code == ValidationIssue.IssueCode.UNTRANSLATED_SOURCE ||
																	it.code == ValidationIssue.IssueCode.MIXED_SCRIPT ||
																	it.code == ValidationIssue.IssueCode.DUPLICATE_SUSPECT
															}.map { it.index }.distinct()
															if (repairIds.isNotEmpty()) {
																val flagged = repairIds.map { it to rawDetected[it] }
																val fixes = runCatching {
																	vision.repairTranslations(flagged, target, seriesGlossary, sceneCtx, bandCacheKey)
																}.getOrElse { e ->
																	if (e is CancellationException) throw e
																	emptyMap()
																}
																if (fixes.isEmpty()) rawDetected else rawDetected.mapIndexed { i, b ->
																	val fixed = fixes[i] ?: return@mapIndexed b
																	b.copy(text = ArabicTextRules.normalizeOutput(fixed, target))
																}
															} else rawDetected
														} else rawDetected

														if (!translate) {
															return repaired.map { b ->
																Bubble(
																	area = RectF(b.box.left * sx, slice.top + b.box.top * sy, b.box.right * sx, slice.top + b.box.bottom * sy),
																	text = b.text,
																	paper = 0,
																	original = b.original,
																	kind = b.kind,
																	angle = b.angle,
																	speaker = b.speaker,
																	speakerGender = b.speakerGender,
																	listenerGender = b.listenerGender,
																	tone = b.tone,
																)
															}
														}
														return withContext(Dispatchers.Default) {
															buildCleanedBubbles(image, repaired.map { b ->
																Bubble(
																	area = RectF(b.box.left * sx, slice.top + b.box.top * sy, b.box.right * sx, slice.top + b.box.bottom * sy),
																	text = b.text,
																	paper = Color.WHITE,
																	original = b.original,
																	kind = b.kind,
																	angle = b.angle,
																	speaker = b.speaker,
																	speakerGender = b.speakerGender,
																	listenerGender = b.listenerGender,
																	tone = b.tone,
																)
															}, sx, sy, slice.top, bandCacheKey)
														}
													}

													val blocks = when {
														vision == null && !translate -> onDevice()
														vision == null -> recognizePanel(image, reader, extraReader, false, sx, sy, slice, top, step)
														translate -> fromModel()
														else -> {
															val result = visionSlot.withPermit {
																if (speechFallback != null) null else try {
																	// Raised from 4.5s to 9s to handle real mobile latencies safely.
																	withTimeoutOrNull(9000L) { fromModel() }
																		?: throw VisionFailure("AI timed out", retryable = true)
																} catch (e: CancellationException) {
																	throw e
																} catch (e: Exception) {
																	switchToLocal(visionFailureReason(e))
																	null
																}
															}
															if (result.isNullOrEmpty()) onDevice() else result
														}
													}

													val webtoon = readingLayout == "webtoon" || readingLayout == "auto" &&
														(activity.readerMode == ReaderMode.WEBTOON ||
															activity.readerMode == null && height.toFloat() / width.toFloat() >= 2.2f)
													val detected = blocks.filterNot { promotion.containsMatchIn(it.text) }
													val cjkPage = detected.any { item -> item.text.any(::isJapaneseCharacter) }
													val grouped = when {
														vision != null -> detected
														cjkPage -> mergeVerticalColumns(detected)
														else -> mergeNearbyBalloonLines(detected)
													}
													val verticalCjk = detected.any { item ->
														item.text.any(::isJapaneseCharacter) && item.area.height() >= item.area.width() * 1.15f
													}
													val japaneseDirection = when (readingLayout) {
														"rtl" -> true
														"ltr", "webtoon" -> false
														else -> source == "ja" || detected.any { item -> item.text.any { it in '\u3040'..'\u30ff' } } || verticalCjk
													}
													val raw = grouped.sortedWith(
														compareBy<Bubble>({ it.area.top }, {
															when {
																webtoon -> it.area.left
																japaneseDirection -> -it.area.right
																else -> it.area.left
															}
														}),
													)
													if (translate && !ahead) status = when {
														vision != null -> "Translating with AI…"
														webtoon -> "Translating · webtoon order"
														japaneseDirection -> "Translating · right-to-left order"
														else -> "Translating · left-to-right order"
													}
													if (pages[v] != id || !v.isShown) return

													bubbles = if (translate && vision == null && raw.isNotEmpty()) {
														status = "Translating…"
														// Classify OCR blocks BEFORE inpainting so SFX and narration are NOT cleaned as speech balloons!
														val preClassified = raw.map { item ->
															val kindGuess = RegionClassifier.classify(
																originalText = item.text,
																box = PixelBox(item.area.left, item.area.top, item.area.right, item.area.bottom),
																balloonDetected = false,
																isRectangularBox = false,
																imageWidth = width,
															)
															item.copy(kind = kindGuess)
														}
														val cleanedRaw = withContext(Dispatchers.Default) {
															buildCleanedBubbles(image, preClassified, sx, sy, slice.top, bandCacheKey)
														}
														cleanedRaw.chunked(12).flatMap { group ->
															val finalKinds = group.map { item ->
																RegionClassifier.classify(
																	originalText = item.text,
																	box = PixelBox(item.area.left, item.area.top, item.area.right, item.area.bottom),
																	balloonDetected = item.inpaintMode == InpaintMode.BALLOON,
																	isRectangularBox = item.inpaintMode == InpaintMode.RECT_BOX,
																	imageWidth = width,
																)
															}
															val result = StandardTranslator.translateBatch(
																lines = group.map { it.text },
																kinds = finalKinds,
																target = target,
																source = source,
																glossary = seriesGlossary,
																bandKey = bandCacheKey,
															)
															result.detectedLanguage?.let { code ->
																detectedLanguage = NovelTranslationLanguages.nameOf(code)
															}
															group.mapIndexed { i, item ->
																item.copy(
																	original = item.text,
																	text = result.texts[i],
																	kind = finalKinds[i],
																)
															}
														}
													} else raw

													if (pages[v] != id) return
													if (translate) {
														contextMemory.record(bandCacheKey, bubbles.map { it.toDetectedBlock() })
														// Validate before caching: NEVER persist empty, leaked-placeholder, or untranslated garbage!
														val issues = TranslationValidator.validate(bubbles.map { it.toDetectedBlock() }, target, seriesGlossary)
														val hardIssues = issues.count {
															it.code == ValidationIssue.IssueCode.EMPTY ||
																it.code == ValidationIssue.IssueCode.PLACEHOLDER_LEAK ||
																it.code == ValidationIssue.IssueCode.UNTRANSLATED_SOURCE
														}
														val safeToCache = hardIssues == 0 && (target.startsWith("ko") || bubbles.none { ArabicTextRules.containsHangul(it.text) })
														if (safeToCache) savePageBand(v, band, source, target, providerSig, bubbles)
													}
												}
											} finally {
												image.recycle()
											}
										}

										cache.put(band, bubbles)
										val bandIssues = if (translate) {
											TranslationValidator.validate(bubbles.map { it.toDetectedBlock() }, target, seriesGlossary)
												.filter {
													it.code == ValidationIssue.IssueCode.EMPTY ||
														it.code == ValidationIssue.IssueCode.PLACEHOLDER_LEAK ||
														it.code == ValidationIssue.IssueCode.UNTRANSLATED_SOURCE ||
														it.code == ValidationIssue.IssueCode.MIXED_SCRIPT
												}
										} else emptyList()
										failureCounts.remove(band)
										retryAfter.remove(band)
										if (failureCounts.isEmpty() && bandIssues.isEmpty()) hasRetryableFailure = false
										else if (bandIssues.isNotEmpty()) hasRetryableFailure = true

										if (translate && pages[v] == id && v.isShown) {
											val layer = Letters(v, id, bubbles, target)
											layer.setBounds(0, 0, v.width, v.height)
											v.overlay.add(layer)
											attached.remove(band)?.let { (old, d) -> old.overlay.remove(d); layers.remove(old to d) }
											attached[band] = v to layer
											layers.add(v to layer)
											if (!ahead) {
												// Honest status: never declare full success when bubbles failed validation!
												status = when {
													bubbles.isEmpty() -> "No text in this panel"
													bandIssues.isNotEmpty() && vision != null ->
														"AI · ${bandIssues.size} bubble(s) need review"
													bandIssues.isNotEmpty() ->
														"Standard · ${bandIssues.size} bubble(s) incomplete"
													vision != null -> "AI translated · ${vision.modelId}"
													else -> "Translated · Standard fallback"
												}
											}
										}
									} catch (e: CancellationException) {
										throw e
									} catch (e: Exception) {
										if (translate) {
											val count = (failureCounts[band] ?: 0) + 1
											failureCounts[band] = count
											val retryable = if (vision != null) isRetryableVisionFailure(e) else true
											val reason = if (vision != null) visionFailureReason(e) else "Translation error"
											org.koitharu.kotatsu.reader.ui.translation.TranslationDiagnostics.log(
												org.koitharu.kotatsu.reader.ui.translation.TranslationDiagnostics.Level.ERROR,
												stage = "band",
												provider = if (vision != null) vision.modelId else "google-unofficial",
												band = "${band.id}:${band.row}",
												message = "$reason (attempt $count)",
											)
											if (retryable && count <= MAX_AUTO_RETRIES) {
												val backoffMs = when (count) {
													1 -> 2_500L
													2 -> 6_000L
													else -> 14_000L
												}
												retryAfter[band] = SystemClock.elapsedRealtime() + backoffMs
												hasRetryableFailure = true
												status = "$reason · retrying ($count/$MAX_AUTO_RETRIES)…"
											} else {
												// Pause auto-retry after bounded attempts (NEVER permanent Long.MAX_VALUE lockout!).
												retryAfter[band] = SystemClock.elapsedRealtime() + 60_000L
												hasRetryableFailure = true
												status = "$reason. Tap Retry or switch mode."
											}
											return
										}
										status = "Could not read this panel. Check the script or connection."
										if (!ahead) failed = true
									}
								}

								val prior = running[band]?.takeIf { it.isActive }
								if (prior != null) {
									if (!translate && !ahead) speechJobs.add(prior)
								} else if (SystemClock.elapsedRealtime() >= (retryAfter[band] ?: 0L)) {
									if (ahead) {
										preload.add {
											running[band] = launch {
												lookAhead.withPermit { parallel.withPermit { processBand() } }
											}
										}
									} else {
										val task = launch { parallel.withPermit { processBand() } }
										running[band] = task
										if (!translate) speechJobs.add(task)
									}
								}
							}
						}

						preload.forEach { it() }
						for (key in running.keys.toList()) {
							if (key !in seen) running.remove(key)?.cancel()
							else if (running[key]?.isCompleted == true) running.remove(key)
						}
						for (key in attached.keys.toList()) {
							if (key !in seen) {
								attached.remove(key)?.let { (v, d) -> v.overlay.remove(d); layers.remove(v to d) }
							}
						}
						if (translate) {
							retryAfter.keys.retainAll(seen)
							failureCounts.keys.retainAll(seen)
							delay(if (webScroll) 110 else 220)
							continue
						}

						while (speechJobs.any { !it.isCompleted } && before == activity.speechPosition()) delay(40)
						if (before == null || before != activity.speechPosition() || lines.isEmpty()) continue
						for ((band, startY, endY) in lines) {
							val bubbles = cache.get(band) ?: continue
							for ((index, bubble) in bubbles.withIndex()) {
								if (bubble.area.centerY() !in startY..endY) continue
								val key = Triple(band.id, band.row, index)
								if (current.add(key) && key !in read) {
									lineOffsets[key] = words.sumOf { it.length + 1 }
									words.add(bubble.text)
								}
							}
						}
						if (words.isEmpty() && (failed || lines.any { cache.get(it.first) == null })) {
							delay(500)
							continue
						}
						val started = SystemClock.elapsedRealtime()
						listening = true
						status = if (words.isEmpty()) "Viewing scene" else speechFallback?.let { "$it · Reading on device" } ?: "Reading aloud…"
						batch++
						activity.openPageSpeech(words.joinToString("\n"), target, batch, resume = !wasPaused)
						wasPaused = false
						var retries = 0
						var lastIndex = -1
						var lastProgress = SystemClock.elapsedRealtime()
						while (activity.tts.isAttached && activity.tts.completedBatch != batch &&
							before == activity.speechPosition()
						) {
							delay(80)
							val now = SystemClock.elapsedRealtime()
							val tts = activity.tts
							val position = tts.position.value
							if (tts.pausedByUser || (position?.index ?: -1) != lastIndex || tts.lastSpeechProgress > lastProgress) {
								lastIndex = position?.index ?: -1
								lastProgress = now
							}
							if (!tts.pausedByUser && tts.completedBatch != batch && before == activity.speechPosition() &&
								(tts.failedBatch == batch || now - lastProgress > 45000)
							) {
								if (retries++ < 2) {
									tts.recoverSpeech()
									lastProgress = now
								} else {
									status = "Speech stopped. Tap Play to retry or scroll to the next panel."
									tts.pause()
									retries = 0
								}
							}
						}
						if (!activity.tts.isAttached) break
						if (before != activity.speechPosition()) {
							wasPaused = activity.tts.pausedByUser
							val spoken = activity.tts.position.value?.takeIf { it.chapter == batch }?.start ?: 0
							read = if (activity.tts.completedBatch == batch) current else {
								current.filterTo(mutableSetOf()) { it in read || (lineOffsets[it] ?: Int.MAX_VALUE) < spoken }
							}
							if (activity.tts.completedBatch != batch) activity.tts.pause()
							continue
						}
						read = current
						val dwell = if (webScroll) 4300L else 5400L
						val until = maxOf(started + dwell, SystemClock.elapsedRealtime() + 900L)
						while (before == activity.speechPosition() && SystemClock.elapsedRealtime() < until) delay(100)
						if (before != activity.speechPosition()) continue
						if (!activity.tts.isAttached) break
						if (activity.tts.completedBatch != batch) continue
						var attempts = 0
						while (before == activity.speechPosition() && activity.tts.isAttached &&
							activity.tts.completedBatch == batch
						) {
							if (!activity.settings.isComicTtsAutoAdvance) {
								status = "Scroll or turn the page to continue"
								delay(100)
								continue
							}
							if (activity.speechReady() && (attempts < 2 || webScroll && activity.canScrollSpeech())) {
								activity.advanceSpeech()
								attempts++
							}
							delay(if (attempts < 2) 120 else 450)
						}
						if (!activity.tts.isAttached) break
						settled()
						if (before.first != activity.speechChapter() && activity.tts.consumeSleepAtChapterEnd()) break
					} while (isActive)
				} finally {
					reader?.close()
					extraReader?.close()
				}
				if (!translate) clear()
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				clear()
				status = "Check the selected script, voice or translation connection."
			}
		}
	}

	private fun Bubble.toDetectedBlock() = DetectedBlock(
		box = PixelBox(area.left, area.top, area.right, area.bottom),
		text = text,
		original = original,
		kind = kind,
		angle = angle,
		speaker = speaker,
		speakerGender = speakerGender,
		listenerGender = listenerGender,
		tone = tone,
	)

	/**
	 * Runs the real pixel-level [ComicInpainter] on each detected region inside the decoded band
	 * [image], creating compact alpha-masked cleaned patch bitmaps stored in [patchBitmaps].
	 */
	private fun buildCleanedBubbles(
		image: Bitmap,
		input: List<Bubble>,
		sx: Float,
		sy: Float,
		sliceTop: Int,
		bandKey: String,
	): List<Bubble> {
		val imgW = image.width
		val imgH = image.height
		val srcPixels = IntArray(imgW * imgH)
		image.getPixels(srcPixels, 0, imgW, 0, 0, imgW, imgH)

		return input.mapIndexed { idx, bubble ->
			val localBox = PixelBox(
				left = (bubble.area.left / sx).coerceIn(0f, imgW.toFloat()),
				top = ((bubble.area.top - sliceTop) / sy).coerceIn(0f, imgH.toFloat()),
				right = (bubble.area.right / sx).coerceIn(0f, imgW.toFloat()),
				bottom = ((bubble.area.bottom - sliceTop) / sy).coerceIn(0f, imgH.toFloat()),
			)
			if (localBox.isEmpty || localBox.width < 4f || localBox.height < 4f) return@mapIndexed bubble

			val padX = when {
				bubble.kind.isBalloon -> max(8, (localBox.width * 0.14f).toInt())
				bubble.kind.isBoxed -> max(6, (localBox.width * 0.08f).toInt())
				else -> max(4, (localBox.width * 0.06f).toInt())
			}
			val padY = when {
				bubble.kind.isBalloon -> max(8, (localBox.height * 0.14f).toInt())
				bubble.kind.isBoxed -> max(6, (localBox.height * 0.08f).toInt())
				else -> max(4, (localBox.height * 0.06f).toInt())
			}

			val cx0 = (localBox.left.toInt() - padX).coerceIn(0, imgW - 1)
			val cy0 = (localBox.top.toInt() - padY).coerceIn(0, imgH - 1)
			val cx1 = (localBox.right.toInt() + padX).coerceIn(cx0 + 1, imgW)
			val cy1 = (localBox.bottom.toInt() + padY).coerceIn(cy0 + 1, imgH)
			val cropW = cx1 - cx0
			val cropH = cy1 - cy0
			if (cropW < 4 || cropH < 4) return@mapIndexed bubble

			// Copy crop, downscaling extreme full-width SFX patches so inpainting stays snappy on mobile CPUs.
			val fullCrop = IntArray(cropW * cropH)
			for (row in 0 until cropH) {
				System.arraycopy(srcPixels, (cy0 + row) * imgW + cx0, fullCrop, row * cropW, cropW)
			}
			val maxCropDim = max(cropW, cropH)
			val workScale = if (maxCropDim > MAX_INPAINT_WORK_EDGE) MAX_INPAINT_WORK_EDGE.toFloat() / maxCropDim else 1f
			val workW = (cropW * workScale).toInt().coerceAtLeast(4)
			val workH = (cropH * workScale).toInt().coerceAtLeast(4)
			val workCrop = if (workScale < 1f) downscaleArgb(fullCrop, cropW, cropH, workW, workH) else fullCrop

			val bx0 = ((localBox.left - cx0) * workScale).toInt().coerceIn(0, workW - 1)
			val by0 = ((localBox.top - cy0) * workScale).toInt().coerceIn(0, workH - 1)
			val bx1 = ((localBox.right - cx0) * workScale).toInt().coerceIn(bx0 + 1, workW)
			val by1 = ((localBox.bottom - cy0) * workScale).toInt().coerceIn(by0 + 1, workH)

			val cleaned = ComicInpainter.cleanCrop(workCrop, workW, workH, bx0, by0, bx1, by1, bubble.kind)
			val patchRect = RectF(cx0 * sx, sliceTop + cy0 * sy, cx1 * sx, sliceTop + cy1 * sy)

			val hasOpaquePixels = cleaned.mode != InpaintMode.TRANSLUCENT_BACKDROP &&
				cleaned.pixels.any { (it ushr 24) > 0 }
			val pKey = if (hasOpaquePixels) {
				val key = "$bandKey:$idx:${System.identityHashCode(bubble)}"
				val bmp = Bitmap.createBitmap(cleaned.pixels, cleaned.width, cleaned.height, Bitmap.Config.ARGB_8888)
				patchBitmaps.put(key, bmp)
				key
			} else null

			bubble.copy(
				paper = cleaned.backgroundColor,
				ink = cleaned.inkColor,
				outline = cleaned.outlineColor,
				inpaintMode = cleaned.mode,
				shape = cleaned.shape,
				patchRect = if (pKey != null) patchRect else null,
				patchKey = pKey,
			)
		}
	}

	private fun downscaleArgb(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int): IntArray {
		val dst = IntArray(dw * dh)
		for (y in 0 until dh) {
			val sy = (y * sh / dh).coerceIn(0, sh - 1)
			val srcRow = sy * sw
			val dstRow = y * dw
			for (x in 0 until dw) {
				val sx = (x * sw / dw).coerceIn(0, sw - 1)
				dst[dstRow + x] = src[srcRow + sx]
			}
		}
		return dst
	}

	@Suppress("DEPRECATION")
	private suspend fun render(v: SubsamplingScaleImageView, slice: Rect): Bitmap {
		val source = images[v] ?: error("Page not loaded")
		return withContext(Dispatchers.IO) {
			val region = Rect(slice)
			source.crop?.let { region.offset(it.left, it.top) }
			activity.contentResolver.openInputStream(source.uri)!!.use { stream ->
				val decoder = BitmapRegionDecoder.newInstance(stream, false) ?: error("Unsupported page")
				try {
					check(region.intersect(0, 0, decoder.width, decoder.height))
					val config = BitmapFactory.Options()
					while (region.width() / config.inSampleSize.coerceAtLeast(1) > 1800) {
						config.inSampleSize = config.inSampleSize.coerceAtLeast(1) * 2
					}
					decoder.decodeRegion(region, config) ?: error("Empty region")
				} finally {
					decoder.recycle()
				}
			}
		}
	}

	private fun cacheFile(view: SubsamplingScaleImageView, band: Band, source: String, target: String, providerSig: String): File {
		val uri = images[view]?.uri?.toString().orEmpty()
		val key = "$CACHE_VERSION|$providerSig|$glossarySignature|$readingLayout|$uri|${band.id}|${band.row}|$source|$target"
		val name = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
		val folder = File(activity.cacheDir, "reader-lettering").apply { mkdirs() }
		return File(folder, "$name.json")
	}

	private suspend fun savePageBand(
		view: SubsamplingScaleImageView,
		band: Band,
		source: String,
		target: String,
		providerSig: String,
		bubbles: List<Bubble>,
	) = withContext(Dispatchers.IO) {
		val file = cacheFile(view, band, source, target, providerSig)
		val json = JSONArray()
		bubbles.forEach { b ->
			json.put(
				JSONObject()
					.put("l", b.area.left)
					.put("t", b.area.top)
					.put("r", b.area.right)
					.put("b", b.area.bottom)
					.put("text", b.text)
					.put("orig", b.original)
					.put("kind", b.kind.wireName)
					.put("angle", b.angle)
					.put("paper", b.paper)
					.put("ink", b.ink)
					.put("outline", b.outline)
					.put("mode", b.inpaintMode.wireName)
					.put("spk", b.speaker)
					.put("spkG", b.speakerGender)
					.put("lisG", b.listenerGender)
					.put("tone", b.tone),
			)
		}
		file.writeText(json.toString())
		val folder = file.parentFile ?: return@withContext
		val all = folder.listFiles()?.filter { it.extension == "json" }.orEmpty()
		all.sortedBy { it.lastModified() }.take((all.size - 220).coerceAtLeast(0)).forEach { it.delete() }
	}

	private suspend fun loadPageBand(
		view: SubsamplingScaleImageView,
		band: Band,
		source: String,
		target: String,
		providerSig: String,
	): List<Bubble>? = withContext(Dispatchers.IO) {
		val file = cacheFile(view, band, source, target, providerSig)
		if (!file.isFile) return@withContext null
		runCatching {
			val json = JSONArray(file.readText())
			(0 until json.length()).map { i ->
				val item = json.getJSONObject(i)
				Bubble(
					area = RectF(
						item.getDouble("l").toFloat(),
						item.getDouble("t").toFloat(),
						item.getDouble("r").toFloat(),
						item.getDouble("b").toFloat(),
					),
					text = item.getString("text"),
					original = item.optString("orig"),
					kind = TextKind.fromWire(item.optString("kind")),
					angle = item.optDouble("angle", 0.0).toFloat(),
					paper = item.optInt("paper", Color.WHITE),
					ink = item.optInt("ink", Color.BLACK),
					outline = item.optInt("outline", Color.TRANSPARENT),
					inpaintMode = InpaintMode.fromWire(item.optString("mode")),
					speaker = item.optString("spk"),
					speakerGender = item.optString("spkG", "unknown").ifBlank { "unknown" },
					listenerGender = item.optString("lisG", "unknown").ifBlank { "unknown" },
					tone = item.optString("tone"),
				)
			}
		}.getOrNull()
	}

	/**
	 * Groups vertically stacked English/Latin/Korean OCR blocks that belong to the same speech balloon
	 * (ML Kit frequently splits multi-line balloon sentences into separate textBlocks).
	 * Never merges blocks that look like standalone SFX or have wide horizontal separation.
	 */
	private fun mergeNearbyBalloonLines(input: List<Bubble>): List<Bubble> {
		if (input.size < 2) return input
		val sorted = input.sortedWith(compareBy({ it.area.top }, { it.area.left }))
		val used = BooleanArray(sorted.size)
		val merged = ArrayList<Bubble>(sorted.size)

		for (i in sorted.indices) {
			if (used[i]) continue
			val seed = sorted[i]
			val seedIsSfx = org.koitharu.kotatsu.reader.ui.translation.SfxDictionary.looksLikeSfx(seed.text)
			if (seedIsSfx) {
				used[i] = true
				merged += seed
				continue
			}
			val group = mutableListOf(seed)
			used[i] = true
			var combinedBounds = RectF(seed.area)
			var changed: Boolean
			do {
				changed = false
				val avgLineH = group.map { it.area.height() }.average().toFloat().coerceAtLeast(8f)
				for (j in sorted.indices) {
					if (used[j]) continue
					val cand = sorted[j]
					if (org.koitharu.kotatsu.reader.ui.translation.SfxDictionary.looksLikeSfx(cand.text)) continue
					val vGap = cand.area.top - combinedBounds.bottom
					val vOverlap = minOf(cand.area.bottom, combinedBounds.bottom) - maxOf(cand.area.top, combinedBounds.top)
					val closeVertically = vGap in (-avgLineH * 0.4f)..(avgLineH * 0.65f) || vOverlap > 0f
					val hOverlap = (minOf(cand.area.right, combinedBounds.right) - maxOf(cand.area.left, combinedBounds.left)).coerceAtLeast(0f)
					val minW = minOf(cand.area.width(), combinedBounds.width()).coerceAtLeast(1f)
					val centeredAligned = kotlin.math.abs(cand.area.centerX() - combinedBounds.centerX()) <= maxOf(cand.area.width(), combinedBounds.width()) * 0.36f
					val similarHeight = maxOf(cand.area.height(), avgLineH) <= minOf(cand.area.height(), avgLineH) * 2.4f
					if (closeVertically && similarHeight && (hOverlap / minW >= 0.45f || centeredAligned)) {
						group += cand
						combinedBounds.union(cand.area)
						used[j] = true
						changed = true
					}
				}
			} while (changed)

			if (group.size == 1) {
				merged += seed
			} else {
				val ordered = group.sortedWith(compareBy({ it.area.top }, { it.area.left }))
				val joinedText = ordered.joinToString(" ") { it.text.trim() }
				merged += seed.copy(area = combinedBounds, text = joinedText)
			}
		}
		return merged
	}

	private fun recognizer(source: String) = when (source) {
		"ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
		"ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
		"zh", "zh-TW" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
		else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
	}

	private fun isJapaneseCharacter(char: Char): Boolean =
		char in '\u3040'..'\u30ff' || char in '\u3400'..'\u9fff'

	/** Merge vertically set CJK columns so one Japanese speech balloon becomes one translation. */
	private fun mergeVerticalColumns(input: List<Bubble>): List<Bubble> {
		val candidates = input.indices.filter { index ->
			val box = input[index].area
			box.height() >= box.width() * 1.15f && input[index].text.any(::isJapaneseCharacter)
		}
		if (candidates.size < 2) return input
		val remaining = candidates.toMutableSet()
		val merged = mutableListOf<Bubble>()
		while (remaining.isNotEmpty()) {
			val first = remaining.minBy { input[it].area.left }
			remaining.remove(first)
			val group = mutableListOf(first)
			var changed: Boolean
			do {
				changed = false
				val current = group.map { input[it] }
				val next = remaining.firstOrNull { candidate ->
					val b = input[candidate].area
					current.any { item ->
						val a = item.area
						val overlap = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0f)
						val verticalMatch = overlap / minOf(a.height(), b.height()).coerceAtLeast(1f) >= .52f
						val gap = maxOf(0f, maxOf(a.left, b.left) - minOf(a.right, b.right))
						val closeColumns = gap <= maxOf(a.width(), b.width()) * 1.65f
						verticalMatch && closeColumns
					}
				}
				if (next != null) { group += next; remaining -= next; changed = true }
			} while (changed)
			if (group.size < 2) continue
			val columns = group.map { input[it] }.sortedByDescending { it.area.centerX() }
			val bounds = RectF(columns.first().area)
			columns.drop(1).forEach { bounds.union(it.area) }
			val text = columns.joinToString("") { it.text.replace(Regex("\\s+"), "") }
			merged += columns.first().copy(area = bounds, text = text)
		}
		val mergedIndices = candidates.filter { index ->
			merged.any { group -> group.area.contains(input[index].area.centerX(), input[index].area.centerY()) }
		}.toSet()
		return input.filterIndexed { index, _ -> index !in mergedIndices } + merged
	}

	private suspend fun recognizePanel(
		image: Bitmap,
		local: com.google.mlkit.vision.text.TextRecognizer?,
		supplement: com.google.mlkit.vision.text.TextRecognizer?,
		speech: Boolean,
		sx: Float,
		sy: Float,
		slice: Rect,
		top: Int,
		step: Int,
	): List<Bubble> {
		val results = mutableListOf<Bubble>()
		fun add(rect: RectF, text: String) {
			if (text.none(Char::isLetter) || promotion.containsMatchIn(text)) return
			val box = RectF(rect.left * sx, slice.top + rect.top * sy, rect.right * sx, slice.top + rect.bottom * sy)
			if (box.centerY() < top || box.centerY() >= top + step) return
			if (results.any { old ->
					val overlap = RectF(old.area)
					overlap.intersect(box) && overlap.width() * overlap.height() >
						.44f * minOf(box.width() * box.height(), old.area.width() * old.area.height())
				}
			) return
			results.add(Bubble(area = box, text = text, paper = if (speech) 0 else Color.WHITE))
		}
		suspend fun scan(engine: com.google.mlkit.vision.text.TextRecognizer, angle: Float) {
			val matrix = Matrix().apply { setRotate(angle) }
			val bounds = RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())
			matrix.mapRect(bounds)
			matrix.postTranslate(-bounds.left, -bounds.top)
			val inverse = Matrix()
			matrix.invert(inverse)
			val input = if (angle == 0f) image else withContext(Dispatchers.Default) {
				Bitmap.createBitmap(image, 0, 0, image.width, image.height, Matrix().apply { setRotate(angle) }, true)
			}
			try {
				val task = CompletableDeferred<com.google.mlkit.vision.text.Text>()
				engine.process(InputImage.fromBitmap(input, 0))
					.addOnSuccessListener { task.complete(it) }
					.addOnFailureListener { task.completeExceptionally(it) }
					.addOnCanceledListener { task.completeExceptionally(IllegalStateException("OCR interrupted")) }
				val recognized = withContext(NonCancellable) { task.await() }
				currentCoroutineContext().ensureActive()
				for (block in recognized.textBlocks) {
					val rect = RectF(block.boundingBox ?: continue)
					inverse.mapRect(rect)
					if (!rect.intersect(0f, 0f, image.width.toFloat(), image.height.toFloat())) continue
					val words = block.lines.joinToString(if (script == "ja" || script.startsWith("zh")) "" else " ") { it.text.trim() }
					if (angle == 0f || words.count(Char::isLetter) >= 3) add(rect, words)
				}
			} finally {
				if (input !== image) input.recycle()
			}
		}
		val engine = local ?: supplement
		if (engine != null) {
			try {
				scan(engine, 0f)
				if (speech && results.size <= 3) {
					scan(engine, 14f)
					if (results.isEmpty()) scan(engine, -14f)
				}
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				if (local != null && results.isEmpty()) throw e
			}
		}
		val confident = if (speech) results.any { it.text.count(Char::isLetter) >= 3 }
		else results.any { ArabicTextRules.containsHangul(it.text) }
		if (local == null && !confident) {
			val fallback = try {
				withTimeoutOrNull(4500L) { PageLens.read(image) }.orEmpty()
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				emptyList()
			}
			if (fallback.isNotEmpty()) {
				val initial = results.toList()
				results.clear()
				fallback.forEach { add(it.bounds, it.text) }
				for (item in initial) if (results.none { RectF.intersects(it.area, item.area) }) results.add(item)
			}
		}
		return results
	}

	private data class RenderItem(
		val plan: ComicTypesetter.TypesetPlan,
		val patchKey: String?,
		val patchRect: RectF?,
	)

	private inner class Letters(
		val view: SubsamplingScaleImageView,
		val page: Long,
		val labels: List<Bubble>,
		val targetLanguage: String,
	) : Drawable() {
		private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
		private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

		private var items = emptyList<RenderItem>()
		private var lastWidth = 0

		private fun typeset(): List<RenderItem> {
			val pageWidth = view.width.toFloat()
			val scale = pageWidth / view.sWidth
			val pageHeight = view.sHeight * scale
			val unit = minOf(view.resources.displayMetrics.density, pageWidth / 320f)
			val result = ArrayList<RenderItem>(labels.size)

			for (b in labels) {
				if (b.text.isBlank()) continue
				val area = RectF(
					(b.area.left * scale).coerceIn(0f, pageWidth),
					(b.area.top * scale).coerceIn(0f, pageHeight),
					(b.area.right * scale).coerceIn(0f, pageWidth),
					(b.area.bottom * scale).coerceIn(0f, pageHeight),
				)
				val plan = ComicTypesetter.layoutRegion(
					context = view.context,
					text = b.text,
					kind = b.kind,
					targetLanguage = targetLanguage,
					area = area,
					paperColor = b.paper,
					inkColor = b.ink,
					outlineColor = b.outline,
					angle = b.angle,
					mode = b.inpaintMode,
					shape = b.shape,
					unit = unit,
				) ?: continue
				val scaledPatch = b.patchRect?.let { r ->
					RectF(
						(r.left * scale).coerceIn(0f, pageWidth),
						(r.top * scale).coerceIn(0f, pageHeight),
						(r.right * scale).coerceIn(0f, pageWidth),
						(r.bottom * scale).coerceIn(0f, pageHeight),
					)
				}
				result += RenderItem(plan, b.patchKey, scaledPatch)
			}
			return result
		}

		override fun draw(canvas: Canvas) {
			if (!view.isReady || pages[view] != page || view.width <= 0 || view.sWidth <= 0) return
			val origin = view.sourceToViewCoord(0f, 0f) ?: return
			val end = view.sourceToViewCoord(view.sWidth.toFloat(), 0f) ?: return
			if (lastWidth != view.width) {
				items = typeset()
				lastWidth = view.width
			}
			val zoom = (end.x - origin.x) / view.width
			canvas.save()
			canvas.translate(origin.x, origin.y)
			canvas.scale(zoom, zoom)

			// Pass 1: Composite alpha-masked cleaned/inpainted patches (preserves curved borders & art!).
			for (item in items) {
				val key = item.patchKey ?: continue
				val rect = item.patchRect ?: continue
				val bmp = patchBitmaps.get(key) ?: continue
				if (!bmp.isRecycled) {
					canvas.drawBitmap(bmp, null, rect, bitmapPaint)
				}
			}

			// Pass 2: Draw shaped RTL/Arabic text, outlined SFX, and rotated signs on top.
			for (item in items) {
				ComicTypesetter.drawPlan(canvas, item.plan, pillPaint)
			}
			canvas.restore()
		}

		override fun setAlpha(alpha: Int) = Unit
		override fun setColorFilter(filter: ColorFilter?) = Unit
		@Deprecated("Deprecated in Java")
		override fun getOpacity() = PixelFormat.TRANSLUCENT
	}
}
