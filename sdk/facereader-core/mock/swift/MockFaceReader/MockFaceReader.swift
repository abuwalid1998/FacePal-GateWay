import FaceReaderAPI
import Foundation

/// Stand-in FaceReader until stage R: no camera, no model, scripted outcomes. It keeps only a
/// flag that "a template exists". Its model version says `mock`, so the trust engine can tell its
/// evidence apart; production configuration must never accept it.
public final class MockFaceReader: FaceReader {
    public enum Script { case pass, noMatch, notLive, noCamera, virtualCamera, cancel }

    public static let modelVersionString = "facereader-0.1.0-mock"

    public var script: Script
    private let flag: TemplateFlag

    /// Where the mock remembers that a template was "made"; on iOS, UserDefaults.
    public protocol TemplateFlag: AnyObject { var present: Bool { get set } }

    public final class InMemoryFlag: TemplateFlag {
        public var present: Bool
        public init(present: Bool = false) { self.present = present }
    }

    public init(script: Script = .pass, flag: TemplateFlag = InMemoryFlag()) {
        self.script = script
        self.flag = flag
    }

    public var modelVersion: String { MockFaceReader.modelVersionString }

    public func enrol(host: CaptureHost) -> FaceCheckResult { run(enrolling: true) }

    public func verify(host: CaptureHost, stepUp: Bool) -> FaceCheckResult {
        flag.present ? run(enrolling: false) : .unavailable(.noTemplate)
    }

    public func hasTemplate() -> Bool { flag.present }

    public func deleteTemplate() { flag.present = false }

    private func run(enrolling: Bool) -> FaceCheckResult {
        switch script {
        case .pass:
            if enrolling { flag.present = true }
            return .passed(evidence(match: 0.97, liveness: 0.99))
        case .noMatch: return .failed(.noMatch, evidence(match: 0.41, liveness: 0.99))
        case .notLive: return .failed(.notLive, evidence(match: 0.95, liveness: 0.12))
        case .noCamera: return .unavailable(.noCamera)
        case .virtualCamera: return .unavailable(.virtualCamera)
        case .cancel: return .cancelled
        }
    }

    private func evidence(match: Double, liveness: Double) -> LivenessEvidence {
        var g = SystemRandomNumberGenerator()
        let id = (0..<8).map { _ in String(format: "%02x", UInt8.random(in: 0...255, using: &g)) }.joined()
        return LivenessEvidence(
            checkId: "fc_\(id)", match: match, liveness: liveness, rppg: 0.91, deepfake: 0.02,
            cameraIntegrity: .real, modelVersion: MockFaceReader.modelVersionString,
            durationsMs: ["capture": 400, "geometry": 90, "rppg": 950, "deepfake": 210, "match": 60]
        )!
    }
}
