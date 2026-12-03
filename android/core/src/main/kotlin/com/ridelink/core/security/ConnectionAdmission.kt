package com.ridelink.core.security

/**
 * The pure admission rules for connections that have **not** passed the RideLink trust gate
 * (SEC-002, SEC-004; PROTOCOL §1 and §4.5; ADR-030).
 *
 * Every rule here bounds something an unauthenticated host on the same Wi-Fi can make a phone hold:
 * TLS handshakes in flight, `HELLO` exchanges in flight, pairing prompts, and frames read on a
 * connection that has not authenticated. None of them reads a clock, touches a socket or knows a
 * platform type (CLAUDE.md rule 9); the transport supplies addresses and monotonic instants and acts
 * on the answers. `RideLinkCore.ConnectionAdmission` is the line-for-line mirror, and
 * `protocol/vectors/connection-admission/` pins both, so the two phones refuse exactly the same
 * things.
 *
 * Remote addresses are opaque strings compared for equality — they are a *rate-limiting key*, never
 * an identity. Identity is `identity_spki_sha256` and nothing else (ADR-012).
 */
object ConnectionAdmission {
    /** PROTOCOL §4.5: "3 pairing attempts per minute per remote address". */
    const val MAX_PAIRING_ATTEMPTS_PER_WINDOW = 3
    const val PAIRING_ATTEMPT_WINDOW_US = 60_000_000L

    /** How many remote addresses the pairing limiter remembers before evicting the least recent. */
    const val MAX_TRACKED_PAIRING_ADDRESSES = 64

    /**
     * Unauthenticated connections a listener (or the `HELLO` stage behind it) holds at once, in
     * total and per remote address. The per-address bound is what keeps one hostile host from
     * filling the global one: the real peer always has an address of its own.
     */
    const val MAX_PENDING_HANDSHAKES = 8
    const val MAX_PENDING_HANDSHAKES_PER_ADDRESS = 2

    /** The whole TLS handshake, not each read of it (SEC-004). */
    const val TLS_HANDSHAKE_DEADLINE_MS = 5_000L

    /** How long a handshaken connection may wait for an `accept()` caller before it is closed. */
    const val HANDOFF_DEADLINE_MS = 5_000L

    /**
     * PROTOCOL §4.5 pre-authentication deadline: how long a promoted connection may sit in pairing
     * without both users answering. Replaces v1's "no pairing timeout" (ADR-030 §3).
     */
    const val PAIRING_DEADLINE_MS = 120_000L

    /**
     * Frames an unauthenticated connection may send that achieve nothing — undecodable, or of a type
     * reserved for an authenticated session — before it is closed (SEC-002 step 3).
     */
    const val MAX_UNPRODUCTIVE_PRE_AUTH_FRAMES = 16

    /** How long a bulk connection that passed SPKI may take to present its 32-byte token. */
    const val BULK_TOKEN_READ_DEADLINE_MS = 5_000L

    /**
     * How long the user's explicit "Pair a new phone" stays open when nothing pairs (ADR-030
     * Amendment A2). Deliberately the same length as [PAIRING_DEADLINE_MS], but a different window:
     * this one bounds how long an *unknown* identity may be admitted at all, that one bounds how long
     * an admitted pairing may wait for two people.
     */
    const val PAIRING_MODE_WINDOW_MS = 120_000L
}

/**
 * ADR-030 Amendment A2 (explicit pairing mode). With a trusted peer already stored, an unknown
 * identity is refused `untrusted_peer` unless the user has explicitly opened pairing mode; with no
 * trusted peer stored, a first meeting is exactly what it always was.
 *
 * This decides only whether an identity with **no stored pin** may be offered the six digits. It
 * never touches a stored pin: `pin_mismatch` (a familiar `peer_id` with a different key) is refused
 * by the pin check before this rule is ever asked, in pairing mode or not, so pairing mode can never
 * replace a trusted identity (ADR-012).
 */
object PairingPermission {
    fun permitsPairing(
        trustedPeerStored: Boolean,
        pairingModeOpen: Boolean,
    ): Boolean = !trustedPeerStored || pairingModeOpen
}

/**
 * The explicit pairing-mode window (ADR-030 Amendment A2): opened only by the user's own action,
 * closed by the owner on every way it ends, and — independently of anyone remembering to close it —
 * shut at [windowUs] after it was opened. Expiry is a comparison against a monotonic instant the
 * caller supplies, so a missed timer can make the UI stale but can never keep the window open.
 *
 * Re-opening an open window restarts it. Not thread-safe; the caller serialises.
 */
