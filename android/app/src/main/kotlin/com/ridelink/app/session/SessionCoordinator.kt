package com.ridelink.app.session

import com.ridelink.app.music.CoexistenceDiagnostics
import com.ridelink.app.music.IntercomMusicCoexistenceCoordinator
import com.ridelink.app.service.IntercomServiceDecision
import com.ridelink.core.audiopolicy.AudioRouteSnapshot
import com.ridelink.core.audiopolicy.IntercomPolicy
import com.ridelink.core.audiopolicy.RideStartDecision
import com.ridelink.core.audiopolicy.RideStartPolicy
import com.ridelink.core.audiopolicy.RideStartRequest
import com.ridelink.core.audiopolicy.SpeechActivity
import com.ridelink.core.audiopolicy.VoiceFailure
import com.ridelink.core.logging.LogSink
import com.ridelink.core.logging.StructuredLogger
import com.ridelink.core.model.DiscoveredPeer
import com.ridelink.core.protocol.AudioStateEpoch
import com.ridelink.core.protocol.AudioStateMessage
import com.ridelink.core.protocol.AudioStatePublisher
import com.ridelink.core.security.ForgetOutcome
import com.ridelink.core.security.ForgetPeerPolicy
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.TrustedPeerStore
import com.ridelink.core.sessionfsm.Effect
import com.ridelink.core.sessionfsm.FsmResult
import com.ridelink.core.sessionfsm.FsmState
import com.ridelink.core.sessionfsm.SessionEvent
import com.ridelink.core.sessionfsm.SessionFsm
import com.ridelink.core.sessionfsm.SessionStatus
import com.ridelink.core.voice.VoiceStatus
import com.ridelink.network.control.AudioStateEpochGenerator
import com.ridelink.network.control.AudioStateInboxHolder
import com.ridelink.network.control.AudioStateSink
import com.ridelink.network.control.ControlDiagnostics
import com.ridelink.network.control.ControlEvent
import com.ridelink.network.control.ControlSessionManager
import com.ridelink.network.control.LocalHandshakeIdentity
import com.ridelink.network.control.PairingPrompt
import com.ridelink.network.control.SessionGate
import com.ridelink.network.discovery.DiscoveryController
import com.ridelink.network.discovery.DiscoveryEvent
import com.ridelink.network.voice.StopReleaseResult
import com.ridelink.network.voice.VoiceController
import com.ridelink.network.voice.VoiceDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import com.ridelink.network.control.LinkLossReason as ControlLinkLossReason

/**
 * The environment readings [SessionCoordinator] needs, grouped so the constructor stays legible.
 *
 * All three are suppliers rather than values, and deliberately: a monotonic clock has to be read at
 * the moment of use (CLAUDE.md rule 5), and a helmet unit connects and disconnects, so the readiness
 * gate has to ask about an endpoint when the user taps rather than when the app started.
 */
data class SessionEnvironment(
    /** Monotonic microseconds. The only clock anything timing-related may read (CLAUDE.md rule 5). */
    val monotonicNowUs: () -> Long,
    /**
     * Wall-clock seconds, used **only** to stamp `last_seen_at` on a trusted-peer record — the same
     * single permitted exception `UtcTime` documents for X.509 validity.
     */
    val nowEpochSeconds: () -> Long,
    /**
     * Whether the platform lists any endpoint usable for communication. Feeds
     * [com.ridelink.core.audiopolicy.RideStartRequest.audioEndpointPresent], so "nothing to speak
     * into" is a named refusal rather than a silent start.
     */
    val audioEndpointPresent: () -> Boolean,
)

/**
 * Where [SessionCoordinator] sends the Android microphone foreground service its stop signal, once
 * — and only once — capture release is proven (ARCHITECTURE §6.4, this phase's final hardening
 * pass, problem 32).
 *
 * A tiny seam rather than a `Context` held here: [SessionCoordinator] stays free of platform
 * lifecycle types (CLAUDE.md rule 9's discipline, applied one layer up — this class is `app`, not
 * `core`, but the reasoning is the same: a `Context` in a class whose whole job is deciding *when*
 * to call it would make that decision untestable without an Android runtime). `AppContainer`
 * supplies the real implementation; a test supplies a fake that just counts calls.
 */
fun interface ForegroundServiceController {
    fun stop()
}

/**
 * The narrow seam between ARCHITECTURE §3's ride lifecycle and Phase 5's synchronisation authority
 * (independent-review round 3, Blocker C; ADR-028 Amendment A2).
 *
 * Both halves take a **strictly increasing ride epoch**, assigned by [SessionCoordinator] and
 * compared — never re-derived — by the implementation, so an End Ride authorised by ride 1 can never
 * clear ride 2's state if it is applied after ride 2 began. That is CLAUDE.md's standing invariant
 * ("once asynchronous work has an authority/lifetime owner, that owner travels with it or the work
 * is rejected") applied to the ride, which is a lifetime distinct from both the authenticated control
 * generation and the playback epoch.
 *
 * `SyncPlaybackCoordinator` is the production implementation; a test supplies a recorder.
 */
interface RideSegmentOwner {
    /**
     * Mints and **publishes** the next strictly-increasing ride epoch, in one step
     * (independent-review round 5, Blocker 1; `com.ridelink.app.sync.RideEpochBox`).
     *
     * Called once per accepted Start Ride and once per accepted End Ride. `beginRideSegment` is
     * gone: once the accepted epoch is published there is nothing left for a Start Ride to install,
     * because a Start Ride establishes no synchronisation authority — and a Start Ride that defers
     * nothing cannot be overtaken by the authority a successor ride establishes.
     */
    fun nextRideEpoch(): Long

    /**
     * `RIDE_ACTIVE -> CONNECTED`. Ends ride-segment synchronisation authority, not the session.
     *
     * Returns what the boundary actually did (independent-review round 4, Blocker 1). Only the owner
     * of ride-scoped authority can say whether a strictly newer ride has established authority of its
     * own — "a newer ride exists" is not that fact, because a Start Ride establishes nothing.
     */
    fun endRideSegment(rideEpoch: Long): RideBoundaryOutcome
}

/**
 * What [SessionCoordinator.forgetPeer] did (STATUS §4 problem 126, SEC-007; ADR-012 Amendment A10). Mirrors iOS's
 * `ForgetPeerResult`. Never reported to the user as done unless [FORGOTTEN].
 */
enum class ForgetPeerResult {
    /** The pin is gone from memory and from storage; the next connection to that phone pairs afresh with a six-digit code. */
    FORGOTTEN,

    /** Nothing was stored for that phone. */
    NOT_STORED,

    /**
     * The pin is gone from what this process trusts, but storage could not be rewritten: the phone may be trusted
     * again after RideLink restarts. Calling [SessionCoordinator.forgetPeer] again retries the write.
     */
    NOT_PERSISTED,

    /** A session is not `IDLE`. Nothing changed; the user ends the session first. */
    REFUSED_SESSION_ACTIVE,
}

/**
 * What an End Ride boundary did when it reached the one owner of ride-segment playback authority
 * (independent-review round 4, Blocker 1). Mirrors iOS's `RideBoundaryOutcome` exactly.
 */
enum class RideBoundaryOutcome {
    /** The boundary owned what was standing and retired it. */
    CLEARED,

    /**
     * A strictly newer ride had already established synchronisation authority of its own, so this
     * boundary belongs to a ride that is over and touched nothing.
     */
    SUPERSEDED_BY_LIVE_RIDE_AUTHORITY,
}

/** The diagnostics-log tag for intercom start/end/mute/rebuild records (STATUS §4 problem 129). */
private const val INTERCOM_LOG_TAG = "Intercom"
private const val MICROS_PER_MILLI = 1_000L

