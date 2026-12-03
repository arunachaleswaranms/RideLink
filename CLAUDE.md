# CLAUDE.md — RideLink

**This file is committed on purpose.** It is the project's development contract and must survive
a fresh clone on any machine. Keep it concise, keep it free of secrets, tokens, credentials and
machine-specific paths, and keep it in sync with the documents it points at.

## What this is

A **personal, local-only** rider–pillion app for exactly two people on one motorcycle:
full-duplex voice intercom + synchronized shared music. Rider on Android (OnePlus Nord 5,
helmet Bluetooth unit); pillion on iPhone 17 Pro Max (Bluetooth TWS).

No cloud, no accounts, no backend, no analytics, no subscription, no app-store release.

## Source of truth

Read these before changing anything. They are authoritative; this file is a summary.

| Question | File |
|---|---|
| What must it do? | `docs/REQUIREMENTS.md` — faithful transcription of the source DOCX. **Do not edit** to resolve a conflict; record the resolution in an ADR |
| How is it built? | `docs/ARCHITECTURE.md` |
| What's on the wire? | `docs/PROTOCOL.md` |
| How do we verify? | `docs/TEST_PLAN.md` |
| State now / exact next task | `docs/STATUS.md` |
| Why this way? | `docs/DECISIONS/` (ADR-001…031) |
| What was actually measured? | `docs/test-results/` — including the Phase 1b security spike |
| Which security findings exist, and where does each stand? | `docs/SECURITY_REGISTER.md` — SEC-001…SEC-013, an index into STATUS §4 and the ADRs |
| What did the hardware do? | `docs/PHASE0_RESULTS.md` (awaiting user input) |

`docs/RideLink_Requirements_and_Implementation_Plan.docx` is **read-only input**. Never modify it.

## Architecture rules

