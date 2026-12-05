# Architecture Decision Records

One file per significant, hard-to-reverse decision. Format: Status · Context · Decision ·
Consequences · Alternatives considered.

| ADR | Title | Status |
|---|---|---|
| [001](ADR-001-native-android-and-ios.md) | Native Android and iOS, no cross-platform UI framework | Accepted |
| [002](ADR-002-lan-mdns-discovery.md) | LAN/hotspot transport with mDNS/DNS-SD discovery | Accepted · **amended A1** (26 Aug 2026 — no stable identity in TXT records) |
| [003](ADR-003-webrtc-voice-transport.md) | WebRTC for the voice plane only | Accepted |
| [004](ADR-004-local-synchronized-playback.md) | Replicate files, synchronise playback — never restream | Accepted · **amended A1** (22 Oct 2026 — the ladder corrects the inter-phone error, not a common-mode lag; STATUS problem 131) |
| [005](ADR-005-content-hash-track-identity.md) | Two-tier content hashing for track identity | Accepted |
| [006](ADR-006-json-control-encoding.md) | JSON for control messages in V1 | Accepted · manifest cost resolved by ADR-013 · **amended A1** (26 Nov 2026 — `MAX_JSON_NESTING_DEPTH` checked before parsing, SEC-001) · **A2** (1 Dec 2026 — the two parsers' differences on malformed input recorded; one decoded envelope per frame on each phone; sender emits strict JSON, Phase 4B P3) |
| [007](ADR-007-control-channel-over-tcp-tls.md) | Control plane on TCP+TLS 1.3, not a WebRTC DataChannel | Accepted · **amended A1** (26 Aug 2026 — secure-transport contingency; TLS-PSK fallback withdrawn) · **A2** (25 Sep 2026 — `HELLO` deadline) · **A3** (23 Oct 2026 — a stalled write cannot hold off the keepalive's loss decision; network-loss retirement is abortive, STATUS problem 137) · **A4** (29 Nov 2026 — whole-handshake deadline and admission bound, SEC-004) · **A5** (1 Dec 2026 — keepalive liveness needs a `PONG` answering one of this side's `PING`s, once; the keepalive never waits on its own write, STATUS §4 problem 158) |
| [008](ADR-008-requirement-conflict-resolutions.md) | Resolving DOCX ↔ session-instruction conflicts | Accepted |
| [009](ADR-009-ios-music-library-scope.md) | iOS library is app-container only | Accepted |
| [010](ADR-010-internal-leader-election.md) | Internal leader election by peer_id | Accepted · **amended A1** (26 Aug 2026 — leadership ≠ connection ownership) |
| [011](ADR-011-platform-baselines.md) | Platform baselines: Android API 31/36/36, iOS 26.0 | Accepted |
| [012](ADR-012-spki-peer-identity.md) | Peer identity is the SPKI SHA-256, not the certificate | Accepted · **amended A1** (19 Oct 2026 — a user-visible, confirmed *Forget peer*, only in `IDLE`; the trust gate re-checks the pin, serialised with the forget) · **A2** (21 Oct 2026 — a forget admitted in `IDLE` cannot act inside a newer session; `ForgetPeerFence`) · **A3** (29 Nov 2026 — an unsolicited refused handshake never changes state and is alerted once per class per discovery session; `pin_mismatch` is never hidden) · **A4** (29 Nov 2026 — Forget this phone: the pin first, then the sessions; promotion re-proves the pin; nothing in flight restores it; a failed write is reported, SEC-007) · **A5** (29 Nov 2026 — a peer's display name is sanitised untrusted text, 64 scalars, never a signal, SEC-009) · **A6** (1 Dec 2026 — revocation never waits on the phone it revokes: authority retired first, `BYE` best effort within 1 s, Android's close never blocks behind a stalled write, Phase 4A N2) · **A7** (1 Dec 2026 — display names sanitised without Unicode normalisation: identical and idempotent on both phones by construction, Phase 4B P1) · **A8** (1 Dec 2026 — End Session reuses A6's bounded `BYE` and the `LinkLost` boundary, never the trust store, STATUS §4 problem 158) · **A9** (2 Dec 2026 — `HELLO` carries identifiers, not device metadata, SEC-008) · **A10** (3 Dec 2026 — integration of A1/A2 with A4: Forget only in `IDLE`, its outcome memory first; one promotion re-check whose forgotten pin is pairing only where ADR-030 A2 permits it; a promotion ends the reconnect run, only authentication refills it) |
| [013](ADR-013-paginated-manifest-sync.md) | Paginated manifest synchronisation | Accepted · **amended A1** (29 Nov 2026 — announced totals enforced as pages arrive, 50 000 items / 32 MiB staging bound, the 10 s deadline actually fired, SEC-012) · **A2** (1 Dec 2026 — empty pages refused, 300 s for a whole synchronisation, iOS staging in place, 32 MiB stated as metadata accounting with measured memory, Phase 4A P4) |
| [014](ADR-014-initial-module-structure-and-di.md) | Pragmatic initial module structure, and manual DI | Accepted |
| [015](ADR-015-duplicate-connection-resolution.md) | Deterministic duplicate-connection resolution | Accepted · **amended A3** (29 Nov 2026 — candidates compared only with their own identity, SEC-003) |
| [016](ADR-016-effective-audio-capability-model.md) | Effective audio capability model, not independent routes | Accepted |
| [017](ADR-017-identity-key-and-certificate.md) | P-256 identity key, and a shared certificate encoder on both platforms | Accepted |
| [018](ADR-018-tls-exporter-channel-binding.md) | The SAS channel binding is a TLS 1.3 exporter with an empty context | Accepted |
| [019](ADR-019-connected-means-authenticated.md) | `Connected` means the trust gate passed, not that TLS came up | Accepted · **amended A1** (12 Sep 2026 — the pre-authentication family is bound to its own connection) · **A2** (18 Oct 2026 — the gate's verdict opens `CONNECTING` from `DISCOVERING` too, STATUS problem 124) · **A3** (29 Nov 2026 — `UnsolicitedHandshakeRefused` is never a transition; 130 gate rows) |
| [020](ADR-020-webrtc-voice-foundation.md) | Phase 2a voice foundation: pinned WebRTC distributions, leader-is-offerer, host-only ICE, and the `stop`/`release` audio-session split | Accepted · **amended A1** (2 Sep 2026 — the Apple pin moves to M152 because upstream deleted M151) · **A2** (2 Sep 2026 — the generation guard is strict) · **A3** (12 Sep 2026 — `VOICE_*` carries its control-session provenance) |
| [021](ADR-021-intercom-transmission-and-capture-ownership.md) | Phase 2b intercom: one capture owner, one policy object, transmission gated at the audio track and never at the device | Accepted · **amended A1–A5** (4–5 Sep 2026) · **A6** (12 Sep 2026 — `AUDIO_STATE` carries its control-session provenance) · **A7** (12 Sep 2026 — an `AUDIO_STATE` revision floor belongs to one sender lifetime; **adds `revision_epoch` to the wire**) · **A8** (24 Sep 2026 — the awaited release belongs to the process, not the Activity) · **A9** (19 Oct 2026 — a slow in-app End is not a timed-out one, STATUS problem 129) · **A10** (2 Dec 2026 — stopping transmission never waits on the network, STATUS problem 164) |
| [022](ADR-022-media-session-without-mediasessionservice.md) | A real `MediaSession`, owned by the existing ride foreground service, without subclassing `MediaSessionService` | Accepted · **amended A1** (9 Oct 2026 — two notification surfaces, one service, one session, Phase 9A.5) · **A2** (2 Dec 2026 — an external controller drives transport through the coordinator, and nothing else, SEC-010) |
| [023](ADR-023-bulk-transfer-session-binding.md) | Bulk transfer session binding, listener lifecycle and cache trust model | Accepted · **amended A1–A6** (5–12 Sep 2026 — six closure audits) · **A7** (29 Nov 2026 — a refused bulk connection no longer ends the transfer, SEC-005) · **A8** (29 Nov 2026 — admission against the manifest size and free space + 256 MiB before the `.part` opens; a byte budget while receiving; storage failures end the transfer, SEC-012) |
| [024](ADR-024-synchronized-playback-integration.md) | Phase 5 synchronized-playback integration | Accepted · **amended A1–A16** (A1–A7, 8–12 Sep 2026: seven closure audits; … A16, 22 Oct 2026: §10's drift is measured against the leader's) |
| [025](ADR-025-inbound-control-frame-provenance.md) | An inbound control frame keeps the authority of the connection it was read from — for every message family, not just Phase 5 | Accepted |
| [026](ADR-026-session-lifecycle-teardown-and-restart.md) | A session may enter `IDLE` only when it is terminal, and a user may start another | Accepted · **amended A1** (1 Dec 2026 — retirement starts with authority, and nothing in it waits on the peer, STATUS problem 158) |
| [030](ADR-030-unauthenticated-connection-admission.md) | Unauthenticated connections are admitted under bounds, deadlines and an owner (SEC-002–SEC-005) | **Proposed** (29 Nov 2026) — replaces PROTOCOL §4.5's "no pairing timeout" with a 120 s deadline · **amended A1** (29 Nov 2026 — acceptance review: an inbound `HELLO` refused during a pairing raises no alert) · **A2** (29 Nov 2026 — explicit pairing mode once a peer is trusted; the multi-address residual accepted) · **A3** (1 Dec 2026 — iOS listener deadlines keyed by a never-reused lifecycle id, not `ObjectIdentifier`, Phase 4A N1) |
| [031](ADR-031-local-termination-never-waits-on-the-peer.md) | Local session termination never depends on the peer: authority is retired first, its writes are abandoned, liveness is earned (STATUS §4 problem 158) | **Proposed** (1 Dec 2026) — End Session retires authority synchronously and announces `LinkLost(USER_ENDED)`; relay writes end with their lifetime; `PONG` correlation (`vectors/keepalive/`); amends ADR-007 (A5), ADR-012 (A8), ADR-026 (A1). No wire change. **A1** (3 Dec 2026, problem 167): every session-owned registration runs inside the listening lifetime's fence. **A2** (3 Dec 2026, problem 169): a pairing completion settles only its own exchange, connection, pending activation and lifetime; the fence admits bounded local storage access, never the network |

ADRs 011–016 and the three amendments came out of the pre-Phase-1 correction pass recorded in
[`../STATUS.md`](../STATUS.md#2-what-changed-in-the-correction-pass). ADRs 017–018 came out of the
Phase 1b security spike, and are backed by measurements in
[`../test-results/phase1b-security-spike-20260827.md`](../test-results/phase1b-security-spike-20260827.md)
rather than by argument — they close ADR-007 Amendment A1's two open risks. ADR-019 came out of the
Phase 1b security-state review: every mechanism 017 and 018 specify was implemented correctly and
then joined together by one event too few, so an unknown peer could reach `CONNECTED` before the
six digits were shown.

ADR-020 answers the four things ADR-003 left open — which WebRTC distribution, who offers, how ICE
stays local, and what owns the microphone — and is backed by
[`../test-results/phase2a-webrtc-spike-20260828.md`](../test-results/phase2a-webrtc-spike-20260828.md),
including real DTLS-SRTP/Opus media measured on this machine. It also records the audio-session
`stop`/`release` split, which is the decision ADR-003's "known Phase 2/6 risk" turned into.

ADR-021 answers the question Phase 2a deferred — *what interprets* ARCHITECTURE §6.3's policy object
— and makes the product's largest risk structural rather than described: the transmission gate's
action vocabulary has no way to open or close the capture device, so PTT and VOX cannot thrash a
Bluetooth endpoint between its profiles even by accident. It also moves the whole
`AVAudioSession`/`AudioManager` decision surface into a shared pure reducer, because neither can be
executed off a device; records the resolution of a contradiction in PROTOCOL §4.4's own wording about
`intercom_mode`; and states plainly which parts are **not** done — VOX has no level source on either
platform, no route `confidence` moved from `assumed`, and nothing in the phase ran on a phone.

ADR-022 came out of the Phase 3 closure-audit hardening pass — Android's `Track`/`Now Playing`
integration needed a real `MediaSession`, and the existing architecture's ride foreground service
already owns the lifecycle a `MediaSessionService` would otherwise duplicate.

ADR-023 answers what Phase 4's own wire spec (PROTOCOL §8.2, ARCHITECTURE §8.3) left unsaid: how
long the bulk listener lives, what binds a `bulk_token` and an in-flight transfer to *the current*
authenticated session rather than to the peer in general, and what makes a verified cache entry
trustworthy enough to serve or play. It extends ADR-015's already-settled "the bulk plane is
authorised per transfer, not by the control connection" position with the session-generation guard
that makes a reconnect's old transfer state inert rather than merely unlikely to resurface.

ADR-024 answers what Phase 5's own wire spec (PROTOCOL §5, §9) left unsaid or said twice: the
follower→leader intent needed a message and got `command_seq: 0` rather than four new types; `RESUME`
and `PLAYBACK_STATE` had no payload; §9's 2 000-item queue cap does not actually fit
`MAX_CONTROL_FRAME_BYTES`, so **the cap moved and the frame limit did not**; and §9 put `status` on
the wire in the same paragraph that called it untrusted, so it is gone. It deliberately does **not**
re-open ADR-004 (the drift ladder and the never-restream decision) or ADR-010 (leadership) — it
records only what integrating them found unanswered. Its Amendment A16 records what ADR-004 Amendment
A1 changed here: the leader's output is the drift reference, so only a follower corrects, and the
correction-caused `PLAYBACK_STATE` is gone.

ADR-025 finishes the sweep ADR-024 Amendment A7 started and deliberately stopped short of. A7 proved
that an inbound frame's authority must come from the connection it was read from and threaded that
through Phase 5 alone, recording the rest as open. ADR-025 applies the same rule to `MANIFEST_*`,
`TRANSFER_*`, `VOICE_*` and `AUDIO_STATE`, and binds the pre-authentication family
(`PING`/`PONG`/`PAIR_*`/`BYE`/`ERROR`) — which carries no generation at all — to its own connection.
It deliberately leaves Phase 5's seam alone, because A6's retired-loss ledger exists to *observe*
exactly the frames a relay-level refusal would delete. The wire did not move.

**Adding one:** next free number, update this table, link it from the relevant section of
`ARCHITECTURE.md`.

**Changing one:** never rewrite an accepted decision in place. Either append a clearly labelled,
dated `## Amendment An` section — appropriate when the decision stands and a detail of it changes
— or write a superseding ADR and set the old one's status to `Superseded by ADR-nnn`. Either way
the original reasoning stays readable, and an "Alternatives considered" row that names a
now-withdrawn option keeps its historical value only if the current status is unambiguous.

- [ADR-029 — Release hardening](ADR-029-release-hardening.md): recovery End Ride, bounded logs/task chains, and session-id documentation correction (proposed).
