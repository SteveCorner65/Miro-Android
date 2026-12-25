package org.koitharu.kotatsu.reader.ui.translation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koitharu.kotatsu.reader.ui.VisionFailure
import org.koitharu.kotatsu.reader.ui.VisionResponseParser
import org.koitharu.kotatsu.reader.ui.isRetryableVisionFailure
import org.koitharu.kotatsu.reader.ui.visionFailureReason

class VisionResponseParserTest {

	@Test
	fun parsesStructuredGeminiResponseSkippingThoughtParts() {
		val response = """
			{
			  "candidates": [{
			    "finishReason": "STOP",
			    "content": {
			      "parts": [
			        {"thought": true, "text": "thinking about dialogue..."},
			        {"text": "{\"blocks\":[{\"box\":[100,200,400,800],\"kind\":\"sfx\",\"original\":\"BOOM!\",\"text\":\"بوم!\",\"angle\":-12}]}"}
			      ]
			    }
			  }]
			}
		""".trimIndent()

		val extracted = VisionResponseParser.extractText(response, gemini = true)
		val blocks = VisionResponseParser.parseBlocks(extracted, imageWidth = 1000, imageHeight = 2000, targetLanguage = "ar")
		assertEquals(1, blocks.size)
		assertEquals(TextKind.SFX, blocks[0].kind)
		assertEquals("BOOM!", blocks[0].original)
		assertEquals("بوم!", blocks[0].text)
		assertEquals(-12f, blocks[0].angle, 0.01f)
		assertEquals(200f, blocks[0].box.left, 0.5f)
		assertEquals(200f, blocks[0].box.top, 0.5f)
		assertEquals(800f, blocks[0].box.right, 0.5f)
		assertEquals(800f, blocks[0].box.bottom, 0.5f)
	}

	@Test
	fun parsesOpenAiContentPartArrayAndLegacyBlocks() {
		val response = """
			{
			  "choices": [{
			    "message": {
			      "content": [
			        {"type": "text", "text": "```json\n{\"blocks\":[{\"box\":[0.1,0.2,0.5,0.6],\"text\":\"مرحباً?\"}]}\n```"}
			      ]
			    }
			  }]
			}
		""".trimIndent()

		val extracted = VisionResponseParser.extractText(response, gemini = false)
		val blocks = VisionResponseParser.parseBlocks(extracted, 500, 1000, "ar")
		assertEquals(1, blocks.size)
		assertEquals(TextKind.SPEECH, blocks[0].kind)
		assertEquals("مرحباً؟", blocks[0].text)
		assertEquals(100f, blocks[0].box.left, 0.5f)
		assertEquals(100f, blocks[0].box.top, 0.5f)
	}

	@Test
	fun classifiesRetryableVersusFatalHttpErrors() {
		val e429 = VisionResponseParser.httpFailure(429, retryAfterHeader = "3")
		assertTrue(isRetryableVisionFailure(e429))
		assertEquals(3000L, e429.retryAfterMs)

		val e503 = VisionResponseParser.httpFailure(503)
		assertTrue(isRetryableVisionFailure(e503))

		val e401 = VisionResponseParser.httpFailure(401)
		assertFalse(isRetryableVisionFailure(e401))

		val e404 = VisionResponseParser.httpFailure(404)
		assertFalse(isRetryableVisionFailure(e404))

		assertTrue(visionFailureReason(VisionFailure("AI request timed out", true)).contains("timed out"))
	}

	@Test
	fun parsesRepairMapFromJson() {
		val raw = """```json
			{"fixes":[{"id":2,"text":"توقف الآن!"},{"id":5,"text":"ووش!"}]}
		```"""
		val map = VisionResponseParser.parseRepairMap(raw)
		assertEquals(2, map.size)
		assertEquals("توقف الآن!", map[2])
		assertEquals("ووش!", map[5])
	}
}
