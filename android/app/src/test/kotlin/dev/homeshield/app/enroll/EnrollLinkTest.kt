package dev.homeshield.app.enroll

import dev.homeshield.app.net.Hs1
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URLEncoder
import java.security.cert.CertificateFactory
import java.util.Base64

/** A made-up link of the right shape. The code in it opens nothing. */
object TestLinks {
    val pin = ByteArray(32) { (it * 7).toByte() }
    val token: String = encodeBase64Url(ByteArray(32) { (it + 100).toByte() })

    private fun enc(text: String) = URLEncoder.encode(text, Charsets.UTF_8)

    fun link(
        url: String = "https://10.8.0.1:8443",
        pin: String = encodeBase64Url(this.pin),
        token: String = this.token,
        name: String = "pixel",
    ) = "homeshield://enroll?n=${enc(name)}&p=${enc(pin)}&t=${enc(token)}&u=${enc(url)}"
}

class EnrollLinkTest {
    private fun ok(text: String) = (parseEnrollLink(text) as ParsedLink.Ok).link
    private fun bad(text: String) = (parseEnrollLink(text) as ParsedLink.Bad).reason

    @Test
    fun `a link as the server makes it is read`() {
        val link = ok(TestLinks.link())
        assertEquals("https://10.8.0.1:8443", link.serverUrl)
        assertArrayEquals(TestLinks.pin, link.pin)
        assertEquals(TestLinks.token, link.token)
        assertEquals("pixel", link.name)
        assertEquals("0007-0E15-1C23-2A31", link.fingerprint)
    }

    @Test
    fun `space around a pasted link is ignored, and the default port is made explicit`() {
        assertEquals("https://10.8.0.1:8443", ok("  " + TestLinks.link() + "\n").serverUrl)
        assertEquals("https://192.168.7.2:443", ok(TestLinks.link(url = "https://192.168.7.2")).serverUrl)
    }

    @Test
    fun `only a private address over https is accepted as the server`() {
        for (url in listOf("https://10.0.2.2:8443", "https://172.16.0.1:8443", "https://172.31.255.254:1", "https://192.168.1.10:65535")) {
            assertEquals(url, ok(TestLinks.link(url = url)).serverUrl)
        }
        val refused = listOf(
            "http://10.8.0.1:8443", // not encrypted
            "https://127.0.0.1:8443", // this phone itself: an app on it could be listening
            "https://8.8.8.8:8443", // the public internet
            "https://172.15.0.1:8443", "https://172.32.0.1:8443", "https://192.169.0.1:8443", "https://11.0.0.1:8443",
            "https://100.64.0.1:8443", "https://169.254.1.1:8443", "https://0.0.0.0:8443",
            "https://example.com:8443", "https://localhost:8443", "https://[::1]:8443", "https://[fd00::1]:8443",
            "https://10.8.0.1:8443/path", "https://10.8.0.1:8443/", "https://10.8.0.1:8443?x=1", "https://10.8.0.1:8443#f",
            "https://user@10.8.0.1:8443", "https://10.8.0.1:0", "https://10.8.0.1:70000", "https://10.8.0.1:-1",
            "https://10.8.0.256:8443", "https://10.8.0:8443", "https://10.8.0.1.evil.example:8443", "https://010.8.0.1.:8443",
            "HTTPS://10.8.0.1:8443", "ftp://10.8.0.1", "10.8.0.1:8443", "",
            // Written with leading zeros, an address reads as 10.x here and as something else to a resolver.
            "https://010.8.0.1:8443", "https://10.08.0.1:8443", "https://10.8.0.01:8443", "https://0010.8.0.1:8443",
            "https://0x0a.8.0.1:8443", "https://10.8.1:8443", "https://168431617:8443",
        )
        for (url in refused) {
            assertTrue(url, parseEnrollLink(TestLinks.link(url = url)) is ParsedLink.Bad)
        }
    }

    @Test
    fun `a link longer than any real one is refused whatever it holds`() {
        // Zeros in front of the port are the one way to make an otherwise good link long.
        val padded = TestLinks.link(url = "https://10.8.0.1:" + "0".repeat(MAX_LINK_LENGTH) + "8443")
        assertTrue(parseEnrollLink(padded) is ParsedLink.Bad)
        assertEquals("https://10.8.0.1:8443", ok(TestLinks.link(url = "https://10.8.0.1:008443")).serverUrl)
    }

