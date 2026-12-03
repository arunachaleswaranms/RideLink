import XCTest
@testable import RideLinkPlatform

/// PROTOCOL §10: `0.5, 1, 2, 4, 8, 8, 8 … s`, ±20% jitter, 120s budget. Pure — no real
/// `Task.sleep` anywhere (CLAUDE.md rule 12).
final class ReconnectPolicyTests: XCTestCase {
    func testLadderMatchesProtocolSection10Exactly() {
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(0), 500)
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(1), 1000)
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(2), 2000)
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(3), 4000)
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(4), 8000)
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(5), 8000)
        XCTAssertEqual(ReconnectPolicy.baseDelayMs(50), 8000)
    }

    func testJitterStaysWithinPlusMinus20PercentOfTheBaseDelay() {
        for attempt in 0...6 {
            let base = ReconnectPolicy.baseDelayMs(attempt)
            let min = ReconnectPolicy.jitteredDelayMs(attempt, randomFraction: -1.0)
            let max = ReconnectPolicy.jitteredDelayMs(attempt, randomFraction: 1.0)
            XCTAssertEqual(min, Int64(Double(base) * 0.8))
            XCTAssertEqual(max, Int64(Double(base) * 1.2))
        }
    }

    func testJitteredDelayIsNeverNegative() {
        let delay = ReconnectPolicy.jitteredDelayMs(0, randomFraction: -1.0)
        XCTAssertGreaterThan(delay, 0, "even worst-case negative jitter on the smallest rung must stay positive")
    }

    func testControllerNeverBusyLoopsEveryAttemptPrecededByANonzeroRecordedDelay() async throws {
        actor Recorder {
            var delays: [Int64] = []
            func record(_ ms: Int64) { delays.append(ms) }
        }
        let recorder = Recorder()
        let controller = ReconnectController(randomFraction: { -0.3 }, delayMs: { ms in await recorder.record(ms) })

        actor Attempts {
            var count = 0
            func increment() -> Int { count += 1; return count }
        }
        let attempts = Attempts()

        try await withTimeout(seconds: 5) {
            await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
                Task {
                    controller.start(
                        onAttempt: {
                            let n = await attempts.increment()
                            if n >= 3 { continuation.resume() }
                            return n >= 3
                        },
                        onExhausted: { _ in continuation.resume() }
                    )
                }
            }
        }

        let finalCount = await attempts.count
        let reconnectCount = controller.reconnectCount
        let delays = await recorder.delays
        XCTAssertEqual(finalCount, 3)
        XCTAssertEqual(reconnectCount, 3)
        XCTAssertTrue(delays.allSatisfy { $0 > 0 }, "every attempt must be preceded by a positive delay: \(delays)")
    }

    // MARK: - STATUS §4 problem 125: a promotion ends the run, whichever connection it promoted

    func testAPromotionWhileTheLadderIsParkedEndsTheRunAndTheNextRunHasAFullBudget() async throws {
        let gate = DelayGate()
        let controller = ReconnectController(randomFraction: { 0.1 }, delayMs: { _ in await gate.wait() })
        let first = Tally()
        controller.start(onAttempt: { await first.attempt(); return false }, onExhausted: { _ in await first.exhaust() })
        try await poll { await gate.parkedCount >= 1 }

        controller.connectionPromoted(refillBudget: true) // e.g. the peer dialled in
        await gate.openForever()
        try await Task.sleep(nanoseconds: Self.settleNs)
        let firstAttempts = await first.attempts
        let firstExhausted = await first.exhausted
        XCTAssertEqual(firstAttempts, 0, "the ended run made no attempt")
        XCTAssertFalse(firstExhausted, "and reported no exhaustion")

        let second = Tally()
        controller.start(onAttempt: { await second.attempt(); return false }, onExhausted: { _ in await second.exhaust() })
        try await poll { await second.exhausted }
        let secondAttempts = await second.attempts
        XCTAssertGreaterThanOrEqual(secondAttempts, 16, "the next link loss gets a full budget")
        let firstExhaustedLater = await first.exhausted
        XCTAssertFalse(firstExhaustedLater)
    }

    func testAPromotionDuringAnAttemptRetiresTheRunWithoutCancellingTheAttempt() async throws {
        let controller = ReconnectController(randomFraction: { 0.1 }, delayMs: { _ in })
        let gate = DelayGate()
        let tally = Tally()
        controller.start(
            onAttempt: {
                await tally.attempt()
                await gate.wait() // e.g. a handshake whose connection only this attempt closes
                await tally.complete(cancelled: Task.isCancelled)
                return false // this dial lost to the peer's, which was promoted meanwhile
            },
            onExhausted: { _ in await tally.exhaust() }
        )
        try await poll { await gate.parkedCount >= 1 }
        controller.connectionPromoted(refillBudget: true)
        await gate.openForever()
        try await poll { await tally.completions >= 1 }
        try await Task.sleep(nanoseconds: Self.settleNs)

        let attempts = await tally.attempts
        let cancelled = await tally.sawCancellation
        let exhausted = await tally.exhausted
        XCTAssertFalse(cancelled, "an in-flight attempt is never cancelled")
        XCTAssertEqual(attempts, 1, "no attempt after the promotion")
        XCTAssertFalse(exhausted, "a retired run never reports exhaustion")
    }

    func testAPromotionPerformedByTheLaddersOwnAttemptDoesNotCancelThatAttempt() async throws {
        let controller = ReconnectController(randomFraction: { 0.1 }, delayMs: { _ in })
        let tally = Tally()
        controller.start(
            onAttempt: {
                await tally.attempt()
                controller.connectionPromoted(refillBudget: true) // promote() runs on this very task
                await tally.complete(cancelled: Task.isCancelled)
                return true
            },
            onExhausted: { _ in await tally.exhaust() }
        )
        try await poll { await tally.completions >= 1 }
        try await Task.sleep(nanoseconds: Self.settleNs)
        let cancelled = await tally.sawCancellation
        let attempts = await tally.attempts
        let exhausted = await tally.exhausted
        XCTAssertFalse(cancelled, "the promoting attempt is not cancelled under itself")
        XCTAssertEqual(attempts, 1)
        XCTAssertFalse(exhausted)
    }

    func testAnExhaustionCommitsOnceAndNeverAfterAPromotionEndedItsRun() async throws {
        let controller = ReconnectController(randomFraction: { 0.1 }, delayMs: { _ in })
        let first = RunBox()
        controller.start(onAttempt: { false }, onExhausted: { run in first.set(run) })
        try await poll { first.get() != nil }
        let decided = try XCTUnwrap(first.get())
        XCTAssertTrue(controller.commitExhaustion(decided), "the deciding run still owns the budget")
        XCTAssertFalse(controller.commitExhaustion(decided), "and commits exactly once")

        controller.connectionPromoted(refillBudget: true) // refreshes the budget for the next run
        let second = RunBox()
        controller.start(onAttempt: { false }, onExhausted: { run in second.set(run) })
        try await poll { second.get() != nil }
        let stale = try XCTUnwrap(second.get())
        controller.connectionPromoted(refillBudget: true) // a promotion lands between the decision and its commit
        XCTAssertFalse(controller.commitExhaustion(stale), "a promotion that ended the run first wins")
    }

    /// SEC-002 / CLAUDE.md rule 30, as integrated with problem 125: `ControlSessionManager` ends the run at
    /// promotion but refills the budget only when the session passes the trust gate (`reset()`).
    func testAPromotionThatDoesNotRefillEndsTheRunAndLeavesTheSpentBudgetForResetToRefill() async throws {
        let controller = ReconnectController(randomFraction: { 0.1 }, delayMs: { _ in })
        let first = RunBox()
        controller.start(onAttempt: { false }, onExhausted: { run in first.set(run) })
        try await poll { first.get() != nil }
        XCTAssertTrue(controller.commitExhaustion(try XCTUnwrap(first.get())))

        // Promoted, not authenticated: the spent budget is not refilled.
        controller.connectionPromoted(refillBudget: false)
        let unrefilledTally = Tally()
        let unrefilled = RunBox()
        controller.start(onAttempt: { await unrefilledTally.attempt(); return false }, onExhausted: { run in unrefilled.set(run) })
        try await poll { unrefilled.get() != nil }
        XCTAssertTrue(controller.commitExhaustion(try XCTUnwrap(unrefilled.get())))
        let unrefilledAttempts = await unrefilledTally.attempts
        XCTAssertEqual(unrefilledAttempts, 0, "a promotion is not an authentication: no budget came back")

        // Authenticated: reset refills it.
        controller.reset()
        let refilledTally = Tally()
        let refilled = RunBox()
        controller.start(onAttempt: { await refilledTally.attempt(); return false }, onExhausted: { run in refilled.set(run) })
        try await poll { refilled.get() != nil }
        let refilledAttempts = await refilledTally.attempts
        XCTAssertGreaterThanOrEqual(refilledAttempts, 16, "reset refills the budget")

        // And a non-refilling promotion still ends a parked run, which then makes no attempt.
        let gate = DelayGate()
        let parking = ReconnectController(randomFraction: { 0.1 }, delayMs: { _ in await gate.wait() })
        let parked = Tally()
        parking.start(onAttempt: { await parked.attempt(); return false }, onExhausted: { _ in await parked.exhaust() })
        try await poll { await gate.parkedCount >= 1 }
        parking.connectionPromoted(refillBudget: false)
        await gate.openForever()
        try await Task.sleep(nanoseconds: Self.settleNs)
        let parkedAttempts = await parked.attempts
        let parkedExhausted = await parked.exhausted
        XCTAssertEqual(parkedAttempts, 0, "the ended run made no attempt")
        XCTAssertFalse(parkedExhausted, "and reported no exhaustion")
    }

    private static let settleNs: UInt64 = 200_000_000

    private func poll(_ condition: @escaping @Sendable () async -> Bool) async throws {
        let deadline = Date().addingTimeInterval(5)
        while Date() < deadline {
            if await condition() { return }
            try await Task.sleep(nanoseconds: 5_000_000)
        }
        throw ControlTransportError.notReady
    }

    private func withTimeout<T: Sendable>(seconds: Double, _ operation: @escaping @Sendable () async -> T) async throws -> T {
        try await withThrowingTaskGroup(of: T.self) { group in
            group.addTask { await operation() }
            group.addTask {
                try await Task.sleep(nanoseconds: UInt64(seconds * 1_000_000_000))
                throw ControlTransportError.notReady
            }
            let result = try await group.next()!
            group.cancelAll()
            return result
        }
    }
}

private actor Tally {
    private(set) var attempts = 0
    private(set) var completions = 0
    private(set) var sawCancellation = false
    private(set) var exhausted = false

    func attempt() { attempts += 1 }
    func complete(cancelled: Bool) {
        completions += 1
        if cancelled { sawCancellation = true }
    }
    func exhaust() { exhausted = true }
}

/// Parks every caller until `openForever()`; afterwards every call returns at once.
private actor DelayGate {
    private var open = false
    private var waiters: [CheckedContinuation<Void, Never>] = []
    private(set) var parkedCount = 0

    func wait() async {
        if open { return }
        parkedCount += 1
        await withCheckedContinuation { waiters.append($0) }
    }

    func openForever() {
        open = true
        let pending = waiters
        waiters = []
        pending.forEach { $0.resume() }
    }
}

private final class RunBox: @unchecked Sendable {
    private let lock = NSLock()
    private var run: ReconnectRun?
    func set(_ value: ReconnectRun) { lock.withLock { run = value } }
    func get() -> ReconnectRun? { lock.withLock { run } }
}
