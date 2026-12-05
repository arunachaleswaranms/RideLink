import Foundation
import Network
import RideLinkCore

/// Control-plane framing (PROTOCOL §1): `uint32` big-endian byte length, then that many UTF-8 JSON
/// bytes. `FrameLimits.maxControlFrameBytes` is 262144, and the length prefix is read and
/// validated **before** the payload is requested from `Network.framework` — `readFrame()` returns
/// `.frameTooLarge` without ever calling `receive(minimumIncompleteLength: length, ...)` for an
/// oversized or negative length.
///
/// Transport-neutral by design. Whether the bytes underneath are TLS records (production, the only
/// option — see `ControlChannel`) or plaintext (a test fixture) is decided by the `ControlChannel`
/// that produced the connection, and nothing in this file knows or cares.

public enum FrameReadResult: Sendable {
    case frame(Envelope, versionOk: Bool)
    /// The 4-byte length prefix exceeded the cap (or was negative). No body was requested.
    case frameTooLarge(declaredLength: Int32)
    /// The body was read in full but failed to decode (PROTOCOL §2 `malformed_frame`).
    case malformed(errorCode: String)
    /// EOF or an I/O error mid-read: the peer is gone.
    case connectionClosed
}

public enum ControlTransportError: Error, Sendable {
    case connectFailed(String)
    case writeFailed(String)
    case notReady
}

/// One accepted connection failed `ControlListener`'s `onAccepted` step (for TLS, its handshake)
/// and has already been closed. The listener is still open and the next `accept()` may succeed.
/// Distinct from every other error an accept can throw, which means the listener itself is gone
/// (STATUS §4 problem 110). Mirrors Android's `CandidateRejectedException`.
public struct ControlCandidateRejected: Error, Sendable {
    public let reason: String
}

/// Swift 6 strict concurrency forbids mutating a captured `var` from inside an escaping
/// `@Sendable` closure (`NWConnection`/`NWListener` state handlers can fire more than once, and
/// a `CheckedContinuation` traps if resumed twice). This box makes "resume exactly once" safe and
/// explicit rather than reaching for `@unchecked Sendable` on a bare flag.
private final class SingleResumeContinuation<T: Sendable>: @unchecked Sendable {
    private let continuation: CheckedContinuation<T, Error>
    private let lock = NSLock()
    private var didResume = false

    init(_ continuation: CheckedContinuation<T, Error>) {
        self.continuation = continuation
    }

    func resume(returning value: T) {
        lock.lock()
        defer { lock.unlock() }
        guard !didResume else { return }
        didResume = true
        continuation.resume(returning: value)
    }

    func resume(throwing error: Error) {
        lock.lock()
        defer { lock.unlock() }
        guard !didResume else { return }
        didResume = true
        continuation.resume(throwing: error)
    }
}

/// Resumes a `Bool` continuation exactly once, whichever of several racing sources gets there first — and
/// remembers a result that arrived before the continuation was installed.
private final class SingleResumeOutcome: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<Bool, Never>?
    private var early: Bool?
    private var done = false

    func install(_ continuation: CheckedContinuation<Bool, Never>) {
        lock.lock()
        if done {
            lock.unlock()
            return
        }
        if let early {
            done = true
            lock.unlock()
            continuation.resume(returning: early)
            return
        }
        self.continuation = continuation
        lock.unlock()
    }

    func resume(_ value: Bool) {
        lock.lock()
        guard !done else {
            lock.unlock()
            return
        }
        guard let continuation else {
            if early == nil { early = value }
            lock.unlock()
            return
        }
        done = true
        self.continuation = nil
        lock.unlock()
        continuation.resume(returning: value)
    }
}

/// One control-plane connection, framed per the rules above and protected by whatever transport
/// the `ControlChannel` that produced it established — TLS 1.3 in production.
///
/// `NWConnection` delivers every callback on `queue`, a single serial `DispatchQueue` this type
/// owns exclusively — that serialization is what makes `@unchecked Sendable` correct here rather
/// than a shortcut: nothing outside this type ever touches `connection` or the pending
/// continuations directly, and every access happens on `queue`. This mirrors the precedent
/// already established by `BonjourDiscovery` in this package.
public final class ControlConnection: @unchecked Sendable {
    private let connection: NWConnection
    public let isInitiator: Bool
    private let queue: DispatchQueue
    private let securityLock = NSLock()
    private var attachedSecurity: (any ChannelSecurity)?
    /// Writes this connection started on its own behalf and may no longer be awaited by anyone
    /// (STATUS §4 problem 158, ADR-031 §2). Joined by `awaitWritesSettled`, which `close` makes bounded.
    private let ownedWritesLock = NSLock()
    private var ownedWrites: [UInt64: Task<Bool, Never>] = [:]
    private var nextOwnedWrite: UInt64 = 0

