#!/usr/bin/env python3
"""Generate protocol/vectors/hello/hello_vectors.json.

SEC-008 / ADR-012 Amendment A9 — **HELLO carries no device metadata.** HELLO is the first frame of a
connection and is sent before either side has passed the trust gate, to any host that completes a TLS
handshake with this phone (the initiator dials the first ``_ridelink._tcp`` service it discovers).
Until SEC-008 it carried ``display_name`` (Android: manufacturer and model; iOS: the device name),
``platform``, ``os_version`` and ``app_version``. No receiver on either platform has ever read any of
them; they were disclosure with no consumer. They are removed.

What this file pins, as PROTOCOL §4.1 states it after the change:

1. **Outgoing HELLO** carries exactly ``peer_id``, ``protocol_versions``, ``session_id_proposal``,
   ``identity_spki_sha256`` and ``conn_tiebreak`` — no more, no less. The four removed keys are listed
   so both platforms can assert their absence by name. Builder rows give fixed inputs and the exact
   payload they must produce.
2. **Outgoing HELLO_ACK** carries exactly ``peer_id``, ``accepted_session_id``, ``protocol_version``,
   ``identity_spki_sha256``, ``conn_tiebreak`` and ``leader_peer_id`` — unchanged by SEC-008, pinned so
   that no metadata can be added to the acceptor's half either.
3. **Incoming HELLO** is read by the acceptor for ``peer_id`` (16 lowercase ASCII hex), ``conn_tiebreak``
   (32 lowercase ASCII hex) and ``session_id_proposal`` (a string) — any of them missing or malformed
   is ``malformed_frame`` and no HELLO_ACK is written — and, after the HELLO_ACK, for the advisory
   ``identity_spki_sha256``: absent means nothing to cross-check; present it must be ``"sha256:"`` and
   64 lowercase hex or the result is ``malformed_frame``. Then PROTOCOL §4.1's pin decision, in its
   order: advertised but different from the certificate's SPKI → ``identity_mismatch``; no stored pin →
   pairing required; stored pin equal → trusted; stored pin different → ``pin_mismatch``.
   **PROTOCOL §2 rule 1 makes every other field ignorable**, so a HELLO from an earlier v1 build that
   still sends the four removed keys — including with hostile types or sizes — is decided exactly as
   the same HELLO without them. Every legacy row has a twin without the metadata and the same verdict.

The acceptor in every incoming row has the larger ``peer_id``, so the initiator leads (ADR-010) and the
accepted session id is the initiator's proposal; that keeps every expected HELLO_ACK deterministic.
Rows whose advisory ``identity_spki_sha256`` is present but not a string, or JSON ``null``, are
deliberately absent: the two platforms treat those two hostile shapes differently today (Android
refuses ``malformed_frame``; iOS treats them as absent) and both are safe because trust never derives
from the field — recorded in STATUS, not pinned here.

Every identifier below is **fabricated** for this file: the SPKI values are SHA-256 digests of fixed
labels, never of a real key. This generator is an independent third transcription of the rules (a
plain dictionary walk, no shared code with either platform). Edit this generator, never the JSON.

Run:  python3 tools/generate_hello_vectors.py
"""

from __future__ import annotations

import hashlib
import json
import re
from pathlib import Path

PROTOCOL_VERSION = 1

HELLO_FIELDS = ["conn_tiebreak", "identity_spki_sha256", "peer_id", "protocol_versions", "session_id_proposal"]
HELLO_ACK_FIELDS = [
    "accepted_session_id",
    "conn_tiebreak",
    "identity_spki_sha256",
    "leader_peer_id",
    "peer_id",
    "protocol_version",
]
REMOVED_FROM_HELLO = ["app_version", "display_name", "os_version", "platform"]

PEER_ID = re.compile(r"[0-9a-f]{16}")
CONN_TIEBREAK = re.compile(r"[0-9a-f]{32}")
SPKI = re.compile(r"sha256:[0-9a-f]{64}")


