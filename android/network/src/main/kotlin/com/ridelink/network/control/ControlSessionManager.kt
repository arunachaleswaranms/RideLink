package com.ridelink.network.control

import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SessionId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.protocol.Envelope
import com.ridelink.core.security.ConnectionAdmission
import com.ridelink.core.security.PinDecision
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.TrustedPeerStore
import com.ridelink.core.sync.ClockSync
import com.ridelink.network.manifest.ManifestRelay
import com.ridelink.network.playback.PlaybackRelay
import com.ridelink.network.resync.ResyncRelay
import com.ridelink.network.transfer.TransferRelay
import com.ridelink.network.voice.AuthenticatedFrameWriter
import com.ridelink.network.voice.VoiceSignalRelay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.io.IOException

enum class ControlState { IDLE, CONNECTING, CONNECTED, RECONNECTING, DISCONNECTED, ENDED }

/** FR-023 diagnostics surface. Never claims security it doesn't have. */
data class ControlDiagnostics(
    val transportLabel: String = "NOT CONNECTED",
    val controlState: ControlState = ControlState.IDLE,
    val remotePeerId: String? = null,
    val isLocalLeader: Boolean? = null,
    val rttMs: Double? = null,
    val clockOffsetUs: Long? = null,
    val clockJitterUs: Long? = null,
    val reconnectCount: Int = 0,
    /** First 6 hex of the peer's `identity_spki_sha256`, per the ARCHITECTURE §11 redaction rule. */
    val peerIdentityPrefix: String? = null,
    /** Negotiated TLS cipher suite, so the UI can show what actually protects the link. */
    val cipherSuite: String? = null,
)

sealed class ControlEvent {
    /**
     * **The surviving secure control connection has passed the RideLink trust gate and may be
     * treated as authenticated by the session FSM.**
     *
     * It does *not* mean "TLS and HELLO succeeded". A TLS socket to an unknown peer is a
     * transport, not an authenticated RideLink session: for such a peer this event is emitted only
     * once both users have confirmed the six digits and the pin has been written (PROTOCOL §4.5),
     * and for a peer whose stored pin matched, only after [PeerTrusted]. It is emitted from
     * exactly one place — [ControlSessionManager.activateAuthenticatedSession] — and never from
     * the handshake or from candidate promotion.
     */
    data class Connected(
        val remotePeerId: PeerId,
        val sessionId: SessionId,
        val isLocalLeader: Boolean,
        /**
         * **The authentication generation this activation allocated** — the same number
         * [ControlSessionManager.activateAuthenticatedSession] binds to the connection, emitted from
         * the one statement that mints it (STATUS §4 problem 61, ADR-020 Amendment A8).
         *
         * The counterpart of [LinkLost.retiredAuthGeneration], and it exists for the same reason:
         * this event is consumed asynchronously, so a handler that wants to say "the lifetime that
         * has just authenticated" must be *told* which one rather than re-reading whatever is live
         * by the time it runs. `SessionCoordinator.attachVoice` carries it into PROTOCOL §7.8's
         * reconnect rebuild, where it becomes the owning lifetime of the rebuilt negotiation.
         */
        val authGeneration: Long,
    ) : ControlEvent()

    /**
     * The peer's presented SPKI matched the stored pin, so the trust gate passed with no user
     * action at all (PROTOCOL §4.1 "silent connect"). Raised only on the **surviving** connection
     * and always immediately before [Connected] — it is what carries the session into `CONNECTING`
     * (from `PAIRING`, or `DISCOVERING` — ADR-019 Amendment A2) for a known peer, now that
     * [Connected] no longer doubles as implicit pairing success.
     */
    data class PeerTrusted(
        val remotePeerId: PeerId,
    ) : ControlEvent()

    /**
     * The surviving control connection ended.
     *
     * [retiredAuthGeneration] is **the authentication generation that ended with it** — the one
     * [ControlSessionManager.activateAuthenticatedSession] bound to that connection — or null when
     * the connection never reached the trust gate, and so never authorised anything that could still
     * be in flight (STATUS §4 problem 60, ADR-020 Amendment A7).
     *
     * It exists because this event is delivered **asynchronously**: `SessionCoordinator` consumes it
     * from a flow, and by the time it does, `promote` may already have authenticated a *successor*
     * whose own frames are queued downstream. A consumer that treats "a link was lost" as "discard
     * whatever voice work is queued" therefore deletes the successor's. Naming the generation is what
     * turns that into a question with an answer.
     */
    data class LinkLost(
        val reason: LinkLossReason,
        val retiredAuthGeneration: Long? = null,
    ) : ControlEvent()

    object DuplicateConnectionClosed : ControlEvent()

    object ReconnectBudgetExhausted : ControlEvent()

    /**
     * The peer is unknown and PROTOCOL §4.5 pairing is required. Raised only on the **surviving**
     * connection (§4.2), so exactly one six-digit code is ever shown.
     */
    data class PairingRequired(
        val remotePeerId: PeerId,
    ) : ControlEvent()

    /**
     * **This phone's own dial** was refused during its handshake — by the peer, or by this phone's
     * own pin check or admission rules. [code] is a PROTOCOL §4.6 code; `pin_mismatch` is the serious
     * one. The user's own attempt failed, so it ends `PAIRING` (SessionGate) and is always a security
     * alert candidate (ADR-012).
     */
    data class HandshakeRefused(
        val code: String,
    ) : ControlEvent()

    /**
     * A connection that **reached** this phone was refused during its handshake (ADR-012 Amendment
     * A3). Any host on the Wi-Fi can cause one, so it never changes session state — SessionGate maps
     * it to no transition in every status — and the coordinator shows at most one alert per class
     * per discovery session ([com.ridelink.core.security.SecurityAlertGate]). A `pin_mismatch` here
     * is still a trusted-identity warning, and has a class of its own so that a stranger's refusals
     * can never use up its alert.
     */
    data class UnsolicitedHandshakeRefused(
        val code: String,
    ) : ControlEvent()

    /** Both users confirmed the six digits and the trusted-peer record is written (PROTOCOL §4.5). */
    data class PairingSucceeded(
        val peer: TrustedPeer,
    ) : ControlEvent()

    /** Pairing ended without a pin being written. [code] is a PROTOCOL §4.6 code. */
    data class PairingFailed(
        val code: String,
    ) : ControlEvent()
}

/**
 * What the pairing screen shows. [sas6] is the six digits the user compares with the other phone
 * — displayed and then discarded. It is never logged, never persisted and never sent
 * (PROTOCOL §4.5.1, ARCHITECTURE §11), so this object must not outlive the prompt.
 */
data class PairingPrompt(
    val sas6: String,
    val remotePeerId: PeerId,
    val peerDisplayName: String,
)

/**
 * Top-level control-plane orchestrator: binds the listener, accepts inbound and dials outbound
 * candidates, resolves duplicates ([DuplicateConnectionArbiter]), applies the SPKI pin decision,
 * runs the surviving connection's read loop, keepalive and clock-sync bursts ([ClockSync]), and
 * reconnect ([ReconnectController]). One instance per ride session attempt.
 *
 * It knows nothing about TLS. The [channel] it is given decides how bytes are protected, and the
 * only channel a shipped build can construct is
 * [com.ridelink.network.security.TlsControlChannel].
 *
 * **Temporary `LargeClass` exception** (STATUS §4 problem 18): this is the one class over detekt's
 * 700-line limit, which stays global. The suppression is class-scoped and is removed by the planned
 * `PairingController` extraction; it is never to be widened to another class.
 */
