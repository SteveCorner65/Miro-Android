package org.koitharu.kotatsu.reader.ui.translation

/**
 * Rolling scene-context memory shared across bands and consecutive pages in a reading session.
 * Helps AI Vision keep pronouns, tone, speaker voice, and terminology consistent across panels.
 * Thread-safe for concurrent band workers.
 */
class TranslationContextMemory(
	private val maxEntries: Int = 12,
	private val maxChars: Int = 1200,
) {
	private data class Entry(val bandKey: String, val text: String, val original: String, val kind: TextKind)

	private val lock = Any()
	private val entries = ArrayDeque<Entry>()
	private var sessionSignature: String = ""

	fun resetIfChanged(signature: String) = synchronized(lock) {
		if (sessionSignature != signature) {
			entries.clear()
			sessionSignature = signature
		}
	}

	fun clear() = synchronized(lock) {
		entries.clear()
		sessionSignature = ""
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
				entries.addLast(Entry(bandKey, cleaned.take(180), orig, block.kind))
			}
			while (entries.size > maxEntries) {
				entries.removeFirst()
			}
		}
	}

	/** Formats recent dialogue lines as a compact prompt context snippet, or empty string if none. */
	fun promptContext(excludeBandKey: String? = null): String = synchronized(lock) {
		val items = entries.filter { excludeBandKey == null || it.bandKey != excludeBandKey }
		if (items.isEmpty()) return ""
		val sb = StringBuilder()
		for (item in items) {
			val line = if (item.original.isNotBlank()) {
				"- [${item.kind.wireName}] \"${item.original}\" => \"${item.text}\""
			} else {
				"- [${item.kind.wireName}] \"${item.text}\""
			}
			if (sb.length + line.length + 1 > maxChars) break
			if (sb.isNotEmpty()) sb.append('\n')
			sb.append(line)
		}
		return sb.toString()
	}
}
