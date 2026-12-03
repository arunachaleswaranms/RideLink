import Foundation
import RideLinkCore
@testable import RideLinkPlatform
import XCTest

/// SEC-008 (ADR-012 Amendment A9, PROTOCOL §4.1): **HELLO carries no device metadata**, and a HELLO
/// from an earlier v1 build that still does is decided exactly as one that does not. Replays
/// `protocol/vectors/hello/` — the same file Android's `HelloShapeVectorTest` replays — through the
/// **production** `ControlMessages.hello` and the **production** `ControlHandshake`: the initiator's
/// HELLO and the acceptor's HELLO_ACK are read off a real loopback connection, and every incoming
/// verdict is the real acceptor's. Nothing here re-implements a parse.
///
/// The connection is the test-only plaintext fixture with the certificate facts attached as a
/// `VectorSecurity`, because what is under test is the HELLO layer above TLS — the pin decision's
/// inputs (presented SPKI, validity) are exactly what `ChannelSecurity` hands it in production.
/// Real-TLS pairing, trusted reconnect, explicit pairing mode and revocation run the same production
/// builder in their own suites.
final class HelloShapeVectorTests: XCTestCase {
    private struct Document {
        let raw: JSONObject
        var fields: JSONObject { raw.object("fields") }
        var helloFields: [String] { fields.strings("hello_payload") }
        var ackFields: [String] { fields.strings("hello_ack_payload") }
        var removed: [String] { fields.strings("removed_from_hello") }
        var acceptor: JSONObject { raw.object("acceptor") }
        var outgoing: [JSONObject] { raw.objects("outgoing") }
        var incoming: [JSONObject] { raw.objects("incoming") }
    }

    private func document() throws -> Document {
        let data = try JSONSerialization.data(withJSONObject: Vectors.loadJSON("hello/hello_vectors.json"))
        guard case .object(let raw) = try JSONDecoder().decode(JSONValue.self, from: data) else {
            XCTFail("hello vectors are not a JSON object")
            throw CocoaError(.fileReadCorruptFile)
        }
        return Document(raw: raw)
    }

    func testTheHelloBuilderProducesExactlyTheVectorsPayloadForFixedInputs() throws {
        let doc = try document()
        XCTAssertFalse(doc.outgoing.isEmpty, "premise: the outgoing table is present")
        for row in doc.outgoing {
            let input = row.object("input")
            let envelope = ControlMessages.hello(
                localPeerId: PeerId(input.text("peer_id")),
                sessionId: SessionId(input.text("session_id_proposal")),
                seq: 1,
                sentAtMonoUs: 1,
                sessionIdProposal: SessionId(input.text("session_id_proposal")),
                connTiebreak: ConnTiebreak(input.text("conn_tiebreak")),
                identitySpkiSha256: SpkiHash(input.text("identity_spki_sha256"))
            )
            XCTAssertEqual(envelope.payload, row.object("expected_payload"), row.text("name"))
            XCTAssertEqual(envelope.payload.keys.sorted(), doc.helloFields, row.text("name"))
        }
    }

    func testTheProductionInitiatorWritesAHelloWithExactlyTheVectorsFieldsAndNoneOfTheRemovedOnes() async throws {
        let doc = try document()
        let initiator = doc.outgoing[0].object("input")
        let local = LocalHandshakeIdentity(
            displayName: "Pillion iPhone",
            platform: "ios",
            connTiebreak: ConnTiebreak(initiator.text("conn_tiebreak")),
            identitySpkiSha256: SpkiHash(initiator.text("identity_spki_sha256"))
        )
        let (sut, peer) = try await loopback(sutIsInitiator: true, presented: SpkiHash(doc.acceptor.text("identity_spki_sha256")))
        defer {
            sut.close()
            peer.close()
        }
        let outcome = Task {
            try await ControlHandshake.performAsInitiator(
                socket: sut,
                localPeerId: PeerId(initiator.text("peer_id")),
                seqCounter: SeqCounter(),
                monotonicNowUs: { 1 },
                local: local,
                trustedPeers: InMemoryTrustedPeerStore()
            )
        }
        guard case .frame(let hello, _) = await peer.readFrame() else {
            return XCTFail("the initiator wrote no HELLO")
        }
        peer.close()
        guard case .connectionClosed = try await outcome.value else {
            return XCTFail("premise: the initiator sees the peer close before any HELLO_ACK")
        }

        XCTAssertEqual(hello.type, "HELLO")
        let payload = hello.payload
        XCTAssertEqual(payload.keys.sorted(), doc.helloFields, "the HELLO field set")
        for key in doc.removed { XCTAssertNil(payload[key], "HELLO still discloses \(key)") }
        // The display name the composition root supplies is for PAIR_REQUEST only (PROTOCOL §4.5).
        XCTAssertFalse(payload.values.contains(.string("Pillion iPhone")), "the device name reached HELLO")
        XCTAssertEqual(payload["peer_id"], .string(initiator.text("peer_id")))
        XCTAssertEqual(payload["conn_tiebreak"], .string(initiator.text("conn_tiebreak")))
        XCTAssertEqual(payload["identity_spki_sha256"], .string(initiator.text("identity_spki_sha256")))
        XCTAssertEqual(payload["protocol_versions"], .array([.number(1)]))
        XCTAssertEqual(payload["session_id_proposal"], .string(hello.sessionId))
    }

    func testEveryIncomingHelloGetsTheVectorsVerdictFromTheProductionAcceptorMetadataOrNot() async throws {
        let doc = try document()
        XCTAssertGreaterThanOrEqual(doc.incoming.count, 20, "premise: the incoming table is present")
        for row in doc.incoming { try await assertIncoming(row, doc) }
    }

