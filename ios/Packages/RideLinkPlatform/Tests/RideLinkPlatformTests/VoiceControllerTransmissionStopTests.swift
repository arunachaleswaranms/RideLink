import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// STATUS §4 problem 164 (ADR-021 Amendment A10), at the controller's own seam and deterministically: the
/// consumer is parked by `RecordingVoiceTransport.armSendGate(.voiceState)` inside the press's `VOICE_STATE`
/// send — the shape `TransmissionStopUnderStalledWriteTests` produces with a real stalled socket — and the two
/// orderings a timing-based test can only hope to hit are forced:
///
/// - a release offered **during** the press's own track enable, and
/// - a release the intercom mailbox then coalesces away under a fresh press.
///
/// The first must leave the track silent; the second must leave it transmitting once the consumer catches up,
/// even though the table's `micMuted` never changed. Mirrors Android's `VoiceControllerTransmissionStopTest`.
final class VoiceControllerTransmissionStopTests: XCTestCase {
    private static let voiceId = "11111111111111111111111111111111"

    /// A `VoiceEngine` whose track write runs a hook, inside the engine call, before it returns.
    private actor HookedEngine: VoiceEngine {
        private(set) var calls: [String] = []
        private(set) var muted: Bool?
        private var sink: (@Sendable (VoiceEngineEvent) -> Void)?
        private var onTrackWrite: (@Sendable (Bool) -> Bool)?

        func recordedCalls() -> [String] { calls }
        func mutedState() -> Bool? { muted }
        func emit(_ event: VoiceEngineEvent) { sink?(event) }
        /// `hook` returns whether it should stay installed.
        func setOnTrackWrite(_ hook: (@Sendable (Bool) -> Bool)?) { onTrackWrite = hook }

        func setEventSink(_ sink: @escaping @Sendable (VoiceEngineEvent) -> Void) async { self.sink = sink }
        func diagnostics() async -> VoiceEngineDiagnostics { VoiceEngineDiagnostics() }
        func start(config: VoiceEngineConfig) async -> Result<Void, VoiceEngineError> {
            calls.append("start")
            return .success(())
        }
        func createOffer() async -> Result<Void, VoiceEngineError> {
            calls.append("createOffer")
            return .success(())
        }
        func createAnswer() async -> Result<Void, VoiceEngineError> { .success(()) }
        func applyRemoteDescription(kind: SdpKind, sdp: String) async -> Result<Void, VoiceEngineError> { .success(()) }
        func addRemoteCandidate(candidate: String, sdpMid: String?, sdpMlineIndex: Int) async
            -> Result<Void, VoiceEngineError> { .success(()) }
        func setMicrophoneMuted(_ muted: Bool) async {
            self.muted = muted
            calls.append("setMicrophoneMuted(\(muted))")
            if let hook = onTrackWrite, !hook(muted) { onTrackWrite = nil }
        }
        func stop() async { calls.append("stop") }
        func release() async { calls.append("release") }
        func refreshDiagnostics() async {}
    }

    private struct Rig {
        let controller: VoiceController
        let engine: HookedEngine
        let audio: FakeVoiceAudioSession
        let transport: RecordingVoiceTransport
    }

    private func voiceUp() async throws -> Rig {
        let engine = HookedEngine()
        let audio = FakeVoiceAudioSession()
        let transport = RecordingVoiceTransport()
        let ids = SequencedVoiceSessionIds(Self.voiceId)
        let controller = VoiceController(
            engine: engine, audioSession: audio, transport: transport, isLocalLeader: true,
            localTrackId: "ridelink-voice", newVoiceSessionId: { ids.next() })
        await controller.attach()
        controller.selectPolicy(.modeC)
        await controller.start(controlGeneration: testControlGenerationA)
        try await awaitThat("createOffer") { await engine.recordedCalls().contains("createOffer") }
        await engine.emit(.offerCreated(voiceSessionId: VoiceSessionId(Self.voiceId), sdp: "v=0\r\n"))
        try await awaitThat("offer sent, capture open") {
            let offered = await transport.sentSignals().contains { if case .offer = $0 { return true } else { return false } }
            let open = await audio.isOpen()
            return offered && open
        }
        try await awaitThat("the gate pushed silence on engine start") { await engine.mutedState() == true }
        return Rig(controller: controller, engine: engine, audio: audio, transport: transport)
    }

    private func awaitThat(_ what: String, boundMs: Int = 5_000, _ condition: () async -> Bool) async throws {
        let ok = await HostileHosts.eventually(boundMs: boundMs, condition)
        if !ok { XCTFail("timed out waiting for '\(what)'"); throw ControlTransportError.notReady }
    }

