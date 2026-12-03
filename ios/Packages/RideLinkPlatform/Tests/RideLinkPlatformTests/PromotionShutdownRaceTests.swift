import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// STATUS §4 problem 167, ADR-031 Amendment A1: **once End Session has retired local authority, nothing may
/// reactivate the session or create anything the session owns.** Mirrors Android's `PromotionShutdownRaceTest`.
///
/// On this platform End Session's first step, `retireAuthority()`, is `nonisolated` and runs concurrently with
/// the manager's actor, so the races are with `promote`'s *synchronous* registration (a probe holds the actor
/// thread at one exact point while another thread retires authority) and with the suspensions `promote` and
/// `beginReconnect` already have (a suspension seam stands in for them while End Session runs on the actor). No
/// sleep decides an ordering: holds are semaphores and continuations, and End Session's thread is observed
/// either returned or waiting on the lifetime's fence before a hold is released. Real TLS 1.3, real identity
/// keys, real monotonic clock. Timings are printed with a `P150-IOS` prefix.
final class PromotionShutdownRaceTests: XCTestCase {
    private static let shutdownBoundMs: UInt64 = 3_000
    private static let settleNs: UInt64 = 300_000_000
    private static let ladderSettleNs: UInt64 = 2_000_000_000

    // MARK: - Harness

    /// Events, with a marker where `retireAuthority()` returned.
    final class OrderedLog: @unchecked Sendable {
        enum Entry { case event(ControlEvent), retired }
        private let lock = NSLock()
        private var entries: [Entry] = []
        func add(_ event: ControlEvent) { lock.lock(); entries.append(.event(event)); lock.unlock() }
        func markRetired() { lock.lock(); entries.append(.retired); lock.unlock() }
        var all: [Entry] { lock.lock(); defer { lock.unlock() }; return entries }
        var count: Int { lock.lock(); defer { lock.unlock() }; return entries.count }

        /// Event names after the retirement marker, the boundary itself excluded.
        var afterRetirement: [String] {
            let snapshot = all
            guard let mark = snapshot.firstIndex(where: { if case .retired = $0 { return true } else { return false } }) else {
                return ["<never retired>"]
            }
            return snapshot[(mark + 1)...].compactMap { entry -> String? in
                guard case .event(let event) = entry else { return nil }
                if case .linkLost = event { return nil }
                return Self.name(event)
            }
        }

        func names(since start: Int = 0) -> [String] {
            all.dropFirst(start).compactMap { entry -> String? in
                guard case .event(let event) = entry else { return nil }
                return Self.name(event)
            }
        }

        var linkLosses: [(RideLinkPlatform.LinkLossReason, Int64?)] {
            all.compactMap { entry in
                if case .event(.linkLost(let reason, let generation)) = entry { return (reason, generation) } else { return nil }
            }
        }

        var connectedGenerations: [Int64] {
            all.compactMap { entry in
                if case .event(.connected(_, _, _, let generation)) = entry { return generation } else { return nil }
            }
        }

        static func name(_ event: ControlEvent) -> String {
            String(describing: event).components(separatedBy: "(").first ?? "?"
        }
    }

    /// Blocks the first arrival at `point` (on the actor's thread) until `release()`; records `.endSessionWaiting`.
    final class Hold: @unchecked Sendable {
        let point: LifecycleProbe
        private let lock = NSLock()
        private var armed = true
        private var waitingSeen = false
        private let reachedSemaphore = DispatchSemaphore(value: 0)
        private let releaseSemaphore = DispatchSemaphore(value: 0)

        init(_ point: LifecycleProbe) { self.point = point }

        var probe: @Sendable (LifecycleProbe) -> Void { { [self] in handle($0) } }

