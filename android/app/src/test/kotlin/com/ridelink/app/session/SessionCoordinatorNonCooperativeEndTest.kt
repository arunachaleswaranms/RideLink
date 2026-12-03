package com.ridelink.app.session

import com.ridelink.core.logging.InMemoryLogSink
import com.ridelink.core.model.PeerId
import com.ridelink.core.protocol.VoiceMode
import com.ridelink.core.protocol.VoiceSignal
import com.ridelink.core.protocol.VoiceWireState
import com.ridelink.core.security.InMemoryTrustedPeerStore
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.UtcTime
import com.ridelink.core.sessionfsm.SessionEvent
import com.ridelink.core.sessionfsm.SessionStatus
import com.ridelink.network.control.ConnTiebreakGenerator
import com.ridelink.network.control.ControlEvent
import com.ridelink.network.control.ControlSessionManager
import com.ridelink.network.control.ControlState
import com.ridelink.network.control.LinkLossReason
import com.ridelink.network.control.LocalHandshakeIdentity
import com.ridelink.network.discovery.AdvertiseState
import com.ridelink.network.discovery.DiscoveryController
import com.ridelink.network.discovery.DiscoveryEvent
import com.ridelink.network.security.DeviceIdentity
import com.ridelink.network.security.IdentityIssuer
import com.ridelink.network.security.TlsControlChannel
import com.ridelink.network.security.TlsProvider
import com.ridelink.network.voice.VoiceController
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.conscrypt.Conscrypt
import org.junit.jupiter.api.Timeout
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * STATUS §4 problem 158, end to end through the **real** [SessionCoordinator] (ADR-031): Phase 5A's whole
 * chain, which it reproduced only link by link.
 *
 * 1. A trusted phone connects over real TLS 1.3 and the intercom is started (capture open, the session's
 *    local side leading the WebRTC negotiation).
 * 2. The phone stops reading. Session traffic — here, `VOICE_STATE` through the real relay — fills the send
 *    path until a write parks in the kernel.
 * 3. The rider presses PTT: the voice controller enables the outbound track and then parks its single
 *    consumer in the `VOICE_STATE` that announces it, behind the stalled write.
 * 4. The rider presses End Session.
 *
 * Before ADR-031: `retireSession` awaited capture release (which timed out — the consumer could not reach
 * `StopRequested`), then `VoiceController.shutdown()` waited for that same consumer with no bound, so the
 * control transport was never closed, authority was never retired, transfers were never told, and the
 * session never reached `IDLE`, with the microphone open and PTT's track enabled.
 *
 * After: authority is retired synchronously first, which abandons both parked writes; capture is released
 * at once; the courtesy `BYE` runs out its 1 s deadline in parallel and the socket is closed; `IDLE` follows.
 *
 * **Harness notes.** `:app` cannot see `:network`'s TLS test helpers, so the identities are built here:
 * the production certificate encoder ([IdentityIssuer]) over a JCE P-256 key, wrapped in [DeviceIdentity]
 * through its `internal` constructor by reflection (Android Keystore does not exist on a JVM), and
 * Conscrypt's TLS 1.3 under the production [TlsControlChannel] — Android's own stack, as `:network`'s tests
 * use. The peers are pre-paired — this file is about ending a session, not pairing one. The peer
 * is a real [ControlSessionManager] whose I/O dispatcher can be frozen, which is how "stops reading" is
 * made real. The phone under test's control manager runs on a clock slowed tenfold so that its keepalive
 * (which since ADR-031 §3 *does* detect this peer, ~6–8 s after it goes quiet) cannot end the session first:
 * this test is about what End does. Written against APIs that existed before the fix, so it runs — and
 * was run — against the unmodified sources.
 */
