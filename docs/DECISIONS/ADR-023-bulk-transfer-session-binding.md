# ADR-023 — Bulk transfer session binding, listener lifecycle and cache trust model

**Status:** Accepted · 5 September 2026

## Context

`PROTOCOL.md` §8.2 and `ARCHITECTURE.md` §8.3 already specify the transfer wire shape in full:
`TRANSFER_REQUEST → TRANSFER_OFFER(bulk_port, bulk_token) → chunked RLB1 frames on a second TLS
connection → TRANSFER_RESULT`, the bulk connection pinned to the control connection's
`identity_spki_sha256`, and a single-use, 30 s `bulk_token` as the first bytes on that connection.
[ADR-015](ADR-015-duplicate-connection-resolution.md)'s rejected-alternatives table already
establishes *why* the bulk plane is deliberately separate from the control connection's own
dedup/ownership rules: it is "authorised per transfer by a `bulk_token` … and must not inherit a
control connection's role."

None of that says how long the bulk listener lives, what ends a `bulk_token`'s validity besides
its own TTL, or what stops a transfer authorised under one control session from being honoured
after that session has died and a new one has taken its place. Phase 4's own requirements (a
reconnect must invalidate old transfer authorisation; a stale completion must not mutate a new
session's state; a token issued to one peer must not be replayable by another) need an explicit
answer, not an inferred one — this is exactly the shape of gap that produced the real bug behind
[ADR-019](ADR-019-connected-means-authenticated.md): a lower-layer success (there, a TLS
handshake; here, a socket presenting the right SPKI) quietly standing in for an authorisation
decision it does not by itself make.

Two smaller things are likewise unwritten anywhere: what makes a transferred file *trustworthy*
enough to hand to the player or to serve onward to a peer request, and a restatement — because
Phase 4 is the first place it has an operational rather than purely structural consequence — of
why `QuickId` can never appear anywhere in this design as transfer identity.

## Decision

**1. Bulk listener lifecycle — one per authenticated session, not one per transfer.** The bulk
TLS listener is opened lazily, the first time either side needs a transfer, on an ephemeral local
port, using the same identity key and certificate as the control connection
([ADR-017](ADR-017-identity-key-and-certificate.md)). It is closed synchronously whenever the
owning control session ends — `BYE`, a fatal `ERROR`, a reconnect that produces a new
`session_id`, or ordinary app teardown — and never outlives that session, never spans two
`session_id`s even for the same peer.

**2. Transfer/token issuance.** `transfer_id` is minted by the requester (fresh ULID, unpredictable,
never derived from `content_hash` alone). The provider mints `bulk_token` — 32 CSPRNG bytes — in
its `TRANSFER_OFFER`, holding it server-side in a table keyed by `(session_id, transfer_id)` with a
30 s TTL and single-use consumption. The token is delivered only inside the already-authenticated,
encrypted control channel and is never itself requestable or observable over the bulk connection.

**3. Session/generation binding is what makes a stale transfer inert.** Every row in the token
table, and every in-flight transfer-state entry, is tagged with the `session_id` active when it was
created. A bulk connection presenting a token, or a control message referencing a `transfer_id`, is
honoured only if the *current* `session_id` matches the one recorded at issuance. A mismatch is
`ERROR { code: "not_authorized" }` and the stale entry is discarded outright, never carried forward
into the new session. This is the concrete mechanism behind PROTOCOL §10 rule 4 ("transfers are not
resumed in V1") and behind the brief's requirement that a reconnect cannot let an old transfer
inject a completion into a new one, and that a token minted for one peer cannot be replayed by
another peer entirely (who in any case presents a different SPKI at the TLS layer — this makes that
protection explicit and layered rather than incidental).

**4. SPKI pinning is checked first, the token second — independently.** PROTOCOL §8.2 already
requires the bulk connection to close before the token is even read if its SPKI does not match the
control connection's. This ADR makes explicit that these are two independent checks, not one
standing in for the other: a correct SPKI without a valid, session-matched token is still refused,
and vice versa is not possible (the token cannot be read at all before the SPKI check passes).

**5. Never reuse a pairing-derived secret as `bulk_token`.** The SAS secret, the TLS exporter
output and any value derived from either has no path into `bulk_token` generation. `bulk_token` is
independently generated CSPRNG output, so compromising one secret's derivation cannot compromise
the other's — the same "distinct purposes, distinct lifetimes" discipline ADR-015 already applies
to `conn_tiebreak`/`session_id`/the discovery handle.

**6. Cache trust model.** A cache entry is *verified* — and only then playable or servable to a
peer's own request — once, in order: the full expected byte count has been received; the whole-file
SHA-256 computed **from the bytes as written to disk** (never from the bytes as received over the
socket) equals the requested `content_hash`; and the `.part` → final `rename()` has completed. A
cache-metadata row's verified flag is set exactly once, at commit, and the only way to unset it is
to delete the row entirely — there is no "re-verify to unset" path, because a corrupted promoted
file is a bug to be found and fixed elsewhere, not a state this design tries to repair in place.

**7. Content-serving consistency, without rehashing on every request.** A provider resolving
`content_hash` to bytes re-checks, before streaming, that the underlying row's last-known
size/modification signal has not changed since it was last confirmed to match that `content_hash`.
A detected change fails the request with `FILE_CHANGED` rather than serving bytes under an
assumption that may no longer hold. A full rehash on every single serve is not required: Phase 3's
lazy hashing job assigns `content_hash` once per stable file to begin with (ADR-005), so the only
real risk is a file edited or replaced on disk after indexing, which the cheap staleness check
catches.

**8. `QuickId` is never transfer identity, cache key, or dedup key — anywhere in this design.**
Restated here because Phase 4 is the first place a `QuickId` collision between two files with
different `content_hash` bytes has an operational consequence (two independently transferable
files, never merged) rather than only the data-model consequence [ADR-005 Amendment
A1](ADR-005-content-hash-track-identity.md) already fixed.

## Consequences

- One additional piece of session state per side: the token table plus a session tag on in-flight
  transfer state. It is small, in-memory only, and never persisted — consistent with the existing
  rule that bulk tokens have no log path and no durability.
- A control session tearing down mid-transfer always fails that transfer cleanly
  (`CONNECTION_LOST`) instead of leaving an orphaned, still-authorised bulk channel.
- Reconnect always requires a fresh `TRANSFER_REQUEST`/`TRANSFER_OFFER` round; no transfer
  authorisation survives a session boundary. This matches and extends PROTOCOL §10 rule 4: resuming
  would require authorisation scoped to the new session, at which point it is a new transfer, not a
  resumed one.
- Because the listener is per-session, sequential transfers within one session reuse it — concurrency
  is separately capped at one active transfer per session (an implementation choice, not a security
  property, and revisitable without touching this ADR).
- A verified cache entry survives session teardown and reconnect — it is independent of any
  session's transfer state — but the transfer that produced it does not. A repeated request for the
  same `content_hash` after a fresh connection is answered by the cache-hit path, never by opening a
  new bulk connection.

## Alternatives considered

| Option | Rejected because |
|---|---|
| One bulk listener per transfer, opened fresh per `TRANSFER_OFFER` and closed on completion | Unnecessary socket/certificate churn for several small transfers in one ride; the single-use `bulk_token` already gives per-transfer authorisation, so per-transfer socket lifetime buys no additional safety |
| Encode `session_id` directly into `bulk_token`'s bytes rather than a side lookup table | Turns a boring fixed-shape random blob into a structured value that has to be parsed and that risks leaking session-id length/format; a lookup table keeps the token itself meaningless on its own |
| Reuse the SAS secret or TLS exporter output as `bulk_token` | Explicitly ruled out by the brief and by the one-secret-one-purpose precedent already set for `conn_tiebreak`/`session_id`/the discovery handle |
| Rehash the whole file on every serve request regardless of change detection | Wasteful phone I/O (NFR-03) when `content_hash` is already guaranteed stable by Phase 3's lazy-hash job for an unchanged file; a cheap staleness check plus `FILE_CHANGED` covers the actual risk |
| Let a reconnect's new session inherit the old session's in-flight transfer state | Reintroduces exactly the "stale success implies authorisation" shape of bug ADR-019 fixed, just one layer up |

## Amendment A1 — 5 September 2026 — closure-audit hardening: this ADR's decisions, correctly implemented

**Status of the ADR: still Accepted.** The original Phase 4 pass built everything §1–§8 above describe and was CI-green on both platforms, but an independent closure audit found that several of this ADR's own decisions were not correctly wired into production code — the design was right; the implementation had gaps. Every item below is a code fix, not a design change; no wire shape, ADR decision, or protocol field moved.

**1. Live auth-generation lookup (§3), not a captured snapshot.** Both platforms' `serveTransferRequest` read `currentAuthGeneration` once and closed over that captured value for both `issueToken`/`issue` *and* the `currentGeneration` callback handed to `serve`/`BulkTransportManager.serve` — meaning a reconnect's generation bump during an in-flight `serve()` call was invisible to it, silently defeating this ADR's central "reconnect invalidates every outstanding token" claim. Fixed on both platforms: the generation is read fresh, independently, at issuance and again inside the `currentGeneration` closure at consumption time.

**2. Android bulk listener bound to session lifetime (§1), not left running.** `SharedLibraryCoordinator.onSessionBoundary()` cleared catalogue/queue state but never called `BulkTransportManager.close()`/`onNewGeneration()` — the bulk listener and its token table outlived every reconnect. iOS already called `bulkTransport.close()` on link loss but not on a fresh `.connected`; both platforms now close the bulk transport (listener + token table) on **every** session boundary (`Connected` and `LinkLost` alike), reopened lazily via `ensureListening()` the next time a transfer needs it — one explicit lifecycle owner, not calls sprinkled across the coordinator.

**3. Active transfer operation ownership.** Neither platform's `cancelDownload()` (or its Android/iOS equivalent) actually stopped the in-flight transfer — it mutated UI/queue state while the real `runDownload`/`fetch` coroutine or `Task` kept running, streaming bytes, and could still commit a "CANCELLED" transfer as COMPLETE. Fixed with an explicit operation-ownership primitive on both platforms — `core.transfer.OperationFence` (Kotlin) / `RideLinkCore.Transfer.OperationFence` (Swift), pure, mirrored, and unit-tested — that fences every `downloadStates` write behind a per-operation token: a superseded operation (cancelled, or invalidated by a session boundary) can never again mutate state, no matter how late its own cleanup runs. `BulkTransportManager.cancelActive()` / `TransferManager.cancelActive()` (new) force-close the socket the active `serve`/`fetch` call holds, so cancellation actually unblocks blocking I/O rather than merely requesting cooperative coroutine/Task cancellation. `.part` is deleted on both the cancelling and the session-boundary path, so a subsequent request for the same `content_hash` never races a still-writing old task.

**4. Session-bound cancellation (§3) reaches session loss too**, not just explicit user cancellation — `onSessionBoundary()`/the Android and iOS equivalents now cancel the active operation's `Job`/`Task`, force-close its bulk socket, and mark its state `FAILED{CONNECTION_LOST}` (a terminal state), exactly like an explicit cancel does for `CANCELLED`.

**5. Stale-result guard.** The `OperationFence` above is the concrete mechanism behind "old-session COMPLETE cannot mutate new session state" and "CANCELLED → COMPLETE is impossible" — both are now structurally impossible (a fence-token mismatch drops the write), not merely unlikely. Inbound `MANIFEST_*` handling gets the equivalent guard from a session-epoch value captured at message-dispatch time and re-checked once the handler actually runs — a plain generation counter's semantics on Android, a small lock-backed `SessionEpoch` counter on iOS (necessary there because the dispatch closure runs synchronously, off `@MainActor`, from `ManifestRelay`'s own actor, and cannot `await` back into `ControlSessionManager` to read a generation directly).

