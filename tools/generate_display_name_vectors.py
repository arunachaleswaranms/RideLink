#!/usr/bin/env python3
"""Generate protocol/vectors/display-name/display_name_vectors.json.

SEC-009 — a display name another phone chose (PROTOCOL §4.5 `PAIR_REQUEST.display_name`, and the copy
kept in a trusted-peer record) is untrusted text that ends up on the pairing screen, in the paired-
phones list and in storage. Both platforms sanitise it with one rule; this file pins that rule.

This is an independent third transcription of the rule in PROTOCOL §4.5 / ADR-012 Amendments A5
and A7 — written from the prose, over explicit code-point lists. It shares no code with either
platform. Edit this generator, never the JSON.

The rule, over Unicode scalar values:
  1. tab/line breaks/space separators -> one U+0020;
  2. remove controls, bidi controls, invisible format characters, Hangul fillers, interlinear
     annotation, the tag block, surrogates and U+FFFE/U+FFFF (ZWJ and ZWNJ are kept);
  3. collapse runs of U+0020, trim both ends;
  4. at most 64 scalars: else the first 63, minus trailing U+0020/ZWJ/ZWNJ, then U+2026.

**No Unicode normalisation** (ADR-012 Amendment A7, Phase 4B P1). Amendment A5 applied NFC as a
third step; the JVM's `java.text.Normalizer` and Foundation's `precomposedStringWithCanonicalMapping`
disagreed on ~20% of a differential fuzz, and Foundation's result was not even idempotent. Every step
above is a lookup in an explicit scalar list, so the rule no longer depends on any platform's Unicode
tables at all, and `sanitize(sanitize(x)) == sanitize(x)` holds by construction (`main` checks it on
every row). No row contains an unpaired surrogate (a Swift String cannot hold one; the JVM-only case
is a Kotlin unit test instead).

Run:  python3 tools/generate_display_name_vectors.py
"""

from __future__ import annotations

import json
from pathlib import Path

MAX_SCALARS = 64
ELLIPSIS = "…"

SPACE_LIKE = {0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x85, 0xA0, 0x1680, 0x202F, 0x205F, 0x2028, 0x2029, 0x3000}
SPACE_LIKE |= set(range(0x2000, 0x200B))

REMOVED = [
    (0x00, 0x1F),
    (0x7F, 0x9F),
    (0xAD, 0xAD),
    (0x061C, 0x061C),
    (0x115F, 0x1160),
    (0x180E, 0x180E),
    (0x200B, 0x200B),
    (0x200E, 0x200F),
    (0x202A, 0x202E),
    (0x2060, 0x2064),
    (0x2066, 0x2069),
    (0x206A, 0x206F),
    (0x3164, 0x3164),
    (0xD800, 0xDFFF),
    (0xFEFF, 0xFEFF),
    (0xFFA0, 0xFFA0),
    (0xFFF9, 0xFFFB),
    (0xFFFE, 0xFFFF),
    (0xE0000, 0xE007F),
]


def removed(cp: int) -> bool:
    return any(lo <= cp <= hi for lo, hi in REMOVED)


def sanitize(raw: str) -> str:
    mapped = []
    for ch in raw:
        cp = ord(ch)
        if cp in SPACE_LIKE:
            mapped.append(" ")
        elif not removed(cp):
            mapped.append(ch)
    collapsed: list[str] = []
    for ch in mapped:
        if ch == " " and (not collapsed or collapsed[-1] == " "):
            continue
        collapsed.append(ch)
    while collapsed and collapsed[-1] == " ":
        collapsed.pop()
    if len(collapsed) <= MAX_SCALARS:
        return "".join(collapsed)
    kept = collapsed[: MAX_SCALARS - 1]
    while kept and kept[-1] in (" ", "‍", "‌"):
        kept.pop()
    kept.append(ELLIPSIS)
    return "".join(kept)


def row(name: str, raw: str, expect: str, note: str = "") -> dict:
    actual = sanitize(raw)
    assert actual == expect, f"{name}: computed {actual!r} != declared {expect!r}"
    assert len(actual) <= MAX_SCALARS, name
    out = {"name": name, "input": raw, "expect": expect, "expect_scalars": len(actual)}
    if note:
        out["_note"] = note
    return out


