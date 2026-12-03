import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// STATUS §4 problem 158, ADR-031 §1–§3: **local session termination never depends on the peer.** Mirrors
/// Android's `AuthoritativeSessionTerminationTest`.
///
/// `StalledPeerTerminationTests` and `KeepaliveLivenessTests` are the regressions that also run against the
/// pre-fix sources; this file pins the fix itself — `ControlSessionManager.retireAuthority()`, synchronous
/// and nonisolated so the main actor can call it with no hop, and what it guarantees — over real TLS 1.3.
///
/// **Coverage limit, stated rather than implied:** `ios/RideLink.xcodeproj` has no unit-test bundle (STATUS
/// §4 problem 22), so `SessionCoordinator.retireSession`'s ordering itself cannot be driven here. What is
/// driven is every production component it orders, in that order: `retireAuthority()`, then the voice
/// controller's `requestStop()`, then `shutdown()` — the voice case below runs exactly that sequence
/// against a real stalled relay.
final class AuthoritativeSessionTerminationTests: XCTestCase {
    private static let releaseBoundMs: UInt64 = 500
    private static let shutdownBoundMs: UInt64 = 5_000

    func testRetireAuthorityIsSynchronousAbandonsAParkedSendAnnouncesOnceAndTheCloseFollowsWithinTheDeadline() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        let writer = try await TerminationHarness.stallSendPath(live)
        let sut = live.sut

        let started = TerminationHarness.nowNs()
        let retired = sut.retireAuthority()
        let retiredUs = (TerminationHarness.nowNs() - started) / 1_000
        XCTAssertEqual(retired, live.generation, "it reports the generation it retired")
        XCTAssertNil(sut.liveAuthenticatedGeneration(), "authority is gone when it returns, with no hop into the actor")
        let released = await TerminationHarness.finishes(withinMs: Self.releaseBoundMs) { await writer.value }
        let releasedMs = TerminationHarness.msSince(started)
        XCTAssertTrue(released, "the parked send was not abandoned by the retirement")

