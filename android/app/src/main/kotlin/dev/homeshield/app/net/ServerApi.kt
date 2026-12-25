package dev.homeshield.app.net

import dev.homeshield.app.enroll.encodeBase64Url
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException

/** How one request to the server ended. */
sealed interface CallOutcome {
    /** [deviceId] is set only in the answer to an enrollment. */
    data class Accepted(val serverTime: Long, val intervalSeconds: Long, val deviceId: String?) : CallOutcome

    /**
     * Refused because the phone's clock and the server's differ by more than
     * 5 minutes. The server says its time only to a sender whose signature
     * was good, so this cannot come from a stranger.
     */
    data class ClockSkew(val serverTime: Long, val phoneTime: Long) : CallOutcome

    /** 401 with no reason given. The server never says why. */
    data object Refused : CallOutcome

    /** The server understood who sent it and rejected the content. [message] is the server's. */
    data class Rejected(val message: String) : CallOutcome
    data object TooMany : CallOutcome
    data class ServerError(val status: Int) : CallOutcome

    /** The answer came from the right server but made no sense. */
    data object BadAnswer : CallOutcome

    /** Something answered, and it was not the server confirmed at enrollment. Nothing was sent to it. */
    data object PinMismatch : CallOutcome

    /** No answer: no tunnel, no network, a timeout. [kind] is the error's class name only. */
    data class Unreachable(val kind: String) : CallOutcome

    /** The phone could not make or use its key, or build the request. Nothing was sent. */
    data class LocalFailure(val kind: String) : CallOutcome
}

@Serializable
private class EnrollBody(
    val token: String,
    @SerialName("public_key") val publicKey: String,
    val attestation: List<String>,
)

@Serializable
private class Answer(
    @SerialName("device_id") val deviceId: String? = null,
    @SerialName("server_time") val serverTime: Long? = null,
    @SerialName("interval_seconds") val intervalSeconds: Long? = null,
    val error: String? = null,
)

private val json = Json { ignoreUnknownKeys = true }

/** The enrollment request body: token, public key and attestation chain (section 3, step 6). */
fun enrollBody(token: String, key: DeviceKey): ByteArray =
    json.encodeToString(
        EnrollBody.serializer(),
        EnrollBody(token, encodeBase64Url(key.publicKeyDer()), key.attestationChain().map(::encodeBase64Url)),
    ).toByteArray(Charsets.UTF_8)

/** The two calls the phone makes. [serverUrl] is `https://address:port`, as checked in the enrollment link. */
class ServerApi(
    private val transport: Transport,
    private val signer: RequestSigner,
    private val serverUrl: String,
    private val nowSeconds: () -> Long,
) {
    fun enroll(token: String, key: DeviceKey): CallOutcome {
        val outcome = call(ENROLL_PATH, null, enrollBody(token, key))
        // An enrollment that does not say which device was created did not succeed.
        return if (outcome is CallOutcome.Accepted && outcome.deviceId == null) CallOutcome.BadAnswer else outcome
    }

    fun checkIn(deviceId: String, report: ByteArray): CallOutcome = call(CHECKIN_PATH, deviceId, report)

    private fun call(path: String, deviceId: String?, body: ByteArray): CallOutcome {
        val reply = try {
            transport.post(serverUrl + path, signer.headers("POST", path, deviceId, body), body)
        } catch (e: IOException) {
            return if (isPinMismatch(e)) CallOutcome.PinMismatch else CallOutcome.Unreachable(e.javaClass.simpleName)
        }
        return read(reply, nowSeconds())
    }

    companion object {
        const val ENROLL_PATH = "/v1/enroll"
        const val CHECKIN_PATH = "/v1/checkin"
        const val MAX_MESSAGE_LENGTH = 200

        /** Turns the server's answer into an outcome. Pure, so every branch is tested. */
        fun read(reply: HttpReply, phoneTime: Long): CallOutcome {
            val answer = try {
                json.decodeFromString(Answer.serializer(), reply.body.toString(Charsets.UTF_8))
            } catch (e: SerializationException) {
                null
            } catch (e: IllegalArgumentException) {
                null
            }
            return when (reply.status) {
                200 -> {
                    val time = answer?.serverTime
                    val interval = answer?.intervalSeconds
                    val device = answer?.deviceId
                    if (time == null || interval == null || interval <= 0 || (device != null && !Hs1.validDeviceId(device))) {
                        CallOutcome.BadAnswer
                    } else {
                        CallOutcome.Accepted(time, interval, device)
                    }
                }
                401 -> answer?.serverTime?.let { CallOutcome.ClockSkew(it, phoneTime) } ?: CallOutcome.Refused
                400, 413 -> CallOutcome.Rejected(printable(answer?.error))
                429 -> CallOutcome.TooMany
                else -> CallOutcome.ServerError(reply.status)
            }
        }

        /** The server's words, cut short and stripped to plain characters before they are shown. */
        private fun printable(text: String?): String =
            text.orEmpty().filter { it in ' '..'~' }.take(MAX_MESSAGE_LENGTH).ifEmpty { "no reason given" }
    }
}
