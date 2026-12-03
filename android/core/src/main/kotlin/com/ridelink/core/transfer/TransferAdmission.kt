package com.ridelink.core.transfer

import com.ridelink.core.protocol.TransferBounds

/**
 * SEC-012 — whether a `TRANSFER_OFFER` this phone asked for may be written to disk at all (PROTOCOL
 * §8.2, ADR-023 Amendment A8). Pure and mirrored (`RideLinkCore.TransferAdmission`), pinned by
 * `protocol/vectors/transfer-admission/`.
 *
 * Decided after the offer arrives and **before** the `.part` file is opened, in this order — each
 * refusal is a different fact and is reported as one:
 *
 * 1. [Decision.OUT_OF_RANGE] — the offered size is outside PROTOCOL §8.2's `0 …
 *    [TransferBounds.MAX_TRANSFER_SIZE_BYTES]` (2 GiB). The codec already refuses this; checked again
 *    because this is the decision that authorises disk.
 * 2. [Decision.NOT_IN_MANIFEST] — the requested `content_hash` is not in the peer's current synced
 *    manifest, so there is no size this phone ever agreed to receive.
 * 3. [Decision.SIZE_MISMATCH] — the offer's `size_bytes` differs from the manifest entry's. The
 *    manifest is what the user browsed; a provider may not substitute a larger file at offer time.
 * 4. [Decision.STORAGE_UNKNOWN] — free space could not be read. Fails closed.
 * 5. [Decision.INSUFFICIENT_STORAGE] — fewer than `size + reserve` bytes are free. The reserve
 *    ([STORAGE_RESERVE_BYTES], 256 MiB) keeps the phone usable and leaves room for the database, the
 *    whole-file re-hash and the OS (product decision recorded in ADR-023 Amendment A8).
 *
 * **Concurrent transfers.** One download runs at a time — `BulkOperationGate` holds the one bulk slot
 * for the session — and a promoted file is renamed on the same filesystem, so the `.part` is the only
 * temporary storage a transfer ever holds; nothing else needs reserving. A disk that fills during the
 * transfer is caught by the write itself, and the bytes actually received are bounded by
 * [TransferByteBudget].
 */
object TransferAdmission {
    const val STORAGE_RESERVE_BYTES = 268_435_456L // 256 MiB

    enum class Decision {
        ADMIT,
        OUT_OF_RANGE,
        NOT_IN_MANIFEST,
        SIZE_MISMATCH,
        STORAGE_UNKNOWN,
        INSUFFICIENT_STORAGE,
    }

    @Suppress("ReturnCount") // one early return per refusal, in the documented order
    fun decide(
        offeredSizeBytes: Long,
        manifestSizeBytes: Long?,
        availableBytes: Long?,
        reserveBytes: Long = STORAGE_RESERVE_BYTES,
        maxTransferBytes: Long = TransferBounds.MAX_TRANSFER_SIZE_BYTES,
    ): Decision {
        if (offeredSizeBytes < 0 || offeredSizeBytes > maxTransferBytes) return Decision.OUT_OF_RANGE
        if (manifestSizeBytes == null) return Decision.NOT_IN_MANIFEST
        if (offeredSizeBytes != manifestSizeBytes) return Decision.SIZE_MISMATCH
        if (availableBytes == null || availableBytes < 0) return Decision.STORAGE_UNKNOWN
        if (availableBytes - reserveBytes < offeredSizeBytes) return Decision.INSUFFICIENT_STORAGE
        return Decision.ADMIT
    }

    /** How a refusal reads in the existing transfer state (no new error vocabulary). */
    fun errorFor(decision: Decision): TransferError? =
        when (decision) {
            Decision.ADMIT -> null
            Decision.OUT_OF_RANGE -> TransferError.INVALID_REQUEST
            Decision.NOT_IN_MANIFEST -> TransferError.NOT_FOUND
            Decision.SIZE_MISMATCH -> TransferError.SIZE_MISMATCH
            Decision.STORAGE_UNKNOWN -> TransferError.IO_ERROR
            Decision.INSUFFICIENT_STORAGE -> TransferError.DISK_FULL
        }
}

/**
 * SEC-012 — the bytes one admitted transfer may actually write, enforced chunk by chunk **before** a
 * chunk reaches the `.part` file (PROTOCOL §8.2, ADR-023 Amendment A8). `chunk_count` alone allows up
 * to 64 KiB − 1 more than `size_bytes`; this allows exactly `size_bytes`. Pinned by
 * `protocol/vectors/transfer-admission/`.
 *
 * Not thread-safe by itself: one transfer's chunks arrive in order on one reader.
 */
class TransferByteBudget(
    val expectedBytes: Long,
) {
    var receivedBytes: Long = 0
        private set

    /** True and counted if [chunkBytes] still fits; false — and nothing counted — if it would overrun. */
    fun admit(chunkBytes: Int): Boolean {
        if (chunkBytes < 0 || chunkBytes > expectedBytes - receivedBytes) return false
        receivedBytes += chunkBytes
        return true
    }

    /** Exactly the declared size has been received. */
    val isComplete: Boolean get() = receivedBytes == expectedBytes
}
