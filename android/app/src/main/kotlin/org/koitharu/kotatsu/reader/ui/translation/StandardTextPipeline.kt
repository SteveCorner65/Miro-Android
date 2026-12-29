package org.koitharu.kotatsu.reader.ui.translation

import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary
import java.util.Locale

/**
 * Deterministic pre- and post-processing pipeline for `Standard · Google Translate (unofficial fallback)`.
 *
 * Does NOT pretend Google Translate is an LLM. Instead, it removes the biggest real-world failure
 * modes observed in live endpoint benchmarks:
 * 1. OCR line-break hyphenation (`UNDER- STAND?` -> `UNDERSTAND?`), pipe-for-I (`|` -> `I`),
 *    zero-for-O inside ALL-CAPS words (`Y0U` -> `YOU`), and irregular multi-space gaps.
 * 2. Pure ALL-CAPS dialogue sentences normalized to sentence case (preserving acronyms & glossary
 *    terms) so Google Translate produces cleaner Arabic syntax.
 * 3. High-frequency English comic idioms rewritten or mapped directly to natural Arabic instead
 *    of literal nonsense (e.g. `Hold your horses` != `أمسك خيولك`, `Piece of cake` != `قطعة من الكعكة`,
 *    `Break a leg` != `كسر ساق`, `Cut me some slack` != `قطع لي بعض الركود`, `Spill the beans` != `انسكب الفاصوليا`).
 * 4. Post-translation cleanup of stray artifacts, Arabic punctuation, and safe check for leaked
 *    English/placeholder fragments.
 */
object StandardTextPipeline {

	/** Standalone idioms that translate cleanly to direct natural Arabic. */
	private val EXACT_IDIOMS_AR: Map<String, String> = mapOf(
		"piece of cake" to "أمر سهل جداً",
		"it's a piece of cake" to "إنه أمر سهل جداً",
		"a piece of cake" to "أمر سهل جداً",
		"break a leg" to "بالتوفيق!",
		"cut me some slack" to "خفّف عنّي قليلاً!",
		"give me a break" to "دعني وشأني!",
		"no way" to "مستحيل!",
		"i'm done for" to "انتهى أمري...",
		"we're done for" to "انتهى أمرنا...",
		"you're done for" to "انتهى أمرك!",
		"bring it on" to "هيّا، تقدّم!",
		"you're asking for it" to "أنت من جلبت هذا لنفسك!",
		"mind your own business" to "اهتم بشؤونك الخاصة!",
		"get a grip" to "تمالك نفسك!",
		"spill the beans" to "افصح عن الحقيقة!",
		"once in a blue moon" to "نادراً جداً",
		"bite the bullet" to "تحمّل الأمر!",
		"call it a day" to "لنكتفِ بهذا اليوم",
		"hit the road" to "لننطلق!",
		"better late than never" to "أن تصل متأخراً خير من ألا تصل",
		"you nailed it" to "أصبت تماماً!",
		"i'll pass" to "سأعتذر عن ذلك",
		"beat it" to "انصرف!",
		"back off" to "تراجع!",
		"hands off" to "ابتعد عني!",
		"shut up" to "اصمت!",
		"damn it" to "تباً!",
		"save it" to "احتفظ بكلامك",
		"suit yourself" to "كما تشاء",
		"never mind" to "لا يهم، انسَ الأمر",
		"my bad" to "هذا خطئي",
		"no hard feelings" to "لا ضغينة بيننا",
		"fair enough" to "حسناً، هذا منطقي",
		"long time no see" to "مرّ وقت طويل!",
		"knock it off" to "توقف عن هذا!",
		"you've got to be kidding me" to "لا بد أنك تمزح معي!",
		"are you kidding me" to "هل تمزح معي؟",
		"are you serious" to "هل أنت جاد؟",
		"i'm all ears" to "كلي آذان صاغية",
		"take it easy" to "خذ الأمر ببساطة",
		"hang in there" to "تماسك!",
		"watch your back" to "احترس!",
		"don't push your luck" to "لا تتمادَ!",
		"i've got your back" to "أنا أساندك!",
		"got it" to "فهمت!",
		"under-stand" to "أتفهم؟",
		"understood" to "مفهوم",
		"you bastard" to "أيها الوغد!",
		"what the hell" to "ماذا بحق الجحيم؟",
		"what the heck" to "ما هذا بحق السماء؟",
		"hold on" to "انتظر لحظة!",
		"come on" to "هيّا!",
		"so what" to "وماذا في ذلك؟",
		"who cares" to "من يهتم؟",
	)

