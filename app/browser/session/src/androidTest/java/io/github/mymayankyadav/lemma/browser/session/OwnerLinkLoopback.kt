package io.github.mymayankyadav.lemma.browser.session

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/** Two isolated HTTPS origins with an ephemeral certificate for the device-only Gecko fixture. */
internal class OwnerLinkLoopback(
    cache: File,
    fixture: ((URI) -> String)? = null,
    secondOrigin: String? = null,
    host: OwnerLinkHost = OwnerLinkHost.DEFAULT,
) : AutoCloseable {
    private val certificate = Certificate(host)
    private val start = Page(certificate.tls, host, "/source")
    private val catalogue = Page(certificate.tls, host, "/catalogue")
    val source = start.address
    val encodedLeaf get() = certificate.encodedLeaf
    val sourceRequests get() = start.requests.get()
    val destination = catalogue.address
    val destinationRequests = catalogue.requests
    val profile = File(cache, "a20-gecko-${UUID.randomUUID()}")

    init {
        check(profile.mkdir())
        // Trust these exact loopback sockets in the disposable Gecko profile.
        File(profile, "cert_override.txt").writeText(listOf(source, destination).joinToString("\n", postfix = "\n") {
            "${it.host}:${it.port}\tOID.2.16.840.1.101.3.4.2.1\t${certificate.fingerprint}\tMU\t"
        })
        start.serve("Public source", "Cross origin book", destination, fixture?.invoke(destination))
        catalogue.serve("Approved catalogue", "Back to source", source, secondOrigin)
    }

    override fun close() {
        start.close()
        catalogue.close()
        certificate.close()
        profile.deleteRecursively()
    }

    private class Page(tls: SSLContext, host: OwnerLinkHost, private val path: String) : AutoCloseable {
        private val server = tls.serverSocketFactory.createServerSocket(0, 4, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        val address = host.address(server.localPort, path)
        val requests = AtomicInteger()

        fun serve(heading: String, label: String, link: URI, fixture: String?) {
            server.enabledProtocols = arrayOf("TLSv1.2")
            val body = (fixture ?: "<!doctype html><title>$heading</title><h1>$heading</h1><a href='$link'>$label</a>").toByteArray()
            Thread({
                while (!server.isClosed) {
                    try {
                        server.accept().use { client ->
                            client.soTimeout = 3_000
                            val reader = client.getInputStream().bufferedReader()
                            val request = reader.readLine()
                            val requested = request == "GET $path HTTP/1.1" ||
                                (fixture != null && request?.matches(Regex("GET $path[?]scene=[a-z]+ HTTP/1[.]1")) == true)
                            while (!reader.readLine().isNullOrEmpty()) { /* Consume the request headers. */ }
                            if (requested) requests.incrementAndGet()
                            val status = if (requested) "200 OK" else "404 Not Found"
                            val html = if (requested) body else byteArrayOf()
                            client.getOutputStream().apply {
                                write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
                                    "Content-Length: ${html.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
                                write(html)
                                flush()
                            }
                        }
                    } catch (_: IOException) {
                        if (server.isClosed) return@Thread
                    }
                }
            }, "a20-loopback-https").apply { isDaemon = true; start() }
        }

        override fun close() = server.close()
    }

    private class Certificate(host: OwnerLinkHost) : AutoCloseable {
        private val alias = "a20-https-${UUID.randomUUID()}"
        private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val fingerprint: String
        val encodedLeaf: String
        val tls: SSLContext

        init {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
            generator.initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048).setCertificateSubject(X500Principal("CN=${host.hostname}"))
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS).build())
            val key = generator.generateKeyPair().private
            val certificate = store.getCertificate(alias) as X509Certificate
            encodedLeaf = java.util.Base64.getEncoder().encodeToString(certificate.encoded)
            fingerprint = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") {
                (it.toInt() and 255).toString(16).padStart(2, '0').uppercase()
            }
            val manager = object : X509ExtendedKeyManager() {
                override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = null
                override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
                override fun getServerAliases(type: String?, issuers: Array<out Principal>?) =
                    if (type == "RSA") arrayOf(alias) else null
                override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) =
                    alias.takeIf { type == "RSA" }
                override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                    alias.takeIf { type == "RSA" }
                override fun getCertificateChain(requested: String?): Array<X509Certificate>? =
                    if (requested == alias) arrayOf(certificate) else null
                override fun getPrivateKey(requested: String?): PrivateKey? = key.takeIf { requested == alias }
            }
            tls = SSLContext.getInstance("TLS").apply { init(arrayOf(manager), null, null) }
        }

        override fun close() = store.deleteEntry(alias)
    }
}
