package com.ridelink.core.security

/**
 * Which security alert the user is shown, and when a repeat is suppressed (ADR-012 Amendment A3;
 * Phase 3B Decision 1).
 *
 * A refusal reaches this gate from one of two origins, and they are treated differently on purpose:
 *
 * - **Solicited** — this phone's own dial was refused, or a pairing this phone was part of failed.
 *   That is the user's own attempt reaching the peer it meant to reach, so it is always a candidate
 *   for the screen, exactly as before.
 * - **Unsolicited** — a connection that *reached* this phone was refused during its handshake. Any
 *   host on the Wi-Fi can cause one, as often as it likes, so at most one alert per [AlertClass] is
 *   raised per discovery session; every further one is counted in [suppressedUnsolicited] and never
 *   shown. (That it never changes session state is the trust gate's job: `SessionGate` maps the
 *   unsolicited event to no transition at all.)
 *
 * Two rules keep suppression from hiding a genuine trusted-peer failure:
 *
 * 1. `pin_mismatch` — a stored peer's `peer_id` presented with a different key, which is either a
 *    reinstall or an impersonation and which only the user can tell apart — is its own class
 *    ([AlertClass.TRUSTED_IDENTITY]). A stranger's malformed or otherwise refused `HELLO`, which needs
 *    no knowledge at all, spends only [AlertClass.OTHER], so it can never use up the one alert a
 *    trusted-identity mismatch is owed. (`identity_mismatch` is deliberately **not** in that class:
 *    it says a `HELLO` contradicted its own certificate, which any host can produce, so letting it
 *    spend the trusted class would let a stranger silence the real warning.)
 * 2. A `pin_mismatch` alert on screen is never replaced by a lesser one — not by a solicited refusal
 *    and not by a failed pairing. Only the user's dismissal, or another `pin_mismatch`, removes it.
 *
 * The suppression latch belongs to the **discovery session**: [newDiscoverySession] resets it, and a
 * dismissal deliberately does not (otherwise every dismissal would re-arm the stranger's alert).
 * Restarting discovery leaves an alert that is still on screen where it is.
 *
 * Pure and not thread-safe; the owning `SessionCoordinator` serialises. `RideLinkCore.SecurityAlertGate`
 * is the mirror, and `protocol/vectors/connection-admission/`'s `security_alerts` rows pin both.
 */
class SecurityAlertGate {
    enum class AlertClass { TRUSTED_IDENTITY, OTHER }

    /** The PROTOCOL §4.6 code on screen, or null. */
    var current: String? = null
        private set

    /** Unsolicited refusals this discovery session that were not shown. A count, never an alert. */
    var suppressedUnsolicited: Int = 0
        private set

    private val raisedThisSession = mutableSetOf<AlertClass>()

    /** This phone's own dial was refused, or a pairing it took part in failed. @return true when shown. */
    fun solicited(code: String): Boolean = show(code)

    /** A connection that reached this phone was refused during its handshake. @return true when shown. */
    fun unsolicited(code: String): Boolean {
        val alertClass = classOf(code)
        if (alertClass in raisedThisSession || !displaces(code)) {
            suppressedUnsolicited += 1
            return false
        }
        raisedThisSession += alertClass
        return show(code)
    }

    fun dismiss() {
        current = null
    }

    /** A new discovery session: one more unsolicited alert per class may be shown. */
    fun newDiscoverySession() {
        raisedThisSession.clear()
        suppressedUnsolicited = 0
    }

    private fun show(code: String): Boolean {
        if (!displaces(code)) return false
        current = code
        return true
    }

    private fun displaces(code: String): Boolean = current != PIN_MISMATCH || code == PIN_MISMATCH

    companion object {
        const val PIN_MISMATCH = "pin_mismatch"

        fun classOf(code: String): AlertClass = if (code == PIN_MISMATCH) AlertClass.TRUSTED_IDENTITY else AlertClass.OTHER
    }
}
