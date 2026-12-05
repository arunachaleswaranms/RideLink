# RideLink — Security register

One row per security finding, `SEC-001`…`SEC-013`, with where it is recorded and where it stands. This file
is an index: the authority for each finding is its STATUS §4 problem row, its ADR amendment and its TEST_PLAN
section. Keep it in step with them — a contradiction between this file and those is a bug.

**Branch state (4 December 2026).** The security remediation was developed on `security/remediation-3a-5b3`
(from `4104e81`, tip `9c6a564`) while `main` moved on independently. It is now **integrated** onto `origin/main`
`d8cc554` on the branch `security/integration-main` (STATUS top entry), pushed on 5 December 2026 as **draft
pull request #40 and not merged into `main`**. Its integration was independently reviewed on 5 December 2026
(final integration acceptance), which added one corrective commit; the pull request's first CI run then needed
one more, test only (STATUS §4 problem 174), and its second two more (problem 175, a pre-existing Android pairing
frame-order defect that stored a `peer_id` for a display name — no pin, code or authentication effect; problem
176, an iOS SEC-004 regression made decisive, no production defect).
`security/remediation-3a-5b3` is unchanged and keeps its original numbering.

**Software verification** below means: the finding's regressions pass on the integrated tree, in the full
suites run on this Mac on 3–5 December 2026 (STATUS top entry), with nothing removed or given a longer timeout. One
assertion changed meaning on purpose: problem 123's Android retirement case now asserts the keepalive's bound
rather than an immediate retirement (problem 171). **Physical verification** means a run on a phone. **No finding has been verified on a physical
device**; the last column says what is pending and why.

### Reconciled identifiers

`main` and the security line both numbered from `4104e81`, so their identifiers collided. `main`'s keep their
numbers; the security line's were renumbered to follow them. The reconciled numbers are the ones used
everywhere on `security/integration-main`; the security branch's commits and reports keep the originals.

