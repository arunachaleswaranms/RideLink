# ADR-012 — Peer identity is the SPKI SHA-256, not the certificate

**Status:** Accepted · 26 Aug 2026

## Context

The baseline documents referred to the pinned peer identity by two different names for the same
thing, and by one name for a *different* thing:

- `PROTOCOL.md` used `cert_fingerprint` in `HELLO`, `PAIR_REQUEST`, `PAIR_RESULT` and in the trusted-peer record;
- `ARCHITECTURE.md` §4 and `ADR-007` said "certificate SPKI fingerprint";
- `ARCHITECTURE.md` §11 said "certificate fingerprints → first 6 hex" in the redaction rules;
- the mDNS TXT record advertised `fp6`, "first 6 hex of TLS cert fingerprint".

Those are not synonyms. A certificate fingerprint is a hash over the whole DER certificate —
serial number, validity window, subject, signature and all. An SPKI fingerprint is a hash over
just the SubjectPublicKeyInfo, i.e. over the public key. They differ in exactly the case that
matters: **the same key wrapped in a newly generated self-signed certificate.**

Self-signed identity certificates get regenerated for ordinary reasons: a validity window
expires, the DER encoder changes, the app is reinstalled while the Keystore/Keychain key
survives, a bug fix changes a field. If the pin is over the certificate bytes, every one of those
turns a trusted phone into an unknown peer demanding a fresh SAS confirmation mid-ride — and
worse, trains the user to accept re-pairing prompts, which is precisely the reflex a MITM needs.

## Decision

There is **one** durable identity value, one name for it, and one place it is pinned.

```
identity_spki_sha256  =  "sha256:" ‖ lowercase_hex( SHA-256( DER SubjectPublicKeyInfo ) )
```

64 hex characters after the prefix. It is the hash of the long-term identity **public key**, not
of any certificate that wraps it.

Applied everywhere, with no remaining alias:

| Surface | Field / behaviour |
|---|---|
| `HELLO`, `HELLO_ACK` | `identity_spki_sha256` (advisory; cross-checked against the TLS certificate, mismatch ⇒ `ERROR/identity_mismatch`) |
| `PAIR_REQUEST`, `PAIR_RESULT` | `identity_spki_sha256` |
| Trusted-peer record | `{ peer_id, identity_spki_sha256, display_name, paired_at, last_seen_at }` |
| Reconnect validation | compare computed SPKI hash against the stored pin; nothing else is pinned |
| Bulk transfer connection | pinned to the same `identity_spki_sha256` as the control connection |
| Logs / diagnostics | `identity_spki_sha256` → first 6 hex, by construction |
| mDNS TXT | **absent entirely** — see ADR-002 Amendment A1 |
| Vectors | `protocol/vectors/identity/` |

The name `cert_fingerprint` is retired. It described the value inaccurately, and an inaccurate
name for a security-critical field is a latent bug: an implementer who reads `cert_fingerprint`
and hashes the certificate produces something that interoperates until the day a certificate is
re-issued.

### Validation semantics

Trust is a property of the key. The certificate is validated for *structure* — well-formed DER,
self-signature verifies, within its validity window — but its serial, subject, validity dates and
whole-certificate hash are **not** pinned.

| Event | SPKI | Result |
|---|---|---|
| Certificate regenerated around the same identity keypair | unchanged | **Still trusted.** Silent connect. Logged at info as a re-issue, with the first 6 hex of the SPKI hash |
| Identity keypair changed | different | `ERROR/pin_mismatch`. An unknown peer, regardless of what else matches. Never auto-re-paired |
| Certificate expired or not yet valid | any | `ERROR/certificate_invalid` — a distinct code, so a device clock problem is not reported to the user as an attack |

Recovery from a genuine key change is explicit and user-driven: forget the peer, pair again, fresh
SAS on both screens. There is no signed key-rotation message in V1, and PROTOCOL §12 lists it as
reserved rather than planned. Identity certificates are issued with a 10-year validity window so
that expiry never masquerades as rotation.

## Consequences

- Certificate re-issuance is a non-event, so nothing trains the user to click through a security prompt.
- A different key always fails the pin. The security property that actually matters is unchanged and now stated in terms of the thing it protects.
- One name, everywhere, matching what the bytes are. A reviewer can no longer be misled by the field name.
- Certificate *revocation* is not expressible — there is no mechanism to distrust a key while keeping the peer. With two devices and a "forget peer" button, that is adequate.
- Because the certificate's validity window is not pinned, an attacker who obtains the private key is not locked out by certificate expiry. That is already true of any pinned-key scheme, and the threat model here (a passive or active attacker on the same Wi-Fi, no key extraction from Keystore/Keychain) does not cover key theft. Recorded rather than implied.
- Log output changes: `identity_spki_sha256` truncated to 6 hex is still enough to correlate two log lines and far too little to identify a device off the network.

## Alternatives considered

| Option | Rejected because |
|---|---|
| Pin the whole-certificate SHA-256 | Breaks trust on ordinary certificate re-issuance, and teaches the user to accept re-pair prompts — the exact reflex an attacker wants |
| Pin both, accept if either matches | The weaker check wins, so it is equivalent to pinning SPKI while carrying twice the state |
| Pin the raw public key bytes instead of the SPKI DER | SPKI includes the algorithm identifier, so the same raw bytes cannot be reinterpreted under a different algorithm. Cheap, standard, and one less thing to reason about |
| Keep the name `cert_fingerprint` and document that it means SPKI | A security field whose name contradicts its content. Rejected outright |
| Use a certificate subject / CN as identity | Attacker-chosen, unauthenticated, meaningless in a self-signed world |

## Amendment A1 — 19 October 2026 — *Forget peer* is a user-visible control, and it cannot be bypassed

*Point 2's "a removal that cannot be made durable throws and leaves the record trusted" is superseded by
Amendment A10 (memory first, as Amendment A4 point 5). Point 4's absent-pin rule is narrowed by Amendment A10
point 3.*