def fabricated_spki(label: str) -> str:
    """A well-formed identity_spki_sha256 that is the digest of a label, never of a key."""
    return "sha256:" + hashlib.sha256(f"ridelink-test-vector:hello:{label}".encode("ascii")).hexdigest()


ACCEPTOR = {
    "peer_id": "fedcba9876543210",
    "conn_tiebreak": "0f1e2d3c4b5a69788796a5b4c3d2e1f0",
    "identity_spki_sha256": fabricated_spki("acceptor"),
}
REMOTE_PEER_ID = "b7c1e0d9a4f28356"
REMOTE_TIEBREAK = "5e2a9c40b7f13d86e0a4c95b28f7d613"
PROPOSAL = "01J9Z4M0Q7XK2V8R3T6Y1N5B"
PRESENTED = fabricated_spki("initiator-certificate")
OTHER = fabricated_spki("some-other-key")

LEGACY_METADATA = {
    "display_name": "Rider",
    "platform": "android",
    "os_version": "15",
    "app_version": "0.1.0 (1)",
}
HOSTILE_METADATA = {
    # Types and sizes a receiver that read these fields could have choked on. None is read.
    "display_name": "‮redaeH\u0000" + "x" * 4096,
    "platform": ["android", "ios"],
    "os_version": None,
    "app_version": {"name": 7, "code": [1, 2, 3]},
}


def fullwidth(s: str) -> str:
    return "".join(chr(ord(c) - 0x30 + 0xFF10) if c.isdigit() else c for c in s)


# --- the independent transcription ------------------------------------------------------------------


def is_text(value: object) -> bool:
    return isinstance(value, str)


def acceptor_verdict(payload: dict, presented: str, stored_pin: str | None) -> dict:
    """PROTOCOL §4.1 as the acceptor applies it, for a certificate that is structurally valid."""
    remote = payload.get("peer_id")
    tie = payload.get("conn_tiebreak")
    proposal = payload.get("session_id_proposal")
    if not (is_text(remote) and PEER_ID.fullmatch(remote) and remote.isascii()):
        return {"outcome": "rejected", "error_code": "malformed_frame", "hello_ack_sent": False}
    if not (is_text(tie) and CONN_TIEBREAK.fullmatch(tie) and tie.isascii()):
        return {"outcome": "rejected", "error_code": "malformed_frame", "hello_ack_sent": False}
    if not is_text(proposal):
        return {"outcome": "rejected", "error_code": "malformed_frame", "hello_ack_sent": False}

    leader = min(ACCEPTOR["peer_id"], remote)
    assert leader == remote, "every row keeps the initiator as leader so the HELLO_ACK is deterministic"
    ack = {
        "peer_id": ACCEPTOR["peer_id"],
        "accepted_session_id": proposal,
        "protocol_version": PROTOCOL_VERSION,
        "identity_spki_sha256": ACCEPTOR["identity_spki_sha256"],
        "conn_tiebreak": ACCEPTOR["conn_tiebreak"],
        "leader_peer_id": leader,
    }
    assert sorted(ack) == HELLO_ACK_FIELDS

    advertised = None
    if "identity_spki_sha256" in payload:
        advertised = payload["identity_spki_sha256"]
        assert is_text(advertised), "non-string advisory SPKI rows are deliberately not generated"
        if not (SPKI.fullmatch(advertised) and advertised.isascii()):
            return {"outcome": "rejected", "error_code": "malformed_frame", "hello_ack_sent": True, "hello_ack": ack}

    if advertised is not None and advertised != presented:
        return {"outcome": "rejected", "error_code": "identity_mismatch", "hello_ack_sent": True, "hello_ack": ack}
    if stored_pin is None:
        decision = "pairing_required"
    elif stored_pin == presented:
        decision = "trusted"
    else:
        return {"outcome": "rejected", "error_code": "pin_mismatch", "hello_ack_sent": True, "hello_ack": ack}
    return {
        "outcome": "success",
        "pin_decision": decision,
        "remote_peer_id": remote,
        "remote_conn_tiebreak": tie,
        "session_id": proposal,
        "hello_ack_sent": True,
        "hello_ack": ack,
    }


