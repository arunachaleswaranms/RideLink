package com.ridelink.network.control

import com.ridelink.core.model.ConnTiebreak
import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.protocol.Dedup
import com.ridelink.core.security.ConnectionAdmission

/**
 * Wires ADR-015 / PROTOCOL §4.2 into real candidate sockets. A candidate socket that has
 * completed [ControlHandshake] (both `conn_tiebreak` values now known) is held here — never
 * handed to a session owner — until resolution completes, per ARCHITECTURE §4.2: "candidate
 * connections ... are held by the transport layer, not by the coordinator, so a losing socket can
 * never touch session state."
 *
 * **Candidates are held per remote identity** — the `peer_id` the peer claimed *and* the
 * `identity_spki_sha256` its certificate proved (SEC-003, ADR-015 Amendment A3). This used to be one
 * outbound and one inbound slot for the whole listener, so a connection from one host was resolved
 * against a connection from a *different* host as if the two were duplicates — the real peer could
 * be closed as the "loser" to a stranger — and a second candidate in the same direction silently
 * overwrote the first, whose socket was then neither promoted nor closed. Now:
 *
 * - only two connections with the same [Key] are ever compared;
 * - a newer candidate in the same direction for the same [Key] **displaces** the older one, which
 *   is returned to the caller to close (the newer is the one most likely still alive — a peer that
 *   dials twice has given up on the first);
 * - a byte-identical tie returns **both** sockets to be closed, not just the caller's;
 * - at most [maxHeldPeers] identities are held at once ([Result.Refused] beyond that).
 *
 * Every candidate that enters [register] therefore leaves by exactly one of: a [Result] the caller
 * acts on, [finalizeIfStillLone], or [drainAll] — none is ever left holding a socket.
 *
 * `conn_tiebreak` is stable for the whole discovery session (ADR-015), so as soon as it is known
 * on *either* direction it resolves the outcome for *both* possible connections to this peer.
 *
 * Because a rival connection can complete its handshake a moment after this one does, a candidate
 * that arrives alone is held for [GRACE_PERIOD_MS] before being declared the sole survivor —
 * short enough not to be felt as latency, long enough to catch the "both peers retry within
 * milliseconds of each other" race PROTOCOL §4.2 describes as the normal case, not the exotic one.
 */
class DuplicateConnectionArbiter(
    private val localPeerId: PeerId,
    initialConnTiebreak: ConnTiebreak,
    private val maxHeldPeers: Int = ConnectionAdmission.MAX_PENDING_HANDSHAKES,
) {
    data class Candidate(
        val socket: ControlSocket,
        val outcome: HandshakeOutcome.Success,
    ) {
        val key: Key get() = Key(outcome.remotePeerId, outcome.peerIdentitySpkiSha256)
    }

    /** One remote identity: the claimed `peer_id` *and* the SPKI its certificate proved (ADR-012). */
    data class Key(
        val peerId: PeerId,
        val spki: SpkiHash,
    )

    sealed class Result {
        /**
         * No rival yet. Caller should close [displaced] (if any), wait [GRACE_PERIOD_MS], then call
         * [finalizeIfStillLone].
         */
        data class AwaitingRival(
            val candidate: Candidate,
            val displaced: Candidate? = null,
        ) : Result()

        /** [loser] is `null` when there was never a rival to close. */
        data class Survivor(
            val winner: Candidate,
            val loser: Candidate?,
        ) : Result()

        /** conn_tiebreak values were byte-identical (2^-128): close **both** of [toClose], retry with [newConnTiebreak]. */
        data class TieRetry(
            val newConnTiebreak: ConnTiebreak,
            val toClose: List<Candidate>,
        ) : Result()

        /** Already holding [maxHeldPeers] identities; the caller closes [candidate]. */
        data class Refused(
            val candidate: Candidate,
        ) : Result()
    }

    private class Slot {
        var outbound: Candidate? = null
        var inbound: Candidate? = null
    }

    @Volatile
    private var myConnTiebreak: ConnTiebreak = initialConnTiebreak
    private val slots = LinkedHashMap<Key, Slot>()

    val connTiebreak: ConnTiebreak get() = myConnTiebreak

    /** For tests: how many candidates are held right now. */
    internal val heldCount: Int
        @Synchronized get() = slots.values.sumOf { listOfNotNull(it.outbound, it.inbound).size }

    @Synchronized
    @Suppress("ReturnCount") // one return per resolution outcome
    fun register(candidate: Candidate): Result {
        val key = candidate.key
        val slot =
            slots[key] ?: run {
                if (slots.size >= maxHeldPeers) return Result.Refused(candidate)
                Slot().also { slots[key] = it }
            }
        val displaced: Candidate?
        if (candidate.socket.isInitiator) {
            displaced = slot.outbound
            slot.outbound = candidate
        } else {
            displaced = slot.inbound
            slot.inbound = candidate
        }
        val o = slot.outbound
        val i = slot.inbound
        if (o == null || i == null) return Result.AwaitingRival(candidate, displaced)
        // A slot never holds both directions at once — a pair resolves the moment it forms — so a
        // candidate that completes a pair cannot have displaced anything (pinned by
        // `DuplicateConnectionArbiterTest`).

        slots.remove(key)
        val verdict =
            Dedup.resolve(
                Dedup.PeerTiebreak(localPeerId, myConnTiebreak),
                Dedup.PeerTiebreak(o.outcome.remotePeerId, o.outcome.remoteConnTiebreak),
            )
        return when (verdict) {
            is Dedup.Verdict.Survivor ->
                if (verdict.survivorPeer == Dedup.Side.A) {
                    Result.Survivor(winner = o, loser = i)
                } else {
                    Result.Survivor(winner = i, loser = o)
                }
            Dedup.Verdict.Tie -> {
                val fresh = ConnTiebreakGenerator.generate()
                myConnTiebreak = fresh
                Result.TieRetry(fresh, listOf(o, i))
            }
        }
    }

    /**
     * @return [candidate] if it is still the only registered one for its identity (no rival
     *   arrived), else `null` — because a rival resolved it, a newer candidate displaced it, or
     *   [drainAll] took it. In each of those cases whoever did so owns closing it.
     */
    @Synchronized
    @Suppress("ReturnCount") // "no slot", "not lone" and "lone" are three distinct answers
    fun finalizeIfStillLone(candidate: Candidate): Candidate? {
        val slot = slots[candidate.key] ?: return null
        val lone =
            (slot.outbound === candidate && slot.inbound == null) ||
                (slot.inbound === candidate && slot.outbound == null)
        if (!lone) return null
        slots.remove(candidate.key)
        return candidate
    }

    /**
     * Drains and returns every currently-held candidate, clearing arbiter state. Used on teardown
     * (this session's brief §9/§10): a candidate awaiting its rival or its grace period is a real
     * open socket the transport layer is holding, and it must be closed like any other live
     * socket rather than left to resolve on its own after the owner is gone.
     */
    @Synchronized
    fun drainAll(): List<Candidate> {
        val held = slots.values.flatMap { listOfNotNull(it.outbound, it.inbound) }
        slots.clear()
        return held
    }

    companion object {
        const val GRACE_PERIOD_MS = 300L
    }
}
