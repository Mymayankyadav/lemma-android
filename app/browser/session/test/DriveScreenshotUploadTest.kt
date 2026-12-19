package io.github.mymayankyadav.lemma.browser.session

import org.json.JSONObject
import java.util.Base64

object DriveScreenshotUploadTest {
    @JvmStatic
    fun main(args: Array<String>) {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
        val envelope = DriveScreenshotUpload.encode("s3", 780, 1400, 0.75f, "t1",
            "https://example.invalid", "Fixture", listOf(12 to "e12", 14 to "e14"), jpeg)
        check(envelope.keys().asSequence().toSet() == setOf("payload", "image_base64"))
        val payload = envelope.getJSONObject("payload")
        check(payload.keys().asSequence().toSet() == setOf("kind", "screenshot", "image"))
        check(payload.getString("kind") == "screenshot")
        val image = payload.getJSONObject("image")
        check(image.keys().asSequence().toSet() == setOf("mime", "bytes"))
        check(image.getString("mime") == "image/jpeg")
        val base64 = envelope.getString("image_base64")
        check(base64.length == 4 * ((image.getInt("bytes") + 2) / 3))
        val decoded = Base64.getDecoder().decode(base64)
        check(decoded.size == image.getInt("bytes") && decoded.contentEquals(jpeg))
        val shot = payload.getJSONObject("screenshot")
        check(shot.keys().asSequence().toSet() == setOf("id", "width", "height", "scale", "tab", "url", "title", "marks"))
        check(shot.getString("id") == "s3" && shot.getInt("width") == 780 && shot.getInt("height") == 1400)
        check(shot.getDouble("scale") == 0.75 && shot.getString("tab") == "t1")
        check(shot.getString("url") == "https://example.invalid" && shot.getString("title") == "Fixture")
        val longTitle = DriveScreenshotUpload.encode("s3", 640, 640, 1f, "t1",
            "https://example.invalid", "a".repeat(400), emptyList(), jpeg)
        check(longTitle.getJSONObject("payload").getJSONObject("screenshot").getString("title") == "a".repeat(300))
        val marks = shot.getJSONArray("marks")
        check(marks.length() == 2)
        for ((i, ref) in listOf(12, 14).withIndex()) {
            val mark = marks.getJSONObject(i)
            check(mark.keys().asSequence().toSet() == setOf("n", "target_ref"))
            check(mark.getInt("n") == ref && mark.getString("target_ref") == "e$ref")
        }
        for (marksFlag in listOf(true, false)) {
            val request = DriveScreenshotUpload.request(JSONObject().put("marks", marksFlag))
            check(request.screenshot && request.marks == marksFlag)
        }
        check(runCatching { DriveScreenshotUpload.request(JSONObject().put("marks", "true")) }.isFailure)
        check(runCatching { DriveScreenshotUpload.request(JSONObject().put("marks", true).put("extra", true)) }.isFailure)
        check(runCatching { DriveScreenshotUpload.encode("s3", 1568, 1568, 1f, "t1", "", "", emptyList(), jpeg) }.isFailure)
        check(runCatching { DriveScreenshotUpload.encode("s3", 1, 1, 1f, "t1", "", "", emptyList(), ByteArray(1_000_001)) }.isFailure)
        println("A36_DRIVE_SCREENSHOT_UPLOAD_PASS")
    }
}
