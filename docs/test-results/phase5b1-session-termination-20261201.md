# Phase 5B.1 — session termination and keepalive against a non-cooperative peer (STATUS §4 problem 158)

**Date:** 1 December 2026. **Build:** uncommitted working tree on top of `4104e81` (Phase 3A–4B + 5B.1).
**Hardware:** this Mac only — JVM (JDK 21, Conscrypt 2.6.3 standing in for Android's TLS stack) and macOS
`swift test` (Network.framework). **Loopback only. No phone, no Bluetooth, no audio device.**
**Decision record:** [ADR-031](../DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md).

## Procedure

Every case is a trusted peer over real TLS 1.3 with real identity keys. "Non-cooperative" means the peer
completes `HELLO` and then stops reading; session traffic (`VOICE_STATE` through the real voice relay) is
sent until one write has not returned for 0.7–1 s, i.e. both directions' buffers are full and the write is
parked in the kernel. "Cooperative" is a real second `ControlSessionManager` that reads. Timings are taken
from the instant End Session is invoked, with a monotonic clock, by the tests named below; each line is the
test's own printed output (prefix `P158-ANDROID` / `P158-IOS`; printed as `P141-…` when these measurements were taken, before the integration renumbering of 4 December 2026). "Before" is the same test run against a
scratch copy of the working tree taken before any change.

## Results — final tree

| Measurement | Android (JVM, Conscrypt) | iOS (macOS, Network.framework) |
|---|---|---|
| End → local authentication retired | on return of `endSession()` (E2E); `beginShutdown()` 0.04–2.9 ms incl. the boundary emission | `retireAuthority()` 12–34 µs |
| End → microphone capture released | 2–6 ms (E2E, `SessionCoordinator`); 4 ms (controller + real relay) | 23–25 ms (controller + real relay, coordinator's order) |
| End → parked write released | 2–7 ms | 2–3 ms |
| End → transfer authorisation invalid | < 1 ms (425 µs); boundary to transfers/playback 2–7 ms | 15–71 µs; boundary 21 ms |
| End → transport closed (non-cooperative) | ~1 017–1 025 ms (the 1 s `BYE` deadline) | ~1 002–1 008 ms |
| End → session terminal | `IDLE` 1 011–1 023 ms (E2E, 4 runs) | `shutdown()` complete 1 002–1 008 ms (coordinator not testable, STATUS problem 22) |
| Cooperative peer: `BYE` received / End complete | 1–2 ms / 1–3 ms | 20–25 ms / < 1 ms |
| End during reconnect | retired in 37–79 µs; no reconnect within 3 s | — (covered by the late-ladder case) |
| End racing transport failure | exactly one boundary, 12/12 rounds + the reverse ordering | exactly one boundary, 8/8 rounds + the reverse ordering |

Keepalive (real monotonic clock):

| Peer behaviour | Android | iOS |
|---|---|---|
| reads, never answers `PING` | lost after 6 015–6 020 ms | lost after 7 019–7 049 ms |
| never answers, sends unsolicited `PONG {t1=0}` every 1 s | lost after 6 054 ms | lost after 7 024–7 055 ms |
| answers one `PING`, then replays that `PONG` every 0.5 s | lost after 6 057 ms | lost after 6 980–7 016 ms |
| floods `PING`s and stops reading (send path wedged) | lost after 5 224 ms | — |
| answers every `PING` | alive for the 10–12 s window | alive |
| answers every `PING` after 2.5 s (Android) / 4 s (iOS) | alive | alive |

## Results — before the fix (same tests, pre-change sources)

| Case | Android | iOS |
|---|---|---|
| E2E End Session vs non-reading peer | capture still open at 500 ms; authority not retired on return; no boundary; `IDLE` not reached in 5 s — red | — |
| Parked relay write after End | still blocked at 500 ms (released only by the close at ~1 s) — red | released after ~1 004 ms, at the close — red |
| Boundary announced at End | none — red | none — red |
| Unsolicited `PONG`s | not lost within 12 s — red | not lost within 15 s — red |
| Replayed `PONG` | not lost within 14 s — red | not lost within 17 s — red |
| Wedged `PING` write | not lost within 12 s — red | — |
| Never answers / matched / delayed 2.5–4 s | lost 6 015 ms / alive / alive — green | lost 7 026 ms / alive / alive — green |

## Also observed

- Over the **JDK's own TLS provider (SunJSSE)** instead of Conscrypt, `ControlSocket.close()` behind a stalled
  writer blocked ~4.8 s (its `shutdownOutput()` sends `close_notify` under the record lock the writer holds)
  and was released only when the peer's own keepalive closed its end. Even then: capture released 5–6 ms,
  authority retired on return, boundary 6–7 ms; only `IDLE` (4.8 s) waited. No RideLink phone runs SunJSSE;
  whether Android's *platform* Conscrypt behaves as the JVM's does is TEST_PLAN Phase 4A manual 1–2.
- `tools/crossplatform/run.sh`: both clock estimators became ready across the Kotlin and Swift
  implementations (rtt_p95 ≈ 1.4–1.5 ms), i.e. each side's `PONG`s were accepted by the other's new ledger.

## Verdict

Software verification: End Session no longer waits on the peer for authority, capture, transfer
authorisation or the boundary; terminal state follows the 1 s `BYE` deadline. Keepalive liveness can no
longer be faked with unsolicited or replayed `PONG`s, and a wedged write no longer blinds it. **Not
measured:** anything on a phone, and whether the peer stops *hearing* this phone.

## Acceptance review — 2 December 2026 (STATUS §4 problem 164, ADR-021 Amendment A10)

### What the timings above measure (start and completion events)

Every row starts at the instant End Session's **first step is invoked** on a monotonic clock — Android
`ControlSessionManager.beginShutdown()` (component tests) or `SessionCoordinator.endSession()` (the E2E test),
iOS `ControlSessionManager.retireAuthority()` — and ends at the event its row names:

| Row | Android completion event | iOS completion event |
|---|---|---|
| authority retired | return of `beginShutdown()` / `endSession()` (`liveAuthenticatedGeneration == null` read immediately after) | return of `retireAuthority()` |
| capture released | the fake audio session reports `isOpen == false` (polled every 1 ms) | same (polled every 20 ms by `HostileHosts.eventually`, so iOS figures are upper bounds at that granularity) |
| session terminal | E2E: `SessionCoordinator` publishes `SessionStatus.IDLE` | `ControlSessionManager.shutdown()` returns (the iOS coordinator has no test bundle — STATUS problem 22) |

**Cooperative peer, clarified.** The two platforms' cooperative rows do not measure the same pair of events:

- **Android** (`AuthoritativeSessionTerminationTest`, cooperative case): "BYE received" = the peer's own
  `ControlSessionManager` has emitted `LinkLost(BYE)`, polled every 1 ms from `beginShutdown()`'s return —
  1–2 ms. "End complete" = return of `shutdown()`, which the test calls only **after** it has seen the peer's
  event, so the 1–3 ms includes the wait for the peer and is an upper bound on End, not End alone.
- **iOS** (`AuthoritativeSessionTerminationTests`, cooperative case): `retireAuthority()` and then
  `shutdown()` are awaited first — "End complete" (< 1 ms) is `shutdown()`'s return, i.e. the courtesy `BYE`
  accepted by Network.framework and the connection closed. "BYE received" is then polled with
  `HostileHosts.eventually`, which checks immediately and then every **20 ms**: 20–25 ms means "not yet seen at
  the first check, seen at the next" — a 20 ms polling bound, not a delivery latency.

So "iOS `BYE` arrives in 20–25 ms but End finishes within 3 ms" is not a contradiction: on iOS, End completes
when the transport has *accepted* the `BYE`, and the peer's processing of it is observed at poll granularity.
Neither platform measured `BYE` delivery latency at sub-poll resolution, and none of these figures is the peer
*hearing* anything.

### Stopping transmission behind a stalled write (new, problem 164)

Same rig as above: real TLS 1.3, the real relay, a trusted peer that completed `HELLO` and stopped reading,
the send path stalled (a send not returned for ≥ 1 s), then a PTT press whose own `VOICE_STATE` parks the voice
consumer for ≥ 1 s with the outbound track enabled. The engine is a fake; what is measured is the **outbound
track's enabled flag**, from the instant the stop is offered. The phone under test runs on the real monotonic
clock, so an unfixed run shows where its own keepalive ends the delay.

| Stop | Before (unmodified sources) — Android / iOS | After — Android / iOS |
|---|---|---|
| PTT release | still enabled; silent only at 3 842–3 844 ms, when the keepalive ended the session / 4 845 ms, session ended | silent **before the call returned** (call 166 µs), consumer still parked, session still authenticated / ≤ 2 ms, consumer still parked |
| Mute (PTT held) | 3 888–3 924 ms / 4 852 ms | before return (call 210 µs) / ≤ 2 ms |
| Mute (Mode A, continuous) | 3 704 ms / 4 604 ms | before return (call 160 µs) / ≤ 2 ms |
| Backgrounding under Mode A | — | track stays enabled (correct: no button to release) on both |
| Parked write later completes | — | no `setMicrophoneMuted(false)` after the release; the release's `VOICE_STATE` reaches the peer with `mic_muted: true`; later press/release normal; capture opened once, closed never — both |

The "before" figures are from the release instant with ~2 s of stall set-up already spent; the full window
from the start of a stall is the keepalive verdict reported above (≈ 6–8 s Android, ≈ 7–11 s iOS). Capture was
open throughout in every case, before and after — by design (rule 17), PTT and Mute never touch it.

**Not measured:** whether the peer stops hearing this phone; anything on a phone.
