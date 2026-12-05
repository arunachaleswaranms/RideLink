import Foundation
import RideLinkCore
@testable import RideLinkPlatform

/// Records what the receiver's `AUDIO_STATE` sink actually got (PROTOCOL §4.4).
final class AudioStateSpy: AudioStateSink, @unchecked Sendable {
    private let lock = NSLock()
    private var log: [AudioStateMessage] = []

    var received: [AudioStateMessage] {
        lock.lock()
        defer { lock.unlock() }
        return log
    }

    func submit(_ message: AudioStateMessage) {
        lock.lock()
        defer { lock.unlock() }
        log.append(message)
    }
}

/// Records what an authenticated peer's `VOICE_*` frames actually deliver, **and which control
/// authentication generation admitted each one** (STATUS §4 problem 60).
///
/// The generation is recorded rather than ignored for the same reason `ManifestSpy` records it: the
/// claim under test is that the relay passes on the frame's *own* provenance and never substitutes a
/// live read, and a spy that dropped the parameter could not tell the two apart.
final class VoiceSignalSpy: VoiceSignalSink, @unchecked Sendable {
    private let lock = NSLock()
    private var log: [VoiceSignal] = []
    private var generationLog: [Int64] = []

    var received: [VoiceSignal] {
        lock.lock()
        defer { lock.unlock() }
        return log
    }

    /// One entry per `received` entry, in the same order.
    var generations: [Int64] {
        lock.lock()
        defer { lock.unlock() }
        return generationLog
    }

    func submit(_ signal: VoiceSignal, controlGeneration: Int64) {
        lock.lock()
        defer { lock.unlock() }
        log.append(signal)
        generationLog.append(controlGeneration)
    }
}

/// The one control authentication generation every suite written before STATUS §4 problem 60 is about.
///
/// Those suites all describe a **single** control lifetime — a signal admitted by it, and its own link
/// loss — so naming one generation for both is exactly faithful to what they assert, and it is what
/// keeps them honest regressions rather than tests that happen to pass because everything is
/// indistinguishable. A suite that needs two lifetimes says so explicitly instead of using these.
let testControlGenerationA: Int64 = 1

extension VoiceController {
    /// `testControlGenerationA` admitted this signal.
    nonisolated func submit(_ signal: VoiceSignal) {
        submit(signal, controlGeneration: testControlGenerationA)
    }

    /// `testControlGenerationA` is the lifetime that ended.
    func onControlLinkLost() {
        onControlLinkLost(retiredControlGeneration: testControlGenerationA)
    }

    /// `testControlGenerationA` is the lifetime this start is authorised by (STATUS §4 problem 61).
    func start() {
        start(controlGeneration: testControlGenerationA)
    }
}

/// A `VoiceEngine` with no WebRTC in it: it records what it was asked to do and emits whatever a test
/// tells it to.
///
/// **A passing test against this proves the controller, not the codec.** It says nothing about whether
/// real Opus over real DTLS-SRTP works — that is what `VoiceEngineLoopbackTests` (real WebRTC, real
/// media, on this machine) and the real-device gate are for.
actor FakeVoiceEngine: VoiceEngine {
    private(set) var calls: [String] = []
    private(set) var muted: Bool?
    var startResult: Result<Void, VoiceEngineError> = .success(())
    private var sink: (@Sendable (VoiceEngineEvent) -> Void)?
    private var current = VoiceEngineDiagnostics()

    init() {
        current.audioProcessing = AudioProcessingStatus(
            echoCancellationEnabled: true, noiseSuppressionEnabled: true, autoGainControlEnabled: true
        )
    }

    func recordedCalls() -> [String] { calls }

    /// Empties the call log, so an assertion about what happened *after* a point is not satisfied by
    /// something that happened before it.
    func clearCalls() { calls.removeAll() }

    func mutedState() -> Bool? { muted }

    /// STATUS §4 problem 168's seam: the next `setMicrophoneMuted(value)` parks inside the engine call — so the
    /// controller's writer holds the track-write lock — until `openMuteGate()`. One-shot.
    private var muteGateValue: Bool?
    private var muteGateParked: CheckedContinuation<Void, Never>?

    func armMuteGate(on value: Bool) { muteGateValue = value }

    func isParkedOnMute() -> Bool { muteGateParked != nil }

    func openMuteGate() {
        muteGateValue = nil
        muteGateParked?.resume()
        muteGateParked = nil
    }

    func setStartResult(_ result: Result<Void, VoiceEngineError>) { startResult = result }

    func setEventSink(_ sink: @escaping @Sendable (VoiceEngineEvent) -> Void) async { self.sink = sink }

    func emit(_ event: VoiceEngineEvent) { sink?(event) }

    func diagnostics() async -> VoiceEngineDiagnostics { current }

    func start(config: VoiceEngineConfig) async -> Result<Void, VoiceEngineError> {
        calls.append("start(\(config.voiceSessionId.value))")
        if case .success = startResult {
            current.transportState = .new
            current.localAudioTrackPresent = true
        }
        return startResult
    }

    func createOffer() async -> Result<Void, VoiceEngineError> {
        calls.append("createOffer")
        return .success(())
    }

    func createAnswer() async -> Result<Void, VoiceEngineError> {
        calls.append("createAnswer")
        return .success(())
    }

    func applyRemoteDescription(kind: SdpKind, sdp: String) async -> Result<Void, VoiceEngineError> {
        calls.append("applyRemote(\(kind == .offer ? "OFFER" : "ANSWER"))")
        return .success(())
    }

    func addRemoteCandidate(
        candidate: String,
        sdpMid: String?,
        sdpMlineIndex: Int
    ) async -> Result<Void, VoiceEngineError> {
        calls.append("addRemoteCandidate(\(sdpMlineIndex))")
        return .success(())
    }

    func setMicrophoneMuted(_ muted: Bool) async {
        if let gated = muteGateValue, gated == muted {
            muteGateValue = nil
            await withCheckedContinuation { muteGateParked = $0 }
        }
        self.muted = muted
        calls.append("setMicrophoneMuted(\(muted))")
    }

    func stop() async {
        calls.append("stop")
        current.transportState = .closed
        current.remoteAudioTrackPresent = false
    }

    func release() async {
        calls.append("release")
        current = VoiceEngineDiagnostics()
        current.transportState = .closed
    }

    func refreshDiagnostics() async { calls.append("refreshDiagnostics") }
}

