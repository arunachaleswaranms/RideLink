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

    /// Deadline D. Connection #1 fails at once and is freed. D/2 later #2 arrives — on the same
    /// listener — and its handshake legitimately takes 0.8·D, inside its own deadline. #1's deadline
    /// fires at D, while #2 is still handshaking. Before the fix #2 was cancelled in most rounds,
    /// because it was usually allocated at #1's address and so shared #1's key.
    func testAFailedConnectionsDeadlineNeverCancelsTheNextConnectionsHandshake() async throws {
        let deadlineMs: Int64 = 400
        let rounds = 12
        var lost = 0
        for _ in 0 ..< rounds {
            let calls = Counter()
            let listener = try await ControlListener.bind(
                parameters: .tcp,
                handshakeDeadlineMs: deadlineMs,
                handoffDeadlineMs: 5_000,
                onAccepted: { _ in
                    if calls.next() == 1 { throw ControlTransportError.notReady } // #1 fails at once
                    try await Task.sleep(nanoseconds: UInt64(deadlineMs) * 800_000) // #2: 0.8·D
                }
            )
            let first = try HostileHosts.silentTcp(port: listener.localPort)
            try await Task.sleep(nanoseconds: UInt64(deadlineMs) * 500_000)
            let second = try HostileHosts.silentTcp(port: listener.localPort)
            let accepted = try? await listener.accept(timeoutMs: Int(deadlineMs) * 3)
            if accepted == nil { lost += 1 }
            accepted?.close()
            listener.close()
            close(first)
            close(second)
        }
        XCTAssertEqual(lost, 0, "a handshake inside its own deadline was cancelled by an earlier connection's deadline in \(lost)/\(rounds) rounds")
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
