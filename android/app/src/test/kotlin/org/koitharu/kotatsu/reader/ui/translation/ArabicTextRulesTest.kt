package org.koitharu.kotatsu.reader.ui.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryEntry
import org.koitharu.kotatsu.reader.ui.epub.translate.SeriesGlossary

class ArabicTextRulesTest {

	@Test
	fun normalizeOutputConvertsArabicPunctuationWithoutBreakingNumbers() {
		val input = "What? Wait, I have 1,000 gold; really?"
		assertEquals(input, ArabicTextRules.normalizeOutput(input, "en"))

		val arabic = "هل أنت متأكد? نعم, معي 1,000 قطعة; لنذهب!"
		val normalized = ArabicTextRules.normalizeOutput(arabic, "ar")
		assertEquals("هل أنت متأكد؟ نعم، معي 1,000 قطعة؛ لنذهب!", normalized)
	}

	@Test
	fun rtlDetectionCoversTargetLanguages() {
		assertTrue(ArabicTextRules.isRtlLanguage("ar"))
		assertTrue(ArabicTextRules.isRtlLanguage("ar-EG"))
		assertTrue(ArabicTextRules.isRtlLanguage("fa"))
		assertTrue(ArabicTextRules.isRtlLanguage("ur"))
		assertTrue(ArabicTextRules.isRtlLanguage("he"))
		assertFalse(ArabicTextRules.isRtlLanguage("en"))
		assertFalse(ArabicTextRules.isRtlLanguage("ja"))
		assertFalse(ArabicTextRules.isRtlLanguage("ko"))
	}

	@Test
	fun sfxDictionaryHandlesExactElongatedAndRepeatedSounds() {
		assertEquals("بوم!", SfxDictionary.lookup("BOOM", "ar"))
		assertEquals("بوم!", SfxDictionary.lookup("boooooom!", "ar"))
		assertEquals("ووش!", SfxDictionary.lookup("WHOOOOSH", "ar"))
		assertEquals("تنهد...", SfxDictionary.lookup("Sigh...", "ar"))
		assertEquals("شهقة!", SfxDictionary.lookup("GASP!", "ar"))
		assertEquals("طخ!", SfxDictionary.lookup("SLAM", "ar"))
		assertEquals("خفقة!", SfxDictionary.lookup("Ba-dump!", "ar"))
		assertEquals("بام بام!", SfxDictionary.lookup("BAM BAM!", "ar"))
		assertNull(SfxDictionary.lookup("I will defeat you tomorrow", "ar"))
		assertNull(SfxDictionary.lookup("BOOM", "fr"))
	}

	@Test
	fun glossaryProtectorMatchesWholeWordsAndSurvivesSpacesAndCaseChanges() {
		val glossary = SeriesGlossary(
			series = "1",
			entries = listOf(
				GlossaryEntry("System", "النظام", GlossaryEntry.TERM),
				GlossaryEntry("Jinwoo", "جين وو", GlossaryEntry.NAME),
			),
		)
		val protector = GlossaryProtector(glossary)
		val shielded = protector.protect(listOf("Jinwoo checked the System systematically."))
		// "systematically" must NOT be replaced, while "Jinwoo" and "System" MUST be replaced.
		assertTrue(shielded.lines[0].contains("systematically"))
		assertFalse(shielded.lines[0].contains("Jinwoo"))
		// Simulate Google Translate adding spaces & changing casing of whatever placeholders were emitted.
		val tokens = Regex("QZ(\\d+)ZQ").findAll(shielded.lines[0]).map { it.groupValues[1] }.toList()
		assertEquals("Expected two glossary placeholders", 2, tokens.size)
		val mangled = listOf("تفحّص qz ${tokens[0]} zq حالة QZ ${tokens[1]} ZQ بشكل منهجي.")
		val restored = shielded.restore(mangled)
		assertEquals("تفحّص جين وو حالة النظام بشكل منهجي.", restored[0])
	}

