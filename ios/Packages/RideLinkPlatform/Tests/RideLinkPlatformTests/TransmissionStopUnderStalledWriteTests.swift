import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// Phase 5B.1 acceptance review (STATUS §4 problem 164, ADR-021 Amendment A10): **a local action that stops
/// microphone transmission takes effect without the peer's cooperation and without any network write.**
/// Mirrors Android's `TransmissionStopUnderStalledWriteTest`.
///
/// The voice controller has one consumer, and it performs every `VOICE_*` send itself. A PTT press enables the
/// outbound track and then sends its `VOICE_STATE`; if the peer has stopped reading, that send parks — and
/// before this fix the release (or a Mute) queued behind it, so the outbound WebRTC track stayed **enabled**
/// until PROTOCOL §1's keepalive ended the control link. The media plane is UDP and does not share the control
/// connection's stall, so an enabled track there is microphone audio leaving this phone.
///
/// Real TLS 1.3, the real relay, a trusted peer that completed `HELLO` and stopped reading, and the phone
/// under test on the **real** monotonic clock — so an unfixed run shows where its keepalive ends the delay.
/// The engine is a fake: what is measured is the outbound track's enabled flag, separately from the control
/// message that announces it — not that the peer stops hearing anything. Timings print as `P164-IOS`.
final class TransmissionStopUnderStalledWriteTests: XCTestCase {
    private static let voiceId = "11111111111111111111111111111111"
    private static let gateBoundMs = 100
    private static let keepaliveScaleBoundMs = 15_000

    private struct Rig {
        let live: TerminationHarness.Live
        let engine: FakeVoiceEngine
        let audio: FakeVoiceAudioSession
        let transport: ObservedTransport
        let controller: VoiceController
    }