**6. One-active-transfer enforcement, iOS.** `TransferManager`'s own doc comment claimed actor isolation alone caps concurrency at one active transfer, "the way Android's `Mutex activeTransferMutex` does." That claim was wrong: Swift actors are reentrant across a suspension point, and `serve`/`fetch` both suspend repeatedly (`accept()`, every socket read/write) — a second, unstructured call could run its synchronous prologue while the first was parked at one of those `await`s. Fixed with an explicit `transferInProgress` gate, acquired/released synchronously with no `await` between check and set, so two overlapping calls cannot both win it; a second concurrent call is rejected outright rather than queued (this pass's chosen design — simpler than a hand-rolled async semaphore, and sufficient since Android's own cap is likewise "one active transfer," just enforced by blocking rather than rejecting).

**7. Peer `TRANSFER_CANCEL` (PROTOCOL §8.2) is now actually handled**, on both requester and provider roles. Production code on both platforms parsed `TRANSFER_CANCEL` but took no action on receipt and never sent one on local cancellation — cancellation relied entirely on "the bulk connection dropping," which nothing made happen. `cancelDownload()` now sends `TRANSFER_CANCEL{reason: "user_cancelled"}` to the peer; the provider-side handler force-closes the active bulk connection via `cancelActive()`, but only if the cancel names the `transfer_id` currently being served — a cancel for a stale, foreign, or already-finished transfer is a no-op.

**8. Cache-commit-then-report ordering (§6).** iOS's `runDownload` used `try? cacheRepository.commit(...)`, silently swallowing a metadata-commit failure and still sending `TRANSFER_RESULT{ok: true}` / marking the transfer `COMPLETE` — a state divergence between what the peer was told and what was actually persisted. Fixed to `try`/`catch`: a commit failure now routes to `FAILED`/`ok: false`, never `COMPLETE`. (Android's equivalent path had no `try`/`catch` at all, so a commit exception propagated uncaught — not a false-COMPLETE bug, but a different real one: it permanently wedged the one-active-transfer queue, since the cleanup that clears `activeDownload` never ran. Fixed the same way, with `runCatching` around the commit.)

**9. Sender-side max-transfer-size guard (PROTOCOL §8.2 / `TransferBounds.maxTransferSizeBytes`).** Both platforms' `serveTransferRequest` built and sent a `TRANSFER_OFFER` for a local file with no size check at all, relying entirely on the *receiver's* `TransferCodec.parseOffer` to reject an oversized offer after the fact — wasted round-trip at best, and (Android) a provider left holding the one-active-transfer slot for the full 30 s token TTL waiting for a requester that will never connect, starving every other transfer. Both platforms now check `sizeBytes <= TransferBounds.maxTransferSizeBytes` before constructing the offer at all.