| # | Rule | Never instead |
|---|---|---|
| 1 | **Native Kotlin/Compose + Swift/SwiftUI.** Shared via protocol spec + golden vectors, not shared UI code | No Flutter/RN/Compose-Multiplatform |
| 2 | **Phone-to-phone = IP over shared Wi-Fi or a phone hotspot.** Discovery = mDNS/DNS-SD `_ridelink._tcp` (`NsdManager` / `NWBrowser`+`NWListener`) | No Multipeer Connectivity, no AWDL, no Wi-Fi Direct, no Bluetooth as the phone-to-phone link |
| 3 | **Three separate data planes.** Control = TCP+TLS 1.3 + JSON. Voice = WebRTC/DTLS-SRTP/Opus. Bulk files = a *second* TLS connection | Don't put control traffic on a WebRTC DataChannel; don't let a 40 MB transfer block a `PAUSE` |
| 4 | **Each phone plays its own local copy.** Transfer once, then schedule against a synced clock | Never restream music peer-to-peer during playback |
| 5 | **Monotonic clocks only** for anything timing-related | Never use wall-clock time for scheduling |
| 6 | **`content_hash` = SHA-256 of the whole file** is authoritative identity. `quick_id` is a cheap index-time tier | Never identify tracks by filename or metadata alone |
| 7 | **Internal leader = smaller `peer_id`**, assigns `command_seq`. Serialises commands only | Never expose a "master phone" in the UI; both users get full controls |
| 8 | **One `SessionCoordinator` owns session state** | Never scatter connection state across view models |
| 9 | **The domain layer is pure** — no platform types, no clock reads, no I/O. Android `core` is a `kotlin("jvm")` module; `RideLinkCore` imports only `Foundation`+`CryptoKit` | Don't put drift maths or FSM logic behind an Android/iOS type |
| 10 | **WebRTC is voice-only**, behind `network/voice` / `RideLinkPlatform.Voice` | Don't spread WebRTC types through the app |
| 11 | **Control frames cap at 256 KiB and the cap does not move.** Unbounded payloads get paginated | Never raise the frame cap to fit a manifest |
| 12 | **`identity_spki_sha256` is the only pinned identity.** SHA-256 of the DER SubjectPublicKeyInfo | Never pin a whole-certificate fingerprint; never call an SPKI hash `cert_fingerprint` |
| 13 | **One identity algorithm for both platforms: ECDSA P-256, `ecdsa-with-SHA256`** (ADR-017). Keys live in Android Keystore / the iOS Keychain and are never exported. RideLink encodes its own certificate with a shared DER encoder; the platform does the signing. **An Android identity key is authorised for `DIGEST_SHA256` *and* `DIGEST_NONE`** (ADR-017 A1): Conscrypt signs the TLS 1.3 `CertificateVerify` as `NONEwithECDSA` over its own digest, and a SHA-256-only key cannot authenticate at all | Never choose the algorithm per platform; never use Android's `KeyGenParameterSpec` auto-issued certificate (it cannot be re-issued around an existing key, which breaks ADR-012); never trust a JVM software-key TLS test about Keystore behaviour; never replace an identity — a new SPKI — without the user's explicit confirmation, never delete the legacy alias, never accept as `Ready` an entry whose certificate is not RideLink's exact encoding (a half-made identity), and never let TLS present any alias but the resolved one |
| 14 | **There is no plaintext control transport.** The only plaintext `ControlChannel` lives in a *test* source set, so it cannot be linked into an app at all | Never add a "debug-only" plaintext path to a production source set; never make security conditional on a build flag |
| 16 | **Voice media may never start before the trust gate.** `VOICE_*` is absent from the pre-authentication frame allowlist, and that absence *is* its access control (ADR-020). The ADR-010 leader is always the WebRTC offerer — never the TCP initiator. ICE is an empty server list and `VoiceEngineConfig` has no field that could carry a STUN/TURN server. `VoiceEngine.stop()` drops the peer connection; only `release()` closes the capture device, because reopening it renegotiates the Bluetooth profile and Android forbids reopening a microphone from the background | Never add a voice type to the pre-auth allowlist; never infer the offerer from who dialled; never add an ICE server "just for testing"; never let a link blip release capture |
| 17 | **The intercom transmission gate never touches the capture device.** PTT, VOX and mute gate the *outbound WebRTC audio track* (`AudioTrack.setEnabled` / `RTCAudioTrack.isEnabled`); the capture device and platform audio session are opened once, while foreground-visible, and stay open for the whole ride segment. Every decision lives in the pure, mirrored `IntercomTransmission` table (ADR-021), whose action vocabulary has **no** capture case — that absence *is* the enforcement, and `protocol/vectors/intercom/` pins it. `AUDIO_STATE` is absent from the pre-authentication allowlist for the same reason `VOICE_*` is. **An `AUDIO_STATE` `revision` floor belongs to exactly one `revision_epoch`** (ADR-021 Amendment A7): §4.4's `revision` survives a control reconnect on purpose, so the epoch — 32 hex, re-minted by the same statement that restarts the counter and by nothing else — is what tells a receiver that a restarted counter is a *new* sender lifetime rather than a stale one. A superseded epoch is refused and counted. **A stop of transmission never waits on the network** (ADR-021 Amendment A10): every track write is serialised and silent whenever the gate projected over every intercom input already offered is closed, and a stop's producer applies that silence itself — never queued behind the voice consumer's `VOICE_*` send | Never let a PTT release, Mute or interruption wait for a `VOICE_STATE` (or any write) before the track goes silent; never let the fast path *enable* the track; never open or close capture per utterance; never route a PTT press to `VoiceAudioSession`; never rebuild the `PeerConnection` for a mute; never branch on a mode id; never flip `confidence` off `assumed` without A-12/A-13; never reset the peer `AUDIO_STATE` inbox on an authenticated reconnect, and never let a `revision` be compared across two epochs |
| 15 | **`ControlEvent.Connected` means "the surviving connection passed the RideLink trust gate"** (ADR-019). `CONNECTING` opens only on `PeerTrusted` (stored pin matched) or `PairingSucceeded` (both users confirmed and the pin was written) — from `PAIRING`, or from `DISCOVERING` when the peer's dial was accepted and paired after this device's own `PAIRING` ended (ADR-019 Amendment A2). The gate table is `SessionGate` on both platforms, pinned by `vectors/session-gate/` | Never read "TLS and HELLO succeeded" as authentication; never let `Connected` imply pairing success; never start a task that presumes an authenticated peer just because a socket exists |
| 18 | **Phase 5 decides nothing in a coordinator.** Ordering is `CommandOrderGate`, deadline mapping is `ScheduledCommand`, correction is `DriftController`, queue algebra is `SharedQueue`, timing is `SessionClock` — all pure, mirrored and pinned by `protocol/vectors/{ordering,drift,queue,session-clock}/`. The **leader alone** assigns `command_seq`; a follower sends the *same message type* with `command_seq: 0` (ADR-024 §3), and an authoritative `command_seq` arriving at the leader is a role violation. Scheduling is session/monotonic time only, never wall-clock. Every audible effect goes through the ONE `MusicCoordinator`; the system media controls enter that same leader-ordered path through its gate | Never let a coordinator decide ordering or correction; never let a follower allocate a `command_seq`; never add a second player, queue, `MediaSession` or RTT tracker; never leave a drift nudge behind — correction always ends at exactly 1.0; **never let one `SyncPlayerPort` method perform two externally visible effects**, and never express a scheduled action as a closure that could hide a second `await` (ADR-024 A4) |
| 19 | **An authenticated inbound frame is permanently bound to the connection that authorised its read, and to that connection's authentication epoch** (ADR-024 Amendment A7). `readLoop` builds an immutable `ReadFrameBinding` the instant `readFrame()` returns, from an immutable `(connection, generation)` record created once at `activateAuthenticatedSession`; `handleFrame` takes that binding, the pre-authentication gate asks *"was **this** frame's connection an authenticated session when it was read"*, and every generation handed downstream is the binding's. `endConnection` cancels neither read loop, and both resume across a scheduling point — so a frame whose dispatch runs after a reconnect must keep its own generation or be refused, never acquire the successor's | Never re-read `authenticationGeneration` (or any live epoch) at dispatch time to label a frame that has already been read; never add a second generation source; never infer a frame's session from what is live when its work happens to run |
| 21 | **A session may enter `IDLE` only when it is terminal, and `TeardownComplete` is the claim that it is** (ADR-026). The event that opens `ENDING -> IDLE` is the door a successor walks through, so it may be emitted only after every effect owned by the ending session has **completed**: capture released and awaited; every continuation the session started cancelled **and joined**; `ControlSessionManager.shutdown()` awaited, not launched. There is **one** teardown owner per platform — `SessionCoordinator.retireSession` over `SessionTeardownOwner` — it captures everything the ending session owns **synchronously**, before its first suspension, and each captured reference *is* the ownership token. A successor joins that job before touching anything shared. **Cancellation is a request; joining is the proof** — `NsdDiscoveryController`'s `awaitClose` handlers and iOS's actor `await`s all run after a cancel. Two corollaries: ARCHITECTURE §3 rule 3 has **two** deliberate ends, not one (`ENDING`, and the user's retry out of `DISCONNECTED`), and `SessionFsm` — never a coordinator — is what says which; and **a relay sink belongs to whoever installed it**, so `shutdown()` resets counters and detaches nothing | Never emit `TeardownComplete` from wherever the teardown happens to finish; never let a fire-and-forget tail outlive the transition to `IDLE`; never let two components emit it; never clear a mutable "current" sink after `IDLE`; never read live coordinator state from retired teardown work; never use a sleep as lifecycle synchronisation; never invent a generation counter where a captured reference already answers "whose?" |
| 20 | **An inbound frame's authority is the `ReadFrameBinding` its read produced, for *every* message family** (ADR-025). No subsystem downstream of `handleFrame` may discard that provenance and rebuild authority from live session state: `MANIFEST_*`/`TRANSFER_*` carry the generation to their sink, `VOICE_*` and `AUDIO_STATE` are refused at their relay when it is no longer live, and the pre-authentication family (`PING`/`PONG`/`PAIR_*`/`BYE`/`ERROR`) — which is exempt from the generation gate by design and therefore bound to nothing — is answered **only for the connection it was read from**. `ReadFrameBinding.generation` says which session authorised *this frame* and never changes; `liveAuthenticatedGeneration` says which session is authenticated *right now* and is null between sessions. **Comparing them is correct; reading the second to label a frame is the defect.** A frame that is live by this rule may still belong to a *dead sender lifetime*, which is a different question again and is rule 17's `revision_epoch` (ADR-021 Amendment A7) — provenance and state lifetime are not the same guard and both are required. Phase 5 is the one deliberate exception to the relay-level refusal, because ADR-024 A6's ledger must *see* a retired frame to attribute it | Never read a live generation, epoch or session id to decide what a frame you already have belongs to; never conflate `authenticationGeneration` with `voice_session_id`; never use `currentAuthGeneration` where "is there a live session at all" is the question; never assume a family that is exempt from one gate is covered by another |

| 22 | **Admission is not permission to act later; a send that failed is not a send; a send that failed is not a control lifetime that ended; and *which* lifetime ended is a question only provenance can answer** (ADR-020 Amendments A5, A6 and A7). A `VOICE_*` frame a live control lifetime admitted can still be queued when that lifetime ends, and `VoiceInputMailbox` drains `TEARDOWN` ahead of everything — so `ControlLinkLost` resets `VoiceNegotiation` to `IDLE`/`voiceSessionId = null` **first**, and the queued frame is then reduced against that reset. The `voice_session_id` guard does not save it: `offerReceived` and `peerWantsVoice` are guarded only *when there is a generation to compare*, so a teardown removes exactly the thing that would have refused them. **The teardown that jumps the queue owns the remote work it jumped** — `offer` discards queued `SignalReceived` at **offer** time, which is the least-wrong instant but is **scoped by arrival order, not by lifetime identity** (STATUS §4 problem 60 — do not repeat A5's claim that it is "exact rather than a race"; it is not, in either direction). And `SendOffer`/`SendAnswer` **consume** `send`'s `Boolean`, because `VoiceNegotiation.start` is idempotent against a live negotiation by design, so a negotiation advanced with nothing on the wire can never be rebuilt — **as does the answerer's intent-to-talk `SendVoiceState`, the one state update no later one carries** (§7.3: it is an answerer's only wire effect and there is no next one). That consumption is **`NegotiationSendFailed`, never `ControlLinkLost`**: `send` suspends, so its `Boolean` can arrive after a successor lifetime is authenticated, and a lifetime boundary injected then discards the successor's queued offer and erases a pending `StopRequested` — the second of which stops `TeardownComplete` ever being emitted (rule 21). `NegotiationSendFailed` carries the generation the lost frame named, acts only on a live negotiation holding that same generation, has a lane of its own above `CRITICAL`, and owns nothing. **A7 then removed the arrival-order scoping entirely**: `VoiceSignalSink.submit` takes the frame's `ReadFrameBinding.generation`, `VoiceInput.SignalReceived` carries it, `ControlEvent.LinkLost` names the generation that ended (captured in `endConnection` before the record is cleared), and `VoiceInputMailbox` **discards** what a retirement finds queued and **refuses** what arrives after it — against a monotonic retired floor *and* `newestAdmittedControlGeneration`, because one authenticated connection at a time means observing B's frame proves A ended. None of it is on the wire and none of it reaches `VoiceNegotiation`: it is a lifetime identity, not a negotiation one, which is why no vector moved. **The teardown itself is never suppressed** — suppressing a boundary a newer lifetime appeared to supersede was implemented and rejected (admission is not application, so it leaves a *dead* lifetime's negotiation standing instead). The mailbox still delivers **every** boundary to the reducer; what one *means* is rule 23's, not this rule's | Never decide *when* a signal arrived instead of *whose lifetime admitted it*; never re-read a live generation to label a frame already read; never let a mailbox-overflow degrade discard a live lifetime's work; never suppress a lifetime boundary; never conflate `controlGeneration`, `voice_session_id` and `freshVoiceSessionId`; never discard local intent, engine callbacks or capture on a control-lifetime boundary; never let `StopRequested` discard peer work (a local End is not a lifetime boundary) and never let a `ControlLinkLost` displace one; never discard `send`'s result for a frame whose loss strands a negotiation; **never let a failed send — or anything else whose result can outlive the lifetime that authorised it — speak as `ControlLinkLost`**; two events that ask the table for the same thing are not the same event. (A mailbox overflow legitimately still speaks as `ControlLinkLost` — an overflow is decided *now*, about the lifetime that is live *now* — but since ADR-020 Amendment A7 it names **no** generation and therefore owns, and discards, **nothing**: no lifetime ended, so every queued signal belongs to one that is still live) |
| 23 | **A live voice negotiation belongs to the authenticated control lifetime that *established* it, and only that lifetime's boundary — or a newer one — may retire it** (ADR-020 Amendment A8, STATUS §4 problem 61). Rule 22 scopes *inputs*; a reduced input is no longer an input. `VoiceNegotiationState.negotiationControlGeneration` names the owner of whatever negotiation state the value holds — a live status, or a held remote offer, which are mutually exclusive by construction — and `controlLinkLost` retires **unless `owner > retired`**. Three things about that rule are load-bearing. **Ownership is established, never inferred**: only the six transitions that actually create negotiation state set it (`start`'s three branches, `offerReceived`'s two, `peerWantsVoice`), always to the generation carried by the input that created it; `answerReceived` and `candidateReceived` *advance* and do not move it, and `start`'s idempotent early-return does not re-own. **The comparison is "older than", not "different from"**: a boundary naming a *newer* lifetime still retires an older owner, because one authenticated connection exists at a time and generations strictly increase, so a newer lifetime having existed proves the older one ended — without that direction a lost predecessor boundary would strand a dead negotiation forever, which is the rejected suppression's failure reintroduced. **A null `retired` retires unconditionally**, because its producers (the mailbox-overflow degrade, a connection that died before authenticating) are safety valves and not lifetime boundaries. `StartRequested` takes its owner from the caller — `ControlEvent.Connected.authGeneration` for §7.8's rebuild, `liveAuthenticatedGeneration` for a tap — and a **null** one (Start pressed between two links) records consent and opens capture but starts **no** negotiation. None of it is on the wire; the vectors moved because the *table* moved | Never infer ownership from what was merely admitted, observed, or newest; never move an owner on a transition that advances rather than establishes; never suppress a lifetime boundary to protect a successor (scope it instead); never let a `StartRequested` invent a generation inside the pure table, and never let one create a negotiation owned by a lifetime that does not exist — **an un-retirable negotiation is a worse failure than the one being fixed**; never let this owner close capture (rule 17) or stand in for `voice_session_id` or `revision_epoch` — capture lifetime, negotiation lifetime and control-authentication lifetime are three things |
| 24 | **A negotiation's authority reaches its wire, and does not cross a lifetime to get there** (ADR-020 Amendment A9, STATUS §4 problems 63 and 64). Rule 23 says which lifetime *owns* a negotiation; this says that ownership is load-bearing in two further places, and production violated both. **A held remote offer may be answered only by the lifetime that delivered it.** §7.3's held `VOICE_OFFER` is negotiation state, and `start`'s answerer branch used to answer whatever it found and set the owner to the **press's** lifetime — so a tap under a successor applied a predecessor's SDP, reused a `voice_session_id` the offerer had already discarded with its own copy of that link, and moved the owner to the successor, after which the predecessor's boundary was *superseded by rule 23* and inert. That is problem 56's wedge re-created by the rule written to prevent it. Now: equal owner answers it; an **older** owner is discarded (`RETIRED_HELD_OFFER`) and the answerer states §7.3's intent-to-talk afresh under the press's lifetime, which is PROTOCOL §7.8's rebuild through the mechanism that already exists; and a **newer** owner means the *press* is stale — **which A9 answered by refusing, and rule 25 replaced**: the refusal was safe and not live, because nothing else would ever have answered that offer. See rule 25 for what happens now. **And every outbound `VOICE_*` action names the lifetime whose connection it may be written on.** `SendOffer`/`SendAnswer`/`SendVoiceState`/`SendCandidate` are `OutboundVoiceAction` and carry `controlGeneration`, set by the transition that produced them (`stop`'s `closed` reads it **before** the reset); `VoiceSignalTransport.send` takes it; the relay refuses on mismatch **or null** and counts `droppedRetiredGenerationOutbound`; and the writer supplier resolves socket **and** generation from the one immutable `AuthenticatedConnection` record, which is `ReadFrameBinding.of`'s reasoning pointing outwards. `VoiceSignalRelay.send` used to resolve the writer at the moment of the **write** — never the moment of the authorisation, because the mailbox consumer, the engine callback, the dispatcher/actor hop, the write lock and the flush all suspend between the two — so a `VOICE_OFFER` authorised by A was written on B's socket and the peer accepted it as current. A refusal is a plain `false`, answered by `NegotiationSendFailed` and **never** `ControlLinkLost`; it is permanent rather than transient, because generations strictly increase. Engine callbacks stay guarded by `voice_session_id` alone and that is sufficient — 128 CSPRNG bits mean a callback can never match a *different* negotiation, and the case it could not answer (a callback matching a live negotiation whose lifetime has ended) is refused at the send | Never derive an outbound frame's authorising lifetime from the state after the transition — it is right for every branch that existed before A9 and wrong for the first one A9 adds; never resolve a writer from a live socket plus a separately-read generation; never let a held offer be adopted by a lifetime that did not deliver it, and never let a stale press consume one; never give an engine callback its own control-lifetime provenance — the negotiation's owner already answers that, and two sources of one fact is how they come to disagree; never let a send refusal speak as a lifetime boundary, and never widen the bound writer to `AUDIO_STATE`, Phase 4 or Phase 5, each of which already carries a generation to a check of its own |

| 25 | **Local consent outlives a control lifetime; local control authority does not — and when the two meet a newer held remote offer, the offer supplies the authority** (ADR-020 Amendment A10, STATUS §4 problem 66). Rule 24 says a held offer may be answered only by the lifetime that delivered it, and got the *safety* answer right in both directions and the *liveness* answer wrong in one. A `StartRequested` authorised by a lifetime **older** than the one owning a held `VOICE_OFFER` used to record `SUPERSEDED_START_LIFETIME`, open capture and start nothing — leaving the offer held **forever**, because the offerer sends one `VOICE_OFFER` per `voice_session_id` (§7.4), §7.8's rebuild is gated on the *published* `localAudioOpen` and already ran before the press was reduced, and a user who has consented does not press Start again. A9's own regression hid it by supplying a second `start(B)` **that production never sends**. A press carries two separable things: **control authority**, which expires with its link and authorises no write, and **user consent**, which is ride-segment state and is exactly why capture survives a link loss at all. So the three comparisons are three branches, never one generic early return: `held == press` answers it; `held < press` is `RETIRED_HELD_OFFER` and states §7.3's intent afresh; `held > press` **answers it under the held offer's own lifetime** — its `voice_session_id`, its generation on every outbound frame, its boundary as the one that retires it, and `negotiationControlGeneration` deliberately **not** moved to the press's. The two orderings are not symmetric: an older held offer has a stale *remote SDP* that nothing local can repair; a newer one has a live peer still holding that id and waiting, with only consent missing. `SUPERSEDED_START_LIFETIME` now covers a residue that is unreachable by construction — proved, not assumed, by `testNegotiationStateAndItsOwningControlLifetimeArePresentTogetherOrNotAtAll` failing on a vector row for it — and is kept fail-closed for `controlLinkLost`'s null-owner reason. No wire change; the vectors moved. Separately (problem 67): iOS's `startIntercom`/`endIntercom`/`setMicrophoneMuted` wrapped their controller call in a bare `Task` — a continuation the session starts that nothing cancels and nothing **joins**, so `.teardownComplete` could be emitted with a press in flight (rule 21); all three are now `launchInSession`, and **the deferral itself is deliberately unchanged**, because `VoiceController.start` is actor-isolated and removing the hop to make the reproduction impossible would replace a proof with an assumption | Never phrase this as "a stale lifetime may act on a newer one" — the stale press contributes consent and nothing else, and the held offer is what authorises the wire; never move the owner to the consenting lifetime; never collapse the three comparisons into one early return; never treat the two orderings as mirror images; never answer an *older* held offer; never let a test supply an event production cannot produce — **the production state machine must make progress from the events it actually receives**; never remove a scheduling hop to make an ordering untestable |
| 26 | **One pure coexistence owner decides every intercom-caused music effect** (ADR-027). Ducking multiplies, and never rewrites, the user's base volume; Mode D is exact-track local suppression rather than a second synchronized-playback authority. Every ramp/pause/resume carries session and player ownership, teardown joins restoration, reconnect inherits only an outstanding restoration obligation, and one process-global owner writes `AVAudioSession`. **A continuous (gate-`none`) policy's permanently-enabled outbound track is never itself speech** (ADR-027 Amendment A1): `SpeechActivity` is the honest signal coexistence reduces on, genuinely separate from `transmitting`/`peerTransmitting` (which keep meaning "the track is enabled"), and a continuous gate reports it `.unavailable`, never a fabricated `.active`. **A voice diagnostics snapshot's provenance travels with it**: `VoiceDiagnostics.controlGeneration`, stamped once from `VoiceNegotiationState.negotiationControlGeneration`, is checked before coexistence ever applies a snapshot — never re-derived from whatever generation happens to be live when the snapshot is consumed | Never set music gain from voice/UI/audio-session callbacks; never send Phase 5 `PAUSE` for Mode D; never resume over user intent; never let an old completion touch a successor; never create a second player or audio-session writer; never read continuous transmission as speech; never seed a fresh coexistence generation from a cached diagnostics value instead of letting its own provenance-checked snapshots arrive |

| 27 | **Local capacity for an authoritative command is reserved before the command can be delivered, never refused after it** (ADR-024 Amendment A11, superseding ADR-029 decision 3). The bounded wire queues bound what is *on the wire*; they say nothing about the ordered apply node a drained frame leaves behind, or the scheduled node that node arms — so that work is bounded too, by `SessionWorkLedger`. But **where** the bound is enforced is the whole decision: a leader's apply node is created by the outbound commit hook, which runs *after* `send` returned true, so refusing there abandons authority the follower already has. Capacity is therefore taken at `issue` (inside the same critical section as the `command_seq` allocation and the enqueue), at `admitAuthoritativeCommand` before either sequence number moves, at the drain before the pop, and at `restoreFromPlaybackState` before its one `applyPlay` — and a refusal at each has an existing, reviewed answer: `failClosedOutbound` with **`SyncState.LOCAL_OVERLOAD`** (not `TRANSPORT_FAILED`: the transport was never asked), `latchDesynchronized` with **no `command_seq` spent**, leave the item held, or retain the snapshot as `DEFERRED_CAPACITY`. A `WorkReservation` is an immutable `(id, generation)` token from a never-reused counter, refcounted because one command's obligation spans an apply node and the scheduled node it arms, with **exactly one release site per reservation** in a `finally`/`defer`; `enterPhase` runs synchronously inside the phase already held, which is what makes the refcount structurally rather than carefully safe. `retire` is bounded by the generation that **ended**, so a retired session's cleanup can never free a successor's capacity | Never ask "is there capacity?" downstream of a successful send; never abandon, cancel or roll back a command the peer has; never clear `lastAppliedSeq`/`lastReceivedSeq` for anything short of a retired control lifetime; never fix it by raising the bound, dropping the oldest or newest node, or adding a wire message; never release a reservation by reading live state instead of handing back the token you were given; never release one twice — a live armed effect still owns it — and never let a replay mint a replacement reservation any more than a replacement `RideAdmission` |

| 28 | **Transport ownership has one source, and finishing old authority never reopens it** (ADR-024 Amendment A14). "May a fresh local transport control become synchronised authority?" is `syncEnabled && role != nil` and nothing else — set by an explicit activation (local Play-synced, an authoritative command accepted from the leader, the leader serving a follower's intent), cleared by every exit. Accepted or delivered debt finishing after End Ride legitimately reports SCHEDULED/SYNCED, and the role survives End Ride with the control connection, so **neither `SyncState` nor `role != nil` is evidence of ownership**. iOS's gate reads `SyncPlaybackCoordinator.transportOwnership`, a lock-backed mirror stored by the `didSet` of `syncEnabled` and `role`; Android's reads `isSynchronizedModeActive()`. Both coordinators also admit a fresh local press only through `admitLocalTransport()` and re-prove it in `issue(origin: .localTransport)` beside the stamp, because the gate's read is acted on later and the synchronised-playback cards call the entry points directly | Never derive ownership from `SyncState`, a display field or a published snapshot; never let debt completion, a nominal Start Ride or a surviving role activate it; never gate inbound, accepted, delivered or resync authority on it; never route a local music control (lock screen, `MediaSession`, in-app music, Ride Mode) around `MusicCoordinator`'s gate; never give `issue` a default origin |
| 29 | **The drift ladder corrects the inter-phone error, and only the follower corrects** (ADR-004 Amendment A1, ADR-024 Amendment A16, STATUS problem 131). Both phones' outputs lag the timeline by roughly the same output latency, so a phone's drift against the timeline is mostly common-mode. Two Android phones read −0.5 s each and were measured ≤ 2 ms apart, and the old ladder seeked audibly into `SYNC_FAILED` on every track. `DriftController`'s input is this device's drift **minus the leader's settled `POSITION_REPORT` drift**, both against the same timeline at their own sampled instants. The leader's output is the reference, so the leader passes no reference and never corrects. A reference is usable only when the table says so: playing, sampled ≥ 1.5 s after the anchor, ≤ 12 s old, never stamped after the local sample, and measured against the timeline's current anchor (`DriftReference` carries the anchor it was measured against), and the local sample ≥ 1.5 s past the anchor and this device's last seek. With none, nothing is decided and any nudge is released to 1.0. A hard seek lands on `expected + reference drift + restartCompensationMs`, the restart latency learned from the seek's own residual and forgotten on any route change (either peer transitioning, or the local `transitionBeganCount` moving — checked before every early return, so paused, failed and between-tick changes count), because a Media3 seek re-incurs the `AudioTrack` latency it measured. Every synchronisation position is `SyncPlayerPort.samplePosition` — a live read stamped at its own instant — never `playerState`'s 250 ms UI cache paired with "now" | Never feed the ladder a drift against the timeline alone; never let the leader correct; never exclude or subtract a per-phone baseline (it hides a Bluetooth differential); never seek to `expected(now)` without the learned compensation; never take a position for drift, `POSITION_REPORT`, `PLAYBACK_STATE` or `STATE_SNAPSHOT` from the UI cache; never decide reference usability outside `DriftController`; never let an early return (failed, paused) skip route invalidation, or rely on a tick happening to see `transitioning`; never compare a reference measured against one anchor with a timeline re-anchored since |
| 30 | **A connection that has not passed the trust gate is admitted under a bound, a deadline and an owner** (ADR-030, SEC-002–SEC-005). Listeners handshake concurrently: 8 unauthenticated connections at once, 2 per remote address, 5 s for the *whole* TLS handshake, 5 s to be taken by `accept()`; the `HELLO` stage behind them has the same 8/2 bound and a 6 s deadline. A per-connection deadline belongs to that connection alone — iOS keys it by a lifecycle id the listener never reuses (ADR-030 A3). These bound resources; against a host with many LAN addresses they do **not** guarantee availability — an accepted residual (ADR-030 A2). The first peer to authenticate in a listening lifetime owns it until `shutdown()` — any other identity is refused `untrusted_peer` and never offered pairing — and a reconnect succeeds only by re-authentication. **With a trusted peer stored, an unknown identity is refused `untrusted_peer` unless the user opened explicit pairing mode** ("Pair a new phone"), which admits one pairing for at most 120 s and closes on success, failure, a dropped pairing, any authentication, Cancel and every lifetime boundary (ADR-030 A2). An unconfirmed pairing is preempted by a trusted peer, is one at a time, expires after 120 s, and is rate-limited to 3 per minute per address; an unauthenticated connection gets 16 unproductive frames. Duplicate resolution compares only connections from one `(peer_id, SPKI)`. A refused bulk connection ends that connection, not the transfer. **A refused handshake on a connection that reached this phone is `UnsolicitedHandshakeRefused`: never a transition, alerted at most once per class per discovery session, `pin_mismatch` its own class and never displaced** (ADR-012 A3). Every rule is pure — `ConnectionAdmission`, `PairingPermission`, `PairingModeWindow`, `SecurityAlertGate` — and pinned by `vectors/connection-admission/` | Never count an unauthenticated slot as a successful reconnect; never reset the reconnect budget on promotion; never compare connections from different identities; never let one bad connection end a listener, a pairing slot or a transfer; never raise a user-visible alert or move the FSM for an *inbound* admission refusal; never let an inbound refused handshake move the FSM, or spend the `pin_mismatch` alert, or replace one on screen; never open pairing mode from anything but the user's explicit action, never leave it open across a discovery restart, and never let it touch a stored pin (that is SEC-007's explicit forget); never queue a connection beyond the bound instead of closing it; never key a per-connection timer by an identity the runtime reuses (`ObjectIdentifier`) |
| 31 | **A trusted phone is revoked by the user, and revocation is real; a peer's words and sizes are bounded before they are believed** (ADR-012 Amendments A4/A5/A10, ADR-013 Amendment A1, ADR-023 Amendment A8; SEC-007, SEC-009, SEC-012). Forget is offered only in `IDLE` (`ForgetPeerPolicy`; iOS orders it against the next start with `ForgetPeerFence` — ADR-012 A1/A2/A10), so a forget never ends a session. It removes the pin from what the process trusts **first**, then reports whether storage followed (`ForgetOutcome` `FORGOTTEN`/`NOT_STORED`/`NOT_PERSISTED`; nothing is thrown, and a `NOT_PERSISTED` phone stays on screen with Try again until a retry is saved). The control plane's revocation (`PeerRevocation` / `revokePeer`: the session retired through the existing `LinkLost(BYE)` boundary **before** a courtesy `BYE` that is bounded to 1 s and never waited on, ADR-012 A6) is kept and tested, and has no coordinator caller. Promotion re-proves the stored pin once, under the admission lock, and a forgotten pin is pairing only where ADR-030 A2 permits any unknown identity; a refresh is `touch`, which never creates a record. A peer's display name passes `DisplayNamePolicy` (pinned by `vectors/display-name/`; explicit scalar lists and **no Unicode normalisation**, so it is identical and idempotent on both phones — ADR-012 A7) where it enters and where it is stored, and is shown as reported, never verified. Manifest staging is bounded as it fills (50 000 items, 32 MiB, totals per page), PROTOCOL §8.1's 10 s deadline is actually fired and re-armed only by a frame that advances the sync, a whole sync has 300 s, an empty page is refused, and iOS stages in place (ADR-013 A2); a transfer is admitted only against its manifest entry's size and free space + 256 MiB (`TransferAdmission`), and a chunk past `size_bytes` never reaches the `.part` | Never report a forget as done when storage did not follow; never offer or perform a forget outside `IDLE`, or let one end a session; never `remember` to refresh; never re-create, replace or silently re-trust a revoked pin; never let a display name decide anything or reach the screen unsanitised; never check announced totals only at the end; never write a byte an admission or budget refused; never raise a staging, size or reserve limit to fit one library without a new decision; never let revocation, End Session's `BYE` or a socket close wait on the peer reading, and never let the teardown a revocation triggers cut its own `BYE` short; never describe the 32 MiB staging budget as a memory limit |
| 32 | **Local session termination never depends on the peer** (ADR-031, ADR-026 Amendment A1, STATUS §4 problem 158). End Session's first step is synchronous and touches no socket: `ControlSessionManager.beginShutdown()` (Android) / the `nonisolated` `retireAuthority()` (iOS) latches the listening lifetime against any late promotion, activation or reconnect, **retires** the authenticated record — which abandons every relay write still waiting on the peer (`AuthenticatedConnection.write` / `writeFrame(_:unless:)`) and makes the live generation, and therefore bulk-token validation, null — announces `LinkLost(USER_ENDED)` **once** for transfers and playback (whichever of End and a racing link loss or revocation retires the record announces), and *starts* the 1 s-bounded courtesy `BYE` and close. **Then** the voice stop is offered, so its closing `VOICE_STATE` is refused and capture release never waits on a write; `shutdown()` joins the `BYE`/close and the abandoned writes. Keepalive liveness is **earned**: a `PONG` counts only if its echoed `t1` matches a `PING` this side sent on this connection within 6 s, once (`PingLedger`, pinned by `vectors/keepalive/`), and the keepalive never waits on its own write (one in flight). Ending a session never touches the trusted-peer store. **And retirement ends the lifetime's power to create** (ADR-031 Amendment A1, STATUS problem 167): every session-owned registration — the slot, a pairing prompt, the read/keepalive/clock loops, `PeerTrusted`/`Connected`, a reconnect ladder — runs inside the captured `ListeningLifetime.ifLive`, which End Session's first act `retire()`s; a candidate, dial or ladder carries the lifetime it began in, `startListening` never revives one, and a keepalive `PING` or clock loop is refused for any socket but the one the keepalive serves. **A pairing completion settles only its own exchange, connection, pending activation and lifetime** (ADR-031 Amendment A2, STATUS problem 169): the pin a mutually confirmed pairing wrote persists, and nothing else of it reaches another session | Never let anything End Session awaits depend on the peer reading, answering or acknowledging; never retire authority after a wait; never join or await session work before authority is retired; never refresh liveness, RTT or the clock from a `PONG` that answers nothing, or count one answer twice; never let a keepalive tick wait on its `PING` write or queue another behind it; never validate a bulk token against `currentAuthGeneration` (it survives End); never revoke the peer to end a session; never register a session-owned resource outside the captured lifetime's fence, or prove the *current* lifetime on a stale promotion's behalf; never suspend, write to a socket or touch the network inside the fence — the one blocking step it admits is bounded local storage access (Android's trusted-peer store, under its monitor; ADR-031 A2); never let a pairing completion re-read the live exchange, prompt, pairing mode or pending activation; never describe the peer as no longer hearing this phone — what is proven is that this phone's capture and outbound track stop |
| 33 | **Nothing written before the trust gate describes the device** (ADR-012 Amendment A9, SEC-008). `HELLO` is exactly `peer_id`, `protocol_versions`, `session_id_proposal`, `identity_spki_sha256`, `conn_tiebreak` on both platforms, pinned by `vectors/hello/` through the production handshake. The name a user confirms travels only in `PAIR_REQUEST`, during a pairing, sanitised where it enters; `LocalHandshakeIdentity` has no OS or app version because nothing on the wire needs one. An older v1 `HELLO` that still carries `display_name`/`platform`/`os_version`/`app_version` is decided exactly as one that does not. Accepted residual: `peer_id` and the SPKI are persistent by design, so a peer that completes TLS can correlate this phone across sessions | Never add a field to `HELLO` (or anything else sent before authentication) without a PROTOCOL change, an ADR amendment and a vector row; never let a receiver read device metadata from `HELLO`; never move the pairing name out of `PAIR_REQUEST`; never "fix" the residual by rotating `peer_id` or the identity key — that is an identity redesign |
| 34 | **Something outside the app can drive transport, through the coordinator, and nothing else** (ADR-022 Amendment A2, SEC-010). Every controller of the Android `MediaSession` — lock screen, SystemUI, Bluetooth, a helmet's keys, any app holding the token — gets one grant: `ExternalControlPolicy`'s transport, next/previous and reads, and no session commands (`ExternalControllerCallback`). `MusicSessionPlayer` overrides **every** mutating `Player` method: play/pause/`setPlayWhenReady` → `play()`/`pause()`; **Stop → `pause()`** (a synchronised pause; there is no one-phone unload); seek, seek-to-default and fast-forward/rewind (Media3's own target from the player's increments) → `seek()`; a seek to another media item is refused; next/previous → `next()`/`previous()` — the same `ExternalTransport` calls an in-app tap makes. Everything else is a no-op, and `onAvailableCommandsChanged` carries the filtered set. Media3's Play from IDLE is then `play()` alone and from ENDED `seek(0)` + `play()`, both through the gate. The player's owner (`ExoPlayerMusicPlayer`) drives `ExoPlayer` directly and is unaffected. iOS's `NowPlayingController` is the same shape | Never let a `MediaSession` command reach `ExoPlayer` around `MusicCoordinator`; never offer `PREPARE`, speed, repeat, shuffle, volume, media-item or session commands to a controller; never make Stop an `ExoPlayer.stop()`; never forward a `Player.Listener` with Kotlin `by` (it forwards none of Java's default methods) or let `onAvailableCommandsChanged` pass the raw set; never upgrade Media3 without the reflection tests' list of overridden mutators and listener callbacks still green |