    /// Non-nil on every production connection. Nil only on the test-only plaintext fixture.
    /// Populated by the `ControlChannel` once the transport handshake has completed, which is the
    /// earliest moment the peer's certificate and the exporter exist.
    public var security: (any ChannelSecurity)? {
        securityLock.lock()
        defer { securityLock.unlock() }
        return attachedSecurity
    }

    public func attachSecurity(_ security: any ChannelSecurity) {
        securityLock.lock()
        defer { securityLock.unlock() }
        attachedSecurity = security
    }

    /// The TLS metadata for this connection, so a `ControlChannel` can read the peer certificate
    /// and the keying-material exporter. Nil on a plaintext connection.
    public var securityProtocolMetadata: sec_protocol_metadata_t? {
        (connection.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata)?
            .securityProtocolMetadata
    }

    private init(connection: NWConnection, isInitiator: Bool, queue: DispatchQueue, start: Bool = true) {
        self.connection = connection
        self.isInitiator = isInitiator
        self.queue = queue
        if start { connection.start(queue: queue) }
    }

    /// For this package's tests only (`@testable import`): a connection object that is never started
    /// — nothing is dialled — so a pure table such as `DuplicateConnectionArbiter` can be exercised
    /// with real `ControlConnection` identities in either direction.
    static func unstartedForTesting(isInitiator: Bool) -> ControlConnection {
        ControlConnection(
            connection: NWConnection(host: "127.0.0.1", port: 9, using: .tcp),
            isInitiator: isInitiator,
            queue: DispatchQueue(label: "com.ridelink.platform.control.unstarted"),
            start: false)
    }

    /// `connectTimeoutMs` mirrors Android's `ControlSocket.connect(host, port, connectTimeoutMs =
    /// 5000)`. Without it, a connection to an address that actively refuses (`ECONNREFUSED`) can
    /// sit in `NWConnection`'s `.waiting` state **indefinitely** — Network.framework treats
    /// `.waiting` as a retryable condition it may resolve on its own if the network path changes,
    /// and never surfaces it as `.failed` on its own. Left unbounded, a single unreachable-peer
    /// reconnect attempt would hang forever, stalling the whole ladder on attempt one (this
    /// session's brief §2/§9 — a reconnect attempt must fail within a bounded time, not hang).
    public static func connect(
        host: String,
        port: UInt16,
        parameters: NWParameters,
        connectTimeoutMs: Int64 = 5000
    ) async throws -> ControlConnection {
        let queue = DispatchQueue(label: "com.ridelink.platform.control.connection")
        guard let nwPort = NWEndpoint.Port(rawValue: port) else {
            throw ControlTransportError.connectFailed("invalid port \(port)")
        }
        if let tcpOptions = parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcpOptions.noDelay = true // CLAUDE.md rule 10 / PROTOCOL §1: TCP_NODELAY
        }

