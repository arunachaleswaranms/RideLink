import Foundation

/// PROTOCOL §8.1 `MANIFEST_BEGIN.kind`.
public enum ManifestKind: String, Sendable, Equatable, CaseIterable {
    case full
    case delta

    public var wire: String { rawValue }

    public static func parse(_ value: String) -> ManifestKind? {
        allCases.first { $0.wire == value }
    }
}

/// PROTOCOL §8.1's receiver-side error codes — the ways an open synchronisation fails.
public enum ManifestSyncError: Sendable, Equatable {
    case sequenceError
    case digestMismatch
    case incomplete
    /// SEC-012 (PROTOCOL §8.1 rule 11): the synchronisation announced, or tried to stage, more than
    /// `ManifestStagingLimits` allows. **Local only** — never sent on the wire; the previous catalogue
    /// stays in force exactly as for any other abort.
    case resourceLimit
}

/// SEC-012 — the bounds one incoming manifest synchronisation is staged under (PROTOCOL §8.1 rule 11,
/// ADR-013 Amendment A1). Mirrors Android's `ManifestStagingLimits`; pinned by
/// `protocol/vectors/manifest-paging-errors/`.
///
/// `maxItems` bounds `total_entries + total_removed` as announced and, through rule 11's incremental
/// count, everything that can be staged; `maxStagedBytes` bounds the staged metadata measured by
/// `stagedCost`. Defaults: ten times the documented 5 000-track library, and 32 MiB.
public struct ManifestStagingLimits: Sendable, Equatable {
    public static let defaultMaxItems: Int64 = 50_000
    public static let defaultMaxStagedBytes: Int64 = 33_554_432
    public static let itemOverheadBytes: Int64 = 64
    public static let `default` = ManifestStagingLimits()

    public let maxItems: Int64
    public let maxStagedBytes: Int64

    public init(maxItems: Int64 = defaultMaxItems, maxStagedBytes: Int64 = defaultMaxStagedBytes) {
        self.maxItems = maxItems
        self.maxStagedBytes = maxStagedBytes
    }

    /// The staged cost of one entry: a fixed overhead plus the UTF-8 length of every string it carries.
    public static func stagedCost(_ entry: ManifestEntry) -> Int64 {
        itemOverheadBytes
            + utf8(entry.contentHash?.value ?? "")
            + utf8(entry.quickId.value)
            + utf8(entry.workKey)
            + utf8(entry.title)
            + utf8(entry.artist)
            + utf8(entry.album)
            + utf8(entry.codec)
            + utf8(entry.filename)
    }

    /// The staged cost of one `removed` hash.
    public static func stagedCost(_ removed: ContentHash) -> Int64 {
        itemOverheadBytes + utf8(removed.value)
    }

    private static func utf8(_ s: String) -> Int64 { Int64(s.utf8.count) }
}

/// One event applied to `ManifestSyncState`, one per PROTOCOL §8.1 wire message plus two transport
/// events.
public enum ManifestSyncEvent: Sendable, Equatable {
    case begin(
        manifestId: ManifestId,
        kind: ManifestKind,
        manifestRevision: Int64,
        baseRevision: Int64?,
        totalEntries: Int,
        totalRemoved: Int
    )
    case page(
        manifestId: ManifestId,
        manifestRevision: Int64,
        pageIndex: Int,
        entries: [ManifestEntry],
        removed: [ContentHash]
    )
    case end(
        manifestId: ManifestId,
        manifestRevision: Int64,
        pageCount: Int,
        totalEntries: Int,
        totalRemoved: Int,
        digest: String
    )
    case abort(manifestId: ManifestId, reason: String)
    /// PROTOCOL §8.1 rule 6 (10 s without a frame that advances the open synchronisation) or rule 12
    /// (300 s since it opened) expired — see `ManifestSyncDeadlines`.
    case timeout
    /// PROTOCOL §8.1 rule 7: staging is in-memory/session-scoped, never persisted.
    case controlLinkLost
}

