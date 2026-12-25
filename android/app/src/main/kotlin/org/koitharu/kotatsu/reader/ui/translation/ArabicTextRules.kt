package org.koitharu.kotatsu.reader.ui.translation

import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary
import java.util.Locale

/**
 * Pure JVM-testable Arabic normalization, comic SFX dictionary, case/whitespace-safe glossary
 * protection, region classification heuristics, and translation quality validation.
 */
object ArabicTextRules {

	private val RTL_LANGS = setOf("ar", "fa", "ur", "he", "iw", "ckb", "ku", "ps", "sd", "yi", "dv")
	private val ARABIC_CHAR = Regex("[\\u0600-\\u06FF\\u0750-\\u077F\\u08A0-\\u08FF\\uFB50-\\uFDFF\\uFE70-\\uFEFF]")
	private val HANGUL_CHAR = Regex("[\\uAC00-\\uD7AF\\u1100-\\u11FF\\u3130-\\u318F]")
	private val KANA_CHAR = Regex("[\\u3040-\\u30FF]")
	private val CJK_CHAR = Regex("[\\u3400-\\u4DBF\\u4E00-\\u9FFF]")
	private val LATIN_WORD = Regex("[A-Za-z][A-Za-z'-]*")
	private val PLACEHOLDER_LEAK = Regex("(?:MIROTERMZXQ\\s*\\d+\\s*QXZ|Q\\s*Z\\s*\\d+\\s*Z\\s*Q)", RegexOption.IGNORE_CASE)
	private val NUMBER_OR_CODE = Regex("^[\\d.,:/%+#xX\\-–—()\\[\\]]+$")

	/** Short gaming/manga abbreviations that may legitimately remain in Latin script inside Arabic UI/manhwa. */
	private val ALLOWED_LATIN_TOKENS = setOf(
		"hp", "mp", "sp", "xp", "exp", "lv", "lvl", "ap", "dp", "cp", "atk", "def", "str", "agi", "int", "vit", "luk",
		"ok", "tv", "pc", "ai", "vr", "id", "vip", "ceo", "dna", "rpm", "km", "cm", "mm", "kg", "mg",
		"sss", "ss", "sr", "ssr", "ur", "mr", "ms", "dr", "no", "vs", "ko", "dj", "mc", "npc", "rpg", "pvp", "pve",
		"am", "pm", "usd", "qr", "sms", "sos", "wtf", "omg", "lol", "rip", "f", "s", "a", "b", "c", "d", "e",
	)

	fun isRtlLanguage(code: String?): Boolean {
		if (code.isNullOrBlank()) return false
		val base = code.substringBefore('-').lowercase(Locale.ROOT)
		return base in RTL_LANGS
	}

	fun containsArabic(text: String): Boolean = ARABIC_CHAR.containsMatchIn(text)
	fun containsHangul(text: String): Boolean = HANGUL_CHAR.containsMatchIn(text)
	fun containsKana(text: String): Boolean = KANA_CHAR.containsMatchIn(text)
	fun containsCjk(text: String): Boolean = CJK_CHAR.containsMatchIn(text)

	/**
	 * Cleans model output and adapts punctuation naturally for Arabic reading while leaving
	 * numbers, acronyms, URLs, and Latin names intact. Does NOT manually reverse or reshape glyphs
	 * because Android's HarfBuzz + StaticLayout performs proper contextual Arabic shaping natively.
	 */
	fun normalizeOutput(raw: String, targetLanguage: String): String {
		var text = raw
			.replace('\u200B', ' ') // zero-width space noise
			.replace('\uFEFF', ' ')
			.replace(Regex("[ \\t\\r\\n]+"), " ")
			.trim()
		if (text.isEmpty()) return text

		if (isRtlLanguage(targetLanguage) && targetLanguage.substringBefore('-').lowercase(Locale.ROOT) == "ar" && containsArabic(text)) {
			// Replace ASCII punctuation adjacent to Arabic text with native Arabic punctuation.
			val sb = StringBuilder(text.length)
			for (i in text.indices) {
				val ch = text[i]
				val prevIsDigit = i > 0 && text[i - 1].isDigit()
				val nextIsDigit = i + 1 < text.length && text[i + 1].isDigit()
				when (ch) {
					'?' -> sb.append('؟')
					';' -> sb.append('؛')
					',' -> sb.append(if (prevIsDigit && nextIsDigit) ',' else '،')
					else -> sb.append(ch)
				}
			}
			text = sb.toString()
			// Tidy space before Arabic punctuation marks and ensure breathing space after comma/question if followed by letters.
			text = text.replace(Regex("\\s+([،؛؟!.])"), "$1")
			text = text.replace(Regex("([،؛])([^\\s\\d،؛؟!.\"')\\]])"), "$1 $2")
			text = text.replace(Regex("\\.{4,}"), "...")
		}
		return text.trim()
	}

