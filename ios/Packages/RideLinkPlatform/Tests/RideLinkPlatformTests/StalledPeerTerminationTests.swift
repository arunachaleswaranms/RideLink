import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// STATUS §4 problem 158 (b), ADR-031 §2: **ending a session never waits on the peer's reads.** Mirrors
/// Android's `StalledPeerTerminationTest`.
///
/// A trusted phone over real TLS 1.3 completes `HELLO` and then neither reads nor writes. A task sends
/// `VOICE_STATE` through the real voice relay until a send stops completing — `Network.framework` holds it
/// until the peer drains, which it never will. Before ADR-031 the only thing that could complete that send
/// was the connection close at the end of `shutdown()`'s 1 s courtesy `BYE`, and `SessionCoordinator`
/// awaited its session work **before** calling `shutdown()`. Now retiring the session's authority — the
/// first thing End Session does — abandons the send.
///
/// Written against APIs that existed before the fix, so it runs — and was run — against the unmodified
/// sources. The phone under test runs on a clock slowed tenfold so its keepalive cannot end the session
/// for its own reasons inside the measured window.
final class StalledPeerTerminationTests: XCTestCase {
    /// Well inside the 1 s `BYE` deadline: nothing local may wait for the close that deadline brings.
    private static let releaseBoundMs: UInt64 = 500
    /// The 1 s `BYE` deadline plus room for a loaded runner.
    private static let shutdownBoundMs: UInt64 = 5_000

    func testEndSessionReleasesATaskParkedInAStalledRelaySendBeforeTheByeDeadline() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        let writer = try await TerminationHarness.stallSendPath(live)
        XCTAssertTrue(live.log.linkLosses.isEmpty, "the scenario needs a live session")

        let started = TerminationHarness.nowNs()
        let sut = live.sut
        let shutdown = Task { await sut.shutdown() }
        let released = await TerminationHarness.finishes(withinMs: Self.releaseBoundMs) { await writer.value }
        let releasedMs = TerminationHarness.msSince(started)
        XCTAssertTrue(released, "a task parked in a relay send was still waiting \(Self.releaseBoundMs) ms after End Session")
        XCTAssertNil(sut.liveAuthenticatedGeneration(), "no authenticated generation survives End Session")

        let finished = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await shutdown.value }
        let totalMs = TerminationHarness.msSince(started)
        print("P158-IOS stalled relay send: released after \(releasedMs)ms, shutdown (BYE deadline + close) returned after \(totalMs)ms")
        XCTAssertTrue(finished, "shutdown did not return within \(Self.shutdownBoundMs) ms")
        let state = await sut.diagnostics.controlState
        XCTAssertEqual(state, .ended)
        live.peerSocket.close()
    }

    func testEndSessionAnnouncesTheBoundaryTransfersAndPlaybackRetireOnNamingTheGenerationItEnded() async throws {
        let live = try await TerminationHarness.connect(clock: TerminationHarness.slowMonotonic)
        let writer = try await TerminationHarness.stallSendPath(live)
        let started = TerminationHarness.nowNs()
        let sut = live.sut
        let shutdown = Task { await sut.shutdown() }
        let announced = await HostileHosts.eventually(boundMs: Int(Self.releaseBoundMs)) { !live.log.linkLosses.isEmpty }
        print("P158-IOS End Session boundary after \(TerminationHarness.msSince(started))ms")
        XCTAssertTrue(announced, "End Session announced no boundary for transfers and playback to retire on")
        XCTAssertEqual(live.log.linkLosses.first?.0, .userEnded, "a deliberate local end, never a blip to reconnect")
        XCTAssertEqual(live.log.linkLosses.first?.1, live.generation, "the boundary names the session it retired")
        _ = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await shutdown.value }
        writer.cancel()
        XCTAssertEqual(live.log.linkLosses.count, 1, "exactly one boundary for one ended session")
        live.peerSocket.close()
    }
}
