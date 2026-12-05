# RideLink — Test Plan

## Security integration additions — *Forget peer* reconciled (3 December 2026) — ADR-012 Amendment A10

The security remediation (SEC-001 to SEC-012) and `origin/main`'s problem 126 both built *Forget peer*. The
product decisions (ADR-012 Amendment A10): Forget is offered **only in `IDLE`** (main), and its outcome is
**memory first** (security). Software only; no wire change and no vector moved. Changed or new regressions:

| Test | Platform / layer | What it proves now |
|---|---|---|
| `SessionCoordinatorForgetPeerTest` (persistence case rewritten) | `:app`, real `SessionCoordinator` | A forget whose write fails returns `NOT_PERSISTED`; the phone is untrusted at once and leaves the list; another phone's record is untouched; a retry returns `FORGOTTEN`, then `NOT_STORED`. (Was: `FAILED`, phone still trusted and listed.) The pairing case writes the pin where PROTOCOL §4.5's exchange does, because the coordinator only `touch`es |
| `FileTrustedPeerStoreForgetTests` (failure case rewritten) | `RideLinkPlatform` | The same contract at the iOS file store: `.notPersisted`, gone from memory, still on disk, and a retry `.forgotten`. (Was: throws, still trusted) |
| `ForgetPeerTrustGateTest` / `ForgetPeerTrustGateTests` case (d) | `:network` / `RideLinkPlatform`, real TLS 1.3 | A pin replaced while the handshake was in flight is refused `pin_mismatch` as `UnsolicitedHandshakeRefused` on the phone that was dialled (ADR-012 A3), with no `PairingRequired` and no `PairingFailed`. (Was: `PairingFailed(pin_mismatch)`) |
| `ForgetPeerSessionRaceTests` case (h) | `RideLinkPlatform`, real TLS 1.3 | The `pin_mismatch` recovery awaits `.unsolicitedHandshakeRefused(pin_mismatch)` on the dialled phone; the rest is unchanged. A refused fence write is `nil`, an admitted one `.forgotten` |
| `ReconnectPolicyTest` / `ReconnectPolicyTests` (one new case each; the problem 125 cases pass `refillBudget = true`) | `:network` / `RideLinkPlatform` | A promotion that does not refill ends the run and leaves the spent budget, which `reset()` refills; a non-refilling promotion still ends a parked run with no attempt and no exhaustion |
| `UiLabelsTest` / `UiPresentationTests` | `:app` / `RideLinkPlatform` | `NOT_PERSISTED` is never worded as done, says the phone may return after a restart and offers *Try again*; `NOT_STORED` says it was already forgotten |
| `PeerRevocationTest` / `PeerRevocationTests` | `:network` / `RideLinkPlatform` | Kept unchanged: the control plane's revocation still ends what a forgotten identity holds. It has no production caller since A10 (Forget is `IDLE`-only) |

**Superseded manual steps.** Phase 3C's manual steps 1 (*Forget while connected*) and 2 (*Forget during a
transfer*), and Phase 4A's manual step 1 (*Forget a phone that has stopped reading*, while connected), below
can no longer be performed: *Forget* is disabled outside `IDLE`. Their replacement is the problem 126 procedure
further down (end the session first, then forget on both phones), plus one check: with a session connected,
*Forget* is disabled and says why. What Phase 4A step 1 measured — that revocation never waits on a peer that
has stopped reading — remains proven at the control plane by `NonCooperativeRevocationTest` /
`NonCooperativeRevocationTests` (real TLS), and its End Session half is Phase 4A's manual step 2, which stands.

### Integration: mechanisms merged from both lines, and what verification found (3–4 December 2026)

Where `main` and the security line changed the same mechanism, both rule sets are kept. These are the
regressions that pin each merge on `security/integration-main`; all pass there in the full suites (STATUS top
entry). Nothing was removed, weakened or given a longer timeout.

| Test | Platform / layer | What it proves on the integrated tree |
|---|---|---|
| `NonCooperativeRevocationTests` (unchanged) | `RideLinkPlatform`, real TLS 1.3 | **STATUS 171.** A peer that writes its clock-burst `PING`s, `BYE` and then closes is seen to end deliberately even when this phone's `PONG` to one of those `PING`s fails: the failure is counted and the read loop reaches the `BYE`. Before the fix (integrated tree, CPU load): 1 failure in 10 runs, and one in a full suite; instrumented, only the failing run had a `PONG` write failure (POSIX 57). After: 40 of 40 loaded runs. Security tip `9c6a564`: 0 of 42 |
| `PongWriteFailureTest` (one new case; the retirement case's bound changed), `NonCooperativeRevocationTest` (assertions unchanged; its stall made an explicit barrier — STATUS §4 problem 174) | `:network`, real TLS 1.3 | **STATUS 171, Android.** *A PONG write failure does not pre-empt a BYE already behind it*: this side's write parks until the peer has written `PING` then `BYE`, then fails; the session must see `LinkLost(BYE)`, `ENDING` and no `RECONNECTING`. Red against the unmodified integrated tree (`LinkLost(NETWORK)`), green after. Problem 123's case now proves the failure is counted, not thrown, and that the keepalive still ends the connection once, as `NETWORK`, within PROTOCOL §1's bound; the stale-failure case is unchanged |
| `KeepaliveLivenessTest[s]`, `PingLedgerVectorTest[s]`, `WriteStallLivenessTest`, `PingWaitersTest` (unchanged) | `:network` / `RideLinkPlatform` | The merged Android keepalive (ADR-007 A3's integration note): earned liveness and one `PING` in flight (A5) together with a timeout over the whole round trip (A3); the waiter is registered with the issue, so an early `PONG` is not lost |
| `PromotionShutdownRaceTest[s]` (10 each; Android gains an event barrier, STATUS 172) | `:network` / `RideLinkPlatform`, real TLS 1.3 | ADR-031 A1's fence on main's synchronous `ReconnectController` (problem 125): the ladder starts inside the fence on both platforms, so the security line's iOS `start(admit:)` was not carried over. Android case (a) was intermittent under load — STATUS 172, a test-collector race, fixed in the test by waiting for the collector to hold the `PairingRequired` emitted before the hold (30 of 30 unloaded, 30 of 30 loaded) |
| `SessionGateVectorTest[s]` (130 rows) | `:network` / `RideLinkPlatform` | `vectors/session-gate/` carries both main's ADR-019 A2 `DISCOVERING` rows and the security line's ADR-019 A3 `UnsolicitedHandshakeRefused` rows; regenerated from the merged generator |
| `BlockingWriteSemanticsTest` (main; records, never asserts) | `:network`, JVM | Its "close first" rows record that the stalled writer had not completed when the test's own blocking wait ended. That is a property of the test's wait: a throwaway probe (not committed) showed the integrated, abortive `close()` releasing a stalled writer within 10 ms on accepted and dialled sockets, with and without a prior cancel |

**MANUAL REQUIRED (STATUS 171; iPhone — DEFERRED, HARDWARE NOT AVAILABLE).** With an iPhone and a second
phone connected and the clock burst running, End Session on the other phone. Expect the iPhone to show the
session ended by the peer and to start **no** reconnect ladder, in each of 10 attempts. The Android half of the
same ordering is now the same pass/fail check (problem 171's Android fix): on the OnePlus against a second
Android phone, in each of 10 peer End Sessions the OnePlus shows the session ended by the peer and starts no
reconnect ladder.

### Consolidated physical order for the integrated build

Nothing on the integrated branch has run on a phone. When it is installed (`tools/sideload/android.sh`, with
its provenance record), run in this order, recording each in `docs/test-results/`:

1. **Baseline on two Android phones** (OnePlus Nord 5 + a second Android phone): first pairing (problem 122's
   Keystore handshake, `DIGEST_NONE`), trusted reconnect, problem 124 (pairing on the peer's dial), problem 125
   (the ladder ends at an inbound promotion), problem 123 (no crash on link drops), problem 129 (End intercom).
2. **Forget** (ADR-012 A10): with a session connected, *Forget* is disabled and says why; then the problem 126
   procedure (end the session, forget on both phones, re-pair with six digits); Phase 3C manual 3–4.
3. **Admission and pairing policy**: Phase 3B manual steps; SEC-002…SEC-005's Android rows.
4. **Termination and transmission**: Phase 4A manual 2, Phase 5B.1 manual, problem 164 manual 1, Phase 5B.3
   manual 1–3, pairing-completion manual 1, and the STATUS 171 Android check above.
5. **Metadata and media controls**: Phase 5B.2 items 1–9 (helmet rows when a helmet unit is available).
6. **SEC-013**: its matrix, rows 1–4. Nothing is restricted until an ADR decides it.
7. **iPhone rows** — SEC-006, Phase 4B, STATUS 171's iPhone check, SEC-013 row 5 and every pair row: DEFERRED —
   HARDWARE NOT AVAILABLE.

## SEC-013 — network-path exposure: physical validation required (STATUS problem 170; OPEN)

> Control and bulk-transfer listeners bind to wildcard network interfaces on Android and iOS. Outbound connections are also not restricted to the intended local-network path. Cellular, VPN or other unintended interface reachability remains unverified. The finding requires controlled physical-device validation of cellular IPv6 reachability, Wi-Fi, Android hotspot and iOS Personal Hotspot behavior before deciding whether to restrict network paths. Do not implement network-interface restrictions in this batch.

Nothing is to be restricted until this matrix has been run and a decision is recorded in an ADR. Software
cannot answer it: which interfaces carry RideLink's listeners and dials depends on the carrier, the phone's
routing, any VPN, and each hotspot implementation.

**Privacy for the record:** never write a phone's public or carrier address, a network name, or a location into
the repository. Record addresses as their scope and first hextet only (e.g. "global `2409:…`", "link-local").

**MANUAL REQUIRED — record results in `docs/test-results/sec013-network-paths-<date>.md`.** None has been run.

For every row, record: the phone's addresses per interface (Android: `adb shell ip -br addr`), the control and
bulk listener ports (diagnostics export), the route the phone uses to reach the peer (Android: `adb shell ip
route get <peer-address>`), and the result of each probe below — TCP connect only, then stop: never complete a
TLS handshake or a pairing from a probe host.

| # | Path | Set-up | Probe | Records |
|---|---|---|---|---|
| 1 | **Cellular IPv6** | OnePlus on mobile data with Wi-Fi **off**, RideLink discovering; a probe host with IPv6 on a *different* network | from the probe host, a TCP connect to the phone's global cellular IPv6 address on the control port and on a live bulk port | whether the connect succeeds, is refused or times out; repeat with Wi-Fi **on** (both interfaces up) |
| 2 | **Wi-Fi (shared AP)** | both phones on one AP — the intended path | a third device on the same AP connects to the listener; the phones pair and transfer | that the intended path works; which interface the dial used |
| 3 | **Wi-Fi + VPN** | as 2, with a VPN app active on the OnePlus | as 2, plus the route to the peer | whether discovery, the listener and the outbound dial use the Wi-Fi interface or the VPN's |
| 4 | **Android hotspot** | the OnePlus hosts a hotspot; the other phone joins it; mobile data stays on | as 2 from a third device on the hotspot; and probe 1 against the hotspot host's cellular address | whether the session uses the hotspot interface only, and whether the cellular address is reachable meanwhile |
| 5 | **iOS Personal Hotspot** | the iPhone hosts; the OnePlus joins | as 4 | **DEFERRED — HARDWARE NOT AVAILABLE** |

**Decision input, not a pass/fail:** each row's result feeds the ADR that decides whether to restrict listeners
or dials to the intended local-network path. Until then SEC-013 stays OPEN.

## Pairing-completion ownership — STATUS problem 169, ADR-031 Amendment A2 (3 December 2026)

A pairing completion settles only its own exchange, connection, pending activation and listening lifetime.
Real TLS 1.3 over loopback; a completion is parked at a test-only `LifecycleProbe` point (Android
`PAIRING_DECISION`, a thread hold before the local decision is applied; iOS `pairingResultWritten`, a parked
continuation after the pin and the `PAIR_RESULT` write, where the actor suspends anyway) while End Session and,
where named, a successor pairing run. Six digits are asserted as booleans and never printed.

| Test | Parked completion, then | Expected | Detected the defect (pre-fix) |
|---|---|---|---|
| Android `a stale confirmed completion persists its pin and never touches the successor's pairing` | both users confirmed B; End Session; lifetime 2 opens pairing mode and pairs B again; release | B's pin persists; nothing announced; successor not authenticated, prompt and pairing mode untouched; then the successor's own pairing completes: `[PairingSucceeded, Connected]`, generation 1 | `[PairingSucceeded, Connected]` from the stale completion: the successor's unconfirmed pairing authenticated |
| Android `a confirmed completion that loses the race with End Session …` | `beginShutdown()`; release | pin persists; nothing announced; no live generation; `ENDED`; no prompt; nothing survives `shutdown()` | `[PairingSucceeded]` after End |
| Android `a stale rejection never clears the successor's …` | "They differ" parked; End Session; lifetime 2 pairs; release | nothing announced; successor's prompt and pairing mode untouched; no pin; successor still completes (generation 1) | `[PairingFailed]` in the successor, and its pending activation cleared |
| iOS `testAStaleConfirmedCompletionPersistsItsPinAndNeverTouchesTheSuccessorsPairing` | B confirmed both ways (pin written, `PAIR_RESULT` written); End Session; lifetime 2 opens pairing mode and pairs C; release | as the first Android row, with C: C has no pin until both users confirm it | `[pairingSucceeded, connected]`, the successor authenticated at generation 1, its prompt and pairing mode cleared |
| iOS `testAConfirmedCompletionThatLosesTheRaceWithEndSessionPersistsItsPinAndAnnouncesNothing` | `retireAuthority()` + `beginShutdown()`; release | as the second Android row | `[pairingSucceeded]` after End |

iOS has no stale-rejection row: its `failPairing` callers reach it with no suspension since their own checks,
so the ownership proof there is a mirror (ADR-031 A2). Re-run green beside these: `PromotionShutdownRaceTest[s]`,
`PairingSessionIntegrationTest[s]`, `RetiredConnectionPairingTest[s]`, `PeerRevocationTest[s]`,
`ExplicitPairingModeTest[s]`, `UnsolicitedPairingTest[s]`; iOS also `PairingSessionOrderingTests` and
`NonCooperativeRevocationTests`.

**MANUAL REQUIRED — record results in `docs/test-results/`.** Not run.

1. **End Session while confirming a first pairing** [OnePlus + second Android phone]. Start a first pairing;
   on the OnePlus press Confirm and End Session as close together as possible, 10 times; then start discovery
   again and pair a *different* phone (or the same one after Forget), with "Pair a new phone" where a trusted
   phone is stored. Expect: the new pairing shows its own six digits and stays on them until both users
   answer — never a jump to connected, never a vanished prompt. The diagnostics export shows no
   `PairingSucceeded`/`Connected` after End. Whether the first phone ends up paired depends only on whether
   both users had confirmed it. The iPhone half is **DEFERRED — HARDWARE NOT AVAILABLE**.

## Phase 5B.3 session lifecycle and PTT stability — STATUS problems 167 and 168 (3 December 2026)

### Problem 167 — nothing is created in a listening lifetime after End Session (ADR-031 Amendment A1)

Deterministic barrier regressions: `PromotionShutdownRaceTest` (Android, 10) and `PromotionShutdownRaceTests`
(iOS, 10). Each holds a real promotion — real TLS 1.3, real handshake, loopback — at a named
`LifecycleProbe` point (a thread hold for a synchronous point; a parked continuation where the production code
suspends anyway) and runs End Session against it: `beginShutdown()` / `retireAuthority()`, then, where named,
a transport failure or a revocation. Every case then asserts that nothing survives: no keepalive or clock loop,
no held `PING` or waiter, no live generation, no pairing prompt (Android also: no active socket), nothing announced after
retirement except one `LinkLost(USER_ENDED)`, `shutdown()` within 3 s. The prompt is asserted as a boolean and
is never printed. The last column is what the same tests reported against the unmodified 5B.2 sources.

| Held at | Then | Detected the defect (pre-fix) |
|---|---|---|
| slot decided, trusted peer | End; then a legitimate session in a fresh lifetime gets generation 1 | Android: `PeerTrusted` after End. iOS: `peerTrusted` after retirement, a keepalive started, and the next lifetime's session given generation 2 |
| slot decided, pairing | End | Android: `PairingFailed(internal)` after End. iOS: `pairingRequired` after retirement, the prompt left on screen, a keepalive started |
| inside registration, trusted / pairing (iOS: trusted) | End (blocks on the fence until registration completes) | Android: a keepalive started after End, in both. iOS: `peerTrusted` after retirement |
| activation installed, peer not reading | End; order must be `PeerTrusted`, `Connected`, `LinkLost(USER_ENDED)` | Android: `Connected` after `LinkLost(USER_ENDED)`. iOS: `connected` after retirement |
| iOS only: pairing begun (the suspension after `beginPairing`) | End | a keepalive started after End |
| slot decided | End + a transport failure | both: `PeerTrusted` after End |
| slot decided | End + revocation (`forget` → `FORGOTTEN`, then `revokePeer`) | both: the revoked peer announced `PeerTrusted` after End |
| promotion entered in lifetime L1 | End L1, `startListening` L2, resume; then a legitimate L2 session gets generation 1 | both: L1's promotion announced `PeerTrusted` and `Connected` in L2. iOS: L2's own session then never authenticated |
| reconnect admitted | retirement | Android: 2 dials after End. iOS: 1 rung |
| iOS only: ladder hand-over (`reconnectStarting`) | retirement + `beginShutdown`'s `cancel()` inside the hop | a rung ran after End (`reconnectCount` 1): the cancel had landed before `start` |
| Android only: keepalive ownership (unit) | `startClockSync` / `PING` for a socket that is not the keepalive's | a clock loop ran for a non-owner socket |

Existing regressions re-run unchanged and green: problem 158's `AuthoritativeSessionTerminationTest[s]`,
`KeepaliveLivenessTest[s]`, `PingLedgerVectorTest[s]`, `StalledPeerTerminationTest[s]`,
`SessionCoordinatorNonCooperativeEndTest`; problem 164's `TransmissionStopUnderStalledWriteTest[s]`,
`VoiceControllerTransmissionStopTest[s]`; Phase 4A's `PeerRevocationTest[s]` and
`NonCooperativeRevocationTest[s]`; `PairingSessionIntegrationTest[s]`.

### Problem 168 — the iOS 50-press PTT test's synchronisation (a test defect; production unchanged)

| Test | Proves | Detected the defect |
|---|---|---|
| `VoiceControllerIntercomTests.testFiftyPttPressesNeverReopenOrCloseTheCaptureDevice` (corrected) | each press and each release is awaited to **completion** — the engine's track state, the count of `VOICE_STATE` `mic_muted` edges on the wire, and the published diagnostics all agree — before the next edge; after every release the track is still silent once the controller has gone quiet; capture opened once, closed never; ≥ 50 enables; no rebuild | the old loop matched a write by name in a log it then cleared; since problem 164 a release usually writes twice, so a stale second write satisfied the next wait, and the next press was offered before the release had been reduced |
| `testAReleaseAndPressCoalescedWhileTheConsumerIsParkedInAnEnableLeaveTheLatestIntent` (new, deterministic) | with the consumer parked inside a press's enable, a release and a fresh press coalesce: the parked enable lands and nothing follows (latest intent: held). Then the privacy half: a release offered during a parked enable leaves the track silent, the last write a mute | — (pins the interleaving the old loop tripped over; green against the unmodified production source) |

Stress: see STATUS §4 problem 168 for every run count, normal and under CPU load.

**MANUAL REQUIRED — record results in `docs/test-results/`.** None of these has been run.

1. **End Session during connection setup** [OnePlus + second Android phone]. Start discovery on both, and
   press End Session on one at the moment the other connects, in each of: first pairing (before and during
   the six-digit screen) and trusted reconnect. Repeat 10 times each. Expect the ending phone to reach the
   idle screen within ~1 s every time, to show no pairing screen afterwards, and the diagnostics export to
   show no keepalive activity after End. The other phone sees the session end (BYE or keepalive loss) and
   never `CONNECTED`.
2. **End Session during a reconnect** [as 1]. Turn the other phone's Wi-Fi off; while the ending phone shows
   reconnecting, press End Session. Turn Wi-Fi back on. Expect no reconnect and no dial afterwards
   (diagnostics export).
3. **PTT hammering** [OnePlus + helmet unit + second phone with the intercom live]. 100 quick press/release
   cycles of the helmet PTT and of the on-screen PTT. Expect the peer to hear only while held, the outbound
   indicator to follow every edge, and the capture device never to reopen (diagnostics export). The iPhone
   half is **DEFERRED — HARDWARE NOT AVAILABLE**.

## Phase 5B.2 metadata privacy and secure playback controls — SEC-008 and SEC-010, STATUS problems 165 and 166 (2 December 2026)

### SEC-008 — `HELLO` carries no device metadata (ADR-012 Amendment A9, PROTOCOL §4.1, problem 165)

`protocol/vectors/hello/` is a generated set (`tools/generate_hello_vectors.py`, an independent
transcription): 2 outgoing rows (fixed inputs → the exact payload) and 22 incoming rows (current and v1
`HELLO`s with and without the removed fields, unknown fields, missing/invalid required fields, pin
decisions → the acceptor's verdict). Android class / iOS class. The last column is what the same tests
reported against the pre-fix sources.

| Area | Test | Proves | Detected the defect |
|---|---|---|---|
| Builder | `HelloShapeVectorTest` / `HelloShapeVectorTests` — the builder case | for each outgoing row the `HELLO` builder's payload is exactly the vector's five fields | pre-fix: red on both (nine fields: `display_name`, `platform`, `os_version`, `app_version` too) |
| Production initiator | — the initiator case | the real `performAsInitiator` over a loopback socket writes a `HELLO` whose key set is exactly `fields.hello_payload`, carrying none of `fields.removed_from_hello` and no device name anywhere in the frame, with `session_id_proposal` equal to the envelope's | pre-fix: red on both |
| Incoming, current and legacy | — the incoming case (22 rows) | the real `performAsAcceptor` gives every row the vector's verdict — `HELLO_ACK` payload, success fields and pin decision, or the refusal's error code, or a close — whether or not the metadata is present | pre-fix: green on both (the compatibility half: the change is outgoing only) |
| The confirmed name still arrives | `PairingSessionIntegrationTest` / `PairingSessionIntegrationTests` (+1 assertion each; Android +1 case for STATUS §4 problem 175: the initiator's `PAIR_REQUEST` held at a lifecycle probe while both users confirm — the acceptor must still store the initiator's name, so `PAIR_CONFIRM` waits for `PAIR_REQUEST`; red 3/3 without the wait) | after both users confirm, the acceptor's trusted-peer record carries the initiator's name, which now travels only in `PAIR_REQUEST`. The initiator, which PROTOCOL §4.5 sends no name, stores the acceptor's `peer_id`. A random `conn_tiebreak` picks the initiator, so the assertion names both outcomes exactly | — (guard; unchanged behaviour). Its first version expected a name on both records and failed in the first full Android run. A wait for the name then turned that into a deterministic timeout. The one-directional `PAIR_REQUEST` is pre-existing and recorded in STATUS problem 165 |
| First pairing, trusted reconnect, explicit pairing mode, revocation and re-pairing | existing `PairingSessionIntegrationTest[s]`, `ExplicitPairingModeTest[s]`, `PeerRevocationTest[s]`, `NonCooperativeRevocationTest[s]`, `PingRaceAndReconnectTest[s]`, `RetiredConnectionPairingTest[s]`, `UnsolicitedPairingTest[s]` | every one runs the real handshake, so every one now runs the new `HELLO` | unchanged and green |

### SEC-010 — external media controls (ADR-022 Amendment A2, CLAUDE.md rule 34, problem 166; Android only)

| Area | Test | Proves | Detected the defect |
|---|---|---|---|
| Exhaustive refusal | `MusicSessionPlayerTest` — every mutating method is overridden | reflection over Media3 1.11.0's `Player`: no mutator falls through `ForwardingPlayer` | pre-fix: red (speed, repeat, shuffle, volume, media items, prepare, release, … fell through) |
| Routing | — no external command reaches the real player | every mutator against a recording real player at a fixed position: the real player receives nothing; each supported command is exactly one transport call (table in ADR-022 A2) | pre-fix: red |
| Stop, FF/RW, `setPlayWhenReady`, other items | — four cases | Stop → `pause`; fast-forward/rewind → `seek` by the player's own increments, clamped; `setPlayWhenReady` → play/pause; a seek to another media item is refused | pre-fix: red (Stop, FF/RW and `setPlayWhenReady` reached the player; the other-item seek was re-aimed at the current item) |
| Media3's Play sequences | — Play from IDLE and ENDED | `Util.handlePlayButtonAction` on the wrapper: IDLE → `[play]` (no prepare), ENDED → `[seek(0), play]`, READY → `[play]` | pre-fix: red (prepare reached the player) |
| Offered commands | — availability | all real commands offered → exactly `GRANTABLE`; none → only next/previous; the blocked list never | pre-fix: red (every real command offered) |
| Listener forwarding | — every listener event | every `Player.Listener` callback reaches the session exactly as through a plain `ForwardingPlayer`, except `onAvailableCommandsChanged` (filtered); `removeListener` removes what `addListener` added | — (guards this change's wrapper; it caught two defects in its own draft: Kotlin `by` forwarded none of the 37 Java default callbacks, and a fresh wrapper per call leaked the session's listener past `release()`) |
| The real app | `MusicSessionExternalControlTest` (instrumented, API 36 emulator) | the real `MediaSession`, reached through the token on the posted notification by a Media3 controller, a platform controller and media keys. **(A)** with a stand-in synchronised gate: 24 transport commands (11 Media3, 6 platform, 7 keys incl. STOP, FAST_FORWARD, REWIND, PLAY_PAUSE) each reach the gate exactly once and the real `ExoPlayer` (state, position, item, speed, repeat, shuffle, volume) does not change; speed, repeat, shuffle, volume, device volume, media items and prepare from both controllers change nothing; Play from ENDED (a follower holding the ended track) is `[seek(0), play]` and from IDLE `[play]`, the player never prepared; the controller is offered nothing beyond `GRANTABLE` (and Media3's own controller-local `COMMAND_RELEASE`) and the platform `PlaybackState` lacks speed, repeat, shuffle, prepare and play-from actions. **(B)** standalone: controller Play, a PAUSE key while playing, a PLAY key and Stop drive the real player; Stop pauses without going IDLE and keeps the queue position; the coexistence gain (set through ADR-027's owner) and the drift rate survive every external command; after the queue ends the session is released, the in-app Play restarts from the top, and the re-created session offers transport only and pauses through the coordinator | pre-fix (the 4104e81 wrapper, no callback): red — offered `PREPARE`, `SEEK_TO_MEDIA_ITEM`, `SET_SPEED_AND_PITCH`, `SET_SHUFFLE_MODE`, `SET_REPEAT_MODE`, `SET_PLAYLIST_METADATA`, `CHANGE_MEDIA_ITEMS`, `SET_VOLUME`, `SET_VIDEO_SURFACE`, `SET_TRACK_SELECTION_PARAMETERS`, `SET_MEDIA_ITEM`, `SET_AUDIO_ATTRIBUTES`; with that assertion skipped, a controller's Stop never reached the coordinator. After: 4 of 4 runs green |

**Found during this phase's verification, not part of it (STATUS problem 167, open).**
`PairingSessionIntegrationTest > StartRide is refused while the session is still pairing` hung once (23 min,
killed) in `a.shutdown()`. A keepalive that `promote` started after `beginShutdown()` was joined by
`awaitStopped()`, and the test's per-read clock stretches the keepalive's 6 s silence verdict to about an
hour. This is pre-existing 5B.1 code that SEC-008 and SEC-010 do not touch. It is not fixed and needs
approval. Until it is fixed, run the network suite under a Gradle test timeout, so that a recurrence fails
rather than hangs.
**Fixed in Phase 5B.3** (above; ADR-031 Amendment A1).

**Not automated, recorded honestly.** No real synchronised session runs in the instrumented test (the gate
is a stand-in; the real gate's answer is `SyncPlaybackTransportOwnershipTest`). No live intercom duck (no
authenticated peer on the emulator; the duck multipliers are `vectors/coexistence/`). Nothing SystemUI
draws, nothing a helmet sends, nothing audible.

**MANUAL REQUIRED — record results in `docs/test-results/`.** Hardware for each check is given in brackets.
Rows needing the second phone are **PENDING — AUTHENTICATED PEER UNAVAILABLE** until one is available.
Every iPhone row is **DEFERRED — HARDWARE NOT AVAILABLE**. None of these has been run.

1. **Lock screen and media card, standalone** [OnePlus Nord 5]. Play a queue of three tracks. From the lock
   screen and from the shade's media card, use play, pause, next, previous and the seek bar. Expect each to
   act exactly as the in-app control does. Expect no speed, repeat or shuffle control on the card. If a
   Stop control is shown, it pauses, keeps the position, and the card stays.
2. **Helmet buttons, standalone** [OnePlus + helmet unit]. Single press is play/pause. Multi-press is
   next/previous. If the unit sends fast-forward/rewind on a long press, it seeks 15 s forward or 5 s
   back. Helmet volume changes the listening level, and after it RideLink's own volume slider is unchanged.
   Record which keys the unit actually sends (diagnostics export).
3. **Every transport command during a synchronised ride** [OnePlus + second Android phone]. Run it on
   each phone in turn, once as leader and once as follower. From the lock screen and from the helmet, use
   play, pause, Stop, the seek bar, fast-forward/rewind, next and previous. Expect the other phone to
   follow every command. Stop pauses both phones and keeps the position. Nothing changes one phone alone.
   Record alignment after each command against TEST_PLAN §5.2.
4. **Play at the end of a track while following** [as 3]. On the follower, at the moment a track ends and
   before the leader's next track starts, press Play on the lock screen. Expect the ended track to replay
   on both phones, or the leader's next track to start on both. Never one phone alone.
5. **Drift correction is untouched** [as 3]. During a long synchronised ride, with diagnostics showing a
   rate nudge in force, press lock-screen and helmet controls. Expect the rate to return to exactly 1.0
   when correction ends, and no external control to change it.
6. **Ducking is untouched** [OnePlus + second phone + helmet unit; the intercom needs the authenticated
   peer]. With the intercom live and music ducked, use lock-screen and helmet play/pause/seek and helmet
   volume. Expect the duck level and its restoration to be unchanged. Volume changes only the listening
   level.
7. **Pairing and reconnect after the HELLO change** [OnePlus + second Android phone; the iPhone pair is
   deferred].
   - First pairing: the phone that accepted the connection shows the other's name on its confirmation
     screen, and in its trusted list afterwards. The phone that dialled shows no name, and lists the
     other phone by its peer ID. That is PROTOCOL §4.5's one-directional `PAIR_REQUEST`. It is
     pre-existing (STATUS problem 165), so expect the same on the build before this change. Record which
     phone showed which.
   - Trusted reconnect: End Session, then reconnect without a code. Also turn Wi-Fi off and on mid-session.
   - With a peer stored: a third phone (or a reset second phone) is refused unless "Pair a new phone" is
     open.
   - Forget the peer, then re-pair with six digits.
8. **Mixed builds** [two Android phones, one on the build before this change]. Pair and reconnect in both
   directions. A v1 `HELLO` still carrying the removed metadata, and one without it, must both be accepted.
9. **A third-party controller** [OnePlus; optional]. A media-controller app granted notification access
   offers transport only and cannot change speed, repeat, shuffle or the queue.

## Phase 5B.1 acceptance review — stopping transmission never waits on the network — STATUS problem 164 (2 December 2026)

ADR-021 Amendment A10. The stop cases were written first and run against the unmodified sources; the last
column is what they reported. Android class / iOS class.

| Area | Test | Proves | Detected the defect |
|---|---|---|---|
| PTT release, Mute, under a stalled write | `TransmissionStopUnderStalledWriteTest` (4) / `TransmissionStopUnderStalledWriteTests` (4) | real TLS 1.3, the real relay, a trusted peer that stopped reading, the voice consumer parked ≥ 1 s in the press's own `VOICE_STATE`: a **PTT release** and a **Mute** (PTT held) disable the outbound track within 100 ms — Android before the call returns — with the consumer still parked, the session still authenticated and the capture device untouched; under **Mode A** Mute does the same and backgrounding (a PTT "release") does **not** cut continuous transmission; when the parked write finally completes nothing re-enables the track, the release's `VOICE_STATE` (`mic_muted: true`) reaches the peer, and ordinary press/release still work | pre-fix: the three stop cases red on both platforms — track enabled 3.7–3.9 s (Android) / 4.6–4.9 s (iOS) after the stop, ended only by the keepalive verdict; the catch-up case green on both (compatibility half) |
| The orderings timing cannot force, and late inputs | `VoiceControllerTransmissionStopTest` (3) / `VoiceControllerTransmissionStopTests` (3) | with the consumer parked by the recording transport: a release offered **during** the press's own track enable leaves the track silent; a release the mailbox coalesces away under a re-press leaves the track silent while parked (the fast path never enables) and transmitting once the consumer catches up; after the controller has shut down (End Session), a late PTT press, un-mute, peer `VOICE_STATE`, engine callback or Start enables nothing, sends nothing and reopens nothing | pre-fix: the two ordering cases red on both platforms; a mutant without the consumer's re-assertion turns the coalesced re-press case red on both; the late-input case is a guard for the new producer-side path |
| Projection input | `IntercomCommandMailboxTest` / `IntercomCommandMailboxTests` — `pending is the poll order and removes nothing` | `pending` is exactly what `poll` drains, in order, and reading it changes nothing | — (new accessor) |

**Measured here:** the outbound track's enabled flag on a fake engine, separately from the control message
that announces it. **Not measured:** that the peer stops hearing this phone (no real media path between two
phones in any automated test). **MANUAL REQUIRED (DEFERRED — HARDWARE NOT AVAILABLE for the pair):**

1. **PTT release against a peer that has stopped reading.** As Phase 5B.1 manual 1, but release PTT (and,
   separately, tap Mute) instead of End: B must stop hearing A within a fraction of a second while the session
   is still shown connected; record how long B still hears A.

## Phase 5B.1 secure session termination and keepalive — STATUS problem 158 (1 December 2026)

ADR-031 (and ADR-026 A1, ADR-012 A8, ADR-007 A5). Every network case runs over real TLS 1.3 with real
identity keys and a real monotonic clock (the phone under test's clock slowed tenfold where its own
keepalive must not end the session inside the measured window). Android class / iOS class. The last column
is what the same tests reported when run against the **unmodified pre-fix sources** (a scratch copy of the
working tree taken before any change; the tests marked † use only APIs that existed then).

| Area | Test | Proves | Detected the defect |
|---|---|---|---|
| End Session (b) | † `StalledPeerTerminationTest` / `StalledPeerTerminationTests` (2 each) | with a peer that neither reads nor writes and a session coroutine parked in a stalled relay write (Phase 5A probe B1), End Session releases that writer within 500 ms — inside the 1 s `BYE` deadline — retires authority, closes the socket, and announces exactly one `LinkLost(USER_ENDED)` naming the ended generation | pre-fix: both red on both platforms (writer still blocked at 500 ms; no boundary at all) |
| End Session, end to end | † `SessionCoordinatorNonCooperativeEndTest` (Android) | the real `SessionCoordinator`, real control manager and real voice relay over Conscrypt TLS; intercom started; the peer stops reading; traffic stalls the send path; PTT parks the voice consumer in a `VOICE_STATE`; **End**: authority retired on return, capture released < 500 ms, the transfer/playback boundary announced, foreground service stopped once, `IDLE` reached, trusted peer still stored | pre-fix: red — capture still open at 500 ms, authority not retired, no boundary, `IDLE` not reached in 5 s |
| End Session, fix shape | `AuthoritativeSessionTerminationTest` (9) / `AuthoritativeSessionTerminationTests` (8) | synchronous retirement (generation reported, live generation and peer SPKI null, `currentAuthGeneration` unchanged); a voice controller parked in a stalled send releases capture as soon as authority is retired and its closing `VOICE_STATE` is refused, not written; End racing a transport failure announces exactly one boundary (12 / 8 rounds, plus the deterministic reverse ordering); repeated and concurrent End sends one `BYE` and announces once; a promotion after End and a ladder started after End cannot reactivate it; End during a reconnect stops the ladder; a cooperative peer gets the `BYE` and a later legitimate session authenticates with a fresh generation; a bulk token stops validating the instant End retires the session; the record slot/box refuses and retires a late install | — (post-fix API) |
| Keepalive (a1, a2) | † `KeepaliveLivenessTest` (6) / `KeepaliveLivenessTests` (5) | a peer that never answers is lost (~6–7 s); **unsolicited** `PONG`s and **one valid `PONG` replayed** no longer keep it alive; (Android) a keepalive `PING` stuck behind a stalled write no longer wedges detection; matched `PONG`s keep the session; a `PONG` later than the waiter's timeout but inside 6 s (2.5 s Android, 4 s iOS) still keeps a live link | pre-fix: unsolicited, replay and (Android) wedge red on both platforms; never-answered, matched and delayed green on both — the compatibility half |
| `PONG` correlation | `PingLedgerVectorTest` / `PingLedgerVectorTests` over `vectors/keepalive/` (13 cases, independent Python generator) | the pure rule both phones apply: matched once, duplicates/replays/unsolicited/near-miss refused, 6 s inclusive retention, bumping, out-of-order, clear, expiry, 32-entry bound | — (new table) |
| Updated tests | `MalformedPingPongTest[s]`, `RetiredSessionProvenanceTest[s]` (one case each) | the "valid `PONG`" now answers a `PING` the phone under test actually sent | these two cases encoded the defect (a `PONG` answering nothing counted) and were the only existing tests to fail after the fix; updated, not deleted |
| Phase 4A | `NonCooperativeRevocationTest[s]`, `PeerRevocationTest[s]` (unchanged) | revocation still never waits on the forgotten phone; the cooperative cases still pass | — (still green) |

**Not automated, recorded honestly:** iOS `SessionCoordinator.retireSession` (app target, no test bundle —
STATUS §4 problem 22); its exact sequence — `retireAuthority()`, `requestStop()`, `shutdown()` in parallel,
voice shutdown — is what the iOS voice case above runs against real components. The JVM's Conscrypt
stands in for Android's own TLS stack; over the JDK's SunJSSE, `close()` behind a stalled writer was
measured to wait ~4.8 s (only `IDLE` waited; capture, authority and the boundary did not).

**MANUAL REQUIRED (the pair is DEFERRED — HARDWARE NOT AVAILABLE; the Android rows can run on the OnePlus
against a second Android phone).** Record results in `docs/test-results/`.

1. **End Session against a peer that has stopped reading, with the intercom live.** On B, a debug build
   that stops reading its control connection (or a phone frozen in the debugger) while connected; on A,
   start the intercom, hold PTT, then tap End. Expect: A's microphone indicator off and the ride
   notification gone within about a second; A back at the idle screen within about a second; B's paired
   status still present on A.
2. **End Session against a reading peer.** B normal; on A tap End: B shows the session ended (not
   "reconnecting") at once; reconnecting from either phone afterwards authenticates without a code.
3. **Keepalive against a frozen peer.** Freeze B mid-session without ending it; A should show the link
   lost within about 8 s and begin reconnecting.
4. **Slow link.** Over a congested hotspot (round trips of 2–5 s), the session must stay connected.
5. **Does the peer stop hearing A?** With B listening on the helmet unit and A in Mode A (open mic), tap
   End on A and record how long B still hears A. This is the only measurement that can support a claim
   about the peer's audio; none exists today.

## Phase 4B cross-platform protocol consistency — display names, ULID identifiers, parser differences (1 December 2026)

P1 (ADR-012 Amendment A7), P2 (PROTOCOL §2 "ULIDs mean ASCII"), P3 (ADR-006 Amendment A2, documentation
only), P5 (documentation and vector verification). The vectors were written first and run against the
unchanged sources; the last column is what they reported then.

| Finding | Test | Proves | Detected the weakness |
|---|---|---|---|
| P1 | `display-name/` vectors, 60 → 69 rows — `DisplayNameVectorTest` / `DisplayNameVectorTests` | no Unicode normalisation: decomposed letters, the Angstrom/Kelvin/Ohm singletons and a CJK compatibility ideograph kept as sent; a removed ZWSP does not make an accent compose; the review's divergent inputs (U+0F73 with other marks, old-Hangul U+1101 U+1176, Unicode 16 marks, U+1D15E) kept scalar for scalar; a decomposed name counts every scalar toward 64. Every row is also checked idempotent on both platforms, and the generator checks `sanitize(expect) == expect` | pre-fix sources: Android 11 rows red; iOS 12 rows red, 3 of them also red on the idempotency assertion; `p1-old-hangul-jamo-not-composed` red on iOS only (Foundation composed it into U+B098) |
| P1 | Differential fuzz of the real `DisplayNamePolicy` on both platforms (the review's harness; scratchpad, not in the repo) | Kotlin and Swift outputs identical and idempotent; the generator's Python transcription agrees; no output holds a removed or space-like scalar, a leading/trailing/double space, or more than 64 scalars | pre-fix: 17 175/80 000 and 22 279/100 000 divergent, Swift non-idempotent on 4 302 and 6 010, Kotlin on 0 (the review's figures, reproduced exactly). Post-fix: 0 divergent and 0 non-idempotent on 355 799 inputs (the three sets plus a fresh 150 000); 0 invariant violations |
| P2 | `ulid-identifiers/` vectors, 116 rows (new) — `UlidIdentifierVectorTest` / `UlidIdentifierVectorTests` | `manifest_id`, `transfer_id`, `queue_item_id` (`phase5IsUlid`) and a whole `TRANSFER_OFFER` accept exactly 26 ASCII uppercase Crockford characters and refuse lowercase, I/L/O/U, wrong length, trailing LF, CRLF, fullwidth, Cyrillic/Greek/mathematical look-alikes, a combining mark, NUL, space and U+212A | pre-fix sources: iOS 4 rows red (`*-kelvin-sign-rejected`, one per kind); Android green (its regex was already ASCII) |
| P2 | `testCharacterEqualityIsCanonicalEquivalenceWhichIsWhyTheCheckIsByteBased` (iOS) | pins the Swift behaviour that caused P2 (`Character("\u{212A}") == "K"`), so the byte-based check's reason stays visible | — (documents a platform fact) |
| P3 | `GuardProbe` + the review's 85-frame `EnvelopeCodec` differential (scratchpad) | SEC-001's depth bound holds against both parsers' leniencies: every depth row identical on both platforms; eight probes aimed at Android's unquoted literals (a literal ending in `\` or `"`, an unquoted key with `\"`, comment-like and single-quoted literals, each before 4 000 levels) return `malformed_frame` on a 256 KiB stack | — (no defect: 29 of 85 malformed frames decode differently, as the review found; recorded in ADR-006 Amendment A2) |
| P5 | `tools/check_vector_generators.sh` (new; CI job `vectors`) | every `tools/generate_*_vectors.py` — discovered by name — reproduces `protocol/vectors/` byte for byte, and no vector file outside the five hand-maintained sets lacks a generator | a hand-edited vector row → red; a deleted generator with its JSON left behind → red ("Only in …"). Phase 4A's "all 21 generators" had run 21 of the 26 that existed: `bulk_framing`, `manifest`, `manifest_paging`, `resync` and `transfer_fsm` were never re-run (all five reproduce) |

**No interoperability change:** every valid identifier and every name a current build produces is accepted and
displayed exactly as before (an A3-sanitised name is a fixed point of A5's rule). The cross-platform gate
(`tools/crossplatform/run.sh`) exercises real `manifest_id`/`transfer_id`/`queue_item_id` values end to end.

**MANUAL REQUIRED (no iPhone — DEFERRED, HARDWARE NOT AVAILABLE):** pair with a phone whose name contains
decomposed Latin, Hangul, Tamil, Persian (ZWNJ) and an emoji ZWJ sequence, and check both UIs show it the
same and unclipped below 64 scalars. Android's on-device ICU no longer matters to this rule.

## Phase 4A targeted corrections — listener identity, non-blocking revocation, test-suite hangs, manifest resources (1 December 2026)

N1 (ADR-030 Amendment A3), N2 (ADR-012 Amendment A6), N3 (test infrastructure), P4 (ADR-013 Amendment A2;
SEC-012's transfer half). Android class / iOS class. The last column is what went red when the defect was
restored: either the same tests run against the pre-fix sources (from the out-of-repo backup), or a
scripted single-point mutation of the fix, restored byte-identically afterwards.

| Finding | Test | Proves | Detected the weakness |
|---|---|---|---|
| N1 | `ListenerConnectionIdentityTests` (iOS, 5) | deadline D: a connection that fails at once never cancels the next one on the same listener, whose handshake is held at a barrier until the first connection's deadline has been observed to fire, then released (12 rounds); each round is classified from the listener's opt-in record of how every handshake ended (completed / ended by the **earlier** connection's deadline / by its **own** / failed in transport — STATUS §4 problem 176), and only the first and the last two are failures; a handshake that never finishes is ended by its own deadline exactly once and its late completion hands nothing over; a late completion of an expired connection hands nothing over; over real TLS with a stranger on `::1` churning failed handshakes, the **control** listener (20 real connects) and the **bulk** listener (12 real transfers) lose nothing | pre-fix sources: 12/12 rounds lost (the barrier version, against `c8c9f78`'s `ObjectIdentifier` keying re-created in the current listener: 12/12 rounds classified *stale deadline*, twice); control 5/20 lost; bulk 4/12 transfers `ioError` (the late-completion case is a scheduling race the test cannot force: it pins the outcome, not the mechanism) |
| N2 | `NonCooperativeRevocationTest` / `NonCooperativeRevocationTests` (5 each, real TLS; the first four against a trusted peer that floods `PING`s and reads nothing — on Android the phone under test's parked `PONG` write is an explicit barrier, signalled from inside the write and released only by the socket's close, rather than inferred from a quiet flood: STATUS §4 problem 174) | the session is retired (`LinkLost(BYE, generation)`, no live generation) while the `BYE` is still stalled, and `revokePeer` returns within the 1 s `BYE` deadline; a `NOT_PERSISTED` forget still revokes; revocation racing `shutdown()` both finish; End Session alone finishes; no exception escapes the read loop (Android); and a peer that **is** reading still receives its `BYE` when the revocation is cancelled inside its own `LinkLost` (the teardown it triggers) | pre-fix sources: the first 4 red on each platform (Android: never returned, JUnit's 90 s bound; iOS: still `connected` with the generation live after 5 s). Mutations: `BYE` before retiring → 1 red, `PONG` write unguarded → 4 red (Android); a cancellable `BYE` → the fifth red on both platforms (iOS 3/3 runs) |
| N2 | `PeerRevocationTest` / `PeerRevocationTests` (6 each, unchanged) | the cooperative cases — revocation on both phones, first meeting restored, re-pairing needs six digits, promotion re-proves the pin, reconnecting owner reported, nothing touched for a phone that owns nothing | — (still green) |
| P4 | `manifest-paging-errors/` vectors (3 new, 38 rows) | an empty page is `manifest_sequence_error` on arrival — alone, inside a delta, and even where the totals would still balance at `END`; an empty manifest with no pages still commits | the old reducer left two of the rows open with no error and **committed revision 7** on the third; on each platform, removing the empty-page check turns the vector test red |
| P4 | `ManifestSyncResourceTests` (iOS, 7) / `ManifestSyncDeadlinesTest` (Android, 6) | the deadline table (`cancel` / `opened` / `advanced` / `unchanged`; an abort naming another manifest moves nothing); a refused empty page releases staging; (iOS) 50 000 one-item pages + `END` applied to a stored state stay linear — 149 ms measured, bound 30 s | removing the empty-page check: red (Android `ManifestSyncDeadlinesTest`) |
| P4 | `SharedLibraryResourceLimitsTest` (Android, 3 new, 15 in all) | one item every 9 s is cut off at 300 s and cannot commit; the same drip ending before 300 s commits; an empty page ends the sync even where the totals would balance at `END`, and nothing staged commits | not arming rule 12's timer → the drip test red; accepting empty pages → the empty-page test red |
| P4 | `TransferByteBudgetTest` (Android, 4 new, real TLS, real `.part` file) | exactly the declared bytes reach the file; a chunk past `size_bytes` never reaches the file, `fetch` **returns** `PROTOCOL_ERROR`, and the next transfer on the same managers succeeds; a provider streaming 64 full chunks past the size is cut off at the first refused chunk and its `serve` ends; a failed write is `IO_ERROR` with nothing after it | removing `fetch`'s `ChunkRefusedException` catch → 2 red (the exception escaped `fetch`) |
| N3 | `HelloExchangeDeadlineTests`, `FramingTests`, `TlsControlChannelTests`, `TransferManagerTests` (iOS) | no test awaits an unbounded `accept()`; the hello-deadline test establishes its scenario (the fake peer's TLS is up) before measuring, and closes its listener and held connection on every exit path | the review's loaded loop: 2/6 permanent hangs before; after, on the final tree, 0/6 hangs or stalls under the same CPU load and 0/6 unloaded (three pre-existing timing-sensitive tests still fail intermittently under load: STATUS problem 159) |
| N3 | `HostileHosts.Dribbler`, `ExplicitPairingModeTests`, `UnsolicitedPairingTests` (iOS test support) | the slow-loris writer can no longer write into a recycled descriptor (`stop()` wakes it with `shutdown`, joins it, then closes once); raw test sockets set `SO_NOSIGPIPE`; the 12 stranger connections a passing run used to leak are closed on every path | — (test infrastructure) |

**Scripts.** `tools/crossplatform/run.sh` now fails after `RIDELINK_GATE_DEADLINE_S` (default 900 s), stopping
both halves' process groups with their logs kept; CI bounds the two iOS test steps (10 and 15 min).

**Not automated, recorded honestly:** the iOS `SharedLibraryCoordinator`'s timer wiring (app target, no
test bundle) — its decisions are the tested `ManifestSyncDeadlines` table and the in-place reducer. The
JVM's Conscrypt stands in for Android's own TLS stack: which Conscrypt socket the platform hands out, and
whether its `close()` behaves as measured here, needs the phone.

**MANUAL REQUIRED (no iPhone — DEFERRED, HARDWARE NOT AVAILABLE for the pair; the Android rows can run on
the OnePlus against a second Android phone).** Record results in `docs/test-results/`.

1. *(Superseded by ADR-012 A10 — see the integration section at the top.)* **Forget a phone that has stopped reading.** On B, a debug build that stops reading its control
   connection (or a phone frozen in the debugger) while connected. On A: Forget B. Expect A to leave
   Connected within about a second, "Phone forgotten.", and End Session afterwards to complete at once.
2. **End Session with a stalled peer.** Same B; on A tap End: the session ends within about a second.
3. **iOS listener churn (N1).** With an iPhone listening, run a laptop loop that opens and resets TCP
   connections to its port while the Android phone reconnects 20 times: every reconnect succeeds.
4. **Large library.** A 3 460-track and a 5 000-track library synchronise fully, and the "other phone's
   music" list fills within a few seconds.

## Phase 3C security additions — peer revocation, untrusted display names, resource limits (29 November 2026)

SEC-007 (ADR-012 Amendment A4), SEC-009 (ADR-012 Amendment A5), SEC-012 (ADR-013 Amendment A1, ADR-023
Amendment A8). Android class / iOS class. **Every regression was checked for teeth** by restoring the
pre-change behaviour at each fix point (a scripted mutation of the production sources, restored
byte-identically afterwards) and rerunning: the last column is what went red.

| Finding | Test | Proves | Detected the weakness |
|---|---|---|---|
| 009 | `display-name/` vectors (60 rows then; 69 since Phase 4B, which removed the NFC step — see that section) — `DisplayNameVectorTest` / `DisplayNameVectorTests` | ASCII and international names, emoji ZWJ sequences, ZWNJ/ZWJ, combining marks and private use unchanged; empty and whitespace-only; line breaks, tabs, NEL/LS/PS and space separators to one space; C0/C1/DEL removed; every bidi control removed (RLO/LRO/RLE/LRE/PDF/LRI/RLI/FSI/PDI/LRM/RLM/ALM, incl. a reversed-digits spoof); zero-width, BOM, soft hyphen, invisible operators, Hangul fillers, interlinear annotation, tag characters, U+FFFE/FFFF removed; NFC (removed by Phase 4B, ADR-012 Amendment A7); 64/65 ASCII, 64/65 astral, truncation drops a dangling space/ZWJ; idempotent. Compared scalar by scalar. Android also: an unpaired surrogate is removed | the rule is the vector set — an identity `sanitize` fails most rows |
| 009 | `PairingExchangeTest` / `PairingExchangeTests` (1 new each) | a hostile `PAIR_REQUEST.display_name` (line break, RLO around digits, 500 characters) reaches the prompt and the stored record sanitised and bounded, and the pin is the certificate's | sanitisation removed from `PairingExchange`: red on both (the unsanitised RLO text in the failure message) |
| 009 | `TrustedPeerPersistenceTest` / `TrustedPeerRevocationStoreTests` (2 each) | a name stored before SEC-009 is shown sanitised; a name is sanitised before it is written | — |
| 007 | `PeerRevocationTest` / `PeerRevocationTests` (6 each, real TLS 1.3) | forgetting the connected phone ends its session on both phones as a deliberate `BYE` naming the retired generation, leaves no live generation (bulk tokens die), and the phone cannot authenticate again in that lifetime or a fresh one while another phone stays paired; forgetting the last phone restores first meeting and re-pairing needs both users and the six digits; a phone forgotten on one side only is offered six digits, never a silent connect, and nothing is written; a pin forgotten between `HELLO` and promotion cannot take the slot; forgetting the owner of a reconnecting session is reported (`OWNS_LIFETIME`) and its reconnect is refused; forgetting a phone that owns nothing changes nothing | revocation a no-op: 3 red (Android), 3 red (iOS); promotion re-check removed: 1 red each |
| 007 | `TrustedPeerPersistenceTest` / `TrustedPeerRevocationStoreTests` (6 each) | one forgotten and others kept across a restart; the last forgotten leaves an empty store; a forget whose write fails (read-only directory) reports `NOT_PERSISTED`, is untrusted in-process, honestly still on disk, and a retry succeeds; `touch` never re-creates a forgotten record or changes a pin; recovery after forget re-pins a new key | memory revocation after the write (pre-change order): red on both |
| 007 | `SessionCoordinatorSecurityAlertTest` (Android, 3 new) | the outcome reaches the caller; Paired phones updates; forgetting the last phone clears `hasTrustedPeer`; a `PairingSucceeded` consumed after the forget does not bring the pin back | refresh via `remember` (pre-change): red |
| 007 | `DeviceLocalDirectoryTests` (iOS, unchanged) | SEC-006's backup exclusion: a forget while the exclusion fails stays durable and adds nothing | — (still green) |
| 012 | `manifest-paging-errors/` vectors (14 new, 35 rows) | announced totals enforced as pages arrive (entries, removals, pages incl. empty pages); an empty manifest has no pages; 50 000 items admitted, 50 001 refused at `BEGIN`; staged bytes bounded and counted in UTF-8 bytes, each limit admitted exactly at its value; retry after an abort commits | incremental checks and limits removed: 8 failures (iOS), red (Android) |
| 012 | `transfer-admission/` vectors (25 rows) | admission in order (range, manifest present, size match, storage readable, size + 256 MiB); the byte budget admits exactly `size_bytes` and counts a refusal as nothing | — (the rule is the vector set) |
| 012 | `SharedLibraryResourceLimitsTest` (Android, 12) | a matching offer downloads and verifies; an offer larger than its manifest entry, one that does not fit with the reserve, and unreadable free space all refuse with no bulk connection and no `.part`, and release the provider; more bytes than declared end the transfer before they reach disk and the `.part` is deleted; storage that cannot open the `.part` fails the download without wedging the queue; a revocation mid-transfer closes the bulk transport and fails the download; a 5 000-track library synchronises; an over-limit announcement leaves the previous catalogue; pages past the announced count never commit; an incomplete synchronisation expires and a late `END` cannot commit it, while one that keeps sending inside the deadline does | admission bypassed: 3 red; budget bypassed: 1 red; deadline never armed: 1 red |
| 012 | `TransferByteBudgetTests` (iOS, 3, real TLS) | exactly the declared bytes are accepted; a chunk past `size_bytes` is refused before the writer sees it (`.protocolError`); a failed write ends `fetch` at once (`.ioError`) with nothing after it handed on | budget removed: red; write failure swallowed (pre-change): red |

**Not automated, recorded honestly:** the iOS `SessionCoordinator`, `SharedLibraryCoordinator` and the two
new views are in the app target, which has no unit-test bundle; their decisions are the tested pure and
`RideLinkPlatform` types, wired as Android's tested coordinators are. The coordinator's `endSession()` for a
reconnecting owner is covered by the existing FSM rows, not a dedicated test.

**MANUAL REQUIRED (no iPhone — DEFERRED, HARDWARE NOT AVAILABLE for the pair; the Android rows can run on
the OnePlus against a second Android phone).** Record results in `docs/test-results/`.

1. *(Superseded by ADR-012 A10 — see the integration section at the top.)* **Forget while connected.** A and B connected. On A: Paired phones → Forget B → confirm. Expect A's
   session to end (both phones leave Connected; no reconnect), "Phone forgotten.", and B absent from the
   list. Start discovery on both: no silent connect. If A has another paired phone, B is refused; if not,
   both show six digits.
2. *(Superseded by ADR-012 A10.)* **Forget during a transfer.** Start a large download from B on A, then forget B on A mid-transfer:
   the download fails, no file appears in A's cache, and no partial remains after a restart.
3. **Persistence across restart.** Forget B, force-stop A, relaunch: B is still absent and does not
   connect silently.
4. **Re-pair after reinstall.** Reinstall RideLink on B; on A the reconnect shows **Security warning**
   (`pin_mismatch`). Forget B on A (and A on B, if B still lists it), pair again comparing six digits;
   expect a silent reconnect afterwards.
5. **Display names.** Rename B's device (Android: Settings → About → device name; iOS: General → About →
   Name) to a name with an emoji, a non-Latin script and 80 characters; pair; expect the pairing card to
   show "Name reported by the other phone: …" on one line, truncated with "…", and Paired phones to show
   the same name. (Control and bidi characters cannot be typed into a device name; those are covered by the
   vectors.)
6. **Low storage.** Fill A's storage to under 256 MiB plus the size of a track on B; request it: expect
   "failed" with no `.part` left, and the provider to stop waiting at once. Free space; retry succeeds.
7. **Large library.** With a 5 000-track library on B, connect and open the other phone's music on A:
   all 5 000 appear.

## Phase 3B security policy additions — explicit pairing mode, unsolicited refusals (29 November 2026)

ADR-030 Amendment A2, ADR-012 Amendment A3, ADR-019 Amendment A3. Real TLS 1.3 between real identities
throughout; Android class / iOS class. Each production rule was checked for teeth by mutating it and
rerunning (see the last column).

| Decision | Test | Proves | Mutation check |
|---|---|---|---|
| 1, 2 | `connection-admission/` vectors, now 37 rows (`pairing_permission` 4, `pairing_mode_window` 6, `security_alerts` 8) | `PairingPermission`, `PairingModeWindow` and `SecurityAlertGate` agree with an independent Python transcription on both platforms | — |
| 1 | `session-gate/` vectors, now 130 rows | `UnsolicitedHandshakeRefused` implies no transition in any of the ten statuses; `HandshakeRefused` (own dial) unchanged | — |
| 2 | `ExplicitPairingModeTest` / `ExplicitPairingModeTests` (13 each) | an unknown phone is refused `untrusted_peer` while a trusted peer is stored, with no event, no prompt and the refusal counted; the trusted peer still connects and reconnects silently with pairing mode never opened; this phone's own dial to an unknown phone surfaces `untrusted_peer`; with nothing stored a first meeting pairs as before; pairing mode admits one new phone, closes on success, and the old pin is unchanged beside the new one; it expires by itself; Cancel closes it; restarting discovery never leaves it open; it cannot be opened with no listener or over an authenticated lifetime; a rejected pairing closes it and persists nothing; a stranger walking away mid-pairing spends it; a known `peer_id` with a different key is `pin_mismatch` in pairing mode too, the pin is untouched and the mode is not spent | `permitsPairing` always true: 7 red on each platform. Not spending the mode on a dropped link: 1 red (Android) |
| 1 | same classes (2 each) | an inbound malformed `HELLO` while this phone's own dial is in flight leaves the FSM in `PAIRING` and the real first meeting completes; an impostor's `pin_mismatch` during a reconnect leaves `RECONNECTING` alone, is reported with its code, and the real peer reconnects | inbound refusals back on the solicited path: 6 red (Android), 5 red (iOS), counting the two re-based tests below |
| 1 | `SessionCoordinatorSecurityAlertTest` (Android, 4; iOS has no app test bundle — its coordinator only wires the shared gate) | through the real coordinator: unsolicited refusals never move `PAIRING` and alert once per discovery session; a stranger's refusals never hide a `pin_mismatch`; nothing lesser (unsolicited, own dial, failed pairing) displaces one; this phone's own refused dial is shown and still ends `PAIRING` | — |
| re-based | `UnsolicitedPairingTest` / `UnsolicitedPairingTests` — the preemption test and both ADR-030 Amendment A1 tests | unchanged assertions; phone A already trusted a peer and then met a new one, which now needs pairing mode, so A opens it first; the A1 tests additionally require the refusal to be reported as unsolicited | — |
| SEC-005 | `tools/crossplatform/run.sh` — now includes a transfer | a real `TRANSFER_REQUEST` (Swift → Kotlin), `TRANSFER_OFFER` (Kotlin → Swift) and `TRANSFER_RESULT`; 200 000 bytes served by Kotlin's `BulkTransportManager` and fetched by Swift's `TransferManager` over a second SPKI-pinned TLS connection, SHA-256 equal on both sides, after a non-TLS connection and a TLS client with the wrong identity reached the bulk port first; the provider refused the wrong identity and kept waiting | `serve` ending on its first refused connection (pre-SEC-005): gate FAILED — `serve=NOT_AUTHORIZED`, `fetch=connectionLost`, 0 bytes |

**MANUAL REQUIRED (no iPhone — DEFERRED, HARDWARE NOT AVAILABLE for the pair; the Android-only rows can
run on the OnePlus against a second Android phone or an emulator on a routable network).** Record
measurements in `docs/test-results/`.

1. **Silent trusted reconnect, no pairing mode.** Two phones already paired: Start on both; confirm
   they reach Connected with no code and no "Pair a new phone" interaction; toggle Wi-Fi on one and
   confirm a silent reconnect.
2. **A stranger is refused by default.** With phone A paired to B, start discovery on A and on a third
   phone C that is not paired with anyone. Confirm A shows "Only your paired phone can connect.", shows
   **no** six-digit code, and C shows "Connection refused" with the not-paired explanation. A must stay
   in Searching (or connect to B if B is on).
3. **Pairing a new phone.** With B switched off, tap **Pair a new phone** on A; confirm "Pairing mode is
   on". Confirm both A and C show the same six digits; confirm on both; reach Connected. Confirm the
   pairing-mode card is gone, and that B — switched back on, with a new discovery session — still
   connects silently to A (A now trusts both).
4. **Expiry and Cancel.** Tap Pair a new phone and wait 2 minutes with nothing pairing: the card returns
   to "Only your paired phone can connect." Tap it again and press Cancel: same. In both cases C is then
   refused again.
5. **A rejected pairing spends pairing mode.** Open pairing mode, let C reach the code, tap They differ
   on A; confirm nothing is stored and pairing mode is closed.
6. **Restarting discovery never opens pairing mode.** Open pairing mode, Stop Discovery, Start again:
   the card shows the closed state.
7. **Unsolicited refusals.** RideLink's TLS is mutual, so the laptop needs a throwaway client
   certificate to get past TLS to `HELLO`: `openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256
   -nodes -keyout probe.key -out probe.crt -days 1 -subj /CN=probe`. With A searching (and again while A
   is reconnecting), from a laptop on the same Wi-Fi run
   `printf '\x00\x00\x00\x10this is not json' | openssl s_client -quiet -tls1_3 -cert probe.crt -key probe.key -connect <A>:<port>`
   several times (the port is A's advertised `_ridelink._tcp` port, e.g. from `dns-sd -L`). Confirm A
   stays in its state, shows at most one "Connection refused" card for the whole discovery session, and
   that a later real pairing or reconnect still completes. Delete `probe.key` afterwards.
8. **A trusted-identity mismatch is never hidden.** Reinstall the app on B so its key changes while its
   stored `peer_id` on A does not (or use a test build that presents A's stored `peer_id` with a fresh
   key). Confirm A shows **Security warning** (`pin_mismatch`), that a stranger's refused handshake
   afterwards does not replace it, and that it remains until dismissed.

## Security remediation additions — SEC-002, SEC-003, SEC-004, SEC-005 (29 November 2026)

ADR-030. Every regression below was written first and run against the sources as they stood before
the fix (the Phase 3A working tree); each failed there for the reason it names (STATUS §4 problems
142–145). Real TLS 1.3 between real identities throughout; the hostile host dials from `::1` and the
real peer from `127.0.0.1`, which are different remote addresses to the listener — the distinction
the per-address bounds rest on. Android class / iOS class:

| Finding | Test | Proves |
|---|---|---|
| all | `connection-admission/` vectors, 19 rows plus the constants (`ConnectionAdmissionVectorTest` / `ConnectionAdmissionVectorTests`) | the pairing rate limit (3 per sliding 60 s per address; refusal not recorded; eviction), the 8/2 admission bound and the 16-frame budget, identically on both platforms, plus every ADR-030 constant |
| SEC-004 | `HandshakeAvailabilityTest` / `HandshakeAvailabilityTests` (4 each) | a TLS slow loris (Android) / stalled handshakes (iOS) no longer stop the real peer being served; the whole handshake has a deadline, so a host trickling a byte every 200 ms is cut off; one address gets two pending handshakes and a third is closed at once while the real peer is still served; `shutdown()` closes connections still mid-handshake |
| SEC-002 | `UnsolicitedPairingTest` / `UnsolicitedPairingTests` (10 each) | a stranger holding a pairing prompt and answering every `PING` cannot lock the trusted peer out (the trusted peer takes the slot, the prompt clears, the stranger is closed); a stranger cannot start pairing while the authenticated peer is reconnecting (refused `untrusted_peer`, no prompt) and the real reconnect still works; dialling a stranger is never a successful reconnect (the ladder keeps going); a fourth pairing attempt inside a minute is answered `pairing_rate_limited`; an unanswered pairing expires; a flood of malformed and authenticated-only frames ends an unauthenticated connection with `malformed_frame`. **Added by the acceptance review (ADR-030 Amendment A1):** a malformed `HELLO`, and a `HELLO` wearing a stored peer's `peer_id` with the wrong key, arriving while a first meeting's six digits are on screen raise no `HandshakeRefused`, leave the FSM in `PAIRING`, are counted, and the pairing still reaches `CONNECTED` on both phones (both red first on both platforms); after an expiry, restarting discovery pairs a real first meeting normally; an abandoned pairing's deadline never cuts the next pairing short (red on both platforms with the re-arm cancel and the exchange guard removed) |
| SEC-003 | `ConnectionArbitrationTest` / `ConnectionArbitrationTests` (3 each) | two inbound connections from one peer inside the grace period: exactly one survives and the other is closed (before: one was leaked); a stranger arriving in the trusted peer's grace period is never resolved against it; `shutdown()` closes a socket still in its `HELLO` exchange |
| SEC-003 | `DuplicateConnectionArbiterTest` / `DuplicateConnectionArbiterTests` (6 / 5) | the arbiter's table: different identities never compared, the same `peer_id` with a different SPKI is a different identity, displacement hands the older candidate back, a tie closes both sockets, the bound on held identities |
| SEC-005 | `BulkTransferInterruptionTest` / `BulkTransferInterruptionTests` (5 each) | a non-TLS connection, a connection with somebody else's certificate, a wrong token from the right peer and a connection that never presents its token each fail on their own while the authorised transfer still completes; the real token stays single-use; `serve` still ends at its deadline when only bad connections arrive |
| re-based | `RetiredConnectionPairingTest` / `RetiredConnectionPairingTests` | unchanged assertions; the retired predecessor is now an interrupted first meeting, because ADR-030 §2 refuses the old setup's stranger outright. Removing ADR-025 §4's binding still turns 3 of 4 red |
| updated | `BulkTransportManagerTest` / `TransferManagerTests` (2 each) | wrong token and client-side wrong SPKI: unchanged outcomes, with a short accept deadline because `serve` no longer ends on the first refused connection |

Existing first-time pairing, matching six digits, trusted reconnect and simultaneous-connection suites
(`PairingSessionIntegrationTest[s]`, `PairingExchangeTest[s]`, `DuplicateConnectionResolutionTest[s]`,
`PingRaceAndReconnectTest[s]`, `ReconnectResyncStressTests`, `TeardownTest[s]`) run unchanged, and
`tools/crossplatform/run.sh` is the Android ↔ iOS pairing, six-digit and trusted-reconnect gate.

**MANUAL REQUIRED (no iPhone; one Android phone — DEFERRED, HARDWARE NOT AVAILABLE for the pair).**
On the two phones on one Wi-Fi, with a laptop on the same network as the hostile host: (1) first
meeting — Start on both, confirm both screens show the same six digits, confirm on both, reach
CONNECTED; (2) leave a pairing prompt unanswered for 2 minutes and confirm it clears on both phones
with "connection refused" and nothing is stored; (3) with the pair CONNECTED, toggle Wi-Fi on one phone
and confirm a silent reconnect; (4) during that reconnect, from the laptop run
`openssl s_client -connect <phone>:<port>` five times and a raw `nc <phone> <port>` held open, and
confirm the reconnect still completes and no pairing prompt appears; (5) start a library transfer and,
while it is in flight, `nc` to the bulk port from the laptop, and confirm the transfer completes and
verifies. Record what was measured in `docs/test-results/`.

## Security remediation additions — SEC-001, SEC-006, SEC-011 (26 November 2026)

Each regression below was run against the unmodified `4104e81` sources first and failed there; the
defence-removed checks are recorded in STATUS §4 problems 139–141.

| Finding | Test | Proves |
|---|---|---|
| SEC-001 | `envelope/` vectors, 14 new rows (`EnvelopeCodecVectorTest` / `EnvelopeCodecVectorTests`) | `MAX_JSON_NESTING_DEPTH` = 16 is inclusive for arrays, objects and an unknown envelope field; one past it is `malformed_frame`; brackets inside strings and an escaped backslash before a closing quote are counted correctly; the deepest real frame (`STATE_SNAPSHOT`, 5) decodes; 100 000-deep arrays, 40 000-deep objects and 200 000 unbalanced brackets are refused; a UTF-16LE body is refused, including one hiding 501 levels behind U+5C22 (both added by the final acceptance review; they failed on iOS and passed on Android before its correction). Before the fix Android threw `StackOverflowError` on two rows and accepted the rest |
| SEC-001 | `JsonNestingDepthTest` (Android, 256 KiB thread), `JSONNestingDepthTests` (iOS, 512 KiB thread — the cooperative pool's size) | the attack is refused, and a frame at the limit still decodes, on a small stack; iOS's `JSONValue` bounds its own recursion with the scanner bypassed (fails with that guard removed: `SIGBUS` at 400 levels); the vectors' unknown-field row fails with the scanner removed |
| SEC-006 | `DeviceLocalDirectoryTests` (iOS, `RideLinkPlatform`) | `security/`, `music/` and `transfer_cache/` are created and `isExcludedFromBackup`; a cleared flag is restored by the next `prepare` and contents survive it; `trusted_peers.json`, written atomically into the excluded directory, reloads unchanged in a fresh store |
| SEC-006 | `BackupExclusionEnforcementTests` (iOS, 9, scripted attribute) | `prepare` throws when the flag cannot be set or does not read back; every guard failure is reported and every call retries; while it fails, a pin is trusted in memory and not written, `peer_id` is not written, no transfer `.part` is opened and no verified file is committed; a forget still removes the pin from disk without writing a memory-only one; on recovery the held pin is persisted and the transfer succeeds; with the exclusion applied, behaviour (including ADR-012's pin-replacement refusal) is unchanged. The writer tests fail with the guards removed |
| SEC-011 | `hex-identifiers/` vectors, 96 rows (`HexIdentifierVectorTest` / `HexIdentifierVectorTests`); 3 new rows in `transfer-messages/` and `manifest-messages/` | every hex identifier kind is ASCII `0-9a-f` only on both platforms; before the fix iOS accepted 27 fullwidth values Android refused. `testLowercaseASCIIHexDigitIsExactlySixteenCharacters` checks the predicate over all printable ASCII and against `Character.isHexDigit`'s fullwidth cases |

**MANUAL REQUIRED (SEC-006, no iPhone available — DEFERRED, HARDWARE NOT AVAILABLE).** On an iPhone
with RideLink paired and a library imported: (1) Settings → [name] → iCloud → Manage Storage →
Backups → this iPhone: RideLink's backup size stays near zero with a large imported library; (2)
restore a second iPhone from that backup, and separately set one up with Quick Start, and confirm
RideLink starts each time with an empty library, no trusted peer and a fresh identity, and pairs anew;
(3) on the original phone, confirm trusted reconnect, the library and cached transfers are unchanged
after an app update installed over the top. Record what was measured in `docs/test-results/`;
whether Quick Start's direct transfer honours the exclusion has not been observed. SEC-001's and SEC-011's behaviour does not depend on hardware.

## *Forget peer* additions (19 October 2026) — STATUS §4 problem 126, ADR-012 Amendment A1

Software regressions. No wire change, and no vector moved: `PeerTrust.recheck` is the pin half of
the already-pinned `decide`.

| Test | Platform / layer | What it proves |
|---|---|---|
| `ForgetPeerTest` / `ForgetPeerTests` | `:core` / `RideLinkCore` | `ForgetPeerPolicy` permits only `IDLE`, over every status. `recheck` maps absent to `PairingRequired`, equal to `Trusted` and different to `pin_mismatch`, and agrees with `decide`. `forget` removes only the selected record |
| `TrustedPeerPersistenceTest` (new case) / `FileTrustedPeerStoreForgetTests` | `:data` / `RideLinkPlatform` | The file store forgets one record durably, keeps the other, and leaves the `peer_id` file byte-identical with nothing else created. On iOS, a forget whose write fails **throws** and leaves the peer trusted in memory and on disk *(superseded by ADR-012 A10: now `.notPersisted`, memory first — see the integration section above)* |
| `ForgetPeerTrustGateTest` / `ForgetPeerTrustGateTests` | `:network` / `RideLinkPlatform`, real managers, real loopback TLS 1.3 | (a) after both phones forget, the next dial shows equal six digits, nothing authenticates until both confirm, and both pins are rewritten. (b) A forget that lands **after the handshake read the pin** (forced deterministically by a store that runs the forget on that lookup) shows the code, never `PeerTrusted`/`Connected`, and then pairs afresh. (c) One-sided: the phone that forgot never authenticates, even though the other phone connects on its own pin. (d) A pin *replaced* in that window is refused as `pin_mismatch`, with no prompt *(since ADR-012 A10, reported as `UnsolicitedHandshakeRefused` on the dialled phone)* |
| `SessionCoordinatorForgetPeerTest` | `:app`, real `SessionCoordinator` | In `IDLE`, only the selected pin goes; the list refreshes, the identity prefix is unchanged and the `pin_mismatch` alert clears. The forget is refused in `DISCOVERING`, `PAIRING`, `CONNECTED`, `RIDE_ACTIVE` and `RECONNECTING`, with nothing changed and nothing torn down. *End session* then reaches `IDLE` through `TeardownComplete`, after which the forget succeeds. A persistence failure returns `FAILED` and keeps the phone listed *(superseded by ADR-012 A10: `NOT_PERSISTED`, untrusted now, retry)*. A new pairing appears in the list |
| `UiLabelsTest` / `UiPresentationTests` (new cases) | `:app` / `RideLinkPlatform` | The button's hint is null only in `IDLE`. The confirmation names the six-digit code and says the identity is kept, and no copy says "peer" |
| `ForgetPeerSessionRaceTests` (ADR-012 A2) | `RideLinkPlatform`, real managers, real loopback TLS 1.3 | (e) **The review's race:** a forget admitted in `.idle`, then *Find other phone* during the actor hop, and that session authenticates silently on the pin. The forget's write is then **refused**, the pin is intact, and the session stays `CONNECTED`. A scratch run of this ordering against the unamended PR #27 head removed the live session's pin. (f) A forget written before the session began sends that session to the code. (g) At the lock, a session start issued during a write waits for it (absence proved over 300 ms), then every earlier admission is spent. (h) `pin_mismatch` recovery through the production `UiPresentation.sessionAction`: a reinstalled phone (same `peer_id`, new key) is refused, and the phone stays in `DISCOVERING` with *Stop searching* offered and *Forget* disabled. *Stop searching* reaches `.idle`, *Forget* succeeds, and *Find other phone* pairs the new key only after both users confirm |
| `SessionCoordinatorForgetPeerTest` (two new cases, ADR-012 A2) | `:app`, real `SessionCoordinator` | The same `pin_mismatch` recovery through `sessionAction`, `cancelDiscovery` and `forgetPeer`, with the alert cleared at the end. `forgetPeer` is held to a non-suspending function type, which is why Android has no equivalent of the iOS race |

**Reverted-fix check, both platforms:** with `promote`'s re-check disabled, three of the four
`ForgetPeerTrustGateTest` (Android) and `ForgetPeerTrustGateTests` (iOS) cases fail. Case (a) is the ordinary path and passes either way.

**Not covered:** the iOS app target has no unit-test bundle, so iOS `SessionCoordinator.forgetPeer`
(the `.idle` refusal and the list refresh) and the SwiftUI view are covered only through the shared
policy and presentation tests and through `ForgetPeerSessionRaceTests`. That test performs the
coordinator's two A2 statements in the coordinator's order (`admit` beside the status read, and
`sessionBegan()` beside `IDLE -> DISCOVERING`); it does not execute them from the coordinator itself.
There is no Compose UI test.

**Physical procedure for I-02 and I-16 using Forget (Android ↔ Android first, then Android ↔ iOS).**
Read no SAS digits aloud into any record, and let the users press every security confirmation.
1. On **both** phones: if a session is running, tap *End session* (or *Stop searching*) and wait for
   *Not connected* (`IDLE`). Check that *Forget* is disabled, with a reason, before this, and enabled
   after it.
2. On **both** phones, under *Paired phones*, tap *Forget* on the other phone, read the dialog, and
   confirm. The row disappears. Expect a log line `forgot peer:xxxxxx… (spki:xxxxxx…): FORGOTTEN` (iOS: `: forgotten`), with no full
   identifier. Any other outcome (`NOT_PERSISTED`) keeps the phone on screen with *Try again*. This phone's own identity prefix in *Connection diagnostics* does not change. Music
   library and settings are unchanged.
3. **I-02:** on one phone tap *Find other phone*, then on the other. Both screens show *Check the
   code* with six digits. The users confirm that the digits are identical and that there are exactly
   six. Both tap *They match*, and both reach *Connected*. *Paired phones* lists the other phone
   again, under the same identity prefix as before.
4. **I-16:** repeat steps 1 and 2. Then both users tap *Find other phone* at the same moment.
   Expect exactly one code per phone, pairing completing once, and one *Paired phones* row per side.
5. **Negative, one-sided:** forget on phone A only, then search on both. A shows the code. B
   connects on its own side and shows no code, and A never reaches *Connected*. Tap *They differ*
   on A, *Stop searching*, forget on B too, and redo step 3. This is the expected, fail-closed
   behaviour recorded in ADR-012 A1, not a defect.
6. Record each result in `docs/test-results/` and the Phase 9B-A report.

## Problem 129 additions — End intercom and the microphone service (19 October 2026)

[ADR-021 Amendment A9](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md#amendment-a9--19-october-2026--a-slow-in-app-end-is-not-a-timed-out-one),
STATUS §4 problem 129. An in-app End whose capture release outlasted the 5 s caller window was treated
as unproven forever. The `microphone` foreground service and its notification then outlived capture.

**Regression (JVM, no device)**

- `IntercomEndForegroundServiceTest` (`:app`) drives a real `SessionCoordinator`, `VoiceController`
  and `IntercomStopOwner`, wired as `AppContainer` wires them. Capture release is held past the
  caller window, then completed.
  - **Slow End (the reproduction):** the service is not released while capture is held. It is
    released exactly once after capture is. `close()` runs once, the session stays `CONNECTED`, and
    the session's own service stop is not used. This fails against the unfixed code.
  - **Fast End:** released once; the session stays `CONNECTED`.
  - **Start between a slow End and its release:** the new intercom keeps the service.
  - **Release never completes:** the service is never released.
  - **Diagnostics:** start, end, the slow-release warning, the release outcome and the service
    decision are all in the log. This fails against the unfixed code.
- `VoiceControllerStopAwaitTest` (`:network`): `stopAndAwaitReleaseCompletion` reports the elapsed
  window once and waits for the same release, with no second `close()` and no leaked waiter.
  Cancelling it removes its waiter.

**Physical (both phones, after review and an in-place install)**

For each step, record:
- RideLink's foreground-service type (`dumpsys activity services`): `0x80`, `0x2`, or absent.
- The notification's text and actions.
- Whether an `AudioRecord` is active.
- The *Intercom* card.
- The diagnostics-export lines tagged `Intercom`, including `foreground service decision`.

Expected after every End: no `0x80` and no intercom notification within about 10 s, even when the
log shows `capture release still running`. The control session stays connected throughout.

1. **End from the app, on A.** Start the intercom on both phones, talk for 30 s, then press *End
   intercom* in A's app. Repeat 5 times.
2. **End from the notification, on A.** The same, with the notification's *End intercom*. Repeat 3
   times.
3. **Steps 1 and 2 on B.** B is the other role (leader or follower).
4. **Repeated start and end.** Ten start/end cycles on A, about 5 s apart. Then one cycle with
   *Start* pressed within 1 s of *End*. That intercom must keep `0x80` and capture.
5. **End during reconnect.** With the intercom on, turn B's Wi-Fi off. While A shows
   *Reconnecting*, press A's *End intercom* (in the app if shown, otherwise in the notification).
   A must drop `0x80` and its notification. When B's
   Wi-Fi is back, the session reconnects with the intercom off.
6. **End while locked.** With the intercom on, lock A. End from the lock-screen notification, then
   unlock and check the same facts.
7. **Music-only ride (ADR-022 A1).** Play local music, then start and end the intercom. The service
   must fall back to `0x2` (`mediaPlayback`) with only the media notification. Music keeps playing.

Also record, as a related check and not part of this fix: a phone in `DISCONNECTED` keeps capture
and `0x80` by design until *Search again* or End. Check that the notification's *End intercom*
releases both there. The `DISCONNECTED` screen has no in-app End (follow-up in STATUS problem 129).

## Phase 9B-A problem 125 additions (19 October 2026)

STATUS §4 problem 125: after a reconnect that the **peer** completed by dialling in, this phone's own
reconnect ladder kept running inside the live session, exhausted about 120 s later, and left the next
link loss with no budget.

**`ReconnectLadderOrphanTest` (`:network`) / `ReconnectLadderOrphanTests` (`RideLinkPlatform`)**:
real managers over real loopback TLS 1.3. The dialler drops the link, this side's ladder runs
against a refused (stale) address, and the dialler's redial is what reconnects. Only the ladder's
own waits are accelerated, through the manager's `reconnectDelayMs` seam, and only after the
promotion, so an orphaned ladder would spend its whole 120 s in well under a second.
1. **The ladder ends at the promotion.** No `ReconnectBudgetExhausted`, diagnostics still
   `CONNECTED`, and no ladder attempt after the promotion.
2. **The next loss gets a full budget.** A second network loss and `beginReconnect` make at least
   10 attempts (a 120 s budget holds at least 16) before exactly one exhaustion, and the
   diagnostics card shows every attempt.

Both cases fail against unmodified `promote` on both platforms. `ReconnectPolicyTest(s)` adds three
controller cases: a promotion while the ladder is parked (then a full fresh budget), a promotion
during an attempt (the attempt is not cancelled, the run makes no further attempt, and there is no
exhaustion), and a promotion performed by the ladder's own attempt (not cancelled under itself).

**Review round 2:** `an exhaustion decided before an inbound promotion does not touch the promoted
session` (both platforms). The ladder exhausts against the refused port and is held by
`ReconnectSeams.exhaustionHook` (Android; it blocks the thread, so cancellation cannot stand in for
the guard) / `reconnectExhaustionHook` (iOS) between its decision and its effects. The peer's redial
is promoted, then the hook is released: no `ReconnectBudgetExhausted`, diagnostics still `CONNECTED`,
FSM `CONNECTED`; and the next loss gets a full ladder ending in exactly one exhaustion and
`DISCONNECTED`. It fails with the commit guard removed and passes with it. A controller case pins
`commitExhaustion`: once only, and never after a promotion ended the run.

| Mutant | Effect |
|---|---|
| `promote` resets only (the unfixed shape) | Both orphan cases fail |
| `connectionPromoted` cancels an in-flight attempt too | Both in-flight controller cases fail |
| Exhaustion without the run-ownership check | The in-flight controller case fails |
| Exhaustion effects without the ownership commit (round 2) | The round-2 case fails on both platforms |

**Physical, after review (both phones, in-place install):** run I-05 so that the reconnect is
completed by the **other** phone's dial (aeroplane-mode the phone under test, restore, and let the
peer's ladder reach it). Then:
1. Leave the session connected for at least 150 s. The log must contain no
   `rejected ReconnectBudgetExhausted from CONNECTED`, and the control state must stay *Connected*.
2. Aeroplane-mode the same phone again for 10 s and restore. It must stay in `RECONNECTING` with
   attempts counting up (not reach `DISCONNECTED` within a second), and return to the state it left.
3. Record the reconnect count shown on the diagnostics card after each step. Whether I-05's
   `reconnect_count = 1` means attempts or completed reconnects is open (STATUS §4 problem 125).

## Phase 9B-A post-fix retest additions (18 October 2026, evening)

STATUS §4 problems 123 and 124, both found on two physical Android phones after problem 122's fix
([evidence](PHASE9BA_ANDROID_ANDROID_PHYSICAL.md#continuation--post-fix-physical-retest-18-october-2026-evening)).

**Problem 123 — `PongWriteFailureTest` (`:network`, JVM, real loopback TLS 1.3)**

The test authenticates a trusted pair, then fails only the live socket's writes, as a reset
connection would. Closing the socket instead would make it pass vacuously, because ADR-025 would
refuse the `PING` before any write. It has two cases.

1. **Retire and recover.** A `PING` is dispatched on the still-live connection.
   - No exception escapes, and the `PONG` write was really attempted (counted).
   - That connection is retired, with exactly one `LinkLost(NETWORK)` naming its generation, and
     the session goes to `RECONNECTING`.
   - The read loop's later `ConnectionClosed` adds no second teardown.
   - The peer's ordinary trusted redial restores `CONNECTED` on a newer generation.
2. **The successor is never affected.** A `PONG` write is parked on connection 1. Connection 1
   drops (no `BYE`) and the peer's redial authenticates connection 2. The parked write is then
   released as a failure. Connection 2 stays live and `CONNECTED`, and only connection 1's one
   loss is reported.

Mutants, each confirmed:

| Mutant | Effect |
|---|---|
| No guard | Both cases fail, with `IOException: Connection reset` |
| Catch but don't retire | The retirement case fails |
| Retire whatever socket is live | The successor case fails |

iOS mirrors the fix with the same guards, but has no deterministic test. Every way to fail an
`NWConnection` send also ends its receive, so the read loop would always retire the connection
first.

**Problem 137 — ADR-007 Amendment A3 (`:network`, JVM, real loopback TLS 1.3)**

PROTOCOL §1's 6 s keepalive bound must hold while a write on the same connection is stalled.
`WriteStallLivenessTest` asserts `RECONNECTING` within 9 s of the peer going silent, in three cases:

1. A write (this side's `PONG`) is parked; the read loop waits behind it; the peer leaves.
2. The keepalive's **own** `PING` is the parked write, which ignores cancellation like a kernel
   write; the read loop waits behind it; the peer leaves.
3. A real TLS write is blocked in the kernel because the peer stopped reading. The peer does not
   close: its writes park and its clock is frozen, so its own keepalive never closes for it.

`PingWaitersTest` adds: a `PING` queued behind a held write lock times out on its own bound and
leaves no waiter; cancelling one leaves no waiter. `BlockingWriteSemanticsTest` (JVM) and
`BlockingWriteSemanticsDeviceTest` (instrumented; run on the API 36 emulator, not a phone) measure
the facts the fix depends on, on both the accepted and dialled sockets.

| Mutant | Effect |
|---|---|
| `PING` write back outside its timeout | `PingWaitersTest`'s bounded-write case fails (the liveness cases still pass, because the decision no longer waits for the `PING`) |
| Keepalive awaits each `PING` inline again | Case 2 fails |
| Network-loss retirement uses `close()` instead of `abort()` | Case 3 fails |
| All three reverted | All three cases fail, and the bounded-write case |

Under 12 busy processes (8 runs), every case of `WriteStallLivenessTest`, `PongWriteFailureTest` and
`PingRaceAndReconnectTest` passed; with the fix reverted (4 runs) every liveness case and
`PongWriteFailureTest`'s successor case failed. **MANUAL REQUIRED:** the same on a phone, with a
peer whose Wi-Fi is cut during a large manifest transfer; not run.

**Problem 124 — ADR-019 Amendment A2**

- `session-gate` vectors: two rows moved (`peer-trusted-in-discovering`,
  `pairing-succeeded-in-discovering`). `session-fsm` gains
  `discovering-pairing-succeeded-to-connecting`. Both platforms run both files.
- `SessionGateTest` / `SessionGateTests`: the gate opens from `PAIRING` and `DISCOVERING` only.
- `SessionCoordinatorDiscoveringTrustGateTest` (`:app`, real `SessionCoordinator`): the phones'
  sequence (`PeerSelected`, code shown, `LinkLost(NETWORK)` back to `DISCOVERING`), then:
  - the peer's dial pairs, giving `CONNECTING` and then `CONNECTED`;
  - the same with a trusted peer through `PeerTrusted`;
  - `Connected` alone, which must still open nothing.
- `InboundTrustWhileDiscoveringTest` (`:network`, real managers, real loopback TLS 1.3): a session
  that has only done `StartDiscovery` accepts a dial.
  - An unknown peer that both users confirm reaches `CONNECTED` without visiting `PAIRING`.
  - A trusted peer connects silently.
  - A one-user confirmation stays out of `CONNECTING`.
- Each positive case fails against the unamended table with the session stuck at `DISCOVERING`.
  Each guard passes either way.

**Physical, after review:** install the reviewed build in place on both phones. They already hold
each other's pins, so start at I-03, which is exactly the trusted path the amendment changes. Then
deliberately repeat the failing shape:
1. Start a pairing.
2. Let one phone's screen time out (or switch it to another app) before confirming.
3. Confirm that the other phone keeps running, and that both reach `CONNECTED` once paired again.

A first-time I-02 needs the user's authorisation to *Forget* the pairing on both phones.

**Recorded 19 October 2026.**
- **I-03 and the trusted half of this procedure:** PASS on both phones.
- **The first-time half cannot run.** Neither app has a *Forget peer* control (STATUS §4 problem
  126), so I-02, I-16, I-20 and the pairing-interruption case are BLOCKED until one exists.
- See [PHASE9BA_ANDROID_ANDROID_FULL_QUALIFICATION.md](PHASE9BA_ANDROID_ANDROID_FULL_QUALIFICATION.md).

## Phase 9B-A Keystore TLS identity additions (18 October 2026)

[ADR-017 Amendment A1](DECISIONS/ADR-017-identity-key-and-certificate.md#amendment-a1--18-october-2026--the-android-identity-key-must-also-authorise-digest_none-and-an-identity-created-without-it-is-replaced-only-by-the-user),
STATUS §4 problem 122. The first two-phone run ([PHASE9BA_ANDROID_ANDROID_PHYSICAL.md](PHASE9BA_ANDROID_ANDROID_PHYSICAL.md))
failed I-02 because Android Keystore refused Conscrypt's TLS signature. Every JVM TLS test had
passed throughout, because their software keys carry no digest authorization. **Run these on a
real Android Keystore before claiming anything about Android TLS:**

- `KeystoreTlsIdentityTest` (`network` instrumented, real Keystore keys, disposable aliases in the test
  package's own Keystore namespace; it cannot reach `com.ridelink.app`'s keys):
  - a SHA-256-only key is refused `NONEwithECDSA`, and a handshake with it fails as server and as client;
  - the amended key signs both the certificate and the TLS digest;
  - two Keystore identities complete a mutual TLS 1.3 handshake, see each other's SPKI and derive
    equal SAS digits (asserted, never printed);
  - re-issue keeps the SPKI;
  - an incompatible identity is reported, not replaced, and the explicit replacement makes a new
    SPKI, keeps the legacy entry byte-for-byte, presents only the new key, and refuses to run twice;
  - a failure after key generation (certificate issuance or `setKeyEntry`) leaves no entry behind, on
    a fresh store and during a replacement;
  - a failed replacement leaves the legacy identity byte-for-byte unchanged and still reported;
  - an interrupted generation (Keystore's placeholder certificate, RideLink's never written) is
    discarded rather than accepted as `Ready`, and a working identity is never discarded;
  - aliases are deleted afterwards.

  Run it with `:network:assembleDebugAndroidTest`, then `adb -s <serial> install --user 0 -t` and
  `am instrument --user 0`, and uninstall `com.ridelink.network.test` afterwards. Use `--user 0` on a
  phone with a work profile.
- **Never** run `:app:connectedAndroidTest` against a phone carrying the sideloaded release build. The
  debug app has the same application ID and a different signer.
- `IdentityReplacementScreenTest` (`app` instrumented, emulator only): the first tap only asks, Cancel
  replaces nothing, confirmation replaces exactly once, and nothing is offered while a replacement runs.
- JVM:
  - `IdentityKeyAuthorizationTest`: the digest rule.
  - `SingleAliasKeyManagerTest`: TLS presents the resolved alias whatever else the keystore holds, in a
    real handshake.
  - `RideLinkCertificateRecognitionTest`: only RideLink's exact encoding counts as a finished identity.
- **Intentional:** while a replacement is unconfirmed, local music is unavailable too, because nothing
  is built. Check that the replacement screen says so, and that music works again straight after
  replacing.
- **Physical retest after the user authorises identity replacement**: install the reviewed build on
  both phones as an in-place update (`tools/sideload/android.sh install`, no `--clean`). Each phone
  shows the replacement screen; confirm on each. Then re-run I-01, I-02 (compare the six digits), I-03
  and the rest of §5 in order.

## Phase 8.5 UI polish additions

See [UI audit and evidence](PHASE8_5_UI_POLISH.md) and [native fixture instructions](../tools/ui-qa/README.md).
Run Android `UiLabelsTest` / `RideModeUiStateTest`, Swift `UiPresentationTests`, and Android
`PresentationActionsTest`. Preserve the full Phase 8 authority/lifecycle suites. Test labels for
late distributed debt after End Ride with local transport ownership, connection loss overriding
stale sync diagnostics, Modes A–E wording, and permission/failure guidance. Exercise PTT start,
stop and disposal release through accessibility actions; remove the second of two equal-hash queue
items and require exactly its queue-item ID.

Render native Ride states: idle, intercom, music, combined, PTT-held, muted, reconnecting,
disconnected, sync failure, waiting for content and long titles. Render setup discovery/connection/pairing/security,
voice permission failure, empty/playing/paused music, transfer and duplicate queue. Inspect native
large and small phone viewports, both appearances, scaled text, safe areas, scroll reachability and
library keyboard behavior. Captures with OS dialogs or unfinished launch transitions are invalid.
Fixtures are passive rendering evidence, not authenticated two-phone or physical audio evidence.
All Phase 9 sunlight/gloves/mounting/background/Bluetooth/audible-sync/battery/thermal/riding gates
remain **DEFERRED — PHYSICAL QUALIFICATION**.

## Project audit additions (24 September 2026)

Regressions added by the Phase 9 readiness audit ([PHASE9_READINESS.md](PHASE9_READINESS.md)). Each
fails with its fix neutralised; the neutralisation used is named in STATUS §4.

| Problem | Test | Proves |
|---|---|---|
| 101, 108 | `IntercomStopOwnerTest` (Android, 5 cases) | `requestStop` does not make its caller wait, so the release and the service stop run on the process scope; `AlreadyReleased` releases once; `TimedOut` never releases; a stop never releases the service of an intercom started after it was requested. That `MainActivity` calls the owner is wiring these cannot see |
| 103 | `HelloExchangeDeadlineTest` / `HelloExchangeDeadlineTests` (both platforms, real TLS) | a peer silent after TLS is closed by the listener, which then still serves a real peer; a dial to a silent peer ends in `LinkLost` instead of parking the reconnect ladder |
| 106 | `AVAudioEnginePlayerTests.testPauseThenResumeContinuesFromThePausePointAndEndsExactlyOnce` (iOS, real engine, real fixture) | pause → play continues from the pause point and publishes nothing after end of media |

**MANUAL REQUIRED**, and not closed by any of the above: problem 101 on a device (rotate inside the
release window); problem 102's device-to-device migration (two Android phones); problem 104
(Android music under a navigation prompt, a call and a helmet disconnect); and problem 105 (iPhone
route change and Start Intercom while music plays).

## Phase 8 release-hardening additions

See [Phase 8 evidence](PHASE8_RELEASE_HARDENING.md), ADR-029 and
[ADR-024 Amendment A11](DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a11--22-september-2026--local-work-capacity-is-reserved-before-delivery-never-refused-after-it).
Run the shared recovery FSM vectors, ReleaseLifecycleProperty, LogRetention, SessionWorkLedger,
SyncPlaybackDeliveryAudit (including the local-work-capacity, send-failure, generation-boundary,
ride-boundary, boundedness and below-capacity liveness regressions), SyncPlaybackTwoPeer (including
the capacity-boundary two-peer regression, which asserts that a command the peer received is never
abandoned locally) and SyncPlaybackDrift endurance tests on both platforms.

**Delivered and accepted authority across End Ride** ([ADR-024 A12](DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a12--23-september-2026--delivered-authority-outlives-its-local-ride)
and [A13](DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a13--23-september-2026--an-accepted-clock-held-command-is-distributed-debt)).
Run iOS `SyncPlaybackTwoPeerTests` (real TLS) and `SyncPlaybackAcceptedObligationTests`, and Android
`SyncPlaybackDeliveredAuthorityTest` and `SyncPlaybackAcceptedObligationTest`. A13's cases, mirrored:
A — a follower's clock-held, **accepted** C1 survives its own End Ride and completes on both peers,
asserting by name that "L applied C1, F accepted C1, F discarded C1" never holds; B — the same across
End + a nominal Start, keeping Ride-1 provenance; C — genuine Ride-2 C2 established while C1 is parked
after its pop wins, with C1 changing no identity, timeline, ride owner, epoch token, diagnostics,
player step or sequence floor; D — G1's held command dies with G1 and G2 progresses from its own
`command_seq` 1; E — clock-ready but capacity-starved, C1 stays at the head, one wait per retry pass,
no spin, no refusal counted, exact release once; F — a snapshot covering C1's `command_seq`
supersedes it (counted, never ride-retired, applied once) and `lastAppliedSeq` follows the represented
snapshot; plus End Ride's stream partition (accepted debt and queue state kept in order, held
reconciliation cancelled), the retry cadence for a second hold in one session, and the held stream's
own bound across End Ride. The round-7/8 cases in §3.1c that expected a held **accepted** command to
be discarded on ride retirement are superseded by A13: they now expect completion with original
provenance and applied truth only at representation.

**Transport ownership after distributed debt** ([ADR-024 A14](DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a14--23-september-2026--finishing-distributed-authority-never-reopens-local-transport-ownership)).
Run iOS `SyncPlaybackTransportOwnershipTests` and Android `SyncPlaybackTransportOwnershipTest`, which
use the **real** `SyncPlaybackGateAdapter` (and, on iOS, the real `SyncPlaybackPresenter`). A — a
follower's accepted, clock-held C1 finishes after End Ride (SCHEDULED, a parked start, SYNCED) and
ownership stays local on every reader, while the published snapshots satisfy the pre-A14 derivation
`role != nil && syncState != .inactive`; the leader's delivered C1 likewise. B — after that, the real
gate returns false for Play, Pause, Seek, Next, Previous and TrackEnded, and nothing is enqueued, sent
or played. C — a local Pause/Next is declined by the gate (Phase 3's path) and all five coordinator
entry points called directly refuse fresh authority. D — a nominal Start Ride, a surviving role and
SYNCED together are still local; Play-synced reopens ownership and Pause/Seek/Next are intercepted
again. E — `role != nil` with ownership off after End Ride and after the debt completes. F — every
publication after End Ride carries local ownership and End Ride is mirrored before it is published.
Plus: a press intercepted immediately before End Ride is refused at admission, and a fresh leader
command after End Ride is still accepted and still activates. The five iOS and four Android existing
tests that issued transport commands in a never-activated session now start synchronised playback
first (Play-synced on a track neither phone holds), assertions unchanged.

**Cross-platform software integration.** Run `tools/crossplatform/run.sh`. It starts the Swift and
Kotlin implementations as two processes joined by a real TCP socket carrying the real protocol and
compares their reports: matching PROTOCOL §4.5 six-digit codes derived from each side's own TLS
exporter, one agreed `session_id`, one ADR-010 leader, both clock estimators ready, each platform's
codecs decoding the other's `PLAY`/`QUEUE_SNAPSHOT`/`STATE_REQUEST`/`STATE_SNAPSHOT`/`PLAYBACK_STATE`,
and a reconnect that re-authenticates silently with a strictly greater generation. Both halves are
inert in ordinary CI. It drives **no UI**, so it does not close the interactive
emulator ↔ simulator journey, and it makes no Bluetooth, audio or physical-device claim. Run ActivityOwnershipTest on an Android emulator: 20 background/foreground and
Activity recreation cycles must preserve the same application/session/music/sync owners.
Run `python3.11 tools/audit_local_only.py` (or a newer Python) and Gitleaks. The security CI
workflow additionally builds and analyzes Kotlin/Java and Swift and reviews PR dependencies.
These gates supplement, rather than replace, the integration and physical matrix below.


**Status:** baseline for Phases 1–2b. Last updated 4 September 2026 (Phase 2b — the two new
intercom/`AUDIO_STATE` vector sets, §3.1b's "what the intercom lifecycle does and does not prove",
and the IA-01…IA-03 / AF-01…AF-10 lines redrawn between policy and platform). Previously 28 August
2026 (Phase 2a — the two voice vector sets, §3.1a, and the V-01…V-11 / A-12…A-15 device gates).
Derived from REQUIREMENTS §17.
Every phase must satisfy its gate here before `STATUS.md` records it complete.

**Governing rule from the brief:** never report a phase complete because code *looks* correct.
Where a step cannot be automated, this plan gives an exact manual procedure with a recorded
result, not a vague instruction to "check it works".

---

## 1. Layers

| Layer | Runs on | Needs hardware? | Speed | Gate |
|---|---|---|---|---|
| **L1 Unit** | JVM / `swift test` | no | seconds | every commit |
| **L2 Shared vectors** | both platforms, same fixtures | no | seconds | every commit |
| **L3 Instrumented** | emulator / simulator | no | minutes | every phase |
| **L4 Two-device integration** | real Android + real iPhone, Wi-Fi | phones only | minutes | every phase touching the wire |
| **L5 Audio hardware** | + helmet unit + TWS | full chain | manual | Phases 2, 6 |
| **L6 Ride** | on the motorcycle | full chain | manual | Phases 6, 7 |

L1–L3 are automatable and must stay green. L4 is scripted but human-triggered. L5–L6 are
manual with recorded measurements — the brief's rule that latency bugs get measurements, not
impressions.

---

## 2. L1 — Unit tests (pure logic)

Targets Android `core` / `RideLinkCore`, which contain no platform types precisely so this layer
can be exhaustive
([ARCHITECTURE §2](ARCHITECTURE.md#2-layering-identical-concepts-on-both-platforms),
[§9](ARCHITECTURE.md#9-module-structure)).

| Area | Cases |
|---|---|
| Envelope codec | round-trip all types; unknown field ignored; unknown `type` ignored; missing required field rejected; `v` mismatch rejected; **262 144 + 1 bytes rejected**; length prefix larger than the cap rejected *without reading the body*; malformed UTF-8 rejected; `payload: null` rejected |
| Session FSM | every legal transition; **every illegal transition rejected without crashing**; `RECONNECTING` returns to the state it left; `BYE` suppresses reconnect; **the audio-release effect appears on exactly the two deliberate ends and on nothing else** — `ENDING`, and the user's retry out of `DISCONNECTED` (ADR-026); asserted in both directions, so an edit that attached it to `RECONNECTING` fails; **closing a duplicate connection produces no transition and no `reconnect_count` increment** |
| Session lifecycle — end and restart (ADR-026) | `ENDING -> IDLE` reached by **production** emitting `TeardownComplete` (never injected by a test); a stalled capture release holds `ENDING` open and a successor is refused outright; a retired session's parked teardown cannot clear the successor's voice controller, relay sinks or sender lifetime; a successor's `startListening` waits for the predecessor's teardown; a link blip is not a session end (epoch, capture and foreground service all survive); `RetryRequested` reaches `DISCOVERING` from `DISCONNECTED` and is refused everywhere else; `shutdown()` detaches only the sinks the session installed. Android `SessionLifecycleRestartTest` (13 cases) + `SessionTeardownOwnerTest` (3); iOS `SessionTeardownOwnershipTests` (5) — see §3.1c for what iOS **cannot** cover |
| Connection dedup | larger `conn_tiebreak`'s outbound connection survives; both peers compute the same verdict from the same pair; equal tiebreak ⇒ both close and regenerate; inbound connection while `CONNECTED` ⇒ `session_already_active` with no state change; **`HELLO` applied at most once**; the loser never reaches capability exchange |
| SAS derivation | the ten vectors of [PROTOCOL §4.5.2](PROTOCOL.md#452-sas-golden-vectors); output is **always exactly 6 characters**, all digits; `000000` renders as six zeroes; leading-zero cases; values at and past 999 999; big-endian byte order (a little-endian reading must fail the vectors); bytes 4…31 of the exporter output do not affect the result |
| SPKI identity | `identity_spki_sha256` formatting (`sha256:` + 64 lowercase hex, uppercase **rejected**); pin match; **pin mismatch ⇒ `pin_mismatch`, never auto-re-pair**; certificate re-issued with unchanged SPKI ⇒ still trusted; expired certificate ⇒ `certificate_invalid`, *not* `pin_mismatch`, and it outranks a pin mismatch; `HELLO.identity_spki_sha256` disagreeing with the TLS certificate ⇒ `identity_mismatch`, checked **before** pairing is offered |
| **DER encoding** (ADR-017) | definite length in minimal form at the 127/128, 255/256, 65 535/65 536 boundaries; non-negative INTEGER minimal two's-complement (redundant leading zero stripped, necessary one kept); the 91-byte P-256 SubjectPublicKeyInfo; a fixed TBSCertificate byte-for-byte from fixed inputs; **a compressed or wrong-length public-key point is rejected before it can be hashed into an identity** |
| **Certificate validity** | inclusive window boundaries; one second either side; UTCTime round-trip across the epoch, a pre-1970 instant (floor vs truncating division), leap days, and the RFC 5280 2049/1950 pivot; `plusYears` clamps 29 Feb rather than rolling into 1 March |
| **Pairing state machine** (PROTOCOL §4.5) | no pin is written until **both** sides confirm, in either arrival order; either side rejecting writes nothing; a `PAIR_REQUEST`/`PAIR_RESULT` whose advertised identity contradicts the certificate ⇒ `identity_mismatch`; a replayed `PAIR_RESULT` cannot pair twice; **a missing exporter fails the exchange rather than displaying an unbound code**; an existing pin for the same `peer_id` is never overwritten |
| **Trust gate** (ADR-019) | the complete `(ControlEvent, status) -> SessionEvent` cross-product from `session-gate/`, on both platforms; **no `Connected` row, from any status, produces `PairingSucceeded`**; `PairingRequired` produces no transition from any status; `CONNECTING` is reachable only from `PeerTrusted` or `PairingSucceeded` (from `PAIRING`, or `DISCOVERING` per ADR-019 Amendment A2); a link lost in `PAIRING` (either reason) exits to `DISCOVERING` rather than wedging |
| **Session integration** (ADR-019, real TLS, both platforms) | unknown peer ⇒ the FSM stays in `PAIRING` and **no `Connected` is emitted** before pairing succeeds; exactly one SAS prompt per device even on a simultaneous first meeting, and both show the same six digits; one user confirming alone writes no pin and reaches nothing; both confirming ⇒ one pin per side, code cleared, `PairingRequired` → `PairingSucceeded` → `Connected`, statuses `PAIRING` → `CONNECTING` → `CONNECTED` with neither skipped, and **one dial per side** (pairing must not open a second TLS connection); either side rejecting ⇒ no pin, no `CONNECTED`, `reconnect_count` unchanged; a matching pin ⇒ `PeerTrusted` → `Connected` with no prompt; a re-issued certificate around the same key ⇒ still silent; `forget` ⇒ the next connection asks again; the same `peer_id` with a different key ⇒ `pin_mismatch`, no prompt, stored pin untouched; `StartRide` rejected while `PAIRING` |
| **Trusted-peer persistence** | survives a new store instance; `last_seen_at` refresh allowed, pin replacement refused; `forget` then re-pair allowed; a corrupt store reads as empty rather than crashing at launch; a record with a malformed identifier is dropped, not adopted; writes are atomic; the local `peer_id` is generated once and then stable |
| Clock estimator | offset recovery from synthetic samples with known truth; outlier injection (one 500 ms spike in 11); all-samples-bad ⇒ no estimate rather than a wrong one; EWMA convergence; 30 ms step rejected until confirmed twice |
| Drift ladder | boundary values 24/25/119/120/121/1999/2000/2001 ms **in both signs**; hysteresis (engages at 25, releases only below 15, no oscillation); a repeated identical nudge re-emits nothing; 3-seeks-in-60 s ⇒ sync-failed; a seek outside the 60 s window does not count; rate restored to exactly 1.0 after convergence, on pause, on failure and on session loss; **ladder suspended while either peer reports `route_state: "transitioning"`, and a transition does not advance the hard-seek counter**; once failed, every subsequent action is none; **ADR-004 Amendment A1:** the tiers act on the inter-phone error against a settled leader reference (none, paused, before the 1.5 s settle, older than 12 s, or within 1.5 s of this device's own seek ⇒ no decision and any nudge released), a common-mode lag is never chased, a differential one is, the hard-seek target adds the learned restart compensation (learned from the seek's residual, clamped 0–1 000 ms, discarded across an anchor change, forgotten on a route transition and a pause's pending seek, kept by `newEpoch`, cleared by `reset`); **PR #32 review:** a route change — either peer transitioning, or the local route-transition count moving, including between two ticks — forgets the learned compensation while playing, paused or failed, and a reference stamped after the local sample is never usable; **review round 2:** a reference measured against a replaced anchor (instant or position) is never usable, and correction resumes on the first reference for the new anchor — **done, both platforms, `protocol/vectors/drift/`** |
| Command ordering | the full `(role, last_applied, incoming) -> decision` cross product; duplicate `command_seq` dropped; stale dropped; `command_seq: 0` is an intent at the leader and a **role violation** at a follower; an authoritative `command_seq` arriving *at the leader* is a role violation; past `effective_at` applied immediately and counted; `stale_revision` refused and answered with a fresh snapshot — **done, both platforms, `protocol/vectors/ordering/`** |
| Queue algebra | add/remove/move; sparse `order` renumbering, including the insert that exhausts a gap; concurrent mutations serialised by the leader; `queue_item_id` idempotent under retry; the same `track_hash` twice as two independently removable entries; removing the current item hands to its successor; next past the last item stops, previous at the first stays; snapshot adopted wholesale with its revision verbatim; **every no-op leaves `queue_revision` unchanged**; **1 000**-item cap enforced at `QUEUE_ADD` (corrected from 2 000, ADR-024 §6) — **done, both platforms, `protocol/vectors/queue/`** |
| **Session clock** (Phase 5) | `session_us = local_mono_us + offset_to_leader_us` round-trips for positive, negative and very large offsets; nearest-rank `rtt_p95` on 0/1/2/20/100 samples; `LEAD` at and past its 120 ms floor (rtt 29 999/30 000/30 001 us) and its 2 s ceiling; a `null` rtt yields the floor rather than a fabricated zero; a deadline at, one microsecond before, and long before now — **done, both platforms, `protocol/vectors/session-clock/`** |
| **Playback timeline** (Phase 5) | a paused timeline never advances; a playing one advances 1 ms per 1 000 us; before the anchor the expected position is the anchor (never a negative extrapolation); microsecond division truncates identically on both platforms; a known duration clamps the top and an unknown one does not; drift's sign says which way to correct — **done, both platforms** |
| **Phase 5 message codecs** | every required field missing, every field wrong-typed, a numeric field sent as a string or a non-integral number, uppercase hex rejected, ULID alphabet (I/L/O/U excluded), every bound at and one past its edge, `PLAYBACK_STATE`'s nullable identity fields absent vs explicitly null vs present, `QUEUE_SNAPSHOT.current_index` required-but-nullable, duplicate `queue_item_id` in one frame rejected, unknown `position` degrading to `end`, unknown-field tolerance, and **every accepted row re-encoding to a pinned payload** — **done, both platforms, `playback-messages/` + `queue-messages/`** |
| Manifest diff | presence classification for all 6 states; delta correctness; `content_hash: null` entry is displayable but not transferable |
| **Manifest paging — sizing** | page assembly for **1**, **1 000** and **5 000** entries; every emitted page ≤ the negotiated budget *measured as encoded bytes*; `page_count` and `total_entries` match what was emitted; a 5 000-entry manifest whose single-frame form would exceed 256 KiB is emitted as multiple in-cap pages |
| **Manifest paging — pathological metadata** | 512-scalar title/artist/album/filename; 4-byte-UTF-8 (emoji, CJK) metadata; metadata full of characters requiring JSON escapes; **every one still produces at least one valid page and no page over the cap**; identity fields never truncated |
| **Manifest paging — digest** | digest is order-dependent; identical entry sets in a different order produce different digests; `content_hash: null` entries contribute via `quick_id`; both platforms compute byte-identical digests from the same vector |
| **Manifest paging — failures** | missing page (gap in `page_index`); duplicated page; pages reordered; wrong `manifest_id`; `manifest_revision` changed mid-stream; delta whose `base_revision` ≠ local revision; `MANIFEST_END` count mismatch; `MANIFEST_END` digest mismatch; interrupted stream (no `MANIFEST_END`); page-timeout expiry; malformed page JSON; non-empty `removed[]` on `kind: "full"`. **In every case: the correct error code, staging discarded, and the previously accepted manifest and `manifest_revision` unchanged** |
| **Manifest paging — concurrency** | a new `MANIFEST_BEGIN` while one is open aborts the first and discards its staging; `MANIFEST_ABORT` discards staging silently and keeps the previous manifest; restart after abort succeeds |
| Audio state | `AUDIO_STATE` round-trip; `revision` monotonic **within one `revision_epoch`** — a lower revision is dropped, and a revision from a *replaced* sender lifetime is dropped separately (§4.4.2); `media_quality` derived correctly from the effective output profile; unrecognised enum value from a peer treated as `unknown`, not rejected; all six representable situations of [PROTOCOL §4.4](PROTOCOL.md#44-audio_state--effective-runtime) encode and decode |
| Hashing | `quick_id` and `content_hash` against fixed vectors; files smaller than 128 KiB (the quick_id window overlaps — must not double-count); empty file; 0-byte and 1-byte edge cases |
| **Local queue** (`LocalQueue`, Phase 3) | add/remove/move/clear/next/previous/select over `LocalQueueItem`; current-item-removed hands playback to its successor or stops if none; next past the last item stops (no wraparound); previous at the first item is a no-op; a duplicate track queued twice is two independent, independently-removable entries |
| **Track-end edge detection** (`TrackEndEdge`, Phase 3) | fires exactly once on the transition into `ended`/`FILE_MISSING`; a repeated emission describing the same finish does not re-fire; the exact two-emissions-for-one-finish shape a real player binding produces (found on Android, generalized to both platforms) does not double-advance a queue |
| **Metadata normalization** (`MetadataNormalizer`, Phase 3) | missing/blank title falls back to the extension-stripped filename; missing artist/album fall back to fixed literals; NFC-only normalization (no transliteration); clamped to 512 Unicode scalar values, matching PROTOCOL §8.1's manifest bound exactly |
| **Index reconciliation** (`IndexReconciliation`, Phase 3) | new/still-present/missing set partition from two `QuickId` sets; a rename is invisible (unchanged content ⇒ unchanged `QuickId` ⇒ still-present); byte-identical duplicates collapse to one still-present id regardless of how many locations a scan found |
| Leader election | smaller `peer_id` wins; stable across reconnect; disagreement ⇒ `leader_mismatch`; **leadership unaffected by which side initiated the surviving connection** |
| Redaction | paths → basename; `peer_id` → 6 chars; `identity_spki_sha256` → 6 hex; `conn_tiebreak` → 6 hex; **SAS / bulk tokens / TLS secrets have no log path at all** (assert by planting a secret and searching the entire emitted log for it) |

**Coverage intent:** `core` / `RideLinkCore` ≥ 85 % line coverage. Coverage is a smoke alarm,
not a goal — the boundary cases above matter more than the number.

---

## 3. L2 — Shared protocol vectors

The seam that keeps two independent implementations honest. Same `protocol/vectors/*.json`,
two table-driven runners, identical expected output. Files listed in
[PROTOCOL §11](PROTOCOL.md#11-test-vectors).

**Gate:** every vector passes on **both** platforms. A vector passing on one platform only is a
release blocker, not a warning.

Vector directories that exist specifically because of the correction pass:

| Directory | Why it must be shared rather than per-platform |
|---|---|
| `sas/` | A big-endian/little-endian or padding disagreement here means two different six-digit codes on the two screens, which is indistinguishable from an attack. Ten fixed exporter outputs, fabricated, with expected `sas6` |
| `manifest-paging/` | Page boundaries must be computed the same way on both sides, or one peer's pages are rejected by the other. 1 / 1 000 / 5 000 entries plus pathological metadata |
| `manifest-paging-errors/` | 38 rows (Phase 4A): sequencing, digest, timeout, sender abort and link-loss failures, SEC-012's staging bounds and empty-page refusal; each asserts the error code *and* that the live manifest is unchanged |
| `manifest/` | Presence/delta classification across all six local-vs-remote states; a platform that disagreed here would show one peer a track as available when the other peer's manifest no longer lists it |
| `manifest-messages/` (ADR-023) | Field-level `MANIFEST_*` envelope validation: every required field, every wrong type, malformed `manifest_id`/digest, the 512-scalar display-field clamp enforced at parse time as well as at build time, a fullwidth-hex digest refused (SEC-011). 36 rows |
| `transfer-messages/` (ADR-023) | Field-level `TRANSFER_*` envelope validation: malformed/uppercase/truncated `content_hash`, negative/overflow `size_bytes`, malformed `transfer_id`, chunk-count-vs-size-bytes cross-check, `bulk_token` shape. A bound enforced on one platform and not the other means a malicious or malformed offer one phone rejects and the other accepts. Fullwidth-hex `content_hash`/`bulk_token` refused (SEC-011). 46 rows |
| `transfer-fsm/` (ADR-023) | The transfer state machine (IDLE→QUEUED→NEGOTIATING→TRANSFERRING→VERIFYING→COMPLETE/FAILED/CANCELLED): the full `(status, event) -> (status, actions)` cross-product, mirroring `voice-fsm/`'s shape, including that every terminal status stays terminal. 47 rows |
| `session-clock/`, `ordering/`, `drift/`, `queue/` (ADR-024) | Phase 5's four pure tables. A drift ladder that disagreed about the 120 ms boundary, or a queue whose revision advanced on a no-op on one phone only, would desynchronise two devices with no error anywhere — the exact silent divergence this directory exists to catch. Each is regenerated by an independent third transcription in `tools/`, and the two platforms' runners assert the identical rows |
| `playback-messages/`, `queue-messages/` (ADR-024) | Field-level `PLAY`/…/`PLAYBACK_STATE` and `QUEUE_*` validation, 94 + 85 rows. Accepted rows assert the **re-encoded** payload, so encode and parse are pinned as inverses and an unknown field provably cannot survive a round trip. `queue-messages/` additionally asserts structurally that no encoder can emit a `status` field — the one ADR-024 §6 removed from the wire |
| `bulk-framing/` (ADR-023) | The RLB1 binary bulk-frame header: magic mismatch, negative/overflow `byte_length` (unsigned-length parsing, never a signed-overflow "negative length"), oversized chunk, truncated header, the exact 64 KiB boundary, multiple frames in one buffer, one-byte-at-a-time feed. A parser that allocates before validating length here is the resource-exhaustion vector ADR-023 exists to close. 15 rows |
| `identity/` | SPKI formatting and pin semantics, including certificate re-issue with an unchanged key; the DER length/INTEGER encodings and the exact TBSCertificate bytes. A one-byte difference here produces a different `identity_spki_sha256` on one phone than the other, which presents to the user as an unexplained `pin_mismatch` mid-ride — i.e. exactly what a real attack looks like |
| `dedup/` | `conn_tiebreak` pairs ⇒ which side's initiated connection survives. Catches an implementation that conflates initiator with leader |
| `hello/` (SEC-008, ADR-012 A9) | What a `HELLO` carries and how one is decided. Two outgoing rows pin the exact five-field payload for fixed inputs. Twenty-two incoming rows cover current and v1 `HELLO`s with and without the removed device metadata (including partial and hostile metadata), the advisory SPKI, every required field missing or invalid, and pin decisions, each with the acceptor's verdict. A phone that put device metadata back into `HELLO`, or that let metadata rescue a malformed one, fails here. 24 rows |
| `hex-identifiers/` (SEC-011) | Every hex identifier kind ⇒ valid or not, over canonical, boundary, uppercase, length and non-ASCII values. A `peer_id` of fullwidth digits validated on iOS and was refused on Android — one phone accepting an identifier the other cannot represent. 96 rows |
| `display-name/` (SEC-009, ADR-012 A5/A7) | The one sanitising rule for a name another phone chose: what is removed, what is kept (ZWJ/ZWNJ, every script, emoji), the 64-scalar limit, and — since Phase 4B — that **no normalisation** is applied, so the result is the same on both phones and idempotent. Before Phase 4B the two platforms' NFC disagreed on ~20% of a differential fuzz. 69 rows |
| `transfer-admission/` (SEC-012, ADR-023 A8) | Whether an offered file may be written at all, and the receive byte budget. One phone writing a file the other would refuse is a disk-exhaustion difference, not a cosmetic one. 25 rows |
| `ulid-identifiers/` (Phase 4B P2) | Every ULID identifier kind ⇒ valid or not, over canonical, boundary, lowercase, excluded-letter, length and non-ASCII values. iOS accepted U+212A KELVIN SIGN as `K` (canonical equivalence) where Android refused it. 116 rows |
| `connection-admission/` (ADR-030) | The local admission rules both phones must apply identically: §4.5's pairing rate limit step by step (sliding window, refusal not recorded, independent addresses, eviction when full), the unauthenticated-connection bound (8 total, 2 per address, exact release) and the pre-authentication frame budget (16), plus every constant. 19 rows from SEC-002/SEC-004; Phase 3B added 18 (pairing permission 4, pairing-mode window 6, security alerts 8): **37 rows** across six tables (recounted 1 December 2026, Phase 4B) |
| `session-gate/` | The trust gate (ADR-019): every `ControlEvent` × every session status ⇒ the `SessionEvent` it implies. A platform that read `Connected` as implicit pairing success would let an unknown peer reach `CONNECTED` before the six digits were shown — which is what happened, and what no per-platform test caught. Generated by `tools/generate_session_gate_vectors.py`, an independent third transcription of the rules; edit the generator, never the JSON |
| `audio-state/` | The `AUDIO_STATE` message (PROTOCOL §4.4/§4.4.1): §4.4's representable-states table encoded, every field missing and every field wrong-typed, both bounds at and past their edges, explicit-null versus absent nullable fields, derived `media_quality` for every profile value, the publisher's monotonic `revision` including the states that must **not** move it, the `revision_epoch` that scopes it (§4.4.2, ADR-021 Amendment A7) — minted only by the same step that restarts the counter, and on the receiving side: a new epoch accepted over a higher floor, a superseded one refused and counted separately from a stale revision, and the 8-epoch bound's evicted lifetime read as new again — and the receiver dropping anything not strictly greater **within one epoch**. Both platforms also **scan the file's data** for platform audio vocabulary, which ADR-016 forbids from the wire — so a future field that leaked `A2DP` or a headset model fails a laptop test rather than reaching a peer. 98 rows, generated by `tools/generate_audio_state_vectors.py`, which self-checks that privacy invariant before writing |
| `intercom/` | The intercom transmission gate (ARCHITECTURE §6.3, ADR-021 §4): `(policy, state, input) -> (state, actions, transmitting)` across all five modes, the five presets field for field, both wire-mode mappings, and the VOX threshold/hangover edges. Its central invariant is that **no action can open or close capture** — a gate implemented on one phone as "PTT opens the mic" would thrash a Bluetooth endpoint per utterance, which is the product's single largest risk. 58 rows, generated by `tools/generate_intercom_vectors.py`, an independent third transcription; edit the generator, never the JSON |
| `voice-signal/` | The `VOICE_*` message layer (PROTOCOL §7.4/§7.5): every required field, every wrong type, every bound at and one byte past its limit, both nullable fields, and unknown enum tolerance. A bound enforced on one platform and not the other means an oversize SDP the iPhone accepts and the OnePlus refuses. 70 rows, generated by `tools/generate_voice_signal_vectors.py` |
| `voice-fsm/` | The voice negotiation table (PROTOCOL §7.3/§7.8): `(role, status, input) -> (actions, new status)`. This is where the offerer rule, glare, the generation guard and "a link loss must not close the capture device" live, and all four are properties of the *table*. **63 rows** as of the thirty-sixth session (**107** when recounted on 1 December 2026, Phase 4B, after ADR-020's later amendments), which added four for `NegotiationSendFailed` — its two accepting cases and its two guard cases — and the file-level invariant that it may never release capture, never send, and never act on a generation the state does not hold (ADR-020 Amendment A6). Generated by `tools/generate_voice_fsm_vectors.py`, an independent third transcription; edit the generator, never the JSON |
| `resync-messages/` (Phase 7, ADR-028) | Field-level `STATE_REQUEST`/`STATE_SNAPSHOT` validation (PROTOCOL §10): required-field absence, wrong types, integer boundaries, the queue's 1 000-item cap, content-hash validation, `STATE_SNAPSHOT.playback`'s two nullable identity fields, unknown-field tolerance, oversize rejection, malformed queue, manifest-revision bounds, transfer-list bounds, round-trip encode/decode. `STATE_SNAPSHOT.playback`'s shape reuses PLAYBACK_STATE's own field set (minus the two ordering values `STATE_SNAPSHOT` carries at its top level instead) and `.queue` reuses `QUEUE_SNAPSHOT`'s own parser — no second, possibly-diverging copy of either. A leader whose `STATE_SNAPSHOT` disagreed with a follower's `QUEUE_SNAPSHOT`-based field validation on one platform would accept a resync payload the other platform's follower rejects. Generated by `tools/generate_resync_vectors.py` |

**Discipline:** every wire bug found on a device gets a vector added *before* the fix.

### 3.1b Phase 2b intercom — what is proven on a laptop, and what is not

**Proven, and it is the invariant the phase exists for.** The intercom transmission gate is a pure,
mirrored table pinned by `protocol/vectors/intercom/` (58 rows, both platforms, one file), and its
central property is enforced by the vocabulary rather than by review: `IntercomAction` has three
cases and **none of them can open or close the capture device**.

| Property | Evidence |
|---|---|
| PTT gates transmission and nothing else | `VoiceControllerIntercomTest[s]`: 50 press/release cycles ⇒ 100 track-enable flips, **1** capture open, **0** capture closes, no `PeerConnection` rebuild, `voice_session_id` unchanged |
| Mute likewise | 10 mute/unmute cycles ⇒ same counts |
| Mute, an interruption and a closed capture path all win over an open gate | `intercom/` rows across all five modes, plus the controller-level interruption test |
| A policy switch cannot inherit a held button or an open VOX gate | `intercom/` `PolicySelected` rows, asserted as a property over the whole file |
| The wire's `mic_muted` is exactly `!transmitting` | `IntercomTransmissionTest[s]`, and the gate is its single source in the controller |
| A gated policy's track starts disabled, including after a reconnect rebuild | `VoiceControllerIntercomTest[s]` — the controller pushes the gate's value after every `engine.start` |
| Arrival order of a batch of intercom commands cannot change the outcome | `IntercomCommandMailboxTest[s]`: every permutation of a five-command batch drains to one state, and any batch containing a reason not to transmit drains to "off" |
| `AUDIO_STATE` round-trips, bounds hold, `revision` is monotonic on both sides **and scoped to one sender lifetime** | `protocol/vectors/audio-state/` — 98 rows across five groups, both platforms |
| An `AUDIO_STATE` revision floor belongs to exactly one remote sender lifetime, across a real session boundary | `AudioStateSenderLifetimeTest[s]` — 9 mirrored rows each, two real `ControlSessionManager`s on real TLS; `SessionCoordinatorAudioStateLifetimeTest` for the coordinator's own decisions (Android only, §4 problem 48) |
| No platform audio vocabulary can reach the wire | The codec has an explicit field list, **and** both platforms scan the shared vector data for `a2dp`, `hfp`, `sco`, `AVAudioSession`, `AudioManager`, a device name and a headset model |
| An unauthenticated peer's `AUDIO_STATE` never reaches the app | `VoiceAuthenticationGateTest[s]`, over **real TLS** with two real unpaired peers, refusals *counted* so the test cannot pass vacuously — and the same frames **are** delivered once both users confirm |
| `stable -> transitioning -> stable`, `shouldResume`, a media-services reset, and a stale-generation callback | `AudioSessionLifecycleTest[s]` — the pure reducer, on both platforms |
| ARCHITECTURE §6.4's readiness rules, including "never open capture from the background" | `RideStartPolicyTest[s]`, over the whole 2^7 request cross-product |
| The iOS notification path is bounded, generation-tagged at the callback boundary, and drains in a real (not merely documented) safety priority, and survives repeated End → Start cycles | `AudioSessionSignalBoxTests`, rewritten for the eleventh session's hardening pass (ADR-021 Amendment A1, findings A–C) — every arrival permutation of the three signal kinds, concurrent producers, and several open→finish cycles in a row |
| The Android microphone foreground service cannot be told to stop before capture is actually released | `VoiceControllerStopAwaitTest` (ADR-021 Amendment A1, finding F) — a controllable suspend gate proves `stopAndAwaitRelease()` waits for `audioSession.close()` to complete, not merely for it to be called; a link loss does not resolve a pending call |
| ...but also is not left stuck running once an initially-timed-out release is later proven complete by `shutdown()`'s own wait | `SessionCoordinatorEndingEffectTest#shutdown after a release timeout still lets the same stalled release finish` (ADR-021 Amendment A5) — the foreground service is proven to eventually stop, exactly once, once the same stalled release is later proven complete; kept distinct from the release-never-completes case (`an audio release timeout does not stop the foreground service`), where the service correctly never stops |
| Android `VoiceController` diagnostics writes from three independent execution contexts (the mailbox consumer, the diagnostics-poll coroutine, the platform route-sink callback thread) cannot lose one another's fields | `VoiceControllerDiagnosticsRaceTest` (ADR-021 Amendment A1, finding H) — 300 concurrent iterations per pairing, two independent field pairings |
| Android `close()`'s communication-device listener stays registered until its own transition actually settles — by a synchronous confirmation, an asynchronous one, or the failure-protection timeout — and is torn down only after, never merely once every platform call that *could* provoke a confirmation has been made | `TransitionSettlementGateTest` (the suspend/resume primitive in isolation, ADR-021 Amendment A3) and `AndroidVoiceAudioSessionCloseOrderingTest` (the same call sequence `close()` uses, built from a recorded fake since `AndroidVoiceAudioSession` cannot be constructed off-device) — proves the ordering policy; run 100 consecutive times, 0 failures |

**Not proven, and none of it may be reported as passing:**

| Absent | Why it cannot be tested here |
|---|---|
| Any audio captured or played, on either platform | No microphone and no speaker in a headless run. Unchanged from Phase 2a |
| `AVAudioSession` and `AudioManager` themselves | Still unavailable off-device. Phase 2b moved every *decision* out of them into `AudioSessionLifecycle`, which **narrows** what is untested to the API calls — it does not make them tested |
| `RideForegroundService` | Needs a device. Whether the `microphone` type is accepted, whether the notification actions work on a lock screen, and whether `ForegroundServiceStartNotAllowedException` fires in practice are device facts |
| The Android WebRTC media path | Unchanged: `PeerConnectionFactory.initialize` needs an Android `Context` |
| **Microphone-driven VOX** | No level source exists on either platform (ADR-021 §6). The threshold/hangover machine is tested against a *supplied* level; nothing supplies one. **PENDING REAL AUDIO INPUT / LATER HARDENING** |
| Route `confidence` | Still `assumed` on both platforms, and both mappers' tests still **assert** `assumed`. A-12/A-13 are what change that |
| Any route-transition *duration* | The instrumentation exists and is unit-tested; the number it would record is IA-03's and has never been measured on a device |
| **Mouth-to-ear latency** | A-09/V-11. The setup timings this phase adds measure how long the app took to bring voice up; they include no Bluetooth hop, no encoder and no jitter buffer, and **network RTT is not latency** |

### 3.1bb Session lifecycle — end and restart (ADR-026), and the iOS half that is not covered

**Proven, on Android, against production seams.** `SessionLifecycleRestartTest` (13 cases) drives a
real `SessionCoordinator`, a real `ControlSessionManager` and a real `VoiceController` through the
whole end-and-restart cycle. **Nothing in it injects `TeardownComplete` or `RetryRequested`** — the
entire point is to watch production emit them — and the only seams used (`applyEvent`,
`handleControlEvent`, both already `internal` for `SessionCoordinatorEndingEffectTest`) stand in for a
socket, never for a lifecycle decision.

| Property | Case |
|---|---|
| A peer `BYE` reaches `IDLE` with nothing injecting the event | `a peer BYE ends in IDLE without anything injecting TeardownComplete` — and capture release, the foreground-service stop and the control-plane shutdown are all asserted to have happened **before** `IDLE` |
| The user ending the ride does the same | `the user ending the session reaches IDLE the same way` |
| A stalled release holds `ENDING` open, and a successor is refused outright | `a stalled release holds ENDING open and refuses a successor outright` — the "prove it is impossible" half: on the `ENDING` path a successor genuinely cannot begin |
| A retired session's **parked** teardown cannot clear the successor's voice sink, `AUDIO_STATE` sink, sender lifetime or controller | `a parked teardown from the retired session cannot clear the successor's state` — the adversarial interleaving, reached through the retry path |
| A successor's `startListening` waits for the predecessor's teardown | `a successor's control plane waits for the predecessor's teardown`, and `stop then start discovery serialises the two sessions' control planes` |
| A link blip is **not** a session end | `a link blip keeps the sender lifetime, the capture device and the foreground service` |
| Retry recovers an exhausted budget, mints a new sender lifetime, and is refused from every other state | `an exhausted reconnect budget is recoverable…`, `a user retry releases capture…`, `retry is refused from every state but DISCONNECTED` |
| A second session genuinely connects and builds its own voice subsystem | `the second session reaches CONNECTED and attaches its own voice subsystem` |
| `shutdown()` detaches only the sinks the session installed | `TeardownTest#shutdown detaches only the sinks the session owned` (`:network`), mirrored by `SessionTeardownOwnershipTests` |

**Every one of those was verified to fail against the genuine pre-fix behaviour**, by mutating the
production source one property at a time — see `docs/STATUS.md` §2ak for the table of six mutations
and which cases each one broke, including the one mutation the suite does **not** deterministically
catch and why.

**Not proven, and it must not be reported as passing:**

- **iOS's app-target `SessionCoordinator` has no test bundle at all** (§4 problem 22), so the iOS
  *wiring* — which effects `retireSession` awaits, in which order, and that `.teardownComplete` is
  the last statement of the same task — is covered by **code inspection against the Android mirror
  and nothing else**. What iOS does have directly: `SessionTeardownOwnershipTests` (5 cases) over the
  real `SessionTeardownOwner` — the ownership primitive the coordinator is built on, extracted into
  `RideLinkPlatform` for exactly this reason — and over a real `ControlSessionManager` for the sink-
  ownership and diagnostics-reset halves.
- **No restart has happened on a phone.** `NsdManager`/`NWBrowser` teardown-and-restart, a second
  real mDNS advertisement on the same process, and a real second TLS session after a real `BYE` are
  all untested. TEST_PLAN **I-06** is the row that will change that, and it is pending.
- **The foreground service has still never started**, so "the foreground service is stopped exactly
  once on a deliberate end" is proven against a counting fake, not against `RideForegroundService`.

### 3.1c Phase 5 synchronized playback — what is proven on a laptop, and what is not

**Proven, and it is most of the phase.** Every distributed decision Phase 5 makes is a pure, mirrored,
vector-pinned table, and all six new vector sets pass identically on both platforms against expected
values generated by an independent third transcription of the spec: command ordering including both
role violations, the drift ladder with its boundaries, hysteresis, seek budget and route suspension,
the queue algebra including every no-op that must not advance a revision, the session-clock mapping
and the scheduling lead, and field-level validation of all twelve message types with encode/parse
pinned as inverses.

Above the tables, both platforms' coordinator suites drive the real wiring with fake players, fake
content and a **virtual monotonic clock**: pre-roll before the deadline, start exactly at it, a past
deadline applied immediately and counted, a superseded epoch's timer never firing, a session boundary
landing *inside* content resolution killing the command, the availability gate refusing a
remote-only track, the rate restored to exactly 1.0 on link loss and on failure. The pre-authentication
refusal is proven over **real TLS with a real unpaired first meeting** on both platforms, sending one
frame of every Phase 5 type and asserting all twelve are refused *and counted*.

Two two-peer integrations run per platform, deliberately complementary: iOS joins two coordinators
over a **real authenticated TLS control connection** with the real `ClockSync` estimator running real
`PING`/`PONG` bursts and the real monotonic sleeper — measured mapped session start error **47 us** —
and Android joins two coordinators in-process on clocks **7.5 s apart**, so the offset arithmetic is
genuinely exercised rather than trivially zero as it must be inside one process.

**Proven on a real Android runtime.** `SyncScheduledPlaybackTest` runs on the `RideLink_API36`
emulator against a real `ExoPlayer` and a real AAC decode: a track pre-rolled to a position and
started at a monotonic deadline with the decoder already `READY`, and ADR-004's nudge reaching the
real `setPlaybackParameters` at 0.998 and 1.002 and returning to **exactly** 1.0. Measured sleeper
wake error 1.4–3.1 ms — a *software scheduling* bound on one emulator, not an alignment figure.

**Not proven, and the list is short but decisive.** No audio reached a speaker or a Bluetooth
endpoint. The **iOS** scheduled start has not run on a simulator, and `AVAudioUnitVarispeed` has
never changed a real rate. **No alignment figure of any
kind exists**, and the 47 us above is two `Task.sleep` wake-ups in one process on one machine — it
says nothing about a decoder, a mixer, a speaker, or the two Bluetooth hops that sit between a
scheduled instant and a listener's ear. The <100 ms product target and the <50 ms stretch target
(REQUIREMENTS §7, ADR-008) are **unmeasured** and must not be described as approached. §5.2's
S-01…S-12 are the only thing that will change that.

One further limitation is recorded rather than papered over: the availability gate learns that a peer
holds content from its synced manifest or from a transfer this device served it *in this session*
(ADR-024 §7). A track the peer imports locally mid-session is invisible until the next manifest
synchronisation, which V1 performs on `Connected` only.

**Added by the closure audit (ADR-024 Amendment A1).** Six confirmed integration-layer findings —
plus a seventh the audit's own stress run found — now have deterministic regressions on both
platforms, each of which fails on the code as Phase 5 shipped:

| Finding | What the regression proves | Where |
|---|---|---|
| A — first Play vs. its own queue add | One press on an unqueued track sends **no** `PLAY` until the authoritative `QUEUE_SNAPSHOT` names it, then sends exactly one carrying the authoritative revision, with `stale_revision` at zero. Plus: a snapshot naming someone else's add keeps it waiting; a session boundary makes it inert forever | `SyncPlaybackClosureAuditTest[s]`, and two-peer on both platforms |
| B — leader order vs. wire order | The leader's own outbound stream, **replayed through the follower's stale-revision rule**, never rejects anything — across `NEXT`/`QUEUE_REMOVE`, `PLAY`/`QUEUE_ADD`, `SEEK`/`QUEUE_MOVE` and `PAUSE`/`QUEUE_REMOVE`, in both start orders. iOS repeats it 60× because the interleaving there is a genuine race | `SyncPlaybackClosureAuditTest[s]`, two-peer (real TLS on iOS) |
| C — post-transport frame loss | With room, two commands behind a stalled consumer both apply **in order**; at the bound, the refusal is counted, latches `DESYNCHRONIZED`, and the `PAUSE` behind it is **not** applied; authoritative full state then reconciles *and restores playback*; latest-wins frames coalesce instead of pushing a command out. The capacity is **injected** (1 or 2), never raced | `SyncPlaybackClosureAuditTest[s]`, `Phase5FrameQueueTest[s]` |
| D — accepted vs. applied | A command accepted while the clock is untrusted is held, not lost: `lastApplied` stays null while `lastReceived` moves, a replay is a duplicate, and it applies **exactly once** on recovery. `PLAY(n)`+`PAUSE(n+1)` recover in authoritative order. A session boundary makes held commands inert. Overflowing the held buffer halts rather than dropping | `SyncPlaybackClosureAuditTest[s]` |
| E — Play across a Phase 4 transfer | One press → Phase 4 asked **once** → nothing plays → verification arrives → **one** authoritative `PLAY` with a fresh instant, no second press. Plus all four negatives: supersession, session boundary, leaving sync mode, failed transfer | `SyncPlaybackClosureAuditTest[s]`, two-peer (real TLS on iOS) |
| F — superseded correction | A correction superseded **inside** its own player call has zero effects: no seek-budget spend, no `lastCorrection`, no `PLAYBACK_STATE` on the wire. And one refused before the call touches the player at all | `SyncPlaybackClosureAuditTest[s]` |
| G — apply-path ordering (**found by stress-running the C regression**) | `PAUSE(n)` and `RESUME(n+1)`, both already due, take effect in authoritative order all the way to the player — asserted with the `PAUSE`'s player call **parked** while the `RESUME` is delivered and fully processed. And a superseded link does not stall the ones behind it | `SyncPlaybackClosureAuditTest[s]` |

`protocol/vectors/phase5-gates/` pins the tables those regressions drive, and **all twelve
pre-existing Phase 5 vector sets regenerate byte-for-byte identically** — the wire did not move.

**Added by the delivery audit (ADR-024 Amendment A2).** Independent verification of A1 found five
more findings on the outbound join, all confirmed, plus a sixth found while fixing the fourth. Each
has a deterministic regression on both platforms
(`SyncPlaybackDeliveryAuditTest` / `SyncPlaybackDeliveryAuditTests`, 17 and 18 cases), and each was
**verified to fail against the pre-A2 behaviour** by re-introducing that behaviour one line at a time
— seven such mutations on Android and eight on iOS, every one caught by at least one new test.

| Finding | What the regression proves | Where |
|---|---|---|
| A — admission is not delivery | With the outbound bound **injected** at 2 and the consumer parked strictly inside a write, an authoritative `PLAY` refused at admission consumes no `command_seq`, applies nothing, becomes audible in no way, and latches `TRANSPORT_FAILED`. A refused `QUEUE_SNAPSHOT` leaves the revision exactly where it was. A refused **follower intent** is counted and does **not** fail the session closed | `SyncPlaybackDeliveryAuditTest[s]`, two-peer on Android |
| B — outbound frames are session-bound | A `PAUSE` inside the write and a `SEEK` queued behind it, both authorised by generation 1, meet a session boundary: neither reaches generation 2's wire, one is refused at the queue (`outboundStaleCount`) and one by the relay's own generation check (`outboundFailedCount`), `outboundSentCount` does not move, and a generation-2 command then sends normally. Same for a `QUEUE_SNAPSHOT` | `SyncPlaybackDeliveryAuditTest[s]`, two-peer on Android |
| C — the transport's answer is the only "sent" | A write that returns false does not increment `outboundSentCount`, does increment `outboundFailedCount`, commits no `command_seq`, drives no player call, and fails the session closed. The three outcome counters sum to `outboundAttemptCount` | `SyncPlaybackDeliveryAuditTest[s]`, and **over real TLS** on iOS by shutting the real control session down so the real relay genuinely answers false |
| D — nothing overtakes a held command | `NEXT @ rev 5` held for the clock, then `QUEUE_SNAPSHOT rev 6`: the snapshot **joins the held stream** rather than applying, and on recovery the `NEXT` prepares the track revision 5 named — then the snapshot applies, in its turn. Also `SEEK`+snapshot+`PAUSE` replaying in arrival order, a held `PLAYBACK_STATE`, a session boundary making all of it inert, and an overflow halting rather than reordering | `SyncPlaybackDeliveryAuditTest[s]` |
| E — a correction's snapshot keeps its own identity | With the emit's **own** `playerState()` read parked, a session boundary (and separately an epoch supersession) lands strictly between the correction's ownership proof and its enqueue: no `PLAYBACK_STATE` is emitted and nothing is attributable to the correction. The control case still emits exactly one | `SyncPlaybackDeliveryAuditTests` reproduces the interleaving; `SyncPlaybackDeliveryAuditTest` asserts the contract (see below) |
| F — the revision rule is checked against the state that will apply it (**found while fixing D**) | `SEEK @ rev 5`, `SNAPSHOT rev 6`, `PAUSE @ rev 6` are all three held and all three applied — the `PAUSE` is not refused for a revision the snapshot in front of it is about to establish | `SyncPlaybackDeliveryAuditTest[s]` |

**One asymmetry, recorded rather than hidden.** Finding E's race is reproduced for real on iOS, where
every `await` on an actor is a re-entrancy point. On Android the window falls between two statements
a `StandardTestDispatcher` cannot interleave, so the mirrored test asserts the contract instead of
reproducing the race. The defect is real on Android too — the app runs on a multi-threaded dispatcher
— and the fix is the same structural one; what is missing is only a failing-before-fix demonstration.

**Two-peer coverage A2 adds:** two Android coordinator-pair scenarios on clocks 7.5 s apart (an
operation the leader could not admit; an operation stranded by a session boundary), both asserting on
the **follower's** applied `command_seq`, queue revision and player calls; and one iOS scenario over a
real authenticated TLS 1.3 connection with no fake transport.

**The audit brief's §43/§44 stress runs were explicitly skipped at the user's request** and are not
claimed. **Amendment A3 ran them** — see below.

**Added by the lifecycle audit (ADR-024 Amendment A3).** Independent verification of A2 named one
remaining class — *old Session-A local apply/schedule work surviving a session boundary and touching
Session-B state* — and this pass confirmed all three findings in it. Each has a deterministic
regression on both platforms (`SyncPlaybackLifecycleAuditTest` / `SyncPlaybackLifecycleAuditTests`,
nine cases each), and **all seven lifecycle cases were verified to fail against the genuine pre-A3
production code** on both platforms by reverting the production files and re-running; both
same-session control cases passed pre-fix and post-fix, which is what makes the seven failures
attributable to the defect rather than to the tests.

The interleaving is written out here rather than summarised as "session lifecycle tested", because the
exact ordering *is* the test:

> Session A (leader, clock ready) issues `PLAY`. The transport confirms it went out, so A2 commits its
> `command_seq` — and its local apply then **parks inside `player.prepare`**, on a deliberately
> **non-cancellable** gate (`ExoPlayer.prepare` runs on the application looper;
> `withCheckedContinuation` ignores cancellation — so what the test pins is the generation fence, not
> the cancellation). Session A then issues `NEXT`/`SEEK`/`PAUSE`: also written to the wire, also
> committed, its local apply **queued behind the parked `PLAY`**. The link drops, the generation moves,
> **Session B authenticates** and establishes a queue `[X, Y, Z]` with the *middle* item current, a
> live timeline for it, a live playback epoch and a started player. Every Session-B value is captured.
> The Session-A gate is then released. **Nothing attributable to Session A may change.**

| Finding | What the regression proves | Where |
|---|---|---|
| A — the apply chain was detached, not retired | Session A's queued `NEXT`, released after Session B is live, leaves Session B's queue, current index, player calls, outbound frames and **every** diagnostics field byte-identical — asserted as whole-object equality on `SharedQueueState` and `SyncPlaybackDiagnostics`, so a single changed counter fails it. Pre-A3 it stepped Session B's selection from Y to Z | `SyncPlaybackLifecycleAuditTest[s]`; two-peer on Android |
| B — apply paths mutated live state before proving anything | A Session-A `SEEK` cannot re-anchor Session B's timeline: no diagnostic moves, **no new deadline appears in the sleeper** (so Session A scheduled nothing into Session B), Session A's target never reaches the player, and one cadence tick later Session B's measured `localDriftMs` is still exactly **0** — pre-A3 it was **−598 120 ms** of fabricated drift. Same for `PAUSE` (`applyTransport`) | `SyncPlaybackLifecycleAuditTest[s]` |
| B — `applyStep` and the playback epoch | With Session B's current item **last** in its queue, a Session-A `NEXT` runs off the end and pre-A3 took the `selected == nil` branch: `begin()` retired Session B's live epoch, so Session B's own already-armed scheduled start **never fired** (`scheduled`, never `synced`). The regression keeps that start pending across the release and asserts it still fires afterwards — the old session could silently disable the new session's audio | `SyncPlaybackLifecycleAuditTest[s]` |
| C — a retired scheduled action wrote live diagnostics | A Session-A deadline arriving **2 000 µs late** while Session B is live may not write `lastScheduleErrorUs` (Session B's own start landed exactly on time, so 0 versus 2 000 is decisive), `lateCommandCount`, or anything else; then Session B's own scheduled `SEEK` still reaches the player, proving the fence retired A and not B. A second case arms **three** Session-A actions and retires all of them together | `SyncPlaybackLifecycleAuditTest[s]` |
| G — a new session never waits for the old chain | Session A's apply stays blocked for the **whole** of Session B's work — connect, enqueue, `PLAY`, pre-roll, scheduled start — and is released only afterwards, with zero effect | `SyncPlaybackLifecycleAuditTest[s]` |
| controls (brief §19/§20) | With **no** boundary, the identical interleaving still applies both commands exactly once and in `command_seq` order (`prepare(A)` strictly before `prepare(X)`), and a legitimate late deadline still fires **and** still records its measured error. A3 adds lifetime fences; it does not disable application, and it does not regress A1 Finding G's ordering | `SyncPlaybackLifecycleAuditTest[s]` |

**Two-peer coverage A3 adds:** one Android coordinator-pair scenario on clocks 7.5 s apart — the
leader's `PLAY` is delivered to and applied by the follower while the leader's *own* apply parks in
its pre-roll, a `NEXT` is delivered and committed behind it, both peers cross the boundary, Session B
plays a different track on both, and the release then corrupts neither peer's queue, neither peer's
player and puts no frame on Session B's wire. Verified to fail pre-A3. **iOS has no two-peer A3
scenario:** that harness is real TLS end-to-end, and bumping the authentication generation there
requires a genuine re-pairing the harness cannot currently drive, so the iOS proof is the
single-coordinator suite — which is the *stronger* positioning for this particular race, because the
coordinator is an `actor` and every `await` in it is a real re-entrancy point rather than a modelled
one. Stated as a limitation, not as coverage.

**Stress — actually run this time.** The iOS Phase 5 suites (83 tests, including the real-TLS two-peer
suite) were run **200 times**; the Android Phase 5 package (96 tests) **100 times** with `--rerun` so
Gradle could not serve a cached result. Between them these cover the blocked-apply race, the
independent-new-session race, the old-deadline race, the multi-node boundary, the rapid
`PLAY`/`PAUSE`/`RESUME`/`SEEK`/`NEXT`/`PREVIOUS` sequences, and A2's outbound-capacity and
deferred-authoritative-stream regressions.

**The run found five defects and every one was in a test, not in production** — which is exactly why
it is mandatory: (i) two premise assertions in the new iOS regressions were one or two task hops early
(one failed **6 in 12**); (ii) a pre-existing A2 test flaked **1 in 13** because the cadence loop arms
its first deadline one hop after `handleConnected` returns, so advancing the fake clock inside that hop
moves time out from under it — `SyncPlaybackDriftTests` already had `awaitTickArmed()` from A1's
harness pass, the delivery-audit and closure-audit harnesses did not, and now do; (iii) a second
pre-existing A2 gap, **1 in 7** — `leaderPlaying()` waited for the `PLAY` to reach the wire but not for
the leader's own apply, which A2 deliberately runs afterwards, so a tick could fire with no timeline
and correctly do nothing; (iv) a third, **1 in 9** — a test superseded the playback epoch with
`playSynchronized` and used `settle()` as the barrier before releasing its gate, so when the
supersession had not happened yet the correction was *legitimately still current* and the test failed
because **the code was right**; (v) the first stress script checked only the first suite's summary line
and would have reported a false green. **Nothing in the coordinator was at fault in any of the five.**
Android is immune to (ii)–(iv) because `runCurrent()` drains every pending coroutine before the next
statement.

**What the negative assertions rest on, stated plainly.** A3's boundary regressions assert that a
retired Session-A node produced *no* effect, and the barrier before that assertion is a bounded yield
budget (`awaitRetiredWorkSettled`), not an exact signal. It cannot be exact: a retired node is
unreachable by construction — the boundary clears both chain tails and the live-node registry in the
fixed code *and* in the pre-A3 code — and any signal precise enough to await would be an effect the
fence exists to prevent. Two attempts to make it exact were rejected, and the second is worth
recording: awaiting the apply chain's tail returns immediately after a boundary and **silently cost one
regression its pre-fix failure**. What makes these assertions credible is therefore the pre-fix run —
seven of nine cases failing at that same budget, on both platforms — and the exact tail await is kept
only where the tail genuinely is the node under test, in the same-session ordering control.

**Still not proven by any of it.** Every figure the amendment adds is a *software* figure. Nothing ran
on a phone; no audio reached a speaker or a Bluetooth endpoint; and no alignment figure exists. S-01…S-12
remain the gate.

**Phase 7 (ADR-028, 19 September 2026) closed the `STATE_REQUEST` gap above.** A desynchronised
follower now sends exactly one `STATE_REQUEST` per live authentication generation (the pure,
generation-keyed `StateResyncGate`) and reconciles through the existing `adoptSnapshot`/playback-restore
path on receipt of `STATE_SNAPSHOT` — recovery latency is now bounded by the reconnect ladder's own
120 s budget rather than "until the next unrelated authoritative frame arrives." `protocol/vectors/resync-messages/`
is the shared vector set. No physical measurement of the actual recovery latency exists — S-01…S-12
are still the gate for that.

**Added by independent review round 3 (ADR-028 Amendment A2, 20 September 2026).** Three blockers and
two further defects, each reproduced against unmodified production on both platforms before the fix
and each reverting to failing in isolation.

| Finding | What the regression proves | Where |
|---|---|---|
| A — a deferred reconciliation deadlocked while desynchronised | A follower genuinely desynchronised (`forceDesynchronizedForTest`, the real ingress-overflow effect) receives a valid live-generation `STATE_SNAPSHOT` whose restore needs a fresh clock; the snapshot is **retained**, the outcome is deferred, the latch stays closed and the player is untouched. The precondition then resolves and the **originally retained** snapshot applies by itself: the player converges, the latch clears, the deferred stream drains, and incremental authority resumes. **No second snapshot is delivered** — the leader's own sent-snapshot count is asserted unchanged, and the resync wire back to it is severed first, so a second one cannot exist. Repeated for the *content* precondition, resolved by `content.observeAvailability`, with no duplicate transfer request | `ResyncRecoveryTest` (Android), `ResyncCoordinatorTests` (iOS) |
| B — a deferred reconciliation could never report completion | iOS specifically: `.snapshotPending` becomes `.reconciled` automatically, on both preconditions, with no second snapshot, and reports the retained snapshot's own `command_seq`. Ownership: an obligation recorded under generation B is inert once C authenticates, and C's own round trip still reconciles normally | `ResyncCoordinatorTests` (iOS), `ResyncRecoveryTest` (Android) |
| C — production End Ride did not end ride-segment authority | Android drives the **real** `SessionCoordinator.endRide()` — the function the Ride Mode button calls — over a real `SessionFsm` and the real `SyncPlaybackCoordinator`: ride 1 establishes track X, End Ride moves the FSM to `CONNECTED` **and** clears `currentPlaybackIdentity`, ride 2 starts and reconnects before establishing any playback, and the leader's `STATE_SNAPSHOT` reports **nothing loaded** rather than X. Track Y then works normally and is reported. `leaveSynchronizedMode()` is never called by the test | `ResyncRecoveryTest` (Android), `RideSegmentLifecycleTests` (iOS) |
| C′ — ride 1's late cleanup must not clear ride 2 | An End Ride whose cleanup is applied after ride 2 has begun clears nothing and is counted (`staleRideLifecycleCount` / `supersededEndRideCount`). Android's real `endRide()` performs its cleanup synchronously, so the ordering is unreachable there by construction — the test presents the coordinator with exactly the call a reordered iOS hop would make, proving the epoch guard is load-bearing rather than assumed | both platforms |
| D — an unbounded `STATE_REQUEST` storm | Covered structurally by every Blocker A case: each asserts the leader's sent-snapshot count and the follower's sent-request count are unchanged across the whole recovery. Pre-fix the Android regression exhausted the JVM heap | both platforms |
| repetition | All of the above, fifty times each on a fresh harness per iteration, in-process and deterministic — no sleeps, no `--rerun-tasks` loop | `ResyncRecoveryTest`, `ResyncCoordinatorTests`, `RideSegmentLifecycleTests` |

**Added by independent review round 4 (ADR-028 Amendment A3).** Round 3's *own fixes* were reviewed
and two lifecycle blockers were confirmed in them, plus two more found by that review's §17 audit of
round 3's `synchronizedModeEpoch`. Every regression below was run against the round-3 sources first
and observed to fail for the stated reason. **No sleeps anywhere**: the parked-cleanup ordering is
*stated* rather than raced (both ride epochs are taken synchronously in production's own order, then
the two effects run in the opposite order — exactly what `nextRideEpoch()`-then-`launchInSession`
produces), and §17's regressions park on `FakeSyncSession`'s existing generation gate at
`applyAuthoritative`, the real capture point, so the parked suspension is pinned **by construction
rather than by counting calls**.

| Round-4 finding | What is asserted, and where |
|---|---|
| 1 — an accepted End Ride superseded before its cleanup ran, and then never running (Property B) | Ride 1 establishes X; End Ride is accepted and takes its epoch; Start Ride 2 takes the next epoch and runs **first**; the parked ride-1 cleanup is then released. Ride 2 has issued **no** Play, so a version of this test that played first would pass against the pre-fix code for the wrong reason. Expected: `currentPlaybackIdentity` nil, the leader's reconnect `STATE_SNAPSHOT` reports nothing loaded, then ride 2's own track Y works and is reported after a further reconnect | `RideSegmentLifecycleTests` (iOS), `ResyncRecoveryTest` (Android, at the real `SessionCoordinator.endRide()` seam) |
| 1 — the same ordering with ride 2 owning its own track (Property A) | Identical setup, except ride 2 establishes Y before the parked cleanup is released. Expected: Y survives, the timeline survives, and the refusal is *counted* rather than silent. **Neither property may be bought by weakening the other** — both are asserted at the same seam | both platforms |
| 1 — repetition | 50 cycles alternating whether ride 2 establishes anything, both properties asserted every cycle on a fresh harness | `RideSegmentLifecycleTests` (iOS) |
| 2 — End Ride while clock-deferred | S1 accepted and deferred for the clock, End Ride, then the clock becomes ready. Expected: the inner retained snapshot discarded, the outer obligation explicitly **cancelled**, no player restoration effect, no `currentPlaybackIdentity`, no manifest refresh, and never `RECONCILED` | `ResyncCoordinatorTests` (iOS), `ResyncRecoveryTest` (Android) |
| 2 — End Ride while content-deferred | The same with the other precondition; the transfer then completes. Phase 4's own cache behaviour is asserted **untouched** — the track really does become resolvable — and only the synchronisation obligation is cancelled | both platforms |
| 2 — two obligations under **one** control generation | The case the existing B→C tests cannot reach, because End Ride deliberately does not move the generation. S1 cancelled by End Ride, S2 accepted in ride 2 under the same generation and later applied. Expected: only S2 reconciles, reporting **S2's** `command_seq` (read from the wire on Android, whose diagnostics publish it only on completion) | both platforms |
| 2 — a late terminal signal for a cancelled obligation | With S1 cancelled and S2 live, a late S1 *applied* signal **and** a late S1 *cancelled* signal are fired straight at the production callbacks. Neither may alter S2, and S2 must still complete normally afterwards. The obligation id is read from the coordinator rather than assumed | both platforms |
| 2 — terminal teardown with a pending obligation | The lifetime boundary cancels the obligation, and the precondition resolving afterwards produces no late completion | both platforms |
| 2 — repetition | 50 same-generation cancel-then-apply cycles on a fresh harness each time | both platforms |
| §17 — a `NEXT` running off the queue, parked across End Ride | The one that could **stop the music**: pre-fix, `applyStep`'s `selected == nil` branch minted a fresh live playback epoch and scheduled `[.stop, .clearSelection]`, which reached the player. Expected: no `stop`, no `clearSelection`, no timeline | `RideSegmentLifecycleTests` (iOS; Android's `stillCurrent`/`estimate` are synchronous so the window does not exist there, and the rule is mirrored rather than left to that accident) |
| §17 — a `NEXT` selecting a track, parked across End Ride | `applyPlay` reached *through* `applyStep` re-read the epoch at its own entry and compared the post-End-Ride value with itself. Expected: no ride identity, no timeline, no player effect | `RideSegmentLifecycleTests` (iOS) |

**Disclosed test-infrastructure limitation, iOS.** `ios/RideLink.xcodeproj` declares one application
target and **no unit-test bundle**, so `SessionCoordinator.endRide()` itself is unreachable from every
test in this repository (the same gap `ReconnectResyncStressTests` already records, `docs/STATUS.md`
§4 problem 20). The fix therefore puts every ride-lifetime *decision* in `RideSegmentLifecycle`,
inside `RideLinkPlatform`, and leaves `SessionCoordinator.endRide()` holding two calls with no logic
in them; `RideSegmentLifecycleTests` drives exactly what those two lines do. Android's regression
exercises the genuine entry point, so the production ordering is proved end to end on one platform
and at the highest reachable seam on the other. **This is a stated limitation, not a claim of
equivalence.**

**Added by independent review round 5 (ADR-028 Amendment A4 + ADR-024 Amendment A10).** Round 4's
*own fixes* were reviewed and two blockers were confirmed in them. Every regression below was run
against the unmodified round-4 head (`b70a11e`) first and observed to fail for the stated reason, and
each fix was then re-proved in isolation by reverting only its own half. **No sleeps anywhere**, and
both parked frames are pinned **by construction** — this plan already records a round-4 regression
that parked somewhere harmless and passed vacuously.

| Round-5 finding | What is asserted, and where |
|---|---|
| 1 — authority established under the accepted ride, before that ride's lifecycle propagation | The production ordering round 4's own tests could not express: End Ride is accepted and takes epoch 2, Start Ride is accepted and takes epoch 3, ride 2 establishes Y **before** any ride-2 propagation runs, and ride 1's parked cleanup is released last. Expected: Y survives as `currentPlaybackIdentity`, in the diagnostics mirror and in the timeline; the refusal is **counted**; and the leader's next `STATE_SNAPSHOT` reports Y. Pre-fix, Y was cleared and the boundary thought it owned it | `RideSegmentLifecycleTests` (iOS — the platform with the window; Android's Start Ride call is synchronous) |
| 1 — the structural half | The coordinator sees an accepted ride's epoch **before** `nextRideEpoch()` returns, with no `await` between. Stated on its own so a future reintroduction of a deferred install fails here and not only in the ordering test | `RideSegmentLifecycleTests` (iOS) |
| 1 — Property B, retained unchanged | Ride 2 establishes nothing; ride 1's late cleanup **must** clear X. Round 4's existing test is kept as written and still passes — it is what proves the fix is a discrimination rather than a weakening | both platforms |
| 1 — repetition | 50 cycles at the new ordering, alternating whether ride 2 establishes anything, both properties each cycle on a fresh harness | `RideSegmentLifecycleTests` (iOS) |
| 2 — End Ride landing **inside `applyPlay`'s own `content.resolve`** | The nested restoration frame, two deeper than round 4's regressions reach: past `applyPeerPlaybackState`'s ride guard, past its clock and content pre-checks, and past `restoreFromPlaybackState`'s ride guard. Expected: S1 mutates nothing (no `currentPlaybackIdentity`, no timeline, no `currentTrackHash`, no player selection), its terminal result is **cancellation**, it is neither `RECONCILED` nor left permanently deferred, it retains nothing, it clears the **wire** request (a valid snapshot for the live generation did arrive), and neither its `command_seq` nor its `manifest_revision` is published as reconciled bookkeeping. Then ride 2 + S2 under the **same** control generation: only S2 reconciles, with S2's own values, and a late terminal signal naming S1 cannot alter it | `ResyncCoordinatorTests` (iOS), `ResyncRecoveryTest` (Android) |
| 2 — landing proof | iOS discriminates the resolve by ordinal **and** asserts no player selection while parked; Android's gate predicate is `lastAppliedCommandSeq == 2`, true only between the outer pre-check resolve and `applyPlay`'s own, reached by severing the Phase 5 wire so the follower's applied sequence and the snapshot's genuinely differ. Both assert the resulting outcome, never merely that something parked | both platforms |
| 2 — repetition | 50 cycles per platform, fresh harness each cycle | both platforms |

**Added by independent review round 6 (ADR-028 Amendment A5).** Round 5's *own fix* was reviewed and
one blocker, in two reachable orderings, was confirmed in it. Both regressions were run against the
unmodified round-5 head (`17d905a`) first and observed to fail for the stated reason, then re-verified
green after the fix; the source changes were stashed and the test file alone re-run to confirm the
before/after values. **No sleeps anywhere**; ordering 1's parked frame is pinned **by construction**
with the same `content.armResolveGate` predicate-on-the-wire-message discipline round 5's own
regressions use.

| Round-6 finding | What is asserted, and where |
|---|---|
| 1 — an operation admitted under ride 1, parked across an accepted End Ride **and** a further accepted Start Ride, becomes ride 2's authority | The ordering round 5's fix made possible: ride 1 establishes X; a second Play (Y) is admitted under ride 1 and parked at its own `content.resolve`, after `applyAuthoritative` has captured Y's ride-authority provenance and before `applyPlay` writes anything; End Ride 1 is accepted (epoch minted, cleanup **not** invoked); Start Ride 2 is accepted; Y is released and resumes; only then is ride 1's parked cleanup invoked. Expected: `currentPlaybackIdentity`, `diagnostics.currentTrackHash` and `timeline` are all `nil` (X correctly cleared by ride 1's own cleanup; Y never wrote anything) and `supersededEndRideCount == 0` (the cleanup was not fooled into standing down). Pre-fix, Y's track survived as live identity/diagnostics/timeline and the cleanup incorrectly reported itself superseded | `RideSegmentLifecycleTests` (iOS — the platform with the window; Android's cleanup call is synchronous with the epoch mint) |
| 2 — genuinely new post-End authority destroyed by that same boundary's own delayed cleanup | The inverse ordering: ride 1 is started with nothing played; End Ride 1 is accepted (epoch minted, cleanup **not** invoked); while still CONNECTED and before any Start Ride 2, genuinely new authoritative track Z is established; only then is ride 1's own parked cleanup invoked. Expected: `currentPlaybackIdentity`/`diagnostics.currentTrackHash`/`timeline` all still name Z, and `supersededEndRideCount == 1` (the boundary recognised Z as not its own and said so). Pre-fix, Z was destroyed and the boundary reported clearing something it never owned | `RideSegmentLifecycleTests` (iOS) |
| Property B re-pinned at the new strict compare | Ride 1 establishes X; End Ride 1's cleanup is delayed; ride 2 establishes nothing; the delayed cleanup is released. X must still be cleared — the strict `<` comparison must not reintroduce round-4's Property-B failure while fixing finding 2 above | `RideSegmentLifecycleTests` (both new and pre-existing test, both platforms) |
| repetition | 50 cycles alternating findings 1 and 2, fresh harness each cycle; the standalone suite re-run 10× beyond that (500+ effective cycles of the new regressions with no failures) | `RideSegmentLifecycleTests` (iOS) |

**Added by independent review round 7 (ADR-028 Amendment A6).** Round 6's *own fix* was reviewed and
one blocker, in three reachable forms, was confirmed in it: the ride provenance round 6 threaded so
carefully existed only while an operation was *executing*, and was dropped the moment that operation
became **retained**. Every regression below was run against the unmodified round-6 head
(`fbbf1e19d88d0b30c0ca9a255ea438c219badda3`) first and observed to fail for the stated reason — by
reverting the single behaviour under test rather than the whole change, so each failure names one
variable — then re-verified green. **No sleeps anywhere.**

| Round-7 finding | What is asserted, and where |
|---|---|
| A — a deferred ride-1 command becomes ride 2's authority | A follower's clock is made untrustworthy, an authoritative `PLAY` is delivered and **proved to be retained** in `deferredEvents` carrying `RideAdmission(0, 1)`; End Ride 1 is accepted (epoch minted, cleanup **not** invoked); Start Ride 2 is accepted; the clock recovers and the drain runs — all before ride 1's cleanup is released. Expected: nothing applies (`currentPlaybackIdentity`, `timeline`, `currentTrackHash` all nil), `rideAuthorityEpoch == 0`, no player call, the event discarded and counted (`retiredRideDeferredCount == 1`), and ride 1's released cleanup reports `supersededEndRideCount == 0`. Pre-fix: the pre-roll and scheduled start reached the player, `timeline.generation == 3` and `rideAuthorityEpoch == 3` | `RideSegmentLifecycleTests` (iOS) |
| B — a deferred `STATE_SNAPSHOT` reconciles as ride 2 | S1 is accepted and deferred for the clock under ride 1 (its retained event asserted to carry `RideAdmission(0, 1)`); End Ride is accepted with its cleanup **not** released; Start Ride 2 is accepted; the clock recovers. Expected: S1 → **CANCELLED**, never `RECONCILED`, never permanently deferred, nothing mutated, no manifest refresh. Then S2 under the **same** control generation and the current ride: only S2 reconciles, publishing S2's own `command_seq`, a late terminal signal naming S1 cannot alter it, and ride 1's finally-released cleanup recognises ride 2's authority (`supersededEndRideCount == 1`) and leaves it standing | `ResyncCoordinatorTests` (iOS) |
| C — a ride boundary **inside the snapshot pre-check**, before retention | S1 enters `applyPeerPlaybackState` under ride 1 and parks inside the full-restore pre-check's own `content.resolve`. The park is pinned on both sides: nothing is retained yet (so it is before the append) **and** the queue half has already been adopted (so it is after `onStateSnapshot` captured the provenance). Both ride epochs are minted while parked; ride 1's cleanup is released last, so it is provably not what makes the test pass. Expected: S1 is **not** appended, its obligation reaches a terminal cancellation, no transfer is requested for a ride that is over, nothing is mutated, and the **wire** request still clears (a valid snapshot for the live generation did arrive). Pre-fix on Android the retained event was stamped with the successor ride's epoch | `ResyncCoordinatorTests` (iOS), `ResyncRecoveryTest` (Android — the one form this platform can reach; see below) |
| liveness — valid same-ride retained work still applies | The same deferrals with **no** ride boundary at all: a command held for the clock, and a snapshot held for the clock and for content. Expected: each applies/reconciles from the originally retained event, against the very `RideAdmission` it was admitted under, with `retiredRideDeferredCount == 0`. Without this the fix could pass every safety assertion by refusing everything | `RideSegmentLifecycleTests` + `ResyncCoordinatorTests` (iOS), `ResyncRecoveryTest` (Android) |
| liveness — a retired item at the head does not block live work behind it | The one claim the drain's retired-ride rule makes in prose, pinned: it **pops** a dead item and continues rather than returning, because the stream is in arrival order and an item behind a dead one may have been admitted under a newer, still-live ride. A is held under ride 1, both ride epochs are minted, B arrives under the live ride and queues behind A, then the clock recovers. Expected: A discarded (`retiredRideDeferredCount == 1`, never reaching the player), B applied and stamped with **its own** ride epoch, the stream fully drained. Changing the rule's `continue` to a `return` fails this test with "B never reached the player" — which is round 3's Blocker A deadlock reintroduced by a fix rather than by the original code | `RideSegmentLifecycleTests` (iOS) |
| repetition | 50 cycles alternating finding A and the liveness case, fresh harness each cycle; the iOS resync suite re-run 8× standalone and the full platform suite 3× beyond that | `RideSegmentLifecycleTests` (iOS) |

**Why Android carries only form C.** `SessionCoordinator.endRide()` calls
`owner.endRideSegment(owner.nextRideEpoch())` as two back-to-back synchronous statements, and
`endRideSegment`/`leaveSynchronizedMode` contain no suspension point — so an accepted End Ride's
cleanup has already discarded `deferredEvents` and moved `synchronizedModeEpoch` before any other
code can run, and forms A and B are unreachable rather than merely unlikely. Form C **is** reachable,
because `content.resolve` in the pre-check is a genuine suspension between a snapshot's admission and
its retention and — `estimate()`/`readyEstimate()` being synchronous there — the only one. That is a
statement about Android's production call path, traced, not an assumption that a race "probably
cannot happen".

**Added by the operation-lifetime audit (ADR-024 Amendment A4).** Independent verification of A3
named the class *underneath* A3's fence, and confirmed six findings in it. A3 asks "may this
operation run at all?"; A4 asks "may it still run **its next effect**, now that it has suspended?"

> Session A owns a command and passes its ownership check. Its **first** player effect executes and
> the operation parks **inside** it. The link drops, the generation moves, **Session B**
> authenticates, pre-rolls, starts and owns the player. Session A is then released, and reaches its
> **second** effect. Nothing attributable to Session A may happen.

| Finding | What the regression proves | Where |
|---|---|---|
| A — `applyTransport` drove two effects behind one proof | A Session-A `PAUSE` parked between its `pause` and its `seek`, and a `RESUME` parked between its `seek` and its `start`, each perform **zero** further calls after the boundary: whole-list equality on the player calls and whole-object equality on `SyncPlaybackDiagnostics`. The `PAUSE` case also takes a cadence tick afterwards and asserts Session B's `localDriftMs` is still exactly **0** — a stale seek would have moved the player without moving B's timeline, and the ladder would then have "corrected" the difference | `SyncPlaybackOperationLifetimeAuditTest[s]` |
| B — the pre-roll's `load`→`seek` was below the port | Session A parked inside the **decoder load**, with only `select` and `load` recorded. After Session B loads and starts its own track, the release adds no `seek`, no `select`, no `load`, no `start`, no queue change, no diagnostic and **no new deadline in the sleeper** | `SyncPlaybackOperationLifetimeAuditTest[s]` |
| C — `stop`→clear-the-local-queue was below the port | A `NEXT` off the end of Session A's queue parks inside the player's `stop`; after Session B materialises its own track, the release performs no `clearSelection` — Session B keeps its local selection, and with it its Now Playing entry and lock-screen metadata | `SyncPlaybackOperationLifetimeAuditTest[s]` |
| D — iOS's ownership proof could not be adjacent to its effect | Covered structurally rather than by a separate case: `ownsNow` is synchronous, so the proof and the dispatch are one actor-isolated step. Every case above exercises it, because every step goes through `runOwnedSteps` | `SyncPlaybackOperationLifetimeAuditTest[s]` |
| E — `tickOnce` read live state after the deferred drain | Folded into the correction case's whole-object diagnostics equality: a retired tick moves no counter, including `outboundEnqueuedCount`/`outboundStaleCount` | `SyncPlaybackOperationLifetimeAuditTest[s]` |
| F — `tickOnce` counted a tick that a retired session began | A correction parked inside its **only** player call across the whole boundary may not move `correctionTickCount`. Pre-fix it read **1** where **0** was correct, identically on both platforms | `SyncPlaybackOperationLifetimeAuditTest[s]` |
| controls | With **no** boundary the identical seam still completes — the pre-roll's `seek` still follows its `load`, the `PAUSE`'s `seek` still follows its `pause`, the scheduled start still fires and the command still counts as landed. And Session B can select, load, seek and start **while** Session A is still parked, then be unaffected by its release | `SyncPlaybackOperationLifetimeAuditTest[s]` |

**Pre-fix evidence, and its honest limit.** Two of the four compounds lived in the **app target**,
which has no test target on iOS (STATUS §4 problem 20), so they cannot be demonstrated against
literally unmodified pre-A4 source. Three separate reverts were run instead: reverting **the fence**
(one proof per compound — pre-A4's semantics for all four) fails **5 of 7 on each platform**;
reverting **`applyTransport` literally** fails exactly the parked-pause and parked-resume cases; and
reverting **`tickOnce`'s post-correction proof** fails the correction case on `correctionTickCount`.
The two that survive the first revert are the correction proof (the ladder's player half was never
vulnerable) and the same-session control (no boundary).

**Android was masked, not safe — and the mask is now measured.** Every Android compound reaches
`ExoPlayerMusicPlayer.execute`, which wraps its body in `withContext(Dispatchers.Main.immediate)`;
every Phase 5 caller is already on the main thread, so the block runs undispatched and never
suspends. `SyncScheduledPlaybackTest.aPlayerCommandFromTheMainDispatcherDoesNotSuspend` proves that
against the **real `ExoPlayer` on the `RideLink_API36` emulator** by queueing a competitor on the
main looper and asserting it does not run between two commands. The Android regressions therefore
build the interleaving with a genuinely suspending fake: they test the fence, not the dispatcher.

**Stress, and how each flake was classified.** iOS: the A4 suite **200×** (0 failures); the A3
lifecycle suite **300×** after its harness fix (0); each other Phase 5 suite alone **150×** (0,
two-peer 60×); and the whole 90-test `SyncPlayback` sweep in **one process**, which is where
everything interesting happened. Android: the `app.sync` package **120×** with `--rerun` (0).

Every flake was a **test** race, and that was established by re-running the same sweep at unmodified
`72e95ec` rather than by assertion. Two classes. *Caused by A4:* a three-call pre-roll made
`expect { calls.count >= 2 }` vacuous, after which `awaitApplyChainDrained` raced a chain node the
commit hook had not created yet; and `contains(.start)` could be satisfied by an earlier session's
start. *Pre-existing, and reproduced at baseline:* four tests asserted an effect after a fixed
40-yield `settle()` instead of waiting for it, which only fails when the real-TLS two-peer tests
load the same process — baseline **2 of 200** sweeps failed on exactly those tests. All of them now
wait for the effect itself; the sweep is clean afterwards. **The stress script itself was also
wrong** — it grepped `with N failures` and could not see `with 1 failure` — which is why the first
A4 stress numbers were a false green and are not the ones quoted here.

**Still not proven by any of it.** Every figure A4 adds is a *software* figure. Nothing ran on a
phone, no audio reached a speaker or a Bluetooth endpoint, and no alignment figure exists.
S-01…S-12 remain the gate.

**Added by the coordinator-state lifetime audit (ADR-024 Amendment A5).** Independent verification
of A4 named the class A4's *player* fence does not reach, and confirmed four findings in it. A4 asks
"may this operation still run its next **player effect**?"; A5 asks the same question about
everything that is **not** the player.

> Session A owns an inbound frame or a cadence tick and suspends inside a **port read** — the session
> clock, the player's state, the route state. The link drops, the generation moves, **Session B**
> authenticates and establishes its own ordering, timeline and diagnostics. Session A is then
> released. Nothing attributable to Session A may reach Session B's coordinator state — and the
> player action it may go on to attempt being refused correctly afterwards is **too late**, because
> the mutation happened first.

| Finding | What the regression proves | Where |
|---|---|---|
| A — `admitAuthoritativeCommand` wrote ordering state after `estimate()` | A Session-A authoritative `PLAY` at `command_seq` **50**, parked inside the session-clock read across the whole boundary, leaves Session B's `lastReceivedSeq`, `lastAppliedSeq`, held stream, `SharedQueueState`, **every** `SyncPlaybackDiagnostics` field, every player call, the wire and the armed deadlines byte-identical — then Session B's own next command still commits its own `command_seq`. Pre-fix both sequence numbers read **50** and Session B's own command was then refused as stale for the rest of the session | `SyncPlaybackSessionStateAuditTests` |
| A — the same suspension, `defer` branch | With the clock untrustworthy when Session A resumes, `deferredEvents` stays **empty**. Pre-fix Session A's command joined Session B's held authoritative stream, which A2 Finding D replays *in arrival order* — so it would have executed against a queue revision no leader authored it for | `SyncPlaybackSessionStateAuditTests` |
| B — `tickOnce` enqueued after `playerState()` | A Session-A tick parked inside the player-state read moves **no** outbound counter after the boundary. Pre-fix `outboundEnqueuedCount`, `outboundAttemptCount` and `outboundStaleCount` each read **1** where **0** was correct — the frame was refused at the wire, the accounting was not | `SyncPlaybackSessionStateAuditTests` |
| B — `tickOnce` corrected after `isRouteTransitioning()` | A Session-A tick parked inside the route-state read leaves `driftState` and all six drift diagnostics untouched, then Session B's own next tick still measures its own drift and still nudges. Pre-fix Session B inherited `DriftState(nudging: true, nudgeRate: 0.998)` plus `localDriftMs` **60** from a dead session — and its own next tick could then no longer nudge, because the ladder's hysteresis saw a nudge already in force | `SyncPlaybackSessionStateAuditTests` |
| C — `onPeerPositionReport` carried no generation | A Session-A `POSITION_REPORT` parked inside the player-state read leaves `peerDriftMs` **nil**; a Session-B report afterwards still sets it. Pre-fix it read **250 000 ms**, computed against Session A's anchor for a track Session B is not playing | `SyncPlaybackSessionStateAuditTests` |
| D — the asynchronous proof is not adjacent to its mutation | The authentication-generation read that `stillCurrent` itself takes is parked, and returns the generation that was live when it parked — so the asynchronous proof answers **true** about a session that has ended. Only the synchronous, actor-local `stillCurrentNow` refuses it | `SyncPlaybackSessionStateAuditTests` |
| controls | With **no** boundary the identical seams still work: an admission still applies, a held admission still recovers through the deferred drain, a peer report still produces FR-023's number, and a tick still reports to the wire, measures its own drift and applies ADR-004's first tier | `SyncPlaybackSessionStateAuditTests` |

**Pre-fix evidence.** Unlike A4, all of A5's production code is in `RideLinkPlatform`, which *does*
have a test target — so five of the eight cases were run against literally unmodified `902f3675`
and failed there, with the exact values above. Finding D's case is the exception and says so: it
needs A5's asynchronous proof present in order for there to be a suspension to land in, so its
pre-fix run reverts exactly one thing (`stillCurrentNow` dropping its generation comparison), under
which it is the only case in the file that fails.

**Android is structurally safe here, and is deliberately not mirrored.** A4 found Android masked by
its composition root's dispatcher and mirrored the shape anyway. A5's three suspensions **do not
exist** on Android: `estimate()`, `readyEstimate()` and `onPeerPositionReport` are `private fun`, not
`suspend fun`; `SyncSessionPort.clockEstimate` is a `StateFlow` and `rttP95Us`/`currentAuthGeneration`
are plain properties; `SyncPlayerPort.playerState` is a `StateFlow`; `routeTransitioning` is a
`() -> Boolean`. Reintroducing any of them would take a visible interface change, which is what makes
the absence of an Android regression honest rather than a gap. Recorded here so a future reader does
not read the missing Android suite as an oversight.

**Three new deterministic gates, no sleeps.** `FakeSyncSession.armClockGate` parks a session-clock
read; `FakeRouteState.armGate` parks a route-state read; `FakeSyncSession.armGenerationGate` parks
the authentication-generation read `stillCurrent` itself takes and returns the value live at the
park. One harness constraint is worth knowing: the ingress is **one ordered consumer** by
construction (A1 Finding C), so while Session A is parked inside an inbound frame's handler nothing
else can be delivered. Where the parked operation is inbound, Session B is established through the
*outbound* path as a leader instead — ADR-010 recomputes the role at every handshake, so a role that
differs between sessions is not a contrivance.

**Stress.** The A5 suite **200×**, 0 failures. `SyncPlaybackClosureAuditTests` (A1),
`SyncPlaybackDeliveryAuditTests` (A2), `SyncPlaybackLifecycleAuditTests` (A3),
`SyncPlaybackOperationLifetimeAuditTests` (A4), `SyncPlaybackDriftTests`,
`SyncPlaybackCoordinatorTests` and `SyncPlaybackTwoPeerTests` **50× each**, 0 failures. No flake of
any kind, in production or in the harnesses.

**Still not proven by any of it.** Every figure A5 adds is a *software* figure. Nothing ran on a
phone, no audio reached a speaker or a Bluetooth endpoint, and no alignment figure exists.
S-01…S-12 remain the gate.

**Added by the ingress-lifetime audit (ADR-024 Amendment A6).** Independent verification of A5
confirmed all of A5's findings and then named two A5's sweep could not reach, because neither is a
*continuation* resuming. Both are one sentence: **something that outlives a session must not carry
that session's verdict into the next one.**

> `Phase5FrameQueue` deliberately survives an authentication boundary. Its loss accounting was two
> cumulative counters the consumer **diffed** — and a difference carries no generation. A frame
> refused under Session A, observed after Session B activated, therefore told Session B that *it*
> had lost a frame; a follower answers that by latching `playbackDesynchronized`/
> `queueDesynchronized`, which gate whether incremental authoritative commands are applied at all.
> Session B was halted because Session A dropped something.

| Finding | What the regression proves | Where |
|---|---|---|
| A — a loss outlived the session that suffered it | Session A's consumer parked, its bound reached, one authoritative frame genuinely refused; then a real boundary and a clean Session B. Session B's `ingressDesynchronized` stays **false**, its `syncState` never reaches `DESYNCHRONIZED`, its `inboundOverflowCount` does not move, no Session-A command reaches the player, its queue revision stays **0**, and its own next command still applies. Pre-fix: **false → true**, `inboundOverflowCount` **0 → 1**, `syncState` **→ DESYNCHRONIZED** on both platforms, and on iOS Session B's own next command then never applied at all | `SyncPlaybackIngressLifetimeAuditTest[s]` |
| A — the same-generation property it must not weaken | A loss in the **live** session still halts it *before* the frame behind the refusal is dispatched: the `PAUSE` is never applied, `lastReceived` stays at 1, a later incremental command still changes nothing, and only `QUEUE_SNAPSHOT` + `PLAYBACK_STATE` end the halt. This is A1 Finding C, re-asserted so that A6 cannot have been "fixed" by moving the observation after dispatch | `SyncPlaybackIngressLifetimeAuditTest[s]` |
| A — scoped, not suppressed | Generation A loses one and generation B loses one. A's is counted **once**, as retired; B's is counted **once**, as live, and halts B. No double counting, no lost accounting | `SyncPlaybackIngressLifetimeAuditTest[s]` |
| A — coalescing belongs to the same lifetime class | Session A's two superseded `POSITION_REPORT`s never appear as Session B's, Session B's own two do, and coalescing never halts either session. Pre-fix (iOS) Session B inherited **2** it never made, and its own later pair then read **4** | `SyncPlaybackIngressLifetimeAuditTest[s]` |
| A — the ledger is bounded and folds | Forty refusals across forty generations behind one parked consumer leave **≤ 8** buckets and a total of exactly **40**: eviction folds the oldest into the next oldest rather than dropping it, so no loss is silently discarded. Plus a 200-permutation sweep over capacity 1 and 2, overflow and coalescing, and observations landing both before and after a boundary | `SyncPlaybackIngressLifetimeAuditTest[s]` |
| B — `failClosedOutbound` wrote after the unfenced rate restore | Session A fails closed and parks inside `setRate(1.0)`; Session B then authenticates, plays and reaches `.synced`. When Session A resumes, Session B's `syncState`, `outboundAuthorityLost`, `deferredCommandCount`, both drift figures, `playbackRate`, `cancelledPendingPlayCount`, `lastAppliedCommandSeq` and timeline are all unchanged, the absolute 1.0 restore is **still allowed to complete**, and Session B still commands. Pre-fix (iOS): `.synced → .transportFailed`, `outboundAuthorityLost` **false → true** | `SyncPlaybackIngressLifetimeAuditTests` (iOS), and the Android mirror asserting the structural property |
| B — control | With **no** boundary, fail-closed still latches authority lost, still shows `TRANSPORT_FAILED`, still leaves synchronised mode, still restores exactly 1.0, and still does **not** stop local music | `SyncPlaybackIngressLifetimeAuditTest[s]` |

**Pre-fix evidence.** Both findings were first reproduced with throwaway probes against literally
unmodified `2836695e`, using only the pre-A6 API, and the recorded values are the ones above. The
committed regressions were then re-run against production code with exactly **one** thing reverted —
the generation check in `observeIngressStats`, and the statement order in `failClosedOutbound` — the
same isolation technique A4 and A5 used: **Android 3 of 8 fail, iOS 4 of 8 fail**, and every failure
is one of the rows above.

**Android is affected by A and structurally safe on B.** The queue, the counters and the diff were
mirrored, and so was the defect. Finding B cannot occur there because all three `restoreRate` callers
*launch* it rather than awaiting it, so the whole fail-closed verdict is one uninterrupted
synchronous block — but the shape is mirrored anyway, and the Android test lands a real boundary
strictly inside the parked rate restore so the structural property is asserted rather than assumed.

**Stress.** The A6 suite **200×**, 0 failures — which covers the fail-closed stale-continuation case
200 times rather than the 100 asked for, since it lives in the same suite.
`SyncPlaybackSessionStateAuditTests` (A5) **100×**; `SyncPlaybackOperationLifetimeAuditTests` (A4),
`SyncPlaybackLifecycleAuditTests` (A3), `SyncPlaybackDeliveryAuditTests` (A2),
`SyncPlaybackClosureAuditTests` (A1), `SyncPlaybackTwoPeerTests`, `SyncPlaybackDriftTests`,
`SyncPlaybackCoordinatorTests` and `Phase5FrameQueueTests` **50× each**. 0 failures. One harness
defect was found by the full-suite run and fixed rather than re-run until green: the new fail-closed
test read its Session-B baseline after the frame was *considered* rather than after the `.synced`
transition it publishes one hop later, so under full-suite load the baseline was `.inactive`.

**Still not proven by any of it.** Every figure A6 adds is a *software* figure. Nothing ran on a
phone, no audio reached a speaker or a Bluetooth endpoint, and no alignment figure exists.
S-01…S-12 remain the gate.

**Added by the read-generation audit (ADR-024 Amendment A7).** Independent verification of A6
accepted A6's coordinator-side work and then asked the one question six audits had not: **where does
the generation an inbound frame arrives with actually come from?** It came from live state, one layer
above everything A1–A6 touched.

> `ControlSessionManager.handleFrame` derived each Phase 5 frame's generation by reading its own live
> `authenticationGeneration` at **dispatch** time, which is not the instant of the read. Neither
> platform cancels its read loop at `endConnection`, and both resume across a scheduling point — a
> dispatcher hop on Android, actor re-entrancy on iOS. So a Session A frame whose continuation
> resumed after a reconnect was delivered stamped as **Session B's authority**, and A6's retired-loss
> accounting could not help: the frame was relabelled before it ever reached `Phase5FrameQueue`.

| Finding | What the regression proves | Where |
|---|---|---|
| A — a frame must never acquire a newer generation | Captured on a live Session A (generation 1), a real `BYE` boundary, a second real TLS session authenticates as generation 2, and only then does the parked dispatch run: the `PAUSE` arrives tagged **1**, and asking production what socket A's generation is now returns **null** — never 2. Pre-fix: tagged **2** | `StaleReadGenerationTest[s]` |
| A — being late is not being stale | A frame dispatched late *within its own still-live session* is still delivered, tagged that session's own generation. A fix that dropped every scheduling delay would be worse than the defect | `StaleReadGenerationTest[s]` |
| A — the successor is clean | Session B's own frame carries **2**, both frames pass through the real codec and relay, nothing is counted as a pre-authentication drop and nothing as a codec rejection. Pre-fix: `[2, 2]` where `[1, 2]` is required | `StaleReadGenerationTest[s]` |
| A — the read *after* the boundary | The read loop genuinely runs once more (a frame already inside `BufferedInputStream` survives `socket.close()`), and that frame carries no authorisation at all: refused by the pre-authentication gate and counted, by the same construction that refuses an unpaired peer's `PAUSE`. Pre-fix: delivered, tagged **2** | `StaleReadGenerationTest[s]` |
| B — the ledger under non-monotonic arrival | Eight retired generations' refusals interleaved with a live one, past the eight-bucket bound: the live generation owns exactly its own **8** and not one of anybody else's, everything a fold could target is strictly older than it, the total stays exactly **24**, and the ledger stays **≤ 8** buckets with one bucket per generation. Pre-fix: the live generation owns **4** | `Phase5FrameQueueTest[s]` |
| B — a late arrival has an owner | `A, B, A` produces two buckets, not three; generation 1 keeps both of its own and generation 2 keeps only its own. Coalescing obeys the identical rule. Pre-fix: `[1, 2, 1]` | `Phase5FrameQueueTest[s]` |
| B — through the real coordinator | At the first compaction, a Session B whose own ingress refused **nothing** stays un-halted: `ingressDesynchronized` **false**, `syncState` never `DESYNCHRONIZED`, `inboundOverflowCount` **0**, every one of the retired session's refusals surfaced as `inboundRetiredLossCount`, and Session B still commands from its own floor. Pre-fix: **true**, **DESYNCHRONIZED**, **1** | `SyncPlaybackReadGenerationAuditTest[s]` |
| B — a long run keeps the books straight | Twelve alternations: exactly **12** retired refusals and exactly **12** live coalesces. Pre-fix: **20** retired for a session that caused twelve | `SyncPlaybackReadGenerationAuditTest[s]` |
| B — the property it must not weaken | The live session's **own** refusal still halts it, still before the frame behind it is applied, even with a retired generation's events interleaved throughout. This is A1 Finding C re-asserted under A7's arrival order | `SyncPlaybackReadGenerationAuditTest[s]` |

**Pre-fix evidence.** Each finding was re-run against production code with exactly **one** thing
reverted — the generation source in `handleFrame`, then `recordLoss`'s bucketing — the same isolation
technique A4, A5 and A6 used. Finding A: **Android 3 of 4 fail, iOS 3 of 4 fail**. Finding B:
**Android 2 of 3 and 2 of 3, iOS 2 of 3 and 2 of 3** across the queue and coordinator suites. Every
failure is one of the rows above.

**Both platforms are equally affected.** Unlike A4 and A5 there is no structural accident sparing
Android: neither read loop is cancelled at the boundary, and both resume across a scheduling point.

**How the park is produced, and why that is honest.** Nothing a test controls can suspend a coroutine
or task between `readFrame()` returning and the dispatch that follows it — that is precisely what the
fix removes. So the two halves of that one step are called as two statements with a **real** session
boundary between them: `currentReadBinding()` is the capture `readLoop` performs, and
`handleFrame(binding, frame)` is the very function it calls, both `internal` and holding the same
standing `writeRawFrame` already has. Everything else is production: two real TLS 1.3 sessions on one
real `ControlSessionManager`, the real trust gate, the real allowlist, the real codec, the real
relay. What this does **not** measure is the *timing* of the real window; that remains argued.

**Stress.** The Android `StaleReadGenerationTest` **10×** with `--rerun-tasks`, 0 failures; every
Android `com.ridelink.app.sync.*` suite (A1–A7, drift, coordinator, two-peer, queue) **10×**, 0
failures; the three iOS A7 suites **15×**, 0 failures. One pre-existing, test-only flake was observed
once and is recorded rather than papered over — `docs/STATUS.md` §4 problem 45.

**What A7 found and did **not** fix — now fixed.** The same generation-origin defect was still live in
Phase 4's manifest/transfer dispatch on both platforms (`docs/STATUS.md` §4 problem 44). It is closed
by ADR-025, along with three more instances of the same class that pass found while sweeping — see
§3.1d.

**Still not proven by any of it.** Every figure A7 adds is a *software* figure. Nothing ran on a
phone, no audio reached a speaker or a Bluetooth endpoint, and no alignment figure exists.
S-01…S-12 remain the gate.

### 3.1d Control-plane provenance — ADR-025, what is proven on a laptop, and what is not

ADR-024 Amendment A7 established that an inbound frame's authority must come from **the connection it
was read from**, built `ReadFrameBinding` to carry it, and threaded it through Phase 5 alone. ADR-025
finished that sweep across every other inbound family, and found three more instances while doing it.

> Once `ControlSessionManager` has created a `ReadFrameBinding` for an inbound frame, no downstream
> subsystem may discard that provenance and reconstruct authority from mutable live session state. A
> frame must either **retain** the provenance that authorised its read, or be **rejected** as stale.

| Finding | What the regression proves | Where |
|---|---|---|
| 1 — `MANIFEST_*` at the relay | A `MANIFEST_PAGE` captured on a live Session A, a real `BYE` boundary, a second real TLS session as generation 2, and only then the parked dispatch: the frame reaches **no sink**, is counted as a retired-generation refusal, and no codec rejection is recorded. Pre-fix: delivered, with the coordinator's own lambda reading **2** for it | `RetiredSessionProvenanceTest[s]` |
| 1 — `MANIFEST_*` at the coordinator | The same interleaving one layer up: `remoteEntries` stays **empty**. Pre-fix: peer A's entry *is* Session B's catalogue | `SharedLibraryReadProvenanceTest` (Android — §4 problem 48) |
| 1 — `TRANSFER_*` | `TRANSFER_OFFER` reaches no sink (it is what satisfies a requester's pending request and carries the bulk port and token), and `REQUEST`/`CANCEL`/`RESULT` are all refused together. At the coordinator: a Session A `TRANSFER_REQUEST` resolves **nothing**, opens no bulk listener, mints no token and sends no offer. Pre-fix: resolved and served under Session B | `RetiredSessionProvenanceTest[s]`, `SharedLibraryReadProvenanceTest` |
| 1 — after a link loss with no successor | A frame authorised by a session that has **ended** is refused even before a successor exists — the case `currentAuthGeneration` could never refuse, and the reason the guard compares against `liveAuthenticatedGeneration` | `SharedLibraryReadProvenanceTest` |
| 2 — `VOICE_STATE { closed }` | The shape that omits `voice_session_id`, which `VoiceNegotiation` correctly reads as carrying **no generation claim** — so it is `teardownFromPeer` and would stop the successor's live media. It reaches no sink. Pre-fix: delivered | `RetiredSessionProvenanceTest[s]` |
| 2 — `VOICE_OFFER` | The shape `offerReceived` accepts at any generation once `ControlLinkLost` has reset the table to `IDLE`/null. It reaches no sink, and Session B's own offer still does | `RetiredSessionProvenanceTest[s]` |
| 3 — `AUDIO_STATE` | A stale message whose `revision` exceeds the held one reaches no sink, and Session B's own (higher revision) still does — the inbox is reset per *discovery* session, so the revision rule alone would have accepted it. **The other half of that sentence is the sender-lifetime table below**: a frame this gate *admits* may still belong to a dead sender session | `RetiredSessionProvenanceTest[s]` |
| 4 — `PONG` | A full `RTT_WINDOW_CAPACITY` (64) of retired-connection `PONG`s, each carrying an absurd ~1.4-hour round trip: all 64 refused and counted, and Session B's fresh RTT window's p95 stays under 1 ms. Pre-fix: the window holds the injected value, which is the input to `LEAD = max(120 ms, 4 × rtt_p95)` | `RetiredSessionProvenanceTest[s]` |
| 4 — `PONG` on the live connection | Still measured normally, so the gate did not turn keepalive off | `RetiredSessionProvenanceTest[s]` |
| 4 — `PAIR_CONFIRM` | A real silent connect with a known peer, a real link loss, a real first-meeting with an **unknown** peer, then the parked `PAIR_CONFIRM` and this user confirming: **no pin is written**, no `PairingSucceeded`, no `PairingFailed`, and the six digits stay up. Pre-fix: the trust store contains the unknown peer | `RetiredConnectionPairingTest[s]` |
| 4 — `PAIR_RESULT` / fatal `ERROR` | Neither can drive the successor's exchange into `failPairing`; the prompt survives. Pre-fix: `PairingFailed(identity_mismatch)` and `PairingFailed(pairing_rejected)` respectively, with the live connection left open and `pairing` already null | `RetiredConnectionPairingTest[s]` |
| 4 — the live pairing still completes | Peer C's **own** `PAIR_CONFIRM`, produced by its user confirming, still writes the pin. A fix that refused every pairing frame would pass every row above and break the app | `RetiredConnectionPairingTest[s]` |
| all — being late is not being stale | A frame dispatched late *within its own still-live session* is still delivered, tagged that session's own generation | `RetiredSessionProvenanceTest[s]` |

**Pre-fix evidence.** Each suite was re-run against production code with exactly **one** thing
reverted — the relay's liveness guard, then `handleFrame`'s pre-authentication connection gate, then
the coordinator's sink closures — the same isolation technique A4–A7 used.

#### `AUDIO_STATE` sender lifetime (ADR-021 Amendment A7, PROTOCOL §4.4.2)

A **different** question from the table above, and both are enforced. ADR-025 asks which *connection*
authorised a frame; this asks which of the sender's *counters* a `revision` came from. A frame can be
perfectly live by the first rule and belong to a dead sender session by the second — which is what
`docs/STATUS.md` §4 problem 47 was.

Everything below runs on two real `ControlSessionManager`s over real TLS 1.3 with the real handshake,
trust gate, publisher, relays, read loop, ADR-025 gate, codec and inbox. A lifetime restarts by the
same `resetForNewSession` call `SessionCoordinator.startDiscovery` makes; **no row calls
`AudioStateInbox.reset()`**, because a test that pokes the inbox proves nothing about the lifecycle.

| Case | What is asserted | Suite |
|---|---|---|
| 1 — ordinary reconnect | The publisher survived the blip, so `revision` 11 is accepted after a real boundary and the epoch does **not** move. Nothing is counted as retired | `AudioStateSenderLifetimeTest[s]` |
| 1 — continuity is not bought cheaply | A delayed `revision` 7 from that same lifetime, sent on the **live** connection so only §4.4's rule can refuse it, is still dropped and counted as *stale* | `AudioStateSenderLifetimeTest[s]` |
| 2 — a restarted sender | Floor 50, the publisher restarts, and its `revision` 1 is **adopted** under a new epoch — the receiver does not wait for 51. Pre-fix: the held state stays at 50 and the row times out | `AudioStateSenderLifetimeTest[s]` |
| 2 — and then orders normally | The new lifetime's own floor holds: its `revision` 1 after its 2 is dropped as stale | `AudioStateSenderLifetimeTest[s]` |
| 3 — a straggler, on the live connection | The dead lifetime's `revision` 51 arrives with the **live** generation, so ADR-025 admits it (`droppedRetiredGeneration == 0`) and the epoch rule refuses it (`droppedRetiredEpoch == 1`). The successor's state stands. Pre-fix: 51 replaces it | `AudioStateSenderLifetimeTest[s]` |
| 3 — the same straggler, on its own connection | Refused one layer earlier, by ADR-025 (`droppedRetiredGeneration == 1`, `droppedRetiredEpoch == 0`). The two defences are asserted separately so neither can be mistaken for the other | `AudioStateSenderLifetimeTest[s]` |
| 4 — no successor session at all | A frame read under a session that ended, dispatched while `liveAuthenticatedGeneration` is null, mutates nothing. ADR-025's rule, kept as a regression | `AudioStateSenderLifetimeTest[s]` |
| 5 — generation alone | Two real reconnects advance the authentication generation (asserted against it, not inferred) and the revision namespace does **not** restart — PROTOCOL §4.4.1's rule, checked rather than assumed | `AudioStateSenderLifetimeTest[s]` |
| 6 — the Phase 5 drift input | After a lifetime restart the peer's `route_state: transitioning` **is** adopted, and so is the `stable` that follows. This is the input `AppContainer.routeTransitioning` / `SessionRouteStatePort` use to suspend ARCHITECTURE §7.3's ladder, which is why case 2 is more than a diagnostics row | `AudioStateSenderLifetimeTest[s]` |
| the coordinator's own decisions | Each discovery session mints a lifetime never used before; a reconnect and a mode change mint none; a reconnect keeps the peer's held state **and** its floor; a new discovery session drops that state **and** the retired lifetimes with it | `SessionCoordinatorAudioStateLifetimeTest` (Android — §4 problem 48) |

**Pre-fix evidence.** Reverting **only** `AudioStateInbox.accept`'s epoch rule — wire field, publisher,
coordinators and vectors all left in place — fails **5 of 9** rows on each platform. The 4 that still
pass are the positive controls (cases 1, 4 and 5), which is the point: the fix must not buy case 2 by
giving up reconnect continuity or stale-frame refusal.

**Stress.** 5 consecutive `--rerun-tasks` runs on Android and 5 on iOS, 0 failures — both suites open
real sockets and drive real handshakes, so a timing-sensitive row would show up here.
`RetiredSessionProvenanceTest[s]`: **8 of 10 fail on each platform** (the two that pass are the
positive controls, which must pass both ways). `RetiredConnectionPairingTest[s]`: **3 of 4 fail on
each platform**. `SharedLibraryReadProvenanceTest`: **3 of 5 fail**.

**Both platforms are equally affected**, and the iOS window is *wider* for findings 1–3: `await
relay.deliver(...)` is a real actor hop out of the manager, where Android's is a thread-preemption
point between the binding capture and the sink's live read.

**How the park is produced** is A7's construction, unchanged and for A7's reason — `currentReadBinding()`
then `handleFrame(binding, frame)` with a **real** session boundary between them. What it does **not**
measure is the *timing* of the real window; that remains argued.

**One harness defect was found by CI and not by this machine** (run `34697787287`). The *positive
control* `the live connection's own PAIR_CONFIRM still completes pairing` waited only for **this**
device's pairing prompt before telling the peer to confirm — and `confirmPairing` silently returns
when no exchange exists yet, which is right for production (a user cannot tap confirm before the six
digits appear) and wrong for a harness driving the API faster than a user. On a slower runner the
peer's `beginPairing` had not yet run, so its `PAIR_CONFIRM` was never sent and the case timed out.
Both platforms now wait for **both** prompts. No production code changed, and the three stale-frame
cases — what ADR-025 is actually about — passed that CI run unmodified.

**Stress.** The two Android real-TLS suites **10×** with `--rerun-tasks`, 14/14 cases on every
iteration, 0 failures; `SharedLibraryReadProvenanceTest` **3×** at 5/5; the two iOS suites **5×** at
14/14. These suites open real loopback TCP listeners and use fixed `peer_id`s, so **two concurrent
copies of the same suite cross-connect** — a property of the harness that `StaleReadGenerationTest`
shares, and the reason the figure above is a *serial* one. Measuring it took four attempts: three
were invalidated by a second Gradle invocation running against the same project, whose captured
causes were `Unable to delete directory '.../compileDebugKotlin/classes'` and a
`:network:compileDebugUnitTestKotlin` failure — the compiler, not a test.

**What this does not cover.** `ios/RideLink/SharedLibraryCoordinator.swift` has no coordinator-level
regression because iOS has no app-target test bundle (§4 problem 48) — on iOS the defect is pinned at
the relay instead. `swiftlint`/`swiftformat` did not run, because neither is installed here nor in CI
(§4 problem 49). And every figure here is a *software* figure: nothing ran on a phone, no audio
reached a speaker, and no real-device gate moved.

### 3.1a Phase 2a voice — what is proven on a laptop, and what is not

**Proven, and it is real media rather than a mock.** `VoiceEngineLoopbackTests` (iOS package, runs
on macOS under `swift test`) stands up **two real `WebRtcVoiceEngine`s** and negotiates them against
each other. This is possible because `stasel/WebRTC`'s XCFramework carries a macOS slice, so the
test links the same WebRTC binary an iPhone build would ([ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md)).
Asserted, from the stack's own statistics:

| Property | Evidence |
|---|---|
| Host candidates **only** — PROTOCOL §7.6's no-STUN/no-TURN policy is real, not aspirational | gathered candidate-type set is exactly `{host}`; no `srflx`, no `prflx`, no `relay` |
| DTLS-SRTP actually completes | `dtlsState = connected`, `dtlsCipher = TLS_AES_128_GCM_SHA256`, `srtpCipher = SRTP_AES128_CM_HMAC_SHA1_80` |
| Opus is negotiated for an audio-only m-line | `audio/opus`, 48 000 Hz |
| Both peer connections reach `connected`, and each sees the other's track | `transportState = connected` on both; remote track present on both |
| Deterministic | full suite run 5 consecutive times, 0 failures |

**The Phase 2a security invariant is proven over real TLS on both platforms** —
`VoiceAuthenticationGateTest` / `VoiceAuthenticationGateTests`: two real unpaired peers complete
TLS, reach `PAIRING` with an unanswered six-digit code, and one sends every `VOICE_*` frame there
is. None reaches the voice subsystem, the refusals are *counted* (so the test cannot be satisfied by
the frames never being sent), and the same frames from the same peer **are** acted on once both users
confirm.

**Not proven, and none of it may be reported as passing:**

| Absent | Why it cannot be tested here |
|---|---|
| Any audio captured or played | No microphone and no speaker in a headless test run. `packetsSent = 0` in the loopback test is expected: the transport is up, nothing is speaking into it |
| The **Android** media path at all | `PeerConnectionFactory.initialize` requires an Android `Context`, so `WebRtcVoiceEngine` on Android cannot be exercised by a JVM unit test. It compiles and is wired; that is the whole claim |
| `AVAudioSession` (`IosVoiceAudioSession`) | Unavailable on macOS. Its **pure** mapper (`IosAudioRouteMapper`) is unit-tested; the session itself is not |
| `AudioManager` (`AndroidVoiceAudioSession`) | Needs a device. Its **pure** mapper (`AndroidAudioRouteMapper`) is unit-tested; the session itself is not |
| The ride foreground service | Needs a device. Whether the `microphone` service type is accepted and whether capture survives a screen lock are device facts |
| Bluetooth anything, and every latency figure | The whole point of the device gate — see §6 and §9 |

`VoiceControllerTest`/`VoiceControllerTests` drive the controller against **fakes**. They prove the
controller's effects and lifecycle; they say nothing about the codec, and the files say so.

`VoiceInputMailboxTest[s]` exhausts the bounded input mailbox (PROTOCOL §7.5, ADR-020 Amendment A2)
in isolation — lane classification, priority draining, the critical/ICE bounds, coalescing — with
no controller and no coroutine/actor involved. `VoiceEngineGenerationTest[s]` exhausts the strict
generation guard the same way, since neither real `WebRtcVoiceEngine` can be constructed in a host
unit test to prove it directly. `VoiceControllerMailboxTest[s]` proves the wiring: that flooding a
live controller cannot grow its memory past either bound, that a critical-lane overflow degrades
safely without releasing capture or killing the control session, and that `stop`/`onControlLinkLost`
remain processable under a saturated mailbox. Several of its scenarios deliberately flood the
mailbox **before** the consumer exists (`ManualDispatcher` on Android; a deferred `attach()` on
iOS) rather than racing a live one, because whether an overflow is guaranteed or merely likely
depends on how fast the consumer happens to be scheduled — the mailbox's own bound is
enforced synchronously regardless, but a *test* asserting overflow occurred needs the flood to win
deterministically, not by chance on a fast machine.

### 3.1c Voice lifetime across a control-session boundary — problems 50, 56, 57 and 59

Added by the thirty-fifth session (`docs/STATUS.md` §2al, [ADR-020 Amendment A5](DECISIONS/ADR-020-webrtc-voice-foundation.md))
and extended by the thirty-sixth (§2am, [Amendment A6](DECISIONS/ADR-020-webrtc-voice-foundation.md)),
which found that A5's own fix had made a **failed send** speak for a **control lifetime**. Every
defect here was **reproduced against unmodified production code before it was fixed**, and every
regression below was re-run against the pre-fix sources to confirm it fails there — a regression that
has never been seen to fail proves nothing.

**The caveat this section carried is gone, and what replaced it is below.** The problem-50 discard used
to be scoped by **arrival order** rather than by lifetime identity, and A5's claim that offer time made
it "exact rather than a race" was false in both directions (`docs/STATUS.md` §4 problem 60). ADR-020
Amendment A7 closed it: every semantic `VOICE_*` input now carries the control generation that admitted
it, every lifetime boundary names the generation that ended, and the rows below are joined by the P60
rows that pin the identity itself. **One residue is still open and is not closed by anything here** —
a boundary applied after a successor's work has already been *reduced* retires the successor's
negotiation (§4 problem 61). The rows below prove nothing about that case, and the one obvious fix for
it was implemented and rejected as strictly worse.

`VoiceControllerLinkLossOrderingTest` (Android) / `VoiceControllerLinkLossOrderingTests` (iOS):

| ID | Interleaving | Pass condition |
|---|---|---|
| P50-A | A remote `VOICE_OFFER` is queued, then `ControlLinkLost` is queued, then the consumer runs | After the teardown's `stop`, **no** `start(…)`, `applyRemote(OFFER)` or `createAnswer`; status `IDLE`; no answer on the wire |
| P50-B | The same for a queued `VOICE_ANSWER` | No `applyRemote(ANSWER)`; status `IDLE` (already inert via the generation guard — pinned so it stays that way) |
| P50-C | The same for a queued `VOICE_ICE` | No `addRemoteCandidate` reaches the engine |
| P50-D | The same for a terminal `VOICE_STATE` | Controller idle; nothing rebuilds the peer connection |
| P50-E | The same for a queued peer `VOICE_STATE { negotiating }` on the **offerer** | No `start(…)`, no `createOffer`; status `IDLE` |
| P50-F | A **fresh** offer after the link is restored | Still applied and answered; capture neither reopened nor closed |
| P56-A | Start Voice pressed while the ladder is reconnecting (`send` returns false), then a reconnect | The rebuild puts a **new** offer on the wire; capture never closed |
| P56-B | The same reached the other way — `StartRequested` and `ControlLinkLost` queued together | Identical outcome |
| **A-1** | A `SendOffer`/`SendAnswer` **parks in flight**; the lifetime ends; a successor authenticates and its peer's fresh `VOICE_OFFER` is admitted; only then does the parked send report `false` | The successor's offer is **applied and answered**; status `NEGOTIATING` on the successor's generation. *Problem 57* |
| **A-2** | The same parked send, but a `StopRequested` is queued before it reports `false` | The stop is still applied — capture released exactly once. A degrade may not erase the input `shutdown()`/`retireSession` completes on (ADR-026 / rule 21). *Problem 57* |
| **P59** | An **answerer** presses Start Voice while the ladder is reconnecting, so its intent-to-talk `VOICE_STATE { negotiating }` cannot be sent; then a reconnect | The rebuild puts a **new** `negotiating` intent on the wire; capture never closed. *Problem 59 — problem 56's untouched half* |
| **P60-1** | Generation A's link loss is applied **first**, and only then is A's in-flight `VOICE_OFFER` submitted (Window 1) | The offer is **refused**: no `start(…)`, no `applyRemote(OFFER)`, no `createAnswer`, no answer on the wire, status `IDLE`, and one `RETIRED_CONTROL_LIFETIME` drop — surfaced, not silent. *Problem 60* |
| **P60-2** | Generation B's `VOICE_OFFER` is queued, and only then is generation **A**'s link loss delivered (Window 2) | B's offer is **applied and answered** on B's own generation; status `NEGOTIATING`; **no** `RETIRED_CONTROL_LIFETIME` drop. *Problem 60* |
| **P60-3c** | Both A's and B's offers are queued when A's boundary is offered | Only B's survives and is answered; A's never starts anything after the boundary. *Problem 60* |

Determinism differs by platform and the difference is deliberate: Android uses a `ManualDispatcher`,
iOS uses `FakeVoiceAudioSession.armOpenGate()` to park the consumer inside `startLocalAudio` — a Swift
actor is reentrant, so `submit` and `onControlLinkLost` still reach the mailbox while it is parked.
**A-1 and A-2 park a different thing**, and it has to be the transport: the defect is about a
`Boolean` that arrives late, so the seam is `RecordingVoiceTransport`'s `parkWhen`/`armSendGate`,
which suspends the controller's single consumer *inside* `perform`. That is the production shape —
`VoiceSignalRelay.send` suspends at `withContext(ioDispatcher)`, a write lock and a socket `flush()`
on Android, and at three actor-releasing `await`s on iOS — not a contrivance.

**P60-2 and P60-3c park the same transport on iOS, and that is a correction rather than a preference.**
Written without it they submitted a signal and then delivered a boundary, relying on the real consumer
task not draining in between — which it sometimes did: 3 failures in 50 runs, and the failure was a
real defect (§4 problem 61) rather than flake. Parking the consumer inside a send makes "both are
queued when the boundary is offered" a fact. Android's `ManualDispatcher` already gave that for free.

### 3.1c Lifetime identity itself — ADR-020 Amendment A7

The rows above are the *controller's* behaviour. Two more suites pin the identity the controller now
decides on, and they exist because a controller test alone cannot distinguish "the right rule" from
"the right ordering on this machine".

`VoiceMailboxLifetimeIdentityTest` (Android) / `VoiceMailboxLifetimeIdentityTests` (iOS) — the pure
half. Every case is a straight-line sequence of `offer` calls with **no scheduling in it at all**,
which is the point: if any answer depended on when something ran, the file could not exist.

| ID | Case | Pass condition |
|---|---|---|
| P60-3 | A's and B's signals both queued, then A retires | A's is discarded and counted; B's survives, carrying B's generation |
| P60-4 | A retires first, then A's and B's signals arrive | A's is **refused** (`RetiredGeneration`, counted, and **not** an overflow); B's is accepted. Verdicts identical to P60-3 — the only difference is arrival order, which is what must not matter |
| P60-4a | Every lane a peer signal can occupy (critical / ICE / terminal / coalesced) | A retirement reaches all four and **no** local input; B's four are then all accepted |
| P60-4b | A's late signal offered while B's is queued, with **no** boundary delivered at all | Refused — B's admitted work is itself the proof that A ended. The `COALESCED` slot still holds B's §7.3 intent-to-talk |
| P60-4c | Two peer states from the **same** generation | Still coalesce to the newest — the comparison is strictly `<` |
| P60-5 | A → B → C, retiring A then B, with late signals from each | Every retired generation's work is inert; C's is accepted; a late boundary for an *older* generation cannot lower the floor |
| P60-6 | A genuinely new session's mailbox | No floor, nothing retired. The producer half is `VoiceLifetimeProvenanceTest[s]` below |
| P60-7 | `StopRequested` | Retires nothing, discards nothing, and is never displaced by a link loss (problem 57 / ADR-026 rule 21) |
| P60-8 | `NegotiationSendFailed` | Retires no control generation and discards no successor work — a send failure stays negotiation-scoped (problem 57) |
| P60-9 | A link loss naming **no** generation (the mailbox-overflow degrade) | Tears down, retires nothing, discards nothing |
| P60-10 | A link loss offered when a newer generation has already admitted work | **Still delivered to the reducer.** The teardown is never suppressed. Unchanged by ADR-020 Amendment A8, and now right for a sharper reason: the mailbox delivers every boundary and the *table* decides what one means (P61-* below) |

`VoiceLifetimeProvenanceTest` (Android) / `VoiceLifetimeProvenanceTests` (iOS) — the production half,
against real `ControlSessionManager` code:

| ID | Case | Pass condition |
|---|---|---|
| P60-R1 | `deliver` with a `liveGeneration` supplier that **changes between calls** | The sink is handed the frame's own generation, not the one live afterwards. Anything that re-read live state to label the frame would be caught here |
| P60-R2 | `deliver` with a frame whose own generation is not live | Still refused and counted (ADR-025 unchanged) |
| P60-R3 | One manager: connect, `shutdown()`, connect again | `authenticationGeneration` strictly increases and is **never reset** — the fact the monotonic floor rests on |
| P60-R4 | Two real TLS sessions on one manager, with a coordinator-shaped consumer **held** on generation 1's `LinkLost` | Generation 2 authenticates and its own `VOICE_OFFER` reaches the voice sink, labelled generation 2, with the loss still unconsumed. This is Window 2, and it is not a race |
| P60-R5 | A dial that never connected | Its `LinkLost` names **no** generation — nothing authenticated, so nothing is retired |

`SessionCoordinatorAudioStateLifetimeTest` (Android only) adds the two coordinator rows: a `LinkLost`
naming the predecessor leaves a successor's later signal admissible, and one naming a generation
refuses that generation's. **There is no iOS equivalent**, because `ios/RideLink/` has no test bundle
at all (`docs/STATUS.md` §4 problem 48). Both ends of the iOS wiring are tested and the wiring itself
is one exhaustive pattern match; that is not the same as testing the middle.

**Pre-fix proof.** Every row above was run against the focused production change **reverted** to its
pre-amendment arrival-order semantics, on both platforms. Android: 10 of 13 pure rows, all three
controller rows and one coordinator row fail. iOS: 10 of 13 pure rows and 11 assertions across the
controller rows fail. The two characteristic outputs are the defects themselves — Window 1 as
`after stop=[start(…900), applyRemote(OFFER), createAnswer]`, Window 2 as
`calls=[setMicrophoneMuted(true), stop]` with status `idle`.

**Stress:** 50 consecutive clean runs per suite per platform, 0 failures, after the iOS controller
rows were made deterministic.

#### Control-lifetime ownership of a live negotiation (ADR-020 Amendment A8, §4 problem 61)

`VoiceControlLifetimeOwnershipTest` (Android) / `VoiceControlLifetimeOwnershipTests` (iOS) — the
*state* half, where P60's rows are the *queue* half. A reduced input is no longer an input, so none of
the rows above reach this.

Determinism has a different source on each platform and no sleep in any assertion: Android uses the
`ManualDispatcher`; iOS sequences on an observable that proves the previous step was reduced —
`awaitEngineCall` for work, and the `SUPERSEDED_CONTROL_LIFETIME` counter for a boundary that was
correctly ignored. That counter exists partly for this: preserving a successor produces no other
observable at all.

| ID | Case | Pass condition |
|---|---|---|
| P61-A | B's offer admitted **and fully reduced**, then A's boundary arrives | B's negotiation survives untouched — status still `NEGOTIATING`, **not one** further engine call, and the boundary counted as `SUPERSEDED_CONTROL_LIFETIME` |
| P61-B | B's offer admitted and reduced but **refused** by `GENERATION_MISMATCH` against A's live negotiation, then A's boundary | A's negotiation **is** retired, media stops, capture stays. Nothing is counted as superseded. **This is the row the rejected suppression fails**, and the reason the fix is about ownership and not about which generation was seen last |
| P61-C | C owns the negotiation; A's and B's boundaries arrive, **drained one at a time** | Neither retires C; C's own boundary does. Both older boundaries are counted, which is what proves each was genuinely applied rather than coalescing in the single-slot `TEARDOWN` lane |
| P61-D | The owning lifetime's own boundary | PROTOCOL §7.8 in full: media stops, capture is **not** released, nothing is sent on the dead link, and `VoiceNegotiation` authors no retry. The fix must not make link losses inert |
| P61-E | A negotiation started by a **local press** under B, then A's boundary, then B's | A cannot retire it; B can; capture survives both |
| P61-F | Start pressed with **no** authenticated lifetime, then a successor authenticates | Capture opens and consent is recorded, **no** negotiation and nothing on the wire; a boundary in the gap does not close capture; the successor's rebuild starts the negotiation and it is genuinely owned by the successor |
| P61-G | A held remote offer delivered by B, then A's boundary, then consent under B | The held offer survives and is answered. It is the only copy — a peer never re-sends one |
| P61-H | A boundary naming **no** lifetime against a negotiation owned by C | Retires unconditionally. The mailbox-overflow degrade is a local safety valve and must work whoever owns what |
| P61-I | A peer's `closed`, then a boundary | Ownership cleared with the negotiation, so the boundary is the pre-existing empty-table no-op and **not** a supersession |
| P61-J | A mode change under a live negotiation (Android) | Does not move the owner: a later predecessor boundary is still inert and the owner's still works |

The pure table's own half is in `VoiceNegotiationVectorTest[s]` over `protocol/vectors/voice-fsm/`:
seven ownership rows (the rule's four corners, a held offer, the establishment cases), the two
`StartRequested`-with-no-lifetime rows and their rebuild, plus two property tests — *every resulting
state names an owner iff it holds negotiation state*, and *only a boundary older than the owner is
inert*, the second exhausting role × status × {older, equal, newer, null}.

**Pre-fix proof.** Run against the focused reducer change reverted: on Android, 6 of the 10 controller
rows and 3 of the vector suite's tests fail; on iOS, 5 of 9 fail. The rows that pass in both
directions are the guards (P61-B, P61-D, P61-H, P61-I and the mailbox row) — they exist to prove the
fix does not make link losses inert, which is the obvious wrong way to close this.

**Stress:** 50 consecutive runs of the Android voice suites (`core.voice.*`, `network.voice.*` and
`SessionLifecycleRestartTest`) and 50 of the iOS equivalents. **Figures, and one honest caveat:** every
P61 row passed every run on both platforms, and the Android loop recorded one failure in 50 that is
**not** a P61 row and **not** a product defect — `VoiceControllerIntercomTest > a link loss keeps
capture and the rebuild does not reopen it` asserts on a *published diagnostics field* immediately
after awaiting an *engine call* that `stopMediaTransport` records **before** `publishEngineDiagnostics`
runs, so the snapshot it reads can still be the pre-boundary one. It is a **pre-existing** test-side
race: 1 failure in 50 on this branch, **1 in 50 on the pre-change baseline** (PR #2's head, `eb26a84`,
where a *different* test of the same class fails the same way), and 0 in 60 with the class run alone,
so it needs the fuller suite's contention to surface. Recorded as `docs/STATUS.md` §4 problem 62
rather than fixed here, because it is not this change's and fixing it would edit a suite this change
does not otherwise touch. **Every P61 row passed every run on both platforms.**

#### Cross-lifetime authority: held offers and outbound sends (ADR-020 Amendments A9 and A10, §4 problems 63, 64 and 66)

`VoiceCrossLifetimeAuthorityTest` (Android) / `VoiceCrossLifetimeAuthorityTests` (iOS) — the review
**of** Amendment A8. A8 gave a negotiation an owner; these are the two questions it did not ask, and
production answered both wrongly. The P63-B rows and the P66 rows are the review **of A9**: A9 answered
its own question safely in both directions and *not live* in one, and its regression concealed that by
supplying an event production never sends. The P66 rows exist to make that impossible to repeat —
they assert progress from the last event the production event source actually produces. Same determinism sources as the P61 rows above, with the two new
drop counter `RETIRED_HELD_OFFER` playing the role `SUPERSEDED_CONTROL_LIFETIME` plays there: it makes
a refusal observable, so no assertion has to sleep. (`SUPERSEDED_START_LIFETIME` played the same role
for the opposite ordering until Amendment A10, which replaced that refusal with progress — the
observable there is now the `createAnswer` the progress produces.)

`RecordingVoiceTransport` on both platforms now models production's outbound rule — a frame is written
to the connection its authorising lifetime owns, or to none at all. It is **off by default**, so every
suite written before this amendment is unchanged; only a suite that is about two lifetimes turns it on.

| ID | Case | Pass condition |
|---|---|---|
| P63-A | A's offer held (no consent), A dies, B authenticates, tap Start **before** A's boundary is consumed | A's SDP is **not** applied and **not** answered; nothing naming A's `voice_session_id` is written; §7.3's intent-to-talk goes out on **B**; `RETIRED_HELD_OFFER` counted; capture opened once, closed zero. Then A's boundary is inert, B's fresh offer is answered under **B's own** `voice_session_id`, and capture is still never reopened |
| P63-B1 | The opposite ordering: B's offer held, then a tap authorised by **A** is drained. *(Rewritten by Amendment A10 — the A9 row it replaces asserted a refusal and reached its conclusion through a hand-supplied second `start(B)` that production never sends)* | B's offer is **applied and answered**, under **B's** `voice_session_id`; owner stays **B**, never the press's A; `localAudioOpen` true; **neither** `SUPERSEDED_START_LIFETIME` **nor** `RETIRED_HELD_OFFER` counted; capture opened once, closed zero — and **no second press anywhere** |
| P63-B2 | The answer callback that follows P63-B1 | `SendAnswer` and `SendVoiceState { connecting }` both name B's `voice_session_id` **and** control generation B; **no send is even attempted** on A; status `connecting` |
| P63-B3 | A's delayed boundary after P63-B1 | The negotiation **survives**; `SUPERSEDED_CONTROL_LIFETIME` counted; no `stop` on the engine; capture never closed. This is what the owner staying B buys |
| P63-B4 | B's own boundary after P63-B1 | Ordinary §7.8 teardown: media stops, `voice_session_id` cleared, status `idle`, capture **not** released. *Passes pre-fix vacuously and is recorded as a preservation test, not a regression* |
| P63-C | A held offer answered by **its own** lifetime's consent | Answered exactly as before Amendment A9, nothing counted. The fix must not make the ordinary path a refusal |
| P66-P | **The production event source, iOS** (`VoiceConsentAcrossLifetimesTests`): press under A, `.connected(B)` processed while the published `localAudioOpen` is still false, B's offer admitted and held, then the deferred press finally reaches the mailbox — **and nothing after it** | The held offer is answered, the negotiation is B's, and the answer is written on B. Pre-fix every claim fails: `SUPERSEDED_START_LIFETIME` counted 1, status `idle`, no `applyRemote(OFFER)`, no `createAnswer`, nothing sent. Fully event-driven — a diagnostics edge is the proof each step was *reduced*; the only deadline in the file is a failure watchdog nothing is ordered by |
| P66-M | **The mirror is checked** (same file) | `SessionCoordinator.swift` is read from source and must still contain the three decisions the test reproduces. iOS's app target has no test bundle (`docs/STATUS.md` §4 problem 48), so this is what stops the mirror silently drifting into a test of nothing |
| P66-A | **The Android seam** (`SessionCoordinatorIntercomConsentTest`, real `SessionCoordinator`, manual dispatcher) | A press offers **synchronously**, so a frame admitted after it is behind it in the same `CRITICAL` lane: B's offer is answered directly and **never held**, and the stale-press branch is never reached. The second row asserts §7.8's rebuild issues no press when no consent has been recorded — the step that leaves iOS's deferred press as the only one in flight |
| P64-A | An offerer's Start authorised by A, drained after B authenticated | Every attempt names **A**; nothing is written at all; the offer *is* attempted and refused rather than skipped; the negotiation degrades; capture opened once, closed zero. The rebuild under B then writes a **fresh** `voice_session_id` on B's wire, with capture still opened once |
| P64-B | The answerer's intent-to-talk, same ordering | Refused and **degraded** — problem 59's wedge stays closed — then B's own intent goes out on B |
| P64-C | The offer's write **parked inside `perform`**, the lifetime replaced underneath it, a `StopRequested` queued behind it, then the write released reporting success | The parked offer never lands on the successor; the queued stop is **not** erased (capture released exactly once); the failure never speaks as `ControlLinkLost` |
| P64-D | `createOffer` dispatched under A, its callback resuming after B is live | The `voice_session_id` guard alone would pass it — the negotiation it names *is* live — so what refuses it is the owner the `SendOffer` carries. Nothing written; the offer attempt names A; the negotiation degrades |
| P64-E | A refused send degrades, then A's boundary, then B's rebuild | B's rebuild survives everything A left behind: fresh `voice_session_id`, no SDP authorised by A ever written, capture opened once and never closed |
| P64-P | Two real TLS sessions on one real `ControlSessionManager` (`VoiceLifetimeProvenanceTest[s]`) | `send(offer, generation 1)` after generation 2 authenticates returns **false**, is counted, and **never reaches the successor's peer**; `send(offer, nil)` likewise; `send(offer, generation 2)` is delivered, and the peer reads exactly one frame |

The pure table's half is in `VoiceNegotiationVectorTest[s]`: rows for the held-offer and stale-press
rules in **all three** owner comparisons (older, equal, newer) plus the no-owner case, a
`control_generation` on every outbound action in all 82 rows, and a new property on both platforms —
*every outbound action names a control lifetime the table already held*, non-null and drawn from the
state the table held before or after the transition, never invented.

`SUPERSEDED_START_LIFETIME` deliberately has **no** vector row after Amendment A10, and that is a
finding rather than an omission: what it still covers is newer-owned negotiation state that is not a
held offer, and no legal state has that shape. A row for it *fails* the pre-existing
`testNegotiationStateAndItsOwningControlLifetimeArePresentTogetherOrNotAtAll`, which is how the
unreachability was confirmed rather than assumed. The branch stays as a fail-closed refusal.

**Pre-fix proof, per half.** With **only** Amendment A9's held-offer rule reverted, P63-A fails and all
four P64 rows pass. With **only** the transport binding reverted, P64-A…D fail and the P63 rows pass.
Neither fix is carrying the other. With **only** Amendment A10's branch reverted, P63-B1/B2/B3 and
P66-P fail and every other row here passes — P63-B4 does not, because it passes pre-fix vacuously.
Every defect was first reproduced against *entirely unmodified* production sources — see
`docs/STATUS.md` §2ap.1 and §2aq.2 for the traces.

**Deliberately not asserted.** A stale `NegotiationSendFailed` applied *after* a successor's rebuild
has been reduced is unreachable: the `SEND_FAILURE` lane outranks `CRITICAL` and the single consumer is
parked inside `perform` for as long as the write is, so the failure is always reduced first. The
reducer's guard against that ordering stays pinned in
`negotiation-send-failed-from-a-retired-generation-is-inert`. Writing a controller test for it would
have asserted a state no production ordering can produce — the Android draft of exactly that test
passed **vacuously**, and the iOS run is what exposed it.

**Stress (Amendment A9):** 50 consecutive clean runs of the Android focused lifetime suite
(`VoiceCrossLifetimeAuthorityTest`, `VoiceControlLifetimeOwnershipTest`,
`VoiceControllerLinkLossOrderingTest`, `VoiceControllerMailboxTest`, `VoiceControllerStopAwaitTest`,
`VoiceLifetimeProvenanceTest`) and 50 of the iOS equivalents — **0 failures each**, plus 20/20 on the
whole Android `:network` suite and 10/10 on `test assembleDebug assembleRelease` together.

**Stress (Amendment A10):** 50/50 on the Android focused `:network` lifetime suite, 50/50 on the new
focused `:app` coordinator suite, and 50/50 on the iOS focused lifetime suite (46 tests per run) — after
a defect in **this pass's own new test** was found by that stress run and fixed. P66-P failed 2 of the
first 25 iOS runs on `localAudioOpen`, because `diagnostics.localAudioOpen` is
`state.localAudioOpen && transmission.captureOpen` and the second half arrives through the *intercom*
mailbox, one drain after the engine call the test was waiting on. It now waits on that observable — still
no sleep — and the identical read in P63-B1 was corrected with it. That is a test-side ordering, not a
production one, and it is the third consecutive pass whose own new test was wrong first.

Two whole-suite runs on this branch each produced one loopback-TLS timeout in suites this change does
not touch (`VoiceAuthenticationGateTest`, `PairingSessionIntegrationTest`), against 0 in 24 identical
runs on the pre-change baseline. Recorded as `docs/STATUS.md` §4 problem 68 with both figures, and
**not** attributed to either side.

**Two honest caveats.** The iOS 50-run loop first failed at run 12, and the defect was in **this
pass's own new test**, not in production: `P64-P` reconnected before the manager had observed the
first connection's loss, so `promote` sometimes left the successor unauthenticated. Both platforms now
gate on `liveAuthenticatedGeneration()` going null and then reaching 2 — an observable, not a sleep —
and the loop is 50/50. And one **unattributed** failure of `RetiredConnectionPairingTest` was seen
once and did not reproduce in 30 further runs on this branch or 20 on the pre-change baseline; it is
recorded as `docs/STATUS.md` §4 problem 65 rather than assigned to either side.

`VoiceInputMailboxTest[s]` pins the lane and capacity rules within one control lifetime: a
`ControlLinkLost` discards that lifetime's queued peer signals and **no** local input; `StopRequested` — which shares the teardown lane but is not
a lifetime boundary — discards nothing, **and is never displaced by a `ControlLinkLost`** (the link
loss's discard still happens; only its slot is yielded, and a `StopRequested` offered over a pending
`ControlLinkLost` still replaces it); and a `NegotiationSendFailed` discards nothing, outranks the
critical lane, and neither displaces a teardown nor is displaced by one.

**Stress:** Android 30 consecutive clean runs, iOS 41, 0 failures each for P50/P56. For A-1, A-2 and
P59, added by the thirty-sixth session: **50 consecutive clean runs per platform**, 0 failures. These
are deterministic by construction, so a single failure would be a real failure rather than flake.

**Not proven by any of this.** No real WebRTC, no real socket, no device. These are controller and
mailbox properties; whether a real peer recovers a real voice session across a real Wi-Fi blip is
**V-01…V-11**'s question and remains pending.

---

### 3.1e Gap Start intent — ADR-020 Amendment A11, problem 69

The shared `VoicePendingStartIntentTest[s]` exercises sequential reducer and mailbox transitions;
`VoiceNegotiationVectorTest[s]` consumes the same 103 rows, including required pending-intent and
recorded-availability keys. Android `network.voice.VoicePendingStartIntentTest` drives the real
controller with a manual dispatcher. iOS `VoiceConsentAcrossLifetimesTests` uses the production
controller, diagnostics channel and generation-bound transport with a coordinator-shaped host.
The host's source check pins `SessionCoordinator.swift`'s immutable event generation, deferred
session-owned Start, single Connected event, absence of a projection-gated second Start, and
cancel/join wiring. No app XCTest bundle is introduced.

| ID | Event ordering / fault | Required result |
|---|---|---|
| P69-A | Start(nil) reduces before B authenticates, both roles | Consent and pending intent, no negotiation; B consumes once, owns the result; offerer uses B event's fresh ID, answerer emits intent-to-talk |
| P69-B | A dies; user tap captures nil; B Connected executes while published capture is false; only then deferred Start(nil) executes | Fresh B progress from production's event alone, no hand-injected Start(B) or second tap; both offerer and answerer hosts covered |
| P69-C | Offer send or answerer intent send returns false | Idle with capture retained, no new pending intent; attempted sends and offer counts remain stable across drain barriers and duplicate B events |
| P69-D | Start(nil), Stop, B | Pending intent cleared, capture released, no negotiation; session shutdown also reduces Stop |
| P69-E | B availability queued, B retired before consumption, C authenticated | Mailbox discards/refuses B availability; C alone consumes pending intent. Separately park B's actual offer send, replace connection with C, release: no B offer is written through C |
| P69-F | Duplicate B availability | One live negotiation, one offer/intent sequence, no extra engine start or fresh ID |
| P69-G | Pending nil Start races an explicit Start(B), either order | Existing idempotence consumes the intent at most once |
| P69-H | Held authenticated B offer meets Start(nil) | Nil supplies consent only; B supplies authority and ID, answer once; late A boundary inert, B boundary retires media but preserves capture |
| P69-I | B availability recorded while idle, then delayed A loss | B availability survives, so a later nil Start cannot disappear |
| P69-J | Connected(B) before delayed loss of live A | Stop A media before fresh B establishment; never re-own A or lose the only reconnect event |

The iOS negative assertions use a deliberately stale coalesced engine callback as a drain barrier:
its counted refusal occurs after critical voice work and send failures. New tests use no sequencing
sleeps; timeouts only fail a stalled test. Android's real `SessionCoordinatorIntercomConsentTest`
continues to pin its synchronous Start admission; identical iOS reachability is not claimed.

Pre-fix P69-B was executed against an isolated archive of unchanged `50a7291` production sources.
It failed on progress, status, ID and B outbound assertions, with idle/capture-open/no-frame state.
The inherited implementation's tests passed before the audit, but omitted lifetime and retry cases;
passing them alone was not closure evidence. See STATUS §2ar for full verification and stress counts.
**Historical A11 limit, repaired by A12 / §3.1f (STATUS §4 problem 70):** the source mirror
checks coordinator-owned work, not completion of the controller's own consumer. A separate parked
send probe against unchanged `50a7291` proves iOS shutdown can return before that send, and the old
action sequence can create media after shutdown. The pending-intent shutdown test covers the idle
case only. The separate A12 regression below proves the consumer join.
No wire-format or physical-device claim is made by these tests.

---

### 3.1f Terminal voice ownership and deferred predecessor consent (ADR-020 A12)

| Case | Deterministic proof |
|---|---|
| P70 send | Park the first negotiation-state send, start shutdown, observe cancellation without releasing the send. Cleanup must not have started. Release it, join two shutdown callers (one cancelled), assert one stop/release and no createOffer from the cancelled Start. The reviewed code fails this test before the fix. |
| P70 Stop | Reduce Stop and park its closed-state send. Shutdown must join that consumer and allow the already-owned cleanup to finish exactly once, even though pure state has already reset. |
| P70 poll | Await production's diagnostics poll entering a gated refresh. Shutdown cancels and joins it before cleanup; final diagnostics cannot be replaced by that stale refresh. |
| P70 attachment/routes | Park sink installation; shutdown joins attachment and cannot be reattached. Retained route/engine callbacks and peer/UI inputs after shutdown produce no calls or publications. Route delivery is cancelled, its channel finished, and its handle joined. |
| P71 host | Tap captures A while live; defer it; retire A; reduce B availability through the existing coordinator-shaped host; deliver Start(A). No held offer, extra tap or extra Connected. Both roles progress under B, with only B attempts accepted. Offerer sends a fresh-ID offer; answerer emits intent-to-talk and waits. |
| P71 pure/parity | Both roles prefer recorded explicit B over stale tap A, preserve an explicitly newer tap, and retain existing held-offer asymmetry. Send failure clears negotiation without creating pending intent; duplicate B cannot retry. 107 shared vectors plus sequential tests. |

Shutdown tests use gate-entry/cancellation observations and explicit release, never sleeps for
sequencing. The poll test awaits the real production timer's refresh; its timeout is a failure
watchdog. Problem 69's accepted source-mirror and ordering proofs remain in the focused suite.
See STATUS §2as for failing-before evidence, full platform checks, the 50-run iOS stress result,
and any corrected test failures. No app XCTest bundle or physical gate is claimed.

---

### 3.1g Phase 6 software closure and physical-qualification boundary (ADR-027)

Phase 6 software evidence is deterministic and cross-platform. Android and iOS execute the same
`protocol/vectors/coexistence/` rows for Modes A–E, active/inactive and duplicate edges, exact gain
restoration, policy switching, unavailable subsystems, interruption, route transition/timeout,
reconnect, teardown, and stale-generation input. Platform-driver tests use injected sleepers and
observable player calls; sleeps are never sequencing evidence.

| Software case | Required proof |
|---|---|
| D0 — no honest speech signal | Continuous Modes A/D report `SpeechActivity.unavailable`, never fabricate `.active` from an enabled track, produce no duck/pause, and surface `speechActivityUnavailable`; a genuine PTT or synthetic-VOX signal ducks/pauses normally once it arrives (ADR-027 Amendment A1, blocker 1) |
| D1 — Modes A/B | A genuine `SpeechActivity.active` signal ramps from the current base volume to a 25% multiplier in ten steps over 200 ms; inactive restores the exact base value |
| D2 — Mode C | At base 80%, PTT down (a genuine signal) targets 28%; PTT up restores exactly 80%; stored base volume never changes |
| D3/D4 — duplicate and rapid reversal | Duplicate active/inactive input starts no competing effect; reversal begins at the last applied gain and converges without overshoot |
| D5/D6 — teardown and reconnect | Terminal teardown joins restoration; old ramp completion cannot touch a successor player; a successor's coexistence generation starts neutral and is never seeded from a predecessor's cached diagnostics |
| P1/P2 — reconnect provenance | `VoiceDiagnostics.controlGeneration` (from `VoiceNegotiationState.negotiationControlGeneration`) is stamped at production time and checked, never re-derived, before a snapshot reaches coexistence; a snapshot naming a foreign or retired control lifetime is refused and counted rather than relabelled as the live generation's (ADR-027 Amendment A1, blocker 2) |
| PTT-50 | One ride/voice/player lifetime, 50 down and 50 up transmission edges, 50 duck and restore cycles; capture opens once, closes zero times during presses; voice session, peer connection and audio session are not rebuilt |
| Mode D | A genuine (peer or local) signal pauses once; duplicate active is inert; inactive resumes only the exact track locally paused by coexistence; user pause, track end/replacement, reconnect and teardown prevent stale resume |
| Mode switches | A→C, C→A, C→D, D→E, E→C, B→C and C→B clear obsolete gate/duck/pause state, preserve base volume and advance the effective audio projection through existing policy publication |
| Independent fallback | Microphone/voice/signalling/input failure leaves music usable; music/sync failure leaves voice usable; interruption and route timeout enter an explicit bounded fallback without a retry loop |
| Route and drift | Transition start/settlement remains callback-driven, timeout is failure rather than a measurement, stale generation callbacks are inert, and Phase 5 produces no correction or hard-seek-budget use while either peer is transitioning |
| Lifetime | Control A may die while ducked or transitioning; B may authenticate and rebuild voice; A's later diagnostics/speech/PTT/ramp callbacks are provenance-checked and inert against B; terminal shutdown waits for owned coexistence work before a second session starts |

The following rows remain **DEFERRED — PHYSICAL QUALIFICATION**. Simulator/emulator or pure-driver
evidence must not mark them passed:

| Physical case | Deferred evidence |
|---|---|
| A-03 | Microphone active while music plays on the actual Android/iPhone endpoints |
| A-05 | Real Bluetooth disconnect/reconnect and effective route/profile publication |
| A-06 | Real inbound phone call, interruption and should-resume behavior |
| A-08 | Audible duck/restore quality, clicks and perceived 150–250 ms ramp quality |
| A-10 | 50 physical PTT presses using helmet/TWS hardware; the software PTT-50 case above is not A-10 |
| A-11 | Real intercom off/on profile transition and measured settlement time |
| Physical matrix | Real iPhone, Android↔iPhone Wi-Fi/hotspot, helmet Bluetooth, TWS, profile/sample-rate switching, microphone behavior, screen lock, and riding/wind noise |

Until those rows run, Mode C remains the unmeasured architecture default,
`AUDIO_STATE.confidence` remains `assumed`, and no hardware-selected winner, audible-quality result,
or route-transition time may be claimed. Mode B remains **PENDING REAL AUDIO INPUT / LATER
HARDENING** because the pinned public WebRTC APIs provide no suitably fast production level source.

---

### 3.1h Diagnostics export and sideload provenance — ADR-029 Amendment A2, problems 107 and 109

NFR-08's export is a user-initiated share of the existing redacted sink, and nothing else.
Procedure: [SIDELOAD.md](SIDELOAD.md).

**Proven on a laptop, on both platforms:**

- `DiagnosticsExportTest` / `DiagnosticsExportTests`: the same golden text, apart from the platform
  line; any revision that is not
  exactly 40 lowercase hex renders as `unrecorded`; an event cannot forge a line; the sink is read
  at render time; the export is bounded by the 1,024-event retention.
- `DiscoveryPrivacyTest` / `DiscoveryPrivacyTests`: `AdvertiseState` logs the discovery handle as
  `dh:` plus 6 hex and never the instance name (problem 109). Both fail with the fix neutralised.
- Android `SessionCoordinatorDiagnosticsExportTest`: every identifier-bearing `SessionCoordinator`
  log site, driven through its real entry point with fabricated full-length values, reaches the
  export only as a 6-character prefix. A source scan pins that `SessionCoordinator` is the only
  production logger and that no log call interpolates a SAS/prompt, token, secret, exporter or key
  value.
- The Android Gradle file rejects a malformed `ridelink.sourceRevision`. The iOS device build expands
  `RIDELINK_SOURCE_REVISION` into `RideLinkSourceRevision`.

**Not provable on a laptop:** that the share sheet appears and delivers the file on a real phone,
and that the installed build's header names the right commit.

| # | Test | Pass condition | Status |
|---|---|---|---|
| DX-01 | Android physical phone: install through `tools/sideload/android.sh install`, then Export diagnostics log | Share sheet opens; the shared file's `source_revision` equals the provenance record; no full identifier in the file | Phase 9A |
| DX-02 | The same, with the share sheet cancelled | No crash; nothing leaves the phone; a later export gets a distinct URI and cannot change the earlier snapshot | Phase 9A |
| DX-03 | iPhone: personal-team install per SIDELOAD.md, then Export diagnostics log | As DX-01 | **DEFERRED — REQUIRES PHYSICAL IPHONE** (Phase 9B) |

### 3.1 The secure control channel — what is proven on a laptop, and what is not

Phase 1b's security path is exercised end to end by `TlsControlChannelTest` (Android) and
`TlsControlChannelTests` (iOS), over **real loopback TCP with a real TLS 1.3 handshake**: both
ends complete a mutually authenticated handshake with certificates this codebase encoded and
signed, each derives the other's `identity_spki_sha256`, both derive the **same** six-digit SAS
from the exporter, and the pin decision is asserted for trusted / unknown / changed-key /
expired-certificate / lying-`HELLO` peers.

Two substitutions make that possible on a laptop, and neither is hidden:

| Production | In the suite | Still real |
|---|---|---|
| Android Keystore holds a non-exportable P-256 key | An in-memory `KeyStore` holds a JCE P-256 key | the certificate encoding, the signing call, the `KeyManager` wiring, the SPKI derivation. **Not** the key's digest authorizations — a software key has none, which is exactly what hid STATUS §4 problem 122; `KeystoreTlsIdentityTest` (§4) closes that half on a real Keystore |
| `android.net.ssl.SSLSockets.exportKeyingMaterial` | `Conscrypt.exportKeyingMaterial` — the method the platform class delegates to | the TLS 1.3 handshake, mutual auth, the exporter computation |
| iOS Keychain holds the identity key | `SecKeyCreateRandomKey` with `kSecAttrIsPermanent: false` | everything else: Apple's shipping `Network.framework` and `Security.framework` |

So what the substitutions remove is *where the private key lives* and *which call frame reaches
the exporter* — not the cryptography, the wire format or the protocol. What they leave unproven is
listed in [`test-results/phase1b-security-spike-20260827.md` §5](test-results/phase1b-security-spike-20260827.md)
and is closed by I-02/I-03/I-04/I-19/I-20/I-21 on the two real phones, not by any laptop test.

---

## 4. L3 — Instrumented tests (emulator / simulator)

| Area | Test | Platform |
|---|---|---|
| Database | Room migrations (done — `SchemaMigrationTest`); FTS4 search ranking (done); 5 000-track insert performance (**pending**, see §4.3 L-01) | Android |
| Database | GRDB migrations (done — `LibraryDatabase.makeMigrator()` exercised by every `LibraryIndexerTests` run); FTS5 parity — **same query, same result set as Room** (matching search behaviour proven case-for-case, not literally cross-checked row-for-row against Room's own result set) | iOS |
| Library scan | synthetic MP3/AAC/M4A/FLAC fixtures in `test-media/synthetic/`; tag extraction; artwork; malformed/truncated file does not crash the scan — **done, both platforms, §4.3** (`LibraryIndexerTest`/`LibraryIndexerTests`, real emulator / real `swift test` execution) | both |
| Player | load/play/pause/seek/stop/end-of-track — **done, both platforms, §4.3** (`ExoPlayerMusicPlayerTest`/`AVAudioEnginePlayerTests`). Scheduled start at a future deadline and rate change are Phase 5 sample-accurate-scheduling concerns, not built or tested this phase | both |
| Transfer | loopback to self: 1 KiB / 5 MiB / 50 MiB; corrupt a chunk ⇒ rejected; truncate ⇒ rejected; cancel mid-transfer ⇒ `.part` removed; **no `.part` ever promoted** | both |
| Manifest sync | loopback sync of a 5 000-entry manifest; kill the sender after page 20 ⇒ receiver keeps the previous manifest and reports not-synchronised; retry succeeds | both |
| **Keystore TLS identity** | `KeystoreTlsIdentityTest`: real Keystore keys sign the certificate *and* the TLS 1.3 `CertificateVerify`; a real mutual handshake between two Keystore identities; re-issue keeps the SPKI; an incompatible identity is reported and replaced only explicitly. **Done — 8/8 on the API 36 emulator, the OnePlus Nord 5 (API 36) and the moto g57 power (API 37)**, 18 October 2026 | Android |
| Discovery | advertise + browse on loopback/emulator network; service resolves | both |
| **Discovery privacy** | advertised TXT key set is a **subset of `{v, dh, plat}`**; **no TXT value equals, contains or prefixes `peer_id`, `identity_spki_sha256` or any 6-hex prefix of either**; `dh` differs between two advertising sessions of the same install; `dh` is not persisted across app restarts; no TXT value contains a device or user name | both |
| Build baseline | `minSdk`/`compileSdk`/`targetSdk` equal 31/36/36; iOS deployment target equals the ADR-011 value — asserted from build configuration so drift fails a check | both |
| Route handling | simulated route change and interruption callbacks fire the right state transitions and emit an `AUDIO_STATE` with `route_state: "transitioning"` then `"stable"` | both — **the decision half is now L1**: `AudioSessionLifecycle` is a pure mirrored reducer covering the whole sequence, `shouldResume`, a media-services reset and a stale-generation callback (§3.1b). What is left for this layer is that the *platform* actually delivers those callbacks |
| Background | Android foreground service survives Doze simulation; iOS background-audio assertion holds | both |

### 4.1 Android ride-lifecycle and foreground-service tests

These exist because [ARCHITECTURE §6.4](ARCHITECTURE.md#64-android-ride-lifecycle-and-the-background-microphone-rule)
is a platform rule the app must obey, not a preference.

**Phase 2b split every row below in two, and only one half is done.** The *decision* — may this start
proceed, and with which of the service and the capture path — is `RideStartPolicy`, pure, mirrored
and exhausted by `RideStartPolicyTest[s]` over its whole 2^7 request cross-product (§3.1b). What each
row still tests is the *platform*: whether Android accepts the `microphone` foreground-service type,
whether capture survives a screen lock, whether the notification's actions work from a lock screen,
and whether `ForegroundServiceStartNotAllowedException` ever fires in practice. **Every one of those
is still pending** — `RideForegroundService` has never started (docs/STATUS.md §4 problem 25).

The eleventh session's hardening pass (ADR-021 Amendment A1, finding F) fixed a real ordering bug in
`AndroidVoiceAudioSession`'s listener registration (registered after the request it must confirm, on
both the open and the close path) and made sure the service is never told to stop before
`VoiceController.stopAndAwaitRelease()` confirms capture actually released. The thirteenth session
(ADR-021 Amendment A3) narrowed the same listener's teardown further: registering it in the right
order was not enough, because `close()` unregistered it as soon as every platform call that *could*
provoke a confirmation had been made, not once one of them actually had — losing an asynchronous
confirmation and reporting it as a timeout instead. `close()` now awaits the transition's actual
settlement (by the confirmation or by the existing failure-protection timeout) before unregistering.
All three are code fixes with laptop-testable coverage where the logic is pure or fake-driven
(`VoiceControllerStopAwaitTest`, `TransitionSettlementGateTest`,
`AndroidVoiceAudioSessionCloseOrderingTest`); the *platform* behaviour these rows exist to test —
whether `setCommunicationDevice` actually fires `OnCommunicationDeviceChangedListener` in the
corrected order, and with the corrected timing, on real hardware — is unchanged and still pending.

The Phase 3 closure-audit pass (fifteenth session) found one more defect in this same family and
reported it **without a fix**, out of that pass's own scope: `stopAndAwaitRelease()`'s outer
caller-facing timeout and `AndroidVoiceAudioSession.close()`'s inner route-settlement timeout are
both nominally five seconds, but the outer one starts first — so it is structurally guaranteed to
fire at or before the inner one, never independently of it — and `SessionCoordinator.releaseVoiceAndAwait()`'s
unconditional next step, `VoiceController.shutdown()`, read that timeout as license to cancel the
consumer coroutine still running `close()`, aborting it before `unregisterPlatformCallbacks()` and
the post-close intercom-gate update could run: a leaked `AudioManager` callback registration and a
gate left stuck open, not merely a theoretical race. The sixteenth session's hardening pass fixed
this: `shutdown()` now awaits the exact same completion signal `stopAndAwaitRelease()` uses,
**without a caller-side timeout of its own** — it must not give up early, because giving up means
cancelling the consumer out from under whatever it is still doing. Waiting is safe rather than an
unbounded hang because the only suspension involved is `close()`'s own inner route-settlement wait,
already bounded by `RouteTransitionTracker.DEFAULT_TIMEOUT_US`. `shutdown()` is also now idempotent
(a second, concurrent or later call is a no-op) and no longer calls `apply(.stopRequested)` directly
— it goes through the same mailbox `stopAndAwaitRelease()` does, removing a data race on `state`
that existed alongside the cancellation bug. New coverage: `VoiceControllerStopAwaitTest` (Android,
`network`) — `shutdown()` waits for an in-flight release rather than cancelling it, the exact
regression shape (a timed-out `stopAndAwaitRelease()` immediately followed by `shutdown()` on the
same stalled release), and repeated/concurrent `shutdown()` calls are idempotent; and
`SessionCoordinatorEndingEffectTest` (Android, `app`) — the same regression proven one layer up,
through the real `ENDING` effect. Both are pure/fake-driven and REAL-DEVICE INTERCOM GATE PENDING
like the rest of this section; iOS's `VoiceController` has no equivalent caller-facing timeout on
its own `shutdown()` (it directly awaits its single release path to completion), so this defect was
Android-only and iOS needed no change, only a clean regression re-run.

A narrower follow-up (ADR-021 Amendment A5) found that fixing `shutdown()` was not, on its own,
enough: `SessionCoordinator.releaseVoiceAndAwait()` captured `stopAndAwaitRelease()`'s result
*before* calling `shutdown()`, so an initial `TimedOut` survived unchanged even after `shutdown()`'s
own subsequent wait had gone on to prove that exact same release complete —
`SessionCoordinator.runEffect`'s `ENDING` handling reads that stale value and leaves
`RideForegroundService` running forever over a release that had, by then, already finished. Fixed
by having `releaseVoiceAndAwait()` promote an initial `TimedOut` to `Released` once `shutdown()`
returns, reasoned from the fact that `shutdown()` is always this controller's *first* call (`voice`
is nulled before it runs, so `releaseVoice()`'s own fire-and-forget `shutdown()` call can never reach
the same instance) and therefore never the idempotent no-op path — its wait is genuine, and its
return proves the release complete. `Released`/`AlreadyReleased` are returned unchanged; only a
captured `TimedOut` is re-examined. New coverage: `SessionCoordinatorEndingEffectTest`'s
`shutdown after a release timeout still lets the same stalled release finish` gained the missing
assertion — the foreground service is now proven to eventually stop, exactly once, once the same
stalled release is proven complete — while `an audio release timeout does not stop the foreground
service` (a release that never completes at all) is kept and documented as the deliberately distinct
case that must never stop the service. Confirmed against the pre-fix code first: with the promotion
removed, the new assertion times out. iOS has no equivalent captured-then-stale-result path (no
`stopAndAwaitRelease`/`StopReleaseResult` construct at all) — inspected, no code changed.

| ID | Procedure | Pass condition | Phase |
|---|---|---|---|
| AF-01 | START RIDE from a resumed Activity with all permissions granted, intercom enabled | Service starts with types `mediaPlayback\|microphone`; capture opens; no exception | 1/6 |
| AF-02 | START RIDE with intercom disabled (or Mode E) | Service starts with `mediaPlayback` **only**; microphone never opened — asserted, not assumed | 6 |
| AF-03 | `RECORD_AUDIO` denied, then START RIDE | Ride starts music-only; amber "intercom unavailable"; **music plays** (FR-025); no crash; no mic FGS type requested | 6 |
| AF-04 | Attempt to start the ride from a background entry point (debug-only broadcast receiver) | Refused with a clear message; `ForegroundServiceStartNotAllowedException` caught and logged as a state-machine event; **no silent retry** | 6 |
| AF-05 | Start the ride, then lock the screen for 30 min | Session, playback and capture continue; `reconnect_count` unchanged; notification still present | 2/6 |
| AF-06 | `POST_NOTIFICATIONS` denied, then START RIDE | Session runs; documented loss of the lock-screen control surface — since Phase 9A.5 the intercom notification is not shown at all, while the music media notification (session-exempt) still is (ADR-022 Amendment A1); no crash | 6 |
| AF-07 | Swipe the task from Recents mid-ride | `onTaskRemoved` → `ENDING`: audio released, sockets closed, **no orphaned foreground service** | 6 |
| AF-08 | Kill the app process mid-ride | Service does not restart in the background (`START_NOT_STICKY`); on relaunch, state is restored and the ride must be started explicitly again | 6 |
| AF-09 | Enable the intercom while the app is backgrounded | Not attempted; UI instructs the user to bring RideLink to the front. **No background microphone-FGS start, ever** | 6 |
| AF-10 | Inspect the merged manifest | `RECORD_AUDIO`, `INTERNET`, `POST_NOTIFICATIONS`, `BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `FOREGROUND_SERVICE_MICROPHONE` present; nothing beyond what §6.4 lists | 1 |

### 4.2 iOS audio-session and route tests

**Phase 2b split these the same way.** The route-transition sequence, `shouldResume`, a
media-services reset and a stale-generation callback are all `AudioSessionLifecycle`'s and are
exhausted on both platforms at L1 (§3.1b) — which is why they had to move: `AVAudioSession` does not
exist on macOS, so a decision left inside it is a decision nothing can test. What each row below
still tests is whether **`AVAudioSession` itself** behaves as the reducer assumes: that
`setCategory`/`setActive` produce a `.categoryChange` route notification, that the duplex
configuration actually yields a duplex route, and how long the switch takes. **All of it is pending**
— `IosVoiceAudioSession` has never executed on a device (docs/STATUS.md §4 problem 23).

IA-03's *instrumentation* now exists and is unit-tested (`RouteTransitionTracker`, monotonic
microseconds, surfaced as `lastTransitionDurationUs` and rendered on the intercom card). The
**number** it would record has never been measured, and ARCHITECTURE §6.2's "roughly 0.5–2 s" remains
an expectation from documentation, not a result.

The eleventh session's hardening pass (ADR-021 Amendment A1, findings A–E) fixed real bugs in
`IosVoiceAudioSession`'s notification path: a box that silently stopped delivering after the first End
Intercom (fixed by creating one per `open()`), a generation stamped at the wrong time (fixed by
capturing it at the `NotificationCenter` callback boundary), a documented-but-not-real drain priority
(fixed with explicit priority polling), observers registered after the request they confirm (fixed by
reordering), and a transition timeout that was dead code (fixed by self-scheduling it per transition).
All five are code fixes proven at the `AudioSessionSignalBox`/pure-reducer level, which is everything
`swift test` can reach on macOS; whether `AVAudioSession` itself actually behaves as the reducer now
correctly assumes is unchanged and still pending — same gate, narrower unknown.

| ID | Procedure | Pass condition | Phase |
|---|---|---|---|
| IA-01 | Configure the music-only session (`.playback`) | Route is media-quality stereo; `AUDIO_STATE` reports `media_stereo` / `media_quality: "full"` | 2 |
| IA-02 | Switch to the intercom session (`.playAndRecord`, `.voiceChat`, `[.allowBluetoothHFP, .allowBluetoothA2DP, .mixWithOthers]`) through the sole process-global audio-session owner | Duplex route activates; `AUDIO_STATE` reports a duplex profile for **both** input and output and `media_quality: "reduced"` — never independent media output plus duplex input | 2 |
| IA-03 | Media-quality → duplex transition, timed | `route_state: "transitioning"` emitted at the start and `"stable"` at the end; measured duration recorded in `docs/test-results/`; the drift ladder is suspended for the duration | 2/6 |
| IA-04 | Duplex → media-quality transition (intercom off) | Route returns to media-quality stereo; `AUDIO_STATE` updated with an incremented `revision` | 6 |
| IA-05 | Disconnect the Bluetooth device mid-session, then reconnect | `routeChangeNotification` handled for both `oldDeviceUnavailable` and `newDeviceAvailable`; route recovers; no crash; `AUDIO_STATE` tracks each step | 6 |
| IA-06 | Inbound phone call during a session | `interruptionNotification` began/ended handled, `.shouldResume` honoured; session restored | 6 |
| IA-07 | Force `mediaServicesWereResetNotification` | Engine graph rebuilt and session re-activated from scratch; playback resumes; asserted, not assumed | 6 |
| IA-08 | Wired headset attached mid-session | `endpoint_class: "wired"`, `duplex_wide_stereo`, `media_quality: "full"` — the model must express this without a Bluetooth-specific special case | 6 |
| IA-09 | No audio device attached | `endpoint_class: "builtin_speaker"`, profile `builtin` | 6 |

### 4.3 Phase 3 local music — what is proven, and what is not

Unlike 4.1/4.2, most of Phase 3's L3 row is **already proven**, on both platforms, without a device —
because none of GRDB, `AVAudioEngine`/`AVAudioPlayerNode`, `ImageIO`/`AVFoundation`'s asset/metadata
loading, or `CryptoKit` is iOS-only, and Android's Room/Media3 stack ran on the real, already-provisioned
`RideLink_API36` emulator this session (not merely compiled).

**Proven, both platforms, against the same `test-media/synthetic/` fixtures**: real file hashing
(`ContentHashing`/`ContentHashing`, cross-checked against `MANIFEST.json`'s independently-recorded
SHA-256 — the two platforms hash identical bytes to identical hex, not just internally consistently);
real metadata/artwork extraction (title/artist/album, Unicode round-tripping through the real
platform decoder, embedded-artwork extraction and bounded re-encode, a genuinely corrupt file
classified `CORRUPT` rather than crashing, an unsupported extension classified `UNSUPPORTED` without
being opened); real database upsert/dedup/search (byte-identical duplicates collapse to one row,
identical-metadata-different-bytes does not, FTS matching is case-insensitive); real player load/
play/pause/seek/stop/end-of-track against a real audio file, including a real missing-file failure
and a real undecodable-content failure. `docs/STATUS.md` §2q has the full account, including the
Android real-emulator walkthrough (push a fixture, real document picker, import, browse, play) and
the five real bugs it and the iOS build surfaced.

**Not proven by any of the above, and still pending a real device**:

| ID | Procedure | Pass condition | Phase |
|---|---|---|---|
| L-01 | Import a realistic personal library (1 000+ real tracks, real formats, real tag variety) on a real phone | Import completes without OOM or ANR/watchdog kill; search stays responsive; artwork cache stays within a sane bound | 3 |
| L-02 | iOS: pick a folder/files via the real `UIDocumentPickerViewController` on a device | Security-scoped access granted, copy into Application Support succeeds, indexing proceeds — this session could not exercise this interactively (no window server for `Simulator.app` in this sandbox) even though the underlying `LibraryIndexer.importFiles`/`importFolder` logic is real-execution-tested | 3 |
| L-03 | Android: real document-picker + real MediaStore scan on a device other than the one already used this session | Confirms this session's single-emulator walkthrough generalizes, not an artifact of one AVD's MediaStore state | 3 |
| L-04 | Play a track through to a real Bluetooth helmet/TWS output | Real output routing works when music is the only active audio, no `AVAudioSession`/`AudioManager` focus contention (none is simulated by any test here — see `docs/STATUS.md` §2q's audio-focus gap) | 3 |
| L-05 | Background/foreground the app during playback on a real device | Playback survives (or degrades exactly as documented) across a real backgrounding cycle — `MusicCoordinator`'s lifecycle has never run outside its own process's foreground | 3 |

No latency, throughput or storage-pressure number exists for either indexer or player. **A-01**
(intercom + music coexistence on real hardware) is unchanged — Phase 3 built the player and library
that A-01 will eventually exercise, but implemented none of the ducking/focus-arbitration behaviour
A-01 tests, by design (Phase 6's job).

---

### 4.3a Phase 9A.5 — release UX, large-library reliability and the ride notifications

Phase 9A on the OnePlus Nord 5 found problems 112–116 (STATUS §4). What software now proves, and
what only the phone can:

| Problem | Software regression | Where it runs | Fails without the fix |
|---|---|---|---|
| 114 (library ANR) | `LibraryLazyCompositionTest` renders the real `LibraryContent` with 5,000 tracks and asserts ≤ 60 row nodes after cold render, clearing search, a sort change and scrolling to the end (12–13 observed) | API 36 emulator | Yes — the eager `Column` shape exhausted the emulator heap composing |
| 114 / §6 (sort cost) | `LibraryRepositorySortTest`: total, deterministic order; runs on the sort dispatcher; 5,000-row sort timed (~1 ms JVM) | JVM | — (measurement, not a gate) |
| 115 (scoped reconciliation) | `ScopedReconciliationTest` (cases A–D, MediaStore scope, fail-safe kind); `LibraryIndexerTest` cases A–D, recording skip and progress through the real SAF walk and Room; `SchemaMigrationTest` 2 → 3 and 1 → 3 (case E) | JVM + emulator | Yes — cases A, B and C fail with the scope removed |
| Play from the queue (§11) | `LocalQueueTest` / `LocalQueueTests` (both platforms), `TransportAvailabilityTest`, `MusicCoordinatorQueuePlayTest` (real coordinator, Room, recording player) | JVM, SwiftPM, emulator | Yes — three `LocalQueueTest` cases |
| 112 (notification copy) | `RideNotificationPlanTest` (all 32 input combinations); `RideNotificationMetadataTest` asserts no intercom notification and no intercom/microphone wording during music-only playback | JVM + emulator | — |
| 113 (intercom controls) | `IntercomNotificationSurfaceTest`: the real service in intercom, muted, and intercom + music states; the intercom notification is plain (not `MediaStyle`), public, and carries Mute/Unmute and End intercom. **No microphone is opened** | Emulator | Yes — re-attaching the media session style fails it |
| 120 (local edits during sync, review) | `LocalQueueEditOwnershipTest` (JVM, real coordinator + adapter, local → synchronised → local), A14 test lock assertions, `MusicCoordinatorQueuePlayTest` (emulator: refused select/clear/remove/move/add/play-now change nothing and reach no player), `LocalQueueReadOnlyUiTest` (emulator), iOS `SyncPlaybackTransportOwnershipTests` (4 cases). **Round 2 (A15 round 2):** `LocalPlaybackEffectsLifetimeTest[s]` (mirrored; effects parked at real suspension points: select/remove-current before `Load`, clear/last-entry before `Stop`, `Load`→`Play` split, ABA local A→sync B→local C, normal local behaviour, pre-activation `Pause`, iOS pre-activation resume activates no audio session), real-owner lifetime cases in `LocalQueueEditOwnershipTest`, the A14 tests and the iOS ownership suite (6 cases), `MusicCoordinatorLocalEffectLifetimeTest` (emulator, real `MusicCoordinator`) **Round 3 (A15 round 3):** mirrored `R3-*` cases in `LocalPlaybackEffectsLifetimeTest[s]` (Clear after a parked select, Select B after a parked select, Pause with the select parked before and inside `Load`, ABA with newer work, add/move/remove and seek during a parked select), and two real-coordinator cases in `MusicCoordinatorLocalEffectLifetimeTest` (emulator) **Round 4 (A15 round 4):** mirrored `R4-*` (Clear then Pause; Clear then empty-queue Play; Select A parked then Play, and Pause-then-Play; Clear then a new selection before and after the `Stop` ran), three real-`MusicCoordinator` emulator cases, `LocalQueueTest[s]` (empty-queue Play does nothing) and `TransportAvailabilityTest` | JVM, emulator, SwiftPM | Yes — ignoring the gate, dropping any effect proof, freezing the lifetime, disabling the sequence checks, or removing any round-4 guard fails both platforms |
| 121 (visible-UI start after a suspension, review) | `VisibleMusicStartTest` (JVM): the Activity stops during the repository or cache lookup, or synchronised mode takes transport during one → no foreground-service start and no play; still visible → start then play; refused start → recorded, no play; not visible at the press → nothing looked up | JVM | Yes — removing the re-check fails 4 of 7 |
| 116 (stale metadata) | `RideNotificationMetadataTest`: three real track changes through the real service, ExoPlayer and `MediaSession`; the media notification is re-posted with each track's title | Emulator | Yes — the notification keeps the first title |

New physical rows (Android, OnePlus Nord 5, the reviewed and merged build only):

| ID | Procedure | Pass condition | Needs |
|---|---|---|---|
| L-06 | Cold launch with ~3,460 tracks imported; open Library; touch immediately; search, clear the search, rapid scroll, change each sort | No ANR, no frozen frame of seconds; home appears promptly; clearing search is immediate | Phone |
| L-07 | Import folder A, then folder B, then a single file; delete one file from A; re-import A | Only that file shows "File not found"; B's tracks and the single file stay playable | Phone |
| L-08 | Import a whole `Music` folder that contains a call-recordings subfolder | The summary names the folder, the track count, "subfolders included" and the recordings folder; the choice to leave it out is honoured; progress shows real counts and the import can be cancelled | Phone |
| Q-01 | Queue three tracks (one twice) without pressing Next; press Play; open Up Next; reorder, remove one copy of the duplicate, clear | Play starts the first queued track; exactly the chosen copy is removed; clear asks first and stops playback | Phone |
| Q-02 | During a synchronised ride open Up Next and the library | Read-only: no row plays, no add/remove/move/clear; tapping does nothing on either phone; after Play on this phone only or End Ride the controls return | Phone + peer — **PENDING — AUTHENTICATED PEER UNAVAILABLE** |
| N-01 | Music only, shade and lock screen | Track title/artist and transport only; no "intercom" or "microphone" wording; no Mute / End intercom | Phone |
| N-02 | Three consecutive track changes, checking the lock-screen card and the shade each time | Title, artist, artwork and duration match the playing track every time | Phone |
| N-03 | Live intercom (authenticated peer): shade and lock screen | A separate "Intercom on" notification with Mute/Unmute and End intercom, both working; with music too, the media card is still present | Phone + peer — **PENDING — AUTHENTICATED PEER UNAVAILABLE** |
| N-04 | `POST_NOTIFICATIONS` denied, then start the intercom (peer) | Intercom runs; no intercom notification is shown (ADR-022 A1 consequence); the system still lists the foreground service | Phone + peer |

**Earlier 10 October 2026 physical result on merged `4104e81`, OnePlus Nord 5 (before final continuation):** L-07 PASS;
L-08 PASS for the disposable-fixture acceptance checks (cancellation observed during Checking,
not after partial indexing writes). L-06 BLOCKED; Q-01, N-01, N-02 and lifecycle remain
MANUAL REQUIRED with passing subchecks and explicit gaps. See
[PHASE9A5_ANDROID_PHYSICAL.md](PHASE9A5_ANDROID_PHYSICAL.md). The earlier software regressions
above and historical Phase 9A results do not close those gaps.

Final manual continuation: the user confirms normal-library functional use and explicitly waives
the original ~3,460-track L-06 scale criterion for this Phase 9A.5 qualification. The criterion above
was not executed; performance at that scale remains unverified. Personal call recordings are not
part of the intended music collection and must not be imported to satisfy the count. This waiver
did not itself close Q-01, N-01/N-02 or lifecycle checks. In the subsequent continuation, user
observations completed N-01 and the three-actual-track lock-screen portion of N-02, audible
Pause/Resume and background/unlock state consistency. Fresh Quick Settings title/artist/controls
matched all three tracks; compact-card duration/progress is NOT AVAILABLE. Q-01A physical stop
and removal passed with no Pause control available after Clear; app receipt of the later media
Pause is not proven. Q-01B remains physically INCONCLUSIVE despite existing deterministic software
regression PASS. The user confirmed final Clear/no-restart audio and delegated submission judgment;
the evidence is READY FOR INDEPENDENT REVIEW WITH EXPLICIT LIMITATIONS, retaining physical Q-01B
INCONCLUSIVE and unverified load/Play overlap. No unconditional physical qualification PASS.
See the physical report and its separate final continuation evidence; original criteria and prior
physical/software results remain retained.

### 4.4 Phase 5 scheduled playback and drift — what the laptop now proves, and what it cannot

Added by the thirty-fifth session (`docs/STATUS.md` §2al.3, closing §4 problem 41). STATUS previously
recorded the iOS half as needing a simulator. **It does not**: `AVAudioEngine`, `AVAudioPlayerNode`
and `AVAudioUnitVarispeed` are all available on macOS, which is why `AVAudioEnginePlayer` carries no
`#if os(iOS)` gate. `Phase5RealPlayerTests` therefore runs in CI on every push, against the
**production** player and the **production** `MonotonicDeadlineSleeper` — not a fake.

**Proven, on the laptop/CI, against `test-media/synthetic/normal.m4a`:**

| # | Claim | How it is measured |
|---|---|---|
| 1 | A future scheduled start does not fire early | An observation taken part-way through the wait, not the absence of a state never looked for |
| 2 | A start **never wakes before** its deadline | Asserted strictly, per sample — this is `MonotonicDeadlineSleeper`'s own loop condition and holds on any machine |
| 3 | An overdue deadline returns at once | Elapsed < 20 ms for a deadline 1 s in the past |
| 4 | ±0.002 reaches the real varispeed node | Reported rate equals the requested rate |
| 5 | The node is genuinely in the signal path | Wall-clock play-out of the 0.509 s fixture: **0.574 s / 0.308 s / 1.076 s** at rate 1.0 / 2.0 / 0.5 — and **0.597 / 0.314 / 1.092 s** on the CI runner, i.e. within 4 %, unlike the wake error's ~20× spread. Resampling is the code's property; scheduling stall is the host's |
| 6 | Correction ends at exactly 1.0 | Exact equality, not an epsilon (ADR-004, brief §38) |
| 7 | A hard seek lands, and `load -> seek -> start` plays the **seeked content** | Three independent observations, because the position alone is not enough — see the correction note below |
| 8 | `stop` leaves the engine reusable, and repeated cycles do not wedge it | 8 load/seek/play/stop cycles |
| 9 | A seek **past the end** clamps and reports end-of-media, never `playing` over zero frames | State read directly after the `play` returns |
| 10 | A **negative** seek clamps to the start and still plays out | Full play-out to the real completion callback |

**How late a wake is, is a property of the host, not of RideLink.** Measured: **5.4 ms** single and
**0.2–5.0 ms** over ten arms on the development laptop, and over 20 consecutive runs of the whole
suite **0.093–4.453 ms** single and **0.079–4.702 ms** across 200 repeated arms, never negative
(Android emulator: 1.4–3.1 ms), against
**5.8–130.0 ms** for the same code on a shared GitHub `macos-26` runner (81.0 ms for the single arm).
Every one of those was *after* the deadline; none was early. An initial 50 ms assertion
failed in CI, and it was catching the runner. The suite therefore asserts the portable claim strictly
and keeps only a loose structural bound on magnitude, reporting the actual numbers every run. **Do not
tighten that bound to make a figure look better — it would test somebody else's machine.**

**Measurement note, kept because it nearly produced a false finding.** Claim 5 measures time to the
real segment-completion callback, **never `positionMs`**: `positionMs` derives from
`playerTime(forNodeTime:)`, the player node's own output timeline, which is not a reliable witness to
what a downstream unit does with those frames. A first attempt measured `positionMs` over a fixed
600 ms window — longer than the 509 ms fixture — so both runs had simply ended, and the result read as
"varispeed does nothing".

**Correction to claim 7, and it is the sharper version of the same lesson** (thirty-sixth session,
`docs/STATUS.md` §2am.4, §4 problem 58). The original claim-7 test seeked to **1 500 ms** in a fixture
that is **509 ms** long. `AVAudioEnginePlayer.scheduleFromCurrentOffset` therefore computed
`remaining == 0` and scheduled **nothing**, `playCommand` published `playing: true` anyway, and the
assertion `playing && positionMs >= 1_500` matched that very state. **It passed in 38 ms, for half a
second of audio that was never decoded** — and it was hiding a production defect, not merely proving
nothing: `positionMs` exceeded `durationMs`, no segment meant no completion callback, and
`PlayerState.ended` (which requires `!playing`) could never become true, so a queue owner would wait
forever for a track end. Fixed in production by clamping the seek into the loaded file and reporting
end-of-media when there is nothing left to schedule, which is what `ExoPlayer.seekTo` +
`STATE_ENDED` already gave Android.

The replacement seeks **inside** the fixture — 150 ms, chosen so the ~359 ms remaining comfortably
outlasts the player's own 250 ms position tick — and proves frames actually moved three ways: the
position advances **past** the seek point while still playing, the segment reaches its real
`.dataPlayedBack` completion, and the wall-clock time to that completion matches the audio that was
left. Measured over 20 consecutive runs: **0.414–0.440 s** for the 359 ms remaining, against
**0.580–0.591 s** for the whole track.

**And that figure is portable, which is the point.** The same run on the shared GitHub `macos-26`
runner measured **0.430 s** — inside the laptop's own spread — while the *wake error* in the very same
run measured **3.1–127.8 ms** against the laptop's 0.079–4.702 ms, roughly 27× worse. Play-out time is
a property of the decode/render path, i.e. of this code; scheduling stall is a property of the host.
That is the same split claim 5 already relies on, now measured for claim 7 as well, and it is why
claim 7's timing assertions are bounded relative to the fixture's own duration rather than by an
absolute millisecond figure. Claims 9 and 10 pin the contracts at both ends; the negative
one is not cosmetic, because a negative `startingFrame` reaching `AVAudioPlayerNode.scheduleSegment`
**aborts the process** (observed, signal 6, against the pre-fix player).

**The general rule this earns a place for: a fixture-relative assertion must be derived from the
fixture.** Claim 7's seek point now comes from the duration the decoder itself reported, and the test
asserts up front that the fixture is long enough for it.

**Not proven by any of the above.** There is no second device, no Bluetooth hop and no speaker in any
of it. Every figure is a *software* figure in the same sense `SyncPlaybackDiagnostics.lastScheduleErrorUs`
is. **§5.2's S-01…S-12 remain the only thing that can produce an alignment figure**, and the <100 ms
product target and <50 ms stretch target must still not be described as approached.

---

## 5. L4 — Two-device integration (the two real phones)

Wi-Fi only, no Bluetooth audio yet. This is where most cross-platform defects will surface.

| ID | Procedure | Pass condition | Phase |
|---|---|---|---|
| I-01 | Both apps open on the same Wi-Fi → observe discovery | each sees the other within 5 s | 1 |
| I-02 | Tap peer → compare the 6-digit codes on both screens | codes **identical** and **exactly six digits**; both confirm; session reaches `CONNECTED` | 1 |
| I-03 | Kill and reopen both apps | reconnects silently, **no code prompt** | 1 |
| I-04 | Edit one device's stored pin to a wrong SPKI value, reconnect | refused with `pin_mismatch`, surfaced as a security warning, **no auto re-pair** | 1 |
| I-05 | Aeroplane-mode one phone 10 s, restore | `RECONNECTING` → returns to the state it left; `reconnect_count` = 1. **Repeat once in the same process** after a reconnect the peer completed: the second loss must get a full ladder, not an immediate `DISCONNECTED` (problem 125; procedure at the top of this file) | 1 |
| I-06 | Aeroplane-mode 3 min | `DISCONNECTED`; recovers on the **Retry** button, which re-enters `DISCOVERING` and finds the peer again. **Runnable for the first time as of ADR-026** — before it, `RetryRequested` had no emitter and the only recovery was a force-quit. Still pending: it is a two-device row | 1 |
| I-26 | End a ride deliberately (**End Session** on one phone), then start a second ride from the same app process, on both phones, without relaunching | `ENDING -> IDLE` completes on its own; a second discovery session advertises and browses again on real `NsdManager`/`NWBrowser`; a second TLS session reaches `CONNECTED`; the shared catalogue and synchronised playback both still work in it (the §4 problem 54 half); the peer adopts the new `revision_epoch` at `revision` 1. **The real-device gate for ADR-026** | 1 |
| I-07 | Repeat I-01…I-03 on an Android hotspot, then an iPhone hotspot | all three topologies work, or the failure is documented with a reason | 1 |
| I-08 | Observe clock sync for 5 min | offset stddev < 5 ms; no step > 30 ms | 1 |
| I-09 | Both phones tap *play* within ~100 ms | exactly one track plays; both agree; no double-skip | 5 |
| I-10 | Transfer a 40 MB track while issuing `PAUSE` | `PAUSE` applies within 200 ms — proves the bulk plane does not block control | 4 |
| I-11 | Transfer with a deliberately corrupted chunk | rejected; nothing promoted; clear error | 4 |
| I-12 | Play the same track on both, measure drift for 30 min | steady-state < 25 ms; **never** > 150 ms | 5 |
| I-13 | Voice session up, then break Wi-Fi | music continues (FR-025); voice recovers on reconnect | 6 |
| I-14 | Wrong protocol version (test build) | clean `version_mismatch`, no crash | 1 |
| **I-15** | **Simultaneous connect, trusted peers:** both phones tap connect within ~50 ms (or both restart Wi-Fi together) | **exactly one** control connection survives; `HELLO` processed once; one `session_id`; no reconnect loop; `reconnect_count` **not** incremented by the discarded socket; both agree on the leader | 1 |
| **I-16** | **Simultaneous connect, first-time pairing:** unpair both, then have both users tap the other's peer entry at the same moment | **exactly one SAS code shown, on one connection**; pairing completes once; one trusted-peer record per side | 1 |
| **I-17** | **Repeated simultaneous reconnect:** toggle Wi-Fi on the AP 10 times so both peers always retry together | converges to one connection every time; no session ever splits; no monotonic growth in connection count or error log volume | 1 |
| **I-18** | Third connection attempt against an established session (debug build opens an extra socket) | rejected with `session_already_active`; live session unaffected — no state change, no audio glitch | 1 |
| **I-19** | Regenerate one device's identity **certificate** around the same keypair, reconnect | connects silently; **no SAS prompt**; log shows a certificate re-issue with unchanged SPKI | 1 |
| **I-20** | Regenerate one device's identity **keypair**, reconnect | refused with `pin_mismatch`; security warning; recovery only via explicit forget-and-re-pair with a fresh SAS | 1 |
| **I-21** | Set one device's clock far forward so its certificate is outside its validity window | `certificate_invalid`, **not** `pin_mismatch`; message points at the clock, not at an attack | 1 |
| **I-22** | Capture mDNS traffic with an independent tool (`dns-sd -B`, Wireshark) while both apps advertise | TXT records contain only `{v, dh, plat}`; **no value matches `peer_id`, `identity_spki_sha256` or any 6-hex prefix**; `dh` observed to change across advertising sessions | 1 |
| **I-23** | Sync a real 1 000+ track manifest between the phones | completes; multiple `MANIFEST_PAGE` frames observed; every frame < 256 KiB; digest validates; catalogue counts match on both sides | 4 |
| **I-24** | Kill the sender mid-manifest (after ~half the pages) | receiver keeps its **previous** catalogue and reports not-synchronised; retry after reconnect succeeds; no partial catalogue ever displayed | 4 |
| **I-25** | Open the intercom on one phone while both are playing music | peer's `AUDIO_STATE` shows the duplex profile for output as well as input and `media_quality: "reduced"`; the diagnostics screen shows it; drift ladder suspended during the transition | 6 |

### 5.2 Phase 5 synchronized playback — the two-device gate (S-01…S-12)

All **pending**. None of these can be simulated, and none may be marked passed from a laptop run.
The two phones are the OnePlus Nord 5 and the iPhone 17 Pro Max, on one real Wi-Fi or phone-hotspot
topology, with the same verified track present on both.

| ID | Procedure | Recorded result |
|---|---|---|
| S-01 | Pair, reach `CONNECTED`, wait for both diagnostics screens to show `clock ready`. Tap **Play synced** on the **leader**. Both phones start | pending |
| S-02 | Same, started from the **follower**: its intent must reach the leader, which stamps and broadcasts. Exactly one `command_seq` is allocated, and both screens show the same `last command_seq` | pending |
| S-03 | **PLAY alignment**, measured: record both phones' output on one stereo recorder and cross-correlate the channels. **Record the number.** This is the first real alignment figure this project will have | pending |
| S-04 | **PAUSE alignment** and **RESUME alignment**, measured the same way | pending |
| S-05 | **SEEK alignment**, measured the same way | pending |
| S-06 | **NEXT** and **PREVIOUS** from each phone in turn: both switch to the same track, and neither double-skips | pending |
| S-07 | Both users press different controls within ~100 ms (a pause and a seek). Exactly two commands appear, with consecutive `command_seq`, and both phones end in the same state | pending |
| S-08 | Queue replication: add from each phone, remove from the other, move an item. Both screens show the identical queue and the identical `queue_revision` throughout | pending |
| S-09 | **Drift over 30 minutes** with the same track playing. Both apps log `POSITION_REPORT` pairs; `tools/` computes the series and emits min/median/p95/max. Acceptance is read off the p95 (see I-12) | pending |
| S-10 | Force a route transition mid-playback (connect/disconnect a Bluetooth endpoint). The drift ladder is suspended on both, the hard-seek count does not advance, and correction resumes when the route settles | pending |
| S-11 | Screen locked on both phones for 10 minutes of synchronised playback. Playback and correction continue; the lock-screen controls still drive the leader-ordered path (a lock-screen pause pauses **both** phones) | pending |
| S-12 | Break Wi-Fi for ~10 s mid-playback. **Both phones keep playing** (ADR-004/FR-025), sync suspends, the rate is back to exactly 1.0, and no stale command applies after the link returns | pending |

**Problem 131 (20 October 2026): the app's own drift figure is not an alignment figure.** On two
Android phones, both read about −0.5 s against the timeline while one microphone measured them
≤ 2 ms apart ([analysis](test-results/phase9ba-problem131-sync-drift-20261020.md)). S-03/S-04/S-05/S-09
must be read off the acoustic cross-check, never off `local drift`/`peer drift` alone. That still
holds after the fix: `local drift` stays an honest reading against the timeline, and a common-mode
lag still shows in it.

**The problem-131 retest** (after ADR-004 Amendment A1, 22 October 2026, which is **software only**
and has not been installed on a phone) requires:
- **Recordings:** one of more than 60 s after each PLAY, RESUME and auto-advance, on speakers. Pass:
  **no** audible seek, **no** `SYNC_FAILED`, and the acoustic inter-phone offset stays within the
  ≤ 2 ms measured before. The fix's claim is that a common-mode lag is no longer chased.
- **Diagnostics, per phone, with monotonic sample times:** `local drift`, `peer drift`,
  `sync error`, `restart compensation`, `hard seeks`, `sync state`, `last correction`.
  - The leader's `sync error` must read `—`.
  - The follower's must stay inside ±25 ms in the common-mode case.
- **One phone on Bluetooth, the other on speaker** (the differential case the fix must not hide):
  - the follower's `sync error` shows the differential;
  - at most two hard seeks follow, then `restart compensation` holds a value and the error stays
    inside ±25 ms;
  - the acoustic offset converges;
  - record the Bluetooth path's latency as `restart compensation` reports it, and record the
    acoustic offset itself.
- **Each phone's restart latency** (start or seek to the first position advance), recorded on
  speaker **and** over Bluetooth, to check `restart compensation` against.
- **Music-only route change (STATUS problem 138, an open qualification gap):** with the intercom
  **off**, start synchronised music on speaker, let the follower learn a non-zero
  `restart compensation`, then connect a Bluetooth headset to that phone mid-track.
  - Record whether `restart compensation` returns to 0. Today it is expected **not** to, which is the
    gap.
  - Record how many hard seeks follow, whether `SYNC_FAILED` appears, and the acoustic offset.
  - The fix's claim is only that this costs at most one mis-aimed seek, which is then relearned, or
    an honest failure. This row is what measures it.

**Targets** (REQUIREMENTS §7, ADR-008): hard acceptance ≤150 ms, product target <100 ms, stretch
<50 ms. **None of the three may be claimed until S-03 exists as a recorded number.** Every figure the
laptop suites produce is *software scheduling* — the local two-peer integration test measures 47 us
of mapped session start error in one process over loopback, which says nothing about a decoder, a
mixer, a speaker or two Bluetooth hops.

**Drift measurement method (I-12)** — needed because ear-judgement is not a measurement:
both apps log `POSITION_REPORT` pairs with session timestamps; a script in `tools/` computes
the drift series and emits min/median/p95/max. Acceptance is read off the p95. *Independent
cross-check:* record both phones' output on one stereo recorder and cross-correlate the
channels — this validates the app's own numbers rather than trusting them.

**Simultaneous-connect method (I-15…I-17)** — a human cannot reliably tap two phones within
50 ms. Use either: (a) a debug-build "connect at session-clock T" trigger armed on both phones,
or (b) cycle the AP's radio so both peers lose the link at the same instant and retry together.
Method (b) is preferred because it is the real-world case. Record the number of trials and the
number of trials that converged; the pass condition is **all of them**.

---

### 5.1 Phase 2a voice — the two-device gate (V-01…V-11)

All **pending**. None of these can be simulated, and none may be marked passed from a laptop run.

| ID | Procedure | Recorded result |
|---|---|---|
| V-01 | Pair the two phones, reach `CONNECTED`, tap Start Voice on the **rider** (whichever is the leader). Voice reaches `active` on both | pending |
| V-02 | Same, started from the **pillion** (the follower): its intent must reach the leader, which then offers. Exactly one offer, one answer | pending |
| V-03 | Both users tap Start Voice within ~1 s. Exactly **one** `voice_session_id` appears on both diagnostics screens; no second negotiation | pending |
| V-04 | With voice active, check the diagnostics card on both: selected candidate type is `host` on both, and `unexpectedCandidateTypeSeen` is false. **This is the on-device check that PROTOCOL §7.6 held on a real Wi-Fi radio** | pending |
| V-05 | Mute on one phone; the other's diagnostics show `mic_muted` for the peer, and the muted side is inaudible. Unmute restores it | pending |
| V-06 | End Voice on one side; both return to `idle`, capture is released on the side that ended | pending |
| V-07 | Kill Wi-Fi for ~10 s mid-call. Media drops, the control ladder reconnects, voice is rebuilt with a **new** `voice_session_id`, and the capture device was **not** reopened (no audible route change on the Bluetooth endpoint) | pending |
| V-08 | Lock the screen with voice active. Voice continues. Unlock; still active. **Android's foreground-service and iOS's background-audio behaviour are both unverified until this passes** | pending |
| V-09 | Deny `RECORD_AUDIO` on Android. The ride continues, the diagnostics show `mic: unavailable`, and nothing crashes (FR-025) | pending |
| V-10 | Android hotspot, then iPhone hotspot, then a common Wi-Fi AP. Voice comes up on each topology, or the failure is recorded with which topology and why | pending |
| V-11 | Measure end-to-end mouth-to-ear latency on the real chain. **Record the number; do not report the <200 ms target as met until this exists** | pending |

## 6. L5 — Audio hardware (full four-device chain)

Requires the helmet unit and the pillion TWS. Phase 0 covered the feasibility question; these
are regression checks on the built app.

| ID | Procedure | Pass condition | Phase |
|---|---|---|---|
| A-01 | Music to helmet unit; music to TWS | stable, no dropouts, 10 min | 2 |
| A-02 | Two-way voice, stationary, 10 min | intelligible both ways, no runaway echo | 2 |
| A-03 | Mic active while music plays; record the observed profile and sample rate on **both** endpoints | behaviour recorded; `AUDIO_STATE` matches what was measured; `profile_coupling` and `confidence` updated to `measured` in the route layer; a usable mode identified | 6 |
| A-04 | Lock both screens; continue A-02 for 30 min | session survives; audio continues | 2 |
| A-05 | Disconnect and reconnect the helmet unit mid-session | route recovers; no crash; state consistent; `AUDIO_STATE` tracks each step | 6 |
| A-06 | Inbound phone call during a session | interruption handled; session restored after the call | 6 |
| A-07 | Deny microphone permission, then start | clear message; **music still works** (FR-025) | 6 |
| A-08 | Ducking on/off with speech | smooth 150–250 ms ramp, no step or click | 6 |
| A-09 | Voice latency measurement | measured and recorded; target < 200 ms | 2 |
| **A-10** | PTT pressed 50 times over 10 minutes with music playing | **no profile switch per press** — the capture device stays open (ARCHITECTURE §6.3); music quality is constant across all 50 presses; measured, not judged | 6 |
| **A-11** | Turn the intercom off mid-ride, then on again | one deliberate, announced route change each way; measured duration recorded; music resumes at full quality when off | 6 |

**Voice latency method (A-09):** play a sharp click into the rider mic; record the pillion
earbud output and the source on one recorder; measure the offset by cross-correlation. Report
the end-to-end figure *including* both Bluetooth hops, since that is what the humans hear.
Record it in `docs/test-results/` — one row per run, with app version and hardware.

**Profile-stability method (A-10):** record the helmet unit's output continuously for the full
10 minutes on an external recorder. A profile switch is audible as a level and bandwidth
discontinuity; measure the spectral centroid over time and assert it has no steps. This is the
regression test for the product's single largest risk, so it gets a measurement rather than an
opinion.

---

### 6.1 Phase 2a voice — the audio-hardware gate (A-12…A-15)

All **pending**, and all of them are the product's highest risk (ARCHITECTURE §6.5, ADR-016).

| ID | Procedure | Recorded result |
|---|---|---|
| A-12 | Helmet Bluetooth unit on the rider's phone, TWS on the pillion's. Start voice. Record the **actual** `effective_output_profile` and sample rate each platform reports, and whether they match what `AndroidAudioRouteMapper`/`IosAudioRouteMapper` *assumed*. Every `assumed` value in those two files is a guess until this runs | pending |
| A-13 | With music playing, start voice. Record whether the output actually degrades — i.e. whether `profile_coupling: input_forces_output` is true for the real hardware. **This is the single claim ADR-016 exists to make checkable** | pending |
| A-14 | Judge whether WebRTC's AEC/NS/AGC cope with the helmet unit's acoustics at 50 and 100 km/h. Turn each stage off individually (ADR-003 requires them to be individually disableable for exactly this) and record the difference | pending |
| A-15 | Once A-12/A-13 are recorded, flip `confidence` from `assumed` to `measured` in both route mappers and fill in `docs/PHASE0_RESULTS.md`. `AndroidAudioRouteMapperTest`/`IosAudioRouteMapperTests` currently **assert** `assumed`, so this step is what makes those tests change | pending |

## 7. L6 — Ride tests

Ordered by risk. Do not skip forward: REQUIREMENTS §17.1 sequences these deliberately.

| ID | Stage | Checks | Gate |
|---|---|---|---|
| R-01 | Stationary, helmets on, engine off | full pre-ride flow, 15 min conversation | Phase 6 |
| R-02 | Engine running, stationary | vibration and engine noise; mic intelligibility | Phase 6 |
| R-03 | Low speed, controlled/closed area | wind onset, route stability, reconnects | Phase 7 |
| R-04 | Normal road, 30 min | conversation quality, music sync, no manual intervention | Phase 7 |
| R-05 | Long ride, 2 h+ | battery drain both phones, thermal, drift, reconnect count | Phase 7 |

Safety: R-01/R-02 with the bike stationary. R-03 in a closed area. All phone configuration
happens **before** motion — the product rule is also the test rule (NFR-09). Ride Mode is started
from the visible app before setting off, which is also the only legal way to start it
(ARCHITECTURE §6.4).

Record per ride: duration, ambient conditions, reconnect count, drift p95, battery start/end,
subjective intelligibility 1–5, and every anomaly. Template in `docs/test-results/`.

---

## 8. Static analysis and hygiene

| Check | Tool | Gate |
|---|---|---|
| Kotlin style | ktlint | zero violations |
| Kotlin complexity | detekt | zero new issues |
| Android correctness | Android Lint | zero errors; warnings triaged |
| Swift style | SwiftLint | zero violations |
| Swift format | SwiftFormat | `--lint` clean |
| Swift concurrency | Swift 6 strict mode | zero warnings |
| Domain purity (Android) | `core` is a `kotlin("jvm")` module | `import android.*` in `core` does not compile — enforced by the classpath, not a rule |
| Domain purity (iOS) | `swift test` for `RideLinkCore` on **macOS** | an iOS-only import fails on the laptop |
| Platform baseline | script in `tools/` | `minSdk`/`compileSdk`/`targetSdk` = 31/36/36; iOS deployment target = ADR-011 value |
| Dependency allowlist | script in `tools/` | **no analytics/ads/telemetry/crash-reporter SDK** (NFR-05); no DI framework while ADR-014 stands |
| Secret scan | script in `tools/` | no keystores, `.jks`, `.p12`, `.pfx`, `.mobileprovision`, private keys, personal audio |
| Log-hygiene scan | script in `tools/`; since ADR-029 A2, also `SessionCoordinatorDiagnosticsExportTest`'s source scan (§3.1h) | no raw-audio write path; **no log path for the SAS, bulk tokens, TLS secrets or exporter output**; `identity_spki_sha256` never logged beyond 6 hex |
| Discovery-privacy scan | script in `tools/` | no code path writes `peer_id`, `identity_spki_sha256` or any prefix of either into an mDNS TXT record |
| Retired-vocabulary scan | script in `tools/` | source and docs contain no `cert_fingerprint`, no `fp6`, no bare `.allowBluetooth`, and no `a2dp`/`hfp` string in a wire value |

The last six are privacy, security and consistency requirements expressed as tests, which is the
only way they stay true.

---

## 9. Phase exit gates

A phase is complete only when **all** of its row passes and `STATUS.md` records the evidence.

| Phase | L1/L2 | L3 | L4 | L5 | L6 | Extra |
|---|---|---|---|---|---|---|
| 1 Peer session | all, incl. SAS · identity · dedup vectors | discovery + privacy, DB, baseline, AF-01/AF-10 | I-01…I-08, I-14…I-22 | — | — | §8 clean |
| **2a Voice foundation** | + `voice-signal/` (70) + `voice-fsm/` (52); real-WebRTC loopback (host-only ICE, DTLS-SRTP, Opus) on macOS; pre-auth `VOICE_*` refusal over real TLS on both platforms | — *(none possible: see §3.1a)* | **V-01…V-11 pending** | **A-12…A-15 pending** | — | §8 clean. **No latency claim** |
| **2b Intercom integration** | + `intercom/` (58) + `audio-state/` (98) + `voice-fsm/` `ModeSelected` rows; the mirrored intercom/lifecycle/readiness suites; the 50-press capture invariant; the pre-auth `AUDIO_STATE` refusal over real TLS on both platforms | — *(none possible: see §3.1b)* | **V-01…V-11 pending** | **A-10 pending** | — | §8 clean. **No latency claim.** VOX level source pending |
| 2 Intercom | + voice state | route sim, IA-01…IA-03 | I-13 | A-01, A-02, A-04, A-09 | — | latency recorded |
| 3 Local music | + library, hashing (`core.library`/`core.player`, `RideLinkCore.Library`/`.Player`) — **done** | library, player — **done, §4.3** (real GRDB/Room/AVAudioEngine/Media3/AVFoundation/CryptoKit execution on both platforms) | L-02, L-03 pending | L-04, A-01 pending | — | **L-01 (1 000+ real tracks) pending** |
| 4 Shared library | manifest-paging (13) + manifest-paging-errors (21) + manifest (13) + manifest-messages (35) + transfer-messages (44) + transfer-fsm (47) + bulk-framing (15) vectors, all passing both platforms — **done, §2u**; + closure-audit unit suites (`OperationFenceTest[s]`, `BulkTokenTableTest[s]`, `BulkTransportManagerTest`/`TransferManagerTests` frame-order/reentrancy/`cancelActive` additions, `TransferCacheRepositoryTest[s]` `verifiedHashes`, `ManifestEntryRowIdTests`), all passing both platforms and stress-run 10–20× clean — **done, §2v**; + `BulkOperationGateTest[s]` (9 cases each platform, provider-ownership/cancel-routing/cross-role proofs) — **done, §2w**; + `ProviderSessionContextTest[s]` (5 cases each) and Android's real coordinator-level `SharedLibraryCoordinatorProviderAuthorizationTest` (5 cases) — **done, §2x**; + `InputStreamChunkSourceTest`/`FileChunkSourceTests` (4/5 cases, provider frame-count framing), a provider-frame-cap case in `BulkTransportManagerTest`/`TransferManagerTests` (real loopback TLS, both platforms), `ExternalCacheSourcesTest` (6 cases) and `SharedLibraryCoordinatorCancellationTest` (4 real coordinator-level cases over a real `CacheStorage`), each verified to fail against the pre-fix code ; + `ControlListenerAcceptTimeoutTest`/`ControlListenerAcceptTimeoutTests` (3/2 cases, the bulk accept bound proven with a short timeout, plus that it is opt-in and waiter-isolated) and a `BulkTransportManagerTest` case proving `cancelActive()` genuinely cannot rescue a not-yet-accepted `serve` — **done, §2y**; + A5's cancel-before-accept and listener-lifetime suites: four new real-loopback-TLS cases in `BulkTransportManagerTest`/`TransferManagerTests` each (explicit cancel ends a parked accept promptly, a wrong-`transfer_id` cancel does not, the cancelled token stops authorising, a fresh transfer works afterwards), `BulkListenerLifetimeTest` (2 cases) and iOS's `testABindThatCompletesAfterCloseNeverPublishesItsListener` for the bind-versus-close publication race, five more `BulkOperationGateTest[s]` cases each for the combined gate+session authorisation decision, and four more Android coordinator-level cases in `SharedLibraryCoordinatorProviderAuthorizationTest`; every one verified to fail against the pre-fix behaviour by targeted production mutation; §2z also found that **two long-declared `BulkTransportManagerTest` cases had never executed at all** — expression-bodied `@Test` methods whose inferred return type was not `Unit`, which JUnit 5 skips silently — including A1's own `cancelActive` proof, now fixed and passing, with the same scan run across every compiled test class on both platforms finding no other instance — **done, §2z** | real-loopback-TLS bulk transfer (multi-chunk, SPKI-pin-then-token gated, both platforms) + manifest paginate/sync round-trip — **done, §2u**; a real Android emulator and a real iOS simulator both smoke-checked (install/launch, no crash, Shared Library UI correctly gated) — **done, re-confirmed §2v** | I-10, I-11, I-23, I-24 | — | — | ADR-023 (bulk session binding), **now Amendment A2** — §2v's closure audit confirmed and fixed 16 of 18 suspected integration/lifecycle gaps (live auth-generation reads, session-bound bulk-listener/operation lifecycle via a new `OperationFence` primitive, real transfer cancellation, corrected iOS actor-reentrancy claim, bulk frame-order validation, cache-only playback wiring, `TRANSFER_CANCEL` handling, sender-side size guard, a real manifest revision counter, session-epoch-scoped manifest dispatch — full list in ADR-023 Amendment A1 and `STATUS.md` §2v); one finding (same-size local-file replacement) is a documented, unchanged, no-integrity-consequence limitation; one (app-layer transfer control flow being ad-hoc rather than reducer-driven) remains **disclosed tech-debt, not a blocker**, closed instead by the `OperationFence` guard. **§2w's narrower follow-up then found and fixed two more**: a plain, unguarded provider-side transfer-ownership var a second concurrent `TRANSFER_REQUEST` could overwrite (misrouting `TRANSFER_CANCEL`, or letting one bulk role's cancel close the other role's real socket) — fixed with a new pure, mirrored `BulkOperationGate` primitive; and inbound `TRANSFER_*` dispatch missing the session-generation guard `MANIFEST_*` already had — fixed by capturing the live generation/epoch at dispatch time, exactly like manifest dispatch. Full detail in ADR-023 Amendment A2 and `STATUS.md` §2w. **§2x's third, narrower follow-up then found and fixed two more, both about what happens *after* dispatch, not at it**: the dispatch-entry generation/epoch guard (§2w's Finding B) protects only the instant a `TRANSFER_REQUEST` is read off the wire — `serveTransferRequest` itself suspends repeatedly afterward (content resolution, `ensureListening()`, the offer `send()`), and a session boundary landing inside one of those went uncaught, letting a stale request potentially acquire a freed `BulkOperationGate` slot and serve an old peer's file under a new session's live authorisation — fixed with a new pure, mirrored `ProviderSessionContext` primitive (Kotlin `core.transfer`, Swift `RideLinkCore.Transfer`) re-checked at every suspension point; and, iOS only, a manager-wide `TransferManager.cancelActive()` scheduled as an unstructured, un-awaited `Task` and immediately followed by a synchronous gate release could — once it finally ran — close a *different*, later operation's socket, fixed by making cancellation `transferId`-scoped (`activeTransferId`, `cancelActive(transferId:)`) and by making `SharedLibraryCoordinator.onSessionBoundary` `async` so the old session's transport teardown is fully `await`ed before a new session's activity can begin (Android's equivalent close call was already synchronous and confirmed safe, unchanged). Full detail in ADR-023 Amendment A3 and `STATUS.md` §2x. **A dedicated `SharedLibraryCoordinator`-level test now exists on Android** (`SharedLibraryCoordinatorProviderAuthorizationTest`, via three new narrow test-seam interfaces in `TransferPorts.kt` and zero-behaviour-change adapters at `AppContainer`'s one call site) — **iOS still has none**, for a stronger reason than a plumbing gap: `ios/RideLink.xcodeproj` has no XCTest target wired to `ios/RideLink/*.swift` sources at all, and hand-adding one to `project.pbxproj` was judged too risky to the whole iOS build for this pass; iOS's Finding A is instead verified by code inspection against the same proven design plus the pure `ProviderSessionContext` unit tests, and Finding B is fully covered by two new real-loopback-TLS tests directly against `TransferManager` (no coordinator needed, since that fix lives entirely in the transport layer). **§2y's fourth pass re-derived all of §2v/§2w/§2x's findings from the current production code — every one is genuinely fixed — and found three more.** (i) **Finding T, CRITICAL on Android:** `TRANSFER_OFFER` declares `chunk_size`/`chunk_count` and §2v's Finding K made the *requester* enforce both, but nothing made the *provider* honour its own numbers — both platforms built one wire frame per single `read`, and neither `InputStream.read` nor `FileHandle.read(upToCount:)` must fill a buffer. On Android a Phase 3 library track is opened via `ContentResolver.openInputStream`, which routinely short-reads, so a real transfer emitted more, smaller frames than declared (**measured: 103 frames where 10 were promised**) and the requester's own correct index check rejected it as `PROTOCOL_ERROR`. Fixed on both sides of the frame boundary: exact-fill chunk sources (now named, testable types — `InputStreamChunkSource`, `FileChunkSource`) **and** `serve` refusing to write past the `expectedChunkCount` its caller already put in the offer. (ii) **Finding U, HIGH, Android only:** §2v's Finding I eviction lock was published as a `stateIn(…, WhileSubscribed(), null)` flow that **nothing ever collected**, so it returned `null` for the whole process lifetime and every `locked` set was empty — the protection never once applied; fixed by replacing the flow with a synchronous read of live state (`ExternalCacheSources`, `ConcurrentHashMap`-backed since writer and reader are different dispatchers). iOS's equivalent was already a computed property and needed no change. (iii) **Finding V, HIGH, both platforms:** `OperationFence` guards a superseded operation's state *writes*, but not the storage work around them — `promote`, `cacheRepository.commit` and the outbound `TRANSFER_RESULT` never consulted it, and `onSessionBoundary()` force-closed the transport (the very thing that lets a parked operation resume) *before* superseding the fence, cancelling the operation only in a coroutine it had merely launched; an operation whose bytes had all arrived therefore committed a verified cache entry and told the peer `ok: true` for a transfer whose session had already ended. Fixed with a fence re-check before any storage work plus the boundary reordering; Android also moved its `.part` close into a `finally` (previously one leaked fd per cancelled transfer). **Two false positives are recorded as such:** `manifest_revision` is a real counter (full-snapshot-only is a correct V1 simplification per ADR-013), and Finding V's `.part`-deletion sub-case is unreachable because `cancelDownload` cancels the `Job` before force-closing the socket and every later storage call is a cancellable `suspend` function — a different mechanism, the same guarantee, now pinned by test. `TransferError.DISK_FULL` is documented as reserved rather than left looking like a capability the code has. Finding J (same-size replacement) was re-examined and re-declined, now with the sharper conclusion that it is **Android-only in practice** (iOS's library file is an app-container import-copy nothing outside the app can replace). (iv) **Finding W, HIGH, both platforms — found by investigating a 1-in-60 stress flake instead of re-running it:** `serve()`'s `accept()` had **no bound**, while holding the single one-active-transfer slot and the coordinator's cross-role `BulkOperationGate`. A requester that takes a `TRANSFER_OFFER` and never dials parks that accept, and `cancelActive()` cannot help because `activeSocket`/`activeTransferId` are assigned only *after* accept returns — so with the gate refusing every acquisition, **every transfer in both directions stalls until the next session boundary.** ADR-023 §2's 30 s `bulk_token` TTL exists to bound exactly this and A1's item 9 even reasoned in those terms, but the accept side never enforced it. Fixed by bounding the *bulk* accept — and only the bulk accept — by that same 30 s (new opt-in `acceptWithin`/`accept(timeoutMs:)`; the control plane keeps its correctly-unbounded `accept()`). A matched 60-run baseline against the genuine pre-A4 code flaked at the same 1/60 rate, which is what attributed the flake to this pre-existing bug rather than to this session's changes. Full detail in ADR-023 Amendment A4 and `STATUS.md` §2y. **§2z's fifth, deliberately narrow pass closed three lifecycle races A4 had documented or missed.** (i) **Finding A:** an explicit `TRANSFER_CANCEL` could not end a provider parked in `accept()` at all — the cancellation handle was assigned only *after* accept returned — so a correct cancellation still held the cross-role slot for up to A4's 30 s bound; fixed by tracking an explicit `WaitingForAccept(transfer_id)`/`Connected(transfer_id, socket)` phase claimed *before* the wait begins, making `cancelActive` `transfer_id`-scoped on Android too, and terminating either phase (a wrong-`transfer_id` cancel stays a strict no-op). A4's 30 s bound **stays**, as defence in depth for the cases no cancel ever arrives for; the tests assert causality, not duration. A cancelled transfer's `bulk_token` is now removed rather than left live for its remaining TTL. (ii) **Finding B:** `ensureListening()`'s `bind()` suspends and `close()` did not participate in the same publication guard on either platform — Android's `close()` cannot take the coroutine `Mutex` at all, and iOS's `actor` is *reentrant* across `await` — so a bind could publish an **old** session's listener after that session's teardown had completed, violating ADR-023 §1; fixed with a `listenerEpoch` bumped *before* anything is closed and re-checked at the publication point (invalidate before suspended old work can publish). Both transports now take the `ControlChannel` interface — production still wires only `TlsControlChannel`, rule 14 untouched — so the race is driven by a double whose `bind()` suspends on demand rather than by hoping a real TLS bind is slow. (iii) **Finding C:** A3 used `BulkOperationGate.isOwner` alone as a proxy for "the session is still current", and the two are not simultaneous — on iOS `onSessionBoundary()` bumps `sessionEpoch`, `await`s the transport close, and only *then* invalidates the gate, so throughout that `await` a stale operation was still "authorised"; on Android the same shape exists between `currentAuthGeneration` bumping and the `Connected` event arriving. Fixed with a new pure, mirrored `BulkOperationGate.stillAuthorises(...)` joining gate ownership **and** `ProviderSessionContext.isStillCurrent`, threaded through every post-acquisition checkpoint on both platforms — put in `core`/`RideLinkCore` precisely so it is unit-testable on iOS, whose coordinator still has no test target. A5 also narrows ADR-023 §1's "one bulk listener per session" to "at most one **live** at a time" — the security invariant (never outlives its session, never spans two `session_id`s) is unchanged, `TRANSFER_OFFER` already carried `bulk_port` per offer, and no wire shape moves. Full detail in ADR-023 Amendment A5 and `STATUS.md` §2z. **No real phone-to-phone transfer, no real Wi-Fi/hotspot topology, no 50 MB/5 000-entry real-device figure — all four I-rows pending, and §2y's Finding T is the concrete reason that gate matters: it was invisible to every laptop test because no laptop test ever opens a `content://` stream.** |
| **5 Sync playback** | + `session-clock/` (29) + `ordering/` (70) + `drift/` (35 rows, 37 sequences, 2 epoch rows; ADR-004 A1 and its review rounds) + `queue/` (22 scenarios, 4 snapshots, 2 cap rows) + `playback-messages/` (94) + `queue-messages/` (85), all passing both platforms — **done, §2aa**; + the coordinator suites (Android `app.sync` 32 cases; iOS `RideLinkPlatform` 31), the pre-authentication Phase 5 refusal over **real TLS** on both platforms, and a two-peer integration on each: iOS over a real authenticated TLS connection with the real `ClockSync` estimator (mapped session start error **47 us**, software scheduling only), Android in-process on clocks 7.5 s apart so the offset arithmetic is genuinely exercised — **done, §2aa**; + the closure audit's regressions (`SyncPlaybackClosureAuditTest[s]`) — **done, §2ab**; + the delivery audit's (`SyncPlaybackDeliveryAuditTest[s]`, 17/18 cases) — **done, §2ac**; + the lifecycle audit's (`SyncPlaybackLifecycleAuditTest[s]`, 9 cases each, plus one Android two-peer scenario), every one of the seven lifecycle cases verified to fail against the genuine pre-A3 production code on both platforms, and the previously-skipped stress runs actually performed (iOS 200x, Android 100x) — **done, §2ad**; + the operation-lifetime audit's (`SyncPlaybackOperationLifetimeAuditTest[s]`, 7 cases each), 5 of 7 verified to fail against pre-A4 fence semantics on both platforms, with the whole 90-test iOS sweep stressed in one process and every flake classified against an unmodified-baseline re-run — **done, §2ae** | **Android: done** — `SyncScheduledPlaybackTest` on the real `RideLink_API36` emulator proves the ARCHITECTURE §7.2 pre-roll, a start at a **monotonic deadline**, and ADR-004's nudge reaching the real `setPlaybackParameters` and returning to exactly 1.0 (measured sleeper wake error 1.4–3.1 ms — *software scheduling only*; it never sampled the position after the start, so it could not see the output start-up lag that STATUS problem 131 found). **iOS: pending** — `AVAudioEnginePlayer` has not been started at a deadline on a simulator, and `AVAudioUnitVarispeed` has never changed a real rate | **S-01…S-12 pending** (§5.2); I-09, I-12 pending | — | — | **drift p95 pending (S-09); no alignment figure exists (S-03)** |
| 6 Coexistence | + audio policy, audio-state vectors | AF-02…AF-09, IA-04…IA-09 | I-13, I-25 | A-03, A-05…A-08, A-10, A-11 | R-01, R-02 | mode chosen and recorded; `confidence` = `measured` |
| 7 Ride Mode | + `resync-messages/` (Phase 7, ADR-028); `StateResyncGate`/`ResyncCodec`/`ResyncCoordinator` suites both platforms; `RideModeUiState`/`RideModePresentation` state-driven tests (both platforms, no screenshots) — **software done, §2av** | app installs/launches on emulator + simulator, no crash — **done, §2av**; Ride Mode itself not interactively exercised (needs a paired peer) — pending | **all pending** (needs two real devices) | — | **R-03…R-05 pending — DEFERRED, HARDWARE NOT AVAILABLE** | battery/thermal **not recorded** — see ADR-028 "Battery/thermal — honest scope"; software-only reconnect/reconciliation stress evidence recorded in §2av instead |
| 8 Hardening | all | all | all | all | R-05 | security review, log export, sideload build — the last two delivered late, as Phase 9A prerequisites (§3.1h, ADR-029 Amendment A2), with DX-01…DX-03 pending |

---

## 10. V1 acceptance

REQUIREMENTS §17.2, mapped to the tests that prove each line. This is the checklist that decides
whether V1 exists.

| Acceptance item | Proven by |
|---|---|
| Trusted local session, repeatably | I-01, I-02, I-03, I-15…I-18 |
| Both Bluetooth devices work | A-01 |
| 60 min two-way voice, no restart | A-02 extended to 60 min |
| One acceptable music+intercom mode validated | A-03, A-10, R-02 |
| Import / index / search local music | L3 library/player (done, §4.3) + L-01 (1 000+ real tracks, pending) |
| Missing track transferred, hash-verified, played | I-11 + manual UJ-05 |
| Shared catalogue survives a real library size | I-23, I-24 |
| Either user controls queue and playback | I-09 |
| Drift within target over 30 min | I-12 |
| Screen lock does not end the session | A-04, AF-05 |
| Disconnect/reconnect restores state | I-05, I-06 |
| No backend/internet required | full run with mobile data **off** on both phones |
| No raw audio in logs | §8 log-hygiene scan + manual log review |
| Nothing durable leaks on the local network | I-22 + §8 discovery-privacy scan |
