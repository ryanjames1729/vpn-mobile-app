package dev.homeshield.app.net

import dev.homeshield.app.enroll.encodeBase64Url
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Request signing, scheme HS1 (docs/ARCHITECTURE.md section 4). The Go
 * server implements the other side; `testdata/signing-vectors.json` and
 * `testdata/header-cases.json` hold both to the same rules.
 */
object Hs1 {
    const val SCHEME = "HS1"
    const val HEADER_DEVICE = "X-HS-Device"
    const val HEADER_TIMESTAMP = "X-HS-Timestamp"
    const val HEADER_NONCE = "X-HS-Nonce"
    const val HEADER_SIGNATURE = "X-HS-Signature"
    const val NONCE_BYTES = 16

    /** A DER-encoded P-256 signature is at most this long; the server refuses longer ones. */
    const val MAX_SIGNATURE_BYTES = 72

    private val DEVICE_ID = Regex("^[0-9a-f]{32}$")

    fun validDeviceId(id: String): Boolean = DEVICE_ID.matches(id)

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /**
     * The string that is signed. [target] is the path and query exactly as
     * sent; [deviceId] is empty on enrollment.
     */
    fun canonical(method: String, target: String, timestamp: String, nonce: String, deviceId: String, body: ByteArray): String =
        listOf(SCHEME, method.uppercase(), target, timestamp, nonce, deviceId, hex(sha256(body))).joinToString("\n")
}

/**
 * Builds the four signing headers for one request. [sign] is given the
 * canonical string's bytes and returns a DER ECDSA P-256 signature over
 * their SHA-256; on the phone that happens inside the Android Keystore.
 */
class RequestSigner(
    private val sign: (ByteArray) -> ByteArray,
    private val nowSeconds: () -> Long,
    private val random: SecureRandom = SecureRandom(),
) {
    /** [deviceId] is null on enrollment, where the device header is left out. */
    fun headers(method: String, target: String, deviceId: String?, body: ByteArray): Map<String, String> {
        require(deviceId == null || Hs1.validDeviceId(deviceId)) { "not a device ID" }
        val seconds = nowSeconds()
        require(seconds > 0) { "the clock is before 1970" }
        val timestamp = seconds.toString()
        val nonce = encodeBase64Url(ByteArray(Hs1.NONCE_BYTES).also(random::nextBytes))
        val signature = sign(Hs1.canonical(method, target, timestamp, nonce, deviceId.orEmpty(), body).toByteArray(Charsets.UTF_8))
        check(signature.isNotEmpty() && signature.size <= Hs1.MAX_SIGNATURE_BYTES) { "the key did not produce a P-256 signature" }
        return buildMap {
            if (deviceId != null) put(Hs1.HEADER_DEVICE, deviceId)
            put(Hs1.HEADER_TIMESTAMP, timestamp)
            put(Hs1.HEADER_NONCE, nonce)
            put(Hs1.HEADER_SIGNATURE, encodeBase64Url(signature))
        }
    }
}
