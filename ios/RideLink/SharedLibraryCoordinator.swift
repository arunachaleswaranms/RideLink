import Foundation
import GRDB
import Observation
import RideLinkCore
import RideLinkPlatform

/// Adapts a closure to `ManifestSink`/`TransferSink`, whose `submit` is called synchronously from
/// the relay actor and must not block — the same hop-onto-`@MainActor` shape `SessionCoordinator`'s
/// own `PeerAudioStateSink` already uses.
private struct ManifestSinkAdapter: ManifestSink {
    let onMessage: @Sendable (ManifestMessage, Int64) -> Void
    func submit(_ message: ManifestMessage, generation: Int64) { onMessage(message, generation) }
}

private struct TransferSinkAdapter: TransferSink {
    let onMessage: @Sendable (TransferMessage, Int64) -> Void
    func submit(_ message: TransferMessage, generation: Int64) { onMessage(message, generation) }
}

/// What the UI shows for one `ContentHash`'s transfer, if any is or ever was in flight this
/// session. Mirrors `com.ridelink.app.library.DownloadState`.
public struct DownloadState: Sendable, Equatable {
    public var status: TransferStatus
    public var bytesReceived: Int64
    public var totalBytes: Int64
    public var error: TransferError?

    public init(status: TransferStatus, bytesReceived: Int64 = 0, totalBytes: Int64 = 0, error: TransferError? = nil) {
        self.status = status
        self.bytesReceived = bytesReceived
        self.totalBytes = totalBytes
        self.error = error
    }
}

/// A `TRANSFER_OFFER` the requester is waiting on, or the negotiation-timeout's "none arrived"
/// answer — a plain local type rather than reusing `TransferMessage.offer`'s associated values
/// loose, so `withOfferTimeout` has one concrete return type to hand back.
private struct PendingOffer {
    let transferId: TransferId
    let sizeBytes: Int64
    let bulkPort: Int
    let bulkToken: String
}

/// The single owner of Phase 4 shared-library state (CLAUDE.md rule 8), mirroring
/// `com.ridelink.app.library.SharedLibraryCoordinator` on Android. No SwiftUI view holds
/// remote-catalogue or transfer state of its own.
///
/// **Session/peer scoping (brief §6/§22).** `remoteEntries` is cleared on every
/// [handleConnected]/[handleLinkLost] — a peer's manifest never survives past its own session.
/// The verified transfer cache is **not** cleared here: it is independent of any session
/// (ADR-023).
///
/// **Concurrency (brief §20).** One active transfer at a time; further requests queue FIFO —
/// `downloadQueue` enforces this at this layer, and `TransferManager`'s own explicit
/// `transferInProgress` gate enforces it again at the bulk-transport layer (Finding E — actor
/// reentrancy alone does not).
///
/// **Playback (brief §19)** of a verified cached or Phase-4 cache-only file goes through the
/// existing `MusicCoordinator`/queue/player — this class never creates a second player or queue,
/// and never synchronizes the peer's playback. It only ever hands back a file URL via
/// [cachedFile]; the composition root is what wires that into `MusicCoordinator`.
///
/// **Operation ownership (closure audit, ADR-023 Amendment A1).** [transferFence] is the "small
/// authoritative operation-generation guard" this pass introduces in place of routing every step
/// through `TransferReducer` (brief §16): a superseded transfer operation — cancelled by the user,
/// invalidated by a session boundary, or replaced by a fresher one — can never again mutate
/// `downloadStates`/`activeDownload`, no matter how late its own `Task`'s cleanup eventually runs.
/// Inbound `MANIFEST_*` handling gets the equivalent guard from the authentication generation the
/// frame was *read* under, handed in by the relay and re-checked against
/// `ControlSessionManager.liveAuthenticatedGeneration()` at apply time (Finding S, corrected by
/// ADR-025 §1 — it used to read a live `sessionEpoch` value at dispatch time, which ADR-024
/// Amendment A7 disproved). The live read is `nonisolated` and synchronous, so the dispatch closure
/// still never `await`s across into `ControlSessionManager`'s actor.
///
/// **Provider operation ownership (Phase 4 closure-audit follow-up, ADR-023 Amendment A2).**
/// [bulkGate] replaces the plain `activeServeTransferId` var this pass found insufficient: a
/// second `TRANSFER_REQUEST` arriving before the first's `TransferManager.serve` call actually
/// completes used to silently overwrite that var, so a peer `TRANSFER_CANCEL` could be routed to
/// the wrong transfer or ignored outright (Finding A). `bulkGate` is also the single shared owner
/// across **both** roles — requester (a local download) and provider (serving a peer's request) —
/// matching `TransferManager`'s own `transferInProgress` gate, which already serializes
/// `serve`/`fetch` across both roles onto one real socket at a time (Finding A's cross-role
/// counterpart, brief §17/§18).
///
/// **Inbound `TRANSFER_*` session binding (Finding B).** [handleTransferMessage] is now guarded by
/// the same live-epoch check [handleManifestMessage] already had — every `TRANSFER_REQUEST`/
/// `TRANSFER_OFFER`/`TRANSFER_PROGRESS`/`TRANSFER_RESULT`/`TRANSFER_CANCEL` dispatched under a
/// session that has since been superseded is dropped before it can touch [bulkGate],
/// `pendingOfferTransferId`, or any provider state.
///
/// **Suspension-point re-authorisation (ADR-023 Amendment A3).** The dispatch-entry check above
/// only proves the request was current the instant it was read off the wire — `serveTransferRequest`
/// itself suspends repeatedly afterward (every `await`, `bulkTransport.ensureListening`,
/// `transferRelay().send`), and a session boundary landing inside any of those used to go completely
/// unnoticed: [onSessionBoundary] frees [bulkGate] and bumps [sessionEpoch], so a stale request
/// could otherwise acquire the freed slot and go on to mint a token and send an offer under the
/// *new* session, potentially serving old peer A's file to whichever peer is connected now.
/// `RideLinkCore.Transfer.ProviderSessionContext` captures the authorising epoch/peer once and
/// [stillAuthorised] re-proves it at every one of those suspension points.
///
/// **Post-acquisition authorisation is both halves (ADR-023 Amendment A5).** A3 used
/// `bulkGate.isOwner` alone after acquisition, on the reasoning that a session boundary always
/// invalidates the gate. It does — but not at the same instant the live session moves:
/// [onSessionBoundary] bumps `sessionEpoch`, `await`s `bulkTransport.close()`, and only then
/// invalidates the gate, so throughout that `await` the gate still names the old transfer while the
/// epoch has already advanced. [stillAuthorised] therefore joins gate ownership *and*
/// `ProviderSessionContext.isStillCurrent`, through the pure `BulkOperationGate.stillAuthorises`.
///
/// A3 also made `TransferManager.cancelActive` operation-aware (`transferId`-scoped, closing a
/// delayed-cancel race that could otherwise close a *different*, newer operation's socket) and made
/// [onSessionBoundary] `async`, so the old session's transport teardown fully finishes before
/// [bulkGate] is invalidated and a new session's activity can start. A5 widens that cancellation to
/// the provider's pre-accept phase: a `TRANSFER_CANCEL` naming the transfer parked in `accept()`
/// now ends that wait promptly, instead of leaving it to A4's 30 s bound.
@Observable
@MainActor
public final class SharedLibraryCoordinator {
    public private(set) var remoteEntries: [ManifestEntry] = []

