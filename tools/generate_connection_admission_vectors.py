#!/usr/bin/env python3
"""Generate protocol/vectors/connection-admission/connection_admission_vectors.json.

SEC-002 / SEC-004 (ADR-030) — the three pure rules that bound what an *unauthenticated* host on
the same Wi-Fi can make a RideLink phone hold:

1. ``pairing_attempts`` — PROTOCOL §4.5's "3 pairing attempts per minute per remote address".
   An attempt at instant ``t`` counts while ``now - t < window``. A refused attempt is **not**
   recorded. The limiter remembers at most ``max_tracked`` addresses; admitting a new address when
   full first forgets every address with no live attempt, and then, if still full, the address
   whose most recent admitted attempt is the oldest.
2. ``handshake_admission`` — at most ``max_pending`` unauthenticated connections at once, and at
   most ``max_per_address`` from one remote address. ``release`` of an address holding nothing is
   ignored.
3. ``pre_auth_budget`` — an unauthenticated connection may send ``limit`` unproductive frames; the
   next one closes it.

ADR-030 Amendment A2 and ADR-012 Amendment A3 (Phase 3B security policy) add three more:

4. ``pairing_permission`` — an identity with no stored pin may be offered pairing only when no
   trusted peer is stored, or the user has explicitly opened pairing mode.
5. ``pairing_mode_window`` — opened by the user at ``now``, open while ``now < opened + window``,
   closed explicitly by its owner; re-opening restarts it.
6. ``security_alerts`` — which refusal reaches the screen. A solicited refusal (this phone's own
   dial, or a pairing it took part in) is always shown. An unsolicited one (a connection that reached
   this phone) is shown at most once per class per discovery session, where ``pin_mismatch`` is a
   class of its own and every other code shares one class. A ``pin_mismatch`` on screen is never
   replaced by any other code. Dismissal clears the screen but not the latch; a new discovery
   session clears the latch but not the screen.

Every row is a sequence of operations with the expected answer to each. This is an independent
third transcription of ADR-030 — plain dictionaries and lists, no platform code — and both
platforms' unit suites replay it. Edit this generator, never the JSON.

Run:  python3 tools/generate_connection_admission_vectors.py
"""

from __future__ import annotations

import json
from pathlib import Path

CONSTANTS = {
    "max_pairing_attempts_per_window": 3,
    "pairing_attempt_window_us": 60_000_000,
    "max_tracked_pairing_addresses": 64,
    "max_pending_handshakes": 8,
    "max_pending_handshakes_per_address": 2,
    "tls_handshake_deadline_ms": 5_000,
    "handoff_deadline_ms": 5_000,
    "pairing_deadline_ms": 120_000,
    "max_unproductive_pre_auth_frames": 16,
    "bulk_token_read_deadline_ms": 5_000,
    "pairing_mode_window_ms": 120_000,
}

SECOND = 1_000_000


class Limiter:
    """The rule as ADR-030 §2 states it, kept deliberately different in shape from the platforms'."""

    def __init__(self, max_attempts: int, window_us: int, max_tracked: int) -> None:
        self.max_attempts = max_attempts
        self.window_us = window_us
        self.max_tracked = max_tracked
        self.entries: list[tuple[str, list[int]]] = []  # least recently admitted first

    def _live(self, stamps: list[int], now: int) -> list[int]:
        return [t for t in stamps if now - t < self.window_us]

    def try_begin(self, address: str, now: int) -> bool:
        found = [stamps for addr, stamps in self.entries if addr == address]
        if found and len(self._live(found[0], now)) >= self.max_attempts:
            # Refused: nothing recorded, but expiry is still applied to the stored history.
            self.entries = [(a, self._live(s, now) if a == address else s) for a, s in self.entries]
            return False
        kept = self._live(found[0], now) if found else []
        self.entries = [(a, s) for a, s in self.entries if a != address]
        if len(self.entries) >= self.max_tracked:
            self.entries = [(a, self._live(s, now)) for a, s in self.entries]
            self.entries = [(a, s) for a, s in self.entries if s]
            if len(self.entries) >= self.max_tracked:
                self.entries = self.entries[1:]
        self.entries.append((address, kept + [now]))
        return True

    def tracked(self) -> int:
        return len(self.entries)