class PairingModeWindow(
    private val windowUs: Long = ConnectionAdmission.PAIRING_MODE_WINDOW_MS * MICROS_PER_MILLI,
) {
    init {
        require(windowUs > 0)
    }

    /** The monotonic instant the window shuts, or null when it is closed. */
    var deadlineUs: Long? = null
        private set

    fun open(nowUs: Long) {
        deadlineUs = nowUs + windowUs
    }

    fun close() {
        deadlineUs = null
    }

    fun isOpen(nowUs: Long): Boolean = deadlineUs.let { it != null && nowUs < it }

    private companion object {
        const val MICROS_PER_MILLI = 1_000L
    }
}

/**
 * PROTOCOL §4.5's pairing rate limit. A pairing attempt is counted when an unknown peer's
 * connection is about to start the six-digit exchange; a **refused** attempt is not recorded, so a
 * host that keeps knocking does not extend its own lockout beyond the window, and a trusted
 * reconnect is never an attempt at all.
 *
 * Not thread-safe; the caller serialises (both session managers already hold a lock or are actors).
 */
class PairingAttemptLimiter(
    private val maxAttempts: Int = ConnectionAdmission.MAX_PAIRING_ATTEMPTS_PER_WINDOW,
    private val windowUs: Long = ConnectionAdmission.PAIRING_ATTEMPT_WINDOW_US,
    private val maxTrackedAddresses: Int = ConnectionAdmission.MAX_TRACKED_PAIRING_ADDRESSES,
) {
    init {
        require(maxAttempts > 0 && windowUs > 0 && maxTrackedAddresses > 0)
    }

    /** Insertion order is recency of the last admitted attempt: the first entry is the least recent. */
    private val attempts = LinkedHashMap<String, ArrayDeque<Long>>()

    val trackedAddressCount: Int get() = attempts.size

    /**
     * @return true when [address] may start a pairing attempt at [nowUs], which is then recorded;
     *   false when it has already made [maxAttempts] within the last [windowUs].
     */
    fun tryBegin(
        address: String,
        nowUs: Long,
    ): Boolean {
        val history = attempts[address]
        history?.let { expire(it, nowUs) }
        if (history != null && history.size >= maxAttempts) return false
        val kept = attempts.remove(address) ?: ArrayDeque()
        if (attempts.size >= maxTrackedAddresses) evictForRoom(nowUs)
        kept.addLast(nowUs)
        attempts[address] = kept
        return true
    }

    private fun expire(
        history: ArrayDeque<Long>,
        nowUs: Long,
    ) {
        while (history.isNotEmpty() && nowUs - history.first() >= windowUs) history.removeFirst()
    }

    private fun evictForRoom(nowUs: Long) {
        val iterator = attempts.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            expire(entry.value, nowUs)
            if (entry.value.isEmpty()) iterator.remove()
        }
        if (attempts.size >= maxTrackedAddresses) attempts.remove(attempts.keys.first())
    }
}

/**
 * A counting semaphore over unauthenticated connections, global and per remote address (SEC-004).
 * Every [tryAdmit] that returns true must be matched by exactly one [release] for the same address;
 * a [release] with nothing held is ignored rather than driving a count negative.
 *
 * Not thread-safe; the caller serialises.
 */
class HandshakeAdmission(
    private val maxPending: Int = ConnectionAdmission.MAX_PENDING_HANDSHAKES,
    private val maxPerAddress: Int = ConnectionAdmission.MAX_PENDING_HANDSHAKES_PER_ADDRESS,
) {
    init {
        require(maxPending > 0 && maxPerAddress > 0)
    }

    private val perAddress = HashMap<String, Int>()

    var pending: Int = 0
        private set

    fun pendingFor(address: String): Int = perAddress[address] ?: 0

    fun tryAdmit(address: String): Boolean {
        val held = pendingFor(address)
        if (pending >= maxPending || held >= maxPerAddress) return false
        perAddress[address] = held + 1
        pending += 1
        return true
    }

    fun release(address: String) {
        val held = perAddress[address] ?: return
        if (held <= 1) perAddress.remove(address) else perAddress[address] = held - 1
        pending -= 1
    }
}

/**
 * How many unproductive frames one unauthenticated connection has sent (SEC-002 step 3). After
 * SEC-001 an undecodable frame costs a linear scan and is dropped with the connection kept, which is
 * right for one bad frame and wrong for an endless stream of them from a host that also answers
 * every `PING`. One instance per connection.
 */
class PreAuthenticationFrameBudget(
    private val limit: Int = ConnectionAdmission.MAX_UNPRODUCTIVE_PRE_AUTH_FRAMES,
) {
    init {
        require(limit >= 0)
    }

    var spent: Int = 0
        private set

    /** Records one unproductive frame. @return true when the connection must now be closed. */
    fun spend(): Boolean {
        spent += 1
        return spent > limit
    }
}
