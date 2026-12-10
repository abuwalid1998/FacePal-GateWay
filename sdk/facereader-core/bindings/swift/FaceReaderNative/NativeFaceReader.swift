import FaceReaderAPI
import FaceReaderCore
import Foundation

/// The real FaceReader on iOS: the C++ core (sdk/facereader-core/core) called through its C
/// interface. `models` is nil when no package passed `ModelPackage.open`: every check is then
/// `.unavailable(.modelInvalid)` and the SDK offers the bank's fallback. One check at a time.
public final class NativeFaceReader: FaceReader {
    public struct Settings {
        public var captureMs: Int32 = 1200
        public var timeoutMs: Int32 = 8000
        public var minMatch: Float = 0.90
        public var minLiveness: Float = 0.90
        public var minRppg: Float = 0.60
        public var maxDeepfake: Float = 0.10
        public init() {}
    }

    public let modelVersion: String
    private let bridge: Bridge
    private let camera: Camera
    private let reader: OpaquePointer
    private let versionC: UnsafeMutablePointer<CChar>?
    private let lock = NSLock()

    public init?(models: FaceModels?, vault: TemplateVault, camera: Camera, settings: Settings = Settings()) {
        bridge = Bridge(models: models, vault: vault)
        self.camera = camera
        modelVersion = models?.version ?? "none"
        versionC = models.map { strdup($0.version) } ?? nil
        let ctx = Unmanaged.passUnretained(bridge).toOpaque()
        var table = fr_models()
        table.ctx = ctx
        table.version = UnsafePointer(versionC)
        table.embedding_size = Int32(models?.embeddingSize ?? 0)
        table.match_scale = models?.matchScale ?? 0
        table.match_offset = models?.matchOffset ?? 0
        table.detect = detectCallback
        table.embed = embedCallback
        table.pad = liveCallback
        table.deepfake = deepfakeCallback
        var vaultTable = fr_vault(ctx: ctx, save: saveCallback, load: loadCallback, erase: eraseCallback)
        var config = fr_config()
        fr_config_default(&config)
        config.capture_ms = settings.captureMs
        config.timeout_ms = settings.timeoutMs
        config.min_match = settings.minMatch
        config.min_liveness = settings.minLiveness
        config.min_rppg = settings.minRppg
        config.max_deepfake = settings.maxDeepfake
        let made: OpaquePointer? = models == nil
            ? fr_reader_new(nil, &vaultTable, &config)
            : fr_reader_new(&table, &vaultTable, &config)
        guard let made else {
            free(versionC)
            return nil
        }
        reader = made
    }

    deinit {
        fr_reader_free(reader)
        free(versionC)
    }

    public func enrol(host: CaptureHost) -> FaceCheckResult { check(host: host, mode: Int32(FR_ENROL.rawValue), stepUp: false) }

    public func verify(host: CaptureHost, stepUp: Bool) -> FaceCheckResult {
        check(host: host, mode: Int32(FR_VERIFY.rawValue), stepUp: stepUp)
    }

    public func hasTemplate() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return fr_has_template(reader) == 1
    }

    public func deleteTemplate() {
        lock.lock()
        defer { lock.unlock() }
        precondition(fr_delete_template(reader) == 0, "the template could not be erased")
    }

    private func check(host: CaptureHost, mode: Int32, stepUp: Bool) -> FaceCheckResult {
        lock.lock()
        defer { lock.unlock() }
        let session: CameraSession
        switch camera.open(host: host) {
        case .noCamera: return .unavailable(.noCamera)
        case .permissionDenied: return .unavailable(.permissionDenied)
        case let .opened(s): session = s
        }
        defer { session.close() }
        var cam = fr_camera(physical: session.physical.map { $0 ? 1 : 0 } ?? -1)
        var status = fr_begin(reader, mode, stepUp ? 1 : 0, &cam)
        while status != Int32(FR_DONE.rawValue) {
            guard let frame = session.next() else {
                fr_cancel(reader)
                break
            }
            bridge.frame = frame
            status = frame.data.withUnsafeBufferPointer { px -> Int32 in
                let enough = frame.stride * frame.height * (frame.format == .nv21 ? 3 : 2) / 2
                guard px.count >= enough else { return Int32(FR_CONTINUE.rawValue) }
                var f = fr_frame(data: px.baseAddress, width: Int32(frame.width), height: Int32(frame.height),
                                 stride: Int32(frame.stride), format: frame.format.rawValue, timestamp_ns: frame.timestampNs)
                return fr_push_frame(reader, &f)
            }
            bridge.frame = nil
            session.show(Self.hint(status))
        }
        var r = fr_result()
        guard fr_finish(reader, &r) == 0 else { return .unavailable(.modelInvalid) }
        return result(r)
    }

    private func result(_ r: fr_result) -> FaceCheckResult {
        var evidence: LivenessEvidence?
        if r.has_evidence == 1 {
            let checkId = withUnsafeBytes(of: r.check_id) { String(cString: $0.bindMemory(to: CChar.self).baseAddress!) }
            let d = withUnsafeBytes(of: r.durations_ms) { Array($0.bindMemory(to: Int64.self)) }
            let integrity: CameraIntegrity = r.camera_integrity == FR_CAMERA_REAL ? .real
                : (r.camera_integrity == FR_CAMERA_VIRTUAL ? .virtual : .unknown)
            evidence = LivenessEvidence(
                checkId: checkId, match: Self.exact(r.match), liveness: Self.exact(r.liveness), rppg: Self.exact(r.rppg),
                deepfake: Self.exact(r.deepfake), cameraIntegrity: integrity, modelVersion: modelVersion,
                durationsMs: Dictionary(uniqueKeysWithValues: zip(Self.steps, d.prefix(5).map { Int($0) }))
            )
        }
        switch r.outcome {
        case FR_PASSED:
            guard let evidence else { return .unavailable(.modelInvalid) }
            return .passed(evidence)
        case FR_FAILED:
            let reasons: [UInt32: FailureReason] = [
                FR_NO_MATCH.rawValue: .noMatch, FR_NOT_LIVE.rawValue: .notLive, FR_POOR_LIGHT.rawValue: .poorLight,
                FR_FACE_NOT_CENTRED.rawValue: .faceNotCentred,
            ]
            return .failed(reasons[r.reason.rawValue] ?? .timedOut, evidence)
        case FR_UNAVAILABLE:
            let reasons: [UInt32: UnavailableReason] = [
                FR_NO_CAMERA.rawValue: .noCamera, FR_VIRTUAL_CAMERA.rawValue: .virtualCamera,
                FR_NO_TEMPLATE.rawValue: .noTemplate, FR_PERMISSION_DENIED.rawValue: .permissionDenied,
            ]
            return .unavailable(reasons[r.reason.rawValue] ?? .modelInvalid)
        default:
            return .cancelled
        }
    }

    private static let steps = ["capture", "geometry", "rppg", "deepfake", "match"]

    /// The float's shortest decimal form, so 0.95 is 0.95 in the evidence.
    private static func exact(_ f: Float) -> Double { Double("\(f)") ?? Double(f) }

    private static func hint(_ status: Int32) -> Hint {
        switch UInt32(status) {
        case FR_HINT_CENTRE.rawValue: return .centre
        case FR_HINT_CLOSER.rawValue: return .closer
        case FR_HINT_LIGHT.rawValue: return .moreLight
        case FR_HINT_ONE_FACE.rawValue: return .oneFace
        case FR_HINT_HOLD_STILL.rawValue: return .holdStill
        default: return .none
        }
    }
}

