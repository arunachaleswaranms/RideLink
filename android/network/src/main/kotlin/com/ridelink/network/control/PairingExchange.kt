package com.ridelink.network.control

import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.security.DisplayNamePolicy
import com.ridelink.core.security.PinReplacementRefusedException
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.TrustedPeerStore
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PROTOCOL §4.5 pairing, on the surviving connection only.
 *
 * ```
 * A                                                                  B
 * │─ PAIR_REQUEST { display_name, platform, identity_spki_sha256 } ──►│
 * │  both derive sas6 from the TLS exporter (§4.5.1) and display it   │
 * │  both users confirm the two screens match                         │
 * │─ PAIR_CONFIRM { sas6_accepted: true } ───────────────────────────►│
 * │◄─ PAIR_RESULT { accepted: true, peer_id, identity_spki_sha256 } ───│
 * ```
 *
 * Three properties this type exists to hold, all of which are easy to get subtly wrong:
 *
 * 1. **The SAS never leaves the device.** It is derived independently on each side from the TLS
 *    exporter and compared by two humans looking at two screens. `PAIR_CONFIRM` carries a boolean.
 *    Sending the digits would let a man-in-the-middle forward them and the check would prove
 *    nothing (PROTOCOL §4.5.1, ARCHITECTURE §11 — the SAS has no log path either).
 * 2. **Trust is persisted only when both sides have confirmed.** A local confirmation alone is
 *    "this user says the codes match"; it takes the peer's too before a pin is written.
 * 3. **Nothing is persisted twice.** [completed] latches, so a duplicated or replayed
 *    `PAIR_RESULT` cannot re-enter the success path.
 *
 * State is deliberately small and owned by one connection: a fresh instance per pairing attempt,
 * discarded with the socket.
 */
