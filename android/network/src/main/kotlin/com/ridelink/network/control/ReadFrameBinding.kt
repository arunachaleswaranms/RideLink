package com.ridelink.network.control

import com.ridelink.core.model.SessionId
import com.ridelink.core.protocol.Envelope
import kotlinx.coroutines.Job

/**
 * One authenticated connection and the generation that owns it (ADR-024 Amendment A7).
 *
 * Immutable on purpose: a frame read from [socket] is authorised by [generation] for as long as
 * that frame exists, and no later session transition may give it a newer one. Created once in
 * [ControlSessionManager.activateAuthenticatedSession] and discarded whole at the session boundary
 * — it is never mutated, so there is no ordering in which a socket could be seen as authenticated
 * under a generation that is not the one its own activation assigned.
 *
 * **Its one transition is retirement** (STATUS §4 problem 158, ADR-031 §2). [retire] is called by
 * whatever discards the record — a link loss, a `BYE`, a revocation, End Session — and every write made
 * through [write] that is still waiting on the peer returns at that instant, failed. Local authority is
 * withdrawn by this side alone; nothing that wrote under it may keep waiting for the peer to agree.
 */
internal class AuthenticatedConnection(
    val socket: ControlSocket,
    val generation: Long,
) {
    private val retirement = Job()

    /** Whether this lifetime's authority has been withdrawn. Never reverts. */
    val isRetired: Boolean get() = retirement.isCompleted

    /** Withdraws this lifetime's authority. Idempotent; abandons every [write] still waiting. */
    fun retire() {
        retirement.complete()
    }

    /** Writes [envelope] on this connection under its authority — see [ControlSocket.writeFrameUnless]. */
    suspend fun write(envelope: Envelope) = socket.writeFrameUnless(envelope, retirement)
}

/**
 * The manager's one [AuthenticatedConnection] record, and the latch End Session closes on it (STATUS §4
 * problem 158, ADR-031 §1).
 *
 * The record used to be a plain volatile field written in three places, so an activation finishing on a
 * read-loop thread at the same instant the user pressed End could install a fresh authenticated record
 * *after* End had cleared the old one — a session authenticated by a lifetime the user had already ended.
 * Installing and latching are now one lock's decisions: once [retireAndLatch] has run, [install] refuses —
 * and retires — every record until [reopen] starts a new listening lifetime. Reads stay lock-free.
 */
internal class AuthenticatedSlot {
    @Volatile
    var current: AuthenticatedConnection? = null
        private set

    private var latched = false

    /** Installs [record] unless End Session has latched this lifetime; a refused record is retired at once. */
    @Synchronized
    fun install(record: AuthenticatedConnection): Boolean {
        if (latched) {
            record.retire()
            return false
        }
        current = record
        return true
    }

    /** Discards and retires the installed record, returning it. */
    @Synchronized
    fun clear(): AuthenticatedConnection? {
        val record = current
        current = null
        record?.retire()
        return record
    }

    /** End Session: discards and retires the record, and refuses every later [install] until [reopen]. */
    @Synchronized
    fun retireAndLatch(): AuthenticatedConnection? {
        latched = true
        return clear()
    }

    /** A new listening lifetime may authenticate again. */
    @Synchronized
    fun reopen() {
        latched = false
    }
}

/**
 * One inbound frame's permanent authorisation: the connection it was read from, that connection's
 * wire `session_id`, and the authentication generation that owned the connection **at the moment of
 * the read** — null when the connection was not an authenticated session then.
 *
 * **Why this type exists (ADR-024 Amendment A7).** Every consumer of an inbound Phase 5 frame
 * already took the generation as a *value* rather than looking one up: [ControlRelays.deliver],
 * [com.ridelink.network.playback.PlaybackRelay], the Phase 5 sinks (whose own doc says the value is
 * "the authentication generation that was live **when the frame was read off the wire**") and
 * `Phase5FrameQueue`'s loss ledger. But the value they were handed came from `handleFrame` reading
 * the manager's live `authenticationGeneration` field at *dispatch* time — so the contract the whole
 * chain rests on was never met at its origin, and a Session A frame whose read-loop continuation
 * resumed after a reconnect arrived stamped as Session B's authority. This is that origin, fixed.
 *
 * **It lives in its own file rather than inside [ControlSessionManager].** `config/detekt/detekt.yml`
 * records that that class is already at its `TooManyFunctions` and `LargeClass` ceilings and that
 * the answer is to extract rather than raise the numbers again — the discipline Phase 2a followed
 * for `VoiceSignalRelay` and Phase 5 for [ControlRelays]. [of] is the read loop's whole binding step,
 * so it belongs with the type it produces.
 */
internal class ReadFrameBinding private constructor(
    val socket: ControlSocket,
    val sessionId: SessionId,
    val generation: Long?,
) {
    companion object {
        /**
         * The binding a read loop on [socket] captures for a frame it has just read, given the
         * manager's [authenticated] record.
         *
         * Identity comparison against the *record's* socket rather than against the manager's
         * `activeSocket` is deliberate: the record and its generation are created together and
         * discarded together, so a socket either is the authenticated connection under the exact
         * generation its own activation assigned, or is not an authenticated connection at all.
         */
        fun of(
            authenticated: AuthenticatedConnection?,
            socket: ControlSocket,
            sessionId: SessionId,
        ): ReadFrameBinding =
            ReadFrameBinding(
                socket = socket,
                sessionId = sessionId,
                generation = authenticated?.takeIf { it.socket === socket }?.generation,
            )
    }
}
