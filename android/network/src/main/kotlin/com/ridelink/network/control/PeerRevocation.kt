package com.ridelink.network.control

import com.ridelink.core.model.PeerId
import com.ridelink.core.protocol.Envelope
import kotlinx.coroutines.sync.withLock

/**
 * SEC-007's revocation (ADR-012 Amendments A4 and A6): ends what a forgotten peer still holds on this
 * phone. Called **after** the trust store forgot the pin, so [CandidateGate]'s promotion re-check already
 * refuses that peer's connections; this ends the one already past it.
 *
 * - **Its authenticated connection**, if it holds the session: ended here exactly as a peer's `BYE` is —
 *   one [ControlEvent.LinkLost] naming the retired generation, so every subscriber (voice, transfers and
 *   their bulk tokens, synchronised playback) retires that session through the boundary it already has,
 *   and the session FSM goes to `ENDING`. **Then** `BYE user_ended` is offered to the peer, best effort
 *   and bounded by [BYE_FLUSH_DEADLINE_MS], and the socket is closed whether or not
 *   it was read.
 * - **The listening lifetime it owns** while its link is down (`RECONNECTING`): reported as
 *   [Outcome.OWNS_LIFETIME], and the caller ends the session the way a user's End does (the session
 *   coordinator's `endSession()`, whose teardown stops the reconnect ladder).
 *
 * **Revocation never waits on the peer it revokes** (Phase 4A N2, ADR-012 Amendment A6). The `BYE` used
 * to be written *first*, with no deadline, so a forgotten phone that simply stopped reading kept its
 * authenticated session — voice included — for as long as it liked, and a session teardown joined behind
 * it never finished. Now the authority goes before a byte is written, and the courtesy `BYE` can only
 * delay how soon the socket closes, by at most the deadline.
 *
 * Either way nothing more is promoted in that lifetime ([CandidateGate.revoke]). A forgotten peer that
 * owns nothing here — an old record, a phone met in another session — needs nothing more: its next
 * connection meets a store without its pin. Extracted from [ControlSessionManager] for the reason
 * `config/detekt/detekt.yml` gives every such extraction.
 */
class PeerRevocation internal constructor(
    private val manager: ControlSessionManager,
) {
    /** What [revokePeer] found and did. */
    enum class Outcome {
        /** The forgotten peer's authenticated connection was ended here. */
        ENDED_CONNECTION,

        /** It owns this listening lifetime while its link is down; the caller ends the session. */
        OWNS_LIFETIME,

        /** It holds nothing here. */
        NOTHING,
    }

    suspend fun revokePeer(peerId: PeerId): Outcome {
        // Under the lock `promote` decides under, so a candidate either took the slot before this claim
        // (and is ended below) or meets the store without the pin (and is refused).
        val claimed =
            manager.stateLock.withLock {
                val active = manager.activeSocket.takeIf { manager.activeIdentity?.peerId == peerId }
                manager.gate.revoke(peerId, active, manager.isShutDown)
            }
        val socket = claimed.socket
        // Built while this session's id is still the live one: it is the session the peer is told ended.
        val bye = socket?.let { bye() }
        return when {
            // Retired first, with the socket left open only for the courtesy below. `false` means the
            // connection ended on its own between the claim and here (its link dropped): then it is the
            // reconnecting lifetime this peer still owns that has to end, and the next branch says so.
            socket != null && bye != null && manager.endConnection(socket, LinkLossReason.BYE, closeSocket = false) -> {
                socket.writeFinalFrameAndClose(bye, BYE_FLUSH_DEADLINE_MS)
                Outcome.ENDED_CONNECTION
            }
            claimed.ownsLifetime -> Outcome.OWNS_LIFETIME
            else -> Outcome.NOTHING
        }
    }

    private fun bye(): Envelope =
        ControlMessages.bye(
            manager.localPeerId,
            manager.activeSessionId,
            manager.seqCounter.nextSeq(),
            manager.monotonicNowUs(),
            BYE_REASON_USER_ENDED,
        )
}

/**
 * SEC-007: ends what a forgotten peer still holds (ADR-012 Amendment A4). An extension rather than a
 * member because [ControlSessionManager] is at detekt's LargeClass ceiling and its split is STATUS §4
 * problem 18's own refactor; [PeerRevocation] keeps no state of its own (that is
 * [CandidateGate.revoke]'s), so a fresh instance per use is the same object every time.
 */
val ControlSessionManager.revocation: PeerRevocation get() = PeerRevocation(this)