    /// Phase 5 (ADR-024 §7): content this session's peer is known to hold **because it told us so** —
    /// a `TRANSFER_RESULT { ok: true }` for a transfer *we* served, whose recorded `content_hash`
    /// matches the one the peer reports having verified.
    ///
    /// This exists because a peer's manifest is generated from its Phase 3 *library* only
    /// (`ManifestGenerator`), so a track it received by transfer and holds in its verified Phase 4
    /// cache appears in no manifest and would otherwise be invisible to the availability gate — the
    /// exact case UJ-05 describes. No wire change was needed: the requester already sends this
    /// message and the provider already receives it; Phase 4 simply ignored it.
    ///
    /// Trusting it is safe because of what it is used for. It gates whether a *synchronised* `PLAY`
    /// may be scheduled — nothing else. A peer that lied about having a file simply does not play;
    /// no local storage, no local state and no security decision depends on it. The stronger half of
    /// the claim is ours anyway: we only record a hash we ourselves served over the bulk plane in
    /// this session.
    private var peerVerifiedHashes: Set<String> = []

    /// Phase 5 (ADR-024 Amendment A1 Finding E): the one observer notified whenever **verified**
    /// availability changes — locally, when a transfer's `TransferCacheRepository.commit` succeeds,
    /// or on the peer, when it reports having verified a transfer we served it.
    ///
    /// A notification, not a third source of truth: what it announces is still `isVerifiedCached`
    /// and `peerHasContent`, and a listener re-asks rather than being handed a hash. It exists so one
    /// press of synchronised Play can survive a Phase 4 transfer instead of silently costing the user
    /// a second press, and so that waiting does not become polling.
    ///
    /// Set by `RideLinkApp` (via `SharedLibraryContentPort`) and by nothing else.
    public var onAvailabilityChanged: (@MainActor () -> Void)?

    /// `transfer_id -> content_hash` for transfers **we** are serving, so a peer's `TRANSFER_RESULT`
    /// is matched against what we actually sent rather than against whatever hash it names.
    private var servedHashes: [String: ContentHash] = [:]
    public private(set) var downloadStates: [String: DownloadState] = [:]

    private let controlSessionManager: ControlSessionManager
    private let bulkTransport: TransferManager
    private let libraryRepository: LibraryRepository
    private let manifestGenerator: ManifestGenerator
    private let cacheStorage: CacheStorage
    private let cacheRepository: TransferCacheRepository
    private let contentResolver: LocalContentResolver
    private let monotonicNowUs: @Sendable () -> Int64
    /// Finding I: the hash of whatever cache-only track `MusicCoordinator`'s player currently has
    /// open, if any — included in every cache-commit's `locked` set so an actively playing cache
    /// entry is never evicted out from under the player.
    private let activeCacheHash: @MainActor () -> ContentHash?

    /// Applied **in place** (`ManifestSync.apply(event, to: &syncState)`), never by value: the value form
    /// copies the whole staged catalogue on every page while this property still holds the old state
    /// (Phase 4A P4 — 113.9 s of CPU for one hostile synchronisation).
    private var syncState = ManifestSyncState(liveRevision: 0)
    /// SEC-012: PROTOCOL §8.1 rule 6's deadline, which `ManifestSync` has always modelled (`.timeout`)
    /// and nothing ever fired — so a peer that sent `MANIFEST_BEGIN` and went quiet held its staging for
    /// the rest of the session. Re-armed only by a frame that advances the open synchronisation (Phase 4A
    /// P4: an abort naming some other manifest used to re-arm it too, indefinitely); on expiry the staging
    /// is released.
    private var manifestDeadline: Task<Void, Never>?
    /// Phase 4A P4: PROTOCOL §8.1 rule 12's whole-synchronisation deadline, armed once when a
    /// synchronisation opens and never re-armed (`ManifestSyncDeadlines`).
    private var manifestSyncDeadline: Task<Void, Never>?
    /// SEC-012: `content_hash -> size_bytes` of the manifest entry each queued download was requested
    /// from — the size this phone agreed to receive, checked against the offer by `TransferAdmission`.
    private var expectedSizes: [String: Int64] = [:]
    private var downloadQueue: [ContentHash] = []
    private var activeDownload: ContentHash?
    private var activeDownloadTask: Task<Void, Never>?
    private var pendingOfferTransferId: TransferId?
    private var pendingOfferContinuation: CheckedContinuation<PendingOffer?, Never>?

    /// Finding A / brief §17-18: the one bulk operation — requester or provider — this session may
    /// have active at once. Replaces the plain `activeServeTransferId` var this pass found
    /// insufficient: acquisition is refused outright while another operation holds the slot, so
    /// ownership can never be silently overwritten, and `TRANSFER_CANCEL` routing
    /// ([handlePeerCancel]) asks *this* gate rather than trusting a var that may already be stale.
    private let bulkGate = BulkOperationGate()

    /// Finding R: a real, monotonically-increasing catalogue revision — bumped only when the
    /// generated entry set actually differs from what was last served, never a hardcoded constant.
    /// `kind` remains always `.full` and `sinceRevision` is still ignored: delta sync itself stays
    /// out of V1 scope (brief §22's explicitly permitted "correct V1 simplification"), disclosed in
    /// ADR-023 Amendment A1 rather than silently implied by a meaningless-but-present revision.
    private var catalogueRevision: Int64 = 0
    private var lastServedEntries: [ManifestEntry]?

    /// Phase 7 (ADR-028): `ResyncCoordinator`'s narrow read of the same counter, so `STATE_SNAPSHOT`
    /// carries the true current revision rather than a value threaded through a constructor
    /// argument. Mirrors Android's `SharedLibraryCoordinator.currentCatalogueRevision` exactly.
    public var currentCatalogueRevision: Int64 { catalogueRevision }

    private let transferFence = OperationFence()

    /// Bumped on every session boundary. Since ADR-025 §1 this is **no longer** the inbound-dispatch
    /// fence — that is now the frame's own authorising generation, compared against
    /// `ControlSessionManager.liveAuthenticatedGeneration()`. What remains is the provider-side
    /// operation fence ADR-023 Amendments A3/A5 built on it: `serveTransferRequest` captures it once
    /// and `stillAuthorised` re-proves it at every suspension point, which is a different question
    /// from "which session authorised this frame" and is deliberately unchanged.
    private let sessionEpoch = SessionEpoch()

    private static let negotiationTimeoutNs: UInt64 = 10_000_000_000
    // PROTOCOL §8.1 rules 6 and 12's manifest deadlines are `ManifestSyncDeadlines` (RideLinkCore).
    private static let chunkSizeBytes = TransferBounds.chunkSize
    /// No session is authenticated: no token was ever minted under this, so none validates against it.
    /// `nonisolated` because the bulk transport reads it from its own isolation, inside the token check.
    private nonisolated static let noLiveGeneration = Int64.min

