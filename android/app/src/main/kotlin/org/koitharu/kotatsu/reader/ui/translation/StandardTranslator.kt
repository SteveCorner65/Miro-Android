package org.koitharu.kotatsu.reader.ui.translation

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.koitharu.kotatsu.parsers.util.await
import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary
import java.io.IOException
import java.util.Collections
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/**
 * Isolated non-AI fallback translator built around Google's unofficial Chrome dictionary endpoint.
 *
 * Honest reliability assessment:
 * `clients5.google.com/translate_a/t?client=dict-chrome-ex` is an undocumented, unguaranteed free
 * endpoint with no SLA, no scene context awareness, and occasional rate limits (HTTP 429) or
 * format changes. It is NOT hidden behind infinite retries; failures are logged explicitly via
 * [TranslationDiagnostics] and surfaced honestly to the reader.
 *
 * Practical engineering upgrades over raw calls:
 * - Pre-processing via [StandardTextPipeline] (OCR repair, ALL-CAPS normalization, idiom rewrites).
 * - Curated [SfxDictionary] & exact comic idiom lookup before any network request.
 * - Case-insensitive, whitespace-tolerant [GlossaryProtector] preserving character names & terms.
 * - Bounded in-memory LRU cache + per-batch deduplication (saves network & avoids re-translating).
 * - Strict completeness validation & targeted single-line retry for untranslated leftovers.
 * - Never caches empty, failed, leaked-placeholder, or corrupted outputs.
 */
internal object StandardTranslator {

	private const val MAX_RETRIES = 2
	private const val MAX_CACHE_ENTRIES = 600

	private val lineCache: MutableMap<String, String> = Collections.synchronizedMap(
		object : LinkedHashMap<String, String>(256, 0.75f, true) {
			override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
				size > MAX_CACHE_ENTRIES
		},
	)

	private val client: OkHttpClient by lazy {
		OkHttpClient.Builder()
			.connectTimeout(10, TimeUnit.SECONDS)
			.readTimeout(20, TimeUnit.SECONDS)
			.writeTimeout(10, TimeUnit.SECONDS)
			.callTimeout(32, TimeUnit.SECONDS)
			.retryOnConnectionFailure(true)
			.build()
	}

	data class Result(
		val texts: List<String>,
		val detectedLanguage: String?,
		val cacheHits: Int = 0,
		val incompleteIndices: List<Int> = emptyList(),
	)

	fun clearCache() {
		lineCache.clear()
	}