**10. Bulk frame ordering (PROTOCOL §8.2's explicit `chunk_index`), not merely counted.** Both platforms' requester-side `fetch` counted arriving frames toward `expectedChunkCount` without checking that each frame's `chunk_index` was the exact expected next value, and stopped reading the instant the count was satisfied — never checking whether an unread, already-parsed leftover or an unread trailing byte on the wire represented one frame too many. Both now reject a duplicate, skipped, out-of-order, or extra chunk index as `PROTOCOL_ERROR`, and after satisfying the count, read once more expecting a clean provider-initiated close (EOF) — anything else is also `PROTOCOL_ERROR`. Whole-file SHA-256 verification remains the authoritative integrity check; this closes the framing-level gap PROTOCOL §8.2 describes but did not, until now, enforce.

**11. Bulk-token hardening.** `BulkTokenTable.issue` on both platforms silently overwrote any existing entry for a `transfer_id`, including a still-live, unconsumed one — a resent or replayed `TRANSFER_REQUEST` reusing an id could invalidate a token someone was about to present, with no signal why. Both platforms gained `tryIssue`, which returns "no token" instead of overwriting a live entry; production callers use it. Token comparison (`entry.token != presentedToken`) also moved to a constant-time compare on both platforms — low real-world severity (this check runs over an already TLS/SPKI-authenticated local link), but cheap and clean to fix, so it was.

**12. Cache-only playback ownership (brief §19, architectural).** Neither platform's Shared Library UI offered "Play" for a verified Phase-4 cache entry that was never imported into the Phase 3 library — only for a `content_hash` that also happened to match an imported row. Closed on both platforms without a second player, a second queue, or a fake imported-library row: `MusicCoordinator` gains a small, coordinator-local map from a freshly minted `LocalEntryId` to the cache file's location (`ExternalCacheSource`/its Swift mirror), populated only by `playExternalVerifiedCachedTrack`, and the existing `LocalQueue`/`Player` are used exactly as they are for an imported track. Provenance stays distinct — nothing is ever written to `LibraryRepository` for a cache-only play — and eviction now also protects whichever cache entry is currently playing (`activeCacheHash`, threaded into every `TransferCacheRepository.commit`'s `locked` set), closing the latent gap this feature would otherwise have reopened.

**13. `QuickId` used as SwiftUI row identity (§8's rule, iOS only).** `SharedLibraryView`'s `ForEach` keyed rows on `\.quickId.value` alone — this ADR's §8 and ADR-005 Amendment A1 both already establish that `QuickId` is a 128 KiB sample, not guaranteed unique, so two genuinely different manifest entries sharing one would silently collapse onto one SwiftUI row (undefined behaviour, per this codebase's own `LibraryView`/`MusicCoordinator` comments about the same class of bug). Fixed with `ManifestEntry.rowId` (`RideLinkCore`, pure, unit-tested): `quickId` composited with `contentHash` when present, so two entries sharing a `QuickId` but carrying different `ContentHash`es are provably distinct rows. Android's `SharedLibraryScreen` never had this bug — it iterates a plain `Column`, not a keyed lazy list.

**Confirmed already correct — no fix.** Two findings this audit checked came back negative: iOS's `SharedLibraryCoordinator.availability(for:)` already queries `TransferCacheRepository.isVerifiedCached` directly (a real DB read) rather than any session-scoped map, so persisted-cache availability across a process restart was already correct there; only Android's `SharedLibraryScreen` inferred cache state from session-scoped `DownloadState` and needed a persisted `verifiedHashes()`/`cachedHashes` fix. `TRANSFER_RESULT` handling (as opposed to `TRANSFER_CANCEL`, item 7 above) was already correct on both platforms — the requester trusts only its own verification, never a peer's reported result, matching PROTOCOL §8.2's design exactly.

**Documented, unchanged limitation — not a fix.** §7's staleness check (`size == indexed size`) cannot detect a same-size, different-content replacement of a local file after indexing. This is unchanged by this amendment: the whole-file SHA-256 verification on the receiving side still catches it before any bytes are trusted, so the cost of the gap is a wasted transfer attempt, never a corrupted cache — exactly the tradeoff §7 already accepted. Adding a stronger cheap signal (a stored modification time) would require a Phase 3 storage schema migration on both platforms, which this pass judged disproportionate to a gap with no integrity consequence.

**Deliberately not changed.** The wire format (§2's token shape, §3's session/generation binding rule, §6's cache-trust ordering, §7's staleness check) is exactly as this ADR already specified — every item above is a production bug against an already-correct decision, not a new decision. `docs/STATUS.md` §2u records the original implementation session; the closure-audit session that produced this amendment is recorded separately, distinguishing "CI-green" from "correct," per this project's own discipline (ADR-019's precedent).

## Amendment A2 — 7 September 2026 — a second closure-audit pass finds two coordinator/session-ownership gaps A1 itself did not close

**Status of the ADR: still Accepted.** A1 (above) was CI-green on both platforms and closed eighteen real findings, but a narrower, independent follow-up review — scoped to exactly two lifecycle/session-ownership questions A1 did not ask — found two more. Both are production bugs against this ADR's already-correct decisions, exactly like every item in A1; neither moves a wire shape, a protocol field, or this ADR's own §1–§8.

**Finding A — provider-side transfer ownership was a plain, unguarded var.** `serveTransferRequest` set a bare `activeServeTransferId = request.transferId` *after* minting a token and sending the offer, then launched `BulkTransportManager.serve`/`TransferManager.serve` in an unstructured `Task`/coroutine. Nothing stopped a second, concurrent `TRANSFER_REQUEST` from overwriting that var before the first request's `serve()` call had actually acquired the transport's own one-active-operation slot (Android's `activeTransferMutex`, iOS's `transferInProgress` gate) — so a peer `TRANSFER_CANCEL` naming the *first* transfer could arrive while the var pointed at the *second*, and be silently ignored (the real transfer keeps running, uncancelled), or a `TRANSFER_CANCEL` naming the second, not-yet-actually-serving transfer could reach `cancelActive()` and force-close the *first* transfer's real, unrelated socket — cancelling the wrong operation entirely. iOS's explicit `transferInProgress` gate (Finding E, A1) narrows this window but does not close it: the coordinator's own bookkeeping var is set before, not atomically with, that gate's acquisition. The same class of bug reaches across roles, not just within the provider role: `activeDownload` (requester) and `activeServeTransferId` (provider) were two independent, uncoordinated fields, even though both roles share the same single real bulk socket underneath (`BulkTransportManager`/`TransferManager`'s own mutex/gate already treats `serve` and `fetch` as one shared slot) — so a `cancelDownload()` racing an inbound `TRANSFER_REQUEST`, or vice versa, could call `cancelActive()` and close the *other* role's genuinely active socket.

**Finding A — fixed with one pure, mirrored ownership primitive, not a var.** `core.transfer.BulkOperationGate` (Kotlin) / `RideLinkCore.Transfer.BulkOperationGate` (Swift) is the single authoritative owner of the one bulk-operation slot a session may have active — `Requester(transferId, contentHash)` or `Provider(transferId, contentHash, peerSpki, sessionGeneration)`, never both. `tryAcquire` refuses outright whenever the slot is already held (by either role), so ownership can never be silently overwritten; `TRANSFER_CANCEL` routing (`handlePeerCancel`) asks `bulkGate.isOwner(transferId)` rather than trusting a var that may already be stale; `releaseIfOwner` is keyed on `transfer_id` alone (a fresh, unpredictable ULID per §2, never reused) and silently no-ops for anyone but the current holder, so a stale/late release from a superseded operation can never clear a fresher one — the same "late cleanup cannot mutate what superseded it" property `OperationFence` already gives transfer-state writes, applied here to ownership itself. `invalidate()` (called from `onSessionBoundary`, unconditionally, alongside `bulkTransport.close()`'s own force-close of whatever real socket was active) frees the slot no matter who holds it, so an old holder's own eventual cleanup finds nothing left to (mis)clear.

- **`serveTransferRequest`** now acquires the gate *before* ever sending a `TRANSFER_OFFER` or minting a token — a denied acquisition sends no offer at all (no wire shape exists for "busy," per this ADR's own §2 discussion of what the token table can and cannot express; the peer's own negotiation timeout resolves it, exactly as an unreachable peer would).
- **`cancelDownload`/`handlePeerCancel`** now call the transport's real `cancelActive()` only when `bulkGate.isOwner(transferId)` is true for the transfer named — never merely because a coordinator-level queue/bookkeeping var happens to match.
- **Cross-role exclusivity** (brief §17/§18; already the transport layer's own contract — see "concurrency is separately capped at one active transfer per session" above) is now enforced one layer up too: `pumpQueue` acquires the gate as `Requester` before ever sending a local `TRANSFER_REQUEST`, and simply leaves the head of `downloadQueue` queued (no new second queue) if the slot is already held by an active provider operation; the provider operation's own cleanup calls `pumpQueue()` again once it releases the slot, so a deferred local download resumes automatically. Neither role can "steal" `cancelActive()` from the other, because only one of them can ever hold the gate at a time.
- **Provider operation identity snapshots the peer/session that authorised it** (`peerSpki`, `sessionGeneration`) at acquisition time — a deliberately separate concept from the token table's own **live** generation re-check at consumption time (§3's "reconnect invalidates every outstanding token" guarantee), which this amendment leaves untouched.

**Finding B — inbound `TRANSFER_*` dispatch had no session-generation guard, unlike `MANIFEST_*`.** A1's Finding S added a live-generation capture-and-recheck to inbound `MANIFEST_*` dispatch (captured in the sink closure at message-dispatch time, off the wire; rechecked once the scheduled coroutine/Task actually runs) specifically to stop a session boundary from letting a stale message mutate the new session's state. `TRANSFER_*` dispatch (`TransferSink`/`TransferSinkAdapter`) never got the same guard: `TRANSFER_REQUEST`, `TRANSFER_OFFER`, `TRANSFER_PROGRESS`, `TRANSFER_RESULT` and `TRANSFER_CANCEL` were all dispatched to `handleTransferMessage` with no captured generation/epoch at all, so a message read off the wire under session A, but not actually processed until after a reconnect had already produced session B, could still run against session B's current peer SPKI/generation — the same "lower-layer success standing in for authorisation" shape ADR-019 already named, one layer up.

**Finding B — fixed by giving `TRANSFER_*` dispatch the exact same guard `MANIFEST_*` already had.** Android's `TransferSink` lambda now captures `controlSessionManager.currentAuthGeneration` at dispatch time, exactly like `ManifestSink`'s lambda; `handleTransferMessage(message, generation)` drops the message before touching `bulkGate`, `pendingOfferTransferId`, or any provider/requester state if that captured generation no longer matches the live one. iOS's `TransferSinkAdapter` now captures `sessionEpoch.current()` at dispatch time (the same lock-backed counter `ManifestSinkAdapter` already used, for the same reason: the dispatch closure runs synchronously, off `@MainActor`, from the relay's own actor, and cannot `await` back into `ControlSessionManager` to read a generation directly); `handleTransferMessage(_:epoch:)` drops the message on a mismatch. Applying the guard once, at the top of `handleTransferMessage`, before the `switch`, covers every `TRANSFER_*` variant uniformly — a stale `TRANSFER_REQUEST` cannot be served under the new peer's SPKI/generation, a stale `TRANSFER_OFFER` cannot satisfy a new session's pending request (structurally: it is dropped before `onOfferReceived` ever runs), and a stale `TRANSFER_CANCEL` cannot cancel a new session's transfer.

**Bulk concurrency contract, made explicit rather than left implicit.** This ADR's own Consequences section already states it: "concurrency is separately capped at one active transfer per session... an implementation choice, not a security property." `BulkTransportManager`'s `activeTransferMutex` and `TransferManager`'s `transferInProgress` already enforced this **across both roles** at the transport layer (one shared mutex/gate guards both `serve` and `fetch`) — Finding A's cross-role gap was that the *coordinator* layer had no equivalent single owner, only two independent per-role vars. `BulkOperationGate` closes that gap without changing the contract: one bulk operation total per session, requester or provider, never both, exactly as this ADR's own text already said.

**Tests.** `core.transfer.BulkOperationGateTest` (Android, 9 cases) / `RideLinkCore.Transfer.BulkOperationGateTests` (iOS, 9 cases) are pure, deterministic proofs of every ownership/cancel-routing/cross-role property above — no coroutines, no sockets, no timing — mirroring exactly how `OperationFenceTest`/`OperationFenceTests` already prove the sibling transfer-state-write fence, and for the same reason this ADR's own A1 disclosed: a dedicated `SharedLibraryCoordinator`-level real-TLS integration test remains **not** written, for the identical, already-disclosed reason (app/platform-target test source sets do not expose the real-TLS test harness living in `network`'s/`RideLinkPlatform`'s own test source sets, without a `testFixtures`/separate-test-target export this pass again judged disproportionate to build correctly under its own time budget — the same call A1 made, restated rather than silently repeated). Findings A and B are therefore verified by: (a) code inspection against the fix, (b) the pure `BulkOperationGate` unit tests proving the ownership primitive itself is correct, and (c) full Debug/Release builds succeeding on both platforms with the complete existing test suite re-run clean. `docs/STATUS.md` §2w records this session in full, including exact test counts and gate results.

## Amendment A3 — 7 September 2026 — a third, narrower closure-audit pass: async continuation after dispatch, and transport cancellation ordering

**Status of the ADR: still Accepted.** A2 (above) was CI-green on both platforms and closed two real coordinator/session-ownership gaps neither A1 nor the original implementation asked about. A third, independent, deliberately narrow follow-up — scoped to exactly two further lifecycle/session-ownership questions — found two more. **A2's own Findings A and B are unchanged and not re-litigated here; this is a strict continuation of the same audit lineage.** Stated plainly, for anyone reading this ADR's amendments in order: **A2 fixed dispatch-time/session ownership — the guard that stops a message from a superseded session ever being *acted on in the first place*. A3 closes async continuation after dispatch — the guard that stops a message that *was* legitimately accepted at dispatch time from being honoured by resources acquired *after* a session boundary has since moved on — plus transport cancellation ordering on iOS, a separate but related race in the same lifecycle.**

**Finding A — the dispatch-entry generation/epoch check protects only the instant of dispatch, not what `serveTransferRequest` does afterward.** A2's Finding B fix captures `controlSessionManager.currentAuthGeneration` (Android) / `sessionEpoch.current()` (iOS) once, in the `TransferSink`/`TransferSinkAdapter` closure, at the moment a `TRANSFER_REQUEST` is read off the wire, and checks it once, at the top of `handleTransferMessage`, before the `switch`. That is correct and remains unchanged. What A2 did not ask is what happens *inside* `serveTransferRequest` itself, which is not a single atomic step: it suspends at `contentResolver.resolve()`, at several further points reading `currentPeerSpki`/`currentAuthGeneration` (on iOS, each of these is itself an actor hop and therefore a real suspension point, even before `resolve()` is reached), at `bulkTransport.ensureListening()`, and at `controlSessionManager.transfer.send()`. A session boundary landing inside any one of these was never re-checked. Since `onSessionBoundary()` unconditionally frees `BulkOperationGate` (`bulkGate.invalidate()`) and moves the live generation/peer on, a stale request dispatched under session A — legitimately, correctly admitted past A2's guard — could resume mid-flight, acquire the now-free gate, reopen or reuse the bulk transport, mint a token under the *live* (now session-B) generation, and send a `TRANSFER_OFFER` to whichever peer is connected now. Depending on timing this could mean old peer A's requested file being offered/served to peer B, under B's own live authorisation — an authorisation-bypass shape, not merely a state-consistency one, and the same "a lower-layer success standing in for authorisation" pattern this ADR's own Context section already traces back to ADR-019.

**Finding A — fixed with a provider-operation authorisation context, revalidated at every suspension point after dispatch.** `core.transfer.ProviderSessionContext` (Kotlin) / `RideLinkCore.Transfer.ProviderSessionContext` (Swift) is a small, pure, mirrored value: the generation (Android) or epoch (iOS) *and* the peer SPKI that authorised a provider operation, captured once, at the same instant `handleTransferMessage`'s own dispatch-entry check already passed — this is the **authorising** generation, deliberately distinct from whatever `controlSessionManager.currentAuthGeneration` reads **live** at any later instant. `isStillCurrent(liveGeneration, livePeerSpki)` is checked immediately after `contentResolver.resolve()` returns — the primary gap this amendment closes, and the one most likely to matter in practice, since content resolution is genuine I/O. Every suspension point *after* `BulkOperationGate.tryAcquire()` succeeds — `ensureListening()`, immediately before minting the bulk token, immediately before sending `TRANSFER_OFFER`, and as the first statement of the launched coroutine/Task that finally calls `serve()` — instead checks `bulkGate.isOwner(transferId)`. This is a deliberate simplification, not a weaker check: `onSessionBoundary()` unconditionally calls `bulkGate.invalidate()` on *every* boundary, and a `transfer_id` is a fresh, unpredictable ULID minted by the requester and never reused (§2), so once an operation has acquired the gate, "do I still own my own slot" is an exactly equivalent, and strictly cheaper, way of asking "has a session boundary happened since I acquired" than re-deriving and re-comparing generation and peer SPKI again at each step. The live-generation double-read this ADR's §3 and A1 already require — once at token issuance, again, independently, inside the token table's own consumption check — is untouched by this amendment: `ProviderSessionContext`'s check is a new, additional, outer authorisation guard, layered on top of that live re-read, never a substitute for it.

**Why comparing peer SPKI in `ProviderSessionContext` is defence in depth, not a second independent signal.** Both platforms' `activateAuthenticatedSession` strictly increases the generation counter on *every* activation — including a reconnect that re-authenticates the *same* peer — so within one generation the live peer identity cannot change. `isStillCurrent` compares both anyway, because the comparison is free and this pass's brief asked for it explicitly, but the class does not rely on the invariant holding to be correct: it is simply never able to observe it fail. This invariant is the concrete answer to the question this ADR's own §3 leaves implicit — a generation bump is both necessary and sufficient to detect any change of authenticated peer, on both platforms, by construction.

**Finding B — iOS's manager-wide transport cancellation could close a socket that no longer belonged to the operation it was meant to cancel, CRITICAL.** `SharedLibraryCoordinator.cancelDownload`/`handlePeerCancel` scheduled `Task { await transport.cancelActive() }` and then, in the very next statement, synchronously released `BulkOperationGate` — without awaiting that Task. Because `TransferManager` is a Swift `actor` with a single, un-scoped `activeSocket` var, a second operation (B) could acquire the now-free gate and start its own `serve`/`fetch` call — setting `activeSocket` to its own socket — entirely before the first operation's (A's) merely-*scheduled*, not-yet-run cancellation Task actually reached the actor. When that stale Task finally did run, the old, manager-wide `cancelActive()` had no way to tell whose socket it was about to close: it simply closed whatever `activeSocket` was current by then, which by that point could be B's. The identical shape existed one level up, in `onSessionBoundary`: `Task { await transport.close() }` was scheduled and immediately followed by the synchronous `bulkGate.invalidate()`, so a brand-new session's `ensureListening()`/`serve()` could start using the transport before the *old* session's `close()` had actually finished tearing it down — and `close()`'s own unconditional teardown could then close the *new* session's freshly opened listener or socket instead of the old one it was meant for.

**Finding B — fixed with two changes, both on iOS.**

1. **`TransferManager` cancellation became operation-aware.** A new `activeTransferId: TransferId?` is set together with `activeSocket` wherever `serve`/`fetch` assigns it, and cleared together with it in the same `defer`. The manager-wide `cancelActive()` is replaced by `cancelActive(transferId:)`, which closes the socket only if `activeTransferId` still names the transfer the caller actually meant to cancel: `guard activeTransferId == transferId else { return }`. A stale, late-running cancellation for an operation that has already finished (and been superseded by a different `transfer_id`) is now structurally a no-op, regardless of how much later it actually executes on the actor — the correctness no longer depends on ordering between the coordinator's gate release and the transport's own cancellation Task at all. `close()` keeps a separate, internal, unconditional `forceCloseActiveSocket()` — a session boundary legitimately tears down whatever is live, no matter whose it is, and `cancelActive(transferId:)` calls the same internal helper only after its own guard passes. `fetch()` (the requester role) previously had no `transferId` parameter at all — it gained one, so `activeTransferId` tracking, and therefore this same protection, applies uniformly to both roles, matching how `BulkOperationGate` already treats requester and provider as one shared slot.
2. **`SharedLibraryCoordinator.onSessionBoundary` became `async`, and its `bulkTransport.close()` call is now `await`ed to completion before `bulkGate.invalidate()` runs and before `requestCatalogue()` or any other new-session activity can begin.** This is threaded through `handleConnected()`/`handleLinkLost()` (both now `async`) and up into `SessionCoordinator.applySideEffects`/`handleControlEvent` (both now `async`) at the one call site inside the ordered control-event consumer loop (`for await event in events.stream { await self?.handleControlEvent(event) }`) — no other call site exists. No `sleep`, no polling: this is a real, structural awaited-ordering fix. Once `onSessionBoundary` returns, the old session's transport teardown has provably finished, so no newer session's transport activity can ever be torn down by a leftover old-session close.

**Android's equivalent transport-close call needed no change — confirmed, not assumed.** `BulkTransportManager.close()`/`cancelActive()` are plain synchronous, non-suspending functions, called directly (not via `scope.launch`) from `onSessionBoundary()`. By the time control returns from that call, the socket is already closed — there is no scheduling gap for a second operation to interleave through, and no unstructured `Task` whose completion order relative to `bulkGate` release is left to chance. This was verified by reading `BulkTransportManager.close()`'s implementation, not assumed from Android's general absence of `Task`-style unstructured concurrency.

**Bulk-token rule, unweakened.** Nothing in this amendment touches §3's live-generation double-read (issuance and, independently, consumption), single-use consumption, the 30 s TTL, SPKI-checked-before-token, or constant-time token comparison (A1). `ProviderSessionContext` is an additional, outer authorisation guard around the *coordinator's* decision to acquire resources and emit onto the wire at all — it is not, and must never become, a replacement for the token table's own live checks.

**Coordinator-level test seam — closed on Android, disclosed as structurally harder on iOS.** A1 and A2 both disclosed the same gap: no `SharedLibraryCoordinator`-level test exists on either platform because the real-TLS test harness lives in each platform's lower-level test source set, not exposed to the app-layer tests without extra plumbing neither pass judged worth its build-correctness risk at the time. This amendment closes that gap for Android: `android/app/src/main/kotlin/com/ridelink/app/library/TransferPorts.kt` introduces three narrow interfaces (`ContentResolverPort`, `BulkTransportPort`, `TransferSessionPort`, the latter's `manifest`/`transfer` properties themselves typed as two further small interfaces, `ManifestChannelPort`/`TransferChannelPort`, because `ManifestRelay`/`TransferRelay` have `internal` constructors invisible outside `network`) — exactly `SharedLibraryCoordinator`'s own call surface on `LocalContentResolver`/`BulkTransportManager`/`ControlSessionManager`, nothing more. Zero-behaviour-change adapter classes wrap the three real production instances at `AppContainer`'s one construction call site; no other production code changed. `SharedLibraryCoordinatorProviderAuthorizationTest` then builds a real `SharedLibraryCoordinator` against fakes implementing these interfaces, uses a `CompletableDeferred`-gated `contentResolver.resolve()`/`ensureListening()` and `kotlinx-coroutines-test`'s `StandardTestDispatcher` to land a real session boundary — a bumped generation, a changed peer, and a real `ControlEvent` fired through the fake's own event flow, driving the coordinator's actual, private `onSessionBoundary()` — deterministically inside each suspension point `serveTransferRequest` passes through, and asserts nothing escapes to the new session: no gate acquisition, no token, no offer, no `serve()` call.

iOS's version of this gap turned out to be structurally harder than a plumbing question: `ios/RideLink.xcodeproj` has exactly **one** native target, `RideLink` — there is no XCTest target wired to `ios/RideLink/*.swift` sources at all, so no in-process test of the real `SharedLibraryCoordinator` class is possible on iOS without first hand-adding a new Xcode test target to `project.pbxproj`. That edit was judged disproportionately risky for a closure-audit amendment: a malformed native-target or build-configuration insertion in a hand-edited `.pbxproj` can silently corrupt the entire iOS build, which is a strictly worse outcome than a disclosed test gap, and doing it well would itself be the kind of large, disproportionate architectural change this ADR's own A1/A2 already declined for the smaller ask of exposing a test harness across a module boundary. Finding A's fix on iOS is therefore verified by: (a) code inspection against the identical design already proven correct by Android's real coordinator test, (b) the pure `ProviderSessionContext` unit tests on both platforms proving the authorisation-decision primitive itself is correct, and (c) the complete existing build/test suite passing clean on iOS, including real unsigned Debug and Release simulator builds. Finding B's fix, unlike Finding A's, needs no coordinator at all to test meaningfully — it lives entirely in `TransferManager`, which already has a full real-loopback-TLS test target (`RideLinkPlatformTests`) — so it is fully covered by two new deterministic tests there: one proving a delayed, `transferId`-scoped cancellation for a finished transfer cannot close a later, unrelated transfer's real socket, and one proving `close()` has genuinely finished all teardown (old listener gone, old socket gone) by the time its `await` returns, which is exactly the precondition `onSessionBoundary`'s new awaited ordering depends on.

**Tests.** Android: `core.transfer.ProviderSessionContextTest` (5 cases, pure) and `app.library.SharedLibraryCoordinatorProviderAuthorizationTest` (5 cases, a real coordinator-level suspension-boundary proof, no sleeps). iOS: `RideLinkCore.Transfer.ProviderSessionContextTests` (5 cases, pure, mirroring the Android suite exactly) and two new cases in `RideLinkPlatformTests.TransferManagerTests` (`testADelayedCancelForAFinishedTransferCannotCloseALaterOnesSocket`, `testCloseCompletesFullyBeforeReturningSoANewListenerWorksImmediatelyAfter`), both real-loopback-TLS. All of A1's and A2's existing tests re-run clean alongside these. `docs/STATUS.md` §2x records this session in full, including exact test counts, stress-run results (60 consecutive runs of every new suite, zero failures, on both platforms), and gate results from a genuinely clean build state (`.build` directories and Xcode DerivedData deleted before the final verification pass).

## Amendment A4 — 7 September 2026 — a fourth closure-audit pass: provider framing, an inert eviction lock, post-supersede storage work, and an unbounded bulk accept

**Status of the ADR: still Accepted.** A3 (above) was CI-green on both platforms. A fourth, independent audit re-derived every one of the previous three amendments' findings from the current production code rather than from their own descriptions, confirmed each is genuinely fixed, and then found four more. As with A1–A3, every item below is a production bug against this ADR's already-correct decisions: **no wire shape, protocol field, bound, or §1–§8 decision moves.** The audit's negative results are recorded at the end, because "we checked and it was already right" is evidence too.

**Finding T — the provider could emit more frames than the `chunk_count` it had just promised, CRITICAL on Android.** `TRANSFER_OFFER` declares `chunk_size` and `chunk_count = ceil(size_bytes / chunk_size)` (PROTOCOL §8.2), and A1's Finding K made the *requester* enforce both: every frame's `chunk_index` must be the exact next expected value, and a frame past `chunk_count` is a `PROTOCOL_ERROR`. Nothing made the *provider* honour the same numbers. Both platforms built one wire frame per single `read` of the source:

- Android's chunk source did `stream.read(buffer)` once per frame. `InputStream.read` is only ever obliged to return *some* bytes rather than the buffer's worth, and `ContentResolver.openInputStream` over a `content://` document — which is exactly how a Phase 3 library track is opened on Android — routinely short-reads. A short read anywhere before the end of the file therefore produced *more, smaller* frames than the count already sent on the wire, every one of them past index `chunk_count - 1` by the end, and A1's own (correct) requester check rejected the whole transfer as a `PROTOCOL_ERROR`. **A1's Finding K hardening is what turned this from a silent size/hash-mismatch failure into a deterministic protocol failure; it did not cause it, but it did make it total.** The regression test measures 103 frames where 10 were declared.
- iOS's used `FileHandle.read(upToCount:)`, whose contract says the same thing in its own name. In practice a regular file inside the app container returns the full request, so this was latent rather than active there — a distinction this amendment records rather than glosses, because the contract, not today's observed behaviour, is what the fix is written against.

**Finding T — fixed on both sides of the frame boundary.** The chunk source now fills each frame to exactly `chunk_size` (looping until full or EOF; the last frame is the remainder), so the frame count is `ceil(size / chunk_size)` by construction — the number already promised. Each platform's source also became a named, testable type in the module that owns `ChunkSource`: `com.ridelink.network.transfer.InputStreamChunkSource` and `RideLinkPlatform`'s `FileChunkSource`. The latter is a **move**, out of `SharedLibraryCoordinator`'s file: as a `private struct` in the app target it could not be tested at all, for the same reason A3 recorded (`ios/RideLink.xcodeproj` has no test target over `ios/RideLink/*.swift`), and it belongs next to `TransferManager` and `ChunkSource` regardless. Separately, and independently of the source, `serve` on both platforms now takes the `expectedChunkCount` its caller already put in the offer and **refuses to write frame `chunk_count`** — mirroring the bound `fetch` already enforces from the receiving side. That second half is what makes the invariant structural rather than dependent on every present and future `ChunkSource` being well-behaved: a source that outruns its declared count (a short read, or a local file that grew between §7's size check and the open) now fails as the provider's own `IO_ERROR` instead of as the peer's protocol violation.

**Finding U — Finding I's cache-eviction lock was inert on Android, HIGH.** A1's Finding I closed the gap where committing a new cache entry could evict the file the player currently had open, by threading `MusicCoordinator`'s active cache hash into every `TransferCacheRepository.commit`'s `locked` set. On Android that hash was published as `_queueState.map { … }.stateIn(scope, SharingStarted.WhileSubscribed(), null)` and consumed by `AppContainer` as `.value`. Under `WhileSubscribed` the upstream flow is only collected while a collector exists — and **nothing in the app ever collected this one**; no screen displays it, and its single consumer reads `.value` directly. The flow therefore returned its initial `null` for the entire life of the process, every `locked` set was empty, and the protection A1 believed it had added never once applied. This is the failure mode a synchronous read of live state cannot have, so the fix removes the flow rather than changing its sharing policy: `activeExternalCacheHash()` is now a function over `_queueState.value`, and the registry behind it is `com.ridelink.app.music.ExternalCacheSources` — extracted so the property is unit-testable without constructing a `MusicCoordinator` (which needs Android-only collaborators), and backed by a `ConcurrentHashMap` because the writer (`MusicCoordinator`'s scope) and the reader (`SharedLibraryCoordinator`'s transfer coroutine) are genuinely different dispatchers, which the previous plain `mutableMapOf` made a data race as well as a stale read. **iOS needed no change and got none:** its `activeExternalCacheHash` was already a plain computed property reading live state, exactly the shape Android has now adopted — the same asymmetry A1 recorded for `availability(for:)`, and in the same direction.

**Finding V — a superseded transfer operation still performed storage work, HIGH.** A1's `OperationFence` makes a cancelled or session-superseded operation's *state writes* inert, and that is genuinely airtight. What it never covered is the storage work `runDownload` does around those writes — `cacheStorage.deletePart(hash)`, `cacheStorage.promote(...)`, `cacheRepository.commit(...)` and the outbound `TRANSFER_RESULT` — none of which consults the fence, and all of which are keyed on nothing but `content_hash`. The reachable consequence: an operation whose bytes had all already arrived returns `OK` from `fetch` the moment the socket is force-closed, and then walks straight on through promote → commit → `TRANSFER_RESULT{ok: true}` for a transfer whose session had already ended, publishing a verified cache entry and telling a peer "ok" under an authorisation that no longer existed. `onSessionBoundary()` made this worse on both platforms by *ordering*: it force-closed the transport — which is precisely what lets the parked operation resume — **before** superseding the fence, and cancelled the operation only in a coroutine it had merely `launch`ed (Android) or after an intervening `await` (iOS), so the cancellation arrived far too late to stop anything.

**Finding V — fixed with a fence check before any storage work, plus the ordering.** `runDownload` on both platforms now re-checks `transferFence.isCurrent(opToken)` once, immediately after `fetch` returns and **before** the `deletePart`/`promote`/`commit`/`TRANSFER_RESULT` block, and returns outright on a mismatch. `onSessionBoundary()` on both platforms now supersedes the fence (and, on iOS, resumes the pending-offer continuation and cancels the task) **before** closing the transport, so the fence is already superseded at the instant anything can resume — making the ordering a property of the code rather than of which continuation the runtime happens to schedule next. Android additionally moved its `.part` stream close into a `finally`: a cancelled `Job` throws `CancellationException` out of `fetch`, which previously skipped the close entirely and leaked one file descriptor per cancelled transfer.

**Finding V's `.part`-deletion sub-case is a false positive on both platforms, and is recorded as one.** The audit's original hypothesis was stronger than the truth: that a superseded operation's own `deletePart(hash)` could delete the `.part` file a *newer* operation for the same `content_hash` had already begun writing (brief §18's one-writer rule). It cannot, and the reason is not the fence. On the user-cancellation path `cancelDownload` cancels `activeDownloadJob` **before** it force-closes the socket, and every storage call `runDownload` makes afterwards is a cancellable `suspend` function — so the resumed operation unwinds on `CancellationException` instead of continuing, and never reaches the storage work at all. A different mechanism from the fence, arriving at the same guarantee. `SharedLibraryCoordinatorCancellationTest` pins that statement ordering deliberately, because reversing those two lines would reintroduce Finding V on the cancellation path. The confirmed half of Finding V is reachable specifically through `onSessionBoundary()`, whose `close()` runs *before* any cancellation, which is why that path — and not user cancellation — is what this amendment reorders.

