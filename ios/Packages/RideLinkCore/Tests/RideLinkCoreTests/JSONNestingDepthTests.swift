import Foundation
import XCTest
@testable import RideLinkCore

/// Written once on the worker thread and read after the semaphore, so the handoff is ordered.
private final class ResultBox<T>: @unchecked Sendable {
    var value: T?
}

/// SEC-001 regressions beyond the shared `envelope/` vectors: the two properties a vector cannot
/// express, because it runs on the test runner's 8 MiB main-thread stack.
///
/// Before the fix, a `PING` whose payload nested about 250 arrays deep (debug) or 450 (release) —
/// roughly a kilobyte — killed the process with SIGBUS on a 512 KiB thread, the size of the Swift
/// cooperative pool's threads that the control read loop runs on. It was reproduced against the
/// unmodified sources before anything was changed.
final class JSONNestingDepthTests: XCTestCase {
    private static let cooperativePoolStackBytes = 512 * 1024

    private func pingNesting(_ depth: Int) -> [UInt8] {
        let prefix = #"{"v":1,"type":"PING","session_id":"01ARZ3NDEKTSV4RRFFQ69G5FAV","sender_id":"b7c1e0d9a4f28356","msg_id":"01ARZ3NDEKTSV4RRFFQ69G5FAW","seq":1,"sent_at_mono_us":1,"payload":{"n":"#
        return Array((prefix + String(repeating: "[", count: depth) + String(repeating: "]", count: depth) + "}}").utf8)
    }

    /// Runs `body` on a thread with the cooperative pool's stack and returns its result. A stack
    /// overflow here is a crashed test process, which is the failure this test exists to catch.
    private func onSmallStack<T>(_ body: @escaping @Sendable () -> T) -> T {
        let box = ResultBox<T>()
        let done = DispatchSemaphore(value: 0)
        let thread = Thread {
            box.value = body()
            done.signal()
        }
        thread.stackSize = Self.cooperativePoolStackBytes
        thread.start()
        done.wait()
        return box.value!
    }

    func testDeepNestingIsRejectedOnACooperativePoolSizedStack() {
        // 400 was a crash before the fix (below Foundation's own parser limit, so only JSONValue's
        // recursion was in the way); 100 000 is the vector's attack size.
        for depth in [400, 511, 100_000] {
            let frame = pingNesting(depth)
            let result = onSmallStack { EnvelopeCodec.decode(frame) }
            XCTAssertEqual(result, .failure(errorCode: "malformed_frame"), "depth \(depth)")
        }
    }

    func testLegitimateFrameStillDecodesOnACooperativePoolSizedStack() {
        // 2 + 14 = MAX_JSON_NESTING_DEPTH exactly.
        let frame = pingNesting(14)
        let result = onSmallStack { EnvelopeCodec.decode(frame) }
        guard case .success(let envelope, true) = result else {
            return XCTFail("a frame at the limit must decode, got \(result)")
        }
        XCTAssertEqual(envelope.type, "PING")
    }

    /// The second line of defence, exercised **without** the frame scanner: `JSONValue`'s own
    /// recursion is bounded for a caller that decodes it directly.
    func testJSONValueBoundsItsOwnRecursionWithoutTheScanner() throws {
        let limit = FrameLimits.maxJsonNestingDepth
        func arrays(_ n: Int) -> Data { Data((String(repeating: "[", count: n) + String(repeating: "]", count: n)).utf8) }
        func objects(_ n: Int) -> Data {
            Data((String(repeating: #"{"a":"#, count: n) + "0" + String(repeating: "}", count: n)).utf8)
        }

        XCTAssertNoThrow(try JSONDecoder().decode(JSONValue.self, from: arrays(limit)))
        XCTAssertThrowsError(try JSONDecoder().decode(JSONValue.self, from: arrays(limit + 1)))
        // A scalar inside a container at the limit is not itself a container and stays legal.
        XCTAssertNoThrow(try JSONDecoder().decode(JSONValue.self, from: objects(limit)))
        XCTAssertThrowsError(try JSONDecoder().decode(JSONValue.self, from: objects(limit + 1)))

        // Below Foundation's parser limit, so before the fix this recursed 400 deep in JSONValue.
        let deep = arrays(400)
        let threw = onSmallStack { (try? JSONDecoder().decode(JSONValue.self, from: deep)) == nil }
        XCTAssertTrue(threw)
    }

    /// The scanner and the decoder agree on depth for the shapes the vectors pin.
    func testScannerCountsOnlyStructuralBrackets() {
        func exceeds(_ text: String) -> Bool {
            Data(text.utf8).withUnsafeBytes { JSONNestingDepth.exceeds($0, limit: 2) }
        }
        XCTAssertFalse(exceeds(#"{"a":[]}"#))
        XCTAssertTrue(exceeds(#"{"a":[{}]}"#))
        XCTAssertFalse(exceeds(#"{"a":"[[[{{{"}"#))
        XCTAssertFalse(exceeds(#"{"a":"\"[[["}"#))
        // An escaped backslash closes the string; the nesting after it is real.
        XCTAssertTrue(exceeds(#"{"a":"x\\","b":[{}]}"#))
        // Multi-byte UTF-8 is never mistaken for a bracket.
        XCTAssertFalse(exceeds(#"{"a":"［｛”"}"#))
    }
}
