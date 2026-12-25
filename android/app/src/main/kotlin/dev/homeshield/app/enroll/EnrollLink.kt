package dev.homeshield.app.enroll

import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.util.Base64

/**
 * An enrollment link, checked (docs/ARCHITECTURE.md section 3):
 * `homeshield://enroll?u=https://10.8.0.1:8443&p=<pin>&t=<token>&n=<name>`.
 *
 * [token] is a secret until it has been used. It is kept in memory only and
 * never written to storage or to the log.
 */
class EnrollLink(
    /** `https://<address>:<port>`, with nothing after the port. */
    val serverUrl: String,
    /** SHA-256 of the server certificate's public key, 32 bytes. */
    val pin: ByteArray,
    val token: String,
    val name: String,
) {
    val fingerprint: String get() = fingerprintOf(pin)

    /** Never prints the token. */
    override fun toString() = "EnrollLink($serverUrl, $fingerprint, $name)"
}

sealed interface ParsedLink {
    data class Ok(val link: EnrollLink) : ParsedLink

    /** [reason] is safe to show: it never repeats any part of the link. */
    data class Bad(val reason: String) : ParsedLink
}

const val MAX_LINK_LENGTH = 1024
const val PIN_BYTES = 32
const val TOKEN_BYTES = 32

private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$")
private val BASE64URL = Regex("^[A-Za-z0-9_-]*$")
// No leading zeros: some resolvers read "010" as octal 8, others as a name to look up.
private const val OCTET = "(0|[1-9]\\d{0,2})"
private val IPV4 = Regex("^$OCTET\\.$OCTET\\.$OCTET\\.$OCTET$")

/**
 * The short form of a pin that a person compares by eye: the first 8 bytes
 * as four groups of hex. The server prints the same (`admin.sh pin`).
 */
fun fingerprintOf(pin: ByteArray): String =
    pin.take(8).joinToString("") { "%02X".format(it) }.chunked(4).joinToString("-")

/**
 * Decodes base64url without padding, as the server does: only the URL
 * alphabet, no padding, and no stray bits after the last byte.
 */
fun decodeBase64Url(text: String): ByteArray? {
    if (!BASE64URL.matches(text) || text.length % 4 == 1) return null
    val bytes = try {
        Base64.getUrlDecoder().decode(text)
    } catch (e: IllegalArgumentException) {
        return null
    }
    return if (encodeBase64Url(bytes) == text) bytes else null
}

fun encodeBase64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

/**
 * The server must be reached by a private IPv4 address, which is what a
 * WireGuard tunnel address is. A name, a public address or this phone
 * itself (127.x) is refused: the API is never on the public internet, and an
 * app on this phone must not be able to pose as the server. Only the plain
 * form of an address is accepted (four decimal numbers, no leading zeros),
 * so the address shown to the owner is the one that is connected to.
 */
fun isPrivateIpv4(host: String): Boolean {
    val parts = IPV4.matchEntire(host)?.groupValues?.drop(1)?.map { it.toInt() } ?: return false
    if (parts.any { it > 255 }) return false
    val (a, b) = parts
    return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
}

private fun checkServerUrl(text: String): String? {
    val uri = try {
        URI(text)
    } catch (e: URISyntaxException) {
        return null
    }
    val host = uri.host ?: return null
    val plain = uri.scheme == "https" && uri.rawUserInfo == null && uri.rawPath.isNullOrEmpty() &&
        uri.rawQuery == null && uri.rawFragment == null
    if (!plain || !isPrivateIpv4(host)) return null
    val port = if (uri.port == -1) 443 else uri.port
    if (port !in 1..65535) return null
    return "https://$host:$port"
}

fun parseEnrollLink(text: String): ParsedLink {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return ParsedLink.Bad("There is no link.")
    if (trimmed.length > MAX_LINK_LENGTH) return ParsedLink.Bad("The link is too long to be an enrollment link.")
    val uri = try {
        URI(trimmed)
    } catch (e: URISyntaxException) {
        return ParsedLink.Bad("That is not a homeshield enrollment link.")
    }
    if (uri.scheme != "homeshield" || uri.host != "enroll" || !uri.rawPath.isNullOrEmpty() || uri.rawFragment != null) {
        return ParsedLink.Bad("That is not a homeshield enrollment link.")
    }

    val fields = mutableMapOf<String, String>()
    for (pair in uri.rawQuery.orEmpty().split('&')) {
        val key = pair.substringBefore('=')
        val value = try {
            URLDecoder.decode(pair.substringAfter('=', ""), Charsets.UTF_8)
        } catch (e: IllegalArgumentException) {
            return ParsedLink.Bad("The link is damaged.")
        }
        // Each part exactly once and nothing else, so a link cannot carry a
        // second, different server next to the one that gets shown.
        if (key !in setOf("u", "p", "t", "n") || fields.put(key, value) != null) {
            return ParsedLink.Bad("The link is damaged or was not made by this server software.")
        }
    }
    if (fields.size != 4) return ParsedLink.Bad("The link is incomplete.")

    val serverUrl = checkServerUrl(fields.getValue("u"))
        ?: return ParsedLink.Bad("The link names a server that is not a private (tunnel) address, so it was refused.")
    val pin = decodeBase64Url(fields.getValue("p"))?.takeIf { it.size == PIN_BYTES }
        ?: return ParsedLink.Bad("The link's certificate pin is damaged.")
    val token = fields.getValue("t")
    if (decodeBase64Url(token)?.size != TOKEN_BYTES) return ParsedLink.Bad("The link's one-time code is damaged.")
    val name = fields.getValue("n")
    if (!NAME.matches(name)) return ParsedLink.Bad("The link's device name is damaged.")

    return ParsedLink.Ok(EnrollLink(serverUrl, pin, token, name))
}
