package dev.homeshield.app.net

import dev.homeshield.app.enroll.decodeBase64Url
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec

/** A software key for tests. On the phone the key is in the Keystore and cannot be read like this. */
class SoftwareKey : DeviceKey {
    val pair: KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }
    override val strongBox = false
    override fun publicKeyDer(): ByteArray = pair.public.encoded
    override fun attestationChain(): List<ByteArray> = listOf(byteArrayOf(1, 2, 3), byteArrayOf(4, 5))
    override fun sign(data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(pair.private)
        update(data)
        sign()
    }
}

fun verifies(key: PublicKey, canonical: String, signature: ByteArray): Boolean =
    try {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(canonical.toByteArray(Charsets.UTF_8))
            verify(signature)
        }
    } catch (e: java.security.SignatureException) {
        false
    }

/**
 * The server's rules for the syntax of the signing headers (ARCHITECTURE.md
 * section 4, check 1), written again here. `testdata/header-cases.json`
 * holds this checker to the Go server's verdicts; the signer is then held to
 * this checker.
 */
object HeaderRules {
    fun valid(headers: Map<String, List<String>>, requireDevice: Boolean): Boolean {
        val device = headers[Hs1.HEADER_DEVICE].orEmpty()
        if (requireDevice) {
            if (device.size != 1 || !Hs1.validDeviceId(device[0])) return false
        } else if (device.isNotEmpty()) {
            return false
        }
        val timestamp = headers[Hs1.HEADER_TIMESTAMP].orEmpty().singleOrNull() ?: return false
        if (timestamp.isEmpty() || timestamp.length > 11 || !timestamp.all { it in '0'..'9' }) return false
        if (timestamp.length > 1 && timestamp[0] == '0') return false
        val nonce = headers[Hs1.HEADER_NONCE].orEmpty().singleOrNull() ?: return false
        if (decodeBase64Url(nonce)?.size != Hs1.NONCE_BYTES) return false
        val signature = headers[Hs1.HEADER_SIGNATURE].orEmpty().singleOrNull() ?: return false
        val der = decodeBase64Url(signature) ?: return false
        return der.isNotEmpty() && der.size <= Hs1.MAX_SIGNATURE_BYTES
    }
}

class SigningTest {
    private fun file(name: String): JsonObject = Json.parseToJsonElement(File("../../testdata/$name").readText()).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test
    fun `the shared vectors give the same canonical strings and the same verdicts as the server`() {
        val vectors = file("signing-vectors.json")
        assertEquals(Hs1.SCHEME, vectors.text("scheme"))
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(decodeBase64Url(vectors.text("public_key"))))
        val cases = vectors.getValue("vectors").jsonArray.map { it.jsonObject }
        assertTrue("the file looks truncated", cases.size >= 8)