/// A `VoiceAudioSession` that records open/close without touching a real audio route.
///
/// `openCaptureCount` and `closeCaptureCount` exist for one specific test:
/// `VoiceControllerIntercomTests` presses PTT fifty times and asserts they stay at 1 and 0. That is the
/// laptop half of TEST_PLAN A-10, which asserts the same invariant against a real TWS set's recorded
/// output — the capture device is opened once for a ride segment, and PTT gates transmission rather than
/// hardware (ARCHITECTURE §6.3).
actor FakeVoiceAudioSession: VoiceAudioSession {
    private(set) var calls: [String] = []
    private var open = false
    private var snapshot = AudioRouteSnapshot()
    private var sink: (@Sendable (AudioRouteSnapshot) -> Void)?
    var openResult: Result<Void, VoiceAudioSessionError> = .success(())

    /// How many times the capture path was **actually** opened (a no-op re-open does not count).
    private(set) var openCaptureCount = 0
    private(set) var closeCaptureCount = 0
    private var openGateArmed = false
    private var openGate: CheckedContinuation<Void, Never>?

    init() {}

    func recordedCalls() -> [String] { calls }

    func captureCounts() -> (opened: Int, closed: Int) { (openCaptureCount, closeCaptureCount) }

    func setOpenResult(_ result: Result<Void, VoiceAudioSessionError>) { openResult = result }

    func isOpen() async -> Bool { open }

    func route() async -> AudioRouteSnapshot { snapshot }

    func setRouteSink(_ sink: @escaping @Sendable (AudioRouteSnapshot) -> Void) async { self.sink = sink }

    func publish(_ next: AudioRouteSnapshot) {
        snapshot = next
        sink?(next)
    }

    /// Suspends the next `open()` until `releaseOpenGate()` is called.
    ///
    /// The mailbox consumer runs `startLocalAudio` inside `apply`, so gating `open` parks the consumer
    /// mid-input at a known point. That is what makes an interleaving deterministic on this platform:
    /// `VoiceController` is an actor with a doorbell-driven consumer task and no injectable dispatcher,
    /// so there is no `ManualDispatcher` equivalent of Android's -- but a Swift actor is reentrant, so
    /// `submit` (nonisolated) and `onControlLinkLost` (isolated) both still run while the consumer is
    /// suspended here. Used by `VoiceControllerLinkLossOrderingTests`.
    func armOpenGate() {
        openGateArmed = true
    }

    func releaseOpenGate() {
        openGateArmed = false
        openGate?.resume()
        openGate = nil
    }

    /// True once the consumer is actually parked inside `open()`, as opposed to merely armed. Tests
    /// wait on this so the interleaving is a fact rather than a hope.
    func isGateHolding() -> Bool { openGate != nil }

    func open() async -> Result<Void, VoiceAudioSessionError> {
        if openGateArmed {
            openGateArmed = false
            await withCheckedContinuation { continuation in self.openGate = continuation }
        }
        calls.append("open")
        // The real sessions are idempotent — `IosVoiceAudioSession.open` returns early when already
        // open, and `AndroidVoiceAudioSession` likewise — so an already-open session does not count as a
        // second capture open. Mirroring that here is what makes the A-10 counters mean the same thing
        // as the hardware measurement will.
        if open { return .success(()) }
        if case .success = openResult {
            open = true
            openCaptureCount += 1
        }
        return openResult
    }

    func close() async {
        calls.append("close")
        if open { closeCaptureCount += 1 }
        open = false
    }
}

