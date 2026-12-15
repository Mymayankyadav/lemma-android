package io.github.mymayankyadav.lemma.browser.session

import io.github.mymayankyadav.lemma.gateway.WireValues
import org.json.JSONArray
import org.json.JSONObject
import org.lemma.browser.agent.DriveStep
import org.lemma.browser.agent.MappedPage
import org.lemma.browser.agent.PageRead
import java.util.Base64
import java.util.UUID

/** Builds the v3 screenshot envelope from the Kit's masked visual only, never from the legacy bitmap. */
internal object DriveScreenshotUpload {
    data class Shot(val session: UUID, val tab: String, val id: String, val width: Int, val height: Int)

    fun validPoint(latest: Shot?, session: UUID, tab: String?, step: DriveStep): Boolean {
        val (ref, points) = when (step) {
            is DriveStep.PointTap -> step.screenshot to listOf(step.at)
            is DriveStep.PointDrag -> step.screenshot to listOf(step.from, step.to)
            is DriveStep.PointScroll -> step.screenshot to listOf(step.at)
            else -> return true
        }
        val shot = latest ?: return false
        return shot.session == session && shot.tab == tab &&
            shot.id == ref.id && points.all { it.x in 0 until shot.width && it.y in 0 until shot.height }
    }

    fun request(args: JSONObject): PageRead {
        require(args.length() == 1 && args.has("marks"))
        return PageRead(screenshot = true, marks = WireValues.bool(args, "marks"))
    }

    /** Null means unavailable. URL and title come only from the privacy-screened map of this read. */
    fun from(page: MappedPage): JSONObject? {
        val visual = page.visual ?: return null
        require(page.data.opt("untrusted") == true)
        return encode(visual.ref.id, visual.width, visual.height, visual.scale, visual.tabId,
            page.data.opt("url") as? String ?: "", page.data.optString("title"),
            visual.marks.take(150).map { it.number to it.ref }, visual.jpeg)
    }

    /** The transport must sign the complete envelope, including image_base64 beside payload. */
    fun encode(id: String, width: Int, height: Int, scale: Float, tab: String, url: String,
               title: String, marks: List<Pair<Int, String>>, jpeg: ByteArray): JSONObject {
        require(id.matches(Regex("s[1-9][0-9]{0,9}")))
        require(width in 1..1568 && height in 1..1568 && width.toLong() * height <= 1_150_000L)
        require(scale.isFinite() && scale > 0f && scale <= 1f)
        require(tab.matches(Regex("t[1-5]")))
        require(jpeg.size in 1..1_000_000)
        val labels = JSONArray()
        for ((number, ref) in marks) {
            require(number > 0 && ref == "e$number")
            labels.put(JSONObject().put("n", number).put("target_ref", ref))
        }
        val screenshot = JSONObject().put("id", id).put("width", width).put("height", height)
            .put("scale", scale.toDouble()).put("tab", tab).put("url", url).put("title", DriveProjection.clean(title, 300))
            .put("marks", labels)
        val payload = JSONObject().put("kind", "screenshot").put("screenshot", screenshot)
            .put("image", JSONObject().put("mime", "image/jpeg").put("bytes", jpeg.size))
        return JSONObject().put("payload", payload)
            .put("image_base64", Base64.getEncoder().encodeToString(jpeg))
    }
}
