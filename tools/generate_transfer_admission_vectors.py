#!/usr/bin/env python3
"""Generate protocol/vectors/transfer-admission/transfer_admission_vectors.json.

SEC-012 — a trusted peer must not be able to fill this phone's disk or memory through a transfer this
phone asked for (PROTOCOL §8.2, ADR-023 Amendment A8). Two pure rules, both pinned here:

* `admission`: may the offered file be written at all? In order — size outside 0..2 GiB ->
  OUT_OF_RANGE; no manifest entry -> NOT_IN_MANIFEST; offer size != manifest size -> SIZE_MISMATCH;
  free space unreadable -> STORAGE_UNKNOWN; free - reserve < size -> INSUFFICIENT_STORAGE; else ADMIT.
  The reserve is 256 MiB.
* `byte_budget`: chunk by chunk, a chunk is admitted only if the running total stays <= the declared
  size; a refused chunk counts nothing. `complete` means exactly the declared size arrived.

An independent third transcription of the prose, sharing no code with either platform. Edit this
generator, never the JSON.

Run:  python3 tools/generate_transfer_admission_vectors.py
"""

from __future__ import annotations

import json
from pathlib import Path

MAX_TRANSFER_BYTES = 2_147_483_648
STORAGE_RESERVE_BYTES = 268_435_456
CHUNK = 65_536
MIB = 1_048_576
GIB = 1_073_741_824


def admission(offered: int, manifest: int | None, available: int | None, reserve: int = STORAGE_RESERVE_BYTES) -> str:
    if offered < 0 or offered > MAX_TRANSFER_BYTES:
        return "OUT_OF_RANGE"
    if manifest is None:
        return "NOT_IN_MANIFEST"
    if offered != manifest:
        return "SIZE_MISMATCH"
    if available is None or available < 0:
        return "STORAGE_UNKNOWN"
    if available - reserve < offered:
        return "INSUFFICIENT_STORAGE"
    return "ADMIT"


def budget(expected: int, chunks: list[int]) -> tuple[list[bool], int, bool]:
    received = 0
    admitted = []
    for n in chunks:
        ok = 0 <= n <= expected - received
        if ok:
            received += n
        admitted.append(ok)
    return admitted, received, received == expected


def a_row(name: str, offered: int, manifest: int | None, available: int | None, expect: str, note: str = "") -> dict:
    assert admission(offered, manifest, available) == expect, name
    out = {"name": name, "offered_size_bytes": offered, "manifest_size_bytes": manifest, "available_bytes": available, "expect": expect}
    if note:
        out["_note"] = note
    return out


def b_row(name: str, expected: int, chunks: list[int], admitted: list[bool], received: int, complete: bool, note: str = "") -> dict:
    assert budget(expected, chunks) == (admitted, received, complete), name
    out = {"name": name, "expected_bytes": expected, "chunks": chunks, "admitted": admitted, "received_bytes": received, "complete": complete}
    if note:
        out["_note"] = note
    return out


