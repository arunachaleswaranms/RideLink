import Foundation
import RideLinkCore

/// Supplies chunk bytes to send, in order, starting at index 0. Returns nil when exhausted.
///
/// A disk-backed implementation (reading a real file's chunks) is the data-layer stage's job, not
/// this one — this protocol is the seam, mirroring Android's `fun interface ChunkSource`.
public protocol ChunkSource: Sendable {
    func nextChunk() async -> [UInt8]?
}

/// Consumes chunk bytes as they arrive, in order. Hashing/disk-writing is the caller's concern —
/// mirrors Android's `fun interface ChunkSink`.
///
/// A sink may refuse a chunk by throwing `ChunkRefused` — `TransferManager.fetch` then ends the transfer
/// as `.protocolError` — and any other thrown error (a failed write, a full disk) ends it as
/// `.ioError`. Either way no further chunk is read (SEC-012). A sink that never throws still conforms.
public protocol ChunkSink: Sendable {
    func onChunk(index: Int64, bytes: [UInt8]) async throws
}

/// A sink's refusal of a chunk the provider was not entitled to send (SEC-012). Not an I/O failure.
public struct ChunkRefused: Error, Sendable, Equatable {
    public let index: Int64
    public init(index: Int64) { self.index = index }
}

/// SEC-012 (ADR-023 Amendment A8): admits a chunk to `delegate` only while the running total stays
/// within the offer's `size_bytes`, so a provider can never make this phone write more than it agreed
/// to receive. The refused chunk never reaches `delegate` — and so never reaches disk. Mirrors
/// Android's `ByteBudgetChunkSink`.
public struct ByteBudgetChunkSink: ChunkSink {
    private let budget: TransferByteBudget
    private let delegate: any ChunkSink

    public init(budget: TransferByteBudget, delegate: any ChunkSink) {
        self.budget = budget
        self.delegate = delegate
    }

    public func onChunk(index: Int64, bytes: [UInt8]) async throws {
        guard budget.admit(bytes.count) else { throw ChunkRefused(index: index) }
        try await delegate.onChunk(index: index, bytes: bytes)
    }
}

public enum BulkServeOutcome: Sendable, Equatable {
    case ok
    case notAuthorized
    case connectionLost
    case ioError
}

public enum BulkFetchOutcome: Sendable, Equatable {
    case ok
    case notAuthorized
    case connectionLost
    case ioError
    case protocolError
}

/// ADR-023 Amendment A5 — the one failure `TransferManager` raises itself, rather than passing a
/// transport error through. `listenerLifetimeEnded` means a `bind()` completed into a listener
/// lifetime that had already been torn down (`close()`, or a cancelled pending accept), so its
/// result was closed rather than published: the caller must treat the transfer as unservable, not
/// retry into a dead session.
public enum BulkTransportError: Error, Sendable, Equatable {
    case listenerLifetimeEnded
}
