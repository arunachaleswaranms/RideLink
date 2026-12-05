import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// STATUS §4 problem 158 (a), ADR-031 §3: **liveness is earned by answering this side's `PING`s, once each.**
/// Mirrors Android's `KeepaliveLivenessTest`.
///
/// A trusted phone over real TLS 1.3 with a real monotonic clock. iOS's keepalive sends a `PING` every 2 s
/// and waits up to 3 s for it, so a session with no accepted answer is lost within about 11 s of its last
/// one; `lossBoundMs` adds room for a loaded runner. The unsolicited and replayed cases fail on the
/// unmodified sources (Phase 5A probe A1 traced this platform's identical rule); the never-answered,
/// matched and delayed-but-valid cases pass both before and after — the compatibility half of the change.
/// Written against APIs that existed before the fix.
final class KeepaliveLivenessTests: XCTestCase {
    private static let lossBoundMs = 15_000
    private static let aliveForMs = 12_000

    /// Reads every frame and reports each `PING`'s `t1`; answers nothing itself.
    private func reader(_ live: TerminationHarness.Live, onPing: @escaping @Sendable (Int64) -> Void = { _ in }) -> Task<Void, Never> {
        let socket = live.peerSocket
        return Task {
            while true {
                switch await socket.readFrame() {
                case .frame(let envelope, _):
                    if envelope.type == "PING", let t1 = envelope.payload["t1_mono_us"]?.int64Value { onPing(t1) }
                case .connectionClosed:
                    return
                default:
                    continue
                }
            }
        }
    }

    private static func pong(_ live: TerminationHarness.Live, seq: SeqCounter, t1: Int64) -> Envelope {
        ControlMessages.pong(
            localPeerId: live.peer.peerId, sessionId: live.sessionId, seq: seq.nextSeq(),
            sentAtMonoUs: TerminationHarness.monotonic(), t1MonoUs: t1, t2MonoUs: 1000, t3MonoUs: 1000)
    }

    private func lossWithin(_ live: TerminationHarness.Live, boundMs: Int) async -> UInt64? {
        let started = TerminationHarness.nowNs()
        let lost = await HostileHosts.eventually(boundMs: boundMs) { !live.log.linkLosses.isEmpty }
        return lost ? TerminationHarness.msSince(started) : nil
    }

    func testAPeerThatReadsButNeverAnswersPingLosesTheSession() async throws {
        let live = try await TerminationHarness.connect()
        let read = reader(live)
        let lostMs = await lossWithin(live, boundMs: Self.lossBoundMs)
        print("P158-IOS keepalive, never answered: linkLost after \(String(describing: lostMs))ms")
        XCTAssertNotNil(lostMs, "a peer that never answers PING must lose its session")
        XCTAssertEqual(live.log.linkLosses.first?.0, .network)
        live.peerSocket.close()
        read.cancel()
        await live.sut.shutdown()
    }

    func testUnsolicitedPongsDoNotKeepAPeerThatNeverAnswersAlive() async throws {
        let live = try await TerminationHarness.connect()
        let read = reader(live)
        let socket = live.peerSocket, peerId = live.peer.peerId, sessionId = live.sessionId
        let sent = TerminationHarness.Counter()
        let sender = Task {
            let seq = SeqCounter()
            while !Task.isCancelled {
                // Phase 5A probe A1's PONG: t1 = t2 = t3 = 0 answers nothing, and rtt = t4 > 0 is "plausible".
                try? await socket.writeFrame(ControlMessages.pong(
                    localPeerId: peerId, sessionId: sessionId, seq: seq.nextSeq(), sentAtMonoUs: 0,
                    t1MonoUs: 0, t2MonoUs: 0, t3MonoUs: 0))
                sent.increment()
                try? await Task.sleep(nanoseconds: 1_000_000_000)
            }
        }
        let lostMs = await lossWithin(live, boundMs: Self.lossBoundMs)
        print("P158-IOS keepalive, unsolicited PONGs (\(sent.value) sent): linkLost after \(String(describing: lostMs))ms")
        sender.cancel()
        XCTAssertNotNil(lostMs, "unsolicited PONGs kept a peer that never answers PING alive for \(Self.lossBoundMs) ms")
        live.peerSocket.close()
        read.cancel()
        await live.sut.shutdown()
    }

