import Foundation

/// PROTOCOL §1/§6 keepalive authority (STATUS §4 problem 158, ADR-031 §3): **a `PONG` proves the peer is
/// alive only when it answers a `PING` this side actually sent, on this connection, recently — and it can
/// prove that once.** Mirrors Android `core.sync.PingLedger` line for line, and
/// `protocol/vectors/keepalive/ping_ledger_vectors.json` pins both.
///
/// Before this, both platforms refreshed liveness from any `PONG` whose four timestamps survived the
/// overflow/`rtt > 0` plausibility check, so a peer could send `PONG { t1 = t2 = t3 = 0 }` once a second,
/// never read a byte, and keep its authenticated session indefinitely (Phase 5A probe A1).
///
/// - `issue` records the `t1_mono_us` a `PING` is about to carry and returns the value to put on the wire —
///   the proposed one, bumped by whole microseconds past any `t1` still held. §6 only asks the responder to
///   echo `t1` unchanged, so a bumped value is still a legitimate monotonic timestamp (no wire change).
/// - `match` answers a `PONG`'s echoed `t1`: true **and consumed** when held, false otherwise. A duplicate
///   or replayed `PONG` matches at most once; an unsolicited one never.
/// - An entry is held for `retentionUs` from issue — PROTOCOL §1's 6 s loss threshold — whether or not the
///   platform's own waiter has already timed out, so a slow-but-live link (round trip between the waiter's
///   2–3 s timeout and 6 s) stays alive exactly as before. Older answers are refused.
/// - At most `capacity` entries are held; one more forgets the oldest. A peer cannot add entries at all.
/// - `clear` forgets everything — every connection boundary — so a `PING` sent on one connection can never
///   be answered on another.
///
/// Pure (CLAUDE.md rule 9): no clock reads, no I/O, no locking; the caller passes `nowUs` and serialises.
public struct PingLedger: Sendable {
    /// PROTOCOL §1's loss threshold: a `PONG` later than this proves nothing about *now*.
    public static let retentionUs: Int64 = 6_000_000
    /// The most `PING`s held at once (a keepalive plus an 11-sample clock burst fits twice over).
    public static let capacity = 32

    private struct Entry: Sendable {
        let t1: Int64
        let issuedAtUs: Int64
    }

    private var entries: [Entry] = [] // oldest first

    public init() {}

    /// How many `PING`s are currently held. Never more than `capacity`.
    public var count: Int { entries.count }

    /// Records a `PING` about to be written at `nowUs` and returns the `t1_mono_us` it must carry:
    /// `proposedT1`, or the next whole microsecond not already held.
    public mutating func issue(proposedT1: Int64, nowUs: Int64) -> Int64 {
        prune(nowUs: nowUs)
        var t1 = proposedT1
        while entries.contains(where: { $0.t1 == t1 }) { t1 += 1 }
        if entries.count >= Self.capacity { entries.removeFirst() }
        entries.append(Entry(t1: t1, issuedAtUs: nowUs))
        return t1
    }

    /// Whether a `PONG` echoing `t1`, received at `nowUs`, answers a `PING` this ledger holds. A match
    /// consumes the entry, so the same `t1` can never match twice.
    public mutating func match(t1: Int64, nowUs: Int64) -> Bool {
        prune(nowUs: nowUs)
        guard let index = entries.firstIndex(where: { $0.t1 == t1 }) else { return false }
        entries.remove(at: index)
        return true
    }

    /// Forgets every held `PING` — a connection boundary.
    public mutating func clear() {
        entries.removeAll()
    }

    private mutating func prune(nowUs: Int64) {
        entries.removeAll { nowUs - $0.issuedAtUs > Self.retentionUs }
    }
}
