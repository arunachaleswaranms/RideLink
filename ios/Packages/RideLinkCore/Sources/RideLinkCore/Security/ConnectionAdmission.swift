import Foundation

/// The pure admission rules for connections that have **not** passed the RideLink trust gate
/// (SEC-002, SEC-004; PROTOCOL §1 and §4.5; ADR-030).
///
/// Every rule here bounds something an unauthenticated host on the same Wi-Fi can make a phone
/// hold: TLS handshakes in flight, `HELLO` exchanges in flight, pairing prompts, and frames read on
/// a connection that has not authenticated. None of them reads a clock, touches a socket or knows a
/// platform type (CLAUDE.md rule 9); the transport supplies addresses and monotonic instants and
/// acts on the answers. Android's `core.security.ConnectionAdmission` is the line-for-line mirror,
/// and `protocol/vectors/connection-admission/` pins both, so the two phones refuse exactly the
/// same things.
///
/// Remote addresses are opaque strings compared for equality — they are a *rate-limiting key*,
/// never an identity. Identity is `identity_spki_sha256` and nothing else (ADR-012).
public enum ConnectionAdmission {
    /// PROTOCOL §4.5: "3 pairing attempts per minute per remote address".
    public static let maxPairingAttemptsPerWindow = 3
    public static let pairingAttemptWindowUs: Int64 = 60_000_000

    /// How many remote addresses the pairing limiter remembers before evicting the least recent.
    public static let maxTrackedPairingAddresses = 64

    /// Unauthenticated connections a listener (or the `HELLO` stage behind it) holds at once, in
    /// total and per remote address. The per-address bound is what keeps one hostile host from
    /// filling the global one: the real peer always has an address of its own.
    public static let maxPendingHandshakes = 8
    public static let maxPendingHandshakesPerAddress = 2

    /// The whole TLS handshake, not each read of it (SEC-004).
    public static let tlsHandshakeDeadlineMs: Int64 = 5_000

    /// How long a handshaken connection may wait for an `accept()` caller before it is closed.
    public static let handoffDeadlineMs: Int64 = 5_000

    /// PROTOCOL §4.5 pre-authentication deadline: how long a promoted connection may sit in pairing
    /// without both users answering. Replaces v1's "no pairing timeout" (ADR-030 §3).
    public static let pairingDeadlineMs: Int64 = 120_000

    /// Frames an unauthenticated connection may send that achieve nothing — undecodable, or of a
    /// type reserved for an authenticated session — before it is closed (SEC-002 step 3).
    public static let maxUnproductivePreAuthFrames = 16

    /// How long a bulk connection that passed SPKI may take to present its 32-byte token.
    public static let bulkTokenReadDeadlineMs: Int64 = 5_000

    /// How long the user's explicit "Pair a new phone" stays open when nothing pairs (ADR-030
    /// Amendment A2). Deliberately the same length as `pairingDeadlineMs`, but a different window:
    /// this one bounds how long an *unknown* identity may be admitted at all, that one bounds how long
    /// an admitted pairing may wait for two people.
    public static let pairingModeWindowMs: Int64 = 120_000
}

/// ADR-030 Amendment A2 (explicit pairing mode). With a trusted peer already stored, an unknown
/// identity is refused `untrusted_peer` unless the user has explicitly opened pairing mode; with no
/// trusted peer stored, a first meeting is exactly what it always was.
///
/// This decides only whether an identity with **no stored pin** may be offered the six digits. It
/// never touches a stored pin: `pin_mismatch` (a familiar `peer_id` with a different key) is refused
/// by the pin check before this rule is ever asked, in pairing mode or not, so pairing mode can never
/// replace a trusted identity (ADR-012).
public enum PairingPermission {
    public static func permitsPairing(trustedPeerStored: Bool, pairingModeOpen: Bool) -> Bool {
        !trustedPeerStored || pairingModeOpen
    }
}

/// The explicit pairing-mode window (ADR-030 Amendment A2): opened only by the user's own action,
/// closed by the owner on every way it ends, and — independently of anyone remembering to close it —
/// shut at `windowUs` after it was opened. Expiry is a comparison against a monotonic instant the
/// caller supplies, so a missed timer can make the UI stale but can never keep the window open.
///
/// Re-opening an open window restarts it. A value type: the owner (an actor) serialises it.
public struct PairingModeWindow: Sendable {
    private let windowUs: Int64
    /// The monotonic instant the window shuts, or nil when it is closed.
    public private(set) var deadlineUs: Int64?

    public init(windowUs: Int64 = ConnectionAdmission.pairingModeWindowMs * 1_000) {
        precondition(windowUs > 0)
        self.windowUs = windowUs
    }

    public mutating func open(nowUs: Int64) {
        deadlineUs = nowUs + windowUs
    }

