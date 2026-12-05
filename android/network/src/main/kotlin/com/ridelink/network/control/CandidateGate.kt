package com.ridelink.network.control

import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SessionId
import com.ridelink.core.security.HandshakeAdmission
import com.ridelink.core.security.PairingAttemptLimiter
import com.ridelink.core.security.PairingPermission
import com.ridelink.core.security.PeerTrust
import com.ridelink.core.security.PinDecision
import com.ridelink.core.security.PreAuthenticationFrameBudget
import com.ridelink.core.security.TrustedPeerStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicInteger

/**
 * ADR-030's per-manager admission state, and everything that happens to a connection that does
 * **not** become the session (SEC-002, SEC-003).
 *
 * Extracted from [ControlSessionManager] for the reason `config/detekt/detekt.yml` gives for every
 * such extraction: the thresholds do not move again, so a new responsibility gets a class of its own.
 * It is one responsibility — *who may be a candidate, and how a refused one is closed* — and it owns
 * no session state: the manager still decides, under its own lock, what a surviving candidate does
 * to the session, and asks this class only questions about admission.
 *
 * It holds:
 * - the `HELLO`-stage bound on inbound candidates ([Ticket]), released the moment `HELLO` ends;
 * - every socket between accept/dial and promotion, so [stragglers] can be closed at shutdown;
 * - the listening lifetime's [expectedPeer] — the first identity to authenticate owns the lifetime;
 * - PROTOCOL §4.5's pairing rate limit;
 * - the explicit pairing-mode window (ADR-030 Amendment A2) and the rule it feeds;
 * - the active unauthenticated connection's unproductive-frame budget;
 * - the refusal counter, which is a count and never a user-visible alert.
 */