        let nwConnection = NWConnection(host: NWEndpoint.Host(host), port: nwPort, using: parameters)
        let control = ControlConnection(connection: nwConnection, isInitiator: true, queue: queue)
        try await control.waitUntilReady(timeoutMs: connectTimeoutMs)
        return control
    }

    /// Wraps an already-accepted `NWConnection` from a listener's `newConnectionHandler`.
    public static func fromAccepted(_ nwConnection: NWConnection, queue: DispatchQueue) -> ControlConnection {
        if let tcpOptions = nwConnection.parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcpOptions.noDelay = true
        }
        return ControlConnection(connection: nwConnection, isInitiator: false, queue: queue)
    }

    /// Races the real ready/failed state against a timeout. **Not** implemented with
    /// `withThrowingTaskGroup`: cancelling a sibling task that is suspended inside a
    /// `CheckedContinuation` does not resume it — cancellation is cooperative, and a
    /// `stateUpdateHandler`-driven continuation has no cancellation checkpoint of its own — so a
    /// task-group "race" would leave the group waiting forever for the losing child to actually
    /// finish, even after `cancelAll()`. Using a single `SingleResumeContinuation` that *either*
    /// the state handler *or* the timer can resume (whichever comes first; the loser is a no-op)
    /// is what actually bounds this call. On either path losing, `connection.cancel()` releases
    /// the underlying socket so a timed-out attempt does not linger.
    /// Waits until the connection is usable. Public because a `ControlChannel` with a transport
    /// handshake of its own — TLS — has to wait for `.ready` on an *accepted* connection too
    /// before the peer certificate and the exporter exist.
    public func awaitReady(timeoutMs: Int64 = 5000) async throws {
        try await waitUntilReady(timeoutMs: timeoutMs)
    }

    private func waitUntilReady(timeoutMs: Int64) async throws {
        do {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
                let box = SingleResumeContinuation(continuation)
                // Checked before the handler is installed: a connection can already be `.ready` by
                // the time this is called (an accepted one usually is), and a state handler only
                // fires on *subsequent* changes — so without this the wait would hang forever on
                // exactly the common case.
                if case .ready = connection.state { box.resume(returning: ()) }
                connection.stateUpdateHandler = { state in
                    switch state {
                    case .ready:
                        box.resume(returning: ())
                    case .failed(let error):
                        box.resume(throwing: ControlTransportError.connectFailed("\(error)"))
                    case .cancelled:
                        box.resume(throwing: ControlTransportError.connectFailed("cancelled"))
                    default:
                        break // includes `.waiting` — see connect()'s doc comment
                    }
                }
                Task {
                    try? await Task.sleep(nanoseconds: UInt64(max(0, timeoutMs)) * 1_000_000)
                    box.resume(throwing: ControlTransportError.connectFailed("timed out connecting after \(timeoutMs)ms"))
                }
            }
        } catch {
            connection.cancel()
            throw error
        }
    }

    /// The remote peer's address, as reported by `Network.framework`'s own view of the connection.
    /// `"unknown"` mirrors Android's `ControlSocket.remoteHost` fallback — used only to dial the
    /// bulk connection back to the same host the control connection is already talking to
    /// (ADR-023), never for anything security-relevant (that is the SPKI pin, not this).
    public var remoteHost: String {
        if case .hostPort(let host, _) = connection.currentPath?.remoteEndpoint ?? connection.endpoint {
            return "\(host)"
        }
        return "unknown"
    }

    public func writeFrame(_ envelope: Envelope) async throws {
        let bytes = try EnvelopeCodec.encode(envelope)
        guard bytes.count <= FrameLimits.maxControlFrameBytes else {
            throw ControlTransportError.writeFailed("refusing to send an outgoing frame (\(bytes.count) bytes) over the cap")
        }
        var lengthBE = UInt32(bytes.count).bigEndian
        var payload = Data(bytes: &lengthBE, count: 4)
        payload.append(bytes)
        try await send(payload)
    }

    /// Phase 4A N2 (ADR-012 Amendment A6): a **courtesy** last frame — a `BYE` — then this connection is
    /// closed, whether or not the peer ever reads it. Returns within `deadlineMs`, **whether or not the
    /// calling task is cancelled**: a revocation's own `.linkLost(.bye)` starts the teardown that cancels
    /// it, and a `BYE` cut short there would leave even a peer that is reading with a bare close (it would
    /// then reconnect instead of ending). The deadline, not cancellation, bounds it; the caller awaits it,
    /// so teardown joins it. A reading peer can still miss it when other sends are queued ahead of it.
    /// Mirrors Android's `ControlSocket.writeFinalFrameAndClose`.
    ///
    /// A send is complete only when `Network.framework` reports the content processed, which a peer that
    /// has stopped reading can postpone indefinitely; nothing about the awaiting task can end it. What
    /// does is cancelling the connection, which completes its pending sends with an error. So the write
    /// and the deadline race in one group, the connection closes as soon as either finishes, and the
    /// group then joins the write, which the close has just ended. The group runs in its own task because
    /// an unstructured task does not inherit the caller's cancellation; awaiting its value still waits for
    /// it. `false` means the frame was not written in time (or at all), and nothing a caller does may
    /// depend on it.
    @discardableResult
    public func writeFinalFrameAndClose(_ envelope: Envelope, deadlineMs: Int64) async -> Bool {
        await Task { await self.raceFinalFrame(envelope, deadlineMs: deadlineMs) }.value
    }

    private func raceFinalFrame(_ envelope: Envelope, deadlineMs: Int64) async -> Bool {
        await withTaskGroup(of: Bool?.self) { group -> Bool in
            group.addTask { (try? await self.writeFrame(envelope)) != nil }
            group.addTask {
                try? await Task.sleep(nanoseconds: UInt64(max(0, deadlineMs)) * 1_000_000)
                return nil // the deadline (or a cancellation), never a write result
            }
            let first = await group.next() ?? nil
            close()
            group.cancelAll()
            return first ?? false
        }
    }

    /// STATUS §4 problem 158 (ADR-031 §2): `writeFrame`, unless `retirement` fires first — **the caller's wait
    /// ends then, whatever the peer is doing.** `retirement` is a control lifetime's signal
    /// (`AuthenticatedConnection.retirement`), so once local authority over a connection is withdrawn nothing
    /// that wrote on its behalf is still waiting on that connection's peer.
    ///
    /// A send completes only when `Network.framework` reports the content processed, which a peer that stops
    /// reading can postpone indefinitely, and nothing about the awaiting task can end it — so a voice
    /// controller whose closing `VOICE_STATE` had not drained could not finish stopping, and a session task
    /// parked in a relay send could not be joined. Here the send runs as one of this connection's owned writes
    /// (`startOwnedWrite`), and the caller waits on whichever of it, `retirement` and its own cancellation comes
    /// first. An abandoned send is not lost track of: `close` ends it and `awaitWritesSettled` joins it.
    /// Mirrors Android's `ControlSocket.writeFrameUnless`.
    func writeFrame(_ envelope: Envelope, unless retirement: LifetimeRetirement) async throws {
        guard !retirement.isRetired else { throw ControlTransportError.writeFailed(Self.abandoned) }
        let write = startOwnedWrite(envelope)
        let box = SingleResumeOutcome()
        let written: Bool = await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
                box.install(continuation)
                let token = retirement.onRetire { box.resume(false) }
                Task {
                    let ok = await write.value
                    retirement.cancel(token)
                    box.resume(ok)
                }
            }
        } onCancel: {
            box.resume(false)
        }
        guard written else { throw ControlTransportError.writeFailed(Self.abandoned) }
    }

    /// Starts `envelope`'s write as one of this connection's owned writes and returns it; it ends when the
    /// write does or when `close` fails it. Used by `writeFrame(_:unless:)` and by the keepalive, whose `PING`
    /// write is never awaited by the loop that issues it.
    @discardableResult
    func startOwnedWrite(_ envelope: Envelope) -> Task<Bool, Never> {
        ownedWritesLock.lock()
        nextOwnedWrite += 1
        let id = nextOwnedWrite
        let task = Task { [weak self] () -> Bool in
            guard let self else { return false }
            let ok = (try? await self.writeFrame(envelope)) != nil
            self.forgetOwnedWrite(id)
            return ok
        }
        ownedWrites[id] = task
        ownedWritesLock.unlock()
        return task
    }

    private func forgetOwnedWrite(_ id: UInt64) {
        ownedWritesLock.lock()
        ownedWrites.removeValue(forKey: id)
        ownedWritesLock.unlock()
    }

    /// Joins every owned write still running. Bounded only after `close`: that is what ends a send the peer
    /// never drained.
    func awaitWritesSettled() async {
        for write in snapshotOwnedWrites() { _ = await write.value }
    }

    private func snapshotOwnedWrites() -> [Task<Bool, Never>] {
        ownedWritesLock.lock()
        defer { ownedWritesLock.unlock() }
        return Array(ownedWrites.values)
    }

    private static let abandoned = "control lifetime retired: write abandoned"

    private func send(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.send(
                content: data,
                completion: .contentProcessed { error in
                    if let error {
                        continuation.resume(throwing: ControlTransportError.writeFailed("\(error)"))
                    } else {
                        continuation.resume(returning: ())
                    }
                }
            )
        }
    }

    public func readFrame() async -> FrameReadResult {
        guard let lengthBytes = await receiveExactly(4), lengthBytes.count == 4 else {
            return .connectionClosed
        }
        let declaredLength = lengthBytes.withUnsafeBytes { $0.load(as: UInt32.self) }.bigEndian
        let signedLength = Int32(bitPattern: declaredLength)

        // The length is validated BEFORE any payload read is requested — an attacker-specified
        // oversized length never causes an oversized buffer request.
        if signedLength < 0 || Int(signedLength) > FrameLimits.maxControlFrameBytes {
            return .frameTooLarge(declaredLength: signedLength)
        }

        guard Int(signedLength) > 0 else {
            return .malformed(errorCode: "malformed_frame")
        }
        guard let body = await receiveExactly(Int(signedLength)), body.count == Int(signedLength) else {
            return .connectionClosed
        }

        switch EnvelopeCodec.decode(body) {
        case .success(let envelope, let versionOk):
            return .frame(envelope, versionOk: versionOk)
        case .failure(let errorCode):
            return .malformed(errorCode: errorCode)
        }
    }

    /// PROTOCOL §8.2's bulk plane — raw byte I/O that bypasses the JSON envelope framing entirely.
    /// Never called from the control read loop; used only by the bulk transport (ADR-023), which
    /// reuses this same TLS+SPKI-pinned connection machinery for its own, differently-framed
    /// (RLB1) connection rather than duplicating the TLS setup. Mirrors Android's
    /// `ControlSocket.writeRawBytes`/`readRawBytes` addition to `Framing.kt`.
    public func writeRawBytes(_ bytes: [UInt8]) async throws {
        try await send(Data(bytes))
    }

    /// Reads whatever is available in one receive call, up to `maxLength` bytes (may be fewer).
    /// `nil` at EOF or on any error — there is no separate "negative length" sentinel the way a
    /// blocking `InputStream.read` needs, because `Network.framework`'s completion already
    /// distinguishes "some bytes" from "the connection is done".
    public func readRawBytes(maxLength: Int) async -> [UInt8]? {
        await withCheckedContinuation { (continuation: CheckedContinuation<[UInt8]?, Never>) in
            connection.receive(minimumIncompleteLength: 1, maximumLength: maxLength) { data, _, _, _ in
                if let data, !data.isEmpty {
                    continuation.resume(returning: [UInt8](data))
                } else {
                    continuation.resume(returning: nil)
                }
            }
        }
    }

    private func receiveExactly(_ count: Int) async -> Data? {
        await withCheckedContinuation { (continuation: CheckedContinuation<Data?, Never>) in
            connection.receive(minimumIncompleteLength: count, maximumLength: count) { data, _, _, _ in
                if let data, data.count == count {
                    continuation.resume(returning: data)
                } else {
                    continuation.resume(returning: nil)
                }
            }
        }
    }

    public func close() {
        connection.cancel()
    }
}