        private func handle(_ arrived: LifecycleProbe) {
            if arrived == .endSessionWaiting {
                lock.lock(); waitingSeen = true; lock.unlock()
                return
            }
            lock.lock()
            let take = arrived == point && armed
            if take { armed = false }
            lock.unlock()
            guard take else { return }
            reachedSemaphore.signal()
            _ = releaseSemaphore.wait(timeout: .now() + 30)
        }

        var endSessionWaited: Bool { lock.lock(); defer { lock.unlock() }; return waitingSeen }

        func awaitReached() async -> Bool {
            await withCheckedContinuation { continuation in
                DispatchQueue.global().async { continuation.resume(returning: self.reachedSemaphore.wait(timeout: .now() + 30) == .success) }
            }
        }

        func release() { releaseSemaphore.signal() }
    }

    /// Suspends the first arrival at `point` until `release()`, leaving the actor free for End Session.
    final class Suspension: @unchecked Sendable {
        let point: LifecycleProbe
        private let lock = NSLock()
        private var armed = true
        private var reached = false
        private var released = false
        private var continuation: CheckedContinuation<Void, Never>?

        init(_ point: LifecycleProbe) { self.point = point }

        var suspension: @Sendable (LifecycleProbe) async -> Void { { [self] in await handle($0) } }

        private func handle(_ arrived: LifecycleProbe) async {
            guard take(arrived) else { return }
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                park(continuation)
            }
        }

        private func take(_ arrived: LifecycleProbe) -> Bool {
            lock.lock()
            defer { lock.unlock() }
            let take = arrived == point && armed
            if take { armed = false; reached = true }
            return take
        }

        private func park(_ continuation: CheckedContinuation<Void, Never>) {
            lock.lock()
            if released {
                lock.unlock()
                continuation.resume()
            } else {
                self.continuation = continuation
                lock.unlock()
            }
        }

        var hasReached: Bool { lock.lock(); defer { lock.unlock() }; return reached }