**Confirmed already correct — checked against current code, no fix.** Every finding this pass re-derived from A1, A2 and A3 is genuinely implemented as those amendments describe: the live-generation double-read at issuance and, independently, inside the token table's consumption check (`{ controlSessionManager.currentAuthGeneration }` / `{ await manager.currentAuthGeneration }` are real lambdas over live state on both platforms, not captured values); `bulkTransport.close()` on every session boundary; `OperationFence`-guarded state writes; `BulkOperationGate` as the single cross-role ownership owner; `ProviderSessionContext` re-validated after `resolve()` and `bulkGate.isOwner` at every later suspension point; iOS's explicit `transferInProgress` gate and `transferId`-scoped `cancelActive`; the requester-side `chunk_index` and extra-frame checks; constant-time token comparison and `tryIssue`'s refusal to overwrite a live entry; sender-side `maxTransferSizeBytes`; `ManifestEntry.rowId`; commit-before-COMPLETE ordering; and `TransferCacheRepository.open`'s fail-closed handling of a verified row whose file has vanished. Two further items were checked and found correct that no earlier amendment named: `chunk_count` cannot overflow `Int` (2 GiB ÷ 64 KiB = 32 768 chunks), and `serveManifestRequest`'s `manifest_revision` is **not** the constant `1` this audit's brief expected — it is a real counter incremented whenever the generated entry set differs from the last one served, which is the correct V1 behaviour for full snapshots (see below).

