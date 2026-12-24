package io.github.mymayankyadav.lemma.browser

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal
import kotlin.concurrent.thread

/** Fresh loopback leaf and exact image bytes; never installs a CA or changes HTTPS-only preferences. */
internal class A37ImageLoopback : AutoCloseable {
    private val id = UUID.randomUUID()
    private val alias = "a37-image-$id"
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val certificate: X509Certificate
    private val listener: ServerSocket
    val name = "a37-notebook-$id.png"
    val image: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")
    val imageRequests = AtomicInteger()
    val address get() = "https://a37-image.localhost:${listener.localPort}/a37-image-$id"
    fun certificateEncoding(): ByteArray = certificate.encoded

    init {
        try {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setCertificateSubject(X500Principal("CN=a37-image.localhost"))
                .setCertificateSerialNumber(id.toString().replace("-", "").toBigInteger(16))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256).build())
            val key = generator.generateKeyPair().private
            certificate = store.getCertificate(alias) as X509Certificate
            val manager = object : X509KeyManager {
                override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
                override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
                override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
                    if (type == KeyProperties.KEY_ALGORITHM_EC) arrayOf(alias) else null
                override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
                    alias.takeIf { type == KeyProperties.KEY_ALGORITHM_EC }
                override fun getCertificateChain(selected: String?) = arrayOf(certificate).takeIf { selected == alias }
                override fun getPrivateKey(selected: String?) = key.takeIf { selected == alias }
            }
            listener = SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, null) }
                .serverSocketFactory.createServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        } catch (failure: Exception) {
            store.deleteEntry(alias)
            throw failure
        }
    }

    private val page = """<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1">
        <title>A37 Private image</title><h1 id="ready">Loading notebook image</h1>
        <img width="160" height="160" alt="A37 notebook image" src="/$name"
          onload="document.getElementById('ready').textContent='A37 HTTPS image loaded'"
          onclick="document.getElementById('press').textContent='A37 press: tap'"
          oncontextmenu="document.getElementById('press').textContent='A37 press: menu'">
        <p id="press">A37 press: none</p>
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private val worker = thread(name = "A37 HTTPS image fixture", isDaemon = true) {
        while (!listener.isClosed) {
            try {
                listener.accept().use { client ->
                    client.soTimeout = 2_000
                    val headers = client.getInputStream().bufferedReader(Charsets.US_ASCII)
                    val request = headers.readLine().orEmpty().split(' ')
                    while (headers.readLine()?.isNotEmpty() == true) Unit
                    val path = request.getOrNull(1)
                    val (mime, bytes) = when (path) {
                        "/a37-image-$id" -> "text/html;charset=utf-8" to page
                        "/$name" -> "image/png" to image
                        else -> "text/plain" to byteArrayOf()
                    }
                    val status = if (bytes.isEmpty()) "404 Not Found" else "200 OK"
                    client.getOutputStream().apply {
                        write(("HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\n" +
                            "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.US_ASCII))
                        if (request.firstOrNull() == "GET") {
                            write(bytes)
                            if (path == "/$name") imageRequests.incrementAndGet()
                        }
                        flush()
                    }
                }
            } catch (_: IOException) {
                // Gecko rejects the initial synthetic handshake; only the exact fixture leaf can be pinned.
            }
        }
    }

    override fun close() {
        try {
            listener.close()
            worker.join(3_000)
            check(!worker.isAlive)
        } finally {
            store.deleteEntry(alias)
        }
    }
}
