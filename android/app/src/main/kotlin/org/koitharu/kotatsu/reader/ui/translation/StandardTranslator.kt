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
import java.util.concurrent.TimeUnit

/**
 * Isolated non-AI fallback translator using Google's unofficial Chrome dictionary endpoint.
 *
 * Clearly separated from AI Vision providers so it can be replaced later without touching layout,
 * caching, or reader orchestration. Adds:
 * - Explicit OkHttp timeouts and exponential backoff retries on 429/5xx/transient IO failures.
 * - Curated SFX dictionary lookup (avoids absurd literal SFX translations like "SLAM" -> "انتقد").
 * - Case-insensitive, whitespace-tolerant glossary placeholder protection via [GlossaryProtector].
 * - Post-translation validation and targeted retry for untranslated Hangul/English leftovers.
 */
internal object StandardTranslator {

	private const val MAX_RETRIES = 2

	private val client: OkHttpClient by lazy {
		OkHttpClient.Builder()
			.connectTimeout(10, TimeUnit.SECONDS)
			.readTimeout(20, TimeUnit.SECONDS)
			.writeTimeout(10, TimeUnit.SECONDS)
			.callTimeout(32, TimeUnit.SECONDS)
			.retryOnConnectionFailure(true)
			.build()
	}

	data class Result(val texts: List<String>, val detectedLanguage: String?)

	suspend fun translateBatch(
		lines: List<String>,
		kinds: List<TextKind>,
		target: String,
		source: String,
		glossary: SeriesGlossary? = null,
	): Result {
		if (lines.isEmpty()) return Result(emptyList(), null)

		val outputs = MutableList(lines.size) { "" }
		val pendingIndices = ArrayList<Int>(lines.size)
		val pendingTexts = ArrayList<String>(lines.size)

		// Resolve known comic SFX directly to natural Arabic equivalents first.
		lines.forEachIndexed { idx, raw ->
			val cleaned = raw.replace(Regex("\\s+"), " ").trim()
			val kind = kinds.getOrNull(idx) ?: TextKind.SPEECH
			val sfxMatch = if (kind == TextKind.SFX || SfxDictionary.looksLikeSfx(cleaned)) {
				SfxDictionary.lookup(cleaned, target)
			} else null
			if (sfxMatch != null) {
				outputs[idx] = sfxMatch
			} else {
				pendingIndices += idx
				pendingTexts += cleaned
			}
		}

		if (pendingTexts.isEmpty()) return Result(outputs, null)

		val protector = GlossaryProtector(glossary)
		val shielded = protector.protect(pendingTexts)
		val hasHangul = shielded.lines.any { ArabicTextRules.containsHangul(it) }
		val lang = when {
			source != "auto" -> source
			hasHangul && shielded.lines.all { ArabicTextRules.containsHangul(it) } -> "ko"
			else -> null
		}

		val initial = requestWithRetry(shielded.lines, target, lang)
		val restored = shielded.restore(initial.texts).toMutableList()
		var detected = initial.detectedLanguage

		// Targeted retry for lines where source Korean/CJK or substantial English was left untranslated.
		val targetBase = target.substringBefore('-').lowercase()
		val retryIndices = restored.indices.filter { i ->
			val orig = pendingTexts[i]
			val trans = restored[i]
			val leftHangul = hasHangul && !target.startsWith("ko") &&
				ArabicTextRules.containsHangul(trans) && ArabicTextRules.containsHangul(shielded.lines[i])
			val leftUntranslated = targetBase == "ar" && orig.any { it.isLetter() } &&
				!ArabicTextRules.containsArabic(trans) &&
				trans.equals(orig, ignoreCase = true)
			leftHangul || leftUntranslated
		}

		if (retryIndices.isNotEmpty()) {
			val retrySource = if (hasHangul) "ko" else if (source == "auto") "en" else source
			runCatching {
				val retryShielded = retryIndices.map { shielded.lines[it] }
				val retryRes = requestWithRetry(retryShielded, target, retrySource)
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

		pendingIndices.forEachIndexed { i, outIdx ->
			outputs[outIdx] = ArabicTextRules.normalizeOutput(restored[i], target)
		}
		return Result(outputs, detected)
	}

	private suspend fun requestWithRetry(lines: List<String>, target: String, source: String?): Result =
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
					if (attempt == MAX_RETRIES) break
					delay(e.retryAfterMs ?: (900L * (1 shl attempt)))
				} catch (e: IOException) {
					lastError = e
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
			check(json.length() == lines.size) { "Translator returned a different number of bubbles" }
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