/// What the core calls back into. Every failure is an error code, never a pass.
final class Bridge {
    let models: FaceModels?
    let vault: TemplateVault
    var frame: Frame?

    init(models: FaceModels?, vault: TemplateVault) {
        self.models = models
        self.vault = vault
    }

    static func of(_ ctx: UnsafeMutableRawPointer?) -> Bridge { Unmanaged<Bridge>.fromOpaque(ctx!).takeUnretainedValue() }
}

private let alignedBytes = alignedSize * alignedSize * 3

private func aligned(_ p: UnsafePointer<UInt8>) -> [UInt8] { Array(UnsafeBufferPointer(start: p, count: alignedBytes)) }

private let detectCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<fr_frame>?, UnsafeMutablePointer<fr_face>?, Int32) -> Int32 = { ctx, _, faces, capacity in
    let b = Bridge.of(ctx)
    guard let frame = b.frame, let faces, let found = b.models?.detect(frame) else { return -1 }
    for (i, f) in found.prefix(Int(capacity)).enumerated() {
        let l = f.landmarks.map { fr_point(x: $0.x, y: $0.y) }
        faces[i] = fr_face(left: f.left, top: f.top, right: f.right, bottom: f.bottom, confidence: f.confidence,
                           landmarks: (l[0], l[1], l[2], l[3], l[4]))
    }
    return Int32(found.count)
}

private let embedCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<UInt8>?, UnsafeMutablePointer<Float>?) -> Int32 = { ctx, crop, out in
    let b = Bridge.of(ctx)
    guard let crop, let out, let models = b.models else { return -1 }
    var input = aligned(crop)
    defer { input.withUnsafeMutableBufferPointer { $0.update(repeating: 0) } }
    guard var e = models.embed(input), e.count == models.embeddingSize else { return -1 }
    for i in 0 ..< e.count { out[i] = e[i] }
    e.withUnsafeMutableBufferPointer { $0.update(repeating: 0) }
    return 0
}

private let liveCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<UInt8>?, UnsafeMutablePointer<Float>?) -> Int32 = { ctx, crop, live in
    guard let crop, let live, let p = Bridge.of(ctx).models?.live(aligned(crop)), !p.isNaN else { return -1 }
    live.pointee = p
    return 0
}

private let deepfakeCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<UnsafePointer<UInt8>?>?, Int32, UnsafeMutablePointer<Float>?) -> Int32 = { ctx, crops, count, fake in
    guard let crops, let fake else { return -1 }
    let seq = (0 ..< Int(count)).compactMap { crops[$0].map(aligned) }
    guard let p = Bridge.of(ctx).models?.deepfake(seq), !p.isNaN else { return -1 }
    fake.pointee = p
    return 0
}

private let saveCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafePointer<UInt8>?, Int) -> Int32 = { ctx, plain, length in
    guard let plain else { return -1 }
    var bytes = Array(UnsafeBufferPointer(start: plain, count: length))
    defer { bytes.withUnsafeMutableBufferPointer { $0.update(repeating: 0) } }
    return Bridge.of(ctx).vault.save(bytes) ? 0 : -1
}

private let loadCallback: @convention(c) (UnsafeMutableRawPointer?, UnsafeMutablePointer<UInt8>?, Int, UnsafeMutablePointer<Int>?) -> Int32 = { ctx, out, capacity, length in
    guard var bytes = Bridge.of(ctx).vault.load() else { return 1 }
    defer { bytes.withUnsafeMutableBufferPointer { $0.update(repeating: 0) } }
    guard let out, let length, bytes.count <= capacity else { return -1 }
    for i in 0 ..< bytes.count { out[i] = bytes[i] }
    length.pointee = bytes.count
    return 0
}

private let eraseCallback: @convention(c) (UnsafeMutableRawPointer?) -> Int32 = { ctx in
    Bridge.of(ctx).vault.erase() ? 0 : -1
}
