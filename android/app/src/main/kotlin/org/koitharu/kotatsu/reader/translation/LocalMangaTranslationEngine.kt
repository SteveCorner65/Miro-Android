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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.koitharu.kotatsu.reader.ui.epub.translate.GlossaryStore
import org.koitharu.kotatsu.reader.ui.epub.translate.TextShield
import org.koitharu.kotatsu.reader.ui.epub.translate.TranslationPrivacy
import java.io.Closeable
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

    sealed interface TranslationModelState {
        data object Unknown : TranslationModelState
        data object Checking : TranslationModelState
        data object Missing : TranslationModelState
        data object Downloading : TranslationModelState
        data object Ready : TranslationModelState
        data class Error(val detail: String?) : TranslationModelState
    }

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
    private val _modelState = MutableStateFlow<TranslationModelState>(TranslationModelState.Unknown)
    val modelState: StateFlow<TranslationModelState> = _modelState.asStateFlow()

    suspend fun isTranslationModelDownloaded(): Boolean = try {
        withTimeout(MODEL_STATUS_TIMEOUT_MS) {
            modelManager.isModelDownloaded(arabicModel).awaitResult()
        }
    } catch (_: TimeoutCancellationException) {
        throw TranslationOperationTimeoutException("Checking the translation model timed out.")
    }

    suspend fun refreshModelStatus(): Boolean {
        _modelState.value = TranslationModelState.Checking
        return try {
            val ready = isTranslationModelDownloaded()
            _modelState.value = if (ready) TranslationModelState.Ready else TranslationModelState.Missing
            ready
        } catch (cancelled: CancellationException) {
            if (_modelState.value == TranslationModelState.Checking) {
                _modelState.value = TranslationModelState.Unknown
            }
            throw cancelled
        } catch (error: Exception) {
            _modelState.value = TranslationModelState.Error(error.localizedMessage ?: error.javaClass.simpleName)
            false
        }
    }

    /**
     * The user explicitly starts this download, so Wi-Fi is recommended but not mandatory.
     * A timeout prevents the settings UI from remaining in a permanent busy state.
     */
    suspend fun downloadTranslationModel() {
        _modelState.value = TranslationModelState.Downloading
        try {
            withTimeout(MODEL_DOWNLOAD_TIMEOUT_MS) {
                translatorMutex.withLock {
                    val conditions = DownloadConditions.Builder().build()
                    translator.downloadModelIfNeeded(conditions).awaitResult()
                    check(isTranslationModelDownloaded()) {
                        "The Arabic translation model was not found after download completed."
                    }
                    _modelState.value = TranslationModelState.Ready
                }
            }
        } catch (cancelled: CancellationException) {
            _modelState.value = TranslationModelState.Missing
            throw if (cancelled is TimeoutCancellationException) TranslationDownloadTimeoutException() else cancelled
        } catch (error: Exception) {
            _modelState.value = TranslationModelState.Error(error.localizedMessage ?: error.javaClass.simpleName)
            throw error
        }
    }

    /** Removes the downloaded Arabic ML Kit model so users can free space or retry a clean install. */
    suspend fun deleteTranslationModel() {
        _modelState.value = TranslationModelState.Checking
        try {
            withTimeout(MODEL_STATUS_TIMEOUT_MS) {
                translatorMutex.withLock {
                    modelManager.deleteDownloadedModel(arabicModel).awaitResult()
                    val stillPresent = modelManager.isModelDownloaded(arabicModel).awaitResult()
                    _modelState.value = if (stillPresent) {
                        TranslationModelState.Error("The Arabic model could not be removed.")
                    } else {
                        TranslationModelState.Missing
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            _modelState.value = TranslationModelState.Unknown
            throw if (cancelled is TimeoutCancellationException) {
                TranslationOperationTimeoutException("Deleting the translation model timed out.")
            } else {
                cancelled
            }
        } catch (error: Exception) {
            _modelState.value = TranslationModelState.Error(error.localizedMessage ?: error.javaClass.simpleName)
            throw error
        }
    }

    /** Recognizes whole text blocks and normalizes line wrapping so translation retains sentence context. */
    suspend fun recognize(bitmap: Bitmap): List<RecognizedBlock> = try {
        withTimeout(OCR_TIMEOUT_MS) {
            require(!bitmap.isRecycled) { "The page bitmap has already been recycled." }
            val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitResult()
            result.textBlocks.mapNotNull { block ->
                val bounds = block.boundingBox ?: return@mapNotNull null
                val value = MangaPageRenderer.normalizeOcrText(block.text)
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
        blocks.map { block -> translateSingleLocked(block) }
    }

    private suspend fun translateSingleLocked(block: String): String {
        val trimmed = block.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            withTimeout(TRANSLATION_TIMEOUT_MS) {
                translator.translate(trimmed).awaitResult()
            }
        } catch (_: TimeoutCancellationException) {
            throw TranslationOperationTimeoutException("Text translation timed out.")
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
        val restored = translatorMutex.withLock {
            blocks.map { block ->
                val protected = shield.protect(block.text)
                val translated = translateSingleLocked(protected.text)
                shield.restoreOrNull(translated, protected) ?: translateSingleLocked(block.text)
            }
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