	suspend fun translateBatch(
		lines: List<String>,
		kinds: List<TextKind>,
		target: String,
		source: String,
		glossary: SeriesGlossary? = null,
		bandKey: String = "batch",
	): Result {
		if (lines.isEmpty()) return Result(emptyList(), null)

		val startMs = System.currentTimeMillis()
		val glossarySig = glossary?.entries.orEmpty()
			.joinToString(";") { "${it.source}=${it.target}" }
			.hashCode()
			.toString()

		val outputs = MutableList(lines.size) { "" }
		val uniqueToSend = LinkedHashMap<String, MutableList<Int>>() // cacheKey -> output indices
		val preprocessedByKey = LinkedHashMap<String, String>()
		val rawByIndex = Array(lines.size) { "" }
		var cacheHits = 0

		lines.forEachIndexed { idx, raw ->
			val repaired = StandardTextPipeline.repairOcrNoise(raw)
			rawByIndex[idx] = repaired
			val kind = kinds.getOrNull(idx) ?: TextKind.SPEECH

			// 1. Direct SFX dictionary hit (zero network cost, avoids "BA-DUMP" -> "با-تفريغ").
			val sfxMatch = if (kind == TextKind.SFX || SfxDictionary.looksLikeSfx(repaired)) {
				SfxDictionary.lookup(repaired, target)
			} else null
			if (sfxMatch != null) {
				outputs[idx] = sfxMatch
				cacheHits++
				return@forEachIndexed
			}

			// 2. Direct exact comic idiom hit (avoids "Piece of cake" -> "قطعة من الكعكة").
			val idiomMatch = StandardTextPipeline.exactIdiomArabic(repaired, target)
			if (idiomMatch != null) {
				outputs[idx] = idiomMatch
				cacheHits++
				return@forEachIndexed
			}

			// 3. Pre-process OCR noise, ALL-CAPS, and inline idioms.
			val pre = StandardTextPipeline.preprocessForGoogle(repaired, target, glossary)
			val cacheKey = "$source|$target|$glossarySig|${pre.lowercase()}"
			val cached = lineCache[cacheKey]
			if (cached != null && cached.isNotBlank()) {
				outputs[idx] = cached
				cacheHits++
				return@forEachIndexed
			}

			uniqueToSend.getOrPut(cacheKey) { mutableListOf() }.add(idx)
			preprocessedByKey[cacheKey] = pre
		}

		var detected: String? = null
		val sendKeys = uniqueToSend.keys.toList()

		if (sendKeys.isNotEmpty()) {
			val sendLines = sendKeys.map { preprocessedByKey.getValue(it) }
			val protector = GlossaryProtector(glossary)
			val shielded = protector.protect(sendLines)
			val hasHangul = shielded.lines.any { ArabicTextRules.containsHangul(it) }
			val lang = when {
				source != "auto" -> source
				hasHangul && shielded.lines.all { ArabicTextRules.containsHangul(it) } -> "ko"
				else -> null
			}

			val initial = requestWithRetry(shielded.lines, target, lang, bandKey)
			val restored = shielded.restore(initial.texts).toMutableList()
			detected = initial.detectedLanguage

			val targetBase = target.substringBefore('-').lowercase()
			val retryIndices = restored.indices.filter { i ->
				val orig = sendLines[i]
				val trans = restored[i]
				val leftHangul = hasHangul && !target.startsWith("ko") &&
					ArabicTextRules.containsHangul(trans) && ArabicTextRules.containsHangul(shielded.lines[i])
				val leftUntranslated = targetBase == "ar" && orig.any { it.isLetter() } &&
					!ArabicTextRules.containsArabic(trans) &&
					trans.equals(orig, ignoreCase = true)
				val leakedPlaceholder = trans.contains("QZ", ignoreCase = true) && Regex("Q\\s*Z\\s*\\d+\\s*Z\\s*Q", RegexOption.IGNORE_CASE).containsMatchIn(trans)
				leftHangul || leftUntranslated || leakedPlaceholder
			}

			if (retryIndices.isNotEmpty()) {
				val retrySource = if (hasHangul) "ko" else if (source == "auto") "en" else source
				runCatching {
					val retryShielded = retryIndices.map { shielded.lines[it] }
					val retryRes = requestWithRetry(retryShielded, target, retrySource, bandKey)
					val retryRestored = shielded.restore(retryRes.texts)
					retryIndices.forEachIndexed { j, origIdx ->
						val candidate = retryRestored[j]
						if (candidate.isNotBlank() && (ArabicTextRules.containsArabic(candidate) || targetBase != "ar")) {
							restored[origIdx] = candidate
						}
					}
					if (detected == null) detected = retryRes.detectedLanguage ?: retrySource
				}.onFailure { if (it is CancellationException) throw it }
			}

			// Post-process and store only validated non-broken outputs in cache.
			sendKeys.forEachIndexed { i, cacheKey ->
				val finalText = StandardTextPipeline.postprocessArabic(restored[i], target)
				val indices = uniqueToSend.getValue(cacheKey)
				val sampleOrig = rawByIndex[indices.first()]
				val probeBlock = DetectedBlock(
					box = PixelBox(0f, 0f, 10f, 10f),
					text = finalText,
					original = sampleOrig,
					kind = kinds.getOrNull(indices.first()) ?: TextKind.SPEECH,
				)
				val issues = TranslationValidator.validate(listOf(probeBlock), target, glossary)
				val broken = issues.any {
					it.code == ValidationIssue.IssueCode.EMPTY ||
						it.code == ValidationIssue.IssueCode.PLACEHOLDER_LEAK ||
						it.code == ValidationIssue.IssueCode.UNTRANSLATED_SOURCE
				}
				if (!broken && finalText.isNotBlank()) {
					lineCache[cacheKey] = finalText
				}
				for (outIdx in indices) {
					outputs[outIdx] = finalText
				}
			}
		}

		// Final completeness check across all lines.
		val blocks = lines.mapIndexed { i, orig ->
			DetectedBlock(
				box = PixelBox(0f, 0f, 10f, 10f),
				text = outputs[i],
				original = orig,
				kind = kinds.getOrNull(i) ?: TextKind.SPEECH,
			)
		}
		val incomplete = TranslationValidator.validate(blocks, target, glossary)
			.filter {
				it.code == ValidationIssue.IssueCode.EMPTY ||
					it.code == ValidationIssue.IssueCode.PLACEHOLDER_LEAK ||
					it.code == ValidationIssue.IssueCode.UNTRANSLATED_SOURCE ||
					it.code == ValidationIssue.IssueCode.MIXED_SCRIPT
			}.map { it.index }.distinct()

		val elapsed = System.currentTimeMillis() - startMs
		TranslationDiagnostics.log(
			level = if (incomplete.isEmpty()) TranslationDiagnostics.Level.INFO else TranslationDiagnostics.Level.WARN,
			stage = "standard",
			provider = "google-unofficial",
			band = bandKey,
			durationMs = elapsed,
			message = "lines=${lines.size}, net=${sendKeys.size}, cacheHits=$cacheHits, incomplete=${incomplete.size}",
		)

		return Result(outputs, detected, cacheHits, incomplete)
	}

