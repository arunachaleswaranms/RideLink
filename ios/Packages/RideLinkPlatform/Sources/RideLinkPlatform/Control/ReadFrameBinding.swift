import Foundation
import RideLinkCore

/// One authenticated connection and the generation that owns it (ADR-024 Amendment A7).
///
/// Immutable on purpose: a frame read from `connection` is authorised by `generation` for as long
/// as that frame exists, and no later session transition may give it a newer one. Created once in
/// `ControlSessionManager.activateAuthenticatedSession()` and discarded whole at the session
/// boundary — it is never mutated, so there is no ordering in which a connection could be seen as
/// authenticated under a generation that is not the one its own activation assigned.
///
/// Mirrors Android's `AuthenticatedConnection`.
///
/// **Its one transition is retirement** (STATUS §4 problem 158, ADR-031 §2): `retirement` is fired by
/// whatever discards the record — a link loss, a `BYE`, a revocation, End Session — and every write made
/// under it that is still waiting on the peer (`ControlConnection.writeFrame(_:unless:)`) returns at that
/// instant, failed. Local authority is withdrawn by this side alone.
struct AuthenticatedConnection: Sendable {
    let connection: ControlConnection
    let generation: Int64
    let retirement = LifetimeRetirement()
}

/// A control lifetime's retirement signal (STATUS §4 problem 158, ADR-031 §2): fires once, never reverts,
/// and resumes every waiter registered before it fired — or, registered after, at once. Lock-backed so the
/// main actor can retire a lifetime synchronously, with no hop into `ControlSessionManager`.
/// Mirrors the `Job` Android's `AuthenticatedConnection` holds.
final class LifetimeRetirement: @unchecked Sendable {
    private let lock = NSLock()
    private var retired = false
    private var nextToken: UInt64 = 0
    private var waiters: [UInt64: @Sendable () -> Void] = [:]

    var isRetired: Bool {
        lock.lock()
        defer { lock.unlock() }
        return retired
    }

    /// Fires the signal. Idempotent.
    func retire() {
        lock.lock()
        let pending = retired ? [] : Array(waiters.values)
        retired = true
        waiters.removeAll()
        lock.unlock()
        for waiter in pending { waiter() }
    }

    /// Calls `waiter` when the signal fires — now, if it already has. The token cancels it.
    func onRetire(_ waiter: @escaping @Sendable () -> Void) -> UInt64? {
        lock.lock()
        guard !retired else {
            lock.unlock()
            waiter()
            return nil
        }
        nextToken += 1
        let token = nextToken
        waiters[token] = waiter
        lock.unlock()
        return token
    }

    func cancel(_ token: UInt64?) {
        guard let token else { return }
        lock.lock()
        waiters.removeValue(forKey: token)
        lock.unlock()
    }
}

/// One inbound frame's permanent authorisation: the connection it was read from, that connection's
/// wire `session_id`, and the authentication generation that owned the connection **at the moment
/// of the read** — nil when the connection was not an authenticated session then.
///
/// **Why this type exists (ADR-024 Amendment A7).** Every consumer of an inbound Phase 5 frame
/// already took the generation as a *value* rather than looking one up: `PlaybackRelay`, the Phase 5
/// sinks (whose own doc says the value is "the authentication generation that was live **when the
/// frame was read off the wire**") and `Phase5FrameQueue`'s loss ledger. But the value they were
/// handed came from `handleFrame` reading the manager's live `authenticationGeneration` at
/// *dispatch* time — so the contract the whole chain rests on was never met at its origin, and a
/// Session A frame whose read-loop task resumed after a reconnect arrived stamped as Session B's
/// authority. This is that origin, fixed.
///
/// It lives in its own file for the same reason Android's does: `ControlSessionManager` is the
/// largest type in either codebase, and `of` is the read loop's whole binding step, so it belongs
/// with the type it produces.
///
/// Mirrors Android's `ReadFrameBinding`.
struct ReadFrameBinding: Sendable {
    let connection: ControlConnection
    let sessionId: SessionId
    let generation: Int64?

