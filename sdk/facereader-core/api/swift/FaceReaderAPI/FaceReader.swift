/// The on-phone face check (design 4.6, component 03), the Swift twin of the Kotlin interface in
/// `api/kotlin`. The real reader (stage R) is a C++ core with Swift bindings; until then
/// `MockFaceReader` stands in.
///
/// Every implementation keeps the contract: images, frames, embeddings and the template never
/// leave the reader; results hold scores and context only. A check that cannot run is
/// `.unavailable`, never a pass. Calls block while the camera runs; call them off the main thread.
public protocol FaceReader: AnyObject {
    /// Model bundle version, e.g. `facereader-0.1.0-mock`; goes into the evidence record.
    var modelVersion: String { get }

    /// Setup (customer journey A.5): capture, build the template on the phone, return evidence.
    func enrol(host: CaptureHost) -> FaceCheckResult

    /// Payment: capture and compare with the template. `stepUp` asks for a stricter liveness challenge.
    func verify(host: CaptureHost, stepUp: Bool) -> FaceCheckResult

    func hasTemplate() -> Bool

    /// Switch-off and device change: the template is erased, not just forgotten.
    func deleteTemplate()
}

/// Where the reader may show its camera view; opaque to the platform-neutral SDK core.
public protocol CaptureHost: AnyObject {
    /// `ar` or `en`.
    var language: String { get }
}

public enum FaceCheckResult: Equatable {
    case passed(LivenessEvidence)
    case failed(FailureReason, LivenessEvidence?)
    case unavailable(UnavailableReason)
    case cancelled
}

public enum FailureReason: String, CaseIterable { case noMatch, notLive, poorLight, faceNotCentred, timedOut }

public enum UnavailableReason: String { case noCamera, virtualCamera, noTemplate, modelInvalid, permissionDenied }

public enum CameraIntegrity: String { case real, virtual, unknown }

/// The liveness evidence record (contracts/liveness-evidence.schema.json): scores and context,
/// never an image. Scores are probabilities, compared with decimal thresholds exactly.
public struct LivenessEvidence: Equatable {
    public static let durationSteps: Set<String> = ["capture", "geometry", "rppg", "deepfake", "match", "signing"]

    public let checkId: String
    public let match: Double
    public let liveness: Double
    public let rppg: Double
    public let deepfake: Double
    public let cameraIntegrity: CameraIntegrity
    public let modelVersion: String
    public let durationsMs: [String: Int]

    /// Nil when a score is outside [0, 1], the check ID is not 1 to 40 characters, or a step is unknown.
    public init?(checkId: String, match: Double, liveness: Double, rppg: Double, deepfake: Double,
                 cameraIntegrity: CameraIntegrity, modelVersion: String, durationsMs: [String: Int]) {
        guard [match, liveness, rppg, deepfake].allSatisfy({ (0.0...1.0).contains($0) }),
              (1...40).contains(checkId.count),
              durationsMs.keys.allSatisfy(LivenessEvidence.durationSteps.contains),
              durationsMs.values.allSatisfy({ $0 >= 0 }) else { return nil }
        self.checkId = checkId
        self.match = match
        self.liveness = liveness
        self.rppg = rppg
        self.deepfake = deepfake
        self.cameraIntegrity = cameraIntegrity
        self.modelVersion = modelVersion
        self.durationsMs = durationsMs
    }
}
