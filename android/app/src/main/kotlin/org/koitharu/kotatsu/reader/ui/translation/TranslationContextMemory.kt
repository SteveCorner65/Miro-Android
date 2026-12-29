package org.koitharu.kotatsu.reader.ui.translation

import org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryEntry
import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary
import java.util.Locale

/**
 * Rolling scene, character, and gender-consistency memory shared across bands and pages.
 *
 * Strictly obeys the no-guessing rule:
 * - Character gender is recorded only when supplied by the user's [SeriesGlossary] or explicitly
 *   observed with high confidence in dialogue/visuals ("male" or "female").
 * - User glossary entries always take precedence over inferred session observations.
 * - Unknown speakers remain "unknown" so translation prompts never invent gender.
 */
class TranslationContextMemory(
	private val maxEntries: Int = 16,
	private val maxChars: Int = 1800,
) {
	private data class Entry(
		val bandKey: String,
		val text: String,
		val original: String,
		val kind: TextKind,
		val speaker: String,
		val speakerGender: String,
		val listenerGender: String,
		val tone: String,
	)

	private val lock = Any()
	private val entries = ArrayDeque<Entry>()
	private val glossaryGenders = LinkedHashMap<String, String>()
	private val observedGenders = LinkedHashMap<String, String>()
	private var sessionSignature: String = ""

	fun resetIfChanged(signature: String, glossary: SeriesGlossary? = null) {
		synchronized(lock) {
			if (sessionSignature != signature) {
				entries.clear()
				observedGenders.clear()
				sessionSignature = signature
			}
			glossaryGenders.clear()
			glossary?.entries.orEmpty().forEach { entry ->
				val norm = GlossaryEntry.normalizeGender(entry.gender) ?: return@forEach
				glossaryGenders[entry.source.trim().lowercase(Locale.ROOT)] = norm
				glossaryGenders[entry.target.trim().lowercase(Locale.ROOT)] = norm
			}
		}
	}

	fun clear() {
		synchronized(lock) {
			entries.clear()
			observedGenders.clear()
			glossaryGenders.clear()
			sessionSignature = ""
		}
	}

	/** Returns known gender ("male" or "female") for [name], or "unknown" if unverified. */
	fun genderOf(name: String): String {
		val key = name.trim().lowercase(Locale.ROOT)
		if (key.isEmpty()) return "unknown"
		return synchronized(lock) {
			glossaryGenders[key] ?: observedGenders[key] ?: "unknown"
		}
	}

	/** Records translated blocks for [bandKey], replacing any earlier record of that exact band. */
	fun record(bandKey: String, blocks: List<DetectedBlock>) {
		synchronized(lock) {
			if (blocks.isEmpty()) return
			entries.removeAll { it.bandKey == bandKey }
			for (block in blocks) {
				if (block.kind == TextKind.SFX && block.text.length <= 8) continue
				val cleaned = block.text.replace(Regex("\\s+"), " ").trim()
				if (cleaned.isEmpty()) continue
				val orig = block.original.replace(Regex("\\s+"), " ").trim().take(120)
				val spk = block.speaker.replace(Regex("\\s+"), " ").trim().take(48)
				val normSpkGender = normalizeObservedGender(block.speakerGender)
				val normLisGender = normalizeObservedGender(block.listenerGender)
				if (spk.isNotEmpty() && normSpkGender != "unknown") {
					val key = spk.lowercase(Locale.ROOT)
					if (key !in glossaryGenders) {
						observedGenders[key] = normSpkGender
						// Keep bounded cast memory.
						if (observedGenders.size > 40) {
							val firstKey = observedGenders.keys.firstOrNull()
							if (firstKey != null) observedGenders.remove(firstKey)
						}
					}
				}
				entries.addLast(
					Entry(
						bandKey = bandKey,
						text = cleaned.take(180),
						original = orig,
						kind = block.kind,
						speaker = spk,
						speakerGender = normSpkGender,
						listenerGender = normLisGender,
						tone = block.tone.trim().take(24),
					),
				)
			}
			while (entries.size > maxEntries) {
				entries.removeFirst()
			}
		}
	}

	/** Formats active known character genders and recent dialogue lines for prompt context. */
	fun promptContext(excludeBandKey: String? = null): String {
		synchronized(lock) {
			val items = entries.filter { excludeBandKey == null || it.bandKey != excludeBandKey }
			if (items.isEmpty() && observedGenders.isEmpty()) return ""
			val sb = StringBuilder()

			if (observedGenders.isNotEmpty()) {
				sb.append("ESTABLISHED SPEAKERS IN THIS CHAPTER (only verified genders; keep pronouns consistent):\n")
				for ((name, gender) in observedGenders.entries.take(12)) {
					val line = "- $name: $gender\n"
					if (sb.length + line.length > maxChars / 3) break
					sb.append(line)
				}
			}

			if (items.isNotEmpty()) {
				if (sb.isNotEmpty()) sb.append('\n')
				sb.append("RECENT DIALOGUE (preserve tone, continuity, and speaker/addressee pronouns):\n")
				for (item in items) {
					val meta = buildList {
						add(item.kind.wireName)
						if (item.speaker.isNotEmpty()) {
							val gTag = if (item.speakerGender != "unknown") ":${item.speakerGender}" else ""
							add("by=${item.speaker}$gTag")
						} else if (item.speakerGender != "unknown") {
							add("spk=${item.speakerGender}")
						}
						if (item.listenerGender != "unknown") add("to=${item.listenerGender}")
						if (item.tone.isNotEmpty()) add("tone=${item.tone}")
					}.joinToString(",")
					val line = if (item.original.isNotBlank()) {
						"- [$meta] \"${item.original}\" => \"${item.text}\""
					} else {
						"- [$meta] \"${item.text}\""
					}
					if (sb.length + line.length + 1 > maxChars) break
					sb.append(line).append('\n')
				}
			}
			return sb.toString().trim()
		}
	}

	companion object {
		fun normalizeObservedGender(raw: String?): String = when (raw?.trim()?.lowercase(Locale.ROOT)) {
			"male", "m", "ذكر", "مذكر" -> "male"
			"female", "f", "أنثى", "انثى", "مؤنث" -> "female"
			else -> "unknown"
		}
	}
}
