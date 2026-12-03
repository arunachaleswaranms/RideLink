# Phase 5B.3 — session lifecycle after End Session, and the iOS PTT test (STATUS §4 problems 167 and 168)

**Date:** 3 December 2026. **Build:** uncommitted working tree on top of `4104e81` (Phase 3A–5B.2 + 5B.3).
**Pre-change backup:** `~/RideLink-backups/phase5b3-pre-20261203-091933`.
**Hardware:** this Mac only — JVM (JDK 21, Conscrypt standing in for Android's TLS stack) and macOS
`swift test` (Network.framework). **Loopback only. No phone, no Bluetooth, no audio device, no media path.**
**Decision record:** [ADR-031 Amendment A1](../DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md#amendment-a1--3-december-2026--retiring-authority-also-ends-the-lifetimes-power-to-create-anything).

## Problem 167 — procedure

Every case is a real `ControlSessionManager` and a real peer over real TLS 1.3 with real identity keys. A
promotion is held at a named `LifecycleProbe` point — a thread hold for a synchronous point, a parked
continuation where the production code already suspends — and End Session (`beginShutdown()` /
`retireAuthority()`, then `beginShutdown()`) runs against it; on Android the test waits until End Session has
either returned or is blocked on the lifetime's fence (read from the thread's lock info), so the ordering is
forced rather than hoped for. Timings are monotonic and printed by the tests (prefix `P167-ANDROID` /
`P167-IOS`; printed as `P150-…` when these measurements were taken, before the integration renumbering of 4 December 2026). "Before" is the same tests run against the unmodified sources.

## Problem 167 — results

| | Android (JVM, Conscrypt) | iOS (macOS, Network.framework) |
|---|---|---|
| Regressions before the fix | 10 of 10 red | 10 of 10 red (9 with 14 failed assertions; the tenth, the ladder hand-over, written later: red against the unfixed `ReconnectController.start` — one rung ran after End — and green after `start(admit:)`) |
| Regressions after the fix | 10 of 10 green, 3 of 3 class reruns. One earlier full-suite run failed one of them on its own test race — it counted `Connected` before the test's asynchronous collector had received it; the test now waits for the event (`awaitConnects`) | 10 of 10 green |
| `shutdown()` after End against a held promotion | 0–8 ms (the 6–8 ms cases are a trusted promotion's own teardown) | 2–3 ms |
| End Session with a registration held inside the fence | returned in 485–1 118 µs, including the hold's release | `retireAuthority()` returned in 2 162–3 596 µs, including the hold's release (the 3 596 µs case in the full suite) |
| Legitimate session afterwards, fresh lifetime | authenticates, generation 1 | authenticates, generation 1 |
| What survived End | nothing (no keepalive or clock loop, no held `PING`/waiter, no live generation, no prompt, no active socket) | nothing (no keepalive or clock loop, no held `PING`/waiter, no live generation, no prompt) |
| Repeated runs, no artificial load | 10 of 10 class runs (`--rerun`, one Gradle invocation each); `PairingSessionIntegrationTest` 5 of 5 | 20 of 20 (`xcrun xctest`, one process each, 10–11 s a run) |
| Repeated runs, every core loaded (one `yes > /dev/null` per core, 10) | 5 of 5 | 10 of 10 (11–14 s a run) |

What the unmodified sources did instead is in TEST_PLAN "Phase 5B.3" (one row per case) — `PeerTrusted`,
`Connected` and `PairingRequired` after End, a prompt left on screen, keepalives started after End, a stale
promotion announcing a session in its successor lifetime, a ladder dialling after End.

Problem 158 re-measured on the fixed tree (same tests, same procedure as `phase5b1-session-termination-20261201.md`):

| Measurement | Android | iOS |
|---|---|---|
| End → local authentication retired (non-cooperative) | 492 µs | 78 µs |
| End → parked write released | 1 ms | 3 ms |
| End → microphone capture released | 2 ms | 25 ms |
| End → transfer authorisation invalid | 287 µs | 14 µs |
| End → boundary to transfers/playback | 6 ms | 20 ms |
| End → transport closed / `shutdown()` complete (non-cooperative) | 1 012 ms / 1 015 ms | — / 1 006 ms |
| Cooperative peer: `BYE` received / End complete | 1 ms / 2 ms | 22 ms / < 1 ms |
| End vs transport failure: boundary owner | `USER_ENDED` 12 of 12 | `userEnded` 8 of 8 |
| End during reconnect | retired in 25 µs, no reconnect within 3 s | (the two ladder cases above) |
| Revocation vs a non-reading peer | retired 16 ms, `revokePeer` 1 014 ms | retired 21 ms, `revokePeer` 1 006 ms |
| Keepalive: never answered / unsolicited `PONG`s / one answer then replays | lost at 6 074 / 6 041 / 6 020 ms | lost at 7 001 / 7 032 / 7 006 ms |

Problem 164 (PTT release / Mute behind a stalled write): Android track silent on return (≤ 210 µs); iOS silent
after 1–2 ms — unchanged.

## Problem 168 — procedure and results

`VoiceControllerIntercomTests.testFiftyPttPressesNeverReopenOrCloseTheCaptureDevice` (corrected) and
`testAReleaseAndPressCoalescedWhileTheConsumerIsParkedInAnEnableLeaveTheLatestIntent` (new), run together
with `xcrun xctest` against the built bundle, one process per run.

| Tree | Condition | Runs | Failures |
|---|---|---|---|
| unmodified (before), 50-press test alone | no artificial load | 60 | 1 |
| pre-164 checkpoint — the same tree with `VoiceController.swift` restored to `4104e81` (before 5B.1's track gate), plus a 5-line compile shim; 50-press test alone, same instrumentation | no artificial load | 60 | 0 |
| fixed, both tests per run | no artificial load (the Android emulator and IDE were running; load average ~3.5–4 on 10 cores) | 200 | 0 |
| fixed, both tests per run | CPU load: one `yes > /dev/null` per core (10), plus an `xcodebuild` and a Gradle lint/assemble for part of the batch | 100 | 0 |

The failing run on the unmodified tree, instrumented with a never-cleared shadow of the fake engine's call log
(`--clear--` marks each per-cycle clear) and the `mic_muted` of every `VOICE_STATE` sent, ended:
`…, --clear--, setMicrophoneMuted(false), setMicrophoneMuted(true), --clear--, setMicrophoneMuted(true),
setMicrophoneMuted(false), --clear--, refreshDiagnostics, refreshDiagnostics`, with the `mic_muted` sequence
strictly alternating and ending `true, false`. STATUS §4 problem 168 has the analysis.

## Final verification (final tree)

| Check | Result |
|---|---|
| Android `--rerun-tasks test ktlintCheck detekt lint assembleDebug assembleRelease` | BUILD SUCCESSFUL in 5 m 41 s; 1 710 unit tests, 0 failures (core 858, network 382, app 382, data 55, audio 33); ktlint and detekt clean; lint 0 errors, 33 warnings, none in a changed file; debug and unsigned release APKs built |
| Android emulator, `RideLink_API36` | `MusicSessionExternalControlTest` 1 of 1 (17.3 s) |
| iOS RideLinkPlatform | 822 tests, 1 skipped (`CrossPlatformInteropTests`, which runs only under its script), 0 failures, 259.8 s |
| iOS RideLinkCore | 397 of 397 |
| iOS app, `xcodebuild` generic iOS, signing off | BUILD SUCCEEDED |
| `swiftlint`, `swiftformat` | not installed on this Mac; not run |
| `tools/crossplatform/run.sh` | GATE PASSED, 24 of 24 |
| `tools/check_vector_generators.sh` | all 29 generators reproduce `protocol/vectors/` byte for byte |
| STATUS 159's three named iOS tests | passed in this run; problem 159 stays open |

Only failure observed in this pass after the fix: one earlier Android full-suite run failed one new regression on the test's own race (it counted `Connected` before its asynchronous collector had received it). The test now waits for the event; no production change followed from it.

## Verdict

Problem 167: fixed in software on both platforms; the physical End-during-setup checks (TEST_PLAN Phase 5B.3
manual 1–2) have not run. Problem 168: a test defect; production unchanged; the privacy hypothesis is ruled
out by the recorded evidence. **Nothing here measures whether a peer stops hearing this phone** — there is no
real media path in any of these tests.
