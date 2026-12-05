# ADR-013 — Paginated manifest synchronisation

**Status:** Accepted · 26 Aug 2026

## Context

Two baseline decisions contradicted each other.

1. `PROTOCOL.md` §1 caps a control frame at **256 KiB**, on the reasoning that control messages are small and anything larger is a bug or an attack. That is a good limit and worth keeping.
2. `PROTOCOL.md` §8 represented the entire library manifest as **one** `MANIFEST` message: `{ manifest_revision, complete, entries: [...] }`.

A manifest entry carries two 71-character hash strings, a work key, title, artist, album,
duration, codec, bitrate, size, basename and an artwork flag — call it 250–400 bytes of JSON in
practice, more with long or non-Latin metadata. So:

| Library | Approximate manifest JSON |
|---|---|
| 500 tracks | ~150 KB — fits, barely |
| 1 000 tracks | ~300 KB — **exceeds the cap** |
| 5 000 tracks | ~1.5 MB — exceeds it sixfold |

REQUIREMENTS and the test plan both assume 1 000–5 000 tracks. So the very first catalogue
exchange on a real library would have hit `ERROR/frame_too_large`. ADR-006 even noted the cost
("manifests exceed one frame and must be chunked or delta'd") but the wire format never grew the
mechanism — `MANIFEST_DELTA` only helps *after* a successful first sync, and a delta over a large
library edit overflows too.

Raising the cap is the wrong fix. The cap is a defence: it bounds the memory a peer can be made
to allocate from a single length prefix, before any authentication of content. Sizing it to the
largest conceivable manifest would forfeit that for the sake of one message type.

## Decision

Keep `MAX_CONTROL_FRAME_BYTES = 262144`, unchanged and unchangeable in v1. Replace the
single-frame `MANIFEST` with a **bounded sequence of bounded frames**:

```
MANIFEST_REQUEST { since_revision, max_page_bytes }
      ↓
MANIFEST_BEGIN { manifest_id, kind, manifest_revision, base_revision,
                 total_entries, total_removed, page_count, digest_alg }
      ↓
MANIFEST_PAGE  { manifest_id, manifest_revision, page_index, entries[], removed[] }   × n
      ↓
MANIFEST_END   { manifest_id, manifest_revision, page_count,
                 total_entries, total_removed, digest }
```