    /// After the controller has shut down (End Session), nothing that arrives late — a PTT press or an un-mute
    /// from the UI, a peer `VOICE_STATE`, an engine callback, a Start — can enable the track, send a frame or
    /// reopen capture. Mirrors Android's case of the same name.
    func testLatePttMuteSignalAndEngineCallbacksAfterShutdownEnableNothingSendNothingAndReopenNothing() async throws {
        let rig = try await voiceUp()
        rig.controller.setPushToTalkHeld(true)
        try await awaitThat("the press enabled the track") { await rig.engine.mutedState() == false }
        await rig.controller.shutdown()
        let open = await rig.audio.isOpen()
        XCTAssertFalse(open, "shutdown released capture")
        let callsBefore = await rig.engine.recordedCalls().count
        let attemptsBefore = await rig.transport.attemptedSends().count
        let opensBefore = await rig.audio.captureCounts().opened

        rig.controller.setPushToTalkHeld(false)
        rig.controller.setPushToTalkHeld(true)
        await rig.controller.setMicrophoneMuted(false)
        rig.controller.submit(
            .state(voiceSessionId: VoiceSessionId(Self.voiceId), state: .active, micMuted: false, mode: .ptt),
            controlGeneration: testControlGenerationA)
        await rig.engine.emit(.transportStateChanged(voiceSessionId: VoiceSessionId(Self.voiceId), state: .connected))
        await rig.controller.start(controlGeneration: testControlGenerationA)
        try await Task.sleep(nanoseconds: 200_000_000)

        let late = await rig.engine.recordedCalls().dropFirst(callsBefore)
        XCTAssertFalse(late.contains("setMicrophoneMuted(false)"), "a late input enabled the track: \(Array(late))")
        XCTAssertFalse(late.contains("start"), "a late input rebuilt the engine: \(Array(late))")
        let attempts = await rig.transport.attemptedSends().count
        XCTAssertEqual(attempts, attemptsBefore, "a late input sent a frame")
        let opens = await rig.audio.captureCounts().opened
        XCTAssertEqual(opens, opensBefore, "a late input reopened capture")
        let stillClosed = await rig.audio.isOpen()
        XCTAssertFalse(stillClosed)
    }

    func testAReleaseOfferedDuringThePressesOwnTrackEnableLeavesTheTrackSilentWhileTheSendIsParked() async throws {
        let rig = try await voiceUp()
        await rig.transport.armSendGate(.voiceState)
        // The release lands inside the very engine call that enables the track for the press.
        let controller = rig.controller
        await rig.engine.setOnTrackWrite { muted in
            guard !muted else { return true }
            controller.setPushToTalkHeld(false)
            return false
        }
        rig.controller.setPushToTalkHeld(true)
        try await awaitThat("the press's VOICE_STATE parked") { await rig.transport.isSendGateHolding() }
        try await awaitThat("the release silenced the track", boundMs: 500) { await rig.engine.mutedState() == true }

        await rig.transport.releaseSendGate(result: true)
        try await awaitThat("the release announced") {
            guard case .state(_, _, let micMuted, _)? = await rig.transport.sentSignals().last else { return false }
            return micMuted
        }
        let muted = await rig.engine.mutedState()
        XCTAssertEqual(muted, true)
        let counts = await rig.audio.captureCounts()
        XCTAssertEqual(counts.opened, 1, "the gate never touches the capture device")
        XCTAssertEqual(counts.closed, 0)
        await rig.controller.shutdown()
    }

    func testAReleaseCoalescedAwayByARePressWhileTheSendIsParkedStillEndsTransmitting() async throws {
        let rig = try await voiceUp()
        await rig.transport.armSendGate(.voiceState)
        rig.controller.setPushToTalkHeld(true)
        try await awaitThat("the press's VOICE_STATE parked") { await rig.transport.isSendGateHolding() }
        let enabled = await rig.engine.mutedState()
        XCTAssertEqual(enabled, false, "precondition: the press enabled the track")

        rig.controller.setPushToTalkHeld(false)
        try await awaitThat("the release silenced the track", boundMs: 500) { await rig.engine.mutedState() == true }
        rig.controller.setPushToTalkHeld(true)
        try await Task.sleep(nanoseconds: 100_000_000)
        let early = await rig.engine.mutedState()
        XCTAssertEqual(early, true, "opening the gate stays the consumer's: nothing enabled it early")

        let callsBefore = await rig.engine.recordedCalls().count
        await rig.transport.releaseSendGate(result: true)
        // The mailbox kept only the second press; the table's micMuted never changed, so only the consumer's
        // re-assertion can bring the track back.
        try await awaitThat("the re-press re-enabled the track") { await rig.engine.mutedState() == false }
        let after = await rig.engine.recordedCalls().dropFirst(callsBefore)
        XCTAssertTrue(after.contains("setMicrophoneMuted(false)"))
        let diagnostics = await rig.controller.currentDiagnostics()
        XCTAssertFalse(diagnostics.micMuted, "wire and track agree: transmitting")
        let counts = await rig.audio.captureCounts()
        XCTAssertEqual(counts.opened, 1)
        XCTAssertEqual(counts.closed, 0)
        await rig.controller.shutdown()
    }
}