**Found on two physical Android phones** (Phase 9B-A full qualification; STATUS §4 problem 126;
[evidence](../PHASE9BA_ANDROID_ANDROID_FULL_QUALIFICATION.md#13-defects-found-in-this-run)). The
decision above makes "forget the peer, pair again, fresh SAS on both screens" the **only** recovery
from a genuine key change or `pin_mismatch`, and this ADR's own consequences lean on "a 'forget peer'
button". Neither app had one. `SessionCoordinator.forgetPeer` existed on both platforms, and nothing in
production called it. The only recourse was clearing app data, which also destroys this phone's own
identity, and fresh-pairing qualification (TEST_PLAN I-02, I-16, I-20) could not run. Nothing in the
decision above changes. This amendment says how the forget is offered and what it must guarantee.

### Decision

1. **A deliberate, confirmed control on both platforms.** A *Paired phones* section lists every
   trusted record by display name and the pin redacted to 6 hex (ARCHITECTURE §11). *Forget* opens a
   confirmation that says the next connection will show a six-digit code to compare and confirm
   again, that the other phone should forget this one too, and that this phone's identity, music and
   settings are not changed.
2. **It removes one record and nothing else.** `TrustedPeerStore.forget(peer_id)` removes that
   `peer_id`'s pin. It never touches another peer's record, the Keystore/Keychain identity, the local
   `peer_id`, the library or settings; the store has no path to any of them. A removal that cannot be
   made durable **throws** and leaves the record trusted, in memory and on disk. iOS's `forget` used to
   be `try?`, so a failed write was silently reported as a forget; it now throws, like Android's.
3. **Only in `IDLE`** (`ForgetPeerPolicy`, mirrored on both platforms). The coordinator refuses the
   forget in every other status (`REFUSED_SESSION_ACTIVE`), and the UI disables the button and says
   why, using the same policy. Of the two designs the brief allowed, this one is chosen over "forgetting the
   connected peer ends the session" because:
   - a session has exactly **one** end path, ADR-026's `SessionCoordinator.retireSession` (CLAUDE.md
     rule 21). A forget that ended the session would be a second way in, and from `DISCOVERING`,
     `PAIRING` and `CONNECTING` there is no `UserEnded` edge to reuse, so the forget would have to
     invent one. The user already has *End session* and *Stop searching*;
   - `IDLE` is the only status in which no control plane belongs to the current session: nothing is
     listening, dialling, reconnecting, pairing or authenticated. `ENDING -> IDLE` is reached only
     after the teardown owner has awaited `ControlSessionManager.shutdown()`;
   - it also resets `connectAttempted`, so the next *Find other phone* re-dials and meets the code.
     A forget from `DISCOVERING` would leave that latch set, and nothing would re-dial;
   - forgetting a live session's peer is not a recovery scenario. `pin_mismatch` never
     authenticates, so a live session is by definition one whose pin matched.
4. **The trust gate re-asks the pin, serialised with the forget.** `PeerTrust.decide` runs inside
   the `HELLO` exchange, and the connection is promoted only after duplicate resolution's 300 ms grace
   period. A forget landing in between was silently overruled: the stale `Trusted` verdict passed
   the gate. Now `promote` re-reads the stored pin for a `Trusted` verdict (`PeerTrust.recheck`):
   - absent means `PairingRequired`, so PROTOCOL §4.5's code is shown, never a silent connect;
   - equal means `Trusted`;
   - different means `pin_mismatch`, refused exactly as the handshake would have refused it.

   The re-check and the trusted path up to `activateAuthenticatedSession` run without suspending.
   On Android they run under the monitor that `TrustRevocationGate.forget` takes. On iOS they run on
   the `ControlSessionManager` actor that `forgetTrustedPeer` is isolated to. So a forget lands either
   before the re-check, which sends the peer to the code, or after an activation. Point 3 makes the
   second case impossible in a live session. The tail of a retiring session (`CancelDiscovery` reaches
   `IDLE` before its teardown finishes) is closed by `shutdown()` before any successor starts, as
   rule 21 already requires.
5. **No other trust cache exists to go stale.** The pin is read from the store at both points. The
   UI's list is a projection refreshed after every coordinator write, and nothing reads trust from
   it. `SessionGate` decides from events, and `PeerTrusted` is emitted only after the re-check. Each
   step of the reconnect ladder is a fresh dial with a fresh handshake read.

### What it does not do

- **Forgetting is local.** If only this phone forgets, the other phone still holds a valid pin for
  this phone's unchanged key. It therefore passes its *own* trust gate silently, while this phone
  shows the six digits and, since nobody on the other side is ever asked to confirm, never
  authenticates. This fails closed, and no wire change is made to "tell" the other phone, which would
  need an authenticated message from a peer that is no longer trusted. The confirmation and the
  TEST_PLAN procedure say to forget on both phones.
- **It does not end an authenticated connection.** It cannot meet one, by point 3.
- **No wire change, and no vector moved.** `recheck` is the pin half of `decide`, already pinned by
  `vectors/identity/`. It is exhausted by unit tests on both platforms, including against `decide`
  itself.

### Verification

- `ForgetPeerTrustGateTest` (Android, `:network`) and `ForgetPeerTrustGateTests` (iOS,
  `RideLinkPlatform`) use real managers over real loopback TLS 1.3, with a store that runs the
  forget the instant the handshake's own lookup has returned the pin. In those tests:
  - the raced connection shows the code and pairs afresh only after both users confirm;
  - one-sided trust never authenticates the phone that forgot;
  - a pin replaced in the window is `pin_mismatch`.

  On both platforms, three of the four cases fail against the unamended `promote`. The fourth (both phones
  forgot before dialling) is the normal path and passes either way.
- `SessionCoordinatorForgetPeerTest` (Android, `:app`, real coordinator) proves four things:
  - only the selected record goes and the identity prefix is unchanged;
  - the forget is refused in `DISCOVERING`, `PAIRING`, `CONNECTED`, `RIDE_ACTIVE` and
    `RECONNECTING`, with nothing changed and nothing torn down;
  - *End session* then reaches `IDLE` through `TeardownComplete`, after which the forget succeeds;
  - a persistence failure reports `FAILED` and keeps the phone listed.

  The iOS app target has no test bundle, so its coordinator is covered through the shared
  `ForgetPeerPolicy` and `UiPresentation` tests only.
- **Physical:** pending. See TEST_PLAN's problem 126 section for the I-02/I-16 procedure.

## Amendment A2 — 21 October 2026 — a forget admitted in `IDLE` cannot act inside a newer session

**Found by independent review of PR #27** (the Amendment A1 change, before merge). Amendment A1
point 4 says a forget that lands after an activation is impossible "in a live session" by point 3.
On iOS that did not hold. `SessionCoordinator.forgetPeer` read `ForgetPeerPolicy` on the main actor
and then awaited `ControlSessionManager.forgetTrustedPeer`, which is a hop to another actor. The main
actor is free during that hop, so *Find other phone* can start a session in it. That session can
dial, read the pin, pass the trust gate and authenticate before the forget's write is scheduled, and
the write then removed a **live** session's pin. A scratch reproduction against the unamended
PR #27 head (`bcc2d75`) showed exactly that: status `CONNECTED`, pin gone. Android was not affected.
Its `forgetPeer` reads the policy and writes under `TrustRevocationGate`'s monitor in one
non-suspending call, and both it and *Find other phone* are UI-thread click handlers.

### Decision

1. **A forget is admitted by one idle period, and a session start spends it.** iOS's
   `ForgetPeerFence` counts session starts. `forgetPeer` takes a `ForgetPeerAdmission` in the same
   synchronous step as its policy read. `beginDiscoverySession` calls `sessionBegan()` in the same
   synchronous step as `IDLE -> DISCOVERING`, before any of the new session's work.
2. **The check and the write are atomic.** `ControlSessionManager.forgetTrustedPeer` now requires the
   admission and runs the store write under the fence's lock only if no session has begun since. It
   returns false otherwise, and the coordinator reports `refusedSessionActive` with nothing changed.
   A `sessionBegan()` that arrives while a write is in progress waits for it, so that write is
   ordered before the session and the session's handshake reads a store without the pin. There is no
   third order.
3. **Nothing else moves.** A refused forget ends nothing, so `retireSession` stays the one teardown
   owner (ADR-026, CLAUDE.md rule 21). The forget is still offered only in `IDLE`. The A1 re-check in
   `promote` stays as the defence for a handshake already in flight. No wire change, and no vector
   moved.
4. **Android is not mirrored, deliberately.** It has no suspension to fence. A test holds
   `forgetPeer` to a non-suspending function type, so making it `suspend` fails to compile there
   first.

The lock is held across one atomic file replace of the trusted-peer list. `sessionBegan()` can wait
on it only when a session is started during the write itself. An actor or an `await` there would
re-open the window the fence closes, because the start must be synchronous with the transition.

### Recovery from `pin_mismatch` through the available UI

The review also asked for a test of recovery from `pin_mismatch` through the controls the app actually
offers. The session button's mapping moved from `MainScreen` (untestable, since the app target has no
test bundle) to `UiPresentation.sessionAction` (unchanged), so the test drives the production mapping.
The recovery is:
1. A refused handshake leaves the phone in `DISCOVERING`. `SessionGate` turns `.handshakeRefused`
   into `pairingRejectedOrTimeout` from `PAIRING`, and into nothing from `DISCOVERING`.
