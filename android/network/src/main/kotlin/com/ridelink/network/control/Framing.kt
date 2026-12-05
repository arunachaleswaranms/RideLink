package com.ridelink.network.control

import com.ridelink.core.protocol.DecodeResult
import com.ridelink.core.protocol.Envelope
import com.ridelink.core.protocol.EnvelopeCodec
import com.ridelink.core.protocol.FrameLimits
import com.ridelink.core.security.ConnectionAdmission
import com.ridelink.core.security.HandshakeAdmission
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket

/**
 * Control-plane framing (PROTOCOL §1): `uint32` big-endian byte length, then that many UTF-8 JSON
 * bytes. [FrameLimits.MAX_CONTROL_FRAME_BYTES] is 262 144, and the length prefix is read and
 * validated **before** the payload buffer is allocated — [ControlSocket.readFrame] returns
 * [FrameReadResult.FrameTooLarge] without ever calling `ByteArray(length)` for an oversized or
 * negative length.
 *
 * Transport-neutral by design. Whether the bytes underneath are TLS records (production, the only
 * option — see [ControlChannel]) or plaintext (a test fixture) is decided by the [ControlChannel]
 * that produced the socket, and nothing in this file knows or cares.
 */
sealed class FrameReadResult {
    data class Frame(
        val envelope: Envelope,
        val versionOk: Boolean,
    ) : FrameReadResult()

    /** The 4-byte length prefix exceeded the cap (or was negative). No body was read. */
    data class FrameTooLarge(
        val declaredLength: Int,
    ) : FrameReadResult()

    /** The body was read in full but failed to decode (PROTOCOL §2 `malformed_frame`). */
    data class Malformed(
        val errorCode: String,
    ) : FrameReadResult()

    /** EOF or an I/O error mid-read: the peer is gone. */
    object ConnectionClosed : FrameReadResult()
}

/**
 * Phase 4A N2 (ADR-012 Amendment A6, PROTOCOL §4.6): the longest a closing `BYE` may wait to be written
 * before the socket is closed under it ([ControlSocket.writeFinalFrameAndClose]). A `BYE` is a few hundred
 * bytes, so a peer that is reading takes it at once **unless other writes are already queued ahead of it** —
 * a manifest burst over a slow link, say. Then a reading peer can miss it too, and sees the connection close
 * instead: the trade made here, because an unbounded `BYE` let a peer that had stopped reading hold
 * revocation and End Session indefinitely. Package-level rather than in [ControlSessionManager]'s companion,
 * which is at detekt's LargeClass ceiling (`config/detekt/detekt.yml`).
 */
const val BYE_FLUSH_DEADLINE_MS = 1_000L

/**
 * One control-plane socket, framed per the rules above. Blocking I/O confined to [ioDispatcher]
 * (CLAUDE.md "Kotlin coroutines / Dispatchers.IO are appropriate"). Safe for one concurrent reader
 * and one concurrent writer (the read-loop + write-on-demand shape the session manager uses);
 * concurrent writers are serialised by [writeLock].
 *
 * Construct these through a [ControlChannel], never directly — that is what guarantees a
 * production socket has completed a TLS 1.3 handshake and carries a non-null [security].
 */
