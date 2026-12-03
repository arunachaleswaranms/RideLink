import Darwin
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// SEC-004 (ADR-030 §1): the control listener completed each accepted connection's TLS handshake
/// **inside `accept()`, one at a time**, and kept every connection that had not been accepted yet in
/// an unbounded array that `close()` never cancelled. One host on the Wi-Fi that opened a socket
/// and said nothing held the listener for the whole 5 s handshake timeout per connection, and the
/// real peer behind it waited. Real TLS 1.3 with real identities. Mirrors Android's
/// `HandshakeAvailabilityTest`.
final class HandshakeAvailabilityTests: XCTestCase {
    private static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }
    private static let promptMs = 1_500
    private static let boundMs = 8_000

    private func connectedWithin(_ sut: ControlSessionManager) async -> Bool {
        await HostileHosts.eventually(boundMs: Self.boundMs) { await sut.diagnostics.controlState == .connected }
    }

    private func realPeerConnects(_ peer: TestPeer, port: UInt16) async throws -> ControlConnection {
        let socket = try await peer.channel().connect(host: HostileHosts.peerHost, port: port)
        let outcome = try await ControlHandshake.performAsInitiator(
            socket: socket, localPeerId: peer.peerId, seqCounter: SeqCounter(), monotonicNowUs: Self.monotonic,
            local: peer.local, trustedPeers: peer.trustedPeers)
        guard case .success = outcome else { throw ControlTransportError.notReady }
        return socket
    }

    func testStalledHandshakesDoNotStopTheListenerServingTheRealPeer() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)
        let stalled = try (0 ..< 2).map { _ in try HostileHosts.silentTcp(port: port) }
        defer { stalled.forEach { close($0) } }
        try await Task.sleep(nanoseconds: 300_000_000)

        let started = DispatchTime.now().uptimeNanoseconds
        let real = try await realPeerConnects(peer, port: port)
        let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds - started) / 1_000_000)
        let connected = await connectedWithin(sut)
        XCTAssertTrue(connected)
        XCTAssertLessThan(elapsedMs, 3_000, "the real peer waited behind stalled handshakes (\(elapsedMs) ms)")
        real.close()
        await sut.shutdown()
    }

    func testTheWholeHandshakeHasADeadline() async throws {
        let sutPeer = try TestSessions.unpairedPeer("9999999999999999")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic, channelOverride: sutPeer.channel(handshakeDeadlineMs: 1_000))
        let port = try await sut.startListening(local: sutPeer.local)
        let loris = try HostileHosts.Dribbler(port: port, intervalMs: 200)
        defer { loris.stop() }
        XCTAssertTrue(
            HostileHosts.closedByPeerWithin(loris.fd, boundMs: 1_000 + Self.boundMs),
            "a handshake that keeps sending one byte at a time was never ended")
        await sut.shutdown()
    }

    func testOneAddressMayHoldTwoPendingHandshakesAndTheRealPeerIsStillServed() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic, channelOverride: sutPeer.channel(handshakeDeadlineMs: 30_000))
        let port = try await sut.startListening(local: sutPeer.local)

        let held = try (0 ..< 2).map { _ in try HostileHosts.silentTcp(port: port) }
        try await Task.sleep(nanoseconds: 300_000_000)
        let third = try HostileHosts.silentTcp(port: port)
        defer { (held + [third]).forEach { close($0) } }
        XCTAssertTrue(
            HostileHosts.closedByPeerWithin(third, boundMs: Self.promptMs),
            "a third pending handshake from one address was held instead of refused")
        for fd in held { XCTAssertFalse(HostileHosts.closedByPeerWithin(fd, boundMs: 50), "an admitted handshake was closed early") }

        let real = try await realPeerConnects(peer, port: port)
        let connected = await connectedWithin(sut)
        XCTAssertTrue(connected)
        real.close()
        await sut.shutdown()
    }

    func testShutdownClosesConnectionsStillInTheirHandshake() async throws {
        let sutPeer = try TestSessions.unpairedPeer("9999999999999999")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic, channelOverride: sutPeer.channel(handshakeDeadlineMs: 30_000))
        let port = try await sut.startListening(local: sutPeer.local)
        let stalled = try HostileHosts.silentTcp(port: port)
        defer { close(stalled) }
        try await Task.sleep(nanoseconds: 300_000_000)

        await sut.shutdown()
        XCTAssertTrue(HostileHosts.closedByPeerWithin(stalled, boundMs: Self.promptMs), "shutdown left a mid-handshake socket open")
    }
}