	/** Inline idiom rewrites applied BEFORE sending to Google Translate so meaning survives inside longer sentences. */
	private val INLINE_IDIOM_REWRITES: List<Pair<Regex, String>> = listOf(
		Regex("(?i)\\bhold your horses\\b") to "slow down and wait",
		Regex("(?i)\\bpiece of cake\\b") to "very easy task",
		Regex("(?i)\\bcut me some slack\\b") to "go easy on me",
		Regex("(?i)\\bgive me a break\\b") to "stop being unreasonable",
		Regex("(?i)\\bbreak a leg\\b") to "good luck",
		Regex("(?i)\\bspill the beans\\b") to "reveal the secret",
		Regex("(?i)\\bonce in a blue moon\\b") to "very rarely",
		Regex("(?i)\\bcost an arm and a leg\\b") to "extremely expensive",
		Regex("(?i)\\bunder the weather\\b") to "feeling sick",
		Regex("(?i)\\bout of the blue\\b") to "suddenly without warning",
		Regex("(?i)\\bspeak of the devil\\b") to "just as we were talking about them",
		Regex("(?i)\\blet the cat out of the bag\\b") to "revealed the secret",
		Regex("(?i)\\bget a grip\\b") to "control yourself",
		Regex("(?i)\\bi['’]m done for\\b") to "I am finished and doomed",
		Regex("(?i)\\bwe['’]re done for\\b") to "we are finished and doomed",
		Regex("(?i)\\byou['’]re asking for it\\b") to "you are provoking trouble",
		Regex("(?i)\\bbring it on\\b") to "come and fight me",
		Regex("(?i)\\bwatch your back\\b") to "be careful behind you",
		Regex("(?i)\\bdon['’]t push your luck\\b") to "do not take too many risks",
		Regex("(?i)\\bi['’]ve got your back\\b") to "I will protect and support you",
		Regex("(?i)\\bknock it off\\b") to "stop doing that",
		Regex("(?i)\\bno hard feelings\\b") to "no anger between us",
		Regex("(?i)\\bsuit yourself\\b") to "do as you wish",
		Regex("(?i)\\bmy bad\\b") to "my mistake",
		Regex("(?i)\\bwrap my head around\\b") to "fully understand",
		Regex("(?i)\\bwrap your head around\\b") to "fully understand",
		Regex("(?i)\\bhit the road\\b") to "start leaving now",
		Regex("(?i)\\bcall it a day\\b") to "stop working for today",
		Regex("(?i)\\bbite the bullet\\b") to "endure the hard situation",
		Regex("(?i)\\bkeep an eye on\\b") to "watch closely",
		Regex("(?i)\\bmake up your mind\\b") to "decide right now",
		Regex("(?i)\\boff the hook\\b") to "free from blame",
		Regex("(?i)\\bpull yourself together\\b") to "calm down and recover",
		Regex("(?i)\\bsee eye to eye\\b") to "agree completely",
		Regex("(?i)\\btake a hint\\b") to "understand the subtle clue",
		Regex("(?i)\\bthat['’]s the last straw\\b") to "I cannot tolerate this anymore",
		Regex("(?i)\\bunder-\\s*stand\\b") to "understand",
	)

	private val ACRONYMS = setOf(
		"HP", "MP", "SP", "XP", "EXP", "LV", "LVL", "AP", "DP", "CP", "ATK", "DEF", "STR", "AGI", "INT", "VIT", "LUK",
		"OK", "TV", "PC", "AI", "VR", "ID", "VIP", "CEO", "DNA", "RPM", "SSS", "SS", "SR", "SSR", "UR", "NPC", "RPG", "PVP", "PVE", "SOS", "USA", "UK",
	)

	/**
	 * Checks whether [raw] maps directly to a curated comic idiom (with preserved punctuation).
	 * Returns null if not an exact standalone idiom.
	 */
	fun exactIdiomArabic(raw: String, targetLanguage: String): String? {
		if (targetLanguage.substringBefore('-').lowercase(Locale.ROOT) != "ar") return null
		val cleaned = repairOcrNoise(raw).trim()
		if (cleaned.isEmpty() || cleaned.length > 42) return null
		val hasQuestion = cleaned.endsWith('?')
		val hasExclaim = cleaned.contains('!')
		val hasEllipsis = cleaned.contains("...") || cleaned.contains('…')
		val key = cleaned.lowercase(Locale.ROOT)
			.replace('’', '\'')
			.replace(Regex("[^a-z'\\s-]"), "")
			.replace(Regex("\\s+"), " ")
			.trim()
		val hit = EXACT_IDIOMS_AR[key] ?: return null
		val base = hit.trimEnd('!', '؟', '.', '…')
		return when {
			hasQuestion && hasExclaim -> "$base؟!"
			hasQuestion -> "$base؟"
			hasExclaim -> "$base!"
			hasEllipsis -> "$base..."
			else -> hit
		}
	}

