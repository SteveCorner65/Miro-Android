package org.koitharu.kotatsu.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.ImageDecoder
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.graphics.createBitmap
import com.davemorrissey.labs.subscaleview.decoder.ImageDecodeException
import okio.IOException
import okio.buffer
import okio.source
import org.aomedia.avif.android.AvifDecoder
import org.aomedia.avif.android.AvifDecoder.Info
import org.jetbrains.annotations.Blocking
import org.koitharu.kotatsu.core.util.MimeTypes
import org.koitharu.kotatsu.core.util.ext.MimeType
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.core.util.ext.readByteBuffer
import org.koitharu.kotatsu.core.util.ext.toByteBuffer
import org.koitharu.kotatsu.core.util.ext.toMimeTypeOrNull
import org.koitharu.kotatsu.parsers.util.runCatchingCancellable
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer

object BitmapDecoderCompat {

	private const val FORMAT_AVIF = "avif"

	@Blocking
	fun decode(file: File): Bitmap = when (val format = probeMimeType(file)?.subtype) {
		FORMAT_AVIF -> file.source().buffer().use { decodeAvif(it.readByteBuffer()) }
		else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
			ImageDecoder.decodeBitmap(ImageDecoder.createSource(file))
		} else {
			checkBitmapNotNull(BitmapFactory.decodeFile(file.absolutePath), format)
		}
	}

	@Blocking
	fun decode(stream: InputStream, type: MimeType?, isMutable: Boolean = false): Bitmap {
		val format = type?.subtype
		if (format == FORMAT_AVIF) {
			return decodeAvif(stream.toByteBuffer())
		}
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
			val opts = BitmapFactory.Options()
			opts.inMutable = isMutable
			return checkBitmapNotNull(BitmapFactory.decodeStream(stream, null, opts), format)
		}
		val byteBuffer = stream.toByteBuffer()
		return if (AvifDecoder.isAvifImage(byteBuffer)) {
			decodeAvif(byteBuffer)
		} else {
			ImageDecoder.decodeBitmap(ImageDecoder.createSource(byteBuffer), DecoderConfigListener(isMutable))
		}
	}

	/**
	 * Decodes a translation working copy with a hard pixel limit. ImageDecoder/BitmapFactory
	 * subsample during decoding, avoiding a full-resolution allocation for extremely tall pages.
	 */
	@Blocking
	fun decodeScaled(
		stream: InputStream,
		type: MimeType?,
		maxPixels: Long,
		maxBytes: Long = Long.MAX_VALUE,
	): Bitmap {
		require(maxPixels > 0L) { "maxPixels must be positive." }
		require(maxBytes > 0L) { "maxBytes must be positive." }
		val data = readBytesBounded(stream, maxBytes)
		val byteBuffer = ByteBuffer.wrap(data)
		val isAvif = type?.subtype == FORMAT_AVIF || AvifDecoder.isAvifImage(byteBuffer.duplicate())
		if (isAvif && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
			val info = Info()
			if (!AvifDecoder.getInfo(byteBuffer, byteBuffer.remaining(), info)) {
				throw ImageDecodeException(null, FORMAT_AVIF)
			}
			if (info.width.toLong() * info.height.toLong() > maxPixels) {
				throw ImageTooLargeException()
			}
			return decodeAvif(byteBuffer)
		}

		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
			return ImageDecoder.decodeBitmap(ImageDecoder.createSource(byteBuffer)) { decoder, info, _ ->
				// MangaPageRenderer samples pixels via Bitmap.getPixel(), which throws on HARDWARE bitmaps.
				decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
				val pixels = info.size.width.toLong() * info.size.height.toLong()
				if (pixels > maxPixels) {
					val scale = kotlin.math.sqrt(maxPixels.toDouble() / pixels)
					val targetWidth = (info.size.width * scale).toInt().coerceAtLeast(1)
					val targetHeight = (info.size.height * scale).toInt().coerceAtLeast(1)
					decoder.setTargetSize(targetWidth, targetHeight)
				}
			}
		}

		val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
		BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
		if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
			throw ImageDecodeException(null, type?.subtype)
		}
		val options = BitmapFactory.Options().apply {
			inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight, maxPixels)
		}
		return checkBitmapNotNull(
			BitmapFactory.decodeByteArray(data, 0, data.size, options),
			type?.subtype,
		)
	}

	private fun readBytesBounded(stream: InputStream, maxBytes: Long): ByteArray {
		val buffer = ByteArray(16 * 1024)
		val out = java.io.ByteArrayOutputStream()
		var total = 0L
		while (true) {
			val read = stream.read(buffer)
			if (read == -1) break
			total += read
			if (total > maxBytes) {
				throw ImageTooLargeException()
			}
			out.write(buffer, 0, read)
		}
		return out.toByteArray()
	}

	private fun calculateSampleSize(width: Int, height: Int, maxPixels: Long): Int {
		var sample = 1
		while ((width.toLong() / sample) * (height.toLong() / sample) > maxPixels) {
			sample *= 2
		}
		return sample
	}

	@Blocking
	fun createRegionDecoder(inoutStream: InputStream): BitmapRegionDecoder? = try {
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
			BitmapRegionDecoder.newInstance(inoutStream)
		} else {
			@Suppress("DEPRECATION")
			BitmapRegionDecoder.newInstance(inoutStream, false)
		}
	} catch (e: IOException) {
		e.printStackTraceDebug()
		null
	}

	@Blocking
	fun probeMimeType(file: File): MimeType? {
		return MimeTypes.probeMimeType(file) ?: detectBitmapType(file)
	}

	@Blocking
	private fun detectBitmapType(file: File): MimeType? = runCatchingCancellable {
		val options = BitmapFactory.Options().apply {
			inJustDecodeBounds = true
		}
		BitmapFactory.decodeFile(file.path, options)?.recycle()
		options.outMimeType?.toMimeTypeOrNull()
	}.getOrNull()

	private fun checkBitmapNotNull(bitmap: Bitmap?, format: String?): Bitmap =
		bitmap ?: throw ImageDecodeException(null, format)

	private fun decodeAvif(bytes: ByteBuffer): Bitmap {
		val info = Info()
		if (!AvifDecoder.getInfo(bytes, bytes.remaining(), info)) {
			throw ImageDecodeException(
				null,
				FORMAT_AVIF,
				"Requested to decode byte buffer which cannot be handled by AvifDecoder",
			)
		}
		val config = if (info.depth == 8 || info.alphaPresent) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
		val bitmap = createBitmap(info.width, info.height, config)
		if (!AvifDecoder.decode(bytes, bytes.remaining(), bitmap)) {
			bitmap.recycle()
			throw ImageDecodeException(null, FORMAT_AVIF)
		}
		return bitmap
	}

	@RequiresApi(Build.VERSION_CODES.P)
	private class DecoderConfigListener(
		private val isMutable: Boolean,
	) : ImageDecoder.OnHeaderDecodedListener {

		override fun onHeaderDecoded(
			decoder: ImageDecoder,
			info: ImageDecoder.ImageInfo,
			source: ImageDecoder.Source
		) {
			decoder.isMutableRequired = isMutable
		}
	}
}

class ImageTooLargeException : Exception("The image is too large for safe translation on this device.")
