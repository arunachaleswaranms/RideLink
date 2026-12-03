package com.ridelink.core.security

/**
 * SEC-009: what this phone does with a display name **another phone chose** — PROTOCOL §4.5's
 * `PAIR_REQUEST.display_name` and the copy of it kept in a trusted-peer record. Pure and mirrored
 * (`RideLinkCore.DisplayNamePolicy`), pinned by `protocol/vectors/display-name/`.
 *
 * A display name is **never** an authentication or authorisation signal: identity is
 * `identity_spki_sha256` (ADR-012), pairing is the six digits (PROTOCOL §4.5.1), and nothing in this
 * file is consulted by either. The name exists so a person can tell two paired phones apart, which is
 * exactly why it must not be able to rewrite the screen it appears on.
 *
 * The rule, in order, over Unicode **scalar values** (code points — not UTF-16 units, not grapheme
 * clusters, because those two differ between the JVM, Swift and Python and this must not):
 *
 * 1. **Line breaks, tabs and Unicode space separators become one ASCII space** ([SPACE_LIKE]), so a
 *    name cannot push the six digits off the card or fake a second line.
 * 2. **Invisible and layout-changing scalars are removed** ([REMOVED]): the C0/C1 controls and DEL,
 *    every bidirectional embedding, override, isolate and mark (the "Trojan Source" set), zero-width
 *    and invisible format characters, Hangul fillers, interlinear annotation marks, the Unicode tag
 *    block, unpaired surrogates and the noncharacters U+FFFE/U+FFFF. ZWJ (U+200D) and ZWNJ (U+200C)
 *    are **kept**: Persian, Indic scripts and emoji sequences need them.
 * 3. **Runs of spaces collapse to one, and leading/trailing spaces go.**
 * 4. **At most [MAX_SCALARS] scalars**, counted as sent. A longer name keeps its first
 *    `MAX_SCALARS - 1` scalars, drops any trailing space/ZWJ/ZWNJ that cut left dangling, and ends in
 *    "…" so the user can see it was cut. 64 scalars is at most 256 bytes of UTF-8 in storage and in a
 *    log line.
 *
 * **No Unicode normalisation** (ADR-012 Amendment A7, Phase 4B P1). Amendment A5 applied NFC between
 * steps 2 and 3; `java.text.Normalizer` and Foundation's NFC disagreed on about a fifth of a
 * differential fuzz and Foundation's was not idempotent, while NFC protected nothing — a display name is
 * never compared, and a decomposed spelling renders as the precomposed one. Every step is now a lookup in
 * the explicit lists below, so the result depends on no platform's Unicode tables and
 * `sanitize(sanitize(x)) == sanitize(x)` by construction.
 *
 * Everything else — every script, emoji, combining marks, private use — passes untouched: a name
 * written in Tamil, Arabic or Japanese is as legitimate as one in English. A name that becomes empty
 * is returned empty and the caller shows its own neutral fallback.
 *
 * The rule is an **explicit** scalar list rather than a Unicode general-category lookup on purpose:
 * category (and normalisation) tables move with the Unicode version, which differs between the JDK,
 * Android's ICU, iOS and Python, and a name must sanitise identically on both phones.
 */
@Suppress("MagicNumber") // the code points *are* the rule; each range is named where it is listed
object DisplayNamePolicy {
    const val MAX_SCALARS = 64
    const val ELLIPSIS = 0x2026
    private const val SPACE = 0x20

    private val SPACE_LIKE: Set<Int> =
        setOf(0x09, 0x0A, 0x0B, 0x0C, 0x0D, 0x85, 0xA0, 0x1680, 0x202F, 0x205F, 0x2028, 0x2029, 0x3000) +
            (0x2000..0x200A)

    private val REMOVED_RANGES: List<IntRange> =
        listOf(
            0x00..0x1F, // C0 controls not already mapped to a space
            0x7F..0x9F, // DEL and the C1 controls
            0xAD..0xAD, // soft hyphen
            0x061C..0x061C, // ARABIC LETTER MARK
            0x115F..0x1160, // Hangul choseong/jungseong fillers
            0x180E..0x180E, // MONGOLIAN VOWEL SEPARATOR
            0x200B..0x200B, // ZERO WIDTH SPACE
            0x200E..0x200F, // LRM, RLM
            0x202A..0x202E, // LRE, RLE, PDF, LRO, RLO
            0x2060..0x2064, // WORD JOINER and the invisible operators
            0x2066..0x2069, // LRI, RLI, FSI, PDI
            0x206A..0x206F, // deprecated format characters
            0x3164..0x3164, // HANGUL FILLER
            0xD800..0xDFFF, // unpaired surrogates (reachable on the JVM only)
            0xFEFF..0xFEFF, // ZERO WIDTH NO-BREAK SPACE / BOM
            0xFFA0..0xFFA0, // HALFWIDTH HANGUL FILLER
            0xFFF9..0xFFFB, // interlinear annotation marks
            0xFFFE..0xFFFF, // noncharacters
            0xE0000..0xE007F, // the tag block
        )

    private const val ZWNJ = 0x200C
    private const val ZWJ = 0x200D

    fun isRemoved(scalar: Int): Boolean = REMOVED_RANGES.any { scalar in it }

    /** The sanitised form of a peer-chosen name. Never throws; linear in the input. */
    fun sanitize(raw: String): String {
        val mapped = StringBuilder(raw.length)
        raw.codePoints().forEach { scalar ->
            when {
                scalar in SPACE_LIKE -> mapped.append(' ')
                isRemoved(scalar) -> Unit
                else -> mapped.appendCodePoint(scalar)
            }
        }
        val collapsed = ArrayList<Int>(mapped.length)
        mapped.codePoints().forEach { scalar ->
            if (scalar == SPACE && (collapsed.isEmpty() || collapsed.last() == SPACE)) return@forEach
            collapsed.add(scalar)
        }
        while (collapsed.isNotEmpty() && collapsed.last() == SPACE) collapsed.removeAt(collapsed.lastIndex)
        if (collapsed.size <= MAX_SCALARS) return collapsed.toUtf16()
        val kept = ArrayList(collapsed.subList(0, MAX_SCALARS - 1))
        while (kept.isNotEmpty() && kept.last().let { it == SPACE || it == ZWJ || it == ZWNJ }) {
            kept.removeAt(kept.lastIndex)
        }
        kept.add(ELLIPSIS)
        return kept.toUtf16()
    }

    private fun List<Int>.toUtf16(): String {
        val out = StringBuilder(size)
        forEach { out.appendCodePoint(it) }
        return out.toString()
    }
}