/// The result of applying one `ManifestSyncEvent`.
public enum ManifestSyncStepResult: Sendable, Equatable {
    /// Staging advanced, or the event was a harmless no-op (e.g. an abort for an id that is not open).
    case `continue`
    case aborted(reason: ManifestSyncError)
    case committed(revision: Int64, entries: [ManifestEntry], removed: [ContentHash])
}

/// One open, in-progress manifest synchronisation's staging area.
struct OpenManifestSync: Sendable, Equatable {
    var manifestId: ManifestId
    var kind: ManifestKind
    var revision: Int64
    var expectedPage: Int = 0
    var stagedEntries: [ManifestEntry] = []
    var stagedRemoved: [ContentHash] = []
    var totalEntries: Int
    var totalRemoved: Int
    var stagedBytes: Int64 = 0
}

/// PROTOCOL §8.1 "Receiver rules" — the manifest-sync state: idle -> staging -> validating ->
/// committed. A plain `Sendable` value type (ARCHITECTURE §9.2), not a mutable class: `ManifestSync
/// .apply` is the pure reducer over it, exactly the convention `VoiceNegotiation`/`AudioStatePublisher`
/// already use in this package, rather than the Kotlin mirror's stateful `ManifestSyncStateMachine`
/// class — a class is not itself a platform type, but a value type keeps this state exhausted by
/// the same equality-based vector testing every other reducer here uses.
///
/// One instance per manifest-sync **direction** per session — PROTOCOL §8.1 rule 8: at most one
/// synchronisation is open per direction, and a concurrent `MANIFEST_BEGIN` implicitly aborts
/// whichever one was open.
public struct ManifestSyncState: Sendable, Equatable {
    public internal(set) var liveRevision: Int64
    var open: OpenManifestSync?
    public let limits: ManifestStagingLimits

    public init(liveRevision: Int64, limits: ManifestStagingLimits = .default) {
        self.liveRevision = liveRevision
        self.open = nil
        self.limits = limits
    }

    public var isSyncOpen: Bool { open != nil }
}

/// Pure, mirrored per PROTOCOL §8.1 — pinned by `protocol/vectors/manifest-paging-errors/`
/// (ADR-013's rule 5: nothing partial is ever promoted). The Kotlin mirror is
/// `com.ridelink.core.manifest.ManifestSyncStateMachine`.
///
/// **Staging grows in place** (Phase 4A P4, ADR-013 Amendment A2). The reducer used to copy the open
/// synchronisation out of a state its caller was still holding, so every `append` had to copy the
/// whole staged array first: 50 000 staged entries followed by one cheap frame after another cost
/// O(n) each — measured at 113.9 s of CPU for one hostile synchronisation. `apply(_:to:)` with an
/// `inout` state takes the open synchronisation **out** of the state before touching it, so its arrays
/// are uniquely referenced and grow in place. A caller that keeps the state in a stored property must
/// use that form (`ManifestSync.apply(event, to: &syncState)`); the value-returning form below remains
/// for the shared vectors, where one copy per event costs nothing.
public enum ManifestSync {
    public static func apply(
        _ event: ManifestSyncEvent,
        to state: ManifestSyncState
    ) -> (state: ManifestSyncState, result: ManifestSyncStepResult) {
        var next = state
        let result = apply(event, to: &next)
        return (next, result)
    }

    public static func apply(_ event: ManifestSyncEvent, to state: inout ManifestSyncState) -> ManifestSyncStepResult {
        switch event {
        case .begin(let manifestId, let kind, let manifestRevision, let baseRevision, let totalEntries, let totalRemoved):
            return applyBegin(
                manifestId: manifestId,
                kind: kind,
                manifestRevision: manifestRevision,
                baseRevision: baseRevision,
                totalEntries: totalEntries,
                totalRemoved: totalRemoved,
                state: &state
            )
        case .page(let manifestId, let manifestRevision, let pageIndex, let entries, let removed):
            return applyPage(
                manifestId: manifestId,
                manifestRevision: manifestRevision,
                pageIndex: pageIndex,
                entries: entries,
                removed: removed,
                state: &state
            )
        case .end(let manifestId, let manifestRevision, let pageCount, let totalEntries, let totalRemoved, let digest):
            return applyEnd(
                manifestId: manifestId,
                manifestRevision: manifestRevision,
                pageCount: pageCount,
                totalEntries: totalEntries,
                totalRemoved: totalRemoved,
                digest: digest,
                state: &state
            )
        case .abort(let manifestId, _):
            if state.open?.manifestId == manifestId { state.open = nil }
            // An abort for an id that isn't the open one is simply ignored (stale).
            return .continue
        case .timeout:
            guard state.open != nil else { return .continue }
            return abort(.incomplete, &state)
        case .controlLinkLost:
            state.open = nil
            return .continue
        }
    }

