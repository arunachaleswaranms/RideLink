# RideLink — Security register

One row per security finding, `SEC-001`…`SEC-013`, with where it is recorded and where it stands. This file
is an index: the authority for each finding is its STATUS §4 problem row, its ADR amendment and its TEST_PLAN
section. Keep it in step with them — a contradiction between this file and those is a bug.

**Branch state (3 December 2026).** Every fix below is implemented in software and committed **locally** on
`security/remediation-3a-5b3`, built on `4104e81`; none is merged into `main`, which has since moved on
independently (STATUS top entry). Independent review of Phases 5B.2 and 5B.3 together is pending. No finding
has been verified on a physical device unless its row says so.

| ID | Finding (short) | Platforms | Status | Recorded in | Physical verification |
|---|---|---|---|---|---|
| SEC-001 | No bound on JSON nesting before recursive decoding: one deeply nested frame from any TLS peer, before the trust gate, crashed the app | both | Fixed in software (26 Nov 2026) | STATUS 139; ADR-006 A1 | not run |
| SEC-002 | An unknown identity that completed TLS and `HELLO` took the one session slot and was offered pairing, mid-ride included; no pairing deadline | both | Fixed in software (29 Nov 2026) | STATUS 142 (and 146, 147); ADR-030, ADR-030 A2 | not run |
| SEC-003 | The duplicate-connection arbiter compared connections from different hosts/identities, leaked overwritten candidates, ignored sockets mid-`HELLO` | both | Fixed in software (29 Nov 2026) | STATUS 143; ADR-030 | not run |
| SEC-004 | Serial, per-read-bounded TLS handshakes (Android) and an unbounded not-yet-accepted backlog (iOS): one trickling host held the listener | both | Fixed in software (29 Nov 2026) | STATUS 144 (and 152); ADR-030, A3 | not run |
| SEC-005 | A bulk provider accepted exactly one connection, so any host reaching the port first ended a legitimate transfer | both | Fixed in software (29 Nov 2026); verified across the two implementations by `tools/crossplatform/run.sh` | STATUS 145; ADR-030 | not run |
| SEC-006 | iOS data directories (`security/`, `music/`, `transfer_cache/`) were included in device backups, against ARCHITECTURE §11 item 8 | iOS | Fixed in software (26 Nov 2026) | STATUS 140 | **DEFERRED — HARDWARE NOT AVAILABLE** (iPhone) |
| SEC-007 | No way to revoke a trusted phone; a forget could fail silently, leave its session running or be undone by a refresh | both | Fixed in software (29 Nov 2026) | STATUS 148 (and 153); ADR-012 A4, A6 | not run |
| SEC-008 | `HELLO` carried device name, platform, OS and app version to whatever completed TLS, before the trust gate | both | Fixed in software (2 Dec 2026); focused acceptance 3 Dec found no defect | STATUS 165; ADR-012 A9; `vectors/hello/` | PENDING — AUTHENTICATED PEER UNAVAILABLE / HARDWARE NOT AVAILABLE |
| SEC-009 | A peer's `display_name` reached the six-digit prompt, the store and the UI unsanitised (line breaks, bidi, invisible characters, unbounded length) | both | Fixed in software (29 Nov 2026) | STATUS 149 (and 160); ADR-012 A5, A7; `vectors/display-name/` | not run |
| SEC-010 | Controllers of the Android `MediaSession` reached `ExoPlayer` around `MusicCoordinator` for everything but play/pause/seek/next/previous | Android | Fixed in software (2 Dec 2026); focused acceptance 3 Dec found no defect | STATUS 166; ADR-022 A2 | emulator test 1/1; helmet and synchronised rows PENDING |
| SEC-011 | iOS hex validators accepted Unicode `Hex_Digit` (fullwidth digits/letters) that Android refuses | iOS | Fixed in software (26 Nov 2026) | STATUS 141 (and 161); `vectors/hex-identifiers/`, `vectors/ulid-identifiers/` | n/a (pure validation) |
| SEC-012 | Manifest totals checked only at `MANIFEST_END` and §8.1's 10 s deadline never fired; a transfer's size never compared with its manifest entry or free space | both | Fixed in software (29 Nov 2026) | STATUS 150, 151 (and 155, 156); ADR-013 A1, A2; ADR-023 A8; `vectors/transfer-admission/`, `vectors/manifest-paging-errors/` | not run |
| SEC-013 | Wildcard listener binding and unrestricted outbound path (definition below) | both | **OPEN — not started; physical validation required before any decision** | STATUS 170; TEST_PLAN "SEC-013" | **REQUIRED** — the finding cannot be decided without it |

### SEC-013 — definition (recorded verbatim, 3 December 2026)

> Control and bulk-transfer listeners bind to wildcard network interfaces on Android and iOS. Outbound connections are also not restricted to the intended local-network path. Cellular, VPN or other unintended interface reachability remains unverified. The finding requires controlled physical-device validation of cellular IPv6 reachability, Wi-Fi, Android hotspot and iOS Personal Hotspot behavior before deciding whether to restrict network paths. Do not implement network-interface restrictions in this batch.

Source check, not a fix: Android's control and bulk listeners bind `InetSocketAddress(0)` (every interface,
dynamic port) in `TlsControlChannel.bind()`; iOS's `NWListener(using:)` is created with no required interface.
Nothing here restricts, or is to restrict, either path until TEST_PLAN "SEC-013" has been run on the phones
and a decision is recorded in an ADR.

## Related findings from the same remediation batches

Defects found while fixing, reviewing or verifying the SEC findings. STATUS §4 is the authority.

| STATUS | What | Status |
|---|---|---|
| 146, 147 | Phase 3B acceptance: a trusted peer's preemption of an unconfirmed pairing; explicit pairing mode once paired | Fixed in software |
| 152, 153 | Phase 4A: iOS listener identity keyed by a reused id; revocation's `BYE` blocking | Fixed in software |
| 154 | Phase 4A: an iOS test that parked on an unbounded wait | Fixed (test infrastructure) |
| 155, 156 | Phase 4A: SEC-012's remaining manifest and chunk-refusal gaps | Fixed in software |
| 157 | `manifest_*` `ERROR` codes of PROTOCOL §8.1 never sent | **OPEN** — reliability, not security |
| 158 | Local session termination waited on the peer | Fixed in software (ADR-031) |
| 159 | Intermittent, load-sensitive iOS tests | **OPEN** — test reliability |
| 160, 161 | Phase 4B: display-name normalisation differed across platforms; iOS ULID validation | Fixed in software |
| 162 | The two JSON parsers decode some malformed frames differently; no exploitable discrepancy | Recorded, no defect |
| 163 | Vector-generator count misreported | Fixed (verification) |
| 164 | Stopping transmission could wait on the network | Fixed in software (ADR-021 A10) |
| 167 | A promotion racing End Session could create session resources after it | Fixed in software (ADR-031 A1) |
| 168 | iOS 50-press PTT test synchronisation | Resolved — test defect, production unchanged |
| 169 | A pairing completion could settle — and authenticate — a successor lifetime's unconfirmed pairing | Fixed in software (ADR-031 A2) |
| 170 | SEC-013 | **OPEN** |

Static analysis: detekt's `LargeClass` stays at 700 for every class; `ControlSessionManager` (Android) carries
a temporary class-scoped suppression until problem 18's `PairingController` extraction.