    public init(
        controlSessionManager: ControlSessionManager,
        bulkTransport: TransferManager,
        libraryRepository: LibraryRepository,
        libraryDatabaseQueue: DatabaseQueue,
        libraryIndexer: LibraryIndexer,
        monotonicNowUs: @escaping @Sendable () -> Int64,
        activeCacheHash: @escaping @MainActor () -> ContentHash? = { nil },
        onBackupExclusionFailure: @escaping @Sendable (any Error) -> Void = { _ in }
    ) {
        self.controlSessionManager = controlSessionManager
        self.bulkTransport = bulkTransport
        self.libraryRepository = libraryRepository
        self.manifestGenerator = ManifestGenerator(libraryRepository: libraryRepository)
        let root = Self.cacheRoot()
        // SEC-006: a transfer's bytes reach disk only while transfer_cache/ is excluded from backup;
        // otherwise the transfer fails as an I/O error and the failure is reported. The first
        // attempt is made here; every transfer retries.
        let writeGuard = DeviceLocalDirectory.writeGuard(for: root, onFailure: onBackupExclusionFailure)
        _ = try? writeGuard()
        let storage = CacheStorage(root: root, beforeWrite: writeGuard)
        self.cacheStorage = storage
        self.cacheRepository = TransferCacheRepository(storage: storage, dbQueue: libraryDatabaseQueue)
        self.contentResolver = LocalContentResolver(
            libraryRepository: libraryRepository,
            libraryIndexer: libraryIndexer,
            cacheRepository: cacheRepository
        )
        self.monotonicNowUs = monotonicNowUs
        self.activeCacheHash = activeCacheHash

        let manager = controlSessionManager
        Task { [weak self] in
            // ADR-025 §1: the generation is the **frame's own**, handed in by the relay from the
            // `ReadFrameBinding` its read produced — never a live value read here. These two
            // closures run synchronously from the relay actor, downstream of
            // `ControlSessionManager.handleFrame`, which ADR-024 Amendment A7 proved can
            // legitimately be entered with a retired binding; the `epoch.current()` that used to be
            // here therefore returned the **successor's** number and made `handleManifestMessage`'s
            // re-check pass spuriously (STATUS §4 problem 44).
            let manifestRelay = await manager.manifestRelay()
            await manifestRelay.setSink(ManifestSinkAdapter { message, generation in
                Task { @MainActor in self?.handleManifestMessage(message, authorisingGeneration: generation) }
            })
            let transferRelay = await manager.transferRelay()
            await transferRelay.setSink(TransferSinkAdapter { message, generation in
                Task { @MainActor in self?.handleTransferMessage(message, authorisingGeneration: generation) }
            })
        }
        // Brief §12: nothing partial ever survives a process restart as a candidate to resume.
        storage.sweepIncomplete()
    }

    private static func cacheRoot() -> URL {
        let support = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? URL(fileURLWithPath: NSTemporaryDirectory())
        // Created and excluded by the write guard in `init` (SEC-006, ARCHITECTURE §11 item 8).
        return support.appendingPathComponent("RideLink/transfer_cache", isDirectory: true)
    }

    /// Combines Phase 3 local presence, the verified cache and the peer's current manifest into one
    /// display fact (brief §7) — never inferred from manifest presence alone, and never `true` for
    /// `hasCached` before a transfer's atomic commit.
    public func availability(for entry: ManifestEntry) -> Availability {
        let hasRemote = entry.contentHash.map { hash in remoteEntries.contains { $0.contentHash == hash } } ?? false
        let hasLocal = entry.contentHash.flatMap { try? libraryRepository.findByContentHash($0) } != nil
        let hasCached = entry.contentHash.map(isVerifiedCached) ?? false
        return Availability(hasLocal: hasLocal, hasCached: hasCached, hasRemote: hasRemote)
    }

    /// Phase 5's peer half of the brief §19 availability gate (ADR-024 §7): the peer holds this
    /// content if its synced manifest advertises it, **or** if it verified a transfer we served it in
    /// this session. Session-scoped both ways — `onSessionBoundary` clears both sources.
    public func peerHasContent(_ contentHash: ContentHash) -> Bool {
        remoteEntries.contains { $0.contentHash == contentHash } || peerVerifiedHashes.contains(contentHash.value)
    }

    /// True once bytes have arrived, been whole-file verified, **and** committed — never merely queued or transferring.
    public func isVerifiedCached(_ contentHash: ContentHash) -> Bool {
        (try? cacheRepository.isVerifiedCached(contentHash)) ?? false
    }

    /// brief §19: hands a verified cached file's location to the caller, which plays it through the *existing* player.
    public func cachedFile(_ contentHash: ContentHash) -> URL? {
        try? cacheRepository.open(contentHash, nowMonoUs: monotonicNowUs())
    }

    /// Called by `SessionCoordinator` on `.connected` — see that type's doc comment on why this is
    /// forwarded rather than self-subscribed. `async`: see [onSessionBoundary]'s doc comment for why
    /// the old session's transport teardown must fully finish before this returns.
    public func handleConnected() async {
        await onSessionBoundary()
        requestCatalogue()
    }

    /// Called by `SessionCoordinator` on `.linkLost`. ADR-023 §1: the bulk listener never outlives
    /// the session that opened it.
    public func handleLinkLost() async {
        await onSessionBoundary()
    }

