package dev.homeshield.app.enroll

/**
 * Decides whether an enrollment link is listened to at all.
 *
 * Any app on the phone, and any web page, can send a `homeshield://` link.
 * So a link is accepted only in the 5 minutes after the owner tapped
 * "Enroll", only while the app is not enrolled, and only once: the first
 * link taken closes the window. What it names is then shown for the owner to
 * compare with the server's own output before anything is sent.
 */
class EnrollmentWindow(
    /** A clock that only goes forward, in milliseconds. */
    private val now: () -> Long,
    private val enrolled: () -> Boolean,
) {
    sealed interface State {
        data object Idle : State
        data class Armed(val untilMillis: Long) : State
        data class Pending(val link: EnrollLink, val untilMillis: Long) : State
    }

    enum class Ignored(val message: String) {
        ENROLLED("This phone is already enrolled, so the link was ignored. To enroll again, reset the enrollment first."),
        NOT_ARMED("The link was ignored: tap Enroll first, then open the link within 5 minutes."),
        ALREADY_HAVE_ONE("A link was already received. Confirm or cancel that one first."),
    }

    sealed interface Offer {
        data class Accepted(val link: EnrollLink) : Offer
        data class Refused(val why: Ignored) : Offer

        /** The window is open but this is not a usable link. The window stays open. */
        data class Bad(val reason: String) : Offer
    }

    private var state: State = State.Idle

    @Synchronized
    fun state(): State {
        val current = state
        val until = when (current) {
            is State.Armed -> current.untilMillis
            is State.Pending -> current.untilMillis
            State.Idle -> return current
        }
        if (now() >= until || enrolled()) state = State.Idle
        return state
    }

    /** The owner tapped "Enroll". Returns false when the phone is already enrolled. */
    @Synchronized
    fun arm(): Boolean {
        if (enrolled()) return false
        state = State.Armed(now() + WINDOW_MILLIS)
        return true
    }

    @Synchronized
    fun offer(text: String): Offer {
        if (enrolled()) return Offer.Refused(Ignored.ENROLLED)
        return when (state()) {
            State.Idle -> Offer.Refused(Ignored.NOT_ARMED)
            is State.Pending -> Offer.Refused(Ignored.ALREADY_HAVE_ONE)
            is State.Armed -> when (val parsed = parseEnrollLink(text)) {
                is ParsedLink.Bad -> Offer.Bad(parsed.reason)
                is ParsedLink.Ok -> {
                    state = State.Pending(parsed.link, now() + WINDOW_MILLIS)
                    Offer.Accepted(parsed.link)
                }
            }
        }
    }

    /** The owner confirmed. Hands the link over once; a second call gets nothing. */
    @Synchronized
    fun take(): EnrollLink? {
        val link = (state() as? State.Pending)?.link
        if (link != null) state = State.Idle
        return link
    }

    @Synchronized
    fun cancel() {
        state = State.Idle
    }

    companion object {
        const val WINDOW_MILLIS = 5 * 60 * 1000L
    }
}
