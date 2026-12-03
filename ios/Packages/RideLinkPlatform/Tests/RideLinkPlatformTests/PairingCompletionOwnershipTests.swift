import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// ADR-031 Amendment A2: **a pairing's completion belongs to the exchange that began it, the listening lifetime
/// that exchange was begun in, and that promotion's own pending activation** — never to whatever pairing,
/// prompt, pairing mode or pending activation happens to be live when the completion runs. Mirrors Android's
/// `PairingCompletionOwnershipTest`.
///
/// On this platform the window is the acceptor's `PAIR_RESULT` write: the other user has confirmed, this user
/// confirms, `PairingExchange` writes the pin, and the write suspends the actor before the completion is applied.
/// Each test parks that completion at `LifecycleProbe.pairingResultWritten` — the pin already written — while End
/// Session runs and, in one of them, while a second listening lifetime starts a fresh pairing of its own — with a
/// different unknown phone, under explicit pairing mode, because the first phone is already trusted. Before
/// the fix, releasing it cleared the successor's exchange, prompt and pairing mode, emitted `.pairingSucceeded`,
/// and **activated the successor's unconfirmed pairing** through the live pending activation. Both users had
/// confirmed the first pairing, so its pin persisting is correct and is asserted.
///
/// Android's third case — a stale *rejection* — has no counterpart: here `failPairing` runs with no suspension
/// since the check that reached it, so a rejection cannot outlive its session. Its ownership proof is mirrored.
///
/// Real TLS 1.3 and real identity keys; no sleep decides an ordering — the park is a continuation.
final class PairingCompletionOwnershipTests: XCTestCase {
    private typealias Log = PromotionShutdownRaceTests.OrderedLog
    private typealias Park = PromotionShutdownRaceTests.Suspension
    private static let settleNs: UInt64 = 500_000_000
    private static let shutdownBoundMs: UInt64 = 3_000

    /// The other phone's side of one connection: it dialled, so it is PROTOCOL §4.5's initiator.
    private struct PeerSide {
        let socket: ControlConnection
        let sessionId: SessionId
        let peer: TestPeer
        let seq = SeqCounter()

        /// The other user confirms, and the SUT is proven to have read it before this returns: a `PING` follows
        /// on the same read loop, and its `PONG` is awaited.
        func confirm() async throws {
            try await socket.writeFrame(ControlMessages.pairConfirm(
                localPeerId: peer.peerId, sessionId: sessionId, seq: seq.nextSeq(),
                sentAtMonoUs: TerminationHarness.monotonic(), accepted: true))
            let t1 = TerminationHarness.monotonic()
            try await socket.writeFrame(ControlMessages.ping(
                localPeerId: peer.peerId, sessionId: sessionId, seq: seq.nextSeq(),
                sentAtMonoUs: t1, t1MonoUs: t1))
            while true {
                guard case .frame(let envelope, _) = await socket.readFrame() else {
                    return XCTFail("the SUT ended the connection before answering")
                }
                if envelope.type == "PONG", envelope.payload["t1_mono_us"]?.int64Value == t1 { return }
            }
        }
    }

    private struct Rig {
        let sut: ControlSessionManager
        let log: Log
        let sutPeer: TestPeer
        let peer: TestPeer
        /// The successor lifetime's phone: unknown, and paired only under explicit pairing mode (ADR-030 A2).
        let successor: TestPeer
    }

    private func rig() async throws -> Rig {
        let sutPeer = try TestSessions.unpairedPeer("1111111111111111")
        let peer = try TestSessions.unpairedPeer("9999999999999999", name: "B")
        let successor = try TestSessions.unpairedPeer("8888888888888888", name: "C")
        let sut = ControlSessionManager(
            localPeerId: sutPeer.peerId,
            channel: sutPeer.channel(),
            trustedPeers: sutPeer.trustedPeers,
            monotonicNowUs: TerminationHarness.monotonic,
            nowEpochSeconds: { TestTlsSupport.nowEpochSeconds })
        let log = Log()
        await sut.setOnEvent { log.add($0) }
        return Rig(sut: sut, log: log, sutPeer: sutPeer, peer: peer, successor: successor)
    }

    /// `peer` dials the SUT, which (as the acceptor) shows six digits for it; returns once `.pairingRequired` has
    /// been logged, so a later mark never sees it.
    private func pairingConnection(_ rig: Rig, _ peer: TestPeer, port: UInt16) async throws -> PeerSide {
        let mark = rig.log.count
        let (socket, outcome) = try await HostileHosts.helloAs(peer, port: port, host: HostileHosts.peerHost)
        guard case .success(_, _, let sessionId, _, _, _) = outcome else {
            XCTFail("the peer's HELLO must succeed, got \(outcome)")
            throw ControlTransportError.notReady
        }
        let shown = await HostileHosts.eventually {
            let prompt = await rig.sut.pairingPrompt
            return prompt != nil && rig.log.names(since: mark).contains("pairingRequired")
        }
        XCTAssertTrue(shown, "the SUT never offered the six digits")
        return PeerSide(socket: socket, sessionId: sessionId, peer: peer)
    }