	@Test
	fun validatorFlagsBadTranslationsAndAllowsGlossaryAndGameAbbreviations() {
		val glossary = SeriesGlossary(
			series = "1",
			entries = listOf(GlossaryEntry("Shadow Monarch", "Shadow Monarch", GlossaryEntry.TERM)),
		)
		val blocks = listOf(
			DetectedBlock(PixelBox(0f, 0f, 100f, 50f), text = "مرحباً يا صديقي!", original = "Hello my friend!"),
			DetectedBlock(PixelBox(0f, 60f, 100f, 110f), text = "", original = "Don't move!"),
			DetectedBlock(PixelBox(0f, 120f, 100f, 170f), text = "Hello there!", original = "Hello there!"),
			DetectedBlock(PixelBox(0f, 180f, 100f, 230f), text = "انظر إلى QZ0ZQ بسرعة", original = "Look at him quickly"),
			DetectedBlock(PixelBox(0f, 240f, 100f, 290f), text = "لقد وصلنا into the dungeon أخيراً", original = "We arrived into the dungeon finally"),
			DetectedBlock(PixelBox(0f, 300f, 100f, 350f), text = "ارتفع HP و MP لدى Shadow Monarch إلى Lv 99", original = "HP and MP rose for Shadow Monarch to Lv 99", kind = TextKind.UI),
			DetectedBlock(PixelBox(0f, 360f, 100f, 410f), text = "هل سمعت ذلك؟", original = "아니 들었어?"),
		)
		val issues = TranslationValidator.validate(blocks, "ar", glossary)
		val byIndex = issues.associateBy { it.index }

		assertNull("Clean Arabic dialogue should pass", byIndex[0])
		assertEquals(ValidationIssue.IssueCode.EMPTY, byIndex[1]?.code)
		assertEquals(ValidationIssue.IssueCode.UNTRANSLATED_SOURCE, byIndex[2]?.code)
		assertEquals(ValidationIssue.IssueCode.PLACEHOLDER_LEAK, byIndex[3]?.code)
		assertEquals(ValidationIssue.IssueCode.MIXED_SCRIPT, byIndex[4]?.code)
		assertNull("UI abbreviations and glossary names should be allowed", byIndex[5])
		assertNull("Translated Korean should pass", byIndex[6])
		assertNotEquals(byIndex[2]?.code, byIndex[4]?.code)
	}

	@Test
	fun regionClassifierDistinguishesSfxNarrationAndSpeech() {
		assertEquals(
			TextKind.SFX,
			RegionClassifier.classify("BOOM!", PixelBox(0f, 0f, 180f, 90f), balloonDetected = false, isRectangularBox = false, imageWidth = 800),
		)
		assertEquals(
			TextKind.SPEECH,
			RegionClassifier.classify("BOOM!", PixelBox(0f, 0f, 180f, 90f), balloonDetected = true, isRectangularBox = false, imageWidth = 800),
		)
		assertEquals(
			TextKind.NARRATION,
			RegionClassifier.classify("Three years after the gate opened.", PixelBox(0f, 0f, 300f, 80f), balloonDetected = false, isRectangularBox = true, imageWidth = 800),
		)
		assertEquals(
			TextKind.UI,
			RegionClassifier.classify("LV 12 STATUS HP 500", PixelBox(0f, 0f, 240f, 70f), balloonDetected = false, isRectangularBox = false, imageWidth = 800),
		)
	}

	@Test
	fun contextMemoryRecordsDeduplicatesAndRespectsLimit() {
		val memory = TranslationContextMemory(maxEntries = 3, maxChars = 400)
		memory.resetIfChanged("ch1")
		memory.record("b1", listOf(DetectedBlock(PixelBox(0f, 0f, 10f, 10f), "مرحباً", "Hello")))
		memory.record("b2", listOf(DetectedBlock(PixelBox(0f, 0f, 10f, 10f), "بوم!", "BOOM", kind = TextKind.SFX))) // skipped short SFX
		memory.record("b3", listOf(DetectedBlock(PixelBox(0f, 0f, 10f, 10f), "من أنت؟", "Who are you?")))
		memory.record("b1", listOf(DetectedBlock(PixelBox(0f, 0f, 10f, 10f), "أهلاً", "Hi"))) // replaces b1

		val ctx = memory.promptContext(excludeBandKey = "b9")
		assertNotNull(ctx)
		assertTrue(ctx.contains("أهلاً"))
		assertFalse(ctx.contains("مرحباً"))
		assertFalse(ctx.contains("بوم!"))
		assertTrue(ctx.contains("من أنت؟"))
	}
}
