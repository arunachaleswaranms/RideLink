# RideLink — Architecture

**Status:** baseline for Phases 1–2b. **Last updated:** 4 September 2026 (Phase 2b — the intercom
policy interpreted (§6.3.1), ARCHITECTURE §6.4's readiness sequence expressed as a shared pure
decision, `AUDIO_STATE` implemented on the authenticated path (§6.5.1), and the layer-3 type table
in §2. See [ADR-021](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md)).
Previously 28 August 2026 (Phase 2a — WebRTC distributions pinned and reviewed and the
community-artifact risk closed with evidence, [ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md)).
Requirement IDs (`FR-nnn`, `NFR-nn`) refer to [`REQUIREMENTS.md`](REQUIREMENTS.md).
Binding decisions live in [`DECISIONS/`](DECISIONS/). What changed in the correction pass and
why is recorded in [`STATUS.md`](STATUS.md).

---

## 1. System shape

Two native apps, one documented wire protocol, no server.

```
┌──────────────────────┐                                  ┌──────────────────────┐
│  Rider — Android     │                                  │  Pillion — iOS       │
│  OnePlus Nord 5      │                                  │  iPhone 17 Pro Max   │
│                      │                                  │                      │
│  ┌────────────────┐  │      ── local IP network ──      │  ┌────────────────┐  │
│  │  RideLink app  │◄─┼──────────────────────────────────┼─►│  RideLink app  │  │
│  └───────┬────────┘  │   Wi-Fi LAN  or  phone hotspot   │  └───────┬────────┘  │
│          │           │                                  │          │           │
│      Bluetooth       │   • mDNS/DNS-SD  discovery        │      Bluetooth       │
│          │           │   • TCP+TLS      control          │          │           │
│          ▼           │   • TCP+TLS      file transfer    │          ▼           │
│  Helmet BT unit      │   • WebRTC/SRTP  voice            │  TWS earbuds         │
│  (speakers + mic)    │                                  │  (buds + mic)        │
└──────────────────────┘                                  └──────────────────────┘
```

Two independent radio layers, deliberately never mixed (REQUIREMENTS §7):

- **Bluetooth** is *only* the link between one phone and that phone's own audio device. Neither phone ever talks Bluetooth to the other phone.
- **IP over Wi-Fi** is the *only* phone-to-phone transport (FR-002).

### 1.1 The three data planes

| Plane | Transport | Reliability | Carries | Phase |
|---|---|---|---|---|
| **Control** | TCP + TLS 1.3, length-prefixed JSON | reliable, ordered | pairing, capabilities, clock sync, playback commands, queue replication, manifests, transfer negotiation, health | 1 |
| **Media (voice)** | WebRTC audio, DTLS-SRTP, Opus | unreliable, real-time | microphone audio both directions | 2 |
| **Bulk (files)** | TCP + TLS 1.3, chunked frames on a second connection | reliable, ordered | music file bodies | 4 |

Rationale for splitting rather than putting everything on WebRTC DataChannels: WebRTC needs an
out-of-band signalling channel to exchange SDP before it exists at all. That channel is
unavoidable, so we build it first, make it good, and let it carry everything that is not
real-time audio. See [ADR-003](DECISIONS/ADR-003-webrtc-voice-transport.md) and
[ADR-007](DECISIONS/ADR-007-control-channel-over-tcp-tls.md).

Consequence that matters for FR-025 (graceful degradation): music sync, queue, catalogue and
transfer all live on the control plane and therefore keep working when the voice plane fails,
and vice versa.

