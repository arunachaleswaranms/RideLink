import Foundation

/// One listening lifetime of `ControlSessionManager` — from `startListening` until End Session retires it — and
/// the fence that makes **ending it** and **registering session-owned work in it** mutually exclusive (STATUS §4
/// problem 167, ADR-031 Amendment A1). Mirrors Android's `ListeningLifetime`.
///
/// On this platform End Session's first step, `retireAuthority()`, is `nonisolated`: the main actor calls it
/// with no hop into the manager's actor, so it runs *concurrently* with whatever that actor is doing — in
/// particular with `promote`'s synchronous registration, which ADR-031 §1 re-proved the latch for only once, at
/// its entry. A promotion past that point could still publish a pairing prompt, emit `peerTrusted`, start the
/// read and keepalive loops and activate a session after authority had been retired. And a promotion begun in
/// one lifetime could resume after `startListening` had begun the next — the boolean this replaced was reset
/// there — and take the successor's slot.
///
/// The rule this type enforces: **every session-owned registration runs inside `ifLive`, and End Session's
/// first act is `retire()`.** Both hold this object's lock, so a registration either completes before the
/// lifetime ends — and `beginShutdown`, which runs on the actor after it, sees and cancels everything it created
/// — or never runs at all. Nothing inside `ifLive` may suspend, block or write to the network; it assigns,
/// creates tasks and emits events, nothing more, so `retireAuthority()` never waits on the peer. The lock is
/// recursive because an activation runs inside the registration that triggers it.
///
/// **The captured reference is the ownership token** (CLAUDE.md rule 21): a candidate takes the lifetime that is
/// current when its handling begins and carries it to its promotion.
final class ListeningLifetime: @unchecked Sendable {
    private let lock = NSRecursiveLock()
    private var retired = false
    /// Test seam: told when `retire()` has to wait for a registration in progress. Nil in production.
    private let onContended: (@Sendable () -> Void)?

    init(onContended: (@Sendable () -> Void)? = nil) {
        self.onContended = onContended
    }

    var isRetired: Bool {
        lock.lock()
        defer { lock.unlock() }
        return retired
    }

    /// End Session's latch. Idempotent; true only for the call that retired it.
    @discardableResult
    func retire() -> Bool {
        if !lock.try() {
            onContended?()
            lock.lock()
        }
        defer { lock.unlock() }
        let first = !retired
        retired = true
        return first
    }

    /// Runs `register` only while this lifetime is live, atomically with respect to `retire()`, and returns its
    /// result — or nil, having run nothing, once the lifetime has ended. `register` must not suspend, block or
    /// write: End Session waits for it.
    @discardableResult
    func ifLive<T>(_ register: () throws -> T) rethrows -> T? {
        lock.lock()
        defer { lock.unlock() }
        return retired ? nil : try register()
    }
}

/// The manager's current `ListeningLifetime`, readable from `retireAuthority()`, which is `nonisolated`.
final class ListeningLifetimeSlot: @unchecked Sendable {
    private let lock = NSLock()
    private var lifetime = ListeningLifetime()

    var current: ListeningLifetime {
        lock.lock()
        defer { lock.unlock() }
        return lifetime
    }

    /// Begins a new lifetime and returns it. The previous one is never revived: a promotion begun in it may still
    /// be holding it.
    func begin(onContended: (@Sendable () -> Void)?) -> ListeningLifetime {
        let fresh = ListeningLifetime(onContended: onContended)
        lock.lock()
        lifetime = fresh
        lock.unlock()
        return fresh
    }
}

/// Where a promotion, an activation or a reconnect is — the test seam for STATUS §4 problem 167's deterministic
/// regressions, which hold a promotion at exactly these points while End Session runs. Nil in production.
enum LifecycleProbe: Sendable {
    /// Awaited at `promote`'s entry, before its check — standing in for the arbiter hop that precedes it.
    case promotionEntered
    /// The slot has been taken; nothing session-owned registered yet.
    case promotionDecided
    /// Awaited after `beginPairing`, where the initiator's `PAIR_REQUEST` write already suspends the actor.
    case pairingBegun
    /// Inside the fence, about to create the read and keepalive loops.
    case promotionRegistering
    /// Inside the fence, the authenticated record installed; `.connected` and the clock loop not yet.
    case activationInstalled
    /// A reconnect ladder admitted, about to start.
    case reconnectAdmitted
    /// Awaited after a reconnect's last check on this actor, before the ladder is started inside the fence —
    /// standing in for a suspension there, across which `retireAuthority()` and `beginShutdown`'s `cancel()` can
    /// both run. (The security branch handed the ladder to a reconnect *actor* here; since STATUS §4 problem 125
    /// the controller is synchronous and the fence holds the start.)
    case reconnectStarting
    /// `retireAuthority()` found a registration in progress and is waiting for it to finish.
    case endSessionWaiting
    /// Awaited after an acceptor's `PAIR_RESULT` write — the pin already written, the completion not yet applied —
    /// standing in for that write's own suspension (the pairing-completion ownership regressions, ADR-031 A2).
    case pairingResultWritten
}
