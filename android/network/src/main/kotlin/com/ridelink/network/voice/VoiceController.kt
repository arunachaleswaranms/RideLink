package com.ridelink.network.voice

import com.ridelink.core.audiopolicy.AudioRouteSnapshot
import com.ridelink.core.audiopolicy.IntercomAction
import com.ridelink.core.audiopolicy.IntercomCommandMailbox
import com.ridelink.core.audiopolicy.IntercomInput
import com.ridelink.core.audiopolicy.IntercomMode
import com.ridelink.core.audiopolicy.IntercomOutcome
import com.ridelink.core.audiopolicy.IntercomPolicy
import com.ridelink.core.audiopolicy.IntercomTransmission
import com.ridelink.core.audiopolicy.SpeechActivity
import com.ridelink.core.audiopolicy.TransmissionState
import com.ridelink.core.audiopolicy.VoiceFailure
import com.ridelink.core.protocol.VoiceMode
import com.ridelink.core.protocol.VoiceSessionId
import com.ridelink.core.protocol.VoiceSignal
import com.ridelink.core.protocol.VoiceWireState
import com.ridelink.core.voice.AudioProcessingConfig
import com.ridelink.core.voice.IceCandidateType
import com.ridelink.core.voice.MediaTransportState
import com.ridelink.core.voice.PendingCandidates
import com.ridelink.core.voice.RemoteCandidate
import com.ridelink.core.voice.SdpKind
import com.ridelink.core.voice.VoiceAction
import com.ridelink.core.voice.VoiceAudioSession
import com.ridelink.core.voice.VoiceAudioSessionFailure
import com.ridelink.core.voice.VoiceEngine
import com.ridelink.core.voice.VoiceEngineConfig
import com.ridelink.core.voice.VoiceEngineDiagnostics
import com.ridelink.core.voice.VoiceEngineEvent
import com.ridelink.core.voice.VoiceInput
import com.ridelink.core.voice.VoiceInputMailbox
import com.ridelink.core.voice.VoiceMailboxOutcome
import com.ridelink.core.voice.VoiceNegotiation
import com.ridelink.core.voice.VoiceNegotiationState
import com.ridelink.core.voice.VoiceRole
import com.ridelink.core.voice.VoiceSetupMark
import com.ridelink.core.voice.VoiceSetupTimeline
import com.ridelink.core.voice.VoiceSetupTimer
import com.ridelink.core.voice.VoiceSignalDropReason
import com.ridelink.core.voice.VoiceSignalSink
import com.ridelink.core.voice.VoiceSignalTransport
import com.ridelink.core.voice.VoiceStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import com.ridelink.core.audiopolicy.peerSpeechActivity as peerSpeechActivityFor

/** FR-023 voice diagnostics, as one observable value. Contains nothing PROTOCOL §7.7 forbids. */
data class VoiceDiagnostics(
    val status: VoiceStatus = VoiceStatus.IDLE,
    val role: VoiceRole? = null,
    /** Redacted to 6 characters, per the ARCHITECTURE §11 rule for ephemeral hex identifiers. */
    val voiceSessionPrefix: String? = null,
    /**
     * What `VOICE_STATE.mic_muted` reports: this peer is transmitting silence (PROTOCOL §7.4). Under
     * PTT it is `true` whenever the button is not held, which is correct on the wire and is why the UI
     * shows [userMuted] separately — "not talking right now" and "muted" are different things to a user.
     */
    val micMuted: Boolean = false,
    val mode: VoiceMode = VoiceMode.CONTINUOUS,
    /** ARCHITECTURE §6.3's policy object, as selected. Never five code paths — see [IntercomPolicy]. */
    val policy: IntercomPolicy = IntercomPolicy.DEFAULT,
    /** `AUDIO_STATE.intercom_mode` (PROTOCOL §4.4). Four values, unlike [mode]'s three (ADR-021 §3). */
    val intercomMode: IntercomMode = IntercomPolicy.DEFAULT.intercomWireMode,
    /** Whether outbound audio is flowing **right now**. The gate's whole output. */
    val transmitting: Boolean = false,
    /** Whether the peer's last accepted `VOICE_STATE` says its outbound track is carrying speech. */
    val peerTransmitting: Boolean = false,
    /**
     * This device's honest [SpeechActivity] (`TransmissionState.speechActivity`) — deliberately a
     * separate field from [transmitting], which answers "may audio leave" and nothing about whether
     * anyone is actually talking (Phase 6 review blocker 1; ADR-027 Amendment A1).
     */
    val localSpeechActivity: SpeechActivity = SpeechActivity.UNAVAILABLE,
    /** The peer's honest [SpeechActivity], from [peerSpeechActivityFor] — never `mic_muted` alone. */
    val peerSpeechActivity: SpeechActivity = SpeechActivity.UNAVAILABLE,
    /**
     * The authenticated control lifetime [VoiceNegotiationState.negotiationControlGeneration] owned
     * this negotiation under when this snapshot was produced — `null` when nothing owns it. Carried
     * so a consumer that outlives a reconnect (`SessionCoordinator`'s coexistence forwarding) can
     * refuse a snapshot whose provenance predates the control lifetime it is being asked to represent,
     * rather than relabelling it under whatever generation happens to be current at the point the
     * snapshot is consumed (Phase 6 review blocker 2; ADR-027 Amendment A1). Stamped once here, at
     * production time, and never re-derived downstream.
     */
    val controlGeneration: Long? = null,
    /** The PTT control's current position, for the UI to reflect back at the user. */
    val pttHeld: Boolean = false,
    /** The user's own Mute toggle, as distinct from [micMuted]. Survives a policy change. */
    val userMuted: Boolean = false,
    /**
     * False for as long as no microphone-driven input level exists on this platform, which is
     * **currently always** — see [com.ridelink.core.audiopolicy.TransmissionGate.Vox] and ADR-021 §6.
     * Surfaced rather than hidden, because selecting Mode B while this is false means the VOX gate can
     * never open and the user is entitled to be told that rather than to discover it by silence.
     */
    val voxLevelSourceAvailable: Boolean = false,
    /**
     * Software setup timing (PROTOCOL §7.8 / TEST_PLAN V-01). **Not latency** — see
     * [VoiceSetupTimeline]'s own doc. Mouth-to-ear latency is A-09/V-11 and requires hardware.
     */
    val setup: VoiceSetupTimeline = VoiceSetupTimeline(),
    /** The last named reason the intercom could not run. Never a generic "connection failed" (§41). */
    val lastFailure: VoiceFailure? = null,
    val peerReportedState: VoiceWireState = VoiceWireState.IDLE,
    val peerRequestedVoice: Boolean = false,
    val localAudioOpen: Boolean = false,
    val engine: VoiceEngineDiagnostics = VoiceEngineDiagnostics(),
    val route: AudioRouteSnapshot = AudioRouteSnapshot(),
    val queuedCandidates: Int = 0,
    val droppedQueuedCandidates: Int = 0,
    /** Counted by reason, so "why did voice not come up" has an answer that is not a guess. */
    val droppedSignals: Map<VoiceSignalDropReason, Int> = emptyMap(),
    /** How many times the media transport has been rebuilt in this control session (§7.8). */
    val rebuildCount: Int = 0,
    /**
     * True if any candidate type other than `host` was ever gathered or received. PROTOCOL §7.6
     * configures an empty ICE server list, so this must stay false — it is surfaced rather than
     * asserted because a false alarm on a ride is better than a crash.
     */
    val unexpectedCandidateTypeSeen: Boolean = false,
)

