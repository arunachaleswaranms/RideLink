import Darwin
import Foundation
import RideLinkCore
import XCTest
@testable import RideLinkPlatform

/// SEC-005 (ADR-030 §5, ADR-023 Amendment A7): a provider's `serve` accepted **exactly one** bulk
/// connection, so whatever reached the listener first decided the transfer — bytes that are not
/// TLS, a certificate that is not the peer's, or a stale connection from the peer with the wrong
/// token each ended a legitimate transfer. Now the listener keeps accepting until the authorised
/// connection arrives or the token's own deadline passes, and SPKI, the single-use token and the
/// chunk checks are exactly as strict as before. Mirrors Android's `BulkTransferInterruptionTest`.
final class BulkTransferInterruptionTests: XCTestCase {
    private actor OneChunk: ChunkSource {
        private var sent = false
        private let bytes: [UInt8]
        init(_ bytes: [UInt8]) { self.bytes = bytes }
        func nextChunk() async -> [UInt8]? {
            guard !sent else { return nil }
            sent = true
            return bytes
        }
    }

    private actor Sink: ChunkSink {
        private(set) var received: [[UInt8]] = []
        func onChunk(index: Int64, bytes: [UInt8]) async { received.append(bytes) }
    }

    private func manager(_ identity: DeviceIdentity, acceptDeadlineMs: Int64 = 20_000) -> TransferManager {
        TransferManager(
            channel: TestTlsSupport.channel(identity),
            monotonicNowUs: { Int64(DispatchTime.now().uptimeNanoseconds / 1000) },
            acceptDeadlineMs: acceptDeadlineMs,
            tokenReadDeadlineMs: 1_000)
    }