def build() -> list[dict]:
    a64 = "a" * 64
    rows = [
        # --- legitimate names pass unchanged --------------------------------------------------
        row("ascii", "Rider's Pixel", "Rider's Pixel"),
        row("ascii-punctuation", "Arun (OnePlus Nord 5) #2", "Arun (OnePlus Nord 5) #2"),
        row("tamil", "அருண் போன்", "அருண் போன்"),
        row("arabic-rtl-letters-kept", "هاتف أحمد", "هاتف أحمد", "RTL letters are not bidi controls and are kept."),
        row("hebrew", "הטלפון של דנה", "הטלפון של דנה"),
        row("japanese", "太郎のiPhone", "太郎のiPhone"),
        row("cyrillic", "Телефон Ивана", "Телефон Ивана"),
        row("devanagari-with-zwj", "क्‍ष", "क्‍ष", "ZWJ is kept: Indic scripts need it."),
        row("persian-zwnj", "می‌خواهم", "می‌خواهم", "ZWNJ is kept: Persian needs it."),
        row("emoji-zwj-family", "Dad \U0001F468‍\U0001F469‍\U0001F467", "Dad \U0001F468‍\U0001F469‍\U0001F467"),
        row("emoji-flag-regional-indicators", "\U0001F1EE\U0001F1F3 Rider", "\U0001F1EE\U0001F1F3 Rider"),
        row("emoji-variation-selector-kept", "❤️ bike", "❤️ bike"),
        row("precomposed-letter-kept", "Zoë", "Zoë"),
        row("private-use-kept", "Rider ", "Rider "),
        # --- empty and whitespace ---------------------------------------------------------------
        row("empty", "", ""),
        row("spaces-only", "     ", ""),
        row("whitespace-controls-only", "\t\n\r  ", ""),
        row("leading-trailing-spaces-trimmed", "   Pillion   ", "Pillion"),
        row("inner-space-runs-collapse", "Rider    One", "Rider One"),
        row("nbsp-and-ideographic-space-become-spaces", "Rider 　One", "Rider One"),
        row("en-quad-to-hair-space-become-spaces", "a b c d", "a b c d"),
        # --- line breaks cannot fake a second line ------------------------------------------------
        row("lf", "Rider\nVerified phone", "Rider Verified phone"),
        row("crlf", "Rider\r\nVerified", "Rider Verified"),
        row("tab", "Rider\tOne", "Rider One"),
        row("nel-ls-ps", "a\u0085b c d", "a b c d"),
        row("vertical-tab-form-feed", "a\u000bb\u000cc", "a b c"),
        # --- controls removed ---------------------------------------------------------------------
        row("nul", "Rid\u0000er", "Rider"),
        row("escape-sequence-text-kept-escape-removed", "\u001b[31mRed", "[31mRed", "The ESC is removed; the printable remainder is harmless text."),
        row("bell-and-del", "a\u0007b\u007fc", "abc"),
        row("c1-controls", "a\u0080b\u009bc\u009fd", "abcd"),
        # --- bidirectional controls removed (Trojan Source) -------------------------------------
        row("rlo-override", "Rider‮3pm.exe", "Rider3pm.exe", "RLO would display the tail reversed."),
        row("lro-pdf", "‭abc‬", "abc"),
        row("rle-lre", "‫x‪y", "xy"),
        row("isolates", "⁦a⁧b⁨c⁩", "abc"),
        row("lrm-rlm-alm", "a‎b‏c؜d", "abcd"),
        row("bidi-spoof-of-digits", "Code ‮654321‬", "Code 654321", "A name must never be able to pose as reordered digits."),
        # --- invisible format characters removed --------------------------------------------------
        row("zero-width-space", "Ri​der", "Rider"),
        row("bom-and-word-joiner", "﻿Ri⁠der", "Rider"),
        row("soft-hyphen", "Ri­der", "Rider"),
        row("invisible-operators", "a⁡b⁢c⁣d⁤e", "abcde"),
        row("deprecated-format", "a⁪b⁯c", "abc"),
        row("mongolian-vowel-separator", "a᠎b", "ab"),
        row("hangul-fillers", "ㅤᅟᅠﾠ", "", "A name made only of Hangul fillers renders blank; it becomes empty."),
        row("interlinear-annotation", "a￹b￺c￻d", "abcd"),
        row("noncharacters", "a￾b￿c", "abc"),
        row("tag-characters", "Rider\U000E0041\U000E0042\U000E007F", "Rider", "Invisible tag text ('ASCII smuggling') is removed."),
        # --- no normalisation: what was sent is kept, scalar for scalar (ADR-012 A7) -----------------
        row("decomposed-letter-kept-as-sent", "Zoë", "Zoë",
            "Not composed: the rule applies no normalisation, so it cannot depend on a platform's tables."),
        row("decomposed-angstrom-kept-as-sent", "Å", "Å"),
        row("removal-does-not-compose", "e​́", "é", "Only the ZWSP goes; nothing is recomposed."),
        row("singleton-kelvin-sign-kept", "K", "K", "NFC would map it to K; a display name is shown, never compared."),
        row("singleton-ohm-sign-kept", "Rider Ω", "Rider Ω"),
        row("cjk-compatibility-ideograph-kept", "豈", "豈"),
        # Phase 4 cumulative review P1: inputs on which the JVM's and Foundation's NFC disagreed.
        row("p1-tibetan-vowel-sign-ii-kept", "Àཱིᷫ", "Àཱིᷫ",
            "U+0F73 was decomposed and reordered differently by the two NFC implementations; Foundation's was not idempotent."),
        row("p1-combining-order-kept", "еཱི̎ླྀ", "еཱི̎ླྀ"),
        row("p1-old-hangul-jamo-not-composed", "ᄁᅶ", "ᄁᅶ",
            "Foundation composed this old-Hangul pair into the unrelated syllable U+B098; the JVM did not."),
        row("p1-unicode-16-marks-kept-in-order", " ⃓︯\U000113ce", "⃓︯\U000113ce",
            "The leading EN QUAD becomes a space and is trimmed; the marks are not reordered."),
        row("p1-musical-symbol-kept", "\U0001d15eֳཱི᫅", "\U0001d15eֳཱི᫅"),
        # --- length ---------------------------------------------------------------------------------
        row("exactly-64-ascii", a64, a64),
        row("65-ascii-truncated", "a" * 65, "a" * 63 + ELLIPSIS),
        row("very-long-ascii-truncated", "b" * 5000, "b" * 63 + ELLIPSIS),
        row("64-after-collapse-not-truncated", "  " + "c" * 64 + "  ", "c" * 64),
        row("64-emoji-not-truncated", "\U0001F600" * 64, "\U0001F600" * 64, "Measured in scalars, not UTF-16 units: 64 astral scalars fit."),
        row("65-emoji-truncated", "\U0001F600" * 65, "\U0001F600" * 63 + ELLIPSIS),
        row("truncation-drops-trailing-space", "d" * 62 + " " + "e" * 10, "d" * 62 + ELLIPSIS),
        row("truncation-drops-dangling-zwj", "f" * 62 + "‍" + "g" * 10, "f" * 62 + ELLIPSIS),
        row("truncation-counts-after-removal", "​" * 100 + "h" * 64, "h" * 64, "Removed scalars do not count toward the limit."),
        row("tamil-long-truncated", "அ" * 70, "அ" * 63 + ELLIPSIS),
        row("decomposed-counts-every-scalar", "é" * 33, "é" * 31 + "e" + ELLIPSIS,
            "The limit is 64 Unicode scalar values as sent; a decomposed name reaches it sooner."),
        # --- combinations -----------------------------------------------------------------------------
        row("multiline-bidi-and-padding", "  ‮Verified‬\n\nPhone​  ", "Verified Phone"),
    ]
    return rows


