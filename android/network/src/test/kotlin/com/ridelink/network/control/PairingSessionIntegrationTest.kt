package com.ridelink.network.control

import com.ridelink.core.security.InMemoryTrustedPeerStore
import com.ridelink.core.sessionfsm.SessionEvent
import com.ridelink.core.sessionfsm.SessionStatus
import com.ridelink.network.security.TestTlsSupport
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The Phase 1b security invariant, end to end over real TLS:
 *
 * > For an **unknown** peer there is no execution path that reaches `CONNECTED` before SAS
 * > confirmation on both sides and trust persistence.
 *
 * Two real [ControlSessionManager]s stand in for the two phones — real P-256 identities, a real
 * TLS 1.3 handshake, real mutual authentication, a real exporter-derived six-digit code — and each
 * one's [ControlEvent] stream drives a real [SessionGate] and a real
 * [com.ridelink.core.sessionfsm.SessionFsm], which is exactly the wiring `SessionCoordinator` has.
 *
 * The bug these exist to keep dead: `ControlEvent.Connected` used to be emitted the moment
 * duplicate resolution picked a survivor, and `SessionCoordinator` read it as implicit pairing
 * success. An unknown peer therefore reached `CONNECTED` *before* the six digits were even
 * displayed, and the SAS screen appeared over an already-connected session. See
 * `docs/STATUS.md` §4.
 *
 * Both peers dial each other in every test, which is the ordinary case (ARCHITECTURE §4.1: both
 * advertise and both browse) and also PROTOCOL §4.2's simultaneous-connect race — so every one of
 * these tests is additionally a duplicate-resolution test.
 */
class PairingSessionIntegrationTest {
    private val clock = AtomicLong(1_000_000L)
    private val monotonicNowUs: () -> Long = { clock.addAndGet(1_000) }

    // ---------------------------------------------------------------- unknown peer

    @Test
    fun `an unknown peer holds the session in PAIRING with one code and no Connected`() =
        twoPhones("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb") { a, b ->
            val promptA = a.awaitPairingPrompt()
            val promptB = b.awaitPairingPrompt()

            // Both screens show the same six digits — the whole point of the exporter binding.
            assertEquals(promptA.sas6, promptB.sas6, "a man-in-the-middle is what two different codes look like")
            assertEquals(6, promptA.sas6.length)
            assertTrue(promptA.sas6.all(Char::isDigit))

            // `pairingPrompt` (a StateFlow) and `events` (a zero-replay SharedFlow) are two
            // independent flows that production sets/emits from one after the other but with no
            // ordering guarantee about when each one's *observer* gets around to acting on it.
            // `awaitPairingPrompt` resuming only proves the prompt is visible — it says nothing
            // about whether this session's `events` collector has yet processed the
            // `PairingRequired` emission into `recorded`. Wait for that fact explicitly, on the
            // actual condition the count assertion below depends on, rather than assuming it from
            // an unrelated flow settling.
            a.awaitEvent { it is ControlEvent.PairingRequired }
            b.awaitEvent { it is ControlEvent.PairingRequired }

            // PROTOCOL §4.2: one prompt per device even though two connections were dialled.
            assertEquals(1, a.countOf { it is ControlEvent.PairingRequired }, "exactly one SAS prompt per device")
            assertEquals(1, b.countOf { it is ControlEvent.PairingRequired })

            assertNoConnected(a, b)
            assertEquals(SessionStatus.PAIRING, a.status)
            assertEquals(SessionStatus.PAIRING, b.status)
            assertNoTrust(a, b)
        }

    @Test
    fun `StartRide is refused while the session is still pairing`() =
        twoPhones("0000000000000001", "0000000000000002") { a, _ ->
            a.awaitPairingPrompt()
            assertFalse(a.apply(SessionEvent.StartRide), "a ride cannot start over an unauthenticated peer")
            assertEquals(SessionStatus.PAIRING, a.status)
        }

