import Darwin
import Foundation
import Network
import RideLinkCore
import XCTest
@testable import RideLinkPlatform

/// Phase 4A N1 (ADR-030 Amendment A3; SEC-004, SEC-005): a connection's handshake deadline and its
/// handshake completion belong to **that** connection and to nothing else.
///
/// `ControlListener` used to key both by `ObjectIdentifier(connection)`. Swift guarantees an
/// `ObjectIdentifier` is unique only while its object is alive, and the allocator hands a freed
/// connection's address to the very next one — so a connection that failed fast left a deadline
/// behind that cancelled whichever later connection happened to be allocated at the same address,
/// mid-handshake. Every case here admits connections **one after another on one listener**, which is
/// the shape no test had before, and the last two run it through both production users of the type:
/// the control listener and the bulk-transfer listener.
final class ListenerConnectionIdentityTests: XCTestCase {
    private final class Counter: @unchecked Sendable {
        private let lock = NSLock()
        private var value = 0
        func next() -> Int { lock.lock(); defer { lock.unlock() }; value += 1; return value }
        var count: Int { lock.lock(); defer { lock.unlock() }; return value }
    }

    /// A host on `::1` that opens TCP connections whose TLS handshake fails at once (garbage where a
    /// ClientHello belongs, then a reset), as fast as it can, until stopped. `stop()` returns only once
    /// the thread has exited and closed its last socket, so nothing it owns outlives the test.
    private final class Churner: @unchecked Sendable {
        private let lock = NSLock()
        private var stopped = false
        private var opened = 0
        private let exited = DispatchSemaphore(value: 0)

        init(port: UInt16) {
            Thread { [self] in
                defer { exited.signal() }
                while !isStopped {
                    if let fd = try? HostileHosts.silentTcp(port: port) {
                        var linger = Darwin.linger(l_onoff: 1, l_linger: 0)
                        setsockopt(fd, SOL_SOCKET, SO_LINGER, &linger, socklen_t(MemoryLayout<Darwin.linger>.size))
                        let garbage = [UInt8](repeating: 0x47, count: 64) // not a TLS record
                        _ = garbage.withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
                        usleep(2_000)
                        close(fd) // a reset: this connection's handshake fails at once
                        lock.lock(); opened += 1; lock.unlock()
                    }
                    usleep(3_000)
                }
            }.start()
        }

        private var isStopped: Bool { lock.lock(); defer { lock.unlock() }; return stopped }
        var connectionsOpened: Int { lock.lock(); defer { lock.unlock() }; return opened }

        func stop() {
            lock.lock(); stopped = true; lock.unlock()
            exited.wait()
        }
    }

    // MARK: - the listener itself, deterministically

    /// A barrier a handshake waits on until the test opens it.
    private final class Gate: @unchecked Sendable {
        private let lock = NSLock()
        private var isOpen = false
        private var waiters: [CheckedContinuation<Void, Never>] = []

        func wait() async {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                lock.lock()
                if isOpen {
                    lock.unlock()
                    continuation.resume()
                    return
                }
                waiters.append(continuation)
                lock.unlock()
            }
        }

