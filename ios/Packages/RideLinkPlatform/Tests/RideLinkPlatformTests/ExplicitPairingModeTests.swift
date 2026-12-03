import Darwin
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// Phase 3B security policy, Decisions 1 and 2 (ADR-030 Amendment A2, ADR-012 Amendment A3).
/// Mirrors Android's `ExplicitPairingModeTest` case for case.
///
/// **Decision 2 — explicit pairing mode.** Once a phone has a trusted peer, an unknown identity is
/// refused `untrusted_peer` unless the user has explicitly opened pairing mode, which admits one
/// pairing for at most two minutes and closes on success, failure, cancellation, expiry, any
/// authentication and every lifetime boundary. A first meeting with nothing stored is unchanged, a
/// trusted reconnect needs nothing, and pairing mode never replaces a stored pin.
///
/// **Decision 1 — unsolicited refusals.** A connection that reached this phone and was refused during
/// its handshake is reported as `.unsolicitedHandshakeRefused`, which `SessionGate` maps to no
/// transition in any status, so it cannot end a pairing this phone is dialling or a reconnect.
final class ExplicitPairingModeTests: XCTestCase {
    private static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }

    final class EventLog: @unchecked Sendable {
        private let lock = NSLock()
        private var recorded: [ControlEvent] = []
        func add(_ event: ControlEvent) { lock.lock(); recorded.append(event); lock.unlock() }
        var events: [ControlEvent] { lock.lock(); defer { lock.unlock() }; return recorded }
        func count(_ predicate: (ControlEvent) -> Bool) -> Int { events.filter(predicate).count }
    }

    private static func isPairingRequired(_ event: ControlEvent) -> Bool {
        if case .pairingRequired = event { return true }
        return false
    }

    private static func isPairingFailed(_ event: ControlEvent) -> Bool {
        if case .pairingFailed = event { return true }
        return false
    }

    private static func isRefusalEvent(_ event: ControlEvent) -> Bool {
        switch event {
        case .handshakeRefused, .unsolicitedHandshakeRefused: return true
        default: return false
        }
    }

    private static func unsolicitedCodes(_ events: [ControlEvent]) -> [String] {
        events.compactMap { if case .unsolicitedHandshakeRefused(let code) = $0 { return code } else { return nil } }
    }

    private func recorded(_ sut: ControlSessionManager) async -> EventLog {
        let log = EventLog()
        await sut.setOnEvent { log.add($0) }
        return log
    }

    private func connectTrustedPeer(_ peer: TestPeer, port: UInt16) async throws -> ControlConnection {
        let socket = try await peer.channel().connect(host: HostileHosts.peerHost, port: port)
        let outcome = try await ControlHandshake.performAsInitiator(
            socket: socket, localPeerId: peer.peerId, seqCounter: SeqCounter(), monotonicNowUs: Self.monotonic,
            local: peer.local, trustedPeers: peer.trustedPeers)
        guard case .success = outcome else {
            socket.close()
            throw ControlTransportError.connectFailed("the trusted peer's HELLO was refused: \(outcome)")
        }
        return socket
    }

    private func state(_ sut: ControlSessionManager, is wanted: ControlState) async -> Bool {
        await HostileHosts.eventually { await sut.diagnostics.controlState == wanted }
    }

    /// A stranger completes `HELLO`; returns what it saw until the SUT closed it.
    private func strangerKnocks(_ port: UInt16, as stranger: TestPeer? = nil) async throws -> [String] {
        let who = try stranger ?? HostileHosts.stranger()
        let (socket, outcome) = try await HostileHosts.helloAs(who, port: port)
        defer { socket.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        guard case .success = outcome else {
            XCTFail("the stranger's own side of HELLO should complete: \(outcome)")
            return []
        }
        let log = HostileHosts.Recorder(socket, as: who)
        let closed = await log.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(closed, "the stranger was kept: \(log.seen)")
        return log.seen
    }

    // MARK: - Decision 2: unknown peers while a trusted peer exists

    func testAnUnknownPhoneIsRefusedWhileATrustedPeerIsStoredAndTheTrustedPeerStillConnectsSilently() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)

        let seen = try await strangerKnocks(port)
        XCTAssertTrue(seen.contains("ERROR:untrusted_peer"), "the stranger was not told why: \(seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0, "a stranger was offered pairing by default")
        let prompt = await sut.pairingPrompt
        XCTAssertNil(prompt)
        XCTAssertEqual(log.count(Self.isRefusalEvent), 0, "an inbound admission refusal must stay silent (ADR-030 rule 30)")
        let refused = await sut.refusedCandidates
        XCTAssertGreaterThanOrEqual(refused, 1, "the refusal was not counted")

        // Silent trusted reconnect, with pairing mode never opened.
        try await connectTrustedPeer(peer, port: port).close()
        let reconnecting = await state(sut, is: .reconnecting)
        XCTAssertTrue(reconnecting)
        let real = try await connectTrustedPeer(peer, port: port)
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)
        let open = await sut.pairingModeOpen
        XCTAssertFalse(open, "a trusted reconnect opened pairing mode")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0)
        real.close()
        await sut.shutdown()
    }

    func testThisPhonesOwnDialToAnUnknownPhoneIsRefusedAsTheUsersOwnFailedAttempt() async throws {
        let (sutPeer, _) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let strangerManager = stranger.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        _ = try await sut.startListening(local: sutPeer.local)
        let strangerPort = try await strangerManager.startListening(local: stranger.local)

        await sut.connectTo(host: HostileHosts.peerHost, port: strangerPort, local: sutPeer.local)
        let refusedOwnDial = await HostileHosts.eventually {
            log.count { if case .handshakeRefused = $0 { return true } else { return false } } >= 1
        }
        XCTAssertTrue(refusedOwnDial)
        let codes = log.events.compactMap { if case .handshakeRefused(let code) = $0 { return code } else { return nil } }
        XCTAssertEqual(codes, [errorCodeUntrustedPeer])
        XCTAssertEqual(log.count(Self.isPairingRequired), 0)
        await strangerManager.shutdown()
        await sut.shutdown()
    }

    func testWithNothingStoredAFirstMeetingPairsExactlyAsBeforeWithNoPairingMode() async throws {
        let a = try TestSessions.unpairedPeer("5555555555555555", name: "A")
        let b = try TestSessions.unpairedPeer("6666666666666666", name: "B")
        let sut = a.manager(monotonicNowUs: Self.monotonic)
        let other = b.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: a.local)
        _ = try await other.startListening(local: b.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: b.local)
        let bothPrompted = await HostileHosts.eventually {
            let mine = await sut.pairingPrompt
            let theirs = await other.pairingPrompt
            return mine != nil && theirs != nil
        }
        XCTAssertTrue(bothPrompted)
        let open = await sut.pairingModeOpen
        XCTAssertFalse(open)
        await sut.confirmPairing(accepted: true)
        await other.confirmPairing(accepted: true)
        let sutConnected = await state(sut, is: .connected)
        let otherConnected = await state(other, is: .connected)
        XCTAssertTrue(sutConnected && otherConnected)
        XCTAssertEqual(a.trustedPeers.all().count, 1)
        await other.shutdown()
        await sut.shutdown()
    }

    // MARK: - Decision 2: activation, success, expiry, cancellation, restart

    func testPairingModeAdmitsOneNewPhoneClosesOnSuccessAndKeepsTheOldPin() async throws {
        let (sutPeer, oldPeer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let newPhone = try TestSessions.unpairedPeer("2222222222222222", name: "New")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let other = newPhone.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: newPhone.local)
        let oldPin = sutPeer.trustedPeers.byPeerId(oldPeer.peerId)

        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened, "pairing mode refused while discovering")
        let isOpen = await sut.pairingModeOpen
        XCTAssertTrue(isOpen)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: newPhone.local)
        let bothPrompted = await HostileHosts.eventually {
            let mine = await sut.pairingPrompt
            let theirs = await other.pairingPrompt
            return mine != nil && theirs != nil
        }
        XCTAssertTrue(bothPrompted)
        await sut.confirmPairing(accepted: true)
        await other.confirmPairing(accepted: true)
        let sutConnected = await state(sut, is: .connected)
        let otherConnected = await state(other, is: .connected)
        XCTAssertTrue(sutConnected && otherConnected)

        let stillOpen = await sut.pairingModeOpen
        XCTAssertFalse(stillOpen, "pairing mode outlived the pairing it admitted")
        XCTAssertEqual(sutPeer.trustedPeers.all().count, 2, "the new phone was added, not swapped in")
        XCTAssertEqual(sutPeer.trustedPeers.byPeerId(oldPeer.peerId), oldPin, "the existing trusted identity changed")
        await other.shutdown()
        await sut.shutdown()
    }

    func testPairingModeExpiresByItselfAfterWhichAnUnknownPhoneIsRefused() async throws {
        let (sutPeer, _) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic, pairingModeWindowMs: 400)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)

        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened)
        let expired = await HostileHosts.eventually { await !sut.pairingModeOpen }
        XCTAssertTrue(expired, "pairing mode did not expire")
        let seen = try await strangerKnocks(port)
        XCTAssertTrue(seen.contains("ERROR:untrusted_peer"), "an expired pairing mode still admitted: \(seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0)
        await sut.shutdown()
    }

    func testCancellingPairingModeClosesItAtOnce() async throws {
        let (sutPeer, _) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)

        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened)
        await sut.closePairingMode()
        let open = await sut.pairingModeOpen
        XCTAssertFalse(open)
        let seen = try await strangerKnocks(port)
        XCTAssertTrue(seen.contains("ERROR:untrusted_peer"), "a cancelled pairing mode still admitted: \(seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0)
        await sut.shutdown()
    }

    func testRestartingDiscoveryNeverLeavesPairingModeOpen() async throws {
        let (sutPeer, _) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        _ = try await sut.startListening(local: sutPeer.local)
        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened)

        await sut.shutdown()
        let afterShutdown = await sut.pairingModeOpen
        XCTAssertFalse(afterShutdown, "shutdown left pairing mode open")
        let port = try await sut.startListening(local: sutPeer.local)
        let afterRestart = await sut.pairingModeOpen
        XCTAssertFalse(afterRestart, "a new discovery session opened pairing mode by itself")
        let seen = try await strangerKnocks(port)
        XCTAssertTrue(seen.contains("ERROR:untrusted_peer"), "a restarted session admitted a stranger: \(seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0)
        await sut.shutdown()
    }

    func testPairingModeCannotBeOpenedOnceThisDiscoverySessionBelongsToAnAuthenticatedPeer() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let beforeListening = await sut.openPairingMode()
        XCTAssertFalse(beforeListening, "pairing mode opened with no listening lifetime")
        let port = try await sut.startListening(local: sutPeer.local)
        let real = try await connectTrustedPeer(peer, port: port)
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)
        let overAuthenticated = await sut.openPairingMode()
        XCTAssertFalse(overAuthenticated, "pairing mode opened over an authenticated lifetime (ADR-030 §2)")
        let open = await sut.pairingModeOpen
        XCTAssertFalse(open)
        real.close()
        await sut.shutdown()
    }

    // MARK: - Decision 2: failed and rejected pairing attempts

    func testARejectedPairingClosesPairingModeAndPersistsNothing() async throws {
        let (sutPeer, _) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened)

        let (squatter, _) = try await HostileHosts.helloAs(try HostileHosts.stranger(), port: port)
        let prompted = await HostileHosts.eventually { await sut.pairingPrompt != nil }
        XCTAssertTrue(prompted)
        await sut.confirmPairing(accepted: false) // "They differ"
        let cleared = await HostileHosts.eventually { await sut.pairingPrompt == nil }
        XCTAssertTrue(cleared)
        XCTAssertEqual(log.count(Self.isPairingFailed), 1)
        let open = await sut.pairingModeOpen
        XCTAssertFalse(open, "a rejected pairing left pairing mode open")
        XCTAssertEqual(sutPeer.trustedPeers.all().count, 1, "a rejected pairing persisted a pin")
        squatter.close()

        let seen = try await strangerKnocks(port, as: try HostileHosts.stranger("8888888888888888"))
        XCTAssertTrue(seen.contains("ERROR:untrusted_peer"), "a second stranger was admitted: \(seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 1)
        await sut.shutdown()
    }

    func testAStrangerWalkingAwayMidPairingSpendsThePairingModeItWasAdmittedUnder() async throws {
        let (sutPeer, _) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened)

        let (squatter, _) = try await HostileHosts.helloAs(try HostileHosts.stranger(), port: port)
        let prompted = await HostileHosts.eventually { await sut.pairingPrompt != nil }
        XCTAssertTrue(prompted)
        squatter.close()
        let cleared = await HostileHosts.eventually { await sut.pairingPrompt == nil }
        XCTAssertTrue(cleared)
        let closed = await HostileHosts.eventually { await !sut.pairingModeOpen }
        XCTAssertTrue(closed, "a pairing that ended on the link left pairing mode open")

        let seen = try await strangerKnocks(port)
        XCTAssertTrue(seen.contains("ERROR:untrusted_peer"), "the stranger re-offered a prompt: \(seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 1)
        await sut.shutdown()
    }

    func testPairingModeNeverReplacesAStoredPin() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        let pin = sutPeer.trustedPeers.byPeerId(peer.peerId)
        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened)

        // The trusted peer's own peer_id, a different key: a reinstall or an impersonation.
        let (socket, _) = try await HostileHosts.helloAs(try HostileHosts.stranger(peer.peerId.value), port: port)
        defer { socket.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        let impostorLog = HostileHosts.Recorder(socket, as: try HostileHosts.stranger(peer.peerId.value))
        let closed = await impostorLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(closed)
        let reported = await HostileHosts.eventually { !Self.unsolicitedCodes(log.events).isEmpty }
        XCTAssertTrue(reported)

        XCTAssertEqual(log.count(Self.isPairingRequired), 0, "pairing mode offered to re-pair a known peer_id")
        let prompt = await sut.pairingPrompt
        XCTAssertNil(prompt)
        XCTAssertEqual(sutPeer.trustedPeers.byPeerId(peer.peerId), pin, "the stored pin changed")
        XCTAssertEqual(Self.unsolicitedCodes(log.events), [errorCodePinMismatch], "the trusted-identity mismatch was not reported")
        let open = await sut.pairingModeOpen
        XCTAssertTrue(open, "a refused impostor spent the user's pairing mode")
        await sut.shutdown()
    }

    // MARK: - Decision 1: unsolicited refusals never change session state

    func testAnInboundRefusedHelloWhileThisPhonesOwnDialIsInFlightDoesNotEndPairing() async throws {
        let a = try TestSessions.unpairedPeer("5555555555555555", name: "A")
        let b = try TestSessions.unpairedPeer("6666666666666666", name: "B")
        let sessionA = FsmSession(peer: a, manager: a.manager(monotonicNowUs: Self.monotonic))
        let sessionB = FsmSession(peer: b, manager: b.manager(monotonicNowUs: Self.monotonic))
        await sessionA.attach()
        await sessionB.attach()
        let portA = try await sessionA.manager.startListening(local: a.local)
        _ = try await sessionB.manager.startListening(local: b.local)
        // A has selected a peer (its dial is "in flight"), so it is in PAIRING with nothing in the
        // slot — the window ADR-030 Amendment A1 left open.
        for session in [sessionA, sessionB] {
            session.apply(.startDiscovery)
            session.apply(.peerSelected)
        }

        let intruder = try await HostileHosts.stranger().channel().connect(host: HostileHosts.attackerHost, port: portA)
        try await intruder.writeRawBytes(HostileHosts.malformedFrame())
        let reported = await HostileHosts.eventually {
            sessionA.count { if case .unsolicitedHandshakeRefused = $0 { return true } else { return false } } >= 1
        }
        XCTAssertTrue(reported, "the inbound refusal was not reported")
        XCTAssertEqual(sessionA.status, .pairing, "a stranger moved the FSM: \(sessionA.visitedStatuses)")
        XCTAssertEqual(sessionA.count { if case .handshakeRefused = $0 { return true } else { return false } }, 0)
        intruder.close()

        // The real first meeting still completes.
        await sessionB.manager.connectTo(host: HostileHosts.peerHost, port: portA, local: b.local)
        _ = try await sessionA.awaitPairingPrompt()
        _ = try await sessionB.awaitPairingPrompt()
        await sessionA.manager.confirmPairing(accepted: true)
        await sessionB.manager.confirmPairing(accepted: true)
        try await sessionA.awaitStatus(.connected)
        try await sessionB.awaitStatus(.connected)
        await sessionA.manager.shutdown()
        await sessionB.manager.shutdown()
    }

    func testAnImpostorsPinMismatchDuringAReconnectLeavesReconnectingAloneAndIsStillReported() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let session = FsmSession(peer: sutPeer, manager: sutPeer.manager(monotonicNowUs: Self.monotonic))
        await session.attach()
        let port = try await session.manager.startListening(local: sutPeer.local)
        session.apply(.startDiscovery)
        session.apply(.peerSelected)
        try await connectTrustedPeer(peer, port: port).close()
        try await session.awaitStatus(.reconnecting)

        let impostor = try HostileHosts.stranger(peer.peerId.value)
        let (socket, _) = try await HostileHosts.helloAs(impostor, port: port)
        defer { socket.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        let impostorLog = HostileHosts.Recorder(socket, as: impostor)
        let closed = await impostorLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(closed)
        let reported = await HostileHosts.eventually { !Self.unsolicitedCodes(session.events).isEmpty }
        XCTAssertTrue(reported)
        XCTAssertEqual(Self.unsolicitedCodes(session.events), [errorCodePinMismatch], "the trusted-identity mismatch lost its code")
        XCTAssertEqual(session.status, .reconnecting, "an impostor moved a reconnect: \(session.visitedStatuses)")

        let real = try await connectTrustedPeer(peer, port: port)
        try await session.awaitStatus(.connected)
        XCTAssertNotNil(sutPeer.trustedPeers.byPeerId(peer.peerId))
        real.close()
        await session.manager.shutdown()
    }
}
