import Foundation

/// SEC-012 — whether a `TRANSFER_OFFER` this phone asked for may be written to disk at all (PROTOCOL
/// §8.2, ADR-023 Amendment A8). Pure and mirrored (Android's `com.ridelink.core.transfer
/// .TransferAdmission`), pinned by `protocol/vectors/transfer-admission/`.
///
/// Decided after the offer arrives and **before** the `.part` file is opened, in this order:
/// `outOfRange` (outside `0…TransferBounds.maxTransferSizeBytes`), `notInManifest` (no size this phone
/// ever agreed to receive), `sizeMismatch` (the offer differs from the manifest entry the user browsed),
/// `storageUnknown` (free space unreadable — fails closed), `insufficientStorage` (fewer than
/// `size + storageReserveBytes` free; the 256 MiB reserve is the product decision in ADR-023 Amendment
/// A8).
///
/// One download runs at a time (`BulkOperationGate`) and a promoted file is moved on the same
/// filesystem, so the `.part` is the only temporary storage a transfer holds. A disk that fills during
/// the transfer is caught by the throwing write; the bytes actually received are bounded by
/// `TransferByteBudget`.
public enum TransferAdmission {
    public static let storageReserveBytes: Int64 = 268_435_456 // 256 MiB

    public enum Decision: String, Sendable, Equatable, CaseIterable {
        case admit = "ADMIT"
        case outOfRange = "OUT_OF_RANGE"
        case notInManifest = "NOT_IN_MANIFEST"
        case sizeMismatch = "SIZE_MISMATCH"
        case storageUnknown = "STORAGE_UNKNOWN"
        case insufficientStorage = "INSUFFICIENT_STORAGE"
    }

    public static func decide(
        offeredSizeBytes: Int64,
        manifestSizeBytes: Int64?,
        availableBytes: Int64?,
        reserveBytes: Int64 = storageReserveBytes,
        maxTransferBytes: Int64 = TransferBounds.maxTransferSizeBytes
    ) -> Decision {
        if offeredSizeBytes < 0 || offeredSizeBytes > maxTransferBytes { return .outOfRange }
        guard let manifestSizeBytes else { return .notInManifest }
        if offeredSizeBytes != manifestSizeBytes { return .sizeMismatch }
        guard let availableBytes, availableBytes >= 0 else { return .storageUnknown }
        if availableBytes - reserveBytes < offeredSizeBytes { return .insufficientStorage }
        return .admit
    }

    /// How a refusal reads in the existing transfer state (no new error vocabulary).
    public static func error(for decision: Decision) -> TransferError? {
        switch decision {
        case .admit: return nil
        case .outOfRange: return .invalidRequest
        case .notInManifest: return .notFound
        case .sizeMismatch: return .sizeMismatch
        case .storageUnknown: return .ioError
        case .insufficientStorage: return .diskFull
        }
    }
}

/// SEC-012 — the bytes one admitted transfer may actually write, enforced chunk by chunk **before** a
/// chunk reaches the `.part` file. `chunk_count` alone allows up to 64 KiB − 1 more than `size_bytes`;
/// this allows exactly `size_bytes`. Mirrors Android's `TransferByteBudget`; pinned by
/// `protocol/vectors/transfer-admission/`.
///
/// A reference type guarded by a lock, because the sink that owns it is called from the transport's
/// actor while the coordinator may read `receivedBytes` for progress.
public final class TransferByteBudget: @unchecked Sendable {
    public let expectedBytes: Int64
    private let lock = NSLock()
    private var received: Int64 = 0

    public init(expectedBytes: Int64) {
        self.expectedBytes = expectedBytes
    }

    public var receivedBytes: Int64 {
        lock.lock(); defer { lock.unlock() }
        return received
    }

    /// True and counted if `chunkBytes` still fits; false — and nothing counted — if it would overrun.
    public func admit(_ chunkBytes: Int) -> Bool {
        lock.lock(); defer { lock.unlock() }
        let size = Int64(chunkBytes)
        guard size >= 0, size <= expectedBytes - received else { return false }
        received += size
        return true
    }

    /// Exactly the declared size has been received.
    public var isComplete: Bool {
        lock.lock(); defer { lock.unlock() }
        return received == expectedBytes
    }
}