**`manifest_revision` and `since_revision` — correct V1 simplification, documented rather than changed.** Both platforms send `MANIFEST_BEGIN { kind: FULL }` with a monotonically increasing `manifest_revision` and ignore the requester's `since_revision`. ADR-013 permits exactly this: deltas are specified so that they *can* exist, and PROTOCOL §8.1's receiver rules already require a receiver to accept a full snapshot at any time. Sending a full snapshot in response to a `since_revision` request is therefore correct, not merely tolerated — it is the "restarting is always safe and always from the beginning" case §8.1 rule 10 already names. No delta sync was invented for this amendment.

**`TransferError.DISK_FULL` is reserved, not operationally distinguished in V1.** It exists in the mirrored domain model and in `TransferReducer`'s table, and **no production path can produce it**: a full disk surfaces as an `IOException`/thrown write, which both platforms' `fetch` reduce to `IO_ERROR`, and the receiver's whole-file re-hash from disk (§6) catches the resulting truncation regardless. Distinguishing it would mean parsing platform errno/`NSError` domains for a category with no distinct recovery behaviour — the user action is the same either way. Recorded here so the enum is not read as a capability the code has: `DISK_FULL` is reachable only through the reducer's own vectors, deliberately.

**`TransferReducer` integration is tech debt, not a blocker.** `docs/STATUS.md` already records openly that both app coordinators drive transfer state procedurally rather than through the pure mirrored `TransferReducer`, which remains vector-pinned but production-unused. This pass classified that deliberately and left it: the terminal-state invariants the reducer exists to guarantee (`CANCELLED`/`FAILED`/`COMPLETE` are terminal for one operation generation; a superseded operation can never mutate a fresher one) are enforced instead by `OperationFence` plus, as of this amendment, the storage-work check above — and are directly tested at coordinator level on Android. Routing state through the reducer as well would create a second state machine over the same transitions, which is precisely what this project's own rules forbid; doing it *instead* would be a Phase 4 rewrite this closure audit has no mandate for. The honest position is that the invariant is held, by a different and tested mechanism than the one originally designed for it.

