import Foundation
import RideLinkCore
import XCTest
@testable import RideLinkPlatform

/// SEC-012 at the transport seam (ADR-023 Amendment A8), over real loopback TCP with a real TLS 1.3
/// bulk connection. `chunk_count` alone lets a provider send up to 64 KiB − 1 more than `size_bytes`;
/// `ByteBudgetChunkSink` admits exactly `size_bytes`, and a refusal or a failed write ends `fetch` at
/// once instead of reading the rest of the file. The Kotlin mirror is the coordinator-level
/// `SharedLibraryResourceLimitsTest` plus `ByteBudgetChunkSink` in `network.transfer`.
final class TransferByteBudgetTests: XCTestCase {
    private func manager(_ identity: DeviceIdentity) -> TransferManager {
        TransferManager(channel: TestTlsSupport.channel(identity), monotonicNowUs: { Int64(DispatchTime.now().uptimeNanoseconds / 1000) })
    }

    private actor ArrayChunkSource: ChunkSource {
        private var pieces: [[UInt8]]
        init(_ pieces: [[UInt8]]) { self.pieces = pieces }
        func nextChunk() async -> [UInt8]? { pieces.isEmpty ? nil : pieces.removeFirst() }
    }

    private actor Writer: ChunkSink {
        private(set) var written: [[UInt8]] = []
        private let failAt: Int?
        init(failAt: Int? = nil) { self.failAt = failAt }

        func onChunk(index: Int64, bytes: [UInt8]) async throws {
            if let failAt, written.count == failAt { throw CocoaError(.fileWriteOutOfSpace) }
            written.append(bytes)
        }
    }

    private func transfer(
        chunks: [[UInt8]],
        declaredBytes: Int64,
        writer: Writer
    ) async throws -> BulkFetchOutcome {
        let alice = try TestTlsSupport.freshIdentity()
        let bob = try TestTlsSupport.freshIdentity()
        let server = manager(alice)
        let client = manager(bob)
        let port = try await server.ensureListening()
        let transferId = TransferId("01J9Z4M3RT8V2W5X7Y9Z1A3B5C")
        let token = await server.issueToken(transferId: transferId, generation: 1)
        let sink = ByteBudgetChunkSink(budget: TransferByteBudget(expectedBytes: declaredBytes), delegate: writer)
        async let served = server.serve(
            transferId: transferId, expectedPeerSpki: bob.identitySpkiSha256, currentGeneration: { 1 },
            expectedChunkCount: Int64(chunks.count), source: ArrayChunkSource(chunks))
        let outcome = await client.fetch(
            transferId: transferId, host: "127.0.0.1", port: port, token: token, expectedPeerSpki: alice.identitySpkiSha256,
            expectedChunkCount: Int64(chunks.count), sink: sink)
        _ = await served
        await server.close()
        await client.close()
        return outcome
    }

    func testExactlyTheDeclaredBytesAreAccepted() async throws {
        let writer = Writer()
        let outcome = try await transfer(chunks: [[UInt8](repeating: 1, count: 65_536), [UInt8](repeating: 2, count: 10)],
                                         declaredBytes: 65_546, writer: writer)
        XCTAssertEqual(outcome, .ok)
        let written = await writer.written
        XCTAssertEqual(written.map(\.count), [65_536, 10])
    }

    func testAChunkPastTheDeclaredSizeIsRefusedBeforeItIsWritten() async throws {
        let writer = Writer()
        // chunk_count 2 is consistent with 65 546 declared bytes, but the provider fills the last chunk.
        let outcome = try await transfer(chunks: [[UInt8](repeating: 1, count: 65_536), [UInt8](repeating: 2, count: 65_536)],
                                         declaredBytes: 65_546, writer: writer)
        XCTAssertEqual(outcome, .protocolError)
        let written = await writer.written
        XCTAssertEqual(written.map(\.count), [65_536], "the over-long chunk never reached the writer")
    }

    func testAFailedWriteEndsTheTransferAtOnceAsAnIOError() async throws {
        let writer = Writer(failAt: 1) // the disk fills on the second chunk
        let chunks = (0..<4).map { [UInt8](repeating: UInt8($0), count: 65_536) }
        let outcome = try await transfer(chunks: chunks, declaredBytes: 4 * 65_536, writer: writer)
        XCTAssertEqual(outcome, .ioError, "a write failure used to be swallowed and the rest of the file read anyway")
        let written = await writer.written
        XCTAssertEqual(written.count, 1, "nothing after the failed write was handed on")
    }
}
