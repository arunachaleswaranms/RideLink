import Network
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// SEC-003 (ADR-015 Amendment A3) at the arbiter itself: candidates are held and compared **per
/// remote identity**, and every candidate that enters `register` leaves by exactly one route that
/// closes or promotes it. The session-level proofs over real TLS are in `ConnectionArbitrationTests`;
/// this pins the table those rest on, including the tie branch a live test cannot reach. Mirrors
/// Android's `DuplicateConnectionArbiterTest`.
final class DuplicateConnectionArbiterTests: XCTestCase {
    private let local = PeerId("9999999999999999")

    private func candidate(_ peer: String, spki: String? = nil, isInitiator: Bool, remoteTiebreak: String = String(repeating: "0", count: 32)) -> DuplicateConnectionArbiter.Candidate {
        DuplicateConnectionArbiter.Candidate(
            socket: ControlConnection.unstartedForTesting(isInitiator: isInitiator),
            outcome: .success(
                remotePeerId: PeerId(peer),
                remoteConnTiebreak: ConnTiebreak(remoteTiebreak),
                sessionId: SessionId("s"),
                leaderPeerId: PeerId(peer),
                peerIdentitySpkiSha256: SpkiHash.parse("sha256:" + String(repeating: spki ?? peer, count: 4))!,
                pinDecision: .trusted))
    }

    func testConnectionsFromTwoDifferentPeersAreNeverResolvedAgainstEachOther() async {
        let arbiter = DuplicateConnectionArbiter(localPeerId: local, initialConnTiebreak: ConnTiebreak(String(repeating: "f", count: 32)))
        let toC = candidate("cccccccccccccccc", isInitiator: true)
        let fromB = candidate("bbbbbbbbbbbbbbbb", isInitiator: false)
        guard case .awaitingRival = await arbiter.register(toC) else { return XCTFail() }
        guard case .awaitingRival = await arbiter.register(fromB) else {
            return XCTFail("an inbound connection from B was resolved against an outbound one to C")
        }
        let loneC = await arbiter.finalizeIfStillLone(toC)
        let loneB = await arbiter.finalizeIfStillLone(fromB)
        XCTAssertTrue(loneC?.socket === toC.socket)
        XCTAssertTrue(loneB?.socket === fromB.socket)
    }

    func testTheSamePeerIdWithADifferentCertificateIsADifferentIdentity() async {
        let arbiter = DuplicateConnectionArbiter(localPeerId: local, initialConnTiebreak: ConnTiebreak(String(repeating: "f", count: 32)))
        guard case .awaitingRival = await arbiter.register(candidate("bbbbbbbbbbbbbbbb", spki: "1111111111111111", isInitiator: true)) else { return XCTFail() }
        guard case .awaitingRival = await arbiter.register(candidate("bbbbbbbbbbbbbbbb", spki: "2222222222222222", isInitiator: false)) else { return XCTFail() }
    }

    func testANewerCandidateInTheSameDirectionDisplacesTheOlderWhichIsHandedBackToClose() async {
        let arbiter = DuplicateConnectionArbiter(localPeerId: local, initialConnTiebreak: ConnTiebreak(String(repeating: "f", count: 32)))
        let first = candidate("bbbbbbbbbbbbbbbb", isInitiator: false)
        let second = candidate("bbbbbbbbbbbbbbbb", isInitiator: false)
        _ = await arbiter.register(first)
        guard case .awaitingRival(_, let displaced) = await arbiter.register(second) else { return XCTFail() }
        XCTAssertTrue(displaced?.socket === first.socket, "the first candidate was overwritten without being handed back")
        let firstLone = await arbiter.finalizeIfStillLone(first)
        XCTAssertNil(firstLone, "a displaced candidate must not also be promoted")
        let secondLone = await arbiter.finalizeIfStillLone(second)
        XCTAssertTrue(secondLone?.socket === second.socket)
    }

    func testATieClosesBothSocketsNotOnlyTheCallers() async {
        let tiebreak = String(repeating: "a", count: 32)
        let arbiter = DuplicateConnectionArbiter(localPeerId: local, initialConnTiebreak: ConnTiebreak(tiebreak))
        let outbound = candidate("bbbbbbbbbbbbbbbb", isInitiator: true, remoteTiebreak: tiebreak)
        let inbound = candidate("bbbbbbbbbbbbbbbb", isInitiator: false, remoteTiebreak: tiebreak)
        _ = await arbiter.register(outbound)
        guard case .tieRetry(let fresh, let toClose) = await arbiter.register(inbound) else { return XCTFail() }
        XCTAssertEqual(toClose.count, 2, "the rival's socket was left open")
        XCTAssertTrue(toClose.contains { $0.socket === outbound.socket } && toClose.contains { $0.socket === inbound.socket })
        XCTAssertNotEqual(fresh.value, tiebreak)
        let held = await arbiter.heldCount
        XCTAssertEqual(held, 0)
    }

    func testAtMostTheBoundedNumberOfIdentitiesIsHeld() async {
        let arbiter = DuplicateConnectionArbiter(
            localPeerId: local, initialConnTiebreak: ConnTiebreak(String(repeating: "f", count: 32)), maxHeldPeers: 2)
        _ = await arbiter.register(candidate("1111111111111111", isInitiator: false))
        _ = await arbiter.register(candidate("2222222222222222", isInitiator: false))
        guard case .refused = await arbiter.register(candidate("3333333333333333", isInitiator: false)) else { return XCTFail() }
        let drained = await arbiter.drainAll()
        XCTAssertEqual(drained.count, 2)
        let held = await arbiter.heldCount
        XCTAssertEqual(held, 0)
    }
}
