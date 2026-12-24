package org.koitharu.kotatsu.reader.ui.epub.translate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextShieldTest {

	@Test
	fun `restoreOrNull restores intact markers with spacing and case drift`() {
		val glossary = SeriesGlossary(
			series = "1",
			retainHonorifics = true,
			entries = listOf(
				GlossaryEntry("Tanaka", "تاناكا", GlossaryEntry.NAME),
				GlossaryEntry("Shadow Guild", "نقابة الظل", GlossaryEntry.TERM),
			),
		)
		val shield = TextShield.create(glossary, TranslationPrivacy())
		val shielded = shield.protect("Tanaka joined the Shadow Guild.")

		// Simulate an engine adding spaces and lowercasing the marker.
		val mangled = shielded.text.replace("QZ0ZQ", "q z 0 z q").replace("QZ1ZQ", "qz 1 zq")
		val restored = shield.restoreOrNull(mangled, shielded)

		assertEquals("تاناكا joined the نقابة الظل.", restored)
	}

	@Test
	fun `restoreOrNull returns null when a marker is dropped`() {
		val glossary = SeriesGlossary(
			series = "1",
			entries = listOf(GlossaryEntry("Hero", "البطل", GlossaryEntry.TERM)),
		)
		val shield = TextShield.create(glossary, TranslationPrivacy())
		val shielded = shield.protect("The Hero arrived.")

		assertNull(shield.restoreOrNull("وصل الشخص.", shielded))
	}

	@Test
	fun `restoreOrNull returns null when an unknown marker appears`() {
		val glossary = SeriesGlossary(
			series = "1",
			entries = listOf(GlossaryEntry("Hero", "البطل", GlossaryEntry.TERM)),
		)
		val shield = TextShield.create(glossary, TranslationPrivacy())
		val shielded = shield.protect("The Hero arrived.")

		assertNull(shield.restoreOrNull("${shielded.text} QZ9ZQ", shielded))
	}

	@Test
	fun `redacts links emails and long numbers before glossary terms`() {
		val glossary = SeriesGlossary(
			series = "1",
			entries = listOf(GlossaryEntry("example", "مثال", GlossaryEntry.TERM)),
		)
		val shield = TextShield.create(
			glossary,
			TranslationPrivacy(redactLinks = true, redactNumbers = true),
		)
		val original = "Visit https://example.com or test@example.org or call 1234567890 for example."
		val shielded = shield.protect(original)

		assertTrue(!shielded.text.contains("https://example.com"))
		assertTrue(!shielded.text.contains("test@example.org"))
		assertTrue(!shielded.text.contains("1234567890"))

		val restored = shield.restoreOrNull(shielded.text, shielded)
		assertEquals("Visit https://example.com or test@example.org or call 1234567890 for مثال.", restored)
	}

	@Test
	fun `series glossary json roundtrip and editor text parsing`() {
		val parsed = GlossaryText.parse(
			"""
			田中 => Tanaka | name
			Guild => النقابة
			さん => -san | honorific
			invalid line without arrow
			""".trimIndent(),
		)
		assertEquals(3, parsed.size)
		assertEquals(GlossaryEntry.NAME, parsed[0].kind)
		assertEquals(GlossaryEntry.TERM, parsed[1].kind)
		assertEquals(GlossaryEntry.HONORIFIC, parsed[2].kind)

		val glossary = SeriesGlossary(
			series = "42",
			title = "Sample",
			retainHonorifics = true,
			entries = parsed,
			updatedAt = 123L,
		)
		val roundTrip = SeriesGlossary.fromJson(glossary.toJson())
		assertNotNull(roundTrip)
		assertEquals("42", roundTrip?.series)
		assertEquals(true, roundTrip?.retainHonorifics)
		assertEquals(3, roundTrip?.entries?.size)
	}
}
