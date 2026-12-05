# ADR-007 — Control plane on TCP + TLS 1.3, not a WebRTC DataChannel

**Status:** Accepted · 26 Aug 2026

## Context

WebRTC is already required for voice ([ADR-003](ADR-003-webrtc-voice-transport.md)) and offers
reliable ordered DataChannels (SCTP over DTLS). Reusing them for control messages and file
transfer would mean one transport and one security context.

The blocking fact: **WebRTC cannot bootstrap itself.** Establishing a `PeerConnection` requires
exchanging SDP offers/answers and ICE candidates over some channel that already works. That
signalling channel must exist before WebRTC does, and with no server it has to be a direct
socket between the phones.

So the socket is not optional. The real question is whether to build a *second* messaging system
on top of WebRTC once the first one already exists.

## Decision

One **TCP + TLS 1.3** connection is the control plane. It carries pairing, capabilities, clock
sync, WebRTC signalling, playback commands, queue replication, manifests and transfer
negotiation. WebRTC is scoped to voice media only.

File bodies use a **second TLS connection** to the same peer, so a 40 MB transfer cannot
head-of-line-block a `PAUSE` command. Authorised by a single-use `bulk_token` from
`TRANSFER_OFFER`.

Security: TLS 1.3 with self-signed per-device certificates, **`identity_spki_sha256` pinning**
after first pairing ([ADR-012](ADR-012-spki-peer-identity.md)), and a six-digit verification code
derived from the **TLS exporter secret** so the code is bound to that specific handshake and both
certificates ([PROTOCOL §4.5](../PROTOCOL.md#45-pairing--first-meeting-only)).

## Consequences

- Phase 1 delivers a working, testable, secure session with **no WebRTC dependency at all**. The largest dependency in the project is deferred to Phase 2, and Phase 1 can be verified on two phones without it.
- FR-025 graceful degradation is structural: music sync, queue, catalogue and transfer live on a plane that does not care whether voice works, and vice versa.
- TCP's reliability and ordering are exactly right for commands. `command_seq` handles application-level ordering on top.
- Clock sync over TCP is subject to Nagle and retransmit delay. Mitigated by `TCP_NODELAY` and by minimum-RTT sample selection (ARCHITECTURE §7.1), which discards distorted samples by design. **To measure in Phase 1:** if TCP jitter proves to floor the offset estimate above ~5 ms, add a small unreliable UDP path for `PING`/`PONG` only. Deliberately not built pre-emptively.
- Cost: TLS certificate generation must be implemented on both platforms. Android has `KeyPairGenerator` + Keystore; iOS has `SecKey` but **no certificate-building API**, so a small hand-written DER X.509 encoder is needed. This is the highest-risk item in Phase 1b. There is **no validated fallback** — see Amendment A1 below.
- Cost: two transports to maintain instead of one. Accepted, because one of them was unavoidable.
- Cost: the six-digit SAS depends on a TLS keying-material **exporter** being reachable from public API on both platforms. That is not confirmed on either side, and it is tracked as a second high-severity Phase 1b spike alongside certificate generation. Amendment A1 governs the response if it is absent.

## Alternatives considered

| Option | Rejected because |
|---|---|
| Everything on WebRTC DataChannels | Does not remove the signalling socket, so it adds a second messaging system rather than replacing one. Also couples all control traffic to the health of the voice stack, defeating FR-025 |
| Plain TCP, no TLS | Violates NFR-06 and §11 |
| Hand-rolled X25519 + AES-GCM handshake over plain TCP | Both platforms have the primitives (CryptoKit, Keystore), but the *handshake protocol* would be invented — precisely what the brief forbids |
| QUIC | Attractive (streams solve head-of-line blocking natively) but no first-party server-capable API on Android; would add a large dependency |
| One TLS connection for control *and* bulk | A large transfer would delay `PAUSE` by seconds. Two connections cost almost nothing |

---

## Amendment A1 — 26 August 2026 — secure transport contingency

**Status of the ADR: still Accepted.** The decision is unchanged: TCP + TLS 1.3, self-signed
per-device certificates, `identity_spki_sha256` pinning, and a SAS bound to the TLS exporter. What
changes is the contingency language, because the original text claimed a fallback that had not
been validated.

**What the original said.** "Fallback is TLS-PSK derived from the pairing secret, which Network
framework supports directly."

**Why that is withdrawn.** It reads as a decided, available Plan B and it is not one:

- The claim was only ever checked against the *iOS* side. Whether Android's **public** APIs can act as a TLS 1.3 PSK endpoint — both offering and accepting an externally supplied PSK, with a matching cipher suite and identity hint, without reaching into Conscrypt internals — was never verified. An unverified half of a cross-platform fallback is not a fallback.
- TLS-PSK also removes the thing the current design is built on. The pin becomes a shared secret rather than a per-device public key, so `identity_spki_sha256` (ADR-012) has nothing to pin, certificate re-issuance semantics become moot, and the SAS's channel binding changes character. That is a different security architecture, not a drop-in substitute — and it deserves a design review, not a footnote.
- Naming it as ready created a real hazard: under Phase 1b schedule pressure, "the ADR says we can fall back to PSK" is exactly the sentence that ships an unreviewed security change.

**The corrected contingency.** If self-signed X.509 identity generation proves infeasible or
unstable on either platform — or if the TLS keying-material exporter the SAS depends on turns out
to be unreachable from public API — then **stop and run a focused cross-platform secure-transport
design review.** Produce a written comparison, update or supersede this ADR, and only then
implement.

Explicitly **not** permitted as a response, at any point, under any schedule pressure:

- plain TCP without TLS, in any build that is not a debug build (NFR-06);
- private, hidden or reflection-reached platform APIs;
- a TLS version or cipher profile that undermines the requirements;
- any invented or hand-rolled cryptographic handshake — the brief forbids custom crypto, and this is the exact temptation it forbids.

**Status of an alternate secure transport: *contingency unresolved, pending implementation
spike.*** Not "TLS-PSK is available". Nothing is claimed about a substitute until someone has run
code on both platforms.

**Phase 1b priority.** Two spikes, both high severity, both to be run early and before the rest of
Phase 1b depends on their outcome:

1. **Certificate generation** — self-signed X.509 from a Keystore/Keychain keypair on both platforms; TLS 1.3 handshake completing between an Android and an iOS device; SPKI hash computed identically on both sides.
2. **Exporter availability** — a TLS keying-material exporter reachable from public API on both platforms, producing identical output for the same handshake, matching the construction in [PROTOCOL §4.5.1](../PROTOCOL.md#451-the-six-digit-sas--exact-construction).

Either failing triggers the review above. Neither failing quietly lowers the security bar.

---

## Amendment A2 — 25 September 2026 — the `HELLO` exchange has a deadline

**Decision.** From the end of the TLS handshake, a candidate connection has **6 s** to complete
`HELLO`/`HELLO_ACK`, on both roles and both platforms. It is closed otherwise. That is PROTOCOL
§1's keepalive silence rule, applied to the one stretch of a connection's life before the keepalive
exists. It bounds `HELLO` only. The PROTOCOL §4.5 pairing wait that follows stays deliberately
unbounded, and so does the duplicate-connection grace period.

**Why.** TLS was bounded (5 s `soTimeout` on Android, `waitUntilReady` on iOS). After it, a read
blocked with no timeout, and the keepalive starts only after promotion. So a peer that finished
TLS and then went silent parked the read until TCP keepalive gave up, which on Android defaults to
two hours. That peer could be Wi-Fi lost without a FIN, a frozen app, or any LAN host holding the
listener. On the initiator side this parked `ReconnectController`'s attempt, whose 120 s budget
counts only its backoff delays, so a session could stay in RECONNECTING indefinitely.

**Mechanism.** A watchdog closes the socket, because a blocking socket read ignores coroutine or
`Task` cancellation and closing the socket is what unblocks it. The watchdog is cancelled and
joined on every path, including a cancelled caller on Android, before the candidate can be
resolved or promoted. That ordering is why the watchdog can never close a promoted socket. A
handshake success that raced the deadline counts as a closed connection, so a socket the watchdog
already closed is never promoted.

**Consequences.** No wire change, no vector, no state-machine change: the FSM already handles a
failed connection attempt. PROTOCOL §1 records the value. STATUS §4 problem 103 holds the
reproduction, and the regressions are `HelloExchangeDeadlineTest` / `HelloExchangeDeadlineTests`.

## Amendment A3 — 23 October 2026 — a stalled write cannot hold off the keepalive's loss decision

**Decision.** PROTOCOL §1's keepalive (a `PING` every 2 s, the link lost after 6 s without a `PONG`)
is unchanged. What changes is how Android applies it, so that the 6 s bound holds while a write on
the same connection is stalled. Three rules, each needed:

1. **A keepalive `PING`'s timeout bounds the whole round trip**: waiting for the connection's write
   lock, the write, and the `PONG`. The write used to run outside it.
2. **The loss decision never waits for a `PING`.** The keepalive loop reads only the time of the
   last `PONG`, every 2 s. Each `PING` runs beside it, at most one at a time.
3. **A network-loss retirement is abortive.** It shuts down the TCP send direction, then closes. Every
   other ending is unchanged and still graceful: a duplicate-connection loser still gets `BYE`, then
   `close_notify`, then FIN (PROTOCOL §4.2), and a `BYE` or user end still closes normally.

   *Integration note (3 December 2026, `security/integration-main`): on Android, rule 3's "every other
   ending is unchanged and still graceful" no longer holds. The security remediation, developed in parallel,
   made `ControlSocket.close()` itself shut the TCP send direction down first, on every ending, so that
   revocation and End Session never wait on a peer that stopped reading (ADR-012 Amendment A6, ADR-031).
   Android therefore sends no `close_notify` on any ending, and `abort()` is now equivalent to `close()`; it
   is kept as the network-loss entry point this amendment names. iOS is unchanged and still closes
   gracefully. Rules 1 and 2 stand, merged with Amendment A5 as that amendment's integration note says.*

**Why.** A peer that goes silent mid-write — a `MANIFEST_PAGE` of up to 256 KiB when the Wi-Fi
drops — leaves one write blocked in the kernel. Measured on a real Conscrypt TLS 1.3 socket
(STATUS §4 problem 137, `BlockingWriteSemanticsTest`):

- A writer waiting for the write lock honours a coroutine timeout.
- A writer inside the blocking write does not. Cancellation is only a request, and `withContext`
  cannot return until the blocking call does. A `PING` that is itself the stalled write therefore
  never returns, so rule 1 alone is not enough and rule 2 is needed.
- `close()` does not release that writer either (none of 26 observations, on the JVM and the API 36
  emulator), and on Conscrypt's engine socket it often waits for it (18 of 26), because it first
  drains a `close_notify` through the same socket write lock. The loss was reported only after the
  close returned, so a stalled write could stop it from ever being reported.
- `shutdownOutput()` needs no write lock. The stalled write fails at once ("Broken pipe"), and a
  close waiting behind it returns.

Before this, the keepalive on Android wrote its `PING` behind the stalled write, outside its timeout.
The read loop answers a `PING` inline and was parked behind the same write. Nothing noticed the
silence until TCP itself gave up, which takes minutes.

**What a silent peer loses.** Nothing it could have received: without `close_notify` it sees a
truncated TLS stream, which both platforms' read loops already treat as a closed connection. The
framing is length-prefixed, so no partial frame can be taken for a whole one.

**Consequences.** No wire change, no vector, no state-machine change. iOS is not changed: its
`NWConnection.send` blocks no thread and holds no lock, and its `PING` timeout is armed independently
of the write's completion, so its keepalive is not exposed to this class (STATUS §4 problem 137).
The regressions are `WriteStallLivenessTest` (one case per rule, each failing with its rule reverted)
and `PingWaitersTest`.

## Amendment A4 — 29 November 2026 — the whole TLS handshake has a deadline, and handshakes are admitted under a bound

SEC-004 (STATUS §4 problem 144). The TCP+TLS decision is unchanged. What changes is how a listener
admits the TLS handshakes in front of it: Android ran each one inside `accept()`, serially, bounded
only by a 5 s timeout per read, so a host trickling one byte at a time held the listener forever;
iOS started them serially and kept an unbounded, never-cancelled backlog. Both listeners now
handshake concurrently under a bound (8 pending, 2 per remote address), with a 5 s deadline on the
whole handshake and a 5 s bound on waiting for an `accept()` caller, and `close()` drains them all.
Android's outbound dial gets the same whole-handshake deadline. Full decision:
[ADR-030 §1](ADR-030-unauthenticated-connection-admission.md). No wire change.

## Amendment A5 — 1 December 2026 — keepalive liveness is earned, and judging it never waits on a write (STATUS §4 problem 158)

PROTOCOL §1's keepalive declared a peer lost after 6 s of "silence", and both platforms read silence as
"no plausible `PONG`" — matched to nothing, so a peer could keep its session alive with unsolicited
`PONG`s while never reading. Android's keepalive also wrote its `PING` inside the loop that judges
liveness, so a stalled transport wedged the judgement. Now, by
[ADR-031 §3](ADR-031-local-termination-never-waits-on-the-peer.md): a `PONG` counts only if its echoed
`t1_mono_us` matches a `PING` this side sent on this connection within 6 s, once (`PingLedger`, pinned by
`protocol/vectors/keepalive/`); and one keepalive `PING` is in flight at a time, outside the loop that
judges. No wire change — the correlation uses the `t1` §6 already asks the responder to echo — and every
RideLink build already echoes it, so mixed builds interoperate.

*Integration note (3 December 2026, `security/integration-main`): this amendment and Amendment A3 were written
in parallel, and both hold on the integrated tree. Android's `ControlKeepalive` keeps this amendment's
`PingLedger` correlation and its single `PING` in flight, and takes Amendment A3's whole-round-trip timeout
from `PingWaiters`: the `PING` is issued and its waiter registered in one step under the ledger's lock
(`PingWaiters.register`), then the write and the wait run under one timeout (`awaitRegistered`), so a `PONG`
that arrives before the wait begins is not lost. A `PONG` whose write fails no longer retires its connection
on either platform (STATUS §4 problem 171, narrowing problem 123): answering a `PING` that arrives just before a
peer's `BYE` and close fails, and retiring the connection there pre-empted the buffered `BYE`, so a deliberate
end became a reconnect. The failure is caught and counted (`pongWriteFailures`), the read loop decides with
the reason it actually reads, and a connection whose writes fail while its reads stay silent is ended by this
amendment's keepalive verdict, which a failed write cannot hold off (≤ 8 s). Found on iOS first; the Android
half was reproduced deterministically and fixed in the integration acceptance review (5 December 2026).*