    @Test
    fun `this user confirming alone pairs nothing`() =
        twoPhones("1111111111111111", "2222222222222222") { a, b ->
            a.awaitPairingPrompt()
            b.awaitPairingPrompt()

            a.manager.confirmPairing(accepted = true)
            delay(FsmSession.SETTLE_MS)

            assertEquals(SessionStatus.PAIRING, a.status, "one screen's yes is not a pairing")
            assertEquals(SessionStatus.PAIRING, b.status)
            assertNoConnected(a, b)
            assertNoTrust(a, b)
            assertNotNull(a.manager.pairingPrompt.value, "the code stays up until the other user answers")
        }

    @Test
    fun `the peer confirming alone pairs nothing`() =
        twoPhones("3333333333333333", "4444444444444444") { a, b ->
            a.awaitPairingPrompt()
            b.awaitPairingPrompt()

            b.manager.confirmPairing(accepted = true)
            delay(FsmSession.SETTLE_MS)

            assertEquals(SessionStatus.PAIRING, a.status, "the remote user cannot pair on this user's behalf")
            assertEquals(SessionStatus.PAIRING, b.status)
            assertNoConnected(a, b)
            assertNoTrust(a, b)
        }

    @Test
    fun `both users confirming pairs once, clears the code and only then reaches CONNECTED`() =
        twoPhones("5555555555555555", "6666666666666666") { a, b, dials ->
            a.awaitPairingPrompt()
            b.awaitPairingPrompt()
            a.manager.confirmPairing(accepted = true)
            b.manager.confirmPairing(accepted = true)

            a.awaitStatus(SessionStatus.CONNECTED)
            b.awaitStatus(SessionStatus.CONNECTED)

            for (session in listOf(a, b)) {
                // The order is the invariant. PairingRequired, then the pin written, then — and
                // only then — a connection the FSM may treat as authenticated.
                assertEquals(
                    listOf("PairingRequired", "PairingSucceeded", "Connected"),
                    session.events.mapNotNull(::gateName),
                    "trust-gate event order",
                )
                assertEquals(
                    listOf(
                        SessionStatus.IDLE,
                        SessionStatus.DISCOVERING,
                        SessionStatus.PAIRING,
                        SessionStatus.CONNECTING,
                        SessionStatus.CONNECTED,
                    ),
                    session.visitedStatuses,
                    "PAIRING and CONNECTING are distinct states and neither is skipped",
                )
                assertNull(session.manager.pairingPrompt.value, "the six digits are dropped the moment pairing settles")
                assertEquals(0, session.manager.reconnectCount)
            }

            // Exactly one trusted-peer record per side, pinning the other's real SPKI.
            assertEquals(
                b.peer.identity.identity.identitySpkiSha256,
                assertNotNull(a.trustStore.byPeerId(b.peer.peerId)).identitySpkiSha256,
            )
            assertEquals(
                a.peer.identity.identity.identitySpkiSha256,
                assertNotNull(b.trustStore.byPeerId(a.peer.peerId)).identitySpkiSha256,
            )
            assertEquals(1, a.trustStore.all().size, "the losing candidate must not have written a pin of its own")
            assertEquals(1, b.trustStore.all().size)

            // The stored name comes only from PAIR_REQUEST (PROTOCOL §4.5), sanitised where it enters.
            // HELLO carries none since SEC-008 (ADR-012 Amendment A9) — and before that it was sent and
            // never read — so this pins that removing it took nothing a user can see. Only the
            // *initiator* of the surviving connection sends PAIR_REQUEST, so the acceptor stores the
            // initiator's name and the initiator, told no name, stores the acceptor's peer_id
            // (PairingExchange's fallback; pre-existing, unchanged, STATUS problem 165). A random
            // conn_tiebreak decides which phone initiates, so both outcomes are named exactly.
            val aStoredForB = assertNotNull(a.trustStore.byPeerId(b.peer.peerId)).displayName
            val bStoredForA = assertNotNull(b.trustStore.byPeerId(a.peer.peerId)).displayName
            assertTrue(
                (bStoredForA == "A" && aStoredForB == b.peer.peerId.value) ||
                    (aStoredForB == "B" && bStoredForA == a.peer.peerId.value),
                "exactly the acceptor learns a name, from PAIR_REQUEST: A stored '$aStoredForB', B stored '$bStoredForA'",
            )

            // PROTOCOL §4.5.1: the code was bound to one exporter, so pairing succeeding must
            // continue on that same socket rather than dial a fresh one.
            assertEquals(listOf(1, 1), dials(), "pairing must not open a second TLS connection")
        }