    private func voiceUp(policy: IntercomPolicy) async throws -> Rig {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.monotonic)
        let engine = FakeVoiceEngine()
        let audio = FakeVoiceAudioSession()
        let transport = ObservedTransport(await live.sut.voiceRelay())
        let ids = SequencedVoiceSessionIds(Self.voiceId, "22222222222222222222222222222222")
        let controller = VoiceController(
            engine: engine, audioSession: audio, transport: transport, isLocalLeader: true,
            localTrackId: "ridelink-voice", monotonicNowUs: TerminationHarness.monotonic, newVoiceSessionId: ids.next)
        await controller.attach()
        controller.selectPolicy(policy)
        await controller.start(controlGeneration: live.generation)
        let offering = await HostileHosts.eventually { await engine.recordedCalls().contains("createOffer") }
        XCTAssertTrue(offering)
        await engine.emit(.offerCreated(voiceSessionId: VoiceSessionId(Self.voiceId), sdp: "v=0\r\n"))
        let opened = await HostileHosts.eventually { await audio.isOpen() && transport.returned.value > 0 }
        XCTAssertTrue(opened, "the scenario needs capture open and the offer sent")
        return Rig(live: live, engine: engine, audio: audio, transport: transport, controller: controller)
    }

    private func awaitConsumerParked(_ rig: Rig) async {
        let parked = await HostileHosts.eventually { rig.transport.inFlightForMs() >= 1_000 }
        XCTAssertTrue(parked, "the consumer never parked in a send")
    }

    /// Milliseconds until the track is silent, polling every millisecond; nil if it never was within the bound.
    private func msUntilSilent(_ rig: Rig, boundMs: Int) async -> UInt64? {
        let started = TerminationHarness.nowNs()
        while TerminationHarness.msSince(started) < UInt64(boundMs) {
            if await rig.engine.mutedState() == true { return TerminationHarness.msSince(started) }
            try? await Task.sleep(nanoseconds: 1_000_000)
        }
        return nil
    }

    private func measureStop(_ rig: Rig, _ label: String, _ stop: () async -> Void) async -> UInt64? {
        let started = TerminationHarness.nowNs()
        await stop()
        let silent = await msUntilSilent(rig, boundMs: Self.keepaliveScaleBoundMs)
        // From the instant the stop was offered to the first observation of a silent track.
        let total = silent.map { _ in TerminationHarness.msSince(started) }
        print("P164-IOS \(label) behind a stalled write: track silent after \(total.map { "\($0)" } ?? "never") ms; consumer still parked: \(rig.transport.inFlightForMs() > 0)")
        return total
    }

    private func tearDown(_ rig: Rig, writer: Task<Void, Never>) async {
        let sut = rig.live.sut
        _ = await TerminationHarness.finishes(withinMs: 5_000) { await sut.shutdown() }
        writer.cancel()
        let controller = rig.controller
        _ = await TerminationHarness.finishes(withinMs: 5_000) { await controller.shutdown() }
        rig.live.peerSocket.close()
    }

    func testAPttReleaseWhileTheConsumerIsParkedInAStalledWriteDisablesTheOutboundTrackAtOnce() async throws {
        let rig = try await voiceUp(policy: .modeC)
        let writer = try await TerminationHarness.stallSendPath(rig.live)
        rig.controller.setPushToTalkHeld(true)
        await awaitConsumerParked(rig)
        let enabled = await rig.engine.mutedState()
        XCTAssertEqual(enabled, false, "precondition: the press enabled the outbound track")
        let counts = await rig.audio.captureCounts()

        let silencedMs = await measureStop(rig, "PTT release") { rig.controller.setPushToTalkHeld(false) }
        XCTAssertNotNil(silencedMs, "the outbound track was still enabled \(Self.keepaliveScaleBoundMs) ms after release")
        XCTAssertLessThanOrEqual(silencedMs ?? .max, UInt64(Self.gateBoundMs), "the outbound track stayed enabled after release")
        XCTAssertEqual(rig.live.sut.liveAuthenticatedGeneration(), rig.live.generation, "the gate did not need the link to end")
        XCTAssertGreaterThan(rig.transport.inFlightForMs(), 0, "the consumer is still parked: the gate did not wait for the write")
        let stillOpen = await rig.audio.isOpen()
        XCTAssertTrue(stillOpen, "transmission is gated, the capture device is untouched (ADR-021)")
        let after = await rig.audio.captureCounts()
        XCTAssertEqual(after.opened, counts.opened)
        XCTAssertEqual(after.closed, 0)
        let calls = await rig.engine.recordedCalls()
        XCTAssertFalse(calls.contains("release"))
        await tearDown(rig, writer: writer)
    }

    func testMuteWhileTheConsumerIsParkedInAStalledWriteDisablesTheOutboundTrackAtOnce() async throws {
        let rig = try await voiceUp(policy: .modeC)
        let writer = try await TerminationHarness.stallSendPath(rig.live)
        rig.controller.setPushToTalkHeld(true)
        await awaitConsumerParked(rig)
        let enabled = await rig.engine.mutedState()
        XCTAssertEqual(enabled, false, "precondition: the press enabled the outbound track")

        let silencedMs = await measureStop(rig, "Mute (PTT held)") { await rig.controller.setMicrophoneMuted(true) }
        XCTAssertNotNil(silencedMs, "the outbound track was still enabled \(Self.keepaliveScaleBoundMs) ms after Mute")
        XCTAssertLessThanOrEqual(silencedMs ?? .max, UInt64(Self.gateBoundMs), "the outbound track stayed enabled after Mute")
        XCTAssertEqual(rig.live.sut.liveAuthenticatedGeneration(), rig.live.generation)
        let stillOpen = await rig.audio.isOpen()
        XCTAssertTrue(stillOpen)
        await tearDown(rig, writer: writer)
    }

    /// Mode A (full duplex): the track is enabled with no button held. Mute must still cut it at once — and
    /// backgrounding (a PTT "release") must **not**, because a continuous policy has no button to release.
    func testUnderAContinuousPolicyMuteCutsTheTrackAtOnceAndBackgroundingDoesNot() async throws {
        let rig = try await voiceUp(policy: .modeA)
        let live = await HostileHosts.eventually { await rig.engine.mutedState() == false }
        XCTAssertTrue(live, "precondition: continuous transmission")
        // Muted while the path is still clear, so that un-muting below is a VOICE_STATE of its own.
        let sentBefore = rig.transport.returned.value
        await rig.controller.setMicrophoneMuted(true)
        let muted = await HostileHosts.eventually {
            await rig.engine.mutedState() == true && rig.transport.returned.value > sentBefore
        }
        XCTAssertTrue(muted)
        let writer = try await TerminationHarness.stallSendPath(rig.live)
        await rig.controller.setMicrophoneMuted(false)
        await awaitConsumerParked(rig)
        let transmitting = await rig.engine.mutedState()
        XCTAssertEqual(transmitting, false, "precondition: continuous transmission, consumer parked")

        rig.controller.onAppBackgrounded()
        try await Task.sleep(nanoseconds: 200_000_000)
        let afterBackground = await rig.engine.mutedState()
        XCTAssertEqual(afterBackground, false, "backgrounding must not cut a continuous policy's transmission")

        let silencedMs = await measureStop(rig, "Mute (continuous)") { await rig.controller.setMicrophoneMuted(true) }
        XCTAssertNotNil(silencedMs)
        XCTAssertLessThanOrEqual(silencedMs ?? .max, UInt64(Self.gateBoundMs), "the outbound track stayed enabled after Mute")
        await tearDown(rig, writer: writer)
    }

    /// Nothing that finishes late re-enables the track: when the parked send completes, the consumer catches
    /// up — the release is applied, its `VOICE_STATE` says `mic_muted: true`, and no `setMicrophoneMuted(false)`
    /// follows the release. Then an ordinary press and release still work.
    func testWhenTheStalledWriteCompletesNothingReEnablesTheTrackAndLaterPttPressesStillWork() async throws {
        let rig = try await voiceUp(policy: .modeC)
        let writer = try await TerminationHarness.stallSendPath(rig.live)
        rig.controller.setPushToTalkHeld(true)
        await awaitConsumerParked(rig)
        rig.controller.setPushToTalkHeld(false)
        let silenced = await HostileHosts.eventually { await rig.engine.mutedState() == true }
        XCTAssertTrue(silenced)
        await rig.engine.clearCalls()

        // The peer reads again: the parked sends complete and the consumer resumes and catches up.
        writer.cancel()
        let socket = rig.live.peerSocket
        // Read outside the task: Swift 6.3's region-based isolation checker (CI's Xcode 26.6) rejects a `Task`
        // here that refers to `Self` (STATUS §4 problem 174).
        let voiceId = Self.voiceId
        let mutedAnnounced = TerminationHarness.Counter()
        let reader = Task {
            while true {
                guard case .frame(let envelope, _) = await socket.readFrame() else { return }
                guard envelope.type == "VOICE_STATE",
                      case .parsed(.state(let id, _, let micMuted, _)) = VoiceSignalCodec.parse(type: envelope.type, payload: envelope.payload),
                      id?.value == voiceId, micMuted else { continue }
                mutedAnnounced.increment()
            }
        }
        let announced = await HostileHosts.eventually { mutedAnnounced.value > 0 }
        XCTAssertTrue(announced, "the release's VOICE_STATE (mic_muted: true) never reached the peer")
        try await Task.sleep(nanoseconds: 200_000_000)
        let after = await rig.engine.recordedCalls()
        XCTAssertFalse(after.contains("setMicrophoneMuted(false)"), "a late consumer action re-enabled the track: \(after)")
        let stillMuted = await rig.engine.mutedState()
        XCTAssertEqual(stillMuted, true)

        rig.controller.setPushToTalkHeld(true)
        let pressed = await HostileHosts.eventually { await rig.engine.mutedState() == false }
        XCTAssertTrue(pressed, "an ordinary press after the catch-up must transmit")
        rig.controller.setPushToTalkHeld(false)
        let released = await HostileHosts.eventually { await rig.engine.mutedState() == true }
        XCTAssertTrue(released)
        let counts = await rig.audio.captureCounts()
        XCTAssertEqual(counts.opened, 1)
        XCTAssertEqual(counts.closed, 0)
        let sut = rig.live.sut
        _ = await TerminationHarness.finishes(withinMs: 5_000) { await sut.shutdown() }
        let controller = rig.controller
        _ = await TerminationHarness.finishes(withinMs: 5_000) { await controller.shutdown() }
        socket.close()
        reader.cancel()
    }

    /// Wraps the real relay, recording how long the oldest send has been waiting.
    private final class ObservedTransport: VoiceSignalTransport, @unchecked Sendable {
        private let inner: VoiceSignalRelay
        let returned = TerminationHarness.Counter()
        private let inFlightSince = TerminationHarness.Stamp(0)

        init(_ inner: VoiceSignalRelay) { self.inner = inner }

        func inFlightForMs() -> UInt64 {
            let since = inFlightSince.get
            return since == 0 ? 0 : TerminationHarness.msSince(since)
        }

        func send(_ signal: VoiceSignal, controlGeneration: Int64?) async -> Bool {
            if inFlightSince.get == 0 { inFlightSince.set(TerminationHarness.nowNs()) }
            let ok = await inner.send(signal, controlGeneration: controlGeneration)
            inFlightSince.set(0)
            returned.increment()
            return ok
        }
    }
}