def main() -> None:
    rows = build()
    names = [r["name"] for r in rows]
    assert len(names) == len(set(names)), "duplicate row names"
    for r in rows:  # idempotent by construction; checked rather than assumed
        assert sanitize(r["expect"]) == r["expect"], r["name"]
    payload = {
        "_comment": (
            "SEC-009 — the one rule both platforms apply to a display name another phone chose "
            "(PROTOCOL §4.5, ADR-012 Amendments A5 and A7). Generated by tools/generate_display_name_vectors.py, "
            "an independent third transcription of the rule. Edit the generator, never this file."
        ),
        "_invariants": [
            "expect is compared scalar by scalar (Swift String == is canonical equivalence and would hide a composed or reordered result).",
            "expect never contains a removed scalar, a line break, a leading/trailing space or two adjacent spaces.",
            "sanitize(expect) == expect: the rule is idempotent.",
            "No Unicode normalisation is applied (ADR-012 Amendment A7): every surviving input scalar is kept, in order.",
            "expect_scalars <= max_scalars.",
            "A display name is never an authentication or authorisation input.",
        ],
        "constants": {"max_scalars": MAX_SCALARS, "ellipsis": ELLIPSIS},
        "rows": rows,
    }
    out = Path(__file__).resolve().parent.parent / "protocol" / "vectors" / "display-name" / "display_name_vectors.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(payload, indent=2, ensure_ascii=True) + "\n", encoding="utf-8")
    print(f"wrote {len(rows)} rows to {out}")


if __name__ == "__main__":
    main()