Full wire detail: [PROTOCOL §8.1](../PROTOCOL.md#81-paginated-manifest-synchronisation).

Five choices inside that shape carry the weight:

**1. One framing for both full manifests and deltas.** `MANIFEST_BEGIN.kind` is `full` or
`delta`; a delta additionally carries `base_revision` and uses the `removed[]` array. There is no
separate `MANIFEST_DELTA` message, because a delta has exactly the same unbounded-size problem
and would otherwise need its own pagination scheme — two schemes to keep consistent, two sets of
vectors, two places for the bug.

**2. The size guarantee is in bytes, not entries.** The sender measures the frame as it builds it
and closes the page when the next entry would exceed
`min(192 KiB, peer.limits.max_manifest_page_bytes)`. A secondary cap of 256 entries per page also
applies, and at ordinary metadata sizes it is the one that actually fires — but it is a
convenience bound, not the guarantee. A *purely* count-based rule (say "500 entries per page")
would be a latent overflow the first time somebody has an album with a very long title, or a
library tagged in a script with 3-byte UTF-8 characters, and the failure would only reproduce on
that user's real library. 192 KiB is 75 % of the cap, leaving room for the envelope and
worst-case JSON escaping.

**3. Display metadata is clamped so that a single entry always fits.** `title`, `artist`, `album`
and `filename` are truncated to 512 Unicode scalars at manifest-build time. Identity fields —
`content_hash`, `quick_id`, `size_bytes`, `duration_ms` — are never truncated. The arithmetic:
four fields × 512 scalars × ≤4 bytes UTF-8 × ≤6 bytes escaped ⇒ ≤48 KiB, plus ~200 bytes of
hashes and numbers, comfortably inside a 192 KiB page. Hence there is **no "entry too large"
state** and no way for one pathological file to stall catalogue sync. That is what "pagination
must work regardless of metadata length" requires, and it needs this clamp to be true rather than
merely likely.

**4. Order is strict and gaps are fatal.** `page_index` must be exactly the next expected index,
ascending from 0. On a reliable ordered transport a gap, duplicate or reordering is a bug or an
attack, not a network event to repair — so the receiver does not buffer out-of-order pages and
does not attempt reassembly. It aborts the synchronisation with
`ERROR/manifest_sequence_error` and restarts from the beginning. Restarting a metadata sync is
cheap; a subtly wrong catalogue is not.

**5. Nothing partial is ever promoted.** Pages accumulate in an in-memory staging area. The live
catalogue and its `manifest_revision` change only when `MANIFEST_END` validates `page_count`,
`total_entries`, `total_removed` and the digest. An interrupted sync leaves the previous manifest
in force and untouched. This is deliberately the same rule as file transfer's atomic promote —
`.part` then `rename()` — applied to metadata.

The `MANIFEST_END` digest is computed over **identity fields in transmission order only**:

```
h = SHA-256 over, in the order sent:
      each entry:    utf8(content_hash ?? "") ‖ 0x1F ‖ utf8(quick_id) ‖ 0x1E
      each removal:  utf8("-") ‖ utf8(content_hash) ‖ 0x1E
digest = "sha256:" ‖ lowercase_hex(h)
```

Identity fields only, because including the full entry JSON would require a canonical JSON form
— key order, number formatting, escaping — and that is a portability hazard for two independent
implementations that must agree byte-for-byte. The digest's job is detecting lost, duplicated,
reordered or truncated *pages*, and identity fields do that completely; metadata text is already
validated by the per-frame JSON decode. `quick_id` is always present, so entries still awaiting a
`content_hash` still contribute.

## Consequences

- A 5 000-track library synchronises in 20 frames of ≤192 KiB each (the 256-entry cap binds first at ordinary metadata sizes; the byte budget binds when metadata is long). Every frame is individually inside the cap, and the cap keeps doing its defensive job.
- The receiver's peak memory is one page plus the staging structure, not one whole manifest as a single JSON string. On a phone with a large library that is a material difference.
- Manifest sync is interruptible with no partial-state risk: at worst the previous catalogue stays and the sync is retried. There is no half-updated catalogue and no way to conclude "complete" from a truncated stream.
- Forward compatibility is preserved. Unknown fields inside `MANIFEST_BEGIN`, a page, an entry or `MANIFEST_END` are ignored per the envelope rules, and because pages are sized by measured bytes an added field cannot silently push a page over the cap.
- Cost: more messages and a receiver-side state machine (idle → staging → validating → committed) that did not exist before. It lives in `core`'s `manifest` package as pure functions and is therefore driven entirely by shared vectors — `manifest-paging/` for the happy paths and boundaries, `manifest-paging-errors/` for the twelve failure cases in TEST_PLAN §2.
- Cost: display metadata may be truncated at 512 scalars. Acceptable and documented; identity is never affected, and no realistic tag is near that length.
- Resume of a partially transferred manifest is **not** in V1. `MANIFEST_REQUEST.resume_from_page` is named in PROTOCOL §12 so it stays possible; a fresh `manifest_id` per attempt is what keeps a restart unambiguous.
- `STATE_SNAPSHOT` carries `manifest_revision` only, never entries, so reconnect reconciliation cannot reintroduce an oversized frame by another route.

## Alternatives considered

| Option | Rejected because |
|---|---|
| Raise the frame cap to 4 MB | Forfeits the defensive bound for every message type to accommodate one, and still has a ceiling — just a less honest one. A 20 000-track library would break it again |
| Send the manifest over the bulk (file transfer) connection | Reuses a plane built for opaque byte streams to carry structured state, needs its own framing and integrity story anyway, and couples catalogue sync to transfer availability |
| Compress the manifest and keep one frame | Buys perhaps 5× and moves the ceiling rather than removing it. Adds a compression dependency or hand-rolled codec to the *control* plane, and a compressed frame is a decompression-bomb surface right where the size cap used to protect us |
| Paginate by fixed entry count | Overflows the moment metadata is long or non-Latin. The failure would be rare, data-dependent and only reproducible on the user's real library — the worst possible bug shape |
| Rely on `MANIFEST_DELTA` alone | Only works after a successful first full sync, which is the exact case that was broken. And a large library edit overflows a delta too |
| Buffer and reorder out-of-order pages | Adds a reassembly buffer and its edge cases to defend against something that cannot happen on TCP unless something is already wrong |
| Digest over canonical JSON of each entry | Requires two independent implementations to agree on key order, number formatting and escaping. A cross-platform mismatch factory for no extra detection power |

## Amendment A1 — 29 November 2026 — staging is bounded as it fills, and an open synchronisation expires (SEC-012)

This ADR made a manifest arrive as bounded *frames*; it did not bound what a receiver *stages*. The
announced totals were compared only at `MANIFEST_END`, so a trusted peer could announce one entry and send
page after page — each a legal 256 KiB frame, empty pages included — and the receiver kept appending until
memory ran out. And PROTOCOL §8.1 rule 6's 10 s deadline existed only as a `Timeout` event in the pure
state machine: **neither coordinator ever fired it**, so a `MANIFEST_BEGIN` followed by silence held its
staging for the rest of the session (STATUS §4 problem 150).

**Decision** (PROTOCOL §8.1 rule 11, and rule 6 now enforced).

1. **Announced totals are enforced incrementally.** A page is refused (`manifest_sequence_error`) the
   moment it would stage more entries than `total_entries` or more removals than `total_removed`, or when
   more pages have arrived than items were announced — every legitimate page carries at least one item
   (`ManifestPaging.paginate` never emits an empty page; an empty manifest has zero pages).
2. **Hard staging bounds** (`ManifestStagingLimits`): at most **50 000** items announced
   (`total_entries + total_removed`), refused at `MANIFEST_BEGIN` before anything is staged; and at most
   **32 MiB** of staged cost, where an entry costs 64 bytes plus the UTF-8 length of its eight strings and
   a removed hash 64 plus its length — so few entries carrying the largest metadata a frame allows are
   bounded too. Both abort with the local-only reason `manifest_resource_limit`, never sent on the wire.
   **The values are a product decision** taken for this amendment: 50 000 is ten times the 5 000-track
   library this ADR and REQUIREMENTS assume (the largest library measured on a phone is 3 460 tracks), and
   a typical ~400-byte entry reaches 32 MiB only past 80 000 entries, so neither binds a real library. A
   larger library is refused whole — the previous catalogue stays, the user sees no other phone's music —
   rather than partially staged.
3. **The deadline is fired.** Each coordinator arms PROTOCOL §8.1 rule 6's 10 s timer on every frame of an
   open synchronisation and cancels it whenever the synchronisation ends (commit, abort, a new `BEGIN`, a
   session boundary). On expiry the machine applies `Timeout` and the staging is released; a late
   `MANIFEST_END` then finds nothing open and commits nothing.
4. **Release on every exit.** Timeout, sender abort, sequence error, resource limit, a superseding
   `BEGIN` and a control-link boundary all drop the staging; nothing partial is ever promoted (rule 5,
   unchanged).
5. **Duplicates are not refused.** Two library files with identical bytes legitimately produce two
   entries with one `content_hash` (the generator does not deduplicate), so a duplicate is staged like any
   entry and costs against the same bounds. A duplicate *page* was already a sequence error.

Not changed: the frame cap, page sizing, the digest, the error codes on the wire, and rule 6's "retry once
after 2 s", which no coordinator implements (a new `MANIFEST_REQUEST` follows the next authentication).
**No wire change.** Pinned by 14 new rows of `protocol/vectors/manifest-paging-errors/` (35 in all; the 21
existing rows unchanged) plus the file's `constants` and `entry_filler`, and by
`SharedLibraryResourceLimitsTest` (Android) for the deadline and a 5 000-track synchronisation.

## Amendment A2 — 1 December 2026 — an empty page is refused, a synchronisation has 300 s in all, staging grows in place, and what 32 MiB bounds (Phase 4A P4, SEC-012)

**Context.** The Phase 4 cumulative security review found Amendment A1 sound in its bounds and incomplete in
three places, all needing a paired peer:

- **Empty pages were accepted.** A1 reasoned that "every legitimate page carries at least one item" and then
  only capped the page *count* at the announced item count — so up to 50 000 pages that staged nothing were
  each accepted, each re-armed rule 6, and each cost a reducer step.
- **No synchronisation had an absolute bound.** Rule 6 bounds the gap between frames, not their number: one
  item every 9.9 s held a 50 000-item synchronisation — and its staging — open for ≈139 h on Android. On iOS
  the coordinator re-armed rule 6 after *any* frame while a synchronisation was open, including a
  `MANIFEST_ABORT` naming some other manifest, which changes nothing.
- **iOS staging was quadratic.** The coordinator applied the value-typed reducer while still holding the old
  state in a stored property, so every `append` copied the whole staged array first. Measured on this machine
  (release build, one process per workload): 195 full pages then 49 725 empty pages cost **39.1 s** of reducer
  CPU and left 49 725 entries staged with the sync open; 50 000 one-entry pages cost **19.0 s**. (The review
  measured 113.9 s for the first workload with longer metadata.)

**Decision.**

1. **A page must carry at least one entry or removal** (PROTOCOL §8.1 rule 11). An empty page is
   `manifest_sequence_error` on arrival and releases the staging. A legitimate empty library is unaffected:
   it is sent as `page_count: 0` and no pages, and still commits.
2. **Rule 12: 300 s for the whole synchronisation**, armed by the `MANIFEST_BEGIN` that opens it and never
   re-armed; on expiry the receiver behaves exactly as for rule 6. **Rule 6 is re-armed only by a frame that
   advances the synchronisation** (an opening `BEGIN`, a `PAGE` that staged something). Which event moves
   which timer is one pure, mirrored table — `ManifestSyncDeadlines.effect` (`cancel` / `opened` / `advanced` /
   `unchanged`) — and the coordinators only own the timers. The 300 s value is derived from the protocol and
   the supported behaviour, not tuned: a sender builds its pages before sending and sends them back to back
   (§8.1), the largest manifest a receiver will stage is 32 MiB of staged cost, and that is ≈4.5 min even at a
   sustained 1 Mbit/s; a 3 460-track library — the largest measured on a phone — is ≈1.2 MB of JSON.
3. **Staging grows in place.** `ManifestSync.apply(_:to: inout ManifestSyncState)` takes the open
   synchronisation out of the state before touching it, so the staged arrays are uniquely referenced and
   `append` is amortised O(1). The iOS coordinator uses only that form. The value-returning form stays, as a
   wrapper, for the shared vectors. Android's `MutableList` staging was already linear.
4. **What the 32 MiB bounds, stated honestly.** It is an **accounting of staged metadata** — 64 bytes per item
   plus the UTF-8 length of its strings — not a process-memory limit, and no implementation enforces one.
   Together with the 50 000-item cap it does bound memory, within a measured factor (retained staging after
   the last page; one process per workload; iOS release `phys_footprint` delta, JVM HotSpot 21 heap after GC):

   | Staged | Accounted | iOS retained | JVM retained |
   |---|---|---|---|
   | 50 000 minimal entries (item cap) | 12.7 MiB | 33.6 MiB (≈2.6×) | 22.8 MiB (≈1.8×) |
   | 7 700 entries, four 512-scalar strings each (byte cap) | 31.7 MiB | 45.3 MiB (≈1.4×) | 19.0 MiB (≈0.6×) |
   | 3 460 typical entries (Phase 9A library) | 0.9 MiB | 3.2 MiB | 1.8 MiB |

   From those coefficients the worst a peer can make one synchronisation retain is roughly 60 MiB on iOS and
   40 MiB on the JVM — bounded, and modest beside the 3 460-track library's own footprint, but **not** 32 MiB.
   ART lays strings out differently from HotSpot, so the Android figure is a proxy until measured on a device.
   The limits and the cost model are **unchanged**: a model inflated to track iOS memory would put a typical
   50 000-track library over 32 MiB and refuse the supported large-library case, and the vectors pin the
   model as it is.

**Measured after.** The same workloads: 0.006 s (the first empty page is refused and the staging released)
and 0.007 s of reducer CPU; a legitimate 50 000-entry synchronisation with `MANIFEST_END` 0.037 s (0.131 s
before) with peak footprint 51.5 MiB (68.7 MiB before); 3 460 entries 0.003 s either way.

**Not changed.** The frame cap, page sizing, the digest, the item and byte limits, the cost model, and the
wire. **No wire change.** The `manifest_*` error codes and rule 6's retry remain **not sent** by either
receiver; PROTOCOL §8.1 now says so plainly, and STATUS records it as a reliability gap rather than a
security one (nothing partial is ever promoted either way). A receiver still does not cap entries per page
at the sender's 256: the 256 KiB frame cap already bounds one page's work, and accepting a larger page costs
nothing the item and byte bounds do not already cover.

**Pinned by** three new discriminating rows of `vectors/manifest-paging-errors/` (38 in all; under the
previous rule one of them committed revision 7, the other two left the sync open with no error; the note of
`empty-pages-beyond-announced-items-abort` updated, its expectation unchanged), `ManifestSyncResourceTests`
(iOS: the deadline table, refusal releasing staging, and 50 000 one-item pages plus `END` in a stored state
staying linear — 149 ms measured, bounded at 30 s), `ManifestSyncDeadlinesTest` (Android: the same table),
and three new `SharedLibraryResourceLimitsTest` cases (a drip inside rule 6 cut off at 300 s; the same drip
ending before 300 s still commits; an empty page ending the synchronisation). The iOS coordinator's wiring
has no test bundle to run in (STATUS §4); its decisions are the tested table.
