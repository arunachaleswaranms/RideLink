import Darwin
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// SEC-003 (ADR-030 §4, ADR-015 Amendment A3): the duplicate-connection arbiter held **one**
/// inbound and **one** outbound candidate for the whole listener, not per peer — so connections
/// from different hosts were resolved against each other as "duplicates", and a second inbound
/// candidate silently overwrote the first, whose socket was then neither promoted nor closed.
/// Sockets still in their `HELLO` exchange were invisible to shutdown. Real TLS 1.3 throughout.
/// Mirrors Android's `ConnectionArbitrationTest`.
final class ConnectionArbitrationTests: XCTestCase {
    private static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }

    private static func hello(_ peer: TestPeer, port: UInt16, host: String = HostileHosts.peerHost) async throws -> ControlConnection {
        let socket = try await peer.channel().connect(host: host, port: port)
        let outcome = try await ControlHandshake.performAsInitiator(
            socket: socket, localPeerId: peer.peerId, seqCounter: SeqCounter(), monotonicNowUs: Self.monotonic,
            local: peer.local, trustedPeers: peer.trustedPeers)
        guard case .success = outcome else { throw ControlTransportError.connectFailed("\(outcome)") }
        return socket
    }

    func testTwoInboundConnectionsFromTheSamePeerInsideTheGracePeriodOneSurvivesAndTheOtherIsClosed() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)

        async let first = Self.hello(peer, port: port)
        async let second = Self.hello(peer, port: port)
        let sockets = try await [first, second]
        let logs = sockets.map { HostileHosts.Recorder($0, as: peer) }

        let connected = await HostileHosts.eventually { await sut.diagnostics.controlState == .connected }
        XCTAssertTrue(connected)
        async let closedA = logs[0].await({ $0 == HostileHosts.closed || $0 == "BYE" }, boundMs: 3_000)
        async let closedB = logs[1].await({ $0 == HostileHosts.closed || $0 == "BYE" }, boundMs: 3_000)
        let closed = await [closedA, closedB]
        XCTAssertEqual(closed.filter { $0 }.count, 1, "exactly one of the two must be closed: \(logs.map(\.seen))")
        let survivorPinged = zip(logs, closed).contains { log, wasClosed in !wasClosed && log.seen.contains("PING") }
        XCTAssertTrue(survivorPinged, "the other must be the live session: \(logs.map(\.seen))")
        sockets.forEach { $0.close() }
        await sut.shutdown()
    }

    func testAStrangerArrivingInsideTheTrustedPeersGracePeriodIsNeverResolvedAgainstIt() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)

        async let trusted = Self.hello(peer, port: port)
        async let squatter = Self.hello(stranger, port: port, host: HostileHosts.attackerHost)
        let both = try await [trusted, squatter]
        let trustedLog = HostileHosts.Recorder(both[0], as: peer)
        let squatterLog = HostileHosts.Recorder(both[1], as: stranger)

        let connected = await HostileHosts.eventually { await sut.diagnostics.controlState == .connected }
        XCTAssertTrue(connected)
        let remote = await sut.diagnostics.remotePeerId
        XCTAssertEqual(remote, peer.peerId.description)
        let squatterClosed = await squatterLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(squatterClosed, "the stranger's connection was leaked: \(squatterLog.seen)")
        XCTAssertFalse(trustedLog.seen.contains("BYE") || trustedLog.seen.contains(HostileHosts.closed), "the trusted peer was closed as a duplicate")
        both.forEach { $0.close() }
        await sut.shutdown()
    }

    func testShutdownClosesACandidateStillInItsHelloExchange() async throws {
        let sutPeer = try TestSessions.unpairedPeer("9999999999999999")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)

        // TLS completes; HELLO never comes, so the SUT sits in its 6 s HELLO wait.
        let silent = try await stranger.channel().connect(host: HostileHosts.attackerHost, port: port)
        try await Task.sleep(nanoseconds: 300_000_000)
        let started = DispatchTime.now().uptimeNanoseconds
        await sut.shutdown()
        let read = await silent.readFrame()
        let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds - started) / 1_000_000)
        guard case .connectionClosed = read else { return XCTFail("\(read)") }
        XCTAssertLessThan(elapsedMs, 1_500, "shutdown left a HELLO-stage socket open until its own deadline (\(elapsedMs) ms)")
        silent.close()
    }
}
