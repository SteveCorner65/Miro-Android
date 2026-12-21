package org.koitharu.kotatsu.reader.translation

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MangaPageRendererTest {

    @Test
    fun rendersArabicTextWhenTheReplacementAreaHasAUniformBackground() {
        val source = Bitmap.createBitmap(480, 800, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.WHITE)
        }
        try {
            val result = MangaPageRenderer.render(
                source = source,
                blocks = listOf(
                    LocalMangaTranslationEngine.RecognizedBlock(
                        text = "HELLO THERE",
                        bounds = Rect(120, 280, 360, 340),
                    ),
                ),
                translations = listOf("مرحباً بك"),
            )
            try {
                assertEquals(1, result.translatedBlocks)
                assertEquals(0, result.skippedBlocks)
                assertEquals(1, result.totalBlocks)
                assertNotSame(source, result.bitmap)
            } finally {
                result.bitmap.recycle()
            }
        } finally {
            source.recycle()
        }
    }

    @Test
    fun leavesComplexArtworkUntouchedWhenBackgroundIsNotUniform() {
        val source = Bitmap.createBitmap(480, 800, Bitmap.Config.ARGB_8888)
        for (y in 0 until source.height) {
            for (x in 0 until source.width) {
                val value = ((x * 37 + y * 19) and 0xFF)
                source.setPixel(x, y, Color.rgb(value, value, value))
            }
        }
        try {
            val result = MangaPageRenderer.render(
                source = source,
                blocks = listOf(
                    LocalMangaTranslationEngine.RecognizedBlock(
                        text = "A LINE OVER ART",
                        bounds = Rect(120, 280, 360, 340),
                    ),
                ),
                translations = listOf("نص فوق الرسم"),
            )
            try {
                assertEquals(0, result.translatedBlocks)
                assertEquals(1, result.skippedBlocks)
                assertEquals(1, result.totalBlocks)
            } finally {
                result.bitmap.recycle()
            }
        } finally {
            source.recycle()
        }
    }
}