Control frames are capped at **256 KiB** and that cap does not move. The only payload that grows
without bound is the library manifest, and it is **paginated** rather than accommodated by a
bigger cap ([PROTOCOL §8.1](PROTOCOL.md#81-paginated-manifest-synchronisation),
[ADR-013](DECISIONS/ADR-013-paginated-manifest-sync.md)).

### 1.2 Platform baselines

Binding. Recorded in [ADR-011](DECISIONS/ADR-011-platform-baselines.md).

| | Android | iOS |
|---|---|---|
| Minimum | `minSdk = 31` (Android 12) | **iOS 26.0** |
| Compile against | `compileSdk = 36` | latest installed iOS SDK (Xcode 27.0 beta, confirmed — ADR-011 Amendment A2) |
| Target | `targetSdk = 36` | — |
| Language / toolchain | Kotlin, JVM target 21 (Gradle toolchain pinned; see §10.1) | Swift 6, strict concurrency |
| Reference device | OnePlus Nord 5 | iPhone 17 Pro Max |

There is exactly one device of each kind and no store release, so supporting older OS versions
buys nothing and costs availability branches in the highest-risk code. API 31 is also the level
that introduces `AudioManager.setCommunicationDevice()`, the clean way to route the helmet unit
— below it we would be back to the deprecated `startBluetoothSco()` dance in precisely the
subsystem we least want workarounds in.

**Tooling state, verified 26 Aug 2026 on this machine:**

| Tool | State | Path |
|---|---|---|
| JDK 21 | ✅ installed (Homebrew `openjdk@21`, 21.0.12.1) | `/opt/homebrew/opt/openjdk@21` |
| Android SDK — platform 36, build-tools 36.1.0, platform-tools 37.0.1 | ✅ installed, licences accepted | `/opt/homebrew/share/android-commandlinetools` |
| Gradle | ❌ **not installed globally, deliberately** | the project uses its own committed wrapper |
| Swift / macOS SDK | ✅ Swift 6.3.2, macOS 26.5 SDK (Command Line Tools) | — |
| **Xcode / iOS SDK** | ✅ Xcode 27.0 beta, iOS SDK 27.0 | `/Applications/Xcode-beta.app` |

JDK 25 (Temurin) is also present and is the default `java` on `PATH`; JDK 21 is keg-only and not
symlinked into the system JVM directory, so it is reached by explicit path. That is intentional —
it pins the build's JDK without changing the machine's default.

Xcode is installed and the iOS SDK is confirmed at 27.0 — newer than the 26.0 baseline, which
stays as the deployment target unchanged (ADR-011 Amendment A2). `swift test` for
`RideLinkCore` now runs.

---

## 2. Layering (identical concepts on both platforms)

Both apps implement the same five layers. Only the bottom two are platform-specific in a
meaningful way; the middle layers are line-for-line ports of the same state machines so that
shared test vectors validate both.

```
┌───────────────────────────────────────────────────────────────┐
│ 5  UI            Compose  /  SwiftUI                          │  platform idiom
├───────────────────────────────────────────────────────────────┤
│ 4  Feature state Session · Library · Player · Transfer stores  │  ports of one design
├───────────────────────────────────────────────────────────────┤
│ 3  Domain        state machines, sync maths, manifest diff,     │  PURE, no platform
│                  conflict resolution, queue algebra            │  types — unit-testable
├───────────────────────────────────────────────────────────────┤
│ 2  Protocol      envelope codec, message types, validation      │  driven by shared
│                  sequence/replay rules                          │  test vectors
├───────────────────────────────────────────────────────────────┤
│ 1  Platform      NsdManager│NWBrowser · TLS sockets · WebRTC    │  native, thin,
│                  Media3│AVAudioEngine · MediaStore│FileProvider │  behind interfaces
└───────────────────────────────────────────────────────────────┘
```

**The hard rule (NFR-07):** layer 3 contains no `android.*`, no `Foundation` networking, no
audio types, and no clock reads. It takes time and inputs as parameters and returns decisions.
Everything difficult about RideLink — drift correction, command ordering, reconnect
reconciliation — lives there and is therefore testable on a laptop with no phone attached.

Layers 2 and 3 are *packages inside one module per platform* rather than a module each (§9);
the boundary is enforced by the module being a plain JVM / plain Swift library, so the platform
SDK is not even on its compile classpath.

Layer 1 is the only place allowed to know that Bluetooth exists.

**The layer-3 types the intercom is made of**, all pure, all mirrored, all laptop-testable — this is
what "everything difficult lives there" means in practice for Phase 2b:

| Type | Decides |
|---|---|
| `SessionFsm` | the session state machine (Phase 1a) |
| `SessionGate` | which FSM event a control event implies — the trust gate ([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md)) |
| `VoiceNegotiation` | who offers, what a stale callback may do, when capture is released, **which authenticated control lifetime owns a live negotiation**, and **which lifetime each outbound frame may be written on** ([ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md) and its Amendments A8 and A9) |
| `IntercomTransmission` | whether outbound audio leaves this phone ([ADR-021](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md) §4) |
| `AudioSessionLifecycle` | the platform audio session's route transitions, interruptions, resets and generation guard (ADR-021 §5) |
| `RideStartPolicy` | whether an intercom start is legal (§6.4) |
| `AudioStatePublisher` / `AudioStateInbox` | PROTOCOL §4.4's monotonic `revision`, on both sides — and §4.4.2's `revision_epoch`, which says *which* of a sender's counters a revision came from |
| `VoiceSetupTimeline` | software setup timings — **not** latency (ADR-021 §9) |

Every one of them is driven by inputs and a caller-supplied monotonic clock, and every one has a
mirrored suite on both platforms. Four are pinned by shared vector files as well
(`session-gate/`, `voice-fsm/`, `intercom/`, `audio-state/`), which is what makes a divergence
between the two phones a laptop unit-test failure rather than something a ride discovers.

---

## 3. Session state machine

The DOCX (§15) and this build's instructions name states differently. We implement the superset;
the mapping is recorded in [ADR-008](DECISIONS/ADR-008-requirement-conflict-resolutions.md).

| Implemented state | DOCX §15 name | Meaning |
|---|---|---|
| `IDLE` | IDLE | No session. Nothing on the network. |
| `DISCOVERING` | *(implicit)* | Browsing/advertising mDNS. No peer chosen. |
| `PAIRING` | PAIRING | Peer chosen; trust being established. Spans the TLS handshake, the SPKI pin check, duplicate-connection resolution and — for an unknown peer — the whole of the §4.5 SAS exchange. A TLS socket existing does **not** leave this state ([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md)). |
| `CONNECTING` | CONNECTING | The peer is **authenticated**: the pin matched, or both users confirmed the six digits and the record was written. Capability exchange and the opening clock-sync burst run here. |
| `CONNECTED` | READY | Control plane up, clock synced, audio routes checked. Pre-ride. |
| `RIDE_ACTIVE` | RIDING | Ride Mode engaged: intercom and/or music session running. |
| `RECONNECTING` | RECONNECTING | Control plane lost; local playback and state retained. |
| `DISCONNECTED` | *(implicit)* | Reconnect budget exhausted; awaiting user. |
| `ENDING` | ENDING | Deliberate teardown; persisting state. |
| `ERROR` | *(implicit)* | Unrecoverable fault with a diagnosable cause. |

### 3.1 Legal transitions

Phase 8 adds two End Ride recovery transitions (ADR-029): while reconnecting back to
`RIDE_ACTIVE`, End Ride keeps `RECONNECTING` but changes `returnTo` to `CONNECTED` and
retires ride playback authority. It does not start another reconnect loop. After budget
exhaustion, End Ride enters `ENDING` and uses the existing terminal teardown owner.

Process diagnostics retain at most 1,024 events.

**Apply/scheduled playback work is bounded by a reservation taken before an authoritative command
can be delivered** (ADR-024 Amendment A11, superseding ADR-029 decision 3). A leader takes it in the
same critical section that allocates the `command_seq` and hands the frame to the ordered outbound
path; a follower takes it before either sequence number moves. At most 256 local obligations are
outstanding per coordinator, each spending at most one apply node and one scheduled node. A leader
that cannot reserve refuses its **own command before sending it** and reports
`SyncState.LOCAL_OVERLOAD`; a follower declares itself desynchronised without spending the
`command_seq` and is repaired by PROTOCOL §10's existing reconciliation. **Authority the peer has
already been given is never rolled back**, and local music continues in every case.


```
IDLE ──────────► DISCOVERING ──────► PAIRING ──────► CONNECTING
  ▲                   │                  │                │
  │                   │ (cancel)         │ (reject/       │ (fail)
  │                   ▼                  │  timeout)      ▼
  │              ┌─ IDLE ◄───────────────┘         RECONNECTING
  │              │                                   │      │
  │              │                          (success)│      │(budget spent)
  │              │                                   ▼      ▼
  │              │        ┌──────────────────► CONNECTED   DISCONNECTED
  │              │        │                      │  ▲            │
  │              │        │        (Start Ride)  │  │(End Ride)  │(retry)
  │              │        │                      ▼  │            ▼
  │              │        │                  RIDE_ACTIVE ──► DISCOVERING
  │              │        │                      │
  │              │        │      (link lost)     │
  │              │        └──── RECONNECTING ◄───┘
  │              │
  └──────────────┴──── ENDING ◄──── {CONNECTED, RIDE_ACTIVE, RECONNECTING, DISCONNECTED}
                         │
  ERROR ◄── (fatal from any state) ──► ENDING ──► IDLE
```

Rules that prevent the bugs this shape is designed to avoid:

1. `RECONNECTING` **returns to the state it left** (`CONNECTED` or `RIDE_ACTIVE`), never skips forward. A link blip must not silently start a ride.
2. `RECONNECTING` never tears down the local player. Music keeps playing; only *synchronisation* is suspended (FR-021, UJ-06).
3. Only a **deliberate end** may release the audio session and stop the foreground service, and there are exactly two: entering `ENDING`, and the user's explicit retry out of `DISCONNECTED` ([ADR-026](DECISIONS/ADR-026-session-lifecycle-teardown-and-restart.md)). A link blip (`RECONNECTING`) is neither — that is what the rule exists for, because §6.4 gives no second chance to reopen a microphone once the screen is locked. `SessionFsm` decides which ends are deliberate, not a coordinator, and `vectors/session-fsm/` pins the effect's presence **and its absence**.
4. There is exactly one owner of this state per app (`SessionCoordinator`). No view model may hold connection state of its own — this is the explicit anti-requirement in the brief.
5. Every transition is logged with a monotonic timestamp, prior state, trigger and reason. This log is the primary debugging artefact (NFR-08).
6. Losing a duplicate connection (§4.2) is **not** a state transition and **not** a fault. The rejected socket never had a session to leave.
7. **The way into `CONNECTING` is the trust gate, and only two things open it:** the stored SPKI pin matched, or both users confirmed the six digits and the trusted-peer record was written. A completed TLS handshake is neither ([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md)). The control plane says so with two distinct events — `PeerTrusted` and `PairingSucceeded` — and `Connected` means *"the trust gate has already passed"*, never *"TLS came up"*. The gate opens from `PAIRING`, and from `DISCOVERING` when this device's own `PAIRING` ended while the peer's dial was accepted and passed the gate on that connection ([ADR-019 Amendment A2](DECISIONS/ADR-019-connected-means-authenticated.md#amendment-a2--18-october-2026--the-gates-verdict-opens-connecting-from-discovering-too)); a verdict is never discarded because of the state it arrives in. From every other status it implies no transition.
8. A link lost while in `PAIRING` is a pairing that did not happen: it exits via `PairingRejectedOrTimeout` to `DISCOVERING`, and the peer is **not** re-dialled automatically, so a refusal cannot be re-offered by the next mDNS `Found`.

9. **A session may enter `IDLE` only when it is terminal** ([ADR-026](DECISIONS/ADR-026-session-lifecycle-teardown-and-restart.md)). `TeardownComplete` — the one event that opens `ENDING -> IDLE`, and therefore the door a successor session walks through — may be emitted only after every effect owned by the ending session has **completed**: capture released and awaited, every continuation the session started cancelled **and joined**, and `ControlSessionManager.shutdown()` awaited rather than launched. No continuation owned by the retired session may mutate coordinator, relay, voice, playback, discovery, foreground-service or control-session state after it. There is exactly one teardown owner per platform (`SessionCoordinator.retireSession`, over `SessionTeardownOwner`), it captures everything the ending session owns **synchronously** before its first suspension, and a successor joins its job before touching anything shared. Cancellation is a request; joining is the proof.

10. **A relay sink belongs to whoever installed it, and only its installer may remove it.** `voice` and `audioState` are per authenticated session and detached by `SessionCoordinator`; `manifest`, `transfer` and `playback` are installed once per process by coordinators that deliberately outlive a control-session boundary, and are guarded by ADR-023 §3's / ADR-025's per-frame generation rather than by detachment.

11. **Local termination never depends on the peer** ([ADR-031](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md), ADR-026 Amendment A1). Rule 9's "awaited" steps are only safe if nothing in them can wait on the remote phone, so the teardown owner's synchronous half begins by **retiring the control plane's local authority** (Android `ControlSessionManager.beginShutdown()`, iOS `retireAuthority()`): the listening lifetime is retired against any late promotion, activation or reconnect — and not only against authenticating: every session-owned registration (the slot, a pairing prompt, the read, keepalive and clock loops, `PeerTrusted`/`Connected`, a reconnect ladder) runs inside that lifetime's `ListeningLifetime.ifLive` fence, carried by the candidate, dial or ladder that began in it, so it either completes before retirement — and is stopped by the teardown that follows — or never runs, in that lifetime or a later one ([ADR-031 Amendment A1](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md#amendment-a1--3-december-2026--retiring-authority-also-ends-the-lifetimes-power-to-create-anything)); nothing inside the fence suspends, writes to a socket or touches the network — the one blocking step it admits is bounded local storage access (Android's trusted-peer store) — and a pairing completion settles only its own exchange, connection, pending activation and lifetime ([ADR-031 Amendment A2](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md#amendment-a2--3-december-2026--a-pairing-completion-belongs-to-its-own-exchange-and-nothing-inside-the-fence-touches-the-network)); the authenticated record is retired, which abandons every relay write still waiting on the peer and makes the live generation — and therefore bulk-token validation — null; `LinkLost(USER_ENDED)` is announced once for transfers and synchronised playback; and the bounded courtesy `BYE` and socket close are *started*. Only then is the voice controller told to stop, so its closing `VOICE_STATE` is refused rather than written and capture release begins at once. The trusted-peer record is never touched — ending a session is not revoking a peer. The keepalive is held to the same rule: a `PONG` proves liveness only when it answers one of this side's `PING`s on this connection, once, within 6 s (PROTOCOL §6), and judging liveness never waits on a write.

The `(ControlEvent, status) -> SessionEvent` table that encodes rules 6–8 is `SessionGate` on both
platforms, pinned by [`protocol/vectors/session-gate/`](../protocol/vectors/session-gate/) — the
complete cross-product, so a platform that disagrees fails a laptop unit test.

---

## 4. Discovery, connection and pairing

### 4.1 Discovery

FR-001, [ADR-002](DECISIONS/ADR-002-lan-mdns-discovery.md). DNS-SD service type
`_ridelink._tcp`, local domain. Android `NsdManager`; iOS `NWListener` + `NWBrowser`. Both apps
advertise *and* browse — neither is a designated server, so either person can start the session
(Design Principle: "Phones are peers").

**TXT records carry no stable identity whatsoever.** Anyone on the Wi-Fi can read them, so
anything durable in a TXT record is a passive tracking handle (NFR-05, §11).

| Key | Example | Notes |
|---|---|---|
| `v` | `1` | protocol major version |
| `dh` | `9c40b7f1…` (32 hex) | **ephemeral discovery handle** — 16 CSPRNG bytes. Not derived from `peer_id`, not derived from the identity key, never persisted |
| `plat` | `android` \| `ios` | optional, UI labelling only |

That is the complete set. Explicitly **absent**: any long-term `peer_id`, any certificate or
SPKI fingerprint or prefix of one, any pairing token, any SAS material, any library size or track
count, and any user- or device-chosen display name.

`dh` rotation rule: regenerated whenever advertising starts, at least every 15 minutes while
advertising continues, and always after a session ends. It exists only so that two
advertisements observed a second apart can be recognised as the same *advertisement*, which mDNS
needs; it is not an identity.

**Consequence, accepted deliberately:** a discovered peer cannot be labelled "known" before a
connection exists. Known-peer recognition happens *after* the TLS handshake, by SPKI pin (§4.3).
The UX that a stable fingerprint used to buy is recovered without the privacy cost: when exactly
one trusted peer exists and auto-connect is enabled, tapping a discovered peer — or simply
finding one — attempts a silent trusted connect, which either succeeds with no prompt or falls
back to the pairing flow. The user sees the same two outcomes as before; the network sees nothing
durable.

What remains observable and cannot be hidden: the service type itself (so, that RideLink is
running), the IP address, and the port. mDNS requires a service type; this is accepted and
documented rather than pretended away.

### 4.2 Duplicate and simultaneous connections

Both peers advertise and browse, so both can call `connect()` at the same moment — and on every
reconnect they do, because both detect the loss together. The resolution rule, the
`conn_tiebreak` field it uses, and the reason it is deliberately *not* `peer_id` are specified in
[PROTOCOL §4.2](PROTOCOL.md#42-duplicate-and-simultaneous-connections) and
[ADR-015](DECISIONS/ADR-015-duplicate-connection-resolution.md).

Three architectural consequences worth stating here:

- `SessionCoordinator` owns at most one live control connection. Candidate connections that have completed TLS but not yet resolved §4.2 are held by the transport layer, not by the coordinator, so a losing socket can never touch session state.
- Deduplication completes **before** `PAIRING` proceeds, so exactly one SAS code is ever shown. A simultaneous first meeting cannot put two different codes on the two screens.
- Candidates are held **per remote identity** — `(peer_id, identity_spki_sha256)` — so only two connections from the same identity are ever compared, a newer same-direction connection replaces (and closes) the older, and every candidate leaves the transport layer either promoted or closed ([ADR-015 Amendment A3](DECISIONS/ADR-015-duplicate-connection-resolution.md), SEC-003).
- Connection ownership is independent of leadership (§5). `conn_tiebreak` (§4.2) and `peer_id` (§5) are uncorrelated by construction, so which side's outbound connection survives says nothing about which side leads. **No implementation may assume `initiator == leader`, and none may assume `acceptor == leader`** — either assumption happens to hold by coincidence in some lab runs and fails on a ride when the coincidence breaks ([ADR-015 Amendment A2](DECISIONS/ADR-015-duplicate-connection-resolution.md#amendment-a2--26-august-2026--correction-connection-ownership-does-not-determine-leadership)).

### 4.3 Identity and pairing

Durable peer identity is **`identity_spki_sha256`** — SHA-256 of the DER-encoded
SubjectPublicKeyInfo of the device's long-term identity key, formatted `"sha256:"` ‖ 64 lowercase
hex characters ([ADR-012](DECISIONS/ADR-012-spki-peer-identity.md)). It is the only pinned value
anywhere in the system. The certificate is a wrapper; the key is the identity.

**Pairing — first meeting only:**

1. Both on the same LAN/hotspot; both in `DISCOVERING`.
2. One user taps the discovered peer → `PAIRING`. **The session stays in `PAIRING` for everything that follows.**
3. TLS 1.3 handshake with self-signed certificates, both sides. Nothing is trusted yet — the socket is a transport, not an authenticated session.
4. Duplicate connections resolved (§4.2). Everything below happens on the survivor only.
5. Each side derives a **six-digit verification code** from the TLS exporter secret bound to both certificates, by the exact algorithm in [PROTOCOL §4.5.1](PROTOCOL.md#451-the-six-digit-sas--exact-construction) — so a man-in-the-middle produces different codes on the two screens.
6. Both users see the code; both confirm it matches. This is the "explicit local approval" of §11, and it is a real channel-binding check, not decoration.
7. On confirmation each side stores a **trusted peer record**: `{ peer_id, identity_spki_sha256, display_name, paired_at, last_seen_at }`, in Keystore-backed / Keychain-backed storage.
8. **Only now** does the session leave `PAIRING`, on the connection that is already open — no second handshake, or the code the users compared would no longer bind the session in use ([ADR-019](DECISIONS/ADR-019-connected-means-authenticated.md) §6).

If pairing ends without a pin — either user refuses, a `PAIR_*` frame contradicts the certificate,
or the exporter is unavailable — nothing is stored, both screens drop the code, the connection is
closed **deliberately** so the reconnect ladder cannot re-offer it, and the session returns to
`DISCOVERING`.

**Subsequent connections** are silent: TLS + SPKI pin check, no code, no prompt.

**What an unauthenticated host can make a phone hold is bounded** ([ADR-030](DECISIONS/ADR-030-unauthenticated-connection-admission.md),
SEC-002–SEC-005). Every listener handshakes concurrently — 8 unauthenticated connections at once, 2
per remote address, 5 s for the whole TLS handshake — and the `HELLO` stage behind it has the same
8/2 bound and a deadline of its own, 6 s (PROTOCOL §1's silence rule). Each connection's deadline
belongs to that connection alone: iOS keys it by a lifecycle id the listener never reuses, because an
`ObjectIdentifier` is reused as soon as its object is freed and a failed connection's stale deadline
used to cancel the next one mid-handshake (Phase 4A N1, ADR-030 Amendment A3). Pairing (steps 5–8) is offered only while the discovery session has authenticated nobody:
the first peer through the trust gate owns the session until it ends, so a reconnect can only be that
peer re-authenticating, and a stranger on the Wi-Fi is refused `untrusted_peer` mid-ride rather than
offered six digits. A pairing nobody has confirmed holds the one session slot for at most 120 s, at
most one at a time, at most three a minute per address, and is displaced at once by a peer whose
stored pin matches. An unauthenticated connection may send 16 frames that achieve nothing; the 17th
closes it (ADR-030 §4, pinned by `vectors/connection-admission/`).

**Once a phone trusts a peer, pairing a new one is an explicit act** ([ADR-030 Amendment A2](DECISIONS/ADR-030-unauthenticated-connection-admission.md)).
With a trusted-peer record stored, an unknown identity is refused `untrusted_peer` unless the user has
tapped **Pair a new phone**, which opens pairing mode for one pairing and at most 120 s, re-dials the
first discovered phone, and closes on success, failure, Cancel, expiry, any authentication and every
discovery restart. A phone with nothing stored pairs exactly as steps 5–8 describe. Pairing mode is
admission state inside `ControlSessionManager` (beside the rest of ADR-030's), surfaced to the UI by
the `SessionCoordinator`; the decision is the pure `PairingPermission`. **A refused handshake on a
connection that reached the phone never moves the session** — `SessionGate` maps
`UnsolicitedHandshakeRefused` to no transition — and the pure `SecurityAlertGate` that the coordinator
owns shows it at most once per class per discovery session, never hiding a `pin_mismatch`
([ADR-012 Amendment A3](DECISIONS/ADR-012-spki-peer-identity.md)). The 8/2/5 s admission bounds limit
resources; against a host with many LAN addresses they do not guarantee availability, an accepted
residual (ADR-030 Amendment A2, Decision 3).

| What changed on the peer | Result |
|---|---|
| Certificate re-issued around the **same** identity key | Still trusted, silent connect. The pin is the key, not the certificate bytes |
| Identity key changed (different SPKI) | `ERROR/pin_mismatch`, refused, surfaced as a security warning, **never** auto-re-paired |
| Certificate expired / not yet valid | `ERROR/certificate_invalid` — distinct, so a device clock problem is not reported as an attack |

Recovering from a real key change requires the user to explicitly forget the peer and pair again,
with a fresh SAS confirmation. There is no key-rotation protocol in V1
([PROTOCOL §4.5.3](PROTOCOL.md#453-certificate-re-issuance-versus-key-rotation)).

**Forget peer** ([ADR-012 Amendment A1](DECISIONS/ADR-012-spki-peer-identity.md#amendment-a1--19-october-2026--forget-peer-is-a-user-visible-control-and-it-cannot-be-bypassed),
made real by [Amendment A4](DECISIONS/ADR-012-spki-peer-identity.md) for SEC-007 and reconciled with it by
[Amendment A10](DECISIONS/ADR-012-spki-peer-identity.md))
is a confirmed control in the *Paired phones* list on both platforms. It works like this:
- It removes that one trusted-peer record. The identity key, the local `peer_id`, the library,
  settings and other records are never touched. Forgetting the last phone restores first-meeting pairing.
- The record leaves what this process trusts **first and unconditionally**, and the result says whether
  storage followed (`ForgetOutcome`): a forget is never reported as done unless it was. One that did not
  reach storage leaves the phone untrusted now, says it may be trusted again after a restart, and offers
  a retry. The one refresh path (`touch`) can never re-create a forgotten record.
- It is offered only in `IDLE` (`ForgetPeerPolicy`). In any other state the user ends the session
  first, so a forget never becomes a second way to end a session (§3, ADR-026).
- `ControlSessionManager` re-checks the stored pin at promotion, whenever a handshake's `Trusted`
  verdict is about to take the session slot and pass the trust gate. The check is serialised with the
  forget: under the admission lock on Android, on the manager's actor on iOS. A pin since forgotten
  makes the connection an unknown identity, offered the six-digit code only where ADR-030 Amendment A2
  admits any unknown identity (no trusted peer stored, or explicit pairing mode open) and refused
  `untrusted_peer` otherwise. A pin since *replaced* is refused `pin_mismatch` exactly as the handshake
  would refuse it — surfaced for this phone's own dial, reported as unsolicited for an inbound one
  (ADR-012 Amendment A3). Android re-proves the pin once more atomically with activation.
- The `IDLE` check holds until the write lands
  ([Amendment A2](DECISIONS/ADR-012-spki-peer-identity.md#amendment-a2--21-october-2026--a-forget-admitted-in-idle-cannot-act-inside-a-newer-session)).
  On iOS, the policy is read on the main actor and the write runs on the manager's actor, so a
  session could start in between. `ForgetPeerFence` closes that window. The forget's admission is
  taken in the same step as the status read, and each session start spends it in the same step as
  `IDLE -> DISCOVERING`. The write runs under the fence's lock, and only if no session has begun
  since. Android reads and writes in one non-suspending call.
- Forgetting is local. The procedure forgets on both phones. A phone that forgot never authenticates
  on the other phone's leftover trust.
- The control plane can also end whatever a forgotten identity still holds — a connected session
  through the same `LinkLost(BYE)` boundary a peer's `BYE` takes, and a listening lifetime it owns,
  which then promotes nothing more (`PeerRevocation` on Android, `revokePeer` on iOS). Because Forget is
  offered only in `IDLE`, the coordinator does not call it; it stays as a tested property of the
  control plane, not as a second way to end a session. **Revocation never waits on the phone it
  revokes** (Phase 4A N2, [ADR-012 Amendment A6](DECISIONS/ADR-012-spki-peer-identity.md)): the
  connection's authority is retired first, with no network I/O in between, and only then is `BYE`
  offered — best effort, for at most 1 s — before the socket is closed whether or not it was read.
- Closing never waits on the peer either: Android shuts the TCP output down beneath TLS before closing,
  because a TLS close queues its `close_notify` behind a write a non-reading peer has stalled, and
  End Session's `BYE` has the same 1 s bound. So Android sends no `close_notify` on any ending; a peer
  sees end-of-stream, which both platforms already treat as a closed connection, and every protocol on
  these sockets is length-delimited (ADR-012 Amendments A6 and A10).

**A peer's display name is untrusted text** ([ADR-012 Amendments A5 and A7](DECISIONS/ADR-012-spki-peer-identity.md),
SEC-009): sanitised by the pure `DisplayNamePolicy` (no controls, line breaks or bidi controls, no Unicode
normalisation, at most 64 scalars as received) where it enters and where a stored record is read, shown as
*reported by the other phone*, and never consulted by any trust decision.

### 4.4 Fallback when mDNS is blocked

Deferred to Phase 1b. Some hotspots and enterprise APs block multicast, so a manual path offers
`host:port` plus the six-digit code, presentable as a QR code. The protocol is identical; only
peer *location* changes.

---

## 5. Leadership and command ordering

No user-visible master (Design Principle: "Phones are peers"; FR-014 requires *deterministic*
conflict resolution). Internally one peer is **leader**, purely to serialise commands and own
the session clock.

- **Election:** the peer with the lexicographically smaller `peer_id` leads. `peer_id` is fixed at pairing, so this is stable, needs no negotiation, and cannot flap.
- **Independent of the transport.** Leadership has nothing to do with which side called `connect()` or which socket survived §4.2. [ADR-010](DECISIONS/ADR-010-internal-leader-election.md) and [ADR-015](DECISIONS/ADR-015-duplicate-connection-resolution.md) use deliberately different keys so the two concerns cannot be conflated by accident.
- **Recovery:** with two devices there is no quorum question. On reconnect the same rule re-elects the same leader. If the leader is the one that vanished, the survivor keeps playing locally and resumes as follower on reconnect.
- **Ordering:** any peer may *issue* a command. The follower sends its intent to the leader; the leader assigns the authoritative `command_seq` and `effective_at`, then broadcasts. Both apply — including the leader, through the identical code path, because an "issuer applies immediately" shortcut is precisely how two phones end up on two timelines. Simultaneous conflicting commands are resolved by the leader's arrival order — deterministic by construction rather than by timestamp comparison.
- **The intent needs no message type of its own:** it is the same type with `command_seq: 0` (PROTOCOL §5, [ADR-024 §3](DECISIONS/ADR-024-synchronized-playback-integration.md)). That also makes the role rule checkable — a follower cannot fabricate an authoritative `command_seq`, because the leader refuses to accept one at all.
- **Latency cost:** a follower-issued command costs one extra half-RTT (~5–20 ms on a local link). Negligible against the ≥120 ms `effective_at` scheduling lead described in §7.
- **Optimistic local feedback:** the issuing device may update its *UI* immediately (button state) but must not change *audio* until the leader's broadcast arrives. This keeps the UI responsive without ever letting the two devices diverge audibly.

---

## 6. Audio architecture

Voice and music are separate engines that share one route. This is the highest-risk area of the
product (REQUIREMENTS §8) and the reason Phase 0 existed.

### 6.1 Android

| Concern | Mechanism |
|---|---|
| Music playback | `androidx.media3` `ExoPlayer`, with a real `androidx.media3.session.MediaSession` owned directly by the one ride foreground service (ADR-022 — **not** a `MediaSessionService` subclass; see ADR-022 §1 for the binding reason) |
| Background / lock screen | One foreground service, declared `mediaPlayback` and (when the intercom is part of the ride) `microphone` — see §6.4. Lock-screen transport controls reach the system via a `MediaStyle` notification carrying the `MediaSession`'s token (ADR-022); every controller of that session is granted transport only, routed through `MusicCoordinator` (ADR-022 Amendment A2, §7.2). The intercom's Mute / End intercom live on a **separate, plain** notification posted by the same service, because Android 13+ ignores a media notification's own actions (ADR-022 Amendment A1) |
| Voice | WebRTC `PeerConnection` with the built-in `AudioDeviceModule` (owns its own `AudioRecord`/`AudioTrack`, HW AEC/NS/AGC where present). Implemented in `network/voice/WebRtcVoiceEngine`; the session and route half is `audio/route/AndroidVoiceAudioSession`, and the two are deliberately separate calls to tear down (ADR-020 §6) |
| Route + focus | `AudioManager` — `setCommunicationDevice()` (API 31+, our `minSdk`) for the helmet unit, `AudioFocusRequest` with `WILL_PAUSE_WHEN_DUCKED = false` so *we* control ducking, `AudioDeviceCallback` for connect/disconnect. That focus request belongs to the **voice** session. Local music requests no audio focus and does not observe `ACTION_AUDIO_BECOMING_NOISY` — an open gap, not a decision (STATUS §4 problem 104) |
| Ducking | `ExoPlayer.volume` driven by the one coexistence coordinator through ten deterministic steps over 200 ms; stored/base volume is never overwritten (ADR-027) |

### 6.2 iOS

| Concern | Mechanism |
|---|---|
| Music playback | `AVAudioEngine` + `AVAudioPlayerNode` (chosen over `AVAudioPlayer` for sample-accurate scheduling — see §7) |
| Background / lock screen | `UIBackgroundModes: audio`; `MPNowPlayingInfoCenter` + `MPRemoteCommandCenter` |
| Voice | WebRTC `RTCPeerConnection` over the duplex session configuration below. Implemented in `RideLinkPlatform/Voice/WebRtcVoiceEngine`; the session and route half is `RideLinkPlatform/Route/IosVoiceAudioSession`, and the two are deliberately separate calls to tear down (ADR-020 §6) |
| Route + interruption | `AVAudioSession.routeChangeNotification`, `interruptionNotification`, `mediaServicesWereResetNotification` — all three handled explicitly, not just the first (FR-019, NFR-02). Those observers belong to `IosVoiceAudioSession` and exist while the intercom runs. The music `AVAudioEngine` observes none of them and not `AVAudioEngineConfigurationChange`, which Apple documents as stopping the engine on an I/O format change — an open gap needing a device to verify (STATUS §4 problem 105) |
| Ducking | `AVAudioEngine.mainMixerNode.outputVolume` driven by the one coexistence coordinator through the same ten-step, 200 ms contract (ADR-027) |

**Two audio-session configurations, one process-global owner.** `IosAudioSessionCoordinator` is the
only writer of `AVAudioSession` category, mode, options and active state. Music and voice report
their needs; voice-active configuration wins, and closing voice restores music-only configuration
when music remains active (ADR-027).

| Ride phase | Category | Mode | Options | Resulting route |
|---|---|---|---|---|
| Music only (intercom off, or Mode E) | `.playback` | `.default` | — | media-quality stereo output |
| Intercom active | `.playAndRecord` | `.voiceChat` | `[.allowBluetoothHFP, .allowBluetoothA2DP, .mixWithOthers]` | duplex, reduced-quality output **and** input on the same device |

`.allowBluetoothHFP` is the current spelling; the old `.allowBluetooth` is deprecated. With an
iOS 26.0 deployment target (§1.2) no availability branch is needed, which is one reason the
baseline was set there.

`.allowBluetoothA2DP` is listed in the duplex configuration but **must not be read as "media
output plus duplex input at the same time."** With a live input on a Bluetooth device, the output
follows the input onto the duplex profile. That is the whole shape of the product's biggest risk
and it is modelled explicitly on the wire as `profile_coupling: "input_forces_output"`
([PROTOCOL §4.3.1](PROTOCOL.md#431-audio-capability-vocabulary)).

Switching between the two configurations is an audible route change. Its duration has **not** been
measured on the target Bluetooth chain. It therefore happens **only** when the user turns the
intercom on or off, is announced in the UI, and is reported to the peer as
`AUDIO_STATE { route_state: "transitioning" }`. Settlement comes from platform state/callbacks;
the timeout is failure fallback, never a duration measurement. It never happens per utterance.

### 6.3 Intercom modes

Modes A–E from REQUIREMENTS §8 are implemented as one policy object, not five code paths.
Whichever mode Phase 0 selected becomes the default; the rest stay reachable because the brief
requires configurability and because wind noise may change the answer at speed.

```
mode := { mic_always_open: Bool,
          gate: none | vox(threshold, hangover) | ptt,
          on_speech: duck(to_pct) | pause,
          music_quality_priority: high | yield_to_voice }
```

Mode A = `{true, none, duck(25%), high}` · Mode B = `{false, vox, duck(25%), high}` ·
Mode C = `{false, ptt, duck(35%), high}` · Mode D = `{true, none, pause, yield}` ·
Mode E = `{false, ptt-disabled, —, high}`.

**Critical clarification.** `mic_always_open: false` in Modes B, C and E refers to *whether
speech is transmitted*, **not** to whether the capture device is repeatedly opened and closed.
The capture device is opened once, while the app is visible, and stays open for the whole ride
segment (§6.4). VOX and PTT gate the outbound audio, not the hardware.

Two independent reasons force this, and they agree:

1. **Audio quality.** Opening and closing a Bluetooth microphone per utterance thrashes the endpoint between its media and duplex profiles — the single worst thing this product can do to music, and the exact failure Phase 0 was built to measure.
2. **Platform rules.** On Android, first-time microphone capture cannot legally begin from the background (§6.4). A PTT press with the screen locked must not be the moment the mic is first opened.

**Open input:** the mode Phase 0 actually validated. Until recorded in
[`PHASE0_RESULTS.md`](PHASE0_RESULTS.md), the default is **Mode C (PTT)** as the safest
assumption, because it is the only mode that cannot be broken by a duplex-profile switch
mid-utterance. That is an *architecture* default, not a measurement, and
[ADR-021 §3](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md) records it as one:
`IntercomPolicy.DEFAULT`, the shared vector file, the mirrored tests and the intercom card all say
which mode it is and why, and nothing in Phase 2b may be read as evidence that Mode C was validated
on hardware.

#### 6.3.1 How the policy is interpreted (Phase 2b, [ADR-021](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md))

The policy object above is `IntercomPolicy` in `core.audiopolicy` / `RideLinkCore.AudioPolicy`, and
**no code branches on a mode id** — the five presets exist for the UI and the diagnostics screen.
What interprets it is `IntercomTransmission`, a pure `(state, input) -> (state, actions)` reducer
mirrored on both platforms and pinned by `protocol/vectors/intercom/`. Its whole rule is:

```
transmitting = capture_open && !interrupted && !user_muted && gate_open(policy, ptt_held, vox_open)
```

**Gating happens at the WebRTC audio-track level and nowhere else** — `AudioTrack.setEnabled` on
Android, `RTCAudioTrack.isEnabled` on Apple. The capture device, the platform audio session and the
`PeerConnection` are all untouched by a press, a mute or a mode change, and `voice_session_id` does
not move. The enforcement is structural rather than reviewed: the reducer's action vocabulary has
three cases and none of them can open or close capture. TEST_PLAN **A-10** is the hardware form of
the same assertion; `VoiceControllerIntercomTest[s]` is the laptop form, counting capture operations
across 50 presses.

`VOICE_STATE.mic_muted` (PROTOCOL §7.4 — "this peer is transmitting silence") is exactly
`!transmitting`, and the gate is its single source. There is deliberately no second path to the
media stack's mute.

**A stop never waits on the network** ([ADR-021 Amendment A10](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md#amendment-a10--2-december-2026--stopping-transmission-never-waits-on-the-network),
STATUS §4 problem 164). The voice consumer performs `VOICE_*` sends itself, so a release or Mute queued behind
a send the peer is not draining used to leave the track enabled until the keepalive ended the link. Every
track write is now serialised and silences the track whenever the gate — projected over every intercom input
already offered, by the same table — is closed, and a stop's producer applies that silence itself without
waiting for the consumer. Only silence takes that path; opening the gate is still the consumer's.

**Full duplex remains the primary capability.** `gate: none` is the no-gate policy (Modes A and D);
PTT and VOX are fallbacks layered over the *same* live capture path and the *same* WebRTC session,
never a different transport and never a downgrade of the media plane's ability to send and receive at
once.

**Two mode vocabularies, differing by one value.** `VOICE_STATE.mode` has three values because it
describes the gate of a *live voice session*; `AUDIO_STATE.intercom_mode` has four because it
describes *local audio state*, which is meaningful with no voice session at all. Mode E therefore
reports `intercom_mode: "disabled"` and `mode: "ptt"` — it is a PTT policy whose button is never
released, which is what "ptt-disabled" above means. ADR-021 §3 records this as the resolution of a
contradiction in PROTOCOL §4.4's own wording; no wire value or bound changed.

**VOX: the gate is implemented, its level source is not.** The threshold/hangover state machine is
real, deterministic and vector-pinned. Neither pinned WebRTC distribution exposes a fast per-frame
input level through public API — the only level either offers is on the statistics report, which
RideLink polls every 2 s, three orders of magnitude too slow to gate speech — and ADR-021 §6 declines
to hand-write a detector to fill the gap, for the same reason ADR-003 declines custom echo/noise DSP.
So selecting Mode B today means the gate cannot open; `voxLevelSourceAvailable` is `false`, the
intercom card says so on screen, and this is marked **PENDING REAL AUDIO INPUT / LATER HARDENING**.
The −35 dBFS / 700 ms defaults are reasoned starting points for TEST_PLAN A-14, not tuned values.

#### 6.3.2 Intercom/music coexistence ownership (Phase 6)

`IntercomMusicCoexistence` is the single deterministic owner of temporary music effects caused by
voice. Its mirrored pure reducer consumes the interpreted intercom policy, each side's own honest
`SpeechActivity` (never "the outbound track is enabled" — see below), voice and music availability,
playback intent, base volume, route/interruption state, and the owning session generation. One
platform coordinator per process executes its actions through the existing `MusicCoordinator` and
player; the voice controller, UI, and audio-session layer do not set music volume independently. See
ADR-027 and its Amendment A1.

**Continuous transmission is not speech.** `TransmissionGate.none` (Modes A and D) has no gate at
all, so the outbound track is enabled for the whole ride segment the instant capture opens — that is
not evidence anyone is talking, and coexistence must not treat it as such (ADR-027 Amendment A1).
`SpeechActivity` (`.active` / `.inactive` / `.unavailable`) is the honest signal coexistence actually
reduces on: PTT and VOX each have a real one (a button a human holds, or a level a human produces),
so their own gate state is the proxy; a continuous gate reports `.unavailable` unconditionally, and a
new `CoexistenceFallback.speechActivityUnavailable` says so explicitly rather than silently behaving
like permanent silence. The peer side mirrors this from `VOICE_STATE.mode` — `mic_muted == false`
means nothing about speech for a continuous peer either. `VoiceDiagnostics.transmitting` keeps
meaning "the track is enabled"; `localSpeechActivity`/`peerSpeechActivity` are the separate fields
coexistence actually consumes.

Ducking is a temporary multiplier: `effective volume = user base volume × coexistence gain`. Modes A
and B use 25%, Mode C uses 35%, and restoration returns to the exact base-volume value without
changing it. Each change is a deterministic ten-step, 200 ms ramp; reversal continues from the last
applied value, duplicate state creates no second ramp, and player/session generation checks make a
retired completion inert.

Mode D's pause is a local, exact-track suppression layer. It does not emit a second Phase 5 playback
command or move the shared timeline. Speech end resumes only the track instance the coexistence layer
paused and only if playback is still user-intended; a user pause, track replacement, track end, or
session boundary wins. Terminal teardown joins gain restoration and any exact-track resume before
`TeardownComplete`. A reconnect inherits only an outstanding restoration obligation, never an old
speech/PTT edge.

Voice and music failures are independent fallbacks. A voice failure removes the coexistence effect
and leaves music usable; a music failure leaves voice usable. Route-transition timeout and
interruption are explicit diagnostic states and do not create retry loops. `AUDIO_STATE` remains the
effective platform-route report: transition start/settlement and revision behavior are unchanged,
confidence stays `assumed`, and no platform vocabulary is added to the wire. Phase 5 drift correction
continues to suspend while either peer reports `transitioning`, without consuming hard-seek budget.

On iOS, `IosAudioSessionCoordinator` is the sole writer of the process-global `AVAudioSession`.
Music and voice report their needs to it; they do not race category/mode/options writes. The intercom
configuration uses `.playAndRecord`/`.voiceChat` with Bluetooth HFP/A2DP and `mixWithOthers`; RideLink
performs its own per-player ducking rather than asking the system to duck unrelated audio.

### 6.4 Android ride lifecycle and the background-microphone rule

Modern Android forbids starting a microphone foreground service from the background. The design
does not work around that; it is built around it. Ride Mode is a foreground-initiated action, full
stop.

**Required start sequence — the only legal one:**

```
1  RideLink is visibly open (a resumed Activity).                       ← precondition
2  Permissions granted:  RECORD_AUDIO (if intercom),  POST_NOTIFICATIONS,
   BLUETOOTH_CONNECT.  Denials are handled, not assumed away.
3  Readiness gate checks: peer session CONNECTED, audio endpoint present,
   whether the intercom is part of THIS ride.
4  User taps START RIDE.
5  While still foreground-visible, start the ride foreground service with the
   service types this ride needs:
       mediaPlayback                        (always)
       mediaPlayback | microphone           (intercom included)
6  Still foreground-visible: acquire audio focus, select the communication
   device, and OPEN the capture path. This is the moment mic capture becomes
   legal, and it is the only moment it can.
7  User may now lock the screen or switch apps.
8  The foreground service maintains the session, playback and capture for the
   rest of the ride.
```

Step 6 is why the capture device stays open for the whole segment (§6.3): there is no second
legal opportunity to open it once the app is no longer visible.

**Steps 1–3 are a shared pure decision, not a sequence of `if`s** (Phase 2b,
[ADR-021](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md)). `RideStartPolicy` in
`core.audiopolicy` / `RideLinkCore.AudioPolicy` takes a `RideStartRequest` — foreground visibility,
the two permissions, whether the trust gate has passed, whether an endpoint exists, whether capture
is *already* open, whether the intercom is enabled at all — and returns `Allowed`, `Refused(reason)`
or `IntercomDisabled`. Three things follow:

- **The background rule outranks the permission and endpoint checks.** "Bring RideLink to the front"
  is the actionable answer even when a permission is also missing, because a permission dialog cannot
  be shown from the background either.
- **`captureAlreadyOpen` short-circuits the whole thing.** That is the control-reconnect case
  (PROTOCOL §7.8): the media transport must be rebuilt while the screen is locked, and capture must
  **not** be reopened — so the decision is `Allowed(openCapture = false)` and foreground visibility
  is not consulted.
- **`Allowed` carries two separate flags**, `startForegroundServiceWithMicrophone` and `openCapture`,
  because the order between them *is* the platform rule. The caller starts the service while still
  visible and only then opens capture; expressing it as two flags rather than one boolean is what
  keeps that ordering visible at the call site.

Only a resumed `Activity` can honestly claim `appForegroundVisible`, so it is a parameter rather than
something the policy could look up — and the coordinator, which cannot know, never supplies it. The
policy is exhausted by a laptop test on both platforms (`RideStartPolicyTest[s]`, including the whole
2^7 request cross-product asserting that **no** decision ever opens capture from the background);
what remains untested off-device is the platform call itself, which is AF-01/AF-03/AF-04/AF-09.

The intercom notification carries the two lock-screen actions ARCHITECTURE requires — mute and
end-intercom — dispatched to the session owner through a single direct handler with no queue, because
a notification tap with no session to act on should be dropped rather than buffered. Since Phase 9A.5
it is a plain notification of its own, never the `MediaStyle` music notification, whose own actions
Android 13+ does not draw (ADR-022 Amendment A1, STATUS §4 problem 113). **End intercom
is not end session:** PROTOCOL §7.8 keeps those separate, and the control session survives.

**Manifest surface**

| Declaration | Why |
|---|---|
| `RECORD_AUDIO` (runtime) | intercom capture |
| `INTERNET` | local TCP/TLS sockets and WebRTC. Cannot be scoped to the LAN; §11 records that no code path contacts a non-link-local address |
| `POST_NOTIFICATIONS` (runtime, API 33+) | the intercom notification, which is the intercom's lock-screen control surface. The music notification is a media-session notification and is exempt |
| `BLUETOOTH_CONNECT` (runtime, API 31+) | enumerate and name the helmet unit for `setCommunicationDevice()` and for the readiness UI |
| `FOREGROUND_SERVICE` | normal permission |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | required for the `mediaPlayback` service type |
| `FOREGROUND_SERVICE_MICROPHONE` | required for the `microphone` service type |
| `<service android:foregroundServiceType="mediaPlayback|microphone">` | one service, both types declared; the *runtime* start specifies only the types this ride actually uses |

**Verify in the Phase 1 scaffolding spike, do not assume:** whether `NsdManager` mDNS discovery
requires `NEARBY_WIFI_DEVICES` on API 33+. Our reading is that it does not — that permission
governs Wi-Fi scanning, Aware and Direct, not DNS-SD — but this is a permission-manifest
decision that must be settled by running discovery on the real device, not by reading.

**Failure modes, all of which must be handled explicitly**

| Failure | Behaviour |
|---|---|
| `RECORD_AUDIO` denied | Ride starts **music-only**. Service starts with `mediaPlayback` only; the mic is never opened; status shows amber "intercom unavailable — microphone permission". FR-025 satisfied, and test A-07 asserts music still works |
| User wants the intercom later, app already backgrounded | Not possible, and the UI says so plainly: "bring RideLink to the front to turn on the intercom". No attempt to start a microphone FGS from the background |
| `POST_NOTIFICATIONS` denied | The service still runs and the ride still works, but the user loses the lock-screen control surface. The readiness gate asks for it once and explains why |
| `ForegroundServiceStartNotAllowedException` | Caught, logged as a state-machine event with reason, surfaced as "could not start the ride — open RideLink and try again". **Never** retried silently from the background |
| Task swiped from Recents | `onTaskRemoved` ends the session cleanly through `ENDING`: audio released, sockets closed, no orphaned service |
| Process death | Service is `START_NOT_STICKY`. Nothing restarts a microphone FGS in the background. On next launch the app restores persisted session state and the user starts the ride again explicitly |
| Doze / battery optimisation | Handled by *being* a compliant foreground service with a media session. The user may be advised once, in the UI, to exempt RideLink for long rides. No programmatic bypass of platform background rules, ever |

What the notifications say is a pure projection of what is actually active
(`RideNotificationPlanner`, ADR-022 Amendment A1): music only → one media notification, with the
track's own title and no intercom or microphone wording; intercom only → one intercom notification
("Intercom on", the microphone's state, Mute/Unmute and End intercom); both → the intercom
notification holds the non-dismissible foreground slot and the media notification is posted beside
it. The media notification is re-posted whenever the track, its metadata, its duration or the play
state changes, because SystemUI reads the session only when it is posted (STATUS §4 problem 116).
Neither names the other phone or a device.

### 6.5 The effective-audio-state model

Both peers need to know what the *other* peer's audio is actually doing, because "the pillion
can hear you but her music went narrowband" is a diagnosis, not a guess. Two messages carry it
([ADR-016](DECISIONS/ADR-016-effective-audio-capability-model.md)):

| Message | Content | Frequency |
|---|---|---|
| `CAPABILITIES.audio` | declared and static: endpoint class, supported profiles, **`profile_coupling`**, codecs, rate-control support, confidence | once per session |
| `AUDIO_STATE` | effective and runtime: mic open, effective input/output profile and sample rate, derived media quality, route transition, intercom mode | at `CONNECTED`, at ride start, and on every change |

Wire values are platform-neutral by rule — no `A2DP`, `HFP`, `AVAudioSession` or `AudioManager`
string ever appears on the wire. Each platform's route layer maps its own profile names to the
shared vocabulary in exactly one place, which is also the one place Phase 0's measured results
land: they flip `confidence` from `assumed` to `measured` and fix the profile mapping for the
real hardware.

The old model listed an output route and an input route as independent fields. That was wrong for
the ordinary Bluetooth case and wrong in exactly the place the product is most fragile. The
correction is a single explicit field, `profile_coupling`, plus effective state rather than
per-direction wishes.

#### 6.5.1 `AUDIO_STATE` as implemented (Phase 2b, [ADR-021 §7](DECISIONS/ADR-021-intercom-transmission-and-capture-ownership.md))

`AUDIO_STATE` has been specified since Phase 1's correction pass; Phase 2b implements it. **No wire
field, value or bound changed.** What exists now is the code, the bounds enforcement, the revision
rule on both sides, and `protocol/vectors/audio-state/` running on both platforms.

| Property | Where it lives |
|---|---|
| Absent from PROTOCOL §4.1's pre-authentication frame list, so an unauthenticated peer's frame never reaches the app | `ControlSessionManager`'s allowlist, with the refusal *counted*; proven over real TLS with two real unpaired peers |
| A malformed frame is dropped and the control connection survives | `AudioStateCodec` — total and non-throwing, mirroring `VoiceSignalCodec` |
| `revision` strictly increasing per sender per session, **not** reset by a reconnect or a voice rebuild | `AudioStatePublisher`, which returns nothing when the state is unchanged — so `revision` means "the state changed", not "a callback fired" |
| When a sender session genuinely *does* end, the receiver is told: `revision_epoch` is re-minted by the same step that restarts the counter, and by nothing else (§4.4.2, ADR-021 Amendment A7) | `AudioStatePublisher.resetForNewSession(epoch)`, called only from `SessionCoordinator.startDiscovery` |
| A lower or equal revision is dropped **within one `revision_epoch`**; a revision from a *replaced* sender lifetime is dropped and counted separately, and a lifetime the receiver has never held is adopted however low its revision | `AudioStateInbox` |
| No platform vocabulary on the wire | The codec has an explicit field list, and both platforms' tests scan the shared vector data for `a2dp`, `hfp`, `sco`, `AVAudioSession`, `AudioManager`, a device name and a headset model |

**A route change is observable state with a measured duration.** The
`stable -> transitioning -> stable` sequence is `AudioSessionLifecycle`'s — a pure reducer shared by
both platforms, because neither `AVAudioSession` nor `AudioManager` can be executed off a device and
a decision that cannot be tested is a decision that will be wrong. It settles on the **platform's own
callback** (`OnCommunicationDeviceChangedListener` on Android, `routeChangeNotification` with
`.categoryChange` on iOS), never on elapsed time; a timeout exists only so a platform that never
confirms cannot latch `transitioning` for the rest of a ride, and every use of it is counted so a
timer-derived number is never mistaken for a measurement. The measured duration lands in
`AudioRouteSnapshot.lastTransitionDurationUs` — diagnostics only, absent from §4.4's field table and
therefore off the wire — which is what TEST_PLAN IA-03 asks for.

The same reducer owns `shouldResume` (read, not assumed — an interruption that ends without it leaves
the session inactive) and a **strict generation guard**: a media-services reset increments the
generation and every callback naming any other generation is inert, including a real one that used to
be current. That is ADR-020 Amendment A2's rule applied one layer out.

**`AudioRouteSnapshot` is a superset of the wire message.** `interrupted`, `lastChangeReason` and
`lastTransitionDurationUs` are diagnostics §4.4 does not carry, and the codec's explicit field list is
what keeps them off the wire rather than a reviewer noticing.

---

## 7. Clock synchronisation and synchronised playback

Satisfies FR-013. Uses monotonic clocks only — `System.nanoTime()` / `SystemClock.elapsedRealtimeNanos()`
on Android, `DispatchTime.now().uptimeNanoseconds` (`mach_absolute_time`) on iOS. Wall-clock time
is never used for scheduling; NTP steps and user clock edits would otherwise inject jumps.

### 7.1 Offset estimation

The two devices' monotonic clocks have unrelated epochs, so we estimate the offset with an
NTP-style exchange on the control plane:

```
A sends  PING  { t1 = A.mono() }
B replies PONG { t1, t2 = B.mono() on receive, t3 = B.mono() on send }
A records t4 = A.mono() on receive

rtt    = (t4 - t1) - (t3 - t2)
offset = ((t2 - t1) + (t3 - t4)) / 2      # add to A's clock to get B's
```

Filtering, because a single sample on Wi-Fi is worthless:

1. Collect 11 samples, ~50 ms apart, at `CONNECTING` and every 10 s thereafter.
2. Discard any sample whose `rtt` exceeds `2 × min(rtt)` in the window — asymmetric queueing delay is the dominant error and it only ever *inflates* RTT.
3. Take the **offset of the minimum-RTT sample** as the estimate; the lowest-RTT exchange is the least distorted one.
4. Smooth across windows with an EWMA (α = 0.2) and expose the residual spread as jitter (FR-023).
5. Reject a new estimate that moves the offset by more than 30 ms unless two consecutive windows agree — this rejects transient Wi-Fi power-save stalls.

`session_time` = leader's monotonic clock. Every device converts:
`session_time = local_mono + offset_to_leader` (leader's offset is 0).

**Readiness gates scheduling, and it is not the same as having a number** (Phase 5,
[ADR-024 §2](DECISIONS/ADR-024-synchronized-playback-integration.md)). The estimate is *ready* only
once a window has been accepted or confirmed, and stops being ready the moment rule 5 rejects one
pending confirmation, or a window produces no estimate at all. A synchronised command is never
issued or scheduled against a clock in that state; the last accepted offset stays in place for
playback already in flight, and **local playback is untouched** — the ride keeps its music, it simply
stops being synchronised until the estimator is healthy again. The leader waits for its own estimator
too, even though its offset is zero by definition: it cannot observe the follower's convergence, and
its own first accepted window is the best evidence that both bursts completed on a healthy link.

`ClockSync` also produces the **`rtt_p95`** §7.2's scheduling lead needs, from a bounded window fed by
every **accepted** `PONG` (keepalive included, not only the burst samples) — one answering a `PING` this
side sent on this connection within 6 s, once ([ADR-031 §3](DECISIONS/ADR-031-local-termination-never-waits-on-the-peer.md));
a `PONG` answering nothing measures nothing and feeds nothing. There is one clock/RTT estimator per
session and no second RTT tracker anywhere in the codebase.

### 7.2 Scheduled start

```
1. resolve track by content_hash
2. if peer lacks it → transfer, then confirm possession (§8)
3. leader picks  effective_at = session_now + LEAD,  LEAD = max(120ms, 4 × rtt_p95)
4. leader broadcasts PLAY { track_hash, position_ms, effective_at, command_seq }
5. each device converts effective_at → its own local monotonic deadline
6. each device pre-rolls the decoder, then starts at that deadline
```

Step 2's "confirm possession" is the gate REQUIREMENTS §9.4 requires: a track present on only one
phone cannot begin synchronised playback. A peer holds content if its synced manifest advertises it
**or** it reported verifying a transfer this device served it in this session — the latter because a
manifest is generated from the Phase 3 library alone, so a track the peer holds only in its verified
Phase 4 cache appears in no manifest ([ADR-024 §7](DECISIONS/ADR-024-synchronized-playback-integration.md)).

A deadline that has already passed by the time a device is ready to act on it is **applied
immediately and counted**, never skipped and never scheduled backwards (PROTOCOL §5 rule 2).

Pre-roll before the deadline is what makes this work — both platforms need tens of milliseconds
to open and prime a decoder, and doing it after the deadline guarantees a late start.
Android: `ExoPlayer` prepared and paused at `position_ms`, released at the deadline.
iOS: `AVAudioPlayerNode.scheduleSegment(at: AVAudioTime(hostTime:))` — the engine starts it in
the render thread, which is materially more precise than a timer callback.

**Who owns the transport controls** ([ADR-024 Amendment A14](DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a14--23-september-2026--finishing-distributed-authority-never-reopens-local-transport-ownership)).
Every local control — lock screen, Control Center, `MediaSession`, the in-app music controls and
Ride Mode — goes to `MusicCoordinator`, which asks its synchronised gate first. The gate answers from
one fact, `syncEnabled && role != nil`: set by an explicit activation (local Play-synced, an
authoritative command accepted from the leader, the leader serving a follower's intent) and cleared by
every exit (End Ride, Play locally, fail-closed, a control-lifetime reset). It is **never** derived from
`SyncState`: an obligation already delivered or accepted before End Ride may finish after it and report
SCHEDULED/SYNCED, and the role survives End Ride with the control connection, so neither is evidence
that a fresh press may become synchronised authority. The coordinator enforces the same fact again
where a fresh local command is admitted and stamped, because a press can race a boundary and the
synchronised-playback cards call the coordinator directly. iOS reads it synchronously from a lock-backed
mirror the coordinator writes in the same actor step (`TransportOwnershipBox`); Android reads the
coordinator's `@Volatile` fields.

**What something outside the app may do** ([ADR-022 Amendment A2](DECISIONS/ADR-022-media-session-without-mediasessionservice.md#amendment-a2--2-december-2026--an-external-controller-drives-transport-through-the-coordinator-and-nothing-else-sec-010),
SEC-010). The Android `MediaSession` is reachable by the lock screen, SystemUI, a Bluetooth target, a
helmet's keys and any app holding its token, and it grants all of them the same thing: **transport,
through `MusicCoordinator`, and nothing else**. Every mutating `Player` method of `MusicSessionPlayer` is
overridden. Play, pause and `setPlayWhenReady` become `play()`/`pause()`; **Stop becomes `pause()`** (a
synchronised pause, never one phone unloading); seeks, seek-to-default and fast-forward/rewind become
`seek()`; next/previous become `next()`/`previous()`; everything else (prepare, speed, repeat, shuffle,
volume, media items, release) is refused. What a controller is *offered* is `ExternalControlPolicy`, and the
session's connection grant is the same set with no session commands. The player's owner drives `ExoPlayer`
directly and is unaffected — load, pre-roll, the drift rate and the coexistence gain never pass through the
session. iOS's `NowPlayingController` registers only play, pause, next, previous and change-position, each
routed to its `MusicCoordinator`, so the two platforms have the same shape.

### 7.3 Drift correction

Two independent crystals will diverge (typically 10–50 ppm ⇒ 36–180 ms/hour), so measure and
correct — but the brief is explicit that constant seeking for tiny errors is wrong.

Every 5 s both devices report `POSITION_REPORT { track_hash, position_ms, at_session_us, playing,
playback_rate }`.

**Each device measures its own drift against the authoritative timeline**
(Phase 5, [ADR-024 §10](DECISIONS/ADR-024-synchronized-playback-integration.md), refining this
section's earlier "the leader computes and applies"; who then corrects is ADR-004 Amendment A1's
rule, below). Drift is
`actual local position − expected position at the current session time`, where "expected" comes from
the anchor the last accepted command set — never one phone's reported position minus the other's,
because those two numbers are sampled at different session instants and separated by a network delay,
so their difference is not a drift. Both phones tracking one authoritative timeline converges to the
same result with strictly less to go wrong, and it keeps correcting through a moment when reports are
not arriving.

The peer's `POSITION_REPORT` is still consumed and still produces a number: **the peer's** drift
against that same timeline, which is FR-023's `music_drift_ms`. It is diagnostics and corrective
input, never a command, and it can never outrank one. It is bound to the current playback epoch by
`track_hash` **and** `at_session_us >= ` the timeline's anchor, so a report from a previous play of
the same track is inert.

**The ladder corrects the inter-phone error, and only the follower corrects**
([ADR-004 Amendment A1](DECISIONS/ADR-004-local-synchronized-playback.md#amendment-a1--22-october-2026--correct-the-inter-phone-error-not-a-lag-both-phones-share),
STATUS problem 131). Both phones' outputs lag the timeline by about the same output latency (two
Android phones measured ≤ 2 ms apart while each read about −0.5 s). So the ladder's input is **this
device's drift minus the leader's**, both against the same timeline, each at its own sampled
instant:
- **The leader's output is the reference**, so the leader never corrects for drift. A lag both phones
  share is never chased. A differential lag, such as one phone's Bluetooth path, is corrected as any
  other error.
- **A leader report is usable only when it is settled.** It must be `playing`, sampled ≥ 1.5 s after
  the anchor, ≤ 12 s old, stamped no later than this device's own sample, and measured against the
  timeline's current anchor (a re-anchor makes an earlier drift meaningless). The local sample must
  also be ≥ 1.5 s past the anchor and past this
  device's last hard seek. Without such a report the ladder decides nothing and releases any nudge
  to 1.0.
- **A hard seek lands where the reference output will be once this device's output has restarted.**
  The target is `expected + leader drift + restartCompensationMs`. Media3's position stands still
  while an `AudioTrack` restarts, so a seek re-incurs the latency it was meant to remove. The
  compensation is learned from each seek's own residual, clamped to 0–1 000 ms, kept across playback
  epochs, and forgotten on any route change. A route change is either peer transitioning, or this
  device's own count of route transitions begun having moved, which catches one that came and went
  between two ticks. The route is checked before every early return, so this holds while paused and
  after a sync failure too.
- **Every position used for synchronisation is a live read at its own instant**
  (`SyncPlayerPort.samplePosition`), never the 250 ms UI cache paired with "now".

The ladder below is unchanged. Its input is that inter-phone error:

| \|drift\| | Action | Why |
|---|---|---|
| < 25 ms | nothing | below perceptual threshold for two co-located listeners; correcting adds artefacts |
| 25–120 ms | **rate nudge**: playback rate ×(1 ± 0.002) until drift < 15 ms, then restore 1.0 | 0.2 % is ~3.5 cents — inaudible; corrects 100 ms over ~50 s |
| > 120 ms | **hard seek** to the computed position | already audible as echo; a single clean seek beats a long slew |
| > 2000 ms, or 3 hard seeks in 60 s | declare sync failure, drop to independent playback, surface amber status | honours FR-025 rather than seeking forever |

The ladder is **suspended** while either peer reports `AUDIO_STATE.route_state:
"transitioning"` (§6.5). A route change stalls the render path for a moment; correcting for that
would chase an artefact and could trip the sync-failure counter for no reason.

Rate nudging is the interesting part and is available on both platforms:
`ExoPlayer.setPlaybackParameters(PlaybackParameters(speed))` and
`AVAudioUnitVarispeed` / `AVAudioEngine`'s rate. Both resample rather than change pitch
audibly at 0.2 %.

**Hysteresis is the gap between the tiers, not a separate mechanism.** A nudge engages at
|drift| ≥ 25 ms and disengages only once |drift| < 15 ms — never merely on falling back below the
engage threshold — and a nudge already at the requested rate re-emits nothing. There is no input that
both engages and releases, which is what makes oscillation impossible rather than unlikely. The
**third** qualifying hard seek inside 60 s becomes the failure declaration rather than a third seek:
seeking a third time in a minute is the definition of not converging.

Whenever correction ends — converged, suspended by a track change, a declared failure, a session
loss, or the user leaving synchronised mode — the playback rate is restored to **exactly 1.0**. The
ladder never leaves 0.998 or 1.002 behind on the local player.

**Targets** (reconciled in [ADR-008](DECISIONS/ADR-008-requirement-conflict-resolutions.md)):
hard acceptance ≤150 ms, product target <100 ms, stretch <50 ms. The dead-band above is set so
that steady-state error stays under 25 ms, which leaves ample margin. **None of the three has been
measured**: every figure Phase 5 produces is a *software* scheduling number, and mouth-to-ear or
speaker-to-speaker alignment includes a decoder, a mixer and two Bluetooth hops that no laptop test
touches.

---

## 8. Music library, catalogue and transfer

### 8.1 Track identity ([ADR-005](DECISIONS/ADR-005-content-hash-track-identity.md))

Two-tier, because hashing a large library on a phone is I/O- and battery-expensive (NFR-03):

| Tier | Definition | Cost | Used for |
|---|---|---|---|
| `quick_id` | `SHA-256(size_bytes ‖ first 64 KiB ‖ last 64 KiB)` | ~1 ms/file | indexing, change detection, catalogue display |
| `content_hash` | `SHA-256(entire file)` — **authoritative** | ~50 ms/file | transfer dedupe, transfer validation, all protocol references |

`content_hash` is computed lazily in a background job and **always** before a track can be
offered, requested, or played in a synchronised session. A track without a `content_hash` is
not eligible for sync — this makes the invariant structural rather than a thing to remember.

`content_hash` identifies **an exact file**, not a musical work. Two different rips of the same
song are two tracks, correctly, since they cannot substitute for each other in a byte-transfer.
To keep the UI sane we additionally derive a non-authoritative `work_key` =
`normalize(artist) ‖ normalize(title) ‖ round(duration_ms, 2s)` used *only* to group
near-duplicates visually. It never drives transfer or identity — the brief's warning about
filenames applies equally to fuzzy metadata keys.

### 8.2 Catalogue

On reaching `CONNECTED`, peers exchange a compact manifest (`quick_id`, `content_hash`,
`work_key`, and display metadata only — never full paths, per §11). Each side computes
presence locally:

`LOCAL_ONLY` · `PEER_ONLY` · `BOTH` · `TRANSFER_PENDING` · `TRANSFERRING` · `TRANSFER_FAILED`

**Manifests are paginated, not sent as one message.** A 5 000-track manifest is on the order of
a megabyte of JSON and cannot fit the 256 KiB control-frame cap — and the cap is right, so the
manifest changes shape instead. The wire form is a bounded `MANIFEST_BEGIN` → *n* ×
`MANIFEST_PAGE` → `MANIFEST_END` sequence, sized by encoded bytes rather than entry count, with
a deterministic digest at the end
([PROTOCOL §8.1](PROTOCOL.md#81-paginated-manifest-synchronisation),
[ADR-013](DECISIONS/ADR-013-paginated-manifest-sync.md)).

Two properties the domain layer must preserve:

- **Nothing partial is ever promoted.** Pages accumulate in staging; the live catalogue and its `manifest_revision` change only when `MANIFEST_END` validates page count, entry counts and digest. An interrupted synchronisation leaves the previous manifest untouched and restarts from the beginning. This is the same rule as file transfer's atomic promote (§8.3), applied to metadata.
- **Deltas obey the same limits.** `manifest_revision` still drives incremental sync, and a delta is carried by the same paginated framing, so a large library edit produces several bounded frames rather than one oversized one.
- **Staging is bounded as it fills** ([ADR-013 Amendments A1 and A2](DECISIONS/ADR-013-paginated-manifest-sync.md), SEC-012). Announced totals are enforced on every page, a page must carry at least one item, and at most 50 000 items and 32 MiB of **staged cost** (64 bytes per item plus the UTF-8 length of its strings — an accounting of metadata, not of process memory; measured retained memory is recorded in ADR-013 Amendment A2) are ever staged (`ManifestStagingLimits`). Two deadlines bound an open synchronisation (`ManifestSyncDeadlines`): PROTOCOL §8.1 rule 6's 10 s, re-armed only by a frame that advances it, and rule 12's 300 s for the whole synchronisation, never re-armed. Staging grows in place: the iOS coordinator applies the reducer to its stored state with `inout`, never by value.

Nothing is transferred automatically — transfer is on demand or explicit (FR-011, §9.4).

Manifest paging lives in `core`'s `manifest` package: page assembly, the digest, and the
receiver's staging state machine are all pure functions over lists, and are therefore driven
entirely by shared vectors (`manifest-paging/`, `manifest-paging-errors/`).

### 8.3 Transfer (Phase 4)

Chunked frames on a dedicated TLS connection, so a 40 MB file cannot head-of-line-block a
`PAUSE` command:

```
REQUEST → OFFER(size, chunk_size=64KiB, total) → [CHUNK(idx, bytes)] × n → COMPLETE(sha256)
```

Invariants, all from §11 and the brief's transfer rules:

- Bounded memory: one chunk in flight; stream straight to disk. Never buffer a whole file.
- Write to `cache/incoming/<content_hash>.part`, never into the library.
- **Admitted before written, bounded while written** ([ADR-023 Amendment A8](DECISIONS/ADR-023-bulk-transfer-session-binding.md), SEC-012): the offer's size must equal the manifest entry the download was requested from and fit with 256 MiB to spare (`TransferAdmission`), else nothing is opened; a chunk past `size_bytes` is refused before it reaches the `.part` (`ByteBudgetChunkSink`), and a failed write ends the transfer at once. One download at a time, so the `.part` is the only temporary storage held.
- On `COMPLETE`: verify byte count **and** recompute SHA-256 over what was written to disk — not over what we think we received.
- **Atomic promote only on match**: `rename()` into an app-owned **verified transfer cache** —
  distinct from the Phase 3 library table, not merged into it (REQUIREMENTS §16's
  `TrackPresence{local_available, cached, …}` already keeps these as separate booleans). A peer's
  catalogue disappearing after disconnect, or a cache entry later being evicted, must never delete
  or shadow a track the user actually imported. A mismatch deletes the partial and reports failure;
  there is no path by which an unverified byte becomes trusted content.
- The bulk connection is pinned to the same `identity_spki_sha256` as the control connection, and
  is further bound to the authenticated control session that authorised the transfer — at most one
  **live** bulk listener at a time (not one per transfer), a single-use token per transfer, both
  invalidated the moment that session ends or a reconnect starts a new one
  ([ADR-023](DECISIONS/ADR-023-bulk-transfer-session-binding.md), Amendment A1, narrowed by
  Amendment A5). A listener never outlives its own session and never spans two `session_id`s; a
  session may open a replacement within its own life if a cancelled pending accept ends the current
  one, which is why `TRANSFER_OFFER` carries `bulk_port` per offer and a requester may never reuse
  a port from an earlier one.
- **The bulk listener's lifetime is explicit, and nothing may publish into a lifetime that has
  ended** ([ADR-023](DECISIONS/ADR-023-bulk-transfer-session-binding.md) Amendment A5). `bind()`
  suspends; a session boundary can land inside it — on iOS specifically because an `actor` is
  *reentrant* across `await`, so actor isolation alone never prevented this. Both transports carry a
  listener epoch, bumped **before** anything is torn down and re-checked at the publication point:
  a bind belonging to an ended lifetime closes what it bound and fails rather than resurrecting a
  listener for a session that is over.
- **The provider's wait for the requester's bulk connection is a named, cancellable operation phase**
  ([ADR-023](DECISIONS/ADR-023-bulk-transfer-session-binding.md) Amendment A5). `serve` claims
  `WaitingForAccept(transfer_id)` *before* parking in `accept()`, so an explicit `TRANSFER_CANCEL`
  ends that wait promptly (by ending the listener's lifetime — the next transfer binds a fresh one)
  and also drops the cancelled transfer's `bulk_token`. Amendment A4's 30 s accept bound remains, as
  defence in depth for the cases where no cancellation ever arrives.
- **Post-acquisition provider authorisation requires both halves**
  ([ADR-023](DECISIONS/ADR-023-bulk-transfer-session-binding.md) Amendment A5): after a provider
  operation acquires `BulkOperationGate`, every later suspension point re-checks gate ownership
  **and** that the session which authorised it is still live, through the pure, mirrored
  `BulkOperationGate.stillAuthorises(...)`. Gate ownership alone (Amendment A3) is not equivalent:
  a session boundary bumps the live generation/epoch before it invalidates the gate, so there is an
  interval in which the gate still names an operation the session has already left behind.
- **Operation ownership** ([ADR-023](DECISIONS/ADR-023-bulk-transfer-session-binding.md) Amendment
  A1): `SharedLibraryCoordinator`'s transfer state is fenced by a small pure, mirrored primitive —
  `core.transfer.OperationFence` / `RideLinkCore.Transfer.OperationFence` — rather than by routing
  every step through `TransferReducer` (a deliberate, disclosed simplification, not a second state
  machine). A superseded operation (cancelled by the user, or invalidated by a session boundary)
  can never again mutate transfer state, however late its own coroutine/`Task` cleanup runs;
  `BulkTransportManager.cancelActive(transferId)` / `TransferManager.cancelActive(transferId:)`
  terminate the operation that `transfer_id` owns, so cancellation actually stops the I/O rather
  than merely requesting cooperative cancellation. Scoping it to a `transfer_id` is what stops a
  stale cancel closing a newer, unrelated operation (Amendment A3 on iOS, A5 on Android).
- **Cache-only playback** (brief §19): a verified Phase-4 cache entry that was never imported into
  the Phase 3 library still plays through the *existing* one player/one queue —
  `MusicCoordinator.playExternalVerifiedCachedTrack` (and its Swift mirror) mint a fresh, local-only
  `LocalEntryId` for it, held in a small coordinator-owned map, never written to
  `LibraryRepository`. Provenance stays distinct: LOCAL IMPORTED and VERIFIED PEER CACHE are
  different storage origins, never merged into one row.
- Progress and cancellation throughout; `.part` files are swept on startup.
- Chunk indices are explicit in the frames, so **resume** is a later addition (skip received indices) and not an architectural change. Deferred from V1, per FR-011's "if practical".

### 8.4 Platform library access — a real asymmetry

| | Android | iOS |
|---|---|---|
| Source | `MediaStore.Audio` + user-granted folders via `ACTION_OPEN_DOCUMENT_TREE` | app container only; user imports via `UIDocumentPicker` / Files / Share sheet |
| Reach | effectively the whole on-device library | **only what was explicitly imported** |
| Recursion | yes, within granted trees (FR-007) | yes, within imported folders |

This is a platform constraint, not a design choice: iOS gives no app read access to another
app's media, and Apple Music tracks are DRM-protected and unreadable as files. So the pillion's
catalogue starts empty and fills by import or peer transfer. `MPMediaLibrary` is deliberately
not used — it cannot yield transferable files for protected content, and it would give the UI a
list of tracks that can never be shared. See
[ADR-009](DECISIONS/ADR-009-ios-music-library-scope.md).

Practically: the rider's Android phone is the library of record and the iPhone acquires tracks
over the peer link. The architecture is symmetric; only the initial content is not.

### 8.5 Formats

MP3, AAC, M4A required (§9.1 P0). FLAC enabled on Android (ExoPlayer, native) and on iOS
(`AVAudioFile` decodes FLAC) — cheap to allow, so it is allowed, but not a V1 acceptance
criterion.

---

## 9. Module structure

Clean **boundaries** matter; a large *count* of build modules does not. For a two-device personal
project, ~20 Gradle modules would mean convention plugins, a version-catalogue-per-module
discipline and a dependency-wiring surface far larger than the code it separates. The boundaries
below are the same ones the layering of §2 describes; only the number of build units is smaller
([ADR-014](DECISIONS/ADR-014-initial-module-structure-and-di.md)).

### 9.1 Android — five Gradle modules

```
android/
├── settings.gradle.kts
├── gradle/libs.versions.toml         # single version catalogue (all pins)
├── gradlew, gradle/wrapper/          # committed — reproducible builds
│
├── app/            [Android app]     Compose UI, navigation, SessionCoordinator,
│                                     manual DI graph, foreground service, notification
│   └── src/main/kotlin/…/{ui/, session/, service/, di/}
│
├── core/           [pure JVM]        THE DOMAIN. No Android SDK on its classpath.
│   └── …/{model/, protocol/, sessionfsm/, sync/, security/, voice/,
│           audiopolicy/, queue/, manifest/, hashing/, logging/}
│
├── network/        [Android lib]     …/{discovery/, control/, security/, transfer/, voice/}
├── audio/          [Android lib]     …/{player/, route/}
└── data/           [Android lib]     …/{database/, library/, settings/, trustedpeers/}
```

**How the hard rule of §2 is enforced:** `core` is a plain `kotlin("jvm")` library. The Android
SDK is not on its compile classpath, so `import android.*` does not compile — a stronger and
cheaper guarantee than a lint rule. `core` is also where every shared test vector runs, on the
JVM, in seconds, with no emulator.

**Dependency direction**

```
app  ──►  network │ audio │ data  ──►  core
app  ──►  core
```

- `core` depends on nothing in the project.
- `network`, `audio` and `data` never depend on each other. Anything they need in common belongs in `core`.
- `app` is the only module that may see everything, which is exactly what a composition root and an orchestrator need.
- Feature UI does not own domain state. `SessionCoordinator` lives in `app/session/`, is the single owner of session state (§3 rule 4), and holds the *pure* FSM from `core`. View models observe it; none of them hold a connection.

`app` is therefore the module to watch: if `session/` grows uncomfortable inside it, extracting
`session` to a sixth module is a *move*, not a redesign, precisely because the FSM it wraps is
already pure and already in `core`. Same for splitting `network` if the voice wrapper becomes
large. Packages are promoted to modules when there is a reason, not in advance.

No `build-logic/` convention plugins in the initial build: five build files do not contain enough
duplication to justify them. `gradle/libs.versions.toml` still pins every version.

### 9.2 iOS — two local packages plus the app target

```
ios/
├── RideLink.xcodeproj                # committed: project.pbxproj + shared schemes
├── RideLink/                         # @main, navigation, SwiftUI views,
│                                     # SessionCoordinator, DI wiring, Info.plist
│
└── Packages/
    ├── RideLinkCore/                 # THE DOMAIN — one target, mirrors android core/
    │   └── Sources/RideLinkCore/{Model/, Protocol/, SessionFSM/, Sync/, Security/,
    │                              Voice/, AudioPolicy/, Queue/, Manifest/,
    │                              Hashing/, Logging/}
    │
    └── RideLinkPlatform/             # Apple frameworks — one target
        └── Sources/RideLinkPlatform/{Discovery/, Control/, Security/, Transfer/,
                                      Voice/, Player/, Route/, Library/, Sync/,
                                      Coexistence/, RideMode/}
```

`RideLinkCore`'s import allowlist is **`Foundation` and `CryptoKit` only.** Forbidden: `UIKit`,
`SwiftUI`, `AVFoundation`, `Network`, `CoreBluetooth`, `MediaPlayer`. Enforcement is mechanical
rather than aspirational: `RideLinkCore` builds and its tests run under `swift test` for
**macOS**, so an accidental iOS-only import fails on a laptop in seconds. That is the exact
mirror of the JVM guarantee on the Android side, and it is the reason `RideLinkFeatures` is not a
separate package — SwiftUI views live in the app target where they can see everything, and
isolating them buys nothing.

Concurrency: `SessionCoordinator`, `ControlChannel` and `TransferManager` are `actor`s — each
owns mutable state touched from network and UI contexts, which is exactly the case actors are
for. `RideLinkCore` types are `Sendable` value types.

**Phase 5 additions** (ADR-004, ADR-024). Android: `core.playback` (the pure tables —
`CommandOrderGate`, `ScheduledCommand`, `PlaybackTimeline`, `DriftController`, `SharedQueue`),
`core.sync.SessionClock`, `core.protocol.{PlaybackCodec, QueueCodec}`, `network.playback.PlaybackRelay`
and `app.sync.SyncPlaybackCoordinator`. iOS mirrors each in `RideLinkCore.Playback`,
`RideLinkCore.Sync`, `RideLinkCore.Protocol` and `RideLinkPlatform.Control` — with
`SyncPlaybackCoordinator` in **`RideLinkPlatform`, not the app target**, because the app target has
no test target and its Android twin is unit-tested. Only the adapters over `MusicCoordinator` stay in
the app. Since [ADR-024 Amendment A14](DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a14--23-september-2026--finishing-distributed-authority-never-reopens-local-transport-ownership),
and for the same reason, `SyncPlaybackGate`, its one implementation `SyncPlaybackGateAdapter` and
`SyncPlaybackPresenter` live in `RideLinkPlatform/Sync/` as well: the gate's answer is authorisation,
and it has to be exercised for real. The adapters that touch the app's `MusicCoordinator`,
`SharedLibraryCoordinator` and `SessionCoordinator` remain in the app.

`network.control.ControlRelays` also appeared in Phase 5: the five message-family relays
(`VOICE_*`, `AUDIO_STATE`, `MANIFEST_*`, `TRANSFER_*`, Phase 5) were five near-identical
construction blocks inside `ControlSessionManager`, and adding a sixth took that class past detekt's
`LargeClass` ceiling. `config/detekt/detekt.yml` records that the headroom bought for it in Phase 2a
"is the last of it", so the answer was the extraction that file prescribes rather than another raise.

**Inbound provenance across the whole control plane** ([ADR-025](DECISIONS/ADR-025-inbound-control-frame-provenance.md)).
`ControlSessionManager` binds every inbound frame at the read to the connection it came from
(`ReadFrameBinding`, [ADR-024 Amendment A7](DECISIONS/ADR-024-synchronized-playback-integration.md))
and hands that authorisation down rather than letting any relay, sink or coordinator rebuild it from
live state. Two names, deliberately different: `ReadFrameBinding.generation` is what authorised
*this frame* and never changes; `ControlSessionManager.liveAuthenticatedGeneration` is which session
is authenticated *right now* and is `null` between sessions. Every relay compares them and refuses a
retired frame; `MANIFEST_*`/`TRANSFER_*` additionally carry the generation to their sink, because
those two consumers defer their apply. Phase 5 is the one family **not** refused at the relay — its
`Phase5FrameQueue` ledger exists to attribute a retired frame rather than to never see it. The
pre-authentication family (PROTOCOL §4.1's closed list) carries no generation at all and is bound to
its connection instead. On iOS the authenticated-connection record lives in a lock-backed box, as its
only storage, so those comparisons stay synchronous and no `await` enters a relay callback.

### 9.3 The shared seam

`protocol/` at the repo root is the single source of truth for the wire format, consumed by
both platforms' test suites:

```
protocol/
├── README.md
├── schema/          # JSON Schema per message type (added in Phase 1 alongside the codecs)
└── vectors/         # golden encode/decode cases + expected sync/queue/diff outcomes
```

Both Android `core` and `RideLinkCore` run the *same* `vectors/` files. A wire incompatibility
then fails a unit test on a laptop instead of appearing as a mystery on a motorcycle. The same
technique covers the clock estimator, the drift ladder, queue conflicts, manifest paging, the
SAS, SPKI pin checks and connection deduplication —
[PROTOCOL §11](PROTOCOL.md#11-test-vectors) is the full list.

---

## 10. Build tooling and dependencies

Selection rule from the brief: platform API first, then a well-established library, then a
small specialised one. Everything pinned.

### 10.1 Android

| Need | Choice | Justification |
|---|---|---|
| Build | Gradle KTS + version catalogue | reproducible, one place for pins. No convention plugins at five modules (§9.1) |
| SDK levels | `minSdk 31`, `compileSdk 36`, `targetSdk 36` | [ADR-011](DECISIONS/ADR-011-platform-baselines.md) |
| JDK | Gradle toolchain pinned to **JDK 21**; JVM target 21 | The machine's default `java` is Temurin 25, ahead of what AGP supports. JDK 21 is installed at `/opt/homebrew/opt/openjdk@21`. Pin it explicitly — `jvmToolchain(21)` plus `org.gradle.java.installations.paths` in `gradle.properties` — rather than inheriting `JAVA_HOME`, or the first build fails confusingly |
| Language/UI | Kotlin, Jetpack Compose (BOM) | required by brief |
| Async | kotlinx-coroutines, Flow | required by brief |
| JSON | kotlinx-serialization-json | compile-time codegen, no reflection, exact-shape control for the envelope |
| DB + search | Room (+ FTS4) | official; FTS gives FR-008 search without hand-rolled indexing |
| Playback | androidx.media3 (ExoPlayer + MediaSession) | format coverage, precise seek, playback-rate control; a real `MediaSession` owned by the existing ride foreground service (not a `MediaSessionService` subclass) solves FR-019 — [ADR-022](DECISIONS/ADR-022-media-session-without-mediasessionservice.md) |
| Voice | `io.github.webrtc-sdk:android` **`144.7559.14`** (Chromium M144), BSD-3-Clause | Google publishes no current Maven artifact; this is the maintained community build of *unmodified* upstream WebRTC. **Pinned exactly** (never a range) and supply-chain reviewed: four ABIs, only `org/webrtc` + `org/jni_zero` classes, no permission or service in its manifest, and no telemetry endpoint in the binary. [ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md), [evidence](test-results/phase2a-webrtc-spike-20260828.md) |
| DI | **manual constructor injection** | No framework in V1. [ADR-014 §2](DECISIONS/ADR-014-initial-module-structure-and-di.md#2-dependency-injection) |
| Preferences | DataStore + Keystore | Keystore for the device identity keypair; no secret in plaintext prefs |
| Tests | JUnit, kotlin.test, Turbine, MockK, Robolectric, androidx.test, **Conscrypt (test-only)** | Turbine for Flow assertions; Robolectric keeps route-logic tests off-device. Conscrypt is `testImplementation` **only** and never reaches an APK: Android's own TLS stack *is* Conscrypt, and its exporter is reached on device through `android.net.ssl.SSLSockets`, a class that does not exist on a plain JVM — without it, the test that proves two peers derive the same six-digit SAS could not run anywhere but a phone (ADR-018) |
| Static analysis | Android Lint + ktlint + detekt | detekt catches the complexity that Lint does not |

Discovery, TLS, audio routing, hashing: **platform APIs, no dependency.**

### 10.2 iOS

| Need | Choice | Justification |
|---|---|---|
| Build | Xcode project + two local SPM packages | no extra tooling; `swift test` for the pure package |
| Deployment target | **iOS 26.0** | [ADR-011](DECISIONS/ADR-011-platform-baselines.md) |
| Language/UI | Swift 6, SwiftUI, strict concurrency | required by brief |
| Discovery/transport | Network framework | `NWBrowser`/`NWListener`/`NWConnection` — named in the brief; includes TLS |
| Crypto/hash | CryptoKit | SHA-256, HKDF — platform, audited |
| Playback | AVFoundation (`AVAudioEngine`) | sample-accurate `scheduleSegment(at:)` is required by §7.2 |
| Audio session | AVAudioSession | required by brief; two configurations per §6.2 |
| DB + search | **GRDB.swift** | needs SQLite **FTS5** for search parity with Room FTS; Core Data/SwiftData make FTS awkward. Actively maintained, single-purpose. *Alternative considered:* raw SQLite3 C API — no dependency but materially more code |
| Voice | `stasel/WebRTC` **`152.0.0`** exact (Chromium M152), BSD-3-Clause | Maintained SPM distribution of *unmodified* upstream WebRTC. An SPM `binaryTarget`, so its SHA-256 is verified at resolve time — checked independently against the published release. `NSPrivacyTracking: false`, no collected data types, no tracking domains, no upload endpoint. Its XCFramework carries a **macOS** slice, which is what lets `swift test` run real DTLS-SRTP/Opus media on a laptop — re-verified on every version bump, because losing it would silently take that test with it. Pinned at `151.0.0` until upstream deleted that release; see ADR-020 Amendment A1 and the availability risk in §12. [ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md), [evidence](test-results/phase2a-webrtc-spike-20260828.md) |
| DI | manual constructor injection | same decision as Android |
| Tests | Swift Testing + XCTest | Swift Testing for the pure package; XCTest for anything needing a host app |
| Static analysis | SwiftLint + SwiftFormat | standard, CI-friendly |

### 10.3 Dependency count

Three third-party dependencies **shipped**: WebRTC (×2 platforms) and GRDB. Everything else is
platform API. No DI framework, no analytics SDK, no ad SDK, no crash reporter, no network client
library (NFR-05, §11). WebRTC is the only large one, and it is the one the brief mandates.

One **test-only** dependency: Conscrypt on the Android side, for the reason in §10.1. It is in no
`implementation` configuration, so it cannot reach an APK — and the count above is about what
ships, which is what NFR-05 is about.

Identity and TLS add **no** dependency on either platform: Android Keystore, the iOS Keychain,
`Network.framework` and JSSE are all platform API, and the DER encoder is ~150 lines of our own
pure code pinned by shared vectors (ADR-017).

---

## 11. Privacy and security posture

Encoded as build- and code-level rules, not just intentions:

1. Android `INTERNET` permission is required for local sockets and cannot be scoped to LAN; there is no code path that contacts a non-link-local address. iOS declares `NSLocalNetworkUsageDescription` and Bonjour services only. Full Android permission list: §6.4.
2. No analytics, advertising, telemetry or crash-reporting SDK. A dependency-allowlist check in CI is a Phase 8 deliverable.
3. Logging goes through `core`'s `logging` package / `RideLinkCore.Logging`, which redact by construction: file paths → basename only, `peer_id` → first 6 chars, `identity_spki_sha256` → first 6 hex, `conn_tiebreak` → first 6 hex, discovery handle → first 6 hex. **Pairing SAS codes, TLS keys, exporter secrets and bulk tokens have no log path at all** — not a redacted one, none.
4. No microphone audio is ever written to disk. WebRTC's recorder hooks are not compiled in. Voice exists only in RAM and only while a session is active.
5. Session keys are TLS 1.3 ephemeral (fresh per connection). Only the long-term identity keypair persists, in Keystore / Keychain. `identity_spki_sha256` is the pinned identity; certificates around that key may be re-issued freely (§4.3). On Android the identity key is authorised for both `SHA-256` (RideLink's certificate signature) and `NONE` (Conscrypt's TLS `CertificateVerify`); an identity created without `NONE` cannot authenticate, and is replaced — a new SPKI — only after the user explicitly confirms it ([ADR-017 Amendment A1](DECISIONS/ADR-017-identity-key-and-certificate.md#amendment-a1--18-october-2026--the-android-identity-key-must-also-authorise-digest_none-and-an-identity-created-without-it-is-replaced-only-by-the-user)).
6. **mDNS TXT records carry nothing durable** (§4.1). No `peer_id`, no certificate or SPKI fingerprint or prefix, no token, no library size, no device name. Known-peer recognition happens after the TLS handshake, never on the wire in the clear.
7. `.gitignore` excludes keystores, `.jks`, `.p12`, `.pfx`, `.mobileprovision`, private keys, local secrets, personal music, imported audio, raw recordings and `.part` files. Only synthetic fixtures under `test-media/synthetic/` are committed.
8. **Nothing the app stores leaves the phone through the platform's own backup or migration.** Android sets `allowBackup="false"` *and* `dataExtractionRules` excluding every domain from both cloud backup and device-to-device transfer — for targetSdk 31+ the first alone no longer blocks the second. The identity key never migrates (Keystore), so a migrated `peer_id` and `trusted_peers.json` would only produce a known `peer_id` with a changed identity, which the pillion's phone correctly refuses; a new phone pairs fresh instead (STATUS §4 problem 102). **iOS** keeps every file it writes under three `Application Support/RideLink/` directories — `security/` (`trusted_peers.json`, `peer_id`), `music/` (the library database and imported files) and `transfer_cache/` (verified transfers) — and `DeviceLocalDirectory.prepare` creates each one and marks it `isExcludedFromBackup` on every launch, which excludes it and everything beneath it from iCloud and computer backups and so from any restore of them. Whether Quick Start's direct device-to-device transfer honours the same flag has not been observed on hardware (TEST_PLAN, "Security remediation additions"). The exclusion is mandatory: `DeviceLocalDirectory.writeGuard` re-applies it before every write, logs a failure, and refuses the write that would add data — a pin is then trusted in memory only, a transfer fails, and local music does not start — so nothing new is written to a directory that could be backed up. The flag sits on the directory, not on files, because `trusted_peers.json` is written atomically (temp file plus rename) and a per-file flag would not survive the rename. The identity key is a Keychain item with `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` and never migrates, exactly as on Android. Nothing is written to `UserDefaults` (SEC-006, STATUS §4 problem 140).
9. **Diagnostics leave the phone only when the user shares them** (NFR-08, ADR-029 Amendment A2). The export renders the redacted sink of item 3 with a build-provenance header, and hands it to the system share sheet. It adds no data source, so it adds no log path, and it adds no network path. Android writes a unique snapshot in `cache/diagnostics/` per export, retains at most four, and shares a distinct URI through a non-exported `FileProvider` with a per-share read grant. iOS renders in memory for `ShareLink`.
10. **No unauthenticated host can hold a listener, the session slot, a reconnect or a transfer.** Bounds, deadlines and an owner for every connection before the trust gate — §4.3 and [ADR-030](DECISIONS/ADR-030-unauthenticated-connection-admission.md). A refused bulk connection is closed and the provider keeps waiting for the authorised one until the token's deadline (PROTOCOL §8.2).
11. **Nothing written before the trust gate describes the device** ([ADR-012 Amendment A9](DECISIONS/ADR-012-spki-peer-identity.md), SEC-008). `HELLO` carries `peer_id`, `protocol_versions`, `session_id_proposal`, `identity_spki_sha256` and `conn_tiebreak` and nothing else — no device name, platform, OS version or app version — because it is written to whatever completed TLS, including a phone about to be refused. The name a user confirms travels only in `PAIR_REQUEST`, during a pairing, on the surviving connection. Accepted residual: `peer_id` and the SPKI are the pinned identity and are persistent by design, so a peer that completes TLS can recognise this phone again; removing that is an identity redesign, not a field removal. `protocol/vectors/hello/` pins the shape on both platforms.
12. **Nothing outside the app can steer one phone's playback** ([ADR-022 Amendment A2](DECISIONS/ADR-022-media-session-without-mediasessionservice.md), SEC-010). Every controller of the Android `MediaSession` — lock screen, SystemUI, Bluetooth, a helmet, an app with notification-listener access — is granted transport only, and every transport command becomes the same `MusicCoordinator` call an in-app tap makes, so in a ride it is leader-ordered and acts on both phones. Speed, volume, repeat, shuffle, media items, prepare and release are refused, which keeps ADR-004's drift rate and ADR-027's gain with their owners. Accepted residual: an app with notification-listener access can press transport, as the lock screen can.

---

## 12. Known architectural risks

| Risk | Severity | Where it bites | Mitigation |
|---|---|---|---|
| ~~Self-signed X.509 identity generation on iOS~~ **Resolved 27 Aug 2026** | ~~High~~ Low | Phase 1b | Spiked and measured. A ~150-line DER encoder plus `SecKeyCreateSignature` produces a certificate that Apple's own parser, BoringSSL and OpenSSL all accept, and `SecIdentityCreate` turns it into a `Network.framework` TLS identity with no PKCS#12 and no key export. [ADR-017](DECISIONS/ADR-017-identity-key-and-certificate.md), [results](test-results/phase1b-security-spike-20260827.md). Residual: none of it has run against the iOS Keychain on a device |
| ~~TLS keying-material **exporter** availability on both platforms~~ **Resolved 27 Aug 2026** | ~~High~~ Low | Phase 1b | Both platforms expose one from public API (`SSLSockets.exportKeyingMaterial`, API 31 — exactly `minSdk`; `sec_protocol_metadata_create_secret`, iOS 12). Apple and Conscrypt/BoringSSL produce **byte-identical** output for the same TLS 1.3 connection, cross-checked against OpenSSL. [ADR-018](DECISIONS/ADR-018-tls-exporter-channel-binding.md), [results](test-results/phase1b-security-spike-20260827.md). Residual: the Android side was measured on Conscrypt-on-JVM, not on the phone |
| ~~WebRTC dependency is community-published on both platforms~~ **Closed 28 Aug 2026** | ~~Medium~~ Low | Phase 2a | Both distributions pinned **exactly**, licences confirmed BSD-3-Clause, Apple's XCFramework SHA-256 verified independently, both binaries checked for telemetry (none: no upload endpoint, `NSPrivacyTracking: false`), release builds proven, and both isolated behind `network/voice` / `RideLinkPlatform.Voice`. [ADR-020](DECISIONS/ADR-020-webrtc-voice-foundation.md), [evidence](test-results/phase2a-webrtc-spike-20260828.md). **Residual:** Android is on Chromium M144 and Apple on M151 because neither distribution publishes the other's milestone — interop-safe by WebRTC's design, but the two real stacks have never spoken to each other |
| **The Apple WebRTC artifact's availability depends on a third party's GitHub release** | **High** | Any build, including CI | Fired on 2 Sep 2026, five days after being introduced: upstream deleted the `151.0.0` release and every build 404ed. Re-pinned to `152.0.0` and re-validated. A checksum protects integrity — it did, correctly — but not availability. Vendoring the ~45 MB XCFramework is the only mitigation that removes the failure mode; deferred, and to be reconsidered on the next occurrence. Maven Central forbids deleting a published artifact, so Android is not exposed. [ADR-020 Amendment A1](DECISIONS/ADR-020-webrtc-voice-foundation.md#amendment-a1--2-september-2026--the-apple-pin-moves-to-m152-because-upstream-deleted-the-m151-release), STATUS §4 problem 27 |
| **Voice media has never run on a phone** | **High** | Phase 2a gate | Real WebRTC media *is* proven locally — two real engines, host-only ICE, DTLS-SRTP, Opus, under `swift test` on macOS. What is absent is every device-specific part: `RTCAudioSession`, `AudioManager`, a Bluetooth route, a helmet unit, a screen lock, and the Android media path at all (`PeerConnectionFactory.initialize` needs a `Context`). Closed by the §7 device gate, not by more unit tests |
| `AVAudioEngine` scheduling precision on real hardware | Medium | Phase 5 | Measure, do not assume; loopback test in TEST_PLAN §5 |
| mDNS blocked on hotspots/enterprise APs | Medium | Phase 1 | Manual `host:port` + QR fallback (Phase 1b) |
| Phase 0 results not yet recorded | Medium | Phase 6 | Does not block Phases 1–5; default to Mode C until known. `AUDIO_STATE.confidence` stays `assumed` until they are |
| Bluetooth duplex-profile switch degrades music | **High** | Phase 6 | Product-level: mode policy in §6.3, one-open-capture-device rule in §6.4, and the coupling model in §6.5 all exist for this |
| **Xcode not installed** on the build machine | Medium | Phase 1 | Install before iOS scaffolding, then confirm the iOS SDK version against the ADR-011 baseline (§1.2). The Android side (JDK 21 + SDK 36) is installed and verified |
| iOS catalogue starts empty (§8.4) | Low | Phase 3–4 | Expected; make import prominent in pre-ride UI |

---

## 13. Where to look next

| Question | Document |
|---|---|
| What must it do? | [`REQUIREMENTS.md`](REQUIREMENTS.md) |
| What goes on the wire? | [`PROTOCOL.md`](PROTOCOL.md) |
| How do we know it works? | [`TEST_PLAN.md`](TEST_PLAN.md) |
| What is done, what is next? | [`STATUS.md`](STATUS.md) |
| Why was it decided that way? | [`DECISIONS/`](DECISIONS/) |
| What did the hardware actually do? | [`PHASE0_RESULTS.md`](PHASE0_RESULTS.md) |
