import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// SEC-007 — revoking a trusted phone (ADR-012 Amendment A4). Real TLS 1.3 between real identities; the
/// SUT is the phone whose user taps Forget. Mirrors Android's `PeerRevocationTest` case for case.
///
/// Production's forget is two steps (`SessionCoordinator.forgetPeer`): the store forgets the pin, then
/// `ControlSessionManager.revokePeer` ends whatever that phone still holds. Each test performs both, in
/// that order.
final class PeerRevocationTests: XCTestCase {
    private static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }
    private static let settleNs: UInt64 = 1_500_000_000

    final class EventLog: @unchecked Sendable {
        private let lock = NSLock()
        private var recorded: [ControlEvent] = []
        func add(_ event: ControlEvent) { lock.lock(); recorded.append(event); lock.unlock() }
        var events: [ControlEvent] { lock.lock(); defer { lock.unlock() }; return recorded }
        func count(_ predicate: (ControlEvent) -> Bool) -> Int { events.filter(predicate).count }
        var linkLosses: [(RideLinkPlatform.LinkLossReason, Int64?)] {
            events.compactMap { if case .linkLost(let reason, let generation) = $0 { return (reason, generation) } else { return nil } }
        }
    }

    private static func isTrustedOrConnected(_ event: ControlEvent) -> Bool {
        switch event {
        case .peerTrusted, .connected: return true
        default: return false
        }
    }

    private static func isConnected(_ event: ControlEvent) -> Bool {
        if case .connected = event { return true }
        return false
    }

    private static func isPairingRequired(_ event: ControlEvent) -> Bool {
        if case .pairingRequired = event { return true }
        return false
    }

    private func recorded(_ sut: ControlSessionManager) async -> EventLog {
        let log = EventLog()
        await sut.setOnEvent { log.add($0) }
        return log
    }

    private func state(_ sut: ControlSessionManager, is wanted: ControlState) async -> Bool {
        await HostileHosts.eventually { await sut.diagnostics.controlState == wanted }
    }

    private func forget(
        _ sut: ControlSessionManager, _ store: any TrustedPeerStore, _ peerId: PeerId
    ) async -> ControlSessionManager.RevocationOutcome {
        XCTAssertEqual(store.forget(peerId), .forgotten)
        return await sut.revokePeer(peerId)
    }

    func testForgettingTheConnectedPhoneEndsItsSessionOnBothPhonesAndItCannotReconnect() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        try sutPeer.trust(TestSessions.unpairedPeer("3333333333333333")) // another phone stays paired
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let other = peer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let peerLog = await recorded(other)
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)
        let generation = try XCTUnwrap(sut.liveAuthenticatedGeneration())

        let ended = await forget(sut, sutPeer.trustedPeers, peer.peerId)
        XCTAssertEqual(ended, .endedConnection, "a connected forgotten phone must be ended")

        let lost = await HostileHosts.eventually { !log.linkLosses.isEmpty }
        XCTAssertTrue(lost)
        XCTAssertEqual(log.linkLosses.first?.0, .bye, "a revocation is a deliberate end, never a link blip to reconnect")
        XCTAssertEqual(log.linkLosses.first?.1, generation, "the boundary names the session it retired")
        XCTAssertNil(sut.liveAuthenticatedGeneration(), "no authenticated generation survives — bulk tokens die with it")
        let peerSawBye = await HostileHosts.eventually { peerLog.linkLosses.contains { $0.0 == .bye } }
        XCTAssertTrue(peerSawBye)

        // The forgotten phone dials again in this lifetime, and in a fresh one: never a silent connect.
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)
        try await Task.sleep(nanoseconds: Self.settleNs)
        await sut.shutdown()
        let freshPort = try await sut.startListening(local: sutPeer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: freshPort, local: peer.local)
        try await Task.sleep(nanoseconds: Self.settleNs)
        XCTAssertEqual(log.count(Self.isConnected), 1, "the forgotten phone authenticated again")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0, "another phone is paired: no prompt by default")
        XCTAssertNotNil(sutPeer.trustedPeers.byPeerId(PeerId("3333333333333333")), "the other paired phone was untouched")
        await other.shutdown()
        await sut.shutdown()
    }

    func testForgettingTheLastPhoneRestoresFirstMeetingAndRePairingNeedsTheSixDigits() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let other = peer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)
        let oldPin = sutPeer.trustedPeers.byPeerId(peer.peerId)?.identitySpkiSha256

        let ended = await forget(sut, sutPeer.trustedPeers, peer.peerId)
        XCTAssertEqual(ended, .endedConnection)
        let lost = await HostileHosts.eventually { !log.linkLosses.isEmpty }
        XCTAssertTrue(lost)
        XCTAssertTrue(sutPeer.trustedPeers.all().isEmpty)

        // Both users forget, as the UI tells them to, and pair again from a fresh discovery session.
        peer.trustedPeers.forget(sutPeer.peerId)
        await sut.shutdown()
        await other.shutdown()
        let freshPort = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: freshPort, local: peer.local)
        let bothPrompted = await HostileHosts.eventually {
            let mine = await sut.pairingPrompt
            let theirs = await other.pairingPrompt
            return mine != nil && theirs != nil
        }
        XCTAssertTrue(bothPrompted)
        XCTAssertTrue(sutPeer.trustedPeers.all().isEmpty, "nothing is trusted before both users confirm")
        XCTAssertEqual(log.count(Self.isConnected), 1, "no silent reconnect")
        await sut.confirmPairing(accepted: true)
        await other.confirmPairing(accepted: true)
        let reconnected = await HostileHosts.eventually { log.count(Self.isConnected) >= 2 }
        XCTAssertTrue(reconnected)
        XCTAssertEqual(sutPeer.trustedPeers.byPeerId(peer.peerId)?.identitySpkiSha256, oldPin, "a fresh pin for the same key")
        await other.shutdown()
        await sut.shutdown()
    }

    func testAForgottenPhoneThatStillTrustsThisOneIsOfferedSixDigitsNeverASilentConnect() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        sutPeer.trustedPeers.forget(peer.peerId) // forgotten here only; the other phone still trusts us
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let other = peer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)

        let prompted = await HostileHosts.eventually { await sut.pairingPrompt != nil }
        XCTAssertTrue(prompted)
        try await Task.sleep(nanoseconds: Self.settleNs)
        XCTAssertEqual(log.count(Self.isTrustedOrConnected), 0)
        XCTAssertTrue(sutPeer.trustedPeers.all().isEmpty, "nothing was written without the six digits")
        await other.shutdown()
        await sut.shutdown()
    }

    /// The pin is decided in `HELLO`; promotion follows a 300 ms grace period. A forget inside that
    /// window must win. The store answers the handshake's lookup with the pin and every later lookup
    /// without it — exactly what a forget between the two does.
    func testAPinForgottenBetweenTheHandshakeAndPromotionCannotTakeTheSlot() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let store = ForgottenAfterFirstLookup(sutPeer.trustedPeers)
        let sut = ControlSessionManager(
            localPeerId: sutPeer.peerId, channel: sutPeer.channel(), trustedPeers: store,
            monotonicNowUs: Self.monotonic, nowEpochSeconds: { TestTlsSupport.nowEpochSeconds }
        )
        let other = peer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)

        let looked = await HostileHosts.eventually { store.lookups >= 2 }
        XCTAssertTrue(looked)
        try await Task.sleep(nanoseconds: Self.settleNs)
        XCTAssertEqual(log.count(Self.isTrustedOrConnected), 0, "a stale pin decision took the slot")
        XCTAssertNil(sut.liveAuthenticatedGeneration())
        let refused = await sut.refusedCandidates
        XCTAssertGreaterThanOrEqual(refused, 1, "the refusal was not counted")
        await other.shutdown()
        await sut.shutdown()
    }

    func testForgettingThePhoneThatOwnsAReconnectingSessionReportsItAndRefusesItsReconnect() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        let socket = try await peer.channel().connect(host: HostileHosts.peerHost, port: port)
        let outcome = try await ControlHandshake.performAsInitiator(
            socket: socket, localPeerId: peer.peerId, seqCounter: SeqCounter(), monotonicNowUs: Self.monotonic,
            local: peer.local, trustedPeers: peer.trustedPeers)
        guard case .success = outcome else { return XCTFail("handshake: \(outcome)") }
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)
        socket.close() // the link drops without a BYE
        let reconnecting = await state(sut, is: .reconnecting)
        XCTAssertTrue(reconnecting)

        let ended = await forget(sut, sutPeer.trustedPeers, peer.peerId)
        XCTAssertEqual(ended, .ownsLifetime, "reported, so the coordinator ends the session as a user's End does")

        // The forgotten phone comes back on its own reconnect: refused, never authenticated again.
        let retry = try await peer.channel().connect(host: HostileHosts.peerHost, port: port)
        _ = try? await ControlHandshake.performAsInitiator(
            socket: retry, localPeerId: peer.peerId, seqCounter: SeqCounter(), monotonicNowUs: Self.monotonic,
            local: peer.local, trustedPeers: peer.trustedPeers)
        try await Task.sleep(nanoseconds: Self.settleNs)
        XCTAssertEqual(log.count(Self.isConnected), 1, "the forgotten owner re-authenticated")
        XCTAssertNil(sut.liveAuthenticatedGeneration())
        retry.close()
        await sut.shutdown()
    }

    func testForgettingAPhoneThatOwnsNothingHereLeavesTheSessionAlone() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let absent = PeerId("4444444444444444")
        try sutPeer.trustedPeers.remember(TrustedPeer(
            peerId: absent, identitySpkiSha256: SpkiHash("sha256:" + String(repeating: "44", count: 32)),
            displayName: "old", pairedAtEpochSeconds: 1, lastSeenAtEpochSeconds: 1))
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let other = peer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)

        let ended = await forget(sut, sutPeer.trustedPeers, absent)
        XCTAssertEqual(ended, .nothing, "nothing of that phone's is here to end")
        try await Task.sleep(nanoseconds: Self.settleNs)
        XCTAssertTrue(log.linkLosses.isEmpty)
        XCTAssertNotNil(sut.liveAuthenticatedGeneration(), "the connected phone's session is untouched")
        XCTAssertNotNil(sutPeer.trustedPeers.byPeerId(peer.peerId))
        await other.shutdown()
        await sut.shutdown()
    }

    /// A forget landing between the handshake's pin lookup and promotion's.
    private final class ForgottenAfterFirstLookup: TrustedPeerStore, @unchecked Sendable {
        private let inner: InMemoryTrustedPeerStore
        private let lock = NSLock()
        private var count = 0
        init(_ inner: InMemoryTrustedPeerStore) { self.inner = inner }
        var lookups: Int { lock.lock(); defer { lock.unlock() }; return count }

        func byPeerId(_ peerId: PeerId) -> TrustedPeer? {
            lock.lock()
            count += 1
            let first = count == 1
            lock.unlock()
            return first ? inner.byPeerId(peerId) : nil
        }

        func bySpki(_ identitySpkiSha256: SpkiHash) -> TrustedPeer? { inner.bySpki(identitySpkiSha256) }
        func all() -> [TrustedPeer] { inner.all() }
        func remember(_ peer: TrustedPeer) throws { try inner.remember(peer) }
        func touch(_ peerId: PeerId, identitySpkiSha256: SpkiHash, lastSeenAtEpochSeconds: Int64) -> Bool {
            inner.touch(peerId, identitySpkiSha256: identitySpkiSha256, lastSeenAtEpochSeconds: lastSeenAtEpochSeconds)
        }
        func forget(_ peerId: PeerId) -> ForgetOutcome { inner.forget(peerId) }
    }
}
