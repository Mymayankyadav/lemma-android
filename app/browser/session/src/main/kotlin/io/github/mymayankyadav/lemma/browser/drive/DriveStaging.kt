package io.github.mymayankyadav.lemma.browser.drive

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import io.github.mymayankyadav.lemma.gateway.CoreAccess
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject
import org.lemma.browser.shell.companion.drive.*

/** The picker grants only an ephemeral read. Never persist its URI, bytes or signed PUT capability. */
internal class DriveStaging(
    private val resolver: ContentResolver,
    private val channel: DriveTaskChannel,
    private val live: (DriveTaskRef) -> Boolean,
) {
    fun describe(uri: Uri): DriveTaskFile {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT)
        val fields = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return checkNotNull(resolver.query(uri, fields, null, null, null)).use {
            require(it.moveToFirst() && !it.isNull(0) && !it.isNull(1))
            DriveTaskFile(uri, it.getString(0), it.getLong(1)).also { file -> require(file.size > 0) }
        }
    }

    fun upload(task: DriveTaskRef, uri: Uri, access: FileAccess): StagedFile {
        check(live(task))
        val file = describe(uri)
        val mime = checkNotNull(resolver.getType(uri))
        require(mime in setOf("application/pdf", "image/png", "image/jpeg", "image/webp", "text/plain"))
        val bytes = ByteArray(file.size.toInt())
        try {
            checkNotNull(resolver.openInputStream(uri)).use { input ->
                var offset = 0
                while (offset < bytes.size) {
                    check(live(task))
                    val count = input.read(bytes, offset, bytes.size - offset)
                    check(count > 0)
                    offset += count
                }
                require(input.read() == -1)
            }
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            val args = JSONObject().put("name", file.name).put("sha256", sha).put("size", file.size)
                .put("mime", mime).put("purpose", "source")
            check(live(task))
            val offered = channel.invoke("offer", task.value, args) as JSONObject
            val version = offered.getString("version")
            val url = URI(offered.getString("upload_url"))
            val expires = Instant.parse(offered.getString("expires"))
            val deadline = deadline(url, version, Instant.now())
            val target = url.toURL().openConnection() as HttpsURLConnection
            try {
                target.instanceFollowRedirects = false
                target.useCaches = false
                target.doOutput = true
                target.requestMethod = "PUT"
                target.connectTimeout = 3500
                target.readTimeout = 10000
                target.setRequestProperty("Content-Type", mime)
                target.setFixedLengthStreamingMode(bytes.size)
                check(live(task) && Instant.now() < deadline && deadline <= expires)
                target.outputStream.use { output ->
                    var position = 0
                    while (position < bytes.size) {
                        check(live(task) && Instant.now() < deadline)
                        val count = minOf(16384, bytes.size - position)
                        output.write(bytes, position, count)
                        position += count
                    }
                }
                check(target.responseCode == 201 && live(task))
            } finally { target.disconnect() }
            // drive_owner_offer creates a new immutable file at version 1, never a replacement.
            return StagedFile(offered.getString("file"), file.name, 1, file.size, access, "You", expires)
        } finally { bytes.fill(0) }
    }

    internal companion object {
        fun deadline(url: URI, version: String, now: Instant): Instant {
            require(url.scheme == "https" && url.rawAuthority == CoreAccess.ORIGIN.rawAuthority &&
                url.rawPath == "/functions/v1/push" && url.rawFragment == null)
            val token = Regex("driveWorkspaceUpload=([A-Za-z0-9_-]{8,96})[.]([0-9]{1,12})[.][0-9a-f]{64}")
                .matchEntire(url.rawQuery.orEmpty()) ?: throw IllegalArgumentException("Invalid staging capability")
            require(token.groupValues[1] == version)
            val deadline = Instant.ofEpochSecond(token.groupValues[2].toLong())
            require(deadline > now && deadline <= now.plusSeconds(60))
            return deadline
        }
    }
}
