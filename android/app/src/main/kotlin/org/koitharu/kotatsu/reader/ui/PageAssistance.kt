package org.koitharu.kotatsu.reader.ui

import android.graphics.*
import android.graphics.drawable.Drawable
import android.text.StaticLayout
import android.text.TextPaint
import androidx.compose.runtime.*
import androidx.lifecycle.lifecycleScope
import com.davemorrissey.labs.subscaleview.SubsamplingScaleImageView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.koitharu.kotatsu.core.prefs.ReaderMode
import java.util.Locale
import java.util.WeakHashMap
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withPermit
import org.koitharu.kotatsu.parsers.util.await
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject

internal class PageAssistance(private val activity: ReaderActivity) {
    companion object {
        private val pages = WeakHashMap<SubsamplingScaleImageView, Long>()
        private val client by lazy { OkHttpClient() }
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
    private data class Bubble(val area: RectF, val text: String, val paper: Int)
    private val prefs = activity.getSharedPreferences("reader_languages", 0)
    var active by mutableStateOf(false)
    var translating by mutableStateOf(false)
    var status by mutableStateOf<String?>(null)
    var detectedLanguage by mutableStateOf<String?>(null)
    var script = prefs.getString("script", "auto") ?: "auto"
    var language = prefs.getString("language", "en") ?: "en"
    var readingLayout = prefs.getString("layout", "auto") ?: "auto"
    private var job: Job? = null
    private var listening = false
    private var glossarySignature = ""
    private val layers = mutableListOf<Pair<SubsamplingScaleImageView, Drawable>>()

    fun clear() {
        job?.cancel()
        job = null
        if (listening) activity.closePageSpeech()
        listening = false
        layers.forEach { (v, d) -> v.overlay.remove(d) }
        layers.clear()
        status = null
        detectedLanguage = null
        active = false
        translating = false
    }

    private val promotion = Regex(
        """(?i)\b(?:https?://|www\.|discord\s*\.\s*gg|[\w-]+\.(?:com|net|org|xyz|io|gg|me|to)\b|(?:join|visit) (?:our |us on )?discord|follow us on|support us on|download (?:our|the) app|read (?:more|ahead|early chapters|the latest chapters) (?:on|at)|scan (?:the |this )?qr code|paid advertisement|sponsored by)"""
    )
    fun configured(t: Boolean) = prefs.contains("script_$t")
    fun savedScript(t: Boolean) = prefs.getString("script_$t", prefs.getString("script","auto")) ?: "auto"
    fun savedLanguage(t: Boolean) = prefs.getString("language_$t", prefs.getString("language","en")) ?: "en"
    fun savedLayout(t: Boolean) = prefs.getString("layout_$t", prefs.getString("layout","auto")) ?: "auto"
    fun startSaved(t: Boolean) = run(savedScript(t), savedLanguage(t), t, savedLayout(t))

    fun run(source: String, target: String, translate: Boolean, layout: String = readingLayout) {
        clear()
        script = source
        language = target
        readingLayout = layout
        prefs.edit().putString("script_$translate", source).putString("language_$translate", target).putString("layout_$translate", layout).apply()
        translating = translate
        active = true
        status = "Reading text…"
        val seriesGlossary = if (translate) activity.pageTranslationGlossary() else null
        glossarySignature = if (translate) activity.pageTranslationGlossarySignature() else ""
        job = activity.lifecycleScope.launch {
            try {
                val vision = ReaderVision.load(activity, translate)
                var speechFallback: String? = null
                val visionSlot = kotlinx.coroutines.sync.Semaphore(1)
                fun switchToLocal(reason: String) {
                    if (speechFallback != null) return
                    speechFallback = reason
                    android.widget.Toast.makeText(activity, "$reason. Reading on device.", android.widget.Toast.LENGTH_LONG).show()
                }
                val localOcr = source != "auto" && source.substringBefore('-') in setOf("en", "es", "fr", "de", "it", "pt", "nl", "tr", "id", "ms", "vi", "pl", "ro", "sv", "cs", "da", "fi", "no", "hu", "hr", "sk", "sl", "et", "lv", "lt", "mt", "is", "sq", "sw", "uz", "az", "ca", "eu", "gl", "af", "zu", "cy", "ga", "mi", "sq", "ja", "zh", "ko", "hi")
                val reader = if (localOcr) recognizer(source.substringBefore('-')) else null
                val extraReader = when {
                    localOcr -> null
                    !translate -> recognizer((if (source == "auto") target else source).substringBefore('-'))
                    source != "auto" -> null
                    translate && activity.speechWebtoon -> recognizer("ko")
                    else -> null
                }
                val cache = android.util.LruCache<Band, List<Bubble>>(24)
                val attached = mutableMapOf<Band, Pair<SubsamplingScaleImageView, Drawable>>()
                var read = emptySet<Triple<Long,Int,Int>>()
                var batch = 0
                var wasPaused = false
                val webScroll = activity.speechWebtoon
                val parallel = kotlinx.coroutines.sync.Semaphore(3)
                val running = mutableMapOf<Band, Job>()
                val lookAhead = kotlinx.coroutines.sync.Semaphore(1)
                val retryAfter = mutableMapOf<Band, Long>()
                suspend fun settled() {
                    do {
                        val position = activity.speechPosition()
                        delay(145)
                    } while (!activity.speechReady() || position == null || position != activity.speechPosition())
                }
                try {
                    do {
                        if (!translate) settled()
                        val words = mutableListOf<String>()
                        val lineOffsets = mutableMapOf<Triple<Long, Int, Int>, Int>()
                        val current = mutableSetOf<Triple<Long,Int,Int>>()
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
                            for (row in start.y.toInt().coerceAtLeast(0)/step..last) {
                                val ahead = offscreen || row > lastVisible
                                if (ahead && preload.size >= 3) continue
                                val band = Band(id, row, width, height)
                                seen.add(band)
                                if (attached[band]?.first === v) continue
                                if (!translate && !ahead) {
                                    val xy = IntArray(2)
                                    v.getLocationInWindow(xy)
                                    val cutoff = if (webScroll && activity.settings.isComicTtsAutoAdvance && activity.canScrollSpeech())
                                        v.viewToSourceCoord(0f, screenHeight * .72f - xy[1])?.y ?: end.y else end.y
                                    lines += Triple(band, start.y, minOf(end.y, cutoff))
                                }
                                if (!translate && cache.get(band) != null) continue
                                val top = row * step
                                val slice = Rect(0, maxOf(0, top - 180), width, minOf(height, top + step + 180))
                                suspend fun processBand() {
                                    if (pages[v] != id || !v.isShown) return
                                    try {
                                        var bubbles = cache.get(band) ?: if (translate && vision == null) loadPageBand(v, band, source, target) else null
                                        if (bubbles == null) {
                                            status = "Reading text…"
                                            val image = render(v, slice)
                                            if (pages[v] != id) { image.recycle(); return }
                                            val sx = width.toFloat() / image.width
                                            val sy = slice.height().toFloat() / image.height
                                            val blocks = try {
                                                suspend fun onDevice(): List<Bubble> =
                                                    recognizePanel(image, reader ?: extraReader, null, true, sx, sy, slice, top, step)
                                                suspend fun fromModel(): List<Bubble> =
                                                    checkNotNull(vision).read(
                                                        image, source, if (translate) target else null,
                                                        if (webScroll) "webtoon" else readingLayout,
                                                        seriesGlossary,
                                                        RectF(
                                                            0f,
                                                            ((top - slice.top).toFloat() / slice.height()).coerceIn(0f, 1f),
                                                            1f,
                                                            ((minOf(height, top + step) - slice.top).toFloat() / slice.height()).coerceIn(0f, 1f),
                                                        ),
                                                    )
                                                        .mapNotNull { (rect, text) ->
                                                            val cy = slice.top + rect.centerY() * sy
                                                            if (cy < top || cy >= top + step) return@mapNotNull null
                                                            Bubble(RectF(rect.left*sx, slice.top + rect.top*sy, rect.right*sx, slice.top + rect.bottom*sy),
                                                                text, if (!translate) 0 else surround(image, Rect(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())))
                                                        }
                                                when {
                                                    vision == null && !translate -> onDevice()
                                                    vision == null -> recognizePanel(image, reader, extraReader, false, sx, sy, slice, top, step)
                                                    translate -> fromModel()
                                                    else -> {
                                                        val result = visionSlot.withPermit {
                                                            if (speechFallback != null) null else try {
                                                                withTimeoutOrNull(4500L) { fromModel() }
                                                                    ?: throw VisionFailure("AI timed out")
                                                            } catch (e: CancellationException) { throw e }
                                                            catch (e: Exception) {
                                                                switchToLocal(visionFailureReason(e))
                                                                null
                                                            }
                                                        }
                                                        if (result.isNullOrEmpty()) onDevice() else result
                                                    }
                                                }
                                            } finally { image.recycle() }
                                            // Lens can report each vertical Japanese/Chinese line as a separate
                                            // paragraph. Join adjacent columns into one speech balloon in the
                                            // traditional right-to-left order before translating it.
                                            val webtoon = readingLayout == "webtoon" || readingLayout == "auto" &&
                                                (activity.readerMode == ReaderMode.WEBTOON ||
                                                    activity.readerMode == null && height.toFloat() / width.toFloat() >= 2.2f)
                                            val detected = blocks.filterNot { promotion.containsMatchIn(it.text) }
                                            val cjkPage = detected.any { item -> item.text.any(::isJapaneseCharacter) }
                                            val grouped = if (cjkPage) mergeVerticalColumns(detected) else detected
                                            val verticalCjk = detected.any { item ->
                                                item.text.any(::isJapaneseCharacter) && item.area.height() >= item.area.width() * 1.15f
                                            }
                                            val japaneseDirection = when (readingLayout) {
                                                "rtl" -> true
                                                "ltr", "webtoon" -> false
                                                else -> source == "ja" || detected.any { item -> item.text.any { it in '\u3040'..'\u30ff' } } || verticalCjk
                                            }
                                            val raw = grouped.sortedWith(compareBy<Bubble>({ it.area.top }, {
                                                when {
                                                    webtoon -> it.area.left
                                                    japaneseDirection -> -it.area.right
                                                    else -> it.area.left
                                                }
                                            }))
                                            if (translate && !ahead) status = when {
                                                webtoon -> "Translating · webtoon order (top to bottom)"
                                                japaneseDirection -> "Translating · right-to-left page order"
                                                else -> "Translating · left-to-right page order"
                                            }
                                            if (pages[v] != id || !v.isShown) return
                                            bubbles = if (translate && vision == null && raw.isNotEmpty()) {
                                                status = "Translating…"
                                                raw.chunked(12).flatMap { group ->
                                                    val result = translateLines(group.map { it.text }, target, source, seriesGlossary)
                                                    detectedLanguage = result.second?.let(org.koitharu.kotatsu.reader.ui.epub.NovelTranslationLanguages::nameOf)
                                                    group.mapIndexed { i, item -> item.copy(text = result.first[i]) }
                                                }
                                            } else raw
                                            if (pages[v] != id) return
                                            if (translate && vision == null && bubbles.isNotEmpty() && (target.startsWith("ko") || bubbles.none { hangul.containsMatchIn(it.text) })) savePageBand(v, band, source, target, bubbles)
                                        }
                                        cache.put(band, bubbles)
                                        if (translate && pages[v] == id && v.isShown) {
                                            val layer = Letters(v, id, bubbles)
                                            layer.setBounds(0, 0, v.width, v.height)
                                            v.overlay.add(layer)
                                            attached.remove(band)?.let { (old, d) -> old.overlay.remove(d); layers.remove(old to d) }
                                            attached[band] = v to layer
                                            layers.add(v to layer)
                                            status = if (bubbles.isEmpty()) "No text in this panel" else "Translating as you read"
                                        }
                                    } catch (e: CancellationException) { throw e }
                                    catch (e: Exception) {
                                        if (vision != null && translate) {
                                            // A bad preload must never cancel other pages or loop through paid retries.
                                            retryAfter[band] = Long.MAX_VALUE
                                            status = visionFailureReason(e) + ". Restart Translate to retry."
                                            return
                                        }
                                        status = "Could not read this panel. Check the script or connection."
                                        if (translate) retryAfter[band] = android.os.SystemClock.elapsedRealtime() + 1800 else if (!ahead) failed = true
                                    }
                                }
                                val prior = running[band]?.takeIf { it.isActive }
                                if (prior != null) {
                                    if (!translate && !ahead) speechJobs.add(prior)
                                } else if (android.os.SystemClock.elapsedRealtime() >= (retryAfter[band] ?: 0L)) {
                                    if (ahead) preload.add {
                                        running[band] = launch {
                                            lookAhead.withPermit { parallel.withPermit { processBand() } }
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
                        for (key in attached.keys.toList()) if (key !in seen) {
                            attached.remove(key)?.let { (v,d) -> v.overlay.remove(d); layers.remove(v to d) }
                        }
                        if (translate) {
                            retryAfter.keys.retainAll(seen)
                            delay(if (webScroll) 100 else 220)
                            continue
                        }
                        while (speechJobs.any { !it.isCompleted } && before == activity.speechPosition()) delay(40)
                        if (before == null || before != activity.speechPosition() || lines.isEmpty()) continue
                        // Consume only visible results, in page order regardless of which scan finished first.
                        for ((band, startY, endY) in lines) {
                            val bubbles = cache.get(band) ?: continue
                            for ((index, bubble) in bubbles.withIndex()) {
                                if (bubble.area.centerY() !in startY..endY) continue
                                val key = Triple(band.id,band.row,index)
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
                        val started = android.os.SystemClock.elapsedRealtime()
                        listening = true
                        status = if (words.isEmpty()) "Viewing scene" else speechFallback?.let { "$it · Reading on device" } ?: "Reading aloud…"
                        batch++
                        activity.openPageSpeech(words.joinToString("\n"), target, batch, resume = !wasPaused)
                        wasPaused = false
                        // A durable completion flag survives the gap between an engine callback
                        // and the next UI frame. A manual pause must never turn the page.
                        var retries = 0
                        var lastIndex = -1
                        var lastProgress = android.os.SystemClock.elapsedRealtime()
                        while (activity.tts.isAttached && activity.tts.completedBatch != batch &&
                            before == activity.speechPosition()) {
                            delay(80)
                            val now = android.os.SystemClock.elapsedRealtime()
                            val tts = activity.tts
                            val position = tts.position.value
                            if (tts.pausedByUser || (position?.index ?: -1) != lastIndex || tts.lastSpeechProgress > lastProgress) {
                                lastIndex = position?.index ?: -1
                                lastProgress = now
                            }
                            if (!tts.pausedByUser && tts.completedBatch != batch && before == activity.speechPosition() &&
                                (tts.failedBatch == batch || now - lastProgress > 45000)) {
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
                            read = if (activity.tts.completedBatch == batch) current else
                                current.filterTo(mutableSetOf()) { it in read || (lineOffsets[it] ?: Int.MAX_VALUE) < spoken }
                            if (activity.tts.completedBatch != batch) activity.tts.pause()
                            continue
                        }
                        read = current
                        val dwell = if (webScroll) 4300L else 5400L
                        val until = maxOf(started+dwell,android.os.SystemClock.elapsedRealtime()+900L)
                        while (before == activity.speechPosition() && android.os.SystemClock.elapsedRealtime()<until) delay(100)
                        if (before != activity.speechPosition()) continue
                        if (!activity.tts.isAttached) break
                        if (activity.tts.completedBatch != batch) continue
                        // Never wait indefinitely for a failed scroll or a page that was still loading.
                        var attempts = 0
                        while (before == activity.speechPosition() && activity.tts.isAttached &&
                            activity.tts.completedBatch == batch) {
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
                } finally { reader?.close(); extraReader?.close() }
                if (!translate) clear()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                clear()
                status = "Check the selected script, voice or translation connection."
            }
        }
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
                    check(region.intersect(0,0,decoder.width,decoder.height))
                    val config = BitmapFactory.Options()
                    while (region.width() / config.inSampleSize.coerceAtLeast(1) > 2000)
                        config.inSampleSize = config.inSampleSize.coerceAtLeast(1) * 2
                    decoder.decodeRegion(region, config) ?: error("Empty region")
                } finally { decoder.recycle() }
            }
        }
    }

    private fun surround(bitmap: Bitmap, r: Rect): Int {
        fun pixel(x: Int, y: Int) = bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1))
        val insetX = (r.width() * .035f).toInt().coerceAtLeast(1)
        val insetY = (r.height() * .035f).toInt().coerceAtLeast(1)
        val left = (r.left + insetX).coerceAtMost(r.right)
        val right = (r.right - insetX).coerceAtLeast(r.left)
        val top = (r.top + insetY).coerceAtMost(r.bottom)
        val bottom = (r.bottom - insetY).coerceAtLeast(r.top)
        val samples = (1..9).flatMap { i ->
            val x = left + (right - left) * i / 10
            val y = top + (bottom - top) * i / 10
            listOf(pixel(x, top), pixel(x, bottom), pixel(left, y), pixel(right, y))
        }
        // The dominant quantized border color is more robust than selecting a brightness median:
        // white/colored balloon interiors usually contribute many matching edge pixels.
        return samples.groupingBy { color ->
            (Color.red(color) shr 3 shl 10) or (Color.green(color) shr 3 shl 5) or (Color.blue(color) shr 3)
        }.eachCount().maxByOrNull { it.value }?.key?.let { key ->
            Color.rgb(((key shr 10) and 31) * 255 / 31, ((key shr 5) and 31) * 255 / 31, (key and 31) * 255 / 31)
        } ?: Color.WHITE
    }

    private suspend fun savePageBand(view: SubsamplingScaleImageView, band: Band, source: String, target: String, bubbles: List<Bubble>) = withContext(Dispatchers.IO) {
        val uri = images[view]?.uri?.toString().orEmpty()
        val key = "miro-vision-v5|$glossarySignature|$readingLayout|$uri|${band.id}|${band.row}|$source|$target"
        val name = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        val folder = java.io.File(activity.cacheDir, "reader-lettering").apply { mkdirs() }
        val file = java.io.File(folder, "$name.json")
        val json = JSONArray()
        bubbles.forEach { bubble -> json.put(JSONObject().put("l", bubble.area.left).put("t", bubble.area.top).put("r", bubble.area.right)
            .put("b", bubble.area.bottom).put("text", bubble.text).put("paper", bubble.paper)) }
        file.writeText(json.toString())
        val all = folder.listFiles()?.filter { it.extension == "json" }.orEmpty()
        all.sortedBy { it.lastModified() }.take((all.size - 160).coerceAtLeast(0)).forEach { it.delete() }
    }

    private suspend fun loadPageBand(view: SubsamplingScaleImageView, band: Band, source: String, target: String): List<Bubble>? = withContext(Dispatchers.IO) {
        val uri = images[view]?.uri?.toString().orEmpty()
        val key = "miro-vision-v5|$glossarySignature|$readingLayout|$uri|${band.id}|${band.row}|$source|$target"
        val name = MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        val file = java.io.File(java.io.File(activity.cacheDir, "reader-lettering"), "$name.json")
        if (!file.isFile) return@withContext null
        runCatching {
            val json = JSONArray(file.readText())
            (0 until json.length()).map { i -> json.getJSONObject(i).let { item ->
                Bubble(RectF(item.getDouble("l").toFloat(), item.getDouble("t").toFloat(), item.getDouble("r").toFloat(), item.getDouble("b").toFloat()),
                    item.getString("text"), item.getInt("paper"))
            } }
        }.getOrNull()
    }

    private fun recognizer(source: String) = when (source) {
        "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
        "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "zh-TW" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        "auto" -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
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
            merged += Bubble(bounds, text, columns.first().paper)
        }
        val mergedIndices = candidates.filter { index -> merged.any { group ->
            group.area.contains(input[index].area.centerX(), input[index].area.centerY())
        } }.toSet()
        return input.filterIndexed { index, _ -> index !in mergedIndices } + merged
    }

    private val hangul = Regex("[가-힣ㄱ-ㅎㅏ-ㅣᄀ-ᇿ]")

    /** Match whole Latin words so a glossary entry like "System" does not alter "systematic". */
    private fun glossarySourceRegex(source: String): Regex {
        val quoted = Regex.escape(source)
        val before = if (source.first().isAsciiWordChar()) "(?<![\\p{L}\\p{N}])" else ""
        val after = if (source.last().isAsciiWordChar()) "(?![\\p{L}\\p{N}])" else ""
        return Regex(before + quoted + after, RegexOption.IGNORE_CASE)
    }

    private fun Char.isAsciiWordChar() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'

    private suspend fun translateLines(
        lines: List<String>,
        target: String,
        source: String,
        glossary: org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary? = null,
    ): Pair<List<String>, String?> {
        val entries = glossary?.entries.orEmpty()
            .filter { it.source.isNotBlank() && it.target.isNotBlank() }
            .sortedByDescending { it.source.length }
            .take(80)
        val replacements = linkedMapOf<String, String>()
        val protectedLines = lines.map { line ->
            entries.foldIndexed(line) { index, text, entry ->
                val token = "MIROTERMZXQ${index}QXZ"
                replacements[token] = entry.target
                glossarySourceRegex(entry.source).replace(text, token)
            }
        }
        fun restore(values: List<String>) = values.map { value ->
            replacements.entries.fold(value) { text, (token, targetText) -> text.replace(token, targetText) }
        }
        val korean = protectedLines.any { hangul.containsMatchIn(it) }
        val lang = when {
            source != "auto" -> source
            korean && protectedLines.all { hangul.containsMatchIn(it) } -> "ko"
            else -> null
        }
        val result = request(protectedLines, target, lang)
        if (!korean || target.startsWith("ko")) return restore(result.first) to result.second
        val remaining = result.first.indices.filter {
            hangul.containsMatchIn(result.first[it]) && hangul.containsMatchIn(protectedLines[it])
        }
        if (remaining.isEmpty()) return restore(result.first) to result.second
        val retry = request(remaining.map { protectedLines[it].replace(Regex("\\s+"), " ").trim() }, target, "ko")
        val corrected = result.first.toMutableList()
        remaining.forEachIndexed { i, index -> corrected[index] = retry.first[i] }
        return restore(corrected) to "ko"
    }

    private suspend fun recognizePanel(
        image: Bitmap, local: com.google.mlkit.vision.text.TextRecognizer?,
        supplement: com.google.mlkit.vision.text.TextRecognizer?, speech: Boolean,
        sx: Float, sy: Float, slice: Rect, top: Int, step: Int,
    ): List<Bubble> {
        val results = mutableListOf<Bubble>()
        fun add(rect: RectF, text: String) {
            if (text.none(Char::isLetter) || promotion.containsMatchIn(text)) return
            val box = RectF(rect.left*sx, slice.top + rect.top*sy, rect.right*sx, slice.top + rect.bottom*sy)
            if (box.centerY() < top || box.centerY() >= top + step) return
            if (results.any { old ->
                    val overlap = RectF(old.area)
                    overlap.intersect(box) && overlap.width()*overlap.height() >
                        .44f * minOf(box.width()*box.height(), old.area.width()*old.area.height())
                }) return
            val paper = if (speech) 0 else surround(image, Rect(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt()))
            results.add(Bubble(box, text, paper))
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
            } finally { if (input !== image) input.recycle() }
        }
        val engine = local ?: supplement
        if (engine != null) {
            try {
                scan(engine, 0f)
                if (speech && results.size <= 3) {
                    scan(engine, 14f)
                    if (results.isEmpty()) scan(engine, -14f)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (local != null && results.isEmpty()) throw e }
        }
        val confident = if (speech) results.any { it.text.count(Char::isLetter) >= 3 } else results.any { hangul.containsMatchIn(it.text) }
        if (local == null && !confident) {
            val fallback = try {
                withTimeoutOrNull(3500L) { PageLens.read(image) }.orEmpty()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { emptyList() }
            if (fallback.isNotEmpty()) {
                val initial = results.toList()
                results.clear()
                fallback.forEach { add(it.bounds, it.text) }
                for (item in initial) if (results.none { RectF.intersects(it.area, item.area) }) results.add(item)
            }
        }
        return results
    }

    private suspend fun request(lines: List<String>, target: String, source: String?): Pair<List<String>, String?> = withContext(Dispatchers.IO) {
        // Streamlah uses Google's Chrome translation endpoint for ordered per-bubble results. It returns one item
        // per q, which avoids splitting a translated paragraph on newlines and losing bubble alignment.
        val form = FormBody.Builder().apply { lines.forEach { add("q", it.replace('\n', ' ').trim()) } }.build()
        val sourceCode = when (source) {
            "zh-TW" -> "zh-TW"
            "zh-CN" -> "zh-CN"
            else -> source?.substringBefore('-')?.takeIf { it.isNotBlank() } ?: "auto"
        }
        val url = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sourceCode&tl=$target"
        val request = Request.Builder().url(url).header("Origin", "https://translate.google.com").post(form).build()
        client.newCall(request).await().use { response ->
            check(response.isSuccessful) { "Google Translate returned ${response.code}" }
            val json = JSONArray(response.body.string())
            check(json.length() == lines.size) { "Translator returned a different number of bubbles" }
            var detected: String? = null
            val translated = (0 until json.length()).map { i ->
                val item = json.optJSONArray(i)
                if (item == null) json.optString(i).also { if (it.isBlank() && lines[i].isNotBlank()) error("Empty translation") }
                else {
                    val value = item.optString(0)
                    val language = item.optString(1).takeIf(String::isNotBlank)
                    if (detected == null) detected = language
                    check(value.isNotBlank() || lines[i].isBlank()) { "Empty translation" }
                    value
                }
            }
            translated to detected
        }
    }

    private class Letters(val view: SubsamplingScaleImageView, val page: Long, val labels: List<Bubble>) : Drawable() {
        private val paper = Paint().apply { color = Color.WHITE }
        private data class Patch(val area: RectF, val layout: StaticLayout, val color: Int)
        private var patches = emptyList<Patch>()
        private var lastWidth = 0

        // Keep every translation anchored to its detected source-text region. Never grow or
        // relocate a patch: doing so paints over neighboring artwork and makes labels drift
        // outside their original speech balloon.
        private fun typeset(): List<Patch> {
            val pageWidth = view.width.toFloat()
            val scale = pageWidth / view.sWidth
            val pageHeight = view.sHeight * scale
            val unit = minOf(view.resources.displayMetrics.density, pageWidth / 320f)
            val result = mutableListOf<Patch>()
            for ((box, raw, ground) in labels) {
                val text = raw.replace(Regex("\\s+"), " ").trim()
                if (text.isEmpty()) continue
                val area = RectF(
                    (box.left * scale).coerceIn(0f, pageWidth),
                    (box.top * scale).coerceIn(0f, pageHeight),
                    (box.right * scale).coerceIn(0f, pageWidth),
                    (box.bottom * scale).coerceIn(0f, pageHeight),
                )
                if (area.width() < 5f || area.height() < 5f) continue
                val pad = minOf(2f * unit, area.width() * .06f, area.height() * .06f)
                val innerWidth = (area.width() - 2f * pad).toInt().coerceAtLeast(1)
                val innerHeight = (area.height() - 2f * pad).toInt().coerceAtLeast(1)
                val ink = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (androidx.core.graphics.ColorUtils.calculateLuminance(ground) > .38) Color.BLACK else Color.WHITE
                    typeface = Typeface.DEFAULT_BOLD
                    textSize = minOf(13f * unit, area.height() * .58f)
                }
                fun wrap() = StaticLayout.Builder.obtain(text, 0, text.length, ink, innerWidth)
                    .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                    .setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED)
                    .setHyphenationFrequency(android.text.Layout.HYPHENATION_FREQUENCY_NONE)
                    .setIncludePad(false).build()
                var layout = wrap()
                // Reduce font size until the complete translation fits the source region.
                while (layout.height > innerHeight && ink.textSize > 4.5f * unit) {
                    ink.textSize = maxOf(4.5f * unit, ink.textSize - .5f * unit)
                    layout = wrap()
                }
                if (layout.height > innerHeight) {
                    ink.textSize = maxOf(3f * unit, ink.textSize * innerHeight.toFloat() / layout.height)
                    layout = wrap()
                }
                result.add(Patch(area, layout, ground))
            }
            return result
        }

        override fun draw(canvas: Canvas) {
            if (!view.isReady || pages[view]!=page || view.width<=0 || view.sWidth<=0) return
            val origin = view.sourceToViewCoord(0f,0f) ?: return
            val end = view.sourceToViewCoord(view.sWidth.toFloat(),0f) ?: return
            if (lastWidth!=view.width) {
                patches=typeset()
                lastWidth=view.width
            }
            val zoom=(end.x-origin.x)/view.width
            canvas.save()
            canvas.translate(origin.x,origin.y)
            canvas.scale(zoom,zoom)
            for ((area,layout,ground) in patches) {
                paper.color=ground
                val radius=minOf(area.width(),area.height())*.14f
                canvas.drawRoundRect(area,radius,radius,paper)
                canvas.save()
                canvas.translate(area.centerX()-layout.width/2f,area.centerY()-layout.height/2f)
                layout.draw(canvas)
                canvas.restore()
            }
            canvas.restore()
        }
        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(filter: ColorFilter?) = Unit
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
