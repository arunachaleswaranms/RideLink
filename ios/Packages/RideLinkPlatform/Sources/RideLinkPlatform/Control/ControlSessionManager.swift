import Foundation
import Network
import RideLinkCore

public enum ControlState: Sendable, Equatable {
    case idle
    case connecting
    case connected
    case reconnecting
    case disconnected
    case ended
}

/// FR-023 diagnostics surface. Never claims security it doesn't have.
public struct ControlDiagnostics: Sendable, Equatable {
    public var transportLabel = "NOT CONNECTED"
    public var controlState: ControlState = .idle
    public var remotePeerId: String?
    public var isLocalLeader: Bool?
    public var rttMs: Double?
    public var clockOffsetUs: Int64?
    public var clockJitterUs: Int64?
    public var reconnectCount = 0
    /// First 6 hex of the peer's `identity_spki_sha256`, per the ARCHITECTURE §11 redaction rule.
    public var peerIdentityPrefix: String?
    /// Negotiated TLS version, so the UI can show what actually protects the link.
    public var negotiatedProtocol: String?

    public init() {}
}

/// What the pairing screen shows. `sas6` is the six digits the user compares with the other phone
/// — displayed and then discarded. It is never logged, never persisted and never sent
/// (PROTOCOL §4.5.1, ARCHITECTURE §11), so this value must not outlive the prompt.
public struct PairingPrompt: Sendable, Equatable {
    public let sas6: String
    public let remotePeerId: PeerId
    public var peerDisplayName: String

    public init(sas6: String, remotePeerId: PeerId, peerDisplayName: String) {
        self.sas6 = sas6
        self.remotePeerId = remotePeerId
        self.peerDisplayName = peerDisplayName
    }
}

public enum ControlEvent: Sendable {
    /// **The surviving secure control connection has passed the RideLink trust gate and may be
    /// treated as authenticated by the session FSM.**
    ///
    /// It does *not* mean "TLS and HELLO succeeded". A TLS socket to an unknown peer is a
    /// transport, not an authenticated RideLink session: for such a peer this event is emitted
    /// only once both users have confirmed the six digits and the pin has been written
    /// (PROTOCOL §4.5), and for a peer whose stored pin matched, only after `.peerTrusted`. It is
    /// emitted from exactly one place — `activateAuthenticatedSession` — and never from the
    /// handshake or from candidate promotion.
    ///
    /// `authGeneration` is **the authentication generation this activation allocated** — the same
    /// number `activateAuthenticatedSession` binds to the connection, emitted from the one statement
    /// that mints it (STATUS §4 problem 61, ADR-020 Amendment A8). The counterpart of
    /// `.linkLost`'s `retiredAuthGeneration`, and it exists for the same reason: this event is
    /// consumed asynchronously, so a handler that wants to say "the lifetime that has just
    /// authenticated" must be *told* which one rather than re-reading whatever is live by the time it
    /// runs. `SessionCoordinator.attachVoice` carries it into PROTOCOL §7.8's reconnect rebuild,
    /// where it becomes the owning lifetime of the rebuilt negotiation.
    case connected(remotePeerId: PeerId, sessionId: SessionId, isLocalLeader: Bool, authGeneration: Int64)
    /// The peer's presented SPKI matched the stored pin, so the trust gate passed with no user
    /// action at all (PROTOCOL §4.1 "silent connect"). Raised only on the **surviving** connection
    /// and always immediately before `.connected` — it is what carries the session into `CONNECTING`
    /// (from `PAIRING`, or `DISCOVERING` — ADR-019 Amendment A2) for a known peer, now that
    /// `.connected` no longer doubles as implicit pairing success.
    case peerTrusted(remotePeerId: PeerId)
    /// The surviving control connection ended.
    ///
    /// `retiredAuthGeneration` is **the authentication generation that ended with it** — the one
    /// `activateAuthenticatedSession` bound to that connection — or nil when the connection never
    /// reached the trust gate, and so never authorised anything that could still be in flight
    /// (STATUS §4 problem 60, ADR-020 Amendment A7).
    ///
    /// It exists because this event is delivered **asynchronously**: `SessionCoordinator` consumes it
    /// from a channel and then defers the voice half into a `Task`, and by the time either runs,
    /// `promote` may already have authenticated a *successor* whose own frames are queued downstream.
    /// A consumer that treats "a link was lost" as "discard whatever voice work is queued" therefore
    /// deletes the successor's. Naming the generation is what turns that into a question with an
    /// answer.
    case linkLost(reason: LinkLossReason, retiredAuthGeneration: Int64?)
    case duplicateConnectionClosed
    case reconnectBudgetExhausted
    /// The peer is unknown and PROTOCOL §4.5 pairing is required. Raised only on the **surviving**
    /// connection (§4.2), so exactly one six-digit code is ever shown.
    case pairingRequired(remotePeerId: PeerId)
    /// Both users confirmed the six digits and the trusted-peer record is written (PROTOCOL §4.5).
    case pairingSucceeded(peer: TrustedPeer)
    /// Pairing ended without a pin being written. The value is a PROTOCOL §4.6 code.
    case pairingFailed(code: String)
    /// **This phone's own dial** was refused during its handshake — by the peer, or by this phone's
    /// own pin check or admission rules. `pin_mismatch` is the serious one (ADR-012). The user's own
    /// attempt failed, so it ends `.pairing` (`SessionGate`) and is always a security-alert candidate.
    case handshakeRefused(code: String)
    /// A connection that **reached** this phone was refused during its handshake (ADR-012 Amendment
    /// A3). Any host on the Wi-Fi can cause one, so it never changes session state — `SessionGate`
    /// maps it to no transition in every status — and the coordinator shows at most one alert per
    /// class per discovery session (`SecurityAlertGate`). A `pin_mismatch` here is still a
    /// trusted-identity warning, and has a class of its own so that a stranger's refusals can never
    /// use up its alert.
    case unsolicitedHandshakeRefused(code: String)
}

