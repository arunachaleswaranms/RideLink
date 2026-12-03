import Darwin
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// SEC-002 (ADR-030 §2–§4): any host on the Wi-Fi that completed TLS and `HELLO` with an identity
/// the phone had never seen was promoted into the **one** session slot and offered the six digits.
/// Pairing had no deadline and the host could answer every `PING`, so it held that slot for as long
/// as it liked, and every connection from the real, trusted peer was refused `session_already_active`
/// behind it — mid-ride included. A reconnect that dialled such a host counted as a successful
/// reconnect, and nothing limited how often it could ask. Mirrors Android's `UnsolicitedPairingTest`.
final class UnsolicitedPairingTests: XCTestCase {
    private static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }

    final class EventLog: @unchecked Sendable {
        private let lock = NSLock()
        private var events: [ControlEvent] = []
        func add(_ event: ControlEvent) { lock.lock(); events.append(event); lock.unlock() }
        func count(_ predicate: (ControlEvent) -> Bool) -> Int {
            lock.lock(); defer { lock.unlock() }
            return events.filter(predicate).count
        }
    }

    private static func isPairingRequired(_ event: ControlEvent) -> Bool {
        if case .pairingRequired = event { return true }
        return false
    }

    private static func isPairingFailed(_ event: ControlEvent) -> Bool {
        if case .pairingFailed = event { return true }
        return false
    }

    private func recorded(_ sut: ControlSessionManager) async -> EventLog {
        let log = EventLog()
        await sut.setOnEvent { log.add($0) }
        return log
    }

    private func connectPeer(_ peer: TestPeer, port: UInt16) async throws -> ControlConnection {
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

    private func promptShown(_ sut: ControlSessionManager) async -> Bool {
        await HostileHosts.eventually { await sut.pairingPrompt != nil }
    }

    /// Re-based by the Phase 3B security policy (ADR-030 Amendment A2): with a trusted peer stored, a
    /// stranger reaches a pairing prompt only while the user has opened pairing mode — so that is the
    /// window in which ADR-030 §3's preemption still has to hold, and it is what this now proves.
    func testAStrangerHoldingAPairingPromptCannotLockTheTrustedPeerOut() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)
        let opened = await sut.openPairingMode()
        XCTAssertTrue(opened, "the user opens pairing mode to pair a new phone")

        let (squatter, outcome) = try await HostileHosts.helloAs(stranger, port: port)
        defer { squatter.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        guard case .success = outcome else { return XCTFail("\(outcome)") }
        let prompted = await promptShown(sut)
        XCTAssertTrue(prompted)
        let squatterLog = HostileHosts.Recorder(squatter, as: stranger)

        let real: ControlConnection
        do {
            real = try await connectPeer(peer, port: port)
        } catch {
            await sut.shutdown()
            return XCTFail("the trusted peer was refused while a stranger held a pairing prompt: \(error)")
        }
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected)
        let remote = await sut.diagnostics.remotePeerId
        XCTAssertEqual(remote, peer.peerId.description)
        let prompt = await sut.pairingPrompt
        XCTAssertNil(prompt, "the stranger's six digits stayed on screen")
        let squatterClosed = await squatterLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(squatterClosed, "the stranger's connection was left open: \(squatterLog.seen)")
        let stillOpen = await sut.pairingModeOpen
        XCTAssertFalse(stillOpen, "authenticating the trusted peer left pairing mode open")
        real.close()
        await sut.shutdown()
    }

    func testAStrangerCannotStartPairingWhileTheAuthenticatedPeerIsReconnecting() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)

        try await connectPeer(peer, port: port).close()
        let reconnecting = await state(sut, is: .reconnecting)
        XCTAssertTrue(reconnecting)

        let (squatter, _) = try await HostileHosts.helloAs(stranger, port: port)
        defer { squatter.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        let squatterLog = HostileHosts.Recorder(squatter, as: stranger)
        let closed = await squatterLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(closed, "the stranger was kept during a reconnect: \(squatterLog.seen)")
        XCTAssertTrue(squatterLog.seen.contains("ERROR:untrusted_peer"), "the stranger was not told why: \(squatterLog.seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0, "a stranger was offered pairing mid-ride")
        let prompt = await sut.pairingPrompt
        XCTAssertNil(prompt)

        let real = try await connectPeer(peer, port: port)
        let connected = await state(sut, is: .connected)
        XCTAssertTrue(connected, "the real reconnect must still work")
        real.close()
        await sut.shutdown()
    }

    func testDiallingAStrangerIsNeverASuccessfulReconnect() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("9999999999999999", "1111111111111111")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)
        try await connectPeer(peer, port: port).close()
        let reconnecting = await state(sut, is: .reconnecting)
        XCTAssertTrue(reconnecting)

        let impostor = stranger.manager(monotonicNowUs: Self.monotonic)
        let impostorPort = try await impostor.startListening(local: stranger.local)
        await sut.beginReconnect(local: sutPeer.local, host: HostileHosts.peerHost, port: impostorPort)

        let laddered = await HostileHosts.eventually { await sut.reconnectCount >= 2 }
        XCTAssertTrue(laddered, "an unauthenticated connection was counted as a successful reconnect")
        XCTAssertEqual(log.count(Self.isPairingRequired), 0, "a reconnect offered the six digits to a stranger")
        let stateNow = await sut.diagnostics.controlState
        XCTAssertNotEqual(stateNow, .connecting, "a stranger's socket became the reconnected session")
        await impostor.shutdown()
        await sut.shutdown()
    }

    func testPairingAttemptsBeyondThreeAMinuteFromOneAddressAreRefused() async throws {
        let sutPeer = try TestSessions.unpairedPeer("9999999999999999", name: "SUT")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)

        for attempt in 1 ... 3 {
            let (socket, outcome) = try await HostileHosts.helloAs(stranger, port: port)
            guard case .success = outcome else { return XCTFail("attempt \(attempt): \(outcome)") }
            let asked = await HostileHosts.eventually { log.count(Self.isPairingRequired) >= attempt }
            XCTAssertTrue(asked)
            socket.close() // walks away mid-pairing; the slot frees
            let freed = await HostileHosts.eventually { await sut.diagnostics.controlState != .connecting }
            XCTAssertTrue(freed)
        }

        let (fourth, outcome) = try await HostileHosts.helloAs(stranger, port: port)
        guard case .success = outcome else { return XCTFail("\(outcome)") }
        let fourthLog = HostileHosts.Recorder(fourth, as: stranger)
        let refused = await fourthLog.await({ $0.hasPrefix("ERROR:") || $0 == "PING" })
        XCTAssertTrue(refused)
        XCTAssertEqual(fourthLog.seen.first, "ERROR:pairing_rate_limited", "a fourth attempt inside a minute was offered pairing: \(fourthLog.seen)")
        XCTAssertEqual(log.count(Self.isPairingRequired), 3)
        fourth.close()
        await sut.shutdown()
    }

    func testAPairingNobodyAnswersExpiresAndFreesTheSlot() async throws {
        let sutPeer = try TestSessions.unpairedPeer("9999999999999999", name: "SUT")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic, pairingDeadlineMs: 1_000)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: sutPeer.local)

        let (squatter, _) = try await HostileHosts.helloAs(stranger, port: port)
        defer { squatter.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        let prompted = await promptShown(sut)
        XCTAssertTrue(prompted)
        let squatterLog = HostileHosts.Recorder(squatter, as: stranger)

        let closed = await squatterLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(closed, "an unanswered pairing held the slot past its deadline: \(squatterLog.seen)")
        let cleared = await HostileHosts.eventually { await sut.pairingPrompt == nil }
        XCTAssertTrue(cleared)
        XCTAssertEqual(log.count(Self.isPairingFailed), 1)
        await sut.shutdown()
    }

    func testAnUnauthenticatedPeerCannotKeepItsSlotByFloodingUnproductiveFrames() async throws {
        let sutPeer = try TestSessions.unpairedPeer("9999999999999999", name: "SUT")
        let stranger = try HostileHosts.stranger()
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let port = try await sut.startListening(local: sutPeer.local)

        let (squatter, _) = try await HostileHosts.helloAs(stranger, port: port)
        defer { squatter.close() } // Phase 4A N3: closed on every path — a started connection otherwise lives for the rest of the process.
        let prompted = await promptShown(sut)
        XCTAssertTrue(prompted)
        let squatterLog = HostileHosts.Recorder(squatter, as: stranger)
        let junk = try HostileHosts.authenticatedOnlyFrame(stranger)
        for i in 0 ..< 40 {
            try? await squatter.writeRawBytes(i.isMultiple(of: 2) ? HostileHosts.malformedFrame() : junk)
        }

        let closed = await squatterLog.await({ $0 == HostileHosts.closed })
        XCTAssertTrue(closed, "a flood of unproductive frames kept the slot: \(squatterLog.seen)")
        XCTAssertTrue(squatterLog.seen.contains("ERROR:malformed_frame"), "the flooder was not told why: \(squatterLog.seen)")
        let cleared = await HostileHosts.eventually { await sut.pairingPrompt == nil }
        XCTAssertTrue(cleared)
        await sut.shutdown()
    }

    /// Phase 3B acceptance review. ADR-030 §3 lets a newcomer's `HELLO` run while the slot holds an
    /// unconfirmed pairing, because its identity decides whether it may preempt that pairing. Before
    /// that change such a connection was refused `session_already_active` before `HELLO` and raised
    /// nothing; after it, a `HELLO` the handshake *refused* was surfaced as `.handshakeRefused` — a
    /// security alert, and (through `SessionGate`) `PAIRING -> DISCOVERING` underneath two users who
    /// were still comparing six digits. Mirrors Android's `UnsolicitedPairingTest`.
    ///
    /// Re-based by the Phase 3B security policy: A already trusts C, so meeting B now needs A's
    /// explicit pairing mode (ADR-030 Amendment A2), and the intruder's refusal is reported as an
    /// unsolicited one — which `SessionGate` maps to no transition — rather than not at all
    /// (ADR-012 Amendment A3). What is asserted is unchanged.
    private func refusedHelloDuringAPairing(
        _ intrude: (UInt16, String) async throws -> ControlConnection
    ) async throws {
        // A trusts C, a phone it has ridden with before, and is now meeting B for the first time.
        let (a, c) = try TestSessions.pairedPeers("5555555555555555", "3333333333333333")
        let b = try TestSessions.unpairedPeer("6666666666666666", name: "B")
        let sessionA = FsmSession(peer: a, manager: a.manager(monotonicNowUs: Self.monotonic))
        let sessionB = FsmSession(peer: b, manager: b.manager(monotonicNowUs: Self.monotonic))
        await sessionA.attach()
        await sessionB.attach()
        let portA = try await sessionA.manager.startListening(local: a.local)
        _ = try await sessionB.manager.startListening(local: b.local)
        for session in [sessionA, sessionB] {
            session.apply(.startDiscovery)
            session.apply(.peerSelected)
        }
        let opened = await sessionA.manager.openPairingMode()
        XCTAssertTrue(opened, "A trusts C, so meeting B needs pairing mode")
        await sessionB.manager.connectTo(host: HostileHosts.peerHost, port: portA, local: b.local)
        try await sessionA.awaitPairingPrompt()
        try await sessionB.awaitPairingPrompt()

        let intruder = try await intrude(portA, c.peerId.value)
        var closed = false
        let deadline = DispatchTime.now().uptimeNanoseconds + 10_000_000_000
        while DispatchTime.now().uptimeNanoseconds < deadline {
            if case .connectionClosed = await intruder.readFrame() { closed = true; break }
        }
        XCTAssertTrue(closed, "the intruder was left open")
        let reported = await HostileHosts.eventually {
            sessionA.count { if case .unsolicitedHandshakeRefused = $0 { return true } else { return false } } >= 1
        }
        XCTAssertTrue(reported, "the refusal was not reported as unsolicited")

        let alerts = sessionA.count { if case .handshakeRefused = $0 { return true } else { return false } }
        XCTAssertEqual(alerts, 0, "a stranger put a security alert on screen in the middle of a pairing: \(sessionA.events)")
        XCTAssertEqual(sessionA.status, .pairing, "a stranger moved the FSM out of PAIRING: \(sessionA.visitedStatuses)")
        let prompt = await sessionA.manager.pairingPrompt
        XCTAssertNotNil(prompt, "a stranger cleared the six digits")
        let refused = await sessionA.manager.refusedCandidates
        XCTAssertGreaterThanOrEqual(refused, 1, "the refusal was not counted")

        // …and the two people comparing digits still finish.
        await sessionA.manager.confirmPairing(accepted: true)
        await sessionB.manager.confirmPairing(accepted: true)
        try await sessionA.awaitStatus(.connected)
        try await sessionB.awaitStatus(.connected)
        intruder.close()
        await sessionA.manager.shutdown()
        await sessionB.manager.shutdown()
    }

    func testAMalformedHelloDuringAPairingRaisesNoAlertAndThePairingStillCompletes() async throws {
        try await refusedHelloDuringAPairing { port, _ in
            let socket = try await HostileHosts.stranger().channel().connect(host: HostileHosts.attackerHost, port: port)
            try await socket.writeRawBytes(HostileHosts.malformedFrame())
            return socket
        }
    }

    func testAHelloWearingAStoredPeersIdWithTheWrongKeyDuringAPairingRaisesNoAlert() async throws {
        try await refusedHelloDuringAPairing { port, knownPeerId in
            // The acceptor refuses after its own `HELLO_ACK`, so the impostor's side of the exchange
            // looks complete; what the phone under test then does is what is asserted.
            try await HostileHosts.helloAs(try HostileHosts.stranger(knownPeerId), port: port).0
        }
    }

    func testAfterAPairingExpiresRestartingDiscoveryPairsARealFirstMeetingNormally() async throws {
        let a = try TestSessions.unpairedPeer("5555555555555555", name: "A")
        let b = try TestSessions.unpairedPeer("6666666666666666", name: "B")
        let sut = a.manager(monotonicNowUs: Self.monotonic, pairingDeadlineMs: 2_000)
        let other = b.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        var port = try await sut.startListening(local: a.local)
        let (squatter, _) = try await HostileHosts.helloAs(try HostileHosts.stranger(), port: port)
        let prompted = await promptShown(sut)
        XCTAssertTrue(prompted)
        let expired = await HostileHosts.eventually { await sut.pairingPrompt == nil } // nobody answered
        XCTAssertTrue(expired)
        XCTAssertEqual(log.count(Self.isPairingFailed), 1)
        squatter.close()

        // What the app does after a pairing ends: the user starts discovery again.
        await sut.shutdown()
        port = try await sut.startListening(local: a.local)
        _ = try await other.startListening(local: b.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: b.local)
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
        XCTAssertTrue(sutConnected && otherConnected, "a real first meeting failed after an expiry")
        XCTAssertEqual(log.count(Self.isPairingFailed), 1, "the expired pairing's deadline fired again")
        await sut.shutdown()
        await other.shutdown()
    }

    func testAnAbandonedPairingsDeadlineNeverCutsTheNextPairingShort() async throws {
        let deadlineMs: UInt64 = 3_000
        let a = try TestSessions.unpairedPeer("5555555555555555", name: "A")
        let b = try TestSessions.unpairedPeer("6666666666666666", name: "B")
        let sut = a.manager(monotonicNowUs: Self.monotonic, pairingDeadlineMs: Int64(deadlineMs))
        let other = b.manager(monotonicNowUs: Self.monotonic)
        let log = await recorded(sut)
        let port = try await sut.startListening(local: a.local)
        let startedAt = DispatchTime.now().uptimeNanoseconds
        let (squatter, _) = try await HostileHosts.helloAs(try HostileHosts.stranger(), port: port)
        let prompted = await promptShown(sut)
        XCTAssertTrue(prompted)
        squatter.close() // walks away; its pairing ends on the link, long before its deadline
        let ended = await HostileHosts.eventually { await sut.pairingPrompt == nil }
        XCTAssertTrue(ended)

        // The next pairing starts well after the first, so the first's deadline lands inside it,
        // with a wide margin before the second's own.
        try await Task.sleep(nanoseconds: 1_500_000_000)
        _ = try await other.startListening(local: b.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: b.local)
        let bothPrompted = await HostileHosts.eventually {
            let mine = await sut.pairingPrompt
            let theirs = await other.pairingPrompt
            return mine != nil && theirs != nil
        }
        XCTAssertTrue(bothPrompted)
        let target = startedAt + (deadlineMs + 500) * 1_000_000
        let now = DispatchTime.now().uptimeNanoseconds
        if now < target { try await Task.sleep(nanoseconds: target - now) }

        let prompt = await sut.pairingPrompt
        XCTAssertNotNil(prompt, "the abandoned pairing's deadline ended the next one")
        XCTAssertEqual(log.count(Self.isPairingFailed), 0)
        await sut.confirmPairing(accepted: true)
        await other.confirmPairing(accepted: true)
        let sutConnected = await state(sut, is: .connected)
        let otherConnected = await state(other, is: .connected)
        XCTAssertTrue(sutConnected && otherConnected)
        await sut.shutdown()
        await other.shutdown()
    }
}