        var accepted = 0
        var refused = 0
        for (case in cases) {
            val name = case.text("name")
            val body = decodeBase64Url(case.text("body_base64url"))!!
            val canonical = Hs1.canonical(
                case.text("method"), case.text("target"), case.text("timestamp"), case.text("nonce"), case.text("device_id"), body,
            )
            assertEquals(name, case.text("canonical"), canonical)
            val valid = case.getValue("valid").jsonPrimitive.boolean
            assertEquals(name, valid, verifies(key, canonical, decodeBase64Url(case.text("signature"))!!))
            if (valid) accepted++ else refused++
        }
        assertTrue(accepted > 0 && refused > 0)
    }

    @Test
    fun `the canonical string has seven lines and no trailing line feed`() {
        val canonical = Hs1.canonical("post", "/v1/checkin?a=1", "1798000000", "nonce", "", ByteArray(0))
        assertEquals(
            "HS1\nPOST\n/v1/checkin?a=1\n1798000000\nnonce\n\ne3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            canonical,
        )
    }

    private val headerCases = file("header-cases.json").getValue("cases").jsonArray.map { it.jsonObject }

    @Test
    fun `the header rules here give the server's verdict on every shared case`() {
        assertTrue("the file looks truncated", headerCases.size >= 30)
        for (case in headerCases) {
            val headers = case.getValue("headers").jsonObject.mapValues { (_, values) -> values.jsonArray.map { it.jsonPrimitive.content } }
            val requireDevice = case.getValue("require_device").jsonPrimitive.boolean
            assertEquals(case.text("name"), case.getValue("valid").jsonPrimitive.boolean, HeaderRules.valid(headers, requireDevice))
        }
    }

    private val device = "5d2b6c1e0f9a48d3b7c4e1a2f3b4c5d6"
    private val key = SoftwareKey()
    private var clock = 1_798_000_000L
    private val signer = RequestSigner(key::sign, { clock })

    @Test
    fun `every header the signer makes passes the server's rules and verifies`() {
        val body = """{"schema":1}""".toByteArray()
        val lengths = mutableSetOf<Int>()
        // ECDSA signatures vary in length from one to the next; many runs cover the range.
        repeat(400) {
            val headers = signer.headers("POST", "/v1/checkin", device, body)
            assertTrue(HeaderRules.valid(headers.mapValues { listOf(it.value) }, requireDevice = true))
            val signature = decodeBase64Url(headers.getValue(Hs1.HEADER_SIGNATURE))!!
            lengths += signature.size
            val canonical = Hs1.canonical(
                "POST", "/v1/checkin", headers.getValue(Hs1.HEADER_TIMESTAMP), headers.getValue(Hs1.HEADER_NONCE), device, body,
            )
            assertTrue(verifies(key.pair.public, canonical, signature))
        }
        assertTrue("saw signature lengths $lengths", lengths.max() <= Hs1.MAX_SIGNATURE_BYTES && lengths.size > 1)
    }

    @Test
    fun `enrollment headers carry no device and sign an empty device line`() {
        val body = "{}".toByteArray()
        val headers = signer.headers("POST", "/v1/enroll", null, body)
        assertNull(headers[Hs1.HEADER_DEVICE])
        assertTrue(HeaderRules.valid(headers.mapValues { listOf(it.value) }, requireDevice = false))
        val canonical = Hs1.canonical("POST", "/v1/enroll", headers.getValue(Hs1.HEADER_TIMESTAMP), headers.getValue(Hs1.HEADER_NONCE), "", body)
        assertTrue(verifies(key.pair.public, canonical, decodeBase64Url(headers.getValue(Hs1.HEADER_SIGNATURE))!!))
    }

    @Test
    fun `the signature covers the body, the path, the time, the nonce and the device`() {
        val body = "a".toByteArray()
        val headers = signer.headers("POST", "/v1/checkin", device, body)
        val timestamp = headers.getValue(Hs1.HEADER_TIMESTAMP)
        val nonce = headers.getValue(Hs1.HEADER_NONCE)
        val signature = decodeBase64Url(headers.getValue(Hs1.HEADER_SIGNATURE))!!
        fun check(method: String = "POST", target: String = "/v1/checkin", t: String = timestamp, n: String = nonce, d: String = device, b: ByteArray = body) =
            verifies(key.pair.public, Hs1.canonical(method, target, t, n, d, b), signature)

        assertTrue(check())
        assertFalse(check(b = "b".toByteArray()))
        assertFalse(check(target = "/v1/enroll"))
        assertFalse(check(method = "GET"))
        assertFalse(check(t = (clock + 1).toString()))
        assertFalse(check(n = nonce.reversed()))
        assertFalse(check(d = device.reversed()))
        assertFalse(verifies(SoftwareKey().pair.public, Hs1.canonical("POST", "/v1/checkin", timestamp, nonce, device, body), signature))
    }

    @Test
    fun `the timestamp is the clock in seconds and every nonce is new`() {
        clock = 1_798_123_456L
        val first = signer.headers("POST", "/v1/checkin", device, ByteArray(0))
        val second = signer.headers("POST", "/v1/checkin", device, ByteArray(0))
        assertEquals("1798123456", first.getValue(Hs1.HEADER_TIMESTAMP))
        assertNotEquals(first.getValue(Hs1.HEADER_NONCE), second.getValue(Hs1.HEADER_NONCE))
        assertEquals(Hs1.NONCE_BYTES, decodeBase64Url(first.getValue(Hs1.HEADER_NONCE))!!.size)
    }

    @Test
    fun `a malformed device ID or a broken key is refused before anything is sent`() {
        for (bad in listOf("", device.uppercase(), device.dropLast(1), device + "0", "g".repeat(32))) {
            assertThrows(bad, IllegalArgumentException::class.java) { signer.headers("POST", "/v1/checkin", bad, ByteArray(0)) }
        }
        val tooLong = RequestSigner({ ByteArray(73) }, { clock })
        assertThrows(IllegalStateException::class.java) { tooLong.headers("POST", "/v1/checkin", device, ByteArray(0)) }
        val empty = RequestSigner({ ByteArray(0) }, { clock })
        assertThrows(IllegalStateException::class.java) { empty.headers("POST", "/v1/checkin", device, ByteArray(0)) }
    }

    @Test
    fun `a clock at or before 1970 signs nothing`() {
        // The server reads the time as plain digits; a minus sign or a zero would only be refused there.
        for (broken in listOf(0L, -1L, -1_798_000_000L)) {
            clock = broken
            assertThrows(IllegalArgumentException::class.java) { signer.headers("POST", "/v1/checkin", device, ByteArray(0)) }
        }
    }
}
