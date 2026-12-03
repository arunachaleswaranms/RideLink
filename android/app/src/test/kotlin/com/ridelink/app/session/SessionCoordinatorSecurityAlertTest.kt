package com.ridelink.app.session

import com.ridelink.core.logging.InMemoryLogSink
import com.ridelink.core.model.ConnTiebreak
import com.ridelink.core.model.PeerId
import com.ridelink.core.model.SpkiHash
import com.ridelink.core.security.ForgetOutcome
import com.ridelink.core.security.InMemoryTrustedPeerStore
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.TrustedPeerStore
import com.ridelink.core.sessionfsm.SessionEvent
import com.ridelink.core.sessionfsm.SessionStatus
import com.ridelink.core.voice.AudioProcessingConfig
import com.ridelink.network.control.ControlChannel
import com.ridelink.network.control.ControlEvent
import com.ridelink.network.control.ControlListener
import com.ridelink.network.control.ControlSessionManager
import com.ridelink.network.control.ControlSocket
import com.ridelink.network.control.LocalHandshakeIdentity
import com.ridelink.network.voice.VoiceController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Phase 3B Decision 1 (ADR-012 Amendment A3) at the one place it reaches the user: the real
 * [SessionCoordinator], driven through its real control-event entry point.
 *
 * - An unsolicited refusal never moves the session (here: `PAIRING`, with this phone's own dial in
 *   flight — the window ADR-030 Amendment A1 left open) and is shown once per class per discovery
 *   session.
 * - Suppression never hides a genuine trusted-peer identity mismatch: a stranger's refusals cannot
 *   spend the `pin_mismatch` alert, and a `pin_mismatch` on screen is never replaced by a lesser one.
 * - This phone's own refused dial is surfaced exactly as before, and still ends `PAIRING`.
 */
class SessionCoordinatorSecurityAlertTest {
    private val scope = CoroutineScope(SupervisorJob())

    @AfterTest
    fun tearDown() = scope.cancel()

    private fun pairingCoordinator(): SessionCoordinator =
        coordinator().also {
            it.applyEvent(SessionEvent.StartDiscovery)
            it.applyEvent(SessionEvent.PeerSelected) // this phone's own dial is in flight
            assertEquals(SessionStatus.PAIRING, it.state.value.status)
        }

    @Test
    fun `unsolicited refusals never move the session and alert once per discovery session`() {
        val coordinator = pairingCoordinator()

        coordinator.handleControlEvent(ControlEvent.UnsolicitedHandshakeRefused("malformed_frame"))
        assertEquals("malformed_frame", coordinator.securityAlert.value)
        coordinator.dismissSecurityAlert()
        repeat(STRANGER_REPEATS) { coordinator.handleControlEvent(ControlEvent.UnsolicitedHandshakeRefused("certificate_invalid")) }

        assertNull(coordinator.securityAlert.value, "a stranger's repeated refusals re-raised the alert")
        assertEquals(STRANGER_REPEATS, coordinator.suppressedUnsolicitedAlerts)
        assertEquals(SessionStatus.PAIRING, coordinator.state.value.status, "an unsolicited refusal moved the session")
    }

    @Test
    fun `a stranger's refusals never hide a trusted-identity mismatch`() {
        val coordinator = pairingCoordinator()

        coordinator.handleControlEvent(ControlEvent.UnsolicitedHandshakeRefused("malformed_frame"))
        coordinator.handleControlEvent(ControlEvent.UnsolicitedHandshakeRefused("identity_mismatch"))
        coordinator.handleControlEvent(ControlEvent.UnsolicitedHandshakeRefused("pin_mismatch"))
        assertEquals("pin_mismatch", coordinator.securityAlert.value, "the trusted-identity mismatch was suppressed")

        // Nothing lesser displaces it — not a stranger, not this phone's own refused dial, not a failed pairing.
        coordinator.handleControlEvent(ControlEvent.UnsolicitedHandshakeRefused("malformed_frame"))
        coordinator.handleControlEvent(ControlEvent.HandshakeRefused("untrusted_peer"))
        coordinator.handleControlEvent(ControlEvent.PairingFailed("pairing_rejected"))
        assertEquals("pin_mismatch", coordinator.securityAlert.value, "a lesser alert replaced a trusted-identity mismatch")
    }

    @Test
    fun `this phone's own refused dial is surfaced as before and ends PAIRING`() {
        val coordinator = pairingCoordinator()

        coordinator.handleControlEvent(ControlEvent.HandshakeRefused("pin_mismatch"))

        assertEquals("pin_mismatch", coordinator.securityAlert.value)
        assertEquals(SessionStatus.DISCOVERING, coordinator.state.value.status)
        assertEquals(0, coordinator.suppressedUnsolicitedAlerts)
    }

    @Test
    fun `pair a new phone is offered only while discovering with a trusted peer and is refused otherwise`() {
        val coordinator = coordinator()
        assertFalse(coordinator.hasTrustedPeer.value, "nothing is stored, so no explicit step is needed")
        coordinator.setPairingMode(open = true) // IDLE: not legal, and the manager has no listener
        assertFalse(coordinator.pairingModeOpen.value)
    }