    func testAReplayedPongProvesLivenessOnceSoAPeerThatStopsAnsweringIsStillLost() async throws {
        let live = try await TerminationHarness.connect()
        let first = TerminationHarness.Stamp(0)
        let read = reader(live) { t1 in if first.get == 0 { first.set(UInt64(t1)) } }
        let seen = await HostileHosts.eventually { first.get != 0 }
        XCTAssertTrue(seen, "the SUT sent no PING")
        let t1 = Int64(first.get)
        let seq = SeqCounter()
        try await live.peerSocket.writeFrame(Self.pong(live, seq: seq, t1: t1)) // one genuine answer…
        // Plain values only: Swift 6.3's region-based isolation checker (CI's Xcode 26.6) rejects a `Task`
        // here that captures `live` and refers to `Self` (STATUS §4 problem 174). Same frame as `pong(_:seq:t1:)`.
        let socket = live.peerSocket, peerId = live.peer.peerId, sessionId = live.sessionId
        let replays = TerminationHarness.Counter()
        let replayer = Task {
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 500_000_000)
                try? await socket.writeFrame(ControlMessages.pong( // …then the same one, again and again
                    localPeerId: peerId, sessionId: sessionId, seq: seq.nextSeq(),
                    sentAtMonoUs: TerminationHarness.monotonic(), t1MonoUs: t1, t2MonoUs: 1000, t3MonoUs: 1000))
                replays.increment()
            }
        }
        let lostMs = await lossWithin(live, boundMs: Self.lossBoundMs + 2_000)
        print("P158-IOS keepalive, one answer then \(replays.value) replays: linkLost after \(String(describing: lostMs))ms")
        replayer.cancel()
        XCTAssertNotNil(lostMs, "replaying one valid PONG kept the session alive")
        live.peerSocket.close()
        read.cancel()
        await live.sut.shutdown()
    }

    func testMatchedPongsKeepTheSessionAlive() async throws {
        let live = try await TerminationHarness.connect()
        let recorder = HostileHosts.Recorder(live.peerSocket, as: live.peer)
        let lost = await HostileHosts.eventually(boundMs: Self.aliveForMs) { !live.log.linkLosses.isEmpty }
        XCTAssertFalse(lost, "a peer answering every PING lost its session")
        XCTAssertEqual(live.sut.liveAuthenticatedGeneration(), live.generation)
        _ = recorder
        live.peerSocket.close()
        await live.sut.shutdown()
    }

    func testAPongLaterThanTheKeepaliveWaitersTimeoutButInsideTheThresholdStillKeepsTheSessionAlive() async throws {
        let live = try await TerminationHarness.connect()
        let socket = live.peerSocket
        let seq = SeqCounter()
        let answered = TerminationHarness.Counter()
        // 4 s: past iOS's own 3 s waiter, so too late to be its sample — but inside PROTOCOL §1's 6 s, so
        // never too late to prove the peer is alive.
        let delayNs: UInt64 = 4_000_000_000
        let read = reader(live) { t1 in
            Task {
                try? await Task.sleep(nanoseconds: delayNs)
                try? await socket.writeFrame(Self.pong(live, seq: seq, t1: t1))
                answered.increment()
            }
        }
        let lost = await HostileHosts.eventually(boundMs: Self.aliveForMs + 4_000) { !live.log.linkLosses.isEmpty }
        print("P158-IOS keepalive, every PING answered after 4000ms (\(answered.value) answers): lost=\(lost)")
        XCTAssertFalse(lost, "a slow-but-live link (round trip 4 s < 6 s) lost its session")
        live.peerSocket.close()
        read.cancel()
        await live.sut.shutdown()
    }
}
