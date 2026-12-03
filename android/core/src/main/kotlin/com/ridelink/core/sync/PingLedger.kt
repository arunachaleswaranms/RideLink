package com.ridelink.core.sync

/**
 * PROTOCOL §1/§6 keepalive authority (STATUS §4 problem 158, ADR-031 §3): **a `PONG` proves the peer
 * is alive only when it answers a `PING` this side actually sent, on this connection, recently — and
 * it can prove that once.**
 *
 * Before this, both platforms refreshed liveness from any `PONG` whose four timestamps survived the
 * overflow/`rtt > 0` plausibility check. A peer could therefore send `PONG { t1 = t2 = t3 = 0 }` once a
 * second, never read a byte, and keep its authenticated session — and everything bound to it — for as
 * long as it liked (Phase 5A probe A1: still `CONNECTED` after 20 s).
 *
 * The rule, using only the fields PROTOCOL §6 already carries (no wire change):
 *
 * - [issue] records the `t1_mono_us` a `PING` is about to carry, and returns the value to put on the
 *   wire — the proposed one, bumped by whole microseconds past any `t1` still held, so two `PING`s in
 *   flight never share one. §6 asks the responder to echo `t1` unchanged, nothing more, so a bumped
 *   value is still a legitimate monotonic timestamp.
 * - [match] answers a `PONG`'s echoed `t1`: true **and consumed** when that `t1` is held, false
 *   otherwise. A duplicate or replayed `PONG` therefore matches at most once, and an unsolicited one
 *   never.
 * - An entry is held for [RETENTION_US] from the moment it was issued — PROTOCOL §1's 6 s loss
 *   threshold — **whether or not the platform's own waiter has already given up on it**. That is
 *   what keeps a link whose round trip sits between the waiter's timeout (2–3 s) and the loss
 *   threshold alive, exactly as it was before: such a `PONG` still proves liveness, it just arrives
 *   too late to be a clock sample. A `PONG` for a `PING` older than that is refused.
 * - At most [CAPACITY] entries are held; issuing one more forgets the oldest. The platforms never
 *   have more than a keepalive `PING` and one clock burst outstanding, so this bounds memory against
 *   a defect, not against a peer — a peer cannot add entries at all.
 * - [clear] forgets everything. Called at every connection boundary, so a `PING` sent on one
 *   connection can never be answered on another.
 *
 * Pure (CLAUDE.md rule 9): no clock reads, no I/O, no locking — the caller passes `nowUs` and
 * serialises access. `RideLinkCore.PingLedger` is the mirror, and
 * `protocol/vectors/keepalive/ping_ledger_vectors.json` pins both.
 */
class PingLedger {
    private val entries = ArrayDeque<Entry>() // oldest first

    private data class Entry(
        val t1: Long,
        val issuedAtUs: Long,
    )

    /** How many `PING`s are currently held. Never more than [CAPACITY]. */
    val size: Int get() = entries.size

    /**
     * Records a `PING` about to be written at [nowUs] and returns the `t1_mono_us` it must carry:
     * [proposedT1], or the next whole microsecond not already held.
     */
    fun issue(
        proposedT1: Long,
        nowUs: Long,
    ): Long {
        prune(nowUs)
        var t1 = proposedT1
        while (entries.any { it.t1 == t1 }) t1 += 1
        if (entries.size >= CAPACITY) entries.removeFirst()
        entries.addLast(Entry(t1, nowUs))
        return t1
    }

    /**
     * Whether a `PONG` echoing [t1], received at [nowUs], answers a `PING` this ledger holds. A match
     * consumes the entry, so the same `t1` can never match twice.
     */
    fun match(
        t1: Long,
        nowUs: Long,
    ): Boolean {
        prune(nowUs)
        val index = entries.indexOfFirst { it.t1 == t1 }
        if (index < 0) return false
        entries.removeAt(index)
        return true
    }

    /** Forgets every held `PING` — a connection boundary. */
    fun clear() {
        entries.clear()
    }

    private fun prune(nowUs: Long) {
        entries.removeAll { nowUs - it.issuedAtUs > RETENTION_US }
    }

    companion object {
        /** PROTOCOL §1's loss threshold: a `PONG` later than this proves nothing about *now*. */
        const val RETENTION_US: Long = 6_000_000

        /** The most `PING`s held at once (a keepalive plus an 11-sample clock burst fits twice over). */
        const val CAPACITY: Int = 32
    }
}