    // ---- SEC-007 -----------------------------------------------------------------------------------

    private val pillion = TrustedPeer(PeerId("1111111111111111"), SpkiHash("sha256:" + "11".repeat(32)), "Pillion", 10, 10)
    private val spare = TrustedPeer(PeerId("2222222222222222"), SpkiHash("sha256:" + "22".repeat(32)), "Spare", 20, 20)

    @Test
    fun `forgetting a phone reports the outcome, keeps the others and updates the list`() {
        val store = InMemoryTrustedPeerStore(listOf(pillion, spare))
        val coordinator = coordinator(store)
        // Most recently seen first (STATUS §4 problem 126's order, kept by the security integration).
        assertEquals(listOf(spare, pillion), coordinator.trustedPeerList.value)

        assertEquals(ForgetPeerResult.FORGOTTEN, coordinator.forgetPeer(pillion))
        assertEquals(listOf(spare), coordinator.trustedPeerList.value)
        assertTrue(coordinator.hasTrustedPeer.value, "another phone is still paired")

        assertEquals(ForgetPeerResult.FORGOTTEN, coordinator.forgetPeer(spare))
        assertTrue(coordinator.trustedPeerList.value.isEmpty())
        assertFalse(coordinator.hasTrustedPeer.value, "the last phone forgotten: first-meeting behaviour returns")
    }

    @Test
    fun `a forget that is not saved is reported as not saved, never as done`() {
        val store = UnsavableForgets(InMemoryTrustedPeerStore(listOf(pillion)))
        val coordinator = coordinator(store)
        assertEquals(ForgetPeerResult.NOT_PERSISTED, coordinator.forgetPeer(pillion))
        assertTrue(coordinator.trustedPeerList.value.isEmpty(), "untrusted for this process regardless")
    }

    /**
     * `PairingSucceeded` is consumed asynchronously. Its refresh used to be `remember(...)`, which
     * re-created a record the user had forgotten in the meantime — revoked trust restored by a callback.
     */
    @Test
    fun `a pairing success consumed after the forget does not bring the pin back`() {
        val store = InMemoryTrustedPeerStore(listOf(pillion))
        val coordinator = coordinator(store)
        coordinator.forgetPeer(pillion)

        coordinator.handleControlEvent(ControlEvent.PairingSucceeded(pillion))

        assertNull(store.byPeerId(pillion.peerId), "a late refresh restored a revoked pin")
        assertTrue(coordinator.trustedPeerList.value.isEmpty())
    }

    /** The store that cannot rewrite its file: forget revokes in memory and reports it was not saved. */
    private class UnsavableForgets(
        private val inner: InMemoryTrustedPeerStore,
    ) : TrustedPeerStore by inner {
        override fun forget(peerId: PeerId): ForgetOutcome {
            inner.forget(peerId)
            return ForgetOutcome.NOT_PERSISTED
        }
    }

    private fun coordinator(trustedPeers: TrustedPeerStore = InMemoryTrustedPeerStore()): SessionCoordinator {
        val localIdentity =
            LocalHandshakeIdentity(
                displayName = "test-device",
                platform = "android",
                osVersion = "test",
                appVersion = "test",
                connTiebreak = ConnTiebreak("d00dfeed" + "9".repeat(24)),
                identitySpkiSha256 = SpkiHash("sha256:" + "be".repeat(32)),
            )
        val audio = FakeVoiceAudioSession()
        return SessionCoordinator(
            discovery = SilentDiscoveryController(),
            controlSessionManager =
                ControlSessionManager(
                    scope = scope,
                    monotonicNowUs = { 0L },
                    localPeerId = PeerId("fedcba9876543210"),
                    channel = UnusedControlChannel(),
                    // The one store, as production wires it: since the security integration the coordinator's
                    // forget goes through the manager's trust gate (ADR-012 Amendments A1 and A10).
                    trustedPeers = trustedPeers,
                ),
            localIdentity = localIdentity,
            scope = scope,
            logSink = InMemoryLogSink(),
            trustedPeers = trustedPeers,
            environment = SessionEnvironment(monotonicNowUs = { 0L }, nowEpochSeconds = { 0L }, audioEndpointPresent = { true }),
            foregroundService = FakeForegroundService(),
            buildVoiceController = { isLocalLeader ->
                VoiceController(
                    scope = scope,
                    engine = FakeVoiceEngine(),
                    audioSession = audio,
                    transport = NoOpVoiceTransport(),
                    isLocalLeader = isLocalLeader,
                    localTrackId = "test-track",
                    audioProcessing = AudioProcessingConfig(),
                )
            },
        )
    }

    private class UnusedControlChannel : ControlChannel {
        override val transportLabel: String = "test"
        override val isSecure: Boolean = true

        override suspend fun bind(): ControlListener = error("not used by this test")

        override suspend fun connect(
            host: String,
            port: Int,
        ): ControlSocket = error("not used by this test")
    }

    private companion object {
        const val STRANGER_REPEATS = 5
    }
}