/**
 * What [VoiceController.stopAndAwaitRelease] actually settled as, so a caller can never mistake a
 * failure-protection timeout for proof that capture was released (this phase's final hardening
 * pass, Issue 2).
 */
sealed interface StopReleaseResult {
    /** `StopRequested` ran to completion and there was a capture path to release; it is released now. */
    data object Released : StopReleaseResult

    /** There was nothing to release — voice was never started, or it was already released. */
    data object AlreadyReleased : StopReleaseResult

    /**
     * [VoiceController.STOP_AWAIT_TIMEOUT_MS] elapsed before `StopRequested` finished running.
     * **Not** a release: `engine.release()`/`audioSession.close()` may still be in flight, or stuck.
     * A caller that stops the Android microphone foreground service on this result would be doing
     * so on unproven release — exactly the orphan-service failure mode this type exists to make
     * impossible to reach by accident.
     */
    data object TimedOut : StopReleaseResult
}

/** ADR-020: 16 CSPRNG bytes as 32 lowercase hex, fresh per negotiation (PROTOCOL §7.2). */
object VoiceSessionIdGenerator {
    private const val BYTES = 16
    private val random = SecureRandom()

    fun generate(): VoiceSessionId {
        val bytes = ByteArray(BYTES)
        random.nextBytes(bytes)
        return VoiceSessionId(bytes.joinToString("") { "%02x".format(it) })
    }
}

/**
 * Owns one voice session's WebRTC lifecycle, and nothing else.
 *
 * **What it owns:** the peer connection's creation and disposal, the local capture/audio-session
 * handle, the negotiation state (via the pure [VoiceNegotiation] table), the bounded trickle-ICE
 * queue, mute, and the FR-023 voice diagnostics.
 *
 * **What it deliberately does not own:** RideLink trust, the global session FSM, discovery, peer
 * identity persistence, music, and navigation. `SessionCoordinator` remains the single owner of
 * session state (CLAUDE.md rule 8) — it constructs this controller only for an authenticated
 * session, tells it when the control link goes, and tears it down on `ENDING`.
 *
 * **Every decision is in the pure table, not here.** This class is a driver: it turns inputs into
 * [VoiceInput], applies the [VoiceAction]s that come back, and reports. That division is the direct
 * lesson of ADR-019 and of STATUS §4 problem 20 — the Phase 1b security bug lived in a `when` that
 * no test suite could construct. `VoiceNegotiation` is exhausted by shared vectors on both
 * platforms; what is left here is effects.
 *
 * One controller per two-person session, enforced by there being exactly one construction site
 * (`AppContainer`) and by [start] being idempotent through the table.
 */
