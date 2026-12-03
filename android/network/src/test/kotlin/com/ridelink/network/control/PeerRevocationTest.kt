package com.ridelink.network.control

import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.security.ForgetOutcome
import com.ridelink.core.security.InMemoryTrustedPeerStore
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.TrustedPeerStore
import com.ridelink.network.control.HostileHosts.PEER_HOST
import com.ridelink.network.security.TestTlsSupport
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * SEC-007 — revoking a trusted phone (ADR-012 Amendment A4). Real TLS 1.3 between real identities;
 * the SUT is the phone whose user taps Forget.
 *
 * The user's action is two steps in production (`SessionCoordinator.forgetPeer`): the store forgets the
 * pin, then [PeerRevocation.revokePeer] ends whatever that phone still holds. Each test performs
 * both in that order. What must hold:
 *
 * - a connected forgotten phone loses its authenticated session at once, on both sides, as a deliberate
 *   end (no reconnect), and the authenticated generation is gone — which is what retires bulk tokens;
 * - a forgotten phone can never authenticate silently again: with another phone still paired it is
 *   refused, and with none it is offered the six digits — never a silent connect;
 * - a pin decided during the handshake cannot take the slot after the user forgot it (promotion re-proves it);
 * - legitimate recovery is six-digit pairing, which writes a fresh pin;
 * - a forget that ends nothing (a phone that owns nothing here) changes no session.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PeerRevocationTest {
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

        fun <T> all(type: Class<T>): List<T> = synchronized(events) { events.filterIsInstance(type) }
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

    private suspend fun awaitCount(
        recorded: Recorded,
        atLeast: Int = 1,
        predicate: (ControlEvent) -> Boolean,
    ) = withTimeout(BOUND_MS) { while (recorded.count(predicate) < atLeast) delay(POLL_MS) }

    /** What production's forget does: the store first, then the manager. */
    private suspend fun forget(
        sut: ControlSessionManager,
        store: TrustedPeerStore,
        peerId: PeerId,
    ): PeerRevocation.Outcome {
        assertEquals(ForgetOutcome.FORGOTTEN, store.forget(peerId))
        return sut.revocation.revokePeer(peerId)
    }

    @Test
    fun `forgetting the connected phone ends its session on both phones and it cannot reconnect`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            sutPeer.trust(TestSessions.unpairedPeer("3333333333333333")) // another phone stays paired
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val peerRecorded = Recorded(other, scope)
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)
            sut.awaitState(ControlState.CONNECTED)
            val generation = assertNotNull(sut.liveAuthenticatedGeneration)

            assertEquals(
                PeerRevocation.Outcome.ENDED_CONNECTION,
                forget(sut, sutPeer.trustedPeers, peer.peerId),
                "a connected forgotten phone must be ended",
            )

            awaitCount(recorded) { it is ControlEvent.LinkLost }
            val lost = recorded.all(ControlEvent.LinkLost::class.java).single()
            assertEquals(LinkLossReason.BYE, lost.reason, "a revocation is a deliberate end, never a link blip to reconnect")
            assertEquals(generation, lost.retiredAuthGeneration, "the boundary names the session it retired")
            assertNull(sut.liveAuthenticatedGeneration, "no authenticated generation survives — bulk tokens die with it")
            awaitCount(peerRecorded) { it is ControlEvent.LinkLost && it.reason == LinkLossReason.BYE }

            // The forgotten phone dials again in this lifetime, and in a fresh one: never a silent connect.
            other.connectTo(PEER_HOST, port, peer.freshLocal())
            delay(SETTLE_MS)
            sut.shutdown()
            val freshPort = sut.startListening(sutPeer.freshLocal())
            other.connectTo(PEER_HOST, freshPort, peer.freshLocal())
            delay(SETTLE_MS)
            assertEquals(1, recorded.count { it is ControlEvent.PeerTrusted }, "the forgotten phone authenticated again")
            assertEquals(1, recorded.count { it is ControlEvent.Connected })
            assertEquals(0, recorded.count { it is ControlEvent.PairingRequired }, "another phone is paired: no prompt by default")
            assertNotNull(sutPeer.trustedPeers.byPeerId(PeerId("3333333333333333")), "the other paired phone was untouched")
            other.shutdown()
            sut.shutdown()
        }

    @Test
    fun `forgetting the last phone restores first meeting, and re-pairing needs the six digits`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)
            sut.awaitState(ControlState.CONNECTED)
            val oldPin = sutPeer.trustedPeers.byPeerId(peer.peerId)!!.identitySpkiSha256

            assertEquals(PeerRevocation.Outcome.ENDED_CONNECTION, forget(sut, sutPeer.trustedPeers, peer.peerId))
            awaitCount(recorded) { it is ControlEvent.LinkLost }
            assertTrue(sutPeer.trustedPeers.all().isEmpty())

            // Both users forget, as the UI tells them to, and pair again from a fresh discovery session.
            peer.trustedPeers.forget(sutPeer.peerId)
            sut.shutdown()
            other.shutdown()
            val freshPort = sut.startListening(sutPeer.freshLocal())
            other.startListening(peer.freshLocal())
            other.connectTo(PEER_HOST, freshPort, peer.freshLocal())

            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
            withTimeout(BOUND_MS) { other.pairingPrompt.first { it != null } }
            assertTrue(sutPeer.trustedPeers.all().isEmpty(), "nothing is trusted before both users confirm")
            assertEquals(1, recorded.count { it is ControlEvent.Connected }, "no silent reconnect")
            sut.confirmPairing(accepted = true)
            other.confirmPairing(accepted = true)
            awaitCount(recorded, atLeast = 2) { it is ControlEvent.Connected }
            assertEquals(oldPin, sutPeer.trustedPeers.byPeerId(peer.peerId)?.identitySpkiSha256, "a fresh pin for the same key")
            other.shutdown()
            sut.shutdown()
        }

    @Test
    fun `a forgotten phone that still trusts this one is offered six digits, never a silent connect`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            sutPeer.trustedPeers.forget(peer.peerId) // forgotten here only; the other phone still trusts us
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)

            withTimeout(BOUND_MS) { sut.pairingPrompt.first { it != null } }
            delay(SETTLE_MS)
            assertEquals(0, recorded.count { it is ControlEvent.PeerTrusted || it is ControlEvent.Connected })
            assertTrue(sutPeer.trustedPeers.all().isEmpty(), "nothing was written without the six digits")
            other.shutdown()
            sut.shutdown()
        }

    /**
     * The pin is decided in `HELLO`; promotion follows a 300 ms grace period. A user who forgets the phone
     * inside that window must win. The store answers the handshake's lookup with the pin and every later
     * lookup without it — exactly what a forget between the two does.
     */
    @Test
    fun `a pin forgotten between the handshake and promotion cannot take the slot`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val store = ForgottenAfterFirstLookup(sutPeer.trustedPeers)
            val sut =
                ControlSessionManager(
                    scope = scope,
                    monotonicNowUs = monotonicNowUs,
                    localPeerId = sutPeer.peerId,
                    channel = sutPeer.channel(),
                    trustedPeers = store,
                    nowEpochSeconds = { TestTlsSupport.NOW_EPOCH_SECONDS },
                    pairingTimings = PairingTimings(),
                )
            val other = peer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)

            withTimeout(BOUND_MS) { while (store.lookups.get() < 2) delay(POLL_MS) }
            delay(SETTLE_MS)
            assertEquals(0, recorded.count { it is ControlEvent.PeerTrusted }, "a stale pin decision took the slot")
            assertEquals(0, recorded.count { it is ControlEvent.Connected })
            assertNull(sut.liveAuthenticatedGeneration)
            assertTrue(sut.refusedCandidates >= 1, "the refusal was not counted")
            other.shutdown()
            sut.shutdown()
        }

    /**
     * While the owner's link is down there is no connection to end; the lifetime is reported so the
     * coordinator ends the session as a user's End does (`SessionCoordinator.forgetPeer` -> `endSession()`),
     * and meanwhile the forgotten phone's reconnect is refused.
     */
    @Test
    fun `forgetting the phone that owns a reconnecting session reports it and refuses its reconnect`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            val socket = peer.channel().connect(PEER_HOST, port)
            val outcome =
                ControlHandshake.performAsInitiator(socket, peer.peerId, SeqCounter(), monotonicNowUs, peer.local, peer.trustedPeers)
            assertIs<HandshakeOutcome.Success>(outcome)
            sut.awaitState(ControlState.CONNECTED)
            socket.close() // the link drops without a BYE
            sut.awaitState(ControlState.RECONNECTING)
            awaitCount(recorded) { it is ControlEvent.LinkLost }

            assertEquals(PeerRevocation.Outcome.OWNS_LIFETIME, forget(sut, sutPeer.trustedPeers, peer.peerId))

            // The forgotten phone comes back on its own reconnect: refused, never authenticated again.
            val retry = peer.channel().connect(PEER_HOST, port)
            ControlHandshake.performAsInitiator(retry, peer.peerId, SeqCounter(), monotonicNowUs, peer.freshLocal(), peer.trustedPeers)
            delay(SETTLE_MS)
            assertEquals(1, recorded.count { it is ControlEvent.PeerTrusted }, "the forgotten owner re-authenticated")
            assertEquals(1, recorded.count { it is ControlEvent.Connected })
            assertNull(sut.liveAuthenticatedGeneration)
            retry.close()
            sut.shutdown()
        }

    @Test
    fun `forgetting a phone that owns nothing here leaves the session alone`() =
        scenario { scope ->
            val (sutPeer, peer) = TestSessions.pairedPeers("1111111111111111", "9999999999999999")
            val absent = PeerId("4444444444444444")
            sutPeer.trustedPeers.remember(
                TrustedPeer(absent, SpkiHash("sha256:" + "44".repeat(32)), "old", 1, 1),
            )
            val sut = sutPeer.manager(scope, monotonicNowUs)
            val other = peer.manager(scope, monotonicNowUs)
            val recorded = Recorded(sut, scope)
            val port = sut.startListening(sutPeer.local)
            other.startListening(peer.local)
            other.connectTo(PEER_HOST, port, peer.local)
            sut.awaitState(ControlState.CONNECTED)

            assertEquals(
                PeerRevocation.Outcome.NOTHING,
                forget(sut, sutPeer.trustedPeers, absent),
                "nothing of that phone's is here to end",
            )
            delay(SETTLE_MS)
            assertEquals(0, recorded.count { it is ControlEvent.LinkLost })
            assertNotNull(sut.liveAuthenticatedGeneration, "the connected phone's session is untouched")
            assertNotNull(sutPeer.trustedPeers.byPeerId(peer.peerId))
            other.shutdown()
            sut.shutdown()
        }

    /** A forget landing between the handshake's pin lookup and promotion's. */
    private class ForgottenAfterFirstLookup(
        private val inner: InMemoryTrustedPeerStore,
    ) : TrustedPeerStore by inner {
        val lookups = AtomicInteger(0)

        override fun byPeerId(peerId: PeerId): TrustedPeer? = if (lookups.incrementAndGet() == 1) inner.byPeerId(peerId) else null
    }

    private companion object {
        const val BOUND_MS = 10_000L
        const val POLL_MS = 20L
        const val SETTLE_MS = 1_500L
    }
}