    /// Closure-audit Findings B/D: one explicit lifecycle owner for everything a session boundary
    /// must invalidate. `bulkTransport.close()` (ADR-023 §1) tears down the listener *and* clears
    /// every outstanding token; `transferFence` supersedes so a stale transfer completion dispatched
    /// just before this boundary can't mutate whatever comes after it (brief §17), and `sessionEpoch`
    /// bumping invalidates every provider operation this session authorised (brief §23; since
    /// ADR-025 §1 inbound *dispatch* is fenced by the frame's own generation instead); the active
    /// download's Task is cancelled, its `.part` removed and its state marked terminal rather than left dangling.
    ///
    /// **ADR-023 Amendment A3 — `await`ed, not fire-and-forget.** This used to schedule
    /// `Task { await transport.close() }` and immediately, synchronously, invalidate `bulkGate` —
    /// which could let a brand-new session's provider/requester operation acquire the gate and start
    /// using the transport (`ensureListening()`, a fresh `serve`/`fetch`) *before* the old session's
    /// `close()` had actually finished, and — because `close()` unconditionally clears whatever
    /// `TransferManager.listener`/`activeSocket` is current — that stale, late-finishing `close()`
    /// could then tear down the *new* session's freshly opened listener or socket instead of the old
    /// one. `async` here, and at both call sites above, makes `close()` complete before `bulkGate`
    /// is invalidated and before [requestCatalogue] (or anything else) can start new activity, so
    /// there is no window left for a newer session to be torn down by an older session's teardown.
    private func onSessionBoundary() async {
        // brief §6/§22: a peer's catalogue is session/peer-scoped and must never leak across a
        // reconnect or a different peer — replaced wholesale, never merged with what came before.
        remoteEntries = []
        // ADR-024 §7: what the peer verified belongs to the session it verified it under, exactly
        // like the catalogue above. A reconnect re-earns it.
        peerVerifiedHashes = []
        servedHashes = [:]
        syncState = ManifestSyncState(liveRevision: 0)
        cancelManifestDeadlines()
        sessionEpoch.bump()
        let hashToClear = activeDownload
        // Amendment A4 Finding V — supersede, resume and cancel *before* `await
        // bulkTransport.close()`, not after. That `await` is a real suspension point on
        // `@MainActor`, and `close()` force-closes whatever socket the active operation is parked
        // on — which is precisely what lets that operation resume. Resuming while the fence was
        // still current let it run all the way through promote/commit/`TRANSFER_RESULT{ok: true}`
        // and `finishDownload(.complete)` during this very `await`, before the `cancel()` below had
        // been reached at all. Superseding first makes the ordering a property of the code rather
        // than of which continuation the runtime happens to schedule next.
        transferFence.supersede()
        pendingOfferContinuation?.resume(returning: nil)
        pendingOfferContinuation = nil
        activeDownloadTask?.cancel()
        activeDownloadTask = nil
        await bulkTransport.close()

        // Finding A: unconditionally frees the provider/requester ownership slot no matter who
        // holds it — `transport.close()` above already finished force-closing whatever real socket
        // that holder's `serve`/`fetch` call was blocked on, so its own eventual cleanup finds
        // nothing left to (mis)clear.
        bulkGate.invalidate()
        downloadQueue = []
        expectedSizes = [:]
        activeDownload = nil
        if let hash = hashToClear {
            cacheStorage.deletePart(hash)
            downloadStates[hash.value] = DownloadState(status: .failed, error: .connectionLost)
        }
    }

    /// Requests the peer's full catalogue — called once per session, on [handleConnected].
    public func requestCatalogue() {
        let relay = controlSessionManager
        Task {
            let manifestRelay = await relay.manifestRelay()
            _ = await manifestRelay.send(.request(sinceRevision: nil, maxPageBytes: ManifestPaging.manifestPageSoftLimitBytes))
        }
    }

    /// brief §17: never re-transfers content already held locally or in the verified cache.
    public func requestDownload(_ entry: ManifestEntry) {
        guard let hash = entry.contentHash else { return }
        guard !isVerifiedCached(hash) else { return }
        guard !downloadQueue.contains(hash), activeDownload != hash else { return }
        downloadQueue.append(hash)
        expectedSizes[hash.value] = entry.sizeBytes
        // No fence token exists yet (one is minted in pumpQueue when this hash is actually
        // dequeued) — a direct write is safe: nothing is "in flight" for this hash to race with,
        // since the two guards above just proved it was neither queued nor active.
        downloadStates[hash.value] = DownloadState(status: .queued)
        pumpQueue()
    }

    /// Closure-audit Findings C/N: a real, terminal cancellation — not merely a UI-state change.
    /// Supersedes the active operation's fence token (so its own late `finishDownload`/`setState`
    /// calls become inert no matter how far the original `Task` has already run), cancels the
    /// tracked `Task`, force-closes whatever bulk socket that task might be blocked on, deletes the
    /// `.part` file so a re-request never races a still-writing old task (brief §18), and — PROTOCOL
    /// §8.2 — tells the peer with `TRANSFER_CANCEL` rather than relying on the connection merely
    /// dropping.
    public func cancelDownload(_ contentHash: ContentHash) {
        downloadQueue.removeAll { $0 == contentHash }
        guard activeDownload == contentHash else {
            expectedSizes[contentHash.value] = nil
            return
        }
        let transferId = pendingOfferTransferId
        transferFence.supersede()
        pendingOfferContinuation?.resume(returning: nil)
        pendingOfferContinuation = nil
        activeDownloadTask?.cancel()
        activeDownloadTask = nil
        // Finding A: only force-close the shared bulk transport if this transfer is still its real
        // owner — `activeDownload`/`pendingOfferTransferId` alone are coordinator/queue
        // bookkeeping, not proof this operation ever actually acquired the transport's one active
        // slot (e.g. cancelling during `.negotiating`, before any bulk socket opened, or while the
        // shared slot happens to belong to this session's own provider operation).
        if let transferId, bulkGate.isOwner(transferId) {
            let transport = bulkTransport
            // ADR-023 Amendment A3: transferId-aware — even though this Task is not awaited before
            // bulkGate is released just below (so a queued download can start immediately rather
            // than wait on a cancellation that may take a moment to actually unblock a socket),
            // TransferManager.cancelActive(transferId:) re-checks its own live activeTransferId at
            // the moment it actually runs, on its own actor — a late-running cancel for this
            // transferId can therefore never close a different, newer operation's socket, no matter
            // how much later it executes.
            Task { await transport.cancelActive(transferId: transferId) }
        }
        if let transferId { bulkGate.releaseIfOwner(transferId) }
        cacheStorage.deletePart(contentHash)
        // Authoritative terminal write: cancellation itself is never subject to the fence check
        // that guards a late completion — this *is* the write that must win.
        downloadStates[contentHash.value] = DownloadState(status: .cancelled)
        activeDownload = nil
        if let transferId {
            let relay = controlSessionManager
            Task { _ = await relay.transferRelay().send(.cancel(transferId: transferId, reason: "user_cancelled")) }
        }
        pumpQueue()
    }

    // MARK: - manifest: both roles, since both peers are symmetric

    /// Closure-audit Finding S, corrected by ADR-025 §1: `authorisingGeneration` is the
    /// authentication generation that owned **the connection this message's frame was read from, at
    /// the moment of the read** — handed to the `sink` closure by `ManifestRelay`, never looked up
    /// there. If a different session is authenticated by the time this `Task` actually runs — or
    /// none is — the message is a stale artefact of a torn-down session and is dropped before it can
    /// touch `syncState`/`remoteEntries`. That is the concrete mechanism behind "a late PAGE/END
    /// from session A must never mutate session B's catalogue", and it is the *comparison* against
    /// live state that is correct here; deriving the value itself from live state was the defect.
    ///
    /// `liveAuthenticatedGeneration()` is `nonisolated` and synchronous, so this stays a
    /// non-`async` `@MainActor` function: the guard and everything after it run in one
    /// `@MainActor` step, with no suspension a boundary could land in between them.
    private func handleManifestMessage(_ message: ManifestMessage, authorisingGeneration: Int64) {
        guard controlSessionManager.liveAuthenticatedGeneration() == authorisingGeneration else { return }
        switch message {
        case .request(let sinceRevision, let maxPageBytes):
            serveManifestRequest(sinceRevision: sinceRevision, maxPageBytes: maxPageBytes)
        case .begin, .page, .end, .abort:
            applyManifestSyncEvent(message)
        }
    }

