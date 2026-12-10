import FaceReaderAPI

/// One upright camera frame (the platform applies the sensor rotation).
public struct Frame {
    public let data: [UInt8]
    public let width: Int
    public let height: Int
    /// Bytes per row of the first plane.
    public let stride: Int
    public let format: PixelFormat
    /// Sensor time, monotonic.
    public let timestampNs: Int64

    public init(data: [UInt8], width: Int, height: Int, stride: Int, format: PixelFormat, timestampNs: Int64) {
        self.data = data
        self.width = width
        self.height = height
        self.stride = stride
        self.format = format
        self.timestampNs = timestampNs
    }
}

public enum PixelFormat: Int32 { case rgba = 1, bgra = 2, nv21 = 3 }

/// What to show the customer while the camera runs.
public enum Hint { case none, centre, closer, moreLight, oneFace, holdStill }

/// The camera as the platform opens it (AVFoundation on iOS).
public protocol Camera: AnyObject {
    func open(host: CaptureHost) -> CameraOpen
}

public enum CameraOpen {
    case opened(CameraSession)
    case noCamera
    case permissionDenied
}

public protocol CameraSession: AnyObject {
    /// True for a physical camera, false for a virtual one, nil when the platform cannot tell.
    var physical: Bool? { get }
    /// The next frame, or nil when the customer closed the camera.
    func next() -> Frame?
    func show(_ hint: Hint)
    func close()
}

/// The aligned face handed to the models: 112 x 112 RGB, 3 bytes a pixel.
public let alignedSize = 112

public struct Point: Equatable {
    public let x: Float
    public let y: Float
    public init(x: Float, y: Float) { self.x = x; self.y = y }
}

/// Landmarks: eye on the image's left, eye on the image's right, nose tip, mouth corner on the
/// image's left, mouth corner on the image's right.
public struct DetectedFace {
    public let left, top, right, bottom, confidence: Float
    public let landmarks: [Point]
    public init(left: Float, top: Float, right: Float, bottom: Float, confidence: Float, landmarks: [Point]) {
        precondition(landmarks.count == 5, "five landmarks")
        self.left = left
        self.top = top
        self.right = right
        self.bottom = bottom
        self.confidence = confidence
        self.landmarks = landmarks
    }
}

/// The learned models on Core ML, from a verified `ModelPackage`. A nil answer is a model error:
/// the check becomes unavailable, never a pass.
public protocol FaceModels: AnyObject {
    var version: String { get }
    var embeddingSize: Int { get }
    var matchScale: Float { get }
    var matchOffset: Float { get }
    func detect(_ frame: Frame) -> [DetectedFace]?
    func embed(_ aligned: [UInt8]) -> [Float]?
    /// Presentation attack model: the probability the face is live.
    func live(_ aligned: [UInt8]) -> Float?
    /// The probability the sequence is generated or replayed.
    func deepfake(_ aligned: [[UInt8]]) -> Float?
}

/// Where the template lives between checks: sealed by a Secure Enclave key on iOS
/// (`SecureEnclaveTemplateVault`). The core hands over the plain template only to be sealed.
public protocol TemplateVault: AnyObject {
    func save(_ plain: [UInt8]) -> Bool
    func load() -> [UInt8]?
    /// The sealed template and its key are destroyed, not just forgotten.
    func erase() -> Bool
}
