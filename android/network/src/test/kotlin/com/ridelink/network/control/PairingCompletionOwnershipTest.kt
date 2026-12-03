package com.ridelink.network.control

import com.ridelink.core.model.SessionId
import com.ridelink.network.control.HostileHosts.PEER_HOST
import kotlinx.coroutines.CoroutineExceptionHandler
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * ADR-031 Amendment A2: **a pairing's completion belongs to the exchange that began it, the listening lifetime
 * that exchange was begun in, and that promotion's own pending activation** — never to whatever pairing,
 * prompt, pairing mode or pending activation happens to be live when the completion runs.
 *
 * A local decision (the user's Confirm or "They differ") is captured on the UI's call and applied on a
 * launched coroutine. Each test holds that coroutine at [LifecycleProbe.PAIRING_DECISION] — before its pin can
 * be written — while End Session runs and, in two of them, while a *second* listening lifetime starts a fresh
 * pairing of its own. Releasing the hold then delivers a completion that belongs to a lifetime End Session has
 * already retired. Before the fix, a stale success cleared the successor's exchange, prompt and pairing mode,
 * emitted `PairingSucceeded`, and **activated the successor's unconfirmed pairing** through the live pending
 * activation; a stale rejection cleared the successor's pending activation, so its own pairing could never
 * complete. Both users had confirmed the first pairing, so its pin persisting is correct and is asserted.
 *
 * Real TLS 1.3 and real identity keys; no sleep decides an ordering — the hold is a latch. The only waits
 * are for the released completion to finish, and each test was red against the unfixed sources.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PairingCompletionOwnershipTest {
    private val monotonicNowUs: () -> Long = { System.nanoTime() / 1_000 }

    private fun scenario(block: suspend (CoroutineScope) -> Unit) =
        runBlocking {
            val uncaught: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.add(t) })
            try {
                block(scope)
            } finally {
                scope.cancel()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    private class Events(
        private val list: MutableList<ControlEvent>,
    ) {
        fun mark(): Int = synchronized(list) { list.size }

        fun since(mark: Int): List<ControlEvent> = synchronized(list) { list.drop(mark) }
    }

    private fun observe(
        scope: CoroutineScope,
        manager: ControlSessionManager,
    ): Events {
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { manager.events.collect { events.add(it) } }
        return Events(events)
    }

    /** Blocks the first local decision until [release]; every later one passes straight through. */
    private class Hold {
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val armed = AtomicBoolean(true)

        val probe: (LifecycleProbe) -> Unit = { point ->
            if (point == LifecycleProbe.PAIRING_DECISION && armed.compareAndSet(true, false)) {
                reached.countDown()
                released.await(HOLD_BOUND_MS, TimeUnit.MILLISECONDS)
            }
        }

        fun awaitReached() = assertTrue(reached.await(HOLD_BOUND_MS, TimeUnit.MILLISECONDS), "the local decision was never applied")

        fun release() = released.countDown()
    }

    /** The other phone's side of one connection: it dialled, so it is PROTOCOL §4.5's initiator. */
    private inner class PeerSide(
        val socket: ControlSocket,
        private val sessionId: SessionId,
        private val peer: TestPeer,
    ) {
        private val seq = SeqCounter()

        /** The other user confirms, and the SUT is proven to have read it before this returns. */
        suspend fun confirm() {
            socket.writeFrame(ControlMessages.pairConfirm(peer.peerId, sessionId, seq.nextSeq(), monotonicNowUs(), true))
            roundTrip()
        }

        /** A `PING` the SUT answers on the same read loop, so every frame written before it has been handled. */
        private suspend fun roundTrip() {
            val t1 = monotonicNowUs()
            socket.writeFrame(ControlMessages.ping(peer.peerId, sessionId, seq.nextSeq(), monotonicNowUs(), t1))
            withTimeout(BOUND_MS) {
                while (true) {
                    val read = socket.readFrame()
                    assertIs<FrameReadResult.Frame>(read, "the SUT ended the connection before answering")
                    val echoed =
                        read.envelope.payload["t1_mono_us"]
                            ?.toString()
                            ?.toLongOrNull()
                    if (read.envelope.type == "PONG" && echoed == t1) return@withTimeout
                }
            }
        }
    }

    /**
     * [peer] dials the SUT, which (as the acceptor) shows six digits for it; returns once the SUT's
     * `PairingRequired` has reached [events], so a later mark never sees it.
     */
    private suspend fun pairingConnection(
        sut: ControlSessionManager,
        events: Events,
        peer: TestPeer,
        port: Int,
    ): PeerSide {
        val mark = events.mark()
        val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
        val success = assertIs<HandshakeOutcome.Success>(outcome)
        withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
        withTimeout(BOUND_MS) { while (events.since(mark).none { it is ControlEvent.PairingRequired }) delay(1) }
        return PeerSide(socket, success.sessionId, peer)
    }

    private suspend fun endSession(sut: ControlSessionManager) {
        sut.beginShutdown()
        withTimeout(SHUTDOWN_BOUND_MS) { sut.shutdown() }
    }

    private fun announced(
        events: Events,
        mark: Int,
    ) = events.since(mark).map { it::class.simpleName }

    @Test
    fun `a stale confirmed completion persists its pin and never touches the successor's pairing`(): Unit =
        scenario { scope ->
            val sutPeer = TestSessions.unpairedPeer("1111111111111111")
            val peer = TestSessions.unpairedPeer("9999999999999999", name = "B")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold()
            sut.lifecycleProbe = hold.probe

            // Lifetime 1: both users confirm; the local decision is captured but not yet applied.
            val first = pairingConnection(sut, events, peer, sut.startListening(sutPeer.local))
            first.confirm()
            sut.confirmPairing(accepted = true)
            hold.awaitReached()
            assertNull(sutPeer.trustedPeers.byPeerId(peer.peerId), "no pin before the decision is applied")

            // End Session, completely; then lifetime 2 pairs the same, still unknown, phone — pairing mode open.
            endSession(sut)
            val successorPort = sut.startListening(sutPeer.local)
            assertTrue(sut.setPairingMode(true), "the successor's own pairing mode")
            pairingConnection(sut, events, peer, successorPort).let { second ->
                val promptBefore = sut.pairingPrompt.value
                val mark = events.mark()

                hold.release()
                withTimeout(BOUND_MS) { while (sutPeer.trustedPeers.byPeerId(peer.peerId) == null) delay(1) }
                delay(SETTLE_MS)

                // Both users confirmed lifetime 1's pairing, so its pin persists (ADR-031 A1's residual).
                assertNotNull(sutPeer.trustedPeers.byPeerId(peer.peerId), "the mutually confirmed pin persists")
                assertEquals(emptyList(), announced(events, mark), "a retired lifetime's completion announces nothing")
                assertNull(sut.liveAuthenticatedGeneration, "the successor's unconfirmed pairing must not be authenticated")
                assertEquals(ControlState.CONNECTING, sut.diagnostics.value.controlState)
                // Never printed: the prompt carries six digits.
                assertTrue(
                    sut.pairingPrompt.value != null && sut.pairingPrompt.value == promptBefore,
                    "the successor's prompt is untouched",
                )
                assertTrue(sut.pairingModeOpen.value, "the successor's pairing mode is untouched")

                // The successor's own pairing still completes, on its own exchange and activation.
                second.confirm()
                sut.confirmPairing(accepted = true)
                withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
                assertEquals(1L, sut.liveAuthenticatedGeneration, "authenticated once, by the successor's own pairing")
                withTimeout(BOUND_MS) { while (events.since(mark).none { it is ControlEvent.Connected }) delay(1) }
                delay(SETTLE_MS)
                assertEquals(listOf("PairingSucceeded", "Connected"), announced(events, mark))
                assertFalse(sut.pairingModeOpen.value, "the successor's own success spends its pairing mode")
            }
            endSession(sut)
        }

    @Test
    fun `a confirmed completion that loses the race with End Session persists its pin and announces nothing`(): Unit =
        scenario { scope ->
            val sutPeer = TestSessions.unpairedPeer("1111111111111111")
            val peer = TestSessions.unpairedPeer("9999999999999999", name = "B")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold()
            sut.lifecycleProbe = hold.probe

            val first = pairingConnection(sut, events, peer, sut.startListening(sutPeer.local))
            first.confirm()
            sut.confirmPairing(accepted = true)
            hold.awaitReached()

            val mark = events.mark()
            sut.beginShutdown()
            hold.release()
            withTimeout(BOUND_MS) { while (sutPeer.trustedPeers.byPeerId(peer.peerId) == null) delay(1) }
            delay(SETTLE_MS)

            assertNotNull(sutPeer.trustedPeers.byPeerId(peer.peerId), "the mutually confirmed pin persists")
            assertEquals(emptyList(), announced(events, mark), "no PairingSucceeded or Connected after End Session")
            assertNull(sut.liveAuthenticatedGeneration, "a retired session never becomes active")
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            assertTrue(sut.pairingPrompt.value == null, "no six digits after End Session") // never printed
            withTimeout(SHUTDOWN_BOUND_MS) { sut.shutdown() }
            assertFalse(sut.keepalive.keepaliveRunning)
            assertNull(sut.activeSocket)
        }

    @Test
    fun `a stale rejection never clears the successor's pairing, prompt, pairing mode or pending activation`(): Unit =
        scenario { scope ->
            val sutPeer = TestSessions.unpairedPeer("1111111111111111")
            val peer = TestSessions.unpairedPeer("9999999999999999", name = "B")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold()
            sut.lifecycleProbe = hold.probe

            pairingConnection(sut, events, peer, sut.startListening(sutPeer.local))
            sut.confirmPairing(accepted = false) // "They differ", captured but not yet applied
            hold.awaitReached()

            endSession(sut)
            val port = sut.startListening(sutPeer.local)
            assertTrue(sut.setPairingMode(true))
            val second = pairingConnection(sut, events, peer, port)
            val promptBefore = sut.pairingPrompt.value
            val mark = events.mark()

            hold.release()
            delay(SETTLE_MS)

            assertEquals(emptyList(), announced(events, mark), "a retired lifetime's rejection announces nothing")
            assertTrue(sut.pairingPrompt.value != null && sut.pairingPrompt.value == promptBefore, "the successor's prompt is untouched")
            assertTrue(sut.pairingModeOpen.value, "the successor's pairing mode is untouched")
            assertNull(sutPeer.trustedPeers.byPeerId(peer.peerId), "a rejection writes no pin")

            // Its pending activation survived: the successor's own pairing still completes.
            second.confirm()
            sut.confirmPairing(accepted = true)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            assertEquals(1L, sut.liveAuthenticatedGeneration)
            endSession(sut)
        }

    private companion object {
        const val BOUND_MS = 10_000L
        const val HOLD_BOUND_MS = 30_000L

        /** How long a released completion is given to finish; the unfixed sources failed within it. */
        const val SETTLE_MS = 500L
        const val SHUTDOWN_BOUND_MS = 3_000L
    }
}
