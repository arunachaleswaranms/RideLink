# ADR-031 — Local session termination never depends on the peer: authority is retired first, its writes are abandoned, and liveness is earned

Date: 1 December 2026. Status: **proposed** — implemented on both platforms by Phase 5B.1 (STATUS §4
problem 158), uncommitted, pending independent review. No wire change.

## Context

Phase 4A (ADR-012 Amendment A6) made **revocation** independent of a peer that stops reading. The
Phase 5A targeted validation then showed that **End Session**, the user's ordinary way out, was not,
and that the keepalive that should have ended such a session on its own could be defeated or wedged.
Each link was reproduced over real TLS 1.3 against the unmodified sources (Phase 5A probes, recorded in
STATUS §4 problem 158); the full chain was then reproduced end to end through Android's real
`SessionCoordinator` by this change's own regression before anything was fixed:

- **(a1) Any plausible `PONG` refreshed liveness.** Both platforms accepted a `PONG` as proof of life if
  its four timestamps survived the overflow/`rtt > 0` check — matched to nothing. A peer sending
  `PONG { t1 = t2 = t3 = 0 }` once a second, never reading a byte, stayed `CONNECTED` and authenticated
  for as long as it liked (probe A1: 20 s and counting). Unmatched `PONG`s also fed the RTT window.
- **(a2) Android's keepalive waited on its own write.** The `PING` write ran inside the keepalive loop,
  outside its own timeout, behind the socket's write lock. A peer that filled the send path and went
  silent parked that write in the kernel, and link-loss detection never ran again (probe A2).
- **(b) End Session waited on the peer.** Android's `retireSession` awaited capture release, then the
  voice controller's shutdown, then joined the session runtime, and only *then* called
  `ControlSessionManager.shutdown()`, whose courtesy `BYE` and socket close were the only things that
  could end a stalled write. The voice controller's single consumer could be parked in a `VOICE_STATE`
  write (a PTT press is one), so `StopRequested` — and the capture release it carries — never ran;
  `VoiceController.shutdown()` waited on it with no bound (probe B2); a session coroutine parked in a
  relay write could not be joined (probe B1). The session never reached `IDLE`, the microphone stayed
  open, PTT's outbound track stayed enabled, and the session stayed authenticated. iOS had the same
  order (source-traced, then confirmed by this change's component regressions).
- **Found on the way, same class.** End Session announced no session boundary at all — `shutdown()`
  emitted no `LinkLost` on either platform — so the transfer and synchronised-playback coordinators,
  which retire their session state on `LinkLost`, were never told. And bulk tokens were validated
  against `currentAuthGeneration`, which End Session leaves unchanged, so a token minted under the ended
  session kept authorising a connection until its 30 s TTL or the next `Connected`.

## Decision

### 1. The invariant, and End Session's first step

> **When the local user ends a session, nothing local waits for the remote phone to read, answer or
> acknowledge anything.** Local authority is withdrawn by this side alone, first; everything that
> courtesy offers the peer afterwards is bounded and optional.

End Session's first step is synchronous and runs on the caller's stack before anything can wait:
Android `ControlSessionManager.beginShutdown()`, iOS `ControlSessionManager.retireAuthority()` (which is
`nonisolated`, so the main actor needs no hop into the manager actor; `beginShutdown()` then does the
actor-isolated rest). It:

1. **latches the listening lifetime** — the authenticated-record holder (`AuthenticatedSlot` /
   `AuthenticatedConnectionBox`) refuses, and retires, every record installed after the latch, so no
   promotion, activation or reconnect already in flight can authenticate anything in the ended
   lifetime however its race with End falls; the reconnect ladder is cancelled and `beginReconnect` is
   refused; a new `startListening` reopens it;
2. **retires the authenticated record** (§2), so every relay write waiting on the peer returns at once,
   no relay can resolve a writer, every frame read from then on fails the generation gate, and the live
   generation is null;
3. stops pairing, the read loop, the keepalive and the clock loop, and forgets every held `PING` (§3);
4. **announces the one boundary every subscriber already retires on** — `LinkLost(USER_ENDED)` naming
   the retired generation — so transfers (their listener, sockets and bulk tokens) and synchronised
   playback retire exactly as they do for a peer's `BYE` or a revocation. `SessionGate` maps it to no
   FSM event (the user's End already moved the FSM; the mapping was already pinned by
   `vectors/session-gate/`). On iOS, whose `onEvent` slot belongs to the session's own (already
   finished) channel, `SessionCoordinator` calls `sharedLibrary.handleLinkLost()` and
   `syncPlayback.handleLinkLost()` from the teardown instead, when — and only when — it retired a live
   session. Exactly one boundary is announced per ended lifetime: the record holder hands the record to
   exactly one caller, and whichever of End and a racing link loss or revocation gets it announces;