/// Top-level control-plane orchestrator: binds the listener, accepts inbound and dials outbound
/// candidates, resolves duplicates (`DuplicateConnectionArbiter`), applies the SPKI pin decision,
/// runs the surviving connection's read loop, keepalive and clock-sync bursts (`ClockSync`), and
/// reconnect (`ReconnectController`). One instance per ride session attempt.
///
/// It knows nothing about TLS. The `channel` it is given decides how bytes are protected, and the
/// only channel a shipped build can construct is `TlsControlChannel`.
public actor ControlSessionManager {
    /// Phase 4A N2 (ADR-012 Amendment A6, PROTOCOL §4.6): the longest a closing `BYE` may wait to be sent
    /// before the connection is closed under it. Mirrors Android's `BYE_FLUSH_DEADLINE_MS`. A peer that is
    /// reading takes it at once unless other sends are queued ahead of it; then it may see a close instead.
    static let byeFlushDeadlineMs: Int64 = 1_000
    private static let keepaliveIntervalNs: UInt64 = 2_000_000_000 // PROTOCOL §1
    private static let keepaliveLostThresholdUs: Int64 = 6_000_000 // PROTOCOL §1
    private static let pingTimeoutMs: Int64 = 3_000
    /// PROTOCOL §1's 6 s silence rule, applied to the `HELLO` exchange that precedes the keepalive.
    public static let helloExchangeTimeoutMs: Int64 = keepaliveLostThresholdUs / 1_000
    private let helloExchangeTimeoutNs: UInt64
    private let pairingDeadlineNs: UInt64
    private static let clockBurstSampleCount = 11 // ARCHITECTURE §7.1
    private static let clockBurstSpacingNs: UInt64 = 50_000_000 // ARCHITECTURE §7.1 "~50ms apart"
    private static let clockResyncIntervalNs: UInt64 = 10_000_000_000 // ARCHITECTURE §7.1 "every 10s thereafter"

    /// PROTOCOL §1/§4.5/§4.6: what a connection that has not yet passed the RideLink trust gate is
    /// allowed to say. Deliberately a closed list, so a Phase 2 message type is inert before
    /// authentication unless it is added here on purpose.
    private static let preAuthenticationFrameTypes: Set<String> = [
        "PING", "PONG", "PAIR_REQUEST", "PAIR_CONFIRM", "PAIR_RESULT", "BYE", "ERROR",
    ]

    /// PROTOCOL §4.6's complete code list. Nothing outside it is ever shown to a user.
    private static let protocolErrorCodes: Set<String> = [
        errorCodeVersionMismatch, errorCodeLeaderMismatch, errorCodeUntrustedPeer,
        errorCodePinMismatch, errorCodeIdentityMismatch, errorCodeCertificateInvalid,
        errorCodeSessionAlreadyActive, errorCodePairingRejected, errorCodePairingRateLimited,
        errorCodeFrameTooLarge, errorCodeMalformedFrame, errorCodeInternal,
    ]

    /// A peer-chosen `code` is only accepted if it is one of PROTOCOL §4.6's defined codes.
    /// Anything else — a missing field, a wrong type, or free text — becomes `pairing_rejected`,
    /// because this value reaches the user as a security message and a remote peer must not be able
    /// to choose what that message says.
    private static func knownErrorCode(_ payload: [String: JSONValue]) -> String {
        guard let code = payload["code"]?.stringValue, protocolErrorCodes.contains(code) else {
            return errorCodePairingRejected
        }
        return code
    }

    private let localPeerId: PeerId
    private let channel: any ControlChannel
    private let trustedPeers: any TrustedPeerStore
    private let nowEpochSeconds: @Sendable () -> Int64
    private var pairing: PairingExchange?
    private var localIdentity: LocalHandshakeIdentity?
    private let monotonicNowUs: @Sendable () -> Int64
    private let seqCounter = SeqCounter()
    private let arbiter: DuplicateConnectionArbiter
    private let reconnectController: ReconnectController
    private let reconnectExhaustionHook: @Sendable () async -> Void

    private var listener: ControlListener?
    private var acceptTask: Task<Void, Never>?
    private var activeSocket: ControlConnection?
    private var activeSessionId = SessionId("n/a")
    private var readLoopTask: Task<Void, Never>?
    private var keepaliveTask: Task<Void, Never>?
    private var clockSyncTask: Task<Void, Never>?
    /// STATUS §4 problem 167's test seam: see `LifecycleProbe`. Both nil in production. The synchronous probe
    /// runs on this actor and may block it; the suspension is awaited only where a test needs this actor to
    /// let End Session in.
    private var lifecycleProbe: (@Sendable (LifecycleProbe) -> Void)?
    private var lifecycleSuspension: (@Sendable (LifecycleProbe) async -> Void)?
    /// Loops started, and still running, for tests that prove a boundary stopped them (STATUS §4 problem 167).
    private(set) var keepaliveLoopsStarted = 0
    private(set) var clockSyncLoopsStarted = 0
    private(set) var liveKeepaliveLoops = 0
    private(set) var liveClockSyncLoops = 0
    private var lastPongAtMonoUs: Int64 = .min
    /// ADR-031 §3: the `PING`s whose answer would still count as liveness on this connection.
    private var pingLedger = PingLedger()
    /// `PONG`s refused because they answered nothing this side holds (ADR-031 §3). A count, never an alert.
    public private(set) var refusedPongs = 0
    /// ADR-031 §3: a keepalive `PING` write not yet settled; the next keepalive tick does not add another.
    private var keepaliveWriteInFlight = false
    /// End Session's courtesy `BYE` and close, started by `beginShutdown` and awaited by `shutdown`.
    private var closingTask: Task<Void, Never>?
    private var closingSocket: ControlConnection?
    /// The session's one clock/RTT owner (ARCHITECTURE §7.1, ADR-024 §2). Replaces the plain
    /// `clockState` field this class used to carry: the estimator state, the bounded RTT window the
    /// Phase 5 scheduling lead is computed from, and the published `SessionClockEstimate` all belong
    /// to one object, and there is deliberately no second RTT tracker anywhere in the codebase.
    private var clockTracker = SessionClockTracker()
    private var endedDeliberately = false
    /// The current listening lifetime: replaced by `startListening`, retired by `retireAuthority()` — End
    /// Session's first act, from the main actor (STATUS §4 problem 167, ADR-031 Amendment A1). A candidate, a
    /// dial and a reconnect ladder each **capture** the lifetime current when they begin and carry it to their
    /// promotion, so a promotion that resumes after a successor lifetime has begun still names the one it
    /// belongs to. Every session-owned registration runs inside `ListeningLifetime.ifLive`; see that type.
    private let lifetimes = ListeningLifetimeSlot()
    /// Whether this lifetime's `beginShutdown` has run — the "first call" that starts the courtesy `BYE` once.
    /// Not the lifetime's own flag: `retireAuthority()` retires that before `beginShutdown` ever runs.
    private var shutdownBegun = false
    /// Distinct from `endedDeliberately` (which also becomes true after an ordinary BYE, where this manager
    /// stays alive and should accept a future reconnect): true from `retireAuthority()` until the next
    /// `startListening()`. A read of the **current** lifetime, for checks about *now*; a promotion proves the
    /// lifetime it captured instead.
    private var isShutDown: Bool { lifetimes.current.isRetired }
    /// SEC-007: the user forgot the peer that owns this listening lifetime. The lifetime is ending, so
    /// nothing more may be promoted in it — in particular not the forgotten phone, which would now
    /// arrive as an unknown identity. A new listening lifetime clears it.
    private var lifetimeRevoked = false
    /// The surviving connection's facts, held between promotion and the moment the trust gate lets
    /// it become an authenticated session. Non-nil exactly while a promoted connection is still
    /// *unauthenticated* — which, for an unknown peer, is the whole of PROTOCOL §4.5 pairing.
    ///
    /// It exists so that pairing completing can activate **the connection that is already open**
    /// rather than dialling again: §4.5 runs over the same control connection, and a second TLS
    /// handshake would produce a second exporter and therefore a code that was never the one the
    /// two users compared.
    private var pendingActivation: PendingActivation?
    /// The connection the trust gate has passed on, and the generation that owns it — created once
    /// in `activateAuthenticatedSession()` and never mutated (ADR-024 Amendment A7).
    ///
    /// Non-nil exactly while `activeSocket` is an authenticated RideLink session, so this property
    /// **is** the `authenticated` boolean it replaces: two fields would be two answers to one
    /// question, and the boolean's answer carried no connection, which is precisely what A7 found
    /// missing. Read by `handleFrame` so that a peer which has completed TLS but not RideLink
    /// authentication cannot invoke anything reserved for an authenticated session. Transport alive
    /// != session authenticated.
    ///
    /// ADR-025 §1: held in `authenticatedRecordBox` rather than in plain actor storage, so the
    /// relays can read *which generation owns the connection right now* synchronously, without an
    /// `await` into this actor. One source of truth, not a mirror — see `AuthenticatedConnectionBox`.
    ///
    /// ADR-031 §1: read-only here. Every write is one of the box's own decisions — `install`, `clear`,
    /// `retireAndLatch` — so End Session's latch and an activation cannot interleave.
    private var authenticatedConnection: AuthenticatedConnection? { authenticatedRecordBox.current() }

    private let authenticatedRecordBox = AuthenticatedConnectionBox()

    /// The generation that owns the connection which is an authenticated session **right now**, or
    /// nil when none is (ADR-025 §1). `nonisolated`, so a relay's synchronous `deliver` can compare
    /// a frame's own authorising generation against it without an actor hop.
    ///
    /// This is the *liveness* half of the provenance model, and deliberately a different question
    /// from `ReadFrameBinding.generation`: that one says which session authorised a given frame's
    /// read and never changes; this one says which session is current and changes at every boundary.
    /// Comparing the two is what lets a consumer refuse a retired session's work — reading *this*
    /// one to **label** a frame is ADR-024 Amendment A7's defect, and the reason the two have
    /// deliberately different names.
    ///
    /// It differs from `currentAuthGeneration` in exactly one way, and that difference is the point:
    /// this goes **nil** when the link drops, whereas `currentAuthGeneration` keeps reporting the
    /// last number it assigned. A frame authorised by a session that has ended has no live owner,
    /// and saying so is what stops it being applied to whatever comes next.
    public nonisolated func liveAuthenticatedGeneration() -> Int64? {
        authenticatedRecordBox.current()?.generation
    }

    /// How many inbound frames were refused because the connection they were **read from** was no
    /// longer the surviving connection (ADR-025 §4). Covers only the pre-authentication family
    /// (PROTOCOL §1/§4.5/§4.6) — the one set of types that bypasses the generation gate and so needs
    /// its own binding to a connection. Counted rather than merely dropped, for the reason
    /// `droppedPreAuthentication` gives.
    private(set) var retiredConnectionFrames = 0
    /// `PONG`s whose write failed (STATUS §4 problem 171). A count, never a verdict: the read loop decides.
    private(set) var pongWriteFailures = 0

    /// The record above, for this package's own unit tests — the same standing `writeRawFrame` has,
    /// and for the same reason: ADR-024 Amendment A7's regression has to ask **production** what a
    /// given connection's generation is after a session boundary, and `ReadFrameBinding.of` is the
    /// function that answers it.
    var authenticatedRecord: AuthenticatedConnection? { authenticatedConnection }

    /// Whether the trust gate has passed on `activeSocket`. Derived, so it cannot disagree.
    private var authenticated: Bool { authenticatedConnection != nil }
    /// ADR-023 §3's "session generation": a monotonically increasing counter, incremented once per
    /// successful `activateAuthenticatedSession()` — including a reconnect's re-authentication of
    /// the *same* wire `session_id`. Anything scoped to a bulk transfer (its token, its listener) is
    /// scoped to this number, never to `session_id`, so a reconnect can never let a stale transfer's
    /// token or completion apply to the new one. Mirrors Android's `ControlSessionManager
    /// .authenticationGeneration` exactly.
    private var authenticationGeneration: Int64 = 0
    private let pingRequests = PingRequestRegistry()

    private struct PendingActivation {
        let socket: ControlConnection
        let remotePeerId: PeerId
        let sessionId: SessionId
        let isLocalLeader: Bool
        let identity: DuplicateConnectionArbiter.Key
        /// The listening lifetime the promotion belonged to: an activation proves it, never the current one.
        let lifetime: ListeningLifetime
    }

    // MARK: - ADR-030 admission state (SEC-002, SEC-003)

    /// The `HELLO`-stage bound on inbound candidates, so a host that completes TLS quickly cannot
    /// stack unbounded 6 s `HELLO` waits behind the listener's own bound (ADR-030 §1).
    private var candidateAdmission = HandshakeAdmission()
    /// PROTOCOL §4.5's "3 pairing attempts per minute per remote address" (ADR-030 §2).
    private var pairingLimiter = PairingAttemptLimiter()
    /// Every connection between accept/dial and promotion — the set `shutdown()` closes, because
    /// nothing else would until its 6 s `HELLO` deadline (SEC-003).
    private var candidates: [ObjectIdentifier: ControlConnection] = [:]
    /// The identity of the first peer that passed the trust gate in this listening lifetime (ADR-030
    /// §2). Once set, this lifetime is that peer's: every later connection — the reconnect after a
    /// Wi-Fi drop included — must present the same `peer_id` *and* SPKI and be trusted by its stored
    /// pin, so no stranger can be offered pairing, or take the slot, while the real peer reconnects.
    /// Nil between `startListening` and that first authentication — the user's own pairing window.
    private var expectedPeer: DuplicateConnectionArbiter.Key?
    /// The identity `activeSocket` presented. Written with `activeSocket`.
    private var activeIdentity: DuplicateConnectionArbiter.Key?
    /// Whether `activeSocket` was promoted for PROTOCOL §4.5 pairing — the only slot a trusted peer
    /// may preempt (ADR-030 §3). Recorded explicitly rather than inferred from "not yet
    /// authenticated", mirroring Android, where a trusted promotion is activated just after the
    /// decision's lock is released.
    private var activeIsPairing = false
    /// PROTOCOL §4.5's pre-authentication deadline for the pairing on screen (ADR-030 §3).
    private var pairingDeadlineTask: Task<Void, Never>?
    /// Unproductive frames the active, still-unauthenticated connection has sent (ADR-030 §4).
    private var preAuthBudget = PreAuthenticationFrameBudget()
    /// Candidates refused by ADR-030 admission — a count, never a user-visible alert.
    public private(set) var refusedCandidates = 0
    /// The user's explicit "Pair a new phone" (ADR-030 Amendment A2). While a trusted peer is stored,
    /// this is the only way an unknown identity is ever offered the six digits. Closed by a successful
    /// or failed pairing, by any authentication, by `closePairingMode()`, by its own window, and by
    /// every listening-lifetime boundary — so restarting discovery never opens it.
    private var pairingMode: PairingModeWindow
    private let pairingModeWindowNs: UInt64
    /// Shuts the published pairing mode when its window elapses; the admission check also expires it
    /// by itself, so a missed timer can make the UI stale but never keep the window open.
    private var pairingModeExpiryTask: Task<Void, Never>?
    /// Whether the explicit pairing mode is open, as last published to the coordinator.
    public private(set) var pairingModeOpen = false
    private var onPairingModeChanged: (@Sendable (Bool) -> Void)?

    /// The `VOICE_*` half of the control plane (PROTOCOL §7): the signal sink, the outbound transport,
    /// and the refusal counters.
    ///
    /// Extracted rather than inlined here, for the reason `docs/STATUS.md` §4 problem 18 gives — and to
    /// keep the two platforms structurally the same, since the Android side had to extract it when
    /// detekt's `LargeClass` fired.
    ///
    /// Its writer supplier yields non-nil **only while the trust gate has passed**, so there is no send
    /// path for a voice frame on an unauthenticated connection. The inbound gate is separate and
    /// stronger: `handleFrame`'s pre-authentication allowlist drops every `VOICE_*` type before the
    /// dispatch can reach the relay at all.
    /// Async accessor, because the relay is actor-isolated: it captures `self` to reach `activeSocket`
    /// and `authenticated`, which is the whole point — the writer it hands out is non-nil only while the
    /// trust gate has passed.
    public func voiceRelay() -> VoiceSignalRelay { voice }

    private lazy var voice: VoiceSignalRelay = VoiceSignalRelay(
        localPeerId: localPeerId,
        monotonicNowUs: monotonicNowUs,
        nextSeq: { [seqCounter] in seqCounter.nextSeq() },
        activeSessionId: { [weak self] in await self?.currentSessionId() ?? SessionId("n/a") },
        // ADR-020 Amendment A9's outbound half, and only `voice` takes it. A `VOICE_*` frame is one
        // step of a negotiation owned by a named control lifetime, and every step between that
        // lifetime's authorisation and the write suspends — so "the authenticated writer, now" is not
        // the connection the frame was authorised for.
        authenticatedWriterFor: { [weak self] generation in
            await self?.authenticatedWriter(for: generation)
        },
        // ADR-025 §1: synchronous and non-isolated on purpose — a relay's `deliver` must never
        // `await` into this actor just to ask which session is live. nil when this manager is gone,
        // which matches no frame.
        liveGeneration: { [weak self] in self?.liveAuthenticatedGeneration() }
    )

    /// The `AUDIO_STATE` half of the control plane (PROTOCOL §4.4), extracted for the same reason `voice`
    /// is: `docs/STATUS.md` §4 problem 18, and nothing here touches the session, the handshake, pairing,
    /// reconnect or the clock.
    ///
    /// `AUDIO_STATE` is **absent** from `preAuthenticationFrameTypes`, so an unauthenticated peer's is
    /// dropped before `handleFrame`'s dispatch can reach the relay — the same construction that makes
    /// `VOICE_*` inert before the trust gate (PROTOCOL §7.1), applied to the message §4.1's handshake
    /// diagram puts on the trusted path.
    public func audioStateRelay() -> AudioStateRelay { audioState }

    private lazy var audioState: AudioStateRelay = AudioStateRelay(
        localPeerId: localPeerId,
        monotonicNowUs: monotonicNowUs,
        nextSeq: { [seqCounter] in seqCounter.nextSeq() },
        activeSessionId: { [weak self] in await self?.currentSessionId() ?? SessionId("n/a") },
        authenticatedWriter: { [weak self] in await self?.authenticatedWriter() },
        // ADR-025 §1: synchronous and non-isolated on purpose — a relay's `deliver` must never
        // `await` into this actor just to ask which session is live. nil when this manager is gone,
        // which matches no frame.
        liveGeneration: { [weak self] in self?.liveAuthenticatedGeneration() }
    )

    /// The `MANIFEST_*` half of the control plane (PROTOCOL §8.1), extracted for the same reason
    /// `voice`/`audioState` are. `MANIFEST_*` is likewise absent from `preAuthenticationFrameTypes`
    /// (brief §22: unpaired peers never receive the catalogue).
    public func manifestRelay() -> ManifestRelay { manifest }

    private lazy var manifest: ManifestRelay = ManifestRelay(
        localPeerId: localPeerId,
        monotonicNowUs: monotonicNowUs,
        nextSeq: { [seqCounter] in seqCounter.nextSeq() },
        activeSessionId: { [weak self] in await self?.currentSessionId() ?? SessionId("n/a") },
        authenticatedWriter: { [weak self] in await self?.authenticatedWriter() },
        // ADR-025 §1: synchronous and non-isolated on purpose — a relay's `deliver` must never
        // `await` into this actor just to ask which session is live. nil when this manager is gone,
        // which matches no frame.
        liveGeneration: { [weak self] in self?.liveAuthenticatedGeneration() }
    )

    /// The PROTOCOL §10 half of the control plane (Phase 7, ADR-028): `STATE_REQUEST`/
    /// `STATE_SNAPSHOT`, extracted for the same reason `manifest`/`transfer` are. Both types are
    /// **absent** from `preAuthenticationFrameTypes`, exactly as `MANIFEST_*` is — an unpaired peer
    /// never reaches authoritative session state.
    ///
    /// Takes `authenticatedWriterFor`, not the unbound `authenticatedWriter` `manifest`/`transfer`
    /// use (independent review, Blocker 1) — `STATE_SNAPSHOT` travels through the same ordered
    /// outbound queue `playback` does, so it needs `voice`'s bound-writer treatment, not
    /// `manifest`'s re-derived-per-session one.
    public func resyncRelay() -> ResyncRelay { resync }

    private lazy var resync: ResyncRelay = ResyncRelay(
        localPeerId: localPeerId,
        monotonicNowUs: monotonicNowUs,
        nextSeq: { [seqCounter] in seqCounter.nextSeq() },
        activeSessionId: { [weak self] in await self?.currentSessionId() ?? SessionId("n/a") },
        authenticatedWriterFor: { [weak self] generation in
            await self?.authenticatedWriter(for: generation)
        },
        // ADR-025 §1: synchronous and non-isolated on purpose — a relay's `deliver` must never
        // `await` into this actor just to ask which session is live. nil when this manager is gone,
        // which matches no frame.
        liveGeneration: { [weak self] in self?.liveAuthenticatedGeneration() }
    )

    /// The `TRANSFER_*` half of the control plane (PROTOCOL §8.2) — the small negotiation messages
    /// only; the bulk byte stream itself never touches this class (ADR-023). Extracted for the same
    /// reason as `manifest`.
    public func transferRelay() -> TransferRelay { transfer }

    private lazy var transfer: TransferRelay = TransferRelay(
        localPeerId: localPeerId,
        monotonicNowUs: monotonicNowUs,
        nextSeq: { [seqCounter] in seqCounter.nextSeq() },
        activeSessionId: { [weak self] in await self?.currentSessionId() ?? SessionId("n/a") },
        authenticatedWriter: { [weak self] in await self?.authenticatedWriter() },
        // ADR-025 §1: synchronous and non-isolated on purpose — a relay's `deliver` must never
        // `await` into this actor just to ask which session is live. nil when this manager is gone,
        // which matches no frame.
        liveGeneration: { [weak self] in self?.liveAuthenticatedGeneration() }
    )

    /// The Phase 5 half of the control plane (PROTOCOL §5 playback commands and §9 queue
    /// replication), extracted for exactly the same reason `voice`/`audioState`/`manifest`/
    /// `transfer` are. Every one of its types is likewise **absent** from
    /// `preAuthenticationFrameTypes`: an unauthenticated peer can no more issue a `PLAY` than it can
    /// a `VOICE_OFFER`, and that absence is the whole of the access control (ADR-024 §8).
    public func playbackRelay() -> PlaybackRelay { playback }

    private lazy var playback: PlaybackRelay = PlaybackRelay(
        localPeerId: localPeerId,
        monotonicNowUs: monotonicNowUs,
        nextSeq: { [seqCounter] in seqCounter.nextSeq() },
        activeSessionId: { [weak self] in await self?.currentSessionId() ?? SessionId("n/a") },
        authenticatedWriter: { [weak self] in await self?.authenticatedWriter() },
        // ADR-024 Amendment A2 Finding B: -1 when this manager is gone, which matches no frame.
        currentAuthGeneration: { [weak self] in await self?.currentAuthGeneration ?? -1 }
    )

    /// The live session-clock estimate the Phase 5 playback layer schedules against
    /// (ARCHITECTURE §7.1/§7.2). `nil` before the first accepted window, and non-`ready` while the
    /// estimator has an unconfirmed step — see `SessionClockTracker`.
    public func sessionClockEstimate() -> SessionClockEstimate? { clockTracker.estimate }

    /// The bounded RTT window's p95, available before the first offset estimate exists — the value
    /// ARCHITECTURE §7.2's scheduling lead is computed from.
    public func sessionClockRttP95Us() -> Int64? { clockTracker.rttP95Us }

    private func currentSessionId() -> SessionId { activeSessionId }

    /// Non-nil only while the surviving connection has passed the trust gate. Returning a closure rather
    /// than the connection keeps `ControlConnection` — which is internal to this module — from leaking
    /// into the relay's signature, and keeps the relay unable to hold a socket across a teardown.
    /// The same, **bound to one control lifetime** (STATUS §4 problem 64, ADR-020 Amendment A9).
    ///
    /// Resolved from the **one immutable `AuthenticatedConnection` record**, never from `activeSocket`
    /// plus a separate generation read: the record pairs a connection with the generation its own
    /// activation assigned and is replaced whole, so there is no interleaving in which a successor's
    /// connection can be handed out under a predecessor's number. That is exactly the reasoning
    /// `ReadFrameBinding.of` uses inbound; this is the same record answering the same question in the
    /// other direction.
    ///
    /// ADR-031 §2: every relay write goes through the record that authorised it, so retiring the record
    /// ends every such write still waiting on the peer.
    private func authenticatedWriter(for generation: Int64) -> AuthenticatedFrameWriter? {
        guard let record = authenticatedConnection, record.generation == generation else { return nil }
        return Self.writer(for: record)
    }

    private func authenticatedWriter() -> AuthenticatedFrameWriter? {
        guard let socket = activeSocket, let record = authenticatedConnection, record.connection === socket else { return nil }
        return Self.writer(for: record)
    }

    private static func writer(for record: AuthenticatedConnection) -> AuthenticatedFrameWriter {
        let connection = record.connection
        let retirement = record.retirement
        return { envelope in
            do {
                try await connection.writeFrame(envelope, unless: retirement)
                return true
            } catch {
                return false
            }
        }
    }

    public private(set) var diagnostics = ControlDiagnostics()

    /// Non-nil exactly while a first-meeting pairing is awaiting the two users. Cleared as soon as
    /// the exchange settles either way, so the six digits do not linger after they stop meaning
    /// anything.
    public private(set) var pairingPrompt: PairingPrompt?
    public var onPairingPromptChanged: (@Sendable (PairingPrompt?) -> Void)?
    public var onEvent: (@Sendable (ControlEvent) -> Void)?
    public var onDiagnosticsChanged: (@Sendable (ControlDiagnostics) -> Void)?

    public var reconnectCount: Int { reconnectController.reconnectCount }

    /// Diagnostic-only: how many PING requests are currently awaiting their PONG. Exists so a
    /// test (or a future on-device diagnostics screen) can tell "stuck waiting on the network"
    /// apart from "never even asked" when a clock burst runs slower than expected — this is
    /// exactly the visibility CI-stabilization work needed when
    /// `testRepeatedClockBurstsAllCompleteQuickly` failed on a shared runner with only a bare
    /// `notReady` to go on.
    public var pendingPingCount: Int { pingRequests.count }

    /// How long a dial may take before it is abandoned now belongs to the `ControlChannel`, which
    /// is the thing that actually opens the socket — see `TlsControlChannel(connectTimeoutMs:)`.
    public init(
        localPeerId: PeerId,
        channel: any ControlChannel,
        trustedPeers: any TrustedPeerStore,
        monotonicNowUs: @escaping @Sendable () -> Int64,
        /// Wall clock, for the `pairedAt`/`lastSeenAt` fields of a trusted-peer record only. Those
        /// are human-facing timestamps in a stored record, never used for scheduling, so CLAUDE.md's
        /// monotonic-clocks rule does not apply — and a monotonic value would be meaningless across
        /// reboots, which is exactly what a persisted record has to survive.
        nowEpochSeconds: @escaping @Sendable () -> Int64 = { Int64(Date().timeIntervalSince1970) },
        randomFraction: @escaping @Sendable () -> Double = { Double.random(in: -1...1) },
        /// How long a candidate may take to complete `HELLO`/`HELLO_ACK`; see `handleCandidate`.
        helloExchangeTimeoutMs: Int64 = ControlSessionManager.helloExchangeTimeoutMs,
        /// How long a promoted, unauthenticated connection may sit in PROTOCOL §4.5 pairing (ADR-030 §3).
        pairingDeadlineMs: Int64 = ConnectionAdmission.pairingDeadlineMs,
        /// How long the user's explicit "Pair a new phone" stays open (ADR-030 Amendment A2).
        pairingModeWindowMs: Int64 = ConnectionAdmission.pairingModeWindowMs,
        /// How `ReconnectController`'s ladder waits between attempts. Production passes nothing and
        /// gets a real sleep; a test that must watch a whole 120 s budget play out supplies a faster one.
        reconnectDelayMs: (@Sendable (Int64) async -> Void)? = nil,
        /// Runs after a ladder has decided its budget is spent and before that decision may take
        /// effect. Production passes nothing. A test holds it to place a promotion between the two.
        reconnectExhaustionHook: (@Sendable () async -> Void)? = nil
    ) {
        self.reconnectExhaustionHook = reconnectExhaustionHook ?? {}
        self.helloExchangeTimeoutNs = UInt64(max(0, helloExchangeTimeoutMs)) * 1_000_000
        self.pairingDeadlineNs = UInt64(max(0, pairingDeadlineMs)) * 1_000_000
        self.pairingModeWindowNs = UInt64(max(1, pairingModeWindowMs)) * 1_000_000
        self.pairingMode = PairingModeWindow(windowUs: max(1, pairingModeWindowMs) * 1_000)
        self.localPeerId = localPeerId
        self.channel = channel
        self.trustedPeers = trustedPeers
        self.nowEpochSeconds = nowEpochSeconds
        self.monotonicNowUs = monotonicNowUs
        self.arbiter = DuplicateConnectionArbiter(localPeerId: localPeerId, initialConnTiebreak: ConnTiebreakGenerator.generate())
        self.reconnectController = ReconnectController(
            randomFraction: randomFraction,
            delayMs: reconnectDelayMs ?? { ms in
                try? await Task.sleep(nanoseconds: UInt64(max(0, ms)) * 1_000_000)
            }
        )
    }

    public func setOnEvent(_ handler: @escaping @Sendable (ControlEvent) -> Void) { onEvent = handler }

    /// Test seam (STATUS §4 problem 167): installs the lifecycle probe, the suspension, or both.
    func setLifecycleProbe(
        _ probe: (@Sendable (LifecycleProbe) -> Void)?, suspension: (@Sendable (LifecycleProbe) async -> Void)? = nil
    ) {
        lifecycleProbe = probe
        lifecycleSuspension = suspension
    }

    public func setOnDiagnosticsChanged(_ handler: @escaping @Sendable (ControlDiagnostics) -> Void) { onDiagnosticsChanged = handler }

    private func emit(_ event: ControlEvent) { onEvent?(event) }

    private func updateDiagnostics(_ mutate: (inout ControlDiagnostics) -> Void) {
        mutate(&diagnostics)
        onDiagnosticsChanged?(diagnostics)
    }

    /// Binds the OS-selected dynamic port and starts accepting inbound candidates. This instance
    /// is reused across sessions (`SessionCoordinator` constructs it once), so a fresh
    /// `startListening` after a prior `shutdown()` begins a **new** `ListeningLifetime` — otherwise `promote`
    /// would keep refusing every connection this new session ever completes — and never revives the old one,
    /// which a promotion begun in it may still be holding (STATUS §4 problem 167).
    public func startListening(local: LocalHandshakeIdentity) async throws -> UInt16 {
        var contended: (@Sendable () -> Void)?
        if let probe = lifecycleProbe { contended = { probe(.endSessionWaiting) } }
        let lifetime = lifetimes.begin(onContended: contended)
        shutdownBegun = false
        lifetimeRevoked = false
        authenticatedRecordBox.reopen()
        closingTask = nil
        closingSocket = nil
        pingLedger.clear()
        // A new listening lifetime is a new discovery session: the user's own pairing window
        // reopens, and nothing pinned by the previous session's peer carries over (ADR-030 §2). The
        // explicit pairing mode is closed, not opened: only the user's own action opens it (A2).
        expectedPeer = nil
        endPairingMode()
        localIdentity = local
        // A **whole** fresh diagnostics row, not an edit of the previous session's: `shutdown()` leaves
        // `.ended` behind, and carrying it forward made a brand-new session report the *previous* one's
        // ending on the transport banner until a connection happened to promote it. Invisible until
        // `docs/STATUS.md` §4 problem 53 made a second session reachable at all.
        updateDiagnostics { diagnostics in
            diagnostics = ControlDiagnostics()
            diagnostics.transportLabel = self.channel.transportLabel
        }
        let bound = try await channel.bind()
        listener = bound
        acceptTask = Task {
            while !Task.isCancelled {
                let socket: ControlConnection
                do {
                    // A connection whose TLS handshake failed never reaches here: the listener closes
                    // it and keeps serving the next peer (STATUS §4 problem 110, ADR-030 §1).
                    socket = try await bound.accept()
                } catch {
                    return // the listener itself is gone
                }
                self.admitInbound(socket, local: local, lifetime: lifetime)
            }
        }
        return bound.localPort
    }

    /// ADR-030 §1 again, one stage later: the listener bounds TLS handshakes, and this bounds the
    /// `HELLO` exchanges and grace periods behind them.
    private func admitInbound(_ socket: ControlConnection, local: LocalHandshakeIdentity, lifetime: ListeningLifetime) {
        let address = socket.remoteHost
        guard trackCandidate(socket, address: address) else {
            refusedCandidates += 1
            socket.close()
            return
        }
        Task {
            await self.handleCandidate(socket: socket, local: local, admittedAddress: address, lifetime: lifetime)
            self.untrackCandidate(socket)
        }
    }

    /// - Parameter address: nil for an outbound dial, which is ours and is never admission-limited.
    private func trackCandidate(_ socket: ControlConnection, address: String?) -> Bool {
        guard !isShutDown else { return false }
        if let address, !candidateAdmission.tryAdmit(address) { return false }
        candidates[ObjectIdentifier(socket)] = socket
        return true
    }

    private func untrackCandidate(_ socket: ControlConnection) {
        candidates[ObjectIdentifier(socket)] = nil
    }

    /// Exposes the bound listener so `Discovery` can attach Bonjour advertising to the same
    /// socket rather than binding a second, unused TCP port (this session's brief §4B).
    public func underlyingListener() -> NWListener? { listener?.underlyingListener }

    /// Dials a discovered peer. Runs concurrently with `startListening`'s accept loop. May emit
    /// `.linkLost(.network)` on failure — used for the *top-level* (first) connection attempt
    /// only. `ReconnectController` must never call this directly: it already owns its own
    /// retry decision, and a failed attempt re-emitting `.linkLost` would let
    /// `SessionCoordinator` start a second, nested reconnect loop on top of the one already
    /// running (this session's brief §3). It calls `attemptConnection` instead.
    public func connectTo(host: String, port: UInt16, local: LocalHandshakeIdentity) {
        let lifetime = lifetimes.current
        Task {
            let succeeded = await self.attemptConnection(host: host, port: port, local: local, lifetime: lifetime)
            if !succeeded {
                // A dial that never connected authenticated nothing, so there is no generation to
                // retire — nil by construction, not by omission.
                self.emit(.linkLost(reason: .network, retiredAuthGeneration: nil))
            }
        }
    }

    /// Internal connection primitive: dials, runs the handshake and duplicate-connection
    /// resolution to completion, and reports success/failure directly as a return value —
    /// **no `ControlEvent` is emitted here**. This is what `ReconnectController`'s ladder calls
    /// (`beginReconnect` below), so a failed attempt simply advances the same ladder rather than
    /// triggering another `.linkLost` -> `beginReconnect` cycle.
    private func attemptConnection(
        host: String, port: UInt16, local: LocalHandshakeIdentity, lifetime: ListeningLifetime,
        requireAuthenticated: Bool = false
    ) async -> Bool {
        // A reconnect that the peer's own inbound connection has already completed needs no dial.
        if requireAuthenticated, authenticated { return true }
        guard let socket = try? await channel.connect(host: host, port: port) else {
            return false
        }
        guard trackCandidate(socket, address: nil) else {
            socket.close()
            return false
        }
        await handleCandidate(socket: socket, local: local, admittedAddress: nil, lifetime: lifetime)
        untrackCandidate(socket)
        // SEC-002: a reconnect succeeds only when a session has passed the trust gate again — and
        // since ADR-030 §2 pins this lifetime to its first peer, only that peer can pass it. A socket
        // that merely occupies the slot (a stranger mid-pairing, before the fix) is not a reconnect.
        // The first, top-level dial keeps its old meaning — "something now holds the slot" — because
        // a first meeting is legitimately unauthenticated until two people compare six digits.
        return requireAuthenticated ? authenticated : hasActiveSocket()
    }

    /// - Parameter admittedAddress: the inbound candidate's slot in the `HELLO`-stage bound, released
    ///   exactly once — as soon as `HELLO` has finished (or this returns before it), not when the
    ///   candidate is finally promoted or closed. The 300 ms duplicate-resolution grace after `HELLO`
    ///   is bounded by the arbiter itself (at most 8 identities, one connection per direction each),
    ///   and holding the slot through it made back-to-back reconnects refuse the peer's fresh
    ///   connection while its previous one was still in grace.
    private func handleCandidate(
        socket: ControlConnection, local: LocalHandshakeIdentity, admittedAddress: String?, lifetime: ListeningLifetime
    ) async {
        var admission = admittedAddress
        func releaseAdmission() {
            if let address = admission { candidateAdmission.release(address) }
            admission = nil
        }
        defer { releaseAdmission() }
        localIdentity = local
        // PROTOCOL §4.2: a connection arriving while the session is CONNECTED is refused before any
        // HELLO processing. While the slot holds only an *unauthenticated* pairing, the newcomer's
        // identity is exactly what decides whether it may take the slot (ADR-030 §3), so its HELLO
        // runs and `promote` decides.
        if authenticated {
            await rejectAsAlreadyActive(socket)
            return
        }

        let localWithTiebreak = local.with(connTiebreak: await arbiter.connTiebreak)
        // The HELLO exchange had no deadline. `waitUntilReady` bounds TCP and TLS, and the keepalive
        // that detects a silent peer starts only after promotion. So a peer that finished TLS and
        // then went silent — Wi-Fi lost with no FIN between the two, a frozen app, or any LAN host
        // holding the listener — parked this receive indefinitely. On the initiator side that parked
        // ReconnectController's attempt, whose 120 s budget counts only its delays, so the session
        // sat in RECONNECTING forever and never reached DISCONNECTED. PROTOCOL §1's 6 s silence rule
        // now applies here too. Cancelling the connection completes the pending receive, so the
        // handshake returns `.connectionClosed`. It bounds HELLO only — PROTOCOL §4.5's pairing wait
        // runs later, in the read loop, under its own 120 s deadline (ADR-030 §3). The watchdog is cancelled and
        // joined on every path; its result says whether it fired, even after a success.
        let deadlineNs = helloExchangeTimeoutNs
        let watchdog = Task<Bool, Never> {
            try? await Task.sleep(nanoseconds: deadlineNs)
            guard !Task.isCancelled else { return false }
            socket.close()
            return true
        }
        var outcome: HandshakeOutcome
        do {
            outcome =
                socket.isInitiator
                ? try await ControlHandshake.performAsInitiator(
                    socket: socket, localPeerId: localPeerId, seqCounter: seqCounter,
                    monotonicNowUs: monotonicNowUs, local: localWithTiebreak, trustedPeers: trustedPeers)
                : try await ControlHandshake.performAsAcceptor(
                    socket: socket, localPeerId: localPeerId, seqCounter: seqCounter,
                    monotonicNowUs: monotonicNowUs, local: localWithTiebreak, trustedPeers: trustedPeers)
        } catch {
            watchdog.cancel()
            _ = await watchdog.value
            socket.close()
            return
        }
        watchdog.cancel()
        if await watchdog.value { outcome = .connectionClosed }
        releaseAdmission() // the `HELLO` stage is over

        switch outcome {
        case .success:
            let candidate = DuplicateConnectionArbiter.Candidate(socket: socket, outcome: outcome)
            // ADR-030 §2 (the lifetime's owner) and Amendment A2 (an unknown identity while a trusted
            // peer is stored needs the user's explicit pairing mode), both before the candidate may
            // take part in duplicate resolution at all.
            if isExpectedPeer(candidate), permitsPairing(candidate, pairingIdentity: activeIsPairing ? activeIdentity : nil) {
                await resolveCandidate(candidate, lifetime: lifetime)
            } else {
                refuseQuietly(socket, code: errorCodeUntrustedPeer)
            }
        case .rejected(let code):
            // ADR-012 Amendment A3: who asked decides what a refusal means. This phone's own dial
            // being refused is the user's attempt failing — surfaced as before, and it ends PAIRING.
            // A connection that merely reached this phone is something any host on the Wi-Fi can
            // cause as often as it likes, in any state (during a pairing, ADR-030 Amendment A1's
            // case, included): it is refused and reported as unsolicited, which never moves the
            // session and is alerted at most once per class per discovery session.
            if socket.isInitiator {
                await refuse(socket, code: code)
            } else {
                refuseUnsolicited(socket, code: code)
            }
        case .connectionClosed:
            socket.close()
        }
    }

    /// A handshake refusal of a connection that **reached** this phone (ADR-012 Amendment A3): the
    /// peer is told why and the connection closed and counted, and it is reported as unsolicited —
    /// which never moves the session and is alerted at most once per class per discovery session.
    private func refuseUnsolicited(_ socket: ControlConnection, code: String) {
        refusedCandidates += 1
        let error = ControlMessages.error(
            localPeerId: localPeerId, sessionId: SessionId("n/a"), seq: seqCounter.nextSeq(),
            sentAtMonoUs: monotonicNowUs(), code: code, message: "handshake refused", fatal: true)
        Task {
            try? await socket.writeFrame(error)
            socket.close()
        }
        emit(.unsolicitedHandshakeRefused(code: code))
    }

    /// ADR-030 Amendment A2: may `candidate` be offered the six digits? Only an identity with **no**
    /// stored pin is ever asked — a trusted peer is not pairing, and a `pin_mismatch` never reached
    /// here — and the answer is yes when no trusted peer is stored (a first meeting, unchanged) or
    /// the user's explicit pairing mode is open. `pairingIdentity` is the identity whose pairing
    /// already holds the slot: its own duplicate connection is resolved as a duplicate, never refused
    /// here, however long that pairing outlives the window that admitted it.
    private func permitsPairing(
        _ candidate: DuplicateConnectionArbiter.Candidate, pairingIdentity: DuplicateConnectionArbiter.Key?
    ) -> Bool {
        guard case .success(_, _, _, _, _, .pairingRequired) = candidate.outcome else { return true }
        return permitsPairing(candidate, pairingRequired: true, pairingIdentity: pairingIdentity)
    }

    /// The same rule, for a pin verdict `promote` re-proved rather than the handshake's.
    private func permitsPairing(
        _ candidate: DuplicateConnectionArbiter.Candidate,
        pairingRequired: Bool,
        pairingIdentity: DuplicateConnectionArbiter.Key?
    ) -> Bool {
        guard pairingRequired else { return true }
        if let pairingIdentity, candidate.key == pairingIdentity { return true }
        return PairingPermission.permitsPairing(
            trustedPeerStored: !trustedPeers.all().isEmpty,
            pairingModeOpen: pairingMode.isOpen(nowUs: monotonicNowUs()))
    }

    /// The user's explicit "Pair a new phone" (ADR-030 Amendment A2): while a trusted peer is stored,
    /// this is what lets an unknown identity be offered the six digits, for at most one pairing and
    /// at most the pairing-mode window. Refused — false, nothing opened — when no listening lifetime
    /// is running, or when this lifetime already belongs to an authenticated peer (ADR-030 §2), which
    /// no pairing mode overrides. It never touches a stored pin.
    @discardableResult
    public func openPairingMode() -> Bool {
        guard listener != nil, !isShutDown, !authenticated, expectedPeer == nil else { return false }
        pairingMode.open(nowUs: monotonicNowUs())
        let deadline = pairingMode.deadlineUs
        publishPairingMode(true)
        pairingModeExpiryTask?.cancel()
        let windowNs = pairingModeWindowNs
        pairingModeExpiryTask = Task {
            try? await Task.sleep(nanoseconds: windowNs)
            guard !Task.isCancelled else { return }
            // A later re-open restarted the window; only the expiry it armed may close it.
            self.expirePairingMode(armedFor: deadline)
        }
        return true
    }

    /// The user cancelling pairing mode. An already admitted pairing finishes, or is rejected, on its
    /// own prompt.
    public func closePairingMode() { endPairingMode() }

    public func setOnPairingModeChanged(_ handler: @escaping @Sendable (Bool) -> Void) {
        onPairingModeChanged = handler
    }

    private func expirePairingMode(armedFor deadline: Int64?) {
        if pairingMode.deadlineUs == deadline { endPairingMode() }
    }

    private func endPairingMode() {
        pairingMode.close()
        pairingModeExpiryTask?.cancel()
        pairingModeExpiryTask = nil
        publishPairingMode(false)
    }

    private func publishPairingMode(_ open: Bool) {
        guard pairingModeOpen != open else { return }
        pairingModeOpen = open
        onPairingModeChanged?(open)
    }

    /// Tells the peer why before closing, then surfaces it. `pin_mismatch` in particular must reach
    /// the user as a security warning rather than vanishing into a reconnect loop (ADR-012), which
    /// is why this emits an event instead of only closing the connection. Since ADR-012 Amendment A3
    /// it is used for this phone's own dial only; a connection that reached this phone is refused by
    /// `refuseUnsolicited`.
    private func refuse(_ socket: ControlConnection, code: String) async {
        try? await socket.writeFrame(
            ControlMessages.error(
                localPeerId: localPeerId,
                sessionId: SessionId("n/a"),
                seq: seqCounter.nextSeq(),
                sentAtMonoUs: monotonicNowUs(),
                code: code,
                message: "handshake refused",
                fatal: true
            )
        )
        socket.close()
        emit(.handshakeRefused(code: code))
    }

    /// ADR-030 §2: once this listening lifetime has authenticated a peer, it belongs to that peer —
    /// same `peer_id`, same SPKI, and still trusted by its stored pin. Before that, any identity may
    /// proceed to duplicate resolution and the pin decision, exactly as a first meeting always has.
    private func isExpectedPeer(_ candidate: DuplicateConnectionArbiter.Candidate) -> Bool {
        guard let expected = expectedPeer else { return true }
        guard case .success(_, _, _, _, _, .trusted) = candidate.outcome else { return false }
        return candidate.key == expected
    }

    private func resolveCandidate(_ candidate: DuplicateConnectionArbiter.Candidate, lifetime: ListeningLifetime) async {
        switch await arbiter.register(candidate) {
        case .awaitingRival(let registered, let displaced):
            // SEC-003: a newer candidate from the same identity displaces an older one, which is
            // closed here rather than left open with nobody holding it.
            if let displaced { closeLoser(displaced) }
            try? await Task.sleep(nanoseconds: DuplicateConnectionArbiter.gracePeriodNs)
            if let lone = await arbiter.finalizeIfStillLone(registered) {
                await promote(lone, lifetime: lifetime)
            }
        case .survivor(let winner, let loser):
            if let loser { closeLoser(loser) }
            await promote(winner, lifetime: lifetime)
        case .tieRetry(_, let toClose):
            // Both sockets in the tie, not just this one: the rival's would otherwise be left open.
            toClose.forEach { $0.socket.close() }
        case .refused:
            refusedCandidates += 1
            await rejectAsAlreadyActive(candidate.socket)
        }
    }

    /// Refuses an *admission* (ADR-030), as opposed to a handshake: the connection is told why and
    /// closed, and counted — but no `ControlEvent` is raised for one that reached us, because a host
    /// on the Wi-Fi must not be able to put a security alert on the rider's screen, or move the
    /// session FSM, as often as it likes. Our **own** dial being refused is the user's attempt
    /// failing, and that is surfaced like any other refused handshake.
    private func refuseQuietly(_ socket: ControlConnection, code: String) {
        refusedCandidates += 1
        let error = ControlMessages.error(
            localPeerId: localPeerId, sessionId: SessionId("n/a"), seq: seqCounter.nextSeq(),
            sentAtMonoUs: monotonicNowUs(), code: code, message: "connection refused", fatal: true)
        Task {
            try? await socket.writeFrame(error)
            socket.close()
        }
        if socket.isInitiator { emit(.handshakeRefused(code: code)) }
    }

    private func rejectAsAlreadyActive(_ socket: ControlConnection) async {
        try? await socket.writeFrame(
            ControlMessages.error(
                localPeerId: localPeerId,
                sessionId: SessionId("n/a"),
                seq: 1,
                sentAtMonoUs: monotonicNowUs(),
                code: errorCodeSessionAlreadyActive,
                message: "a control session is already active",
                fatal: true
            )
        )
        socket.close()
    }

    private func closeLoser(_ candidate: DuplicateConnectionArbiter.Candidate) {
        guard case .success(_, _, let sessionId, _, _, _) = candidate.outcome else { return }
        Task {
            try? await candidate.socket.writeFrame(
                ControlMessages.bye(localPeerId: self.localPeerId, sessionId: sessionId, seq: self.seqCounter.nextSeq(), sentAtMonoUs: self.monotonicNowUs(), reason: byeReasonDuplicateConnection)
            )
            candidate.socket.close()
        }
        // ARCHITECTURE §3 rule 6: not a fault, not a state transition, must not touch reconnect_count.
        emit(.duplicateConnectionClosed)
    }

    /// What `promote` decided about one surviving candidate (ADR-030 §3).
    private enum Admission {
        case taken
        /// The slot held an unauthenticated pairing; the trusted newcomer took it.
        case preempted(ControlConnection)
        case duplicate
        case alreadyActive
        case untrusted
        case rateLimited
        /// The stored pin was replaced since the handshake read it: refused as the handshake would have been.
        case pinRefused(String)
    }

    /// Makes `candidate` the session in `lifetime` — the listening lifetime it was accepted or dialled in, never
    /// whichever happens to be current now.
    ///
    /// STATUS §4 problem 167 (ADR-031 Amendment A1): ADR-031 §1 re-proved End Session's latch once, at entry,
    /// and `retireAuthority()` runs concurrently with this actor — so authority retired mid-promotion still met
    /// a pairing prompt, `peerTrusted`, the read and keepalive loops and an activation published after it, and
    /// a promotion begun in an ended lifetime could take its successor's slot. Now every step that creates
    /// something the session owns runs inside `ListeningLifetime.ifLive` on the captured `lifetime`, which
    /// `retireAuthority()` retires first: such a step either completes before End Session — and `beginShutdown`,
    /// running on this actor after it, cancels what it created — or never runs.
    private func promote(_ candidate: DuplicateConnectionArbiter.Candidate, lifetime: ListeningLifetime) async {
        guard case .success(let remotePeerId, _, let sessionId, let leaderPeerId, let peerSpki, let handshakePin) =
            candidate.outcome else { return }
        if let suspension = lifecycleSuspension { await suspension(.promotionEntered) }
        // ADR-031 §1: End Session latches the lifetime from the main actor before this actor hears of it — the
        // lifetime this candidate belongs to, not the one current now (Amendment A1).
        guard !lifetime.isRetired, !authenticatedRecordBox.isLatched else {
            candidate.socket.close()
            return
        }
        let identity = candidate.key
        // Decided and applied with no suspension in between: this actor is re-entrant across `await`,
        // and nothing below suspends before a trusted connection reaches `activateAuthenticatedSession`.
        //
        // The pin verdict that applies **now** (ADR-012 Amendments A1, A4 and A10; STATUS §4 problem 126,
        // SEC-007). The handshake read it during `HELLO`, and duplicate resolution's grace period has passed
        // since; a *Forget peer* that landed in between must win. So a `.trusted` verdict is asked again
        // (`PeerTrust.recheck`): still pinned is `.trusted`; a pin since forgotten makes this an unknown
        // identity (`.pairingRequired`), admitted to the six digits only where ADR-030 Amendment A2 would
        // admit any unknown identity and refused `untrusted_peer` otherwise; a pin since *replaced* is
        // refused `pin_mismatch`, never re-paired (ADR-012). `forgetTrustedPeer` is isolated to this actor,
        // so a forget is either before this read or after the activation — which only a live session can
        // contain, and the coordinator refuses to forget a live session's peer, across the hop to this actor
        // too, because the write needs a `ForgetPeerAdmission` that a session start has not spent
        // (ADR-012 Amendment A2). This one verdict decides both admission and what the promoted connection
        // does, so the two cannot disagree. Mirrors Android's `CandidateGate.currentPinDecision`.
        let pinDecision: PinDecision
        if case .trusted = handshakePin {
            pinDecision = PeerTrust.recheck(
                storedPin: trustedPeers.byPeerId(remotePeerId)?.identitySpkiSha256, presentedSpki: peerSpki)
        } else {
            pinDecision = handshakePin
        }
        var pairingRequired = false
        if case .pairingRequired = pinDecision { pairingRequired = true }
        let admission: Admission
        if lifetimeRevoked {
            // SEC-007: nothing more is promoted in a lifetime whose owner the user forgot.
            admission = .untrusted
        } else if case .refused(let code) = pinDecision {
            admission = .pinRefused(code)
        } else if let expected = expectedPeer, expected != identity || pairingRequired {
            // The lifetime was pinned while this candidate sat in its grace period — or is pinned to this very
            // identity, which then must still hold its stored pin (ADR-030 §2).
            admission = .untrusted
        } else if let active = activeSocket {
            if activeIdentity == identity {
                // The same identity already holds the slot — authenticated or pairing: a duplicate
                // (PROTOCOL §4.2).
                admission = .duplicate
            } else if activeIsPairing, !pairingRequired {
                // SEC-002: the slot holds a pairing nobody has confirmed. A peer whose stored pin
                // matched takes it — a stranger's six digits must never lock the real peer out.
                admission = .preempted(active)
            } else {
                // An authenticated session is never displaced; a second unknown identity waits.
                admission = .alreadyActive
            }
        } else if !permitsPairing(candidate, pairingRequired: pairingRequired, pairingIdentity: nil) {
            // ADR-030 Amendment A2, re-proved here because the pairing mode can close during this
            // candidate's grace period. Before the rate limit: a refusal is not an attempt.
            admission = .untrusted
        } else if pairingRequired, !pairingLimiter.tryBegin(address: candidate.socket.remoteHost, nowUs: monotonicNowUs()) {
            admission = .rateLimited
        } else {
            admission = .taken
        }
        switch admission {
        case .taken:
            break
        case .preempted(let victim):
            retirePreemptedPairing(victim)
        case .duplicate:
            closeLoser(candidate)
            return
        case .alreadyActive:
            refusedCandidates += 1
            await rejectAsAlreadyActive(candidate.socket)
            return
        case .untrusted:
            refuseQuietly(candidate.socket, code: errorCodeUntrustedPeer)
            return
        case .rateLimited:
            refuseQuietly(candidate.socket, code: errorCodePairingRateLimited)
            return
        case .pinRefused(let code):
            // Exactly as a handshake refusal: this phone's own dial failing is surfaced; a connection that
            // reached this phone is reported as unsolicited (ADR-012 Amendment A3), `pin_mismatch` its own class.
            if candidate.socket.isInitiator {
                refuseQuietly(candidate.socket, code: code)
            } else {
                refuseUnsolicited(candidate.socket, code: code)
            }
            return
        }
        // The slot is written only while the candidate's lifetime is live, atomically with `retireAuthority()`:
        // End Session either finds this slot (and `beginShutdown` closes it) or the candidate is closed here.
        let tookSlot: Void? = lifetime.ifLive {
            activeSocket = candidate.socket
            // Ends any ladder in progress, not merely its budget (STATUS §4 problem 125). This promotion
            // may be the peer's inbound dial, which reconnects the session without this side's ladder
            // ever succeeding; a bare reset() left that ladder dialling inside the live session with a
            // fresh 120 s, after which it reported `.disconnected` into a connected session and left the
            // next link loss with no budget at all. Synchronous and adjacent to the ownership change —
            // no `await` between them — so a pending exhaustion is ordered against it
            // (`commitReconnectExhaustion`).
            //
            // It does **not** refill the budget: promotion is not authentication, and a slot taken by a
            // pairing nobody confirms must not refill the ladder (SEC-002, CLAUDE.md rule 30). The refill is
            // `activateAuthenticatedSession`'s `reset()`.
            reconnectController.connectionPromoted(refillBudget: false)
            activeIdentity = identity
            activeIsPairing = pairingRequired
            activeSessionId = sessionId
            endedDeliberately = false
        }
        guard tookSlot != nil else {
            candidate.socket.close()
            return
        }
        lifecycleProbe?(.promotionDecided)
        let isLeader = leaderPeerId.value == localPeerId.value
        let prepared: Void? = lifetime.ifLive {
            clockTracker.reset()
            authenticatedRecordBox.clear()
            lastPongAtMonoUs = monotonicNowUs()
            pingLedger.clear()
            keepaliveWriteInFlight = false
            preAuthBudget = PreAuthenticationFrameBudget()
            pendingActivation = PendingActivation(
                socket: candidate.socket, remotePeerId: remotePeerId, sessionId: sessionId, isLocalLeader: isLeader,
                identity: identity, lifetime: lifetime)
            updateDiagnostics {
                $0.transportLabel = self.channel.transportLabel
                // Deliberately `.connecting`, not `.connected`: the socket is up and the peer is
                // identified, but nothing has authenticated it yet. Only
                // `activateAuthenticatedSession` may claim `.connected`.
                $0.controlState = .connecting
                $0.remotePeerId = remotePeerId.description
                $0.isLocalLeader = isLeader
                $0.peerIdentityPrefix = peerSpki.description
                $0.negotiatedProtocol = candidate.socket.security?.negotiatedProtocolDescription
            }
        }
        // Retired since the slot was taken: End Session read `activeSocket` and is closing it.
        guard prepared != nil else { return }

        if pairingRequired {
            // PROTOCOL §4.5: pairing runs only on the surviving connection, so this is decided here —
            // after duplicate resolution — and never in the handshake itself. That is what guarantees
            // exactly one six-digit code is ever displayed, even on a simultaneous first meeting.
            //
            // The exchange is armed *before* the read loop starts, so a PAIR_REQUEST that arrives
            // immediately cannot be dropped for want of an exchange to hand it to.
            let begun = await beginPairing(
                socket: candidate.socket, remotePeerId: remotePeerId, peerSpki: peerSpki, lifetime: lifetime)
            if let suspension = lifecycleSuspension { await suspension(.pairingBegun) }
            guard begun else { return }
        }

        // The read loop and keepalive belong to the **transport**: PROTOCOL §4.5's pairing frames
        // arrive on this same connection, and a link that dies mid-pairing still has to be noticed.
        // Everything that presumes an authenticated peer — the ARCHITECTURE §7.1 clock burst —
        // waits for the trust gate instead. Inside the fence, and re-proved there after `beginPairing`'s
        // suspension: End Session may have run on this actor while it waited (STATUS §4 problem 167).
        lifetime.ifLive {
            // `beginPairing` fails closed when the exporter is unavailable, and that closes the connection;
            // a link loss or a revocation since the decision has ended it too. Nothing to run loops over.
            guard activeSocket === candidate.socket else { return }
            lifecycleProbe?(.promotionRegistering)
            startTransportLoops(socket: candidate.socket, sessionId: sessionId)
            if !pairingRequired {
                // `.trusted`, re-proved above with no suspension since.
                emit(.peerTrusted(remotePeerId: remotePeerId))
                activateAuthenticatedSession()
            }
        }
    }

    /// The read loop and keepalive belong to the **transport**: PROTOCOL §4.5's pairing frames arrive on
    /// this same connection, and a link that dies mid-pairing still has to be noticed. Everything that
    /// presumes an authenticated peer — the ARCHITECTURE §7.1 clock burst — waits for the trust gate
    /// instead.
    private func startTransportLoops(socket: ControlConnection, sessionId: SessionId) {
        readLoopTask = Task { await self.readLoop(socket: socket, sessionId: sessionId) }
        keepaliveTask = Task { await self.keepaliveLoop(socket: socket) }
    }

    /// The *Forget peer* action's one write path (ADR-012 Amendment A1, STATUS §4 problem 126).
    ///
    /// Removes `peerId`'s pin, and only that record, from the store this manager checks. Isolated to
    /// this actor, so it is serialised with the trusted half of `promote`: a connection whose `HELLO`
    /// exchange read the pin before this call cannot pass the trust gate on it afterwards. A dial that
    /// starts later reads the store afresh in its own handshake and is offered PROTOCOL §4.5's code.
    ///
    /// It deliberately does **not** end a connection that is already authenticated: ending a live
    /// session has exactly one owner (ADR-026), so the coordinator refuses to forget outside `.idle`
    /// (`ForgetPeerPolicy`) rather than this growing a second teardown path.
    ///
    /// The coordinator's policy read happens on the main actor, before the hop to this actor, so the
    /// write also needs `admission` (ADR-012 Amendment A2): it runs only if no session has begun since
    /// the forget was admitted in `.idle`. Returns nil, with nothing changed, when one has.
    ///
    /// Otherwise returns the store's `ForgetOutcome` (SEC-007, ADR-012 Amendments A4 and A10): the pin
    /// leaves what this process trusts first and unconditionally, and `.notPersisted` says storage did
    /// not follow — the peer is untrusted now but may be trusted again after a restart, and the caller
    /// must say so rather than report success; calling this again retries the write.
    public func forgetTrustedPeer(_ peerId: PeerId, admittedBy admission: ForgetPeerAdmission) -> ForgetOutcome? {
        var outcome: ForgetOutcome?
        _ = admission.perform { outcome = trustedPeers.forget(peerId) }
        return outcome
    }

    /// Ends the unauthenticated pairing a trusted peer has just displaced (ADR-030 §3). Silently, as
    /// far as the session FSM is concerned: no `.pairingFailed`, because the session is not leaving
    /// `PAIRING` for `DISCOVERING` — it is about to pass the trust gate through `.peerTrusted`. The
    /// displaced connection is told why and closed; its read loop then ends on a connection that is
    /// no longer the active one, which `endConnection` ignores.
    private func retirePreemptedPairing(_ victim: ControlConnection) {
        pairing = nil
        updatePairingPrompt(nil)
        pairingDeadlineTask?.cancel()
        pendingActivation = nil
        keepaliveTask?.cancel()
        readLoopTask?.cancel()
        refusedCandidates += 1
        let error = ControlMessages.error(
            localPeerId: localPeerId, sessionId: SessionId("n/a"), seq: seqCounter.nextSeq(),
            sentAtMonoUs: monotonicNowUs(), code: errorCodeSessionAlreadyActive,
            message: "a trusted peer took the session", fatal: true)
        Task {
            try? await victim.writeFrame(error)
            victim.close()
        }
    }

    /// The one place a connection becomes an authenticated RideLink session, and therefore the one
    /// place `ControlEvent.connected` is emitted.
    ///
    /// Reached by exactly two routes: the stored SPKI pin matched (`.peerTrusted`), or both users
    /// confirmed the six digits and the pin was written (`.pairingSucceeded`). There is no third
    /// route, and in particular a completed TLS handshake is not one.
    ///
    /// It activates the connection that is **already open** — no second dial, no second handshake,
    /// no second exporter.
    private func activateAuthenticatedSession() {
        guard let pending = pendingActivation else { return }
        // STATUS §4 problem 167: the whole activation — the record, `.connected` and the clock loop — runs
        // inside the fence of the lifetime the promotion belonged to, so End Session either retires the session
        // this creates (announcing it once, after `.connected`) or this never runs. Re-entrant from `promote`.
        pending.lifetime.ifLive { activate(pending) }
    }

    private func activate(_ pending: PendingActivation) {
        guard activeSocket === pending.socket else { return }
        pendingActivation = nil
        // ADR-023 §3: a fresh, strictly-increasing generation per activation — including a
        // reconnect's re-authentication of the *same* wire session_id. Anything scoped to a bulk
        // transfer (its token, its listener) is scoped to this number, never to session_id, so a
        // reconnect can never let a stale transfer's token or completion apply to the new one.
        authenticationGeneration += 1
        // ADR-024 Amendment A7: the generation is bound to **this connection**, here, once. Every
        // frame read off it is authorised by this record for as long as that frame exists. ADR-031 §1:
        // and never after End Session has latched the lifetime — an activation that loses that race emits
        // nothing, and the shutdown already under way closes its connection.
        guard authenticatedRecordBox.install(
            AuthenticatedConnection(connection: pending.socket, generation: authenticationGeneration))
        else { return }
        lifecycleProbe?(.activationInstalled)
        // ADR-030 §2: the first peer to pass the trust gate owns this listening lifetime, and only a
        // real authentication refills the reconnect budget (SEC-002).
        if expectedPeer == nil { expectedPeer = pending.identity }
        activeIsPairing = false
        // The lifetime now belongs to this peer, so an explicit pairing mode has nothing left to admit.
        endPairingMode()
        // Synchronous: the controller is a lock, not an actor (STATUS §4 problem 125), and `promote` already
        // ended any run (`connectionPromoted(refillBudget: false)`), so there is no run for this to race.
        reconnectController.reset()
        updateDiagnostics { $0.controlState = .connected }
        emit(.connected(
            remotePeerId: pending.remotePeerId,
            sessionId: pending.sessionId,
            isLocalLeader: pending.isLocalLeader,
            authGeneration: authenticationGeneration))
        clockSyncTask = Task { await self.clockSyncLoop(socket: pending.socket) }
    }

    /// ADR-023's session-generation guard, exposed for `TransferManager`: strictly increases on
    /// every `activateAuthenticatedSession`, including a reconnect that re-authenticates the same
    /// wire `session_id`. Never decreases and never resets — a bulk token or an in-flight transfer
    /// state tagged with a past value is permanently stale.
    public var currentAuthGeneration: Int64 { authenticationGeneration }

    /// The current peer's pinned identity, or nil before/without authentication (ADR-012, ADR-023 §4).
    public var currentPeerSpki: SpkiHash? {
        authenticated ? activeSocket?.security?.peerIdentitySpkiSha256 : nil
    }

    /// The current peer's control-connection host address — reused to dial the bulk connection
    /// (ADR-023).
    public var currentPeerHost: String? {
        authenticated ? activeSocket?.remoteHost : nil
    }

    // MARK: - PROTOCOL §4.5 pairing

    private func updatePairingPrompt(_ prompt: PairingPrompt?) {
        pairingPrompt = prompt
        onPairingPromptChanged?(prompt)
    }

    public func setOnPairingPromptChanged(_ handler: @escaping @Sendable (PairingPrompt?) -> Void) {
        onPairingPromptChanged = handler
    }

    /// Starts PROTOCOL §4.5 pairing on the surviving connection. The six digits come from the TLS
    /// exporter for **this** handshake (§4.5.1), which is what makes the comparison a real
    /// channel-binding check rather than decoration.
    ///
    /// - Returns: whether the pairing is under way on `socket` — false when it failed closed (the connection is
    ///   then closed) or `lifetime` had already ended (STATUS §4 problem 167: no prompt, no `pairingRequired`
    ///   and no deadline for a lifetime End Session retired; End Session is closing the connection).
    private func beginPairing(
        socket: ControlConnection, remotePeerId: PeerId, peerSpki: SpkiHash, lifetime: ListeningLifetime
    ) async -> Bool {
        let exchange = PairingExchange(
            remotePeerId: remotePeerId,
            peerIdentitySpkiSha256: peerSpki,
            isInitiator: socket.isInitiator,
            trustedPeers: trustedPeers,
            nowEpochSeconds: nowEpochSeconds
        )
        let derivedSas6 = socket.security?.deriveSas6()
        // Published only while the lifetime is live, atomically with `retireAuthority()`; the one write
        // (`PAIR_REQUEST`) stays outside, because End Session never waits on the network.
        let begun: (step: PairingExchange.Step, published: Bool)? = lifetime.ifLive {
            pairing = exchange
            let step = exchange.begin(derivedSas6: derivedSas6)
            if case .failed = step { return (step, false) }
            guard let sas6 = exchange.sas6 else { return (step, false) }
            updatePairingPrompt(PairingPrompt(sas6: sas6, remotePeerId: remotePeerId, peerDisplayName: exchange.peerDisplayName))
            emit(.pairingRequired(remotePeerId: remotePeerId))
            armPairingDeadline(socket: socket, exchange: exchange)
            return (step, true)
        }
        guard let begun else { return false }
        switch begun.step {
        case .failed(let code):
            await failPairing(socket: socket, code: code)
            return false
        default:
            // Unchanged from before the fence: no six digits means nothing to show and nothing to send.
            guard begun.published else { return true }
            if socket.isInitiator, let local = localIdentity {
                try? await socket.writeFrame(
                    ControlMessages.pairRequest(
                        localPeerId: localPeerId,
                        sessionId: activeSessionId,
                        seq: seqCounter.nextSeq(),
                        sentAtMonoUs: monotonicNowUs(),
                        displayName: local.displayName,
                        platform: local.platform,
                        identitySpkiSha256: local.identitySpkiSha256
                    )
                )
            }
            return true
        }
    }

    /// PROTOCOL §4.5's pre-authentication deadline (ADR-030 §3, replacing v1's "no pairing
    /// timeout"). A pairing that neither user answers within `pairingDeadlineNs` fails exactly as a
    /// rejected one does — the peer is told `pairing_rejected`, nothing is persisted, the connection
    /// ends deliberately — so an unattended prompt cannot hold the one session slot for ever. Guarded
    /// by the exchange's identity, so a deadline armed for an exchange that has since settled, been
    /// displaced or been replaced does nothing.
    private func armPairingDeadline(socket: ControlConnection, exchange: PairingExchange) {
        pairingDeadlineTask?.cancel()
        let deadlineNs = pairingDeadlineNs
        // Actor-isolated (it captures `self`, not a weak reference), so the non-`Sendable` exchange
        // never leaves this actor; it is held for at most the deadline.
        pairingDeadlineTask = Task {
            try? await Task.sleep(nanoseconds: deadlineNs)
            guard !Task.isCancelled else { return }
            await self.expirePairing(socket: socket, exchange: exchange)
        }
    }

    private func expirePairing(socket: ControlConnection, exchange: PairingExchange) async {
        guard pairing === exchange, activeSocket === socket, !authenticated else { return }
        await failPairing(socket: socket, code: errorCodePairingRejected)
    }

    /// The user's answer on **this** device. Both users must confirm before any pin is written —
    /// one screen's "yes" is only half of the check PROTOCOL §4.5 describes.
    public func confirmPairing(accepted: Bool) async {
        guard let exchange = pairing, let socket = activeSocket else { return }
        await applyPairingStep(socket: socket, exchange: exchange, step: exchange.onLocalDecision(accepted: accepted))
    }

    private func applyPairingStep(socket: ControlConnection, exchange: PairingExchange, step: PairingExchange.Step) async {
        switch step {
        case .wait:
            break
        case .sendPairConfirm:
            try? await socket.writeFrame(
                ControlMessages.pairConfirm(
                    localPeerId: localPeerId, sessionId: activeSessionId,
                    seq: seqCounter.nextSeq(), sentAtMonoUs: monotonicNowUs(), accepted: true))
        case .sendPairResultAccepted:
            if let local = localIdentity {
                try? await socket.writeFrame(
                    ControlMessages.pairResult(
                        localPeerId: localPeerId, sessionId: activeSessionId,
                        seq: seqCounter.nextSeq(), sentAtMonoUs: monotonicNowUs(),
                        accepted: true, identitySpkiSha256: local.identitySpkiSha256))
            }
            // The pin is already written. The write above suspended this actor, so End Session — and a whole
            // successor promotion — may have run inside it; `succeedPairing` proves its own ownership.
            if let suspension = lifecycleSuspension { await suspension(.pairingResultWritten) }
            if let peer = exchange.completedPeer() { succeedPairing(socket: socket, exchange: exchange, peer: peer) }
        case .succeeded(let peer):
            succeedPairing(socket: socket, exchange: exchange, peer: peer)
        case .failed(let code):
            await failPairing(socket: socket, code: code)
        }
    }

    /// Both users confirmed and `PairingExchange` has written the pin exactly once. Only now does
    /// the surviving connection become authenticated — `.pairingSucceeded` first (which carries the
    /// session into `CONNECTING`), then `.connected` (`CONNECTING -> CONNECTED`), over the same socket.
    ///
    /// ADR-031 Amendment A2: a completion belongs to **its own** exchange, connection, pending activation and
    /// listening lifetime, and settles nothing else. The pin is already written by the time this runs — a
    /// mutually confirmed pairing persists even if End Session raced it — but the shared state a completion
    /// resets and the activation it performs are the *current* session's, and an acceptor's completion reaches
    /// here only after its `PAIR_RESULT` write has suspended this actor. Without the proof, a completion whose
    /// session had ended cleared a successor's prompt and pairing mode and activated the successor's
    /// **unconfirmed** pairing.
    private func succeedPairing(socket: ControlConnection, exchange: PairingExchange, peer: TrustedPeer) {
        ifPairingOwned(socket: socket, exchange: exchange) { pending in
            pairing = nil
            pairingDeadlineTask?.cancel()
            endPairingMode() // one explicit action admits one pairing (ADR-030 Amendment A2)
            updatePairingPrompt(nil) // the six digits stop meaning anything the moment this settles
            emit(.pairingSucceeded(peer: peer))
            activate(pending) // already inside the promotion's lifetime fence
        }
    }

    /// Runs `settle` only while `socket`'s promotion still owns the pairing: its pending activation is the live
    /// one, its connection is the active one, `exchange` (when given) is the live exchange, and the listening
    /// lifetime the promotion belonged to has not been retired — all proved inside that lifetime's fence, so End
    /// Session either runs after `settle` (and retires what it produced) or `settle` never runs.
    @discardableResult
    private func ifPairingOwned<T>(
        socket: ControlConnection, exchange: PairingExchange?, _ settle: (PendingActivation) -> T
    ) -> T? {
        guard let pending = pendingActivation, pending.socket === socket else { return nil }
        let settled: T?? = pending.lifetime.ifLive {
            let owned = pendingActivation?.socket === socket
                && pendingActivation?.lifetime === pending.lifetime
                && activeSocket === socket
                && (exchange.map { pairing === $0 } ?? true)
            return owned ? settle(pending) : nil
        }
        return settled.flatMap { $0 }
    }

    /// PROTOCOL §4.5: "on failure, close the connection." A half-paired session is not a state
    /// worth having — the peer is still untrusted, so nothing may be done over it, and no pin was
    /// written.
    ///
    /// The peer is told why, and then the connection is ended as a **deliberate** close
    /// (`.userEnded`): a pairing someone refused must never come back as an automatic reconnect
    /// that silently re-asks.
    ///
    /// ADR-031 Amendment A2: the shared state is reset — and `.pairingFailed` announced — only while `socket`'s own
    /// promotion still owns the pairing, mirroring Android, where a local decision is applied after a hop. Every
    /// caller here reaches it with no suspension since its own check, so on this platform the proof is a mirror,
    /// not a repair; the `ERROR` and the close still go to the connection the failure belongs to.
    private func failPairing(socket: ControlConnection, code: String) async {
        ifPairingOwned(socket: socket, exchange: nil) { _ in
            pairing = nil
            updatePairingPrompt(nil)
            pendingActivation = nil
            endPairingMode() // a failed, rejected or expired pairing spends the explicit action too
            emit(.pairingFailed(code: code))
        }
        try? await socket.writeFrame(
            ControlMessages.error(
                localPeerId: localPeerId, sessionId: activeSessionId, seq: seqCounter.nextSeq(),
                sentAtMonoUs: monotonicNowUs(), code: code, message: "pairing failed", fatal: true))
        await endConnection(socket, reason: .userEnded)
    }

    /// Pairing frames arrive on the same read loop as everything else. Every field is peer-chosen,
    /// so each is read through a non-trapping accessor and a malformed one ends the exchange rather
    /// than the process — the same rule the handshake follows.
    ///
    /// A pairing frame with no exchange in progress is dropped, not treated as an error: it is what
    /// a duplicated or late frame looks like after the exchange has already settled.
    private func handlePairingFrame(socket: ControlConnection, type: String, payload: [String: JSONValue]) async {
        guard let exchange = pairing else { return }
        let step: PairingExchange.Step
        switch type {
        case "PAIR_REQUEST":
            guard let spki = payload["identity_spki_sha256"]?.stringValue.flatMap(SpkiHash.parse) else {
                return await failPairing(socket: socket, code: errorCodeMalformedFrame)
            }
            step = exchange.onPairRequest(
                displayName: payload["display_name"]?.stringValue ?? "",
                advertisedSpki: spki)
            // The peer's name only becomes known here, and the prompt is already on screen by then
            // — refresh it rather than showing a blank name.
            if var prompt = pairingPrompt {
                prompt.peerDisplayName = exchange.peerDisplayName
                updatePairingPrompt(prompt)
            }
        case "PAIR_CONFIRM":
            guard let accepted = payload["sas6_accepted"]?.boolValue else {
                return await failPairing(socket: socket, code: errorCodeMalformedFrame)
            }
            step = exchange.onPairConfirm(accepted: accepted)
        default:
            guard let accepted = payload["accepted"]?.boolValue,
                  let spki = payload["identity_spki_sha256"]?.stringValue.flatMap(SpkiHash.parse)
            else {
                return await failPairing(socket: socket, code: errorCodeMalformedFrame)
            }
            step = exchange.onPairResult(accepted: accepted, advertisedSpki: spki)
        }
        await applyPairingStep(socket: socket, exchange: exchange, step: step)
    }

    /// The binding the surviving connection's read loop would capture for a frame arriving **now**,
    /// or nil when there is no connection at all.
    ///
    /// Internal, so `@testable import` reaches it and nothing else does, and it exists for one job
    /// that cannot be done any other way — the same standing this module already gives
    /// `writeRawFrame`. ADR-024 Amendment A7 is about a read-loop task that resumes *after* an
    /// authentication boundary, and nothing a test controls can park a task between
    /// `ControlConnection.readFrame()` returning and the `handleFrame` call that follows it.
    /// Capturing the binding here and handing it to `handleFrame` after the boundary **is** that
    /// park, expressed as two calls instead of one — and it is the same binding, produced by the
    /// same `ReadFrameBinding.of`, that the read loop itself would have held.
    func currentReadBinding() -> ReadFrameBinding? {
        guard let socket = activeSocket else { return nil }
        return ReadFrameBinding.of(authenticated: authenticatedConnection, connection: socket, sessionId: activeSessionId)
    }

    private func readLoop(socket: ControlConnection, sessionId: SessionId) async {
        while !Task.isCancelled {
            switch await socket.readFrame() {
            case .frame(let envelope, _):
                // ADR-024 Amendment A7: the frame is bound to the connection that authorised its
                // read **here**, before anything else can run. `handleFrame` is then given that
                // binding rather than re-deriving one, which is the whole of the amendment: the
                // `await` above is an actor re-entrancy point, so an authentication boundary can
                // land between the resume and the dispatch below.
                await handleFrame(
                    binding: ReadFrameBinding.of(
                        authenticated: authenticatedConnection, connection: socket, sessionId: sessionId),
                    envelope: envelope
                )
            case .malformed:
                // PROTOCOL §2: log and continue, framing itself is intact — but an unauthenticated
                // connection only gets so many (ADR-030 §4).
                if spendPreAuthBudget(socket) { return await closeOverBudget(socket) }
                continue
            case .frameTooLarge:
                try? await socket.writeFrame(
                    ControlMessages.error(localPeerId: localPeerId, sessionId: sessionId, seq: seqCounter.nextSeq(), sentAtMonoUs: monotonicNowUs(), code: errorCodeFrameTooLarge, message: "frame exceeds cap", fatal: true)
                )
                await endConnection(socket, reason: .network)
                return
            case .connectionClosed:
                if !endedDeliberately { await endConnection(socket, reason: .network) }
                return
            }
        }
    }

    func handleFrame(binding: ReadFrameBinding, envelope: Envelope) async {
        let socket = binding.connection
        let sessionId = binding.sessionId
        let payload = envelope.payload
        // Until the trust gate has passed, the only frames acted on are the ones an
        // *unauthenticated* connection is defined to carry: PROTOCOL §4.5's pairing exchange, §1's
        // keepalive, and §4.6's two ways of ending. Anything reserved for an authenticated peer is
        // dropped the same way an unknown type is (PROTOCOL §2 rule 2) — a peer that has completed
        // TLS but not RideLink authentication must not be able to reach it, and PING/PONG in
        // particular can never mark authentication complete.
        // ADR-024 Amendment A7: the question asked is "was **this** frame's own connection an
        // authenticated session when it was read", never "is *some* session authenticated now". A
        // frame read from a connection whose session has since ended is refused here rather than
        // silently acquiring the successor's authority.
        guard binding.generation != nil || Self.preAuthenticationFrameTypes.contains(envelope.type) else {
            // Counted rather than merely dropped when it is a voice frame: PROTOCOL §7.1's whole point
            // is that VOICE_* is inert before the trust gate, and "it never happened" and "it happened
            // and was refused" are different facts on a diagnostics screen.
            if envelope.type == AudioStateMessageTypes.audioState {
                await audioState.countPreAuthenticationDrop()
            }
            if VoiceMessageTypes.all.contains(envelope.type) {
                await voice.countPreAuthenticationDrop()
            }
            if ManifestMessageTypes.all.contains(envelope.type) {
                await manifest.countPreAuthenticationDrop()
            }
            if ResyncMessageTypes.all.contains(envelope.type) {
                await resync.countPreAuthenticationDrop()
            }
            if TransferMessageTypes.all.contains(envelope.type) {
                await transfer.countPreAuthenticationDrop()
            }
            if PlaybackMessageTypes.all.contains(envelope.type) || QueueMessageTypes.all.contains(envelope.type) {
                await playback.countPreAuthenticationDrop()
            }
            if spendPreAuthBudget(socket) { await closeOverBudget(socket) }
            return
        }
        // ADR-025 §4: the pre-authentication family is the one set of types allowed *past* the guard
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
        if Self.preAuthenticationFrameTypes.contains(envelope.type), socket !== activeSocket {
            retiredConnectionFrames += 1
            return
        }
        switch envelope.type {
        case "PING":
            guard let t1 = payload["t1_mono_us"]?.int64Value else { return }
            let t2 = monotonicNowUs()
            let t3 = monotonicNowUs()
            // A `PONG` that cannot be written is counted, and its connection is ended by the read loop
            // that is answering it — not here (STATUS §4 problem 171, which narrows problem 123's
            // iOS mirror). This handler runs *inside* that read loop, so a frame already received
            // behind the `PING` is read only after it returns. A peer that ends the session writes its
            // clock-burst `PING`s, then `BYE`, then closes without waiting (ADR-012 Amendment A6,
            // ADR-031): answering one of those `PING`s fails (`ENOTCONN`), and retiring the connection
            // here as `.network` pre-empted the `BYE` already waiting to be read, so a deliberate end
            // became a reconnect. On this platform the read cannot outlive the failed write — problem
            // 123 records that every way to fail an `NWConnection` send also ends its receive — so
            // the next read returns the `BYE` or fails, and the read loop ends the connection with the
            // reason it actually has. Android keeps problem 123's retirement, because a Conscrypt write
            // can fail while its reads stall. And if a read ever did stall here, the keepalive's 6 s
            // verdict still ends it.
            do {
                try await socket.writeFrame(ControlMessages.pong(localPeerId: localPeerId, sessionId: sessionId, seq: seqCounter.nextSeq(), sentAtMonoUs: monotonicNowUs(), t1MonoUs: t1, t2MonoUs: t2, t3MonoUs: t3))
            } catch {
                pongWriteFailures += 1
            }
        case "PONG":
            guard
                let t1 = payload["t1_mono_us"]?.int64Value,
                let t2 = payload["t2_mono_us"]?.int64Value,
                let t3 = payload["t3_mono_us"]?.int64Value
            else { return }
            let t4 = monotonicNowUs()
            // t2/t3 are peer-controlled; `ClockSync.Sample.rttUs`/`offsetUs` use plain (trapping)
            // Int64 arithmetic deliberately, so a genuine overflow is a loud crash during
            // development rather than a silently wrapped, wrong number reaching the estimator —
            // but that means an adversarial or badly broken peer picking extreme t2/t3 values
            // could **crash the app** by triggering that trap. Reject the sample here, using
            // overflow-*reporting* arithmetic, before it is ever constructed (this session's
            // brief §11) — the same way a malformed field is dropped above. ClockSync's own
            // algorithm and shared vectors are untouched.
            guard isPlausibleClockSample(t1: t1, t2: t2, t3: t3, t4: t4) else { return }
            // ADR-031 §3: liveness, the RTT window and a waiting clock sample all need an answer to a PING
            // this side sent on this connection within PROTOCOL §1's 6 s — consumed, so it counts once.
            guard pingLedger.match(t1: t1, nowUs: t4) else {
                refusedPongs += 1
                return
            }
            lastPongAtMonoUs = t4
            pingRequests.succeed(id: t1, with: ClockSync.Sample(t1MonoUs: t1, t2MonoUs: t2, t3MonoUs: t3, t4MonoUs: t4))
            let rttUs = (t4 - t1) - (t3 - t2)
            // Every *matched* PONG feeds the RTT window, keepalive ones included: ARCHITECTURE §7.2's
            // `4 x rtt_p95` wants all the history the link has produced, while the *offset* estimate
            // still only ever moves on a full §7.1 window.
            clockTracker.recordRtt(rttUs)
            updateDiagnostics { $0.rttMs = Double(rttUs) / 1000.0 }
        case "PAIR_REQUEST", "PAIR_CONFIRM", "PAIR_RESULT":
            await handlePairingFrame(socket: socket, type: envelope.type, payload: envelope.payload)
        // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §7.1).
        case AudioStateMessageTypes.audioState:
            // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §4.1).
            // ADR-025 §1: the generation comes from the binding captured at the read, never from
            // live state — every family below takes it as an argument for the same reason Phase 5
            // does. Nil is unreachable (none of these types is in the allowlist), and failing closed
            // rather than reaching for a live value is the invariant itself.
            guard let generation = binding.generation else { return }
            await audioState.deliver(payload: payload, generation: generation)
        case VoiceMessageTypes.offer, VoiceMessageTypes.answer, VoiceMessageTypes.ice, VoiceMessageTypes.state:
            guard let generation = binding.generation else { return }
            await voice.deliver(type: envelope.type, payload: envelope.payload, generation: generation)
        // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §8.1).
        case ManifestMessageTypes.request, ManifestMessageTypes.begin, ManifestMessageTypes.page,
            ManifestMessageTypes.end, ManifestMessageTypes.abort:
            guard let generation = binding.generation else { return }
            await manifest.deliver(type: envelope.type, payload: envelope.payload, generation: generation)
        // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §10).
        case ResyncMessageTypes.stateRequest, ResyncMessageTypes.stateSnapshot:
            guard let generation = binding.generation else { return }
            await resync.deliver(type: envelope.type, payload: envelope.payload, generation: generation)
        // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §8.2).
        case TransferMessageTypes.request, TransferMessageTypes.offer, TransferMessageTypes.progress,
            TransferMessageTypes.result, TransferMessageTypes.cancel:
            guard let generation = binding.generation else { return }
            await transfer.deliver(type: envelope.type, payload: envelope.payload, generation: generation)
        // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §5).
        case PlaybackMessageTypes.play, PlaybackMessageTypes.pause, PlaybackMessageTypes.resume,
            PlaybackMessageTypes.seek, PlaybackMessageTypes.next, PlaybackMessageTypes.previous,
            PlaybackMessageTypes.positionReport, PlaybackMessageTypes.playbackState:
            // The generation comes from the binding captured at the read, never from live state:
            // re-reading it here is exactly the ADR-024 Amendment A7 defect. Nil is unreachable —
            // every Phase 5 type is absent from `preAuthenticationFrameTypes`, so the guard above
            // has already returned — and failing closed rather than reaching for a live value is
            // the invariant itself.
            guard let generation = binding.generation else { return }
            await playback.deliverPlayback(type: envelope.type, payload: envelope.payload, generation: generation)
        // Reachable only past the guard above, so only for an authenticated peer (PROTOCOL §9).
        case QueueMessageTypes.add, QueueMessageTypes.remove, QueueMessageTypes.move, QueueMessageTypes.snapshot:
            guard let generation = binding.generation else { return }
            await playback.deliverQueue(type: envelope.type, payload: envelope.payload, generation: generation)
        case "BYE":
            await endConnection(socket, reason: .bye)
        case "ERROR":
            guard payload["fatal"]?.boolValue == true else { return }
            // A fatal ERROR during PROTOCOL §4.5 is the other user saying no — the peer's own
            // reject path sends exactly this. Surfacing it as a pairing failure (rather than a bare
            // link loss) is what lets the local user be told *why* their code vanished.
            if pairing != nil {
                await failPairing(socket: socket, code: Self.knownErrorCode(payload))
            } else {
                await endConnection(socket, reason: .bye)
            }
        default:
            break // PROTOCOL §2 rule 2: unknown types ignored, logged, not fatal
        }
    }

    /// ADR-030 §4 (SEC-002 step 3). After SEC-001 one undecodable frame costs a linear scan and is
    /// dropped with the connection kept, which is right for one bad frame and wrong for an endless
    /// stream of them from a host that also answers every `PING`. So an **unauthenticated** active
    /// connection may send `ConnectionAdmission.maxUnproductivePreAuthFrames` frames that achieve
    /// nothing (undecodable, or reserved for an authenticated session); the next ends it. An
    /// authenticated connection is the trusted peer and is unaffected, and a frame read from a
    /// connection that is no longer the active one costs nothing here because it holds nothing.
    private func spendPreAuthBudget(_ socket: ControlConnection) -> Bool {
        guard socket === activeSocket, authenticatedConnection?.connection !== socket else { return false }
        return preAuthBudget.spend()
    }

    private func closeOverBudget(_ socket: ControlConnection) async {
        if pairing != nil {
            await failPairing(socket: socket, code: errorCodeMalformedFrame)
            return
        }
        try? await socket.writeFrame(
            ControlMessages.error(
                localPeerId: localPeerId, sessionId: activeSessionId, seq: seqCounter.nextSeq(),
                sentAtMonoUs: monotonicNowUs(), code: errorCodeMalformedFrame,
                message: "too many unusable frames", fatal: true))
        await endConnection(socket, reason: .userEnded)
    }

    /// Ends `socket`'s connection if it is still the surviving one, and reports whether it did.
    ///
    /// `closeSocket: false` is SEC-007's revocation alone (Phase 4A N2, ADR-012 Amendment A6): every
    /// authority the connection held ends here exactly as below, but the connection stays open for the
    /// caller's bounded courtesy `BYE` (`ControlConnection.writeFinalFrameAndClose`), which closes it.
    /// From this return on, everything read from it fails the generation gate or `handleFrame`'s
    /// `socket !== activeSocket` check and is dropped unanswered.
    @discardableResult
    private func endConnection(_ socket: ControlConnection, reason: LinkLossReason, closeSocket: Bool = true) async -> Bool {
        guard activeSocket === socket else { return false }
        activeSocket = nil
        activeIdentity = nil
        activeIsPairing = false
        endedDeliberately = isShutDown || authenticatedRecordBox.isLatched || reason != .network
        // Captured **before** the record is cleared, and identity-checked against the connection that
        // is actually ending, so it is the generation this connection's own activation assigned and
        // not whatever happens to be authenticated (ADR-024 Amendment A7's rule, applied to the
        // boundary itself). Nil here means this connection never passed the trust gate, so it never
        // admitted a `VOICE_*` frame and there is no semantic work for its loss to own (STATUS §4
        // problem 60).
        //
        // ADR-031 §2: and retired, not merely dropped — every write made under it stops waiting on the peer.
        // The box hands the record to exactly one caller, which is what lets exactly one boundary be
        // announced when this races End Session (below).
        let retiredAuthGeneration = authenticatedRecordBox.clear().flatMap { $0.connection === socket ? $0.generation : nil }
        pendingActivation = nil
        // A six-digit code belongs to one live TLS session (PROTOCOL §4.5.1). The moment that
        // session ends the code means nothing, so it is dropped here too rather than left on a
        // screen for a connection that no longer exists.
        let endsAPairing = pairing != nil
        pairing = nil
        updatePairingPrompt(nil)
        // ADR-030 Amendment A2: one explicit action admits one pairing, however it ends — a link that
        // drops mid-pairing included, or a stranger could re-offer prompts for the rest of the window.
        if endsAPairing { endPairingMode() }
        keepaliveTask?.cancel()
        clockSyncTask?.cancel()
        if closeSocket { socket.close() }
        failAllPendingPings(with: ControlTransportError.notReady)
        pingLedger.clear()
        // ADR-031 §1: once End Session has begun, the boundary belongs to whichever of this and the latch
        // retired the authenticated record — never both, never neither. Here: announce only a record this
        // call retired itself.
        // On this platform End Session's first step (`retireAuthority`) runs on the main actor before this
        // actor hears of it, so the latch counts as "begun" too.
        if isShutDown || authenticatedRecordBox.isLatched, retiredAuthGeneration == nil { return true }

        switch reason {
        case .network:
            updateDiagnostics { $0.controlState = .reconnecting }
            emit(.linkLost(reason: reason, retiredAuthGeneration: retiredAuthGeneration))
        case .bye:
            updateDiagnostics { $0.controlState = .ended }
            emit(.linkLost(reason: reason, retiredAuthGeneration: retiredAuthGeneration))
        case .duplicateConnection, .userEnded:
            break
        }
        return true
    }

    private func keepaliveLoop(socket: ControlConnection) async {
        keepaliveLoopsStarted += 1
        liveKeepaliveLoops += 1
        defer { liveKeepaliveLoops -= 1 }
        while !Task.isCancelled {
            try? await Task.sleep(nanoseconds: Self.keepaliveIntervalNs)
            if Task.isCancelled { return }
            if monotonicNowUs() - lastPongAtMonoUs > Self.keepaliveLostThresholdUs {
                await endConnection(socket, reason: .network)
                return
            }
            // ADR-031 §3: one keepalive PING write at a time. The verdict above is judged on schedule
            // whatever the transport is doing, and a stalled transport holds one write, never a queue.
            guard !keepaliveWriteInFlight else { continue }
            _ = try? await sendPingAndAwait(socket: socket, timeoutMs: Self.pingTimeoutMs, keepalive: true)
        }
    }

    private func clockSyncLoop(socket: ControlConnection) async {
        clockSyncLoopsStarted += 1
        liveClockSyncLoops += 1
        defer { liveClockSyncLoops -= 1 }
        await runClockBurst(socket: socket) // ARCHITECTURE §7.1: 11 samples at CONNECTING
        while !Task.isCancelled {
            try? await Task.sleep(nanoseconds: Self.clockResyncIntervalNs)
            if Task.isCancelled { return }
            await runClockBurst(socket: socket) // ... and every 10s thereafter
        }
    }

    /// Issues the burst's pings **~50ms apart, without waiting for each one's PONG before sending
    /// the next** (CI-stabilization note). The previous, fully-sequential design (`await` each
    /// ping's full round trip — up to its 3s timeout — before sending the next) meant a single
    /// slow-but-not-lost PONG serialized the *entire* burst: N moderately delayed round trips add
    /// up, and one genuinely lost PONG cost the full 3s by itself. Pipelining bounds the burst's
    /// total duration by roughly `spacing × (count − 1) + the single slowest round trip`, not the
    /// *sum* of all of them — this is what let `testRepeatedClockBurstsAllCompleteQuickly` still
    /// occasionally miss its 2.5s deadline under real scheduling contention even after the
    /// orphan-timeout-task fix (GitHub Actions run 33033917411, and reproduced locally at roughly
    /// 1-in-10 runs on a loaded machine). `sendPingAndAwait`'s own registration-before-write
    /// ordering, id-collision guard and orphan-timeout cancellation are all per-request and
    /// unaffected by issuing several at once.
    private func runClockBurst(socket: ControlConnection) async {
        var pingTasks: [Task<ClockSync.Sample?, Never>] = []
        for _ in 0..<Self.clockBurstSampleCount {
            if Task.isCancelled { break }
            pingTasks.append(Task { try? await self.sendPingAndAwait(socket: socket, timeoutMs: Self.pingTimeoutMs) })
            try? await Task.sleep(nanoseconds: Self.clockBurstSpacingNs)
            if Task.isCancelled { break }
        }
        var samples: [ClockSync.Sample] = []
        for task in pingTasks {
            if let sample = await task.value {
                samples.append(sample)
            }
        }
        guard !samples.isEmpty else { return }
        let result = clockTracker.applyWindow(samples)
        updateDiagnostics {
            $0.clockOffsetUs = result.offsetUs ?? $0.clockOffsetUs
            $0.clockJitterUs = result.jitterUs ?? $0.clockJitterUs
            if let rtt = result.rttUs { $0.rttMs = Double(rtt) / 1000.0 }
        }
    }

    /// Registers the waiter **before** writing the PING frame. `writeFrame` suspends this actor,
    /// and a fast (e.g. loopback) peer can have `handleFrame`'s `"PONG"` case run on this same
    /// actor before `writeFrame` returns — if the waiter were registered after the write, that
    /// PONG would find no entry in `pingRequests` and be silently dropped until timeout (this
    /// session's brief §2). Registering first, synchronously, before any suspension closes the
    /// race: `withCheckedThrowingContinuation`'s body runs on this actor's isolation with no
    /// `await` in it, so `pingRequests.register(...)` happens atomically with respect to any
    /// other actor-isolated code, including `handleFrame`.
    ///
    /// **CI-stabilization fix:** `id` is reserved via `pingRequests.reserveUniqueId`, not the raw
    /// `monotonicNowUs()` read — two calls landing on the same microsecond (the keepalive loop and
    /// the clock-sync burst can both be mid-`sendPingAndAwait` at once) must never silently
    /// overwrite each other's waiter. The timeout `Task` is itself cancelled by
    /// `PingRequestRegistry.succeed`/`fail` the instant a request resolves, so a fast PONG never
    /// leaves an orphaned timeout sleeping out its full duration — that pile-up of near-
    /// simultaneous stale wakeups, under real CI scheduling contention, is what delayed actual PONG
    /// handling enough to blow an unrelated ping's timeout (`testRepeatedClockBurstsAllCompleteQuickly`,
    /// GitHub Actions run 33033917411). The `Task.isCancelled` guard after the sleep additionally
    /// ensures a cancelled timeout task can never call `fail` at all — closing the (astronomically
    /// unlikely but provable) hazard of a stale wakeup targeting a since-reused id.
    ///
    /// ADR-031 §3: the `t1` is issued by `pingLedger` first, so only an answer to it can count as liveness —
    /// and the ledger keeps it for PROTOCOL §1's 6 s even after this waiter times out, so a slow-but-live
    /// link still proves itself. The write is one of the connection's owned writes, so `shutdown` joins it
    /// once the close has ended it; `keepalive` marks it as the one keepalive write allowed in flight.
    private func sendPingAndAwait(socket: ControlConnection, timeoutMs: Int64, keepalive: Bool = false) async throws -> ClockSync.Sample {
        // STATUS §4 problem 167: a loop still running between its cancellation and observing it — a clock burst's
        // ping tasks are unstructured and are not cancelled with it — issues nothing into the ledger and
        // registers no waiter for a connection that is no longer this session's, or once authority is retired.
        guard !isShutDown, activeSocket === socket else { throw ControlTransportError.notReady }
        let now = monotonicNowUs()
        let proposed = pingLedger.issue(proposedT1: now, nowUs: now)
        if keepalive { keepaliveWriteInFlight = true }
        return try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<ClockSync.Sample, Error>) in
            let t1 = self.pingRequests.reserveAndRegister(startingFrom: proposed, continuation: continuation)
            let timeoutTask = Task {
                try? await Task.sleep(nanoseconds: UInt64(max(0, timeoutMs)) * 1_000_000)
                guard !Task.isCancelled else { return }
                self.timeoutPing(t1: t1)
            }
            self.pingRequests.attachTimeout(id: t1, timeoutTask: timeoutTask)
            let write = socket.startOwnedWrite(ControlMessages.ping(localPeerId: self.localPeerId, sessionId: self.activeSessionId, seq: self.seqCounter.nextSeq(), sentAtMonoUs: t1, t1MonoUs: t1))
            Task {
                let written = await write.value
                if keepalive { self.keepaliveWriteInFlight = false }
                if !written { self.failPing(t1: t1, error: ControlTransportError.writeFailed("ping not written")) }
            }
        }
    }

    /// Write failure: fail exactly once and cancel the still-sleeping timeout task. No-op if the
    /// PONG or a timeout already claimed this entry.
    private func failPing(t1: Int64, error: Error) {
        pingRequests.fail(id: t1, with: error)
    }

    private func timeoutPing(t1: Int64) {
        pingRequests.fail(id: t1, with: ControlTransportError.notReady)
    }

    /// Live-wire acceptance check for a raw `(t1,t2,t3,t4)` PONG sample, run **before** it is
    /// ever turned into a `ClockSync.Sample` (this session's brief §11). `ClockSync`'s own
    /// algorithm and shared vectors are untouched — this only rejects a sample whose arithmetic
    /// would overflow the (trapping) `Int64` subtraction `rttUs`/`offsetUs` use, or whose
    /// resulting rtt is non-positive, using overflow-*reporting* subtraction so a peer-controlled
    /// `t2`/`t3` can never trigger that trap or silently produce a plausible-looking wrong number.
    /// `rtt <= 0` mirrors `ClockSync`'s own `rttUs > 0` outlier filter — this check exists so an
    /// overflowing sample never reaches even that filter with a corrupted value.
    private func isPlausibleClockSample(t1: Int64, t2: Int64, t3: Int64, t4: Int64) -> Bool {
        let (aDiff, aOverflow) = t4.subtractingReportingOverflow(t1)
        guard !aOverflow else { return false }
        let (bDiff, bOverflow) = t3.subtractingReportingOverflow(t2)
        guard !bOverflow else { return false }
        let (rtt, rttOverflow) = aDiff.subtractingReportingOverflow(bDiff)
        guard !rttOverflow else { return false }
        return rtt > 0
    }

    /// Teardown (`endConnection`/`shutdown`) must fail every outstanding waiter rather than
    /// leave it to time out on a socket that is already dead (this session's brief §10), and
    /// must cancel their timeout tasks so none linger past this manager's lifetime.
    private func failAllPendingPings(with error: Error) {
        pingRequests.failAll(with: error)
    }

    /// Starts `ReconnectController`'s ladder after a genuine network-caused link loss. Each
    /// attempt calls `attemptConnection` (not `connectTo`) so a failed attempt reports directly
    /// back to this same, already-running ladder instead of emitting an event that could start a
    /// second one (this session's brief §3).
    public func beginReconnect(local: LocalHandshakeIdentity, host: String, port: UInt16) async {
        // ADR-031 §1: an ended session is never reactivated by a ladder started after its end. Amendment A1
        // (STATUS §4 problem 167): `retireAuthority()` runs concurrently with this actor, so the lifetime is
        // captured, proved here, and the ladder is started **inside its fence** — the check and the start one
        // step against `retire()` — then proved by every rung, which dials nothing once it has ended, and by the
        // budget's verdict. The fence is the check that matters: this actor is free across any suspension before
        // the start (`.reconnectStarting` stands in for one), so End Session's retirement *and* `beginShutdown`'s
        // `cancel()` can both land before it. Retirement precedes that cancel, so either the ladder started first
        // and the cancel ends it, or the fence refuses and nothing starts. (`ReconnectController.start` is
        // synchronous since STATUS §4 problem 125, which is what lets the fence hold it, as on Android; the
        // security branch's actor-hop `admit` closure is therefore not needed.)
        let lifetime = lifetimes.current
        guard !lifetime.isRetired, !authenticatedRecordBox.isLatched else { return }
        lifecycleProbe?(.reconnectAdmitted)
        guard !lifetime.isRetired else { return }
        updateDiagnostics { $0.controlState = .reconnecting }
        if let suspension = lifecycleSuspension { await suspension(.reconnectStarting) }
        lifetime.ifLive {
            reconnectController.start(
                onAttempt: { [weak self] in
                    guard let self, !lifetime.isRetired else { return true }
                    // Published per attempt: publishing once, at ladder start, left the card one ladder
                    // behind (STATUS §4 problem 125).
                    await self.publishReconnectCount()
                    return await self.attemptConnection(
                        host: host, port: port, local: local, lifetime: lifetime, requireAuthenticated: true)
                },
                onExhausted: { [weak self] run in
                    await self?.commitReconnectExhaustion(run, in: lifetime)
                }
            )
        }
        publishReconnectCount()
    }

    /// Acts on a ladder's decision that its budget is spent — only if that decision still describes
    /// this manager (STATUS §4 problem 125, review round 2).
    ///
    /// The ladder decides on its own task and this runs after an actor hop; that hop is a
    /// re-entrancy point at which an inbound `promote` can run, and a stale `.disconnected` plus
    /// `.reconnectBudgetExhausted` would then fall on the promoted session. So the effects commit
    /// only in one synchronous stretch of this actor — no `await` between the check and the writes —
    /// and only while no connection is active, the lifetime the ladder began in is live, and `run` is
    /// still the run that owns the budget (`ReconnectController.commitExhaustion`, checked and ended at
    /// once). `promote` ends the run synchronously beside its own ownership change, so the two are
    /// totally ordered: either the exhaustion commits first, and a later promotion is an ordinary fresh
    /// connection, or the promotion ended the run first, and this does nothing.
    ///
    /// The verdict is announced inside the lifetime's fence (ADR-031 Amendment A1, STATUS §4 problem 167),
    /// so a retirement either precedes it (nothing is announced) or follows it (End Session then sets
    /// `.ended` and announces its own boundary). Mirrors Android's `onExhausted`.
    private func commitReconnectExhaustion(_ run: ReconnectRun, in lifetime: ListeningLifetime) async {
        await reconnectExhaustionHook()
        lifetime.ifLive {
            guard activeSocket == nil, reconnectController.commitExhaustion(run) else { return }
            updateDiagnostics { $0.controlState = .disconnected }
            emit(.reconnectBudgetExhausted)
        }
    }

    private func publishReconnectCount() {
        let count = reconnectController.reconnectCount
        updateDiagnostics { $0.reconnectCount = count }
    }

    private func hasActiveSocket() -> Bool { activeSocket != nil }

    /// Writes an arbitrary already-built frame to the surviving connection, bypassing every
    /// higher-level guard.
    ///
    /// `internal`, so it is reachable from this module's own tests and from nowhere else. It exists for
    /// one job that cannot be done any other way: simulating a **hostile or buggy peer** on the *same
    /// real TLS connection*. `voice.send` deliberately refuses to send before the trust gate, which is
    /// correct — and which is exactly why proving the *receiver's* guard needs a path that does not
    /// consult it.
    @discardableResult
    func writeRawFrame(_ envelope: Envelope) async -> Bool {
        guard let socket = activeSocket else { return false }
        do {
            try await socket.writeFrame(envelope)
            return true
        } catch {
            return false
        }
    }

    /// Test seam (ADR-031 §3): records a `PING` as if it had just been written, carrying `proposedT1`.
    /// `internal`, so only this package's tests can issue one.
    func issuePingForTest(proposedT1: Int64) -> Int64 {
        pingLedger.issue(proposedT1: proposedT1, nowUs: monotonicNowUs())
    }

    /// `PING`s whose answer would still count as liveness — for tests that prove a boundary forgot them.
    var heldPingCount: Int { pingLedger.count }

    /// Exposed for the frame-allowlist property test (PROTOCOL §7.1). `internal`, and read-only.
    static var preAuthenticationFrameTypesForTest: Set<String> { preAuthenticationFrameTypes }

    /// What `revokePeer` found and did (SEC-007). Mirrors Android's `PeerRevocation.Outcome`.
    public enum RevocationOutcome: Sendable, Equatable {
        /// The forgotten peer's authenticated connection was ended here.
        case endedConnection
        /// It owns this listening lifetime while its link is down; the caller ends the session.
        case ownsLifetime
        /// It holds nothing here.
        case nothing
    }

    /// SEC-007's revocation (ADR-012 Amendments A4 and A6), called **after** the user's forget removed the
    /// pin from the trust store (so `promote`'s re-check already refuses the peer). Ends what that peer
    /// still holds: its connection, if it is the session's — ended here exactly as a peer's `BYE` is, so
    /// one `.linkLost` naming the retired generation retires voice, transfers (bulk tokens included) and
    /// synchronised playback through the boundary each already has, and the FSM goes to `ENDING`; **then**
    /// `BYE user_ended` is offered to the peer, best effort and bounded by `byeFlushDeadlineMs`, and the
    /// connection is closed whether or not it was read. While its link is down the lifetime it owns is
    /// reported as `.ownsLifetime`, and the coordinator ends the session as a user's End does. Either way
    /// nothing more is promoted in this lifetime. Mirrors Android's `PeerRevocation`.
    ///
    /// **Revocation never waits on the peer it revokes** (Phase 4A N2). The `BYE` used to be awaited
    /// *first*, with no deadline — and awaiting it is an actor re-entrancy point, so for as long as a
    /// forgotten phone withheld its reads, every frame it sent was still read as authenticated.
    @discardableResult
    public func revokePeer(_ peerId: PeerId) async -> RevocationOutcome {
        // Decided with no suspension: this actor is re-entrant across `await`.
        let socket = activeIdentity?.peerId == peerId ? activeSocket : nil
        let ownsLifetime = !isShutDown && expectedPeer?.peerId == peerId
        if socket != nil || ownsLifetime { lifetimeRevoked = true }
        guard let socket else { return ownsLifetime ? .ownsLifetime : .nothing }
        // Built while this session's id is still the live one: it is the session the peer is told ended.
        let bye = ControlMessages.bye(
            localPeerId: localPeerId, sessionId: activeSessionId, seq: seqCounter.nextSeq(),
            sentAtMonoUs: monotonicNowUs(), reason: byeReasonUserEnded
        )
        // Retired before a byte is written, with nothing in between that suspends. `false` would mean the
        // connection had already ended on its own; then the lifetime it owns is what has to end.
        guard await endConnection(socket, reason: .bye, closeSocket: false) else {
            return ownsLifetime ? .ownsLifetime : .nothing
        }
        await socket.writeFinalFrameAndClose(bye, deadlineMs: Self.byeFlushDeadlineMs)
        return .endedConnection
    }

    /// **End Session's first step, synchronous and callable from the main actor** (STATUS §4 problem 158,
    /// ADR-031 §1). Retires the authenticated record — every relay write still waiting on the peer returns at
    /// once, no relay can resolve a writer, every frame read from now on fails the generation gate, and
    /// `liveAuthenticatedGeneration()` is nil, which is what bulk-transfer authorisation checks — and latches
    /// the listening lifetime, so no promotion, activation or reconnect still in flight on this actor can
    /// authenticate anything in it. Nothing here suspends, blocks or writes, and nothing waits on this actor:
    /// that is the point of it being `nonisolated`. `beginShutdown`/`shutdown` do the rest. Idempotent; a
    /// trusted-peer record is never touched — ending a session is not revoking a peer.
    /// Mirrors the authority half of Android's `ControlSessionManager.beginShutdown`.
    @discardableResult
    public nonisolated func retireAuthority() -> Int64? {
        // First, and under the lifetime's fence (ADR-031 Amendment A1): a registration still inside it on the
        // actor finishes before this returns — so the record it installed is retired below, and `beginShutdown`
        // sees and stops everything it created — and none can start after. Never waits on the network.
        lifetimes.current.retire()
        return authenticatedRecordBox.retireAndLatch()
    }

    /// The actor-isolated rest of End Session's first step (ADR-031 §1): authority retired (again —
    /// idempotent), the reconnect ladder, pairing, the read, keepalive and clock loops stopped, the one
    /// boundary announced — `.linkLost(.userEnded)` naming the generation the latch retired, once — and the
    /// courtesy `BYE` and the close **started**, bounded by `byeFlushDeadlineMs` and awaited by `shutdown`.
    /// Everything before the reconnect controller's `await` happens in one actor turn.
    public func beginShutdown(reason: String = byeReasonShutdown) async {
        retireAuthority()
        let firstCall = !shutdownBegun
        shutdownBegun = true
        endedDeliberately = true
        pendingActivation = nil
        pairing = nil
        updatePairingPrompt(nil)
        pairingDeadlineTask?.cancel()
        endPairingMode()
        keepaliveTask?.cancel()
        clockSyncTask?.cancel()
        readLoopTask?.cancel()
        pingLedger.clear()
        failAllPendingPings(with: ControlTransportError.notReady)
        updateDiagnostics { $0.controlState = .ended }
        if let generation = authenticatedRecordBox.takeRetiredByLatch() {
            emit(.linkLost(reason: .userEnded, retiredAuthGeneration: generation))
        }
        if firstCall, let socket = activeSocket {
            let bye = ControlMessages.bye(
                localPeerId: localPeerId, sessionId: activeSessionId, seq: seqCounter.nextSeq(),
                sentAtMonoUs: monotonicNowUs(), reason: reason)
            closingSocket = socket
            closingTask = Task { await socket.writeFinalFrameAndClose(bye, deadlineMs: Self.byeFlushDeadlineMs) }
        }
        // Synchronous since STATUS §4 problem 125 made the controller a lock rather than an actor, so the
        // ladder is cancelled before this returns, with no suspension in between.
        reconnectController.cancel()
    }

    /// Ends this listening lifetime: `beginShutdown` first — so authority is retired and the transport is
    /// closing before anything here can wait — then the rest, bounded throughout. The courtesy `BYE` has
    /// `byeFlushDeadlineMs` and the connection is closed under it either way (Phase 4A N2), which is also
    /// what ends any send a peer that stopped reading had parked; only then are those sends joined, so every
    /// write this lifetime started is over when this returns (CLAUDE.md rule 21).
    public func shutdown(reason: String = byeReasonShutdown) async {
        await beginShutdown(reason: reason)
        // Counters only — see `AudioStateRelay.resetCounters()`. This used to detach every relay sink,
        // which silently killed Phase 4 and Phase 5 for the rest of the process (STATUS §4 problem 54):
        // their sinks are installed once per process by coordinators that deliberately outlive a
        // control-session boundary, and nothing re-installs them. The two per-session sinks (`voice`,
        // `audioState`) are detached by `SessionCoordinator`, synchronously, at the instant it retires
        // the session — before this ever runs.
        await voice.resetCounters()
        await audioState.resetCounters()
        await manifest.resetCounters()
        await resync.resetCounters()
        await transfer.resetCounters()
        await playback.resetCounters()
        // …and reset, not merely cancel: `cancel()` leaves the attempt count and the spent budget where
        // the previous session left them. `promote` ends the run and resets them too, but
        // an exhausted 120 s budget handed to the next session is exactly the class of defect this pass
        // exists to close — session-lifetime state surviving into a successor.
        reconnectController.reset()
        acceptTask?.cancel()
        // Candidate sockets the arbiter is still holding (awaiting a rival, or mid grace-period)
        // are real open sockets — close them rather than leaving them to resolve on their own
        // after this manager is gone (this session's brief §9/§10).
        for candidate in await arbiter.drainAll() {
            candidate.socket.close()
        }
        // …and every connection still in its `HELLO` exchange, which the arbiter has not seen yet
        // and which would otherwise stay open until its own 6 s deadline (SEC-003).
        for socket in candidates.values {
            socket.close()
        }
        expectedPeer = nil
        // Best effort and bounded (Phase 4A N2): a peer that has stopped reading cannot hold End Session
        // here, because the deadline closes the connection under a stalled send rather than waiting on it.
        // The task was started by `beginShutdown`; this only awaits it.
        await closingTask?.value
        let socket = closingSocket
        socket?.close() // idempotent, never waits on the peer: the close holds even if the task never ran
        activeSocket = nil
        activeIdentity = nil
        activeIsPairing = false
        listener?.close()
        // Bounded now that the connection is closed: the close is what ends a send the peer never drained.
        await socket?.awaitWritesSettled()
        failAllPendingPings(with: ControlTransportError.notReady)
        // CLAUDE.md rule 21, STATUS §4 problem 167: cancellation is a request and these joins are the proof. Both
        // loops were cancelled by `beginShutdown`, every waiter either could park on has been failed, and no new
        // `PING` can be issued once authority is retired, so neither outlives this. The read loop is not joined,
        // exactly as on Android: it may be delivering a frame downstream, which is not this method's to wait on.
        await keepaliveTask?.value
        await clockSyncTask?.value
        updateDiagnostics { $0 = ControlDiagnostics(); $0.controlState = .ended }
    }
}
