package com.ridelink.network.control

import com.ridelink.core.sync.ClockSync
import com.ridelink.core.sync.PingLedger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * PROTOCOL §1's keepalive and ARCHITECTURE §7.1's clock bursts for the one surviving control connection,
 * extracted from [ControlSessionManager] by STATUS §4 problem 158 (ADR-031 §3) — the change that rewrote
 * both, and the extraction `config/detekt/detekt.yml` prescribes for that class instead of a raised ceiling.
 *
 * Two things changed, and they are the whole of problem 158 (a):
 *
 * - **Liveness is earned, not asserted.** A `PONG` refreshes liveness, the RTT window and a waiting clock
 *   sample only when [PingLedger] says it answers a `PING` this side issued on this connection within
 *   PROTOCOL §1's 6 s, and that answer is consumed. An unsolicited, duplicate, replayed or stale `PONG` is
 *   refused and counted ([refusedPongs]). Before, any `PONG` that survived the overflow check counted, so
 *   a peer could hold its session open without ever reading a byte (Phase 5A probe A1).
 * - **The keepalive never waits on its own write.** One keepalive `PING` is in flight at a time, in a child
 *   of the loop; the loop itself only sleeps and judges. A blocking socket write cannot be interrupted by
 *   cancellation and used to sit *inside* the loop, outside its own timeout, so a peer that filled the send
 *   path and went silent wedged link-loss detection for good (probe A2). Now the verdict lands on schedule
 *   and the connection it closes is what fails the stalled write. Single-in-flight is what keeps that
 *   bounded: a stalled transport holds one keepalive write, never a queue of them.
 *
 * `origin/main` fixed the second of these independently (STATUS §4 problem 137, ADR-007 Amendment A3) and
 * added a third, kept here: each round trip goes through [PingWaiters.awaitRegistered], whose timeout bounds
 * the **whole** round trip — waiting for the write lock, the write and the `PONG` — so a `PING` queued behind
 * another stalled write gives up on time. The two fixes are merged, not stacked, and neither rule is
 * weakened: one loop, one in-flight `PING`, one waiter registry, and only a correlated `PONG` counts.
 *
 * Every connection boundary calls [stop]: both loops cancelled, every held `PING` forgotten, every waiter
 * failed — so nothing from one connection can be answered on, or keep alive, the next. [awaitStopped] joins
 * the loops once the socket under them is closed, which is what ends a write they were parked in.
 *
 * **Both loops and every held `PING` belong to one connection** (STATUS §4 problem 167): [startKeepalive]
 * names it, [stop] clears it, and a clock loop for any other connection, or a `PING` issued by a loop that is
 * still running between its cancellation and observing it, is refused rather than registered — the same
 * late-registration shape as problem 167 itself, one class down.
 */
