package org.koitharu.kotatsu.reader.translation

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.nl.translate.TranslateRemoteModel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.Closeable
import org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryStore
import org.koitharu.kotatsu.reader.ui.epub.translate.TextShield
import org.koitharu.kotatsu.reader.ui.epub.translate.TranslationPrivacy
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device English-to-Arabic manga translation.
 * OCR is bundled with the app. The Arabic translation model is downloaded on demand.
 */
@Singleton
class LocalMangaTranslationEngine @Inject constructor(
    private val glossaryStore: GlossaryStore,
) : Closeable {

    data class RecognizedBlock(
        val text: String,
        val bounds: Rect,
    )

    data class PageTranslationResult(
        val bitmap: Bitmap,
        val translatedBlocks: Int,
        val skippedBlocks: Int,
        val totalBlocks: Int,
    )

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    private val translatorMutex = Mutex()
    private val modelManager = RemoteModelManager.getInstance()
    private val arabicModel = TranslateRemoteModel.Builder(TranslateLanguage.ARABIC).build()
    private val translatorDelegate = lazy {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.ENGLISH)
                .setTargetLanguage(TranslateLanguage.ARABIC)
                .build(),
        )
    }
    private val translator: Translator get() = translatorDelegate.value

    suspend fun isTranslationModelDownloaded(): Boolean = try {
        withTimeout(MODEL_STATUS_TIMEOUT_MS) {
            modelManager.isModelDownloaded(arabicModel).awaitResult()
        }
    } catch (_: TimeoutCancellationException) {
        throw TranslationOperationTimeoutException("Checking the translation model timed out.")
    }

    /**
     * The user explicitly starts this download, so Wi-Fi is recommended but not mandatory.
     * A timeout prevents the settings UI from remaining in a permanent busy state.
     */
    suspend fun downloadTranslationModel() {
        try {
            withTimeout(MODEL_DOWNLOAD_TIMEOUT_MS) {
                translatorMutex.withLock {
                    val conditions = DownloadConditions.Builder().build()
                    translator.downloadModelIfNeeded(conditions).awaitResult()
                    check(isTranslationModelDownloaded()) {
                        "The Arabic translation model was not found after download completed."
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            throw TranslationDownloadTimeoutException()
        }
    }

    /** Recognizes whole text blocks so translation retains more sentence context than line-by-line OCR. */
    suspend fun recognize(bitmap: Bitmap): List<RecognizedBlock> = try {
        withTimeout(OCR_TIMEOUT_MS) {
            require(!bitmap.isRecycled) { "The page bitmap has already been recycled." }
            val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitResult()
            result.textBlocks.mapNotNull { block ->
                val bounds = block.boundingBox ?: return@mapNotNull null
                val value = block.text.trim()
                if (value.isEmpty() || value.none(Char::isLetter)) {
                    null
                } else {
                    RecognizedBlock(value, Rect(bounds))
                }
            }
        }
    } catch (_: TimeoutCancellationException) {
        throw TranslationOperationTimeoutException("Text recognition timed out.")
    }

    /** Translates one OCR block at a time, preserving the matching visual region. */
    suspend fun translate(blocks: List<String>): List<String> = translatorMutex.withLock {
        blocks.map { block ->
            if (block.isBlank()) {
                ""
            } else {
                try {
                    withTimeout(TRANSLATION_TIMEOUT_MS) {
                        translator.translate(block.trim()).awaitResult()
                    }
                } catch (_: TimeoutCancellationException) {
                    throw TranslationOperationTimeoutException("Text translation timed out.")
                }
            }
        }
    }

    /**
     * Runs OCR, context-preserving block translation, then safe in-bubble lettering.
     * Regions whose surrounding background is not sufficiently uniform are left unchanged
     * instead of risking damage to the artwork.
     */
    suspend fun translatePage(bitmap: Bitmap, seriesId: Long? = null): PageTranslationResult {
        val blocks = recognize(bitmap)
        if (blocks.isEmpty()) {
            throw NoMangaTextFoundException()
        }
        val shield = TextShield.create(
            glossary = seriesId?.let(glossaryStore::get),
            privacy = TranslationPrivacy(),
        )
        val protectedBlocks = blocks.map { shield.protect(it.text) }
        val translated = translate(protectedBlocks.map { it.text })
        val restored = translated.mapIndexed { index, text ->
            shield.restore(text, protectedBlocks[index])
        }
        val rendered = withContext(Dispatchers.Default) {
            MangaPageRenderer.render(bitmap, blocks, restored)
        }
        if (rendered.translatedBlocks == 0) {
            rendered.bitmap.recycle()
            throw NoSafeTextRegionsException()
        }
        return PageTranslationResult(
            bitmap = rendered.bitmap,
            translatedBlocks = rendered.translatedBlocks,
            skippedBlocks = rendered.skippedBlocks,
            totalBlocks = rendered.totalBlocks,
        )
    }

    override fun close() {
        recognizer.close()
        if (translatorDelegate.isInitialized()) {
            translator.close()
        }
    }

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { continuation ->
        addOnSuccessListener { value ->
            if (continuation.isActive) continuation.resume(value)
        }
        addOnFailureListener { error ->
            if (continuation.isActive) continuation.resumeWithException(error)
        }
        addOnCanceledListener {
            continuation.cancel()
        }
    }

    companion object {
        private const val MODEL_STATUS_TIMEOUT_MS = 30_000L
        private const val MODEL_DOWNLOAD_TIMEOUT_MS = 10 * 60_000L
        private const val OCR_TIMEOUT_MS = 90_000L
        private const val TRANSLATION_TIMEOUT_MS = 45_000L
    }
}

class NoMangaTextFoundException : Exception("No readable text was detected on this page.")
class NoSafeTextRegionsException : Exception("Text was detected, but no region could be lettered without risking artwork damage.")

class TranslationDownloadTimeoutException : Exception("The translation model download timed out. Check the connection and retry.")
class TranslationOperationTimeoutException(message: String) : Exception(message)
