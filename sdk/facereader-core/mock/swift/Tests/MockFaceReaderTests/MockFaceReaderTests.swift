import FaceReaderAPI
import MockFaceReader
import XCTest

final class Host: CaptureHost { let language = "en" }

final class MockFaceReaderTests: XCTestCase {
    func testPaymentNeedsATemplateMadeAtSetup() {
        let reader = MockFaceReader()
        XCTAssertEqual(reader.verify(host: Host(), stepUp: false), .unavailable(.noTemplate))
        guard case .passed = reader.enrol(host: Host()) else { return XCTFail("setup should pass") }
        XCTAssertTrue(reader.hasTemplate())
        guard case .passed(let e) = reader.verify(host: Host(), stepUp: false) else { return XCTFail("payment should pass") }
        XCTAssertEqual(e.modelVersion, "facereader-0.1.0-mock")
        reader.deleteTemplate()
        XCTAssertFalse(reader.hasTemplate())
    }

    func testScriptedFailuresNeverPass() {
        let reader = MockFaceReader(flag: MockFaceReader.InMemoryFlag(present: true))
        reader.script = .noMatch
        guard case .failed(.noMatch, _) = reader.verify(host: Host(), stepUp: true) else { return XCTFail() }
        reader.script = .virtualCamera
        XCTAssertEqual(reader.verify(host: Host(), stepUp: false), .unavailable(.virtualCamera))
        reader.script = .cancel
        XCTAssertEqual(reader.verify(host: Host(), stepUp: false), .cancelled)
    }

    func testEvidenceOutsideTheContractIsRefused() {
        XCTAssertNil(LivenessEvidence(checkId: "x", match: 1.2, liveness: 0.9, rppg: 0.9, deepfake: 0, cameraIntegrity: .real, modelVersion: "m", durationsMs: [:]))
        XCTAssertNil(LivenessEvidence(checkId: "", match: 0.9, liveness: 0.9, rppg: 0.9, deepfake: 0, cameraIntegrity: .real, modelVersion: "m", durationsMs: [:]))
        XCTAssertNil(LivenessEvidence(checkId: "x", match: 0.9, liveness: 0.9, rppg: 0.9, deepfake: 0, cameraIntegrity: .real, modelVersion: "m", durationsMs: ["image": 1]))
    }
}