5. **starts** the courtesy `BYE` and the close: Phase 4A's `writeFinalFrameAndClose`, unchanged —
   bounded by the existing 1 s deadline, closing the socket either way — now running in parallel with
   everything the teardown awaits, and joined by `shutdown()`.

The trusted-peer store is never touched: ending a session is not revoking a peer.

**What is reused from Phase 4A's revocation, and what is not.** Reused: the bounded
`writeFinalFrameAndClose` (same deadline, same close-never-waits semantics), the
"retire-authority-then-courtesy" ordering, and the `LinkLost` boundary as the single signal subscribers
retire on. Not reused: `PeerRevocation` itself and `CandidateGate.revoke`, which are about refusing a
*forgotten identity* for the rest of the lifetime and would couple End Session to the trust store; the
latch here refuses *everything* in the lifetime because the lifetime itself is over.

### 2. A control lifetime's writes end with its authority

An `AuthenticatedConnection` record gains its one transition: **retirement**, fired by whatever discards
it — End Session, a link loss, a peer's `BYE`, a revocation. Every relay write goes through the record
(`AuthenticatedConnection.write` / `ControlConnection.writeFrame(_:unless:)`), which runs the actual
socket write as a child of the *connection's* own scope and waits on whichever of the write, the
retirement and the caller's cancellation finishes first. An abandoned write is not lost track of: it
belongs to its connection, the close ends it, and `shutdown()` joins it (`awaitWritesSettled`). At most
one exists per caller that was waiting at retirement, because a retired lifetime admits no new write.

Teardown order on both platforms (`SessionCoordinator.retireSession`, ADR-026 Amendment A1):

- **synchronously:** retire authority (§1); *then* offer the voice controller's stop — so its closing
  `VOICE_STATE` meets a retired lifetime and is refused rather than written, and capture release starts
  on the controller's own consumer at once (iOS gains `VoiceController.requestStop()`, `nonisolated`,
  the synchronous form Android's `stop()` always was); then cancel the session runtime / work;
- **then, awaited:** capture release (foreground service stopped only on proof, unchanged), every
  continuation joined, `ControlSessionManager.shutdown()` — which joins the courtesy `BYE`/close begun
  at End and the writes it abandoned — and only then `TeardownComplete`.

Bulk-transfer authorisation reads the **live** authenticated generation
(`liveAuthenticatedGeneration`, null between sessions) instead of `currentAuthGeneration`, so a token
stops validating the instant its session's authority is retired.

### 3. Liveness is earned: `PONG` correlation and an independent keepalive

The rule, using only PROTOCOL §6's existing fields — **no wire change**:

> A `PONG` refreshes keepalive liveness, feeds the RTT window and completes a waiting clock sample
> **only if** its echoed `t1_mono_us` matches a `PING` this side issued **on this connection** within
> the last **6 s** (PROTOCOL §1's loss threshold), and **the match is consumed**.

`PingLedger` (Android `core.sync`, iOS `RideLinkCore.Sync`) is the pure, mirrored decision, pinned by
`protocol/vectors/keepalive/` (an independent Python transcription). It issues each `PING`'s `t1` —
bumped by whole microseconds past any still held, so two in flight never share one — holds each for
6 s **whether or not the platform's waiter has already timed out**, holds at most 32, and is cleared at
every connection boundary (promotion, link loss, End). An unsolicited, duplicate, replayed, stale or
cross-connection `PONG` is refused and counted (`refusedPongs`), never fed to liveness, RTT or the clock.

The retention window is what preserves compatibility: a link whose round trip sits between the waiter's
timeout (2 s keepalive / 3 s burst) and 6 s used to stay alive because *any* `PONG` counted; it still
does, because its late answer still matches a held `PING`. Measured: a peer answering every `PING`
after 2.5 s (Android) / 4 s (iOS) stays connected; a peer that never answers is lost in ~6–7 s.

The keepalive never waits on its own write: Android runs each keepalive `PING` (write and wait) as a
child of the loop and starts the next only once the previous one has finished — **one in flight**, so a
stalled transport holds one keepalive write, never a queue — while the loop keeps sleeping and judging
on schedule; iOS, whose `PING` write was already detached, now issues it as one of the connection's
owned (joinable) writes and skips a tick while the previous keepalive write is still unsettled. The
loss verdict closes the connection, which is what ends a write parked in it.

**Compatibility.** Every RideLink build already echoes `t1` unchanged, as PROTOCOL §6 requires, so two
builds on either side of this change interoperate. A peer that does not echo `t1` exactly was already
violating §6 and is now treated as silent. Clock synchronisation and the existing overflow/`rtt > 0`
validation are unchanged; the only change to the clock is that a `PONG` answering nothing no longer
feeds the RTT window.

## Consequences

- **Measured** (JVM / macOS, real TLS 1.3, loopback; STATUS §4 problem 158 has the table): against a
  peer that stopped reading, Android End Session retires authority synchronously (0.04–2.9 ms including
  the boundary emission and the start of the `BYE` job), releases capture in 2–6 ms, invalidates transfer
  authorisation in under 1 ms, closes the transport at the 1 s `BYE` deadline (~1017–1025 ms) and reaches
  `IDLE` at 1011–1023 ms; before the fix it never released capture and never reached `IDLE`. iOS
  (components; see the coverage limit below): authority retired in 12–34 µs, a parked send released in
  2–3 ms, capture released in 23–25 ms, shutdown complete at ~1002–1008 ms. Against a cooperative peer the
  `BYE` is delivered in 1–2 ms (Android) / 20–25 ms (iOS) and End completes without waiting out the
  deadline.
- **The closing `VOICE_STATE` is no longer sent at End Session.** Authority is retired before the voice
  stop is reduced, so the relay refuses it. A cooperative peer learns the session ended from the `BYE`,
  and PROTOCOL §7.8's `BYE` row already tears its voice down; a non-cooperative peer was never going to
  read it.
- **Not proven: that the peer stops hearing this phone.** What is proven is that this phone disables
  its outbound track and releases its capture device within milliseconds of End; WebRTC media stops when
  the engine stops. No real-device or real-audio measurement exists.
- **`ControlSocket.close()` is bounded against a stalled writer only on TLS stacks whose
  `shutdownOutput()` does not take the record lock.** Conscrypt (Android's stack, used by every JVM test
  here) does not; the JDK's SunJSSE does — measured during this work: a close behind a stalled writer
  waited ~4.8 s, until the peer's own keepalive closed its end. No RideLink phone runs SunJSSE, and the
  security-relevant steps (authority, microphone, transfer authorisation, boundary) do not depend on
  the close at all — the SunJSSE run showed them complete in ≤7 ms while the close was still blocked;
  only `IDLE` waits for it. Whether **Android's platform** Conscrypt hands out the same socket type as
  the JVM's is the open Phase 4A device check (TEST_PLAN Phase 4A manual 1–2), and it applies here too.
- **Residual, while still connected:** a voice control-plane update (a PTT release, a mute) queued
  behind a stalled write is delayed until the keepalive declares the link lost — ~6–8 s on Android,
  ~7–11 s on iOS — because the voice consumer is single and its sends are awaited (problems 56/57/59
  rely on that). End Session is not subject to it.
- iOS: `ios/RideLink.xcodeproj` has no unit-test bundle (STATUS §4 problem 22), so
  `SessionCoordinator.retireSession`'s ordering is covered by review and by component tests that run its
  exact sequence against real components, not by a test of the coordinator itself.

## Alternatives considered

**Reorder the voice stop table so capture is released before the closing `VOICE_STATE`.** Rejected: it
moves `vectors/voice-fsm/`, and it does not help a consumer already parked in an *earlier* write — which
is the PTT case. Retiring authority first makes the order irrelevant to End Session.

**Close the socket immediately at End, without a courtesy `BYE`.** Rejected: a cooperative peer would see
a bare close, read it as a network loss and start reconnecting instead of ending.

**A second, emergency mute path straight to the engine.** Rejected: CLAUDE.md rule 17 keeps one path to
the outbound track's gate. Abandoning the parked write lets the one consumer reach it.

**Bump `currentAuthGeneration` on retirement so old tokens fail.** Rejected: it would change the meaning
of a counter many consumers compare against ("the generation the last authenticated session was
assigned"). Reading the live generation where liveness is the question is the existing ADR-025 pattern.

**Match a `PONG` only to a waiter that has not timed out.** Rejected: links with a 2–6 s round trip,
which are alive, would be dropped. **Add a nonce field to `PING`/`PONG`.** Rejected: a wire change for
nothing — `t1` is already unique per connection and unpredictable enough for a liveness check, and a
peer that can read our `PING`s to echo them is, by definition, reading.

**Reuse `PeerRevocation` for End Session.** Rejected as coupling (§1): revocation is about an identity
and the trust store; End is about a lifetime.

## Amendment A1 — 3 December 2026 — retiring authority also ends the lifetime's power to create anything

> **Corrected by [Amendment A2](#amendment-a2--3-december-2026--a-pairing-completion-belongs-to-its-own-exchange-and-nothing-inside-the-fence-touches-the-network)** (3 December 2026): point 4's "nothing inside the fence
> suspends, blocks or writes" overstated what the fence excludes, and the pairing residual at the end of this
> amendment was described wrongly. The text below is kept as accepted.

Phase 5B.3, STATUS §4 problem 167. Reproduced deterministically on both platforms against the unmodified
Phase 5B.2 sources before anything changed (Android 10 of 10 regressions red; iOS 9 regressions red with 14
failed assertions, plus a tenth found while writing this amendment). No wire change and no vector moved.

**The defect.** §1's latch made a late *authentication* impossible — the authenticated-record holder refuses
any record installed after it — but a promotion creates session-owned things before, and apart from,
authenticating: the slot, the pairing exchange with its prompt, `PairingRequired` and deadline, the read loop,
the keepalive, `PeerTrusted`, and (in activation) `Connected` and the clock loop; a reconnect creates a ladder.
§1 re-proved the latch once, at the slot decision, under Android's `stateLock` — a coroutine `Mutex` that
`beginShutdown()` (synchronous, on the manager's monitor) never takes, so the comment claiming the two could
not interleave was false — and on iOS at `promote`'s entry, while `retireAuthority()` is `nonisolated` and runs
concurrently with the actor. Everything after that check ran unconditionally. And the latch was a boolean that
`startListening` reset, so a promotion begun in one listening lifetime that resumed after the next had begun
read it as live and took the successor's slot. Observed against the unmodified sources, with each promotion
held at a named point while End Session ran: `PeerTrusted`, `Connected`, `PairingRequired` and
`PairingFailed(internal)` emitted after End; a pairing prompt left on screen; a keepalive started after End
(the 5B.2 hang); Android's keepalive running a clock loop for a socket it did not serve; a reconnect ladder
dialling twice (Android) or running a rung (iOS); `Connected` after
`LinkLost(USER_ENDED)`; a retired promotion still authenticating, so the next lifetime's legitimate session
was given generation 2 instead of 1; and a promotion from an ended lifetime announcing `PeerTrusted` and
`Connected` in its successor, where on iOS the successor's own session then never authenticated.

**The rule.** *Once local authority is retired, nothing may reactivate the session or create a resource owned
by it — in that listening lifetime, or in any later one.*

**The mechanism**, mirrored (`ListeningLifetime.kt` / `ListeningLifetime.swift`):

1. **A lifetime is an object, not a flag.** `startListening` creates a fresh `ListeningLifetime` and never
   revives an old one. End Session's first act is `retire()`: the first line of Android's `beginShutdown()`
   and of iOS's `nonisolated retireAuthority()`.
2. **Every session-owned registration runs inside `ifLive`**, which holds the same lock as `retire()`: the slot
   decision and its writes; the post-decision resets, `PendingActivation` and the `CONNECTING` diagnostics;
   beginning a pairing (exchange, prompt, `PairingRequired`, deadline); the read loop, the keepalive and
   `PeerTrusted`; the whole activation (record, `Connected`, clock loop); starting a reconnect ladder (on iOS,
   see 6) and announcing its exhaustion — on iOS in one actor turn inside the fence, mirroring Android. The
   exhaustion fence has no dedicated regression: iOS's 120 s ladder budget is not injectable, so it is
   covered by review only. A registration therefore either completes before `retire()` returns — and End
   Session, which runs after it, sees and stops everything it created — or never runs.
3. **The captured lifetime is the ownership token** (CLAUDE.md rule 21). A candidate, a dial and a ladder
   capture the lifetime that is current when they begin and carry it to their promotion; `PendingActivation`
   carries it to the activation. Nothing proves "the current lifetime" on another's behalf, so a stale
   promotion proves its own, ended, lifetime and stops.
4. **Nothing inside the fence suspends, blocks or writes.** Deriving the SAS and the initiator's `PAIR_REQUEST`
   write happen outside it; inside are assignments, task/coroutine creation and event emission. So End Session
   waits, at most, for an in-memory registration — measured with a test holding one open: End returned in
   0.5–1.1 ms (Android) / 2.2–3.6 ms (iOS), each including the hold's own release. Lock order on Android is
   `stateLock` → fence → slot/ledger monitors, and `beginShutdown` takes the manager's monitor → fence; no
   fenced step takes the manager's monitor or `stateLock`, so there is no cycle. The iOS fence is an
   `NSRecursiveLock`, because an activation runs inside the registration that triggers it.
5. **The keepalive belongs to one connection** (Android `ControlKeepalive`): `startKeepalive` records its owner,
   and `startClockSync` and every `PING` refuse a socket that is not it; `stop()` clears it. A late
   registration for an ended connection can no longer attach a clock loop or a `PING` to the next one. iOS's
   `sendPingAndAwait` refuses a socket that is not the active one, and **iOS `shutdown()` now joins the
   keepalive and clock-sync tasks**, as Android's already did — 5B.1 recorded that it did not. The read loop
   is joined on neither platform; the close ends it.
6. **iOS's ladder start is checked inside the reconnect actor.** `beginReconnect` proves the lifetime and then
   hops to `ReconnectController`; the manager actor is free during that hop, so `retireAuthority()` and
   `beginShutdown`'s `cancel()` can both land before `start` does, and a cancel that runs first cancels
   nothing. `start(admit:…)` evaluates the caller's lifetime check on the reconnect actor, as one step with the
   `cancel()` that ends a ladder: retirement happens before that cancel, so either the ladder started first and
   the cancel ends it, or `admit` is false and nothing starts — and a refused start cancels nothing a successor
   started. Every rung also re-proves the lifetime before dialling. Android has no such hop: its ladder starts
   synchronously inside the fence.

   *Integration note (3 December 2026, `security/integration-main`): `origin/main` made iOS's
   `ReconnectController` a lock-based class with a synchronous `start` (STATUS §4 problem 125), so the hop this
   point describes no longer exists. iOS now starts the ladder inside the lifetime's fence, exactly as Android
   does, and `start(admit:)` was not carried over; the guarantee is the same — retirement precedes
   `beginShutdown`'s `cancel()`, so either the ladder started first and the cancel ends it, or the fence refuses
   and nothing starts — and `PromotionShutdownRaceTests`' ladder hand-over case, held at `.reconnectStarting`,
   proves it. The exhaustion verdict is main's `commitExhaustion(run)` check, run inside the same fence.*

**Unchanged:** the wire and every vector; `SessionFsm` and `SessionGate`; ADR-031 §2 and §3; the 1 s bounded
courtesy `BYE`; the trusted-peer store — End Session still never touches it, and a revocation racing a
promotion still forgets the pin first; `ConnectionAdmission` and ADR-030's bounds.

**Measured** (JVM / macOS, real TLS 1.3 over loopback): with a promotion held at each point and End Session run
against it, `shutdown()` completed in 0–8 ms (Android) / 2–3 ms (iOS), nothing survived (no keepalive or
clock loop, no held `PING` or waiter, no live generation, no prompt; on Android also no active socket), and a legitimate session
started afterwards in a fresh lifetime authenticated normally with generation 1. Problem 158's measurements
were re-run unchanged (STATUS §4 problem 167 has the table).

**Residual, deliberately not changed:** a reconnect rung that has already passed its lifetime check when End
Session lands may finish its TCP/TLS connect; the candidate carries the retired lifetime, so it is refused
at promotion and closed — never promoted, nothing registered, nothing announced. And a pairing that both users confirmed in the same instant as End Session
can still write its pin before the read loop is stopped. Both humans compared and accepted the six digits, so
the pin is legitimate; the fence refuses the activation that would follow, and `SessionGate` maps a late
`PairingSucceeded` to nothing outside `PAIRING` (`vectors/session-gate/`, e.g. `pairing-succeeded-in-ending`). An effect a fenced step completed before End Session — `Connected`, say —
is not un-emitted; End Session retires that session and announces `LinkLost(USER_ENDED)` once, after it.

**Alternatives considered.** *Have `beginShutdown()` take `stateLock`:* rejected — it is a suspending `Mutex`,
and End Session's first step must not wait on whatever holds it; iOS's `retireAuthority()` cannot take actor
isolation at all. *Latch only `ControlKeepalive`:* rejected — it would close the observed hang and leave the
prompt, the events, the read loop, the activation and the ladder open. *Re-check the boolean before each
step:* rejected — a check followed by an act is the race (End lands between them), and a boolean that
`startListening` resets cannot tell a stale promotion from a live one.

## Amendment A2 — 3 December 2026 — a pairing completion belongs to its own exchange, and nothing inside the fence touches the network

Final security acceptance of Phase 5B.3; STATUS §4 problem 169. No wire change, no vector moved; `SessionFsm`,
`SessionGate` and the trusted-peer store are unchanged.

**1. A1 point 4 overstated what the fence excludes.** "Nothing inside the fence suspends, blocks or writes" is
true of suspension, of socket writes and of the network. It is not true of every blocking step. On Android the
slot decision runs inside the fence (`stateLock`, then the fence), and `CandidateGate.decide` reads the
trusted-peer store there: `byPeerId` re-proves the pin (SEC-007) and `permitsPairing` asks `all()` (ADR-030
Amendment A2). `FileTrustedPeerStore` serialises every call on its own monitor; a cold cache reads the store
file, and a concurrent `remember`, `touch` or `forget` holds that monitor across a temporary-file write and a
rename. So End Session's `retire()` can wait for a fenced decision that is itself waiting on **bounded local
storage access** — never on the network, never on the peer, never on a suspension. That is deliberate: the pin
re-proof must be atomic with the slot write, or a pin forgotten during the candidate's grace period could still
take the slot (SEC-007). On iOS both reads happen in `promote` before the fence, so nothing fenced touches
storage. The rule is therefore: *nothing inside the fence suspends, writes to a socket or touches the network;
the one blocking step it admits is bounded local storage access (Android's trusted-peer store, under that
store's monitor).* A1's measured End Session latencies (0.5–1.1 ms Android, 2.2–3.6 ms iOS) were taken with a
warm store and no concurrent store write; they do not bound a cold read or a racing pin write.

**2. The pairing-completion residual was described wrongly.** A1 said a pairing both users confirmed as End
Session lands "can still write its pin … the fence refuses the activation that would follow". The pin half is
right. The activation half was not. `succeedPairing` reset the **live** exchange, prompt, pairing mode and
deadline, announced `PairingSucceeded`, and activated the **live** `pendingActivation` through
`activateAuthenticatedSession()` — whichever promotion that belonged to. A completion can outlive its session:
on Android the local decision is applied on a launched coroutine, and on iOS the acceptor's completion runs
after its `PAIR_RESULT` write has suspended the actor. If End Session had run and a successor listening
lifetime had already begun a pairing of its own, the stale completion cleared the successor's prompt and
pairing mode, announced `PairingSucceeded`, and **authenticated the successor's unconfirmed pairing**
(`Connected`, generation 1) — the trust gate passed for a phone whose user had confirmed nothing. With End
Session alone it announced `PairingSucceeded` after End. On Android a stale *rejection* likewise cleared the
successor's pending activation, so the successor's own pairing could never complete. Reproduced on both
platforms against the unfixed sources before anything changed.

**The rule.** *A pairing completion settles only its own exchange, on its own connection, with its own
promotion's pending activation, in the listening lifetime that promotion began in.* `succeedPairing(socket,
exchange, peer)` and the shared-state half of `failPairing` run only through `ifPairingOwned`, which proves,
inside `pending.lifetime.ifLive` and therefore atomically with `retire()`: the live `pendingActivation` is this
socket's (the same object on Android; the same socket and lifetime on iOS), the socket is the active one, and,
for a success, the exchange is the live one. A success then calls `activate(pending)` directly, inside the fence
it already holds — it no longer re-reads the live pending activation. Anything else touches nothing and
announces nothing. A failure still writes its `ERROR` to, and ends, the connection it belongs to.

**Unchanged by design.** A mutually confirmed pairing persists its pin even when End Session or a successor
races its completion: both users compared and accepted the six digits, `PairingExchange` writes the pin before
the completion runs, and neither End Session nor this amendment touches the trusted-peer store. What is no
longer possible is for that completion to announce or activate anything in a session that is not its own. No
retired session can become active again. Problem 158's, 164's and 167's protections are unchanged, and their
regressions are green.

**Platform difference, recorded.** On iOS a stale rejection has no window — every `failPairing` caller reaches
it with no suspension since the check that led there — so the ownership proof in `failPairing` is a mirror
there, not a repair, and it has no iOS regression. Android's has one.

**Regressions.** `PairingCompletionOwnershipTest` (Android, 3) and `PairingCompletionOwnershipTests` (iOS, 2),
over real TLS 1.3 on loopback. Each parks a completion at a new test-only `LifecycleProbe` point
(Android `PAIRING_DECISION`, before the local decision is applied; iOS `pairingResultWritten`, after the pin and
the `PAIR_RESULT` write) while End Session and, where named, a successor pairing run; nil in production. Red
against the unfixed sources: Android 3 of 3 (`[PairingSucceeded, Connected]` in the successor;
`[PairingSucceeded]` after End; `[PairingFailed]` in the successor), iOS 2 of 2 (`[pairingSucceeded,
connected]`, the successor authenticated at generation 1 with its prompt and pairing mode cleared;
`[pairingSucceeded]` after End).

**Also accepted here.** A1's iOS ladder-exhaustion fence has no dedicated regression because the 120 s ladder
budget is not injectable. It is accepted as a documented limitation, covered by source review only.