	/**
	 * Strips common English/comic noise like unmatched quotes or stray markdown ticks returned by models.
	 */
	fun stripModelArtifacts(raw: String): String {
		var s = raw.trim()
		if (s.startsWith("```") && s.endsWith("```") && s.length >= 6) {
			s = s.removePrefix("```").removeSuffix("```").trim()
		}
		return s.replace(Regex("^[\"`]+|[\"`]+$"), "").trim()
	}
}

/**
 * Curated dictionary for common English manga/manhwa sound effects -> natural Arabic comic SFX.
 * Handles elongated letters (BOOOOM -> بوووم!), punctuation, and multi-word SFX cleanly so
 * standard fallback translation never produces absurd literal verbs or nouns.
 */
object SfxDictionary {

	private val EXACT_AR: Map<String, String> = mapOf(
		// Impacts & collisions
		"boom" to "بوم!",
		"kaboom" to "كابوم!",
		"ka-boom" to "كابوم!",
		"bang" to "دويّ!",
		"bam" to "بام!",
		"wham" to "طراخ!",
		"slam" to "طخ!",
		"crash" to "طراخ!",
		"smash" to "تحطيم!",
		"thud" to "ارتطام!",
		"thump" to "دبّ!",
		"bonk" to "طَق!",
		"bop" to "طَق!",
		"pow" to "باو!",
		"whack" to "صفع!",
		"smack" to "طَخ!",
		"slap" to "صفعة!",
		"punch" to "لكمة!",
		"kick" to "ركلة!",
		"clang" to "رنّة معدنية!",
		"clink" to "طنين!",
		"clank" to "قعقعة!",
		"crack" to "تصدّع!",
		"crunch" to "قرمشة!",
		"snap" to "طَقّ!",
		"shatter" to "تهشّم!",
		"crumble" to "تفتّت!",
		"splat" to "طرطشة!",
		"squish" to "هرس!",
		"plop" to "بلوب!",
		"pop" to "بُق!",
		"boing" to "بوينغ!",
		"knock" to "طَرْق!",
		"tap" to "نَقْر!",
		"click" to "نقرة!",
		"clack" to "طقطقة!",
		"creak" to "صرير!",
		"screech" to "صراخ!",
		"squeak" to "صرير!",
		"rumble" to "هزيم!",
		"quake" to "اهتزاز!",
		"shake" to "رجّة!",
		"rattle" to "خشخشة!",
		// Motion & blades
		"whoosh" to "ووش!",
		"woosh" to "ووش!",
		"swoosh" to "سووش!",
		"swish" to "حفيف!",
		"fwoosh" to "فووش!",
		"fwosh" to "فووش!",
		"whizz" to "أزيز!",
		"zip" to "زِب!",
		"zoom" to "انطلاق!",
		"dash" to "اندفاع!",
		"slash" to "تقطيع!",
		"slice" to "شَقّ!",
		"shing" to "بريق!",
		"stab" to "طعنة!",
		"pierce" to "اختراق!",
		"swing" to "تأرجح!",
		"flick" to "نَقر!",
		"flip" to "قلب!",
		"rustle" to "خشخشة!",
		"flutter" to "رفرفة!",
		"step" to "خطوة",
		"footstep" to "خطوات",
		"dash!" to "اندفاع!",
		// Energy / fire / water / electric
		"zap" to "صعقة!",
		"crackling" to "طقطقة!",
		"crackle" to "طقطقة!",
		"sizzle" to "أزيز!",
		"spark" to "شرارة!",
		"flash" to "وميض!",
		"poof" to "بوف!",
		"puff" to "نفخة!",
		"splash" to "طرطشة!",
		"drip" to "قطرة...",
		"drop" to "قطرة",
		"pour" to "تدفق!",
		"gush" to "اندفاع!",
		"bubble" to "فقاعة",
		"blast" to "انفجار!",
		"explode" to "انفجار!",
		"roar" to "زئير!",
		"howl" to "عواء!",
		"growl" to "زمجرة!",
		"snarl" to "زمجرة!",
		"hiss" to "فحيح!",
		// Human reactions & expressions
		"sigh" to "تنهد...",
		"gasp" to "شهقة!",
		"gulp" to "بلع!",
		"pant" to "لهاث...",
		"huff" to "نفث...",
		"wheeze" to "لهث...",
		"cough" to "سعال!",
		"sneeze" to "عطسة!",
		"yawn" to "تثاؤب...",
		"hic" to "فواق!",
		"sniff" to "شهيق...",
		"sob" to "نشيج...",
		"cry" to "بكاء...",
		"weep" to "بكاء...",
		"laugh" to "ضحك!",
		"chuckle" to "ضحكة خافتة",
		"giggle" to "قهقهة",
		"snicker" to "ضحكة مكتومة",
		"smirk" to "ابتسامة ساخرة",
		"grin" to "ابتسامة عريضة",
		"stare" to "تحديق...",
		"glare" to "نظرة حادة...",
		"glance" to "التفاتة",
		"blink" to "رمشة...",
		"flinch" to "جفول!",
		"shiver" to "قشعريرة...",
		"tremble" to "ارتجاف...",
		"shudder" to "ارتعاش...",
		"sweat" to "تعرّق...",
		"nod" to "إيماءة",
		"bow" to "انحناء",
		"grab" to "إمساك!",
		"clutch" to "قبض!",
		"squeeze" to "عَصر!",
		"pat" to "تربيت",
		"hug" to "عناق",
		"push" to "دفع!",
		"pull" to "سحب!",
		"freeze" to "تجمّد!",
		"silence" to "صمت...",
		"quiet" to "هدوء...",
		"badump" to "خفقة!",
		"ba-dump" to "خفقة!",
		"thump-thump" to "دق... دق...",
		"heartbeat" to "نبض...",
		"gloom" to "كآبة...",
		"menace" to "هالة مرعبة...",
		"menacing" to "تهديد...",
		"twitch" to "ارتعاش!",
		"ring" to "رنين!",
		"beep" to "صفير!",
		"buzz" to "طنّين!",
		"ding" to "رنين!",
		"chime" to "رنين جرس!",
		"tick" to "تِك",
		"tock" to "تُوك",
		"tick-tock" to "تِك... تُوك...",
		"vibrate" to "اهتزاز!",
		"bzzz" to "طنّين!",
		"zzz" to "ز ز ز...",
		"shh" to "هسّ...",
		"shhh" to "هسّ...",
		"tsk" to "تشك!",
		"hmph" to "همف!",
		"mph" to "همف!",
		"phew" to "أوف!",
		"whew" to "أوف!",
		"ugh" to "أُف!",
		"argh" to "آرغ!",
		"grah" to "غراه!",
		"grr" to "غرّ!",
		"hah" to "هاه!",
		"huh" to "هاه؟",
		"eh" to "إيه؟",
		"oh" to "أوه!",
		"ah" to "آه!",
		"ahh" to "آآه!",
		"aah" to "آآه!",
		"ooh" to "أوه!",
		"whoa" to "واو!",
		"wow" to "واو!",
		"eek" to "إييك!",
		"eep" to "إييب!",
		"ack" to "آك!",
		"ow" to "آخ!",
		"ouch" to "آخ!",
		"yawn..." to "تثاؤب...",
		"step step" to "خطوة... خطوة...",
		"tap tap" to "نقر... نقر...",
		"knock knock" to "طرق... طرق...",
		"drip drop" to "قطرة... قطرة...",
	)