internal class CandidateGate(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val localPeerId: PeerId,
    private val seqCounter: SeqCounter,
    private val monotonicNowUs: () -> Long,
    private val onOwnDialRefused: (String) -> Unit,
    private val onDuplicateClosed: () -> Unit,
    /**
     * Read at each decision: whether any trusted peer is stored (ADR-030 Amendment A2), and the pin
     * stored for a `peer_id` **now**, re-read at promotion (SEC-007).
     */
    private val trustedPeers: TrustedPeerStore,
    /** ADR-030 Amendment A2: the user's explicit "Pair a new phone". */
    private val pairingMode: PairingModeGate,
) {
    private val lock = Any()

    /** Guarded by [lock]. */
    private val helloStage = HandshakeAdmission()

    /** Guarded by [lock]. */
    private val pairingLimiter = PairingAttemptLimiter()

    /** Guarded by [lock]. */
    private val candidates = HashSet<ControlSocket>()

    private val refusedCount = AtomicInteger()

    @Volatile
    private var budget = PreAuthenticationFrameBudget()

    /**
     * The identity of the first peer that passed the trust gate in this listening lifetime (ADR-030
     * §2). Once set, this lifetime is that peer's: every later connection — the reconnect after a
     * Wi-Fi drop included — must present the same `peer_id` *and* SPKI and be trusted by its stored
     * pin, so no stranger can be offered pairing, or take the slot, while the real peer reconnects.
     * Null between [startLifetime] and that first authentication, which is the user's own pairing
     * window: a fresh discovery session is how a first meeting happens, and nothing about it changes.
     */
    @Volatile
    var expectedPeer: DuplicateConnectionArbiter.Key? = null
        private set

    /**
     * SEC-007 (ADR-012 Amendment A4): the user forgot the peer that owns this listening lifetime, which
     * is therefore ending — nothing more is promoted in it, the forgotten phone (now an unknown identity)
     * included. Guarded by the manager's state lock, like every [decide]; cleared by [startLifetime].
     */
    private var lifetimeRevoked = false

    /** What [revoke] found for one forgotten peer: its live connection, and whether it owns the lifetime. */
    data class Revocation(
        val socket: ControlSocket?,
        val ownsLifetime: Boolean,
    )

    /**
     * SEC-007: claims what a forgotten [peerId] still holds here, given the connection holding the
     * session slot if it is that peer's ([activeOfPeer]). Called under the manager's state lock, after
     * the trust store forgot the pin.
     */
    fun revoke(
        peerId: PeerId,
        activeOfPeer: ControlSocket?,
        shutDown: Boolean,
    ): Revocation {
        val owns = !shutDown && expectedPeer?.peerId == peerId
        if (activeOfPeer != null || owns) lifetimeRevoked = true
        return Revocation(activeOfPeer, owns)
    }

    /** Candidates refused by ADR-030 admission. */
    val refusals: Int get() = refusedCount.get()

    /**
     * One inbound candidate's slot in the `HELLO`-stage bound. Released exactly once — as soon as its
     * `HELLO` exchange has finished, not when the candidate is finally promoted or closed: the 300 ms
     * duplicate-resolution grace after `HELLO` is bounded by the arbiter itself (at most 8 identities,
     * one connection per direction each), and holding the slot through it made back-to-back
     * reconnects refuse the peer's fresh connection while its previous one was still in grace.
     */
    inner class Ticket(
        val address: String,
    ) {
        private var released = false

        fun release() {
            synchronized(lock) {
                if (released) return
                released = true
                helloStage.release(address)
            }
        }
    }

    /**
     * A new listening lifetime is a new discovery session: the pairing window reopens (ADR-030 §2).
     * The explicit pairing mode does **not** — it is closed on every lifetime boundary, so restarting
     * discovery can never leave it open (ADR-030 Amendment A2).
     */
    fun startLifetime() {
        expectedPeer = null
        lifetimeRevoked = false
        pairingMode.close()
    }

    /**
     * ADR-030 Amendment A2: may [candidate] be offered the six digits? Only an identity with **no**
     * stored pin is ever asked — a trusted peer is not pairing, and a `pin_mismatch` never reached
     * here — and the answer is yes when no trusted peer is stored (a first meeting, unchanged) or the
     * user's explicit pairing mode is open. [pairingIdentity] is the identity whose pairing already
     * holds the slot: its own duplicate connection is resolved as a duplicate, never refused here,
     * however long that pairing outlives the window that admitted it.
     */
    fun permitsPairing(
        candidate: DuplicateConnectionArbiter.Candidate,
        pairingIdentity: DuplicateConnectionArbiter.Key?,
    ): Boolean = permitsPairing(candidate.outcome.pinDecision is PinDecision.PairingRequired, candidate, pairingIdentity)

    private fun permitsPairing(
        pairingRequired: Boolean,
        candidate: DuplicateConnectionArbiter.Candidate,
        pairingIdentity: DuplicateConnectionArbiter.Key?,
    ): Boolean =
        !pairingRequired ||
            (pairingIdentity != null && candidate.key == pairingIdentity) ||
            PairingPermission.permitsPairing(trustedPeerStored = trustedPeers.all().isNotEmpty(), pairingModeOpen = pairingMode.isOpen())

    /**
     * The pin verdict that applies to [candidate] **now**, read under the manager's state lock at promotion.
     *
     * The handshake decided the pin during `HELLO`, perhaps before the user forgot this peer; promotion follows
     * duplicate resolution's grace period. So a `Trusted` verdict is re-asked against the store
     * ([PeerTrust.recheck]): still pinned is `Trusted`; a pin since forgotten makes the candidate an unknown
     * identity (`PairingRequired`), which [decide] admits to the six digits only where ADR-030 Amendment A2 would
     * admit any unknown identity and refuses `untrusted_peer` otherwise; a pin since *replaced* is `Refused`
     * `pin_mismatch`, never re-paired (ADR-012). A handshake verdict other than `Trusted` stands. ADR-012
     * Amendments A1 (STATUS §4 problem 126) and A4 (SEC-007), reconciled by Amendment A10.
     */
    fun currentPinDecision(candidate: DuplicateConnectionArbiter.Candidate): PinDecision =
        if (candidate.outcome.pinDecision == PinDecision.Trusted) {
            PeerTrust.recheck(trustedPeers.byPeerId(candidate.key.peerId)?.identitySpkiSha256, candidate.key.spki)
        } else {
            candidate.outcome.pinDecision
        }

    /**
     * Starts tracking [socket]. An inbound one must also fit the `HELLO`-stage bound; an outbound
     * dial ([ticket] null) is ours and is never admission-limited. False — and nothing tracked — once
     * the manager is [shutDown] or the bound is full.
     */
    fun track(
        socket: ControlSocket,
        ticket: Ticket?,
        shutDown: Boolean,
    ): Boolean =
        synchronized(lock) {
            if (shutDown) return@synchronized false
            if (ticket != null && !helloStage.tryAdmit(ticket.address)) {
                refusedCount.incrementAndGet()
                return@synchronized false
            }
            candidates.add(socket)
            true
        }

    fun untrack(
        socket: ControlSocket,
        ticket: Ticket?,
    ) {
        ticket?.release()
        synchronized(lock) { candidates.remove(socket) }
    }

    /** Every socket still between accept/dial and promotion — what shutdown must close (SEC-003). */
    fun stragglers(): List<ControlSocket> = synchronized(lock) { candidates.toList() }

    /**
     * ADR-030 §2: once this lifetime has authenticated a peer it belongs to that peer — same
     * `peer_id`, same SPKI, still trusted by its stored pin. Before that any identity may proceed.
     */
    fun isExpected(candidate: DuplicateConnectionArbiter.Candidate): Boolean {
        val expected = expectedPeer ?: return true
        return candidate.key == expected && candidate.outcome.pinDecision is PinDecision.Trusted
    }

    /** Called on every authentication; only the first in a lifetime pins it. */
    fun pin(identity: DuplicateConnectionArbiter.Key) {
        if (expectedPeer == null) expectedPeer = identity
    }

    /** PROTOCOL §4.5's rate limit, consulted only when a pairing would actually start (ADR-030 §2). */
    private fun pairingAllowed(address: String): Boolean = synchronized(lock) { pairingLimiter.tryBegin(address, monotonicNowUs()) }

    /** What a surviving candidate may do to the session slot (ADR-030 §3). */
    sealed interface Admission {
        data object Taken : Admission

        /** The slot held an unauthenticated pairing; the trusted newcomer took it. */
        data class Preempted(
            val victim: ControlSocket,
        ) : Admission

        data object Duplicate : Admission

        data object AlreadyActive : Admission

        data object Untrusted : Admission

        data object RateLimited : Admission

        /** The stored pin was replaced since the handshake read it: refused as the handshake would have been. */
        data class PinRefused(
            val code: String,
        ) : Admission

        val takesSlot: Boolean get() = this == Taken || this is Preempted
    }

    /**
     * ADR-030 §3's decision for one surviving [candidate], given what holds the slot now. The caller
     * holds its own state lock across this call **and** the slot write that follows a [Admission.takesSlot]
     * answer, so the two cannot be separated by another candidate's decision.
     *
     * [activeIsPairing] is recorded by the caller rather than inferred from "not yet authenticated":
     * a *trusted* candidate is activated just after the caller's lock is released, and a second
     * candidate deciding inside that gap must see a duplicate, not a pairing to preempt.
     */
    fun decide(
        candidate: DuplicateConnectionArbiter.Candidate,
        pin: PinDecision,
        active: ControlSocket?,
        activeIdentity: DuplicateConnectionArbiter.Key?,
        activeIsPairing: Boolean,
    ): Admission {
        val identity = candidate.key
        val pairingRequired = pin is PinDecision.PairingRequired
        return when {
            // SEC-007: nothing more is promoted in a lifetime whose owner the user forgot.
            lifetimeRevoked -> Admission.Untrusted
            // [pin] is [currentPinDecision], re-proved under the lock revocation takes, so a stale decision
            // cannot take the slot.
            pin is PinDecision.Refused -> Admission.PinRefused(pin.code)
            // The lifetime was pinned while this candidate sat in its grace period — or is pinned to this very
            // identity, which then must still hold its stored pin (ADR-030 §2).
            expectedPeer.let { it != null && (it != identity || pairingRequired) } -> Admission.Untrusted
            active == null ->
                when {
                    // ADR-030 Amendment A2: re-proved here because the pairing mode can close during
                    // this candidate's grace period. Before the rate limit: a refusal is not an attempt.
                    !permitsPairing(pairingRequired, candidate, pairingIdentity = null) -> Admission.Untrusted
                    pairingRequired && !pairingAllowed(candidate.socket.remoteHost) -> Admission.RateLimited
                    else -> Admission.Taken
                }
            // The same identity already holds the slot — authenticated, pairing, or a trusted
            // promotion a moment from activation: a duplicate (PROTOCOL §4.2).
            activeIdentity == identity -> Admission.Duplicate
            // SEC-002: the slot holds a pairing nobody has confirmed. A peer whose stored pin matched
            // takes it — a stranger's six digits must never lock the real peer out — while a second
            // unknown identity waits its turn.
            activeIsPairing && !pairingRequired -> Admission.Preempted(active)
            // An authenticated (or authenticating) session is never displaced.
            else -> Admission.AlreadyActive
        }
    }

    /**
     * Carries out a decision that does **not** give [candidate] the slot: closes it with the reason the
     * peer is told. A no-op for [Admission.takesSlot] answers, whose slot write the caller has made.
     * [onUnsolicitedRefused] reports a [Admission.PinRefused] connection that reached this phone, as
     * ADR-012 Amendment A3 requires — supplied by the caller, as [refuseUnsolicited]'s is.
     */
    fun dispose(
        admission: Admission,
        candidate: DuplicateConnectionArbiter.Candidate,
        onUnsolicitedRefused: (String) -> Unit,
    ) {
        when (admission) {
            Admission.Taken, is Admission.Preempted -> Unit
            Admission.Duplicate -> closeAsDuplicate(candidate)
            Admission.AlreadyActive -> rejectAsAlreadyActive(candidate.socket, counted = true)
            Admission.Untrusted -> refuseQuietly(candidate.socket, ERROR_CODE_UNTRUSTED_PEER)
            Admission.RateLimited -> refuseQuietly(candidate.socket, ERROR_CODE_PAIRING_RATE_LIMITED)
            // Exactly as a handshake refusal: this phone's own dial failing is surfaced; a connection that reached
            // this phone is reported as unsolicited (ADR-012 Amendment A3), `pin_mismatch` its own class.
            is Admission.PinRefused ->
                if (candidate.socket.isInitiator) {
                    refuseQuietly(candidate.socket, admission.code)
                } else {
                    refuseUnsolicited(candidate.socket, admission.code, onUnsolicitedRefused)
                }
        }
    }

    /**
     * Admits one accepted connection to the `HELLO` stage and runs [handle] for it, or closes it when
     * the manager is [shutDown] or the bound is full. Its slot is released by the [Ticket] [handle] is
     * given (as soon as `HELLO` ends) and, at the latest, when [handle] returns; the socket is tracked
     * for shutdown until then.
     */
    fun admitInbound(
        socket: ControlSocket,
        shutDown: Boolean,
        handle: suspend (Ticket) -> Unit,
    ) {
        val ticket = Ticket(socket.remoteHost)
        if (!track(socket, ticket, shutDown)) {
            socket.close()
            return
        }
        scope.launch {
            try {
                handle(ticket)
            } finally {
                untrack(socket, ticket)
            }
        }
    }

    /**
     * A handshake refusal of a connection that **reached** this phone (ADR-012 Amendment A3): the
     * peer is told why and the connection closed and counted, and [onRefused] reports it as
     * unsolicited — which never moves the session and is alerted at most once per class per discovery
     * session. Used in every state, including while a pairing holds the slot (ADR-030 Amendment A1).
     */
    fun refuseUnsolicited(
        socket: ControlSocket,
        code: String,
        onRefused: (String) -> Unit,
    ) {
        refusedCount.incrementAndGet()
        sendErrorAndClose(socket, code, "handshake refused", seqCounter.nextSeq())
        onRefused(code)
    }

    /**
     * A handshake refusal of **this phone's own dial** (PROTOCOL §4.6): tells the peer why before closing, then surfaces it.
     * `pin_mismatch` in particular must reach the user as a security warning rather than vanishing
     * into a reconnect loop (ADR-012), which is why this raises an event instead of only closing the
     * socket. Since ADR-012 Amendment A3 it is used for this phone's own dial only; a connection that
     * reached this phone is refused by [refuseUnsolicited].
     */
    suspend fun refuseHandshake(
        socket: ControlSocket,
        code: String,
        onRefused: (String) -> Unit,
    ) {
        runCatching {
            socket.writeFrame(
                ControlMessages.error(
                    localPeerId = localPeerId,
                    sessionId = SessionId("n/a"),
                    seq = seqCounter.nextSeq(),
                    sentAtMonoUs = monotonicNowUs(),
                    code = code,
                    message = "handshake refused",
                    fatal = true,
                ),
            )
        }
        socket.close()
        onRefused(code)
    }

    /** PROTOCOL §4.5's pre-authentication deadline for the pairing on screen (ADR-030 §3). */
    @Volatile
    private var pairingDeadline: Job? = null

    /**
     * Arms the pairing deadline, replacing any earlier one: [onExpiry] runs after [deadlineMs],
     * non-cancellably, unless [cancelPairingDeadline] runs first. [onExpiry] re-checks that the pairing
     * it was armed for is still the live one, so a stale deadline does nothing. Never cancelled from
     * inside [onExpiry]'s own failure path: that runs on this very coroutine, and cancelling it there
     * would abandon the close half-way.
     */
    fun armPairingDeadline(
        deadlineMs: Long,
        onExpiry: suspend () -> Unit,
    ) {
        pairingDeadline?.cancel()
        pairingDeadline =
            scope.launch {
                delay(deadlineMs)
                withContext(NonCancellable) { onExpiry() }
            }
    }

    fun cancelPairingDeadline() {
        pairingDeadline?.cancel()
    }

    /**
     * Runs [block] for an outbound dial with [socket] tracked for shutdown; false — [socket] closed
     * and [block] not run — when the manager is already [shutDown].
     */
    suspend fun runTracked(
        socket: ControlSocket,
        shutDown: Boolean,
        block: suspend () -> Unit,
    ): Boolean {
        if (!track(socket, ticket = null, shutDown = shutDown)) {
            socket.close()
            return false
        }
        try {
            block()
        } finally {
            untrack(socket, ticket = null)
        }
        return true
    }

    /** A freshly promoted unauthenticated connection starts with a full budget (ADR-030 §4). */
    fun resetBudget() {
        budget = PreAuthenticationFrameBudget()
    }

    /** Records one unproductive frame on the active unauthenticated connection; true when it must close. */
    fun spendBudget(): Boolean = budget.spend()

    /**
     * Refuses an *admission* (ADR-030), as opposed to a handshake: the connection is told why and
     * closed, and counted — but no event is raised for one that reached us, because a host on the
     * Wi-Fi must not be able to put a security alert on the rider's screen, or move the session FSM,
     * as often as it likes. Our **own** dial being refused is the user's attempt failing, and that is
     * surfaced like any other refused handshake.
     */
    fun refuseQuietly(
        socket: ControlSocket,
        code: String,
    ) {
        refusedCount.incrementAndGet()
        sendErrorAndClose(socket, code, "connection refused", seqCounter.nextSeq())
        if (socket.isInitiator) onOwnDialRefused(code)
    }

    /** PROTOCOL §4.2: a connection arriving while the session is already active. */
    fun rejectAsAlreadyActive(
        socket: ControlSocket,
        counted: Boolean = false,
    ) {
        if (counted) refusedCount.incrementAndGet()
        sendErrorAndClose(socket, ERROR_CODE_SESSION_ALREADY_ACTIVE, "a control session is already active", seq = 1)
    }

    /** Ends a pairing a trusted peer displaced (ADR-030 §3), telling its connection why. */
    fun closePreempted(victim: ControlSocket) {
        refusedCount.incrementAndGet()
        sendErrorAndClose(victim, ERROR_CODE_SESSION_ALREADY_ACTIVE, "a trusted peer took the session", seqCounter.nextSeq())
    }

    /**
     * The loser of PROTOCOL §4.2 resolution, or a candidate displaced by a newer one from the same
     * identity: `BYE duplicate_connection`, then closed. ARCHITECTURE §3 rule 6: not a fault, not a
     * state transition, must not touch reconnect_count.
     */
    fun closeAsDuplicate(candidate: DuplicateConnectionArbiter.Candidate) {
        scope.launch(ioDispatcher) {
            runCatching {
                candidate.socket.writeFrame(
                    ControlMessages.bye(
                        localPeerId,
                        candidate.outcome.sessionId,
                        seqCounter.nextSeq(),
                        monotonicNowUs(),
                        BYE_REASON_DUPLICATE_CONNECTION,
                    ),
                )
            }
            candidate.socket.close()
        }
        onDuplicateClosed()
    }

    private fun sendErrorAndClose(
        socket: ControlSocket,
        code: String,
        message: String,
        seq: Long,
    ) {
        scope.launch(ioDispatcher) {
            runCatching {
                socket.writeFrame(
                    ControlMessages.error(
                        localPeerId = localPeerId,
                        sessionId = SessionId("n/a"),
                        seq = seq,
                        sentAtMonoUs = monotonicNowUs(),
                        code = code,
                        message = message,
                        fatal = true,
                    ),
                )
            }
            socket.close()
        }
    }
}
