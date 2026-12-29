package org.koitharu.kotatsu.reader.ui.translation

import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary
import java.util.Locale

/**
 * Automated quality evaluation & side-by-side comparator for comic translations.
 *
 * Deliberately does NOT treat "HTTP 200" or "contains Arabic characters" as success. Evaluates:
 * - Completeness (no blank/missing bubbles)
 * - Script purity (no unintended English/CJK leftovers or placeholder leaks)
 * - Glossary adherence (every glossary source present in original maps to exact target)
 * - Literalism / known broken-Google-artifact penalties
 * - Optional expected-gender cue adherence (only when test case specifies a known gender!)
 */
object TranslationQualityEvaluator {

	private val KNOWN_LITERAL_BAD_PHRASES = listOf(
		"قطعة من الكعكة",
		"كسر ساق",
		"أمسك خيولك",
		"انسكب الفاصوليا",
		"مرة واحدة في القمر الأزرق",
		"قطع لي بعض الركود",
		"الحصول على قبضة",
		"لقد انتهيت من أجل",
		"با-تفريغ",
	)

	data class BlockScore(
		val index: Int,
		val score: Int,
		val issues: List<String>,
	)

	data class Report(
		val modeLabel: String,
		val overallScore: Int,
		val completenessPct: Int,
		val scriptPurityPct: Int,
		val glossaryPct: Int,
		val fluencyPct: Int,
		val blockScores: List<BlockScore>,
		val failedCount: Int,
	) {
		fun summaryLine(): String =
			"$modeLabel: overall=$overallScore/100 (complete=$completenessPct%, purity=$scriptPurityPct%, glossary=$glossaryPct%, fluency=$fluencyPct%, failed=$failedCount)"
	}

	fun evaluate(
		modeLabel: String,
		blocks: List<DetectedBlock>,
		targetLanguage: String,
		glossary: SeriesGlossary? = null,
		/** Optional map: blockIndex -> list of forbidden literal phrases or required gender/meaning substrings. */
		requiredSubstrings: Map<Int, List<String>> = emptyMap(),
	): Report {
		if (blocks.isEmpty()) {
			return Report(modeLabel, 0, 0, 0, 0, 0, emptyList(), 0)
		}
		val validationIssues = TranslationValidator.validate(blocks, targetLanguage, glossary)
			.groupBy { it.index }
		val expectAr = targetLanguage.substringBefore('-').lowercase(Locale.ROOT) == "ar"

		var completeHits = 0
		var purityHits = 0
		var glossaryChecked = 0
		var glossaryHits = 0
		var fluencyHits = 0
		var failedCount = 0
		val scores = ArrayList<BlockScore>(blocks.size)

		blocks.forEachIndexed { idx, block ->
			val reasons = mutableListOf<String>()
			var s = 100
			val vIssues = validationIssues[idx].orEmpty()

			val isEmpty = vIssues.any { it.code == ValidationIssue.IssueCode.EMPTY }
			if (!isEmpty && block.text.isNotBlank()) completeHits++ else {
				s -= 60; reasons += "empty"
			}

			val hasLeakOrUntrans = vIssues.any {
				it.code == ValidationIssue.IssueCode.PLACEHOLDER_LEAK ||
					it.code == ValidationIssue.IssueCode.UNTRANSLATED_SOURCE ||
					it.code == ValidationIssue.IssueCode.MIXED_SCRIPT
			}
			if (!hasLeakOrUntrans) purityHits++ else {
				s -= 40
				reasons += vIssues.filter { it.code != ValidationIssue.IssueCode.EMPTY }.joinToString(",") { it.code.name.lowercase() }
			}

			// Check glossary entries present in original.
			glossary?.entries.orEmpty().forEach { entry ->
				if (entry.source.isNotBlank() && entry.target.isNotBlank() &&
					GlossaryProtector.sourceRegex(entry.source).containsMatchIn(block.original)
				) {
					glossaryChecked++
					if (block.text.contains(entry.target)) {
						glossaryHits++
					} else {
						s -= 25
						reasons += "glossary_miss:${entry.source}"
					}
				}
			}

			// Fluency / known literal artifact penalty.
			var literalHit = false
			if (expectAr) {
				for (bad in KNOWN_LITERAL_BAD_PHRASES) {
					if (block.text.contains(bad)) {
						literalHit = true
						s -= 45
						reasons += "literal:$bad"
					}
				}
				if (block.kind == TextKind.SFX && block.original.equals("CRACK!", ignoreCase = true) && block.text.contains("كسر")) {
					literalHit = true
					s -= 30
					reasons += "sfx_literal:CRACK"
				}
				if (block.original.equals("Bring it on!", ignoreCase = true) && block.text.trim() == "اجلبه!") {
					literalHit = true
					s -= 35
					reasons += "idiom_literal:BringItOn"
				}
			}
			if (!literalHit) fluencyHits++

			// Optional required cue checks (e.g., feminine verb form or expected keyword).
			val req = requiredSubstrings[idx].orEmpty()
			if (req.isNotEmpty() && req.none { block.text.contains(it) }) {
				s -= 20
				reasons += "cue_miss:${req.joinToString("|")}"
			}

			val clamped = s.coerceIn(0, 100)
			if (clamped < 60) failedCount++
			scores += BlockScore(idx, clamped, reasons)
		}

		val n = blocks.size
		val completenessPct = completeHits * 100 / n
		val scriptPurityPct = purityHits * 100 / n
		val glossaryPct = if (glossaryChecked == 0) 100 else glossaryHits * 100 / glossaryChecked
		val fluencyPct = fluencyHits * 100 / n
		val overall = scores.sumOf { it.score } / n
		return Report(modeLabel, overall, completenessPct, scriptPurityPct, glossaryPct, fluencyPct, scores, failedCount)
	}
}