    @Test
    fun `private address ranges are exact`() {
        assertTrue(isPrivateIpv4("10.0.0.0") && isPrivateIpv4("10.255.255.255"))
        assertTrue(isPrivateIpv4("172.16.0.0") && isPrivateIpv4("172.31.255.255"))
        assertTrue(isPrivateIpv4("192.168.0.0") && isPrivateIpv4("192.168.255.255"))
        for (host in listOf("9.255.255.255", "11.0.0.0", "172.15.255.255", "172.32.0.0", "192.167.1.1", "192.169.1.1", "10.1.1", "10.1.1.1.1", "10.1.1.999", "a.b.c.d", "",
            "010.1.1.1", "10.01.1.1", "10.1.1.00", "192.168.001.1", "172.016.0.1", " 10.1.1.1", "10.1.1.1 ", "10.1.1.1\n")) {
            assertFalse(host, isPrivateIpv4(host))
        }
    }

    @Test
    fun `a damaged pin, code or name is refused`() {
        val good = encodeBase64Url(TestLinks.pin)
        for (pin in listOf("", good.dropLast(1), good + "A", good + "=", good.replace('A', '+'), Base64.getEncoder().encodeToString(TestLinks.pin), "not a pin")) {
            assertTrue(pin, parseEnrollLink(TestLinks.link(pin = pin)) is ParsedLink.Bad)
        }
        for (token in listOf("", TestLinks.token.dropLast(1), TestLinks.token + "AAAA", TestLinks.token + "=", "x")) {
            assertTrue(token, parseEnrollLink(TestLinks.link(token = token)) is ParsedLink.Bad)
        }
        for (name in listOf("", "-pixel", "pixel phone", "a".repeat(33), "pixel\n", "<b>")) {
            assertTrue(name, parseEnrollLink(TestLinks.link(name = name)) is ParsedLink.Bad)
        }
        assertEquals("a".repeat(32), ok(TestLinks.link(name = "a".repeat(32))).name)
    }

    @Test
    fun `anything that is not exactly an enrollment link is refused`() {
        val link = TestLinks.link()
        val refused = listOf(
            "", "   ", "hello", "https://10.8.0.1:8443",
            link.replace("homeshield://", "homeshield2://"),
            link.replace("://enroll?", "://other?"),
            link.replace("://enroll?", "://enroll/path?"),
            link + "#fragment",
            link + "&x=1", // a part the server never sends
            link + "&u=https%3A%2F%2F10.9.9.9%3A8443", // a second server after the first
            link.substringBefore("&u="), // no server
            link.replace("&p=", "&q="),
            link + "%zz",
            "homeshield://enroll",
            "homeshield://enroll?",
            "homeshield:enroll?" + link.substringAfter('?'),
            link + "&n=" + "a".repeat(MAX_LINK_LENGTH),
        )
        for (text in refused) assertTrue(text.take(60), parseEnrollLink(text) is ParsedLink.Bad)
    }

    @Test
    fun `the reason a link was refused never repeats the link`() {
        val secret = TestLinks.token
        for (text in listOf(TestLinks.link(url = "https://8.8.8.8:1"), TestLinks.link(pin = "x"), TestLinks.link(name = "bad name"), TestLinks.link() + "&x=1")) {
            val reason = bad(text)
            assertFalse(reason, secret in reason || "8.8.8.8" in reason || "bad name" in reason)
        }
        assertFalse(secret in ok(TestLinks.link()).toString())
    }

    @Test
    fun `base64url is decoded the way the server decodes it`() {
        assertArrayEquals(byteArrayOf(0, 1, 2), decodeBase64Url("AAEC"))
        assertArrayEquals(byteArrayOf(-5, -1), decodeBase64Url("-_8"))
        assertArrayEquals(ByteArray(0), decodeBase64Url(""))
        for (text in listOf("AAEC=", "AA==", "+/8", "AAE C", "A", "AAECA", "-_9")) { // "-_9" has stray bits after the last byte
            assertNull(text, decodeBase64Url(text))
        }
        val bytes = ByteArray(40) { (it * 13).toByte() }
        assertArrayEquals(bytes, decodeBase64Url(encodeBase64Url(bytes)))
    }

    @Test
    fun `the pin and fingerprint of a server certificate are what the server says they are`() {
        // Made by the Go server's own code: server/api/internal/tlscert/pinexample_test.go.
        val example = Json.parseToJsonElement(File("../../testdata/pin-example.json").readText()).jsonObject
        val der = Base64.getDecoder().decode(example.getValue("certificate_der_base64").jsonPrimitive.content)
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())

        val pin = Hs1.sha256(certificate.publicKey.encoded)
        assertEquals(example.getValue("pin").jsonPrimitive.content, encodeBase64Url(pin))
        assertEquals(example.getValue("fingerprint").jsonPrimitive.content, fingerprintOf(pin))
    }
}
