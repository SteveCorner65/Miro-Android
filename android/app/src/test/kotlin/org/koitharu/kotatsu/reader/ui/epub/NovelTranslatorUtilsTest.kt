package org.koitharu.kotatsu.reader.ui.epub

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NovelTranslatorUtilsTest {

	@Test
	fun `detects RTL target languages including regional tags`() {
		assertTrue(NovelTranslator.isRtlLanguage("ar"))
		assertTrue(NovelTranslator.isRtlLanguage("AR"))
		assertTrue(NovelTranslator.isRtlLanguage("ar-IQ"))
		assertTrue(NovelTranslator.isRtlLanguage("fa"))
		assertTrue(NovelTranslator.isRtlLanguage("he"))
		assertTrue(NovelTranslator.isRtlLanguage("ur-PK"))

		assertFalse(NovelTranslator.isRtlLanguage("en"))
		assertFalse(NovelTranslator.isRtlLanguage("ja"))
		assertFalse(NovelTranslator.isRtlLanguage("ko"))
		assertFalse(NovelTranslator.isRtlLanguage("fr"))
	}
}
