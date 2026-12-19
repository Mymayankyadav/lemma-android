package io.github.mymayankyadav.lemma.browser.activity.ledger

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/** Single durable owner slot in the app's no-backup directory. Never index by address or user name. */
internal class SiteVault(root: Path, private val key: () -> SecretKey) {
    private val file = root.resolve("site-totals-v1")
    private val temporary = root.resolve("site-totals-pending")
    private val format = "lemma.site.aggregate.v1".toByteArray()

    fun ownerKey(owner: String): String = MessageDigest.getInstance("SHA-256").digest(owner.toByteArray())
        .joinToString("") { "%02x".format(it) }

    fun hasLocalData() = Files.exists(file) || Files.exists(temporary)

    fun read(): JSONObject? {
        Files.deleteIfExists(temporary)
        if (!Files.exists(file)) return null
        require(Files.size(file) in 28L..MAX_BYTES)
        val bytes = Files.readAllBytes(file)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(format)
        val clear = cipher.doFinal(bytes, 12, bytes.size - 12)
        return try { JSONObject(clear.toString(Charsets.UTF_8)) } finally { clear.fill(0) }
    }

    fun save(owner: String, records: Collection<SiteBuckets>, open: Long?) {
        if (records.isEmpty()) return erase()
        val choices = JSONArray()
        val totals = JSONArray()
        for (record in records) {
            val site = record.choice
            choices.put(JSONObject().put("alias", site.alias).put("host", site.hostname)
                .put("subdomains", site.subdomains).put("visits", site.visits).put("active", site.active)
                .put("zone", site.zone.id).put("enabled", record.enabledAt).put("paused", record.pausedAt)
                .put("version", record.version))
            val rows = record.totals()
            for (i in 0 until rows.length()) totals.put(rows.getJSONObject(i))
        }
        val data = JSONObject().put("owner", ownerKey(owner)).put("selection", choices)
            .put("totals", totals).put("open", open)
        val clear = data.toString().toByteArray()
        try {
            require(clear.size + 28 <= MAX_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key())
            cipher.updateAAD(format)
            check(cipher.iv.size == 12)
            val bytes = ByteBuffer.wrap(cipher.iv + cipher.doFinal(clear))
            FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE).use { writer ->
                while (bytes.hasRemaining()) writer.write(bytes)
                writer.force(true)
            }
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            clear.fill(0)
            Files.deleteIfExists(temporary)
        }
    }

    fun restore(row: JSONObject, now: SiteClock): Map<Long, SiteBuckets> {
        val records = linkedMapOf<Long, SiteBuckets>()
        val settings = row.getJSONArray("selection")
        require(settings.length() in 1..MAX_SITES)
        for (i in 0 until settings.length()) {
            val source = settings.getJSONObject(i)
            val choice = Selection(source.strictLong("alias"), source.getString("host"),
                ZoneId.of(source.getString("zone")), source.getBoolean("subdomains"),
                source.getBoolean("visits"), source.getBoolean("active"))
            val version = UUID.fromString(source.getString("version")).toString()
            val record = SiteBuckets(choice, source.strictLong("enabled"),
                if (source.has("paused")) source.strictLong("paused") else null, version)
            check(records.put(choice.alias, record) == null)
        }
        val totals = row.getJSONArray("totals")
        for (i in 0 until totals.length()) {
            val item = totals.getJSONObject(i)
            val source = records.getValue(item.strictLong("alias"))
            val date = LocalDate.parse(item.getString("day"))
            val value = DayTotal(item.strictLong("visits"), item.strictLong("millis"), item.getBoolean("partial"))
            require(source.days.put(date, value) == null)
        }
        for (record in records.values) {
            if (row.has("open")) record.gap(row.strictLong("open"), now.wall, now)
            record.prune(now)
        }
        return records
    }

    fun erase() {
        Files.deleteIfExists(temporary)
        Files.deleteIfExists(file)
    }

    private companion object { const val MAX_BYTES = 512L * 1024 }
}