	/** Attempts to map a short SFX/interjection directly to natural Arabic. Returns null if not a known SFX. */
	fun lookup(source: String, targetLanguage: String): String? {
		if (targetLanguage.substringBefore('-').lowercase(Locale.ROOT) != "ar") return null
		val trimmed = source.trim()
		if (trimmed.isEmpty() || trimmed.length > 28) return null
		// Keep question/exclamation/ellipsis flavor.
		val hasQuestion = trimmed.endsWith('?')
		val hasExclaim = trimmed.contains('!')
		val hasEllipsis = trimmed.contains("...") || trimmed.contains('…')
		val cleaned = trimmed
			.lowercase(Locale.ROOT)
			.replace(Regex("[^a-z\\s-]"), "")
			.replace(Regex("\\s+"), " ")
			.trim()
		if (cleaned.isEmpty()) return null

		val direct = EXACT_AR[cleaned]
		if (direct != null) return adjustPunctuation(direct, hasQuestion, hasExclaim, hasEllipsis)

		// Collapse elongated runs of >= 3 identical chars (e.g. "boooooom" -> "boom", "whoooosh" -> "whoosh", "shhhh" -> "shhh").
		val collapsed2 = cleaned.replace(Regex("(.)\\1{2,}"), "$1$1")
		val collapsed1 = cleaned.replace(Regex("(.)\\1+"), "$1")
		val match = EXACT_AR[collapsed2] ?: EXACT_AR[collapsed1]
		if (match != null) return adjustPunctuation(match, hasQuestion, hasExclaim, hasEllipsis)

		// Repeated identical SFX word (e.g. "BAM BAM", "HA HA HA").
		val parts = cleaned.split(' ').filter { it.isNotBlank() }
		if (parts.size in 2..3 && parts.distinct().size == 1) {
			val single = EXACT_AR[parts[0]] ?: EXACT_AR[parts[0].replace(Regex("(.)\\1+"), "$1")]
			if (single != null) {
				val base = single.trimEnd('!', '؟', '.', '…')
				val joined = List(parts.size) { base }.joinToString(" ")
				return adjustPunctuation(joined, hasQuestion, hasExclaim, hasEllipsis)
			}
		}
		return null
	}