        func release() {
            lock.lock()
            released = true
            let waiting = continuation
            continuation = nil
            lock.unlock()
            waiting?.resume()
        }
    }

    /// `retireAuthority()` on another thread, as the main actor calls it: returns once that call has returned,
    /// or once it is waiting on the lifetime's fence for a registration the hold is keeping in progress.
    final class Retirer: @unchecked Sendable {
        private let done = DispatchSemaphore(value: 0)
        private let lock = NSLock()
        private var finished = false
        private(set) var retiredGeneration: Int64?

        init(_ sut: ControlSessionManager, log: OrderedLog) {
            Thread {
                let generation = sut.retireAuthority()
                log.markRetired()
                self.lock.lock(); self.retiredGeneration = generation; self.finished = true; self.lock.unlock()
                self.done.signal()
            }.start()
        }

        var hasReturned: Bool { lock.lock(); defer { lock.unlock() }; return finished }

        /// Returned, or provably waiting on the fence: the only two places it can be while a promotion is held.
        func awaitReturnedOrWaiting(on hold: Hold) async {
            let deadline = TerminationHarness.nowNs() + 30_000_000_000
            while !hasReturned, !hold.endSessionWaited, TerminationHarness.nowNs() < deadline {
                try? await Task.sleep(nanoseconds: 1_000_000)
            }
        }

        func awaitReturned() async {
            await withCheckedContinuation { continuation in
                DispatchQueue.global().async { _ = self.done.wait(timeout: .now() + 30); continuation.resume() }
            }
        }
    }

    private struct Rig {
        let sut: ControlSessionManager
        let log: OrderedLog
        let sutPeer: TestPeer
        let peer: TestPeer
    }

    private func rig(paired: Bool) async throws -> Rig {
        let sutPeer: TestPeer
        let peer: TestPeer
        if paired {
            (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        } else {
            sutPeer = try TestSessions.unpairedPeer("1111111111111111")
            peer = try TestSessions.unpairedPeer("9999999999999999")
        }
        let sut = ControlSessionManager(
            localPeerId: sutPeer.peerId,
            channel: sutPeer.channel(),
            trustedPeers: sutPeer.trustedPeers,
            monotonicNowUs: TerminationHarness.monotonic,
            nowEpochSeconds: { TestTlsSupport.nowEpochSeconds })
        let log = OrderedLog()
        await sut.setOnEvent { log.add($0) }
        return Rig(sut: sut, log: log, sutPeer: sutPeer, peer: peer)
    }

    private func dial(_ rig: Rig, port: UInt16) async throws -> ControlConnection {
        let (socket, outcome) = try await HostileHosts.helloAs(rig.peer, port: port, host: HostileHosts.peerHost)
        guard case .success = outcome else {
            XCTFail("the peer's HELLO must succeed, got \(outcome)")
            throw ControlTransportError.notReady
        }
        return socket
    }

    @discardableResult
    private func timedShutdown(_ sut: ControlSessionManager, _ label: String) async -> UInt64 {
        let started = TerminationHarness.nowNs()
        let finished = await TerminationHarness.finishes(withinMs: Self.shutdownBoundMs) { await sut.shutdown() }
        let ms = TerminationHarness.msSince(started)
        XCTAssertTrue(finished, "\(label): shutdown() did not return within \(Self.shutdownBoundMs)ms")
        print("P150-IOS \(label): shutdown() complete after \(ms)ms")
        return ms
    }

    /// No session-owned work survives a completed shutdown (CLAUDE.md rule 21: joining is the proof).
    private func assertNothingSurvives(_ sut: ControlSessionManager, _ label: String) async {
        let keepalives = await sut.liveKeepaliveLoops
        let clocks = await sut.liveClockSyncLoops
        let held = await sut.heldPingCount
        let pending = await sut.pendingPingCount
        let prompt = await sut.pairingPrompt
        XCTAssertEqual(keepalives, 0, "\(label): a keepalive loop outlived shutdown")
        XCTAssertEqual(clocks, 0, "\(label): a clock-sync loop outlived shutdown")
        XCTAssertEqual(held, 0, "\(label): a PING outlived shutdown")
        XCTAssertEqual(pending, 0, "\(label): a clock waiter outlived shutdown")
        XCTAssertTrue(prompt == nil, "\(label): a pairing prompt outlived shutdown") // never printed: it carries six digits
        XCTAssertNil(sut.liveAuthenticatedGeneration(), "\(label): authority outlived shutdown")
    }

    private func settle() async { try? await Task.sleep(nanoseconds: Self.settleNs) }

    // MARK: - Retirement before the promotion registers anything

    func testRetirementAfterATrustedPromotionTookTheSlotLeavesNothingBehind() async throws {
        let rig = try await rig(paired: true)
        let hold = Hold(.promotionDecided)
        await rig.sut.setLifecycleProbe(hold.probe)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        await settle()

        XCTAssertEqual(rig.log.afterRetirement, [], "nothing may be announced for a lifetime End Session retired")
        let started = await rig.sut.keepaliveLoopsStarted
        XCTAssertEqual(started, 0, "no keepalive for a promotion End Session retired")
        await timedShutdown(rig.sut, "retirement before registration (trusted)")
        await assertNothingSurvives(rig.sut, "trusted, held after the slot decision")
        peerSocket.close()

        // A later legitimate session is untouched by the stale one.
        await rig.sut.setLifecycleProbe(nil)
        let mark = rig.log.count
        let again = try await rig.sut.startListening(local: rig.sutPeer.local)
        let fresh = try await dial(rig, port: again)
        let connected = await HostileHosts.eventually { rig.log.names(since: mark).contains("connected") }
        XCTAssertTrue(connected)
        XCTAssertEqual(rig.sut.liveAuthenticatedGeneration(), 1, "the stale promotion authenticated nothing, ever")
        await timedShutdown(rig.sut, "legitimate session after a retired promotion")
        await assertNothingSurvives(rig.sut, "legitimate successor")
        fresh.close()
    }

    func testRetirementAfterAPairingPromotionTookTheSlotNeverPublishesAPrompt() async throws {
        let rig = try await rig(paired: false)
        let hold = Hold(.promotionDecided)
        await rig.sut.setLifecycleProbe(hold.probe)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        await settle()

        XCTAssertEqual(rig.log.afterRetirement, [], "no pairingRequired for a lifetime End Session retired")
        let prompt = await rig.sut.pairingPrompt
        XCTAssertTrue(prompt == nil, "no six digits on screen after End Session") // never printed: it carries six digits
        let started = await rig.sut.keepaliveLoopsStarted
        XCTAssertEqual(started, 0)
        await timedShutdown(rig.sut, "retirement before registration (pairing)")
        await assertNothingSurvives(rig.sut, "pairing, held after the slot decision")
        peerSocket.close()
    }

    // MARK: - Retirement during registration

    func testRetirementDuringATrustedPromotionsRegistrationEitherPrecedesItOrEndsWhatItRegistered() async throws {
        let rig = try await rig(paired: true)
        let hold = Hold(.promotionRegistering)
        await rig.sut.setLifecycleProbe(hold.probe)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        await settle()

        XCTAssertEqual(rig.log.afterRetirement, [], "nothing may follow the retirement of authority")
        await timedShutdown(rig.sut, "retirement during registration (trusted)")
        if let generation = rig.log.connectedGenerations.first {
            // The registration won: it completed — authenticating — before End Session could retire the
            // lifetime, and End Session then retired exactly what it had created, announcing it once.
            XCTAssertEqual(rig.log.linkLosses.map(\.0), [.userEnded])
            XCTAssertEqual(rig.log.linkLosses.first?.1, generation)
        }
        await assertNothingSurvives(rig.sut, "trusted, held inside registration")
        peerSocket.close()
    }

    /// The sharpest form: the authenticated record is installed and authority is retired before `.connected` and
    /// the clock loop. Before the fix `.connected` was announced *after* `retireAuthority()` had returned — a
    /// session reported live whose authority was already gone — and a clock loop was started for it. The peer
    /// completes `HELLO` and then never reads another byte.
    func testRetirementDuringActivationOfAPeerThatStoppedReadingEndsTheSessionItActivated() async throws {
        let rig = try await rig(paired: true)
        let hold = Hold(.activationInstalled)
        await rig.sut.setLifecycleProbe(hold.probe)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        let started = TerminationHarness.nowNs()
        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        let retireUs = (TerminationHarness.nowNs() - started) / 1_000
        XCTAssertNil(rig.sut.liveAuthenticatedGeneration(), "authority is retired once retireAuthority() has returned")
        await settle()

        XCTAssertEqual(rig.log.afterRetirement, [], ".connected may never follow the retirement of its authority")
        let totalMs = await timedShutdown(rig.sut, "retirement during activation, peer not reading")
        print("P150-IOS retirement during activation: retireAuthority() returned after \(retireUs)us (incl. hold release)")
        XCTAssertEqual(rig.log.linkLosses.count, 1, "one boundary")
        XCTAssertEqual(rig.log.linkLosses.first?.0, .userEnded)
        XCTAssertEqual(rig.log.linkLosses.first?.1, rig.log.connectedGenerations.first)
        XCTAssertLessThan(totalMs, Self.shutdownBoundMs)
        await assertNothingSurvives(rig.sut, "held inside activation")
        peerSocket.close()
    }

    // MARK: - End Session inside the pairing path's suspension

    /// The initiator's `PAIR_REQUEST` write suspends `promote` after `beginPairing`; End Session — the retirement
    /// and `beginShutdown`, which stops every loop it can see — then runs on the actor. Before the fix the
    /// promotion resumed, found its connection still the active one (only `shutdown()` clears it) and started a
    /// read loop and a keepalive that nothing had stopped.
    func testEndSessionInsideThePairingSuspensionLeavesNoLoopBehind() async throws {
        let rig = try await rig(paired: false)
        let suspension = Suspension(.pairingBegun)
        await rig.sut.setLifecycleProbe(nil, suspension: suspension.suspension)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await HostileHosts.eventually { suspension.hasReached }
        XCTAssertTrue(reached)

        _ = rig.sut.retireAuthority()
        rig.log.markRetired()
        await rig.sut.beginShutdown()
        suspension.release()
        await settle()

        let started = await rig.sut.keepaliveLoopsStarted
        XCTAssertEqual(started, 0, "no keepalive may be started after End Session")
        XCTAssertEqual(rig.log.afterRetirement, [])
        await timedShutdown(rig.sut, "End Session inside the pairing suspension")
        await assertNothingSurvives(rig.sut, "pairing suspension")
        peerSocket.close()
    }

    // MARK: - Races with the other two ways a lifetime ends

    func testRetirementAndATransportFailureRacingADecidedPromotionLeaveNothing() async throws {
        let rig = try await rig(paired: true)
        let hold = Hold(.promotionDecided)
        await rig.sut.setLifecycleProbe(hold.probe)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        peerSocket.close() // the transport fails
        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        await settle()

        XCTAssertEqual(rig.log.names(), [], "nothing was authenticated, so nothing may be announced")
        await timedShutdown(rig.sut, "retirement + transport failure before registration")
        await assertNothingSurvives(rig.sut, "transport failure race")
    }

    func testRetirementAndARevocationRacingADecidedPromotionLeaveThePeerRevokedAndNothingRunning() async throws {
        let rig = try await rig(paired: true)
        let hold = Hold(.promotionDecided)
        await rig.sut.setLifecycleProbe(hold.probe)
        let port = try await rig.sut.startListening(local: rig.sutPeer.local)
        let peerSocket = try await dial(rig, port: port)
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        // SEC-007's order: the pin leaves the store first; what the peer holds is ended once the actor is free.
        XCTAssertEqual(rig.sutPeer.trustedPeers.forget(rig.peer.peerId), .forgotten)
        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        _ = await rig.sut.revokePeer(rig.peer.peerId)
        await settle()

        XCTAssertEqual(rig.log.afterRetirement, [], "a revoked peer is never trusted again")
        XCTAssertNil(rig.sutPeer.trustedPeers.byPeerId(rig.peer.peerId), "revocation is real")
        await timedShutdown(rig.sut, "retirement + revocation before registration")
        await assertNothingSurvives(rig.sut, "revocation race")
        peerSocket.close()
    }

    // MARK: - A stale promotion and a successor lifetime

    /// A promotion begun under listening lifetime L1, suspended where the arbiter hop that precedes `promote`
    /// suspends it, while L1 ends and L2 begins. The boolean latch this replaced was reset by L2's
    /// `startListening`, so the stale promotion read L2 as live and authenticated L1's connection in L2's slot.
    func testAPromotionBegunInAnEndedLifetimeCannotTakeASuccessorLifetimesSlot() async throws {
        let rig = try await rig(paired: true)
        let suspension = Suspension(.promotionEntered)
        await rig.sut.setLifecycleProbe(nil, suspension: suspension.suspension)
        let first = try await rig.sut.startListening(local: rig.sutPeer.local)
        let stale = try await dial(rig, port: first)
        let reached = await HostileHosts.eventually { suspension.hasReached }
        XCTAssertTrue(reached)

        _ = rig.sut.retireAuthority()
        await timedShutdown(rig.sut, "L1 ended with a promotion suspended")
        let second = try await rig.sut.startListening(local: rig.sutPeer.local)
        let mark = rig.log.count
        suspension.release()
        await settle()

        XCTAssertEqual(rig.log.names(since: mark), [], "L1's promotion may announce nothing in L2")
        XCTAssertNil(rig.sut.liveAuthenticatedGeneration())
        stale.close()

        // L2's own, legitimate session authenticates normally, with a generation L1 never spent.
        let fresh = try await dial(rig, port: second)
        let connected = await HostileHosts.eventually { rig.log.names(since: mark).contains("connected") }
        XCTAssertTrue(connected)
        XCTAssertEqual(rig.sut.liveAuthenticatedGeneration(), 1)
        await timedShutdown(rig.sut, "L2 legitimate session")
        await assertNothingSurvives(rig.sut, "successor lifetime")
        fresh.close()
    }

    // MARK: - Reconnect callbacks

    /// A ladder admitted on the actor while the main actor retires authority. Before the fix the ladder started
    /// regardless and dialled — `attemptConnection`'s own check read a latch only `beginShutdown` set, and
    /// `retireAuthority()` does not — until `beginShutdown` happened to cancel it.
    func testAReconnectAdmittedAsAuthorityIsRetiredNeverDials() async throws {
        let rig = try await rig(paired: true)
        _ = try await rig.sut.startListening(local: rig.sutPeer.local)
        let hold = Hold(.reconnectAdmitted)
        await rig.sut.setLifecycleProbe(hold.probe)
        let local = rig.sutPeer.local
        let sut = rig.sut
        let reconnecting = Task { await sut.beginReconnect(local: local, host: HostileHosts.peerHost, port: 9) }
        let reached = await hold.awaitReached()
        XCTAssertTrue(reached)

        let retirer = Retirer(rig.sut, log: rig.log)
        await retirer.awaitReturnedOrWaiting(on: hold)
        hold.release()
        await retirer.awaitReturned()
        await reconnecting.value
        try? await Task.sleep(nanoseconds: Self.ladderSettleNs) // past the first rung (0.5 s ± 20 %)

        let attempts = await rig.sut.reconnectCount
        XCTAssertEqual(attempts, 0, "no rung of a ladder whose authority was retired may run")
        XCTAssertEqual(rig.log.names(), [])
        await timedShutdown(rig.sut, "retirement during reconnect admission")
        await assertNothingSurvives(rig.sut, "reconnect admission")
    }

    /// The hand-over itself. `beginReconnect` proves the lifetime on this actor and then hops to the reconnect
    /// actor to start the ladder; this actor is free during that hop, so End Session — `retireAuthority()`, then
    /// `beginShutdown`'s `cancel()` — can run inside it. A cancel that lands first cancels nothing, and before the
    /// fix the ladder then started in a lifetime that had ended: its first rung ran ~0.5 s after End Session.
    func testALadderHandedOverAcrossEndSessionNeverStarts() async throws {
        let rig = try await rig(paired: true)
        _ = try await rig.sut.startListening(local: rig.sutPeer.local)
        let suspension = Suspension(.reconnectStarting)
        await rig.sut.setLifecycleProbe(nil, suspension: suspension.suspension)
        let local = rig.sutPeer.local
        let sut = rig.sut
        let reconnecting = Task { await sut.beginReconnect(local: local, host: HostileHosts.peerHost, port: 9) }
        let reached = await HostileHosts.eventually { suspension.hasReached }
        XCTAssertTrue(reached)

        _ = rig.sut.retireAuthority()
        rig.log.markRetired()
        await rig.sut.beginShutdown()
        suspension.release()
        await reconnecting.value
        try? await Task.sleep(nanoseconds: Self.ladderSettleNs) // past the first rung (0.5 s ± 20 %)

        let attempts = await rig.sut.reconnectCount
        XCTAssertEqual(attempts, 0, "no rung of a ladder handed over across End Session may run")
        XCTAssertEqual(rig.log.afterRetirement, [])
        await timedShutdown(rig.sut, "End Session inside the ladder hand-over")
        await assertNothingSurvives(rig.sut, "ladder hand-over")
    }
}
