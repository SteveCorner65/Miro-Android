package org.koitharu.kotatsu.reader.translation

/** Memory limits shared by page decoding and translation rendering. */
object MangaTranslationLimits {
    const val MAX_PAGE_PIXELS = 8_000_000L
    const val MAX_BITMAP_BYTES = MAX_PAGE_PIXELS * 4L
    const val MAX_COMPRESSED_IMAGE_BYTES = 32L * 1024L * 1024L
    const val MIN_FREE_RAM_BYTES = MAX_BITMAP_BYTES * 2L
}