	private fun adjustPunctuation(ar: String, question: Boolean, exclaim: Boolean, ellipsis: Boolean): String {
		val base = ar.trimEnd('!', '؟', '.', '…')
		return when {
			question -> "$base؟"
			exclaim -> "$base!"
			ellipsis -> "$base..."
			else -> ar
		}
	}

	/** Heuristic check if a raw OCR line looks like a sound effect or stylized interjection. */
	fun looksLikeSfx(source: String): Boolean {
		val trimmed = source.trim()
		if (trimmed.isEmpty() || trimmed.length > 24) return false
		val words = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }
		if (words.size > 3) return false
		if (lookup(trimmed, "ar") != null) return true
		val letters = trimmed.filter { it.isLetter() }
		if (letters.length < 2) return false
		val hasElongation = Regex("([A-Za-z])\\1{2,}").containsMatchIn(trimmed)
		val allCaps = letters.all { it.isUpperCase() }
		val hasPunct = trimmed.endsWith('!') || trimmed.contains("!?") || trimmed.contains("!!")
		return hasElongation || (allCaps && hasPunct && words.size <= 2)
	}
}

/**
 * Case-insensitive, whitespace-tolerant glossary placeholder protector for non-AI fallback translation.
 * Fixes the bug where Google Translate inserts spaces or changes casing in placeholder tokens.
 */
class GlossaryProtector(glossary: SeriesGlossary?) {

	private class EntryRule(val regex: Regex, val target: String)