Reasoning: `docs/DECISIONS/ADR-001…031`.

## Platform stack and baselines

**Binding baselines** (ADR-011): Android `minSdk 31`, `compileSdk 36`, `targetSdk 36`, Gradle
toolchain pinned to JDK 21. iOS deployment target **26.0**, Swift 6 strict concurrency.
Confirm the iOS target against the installed Xcode SDK before Phase 1 iOS scaffolding is done.

- **Android:** `AudioManager` focus/route (`setCommunicationDevice`, API 31+), Media3 `MediaSessionService`, one ride foreground service.
- **iOS:** one process-global `AVAudioSession` owner with **two** configurations — `.playback` for music-only, and `.playAndRecord`/`.voiceChat` with `[.allowBluetoothHFP, .allowBluetoothA2DP, .mixWithOthers]` for the intercom. `.allowBluetooth` is the deprecated spelling. RideLink applies its own player gain; it does not use `.duckOthers`. `UIBackgroundModes: audio`. Handle route change **and** interruption **and** media-services-reset.
- **Bluetooth is only phone↔its own audio device.** Never phone↔phone.
- **iOS library = app container only** (document-picker import). `MPMediaLibrary` is unusable (ADR-009). The pillion's catalogue starts empty and fills by peer transfer.
- **Ride Mode starts only from a visible app** (ARCHITECTURE §6.4). The microphone foreground service and the capture device are opened while foreground-visible, then the screen may be locked. Never start mic capture for the first time from the background. Work within platform background rules; never bypass them.
- **Highest product risk:** opening the mic forces most Bluetooth endpoints from media-quality output onto the duplex profile, degrading music. Output is **not** independent of input — that is modelled as `profile_coupling: "input_forces_output"`. Five intercom modes (A–E) are one policy object for exactly this. Default **Mode C (PTT)** until `docs/PHASE0_RESULTS.md` is filled in. The capture device stays open for a whole ride segment; PTT/VOX gate transmission, not the hardware.

