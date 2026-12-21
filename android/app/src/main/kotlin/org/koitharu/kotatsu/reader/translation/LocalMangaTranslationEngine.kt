package org.koitharu.kotatsu.reader.translation

import android.content.Context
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
import dagger.hilt.android.qualifiers.ApplicationContext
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
 *
 * OCR uses the bundled Latin recognizer and works offline. The Arabic translation model
 * must be downloaded once before translation can work offline.
 */
@Singleton
class LocalMangaTranslationEngine @Inject constructor(
	@ApplicationContext private val context: Context,
) : Closeable {

	data class RecognizedLine(
		val text: String,
		val bounds: Rect,
	)

	private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
	private val translatorMutex = Mutex()
	private val modelManager = RemoteModelManager.getInstance()
	private val arabicModel = TranslateRemoteModel.Builder(TranslateLanguage.ARABIC).build()
	private val translator: Translator by lazy {
		Translation.getClient(
			TranslatorOptions.Builder()
				.setSourceLanguage(TranslateLanguage.ENGLISH)
				.setTargetLanguage(TranslateLanguage.ARABIC)
				.build(),
		)
	}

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
		val image = InputImage.fromBitmap(bitmap, 0)
		val result = recognizer.process(image).awaitResult()
		return result.textBlocks
			.flatMap { block -> block.lines }
			.mapNotNull { line ->
				val bounds = line.boundingBox ?: return@mapNotNull null
				val value = line.text.trim()
				if (value.isEmpty()) null else RecognizedLine(value, Rect(bounds))
			}
	}

	/** Translates one OCR line at a time so its original page bounds can be retained. */
	suspend fun translate(lines: List<String>): List<String> = translatorMutex.withLock {
		translator.translate(lines.map(String::trim).filter(String::isNotEmpty).joinToString("\n"))
			.awaitResult()
			.split("\n")
	}

	override fun close() {
		recognizer.close()
		if (this::translator.isInitializedCompat()) {
			translator.close()
		}
	}

	private fun Lazy<Translator>.isInitializedCompat(): Boolean = isInitialized()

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
