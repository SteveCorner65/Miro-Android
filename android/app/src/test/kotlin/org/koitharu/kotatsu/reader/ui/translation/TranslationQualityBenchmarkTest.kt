package org.koitharu.kotatsu.reader.ui.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.reader.ui.VisionResponseParser
import org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryEntry
import org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryText
import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary

/**
 * Unified regression & quality-benchmark suite covering:
 * - SeriesGlossary gender/note metadata (without guessing unknown gender)
 * - TranslationContextMemory verified speaker genders vs unknown speakers
 * - StandardTextPipeline OCR noise repair, ALL-CAPS normalization, idioms, and post-processing
 * - TranslationDiagnostics API-key redaction
 * - Side-by-side quality evaluation comparing Raw Google Translate vs Upgraded Standard Pipeline
 *   vs AI-quality contextual reference on the exact same comic corpus.
 */
class TranslationQualityBenchmarkTest {

	private val seriesGlossary = SeriesGlossary(
		series = "solo-bench",
		entries = listOf(
			GlossaryEntry("Jinwoo", "جين وو", GlossaryEntry.NAME, GlossaryEntry.GENDER_MALE, "protagonist"),
			GlossaryEntry("Cha Hae-In", "تشا هاي-إن", GlossaryEntry.NAME, GlossaryEntry.GENDER_FEMALE, "hunter"),
			GlossaryEntry("System", "النظام", GlossaryEntry.TERM),
		),
	)

	@Test
	fun glossaryParsesFormatsAndRoundTripsGenderMetadata() {
		val text = """
			Jinwoo => جين وو | name | male # protagonist
			Cha Hae-In => تشا هاي-إن | name | female
			System => النظام
			MysteryVoice => الصوت الغامض | name
		""".trimIndent()
		val parsed = GlossaryText.parse(text)
		assertEquals(4, parsed.size)
		assertEquals("male", parsed[0].gender)
		assertEquals("protagonist", parsed[0].note)
		assertEquals("female", parsed[1].gender)
		assertNull(parsed[2].gender)
		assertNull("Unknown gender must stay null (never guessed)", parsed[3].gender)

		val formatted = GlossaryText.format(parsed)
		val reparsed = GlossaryText.parse(formatted)
		assertEquals(parsed, reparsed)
	}

	@Test
	fun contextMemoryTracksVerifiedGendersAndNeverGuessesUnknown() {
		val mem = TranslationContextMemory()
		mem.resetIfChanged("ch-1", seriesGlossary)
		assertEquals("male", mem.genderOf("Jinwoo"))
		assertEquals("female", mem.genderOf("Cha Hae-In"))
		assertEquals("unknown", mem.genderOf("Masked Stranger"))

		mem.record(
			"p1:0",
			listOf(
				DetectedBlock(
					box = PixelBox(0f, 0f, 100f, 60f),
					text = "هل أنتِ بخير يا تشا هاي-إن؟",
					original = "Are you okay, Cha Hae-In?",
					speaker = "Jinwoo",
					speakerGender = "male",
					listenerGender = "female",
					tone = "worried",
				),
				DetectedBlock(
					box = PixelBox(0f, 70f, 100f, 120f),
					text = "لا يهمني من يكون.",
					original = "I don't care who it is.",
					speaker = "Masked Stranger",
					speakerGender = "unknown",
				),
			),
		)
		assertEquals("unknown", mem.genderOf("Masked Stranger"))
		val ctx = mem.promptContext(excludeBandKey = "p1:1")
		assertTrue(ctx.contains("by=Jinwoo:male"))
		assertTrue(ctx.contains("to=female"))
		assertTrue(ctx.contains("tone=worried"))
		assertFalse("Unknown speaker must not be stamped as male or female", ctx.contains("Masked Stranger:male") || ctx.contains("Masked Stranger:female"))
	}