def limiter_row(name: str, steps: list[tuple[str, int]], *, max_attempts: int = 3,
                window_us: int = 60 * SECOND, max_tracked: int = 64, note: str = "") -> dict:
    limiter = Limiter(max_attempts, window_us, max_tracked)
    out = []
    for address, now in steps:
        admitted = limiter.try_begin(address, now)
        out.append({"address": address, "now_us": now, "admitted": admitted, "tracked_after": limiter.tracked()})
    return {
        "name": name,
        "note": note,
        "max_attempts": max_attempts,
        "window_us": window_us,
        "max_tracked": max_tracked,
        "steps": out,
    }


def pairing_rows() -> list[dict]:
    a, b = "192.168.43.10", "192.168.43.20"
    rows = [
        limiter_row("three attempts in a minute are admitted, the fourth is refused",
                    [(a, 0), (a, 10 * SECOND), (a, 20 * SECOND), (a, 30 * SECOND)]),
        limiter_row("an attempt expires exactly one window after it was made",
                    [(a, 0), (a, 1), (a, 2), (a, 60 * SECOND - 1), (a, 60 * SECOND)],
                    note="at 60 s - 1 µs all three are live; at 60 s the first has expired"),
        limiter_row("a refusal is not recorded, so hammering does not extend the lockout",
                    [(a, 0), (a, 1), (a, 2)] + [(a, 3 + i * SECOND) for i in range(50)] + [(a, 60 * SECOND)],
                    note="the 54th step is admitted at exactly one window after the first attempt"),
        limiter_row("addresses are limited independently",
                    [(a, 0), (a, 1), (a, 2), (b, 3), (a, 4), (b, 5), (b, 6), (b, 7)]),
        limiter_row("a sliding window, not a fixed minute",
                    [(a, 0), (a, 30 * SECOND), (a, 59 * SECOND), (a, 61 * SECOND), (a, 62 * SECOND),
                     (a, 90 * SECOND), (a, 91 * SECOND)]),
        limiter_row("when full, a new address first forgets addresses with no live attempt",
                    [("10.0.0.1", 0), ("10.0.0.2", 70 * SECOND), ("10.0.0.3", 71 * SECOND)],
                    max_tracked=2,
                    note="10.0.0.1's only attempt has expired by 71 s, so it is forgotten rather than 10.0.0.2"),
        limiter_row("when full of live addresses, the least recently admitted is evicted",
                    [("10.0.0.1", 0), ("10.0.0.2", 1), ("10.0.0.1", 2), ("10.0.0.3", 3),
                     ("10.0.0.1", 4), ("10.0.0.2", 5)],
                    max_tracked=2,
                    note="10.0.0.3 evicts 10.0.0.2 (10.0.0.1 was re-admitted more recently); 10.0.0.2 returning then evicts 10.0.0.3"),
        limiter_row("an evicted address starts again with a clean history",
                    [("10.0.0.1", 0), ("10.0.0.1", 1), ("10.0.0.1", 2), ("10.0.0.2", 3),
                     ("10.0.0.3", 4), ("10.0.0.1", 5)],
                    max_tracked=2),
        limiter_row("IPv6 and IPv4 spellings are different keys",
                    [("fe80::1%wlan0", 0), ("fe80::1%wlan0", 1), ("fe80::1%wlan0", 2),
                     ("fe80::1%wlan0", 3), ("fe80::1", 4)]),
    ]
    return rows


class Admission:
    def __init__(self, max_pending: int, max_per_address: int) -> None:
        self.max_pending = max_pending
        self.max_per_address = max_per_address
        self.held: dict[str, int] = {}

    def total(self) -> int:
        return sum(self.held.values())

    def admit(self, address: str) -> bool:
        if self.total() >= self.max_pending or self.held.get(address, 0) >= self.max_per_address:
            return False
        self.held[address] = self.held.get(address, 0) + 1
        return True

    def release(self, address: str) -> None:
        if self.held.get(address, 0) > 0:
            self.held[address] -= 1
            if self.held[address] == 0:
                del self.held[address]


