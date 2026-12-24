package io.github.mymayankyadav.lemma.browser.drive.workflow

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/** One encrypted slot per owner, device and run. Keep the immutable program outside the journal. */
internal class WorkflowJournal(
    noBackup: Path,
    owner: String,
    device: String,
    val run: String,
    private val secret: () -> SecretKey,
) {
    /** Optional no-payload wake hint. Readers reload the committed cursor on their own worker. */
    @Volatile var changed: (() -> Unit)? = null
    private val aad = associatedData(owner, device, run)
    private val directory = noBackup.resolve("workflow-v1").resolve(fingerprint(aad))
    private val slot = directory.resolve("checkpoint")
    private val temporary = directory.resolve("pending")
    private val lock = directory.resolve("writer")

    init {
        require(listOf(owner, device, run).all { it.matches(opaqueId) })
    }

    private fun <T> exclusive(block: () -> T): T = synchronized(processLock) {
        Files.createDirectories(directory)
        FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use { block() }
        }
    }

    private fun load(): JSONObject? {
        if (!Files.exists(slot)) return null
        val size = Files.size(slot)
        check(size in 28L..MAX_BYTES)
        val bytes = Files.readAllBytes(slot)
        check(bytes.size.toLong() == size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(aad)
        val clear = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try { JSONObject(clear.toString(Charsets.UTF_8)) } finally { clear.fill(0) }
    }

    fun read(): JSONObject? = exclusive { load() }

    /** Compare the durable local serial as well as the server's version before publishing a change. */
    fun replace(prior: Long, next: JSONObject): Boolean = exclusive {
        if ((load()?.number("serial") ?: 0L) != prior) return@exclusive false
        val clear = next.put("serial", Math.addExact(prior, 1L)).toString().toByteArray()
        try {
            require(clear.size + 28L <= MAX_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secret())
            check(cipher.iv.size == 12)
            cipher.updateAAD(aad)
            val bytes = ByteBuffer.wrap(cipher.iv + cipher.doFinal(clear))
            FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE).use { file ->
                while (bytes.hasRemaining()) file.write(bytes)
                file.force(true)
            }
            Files.move(temporary, slot, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            true
        } finally {
            clear.fill(0)
            Files.deleteIfExists(temporary)
        }
    }.also { if (it) runCatching { changed?.invoke() } }

    fun erase() = exclusive {
        Files.deleteIfExists(temporary)
        Files.deleteIfExists(slot)
    }.also { runCatching { changed?.invoke() } }

    companion object {
        private const val MAX_BYTES = 2_097_152L
        private val processLock = Any()
        private fun associatedData(owner: String, device: String, run: String) =
            "lemma.android/workflow/v1\n$owner\n$device\n$run".toByteArray()
    }
}
