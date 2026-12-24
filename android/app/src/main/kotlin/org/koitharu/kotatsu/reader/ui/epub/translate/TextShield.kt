package org.koitharu.kotatsu.reader.ui.epub.translate

/**
 * Keeps chosen pieces of text out of the translation engine. Each one is swapped for an opaque marker before the text
 * leaves the device, and swapped back after the reply: glossary terms come back as the wording the series wants
 * (names, honorifics), redacted links, addresses and long numbers come back as they were and are never sent at all.
 */
class TextShield private constructor(private val rules: List<Rule>) {

	private class Rule(val regex: Regex, val replacement: ((MatchResult) -> String))

	/** A text ready to send, and what each marker in it stands for. */
	class Shielded(val text: String, val replacements: List<String>)

	fun protect(text: String): Shielded {
		if (rules.isEmpty()) return Shielded(text, emptyList())
		val replacements = ArrayList<String>()
		var out = text
		for (rule in rules) {
			out = rule.regex.replace(out) { match ->
				replacements += rule.replacement(match)
				"$OPEN${replacements.size - 1}$CLOSE"
			}
		}
		return Shielded(out, replacements)
	}

	fun restore(translated: String, shielded: Shielded): String {
		if (shielded.replacements.isEmpty()) return translated
		// Engines sometimes add spaces or change the case of an unknown word; accept those.
		return MARKER.replace(translated) { match ->
			shielded.replacements.getOrNull(match.groupValues[1].toInt()) ?: match.value
		}
	}

	/**
	 * Restores markers only if every placeholder emitted by [protect] came back intact.
	 * Returns null when an on-device model dropped, duplicated, or corrupted any marker.
	 */
	fun restoreOrNull(translated: String, shielded: Shielded): String? {
		if (shielded.replacements.isEmpty()) return translated
		val seen = mutableSetOf<Int>()
		var invalid = false
		val restored = MARKER.replace(translated) { match ->
			val index = match.groupValues[1].toIntOrNull()
			val replacement = index?.let(shielded.replacements::getOrNull)
			if (replacement == null) {
				invalid = true
				match.value
			} else {
				seen += index
				replacement
			}
		}
		if (invalid || seen.size != shielded.replacements.size) return null
		return restored
	}

	companion object {

		private const val OPEN = "QZ"
		private const val CLOSE = "ZQ"
		private val MARKER = Regex("Q\\s?Z\\s?(\\d+)\\s?Z\\s?Q", RegexOption.IGNORE_CASE)

		private val URL = Regex("https?://[^\\s<>\"]+")
		private val EMAIL = Regex("[\\w.+-]+@[\\w-]+(?:\\.[\\w-]+)+")
		private val LONG_NUMBER = Regex("(?<![\\d])\\d[\\d -]{6,}\\d(?![\\d])")

		/** Honorifics kept after a glossary name when the series says so and lists none of its own. */
		private val DEFAULT_HONORIFICS = listOf(
			"さん" to "-san", "くん" to "-kun", "君" to "-kun", "ちゃん" to "-chan", "様" to "-sama", "さま" to "-sama",
			"先輩" to "-senpai", "先生" to "-sensei", "殿" to "-dono",
			"씨" to "-ssi", "님" to "-nim", "선배" to "-sunbae",
		)

		fun create(glossary: SeriesGlossary?, privacy: TranslationPrivacy): TextShield {
			val rules = ArrayList<Rule>()
			if (privacy.redactLinks) {
				rules += Rule(URL) { it.value }
				rules += Rule(EMAIL) { it.value }
			}
			if (privacy.redactNumbers) {
				rules += Rule(LONG_NUMBER) { it.value }
			}
			if (glossary != null) {
				for (entry in expand(glossary).sortedByDescending { it.source.length }) {
					rules += Rule(sourceRegex(entry.source)) { entry.target }
				}
			}
			// Redactions run first: a glossary term inside a link stays part of the link.
			return TextShield(rules)
		}

		/** Names, plus (when kept) each name with each honorific, which must win over the bare name. */
		private fun expand(glossary: SeriesGlossary): List<GlossaryEntry> {
			val plain = glossary.entries.filter { it.kind != GlossaryEntry.HONORIFIC }
			if (!glossary.retainHonorifics) return plain
			val honorifics = glossary.entries.filter { it.kind == GlossaryEntry.HONORIFIC }
				.map { it.source to it.target }
				.ifEmpty { DEFAULT_HONORIFICS }
			val combined = plain.filter { it.kind == GlossaryEntry.NAME }.flatMap { name ->
				honorifics.map { (hs, ht) -> GlossaryEntry(name.source + hs, name.target + ht, GlossaryEntry.NAME) }
			}
			return plain + combined
		}

		/** Latin words must not match inside longer words; CJK has no spaces, so it matches anywhere. */
		private fun sourceRegex(source: String): Regex {
			val quoted = Regex.escape(source)
			val before = if (source.first().isAsciiWordChar()) "(?<![\\p{L}\\p{N}])" else ""
			val after = if (source.last().isAsciiWordChar()) "(?![\\p{L}\\p{N}])" else ""
			return Regex(before + quoted + after)
		}

		private fun Char.isAsciiWordChar() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
	}
}