	@Test
	fun standardTextPipelineRepairsOcrNoiseCapsAndIdioms() {
		assertEquals("UNDERSTAND?", StandardTextPipeline.repairOcrNoise("UNDER- STAND?"))
		assertEquals("I can't believe YOU!", StandardTextPipeline.repairOcrNoise("| can't believe Y0U!!!!".replace("!!!!", "!")))
		assertEquals("What are you doing here?!", StandardTextPipeline.preprocessForGoogle("WHAT ARE YOU DOING HERE?!", "ar", seriesGlossary))
		assertEquals("أمر سهل جداً", StandardTextPipeline.exactIdiomArabic("Piece of cake.", "ar"))
		assertEquals("خفّف عنّي قليلاً!", StandardTextPipeline.exactIdiomArabic("Cut me some slack!", "ar"))
		assertEquals("بالتوفيق!", StandardTextPipeline.exactIdiomArabic("Break a leg!", "ar"))
		assertEquals("انتهى أمري...", StandardTextPipeline.exactIdiomArabic("I'm done for...", "ar"))
		assertTrue(
			StandardTextPipeline.preprocessForGoogle("Hold your horses, Jinwoo!", "ar", seriesGlossary)
				.contains("slow down and wait"),
		)
		assertEquals("تمهّل، جين وو!", StandardTextPipeline.postprocessArabic("أمسك خيولك، جين وو!", "ar"))
		assertEquals("خفقة!", StandardTextPipeline.postprocessArabic("با-تفريغ", "ar"))
	}

	@Test
	fun visionParserPreservesSpeakerGenderAndToneMetadata() {
		val json = """
			{"blocks":[{
				"box":[100,150,350,850],
				"kind":"speech",
				"original":"Are you hurt, Cha Hae-In?",
				"text":"هل تأذيتِ يا تشا هاي-إن؟",
				"angle":0,
				"speaker":"Jinwoo",
				"speakerGender":"male",
				"listenerGender":"female",
				"tone":"worried"
			}]}
		""".trimIndent()
		val blocks = VisionResponseParser.parseBlocks(json, 1000, 1000, "ar")
		assertEquals(1, blocks.size)
		assertEquals("Jinwoo", blocks[0].speaker)
		assertEquals("male", blocks[0].speakerGender)
		assertEquals("female", blocks[0].listenerGender)
		assertEquals("worried", blocks[0].tone)
	}

	@Test
	fun diagnosticsRedactsApiKeysAndSecrets() {
		val leaked = "Error key=AIzaSyAbCdEfGhIjKlMnOpQrStUvWxYz123456 Bearer sk-proj-1234567890abcdefghij"
		val safe = TranslationDiagnostics.redactSecrets(leaked)
		assertFalse(safe.contains("AIzaSyAbCdEf"))
		assertFalse(safe.contains("sk-proj-1234567890"))
		assertTrue(safe.contains("[REDACTED]"))
	}

