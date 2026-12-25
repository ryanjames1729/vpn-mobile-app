package dev.homeshield.app.net

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsParameters
import com.sun.net.httpserver.HttpsServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import java.lang.reflect.Proxy
import java.net.Socket
import java.security.cert.Certificate
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * The pinned client against real TLS servers on this machine. Each server
 * gets a fresh key made by the JDK's `keytool`, so no key is kept in the
 * repository.
 */
class PinnedHttpsTest {
    private class Server(val pin: ByteArray, val url: String, val requests: AtomicInteger, val stop: () -> Unit) {
        var lastBody = ByteArray(0)
        var lastHeader: String? = null
    }

    private val servers = mutableListOf<Server>()

    @After
    fun stopServers() = servers.forEach { it.stop() }

    /**
     * [extraArgs] go to keytool, to make an expired certificate or one for
     * another address. [protocols] limits what the server will speak.
     */
    private fun server(
        vararg extraArgs: String,
        protocols: Array<String>? = null,
        status: Int = 200,
        reply: ByteArray = """{"ok":true}""".toByteArray(),
        location: String? = null,
    ): Server {
        val dir = Files.createTempDirectory("hs-tls").toFile()
        val file = File(dir, "server.p12")
        val password = ByteArray(12).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "server", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=homeshield", "-storetype", "PKCS12", "-keystore", file.path, "-storepass", password, *extraArgs,
        ).redirectErrorStream(true).start()
        val output = made.inputStream.readBytes().toString(Charsets.UTF_8)
        check(made.waitFor() == 0) { "keytool failed: $output" }

