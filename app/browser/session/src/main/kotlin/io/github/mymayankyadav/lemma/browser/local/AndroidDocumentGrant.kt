package io.github.mymayankyadav.lemma.browser.local

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.mymayankyadav.lemma.browser.local.resource.*
import java.io.FileInputStream

/** Session-only SAF read. Never take a persistable permission, even when the provider offers it.
 * Closing drops this handle without revoking a grant that another Android feature may own. */
internal class AndroidDocumentGrant(
    context: Context, result: Uri, private val expiresAt: Long, private val owner: () -> Boolean,
) : LocalReadGrant {
    private val app = context.applicationContext
    @Volatile private var uri: Uri? = result

    override fun valid(): Boolean {
        val source = uri ?: return false
        return source.scheme == "content" && owner() && SystemClock.elapsedRealtime() < expiresAt &&
            app.checkUriPermission(source, Process.myPid(), Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
    }

    fun mime(): String {
        if (!valid()) reject(MediaFailure.REVOKED)
        return app.contentResolver.getType(uri ?: reject(MediaFailure.CLOSED)) ?: reject(MediaFailure.UNSUPPORTED)
    }

    fun descriptor(): ParcelFileDescriptor {
        if (!valid()) reject(MediaFailure.REVOKED)
        val fd = app.contentResolver.openFileDescriptor(uri ?: reject(MediaFailure.CLOSED), "r")
            ?: reject(MediaFailure.UNAVAILABLE)
        try {
            Os.lseek(fd.fileDescriptor, 0L, OsConstants.SEEK_SET)
            if (!valid()) reject(MediaFailure.REVOKED)
            return fd
        } catch (_: ErrnoException) {
            fd.close()
            reject(MediaFailure.UNSEEKABLE)
        } catch (failure: Throwable) {
            fd.close()
            throw failure
        }
    }

    fun bytes(limit: Int): ByteArray {
        require(limit in 1..MAX_TEXT_BYTES + 1)
        return ParcelFileDescriptor.AutoCloseInputStream(descriptor()).use { input: FileInputStream ->
            val buffer = ByteArray(limit)
            var used = 0
            while (used < limit) {
                if (!valid()) reject(MediaFailure.REVOKED)
                val count = input.read(buffer, used, minOf(limit - used, 8192))
                if (count <= 0) break
                used += count
            }
            if (used == limit) buffer else buffer.copyOf(used).also { buffer.fill(0) }
        }
    }

    override fun close() { uri = null }
}