    private func applyManifestSyncEvent(_ message: ManifestMessage) {
        let event: ManifestSyncEvent
        switch message {
        case .begin(let manifestId, let kind, let manifestRevision, let baseRevision, let totalEntries, let totalRemoved, _, _):
            event = .begin(
                manifestId: manifestId, kind: kind, manifestRevision: manifestRevision,
                baseRevision: baseRevision, totalEntries: totalEntries, totalRemoved: totalRemoved
            )
        case .page(let manifestId, let manifestRevision, let pageIndex, let entries, let removed):
            event = .page(manifestId: manifestId, manifestRevision: manifestRevision, pageIndex: pageIndex, entries: entries, removed: removed)
        case .end(let manifestId, let manifestRevision, let pageCount, let totalEntries, let totalRemoved, let digest):
            event = .end(
                manifestId: manifestId, manifestRevision: manifestRevision, pageCount: pageCount,
                totalEntries: totalEntries, totalRemoved: totalRemoved, digest: digest
            )
        case .abort(let manifestId, let reason):
            event = .abort(manifestId: manifestId, reason: reason)
        case .request:
            return
        }
        let result = ManifestSync.apply(event, to: &syncState)
        if case .committed(_, let entries, _) = result {
            // Atomic swap, exactly ADR-013's rule: the whole catalogue replaces the old one at once.
            remoteEntries = entries
        }
        // SEC-012 / Phase 4A P4: an open sync is always on both deadlines; every way one ends cancels them.
        switch ManifestSyncDeadlines.effect(of: event, result: result, syncOpen: syncState.isSyncOpen) {
        case .cancel:
            cancelManifestDeadlines()
        case .opened:
            manifestDeadline = expireManifestSync(after: ManifestSyncDeadlines.pageTimeoutMs, replacing: manifestDeadline)
            manifestSyncDeadline = expireManifestSync(after: ManifestSyncDeadlines.syncTimeoutMs, replacing: manifestSyncDeadline)
        case .advanced:
            manifestDeadline = expireManifestSync(after: ManifestSyncDeadlines.pageTimeoutMs, replacing: manifestDeadline)
        case .unchanged:
            break
        }
    }

