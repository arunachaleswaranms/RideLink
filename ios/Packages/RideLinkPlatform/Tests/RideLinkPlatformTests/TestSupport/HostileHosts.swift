import Darwin
import Foundation
import RideLinkCore
@testable import RideLinkPlatform

/// The cheap things any host on the same Wi-Fi can do to a RideLink listener (SEC-002…SEC-005),
/// written once so every regression in this target attacks the same way. Mirrors Android's
/// `HostileHosts`.
///
/// **Addresses.** The real peer always dials from `peerHost` (`127.0.0.1`) and the hostile host from
/// `attackerHost` (`::1`). Both are loopback, but they are *different remote addresses* to the
/// listener, which is exactly the distinction ADR-030's per-address bounds rest on.
enum HostileHosts {
    static let peerHost = "127.0.0.1"
    static let attackerHost = "::1"
    static let closed = "<closed>"

    /// A raw TCP connection from `::1` that never sends a byte — a ClientHello that never comes.
    static func silentTcp(port: UInt16) throws -> Int32 {
        let fd = socket(AF_INET6, SOCK_STREAM, 0)
        guard fd >= 0 else { throw POSIXError(.EIO) }
        // A write to a socket the listener has already ended must fail with EPIPE, never raise SIGPIPE
        // and take the whole test process with it (Phase 4A N3).
        var one: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, socklen_t(MemoryLayout<Int32>.size))
        var address = sockaddr_in6()
        address.sin6_family = sa_family_t(AF_INET6)
        address.sin6_port = port.bigEndian
        address.sin6_addr = in6addr_loopback
        let result = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                connect(fd, $0, socklen_t(MemoryLayout<sockaddr_in6>.size))
            }
        }
        guard result == 0 else {
            close(fd)
            throw POSIXError(.ECONNREFUSED)
        }
        return fd
    }

    /// A TLS slow loris: a handshake-record header that promises 16 KiB, then one byte every
    /// `intervalMs`, until stopped. Every byte resets any per-read timeout, so only a deadline on the
    /// *whole* handshake ends it.
    ///
    /// **The descriptor outlives every write to it** (Phase 4A N3). `stop()` used to `close(fd)` while
    /// the writer thread could still be between its stopped-check and its `write`, so the thread's next
    /// byte went to whatever socket the next test had been given that descriptor number — a stray byte
    /// inside a later test's TLS stream, under exactly the CPU load that stretches that window. Now
    /// `stop()` wakes a blocked write with `shutdown` (which releases nothing), waits for the thread to
    /// exit, and only then closes the descriptor — once, with nothing left that could write to it. The
    /// thread itself never closes it, so `fd` stays valid for a test to read until `stop()`.
    final class Dribbler: @unchecked Sendable {
        let fd: Int32
        private let lock = NSLock()
        private var stopped = false
        private var sent = 0
        private let exited = DispatchSemaphore(value: 0)

        init(port: UInt16, intervalMs: UInt32 = 300) throws {
            let fd = try HostileHosts.silentTcp(port: port)
            self.fd = fd
            let header: [UInt8] = [0x16, 0x03, 0x01, 0x40, 0x00]
            _ = header.withUnsafeBytes { write(fd, $0.baseAddress, $0.count) }
            let thread = Thread { [self] in
                defer { exited.signal() }
                while !isStopped {
                    usleep(intervalMs * 1000)
                    if isStopped { return }
                    var zero: UInt8 = 0
                    if write(fd, &zero, 1) != 1 { return }
                    lock.lock(); sent += 1; lock.unlock()
                }
            }
            thread.start()
        }

        private var isStopped: Bool {
            lock.lock(); defer { lock.unlock() }
            return stopped
        }

        var bytesSent: Int {
            lock.lock(); defer { lock.unlock() }
            return sent
        }

        /// Returns once the writer has exited and the descriptor is closed. Idempotent.
        func stop() {
            lock.lock()
            let first = !stopped
            stopped = true
            lock.unlock()
            guard first else { return }
            shutdown(fd, SHUT_RDWR) // wakes a blocked write; the descriptor stays open, so its number stays ours
            exited.wait()
            close(fd)
        }
    }

    /// Whether the far end closed `fd` within `boundMs`. Bytes it sends first (a TLS alert) are
    /// drained and ignored; only EOF or a reset counts as closed.
    static func closedByPeerWithin(_ fd: Int32, boundMs: Int) -> Bool {
        let deadline = DispatchTime.now().uptimeNanoseconds + UInt64(boundMs) * 1_000_000
        var buffer = [UInt8](repeating: 0, count: 4096)
        while true {
            let now = DispatchTime.now().uptimeNanoseconds
            guard now < deadline else { return false }
            let remainingUs = Int((deadline - now) / 1000)
            var timeout = timeval(tv_sec: remainingUs / 1_000_000, tv_usec: Int32(max(1, remainingUs % 1_000_000)))
            setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))
            let n = buffer.withUnsafeMutableBytes { read(fd, $0.baseAddress, $0.count) }
            if n == 0 { return true }
            if n < 0 { return errno == ECONNRESET || errno == EPIPE }
        }
    }

    /// One length-prefixed control frame whose body is not JSON at all.
    static func malformedFrame() -> [UInt8] { framed(Array("this is not json".utf8)) }

    /// One well-formed frame of a type reserved for an authenticated session.
    static func authenticatedOnlyFrame(_ peer: TestPeer) throws -> [UInt8] {
        let envelope = Envelope(
            v: 1, type: "MANIFEST_REQUEST", sessionId: "n/a", senderId: peer.peerId.value,
            msgId: "01J9Z4M3RT8V2W5X7Y9Z1A3B5C", seq: 1, sentAtMonoUs: 1, payload: [:])
        return framed([UInt8](try EnvelopeCodec.encode(envelope)))
    }

    private static func framed(_ body: [UInt8]) -> [UInt8] {
        let length = UInt32(body.count).bigEndian
        return withUnsafeBytes(of: length) { Array($0) } + body
    }

    /// Dials `port` as `attacker` — a genuine TLS 1.3 endpoint with an identity the listener has
    /// never seen — and completes `HELLO`, which is all an unknown peer needs to do to be offered
    /// the six digits.
    static func helloAs(_ attacker: TestPeer, port: UInt16, host: String = attackerHost) async throws -> (ControlConnection, HandshakeOutcome) {
        let socket = try await attacker.channel().connect(host: host, port: port)
        let outcome = try await ControlHandshake.performAsInitiator(
            socket: socket, localPeerId: attacker.peerId, seqCounter: SeqCounter(),
            monotonicNowUs: { Int64(DispatchTime.now().uptimeNanoseconds / 1000) },
            local: attacker.local, trustedPeers: attacker.trustedPeers)
        return (socket, outcome)
    }

    /// Records every frame type `socket` receives (fatal `ERROR`s as `ERROR:<code>`), answering each
    /// `PING` the way a live peer would — which is what lets a hostile host outlive the keepalive.
    final class Recorder: @unchecked Sendable {
        private let lock = NSLock()
        private var seenTypes: [String] = []
        private var task: Task<Void, Never>?

        init(_ socket: ControlConnection, as peer: TestPeer) {
            task = Task { [weak self] in
                let seq = SeqCounter()
                while true {
                    switch await socket.readFrame() {
                    case .frame(let envelope, _):
                        if envelope.type == "ERROR" {
                            self?.add("ERROR:" + (envelope.payload["code"]?.stringValue ?? "?"))
                        } else {
                            self?.add(envelope.type)
                        }
                        if envelope.type == "PING", let t1 = envelope.payload["t1_mono_us"]?.int64Value {
                            try? await socket.writeFrame(ControlMessages.pong(
                                localPeerId: peer.peerId, sessionId: SessionId("n/a"), seq: seq.nextSeq(),
                                sentAtMonoUs: t1, t1MonoUs: t1, t2MonoUs: t1 + 1, t3MonoUs: t1 + 2))
                        }
                    case .connectionClosed:
                        self?.add(HostileHosts.closed)
                        return
                    default:
                        continue
                    }
                }
            }
        }

        private func add(_ type: String) {
            lock.lock(); seenTypes.append(type); lock.unlock()
        }

        var seen: [String] {
            lock.lock(); defer { lock.unlock() }
            return seenTypes
        }

        func await(_ predicate: (String) -> Bool, boundMs: Int = 10_000) async -> Bool {
            let deadline = DispatchTime.now().uptimeNanoseconds + UInt64(boundMs) * 1_000_000
            while DispatchTime.now().uptimeNanoseconds < deadline {
                if seen.contains(where: predicate) { return true }
                try? await Task.sleep(nanoseconds: 20_000_000)
            }
            return false
        }

        deinit { task?.cancel() }
    }

    /// Polls `condition` every 20 ms for up to `boundMs`.
    static func eventually(boundMs: Int = 10_000, _ condition: () async -> Bool) async -> Bool {
        let deadline = DispatchTime.now().uptimeNanoseconds + UInt64(boundMs) * 1_000_000
        while DispatchTime.now().uptimeNanoseconds < deadline {
            if await condition() { return true }
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
        return false
    }

    static func stranger(_ peerId: String = "7777777777777777") throws -> TestPeer {
        try TestSessions.unpairedPeer(peerId, name: "stranger")
    }
}
