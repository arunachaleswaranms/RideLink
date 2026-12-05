import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// Phase 4A N2 (SEC-007, ADR-012 Amendment A6): **revocation never waits on the phone it revokes.**
/// Mirrors Android's `NonCooperativeRevocationTest` case for case.
///
/// Every case is a trusted phone, real TLS 1.3 and its real identity key, that completes `HELLO` and then
/// stops reading. It floods `PING`s, so the phone under test answers with `PONG`s nobody collects until
/// its sends stop completing and its read loop is parked on one. That state is detected, not assumed:
/// the flood itself stalls once this phone stops reading.
///
/// Before the fix `revokePeer` awaited `BYE` **first**, with no deadline — an actor re-entrancy point
/// through which the forgotten phone stayed authenticated for as long as it withheld its reads.
///
/// The last case but one is the cooperative case the fix must not break: a phone that **is** reading still
/// gets its `BYE`, even though the revocation's own `.linkLost(.bye)` starts the teardown that cancels it.
///
/// The phone under test runs on a monotonic clock slowed ten times, so PROTOCOL §1's keepalive (whose
/// pings iOS sends detached from the stalled one) cannot end the session on its own inside the window
/// measured here; every deadline in this file is still real time.
final class NonCooperativeRevocationTests: XCTestCase {
    private static let slowMonotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 10_000) }
    private static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }
    /// Retirement does not wait on the network at all; this only absorbs scheduling.
    private static let retireBoundMs = 500
    /// The 1 s `BYE` deadline, plus room for a loaded runner. Before the fix, never.
    private static let revokeBoundMs = 5_000

    private final class EventLog: @unchecked Sendable {
        private let lock = NSLock()
        private var recorded: [ControlEvent] = []
        func add(_ event: ControlEvent) { lock.lock(); recorded.append(event); lock.unlock() }
        var linkLosses: [(RideLinkPlatform.LinkLossReason, Int64?)] {
            lock.lock(); defer { lock.unlock() }
            return recorded.compactMap { if case .linkLost(let reason, let generation) = $0 { return (reason, generation) } else { return nil } }
        }
    }

    private final class Box<T: Sendable>: @unchecked Sendable {
        private let lock = NSLock()
        private var stored: T?
        func set(_ value: T) { lock.lock(); stored = value; lock.unlock() }
        var value: T? { lock.lock(); defer { lock.unlock() }; return stored }
    }

    private final class Counter: @unchecked Sendable {
        private let lock = NSLock()
        private var count = 0
        func increment() { lock.lock(); count += 1; lock.unlock() }
        var value: Int { lock.lock(); defer { lock.unlock() }; return count }
    }

    /// A store whose rewrite fails: the pin leaves memory, storage still holds it (SEC-007's `.notPersisted`).
    private final class UnwritableStore: TrustedPeerStore, @unchecked Sendable {
        let inner: InMemoryTrustedPeerStore
        init(_ inner: InMemoryTrustedPeerStore) { self.inner = inner }
        func byPeerId(_ peerId: PeerId) -> TrustedPeer? { inner.byPeerId(peerId) }
        func bySpki(_ identitySpkiSha256: SpkiHash) -> TrustedPeer? { inner.bySpki(identitySpkiSha256) }
        func all() -> [TrustedPeer] { inner.all() }
        func remember(_ peer: TrustedPeer) throws { try inner.remember(peer) }
        func touch(_ peerId: PeerId, identitySpkiSha256: SpkiHash, lastSeenAtEpochSeconds: Int64) -> Bool {
            inner.touch(peerId, identitySpkiSha256: identitySpkiSha256, lastSeenAtEpochSeconds: lastSeenAtEpochSeconds)
        }
        func forget(_ peerId: PeerId) -> ForgetOutcome {
            let outcome = inner.forget(peerId)
            return outcome == .forgotten ? .notPersisted : outcome
        }
    }

    /// One phone under test, listening, with a trusted peer connected to it that has stopped reading.
    private struct Stalled {
        let sut: ControlSessionManager
        let peerId: PeerId
        let generation: Int64
        let log: EventLog
        let peerSocket: ControlConnection
        let flooder: Task<Void, Never>

        /// Closes the peer's end — which ends its flood, because a cancelled connection completes its
        /// pending sends — and only then waits, boundedly, for the flooding task.
        func releasePeer() async -> Bool {
            peerSocket.close()
            return await NonCooperativeRevocationTests.finishes(withinMs: 10_000) { await flooder.value }
        }
    }

    /// Runs `operation` and reports whether it finished within `withinMs`. On `false` the operation is left
    /// running — the caller's assertion then fails rather than the test hanging.
    static func finishes(withinMs: Int, _ operation: @escaping @Sendable () async -> Void) async -> Bool {
        let done = Box<Bool>()
        let task = Task { await operation(); done.set(true) }
        let deadline = DispatchTime.now().uptimeNanoseconds + UInt64(withinMs) * 1_000_000
        while DispatchTime.now().uptimeNanoseconds < deadline {
            if done.value == true { return true }
            try? await Task.sleep(nanoseconds: 10_000_000)
        }
        _ = task
        return done.value == true
    }

    private func stalledPeer(unwritable: Bool = false) async throws -> Stalled {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let store: any TrustedPeerStore = unwritable ? UnwritableStore(sutPeer.trustedPeers) : sutPeer.trustedPeers
        let sut = ControlSessionManager(
            localPeerId: sutPeer.peerId,
            channel: sutPeer.channel(),
            trustedPeers: store,
            monotonicNowUs: Self.slowMonotonic,
            nowEpochSeconds: { TestTlsSupport.nowEpochSeconds })
        let log = EventLog()
        await sut.setOnEvent { log.add($0) }
        let port = try await sut.startListening(local: sutPeer.local)

        let (socket, outcome) = try await HostileHosts.helloAs(peer, port: port, host: HostileHosts.peerHost)
        guard case .success(_, _, let sessionId, _, _, _) = outcome else {
            socket.close()
            await sut.shutdown()
            XCTFail("a paired peer's HELLO must succeed, got \(outcome)")
            throw ControlTransportError.notReady
        }
        let connected = await HostileHosts.eventually { await sut.diagnostics.controlState == .connected }
        XCTAssertTrue(connected)
        let generation = try XCTUnwrap(sut.liveAuthenticatedGeneration())

        let sent = Counter()
        let peerId = peer.peerId
        let flooder = Task {
            let seq = SeqCounter()
            while !Task.isCancelled {
                do {
                    try await socket.writeFrame(ControlMessages.ping(
                        localPeerId: peerId, sessionId: sessionId, seq: seq.nextSeq(), sentAtMonoUs: 1, t1MonoUs: 1))
                } catch {
                    return
                }
                sent.increment()
            }
        }
        // The flood stalls only once this phone has stopped reading — once its read loop is parked on a
        // `PONG` send to a peer that takes nothing.
        var last = -1
        var stableMs = 0
        let wedgeDeadline = DispatchTime.now().uptimeNanoseconds + 20_000_000_000
        while stableMs < 600 {
            guard DispatchTime.now().uptimeNanoseconds < wedgeDeadline else {
                XCTFail("the flood never stalled; the scenario was not established")
                break
            }
            try await Task.sleep(nanoseconds: 100_000_000)
            let now = sent.value
            stableMs = now == last ? stableMs + 100 : 0
            last = now
        }
        let stillConnected = await sut.diagnostics.controlState
        XCTAssertEqual(stillConnected, .connected, "the scenario needs a live session to revoke")
        XCTAssertEqual(sut.liveAuthenticatedGeneration(), generation)
        XCTAssertEqual(store.forget(peer.peerId), unwritable ? .notPersisted : .forgotten, "production forgets the pin before it revokes")
        XCTAssertNil(store.byPeerId(peer.peerId), "the pin left memory either way")
        return Stalled(sut: sut, peerId: peer.peerId, generation: generation, log: log, peerSocket: socket, flooder: flooder)
    }

    func testAForgottenPhoneThatStopsReadingLosesItsSessionBeforeTheByeAndRevocationEndsWithinTheDeadline() async throws {
        let stalled = try await stalledPeer()
        let started = DispatchTime.now().uptimeNanoseconds
        let outcome = Box<ControlSessionManager.RevocationOutcome>()
        let sut = stalled.sut, peerId = stalled.peerId
        let revocation = Task { outcome.set(await sut.revokePeer(peerId)) }

        // Authority goes first: the boundary is out while the courtesy BYE is still stuck behind the
        // peer's unread bytes.
        let retired = await HostileHosts.eventually(boundMs: Self.retireBoundMs) { !stalled.log.linkLosses.isEmpty }
        let retiredAfterMs = (DispatchTime.now().uptimeNanoseconds - started) / 1_000_000
        XCTAssertTrue(retired, "the forgotten phone was still authenticated \(Self.retireBoundMs) ms into its revocation")
        XCTAssertNil(outcome.value, "the BYE was still pending when the session was retired")
        XCTAssertNil(sut.liveAuthenticatedGeneration(), "no authenticated generation survives the claim")
        XCTAssertEqual(stalled.log.linkLosses.first?.0, .bye, "a deliberate end, never a blip to reconnect")
        XCTAssertEqual(stalled.log.linkLosses.first?.1, stalled.generation, "the boundary names the session it retired")

        let returned = await Self.finishes(withinMs: Self.revokeBoundMs) { await revocation.value }
        let endedAfterMs = (DispatchTime.now().uptimeNanoseconds - started) / 1_000_000
        print("N2-IOS non-reading peer: retired after \(retiredAfterMs)ms, revokePeer returned after \(endedAfterMs)ms")
        XCTAssertTrue(returned, "revokePeer did not return within \(Self.revokeBoundMs) ms")
        XCTAssertEqual(outcome.value, .endedConnection)
        let state = await sut.diagnostics.controlState
        XCTAssertEqual(state, .ended)
        XCTAssertEqual(stalled.log.linkLosses.count, 1, "exactly one boundary")

        let released = await stalled.releasePeer()
        XCTAssertTrue(released, "the peer's flooding task outlived its closed connection")
        await sut.shutdown()
    }

    func testAForgetThatCouldNotBePersistedStillRevokesAPhoneThatStopsReading() async throws {
        let stalled = try await stalledPeer(unwritable: true)
        let outcome = Box<ControlSessionManager.RevocationOutcome>()
        let sut = stalled.sut, peerId = stalled.peerId
        let returned = await Self.finishes(withinMs: Self.revokeBoundMs) { outcome.set(await sut.revokePeer(peerId)) }
        XCTAssertTrue(returned)
        XCTAssertEqual(outcome.value, .endedConnection, ".notPersisted is untrusted now, and revoked now")
        XCTAssertNil(sut.liveAuthenticatedGeneration())
        XCTAssertEqual(stalled.log.linkLosses.first?.0, .bye)
        let released = await stalled.releasePeer()
        XCTAssertTrue(released)
        await sut.shutdown()
    }

    func testASessionShutdownRacingTheRevocationOfAPhoneThatStopsReadingFinishesAndSoDoesTheRevocation() async throws {
        let stalled = try await stalledPeer()
        let sut = stalled.sut, peerId = stalled.peerId
        let started = DispatchTime.now().uptimeNanoseconds
        let both = await Self.finishes(withinMs: Self.revokeBoundMs) {
            async let revoked: ControlSessionManager.RevocationOutcome = sut.revokePeer(peerId)
            async let shutDown: Void = sut.shutdown()
            _ = await (revoked, shutDown)
        }
        print("N2-IOS revoke+shutdown race: both returned after \((DispatchTime.now().uptimeNanoseconds - started) / 1_000_000)ms")
        XCTAssertTrue(both, "revocation and shutdown did not both finish within \(Self.revokeBoundMs) ms")
        XCTAssertNil(sut.liveAuthenticatedGeneration())
        let state = await sut.diagnostics.controlState
        XCTAssertEqual(state, .ended)
        XCTAssertLessThanOrEqual(stalled.log.linkLosses.count, 1, "never two boundaries for one connection")
        let released = await stalled.releasePeer()
        XCTAssertTrue(released)
    }

    /// Production's teardown (`SessionCoordinator`'s retirement) cancels the session work the revocation runs
    /// in, because the revocation's own `.linkLost(.bye)` moves the session to `ENDING`. Here the cancel is
    /// delivered synchronously inside that emission — the earliest it could ever land. The phone being
    /// forgotten is reading, so it must still receive its `BYE` and end, not see a bare close and reconnect.
    func testARevocationCancelledByTheTeardownItTriggersStillDeliversByeToAPhoneThatIsReading() async throws {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let sut = sutPeer.manager(monotonicNowUs: Self.monotonic)
        let other = peer.manager(monotonicNowUs: Self.monotonic)
        let peerLog = EventLog()
        await other.setOnEvent { peerLog.add($0) }
        let revocation = Box<Task<ControlSessionManager.RevocationOutcome, Never>>()
        await sut.setOnEvent { event in
            if case .linkLost = event { revocation.value?.cancel() } // inside the emission: before the BYE is offered
        }
        let port = try await sut.startListening(local: sutPeer.local)
        _ = try await other.startListening(local: peer.local)
        await other.connectTo(host: HostileHosts.peerHost, port: port, local: peer.local)
        let connected = await HostileHosts.eventually { await sut.diagnostics.controlState == .connected }
        XCTAssertTrue(connected)
        XCTAssertEqual(sutPeer.trustedPeers.forget(peer.peerId), .forgotten)

        let (go, opened) = AsyncStream<Void>.makeStream()
        let peerId = peer.peerId
        let task = Task<ControlSessionManager.RevocationOutcome, Never> {
            for await _ in go { break } // registered with the handler before it can emit anything
            return await sut.revokePeer(peerId)
        }
        revocation.set(task)
        opened.yield()
        let returned = await Self.finishes(withinMs: Self.revokeBoundMs) { _ = await task.value }
        XCTAssertTrue(returned)
        XCTAssertTrue(task.isCancelled, "the scenario needs the revocation to have been cancelled")

        let peerEnded = await HostileHosts.eventually { !peerLog.linkLosses.isEmpty }
        XCTAssertTrue(peerEnded)
        XCTAssertEqual(peerLog.linkLosses.first?.0, .bye, "the forgotten phone saw a bare close instead of its BYE")
        await other.shutdown()
        await sut.shutdown()
    }

    func testEndSessionAgainstAPhoneThatStopsReadingFinishesWithinTheByeDeadline() async throws {
        let stalled = try await stalledPeer()
        let sut = stalled.sut
        let started = DispatchTime.now().uptimeNanoseconds
        let returned = await Self.finishes(withinMs: Self.revokeBoundMs) { await sut.shutdown() }
        print("N2-IOS shutdown vs non-reading peer: returned after \((DispatchTime.now().uptimeNanoseconds - started) / 1_000_000)ms")
        XCTAssertTrue(returned, "shutdown() did not return within \(Self.revokeBoundMs) ms")
        let state = await sut.diagnostics.controlState
        XCTAssertEqual(state, .ended)
        let released = await stalled.releasePeer()
        XCTAssertTrue(released)
    }
}
