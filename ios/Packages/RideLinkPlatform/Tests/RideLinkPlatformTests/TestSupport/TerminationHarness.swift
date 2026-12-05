import Foundation
import XCTest
@testable import RideLinkCore
@testable import RideLinkPlatform

/// Shared by STATUS §4 problem 158's regressions (ADR-031): a phone under test over real TLS 1.3 with a
/// trusted peer, the event log, and the "fill the send path until a write parks" step. Mirrors the
/// harness the Android tests of the same names build inline.
enum TerminationHarness {
    static let monotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 1000) }
    /// Ten times slower, for the phone under test where its own keepalive must not end the session inside
    /// the window a test measures. Every deadline is still real time.
    static let slowMonotonic: @Sendable () -> Int64 = { Int64(DispatchTime.now().uptimeNanoseconds / 10_000) }

    static func nowNs() -> UInt64 { DispatchTime.now().uptimeNanoseconds }

    static func msSince(_ startedNs: UInt64) -> UInt64 { (nowNs() - startedNs) / 1_000_000 }

    final class EventLog: @unchecked Sendable {
        private let lock = NSLock()
        private var recorded: [ControlEvent] = []
        func add(_ event: ControlEvent) { lock.lock(); recorded.append(event); lock.unlock() }
        var linkLosses: [(RideLinkPlatform.LinkLossReason, Int64?)] {
            lock.lock(); defer { lock.unlock() }
            return recorded.compactMap { if case .linkLost(let reason, let generation) = $0 { return (reason, generation) } else { return nil } }
        }
        var connects: Int {
            lock.lock(); defer { lock.unlock() }
            return recorded.filter { if case .connected = $0 { return true } else { return false } }.count
        }
    }

    final class Stamp: @unchecked Sendable {
        private let lock = NSLock()
        private var value: UInt64
        init(_ initial: UInt64) { value = initial }
        func set(_ newValue: UInt64) { lock.lock(); value = newValue; lock.unlock() }
        var get: UInt64 { lock.lock(); defer { lock.unlock() }; return value }
    }

    final class Counter: @unchecked Sendable {
        private let lock = NSLock()
        private var count = 0
        func increment() { lock.lock(); count += 1; lock.unlock() }
        var value: Int { lock.lock(); defer { lock.unlock() }; return count }
    }

    struct Live {
        let sut: ControlSessionManager
        let generation: Int64
        let log: EventLog
        let peerSocket: ControlConnection
        let sessionId: SessionId
        let sutPeer: TestPeer
        let peer: TestPeer
        let port: UInt16
    }

    /// A trusted peer that completes `HELLO` and then neither reads nor writes unless the test does.
    static func connect(clock: @escaping @Sendable () -> Int64 = monotonic) async throws -> Live {
        let (sutPeer, peer) = try TestSessions.pairedPeers("1111111111111111", "9999999999999999")
        let sut = ControlSessionManager(
            localPeerId: sutPeer.peerId,
            channel: sutPeer.channel(),
            trustedPeers: sutPeer.trustedPeers,
            monotonicNowUs: clock,
            nowEpochSeconds: { TestTlsSupport.nowEpochSeconds })
        let log = EventLog()
        await sut.setOnEvent { log.add($0) }
        let port = try await sut.startListening(local: sutPeer.local)
        let (socket, outcome) = try await HostileHosts.helloAs(peer, port: port, host: HostileHosts.peerHost)
        guard case .success(_, _, let sessionId, _, _, _) = outcome else {
            socket.close()
            await sut.shutdown()
            XCTFail("a paired peer's HELLO must succeed, got \(outcome)")
            throw ControlTransportError.notReady
        }
        let connected = await HostileHosts.eventually { await sut.diagnostics.controlState == .connected }
        XCTAssertTrue(connected)
        let generation = try XCTUnwrap(sut.liveAuthenticatedGeneration())
        return Live(sut: sut, generation: generation, log: log, peerSocket: socket, sessionId: sessionId,
                    sutPeer: sutPeer, peer: peer, port: port)
    }

    /// Sends `VOICE_STATE` through the real relay until one send has not completed for `stallMs`: the
    /// peer is not reading, both directions' buffers are full, and the send is parked on
    /// `Network.framework`'s completion. Returns the sending task, which ends when a send reports failure.
    static func stallSendPath(_ live: Live, stallMs: UInt64 = 1_000) async throws -> Task<Void, Never> {
        let relay = await live.sut.voiceRelay()
        let lastReturn = Stamp(nowNs())
        let generation = live.generation
        let writer = Task {
            let signal = VoiceSignal.state(voiceSessionId: nil, state: .idle, micMuted: false, mode: .ptt)
            while !Task.isCancelled {
                let ok = await relay.send(signal, controlGeneration: generation)
                lastReturn.set(nowNs())
                if !ok { return }
            }
        }
        let deadline = nowNs() + 30_000_000_000
        while (nowNs() - lastReturn.get) / 1_000_000 < stallMs {
            guard nowNs() < deadline else {
                XCTFail("the send path never stalled; the scenario was not established")
                break
            }
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        return writer
    }

    /// Whether `operation` finished within `withinMs`; on false it is left running so the caller's
    /// assertion fails rather than the test hanging.
    static func finishes(withinMs: UInt64, _ operation: @escaping @Sendable () async -> Void) async -> Bool {
        let done = Stamp(0)
        let task = Task { await operation(); done.set(1) }
        let deadline = nowNs() + withinMs * 1_000_000
        while nowNs() < deadline {
            if done.get == 1 { return true }
            try? await Task.sleep(nanoseconds: 2_000_000)
        }
        _ = task
        return done.get == 1
    }
}