    private func assertIncoming(_ row: JSONObject, _ doc: Document) async throws {
        let name = row.text("name")
        let payload = row.object("payload")
        let expected = row.object("expected")
        let presented = SpkiHash(row.text("presented_spki"))
        var seeded: [TrustedPeer] = []
        if case .string(let pin) = row["stored_pin"], case .string(let peerId) = payload["peer_id"] {
            seeded.append(TrustedPeer(
                peerId: PeerId(peerId),
                identitySpkiSha256: SpkiHash(pin),
                displayName: "peer",
                pairedAtEpochSeconds: 1,
                lastSeenAtEpochSeconds: 1
            ))
        }
        let trust = InMemoryTrustedPeerStore(seeded)
        let acceptor = doc.acceptor
        let local = LocalHandshakeIdentity(
            displayName: "acceptor",
            platform: "ios",
            connTiebreak: ConnTiebreak(acceptor.text("conn_tiebreak")),
            identitySpkiSha256: SpkiHash(acceptor.text("identity_spki_sha256"))
        )
        let (sut, peer) = try await loopback(sutIsInitiator: false, presented: presented)
        defer {
            sut.close()
            peer.close()
        }
        let outcome = Task {
            try await ControlHandshake.performAsAcceptor(
                socket: sut,
                localPeerId: PeerId(acceptor.text("peer_id")),
                seqCounter: SeqCounter(),
                monotonicNowUs: { 1 },
                local: local,
                trustedPeers: trust
            )
        }
        try await peer.writeFrame(Envelope(
            v: 1, type: "HELLO", sessionId: "01J9Z4M0Q7XK2V8R3T6Y1N5B", senderId: "b7c1e0d9a4f28356",
            msgId: "01J9Z4M128H3PQ4R5S6T7U8V9W", seq: 1, sentAtMonoUs: 1, payload: payload
        ))
        let ackSent = expected["hello_ack_sent"] == .bool(true)
        if ackSent {
            guard case .frame(let ack, _) = await peer.readFrame() else {
                return XCTFail("\(name): no HELLO_ACK")
            }
            XCTAssertEqual(ack.type, "HELLO_ACK", name)
            XCTAssertEqual(ack.payload.keys.sorted(), doc.ackFields, "\(name): HELLO_ACK field set")
            XCTAssertEqual(ack.payload, expected.object("hello_ack"), "\(name): HELLO_ACK payload")
        }
        let result = try await outcome.value
        switch (expected.text("outcome"), result) {
        case let ("success", .success(remotePeerId, remoteConnTiebreak, sessionId, _, peerSpki, pinDecision)):
            XCTAssertEqual(remotePeerId.value, expected.text("remote_peer_id"), name)
            XCTAssertEqual(remoteConnTiebreak.value, expected.text("remote_conn_tiebreak"), name)
            XCTAssertEqual(sessionId.value, expected.text("session_id"), name)
            XCTAssertEqual(peerSpki, presented, name)
            let decision: String
            switch pinDecision {
            case .trusted: decision = "trusted"
            case .pairingRequired: decision = "pairing_required"
            case .refused: return XCTFail("\(name): a success never carries a refusal")
            }
            XCTAssertEqual(decision, expected.text("pin_decision"), name)
        case let ("rejected", .rejected(errorCode)):
            XCTAssertEqual(errorCode, expected.text("error_code"), name)
        default:
            XCTFail("\(name): expected \(expected.text("outcome")), got \(result)")
        }
        if !ackSent {
            // Nothing was written back: the next read sees the acceptor's side close, not a frame.
            sut.close()
            guard case .connectionClosed = await peer.readFrame() else {
                return XCTFail("\(name): a malformed HELLO must get no HELLO_ACK")
            }
        }
    }

    /// A real loopback TCP pair: the side under test carries `VectorSecurity`; the scripted peer none.
    private func loopback(
        sutIsInitiator: Bool,
        presented: SpkiHash
    ) async throws -> (sut: ControlConnection, peer: ControlConnection) {
        let plaintext = PlaintextControlChannelFixture()
        let listener = try await plaintext.bind()
        defer { listener.close() }
        async let acceptedFuture = listener.accept(timeoutMs: 10_000)
        let dialled = try await plaintext.connect(host: "127.0.0.1", port: listener.localPort)
        let accepted = try await acceptedFuture
        let (sut, peer) = sutIsInitiator ? (dialled, accepted) : (accepted, dialled)
        sut.attachSecurity(VectorSecurity(peerIdentitySpkiSha256: presented))
        return (sut, peer)
    }
}

/// The two certificate facts PROTOCOL §4.1's pin decision reads, as a vector row states them.
private struct VectorSecurity: ChannelSecurity {
    let peerIdentitySpkiSha256: SpkiHash
    let peerCertificateStructurallyValid = true
    let negotiatedProtocolDescription = "VECTOR"

    func deriveSas6() -> String? { nil }
}

private extension Dictionary where Key == String, Value == JSONValue {
    func text(_ key: String) -> String {
        guard case .string(let value) = self[key] else { return "" }
        return value
    }

    func object(_ key: String) -> JSONObject {
        guard case .object(let value) = self[key] else { return [:] }
        return value
    }

    func objects(_ key: String) -> [JSONObject] {
        guard case .array(let values) = self[key] else { return [] }
        return values.compactMap { value in
            if case .object(let object) = value { return object }
            return nil
        }
    }

    func strings(_ key: String) -> [String] {
        guard case .array(let values) = self[key] else { return [] }
        return values.compactMap { value in
            if case .string(let text) = value { return text }
            return nil
        }
    }
}