/// Binds an OS-selected dynamic TCP port (PROTOCOL §1) and accepts inbound `ControlConnection`s.
/// See the type-level doc comment on `ControlConnection` for why `@unchecked Sendable` is correct
/// here: every access to mutable state is confined to `queue`.
///
/// **Every inbound connection is handshaken concurrently, under a bound and a deadline**
/// (SEC-004, ADR-030 §1). The listener used to keep every arriving connection in an unbounded array
/// that `close()` never cancelled, and to start each one's TLS handshake only when `accept()` reached
/// it, one at a time — so one host that opened sockets and said nothing held the real peer behind
/// a 5 s handshake timeout per connection. Now each connection is started the moment it arrives:
///
/// - **admission** — at most `ConnectionAdmission.maxPendingHandshakes` connections are between
///   arrival and an `accept()` caller at once, and at most
///   `ConnectionAdmission.maxPendingHandshakesPerAddress` from one remote address
///   (`HandshakeAdmission`); anything beyond is cancelled at once, never queued;
/// - **a deadline on the whole handshake** — `onAccepted` (for TLS, `awaitReady` plus attaching
///   `ChannelSecurity`) is bounded by `handshakeDeadlineMs`, after which the connection is cancelled;
/// - **a bounded handoff** — a handshaken connection that no `accept()` caller takes within
///   `handoffDeadlineMs` is cancelled (the bulk listener can be bound with nobody yet serving it);
/// - **`close()` drains everything** — every connection still handshaking or waiting for a taker,
///   every parked `accept()`, and the `NWListener` itself.
///
/// A failed handshake is that connection's failure, never the listener's (STATUS §4 problem 110), so
/// `accept()` only ever throws when the listener is closed (or its own timeout passes).
public final class ControlListener: @unchecked Sendable {
    private let listener: NWListener
    private let queue: DispatchQueue
    private let handshakeDeadlineMs: Int64
    private let handoffDeadlineMs: Int64
    /// Queue-confined, like everything below.
    private var admission: HandshakeAdmission
    private struct Pending {
        /// This connection's lifecycle id on this listener — see `handshaking`.
        let id: UInt64
        let connection: ControlConnection
        let address: String
    }