	private val rules: List<EntryRule> = glossary?.entries.orEmpty()
		.filter { it.source.isNotBlank() && it.target.isNotBlank() }
		.sortedByDescending { it.source.length }
		.take(80)
		.map { entry -> EntryRule(sourceRegex(entry.source), entry.target) }

	class ProtectedBatch(val lines: List<String>, private val replacements: List<String>) {
		fun restore(translatedLines: List<String>): List<String> {
			if (replacements.isEmpty()) return translatedLines
			return translatedLines.map { line ->
				MARKER.replace(line) { match ->
					val idx = match.groupValues[1].toIntOrNull() ?: return@replace match.value
					replacements.getOrNull(idx) ?: match.value
				}
			}
		}
	}

	fun protect(lines: List<String>): ProtectedBatch {
		if (rules.isEmpty()) return ProtectedBatch(lines, emptyList())
		val replacements = ArrayList<String>()
		val out = lines.map { line ->
			var current = line
			for (rule in rules) {
				current = rule.regex.replace(current) {
					val idx = replacements.size
					replacements += rule.target
					"QZ${idx}ZQ"
				}
			}
			current
		}
		return ProtectedBatch(out, replacements)
	}

	companion object {
		// Tolerates spaces, hyphens, or casing changes injected by translation APIs.
		private val MARKER = Regex("Q\\s*[-_]?\\s*Z\\s*(\\d+)\\s*Z\\s*[-_]?\\s*Q", RegexOption.IGNORE_CASE)

		fun sourceRegex(source: String): Regex {
			val quoted = Regex.escape(source)
			val before = if (source.first().isAsciiWordChar()) "(?<![\\p{L}\\p{N}])" else ""
			val after = if (source.last().isAsciiWordChar()) "(?![\\p{L}\\p{N}])" else ""
			return Regex(before + quoted + after, RegexOption.IGNORE_CASE)
		}

		private fun Char.isAsciiWordChar() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
	}
}

/**
 * Validates translated comic regions to catch untranslated English, mixed Arabic/English phrases,
 * leaked placeholders, empty translations, and suspicious duplicate hallucinations.
 */
object TranslationValidator {

	private val PLACEHOLDER_LEAK = Regex("(?:MIROTERMZXQ\\s*\\d+\\s*QXZ|Q\\s*[-_]?\\s*Z\\s*\\d+\\s*Z\\s*[-_]?\\s*Q)", RegexOption.IGNORE_CASE)
	private val LATIN_WORD = Regex("[A-Za-z][A-Za-z'-]*")
	private val ALLOWED_LATIN = setOf(
		"hp", "mp", "sp", "xp", "exp", "lv", "lvl", "ap", "dp", "cp", "atk", "def", "str", "agi", "int", "vit", "luk",
		"ok", "tv", "pc", "ai", "vr", "id", "vip", "ceo", "dna", "rpm", "km", "cm", "mm", "kg", "mg",
		"sss", "ss", "sr", "ssr", "ur", "mr", "ms", "dr", "no", "vs", "ko", "dj", "mc", "npc", "rpg", "pvp", "pve",
		"am", "pm", "usd", "qr", "sms", "sos", "f", "s", "a", "b", "c", "d", "e",
	)