2. *Stop searching* is the button offered there, and *Forget* is disabled with its reason.
3. *Stop searching* reaches `IDLE`, where *Forget* is enabled and succeeds.
4. *Find other phone* then meets the new key as a first meeting, confirmed on both screens.

### Verification

- `ForgetPeerSessionRaceTests` (iOS, `RideLinkPlatform`), with real managers over real loopback
  TLS 1.3, and the coordinator's statements performed in the coordinator's own order:
  - **the review's race:** forget admitted in `.idle`, then a session started and authenticated
    silently on the pin, then the write. The write is refused, the pin is intact, and the session
    stays `CONNECTED`;
  - **the legitimate order:** written before the session began, the session shows the code and
    never connects silently;
  - **at the lock:** a session start issued while a write is in progress waits for it (absence
    proved over 300 ms), then every earlier admission is spent;
  - the fence admits only in `.idle`;
  - **`pin_mismatch` recovery end to end:** a reinstalled phone B (same `peer_id`, new key) is
    refused. *Stop searching* reaches `.idle`, *Forget* succeeds, and *Find other phone* pairs the
    new key only after both users confirm.
- `SessionCoordinatorForgetPeerTest` (Android, real coordinator):
  - the same `pin_mismatch` recovery through `sessionAction`, `cancelDiscovery` and `forgetPeer`;
  - the non-suspension pin.
- **Not covered:**
  - the iOS app-target coordinator still has no test bundle. Its two statements (`admit` beside the
    status read, and `sessionBegan()` beside the transition) are performed by the test in the same
    order, not executed from the coordinator itself.
  - **Physical:** pending.

## Amendment A3 — 29 November 2026 — who asked decides what a refused handshake means (Phase 3B security policy, Decision 1)

**Approved by the product owner** after the Phase 3B acceptance review (options (b) and (c) of its
Decision 1). ADR-012's decision stands exactly as written: a different key fails the pin, is never
auto-re-paired, and reaches the user as a security warning. What this amendment decides is something
ADR-012 never said — **which refusals may reach the screen, and how often** — because ADR-030 made it
cheap for any host on the Wi-Fi to cause one.