        func open() {
            lock.lock()
            isOpen = true
            let released = waiters
            waiters = []
            lock.unlock()
            released.forEach { $0.resume() }
        }
    }

    private static func deadlineFired(for id: UInt64, in ends: [ControlListener.HandshakeEndForTesting]) -> Bool {
        ends.contains { if case .deadline(armedFor: id, _) = $0 { return true } else { return false } }
    }

    /// Deadline D. Connection #1 fails at once and is freed. D/2 later #2 arrives — on the same listener — and
    /// its handshake is **held at a barrier** until #1's deadline has been observed to fire (the listener's
    /// own record, not a sleep), then released. Before the fix (ADR-030 Amendment A3) #1's deadline cancelled
    /// #2 in most rounds, because #2 was usually allocated at #1's address and so shared #1's key.
    ///
    /// STATUS §4 problem 176: this case used to give #2 a handshake of 0.8·D and so 80 ms to spare, and on
    /// CI's runner it lost #2 in 2 of 12 rounds without saying how. Each round now says: #2 completed, was
    /// ended by **#1's** deadline (the defect: always a failure), by its **own** deadline (a slow runner:
    /// legitimate, reported, and allowed in at most half the rounds), or failed in transport (a failure).
    func testAFailedConnectionsDeadlineNeverCancelsTheNextConnectionsHandshake() async throws {
        let deadlineMs: Int64 = 400
        let rounds = 12
        var completed = 0, ownDeadline = 0
        var stale: [String] = [], transport: [String] = [], unsettled: [String] = []
        for round in 0 ..< rounds {
            let calls = Counter()
            let gate = Gate()
            let listener = try await ControlListener.bind(
                parameters: .tcp,
                handshakeDeadlineMs: deadlineMs,
                handoffDeadlineMs: 5_000,
                onAccepted: { _ in
                    if calls.next() == 1 { throw ControlTransportError.notReady } // #1 fails at once
                    await gate.wait() // #2: until #1's deadline has fired
                }
            )
            listener.recordHandshakeEndsForTesting()
            let first = try HostileHosts.silentTcp(port: listener.localPort)
            let firstFailed = await HostileHosts.eventually { listener.handshakeEndsForTesting.contains(.failed(0)) }
            try await Task.sleep(nanoseconds: UInt64(deadlineMs) * 500_000)
            let second = try HostileHosts.silentTcp(port: listener.localPort)
            let firstDeadlineFired = await HostileHosts.eventually(boundMs: Int(deadlineMs) * 3) {
                Self.deadlineFired(for: 0, in: listener.handshakeEndsForTesting)
            }
            gate.open()
            let accepted = try? await listener.accept(timeoutMs: Int(deadlineMs) * 3)
            let ends = listener.handshakeEndsForTesting
            accepted?.close()
            listener.close()
            close(first)
            close(second)

            let line = "round \(round): \(ends)"
            guard firstFailed, firstDeadlineFired else {
                unsettled.append(line)
                continue
            }
            if ends.contains(where: { if case .deadline(let armedFor, ended: 1) = $0 { return armedFor != 1 } else { return false } }) {
                stale.append(line)
            } else if ends.contains(.deadline(armedFor: 1, ended: 1)) {
                ownDeadline += 1
            } else if ends.contains(.failed(1)) {
                transport.append(line)
            } else if ends.contains(.completed(1)), accepted != nil {
                completed += 1
            } else {
                unsettled.append(line)
            }
        }
        print("P176-IOS stale-deadline rounds: \(rounds) — completed \(completed), own deadline \(ownDeadline), "
            + "stale \(stale.count), transport \(transport.count), unsettled \(unsettled.count)")
        XCTAssertEqual(stale, [], "an earlier connection's deadline ended the next connection's handshake")
        XCTAssertEqual(transport, [], "the held handshake failed in transport, not by any deadline")
        XCTAssertEqual(unsettled, [], "a round ended without a classified outcome")
        XCTAssertGreaterThanOrEqual(completed, rounds / 2, "too few conclusive rounds: \(ownDeadline) of \(rounds) hit their own deadline")
    }

    /// The legitimate half of the same rule: a handshake that never finishes is ended by **its own** deadline,
    /// exactly once, nothing is handed to `accept()`, and its completion afterwards is late and hands nothing.
    func testAHandshakeThatNeverFinishesIsEndedByItsOwnDeadlineAndNothingIsHandedOver() async throws {
        let deadlineMs: Int64 = 300
        let gate = Gate()
        let listener = try await ControlListener.bind(
            parameters: .tcp, handshakeDeadlineMs: deadlineMs, handoffDeadlineMs: 5_000,
            onAccepted: { _ in await gate.wait() })
        listener.recordHandshakeEndsForTesting()
        let socket = try HostileHosts.silentTcp(port: listener.localPort)
        defer {
            gate.open()
            listener.close()
            close(socket)
        }
        let handedOver = try? await listener.accept(timeoutMs: Int(deadlineMs) * 3)
        XCTAssertNil(handedOver, "a handshake that never finished reached accept()")
        XCTAssertEqual(listener.handshakeEndsForTesting, [.deadline(armedFor: 0, ended: 0)])
        XCTAssertEqual(listener.failedHandshakesForTesting, 1)
        gate.open()
        let late = await HostileHosts.eventually { listener.handshakeEndsForTesting.contains(.late(0)) }
        XCTAssertTrue(late, "the completion after the deadline was not recorded as late")
        let afterLate = try? await listener.accept(timeoutMs: 100)
        XCTAssertNil(afterLate, "a late completion handed a connection over")
    }

    /// The same listener after a connection whose handshake **outlived** its deadline and then
    /// succeeded: the late success belongs to the connection the deadline already closed, so it hands
    /// nothing to `accept()` — and in particular never hands over a later connection that has not
    /// finished its own handshake. (With the old key this needed the later connection to be allocated
    /// between the late completion's hop and its run on the listener queue — a scheduling race this
    /// test cannot force; it pins the outcome, the deterministic case above pins the mechanism.)
    func testALateHandshakeCompletionOfAnExpiredConnectionHandsNothingOver() async throws {
        let deadlineMs: Int64 = 300
        let calls = Counter()
        let listener = try await ControlListener.bind(
            parameters: .tcp,
            handshakeDeadlineMs: deadlineMs,
            handoffDeadlineMs: 5_000,
            onAccepted: { _ in
                if calls.next() == 1 {
                    // #1 outlives its deadline, then "succeeds" — too late to count.
                    try await Task.sleep(nanoseconds: UInt64(deadlineMs) * 1_500_000)
                    return
                }
                try await Task.sleep(nanoseconds: 10_000_000_000) // #2 never finishes inside this test
            }
        )
        defer { listener.close() }
        let first = try HostileHosts.silentTcp(port: listener.localPort)
        defer { close(first) }
        try await Task.sleep(nanoseconds: UInt64(deadlineMs) * 1_200_000) // #1's deadline has fired
        let second = try HostileHosts.silentTcp(port: listener.localPort)
        defer { close(second) }
        // Until 1.7·D: past #1's late "success" at 1.5·D, before #2's own deadline at 2.2·D.
        let handedOver = try? await listener.accept(timeoutMs: Int(deadlineMs) / 2)
        handedOver?.close()
        XCTAssertNil(handedOver, "a connection was handed to accept() before its own handshake finished")
        XCTAssertEqual(listener.failedHandshakesForTesting, 1, "only #1 has failed so far, and exactly once")
    }

    // MARK: - both production users of the listener, over real TLS 1.3

    /// The control listener (`TlsControlChannel.bind`) with a short handshake deadline, while a host on
    /// `::1` churns connections that fail their handshake at once. Every connection the real peer
    /// completes must reach `accept()`.
    func testTheControlListenerNeverLosesARealPeerToAStrangersFailedHandshakes() async throws {
        let server = try TestTlsSupport.freshIdentity()
        let client = try TestTlsSupport.freshIdentity()
        let deadlineMs: Int64 = 600
        let listener = try await TlsControlChannel(identity: server, handshakeDeadlineMs: deadlineMs, handoffDeadlineMs: 5_000).bind()
        let accepted = Counter()
        let acceptLoop = Task {
            while let connection = try? await listener.accept() {
                _ = accepted.next()
                connection.close()
            }
        }
        let churner = Churner(port: listener.localPort)
        try await Task.sleep(nanoseconds: UInt64(deadlineMs + 300) * 1_000_000) // stale deadlines are now firing
        let attempts = 20
        var connected = 0
        for _ in 0 ..< attempts {
            if let connection = try? await TestTlsSupport.channel(client).connect(host: HostileHosts.peerHost, port: listener.localPort) {
                connected += 1
                try await Task.sleep(nanoseconds: 100_000_000) // the server side hands off
                connection.close()
            }
        }
        try await Task.sleep(nanoseconds: 300_000_000)
        churner.stop()
        listener.close()
        await acceptLoop.value
        XCTAssertGreaterThan(churner.connectionsOpened, 0, "the stranger never reached the listener")
        XCTAssertEqual(connected, attempts, "the real peer's own TLS handshake failed")
        XCTAssertEqual(accepted.count, attempts, "real-peer handshakes were lost to a stranger's failed ones")
    }

    /// The bulk-transfer listener (`TransferManager`, the same `ControlListener` type) serving one real
    /// transfer after another while the same stranger churns its port.
    func testTheBulkListenerNeverLosesARealTransferToAStrangersFailedHandshakes() async throws {
        let alice = try TestTlsSupport.freshIdentity()
        let bob = try TestTlsSupport.freshIdentity()
        let deadlineMs: Int64 = 600
        let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }
        let server = TransferManager(
            channel: TlsControlChannel(identity: alice, handshakeDeadlineMs: deadlineMs, handoffDeadlineMs: 5_000),
            monotonicNowUs: monotonic)
        let client = TransferManager(channel: TestTlsSupport.channel(bob), monotonicNowUs: monotonic)
        let port = try await server.ensureListening()
        let churner = Churner(port: port)
        try await Task.sleep(nanoseconds: UInt64(deadlineMs + 300) * 1_000_000)
        let attempts = 12
        var outcomes: [BulkFetchOutcome] = []
        for index in 0 ..< attempts {
            try await Task.sleep(nanoseconds: 100_000_000) // spread over the churn, as a real session's transfers are
            let transferId = TransferId(String(format: "01J9Z4M3RT8V2W5X7Y9Z1A3B%02d", index))
            let token = await server.issueToken(transferId: transferId, generation: 1)
            async let served = server.serve(
                transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
                expectedChunkCount: 1, source: OneChunk([UInt8](repeating: UInt8(index), count: 1_024)))
            let outcome = await client.fetch(
                transferId: transferId, host: HostileHosts.peerHost, port: port, token: token,
                expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: Discard())
            outcomes.append(outcome)
            // A lost connection leaves `serve` parked in its bounded accept; end it now so a
            // regression fails in seconds rather than after one 30 s token lifetime per loss.
            if outcome != .ok { await server.cancelActive(transferId: transferId) }
            _ = await served
        }
        churner.stop()
        await server.close()
        await client.close()
        XCTAssertGreaterThan(churner.connectionsOpened, 0, "the stranger never reached the bulk listener")
        XCTAssertEqual(outcomes, Array(repeating: .ok, count: attempts), "a real transfer was lost to a stranger's failed handshake")
    }

    private actor OneChunk: ChunkSource {
        private var chunk: [UInt8]?
        init(_ chunk: [UInt8]) { self.chunk = chunk }
        func nextChunk() async -> [UInt8]? { defer { chunk = nil }; return chunk }
    }

    private struct Discard: ChunkSink {
        func onChunk(index: Int64, bytes: [UInt8]) async throws {}
    }
}
