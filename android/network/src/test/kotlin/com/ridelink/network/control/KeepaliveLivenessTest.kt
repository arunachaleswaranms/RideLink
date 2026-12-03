package com.ridelink.network.control

import com.ridelink.core.model.SessionId
import com.ridelink.network.control.HostileHosts.PEER_HOST
import com.ridelink.network.security.TestTlsSupport
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Timeout
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * STATUS §4 problem 158 (a), ADR-031 §3: **liveness is earned by answering this side's `PING`s, once each,
 * and judging it never waits on a write.**
 *
 * Every case is a trusted phone over real TLS 1.3 with a real monotonic clock — the suite's fake clock
 * advances on every read and would let the keepalive end a session for its own reasons. PROTOCOL §1: a
 * `PING` every 2 s, the link lost after 6 s without an accepted `PONG`, so a session with no accepted
 * answer is lost within about 8 s of its last one; [LOSS_BOUND_MS] adds room for a loaded runner.
 *
 * Phase 5A's probes A1 (unsolicited `PONG`s kept a non-answering peer alive for 20 s and counting) and A2
 * (a peer that filled the send path and went silent was never detected) are the two cases that fail on
 * the unmodified sources; the replay case fails there too. The matched and delayed-but-valid cases pass
 * both before and after — they are the compatibility half of the change. Written against APIs that
 * existed before the fix, so it can be run against the unmodified sources.
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class KeepaliveLivenessTest {
    private val monotonicNowUs: () -> Long = { System.nanoTime() / 1_000 }

    private class Live(
        val sut: ControlSessionManager,
        val generation: Long,
        val events: MutableList<ControlEvent>,
        val peerSocket: ControlSocket,
        val peer: TestPeer,
        val sessionId: SessionId,
    ) {
        fun losses(): List<ControlEvent.LinkLost> = synchronized(events) { events.filterIsInstance<ControlEvent.LinkLost>() }
    }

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

    private suspend fun connect(scope: CoroutineScope): Live {
        val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        val sut =
            ControlSessionManager(
                scope = scope,
                monotonicNowUs = monotonicNowUs,
                localPeerId = sutPeer.peerId,
                channel = sutPeer.channel(),
                trustedPeers = sutPeer.trustedPeers,
                nowEpochSeconds = { TestTlsSupport.NOW_EPOCH_SECONDS },
            )
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { sut.events.collect { events.add(it) } }
        val port = sut.startListening(sutPeer.local)
        val (socket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
        val success = assertIs<HandshakeOutcome.Success>(outcome)
        withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
        return Live(sut, assertNotNull(sut.liveAuthenticatedGeneration), events, socket, peer, success.sessionId)
    }

    /** Reads every frame, hands each `PING`'s `t1` to [onPing], answers nothing itself. */
    private fun reader(
        live: Live,
        onPing: (Long) -> Unit = {},
    ) = thread(isDaemon = true, name = "reading-peer") {
        runCatching {
            runBlocking {
                while (true) {
                    val read = live.peerSocket.readFrame() as? FrameReadResult.Frame ?: break
                    if (read.envelope.type == "PING") {
                        onPing(
                            read.envelope.payload["t1_mono_us"]!!
                                .jsonPrimitive.long,
                        )
                    }
                }
            }
        }
    }

    private fun pong(
        live: Live,
        seq: SeqCounter,
        t1: Long,
    ) = ControlMessages.pong(live.peer.peerId, live.sessionId, seq.nextSeq(), monotonicNowUs(), t1, 1_000L, 1_000L)

    private suspend fun lossWithin(
        live: Live,
        boundMs: Long,
    ): Long? {
        val startedNs = System.nanoTime()
        while ((System.nanoTime() - startedNs) / 1_000_000 < boundMs) {
            if (live.losses().isNotEmpty()) return (System.nanoTime() - startedNs) / 1_000_000
            delay(POLL_MS)
        }
        return null
    }

    @Test
    fun `a peer that reads but never answers PING loses the session within the keepalive threshold`(): Unit =
        scenario { scope ->
            val live = connect(scope)
            reader(live)
            val lostAfterMs = lossWithin(live, LOSS_BOUND_MS)
            println("P141-ANDROID keepalive, never answered: LinkLost after ${lostAfterMs}ms")
            assertNotNull(lostAfterMs, "a peer that never answers PING must lose its session")
            assertEquals(LinkLossReason.NETWORK, live.losses().first().reason)
            assertNull(live.sut.liveAuthenticatedGeneration)
            live.peerSocket.close()
            live.sut.shutdown()
        }

    @Test
    fun `unsolicited PONGs do not keep a peer that never answers PING alive`(): Unit =
        scenario { scope ->
            val live = connect(scope)
            reader(live)
            val sent = AtomicInteger()
            val sender =
                scope.launch {
                    val seq = SeqCounter()
                    while (isActive) {
                        // Phase 5A probe A1's PONG: t1 = t2 = t3 = 0 answers nothing, and rtt = t4 > 0 is "plausible".
                        live.peerSocket.writeFrame(ControlMessages.pong(live.peer.peerId, live.sessionId, seq.nextSeq(), 0, 0, 0, 0))
                        sent.incrementAndGet()
                        delay(1_000)
                    }
                }
            val lostAfterMs = lossWithin(live, LOSS_BOUND_MS)
            println("P141-ANDROID keepalive, unsolicited PONGs (${sent.get()} sent): LinkLost after ${lostAfterMs}ms")
            sender.cancel()
            assertNotNull(lostAfterMs, "unsolicited PONGs kept a peer that never answers PING alive for ${LOSS_BOUND_MS}ms")
            assertEquals(LinkLossReason.NETWORK, live.losses().first().reason)
            live.peerSocket.close()
            live.sut.shutdown()
        }

    @Test
    fun `a replayed PONG proves liveness once, so a peer that stops answering is still lost`(): Unit =
        scenario { scope ->
            val live = connect(scope)
            val firstPing = AtomicReference<Long?>(null)
            reader(live) { t1 -> firstPing.compareAndSet(null, t1) }
            val seq = SeqCounter()
            val t1 = withTimeout(BOUND_MS) { while (firstPing.get() == null) delay(POLL_MS) }.let { firstPing.get()!! }
            // One genuine answer, then the same answer over and over: a duplicate, then replays.
            val genuine = pong(live, seq, t1)
            live.peerSocket.writeFrame(genuine)
            val replays = AtomicInteger()
            val replayer =
                scope.launch {
                    while (isActive) {
                        delay(500)
                        live.peerSocket.writeFrame(pong(live, seq, t1))
                        replays.incrementAndGet()
                    }
                }
            val lostAfterMs = lossWithin(live, LOSS_BOUND_MS + 2_000)
            println("P141-ANDROID keepalive, one answer then ${replays.get()} replays: LinkLost after ${lostAfterMs}ms")
            replayer.cancel()
            assertNotNull(lostAfterMs, "replaying one valid PONG kept the session alive")
            live.peerSocket.close()
            live.sut.shutdown()
        }

    @Test
    fun `matched PONGs keep the session alive`(): Unit =
        scenario { scope ->
            val live = connect(scope)
            val seen: MutableList<String> = Collections.synchronizedList(mutableListOf())
            HostileHosts.answerPings(live.peerSocket, live.peer, scope, seen, monotonicNowUs)
            assertNull(lossWithin(live, ALIVE_FOR_MS), "a peer answering every PING lost its session")
            assertEquals(live.generation, live.sut.liveAuthenticatedGeneration)
            live.peerSocket.close()
            live.sut.shutdown()
        }

    @Test
    fun `a PONG later than the keepalive waiter's timeout but inside PROTOCOL §1's threshold still keeps the session alive`(): Unit =
        scenario { scope ->
            val live = connect(scope)
            val seq = SeqCounter()
            val answered = AtomicInteger()
            reader(live) { t1 ->
                scope.launch {
                    // 2.5 s: past the keepalive waiter's own 2 s timeout, so too late to be its sample — but
                    // well inside PROTOCOL §1's 6 s, so never too late to prove the peer is alive.
                    delay(DELAYED_ANSWER_MS)
                    runCatching { live.peerSocket.writeFrame(pong(live, seq, t1)) }
                    answered.incrementAndGet()
                }
            }
            val lost = lossWithin(live, ALIVE_FOR_MS + 4_000)
            println("P141-ANDROID keepalive, every PING answered after ${DELAYED_ANSWER_MS}ms (${answered.get()} answers): lost=$lost")
            assertNull(lost, "a slow-but-live link (round trip ${DELAYED_ANSWER_MS}ms < 6 s) lost its session")
            live.peerSocket.close()
            live.sut.shutdown()
        }

    @Test
    fun `a keepalive PING stuck behind a stalled write does not stop link-loss detection`(): Unit =
        scenario { scope ->
            val live = connect(scope)
            val sent = AtomicInteger()
            val flooder =
                thread(isDaemon = true, name = "flooding-non-reader") {
                    val seq = SeqCounter()
                    runCatching {
                        while (true) {
                            runBlocking {
                                live.peerSocket.writeFrame(
                                    ControlMessages.ping(live.peer.peerId, live.sessionId, seq.nextSeq(), 1, 1),
                                )
                            }
                            sent.incrementAndGet()
                        }
                    }
                }
            // Wedged once the flood stops advancing: the SUT stopped reading, its read loop parked in a PONG write.
            var last = -1
            var stableMs = 0L
            withTimeout(WEDGE_BOUND_MS) {
                while (stableMs < STABLE_MS) {
                    delay(POLL_MS)
                    val now = sent.get()
                    stableMs = if (now == last) stableMs + POLL_MS else 0
                    last = now
                }
            }
            val lostAfterMs = lossWithin(live, LOSS_BOUND_MS)
            println("P141-ANDROID keepalive, send path wedged after ${sent.get()} PINGs: LinkLost after ${lostAfterMs}ms")
            assertNotNull(lostAfterMs, "a stalled PING write wedged link-loss detection")
            assertEquals(LinkLossReason.NETWORK, live.losses().first().reason)
            live.peerSocket.close()
            flooder.join(FLOODER_JOIN_MS)
            live.sut.shutdown()
        }

    private companion object {
        const val BOUND_MS = 10_000L
        const val POLL_MS = 50L

        /** Last accepted PONG + 6 s threshold, judged every 2 s, plus room for a loaded runner. */
        const val LOSS_BOUND_MS = 12_000L
        const val ALIVE_FOR_MS = 10_000L
        const val DELAYED_ANSWER_MS = 2_500L
        const val WEDGE_BOUND_MS = 20_000L
        const val STABLE_MS = 600L
        const val FLOODER_JOIN_MS = 10_000L
    }
}
