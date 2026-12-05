# ADR-006 — JSON for control messages in V1

**Status:** Accepted · 26 Aug 2026

## Context

The control plane carries pairing, capabilities, clock sync, playback commands, queue
replication and manifests. The session instructions permit JSON for V1 "unless there is a
concrete reason to introduce Protobuf".

## Decision

**Length-prefixed UTF-8 JSON**, one object per frame, `uint32` big-endian length prefix, 256 KiB
frame cap. Envelope defined in [PROTOCOL §2](../PROTOCOL.md#2-envelope).

Codecs: `kotlinx-serialization-json` (compile-time codegen, no reflection) and Swift `Codable`.
Both give exact control over the emitted shape, which matters because two independent
implementations must agree byte-for-byte on the vectors.

**File bodies are exempt.** Bulk transfer chunks are binary frames
([PROTOCOL §8.1](../PROTOCOL.md#82-transfer)) — base64 would add 33 % to the largest payloads
in the system for no benefit.

## Consequences

- Wire traffic is human-readable, so a packet capture or a log line is directly debuggable. For a two-person system whose hardest bugs are timing and ordering, that is worth real bytes.
- Additive schema changes are non-breaking (unknown fields ignored), so `v` rarely needs to move.
- Control volume is tiny: `POSITION_REPORT` every 5 s, `PING` every 2 s, `METRICS` every 10 s, plus user commands. Even a 1 000-track manifest is a few hundred KB, sent once per session and then deltas.
- Cost: manifests exceed one frame and must be **paginated**. This cost was noted here but not
  originally paid on the wire: `MANIFEST_DELTA` only helps *after* a successful first sync, and a
  delta over a large library edit overflows too. Resolved by
  [ADR-013](ADR-013-paginated-manifest-sync.md) — a `MANIFEST_BEGIN` / `MANIFEST_PAGE` × n /
  `MANIFEST_END` sequence, sized by encoded bytes, with the 256 KiB frame cap left untouched.
- Cost: JSON has no native integer-vs-float distinction in some parsers. Mitigated by keeping all timestamps as integer microseconds and asserting integrality in the vectors.
- Not suitable for per-packet audio — which is why voice is SRTP and never JSON.

## Alternatives considered

| Option | Rejected because |
|---|---|
| Protobuf | Real benefits (compact, typed, generated) but adds a codegen step to both toolchains and makes debugging opaque. No concrete performance need at this volume. Reconsider if manifests or message rates grow materially |
| CBOR / MessagePack | Compactness we do not need, at the cost of readability we do |
| Custom binary | Hand-rolled parsers are exactly where framing bugs live |

**Revisit trigger:** if control-plane bandwidth or parse cost ever shows up in a Phase 5 or 7
measurement, migrate the envelope to Protobuf behind the existing codec interface. The
`v` field and the vector suite make that a contained change.

## Amendment A1 — 26 November 2026 — a nesting-depth bound before parsing

**Context.** The security assessment's SEC-001, reproduced against `4104e81` before anything was
changed: neither platform bounded how deeply a control frame may nest, and both decode it
recursively. On Android, kotlinx.serialization's `JsonTreeReader` recurses once per nested **array**
(its object path is not recursive), so a `PING` whose payload is 100 000 nested arrays — 200 KB,
inside `MAX_CONTROL_FRAME_BYTES` — threw `StackOverflowError`. That is an `Error`, not the
`SerializationException` `EnvelopeCodec` catches, so it escaped the read loop and the
`SupervisorJob` app scope, which has no exception handler, and took the process down. On iOS,
Foundation's parser stops at about 512 levels, but `JSONValue.init(from:)` recursed for every level
below that, and on a 512 KiB thread — the Swift cooperative pool's size — it died with `SIGBUS` at
about 250 levels in a debug build and 450 in release: a frame of roughly a kilobyte. Its cost was
also superlinear (138 ms at 400 levels). The read loop runs before the RideLink trust gate, so any
host on the Wi-Fi that completes a TLS handshake could do it.

**Decision.**

1. `MAX_JSON_NESTING_DEPTH = 16` (PROTOCOL §1): the most containers that may enclose any point of a
   frame, the envelope object counting as 1. It is a defensive limit of the same kind as the frame
   cap, and like it does not move to fit a message.
2. It is enforced on the **raw** body, before any parser sees it, by one linear, non-recursive pass
   (`JsonNestingDepth` / `JSONNestingDepth` in `EnvelopeCodec`, mirrored byte for byte) that counts
   `[`/`{` outside strings. Both platforms decode every control frame through `EnvelopeCodec`, so
   this is the one choke point. Over the limit is the existing `malformed_frame`: the frame is
   dropped and the connection survives, as for any other unparseable frame.
3. iOS's `JSONValue` additionally refuses a *container* deeper than the limit using
   `decoder.codingPath`, so the type's own recursion is bounded for a caller that does not go through
   `EnvelopeCodec`. It is a second line, not the mechanism: every wire path is already covered by
   item 2. Android needs no equivalent, because the only other kotlinx decode in production reads
   the app's own `trusted_peers.json`, never peer input.

4. *Added by the final acceptance review, 27 November 2026.* The scanner reads UTF-8 bytes, but
   Foundation's `JSONDecoder` also accepts UTF-16 and UTF-32 and detects the encoding from the
   bytes. In UTF-16LE, U+5C22 is the bytes `22 5C`, which the scanner reads as a closing quote and a
   backslash; after that it misreads which brackets are inside strings, and a 501-deep unknown
   envelope field was **accepted** on iOS (no crash only because Foundation stops at ~512 on its
   own). iOS `EnvelopeCodec` now refuses any frame containing a `0x00` byte before scanning: every
   UTF-16/UTF-32 JSON text has one (each ASCII character is padded with it) and a UTF-8 JSON text
   never does. Android decodes explicitly as UTF-8, so its scanner and parser always read the same
   text; it refused both new vector rows unchanged.

**Why 16.** The real maximum, measured over every shared vector set rather than assumed, is **5**:
`STATE_SNAPSHOT`'s `payload.queue.items[]{…}`. (The assessment's figure of 4 counts from the
payload object; the envelope adds one.) 16 leaves 11 levels for fields a later v1 peer may add,
which PROTOCOL §2 rule 1 obliges a receiver to tolerate, and keeps the decoders' recursion trivially
shallow. A limit at 4 or 5 would have refused `STATE_SNAPSHOT` or left no room for rule 1.

**Alternatives rejected.**

- *Catching `StackOverflowError` around the parse.* The JVM does not guarantee a usable state after
  one, iOS has no equivalent at all, and it is the parser's recursion that is the defect.
- *A `CoroutineExceptionHandler` on Android's app scope instead.* It would turn a crash into a read
  loop that silently stops — no `LinkLost`, no teardown — and would also swallow every unrelated
  defect that currently fails loudly (STATUS §4 problem 111's residual). It was considered as defence
  in depth for this change and **not added**; whether the process should survive an uncaught
  coroutine failure is a separate lifecycle decision (ADR-026's territory), not part of SEC-001.
- *A non-recursive parser.* A dependency change on both platforms for a limit the protocol never
  needs to exceed.

**Consequences.** No field, value or existing bound changed and no valid v1 frame is refused, so no
peer built from this repository is affected (PROTOCOL §2 rule 4a). Fourteen rows in
`protocol/vectors/envelope/` pin the limit, the scanner's string handling and the UTF-8-only rule on
both platforms;
`JsonNestingDepthTest` (Android, 256 KiB thread) and `JSONNestingDepthTests` (iOS, 512 KiB thread)
pin that the attack is refused on a small stack, and each was shown to fail with its defence removed.

## Amendment A2 — 1 December 2026 — the two JSON parsers disagree on malformed input, and that is recorded, not redesigned (Phase 4B P3)

**Context.** The Phase 4 cumulative security review ran 85 adversarial frames through both real
`EnvelopeCodec`s. Phase 4B re-ran them on the current tree: 56 decode identically, 29 differ, all of
them malformed JSON:

| Input | Android (kotlinx.serialization, `isLenient = false`) | iOS (Foundation `JSONDecoder`) |
|---|---|---|
| Duplicate key, including the envelope's `type` | keeps the **last** value | keeps the **first** value |
| Unquoted literal, `NaN`, `Infinity`, `+5`, `0005`, `0x1p3`, `1d`, `1e999`, `1//c`, `1/*c*/`, fullwidth or Arabic-Indic digits | accepted as a literal | `malformed_frame` |
| Raw NUL, tab or line feed inside a string; lone or reversed surrogate escapes; invalid or CESU-8 UTF-8 (read as U+FFFD) | accepted | `malformed_frame` |
| `"v": "1"` (string) | accepted | `malformed_frame` |
| UTF-8 byte-order mark; trailing comma in an object or array; `"seq": 1.0` | `malformed_frame` | accepted |

**Decision.** No parser is replaced and no leniency is switched off in this batch. Instead:

1. **The contract is the sender's.** A sender emits strict RFC 8259 JSON in UTF-8, which both
   platforms' encoders already do; what a receiver tolerates beyond that is not part of the protocol
   and nothing may depend on it (PROTOCOL §1).
2. **Within one phone there is one reading.** Each platform has exactly one wire-JSON entry point
   (`Framing` → `EnvelopeCodec.decode`), and the trust gate, the pre-authentication allowlist, the
   generation gate and every handler read that one decoded `Envelope`. A frame therefore cannot be
   admitted as one message and acted on as another on the same phone — the "parser differential"
   attacks need two parsers on one path. Verified by source inspection: the only other JSON parse on
   either platform reads the local trusted-peer file.
3. **Across the two phones the readings never meet.** RideLink has exactly two parties and forwards no
   frame, so a peer that crafts a duplicate-key frame chooses what the receiver sees — which it can do
   anyway by sending the frame it wants. No authorisation is decided by one phone on the strength of
   the other phone's parse.
4. **SEC-001 holds against both parsers' leniencies.** Every depth row is identical on both platforms
   (16 accepted; 17, 5 000 and 100 000 refused, also behind a BOM, UTF-16, overlong UTF-8 and stray
   closers), and eight further probes aimed at Android's unquoted-literal acceptance — a literal ending in
   a backslash or a quote, an unquoted key containing `\"`, comment-like and single-quoted literals, each
   followed by 4 000 levels — all returned `malformed_frame` on a 256 KiB stack without recursing.
5. **A display name is the one place a lenient string reaches a user**, and `DisplayNamePolicy` removes
   controls and surrogates whatever the parser let through (ADR-012 Amendments A5 and A7).

**Residual.** If RideLink ever relays a frame, signs one, or lets a third party observe a decision made
on the other phone's reading, this amendment no longer covers it and a strict-parse decision is needed
first. A future strict mode would be a parser change on both platforms and is out of scope here.