	fun validate(
		blocks: List<DetectedBlock>,
		targetLanguage: String,
		glossary: SeriesGlossary? = null,
	): List<ValidationIssue> {
		val issues = ArrayList<ValidationIssue>()
		val targetBase = targetLanguage.substringBefore('-').lowercase(Locale.ROOT)
		val expectArabic = targetBase == "ar"
		val glossaryAllowed = buildSet {
			glossary?.entries.orEmpty().forEach { entry ->
				LATIN_WORD.findAll(entry.source).forEach { add(it.value.lowercase(Locale.ROOT)) }
				LATIN_WORD.findAll(entry.target).forEach { add(it.value.lowercase(Locale.ROOT)) }
			}
		}

		blocks.forEachIndexed { index, block ->
			val text = block.text.trim()
			val original = block.original.trim()

			if (text.isEmpty() && original.any(Char::isLetter)) {
				issues += ValidationIssue(index, ValidationIssue.IssueCode.EMPTY, "Empty translation")
				return@forEachIndexed
			}
			if (PLACEHOLDER_LEAK.containsMatchIn(text)) {
				issues += ValidationIssue(index, ValidationIssue.IssueCode.PLACEHOLDER_LEAK, "Leaked placeholder token")
				return@forEachIndexed
			}
			if (expectArabic && text.isNotEmpty()) {
				val hasAr = ArabicTextRules.containsArabic(text)
				val badLatin = LATIN_WORD.findAll(text)
					.map { it.value.lowercase(Locale.ROOT) }
					.filter { word ->
						word.length >= 2 &&
							word !in ALLOWED_LATIN &&
							word !in glossaryAllowed
					}.toList()

				val hasSourceCjk = ArabicTextRules.containsHangul(text) || ArabicTextRules.containsKana(text) || ArabicTextRules.containsCjk(text)
				if (hasSourceCjk) {
					issues += ValidationIssue(index, ValidationIssue.IssueCode.UNTRANSLATED_SOURCE, "Source CJK/Hangul left in Arabic output")
				} else if (!hasAr && badLatin.isNotEmpty()) {
					issues += ValidationIssue(index, ValidationIssue.IssueCode.UNTRANSLATED_SOURCE, "Untranslated Latin text: ${badLatin.take(3).joinToString()}")
				} else if (hasAr && badLatin.size >= 2) {
					issues += ValidationIssue(index, ValidationIssue.IssueCode.MIXED_SCRIPT, "Mixed Arabic/English: ${badLatin.take(3).joinToString()}")
				} else if (hasAr && badLatin.size == 1 && block.kind != TextKind.UI && block.kind != TextKind.SIGN) {
					// Single leftover English word inside dialogue (not in glossary or abbreviation list) is suspicious.
					if (badLatin[0].length >= 3) {
						issues += ValidationIssue(index, ValidationIssue.IssueCode.MIXED_SCRIPT, "Leftover English word: ${badLatin[0]}")
					}
				}
			}
			if (index > 0 && text.length >= 18) {
				val prev = blocks[index - 1]
				if (prev.text.trim().equals(text, ignoreCase = true) &&
					!prev.original.trim().equals(original, ignoreCase = true)
				) {
					issues += ValidationIssue(index, ValidationIssue.IssueCode.DUPLICATE_SUSPECT, "Duplicate translation for different source")
				}
			}
		}
		return issues
	}
}

/**
 * Classifies on-device OCR blocks into SPEECH, NARRATION, SIGN, or SFX using layout and inpainting cues.
 */
object RegionClassifier {

	fun classify(
		originalText: String,
		box: PixelBox,
		balloonDetected: Boolean,
		isRectangularBox: Boolean,
		imageWidth: Int,
	): TextKind {
		val trimmed = originalText.trim()
		val words = trimmed.split(Regex("\\s+")).filter { it.isNotBlank() }

		if (SfxDictionary.looksLikeSfx(trimmed) && !balloonDetected) {
			return TextKind.SFX
		}
		if (balloonDetected) {
			return TextKind.SPEECH
		}
		if (isRectangularBox && words.size >= 3) {
			return TextKind.NARRATION
		}
		val ratio = box.width / box.height.coerceAtLeast(1f)
		val tallLarge = box.height > imageWidth * 0.08f && words.size <= 2
		if (tallLarge && (ratio > 2.6f || ratio < 0.7f)) {
			return TextKind.SFX
		}
		if (trimmed.contains(Regex("\\b(HP|MP|LV|LVL|ATK|DEF|EXP|QUEST|SKILL|STATUS|SYSTEM)\\b", RegexOption.IGNORE_CASE))) {
			return TextKind.UI
		}
		if (words.size <= 2 && trimmed.length <= 16 && !trimmed.contains('.') && !trimmed.contains('?')) {
			return if (SfxDictionary.lookup(trimmed, "ar") != null) TextKind.SFX else TextKind.SIGN
		}
		return TextKind.SPEECH
	}
}