**§7's staleness check is unchanged, and its limitation is unchanged with it.** A same-size, different-content replacement of a local library file after indexing still passes `size == indexed size` and is still served as the requested `content_hash`. A1 already declined to fix this and this pass re-examined the decision rather than inheriting it: there is genuinely no stronger cheap signal *stored* — the Phase 3 `TrackEntity` keeps `indexedAtMonoUs`, a monotonic value that cannot be compared against any filesystem timestamp — so closing it means either a Phase 3 storage-schema migration on both platforms or re-hashing the whole file before every serve, and the cost of the gap remains one wasted transfer, never a corrupted cache, because the receiver re-hashes from disk before trusting a byte. The conclusion is the same as A1's; what is new is that iOS is effectively immune rather than merely untested, since its library file is an app-container import-copy (ADR-009) that nothing outside this app can replace, which makes this an Android-only gap in practice.

**Finding W — the provider's bulk `accept()` was unbounded, so an abandoned negotiation stalled every transfer in both directions for the rest of the session, HIGH.** This one was found by *investigating a test failure rather than dismissing it*: a 1-in-60 stress flake in `BulkTransportManagerTest`, which turned out to be a symptom of a real production bug and not test noise. `BulkTransportManager.serve`/`TransferManager.serve` call `listener.accept()` with no bound at all, while holding the single one-active-transfer slot (`activeTransferMutex` / `transferInProgress`) and, one layer up, the coordinator's `BulkOperationGate`. A requester that takes a `TRANSFER_OFFER` and then never dials — cancelled between offer and fetch, or its own `connect` failed, or simply a buggy peer — leaves that `accept()` parked. `cancelActive()` cannot rescue it, and the reason is structural: `activeSocket`/`activeTransferId` are assigned only *after* `accept()` returns, so at that moment there is nothing for cancellation to close and (on iOS) nothing for its `transferId` guard to match. Because the gate is cross-role and refuses every acquisition while held, the local requester's own queued downloads cannot start either, and no new inbound `TRANSFER_REQUEST` can be served — so nothing generates the connection that would unblock the accept. **The stall clears only at the next session boundary,** when `close()` tears the listener down and the parked accept finally throws.

This is a gap between this ADR's own §2 and the code implementing it: the `bulk_token` has a 30 s TTL precisely so that authorisation cannot outlive a stalled negotiation, and A1's own item 9 reasoned in terms of "a provider left holding the one-active-transfer slot for the full 30 s token TTL." The accept side never enforced that bound, so the real figure was not 30 s but "until reconnect."

**Finding W — fixed by bounding the bulk accept, and only the bulk accept, by the token TTL.** `ControlListener.acceptWithin(timeoutMs)` (Kotlin) and `ControlListener.accept(timeoutMs:)` (Swift) are new, **opt-in** entry points; the control plane keeps calling the unbounded `accept()`, which is correct for it — a control listener legitimately waits indefinitely for its peer to appear, while a bulk listener is answering an offer whose authorisation expires. Both `serve` implementations now pass 30 s, the same bound `BulkTokenTable` already enforces on the token itself, and both already treat the resulting failure as `IO_ERROR`, so no new failure path appears anywhere. Two platform-specific notes, because the mechanisms differ: Android sets `ServerSocket.soTimeout` around the `acceptOne` call and restores `0` in a `finally` — a socket-level bound, deliberately, because `ServerSocket.accept()` is blocking and a coroutine `withTimeout` would abandon a still-running accept on an I/O thread rather than actually end it. iOS gives each parked waiter an id so a bounded waiter's timeout resumes *its own* continuation and never another's; every mutation of the waiter queue already happens on `ControlListener`'s serial queue, so a timeout and an arriving connection cannot both resume the same waiter.

**Tests.** Android: `network.transfer.InputStreamChunkSourceTest` (4 cases, pure — measured at 103 frames against 10 declared before the fix), one new real-loopback-TLS case in `BulkTransportManagerTest` for the provider frame cap, `app.music.ExternalCacheSourcesTest` (6 cases, pure), and `app.library.SharedLibraryCoordinatorCancellationTest` (4 cases, a real coordinator-level proof over a real `CacheStorage`, using `StandardTestDispatcher` and a `CompletableDeferred`-gated `fetch`, no sleeps). iOS: `RideLinkPlatformTests.FileChunkSourceTests` (5 cases) and one new real-loopback-TLS case in `TransferManagerTests` for the provider frame cap. Finding W adds `network.transfer.ControlListenerAcceptTimeoutTest` (3 cases) and one `BulkTransportManagerTest` case on Android, and `RideLinkPlatformTests.ControlListenerAcceptTimeoutTests` (2 cases) on iOS — the bound proven with a short timeout rather than the production 30 s one, plus the two properties that make it safe to share this listener class with the control plane: the bound is opt-in, and one waiter's timeout never disturbs another's. **Every new regression was verified to fail against the pre-fix code before being accepted** — including confirming that the fence check, not the `onSessionBoundary` reordering, is the half the coordinator test actually discriminates; the reordering closes a genuinely multi-threaded window that a single-threaded test scheduler cannot express, and that is stated in the test rather than implied to be covered. The iOS coordinator-level gap A3 disclosed is unchanged and undiminished: `ios/RideLink.xcodeproj` still has exactly one native target, so Finding V's iOS fix is verified by code inspection against the identical design Android's real coordinator test proves, plus the full existing suite. `docs/STATUS.md` §2y records this session in full.

## Amendment A5 — 7–8 September 2026 — a fifth, deliberately narrow pass: three lifecycle races A4's own fix documented but did not close

**Status of the ADR: still Accepted.** A4 (above) was CI-green on both platforms. A fifth pass, scoped
to exactly three lifecycle questions and nothing else, confirmed all three are real and fixed them.
As with A1–A4, every item below is a production bug against this ADR's already-correct decisions:
**no wire shape, protocol field or bound moves.** Two of the three were *named* by A4 itself — it
wrote down that `cancelActive()` could not rescue a pre-accept `serve`, and chose a 30 s timeout as
the mitigation. This amendment closes the underlying gap and keeps that timeout as defence in depth.

**One decision text is narrowed, and it is called out rather than folded in.** §1's "one bulk
listener per authenticated session, not one per transfer" becomes "**at most one live at a time**,
and never one shared across sessions" — see the Finding A discussion below for exactly why and why
nothing on the wire follows. Every other §1–§8 decision stands unchanged.

**Finding A — an explicit `TRANSFER_CANCEL` could not end a provider parked in `accept()`, HIGH.**
PROTOCOL §8.2 says `TRANSFER_CANCEL` is valid from either side at any time and both sides drop the
bulk connection. That was true only once a socket existed. Both platforms assigned their
cancellation handle — Android's `activeSocket`, iOS's `activeSocket`/`activeTransferId` — *after*
`accept()` returned, so a cancel arriving in the window between `TRANSFER_OFFER` and the requester's
dial had nothing to act on: Android closed a null socket, and iOS's `transferId` guard refused
because `activeTransferId` was still nil. That window is exactly the one a cancel is most likely to
land in — the requester was cancelled between taking the offer and dialling, or its own `connect`
failed. A4 recorded this precisely, bounded it with `ACCEPT_TIMEOUT_MS = 30_000`, and left the
underlying gap open; the observable consequence was that a *correct* cancellation still held the
one-active-transfer slot, and the coordinator's `BulkOperationGate` above it, for up to 30 s against
every transfer in both directions.

**Finding A — fixed by naming the owner from the moment the wait begins.** Both transports now track
an explicit two-phase operation instead of a bare socket: `WaitingForAccept(transfer_id)` set
synchronously *before* parking in `accept()`, then `Connected(transfer_id, socket)`. `cancelActive`
is `transfer_id`-scoped on **both** platforms now (Android gains the parameter iOS got in A3) and
terminates either phase: a connected operation by closing its socket, a pending accept by ending the
listener's lifetime — which on Android makes the blocking `ServerSocket.accept()` throw and on iOS
resumes every parked `ControlListener` waiter with an error, both immediately. A cancel naming a
different `transfer_id` remains a strict no-op in both phases, so it can never close a shared
listener out from under an unrelated operation. **A4's 30 s bound is unchanged and still required**
— it is what covers the cases where no cancellation ever arrives at all (the peer crashed, the
negotiation was abandoned, the `TRANSFER_CANCEL` never reached us). The distinction the tests assert
is causality, not duration: `serve` must return in a small fraction of 30 s *because the cancel ended
it*, and a regression that fell back to waiting the bound out fails rather than passing slowly.

**This narrows §1's "one listener per session", and the narrowing is deliberate and stated.** §1
says the bulk listener is opened lazily, is one per authenticated session rather than one per
transfer, and never outlives the session that opened it. **The invariant that carries the security
weight is unchanged**: a listener still never outlives its own session and never spans two
`session_id`s. What A5 changes is the *count* — a session may now open more than one listener over
its life, because cancelling a pending accept ends the current one and the next transfer binds a
replacement. Read §1's "one per session, not one per transfer" as "at most one **live** at a time,
and never one shared across sessions." No wire change follows: `TRANSFER_OFFER` already carries
`bulk_port` per offer (PROTOCOL §8.2), so a requester has never been entitled to reuse a port from
an earlier offer, and nothing in the protocol or either implementation assumed the port was stable
across transfers.

**Cancelling a pending accept closes the bulk listener, and that is safe.** There is no way to
interrupt a blocking `ServerSocket.accept()` on the JVM short of closing the socket, and polling with
a short `soTimeout` was rejected outright. The listener is therefore torn down and cleared, and the
next transfer's `ensureListening()` binds a fresh one — the port is per-offer (`TRANSFER_OFFER`
carries `bulk_port`), so nothing depends on it being stable across transfers. The session is not
wedged: the cancelled `serve` returns, the gate is released by its own `finally`/`defer`, and a fresh
transfer completes normally over the new listener. That whole sequence is a test on both platforms.