**The defect it closes** (STATUS §4 problem 146's residual, pre-existing since Phase 1b). An inbound
`HELLO` refused while nothing held the session slot raised the same `HandshakeRefused` event as this
phone's own refused dial. That event is a security alert, and in `PAIRING` the trust gate maps it to
`PairingRejectedOrTimeout`. So any host could put an alert on screen as often as it liked during
discovery and reconnection, and — in the window between this phone selecting a peer and its own dial
landing — knock the session out of `PAIRING`, no knowledge required (a malformed `HELLO` is enough).

**Decision.**

1. **Origin is part of the event.** This phone's own dial being refused is
   `HandshakeRefused` — the user's own attempt failed, against the peer it meant to reach. A connection
   that *reached* this phone being refused is `UnsolicitedHandshakeRefused`. Both carry the PROTOCOL
   §4.6 code; both still send the peer its `ERROR` and close.
2. **An unsolicited refusal never changes session state.** The trust gate maps it to no transition in
   every status (ADR-019 Amendment A3). It cannot end a pairing, a dial in flight, discovery, or a
   reconnect. The same now holds while a pairing holds the slot — ADR-030 Amendment A1's quiet path is
   subsumed: the refusal is reported, and still cannot move anything.
3. **At most one unsolicited alert per class per discovery session.** Every unsolicited refusal is
   logged and counted (`suppressedUnsolicitedAlerts`); only the first of each class in a discovery
   session reaches the screen. A dismissal does not re-arm the latch; a new discovery session (Start,
   or Retry out of `DISCONNECTED`) does.
4. **Suppression never hides a trusted-peer security failure.**
   - `pin_mismatch` — a stored peer's `peer_id` with a different key — is a **class of its own**. A
     stranger's malformed, `certificate_invalid` or `identity_mismatch` `HELLO` spends only the other
     class, so it can never use up the one alert a trusted-identity mismatch is owed.
     `identity_mismatch` is deliberately *not* in the trusted class: it says a `HELLO` contradicted its
     own certificate, which any host can produce, so it would let a stranger silence the real warning.
   - A `pin_mismatch` on screen is **never replaced** by a lesser alert — not an unsolicited one, not
     this phone's own refused dial, not a failed pairing. Only the user's dismissal, or another
     `pin_mismatch`, removes it.
   - Solicited refusals — this phone's dial to the peer it selected, every reconnect attempt — are
     surfaced exactly as before, every time, and still end `PAIRING`. A `pin_mismatch` on the intended
     peer is therefore always shown.
5. **Admission refusals stay silent** (ADR-030 rule 30): an inbound connection refused before its
   handshake is judged — bounds, rate limit, an unknown identity on a phone that already trusts a
   peer (ADR-030 Amendment A2) — raises nothing.

The rules are pure and mirrored — `core.security.SecurityAlertGate` / `RideLinkCore.SecurityAlertGate`
— and pinned by the `security_alerts` rows of `protocol/vectors/connection-admission/`. The coordinators
only route events into it. **No wire change**: no message, field or code moved.

**What a stranger can still do:** put at most two alerts on screen per discovery session (one per
class), the second only by presenting a stored peer's `peer_id` — which is exactly the case the user
must hear about. Repeats are visible in diagnostics as a count, never as alerts.

**Regressions** (both platforms): `ExplicitPairingModeTest[s]` — an inbound malformed `HELLO` while
this phone's own dial is in flight leaves the FSM in `PAIRING` and the real first meeting completes; an
impostor's `pin_mismatch` during a reconnect leaves `RECONNECTING` alone, is reported with its code,
and the real peer reconnects. `SessionCoordinatorSecurityAlertTest` (Android; iOS has no app test
bundle, so its coordinator only wires the shared gate) — one alert per discovery session, a stranger's
refusals never hide a `pin_mismatch`, nothing lesser displaces it, and this phone's own refused dial
still ends `PAIRING`. Turning inbound refusals back into `HandshakeRefused` turns 6 Android / 5 iOS of
these red.

## Amendment A4 — 29 November 2026 — a trusted phone can be forgotten, and forgetting it is real (SEC-007)

*Point 1's "whenever a trusted phone is stored" and point 2's coordinator wiring (a forget ending a connected or
reconnecting session) are superseded by Amendment A10: Forget is offered in `IDLE` only, as Amendment A1 point 3
decided, and the control-plane revocation is kept without a production caller.*

ADR-012 has always said a changed key is resolved by "an explicit forget, which is a user action", and
both coordinators have carried a `forgetPeer` since Phase 1b — with **no UI that reached it, a store
that swallowed a failed write, and nothing that touched a session the forgotten phone still held**. So a
user whose pillion reinstalled saw "forget this phone and pair again" with nothing to tap, a lost or
compromised phone stayed trusted for ever, and the one code path that did forget was unsafe in three
ways. This amendment makes the forget the decision ADR-012 already assumed it was. Nothing about the pin
itself changes: a different key is still `pin_mismatch`, never replaced, never auto-re-paired.

**Decision.**

1. **The user action.** Android and iOS show **Paired phones** whenever a trusted phone is stored: every
   record (several are possible since ADR-030 Amendment A2), named by the name that phone reported (A5)
   beside the key's 6-hex fingerprint, each with **Forget**, which asks for confirmation and states the
   consequences. Nothing else — music, the transfer cache, settings — is touched.
2. **Order: the pin first, then the sessions.** `TrustedPeerStore.forget` removes the record from what
   this process trusts **first and unconditionally**, and only then persists. Then the control plane's
   revocation (Android `PeerRevocation`, reached as `controlSessionManager.revocation`; iOS
   `ControlSessionManager.revokePeer`) ends what that phone still holds:
   - its **authenticated connection** — `BYE user_ended` to the peer, then ended locally exactly as a
     peer's `BYE` is: one `LinkLost(BYE)` naming the retired authentication generation. Every subscriber
     already retires a session through that boundary, so voice stops, the bulk listener closes, every
     bulk token dies with its generation (ADR-023), the active download fails and its `.part` is deleted,
     and the session FSM goes to `ENDING` — a deliberate end, never a reconnect;
   - the **listening lifetime** it owns while its link is down (`RECONNECTING`) — reported as
     `OWNS_LIFETIME`, and the coordinator ends the session exactly as a user's End does
     (`endSession()`: `ENDING`, the ADR-026 teardown, whose `shutdown()` stops the reconnect ladder);
   - and nothing more is promoted in that lifetime, so the forgotten phone cannot slip back in while the
     session tears down.
3. **A stale pin decision cannot take the slot.** The pin is decided during `HELLO`; promotion follows a
   300 ms grace period. Promotion now **re-proves** the stored pin under the same lock (Android
   `stateLock`, iOS actor isolation with no suspension) that `revokePeer` takes. Because the store forgets
   before `revokePeer` runs, every candidate either took the slot before the revocation — and is ended by
   it — or meets a store without the pin and is refused `untrusted_peer`.
4. **Nothing in flight can restore a revoked pin.** The one refresh path (`PairingSucceeded`'s
   `last_seen_at`, consumed asynchronously on Android) used `remember`, which re-created a record the user
   had just forgotten. It is now `TrustedPeerStore.touch`, which refreshes only a record that still pins
   that exact key and **never creates one**. `PairingExchange` remains the only writer of a new pin, and it
   writes only after both users confirm the six digits.
5. **Persistence is reported, never assumed.** `forget` returns `FORGOTTEN`, `NOT_STORED` or
   `NOT_PERSISTED`. `NOT_PERSISTED` means untrusted *now* but the file still names the phone, so a
   restart could trust it again; the UI says exactly that and offers **Try again**, and a retry rewrites
   the file even though memory already forgot. Any later successful write also drops it. iOS keeps
   SEC-006's rule: with the backup exclusion unavailable, a forget rewrites the file from what it already
   held minus the peer — adding nothing — and reports `NOT_PERSISTED` only if even that write fails.
6. **The last phone forgotten restores first meeting.** With no record stored, `PairingPermission`
   (ADR-030 Amendment A2) needs no pairing mode, exactly as for a new install. With others stored, a
   forgotten phone is an unknown identity and needs **Pair a new phone**.
7. **Recovery is revoke, then six digits.** After a reinstall or key change: forget the phone (on both
   phones, which the confirmation text says), then pair; the fresh exchange writes a fresh pin. A phone
   forgotten on one side only and still trusting the other is offered the six digits — it is **never** a
   silent connect — and nothing is written until both users confirm.

**No wire change**: `BYE user_ended` and `ERROR untrusted_peer` are existing values. The session FSM and
`SessionGate` are unchanged — a revocation is the existing `LinkLost(BYE)` route.

**Regressions.** `PeerRevocationTest` / `PeerRevocationTests` (6 each, real TLS 1.3): forgetting a
connected phone ends its session on both phones with the retired generation named and no live generation
left, and it cannot reconnect in that lifetime or the next; forgetting the last phone restores first
meeting and re-pairing needs the six digits; a phone forgotten on one side is offered six digits, never a
silent connect; a pin forgotten between handshake and promotion cannot take the slot; forgetting the owner
of a reconnecting session reports it and refuses its reconnect; forgetting a phone that owns nothing
changes nothing.
`TrustedPeerPersistenceTest` / `TrustedPeerRevocationStoreTests`: one forgotten and the rest kept across a
restart, the last forgotten, a write failure reported and retried, `touch` never restoring, the recovery
path. `SessionCoordinatorSecurityAlertTest` (Android): the outcome reaches the caller, the list updates,
and a `PairingSucceeded` consumed after the forget does not bring the pin back. Every one failed against
the pre-change behaviour restored by mutation (TEST_PLAN "Phase 3C security additions").

STATUS §4 problems 148 (this amendment) and 149 (A5).

**Residual risks.** (a) Revocation is local: the forgotten phone still trusts this one until its own user
forgets it; it can reach the six-digit prompt (no pairing mode needed only if this phone has nothing else
stored) but can never complete without both users. (b) `NOT_PERSISTED` followed by a crash before a retry
leaves the pin on disk; the UI says so. (c) The iOS coordinator and its view live in the app target, which
has no unit-test bundle (a limitation STATUS already records); the iOS decisions under them are tested in
`RideLinkPlatform`, and the coordinator's `forgetPeer` mirrors Android's tested one line for line. (d) The
coordinator's `endSession()` for a reconnecting owner is exercised by reading the code and by the FSM's
existing `RECONNECTING --UserEnded--> ENDING` coverage, not by a dedicated test.

**Implementation note (Android).** `ControlSessionManager` sits exactly at detekt's `LargeClass` ceiling
(STATUS §4 problem 18, whose `PairingController` split belongs in a refactor-only change), so revocation is
the separate `PeerRevocation` class, reached through an extension property, and reads the manager's
session state under its `stateLock` through members widened from `private` to `internal`; the lifetime flag
and the promotion re-check live in `CandidateGate` beside the rest of lifetime admission. No threshold moved.

## Amendment A5 — 29 November 2026 — a display name is untrusted text, and is shown as such (SEC-009)

ADR-012 already says a certificate subject is "attacker-chosen, unauthenticated, meaningless". The same
is true of `PAIR_REQUEST.display_name`, but it went to the six-digit prompt, the stored record and the UI
**verbatim**: a peer could send line breaks to push the digits off the card, RLO/LRI controls to make text
render reversed (including text posing as digits), invisible characters to make two names look identical,
or 200 KiB of text to every place the name is stored or drawn.

**Decision.**

1. **One pure, mirrored rule**, `DisplayNamePolicy.sanitize` (`core.security` / `RideLinkCore.Security`),
   pinned by the new generated set `protocol/vectors/display-name/` (60 rows), applied over Unicode
   **scalar values** — the one measure the JVM, Swift and Python agree on:
   1. tab, CR, LF, VT, FF, NEL, LS, PS and the Unicode space separators become one ASCII space;
   2. removed: C0/C1 controls and DEL; every bidi embedding, override, isolate and mark (U+061C,
      U+200E–F, U+202A–E, U+2066–9); zero-width and invisible format characters (U+00AD, U+180E,
      U+200B, U+2060–4, U+206A–F, U+FEFF); Hangul fillers; interlinear annotation marks; the tag block
      U+E0000–7F; surrogates; U+FFFE/U+FFFF. **ZWJ and ZWNJ are kept** — Persian, Indic scripts and
      emoji need them — as are every script, combining marks, emoji, variation selectors and private use;
   3. NFC;
   4. runs of spaces collapse, leading and trailing spaces go;
   5. at most **64 scalars** (≤ 256 bytes of UTF-8); a longer name keeps 63, drops a dangling space/ZWJ/
      ZWNJ and ends in "…" so the cut is visible. Empty stays empty and the UI shows a neutral label.
   An explicit code-point list rather than a Unicode-category lookup, because category tables move with
   the Unicode version, which differs between the JDK, iOS and Python, and a name must sanitise
   identically on both phones.
2. **Where.** At the one place a peer-chosen name enters (`PairingExchange.onPairRequest`), so the prompt,
   the stored record and any log line see the same text; and again when a stored record is read or
   written, so a name stored before this rule is shown by it. `HELLO.display_name` is sent but never read
   by a receiver, on either platform.
3. **How it is shown.** The pairing card reads "Name reported by the other phone: …" — one line, clipped —
   and says that any phone can report any name and only the six digits show which phone this is. Paired
   phones shows the name beside the key fingerprint.
4. **It is never a signal.** No authentication, authorisation, pairing or admission decision reads a
   display name; the six-digit flow is unchanged.

**No wire change**: the field, its type and its position are unchanged; what a receiver *does* with it is
local. **Residual:** confusable *letters* (Cyrillic "а" for Latin "a") are not folded — doing so would
damage legitimate names, and the name is labelled as unverified precisely because a lookalike is
possible; the six digits and the key fingerprint are what identify a phone.

## Amendment A6 — 1 December 2026 — revocation never waits on the phone it revokes (Phase 4A N2, SEC-007)

*Integration note (Amendment A10): point 4 is met on Android by `origin/main`'s form of the same fix (STATUS §4
problem 123) — an `IOException` from the `PONG` write is caught and retires that connection through
`endConnection`, and cancellation still propagates — rather than by a bare `runCatching`. Point 5's coordinator
half (ending the reconnecting session) is superseded by Amendment A10, because a forget is offered in `IDLE`
only; the control plane still reports the lifetime the peer owns.*