    private static func applyBegin(
        manifestId: ManifestId,
        kind: ManifestKind,
        manifestRevision: Int64,
        baseRevision: Int64?,
        totalEntries: Int,
        totalRemoved: Int,
        state: inout ManifestSyncState
    ) -> ManifestSyncStepResult {
        // Rule 8: a new Begin implicitly aborts any open sync — not itself an error for the new one.
        state.open = nil
        // SEC-012, rule 11: refused before anything is staged — the announcement alone is too large.
        if Int64(totalEntries) + Int64(totalRemoved) > state.limits.maxItems {
            return .aborted(reason: .resourceLimit)
        }
        if kind == .delta, baseRevision != state.liveRevision {
            return .aborted(reason: .sequenceError)
        }
        state.open = OpenManifestSync(
            manifestId: manifestId,
            kind: kind,
            revision: manifestRevision,
            totalEntries: totalEntries,
            totalRemoved: totalRemoved
        )
        return .continue
    }

    private static func applyPage(
        manifestId: ManifestId,
        manifestRevision: Int64,
        pageIndex: Int,
        entries: [ManifestEntry],
        removed: [ContentHash],
        state: inout ManifestSyncState
    ) -> ManifestSyncStepResult {
        // Taken out of the state before anything else: from here `sync` holds the only reference to the
        // staged arrays, so the appends below extend them in place rather than copying them. Every
        // refusal below therefore leaves the state with nothing open — and the staging released —
        // which is exactly what an abort means.
        guard var sync = state.open else { return abort(.sequenceError, &state) }
        state.open = nil
        if manifestId != sync.manifestId || manifestRevision != sync.revision {
            return .aborted(reason: .sequenceError)
        }
        if pageIndex != sync.expectedPage {
            return .aborted(reason: .sequenceError)
        }
        if sync.kind == .full, !removed.isEmpty {
            return .aborted(reason: .sequenceError)
        }
        // Phase 4A P4, rule 11: a page carries at least one item. A sender closes a page only when the
        // next entry would not fit (PROTOCOL §8.1 "Page sizing"), and an empty library is sent as no
        // pages at all — so an empty page is never legitimate, and accepting it let a peer hold a
        // synchronisation open, and the CPU busy, with frames that staged nothing.
        if entries.isEmpty, removed.isEmpty {
            return .aborted(reason: .sequenceError)
        }
        // SEC-012, rule 11: the announced totals are enforced **as pages arrive**, and nothing beyond
        // the announced counts is ever staged. (With empty pages refused, N items take at most N pages
        // by construction; the check below keeps that bound explicit.)
        if Int64(sync.expectedPage) >= Int64(sync.totalEntries) + Int64(sync.totalRemoved) {
            return .aborted(reason: .sequenceError)
        }
        if sync.stagedEntries.count + entries.count > sync.totalEntries ||
            sync.stagedRemoved.count + removed.count > sync.totalRemoved {
            return .aborted(reason: .sequenceError)
        }
        let pageCost = entries.reduce(Int64(0)) { $0 + ManifestStagingLimits.stagedCost($1) }
            + removed.reduce(Int64(0)) { $0 + ManifestStagingLimits.stagedCost($1) }
        if sync.stagedBytes + pageCost > state.limits.maxStagedBytes {
            return .aborted(reason: .resourceLimit)
        }
        sync.stagedEntries.append(contentsOf: entries)
        sync.stagedRemoved.append(contentsOf: removed)
        sync.stagedBytes += pageCost
        sync.expectedPage += 1
        state.open = sync
        return .continue
    }