class PairingExchange(
    private val remotePeerId: PeerId,
    private val peerIdentitySpkiSha256: SpkiHash,
    private val isInitiator: Boolean,
    private val trustedPeers: TrustedPeerStore,
    private val nowEpochSeconds: () -> Long,
) {
    /** What the user must compare against the other screen. Never logged, never sent, never stored. */
    @Volatile
    var sas6: String? = null
        private set

    @Volatile
    var peerDisplayName: String = ""
        private set

    /**
     * PROTOCOL §4.5's order on the wire: the initiator's `PAIR_REQUEST` before its `PAIR_CONFIRM` (STATUS §4
     * problem 175). The prompt is on screen before `PAIR_REQUEST` is written — that write is outside the
     * lifetime's fence (ADR-031 Amendment A1) — and the user's answer is written by another coroutine, so a
     * fast enough confirm could take the socket's write lock first; the acceptor then settled on
     * `PAIR_CONFIRM` and stored no name, and dropped the late `PAIR_REQUEST` as a frame with no exchange.
     * Completed once that write has finished, either way; the acceptor writes no `PAIR_REQUEST`.
     */
    private val pairRequestWritten = CompletableDeferred<Unit>().apply { if (!isInitiator) complete(Unit) }

    private val localConfirmed = AtomicBoolean(false)
    private val remoteConfirmed = AtomicBoolean(false)
    private val completed = AtomicBoolean(false)

    /** What the caller should do next. The transport sends the frames; this decides which. */
    sealed interface Step {
        /** Nothing to send yet — still waiting on a human or on the peer. */
        data object Wait : Step

        data object SendPairConfirm : Step

        data object SendPairResultAccepted : Step

        /** Both sides confirmed and the trusted-peer record is now written. */
        data class Succeeded(
            val peer: TrustedPeer,
        ) : Step

        /** Someone said no, or the exchange is unusable. [code] is a PROTOCOL §4.6 code. */
        data class Failed(
            val code: String,
        ) : Step
    }

    /**
     * Called once the connection has been promoted and the pin decision was `PairingRequired`.
     *
     * A null [derivedSas6] is a **hard failure**, not a degraded mode: without the exporter there
     * is no channel binding, so the six digits would not be bound to this TLS session and the
     * confirmation would be theatre. ADR-007 Amendment A1 forbids substituting something weaker.
     */
    fun begin(derivedSas6: String?): Step {
        if (derivedSas6 == null) return Step.Failed(ERROR_CODE_INTERNAL)
        sas6 = derivedSas6
        return Step.Wait
    }

    fun onPairRequest(
        displayName: String,
        advertisedSpki: SpkiHash,
    ): Step {
        // The certificate is authoritative (PROTOCOL §4.1); this field is advisory and is
        // cross-checked for the same reason HELLO's is.
        if (advertisedSpki != peerIdentitySpkiSha256) return Step.Failed(ERROR_CODE_IDENTITY_MISMATCH)
        // SEC-009: the one place a peer-chosen name enters this phone. Sanitised here, so the prompt,
        // the stored record and any log line all see the same bounded, single-line text. It decides
        // nothing: the certificate is the identity and the six digits are the pairing.
        peerDisplayName = DisplayNamePolicy.sanitize(displayName)
        return Step.Wait
    }

    /** The initiator's `PAIR_REQUEST` write has finished — written, failed, or never begun. Idempotent. */
    fun markPairRequestWritten() {
        pairRequestWritten.complete(Unit)
    }

    /** Returns once [markPairRequestWritten] has run (at once on the acceptor): `PAIR_CONFIRM` waits on this. */
    suspend fun awaitPairRequestWritten() = pairRequestWritten.await()

    /** The user tapped confirm or reject on **this** device. */
    @Suppress("ReturnCount") // one early return per refusal reason; nesting would hide which fired
    fun onLocalDecision(accepted: Boolean): Step {
        if (!accepted) return Step.Failed(ERROR_CODE_PAIRING_REJECTED)
        if (sas6 == null) return Step.Failed(ERROR_CODE_INTERNAL)
        localConfirmed.set(true)
        // Only the initiator sends PAIR_CONFIRM; the acceptor's local decision is combined with
        // the initiator's confirmation when that frame arrives.
        return if (isInitiator) Step.SendPairConfirm else settleIfBothConfirmed()
    }

    fun onPairConfirm(accepted: Boolean): Step {
        if (!accepted) return Step.Failed(ERROR_CODE_PAIRING_REJECTED)
        remoteConfirmed.set(true)
        return settleIfBothConfirmed()
    }

    @Suppress("ReturnCount") // as above
    fun onPairResult(
        accepted: Boolean,
        advertisedSpki: SpkiHash,
    ): Step {
        if (!accepted) return Step.Failed(ERROR_CODE_PAIRING_REJECTED)
        if (advertisedSpki != peerIdentitySpkiSha256) return Step.Failed(ERROR_CODE_IDENTITY_MISMATCH)
        remoteConfirmed.set(true)
        return settleIfBothConfirmed()
    }

    /**
     * Writes the pin, but only once both humans have agreed and only once overall.
     *
     * The acceptor additionally answers `PAIR_RESULT`; the initiator, which reaches this point by
     * *receiving* that frame, has nothing left to send.
     */
    @Suppress("ReturnCount") // "not yet", "already done" and "done now" are three distinct answers
    private fun settleIfBothConfirmed(): Step {
        if (!localConfirmed.get() || !remoteConfirmed.get()) return Step.Wait
        if (!completed.compareAndSet(false, true)) return Step.Wait
        val now = nowEpochSeconds()
        val peer =
            TrustedPeer(
                peerId = remotePeerId,
                identitySpkiSha256 = peerIdentitySpkiSha256,
                displayName = peerDisplayName.ifEmpty { remotePeerId.value },
                pairedAtEpochSeconds = now,
                lastSeenAtEpochSeconds = now,
            )
        return try {
            trustedPeers.remember(peer)
            if (isInitiator) Step.Succeeded(peer) else Step.SendPairResultAccepted
        } catch (
            // The exception carries no information the caller needs: the peer_id is already known
            // here, and the outcome is a fixed PROTOCOL §4.6 code. Rethrowing or wrapping it would
            // put an exception on a state machine's happy path for a case that is a defined,
            // expected refusal.
            @Suppress("SwallowedException") refused: PinReplacementRefusedException,
        ) {
            // ADR-012: a stored pin is never silently replaced. Reaching here means a record
            // already exists for this peer_id under a different key, which is a `pin_mismatch`
            // situation the user has to resolve with an explicit forget — not something pairing
            // may paper over. Reported as a step rather than thrown, so the caller sends the peer
            // an ERROR and closes rather than losing the exchange to an exception.
            completed.set(false)
            Step.Failed(ERROR_CODE_PIN_MISMATCH)
        }
    }

    /** The acceptor's second half of [settleIfBothConfirmed]: the record is already written. */
    fun completedPeer(): TrustedPeer? =
        if (completed.get()) {
            trustedPeers.byPeerId(remotePeerId)
        } else {
            null
        }
}