@Timeout(value = 90, unit = TimeUnit.SECONDS, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SessionCoordinatorNonCooperativeEndTest {
    private val realNowUs: () -> Long = { System.nanoTime() / 1_000 }

    /** The phone under test, wired as production wires it, connected to a trusted [peer] that can freeze. */
    private class Rig(
        val manager: ControlSessionManager,
        val coordinator: SessionCoordinator,
        val audio: FakeVoiceAudioSession,
        val fgs: FakeForegroundService,
        val controlEvents: MutableList<ControlEvent>,
        val sutTrust: InMemoryTrustedPeerStore,
        val peerId: PeerId,
        val peer: ControlSessionManager,
        val generation: Long,
    ) {
        fun boundaries(): List<ControlEvent.LinkLost> =
            synchronized(controlEvents) { controlEvents.filterIsInstance<ControlEvent.LinkLost>() }
    }

    @Test
    fun `End Session against a phone that stopped reading releases capture, retires authority and reaches IDLE without it`(): Unit =
        runBlocking {
            val uncaught: MutableList<Throwable> = Collections.synchronizedList(mutableListOf())
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, t -> uncaught.add(t) })
            val peerIo = FreezableIo()
            var rig: Rig? = null
            try {
                // 1. A trusted phone connects over real TLS; the intercom starts (capture open, this side offering).
                val live = connectedRig(scope, peerIo).also { rig = it }
                // 2. The phone stops reading; session traffic fills the send path until a write parks.
                peerIo.freeze()
                val traffic = stallSendPath(scope, live)
                // 3. PTT: the track goes live, and the VOICE_STATE announcing it parks the voice consumer.
                live.coordinator.setPushToTalkHeld(true)
                delay(PARK_MS)
                assertEquals(SessionStatus.CONNECTED, live.coordinator.state.value.status, "the scenario needs a live session")
                assertTrue(live.audio.isOpen, "the scenario needs capture open")

                // 4. End Session.
                val startedNs = System.nanoTime()
                live.coordinator.endSession()
                val authorityRetired = live.manager.liveAuthenticatedGeneration == null
                val releasedMs = withTimeoutOrNull(CAPTURE_BOUND_MS) { while (live.audio.isOpen) delay(1) }?.let { msSince(startedNs) }
                val boundaryMs =
                    withTimeoutOrNull(
                        CAPTURE_BOUND_MS,
                    ) { while (live.boundaries().isEmpty()) delay(1) }?.let { msSince(startedNs) }
                val idleMs =
                    withTimeoutOrNull(IDLE_BOUND_MS) {
                        live.coordinator.state.first { it.status == SessionStatus.IDLE }
                    }?.let { msSince(startedNs) }
                println(
                    "P141-ANDROID SessionCoordinator End vs non-reading peer: authority retired on return=$authorityRetired, " +
                        "capture released after ${releasedMs}ms, transfer/playback boundary after ${boundaryMs}ms, " +
                        "IDLE (transport closed, everything joined) after ${idleMs}ms",
                )

                assertNotNull(releasedMs, "capture was still open ${CAPTURE_BOUND_MS}ms after End Session")
                assertTrue(authorityRetired, "End Session must retire the session's authority before it returns")
                assertNotNull(boundaryMs, "transfers and playback were never told the session ended")
                assertEquals(LinkLossReason.USER_ENDED, live.boundaries().first().reason)
                assertEquals(live.generation, live.boundaries().first().retiredAuthGeneration)
                assertNotNull(idleMs, "End Session never completed: the session did not reach IDLE within ${IDLE_BOUND_MS}ms")
                assertEquals(1, live.fgs.stopCalls, "the foreground service stops once capture release is proven")
                assertEquals(ControlState.ENDED, live.manager.diagnostics.value.controlState)
                assertNotNull(live.sutTrust.byPeerId(live.peerId), "ending a session is not revoking the peer")
                traffic.join()
            } finally {
                peerIo.thaw()
                rig?.peer?.shutdown()
                scope.cancel()
                peerIo.close()
            }
            assertTrue(uncaught.isEmpty(), "$uncaught")
        }

    private suspend fun connectedRig(
        scope: CoroutineScope,
        peerIo: FreezableIo,
    ): Rig {
        val sutId = PeerId("1111111111111111") // the smaller peer_id leads (ADR-010), so it offers
        val peerId = PeerId("9999999999999999")
        val sutIdentity = identity()
        val peerIdentity = identity()
        val sutTrust = InMemoryTrustedPeerStore(listOf(trusted(peerId, peerIdentity)))
        val manager =
            ControlSessionManager(
                scope = scope,
                monotonicNowUs = { System.nanoTime() / SLOWED_CLOCK_DIVISOR },
                localPeerId = sutId,
                channel = TlsControlChannel(sutIdentity, Dispatchers.IO, ConscryptTls),
                trustedPeers = sutTrust,
                nowEpochSeconds = { System.currentTimeMillis() / 1_000 },
            )
        val controlEvents: MutableList<ControlEvent> = Collections.synchronizedList(mutableListOf())
        scope.launch(start = CoroutineStart.UNDISPATCHED) { manager.events.collect { controlEvents.add(it) } }
        val audio = FakeVoiceAudioSession()
        val fgs = FakeForegroundService()
        val discovery = PortCapturingDiscovery()
        val coordinator =
            SessionCoordinator(
                discovery = discovery,
                controlSessionManager = manager,
                localIdentity = local(sutIdentity, "phone under test"),
                scope = scope,
                logSink = InMemoryLogSink(),
                trustedPeers = sutTrust,
                environment = SessionEnvironment(realNowUs, { System.currentTimeMillis() / 1_000 }, { true }),
                foregroundService = fgs,
                buildVoiceController = { isLocalLeader ->
                    VoiceController(
                        scope = scope,
                        engine = FakeVoiceEngine(),
                        audioSession = audio,
                        transport = manager.voice, // the production wiring
                        isLocalLeader = isLocalLeader,
                        localTrackId = "ridelink-voice",
                        monotonicNowUs = realNowUs,
                    ).also { it.stopAwaitTimeoutMs = STOP_AWAIT_MS }
                },
            )
        // Discovery listens for real; the trusted peer dials in; the trust gate passes.
        coordinator.startDiscovery()
        val port = withTimeout(BOUND_MS) { discovery.port.first { it != null }!! }
        assertTrue(coordinator.applyEvent(SessionEvent.PeerSelected))
        val peer =
            ControlSessionManager(
                scope = scope,
                monotonicNowUs = realNowUs,
                localPeerId = peerId,
                channel = TlsControlChannel(peerIdentity, peerIo.dispatcher, ConscryptTls),
                trustedPeers = InMemoryTrustedPeerStore(listOf(trusted(sutId, sutIdentity))),
                nowEpochSeconds = { System.currentTimeMillis() / 1_000 },
            )
        peer.startListening(local(peerIdentity, "peer"))
        peer.connectTo(LOOPBACK, port, local(peerIdentity, "peer"))
        withTimeout(BOUND_MS) { coordinator.state.first { it.status == SessionStatus.CONNECTED } }
        val generation = assertNotNull(manager.liveAuthenticatedGeneration)
        coordinator.startIntercom()
        withTimeout(BOUND_MS) { while (!audio.isOpen) delay(POLL_MS) }
        return Rig(manager, coordinator, audio, fgs, controlEvents, sutTrust, peerId, peer, generation)
    }

    /** Sends `VOICE_STATE` through the real relay until one send has not returned for [STALL_MS]. */
    private suspend fun stallSendPath(
        scope: CoroutineScope,
        rig: Rig,
    ): kotlinx.coroutines.Job {
        val lastReturnNs = AtomicLong(System.nanoTime())
        val traffic =
            scope.launch {
                val signal = VoiceSignal.State(null, VoiceWireState.IDLE, false, VoiceMode.PTT)
                while (isActive) {
                    if (!rig.manager.voice.send(signal, rig.generation)) break
                    lastReturnNs.set(System.nanoTime())
                }
            }
        withTimeout(WEDGE_BOUND_MS) {
            while ((System.nanoTime() - lastReturnNs.get()) / 1_000_000 < STALL_MS) delay(POLL_MS)
        }
        return traffic
    }

    private fun msSince(startedNs: Long): Long = (System.nanoTime() - startedNs) / 1_000_000

    /**
     * Conscrypt's TLS 1.3 under the production channel — Android's stack, as in `:network`'s tests. Not the
     * JDK's: its `SSLSocket.shutdownOutput()` takes the record lock a stalled writer holds, so a close
     * there waits on the peer (measured during this work: ~4.8 s, until the peer's own keepalive closed its
     * end), which is a property of a TLS stack no RideLink phone runs. No exporter is needed: these peers
     * never pair.
     */
    private object ConscryptTls : TlsProvider {
        private val provider = Conscrypt.newProvider()

        override fun sslContext(
            keyManagers: Array<KeyManager>,
            trustManagers: Array<TrustManager>,
            random: SecureRandom,
        ): SSLContext = SSLContext.getInstance("TLSv1.3", provider).apply { init(keyManagers, trustManagers, random) }

        override fun exportKeyingMaterial(
            socket: SSLSocket,
            label: String,
            context: ByteArray,
            length: Int,
        ): ByteArray? = null
    }

    /** The production certificate over a JCE P-256 key; see the class doc for the reflection. */
    private fun identity(): DeviceIdentity {
        val generator = KeyPairGenerator.getInstance(DeviceIdentity.KEY_ALGORITHM)
        generator.initialize(ECGenParameterSpec(DeviceIdentity.CURVE))
        val keyPair = generator.generateKeyPair()
        val signer = Signature.getInstance(DeviceIdentity.SIGNATURE_ALGORITHM).apply { initSign(keyPair.private) }
        val certificate = IdentityIssuer.issue(keyPair.public, signer, UtcTime(System.currentTimeMillis() / 1_000 - ONE_HOUR_S))
        val password = CharArray(0)
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        keyStore.setKeyEntry(ALIAS, keyPair.private, password, arrayOf(certificate))
        // `origin/main`'s problem 122 (DIGEST_NONE) gave the constructor the alias of the one entry it presents.
        val constructor =
            DeviceIdentity::class.java.getDeclaredConstructor(
                X509Certificate::class.java,
                KeyStore::class.java,
                CharArray::class.java,
                String::class.java,
            )
        constructor.isAccessible = true
        return constructor.newInstance(certificate, keyStore, password, ALIAS)
    }

    private fun trusted(
        id: PeerId,
        identity: DeviceIdentity,
    ) = TrustedPeer(id, identity.identitySpkiSha256, "peer", 0, 0)

    private fun local(
        identity: DeviceIdentity,
        name: String,
    ) = LocalHandshakeIdentity(
        displayName = name,
        platform = "android",
        osVersion = "test",
        appVersion = "test",
        connTiebreak = ConnTiebreakGenerator.generate(),
        identitySpkiSha256 = identity.identitySpkiSha256,
    )

    /** Records the port discovery was asked to advertise — the real listener's. */
    private class PortCapturingDiscovery : DiscoveryController {
        val port = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)

        override fun advertise(
            port: Int,
            rotationIntervalMs: Long,
        ): Flow<AdvertiseState> {
            this.port.value = port
            return emptyFlow()
        }

        override fun browse(): Flow<DiscoveryEvent> = emptyFlow()
    }

    /**
     * An I/O dispatcher that can be frozen: work already running finishes (a read in progress returns its
     * frame), and nothing new runs until [thaw]. Freezing the peer's is what makes it stop reading.
     */
    private class FreezableIo : AutoCloseable {
        private val pool = Executors.newCachedThreadPool { task -> Thread(task, "peer-io").apply { isDaemon = true } }

        @Volatile
        private var gate = CountDownLatch(0)

        val dispatcher: CoroutineDispatcher =
            Executor { task ->
                pool.execute {
                    gate.await()
                    task.run()
                }
            }.asCoroutineDispatcher()

        fun freeze() {
            gate = CountDownLatch(1)
        }

        fun thaw() {
            gate.countDown()
        }

        override fun close() {
            thaw()
            pool.shutdownNow()
        }
    }

    private companion object {
        const val ALIAS = "identity"
        const val LOOPBACK = "127.0.0.1"
        const val BOUND_MS = 15_000L
        const val WEDGE_BOUND_MS = 30_000L
        const val STALL_MS = 700L
        const val PARK_MS = 300L
        const val POLL_MS = 20L
        const val STOP_AWAIT_MS = 1_000L

        /** Well inside the 1 s courtesy-BYE deadline: capture must not wait for the close it brings. */
        const val CAPTURE_BOUND_MS = 500L

        /** The 1 s BYE deadline, then every join; generous for a loaded runner. Pre-fix: never. */
        const val IDLE_BOUND_MS = 5_000L
        const val SLOWED_CLOCK_DIVISOR = 10_000L
        const val ONE_HOUR_S = 3_600L
    }
}