**Context.** Amendment A4's revocation wrote `BYE user_ended` **first** and ended the connection only once
the write returned, with no deadline on either platform. A forgotten phone running modified software with
its original key — the case revocation exists for — only had to stop reading. Reproduced on Android with a
trusted real-TLS peer that floods `PING`s and reads nothing: 15 s after `forget` + `revokePeer` the phone was
still `CONNECTED` with its authentication generation live, and with it voice, transfers and bulk tokens; and
since the session runtime joins the revocation before `shutdown()`, End Session could not finish either
(rule 21). iOS awaited the same write — an actor re-entrancy point, so for as long as the peer withheld its
reads every frame it sent was still read as authenticated.

Fixing it exposed two more defects on Android that the old order had hidden:

- **`ControlSocket.close()` itself blocked behind a stalled write.** A TLS close writes its `close_notify`
  first, and Conscrypt's engine socket writes it through the same transport write lock an application write
  holds. Measured with Conscrypt 2.6.3 (the provider the JVM suite uses): with a writer stalled by a
  non-reading peer, `close()` — and `setSoLinger(0)` + `close()` — stayed blocked past 3 s on accepted and
  dialled sockets alike, while `shutdownOutput()` returned in 1–2 ms and failed the stalled write with
  `EPIPE`. So "close the socket to end the write" — the obvious deadline — would itself have hung, and it is
  what kept `shutdown()` (End Session) open against a non-reading peer even before revocation was involved.
- **A `PONG` write on the read loop was the one control write not caught.** Closing a socket under it threw
  out of the read loop into the application scope, which has no handler — on Android, a process crash.

**Decision.**

1. **Authority first, courtesy second.** Revocation claims the connection (unchanged, under the lock
   promotion decides under), **retires it at once** — the same `endConnection` a peer's `BYE` takes, with
   `LinkLost(BYE, retiredGeneration)` and everything that hangs off it — and only then offers `BYE`. The
   socket stays open for that courtesy alone: everything read from it from that instant fails the
   generation gate or the `socket !== activeSocket` check and is dropped unanswered. iOS retires with no
   suspension between the claim and the retirement.
2. **`BYE` is best effort with a deadline that actually ends the write.** `writeFinalFrameAndClose`
   (Android `ControlSocket`, iOS `ControlConnection`) races the write against `BYE_FLUSH_DEADLINE_MS` /
   `byeFlushDeadlineMs` = **1 s** and closes the connection on success and on the deadline; the write is a
   child that is joined after the close has ended it, so nothing outlives the call (rule 21). It is **not**
   cut short by the caller's cancellation (Android `NonCancellable`; iOS an unstructured task that is
   awaited): a revocation's own `LinkLost(BYE)` starts the teardown that cancels it, so a cancellable `BYE`
   would leave even a reading peer with a bare close — see the review follow-up below. The deadline is what
   bounds it, and teardown joins it. A `BYE` is a few hundred bytes, so a reading peer takes it at once
   **unless other writes are queued ahead of it** (a manifest burst over a slow link): then a cooperative
   peer can miss it too and sees the connection close instead, runs its own link-loss handling, and is
   refused at the trust gate. That is the accepted cost of the bound — an unbounded `BYE` let a peer that
   had stopped reading hold revocation and End Session indefinitely. `shutdown()`'s `BYE` uses the same
   helper.
