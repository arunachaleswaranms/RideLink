import Foundation

/// Which security alert the user is shown, and when a repeat is suppressed (ADR-012 Amendment A3;
/// Phase 3B Decision 1).
///
/// A refusal reaches this gate from one of two origins, and they are treated differently on purpose:
///
/// - **Solicited** — this phone's own dial was refused, or a pairing this phone was part of failed.
///   That is the user's own attempt reaching the peer it meant to reach, so it is always a candidate
///   for the screen, exactly as before.
/// - **Unsolicited** — a connection that *reached* this phone was refused during its handshake. Any
///   host on the Wi-Fi can cause one, as often as it likes, so at most one alert per `AlertClass` is
///   raised per discovery session; every further one is counted in `suppressedUnsolicited` and never
///   shown. (That it never changes session state is the trust gate's job: `SessionGate` maps the
///   unsolicited event to no transition at all.)
///
/// Two rules keep suppression from hiding a genuine trusted-peer failure:
///
/// 1. `pin_mismatch` — a stored peer's `peer_id` presented with a different key, which is either a
///    reinstall or an impersonation and which only the user can tell apart — is its own class
///    (`.trustedIdentity`). A stranger's malformed or otherwise refused `HELLO`, which needs no
///    knowledge at all, spends only `.other`, so it can never use up the one alert a
///    trusted-identity mismatch is owed. (`identity_mismatch` is deliberately **not** in that class:
///    it says a `HELLO` contradicted its own certificate, which any host can produce, so letting it
///    spend the trusted class would let a stranger silence the real warning.)
/// 2. A `pin_mismatch` alert on screen is never replaced by a lesser one — not by a solicited refusal
///    and not by a failed pairing. Only the user's dismissal, or another `pin_mismatch`, removes it.
///
/// The suppression latch belongs to the **discovery session**: `newDiscoverySession()` resets it, and
/// a dismissal deliberately does not (otherwise every dismissal would re-arm the stranger's alert).
/// Restarting discovery leaves an alert that is still on screen where it is.
///
/// A value type; the owning `SessionCoordinator` (main actor) serialises it. Android's
/// `core.security.SecurityAlertGate` is the mirror, and `protocol/vectors/connection-admission/`'s
/// `security_alerts` rows pin both.
public struct SecurityAlertGate: Sendable {
    public enum AlertClass: Sendable { case trustedIdentity, other }

    public static let pinMismatch = "pin_mismatch"

    /// The PROTOCOL §4.6 code on screen, or nil.
    public private(set) var current: String?
    /// Unsolicited refusals this discovery session that were not shown. A count, never an alert.
    public private(set) var suppressedUnsolicited = 0
    private var raisedThisSession: Set<AlertClass> = []

    public init() {}

    public static func classOf(_ code: String) -> AlertClass {
        code == pinMismatch ? .trustedIdentity : .other
    }

    /// This phone's own dial was refused, or a pairing it took part in failed. Returns true when shown.
    @discardableResult
    public mutating func solicited(_ code: String) -> Bool { show(code) }

    /// A connection that reached this phone was refused during its handshake. Returns true when shown.
    @discardableResult
    public mutating func unsolicited(_ code: String) -> Bool {
        let alertClass = Self.classOf(code)
        if raisedThisSession.contains(alertClass) || !displaces(code) {
            suppressedUnsolicited += 1
            return false
        }
        raisedThisSession.insert(alertClass)
        return show(code)
    }

    public mutating func dismiss() {
        current = nil
    }

    /// A new discovery session: one more unsolicited alert per class may be shown.
    public mutating func newDiscoverySession() {
        raisedThisSession.removeAll()
        suppressedUnsolicited = 0
    }

    private mutating func show(_ code: String) -> Bool {
        guard displaces(code) else { return false }
        current = code
        return true
    }

    private func displaces(_ code: String) -> Bool {
        current != Self.pinMismatch || code == Self.pinMismatch
    }
}