    private init(connection: ControlConnection, sessionId: SessionId, generation: Int64?) {
        self.connection = connection
        self.sessionId = sessionId
        self.generation = generation
    }

    /// The binding a read loop on `connection` captures for a frame it has just read, given the
    /// manager's `authenticated` record.
    ///
    /// Identity comparison against the *record's* connection rather than against the manager's
    /// `activeSocket` is deliberate: the record and its generation are created together and
    /// discarded together, so a connection either is the authenticated connection under the exact
    /// generation its own activation assigned, or is not an authenticated connection at all.
    static func of(
        authenticated: AuthenticatedConnection?,
        connection: ControlConnection,
        sessionId: SessionId
    ) -> ReadFrameBinding {
        let generation: Int64?
        if let authenticated, authenticated.connection === connection {
            generation = authenticated.generation
        } else {
            generation = nil
        }
        return ReadFrameBinding(connection: connection, sessionId: sessionId, generation: generation)
    }
}

/// The one `AuthenticatedConnection` record, in a lock-backed box so that a **synchronous,
/// non-isolated** reader can ask which generation currently owns the connection (ADR-025 §1).
///
/// `ControlSessionManager` is an `actor`, so its own state can only be read with an `await` — and an
/// `await` inserted into a synchronous relay callback purely to query live state is the very class
/// of timing bug ADR-025 removes. This is the same lock-backed-counter pattern
/// `SharedLibraryCoordinator` already uses for `ReceivedCounter`, applied to the record A7
/// introduced.
///
/// It is the record's **only** storage, not a mirror of it: `ControlSessionManager`'s
/// `authenticatedConnection` is a computed property over this box, so there is one source of truth
/// and no ordering in which two fields could disagree — A7's reason for deriving `authenticated`
/// from the record rather than keeping a boolean beside it.
///
/// **And the latch End Session closes on it** (STATUS §4 problem 158, ADR-031 §1). Installing and latching
/// are one lock's decisions: once `retireAndLatch` has run — synchronously, on the main actor, before End
/// Session awaits anything — `install` refuses (and retires) every record until `reopen` starts a new
/// listening lifetime, so an activation finishing on this actor in the same instant cannot authenticate a
/// session the user has already ended. Mirrors Android's `AuthenticatedSlot`.
final class AuthenticatedConnectionBox: @unchecked Sendable {
    private let lock = NSLock()
    private var value: AuthenticatedConnection?
    private var latched = false
    private var retiredByLatch: Int64?

    func current() -> AuthenticatedConnection? {
        lock.lock()
        defer { lock.unlock() }
        return value
    }

    /// Whether End Session has latched this listening lifetime.
    var isLatched: Bool {
        lock.lock()
        defer { lock.unlock() }
        return latched
    }

    /// Installs `record` unless this lifetime is latched; a refused record is retired at once.
    func install(_ record: AuthenticatedConnection) -> Bool {
        lock.lock()
        guard !latched else {
            lock.unlock()
            record.retirement.retire()
            return false
        }
        value = record
        lock.unlock()
        return true
    }

    /// Discards and retires the installed record, returning it.
    @discardableResult
    func clear() -> AuthenticatedConnection? {
        lock.lock()
        let record = value
        value = nil
        lock.unlock()
        record?.retirement.retire()
        return record
    }

    /// End Session: discards and retires the record and refuses every later `install` until `reopen`.
    /// Returns the generation it retired, if any — remembered once for `takeRetiredByLatch`.
    @discardableResult
    func retireAndLatch() -> Int64? {
        lock.lock()
        latched = true
        let record = value
        value = nil
        if let record { retiredByLatch = record.generation }
        lock.unlock()
        record?.retirement.retire()
        return record?.generation
    }

    /// The generation the latch retired, handed out once — so its boundary is announced exactly once.
    func takeRetiredByLatch() -> Int64? {
        lock.lock()
        defer { lock.unlock() }
        let generation = retiredByLatch
        retiredByLatch = nil
        return generation
    }

    /// A new listening lifetime may authenticate again.
    func reopen() {
        lock.lock()
        latched = false
        retiredByLatch = nil
        lock.unlock()
    }
}