	private suspend fun requestWithRetry(lines: List<String>, target: String, source: String?, bandKey: String): Result =
		withContext(Dispatchers.IO) {
			var attempt = 0
			var lastError: Exception? = null
			while (attempt <= MAX_RETRIES) {
				try {
					return@withContext executeRequest(lines, target, source)
				} catch (e: CancellationException) {
					throw e
				} catch (e: RetryableHttpException) {
					lastError = e
					TranslationDiagnostics.log(
						TranslationDiagnostics.Level.WARN, "standard", "google-unofficial", bandKey,
						message = "attempt=${attempt + 1} ${e.message}",
					)
					if (attempt == MAX_RETRIES) break
					delay(e.retryAfterMs ?: (900L * (1 shl attempt)))
				} catch (e: IOException) {
					lastError = e
					TranslationDiagnostics.log(
						TranslationDiagnostics.Level.WARN, "standard", "google-unofficial", bandKey,
						message = "attempt=${attempt + 1} IO: ${e.javaClass.simpleName}",
					)
					if (attempt == MAX_RETRIES) break
					delay(750L * (1 shl attempt))
				}
				attempt++
			}
			throw lastError ?: IOException("Translation request failed")
		}

	private class RetryableHttpException(message: String, val retryAfterMs: Long?) : IOException(message)

	private suspend fun executeRequest(lines: List<String>, target: String, source: String?): Result {
		val form = FormBody.Builder().apply {
			lines.forEach { add("q", it.replace('\n', ' ').trim()) }
		}.build()
		val sourceCode = when (source) {
			"zh-TW" -> "zh-TW"
			"zh-CN" -> "zh-CN"
			else -> source?.substringBefore('-')?.takeIf { it.isNotBlank() } ?: "auto"
		}
		val url = "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$sourceCode&tl=$target"
		val request = Request.Builder()
			.url(url)
			.header("Origin", "https://translate.google.com")
			.header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
			.post(form)
			.build()
		client.newCall(request).await().use { response ->
			if (response.code == 429 || response.code >= 500) {
				val retryAfter = response.header("Retry-After")?.toLongOrNull()?.coerceIn(1L, 10L)?.times(1000L)
				throw RetryableHttpException("Google Translate temporarily unavailable (${response.code})", retryAfter)
			}
			check(response.isSuccessful) { "Google Translate returned ${response.code}" }
			val json = JSONArray(response.body.string())
			check(json.length() == lines.size) { "Translator returned ${json.length()} lines for ${lines.size} inputs" }
			var detected: String? = null
			val translated = (0 until json.length()).map { i ->
				val item = json.optJSONArray(i)
				if (item == null) {
					json.optString(i).also {
						if (it.isBlank() && lines[i].isNotBlank()) error("Empty translation")
					}
				} else {
					val value = item.optString(0)
					val language = item.optString(1).takeIf(String::isNotBlank)
					if (detected == null) detected = language
					check(value.isNotBlank() || lines[i].isBlank()) { "Empty translation" }
					value
				}
			}
			return Result(translated, detected)
		}
	}
}