def hello_payload(peer_id: str, proposal: str, tiebreak: str, spki: str) -> dict:
    payload = {
        "peer_id": peer_id,
        "protocol_versions": [PROTOCOL_VERSION],
        "session_id_proposal": proposal,
        "identity_spki_sha256": spki,
        "conn_tiebreak": tiebreak,
    }
    assert sorted(payload) == HELLO_FIELDS
    assert not set(payload) & set(REMOVED_FROM_HELLO)
    return payload


# --- rows -------------------------------------------------------------------------------------------


def outgoing() -> list[dict]:
    rows = [
        ("protocol-example-identity", "b7c1e0d9a4f28356", PROPOSAL, REMOTE_TIEBREAK, fabricated_spki("builder-1")),
        ("lowest-peer-id", "0000000000000001", "01ARZ3NDEKTSV4RRFFQ69G5FAV",
         "00000000000000000000000000000001", fabricated_spki("builder-2")),
    ]
    return [
        {
            "name": name,
            "input": {"peer_id": pid, "session_id_proposal": prop, "conn_tiebreak": tie, "identity_spki_sha256": spki},
            "expected_payload": hello_payload(pid, prop, tie, spki),
        }
        for name, pid, prop, tie, spki in rows
    ]


def minimal(**overrides: object) -> dict:
    payload = hello_payload(REMOTE_PEER_ID, PROPOSAL, REMOTE_TIEBREAK, PRESENTED)
    for key, value in overrides.items():
        if value is ...:
            payload.pop(key, None)
        else:
            payload[key] = value
    return payload


