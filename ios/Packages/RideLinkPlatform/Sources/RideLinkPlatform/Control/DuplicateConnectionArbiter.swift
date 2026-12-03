import Foundation
import RideLinkCore

/// Wires ADR-015 / PROTOCOL §4.2 into real candidate sockets. A candidate socket that has
/// completed `ControlHandshake` (both `conn_tiebreak` values now known) is held here — never
/// handed to a session owner — until resolution completes, per ARCHITECTURE §4.2: "candidate
/// connections ... are held by the transport layer, not by the coordinator, so a losing socket
/// can never touch session state."
///
/// **Candidates are held per remote identity** — the `peer_id` the peer claimed *and* the
/// `identity_spki_sha256` its certificate proved (SEC-003, ADR-015 Amendment A3). This used to be
/// one outbound and one inbound slot for the whole listener, so a connection from one host was
/// resolved against a connection from a *different* host as if the two were duplicates, and a
/// second candidate in the same direction silently overwrote the first, whose socket was then
/// neither promoted nor closed. Now:
///
/// - only two connections with the same `Key` are ever compared;
/// - a newer candidate in the same direction for the same `Key` **displaces** the older one, which
///   is returned to the caller to close;
/// - a byte-identical tie returns **both** sockets to be closed, not just the caller's;
/// - at most `maxHeldPeers` identities are held at once (`.refused` beyond that).
///
/// Every candidate that enters `register` therefore leaves by exactly one of: a `Result` the
/// caller acts on, `finalizeIfStillLone`, or `drainAll`. Mirrors Android's
/// `DuplicateConnectionArbiter`.
///
/// Because a rival connection can complete its handshake a moment after this one does, a
/// candidate that arrives alone is held for `gracePeriodNs` before being declared the sole
/// survivor — short enough not to be felt as latency, long enough to catch the "both peers retry
/// within milliseconds of each other" race PROTOCOL §4.2 describes as the normal case.
public actor DuplicateConnectionArbiter {
    /// One remote identity: the claimed `peer_id` and the SPKI its certificate proved (ADR-012).
    public struct Key: Hashable, Sendable {
        public let peerId: PeerId
        public let spki: SpkiHash
    }

    public struct Candidate: Sendable {
        public let socket: ControlConnection
        public let outcome: HandshakeOutcome

        public init(socket: ControlConnection, outcome: HandshakeOutcome) {
            self.socket = socket
            self.outcome = outcome
        }

        public var key: Key {
            guard case .success(let remotePeerId, _, _, _, let spki, _) = outcome else {
                preconditionFailure("Candidate must wrap a successful handshake outcome")
            }
            return Key(peerId: remotePeerId, spki: spki)
        }

        fileprivate var success: (remotePeerId: PeerId, remoteConnTiebreak: ConnTiebreak, sessionId: SessionId, leaderPeerId: PeerId) {
            guard case .success(let remotePeerId, let remoteConnTiebreak, let sessionId, let leaderPeerId, _, _) = outcome else {
                preconditionFailure("Candidate must wrap a successful handshake outcome")
            }
            return (remotePeerId, remoteConnTiebreak, sessionId, leaderPeerId)
        }
    }

    public enum Result: Sendable {
        /// No rival yet. Close `displaced` (if any), wait `gracePeriodNs`, then call `finalizeIfStillLone`.
        case awaitingRival(Candidate, displaced: Candidate?)
        /// `loser` is `nil` when there was never a rival to close.
        case survivor(winner: Candidate, loser: Candidate?)
        /// conn_tiebreak values were byte-identical (2^-128): close **both** of `toClose`, retry with `newConnTiebreak`.
        case tieRetry(newConnTiebreak: ConnTiebreak, toClose: [Candidate])
        /// Already holding `maxHeldPeers` identities; the caller closes the candidate.
        case refused(Candidate)
    }

    public static let gracePeriodNs: UInt64 = 300_000_000 // 300ms

    private struct Slot {
        var outbound: Candidate?
        var inbound: Candidate?
    }

    private let localPeerId: PeerId
    private let maxHeldPeers: Int
    private var myConnTiebreak: ConnTiebreak
    private var slots: [Key: Slot] = [:]

    public init(localPeerId: PeerId, initialConnTiebreak: ConnTiebreak, maxHeldPeers: Int = ConnectionAdmission.maxPendingHandshakes) {
        self.localPeerId = localPeerId
        self.myConnTiebreak = initialConnTiebreak
        self.maxHeldPeers = maxHeldPeers
    }

    public var connTiebreak: ConnTiebreak { myConnTiebreak }

    /// For tests: how many candidates are held right now.
    var heldCount: Int { slots.values.reduce(0) { $0 + ($1.outbound == nil ? 0 : 1) + ($1.inbound == nil ? 0 : 1) } }

    public func register(_ candidate: Candidate) -> Result {
        let key = candidate.key
        if slots[key] == nil, slots.count >= maxHeldPeers { return .refused(candidate) }
        var slot = slots[key] ?? Slot()
        let displaced: Candidate?
        if candidate.socket.isInitiator {
            displaced = slot.outbound
            slot.outbound = candidate
        } else {
            displaced = slot.inbound
            slot.inbound = candidate
        }
        guard let o = slot.outbound, let i = slot.inbound else {
            slots[key] = slot
            return .awaitingRival(candidate, displaced: displaced)
        }
        // A slot never holds both directions at once — a pair resolves the moment it forms — so a
        // candidate that completes a pair cannot have displaced anything.
        assert(displaced == nil)
        slots[key] = nil

        let verdict = Dedup.resolve(
            Dedup.PeerTiebreak(peerId: localPeerId, connTiebreak: myConnTiebreak),
            Dedup.PeerTiebreak(peerId: o.success.remotePeerId, connTiebreak: o.success.remoteConnTiebreak)
        )
        switch verdict {
        case .survivor(let side):
            return side == .a ? .survivor(winner: o, loser: i) : .survivor(winner: i, loser: o)
        case .tie:
            let fresh = ConnTiebreakGenerator.generate()
            myConnTiebreak = fresh
            return .tieRetry(newConnTiebreak: fresh, toClose: [o, i])
        }
    }

    /// - Returns: `candidate` if it is still the only registered one for its identity (no rival
    ///   arrived), else `nil` — because a rival resolved it, a newer candidate displaced it, or
    ///   `drainAll` took it. In each of those cases whoever did so owns closing it.
    public func finalizeIfStillLone(_ candidate: Candidate) -> Candidate? {
        let key = candidate.key
        guard let slot = slots[key] else { return nil }
        let lone = (slot.outbound?.socket === candidate.socket && slot.inbound == nil)
            || (slot.inbound?.socket === candidate.socket && slot.outbound == nil)
        guard lone else { return nil }
        slots[key] = nil
        return candidate
    }

    /// Drains and returns every currently-held candidate, clearing arbiter state. Used on
    /// teardown (this session's brief §9/§10): a candidate awaiting its rival or its grace
    /// period is a real open socket the transport layer is holding, and it must be closed like
    /// any other live socket rather than left to resolve on its own after the owner is gone.
    public func drainAll() -> [Candidate] {
        let held = slots.values.flatMap { [$0.outbound, $0.inbound].compactMap { $0 } }
        slots.removeAll()
        return held
    }
}
