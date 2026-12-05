package com.ridelink.network.control

import com.ridelink.core.security.ForgetOutcome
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
import java.lang.management.ManagementFactory
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * STATUS §4 problem 167, ADR-031 Amendment A1: **once End Session has retired local authority, nothing may
 * reactivate the session or create anything the session owns** — no pairing prompt, no read loop, no
 * keepalive, no clock-sync loop, no `PeerTrusted`/`Connected`, no reconnect ladder.
 *
 * ADR-031 §1 latched the listening lifetime and re-proved the latch once, at the top of `promote`'s slot
 * decision. A promotion already past that point carried on regardless — publishing, launching and
 * activating after End Session had stopped and cancelled everything it could see. Each test here holds a
 * real promotion (real TLS 1.3, real identity keys, real monotonic clock) at one exact point
 * ([LifecycleProbe]) while End Session runs on another thread, then releases it. No sleeps decide an
 * ordering: the hold is a latch, and End Session's thread is observed either finished or blocked on the
 * lifetime's fence before the hold is released. Timings are printed with a `P167-ANDROID` prefix.
 */
@Timeout(value = 180, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PromotionShutdownRaceTest {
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
        fun snapshot(): List<ControlEvent> = synchronized(list) { list.toList() }

        fun mark(): Int = synchronized(list) { list.size }

        fun since(mark: Int): List<ControlEvent> = synchronized(list) { list.drop(mark) }

        /**
         * Waits until the collector has appended an event matching [predicate] — one production has already
         * emitted — so a [mark] taken afterwards really is "after it" (STATUS §4 problem 172). The collector
         * appends on `Dispatchers.IO`, so an event emitted before a probe hold can still be in flight to this
         * list when the hold is reached; a mark taken then counts it as following End Session.
         */
        suspend fun awaitObserved(predicate: (ControlEvent) -> Boolean) =
            withTimeout(BOUND_MS) { while (synchronized(list) { list.none(predicate) }) delay(1) }
    }

    private fun observe(
        scope: CoroutineScope,
        manager: ControlSessionManager,
    ): Events {
        val events: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { manager.events.collect { events.add(it) } }
        return Events(events)
    }

    /** Blocks the first thread to reach [at] until [release]; every other probe point passes straight through. */
    private class Hold(
        private val at: LifecycleProbe,
    ) {
        private val reached = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val armed = AtomicBoolean(true)

        val probe: (LifecycleProbe) -> Unit = { point ->
            if (point == at && armed.compareAndSet(true, false)) {
                reached.countDown()
                released.await(HOLD_BOUND_MS, TimeUnit.MILLISECONDS)
            }
        }

        fun awaitReached() = assertTrue(reached.await(HOLD_BOUND_MS, TimeUnit.MILLISECONDS), "the promotion never reached $at")

        fun release() = released.countDown()
    }

    /**
     * End Session on its own thread, returned once that thread has either finished or is blocked entering the
     * listening lifetime's fence — the only two places it can be while a promotion is held. Which one is the
     * finding: before the fix nothing ever blocked it, so it returned while the held promotion was still going
     * to register work; after it, a promotion held *inside* the fence holds End Session until it has finished
     * registering, and End Session then cancels what it registered.
     */
    private fun endSessionWhileHeld(sut: ControlSessionManager): Thread {
        val ender = thread(name = "end-session") { sut.beginShutdown() }
        val threads = ManagementFactory.getThreadMXBean()
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(HOLD_BOUND_MS)
        while (System.nanoTime() < deadline) {
            if (ender.state == Thread.State.TERMINATED) return ender
            val blockedOn = threads.getThreadInfo(ender.id)?.takeIf { it.threadState == Thread.State.BLOCKED }?.lockName
            if (blockedOn?.contains(ListeningLifetime::class.java.simpleName) == true) return ender
            Thread.sleep(1)
        }
        error("End Session neither finished nor blocked on the lifetime's fence: ${ender.state}")
    }

    /**
     * Events are collected on another coroutine, after `diagnostics` already reads CONNECTED: waits for the first
     * `Connected` since [mark], lets any further one arrive, and returns how many there were.
     */
    private suspend fun awaitConnects(
        events: Events,
        mark: Int,
    ): Int {
        withTimeout(BOUND_MS) { while (events.since(mark).none { it is ControlEvent.Connected }) delay(1) }
        delay(SETTLE_MS)
        return events.since(mark).count { it is ControlEvent.Connected }
    }

    private fun Events.afterEnd(mark: Int) = since(mark).filter { it !is ControlEvent.LinkLost }

    private fun msSince(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000

    /** No session-owned work survives a completed shutdown (CLAUDE.md rule 21: joining is the proof). */
    private fun assertNothingSurvives(
        sut: ControlSessionManager,
        label: String,
    ) {
        assertFalse(sut.keepalive.keepaliveRunning, "$label: a keepalive outlived shutdown")
        assertFalse(sut.keepalive.clockSyncRunning, "$label: a clock-sync loop outlived shutdown")
        assertEquals(0, sut.keepalive.heldPings, "$label: a PING outlived shutdown")
        assertEquals(0, sut.keepalive.pendingWaiters, "$label: a clock waiter outlived shutdown")
        assertNull(sut.liveAuthenticatedGeneration, "$label: authority outlived shutdown")
        assertTrue(sut.pairingPrompt.value == null, "$label: a pairing prompt outlived shutdown") // never printed: it carries six digits
        assertNull(sut.activeSocket, "$label: a connection outlived shutdown")
    }

    private suspend fun timedShutdown(
        sut: ControlSessionManager,
        label: String,
    ): Long {
        val startedNs = System.nanoTime()
        withTimeout(SHUTDOWN_BOUND_MS) { sut.shutdown() }
        return msSince(startedNs).also { println("P167-ANDROID $label: shutdown() complete after ${it}ms") }
    }

    /** The peer side's view: the SUT closed the connection (a courtesy `BYE`, if any, is read past). */
    private suspend fun assertClosedByPeer(socket: ControlSocket) {
        withTimeout(BOUND_MS) {
            while (true) {
                val read = socket.readFrame()
                if (read !is FrameReadResult.Frame) break
            }
        }
        socket.close()
    }

    // ---- End before the promotion registers anything --------------------------------------------------------

    @Test
    fun `End Session after a trusted promotion took the slot, before it registered anything, leaves nothing behind`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_DECIDED)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()

            val mark = events.mark()
            val ender = endSessionWhileHeld(sut)
            hold.release()
            ender.join()
            delay(SETTLE_MS)

            assertEquals(emptyList(), events.afterEnd(mark), "nothing may be announced for a lifetime End Session retired")
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState, "a retired promotion may not rewrite ENDED")
            assertFalse(sut.keepalive.keepaliveRunning, "End Session's lifetime may not gain a keepalive after it")
            assertNull(sut.liveAuthenticatedGeneration)
            timedShutdown(sut, "End before registration (trusted)")
            assertNothingSurvives(sut, "trusted, held after the slot decision")
            assertClosedByPeer(peerSocket)

            // A later legitimate session is untouched by the stale one.
            sut.lifecycleProbe = null
            val again = sut.startListening(sutPeer.local)
            val (fresh, freshOutcome) = HostileHosts.helloAs(peer, again, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(freshOutcome)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            assertEquals(1L, sut.liveAuthenticatedGeneration, "the stale promotion authenticated nothing, ever")
            assertEquals(1, awaitConnects(events, 0), "one Connected, the legitimate session's")
            timedShutdown(sut, "legitimate session after a retired promotion")
            assertNothingSurvives(sut, "legitimate successor")
            fresh.close()
        }

    @Test
    fun `End Session after a pairing promotion took the slot never publishes a prompt or a PairingRequired`(): Unit =
        scenario { scope ->
            val sutPeer = TestSessions.unpairedPeer("1111111111111111")
            val peer = TestSessions.unpairedPeer("9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_DECIDED)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()

            val mark = events.mark()
            val ender = endSessionWhileHeld(sut)
            hold.release()
            ender.join()
            delay(SETTLE_MS)

            assertEquals(emptyList(), events.afterEnd(mark), "no PairingRequired for a lifetime End Session retired")
            assertTrue(sut.pairingPrompt.value == null, "no six digits on screen after End Session") // never printed: it carries six digits
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            assertFalse(sut.keepalive.keepaliveRunning)
            timedShutdown(sut, "End before registration (pairing)")
            assertNothingSurvives(sut, "pairing, held after the slot decision")
            assertClosedByPeer(peerSocket)
        }

    // ---- End during registration ----------------------------------------------------------------------------

    @Test
    fun `End Session during a trusted promotion's registration cancels the read loop and keepalive it registered`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_REGISTERING)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()

            val mark = events.mark()
            val ender = endSessionWhileHeld(sut)
            val endedFirst = ender.state == Thread.State.TERMINATED
            hold.release()
            ender.join()
            assertKeepaliveNeverSeenAfterEnd(sut)
            delay(SETTLE_MS)

            val after = events.since(mark)
            if (endedFirst) {
                assertEquals(emptyList(), after, "End Session won the race: nothing may follow it")
            } else {
                // The registration won: it completed — authenticating — before End Session could retire the
                // lifetime, and End Session then retired exactly what it had created, announcing it once.
                assertEquals(
                    listOf(ControlEvent.PeerTrusted::class, ControlEvent.Connected::class, ControlEvent.LinkLost::class),
                    after.map { it::class },
                    "a registration that completed first is a real session, ended by the one boundary",
                )
                assertEquals(LinkLossReason.USER_ENDED, (after.last() as ControlEvent.LinkLost).reason)
            }
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            assertNull(sut.liveAuthenticatedGeneration)
            timedShutdown(sut, "End during registration (trusted)")
            assertNothingSurvives(sut, "trusted, held inside registration")
            assertClosedByPeer(peerSocket)
        }

    @Test
    fun `End Session during a pairing promotion's registration cancels the read loop and keepalive it registered`(): Unit =
        scenario { scope ->
            val sutPeer = TestSessions.unpairedPeer("1111111111111111")
            val peer = TestSessions.unpairedPeer("9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_REGISTERING)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()
            // `beginPairing` emitted this before registration reached the hold, i.e. before End Session: wait for
            // the collector to have it, so the mark below excludes it (STATUS §4 problem 172).
            events.awaitObserved { it is ControlEvent.PairingRequired }

            val mark = events.mark()
            val ender = endSessionWhileHeld(sut)
            hold.release()
            ender.join()
            assertKeepaliveNeverSeenAfterEnd(sut)
            delay(SETTLE_MS)

            assertEquals(emptyList(), events.afterEnd(mark), "an unauthenticated pairing ends without a boundary event")
            // Never printed: the prompt carries six digits.
            assertTrue(sut.pairingPrompt.value == null, "End Session cleared the six digits and nothing re-published them")
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            timedShutdown(sut, "End during registration (pairing)")
            assertNothingSurvives(sut, "pairing, held inside registration")
            assertClosedByPeer(peerSocket)
        }

    /**
     * Polls briefly for a keepalive running after End Session has returned. Before the fix a held registration
     * started one *after* End Session had stopped the keepalive, and only a read loop's own link-loss handling
     * could stop it again — usually within milliseconds, which is why this polls rather than sampling once.
     */
    private suspend fun assertKeepaliveNeverSeenAfterEnd(sut: ControlSessionManager) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(KEEPALIVE_WATCH_MS)
        while (System.nanoTime() < deadline) {
            assertFalse(sut.keepalive.keepaliveRunning, "a keepalive was started for a lifetime End Session had retired")
            delay(1)
        }
    }

    // ---- End after registration: the late activation ---------------------------------------------------------

    /**
     * The sharpest form: the authenticated record is installed and End Session runs before `Connected` and the
     * clock loop. Before the fix End Session retired the record, announced `LinkLost(USER_ENDED)` and stopped the
     * keepalive — and the activation then announced `Connected` *after* that boundary, rewrote ENDED to
     * CONNECTED and started a clock-sync loop that nothing would ever stop, so `shutdown()` never returned.
     * The peer here completes `HELLO` and then never reads another byte.
     */
    @Test
    fun `End Session during activation of a peer that stopped reading ends the session it activated, and nothing leaks`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.ACTIVATION_INSTALLED)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()

            val startedNs = System.nanoTime()
            val ender = endSessionWhileHeld(sut)
            hold.release()
            ender.join()
            val endReturnedUs = (System.nanoTime() - startedNs) / 1_000
            assertNull(sut.liveAuthenticatedGeneration, "authority is retired once End Session has returned")
            delay(SETTLE_MS)

            val kinds = events.snapshot().map { it::class }
            assertEquals(
                listOf(ControlEvent.PeerTrusted::class, ControlEvent.Connected::class, ControlEvent.LinkLost::class),
                kinds,
                "Connected may never follow the boundary that ended it",
            )
            val loss = events.snapshot().last() as ControlEvent.LinkLost
            assertEquals(LinkLossReason.USER_ENDED, loss.reason)
            assertEquals((events.snapshot()[1] as ControlEvent.Connected).authGeneration, loss.retiredAuthGeneration)
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState, "a late activation may not rewrite ENDED")
            assertFalse(sut.keepalive.clockSyncRunning, "End Session stopped the clock loop the activation started")
            val totalMs = timedShutdown(sut, "End during activation, peer not reading")
            println("P167-ANDROID End during activation: End Session returned after ${endReturnedUs}us (incl. hold release)")
            assertTrue(totalMs < SHUTDOWN_BOUND_MS)
            assertNothingSurvives(sut, "held inside activation")
            peerSocket.close()
        }

    // ---- Races with the other two ways a lifetime ends --------------------------------------------------------

    @Test
    fun `End Session and a transport failure racing a decided promotion leave no boundary, prompt or loop`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_DECIDED)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()

            peerSocket.close() // the transport fails
            val ender = endSessionWhileHeld(sut)
            hold.release()
            ender.join()
            delay(SETTLE_MS)

            assertEquals(emptyList(), events.snapshot(), "nothing was authenticated, so nothing may be announced")
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            timedShutdown(sut, "End + transport failure before registration")
            assertNothingSurvives(sut, "transport failure race")
        }

    @Test
    fun `End Session and a revocation racing a decided promotion leave the peer revoked and nothing running`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_DECIDED)
            sut.lifecycleProbe = hold.probe
            val port = sut.startListening(sutPeer.local)
            val (peerSocket, outcome) = HostileHosts.helloAs(peer, port, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(outcome)
            hold.awaitReached()

            // SEC-007's order: the pin leaves the store first, then what the peer holds is ended.
            assertEquals(ForgetOutcome.FORGOTTEN, sutPeer.trustedPeers.forget(peer.peerId))
            val revoked = scope.launch { sut.revocation.revokePeer(peer.peerId) }
            val ender = endSessionWhileHeld(sut)
            withTimeout(BOUND_MS) { revoked.join() }
            hold.release()
            ender.join()
            delay(SETTLE_MS)

            assertEquals(emptyList(), events.snapshot().filter { it !is ControlEvent.LinkLost }, "a revoked peer is never trusted again")
            assertNull(sutPeer.trustedPeers.byPeerId(peer.peerId), "revocation is real")
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState)
            timedShutdown(sut, "End + revocation before registration")
            assertNothingSurvives(sut, "revocation race")
            assertClosedByPeer(peerSocket)
        }

    // ---- A stale promotion and a successor lifetime ----------------------------------------------------------

    /**
     * A promotion begun under listening lifetime L1, still held when L1 ends and L2 begins. The boolean latch
     * this replaced was reset by L2's `startListening`, so the stale promotion read L2 as live, took L2's slot
     * and authenticated L1's connection in it. The captured lifetime is what refuses it now.
     */
    @Test
    fun `a promotion begun in an ended lifetime cannot take a successor lifetime's slot`(): Unit =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            val hold = Hold(LifecycleProbe.PROMOTION_ENTERED)
            sut.lifecycleProbe = hold.probe
            val first = sut.startListening(sutPeer.local)
            val (stale, staleOutcome) = HostileHosts.helloAs(peer, first, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(staleOutcome)
            hold.awaitReached()

            sut.beginShutdown()
            timedShutdown(sut, "L1 ended with a promotion held")
            val second = sut.startListening(sutPeer.local)
            val mark = events.mark()
            hold.release()
            delay(SETTLE_MS)

            assertEquals(emptyList(), events.since(mark), "L1's promotion may announce nothing in L2")
            assertNull(sut.activeSocket, "L1's promotion may not occupy L2's slot")
            assertNull(sut.liveAuthenticatedGeneration)
            assertClosedByPeer(stale)

            // L2's own, legitimate session authenticates normally, with a generation L1 never spent.
            val (fresh, freshOutcome) = HostileHosts.helloAs(peer, second, PEER_HOST, monotonicNowUs)
            assertIs<HandshakeOutcome.Success>(freshOutcome)
            withTimeout(BOUND_MS) { sut.diagnostics.first { it.controlState == ControlState.CONNECTED } }
            assertEquals(1L, sut.liveAuthenticatedGeneration)
            assertEquals(1, awaitConnects(events, mark), "one Connected in L2, its own session's")
            timedShutdown(sut, "L2 legitimate session")
            assertNothingSurvives(sut, "successor lifetime")
            fresh.close()
        }

    // ---- Reconnect callbacks ---------------------------------------------------------------------------------

    @Test
    fun `a reconnect admitted as End Session runs is stopped by it, and no attempt is ever made`(): Unit =
        scenario { scope ->
            val (sutPeer, _) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val events = observe(scope, sut)
            sut.startListening(sutPeer.local)
            val hold = Hold(LifecycleProbe.RECONNECT_ADMITTED)
            sut.lifecycleProbe = hold.probe
            val reconnecting = thread(name = "reconnect") { sut.beginReconnect(sutPeer.local, PEER_HOST, UNUSED_PORT) }
            hold.awaitReached()

            val ender = endSessionWhileHeld(sut)
            hold.release()
            ender.join()
            reconnecting.join()
            delay(LADDER_SETTLE_MS) // past the first rung (0.5 s ± 20 %)

            assertEquals(0, sut.reconnectCount, "no rung of a ladder End Session retired may run")
            assertEquals(emptyList(), events.snapshot())
            assertEquals(ControlState.ENDED, sut.diagnostics.value.controlState, "a retired reconnect may not rewrite ENDED")
            timedShutdown(sut, "End during reconnect admission")
            assertNothingSurvives(sut, "reconnect admission")
        }

    // ---- The keepalive's own ownership ----------------------------------------------------------------------

    /**
     * The `PING` ledger and both loops belong to one connection. A clock loop started for a connection the
     * keepalive no longer serves — after [ControlKeepalive.stop], or for a different socket — used to launch
     * anyway and issue `PING`s into the ledger the boundary had just cleared.
     */
    @Test
    fun `the keepalive starts no clock loop and holds no PING for a connection it does not serve`(): Unit =
        scenario { scope ->
            val writes = AtomicInteger()
            val keepalive =
                ControlKeepalive(
                    scope = scope,
                    monotonicNowUs = monotonicNowUs,
                    clock = SessionClockTracker(),
                    writePing = { _, _ -> writes.incrementAndGet() },
                    onSilent = {},
                    onRttMs = {},
                    onWindow = {},
                )
            val a = placeholderSocket()
            val b = placeholderSocket()
            keepalive.startKeepalive(a)
            keepalive.startClockSync(b)
            delay(SETTLE_MS)
            assertFalse(keepalive.clockSyncRunning, "a clock loop for a socket the keepalive does not serve")
            assertEquals(0, keepalive.heldPings)

            keepalive.stop()
            keepalive.startClockSync(a)
            delay(SETTLE_MS)
            assertFalse(keepalive.clockSyncRunning, "a clock loop started after the connection's boundary")
            assertEquals(0, keepalive.heldPings, "no PING held for an ended connection")
            assertEquals(0, writes.get(), "no PING written for one")

            keepalive.startKeepalive(a)
            keepalive.startClockSync(a)
            withTimeout(BOUND_MS) { while (writes.get() == 0) delay(1) }
            assertTrue(keepalive.clockSyncRunning, "the connection it does serve gets its clock loop")
            keepalive.stop()
            withTimeout(BOUND_MS) { keepalive.awaitStopped() }
            assertEquals(0, keepalive.heldPings)
            a.close()
            b.close()
        }

    /** A real, connected [ControlSocket] that nothing is written to. */
    private fun placeholderSocket(): ControlSocket {
        val server = ServerSocket(0)
        val client = Socket(PEER_HOST, server.localPort)
        server.accept()
        server.close()
        return ControlSocket(client, isInitiator = true, ioDispatcher = Dispatchers.IO, security = null)
    }

    private companion object {
        const val BOUND_MS = 10_000L
        const val HOLD_BOUND_MS = 30_000L
        const val SETTLE_MS = 300L
        const val KEEPALIVE_WATCH_MS = 300L

        /** Well under the 6 s keepalive verdict a leaked keepalive would hold `shutdown()` for. */
        const val SHUTDOWN_BOUND_MS = 3_000L
        const val LADDER_SETTLE_MS = 2_000L
        const val UNUSED_PORT = 9
    }
}