    private func endSession(_ sut: ControlSessionManager) async {
        _ = sut.retireAuthority()
        await sut.beginShutdown()
        let finished = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await sut.shutdown() }
        XCTAssertTrue(finished, "shutdown() did not return within \(Self.shutdownBoundMs)ms")
    }

    private func settle() async { try? await Task.sleep(nanoseconds: Self.settleNs) }

    func testAStaleConfirmedCompletionPersistsItsPinAndNeverTouchesTheSuccessorsPairing() async throws {
        let rig = try await rig()
        let park = Park(.pairingResultWritten)
        await rig.sut.setLifecycleProbe(nil, suspension: park.suspension)

        // Lifetime 1: both users confirm; the pin is written and the completion is parked behind its write.
        let first = try await pairingConnection(rig, rig.peer, port: try await rig.sut.startListening(local: rig.sutPeer.local))
        try await first.confirm()
        let sut = rig.sut
        let decision = Task { await sut.confirmPairing(accepted: true) }
        let reached = await HostileHosts.eventually { park.hasReached }
        XCTAssertTrue(reached, "the local decision never reached its PAIR_RESULT write")
        XCTAssertNotNil(rig.sutPeer.trustedPeers.byPeerId(rig.peer.peerId), "both confirmed: the pin is written")

        // End Session, completely; then lifetime 2 pairs another phone — pairing mode open, since B is now trusted.
        await endSession(rig.sut)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let opened = await rig.sut.openPairingMode()
        XCTAssertTrue(opened, "the successor's own pairing mode")
        let second = try await pairingConnection(rig, rig.successor, port: port)
        let promptBefore = await rig.sut.pairingPrompt
        let mark = rig.log.count

        park.release()
        await decision.value
        await settle()

        XCTAssertNotNil(rig.sutPeer.trustedPeers.byPeerId(rig.peer.peerId), "the mutually confirmed pin persists")
        XCTAssertEqual(rig.log.names(since: mark), [], "a retired lifetime's completion announces nothing")
        XCTAssertNil(rig.sut.liveAuthenticatedGeneration(), "the successor's unconfirmed pairing must not be authenticated")
        XCTAssertNil(rig.sutPeer.trustedPeers.byPeerId(rig.successor.peerId), "C's user has not confirmed anything")
        let promptAfter = await rig.sut.pairingPrompt
        // Never printed: the prompt carries six digits.
        XCTAssertTrue(promptAfter != nil && promptAfter == promptBefore, "the successor's prompt is untouched")
        let modeOpen = await rig.sut.pairingModeOpen
        XCTAssertTrue(modeOpen, "the successor's pairing mode is untouched")

        // The successor's own pairing still completes, on its own exchange and activation.
        try await second.confirm()
        await rig.sut.confirmPairing(accepted: true)
        let connected = await HostileHosts.eventually { rig.log.names(since: mark).contains("connected") }
        XCTAssertTrue(connected)
        await settle()
        XCTAssertEqual(rig.sut.liveAuthenticatedGeneration(), 1, "authenticated once, by the successor's own pairing")
        XCTAssertEqual(rig.log.names(since: mark), ["pairingSucceeded", "connected"])
        XCTAssertNotNil(rig.sutPeer.trustedPeers.byPeerId(rig.successor.peerId), "both users confirmed C")
        let modeAfter = await rig.sut.pairingModeOpen
        XCTAssertFalse(modeAfter, "the successor's own success spends its pairing mode")
        await endSession(rig.sut)
        first.socket.close()
        second.socket.close()
    }

    func testAConfirmedCompletionThatLosesTheRaceWithEndSessionPersistsItsPinAndAnnouncesNothing() async throws {
        let rig = try await rig()
        let park = Park(.pairingResultWritten)
        await rig.sut.setLifecycleProbe(nil, suspension: park.suspension)

        let first = try await pairingConnection(rig, rig.peer, port: try await rig.sut.startListening(local: rig.sutPeer.local))
        try await first.confirm()
        let sut = rig.sut
        let decision = Task { await sut.confirmPairing(accepted: true) }
        let reached = await HostileHosts.eventually { park.hasReached }
        XCTAssertTrue(reached, "the local decision never reached its PAIR_RESULT write")

        let mark = rig.log.count
        _ = rig.sut.retireAuthority()
        await rig.sut.beginShutdown()
        park.release()
        await decision.value
        await settle()

        XCTAssertNotNil(rig.sutPeer.trustedPeers.byPeerId(rig.peer.peerId), "the mutually confirmed pin persists")
        XCTAssertEqual(
            rig.log.names(since: mark).filter { $0 != "linkLost" }, [],
            "no pairingSucceeded or connected after End Session")
        XCTAssertNil(rig.sut.liveAuthenticatedGeneration(), "a retired session never becomes active")
        let prompt = await rig.sut.pairingPrompt
        XCTAssertTrue(prompt == nil, "no six digits after End Session") // never printed
        let finished = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await sut.shutdown() }
        XCTAssertTrue(finished)
        let keepalives = await rig.sut.liveKeepaliveLoops
        XCTAssertEqual(keepalives, 0)
        first.socket.close()
    }
}
