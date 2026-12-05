package com.ridelink.network.control

import com.ridelink.core.model.PeerId
import com.ridelink.core.protocol.DecodeResult
import com.ridelink.core.protocol.EnvelopeCodec
import com.ridelink.core.security.ForgetOutcome
import com.ridelink.core.security.InMemoryTrustedPeerStore
import com.ridelink.core.security.TrustedPeerStore
import com.ridelink.network.control.HostileHosts.PEER_HOST
import com.ridelink.network.security.TestTlsSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Timeout
import java.io.DataOutputStream
import java.io.OutputStream
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 4A N2 (SEC-007, ADR-012 Amendment A6): **revocation never waits on the phone it revokes.**
 *
 * Every case here is a trusted phone, real TLS 1.3 and its real identity key, that completes `HELLO` and
 * then stops reading — what a forgotten phone running modified software does, and the case revocation
 * exists for. It floods `PING`s, and the phone under test's read loop parks inside the write of its
 * `PONG` answer, holding that socket's write lock, until the socket is closed.
 *
 * That state is a **barrier, not an inference** ([PongWriteBarrier]). These cases used to fill the
 * kernel's buffers with real `PONG`s and call the read loop parked once the flood had been quiet for
 * 600 ms. On CI's Linux runner a quiet period turned out not to prove it: in one run a revocation had
 * already returned when its retirement was first observed, and another case's revocation plus shutdown
 * returned in 4 ms, where a stalled `BYE` takes its 1 s deadline — so the send path had not been
 * blocked (why the flood went quiet is not established; STATUS §4 problem 174). The barrier makes the
 * precondition explicit and deterministic: the first `PONG` blocks
 * inside the socket's own write call — the same place a write to a peer that takes nothing blocks —
 * and fails, as a closed socket's write does, once the socket is closed under it. That a real blocked
 * kernel write ends when its socket closes is pinned separately (`BlockingWriteSemanticsTest`).
 *
 * Before the fix `revokePeer` wrote `BYE` **first**, with no deadline, so it never returned, the
 * forgotten phone stayed authenticated (`CONNECTED`, generation live, no `LinkLost`), and `shutdown()`
 * hung behind the same write. A real monotonic clock, because the suite's fake clock advances on every
 * read and would let the keepalive end the session for its own reasons.
 *
 * The last case is the cooperative one the fix must not break: a phone that **is** reading still gets
 * its `BYE`, even though the revocation's own `LinkLost(BYE)` starts the teardown that cancels it.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class NonCooperativeRevocationTest {
    private val monotonicNowUs: () -> Long = { System.nanoTime() / 1_000 }

    /** A store whose rewrite fails: the pin leaves memory, storage still holds it (SEC-007's `NOT_PERSISTED`). */
    private class UnwritableStore(
        private val inner: InMemoryTrustedPeerStore,
    ) : TrustedPeerStore by inner {
        override fun forget(peerId: PeerId): ForgetOutcome =
            inner.forget(peerId).let { if (it == ForgetOutcome.FORGOTTEN) ForgetOutcome.NOT_PERSISTED else it }
    }

    /** One phone under test, listening, with a trusted peer connected to it that has stopped reading. */
    private class Stalled(
        val sut: ControlSessionManager,
        val peerId: PeerId,
        val generation: Long,
        val events: MutableList<ControlEvent>,
        val uncaught: MutableList<Throwable>,
        private val peerSocket: ControlSocket,
        private val flooder: Thread,
    ) {
        fun linkLosses(): List<ControlEvent.LinkLost> = synchronized(events) { events.filterIsInstance<ControlEvent.LinkLost>() }

        /** Closes the peer's end (which also ends its flood) and waits for the flooding thread to exit. */
        fun releasePeer() {
            peerSocket.close()
            flooder.join(FLOODER_JOIN_MS)
        }
    }

    /**
     * The phone under test's output, as seen through a peer that never drains it: everything passes through
     * except the first `PONG`, whose write signals [parked] and then blocks — on the read loop, with the
     * socket's write lock held — until that socket is closed, then fails as a closed socket's write does.
     */
    private class PongWriteBarrier private constructor(
        private val socket: ControlSocket,
        private val inner: OutputStream,
    ) : OutputStream() {
        val parked = CompletableDeferred<Unit>()

        override fun write(b: Int) = inner.write(b)

        override fun write(
            b: ByteArray,
            off: Int,
            len: Int,
        ) {
            if (!parked.isCompleted && isPong(b.copyOfRange(off, off + len))) {
                parked.complete(Unit)
                while (!socket.isClosed) Thread.sleep(PARK_POLL_MS)
                throw SocketException("Socket closed")
            }
            inner.write(b, off, len)
        }

        override fun flush() = inner.flush()

        companion object {
            /** Wraps [socket]'s private output stream, leaving its input — and so its read loop — alone. */
            fun install(socket: ControlSocket): PongWriteBarrier {
                val field = ControlSocket::class.java.getDeclaredField("output")
                field.isAccessible = true
                val barrier = PongWriteBarrier(socket, field.get(socket) as OutputStream)
                field.set(socket, DataOutputStream(barrier))
                return barrier
            }

            private fun isPong(frame: ByteArray): Boolean = (EnvelopeCodec.decode(frame) as? DecodeResult.Success)?.envelope?.type == "PONG"
        }
    }

    private fun scenario(block: suspend (CoroutineScope, MutableList<Throwable>) -> Unit) =
        runBlocking {
            val uncaught: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.add(t) })
            try {
                block(scope, uncaught)
            } finally {
                scope.cancel()
            }
        }

    private suspend fun stalledPeer(
        scope: CoroutineScope,
        uncaught: MutableList<Throwable>,
        unwritable: Boolean = false,
    ): Stalled {
        val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        val store: TrustedPeerStore = if (unwritable) UnwritableStore(sutPeer.trustedPeers) else sutPeer.trustedPeers
        val sut =
            ControlSessionManager(
                scope = scope,
                monotonicNowUs = monotonicNowUs,
                localPeerId = sutPeer.peerId,
                channel = sutPeer.channel(),
                trustedPeers = store,
                nowEpochSeconds = { TestTlsSupport.NOW_EPOCH_SECONDS },
            )
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { sut.events.collect { events.add(it) } }
        val port = sut.startListening(sutPeer.local)

        val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
        val success = assertIs<HandshakeOutcome.Success>(outcome)
        withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
        val generation = assertNotNull(sut.liveAuthenticatedGeneration)

        val barrier = PongWriteBarrier.install(assertNotNull(sut.activeSocket, "the authenticated connection"))
        val sent = AtomicInteger()
        val flooder =
            thread(isDaemon = true, name = "non-reading-peer") {
                val seq = SeqCounter()
                runCatching {
                    // Until this phone is parked in a `PONG` write: one `PING` suffices, and more only absorb
                    // the moment the barrier is installed in.
                    while (!barrier.parked.isCompleted) {
                        runBlocking { socket.writeFrame(ControlMessages.ping(peer.peerId, success.sessionId, seq.nextSeq(), 1, 1)) }
                        sent.incrementAndGet()
                    }
                }
            }
        // Signalled from inside the write: the read loop is parked in a `PONG` write that cannot finish
        // before the socket is closed.
        withTimeout(WEDGE_BOUND_MS) { barrier.parked.await() }
        assertEquals(ControlState.CONNECTED, sut.diagnostics.value.controlState, "the scenario needs a live session to revoke")
        assertEquals(generation, sut.liveAuthenticatedGeneration)
        val trusted = if (unwritable) store else sutPeer.trustedPeers
        assertEquals(
            if (unwritable) ForgetOutcome.NOT_PERSISTED else ForgetOutcome.FORGOTTEN,
            trusted.forget(peer.peerId),
            "production forgets the pin before it revokes",
        )
        assertNull(trusted.byPeerId(peer.peerId), "the pin left memory either way")
        return Stalled(sut, peer.peerId, generation, events, uncaught, socket, flooder)
    }

    @Test
    fun `a forgotten phone that stops reading loses its session before the BYE and revocation ends within the deadline`(): Unit =
        scenario { scope, uncaught ->
            val stalled = stalledPeer(scope, uncaught)
            try {
                val startedNs = System.nanoTime()
                val revocation = scope.async { stalled.sut.revocation.revokePeer(stalled.peerId) }

                // Authority goes first: the boundary is out while the courtesy BYE is still stuck behind
                // the peer's unread bytes.
                withTimeout(RETIRE_BOUND_MS) { while (stalled.linkLosses().isEmpty()) delay(10) }
                val retiredAfterMs = (System.nanoTime() - startedNs) / 1_000_000
                assertFalse(revocation.isCompleted, "the BYE was still pending when the session was retired")
                assertNull(stalled.sut.liveAuthenticatedGeneration, "no authenticated generation survives the claim")
                val lost = stalled.linkLosses().single()
                assertEquals(LinkLossReason.BYE, lost.reason, "a deliberate end, never a blip to reconnect")
                assertEquals(stalled.generation, lost.retiredAuthGeneration, "the boundary names the session it retired")

                assertEquals(PeerRevocation.Outcome.ENDED_CONNECTION, withTimeout(REVOKE_BOUND_MS) { revocation.await() })
                val endedAfterMs = (System.nanoTime() - startedNs) / 1_000_000
                println("N2-ANDROID non-reading peer: retired after ${retiredAfterMs}ms, revokePeer returned after ${endedAfterMs}ms")
                assertTrue(endedAfterMs < REVOKE_BOUND_MS, "revokePeer took ${endedAfterMs}ms")
                assertEquals(ControlState.ENDED, stalled.sut.diagnostics.value.controlState)
                assertEquals(1, stalled.linkLosses().size, "exactly one boundary")
            } finally {
                stalled.releasePeer()
                stalled.sut.shutdown()
            }
            assertTrue(uncaught.isEmpty(), "a socket closed under the read loop's PONG must not escape it: $uncaught")
        }

    @Test
    fun `a forget that could not be persisted still revokes a phone that stops reading`(): Unit =
        scenario { scope, uncaught ->
            val stalled = stalledPeer(scope, uncaught, unwritable = true)
            try {
                val outcome = withTimeout(REVOKE_BOUND_MS) { stalled.sut.revocation.revokePeer(stalled.peerId) }
                assertEquals(PeerRevocation.Outcome.ENDED_CONNECTION, outcome, "NOT_PERSISTED is untrusted now, and revoked now")
                assertNull(stalled.sut.liveAuthenticatedGeneration)
                assertEquals(LinkLossReason.BYE, stalled.linkLosses().single().reason)
            } finally {
                stalled.releasePeer()
                stalled.sut.shutdown()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    @Test
    fun `a session shutdown racing the revocation of a phone that stops reading finishes, and so does the revocation`(): Unit =
        scenario { scope, uncaught ->
            val stalled = stalledPeer(scope, uncaught)
            try {
                val startedNs = System.nanoTime()
                val revocation = scope.async { stalled.sut.revocation.revokePeer(stalled.peerId) }
                val shutdown = scope.async { stalled.sut.shutdown() }
                withTimeout(REVOKE_BOUND_MS) {
                    shutdown.await()
                    revocation.await()
                }
                println("N2-ANDROID revoke+shutdown race: both returned after ${(System.nanoTime() - startedNs) / 1_000_000}ms")
                assertNull(stalled.sut.liveAuthenticatedGeneration)
                assertEquals(ControlState.ENDED, stalled.sut.diagnostics.value.controlState)
                assertTrue(stalled.linkLosses().size <= 1, "never two boundaries for one connection")
            } finally {
                stalled.releasePeer()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    @Test
    fun `End Session against a phone that stops reading finishes within the BYE deadline`(): Unit =
        scenario { scope, uncaught ->
            val stalled = stalledPeer(scope, uncaught)
            try {
                val startedNs = System.nanoTime()
                withTimeout(REVOKE_BOUND_MS) { stalled.sut.shutdown() }
                println("N2-ANDROID shutdown vs non-reading peer: returned after ${(System.nanoTime() - startedNs) / 1_000_000}ms")
                assertEquals(ControlState.ENDED, stalled.sut.diagnostics.value.controlState)
            } finally {
                stalled.releasePeer()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    /**
     * Production's teardown (`SessionCoordinator.retireSession`) cancels the session runtime the revocation
     * runs on, because the revocation's own `LinkLost(BYE)` moves the session to `ENDING`. Here the cancel is
     * delivered synchronously inside that emission — the earliest it could ever land. The phone being
     * forgotten is reading, so it must still receive its `BYE` and end, not see a bare close and reconnect.
     */
    @Test
    fun `a revocation cancelled by the teardown it triggers still delivers BYE to a phone that is reading`(): Unit =
        scenario { scope, uncaught ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val peerEvents: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
            scope.launch(start = CoroutineStart.UNDISPATCHED) { other.events.collect { peerEvents.add(it) } }
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            assertEquals(ForgetOutcome.FORGOTTEN, sutPeer.trustedPeers.forget(peer.peerId))

            val revocation = scope.launch(start = CoroutineStart.LAZY) { sut.revocation.revokePeer(peer.peerId) }
            scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                sut.events.first { it is ControlEvent.LinkLost }
                revocation.cancel() // inside the emission: before the BYE has been offered at all
            }
            revocation.start()
            withTimeout(REVOKE_BOUND_MS) { revocation.join() }
            assertTrue(revocation.isCancelled, "the scenario needs the revocation to have been cancelled")

            withTimeout(BOUND_MS) { while (synchronized(peerEvents) { peerEvents.none { it is ControlEvent.LinkLost } }) delay(POLL_MS) }
            val lost = synchronized(peerEvents) { peerEvents.filterIsInstance<ControlEvent.LinkLost>().first() }
            assertEquals(LinkLossReason.BYE, lost.reason, "the forgotten phone saw a bare close instead of its BYE")
            other.shutdown()
            sut.shutdown()
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    private companion object {
        const val BOUND_MS = 10_000L
        const val WEDGE_BOUND_MS = 20_000L
        const val POLL_MS = 100L
        const val PARK_POLL_MS = 1L

        /** Retirement does not wait on the network at all; this only absorbs scheduling. */
        const val RETIRE_BOUND_MS = 500L

        /** The 1 s BYE deadline, plus room for a loaded runner. Pre-fix, never. */
        const val REVOKE_BOUND_MS = 5_000L
        const val FLOODER_JOIN_MS = 10_000L
    }
}