	/** Fixes common comic OCR glitches before translation. */
	fun repairOcrNoise(raw: String): String {
		var s = raw
			.replace('\u2018', '\'')
			.replace('\u2019', '\'')
			.replace('\u201C', '"')
			.replace('\u201D', '"')
			.replace('\u2014', '-')
			.replace('\u2013', '-')
			.replace(Regex("\\s+"), " ")
			.trim()
		if (s.isEmpty()) return s

		// Rejoin hyphenated OCR line breaks: "UNDER- STAND?" -> "UNDERSTAND?", "im- possible" -> "impossible".
		s = s.replace(Regex("([A-Za-z]{2,})-\\s+([A-Za-z]{2,})")) { m ->
			"${m.groupValues[1]}${m.groupValues[2]}"
		}
		// Standalone vertical bar mistaken for pronoun "I".
		s = s.replace(Regex("(?<=^|\\s)\\|(?=\\s|$|['.,!?])"), "I")
		// Vertical bar inside ASCII word ("T|ME" -> "TIME", "l|ke" -> "like").
		s = s.replace(Regex("(?<=[A-Za-z])\\|(?=[A-Za-z])"), "I")
		// Zero mistaken for letter O inside uppercase comic words ("Y0U" -> "YOU", "D0N'T" -> "DON'T").
		s = s.replace(Regex("\\b[A-Z]*0[A-Z']*\\b")) { m ->
			if (m.value.any { it.isLetter() }) m.value.replace('0', 'O') else m.value
		}
		// Collapse duplicated punctuation noise like "!!!!" -> "!!" and "...." -> "...".
		s = s.replace(Regex("!{3,}"), "!!")
		s = s.replace(Regex("\\?{3,}"), "??")
		s = s.replace(Regex("\\.{4,}"), "...")
		return s.trim()
	}

	/**
	 * Full pre-processing for Standard Google Translate:
	 * repairs OCR noise, rewrites literal English idioms into unambiguous English, and converts
	 * pure ALL-CAPS dialogue into natural sentence case while preserving acronyms & glossary names.
	 */
	fun preprocessForGoogle(
		raw: String,
		targetLanguage: String,
		glossary: SeriesGlossary? = null,
	): String {
		var s = repairOcrNoise(raw)
		if (s.isEmpty()) return s

		if (targetLanguage.substringBefore('-').lowercase(Locale.ROOT) == "ar") {
			for ((pattern, rewrite) in INLINE_IDIOM_REWRITES) {
				s = pattern.replace(s, rewrite)
			}
		}

		// Convert pure ALL-CAPS Latin sentences to sentence case (preserves acronyms & glossary terms).
		val letters = s.filter { it in 'A'..'Z' || it in 'a'..'z' }
		val allCaps = letters.length >= 4 && letters.all { it.isUpperCase() }
		if (allCaps) {
			val glossaryWords = glossary?.entries.orEmpty()
				.flatMap { it.source.split(Regex("\\s+")) }
				.filter { it.isNotBlank() }
				.associateBy { it.lowercase(Locale.ROOT) }
			val sb = StringBuilder(s.length)
			var capitalizeNext = true
			val tokens = Regex("([A-Za-z']+)|([^A-Za-z']+)").findAll(s)
			for (tok in tokens) {
				val part = tok.value
				if (part[0].isLetter()) {
					val upper = part.uppercase(Locale.ROOT)
					val lower = part.lowercase(Locale.ROOT)
					val outWord = when {
						upper == "I" || upper.startsWith("I'") -> "I" + lower.substring(1)
						upper in ACRONYMS -> upper
						lower in glossaryWords -> glossaryWords[lower]!!
						capitalizeNext -> lower.replaceFirstChar { it.uppercaseChar() }
						else -> lower
					}
					sb.append(outWord)
					capitalizeNext = false
				} else {
					sb.append(part)
					if (part.contains('.') || part.contains('!') || part.contains('?')) {
						capitalizeNext = true
					}
				}
			}
			s = sb.toString()
		}
		return s.trim()
	}

	/**
	 * Lightweight deterministic Arabic post-processing:
	 * normalizes punctuation and applies unambiguous exact-phrase fixes for common awkward Google artifacts.
	 * Does NOT blindly guess gender when unknown.
	 */
	fun postprocessArabic(translated: String, targetLanguage: String): String {
		var out = ArabicTextRules.normalizeOutput(ArabicTextRules.stripModelArtifacts(translated), targetLanguage)
		if (targetLanguage.substringBefore('-').lowercase(Locale.ROOT) != "ar" || out.isEmpty()) return out

		out = out
			.replace("أمسك خيولك", "تمهّل")
			.replace("قطعة من الكعكة", "أمر سهل جداً")
			.replace("كسر ساق", "بالتوفيق")
			.replace("انسكب الفاصوليا", "افصح عن الحقيقة")
			.replace("مرة واحدة في القمر الأزرق", "نادراً جداً")
			.replace("قطع لي بعض الركود", "خفّف عنّي قليلاً")
			.replace("الحصول على قبضة", "تمالك نفسك")
			.replace("لقد انتهيت من أجل", "انتهى أمري")
			.replace("با-تفريغ", "خفقة!")
			.replace(Regex("(^|\\s)كسر!"), "$1تصدّع!")
		return out.replace(Regex("\\s+"), " ").trim()
	}
}