def build() -> dict:
    ten_mib = 10 * MIB
    admissions = [
        a_row("ordinary-track-admitted", ten_mib, ten_mib, 8 * GIB, "ADMIT"),
        a_row("empty-file-admitted", 0, 0, STORAGE_RESERVE_BYTES, "ADMIT", "A zero-byte file needs only the reserve."),
        a_row("max-size-admitted-with-room", MAX_TRANSFER_BYTES, MAX_TRANSFER_BYTES, MAX_TRANSFER_BYTES + STORAGE_RESERVE_BYTES, "ADMIT"),
        a_row("exactly-size-plus-reserve-admitted", ten_mib, ten_mib, ten_mib + STORAGE_RESERVE_BYTES, "ADMIT"),
        a_row("one-byte-short-of-reserve-refused", ten_mib, ten_mib, ten_mib + STORAGE_RESERVE_BYTES - 1, "INSUFFICIENT_STORAGE"),
        a_row("full-disk-refused", ten_mib, ten_mib, 0, "INSUFFICIENT_STORAGE"),
        a_row("less-free-than-reserve-refused-even-for-tiny-file", 1, 1, STORAGE_RESERVE_BYTES - 1, "INSUFFICIENT_STORAGE"),
        a_row("free-space-unreadable-fails-closed", ten_mib, ten_mib, None, "STORAGE_UNKNOWN"),
        a_row("negative-free-space-fails-closed", ten_mib, ten_mib, -1, "STORAGE_UNKNOWN"),
        a_row("offer-larger-than-manifest-refused", 2 * ten_mib, ten_mib, 8 * GIB, "SIZE_MISMATCH", "A provider may not substitute a larger file at offer time."),
        a_row("offer-smaller-than-manifest-refused", ten_mib - 1, ten_mib, 8 * GIB, "SIZE_MISMATCH"),
        a_row("not-in-manifest-refused", ten_mib, None, 8 * GIB, "NOT_IN_MANIFEST"),
        a_row("over-protocol-maximum-refused", MAX_TRANSFER_BYTES + 1, MAX_TRANSFER_BYTES + 1, 64 * GIB, "OUT_OF_RANGE", "Even when the manifest agrees and the disk has room."),
        a_row("negative-offer-refused", -1, -1, 8 * GIB, "OUT_OF_RANGE"),
        a_row("size-checked-before-storage", 2 * ten_mib, ten_mib, None, "SIZE_MISMATCH", "Refusals are reported in order; a mismatched offer is a mismatch even when storage is unknown."),
        a_row("manifest-checked-before-storage", ten_mib, None, 0, "NOT_IN_MANIFEST"),
    ]
    budgets = [
        b_row("exact-chunks-complete", 2 * CHUNK + 10, [CHUNK, CHUNK, 10], [True, True, True], 2 * CHUNK + 10, True),
        b_row("one-byte-over-refused", 2 * CHUNK + 10, [CHUNK, CHUNK, 11], [True, True, False], 2 * CHUNK, False, "chunk_count allows the last chunk to be 64 KiB; the budget allows exactly size_bytes."),
        b_row("full-last-chunk-over-declared-refused", CHUNK + 1, [CHUNK, CHUNK], [True, False], CHUNK, False),
        b_row("refused-chunk-counts-nothing", 100, [60, 50, 40], [True, False, True], 100, True, "A refusal ends the transfer in practice; the budget itself never over-counts."),
        b_row("short-file-incomplete", 3 * CHUNK, [CHUNK, CHUNK], [True, True], 2 * CHUNK, False),
        b_row("empty-file-complete-with-no-chunks", 0, [], [], 0, True),
        b_row("empty-file-refuses-any-byte", 0, [1], [False], 0, True),
        b_row("zero-length-chunk-admitted", 10, [0, 10], [True, True], 10, True),
        b_row("negative-chunk-refused", 10, [-1, 10], [False, True], 10, True),
    ]
    return {"admission": admissions, "byte_budget": budgets}


def main() -> None:
    tables = build()
    for table in tables.values():
        names = [r["name"] for r in table]
        assert len(names) == len(set(names)), "duplicate row names"
    payload = {
        "_comment": (
            "SEC-012 — transfer admission and the receive byte budget (PROTOCOL §8.2, ADR-023 Amendment A8). "
            "Generated by tools/generate_transfer_admission_vectors.py, an independent third transcription. "
            "Edit the generator, never this file."
        ),
        "_invariants": [
            "Nothing is written to disk unless admission is ADMIT.",
            "Refusals are reported in the documented order.",
            "A chunk that would take the total past expected_bytes is refused before it reaches disk.",
        ],
        "constants": {
            "max_transfer_bytes": MAX_TRANSFER_BYTES,
            "storage_reserve_bytes": STORAGE_RESERVE_BYTES,
        },
        **tables,
    }
    out = Path(__file__).resolve().parent.parent / "protocol" / "vectors" / "transfer-admission" / "transfer_admission_vectors.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")
    print(f"wrote {sum(len(t) for t in tables.values())} rows to {out}")


if __name__ == "__main__":
    main()