    private static func applyEnd(
        manifestId: ManifestId,
        manifestRevision: Int64,
        pageCount: Int,
        totalEntries: Int,
        totalRemoved: Int,
        digest: String,
        state: inout ManifestSyncState
    ) -> ManifestSyncStepResult {
        guard let sync = state.open else { return abort(.sequenceError, &state) }
        // Whatever follows, this synchronisation ends here: committed, or aborted with its staging released.
        state.open = nil
        if manifestId != sync.manifestId || manifestRevision != sync.revision {
            return .aborted(reason: .sequenceError)
        }
        if pageCount != sync.expectedPage {
            return .aborted(reason: .sequenceError)
        }
        if totalEntries != sync.totalEntries || totalRemoved != sync.totalRemoved ||
            sync.stagedEntries.count != sync.totalEntries || sync.stagedRemoved.count != sync.totalRemoved {
            return .aborted(reason: .sequenceError)
        }
        let expectedDigest = ManifestPaging.digest(entries: sync.stagedEntries, removed: sync.stagedRemoved)
        if digest != expectedDigest {
            return .aborted(reason: .digestMismatch)
        }
        state.liveRevision = sync.revision
        return .committed(revision: sync.revision, entries: sync.stagedEntries, removed: sync.stagedRemoved)
    }

    private static func abort(_ reason: ManifestSyncError, _ state: inout ManifestSyncState) -> ManifestSyncStepResult {
        state.open = nil
        return .aborted(reason: reason)
    }
}

/// Phase 4A P4 (PROTOCOL §8.1 rules 6 and 12, ADR-013 Amendment A2): what one applied event does to
/// an open synchronisation's two deadlines. The coordinator owns the timers; this owns the decision.
public enum ManifestSyncDeadlineEffect: Sendable, Equatable {
    /// Nothing is open: cancel both timers.
    case cancel
    /// A synchronisation opened: arm rule 6's per-frame timer **and** rule 12's whole-synchronisation timer.
    case opened
    /// A page was staged: re-arm rule 6's per-frame timer. Rule 12's timer is never re-armed.
    case advanced
    /// The open synchronisation did not move — an abort naming some other manifest, for instance. Neither
    /// timer moves, so a frame that advances nothing can never keep a synchronisation open.
    case unchanged
}

/// Phase 4A P4: the two bounds on an open manifest synchronisation, and the pure table that says which
/// event moves which. Mirrors Android's `ManifestSyncDeadlines`.
///
/// - Rule 6, `pageTimeoutMs`: 10 s between consecutive frames **that advance it** (a `MANIFEST_BEGIN` that
///   opened it, a `MANIFEST_PAGE` that staged something).
/// - Rule 12, `syncTimeoutMs`: 300 s for the whole synchronisation, from the `MANIFEST_BEGIN` that opened
///   it, never re-armed. Rule 6 alone let a peer drip one-item pages 9.9 s apart for as many pages as it
///   announced items — ≈139 h for 50 000. A sender builds its pages before sending and sends them back to
///   back (PROTOCOL §8.1), so the largest manifest this phone will stage (32 MiB of staged cost) needs
///   about 4.5 min even at a sustained 1 Mbit/s; 300 s never ends a working link's synchronisation.
public enum ManifestSyncDeadlines {
    public static let pageTimeoutMs: Int64 = 10_000
    public static let syncTimeoutMs: Int64 = 300_000

    public static func effect(
        of event: ManifestSyncEvent,
        result: ManifestSyncStepResult,
        syncOpen: Bool
    ) -> ManifestSyncDeadlineEffect {
        guard syncOpen else { return .cancel }
        // Every refusal closes the synchronisation, so an open one after a non-`continue` result cannot
        // happen; were it to, nothing advanced.
        guard result == .continue else { return .unchanged }
        switch event {
        case .begin: return .opened
        case .page: return .advanced
        case .end, .abort, .timeout, .controlLinkLost: return .unchanged
        }
    }
}