class VoiceController(
    private val scope: CoroutineScope,
    private val engine: VoiceEngine,
    private val audioSession: VoiceAudioSession,
    private val transport: VoiceSignalTransport,
    isLocalLeader: Boolean,
    private val localTrackId: String,
    private val audioProcessing: AudioProcessingConfig = AudioProcessingConfig(),
    /**
     * Monotonic microseconds, for [VoiceSetupTimeline] and nothing else. A parameter rather than a
     * clock read here, so the timings are deterministic in a test and CLAUDE.md rule 5 holds.
     */
    private val monotonicNowUs: () -> Long = { 0 },
    private val newVoiceSessionId: () -> VoiceSessionId = { VoiceSessionIdGenerator.generate() },
) : VoiceSignalSink {
    /**
     * [stopAndAwaitRelease]'s failure-protection window. A `var`, not a constructor parameter —
     * [LongParameterList] is already at this class's detekt threshold — so a test (in this module or
     * `app`'s `SessionCoordinator` integration test) can set it directly and prove
     * [StopReleaseResult.TimedOut] deterministically and fast rather than waiting out the real five
     * seconds. Production code has no reason to touch this; it exists for tests.
     */
    var stopAwaitTimeoutMs: Long = STOP_AWAIT_TIMEOUT_MS
    private var state = VoiceNegotiationState(role = VoiceRole.forLeadership(isLocalLeader))
    private val pending = PendingCandidates()
    private val dropCounts = mutableMapOf<VoiceSignalDropReason, Int>()
    private var rebuildCount = 0
    private var unexpectedCandidateSeen = false
    private var setup = VoiceSetupTimeline()
    private var lastFailure: VoiceFailure? = null

    /**
     * A diagnostics/coexistence projection of the last *accepted* peer state. It is updated only
     * after [VoiceNegotiation] accepts the generation-bound signal, never directly from the wire.
     */
    private var peerTransmitting = false

    /**
     * The peer's own honest [SpeechActivity], derived from their last accepted `VOICE_STATE.mode`
     * and [peerTransmitting] together — never from [peerTransmitting] alone, which for a continuous
     * peer (Mode A/D) means nothing about speech (Phase 6 review blocker 1).
     */
    private var peerSpeechActivity = SpeechActivity.UNAVAILABLE

    /**
     * The intercom transmission gate's state (ARCHITECTURE §6.3, ADR-021). Guarded by [mailboxLock]
     * along with both mailboxes, and mutated only by the single consumer in [drainMailboxes] — the
     * offer path never touches it.
     *
     * Starts at [IntercomPolicy.DEFAULT] — Mode C, by architecture rather than by measurement. The
     * owner (`SessionCoordinator`) calls [selectPolicy] immediately after construction with whatever
     * the user has actually chosen, so there is one source of that choice rather than a constructor
     * parameter and a setter that could disagree.
     */
    private var transmission = TransmissionState(policy = IntercomPolicy.DEFAULT)

    private val _diagnostics = MutableStateFlow(VoiceDiagnostics(role = state.role))
    val diagnostics: StateFlow<VoiceDiagnostics> = _diagnostics.asStateFlow()

    /**
     * Guards [mailbox], which is a plain (not thread-safe) data structure mutated from whatever
     * thread produced an input — the control read loop, a WebRTC callback, the UI — while [poll]
     * happens only on [consumerJob]. Every critical section here is an in-memory deque/map
     * operation, so this lock is never held across a suspension point and never blocks its caller
     * for any meaningful time — the property [submit] always had as an unbounded `Channel`.
     */
    private val mailboxLock = Any()
    private val mailbox = VoiceInputMailbox()

    /**
     * The intercom commands' own mailbox — bounded **by construction** at one slot per
     * [com.ridelink.core.audiopolicy.IntercomCommandKind], so no burst of PTT edges, mute taps or
     * policy switches can grow it (this phase's brief §38). Drained by the same single consumer as
     * [mailbox], which is what keeps a press and its release in order without a `Task`/coroutine per
     * event (§39).
     */
    private val intercomMailbox = IntercomCommandMailbox()

    /**
     * The only thing sent across threads now: a wake-up, not the input itself (that lives in
     * [mailbox]). Conflated, so a flood of producers rings the bell at most once between drains —
     * [consumerJob] always drains [mailbox] to empty on each wake, so nothing is lost by coalescing
     * the ring itself.
     */
    private val doorbell = Channel<Unit>(Channel.CONFLATED)
    private var consumerJob: Job? = null
    private var diagnosticsPollJob: Job? = null

    /**
     * Every outstanding [stopAndAwaitRelease] caller, guarded by [mailboxLock] alongside the mailboxes
     * it is keyed off. Several concurrent End presses are legal (idempotent), so this is a list rather
     * than a single slot — [apply] completes and clears all of them together the moment `StopRequested`
     * has finished running, whether or not it produced a [VoiceAction.ReleaseLocalAudio].
     */
    private val pendingStopCompletions = mutableListOf<CompletableDeferred<Unit>>()

    /**
     * The one owner of writes to the outbound track's enabled state (STATUS §4 problem 164, ADR-021 Amendment
     * A10): a stop silences the track on its producer's stack, never behind this consumer's network writes.
     */
    private val trackGate =
        OutboundTrackGate(engine) { synchronized(mailboxLock) { projectedTransmissionLocked().micMutedForWire } }

    /** Testing seam: proves a timed-out [stopAndAwaitRelease] waiter does not leak (Issue 10). */
    internal val pendingStopCompletionCount: Int
        get() = synchronized(mailboxLock) { pendingStopCompletions.size }

    /**
     * Guards [shutdown] itself, not the release it waits for: several concurrent/repeated calls must
     * settle on the same outcome rather than each re-offering `StopRequested` and registering its own
     * waiter forever (this phase's timeout-ownership hardening pass, Issue 1/7). Once true, a later
     * [shutdown] call is an immediate no-op — the mailbox, the doorbell and [consumerJob] are already
     * gone, so a second wait would have nothing left to ever resolve it.
     */
    private var isShutDown = false

    init {
        engine.setEventSink { event -> offer(engineEventToInput(event)) }
        audioSession.setRouteSink { snapshot -> publishRoute(snapshot) }
        consumerJob =
            scope.launch {
                doorbell.consumeEach { drainMailboxes() }
            }
    }

    // --- the four things the app asks for ------------------------------------------------------

    /**
     * The user pressed Start Voice, or a control reconnect is rebuilding voice (PROTOCOL §7.8).
     *
     * @param controlGeneration **the authenticated control lifetime this start is authorised by**,
     *   which becomes the owner of any negotiation it establishes (STATUS §4 problem 61). The caller
     *   supplies it — `SessionCoordinator` passes `ControlEvent.Connected.authGeneration` for the
     *   reconnect rebuild and `ControlSessionManager.liveAuthenticatedGeneration` for a user's tap —
     *   because this controller is deliberately retained across a reconnect and has no live
     *   generation of its own to read.
     *
     *   Null when no lifetime is authenticated, which a user reaches by pressing Start in the gap
     *   between one link dying and the ladder restoring the next: the press then records consent and
     *   opens capture but starts no negotiation, and `attachVoice` rebuilds it under the successor.
     *   See [VoiceInput.StartRequested.controlGeneration].
     */
    fun start(controlGeneration: Long?) {
        // A fresh negotiation is a fresh measurement (V-01's setup figure is per generation, not a
        // lifetime average), and the mark is taken here rather than in the consumer so it times the
        // user's tap rather than when the queue got round to it.
        val at = monotonicNowUs()
        synchronized(mailboxLock) { setup = VoiceSetupTimer.restart(at) }
        offer(VoiceInput.StartRequested(newVoiceSessionId(), controlGeneration))
    }

    /** The user pressed End Voice, or the session is entering `ENDING`. */
    fun stop() {
        offer(VoiceInput.StopRequested)
    }

    /**
     * Like [stop], but suspends until `StopRequested` has been **fully applied** — which, when capture
     * was open, means [VoiceAction.ReleaseLocalAudio] has already run `engine.release()` and
     * `audioSession.close()` to completion, not merely been queued.
     *
     * This phase's hardening pass (Issue F): a Android microphone foreground service stopped
     * immediately after a fire-and-forget [stop] could be reclaimed by the platform while it was still
     * holding the microphone, because `stop()` only *queues* `StopRequested` — the actual release runs
     * later, on this controller's single consumer. Callers that must not stop the foreground service
     * until capture is truly released (`SessionCoordinator.endIntercomAndAwaitRelease`) use this
     * instead.
     *
     * Bounded by [stopAwaitTimeoutMs] as failure protection only — never as the definition of
     * success. The real completion signal is [pendingStopCompletions], resolved from [apply] the moment
     * `StopRequested` has finished running through the reducer and every action it produced.
     *
     * This phase's final hardening pass (Issue 2): the result used to be discarded, so a caller could
     * not tell a real release from a timeout that merely gave up waiting — and the timed-out waiter was
     * never removed from [pendingStopCompletions], leaking one entry per stall. [StopReleaseResult]
     * makes the distinction explicit; a timeout is never [StopReleaseResult.Released], and the waiter
     * is always removed before this returns.
     */
    @Suppress("ReturnCount") // one early-out per StopReleaseResult outcome, in the order they resolve
    suspend fun stopAndAwaitRelease(): StopReleaseResult {
        if (!audioSession.isOpen) {
            // Nothing to await. Still queue the stop for idempotency — an outstanding PTT/mute gate
            // state, or a negotiation to unwind — but there is no capture release to wait on.
            offer(VoiceInput.StopRequested)
            return StopReleaseResult.AlreadyReleased
        }
        val completion = CompletableDeferred<Unit>()
        synchronized(mailboxLock) { pendingStopCompletions.add(completion) }
        offer(VoiceInput.StopRequested)
        val settled = withTimeoutOrNull(stopAwaitTimeoutMs) { completion.await() }
        if (settled == null) {
            // Failure protection, never success (this phase's brief §15's principle, applied to a
            // completion signal rather than a route transition): remove the waiter so it cannot leak,
            // and tell the caller the truth — release is not proven (Issue 2/9/10).
            synchronized(mailboxLock) { pendingStopCompletions.remove(completion) }
            return StopReleaseResult.TimedOut
        }
        return StopReleaseResult.Released
    }

    /**
     * Like [stopAndAwaitRelease], but the caller window is a **report, not a verdict** (STATUS §4
     * problem 129): when [stopAwaitTimeoutMs] elapses first, [onCallerWindowElapsed] is told once and
     * this keeps waiting on the **same** in-flight `StopRequested` — never a second one — until it has
     * been fully applied. It therefore returns only [StopReleaseResult.Released] or
     * [StopReleaseResult.AlreadyReleased].
     *
     * Why this exists: the caller window starts before `engine.release()`, while
     * `AndroidVoiceAudioSession.close()` then waits up to its own route-settlement window for
     * the platform to confirm the route change, so the outer window is structurally at or before the
     * inner one (STATUS §2r/§2s). An in-app End whose confirmation was late or absent therefore
     * returned `TimedOut`, its caller treated that as final, and the `microphone` foreground service
     * outlived the capture it existed for. [shutdown] already waits this way for the teardown path
     * (problem 39); this is the same rule for the user's End, which does not shut the controller down.
     *
     * Waiting without a caller-side bound is safe for the same reason it is in [shutdown]: the only
     * suspension inside a `StopRequested` application is the release itself, and the route wait inside
     * that is already bounded. A release that genuinely never finishes keeps this waiting — and keeps
     * the foreground service — which is correct, because the microphone is then genuinely still held.
     * The waiter is removed on every exit, including cancellation, so it cannot leak (Issue 10).
     */
    suspend fun stopAndAwaitReleaseCompletion(onCallerWindowElapsed: () -> Unit = {}): StopReleaseResult {
        if (!audioSession.isOpen) {
            offer(VoiceInput.StopRequested)
            return StopReleaseResult.AlreadyReleased
        }
        val completion = CompletableDeferred<Unit>()
        synchronized(mailboxLock) { pendingStopCompletions.add(completion) }
        offer(VoiceInput.StopRequested)
        try {
            if (withTimeoutOrNull(stopAwaitTimeoutMs) { completion.await() } == null) {
                onCallerWindowElapsed()
                completion.await()
            }
        } finally {
            synchronized(mailboxLock) { pendingStopCompletions.remove(completion) }
        }
        return StopReleaseResult.Released
    }

    /**
     * The user's own Mute toggle. It goes through the intercom gate rather than straight to the
     * negotiation table, because mute is one of five inputs that decide whether audio leaves — the
     * others being the policy, the PTT button, the capture path and any platform interruption — and
     * having two paths to `SetMicrophoneMuted` is how they would come to disagree (ADR-021 §4).
     */
    fun setMicrophoneMuted(muted: Boolean) {
        offerIntercom(IntercomInput.UserMuted(muted))
    }

    /**
     * ARCHITECTURE §6.3's five modes, selected as one policy object. Takes effect immediately and is
     * announced to the peer as `VOICE_STATE.mode` and `AUDIO_STATE.intercom_mode` when either changes.
     *
     * Selecting a policy **never touches the capture device.** That is the whole point of the mode
     * model: `mic_always_open: false` means outbound speech is gated, not that the microphone is
     * reopened per utterance.
     */
    fun selectPolicy(policy: IntercomPolicy) {
        offerIntercom(IntercomInput.PolicySelected(policy))
    }

    /**
     * The PTT control's current position — `true` on press, `false` on release, on touch-cancel, and
     * when the app is backgrounded ([onAppBackgrounded]).
     *
     * **This gates the outbound WebRTC track and nothing else.** It does not open, close, reopen or
     * reconfigure the capture device, the audio session or the peer connection, and it does not change
     * `voice_session_id`. `VoiceControllerIntercomTest` counts the capture operations across 50 presses
     * and asserts they are zero; TEST_PLAN A-10 is the same assertion against real hardware.
     */
    fun setPushToTalkHeld(held: Boolean) {
        offerIntercom(IntercomInput.PttHeld(held))
    }

    /**
     * The app left the foreground while a PTT press may still have been outstanding.
     *
     * This phase's brief §25: backgrounding while held must not leave transmission stuck on. It is the
     * same absolute assignment a release is, deliberately — one code path, so the two cannot diverge.
     * Nothing about capture changes: the ride segment continues and ARCHITECTURE §6.4 gives no second
     * chance to reopen a microphone once the screen is locked.
     */
    fun onAppBackgrounded() {
        offerIntercom(IntercomInput.PttHeld(false))
    }

    /**
     * The control plane was lost. Media goes; capture stays open for the ride segment
     * (ARCHITECTURE §6.3/§6.4). Nothing is retried here — PROTOCOL §10's ladder is the only
     * reconnect loop in the app, and a second one competing with it is the bug the §2e hardening
     * pass fixed for the control plane.
     *
     * @param retiredControlGeneration **which** authentication generation ended, from
     *   `ControlEvent.LinkLost` (STATUS §4 problem 60). Null when the connection never authenticated,
     *   and therefore never admitted any semantic voice work to own. This controller is deliberately
     *   retained across a control reconnect, so "the link is gone" and "*whose* link is gone" are
     *   different questions and only the second one can safely decide what queued peer work is
     *   discarded — see `VoiceInputMailbox.offer`.
     */
    fun onControlLinkLost(retiredControlGeneration: Long?) {
        lastFailure = VoiceFailure.CONTROL_LINK_LOST
        offer(VoiceInput.ControlLinkLost(retiredControlGeneration))
    }

    /** Explicit successor authority from Connected, consumed by the reducer (ADR-020 A11). */
    fun controlAuthenticated(controlGeneration: Long) {
        offer(VoiceInput.ControlAuthenticated(controlGeneration, newVoiceSessionId()))
    }

    /**
     * A `VOICE_*` frame that has **already** passed the ADR-019 trust gate. There is no other entry
     * point: an unauthenticated peer's frame is dropped by `ControlSessionManager` before it can
     * reach this method (PROTOCOL §7.1).
     *
     * [controlGeneration] is carried into the input unchanged and is **never** re-derived here:
     * reading a live generation to label a frame that has already been read is exactly ADR-024
     * Amendment A7's defect, and a `VoiceController` that outlives a reconnect has no live
     * generation of its own to read in any case.
     */
    override fun submit(
        signal: VoiceSignal,
        controlGeneration: Long,
    ) {
        offer(VoiceInput.SignalReceived(signal, controlGeneration, newVoiceSessionId()))
    }

    /**
     * Releases every task this controller owns. After this, no callback can mutate anything.
     *
     * **Waits for a deliberate release to actually finish before cancelling anything — never the
     * other way around.** This phase's timeout-ownership hardening pass (the confirmed-but-unfixed
     * concern `docs/STATUS.md` §2r recorded): the previous implementation called `apply(StopRequested)`
     * **directly**, on whatever coroutine called `shutdown()`, racing [consumerJob]'s own `apply` calls
     * over the unsynchronized `state` field, and then cancelled [consumerJob] unconditionally — which,
     * whenever `stopAndAwaitRelease()` had just given up waiting on the *same* release (its 5 s window
     * having elapsed at or before `audioSession.close()`'s own inner route-settlement window, never
     * independent of it), aborted `close()` mid-flight, before `unregisterPlatformCallbacks()` and the
     * post-close intercom-gate update could run: a leaked `AudioManager` callback registration and a
     * gate stuck open, not merely a theoretical race.
     *
     * Fixed by making `shutdown()` a caller of the exact same completion signal
     * [stopAndAwaitRelease] uses — [pendingStopCompletions], resolved only from [consumerJob] once
     * `StopRequested` has been fully applied — rather than a second, competing entry point into
     * `apply`. The one difference from [stopAndAwaitRelease] is deliberate: **there is no caller-side
     * timeout here.** `shutdown()` must not give up early, because giving up here means cancelling
     * [consumerJob] out from under whatever it is still doing — exactly the failure this pass exists to
     * remove. Waiting is safe rather than an unbounded hang because the only suspension a `StopRequested`
     * application can be doing is `audioSession.close()`'s own inner route-settlement wait, which is
     * itself bounded by [com.ridelink.core.audiopolicy.RouteTransitionTracker.DEFAULT_TIMEOUT_US] as
     * failure protection — `shutdown()` adds no second, competing bound; it simply outlasts the one that
     * already exists.
     *
     * Idempotent: a second call, concurrent or later, is a no-op — [isShutDown] is checked and set
     * atomically under [mailboxLock] before anything else runs, so a repeated call cannot re-offer
     * `StopRequested` into a mailbox nothing will ever drain again (the first call's [consumerJob] is
     * already cancelled and its [doorbell] already closed) and hang forever waiting on a completion
     * nothing can resolve.
     */
    suspend fun shutdown() {
        val alreadyShutDown =
            synchronized(mailboxLock) {
                val was = isShutDown
                isShutDown = true
                was
            }
        if (alreadyShutDown) return
        val completion = CompletableDeferred<Unit>()
        synchronized(mailboxLock) { pendingStopCompletions.add(completion) }
        offer(VoiceInput.StopRequested)
        completion.await()
        diagnosticsPollJob?.cancel()
        consumerJob?.cancel()
        doorbell.close()
        synchronized(mailboxLock) {
            mailbox.clear()
            intercomMailbox.clear()
        }
        pending.reset()
    }

    // --- the mailbox ------------------------------------------------------------------------

    /**
     * Never suspends and never blocks: [mailboxLock] guards only in-memory deque/map work, so this
     * is safe to call from the control read loop, a WebRTC callback thread, or the UI, exactly as
     * `Channel.trySend` was.
     *
     * A [VoiceMailboxOutcome.CriticalOverflow] or [VoiceMailboxOutcome.TerminalPeerStateOverflow]
     * cannot simply be swallowed — a lost `VOICE_OFFER`/`VOICE_ANSWER`, or a lost peer `closed`/
     * `failed`, would wedge a negotiation with no error anywhere, the same failure mode the old
     * unbounded channel existed to avoid. The response mirrors an actual control-link blip rather
     * than inventing a new one: force [VoiceInput.ControlLinkLost] through the always-accepting
     * teardown lane, which drops the media transport and keeps this user's local capture and the
     * TLS control session both untouched (ARCHITECTURE §6.3/§6.4) — a safe, already-proven-correct
     * degrade, not a new failure path.
     */
    private fun offer(input: VoiceInput) {
        val outcome = synchronized(mailboxLock) { mailbox.offer(input) }
        if (outcome is VoiceMailboxOutcome.CriticalOverflow || outcome is VoiceMailboxOutcome.TerminalPeerStateOverflow) {
            // `retiredControlGeneration = null`: an overflow is a local fact about *this* device's
            // bounded queue, not a control-lifetime boundary, so it retires nothing and owns nobody's
            // queued work (STATUS §4 problem 60). The degrade the reducer performs is identical.
            synchronized(mailboxLock) { mailbox.offer(VoiceInput.ControlLinkLost(null)) }
        }
        doorbell.trySend(Unit)
    }

    /**
     * Offers an intercom command. Never suspends and never blocks, exactly like [offer]: the mailbox is
     * bounded by construction, so there is no capacity check to fail and no overflow to degrade from.
     *
     * Safe to call from the UI thread, a lifecycle callback or a platform audio callback.
     */
    private fun offerIntercom(input: IntercomInput) {
        synchronized(mailboxLock) { intercomMailbox.offer(input) }
        // STATUS §4 problem 164: a stop takes effect here, before the consumer — which may be parked in a
        // network write — ever sees it.
        trackGate.silenceIfClosed()
        doorbell.trySend(Unit)
    }

    /**
     * The gate as it will stand once the consumer has drained the intercom mailbox: [transmission] with every
     * held input reduced over it in the consumer's own order. Exact, because [drainMailboxes] polls and
     * reduces in one critical section. Guarded by [mailboxLock].
     */
    private fun projectedTransmissionLocked(): TransmissionState =
        intercomMailbox.pending().fold(transmission) { gate, input -> IntercomTransmission.reduce(gate, input).state }

    /**
     * Drains **both** mailboxes to empty on each wake, intercom commands first.
     *
     * Intercom first because an intercom command's whole output is one or two [VoiceInput]s, which then
     * need draining in the same pass — otherwise a PTT press would sit until the next doorbell ring.
     * The outer loop re-checks both, so the pass ends only when neither has anything left.
     */
    private suspend fun drainMailboxes() {
        while (true) {
            // Polled and reduced in one critical section, so [projectedTransmissionLocked] can never see an
            // input that has left the mailbox but not yet reached [transmission] (STATUS §4 problem 164).
            val command =
                synchronized(mailboxLock) {
                    intercomMailbox.poll()?.let { input ->
                        IntercomTransmission.reduce(transmission, input).also { transmission = it.state }
                    }
                }
            if (command != null) {
                applyIntercom(command)
            } else {
                val next = synchronized(mailboxLock) { mailbox.poll() } ?: break
                apply(next)
            }
        }
        // A wake that applied nothing is still a wake that may have something to report: an input the
        // mailbox **refused** rings this doorbell and then leaves the queues empty, so without this
        // the retired-lifetime refusal count could only ever surface on the back of some *later*
        // applied input (STATUS §4 problem 60). A counter that is only observable by accident is not
        // surfaced. Safe here and nowhere else: this is the single consumer, so the state
        // [publishDiagnostics] reads is not being mutated underneath it, and `MutableStateFlow`
        // swallows an unchanged value.
        publishDiagnostics()
    }

    /**
     * Applies one intercom command through the pure [IntercomTransmission] table and performs what
     * comes back.
     *
     * The resulting actions are turned into ordinary [VoiceInput]s — `MuteRequested` and
     * `ModeSelected` — rather than reaching the engine directly, so every effect on the media plane
     * still goes through `VoiceNegotiation`'s generation guard and through the one bounded queue. Every
     * write of the track itself goes through [OutboundTrackGate] — a stop on its producer's stack, everything
     * else from here — and nothing there can open a gate the table has not opened (STATUS §4 problem 164).
     */
    private suspend fun applyIntercom(outcome: IntercomOutcome) {
        // `outcome` was reduced and `transmission` written in the same critical section that polled the
        // input ([drainMailboxes]): `transmission` is only ever mutated there, on the single consumer, and
        // `publishDiagnostics` and [projectedTransmissionLocked] read it.
        for (action in outcome.actions) {
            when (action) {
                // The gate's absolute value is what reaches the negotiation table (below), not this
                // action, so there is nothing to do on the transition itself.
                is IntercomAction.SetTransmitting -> Unit
                is IntercomAction.AnnounceVoiceMode -> apply(VoiceInput.ModeSelected(action.mode))
                // The coordinator publishes `AUDIO_STATE` from a diagnostics change, and a policy
                // change is one, so there is nothing further to do here.
                IntercomAction.PublishAudioState -> Unit
            }
        }
        // **The gate is the single source of `VOICE_STATE.mic_muted`** (PROTOCOL §7.4: "transmitting
        // silence"), and the driver takes its **absolute** value rather than the
        // `SetTransmitting` diff.
        //
        // The diff is right for the table — it is what `protocol/vectors/intercom/` pins, and a
        // restated unchanged value would be noise there. It is the wrong thing for a driver, because
        // it cannot correct a value that was never established: with a gated policy, capture opening
        // leaves `transmitting` false on both sides of the transition, so no diff is emitted, while
        // `VoiceNegotiationState.micMuted` still holds its `false` default and the wire would claim
        // this side is transmitting. `VoiceNegotiation.mute` is itself idempotent, so offering the
        // absolute value on every intercom input costs nothing and closes that gap.
        // Applied **directly**, not offered.
        //
        // Both are produced by this consumer, on this consumer, so they cannot flood — the mailbox
        // exists to bound *external* producers (the read loop, a WebRTC callback, the UI), and routing
        // these through it would only reintroduce its lane priorities: `MuteRequested` and
        // `ModeSelected` are coalesced-lane inputs, so a `StartRequested` already waiting in the
        // critical lane would be reduced **before** them and would put the previous policy's mode and a
        // stale `mic_muted` on the wire. Applying in place is what makes the first `VOICE_STATE` after a
        // policy change carry that policy.
        apply(VoiceInput.MuteRequested(outcome.state.micMutedForWire))
        // STATUS §4 problem 164: a stop's producer may have silenced the track behind this consumer's back, and
        // the mailbox may then have coalesced that stop away under a fresh press — which leaves the table's
        // `micMuted` unchanged and so produces no `SetMicrophoneMuted` above. Re-assert the decision.
        if (trackGate.isOverridden) trackGate.write(synchronized(mailboxLock) { transmission.micMutedForWire })
        publishDiagnostics()
    }

    // --- the driver ----------------------------------------------------------------------------

    private suspend fun apply(input: VoiceInput) {
        val outcome = VoiceNegotiation.reduce(state, input)
        state = outcome.state
        val peerState = (input as? VoiceInput.SignalReceived)?.signal as? VoiceSignal.State
        val rejected = outcome.actions.any { it is VoiceAction.RecordDroppedSignal }
        if (peerState != null && !rejected) {
            val onWire =
                state.peerVoiceEnabled &&
                    !peerState.micMuted &&
                    peerState.state != VoiceWireState.IDLE &&
                    peerState.state != VoiceWireState.CLOSED &&
                    peerState.state != VoiceWireState.FAILED
            peerTransmitting = onWire
            // The peer's own reported mode, not a guess: `VOICE_STATE.mode` is the wire vocabulary
            // PROTOCOL §7.4 already carries for exactly this (this peer's policy, not a negotiated
            // value). A continuous peer's un-muted track is not evidence of speech (blocker 1).
            peerSpeechActivity = peerSpeechActivityFor(peerState.mode, onWire)
        } else if (!state.peerVoiceEnabled) {
            peerTransmitting = false
            peerSpeechActivity = SpeechActivity.UNAVAILABLE
        }
        for (action in outcome.actions) perform(action)
        publishDiagnostics()
        // By the time `perform` returns for every action above, a `VoiceAction.ReleaseLocalAudio` this
        // input produced has already awaited `engine.release()` and `audioSession.close()` to
        // completion — `perform` is suspend and actions run sequentially, not fired off — so completing
        // here is exactly "StopRequested has been fully applied," including the case where there was
        // nothing to release at all (idempotent End, or End before Start).
        if (input is VoiceInput.StopRequested) completePendingStops()
    }

    private fun completePendingStops() {
        val waiters = synchronized(mailboxLock) { pendingStopCompletions.toList().also { pendingStopCompletions.clear() } }
        waiters.forEach { it.complete(Unit) }
    }

    @Suppress("CyclomaticComplexMethod") // a flat 1:1 dispatch over VoiceAction; splitting it hides the mapping
    private suspend fun perform(action: VoiceAction) {
        when (action) {
            VoiceAction.StartLocalAudio -> startLocalAudio()
            is VoiceAction.CreateOffer -> startEngineThen(action.voiceSessionId) { engine.createOffer() }
            is VoiceAction.CreateAnswer -> startEngineThen(action.voiceSessionId) { engine.createAnswer() }
            is VoiceAction.ApplyRemoteOffer -> {
                mark(VoiceSetupMark.REMOTE_DESCRIPTION)
                startEngineThen(action.voiceSessionId) { engine.applyRemoteDescription(SdpKind.OFFER, action.sdp) }
            }
            is VoiceAction.ApplyRemoteAnswer -> {
                mark(VoiceSetupMark.REMOTE_DESCRIPTION)
                engine.applyRemoteDescription(SdpKind.ANSWER, action.sdp)
            }
            is VoiceAction.SendOffer -> {
                mark(VoiceSetupMark.LOCAL_DESCRIPTION)
                // `action.controlGeneration` — the owner the reducing transition captured — and never
                // a live read here or in the transport (ADR-020 Amendment A9).
                degradeIfUnsent(
                    transport.send(VoiceSignal.Offer(action.voiceSessionId, action.sdp), action.controlGeneration),
                    action.voiceSessionId,
                )
            }
            is VoiceAction.SendAnswer -> {
                mark(VoiceSetupMark.LOCAL_DESCRIPTION)
                degradeIfUnsent(
                    transport.send(VoiceSignal.Answer(action.voiceSessionId, action.sdp), action.controlGeneration),
                    action.voiceSessionId,
                )
            }
            is VoiceAction.SendVoiceState -> {
                val sent =
                    transport.send(
                        VoiceSignal.State(action.voiceSessionId, action.state, action.micMuted, action.mode),
                        action.controlGeneration,
                    )
                // STATUS §4 problem 59. One `VOICE_STATE` is not "carried by the next one": an
                // answerer's intent-to-talk. It names no generation because the offerer has not made
                // one yet (§7.3), it is the **only** wire effect an answerer's `start()` produces, and
                // the table is already `NEGOTIATING` by the time it is attempted — so losing it wedges
                // exactly as a lost offer does, and `attachVoice`'s rebuild finds a live negotiation
                // and does nothing. Every other `VOICE_STATE` (a mute, a mode, a connectivity
                // transition, a `closed`) either names a generation or is genuinely superseded by the
                // next one, and is deliberately left alone.
                if (action.voiceSessionId == null && action.state == VoiceWireState.NEGOTIATING) {
                    degradeIfUnsent(sent, null)
                }
            }
            is VoiceAction.ApplyRemoteCandidate -> {
                noteCandidateType(action.candidate)
                engine.addRemoteCandidate(action.candidate, action.sdpMid, action.sdpMlineIndex)
            }
            is VoiceAction.SendCandidate -> {
                // PROTOCOL §7.6 inspects the `typ` of every candidate this side **gathers** as well
                // as every one it receives. The gathering direction is the one that would reveal a
                // STUN server had been contacted, so missing it would miss the case the check is for.
                noteCandidateType(action.candidate)
                transport.send(
                    VoiceSignal.IceCandidate(
                        action.voiceSessionId,
                        action.candidate,
                        action.sdpMid,
                        action.sdpMlineIndex,
                    ),
                    action.controlGeneration,
                )
            }
            is VoiceAction.QueueRemoteCandidate -> {
                noteCandidateType(action.candidate)
                pending.offer(
                    RemoteCandidate(action.voiceSessionId, action.candidate, action.sdpMid, action.sdpMlineIndex),
                )
            }
            VoiceAction.DrainQueuedCandidates -> drainCandidates()
            is VoiceAction.SetMicrophoneMuted -> trackGate.write(action.muted)
            VoiceAction.StopMediaTransport -> stopMediaTransport()
            VoiceAction.ReleaseLocalAudio -> {
                // Order: media factory and capture device first, then the platform audio session.
                // Releasing the session while WebRTC still holds `AudioRecord` leaves the route in
                // a state neither side owns.
                // No producer may write the track from here on: `release()` disposes it (problem 164).
                trackGate.trackReleasing()
                engine.release()
                audioSession.close()
                // And the gate closes with it, so a later reopen cannot resume a stale press.
                offerIntercom(IntercomInput.CaptureOpen(false))
            }
            is VoiceAction.RecordDroppedSignal -> {
                dropCounts[action.reason] = (dropCounts[action.reason] ?: 0) + 1
            }
            VoiceAction.SurfacePeerVoiceRequest -> Unit // published through diagnostics.peerRequestedVoice
        }
    }

    /**
     * Opens the capture device and the audio session. A failure here is **not** silent and is not a
     * crash: the negotiation continues without a local microphone, which is FR-025's graceful
     * degradation, and the diagnostics show `localAudioOpen = false` so the UI can say why.
     */
    private suspend fun startLocalAudio() {
        audioSession
            .open()
            .onSuccess {
                mark(VoiceSetupMark.CAPTURE_OPEN)
                lastFailure = null
            }.onFailure { failure ->
                // FR-025 graceful degradation, with a **named** reason rather than a generic one
                // (this phase's brief §41): the negotiation continues without a local microphone, the
                // control session is untouched, and the UI can say which of permission, activation,
                // route selection or capture actually refused.
                lastFailure = (failure as? VoiceAudioSessionFailure)?.failure ?: VoiceFailure.CAPTURE_START_FAILED
                dropCounts[VoiceSignalDropReason.UNEXPECTED_FOR_STATUS] =
                    (dropCounts[VoiceSignalDropReason.UNEXPECTED_FOR_STATUS] ?: 0) + 1
            }
        // The gate needs to know whether there is a capture path before it can ever transmit
        // (ARCHITECTURE §6.4): a PTT press must never be what opens one.
        offerIntercom(IntercomInput.CaptureOpen(audioSession.isOpen))
        publishRoute(audioSession.route)
    }

    /**
     * Every SDP action needs a peer connection, and the negotiation table does not model "engine
     * started" — that is an effect, not a decision. Starting it here, idempotently and keyed on the
     * generation, is what keeps the table free of a field that would only ever mirror this class.
     */
    private var startedGeneration: VoiceSessionId? = null

    private suspend fun startEngineThen(
        voiceSessionId: VoiceSessionId,
        block: suspend () -> Result<Unit>,
    ) {
        if (startedGeneration != voiceSessionId) {
            // `start` enables the track it builds, so from here a stop must silence it (problem 164).
            trackGate.engineStarting()
            engine
                .start(
                    VoiceEngineConfig(
                        voiceSessionId = voiceSessionId,
                        localTrackId = localTrackId,
                        audioProcessing = audioProcessing,
                    ),
                ).onFailure { return }
            startedGeneration = voiceSessionId
            // **A new peer connection is a new track, and its enabled state must come from the gate.**
            // Both engines enable the local track when they build it, which is right for full duplex and
            // wrong for every gated policy: under PTT a rebuild would go live before the first press.
            // Pushing the gate's current value here — on every engine start, including a reconnect
            // rebuild — is what makes the track's state a consequence of the policy rather than of a
            // constructor default. Idempotent: the engine just sets a boolean.
            trackGate.write(synchronized(mailboxLock) { transmission.micMutedForWire })
            if (rebuildCount == 0 && diagnosticsPollJob == null) startDiagnosticsPolling()
        }
        block()
    }

    /**
     * STATUS §4 problems 56, 57 and 59. The `Boolean` from [VoiceSignalTransport.send] used to be
     * discarded for every action here, and for an offer or an answer that silently loses a
     * **negotiation**, not just a frame.
     *
     * `VoiceSignalRelay.send` returns false whenever there is no authenticated writer — which is
     * exactly the window between a link loss and the §10 ladder reconnecting. A Start pressed in
     * that window created an offer nothing could carry, and the table still advanced to
     * `NEGOTIATING`. `VoiceNegotiation.start` is idempotent against a live negotiation on purpose
     * (two Start presses must make one offer), so `SessionCoordinator.attachVoice`'s reconnect
     * rebuild then did nothing at all, the peer's own `negotiating` intent hit the same idempotence
     * coming back, and voice stayed wedged for the rest of the ride segment with no error anywhere.
     *
     * The response resets the table to `IDLE` and drops the media transport while **keeping this
     * user's capture device open** (ARCHITECTURE §6.3/§6.4), which is precisely the state a reconnect
     * rebuild needs to find.
     *
     * **It is [VoiceInput.NegotiationSendFailed], never [VoiceInput.ControlLinkLost]** — problem 57.
     * The first implementation of this fix reused the link-loss input because the table's *reaction*
     * is the same, but the two are not the same *event*, and `ControlLinkLost` carries two
     * lifetime-boundary powers a send failure has no right to. It owns every `SignalReceived` queued
     * below it (problem 50), and it occupies the single [VoiceMailboxLane.TEARDOWN] slot. Because
     * `VoiceSignalRelay.send` suspends — `withContext(ioDispatcher)`, `ControlSocket.writeFrame`'s
     * write lock, then a socket `flush()` — and reports `false` for a write that threw, this
     * `Boolean` can arrive long after PROTOCOL §10's ladder has authenticated a **successor**
     * generation whose own `VOICE_OFFER` is already queued. Injecting a lifetime boundary there
     * discarded the successor's offer and wedged voice for the ride segment, and injecting it over a
     * pending `StopRequested` erased a capture release `SessionCoordinator.retireSession` waits on
     * with no timeout. Neither needs a race: the consumer is the one thread that both parks inside
     * the send and runs this on resume.
     *
     * [voiceSessionId] is the generation the lost frame belonged to, so the reducer can refuse to act
     * on any other. Null is not "unknown" — it is an answerer's intent-to-talk, which names none.
     *
     * Deliberately **not** applied to `SendCandidate`, nor to any `SendVoiceState` other than that
     * intent (problem 59): trickle ICE is designed to lose candidates, and every other state update
     * either names a generation or is genuinely superseded by the next one. Neither strands a
     * negotiation, and tearing media down for one would turn a recoverable blip into a rebuild.
     */
    private fun degradeIfUnsent(
        sent: Boolean,
        voiceSessionId: VoiceSessionId?,
    ) {
        if (sent) return
        lastFailure = VoiceFailure.CONTROL_LINK_LOST
        synchronized(mailboxLock) { mailbox.offer(VoiceInput.NegotiationSendFailed(voiceSessionId)) }
        doorbell.trySend(Unit)
    }

    private suspend fun stopMediaTransport() {
        if (startedGeneration != null) rebuildCount += 1
        startedGeneration = null
        engine.stop()
        // The queue belongs to a generation. Clearing it here — rather than relying on `drain`'s
        // generation filter alone — means a candidate from a torn-down negotiation is not merely
        // unusable, it is gone.
        pending.clear()
        publishEngineDiagnostics()
    }

    private suspend fun drainCandidates() {
        val id = state.voiceSessionId ?: return
        for (candidate in pending.drain(id)) {
            engine.addRemoteCandidate(candidate.candidate, candidate.sdpMid, candidate.sdpMlineIndex)
        }
    }

    /**
     * Records one [VoiceSetupMark], first-write-wins within the current negotiation
     * ([VoiceSetupTimer]).
     *
     * Called from the consumer and from engine callbacks, so it takes the lock — the marks are plain
     * `Long`s and the critical section never suspends.
     */
    private fun mark(mark: VoiceSetupMark) {
        val at = monotonicNowUs()
        synchronized(mailboxLock) { setup = VoiceSetupTimer.mark(setup, mark, at) }
    }

    private fun noteCandidateType(candidateLine: String) {
        // The **type** only. PROTOCOL §7.7 gives an address and port no log path at all, and a
        // value that is never extracted cannot be leaked by a later careless log call.
        if (IceCandidateType.fromCandidateLine(candidateLine).impliesNonLocalDependency) {
            unexpectedCandidateSeen = true
        }
    }

    /**
     * Maps the media stack's callbacks onto table inputs. Every one carries its
     * `voice_session_id`, which is the generation guard applied to callbacks rather than to the
     * wire (PROTOCOL §7.8) — a delegate call from a peer connection this controller has already
     * closed names the old generation and the table drops it.
     */
    private fun engineEventToInput(event: VoiceEngineEvent): VoiceInput =
        when (event) {
            is VoiceEngineEvent.OfferCreated -> VoiceInput.LocalOfferCreated(event.voiceSessionId, event.sdp)
            is VoiceEngineEvent.AnswerCreated -> VoiceInput.LocalAnswerCreated(event.voiceSessionId, event.sdp)
            is VoiceEngineEvent.LocalCandidateGathered ->
                VoiceInput.LocalCandidateGathered(
                    event.voiceSessionId,
                    event.candidate,
                    event.sdpMid,
                    event.sdpMlineIndex,
                )
            is VoiceEngineEvent.RemoteTrackChanged -> {
                if (event.present) mark(VoiceSetupMark.REMOTE_TRACK)
                VoiceInput.RemoteTrackChanged(event.voiceSessionId, event.present)
            }
            is VoiceEngineEvent.TransportStateChanged -> {
                if (event.state == MediaTransportState.CONNECTED) mark(VoiceSetupMark.MEDIA_CONNECTED)
                if (event.state == MediaTransportState.FAILED) lastFailure = VoiceFailure.WEBRTC_FAILED
                VoiceInput.MediaConnectivityChanged(
                    voiceSessionId = event.voiceSessionId,
                    connected = event.state == MediaTransportState.CONNECTED,
                    failed = event.state == MediaTransportState.FAILED,
                )
            }
            is VoiceEngineEvent.Failed -> {
                lastFailure = VoiceFailure.WEBRTC_FAILED
                VoiceInput.MediaConnectivityChanged(
                    voiceSessionId = event.voiceSessionId,
                    connected = false,
                    failed = true,
                )
            }
        }

    // --- diagnostics ---------------------------------------------------------------------------

    private fun startDiagnosticsPolling() {
        diagnosticsPollJob =
            scope.launch {
                while (true) {
                    delay(DIAGNOSTICS_POLL_MS)
                    engine.refreshDiagnostics()
                    publishEngineDiagnostics()
                }
            }
    }

    private fun publishEngineDiagnostics() {
        // `update` (an atomic CAS retry loop), not a plain read-copy-write: this runs on
        // [diagnosticsPollJob], a *different* coroutine from the mailbox consumer that calls
        // [publishDiagnostics], and from the platform audio-session callback thread that calls
        // [publishRoute] below — three independent writers of the same `MutableStateFlow`, none of them
        // synchronized against each other by anything but this (this phase's hardening pass, Issue H).
        // `update`'s retry-on-conflict is what stops a slower writer's stale `copy()` base from silently
        // reverting a field a concurrent writer just changed.
        _diagnostics.update { it.copy(engine = engine.diagnostics) }
    }

    private fun publishRoute(snapshot: AudioRouteSnapshot) {
        // See `publishEngineDiagnostics`'s comment: this callback can run on the platform audio-session
        // thread, concurrently with the mailbox consumer's own diagnostics writes, so this must be an
        // atomic update too.
        _diagnostics.update { it.copy(route = snapshot) }
        // An interruption is a *route* fact (ADR-016), and it is one of the two overrides that can
        // only ever stop transmission. Routed through the gate rather than acted on here, so there is
        // one place that decides whether audio leaves.
        offerIntercom(IntercomInput.Interrupted(snapshot.interrupted))
    }

    private fun publishDiagnostics() {
        val snapshot =
            synchronized(mailboxLock) {
                DiagnosticsSnapshot(
                    mailboxOverflows = mailbox.overflowCount,
                    // Discarded **and** refused: the mailbox keeps the two apart because they are the
                    // same fact caught at its two different instants, and the diagnostics screen has
                    // one reason for "a peer signal its own control lifetime had already outlived"
                    // (STATUS §4 problem 60).
                    retiredSignalDiscards = mailbox.discardedRetiredSignalCount + mailbox.refusedRetiredSignalCount,
                    transmission = transmission,
                    setup = setup,
                )
            }
        // Both of these are counted by the mailbox, one layer earlier than every reason the table
        // itself produces -- so they are merged in here rather than living in `dropCounts`.
        var droppedSignals = dropCounts.toMap()
        if (snapshot.mailboxOverflows > 0) {
            droppedSignals = droppedSignals + (VoiceSignalDropReason.INPUT_MAILBOX_OVERFLOW to snapshot.mailboxOverflows)
        }
        if (snapshot.retiredSignalDiscards > 0) {
            droppedSignals =
                droppedSignals + (VoiceSignalDropReason.RETIRED_CONTROL_LIFETIME to snapshot.retiredSignalDiscards)
        }
        // `update`, not a plain read-copy-write (Issue H): this runs on the mailbox consumer, but
        // `publishEngineDiagnostics` (the diagnostics-poll coroutine) and `publishRoute` (a platform
        // audio-session callback thread) can both write `_diagnostics` concurrently with this call, and
        // a lost update here would silently revert whichever of the three ran last back to a stale
        // snapshot of the other two fields.
        _diagnostics.update {
            it.copy(
                status = state.status,
                role = state.role,
                voiceSessionPrefix = state.voiceSessionId?.toString(),
                micMuted = state.micMuted,
                mode = state.mode,
                policy = snapshot.transmission.policy,
                intercomMode = snapshot.transmission.policy.intercomWireMode,
                transmitting = snapshot.transmission.transmitting,
                peerTransmitting = peerTransmitting,
                localSpeechActivity = snapshot.transmission.speechActivity,
                peerSpeechActivity = peerSpeechActivity,
                // The negotiation's own owner (ADR-020 rule 23), stamped now rather than left for a
                // downstream consumer to re-derive from whatever is live when it happens to look
                // (blocker 2): `null` here truthfully means "nothing owns this snapshot yet."
                controlGeneration = state.negotiationControlGeneration,
                pttHeld = snapshot.transmission.pttHeld,
                userMuted = snapshot.transmission.userMuted,
                // False until a microphone-driven level exists on this platform, which is currently
                // always — see the field's own doc and ADR-021 §6.
                voxLevelSourceAvailable = false,
                setup = snapshot.setup,
                lastFailure = lastFailure,
                peerReportedState = state.peerReportedState,
                peerRequestedVoice = state.heldRemoteOffer != null || (state.peerVoiceEnabled && !state.localAudioOpen),
                // The gate's own view of the capture path, not the session object's, so this field can
                // never disagree with `transmitting` — which is derived from the same value. It is
                // "consent AND a real capture path": `VoiceNegotiationState.localAudioOpen` records that
                // the user consented for this ride segment, which stays true even when the platform
                // refused the microphone (FR-025 graceful degradation), so consent alone would render as
                // "mic: open" on a device that has none.
                localAudioOpen = state.localAudioOpen && snapshot.transmission.captureOpen,
                engine = engine.diagnostics,
                queuedCandidates = pending.size,
                droppedQueuedCandidates = pending.droppedCount,
                droppedSignals = droppedSignals,
                rebuildCount = rebuildCount,
                unexpectedCandidateTypeSeen = unexpectedCandidateSeen,
            )
        }
    }

    /** The three lock-guarded values [publishDiagnostics] needs, read in one critical section. */
    private data class DiagnosticsSnapshot(
        val mailboxOverflows: Int,
        val retiredSignalDiscards: Int,
        val transmission: TransmissionState,
        val setup: VoiceSetupTimeline,
    )

    private companion object {
        const val DIAGNOSTICS_POLL_MS = 2_000L

        /**
         * Failure protection for [stopAndAwaitRelease], never the definition of success (this phase's
         * brief §15's principle, applied to a completion signal rather than a route transition): the
         * real signal is [pendingStopCompletions] resolving from [apply]. This only bounds how long a
         * caller can be made to wait if something elsewhere is wrong.
         */
        const val STOP_AWAIT_TIMEOUT_MS = 5_000L
    }
}
