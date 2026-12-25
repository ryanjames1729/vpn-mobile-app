package dev.homeshield.app.net

import android.annotation.SuppressLint
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509ExtendedTrustManager

class HttpReply(val status: Int, val body: ByteArray)

/** Thrown, wrapped by the TLS layer, when the server's key is not the pinned one. */
class PinMismatchException : CertificateException("the server's certificate does not match the pin")

/** True when [error] or anything that caused it is a pin mismatch. */
fun isPinMismatch(error: Throwable): Boolean =
    generateSequence(error) { it.cause.takeIf { cause -> cause !== it } }.take(10).any { it is PinMismatchException }

/** What sends a request. The real one is [PinnedHttps]; tests use a fake. */
fun interface Transport {
    @Throws(IOException::class)
    fun post(url: String, headers: Map<String, String>, body: ByteArray): HttpReply
}

/**
 * HTTPS to exactly one server: the one whose certificate carries the public
 * key that [pin] is the SHA-256 of (docs/ARCHITECTURE.md section 2.5).
 *
 * The pin is the whole of the trust decision. Certificate authorities are
 * not consulted, so no authority, and no certificate the owner or anyone
 * else has installed on the phone, can stand in for the server. Names and
 * dates are not consulted either: the certificate is self-signed for an
 * address, and a wrong clock on the phone must not cut it off from the
 * server.
 */
class PinnedHttps(pin: ByteArray) : Transport {
    private val pin = pin.copyOf()

    init {
        require(pin.size == 32) { "a pin is 32 bytes" }
    }

    private fun matches(certificate: X509Certificate): Boolean =
        // getEncoded() is the certificate's SubjectPublicKeyInfo, which is what the server hashes.
        MessageDigest.isEqual(Hs1.sha256(certificate.publicKey.encoded), pin)

    // Lint warns about any hand-written trust manager, because most of them
    // accept everything. This one accepts less than the default: one key.
    @SuppressLint("CustomX509TrustManager")
    internal val trustManager = object : X509ExtendedTrustManager() {
        private fun check(chain: Array<out X509Certificate>?) {
            val leaf = chain?.firstOrNull() ?: throw CertificateException("the server sent no certificate")
            if (!matches(leaf)) throw PinMismatchException()
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = check(chain)
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = check(chain)

        private fun noClients(): Nothing = throw CertificateException("this app is never a TLS server")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = noClients()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) = noClients()
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) = noClients()
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val sockets: SSLSocketFactory =
        Tls13Only(SSLContext.getInstance(TLS_1_3).apply { init(null, arrayOf(trustManager), null) }.socketFactory)

    /**
     * Asked after the handshake whether this is the right server. The address
     * is not what identifies it; the key is, so the key is checked again on
     * the session that was actually set up.
     */
    internal val verifier = HostnameVerifier { _, session ->
        try {
            (session.peerCertificates.firstOrNull() as? X509Certificate)?.let(::matches) ?: false
        } catch (e: SSLException) {
            false
        }
    }

    override fun post(url: String, headers: Map<String, String>, body: ByteArray): HttpReply {
        val target = URL(url)
        if (target.protocol != "https") throw IOException("only https is spoken")
        // NO_PROXY: a proxy set on the phone must not see or carry these requests.
        val connection = target.openConnection(Proxy.NO_PROXY) as HttpsURLConnection
        try {
            connection.sslSocketFactory = sockets
            connection.hostnameVerifier = verifier
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            // The body is small and is buffered, not streamed: with a streamed body some
            // HTTP stacks throw away the server's answer to a refused request, and that
            // answer can carry the server's time.
            connection.setRequestProperty("Content-Type", "application/json")
            for ((name, value) in headers) connection.setRequestProperty(name, value)
            connection.outputStream.use { it.write(body) }

            val status = connection.responseCode
            val stream = if (status >= 400) connection.errorStream else connection.inputStream
            val reply = stream?.use { input ->
                // The server's answers are a few hundred bytes. More than the cap is not read.
                val buffer = ByteArray(MAX_REPLY_BYTES)
                var filled = 0
                while (filled < buffer.size) {
                    val read = input.read(buffer, filled, buffer.size - filled)
                    if (read < 0) break
                    filled += read
                }
                buffer.copyOf(filled)
            } ?: ByteArray(0)
            return HttpReply(status, reply)
        } finally {
            connection.disconnect()
        }
    }

    /** Hands out sockets that speak TLS 1.3 and nothing older, like the server. */
    private class Tls13Only(private val inner: SSLSocketFactory) : SSLSocketFactory() {
        private fun only13(socket: Socket): Socket {
            (socket as? SSLSocket)?.enabledProtocols = arrayOf(TLS_1_3)
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = inner.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites
        override fun createSocket(): Socket = only13(inner.createSocket())
        override fun createSocket(s: Socket?, host: String?, port: Int, autoClose: Boolean): Socket =
            only13(inner.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int): Socket = only13(inner.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            only13(inner.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress?, port: Int): Socket = only13(inner.createSocket(host, port))
        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            only13(inner.createSocket(address, port, localAddress, localPort))
    }

    private companion object {
        const val TLS_1_3 = "TLSv1.3"
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val READ_TIMEOUT_MILLIS = 15_000
        const val MAX_REPLY_BYTES = 64 * 1024
    }
}