    /// Connections still in `onAccepted`, keyed by a lifecycle id this listener assigns once and never
    /// reuses (Phase 4A N1, ADR-030 Amendment A3). The handshake deadline and the handshake's own
    /// completion each carry that id, so whichever runs second finds its entry gone and does nothing.
    ///
    /// **Never key this by `ObjectIdentifier(connection)`.** Swift guarantees an `ObjectIdentifier` is
    /// unique only for its object's lifetime, and the allocator hands a freed connection's address to
    /// the next one: a connection that failed fast left a deadline behind that cancelled whichever later
    /// connection was allocated at the same address, mid-handshake (measured: 12/12 deterministic
    /// rounds, 5/20 real-TLS handshakes with a stranger churning failed connections).
    private var handshaking: [UInt64: Pending] = [:]
    /// The next lifecycle id. Queue-confined; at one connection per nanosecond it would take five
    /// centuries to wrap.
    private var nextConnectionId: UInt64 = 0
    /// Handshaken connections waiting for an `accept()` caller, oldest first.
    private var ready: [Pending] = []
    /// ADR-023 Amendment A4 Finding W: waiters carry an id so a *bounded* accept can resume its
    /// own waiter on timeout without disturbing anyone else's.
    private var waitingContinuations: [(id: UInt64, continuation: CheckedContinuation<ControlConnection, Error>)] = []
    private var nextWaiterId: UInt64 = 0
    private var isCancelled = false
    private let onAccepted: @Sendable (ControlConnection) async throws -> Void

