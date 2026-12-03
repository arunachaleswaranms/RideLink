package com.ridelink.core.manifest

import com.ridelink.core.model.ContentHash
import com.ridelink.core.model.ManifestId

/** PROTOCOL §8.1 `MANIFEST_BEGIN.kind`. */
enum class ManifestKind {
    FULL,
    DELTA,
    ;

    val wire: String get() = name.lowercase()

    companion object {
        fun parse(value: String): ManifestKind? = entries.firstOrNull { it.wire == value }
    }
}

/** PROTOCOL §8.1's receiver-side error codes — the ways an open synchronisation fails. */
enum class ManifestSyncError {
    SEQUENCE_ERROR,
    DIGEST_MISMATCH,
    INCOMPLETE,

    /**
     * SEC-012 (PROTOCOL §8.1 rule 11): the synchronisation announced, or tried to stage, more than
     * [ManifestStagingLimits] allows. **Local only** — never sent on the wire; the previous catalogue
     * stays in force exactly as for any other abort.
     */
    RESOURCE_LIMIT,
}

/**
 * SEC-012 — the bounds one incoming manifest synchronisation is staged under (PROTOCOL §8.1 rule 11,
 * ADR-013 Amendment A1). Pinned by `protocol/vectors/manifest-paging-errors/`.
 *
 * [maxItems] bounds `total_entries + total_removed` as announced in `MANIFEST_BEGIN` and, through rule
 * 11's incremental count, everything that can ever be staged. [maxStagedBytes] bounds the staged
 * metadata measured by [stagedCost] — so a peer that announces few entries but fills each with the
 * largest strings a frame allows is bounded too. The defaults are the product decision recorded in
 * ADR-013 Amendment A1: ten times the documented 5 000-track library, and 32 MiB, which a typical
 * ~400-byte entry reaches only past 80 000 entries.
 */
data class ManifestStagingLimits(
    val maxItems: Long = MAX_ITEMS,
    val maxStagedBytes: Long = MAX_STAGED_BYTES,
) {
    companion object {
        const val MAX_ITEMS = 50_000L
        const val MAX_STAGED_BYTES = 33_554_432L
        const val ITEM_OVERHEAD_BYTES = 64L

        val DEFAULT = ManifestStagingLimits()

        /** The staged cost of one entry: a fixed overhead plus the UTF-8 length of every string it carries. */
        fun stagedCost(entry: ManifestEntry): Long =
            ITEM_OVERHEAD_BYTES +
                utf8(entry.contentHash?.value.orEmpty()) +
                utf8(entry.quickId.value) +
                utf8(entry.workKey) +
                utf8(entry.title) +
                utf8(entry.artist) +
                utf8(entry.album) +
                utf8(entry.codec) +
                utf8(entry.filename)

        /** The staged cost of one `removed` hash. */
        fun stagedCost(removed: ContentHash): Long = ITEM_OVERHEAD_BYTES + utf8(removed.value)

        private fun utf8(s: String): Long = s.encodeToByteArray().size.toLong()
    }
}

/** One event delivered to [ManifestSyncStateMachine], one per PROTOCOL §8.1 wire message plus two transport events. */
sealed class ManifestSyncEvent {
    data class Begin(
        val manifestId: ManifestId,
        val kind: ManifestKind,
        val manifestRevision: Long,
        val baseRevision: Long?,
        val totalEntries: Int,
        val totalRemoved: Int,
    ) : ManifestSyncEvent()

    data class Page(
        val manifestId: ManifestId,
        val manifestRevision: Long,
        val pageIndex: Int,
        val entries: List<ManifestEntry>,
        val removed: List<ContentHash>,
    ) : ManifestSyncEvent()

    data class End(
        val manifestId: ManifestId,
        val manifestRevision: Long,
        val pageCount: Int,
        val totalEntries: Int,
        val totalRemoved: Int,
        val digest: String,
    ) : ManifestSyncEvent()

    data class Abort(
        val manifestId: ManifestId,
        val reason: String,
    ) : ManifestSyncEvent()

    /** PROTOCOL §8.1 rule 6: 10 s between consecutive frames of an open synchronisation. */
    object Timeout : ManifestSyncEvent()

    /** PROTOCOL §8.1 rule 7: staging is in-memory/session-scoped, never persisted. */
    object ControlLinkLost : ManifestSyncEvent()
}

/** The result of applying one [ManifestSyncEvent]. */
sealed class ManifestSyncStepResult {
    /** Staging advanced or an event was a harmless no-op (e.g. an abort for an id that isn't open). */
    object Continue : ManifestSyncStepResult()

    data class Aborted(
        val reason: ManifestSyncError,
    ) : ManifestSyncStepResult()

    data class Committed(
        val revision: Long,
        val entries: List<ManifestEntry>,
        val removed: List<ContentHash>,
    ) : ManifestSyncStepResult()
}

/**
 * PROTOCOL §8.1 "Receiver rules" — the manifest-sync state machine: idle -> staging -> validating
 * -> committed. Pure and mirrored, pinned by `protocol/vectors/manifest-paging-errors/`
 * (ADR-013's rule 5: nothing partial is ever promoted).
 *
 * One instance per manifest-sync **direction** per session — PROTOCOL §8.1 rule 8: at most one
 * synchronisation is open per direction, and a concurrent `MANIFEST_BEGIN` implicitly aborts
 * whichever one was open.
 */