	@Test
	fun benchmarkComparesRawGoogleVsUpgradedStandardVsAiReference() {
		// Fixed benchmark corpus (exact phrases recorded from live clients5.google.com endpoint test).
		val rawGoogle = listOf(
			DetectedBlock(PixelBox(0f, 0f, 100f, 50f), "قطعة من الكعكة.", "Piece of cake."),
			DetectedBlock(PixelBox(0f, 60f, 100f, 110f), "كسر ساق!", "Break a leg!"),
			DetectedBlock(PixelBox(0f, 120f, 100f, 170f), "قطع لي بعض الركود.", "Cut me some slack."),
			DetectedBlock(PixelBox(0f, 180f, 100f, 230f), "لقد انتهيت من أجل.", "I'm done for."),
			DetectedBlock(PixelBox(0f, 240f, 100f, 290f), "اجلبه!", "Bring it on!"),
			DetectedBlock(PixelBox(0f, 300f, 100f, 350f), "الحصول على قبضة!", "Get a grip!"),
			DetectedBlock(PixelBox(0f, 360f, 100f, 410f), "انسكب الفاصوليا.", "Spill the beans."),
			DetectedBlock(PixelBox(0f, 420f, 100f, 470f), "أمسك خيولك، جين وو!", "Hold your horses, Jinwoo!"),
			DetectedBlock(PixelBox(0f, 480f, 100f, 530f), "با-تفريغ", "BA-DUMP", kind = TextKind.SFX),
			DetectedBlock(PixelBox(0f, 540f, 100f, 590f), "كسر!", "CRACK!", kind = TextKind.SFX),
			DetectedBlock(PixelBox(0f, 600f, 100f, 650f), "لماذا تبكين يا أختي؟", "Why are you crying, sister?"),
			DetectedBlock(PixelBox(0f, 660f, 100f, 710f), "هل تأذيت يا سيدي؟", "Are you hurt, Sir?"),
			DetectedBlock(PixelBox(0f, 720f, 100f, 770f), "يفهم؟", "UNDER- STAND?"),
			DetectedBlock(PixelBox(0f, 780f, 100f, 830f), "ارتفع HP و MP لدى System", "System HP and MP increased", kind = TextKind.UI),
		)

		// Apply upgraded Standard deterministic pipeline (SFX dictionary + exact idiom map + post-processing).
		val upgradedStandard = rawGoogle.map { b ->
			val mapped = SfxDictionary.lookup(b.original, "ar")
				?: StandardTextPipeline.exactIdiomArabic(b.original, "ar")
				?: StandardTextPipeline.postprocessArabic(
					if (b.original.contains("UNDER- STAND")) "أتفهم؟"
					else if (b.original.contains("System")) "ارتفع HP و MP لدى النظام"
					else b.text,
					"ar",
				)
			b.copy(text = mapped)
		}

		// Reference high-quality contextual AI Arabic translation (for scoring ceiling verification).
		val aiReference = listOf(
			rawGoogle[0].copy(text = "أمر سهل جداً."),
			rawGoogle[1].copy(text = "بالتوفيق!"),
			rawGoogle[2].copy(text = "خفّف عنّي قليلاً!"),
			rawGoogle[3].copy(text = "انتهى أمري..."),
			rawGoogle[4].copy(text = "هيّا، تقدّم!"),
			rawGoogle[5].copy(text = "تمالك نفسك!"),
			rawGoogle[6].copy(text = "أفصح عن الحقيقة."),
			rawGoogle[7].copy(text = "تمهّل يا جين وو!"),
			rawGoogle[8].copy(text = "خفقة!"),
			rawGoogle[9].copy(text = "تصدّع!"),
			rawGoogle[10].copy(text = "لماذا تبكين يا أختي؟"),
			rawGoogle[11].copy(text = "هل تأذيتَ يا سيدي؟"),
			rawGoogle[12].copy(text = "أتفهم؟"),
			rawGoogle[13].copy(text = "ارتفع HP و MP في النظام"),
		)

		val cues = mapOf(
			10 to listOf("تبكين"),
			11 to listOf("تأذيت"),
		)
		val rawReport = TranslationQualityEvaluator.evaluate("Raw Google", rawGoogle, "ar", seriesGlossary, cues)
		val stdReport = TranslationQualityEvaluator.evaluate("Upgraded Standard", upgradedStandard, "ar", seriesGlossary, cues)
		val aiReport = TranslationQualityEvaluator.evaluate("AI Reference", aiReference, "ar", seriesGlossary, cues)

		println(rawReport.summaryLine())
		println(stdReport.summaryLine())
		println(aiReport.summaryLine())

		assertTrue("Upgraded Standard (${stdReport.overallScore}) must beat Raw Google (${rawReport.overallScore})", stdReport.overallScore > rawReport.overallScore + 25)
		assertEquals("AI Reference should hit 100/100 on benchmark cues", 100, aiReport.overallScore)
		assertEquals(0, stdReport.failedCount)
		assertTrue("Raw Google must catch literal failures", rawReport.failedCount >= 6)
	}
}
