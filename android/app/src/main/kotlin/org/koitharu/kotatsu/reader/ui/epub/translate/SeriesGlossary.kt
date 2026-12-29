package org.koitharu.kotatsu.reader.ui.epub.translate

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * One series' term glossary, in the portable form shared by Yugen (Android), Yomi (Windows) and Shinkai (iOS).
 * The wire format is specified in `docs/GLOSSARY.md`; it is stored as a single JSON string, so every device's
 * copy of a series is one sync record and the newest edit wins.
 */
@Serializable
data class SeriesGlossary(
	@SerialName("schema") val schema: Int = SCHEMA,
	/** The series' id: the same `manga_id` that history and bookmarks use in a sync replica. */
	@SerialName("series") val series: String,
	@SerialName("title") val title: String? = null,
	/** Keep honorifics after glossary names ("Tanaka" + "-san") instead of letting the engine drop or localise them. */
	@SerialName("retain_honorifics") val retainHonorifics: Boolean = false,
	@SerialName("entries") val entries: List<GlossaryEntry> = emptyList(),
	@SerialName("updated_at") val updatedAt: Long = 0L,
) {

	val isEmpty: Boolean get() = entries.isEmpty() && !retainHonorifics

	fun toJson(): String = JSON.encodeToString(serializer(), copy(entries = entries.sortedBy { it.source }))

	companion object {

		const val SCHEMA = 1

		private val JSON = Json {
			encodeDefaults = true
			ignoreUnknownKeys = true // a newer device may add fields; keep reading what we know
		}

		fun fromJson(json: String): SeriesGlossary? = runCatching {
			JSON.decodeFromString(serializer(), json)
		}.getOrNull()?.takeIf { it.schema >= 1 && it.series.isNotBlank() }
	}
}

/**
 * Always rendered the same way: [source] as it appears in the original text, [target] as it must read in the
 * translation. [kind] is [NAME], [TERM] or [HONORIFIC] (a suffix like -san, used after a [NAME] when the series
 * retains honorifics; with none listed a default set for Japanese and Korean applies).
 */
@Serializable
data class GlossaryEntry(
	@SerialName("source") val source: String,
	@SerialName("target") val target: String,
	@SerialName("kind") val kind: String = TERM,
	/** Optional known grammatical gender ("male" or "female"). Leave null when unknown — never guess. */
	@SerialName("gender") val gender: String? = null,
	/** Optional concise role/addressing note (e.g., "formal", "younger sister"). */
	@SerialName("note") val note: String? = null,
) {

	companion object {

		const val NAME = "name"
		const val TERM = "term"
		const val HONORIFIC = "honorific"

		const val GENDER_MALE = "male"
		const val GENDER_FEMALE = "female"

		fun normalizeGender(raw: String?): String? = when (raw?.trim()?.lowercase()) {
			"male", "m", "ذكر", "مذكر" -> GENDER_MALE
			"female", "f", "أنثى", "انثى", "مؤنث" -> GENDER_FEMALE
			else -> null
		}
	}
}

/**
 * The glossary as one line per entry for the editor:
 * `source => target`, with optional `| name`, `| honorific`, `| male` or `| female`, and `# note`.
 */
object GlossaryText {

	fun format(entries: List<GlossaryEntry>): String = entries.joinToString("\n") { e ->
		buildString {
			append(e.source)
			append(" => ")
			append(e.target)
			if (e.kind != GlossaryEntry.TERM) append(" | ").append(e.kind)
			GlossaryEntry.normalizeGender(e.gender)?.let { append(" | ").append(it) }
			e.note?.trim()?.takeIf { it.isNotEmpty() }?.let { append(" # ").append(it) }
		}
	}

	fun parse(text: String): List<GlossaryEntry> = text.lineSequence().mapNotNull { raw ->
		val trimmed = raw.trim()
		val arrow = trimmed.indexOf("=>")
		if (trimmed.isEmpty() || arrow <= 0) return@mapNotNull null

		var note: String? = null
		val hash = trimmed.indexOf('#', startIndex = arrow + 2)
		val line = if (hash >= 0) {
			note = trimmed.substring(hash + 1).trim().takeIf { it.isNotEmpty() }
			trimmed.substring(0, hash).trim()
		} else trimmed

		val source = line.substring(0, arrow).trim()
		val rhsParts = line.substring(arrow + 2).split('|').map { it.trim() }.filter { it.isNotEmpty() }
		val target = rhsParts.firstOrNull().orEmpty()
		var kind = GlossaryEntry.TERM
		var gender: String? = null
		for (tagRaw in rhsParts.drop(1)) {
			val tag = tagRaw.lowercase()
			when {
				tag == GlossaryEntry.NAME || tag == GlossaryEntry.HONORIFIC || tag == GlossaryEntry.TERM -> kind = tag
				GlossaryEntry.normalizeGender(tag) != null -> {
					gender = GlossaryEntry.normalizeGender(tag)
					if (kind == GlossaryEntry.TERM) kind = GlossaryEntry.NAME
				}
			}
		}
		if (source.isEmpty() || target.isEmpty()) null else GlossaryEntry(source, target, kind, gender, note)
	}.distinctBy { it.source }.toList()
}