## Directory structure

```
android/     Kotlin app — 5 Gradle modules: app, core, network, audio, data   (planned)
ios/         Swift app — thin Xcode target + RideLinkCore, RideLinkPlatform    (planned)
protocol/    Wire schemas + golden test vectors shared by BOTH platforms' tests
docs/        REQUIREMENTS · ARCHITECTURE · PROTOCOL · TEST_PLAN · STATUS · DECISIONS/ · test-results/
tools/       Local helper scripts (no deps, no network)
```

Android `core` (JVM) and `RideLinkCore` (pure Swift) are mirror images: `core.security` and
`RideLinkCore.Security` in particular are line-for-line ports, because a one-byte difference in
either would produce a different `identity_spki_sha256` on one phone than the other.

## Shared protocol vectors — not optional

Both platforms' unit suites run the **same** `protocol/vectors/*.json`. A wire mismatch must fail
a laptop unit test, not surface on a ride.

- Adding or changing a message shape means adding or updating vectors in the same change.
- A vector that passes on one platform only is a release blocker.
- Every protocol bug found on a device gets a vector added **before** the fix.
- `vectors/sas/` and `vectors/identity/` contain fabricated test values only. Never a real key, token, exporter output or pairing code. Most vector sets are **generated**, each deliberately an independent third implementation of what it pins — `identity/`, `session-gate/`, `voice-signal/`, `voice-fsm/`, `intercom/`, `audio-state/`, `hex-identifiers/`, `ulid-identifiers/`, `display-name/`, `transfer-admission/`, `keepalive/`, `hello/`, and Phase 5's `session-clock/`, `ordering/`, `drift/`, `queue/`, `playback-messages/` and `queue-messages/`. Edit the generator, not the JSON.

## Never change protocol or architecture silently

If a change touches the wire format, the security model, the state machine, module boundaries or
a platform baseline:

1. Say so explicitly in the response — do not fold it into an unrelated change.
2. Update `docs/PROTOCOL.md` / `docs/ARCHITECTURE.md` in the same change.
3. Add an ADR, or append a dated `## Amendment An` to the existing one. Never rewrite an accepted ADR in place; a superseded decision gets `Superseded by ADR-nnn`, not deletion.
4. Update the affected vectors and `docs/TEST_PLAN.md`.
5. Update `docs/STATUS.md`.
6. Leave no stale example behind — grep the repo for the old field name, message shape or module name.

Contradictions between documents are bugs. If two documents disagree, stop and resolve it rather
than picking one.

## Privacy rules (non-negotiable)

- No analytics / ads / telemetry / crash-reporter SDK. No backend. No account.
- **Never write microphone audio to disk.** Voice lives in RAM, only while a session is active.
- Logs go through `core.logging` / `RideLinkCore.Logging`, which redact by construction: paths → basename, `peer_id` → 6 chars, `identity_spki_sha256` → 6 hex, `conn_tiebreak` → 6 hex. **Pairing SAS codes, TLS secrets, exporter output and bulk tokens have no log path at all.**
- **`HELLO` carries no device metadata** (rule 33): no device name, platform, OS or app version is sent before the trust gate. `PAIR_REQUEST`'s sanitised name is the only one on the wire.
- **mDNS TXT records carry only `{v, dh, plat}`** — `dh` is an ephemeral rotating handle. No `peer_id`, no SPKI or certificate fingerprint or prefix, no token, no library size, no device name. Anyone on the Wi-Fi can read them. Known-peer recognition happens *after* the TLS handshake.
- Never commit keystores, `.jks`, `.p12`, `.pfx`, `.mobileprovision`, private keys, or personal music. `.gitignore` covers these; keep it that way.
- No unnecessary network requests. No STUN/TURN — ICE uses host candidates only.

## Build / test commands

Both apps are scaffolded and these commands run for real. Toolchain: JDK 21, Android SDK 36
(`/opt/homebrew/share/android-commandlinetools`) and Xcode 27 are all installed. There is
deliberately **no global Gradle**: use the project's wrapper.

**On this machine, prefix every Gradle command with
`-Dorg.gradle.java.home=/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home`** (or set
`org.gradle.java.home` in `~/.gradle/gradle.properties`). Without it the daemon runs on the
machine's default Temurin 25, and `detekt` 1.23.8 fails on every module with a bare `25.0.3` for a
message. CI is unaffected — its daemon is JDK 21 — which is why this only bites locally. See
`docs/STATUS.md` §4 problem 17.

```sh
# Android  (from android/)
./gradlew assembleDebug                  # build
./gradlew :core:test                     # JVM unit tests — fast, no device, runs the vectors
./gradlew test                           # all unit tests
./gradlew connectedAndroidTest           # instrumented
./gradlew ktlintCheck detekt lint        # static analysis

# iOS  (from ios/)
swift test --package-path Packages/RideLinkCore          # pure logic, no simulator
xcodebuild -scheme RideLink -destination 'generic/platform=iOS' build
xcodebuild test -scheme RideLink -destination 'platform=iOS Simulator,name=iPhone 17 Pro'
swiftlint && swiftformat --lint .

# Security spike — re-runnable evidence for the TLS exporter and self-signed X.509 decisions
./tools/spikes/phase1b-tls-exporter/run.sh

# Regenerate the identity vectors (an independent third implementation of the DER encodings)
python3 tools/generate_identity_vectors.py

# Regenerate the trust-gate vectors (ADR-019; an independent third transcription of the table)
python3 tools/generate_session_gate_vectors.py

# Regenerate the Phase 2a voice vectors (ADR-020; both independent third implementations)
python3 tools/generate_voice_signal_vectors.py
python3 tools/generate_voice_fsm_vectors.py

# Regenerate the Phase 2b intercom and AUDIO_STATE vectors (ADR-021; likewise independent)
python3 tools/generate_intercom_vectors.py
python3 tools/generate_audio_state_vectors.py  # + ADR-021 A7's revision_epoch

# Regenerate the hex-identifier vectors (SEC-011: hex is ASCII 0-9a-f only, never Unicode Hex_Digit)
python3 tools/generate_hex_identifier_vectors.py

# Regenerate the Phase 3C vectors (SEC-009 display names; SEC-012 transfer admission and manifest staging)
python3 tools/generate_display_name_vectors.py
python3 tools/generate_transfer_admission_vectors.py
python3 tools/generate_manifest_paging_errors_vectors.py

# Regenerate the connection-admission vectors (ADR-030: pairing rate limit, unauthenticated-connection
# bound, pre-authentication frame budget)
python3 tools/generate_connection_admission_vectors.py

# Regenerate the ULID-identifier vectors (Phase 4B P2: 26 ASCII uppercase Crockford characters, no look-alikes)
python3 tools/generate_ulid_identifier_vectors.py

# Regenerate the keepalive PONG-correlation vectors (ADR-031 §3, STATUS problem 158)
python3 tools/generate_keepalive_vectors.py

# Regenerate the HELLO-shape vectors (SEC-008, ADR-012 A9: no device metadata; legacy HELLOs still accepted)
python3 tools/generate_hello_vectors.py

# Re-run EVERY vector generator (found by name, not listed) and fail unless protocol/vectors/ is reproduced
# byte for byte; CI's `vectors` job runs the same script. The lists above are reminders, this is the check.
./tools/check_vector_generators.sh

# Regenerate the Phase 5 synchronisation vectors (ADR-024; all six independent third transcriptions,
# plus the two closure audits' gate tables). ADR-025 adds no vector set — connection identity and
# coroutine/Task lifetime are not distributed decisions (the reason ADR-024 A3–A7 add none either).
python3 tools/generate_session_clock_vectors.py
python3 tools/generate_ordering_vectors.py
python3 tools/generate_drift_vectors.py
python3 tools/generate_queue_vectors.py
python3 tools/generate_playback_messages_vectors.py
python3 tools/generate_queue_messages_vectors.py
python3 tools/generate_phase5_gates_vectors.py
python3 tools/generate_coexistence_vectors.py

# Cross-platform software integration gate — the Swift and Kotlin implementations as two
# processes joined by a real socket carrying the real protocol. Not in CI; re-runnable locally.
./tools/crossplatform/run.sh

# Sideload builds for the physical phones (ADR-029 A2, docs/SIDELOAD.md). The signing key lives
# outside the repository and its password in the login Keychain; never print, copy or commit either.
./tools/sideload/android.sh keystore                               # once per Mac
./tools/sideload/android.sh build                                  # clean tree only; provenance record
./tools/sideload/android.sh install -s <physical-serial> <apk>     # proves the installed bytes

# Requirements doc (DOCX is read-only input; never modify it)
python3 tools/extract_docx.py docs/RideLink_Requirements_and_Implementation_Plan.docx
```

## Definition of done (per phase)

1. Inspect existing code before changing it. 2. Update docs when architecture moves.
3. Smallest coherent increment. 4. Android builds. 5. iOS builds (when relevant).
6. Unit tests pass. 7. Shared vectors pass on **both** platforms. 8. Integration tests pass where
possible. 9. Static analysis clean. 10. Fix what it found. 11. **Update `docs/STATUS.md`** —
current phase, what was verified (not what was written), tests pending, known problems, exact
next task. 12. Summarize exactly what changed.

**Never call a phase done because the code looks right.** If a step can't be automated, write the
exact manual procedure and record the measured result in `docs/test-results/`.
For latency/drift, collect numbers — not impressions. Report failures and skipped steps plainly.

## Debugging

Reproduce → instrument → isolate → hypothesise → **change one variable** → reproduce →
add a regression vector. Don't change several subsystems at once. Every session state
transition is logged with a monotonic timestamp, prior state, trigger and reason — that log is
the primary debugging artefact.

## Out of scope for V1

Spotify / YouTube Music / Apple Music, cloud sync, >2 peers, group riding, social, messaging,
store publishing, payments, analytics, backend. Resume-able file transfer and partial-manifest
resume are deferred, but the chunk and page framing keep both possible.

## Current phase

