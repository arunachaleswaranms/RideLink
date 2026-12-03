package com.ridelink.network.control

import com.ridelink.core.sessionfsm.SessionEvent
import com.ridelink.core.sessionfsm.SessionStatus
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
 * Phase 3B security policy, Decisions 1 and 2 (ADR-030 Amendment A2, ADR-012 Amendment A3).
 *
 * **Decision 2 — explicit pairing mode.** Once a phone has a trusted peer, an unknown identity is
 * refused `untrusted_peer` unless the user has explicitly opened pairing mode, which admits one
 * pairing for at most two minutes and closes on success, failure, cancellation, expiry, any
 * authentication and every lifetime boundary. A first meeting with nothing stored is unchanged, a
 * trusted reconnect needs nothing, and pairing mode never replaces a stored pin.
 *
 * **Decision 1 — unsolicited refusals.** A connection that reached this phone and was refused during
 * its handshake is reported as [ControlEvent.UnsolicitedHandshakeRefused], which `SessionGate` maps to
 * no transition in any status, so it cannot end a pairing this phone is dialling or a reconnect.
 *
 * Every test is real TLS 1.3 between real identities; the SUT is the rider.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ExplicitPairingModeTest {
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

    private fun scenario(block: suspend CoroutineScope.(CoroutineScope) -> Unit) =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                block(scope)
            } finally {
                scope.cancel()
            }
        }

    private suspend fun ControlSessionManager.awaitState(state: ControlState) =
        withTimeout(BOUND_MS) { diagnostics.first { it.controlState == state } }

    private suspend fun awaitSeen(
        seen: List<String>,
        predicate: (String) -> Boolean,
    ): Boolean {
        val deadline = System.nanoTime() + BOUND_MS * 1_000_000
        while (System.nanoTime() < deadline) {
            if (synchronized(seen) { seen.any(predicate) }) return true
            delay(POLL_MS)
        }
        return false
    }

    /** A stranger completes `HELLO`; returns what it saw until the SUT closed it. */
    private suspend fun strangerKnocks(
        port: Int,
        scope: CoroutineScope,
        stranger: TestPeer = HostileHosts.stranger(),
    ): List<String> {
        val (socket, outcome) = HostileHosts.helloAs(stranger, port, monotonicNowUs = monotonicNowUs)
        assertIs<HandshakeOutcome.Success>(outcome, "the stranger's own side of HELLO should complete")
        val seen = Collections.synchronizedList(mutableListOf<String>())
        HostileHosts.answerPings(socket, stranger, scope, seen, monotonicNowUs)
        assertTrue(awaitSeen(seen) { it == HostileHosts.CLOSED }, "the stranger was kept: $seen")
        return seen
    }

    private suspend fun connectTrustedPeer(
        peer: TestPeer,
        port: Int,
    ): ControlSocket {
        val socket = peer.channel().connect(PEER_HOST, port)
        val outcome = ControlHandshake.performAsInitiator(socket, peer.peerId, SeqCounter(), monotonicNowUs, peer.local, peer.trustedPeers)
        assertIs<HandshakeOutcome.Success>(outcome, "the trusted peer's HELLO was refused")
        return socket
    }

    // ---- Decision 2: unknown peers while a trusted peer exists -------------------------------------

    @Test
    fun `an unknown phone is refused while a trusted peer is stored, and the trusted peer still connects silently`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)

            val seen = strangerKnocks(port, scope)
            assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "the stranger was not told why: $seen")
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired }, "a stranger was offered pairing by default")
            assertNull(sut.pairingPrompt.value)
            assertEquals(
                0,
                recorded.count { it is ControlEvent.HandshakeRefused || it is ControlEvent.UnsolicitedHandshakeRefused },
                "an inbound admission refusal must stay silent (ADR-030 rule 30)",
            )
            assertTrue(sut.refusedCandidates >= 1, "the refusal was not counted")

            // Silent trusted reconnect, with pairing mode never opened.
            connectTrustedPeer(peer, port).close()
            sut.awaitState(ControlState.RECONNECTING)
            connectTrustedPeer(peer, port)
            sut.awaitState(ControlState.CONNECTED)
            assertFalse(sut.pairingModeOpen.value, "a trusted reconnect opened pairing mode")
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired })
            sut.shutdown()
        }

    @Test
    fun `this phone's own dial to an unknown phone is refused as the user's own failed attempt`() =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val stranger = HostileHosts.stranger()
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val strangerManager = stranger.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            sut.startListening(sutPeer.local)
            val strangerPort = strangerManager.startListening(stranger.local)

            sut.connectTo(PEER_HOST, strangerPort, sutPeer.local)
            withTimeout(BOUND_MS) { while (recorded.count { it is ControlEvent.HandshakeRefused } == 0) delay(POLL_MS) }
            val refusal = synchronized(recorded.events) { recorded.events.filterIsInstance<ControlEvent.HandshakeRefused>().single() }
            assertEquals(ERROR_CODE_UNTRUSTED_PEER, refusal.code)
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired })
            assertNull(sut.pairingPrompt.value)
            strangerManager.shutdown()
            sut.shutdown()
        }

    @Test
    fun `with nothing stored a first meeting pairs exactly as before, with no pairing mode`() =
        scenario { scope ->
            val a = TestSessions.unpairedPeer("5555555555555555", "A")
            val b = TestSessions.unpairedPeer("6666666666666666", "B")
            val sut = a.manager(scope, monotonicNowUs)
            val other = b.manager(scope, monotonicNowUs)
            val port = sut.startListening(a.local)
            other.startListening(b.local)
            other.connectTo(PEER_HOST, port, b.local)
            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
            withTimeout(BOUND_MS) { other.pairingPrompt.first { it != null } }
            assertFalse(sut.pairingModeOpen.value)
            sut.confirmPairing(accepted = true)
            other.confirmPairing(accepted = true)
            sut.awaitState(ControlState.CONNECTED)
            other.awaitState(ControlState.CONNECTED)
            assertEquals(1, a.trustedPeers.all().size)
            other.shutdown()
            sut.shutdown()
        }

    // ---- Decision 2: activation, success, expiry, cancellation, restart ---------------------------

    @Test
    fun `pairing mode admits one new phone, closes on success, and keeps the old pin`() =
        scenario { scope ->
            val (sutPeer, oldPeer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val newPhone = TestSessions.unpairedPeer("2222222222222222", "New")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = newPhone.manager(scope, monotonicNowUs)
            val port = sut.startListening(sutPeer.local)
            other.startListening(newPhone.local)
            val oldPin = sutPeer.trustedPeers.byPeerId(oldPeer.peerId)

            assertTrue(sut.setPairingMode(open = true), "pairing mode refused while discovering")
            assertTrue(sut.pairingModeOpen.value)
            other.connectTo(PEER_HOST, port, newPhone.local)
            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
            withTimeout(BOUND_MS) { other.pairingPrompt.first { it != null } }
            sut.confirmPairing(accepted = true)
            other.confirmPairing(accepted = true)
            sut.awaitState(ControlState.CONNECTED)
            other.awaitState(ControlState.CONNECTED)

            assertFalse(sut.pairingModeOpen.value, "pairing mode outlived the pairing it admitted")
            assertEquals(2, sutPeer.trustedPeers.all().size, "the new phone was added, not swapped in")
            assertEquals(oldPin, sutPeer.trustedPeers.byPeerId(oldPeer.peerId), "the existing trusted identity changed")
            other.shutdown()
            sut.shutdown()
        }

    @Test
    fun `pairing mode expires by itself, after which an unknown phone is refused`() =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs, pairingModeWindowMs = SHORT_WINDOW_MS)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)

            assertTrue(sut.setPairingMode(open = true))
            withTimeout(BOUND_MS) { sut.pairingModeOpen.first { !it } }
            val seen = strangerKnocks(port, scope)
            assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "an expired pairing mode still admitted: $seen")
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired })
            sut.shutdown()
        }

    @Test
    fun `cancelling pairing mode closes it at once`() =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)

            assertTrue(sut.setPairingMode(open = true))
            sut.setPairingMode(open = false)
            assertFalse(sut.pairingModeOpen.value)
            val seen = strangerKnocks(port, scope)
            assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "a cancelled pairing mode still admitted: $seen")
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired })
            sut.shutdown()
        }

    @Test
    fun `restarting discovery never leaves pairing mode open`() =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            sut.startListening(sutPeer.local)
            assertTrue(sut.setPairingMode(open = true))

            sut.shutdown()
            assertFalse(sut.pairingModeOpen.value, "shutdown left pairing mode open")
            val port = sut.startListening(sutPeer.local)
            assertFalse(sut.pairingModeOpen.value, "a new discovery session opened pairing mode by itself")
            val seen = strangerKnocks(port, scope)
            assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "a restarted session admitted a stranger: $seen")
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired })
            sut.shutdown()
        }

    @Test
    fun `pairing mode cannot be opened once this discovery session belongs to an authenticated peer`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            assertFalse(sut.setPairingMode(open = true), "pairing mode opened with no listening lifetime")
            val port = sut.startListening(sutPeer.local)
            connectTrustedPeer(peer, port)
            sut.awaitState(ControlState.CONNECTED)
            assertFalse(sut.setPairingMode(open = true), "pairing mode opened over an authenticated lifetime (ADR-030 §2)")
            assertFalse(sut.pairingModeOpen.value)
            sut.shutdown()
        }

    // ---- Decision 2: failed and rejected pairing attempts -----------------------------------------

    @Test
    fun `a rejected pairing closes pairing mode and persists nothing`() =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            assertTrue(sut.setPairingMode(open = true))

            val (squatter, _) = HostileHosts.helloAs(HostileHosts.stranger(), port, monotonicNowUs = monotonicNowUs)
            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
            sut.confirmPairing(accepted = false) // "They differ"
            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it == null } }
            assertEquals(1, recorded.count { it is ControlEvent.PairingFailed })
            assertFalse(sut.pairingModeOpen.value, "a rejected pairing left pairing mode open")
            assertEquals(1, sutPeer.trustedPeers.all().size, "a rejected pairing persisted a pin")
            squatter.close()

            val seen = strangerKnocks(port, scope, HostileHosts.stranger("8888888888888888"))
            assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "a second stranger was admitted: $seen")
            assertEquals(1, recorded.count { it is ControlEvent.PairingRequired })
            sut.shutdown()
        }

    @Test
    fun `a stranger walking away mid-pairing spends the pairing mode it was admitted under`() =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            assertTrue(sut.setPairingMode(open = true))

            val (squatter, _) = HostileHosts.helloAs(HostileHosts.stranger(), port, monotonicNowUs = monotonicNowUs)
            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
            squatter.close()
            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it == null } }
            withTimeout(BOUND_MS) { sut.pairingModeOpen.first { !it } }

            val seen = strangerKnocks(port, scope)
            assertTrue(synchronized(seen) { seen.contains("ERROR:untrusted_peer") }, "the stranger re-offered a prompt: $seen")
            assertEquals(1, recorded.count { it is ControlEvent.PairingRequired })
            sut.shutdown()
        }

    @Test
    fun `pairing mode never replaces a stored pin`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            val pin = sutPeer.trustedPeers.byPeerId(peer.peerId)
            assertTrue(sut.setPairingMode(open = true))

            // The trusted peer's own peer_id, a different key: a reinstall or an impersonation.
            val impostor = HostileHosts.stranger(peer.peerId.value)
            val (socket, _) = HostileHosts.helloAs(impostor, port, monotonicNowUs = monotonicNowUs)
            withTimeout(BOUND_MS) { while (socket.readFrame() != FrameReadResult.ConnectionClosed) Unit }

            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired }, "pairing mode offered to re-pair a known peer_id")
            assertNull(sut.pairingPrompt.value)
            assertEquals(pin, sutPeer.trustedPeers.byPeerId(peer.peerId), "the stored pin changed")
            assertEquals(
                listOf(ERROR_CODE_PIN_MISMATCH),
                synchronized(recorded.events) {
                    recorded.events.filterIsInstance<ControlEvent.UnsolicitedHandshakeRefused>().map { it.code }
                },
                "the trusted-identity mismatch was not reported",
            )
            assertTrue(sut.pairingModeOpen.value, "a refused impostor spent the user's pairing mode")
            sut.shutdown()
        }

    // ---- Decision 1: unsolicited refusals never change session state ------------------------------

    @Test
    fun `an inbound refused HELLO while this phone's own dial is in flight does not end PAIRING`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val a = TestSessions.unpairedPeer("5555555555555555", "A")
            val b = TestSessions.unpairedPeer("6666666666666666", "B")
            val sessionA = FsmSession(a, a.manager(scope, monotonicNowUs))
            val sessionB = FsmSession(b, b.manager(scope, monotonicNowUs))
            try {
                sessionA.collectInto(scope)
                sessionB.collectInto(scope)
                val portA = sessionA.manager.startListening(a.local)
                sessionB.manager.startListening(b.local)
                // A has selected a peer (its dial is "in flight"), so it is in PAIRING with nothing in
                // the slot — the window ADR-030 Amendment A1 left open.
                for (session in listOf(sessionA, sessionB)) {
                    session.apply(SessionEvent.StartDiscovery)
                    session.apply(SessionEvent.PeerSelected)
                }

                val intruder = HostileHosts.stranger().channel().connect(HostileHosts.ATTACKER_HOST, portA)
                intruder.writeRawBytes(HostileHosts.malformedFrame())
                withTimeout(BOUND_MS) { while (intruder.readFrame() != FrameReadResult.ConnectionClosed) Unit }
                withTimeout(BOUND_MS) { while (sessionA.countOf { it is ControlEvent.UnsolicitedHandshakeRefused } == 0) delay(POLL_MS) }

                assertEquals(SessionStatus.PAIRING, sessionA.status, "a stranger moved the FSM: ${sessionA.visitedStatuses}")
                assertEquals(0, sessionA.countOf { it is ControlEvent.HandshakeRefused })

                // The real first meeting still completes.
                sessionB.manager.connectTo(PEER_HOST, portA, b.local)
                sessionA.awaitPairingPrompt()
                sessionB.awaitPairingPrompt()
                sessionA.manager.confirmPairing(accepted = true)
                sessionB.manager.confirmPairing(accepted = true)
                sessionA.awaitStatus(SessionStatus.CONNECTED)
                sessionB.awaitStatus(SessionStatus.CONNECTED)
            } finally {
                sessionA.manager.shutdown()
                sessionB.manager.shutdown()
                scope.cancel()
            }
        }

    @Test
    fun `an impostor's pin_mismatch during a reconnect leaves RECONNECTING alone and is still reported`(): Unit =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val (sutPeer, peer) = TestSessions.pairedPeers("9999999999999999", "1111111111111111")
            val session = FsmSession(sutPeer, sutPeer.manager(scope, monotonicNowUs))
            try {
                session.collectInto(scope)
                val port = session.manager.startListening(sutPeer.local)
                session.apply(SessionEvent.StartDiscovery)
                session.apply(SessionEvent.PeerSelected)
                connectTrustedPeer(peer, port).close()
                session.awaitStatus(SessionStatus.RECONNECTING)

                val impostor = HostileHosts.stranger(peer.peerId.value)
                val (socket, _) = HostileHosts.helloAs(impostor, port, monotonicNowUs = monotonicNowUs)
                withTimeout(BOUND_MS) { while (socket.readFrame() != FrameReadResult.ConnectionClosed) Unit }
                withTimeout(BOUND_MS) { while (session.countOf { it is ControlEvent.UnsolicitedHandshakeRefused } == 0) delay(POLL_MS) }

                val reported = session.events.filterIsInstance<ControlEvent.UnsolicitedHandshakeRefused>().single()
                assertEquals(ERROR_CODE_PIN_MISMATCH, reported.code, "the trusted-identity mismatch lost its code")
                assertEquals(SessionStatus.RECONNECTING, session.status, "an impostor moved a reconnect: ${session.visitedStatuses}")

                connectTrustedPeer(peer, port)
                session.awaitStatus(SessionStatus.CONNECTED)
                assertNotNull(sutPeer.trustedPeers.byPeerId(peer.peerId))
            } finally {
                session.manager.shutdown()
                scope.cancel()
            }
        }

    private companion object {
        const val SHORT_WINDOW_MS = 400L
        const val BOUND_MS = 10_000L
        const val POLL_MS = 20L
    }
}
