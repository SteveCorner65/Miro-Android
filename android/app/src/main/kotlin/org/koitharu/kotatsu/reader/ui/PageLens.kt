package org.koitharu.kotatsu.reader.ui

import android.graphics.Bitmap
import android.graphics.RectF
import java.io.ByteArrayOutputStream
import org.koitharu.kotatsu.parsers.util.await
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** Optional online OCR for scripts Android ML Kit cannot read. The image is sent only after the reader opts in. */
internal object PageLens {
	private const val ENDPOINT = "https://lensfrontend-pa.googleapis.com/v1/crupload"
	// Chromium's public Lens client key; this is not an application credential.
	private const val CLIENT_KEY = "AIzaSyDr2UxVnv_U85AbhhY8XSHSIavUW0DC-sY"
	private val client = OkHttpClient.Builder()
		.connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
		.readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
		.writeTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
		.callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
		.retryOnConnectionFailure(true)
		.build()

	data class Block(val bounds: RectF, val text: String)

	suspend fun read(bitmap: Bitmap): List<Block> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
		val scale = minOf(1f, 1600f / bitmap.width, kotlin.math.sqrt(1_400_000f / (bitmap.width.toLong() * bitmap.height).toFloat()))
		val input = if (scale < 1f) Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true) else bitmap
		val bytes = ByteArrayOutputStream().use { out -> input.compress(Bitmap.CompressFormat.JPEG, 88, out); out.toByteArray() }
		val requestBytes = Proto().apply {
			message(1) {
				message(1) {
					message(3) { number(1, kotlin.random.Random.nextLong(1, Long.MAX_VALUE)); number(2, 1); number(3, 1); number(7, System.currentTimeMillis() * 1000) }
					message(4) { number(1, 3); number(2, 4); message(4) { text(2, "US"); text(3, "America/New_York") }; message(17) { message(1) { number(1, 7) } }; message(20) { number(2, 14) } }
				}
				message(3) { message(1) { bytes(1, bytes) }; message(3) { number(1, input.width.toLong()); number(2, input.height.toLong()) } }
			}
		}.done()
		val request = Request.Builder().url(ENDPOINT)
			.header("Content-Type", "application/x-protobuf")
			.header("X-Goog-Api-Key", CLIENT_KEY)
			.header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0 Mobile Safari/537.36")
			.post(requestBytes.toRequestBody()).build()
		try { client.newCall(request).await().use { response ->
			check(response.isSuccessful) { "Google Lens returned ${response.code}" }
			val fields = Proto.read(response.body.bytes()).sub(2)?.sub(3)?.sub(1)?.all(1).orEmpty()
			fields.mapNotNull { raw ->
				val paragraph = Proto.read(raw)
				val text = paragraph.all(2).map { line ->
					Proto.read(line).all(1).joinToString("") { word -> Proto.read(word).let { it.string(2) + it.string(3) } }
				}.filter(String::isNotBlank).joinToString(" ")
				val box = paragraph.sub(3)?.sub(1) ?: return@mapNotNull null
				if (text.none(Char::isLetter)) return@mapNotNull null
				val cx = box.float(1); val cy = box.float(2); val w = box.float(3); val h = box.float(4)
				Block(RectF((cx - w / 2) * input.width / scale, (cy - h / 2) * input.height / scale, (cx + w / 2) * input.width / scale, (cy + h / 2) * input.height / scale), text)
			}
		} } finally { if (input !== bitmap) input.recycle() }
	}

	private class Proto {
		private var data = ByteArray(256); private var size = 0
		private fun varint(value: Long) { var v = value; room(10); while (v and 0x7f.inv().toLong() != 0L) { data[size++] = ((v.toInt() and 0x7f) or 0x80).toByte(); v = v ushr 7 }; data[size++] = v.toByte() }
		private fun room(n: Int) { if (size + n > data.size) data = data.copyOf(maxOf(data.size * 2, size + n)) }
		fun number(field: Int, value: Long) { varint((field shl 3).toLong()); varint(value) }
		fun bytes(field: Int, value: ByteArray) { varint(((field shl 3) or 2).toLong()); varint(value.size.toLong()); room(value.size); value.copyInto(data, size); size += value.size }
		fun text(field: Int, value: String) = bytes(field, value.toByteArray())
		fun message(field: Int, build: Proto.() -> Unit) = bytes(field, Proto().apply(build).done())
		fun done() = data.copyOf(size)
		companion object {
			fun read(data: ByteArray): ProtoFields {
				val out = ProtoFields(); var i = 0
				fun varint(): Long { var value = 0L; var shift = 0; while (true) { check(i < data.size); val b = data[i++].toInt() and 255; value = value or ((b and 127).toLong() shl shift); if (b < 128) return value; shift += 7; check(shift < 64) } }
				while (i < data.size) { val key = varint().toInt(); val field = key ushr 3; when (key and 7) {
					0 -> out.add(field, varint())
					1 -> { check(i + 8 <= data.size); out.add(field, data.copyOfRange(i, i + 8)); i += 8 }
					2 -> { val length = varint().toInt(); check(length >= 0 && i + length <= data.size); out.add(field, data.copyOfRange(i, i + length)); i += length }
					5 -> { check(i + 4 <= data.size); val bits = (0..3).fold(0) { a, n -> a or ((data[i + n].toInt() and 255) shl (n * 8)) }; out.add(field, Float.fromBits(bits)); i += 4 }
					else -> error("Unsupported Lens field")
				} }
				return out
			}
		}
	}
	private class ProtoFields {
		private val fields = mutableListOf<Pair<Int, Any>>()
		fun add(field: Int, value: Any) { fields += field to value }
		fun all(field: Int) = fields.filter { it.first == field }.mapNotNull { it.second as? ByteArray }
		fun sub(field: Int) = all(field).lastOrNull()?.let(Proto::read)
		fun string(field: Int) = all(field).lastOrNull()?.toString(Charsets.UTF_8).orEmpty()
		fun float(field: Int) = fields.lastOrNull { it.first == field }?.second as? Float ?: 0f
	}
}
