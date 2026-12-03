import RideLinkCore
@testable import RideLinkPlatform
import XCTest

final class UiPresentationTests: XCTestCase {
    func testDebtCompletionNeverLabelsLocalControlsSynchronized() {
        for state in [SyncState.scheduled, .synced] {
            XCTAssertEqual(UiPresentation.rideMusicLabel(status: .connected, state: state, ownsTransport: false), "Playing on this phone")
        }
        XCTAssertEqual(UiPresentation.rideMusicLabel(status: .rideActive, state: .synced, ownsTransport: true), "Playing on both phones")
    }

    func testConnectionLossOutranksDiagnosticsAndFailureRemainsVisible() {
        for state in [SyncState.inactive, .clockUnready, .waitingForContent, .waitingForQueue, .scheduled,
                      .synced, .syncFailed, .desynchronized, .transportFailed, .localOverload] {
            XCTAssertEqual(UiPresentation.rideMusicLabel(status: .reconnecting, state: state, ownsTransport: true),
                           "Music sync resumes when reconnected")
            XCTAssertEqual(UiPresentation.rideMusicLabel(status: .disconnected, state: state, ownsTransport: true),
                           "Other phone unavailable · Playing on this phone")
        }
        XCTAssertEqual(UiPresentation.rideMusicLabel(status: .rideActive, state: .syncFailed, ownsTransport: false), "Music sync paused")
    }

    func testFailuresAndPolicySemantics() {
        for failure in VoiceFailure.allCases {
            XCTAssertFalse(UiPresentation.voiceFailureLabel(failure).contains(failure.rawValue))
        }
        XCTAssertTrue(UiPresentation.voiceFailureLabel(.micPermissionDenied).contains("Settings"))
        XCTAssertEqual(UiPresentation.policyLabel(.modeD), "Always on · music paused")
        XCTAssertEqual(UiPresentation.policyLabel(.modeE), "Music only · intercom off")
    }

    /// Phase 9A.5 §4: primary UI says "other phone"; "peer" stays in diagnostics only. Mirrors
    /// Android's `UiLabelsTest`.
    func testPrimaryCopyNeverSaysPeer() {
        let statuses: [SessionStatus] = [.idle, .discovering, .pairing, .connecting, .connected, .rideActive,
                                         .reconnecting, .disconnected, .ending, .error]
        for status in statuses {
            XCTAssertFalse(UiPresentation.connectionTitle(status).localizedCaseInsensitiveContains("peer"))
            XCTAssertFalse(UiPresentation.connectionHint(status).localizedCaseInsensitiveContains("peer"))
        }
        for failure in VoiceFailure.allCases {
            XCTAssertFalse(UiPresentation.voiceFailureLabel(failure).localizedCaseInsensitiveContains("peer"))
        }
        for policy in IntercomPolicy.all {
            XCTAssertFalse(UiPresentation.policyLabel(policy).localizedCaseInsensitiveContains("peer"))
        }
    }

    /// STATUS §4 problem 126: the button and the coordinator read one policy, and the copy says what
    /// forgetting costs. Mirrors Android's `UiLabelsTest`.
    func testForgetIsOfferedOnlyInIdleAndItsConfirmationNamesTheSixDigitCode() throws {
        let statuses: [SessionStatus] = [.idle, .discovering, .pairing, .connecting, .connected, .rideActive,
                                         .reconnecting, .disconnected, .ending, .error]
        for status in statuses {
            let hint = UiPresentation.forgetPeerUnavailableHint(status)
            XCTAssertEqual(hint == nil, status == .idle, "\(status)")
            XCTAssertFalse(hint?.localizedCaseInsensitiveContains("peer") ?? false)
        }
        let confirmation = UiPresentation.forgetPeerConfirmation("Rider")
        XCTAssertTrue(confirmation.contains("six-digit code"))
        XCTAssertTrue(confirmation.contains("identity"), "it says the identity is kept")
        XCTAssertFalse(confirmation.localizedCaseInsensitiveContains("peer"))
        XCTAssertNil(UiPresentation.forgetPeerResultLabel(.forgotten))
        // SEC-007 / ADR-012 Amendment A10: a forget storage did not follow is never worded as done, says the phone
        // may return after a restart, and offers the retry. (Before the security integration this was `.failed`,
        // "still trusted".)
        let unsaved = try XCTUnwrap(UiPresentation.forgetPeerResultLabel(.notPersisted))
        XCTAssertTrue(unsaved.contains("could not save") && unsaved.contains("after RideLink restarts") && unsaved.contains("Try again"))
        XCTAssertFalse(unsaved.localizedCaseInsensitiveContains("forgotten"), "never reported as done")
        XCTAssertTrue(UiPresentation.forgetPeerResultLabel(.notStored)?.contains("already forgotten") ?? false)
        XCTAssertTrue(UiPresentation.pinMismatchExplanation.contains("Paired phones"))
    }
}
