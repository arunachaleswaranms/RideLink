# RideLink Peer Protocol — v1

**Status:** specification baseline for Phases 1–5. **Wire version:** `1` — and **V1 is still under
construction, not yet a compatibility contract**; see §2 rule 4a for exactly what that permits and
when it stops applying.
**Last updated:** 2 December 2026 (security remediation SEC-008 — §4.1: `HELLO` no longer carries
`display_name`, `platform`, `os_version` or `app_version`. Nothing ever read them; a receiver ignores
them when an older v1 build still sends them (§2 rule 1), which the new `vectors/hello/` pins. **This
is a wire change** — four fields removed from one message, none added, none changed meaning — made
under §2 rule 4a; `PAIR_REQUEST` keeps its `display_name` and `platform`. The accepted residual is
recorded in §4.1; see [ADR-012 Amendment A9](DECISIONS/ADR-012-spki-peer-identity.md)).
Previously 29 November 2026, later the same day (Phase 3B security policy — §4.2 and §4.5:
with a trusted peer stored, an unknown identity is refused `untrusted_peer` unless the user has opened
explicit pairing mode, and a refused handshake on a connection that reached the phone never changes
session state. **No message, field, value or error code changed**; see
[ADR-030 Amendment A2](DECISIONS/ADR-030-unauthenticated-connection-admission.md) and
[ADR-012 Amendment A3](DECISIONS/ADR-012-spki-peer-identity.md)).
Previously 29 November 2026 (security remediation SEC-002–SEC-005 — §1 gained the
admission bounds and deadlines a listener applies to connections that have not authenticated; §4.2's
rule is scoped to connections from **one identity**; §4.5's pairing rate limit is now specified
exactly and its "no pairing timeout" is **replaced by a 120 s pre-authentication deadline**; §8.2's
provider keeps accepting until the authorised bulk connection arrives. **No message, field, value or
error code changed**; every refusal uses an existing §4.6 code; see
[ADR-030](DECISIONS/ADR-030-unauthenticated-connection-admission.md)).
Previously 26 November 2026 (security remediation SEC-001/SEC-011 — §1 gained
`MAX_JSON_NESTING_DEPTH` (**16**), checked on the raw frame before it is parsed, with the existing
`malformed_frame` answer; §2 states what "hex" has always meant for an identifier: ASCII `0-9a-f`
only. **No field, value or existing bound changed, and no valid v1 frame is refused** — the deepest
one is 5; see [ADR-006 Amendment A1](DECISIONS/ADR-006-json-control-encoding.md#amendment-a1--26-november-2026--a-nesting-depth-bound-before-parsing)).
Previously 8 September 2026 (Phase 5 — §5 gained the follower-intent convention
(`command_seq: 0`), `RESUME`'s and `PLAYBACK_STATE`'s payloads, and the shared `MAX_WIRE_INT` bound;
§9's queue cap is corrected from 2 000 to **1 000** (2 000 does not fit `MAX_CONTROL_FRAME_BYTES`,
which does not move) and `status` is **removed** from `QUEUE_SNAPSHOT` (§9 called it untrusted in the
same paragraph that put it on the wire). §11 gained six vector directories. **No existing field
moved and no existing example changed**; see
[ADR-024](DECISIONS/ADR-024-synchronized-playback-integration.md).
Previously 4 September 2026 (Phase 2b — §4.4 gained §4.4.1: the `revision` and sample-rate
bounds, what does and does not move the revision, and the authentication gate `AUDIO_STATE` shares
with `VOICE_*`. §4.4's `intercom_mode` is now stated as a **superset** of §7.4's `mode` rather than a
mirror of it — the resolution of a contradiction in this document's own wording — and §7.4's `mode`
is no longer always `continuous`. **No wire field, value or existing bound changed**; see
[ADR-021](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md).
Previously 28 August 2026 (Phase 2a — §7 voice negotiation specified in full: schemas,
bounds, the authentication gate, the offerer rule and the generation guard. `VOICE_OFFER.ice_ufrag_hint`
removed, see §12 and [ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md)). Previously
27 August 2026, Phase 1b security spike — §4.5.1's exporter context wording corrected against
measured platform behaviour; see [ADR-018](DECISIONS/ADR-018-tls-exporter-channel-binding.md)
and [STATUS §2f](STATUS.md#2f-phase-1b-security-spike-27-august-2026-session)).
Machine-readable schemas and golden vectors land in `protocol/` during Phase 1, alongside the
codecs that consume them.

---

## 1. Scope and framing

The **control plane** carries everything except real-time voice: pairing, capabilities, clock
sync, playback commands, queue replication, catalogue manifests and transfer negotiation
([ARCHITECTURE §1.1](ARCHITECTURE.md#11-the-three-data-planes)).

| Property | Value |
|---|---|
| Transport | TCP over TLS 1.3, local network only |
| Service | `_ridelink._tcp` (DNS-SD), dynamic port |
| Encoding | UTF-8 JSON, one object per frame ([ADR-006](DECISIONS/ADR-006-json-control-encoding.md)) |
| Framing | `uint32` big-endian byte length ‖ JSON bytes |
| `MAX_CONTROL_FRAME_BYTES` | **262 144** (256 KiB) — the JSON body, excluding the 4-byte prefix |
| `MANIFEST_PAGE_SOFT_LIMIT_BYTES` | **196 608** (192 KiB) — sender-side page budget, §8.1 |
| `MAX_ENTRIES_PER_PAGE` | **256** |
| `MAX_VOICE_SDP_BYTES` | **16 384** (16 KiB) — one `VOICE_OFFER`/`VOICE_ANSWER` `sdp`, §7.5 |
| `MAX_VOICE_CANDIDATE_BYTES` | **512** — one `VOICE_ICE` `candidate`, §7.5 |
| `MAX_QUEUE_ITEMS` | **1 000** — the shared queue's cap, §9 ([ADR-024 §6](DECISIONS/ADR-024-synchronized-playback-integration.md)) |
| `MAX_WIRE_INT` | **9 007 199 254 740 991** (2^53 − 1) — every `uint64` field's bound, §5 |
| `MAX_JSON_NESTING_DEPTH` | **16** — the most containers (objects or arrays) enclosing any point of a frame, the envelope object counting as 1. The deepest v1 frame is `STATE_SNAPSHOT` at 5 (`payload.queue.items[]{…}`) ([ADR-006 Amendment A1](DECISIONS/ADR-006-json-control-encoding.md#amendment-a1--26-november-2026--a-nesting-depth-bound-before-parsing)) |
| Keepalive | `PING` every 2 s; peer declared lost after 6 s without an **accepted** `PONG` — one answering a `PING` this side sent on this connection within the last 6 s, each accepted once (§6, [ADR-031 §3](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md)). One keepalive `PING` is in flight at a time, its timeout bounds the whole round trip (write included), and judging liveness never waits on its write. The bound therefore holds while a write on the same connection is stalled; a network-loss retirement shuts the TCP send direction before it closes ([ADR-007 Amendment A3](DECISIONS/ADR-007-control-channel-over-tcp-tls.md), STATUS §4 problem 137), and since [ADR-012 Amendment A6](DECISIONS/ADR-012-spki-peer-identity.md) every Android close does, so Android sends no `close_notify` on any ending. Local behaviour; no wire change |
| `HELLO` exchange deadline | **6 s** from the end of the TLS handshake to a complete `HELLO`/`HELLO_ACK` exchange, on both sides; the connection is then closed. The same silence rule as the keepalive, applied before the keepalive exists. It bounds `HELLO` only; the §4.5 pairing wait that follows has its own deadline (below). Local behaviour; no wire change ([ADR-007 Amendment A2](DECISIONS/ADR-007-control-channel-over-tcp-tls.md), STATUS §4 problem 103) |
| TLS handshake deadline | **5 s** for the *whole* handshake, accepted or dialled — not per read, which a host trickling one byte at a time defeats. The connection is then closed ([ADR-030 §1](DECISIONS/ADR-030-unauthenticated-connection-admission.md)) |
| Unauthenticated connections held | at most **8** at once and **2 per remote address**, in each of two stages: TLS handshake → `accept()`, and `HELLO` → duplicate resolution. Beyond either bound a new connection is closed on arrival, never queued. A handshaken connection no `accept()` caller takes within **5 s** is closed (ADR-030 §1, §4) |
| Pre-authentication frame budget | an unauthenticated connection may send **16** frames that achieve nothing — undecodable, or of a type reserved for an authenticated session; the 17th ends it with `malformed_frame` (ADR-030 §4) |
| Pairing deadline | **120 s** from the six digits appearing to both users answering; then the pairing fails as a refusal does (§4.5) |

`MAX_CONTROL_FRAME_BYTES` is a defensive limit and does **not** move: a control message larger
than 256 KiB is a bug or an attack. Payloads that can legitimately grow without bound — the
library manifest being the only one in V1 — are **paginated** rather than accommodated by
raising the cap ([ADR-013](DECISIONS/ADR-013-paginated-manifest-sync.md)). A receiver that reads
a length prefix greater than `MAX_CONTROL_FRAME_BYTES` sends `ERROR/frame_too_large` and closes
the connection without reading the body.

`MAX_JSON_NESTING_DEPTH` is the same kind of limit and does not move either. A receiver checks it
on the raw body **before** handing the body to a JSON parser — never by letting a recursive parser
find out — with one linear pass that counts `[` and `{` outside strings (a string runs from an
unescaped `"` to the next unescaped `"`, a backslash escaping exactly one character). A frame that
nests deeper is answered exactly as any other unparseable frame (§2): `malformed_frame`, the frame is
dropped, and because the framing itself is intact the connection survives. The check applies to the
whole frame — an unknown envelope field is walked by the parser too — and to every connection,
authenticated or not. The scanner reads UTF-8, so a body in any other encoding is `malformed_frame`
as well: some JSON decoders accept UTF-16 or UTF-32 and detect it from the bytes, and in UTF-16 a
character such as U+5C22 (bytes `22 5C`) reads to a byte scanner as a quote and a backslash and can
hide the nesting after it. The other 11 levels are headroom for fields a later v1 peer may add, which
rule 1 of §2 obliges a receiver to tolerate. Before this bound, a few hundred nested arrays from an
unauthenticated peer on the Wi-Fi exhausted the reader's stack and killed the app on both platforms
(SEC-001).

**What a sender emits is strict, and what a receiver tolerates beyond that is not part of the
contract.** A sender writes RFC 8259 JSON in UTF-8: no byte-order mark, no duplicate keys, no trailing
commas, no comments, no unquoted or non-finite literals, no lone surrogates, no raw control characters
in a string. The two receivers' parsers (kotlinx.serialization on Android, Foundation's `JSONDecoder`
on iOS) do **not** reject the same malformed inputs, and nothing may rely on either's leniency
([ADR-006 Amendment A2](DECISIONS/ADR-006-json-control-encoding.md)): a duplicated key keeps its
**last** value on Android and its **first** on iOS — including the envelope's `type`; Android accepts
unquoted literals, `NaN`/`Infinity`, raw control characters, lone-surrogate escapes and a string
`"v": "1"`; iOS accepts a UTF-8 byte-order mark, trailing commas and a `seq` of `1.0`. Each phone
decodes a frame **once**, and its trust gate, pre-authentication allowlist and handler all read that
one decoded envelope, so a frame cannot pass a check as one message and be acted on as another on the
same phone; and no frame is ever forwarded to the other phone, so the two readings never meet. The
`MAX_JSON_NESTING_DEPTH` scan holds against both parsers' leniencies (Phase 4B P3, measured).

File bodies use a **separate TLS connection** so a large transfer cannot head-of-line-block a
`PAUSE`. Its frames are binary, not JSON (§8.2).

Voice never touches this plane: it is WebRTC/DTLS-SRTP, negotiated *through* it (§7).

---

## 2. Envelope

Every control frame is an object with a fixed envelope and a type-specific `payload`.

```json
{
  "v": 1,
  "type": "PLAY",
  "session_id": "01J9Z4M0Q7XK2V8R3T6Y1N5B",
  "sender_id": "b7c1e0d9a4f28356",
  "msg_id": "01J9Z4M128H3PQ4R5S6T7U8V9W",
  "seq": 412,
  "sent_at_mono_us": 88123456789,
  "requires_ack": true,
  "payload": { }
}
```

| Field | Type | Required | Meaning |
|---|---|---|---|
| `v` | int | yes | Protocol **major** version. Mismatch ⇒ refuse the session with `ERROR/version_mismatch`. |
| `type` | string | yes | Message type (§4–§9). Unknown types are **ignored, logged, not fatal** — this is the forward-compatibility rule. |
| `session_id` | ULID string | yes | Identifies one connected session. Fresh for every authenticated connection, including reconnects; not an authority or resume token (ADR-029). |
| `sender_id` | 16-hex string | yes | Durable `peer_id`, assigned at pairing. Before pairing completes, the sender's provisional `peer_id` proposal (§4.5). |
| `msg_id` | ULID string | yes | Unique per message. Used for ack correlation and duplicate suppression. |
| `seq` | uint64 | yes | Per-sender monotonic counter, starts at 1 per session. Gaps are detectable; duplicates are droppable. |
| `sent_at_mono_us` | uint64 | yes | Sender's **monotonic** microseconds. For diagnostics and RTT only — never for scheduling (§6). |
| `requires_ack` | bool | no (default `false`) | If true, receiver must reply `ACK`. |
| `payload` | object | yes | Type-specific. `{}` when empty — never `null`. |

**Rules that make evolution safe:**

1. Receivers **must ignore unknown `payload` fields** — additive changes are non-breaking and do not need a version bump. This applies to every message type including `MANIFEST_BEGIN` / `MANIFEST_PAGE` / `MANIFEST_END`; an unknown field inside a manifest entry is ignored, not a page error.
2. Receivers **must ignore unknown `type` values** — new message types can be introduced against an older peer.
3. `v` increments **only** on a breaking change to the envelope or to an existing field's meaning.
4. Capability negotiation (§4.3), not version arithmetic, gates optional features.
4a. **V1 is still mutable, and that is a deliberate, dated position — not an oversight.** RideLink has never been released: no store listing, no deployed peers, exactly two devices, and both are built from this repository at the same commit. Until the *first real release* — the first time the two phones are flashed with builds that are then relied on and not immediately replaced — **`v: 1` is the version under construction, not a compatibility contract.** Concretely:
   - A **required** payload field may be added to V1 without bumping `v`. Rule 1 covers *optional* additive fields; a required one is breaking for an older build, and V1 accepts that. `AUDIO_STATE.revision_epoch` ([§4.4.2](#442-revision_epoch--which-sender-session-a-revision-belongs-to), [ADR-021 Amendment A7](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md#amendment-a7--12-september-2026--an-audio_state-revision-floor-belongs-to-one-sender-lifetime)) is the first and so far only one.
   - Older development builds therefore have **no compatibility promise**, and no runtime backward-compatibility mechanism is required or wanted. Two peers must be built from the same commit; a mismatch surfaces as the ordinary field-level refusal the codec already performs.
   - After the first real release this paragraph stops applying and rule 3 governs alone: a required-field addition becomes a `v` bump, or a `§4.3` capability, whichever fits.
   The alternative — declaring V1 stable now and carrying compatibility shims for builds nobody is running — was rejected as pure cost. See [ADR-026](DECISIONS/ADR-026-session-lifecycle-teardown-and-restart.md) for where this was made explicit and why leaving both readings available was itself the bug.
5. Timestamps are always `_mono_us` (monotonic) or `_session_us` (session clock). No field ever carries wall-clock time. This naming convention is deliberate: a reviewer can spot a scheduling bug by field name alone.

**Hexadecimal means ASCII.** Every identifier this document describes as hex — `peer_id`,
`conn_tiebreak`, `identity_spki_sha256`, `content_hash`, `quick_id`, `voice_session_id`,
`revision_epoch`, `bulk_token`, the manifest `digest` — is made of exactly the sixteen ASCII
characters `0-9a-f`, one byte each. Uppercase is refused, not normalised (one canonical form), and so
is every non-ASCII character, including the fullwidth forms `０-９`, `ａ-ｆ` and `Ａ-Ｆ` that Unicode's
`Hex_Digit` property admits. This is not a new rule; iOS had been testing `Hex_Digit` and accepting
what Android refused (SEC-011). `protocol/vectors/hex-identifiers/` pins it.

**ULIDs mean ASCII too.** Every ULID a receiver validates — `manifest_id`, `transfer_id` (including
`TRANSFER_OFFER`'s) and `queue_item_id` — is exactly **26** characters, each one of the 32 single-byte
ASCII characters of uppercase Crockford base32, `0123456789ABCDEFGHJKMNPQRSTVWXYZ` (no `I`, `L`, `O`,
`U`). Lowercase is refused, not normalised, and so is every non-ASCII character: the check is made on
the value's bytes, before any case conversion or Unicode equivalence could fold a look-alike into the
alphabet. That is not a new rule either — it is what both platforms' `Ulid.generate()` produce and what
Android always checked — but iOS compared `Character`s, whose equality is canonical equivalence, and
so accepted U+212A KELVIN SIGN as `K` (Phase 4B P2). `protocol/vectors/ulid-identifiers/` pins it.
`session_id` and `msg_id` are ULID-shaped but neither platform validates their format; neither is an
authority (the table above).

Note that rule 1 and the sizing rules of §8.1 interact: a page is sized by its **encoded byte
length**, never by field count, so an added field cannot silently push a page over the frame cap.

### 2.1 Replay and ordering

- Per sender, a frame with `seq` ≤ the highest already applied is **dropped** (idempotent replay defence).
- A gap in `seq` on a reliable ordered transport means frames were lost, which on TCP means the connection is broken ⇒ transition to `RECONNECTING` rather than attempting repair.
- `msg_id`s seen in the last 256 messages are remembered to suppress duplicates across a reconnect that replays a small tail.
- **Playback commands are ordered by `command_seq` assigned by the leader (§5), never by `seq` or by timestamp comparison.**

---

## 3. Message catalogue

| Group | Types | Phase |
|---|---|---|
| Session | `HELLO`, `HELLO_ACK`, `CAPABILITIES`, `AUDIO_STATE`, `ACK`, `ERROR`, `BYE` | 1 |
| Pairing | `PAIR_REQUEST`, `PAIR_CONFIRM`, `PAIR_RESULT` | 1 |
| Health/clock | `PING`, `PONG`, `METRICS` | 1 |
| Resync | `STATE_REQUEST`, `STATE_SNAPSHOT` | 1 |
| Voice | `VOICE_OFFER`, `VOICE_ANSWER`, `VOICE_ICE`, `VOICE_STATE` | 2 |
| Catalogue | `MANIFEST_REQUEST`, `MANIFEST_BEGIN`, `MANIFEST_PAGE`, `MANIFEST_END`, `MANIFEST_ABORT` | 4 |
| Transfer | `TRANSFER_REQUEST`, `TRANSFER_OFFER`, `TRANSFER_PROGRESS`, `TRANSFER_RESULT`, `TRANSFER_CANCEL` | 4 |
| Playback | `PLAY`, `PAUSE`, `RESUME`, `SEEK`, `NEXT`, `PREVIOUS`, `POSITION_REPORT`, `PLAYBACK_STATE` | 5 |
| Queue | `QUEUE_ADD`, `QUEUE_REMOVE`, `QUEUE_MOVE`, `QUEUE_SNAPSHOT` | 5 |

There is no single-frame `MANIFEST` message and no separate `MANIFEST_DELTA`. Both a full
catalogue and a delta are carried by the same paginated `BEGIN`/`PAGE`/`END` sequence,
distinguished by `MANIFEST_BEGIN.kind` (§8.1).

---

## 4. Session establishment

### 4.1 Handshake

```
        A (initiator)                              B (acceptor)
             │                                          │
             │──── TCP connect + TLS 1.3 handshake ─────►│
             │◄──── certificates exchanged ─────────────►│
             │                                          │
             │  both sides check the SPKI pin. unknown peer → §4.5 pairing,
             │  and the session stays in PAIRING until §4.5 completes
             │                                          │
             │──── HELLO ──────────────────────────────►│
             │◄─── HELLO_ACK ───────────────────────────│
             │                                          │
             │  both sides resolve duplicate connections → §4.2
             │                                          │
             │◄─── CAPABILITIES ───────────────────────►│   (both directions)
             │◄─── AUDIO_STATE ────────────────────────►│   (both directions)
             │◄─── PING/PONG × 11 (clock sync, §6) ────►│
             │                                          │
             ▼                                          ▼
        state = CONNECTED                        state = CONNECTED
```

**The diagram is the trusted path.** For an unknown peer, everything from `CAPABILITIES` onward
waits for §4.5 to complete: the session is in `PAIRING` from the moment the peer is selected until
both users have confirmed the six digits and the pin has been written
([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md)). A completed TLS handshake is a
transport, not an authenticated session, and it never by itself produces `CONNECTED`.

Before the trust gate opens, a connection may carry only `PING`, `PONG`, `PAIR_REQUEST`,
`PAIR_CONFIRM`, `PAIR_RESULT`, `BYE` and `ERROR`. Anything else is dropped exactly as an unknown
type is (§2 rule 2) — including, in particular, every message type Phase 2 adds, unless it is added
to that list deliberately.

**These seven are answered only for the connection they were read from**
([ADR-025 §4](DECISIONS/ADR-025-inbound-control-frame-provenance.md)). Because they are exempt from
the authentication-generation gate by design, they are the one family that carries no generation to
check, so a receiver binds them to their connection instead: a frame read from a connection that is
no longer the surviving one is dropped. A read loop is not cancelled when its connection ends, so
without that binding a retired connection's `PONG` would feed the *successor's* clock and a retired
connection's `PAIR_CONFIRM` would satisfy §4.5's remote half for a *different* peer's exchange.

`HELLO` payload:

```json
{
  "peer_id": "b7c1e0d9a4f28356",
  "protocol_versions": [1],
  "session_id_proposal": "01J9Z4M0Q7XK2V8R3T6Y1N5B",
  "identity_spki_sha256": "sha256:938a44abe44950481ccd985943bb4a04fe04d21b07a7a46e266f3f122c2903f7",
  "conn_tiebreak": "5e2a9c40b7f13d86e0a4c95b28f7d613"
}
```

This example is the `protocol-example-identity` row of `vectors/hello/`, and every value in it is
fabricated.

**`HELLO` carries no device metadata** ([ADR-012 Amendment A9](DECISIONS/ADR-012-spki-peer-identity.md), SEC-008).
It is written before the trust gate to whoever completed TLS — including a phone that is about to be
refused `untrusted_peer` or `pin_mismatch` — so it carries the five fields the handshake reads and
nothing else: no device name, no platform, no OS version, no app version. The name a user confirms
travels only in `PAIR_REQUEST` (§4.5), on the surviving connection, during a pairing, and is
sanitised there; nothing in V1 needs a platform or version from the peer (§4.3's `CAPABILITIES` is
the place for anything that ever does, after authentication).

*Compatibility.* A v1 build from before 2 December 2026 still sends `display_name`, `platform`,
`os_version` and `app_version` in `HELLO`. A receiver ignores them (§2 rule 1) — they never
affected a decision, and `vectors/hello/` pins that a `HELLO` with them, without them, with only some
of them, or with hostile values in them gets the same verdict and the same `HELLO_ACK`. The change
is compatible in **both** directions: an older v1 receiver never required the four fields either (its
acceptor reads exactly the five above), so it accepts the new `HELLO` unchanged. No field was added
and none changed meaning, so §2 rule 4a is not even needed; it is named only because this is a V1
wire change.

*Residual, accepted.* Removing the metadata does not make the phone anonymous to a peer that
completes TLS. `peer_id` and `identity_spki_sha256` are persistent by design — they *are* the pinned
identity (ADR-012) — and the certificate presented in the TLS handshake carries the same public key,
so any phone on the same network that completes a TLS handshake can recognise this phone again
across sessions. That is inherent to pinning one long-lived key, and changing it is an identity
redesign, which SEC-008 deliberately is not. What SEC-008 removes is everything *beyond* that
correlator: what kind of phone it is, what it is called, and which builds it runs.

| Field | Meaning |
|---|---|
| `peer_id` | 16 lowercase hex characters (§2). Persistent; selects the stored pin. |
| `protocol_versions` | The wire versions this build speaks. `[1]` in V1. |
| `identity_spki_sha256` | `"sha256:"` ‖ lowercase hex of `SHA-256(DER SubjectPublicKeyInfo)` of the sender's long-term identity key. The **only** pinned identity value ([ADR-012](DECISIONS/ADR-012-spki-peer-identity.md)). 64 hex characters. |
| `conn_tiebreak` | 16 random bytes as 32 lowercase hex characters. Generated per app process per discovery session, stable across every connection that process opens or accepts in that session, never persisted, unrelated to `peer_id` and to the discovery handle. Used **only** by §4.2. |
| `session_id_proposal` | Resolved deterministically on the surviving connection: the **leader's** proposal wins. |

`HELLO_ACK` echoes the accepted `session_id` and `protocol_version`, carries the acceptor's own
`identity_spki_sha256` and `conn_tiebreak`, and states `leader_peer_id` — computed, not
negotiated: the lexicographically smaller `peer_id`
([ARCHITECTURE §5](ARCHITECTURE.md#5-leadership-and-command-ordering)). Both sides compute it
independently and it must agree; disagreement is `ERROR/leader_mismatch`.

**SPKI pin check.** After the TLS handshake, each side computes `identity_spki_sha256` from the
peer's presented certificate and compares it to the stored pin for that `peer_id`:

| Outcome | Action |
|---|---|
| No stored pin for this peer | → §4.5 pairing (SAS confirmation required) |
| Stored pin matches | Silent connect. No code, no prompt — even if the certificate itself was re-issued (§4.5.3) |
| Stored pin does not match | `ERROR/pin_mismatch`, close, surface a security warning. **Never** auto-re-pair |
| Certificate structurally invalid, expired or not yet valid | `ERROR/certificate_invalid` — reported distinctly so clock skew is not misreported as an attack |

The value in `HELLO.identity_spki_sha256` is **advisory only**: it is cross-checked against the
value computed from the TLS certificate and a mismatch is `ERROR/identity_mismatch`. Trust never
derives from a field a peer can choose.

### 4.2 Duplicate and simultaneous connections

Both peers advertise *and* browse, so both may call `connect()` at nearly the same instant and
two TCP connections can exist between the same pair. Exactly one must survive
([ADR-015](DECISIONS/ADR-015-duplicate-connection-resolution.md)).

**Scope.** The rule compares two connections **from the same identity** — the same claimed
`peer_id` *and* the same `identity_spki_sha256` proved by the certificate — and nothing else.
Connections from different identities are never resolved against each other; a newer connection in
the same direction from the same identity replaces the older, which is closed with
`BYE { reason: "duplicate_connection" }` ([ADR-015 Amendment A3](DECISIONS/ADR-015-duplicate-connection-resolution.md)).

**The rule.** Once both `conn_tiebreak` values are known on a connection (i.e. after
`HELLO`/`HELLO_ACK`):

> The surviving connection is the one **initiated by the peer with the lexicographically larger
> `conn_tiebreak`**. Equivalently: the peer with the *smaller* `conn_tiebreak` keeps the
> connection it accepted and drops the one it initiated.

Comparison is over the 32-character lowercase hex string, which is byte-order-identical to an
unsigned big-endian comparison of the 16 raw bytes. Both peers see the same pair of values on
both connections and therefore reach the same verdict with no extra round trip.

`conn_tiebreak`, not `peer_id`, is the key. Three reasons:

1. It works **before** pairing, when no durable `peer_id` exists yet. Deduplication must happen before `PAIR_REQUEST`, or a simultaneous first meeting would display two different SAS codes.
2. It keeps connection ownership **independent of leadership**. Leadership is the smaller `peer_id`, always, regardless of which side called `connect()` ([ADR-010](DECISIONS/ADR-010-internal-leader-election.md)). Using `peer_id` for both would make the two rules structurally indistinguishable and an implementation could conflate them without any test noticing.
3. It is ephemeral, so it leaks nothing durable if observed.

**Resolution procedure**

| Situation | Behaviour |
|---|---|
| Second connection's HELLO exchange completes while the peer is still in `CONNECTING` | Apply the rule. The loser receives `BYE { reason: "duplicate_connection" }`, then the connection is closed: iOS sends TLS `close_notify`, then FIN; Android shuts the TCP send direction down first and sends FIN without `close_notify`, so that a close never waits on a peer that stopped reading ([ADR-012 Amendment A6](DECISIONS/ADR-012-spki-peer-identity.md), [ADR-007 Amendment A3](DECISIONS/ADR-007-control-channel-over-tcp-tls.md)). Either is a close to every reader. The winner proceeds to `CAPABILITIES`. |
| `conn_tiebreak` values are byte-identical (probability 2⁻¹²⁸) | Both sides close **both** connections, regenerate `conn_tiebreak`, wait 500–1500 ms jittered, retry. |
| A new inbound connection arrives from a peer whose session has already reached `CONNECTED` | Rejected immediately with `ERROR { code: "session_already_active", fatal: true }` and closed. No HELLO processing, no state change, no effect on the live session. |
| A new inbound connection arrives while in `RECONNECTING` | Treated as a normal reconnect attempt and subject to the rule above; whichever connection survives resumes the existing `session_id`. Only the identity that authenticated earlier in this discovery session, still trusted by its stored pin, may reconnect; any other identity is refused with `ERROR { code: "untrusted_peer", fatal: true }` after `HELLO` and is never offered pairing ([ADR-030 §2](DECISIONS/ADR-030-unauthenticated-connection-admission.md)). |
| A connection arrives while the only session is an **unconfirmed pairing** (§4.5) | From a peer whose stored pin matches: it takes the slot; the pairing ends with `ERROR { code: "session_already_active", fatal: true }` and its code disappears from the screen. From the same identity as the pairing: a duplicate, as above. From any other unknown identity: refused with `session_already_active` — one pairing at a time (ADR-030 §3). A `HELLO` the handshake itself refuses in this state (malformed, `pin_mismatch`, `certificate_invalid`, …) is answered with its `ERROR` and closed **without** a state change: its `HELLO` ran only to find out whether it may take the slot (ADR-030 Amendment A1). Local behaviour; no wire change. |
| Any inbound connection whose `HELLO` the handshake refuses, in any state | Answered with its `ERROR` and closed. It never changes local session state, and the local user is alerted at most once per discovery session for it — `pin_mismatch` counted separately and never hidden by another alert ([ADR-012 Amendment A3](DECISIONS/ADR-012-spki-peer-identity.md)). A refusal of a connection this phone **dialled** is the user's own attempt failing and is surfaced as before. Local behaviour; no wire change. |

**Invariants this produces**

- Exactly one control connection per peer pair, ever.
- `HELLO` is processed at most once per surviving connection; the loser's `HELLO` produces no session, no clock sync and no capability exchange.
- No reconnect loop: `BYE` already suppresses reconnect (§4.6), and `duplicate_connection` additionally must not increment `reconnect_count`, must not raise a user-visible error, and must not be logged as a fault.
- No duplicated command stream and no split brain: the loser is closed before `command_seq` can be assigned on it.
- First-time pairing and trusted reconnect use the **same** rule, so there is one code path and one set of tests.

Because both peers detect a link loss at the same moment and retry together, this race is
*expected* on every reconnect, not exotic. The jittered backoff of §10 reduces its frequency;
this rule makes its outcome correct.

### 4.3 `CAPABILITIES` — declared, static

Sent once per session in both directions, immediately after §4.2 settles. Describes what a peer
*can* do. Runtime audio state lives in `AUDIO_STATE` (§4.4), not here.

```json
{
  "capabilities_revision": 1,
  "audio": {
    "endpoint_class": "bluetooth",
    "supported_profiles": ["media_stereo", "duplex_wideband", "duplex_narrowband", "builtin"],
    "profile_coupling": "input_forces_output",
    "voice_codecs": ["opus/48000/2", "opus/16000/1"],
    "webrtc_supported": true,
    "playback_rate_control": true,
    "confidence": "assumed"
  },
  "library": { "track_count": 1284, "hash_complete": false, "formats": ["mp3","aac","m4a","flac"] },
  "features": ["transfer.v1", "sync.v1", "queue.v1", "manifest.paged.v1", "vox"],
  "limits": {
    "max_transfer_bytes": 536870912,
    "max_chunk_bytes": 65536,
    "max_control_frame_bytes": 262144,
    "max_manifest_page_bytes": 196608
  }
}
```

`features` is the extension point: a peer offers only what it implements, and both sides
intersect. This is how a newer app stays compatible with an older one without bumping `v`.

`playback_rate_control` matters — the drift ladder's rate-nudge tier
([ARCHITECTURE §7.3](ARCHITECTURE.md#73-drift-correction)) requires it on **both** peers;
without it the ladder degrades to dead-band plus hard seek.

`limits.max_manifest_page_bytes` is the page budget this peer will *accept*. A sender uses
`min(own soft limit, peer's max_manifest_page_bytes)` (§8.1), which makes the budget negotiable
without a version bump.

#### 4.3.1 Audio capability vocabulary

Wire values are deliberately **platform-neutral**: no `A2DP`, `HFP`, `AVAudioSession` or
`AudioManager` string ever appears on the wire
([ADR-016](DECISIONS/ADR-016-effective-audio-capability-model.md)). The mapping from platform
profile names to these values lives in each platform's route layer, in one place.

| Field | Values | Meaning |
|---|---|---|
| `endpoint_class` | `bluetooth` · `wired` · `builtin_speaker` · `builtin_earpiece` · `other` · `unknown` | What kind of audio device this peer's audio is going to |
| `supported_profiles`, `*_profile` | `media_stereo` · `duplex_narrowband` · `duplex_wideband` · `duplex_wide_stereo` · `builtin` · `none` · `unknown` | See below |
| `profile_coupling` | `independent` · `input_forces_output` · `unknown` | **The field that matters.** `input_forces_output` = opening the microphone drags the *output* onto the duplex profile too |
| `confidence` | `measured` · `assumed` · `unknown` | `measured` only once real hardware behaviour is recorded in [`PHASE0_RESULTS.md`](PHASE0_RESULTS.md) |

Profile values, by what they can carry rather than by which Bluetooth profile implements them:

| Value | Duplex? | Quality | Typical reality |
|---|---|---|---|
| `media_stereo` | no | media-quality stereo output only | Bluetooth media streaming |
| `duplex_narrowband` | yes | ≈8 kHz both directions | legacy hands-free |
| `duplex_wideband` | yes | ≈16 kHz both directions | modern hands-free |
| `duplex_wide_stereo` | yes | media-quality output *with* usable input | wired headset, built-in, next-gen Bluetooth audio |
| `builtin` | yes | device speaker + device mic | phone with nothing attached |
| `none` | — | no route | no output device |
| `unknown` | ? | ? | route not yet determined, or the platform did not tell us |

`profile_coupling: "input_forces_output"` is the correction that matters: the previous model
listed an output route and an input route as if they were independent, which is false for the
common Bluetooth case and misleading in exactly the situation the product is most at risk from.

### 4.4 `AUDIO_STATE` — effective, runtime

The **effective duplex state right now**. Sent in both directions at `CONNECTED`, at ride start,
and unsolicited on every change: route change, microphone open or close, profile switch, and both
edges of a route transition.

```json
{
  "revision": 7,
  "revision_epoch": "9f2c41e08b7d63a5c0e4917b2d85f36a",
  "endpoint_class": "bluetooth",
  "microphone_open": true,
  "effective_output_profile": "duplex_wideband",
  "effective_input_profile": "duplex_wideband",
  "effective_output_sample_rate_hz": 16000,
  "effective_input_sample_rate_hz": 16000,
  "media_quality": "reduced",
  "route_state": "stable",
  "intercom_mode": "ptt",
  "confidence": "measured"
}
```

| Field | Values / type | Notes |
|---|---|---|
| `revision` | uint64, strictly increasing per sender per session, and **bounded at `MAX_AUDIO_STATE_REVISION`** | Receiver drops a lower **or equal** revision — an equal one is a retransmit — **when `revision_epoch` matches what it holds**. Reordering cannot resurrect a stale route. `revision` counts *observable changes*, not callbacks: a sender that has nothing new to say does not move it (§4.4.1). |
| `revision_epoch` | string, exactly 32 lowercase hex characters | **Which of the sender's `revision` namespaces this `revision` belongs to** (§4.4.2, [ADR-021 Amendment A7](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md#amendment-a7--12-september-2026--an-audio_state-revision-floor-belongs-to-one-sender-lifetime)). 16 CSPRNG bytes, minted when the sender's publisher begins a lifetime and constant for all of it. Two revisions are comparable **only** when their epochs are equal. Uppercase hex is **rejected**, not normalised — one canonical form, as for `voice_session_id` (§7.5). |
| `microphone_open` | bool | Whether the capture device is *open*, not whether speech is being transmitted. PTT and VOX gate transmission, not the device (ARCHITECTURE §6.4). |
| `effective_*_profile` | profile enum (§4.3.1) | What is *actually* active, after any coupling has taken effect |
| `effective_*_sample_rate_hz` | int, or `null` if unknown | |
| `media_quality` | `full` · `reduced` · `unavailable` · `unknown` | Derived, not measured: `reduced` whenever `effective_output_profile` is a **narrowed** duplex profile — `duplex_narrowband` or `duplex_wideband`. `duplex_wide_stereo` and `builtin` are duplex but not narrowed, so they are `full` ([ADR-016 Amendment A1](DECISIONS/ADR-016-effective-audio-capability-model.md#amendment-a1--28-august-2026--correction-media_quality-is-about-narrowed-duplex-not-duplex) corrected the earlier "duplex and not `duplex_wide_stereo`" wording, which contradicted this section's own representable-states table for `builtin`) |
| `route_state` | `stable` · `transitioning` | `transitioning` is sent at the start of a route change and superseded by `stable` when it settles. A peer must not report drift or sync failure while its own or its peer's `route_state` is `transitioning`. |
| `intercom_mode` | `continuous` · `vox` · `ptt` · `disabled` | Present here so the diagnostics screen needs one message, not two. A **superset** of `VOICE_STATE.mode`'s three values by one: `disabled` describes the *absence* of a voice session, which §7.4's field never has to describe. Mode E therefore reports `intercom_mode: "disabled"` **and** `mode: "ptt"` — it is a PTT policy whose button is never released ([ADR-021 §3](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md), which records this as the resolution of this table's own earlier "mirrors `VOICE_STATE.mode`" wording) |
| `confidence` | as §4.3.1 | |

Representable states, all of which the FR-023 diagnostics screen must render for **both** peers:

| Situation | `endpoint_class` | `microphone_open` | `effective_output_profile` | `media_quality` |
|---|---|---|---|---|
| Music only, Bluetooth | `bluetooth` | `false` | `media_stereo` | `full` |
| Intercom active, Bluetooth | `bluetooth` | `true` | `duplex_wideband` | `reduced` |
| Wired headset | `wired` | `true` | `duplex_wide_stereo` | `full` |
| Nothing attached | `builtin_speaker` | `true` | `builtin` | `full` |
| Mid route change | any | any | previous value | previous value, `route_state: transitioning` |
| Platform gave us nothing | `unknown` | `false` | `unknown` | `unknown` |

#### 4.4.1 Bounds, the revision rule, and the authentication gate

| Constant | Value | Why this number |
|---|---|---|
| `MAX_AUDIO_STATE_REVISION` | **9 007 199 254 740 991** (2^53 − 1) | A JSON number is a double in one of the two platform decoders, so a larger `revision` could not round-trip identically on both phones. A bound both platforms enforce beats a range only one can represent — the same reasoning as `MAX_VOICE_MLINE_INDEX` (§7.5). A revision counts observable audio-state changes within one session, so this is roughly 285 million years at one change per microsecond |
| `MAX_AUDIO_STATE_SAMPLE_RATE_HZ` | **768 000** | Beyond any audio endpoint that exists. Bounds the field without guessing at a real maximum; a negative or absurd rate is rejected rather than shown on a diagnostics screen |

**The revision means "the state changed", not "a callback fired."** A sender computes the §4.4
projection of its current audio state and sends it only when that projection differs from the last
one it sent; the revision does not move otherwise. Two consequences are worth stating because they
are easy to get wrong in the other direction:

- Changing something §4.4 does **not** carry — a platform interruption flag, a route-change reason, a
  measured transition duration — produces **no** frame and no new revision. Those are local
  diagnostics; the peer's view is unchanged, so saying so again would be noise.
- Reaching `CONNECTED` and starting a ride send a frame **regardless**, because a peer that has just
  connected has never seen any of this sender's state and "nothing changed" is not a reason to stay
  silent.

The revision is **not** reset by a duplicate-connection resolution, a control reconnect or a voice
rebuild — it is per sender per *session* — so a peer can always order two reports it receives.

**And when the sender's session does end, the receiver is told.** §4.4.2 is the other half of this
sentence, and without it "per sender per session" is a rule only the sender can apply.

#### 4.4.2 `revision_epoch` — which sender session a `revision` belongs to

§4.4.1 says the `revision` is per sender per *session* and survives a control reconnect. Both halves
are deliberate, and together they leave a gap the receiver cannot close on its own: when the sender's
session genuinely **does** end — its process restarted — its counter restarts at 1, and a receiver that kept the old floor refuses every genuine message until
the new counter climbs past a number from a session that no longer exists. Nothing else on the wire
distinguishes the two cases: `peer_id` is durable across a restart, `session_id` is negotiated per
handshake and therefore moves on an ordinary reconnect the counter survives, and `conn_tiebreak`
(§4.2) scopes duplicate-connection resolution rather than this.

`revision_epoch` closes it. **The rule is one sentence: a `revision` floor belongs to exactly one
`revision_epoch`.**

| The received `revision_epoch` is… | The receiver | Because |
|---|---|---|
| the first one it has seen | accepts | there is no floor yet |
| equal to the held one | applies §4.4.1's rule unchanged: strictly greater, or dropped | the two numbers are from one counter and are comparable |
| one it has never held | **accepts**, and records the epoch it replaces as superseded | a new sender session; the old floor describes a counter that no longer exists |
| one it has already superseded | **drops, and counts the drop** | a straggler from a session that is over cannot replace the one that replaced it |

A receiver remembers a **bounded** number of superseded epochs (8 — the same bound ADR-024 Amendment
A6's loss ledger uses, and for the same reason: the values come from a peer). A straggler from a
session old enough to have been evicted is no longer refused by *this* rule; it is still refused by
[ADR-025](DECISIONS/ADR-025-inbound-control-frame-provenance.md)'s generation gate, because a new
sender session can only begin after that sender has torn its control connection down.

**Sender rules.** A sender mints a fresh `revision_epoch` in the same operation that restarts its
`revision`, and in no other — an epoch that moved without the counter restarting, or a counter that
restarted without the epoch moving, each break the receiving rule above. A frame naming an epoch is
only put on the wire while that epoch is the sender's live one.

**This is not a restatement of ADR-025.** That rule asks which *connection* authorised a frame; this
one asks which of the sender's *counters* a number came from. A frame can be perfectly live by the
first rule and belong to a dead session by the second, which is precisely the case §4.4.1 left open.

**`AUDIO_STATE` is absent from §4.1's pre-authentication frame list, and that absence is its access
control** — the same construction §7.1 gives `VOICE_*`. A connection that has completed TLS but not
passed the RideLink trust gate ([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md)) drops
it exactly as it drops an unknown type (§2 rule 2), and the refusal is counted, because "it never
happened" and "it happened and was refused" are different facts. A peer that has not been
authenticated has no business telling this device what its audio is doing, and §4.1's handshake
diagram already puts `AUDIO_STATE` on the trusted path.

A **malformed** `AUDIO_STATE` is dropped and the control connection **survives**: a missing field, a
wrong JSON type, a negative revision, a `revision_epoch` that is not 32 lowercase hex, or an
out-of-range sample rate makes the message unusable, not the connection — exactly as for a malformed `PING` (§6) or `VOICE_*` (§7.4). An **unrecognised**
enum value is tolerated as `unknown` (or `stable`, for `route_state`) per §4.3.1's
forward-compatibility rule, and is not malformed.

### 4.5 Pairing — first meeting only

Runs **only on the surviving connection** (§4.2), so exactly one SAS code is ever shown.

```
A                                                                  B
│─ PAIR_REQUEST { display_name, platform, identity_spki_sha256 } ──►│
│                                                                   │
│  both derive sas6 from the TLS exporter (§4.5.1)                  │
│  both display the same 6 digits; both users confirm               │
│                                                                   │
│─ PAIR_CONFIRM { sas6_accepted: true } ───────────────────────────►│
│◄─ PAIR_RESULT { accepted: true, peer_id, identity_spki_sha256 } ───│
```

- On success each side persists `{ peer_id, identity_spki_sha256, display_name, paired_at, last_seen_at }` — the **trusted peer record**. `identity_spki_sha256` is the pin. Only then does the session leave `PAIRING`, and it does so **on this same connection** — a second handshake would produce a second exporter, so the code the users compared would no longer bind the session in use.
- Rate limit: 3 pairing attempts per minute per remote address — a sliding 60 s window; an attempt is counted when the six digits are about to be shown, a refused attempt is not counted, and a trusted reconnect is never an attempt. A fourth attempt inside the window is answered `ERROR { code: "pairing_rate_limited", fatal: true }` and closed ([ADR-030 §2](DECISIONS/ADR-030-unauthenticated-connection-admission.md)).
- Deadline: **120 s** from the code appearing. A pairing neither user has answered by then fails as a refusal does — `ERROR { code: "pairing_rejected", fatal: true }`, nothing persisted, a deliberate close. v1 previously had **no** pairing timeout, on the grounds that two people comparing digits have no defensible deadline; that left an unattended prompt from any host on the network holding the one session slot for ever, and 120 s is twenty times what comparing six digits takes (ADR-030 §3 records the options).
- Pairing is offered only while this discovery session has authenticated nobody. Once a peer has passed the trust gate, the session belongs to that identity until it ends (§4.2).
- **Explicit pairing mode.** A phone that already has a trusted-peer record offers pairing to an identity with no stored pin **only** while its user has explicitly opened pairing mode ("Pair a new phone"); otherwise that identity is answered `ERROR { code: "untrusted_peer", fatal: true }` after `HELLO` and closed. Pairing mode admits one pairing and closes when it succeeds or fails, on any authentication, on Cancel, after 120 s, and whenever discovery restarts. A phone with no trusted-peer record pairs exactly as above, with no extra step. Pairing mode never touches a stored pin: a known `peer_id` with a different key is still `pin_mismatch` ([ADR-030 Amendment A2](DECISIONS/ADR-030-unauthenticated-connection-admission.md)). Local behaviour; no wire change.
- On failure — either user refuses, a `PAIR_*` frame's advertised identity contradicts the certificate, a frame is malformed, or the exporter is unavailable — **nothing is persisted**, both sides drop the code, and the connection is closed as a *deliberate* end (not a link loss), so §10's reconnect ladder cannot silently re-offer a pairing someone just refused. A peer that refuses sends `ERROR { code: "pairing_rejected", fatal: true }` first; the receiver surfaces the peer's `code` to its user **only** if it is one of §4.6's defined codes, and otherwise reports `pairing_rejected`. A remote peer must not be able to choose the text of a security message.
- **`display_name` is untrusted text** ([ADR-012 Amendment A5](DECISIONS/ADR-012-spki-peer-identity.md), SEC-009). A receiver sanitises `PAIR_REQUEST.display_name` before it reaches the prompt, the trusted-peer record or a log line, and again when a stored record is read: line breaks, tabs and Unicode space separators become one space; C0/C1 controls, every bidirectional control, invisible format characters, Hangul fillers, interlinear annotation, the tag block and U+FFFE/U+FFFF are removed (ZWJ/ZWNJ are kept); the result has single inner spaces and no leading/trailing space, and is at most **64 Unicode scalar values** counted as received (a longer name keeps 63 and ends in "…"). **No Unicode normalisation is applied** ([ADR-012 Amendment A7](DECISIONS/ADR-012-spki-peer-identity.md)): every scalar that survives is kept, in order, so the result depends on no platform's Unicode tables and sanitising it again changes nothing. The rule is pinned by `vectors/display-name/`. The name is shown as *reported by the other phone* and is **never** an authentication, authorisation or pairing input. `PAIR_REQUEST` is the only message that carries one: `HELLO` no longer does (§4.1, SEC-008), and a receiver ignores the `HELLO.display_name` an older v1 build still sends. Only the initiator of the surviving connection sends `PAIR_REQUEST`, so only the acceptor learns a name. The initiator's trusted peer record stores the acceptor's `peer_id` as its `display_name` (STATUS problem 165; unchanged by SEC-008, because the `HELLO` name was never read). Local behaviour; no wire change.
- **Forgetting a trusted peer** ([ADR-012 Amendment A4](DECISIONS/ADR-012-spki-peer-identity.md), SEC-007) removes its record — the pin first, persisted second, a failed write reported to the user — and ends whatever it still holds: an authenticated connection with `BYE { reason: "user_ended" }` and a local deliberate end (its authentication generation, and with it every bulk token, retires), or — through the user-ended teardown — a reconnecting session it owns. A connection whose pin was decided before the forget is refused `untrusted_peer` at promotion. Afterwards that `peer_id` is an unknown identity: §4.5 pairing — with pairing mode if another record is stored — is the only way back, and writes a fresh pin only after both users confirm. Local behaviour; no wire change.
- The **TLS exporter secret** binds the code to this specific TLS session and to both certificates. A man-in-the-middle terminates two distinct TLS sessions and therefore cannot produce matching codes on the two screens. This is what makes the confirmation a real check rather than theatre.

#### 4.5.1 The six-digit SAS — exact construction

Both platforms must produce byte-identical output from identical input. The algorithm is fully
specified here; there is nothing left to an implementer's judgement.

```
Step 1 — TLS 1.3 exporter (RFC 8446 §7.5)

    label   = "EXPORTER-RideLink-SAS-v1"     ASCII, 24 bytes, no trailing NUL
    context = the TLS 1.3 EMPTY context value
    length  = 32

    S = TLS-Exporter(label, context, length)      # 32 bytes

Step 2 — take exactly the first 4 bytes, most-significant first

    b = S[0], S[1], S[2], S[3]

Step 3 — interpret as an unsigned 32-bit BIG-ENDIAN integer

    n = (b[0] << 24) | (b[1] << 16) | (b[2] << 8) | b[3]        # 0 .. 4294967295

Step 4 — reduce

    value = n mod 1000000                                       # 0 .. 999999

Step 5 — format

    sas6 = decimal digits of `value`, left-padded with '0' to EXACTLY 6 characters
```

Each platform's concrete call, so nothing is left to inference
([ADR-018](DECISIONS/ADR-018-tls-exporter-channel-binding.md)):

| Platform | Call | Available from |
|---|---|---|
| Android | `android.net.ssl.SSLSockets.exportKeyingMaterial(socket, "EXPORTER-RideLink-SAS-v1", new byte[0], 32)` | API **31** — exactly the ADR-011 `minSdk` |
| Apple | `sec_protocol_metadata_create_secret(metadata, 24, "EXPORTER-RideLink-SAS-v1", 32)` | iOS 12.0 |

Points that were previously ambiguous or wrong, made explicit:

- **Exactly six digits, always.** The old specification took 20 bits (0…1 048 575) and converted to decimal, which can produce **seven** digits. The `mod 1000000` in step 4 is what guarantees the range, and the left-pad in step 5 is what guarantees the width. `000000` is a valid code and must display as six zeroes, never as `0`.
- **Under TLS 1.3 there is no "absent" context.** RFC 8446 §7.5 always hashes a context value, so an absent context and an empty one are the *same input* — unlike RFC 5705 / TLS 1.2, where they differ. This matters because Apple's public API offers no way to pass a present-but-empty context (`sec_protocol_metadata_create_secret_with_context` with `context_len: 0` returns nil), only the context-less call above. Measured equivalent on the one stack that can express both, and cross-checked between three independent TLS 1.3 implementations — [ADR-018](DECISIONS/ADR-018-tls-exporter-channel-binding.md) and [`test-results/phase1b-security-spike-20260827.md`](test-results/phase1b-security-spike-20260827.md).
- **No additional HKDF.** The TLS exporter *is* HKDF-Expand-Label with the label above, so it already provides domain separation. A second KDF layer would add nothing but a second place for the two implementations to disagree.
- **Byte order is big-endian**, stated because it is the single most likely source of a cross-platform mismatch.
- **Bytes 4…31 of `S` are unused** in v1. They are still exported (a fixed 32-byte length keeps the exporter call identical everywhere) and are reserved. A vector asserts that changing them does not change `sas6`.
- **Modulo bias is accepted and quantified.** `2³² = 4294·10⁶ + 967296`, so 967 296 of the million residues occur 4295 times and the rest 4294 — a relative deviation of ~2.3 × 10⁻⁴. Against a 6-digit code with a 3-attempts-per-minute limit, that is irrelevant. Rejection sampling is deliberately *not* used: it would make the function partial and much harder to pin down with golden vectors.
- **`sas6` is never logged, never transmitted, and never persisted.** There is no log path for it at all ([ARCHITECTURE §11](ARCHITECTURE.md#11-privacy-and-security-posture)). `PAIR_CONFIRM` carries a boolean, not the code.
- **Both halves of the two-human gate must come from *this* exchange's connection.** `PAIR_REQUEST` and `PAIR_RESULT` each cross-check the advertised `identity_spki_sha256` against the one the exchange was built for; `PAIR_CONFIRM` carries a bare boolean and has nothing to cross-check, so what binds it is the connection it was read from ([ADR-025 §4](DECISIONS/ADR-025-inbound-control-frame-provenance.md), [ADR-019 Amendment A1](DECISIONS/ADR-019-connected-means-authenticated.md)). Without that, a `PAIR_CONFIRM` read from a connection whose session has ended could stand in for the remote user's confirmation of a different peer's six digits — and a pin would be written for someone who was never asked.

**Contingency — resolved, 27 August 2026.** Both platforms expose a public keying-material
exporter, and the two produce byte-identical output for the same TLS 1.3 connection. Measured in
[`test-results/phase1b-security-spike-20260827.md`](test-results/phase1b-security-spike-20260827.md);
decided in [ADR-018](DECISIONS/ADR-018-tls-exporter-channel-binding.md). The design review that
[ADR-007 Amendment A1](DECISIONS/ADR-007-control-channel-over-tcp-tls.md#amendment-a1--26-august-2026--secure-transport-contingency)
would have required is **not** triggered, and no weaker substitute was needed or taken. What the
spike could not cover — Android's *device* TLS stack, as opposed to the same Conscrypt/BoringSSL
implementation running on a laptop — is closed by integration test I-02, not by this section.

#### 4.5.2 SAS golden vectors

`protocol/vectors/sas/` takes the 32-byte exporter output as hex and asserts `sas6`, so the
vectors run with no TLS handshake and no network. All secrets below are **fabricated test
values**.

| Vector | `n` (first 4 bytes, BE) | `exporter_output_hex` (32 bytes) | `sas6` |
|---|---|---|---|
| `all-zero-first-word` | 0 | `00000000f9194e73f9e9459e3450ea10a179cdf77aafa695beecd3b9344a98d1` | `000000` |
| `exactly-one-million` | 1 000 000 | `000f4240013827398306cf2abe6f7dd4c975c570b198b8be2891abe0917074df` | `000000` |
| `large-multiple-of-modulus` | 200 000 000 | `0bebc2000d679bc68326dea934ef01c33165fb98423adf7996cae630ad1356f1` | `000000` |
| `smallest-nonzero` | 1 | `000000017692c3ad3540bb803c020b3aee66cd8887123234ea0c6e7143c0add7` | `000001` |
| `two-leading-zeroes` | 42 | `0000002a5cc47001f7c1334db3c568ddbb1c8ee51812aa8e75582ca616b1ec31` | `000042` |
| `one-leading-zero` | 99 999 | `0001869ffd5f56b40a79a385708428e7b32ab996a681080a166a2206e750eb48` | `099999` |
| `first-six-digit-value` | 100 000 | `000186a03bb78535cc9555ff19fe3556aaa41c78a0a45c64d49ba2bc56450764` | `100000` |
| `maximum-value` | 999 999 | `000f423f937377f056160fc4b15e0b770c67136a5f03c15205b4d3bf918268fe` | `999999` |
| `maximum-value-wrapped` | 1 999 999 | `001e847f2c5f84023b4c3c6d6124b8441ea4dc9c7e46ef7cf6d31a9ce73ccb29` | `999999` |
| `all-ones` | 4 294 967 295 | `ffffffff32d3acdf6fdf507db2f523b9d98f97d3a998ea5107dce0dc4e24ecf1` | `967295` |

Two further vectors assert properties rather than values:

- `tail-bytes-ignored` — two exporter outputs sharing the first 4 bytes and differing in bytes 4…31 must yield the **same** `sas6`.
- `output-is-six-characters` — for every vector above, `len(sas6) == 6` and every character is `0`–`9`.

#### 4.5.3 Certificate re-issuance versus key rotation

The pin is the **SPKI hash**, not the certificate. That distinction has concrete behaviour:

| Event | SPKI | Result |
|---|---|---|
| Certificate regenerated around the **same** identity keypair (new serial, new validity window, new self-signature) | unchanged | **Still trusted.** Silent connect, no prompt, no SAS. Logged at info as a certificate re-issue with the first 6 hex of the SPKI hash. |
| Certificate re-issued and the identity keypair **changed** | different | `ERROR/pin_mismatch`. Treated as an unknown peer wearing a familiar name. No auto re-pair. |
| Certificate expired or not yet valid | any | `ERROR/certificate_invalid` — a separate code so a device clock problem is not reported as an attack. |

Recovering from a genuine key change requires the user to explicitly forget the peer and pair
again, which means a fresh SAS confirmation on both screens. There is no signed key-rotation
message in v1 and none is planned for it; §12 lists it as reserved.

Forgetting is a **local** action and puts nothing on the wire
([ADR-012 Amendment A1](DECISIONS/ADR-012-spki-peer-identity.md#amendment-a1--19-october-2026--forget-peer-is-a-user-visible-control-and-it-cannot-be-bypassed)).
A pin forgotten while a handshake is in flight is honoured: the §4.1 pin check is re-asked at the
moment the surviving connection would pass the trust gate. If only one phone forgets, the other
still passes its own pin check. The phone that forgot shows the code and never authenticates, so
both phones forget before re-pairing. Identity certificates are
issued with a 10-year validity window so that expiry never masquerades as rotation.

### 4.6 `ERROR` and `BYE`

```json
{ "code": "version_mismatch", "message": "peer requires v2", "fatal": true, "context": {} }
```

Codes: `version_mismatch`, `leader_mismatch`, `untrusted_peer`, `pin_mismatch`,
`identity_mismatch`, `certificate_invalid`, `session_already_active`, `pairing_rejected`,
`pairing_rate_limited`, `capability_missing`, `frame_too_large`, `malformed_frame`,
`session_unknown`, `stale_revision`, `manifest_sequence_error`, `manifest_incomplete`,
`manifest_digest_mismatch`, `internal`.

`pin_mismatch` means specifically: *the peer's `identity_spki_sha256` does not equal the stored
pin.* Nothing else is pinned.

`message` is for humans and **must not** contain paths, tokens or the SAS.

`BYE { reason }` is a clean teardown ⇒ `ENDING`, and suppresses the reconnect logic — a
deliberate `BYE` must not trigger an automatic reconnect attempt. Reasons: `user_ended`,
`app_backgrounded_out`, `duplicate_connection` (§4.2), `shutdown`.

**A sent `BYE` is a courtesy, never a precondition** ([ADR-012 Amendment A6](DECISIONS/ADR-012-spki-peer-identity.md),
Phase 4A N2). A peer that has stopped reading can postpone a write indefinitely, so the sender
offers its own `BYE` for at most **1 s** (`BYE_FLUSH_DEADLINE_MS` / `byeFlushDeadlineMs`) — not cut short
by the local teardown the `BYE` itself starts — and then closes the connection whether or not the frame was
taken. A reading peer can also miss it when other frames are queued ahead of it (a manifest burst over a
slow link); it then sees the close. When a trusted peer is revoked (SEC-007)
its authority ends locally **before** the `BYE` is offered; nothing the local end does waits on the
peer reading. A peer that never receives the `BYE` sees the connection close instead, and its own
link-loss handling applies; against a revoked peer that reconnect is refused at the trust gate.
No wire change: the frame, its fields and its reasons are unchanged.

**Local session termination never depends on the peer** ([ADR-031](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md),
STATUS §4 problem 158). When the local user ends a session (`BYE user_ended`/`shutdown`), the sender
first retires its own authority — synchronously, before anything can wait: the authenticated
connection's writes still waiting on the peer are abandoned, nothing new may be written as that
session, every frame read afterwards is refused as unauthenticated, transfer authorisation (bulk
tokens) stops validating, no reconnect may reactivate it, and its microphone capture is released
without waiting on any write. Only then is the `BYE` offered, under the same 1 s bound, in parallel with
the local teardown. Consequently the voice plane's own `VOICE_STATE { state: "closed" }` is **not** sent
when a session ends this way — the `BYE` carries the ending, and §7.8's `BYE` row tears down the
peer's voice. Ending a session is not revoking a peer: the trusted-peer record is untouched. No wire
change.

---

## 5. Playback commands

Any peer may *issue*; the **leader** assigns order. A follower sends its intent to the leader;
the leader stamps `command_seq` and `effective_at_session_us`, then broadcasts to both. Both
apply on receipt. Determinism is structural: there is one serialisation point.

Common fields on every playback command payload:

| Field | Meaning |
|---|---|
| `command_seq` | uint64, leader-assigned, strictly increasing **from 1**. **The ordering authority.** `0` is reserved — see the intent convention below |
| `effective_at_session_us` | session-clock instant at which the command takes audible effect |
| `issued_by` | `peer_id` of the user who pressed the button (for UI attribution). Never an ordering or authorisation input |
| `queue_revision` | queue version this command assumes; stale ⇒ reject and resync |

**The follower→leader intent, and why it needs no message type**
([ADR-024 §3](DECISIONS/ADR-024-synchronized-playback-integration.md)). A follower sends the **same
message type** with `command_seq: 0` and `effective_at_session_us: 0`. Zero is not an ordering value:
`command_seq` starts at 1, so it is unambiguously "unassigned". The leader validates the intent,
assigns the next `command_seq` and a fresh `effective_at_session_us`, and broadcasts. It ignores the
intent's `effective_at_session_us` outright — a follower has no authority to choose when something
becomes audible.

That makes the role rule checkable rather than assumed:

| arriving at | `command_seq == 0` | `command_seq >= 1` |
|---|---|---|
| the **leader** | an intent — validate, stamp, broadcast | **role violation**, dropped and counted |
| a **follower** | **role violation**, dropped and counted | authoritative — order and apply |

A follower cannot fabricate an authoritative `command_seq`, because the leader refuses to accept one
at all. `protocol/vectors/ordering/` pins the whole table.

Every `uint64` field in this section — `command_seq`, `queue_revision`, `effective_at_session_us`,
`at_session_us` — is bounded at `MAX_WIRE_INT` (2^53 − 1). Above that a JSON number does not survive
a `Double`-backed decoder intact, and two peers would silently disagree about an ordering value
([ADR-024 §9](DECISIONS/ADR-024-synchronized-playback-integration.md)). `position_ms` is bounded at
86 400 000 (24 h) and `playback_rate` at `[0.5, 2.0]`.

```json
// PLAY
{ "command_seq": 87, "effective_at_session_us": 90210500000,
  "track_hash": "sha256:1f3a…", "position_ms": 0,
  "queue_item_id": "01J9…", "queue_revision": 12, "issued_by": "b7c1…" }

// PAUSE                                          // SEEK
{ "command_seq": 88, "position_ms": 45120,        { "command_seq": 90, "target_position_ms": 61000,
  "effective_at_session_us": 90260000000,           "effective_at_session_us": 90512000000,
  "queue_revision": 12, "issued_by": "a3f1…" }      "queue_revision": 12, "issued_by": "a3f1…" }

// NEXT / PREVIOUS                                // RESUME
{ "command_seq": 91,                             { "command_seq": 89, "position_ms": 45120,
  "effective_at_session_us": 90600000000,          "effective_at_session_us": 90300000000,
  "queue_revision": 12, "issued_by": "b7c1…" }     "queue_revision": 12, "issued_by": "a3f1…" }
```

`RESUME` takes `PAUSE`'s shape (ADR-024 §4): resuming from an explicit position is what lets both
phones restart from the same instant rather than from whatever each had drifted to while paused.

Rules:

1. `command_seq` ≤ last applied ⇒ **drop**. Late duplicates cannot rewind playback.
2. `effective_at_session_us` already passed ⇒ apply immediately and record the lateness in `METRICS`. Never skip the command; never schedule into the past.
3. `queue_revision` older than local ⇒ reply `ERROR/stale_revision`; the issuer refreshes via `STATE_REQUEST`. This is what stops two people pressing *next* from double-skipping.
4. `PLAY` for a `track_hash` not locally present ⇒ do **not** start. Enter `TRANSFER_PENDING`, request transfer (§8.2), and let the leader reschedule. A remote-only track cannot begin synchronised playback (REQUIREMENTS §9.4). **One press of Play is one request**, retained across that wait and issued as a *new* authoritative command with a *fresh* `effective_at_session_us` once the content is verified on both phones — never by asking the user to press again ([ADR-024 Amendment A1](DECISIONS/ADR-024-synchronized-playback-integration.md)). The same applies to a Play whose `queue_item_id` is not yet in the authoritative queue: it waits for the revision it needs rather than being stamped against one the leader has already moved past.
5. Scheduling lead: `LEAD = max(120 ms, 4 × rtt_p95)`.
6. **A frame accepted from the transport may not be lost after it** ([ADR-024 Amendment A1](DECISIONS/ADR-024-synchronized-playback-integration.md)). The handoff between the control read loop and the Phase 5 consumer is bounded and **lossless**: within the bound, arrival order is preserved exactly; when it is full, only a frame whose newest instance subsumes its older ones (`POSITION_REPORT`, `PLAYBACK_STATE`, `QUEUE_SNAPSHOT`) may supersede its own older sibling. Anything else is **refused explicitly and counted**, never evicted. A refusal on a follower halts the application of incremental commands — without spending their `command_seq` — until authoritative full state arrives (`PLAYBACK_STATE`, `QUEUE_SNAPSHOT`) or the session ends. On the leader it does not halt: the only incremental frames a leader accepts are intents, which it stamps rather than applies, so it re-broadcasts authoritative state and continues. Local playback is unaffected throughout (ADR-004).
7. **An accepted command is not an applied command.** A receiver tracks the highest `command_seq` it has accepted *separately* from the highest it has applied. A command accepted while the session clock is not trustworthy (§2's unconfirmed step) is **held in authoritative order** and applied when the estimator recovers; its sequence number is not spent by the acceptance, so a leader's replay of it is not mistaken for a duplicate of work that never happened. Nothing is ever scheduled against an untrusted clock, and offset 0 is never substituted for one ([ADR-024 Amendment A1](DECISIONS/ADR-024-synchronized-playback-integration.md)).
8. **Nothing may overtake held authoritative work** ([ADR-024 Amendment A2](DECISIONS/ADR-024-synchronized-playback-integration.md)). Once rule 7 holds a command, every later authoritative frame whose semantics could change that command's meaning — a `QUEUE_SNAPSHOT` (§9), a `PLAYBACK_STATE` — is held **behind it, in arrival order**, and the whole stream replays in that order when the clock recovers. Without this, a `NEXT` authored against `queue_revision` *n* executes against *n+1* and the two phones select different tracks, with rule 1 and rule 3 both satisfied. `POSITION_REPORT` is deliberately **never** held: it produces one diagnostics figure and can change no command's meaning. Rule 3's revision check is evaluated against the state the command will actually be applied to — immediately when nothing is held, at replay time when something is — and a mismatch at replay time takes rule 6's halt-and-reconcile posture, because in a stream the leader actually produced it cannot occur.
9. **An issuer may not act on authority it did not deliver** ([ADR-024 Amendment A2](DECISIONS/ADR-024-synchronized-playback-integration.md)). A leader commits a `command_seq`, a `queue_revision` or a local audible effect only once the frame carrying it has been **accepted by the authenticated transport** — being queued for sending is not delivery, and a write that failed is not a send. Every outbound frame is bound to the authentication generation that authorised it (§4.2/ADR-023 §3) and is refused rather than written under any other. When an authoritative frame cannot be delivered, the issuer **stops being authoritative for that authentication generation**: no further command, no further queue mutation, no further `PLAYBACK_STATE`, and the condition is surfaced. Local playback is unaffected (ADR-004, FR-025) and recovery is a new session — there is no message that tells a peer about a command it never received, and a peer that never received one does not know to request state.

`POSITION_REPORT` (every 5 s, both directions) drives drift detection. Its `position_ms` is a live
read of the player at the instant `at_session_us` names. On a follower, the leader's report is the
drift reference the ladder corrects against ([ADR-004 Amendment A1](DECISIONS/ADR-004-local-synchronized-playback.md#amendment-a1--22-october-2026--correct-the-inter-phone-error-not-a-lag-both-phones-share)).
It is still never a command:

```json
{ "track_hash": "sha256:1f3a…", "position_ms": 45120,
  "at_session_us": 90260000000, "playing": true, "playback_rate": 1.0 }
```

`PLAYBACK_STATE` is the full authoritative snapshot the leader emits on reconnect and reconciliation
— the reconciliation anchor, not an incremental update. A leader no longer emits one after a drift
correction, because since [ADR-004 Amendment A1](DECISIONS/ADR-004-local-synchronized-playback.md#amendment-a1--22-october-2026--correct-the-inter-phone-error-not-a-lag-both-phones-share)
a leader never corrects (ADR-024 Amendment A16). The shape is unchanged. Its shape is §10's
`STATE_SNAPSHOT.playback` plus the two ordering values an anchor needs (ADR-024 §4):

```json
{ "command_seq": 94, "queue_revision": 13,
  "track_hash": "sha256:1f3a…", "queue_item_id": "01J9…",
  "position_ms": 128400, "playing": true, "at_session_us": 90990000000 }
```

`track_hash` and `queue_item_id` are **nullable** — "nothing is loaded" is a representable
authoritative state. A follower adopts the `command_seq` so ordering continues from the authoritative
value, and re-anchors its timeline when the snapshot describes the track it is already playing; it
deliberately starts nothing, because a change of track is a `PLAY`.

**The one exception, and the only place a receiver acts on this frame as more than an anchor**
([ADR-024 Amendment A1](DECISIONS/ADR-024-synchronized-playback-integration.md)): **while a receiver
is desynchronised, a `PLAYBACK_STATE` restores playback** — it loads and schedules the track it names
at the position and instant it carries. A receiver becomes desynchronised only by an explicit,
counted refusal in its own bounded post-transport handoff (see rule 6 below); it then applies no
incremental command at all, so "re-anchor only" would leave it coherent about *ordering* and wrong
about *what is playing*, which is not reconciliation. **No field changed for this**: the snapshot
already carries every value needed, and the instant it names is in the past, so rule 2's "apply
immediately and record the lateness" is what happens — an expired deadline is never reused as though
it were still ahead.

**Binding a `POSITION_REPORT` to a playback epoch.** `track_hash` alone is not enough — the same
track can legitimately be played again — so a receiver additionally requires
`at_session_us >= ` the current timeline's anchor. A report for the right track stamped before this
epoch began is from the previous play of it and is dropped. No generation field is needed on the wire
for this ([ADR-024 §11](DECISIONS/ADR-024-synchronized-playback-integration.md)).

---

## 6. Clock synchronisation

```json
// PING                                  // PONG
{ "t1_mono_us": 88123456789 }            { "t1_mono_us": 88123456789,
                                           "t2_mono_us": 41200000123,
                                           "t3_mono_us": 41200000456 }
```

Estimator, outlier rejection and the EWMA are specified in
[ARCHITECTURE §7.1](ARCHITECTURE.md#71-offset-estimation). The wire contract is only: **echo
`t1` unchanged, and report receive and send instants separately.** Collapsing `t2`/`t3` into one
timestamp would fold the responder's processing delay into the offset estimate — which is
precisely the error the four-timestamp form exists to cancel.

**A `PONG` is evidence only of the `PING` it answers** ([ADR-031 §3](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md),
STATUS §4 problem 158). The receiver of a `PONG` refreshes §1's keepalive liveness, feeds its RTT window
and completes a waiting clock sample **only** when the echoed `t1_mono_us` matches a `PING` it sent **on
this connection** within the last **6 s**, and it consumes the match: an unsolicited, duplicate,
replayed, stale or other-connection `PONG` proves nothing and is dropped (and counted). The 6 s is held
whether or not the sender's own wait for that answer (2 s keepalive, 3 s clock burst) has already timed
out, so a slow-but-live link still proves itself. A sender never puts the same `t1` on two `PING`s in
flight. Nothing on the wire changes — this is why §6 has always required `t1` to be echoed unchanged —
and the rule is pinned on both platforms by `protocol/vectors/keepalive/`.

`METRICS` (every 10 s, diagnostics only — FR-023):

```json
{ "rtt_ms": 8.4, "rtt_p95_ms": 19.1, "jitter_ms": 2.1, "packet_loss_pct": 0.0,
  "clock_offset_us": -46912337666, "clock_offset_stddev_us": 1400,
  "music_drift_ms": 12, "reconnect_count": 1, "voice_state": "active" }
```

---

## 7. Voice negotiation (Phase 2)

The control plane is the **only** signalling channel for WebRTC. It carries SDP, ICE and the
voice-session state, and nothing else audio-related; media flows over DTLS-SRTP directly between
the phones ([ADR-003](DECISIONS/ADR-003-webrtc-voice-transport.md),
[ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md)). There is no second signalling socket.

```
offerer (= internal leader)                                    answerer (= follower)
        │                                                             │
        │  ── VOICE_STATE  { voice_session_id, state: negotiating } ──►│   (either side may ask)
        │◄─ VOICE_STATE  { voice_session_id, state: negotiating } ─────│
        │                                                             │
        │  ── VOICE_OFFER  { voice_session_id, sdp } ─────────────────►│
        │◄─ VOICE_ANSWER { voice_session_id, sdp } ────────────────────│
        │                                                             │
        │◄─ VOICE_ICE    { voice_session_id, candidate, … } ──────────►│  (both, trickled)
        │◄─ VOICE_STATE  { voice_session_id, state, mic_muted, mode } ►│  (both, on change)
```

### 7.1 The authentication gate is not optional

`VOICE_OFFER`, `VOICE_ANSWER`, `VOICE_ICE` and `VOICE_STATE` are **absent** from §4.1's
pre-authentication frame list, and that is the whole of their access control. A connection that
has completed TLS but has not passed the RideLink trust gate
([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md)) drops every one of them exactly as
it drops an unknown type (§2 rule 2). There is no other path to the voice subsystem: the
microphone is never opened, no `RTCPeerConnection` is constructed, and no SDP is parsed, on behalf
of a peer that has not been authenticated.

Consequently the only legal order is:

```
mDNS discovery -> TLS 1.3 -> SPKI pin match or SAS confirmation -> trust written
              -> session CONNECTED -> VOICE_* accepted -> DTLS-SRTP -> voice active
```

mDNS identity is **never** voice authorisation. The authenticated control session is the only
authority, and it is the same authority for both peers.

### 7.2 `voice_session_id` — the generation guard

Every `VOICE_*` payload carries `voice_session_id`: **32 lowercase hex characters** (16 CSPRNG
bytes), generated by the **offerer** when it begins a negotiation and echoed verbatim by the
answerer in every frame of that negotiation.

A receiver **drops** any `VOICE_*` frame whose `voice_session_id` is not the one it currently
holds. That single rule is what makes the following impossible rather than merely unlikely:

- a late `VOICE_ICE` from a voice session that has already been torn down reaching the next one;
- a duplicate `VOICE_OFFER` (a retransmit, or a second control connection that briefly existed) starting a second, parallel negotiation;
- a `VOICE_ANSWER` for the previous generation being applied to the current offer.

It is regenerated for every negotiation, including the rebuild after a control reconnect. It is
**not** derived from `session_id`, `peer_id` or the identity key — it identifies a *negotiation*,
not a peer, and like `conn_tiebreak` it is ephemeral and never persisted.

### 7.3 Who offers — deterministic, and not the TCP initiator

> **The internal leader (the lexicographically smaller `peer_id`,
> [ADR-010](DECISIONS/ADR-010-internal-leader-election.md)) is always the WebRTC offerer.**

- Both peers compute it independently from `leader_peer_id`, which `HELLO_ACK` already carries and both sides already agree on (§4.1). No negotiation round, no timer, no new field.
- It is **not** derived from which side dialled the TCP connection or which connection survived §4.2. `conn_tiebreak` and `peer_id` are uncorrelated by construction ([ADR-015 Amendment A2](DECISIONS/ADR-015-duplicate-connection-resolution.md#amendment-a2--26-august-2026--correction-connection-ownership-does-not-determine-leadership)), so an implementation that inferred the offerer from the initiator would work by coincidence and fail on a ride.
- The leader is still never shown in the UI and still not selectable. Both users have a full "Start Voice" control.

**Glare — both users press Start Voice at once.** There is no collision to resolve, because only
one side may ever offer:

| Local role | Local "Start Voice" does |
|---|---|
| offerer (leader) | generates `voice_session_id`, opens local audio, creates the offer, sends `VOICE_OFFER` |
| answerer (follower) | sends `VOICE_STATE { state: "negotiating" }` — an *intent*, exactly as ADR-010 has a follower send intent to the leader — and waits for `VOICE_OFFER` |

The offerer receiving `VOICE_STATE { state: "negotiating" }` while its own voice status is `idle`
starts the negotiation as if its own user had pressed the button. Receiving it while already
negotiating, connecting or active is **idempotent** — it changes nothing. So two simultaneous
presses produce exactly one `voice_session_id`, one offer and one answer.

An answerer that receives `VOICE_OFFER` **while it is itself the offerer** — or an offerer that
receives `VOICE_ANSWER` while it is the answerer — has met a peer that disagrees about
leadership. That is `ERROR { code: "leader_mismatch" }`, the same code §4.1 already defines for a
disagreement about `leader_peer_id`, and the frame is dropped.

### 7.4 Message schemas

Every payload below is additive-compatible per §2 rule 1: unknown fields are ignored. Every
field listed is **required** unless marked optional; a missing field, a wrong JSON type, or a
value outside its bound makes the frame **malformed**, and a malformed `VOICE_*` frame is
**dropped without ending the control connection** — the framing was intact, only this message's
shape was wrong, exactly as for a malformed `PING` (§6). An attacker-supplied SDP string must not
be able to end a ride's control plane, and must not be able to make the reader allocate.

#### `VOICE_OFFER` — offerer → answerer

```json
{ "voice_session_id": "5e2a9c40b7f13d86e0a4c95b28f7d613",
  "sdp": "v=0\r\no=- 4611731400430051336 2 IN IP4 127.0.0.1\r\n…" }
```

| Field | Type | Bound | Notes |
|---|---|---|---|
| `voice_session_id` | string | exactly 32 chars, `[0-9a-f]` only | §7.2. Uppercase hex is **rejected**, not normalised — one canonical form, as for `identity_spki_sha256` |
| `sdp` | string | 1 … `MAX_VOICE_SDP_BYTES` UTF-8 bytes | The complete session description. Never logged (§7.7) |

Sender rules: only the offerer sends it; exactly once per `voice_session_id`.
Receiver rules: accepted only by the answerer, only while its voice status is `idle` or
`negotiating`. A second `VOICE_OFFER` with the **same** `voice_session_id` is a retransmit and is
ignored. One with a **different** `voice_session_id` while a negotiation is live is dropped
(§7.2) — renegotiation in V1 means a fresh negotiation after teardown, not an in-place
re-offer.

#### `VOICE_ANSWER` — answerer → offerer

```json
{ "voice_session_id": "5e2a9c40b7f13d86e0a4c95b28f7d613", "sdp": "v=0\r\n…" }
```

Same two fields, same bounds. Sender rules: only the answerer, only after it has applied the
offer, exactly once per `voice_session_id`. Receiver rules: accepted only by the offerer, only
while its status is `negotiating` and only for the current `voice_session_id`; a duplicate is
ignored.

#### `VOICE_ICE` — both directions, trickled

```json
{ "voice_session_id": "5e2a9c40b7f13d86e0a4c95b28f7d613",
  "candidate": "candidate:842163049 1 udp 1677729535 192.0.2.11 51234 typ host generation 0",
  "sdp_mid": "0",
  "sdp_mline_index": 0 }
```

| Field | Type | Bound |
|---|---|---|
| `voice_session_id` | string | as above |
| `candidate` | string | 1 … `MAX_VOICE_CANDIDATE_BYTES` UTF-8 bytes |
| `sdp_mid` | string, **nullable** | 0 … `MAX_VOICE_SDP_MID_BYTES` bytes when present. `null` is legal — WebRTC permits a candidate identified by index alone |
| `sdp_mline_index` | int | 0 … `MAX_VOICE_MLINE_INDEX` |

Receiver rules — trickle ICE means order is not guaranteed:

- A candidate arriving **before** the remote description has been applied is **queued**, not dropped, up to `MAX_QUEUED_VOICE_CANDIDATES`. Beyond that the **oldest** queued candidate is discarded to make room, and the drop is counted in the voice diagnostics. An unbounded queue is a memory amplifier a peer controls; silently truncating without counting would hide a real fault.
- A candidate arriving **after** the remote description has been applied is applied immediately.
- A candidate for a `voice_session_id` that is not current is dropped (§7.2). In particular a candidate arriving after teardown cannot resurrect anything, because teardown clears the id.
- A candidate the media stack itself rejects is logged by **type** and counted; it never fails the negotiation and never ends the control connection.

#### `VOICE_STATE` — both directions, on change

```json
{ "voice_session_id": "5e2a9c40b7f13d86e0a4c95b28f7d613",
  "state": "active", "mic_muted": false, "mode": "continuous" }
```

| Field | Type | Values |
|---|---|---|
| `voice_session_id` | string, **nullable** | as above. `null` exactly when the sender does not hold one: `idle`, `closed`, and the answerer's `negotiating` **intent** (§7.3), where the offerer has not created a generation yet. Whether a null id is *meaningful* for a given `state` is the negotiation table's decision, not the parser's — one rule, one place |
| `state` | string | `idle` · `negotiating` · `connecting` · `active` · `failed` · `closed` |
| `mic_muted` | bool | whether **this** peer is transmitting silence. Distinct from `AUDIO_STATE.microphone_open`, which is about the capture *device* (§4.4). Under a gated policy it is `true` whenever the gate is shut — so a PTT peer reports `mic_muted: true` between presses with its microphone wide open, which is the honest reading of both fields (ADR-021 §4) |
| `mode` | string | `continuous` · `vox` · `ptt` — REQUIREMENTS §8. Reports **this** peer's own intercom gate, not a negotiated value: each user chooses their own and each tells the other, so a silent peer is not ambiguous. Nothing about the media plane depends on the peer's mode. Phase 2a always sent `continuous`; from Phase 2b it is the selected policy's gate ([ADR-021 §3](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md)), and `disabled` is deliberately **not** a value here — see §4.4's `intercom_mode` |

An **unrecognised** `state` or `mode` value is treated as `unknown` and the frame is otherwise
processed, matching §4.3.1's forward-compatibility rule for audio vocabulary. It is not a
malformed frame.

`state: "closed"` is the teardown signal, and there is deliberately **no** `VOICE_END` message: a
separate message would be a second way to say the same thing, and the two could disagree.
Receiving `closed` for the current `voice_session_id` tears the local voice session down.

`VOICE_STATE` failing must not disturb music (FR-025) — the two planes are independent by
construction. Note the division of labour with §4.4: `VOICE_STATE` reports the **WebRTC session**;
`AUDIO_STATE` reports the **local audio route**. They fail independently and a diagnosis usually
needs both.

### 7.5 Bounds

Defensive limits, in the same spirit as `MAX_CONTROL_FRAME_BYTES` (§1) and enforced **before** any
SDP or candidate string is handed to the media stack.

| Constant | Value | Why this number |
|---|---|---|
| `MAX_VOICE_SDP_BYTES` | **16 384** (16 KiB) | A measured RideLink offer — one audio m-line, host candidates, Opus — is ~1.5–3 KiB. 16 KiB is generous headroom for a future codec list and still 16× under the control-frame cap |
| `MAX_VOICE_CANDIDATE_BYTES` | **512** | A host candidate line is ~80–160 bytes. 512 covers IPv6 with extended attributes |
| `MAX_VOICE_SDP_MID_BYTES` | **64** | A mid is a short token (`"0"`, `"audio"`) |
| `MAX_VOICE_MLINE_INDEX` | **31** | RideLink negotiates exactly one m-line. 31 tolerates a future peer without admitting an arbitrary integer |
| `MAX_QUEUED_VOICE_CANDIDATES` | **64** | Host-only ICE on two interfaces produces a handful. 64 absorbs a burst; beyond it the oldest is dropped and counted |

`MAX_CONTROL_FRAME_BYTES` remains authoritative and unchanged: these limits are all far below it,
so a `VOICE_*` frame is rejected by its own bound long before the frame cap is reached.

**The input mailbox is bounded one layer earlier than any of the above.** Every `VOICE_*` frame
that reaches `VoiceController` (both platforms) still passes through a classified mailbox before
the reducer ever sees it (`com.ridelink.core.voice.VoiceInputMailbox` /
`RideLinkCore.VoiceInputMailbox`), so that an authenticated peer cannot grow this controller's
memory just by sending frames faster than they are consumed:

| Lane | Holds | Policy |
|---|---|---|
| teardown | a deliberate stop, or a control-link loss | one slot, always accepted, drained with top priority. Latest wins with **one exception**: a pending stop is never displaced by a control-link loss (the loss's ownership of queued peer signals still takes effect; only its slot is yielded), because a stop is a strict superset — it also releases the capture device — and it is the only input a caller awaiting release can complete on. A stop offered over a pending link loss still replaces it. **A control-link loss names the control authentication generation that ended** and owns only *that* generation's queued peer signals — see the note below |
| send_failure | an outbound `VOICE_OFFER`/`VOICE_ANSWER`, or an answerer's intent-to-talk `VOICE_STATE`, that could not be put on the wire | one slot, always accepted. Ranked **below teardown and above critical**: the table must be back at `idle` before a queued `VOICE_OFFER` is reduced against a negotiation that is already dead, and it must not be able to displace a teardown. It is deliberately **not** a control-link loss — see the note below the priority sentence |
| terminal_peer_state | a peer's own `VOICE_STATE { state: closed \| failed }` | bounded FIFO, capacity **8** (`VoiceInputMailbox.TERMINAL_PEER_STATE_CAPACITY`/`terminalPeerStateCapacity`). A single negotiation produces at most one of these naturally — `closed` xor `failed`, once — so 8 absorbs several rapid teardown/rebuild cycles within one control session while staying far below anything an ordinary ride would approach. **Never coalesced**: the reducer gives `closed`/`failed` teardown semantics (`teardownFromPeer`), so a later ordinary `VOICE_STATE` must never be allowed to replace one still queued here. A new terminal signal arriving at capacity is refused outright — rather than evicting the oldest, which risks discarding the one signal this lane exists to protect — and forces the same link-loss-style degrade a critical-lane refusal does |
| critical | local start, engine offer/answer/connectivity callbacks, a peer's `VOICE_OFFER`/`VOICE_ANSWER` | bounded FIFO, capacity **32** (`VoiceInputMailbox.CRITICAL_CAPACITY`/`criticalCapacity`); a new input arriving at capacity is refused and forces a link-loss-style degrade (media stops; local capture and the TLS control session both survive) |
| ice | `VOICE_ICE`, and a locally gathered candidate | bounded ring, capacity `MAX_QUEUED_VOICE_CANDIDATES` (the same constant `PendingCandidates` enforces one layer later); at capacity the oldest is evicted and counted, exactly as `PendingCandidates` already does |
| coalesced | `VOICE_STATE { state: negotiating \| connecting \| active \| idle \| unknown }`, mute, remote-track-present | one slot per kind; a newer update replaces an undelivered older one rather than queuing behind it |

Draining priority is teardown > send_failure > terminal_peer_state > critical > ice > coalesced: a
peer's own teardown signal is never delayed behind a flood of offers/answers or trickle ICE, and it is
classified in a lane strictly above `coalesced` so it can never be silently overwritten by an
ordinary peer-state update that arrives after it but before it is drained.

**A failed send and a control-link loss are different events, and `send_failure` exists because they
were briefly conflated** (ADR-020 Amendment A6). They ask the negotiation table for the same thing —
drop the media transport, keep this user's capture device, retry nothing — but `teardown`'s
control-link loss additionally *owns* every queued peer signal below it (it is the lifetime that
admitted them) and occupies the single teardown slot. An outbound send **suspends**, so its result can
arrive after the control lifetime that authorised it has been replaced by a reconnect; a send failure
allowed to speak as a link loss therefore discarded a **successor** lifetime's freshly admitted
`VOICE_OFFER`, and could erase a pending stop. A `send_failure` input carries the `voice_session_id`
the lost frame named and is inert against any other, so it can only ever retire the negotiation that
actually authorised it; it discards nothing and displaces nothing. A refusal at the
critical or terminal_peer_state lane is counted as `INPUT_MAILBOX_OVERFLOW` in the FR-023
diagnostics — a distinct reason from every other entry in the drop-reason vocabulary, because the
reducer never even saw the input in this case.

**A control-link loss owns queued peer signals by *lifetime identity*, not by arrival order**
(ADR-020 Amendment A7). Every queued peer signal carries the **control authentication generation that
admitted it** — the generation `ReadFrameBinding` captured when the frame was read, passed unchanged
through `VoiceSignalRelay.deliver` and `VoiceSignalSink.submit` — and a `teardown` names the
generation that ended. The mailbox then **discards** the retired generation's queued signals and
**refuses** any that arrive afterwards, so neither the order in which they turned up nor when the
boundary is delivered changes the answer. This is receiver-local metadata: **it is not on the wire**,
it is not negotiated, and no peer can influence it. `VoiceNegotiation` never reads it — a control
generation owns an authenticated control lifetime, while `voice_session_id` owns one WebRTC
negotiation, and the two are deliberately different identities. Two consequences worth stating:
a *mailbox-overflow* degrade names **no** generation, so it stops the media transport and discards
nothing; and a signal from a generation strictly older than one the mailbox has already admitted is
refused even with no boundary delivered at all, because `ControlSessionManager` holds one
authenticated connection at a time and allocates a strictly greater generation for each — so a newer
generation's frame is itself proof the older one ended.

**The wake-up between the mailbox and its single consumer is itself conflated on both platforms.**
`VoiceController` rings a doorbell on every `offer` rather than passing the input across the
thread/isolation boundary directly; that doorbell carries no payload, only "there is work
available," so at most one pending wake-up is ever buffered between drains regardless of how many
times it is rung — `kotlinx.coroutines.channels.Channel(Channel.CONFLATED)` on Android,
`RideLinkPlatform.ConflatedSignal` (an `AsyncStream` with `.bufferingNewest(1)`) on iOS. Before the
iOS side had this dedicated type, its doorbell was an `OrderedEventChannel<Void>` — the same FIFO
primitive `SessionCoordinator` uses where relative event *order* is itself security-sensitive
(§4.6) — whose unbounded default buffering let a flood of authenticated `VOICE_*` traffic grow an
unbounded backlog of wake-ups sitting behind the already-bounded mailbox above. A doorbell has no
ordering requirement of its own, so this is a distinct primitive from `OrderedEventChannel`, not a
looser use of it.

### 7.6 ICE — host candidates only, and no internet

ICE is configured with an **empty server list**: no STUN, no TURN, no ICE server of any kind
(ADR-003, ADR-020). Both peers are on the same Wi-Fi LAN or one phone's hotspot, so host
candidates suffice, and an empty list removes an accidental-egress path rather than trusting a
policy note.

Enforcement is not merely configuration. Each peer inspects the `typ` of every candidate it
gathers and every candidate it receives:

| Candidate type | Meaning | Behaviour |
|---|---|---|
| `host` | a local interface address | normal |
| `srflx`, `prflx` | discovered via a reflexive server | **reported** in the voice diagnostics as an unexpected candidate type and counted. It cannot legitimately occur with an empty server list |
| `relay` | via TURN | as above, and never expected |

The diagnostics surface the **type** only. A candidate's address is not a diagnostic value the
ordinary log needs (§7.7).

### 7.7 Logging and privacy

`VOICE_*` traffic exists only inside the authenticated TLS control connection, so none of it is
visible on the network. What matters here is what the *app* records about it.

**No log path at all** — not a redacted one — for: complete or partial SDP, ICE candidate
strings, local or peer IP addresses and ports, DTLS or SRTP keying material, and microphone audio
in any form. `MAX_VOICE_SDP_BYTES` bounds what is parsed, not what is printed; nothing prints it.

**Safe to log and to show on the diagnostics screen:** signalling state, ICE gathering state, ICE
connection state, peer-connection state, DTLS state, the *selected candidate type* (`host`), the
negotiated codec (`opus/48000/1`), packets sent and received, packet loss, jitter, RTT, the audio
route vocabulary of §4.3.1, mic-muted, and the voice rebuild count. `voice_session_id` follows the
existing rule for ephemeral hex identifiers and is redacted to its first 6 characters.

mDNS TXT records are **unchanged and remain exactly `{v, dh, plat}`** (§4.1). Nothing about voice
— not capability, not microphone state, not headset model, not activity — is advertised.

### 7.8 Lifecycle, reconnect and teardown

The control connection is primary and the voice session is subordinate to it. There is exactly
one voice session per control session, and exactly one owner of it.

| Control-plane event | Voice-plane consequence |
|---|---|
| trust gate passes (`CONNECTED`) | voice becomes *permitted*. Nothing is opened; the microphone is opened only by an explicit user action (ARCHITECTURE §6.4) |
| `LinkLost` (network) | the **media transport** is torn down — peer connection, both tracks, ICE state — and `voice_session_id` is cleared, **provided the lost link is the one that owns the negotiation** (see below). The **capture device and audio session stay open**: ARCHITECTURE §6.3/§6.4 opens them once while the app is foreground-visible and keeps them for the whole ride segment, because on Android there is no second legal opportunity to open the microphone once the screen is locked, so a link blip must not close it. Nothing is retried by the voice layer — §10's control ladder is the only reconnect loop in the app |
| control reconnect succeeds, returning to `RIDE_ACTIVE` | voice is rebuilt as a **fresh negotiation** with a new `voice_session_id`. A stale ICE candidate or answer from before the loss cannot apply (§7.2) |
| `BYE` | media torn down as above, and not rebuilt. `BYE` leads to `ENDING`, which is the state that releases the audio session (ARCHITECTURE §3 rule 3) |
| pairing or security failure | voice can never have been alive: the trust gate never opened, so no `VOICE_*` frame was ever accepted (§7.1) |
| `ENDING` | ARCHITECTURE §3 rule 3 — this is the only state that releases the audio session. When this side's user ends the session, its control authority is retired **first** (§4.6, ADR-031), so the stop's own `VOICE_STATE { closed }` is refused locally rather than written, and capture release never waits on the peer reading |

A **deliberate** teardown — End Voice, or `ENDING` — releases the local audio track, the remote
track, the peer connection, the ICE state, the capture device and the audio-session configuration,
and clears `voice_session_id`. A user is present for both, so a later restart can legally reopen
capture. An **involuntary** one — link loss, or the peer reporting `closed`/`failed` — releases
everything except capture and the audio session, for the reason in the table above. A callback
still in flight from a torn-down peer connection carries the old `voice_session_id` and is
therefore inert against the next one — the same generation guard, applied to the media stack's own
callbacks rather than to the wire. The guard is strict: once a generation is torn down (no
generation active) **every** callback is inert, not only the ones naming a generation the engine
happens to still remember (ADR-020 Amendment A2) — the extracted, independently unit-tested rule is
`com.ridelink.core.voice.VoiceEngineGeneration` / `RideLinkCore.VoiceEngineGeneration`. A media
engine reporting that `start()` itself failed is not a callback in this sense and is reported
unconditionally, since the generation it would have named was never installed.

**Which link loss.** A live negotiation belongs to the authenticated **control lifetime** that
established it, and a `LinkLost` retires it only when the lifetime that ended is not older than that
owner (ADR-020 Amendment A8, STATUS §4 problem 61). This is **receiver-local and not on the wire**:
nothing here is negotiated, nothing is sent, and no peer can influence it — a control authentication
generation is a number one device allocates for its own connections, and it is a third identity that
must never be conflated with `voice_session_id` (which owns one WebRTC negotiation) or with
`AUDIO_STATE.revision_epoch` (§4.4, which owns one sender lifetime). The rule exists because a
`LinkLost` is delivered asynchronously while an inbound promotion can authenticate a successor and
admit its frames without passing through that delivery at all, so a predecessor's boundary can arrive
after the successor's `VOICE_OFFER` has already been applied. Note the direction: a boundary naming a
**newer** lifetime than the owner still retires it, because one authenticated connection exists at a
time and generations strictly increase, so a newer lifetime having existed proves the owner's has
ended. A negotiation that no boundary could retire would be a worse failure than the one this fixes.

**Which lifetime may answer a held offer.** §7.3's held `VOICE_OFFER` — the one an answerer keeps
because its user has not consented yet — is negotiation state too, and it belongs to the control
lifetime that **delivered** it. Local consent arriving under a *different* lifetime does not transfer
it (ADR-020 Amendment A9, STATUS §4 problem 63). If the consenting lifetime is **newer**, the held
offer is discarded and the answerer states §7.3's intent-to-talk afresh instead: the offerer's own
link died with the lifetime that carried the offer, so it has already torn its side down and no longer
holds that `voice_session_id`, and answering it would name a generation the peer would refuse while
moving the negotiation's owner to a lifetime whose boundary is not the one that should retire it. This
is the same "rebuild as a fresh negotiation" the reconnect row above requires, reached through the
mechanism that already exists rather than a second one.

If the consenting lifetime is **older**, the *press* is the stale thing — but only half of it is
(ADR-020 Amendment A10, STATUS §4 problem 66). A press carries two separable things: its **control
authority**, which expires with its link and contributes nothing, and its **user consent**, which is
ride-segment state and outlives a control reconnect by design — that is why the capture device stays
open across a link loss at all, and why the reconnect row above rebuilds voice without asking again.
So the held offer is **answered**, and the negotiation it establishes belongs to the **held offer's**
lifetime throughout: that offer's `voice_session_id`, that lifetime's generation on every outbound
frame, that lifetime's boundary as the one that retires it. The stale press authorises no write; the
offer the live lifetime delivered does. Refusing instead was safe and **not live**: the offerer sends
one `VOICE_OFFER` per `voice_session_id`, the reconnect rebuild has already run and found no consent
recorded, and the user has already consented — so nothing would ever have answered it.

The two orderings look symmetric and are not. A held offer **older** than the press has a stale remote
SDP, which nothing local can repair. A held offer **newer** than the press has a live peer still
holding that `voice_session_id` and waiting; only local consent was missing, and that is exactly what
the press still legitimately carries. All of this is receiver-local — no new field, nothing on the
wire — and the peer's view is simply that its one offer was answered.

**Which link a `VOICE_*` frame may be written on.** Every outbound `VOICE_*` frame belongs to a
negotiation, and therefore to that negotiation's control lifetime; it may be written **only** to the
connection that lifetime owns (ADR-020 Amendment A9, STATUS §4 problem 64). Everything between the
decision to send and the write suspends — the input queue's single consumer, the media engine's
offer/answer callback, the transport's own dispatch and write lock — so the connection that is
authenticated when the write happens is not necessarily the one that authorised the frame. A frame
whose lifetime no longer owns the surviving connection is **refused, not redirected**, and the
negotiation degrades exactly as it does for any other unsendable offer or answer. This too is
receiver-local: there is no new field and nothing about it appears on the wire; the peer's view is
simply that the frame was never sent.

**A Start pressed during the control gap** (ADR-020 Amendment A11, STATUS §4 problem 69) carries
consent but no control authority. The local reducer records one `pendingStartIntent`, independently
of capture consent. `Connected(B)` supplies an explicit `ControlAuthenticated(B)` input; it either
consumes the pending intent or records B's authority for a delayed `Start(nil)` to meet. Thus both
`Start(nil) → B` and `B → delayed Start(nil)` establish one B-owned negotiation without another tap.
The offerer uses the establishing input's fresh `voice_session_id`; an answerer states §7.3 intent
and waits, or answers an already-held B offer under that offer's own ID and owner.

A deferred `Start(A)` can also arrive after the explicit B event, with no held offer. If recorded B
is newer than A, the tap supplies consent and the recorded B event supplies fresh negotiation
authority (ADR-020 A12, problem 71). The input is not relabelled, no live state is queried, and an
A-authorized outbound effect is still refused over B.

The authenticated event also owns the existing consented reconnect rebuild, once per new lifetime.
There is no second Start from a published capture projection. If an older live negotiation remains,
its media is stopped before a fresh successor negotiation is created; its owner is never relabelled.
Duplicate availability cannot retry a failed send. `NegotiationSendFailed` preserves consent and
creates no pending intent: **`IDLE + consent` alone is never permission to restart**. Stop and session
ENDING clear pending intent. Availability obeys the same local lifetime retirement rules as admitted
voice work, and every outbound effect keeps the generation that authorised it. These are local state
and input fields, not changes to any wire schema. Android mirrors the table; its synchronous Start
path does not currently have iOS's pre-mailbox Start deferral.

### 7.9 Test vectors

`protocol/vectors/voice-signal/` pins the message layer — every field, every bound, every
malformed shape — and `protocol/vectors/voice-fsm/` pins the negotiation table: the complete
`(role, status, input) -> (actions, new status)` cross-product, including the offerer rule and
glare. Both run on **both** platforms. See §11.

---

## 8. Catalogue and transfer (Phase 4)

### 8.1 Paginated manifest synchronisation

A library of 1 000–5 000 tracks does not fit in one 256 KiB control frame, so the manifest is
transferred as a bounded sequence of bounded frames
([ADR-013](DECISIONS/ADR-013-paginated-manifest-sync.md)). Full manifests and deltas use the
same framing.

```
receiver                                                         sender
    │── MANIFEST_REQUEST { since_revision, max_page_bytes } ────────►│
    │◄─ MANIFEST_BEGIN { manifest_id, kind, manifest_revision, … } ──│
    │◄─ MANIFEST_PAGE  { manifest_id, page_index: 0, entries[…] } ───│
    │◄─ MANIFEST_PAGE  { manifest_id, page_index: 1, entries[…] } ───│
    │                        …                                       │
    │◄─ MANIFEST_END   { manifest_id, page_count, digest } ──────────│
```

`MANIFEST_REQUEST`

```json
{ "since_revision": 6, "max_page_bytes": 196608 }
```

`since_revision: null` requests a full manifest. Otherwise the sender may answer with a delta
from that revision, or with a full manifest if it cannot (it has no delta history that far back).
The receiver does not get to insist.

`MANIFEST_BEGIN`

```json
{ "manifest_id": "01J9Z4M3RT8V2W5X7Y9Z1A3B5C",
  "kind": "full",
  "manifest_revision": 7,
  "base_revision": null,
  "total_entries": 4820,
  "total_removed": 0,
  "page_count": 19,
  "digest_alg": "ridelink-manifest-v1" }
```

| Field | Notes |
|---|---|
| `manifest_id` | ULID, fresh for every synchronisation attempt. Scopes every page and the end frame. A page whose `manifest_id` is not the open one is a sequence error, never a late arrival to accept. |
| `kind` | `full` \| `delta` |
| `manifest_revision` | the revision this synchronisation *produces* |
| `base_revision` | `delta` only: the revision the delta applies to. Must equal the receiver's current revision, else `ERROR/manifest_sequence_error` and the receiver re-requests with `since_revision: null` |
| `total_entries`, `total_removed` | expected totals, cross-checked at `MANIFEST_END` |
| `page_count` | known up front because the sender builds pages before sending. `null` is permitted for a streaming sender; `MANIFEST_END.page_count` is then authoritative |
| `digest_alg` | fixed at `"ridelink-manifest-v1"` in v1; present so a future algorithm is a field change, not a version bump |

`MANIFEST_PAGE`

```json
{ "manifest_id": "01J9Z4M3RT8V2W5X7Y9Z1A3B5C",
  "manifest_revision": 7,
  "page_index": 0,
  "entries": [
    { "content_hash": "sha256:1f3a…", "quick_id": "sha256:77bd…",
      "work_key": "beatles|come together|259", "title": "Come Together",
      "artist": "The Beatles", "album": "Abbey Road", "duration_ms": 259000,
      "codec": "mp3", "bitrate_kbps": 320, "size_bytes": 10387456,
      "filename": "come-together.mp3", "has_artwork": true }
  ],
  "removed": [] }
```

Entry rules, unchanged from the single-frame form: entries are deliberately minimal, `filename`
is a **basename only** and never a path (REQUIREMENTS §11), and `content_hash` may be `null`
while background hashing is incomplete — such an entry is displayable but **not** transferable
or sync-eligible ([ARCHITECTURE §8.1](ARCHITECTURE.md#81-track-identity-adr-005)).

`removed` carries `content_hash` strings and is used only when `kind` is `delta`. For
`kind: "full"` it is absent or empty; a non-empty `removed` on a full manifest is
`ERROR/manifest_sequence_error`.

**Page sizing — how the frame limit is guaranteed**

1. The sender's budget is `min(MANIFEST_PAGE_SOFT_LIMIT_BYTES, peer.limits.max_manifest_page_bytes)` — 192 KiB by default, i.e. 75 % of the frame cap, leaving room for the envelope and for worst-case JSON escaping.
2. Pages are filled by **encoded byte length**, measured as the frame is built, never by entry count. A page is closed when adding the next entry would exceed the budget, or when it reaches `MAX_ENTRIES_PER_PAGE` (256).
3. Which bound actually binds depends on the library. At a typical ~350 bytes of JSON per entry, 256 entries is about 90 KiB, so the **entry-count cap binds first** for ordinary metadata — the 4 820-entry example above becomes 19 pages. The byte budget binds only when metadata is long or heavily escaped, which is exactly the case it exists for. A receiver must not assume either bound; it reads `page_count`.
4. Display metadata is clamped at manifest-build time: `title`, `artist`, `album` and `filename` are truncated to **512 Unicode scalar values** each. Truncation is display-only; `content_hash`, `quick_id`, `size_bytes` and `duration_ms` are **never** truncated, so identity is unaffected.
5. Therefore a single entry always fits in a single page. Worst case per entry is four clamped strings at ≤512 scalars, ≤4 bytes UTF-8 each, ≤6 bytes JSON-escaped ⇒ ≤48 KiB, plus ~200 bytes of hashes and numbers — comfortably inside 192 KiB. **There is no "entry too large to send" state**, which is the point: pagination works regardless of metadata length.
6. If a page would still exceed the budget (arithmetically impossible after step 4, checked anyway), the sender emits it as a single-entry page. If *that* exceeds `MAX_CONTROL_FRAME_BYTES`, the sender aborts with `MANIFEST_ABORT { reason: "page_oversize" }` rather than emitting a frame it knows the peer must reject.

**`MANIFEST_END`**

```json
{ "manifest_id": "01J9Z4M3RT8V2W5X7Y9Z1A3B5C",
  "manifest_revision": 7,
  "page_count": 19,
  "total_entries": 4820,
  "total_removed": 0,
  "digest": "sha256:5c8e…" }
```

The digest is deterministic and cross-platform, computed over **identity fields in transmission
order only**:

```
h = SHA-256 over the concatenation, in the order the entries were sent:

    for each entry:      utf8(content_hash ?? "")  ‖ 0x1F ‖ utf8(quick_id) ‖ 0x1E
    then for each removal: utf8("-")  ‖ utf8(content_hash) ‖ 0x1E

digest = "sha256:" ‖ lowercase_hex(h)
```

Only identity fields participate, deliberately. Including the full entry JSON would require a
canonical JSON form — key order, number formatting, string escaping — which is a portability
hazard for two independent implementations. The digest's job is to detect a lost, duplicated,
reordered or truncated **page**, and identity fields do that completely. Metadata text is
validated by the per-frame JSON decode, not by the digest. `quick_id` is always present, so
entries still awaiting a `content_hash` contribute meaningfully.

**Receiver rules — the receiver must never treat an incomplete manifest as complete**

1. Pages accumulate in a **staging area**, never in the live catalogue. The previously accepted manifest and revision remain in force, and the UI keeps showing them, until `MANIFEST_END` validates.
2. `page_index` must be exactly the next expected index, ascending from 0 with no gaps. On a reliable ordered transport, anything else is a bug or an attack: a gap, a duplicate or a reordering is `ERROR/manifest_sequence_error` and aborts the whole synchronisation. The receiver does not buffer out-of-order pages and does not attempt repair.
3. A page bearing an unexpected `manifest_id`, or a `manifest_revision` different from the one in `MANIFEST_BEGIN`, is `ERROR/manifest_sequence_error`.
4. At `MANIFEST_END`, the receiver checks `page_count`, `total_entries`, `total_removed` **and** the digest against what it actually staged. Any mismatch ⇒ `ERROR/manifest_digest_mismatch`, staging discarded.
5. **Atomic swap only on full validation.** Exactly as with file transfer (§8.2), nothing partial is ever promoted.
6. `MANIFEST_PAGE_TIMEOUT` = 10 s between consecutive frames of an open synchronisation. On expiry: discard staging, `ERROR/manifest_incomplete`, and retry once after 2 s; a second failure surfaces "catalogue not synchronised" in the UI and leaves the previous manifest in force. The deadline is armed when a synchronisation opens, re-armed **only by a frame that advances it** (a `MANIFEST_PAGE` that staged something) — never by a frame that changes nothing, such as a `MANIFEST_ABORT` naming another `manifest_id` — and released whenever it ends; on expiry the staging is freed and a late `MANIFEST_END` commits nothing ([ADR-013 Amendments A1 and A2](DECISIONS/ADR-013-paginated-manifest-sync.md)). **As implemented, neither the `ERROR` frame nor the retry is sent**: the receiver ends the synchronisation locally and a fresh `MANIFEST_REQUEST` follows the next authentication. The same holds for every receiver-side failure in rules 2–4 and 11 — the `manifest_*` error codes above describe the outcome and are not currently emitted on the wire. Tracked as a reliability gap (STATUS §4 problem 157), not a security one: no partial state is ever promoted either way.
7. Control-plane loss mid-synchronisation ⇒ staging discarded. Manifest sync restarts from a fresh `MANIFEST_REQUEST` after reconciliation (§10). Staging is in-memory and session-scoped; it is never written to disk.
8. At most **one** synchronisation is open per direction. A `MANIFEST_BEGIN` arriving while one is open implicitly aborts the open one (staging discarded) and starts the new one.
9. `MANIFEST_ABORT { manifest_id, reason }` is valid from the sender at any time — the receiver discards staging silently and keeps the previous manifest. Reasons: `library_changed`, `page_oversize`, `cancelled`, `internal`.
10. Restarting is always safe and always from the beginning. There is no partial-manifest resume in V1, and `manifest_id` being fresh per attempt is what makes a restart unambiguous.
11. **Staging is bounded as it fills** ([ADR-013 Amendments A1 and A2](DECISIONS/ADR-013-paginated-manifest-sync.md), SEC-012). A page that carries no entry and no removal, that would stage more entries than `total_entries` or more removals than `total_removed`, or that arrives after as many pages as items were announced, is `ERROR/manifest_sequence_error` on arrival — not at `MANIFEST_END`. (A sender never emits an empty page: it closes a page only when the next entry would not fit, and a manifest with nothing to send has `page_count: 0`.) A receiver stages at most **50 000** announced items (`total_entries + total_removed`, refused at `MANIFEST_BEGIN`) and at most **32 MiB** of staged cost (64 bytes per item plus the UTF-8 length of its strings). The staged cost is an accounting of metadata, **not** a measure of process memory; what it bounds in memory is recorded in ADR-013 Amendment A2. Exceeding either aborts with the local reason `manifest_resource_limit`, which is never sent; the previous manifest stays in force. Pinned by `vectors/manifest-paging-errors/`.
12. **A synchronisation has 300 s in all** (`MANIFEST_SYNC_TIMEOUT`, [ADR-013 Amendment A2](DECISIONS/ADR-013-paginated-manifest-sync.md), Phase 4A P4), from the `MANIFEST_BEGIN` that opened it, never re-armed. Rule 6 alone bounds the gap between frames, not their number: one item every 9.9 s kept a 50 000-item synchronisation open for ≈139 h. A sender builds its pages first and sends them back to back, so the largest manifest a receiver will stage needs about 4.5 min even at a sustained 1 Mbit/s. On expiry the receiver behaves exactly as for rule 6.

**Deltas respect the same limits.** A delta is paginated by exactly the same rules; a
1 000-track library edit produces multiple `MANIFEST_PAGE` frames, not one oversized one. A
delta is applied only after its own `MANIFEST_END` validates, and only if `base_revision`
matched — so a delta can never be applied on top of the wrong base.

### 8.2 Transfer

```
requester                                              provider
    │── TRANSFER_REQUEST { content_hash, transfer_id } ──►│
    │◄─ TRANSFER_OFFER { transfer_id, size_bytes,        │
    │                    chunk_size, chunk_count,        │
    │                    bulk_port, bulk_token } ────────│
    │                                                     │
    │═══ second TLS connection to bulk_port ═════════════►│
    │═══ binary chunk frames ════════════════════════════►│
    │                                                     │
    │◄─ TRANSFER_PROGRESS { transfer_id, bytes, pct } ────│   (either direction)
    │◄─ TRANSFER_RESULT { transfer_id, ok, sha256 } ──────│
```

Bulk frames are binary, not JSON — base64 would cost 33 % on the largest payloads for no benefit:

```
┌────────────┬────────────┬────────────┬──────────────┐
│ magic 'RLB1'│ chunk_index│ byte_length│ payload      │
│ 4 bytes     │ uint32 BE  │ uint32 BE  │ ≤ 64 KiB     │
└────────────┴────────────┴────────────┴──────────────┘
```

`bulk_token` is 32 random bytes, single-use, valid 30 s, sent as the first frame on the bulk
connection. It binds the bulk connection to the authorised request so that TLS alone is not the
only thing standing between a peer and arbitrary file reads. **Never logged.**

The bulk connection is pinned to the same `identity_spki_sha256` as the control connection; a
bulk connection presenting a different SPKI is closed before the token is read. A connection that
passes SPKI must present its token within **5 s**. A connection refused for any of these reasons —
or one that never completes TLS — is closed **and the provider keeps accepting**, until the
authorised connection arrives, the token's 30 s deadline passes, or the token can no longer authorise
anything (consumed, superseded generation, expired). One bad connection never ends the transfer
([ADR-023 Amendment A7](DECISIONS/ADR-023-bulk-transfer-session-binding.md), ADR-030 §5).

Explicit `chunk_index` in every frame is what leaves the door open for resume: a future
`TRANSFER_OFFER` may include `have_chunks[]` and the provider sends only the gaps. Resume is out
of V1 scope (FR-011 "if practical") but costs nothing to keep possible.

Integrity, per REQUIREMENTS §11 — the receiver:

1. streams chunks to `cache/incoming/<content_hash>.part`, one chunk in RAM at a time;
2. on the last chunk, checks byte count, then recomputes SHA-256 **from the file on disk**;
3. compares against the requested `content_hash` *and* `TRANSFER_RESULT.sha256`;
4. on match, `rename()` into the library — atomic, same filesystem;
5. on mismatch, deletes the `.part` and reports `TRANSFER_RESULT { ok: false }`.

Hashing the file as written, rather than the bytes as received, is the point: it catches
truncated writes and disk-full conditions, not just network corruption.

**Admission and byte budget** ([ADR-023 Amendment A8](DECISIONS/ADR-023-bulk-transfer-session-binding.md),
SEC-012). Before the `.part` is opened the requester checks, in order: `size_bytes` within
0…2 GiB; the requested `content_hash` has the manifest entry the download was requested from; the
offer's `size_bytes` equals that entry's `size_bytes`; free space is readable; free space ≥
`size_bytes` + 256 MiB. Any refusal writes nothing and answers `TRANSFER_CANCEL { reason: "error" }`.
While receiving, a chunk that would take the running total past `size_bytes` is refused before it is
written and the transfer fails; a write that fails (a full disk included) ends the transfer at once.
The `.part` is deleted on every failure. Pinned by `vectors/transfer-admission/`. Local behaviour; no
wire change.

`TRANSFER_CANCEL { transfer_id, reason }` is valid from either side at any time; both drop the
bulk connection and the requester deletes its `.part`.

---

## 9. Queue replication (Phase 5)

```json
// QUEUE_ADD                                    // QUEUE_SNAPSHOT
{ "command_seq": 92, "queue_revision": 13,      { "queue_revision": 13, "items": [
  "items": [ { "queue_item_id": "01J9…",          { "queue_item_id": "01J9…",
               "track_hash": "sha256:1f3a…",        "track_hash": "sha256:1f3a…",
               "added_by": "a3f1…",                 "added_by": "a3f1…", "order": 1024 } ],
               "position": "end" } ] }            "current_index": 0 }

// QUEUE_REMOVE                                 // QUEUE_MOVE
{ "command_seq": 93, "queue_revision": 14,      { "command_seq": 94, "queue_revision": 15,
  "queue_item_ids": [ "01J9…" ] }                 "queue_item_id": "01J9…", "to_index": 2 }
```

- The leader owns `queue_revision`, incrementing on every accepted mutation — and **only** on one that changes something. A re-add of a `queue_item_id` already present, a remove of an absent id, or a move to the index already occupied are no-ops that leave the revision alone; a revision that moved without the queue moving would desynchronise the peers for no reason.
- `queue_item_id` is a ULID minted by the *issuer*, so an add is idempotent under retry — and so the same `track_hash` can occupy the queue more than once as separately removable entries.
- `order` uses sparse integers (steps of 1024) so `QUEUE_MOVE` rarely needs to renumber. When an insert exhausts a gap, the whole list is renumbered to fresh multiples of the step, so there is exactly one resulting order sequence for a given list.
- `position` ∈ `end | next`; an unrecognised value degrades to `end` (§2 rule 2's posture, applied to a value).
- **The three mutation types are the follower→leader intent channel; `QUEUE_SNAPSHOT` is the only way the queue reaches a follower** ([ADR-024 §5](DECISIONS/ADR-024-synchronized-playback-integration.md)). The leader applies, bumps the revision and broadcasts a snapshot; a follower adopts it wholesale, revision included, and never increments a revision itself. **The snapshot always wins** — there is no merge algorithm to get subtly wrong, and no CRDT.
- A follower mutation that loses a race is refused with `ERROR/stale_revision` **and answered with a fresh `QUEUE_SNAPSHOT`** — the leader re-broadcasts authoritative state rather than waiting for a `STATE_REQUEST`.
- **A queue mutation and a playback command decided in one leader order cross the wire in that order** ([ADR-024 Amendment A1](DECISIONS/ADR-024-synchronized-playback-integration.md)). The leader allocates a `command_seq` or bumps a `queue_revision` and hands the resulting frame to the transport in **one** indivisible step, and one writer drains that order onto the connection. A `PLAY` stamped for revision *n* therefore cannot reach the peer ahead of the `QUEUE_SNAPSHOT` that created revision *n*, and a mutation cannot overtake a command stamped for the revision before it. Serialising bytes is not enough: a transport write lock orders *bytes*, not the decisions that produced them.
- **`QUEUE_SNAPSHOT` is also the queue half of a desynchronised receiver's reconciliation** — adopting authoritative queue state is what makes a desynchronised queue coherent again (§5 rule 6).
- `QUEUE_SNAPSHOT` is subject to the frame cap. **V1 caps the queue at 1 000 items**, enforced at `QUEUE_ADD` with `ERROR/capability_missing`. *(Corrected from 2 000 by [ADR-024 §6](DECISIONS/ADR-024-synchronized-playback-integration.md): at ~190 encoded bytes per item, 2 000 items is ~378 KB against a 262 144-byte cap, so the earlier claim that it "cannot happen" was arithmetically wrong. The **cap moved, the frame limit did not** — §1's rule stands.)* The sender still checks its encoded size, mirroring §8.1 rule 6.
- **`status` is not on the wire.** An earlier draft of this section listed `status ∈ ready | remote_only | transferring | unavailable` on a snapshot item while stating in the same paragraph that it is "derived locally from presence, never trusted from the peer". A field that must never be trusted has no reason to be sent, and sending it hands a peer a channel to influence what the local UI claims about local storage. It is removed (ADR-024 §6); availability is `core.transfer.Availability`, as it always was. A peer that still sends it is tolerated as an unknown field and the value is ignored.

---

## 10. Reconnect and reconciliation

Each handshake establishes a fresh `session_id`, including reconnects. Ride continuity is
local coordinator state; retained work carries the original authentication generation and ride
lifetime. A received envelope's `session_id` is not a resume or authentication capability.
This corrects the earlier draft to match both production handshakes (STATUS problem 51,
[ADR-029](DECISIONS/ADR-029-release-hardening.md)); no wire field or handshake behavior changes.

```
link lost ──► RECONNECTING          (local playback CONTINUES; sync suspended)
    │
    ├─ rediscover peer via mDNS, or reuse last known host:port
    ├─ TLS + SPKI pin check (no pairing, no SAS — trust already exists)
    ├─ resolve duplicate connections (§4.2) — both peers retry at once, so this is normal
    ├─ HELLO / HELLO_ACK establish a fresh authenticated connection
    ├─ re-run clock sync from scratch (11 samples) — the old offset is stale
    ├─ STATE_REQUEST  ──►  STATE_SNAPSHOT
    ├─ re-request the manifest if `manifest_revision` differs (§8.1) — from the beginning
    └─ reconcile, then return to the state we left (CONNECTED or RIDE_ACTIVE)
```

Backoff: 0.5, 1, 2, 4, 8, 8, 8 … seconds with ±20 % jitter, for up to 120 s, then
`DISCONNECTED`. Jitter matters because both phones detect the loss simultaneously and would
otherwise retry in lockstep forever — and every such collision then costs a §4.2 resolution.

`STATE_SNAPSHOT` is the authoritative reconciliation payload (FR-021):

```json
{ "leader_peer_id": "a3f1…", "command_seq": 94, "queue_revision": 13,
  "playback": { "track_hash": "sha256:1f3a…", "position_ms": 128400,
                "playing": true, "at_session_us": 90990000000 },
  "queue": { "…": "QUEUE_SNAPSHOT shape" },
  "manifest_revision": 7,
  "transfers_in_flight": [ { "transfer_id": "01J9…", "content_hash": "sha256:…",
                             "bytes_done": 4194304 } ] }
```

`STATE_SNAPSHOT` carries `manifest_revision` only — never manifest entries. A revision
difference triggers a paginated synchronisation (§8.1); it never inflates this frame.

Reconciliation rules:

1. The **leader's** snapshot is authoritative. The follower conforms. No merge.
2. The follower adopts the leader's `command_seq` and `queue_revision` wholesale.
3. Playback position is re-derived from `position_ms` + `at_session_us` against the *newly*
   measured offset, then handed to the drift ladder — which usually means one hard seek, since
   >120 ms of divergence over a reconnect is expected.
4. Transfers are **not** resumed in V1; in-flight `.part` files are discarded and re-requested.
   Manifest staging is likewise discarded, not resumed.
5. If the follower was mid-`PLAY` on a track the leader has since changed, the leader's state wins and the follower switches.
6. Both peers re-send `AUDIO_STATE` after reconciliation, because a route may have changed while the link was down.

---

## 11. Test vectors

`protocol/vectors/` is shared by both platforms' unit suites — the mechanism that makes wire
incompatibility a laptop-side test failure instead of a roadside mystery
([ARCHITECTURE §9.3](ARCHITECTURE.md#93-the-shared-seam)).

| File | Asserts |
|---|---|
| `envelope/*.json` | encode/decode round-trip, unknown-field tolerance, unknown-type tolerance, oversize rejection (262 144 + 1), malformed rejection, and `MAX_JSON_NESTING_DEPTH` (§1): the deepest real frame accepted, arrays and objects at the limit accepted and one past it refused, the limit applied to an unknown envelope field, brackets inside strings and an escaped backslash before a closing quote, 100 000 / 40 000 / unbalanced-200 000 nesting refused without a crash, and a UTF-16 body refused, including one that hides 501 levels behind U+5C22 |
| `hex-identifiers/*.json` | every hex identifier kind (§2's "hexadecimal means ASCII"): canonical, boundary, uppercase, length, fullwidth digit / lowercase / uppercase, Arabic-Indic digit and combining-mark values ⇒ valid or not |
| `ulid-identifiers/*.json` | every ULID identifier kind (§2's "ULIDs mean ASCII too": `manifest_id`, `transfer_id`, `queue_item_id`, and `TRANSFER_OFFER`'s `transfer_id` through the codec): canonical and boundary values ⇒ valid; lowercase, I/L/O/U, wrong length, trailing LF, CRLF, fullwidth, look-alike, combining-mark, NUL, space and U+212A KELVIN SIGN values ⇒ refused |
| `hello/*.json` | §4.1's `HELLO` shape (SEC-008, [ADR-012 Amendment A9](DECISIONS/ADR-012-spki-peer-identity.md)): the exact five-field `HELLO` and six-field `HELLO_ACK` field sets, the four device-metadata fields that must never be sent, exact `HELLO` payloads for fixed inputs, and the acceptor's verdict and `HELLO_ACK` on 22 incoming `HELLO`s — current and **legacy** (still carrying `display_name`/`platform`/`os_version`/`app_version`, partially or with hostile values) peers decided identically for unknown, trusted and pin-mismatched identities, the advisory SPKI absent/mismatched/malformed, and every malformed identifier refused before any `HELLO_ACK`. Replayed through each platform's production handshake over a real loopback socket |
| `display-name/*.json` | §4.5's display-name rule ([ADR-012 Amendments A5 and A7](DECISIONS/ADR-012-spki-peer-identity.md)): raw name ⇒ sanitised name, compared scalar by scalar — removals, space mapping, collapse and trim, the 64-scalar limit, and no Unicode normalisation |
| `transfer-admission/*.json` | §8.2's local admission of an offered file and the receive byte budget ([ADR-023 Amendment A8](DECISIONS/ADR-023-bulk-transfer-session-binding.md)) |
| `keepalive/*.json` | §6's `PONG` correlation ([ADR-031 §3](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md)), step by step: a held `PING` matched once and its duplicate refused, unsolicited and near-miss `t1`s refused without consuming anything, a late answer inside 6 s accepted and one microsecond past it refused, same-microsecond `t1`s bumped, out-of-order answers, a connection boundary forgetting everything, expiry and the 32-entry bound. Not a wire message — pinned because both phones must accept exactly the same answers as liveness |
| `connection-admission/*.json` | ADR-030's local admission rules, step by step: §4.5's pairing rate limit (sliding window, a refusal not recorded, independent addresses, eviction when full), the unauthenticated-connection bound (8 total, 2 per address, release), the pre-authentication frame budget (16), explicit pairing mode's permission and window (ADR-030 Amendment A2), and which refused handshakes reach the user's screen (ADR-012 Amendment A3). Not wire messages — pinned because both phones must refuse, and alert, exactly the same things |
| `clock/*.json` | given 11 `(t1,t2,t3,t4)` samples with injected outliers ⇒ expected offset/rtt/jitter |
| `drift/*.json` | ARCHITECTURE §7.3's ladder as `(state, drift, route_state) -> (action, state)`: the 24/25/119/120/121/1999/2000/2001 boundaries in both signs, plus whole series where hysteresis, the 3-seeks-in-60 s budget and route-transition suspension become visible at all |
| `queue/*.json` | §9's queue algebra as whole mutation sequences ⇒ expected queue, `current_index` and revision, including every no-op that must **not** advance the revision, duplicate-track entries under distinct ids, snapshot adoption, and the 1 000-item cap |
| `session-clock/*.json` | ARCHITECTURE §7.1's `session_us` mapping and its inverse, nearest-rank `rtt_p95`, `LEAD = max(120 ms, 4 × rtt_p95)` at and past its floor and ceiling, and §5 rule 2's schedule-or-apply-immediately decision |
| `playback-messages/*.json` | Field-level `PLAY`/`PAUSE`/`RESUME`/`SEEK`/`NEXT`/`PREVIOUS`/`POSITION_REPORT`/`PLAYBACK_STATE` validation: every required field missing, every field wrong-typed, every numeric bound at and one past its edge, ULID and `content_hash` formats, `PLAYBACK_STATE`'s two nullable identity fields, and unknown-field tolerance. Accepted rows assert the **re-encoded** payload, pinning encode and parse as inverses |
| `queue-messages/*.json` | Field-level `QUEUE_*` validation, including that no encoder can emit a `status` field and that `current_index` is required-but-nullable |
| `manifest/*.json` | two manifests ⇒ expected presence classification and delta |
| `manifest-paging/*.json` | page-splitting for 1 / 1 000 / 5 000 entries and pathological metadata ⇒ expected page boundaries, per-page byte bound, and `MANIFEST_END` digest |
| `manifest-paging-errors/*.json` | missing / duplicated / reordered page, wrong `manifest_id`, wrong `base_revision`, truncated stream, malformed page ⇒ expected rejection and *unchanged* live manifest |
| `ordering/*.json` | §2.1/§5's ordering as the full `(role, last_applied, incoming) -> decision` cross product, plus whole streams ⇒ expected applied set. Includes both role violations: an authoritative command arriving at the leader, and an intent arriving at a follower |
| `sas/*.json` | fixed 32-byte exporter output ⇒ expected 6-digit SAS, per the table in §4.5.2 (test-only secrets) |
| `identity/*.json` | SPKI hash formatting, pin match / mismatch, certificate re-issue with unchanged SPKI ⇒ still trusted |
| `dedup/*.json` | `conn_tiebreak` pairs ⇒ which side's initiated connection survives; equal-value tie ⇒ both close |
| `session-gate/*.json` | the complete trust-gate table (ADR-019): every `ControlEvent` × every session status ⇒ the `SessionEvent` it implies, including the row that must never exist — `Connected` implying pairing success |
| `audio-state/*.json` | `AUDIO_STATE` encode against §4.4's representable-states table, every field missing and every field wrong-typed, both bounds at and past their edges, explicit-null versus absent nullable fields, derived `media_quality` for every profile value, unknown enum tolerated as `unknown`, the publisher's monotonic `revision` (including the states that must **not** move it), the `revision_epoch` that scopes it (§4.4.2) — minted only by the same step that restarts the counter, and on the receiving side: a new epoch accepted over a higher floor, a superseded one refused and counted, and the 8-epoch bound's evicted lifetime read as new again — and the receiver dropping anything not strictly greater **within one epoch**. Also scanned by both platforms for platform audio vocabulary, which must appear nowhere in it (§4.4.1, ADR-016). 98 rows |
| `intercom/*.json` | ARCHITECTURE §6.3's transmission gate: `(policy, state, input) -> (state, actions)` across all five modes, the five presets field for field, both wire-mode mappings, and the invariant that **no action can open or close capture** (ADR-021 §4) |
| `voice-signal/*.json` | `VOICE_*` parse/reject: every required field, wrong types, `voice_session_id` format, oversize SDP and candidate, mline-index range, nullable `sdp_mid`, unknown `state`/`mode` tolerated (§7.4, §7.5) |
| `voice-fsm/*.json` | the complete `(role, status, input) -> (actions, new status)` negotiation table: offerer rule, glare, duplicate offer/answer, ICE before and after the remote description, teardown, generation mismatch, and the control-lifetime ownership of a negotiation (§7.3, §7.8) |

Each is `{ "name", "input", "expected" }`, so a single table-driven runner per platform covers
the file. A vector is added for every protocol bug found on a device — that is the regression
discipline in the brief made concrete.

---

## 12. Reserved for later

Named now so the shape stays compatible; **not** implemented in V1:
`TRANSFER_OFFER.have_chunks[]` (resume), partial-manifest resume
(`MANIFEST_REQUEST.resume_from_page`), signed identity-key rotation, `VOICE_STATE.mode =
ptt_remote`, in-place WebRTC renegotiation (V1 tears down and negotiates afresh — §7.4),
`METRICS.thermal_state`, `CAPABILITIES.features += "le_audio"`, and group sessions
(which would need `recipient_id` in the envelope — deliberately absent, since two-peer is the V1
scope).

**Removed rather than reserved:** `VOICE_OFFER.ice_ufrag_hint`, which appeared in this document's
Phase 1 baseline sketch of §7. The ICE ufrag is already inside the `sdp` the same frame carries,
so the field was a second copy of a value that could disagree with the first. It was never
implemented and no vector referenced it. See
[ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md).