**Finding A's token half.** A cancelled transfer's `bulk_token` used to stay live for the remainder
of its 30 s TTL. `BulkTokenTable.remove(transferId)` (Kotlin) / `remove(transferId:)` (Swift) is new,
called by `cancelActive` in both phases: an offer the peer has just cancelled is no longer authorised
by anything. Narrower than `clear()`, which stays the session boundary's tool.

**One narrower window inside Finding A, closed structurally rather than left to the token.** A cancel
can land in the instant between `accept()` returning a socket and `serve` claiming the `Connected`
phase. The removed token already made that socket unservable — `validateAndConsume` would fail it —
but `serve` now also refuses to promote unless it still owns the pending accept, so a cancelled
transfer never reaches its authorisation checks at all. Same guard, same reasoning, on both
platforms.

**Finding B — a suspended `bind()` could publish a listener into a session that had already been
torn down, HIGH.** `ensureListening()` suspends inside `bind()`. `close()` does not, and on neither
platform did it participate in the same publication guard:

- Android's `ensureListening` held a coroutine `Mutex` across the bind, but `close()` — an ordinary
  non-suspending function called from a session boundary — could not take that `Mutex` at all. It
  read `listener`, found `null` (the bind had not published yet), and returned having "torn the
  session down". The resumed bind then assigned its brand-new listener to `listener`.
- iOS's `TransferManager` is an `actor`, and **actor isolation does not help here**: actors are
  reentrant across `await`, so `close()` could run to completion *inside* the suspended
  `await channel.bind()` and reach exactly the same state. This is the same class of mistake A1's
  Finding E corrected for `serve`/`fetch` concurrency, in a place A1 did not look.

Either way an **old** session's listener ended up accepting connections after that session's teardown
had completed — a direct violation of this ADR's §1 ("the listener never outlives the session that
opened it").

**Finding B — fixed with a listener lifetime counter, bumped before anything is closed.** Both
platforms now carry a `listenerEpoch`, incremented by `close()` and by `cancelActive` abandoning a
pending accept, *before* the old listener is closed. `ensureListening()` captures it before
suspending and re-checks it at the publication point: a bind belonging to an already-ended lifetime
closes what it bound and fails, rather than publishing it. The property is stated as
**invalidate before suspended old work can publish**, and it is what makes the fix independent of
which continuation the runtime happens to schedule. Android additionally moved `listener` (and the
new operation state) under a plain monitor rather than the coroutine `Mutex`, because the whole point
is that `close()`/`cancelActive` must be able to take the same lock; the `Mutex` remains, but only to
stop two concurrent callers each running a redundant `bind()`. On iOS the guard is the explicit
epoch comparison after the `await`, which is far easier to prove than reasoning about actor
scheduling.

`ensureListening()` therefore has a new failure mode on both platforms. iOS already handled it
(`try? await bulkTransport.ensureListening()`); Android's coordinator did not handle a bind failure
at all, and now releases `BulkOperationGate` and pumps the queue exactly as iOS does — without that,
a failed bind would have leaked the cross-role slot and blocked every later transfer in both
directions until the next session boundary.

**Both transports now take the `ControlChannel` interface rather than the concrete
`TlsControlChannel`.** This is a constructor signature change in `network`/`RideLinkPlatform` and
nothing more: production has exactly one implementation and `AppContainer`/`SessionCoordinator`
remain its only call sites, so CLAUDE.md rule 14 is untouched — there is still no plaintext
production transport and the plaintext fixture still lives only in a test source set. It is what lets
Finding B's race be driven by a test double whose `bind()` suspends exactly where the race needs it,
rather than by hoping a real TLS bind happens to be slow. `ControlSessionManager` already declared
its channel this way on both platforms; this makes the bulk transport consistent with it.

**Finding C — `BulkOperationGate` ownership was being used as a proxy for "the session is still
current", and the two are not simultaneous, HIGH.** A3 introduced `ProviderSessionContext` and then,
after `bulkGate.tryAcquire` succeeded, used `bulkGate.isOwner(transferId)` alone at every later
suspension point — on the stated reasoning that `onSessionBoundary()` unconditionally invalidates the
gate on every boundary. It does. But it does not do so at the same instant the live session moves:

- **iOS** — A3's own fix made `onSessionBoundary()` `async`. It bumps `sessionEpoch`, then
  `await`s `bulkTransport.close()`, and only *afterwards* calls `bulkGate.invalidate()`. Throughout
  that `await` the epoch has already advanced while the gate still names the old transfer, so
  `stillAuthorised` answered `true` for an operation that was already stale — and A3's claim that
  gate ownership is equivalent to "the session is still current" is false for exactly that interval.
- **Android** — the boundary's three steps run with no suspension between them, but
  `ControlSessionManager` bumps `currentAuthGeneration` *before* emitting the `Connected` event that
  runs `onSessionBoundary()`, so the same shape exists between those two moments, reached by a
  different route.

The reachable consequence is the one A3 set out to prevent, one checkpoint later: a stale request
minting a `bulk_token` under the **new** session's generation and putting a `TRANSFER_OFFER` on the
wire — offering old peer A's requested file to whichever peer is connected now.

**Finding C — fixed by joining both halves in one pure, mirrored decision.**
`BulkOperationGate.stillAuthorises(transferId, authorisation, liveGeneration, livePeerSpki)` is new
on both platforms: gate ownership **and** `ProviderSessionContext.isStillCurrent`, neither standing
in for the other. Both coordinators' `stillAuthorised` helpers now thread the
`ProviderSessionContext` they already build at dispatch time through every post-acquisition
checkpoint. Putting the decision in `core`/`RideLinkCore` rather than at each call site is
deliberate: it is what makes the rule unit-testable on **both** platforms, including on iOS, where
`ios/RideLink.xcodeproj` still has exactly one native target and the coordinator itself cannot be
tested at all (the gap A3 disclosed, unchanged and undiminished here). One ordering detail matters on
iOS and is commented in the code: `currentPeerSpki` is read *before* `sessionEpoch.current()`,
because Swift evaluates arguments left to right and an inline `await` in the second position would
compare a pre-suspension epoch against a post-suspension peer.

**Session-boundary ordering, stated once.** After this amendment the sequence on both platforms is:
bump the session generation/epoch → supersede the operation fence → close/cancel the transport (which
bumps the listener epoch *first*, so no in-flight bind can republish, then closes the listener and
any live socket and clears every token) → invalidate `BulkOperationGate` → allow new-session
activity. A5 does not reorder A4's Finding V fix; it makes the *authorisation* check correct
throughout the interval that ordering necessarily spans.

**Tests.** Android: four new real-loopback-TLS cases in `network.transfer.BulkTransportManagerTest`
(explicit cancel ends a parked accept promptly; a wrong-`transfer_id` cancel does not; the cancelled
token no longer validates; a fresh transfer works afterwards), a new
`network.transfer.BulkListenerLifetimeTest` (2 cases, the bind-versus-`close` and
bind-versus-`cancelActive` publication races, driven by a `ControlChannel` double whose `bind()`
suspends on demand), five new pure cases in `core.transfer.BulkOperationGateTest`, and four new
coordinator-level cases in `app.library.SharedLibraryCoordinatorProviderAuthorizationTest` — the two
Finding C races (generation moved, peer moved, gate deliberately *not* invalidated), a
`transfer_id`-routed cancel, and the failed-`ensureListening` slot release. iOS: four new cases in
`RideLinkPlatformTests.TransferManagerTests` mirroring the Android transport cases plus the
actor-reentrancy publication race, and five new cases in `RideLinkCoreTests.BulkOperationGateTests`.
The A4 case that asserted the *old* behaviour (`a serve nobody ever dials is not rescued by
cancelActive, only by closing the listener`) is rewritten to assert only the half that is still
true — that a `serve` nobody cancels is ended by the session boundary's `close()`.

**Found while stress-running this session's own work: two `@Test` methods had never executed, on
any run, in any audit.** `BulkTransportManagerTest` declares 16 `@Test` methods; the JUnit XML said
14. The cause is a Kotlin/JUnit-5 interaction with no diagnostic at all: these are expression-bodied
tests (`fun \`x\`() = runBlocking { ... }`), so the return type is inferred from the block's last
expression, and two of them ended in `serveResult.await()` and therefore returned
`BulkServeOutcome` rather than `Unit`. **JUnit 5 silently does not discover a `@Test` method whose
return type is not `void`** — no failure, no skip, no warning through Gradle. The two invisible
cases were the bulk plane's wrong-SPKI rejection proof and **A1's own Finding C/D/N `cancelActive`
proof**, both cited in earlier amendments as covering behaviour they were not in fact exercising.
Both were pre-existing at `10e8339` and predate this session.

Fixed by declaring `(): Unit =` explicitly on both, with the reason recorded in the class KDoc so it
is not dropped as noise. **Both pass on their first real execution** — they were correct all along,
merely never run, so nothing else changes. Found by comparing declared `@Test` counts against each
JUnit XML's `tests=` attribute and confirming with `javap`; the same scan was then run across
**every** compiled test class in all five Android modules and found no other instance, and the iOS
side is exact on both packages (249 declared / 249 executed, 282 / 282), so this was isolated to
these two methods. It is recorded here rather than quietly fixed because "the suite is green" and
"the suite ran" turned out to be different claims — the same lesson this ADR's amendment history
keeps producing, in a new place.

**Every new regression was verified to fail against the pre-fix behaviour**, by three targeted
mutations of the production code on each platform rather than by assertion: making `cancelActive`
ignore the `WaitingForAccept` phase (Android 4 failures, iOS 3), removing the epoch check at the
publication point (Android 1, iOS 1 — the iOS run showing the stale listener genuinely published and
still accepting on its old port), and reducing `stillAuthorises` to `isOwner` alone (Android 3 pure +
2 coordinator, iOS 3 pure). No pre-existing case failed under any mutation, which is what
distinguishes these regressions from tests that merely pass.

