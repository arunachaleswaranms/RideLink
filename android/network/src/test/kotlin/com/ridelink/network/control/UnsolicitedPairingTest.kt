package com.ridelink.network.control

import com.ridelink.core.sessionfsm.SessionEvent
import com.ridelink.core.sessionfsm.SessionStatus
import com.ridelink.network.control.HostileHosts.ATTACKER_HOST
import com.ridelink.network.control.HostileHosts.PEER_HOST
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SEC-002 (ADR-030 §2–§4): any host on the Wi-Fi that completed TLS and `HELLO` with an identity
 * the phone had never seen was promoted into the **one** session slot and offered the six digits.
 * Pairing had no deadline and the host could answer every `PING`, so it held that slot for as long
 * as it liked — and every connection from the real, trusted peer was refused
 * `session_already_active` behind it, mid-ride included. A reconnect attempt that dialled such a
 * host counted as a successful reconnect, and nothing limited how often it could ask.
 *
 * Every test here is a real TLS 1.3 session between real identities. The SUT is the rider; [peer]
 * is the pillion it trusts; the stranger is a genuine RideLink-speaking endpoint nobody trusts.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class UnsolicitedPairingTest {
    private val clock = AtomicLong(1_000_000L)
    private val monotonicNowUs: () -> Long = { clock.addAndGet(1_000) }

    private class Recorded(
        manager: ControlSessionManager,
        scope: CoroutineScope,
    ) {
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())

        init {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { manager.events.collect { events.add(it) } }
        }

        fun count(predicate: (ControlEvent) -> Boolean): Int = synchronized(events) { events.count(predicate) }
    }

    private suspend fun connectPeer(
        peer: TestPeer,
        port: Int,
    ): ControlSocket {
        val socket = peer.channel().connect(PEER_HOST, port)
        val outcome = ControlHandshake.performAsInitiator(socket, peer.peerId, SeqCounter(), monotonicNowUs, peer.local, peer.trustedPeers)
        assertIs<HandshakeOutcome.Success>(outcome, "the trusted peer's HELLO was refused")
        return socket
    }

    private suspend fun ControlSessionManager.awaitState(state: ControlState) =
        withTimeout(BOUND_MS) { diagnostics.first { it.controlState == state } }

    private suspend fun awaitSeen(
        seen: List<String>,
        boundMs: Long = BOUND_MS,
        predicate: (String) -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + boundMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (synchronized(seen) { seen.any(predicate) }) return true
            delay(POLL_MS)
        }
        return false
    }

    /**
     * Re-based by the Phase 3B security policy (ADR-030 Amendment A2): with a trusted peer stored, a
     * stranger reaches a pairing prompt only while the user has opened pairing mode — so that is the
     * window in which ADR-030 §3's preemption still has to hold, and it is what this now proves.
     */
    @Test
    fun `a stranger holding a pairing prompt cannot lock the trusted peer out`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val port = sut.startListening(sutPeer.local)
                assertTrue(sut.setPairingMode(open = true), "the user opens pairing mode to pair a new phone")

                val (squatter, outcome) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
                assertIs<HandshakeOutcome.Success>(outcome)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                val seen = Collections.synchronizedList(mutableListOf<String>())
                HostileHosts.answerPings(squatter, stranger, scope, seen, monotonicNowUs)

                val real =
                    runCatching { connectPeer(peer, port) }.getOrElse {
                        throw AssertionError("the trusted peer was refused while a stranger held a pairing prompt", it)
                    }
                sut.awaitState(ControlState.CONNECTED)
                assertEquals(peer.peerId.toString(), sut.diagnostics.value.remotePeerId)
                assertNull(sut.pairingPrompt.value, "the stranger's six digits stayed on screen")
                assertTrue(awaitSeen(seen) { it == HostileHosts.CLOSED }, "the stranger's connection was left open")
                assertFalse(sut.pairingModeOpen.value, "authenticating the trusted peer left pairing mode open")

                real.close()
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a stranger cannot start pairing while the authenticated peer is reconnecting`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val recorded = Recorded(sut, scope)
                val port = sut.startListening(sutPeer.local)

                connectPeer(peer, port).close() // a ride's link, then Wi-Fi drops it
                // RECONNECTING is reached only from a promoted connection's loss; CONNECTED in between
                // can be conflated away by the StateFlow, so it is not awaited on its own.
                sut.awaitState(ControlState.RECONNECTING)

                val (squatter, _) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
                val seen = Collections.synchronizedList(mutableListOf<String>())
                HostileHosts.answerPings(squatter, stranger, scope, seen, monotonicNowUs)
                assertTrue(awaitSeen(seen) { it == HostileHosts.CLOSED }, "the stranger was kept during a reconnect")
                assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "the stranger was not told why: $seen")
                assertEquals(0, recorded.count { it is ControlEvent.PairingRequired }, "a stranger was offered pairing mid-ride")
                assertNull(sut.pairingPrompt.value)

                connectPeer(peer, port) // the real reconnect still works
                sut.awaitState(ControlState.CONNECTED)
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `dialling a stranger is never a successful reconnect`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val recorded = Recorded(sut, scope)
                val port = sut.startListening(sutPeer.local)
                connectPeer(peer, port).close()
                sut.awaitState(ControlState.RECONNECTING)

                // The pillion's old address now answers as somebody else.
                val impostor = stranger.manager(scope, monotonicNowUs)
                val impostorPort = impostor.startListening(stranger.local)
                sut.beginReconnect(sutPeer.local, PEER_HOST, impostorPort)

                withTimeout(BOUND_MS) { while (sut.reconnectCount < 2) delay(POLL_MS) }
                assertEquals(0, recorded.count { it is ControlEvent.PairingRequired }, "a reconnect offered the six digits to a stranger")
                assertTrue(
                    sut.diagnostics.value.controlState != ControlState.CONNECTING,
                    "an unauthenticated connection was treated as the reconnected session",
                )
                impostor.shutdown()
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `pairing attempts beyond three a minute from one address are refused`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sutPeer = TestSessions.unpairedPeer("9999999999999999", "SUT")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val recorded = Recorded(sut, scope)
                val port = sut.startListening(sutPeer.local)

                repeat(ALLOWED_ATTEMPTS) { attempt ->
                    val (socket, outcome) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
                    assertIs<HandshakeOutcome.Success>(outcome)
                    withTimeout(BOUND_MS) { while (recorded.count { it is ControlEvent.PairingRequired } <= attempt) delay(POLL_MS) }
                    socket.close() // walks away mid-pairing; the slot frees
                    withTimeout(BOUND_MS) { while (sut.diagnostics.value.controlState == ControlState.CONNECTING) delay(POLL_MS) }
                }

                val (fourth, outcome) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
                assertIs<HandshakeOutcome.Success>(outcome)
                val first = withTimeout(BOUND_MS) { fourth.readFrame() }
                assertIs<FrameReadResult.Frame>(first)
                assertEquals("ERROR", first.envelope.type, "a fourth attempt inside a minute was offered pairing")
                assertEquals("\"pairing_rate_limited\"", first.envelope.payload["code"].toString())
                assertEquals(ALLOWED_ATTEMPTS, recorded.count { it is ControlEvent.PairingRequired })
                assertNull(sut.pairingPrompt.value)
                fourth.close()
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `a pairing nobody answers expires and frees the slot`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sutPeer = TestSessions.unpairedPeer("9999999999999999", "SUT")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs, pairingDeadlineMs = SHORT_PAIRING_DEADLINE_MS)
                val recorded = Recorded(sut, scope)
                val port = sut.startListening(sutPeer.local)

                val (squatter, _) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                val seen = Collections.synchronizedList(mutableListOf<String>())
                HostileHosts.answerPings(squatter, stranger, scope, seen, monotonicNowUs)

                assertTrue(awaitSeen(seen) { it == HostileHosts.CLOSED }, "an unanswered pairing held the slot past its deadline: $seen")
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it == null } }
                assertEquals(1, recorded.count { it is ControlEvent.PairingFailed })
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `an unauthenticated peer cannot keep its slot by flooding unproductive frames`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val sutPeer = TestSessions.unpairedPeer("9999999999999999", "SUT")
                val stranger = HostileHosts.stranger()
                val sut = sutPeer.manager(scope, monotonicNowUs)
                val port = sut.startListening(sutPeer.local)

                val (squatter, _) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                val seen = Collections.synchronizedList(mutableListOf<String>())
                HostileHosts.answerPings(squatter, stranger, scope, seen, monotonicNowUs)
                runCatching {
                    repeat(FLOOD_FRAMES) { i ->
                        squatter.writeRawBytes(
                            if (i % 2 ==
                                0
                            ) {
                                HostileHosts.malformedFrame()
                            } else {
                                HostileHosts.authenticatedOnlyFrame(stranger)
                            },
                        )
                    }
                }

                assertTrue(awaitSeen(seen) { it == HostileHosts.CLOSED }, "a flood of unproductive frames kept the slot: $seen")
                assertTrue(synchronized(seen) { seen.contains("ERROR:malformed_frame") }, "the flooder was not told why: $seen")
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it == null } }
                sut.shutdown()
            } finally {
                scope.cancel()
            }
        }

    /**
     * Phase 3B acceptance review. ADR-030 §3 lets a newcomer's `HELLO` run while the slot holds an
     * unconfirmed pairing, because its identity decides whether it may preempt that pairing. Before
     * that change such a connection was refused `session_already_active` before `HELLO` and raised
     * nothing; after it, a `HELLO` the handshake *refused* was surfaced as `HandshakeRefused` — a
     * security alert, and (through `SessionGate`) `PAIRING -> DISCOVERING` underneath two users who
     * were still comparing six digits. Their pairing then finished in a state machine that had
     * already left `PAIRING`, so the session never reached `CONNECTED`.
     *
     * Re-based by the Phase 3B security policy: A already trusts C, so meeting B now needs A's
     * explicit pairing mode (ADR-030 Amendment A2), and the intruder's refusal is reported as an
     * unsolicited one — which `SessionGate` maps to no transition — rather than not at all
     * (ADR-012 Amendment A3). What is asserted is unchanged: no security-alert event of the kind
     * that ends `PAIRING`, the FSM stays in `PAIRING`, the code stays on screen, the pairing completes.
     */
    private fun refusedHelloDuringAPairing(intrude: suspend (port: Int, knownPeerId: String) -> ControlSocket): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            // A trusts C, a phone it has ridden with before, and is now meeting B for the first time.
            val (a, c) = TestSessions.pairedPeers("5555555555555555", "3333333333333333")
            val b = TestSessions.unpairedPeer("6666666666666666", "B")
            val sessionA = FsmSession(a, a.manager(scope, monotonicNowUs))
            val sessionB = FsmSession(b, b.manager(scope, monotonicNowUs))
            try {
                sessionA.collectInto(scope)
                sessionB.collectInto(scope)
                val portA = sessionA.manager.startListening(a.local)
                sessionB.manager.startListening(b.local)
                for (session in listOf(sessionA, sessionB)) {
                    session.apply(SessionEvent.StartDiscovery)
                    session.apply(SessionEvent.PeerSelected)
                }
                assertTrue(sessionA.manager.setPairingMode(open = true), "A trusts C, so meeting B needs pairing mode")
                sessionB.manager.connectTo(PEER_HOST, portA, b.local)
                sessionA.awaitPairingPrompt()
                sessionB.awaitPairingPrompt()

                val intruder = intrude(portA, c.peerId.value)
                withTimeout(BOUND_MS) { while (intruder.readFrame() != FrameReadResult.ConnectionClosed) Unit }

                assertEquals(
                    0,
                    sessionA.countOf { it is ControlEvent.HandshakeRefused },
                    "a stranger put a security alert on screen in the middle of a pairing: ${sessionA.events}",
                )
                withTimeout(BOUND_MS) { while (sessionA.countOf { it is ControlEvent.UnsolicitedHandshakeRefused } == 0) delay(POLL_MS) }
                assertEquals(SessionStatus.PAIRING, sessionA.status, "a stranger moved the FSM out of PAIRING: ${sessionA.visitedStatuses}")
                assertNotNull(sessionA.manager.pairingPrompt.value, "a stranger cleared the six digits")
                assertTrue(sessionA.manager.refusedCandidates >= 1, "the refusal was not counted")

                // …and the two people comparing digits still finish.
                sessionA.manager.confirmPairing(accepted = true)
                sessionB.manager.confirmPairing(accepted = true)
                sessionA.awaitStatus(SessionStatus.CONNECTED)
                sessionB.awaitStatus(SessionStatus.CONNECTED)
                intruder.close()
            } finally {
                sessionA.manager.shutdown()
                sessionB.manager.shutdown()
                scope.cancel()
            }
        }

    @Test
    fun `a malformed HELLO during a pairing raises no alert and the pairing still completes`(): Unit =
        refusedHelloDuringAPairing { port, _ ->
            HostileHosts.stranger().channel().connect(ATTACKER_HOST, port).also {
                it.writeRawBytes(HostileHosts.malformedFrame())
            }
        }

    @Test
    fun `a HELLO wearing a stored peer's id with the wrong key during a pairing raises no alert`(): Unit =
        refusedHelloDuringAPairing { port, knownPeerId ->
            // The acceptor refuses after its own `HELLO_ACK`, so the impostor's side of the exchange
            // looks complete; what the phone under test then does is what is asserted.
            HostileHosts.helloAs(HostileHosts.stranger(knownPeerId), port, monotonicNowUs = monotonicNowUs).first
        }

    @Test
    fun `after a pairing expires, restarting discovery pairs a real first meeting normally`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val a = TestSessions.unpairedPeer("5555555555555555", "A")
            val b = TestSessions.unpairedPeer("6666666666666666", "B")
            val sut = a.manager(scope, monotonicNowUs, pairingDeadlineMs = EXPIRY_THEN_PAIR_DEADLINE_MS)
            val other = b.manager(scope, monotonicNowUs)
            try {
                val recorded = Recorded(sut, scope)
                var port = sut.startListening(a.local)
                val (squatter, _) = HostileHosts.helloAs(HostileHosts.stranger(), port, monotonicNowUs = monotonicNowUs)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it == null } } // the deadline, nobody answered
                assertEquals(1, recorded.count { it is ControlEvent.PairingFailed })
                squatter.close()

                // What the app does after a pairing ends: the user starts discovery again.
                sut.shutdown()
                port = sut.startListening(a.local)
                other.startListening(b.local)
                other.connectTo(PEER_HOST, port, b.local)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                withTimeout(BOUND_MS) { other.pairingPrompt.first { it != null } }
                sut.confirmPairing(accepted = true)
                other.confirmPairing(accepted = true)
                sut.awaitState(ControlState.CONNECTED)
                other.awaitState(ControlState.CONNECTED)
                assertEquals(1, recorded.count { it is ControlEvent.PairingFailed }, "the expired pairing's deadline fired again")
            } finally {
                sut.shutdown()
                other.shutdown()
                scope.cancel()
            }
        }

    @Test
    fun `an abandoned pairing's deadline never cuts the next pairing short`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val a = TestSessions.unpairedPeer("5555555555555555", "A")
            val b = TestSessions.unpairedPeer("6666666666666666", "B")
            val sut = a.manager(scope, monotonicNowUs, pairingDeadlineMs = ABANDONED_DEADLINE_MS)
            val other = b.manager(scope, monotonicNowUs)
            try {
                val recorded = Recorded(sut, scope)
                val port = sut.startListening(a.local)
                val startedAt = System.nanoTime()
                val (squatter, _) = HostileHosts.helloAs(HostileHosts.stranger(), port, monotonicNowUs = monotonicNowUs)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                squatter.close() // walks away; its pairing ends on the link, long before its deadline
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it == null } }

                // The next pairing starts well after the first, so the first's deadline lands
                // inside it, with a wide margin before the second's own.
                delay(NEXT_PAIRING_OFFSET_MS)
                other.startListening(b.local)
                other.connectTo(PEER_HOST, port, b.local)
                withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
                withTimeout(BOUND_MS) { other.pairingPrompt.first { it != null } }
                delay(ABANDONED_DEADLINE_MS + DEADLINE_SLACK_MS - (System.nanoTime() - startedAt) / 1_000_000)

                assertNotNull(sut.pairingPrompt.value, "the abandoned pairing's deadline ended the next one")
                assertEquals(0, recorded.count { it is ControlEvent.PairingFailed })
                sut.confirmPairing(accepted = true)
                other.confirmPairing(accepted = true)
                sut.awaitState(ControlState.CONNECTED)
                other.awaitState(ControlState.CONNECTED)
            } finally {
                sut.shutdown()
                other.shutdown()
                scope.cancel()
            }
        }

    private companion object {
        const val ALLOWED_ATTEMPTS = 3
        const val SHORT_PAIRING_DEADLINE_MS = 1_000L
        const val EXPIRY_THEN_PAIR_DEADLINE_MS = 2_000L
        const val ABANDONED_DEADLINE_MS = 3_000L
        const val NEXT_PAIRING_OFFSET_MS = 1_500L
        const val DEADLINE_SLACK_MS = 500L
        const val FLOOD_FRAMES = 40
        const val BOUND_MS = 10_000L
        const val POLL_MS = 20L
    }
}