    public mutating func close() {
        deadlineUs = nil
    }

    public func isOpen(nowUs: Int64) -> Bool {
        guard let deadlineUs else { return false }
        return nowUs < deadlineUs
    }
}

/// PROTOCOL §4.5's pairing rate limit. A pairing attempt is counted when an unknown peer's
/// connection is about to start the six-digit exchange; a **refused** attempt is not recorded, so a
/// host that keeps knocking does not extend its own lockout beyond the window, and a trusted
/// reconnect is never an attempt at all.
///
/// A value type: the owner (an actor) serialises it.
public struct PairingAttemptLimiter: Sendable {
    private let maxAttempts: Int
    private let windowUs: Int64
    private let maxTrackedAddresses: Int
    /// Ordered by recency of the last admitted attempt: the first entry is the least recent.
    private var entries: [(address: String, stamps: [Int64])] = []

    public init(
        maxAttempts: Int = ConnectionAdmission.maxPairingAttemptsPerWindow,
        windowUs: Int64 = ConnectionAdmission.pairingAttemptWindowUs,
        maxTrackedAddresses: Int = ConnectionAdmission.maxTrackedPairingAddresses
    ) {
        precondition(maxAttempts > 0 && windowUs > 0 && maxTrackedAddresses > 0)
        self.maxAttempts = maxAttempts
        self.windowUs = windowUs
        self.maxTrackedAddresses = maxTrackedAddresses
    }

    public var trackedAddressCount: Int { entries.count }

    /// - Returns: true when `address` may start a pairing attempt at `nowUs`, which is then
    ///   recorded; false when it has already made `maxAttempts` within the last `windowUs`.
    public mutating func tryBegin(address: String, nowUs: Int64) -> Bool {
        if let index = entries.firstIndex(where: { $0.address == address }) {
            entries[index].stamps = live(entries[index].stamps, nowUs: nowUs)
            if entries[index].stamps.count >= maxAttempts { return false }
        }
        var kept: [Int64] = []
        if let index = entries.firstIndex(where: { $0.address == address }) {
            kept = entries.remove(at: index).stamps
        }
        if entries.count >= maxTrackedAddresses { evictForRoom(nowUs: nowUs) }
        kept.append(nowUs)
        entries.append((address: address, stamps: kept))
        return true
    }

    private func live(_ stamps: [Int64], nowUs: Int64) -> [Int64] {
        stamps.filter { nowUs - $0 < windowUs }
    }

    private mutating func evictForRoom(nowUs: Int64) {
        entries = entries
            .map { (address: $0.address, stamps: live($0.stamps, nowUs: nowUs)) }
            .filter { !$0.stamps.isEmpty }
        if entries.count >= maxTrackedAddresses { entries.removeFirst() }
    }
}

/// A counting semaphore over unauthenticated connections, global and per remote address
/// (SEC-004). Every `tryAdmit` that returns true must be matched by exactly one `release` for the
/// same address; a `release` with nothing held is ignored rather than driving a count negative.
///
/// A value type: the owner serialises it.
public struct HandshakeAdmission: Sendable {
    private let maxPending: Int
    private let maxPerAddress: Int
    private var perAddress: [String: Int] = [:]
    public private(set) var pending = 0

    public init(
        maxPending: Int = ConnectionAdmission.maxPendingHandshakes,
        maxPerAddress: Int = ConnectionAdmission.maxPendingHandshakesPerAddress
    ) {
        precondition(maxPending > 0 && maxPerAddress > 0)
        self.maxPending = maxPending
        self.maxPerAddress = maxPerAddress
    }

    public func pendingFor(_ address: String) -> Int { perAddress[address] ?? 0 }

    public mutating func tryAdmit(_ address: String) -> Bool {
        let held = pendingFor(address)
        guard pending < maxPending, held < maxPerAddress else { return false }
        perAddress[address] = held + 1
        pending += 1
        return true
    }

    public mutating func release(_ address: String) {
        guard let held = perAddress[address] else { return }
        perAddress[address] = held <= 1 ? nil : held - 1
        pending -= 1
    }
}

/// How many unproductive frames one unauthenticated connection has sent (SEC-002 step 3). After
/// SEC-001 an undecodable frame costs a linear scan and is dropped with the connection kept, which
/// is right for one bad frame and wrong for an endless stream of them from a host that also answers
/// every `PING`. One instance per connection.
public struct PreAuthenticationFrameBudget: Sendable {
    private let limit: Int
    public private(set) var spent = 0

    public init(limit: Int = ConnectionAdmission.maxUnproductivePreAuthFrames) {
        precondition(limit >= 0)
        self.limit = limit
    }

    /// Records one unproductive frame. - Returns: true when the connection must now be closed.
    public mutating func spend() -> Bool {
        spent += 1
        return spent > limit
    }
}