| Kind | On the security branch | Reconciled |
|---|---|---|
| STATUS §4 problems | 122–153 | 139–170 (original + 17) |
| ADR-007 amendments | A3, A4 | A4, A5 (main's A3 is the 23 October keepalive write-stall fix) |
| ADR-012 amendments | A1–A7 | A3–A9 (main's A1, A2 are *Forget peer*; A10 is the integration) |
| ADR-019 amendments | A2 | A3 (main's A2 is the `DISCOVERING` row) |
| ADR-021 amendments | A9 | A10 (main's A9 is the slow in-app End) |
| CLAUDE.md architecture rules | 29–33 | 30–34 |
| `SEC-nnn` | unchanged | unchanged |

ADR-006, ADR-013, ADR-015 A3, ADR-022 A2, ADR-023 A7/A8, ADR-026 A1, ADR-030 and ADR-031 did not collide and
are unchanged.

### Findings

| ID | Finding (short) | Platforms | Status | Recorded in (reconciled) | Originally | Software verification (integrated tree) | Physical verification |
|---|---|---|---|---|---|---|---|
| SEC-001 | No bound on JSON nesting before recursive decoding: one deeply nested frame from any TLS peer, before the trust gate, crashed the app | both | Fixed in software (26 Nov 2026) | STATUS 139; ADR-006 A1 | STATUS 122 | pass — TEST_PLAN "SEC-001, SEC-006, SEC-011" | not run |
| SEC-002 | An unknown identity that completed TLS and `HELLO` took the one session slot and was offered pairing, mid-ride included; no pairing deadline | both | Fixed in software (29 Nov 2026). Integration: a promotion's re-check offers pairing only where ADR-030 A2 permits it (ADR-012 A10) | STATUS 142 (and 146, 147); ADR-030, ADR-030 A2; ADR-012 A10 | STATUS 125 (and 129, 130) | pass — TEST_PLAN "SEC-002…SEC-005", "Phase 3B", integration section | not run |
| SEC-003 | The duplicate-connection arbiter compared connections from different hosts/identities, leaked overwritten candidates, ignored sockets mid-`HELLO` | both | Fixed in software (29 Nov 2026) | STATUS 143; ADR-030; ADR-015 A3 | STATUS 126 | pass — TEST_PLAN "SEC-002…SEC-005" | not run |
| SEC-004 | Serial, per-read-bounded TLS handshakes (Android) and an unbounded not-yet-accepted backlog (iOS): one trickling host held the listener | both | Fixed in software (29 Nov 2026) | STATUS 144 (and 152); ADR-030, A3; ADR-007 A4 | STATUS 127 (and 135); ADR-007 A3 | pass — TEST_PLAN "SEC-002…SEC-005", "Phase 4A" | not run |
| SEC-005 | A bulk provider accepted exactly one connection, so any host reaching the port first ended a legitimate transfer | both | Fixed in software (29 Nov 2026) | STATUS 145; ADR-030; ADR-023 A7 | STATUS 128 | pass — TEST_PLAN "SEC-002…SEC-005"; across the two implementations by `tools/crossplatform/run.sh` | not run |
| SEC-006 | iOS data directories (`security/`, `music/`, `transfer_cache/`) were included in device backups, against ARCHITECTURE §11 item 8 | iOS | Fixed in software (26 Nov 2026) | STATUS 140 | STATUS 123 | pass — TEST_PLAN "SEC-001, SEC-006, SEC-011" | **DEFERRED — HARDWARE NOT AVAILABLE** (iPhone) |
| SEC-007 | No way to revoke a trusted phone; a forget could fail silently, leave its session running or be undone by a refresh | both | Fixed in software (29 Nov 2026). **Integration (product decision, ADR-012 A10):** Forget is offered only in `IDLE` (main's problem 126), so it never ends a session; its outcome is memory first, never thrown, retried until saved; the control plane's revocation is kept and tested, with no production caller | STATUS 148 (and 153); ADR-012 A1, A2, A4, A6, A10 | STATUS 131 (and 136); ADR-012 A2, A4 | pass — TEST_PLAN integration section, "Phase 3C", "Phase 4A", "*Forget peer* additions" | not run. Phase 3C manual 1–2 and Phase 4A manual 1 are **superseded** (Forget is disabled while connected); the problem 126 procedure, the "disabled while connected" check and Phase 3C manual 3–4 are pending |
| SEC-008 | `HELLO` carried device name, platform, OS and app version to whatever completed TLS, before the trust gate | both | Fixed in software (2 Dec 2026); focused acceptance 3 Dec found no defect | STATUS 165; ADR-012 A9; `vectors/hello/` | STATUS 148; ADR-012 A7 | pass — TEST_PLAN "Phase 5B.2"; `tools/crossplatform/run.sh` exchanges the five-field `HELLO` | PENDING — AUTHENTICATED PEER UNAVAILABLE / HARDWARE NOT AVAILABLE |
| SEC-009 | A peer's `display_name` reached the six-digit prompt, the store and the UI unsanitised (line breaks, bidi, invisible characters, unbounded length) | both | Fixed in software (29 Nov 2026) | STATUS 149 (and 160); ADR-012 A5, A7; `vectors/display-name/` | STATUS 132 (and 143); ADR-012 A3, A5 | pass — TEST_PLAN "Phase 3C", "Phase 4B" | not run |
| SEC-010 | Controllers of the Android `MediaSession` reached `ExoPlayer` around `MusicCoordinator` for everything but play/pause/seek/next/previous | Android | Fixed in software (2 Dec 2026); focused acceptance 3 Dec found no defect | STATUS 166; ADR-022 A2 | STATUS 149 | pass — TEST_PLAN "Phase 5B.2"; `MusicSessionExternalControlTest` 1/1 on the API 36 **emulator** | helmet and synchronised rows PENDING — HARDWARE NOT AVAILABLE |
| SEC-011 | iOS hex validators accepted Unicode `Hex_Digit` (fullwidth digits/letters) that Android refuses | iOS | Fixed in software (26 Nov 2026) | STATUS 141 (and 161); `vectors/hex-identifiers/`, `vectors/ulid-identifiers/` | STATUS 124 (and 144) | pass — TEST_PLAN "SEC-001, SEC-006, SEC-011", "Phase 4B" | n/a (pure validation) |
| SEC-012 | Manifest totals checked only at `MANIFEST_END` and §8.1's 10 s deadline never fired; a transfer's size never compared with its manifest entry or free space | both | Fixed in software (29 Nov 2026) | STATUS 150, 151 (and 155, 156); ADR-013 A1, A2; ADR-023 A8; `vectors/transfer-admission/`, `vectors/manifest-paging-errors/` | STATUS 133, 134 (and 138, 139) | pass — TEST_PLAN "Phase 3C", "Phase 4A" | not run |
| SEC-013 | Wildcard listener binding and unrestricted outbound path (definition below) | both | **OPEN — not started; physical validation required before any decision** | STATUS 170; TEST_PLAN "SEC-013" | STATUS 153 | none — nothing was changed | **REQUIRED** — the finding cannot be decided without it |

### SEC-013 — definition (recorded verbatim, 3 December 2026)

> Control and bulk-transfer listeners bind to wildcard network interfaces on Android and iOS. Outbound connections are also not restricted to the intended local-network path. Cellular, VPN or other unintended interface reachability remains unverified. The finding requires controlled physical-device validation of cellular IPv6 reachability, Wi-Fi, Android hotspot and iOS Personal Hotspot behavior before deciding whether to restrict network paths. Do not implement network-interface restrictions in this batch.

Source check, not a fix: Android's control and bulk listeners bind `InetSocketAddress(0)` (every interface,
dynamic port) in `TlsControlChannel.bind()`; iOS's `NWListener(using:)` is created with no required interface.
Nothing here restricts, or is to restrict, either path until TEST_PLAN "SEC-013" has been run on the phones
and a decision is recorded in an ADR. The integration did not change this.

## Related findings

Defects found while fixing, reviewing, verifying or integrating the SEC findings, and `main`'s own rows that
touch the same code. STATUS §4 is the authority. Reconciled numbers; the security branch's original is in
brackets.

| STATUS | What | Status |
|---|---|---|
| 146, 147 (129, 130) | Phase 3B acceptance: a trusted peer's preemption of an unconfirmed pairing; explicit pairing mode once paired | Fixed in software |
| 152, 153 (135, 136) | Phase 4A: iOS listener identity keyed by a reused id; revocation's `BYE` blocking | Fixed in software |
| 154 (137) | Phase 4A: an iOS test that parked on an unbounded wait | Fixed (test infrastructure) |
| 155, 156 (138, 139) | Phase 4A: SEC-012's remaining manifest and chunk-refusal gaps | Fixed in software |
| 157 (140) | `manifest_*` `ERROR` codes of PROTOCOL §8.1 never sent | **OPEN** — reliability, not security |
| 158 (141) | Local session termination waited on the peer | Fixed in software (ADR-031) |
| 159 (142) | Intermittent, load-sensitive iOS tests | **OPEN** — test reliability |
| 160, 161 (143, 144) | Phase 4B: display-name normalisation differed across platforms; iOS ULID validation | Fixed in software |
| 162 (145) | The two JSON parsers decode some malformed frames differently; no exploitable discrepancy | Recorded, no defect |
| 163 (146) | Vector-generator count misreported | Fixed (verification) |
| 164 (147) | Stopping transmission could wait on the network | Fixed in software (ADR-021 A10) |
| 167 (150) | A promotion racing End Session could create session resources after it | Fixed in software (ADR-031 A1); on the integrated tree the reconnect ladder starts inside the fence through main's synchronous `ReconnectController` (problem 125) |
| 168 (151) | iOS 50-press PTT test synchronisation | Resolved — test defect, production unchanged |
| 169 (152) | A pairing completion could settle — and authenticate — a successor lifetime's unconfirmed pairing | Fixed in software (ADR-031 A2) |
| 170 (153) | SEC-013 | **OPEN** |
| 171 (new) | Integration: a failed `PONG` write retired the connection as a link loss before the peer's buffered `BYE` was read (iOS observed; Android reproduced deterministically) | Fixed in software: iOS in the integration, Android in its acceptance review (5 Dec 2026) |
| 172 (new) | Integration verification: `PromotionShutdownRaceTest` (Android) intermittent under load — a test-collector race (and one unreproduced close-time TLS read on the security tip) | **Fixed (test only)**, integration acceptance review, 5 Dec 2026: an event barrier before the mark; the TLS read not reproduced |
| 122 (main) | Android Keystore TLS signing (`DIGEST_NONE`): no Android build could complete a handshake | Fixed in software; physically confirmed 18 Oct 2026 on `main`'s build; on the integrated tree `KeystoreTlsIdentityTest` passes on the **emulator** only |
| 123 (main) | A failed `PONG` write crashed the Android app | Fixed in software; physically verified 19 Oct 2026 on `main`'s build; narrowed by 171 on both platforms (a failed `PONG` write is counted; the read loop or the keepalive ends the connection) |
| 124 (main) | A pairing completed in `DISCOVERING` never reached `CONNECTED` (ADR-019 A2) | Fixed in software; merged with ADR-019 A3's rows in `vectors/session-gate/` (130 rows) |
| 125 (main) | An inbound promotion left the reconnect ladder running | Fixed in software; integrated with SEC-002 as `connectionPromoted(refillBudget = false)` (ADR-012 A10 point 4) |
| 126 (main) | No *Forget peer* control | Fixed in software; reconciled with SEC-007 (ADR-012 A10) |
| 137 (main) | A stalled write held off the keepalive's loss decision (ADR-007 A3) | Fixed in software (Android); merged with ADR-007 A5's earned liveness |
| 128, 130 (main) | A peer in `ENDING` accepts a new inbound connection; a benign simultaneous reconnect raised a security alert | **OPEN** on `main`. Related code changed in the security line (ADR-031 A1's lifetime fence; ADR-012 A3's unsolicited-refusal alerts), but neither is claimed fixed: neither was re-verified |

Static analysis: detekt's `LargeClass` stays at 700 for every class; `ControlSessionManager` (Android) carries
a temporary class-scoped suppression until problem 18's `PairingController` extraction. The integration did
not raise the threshold.
