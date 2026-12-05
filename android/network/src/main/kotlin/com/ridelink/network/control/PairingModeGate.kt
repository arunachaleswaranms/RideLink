package com.ridelink.network.control

import com.ridelink.core.security.ConnectionAdmission
import com.ridelink.core.security.PairingModeWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The two PROTOCOL §4.5 timings a [ControlSessionManager] runs on, as one value so a test can shorten
 * either without the constructor growing a parameter per deadline.
 *
 * @property pairingDeadlineMs how long a promoted, unauthenticated connection may sit in pairing
 *   (ADR-030 §3).
 * @property pairingModeWindowMs how long the user's explicit "Pair a new phone" stays open when nothing
 *   pairs (ADR-030 Amendment A2).
 */
data class PairingTimings(
    val pairingDeadlineMs: Long = ConnectionAdmission.PAIRING_DEADLINE_MS,
    val pairingModeWindowMs: Long = ConnectionAdmission.PAIRING_MODE_WINDOW_MS,
)

/**
 * ADR-030 Amendment A2's explicit pairing mode, as admission state: the pure [PairingModeWindow], the
 * flag the UI shows, and the timer that shuts that flag when the window elapses.
 *
 * Extracted from [ControlSessionManager] for the reason `config/detekt/detekt.yml` gives every such
 * extraction. It decides nothing about a session: the manager says *when* it may open (only while
 * the listening lifetime belongs to nobody) and *when* it closes (success, failure, a dropped
 * pairing, any authentication, Cancel, every lifetime boundary); [CandidateGate] asks [isOpen] when
 * an unknown identity arrives. [isOpen] compares against the monotonic clock itself, so a missed
 * timer can leave the UI stale but can never keep the window open.
 */
internal class PairingModeGate(
    private val scope: CoroutineScope,
    private val monotonicNowUs: () -> Long,
    private val windowMs: Long,
) {
    private val lock = Any()

    /** Guarded by [lock]. */
    private val window = PairingModeWindow(windowMs * MICROS_PER_MILLI)

    private val _open = MutableStateFlow(false)
    val open: StateFlow<Boolean> = _open.asStateFlow()

    @Volatile
    private var expiry: Job? = null

    fun isOpen(): Boolean = synchronized(lock) { window.isOpen(monotonicNowUs()) }

    /**
     * The user's request: [opening] true opens (or restarts) the window when [mayOpen]; false closes it.
     * @return false only for an open request that was not allowed — nothing then changes.
     */
    fun set(
        opening: Boolean,
        mayOpen: Boolean,
    ): Boolean =
        when {
            !opening -> true.also { close() }
            mayOpen -> true.also { openWindow() }
            else -> false
        }

    /** Opens (or restarts) the window. Only the expiry this call arms may close it. */
    private fun openWindow() {
        val deadline =
            synchronized(lock) {
                window.open(monotonicNowUs())
                window.deadlineUs
            }
        _open.value = true
        expiry?.cancel()
        expiry =
            scope.launch {
                delay(windowMs)
                if (synchronized(lock) { window.deadlineUs } == deadline) close()
            }
    }

    fun close() {
        synchronized(lock) { window.close() }
        expiry?.cancel()
        expiry = null
        _open.value = false
    }

    private companion object {
        const val MICROS_PER_MILLI = 1_000L
    }
}