def incoming() -> list[dict]:
    specs: list[tuple[str, str, dict, str | None]] = [
        # (name, note, payload, stored_pin)
        ("current-hello-unknown-peer", "First meeting: no stored pin, so pairing is required.", minimal(), None),
        ("current-hello-trusted-peer", "Trusted reconnect: the stored pin matches the certificate.", minimal(), PRESENTED),
        ("current-hello-pin-mismatch", "A stored pin for this peer_id that the certificate does not match.", minimal(), OTHER),
        ("legacy-hello-unknown-peer", "An earlier v1 build's HELLO, with all four removed fields: same verdict as without.",
         {**minimal(), **LEGACY_METADATA}, None),
        ("legacy-hello-trusted-peer", "An earlier v1 build reconnecting to a phone that already trusts it.",
         {**minimal(), **LEGACY_METADATA}, PRESENTED),
        ("legacy-hello-pin-mismatch", "The removed fields never influence the pin decision.",
         {**minimal(), **LEGACY_METADATA}, OTHER),
        ("legacy-hello-partial-metadata", "Only display_name: still ignored.",
         {**minimal(), "display_name": "Pillion"}, None),
        ("legacy-hello-hostile-metadata", "Wrong types, control and bidi characters and 4 KiB of text in the removed "
         "fields: never read, so never refused.", {**minimal(), **HOSTILE_METADATA}, PRESENTED),
        ("advisory-spki-absent", "identity_spki_sha256 is advisory; absent means nothing to cross-check.",
         minimal(identity_spki_sha256=...), None),
        ("advisory-spki-absent-trusted", "Absent advisory field, trusted pin.", minimal(identity_spki_sha256=...), PRESENTED),
        ("advisory-spki-mismatch", "A HELLO that claims a key the certificate does not carry.",
         minimal(identity_spki_sha256=OTHER), None),
        ("advisory-spki-uppercase", "Uppercase hex is refused, not normalised.",
         minimal(identity_spki_sha256=PRESENTED.upper().replace("SHA256:", "sha256:")), None),
        ("advisory-spki-wrong-length", "63 hex characters.", minimal(identity_spki_sha256=PRESENTED[:-1]), None),
        ("missing-peer-id", "peer_id is required.", minimal(peer_id=...), None),
        ("peer-id-not-a-string", "peer_id as a number.", minimal(peer_id=1234567890123456), None),
        ("peer-id-uppercase", "Uppercase hex is refused.", minimal(peer_id=REMOTE_PEER_ID.upper()), None),
        ("peer-id-fullwidth", "Fullwidth digits are not ASCII hex (SEC-011).", minimal(peer_id=fullwidth(REMOTE_PEER_ID)), None),
        ("missing-conn-tiebreak", "conn_tiebreak is required.", minimal(conn_tiebreak=...), None),
        ("conn-tiebreak-too-short", "31 hex characters.", minimal(conn_tiebreak=REMOTE_TIEBREAK[:-1]), None),
        ("missing-session-id-proposal", "session_id_proposal is required.", minimal(session_id_proposal=...), None),
        ("session-id-proposal-not-a-string", "session_id_proposal as a number.", minimal(session_id_proposal=7), None),
        ("metadata-does-not-rescue-a-malformed-hello", "The removed fields cannot stand in for a required one.",
         {**minimal(peer_id=...), **LEGACY_METADATA}, None),
    ]
    rows = []
    for name, note, payload, stored in specs:
        rows.append(
            {
                "name": name,
                "note": note,
                "presented_spki": PRESENTED,
                "stored_pin": stored,
                "payload": payload,
                "expected": acceptor_verdict(payload, PRESENTED, stored),
            }
        )
    by_name = {row["name"]: row for row in rows}
    # The invariant SEC-008's compatibility rests on: metadata never changes a verdict.
    for twin_a, twin_b in [
        ("current-hello-unknown-peer", "legacy-hello-unknown-peer"),
        ("current-hello-trusted-peer", "legacy-hello-trusted-peer"),
        ("current-hello-pin-mismatch", "legacy-hello-pin-mismatch"),
        ("current-hello-unknown-peer", "legacy-hello-partial-metadata"),
        ("current-hello-trusted-peer", "legacy-hello-hostile-metadata"),
        ("missing-peer-id", "metadata-does-not-rescue-a-malformed-hello"),
    ]:
        assert by_name[twin_a]["expected"] == by_name[twin_b]["expected"], (twin_a, twin_b)
    return rows


def main() -> None:
    document = {
        "_comment": (
            "SEC-008 (ADR-012 Amendment A9, PROTOCOL §4.1): HELLO carries no device metadata. Outgoing HELLO and "
            "HELLO_ACK field sets, exact HELLO payloads for fixed inputs, and the acceptor's verdict on incoming "
            "HELLOs — including earlier v1 HELLOs that still carry display_name/platform/os_version/app_version, "
            "which are ignored (PROTOCOL §2 rule 1). Every identifier is fabricated. Generated by "
            "tools/generate_hello_vectors.py; edit the generator, never this file."
        ),
        "protocol_version": PROTOCOL_VERSION,
        "fields": {
            "hello_payload": HELLO_FIELDS,
            "hello_ack_payload": HELLO_ACK_FIELDS,
            "removed_from_hello": REMOVED_FROM_HELLO,
        },
        "outgoing": outgoing(),
        "acceptor": ACCEPTOR,
        "incoming": incoming(),
    }
    out = Path(__file__).resolve().parent.parent / "protocol" / "vectors" / "hello" / "hello_vectors.json"
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(document, indent=2) + "\n")
    print(
        f"wrote {out.relative_to(out.parent.parent.parent.parent)} "
        f"({len(document['outgoing'])} outgoing, {len(document['incoming'])} incoming)"
    )


if __name__ == "__main__":
    main()