internal class ControlKeepalive(
    private val scope: CoroutineScope,
    private val monotonicNowUs: () -> Long,
    private val clock: SessionClockTracker,
    /** Writes one `PING` carrying [t1] on the socket; throws if it could not. */
    private val writePing: suspend (socket: ControlSocket, t1: Long) -> Unit,
    /** PROTOCOL §1's verdict: [socket] has been silent past the threshold. */
    private val onSilent: suspend (socket: ControlSocket) -> Unit,
    /** A matched `PONG`'s round trip, for diagnostics. */
    private val onRttMs: (Double) -> Unit,
    /** A completed §7.1 burst, for diagnostics. */
    private val onWindow: (ClockSync.WindowResult) -> Unit,
) {
    private val ledger = PingLedger() // guarded by itself
    private val pingWaiters = PingWaiters()

    /** The connection the loops and the ledger serve, or null after [stop]. Guarded by [ledger]'s monitor. */
    private var owner: ControlSocket? = null

    @Volatile
    private var lastPongAtMonoUs: Long = Long.MIN_VALUE

    @Volatile
    private var keepaliveJob: Job? = null

    @Volatile
    private var clockSyncJob: Job? = null

    /** `PONG`s refused because they answered nothing this side holds (ADR-031 §3). A count, never an alert. */
    @Volatile
    var refusedPongs: Int = 0
        private set

    /** `PING`s whose answer would still count. Bounded by [PingLedger.CAPACITY]. */
    val heldPings: Int get() = synchronized(ledger) { ledger.size }

    /** Clock-sample waiters not yet answered, failed or timed out. */
    val pendingWaiters: Int get() = pingWaiters.size

    /** Whether a keepalive loop is running — for tests that prove a boundary stopped it. */
    val keepaliveRunning: Boolean get() = keepaliveJob?.isActive == true

    /** Whether a clock-sync loop is running — for tests that prove a boundary stopped it (STATUS §4 problem 167). */
    val clockSyncRunning: Boolean get() = clockSyncJob?.isActive == true

    /** Test seam: records a `PING` as if it had just been written, with [proposedT1] as its `t1`. */
    internal fun issueForTest(proposedT1: Long): Long = synchronized(ledger) { ledger.issue(proposedT1, monotonicNowUs()) }

    /** A newly promoted transport: everything from the previous one forgotten, then a fresh keepalive. */
    fun startKeepalive(socket: ControlSocket) {
        stop()
        synchronized(ledger) {
            owner = socket
            lastPongAtMonoUs = monotonicNowUs()
            keepaliveJob = scope.launch { keepaliveLoop(socket) }
        }
    }

    /**
     * ARCHITECTURE §7.1, for a connection that has passed the trust gate — and only the one the keepalive is
     * serving: after [stop], or for any other socket, nothing is started (STATUS §4 problem 167).
     */
    fun startClockSync(socket: ControlSocket) {
        synchronized(ledger) {
            if (owner !== socket) return
            clockSyncJob = scope.launch { clockSyncLoop(socket) }
        }
    }

    /**
     * A connection boundary. Cancels both loops (a write one of them is parked in ends when its socket is
     * closed), forgets every held `PING` and fails every waiter rather than leaving it to time out. The owner
     * is cleared with the ledger, under its monitor, so no `PING` can be issued for the ended connection after.
     */
    fun stop() {
        val (keepaliveLoop, clockLoop) =
            synchronized(ledger) {
                owner = null
                ledger.clear()
                keepaliveJob to clockSyncJob
            }
        keepaliveLoop?.cancel()
        clockLoop?.cancel()
        pingWaiters.failAll()
    }

    /** Joins both loops. Call after the socket they ran on is closed; until then a parked write holds them. */
    suspend fun awaitStopped() {
        keepaliveJob?.join()
        clockSyncJob?.join()
    }

    /**
     * PROTOCOL §6's `PONG`. `t2`/`t3` are peer-controlled, so the overflow guard runs first and touches
     * nothing; only then is the echoed `t1` matched — and consumed — against what this side issued.
     *
     * @return whether the `PONG` was accepted as liveness.
     */
    @Suppress("ReturnCount") // the overflow guard, then the correlation: each refusal is its own return
    fun onPong(
        t1: Long,
        t2: Long,
        t3: Long,
    ): Boolean {
        val t4 = monotonicNowUs()
        if (!isPlausibleClockSample(t1, t2, t3, t4)) return false
        if (!synchronized(ledger) { ledger.match(t1, t4) }) {
            refusedPongs += 1
            return false
        }
        lastPongAtMonoUs = t4
        pingWaiters.complete(ClockSync.Sample(t1, t2, t3, t4))
        val rttUs = (t4 - t1) - (t3 - t2)
        // Every *matched* PONG feeds the RTT window, keepalive ones included: ARCHITECTURE §7.2's
        // `4 x rtt_p95` wants all the history the link has produced, while the offset estimate still only
        // moves on a full §7.1 window. An unmatched one feeds nothing — it measured nothing.
        clock.recordRtt(rttUs)
        onRttMs(rttUs / MICROS_PER_MS)
        return true
    }

    private suspend fun keepaliveLoop(socket: ControlSocket) =
        coroutineScope {
            var inFlight: Job? = null
            while (true) {
                delay(ControlSessionManager.KEEPALIVE_INTERVAL_MS)
                if (monotonicNowUs() - lastPongAtMonoUs > ControlSessionManager.KEEPALIVE_LOST_THRESHOLD_US) {
                    onSilent(socket)
                    return@coroutineScope
                }
                // ADR-031 §3: one keepalive PING at a time. One still waiting on its write — or on its
                // answer — is not joined by another, and the verdict above never waits on either.
                if (inFlight?.isActive != true) {
                    inFlight = launch { runCatching { sendPingAndAwait(socket, ControlSessionManager.KEEPALIVE_INTERVAL_MS) } }
                }
            }
        }

    private suspend fun clockSyncLoop(socket: ControlSocket) {
        runClockBurst(socket) // ARCHITECTURE §7.1: 11 samples at CONNECTING
        while (true) {
            delay(ControlSessionManager.CLOCK_RESYNC_INTERVAL_MS)
            runClockBurst(socket) // ... and every 10s thereafter
        }
    }

    private suspend fun runClockBurst(socket: ControlSocket) {
        val samples =
            (1..ControlSessionManager.CLOCK_BURST_SAMPLE_COUNT).mapNotNull {
                val sample = runCatching { sendPingAndAwait(socket, timeoutMs = ControlSessionManager.PING_TIMEOUT_MS) }.getOrNull()
                delay(ControlSessionManager.CLOCK_BURST_SPACING_MS)
                sample
            }
        if (samples.isEmpty()) return
        onWindow(clock.applyWindow(samples))
    }

    /**
     * The `t1` is issued by the ledger and the waiter registered **before** the frame is written, with no
     * suspension between them a `PONG` could race through — and all three only while [socket] is still the
     * connection this keepalive serves, under the monitor [stop] clears it in (STATUS §4 problem 167), so a
     * boundary's [PingWaiters.failAll] cannot run between the proof and the registration and miss the waiter.
     * The timeout bounds the whole round trip, write included ([PingWaiters.awaitRegistered], STATUS §4
     * problem 137). A write failure or a timeout removes the waiter and rethrows; the ledger entry
     * deliberately stays, so a late answer within PROTOCOL §1's 6 s still proves liveness even though it is
     * too late to be a clock sample.
     */
    private suspend fun sendPingAndAwait(
        socket: ControlSocket,
        timeoutMs: Long,
    ): ClockSync.Sample {
        val (t1, deferred) =
            synchronized(ledger) {
                if (owner !== socket) throw IOException("connection ended")
                val now = monotonicNowUs()
                val issued = ledger.issue(now, now)
                issued to pingWaiters.register(issued)
            }
        return pingWaiters.awaitRegistered(t1, deferred, timeoutMs) { writePing(socket, t1) }
    }

    private companion object {
        const val MICROS_PER_MS = 1_000.0
    }
}

/**
 * Live-wire acceptance check for a raw `(t1,t2,t3,t4)` `PONG` sample, run **before** it is ever turned into a
 * [ClockSync.Sample]. `ClockSync`'s algorithm and vectors are untouched — this only rejects a sample whose
 * arithmetic would overflow, or whose rtt is non-positive, using overflow-checked subtraction so a
 * peer-controlled `t2`/`t3` can never wrap into a plausible-looking wrong number. Moved here unchanged from
 * [ControlSessionManager] with the rest of the `PONG` path.
 */
@Suppress("ReturnCount") // one early-out per overflow-checked step reads clearer than nesting
private fun isPlausibleClockSample(
    t1: Long,
    t2: Long,
    t3: Long,
    t4: Long,
): Boolean {
    val aDiff = runCatching { Math.subtractExact(t4, t1) }.getOrNull() ?: return false
    val bDiff = runCatching { Math.subtractExact(t3, t2) }.getOrNull() ?: return false
    val rtt = runCatching { Math.subtractExact(aDiff, bDiff) }.getOrNull() ?: return false
    return rtt > 0
}
