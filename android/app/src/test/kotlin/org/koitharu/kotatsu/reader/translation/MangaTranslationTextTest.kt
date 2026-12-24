package org.koitharu.kotatsu.reader.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MangaTranslationTextTest {

	@Test
	fun `normalizeOcrText joins wrapped lines while preserving paragraphs`() {
		val raw = "Hello\nworld!\r\n\r\nNext   line\nhere."
		assertEquals("Hello world!\n\nNext line here.", MangaPageRenderer.normalizeOcrText(raw))
	}

	@Test
	fun `normalizeDisplayText collapses repeated spaces and CRLF`() {
		val raw = "  مرحبا   بك\r\nفي\t\tميرو  "
		assertEquals("مرحبا بك\nفي ميرو", MangaPageRenderer.normalizeDisplayText(raw))
	}

	@Test
	fun `translation limits remain positive and internally consistent`() {
		assertTrue(MangaTranslationLimits.MAX_PAGE_PIXELS > 0L)
		assertEquals(
			MangaTranslationLimits.MAX_PAGE_PIXELS * 4L,
			MangaTranslationLimits.MAX_BITMAP_BYTES,
		)
		assertTrue(MangaTranslationLimits.MAX_COMPRESSED_IMAGE_BYTES > 0L)
		assertEquals(
			MangaTranslationLimits.MAX_BITMAP_BYTES * 2L,
			MangaTranslationLimits.MIN_FREE_RAM_BYTES,
		)
	}
}
