#!/usr/bin/env python3
"""Generate protocol/vectors/ulid-identifiers/ulid_identifier_vectors.json.

Phase 4B P2 — every ULID-shaped identifier RideLink validates is **ASCII**: exactly 26 characters,
each one of the 32 single-byte characters of uppercase Crockford base32,
`0123456789ABCDEFGHJKMNPQRSTVWXYZ` (no `I`, `L`, `O`, `U`). Lowercase is refused, not normalised —
one canonical form, the one both platforms' `Ulid.generate()` produce. That rule is not new: Android's
`^[0-9A-HJKMNP-TV-Z]{26}$` always meant it. iOS tested membership of a `Set<Character>`, and Swift's
`Character` equality is *canonical equivalence*, so U+212A KELVIN SIGN (whose canonical decomposition
is `K`) was accepted as `K` in `manifest_id`, `transfer_id`, `queue_item_id` and `TRANSFER_OFFER`'s
`transfer_id`, which Android refused. It is the only scalar outside ASCII whose canonical
decomposition is a single Crockford character, but the rule below does not depend on that fact.

Every row is `(kind, value) -> valid`. The kinds:
  * `manifest_id`, `transfer_id` — the validating constructors (`ManifestId.parse`, `TransferId.parse`);
  * `queue_item_id` — `phase5IsUlid`, the one check every Phase 5 codec uses for `queue_item_id`;
  * `transfer_offer_transfer_id` — a whole `TRANSFER_OFFER` payload whose other fields are valid, parsed
    by `TransferCodec`, so the codec path is pinned as well as the helper beneath it.
`session_id` and `msg_id` are ULIDs too, but neither platform validates their format (neither is an
authority; PROTOCOL §2), so there is nothing to pin for them here.

This is an independent third transcription of the format — an explicit character set, no regex and no
platform code. Edit this generator, never the JSON.

Run:  python3 tools/generate_ulid_identifier_vectors.py
"""

from __future__ import annotations

import json
from pathlib import Path

ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
CROCKFORD_UPPER = frozenset(ALPHABET)
LENGTH = 26

KINDS = ["manifest_id", "transfer_id", "queue_item_id", "transfer_offer_transfer_id"]

CANONICAL = "01ARZ3NDEKTSV4RRFFQ69G5FAV"  # fabricated; position 9 is the `K` the Kelvin row replaces
assert len(CANONICAL) == LENGTH and CANONICAL[9] == "K"

# One substitution per class a permissive (Unicode-aware or case-folding) check could let through.
# Each replaces the character at position 9 (`K`), so the scalar count stays 26 unless noted.
LOOKALIKES = {
    "kelvin-sign": "K",  # KELVIN SIGN: canonically equivalent to `K` (the P2 finding)
    "angstrom-sign": "Å",  # ANGSTROM SIGN: canonically equivalent to U+00C5
    "ohm-sign": "Ω",  # OHM SIGN: canonically equivalent to U+03A9
    "fullwidth-k": "Ｋ",  # FULLWIDTH LATIN CAPITAL LETTER K: compatibility-equivalent only
    "fullwidth-digit": "１",  # FULLWIDTH DIGIT ONE
    "cyrillic-ka": "К",  # CYRILLIC CAPITAL LETTER KA: a visual look-alike
    "greek-kappa": "Κ",  # GREEK CAPITAL LETTER KAPPA: a visual look-alike
    "mathematical-bold-k": "\U0001d40a",  # an astral look-alike (one scalar, two UTF-16 units)
    "arabic-indic-digit": "١",  # ARABIC-INDIC DIGIT ONE: a decimal digit
    "k-with-combining-acute": "Ḱ",  # one grapheme, two scalars (27 scalars in all)
    "nul": "\u0000",
    "space": " ",
}


def is_valid(value: str) -> bool:
    """The rule, stated directly over scalars: 26 of them, each in the uppercase Crockford set."""
    return len(value) == LENGTH and all(c in CROCKFORD_UPPER for c in value)


def at9(substitute: str) -> str:
    return CANONICAL[:9] + substitute + CANONICAL[10:]


def rows_for(kind: str) -> list[dict]:
    cases = [
        ("canonical-accepted", CANONICAL),
        ("all-zero-accepted", "0" * LENGTH),
        ("all-z-accepted", "Z" * LENGTH),
        ("first-26-of-alphabet-accepted", ALPHABET[:LENGTH]),
        ("last-26-of-alphabet-accepted", ALPHABET[-LENGTH:]),
        # Documented case rule: lowercase is refused, not normalised.
        ("lowercase-rejected", CANONICAL.lower()),
        ("one-lowercase-letter-rejected", at9("k")),
        # Crockford excludes I, L, O and U; they are refused, never decoded as 1/1/0/V.
        ("excluded-letter-i-rejected", at9("I")),
        ("excluded-letter-l-rejected", at9("L")),
        ("excluded-letter-o-rejected", at9("O")),
        ("excluded-letter-u-rejected", at9("U")),
        ("empty-rejected", ""),
        ("one-short-rejected", CANONICAL[:-1]),
        ("one-long-rejected", CANONICAL + "0"),
        ("trailing-lf-rejected", CANONICAL + "\n"),
        ("crlf-in-last-two-rejected", CANONICAL[:-2] + "\r\n"),
        ("whole-value-fullwidth-rejected", "".join(chr(ord(c) + 0xFEE0) for c in CANONICAL)),
    ]
    cases += [(f"{label}-rejected", at9(sub)) for label, sub in LOOKALIKES.items()]

    out = []
    for label, value in cases:
        name = f"{kind}-{label}"
        valid = is_valid(value)
        assert valid == label.endswith("-accepted"), (name, value)
        out.append({"name": name, "kind": kind, "value": value, "valid": valid})
    return out


def main() -> None:
    rows = [row for kind in KINDS for row in rows_for(kind)]
    names = [r["name"] for r in rows]
    assert len(names) == len(set(names)), "duplicate row names"
    # Self-check the property the set exists for.
    assert all(r["value"].isascii() for r in rows if r["valid"])
    assert any(r["value"] == at9("K") and not r["valid"] for r in rows)
    payload = {
        "_comment": (
            "Phase 4B P2: ULID identifiers (manifest_id, transfer_id, queue_item_id, TRANSFER_OFFER's "
            "transfer_id) are exactly 26 ASCII characters of uppercase Crockford base32; never a Unicode "
            "look-alike, never canonical equivalence (Swift Character ==), never lowercase. Generated by "
            "tools/generate_ulid_identifier_vectors.py — edit the generator, not this file. Both "
            "platforms run every row through that kind's validator and must agree on `valid`."
        ),
        "_test_values_only": "Every identifier here is fabricated.",
        "alphabet": ALPHABET,
        "length": LENGTH,
        "kinds": KINDS,
        "rows": rows,
    }
    out = Path(__file__).resolve().parent.parent / "protocol" / "vectors" / "ulid-identifiers"
    out.mkdir(parents=True, exist_ok=True)
    target = out / "ulid_identifier_vectors.json"
    # ensure_ascii: the file itself carries the look-alikes as escapes, so no editor can fold them.
    target.write_text(json.dumps(payload, indent=2, ensure_ascii=True) + "\n", encoding="utf-8")
    print(f"wrote {target} ({len(rows)} rows)")


if __name__ == "__main__":
    main()