    /// Connections cancelled on arrival because their address, or the listener, was at its bound.
    public private(set) var refusedByAdmission = 0
    /// Connections whose handshake failed or ran past `handshakeDeadlineMs`.
    public private(set) var failedHandshakes = 0
    /// Handshaken connections nobody accepted within `handoffDeadlineMs`.
    public private(set) var unclaimed = 0

    public private(set) var localPort: UInt16 = 0

    private init(
        listener: NWListener,
        queue: DispatchQueue,
        handshakeDeadlineMs: Int64,
        handoffDeadlineMs: Int64,
        maxPending: Int,
        maxPendingPerAddress: Int,
        onAccepted: @escaping @Sendable (ControlConnection) async throws -> Void
    ) {
        self.listener = listener
        self.queue = queue
        self.handshakeDeadlineMs = handshakeDeadlineMs
        self.handoffDeadlineMs = handoffDeadlineMs
        self.admission = HandshakeAdmission(maxPending: maxPending, maxPerAddress: maxPendingPerAddress)
        self.onAccepted = onAccepted
    }

    /// - Parameter onAccepted: run on each accepted connection, concurrently and under
    ///   `handshakeDeadlineMs`, before `accept()` can return it. This is where a TLS channel waits
    ///   for the handshake and attaches `ChannelSecurity`, so that neither this type nor
    ///   `ControlSessionManager` has to know a transport exists. A throw cancels that connection only.
    public static func bind(
        parameters: NWParameters,
        handshakeDeadlineMs: Int64 = ConnectionAdmission.tlsHandshakeDeadlineMs,
        handoffDeadlineMs: Int64 = ConnectionAdmission.handoffDeadlineMs,
        maxPending: Int = ConnectionAdmission.maxPendingHandshakes,
        maxPendingPerAddress: Int = ConnectionAdmission.maxPendingHandshakesPerAddress,
        onAccepted: @escaping @Sendable (ControlConnection) async throws -> Void = { _ in }
    ) async throws -> ControlListener {
        let queue = DispatchQueue(label: "com.ridelink.platform.control.listener")
        if let tcpOptions = parameters.defaultProtocolStack.transportProtocol as? NWProtocolTCP.Options {
            tcpOptions.noDelay = true
        }
        let nwListener = try NWListener(using: parameters) // port 0: OS-selected dynamic port
        let control = ControlListener(
            listener: nwListener, queue: queue, handshakeDeadlineMs: handshakeDeadlineMs,
            handoffDeadlineMs: handoffDeadlineMs, maxPending: maxPending,
            maxPendingPerAddress: maxPendingPerAddress, onAccepted: onAccepted)

        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            let box = SingleResumeContinuation(continuation)
            nwListener.stateUpdateHandler = { state in
                switch state {
                case .ready:
                    box.resume(returning: ())
                case .failed(let error):
                    box.resume(throwing: ControlTransportError.connectFailed("\(error)"))
                default:
                    break
                }
            }
            nwListener.newConnectionHandler = { [weak control] newConnection in
                // Already on `queue`: the listener was started on it.
                guard let control else {
                    newConnection.cancel()
                    return
                }
                control.admit(newConnection)
            }
            nwListener.start(queue: queue)
        }
        control.localPort = nwListener.port?.rawValue ?? 0
        return control
    }

    /// Exposes the underlying `NWListener` so `Discovery` can attach Bonjour advertising to the
    /// *same* listener rather than binding a second, unused TCP port (this session's brief §4B).
    public var underlyingListener: NWListener { listener }

    /// For tests: how many connections are between arrival and an `accept()` caller right now.
    var pendingCountForTesting: Int {
        queue.sync { handshaking.count + ready.count }
    }

    /// For tests: `failedHandshakes`, read on `queue` where it is written.
    var failedHandshakesForTesting: Int {
        queue.sync { failedHandshakes }
    }

    /// For tests (STATUS §4 problem 176): how one connection's handshake stage ended, by lifecycle id — so a
    /// regression can tell a stale deadline from the connection's own, from completion and from a failure.
    enum HandshakeEndForTesting: Equatable, Sendable {
        /// `onAccepted` returned inside the deadline.
        case completed(UInt64)
        /// `onAccepted` threw inside the deadline: the connection's own handshake or transport failure.
        case failed(UInt64)
        /// The deadline armed for `armedFor` fired and ended connection `ended` — `nil` when nothing was left.
        case deadline(armedFor: UInt64, ended: UInt64?)
        /// `onAccepted` finished after its connection had already been ended.
        case late(UInt64)
    }

    /// Off unless a test turns it on: a production listener records nothing. Queue-confined.
    private var handshakeEnds: [HandshakeEndForTesting]?

    /// For tests: start recording `handshakeEndsForTesting`, before the first connection arrives.
    func recordHandshakeEndsForTesting() {
        queue.sync { handshakeEnds = [] }
    }

    /// For tests: every handshake stage that has ended since `recordHandshakeEndsForTesting()`, in order.
    var handshakeEndsForTesting: [HandshakeEndForTesting] {
        queue.sync { handshakeEnds ?? [] }
    }

    private static func address(of connection: NWConnection) -> String {
        if case .hostPort(let host, _) = connection.endpoint { return "\(host)" }
        return "unknown"
    }

    /// On `queue`.
    private func admit(_ nwConnection: NWConnection) {
        let address = Self.address(of: nwConnection)
        guard !isCancelled, admission.tryAdmit(address) else {
            refusedByAdmission += 1
            nwConnection.cancel()
            return
        }
        let connection = ControlConnection.fromAccepted(nwConnection, queue: queue) // starts the handshake
        let id = nextConnectionId
        nextConnectionId += 1
        handshaking[id] = Pending(id: id, connection: connection, address: address)
        // The deadline on the whole handshake, whatever `onAccepted` does internally. It names this
        // connection's id, never an identity a later connection could inherit.
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(handshakeDeadlineMs))) { [weak self] in
            self?.finishHandshake(id, succeeded: false, byDeadline: true)
        }
        let onAccepted = self.onAccepted
        Task { [weak self] in
            let succeeded: Bool
            do {
                try await onAccepted(connection)
                succeeded = true
            } catch {
                succeeded = false
            }
            guard let listener = self else {
                connection.close() // the listener is gone; nobody will ever accept this
                return
            }
            listener.queue.async { listener.finishHandshake(id, succeeded: succeeded) }
        }
    }

    /// On `queue`. Whichever of the handshake and its deadline finishes first decides; the other is
    /// a no-op because the entry is gone — and, the id never being reused, it stays gone.
    private func finishHandshake(_ id: UInt64, succeeded: Bool, byDeadline: Bool = false) {
        guard let pending = handshaking.removeValue(forKey: id) else {
            handshakeEnds?.append(byDeadline ? .deadline(armedFor: id, ended: nil) : .late(id))
            return
        }
        handshakeEnds?.append(
            byDeadline ? .deadline(armedFor: id, ended: pending.id) : succeeded ? .completed(pending.id) : .failed(pending.id))
        guard succeeded, !isCancelled else {
            failedHandshakes += 1
            pending.connection.close()
            admission.release(pending.address)
            return
        }
        if !waitingContinuations.isEmpty {
            let waiter = waitingContinuations.removeFirst()
            admission.release(pending.address)
            waiter.continuation.resume(returning: pending.connection)
            return
        }
        ready.append(pending)
        // By id, like the handshake deadline: the closure then holds no reference to the connection, so
        // one already taken by `accept()` and closed is not kept alive for the rest of the handoff window.
        let id = pending.id
        queue.asyncAfter(deadline: .now() + .milliseconds(Int(handoffDeadlineMs))) { [weak self] in
            guard let self, let index = self.ready.firstIndex(where: { $0.id == id }) else { return }
            let expired = self.ready.remove(at: index)
            self.unclaimed += 1
            expired.connection.close()
            self.admission.release(expired.address)
        }
    }

    public func accept() async throws -> ControlConnection {
        try await accept(timeoutMs: nil)
    }

    /// [accept], but bounded: throws if no peer's handshake completes within `timeoutMs`. `nil`
    /// waits forever.
    ///
    /// ADR-023 Amendment A4 Finding W — the *bulk* plane needs this and the control plane must not
    /// have it. A control listener legitimately waits indefinitely for its peer to appear; a bulk
    /// listener is answering a `TRANSFER_OFFER` whose `bulk_token` expires after 30 s (ADR-023 §2),
    /// so once that TTL has passed there is no connection left it could still authorise, and
    /// continuing to wait only holds the one-active-transfer gate against every other transfer in
    /// both directions. Mirrors Android's `ControlListener.acceptWithin`.
    public func accept(timeoutMs: Int?) async throws -> ControlConnection {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<ControlConnection, Error>) in
            queue.async { [weak self] in
                guard let self else {
                    continuation.resume(throwing: ControlTransportError.connectFailed("listener deallocated"))
                    return
                }
                if self.isCancelled {
                    continuation.resume(throwing: ControlTransportError.connectFailed("listener closed"))
                    return
                }
                if !self.ready.isEmpty {
                    let next = self.ready.removeFirst()
                    self.admission.release(next.address)
                    continuation.resume(returning: next.connection)
                    return
                }
                let id = self.nextWaiterId
                self.nextWaiterId += 1
                self.waitingContinuations.append((id: id, continuation: continuation))
                guard let timeoutMs else { return }
                // Same serial queue as every other mutation, so this either finds its own waiter
                // still parked (and is the only one to resume it) or finds it already gone.
                self.queue.asyncAfter(deadline: .now() + .milliseconds(timeoutMs)) { [weak self] in
                    guard let self, let index = self.waitingContinuations.firstIndex(where: { $0.id == id }) else { return }
                    let waiter = self.waitingContinuations.remove(at: index)
                    waiter.continuation.resume(throwing: ControlTransportError.connectFailed("accept timed out"))
                }
            }
        }
    }

    public func close() {
        queue.async { [weak self] in
            guard let self else { return }
            self.isCancelled = true
            for waiter in self.waitingContinuations.map(\.continuation) {
                waiter.resume(throwing: ControlTransportError.connectFailed("listener closed"))
            }
            self.waitingContinuations.removeAll()
            // Every connection this listener still holds — mid-handshake or awaiting a taker — is
            // cancelled with it (SEC-004). Before ADR-030 these lingered after `close()`.
            for pending in Array(self.handshaking.values) + self.ready {
                pending.connection.close()
                self.admission.release(pending.address)
            }
            self.handshaking.removeAll()
            self.ready.removeAll()
        }
        listener.cancel()
    }
}