        let finished = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await sut.shutdown() }
        let totalMs = TerminationHarness.msSince(started)
        XCTAssertTrue(finished)
        print("P141-IOS non-cooperative End: authority retired in \(retiredUs)us, parked send released after \(releasedMs)ms, shutdown (BYE deadline + close) complete after \(totalMs)ms")
        XCTAssertEqual(live.log.linkLosses.count, 1, "exactly one boundary")
        XCTAssertEqual(live.log.linkLosses.first?.0, .userEnded)
        XCTAssertEqual(live.log.linkLosses.first?.1, live.generation)
        let held = await sut.heldPingCount
        XCTAssertEqual(held, 0, "no PING outlives the session")
        let pending = await sut.pendingPingCount
        XCTAssertEqual(pending, 0)
        live.peerSocket.close()
    }

    /// Phase 5A probe B2 with the real relay, in `SessionCoordinator.retireSession`'s order: the voice
    /// controller's single consumer is parked inside a `VOICE_STATE` send the peer will never drain, so its
    /// stop — and the capture release it carries — cannot run until that send returns. Retiring authority
    /// returns it at once; the closing `VOICE_STATE` then meets a retired lifetime and is refused.
    func testAVoiceControllerParkedInAStalledSendReleasesCaptureAsSoonAsAuthorityIsRetired() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        let engine = FakeVoiceEngine()
        let audio = FakeVoiceAudioSession()
        let relay = await live.sut.voiceRelay()
        let transport = ObservedTransport(relay)
        let ids = SequencedVoiceSessionIds("11111111111111111111111111111111", "22222222222222222222222222222222")
        let controller = VoiceController(
            engine: engine, audioSession: audio, transport: transport, isLocalLeader: true,
            localTrackId: "ridelink-voice", monotonicNowUs: TerminationHarness.monotonic, newVoiceSessionId: ids.next)
        await controller.attach()
        await controller.start(controlGeneration: live.generation)
        let offering = await HostileHosts.eventually { await engine.recordedCalls().contains("createOffer") }
        XCTAssertTrue(offering)
        await engine.emit(.offerCreated(voiceSessionId: VoiceSessionId("11111111111111111111111111111111"), sdp: "v=0\r\n"))
        let opened = await HostileHosts.eventually { await audio.isOpen() && transport.returned.value > 0 }
        XCTAssertTrue(opened, "the scenario needs capture open and the offer sent")

        let writer = try await TerminationHarness.stallSendPath(live)
        // A PTT press is a VOICE_STATE (`mic_muted: false`): the consumer parks behind the stalled transport,
        // with the outbound track already enabled — the case End must cut off.
        controller.setPushToTalkHeld(true)
        let parked = await HostileHosts.eventually { transport.inFlightForMs() >= 1_000 }
        XCTAssertTrue(parked, "the consumer never parked in a send")
        let stillOpen = await audio.isOpen()
        XCTAssertTrue(stillOpen)

        let started = TerminationHarness.nowNs()
        live.sut.retireAuthority()          // SessionCoordinator.retireSession, step 1
        controller.requestStop()            // step 2, on the same stack
        let sut = live.sut
        let shutdown = Task { await sut.shutdown() } // step 3, in parallel
        let released = await HostileHosts.eventually(boundMs: Int(Self.releaseBoundMs)) { await !audio.isOpen() }
        let releasedMs = TerminationHarness.msSince(started)
        XCTAssertTrue(released, "capture was still open \(Self.releaseBoundMs) ms after End")
        let calls = await engine.recordedCalls()
        XCTAssertTrue(calls.contains("release"), "the capture device was released")
        // The closing VOICE_STATE met a retired lifetime: refused, not written. (Asserted on its own send's
        // result, not the relay's counter — the shutdown running in parallel resets the counters.)
        let closing = await HostileHosts.eventually(boundMs: Int(Self.releaseBoundMs)) { transport.closedStateResults.contains(false) }
        XCTAssertTrue(closing, "the closing VOICE_STATE was not refused")
        XCTAssertFalse(transport.closedStateResults.contains(true), "a closing VOICE_STATE was written after End")
        let stopped = await TerminationHarness.finishes(withinMs: Self.releaseBoundMs) { await controller.shutdown() }
        XCTAssertTrue(stopped, "the voice controller's shutdown waited on the peer")
        print("P141-IOS non-cooperative End: capture released \(releasedMs)ms after End (BYE deadline 1000ms)")
        _ = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await shutdown.value }
        writer.cancel()
        live.peerSocket.close()
    }

    func testEndSessionRacingATransportFailureAnnouncesExactlyOneBoundary() async throws {
        var owners: [String: Int] = [:]
        for round in 0..<8 {
            let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
            let sut = live.sut, socket = live.peerSocket
            async let ended: Void = { sut.retireAuthority(); await sut.beginShutdown() }()
            async let failed: Void = { socket.close() }()
            _ = await (ended, failed)
            _ = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await sut.shutdown() }
            try await Task.sleep(nanoseconds: 100_000_000)
            XCTAssertEqual(live.log.linkLosses.count, 1, "round \(round): one boundary for one ended lifetime, was \(live.log.linkLosses)")
            XCTAssertEqual(live.log.linkLosses.first?.1, live.generation, "round \(round)")
            XCTAssertEqual(live.log.connects, 1, "round \(round): nothing reconnected after the original session")
            owners["\(live.log.linkLosses.first.map { "\($0.0)" } ?? "none")", default: 0] += 1
        }
        print("P141-IOS End vs transport failure, 8 rounds: boundary owner \(owners)")

        // The other ordering, deterministic: the transport fails and is announced first; End then finds
        // nothing to retire and announces nothing.
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        live.peerSocket.close()
        let lost = await HostileHosts.eventually { !live.log.linkLosses.isEmpty }
        XCTAssertTrue(lost)
        XCTAssertNil(live.sut.retireAuthority(), "nothing authenticated was left for End Session to retire")
        await live.sut.shutdown()
        XCTAssertEqual(live.log.linkLosses.map { "\($0.0)" }, ["network"], "still exactly one boundary")
    }

    func testRepeatedAndConcurrentEndSessionRequestsSendOneByeAnnounceOnceAndAllReturn() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        let socket = live.peerSocket
        let byes = TerminationHarness.Counter()
        let reader = Task {
            while true {
                guard case .frame(let envelope, _) = await socket.readFrame() else { return }
                if envelope.type == "BYE" { byes.increment() }
            }
        }
        let sut = live.sut
        async let a: Int64? = sut.retireAuthority()
        async let b: Int64? = sut.retireAuthority()
        async let c: Void = sut.shutdown()
        async let d: Void = sut.shutdown()
        _ = await (a, b, c, d)
        let done = await TerminationHarness.finishes(withinMs: 5_000) { await reader.value }
        XCTAssertTrue(done, "the peer's connection was closed")
        XCTAssertEqual(live.log.linkLosses.map { "\($0.0)" }, ["userEnded"], "one boundary")
        XCTAssertEqual(byes.value, 1, "one courtesy BYE however many times End was pressed")
    }

    func testAPromotionAfterEndCannotReactivateItNorCanALadderStartedAfterIt() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        live.sut.retireAuthority()
        // The listener is open until `shutdown()`: a trusted phone dialling in now completes TLS and HELLO
        // and must still be refused — the lifetime is latched.
        let (late, outcome) = try await HostileHosts.helloAs(live.peer, port: live.port, host: HostileHosts.peerHost)
        if case .success = outcome {
            let closed = await TerminationHarness.finishes(withinMs: 10_000) {
                while case .frame = await late.readFrame() {}
            }
            XCTAssertTrue(closed, "the late dial was not closed")
        }
        late.close()
        await live.sut.beginReconnect(local: live.sutPeer.local, host: HostileHosts.peerHost, port: 9)
        try await Task.sleep(nanoseconds: 3_000_000_000)
        XCTAssertNil(live.sut.liveAuthenticatedGeneration(), "nothing authenticated after End")
        XCTAssertEqual(live.log.connects, 1, "no .connected after End beyond the original session's")
        let attempts = await live.sut.reconnectCount
        XCTAssertEqual(attempts, 0, "no ladder ran after End")
        await live.sut.shutdown()
        live.peerSocket.close()
    }

    func testACooperativePeerReceivesTheByeAtOnceAndALaterSessionAuthenticatesAfresh() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let sut = sutPeer.manager(monotonicNowUs: TerminationHarness.monotonic)
        let other = peer.manager(monotonicNowUs: TerminationHarness.monotonic)
        let sutLog = TerminationHarness.EventLog(), peerLog = TerminationHarness.EventLog()
        await sut.setOnEvent { sutLog.add($0) }
        await other.setOnEvent { peerLog.add($0) }
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)
        let connected = await HostileHosts.eventually { await sut.diagnostics.controlState == .connected }
        XCTAssertTrue(connected)
        let first = try XCTUnwrap(sut.liveAuthenticatedGeneration())

        let started = TerminationHarness.nowNs()
        sut.retireAuthority()
        let retiredUs = (TerminationHarness.nowNs() - started) / 1_000
        await sut.shutdown()
        let totalMs = TerminationHarness.msSince(started)
        let told = await HostileHosts.eventually(boundMs: 2_000) { !peerLog.linkLosses.isEmpty }
        let toldMs = TerminationHarness.msSince(started)
        XCTAssertTrue(told)
        XCTAssertEqual(peerLog.linkLosses.first?.0, .bye, "the cooperative peer ended on the BYE, not on a bare close")
        print("P141-IOS cooperative End: authority retired in \(retiredUs)us, shutdown complete after \(totalMs)ms, peer had the BYE by \(toldMs)ms")
        XCTAssertLessThan(totalMs, 900, "a reading peer must not cost the BYE deadline")

        let again = try await sut.startListening(local: sutPeer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: again, local: peer.local)
        let reconnected = await HostileHosts.eventually { sut.liveAuthenticatedGeneration() != nil }
        XCTAssertTrue(reconnected, "a later legitimate session must authenticate")
        XCTAssertEqual(sut.liveAuthenticatedGeneration(), first + 1, "a fresh generation, never the ended one")
        await sut.shutdown()
        await other.shutdown()
    }

    func testABulkTokenMintedUnderTheSessionStopsValidatingTheInstantEndRetiresIt() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        let tokens = BulkTokenTable(monotonicNowUs: TerminationHarness.monotonic)
        let transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5D")
        let current = await live.sut.currentAuthGeneration
        let token = await tokens.issue(transferId: transferId, generation: current)
        let sut = live.sut
        let liveGeneration: @Sendable () -> Int64 = { sut.liveAuthenticatedGeneration() ?? Int64.min }
        let before = await tokens.isAuthorizable(transferId: transferId, currentGeneration: liveGeneration())
        XCTAssertTrue(before)
        let started = TerminationHarness.nowNs()
        sut.retireAuthority()
        let afterwards = await tokens.isAuthorizable(transferId: transferId, currentGeneration: liveGeneration())
        let consumed = await tokens.validateAndConsume(transferId: transferId, presentedToken: token, currentGeneration: liveGeneration())
        print("P141-IOS transfer authorisation invalid \((TerminationHarness.nowNs() - started) / 1_000)us after End")
        XCTAssertFalse(afterwards, "dead the moment authority is retired")
        XCTAssertFalse(consumed, "and refused if presented")
        let unchanged = await sut.currentAuthGeneration
        XCTAssertEqual(unchanged, current, "the counter is unchanged — why liveness is what the bulk check reads")
        await sut.shutdown()
        live.peerSocket.close()
    }

    func testTheRecordBoxRefusesAndRetiresARecordInstalledAfterTheLatch() {
        let box = AuthenticatedConnectionBox()
        let first = AuthenticatedConnection(connection: .unstartedForTesting(isInitiator: true), generation: 1)
        XCTAssertTrue(box.install(first))
        XCTAssertEqual(box.retireAndLatch(), 1)
        XCTAssertTrue(first.retirement.isRetired)
        XCTAssertEqual(box.takeRetiredByLatch(), 1)
        XCTAssertNil(box.takeRetiredByLatch(), "the latch's generation is handed out once")
        let late = AuthenticatedConnection(connection: .unstartedForTesting(isInitiator: true), generation: 2)
        XCTAssertFalse(box.install(late), "a late activation cannot authenticate a latched lifetime")
        XCTAssertTrue(late.retirement.isRetired, "and is retired, so nothing can write under it")
        XCTAssertNil(box.current())
        XCTAssertNil(box.retireAndLatch(), "retirement hands a record to exactly one caller")
        box.reopen()
        let fresh = AuthenticatedConnection(connection: .unstartedForTesting(isInitiator: true), generation: 3)
        XCTAssertTrue(box.install(fresh))
        XCTAssertEqual(box.clear()?.generation, 3)
        XCTAssertNil(box.clear())
    }

    /// Wraps the real relay, recording how long the oldest send has been waiting.
    private final class ObservedTransport: VoiceSignalTransport, @unchecked Sendable {
        private let inner: VoiceSignalRelay
        let returned = TerminationHarness.Counter()
        private let inFlightSince = TerminationHarness.Stamp(0)
        private let lock = NSLock()
        private var closedResults: [Bool] = []

        /// Each `VOICE_STATE { state: "closed" }` send's result, in order.
        var closedStateResults: [Bool] { lock.lock(); defer { lock.unlock() }; return closedResults }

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
            if case .state(_, .closed, _, _) = signal { record(ok) }
            return ok
        }

        private func record(_ result: Bool) {
            lock.lock()
            closedResults.append(result)
            lock.unlock()
        }
    }
}