    /// A timer that, unless cancelled first, aborts the open synchronisation with `.timeout` after
    /// `delayMs` and releases its staging. Every way a synchronisation ends cancels both timers, and a
    /// new one replaces them, so a timer that fires belongs to the synchronisation open now.
    private func expireManifestSync(after delayMs: Int64, replacing previous: Task<Void, Never>?) -> Task<Void, Never> {
        previous?.cancel()
        return Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: UInt64(delayMs) * 1_000_000)
            guard !Task.isCancelled, let self else { return }
            _ = ManifestSync.apply(.timeout, to: &self.syncState)
            self.cancelManifestDeadlines()
        }
    }

    private func cancelManifestDeadlines() {
        manifestDeadline?.cancel()
        manifestDeadline = nil
        manifestSyncDeadline?.cancel()
        manifestSyncDeadline = nil
    }

    private func serveManifestRequest(sinceRevision: Int64?, maxPageBytes: Int) {
        let generator = manifestGenerator
        let relayHolder = controlSessionManager
        Task {
            guard let entries = try? await generator.generate() else { return }
            if lastServedEntries == nil || entries != lastServedEntries {
                catalogueRevision += 1
                lastServedEntries = entries
            }
            let revision = catalogueRevision
            let budget = min(ManifestPaging.manifestPageSoftLimitBytes, maxPageBytes)
            let pages = ManifestPaging.paginate(entries, budgetBytes: budget)
            let manifestId = ManifestId(Ulid.generate())
            let relay = await relayHolder.manifestRelay()
            _ = await relay.send(.begin(
                manifestId: manifestId, kind: .full, manifestRevision: revision, baseRevision: nil,
                totalEntries: entries.count, totalRemoved: 0, pageCount: pages.count, digestAlg: "ridelink-manifest-v1"
            ))
            for (index, page) in pages.enumerated() {
                _ = await relay.send(.page(manifestId: manifestId, manifestRevision: revision, pageIndex: index, entries: page, removed: []))
            }
            let clamped = entries.map(ManifestPaging.clampEntry)
            _ = await relay.send(.end(
                manifestId: manifestId, manifestRevision: revision, pageCount: pages.count,
                totalEntries: entries.count, totalRemoved: 0, digest: ManifestPaging.digest(entries: clamped, removed: [])
            ))
        }
    }

    // MARK: - transfer: requester side

    private func pumpQueue() {
        guard activeDownload == nil, let next = downloadQueue.first else { return }
        let transferId = TransferId(Ulid.generate())
        // Finding A cross-role (brief §17/§18): the shared bulk slot may be held right now by this
        // device's own *provider* operation (serving a peer's request). Leave `next` queued rather
        // than start a download the transport cannot actually honour yet — the provider
        // operation's own cleanup calls pumpQueue() again once it releases the slot, so this
        // retries automatically, no new queue needed.
        guard bulkGate.tryAcquire(.requester(transferId: transferId, contentHash: next)) else { return }
        downloadQueue.removeFirst()
        activeDownload = next
        let opToken = transferFence.begin()
        activeDownloadTask = Task { await runDownload(next, transferId: transferId, opToken: opToken) }
    }

    private func runDownload(_ hash: ContentHash, transferId: TransferId, opToken: Int64) async {
        pendingOfferTransferId = transferId
        defer {
            // Finding A: released here for every exit path below (idempotent — a no-op if
            // cancelDownload or a session boundary already released/invalidated the slot first).
            bulkGate.releaseIfOwner(transferId)
        }
        setState(hash, DownloadState(status: .negotiating), opToken: opToken)
        _ = await controlSessionManager.transferRelay().send(.request(contentHash: hash, transferId: transferId))

        guard let offer = await withOfferTimeout() else {
            finishDownload(hash, DownloadState(status: .failed, error: .notFound), opToken: opToken)
            return
        }
        // SEC-012 (ADR-023 Amendment A8): nothing reaches disk unless the offer matches the manifest
        // entry this download was requested from and the file fits with the reserve to spare.
        let expectedSize = expectedSizes.removeValue(forKey: hash.value)
        let admission = TransferAdmission.decide(
            offeredSizeBytes: offer.sizeBytes, manifestSizeBytes: expectedSize, availableBytes: cacheStorage.availableBytes()
        )
        guard admission == .admit else {
            // The provider is holding a token and its bulk slot for us; tell it now rather than leave
            // both waiting out the 30 s token deadline (PROTOCOL §8.2's existing reason).
            _ = await controlSessionManager.transferRelay().send(.cancel(transferId: transferId, reason: "error"))
            finishDownload(hash, DownloadState(status: .failed, error: TransferAdmission.error(for: admission)), opToken: opToken)
            return
        }
        guard let peerSpki = await controlSessionManager.currentPeerSpki, let peerHost = await controlSessionManager.currentPeerHost else {
            finishDownload(hash, DownloadState(status: .failed, error: .connectionLost), opToken: opToken)
            return
        }

        setState(hash, DownloadState(status: .transferring, totalBytes: offer.sizeBytes), opToken: opToken)
        guard let handle = try? cacheStorage.openPartForWrite(hash) else {
            finishDownload(hash, DownloadState(status: .failed, error: .ioError), opToken: opToken)
            return
        }
        let received = ReceivedCounter()
        let expectedChunkCount = (offer.sizeBytes + Int64(Self.chunkSizeBytes) - 1) / Int64(Self.chunkSizeBytes)
        let writer = DownloadChunkSink(handle: handle, storage: cacheStorage, received: received) { [weak self] bytes in
            Task { @MainActor in
                self?.setState(hash, DownloadState(status: .transferring, bytesReceived: bytes, totalBytes: offer.sizeBytes), opToken: opToken)
            }
        }
        // SEC-012: exactly `size_bytes` may reach the `.part`; a chunk past it is refused before it is
        // written and the transfer ends as a protocol error.
        let sink = ByteBudgetChunkSink(budget: TransferByteBudget(expectedBytes: offer.sizeBytes), delegate: writer)
        let outcome: BulkFetchOutcome
        if let port = UInt16(exactly: offer.bulkPort) {
            outcome = await bulkTransport.fetch(
                transferId: transferId, host: peerHost, port: port, token: offer.bulkToken,
                expectedPeerSpki: peerSpki, expectedChunkCount: expectedChunkCount, sink: sink
            )
        } else {
            outcome = .protocolError
        }
        try? handle.close()

        // Amendment A4 Finding V: everything below writes to storage the `content_hash` is the
        // *only* key for, so a superseded operation must stop here — not merely have its state
        // writes dropped by the fence. Its own deletePart(hash) would otherwise delete the `.part`
        // file a *newer* operation for the same hash has already begun writing (the very race
        // brief §18 names), and its promote/commit would publish a verified cache entry and a
        // TRANSFER_RESULT for a transfer the user cancelled or a session boundary killed.
        guard transferFence.isCurrent(opToken) else { return }

        guard outcome == .ok else {
            cacheStorage.deletePart(hash)
            finishDownload(hash, DownloadState(status: .failed, error: outcome.asTransferError), opToken: opToken)
            return
        }
        setState(hash, DownloadState(status: .verifying, totalBytes: offer.sizeBytes), opToken: opToken)
        switch cacheStorage.promote(hash, expectedSizeBytes: offer.sizeBytes) {
        case .promoted:
            // Closure-audit Finding P: promote-then-commit must not report success unless the
            // metadata commit itself actually succeeded — `try?` here used to silently swallow a
            // commit failure and still send `TRANSFER_RESULT(ok: true)`/mark `.complete`.
            do {
                try cacheRepository.commit(hash, sizeBytes: offer.sizeBytes, nowMonoUs: monotonicNowUs(), locked: Set([activeCacheHash(), hash].compactMap { $0 }))
                // Phase 5 (Amendment A1 Finding E): the verified cache just gained this hash, which
                // may be the last precondition a retained synchronised Play was waiting on.
                onAvailabilityChanged?()
                _ = await controlSessionManager.transferRelay().send(.result(transferId: transferId, ok: true, sha256: hash))
                finishDownload(hash, DownloadState(status: .complete, totalBytes: offer.sizeBytes), opToken: opToken)
            } catch {
                _ = await controlSessionManager.transferRelay().send(.result(transferId: transferId, ok: false, sha256: nil))
                finishDownload(hash, DownloadState(status: .failed, error: .ioError), opToken: opToken)
            }
        case let failure:
            _ = await controlSessionManager.transferRelay().send(.result(transferId: transferId, ok: false, sha256: nil))
            finishDownload(hash, DownloadState(status: .failed, error: failure.asTransferError), opToken: opToken)
        }
    }

    /// Awaits the pending `TRANSFER_OFFER`, or `nil` after a 10 s negotiation timeout — mirroring
    /// Android's `withTimeoutOrNull`. Whichever of "an offer arrived" (`handleTransferMessage`'s
    /// `.offer` case) or "the timeout fired" (below) runs first resumes the continuation and clears
    /// it; both run on `@MainActor` with no suspension between the check and the resume, so exactly
    /// one of them ever wins.
    private func withOfferTimeout() async -> PendingOffer? {
        await withCheckedContinuation { (continuation: CheckedContinuation<PendingOffer?, Never>) in
            pendingOfferContinuation = continuation
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: Self.negotiationTimeoutNs)
                guard let self, let pending = self.pendingOfferContinuation else { return }
                self.pendingOfferContinuation = nil
                pending.resume(returning: nil)
            }
        }
    }

    private func finishDownload(_ hash: ContentHash, _ state: DownloadState, opToken: Int64) {
        setState(hash, state, opToken: opToken)
        guard transferFence.isCurrent(opToken) else { return } // superseded — cancellation/session-boundary already cleaned up
        if activeDownload == hash { activeDownload = nil }
        activeDownloadTask = nil
        pumpQueue()
    }

    /// Closure-audit Findings C/D/O/P/S (terminal-state rule, brief §17): `opToken` must still be
    /// the fence's current operation for this write to apply. A cancelled or session-superseded
    /// operation's own in-flight `Task` keeps running (cooperative cancellation is not
    /// instantaneous), but every state write it attempts after being superseded is silently dropped
    /// — `CANCELLED -> COMPLETE`, `FAILED -> COMPLETE`, and "old-session COMPLETE mutating new-session
    /// state" are all made structurally impossible by this one check, not by timing.
    private func setState(_ hash: ContentHash, _ state: DownloadState, opToken: Int64) {
        guard transferFence.isCurrent(opToken) else { return }
        downloadStates[hash.value] = state
    }

    // MARK: - transfer: provider side

    /// Closure-audit Finding B, corrected by ADR-025 §1: `authorisingGeneration` is the
    /// authentication generation that owned **the connection this message's frame was read from, at
    /// the moment of the read**, handed in by `TransferRelay` — exactly the guard
    /// `handleManifestMessage` has, and now with the value that guard always claimed. Every `TRANSFER_REQUEST`/`TRANSFER_OFFER`/
    /// `TRANSFER_PROGRESS`/`TRANSFER_RESULT`/`TRANSFER_CANCEL` dispatched under a session that has
    /// since been superseded is dropped here, before it can touch `bulkGate`,
    /// `pendingOfferTransferId`, or any provider/requester state — a stale `REQUEST` cannot be
    /// served under the new peer's SPKI/generation, a stale `OFFER` cannot satisfy a new session's
    /// pending request, and a stale `CANCEL` cannot cancel a new session's transfer.
    private func handleTransferMessage(_ message: TransferMessage, authorisingGeneration: Int64) {
        guard controlSessionManager.liveAuthenticatedGeneration() == authorisingGeneration else { return }
        switch message {
        case .request(let contentHash, let transferId):
            // `sessionEpoch` is read **here**, on `@MainActor`, after the provenance guard above has
            // proved this request belongs to the live session — rather than in the sink closure, as
            // it was before ADR-025. The provider-side re-authorisation chain
            // (`ProviderSessionContext`/`stillAuthorised`, ADR-023 Amendments A3/A5) is otherwise
            // untouched: it asks a different question — "is the operation I already started still
            // authorised" — and `sessionEpoch` is still the fence that answers it.
            let epoch = sessionEpoch.current()
            Task { await serveTransferRequest(contentHash: contentHash, transferId: transferId, authorisingEpoch: epoch) }
        case .offer(let transferId, let sizeBytes, _, _, let bulkPort, let bulkToken):
            if pendingOfferTransferId == transferId {
                pendingOfferContinuation?.resume(returning: PendingOffer(
                    transferId: transferId, sizeBytes: sizeBytes, bulkPort: bulkPort, bulkToken: bulkToken
                ))
                pendingOfferContinuation = nil
            }
        case .progress:
            // brief §28: peer-reported progress is never trusted or displayed.
            break
        case .result(let transferId, let ok, let sha256):
            // The *requester* already knows its own outcome from its own verification, so this is
            // never read as a download result. What it does carry, for the **provider**, is the one
            // signal Phase 4 had no consumer for: the peer has verified and committed the file we
            // just served it (ADR-024 §7).
            onPeerTransferResult(transferId: transferId, ok: ok, sha256: sha256)
        case .cancel(let transferId, _):
            handlePeerCancel(transferId)
        }
    }

    /// Closure-audit Finding N, hardened by Finding A: PROTOCOL §8.2 — `TRANSFER_CANCEL` is valid
    /// from either side at any time and both drop the bulk connection. Only honoured if
    /// `transferId` names the transfer `bulkGate` currently holds — not a plain
    /// `activeServeTransferId` var that a second, not-yet-actually-serving request could have
    /// silently overwritten — so a cancel for a stale, foreign, queued, or already-finished
    /// transfer_id is a no-op, never a way to disrupt an unrelated (possibly requester-role)
    /// transfer sharing the same underlying bulk socket.
    private func onPeerTransferResult(transferId: TransferId, ok: Bool, sha256: ContentHash?) {
        guard let served = servedHashes.removeValue(forKey: transferId.value), ok else { return }
        // Both must agree: what we sent, and what the peer says it verified.
        guard sha256 == served else { return }
        let known = peerVerifiedHashes.contains(served.value)
        peerVerifiedHashes.insert(served.value)
        // Phase 5 (Amendment A1 Finding E): the peer half of the availability gate just became
        // true, which may be the last precondition a retained synchronised Play was waiting on.
        if !known { onAvailabilityChanged?() }
    }

    private func handlePeerCancel(_ transferId: TransferId) {
        guard bulkGate.isOwner(transferId) else { return }
        let transport = bulkTransport
        // ADR-023 Amendment A3: transferId-aware, for the same reason cancelDownload's call is.
        Task { await transport.cancelActive(transferId: transferId) }
    }

    /// ADR-023 Amendment A3: `authorisingEpoch` is `sessionEpoch`'s value as [handleTransferMessage]
    /// read it, on `@MainActor`, once that request had been proved to belong to the live session
    /// (ADR-025 §1) — not re-read here — because this whole
    /// function is riddled with suspension points (every `await`, including the actor hops just to
    /// read `currentPeerSpki`/`currentAuthGeneration`, plus `bulkTransport.ensureListening` and
    /// `transferRelay().send`) a session boundary can land inside. Amendment A2's dispatch-entry
    /// check alone proves nothing about what the session looks like by the time any of *those* run:
    /// [ProviderSessionContext.isStillCurrent] and [stillAuthorised] are the re-checks that close
    /// that gap.
    private func serveTransferRequest(contentHash: ContentHash, transferId: TransferId, authorisingEpoch: Int64) async {
        guard let peerSpki = await controlSessionManager.currentPeerSpki else { return }
        // Finding A §12 / Amendment A3: the session that authorises this operation for its whole
        // lifetime, not merely a value read once and forgotten — bulkGate.tryAcquire below records
        // it into BulkOperationOwner.provider, and isStillCurrent is what every suspension point
        // after that re-proves against.
        let authorisation = ProviderSessionContext(authorisingGeneration: authorisingEpoch, authorisedPeerSpki: peerSpki)
        guard let resolution = try? contentResolver.resolve(contentHash: contentHash, nowMonoUs: monotonicNowUs()) else { return }
        guard case .found(let fileURL, let sizeBytes) = resolution else {
            // No wire message exists for "cannot serve this request" (PROTOCOL §8.2 has no
            // rejection shape for TRANSFER_REQUEST itself) — the requester's own negotiation
            // timeout is what resolves this, exactly as an unreachable peer would.
            return
        }
        // Amendment A3 — the primary gap this amendment closes: every `await` above is a real
        // suspension point. A session boundary landing inside one of them frees bulkGate
        // (onSessionBoundary's invalidate()) and bumps sessionEpoch — without this check, a stale
        // request from an old peer could then acquire the slot and go on to mint a token and send an
        // offer under the *new* live session, serving old peer A's requested file to whichever peer
        // is connected now.
        // A5: the peer read is hoisted above the epoch read deliberately — Swift evaluates
        // arguments left to right, so an inline `await` in the second position would compare the
        // *pre-*suspension epoch against the *post-*suspension peer and miss a boundary landing in
        // between.
        let livePeerSpki = await controlSessionManager.currentPeerSpki
        guard authorisation.isStillCurrent(liveGeneration: sessionEpoch.current(), livePeerSpki: livePeerSpki) else {
            return
        }
        // Closure-audit Finding Q: never construct/send an offer the peer's own codec would have to
        // reject — check the bound here, on the sender, rather than relying solely on the
        // receiver's `TransferCodec.parseOffer` size check.
        guard sizeBytes <= TransferBounds.maxTransferSizeBytes else { return }
        // Finding A: acquire the one shared bulk-operation slot — across *both* provider and
        // requester roles (brief §17/§18) — before ever sending an offer. A second concurrent
        // TRANSFER_REQUEST, or a local download already in flight, must not overwrite ownership or
        // receive an offer this coordinator cannot yet honour; the requester's own negotiation
        // timeout resolves this (brief §19 — no BUSY wire shape).
        guard bulkGate.tryAcquire(.provider(
            transferId: transferId, contentHash: contentHash, peerSpki: peerSpki, sessionGeneration: authorisingEpoch
        )) else { return }
        // ADR-024 §7: remember what this transfer_id actually carries, so a later TRANSFER_RESULT is
        // matched against what we served rather than against a hash the peer chose to name.
        servedHashes[transferId.value] = contentHash
        guard let port = try? await bulkTransport.ensureListening(), let bulkPort = Int(exactly: port) else {
            bulkGate.releaseIfOwner(transferId)
            pumpQueue() // cross-role: wake a local download left queued behind this attempt
            return
        }
        // Amendment A3/A5: every suspension point from here on re-checks both halves of the
        // authorisation — that this operation still owns the slot, and that the session which
        // authorised it is still live. See stillAuthorised(_:_:) for why gate ownership alone
        // (A3's proxy) is not sufficient while onSessionBoundary is awaiting the transport close.
        guard await stillAuthorised(transferId, authorisation) else { return }
        // Closure-audit Finding A: read the *live* current authenticated generation both at
        // issuance and again, independently, at consumption time — never a value captured once and
        // replayed. A stale closure over a captured `let` would defeat ADR-023 §3's whole
        // "reconnect invalidates every outstanding token" guarantee. Amendment A3 does not touch
        // this: the outer authorisation check above is a different, additional guard, layered on
        // top of — never a replacement for — this live re-read.
        let generation = await controlSessionManager.currentAuthGeneration
        guard let token = await bulkTransport.tryIssueToken(transferId: transferId, generation: generation) else {
            bulkGate.releaseIfOwner(transferId)
            pumpQueue() // cross-role: wake a local download left queued behind this attempt
            return
        }
        guard await stillAuthorised(transferId, authorisation) else {
            bulkGate.releaseIfOwner(transferId)
            pumpQueue()
            return
        }
        let chunkCount = Int((sizeBytes + Int64(Self.chunkSizeBytes) - 1) / Int64(Self.chunkSizeBytes))
        _ = await controlSessionManager.transferRelay().send(.offer(
            transferId: transferId, sizeBytes: sizeBytes, chunkSize: Self.chunkSizeBytes,
            chunkCount: chunkCount, bulkPort: bulkPort, bulkToken: token
        ))
        guard await stillAuthorised(transferId, authorisation) else {
            bulkGate.releaseIfOwner(transferId)
            pumpQueue()
            return
        }
        guard let handle = try? FileHandle(forReadingFrom: fileURL) else {
            bulkGate.releaseIfOwner(transferId)
            pumpQueue() // cross-role: wake a local download left queued behind this attempt
            return
        }
        defer {
            // Finding A: idempotent by construction — a no-op if a session boundary already called
            // bulkGate.invalidate(), and never clears a fresher operation that has since acquired
            // the slot under a different transfer_id.
            bulkGate.releaseIfOwner(transferId)
            // Cross-role (brief §17/§18): wake a local download that was left queued behind this
            // provider operation — a harmless no-op if none is queued.
            pumpQueue()
        }
        let source = FileChunkSource(handle: handle, chunkSize: Self.chunkSizeBytes)
        let manager = controlSessionManager
        _ = await bulkTransport.serve(
            transferId: transferId, expectedPeerSpki: peerSpki,
            // ADR-031 §1: the *live* generation, so a token stops authorising anything the instant its
            // session's authority is retired — End Session included, which leaves `currentAuthGeneration`
            // unchanged. Nil between sessions never matches a minted token.
            currentGeneration: { manager.liveAuthenticatedGeneration() ?? Self.noLiveGeneration },
            expectedChunkCount: Int64(chunkCount), source: source
        )
        try? handle.close()
    }

    /// ADR-023 Amendment A5: the post-acquisition authorisation check, now **both** halves — the
    /// slot is still `transferId`'s *and* the session that authorised the request is still the live
    /// one. The decision itself is `BulkOperationGate.stillAuthorises`, pure and mirrored with
    /// Android, so it is unit-testable in `RideLinkCoreTests` even though this coordinator has no
    /// test target of its own (`ios/RideLink.xcodeproj` has exactly one native target — the gap
    /// Amendment A3 disclosed and this amendment inherits).
    ///
    /// A3 used `bulkGate.isOwner` alone here, reasoning that [onSessionBoundary] unconditionally
    /// invalidates the gate on every boundary. It does — but not at the same instant the live
    /// session moves. [onSessionBoundary] bumps `sessionEpoch`, then `await`s
    /// `bulkTransport.close()`, and only *then* calls `bulkGate.invalidate()`; throughout that
    /// `await` the gate still names this transfer while the epoch has already moved on, so gate
    /// ownership alone answers "yes, still authorised" for an operation that is already stale.
    /// Re-checking `authorisation` closes that window; the gate check stays, because it is what
    /// stops an operation acting after it has *lost the slot* to a fresher one.
    ///
    /// `livePeerSpki` is read **before** `sessionEpoch.current()` on purpose: reading the epoch
    /// first would let a boundary land inside the actor hop below and still compare against the
    /// pre-boundary epoch. The epoch read is synchronous and this type is `@MainActor`, so nothing
    /// can interleave between it and the caller acting on the answer.
    private func stillAuthorised(_ transferId: TransferId, _ authorisation: ProviderSessionContext) async -> Bool {
        let livePeerSpki = await controlSessionManager.currentPeerSpki
        return bulkGate.stillAuthorises(
            transferId: transferId,
            authorisation: authorisation,
            liveGeneration: sessionEpoch.current(),
            livePeerSpki: livePeerSpki
        )
    }
}