@Suppress("LargeClass") // temporary, STATUS §4 problem 18: removed by the PairingController extraction
class ControlSessionManager(
    private val scope: CoroutineScope,
    internal val monotonicNowUs: () -> Long,
    internal val localPeerId: PeerId,
    private val channel: ControlChannel,
    private val trustedPeers: TrustedPeerStore,
    /**
     * Wall clock, for the `paired_at`/`last_seen_at` fields of a trusted-peer record only. Those
     * are human-facing timestamps in a stored record, never used for scheduling, so CLAUDE.md's
     * monotonic-clocks rule does not apply — and a monotonic value would be meaningless across
     * reboots, which is exactly what a persisted record has to survive.
     */
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / MILLIS_PER_SECOND },
    /** How long a candidate may take to complete `HELLO`/`HELLO_ACK`; see [handleCandidate]. */
    private val helloExchangeTimeoutMs: Long = HELLO_EXCHANGE_TIMEOUT_MS,
    /** The reconnect ladder's two test seams; production passes nothing. */
    private val reconnectSeams: ReconnectSeams = ReconnectSeams(),
    /** PROTOCOL §4.5's pairing deadline (ADR-030 §3) and the explicit pairing-mode window (A2). */
    private val pairingTimings: PairingTimings = PairingTimings(),
) {
    internal val seqCounter = SeqCounter()
    private val arbiter = DuplicateConnectionArbiter(localPeerId, ConnTiebreakGenerator.generate())
    private val reconnectController =
        ReconnectController(scope, reconnectSeams.random, reconnectSeams.delayMs)

    /**
     * Where the fire-and-forget socket writes below run (a courtesy `BYE`/`ERROR` before closing).
     * Framed reads and writes on a live socket already confine their own blocking I/O
     * ([ControlSocket]), so this is only for the paths that are not awaited.
     */
    private val ioDispatcher = Dispatchers.IO

    private var listener: ControlListener? = null
    private var acceptJob: Job? = null

    @Volatile
    internal var activeSocket: ControlSocket? = null

    @Volatile
    internal var activeSessionId: SessionId = SessionId("n/a")
    private var readLoopJob: Job? = null

    /**
     * End Session's courtesy `BYE` and close, started by [beginShutdown] and joined by [shutdown] (ADR-031
     * §1): the socket it closes, and the bounded job closing it. Null outside a shutdown.
     */
    @Volatile
    private var closingSocket: ControlSocket? = null

    @Volatile
    private var closingJob: Job? = null

    /**
     * The session's one clock/RTT owner (ARCHITECTURE §7.1, ADR-024 §2). Replaces the plain
     * `clockState` field this class used to carry: the estimator state, the bounded RTT window the
     * Phase 5 scheduling lead is computed from, and the published [SessionClockEstimate] all belong
     * to one object, and there is deliberately no second RTT tracker anywhere in the codebase.
     */
    val clock: SessionClockTracker = SessionClockTracker()

    @Volatile
    private var endedDeliberately = false

    /**
     * The current listening lifetime: replaced by [startListening], retired by [beginShutdown] (STATUS §4
     * problem 167, ADR-031 Amendment A1). A candidate, a dial and a reconnect ladder each **capture** the
     * lifetime current when they begin and carry it to their promotion, so a promotion that resumes after a
     * successor lifetime has begun still names the one it belongs to — the boolean this replaced was reset
     * by [startListening], which is exactly when a stale promotion would have read it as live. Every
     * session-owned registration runs inside [ListeningLifetime.ifLive]; see that type for the rule.
     */
    @Volatile
    private var lifetime = ListeningLifetime()

    /**
     * Distinct from [endedDeliberately] (which also becomes true after an ordinary BYE, where this manager
     * stays alive and should accept a future reconnect): true from [beginShutdown] until the next
     * [startListening]. A read of the **current** lifetime, for checks about *now*; a promotion proves the
     * lifetime it captured instead.
     */
    internal val isShutDown: Boolean get() = lifetime.isRetired

    /**
     * The *Forget peer* action's one write path (ADR-012 Amendment A1, STATUS §4 problem 126):
     * [TrustRevocationGate.forget] removes one pin, serialised with the trusted half of [promote].
     * A property rather than a method here for the reason `config/detekt/detekt.yml` gives this
     * class: extract rather than raise a threshold.
     */
    val trustGate: TrustRevocationGate = TrustRevocationGate(trustedPeers)
    internal val stateLock = Mutex()

    /** STATUS §4 problem 167's test seam: see [LifecycleProbe]. Null in production. */
    @Volatile
    internal var lifecycleProbe: ((LifecycleProbe) -> Unit)? = null

    private val _diagnostics = MutableStateFlow(ControlDiagnostics())
    val diagnostics: StateFlow<ControlDiagnostics> = _diagnostics.asStateFlow()

    /** PROTOCOL §1's keepalive and §7.1's clock bursts, with ADR-031 §3's `PONG` correlation. */
    internal val keepalive =
        ControlKeepalive(
            scope = scope,
            monotonicNowUs = monotonicNowUs,
            clock = clock,
            writePing = { socket, t1 ->
                socket.writeFrame(ControlMessages.ping(localPeerId, activeSessionId, seqCounter.nextSeq(), t1, t1))
            },
            onSilent = { socket -> endConnection(socket, LinkLossReason.NETWORK) },
            onRttMs = { rttMs -> _diagnostics.update { it.copy(rttMs = rttMs) } },
            onWindow = { result ->
                _diagnostics.update {
                    it.copy(
                        clockOffsetUs = result.offsetUs ?: it.clockOffsetUs,
                        clockJitterUs = result.jitterUs ?: it.clockJitterUs,
                        rttMs = result.rttUs?.let { rtt -> rtt / MICROS_PER_MS } ?: it.rttMs,
                    )
                }
            },
        )

    private val _events = MutableSharedFlow<ControlEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<ControlEvent> = _events.asSharedFlow()

    /**
     * Non-null exactly while a first-meeting pairing is awaiting the two users. Cleared as soon as
     * the exchange settles either way, so the six digits do not linger in memory or on screen
     * after they stop meaning anything.
     */
    private val _pairingPrompt = MutableStateFlow<PairingPrompt?>(null)
    val pairingPrompt: StateFlow<PairingPrompt?> = _pairingPrompt.asStateFlow()

    private val pairingMode = PairingModeGate(scope, monotonicNowUs, pairingTimings.pairingModeWindowMs)

    /**
     * Whether the user's explicit "Pair a new phone" is open (ADR-030 Amendment A2). While a trusted
     * peer is stored, this is the only way an unknown identity is ever offered the six digits. Closed
     * by a successful or failed pairing, by any authentication, by [setPairingMode] false, by its own
     * window, and by every listening-lifetime boundary — so restarting discovery never opens it.
     */
    val pairingModeOpen: StateFlow<Boolean> = pairingMode.open

    @Volatile
    private var pairing: PairingExchange? = null

    /**
     * The surviving connection's facts, held between promotion and the moment the trust gate lets
     * it become an authenticated session. Non-null exactly while a promoted connection is still
     * *unauthenticated* — which, for an unknown peer, is the whole of PROTOCOL §4.5 pairing.
     *
     * It exists so that pairing completing can activate **the socket that is already open**
     * ([activateAuthenticatedSession]) rather than dialling again: PROTOCOL §4.5 runs over the
     * same control connection, and a second TLS handshake would produce a second exporter and
     * therefore a code that was never the one the two users compared.
     */
    @Volatile
    private var pendingActivation: PendingActivation? = null

    /**
     * The connection the trust gate has passed on, and the generation that owns it — created once
     * in [activateAuthenticatedSession] and never mutated (ADR-024 Amendment A7).
     *
     * Non-null exactly while [activeSocket] is an authenticated RideLink session, so this field
     * **is** the `authenticated` boolean it replaces: two fields would be two answers to one
     * question, and the boolean's answer carried no connection, which is precisely what A7 found
     * missing. Read by [handleFrame] so that a peer which has completed TLS but not RideLink
     * authentication cannot invoke anything reserved for an authenticated session. Transport alive
     * != session authenticated.
     */
    private val authenticatedSlot = AuthenticatedSlot()

    /** ADR-031 §1: held in [AuthenticatedSlot], so End Session's latch and an activation cannot interleave. */
    private val authenticatedConnection: AuthenticatedConnection? get() = authenticatedSlot.current

    /**
     * The record above, for this module's own unit tests — the same standing [writeRawFrame] has,
     * and for the same reason: ADR-024 Amendment A7's regression has to ask **production** what a
     * given socket's generation is after a session boundary, and [ReadFrameBinding.of] is the
     * function that answers it.
     */
    internal val authenticatedRecord: AuthenticatedConnection? get() = authenticatedConnection

    /** Whether the trust gate has passed on [activeSocket]. Derived, so it cannot disagree. */
    private val authenticated: Boolean get() = authenticatedConnection != null

    /**
     * The generation that owns the connection which is an authenticated session **right now**, or
     * null when none is (ADR-025).
     *
     * This is the *liveness* half of the provenance model, and it is deliberately a different
     * question from [ReadFrameBinding.generation]: that one says which session authorised a given
     * frame's read and never changes; this one says which session is current and changes at every
     * boundary. Comparing the two is what lets a consumer refuse a retired session's work — reading
     * *this* one to **label** a frame is ADR-024 Amendment A7's defect, and the reason the two have
     * deliberately different names.
     *
     * Derived from the one [authenticatedConnection] record rather than kept beside it, for A7's
     * reason: two fields would be two answers to one question.
     *
     * It differs from [currentAuthGeneration] in exactly one way, and that difference is the point:
     * this goes **null** when the link drops, whereas [currentAuthGeneration] keeps reporting the
     * last number it assigned. A frame authorised by a session that has ended has no live owner, and
     * saying so is what stops it being applied to whatever comes next.
     */
    val liveAuthenticatedGeneration: Long? get() = authenticatedConnection?.generation

    /**
     * How many inbound frames were refused because the connection they were **read from** was no
     * longer the surviving connection (ADR-025 §4).
     *
     * Counted rather than merely dropped, for the reason [ControlRelays.countPreAuthenticationDrop]
     * gives: "it never happened" and "it happened and was refused" are different facts. This one
     * covers only the pre-authentication family (PROTOCOL §1/§4.5/§4.6), because that family is
     * exactly the set of types that bypasses the generation gate and so needs its own binding to the
     * connection.
     */
    @Volatile
    var retiredConnectionFrames: Int = 0
        private set

    /** `PONG`s whose write failed (STATUS §4 problem 171). A count, never a verdict: the read loop decides. */
    @Volatile
    var pongWriteFailures: Int = 0
        private set

    @Volatile
    private var authenticationGeneration: Long = 0

    private data class PendingActivation(
        val socket: ControlSocket,
        val remotePeerId: PeerId,
        val sessionId: SessionId,
        val isLocalLeader: Boolean,
        val identity: DuplicateConnectionArbiter.Key,
        /** The listening lifetime the promotion belonged to: an activation proves it, never the current one. */
        val lifetime: ListeningLifetime,
    )

    /**
     * ADR-030's admission state and the disposal of every connection that does not become the
     * session (SEC-002, SEC-003) — extracted, see [CandidateGate].
     */
    internal val gate =
        CandidateGate(
            scope = scope,
            ioDispatcher = Dispatchers.IO,
            localPeerId = localPeerId,
            seqCounter = seqCounter,
            monotonicNowUs = monotonicNowUs,
            onOwnDialRefused = { code -> _events.tryEmit(ControlEvent.HandshakeRefused(code)) },
            // ARCHITECTURE §3 rule 6: not a fault, not a state transition, must not touch reconnect_count.
            onDuplicateClosed = { _events.tryEmit(ControlEvent.DuplicateConnectionClosed) },
            trustedPeers = trustedPeers,
            pairingMode = pairingMode,
        )

    // SEC-007's [revocation] (ADR-012 Amendment A4) is `PeerRevocation.kt`'s extension property: it reads
    // the session state below under [stateLock], which is why those few members are `internal` (read-only
    // by convention outside this class) — this class is at detekt's LargeClass ceiling (STATUS problem 18).

    /** The identity [activeSocket] presented. Written with [activeSocket], under [stateLock]. */
    @Volatile
    internal var activeIdentity: DuplicateConnectionArbiter.Key? = null

    /**
     * Whether [activeSocket] was promoted for PROTOCOL §4.5 pairing — the only slot a trusted peer may
     * preempt (ADR-030 §3). Written with [activeSocket], under [stateLock]. Deliberately not inferred
     * from "not yet authenticated": a *trusted* candidate is activated just after the lock is
     * released, and a second candidate deciding inside that gap must see a duplicate, not a pairing.
     */
    @Volatile
    private var activeIsPairing = false

    /** Candidates refused by ADR-030 admission — a count, never a user-visible alert. */
    val refusedCandidates: Int get() = gate.refusals

    /**
     * Captured from whichever call started this session's activity. Pairing needs the local
     * display name and `identity_spki_sha256` after the handshake has already finished, so they
     * cannot stay parameters of the handshake alone.
     */
    @Volatile
    private var localIdentity: LocalHandshakeIdentity? = null

    val reconnectCount: Int get() = reconnectController.reconnectCount

    /**
     * Every message family that hangs off the authenticated control connection (PROTOCOL §4.4, §5,
     * §7, §8.1, §8.2, §9), constructed once with a single live-evaluated authenticated-writer
     * supplier.
     *
     * Extracted to [ControlRelays] because Phase 5's relay took this class over detekt's
     * `LargeClass` ceiling and `config/detekt/detekt.yml` says in its own words that the headroom
     * bought last time "is the last of it" — so the answer is the extraction that file prescribes,
     * not a sixth raise. Five near-identical eleven-line construction blocks became one.
     *
     * The writer below yields non-null **only while the trust gate has passed**, so there is no send
     * path for any of these families on an unauthenticated connection. The inbound gate is separate
     * and stronger: [handleFrame]'s pre-authentication allowlist drops every one of their types
     * before dispatch can reach a relay at all.
     */
    private val relays: ControlRelays =
        ControlRelays(
            localPeerId = localPeerId,
            monotonicNowUs = monotonicNowUs,
            nextSeq = { seqCounter.nextSeq() },
            activeSessionId = { activeSessionId },
            // ADR-031 §2: every relay write goes through the record that authorised it, so retiring the
            // record ends every such write still waiting on the peer.
            authenticatedWriter = {
                val socket = activeSocket
                val record = authenticatedConnection
                if (socket == null || record == null || record.socket !== socket) {
                    null
                } else {
                    AuthenticatedFrameWriter { envelope -> record.write(envelope) }
                }
            },
            // ADR-020 Amendment A9's outbound half. Resolved from the **one immutable
            // [AuthenticatedConnection] record**, never from `activeSocket` plus a separate
            // generation read: the record pairs a socket with the generation its own activation
            // assigned and is replaced whole, so there is no interleaving in which a successor's
            // socket can be handed out under a predecessor's number. That is exactly the reasoning
            // [ReadFrameBinding.of] uses inbound; this is the same record answering the same
            // question in the other direction.
            authenticatedWriterFor = { expected ->
                val record = authenticatedConnection
                if (record == null || record.generation != expected) {
                    null
                } else {
                    AuthenticatedFrameWriter { envelope -> record.write(envelope) }
                }
            },
            currentAuthGeneration = { authenticationGeneration },
            liveGeneration = { liveAuthenticatedGeneration },
        )

    val voice: VoiceSignalRelay get() = relays.voice

    val audioState: AudioStateRelay get() = relays.audioState

    val manifest: ManifestRelay get() = relays.manifest

    val transfer: TransferRelay get() = relays.transfer

    val playback: PlaybackRelay get() = relays.playback

    val resync: ResyncRelay get() = relays.resync

    /**
     * Binds the OS-selected dynamic port and starts accepting inbound candidates. This instance
     * is reused across sessions (`SessionCoordinator` constructs it once), so a fresh
     * [startListening] after a prior [shutdown] begins a **new** [ListeningLifetime] — otherwise [promote]
     * would keep refusing every connection this new session ever completes — and never revives the old
     * one, which a promotion begun in it may still be holding (STATUS §4 problem 167).
     */
    suspend fun startListening(local: LocalHandshakeIdentity): Int {
        val lifetime = ListeningLifetime()
        this.lifetime = lifetime
        authenticatedSlot.reopen()
        closingSocket = null
        closingJob = null
        // A new listening lifetime is a new discovery session: the user's own pairing window
        // reopens, and nothing pinned by the previous session's peer carries over (ADR-030 §2). The
        // explicit pairing mode is closed, not opened: only the user's own action opens it (A2).
        gate.startLifetime()
        // A **whole** fresh diagnostics row, not a copy of the previous session's: `shutdown()` leaves
        // `controlState = ENDED` behind, and copying it forward made a brand-new session report the
        // *previous* one's ending on the transport banner until a connection happened to promote it.
        // Invisible until `docs/STATUS.md` §4 problem 53 made a second session reachable at all.
        _diagnostics.value = ControlDiagnostics(transportLabel = channel.transportLabel)
        val bound = channel.bind()
        listener = bound
        acceptJob =
            scope.launch {
                while (true) {
                    // A connection whose TLS handshake failed never reaches here: the listener
                    // closes it and keeps serving the next peer (STATUS §4 problem 110, ADR-030 §1).
                    // Only the listener itself going ends this loop.
                    val socket = runCatching { bound.accept() }.getOrNull() ?: return@launch
                    // ADR-030 §1 again, one stage later: the listener bounds TLS handshakes, and this
                    // bounds the `HELLO` exchanges behind them, so a host that completes TLS quickly
                    // cannot stack unbounded 6 s `HELLO` waits instead.
                    gate.admitInbound(socket, lifetime.isRetired) { ticket -> handleCandidate(socket, local, lifetime, ticket) }
                }
            }
        return bound.localPort
    }

    /**
     * Dials a discovered peer. Runs concurrently with [startListening]'s accept loop. May emit
     * [ControlEvent.LinkLost] on failure — used for the *top-level* (first) connection attempt
     * only. [ReconnectController] must never call this directly: it already owns its own retry
     * decision, and a failed attempt re-emitting `LinkLost` would let `SessionCoordinator` start
     * a second, nested reconnect loop on top of the one already running (this session's brief
     * §3). It calls [attemptConnection] instead.
     */
    fun connectTo(
        host: String,
        port: Int,
        local: LocalHandshakeIdentity,
    ) {
        val lifetime = this.lifetime
        scope.launch {
            if (!attemptConnection(host, port, local, lifetime)) {
                // A dial that never connected authenticated nothing, so there is no generation to
                // retire — `retiredAuthGeneration` is null by construction, not by omission.
                _events.tryEmit(ControlEvent.LinkLost(LinkLossReason.NETWORK, retiredAuthGeneration = null))
            }
        }
    }

    /**
     * Internal connection primitive: dials, runs the handshake and duplicate-connection
     * resolution to completion, and reports success/failure directly as a return value — **no
     * [ControlEvent] is emitted here**. This is what [ReconnectController]'s ladder calls
     * ([beginReconnect] below), so a failed attempt simply advances the same ladder rather than
     * triggering another `LinkLost` -> `beginReconnect` cycle.
     */
    @Suppress("ReturnCount") // one early-out per reason no dial is needed or possible
    private suspend fun attemptConnection(
        host: String,
        port: Int,
        local: LocalHandshakeIdentity,
        lifetime: ListeningLifetime,
        requireAuthenticated: Boolean = false,
    ): Boolean {
        // A reconnect that the peer's own inbound connection has already completed needs no dial.
        if (requireAuthenticated && authenticatedConnection != null) return true
        val socket = connectOrNull(host, port) ?: return false
        if (!gate.runTracked(socket, lifetime.isRetired) { handleCandidate(socket, local, lifetime, ticket = null) }) return false
        // SEC-002: a reconnect succeeds only when a session has passed the trust gate again — and
        // since ADR-030 §2 pins this lifetime to its first peer, only that peer can pass it. A socket
        // that merely occupies the slot (a stranger mid-pairing, before the fix) is not a reconnect,
        // and counting it as one stopped the ladder and handed the ride's slot to whoever answered.
        // The first, top-level dial keeps its old meaning — "something now holds the slot" — because
        // a first meeting is legitimately unauthenticated until two people compare six digits.
        return if (requireAuthenticated) authenticatedConnection != null else activeSocket != null
    }

    @Suppress("SwallowedException") // failure is reported as LinkLost(NETWORK) by the caller, not lost
    private suspend fun connectOrNull(
        host: String,
        port: Int,
    ): ControlSocket? =
        try {
            channel.connect(host, port)
        } catch (e: IOException) {
            null
        }

    @Suppress("ReturnCount")
    private suspend fun handleCandidate(
        socket: ControlSocket,
        local: LocalHandshakeIdentity,
        lifetime: ListeningLifetime,
        ticket: CandidateGate.Ticket?,
    ) {
        localIdentity = local
        // PROTOCOL §4.2: a connection arriving while the session is CONNECTED is refused before any
        // HELLO processing. While the slot holds only an *unauthenticated* pairing, the newcomer's
        // identity is exactly what decides whether it may take the slot (ADR-030 §3), so its HELLO
        // runs and [promote] decides.
        if (authenticatedConnection != null) {
            gate.rejectAsAlreadyActive(socket)
            return
        }

        // The HELLO exchange had no deadline. The TLS handshake is bounded by its own socket
        // timeout, which is then cleared so the read loop can block indefinitely, and the keepalive
        // that detects a silent peer starts only after promotion. So a peer that finished TLS and
        // then went silent — Wi-Fi lost with no FIN between the two, a frozen app, or any LAN host
        // holding the listener — parked this read until TCP gave up (hours). On the initiator side
        // that parked ReconnectController's attempt, whose 120 s budget counts only its delays,
        // so the session sat in RECONNECTING forever and never reached DISCONNECTED. PROTOCOL §1's
        // 6 s silence rule now applies here too. A blocking socket read ignores coroutine
        // cancellation, so the watchdog closes the socket; the read then fails as a closed
        // connection. It bounds HELLO only — PROTOCOL §4.5's pairing wait runs later, in the read
        // loop, under its own 120 s deadline (ADR-030 §3).
        // On IO: closing an SSLSocket waits for the read it interrupts, which must not be the main thread.
        val watchdog =
            scope.launch(ioDispatcher) {
                delay(helloExchangeTimeoutMs)
                socket.close()
            }
        val performed =
            try {
                if (socket.isInitiator) {
                    ControlHandshake.performAsInitiator(
                        socket,
                        localPeerId,
                        seqCounter,
                        monotonicNowUs,
                        local.copy(connTiebreak = arbiter.connTiebreak),
                        trustedPeers,
                    )
                } else {
                    ControlHandshake.performAsAcceptor(
                        socket,
                        localPeerId,
                        seqCounter,
                        monotonicNowUs,
                        local.copy(connTiebreak = arbiter.connTiebreak),
                        trustedPeers,
                    )
                }
            } finally {
                // NonCancellable: if this coroutine is itself cancelled (shutdown), a bare join would
                // throw at once and leave the watchdog unjoined.
                withContext(NonCancellable) { watchdog.cancelAndJoin() }
            }
        // The deadline can land between the handshake's last read and the cancel above.
        val outcome = if (performed is HandshakeOutcome.Success && socket.isClosed) HandshakeOutcome.ConnectionClosed else performed
        ticket?.release() // the `HELLO` stage is over; see [CandidateGate.Ticket]

        // Neither branch below emits LinkLost directly: the caller (connectTo/attemptConnection)
        // determines success or failure from `activeSocket` once this function returns, which is
        // the single source of truth for both the top-level and the reconnect-driven path.
        when (outcome) {
            is HandshakeOutcome.Success -> {
                val candidate = DuplicateConnectionArbiter.Candidate(socket, outcome)
                // ADR-030 §2 (the lifetime's owner) and Amendment A2 (an unknown identity while a
                // trusted peer is stored needs the user's explicit pairing mode), both before the
                // candidate may take part in duplicate resolution at all.
                val pairingIdentity = activeIdentity.takeIf { activeIsPairing }
                val admissible = gate.isExpected(candidate) && gate.permitsPairing(candidate, pairingIdentity)
                if (admissible) resolveCandidate(candidate, lifetime) else gate.refuseQuietly(socket, ERROR_CODE_UNTRUSTED_PEER)
            }
            // ADR-012 Amendment A3: who asked decides what a refusal means. This phone's own dial
            // being refused is the user's attempt failing — surfaced as before, and it ends PAIRING.
            // A connection that merely reached this phone is something any host on the Wi-Fi can
            // cause as often as it likes, in any state (during a pairing, ADR-030 Amendment A1's
            // case, included): it is refused and reported as unsolicited, which never moves the
            // session and is alerted at most once per class per discovery session.
            is HandshakeOutcome.Rejected ->
                if (socket.isInitiator) {
                    gate.refuseHandshake(socket, outcome.errorCode) { _events.tryEmit(ControlEvent.HandshakeRefused(it)) }
                } else {
                    gate.refuseUnsolicited(socket, outcome.errorCode) { _events.tryEmit(ControlEvent.UnsolicitedHandshakeRefused(it)) }
                }
            HandshakeOutcome.ConnectionClosed -> socket.close()
        }
    }

    private suspend fun resolveCandidate(
        candidate: DuplicateConnectionArbiter.Candidate,
        lifetime: ListeningLifetime,
    ) {
        when (val result = arbiter.register(candidate)) {
            is DuplicateConnectionArbiter.Result.AwaitingRival -> {
                // SEC-003: a newer candidate from the same identity displaces an older one, which is
                // closed here rather than left open with nobody holding it.
                result.displaced?.let { gate.closeAsDuplicate(it) }
                delay(DuplicateConnectionArbiter.GRACE_PERIOD_MS)
                arbiter.finalizeIfStillLone(result.candidate)?.let { promote(it, lifetime) }
            }
            is DuplicateConnectionArbiter.Result.Survivor -> {
                result.loser?.let { gate.closeAsDuplicate(it) }
                promote(result.winner, lifetime)
            }
            // Both sockets in the tie, not just this one: the rival's would otherwise be left open.
            is DuplicateConnectionArbiter.Result.TieRetry -> result.toClose.forEach { it.socket.close() }
            is DuplicateConnectionArbiter.Result.Refused -> gate.rejectAsAlreadyActive(candidate.socket, counted = true)
        }
    }

    /**
     * Makes [candidate] the session in [lifetime] — the listening lifetime it was accepted or dialled in, never
     * whichever happens to be current now.
     *
     * STATUS §4 problem 167 (ADR-031 Amendment A1): ADR-031 §1 re-proved the End Session latch once, at the
     * slot decision, and everything after it ran unconditionally — so a promotion that had decided could
     * publish a pairing prompt, launch a read loop, start a keepalive and activate a session after End Session
     * had stopped everything it could see, and a promotion begun in an ended lifetime could take its
     * successor's slot. Now every step that creates something the session owns runs inside
     * [ListeningLifetime.ifLive] on the captured [lifetime], which End Session's first act retires: such a
     * step either completes before End Session, which then cancels what it created, or never runs. A retired
     * promotion that already holds the slot simply stops: End Session took that socket over (it is closing it)
     * the instant it read [activeSocket].
     */
    @Suppress("ReturnCount") // one early-out per reason this candidate must not become the session
    private suspend fun promote(
        candidate: DuplicateConnectionArbiter.Candidate,
        lifetime: ListeningLifetime,
    ) {
        if (lifetime.isRetired) {
            candidate.socket.close()
            return
        }
        lifecycleProbe?.invoke(LifecycleProbe.PROMOTION_ENTERED)
        val identity = candidate.key
        // ADR-030 §3: decided, and the slot written, under one lock — see [CandidateGate.decide]. The pin verdict
        // the handshake read is re-proved against the store as it is now in the same critical section
        // ([CandidateGate.currentPinDecision]; ADR-012 Amendments A1, A4 and A10), so whether this candidate pairs is
        // decided here and never from the handshake's possibly stale answer. ADR-031 §1 and its Amendment A1: and
        // only while the lifetime this candidate belongs to is live, atomically with End Session retiring it, so
        // End Session either sees this slot (and closes it) or this decision never runs. The pin is re-read just
        // before the fence, so the fence holds one store read fewer; [CandidateGate.decide]'s pairing permission
        // still reads the store under its monitor inside it — bounded local storage access, never the network
        // (ADR-031 Amendment A2).
        var pairingRequired = false
        val admission =
            stateLock.withLock {
                val pin = gate.currentPinDecision(candidate)
                lifetime.ifLive {
                    pairingRequired = pin is PinDecision.PairingRequired
                    gate.decide(candidate, pin, activeSocket, activeIdentity, activeIsPairing).also {
                        if (it.takesSlot) {
                            activeSocket = candidate.socket
                            activeIdentity = identity
                            activeIsPairing = pairingRequired
                            activeSessionId = candidate.outcome.sessionId
                            endedDeliberately = false
                            // Ends any ladder in progress, not merely its budget (STATUS §4 problem 125). This
                            // promotion may be the peer's inbound dial, which reconnects the session without this
                            // side's ladder ever succeeding; a bare reset() left that ladder dialling inside the
                            // live session. Inside this lock, beside the ownership change, so a pending exhaustion
                            // is ordered against it (the exhaustion commit in [beginReconnect]). The budget itself
                            // is refilled by [activateAuthenticatedSession], not here: promotion is not
                            // authentication, and a slot taken by a pairing nobody confirms must not refill the
                            // ladder (SEC-002).
                            reconnectController.connectionPromoted(refillBudget = false)
                        }
                    }
                }
            } ?: return candidate.socket.close()
        gate.dispose(admission, candidate) { _events.tryEmit(ControlEvent.UnsolicitedHandshakeRefused(it)) }
        if (!admission.takesSlot) return
        if (admission is CandidateGate.Admission.Preempted) retirePreemptedPairing(admission.victim)
        lifecycleProbe?.invoke(LifecycleProbe.PROMOTION_DECIDED)
        val isLeader = candidate.outcome.leaderPeerId == localPeerId
        lifetime.ifLive {
            clock.reset()
            authenticatedSlot.clear()
            gate.resetBudget()
            pendingActivation =
                PendingActivation(
                    candidate.socket,
                    candidate.outcome.remotePeerId,
                    candidate.outcome.sessionId,
                    isLeader,
                    identity,
                    lifetime,
                )
            _diagnostics.update {
                it.copy(
                    transportLabel = channel.transportLabel,
                    // Deliberately CONNECTING, not CONNECTED: the socket is up and the peer is
                    // identified, but nothing has authenticated it yet. Only
                    // [activateAuthenticatedSession] may claim CONNECTED.
                    controlState = ControlState.CONNECTING,
                    remotePeerId = candidate.outcome.remotePeerId.toString(),
                    isLocalLeader = isLeader,
                    peerIdentityPrefix = candidate.outcome.peerIdentitySpkiSha256.toString(),
                    cipherSuite = candidate.socket.security?.negotiatedCipherSuite,
                )
            }
        } ?: return

        // PROTOCOL §4.5: pairing runs only on the surviving connection, so this is decided here —
        // after duplicate resolution — and never in the handshake itself. That is what guarantees
        // exactly one six-digit code is ever displayed, even on a simultaneous first meeting.
        //
        // The exchange is armed *before* the read loop starts, so a PAIR_REQUEST that arrives
        // immediately cannot be dropped for want of an exchange to hand it to.
        if (pairingRequired && !beginPairing(candidate, lifetime)) return

        // The read loop and keepalive belong to the **transport**: PROTOCOL §4.5's pairing frames
        // arrive on this same connection, and a link that dies mid-pairing still has to be
        // noticed. Everything that presumes an authenticated peer — the ARCHITECTURE §7.1 clock
        // burst — waits for the trust gate instead.
        //
        // Registered under `stateLock`, so a link loss or a revocation that ends this connection either does
        // so first (and nothing is registered for it) or finds the loops below to stop; and inside the
        // lifetime's fence, for the same guarantee against End Session, which takes no coroutine lock.
        //
        // ADR-012 Amendment A1 (STATUS §4 problem 126): the trusted path is re-asked once more, serialised with
        // [TrustRevocationGate.forget], and runs to [activateAuthenticatedSession] on that same lock without
        // suspending — so a forget is either before this re-check or after the activation. The fence is entered
        // *inside* that lock, never the other way round, so End Session never waits on a forget. Only a forget
        // or a replacement landing after [CandidateGate.decide] reaches the refusal, and it fails closed
        // (ADR-012 Amendment A10): a pairing is begun only where the admission decision chose one — and only
        // for a connection that is still this live lifetime's session, so End Session is never followed by a
        // `PairingFailed` (STATUS §4 problem 167).
        val refusal =
            stateLock.withLock {
                if (pairingRequired) {
                    lifetime.ifLive { registerTransport(candidate) }
                    return@withLock null
                }
                val decision =
                    trustGate.admit(candidate.outcome) {
                        lifetime.ifLive {
                            if (registerTransport(candidate)) {
                                _events.tryEmit(ControlEvent.PeerTrusted(candidate.outcome.remotePeerId))
                                activateAuthenticatedSession()
                            }
                        }
                    }
                when {
                    decision == PinDecision.Trusted || lifetime.isRetired || activeSocket !== candidate.socket -> null
                    else -> (decision as? PinDecision.Refused)?.code ?: ERROR_CODE_UNTRUSTED_PEER
                }
            }
        refusal?.let { failPairing(candidate.socket, it) }
    }

    /**
     * The read loop and keepalive for [candidate]'s connection, run inside the promotion's fence. False, and
     * nothing registered, when the connection is no longer the session: beginPairing failed closed (which
     * closes the socket), or a link loss or a revocation ended it since the decision.
     */
    private fun registerTransport(candidate: DuplicateConnectionArbiter.Candidate): Boolean {
        if (activeSocket !== candidate.socket) return false
        lifecycleProbe?.invoke(LifecycleProbe.PROMOTION_REGISTERING)
        readLoopJob = scope.launch { readLoop(candidate.socket, candidate.outcome.sessionId) }
        keepalive.startKeepalive(candidate.socket)
        return true
    }

    /**
     * Ends the unauthenticated pairing a trusted peer has just displaced (ADR-030 §3). Silently, as
     * far as the session FSM is concerned: no `PairingFailed`, because the session is not leaving
     * `PAIRING` for `DISCOVERING` — it is about to pass the trust gate through [ControlEvent.PeerTrusted].
     * The displaced connection is told why and closed; its read loop then ends on a socket that is no
     * longer the active one, which [endConnection] ignores.
     */
    private fun retirePreemptedPairing(victim: ControlSocket) {
        pairing = null
        _pairingPrompt.value = null
        gate.cancelPairingDeadline()
        pendingActivation = null
        keepalive.stop()
        readLoopJob?.cancel()
        gate.closePreempted(victim)
    }

    /**
     * The one place a connection becomes an authenticated RideLink session, and therefore the one
     * place [ControlEvent.Connected] is emitted.
     *
     * Reached by exactly two routes: the stored SPKI pin matched ([ControlEvent.PeerTrusted]), or
     * both users confirmed the six digits and the pin was written ([ControlEvent.PairingSucceeded]).
     * There is no third route, and in particular a completed TLS handshake is not one.
     *
     * It activates the socket that is **already open** — no second dial, no second handshake, no
     * second exporter.
     */
    @Suppress("ReturnCount") // one early-out per reason this activation must not authenticate anything
    private fun activateAuthenticatedSession() {
        val pending = pendingActivation ?: return
        // STATUS §4 problem 167: the whole activation — the record, `Connected` and the clock loop — runs inside
        // the fence of the lifetime the promotion belonged to, so End Session either retires the session this
        // creates (announcing it once, after `Connected`) or this never runs. Re-entrant when [promote] calls it.
        pending.lifetime.ifLive { activate(pending) }
    }

    @Suppress("ReturnCount") // one early-out per reason this activation must not authenticate anything
    private fun activate(pending: PendingActivation) {
        if (activeSocket !== pending.socket) return
        pendingActivation = null
        // ADR-023 §3: a fresh, strictly-increasing generation per activation — including a
        // reconnect's re-authentication of the *same* wire session_id. Anything scoped to a
        // bulk transfer (its token, its listener) is scoped to this number, never to session_id,
        // so a reconnect can never let a stale transfer's token or completion apply to the new one.
        authenticationGeneration += 1
        // ADR-024 Amendment A7: the generation is bound to **this connection**, here, once. Every
        // frame read off it is authorised by this record for as long as that frame exists. ADR-031 §1:
        // and never after End Session has latched the lifetime — an activation that loses that race
        // emits nothing, and the shutdown already under way closes its socket.
        if (!authenticatedSlot.install(AuthenticatedConnection(pending.socket, authenticationGeneration))) return
        lifecycleProbe?.invoke(LifecycleProbe.ACTIVATION_INSTALLED)
        // ADR-030 §2: the first peer to pass the trust gate owns this listening lifetime, and only a
        // real authentication refills the reconnect budget (SEC-002).
        gate.pin(pending.identity)
        activeIsPairing = false
        // The lifetime now belongs to this peer, so an explicit pairing mode has nothing left to admit.
        pairingMode.close()
        reconnectController.reset()
        _diagnostics.update { it.copy(controlState = ControlState.CONNECTED) }
        _events.tryEmit(
            ControlEvent.Connected(
                pending.remotePeerId,
                pending.sessionId,
                pending.isLocalLeader,
                authenticationGeneration,
            ),
        )
        keepalive.startClockSync(pending.socket)
    }

    /**
     * ADR-023's session-generation guard, exposed for [com.ridelink.network.transfer.BulkTransportManager]:
     * strictly increases on every [activateAuthenticatedSession], including a reconnect that
     * re-authenticates the same wire `session_id`. Never decreases and never resets — a bulk token
     * or an in-flight transfer state tagged with a past value is permanently stale.
     */
    val currentAuthGeneration: Long get() = authenticationGeneration

    /** The current peer's pinned identity, or null before/without authentication (ADR-012, ADR-023 §4). */
    val currentPeerSpki: SpkiHash?
        get() = if (authenticated) activeSocket?.security?.peerIdentitySpkiSha256 else null

    /** The current peer's control-connection host address — reused to dial the bulk connection (ADR-023). */
    val currentPeerHost: String?
        get() = if (authenticated) activeSocket?.remoteHost else null

    /**
     * Starts PROTOCOL §4.5 pairing on the surviving connection. The six digits come from the TLS
     * exporter for **this** handshake (§4.5.1), which is what makes the comparison a real
     * channel-binding check rather than decoration.
     *
     * @return whether the pairing is under way on [candidate]'s connection — false when it failed closed (the
     *   socket is then closed) or [lifetime] had already ended (STATUS §4 problem 167: no prompt, no
     *   `PairingRequired` and no deadline for a lifetime End Session retired; End Session is closing the socket).
     */
    private suspend fun beginPairing(
        candidate: DuplicateConnectionArbiter.Candidate,
        lifetime: ListeningLifetime,
    ): Boolean {
        val socket = candidate.socket
        val exchange =
            PairingExchange(
                remotePeerId = candidate.outcome.remotePeerId,
                peerIdentitySpkiSha256 = candidate.outcome.peerIdentitySpkiSha256,
                isInitiator = socket.isInitiator,
                trustedPeers = trustedPeers,
                nowEpochSeconds = nowEpochSeconds,
            )
        // Whatever happens below, a `PAIR_CONFIRM` waiting on this exchange's `PAIR_REQUEST` is released.
        try {
            return beginPairingOn(socket, candidate, exchange, lifetime)
        } finally {
            exchange.markPairRequestWritten()
        }
    }

    /** [beginPairing]'s body; the caller releases a waiting `PAIR_CONFIRM` however this returns. */
    @Suppress("ReturnCount") // one early-out per reason the pairing is not under way: retired, failed closed, or ended
    private suspend fun beginPairingOn(
        socket: ControlSocket,
        candidate: DuplicateConnectionArbiter.Candidate,
        exchange: PairingExchange,
        lifetime: ListeningLifetime,
    ): Boolean {
        val sas6 = socket.security?.deriveSas6()
        val step =
            lifetime.ifLive {
                pairing = exchange
                exchange.begin(sas6).also { step ->
                    if (step !is PairingExchange.Step.Failed) {
                        _pairingPrompt.value =
                            PairingPrompt(
                                sas6 = requireNotNull(exchange.sas6),
                                remotePeerId = candidate.outcome.remotePeerId,
                                peerDisplayName = exchange.peerDisplayName,
                            )
                        _events.tryEmit(ControlEvent.PairingRequired(candidate.outcome.remotePeerId))
                        armPairingDeadline(socket, exchange)
                    }
                }
            } ?: return false
        if (step is PairingExchange.Step.Failed) {
            failPairing(socket, step.code)
            return false
        }
        // The one write, outside the fence: End Session never waits on the network. The prompt is already up, so
        // the user's answer may be under way; its `PAIR_CONFIRM` waits for this write (problem 175).
        if (socket.isInitiator) {
            lifecycleProbe?.invoke(LifecycleProbe.PAIR_REQUEST_WRITE)
            sendPairRequest(socket)
        }
        return activeSocket === socket
    }

    /**
     * PROTOCOL §4.5's pre-authentication deadline (ADR-030 §3, replacing v1's "no pairing timeout").
     * A pairing that neither user answers within [PairingTimings.pairingDeadlineMs] fails exactly as a rejected one
     * does — the peer is told `pairing_rejected`, nothing is persisted, the connection ends
     * deliberately — so an unattended prompt cannot hold the one session slot for ever. Guarded by
     * the exchange's identity, so a deadline armed for an exchange that has since settled, been
     * displaced or been replaced does nothing.
     */
    private fun armPairingDeadline(
        socket: ControlSocket,
        exchange: PairingExchange,
    ) = gate.armPairingDeadline(pairingTimings.pairingDeadlineMs) {
        if (pairing === exchange && activeSocket === socket && authenticatedConnection == null) {
            failPairing(socket, ERROR_CODE_PAIRING_REJECTED)
        }
    }

    private suspend fun sendPairRequest(socket: ControlSocket) {
        runCatching {
            socket.writeFrame(
                ControlMessages.pairRequest(
                    localPeerId = localPeerId,
                    sessionId = activeSessionId,
                    seq = seqCounter.nextSeq(),
                    sentAtMonoUs = monotonicNowUs(),
                    displayName = localIdentity?.displayName.orEmpty(),
                    platform = localIdentity?.platform.orEmpty(),
                    identitySpkiSha256 = requireNotNull(localIdentity).identitySpkiSha256,
                ),
            )
        }
    }

    /**
     * The user's explicit "Pair a new phone" (ADR-030 Amendment A2), [open] true, and its Cancel, false.
     * While a trusted peer is stored, opening is what lets an unknown identity be offered the six
     * digits, for at most one pairing and at most [PairingTimings.pairingModeWindowMs]. Opening is
     * refused — false, nothing opened — when no listening lifetime is running, or when this lifetime
     * already belongs to an authenticated peer (ADR-030 §2), which no pairing mode overrides. Closing
     * always succeeds; a pairing it already admitted finishes, or is rejected, on its own prompt.
     * Neither ever touches a stored pin.
     */
    fun setPairingMode(open: Boolean): Boolean =
        pairingMode.set(open, mayOpen = listener != null && !isShutDown && authenticatedConnection == null && gate.expectedPeer == null)

    /**
     * The user's answer on **this** device. Both users must confirm before any pin is written —
     * one screen's "yes" is only half of the check PROTOCOL §4.5 describes.
     */
    fun confirmPairing(accepted: Boolean) {
        val exchange = pairing ?: return
        val socket = activeSocket ?: return
        scope.launch {
            lifecycleProbe?.invoke(LifecycleProbe.PAIRING_DECISION)
            applyPairingStep(socket, exchange, exchange.onLocalDecision(accepted))
        }
    }

    private suspend fun applyPairingStep(
        socket: ControlSocket,
        exchange: PairingExchange,
        step: PairingExchange.Step,
    ) {
        when (step) {
            PairingExchange.Step.Wait -> Unit
            PairingExchange.Step.SendPairConfirm -> {
                // PROTOCOL §4.5: never ahead of this exchange's own `PAIR_REQUEST` (problem 175).
                exchange.awaitPairRequestWritten()
                runCatching {
                    socket.writeFrame(
                        ControlMessages.pairConfirm(localPeerId, activeSessionId, seqCounter.nextSeq(), monotonicNowUs(), true),
                    )
                }
            }
            PairingExchange.Step.SendPairResultAccepted -> {
                runCatching {
                    socket.writeFrame(
                        ControlMessages.pairResult(
                            localPeerId,
                            activeSessionId,
                            seqCounter.nextSeq(),
                            monotonicNowUs(),
                            accepted = true,
                            identitySpkiSha256 = requireNotNull(localIdentity).identitySpkiSha256,
                        ),
                    )
                }
                exchange.completedPeer()?.let { succeedPairing(socket, exchange, it) }
            }
            is PairingExchange.Step.Succeeded -> succeedPairing(socket, exchange, step.peer)
            is PairingExchange.Step.Failed -> failPairing(socket, step.code)
        }
    }

    /**
     * Both users confirmed and [PairingExchange] has written the pin exactly once. Only now does
     * the surviving connection become authenticated — `PairingSucceeded` first (which carries the
     * session into `CONNECTING`), then `Connected` (`CONNECTING -> CONNECTED`), over the same socket.
     *
     * ADR-031 Amendment A2: only for the pairing that is still in progress — [exchange] on [socket], with that
     * promotion's own pending activation, in the listening lifetime it was begun in (see [ifPairingOwned]). A
     * completion that arrives for anything else — after End Session, or after a successor lifetime has begun a
     * pairing of its own — touches nothing: not the live exchange, prompt, pairing mode or deadline, no event,
     * and above all not the live pending activation, which belongs to a pairing nobody has confirmed. The pin
     * [exchange] wrote stays: both users confirmed it.
     */
    private fun succeedPairing(
        socket: ControlSocket,
        exchange: PairingExchange,
        peer: TrustedPeer,
    ) {
        ifPairingOwned(socket, exchange) { pending ->
            pairing = null
            gate.cancelPairingDeadline()
            pairingMode.close() // one explicit action admits one pairing (ADR-030 Amendment A2)
            _pairingPrompt.value = null // the six digits stop meaning anything the moment this settles
            _events.tryEmit(ControlEvent.PairingSucceeded(peer))
            activate(pending) // already inside the promotion's lifetime fence
        }
    }

    /**
     * ADR-031 Amendment A2: runs [settle] only while [socket]'s pairing is still the one in progress — the
     * pending activation is the one that socket's promotion created, [exchange] (when given) is still the live
     * exchange, and the listening lifetime that promotion belonged to is still live — atomically with End
     * Session retiring that lifetime. Returns null, having run nothing, for a completion that belongs to anything
     * else. [settle] runs inside the lifetime's fence, so it must not suspend, block or write to the network.
     */
    private fun <T> ifPairingOwned(
        socket: ControlSocket,
        exchange: PairingExchange?,
        settle: (PendingActivation) -> T,
    ): T? {
        val pending = pendingActivation?.takeIf { it.socket === socket } ?: return null
        return pending.lifetime.ifLive {
            val owned = pendingActivation === pending && activeSocket === socket && (exchange == null || pairing === exchange)
            if (owned) settle(pending) else null
        }
    }

    /**
     * PROTOCOL §4.5: "on failure, close the connection." A half-paired session is not a state worth
     * having — the peer is still untrusted, so nothing may be done over it, and no pin was written.
     *
     * The peer is told why, and then the connection is ended as a **deliberate** close
     * ([LinkLossReason.USER_ENDED]): a pairing someone refused must never come back as an automatic
     * reconnect that silently re-asks. The socket the exchange was running on is closed here, so
     * nothing is left half-open for the read loop to inherit.
     */
    private suspend fun failPairing(
        socket: ControlSocket,
        code: String,
    ) {
        // ADR-031 Amendment A2: the shared pairing state is cleared, and the failure announced, only for the
        // pairing still in progress on [socket]. A stale failure — its lifetime ended, or a successor's pairing
        // now live — must not clear the successor's prompt, pairing mode or pending activation; its own socket
        // is still told and ended below, which [endConnection] scopes to that socket by itself.
        ifPairingOwned(socket, exchange = null) {
            pairing = null
            _pairingPrompt.value = null
            pendingActivation = null
            pairingMode.close() // a failed, rejected or expired pairing spends the explicit action too
            _events.tryEmit(ControlEvent.PairingFailed(code))
        }
        runCatching {
            socket.writeFrame(
                ControlMessages.error(
                    localPeerId = localPeerId,
                    sessionId = activeSessionId,
                    seq = seqCounter.nextSeq(),
                    sentAtMonoUs = monotonicNowUs(),
                    code = code,
                    message = "pairing failed",
                    fatal = true,
                ),
            )
        }
        endConnection(socket, LinkLossReason.USER_ENDED)
    }

    /**
     * The binding the surviving connection's read loop would capture for a frame arriving **now**,
     * or null when there is no connection at all.
     *
     * `internal`, so it is reachable from this module's own unit tests and from nowhere else, and
     * it exists for one job that cannot be done any other way — the same standing this module
     * already gives [writeRawFrame]. ADR-024 Amendment A7 is about a read-loop coroutine that
     * resumes *after* an authentication boundary, and nothing a test controls can park a coroutine
     * between `ControlSocket.readFrame()` returning and the [handleFrame] call that follows it.
     * Capturing the binding here and handing it to [handleFrame] after the boundary **is** that
     * park, expressed as two calls instead of one — and it is the same binding, produced by the
     * same [ReadFrameBinding.of], that the read loop itself would have held.
     */
    internal fun currentReadBinding(): ReadFrameBinding? =
        activeSocket?.let { ReadFrameBinding.of(authenticatedConnection, it, activeSessionId) }

    @Suppress("ReturnCount") // each end of the connection is its own return
    private suspend fun readLoop(
        socket: ControlSocket,
        sessionId: SessionId,
    ) {
        while (true) {
            when (val result = socket.readFrame()) {
                // ADR-024 Amendment A7: the frame is bound to the connection that authorised its
                // read **here**, before anything else can run. [handleFrame] is then given that
                // binding rather than re-deriving one, which is the whole of the amendment: this
                // coroutine resumes on a dispatcher, and an authentication boundary can land in the
                // gap between the resume and the dispatch below.
                is FrameReadResult.Frame ->
                    handleFrame(ReadFrameBinding.of(authenticatedConnection, socket, sessionId), result)
                // PROTOCOL §2: log and continue, framing itself is intact — but an unauthenticated
                // connection only gets so many (ADR-030 §4).
                is FrameReadResult.Malformed -> if (spendPreAuthBudget(socket)) failPairing(socket, ERROR_CODE_MALFORMED_FRAME)
                is FrameReadResult.FrameTooLarge -> {
                    runCatching {
                        socket.writeFrame(
                            ControlMessages.error(
                                localPeerId,
                                sessionId,
                                seqCounter.nextSeq(),
                                monotonicNowUs(),
                                ERROR_CODE_FRAME_TOO_LARGE,
                                "frame exceeds cap",
                                true,
                            ),
                        )
                    }
                    endConnection(socket, LinkLossReason.NETWORK)
                    return
                }
                FrameReadResult.ConnectionClosed -> {
                    if (!endedDeliberately) endConnection(socket, LinkLossReason.NETWORK)
                    return
                }
            }
        }
    }

    @Suppress("ReturnCount") // one early-out per malformed-field guard (this session's brief §7) reads clearer than nesting
    internal suspend fun handleFrame(
        binding: ReadFrameBinding,
        frame: FrameReadResult.Frame,
    ) {
        val socket = binding.socket
        val sessionId = binding.sessionId
        val payload = frame.envelope.payload
        // Until the trust gate has passed, the only frames acted on are the ones an
        // *unauthenticated* connection is defined to carry: PROTOCOL §4.5's pairing exchange,
        // §1's keepalive, and §4.6's two ways of ending. Anything reserved for an authenticated
        // peer is dropped the same way an unknown type is (PROTOCOL §2 rule 2) — a peer that has
        // completed TLS but not RideLink authentication must not be able to reach it, and
        // PING/PONG in particular can never mark authentication complete.
        //
        // ADR-024 Amendment A7: the question asked is "was **this** frame's own connection an
        // authenticated session when it was read", never "is *some* session authenticated now".
        // A frame read from a connection whose session has since ended is refused here rather than
        // silently acquiring the successor's authority.
        if (binding.generation == null && frame.envelope.type !in PRE_AUTHENTICATION_FRAME_TYPES) {
            // Counted rather than merely dropped: PROTOCOL §7.1's whole point is that VOICE_* is
            // inert before the trust gate, and "it never happened" and "it happened and was
            // refused" are different facts on a diagnostics screen. The same holds for every other
            // family [ControlRelays] owns, which is why the counting lives there with them.
            relays.countPreAuthenticationDrop(frame.envelope.type)
            if (spendPreAuthBudget(socket)) failPairing(socket, ERROR_CODE_MALFORMED_FRAME)
            return
        }
        // ADR-025 §4: the pre-authentication family is the one set of types allowed *past* the gate
        // above without a generation, so nothing else binds it to a connection. Bind it here. A
        // `PONG` read from a connection whose session has ended would otherwise refresh the
        // **successor's** keepalive liveness and push its round trip into the successor's fresh RTT
        // window; a stale `PAIR_CONFIRM` would satisfy the remote half of PROTOCOL §4.5's two-human
        // gate for a *different* peer's exchange, which `PairingExchange.onPairConfirm` cross-checks
        // no SPKI against; a stale fatal `ERROR` would fail the successor's pairing outright.
        //
        // The question is ADR-024 Amendment A7's, in the only form available to a family that
        // carries no generation: **is this frame's own connection still the surviving connection.**
        // Before the trust gate and throughout pairing that connection *is* the active one, so
        // `PING`/`PONG` and the pairing exchange keep working exactly as PROTOCOL §1/§4.5 requires
        // on the connection they belong to.
        if (frame.envelope.type in PRE_AUTHENTICATION_FRAME_TYPES && socket !== activeSocket) {
            retiredConnectionFrames += 1
            return
        }
        when (frame.envelope.type) {
            "PING" -> handlePing(socket, sessionId, payload)
            "PONG" -> handlePong(payload)
            "PAIR_REQUEST", "PAIR_CONFIRM", "PAIR_RESULT" -> handlePairingFrame(socket, frame.envelope.type, payload)
            "BYE" -> endConnection(socket, LinkLossReason.BYE)
            "ERROR" -> {
                if (requiredBooleanField(payload, "fatal") != true) return
                // A fatal ERROR during PROTOCOL §4.5 is the other user saying no — the peer's own
                // reject path sends exactly this. Surfacing it as a pairing failure (rather than a
                // bare link loss) is what lets the local user be told *why* their code vanished.
                if (pairing != null) {
                    failPairing(socket, knownErrorCode(payload))
                } else {
                    endConnection(socket, LinkLossReason.BYE)
                }
            }
            // Every remaining known type belongs to a relay, and is reachable only past the guard
            // above — so only for an authenticated peer (PROTOCOL §4.4, §5, §7.1, §8.1, §8.2, §9).
            // A type no relay owns falls through to PROTOCOL §2 rule 2: ignored, logged, not fatal.
            // The generation comes from the binding captured at the read, never from live state:
            // re-reading it here is exactly the ADR-024 Amendment A7 defect. Null is unreachable —
            // every relay-owned type is absent from [PRE_AUTHENTICATION_FRAME_TYPES], so the gate
            // above has already returned — and failing closed rather than reaching for a live
            // value is the invariant itself.
            else -> relays.deliver(frame.envelope.type, payload, binding.generation ?: return)
        }
    }

    /**
     * ADR-030 §4 (SEC-002 step 3). After SEC-001 one undecodable frame costs a linear scan and is
     * dropped with the connection kept, which is right for one bad frame and wrong for an endless
     * stream of them from a host that also answers every `PING` — that host would hold the slot and
     * spend our CPU for as long as it liked. So an **unauthenticated** active connection may send
     * [ConnectionAdmission.MAX_UNPRODUCTIVE_PRE_AUTH_FRAMES] frames that achieve nothing (undecodable,
     * or reserved for an authenticated session); the next ends it. An authenticated connection is
     * the trusted peer and is unaffected, and a frame read from a connection that is no longer the
     * active one costs nothing here because it can hold nothing.
     */
    private fun spendPreAuthBudget(socket: ControlSocket): Boolean =
        socket === activeSocket && authenticatedConnection?.socket !== socket && gate.spendBudget()

    /**
     * PROTOCOL §6's `PING`. A malformed or missing field is dropped, not fatal: the framing was intact
     * (this frame decoded fine), only this message's §6-specific shape is invalid. Silently ignoring
     * one bad `PING` costs nothing — the sender's own keepalive timeout (§1) is what actually detects
     * a truly broken peer.
     *
     * Extracted from [handleFrame] rather than inlined, because adding the `AUDIO_STATE` branch took
     * that function to detekt's cyclomatic-complexity ceiling and the answer to that is to extract,
     * not to raise the ceiling (`docs/STATUS.md` §4 problem 18's lesson, applied one function down).
     *
     * A `PONG` that cannot be written is caught and counted ([pongWriteFailures]); its connection is
     * ended by the read loop that is answering it, not here (STATUS §4 problem 171, which narrows
     * problem 123 on both platforms). This runs on the read loop, which is launched on the application
     * scope with no exception handler, so a peer reset between reading the `PING` and writing its answer
     * used to kill the process (problem 123); catching the failure is what fixed that, and it stays.
     *
     * What changed is the verdict. A peer that ends the session writes its `PING`s (clock burst or
     * keepalive), then `BYE`, then closes without waiting (ADR-012 Amendments A6 and A8, ADR-031). Answering one
     * of those `PING`s fails once the peer's close has reset the connection, while the `BYE` is still
     * waiting to be read behind it — and because this handler runs *inside* the read loop, retiring the
     * connection here as `NETWORK` pre-empted that `BYE`, so a deliberate end became a reconnect. Now the
     * read loop's next read returns the `BYE`, or fails, and ends the connection with the reason it
     * actually has. A connection whose writes fail while its reads stay silent is ended by the keepalive's
     * PROTOCOL §1 verdict ([ControlKeepalive], ≤ 8 s), which a failed write cannot hold off. Only
     * `IOException` is caught, so cancellation still propagates.
     */
    private suspend fun handlePing(
        socket: ControlSocket,
        sessionId: SessionId,
        payload: JsonObject,
    ) {
        val t1 = requiredLongField(payload, "t1_mono_us") ?: return
        val t2 = monotonicNowUs()
        val t3 = monotonicNowUs()
        try {
            socket.writeFrame(ControlMessages.pong(localPeerId, sessionId, seqCounter.nextSeq(), monotonicNowUs(), t1, t2, t3))
        } catch (
            // Counted, never a verdict: the read loop decides (problem 171), the keepalive is the backstop.
            @Suppress("SwallowedException") failed: IOException,
        ) {
            pongWriteFailures += 1
        }
    }

    /**
     * PROTOCOL §6's `PONG`. A malformed field drops it; [ControlKeepalive.onPong] then applies the overflow
     * guard and ADR-031 §3's correlation — only an answer to a `PING` this side sent counts as liveness.
     */
    @Suppress("ReturnCount") // one early-out per §6 field
    private fun handlePong(payload: JsonObject) {
        val t1 = requiredLongField(payload, "t1_mono_us") ?: return
        val t2 = requiredLongField(payload, "t2_mono_us") ?: return
        val t3 = requiredLongField(payload, "t3_mono_us") ?: return
        keepalive.onPong(t1, t2, t3)
    }

    /**
     * Pairing frames arrive on the same read loop as everything else. Every field is peer-chosen,
     * so each is read through a non-throwing accessor and a malformed one ends the exchange rather
     * than the coroutine — the same rule the handshake follows.
     *
     * A pairing frame with no exchange in progress is dropped, not treated as an error: it is what
     * a duplicated or late frame looks like after the exchange has already settled.
     */
    @Suppress("ReturnCount")
    private suspend fun handlePairingFrame(
        socket: ControlSocket,
        type: String,
        payload: JsonObject,
    ) {
        val exchange = pairing ?: return
        val step =
            when (type) {
                "PAIR_REQUEST" -> {
                    val spki = requiredSpkiField(payload) ?: return failPairing(socket, ERROR_CODE_MALFORMED_FRAME)
                    val displayName = (payload["display_name"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                    exchange.onPairRequest(displayName, spki).also {
                        // The peer's name only becomes known here, and the prompt is already on
                        // screen by then — refresh it rather than showing a blank name.
                        _pairingPrompt.update { prompt -> prompt?.copy(peerDisplayName = exchange.peerDisplayName) }
                    }
                }
                "PAIR_CONFIRM" -> {
                    val accepted = requiredBooleanField(payload, "sas6_accepted") ?: return failPairing(socket, ERROR_CODE_MALFORMED_FRAME)
                    exchange.onPairConfirm(accepted)
                }
                else -> {
                    val accepted = requiredBooleanField(payload, "accepted") ?: return failPairing(socket, ERROR_CODE_MALFORMED_FRAME)
                    val spki = requiredSpkiField(payload) ?: return failPairing(socket, ERROR_CODE_MALFORMED_FRAME)
                    exchange.onPairResult(accepted, spki)
                }
            }
        applyPairingStep(socket, exchange, step)
    }

    /**
     * Ends [socket]'s connection if it is still the surviving one, and reports whether it did.
     *
     * [closeSocket] `false` is SEC-007's revocation alone (Phase 4A N2, ADR-012 Amendment A6): every
     * authority the connection held ends here exactly as below, but the socket is left open for the
     * caller's bounded courtesy `BYE` ([ControlSocket.writeFinalFrameAndClose]), which closes it.
     * Nothing is lost by the delay: from this return on, everything read from that socket fails the
     * generation gate or [handleFrame]'s `socket !== activeSocket` check and is dropped unanswered.
     */
    @Suppress("ReturnCount") // not the surviving connection; End Session owns the boundary; or announce it
    internal suspend fun endConnection(
        socket: ControlSocket,
        reason: LinkLossReason,
        closeSocket: Boolean = true,
    ): Boolean {
        stateLock.withLock {
            if (activeSocket !== socket) return false
            activeSocket = null
            activeIdentity = null
            activeIsPairing = false
            endedDeliberately = isShutDown || reason != LinkLossReason.NETWORK
        }
        // Captured **before** the record is cleared, and identity-checked against the socket that is
        // actually ending, so it is the generation this connection's own activation assigned and not
        // whatever happens to be authenticated (ADR-024 Amendment A7's rule, applied to the boundary
        // itself). Null here means this connection never passed the trust gate, so it never admitted
        // a `VOICE_*` frame and there is no semantic work for its loss to own (STATUS §4 problem 60).
        //
        // ADR-031 §2: and retired, not merely dropped — every write made under it stops waiting on the peer.
        // The slot hands the record to exactly one caller, which is what lets exactly one boundary be
        // announced when this races End Session (below).
        val retiredAuthGeneration = authenticatedSlot.clear()?.takeIf { it.socket === socket }?.generation
        pendingActivation = null
        // A six-digit code belongs to one live TLS session (PROTOCOL §4.5.1). The moment that
        // session ends the code means nothing, so it is dropped here too rather than left on a
        // screen for a connection that no longer exists.
        // ADR-030 Amendment A2: one explicit action admits one pairing, however it ends — a link that
        // drops mid-pairing included, or a stranger could re-offer prompts for the rest of the window.
        if (pairing != null) pairingMode.close()
        pairing = null
        _pairingPrompt.value = null
        keepalive.stop()
        // A network loss can find one of this connection's writes stalled in the kernel — a peer that
        // went silent mid-`MANIFEST_PAGE` (STATUS §4 problem 137). abort() releases it before closing.
        // close() itself never waits on the peer either since ADR-012 Amendment A6, so Android sends no
        // `close_notify` on any ending (ADR-012 Amendment A10). [closeSocket] false is a revocation's: the
        // caller's bounded courtesy `BYE` closes it instead.
        if (closeSocket) {
            if (reason == LinkLossReason.NETWORK) socket.abort() else socket.close()
        }
        // ADR-031 §1: once End Session has begun, the boundary belongs to whichever of this and
        // [beginShutdown] retired the authenticated record — never both, never neither. Here that means:
        // announce only a record this call retired itself.
        if (isShutDown && retiredAuthGeneration == null) return true

        when (reason) {
            LinkLossReason.NETWORK -> {
                _diagnostics.update { it.copy(controlState = ControlState.RECONNECTING) }
                _events.tryEmit(ControlEvent.LinkLost(reason, retiredAuthGeneration))
            }
            LinkLossReason.BYE -> {
                _diagnostics.update { it.copy(controlState = ControlState.ENDED) }
                _events.tryEmit(ControlEvent.LinkLost(reason, retiredAuthGeneration))
            }
            LinkLossReason.DUPLICATE_CONNECTION, LinkLossReason.USER_ENDED -> Unit
        }
        return true
    }

    /**
     * Starts [ReconnectController]'s ladder after a genuine network-caused link loss. Each
     * attempt calls [attemptConnection] (not [connectTo]) so a failed attempt reports directly
     * back to this same, already-running ladder instead of emitting an event that could start a
     * second one (this session's brief §3).
     */
    fun beginReconnect(
        local: LocalHandshakeIdentity,
        host: String,
        port: Int,
    ) {
        // ADR-031 §1: an ended session is never reactivated by a ladder started after its end. Amendment A1
        // (STATUS §4 problem 167): and a ladder started *as* it ends is either visible to End Session, which
        // cancels it, or never started — the fence makes the check and the start one step. Each attempt carries
        // this lifetime to its promotion, and the budget's verdict is announced only while it is live.
        val lifetime = this.lifetime
        lifetime.ifLive {
            lifecycleProbe?.invoke(LifecycleProbe.RECONNECT_ADMITTED)
            _diagnostics.update { it.copy(controlState = ControlState.RECONNECTING) }
            reconnectController.start(
                onAttempt = {
                    // Published per attempt: publishing once, at ladder start, left the card one ladder
                    // behind (STATUS §4 problem 125).
                    _diagnostics.update { it.copy(reconnectCount = reconnectController.reconnectCount) }
                    attemptConnection(host, port, local, lifetime, requireAuthenticated = true)
                },
                onExhausted = { run ->
                    // Acts on the ladder's decision only if it still describes this manager (problem 125,
                    // review round 2). The ladder decides on its own coroutine and this runs after; an
                    // inbound promotion can land between the two, and a stale DISCONNECTED plus
                    // ReconnectBudgetExhausted would then fall on the promoted session (an FSM still in
                    // RECONNECTING would take the exhaustion and strand a valid successor). So the effects
                    // commit only under [stateLock] — where [promote] takes ownership of a connection and
                    // ends the ladder's run — and only while no connection is active, the lifetime this
                    // ladder began in is live, and `run` still owns the budget
                    // ([ReconnectController.commitExhaustion], checked and ended at once). Either the
                    // exhaustion commits first, and a later promotion is an ordinary fresh connection, or the
                    // promotion ended the run first, and this does nothing.
                    reconnectSeams.exhaustionHook()
                    stateLock.withLock {
                        lifetime.ifLive {
                            if (activeSocket == null && reconnectController.commitExhaustion(run)) {
                                _diagnostics.update { it.copy(controlState = ControlState.DISCONNECTED) }
                                _events.tryEmit(ControlEvent.ReconnectBudgetExhausted)
                            }
                        }
                    }
                },
            )
            _diagnostics.update { it.copy(reconnectCount = reconnectController.reconnectCount) }
        }
    }

    /**
     * Writes an arbitrary already-built frame to the surviving connection, bypassing every
     * higher-level guard.
     *
     * `internal`, so it is reachable from this module's own unit tests and from nowhere else. It
     * exists for one job that cannot be done any other way: simulating a **hostile or buggy peer**
     * on the *same real TLS connection*. `voice.send` deliberately refuses to send before
     * the trust gate, which is correct — and which is exactly why proving the *receiver's* guard
     * needs a path that does not consult it.
     */
    internal suspend fun writeRawFrame(envelope: Envelope): Boolean {
        val socket = activeSocket ?: return false
        return runCatching { socket.writeFrame(envelope) }.isSuccess
    }

    /**
     * **End Session's first step, and it is synchronous** (STATUS §4 problem 158, ADR-031 §1). Local
     * authority ends here, on the caller's stack, before anything can wait on the peer:
     *
     * - the listening lifetime is latched shut — no promotion, activation or reconnect after this returns
     *   can authenticate anything in it, however its race with this call falls;
     * - the authenticated record is retired, so every relay write still waiting on the peer returns at
     *   once, no relay can resolve a writer, every frame read from now on fails the generation gate, and
     *   [liveAuthenticatedGeneration] is null — which is what bulk-transfer authorisation checks;
     * - the reconnect ladder, pairing, and the keepalive and clock loops are stopped;
     * - and, when there was an authenticated session, the one boundary every subscriber already retires
     *   on is announced: [ControlEvent.LinkLost] with [LinkLossReason.USER_ENDED] and the generation that
     *   ended. Transfers (and their bulk tokens) and synchronised playback retire through it exactly as
     *   they do for a peer's `BYE` or a revocation (SEC-007), which is the reuse ADR-031 §1 records; the
     *   session FSM ignores it ([SessionGate]), because the user's End has already moved it.
     *
     * Nothing here suspends, blocks or writes: the courtesy `BYE` and the close are *started* here, on
     * [scope], bounded by [BYE_FLUSH_DEADLINE_MS], and [shutdown] joins them. Idempotent, and safe against a
     * concurrent link loss or revocation; a trusted-peer record is never touched — ending a session is not
     * revoking a peer.
     *
     * @return the generation it retired, or null when no session was authenticated.
     */
    @Synchronized
    fun beginShutdown(reason: String = BYE_REASON_SHUTDOWN): Long? {
        // First, and under the lifetime's fence (ADR-031 Amendment A1): a registration still inside it finishes
        // before this returns, so everything below sees — and stops — what it created; none can start after.
        val firstCall = lifetime.retire()
        endedDeliberately = true
        reconnectController.cancel()
        val retired = authenticatedSlot.retireAndLatch()
        pendingActivation = null
        pairing = null
        _pairingPrompt.value = null
        pairingMode.close()
        keepalive.stop()
        // Nothing more is read off the connection as this session's: a frame already read still fails the
        // generation gate, and this stops the loop at its next suspension (the close below ends its read).
        readLoopJob?.cancel()
        _diagnostics.update { it.copy(controlState = ControlState.ENDED) }
        retired?.let { _events.tryEmit(ControlEvent.LinkLost(LinkLossReason.USER_ENDED, it.generation)) }
        // The transport starts closing now, in parallel with whatever the caller awaits next: a courtesy
        // `BYE`, bounded by [BYE_FLUSH_DEADLINE_MS], then the close either way (Phase 4A N2). Started once.
        val socket = activeSocket
        if (firstCall && socket != null) {
            val bye = ControlMessages.bye(localPeerId, activeSessionId, seqCounter.nextSeq(), monotonicNowUs(), reason)
            closingSocket = socket
            closingJob = scope.launch(start = CoroutineStart.ATOMIC) { socket.writeFinalFrameAndClose(bye, BYE_FLUSH_DEADLINE_MS) }
        }
        return retired?.generation
    }

    /**
     * Ends this listening lifetime. [beginShutdown] first — so if the caller has not already retired local
     * authority, it is retired before anything here can wait — then the rest, bounded throughout: the
     * courtesy `BYE` gets [BYE_FLUSH_DEADLINE_MS] and the socket is closed under it either way (Phase 4A
     * N2), which is also what ends any write a peer that stopped reading had parked; only then are those
     * writes and the keepalive joined, so every continuation this lifetime started is over when this
     * returns (CLAUDE.md rule 21).
     */
    suspend fun shutdown(reason: String = BYE_REASON_SHUTDOWN) {
        beginShutdown(reason)
        // Counters only — see [ControlRelays.resetCounters]. This used to detach every relay sink,
        // which silently killed Phase 4 and Phase 5 for the rest of the process (STATUS §4 problem
        // 54): their sinks are installed once per process by coordinators that deliberately outlive
        // a control-session boundary, and nothing re-installs them. The two per-session sinks
        // (`voice`, `audioState`) are detached by `SessionCoordinator`, synchronously, at the
        // instant it retires the session — before this ever runs.
        relays.resetCounters()
        // …and reset, not merely cancel: `cancel()` leaves `attempt`/`elapsedMs` where the previous
        // session spent them. `promote` ends the run and resets them too, but an
        // exhausted 120 s budget handed to the next session is exactly the class of defect this
        // pass exists to close — session-lifetime state surviving into a successor.
        reconnectController.reset()
        acceptJob?.cancel()
        // Candidate sockets the arbiter is still holding (awaiting a rival, or mid grace-period)
        // are real open sockets — close them rather than leaving them to resolve on their own
        // after this manager is gone (this session's brief §9/§10).
        arbiter.drainAll().forEach { candidate -> candidate.socket.close() }
        // …and every socket still in its `HELLO` exchange, which the arbiter has not seen yet and
        // which would otherwise stay open until its own 6 s deadline (SEC-003). Closed off the
        // caller's thread: closing a TLS socket waits for the read it interrupts.
        val inHello = gate.stragglers()
        withContext(ioDispatcher) { inHello.forEach { it.close() } }
        gate.cancelPairingDeadline()
        gate.startLifetime()
        // Best effort and bounded (Phase 4A N2): a peer that has stopped reading cannot hold End Session
        // here, because the deadline closes the socket under a stalled write rather than waiting on it. The
        // job was started by [beginShutdown]; this only joins it.
        closingJob?.join()
        val socket = closingSocket
        socket?.close() // idempotent, never waits on the peer: the close holds even if the job never ran
        activeSocket = null
        activeIdentity = null
        activeIsPairing = false
        listener?.close()
        // Bounded now that the socket is closed: the close is what ends a write the peer never drained.
        socket?.awaitWritesSettled()
        keepalive.awaitStopped()
        _diagnostics.update { ControlDiagnostics(controlState = ControlState.ENDED) }
    }

    companion object {
        /**
         * PROTOCOL §1/§4.5/§4.6: what a connection that has not yet passed the RideLink trust gate
         * is allowed to say. Deliberately a closed list, so a Phase 2 message type is inert before
         * authentication unless it is added here on purpose.
         */
        internal val PRE_AUTHENTICATION_FRAME_TYPES =
            setOf("PING", "PONG", "PAIR_REQUEST", "PAIR_CONFIRM", "PAIR_RESULT", "BYE", "ERROR")

        private const val MILLIS_PER_SECOND = 1_000L

        const val KEEPALIVE_INTERVAL_MS = 2_000L // PROTOCOL §1
        const val KEEPALIVE_LOST_THRESHOLD_US = 6_000_000L // PROTOCOL §1
        const val PING_TIMEOUT_MS = 3_000L
        const val HELLO_EXCHANGE_TIMEOUT_MS = KEEPALIVE_LOST_THRESHOLD_US / 1_000L // PROTOCOL §1's 6 s silence rule
        const val CLOCK_BURST_SAMPLE_COUNT = 11 // ARCHITECTURE §7.1
        const val CLOCK_BURST_SPACING_MS = 50L // ARCHITECTURE §7.1 "~50ms apart"
        const val CLOCK_RESYNC_INTERVAL_MS = 10_000L // ARCHITECTURE §7.1 "every 10s thereafter"
        private const val MICROS_PER_MS = 1_000.0
    }
}

// Wire-field readers and the peer-controlled-value guards below are deliberately *not* members of
// [ControlSessionManager]: none of them touch a session, they are pure functions of one JSON
// payload, and that class is already the single owner of quite enough (config/detekt/detekt.yml).

/** PROTOCOL §4.6's complete code list. Nothing outside it is ever shown to a user. */
private val PROTOCOL_ERROR_CODES =
    setOf(
        ERROR_CODE_VERSION_MISMATCH,
        ERROR_CODE_LEADER_MISMATCH,
        ERROR_CODE_UNTRUSTED_PEER,
        ERROR_CODE_PIN_MISMATCH,
        ERROR_CODE_IDENTITY_MISMATCH,
        ERROR_CODE_CERTIFICATE_INVALID,
        ERROR_CODE_SESSION_ALREADY_ACTIVE,
        ERROR_CODE_PAIRING_REJECTED,
        ERROR_CODE_PAIRING_RATE_LIMITED,
        ERROR_CODE_FRAME_TOO_LARGE,
        ERROR_CODE_MALFORMED_FRAME,
        ERROR_CODE_INTERNAL,
    )

/**
 * A peer-chosen `code` is only accepted if it is one of PROTOCOL §4.6's defined codes.
 * Anything else — a missing field, a wrong type, or free text — becomes `pairing_rejected`,
 * because this value reaches the user as a security message and a remote peer must not be able
 * to choose what that message says.
 */
private fun knownErrorCode(payload: JsonObject): String {
    val code = (payload["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return if (code != null && code in PROTOCOL_ERROR_CODES) code else ERROR_CODE_PAIRING_REJECTED
}

private fun requiredSpkiField(payload: JsonObject): SpkiHash? =
    (payload["identity_spki_sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(SpkiHash::parse)

/**
 * Safe, non-throwing extraction for a required numeric wire field (this session's brief §7):
 * a valid PING/PONG requires the field to be **present**, a **JSON number** (never a quoted
 * string — PROTOCOL fields are typed, not stringly-typed) and **representable as a `Long`**.
 * `longOrNull` already returns `null` rather than throwing for a non-numeric or
 * out-of-range/overflowing literal, so this never lets a malformed frame kill the read loop.
 */
private fun requiredLongField(
    payload: JsonObject,
    key: String,
): Long? = (payload[key] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull

private fun requiredBooleanField(
    payload: JsonObject,
    key: String,
): Boolean? = (payload[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