def admission_row(name: str, ops: list[tuple[str, str]], *, max_pending: int = 8,
                  max_per_address: int = 2, note: str = "") -> dict:
    admission = Admission(max_pending, max_per_address)
    steps = []
    for op, address in ops:
        step: dict = {"op": op, "address": address}
        if op == "admit":
            step["admitted"] = admission.admit(address)
        else:
            admission.release(address)
        step["pending_after"] = admission.total()
        step["pending_for_address_after"] = admission.held.get(address, 0)
        steps.append(step)
    return {"name": name, "note": note, "max_pending": max_pending, "max_per_address": max_per_address, "steps": steps}


def admission_rows() -> list[dict]:
    attacker, peer = "192.168.43.66", "192.168.43.20"
    others = [f"192.168.43.{100 + i}" for i in range(10)]
    return [
        admission_row("one address may hold two pending handshakes, not three",
                      [("admit", attacker)] * 3),
        admission_row("a host that fills its own quota cannot keep the real peer out",
                      [("admit", attacker)] * 5 + [("admit", peer)]),
        admission_row("the global bound holds across many addresses",
                      [("admit", a) for a in others[:8]] + [("admit", peer)]),
        admission_row("release frees exactly one slot for exactly that address",
                      [("admit", attacker), ("admit", attacker), ("admit", attacker),
                       ("release", attacker), ("admit", attacker), ("admit", attacker)]),
        admission_row("a global slot freed by one address can be taken by another",
                      [("admit", a) for a in others[:8]] + [("admit", peer), ("release", others[0]), ("admit", peer)]),
        admission_row("releasing an address that holds nothing changes nothing",
                      [("release", peer), ("admit", peer), ("release", attacker), ("release", peer), ("release", peer)]),
        admission_row("custom bounds are honoured",
                      [("admit", attacker), ("admit", peer), ("admit", others[0])],
                      max_pending=2, max_per_address=1),
    ]


def budget_rows() -> list[dict]:
    rows = []
    for limit, frames in [(16, 20), (0, 2), (3, 5)]:
        decisions = []
        spent = 0
        for _ in range(frames):
            spent += 1
            decisions.append(spent > limit)
        rows.append({
            "name": f"limit {limit}: frame {limit + 1} closes the connection",
            "limit": limit,
            "close_after_each": decisions,
        })
    return rows


def permission_rows() -> list[dict]:
    rows = []
    for stored in (False, True):
        for open_ in (False, True):
            rows.append({
                "trusted_peer_stored": stored,
                "pairing_mode_open": open_,
                # A first meeting is unchanged; with a peer stored only an explicit action admits a stranger.
                "permits_pairing": (not stored) or open_,
            })
    return rows


def window_row(name: str, window_us: int, ops: list[tuple]) -> dict:
    deadline = None
    steps = []
    for op in ops:
        kind = op[0]
        step: dict = {"op": kind}
        if kind == "open":
            step["now_us"] = op[1]
            deadline = op[1] + window_us
        elif kind == "close":
            deadline = None
        elif kind == "is_open":
            step["now_us"] = op[1]
            step["open"] = deadline is not None and op[1] < deadline
        else:
            raise AssertionError(kind)
        steps.append(step)
    return {"name": name, "window_us": window_us, "steps": steps}


def window_rows() -> list[dict]:
    w = 120 * SECOND
    return [
        window_row("closed until the user opens it", w, [("is_open", 0), ("open", 5), ("is_open", 5)]),
        window_row("open strictly before the deadline, shut at it", w,
                   [("open", 1_000), ("is_open", 1_000 + w - 1), ("is_open", 1_000 + w), ("is_open", 1_000 + w + 1)]),
        window_row("an explicit close shuts it at once", w, [("open", 0), ("close",), ("is_open", 1)]),
        window_row("re-opening restarts the window", w,
                   [("open", 0), ("open", 60 * SECOND), ("is_open", w + 1), ("is_open", 60 * SECOND + w)]),
        window_row("closing a closed window changes nothing", w, [("close",), ("is_open", 0)]),
        window_row("a custom window is honoured", 10, [("open", 100), ("is_open", 109), ("is_open", 110)]),
    ]


PIN = "pin_mismatch"