/// Records the `VOICE_*` frames the controller decided to send.
actor RecordingVoiceTransport: VoiceSignalTransport {
    /// Which signal kinds park in `send` until `releaseSendGate` says what the write reported.
    enum SendGate: Sendable, Equatable {
        case offerOrAnswer
        case voiceState
    }

    private var log: [VoiceSignal] = []
    private var generationLog: [Int64?] = []
    private var attemptLog: [(VoiceSignal, Int64?)] = []
    var accept = true
    private var armedGate: SendGate?
    private var parked: CheckedContinuation<Bool, Never>?

    /// Which control lifetime owns the surviving connection, as `VoiceSignalRelay` would see it
    /// (ADR-020 Amendment A9). nil — the default — means **this fake refuses nothing**, which is
    /// exactly what every suite written before Amendment A9 assumes: they describe one control
    /// lifetime and assert what the table decided to send, not which connection it landed on.
    ///
    /// A suite that is about two lifetimes sets it, and then this fake enforces production's rule: a
    /// frame authorised by a generation that no longer owns the connection is refused, so the
    /// controller's `degradeIfUnsent` path runs for real rather than being simulated.
    private var liveGeneration: Int64?
    private var liveGenerationSet = false

    init() {}

    func setLiveGeneration(_ generation: Int64?) {
        liveGeneration = generation
        liveGenerationSet = true
    }

    func sentSignals() -> [VoiceSignal] { log }

    /// One entry per `sentSignals()` entry, in the same order: the lifetime the frame was authorised by.
    func sentGenerations() -> [Int64?] { generationLog }

    /// Every attempted send, refused ones included — the only way to see a refusal at all.
    func attemptedSends() -> [(VoiceSignal, Int64?)] { attemptLog }

    /// Models a control link with no authenticated writer: `VoiceSignalRelay.send` returns false for
    /// the whole window between a link loss and the §10 ladder reconnecting (STATUS §4 problem 56).
    func setAccept(_ value: Bool) { accept = value }

    /// Parks the next matching `send`, **suspending `VoiceController`'s consumer inside `perform`**,
    /// until `releaseSendGate` supplies the result (STATUS §4 problem 57).
    ///
    /// This is the production shape, not a contrivance. `VoiceSignalRelay.send` is three `await`s deep
    /// before a byte moves -- `authenticatedWriter()` and `activeSessionId()` both hop to the
    /// `ControlSessionManager` actor, then the writer itself performs real I/O -- and it reports
    /// `false` for a write that failed. So the `Bool` a `.sendOffer`/`.sendAnswer` finally produces can
    /// arrive arbitrarily late, after the control lifetime that authorised it has been replaced.
    /// Parking is how a test names that instant instead of racing for it.
    func armSendGate(_ gate: SendGate) { armedGate = gate }

    /// True once a `send` is actually parked, as opposed to merely armed.
    func isSendGateHolding() -> Bool { parked != nil }

    /// Reports `result` to whichever `send` is parked, and stops parking.
    func releaseSendGate(result: Bool) {
        armedGate = nil
        parked?.resume(returning: result)
        parked = nil
    }

    func send(_ signal: VoiceSignal, controlGeneration: Int64?) async -> Bool {
        attemptLog.append((signal, controlGeneration))
        if let gate = armedGate, Self.matches(gate, signal) {
            armedGate = nil
            let result = await withCheckedContinuation { continuation in self.parked = continuation }
            // Production's rule, and read **after** the park: `VoiceSignalRelay` resolves the writer at
            // the instant of the write, which is the whole point of parking one.
            guard result, isBound(controlGeneration) else { return false }
            record(signal, controlGeneration)
            return true
        }
        guard accept, isBound(controlGeneration) else { return false }
        record(signal, controlGeneration)
        return true
    }

    private func isBound(_ controlGeneration: Int64?) -> Bool {
        guard liveGenerationSet else { return true }
        guard let controlGeneration else { return false }
        return controlGeneration == liveGeneration
    }

    private func record(_ signal: VoiceSignal, _ controlGeneration: Int64?) {
        log.append(signal)
        generationLog.append(controlGeneration)
    }

    private static func matches(_ gate: SendGate, _ signal: VoiceSignal) -> Bool {
        switch (gate, signal) {
        case (.offerOrAnswer, .offer), (.offerOrAnswer, .answer), (.voiceState, .state):
            return true
        default:
            return false
        }
    }
}

/// A deterministic generation source, so a test can name the ids it expects to see.
final class SequencedVoiceSessionIds: @unchecked Sendable {
    private let lock = NSLock()
    private let ids: [String]
    private var index = 0

    init(_ ids: String...) { self.ids = ids }

    func next() -> VoiceSessionId {
        lock.lock()
        defer { lock.unlock() }
        let value = ids[min(index, ids.count - 1)]
        index += 1
        return VoiceSessionId(value)
    }
}

extension VoiceSignal {
    /// Convenience for asserting on the kind without switching in every test.
    var testKind: String { kindName }
}