class ManifestSyncStateMachine(
    initialRevision: Long,
    private val limits: ManifestStagingLimits = ManifestStagingLimits.DEFAULT,
) {
    var liveRevision: Long = initialRevision
        private set

    private data class OpenSync(
        val manifestId: ManifestId,
        val kind: ManifestKind,
        val revision: Long,
        var expectedPage: Int = 0,
        val stagedEntries: MutableList<ManifestEntry> = mutableListOf(),
        val stagedRemoved: MutableList<ContentHash> = mutableListOf(),
        val totalEntries: Int,
        val totalRemoved: Int,
        var stagedBytes: Long = 0,
    )

    private var open: OpenSync? = null

    val isSyncOpen: Boolean get() = open != null

    fun apply(event: ManifestSyncEvent): ManifestSyncStepResult =
        when (event) {
            is ManifestSyncEvent.Begin -> applyBegin(event)
            is ManifestSyncEvent.Page -> applyPage(event)
            is ManifestSyncEvent.End -> applyEnd(event)
            is ManifestSyncEvent.Abort -> applyAbort(event)
            ManifestSyncEvent.Timeout -> applyTimeout()
            ManifestSyncEvent.ControlLinkLost -> {
                open = null
                ManifestSyncStepResult.Continue
            }
        }

    @Suppress("ReturnCount") // one early return per refusal: the limit, then the delta base
    private fun applyBegin(event: ManifestSyncEvent.Begin): ManifestSyncStepResult {
        // Rule 8: a new Begin implicitly aborts any open sync — not itself an error for the new one.
        open = null
        // SEC-012, rule 11: refused before anything is staged — the announcement alone is too large.
        if (event.totalEntries.toLong() + event.totalRemoved.toLong() > limits.maxItems) {
            return ManifestSyncStepResult.Aborted(ManifestSyncError.RESOURCE_LIMIT)
        }
        if (event.kind == ManifestKind.DELTA && event.baseRevision != liveRevision) {
            return ManifestSyncStepResult.Aborted(ManifestSyncError.SEQUENCE_ERROR)
        }
        open =
            OpenSync(
                manifestId = event.manifestId,
                kind = event.kind,
                revision = event.manifestRevision,
                totalEntries = event.totalEntries,
                totalRemoved = event.totalRemoved,
            )
        return ManifestSyncStepResult.Continue
    }

    @Suppress("ReturnCount")
    private fun applyPage(event: ManifestSyncEvent.Page): ManifestSyncStepResult {
        val sync = open ?: return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        if (event.manifestId != sync.manifestId || event.manifestRevision != sync.revision) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        if (event.pageIndex != sync.expectedPage) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        if (sync.kind == ManifestKind.FULL && event.removed.isNotEmpty()) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        // SEC-012, rule 11: the announced totals are enforced **as pages arrive**, not only at
        // MANIFEST_END. Every legitimate page carries at least one item, so a synchronisation of N
        // items has at most N pages; and nothing beyond the announced counts is ever staged.
        if (sync.expectedPage.toLong() >= sync.totalEntries.toLong() + sync.totalRemoved.toLong()) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        if (sync.stagedEntries.size.toLong() + event.entries.size > sync.totalEntries ||
            sync.stagedRemoved.size.toLong() + event.removed.size > sync.totalRemoved
        ) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        val pageCost =
            event.entries.sumOf { ManifestStagingLimits.stagedCost(it) } +
                event.removed.sumOf { ManifestStagingLimits.stagedCost(it) }
        if (sync.stagedBytes + pageCost > limits.maxStagedBytes) {
            return abortAndReturn(ManifestSyncError.RESOURCE_LIMIT)
        }
        sync.stagedEntries.addAll(event.entries)
        sync.stagedRemoved.addAll(event.removed)
        sync.stagedBytes += pageCost
        sync.expectedPage += 1
        return ManifestSyncStepResult.Continue
    }

    @Suppress("ReturnCount")
    private fun applyEnd(event: ManifestSyncEvent.End): ManifestSyncStepResult {
        val sync = open ?: return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        if (event.manifestId != sync.manifestId || event.manifestRevision != sync.revision) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        if (event.pageCount != sync.expectedPage) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        if (event.totalEntries != sync.totalEntries ||
            event.totalRemoved != sync.totalRemoved ||
            sync.stagedEntries.size != sync.totalEntries ||
            sync.stagedRemoved.size != sync.totalRemoved
        ) {
            return abortAndReturn(ManifestSyncError.SEQUENCE_ERROR)
        }
        val expectedDigest = ManifestPaging.digest(sync.stagedEntries, sync.stagedRemoved)
        if (event.digest != expectedDigest) {
            return abortAndReturn(ManifestSyncError.DIGEST_MISMATCH)
        }
        liveRevision = sync.revision
        val result = ManifestSyncStepResult.Committed(sync.revision, sync.stagedEntries.toList(), sync.stagedRemoved.toList())
        open = null
        return result
    }

    private fun applyAbort(event: ManifestSyncEvent.Abort): ManifestSyncStepResult {
        if (open?.manifestId == event.manifestId) open = null
        // An abort for an id that isn't the open one is simply ignored (stale).
        return ManifestSyncStepResult.Continue
    }

    private fun applyTimeout(): ManifestSyncStepResult {
        if (open == null) return ManifestSyncStepResult.Continue
        return abortAndReturn(ManifestSyncError.INCOMPLETE)
    }

    private fun abortAndReturn(reason: ManifestSyncError): ManifestSyncStepResult {
        open = null
        return ManifestSyncStepResult.Aborted(reason)
    }
}