class AlertGate:
    """ADR-012 Amendment A3 as stated, in a shape deliberately unlike either platform's."""

    def __init__(self) -> None:
        self.current = None
        self.suppressed = 0
        self.raised: list[str] = []

    @staticmethod
    def klass(code: str) -> str:
        return "trusted_identity" if code == PIN else "other"

    def _may_replace(self, code: str) -> bool:
        return not (self.current == PIN and code != PIN)

    def apply(self, op: str, code: str | None) -> bool | None:
        if op == "solicited":
            if not self._may_replace(code):
                return False
            self.current = code
            return True
        if op == "unsolicited":
            k = self.klass(code)
            if k in self.raised or not self._may_replace(code):
                self.suppressed += 1
                return False
            self.raised.append(k)
            self.current = code
            return True
        if op == "dismiss":
            self.current = None
            return None
        if op == "new_discovery_session":
            self.raised = []
            self.suppressed = 0
            return None
        raise AssertionError(op)


def alert_row(name: str, ops: list[tuple], note: str = "") -> dict:
    gate = AlertGate()
    steps = []
    for op in ops:
        kind, code = op[0], (op[1] if len(op) > 1 else None)
        shown = gate.apply(kind, code)
        step: dict = {"op": kind}
        if code is not None:
            step["code"] = code
        if shown is not None:
            step["shown"] = shown
        step["current_after"] = gate.current
        step["suppressed_after"] = gate.suppressed
        steps.append(step)
    return {"name": name, "note": note, "steps": steps}


def alert_rows() -> list[dict]:
    return [
        alert_row("a stranger's refused HELLOs raise one alert per discovery session",
                  [("unsolicited", "malformed_frame"), ("dismiss",), ("unsolicited", "malformed_frame"),
                   ("unsolicited", "certificate_invalid"), ("unsolicited", "identity_mismatch")]),
        alert_row("a stranger's alerts never spend the trusted-identity alert",
                  [("unsolicited", "malformed_frame"), ("unsolicited", "identity_mismatch"),
                   ("unsolicited", PIN)],
                  note="pin_mismatch is a class of its own; identity_mismatch is not in it"),
        alert_row("a pin_mismatch on screen is never replaced by anything lesser",
                  [("unsolicited", PIN), ("unsolicited", "malformed_frame"), ("solicited", "untrusted_peer"),
                   ("solicited", "pairing_rejected"), ("solicited", PIN)],
                  note="a lesser unsolicited code blocked by precedence does not spend its class"),
        alert_row("after dismissal the blocked class may still be raised once",
                  [("unsolicited", PIN), ("unsolicited", "malformed_frame"), ("dismiss",),
                   ("unsolicited", "malformed_frame"), ("unsolicited", "malformed_frame")]),
        alert_row("repeated unsolicited pin_mismatch is shown once per discovery session",
                  [("unsolicited", PIN), ("dismiss",), ("unsolicited", PIN), ("new_discovery_session",),
                   ("unsolicited", PIN)]),
        alert_row("solicited refusals are always shown and never spend an unsolicited class",
                  [("solicited", "certificate_invalid"), ("solicited", "certificate_invalid"),
                   ("unsolicited", "malformed_frame"), ("solicited", PIN), ("solicited", PIN)]),
        alert_row("a new discovery session re-arms the latch but leaves the screen alone",
                  [("unsolicited", "malformed_frame"), ("new_discovery_session",),
                   ("unsolicited", "certificate_invalid")]),
        alert_row("a solicited pin_mismatch replaces a lesser alert",
                  [("unsolicited", "malformed_frame"), ("solicited", PIN)]),
    ]


def main() -> None:
    root = Path(__file__).resolve().parent.parent
    out = root / "protocol" / "vectors" / "connection-admission" / "connection_admission_vectors.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    document = {
        "description": (
            "ADR-030 (SEC-002, SEC-004): pairing-attempt rate limit, unauthenticated-handshake admission "
            "and the pre-authentication unproductive-frame budget; ADR-030 Amendment A2's explicit "
            "pairing permission and window; ADR-012 Amendment A3's security-alert gate. Generated by "
            "tools/generate_connection_admission_vectors.py; do not edit by hand."
        ),
        "constants": CONSTANTS,
        "pairing_attempts": pairing_rows(),
        "handshake_admission": admission_rows(),
        "pre_auth_budget": budget_rows(),
        "pairing_permission": permission_rows(),
        "pairing_mode_window": window_rows(),
        "security_alerts": alert_rows(),
    }
    out.write_text(json.dumps(document, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {out.relative_to(root)}")


if __name__ == "__main__":
    main()