    /**
     * STATUS §4 problem 175. PROTOCOL §4.5 puts the initiator's `PAIR_REQUEST` ahead of its `PAIR_CONFIRM`, but
     * the prompt is on screen before `PAIR_REQUEST` is written (outside the lifetime's fence) and the user's
     * answer is written by another coroutine. A confirm fast enough to take the socket first made the acceptor
     * settle on `PAIR_CONFIRM` with no name — it stored the initiator's `peer_id` — and drop the late
     * `PAIR_REQUEST`. CI caught it once in the case above (`9e9438d`; locally 9 of 700 rounds).
     *
     * Deterministic: the initiator's `PAIR_REQUEST` is held at [LifecycleProbe.PAIR_REQUEST_WRITE] while both
     * users confirm, and released only once the acceptor has settled or [OVERTAKE_WINDOW_MS] has passed. Before
     * the fix the acceptor settles in that window, on `PAIR_CONFIRM` alone; now `PAIR_CONFIRM` waits for the
     * write. Pins, the six digits and the two-human gate are asserted unchanged either way.
     */
    @Test
    fun `a confirm faster than the initiator's PAIR_REQUEST waits for it, so the acceptor still learns the name`() {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hold: (LifecycleProbe) -> Unit = {
            if (it == LifecycleProbe.PAIR_REQUEST_WRITE) {
                reached.countDown()
                release.await(FsmSession.TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        }
        twoPhones("9191919191919191", "9292929292929292", beforeDial = { a, b ->
            a.manager.lifecycleProbe = hold
            b.manager.lifecycleProbe = hold
        }) { a, b, _ ->
            val promptA = a.awaitPairingPrompt()
            val promptB = b.awaitPairingPrompt()
            assertEquals(promptA.sas6, promptB.sas6, "one exporter, one code")
            assertTrue(reached.await(FsmSession.TIMEOUT_MS, TimeUnit.MILLISECONDS), "the initiator reached its PAIR_REQUEST write")

            a.manager.confirmPairing(accepted = true)
            b.manager.confirmPairing(accepted = true)
            withTimeoutOrNull(OVERTAKE_WINDOW_MS) {
                while (a.trustStore.all().isEmpty() && b.trustStore.all().isEmpty()) delay(POLL_MS)
            }
            release.countDown()

            a.awaitStatus(SessionStatus.CONNECTED)
            b.awaitStatus(SessionStatus.CONNECTED)
            for (session in listOf(a, b)) {
                assertEquals(listOf("PairingRequired", "PairingSucceeded", "Connected"), session.events.mapNotNull(::gateName))
            }
            assertEquals(
                b.peer.identity.identity.identitySpkiSha256,
                assertNotNull(a.trustStore.byPeerId(b.peer.peerId)).identitySpkiSha256,
                "A pins B's real SPKI",
            )
            assertEquals(
                a.peer.identity.identity.identitySpkiSha256,
                assertNotNull(b.trustStore.byPeerId(a.peer.peerId)).identitySpkiSha256,
                "B pins A's real SPKI",
            )
            val aStoredForB = assertNotNull(a.trustStore.byPeerId(b.peer.peerId)).displayName
            val bStoredForA = assertNotNull(b.trustStore.byPeerId(a.peer.peerId)).displayName
            assertTrue(
                (bStoredForA == "A" && aStoredForB == b.peer.peerId.value) ||
                    (aStoredForB == "B" && bStoredForA == a.peer.peerId.value),
                "the acceptor settled before the initiator's PAIR_REQUEST: A stored '$aStoredForB', B stored '$bStoredForA'",
            )
        }
    }

    // ---------------------------------------------------------------- refusal

    @Test
    fun `this user rejecting never connects and writes no pin`() =
        twoPhones("7777777777777777", "8888888888888888") { a, b ->
            a.awaitPairingPrompt()
            b.awaitPairingPrompt()

            a.manager.confirmPairing(accepted = false)

            a.awaitEvent { it is ControlEvent.PairingFailed }
            b.awaitEvent { it is ControlEvent.PairingFailed }

            assertPairingRefused(a, b, expectedCode = ERROR_CODE_PAIRING_REJECTED)
        }

    @Test
    fun `the peer rejecting never connects and writes no pin`() =
        twoPhones("9999999999999999", "aaaaaaaabbbbbbbb") { a, b ->
            a.awaitPairingPrompt()
            b.awaitPairingPrompt()

            b.manager.confirmPairing(accepted = false)

            a.awaitEvent { it is ControlEvent.PairingFailed }
            b.awaitEvent { it is ControlEvent.PairingFailed }

            assertPairingRefused(a, b, expectedCode = ERROR_CODE_PAIRING_REJECTED)
        }

    // ---------------------------------------------------------------- known peer

    @Test
    fun `a peer whose pin matches connects silently and fast`() =
        runBlocking {
            val (a, b) = TestSessions.pairedPeers("cccccccccccccccc", "dddddddddddddddd")
            withPhones(a, b) { sessionA, sessionB, _ ->
                sessionA.awaitStatus(SessionStatus.CONNECTED)
                sessionB.awaitStatus(SessionStatus.CONNECTED)

                for (session in listOf(sessionA, sessionB)) {
                    assertEquals(
                        listOf("PeerTrusted", "Connected"),
                        session.events.mapNotNull(::gateName),
                        "a known peer passes the trust gate on the pin alone",
                    )
                    assertNull(session.manager.pairingPrompt.value, "a known peer is never asked for a code")
                    assertEquals(0, session.countOf { it is ControlEvent.PairingRequired })
                }
            }
        }

    @Test
    fun `a certificate re-issued around the same key stays trusted and asks for no code`() =
        runBlocking {
            val (a, b) = TestSessions.pairedPeers("eeeeeeeeeeeeeeee", "ffffffffffffffff")
            // B's certificate is regenerated around B's existing key: new serial, new validity
            // window, new self-signature, same SPKI (ADR-012 / PROTOCOL §4.5.3).
            val reissuedB = TestPeer(b.peerId, TestTlsSupport.reissue(b.identity), b.trustedPeers, "B")
            withPhones(a, reissuedB) { sessionA, sessionB, _ ->
                sessionA.awaitStatus(SessionStatus.CONNECTED)
                sessionB.awaitStatus(SessionStatus.CONNECTED)
                assertEquals(0, sessionA.countOf { it is ControlEvent.PairingRequired }, "the pin is the key, not the certificate")
            }
        }

    @Test
    fun `forgetting a trusted peer makes the next connection ask for a code again`() =
        runBlocking {
            val (a, b) = TestSessions.pairedPeers("0123456789abcdef", "fedcba9876543210")
            a.trustedPeers.forget(b.peerId)
            b.trustedPeers.forget(a.peerId)
            withPhones(a, b) { sessionA, sessionB, _ ->
                sessionA.awaitPairingPrompt()
                sessionB.awaitPairingPrompt()
                assertNoConnected(sessionA, sessionB)
                assertEquals(SessionStatus.PAIRING, sessionA.status)
            }
        }

    // ---------------------------------------------------------------- pin mismatch

    @Test
    fun `a peer_id wearing a different key is refused and never connects`() =
        runBlocking {
            val (a, b) = TestSessions.pairedPeers("1234123412341234", "5678567856785678")
            // Same peer_id, different identity keypair — an unknown peer wearing a familiar name.
            val impostor = TestPeer(b.peerId, TestTlsSupport.freshIdentity(), InMemoryTrustedPeerStore(), "B")
            withPhones(a, impostor) { sessionA, _, _ ->
                sessionA.awaitEvent { it is ControlEvent.HandshakeRefused }

                val refusal = sessionA.events.filterIsInstance<ControlEvent.HandshakeRefused>().first()
                assertEquals(ERROR_CODE_PIN_MISMATCH, refusal.code)
                assertNull(sessionA.manager.pairingPrompt.value, "a pin mismatch is never resolved by re-pairing")
                assertEquals(0, sessionA.countOf { it is ControlEvent.PairingRequired })
                assertFalse(sessionA.hasReached(SessionStatus.CONNECTED))
                assertEquals(
                    b.identity.identity.identitySpkiSha256,
                    assertNotNull(sessionA.trustStore.byPeerId(b.peerId)).identitySpkiSha256,
                    "the stored pin must be untouched",
                )
            }
        }

    // ---------------------------------------------------------------- harness synchronization

    /**
     * The regression test for the *other* half of problem 28: `collectInto` must register as a
     * subscriber to `manager.events` (a zero-replay `SharedFlow`) before it returns, not merely
     * schedule that registration for later. If it only scheduled it, a fast real handshake could
     * complete and emit `PeerTrusted`/`Connected` while nothing was subscribed yet — and a
     * zero-replay flow does not hand a past emission to a subscriber that arrives afterward, so the
     * events would be lost forever, not just delayed.
     *
     * This is made deterministic, not probabilistic, by giving the collector its own scope on a
     * dispatcher this test controls by hand: the collector's `launch` still runs synchronously up
     * to its subscribe point (via `collectInto`'s `CoroutineStart.UNDISPATCHED`), but nothing else
     * about it executes until the test explicitly pumps the dispatcher — which it deliberately does
     * only *after* independently confirming, via the manager's own `diagnostics` StateFlow, that the
     * real handshake already reached `CONNECTED`. The manager itself runs on an ordinary live
     * `Dispatchers.IO` scope throughout, so the handshake is real, not simulated.
     */
    @Test
    fun `collectInto subscribes before returning, so a fast handshake cannot drop its events`() =
        runBlocking {
            val liveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val manualDispatcher = ManualDispatcher()
            val collectorScope = CoroutineScope(SupervisorJob() + manualDispatcher)
            try {
                val (a, b) = TestSessions.pairedPeers("2020202020202020", "4040404040404040")
                val peerA = a.manager(liveScope, monotonicNowUs)
                val peerB = b.manager(liveScope, monotonicNowUs)
                val sessionA = FsmSession(a, peerA)

                sessionA.collectInto(collectorScope)
                sessionA.apply(SessionEvent.StartDiscovery)
                sessionA.apply(SessionEvent.PeerSelected)

                val portA = peerA.startListening(a.local)
                val portB = peerB.startListening(b.local)
                peerA.connectTo("127.0.0.1", portB, a.local)
                peerB.connectTo("127.0.0.1", portA, b.local)

                // Confirmed independently of the collector under test: the real handshake finished
                // while `collectorScope`'s dispatcher was never once pumped.
                withTimeout(5_000) {
                    while (peerA.diagnostics.value.controlState != ControlState.CONNECTED) delay(10)
                }

                // Only now does the deliberately-deferred collector coroutine get to run.
                manualDispatcher.runAll()

                withTimeout(2_000) {
                    while (sessionA.status != SessionStatus.CONNECTED) delay(10)
                }
                assertEquals(
                    listOf("PeerTrusted", "Connected"),
                    sessionA.events.mapNotNull(::gateName),
                    "a handshake that finished before the collector's dispatcher was ever pumped must still be observed in full",
                )

                peerA.shutdown()
                peerB.shutdown()
            } finally {
                liveScope.cancel()
                collectorScope.cancel()
            }
        }

    /** A dispatcher that only ever runs what [runAll] explicitly drains — never on its own. */
    private class ManualDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(
            context: CoroutineContext,
            block: Runnable,
        ) {
            synchronized(tasks) { tasks.addLast(block) }
        }

        fun runAll() {
            while (true) {
                val next = synchronized(tasks) { if (tasks.isEmpty()) null else tasks.removeFirst() }
                next?.run() ?: break
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun assertNoConnected(vararg sessions: FsmSession) {
        for (session in sessions) {
            assertEquals(
                0,
                session.countOf { it is ControlEvent.Connected },
                "Connected before the trust gate passed: ${session.events}",
            )
            assertFalse(session.hasReached(SessionStatus.CONNECTED), "CONNECTED reached before pairing: ${session.visitedStatuses}")
            assertFalse(session.hasReached(SessionStatus.CONNECTING))
        }
    }

    private fun assertNoTrust(vararg sessions: FsmSession) {
        for (session in sessions) {
            assertTrue(session.trustStore.all().isEmpty(), "a pin was written without both confirmations")
        }
    }

    private fun assertPairingRefused(
        a: FsmSession,
        b: FsmSession,
        expectedCode: String,
    ) {
        for (session in listOf(a, b)) {
            val failure = session.events.filterIsInstance<ControlEvent.PairingFailed>().first()
            assertEquals(expectedCode, failure.code)
            assertNull(session.manager.pairingPrompt.value, "the six digits are dropped on failure too")
            assertFalse(session.hasReached(SessionStatus.CONNECTED))
            // PROTOCOL §4.5: back where PAIRING came from, and never onward.
            assertEquals(SessionStatus.DISCOVERING, session.status)
            assertEquals(0, session.manager.reconnectCount, "a refused pairing must not become a reconnect")
        }
        assertNoTrust(a, b)
    }

    /** `Connected`/`PeerTrusted`/`PairingRequired`/`PairingSucceeded` only — the trust-gate events. */
    private fun gateName(event: ControlEvent): String? =
        when (event) {
            is ControlEvent.Connected -> "Connected"
            is ControlEvent.PeerTrusted -> "PeerTrusted"
            is ControlEvent.PairingRequired -> "PairingRequired"
            is ControlEvent.PairingSucceeded -> "PairingSucceeded"
            else -> null
        }

    private fun twoPhones(
        aPeerId: String,
        bPeerId: String,
        beforeDial: (FsmSession, FsmSession) -> Unit = { _, _ -> },
        body: suspend (FsmSession, FsmSession, () -> List<Int>) -> Unit,
    ) = runBlocking {
        val a = TestSessions.unpairedPeer(aPeerId, "A")
        val b = TestSessions.unpairedPeer(bPeerId, "B")
        withPhones(a, b, beforeDial, body)
    }

    private fun twoPhones(
        aPeerId: String,
        bPeerId: String,
        body: suspend (FsmSession, FsmSession) -> Unit,
    ) = twoPhones(aPeerId, bPeerId, body = { a, b, _ -> body(a, b) })

    /**
     * Stands both phones up, walks each one's FSM as far as `PAIRING` exactly as
     * `SessionCoordinator.startDiscovery`/`maybeConnect` do, then has both dial each other at once.
     */
    private suspend fun withPhones(
        a: TestPeer,
        b: TestPeer,
        beforeDial: (FsmSession, FsmSession) -> Unit = { _, _ -> },
        body: suspend (FsmSession, FsmSession, () -> List<Int>) -> Unit,
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val channelA = CountingControlChannel(a.channel())
            val channelB = CountingControlChannel(b.channel())
            val sessionA = FsmSession(a, a.manager(scope, monotonicNowUs, channelA))
            val sessionB = FsmSession(b, b.manager(scope, monotonicNowUs, channelB))
            sessionA.collectInto(scope)
            sessionB.collectInto(scope)
            beforeDial(sessionA, sessionB)

            val portA = sessionA.manager.startListening(a.local)
            val portB = sessionB.manager.startListening(b.local)

            for (session in listOf(sessionA, sessionB)) {
                session.apply(SessionEvent.StartDiscovery)
                session.apply(SessionEvent.PeerSelected)
            }

            // `connectTo` launches into each manager's own scope and returns at once, so calling
            // both here is PROTOCOL §4.2's simultaneous-connect race, not a sequence.
            sessionA.manager.connectTo("127.0.0.1", portB, a.local)
            sessionB.manager.connectTo("127.0.0.1", portA, b.local)

            body(sessionA, sessionB) { listOf(channelA.dials, channelB.dials) }

            sessionA.manager.shutdown()
            sessionB.manager.shutdown()
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val POLL_MS = 10L

        /** How long a `PAIR_CONFIRM` that does not wait is given to overtake; with the fix it waits it out. */
        const val OVERTAKE_WINDOW_MS = 1_000L
    }
}