/**
 * The single owner of session state (CLAUDE.md rule 8 / ARCHITECTURE §3 rule 4). No view model
 * holds connection state of its own; every screen observes [state], [discoveredPeers] and
 * [controlDiagnostics] here.
 *
 * Phase 1b scope: discovery -> TLS 1.3 handshake -> SPKI pin check -> HELLO/dedup -> either a
 * silent trusted connect or PROTOCOL §4.5 pairing with a six-digit SAS -> `CONNECTED`.
 *
 * **Which FSM event a control event implies is not decided here.** That table is
 * [SessionGate] — pure, shared with iOS case for case, and exhausted by unit tests on both
 * platforms — because it is where the Phase 1b security property lives: `Connected` is never read
 * as implicit pairing success, so an unknown peer cannot reach `CONNECTED` before both users have
 * confirmed the six digits and the pin has been written. What stays here is ownership of the
 * state itself (CLAUDE.md rule 8) and the side effects a control event carries: persisting trust,
 * raising a security alert, starting a reconnect.
 *
 * Composition-root collaborators stay explicit; hiding the coexistence owner in a service locator
 * would make its lifetime less visible, not make this constructor simpler.
 */
@Suppress("LongParameterList")
class SessionCoordinator(
    private val discovery: DiscoveryController,
    private val controlSessionManager: ControlSessionManager,
    private val localIdentity: LocalHandshakeIdentity,
    private val scope: CoroutineScope,
    logSink: LogSink,
    private val trustedPeers: TrustedPeerStore,
    /** The three environment readings this coordinator needs. See [SessionEnvironment]. */
    private val environment: SessionEnvironment,
    /**
     * Stops the Android microphone foreground service, once release is proven (problem 32). Only
     * ever invoked from the `ENDING` effect below — never from a link blip.
     */
    private val foregroundService: ForegroundServiceController,
    /**
     * Phase 2a. Built per authenticated session by [buildVoiceController] and torn down with it, so
     * there is exactly one per two-person session and none at all before the trust gate has passed
     * (PROTOCOL §7.1).
     *
     * The coordinator does **not** contain any voice logic: it starts and stops the controller, tells
     * it when the control link goes, and exposes its diagnostics. Every voice decision is in the pure
     * `VoiceNegotiation` table, for the reason STATUS §4 problem 20 gives.
     */
    private val buildVoiceController: (isLocalLeader: Boolean) -> VoiceController,
    /** Sole owner of temporary intercom/music effects; optional only for narrow legacy tests. */
    private val coexistence: IntercomMusicCoexistenceCoordinator? = null,
    /**
     * The one owner of **ride-segment synchronised-playback authority** (independent-review round 3,
     * Blocker C; ADR-028 Amendment A2). Non-null in production, where the composition root binds it
     * to `SyncPlaybackCoordinator`; optional only for the narrow legacy tests that predate Ride Mode.
     *
     * This is the production wiring that was missing: [endRide] produced `RIDE_ACTIVE -> CONNECTED`
     * and nothing else, so `SyncPlaybackCoordinator.currentPlaybackIdentity` — which deliberately
     * survives an ordinary control-link loss — survived the **end of the ride** as well, and a
     * `STATE_SNAPSHOT` built early in ride 2 reported ride 1's track as ride 2's authoritative truth.
     *
     * A narrow port rather than the coordinator itself, for the same reason `foregroundService`
     * above is one: this class must be able to end a ride without gaining a dependency on Phase 5.
     */
    private val rideSegment: RideSegmentOwner? = null,
) {
    private val logger = StructuredLogger(logSink, environment.monotonicNowUs)

    private val _state = MutableStateFlow(FsmState.INITIAL)
    val state: StateFlow<FsmState> = _state.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredPeer>> = _discoveredPeers.asStateFlow()

    private val _discoveryCount = MutableStateFlow(0)
    val discoveryCount: StateFlow<Int> = _discoveryCount.asStateFlow()

    val controlDiagnostics: StateFlow<ControlDiagnostics> = controlSessionManager.diagnostics

    /** Non-null only while two users are being asked to compare six digits (PROTOCOL §4.5). */
    val pairingPrompt: StateFlow<PairingPrompt?> = controlSessionManager.pairingPrompt

    /** This device's own `identity_spki_sha256`, redacted to 6 hex for display (ARCHITECTURE §11). */
    val localIdentityPrefix: String = localIdentity.identitySpkiSha256.toString()

    private val security = SecuritySurface(trustedPeers)

    /**
     * A refused handshake the user needs to see rather than a transient failure to retry.
     * `pin_mismatch` above all: ADR-012 requires it to surface as a security warning and never to
     * be auto-resolved by re-pairing. What reaches this, and what a repeat is suppressed by, is
     * [SecurityAlertGate]'s decision (ADR-012 Amendment A3), never this class's.
     */
    val securityAlert: StateFlow<String?> = security.alert

    /** Unsolicited handshake refusals this discovery session that were counted but not shown. */
    val suppressedUnsolicitedAlerts: Int get() = security.suppressedUnsolicited

    /** The user's answer on the pairing screen. Both peers must answer before any pin is written. */
    fun confirmPairing(accepted: Boolean) {
        controlSessionManager.confirmPairing(accepted)
    }

    /**
     * The user's confirmed *Forget peer* (ADR-012 Amendments A1 and A4, reconciled by Amendment A10; STATUS §4
     * problem 126, SEC-007): the only recovery ADR-012, ARCHITECTURE §4.3 and PROTOCOL §4.5.3 allow from a genuine
     * key change or a `pin_mismatch`.
     *
     * Removes **only** [peer]'s pin. The identity key, the local `peer_id`, the music library, settings and every
     * other peer's record are untouched — this class has no path to any of them through here. The next connection
     * to that phone is a first meeting: PROTOCOL §4.5's six digits, compared and confirmed on both screens, before
     * anything is trusted again; forgetting the last phone restores the first-meeting behaviour (ADR-030
     * Amendment A2).
     *
     * Refused outside `IDLE` ([ForgetPeerPolicy]): a live session is ended with [endSession], whose single teardown
     * owner is the one way a session ends (ADR-026), never by a forget — so nothing here ends a session.
     *
     * In `IDLE` the pin leaves what this process trusts first and unconditionally, through
     * [ControlSessionManager.trustGate] (serialised with the trust gate), and the result says whether storage
     * followed, so the UI never reports a forget as done when it is not: [ForgetPeerResult.NOT_PERSISTED] means
     * the phone is untrusted now but may be trusted again after a restart, and calling this again retries the write.
     */
    fun forgetPeer(peer: TrustedPeer): ForgetPeerResult {
        val status = _state.value.status
        if (!ForgetPeerPolicy.permits(status)) {
            logger.warn("SessionCoordinator", "forget ${peer.peerId} refused in $status: end the session first")
            return ForgetPeerResult.REFUSED_SESSION_ACTIVE
        }
        val outcome = controlSessionManager.trustGate.forget(peer.peerId)
        security.trustChanged()
        // The alert was about this pin; with the pin gone from what this process trusts it describes nothing.
        security.alerts { dismiss() }
        logger.info("SessionCoordinator", "forgot ${peer.peerId} (${peer.identitySpkiSha256}): $outcome")
        return when (outcome) {
            ForgetOutcome.FORGOTTEN -> ForgetPeerResult.FORGOTTEN
            ForgetOutcome.NOT_STORED -> ForgetPeerResult.NOT_STORED
            ForgetOutcome.NOT_PERSISTED -> ForgetPeerResult.NOT_PERSISTED
        }
    }

    /**
     * The phones this one trusts, for the *Paired phones* list (STATUS §4 problem 126, SEC-007): most recently seen
     * first. A projection of [TrustedPeerStore] held by [SecuritySurface], refreshed whenever this coordinator
     * changes the store, and never a second source of trust: the pin check reads the store, not this list. Names
     * are already sanitised (SEC-009).
     */
    val trustedPeerList: StateFlow<List<TrustedPeer>> = security.trustedPeerList

    fun dismissSecurityAlert() {
        security.alerts { dismiss() }
    }

    /**
     * Whether any trusted peer is stored. While one is, an unknown phone is refused unless the user
     * explicitly opens pairing mode ([setPairingMode]); with none, a first meeting is unchanged
     * (ADR-030 Amendment A2).
     */
    val hasTrustedPeer: StateFlow<Boolean> = security.hasTrustedPeer

    /** Whether the explicit "Pair a new phone" is open right now (ADR-030 Amendment A2). */
    val pairingModeOpen: StateFlow<Boolean> = controlSessionManager.pairingModeOpen

    /**
     * The user's explicit "Pair a new phone" ([open] true) and its Cancel ([open] false) (ADR-030 Amendment A2).
     *
     * Opening is legal only while discovering, because only then does no peer own this discovery session. It opens
     * pairing mode for one pairing and at most two minutes, and dials the first discovered phone again: the new
     * phone's own dial may already have been refused before the user tapped this, and nothing else would retry it.
     * A trusted peer still connects silently; a stored pin is never replaced. Closing is legal at any time; a pairing
     * the mode already admitted finishes, or is rejected, on its own prompt. (iOS keeps the two as `pairNewPhone()`
     * and `cancelPairNewPhone()`; one entry point here keeps this class inside detekt's `TooManyFunctions` bound.)
     */
    fun setPairingMode(open: Boolean) {
        when {
            !open -> controlSessionManager.setPairingMode(open = false)
            _state.value.status != SessionStatus.DISCOVERING -> Unit
            controlSessionManager.setPairingMode(open = true) -> {
                logger.info("SessionCoordinator", "pairing mode opened by the user")
                connectAttempted = false
                _discoveredPeers.value.firstOrNull()?.let { maybeConnect(it) }
            }
        }
    }

    private val _voiceDiagnostics = MutableStateFlow(VoiceDiagnostics())

    /** FR-023 voice diagnostics. Empty until an authenticated session exists. */
    val voiceDiagnostics: StateFlow<VoiceDiagnostics> = _voiceDiagnostics.asStateFlow()

    @Volatile
    private var voice: VoiceController? = null
    private var voiceDiagnosticsJob: Job? = null
    private var coexistenceGeneration: Long? = null

    /**
     * The authenticated control lifetime [attachVoice] was last called under. Compared — never
     * used to relabel — against [VoiceDiagnostics.controlGeneration] in [updateCoexistence], so a
     * predecessor's diagnostics snapshot cannot be forwarded to coexistence under a successor's
     * generation merely because it happens to be the one live when the snapshot is consumed (Phase 6
     * review blocker 2; ADR-027 Amendment A1).
     */
    private var voiceControlGeneration: Long? = null

    /** Test-visible count of [VoiceDiagnostics] snapshots [updateCoexistence] refused as stale. */
    internal var staleVoiceDiagnosticsCount: Int = 0
        private set

    val coexistenceDiagnostics: StateFlow<CoexistenceDiagnostics> =
        coexistence?.diagnostics ?: MutableStateFlow(CoexistenceDiagnostics()).asStateFlow()

    private val _intercomPolicy = MutableStateFlow(IntercomPolicy.DEFAULT)

    /**
     * ARCHITECTURE §6.3's selected policy. Owned here rather than in the voice controller because it
     * outlives any one voice session: a user's choice of gate is a property of the ride, and
     * `AUDIO_STATE.intercom_mode` has to be reportable before the intercom has ever been started.
     *
     * **Mode C by default, by architecture rather than by measurement** — see [IntercomPolicy].
     */
    val intercomPolicy: StateFlow<IntercomPolicy> = _intercomPolicy.asStateFlow()

    private val _peerAudioState = MutableStateFlow<AudioStateMessage?>(null)

    /** The peer's latest `AUDIO_STATE` (PROTOCOL §4.4), after the revision rule has been applied. */
    val peerAudioState: StateFlow<AudioStateMessage?> = _peerAudioState.asStateFlow()

    private val _lastIntercomRefusal = MutableStateFlow<RideStartDecision.Refused?>(null)

    /**
     * Why the last Start Intercom was refused, by name. FR-025: the ride is not over, the session is
     * not over, and the user is told which of permission, endpoint, background or authentication was
     * the problem rather than "connection failed" (this phase's brief §41).
     */
    val lastIntercomRefusal: StateFlow<RideStartDecision.Refused?> = _lastIntercomRefusal.asStateFlow()

    /**
     * This device's `AUDIO_STATE` sender lifetime (PROTOCOL §4.4, ADR-021 Amendment A7). The epoch is
     * minted here and re-minted by [startDiscovery]; nothing else may move it, because the epoch's
     * only meaning is "the `revision` counter below restarted".
     */
    private val audioStatePublisher = AudioStatePublisher(AudioStateEpochGenerator.generate())
    private val peerAudioStateInbox = AudioStateInboxHolder()

    /**
     * The sender lifetime every `AUDIO_STATE` this device emits is currently stamped with.
     *
     * `internal` for the same reason [handleControlEvent] and [applyEvent] are: it is the seam a test
     * needs to assert that [startDiscovery] begins a *new* lifetime and that a control reconnect
     * begins *no* lifetime, which is the whole of ADR-021 Amendment A7's sending side and is
     * otherwise observable only by owning both phones. Read-only, and nothing in the app reads it.
     */
    internal val audioStateSenderEpoch: AudioStateEpoch get() = audioStatePublisher.currentEpoch

    /**
     * **The readiness gate, as a pure decision** (ARCHITECTURE §6.4, `RideStartPolicy`).
     *
     * No side effects: the caller is expected to be a resumed Activity, which is the only thing that
     * can honestly claim [appForegroundVisible], and it must start the microphone foreground service
     * itself — while still visible — before calling [startIntercom]. That ordering is the platform
     * rule, not a preference, so it is expressed as two calls rather than hidden inside one.
     */
    fun evaluateIntercomStart(
        appForegroundVisible: Boolean,
        micPermissionGranted: Boolean,
        notificationsPermissionGranted: Boolean,
    ): RideStartDecision {
        val decision =
            RideStartPolicy.decide(
                RideStartRequest(
                    appForegroundVisible = appForegroundVisible,
                    micPermissionGranted = micPermissionGranted,
                    notificationsPermissionGranted = notificationsPermissionGranted,
                    // "Is voice allowed?" is answered by whether the controller exists — it is built
                    // only for a session that has passed the ADR-019 trust gate (PROTOCOL §7.1).
                    sessionAuthenticated = voice != null,
                    audioEndpointPresent = environment.audioEndpointPresent(),
                    captureAlreadyOpen = _voiceDiagnostics.value.localAudioOpen,
                    intercomEnabled = _intercomPolicy.value.intercomEnabled,
                ),
            )
        _lastIntercomRefusal.value = decision as? RideStartDecision.Refused
        if (decision is RideStartDecision.Refused) {
            logger.warn("SessionCoordinator", "intercom start refused: ${decision.failure}")
        }
        return decision
    }

    /**
     * Phase 2a's user actions, now behind the Phase 2b readiness gate. Each is a no-op when there is no
     * authenticated session, because the controller only exists once the trust gate has passed — there
     * is no state to consult, which is the point.
     *
     * Call [evaluateIntercomStart] first and start the foreground service on an `Allowed` decision:
     * ARCHITECTURE §6.4 requires the service to be up **before** the capture path opens.
     */
    fun startIntercom() {
        // The live generation, read **now**, for an input that happens now: a local press carries no
        // frame whose provenance could be preserved instead, and "which lifetime is authenticated at
        // the moment the user taps" is exactly the lifetime that will carry its offer. Null in the
        // gap between two links, which records consent and starts no negotiation — see
        // `VoiceInput.StartRequested.controlGeneration` (STATUS §4 problem 61).
        val controller = voice ?: return
        val generation = controlSessionManager.liveAuthenticatedGeneration
        // STATUS §4 problem 129: intercom actions were absent from the diagnostics export, which made
        // a stranded microphone service undiagnosable from the phone. Booleans and the local
        // generation counter only — nothing here names a peer, a device or a voice session.
        logger.info(INTERCOM_LOG_TAG, "intercom start requested (control generation ${generation ?: "none"})")
        controller.start(generation)
    }

    fun endIntercom() {
        val controller = voice ?: return
        logger.info(INTERCOM_LOG_TAG, "intercom end requested (not awaited)")
        controller.stop()
    }

    /**
     * Like [endIntercom], but suspends until capture has actually been released — or until there was
     * never anything to release. **The caller must not stop the microphone foreground service before
     * this returns** (ARCHITECTURE §6.4, this phase's hardening pass, Issue F): stopping it first can
     * let the platform reclaim a foreground service that is still holding the microphone, because
     * `endIntercom()`/`VoiceController.stop()` only *queue* the stop request.
     *
     * A no-op, returning immediately, when there is no authenticated session — `voice` is null before
     * the trust gate has passed and after a deliberate `BYE`/session end, both of which are already
     * safe to call this from.
     *
     * This phase's final hardening pass (Issue 2): the result is [StopReleaseResult], never
     * discarded — a caller must not stop the foreground service on [StopReleaseResult.TimedOut], the
     * one outcome that does **not** prove capture was released.
     *
     * STATUS §4 problem 129: and so this no longer *returns* `TimedOut` for a release that is merely
     * slow. The 5 s caller window used to be final here, and it is structurally at or before
     * `AndroidVoiceAudioSession.close()`'s own route-settlement window (STATUS §2r/§2s), so an End
     * whose route confirmation was late returned `TimedOut`, `IntercomStopOwner` skipped the service
     * release, and nothing ever asked again: the `microphone` foreground service and an *Intercom on —
     * Starting the microphone…* notification outlived capture. The window now only logs, and this
     * waits for the same `StopRequested` to finish ([VoiceController.stopAndAwaitReleaseCompletion])
     * — the rule [releaseAndShutdown] already applies to a session teardown (problem 39). The
     * controller is captured once, so a late release only ever answers for the intercom it was asked
     * to end; `IntercomStopOwner`'s start epoch still keeps it off a newer one.
     */
    suspend fun endIntercomAndAwaitRelease(): StopReleaseResult {
        val controller = voice
        if (controller == null) {
            logger.info(INTERCOM_LOG_TAG, "intercom end requested with no voice subsystem; nothing to release")
            return StopReleaseResult.AlreadyReleased
        }
        logger.info(INTERCOM_LOG_TAG, "intercom end requested")
        val startedUs = environment.monotonicNowUs()
        val result =
            controller.stopAndAwaitReleaseCompletion(
                onCallerWindowElapsed = {
                    logger.warn(
                        INTERCOM_LOG_TAG,
                        "intercom end: capture release still running after ${controller.stopAwaitTimeoutMs} ms; " +
                            "keeping the microphone foreground service until it completes",
                    )
                },
            )
        val elapsedMs = (environment.monotonicNowUs() - startedUs) / MICROS_PER_MILLI
        val outcome = if (result == StopReleaseResult.AlreadyReleased) "already released" else "released"
        logger.info(INTERCOM_LOG_TAG, "intercom end: capture $outcome after $elapsedMs ms")
        return result
    }

    /** `IntercomStopOwner`'s foreground-service decision, recorded in the diagnostics log (problem 129). */
    fun recordIntercomServiceDecision(decision: IntercomServiceDecision) {
        logger.info(INTERCOM_LOG_TAG, "intercom end: foreground service decision $decision")
    }

    fun setMicrophoneMuted(muted: Boolean) {
        val controller = voice ?: return
        logger.info(INTERCOM_LOG_TAG, "intercom mute set to $muted")
        controller.setMicrophoneMuted(muted)
    }

    /**
     * The PTT control's current position. Gates the outbound WebRTC track and **nothing else** — no
     * capture reopen, no peer-connection rebuild, no new `voice_session_id` (ADR-021 §4).
     */
    fun setPushToTalkHeld(held: Boolean) {
        voice?.setPushToTalkHeld(held)
    }

    /**
     * The app left the foreground. This phase's brief §25: a PTT press still outstanding must not leave
     * transmission stuck on. Capture is untouched — the ride segment continues and ARCHITECTURE §6.4
     * gives no second chance to reopen a microphone once the screen is locked.
     */
    fun onAppBackgrounded() {
        voice?.onAppBackgrounded()
    }

    /**
     * The ride foreground service could not be started (ARCHITECTURE §6.4's failure table).
     *
     * Recorded as a named refusal so the UI can say "could not start the ride — open RideLink and try
     * again" rather than a generic failure, and **nothing is retried**: a silent retry from the
     * background is precisely what `ForegroundServiceStartNotAllowedException` exists to refuse.
     */
    fun onForegroundServiceStartFailed() {
        _lastIntercomRefusal.value = RideStartDecision.Refused(VoiceFailure.FOREGROUND_SERVICE_START_FAILED)
        logger.warn("SessionCoordinator", "ride foreground service refused to start")
    }

    /** Selects one of ARCHITECTURE §6.3's five modes. Announced to the peer on both planes. */
    fun selectIntercomPolicy(policy: IntercomPolicy) {
        _intercomPolicy.value = policy
        voice?.selectPolicy(policy)
        coexistenceGeneration?.let { coexistence?.selectPolicy(it, policy) }
        // With no controller there is no diagnostics change to ride on, so the mode change is
        // published here — `AUDIO_STATE.intercom_mode` is meaningful before the intercom has ever
        // started (Mode E is exactly that case).
        publishAudioState(force = false)
    }

    /**
     * Everything one discovery session launches, under one [Job].
     *
     * A [SupervisorJob] for [AppContainer][com.ridelink.app.di.AppContainer]'s reason — the control
     * event collector, the advertiser and the browser are siblings and one of them failing must not
     * cancel the others — and a *child* of the app scope, so process shutdown still reaches it.
     *
     * The point of the job is not cancellation but **completion**: `cancelAndJoin()` on it is what
     * lets a teardown state, rather than hope, that no continuation this session started is still
     * running. `NsdDiscoveryController`'s two `callbackFlow`s make that concrete — their
     * `awaitClose` handlers are where `unregisterService`/`stopServiceDiscovery` actually happen, so
     * a cancel that is not joined leaves mDNS still advertising.
     */
    private class SessionRuntime(
        parent: CoroutineScope,
    ) {
        val job = SupervisorJob(parent.coroutineContext[Job])
        val scope = CoroutineScope(parent.coroutineContext + job)
    }

    private var sessionRuntime: SessionRuntime? = null

    /**
     * True from the moment a discovery session asks the control plane to start until its teardown
     * has shut it down again.
     *
     * Deliberately not inferred from `sessionRuntime != null`: a teardown must know whether to call
     * [ControlSessionManager.shutdown] at all, and shutting down a manager that was never started
     * would publish `ControlState.ENDED` over a cold `IDLE` app.
     */
    private var controlPlaneStarted = false

    /** The single owner of teardown ordering and completion — see [SessionTeardownOwner]. */
    private val teardown = SessionTeardownOwner(scope)

    private var connectAttempted = false
    private var lastPeerHost: String? = null
    private var lastPeerPort: Int? = null

    /**
     * ARCHITECTURE §3's `IDLE -> DISCOVERING`. Rejected from every other state by [SessionFsm],
     * which is the point: this is the *only* way a first session starts.
     */
    fun startDiscovery() = beginDiscoverySession(SessionEvent.StartDiscovery, retireHere = true)

    /**
     * ARCHITECTURE §3's `DISCONNECTED -> DISCOVERING`, and the second half of `docs/STATUS.md` §4
     * problem 53: `SessionFsm` has always had this transition and **nothing ever emitted
     * `RetryRequested`**, so a rider whose reconnect budget ran out had no way back to discovery
     * short of force-quitting the app.
     *
     * **Deliberately a user action, never an automatic one.** PROTOCOL §10's ladder is the app's one
     * reconnect loop and it has a 120 s budget on purpose; re-entering discovery by itself once that
     * budget is spent would be an unbounded background loop wearing the radio for a peer that may
     * simply be switched off. `DISCONNECTED` is ARCHITECTURE §3's "awaiting user", and this is the
     * user.
     *
     * The exhausted session is genuinely retired first — capture, the foreground service, its
     * listener, its collectors and its control manager all go — and the new one is a new *discovery*
     * session in the full sense of PROTOCOL §4.4: a fresh `revision_epoch`, an empty peer inbox, a
     * fresh peer list. The retirement is not done *here*: `RetryRequested` is one of ARCHITECTURE
     * §3 rule 3's two deliberate ends, so [SessionFsm] emits
     * [Effect.ReleaseAudioAndStopForegroundService] for it and [runEffect] has already retired the
     * session by the time [beginDiscoverySession] resumes — which is why it passes `retireHere =
     * false`. One owner, reached two ways, never two owners.
     */
    fun retryDiscovery() = beginDiscoverySession(SessionEvent.RetryRequested, retireHere = false)

    /**
     * The user ending the ride from **this** phone (ARCHITECTURE §3's `UserEnded`), as opposed to the
     * peer's `BYE` that `SessionGate` already turns into the same `ENDING`.
     *
     * Legal from `CONNECTED`, `RIDE_ACTIVE`, `RECONNECTING` and `DISCONNECTED`; rejected and logged
     * anywhere else. Everything after the transition is `ENDING`'s one effect (see [runEffect]):
     * release capture, stop the foreground service, retire the session, and only then tell the FSM
     * the teardown is complete.
     */
    fun endSession() {
        applyEvent(SessionEvent.UserEnded)
    }

    /**
     * ARCHITECTURE §3's `CONNECTED -> RIDE_ACTIVE` (Phase 7, ADR-028): the user's explicit "start
     * the ride" action, and until now the FSM's one transition with no production emitter
     * (`docs/STATUS.md`'s "Current phase" note). Legal only from `CONNECTED`; [SessionFsm] rejects
     * and logs it from anywhere else, so a Ride Mode screen that only renders while
     * `status == RIDE_ACTIVE` (or `RECONNECTING` returning to it) can never be reached except
     * through this call.
     *
     * Deliberately just an FSM event. Nothing here opens capture, starts voice or touches the
     * player — `RIDE_ACTIVE` only *permits* those, exactly as `CONNECTED` already does (ARCHITECTURE
     * §6.4's own readiness gate is what actually opens the microphone, on its own explicit tap).
     */
    fun startRide() {
        if (!applyEvent(SessionEvent.StartRide)) return
        // Independent-review round 5, Blocker 1: the accepted ride epoch is minted **and published**
        // in one step, and a Start Ride hands off no work of its own. See `RideEpochBox`.
        rideSegment?.nextRideEpoch()
    }

    /**
     * ARCHITECTURE §3's `RIDE_ACTIVE -> CONNECTED` (Phase 7, ADR-028) — the mirror of [startRide].
     * **Not** the ADR-026 `ENDING -> IDLE` teardown: this exits Ride Mode back to the pre-ride/
     * diagnostics screen while the session, pairing and control connection all stay alive, exactly
     * as [SessionFsm] already defines the transition. The user's separate "disconnect the whole
     * session" action remains [endSession], unchanged, and is what actually reaches
     * [SessionTeardownOwner]'s teardown path. Legal only from `RIDE_ACTIVE`; rejected and logged
     * from anywhere else.
     */
    fun endRide() {
        if (!applyEvent(SessionEvent.EndRide)) return
        // The FSM transition is proved **first**, so a rejected End Ride (from `CONNECTED`, say)
        // cannot clear a ride's playback authority; the ride-segment call then follows synchronously,
        // on this same thread, with no suspension between the two. Android needs no post-suspension
        // ownership proof here for that reason — `endRideSegment`'s epoch check is the mirror of the
        // one iOS genuinely needs, where the call has to cross an actor boundary.
        //
        // Independent-review round 4, Blocker 1: the outcome is counted rather than discarded, so the
        // "a newer ride already owned live authority" case is observable here too. In production on
        // this platform it cannot occur — this call is synchronous and the epoch was assigned one
        // statement ago — and [supersededEndRideCount] staying zero is what says so, rather than an
        // assumption that it must.
        val owner = rideSegment ?: return
        val outcome = owner.endRideSegment(owner.nextRideEpoch())
        if (outcome == RideBoundaryOutcome.SUPERSEDED_BY_LIVE_RIDE_AUTHORITY) supersededEndRideCount += 1
    }

    /**
     * How many End Ride boundaries the ride-segment owner refused because a strictly newer ride had
     * already established synchronisation authority of its own (independent-review round 4,
     * Blocker 1). The mirror of iOS's `RideSegmentLifecycle.supersededEndRideCount`.
     */
    var supersededEndRideCount: Int = 0
        private set

    private fun beginDiscoverySession(
        event: SessionEvent,
        retireHere: Boolean,
    ) {
        if (!applyEvent(event)) return
        // `StartDiscovery` carries no FSM effect, so the (from a cold `IDLE`, empty) retirement
        // happens here; `RetryRequested` carries the deliberate-end effect and [runEffect] has
        // already done it, synchronously, inside the `applyEvent` above. Either way the successor
        // waits on the one owner's latest job rather than on a reference of its own.
        if (retireHere) retireSession(SessionEnd.DISCOVERY_RESTART)
        val previousSession = teardown.pending
        connectAttempted = false
        // ADR-012 Amendment A3: one more unsolicited alert per class for the new discovery session.
        security.alerts { newDiscoverySession() }
        _discoveredPeers.value = emptyList()
        _discoveryCount.value = 0
        // PROTOCOL §4.4's revision is per sender per **session**, so a new discovery session restarts
        // the numbering — and the peer's held state goes with it, since it belonged to the old one.
        //
        // ADR-021 Amendment A7: the restart is *announced*. A fresh epoch is what tells the peer that
        // the numbers it is about to see belong to a new counter, so its held floor — which it keeps
        // across a reconnect on purpose — does not silently refuse every one of them. Minting it in
        // the same statement that resets the counter is the invariant: the two cannot drift apart.
        audioStatePublisher.resetForNewSession(AudioStateEpochGenerator.generate())
        peerAudioStateInbox.reset()
        _peerAudioState.value = null
        _lastIntercomRefusal.value = null

        controlPlaneStarted = true
        val runtime = SessionRuntime(scope)
        sessionRuntime = runtime
        runtime.scope.launch {
            // **Nothing shared is touched until the previous session is terminal.** The control
            // manager, the mDNS advertiser and the browser are one instance each for the whole
            // process, so a teardown still in flight would otherwise un-latch what this session has
            // just latched — `shutdown()` setting `isShutDown` and closing the listener that
            // `startListening` below had already bound is the worst of them, and it leaves the new
            // session permanently unable to accept a connection.
            previousSession?.join()
            launch {
                controlSessionManager.events.collect { event -> handleControlEvent(event) }
            }
            val port = controlSessionManager.startListening(localIdentity)
            launch {
                // The Bonjour/mDNS instance name is derived from the rotating discovery
                // handle inside NsdDiscoveryController.advertise() itself — never the device
                // model/name (this session's brief §6) — so no name is passed in here.
                discovery.advertise(port).collect { advertiseState ->
                    logger.debug("SessionCoordinator", "advertise: $advertiseState")
                }
            }
            launch {
                discovery.browse().collect { event -> handleDiscoveryEvent(event) }
            }
        }
    }

    fun cancelDiscovery() {
        if (!applyEvent(SessionEvent.CancelDiscovery)) return
        retireSession(SessionEnd.DISCOVERY_RESTART)
        _discoveredPeers.value = emptyList()
    }

    /**
     * Why a session is being retired: the two facts that differ between the paths, and nothing else.
     * The teardown *steps* are identical in all three — that is the point of there being one owner.
     */
    private enum class SessionEnd(
        /**
         * ARCHITECTURE §3 rule 3's deliberate end. The foreground service is stopped once — and only
         * once — capture release is proven. Capture itself is released on every path (there is
         * simply none to release before the trust gate); the foreground service is what the rule is
         * actually about, because stopping it over an unproven release orphans the microphone.
         */
        val stopsForegroundService: Boolean,
        /** Only `ENDING` has an `IDLE` to reach, so only `ENDING` has a `TeardownComplete` to emit. */
        val signalsTeardownComplete: Boolean,
    ) {
        /** `ENDING`: a peer `BYE`, the user ending the ride, or an acknowledged fatal error. */
        ENDING(stopsForegroundService = true, signalsTeardownComplete = true),

        /** `DISCONNECTED -> DISCOVERING`: rule 3's *other* deliberate end (see [SessionFsm]). */
        USER_RETRY(stopsForegroundService = true, signalsTeardownComplete = false),

        /**
         * Stop Discovery, and the (normally empty) retirement a cold Start Discovery performs.
         * Neither can have reached the trust gate, so there is no capture and no foreground service
         * to speak of — and rule 3 forbids touching the latter from here in any case.
         */
        DISCOVERY_RESTART(stopsForegroundService = false, signalsTeardownComplete = false),
    }

    /**
     * **Retires the current session and returns the job that completes when it is terminal.**
     *
     * Everything above the `teardown.retire` call runs **synchronously**, on the caller's stack,
     * before this function returns: after it, no field this coordinator holds belongs to the session
     * being retired, so nothing the asynchronous half does can reach a *successor's* voice
     * controller, sinks, runtime or diagnostics. Each captured reference is the ownership token for
     * its own object — no counter is invented, because the reference itself already answers "whose?"
     * exactly (ADR-024 Amendment A3's lesson, at the session layer).
     *
     * **Local termination never waits on the peer** (STATUS §4 problem 158, ADR-031 §1). Three of the
     * synchronous steps exist for that alone, and their order is the point:
     *
     * - [ControlSessionManager.beginShutdown] retires the session's authority first: the authenticated
     *   record is retired (every relay write still waiting on the peer returns at once, and nothing
     *   new can be written), the lifetime is latched against any late promotion, activation or
     *   reconnect, transfers and synchronised playback retire through the `LinkLost(USER_ENDED)` it
     *   announces, and the courtesy `BYE` and the close of the socket are *started* — bounded by the
     *   1 s deadline and running in parallel with everything below;
     * - the voice controller is told to stop **after** that, so its closing `VOICE_STATE` is refused at
     *   the relay rather than written, and capture release cannot queue behind a write the peer is
     *   not draining — it begins on the controller's own consumer immediately;
     * - the session runtime is cancelled here too, so its collectors, discovery flows and sends stop
     *   now rather than after the awaits below.
     *
     * The asynchronous half then, in order:
     *
     * 1. **awaits capture release**, then stops the foreground service if — and only if — the release
     *    is proven (problem 32; a `TimedOut` must never be read as proof);
     * 2. **joins** everything this session launched. Cancellation is a request, and
     *    `NsdDiscoveryController`'s `awaitClose` handlers — where mDNS is actually unregistered — run
     *    after it. Joining is the proof, and with authority retired nothing in the runtime can still be
     *    waiting on the peer;
     * 3. **shuts the control plane down**: joins the bounded `BYE`/close already under way, closes the
     *    listener, and un-latches the manager for reuse.
     *
     * Only when all three have returned may `TeardownComplete` be emitted, and [SessionTeardownOwner]
     * is what makes "only when" mean something — a successor joins the same job.
     */
    private fun retireSession(end: SessionEnd): Job {
        val endingVoice = voice
        val endingCoexistence = coexistence
        coexistenceGeneration?.let { endingCoexistence?.endLifetime(it) }
        coexistenceGeneration = null
        voiceControlGeneration = null
        if (endingVoice != null) {
            voice = null
            controlSessionManager.voice.sink = null
            controlSessionManager.audioState.sink = null
            _voiceDiagnostics.value = VoiceDiagnostics()
        }
        // Cancelled here rather than left to step 2 so that the controller's own teardown — which
        // legitimately emits more diagnostics as it stops — cannot publish another `AUDIO_STATE` for
        // a session that has already ended. The join in step 2 is what proves it has finished.
        voiceDiagnosticsJob?.cancel()
        voiceDiagnosticsJob = null
        val endingRuntime = sessionRuntime
        sessionRuntime = null
        val endingControlPlane = controlPlaneStarted
        controlPlaneStarted = false
        // ADR-031 §1, in this order: authority, then the microphone, then everything else the session
        // launched — none of it waiting on the peer. See this function's doc for why the order matters.
        if (endingControlPlane) controlSessionManager.beginShutdown()
        endingVoice?.stop()
        endingRuntime?.job?.cancel()

        return teardown.retire {
            // Ending a lifetime can enqueue an exact-volume restore or a Mode D resume. It belongs
            // to this session just as much as capture release does, so terminal teardown joins it
            // before a successor may start.
            endingCoexistence?.awaitLifetimeEnded()
            val release = endingVoice?.let { releaseAndShutdown(it) } ?: StopReleaseResult.AlreadyReleased
            if (end.stopsForegroundService) {
                when (release) {
                    StopReleaseResult.Released, StopReleaseResult.AlreadyReleased -> foregroundService.stop()
                    StopReleaseResult.TimedOut ->
                        logger.warn(
                            "SessionCoordinator",
                            "audio release timed out on a deliberate end; leaving the foreground service running",
                        )
                }
            }
            endingRuntime?.job?.cancelAndJoin()
            if (endingControlPlane) controlSessionManager.shutdown()
            if (end.signalsTeardownComplete) {
                // The event name is now literally true: every effect above has returned, and the
                // only references to any of them were captured synchronously above, so no
                // continuation of this session exists to mutate whatever starts next.
                applyEvent(SessionEvent.TeardownComplete)
            }
        }
    }

    private fun handleDiscoveryEvent(event: DiscoveryEvent) {
        when (event) {
            is DiscoveryEvent.Found -> {
                _discoveredPeers.value = _discoveredPeers.value.filterNot { it.discoveryHandle == event.peer.discoveryHandle } + event.peer
                _discoveryCount.value += 1
                maybeConnect(event.peer)
            }
            is DiscoveryEvent.Updated -> {
                _discoveredPeers.value =
                    _discoveredPeers.value.map { if (it.discoveryHandle == event.peer.discoveryHandle) event.peer else it }
            }
            is DiscoveryEvent.Lost -> {
                _discoveredPeers.value = _discoveredPeers.value.filterNot { it.discoveryHandle == event.discoveryHandle }
            }
        }
    }

    /**
     * ARCHITECTURE §4.1: a discovered peer cannot be labelled "known" before a connection exists,
     * because the mDNS TXT record deliberately carries nothing durable (ADR-002 Amendment A1). So
     * the first discovered peer is dialled, and whether that ends in a silent trusted connect or a
     * pairing prompt is decided *after* the TLS handshake, by the SPKI pin.
     *
     * `PairingSucceeded` is no longer applied here. The session now sits in `PAIRING` until the
     * pin check or the two users resolve it.
     */
    private fun maybeConnect(peer: DiscoveredPeer) {
        if (connectAttempted) return
        if (_state.value.status != SessionStatus.DISCOVERING) return
        connectAttempted = true
        lastPeerHost = peer.host
        lastPeerPort = peer.port
        applyEvent(SessionEvent.PeerSelected)
        controlSessionManager.connectTo(peer.host, peer.port, localIdentity)
    }

    /**
     * Side effects first, then the one transition [SessionGate] says this event implies. The order
     * matters for pairing: the trusted-peer record is written before the session is allowed to
     * leave `PAIRING`, so there is no instant in which the app is past the trust gate with nothing
     * persisted behind it.
     *
     * `internal` rather than `private`: the seam this module's `ENDING`-effect test drives directly
     * (problem 32) rather than standing up a real `NsdManager`/TLS control connection just to reach
     * it — see `SessionCoordinatorEndingEffectTest` for why, and CLAUDE.md rule 8 for why this class,
     * not a test double, remains the one thing that decides what a control event means.
     */
    internal fun handleControlEvent(event: ControlEvent) {
        applySideEffects(event)
        SessionGate.sessionEventFor(event, _state.value.status)?.let { applyEvent(it) }
        // Only after the FSM has been moved: `beginReconnect` requires RECONNECTING, which is
        // exactly what the transition above establishes.
        if (event is ControlEvent.LinkLost && event.reason == ControlLinkLossReason.NETWORK) {
            beginReconnectIfPossible()
        }
    }

    private fun applySideEffects(event: ControlEvent) {
        when (event) {
            is ControlEvent.PeerTrusted ->
                // ARCHITECTURE §4.3's silent connect: the stored pin matched, so no code and no
                // prompt — but this, not `Connected`, is what passes the trust gate.
                logger.info("SessionCoordinator", "known peer ${event.remotePeerId}, silent connect")
            is ControlEvent.PairingRequired ->
                logger.info("SessionCoordinator", "pairing required with ${event.remotePeerId}")
            is ControlEvent.PairingSucceeded -> {
                // PairingExchange already wrote the pin, exactly once and only after both users
                // confirmed; this refreshes `last_seen_at` on that same record. `touch`, never
                // `remember`: this event is consumed asynchronously, and if the user forgot the phone
                // in between, a `remember` here would bring the revoked pin back (SEC-007).
                trustedPeers.touch(event.peer.peerId, event.peer.identitySpkiSha256, environment.nowEpochSeconds())
                security.trustChanged()
                logger.info("SessionCoordinator", "paired with ${event.peer.peerId} (${event.peer.identitySpkiSha256})")
            }
            is ControlEvent.PairingFailed -> security.alerts { solicited(event.code) }
            is ControlEvent.HandshakeRefused -> {
                // pin_mismatch is the one that must never be quietly retried (ADR-012): it means
                // the key behind a familiar peer_id changed, which is either a reinstall or an
                // attack, and only the user can tell those apart. This phone's own dial, so always
                // a candidate for the screen.
                security.alerts { solicited(event.code) }
                logger.warn("SessionCoordinator", "handshake refused: ${event.code}")
            }
            is ControlEvent.UnsolicitedHandshakeRefused -> {
                // A connection that reached this phone (ADR-012 Amendment A3): logged and counted
                // every time, shown at most once per class per discovery session, never a transition.
                security.alerts { unsolicited(event.code) }
                logger.warn("SessionCoordinator", "inbound handshake refused: ${event.code}")
            }
            is ControlEvent.Connected -> {
                attachVoice(event.isLocalLeader, event.authGeneration)
                // PROTOCOL §4.4 names `CONNECTED` as one of the two moments an `AUDIO_STATE` is sent
                // regardless of whether anything changed: a peer that has just connected has never
                // seen any of our state, so "nothing changed" is not a reason to stay silent.
                publishAudioState(force = true)
            }
            is ControlEvent.LinkLost -> {
                // PROTOCOL §7.8: media goes, the capture device stays (ARCHITECTURE §6.3/§6.4), and
                // nothing is retried here — §10's control ladder is the app's only reconnect loop.
                //
                // A BYE's own release is **not** started here (this phase's final hardening pass,
                // problem 32): `handleControlEvent` applies the FSM transition this same event
                // implies right after this method returns, and BYE always drives CONNECTED/
                // RIDE_ACTIVE/RECONNECTING to ENDING (SessionFsm), whose own effect
                // (`ReleaseAudioAndStopForegroundService`, below) is the **one** owner of the release
                // -> foreground-service-stop -> teardown order. A second, eager, fire-and-forget
                // release here raced that ordering and could tell the platform capture was safe to
                // reclaim before it actually was.
                // The generation the event names, never a live read (STATUS §4 problem 60). This
                // consumer is asynchronous with respect to `endConnection`, and an inbound promotion
                // can authenticate a successor without passing through it at all, so by the time
                // this runs the controller's mailbox may already hold the *successor's* admitted
                // frames. Naming the retired lifetime is what stops this discarding them.
                voice?.let { controller ->
                    logger.info(
                        INTERCOM_LOG_TAG,
                        "voice control link lost (retired control generation ${event.retiredAuthGeneration ?: "none"}); capture kept",
                    )
                    controller.onControlLinkLost(event.retiredAuthGeneration)
                }
            }
            ControlEvent.DuplicateConnectionClosed,
            ControlEvent.ReconnectBudgetExhausted,
            -> Unit
        }
    }

    /**
     * Creates the voice subsystem for a session that has **just** passed the trust gate, and only
     * then. Idempotent across a reconnect: `Connected` fires again after
     * `ReconnectSucceeded`, and the existing controller is the right one to keep — it still holds the
     * open capture device for this ride segment, which a fresh one would have to reopen.
     */
    private fun attachVoice(
        isLocalLeader: Boolean,
        authGeneration: Long,
    ) {
        // Read once, here, and compared (never used to relabel) in `updateCoexistence` — see
        // `voiceControlGeneration`'s own doc.
        voiceControlGeneration = authGeneration
        if (voice != null) {
            coexistenceGeneration = coexistence?.beginLifetime(_intercomPolicy.value)
            // Deliberately **not** seeded from `_voiceDiagnostics.value` here: that projection can
            // still be a predecessor's, and `updateCoexistence`'s provenance check would refuse it
            // anyway. This generation starts neutral; the persistent collector below applies its own
            // genuine diagnostics once they arrive (Phase 6 review blocker 2; ADR-027 Amendment A1).
            // One Connected event supplies authority and the §7.8 rebuild opportunity. The reducer
            // handles pending Start intent and consent without consulting a diagnostics projection.
            logger.info(INTERCOM_LOG_TAG, "voice re-authenticated under control generation $authGeneration (rebuild opportunity)")
            voice?.controlAuthenticated(authGeneration)
            return
        }
        val controller = buildVoiceController(isLocalLeader)
        voice = controller
        controlSessionManager.voice.sink = controller
        controlSessionManager.audioState.sink =
            AudioStateSink { message ->
                // PROTOCOL §4.4's revision rule lives in the shared `AudioStateInbox`: anything not
                // strictly greater than what we hold is dropped, so reordering cannot resurrect a
                // stale route and a retransmit changes nothing.
                if (peerAudioStateInbox.accept(message)) _peerAudioState.value = message
            }
        controller.selectPolicy(_intercomPolicy.value)
        // The lifetime this controller was born under, as an input like every other
        // control-lifetime fact the table holds (ADR-020 Amendment A11). A first-ever press before
        // this point reads the live generation itself; this is for the press that arrives after a
        // boundary, whose own tap-time read can only ever be honest about the gap it was pressed in.
        controller.controlAuthenticated(authGeneration)
        coexistenceGeneration = coexistence?.beginLifetime(_intercomPolicy.value)
        // On the session's own runtime, not the app scope: this collector publishes `AUDIO_STATE`,
        // so a teardown has to be able to prove it has *stopped*, not merely that it was asked to.
        voiceDiagnosticsJob =
            (sessionRuntime?.scope ?: scope).launch {
                controller.diagnostics.collect { diagnostics ->
                    _voiceDiagnostics.value = diagnostics
                    coexistenceGeneration?.let { generation -> updateCoexistence(generation, diagnostics) }
                    // Every observable audio change publishes, and the publisher itself decides
                    // whether there is anything new to say — which is what makes `revision` mean "the
                    // state changed" rather than "a callback fired".
                    publishAudioState(force = false)
                }
            }
        logger.info("SessionCoordinator", "voice subsystem attached (offerer=$isLocalLeader)")
    }

    private fun updateCoexistence(
        generation: Long,
        diagnostics: VoiceDiagnostics,
    ) {
        // Provenance gate (Phase 6 review blocker 2; ADR-027 Amendment A1). `diagnostics` is stamped,
        // at production time inside `VoiceController.publishDiagnostics`, with the control lifetime
        // that owned `VoiceNegotiationState` when it was computed (ADR-020 rule 23's own
        // `negotiationControlGeneration`) — never re-derived here. A snapshot whose provenance does
        // not match the control lifetime this coexistence generation was begun under is a
        // predecessor's (or not-yet-owned) state and is refused rather than relabelled as this
        // generation's: `VoiceController` is retained across a reconnect and keeps publishing to the
        // one collector `attachVoice` set up on first construction, so this check — not which
        // reconnect branch happened to run — is what stops a stale duck, pause or resume crossing a
        // control-lifetime boundary.
        if (diagnostics.controlGeneration != voiceControlGeneration) {
            staleVoiceDiagnosticsCount += 1
            return
        }
        coexistence?.updateVoice(
            generation = generation,
            available = diagnostics.status != VoiceStatus.FAILED,
            localSpeechActive = diagnostics.localSpeechActivity == SpeechActivity.ACTIVE,
            peerSpeechActive = diagnostics.peerSpeechActivity == SpeechActivity.ACTIVE,
            speechActivityAvailable =
                diagnostics.localSpeechActivity != SpeechActivity.UNAVAILABLE ||
                    diagnostics.peerSpeechActivity != SpeechActivity.UNAVAILABLE,
            routeState = diagnostics.route.routeState,
            interrupted = diagnostics.route.interrupted,
            transitionTimedOut = diagnostics.route.lastTransitionTimedOut,
        )
    }

    /**
     * **The one release path, and it is awaited** (this phase's final hardening pass, problem 32).
     *
     * [retireSession] calls it with the controller it captured synchronously, so this can never be
     * handed a *successor's* controller — which is exactly what the old fire-and-forget
     * `releaseVoice()` could do once `ENDING -> IDLE` became reachable, and why that function is
     * gone rather than kept "for safety".
     *
     * [VoiceController.stopAndAwaitRelease] is itself bounded (Issue 2) — a timeout is surfaced to
     * the caller rather than silently treated as success — and [VoiceController.shutdown] still runs
     * afterward regardless, because this controller is being torn down either way and its tasks must
     * not be leaked.
     *
     * This phase's closure-audit follow-up (problem 39): `stopAndAwaitRelease()`'s result is captured
     * *before* [VoiceController.shutdown] runs, but [shutdown] is not a second, independent wait — it
     * is a second caller of the exact same [pendingStopCompletions][VoiceController.pendingStopCompletionCount]
     * signal `stopAndAwaitRelease()` uses, with no caller-side timeout of its own (ADR-021 Amendment
     * A4). So when `stopAndAwaitRelease()` returns [StopReleaseResult.TimedOut], the waiter it gave up
     * on has already been removed from that shared list (`stopAndAwaitRelease`'s own timeout path) —
     * and `shutdown()`, called immediately after, registers its **own** waiter on the same list and
     * suspends until the *same* in-flight `StopRequested` application (the one `stopAndAwaitRelease()`
     * was still waiting on) finishes running, including its `ReleaseLocalAudio` action if there was
     * one. By the time `shutdown()` returns below, that release is therefore proven complete — not
     * merely "no longer timed out", but actually done — so a stale `TimedOut` must not survive past
     * this point: reporting it to [retireSession] would leave `RideForegroundService` running forever
     * over a release that has already finished (the exact orphan-service failure mode
     * [StopReleaseResult] exists to make impossible to reach on purpose, now closed for the one path
     * that was still reaching it by accident). [StopReleaseResult.AlreadyReleased] needs no such
     * promotion: it means `stopAndAwaitRelease()` found nothing to release in the first place, so
     * `shutdown()` never registered a waiter for it either.
     */
    private suspend fun releaseAndShutdown(controller: VoiceController): StopReleaseResult {
        val initialResult = controller.stopAndAwaitRelease()
        controller.shutdown()
        return if (initialResult == StopReleaseResult.TimedOut) StopReleaseResult.Released else initialResult
    }

    /**
     * Sends `AUDIO_STATE` if there is anything new to say (PROTOCOL §4.4).
     *
     * The `revision` is [AudioStatePublisher]'s — strictly increasing, per sender per session, and
     * **not** reset by a reconnect or a voice rebuild, so a peer can always tell a newer route from an
     * older one. `force` is for the two moments §4.4 names explicitly: reaching `CONNECTED`, and ride
     * start.
     *
     * The route comes from the voice controller's diagnostics when one exists and is the default
     * unknown snapshot otherwise, which is the honest answer before the intercom has been started:
     * the platform has told us nothing about a route we have not asked for.
     */
    private fun publishAudioState(force: Boolean) {
        val route = voice?.let { _voiceDiagnostics.value.route } ?: AudioRouteSnapshot()
        val mode = _intercomPolicy.value.intercomWireMode
        val message =
            if (force) {
                audioStatePublisher.forceNext(route, mode)
            } else {
                audioStatePublisher.next(route, mode) ?: return
            }
        // The session's own runtime, so the send is one of the continuations a teardown joins rather
        // than one it merely outlives. The epoch fence below still stands on its own — it is what
        // covers a publish raised outside any session at all, e.g. a mode change from `IDLE`.
        (sessionRuntime?.scope ?: scope).launch {
            // ADR-021 Amendment A7 §4, which is ADR-024 Amendment A3/A5's rule applied outbound:
            // **authorised to build is not authorised to send.** The revision above was committed
            // synchronously, but the write below happens after a dispatch, and `startDiscovery` can
            // land in that gap — retiring this message's whole sender lifetime. Sending it anyway
            // would announce a dead epoch on the successor's connection, and a peer that adopted it
            // would then treat the *live* lifetime's first frame as yet another new epoch.
            //
            // The check is deliberately on the epoch and not on the control session: a reconnect
            // does **not** end this lifetime, and §4.4 requires our current audio state to reach the
            // peer on the new connection.
            if (message.revisionEpoch != audioStatePublisher.currentEpoch) return@launch
            controlSessionManager.audioState.send(message)
        }
    }

    private fun beginReconnectIfPossible() {
        val host = lastPeerHost
        val port = lastPeerPort
        if (host == null || port == null || _state.value.status != SessionStatus.RECONNECTING) return
        controlSessionManager.beginReconnect(localIdentity, host, port)
    }

    /**
     * `internal` for the same reason as [handleControlEvent] — the test-seam an `ENDING`-effect test
     * uses to walk this FSM to `CONNECTED` without a real discovery/control session (problem 32).
     *
     * @return true if the event produced a real transition, false if it was rejected or ignored.
     */
    internal fun applyEvent(event: SessionEvent): Boolean {
        val current = _state.value
        return when (val result = SessionFsm.transition(current, event)) {
            is FsmResult.Transitioned -> {
                _state.value = result.newState
                result.effects.forEach { effect -> runEffect(effect, result.newState) }
                true
            }
            is FsmResult.Rejected -> {
                logger.warn("SessionCoordinator", "rejected $event from ${current.status}")
                false
            }
            is FsmResult.Ignored -> {
                logger.debug("SessionCoordinator", "ignored $event from ${current.status}: ${result.reason}")
                false
            }
        }
    }

    /**
     * @param newState the state this transition produced. Passed rather than re-read: which
     *   deliberate end an [Effect.ReleaseAudioAndStopForegroundService] belongs to is a property of
     *   *this* transition, and asking a mutable field for it later is the shape ADR-024 Amendment A7
     *   and ADR-025 are both about.
     */
    private fun runEffect(
        effect: Effect,
        newState: FsmState,
    ) {
        when (effect) {
            is Effect.LogTransition ->
                logger.info("SessionCoordinator", "${effect.from.status} -> ${effect.to.status} (${effect.trigger})")
            is Effect.ReleaseAudioAndStopForegroundService -> {
                // This phase's final hardening pass, problem 32 made this the **one** owner of the
                // `ENDING` order (ARCHITECTURE §6.4): release is awaited to a proven result first;
                // the foreground service is stopped only when that result is not a timeout; and the
                // session teardown (control/discovery) always runs last.
                //
                // `docs/STATUS.md` §4 problem 53 adds the step that was missing after all of that —
                // `TeardownComplete`, the only event that opens `ENDING -> IDLE`, which nothing in
                // the app had ever emitted. It is emitted by [retireSession], as the last statement
                // of the same job that performs the teardown, which is what makes the event name
                // true rather than merely plausible: the alternative — emit here and let the cleanup
                // trail behind — is the successor race this pass exists to close.
                logger.info("SessionCoordinator", "release audio + stop foreground service")
                retireSession(
                    if (newState.status == SessionStatus.ENDING) SessionEnd.ENDING else SessionEnd.USER_RETRY,
                )
            }
        }
    }
}