**Phase 8 — Release Hardening & Software Integration is merged** at
`2aa728fd45bfc37c59ba8a5d75014fc80d77e540` (PR #6), and Phase 8.5's UI polish at
`5b06918` (PR #12). **Phase 9 is physical qualification**, and whether the software is ready
for it — the 24 September 2026 project audit, its fixes (STATUS problems 101–108) and the exact
next task — is `docs/PHASE9_READINESS.md`. Phase 7 was
independently reviewed, merged at `48b7a8e5d07fe52010d05c1893d3f914722d80f0`, and its
post-merge CI passed. The current evidence and remaining gates are in
`docs/PHASE8_RELEASE_HARDENING.md`; the Phase 7 narrative below is historical.
No physical iPhone is available: hardware gates remain **DEFERRED — HARDWARE NOT AVAILABLE**.
**Phase 9A** (Android-only physical qualification on the OnePlus Nord 5): its prerequisites merged
as PR #15 (`98438d6`), and the formal run on that build (27 September 2026) passed every peer-free
Android row. It also reproduced three defects on the phone (STATUS problems 110, 111 and 111's
follow-up). Their fixes merged as PR #16 (`d2cd71a`) and **passed the final merged-build
requalification on the phone** (4 October 2026, evidence §14). That pass also escalated problem 114
to an ANR (a ~20 s first composition with a 3,460-track library) and found problem 116 (stale
lock-screen metadata). Both are deferred to Phase 9A.5. Rows that need an authenticated peer remain
**PENDING — AUTHENTICATED PEER UNAVAILABLE**, because the emulator's mDNS is not routable on this
network. Evidence: `docs/PHASE9A_ANDROID_PHYSICAL.md`.

**Phase 9A.5** (release UX and large-library reliability, on `5575269`) is implemented on branch
`phase9a-5/release-ux-library`, pending independent review: problems 112–116 fixed in software,
ADR-005 Amendment A2 (library rows carry provenance; a scan marks only its own rows missing; Room v3)
and ADR-022 Amendment A1 (a plain intercom notification beside the one media-session notification;
the media notification re-posted on track changes). Long lists (library, Up Next, the other phone's
music) are lazy destinations, never children of a scrolling column. Nothing ran on the OnePlus; the
post-merge phone checks are TEST_PLAN §4.3a. Record: `docs/PHASE9A5_RELEASE_UX.md`.

**Security remediation integration** (4 December 2026; local branch `security/integration-main`, **not pushed,
not merged, not independently reviewed**): SEC-001…SEC-012 and their corrections, developed from `4104e81`
in parallel with `main`'s Phase 9B-A fixes, are ported onto `origin/main` `d8cc554`. The security line's STATUS
problems are renumbered 139–170 and its ADR amendments after `main`'s; the mapping is `docs/STATUS.md`'s top
entry and `docs/SECURITY_REGISTER.md`. *Forget peer* is `IDLE`-only and memory first (ADR-012 Amendment A10,
a product decision). SEC-013 (problem 170) is open and not started. Nothing in it has run on a phone.

**The Phase 8 PR has been independently reviewed once, and both of its findings are closed
(`docs/STATUS.md` problems 94 and 95).** The first is rule 27 above and the sharpest instance yet of
this repository's standing lesson: Phase 8 found a genuine resource defect, and its fix asked the
right question **one step too late** — on a leader the apply node is created by the outbound commit
hook, which runs after `send` returned true, so refusing there abandoned authority the follower
already had. Capacity is now reserved before an authoritative command can be delivered
(ADR-024 Amendment A11). The second closed the cross-platform **software** gate with a live
two-implementation session over a real socket (`tools/crossplatform/run.sh`, ADR-029 Amendment A1) —
the first time the Kotlin and Swift implementations have ever spoken to each other, and the first
cross-platform confirmation that ADR-018's exporter-derived six digits agree. The interactive
emulator ↔ simulator UI journey is an **environment limitation**, recorded as one rather than folded
into the hardware-deferred list.

### Historical Phase 7 implementation notes

**Phase 7 — Ride Mode and resilience. Software closure is implemented on the feature branch;
physical ride qualification is explicitly deferred — hardware not available.** `STATE_REQUEST`/
`STATE_SNAPSHOT` close the previously-recorded gap (STATUS.md problem 42) exactly per PROTOCOL §10's
existing spec — no field invented, `STATE_SNAPSHOT.playback`'s `queue_item_id` derived from §5's own
cross-reference. `StateResyncGate` is the one new pure, generation-keyed decision table; reconciliation
reuses Phase 5's existing role/generation-checked apply path wholesale, never a second one. Ride Mode
is real production `SessionFsm` traffic (`startRide()`/`endRide()`), with a simplified riding UI on
both platforms whose visibility is a pure projection of FSM status — never a second navigation
authority. Automatic reconnect, fresh clock sync after reconnect, and voice/coexistence continuation
across reconnect were all audited and confirmed already correct before this phase; nothing needed
building there. **This phase's own reconnect/second-ride stress testing found and fixed two real,
pre-existing defects before closure**: a leader's own queue was being wiped on every ordinary link
loss since the original Phase 5 integration ([ADR-024 Amendment A8](docs/DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a8--19-september-2026--a-leaders-own-queue-must-survive-a-link-it-did-not-choose-to-lose)),
and `STATE_SNAPSHOT` could reach the wire out of order relative to `QUEUE_SNAPSHOT`/`PLAYBACK_STATE`
because it bypassed the single ordered outbound writer ([ADR-028](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md)).
A third, iOS-only defect — Ride Mode's visibility gate dropping the rider back to the main screen the
instant an ordinary reconnect began — was found by direct review and fixed. All three reproduced
against unmodified production before fixing.

**An independent review of that pass then found two more confirmed blocker groups, both fixed**
([ADR-028 Amendment A1](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a1--20-september-2026--independent-review-two-confirmed-blocker-groups-both-fixed)
+ [ADR-024 Amendment A9](docs/DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a9--20-september-2026--a-null-timeline-is-not-the-same-fact-as-nothing-to-restore)).
**Blocker 1**: outbound `STATE_SNAPSHOT`/`STATE_REQUEST` were admission-checked but not
generation-*bound* to the actual socket write — the same class already fixed once for `VOICE_*`
(ADR-020 A9) and Playback (ADR-024 A2), reopened because ADR-028's own "alternatives rejected"
reasoning wrongly concluded the admission proof made a bound writer redundant; fixed by reusing the
existing mechanism outright. **Blocker 2**: reconnect/resync did not reliably reconstruct authoritative
playback, for five linked *pre-existing* Phase 5 defects — a leader's own current track did not
survive a link loss, a normal reconnect's snapshot silently skipped restoration, a
clock-or-content-not-ready snapshot was dropped instead of held, the outer coordinator couldn't tell
applied from deferred from rejected, and a leader's track identity could leak past its own ride's end
— all reachable through Phase 5's own machinery, which Phase 7's new call path was merely the first to
reliably exercise. No wire change. Both reproduced against unmodified production before fixing, on
both platforms.

**A second independent review then accepted the generation-bound resync writer and found three more
confirmed blockers, all fixed** ([ADR-028 Amendment A2](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a2--20-september-2026--independent-review-round-3-three-confirmed-blockers-all-fixed);
STATUS problems 76–80). **Blocker A**: `drainDeferredEvents` began with a blanket desync guard, and
Amendment A1 had made a reconciliation snapshot that cannot restore yet *retained in that same
stream* — a cycle, because the flag clears only when that snapshot applies and it could apply only
from the drain the flag stopped. A follower left desynchronised permanently, however promptly the
precondition resolved. Fixed by a **per-item** rule — an authoritative state frame *is* the repair
and may drain; an incremental command stays blocked — plus the second half liveness needed: ADR-024
A1 Finding C's refusal rule now reaches a command already **held**, not only one arriving, so nothing
blocks the repair at the head. **Blocker B**: a deferred reconciliation could never report
completion, because iOS compared the completion's generation against the *wire* request's, which the
deferral itself had already correctly cleared; one field was carrying two obligations. They are now
two, and the reconciliation one carries immutable, monotonic generation ownership — compared, never
re-derived. Android's diagnostics-inferred equivalent was replaced by the same explicit signal,
because it could not tell "converged" from "**discarded**". **Blocker C**: no production path
connected End Ride to the owner of ride-segment playback authority — the order existed only in tests
that called `leaveSynchronizedMode()` by hand, the "a test proves an order production does not"
shape this file's standing lesson already names — so ride 1's track could be reported as ride 2's
authoritative truth. The ride is now a **third lifetime** beside the control generation and the
playback epoch: a strictly increasing ride epoch, assigned synchronously before any scheduling hop
and compared rather than re-derived. **End Ride is not End Session** — no ADR-026 teardown, and local
music is untouched. **Two further defects were found by this pass's own work**: an unbounded
`STATE_REQUEST` storm when a follower is desynchronised *and* holds a deferred reconciliation (it
exhausted the JVM heap in the regression before it was closed), and an index-based `removeFirst()` in
`drainDeferredEvents` that can act on the wrong frame when the held stream shortens inside one of its
suspensions. All reproduced against unmodified production on both platforms first. One disclosed
limitation stands: `ios/RideLink.xcodeproj` has **no unit-test bundle**, so
`SessionCoordinator.endRide()` is untestable there — the ride lifetime's decisions live in
`RideSegmentLifecycle` inside `RideLinkPlatform` so they are testable at their real seam, and
Android's regression exercises the genuine entry point. No physical Bluetooth, iPhone,
battery/thermal, or riding result is claimed. Phase 8 is untouched.

**A fourth independent review then audited round 4's own fixes and found two more confirmed blockers,
both fixed** ([ADR-028 Amendment A4](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a4--20-september-2026--independent-review-round-5-two-confirmed-blockers-both-fixed)
+ [ADR-024 Amendment A10](docs/DECISIONS/ADR-024-synchronized-playback-integration.md#amendment-a10--20-september-2026--applyplay-says-why-it-did-not-apply);
STATUS §2ay, problems 88-89). **Its standing lesson is round 4's turned one notch: when the lifetime is
right, check the *value*.** Neither blocker was a wrong rule; both were a fact **reconstructed at a
moment that could not know it**, hiding inside a guard that was already there and already correct.
**Blocker 1**: `rideAuthorityEpoch` asked exactly the right question and read an owner that had not
been installed yet — `recordRideAuthority` read `lastRideLifecycleEpoch`, which only a successful
`beginRideSegment` could move, and `SessionCoordinator.startRide()` handed that call to
`launchInSession`. So the ride the FSM had accepted and the ride the one owner of ride-scoped authority
knew about were two facts with a window between them, and authority ride 2 established inside it was
stamped ride 1 and destroyed by ride 1's late cleanup. Fixed by **removing the window**: `RideEpochBox`
mints and publishes the epoch in one lock-held step, synchronously, before either boundary hands
anything to a continuation — and `beginRideSegment`/`RideSegmentLifecycle.startRide` are **deleted**,
because a Start Ride establishes no authority and one that defers nothing cannot be overtaken. Every
round-4 regression had forced the safe ordering, which is "a test proves an order production does not"
for the third time. **Blocker 2**: `applyPlay` refused exactly the right writes and reported four
distinct refusals as one bit — `Unit` on Android (so `restoreFromPlaybackState` returned `APPLIED`
unconditionally and a ride-cancelled reconciliation became `RECONCILED`), `Bool` on iOS (so every
`false` became `.deferredContent`, a word that *promises* retained work that did not exist, leaving the
obligation outstanding for the session). Fixed with a precise result contract —
`APPLIED`/`DEFERRED_CONTENT`/`DEFERRED_CLOCK`/`REJECTED_STALE`/`REJECTED_RIDE` — under three
invariants: **every `DEFERRED_*` corresponds to actual retained work carrying the same obligation id**,
every terminal cancellation names the exact obligation, and **only genuine convergence may produce
`RECONCILED`**. `ResyncCoordinator` needed no change on either platform; it was being told the wrong
thing. No wire change; no vector moved. Both reproduced against unmodified production first, and each
fix re-proved in isolation.

**A fifth independent review then audited round 5's own fixes and found one more confirmed blocker, in
two reachable orderings, both fixed** ([ADR-028 Amendment A5](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a5--20-september-2026--independent-review-round-6-one-confirmed-blocker-two-reachable-orderings-of-it-fixed);
STATUS §2az, problem 90). **Its standing lesson is aimed at round 5's own written argument.**
`recordRideAuthority`'s round-5 doc comment argued at length that reading `rideEpochs.current` live
was safe because every route from `RIDE_ACTIVE` back to `CONNECTED` is "already proved against …
with no suspension between" — and that argument was wrong, because it treated `synchronizedModeEpoch`
moving as the same fact as "an End Ride happened", when `SessionCoordinator.endRide()` mints and
publishes its ride epoch synchronously but hands the actual cleanup — `leaveSynchronizedMode`, the
only place `synchronizedModeEpoch` moves for an End Ride — to `launchInSession`, asynchronously.
**Ordering 1**: an operation admitted under ride 1, parked in `content.resolve` across an accepted End
Ride *and* a further accepted Start Ride, resumed with `synchronizedModeEpoch` unchanged (cleanup
still parked), wrote ride-scoped state, and was stamped by `recordRideAuthority()` with a *live*
`rideEpochs.current` that Start Ride 2 had already advanced — mislabelling ride 1's stale work as ride
2's authority, which ride 1's own (correctly superseded-refusing) late cleanup then left standing
permanently. **Ordering 2**: genuinely new authority admitted *after* an accepted End Ride but before
that boundary's own delayed cleanup ran shared the cleanup's freshly minted epoch value at admission —
indistinguishable under round 5's `<=` comparison from ride 1's own stale residue — and the delayed
cleanup destroyed it. Fixed by making provenance travel with the operation: every admission point
(`applyAuthoritative`, `applyPeerPlaybackState`) now also captures `admittedRideEpoch = rideEpochs
.current` before its first suspension, threaded through every intermediate apply function alongside
`rideLifetime`, with every existing ride guard gaining a second clause (`rideEpochs.current ==
admittedRideEpoch`) that refuses (`.rejectedRide`) rather than writes on a mismatch — closing ordering
1. `recordRideAuthority()` now takes `admittedRideEpoch` as an explicit parameter rather than reading
the live property, making the invariant structural rather than merely true at one instant.
`endRideSegment`'s comparison became **strict** (`<`, not `<=`) — closing ordering 2, by telling
authority admitted in the CONNECTED gap that follows a ride apart from that ride's own stale residue,
which the two share a value under `<=` but not under `<`. No wire change; no vector moved. Both
orderings reproduced against unmodified production first, and a first-draft weakness — stamping via a
live read that the new guard merely proved equal *at that instant*, the same shape round 5's own
broken argument took — was found and corrected in this pass's own fresh-fix audit before anything was
pushed. **Android is unaffected by construction**: its End Ride cleanup runs synchronously with no
suspension between the epoch mint and the cleanup, so the window this fix closes never opens there,
and no Android source file changed.

**A sixth independent review then audited round 6's own fixes and found one more confirmed blocker, in
three reachable forms, all fixed — and it is the first of these rounds to find the defect on *both*
platforms** ([ADR-028 Amendment A6](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a6--20-september-2026--independent-review-round-7-retained-work-must-carry-the-ride-that-admitted-it);
STATUS §2ba, problem 91). **Its standing lesson: provenance that exists only while an operation is
*executing* is not provenance.** Round 6 was right that a ride lifetime must be captured at admission
and compared rather than re-read, and it threaded exactly that through every directly-executing apply
path. What it never asked is what happens when the operation stops executing and becomes **stored**:
at that moment its two threaded values went out of scope, `DeferredEvent` recorded the control
generation and the reconciliation obligation id and nothing else, and the replay — `drainDeferredEvents`,
after a clock recovered or a transfer finished — captured a **fresh** ride admission from whatever was
live by then. **Bug A**: a `PLAY` held for an untrustworthy clock under ride 1, replayed across an
accepted-but-uncleaned End Ride *and* a Start Ride, pre-rolled and started on the real player and was
stamped `rideAuthorityEpoch = 3` — ride 2's epoch on ride 1's work — after which ride 1's own
(correctly superseded-refusing) cleanup left it standing forever. **Bug B**: the same through a
retained `STATE_SNAPSHOT`, reported `RECONCILED` under ride 2 — the obligation id answers "is this S1
or S2?" and the generation answers "is this lifetime live?", and neither answers "is S1 still
authorised by the ride that admitted it?". **Bug C**: an **append-time** race, where the full-restore
pre-check suspends and then retains while re-proving only the control generation. Fixed with one
immutable `RideAdmission { synchronizedModeEpoch, rideEpoch }` captured at each path's **real**
admission point, **stored on the retained event**, replayed unchanged and proved before every write
and every retention; a required `ride:` parameter so a replay cannot silently mint a replacement; and
a drain that **pops** retired work, cancels its obligation (`REJECTED_RIDE` → `CANCELLED`, never
`RECONCILED`, never an indefinite deferral) and continues rather than wedging the stream.
`DeferredEvent.queueSnapshot` deliberately carries none — End Ride does not retire queue authority,
traced rather than assumed. **Android is affected by form C alone**, and the reason is its production
path: End Ride's cleanup is synchronous there so retained work cannot outlive it, but `content.resolve`
in the pre-check is a genuine admission-to-retention suspension and the only one. No wire change; no
vector moved.

**A seventh independent review then audited round 7's own fixes and found one more confirmed blocker
in three places — and, separately, proved that the recurring CI timeout was a real production defect**
([ADR-028 Amendment A7](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a7--21-september-2026--independent-review-round-8-a-proof-taken-before-a-suspension-authorises-nothing-after-it-and-the-ci-wall-was-a-real-defect);
STATUS §2bb, problems 92-93). **Its standing lesson: the caller owns its own bookkeeping, and a
downstream refusal cannot un-publish it.** Round 7's retained `RideAdmission` is right and unchanged;
what it lacked was a proof *adjacent to the write the caller itself performs*. `drainDeferredEvents`
proved the retained admission at the top of its loop, then suspended in `estimate()`/`stillCurrent`,
then popped the item, wrote `lastAppliedSeq`, published `lastAppliedCommandSeq` and counted a
recovery — and only then called `applyAuthoritative`, which correctly refused the frame as
`.rejectedRide`. The effect never happened and the wire was told it had, because `lastAppliedSeq` is
what `PLAYBACK_STATE.command_seq` and `STATE_SNAPSHOT.command_seq` publish as "reflected in my
authoritative playback state". The same shape sat in `admitAuthoritativeCommand` (both sequence
numbers), in the `.playbackState` drain branch (`recoveredCommandCount`, documented as *applied*,
incremented before the outcome was known), and — found by the sweep — in `onCommandOutcome`,
`playSynchronized` and `servePlaybackIntent`. **Neither sequence number advances for a command a ride
boundary refused**: `CommandOrderGate` treats a gap as `.accept`, so the floor may stay put, while
advancing it would make the leader's own re-statement a `.duplicate` — ADR-024 A1 Finding C's existing
rule applied to the third lifetime. **The CI half is the more important finding.** Two
`ReconnectResyncStressTests` cases had been timing out with a bare `notReady`; instrumenting the poll
that hung, dumping the state at the timeout and counting the leader's silent early returns produced
exactly one cause every time — `enqueueStateSnapshotReply`'s `role == nil`. `role` is cleared by a
link loss and set again by `handleConnected`, which `SessionCoordinator` reaches through a
continuation, while the peer's `STATE_REQUEST` arrives on the read loop of the freshly authenticated
connection; nothing orders the two, so a request for the **live** generation reached a leader whose
own `.connected` was still queued and was **dropped permanently** — PROTOCOL §10 has no retry and
`StateResyncGate` sends exactly one request per generation. A `STATE_REQUEST` is now **retained** in
one generation-stamped slot and replayed by `handleConnected`, compared and never re-read. Mirrored on
Android, where the same three unordered paths exist. No wire change; no vector moved. Independent
review of *this* pass has not yet run.

**A third independent review then audited round 3's own fixes and found two more confirmed lifecycle
blockers, both fixed, plus two more found by its own §17 audit** ([ADR-028 Amendment A3](docs/DECISIONS/ADR-028-ride-mode-and-state-resynchronization.md#amendment-a3--20-september-2026--independent-review-round-4-two-confirmed-blockers-both-fixed);
STATUS §2ax, problems 83-86). **Its standing lesson is the sharpest form of one this repo keeps
relearning: an identity is not a lifetime, and the freshest fix is where the two get confused.**
Round 3 gave the ride an epoch and the reconciliation a generation, then asked each a question it
could not answer. **Blocker 1**: `endRide()` crosses a scheduling hop, and round 3 refused any cleanup
whose epoch was no longer current — which protects ride 2 (Property A) and breaks Property B in the
same statement, because `startRide` deliberately establishes nothing, so a Start Ride pressed first
merely *bumped the epoch* and ride 1's `currentPlaybackIdentity` was left standing as the only thing
ride 2's first `STATE_SNAPSHOT` had to report. Removing the check would have been strictly unsafe, so
the boundary now compares against `rideAuthorityEpoch` — the ride that **established** the live
authority — and refuses only when a *strictly newer* ride owns something of its own. **Blocker 2**:
End Ride discards the inner retained reconciliation and nothing told `ResyncCoordinator`; since End
Ride deliberately does **not** move the control generation, a generation-keyed completion let the next
genuine reconciliation under that same generation complete the discarded one and publish ride 1's
`command_seq` as `RECONCILED`. Fixed with an immutable obligation **id** that travels into the
retained anchor and back out with its terminal result, plus an explicit `onReconciliationCancelled`
raised from the one place the held stream is discarded; applied and cancelled are mutually exclusive
and **only applied may produce `RECONCILED`**. The obligation is recorded *before* the suspending
apply, which is load-bearing in both directions. **§17's two**: `applyStep` had no ride proof at all
and could stop local music after End Ride (FR-025 says it keeps playing), and `applyPlay` reached
through another apply path compared the post-End-Ride value with itself — so the ride lifetime is now
captured **once where the operation is authorised** and threaded, compared and never re-read. No wire
change; no vector moved. All four reproduced against unmodified production first. (It was
subsequently reviewed — see the fourth independent review above.)

Accepted baseline:

**Phase 6 — intercom/music coexistence. Software closure is implemented on the feature branch,
independently reviewed once with two confirmed blockers fixed** ([ADR-027 Amendment A1](docs/DECISIONS/ADR-027-intercom-music-coexistence-ownership.md#amendment-a1--18-sep-2026-independent-review-two-confirmed-blockers)),
**and physical qualification remains explicitly deferred.** `IntercomMusicCoexistence` is the one
mirrored, vector-pinned decision seam. It applies multiplicative 25%/35% ramps through the existing
player, uses exact-track local suppression for Mode D, leaves Mode E unaffected, preserves user volume
and Phase 5 authority, and isolates voice/music failures. Every effect is generation-bound and terminal
teardown joins restoration. One coordinator owns the process-global iOS audio session. VOX policy is
fully testable with synthetic levels, but production remains **PENDING REAL AUDIO INPUT / LATER
HARDENING** because the pinned public WebRTC APIs expose no suitably fast level source. No physical
Bluetooth, iPhone, audible-quality, screen-lock, or riding result is claimed.

**Phase 5 — synchronized playback. Software closure is CLAIMED as of the thirty-fifth session
(`docs/STATUS.md` §2al) and re-affirmed after an independent review of that pass (§2am); real-device
validation is a separate claim and is NOT made.** The final audit confirmed problem 50 (reachable, and
worse than STATUS recorded), found and fixed problem 56 (an offer that could not be sent still advanced
the table, and `start`'s idempotence then made the reconnect rebuild a no-op — voice wedged for the ride
segment, no race required), closed problem 41 by executing iOS's production scheduled start and
varispeed (which never needed a simulator — `AVAudioUnitVarispeed` is on macOS), and swept the new
second-session lifecycle fifty times without finding anything.

**The thirty-sixth session then reviewed that pass and found three defects in it** (§2am, ADR-020
Amendment A6), all fixed and all reproduced against the pre-fix sources first: **57** — problem 56's fix
made a *failed send* speak for a *control lifetime*, so a send whose `Boolean` arrived late discarded a
**successor's** queued offer (wedging voice exactly as problem 56 had) and erased a pending
`StopRequested`, which stops `TeardownComplete` ever being emitted (rule 21); **58** — the iOS hard-seek
test seeked to 1 500 ms in a 509 ms fixture, so it passed over **zero scheduled frames** in 38 ms, and it
was hiding a production defect that left `playing == true` with no completion callback (and aborted the
process on a negative local seek); **59** — problem 56's `SendVoiceState` exemption left the
**answerer's** half of the same wedge open. **60** was open and is now **fixed**.

**The thirty-seventh session (`docs/STATUS.md` §2an, ADR-020 Amendment A7) closed problem 60 and opened
problem 61 in the same pass.** Both of 60's windows were re-verified from production before anything
was changed, and the second turned out **not to be a race at all**: `ControlSessionManager.promote`
waits on nothing that consumes the predecessor's `LinkLost`, so a successor authenticates and admits
its own `VOICE_OFFER` while that loss is still unconsumed — now a test over two real TLS sessions on
one real manager. Both are closed by *lifetime identity*: the admitting generation travels from
`ReadFrameBinding` to `VoiceSignalSink.submit` to `VoiceInput.SignalReceived`, `ControlEvent.LinkLost`
names the generation that ended, and `VoiceInputMailbox` both discards and refuses against it. **No
wire change and no vector change** — the reducer reads neither field. Then this pass's own 50-run
stress run found the *state* half of the same window (**61**): a boundary applied after a successor's
work has already been **reduced** retires the successor's negotiation. The suppression that would close
it was implemented, mirrored, tested and **rejected** as strictly worse — admission is not application
— so 61 is recorded rather than half-fixed. **The sharpest lesson yet: this pass's own fix needed a
fix, and its own stress run is what found that, not a later audit.**

**The thirty-eighth session (`docs/STATUS.md` §2ao, ADR-020 Amendment A8) closed problem 61, and is
rule 23 above.** It reproduced the defect from unmodified production on both platforms first — the
Android engine trace is the whole finding: `start(…)`, `applyRemote(OFFER)`, `createAnswer`, then
`stop`. The fix gives the pure table an owner: a negotiation names the authenticated control lifetime
that **established** it, and a boundary retires it only when the lifetime that ended is not older than
that owner. **It is not the rejected suppression**, and P61-B is the regression that proves it — a
successor's offer refused by `GENERATION_MISMATCH` leaves the predecessor the owner, so the
predecessor's own boundary still retires it. Two directions are deliberate and easy to get wrong: a
boundary naming a *newer* lifetime still retires an older owner (or a lost boundary would strand a
dead negotiation forever), and a `StartRequested` with no authenticated lifetime opens capture but
starts **no** negotiation (an un-retirable negotiation is worse than the defect being fixed). **No wire
change; the vectors DID move** — the first of ADR-020's eight amendments where the control lifetime is
part of what the pure table decides. This pass was *handed* its defect by the previous one rather than
having to find it, which makes its finding cheap and its **fix** the thing to audit next.

**The thirty-ninth session (`docs/STATUS.md` §2ap, ADR-020 Amendment A9) did exactly that, and is rule
24 above.** It audited A8's own fix and found **two** reachable defects in it, both reproduced from
unmodified production on both platforms before anything was changed. **63** — a held remote offer could
be *adopted* by a lifetime that did not deliver it: a tap under a successor answered a predecessor's
SDP, reused a `voice_session_id` the offerer had already discarded, and moved the owner to the
successor, after which the predecessor's boundary was *superseded by rule 23 itself* and inert. That is
problem 56's wedge re-created by the amendment written to prevent that class. **64** —
`VoiceSignalRelay.send` resolved the authenticated writer at the moment of the **write** rather than of
the authorisation, so `start(controlGeneration = 1)` produced three frames and **all three went out on
generation 2**; the peer accepted a `VOICE_OFFER` as current on a connection that never authorised it.
Fixed by putting the authorising lifetime on the outbound action and making the transport compare
rather than re-read — ADR-024 Amendment A7's rule pointing outwards. Each half was re-proved in
isolation: reverting one makes exactly its own regressions fail. One hypothesis was **withdrawn on
evidence** rather than asserted (a stale send failure applied after a successor's rebuild is
unreachable, because `SEND_FAILURE` outranks `CRITICAL` and the single consumer is parked inside
`perform`) — and the Android draft of that test had passed *vacuously*, which the iOS run caught.
**No wire change; the vectors moved again.** The standing instruction now has two passes behind it:
**audit the newest fix first** — and this pass's fix is now that code.

**The fortieth session (`docs/STATUS.md` §2aq, ADR-020 Amendment A10) audited A9's own fix and found one
more, and it is rule 25 above.** A9 got the *safety* answer right in both directions of "may this press
answer that held offer?" and the **liveness** answer wrong in one: a stale press meeting a newer held
offer was refused, and nothing would ever have answered that offer — the peer sends one per
`voice_session_id`, §7.8's rebuild had already run and found no consent recorded, and a user who has
consented does not press again. **A9's own regression hid it by supplying a second `start(B)` that
production never sends.** Reproduced first, against unmodified iOS production, at the coordinator's real
decisions — `startIntercom` reads the live generation and then defers the controller call, so the press
arrives behind a successor's offer — and the reproduction asserts progress from the last event production
produces, with no second press anywhere. Android cannot reach the ordering today because its press offers
synchronously, and a real-`SessionCoordinator` test now pins that difference rather than leaving it to
luck. A second, separate finding is recorded on its own (problem 67): three bare `Task`s in
`SessionCoordinator` were continuations nothing joined, which rule 21 forbids. **The standing instruction
has three passes behind it now: audit the newest fix first — and audit what a regression *supplies* as
carefully as what it asserts.**

**Problem 69 is implemented with explicit one-shot intent (ADR-020 Amendment A11; STATUS §2ar).**
A gap Start records consent plus `pendingStartIntent`; it owns no control lifetime.
`ControlAuthenticated(B)`, emitted from the generation named by `Connected(B)`, supplies authority
and consumes the intent once. If B reduces first, its recorded authority meets the delayed nil Start.
The pure reducer owns both that decision and the existing consented reconnect rebuild; the
coordinator must not emit a second Start from published `localAudioOpen`. Duplicate availability and
`NegotiationSendFailed` never create a retry. Stop/ENDING clear intent. A held B offer supplies its
own authority and ID when nil supplies consent. A new lifetime replaces obsolete media with a fresh
negotiation, never by changing its owner in place. Mailbox retirement applies to availability as well
as frames, and every outbound effect remains generation-bound. iOS delivery stays in
`launchInSession`; teardown cancels and joins it. Android mirrors semantics but has synchronous Start
admission. No wire change. See STATUS §2ar for measured verification and remaining gates.

**Problems 70 and 71 are repaired by ADR-020 Amendment A12 (STATUS §2as), pending independent
review.** iOS controller shutdown closes admission and cancels/joins attachment, mailbox consumer,
diagnostics polling and route consumption before final idempotent cleanup. All shutdown callers
join one terminal task; retain handles through their awaits and never reattach a closed controller.
An already-reduced Stop must finish its cleanup even if shutdown interrupts its send. A deferred
Start(A) arriving after recorded ControlAuthenticated(B) contributes consent only when B is newer;
the explicit B event supplies authority. Never relabel an A effect or weaken transport binding.
No generic consent-driven retry. Problem 69 remains accepted; physical gates remain pending.

**TEST_PLAN §5.2's S-01…S-12 remain pending and no alignment figure exists.** Fourteen passes have each
found something already CI-green. §2al's lesson stands — two of the three areas it investigated were
**described inaccurately in STATUS**, in opposite directions, and a third defect lived entirely inside a
row's stated mitigation, so **a problem row is a hypothesis, not a finding**. §2am adds the one to
carry: **a fix is a hypothesis too, and the freshest fix is the least-audited code in the repository.**
All three of its defects were one session old, green in CI, each already carrying a regression — and one
re-created, by a different route, the exact failure it had been written to remove. **Audit the newest
fix first.**

The history below is kept because its lessons stand. Before that closure:

**Closure-audited seven times. A7's findings and the Phase 4 defect
it deliberately left open (`docs/STATUS.md` §4 problem 44) are both now fixed and green on both
platforms — but software closure was withheld at the time: closing problem 44 meant sweeping every other
inbound family, and that sweep found three more confirmed reachable instances of the same class
(ADR-025, `docs/STATUS.md` §2ai), one of them in PROTOCOL §4.5's two-human pairing gate. Ten passes
have each found something in code that was already CI-green. The real-device synchronized-playback
gate is also still open. At that historical point Phase 6 and Phase 7 had not started.**

**The tenth pass is rule 21 above (ADR-026, `docs/STATUS.md` §2ak), and its lesson is about what an
audit can even see.** `SessionFsm` has carried `ENDING -> IDLE` and `DISCONNECTED -> DISCOVERING`
since Phase 1a with **no production emitter on either platform**, so an ended session or a spent
reconnect budget meant force-quitting the app. Fixing that was two-thirds ordering work — the
pre-fix `ENDING` effect *launched* `ControlSessionManager.shutdown()` and returned, so emitting
`TeardownComplete` there would have let a successor bind a listener the predecessor then closed. What
matters more: making a second session reachable immediately exposed a defect that had been **one
button press away** all along — `shutdown()` detached the three relay sinks that are installed once
per process and never re-installed, so a single **Stop Discovery** silently disabled Phase 4 and
Phase 5 for the rest of the process. It survived six Phase 4 audits and seven Phase 5 audits because
none of them could start a *second* session in which to notice. **Assume the same of anything else
whose failure needs a second session to observe: that area has effectively never been audited.**

`docs/STATUS.md` is the authority on this and is kept current; the sections below are the
architectural summary for phases 1a–2b and remain accurate for *those* phases. Phase 3 (local music
player, ADR-022), Phase 4 (shared catalogue + `ContentHash`-keyed transfer on a second session-bound
TLS connection, ADR-023) and Phase 5 (clock-scheduled playback, drift correction and a replicated
queue, ADR-004 + ADR-024) all landed after this section was last rewritten and are implementation-
complete on both platforms with their real-device gates open — see `docs/STATUS.md` §2q–§2ah.

**ADR-025 is rule 20 above, and it is A7's lesson finished.** A7 proved a frame's authority must come
from the connection it was read from, and threaded that through Phase 5 **only** — recording the rest
as open. Finishing it found the identical defect in Phase 4's manifest/transfer dispatch (the
already-known problem 44) and then three more nobody had asked about: `VOICE_*`, where a stale
`VOICE_STATE { closed }` with no `voice_session_id` is not a generation mismatch to the reducer and so
tore down the *successor's* live media; `AUDIO_STATE`, whose inbox survives a control boundary by
design; and the **pre-authentication family**, which is exempt from the generation gate by design and
was therefore bound to nothing at all — a retired connection's `PONG` pushed its round trip into the
successor's fresh RTT window, and a retired connection's `PAIR_CONFIRM` supplied the remote half of
PROTOCOL §4.5's two-human gate, writing a pin for a peer whose user never confirmed the six digits.
The standing lesson: **"this family is exempt from that gate" is not the same as "this family is
covered", and an exemption needs a gate of its own.**

**Amendment A7 is the shortest standing lesson of the seven, and it is rule 19 above: a frame's
generation must come from the connection it was read from, never from whatever session is live when
its dispatch happens to run.** Six audits — A1 through A6 — all worked at or below the Phase 5 sink,
and every one of them correctly treated the generation as a *value* it was handed; A6 in particular
went to great lengths to attribute losses to it. A7 found that the value itself had been read from
live state one layer above, so a Session A frame whose read-loop continuation resumed after a
reconnect arrived stamped as Session B's authority, on **both** platforms. Fixing that then made
generation arrival **non-monotonic** (`A, B, A` now reaches the ingress queue), which made A6's
eight-bucket loss ledger unsafe — its fold could re-attribute a dead session's refusal to the live
one and recreate A6's own cross-session halt. The ledger is now one bucket per generation, evicting
the smallest, and the safety argument no longer depends on arrival order at all. **A7 also confirmed
a third finding it did not fix** — Phase 4's manifest/transfer dispatch has the identical
live-generation origin — which A7 left open and **ADR-025 closed**, along with three more instances
of the same class that finishing it exposed. Software closure is still withheld, for the reason the
"Current phase" note above gives.

**Phase 4 has been closure-audited six times** (ADR-023 Amendments A1–A6), each pass finding real
integration/lifecycle defects in code that was already CI-green: eighteen, then two, then two, then
four, then three — and then the one A7 confirmed but did not fix (`docs/STATUS.md` §4 problem 44),
**fixed in A6 / ADR-025**.
**Phase 5 has now been closure-audited seven times** — A1 (ADR-024 Amendment A1):
six findings given, all six confirmed, plus a seventh found by stress-running one of the new
regressions; then A2 (Amendment A2), an independent verification *of A1*, which found five more,
confirmed all five, and found a sixth while fixing the fourth; then A3 (Amendment A3), a verification
*of A2*, which found three more and confirmed all three; then A4 (Amendment A4), a verification *of
A3*, which found four and then two more while building their regressions; then A5 (Amendment A5), a
verification *of A4*, which found three more, plus a crash and a generalisation of A4's own fix while
sweeping for adjacent instances of them; then A6 (Amendment A6), a verification *of A5*, which
confirmed every A5 finding and then found two A5's sweep could not reach, because neither is a
*continuation* resuming; then A7 (Amendment A7), a verification *of A6*, which accepted all of A6 and
then found that the generation A6 was so careful to attribute had itself been read from **live state
one layer above**, plus the loss-ledger consequence of fixing it, plus a third instance in Phase 4 it
deliberately left open. Read all of that as the standing lesson it is — on this codebase, "CI-green" and "correct" are different claims, and the gap
between them has consistently been in session lifetime, cancellation ownership, ordering across
suspensions and platform I/O contracts rather than in the wire format or the pure domain layer.
Nothing here is "final"; assume another audit would find something.

Phase 0 (hardware feasibility) is complete; do **not** repeat it. Phases 1a, 1b, 2a, 2b, 3, 4 and 5
are all implementation-complete and green on both platforms. **The overall "2 Intercom" milestone is
not complete** — its hardware gates (TEST_PLAN A-01, A-02, A-04, A-09 and V-01…V-11) have not run.

**Phase 5** (ADR-004, ADR-024, `docs/STATUS.md` §2aa and the audits in §2ab–§2ah) turned the Phase 1a clock
layer and the Phase 3 player into synchronised playback:

- **Every distributed decision is a pure, mirrored, vector-pinned table** — `CommandOrderGate`, `ScheduledCommand`, `PlaybackTimeline`, `DriftController`, `SharedQueue`, `SessionClock`. The coordinators are wiring and lifetime, never policy. That is ADR-019's direct lesson (rule 18 above).
- **One clock estimator, extended not duplicated.** `ClockSync` gained `rtt_p95` and a bounded window; `SessionClockTracker` owns offset, RTT history and readiness per session. Readiness is *not* "we have a number": an unconfirmed 30 ms step means no new command is scheduled, while playback already in flight keeps its last accepted offset.
- **The follower→leader intent is `command_seq: 0`** — the same message type, no new type (ADR-024 §3). An authoritative `command_seq` arriving at the leader is a role violation, which is what makes "a follower cannot fabricate one" checked rather than assumed.
- **Five specification gaps were found and resolved in ADR-024, not silently in code**: `RESUME` and `PLAYBACK_STATE` had no payload; the intent hop had no message; §9's 2 000-item queue cap does not fit the 256 KiB frame cap (**the cap moved to 1 000; the frame limit did not**); and §9 put `status` on the wire in the same paragraph that called it untrusted (**removed**).
- **Eight shared vector sets**, each an independent third transcription: `session-clock/`, `ordering/`, `drift/`, `queue/`, `playback-messages/`, `queue-messages/`, the audits' `phase5-gates/`, and Phase 6 `coexistence/`.
- **The Android scheduled-start path runs on the real emulator** — pre-roll, a start at a monotonic deadline, and ADR-004's nudge reaching the real `setPlaybackParameters` and returning to exactly 1.0 (measured sleeper wake error 1.4–3.1 ms). **The iOS half has not run on a simulator**, and `AVAudioUnitVarispeed` has never changed a real rate.
- **Closure audit A1 (ADR-024 Amendment A1) added four invariants worth knowing before touching this phase.** (1) **One ordered path per direction**: allocating a `command_seq`/`queue_revision` and handing the frame to the transport happen in *one* critical section — with **no `await` between them** on iOS, because an `await` there is an actor re-entrancy point — and one consumer drains each direction. A transport write lock orders bytes, not decisions. (2) **The post-transport handoff is lossless**: `Phase5FrameQueue` never evicts; only `POSITION_REPORT`/`PLAYBACK_STATE`/`QUEUE_SNAPSHOT` may supersede their *own* older sibling, and anything else is refused, counted and halts incremental application until authoritative state arrives. (3) **Received is not applied**: `lastReceivedSeq` feeds `CommandOrderGate`, `lastAppliedSeq` moves only when a command takes effect, and a command accepted against an untrusted clock is held in order rather than losing its sequence number. (4) **Ownership is re-proved after every suspension that precedes an externally visible effect** — a superseded correction has *zero* effects, not merely no player call. `Phase5Ingress`, `PendingCommandGate` and `PendingPlayGate` are the pure tables for the first three, pinned by `protocol/vectors/phase5-gates/`.
- **Closure audit A2 (ADR-024 Amendment A2) added one invariant that subsumes several of A1's, and it is the one to hold in mind.** **Being on the outbound queue is not being on the wire, and being on the wire is not the same session's wire.** Concretely: (1) `enqueueOutbound` *answers* whether the frame was accepted, and a refused authoritative frame commits nothing and ends Phase 5 authority for that generation; (2) `command_seq` and `queue_revision` commit at **admission**, `lastAppliedSeq` and the local audible effect only at **send success**, and the commit hook runs on the one outbound consumer so commits are in send order; (3) every outbound frame carries its **authorising generation**, checked both by that consumer *and* by `PlaybackRelay.send`, which takes it as an argument — the coordinator check alone leaves a window the relay closes; (4) `send`'s `Boolean` is consumed, and `outboundSentCount` means the write returned **true**; (5) **nothing overtakes held authoritative work** — the clock-unready buffer holds commands, `QUEUE_SNAPSHOT` and `PLAYBACK_STATE` in arrival order and replays them in it, and §5 rule 3's revision check moves to replay time with them; (6) a correction's `PLAYBACK_STATE` carries the correction's own generation and epoch to the enqueue (`emitPlaybackStateIfOwned`), never a freshly-read live one — that snapshot was later removed outright, because since ADR-004 Amendment A1 a leader never corrects (ADR-024 Amendment A16). `OutboundCommitGate` and `AuthoritativeHoldGate` are the pure tables, pinned by the same `protocol/vectors/phase5-gates/`.
- **Closure audit A3 (ADR-024 Amendment A3) added the lifetime half of A2's invariant, and it is the one that bites hardest.** **A local effect that has been *authorised* is not a local effect that may still *happen* — the session that authorised it can end while it waits.** Concretely: (1) `applyChain` and `scheduledChain` are **session-owned**; a boundary *retires* every node of both, oldest first (one `SupervisorJob` on Android, an explicit live-node registry on iOS, where an unstructured `Task` has no parent), and clearing both tails is what makes Session B never wait for Session A; (2) **cancellation is defence one, never the correctness boundary** — `ExoPlayer.prepare` and every `withCheckedContinuation`-bridged `AVAudioEngine` callback ignore cancellation, so a cancelled node still returns and carries on, and the *generation* each node captured is what stops it; (3) **every apply path proves its authorising generation before its first read of live state**, and proves it for itself rather than trusting its caller — `applyTransport`, `applySeek` and `applyStep` had no proof at all, so a retired command re-anchored the new session's timeline, stepped its queue, and (via `applyStep`'s `selected == null` branch calling `epoch.begin()`) **retired the new session's playback epoch so its armed start never fired**; (4) a retired scheduled action writes **nothing**, diagnostics included — the ownership proof moved ahead of the schedule-error measurement, because "diagnostics only" is not an exemption; (5) a frame **sent** under Session A whose local effect has not yet happened at the boundary is **abandoned**, never replayed into Session B — the deliberate opposite of A2's within-session rule, and ADR-024 A3 §E says why. A3 adds **no vector table**: coroutine and `Task` lifetime is not a distributed decision.
- **Closure audit A6 (ADR-024 Amendment A6) is the same rule applied to what is *not* a continuation, and it is the shortest one to hold: something that outlives a session must not carry that session's verdict into the next one.** `Phase5FrameQueue` deliberately survives an authentication boundary — that is correct and unchanged — but its loss accounting was two cumulative `Int`s the consumer **diffed**, and a difference carries no generation. A frame refused under Session A and observed after Session B activated therefore told Session B *it* had lost a frame, and a follower answers a loss by latching `playbackDesynchronized`/`queueDesynchronized`, which gate whether incremental authoritative commands are applied at all — so **Session B was halted because Session A dropped something**, on both platforms. Every loss now carries the generation of the **frame that caused it** (`generationOf`), the consumer **drains** an ordered `IngressLoss` ledger rather than diffing a total, and a record whose generation has ended becomes `inboundRetiredLossCount` — surfaced, never discarded. Two things this must not do: infer the generation from `currentAuthGeneration` at observation time (that inference *is* the defect) or from the next dequeued frame; and weaken A1 Finding C — within one generation a loss is still observed **before** the frame behind it is dispatched. A boundary-time baseline reset was **considered and rejected**: `offer` runs on the read loop, which may still be producing old-generation frames when the baseline is taken, so correctness would rest on a timing assumption. Second finding: **the unfenced `restoreRate()` exemption covers the player call and nothing after it.** iOS `failClosedOutbound` awaited it and *then* wrote seven diagnostics fields, so a boundary landing in `setRate` put `.transportFailed` and `outboundAuthorityLost` on a session whose transport was fine; every write now precedes the suspension and nothing follows it, `diagnostics.playbackRate` included. Android is **structurally safe** there — all three `restoreRate` callers launch it rather than awaiting it — and is mirrored anyway so a future `await` cannot silently reopen the window. The ledger is capped at 8 generation buckets and eviction **folds** rather than drops. A6 adds **no vector table**, for A3's reason.
- **Closure audit A5 (ADR-024 Amendment A5) is A4's rule applied to everything that is *not* the player, and it is the one to reach for first.** A4 asks whether an operation may still run its next **player effect**; A5 asks whether it may still **mutate coordinator state at all**. **A local mutation that has been authorised is not a local mutation that may still happen** — and unlike a player call, nothing downstream refuses it. Three sites suspended and then wrote with no post-suspension proof of any kind: `admitAuthoritativeCommand` (after `estimate()`, writing `lastReceivedSeq`/`lastAppliedSeq`/`deferredEvents` — a dead session's `command_seq` 50 became the live session's ordering floor, so `CommandOrderGate` then correctly refused the live session's own `command_seq` 1 as stale, permanently); `tickOnce` in **three** more windows between A4's two proofs (`estimate()` → `clockUnready`; `playerState()` → the `POSITION_REPORT` enqueue, whose `owns` proof sat *after* it; `isRouteTransitioning()` → `driftState` and six diagnostics from a dead session's samples); and `onPeerPositionReport`, which carried **no generation to prove** — so a stale report wrote FR-023's figure computed against a track the live session is not playing. Sweeping for the same shape found `drainDeferredEvents` calling `removeFirst()` on a buffer a boundary had already emptied (a **crash**, not a divergence) and `playRequestFence.begin()` after a suspension cancelling the live session's retained Play. Fourth finding: A4's `ownsNow` generalises to **`stillCurrentNow`**, because A5's work legitimately has no playback epoch — an admission decides ordering before any track is chosen — and requiring one would refuse valid work. The pattern is now `await stillCurrent` **then** `stillCurrentNow` **then**, with no `await` between, the mutation; the two have different jobs and neither is redundant. When the epoch does exist the pair is `owns`/`ownsNow`, and a retained epoch is **proved, never re-read** — re-reading answers a different question about a different track. **Android is structurally safe on all three and is deliberately not mirrored**: `estimate()`, `playerState` and `routeTransitioning` are synchronous there, so the suspensions do not exist — a stronger reason than A4's dispatcher accident, and reintroducing one would take a visible port-interface change. A5 adds **no vector table**, for A3's reason.
- **Closure audit A4 (ADR-024 Amendment A4) is A3's rule applied one level deeper, and it changed a *port shape* rather than adding a guard.** A3 asks whether an operation may run at all; A4 asks whether it may still run **its next effect** now that it has suspended. **Authorised to start is not authorised to continue.** Three compounds ran two externally visible effects behind one ownership proof — `applyTransport`'s `pause`→`seek` and `seek`→`start`, `MusicCoordinator.syncPrepare`'s `load`→`seek`, and `syncStop`'s `stop`→clear-the-local-queue — and two of the three were *below* `SyncPlayerPort`, where no coordinator proof could ever reach. So: **every `SyncPlayerPort` method is now exactly one externally visible effect** (`prepare` split into `select`/`load`/`seek`, `stop` into `stop`/`clearSelection`), a scheduled action is a `[PlayerStep]` value rather than a closure that could hide a second `await`, and `runOwnedSteps` re-proves ownership before **every** step. iOS additionally needed a *synchronous* proof (`ownsNow` over a mirrored `liveGeneration`) because its `owns` must `await` the session actor and that `await` is itself a re-entrancy point — Android's is a plain property and never had the window. What is deliberately **not** closed: an indivisible platform effect already dispatched under Session A may complete after it ends (a player exposes no rollback); what is closed is the *next* effect. Two more findings came out of building the regressions, both A3 Finding C's shape one function further along: `tickOnce` read live state after `drainDeferredEvents` and counted a tick a retired session had begun. **Android was not observably defective** — `withContext(Dispatchers.Main.immediate)` from the main thread never suspends, now *measured* on the emulator rather than assumed — but that is an accident of the composition root's dispatcher, so the shape is mirrored anyway. A4 adds **no vector table**, for A3's reason.
- **Nothing ran on a phone, and no audio reached a speaker or a Bluetooth endpoint.** The local two-peer integration measures 47 µs of *mapped session start error* in one process over loopback. **No alignment figure exists**, and the <100 ms product target and <50 ms stretch target must not be described as approached. TEST_PLAN §5.2's S-01…S-12 are what will change that.

**Phase 1b** gave the secure control channel: TLS 1.3 with mutual authentication,
`identity_spki_sha256` pinning, first-meeting SAS pairing and persisted trust, on top of the
Phase 1a discovery/framing/clock-sync layer. The security-state integration bug found after that —
`Connected` being read as implicit pairing success, which let an unknown peer reach `CONNECTED`
before the six digits were shown — is fixed and pinned by shared vectors on both platforms
(rule 15 above, ADR-019, `docs/STATUS.md` §2g).

Both of ADR-007 Amendment A1's open risks are closed with measurements — see
`docs/test-results/phase1b-security-spike-20260827.md`, ADR-017 and ADR-018. **Do not re-open or
re-litigate those two decisions without new measurements.**

**Phase 2a** built the voice plane on top of that channel (ADR-020,
`docs/test-results/phase2a-webrtc-spike-20260828.md`, `docs/STATUS.md` §2i):

- WebRTC pinned **exactly** — `io.github.webrtc-sdk:android:144.7559.14` and `stasel/WebRTC` `exact: "152.0.0"`. Both BSD-3-Clause, Apple's XCFramework SHA-256 verified independently, both binaries read for telemetry (none: no upload endpoint anywhere). **Never widen these to a version range** — a WebRTC minor bump changes a media stack. The Apple pin was `151.0.0` until upstream **deleted that release** and CI 404ed on the binary (ADR-020 Amendment A1, STATUS §4 problem 27): a checksum protects integrity, not availability, so **expect to re-pin this again** and re-verify the macOS slice when you do — losing it would silently take the real media test with it.
- PROTOCOL §7 is now a full specification: `VOICE_OFFER`/`VOICE_ANSWER`/`VOICE_ICE`/`VOICE_STATE`, exact schemas, bounds, and the authentication gate. There is deliberately **no `VOICE_END`** — `VOICE_STATE { state: "closed" }` is the teardown signal.
- **`VOICE_*` is absent from the pre-authentication frame allowlist**, which is the whole of its access control (rule 15's corollary). Adding a voice type to that list is a security change, and a test fails if anyone does.
- The **ADR-010 leader is always the WebRTC offerer**, never the TCP initiator. A follower sends intent; the offerer's response to intent is idempotent, so two simultaneous Start Voice presses produce one negotiation.
- **Host candidates only.** The ICE server list is empty and `VoiceEngineConfig` has *no field* that could carry a STUN or TURN server. Adding one would take a protocol and ADR change, which is the point.
- `VoiceEngine.stop()` and `release()` are **two separate calls**: a control-link blip drops the peer connection but must never close the capture device, because reopening it renegotiates the Bluetooth profile (ARCHITECTURE §6.2/§6.3) and because Android forbids reopening a microphone from the background (§6.4).
- Every decision lives in the pure, mirrored `VoiceNegotiation` table, pinned by `protocol/vectors/voice-fsm/` — not in `VoiceController`. That is the direct lesson of ADR-019 and of STATUS §4 problem 20.

**Real WebRTC media is proven on this machine** — two real engines, host-only candidates, DTLS
connected, `audio/opus` at 48 kHz, deterministic over five runs. It works under `swift test` because
the Apple WebRTC XCFramework carries a macOS slice.

**What is *not* done is anything on a real phone, and no audio has been captured or played
anywhere.** In particular: the Android WebRTC media path has **no test of any kind**
(`PeerConnectionFactory.initialize` needs an Android `Context`); neither `AndroidVoiceAudioSession`
nor `IosVoiceAudioSession` has ever executed on a device, only their pure route mappers are tested;
`RideForegroundService` has never started; every `assumed` value in the two route mappers is a
reasoned guess about unmeasured hardware; and **no latency figure exists**, so the <200 ms target
must not be described as approached, let alone met. The Phase 1b device gate is also still open, and
the Android half of the exporter-equality result was measured against Conscrypt on a laptop rather
than the phone's own TLS stack.

**Phase 2b** turned that transport into an intercom (ADR-021, `docs/STATUS.md` §2m):

- **The transmission gate never touches the capture device** (rule 17 above). PTT, VOX and mute gate the outbound WebRTC audio track; the device opens once, foreground-visible, and stays open for the ride segment. `IntercomTransmission` is the pure mirrored table that decides it, and its action vocabulary has **no** capture case — that absence is the enforcement. `VoiceControllerIntercomTest[s]` counts 50 presses against 1 open and 0 closes; TEST_PLAN **A-10** is the same assertion with a real helmet unit and is **pending**.
- **Full duplex stays primary.** `gate: none` (Modes A and D) is the no-gate policy; PTT and VOX are fallbacks over the *same* live capture path and the *same* WebRTC session.
- **VOX's gate is implemented; its level source is not.** Neither pinned WebRTC distribution exposes a fast per-frame input level, and ADR-021 §6 declines to hand-write a detector to fill the gap. Selecting Mode B today means the gate cannot open, `voxLevelSourceAvailable` is `false`, and the UI says so: **PENDING REAL AUDIO INPUT / LATER HARDENING**.
- **The default is Mode C by architecture, not by measurement.** `docs/PHASE0_RESULTS.md` is still empty, so nothing selected it but ARCHITECTURE §6.3 and ADR-008 §4. Do not present it as validated.
- **`AUDIO_STATE` is implemented, with no wire change**: bounds, the monotonic `revision` on both sides, and the same pre-authentication absence that gates `VOICE_*`. PROTOCOL §4.4's "`intercom_mode` mirrors `VOICE_STATE.mode`" was a contradiction (four values against three) and ADR-021 §3 resolves it — `intercom_mode` is a **superset**, because it describes local audio state rather than a live session.
- **Every `AVAudioSession`/`AudioManager` decision is now in `AudioSessionLifecycle`**, a pure mirrored reducer: `stable -> transitioning -> stable` with a **measured** duration, settled by the platform's own callback and never by a sleep; `shouldResume` read rather than assumed; and a strict generation guard so a callback from before a media-services reset is inert.
- ARCHITECTURE §6.4's readiness sequence is `RideStartPolicy`, pure and mirrored, and its 2^7 cross-product asserts that **no** decision ever opens capture from the background.

**Nothing in Phase 2b ran on a phone, and no audio has been captured or played anywhere.** The
Android WebRTC media path still has **no test of any kind**; `AndroidVoiceAudioSession`,
`IosVoiceAudioSession` and `RideForegroundService` have still never executed on a device; every
`assumed` value in the two route mappers is still a reasoned guess about unmeasured hardware; and
**no latency figure exists.** The setup timings this phase adds (`VoiceSetupTimeline`) measure how
long the *app* took to bring voice up — mouth-to-ear latency (A-09/V-11) includes two Bluetooth hops
and **cannot** be inferred from them or from network RTT, so the <200 ms target must not be described
as approached, let alone met.

Read `docs/STATUS.md` §4 and §7 for exactly what is verified versus pending and for the exact next
task, and `docs/TEST_PLAN.md` §3.1a / §3.1b / §5.1 / §6.1 for the line drawn item by item.