/// A tiny thread-safe counter, mirroring `ReceivedCounter` below. Since ADR-025 §1 it is read only
/// on `@MainActor`, and only by the provider-side operation fence (`serveTransferRequest` /
/// `stillAuthorised`, ADR-023 Amendments A3/A5); the inbound-dispatch use it was introduced for is
/// gone, because a frame now carries its own authorising generation.
private final class SessionEpoch: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Int64 = 0

    /// Called only from `onSessionBoundary()`, on `@MainActor` — invalidates whatever epoch was
    /// current, exactly like `OperationFence.supersede()`.
    @discardableResult
    func bump() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        value += 1
        return value
    }

    func current() -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}

/// A tiny thread-safe counter, so `DownloadChunkSink.onChunk` (called off the main actor, from
/// `TransferManager`) can safely accumulate a running byte total without racing the UI reads.
private final class ReceivedCounter: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Int64 = 0

    func add(_ n: Int64) -> Int64 {
        lock.lock()
        defer { lock.unlock() }
        value += n
        return value
    }
}

private struct DownloadChunkSink: ChunkSink {
    let handle: FileHandle
    let storage: CacheStorage
    let received: ReceivedCounter
    let onProgress: @Sendable (Int64) -> Void

    /// Throws when the write fails — a full disk included — so `TransferManager.fetch` stops reading
    /// at once and the `.part` is deleted (SEC-012). It used to swallow the failure and keep reading
    /// the rest of the file into a write that could not succeed.
    func onChunk(index: Int64, bytes: [UInt8]) async throws {
        try storage.appendChunk(handle, bytes: Data(bytes))
        onProgress(received.add(Int64(bytes.count)))
    }
}

private extension BulkFetchOutcome {
    var asTransferError: TransferError {
        switch self {
        case .ok: return .protocolError // unreachable: only read on a non-ok outcome
        case .notAuthorized: return .notAuthorized
        case .connectionLost: return .connectionLost
        case .ioError: return .ioError
        case .protocolError: return .protocolError
        }
    }
}

private extension PromoteResult {
    var asTransferError: TransferError {
        switch self {
        case .promoted: return .protocolError // unreachable: only read on a non-promoted result
        case .sizeMismatch: return .sizeMismatch
        case .hashMismatch: return .hashMismatch
        case .ioError: return .ioError
        }
    }
}
