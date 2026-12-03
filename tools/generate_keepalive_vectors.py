#!/usr/bin/env python3
"""Generate protocol/vectors/keepalive/ping_ledger_vectors.json.

STATUS problem 158 / ADR-031 §3 — **a PONG proves liveness only when it answers a PING this side
actually sent, on this connection, recently, and it proves that once.** PROTOCOL §1/§6, no wire
change: the correlation uses the ``t1_mono_us`` a PING already carries and a PONG already echoes.

The rule, as ADR-031 states it:

1. ``issue(proposed_t1, now)`` records a PING about to be written at ``now`` and returns the ``t1``
   it must carry: ``proposed_t1``, or the next whole microsecond not already held. Before choosing,
   every entry issued more than ``retention_us`` before ``now`` is forgotten. If ``capacity`` entries
   are still held, the oldest is forgotten to make room.
2. ``match(t1, now)`` answers a PONG echoing ``t1`` received at ``now``. The same expiry is applied
   first; then the answer is true **and the entry is consumed** if ``t1`` is held, false otherwise.
   An entry is held for ``retention_us`` whether or not the platform's own waiter has timed out —
   that is what lets a slow-but-live link (round trip between the 2-3 s waiter timeout and PROTOCOL
   §1's 6 s threshold) prove liveness as it always could. A duplicate or replayed PONG matches at
   most once, and an unsolicited one never.
3. ``clear()`` forgets everything: every connection boundary.

Every row is a sequence of operations with the expected answer and the held count after each. This
is an independent third transcription — a dictionary keyed by ``t1`` plus an insertion counter, a
deliberately different shape from the platforms' ordered lists — and both platforms' unit suites
replay it. Edit this generator, never the JSON.

Run:  python3 tools/generate_keepalive_vectors.py
"""

from __future__ import annotations

import json
from pathlib import Path

CONSTANTS = {
    "retention_us": 6_000_000,
    "capacity": 32,
    "keepalive_interval_ms": 2_000,
    "keepalive_lost_threshold_us": 6_000_000,
}

SECOND = 1_000_000


class Ledger:
    """ADR-031 §3 as stated: t1 -> (issued_at, insertion order)."""

    def __init__(self, retention_us: int, capacity: int) -> None:
        self.retention_us = retention_us
        self.capacity = capacity
        self.held: dict[int, tuple[int, int]] = {}
        self.counter = 0

    def _expire(self, now: int) -> None:
        for t1 in [t for t, (issued, _) in self.held.items() if now - issued > self.retention_us]:
            del self.held[t1]

    def issue(self, proposed: int, now: int) -> int:
        self._expire(now)
        t1 = proposed
        while t1 in self.held:
            t1 += 1
        if len(self.held) >= self.capacity:
            oldest = min(self.held, key=lambda t: self.held[t][1])
            del self.held[oldest]
        self.counter += 1
        self.held[t1] = (now, self.counter)
        return t1

    def match(self, t1: int, now: int) -> bool:
        self._expire(now)
        if t1 not in self.held:
            return False
        del self.held[t1]
        return True

    def clear(self) -> None:
        self.held.clear()


def run(name: str, description: str, ops: list[tuple]) -> dict:
    ledger = Ledger(CONSTANTS["retention_us"], CONSTANTS["capacity"])
    steps = []
    for op in ops:
        kind = op[0]
        if kind == "issue":
            _, proposed, now = op
            t1 = ledger.issue(proposed, now)
            steps.append({"op": "issue", "proposed_t1": proposed, "now_us": now, "expect_t1": t1,
                          "expect_size": len(ledger.held)})
        elif kind == "pong":
            _, t1, now = op
            matched = ledger.match(t1, now)
            steps.append({"op": "pong", "t1": t1, "now_us": now, "expect_matched": matched,
                          "expect_size": len(ledger.held)})
        elif kind == "clear":
            ledger.clear()
            steps.append({"op": "clear", "expect_size": len(ledger.held)})
        else:
            raise ValueError(kind)
    return {"name": name, "description": description, "steps": steps}