3. **Closing never waits on the peer** (Android). `ControlSocket.close()` shuts the TCP output down beneath
   TLS before the TLS close: that takes no lock, queues a FIN after every byte already written, and fails a
   stalled write at once. The peer sees end-of-stream without a `close_notify`; Conscrypt readers return
   `read() == -1` either way (measured), Network.framework reports a closed connection either way, and every
   protocol on these sockets is length-delimited, so truncation is detected above TLS. This also bounds the
   bulk transport's `close()`/`cancelActive()` that end a revoked peer's transfers. iOS needs no counterpart:
   cancelling an `NWConnection` completes its pending sends with an error (measured: the flooding peer's
   own blocked sends returned once its connection was closed).
4. **The read loop's `PONG` write is caught**, like every other write the manager makes.
5. **A link lost between the claim and the retirement** is reported as the lifetime the peer still owns
   (`OWNS_LIFETIME` / `.ownsLifetime`), so the coordinator ends the reconnecting session rather than leaving a
   revoked peer's reconnect ladder running.

**Measured** (non-reading trusted peer, real TLS 1.3, both platforms, same tests before and after):

| | Before | After (Android / iOS) |
|---|---|---|
| Session retired after `revokePeer` starts | never (still `CONNECTED`, generation live) | 17 ms / 20 ms |
| `revokePeer` returns | never (Android: JUnit's 90 s bound; iOS: not within 5 s) | 1 009 ms / 1 019 ms |
| End Session (`shutdown()`) returns | never | 1 014 ms / 1 015 ms |
| Revocation racing `shutdown()` | never | 1 006 ms / 1 007 ms |
| Forget not persisted (`NOT_PERSISTED`) + revoke | never | ends within the deadline |

**Considered and not taken.** Refreshing keepalive liveness only on a `PONG` that answers an outstanding
`PING` (the review found any plausible `PONG` accepted, on both platforms). It is not needed for
revocation — retirement no longer waits on the keepalive or on anything the peer sends — and changing it is
a keepalive redesign this amendment is not. Recorded in STATUS §4 with the Android keepalive's own wedge
behind a stalled write (its `PING` write sits outside its timeout), which likewise does not involve
revocation any more.

**Not changed.** The trust store, `ForgetOutcome`, backup exclusion (SEC-006), promotion's re-proof, the
six-digit re-pairing path, the `BYE` frame and its reasons. **No wire change.**

**Pinned by** `NonCooperativeRevocationTest` / `NonCooperativeRevocationTests` (five each: retired before the
`BYE`, ends within the deadline; not persisted yet revoked; racing `shutdown()`; End Session; and a reading
peer still receiving its `BYE` when the revocation is cancelled inside its own `LinkLost`) plus the existing
`PeerRevocationTest[s]`. Mutation checks: writing `BYE` before retiring, or removing the `PONG` guard, each
turns these tests red (Android); making the `BYE` cancellable again turns the last case red on both
platforms (iOS 3 of 3 runs); restoring Conscrypt's plain `close()` hangs them (the before run).

**Review follow-up (same day).** An independent review of this amendment found the regression the last test
now pins: the first version closed the connection *on cancellation*, and in production the revocation's own
`LinkLost(BYE)` moves the session to `ENDING`, whose teardown cancels the very work the revocation runs in —
so a phone that was reading could lose its `BYE` to a bare close and reconnect instead of ending, which the
old order never did. Fixed as Decision 2 now reads. The review found no security issue in the amendment.


## Amendment A7 — 1 December 2026 — a display name is sanitised without Unicode normalisation (Phase 4B P1, SEC-009)

**Context.** Amendment A5's step 3 applied NFC. The two platforms reach NFC through different
implementations — `java.text.Normalizer` on the JVM (and Android's ICU on a phone) and Foundation's
`precomposedStringWithCanonicalMapping` on iOS — and the Phase 4 cumulative review's differential fuzz of
the real functions found them disagreeing on 17 175 of 80 000 and 22 279 of 100 000 inputs, with iOS's
result **not idempotent** on 4 302 and 6 010 (Kotlin's on none). Reproduced unchanged in Phase 4B before
any change. Examples: U+0F73 decomposed and its marks reordered differently, and differently again on a
second pass; the old-Hangul pair U+1101 U+1176 composed by Foundation into the unrelated syllable U+B098.
The security property held throughout — no control, bidi, format, tag or surrogate scalar in any output,
never more than 64 — but the rule was not the mirrored, vector-pinned rule A5 claimed, and a non-idempotent
sanitiser is applied again on every store read and write, so a stored name could drift.

**What NFC was for, and why it is not needed.** A5 gave one reason: so that "a precomposed and a decomposed
spelling of the same name are one name and one length". Neither half carries weight. A display name is never
compared, matched, deduplicated or used as a key — not by a trust decision (A5 §4) and, checked for this
amendment, not by anything else on either platform; a decomposed spelling renders as the precomposed one; and
the length limit exists to bound storage and layout, which a scalar count does whatever the spelling.
Normalisation also contradicted A5's own design principle: the code-point lists are explicit *because*
Unicode tables move with the Unicode version, and NFC is a Unicode table.

**Decision.** Step 3 is removed. The rule is now four steps over Unicode scalar values — map line breaks,
tabs and space separators to one space; remove the listed scalars (ZWJ/ZWNJ kept); collapse and trim
spaces; keep at most **64 scalars counted as received** (63 and "…" beyond that, dropping a dangling
space/ZWJ/ZWNJ). Every surviving scalar is kept, in order. Consequences:

- **Identical on both phones by construction**: each step is a lookup in the same explicit list, so no
  platform's Unicode data is consulted at all.
- **Idempotent by construction**: the output contains no scalar step 1 or 2 acts on, no space run, no
  leading or trailing space, and at most 64 scalars, so a second pass changes nothing. The generator checks
  `sanitize(expect) == expect` for every row and both platforms check `sanitize(sanitize(x)) == sanitize(x)`.
- **A decomposed name reaches the limit sooner** (64 scalars of NFD é is 32 visible letters). Accepted: the
  limit is a storage and layout bound, and a name that long is truncated with a visible "…" either way.
- **Stored records need no migration**: a name sanitised under A5 is already a fixed point of this rule
  (A7 performs a subset of A5's steps), so it is displayed exactly as before.
- **Unchanged**: every removal, the ZWJ/ZWNJ exception, international scripts, emoji sequences, the
  "reported by the other phone" label, and that a display name is never an authentication, authorisation or
  pairing input. No wire change.

**Alternatives rejected.** *One NFC implementation shipped to both platforms* — a Unicode data table and a
composition algorithm maintained by hand, for a property nothing uses. *Keeping both platform NFCs and
recording the divergence as a residual* — leaves iOS non-idempotent. *Iterating Foundation's NFC to a fixed
point* — makes iOS idempotent but still different from Android.

**Evidence.** `protocol/vectors/display-name/` 60 → 69 rows (the review's divergent inputs, decomposed and
singleton forms kept as sent, a decomposed name at the limit); before the change 11 rows failed on Android
and 12 on iOS, three of them also on iOS's idempotency assertion. After: both platforms green, and the
review's own fuzz harness reports 0 divergent and 0 non-idempotent outputs on 355 799 inputs (its three
sets plus a fresh 150 000), with the generator's Python transcription agreeing with both.

## Amendment A8 — 1 December 2026 — End Session gets what revocation got, without revocation (STATUS §4 problem 158)

A6 made **revocation** retire authority before offering a bounded `BYE`. **End Session** now does the
same, by [ADR-031](ADR-031-local-termination-never-waits-on-the-peer.md): it reuses A6's
`writeFinalFrameAndClose` (the same 1 s deadline, the same close-never-waits semantics) and the
`LinkLost` boundary that transfers and synchronised playback retire on, but not `PeerRevocation` or
`CandidateGate.revoke` — ending a session is not forgetting a peer, and **the trusted-peer record is
never touched by it**. Two consequences for A6 itself: the record a revocation retires now also
abandons every relay write still waiting on the forgotten peer (ADR-031 §2), and when a revocation races
End Session exactly one of them announces the boundary — whichever retired the authenticated record.
No wire change.

## Amendment A9 — 2 December 2026 — HELLO carries identifiers, not device metadata (SEC-008)

**Context.** PROTOCOL §4.1's `HELLO` carried `display_name`, `platform`, `os_version` and
`app_version` beside the five fields the handshake reads. `HELLO` is written **before the trust
gate**, to whatever completed TLS: a phone about to be refused `untrusted_peer` (ADR-030 A2) or
`pin_mismatch` still received the device's name (Android: `Build.MANUFACTURER Build.MODEL`; iOS:
`UIDevice.current.name`, which is often the owner's name), its platform, its exact OS release and its
app version. The acceptor's answer was sent only after reading the initiator's `HELLO`, but the
initiator disclosed first and unconditionally. A review of every receiver — both platforms'
`ControlHandshake.performAsAcceptor` / `finish`, `ControlSessionManager`, `PairingExchange`, the
session coordinators and the compiled classes — found **no reader of any of the four fields**: the
pin decision reads `peer_id` and the certificate, §4.2 reads `conn_tiebreak`, §4.1 reads
`session_id_proposal`, and the name a user confirms has come from `PAIR_REQUEST` since Phase 1b (A5
says so in as many words). The fields were pure disclosure.

**Decision.**

1. `HELLO` carries exactly `peer_id`, `protocol_versions`, `session_id_proposal`,
   `identity_spki_sha256` and `conn_tiebreak`, on both platforms. `ControlMessages.hello` no longer
   takes the four values, and `LocalHandshakeIdentity` no longer has an OS or app version at all —
   the only thing that consumed them was the field being removed. `displayName` and `platform`
   stay on it because `PAIR_REQUEST` (§4.5) sends them, only on the surviving connection, only
   during a pairing, sanitised by A5/A7 where they enter.
2. A receiver keeps ignoring the four fields when an older v1 build sends them (PROTOCOL §2
   rule 1). No receiver ever required them, so the change is compatible in both directions without
   a version bump.
3. `protocol/vectors/hello/` (generated by `tools/generate_hello_vectors.py`, an independent third
   transcription of the acceptor's decision) pins the outgoing field sets, exact `HELLO` payloads,
   and 22 incoming `HELLO`s — current and legacy twins decided identically for an unknown, a
   trusted and a pin-mismatched identity, partial and hostile legacy metadata, the advisory SPKI
   absent/mismatched/malformed, and every malformed identifier refused before any `HELLO_ACK`. Both
   platforms replay it through their **production** handshake over a real loopback socket.

**Unchanged, deliberately.** `peer_id`, the identity certificate, `identity_spki_sha256` and its
advisory cross-check, pinning, the six-digit SAS, identity generation, trust lookup, explicit
pairing mode, revocation, `PAIR_REQUEST`'s `display_name`/`platform` and their sanitisation, and the
mDNS TXT record (`{v, dh, plat}` — `plat` is discovery's, decided separately in ARCHITECTURE §4.1
and outside SEC-008's scope). No field was added; nothing new is disclosed.

**REQUIREMENTS §16.** Its `Peer` entity lists `platform` and `app_version`. That is a data-model
sketch, not a wire requirement, and the trusted-peer record has never stored either (ARCHITECTURE §4.4
step 7: `{ peer_id, identity_spki_sha256, display_name, paired_at, last_seen_at }`); nothing on either
platform populated them from `HELLO`. REQUIREMENTS is left as transcribed. If a peer's platform or
version is ever genuinely needed, it belongs in §4.3's `CAPABILITIES`, which is sent only after
authentication.

**Accepted residual.** A peer that completes TLS can still **correlate** this phone across sessions:
`peer_id` and `identity_spki_sha256` are persistent, and the TLS certificate carries the same public
key. That is what pinning one long-lived key means, and it is the identity design this ADR chose;
rotating either would be an identity redesign, which SEC-008 is not. What is removed is everything
beyond the correlator — what the phone is called, what kind it is, and which builds it runs. The
discovery-layer `plat` value remains visible to anyone on the network, as ARCHITECTURE §4.1 already
records.

**Evidence.** Before the change, both platforms' new vector suites failed on the builder and on the
production initiator's wire `HELLO`, naming all four fields (Android: 2 of 3 tests; iOS: 10
assertion failures in 2 of 3 tests), and passed every incoming row — the compatibility half was
already true. After: green on both. The existing real-TLS suites for first-time pairing, trusted
reconnect, explicit pairing mode and revocation/re-pairing run the same production builder, and the
first-meeting pairing test now also pins which name each stored pin carries. The acceptor stores the
name the initiator's `PAIR_REQUEST` sent. The initiator, which PROTOCOL §4.5 sends no name, stores the
acceptor's `peer_id`. That is pre-existing and unchanged here; the remote `HELLO` name was never read
(STATUS problem 165). **This is a wire change** (four fields removed from one message), recorded in
PROTOCOL §4.1 and its header.

## Amendment A10 — 3 December 2026 — integration: Forget is offered in `IDLE` only, its outcome is memory first, and promotion re-proves the pin once

**Context.** The security remediation (Amendments A3–A9; SEC-001 to SEC-012) was developed from `4104e81` in
parallel with `origin/main`'s Amendments A1 and A2 (STATUS §4 problem 126). Both built *Forget peer*
independently, and the two designs disagree in four places. Integrating them (`security/integration-main`)
needed a product decision on two of them, which the product owner made on 3 December 2026. This amendment
records all four. Amendments A1–A9 are otherwise unchanged; the supersession pointers under A1 and A4 say
which sentences no longer hold.

### Decision

1. **When: only in `IDLE`** (product decision; Amendment A1 point 3 and Amendment A2 stand). The coordinator
   refuses a forget in every other status (`REFUSED_SESSION_ACTIVE` / `.refusedSessionActive`), the button is
   disabled with its reason, and iOS's `ForgetPeerFence` still orders the write against the next session
   start. A forget therefore **never ends a session**: Amendment A4 point 2's coordinator wiring (ending a
   connected session through revocation, and calling `endSession()` for a reconnecting owner) is not
   integrated, so `retireSession` stays the one teardown owner (ADR-026). The control plane's own revocation —
   Android `PeerRevocation`, iOS `ControlSessionManager.revokePeer`, the lifetime-revoked flag, `BYE user_ended`
   and then the `LinkLost(BYE)` boundary, its `BYE` bounded by Amendment A6 — is **kept with its tests** as a property of
   the control plane. It has no production caller.
2. **Persistence: memory first** (product decision; Amendment A4 point 5 stands, Amendment A1 point 2's
   "throws and leaves the record trusted" is superseded). `TrustedPeerStore.forget` removes the record from
   what the process trusts first, then persists, and returns `FORGOTTEN`, `NOT_STORED` or `NOT_PERSISTED`;
   nothing is thrown. The coordinator's result is `FORGOTTEN`, `NOT_STORED`, `NOT_PERSISTED` or
   `REFUSED_SESSION_ACTIVE` (`FAILED` is gone). `NOT_PERSISTED` is never worded as done: the phone has left the
   list, so the *Paired phones* section keeps it on screen with "may be trusted again after RideLink restarts"
   and **Try again** until a retry is saved. On iOS, `ControlSessionManager.forgetTrustedPeer(_:admittedBy:)`
   returns `ForgetOutcome?`: `nil` when the fence refused the write (Amendment A2), otherwise the store's
   outcome; the write still runs under the fence's lock.
3. **Promotion re-proves the pin once, and an absent pin is pairing only where pairing is permitted.**
   Amendment A1 point 4 (`PeerTrust.recheck` at promotion) and Amendment A4 point 3 (re-proof under the
   admission lock) are the same check, and are now one: the verdict that applies *now* decides both admission
   and what the promoted connection does. Its three outcomes:
   - **still pinned** is `Trusted`;
   - **forgotten** is an unknown identity: `PairingRequired` — PROTOCOL §4.5's code, never a silent connect —
     **only where ADR-030 Amendment A2 admits any unknown identity** (no trusted peer stored, or the user's
     explicit pairing mode open), and `untrusted_peer` otherwise. Main's re-check alone would have offered the
     six digits to any forgotten identity on a phone that still trusts another, bypassing explicit pairing mode;
     Amendment A4's alone would have refused the forgotten phone even where a first meeting is legitimate. A
     forgotten identity that owns the listening lifetime (ADR-030 §2) is `untrusted_peer` regardless;
   - **replaced** is refused `pin_mismatch` exactly as the handshake would have refused it — this phone's own
     dial as `HandshakeRefused` (shown), a connection that reached this phone as `UnsolicitedHandshakeRefused`
     (Amendment A3: its own alert class, never a transition), and never as `PairingFailed`, since no pairing
     started.

   Android decides it under `stateLock` (`CandidateGate.currentPinDecision` feeding `CandidateGate.decide`),
   then re-proves a trusted verdict once more atomically with `PeerTrusted` and activation
   (`TrustRevocationGate.admit`), failing closed. iOS decides it in one synchronous stretch of the
   `ControlSessionManager` actor, which `forgetTrustedPeer` is isolated to, with no suspension before
   `activateAuthenticatedSession`. On both platforms the slot decision and the registration that follows run
   inside the `ListeningLifetime` fence (ADR-031 Amendment A1); on Android that fence is entered *inside*
   `TrustRevocationGate.admit`, never the reverse, so the lock order is always admission gate, then lifetime,
   then the reconnect and keepalive monitors.
4. **A promotion ends the reconnect run; only an authentication refills its budget.** STATUS §4 problem 125
   made `promote` end any ladder in progress (`connectionPromoted()`), which also refilled the 120 s budget;
   SEC-002 (CLAUDE.md rule 30) refills it only when a session passes the trust gate, so that a slot taken by a
   pairing nobody confirms cannot. Both hold: `promote` calls `connectionPromoted(refillBudget = false)` /
   `connectionPromoted(refillBudget: false)`, adjacent to the ownership change as problem 125 requires, and
   `activateAuthenticatedSession` calls `reset()`. On iOS the reset is now synchronous, because the controller
   is a lock rather than an actor since problem 125.

**No wire change, and no vector moved.** `recheck` is the pin half of `decide`, already pinned by
`vectors/identity/`; `PairingPermission` is pinned by `vectors/connection-admission/`.

### Verification (software only; physical verification is pending)

- `ForgetPeerTrustGateTest` / `ForgetPeerTrustGateTests` (real TLS 1.3): the replaced-pin case now expects
  `UnsolicitedHandshakeRefused(pin_mismatch)` and no `PairingRequired`/`PairingFailed`; the other three cases
  are unchanged and pass, because each forgets the only stored peer, where a first meeting is permitted.
- `ForgetPeerSessionRaceTests` (iOS): unchanged in substance; a refused write is now `nil` and an admitted one
  `.forgotten`. Its `pin_mismatch` recovery case has the reinstalled phone dial A, so A's refusal is now awaited
  as `.unsolicitedHandshakeRefused(pin_mismatch)` (Amendment A3) instead of `.handshakeRefused`; the rest of the
  recovery — *Stop searching*, *Forget* in `.idle`, a fresh code confirmed on both screens — is unchanged.
- `SessionCoordinatorForgetPeerTest` (Android, real coordinator): the persistence-failure case is rewritten to
  the memory-first contract — `NOT_PERSISTED`, untrusted now and gone from the list, another phone's record
  untouched, and a retry `FORGOTTEN` then `NOT_STORED`. Its pairing case now writes the pin where PROTOCOL §4.5's
  exchange does, because the coordinator only `touch`es on `PairingSucceeded`.
- `FileTrustedPeerStoreForgetTests` (iOS): the store-level failure case is rewritten the same way.
- `PeerRevocationTest` / `PeerRevocationTests`, `TrustedPeerPersistenceTest` / `TrustedPeerRevocationStoreTests`
  and `SessionCoordinatorSecurityAlertTest` are kept.
- `ReconnectPolicyTest` / `ReconnectPolicyTests`: main's problem 125 cases pass `refillBudget = true`; a new case
  proves a non-refilling promotion ends the run, leaves the spent budget for `reset()`, and still ends a
  parked run.
- `UiLabelsTest` / `UiPresentationTests`: `NOT_PERSISTED` is never worded as done and offers the retry.
- `SessionCoordinatorDiscoveringTrustGateTest` (Android, main's ADR-019 Amendment A2): its fixture, which drives
  `PairingSucceeded` by hand, now writes the pin itself, where PROTOCOL §4.5's exchange does, because the
  coordinator's refresh is `touch`, which never creates a record. No assertion changed.