        val store = KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, password.toCharArray()) } }
        dir.deleteRecursively()
        val context = SSLContext.getInstance("TLS").apply {
            init(KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password.toCharArray()) }.keyManagers, null, null)
        }
        val http = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.httpsConfigurator = object : HttpsConfigurator(context) {
            override fun configure(params: HttpsParameters) {
                val settings = context.defaultSSLParameters
                if (protocols != null) settings.protocols = protocols
                params.setSSLParameters(settings)
            }
        }
        val certificate = store.getCertificate("server") as X509Certificate
        val server = Server(Hs1.sha256(certificate.publicKey.encoded), "https://127.0.0.1:${http.address.port}", AtomicInteger()) { http.stop(0) }
        http.createContext("/") { exchange ->
            server.requests.incrementAndGet()
            server.lastBody = exchange.requestBody.readBytes()
            server.lastHeader = exchange.requestHeaders.getFirst("X-HS-Nonce")
            if (location != null) exchange.responseHeaders.add("Location", location)
            exchange.sendResponseHeaders(status, reply.size.toLong())
            exchange.responseBody.use { it.write(reply) }
        }
        http.start()
        servers += server
        return server
    }

    private val body = """{"schema":1}""".toByteArray()

    @Test
    fun `the pinned server is spoken to`() {
        val server = server()
        val reply = PinnedHttps(server.pin).post(server.url + "/v1/checkin", mapOf("X-HS-Nonce" to "abc"), body)
        assertEquals(200, reply.status)
        assertEquals("""{"ok":true}""", reply.body.toString(Charsets.UTF_8))
        assertArrayEquals(body, server.lastBody)
        assertEquals("abc", server.lastHeader)
    }

    @Test
    fun `a server with any other key is refused before anything is sent to it`() {
        val real = server()
        val impostor = server()
        val error = assertThrows(IOException::class.java) { PinnedHttps(real.pin).post(impostor.url + "/v1/checkin", emptyMap(), body) }
        assertTrue(error.toString(), isPinMismatch(error))
        assertEquals("the impostor must never see the request", 0, impostor.requests.get())

        val nobody = ByteArray(32) { 7 }
        val second = assertThrows(IOException::class.java) { PinnedHttps(nobody).post(real.url + "/v1/checkin", emptyMap(), body) }
        assertTrue(isPinMismatch(second))
        assertEquals(0, real.requests.get())
    }

    @Test
    fun `the key decides, not the certificate's dates or the address in it`() {
        // Expired two days ago, and made out to another address than the one dialled.
        val server = server("-startdate", "-10d", "-validity", "8", "-ext", "san=ip:10.8.0.1")
        assertEquals(200, PinnedHttps(server.pin).post(server.url + "/v1/checkin", emptyMap(), body).status)
    }

    @Test
    fun `a server that speaks only an older TLS is refused`() {
        val server = server(protocols = arrayOf("TLSv1.2"))
        val error = assertThrows(IOException::class.java) { PinnedHttps(server.pin).post(server.url + "/v1/checkin", emptyMap(), body) }
        assertFalse(isPinMismatch(error))
        assertEquals(0, server.requests.get())
    }

    @Test
    fun `nothing is sent without TLS, and a redirect is not followed`() {
        assertThrows(IOException::class.java) { PinnedHttps(ByteArray(32)).post("http://127.0.0.1:9/v1/checkin", emptyMap(), body) }

        val elsewhere = server()
        val redirecting = server(status = 307, location = elsewhere.url + "/v1/checkin")
        val reply = PinnedHttps(redirecting.pin).post(redirecting.url + "/v1/checkin", emptyMap(), body)
        assertEquals(307, reply.status)
        assertEquals(0, elsewhere.requests.get())
    }

    @Test
    fun `an error answer is read, and a huge answer is cut off`() {
        val refusing = server(status = 401, reply = """{"error":"unauthorized"}""".toByteArray())
        val refused = PinnedHttps(refusing.pin).post(refusing.url + "/v1/checkin", emptyMap(), body)
        assertEquals(401, refused.status)
        assertEquals("""{"error":"unauthorized"}""", refused.body.toString(Charsets.UTF_8))

        val flooding = server(reply = ByteArray(300_000) { 'x'.code.toByte() })
        assertEquals(64 * 1024, PinnedHttps(flooding.pin).post(flooding.url + "/v1/checkin", emptyMap(), body).body.size)
    }

    @Test
    fun `no answer at all is an ordinary failure, not a pin mismatch`() {
        val server = server()
        server.stop()
        val error = assertThrows(IOException::class.java) { PinnedHttps(server.pin).post(server.url + "/v1/checkin", emptyMap(), body) }
        assertFalse(isPinMismatch(error))
    }

    private fun exampleCertificate(): X509Certificate {
        val example = Json.parseToJsonElement(File("../../testdata/pin-example.json").readText()).jsonObject
        val der = Base64.getDecoder().decode(example.getValue("certificate_der_base64").jsonPrimitive.content)
        return CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    }

    /** A finished TLS session whose only answer is the certificates the other side showed. */
    private fun session(peer: () -> Array<Certificate>): SSLSession =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SSLSession::class.java)) { _, method, _ ->
            if (method.name == "getPeerCertificates") peer() else throw UnsupportedOperationException(method.name)
        } as SSLSession

    @Test
    fun `the trust check accepts the pinned key and nothing else, a missing certificate included`() {
        val certificate = exampleCertificate()
        val pinned = PinnedHttps(Hs1.sha256(certificate.publicKey.encoded)).trustManager
        val other = PinnedHttps(ByteArray(32) { 7 }).trustManager

        pinned.checkServerTrusted(arrayOf(certificate), "ECDHE_ECDSA")
        pinned.checkServerTrusted(arrayOf(certificate), "ECDHE_ECDSA", null as Socket?)
        pinned.checkServerTrusted(arrayOf(certificate), "ECDHE_ECDSA", null as SSLEngine?)
        assertThrows(PinMismatchException::class.java) { other.checkServerTrusted(arrayOf(certificate), "ECDHE_ECDSA") }
        assertThrows(PinMismatchException::class.java) { other.checkServerTrusted(arrayOf(certificate), "ECDHE_ECDSA", null as Socket?) }
        assertThrows(PinMismatchException::class.java) { other.checkServerTrusted(arrayOf(certificate), "ECDHE_ECDSA", null as SSLEngine?) }
        // No certificate is not a match.
        assertThrows(CertificateException::class.java) { pinned.checkServerTrusted(emptyArray(), "ECDHE_ECDSA") }
        assertThrows(CertificateException::class.java) { pinned.checkServerTrusted(null, "ECDHE_ECDSA") }
        // The app is never the server side of a connection, and vouches for no authority.
        assertThrows(CertificateException::class.java) { pinned.checkClientTrusted(arrayOf(certificate), "EC") }
        assertEquals(0, pinned.acceptedIssuers.size)
    }

    @Test
    fun `the check on the finished session asks for the pinned key again, whatever name was dialled`() {
        val certificate = exampleCertificate()
        val pinned = PinnedHttps(Hs1.sha256(certificate.publicKey.encoded)).verifier
        val other = PinnedHttps(ByteArray(32) { 7 }).verifier

        assertTrue(pinned.verify("10.8.0.1", session { arrayOf(certificate) }))
        assertTrue(pinned.verify("anything.example", session { arrayOf(certificate) }))
        assertFalse(other.verify("10.8.0.1", session { arrayOf(certificate) }))
        assertFalse(pinned.verify("10.8.0.1", session { emptyArray() }))
        assertFalse(pinned.verify("10.8.0.1", session { throw SSLPeerUnverifiedException("no certificate") }))
    }

    @Test
    fun `a pin must be 32 bytes`() {
        assertThrows(IllegalArgumentException::class.java) { PinnedHttps(ByteArray(31)) }
        assertThrows(IllegalArgumentException::class.java) { PinnedHttps(ByteArray(33)) }
    }
}