**A stress flake, investigated rather than re-run — root cause identified, and it is not this
session's.** The bulk-transport suite failed once in the first 100-run stress against the final tree
(run 91: `18 tests completed, 1 failed`, **32 s** against a ~4 s norm), then twice more in a
200-run instrumented re-run that preserved the JUnit XML. Those artifacts, plus a matched baseline,
settle it:

| Tree | Runs | Failures | Rate |
|---|---|---|---|
| HEAD `10e8339`, this session's changes stashed | 200 | 1 | 0.50 % |
| This session's tree | 420 | 3 | 0.71 % |

**The same root event in every captured case: the requester's loopback TLS connect to the
provider's bulk port intermittently fails.** The clearest artifact is the *baseline* one, on
unmodified pre-change code — `happy path transfers every chunk in order` failing
`expected: <OK> but was: <CONNECTION_LOST>` after 30.058 s: the `fetch` could not connect, so the
provider's `serve` sat out A4's full 30 s accept bound. The two failures on this session's tree are
the same event landing in different tests, where it presents as a 60 s class-timeout instead of an
assertion, because the four raw-frame harness tests wait on an **unbounded** `listener.accept()`
inside their `coroutineScope` — when the client never arrives, that scope can never complete and
the real error is masked. Rates of 0.50 % and 0.71 % are indistinguishable, which is what attributes
this to a pre-existing environmental condition on this machine (rapid ephemeral-socket churn across
hundreds of consecutive Gradle/JVM runs) rather than to anything changed here — the same
matched-baseline method A4 used to attribute *its* flake, applied to a different conclusion.

**One test-side timing defect was found and fixed along the way, independently of that.**
`cancelActive unblocks a fetch genuinely stuck...` — one of the two revived tests above — waited a
fixed `delay(500)` before cancelling. If the fetch has not connected by then, `cancelActive` is
*correctly* a no-op, and the test then reports a confusing 10 s timeout. It now waits on a real
state transition instead: chunk 0 actually delivered to the sink, plus an assertion that the
transport's connected phase really names this `transfer_id` — the precise precondition its own name
claims — and it bounds the trailing `serve` await so a parked accept cannot silently add 30 s. That
is a strict improvement whether or not it was ever the flake. The one `Thread.sleep` left in the
suite is in the wrong-`transfer_id` case, where the claim is the *absence* of an effect and there is
by definition no transition to wait on; that is documented in place.

**Not fixed, and recorded as an out-of-scope observation rather than widened into:** the raw-frame
harness tests' unbounded `listener.accept()`. It does not cause the flake, but it *masks* it,
turning a one-line assertion failure into a 60 s hang with no indication of the real cause — which
cost real time this session. The module already has the bounded `ControlListener.acceptWithin` that
would fix it in one line. Left alone deliberately: this session's brief was scoped to three
lifecycle findings, and those tests are otherwise untouched by it.

**Out of scope and unchanged.** `TransferReducer` integration remains the tech debt A4 recorded;
`DISK_FULL` remains reserved; §7's same-size-replacement limitation is unchanged; and the residual
window in which a `TRANSFER_CANCEL` can arrive before the provider's own `serve` coroutine has
started — where the cancel is a no-op and A4's 30 s bound is what applies — is recorded here rather
than closed, because closing it would mean tracking not-yet-started operations in the transport for a
window a network round trip makes vanishingly unlikely. The cancelled token is removed regardless, so
even in that window the abandoned offer is no longer authorised.


## Amendment A6 — 12 September 2026 — the sixth closure-audit pass: the inbound generation's origin

The finding ADR-024 Amendment A7 confirmed and deliberately did not fix — `docs/STATUS.md` §4 problem
44, and the task §7 named as next. Reasoning in full:
[ADR-025 §1](ADR-025-inbound-control-frame-provenance.md).

**The defect.** `SharedLibraryCoordinator`'s `ManifestSink`/`TransferSink` closures are invoked
**synchronously from `ControlSessionManager.handleFrame`**, and each read a live value *there*:
`currentAuthGeneration` on Android, `sessionEpoch.current()` on iOS. Amendment A2's Finding S and
Amendment A3's dispatch-entry check were both built on the claim that this value was "the generation
as it was the moment this message was read off the wire" — which A7 disproved. `handleFrame` can
legitimately be entered with a **retired** binding, so the live read returned the *successor's*
number, the apply-time re-check compared that number against itself and passed, and a Session A
`MANIFEST_PAGE` mutated Session B's catalogue.

**The fix.** `ManifestRelay`/`TransferRelay` take the frame's generation, refuse (and count) one whose
generation is no longer live, and hand it to the sink — `submit(message, generation)`, the contract
`PlaybackSink` already had. The coordinator's closures take that value rather than reading one, and
`handleManifestMessage`/`handleTransferMessage` compare it against
`ControlSessionManager.liveAuthenticatedGeneration` (deliberately not `currentAuthGeneration`, which
keeps reporting the last number it assigned after the link drops).

**What did not change.** `OperationFence`, `BulkOperationGate`, `ProviderSessionContext`,
`stillAuthorised`, `BulkTokenTable`, the SPKI fencing, the listener lifecycle, the cache trust model
and every `TRANSFER_*`/`MANIFEST_*` wire shape are untouched. On iOS `sessionEpoch` survives as the
provider-side operation fence A3/A5 built on it; it is simply read on `@MainActor` *after* the
provenance guard, instead of in the sink closure.

**Evidence.** `SharedLibraryReadProvenanceTest` (Android, 5 cases) — 3 fail against unmodified
`326a145`, with a Session A `MANIFEST_PAGE` becoming Session B's catalogue and a Session A
`TRANSFER_REQUEST` being resolved and served under Session B. `RetiredSessionProvenanceTest[s]`
(10 cases each) pin the relay seam on both platforms over two real TLS sessions. iOS has no
app-target test bundle, so `ios/RideLink/SharedLibraryCoordinator.swift` has no coordinator-level
regression — recorded as `docs/STATUS.md` §4 problem 48 rather than closed by adding an Xcode test
target here.

**No wire change**; every `protocol/vectors/` generator re-runs byte-identically.

## Amendment A7 — 29 November 2026 — a refused bulk connection ends that connection, not the transfer

SEC-005 (STATUS §4 problem 145). `serve` accepted exactly one connection, so any host that reached
the bulk port first — with bytes that are not TLS, a certificate that is not the peer's, or (from the
peer itself) a stale connection with the wrong token — ended a legitimate transfer. `serve` now keeps
accepting until the authorised connection arrives, the 30 s token deadline of §2 passes, a cancel or
close ends it, or the token can no longer authorise anything (`BulkTokenTable.isAuthorizable`), and a
connection that passed SPKI must present its token within 5 s. §4's two independent checks (SPKI
before token), single use, generation scope and every integrity check are unchanged. Full decision:
[ADR-030 §5](ADR-030-unauthenticated-connection-admission.md). No wire change.

## Amendment A8 — 29 November 2026 — nothing reaches disk that this phone did not agree to receive (SEC-012)

ADR-023 authenticates *who* may send bytes and *which* request they answer. It did not bound *how many*.
A trusted peer's `TRANSFER_OFFER` was believed: its `size_bytes` was never compared with the manifest
entry the user chose, so a 4 MB track could be offered as 2 GiB; free space was never checked; and
`chunk_count` let the last chunk carry up to 64 KiB − 1 more than `size_bytes`, caught only after the
bytes were on disk. Two storage-failure paths were unsafe as well: iOS swallowed a failed `.part` write
and kept reading the rest of the file, and Android let a failure to open the `.part` escape `runDownload`,
leaving the download `TRANSFERRING` and the one-at-a-time queue wedged (STATUS §4 problem 151).

**Decision** (PROTOCOL §8.2 "Admission and byte budget").

1. **Admission before the `.part` opens** — pure, mirrored `TransferAdmission`, pinned by the new generated
   set `protocol/vectors/transfer-admission/`. In order: outside `0…TransferBounds.MAX_TRANSFER_SIZE_BYTES`
   (the existing 2 GiB) → refused; no expected size (the download was not requested from a manifest entry)
   → refused; offer `size_bytes` ≠ the manifest entry's → refused; free space unreadable → refused (fails
   closed); free space < `size_bytes` + **256 MiB** reserve → refused as `DISK_FULL`. The expected size is
   the `size_bytes` of the entry `requestDownload` was given — the one the user browsed — captured at
   request time. A refusal sends the existing `TRANSFER_CANCEL { reason: "error" }`, so the provider frees
   its token and bulk slot at once instead of waiting out 30 s. **The 256 MiB reserve is a product
   decision** taken for this amendment: it keeps the phone usable and leaves room for the database, the
   whole-file re-hash and the OS.
2. **Concurrent transfers and temporary storage.** One download runs at a time (`BulkOperationGate`), the
   `.part` is the only temporary file and promotion is a same-filesystem rename, so `size + reserve` is the
   whole reservation. The verified cache's existing LRU bound (2 GiB) is unchanged.
3. **A byte budget while receiving.** `TransferByteBudget` admits a chunk only while the running total stays
   within `size_bytes`; `ByteBudgetChunkSink` (both platforms) wraps the writer, so a chunk past the budget
   **never reaches the `.part`** — the sink refuses it (`ChunkRefusedException` / `ChunkRefused`) and the
   transport ends the transfer as `PROTOCOL_ERROR`. The existing chunk-index and trailing-byte checks and
   the size + SHA-256 re-check from disk at promotion are unchanged and still run.
4. **Storage failures end the transfer at once.** iOS `ChunkSink.onChunk` now `throws`; a failed write (a
   full disk included) ends `fetch` as `IO_ERROR` without reading further. Android already mapped a write
   `IOException` to `IO_ERROR`; a failure to open the `.part` is now a terminal `IO_ERROR` too. In every
   failure, cancellation, timeout and session boundary the `.part` is deleted (unchanged paths, now
   reached by these failures as well).

Unchanged: SPKI pinning before the token, single-use constant-time tokens, generation scope, the 30 s token
deadline, SEC-005's keep-accepting rule, SHA-256 verification from disk, and the provider-side size guard.
**No wire change.** Regressions: `SharedLibraryResourceLimitsTest` (Android, 12 — admission, the budget,
the open failure, a revocation mid-transfer, and the manifest cases of ADR-013 Amendment A1) and
`TransferByteBudgetTests` (iOS, 3, real TLS). The iOS coordinator is in the app target (no unit-test
bundle); its admission and budget are the tested pure types, wired exactly as Android's.
