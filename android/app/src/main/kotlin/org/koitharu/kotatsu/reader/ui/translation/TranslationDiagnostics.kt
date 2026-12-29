package org.koitharu.kotatsu.reader.ui.translation

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight, privacy-safe diagnostic ring buffer for translation stages.
 * Records failure location, cause, provider, and processing time without ever exposing API keys
 * or sensitive credentials.
 */
object TranslationDiagnostics {

	enum class Level { INFO, WARN, ERROR }

	data class Event(
		val timestampMs: Long,
		val level: Level,
		val stage: String,
		val provider: String,
		val band: String,
		val durationMs: Long,
		val message: String,
	)

	private const val MAX_EVENTS = 80
	private val lock = Any()
	private val events = ArrayDeque<Event>(MAX_EVENTS)

	private val SECRET_PATTERNS = listOf(
		Regex("AIza[0-9A-Za-z_\\-]{20,}"),
		Regex("sk-[0-9A-Za-z_\\-]{16,}"),
		Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{12,}"),
		Regex("(?i)(x-goog-api-key[:=]\\s*)[A-Za-z0-9._\\-]{12,}"),
		Regex("(?i)(api[_-]?key[:=]\\s*)[A-Za-z0-9._\\-]{12,}"),
	)

	fun redactSecrets(input: String): String {
		var out = input
		for (pattern in SECRET_PATTERNS) {
			out = pattern.replace(out) { m ->
				if (m.groupValues.size > 1 && m.groupValues[1].isNotEmpty()) "${m.groupValues[1]}[REDACTED]"
				else "[REDACTED]"
			}
		}
		return out
	}

	fun log(
		level: Level,
		stage: String,
		provider: String,
		band: String,
		durationMs: Long = 0L,
		message: String,
	) {
		val safe = redactSecrets(message).take(260)
		synchronized(lock) {
			if (events.size >= MAX_EVENTS) events.removeFirst()
			events.addLast(Event(System.currentTimeMillis(), level, stage, provider, band, durationMs.coerceAtLeast(0L), safe))
		}
	}

	fun recent(limit: Int = 30): List<Event> = synchronized(lock) {
		events.toList().takeLast(limit.coerceAtLeast(1)).reversed()
	}

	fun formatReport(limit: Int = 25): String {
		val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
		val list = recent(limit)
		if (list.isEmpty()) return "No translation diagnostics recorded yet."
		return list.joinToString("\n") { e ->
			val time = fmt.format(Date(e.timestampMs))
			val dur = if (e.durationMs > 0) " (${e.durationMs}ms)" else ""
			"[$time] ${e.level.name} ${e.stage}/${e.provider} [${e.band}]$dur: ${e.message}"
		}
	}

	fun clear() {
		synchronized(lock) { events.clear() }
	}
}