def cases() -> list[dict]:
    retention = CONSTANTS["retention_us"]
    capacity = CONSTANTS["capacity"]
    out = [
        run("matched_once_then_duplicate_refused",
            "A PONG answering a held PING matches once; the same t1 again (a duplicate or a replay) is refused.",
            [("issue", 1_000, 1_000), ("pong", 1_000, 1_500), ("pong", 1_000, 1_600)]),
        run("unsolicited_pongs_never_match",
            "Phase 5A probe A1's PONG {t1 = 0} once a second, and any other t1 nobody issued, prove nothing.",
            [("pong", 0, SECOND), ("pong", 0, 2 * SECOND), ("pong", 12_345, 3 * SECOND),
             ("issue", 4 * SECOND, 4 * SECOND), ("pong", 0, 4 * SECOND + 10)]),
        run("near_miss_t1_refused",
            "Only the exact echoed t1 matches; its neighbours do not, and do not consume it.",
            [("issue", 1_000, 1_000), ("pong", 999, 1_200), ("pong", 1_001, 1_200), ("pong", 1_000, 1_300)]),
        run("late_after_waiter_timeout_still_matches",
            "A 2.5 s round trip outlives the keepalive waiter's 2 s timeout but is inside retention: liveness.",
            [("issue", 0, 0), ("pong", 0, 2_500_000)]),
        run("exactly_at_retention_matches",
            "Held for the full retention window, inclusive.",
            [("issue", 1_000, 1_000), ("pong", 1_000, 1_000 + retention)]),
        run("one_microsecond_past_retention_refused",
            "A PONG later than PROTOCOL §1's 6 s threshold answers nothing.",
            [("issue", 1_000, 1_000), ("pong", 1_000, 1_000 + retention + 1)]),
        run("collision_bumps_by_whole_microseconds",
            "Two PINGs in the same microsecond never share a t1; a consumed t1 is free again.",
            [("issue", 5_000, 5_000), ("issue", 5_000, 5_000), ("issue", 5_000, 5_000),
             ("pong", 5_001, 5_100), ("issue", 5_001, 5_200), ("pong", 5_000, 5_300),
             ("pong", 5_001, 5_300), ("pong", 5_002, 5_300)]),
        run("out_of_order_answers_each_match_once",
            "PONGs may arrive in any order; each held t1 matches exactly once.",
            [("issue", 100, 100), ("issue", 200, 200), ("issue", 300, 300),
             ("pong", 300, 400), ("pong", 100, 500), ("pong", 300, 550), ("pong", 200, 600)]),
        run("clear_forgets_everything",
            "A connection boundary: a PING sent on the old connection can never be answered on the new one.",
            [("issue", 1_000, 1_000), ("issue", 2_000, 2_000), ("clear",), ("pong", 1_000, 2_500),
             ("pong", 2_000, 2_500)]),
        run("expiry_applies_on_issue",
            "Issuing prunes entries older than retention, so the held count cannot creep.",
            [("issue", 0, 0), ("issue", 2 * SECOND, 2 * SECOND), ("issue", 7 * SECOND, 7 * SECOND),
             ("pong", 0, 7 * SECOND), ("pong", 2 * SECOND, 7 * SECOND)]),
        run("keepalive_cadence_unanswered_stays_bounded",
            "A peer that never answers: one keepalive PING every 2 s for 30 s holds at most four.",
            [("issue", t * 2 * SECOND, t * 2 * SECOND) for t in range(16)]),
    ]
    flood = [("issue", t1, 10) for t1 in range(1, capacity + 2)]
    flood += [("pong", 1, 20), ("pong", 2, 20), ("pong", capacity + 1, 20)]
    out.append(run("capacity_forgets_the_oldest",
                   f"Issuing a {capacity + 1}th PING forgets the oldest; a peer cannot add entries at all.",
                   flood))
    hostile = [("issue", 50 * SECOND, 50 * SECOND)]
    hostile += [("pong", t1, 50 * SECOND + i) for i, t1 in enumerate(range(50 * SECOND - 5, 50 * SECOND))]
    hostile += [("pong", 50 * SECOND, 50 * SECOND + 100), ("pong", 50 * SECOND, 50 * SECOND + 200)]
    out.append(run("guessing_neighbours_then_replaying",
                   "Guessed t1s near the real one are refused without consuming it; the real answer "
                   "matches once and its replay is refused.",
                   hostile))
    return out


def main() -> None:
    document = {
        "description": (
            "STATUS problem 158 / ADR-031 §3: keepalive PONG correlation. A PONG refreshes liveness "
            "(and feeds RTT/clock) only when its echoed t1_mono_us matches a PING this side issued on "
            "this connection within retention_us, and the match is consumed. Generated by "
            "tools/generate_keepalive_vectors.py; edit the generator, never this file."
        ),
        "constants": CONSTANTS,
        "cases": cases(),
    }
    out = Path(__file__).resolve().parent.parent / "protocol" / "vectors" / "keepalive" / "ping_ledger_vectors.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(document, indent=2) + "\n")
    print(f"wrote {out.relative_to(out.parent.parent.parent.parent)} ({len(document['cases'])} cases)")


if __name__ == "__main__":
    main()