    /// Serves one 64-byte chunk to bob after `interference` has had its go at the listener.
    private func assertServesBobDespite(
        _ interference: @Sendable (_ port: UInt16, _ token: String, _ transferId: TransferId) async throws -> Void
    ) async throws {
        let alice = try TestTlsSupport.freshIdentity()
        let bob = try TestTlsSupport.freshIdentity()
        let server = manager(alice)
        let client = manager(bob)
        let port = try await server.ensureListening()
        let transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6A")
        let token = await server.issueToken(transferId: transferId, generation: 1)
        let payload = (0 ..< 64).map { UInt8($0) }

        async let serving = server.serve(
            transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
            expectedChunkCount: 1, source: OneChunk(payload))
        try await interference(port, token, transferId)
        let sink = Sink()
        let fetched = await client.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: token,
            expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: sink)
        let served = await serving
        XCTAssertEqual(fetched, .ok, "the authorised transfer did not survive the interference")
        XCTAssertEqual(served, .ok)
        let received = await sink.received
        XCTAssertEqual(received, [payload])
        await server.close()
        await client.close()
    }

    func testAConnectionThatIsNotTlsAtAllDoesNotEndAPendingTransfer() async throws {
        try await assertServesBobDespite { port, _, _ in
            let fd = socket(AF_INET, SOCK_STREAM, 0)
            var address = sockaddr_in()
            address.sin_family = sa_family_t(AF_INET)
            address.sin_port = port.bigEndian
            address.sin_addr.s_addr = inet_addr("127.0.0.1")
            _ = withUnsafePointer(to: &address) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size)) }
            }
            let junk = Array("GET / HTTP/1.1\r\n\r\n".utf8)
            _ = junk.withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
            _ = HostileHosts.closedByPeerWithin(fd, boundMs: 3_000)
            close(fd)
        }
    }

    func testAConnectionWithSomebodyElsesCertificateDoesNotEndAPendingTransfer() async throws {
        let mallory = try TestTlsSupport.freshIdentity()
        try await assertServesBobDespite { port, token, transferId in
            let intruder = TransferManager(channel: TestTlsSupport.channel(mallory), monotonicNowUs: { 0 })
            let outcome = await intruder.fetch(
                transferId: transferId, host: "127.0.0.1", port: port, token: token,
                expectedPeerSpki: mallory.identitySpkiSha256, expectedChunkCount: 1, sink: Sink())
            XCTAssertNotEqual(outcome, .ok, "mallory must never be served")
            await intruder.close()
        }
    }

    func testAWrongTokenFromTheRightPeerDoesNotEndTheTransferAndTheRealTokenStaysSingleUse() async throws {
        let alice = try TestTlsSupport.freshIdentity()
        let bob = try TestTlsSupport.freshIdentity()
        let server = manager(alice)
        let client = manager(bob)
        let port = try await server.ensureListening()
        let transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6B")
        let token = await server.issueToken(transferId: transferId, generation: 1)

        async let serving = server.serve(
            transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
            expectedChunkCount: 1, source: OneChunk([1, 2, 3]))
        let stale = await client.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: String(repeating: "cd", count: 32),
            expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: Sink())
        XCTAssertNotEqual(stale, .ok)
        let real = await client.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: token,
            expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: Sink())
        XCTAssertEqual(real, .ok)
        let served = await serving
        XCTAssertEqual(served, .ok)

        // Consumed: a second serve for the same transfer can no longer authorise anything.
        async let again = server.serve(
            transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
            expectedChunkCount: 1, source: OneChunk([1, 2, 3]))
        let replay = await client.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: token,
            expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: Sink())
        XCTAssertNotEqual(replay, .ok, "a consumed token authorised a second transfer")
        let secondServe = await again
        XCTAssertEqual(secondServe, .notAuthorized)
        await server.close()
        await client.close()
    }

    func testAConnectionThatPassesSpkiAndNeverPresentsATokenCannotHoldTheTransfer() async throws {
        let bobForStale = try TestTlsSupport.freshIdentity()
        _ = bobForStale
        let alice = try TestTlsSupport.freshIdentity()
        let bob = try TestTlsSupport.freshIdentity()
        let server = manager(alice)
        let client = manager(bob)
        let port = try await server.ensureListening()
        let transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6D")
        let token = await server.issueToken(transferId: transferId, generation: 1)

        async let serving = server.serve(
            transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
            expectedChunkCount: 1, source: OneChunk([9]))
        // bob's identity, so SPKI passes — and then nothing: a stale connection that never speaks.
        let silent = try await TestTlsSupport.channel(bob).connect(host: "127.0.0.1", port: port)
        try await Task.sleep(nanoseconds: 1_500_000_000)
        let fetched = await client.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: token,
            expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: Sink())
        silent.close()
        let served = await serving
        XCTAssertEqual(fetched, .ok, "a silent connection held the transfer")
        XCTAssertEqual(served, .ok)
        await server.close()
        await client.close()
    }

    func testServeStillEndsAtItsDeadlineWhenOnlyBadConnectionsArrive() async throws {
        let alice = try TestTlsSupport.freshIdentity()
        let bob = try TestTlsSupport.freshIdentity()
        let mallory = try TestTlsSupport.freshIdentity()
        let server = manager(alice, acceptDeadlineMs: 1_500)
        let intruder = manager(mallory)
        let port = try await server.ensureListening()
        let transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B6C")
        let token = await server.issueToken(transferId: transferId, generation: 1)

        let started = DispatchTime.now().uptimeNanoseconds
        async let serving = server.serve(
            transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
            expectedChunkCount: 1, source: OneChunk([7]))
        _ = await intruder.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: token,
            expectedPeerSpki: alice.identitySpkiSha256, expectedChunkCount: 1, sink: Sink())
        let outcome = await serving
        let elapsedMs = Int((DispatchTime.now().uptimeNanoseconds - started) / 1_000_000)
        XCTAssertNotEqual(outcome, .ok)
        XCTAssertLessThan(elapsedMs, 10_000)
        await server.close()
        await intruder.close()
    }
}
