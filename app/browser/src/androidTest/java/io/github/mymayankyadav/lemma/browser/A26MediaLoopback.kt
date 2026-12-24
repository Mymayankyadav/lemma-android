// SPDX-License-Identifier: MPL-2.0
package io.github.mymayankyadav.lemma.browser

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.WebRequestError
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
import javax.net.ssl.SSLContext
import javax.net.ssl.X509KeyManager
import javax.security.auth.x500.X500Principal
import kotlin.concurrent.thread

/** A fresh HTTPS origin for the Kit's synthetic clear MP4. Only the fixture page can accept its exact leaf. */
internal class A26MediaLoopback(private val video: ByteArray) : AutoCloseable {
    private val id = UUID.randomUUID()
    private val alias = "a26-media-$id"
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val certificate: X509Certificate
    private val listener: ServerSocket
    val address get() = "https://a26-media.localhost:${listener.localPort}/lecture"

    init {
        try {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setCertificateSubject(X500Principal("CN=a26-media.localhost"))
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

    private val page = """<!doctype html>
        <link rel="license" href="https://creativecommons.org/licenses/by/4.0/">
        <video title="A26 lecture" width="240" controls preload="auto" src="/lecture.mp4"></video>
        <script>document.querySelector("video").onloadedmetadata = () => document.title = "A26 media ready";</script>
    """.trimIndent().toByteArray()

    private val worker = thread(name = "A26 HTTPS media fixture", isDaemon = true) {
        while (!listener.isClosed) {
            try {
                listener.accept().use { client ->
                    client.soTimeout = 2_000
                    val headers = client.getInputStream().bufferedReader()
                    val request = headers.readLine().orEmpty().split(" ")
                    var range: String? = null
                    while (true) {
                        val header = headers.readLine()?.takeIf { it.isNotEmpty() } ?: break
                        if (header.startsWith("Range:", ignoreCase = true)) range = header.substringAfter(':').trim()
                    }
                    val path = request.getOrNull(1)
                    val (mime, bytes) = when (path) {
                        "/lecture", "/lecture?source=mini" -> "text/html;charset=utf-8" to page
                        "/lecture.mp4" -> "video/mp4" to video
                        else -> "text/plain" to byteArrayOf()
                    }
                    val partial = if (path == "/lecture.mp4" && range != null) {
                        Regex("bytes=([0-9]+)-([0-9]*)").matchEntire(range)?.let { match ->
                            val start = match.groupValues[1].toIntOrNull()
                            val end = match.groupValues[2].toIntOrNull()?.coerceAtMost(bytes.lastIndex) ?: bytes.lastIndex
                            if (start != null && start in 0..end) start..end else null
                        }
                    } else null
                    val status = when {
                        bytes.isEmpty() -> "404 Not Found"
                        partial != null -> "206 Partial Content"
                        else -> "200 OK"
                    }
                    val body = if (partial == null) bytes else bytes.copyOfRange(partial.first, partial.last + 1)
                    val limits = partial?.let { "Content-Range: bytes ${it.first}-${it.last}/${bytes.size}\r\n" }.orEmpty()
                    client.getOutputStream().apply {
                        write(("HTTP/1.1 $status\r\nContent-Type: $mime\r\nContent-Length: ${body.size}\r\n" +
                            "${limits}Accept-Ranges: bytes\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
                        if (request.firstOrNull() == "GET") write(body)
                        flush()
                    }
                }
            } catch (_: IOException) {
                // Gecko rejects the first handshake before inspecting the fixture's certificate.
            }
        }
    }

    fun load(session: GeckoSession): AutoCloseable {
        val previous = checkNotNull(session.navigationDelegate)
        val leaf = Base64.getEncoder().encodeToString(certificate.encoded)
        val fixturePage = address
        val delegate = object : GeckoSession.NavigationDelegate by previous {
            override fun onLoadError(session: GeckoSession, uri: String?, error: WebRequestError): GeckoResult<String>? {
                if (uri != fixturePage || error.code != WebRequestError.ERROR_SECURITY_BAD_CERT) {
                    return previous.onLoadError(session, uri, error)
                }
                // The ordinary tab resumes its own navigation handling for the reload.
                session.navigationDelegate = previous
                val html = """<script>const failed = document.getFailedCertSecurityInfo();
                    if (failed?.errorIsOverridable && failed.certChainStrings[0] === "$leaf") {
                        document.addCertException(true).then(() => location.reload());
                    }</script>"""
                return GeckoResult.fromValue("data:text/html;base64," + Base64.getEncoder().encodeToString(html.toByteArray()))
            }
        }
        session.navigationDelegate = delegate
        session.loadUri(fixturePage)
        return AutoCloseable { if (session.navigationDelegate === delegate) session.navigationDelegate = previous }
    }

    override fun close() {
        try {
            listener.close()
            worker.join(3_000)
        } finally {
            store.deleteEntry(alias)
        }
    }
}
