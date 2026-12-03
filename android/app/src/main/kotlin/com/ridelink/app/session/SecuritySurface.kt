package com.ridelink.app.session

import com.ridelink.core.security.SecurityAlertGate
import com.ridelink.core.security.TrustedPeer
import com.ridelink.core.security.TrustedPeerStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What the security UI shows: the one security alert on screen (ADR-012 Amendment A3) and whether a
 * trusted peer is stored, which decides whether "Pair a new phone" exists at all (ADR-030 Amendment
 * A2). Extracted from [SessionCoordinator] for the reason `config/detekt/detekt.yml` gives every such
 * extraction; the coordinator still decides *which* event reaches it, and every decision about *what*
 * is shown is the pure, vector-pinned [SecurityAlertGate]'s.
 *
 * Thread-safe: control events and UI dismissals arrive on different threads.
 */
internal class SecuritySurface(
    private val trustedPeers: TrustedPeerStore,
) {
    private val lock = Any()

    /** Guarded by [lock]. */
    private val gate = SecurityAlertGate()

    private val _alert = MutableStateFlow<String?>(null)
    val alert: StateFlow<String?> = _alert.asStateFlow()

    private val _hasTrustedPeer = MutableStateFlow(trustedPeers.all().isNotEmpty())
    val hasTrustedPeer: StateFlow<Boolean> = _hasTrustedPeer.asStateFlow()

    /**
     * Every trusted phone, for the *Paired phones* list (STATUS §4 problem 126, SEC-007): most recently seen first,
     * so the phone the user rides with is at the top.
     */
    private val _trustedPeerList = MutableStateFlow(sorted(trustedPeers.all()))
    val trustedPeerList: StateFlow<List<TrustedPeer>> = _trustedPeerList.asStateFlow()

    val suppressedUnsolicited: Int get() = synchronized(lock) { gate.suppressedUnsolicited }

    /** Applies one [SecurityAlertGate] operation and publishes what is now on screen. */
    fun alerts(change: SecurityAlertGate.() -> Unit) {
        synchronized(lock) {
            gate.change()
            _alert.value = gate.current
        }
    }

    /** Re-reads the trust store, after a pairing wrote a pin or the user forgot a peer. */
    fun trustChanged() {
        val all = trustedPeers.all()
        _hasTrustedPeer.value = all.isNotEmpty()
        _trustedPeerList.value = sorted(all)
    }

    private fun sorted(peers: List<TrustedPeer>): List<TrustedPeer> =
        peers.sortedWith(compareByDescending<TrustedPeer> { it.lastSeenAtEpochSeconds }.thenBy { it.peerId.value })
}
