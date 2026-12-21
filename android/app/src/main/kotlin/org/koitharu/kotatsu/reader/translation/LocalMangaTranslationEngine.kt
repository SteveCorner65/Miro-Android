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
import java.io.Closeable
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * On-device English-to-Arabic manga text pipeline.
 * OCR uses the bundled Latin recognizer and works offline. The translation model
 * must be downloaded once before translation can work offline.
 */
@Singleton
class LocalMangaTranslationEngine @Inject constructor() : Closeable {

	data class RecognizedLine(
		val text: String,
		val bounds: Rect,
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

	suspend fun isTranslationModelDownloaded(): Boolean =
		modelManager.isModelDownloaded(arabicModel).awaitResult()

	/** Downloads the translation model over Wi-Fi; no model is downloaded automatically. */
	suspend fun downloadTranslationModel() {
		val conditions = DownloadConditions.Builder().requireWifi().build()
		translatorMutex.withLock {
			translator.downloadModelIfNeeded(conditions).awaitResult()
		}
	}

	/** Recognizes English/Latin text and keeps each line's position on the source image. */
	suspend fun recognize(bitmap: Bitmap): List<RecognizedLine> {
		require(!bitmap.isRecycled) { "The page bitmap has already been recycled." }
		val result = recognizer.process(InputImage.fromBitmap(bitmap, 0)).awaitResult()
		return result.textBlocks.flatMap { it.lines }.mapNotNull { line ->
			val bounds = line.boundingBox ?: return@mapNotNull null
			val value = line.text.trim()
			if (value.isEmpty()) null else RecognizedLine(value, Rect(bounds))
		}
	}

	/** Translates lines separately so each result keeps its matching source bounds. */
	suspend fun translate(lines: List<String>): List<String> = translatorMutex.withLock {
		lines.map { line ->
			if (line.isBlank()) "" else translator.translate(line.trim()).awaitResult()
		}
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
}