class ControlSocket internal constructor(
    private val socket: Socket,
    val isInitiator: Boolean,
    private val ioDispatcher: CoroutineDispatcher,
    /** Non-null on every production socket. Null only on the test-only plaintext fixture. */
    val security: ChannelSecurity?,
) : AutoCloseable {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    private val writeLock = Mutex()

    /**
     * Writes [writeFrameUnless] has handed off and may have stopped waiting for (STATUS §4 problem 158,
     * ADR-031 §2). Owned by this socket: [close] cancels the ones still queued for [writeLock], and the
     * one inside a blocking write ends when [close] fails it, after which [awaitWritesSettled] returns.
     */
    private val detachedWrites = SupervisorJob()
    private val detachedWriteScope = CoroutineScope(detachedWrites + ioDispatcher)

    val remoteHost: String get() = socket.inetAddress?.hostAddress ?: "unknown"
    val remotePort: Int get() = socket.port
    val isClosed: Boolean get() = socket.isClosed

    suspend fun writeFrame(envelope: Envelope): Unit =
        withContext(ioDispatcher) {
            val bytes = EnvelopeCodec.encode(envelope)
            check(bytes.size <= FrameLimits.MAX_CONTROL_FRAME_BYTES) {
                "refusing to send an outgoing frame (${bytes.size} bytes) over the cap"
            }
            writeLock.withLock {
                output.writeInt(bytes.size) // DataOutputStream.writeInt is big-endian (PROTOCOL §1)
                output.write(bytes)
                output.flush()
            }
        }

    /**
     * Phase 4A N2 (ADR-012 Amendment A6): a **courtesy** last frame — a `BYE` — then this socket is
     * closed, whether or not the peer ever reads it. Returns within [deadlineMs], **whether or not the
     * caller is cancelled**: a revocation's own `LinkLost(BYE)` starts the teardown that cancels it, and
     * a `BYE` cut short there would leave even a peer that is reading with a bare close (it would then
     * reconnect instead of ending). The deadline, not cancellation, is what bounds it; teardown joins it.
     *
     * A blocking socket write cannot be interrupted by coroutine cancellation, and `withTimeout` around
     * one only returns once the write itself does — that is, once the peer reads. So the deadline is
     * enforced the only way a stalled write actually ends: by closing the socket under it, with a
     * [close] that never waits on the peer itself. The write runs as a child, the caller waits at most
     * [deadlineMs] for it, and [close] runs in `finally` — on success and on the deadline alike — after
     * which the child's write fails and the scope completes. The frame is
     * best effort: `false` means it was not written in time (or at all), and nothing the caller does may
     * depend on it.
     */
    suspend fun writeFinalFrameAndClose(
        envelope: Envelope,
        deadlineMs: Long,
    ): Boolean =
        withContext(NonCancellable) {
            coroutineScope {
                val write = async { runCatching { writeFrame(envelope) }.isSuccess }
                try {
                    withTimeoutOrNull(deadlineMs) { write.await() } ?: false
                } finally {
                    close()
                }
            }
        }

    /**
     * STATUS §4 problem 158 (ADR-031 §2): [writeFrame], unless [abandon] completes first — **the caller's
     * wait ends then, whatever the peer is doing.** [abandon] is a control lifetime's retirement signal
     * ([AuthenticatedConnection.retire]), so once local authority over a connection has been withdrawn
     * nothing that wrote on its behalf is still waiting on that connection's peer.
     *
     * A blocking socket write cannot be interrupted by cancellation, and [writeFrame] runs it on the
     * caller's own coroutine, so a caller whose write the peer stopped draining could not return — not to
     * cancellation, not to a retirement — until something closed the socket: Phase 5A probe B1's session
     * coroutine that `cancelAndJoin` could not join, and B2's voice controller that could not release the
     * microphone while its closing `VOICE_STATE` was unwritten. Here the write runs as a child of this
     * socket's own scope instead, and the caller waits on whichever of it and [abandon] finishes first; the
     * caller is also free to be cancelled. An abandoned write is not lost track of: it stays this socket's,
     * [close] ends it, and [awaitWritesSettled] joins it. At most one per caller that was waiting when
     * [abandon] fired can exist, because a retired lifetime admits no new writes.
     *
     * Throws [IOException] when the write failed or was abandoned — the outcome every caller already
     * treats as "not sent".
     */
    suspend fun writeFrameUnless(
        envelope: Envelope,
        abandon: Job,
    ) {
        val written = !abandon.isCompleted && awaitWriteOrAbandonment(envelope, abandon)
        if (!written) throw IOException(ABANDONED)
    }

    /** True once the detached write of [envelope] completed; false if [abandon] fired first. */
    private suspend fun awaitWriteOrAbandonment(
        envelope: Envelope,
        abandon: Job,
    ): Boolean {
        val write = detachedWriteScope.async { writeFrame(envelope) }
        return try {
            select<Boolean> {
                write.onAwait { true }
                abandon.onJoin { false }
            }
        } catch (cancelled: CancellationException) {
            // Either this caller was cancelled (rethrown as is) or [close] cancelled the write before it
            // started — which, to the caller, is a write that failed.
            currentCoroutineContext().ensureActive()
            throw IOException("socket closed", cancelled)
        }
    }

    /**
     * Joins every write [writeFrameUnless] handed off. Bounded only after [close]: that is what ends a write
     * the peer stopped draining.
     */
    suspend fun awaitWritesSettled() {
        detachedWrites.children.toList().joinAll()
    }

    @Suppress("ReturnCount", "SwallowedException")
    suspend fun readFrame(): FrameReadResult =
        withContext(ioDispatcher) {
            val length =
                try {
                    input.readInt()
                } catch (eof: EOFException) {
                    return@withContext FrameReadResult.ConnectionClosed
                } catch (io: IOException) {
                    return@withContext FrameReadResult.ConnectionClosed
                }

            // The length is validated BEFORE any payload buffer is allocated — an
            // attacker-specified oversized length never causes an oversized allocation.
            if (length < 0 || length > FrameLimits.MAX_CONTROL_FRAME_BYTES) {
                return@withContext FrameReadResult.FrameTooLarge(length)
            }

            val buffer = ByteArray(length)
            try {
                input.readFully(buffer)
            } catch (io: IOException) {
                return@withContext FrameReadResult.ConnectionClosed
            }

            when (val decoded = EnvelopeCodec.decode(buffer)) {
                is DecodeResult.Success -> FrameReadResult.Frame(decoded.envelope, decoded.versionOk)
                is DecodeResult.Failure -> FrameReadResult.Malformed(decoded.errorCode)
            }
        }

    /**
     * PROTOCOL §8.2's bulk plane — raw byte I/O that bypasses the JSON envelope framing entirely.
     * Never called from the control read loop; used only by the bulk transport (ADR-023), which
     * reuses this same TLS+SPKI-pinned socket machinery for its own, differently-framed (RLB1)
     * connection rather than duplicating the TLS setup.
     */
    suspend fun writeRawBytes(bytes: ByteArray): Unit =
        withContext(ioDispatcher) {
            writeLock.withLock {
                output.write(bytes)
                output.flush()
            }
        }

    /** @return the number of bytes actually read (may be less than [length]), or -1 at EOF. */
    suspend fun readRawBytes(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int =
        withContext(ioDispatcher) {
            input.read(buffer, offset, length)
        }

    /**
     * Closes this socket **without ever waiting on the peer** (Phase 4A N2, ADR-012 Amendment A6).
     *
     * A TLS `close()` first writes a `close_notify`, and Conscrypt's engine socket writes it through the
     * same transport write lock an application write holds — so with a write stalled by a peer that
     * has stopped reading, `close()` itself blocked indefinitely (measured on Conscrypt 2.6.3: ≥3 s and
     * counting, on accepted and dialled sockets alike, and it is what kept `shutdown()` and a revoked
     * peer's session open). Shutting down the TCP output first takes no lock, queues a FIN after every
     * byte already written, and fails a stalled write at once with `EPIPE`; the TLS close that follows
     * then has nothing to wait for. The peer sees end-of-stream without a `close_notify`, which every
     * reader here already treats as a close (Conscrypt measured: `read()` returns -1), and every
     * protocol on these sockets is self-delimiting, so a truncation is detected above TLS regardless.
     */
    override fun close() {
        runCatching { socket.shutdownOutput() }
        runCatching { socket.close() }
        // Writes still queued behind [writeLock] for a connection that no longer exists (ADR-031 §2). The
        // one already inside a blocking write is ended by the two calls above, not by this.
        detachedWriteScope.cancel()
    }

    /**
     * [close] for a connection being retired while one of its writes may be stalled in the kernel
     * (STATUS §4 problem 137). A blocking socket write ignores coroutine cancellation, and
     * Conscrypt's TLS `close()` first drains a `close_notify` through the same socket write lock, so
     * a TLS close alone waits for the stalled writer — measured by `BlockingWriteSemanticsTest`.
     * Shutting down the TCP send direction first needs no write lock: the stalled write fails at
     * once, and the `close()` that follows no longer waits. The peer, if it is still there, sees a
     * TLS stream end without `close_notify`, which both platforms' read loops already treat as a
     * closed connection; every frame is length-prefixed, so no partial frame passes for a whole one.
     *
     * Since the security remediation was integrated with problem 137 (ADR-007 Amendment A3's integration
     * note), [close] itself shuts the send direction down first on every ending (ADR-012 Amendment A6),
     * so this is now equivalent to [close]. It is kept as the network-loss entry point problem 137 names.
     */
    fun abort() {
        runCatching { socket.shutdownOutput() }
        close()
    }

    companion object {
        private const val ABANDONED = "control lifetime retired: write abandoned"

        /**
         * CLAUDE.md rule 10 / PROTOCOL §1: `TCP_NODELAY` so clock-sync PING/PONG is not held by
         * Nagle. OS-level keepalive is best-effort; the application PING/PONG (2 s / 6 s,
         * PROTOCOL §1) remains authoritative for session health, never this.
         */
        internal fun configureTcp(socket: Socket) {
            socket.tcpNoDelay = true
            socket.keepAlive = true
        }
    }
}

/**
 * An accepting control-plane listener on an OS-selected dynamic TCP port (PROTOCOL §1). The port
 * is what discovery advertises, so exactly one socket is bound per session.
 *
 * **Every inbound connection is handshaken concurrently, under a bound and a deadline**
 * (SEC-004, ADR-030 §1). The listener used to run each TLS handshake *inside* `accept()`, one at a
 * time, bounded only by a 5 s timeout per read — so one host that opened a socket and trickled a
 * byte every few seconds held it forever, and the real peer behind it in the backlog was never
 * answered. Now a dedicated loop takes connections off the socket as fast as they arrive and hands
 * each to [upgrade] on its own coroutine:
 *
 * - **admission** — at most [ConnectionAdmission.MAX_PENDING_HANDSHAKES] connections are
 *   between TCP accept and an `accept()` caller at once, and at most
 *   [ConnectionAdmission.MAX_PENDING_HANDSHAKES_PER_ADDRESS] from one remote address
 *   ([HandshakeAdmission]); anything beyond is closed at once, never queued;
 * - **a deadline on the whole handshake** — [upgrade] runs under [withSocketDeadline], which closes
 *   the socket when [handshakeDeadlineMs] elapses no matter how many reads were answered;
 * - **a bounded handoff** — a handshaken connection that no `accept()` caller takes within
 *   [handoffDeadlineMs] is closed (the bulk listener can be bound with nobody yet serving it);
 * - **[close] drains everything** — the listening socket, every connection still handshaking or
 *   waiting for a taker, and the loop itself.
 *
 * A failed handshake is that connection's failure, never the listener's (STATUS §4 problem 110), so
 * [accept] only ever throws when the listener itself has gone.
 *
 * [upgrade] is supplied by the owning [ControlChannel]: it is where a TLS server handshake runs and
 * where a socket acquires its [ChannelSecurity], so that neither this class nor
 * [ControlSessionManager] has to know a transport exists. It must close the socket it was given on
 * any failure, and may block — it runs on [ioDispatcher].
 */
class ControlListener internal constructor(
    private val serverSocket: ServerSocket,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val handshakeDeadlineMs: Long = ConnectionAdmission.TLS_HANDSHAKE_DEADLINE_MS,
    private val handoffDeadlineMs: Long = ConnectionAdmission.HANDOFF_DEADLINE_MS,
    maxPending: Int = ConnectionAdmission.MAX_PENDING_HANDSHAKES,
    maxPendingPerAddress: Int = ConnectionAdmission.MAX_PENDING_HANDSHAKES_PER_ADDRESS,
    private val upgrade: suspend (Socket) -> ControlSocket,
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val lock = Any()

    /** Guarded by [lock]. */
    private val admission = HandshakeAdmission(maxPending, maxPendingPerAddress)

    /** Every raw socket between TCP accept and an `accept()` caller. Guarded by [lock]. */
    private val inFlight = HashSet<Socket>()

    /** Guarded by [lock]. */
    private var closed = false

    /**
     * Rendezvous, so nothing is buffered beyond the bounded workers above. A connection handed over
     * at the very instant its receiver is cancelled is closed rather than dropped on the floor.
     */
    private val ready = Channel<ControlSocket>(Channel.RENDEZVOUS, onUndeliveredElement = { it.close() })

    /** Connections closed on arrival because their address, or the listener, was at its bound. */
    private val refusedByAdmissionCount =
        java.util.concurrent.atomic
            .AtomicInteger()
    val refusedByAdmission: Int get() = refusedByAdmissionCount.get()

    /** Connections whose handshake failed or ran past [handshakeDeadlineMs]. */
    private val failedHandshakesCount =
        java.util.concurrent.atomic
            .AtomicInteger()
    val failedHandshakes: Int get() = failedHandshakesCount.get()

    /** Handshaken connections nobody accepted within [handoffDeadlineMs]. */
    private val unclaimedCount =
        java.util.concurrent.atomic
            .AtomicInteger()
    val unclaimed: Int get() = unclaimedCount.get()

    val localPort: Int get() = serverSocket.localPort

    /** For tests: how many connections are between TCP accept and an `accept()` caller right now. */
    internal val pendingCount: Int get() = synchronized(lock) { inFlight.size }

    init {
        scope.launch { acceptLoop() }
    }

    @Suppress("SwallowedException") // a failing accept() is the listening socket closing: the end of the loop
    private fun acceptLoop() {
        while (true) {
            val raw =
                try {
                    serverSocket.accept()
                } catch (io: IOException) {
                    close()
                    return
                }
            admit(raw)
        }
    }

    private fun admit(raw: Socket) {
        val address = raw.inetAddress?.hostAddress ?: UNKNOWN_ADDRESS
        val admitted =
            synchronized(lock) {
                val ok = !closed && admission.tryAdmit(address)
                if (ok) inFlight.add(raw)
                ok
            }
        if (!admitted) {
            refusedByAdmissionCount.incrementAndGet()
            runCatching { raw.close() }
            return
        }
        scope.launch {
            try {
                upgradeAndHandOff(raw)
            } finally {
                synchronized(lock) {
                    inFlight.remove(raw)
                    admission.release(address)
                }
            }
        }
    }

    // Whatever ended the handshake, this one connection is closed and counted — never the listener's
    // failure, and nothing for a caller to act on (STATUS §4 problem 110).
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private suspend fun upgradeAndHandOff(raw: Socket) {
        val upgraded =
            try {
                withSocketDeadline(raw, handshakeDeadlineMs) { upgrade(raw) }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                runCatching { raw.close() }
                throw cancelled
            } catch (failure: Throwable) {
                failedHandshakesCount.incrementAndGet()
                runCatching { raw.close() }
                return
            }
        var delivered = false
        try {
            delivered = withTimeoutOrNull(handoffDeadlineMs) { ready.send(upgraded) } != null
        } catch (failure: Throwable) {
            upgraded.close()
            throw failure
        }
        if (!delivered) {
            unclaimedCount.incrementAndGet()
            upgraded.close()
        }
    }

    /** The next handshaken connection. Throws [IOException] only when the listener itself is gone. */
    suspend fun accept(): ControlSocket =
        try {
            ready.receive()
        } catch (closed: ClosedReceiveChannelException) {
            throw IOException("listener closed", closed)
        }

    /**
     * [accept], but bounded: throws [java.net.SocketTimeoutException] (an [java.io.IOException]) if
     * no peer's handshake completes within [timeoutMs].
     *
     * ADR-023 Amendment A4 Finding W — the *bulk* plane needs this and the control plane must not
     * have it. A control listener legitimately waits indefinitely for its peer to appear; a bulk
     * listener is answering a `TRANSFER_OFFER` whose `bulk_token` expires after 30 s (ADR-023 §2),
     * so once that TTL has passed there is no longer any connection it could still authorise, and
     * continuing to wait only holds the one-active-transfer slot against every other transfer in
     * both directions. Now that the blocking `ServerSocket.accept()` runs on the listener's own loop
     * (ADR-030 §1), this is a plain coroutine timeout on the handoff — nothing is left blocked.
     */
    suspend fun acceptWithin(timeoutMs: Int): ControlSocket =
        withTimeoutOrNull(timeoutMs.toLong()) { accept() }
            ?: throw java.net.SocketTimeoutException("no connection completed its handshake within $timeoutMs ms")

    override fun close() {
        val stragglers =
            synchronized(lock) {
                closed = true
                inFlight.toList()
            }
        runCatching { serverSocket.close() }
        stragglers.forEach { runCatching { it.close() } }
        ready.close()
        scope.cancel()
    }

    private companion object {
        const val UNKNOWN_ADDRESS = "unknown"
    }
}

/**
 * Runs [block] — a blocking handshake on [socket] — and closes the socket if it has not finished
 * within [deadlineMs] (ADR-030 §1). A blocking socket read ignores coroutine cancellation, which is
 * why the deadline closes the socket instead of cancelling anything: the read then fails as a closed
 * connection and [block] throws. Socket read timeouts bound one read; this bounds the whole exchange.
 */
internal suspend fun <T> withSocketDeadline(
    socket: AutoCloseable,
    deadlineMs: Long,
    block: suspend () -> T,
): T =
    coroutineScope {
        val watchdog =
            launch(Dispatchers.IO) {
                delay(deadlineMs)
                runCatching { socket.close() }
            }
        try {
            block()
        } finally {
            watchdog.cancel()
        }
    }
