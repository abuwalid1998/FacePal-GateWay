import FaceReaderAPI
@testable import FaceReaderNative
import Foundation
import XCTest

/// The real C++ core through the Swift binding, with a synthetic camera and stand-in models (the
/// twin of core/tests/scene.cpp and the Kotlin binding's SyntheticScene).
final class Scene {
    var identity = 3
    var pulse = 0.006
    var brightness = 1.0
    let width = 320, height = 240
    private let cx = 160.0, cy = 120.0, rx = 55.0, ry = 70.0
    private static let reference: [(Double, Double)] = [(38.2946, 51.6963), (73.5318, 51.5014), (56.0252, 71.7366), (41.5493, 92.3655), (70.7299, 92.2041)]

    private func point(_ u: Double, _ v: Double) -> Point {
        let k = rx / 40
        return Point(x: Float(cx + (u - 56) * k), y: Float(cy + (v - 66) * k))
    }

    func face() -> DetectedFace {
        DetectedFace(left: Float(cx - rx), top: Float(cy - ry), right: Float(cx + rx), bottom: Float(cy + ry), confidence: 0.99,
                     landmarks: Scene.reference.map { point($0.0, $0.1) })
    }

    func frame(_ seconds: Double, _ seed: inout UInt64) -> Frame {
        var px = [UInt8](repeating: 255, count: width * height * 4)
        let lm = face().landmarks
        let eyeR = 0.12 * Double(hypot(lm[1].x - lm[0].x, lm[1].y - lm[0].y))
        let p0 = point(48, 76), p1 = point(64, 86)
        let wave = sin(2 * Double.pi * 1.2 * seconds)
        let skin = [190.0, 140.0, 120.0], bg = [90.0, 110.0, 140.0], pbv = [0.333, 0.777, 0.535]
        func noise() -> Double { // about N(0, 2): a sum of uniforms is enough here
            var s = 0.0
            for _ in 0 ..< 3 {
                seed = seed &* 6364136223846793005 &+ 1442695040888963407
                s += Double(seed >> 40) / Double(1 << 24) - 0.5
            }
            return s * 4
        }
        for y in 0 ..< height {
            for x in 0 ..< width {
                var c = bg
                var flat = false
                let ex = (Double(x) - cx) / rx, ey = (Double(y) - cy) / ry
                if ex * ex + ey * ey <= 1 {
                    let tex = Double((UInt32(truncatingIfNeeded: x &* 73856093) ^ UInt32(truncatingIfNeeded: y &* 19349663)) % 25) - 12
                    c = (0 ..< 3).map { skin[$0] * (1 + pulse * pbv[$0] * wave) + tex }
                    for e in 0 ..< 2 where hypot(Double(x) - Double(lm[e].x), Double(y) - Double(lm[e].y)) < eyeR { c = [30, 30, 30] }
                    if Float(x) >= p0.x, Float(x) <= p1.x, Float(y) >= p0.y, Float(y) <= p1.y {
                        c = [16 + 32 * Double(identity), 200, 50]
                        flat = true
                    }
                }
                let o = (y * width + x) * 4
                for i in 0 ..< 3 {
                    let v = flat ? c[i] : c[i] * brightness + noise()
                    px[o + i] = UInt8(max(0, min(255, v.rounded())))
                }
            }
        }
        let jitter = (Double(seed >> 40) / Double(1 << 24) - 0.5) * 0.0008
        return Frame(data: px, width: width, height: height, stride: width * 4, format: .rgba,
                     timestampNs: 1_000_000_000 + Int64((seconds + jitter) * 1e9))
    }

    final class Models: FaceModels {
        let scene: Scene
        let version = "fr-test-1.0.0"
        let embeddingSize = 128
        let matchScale: Float = 14
        let matchOffset: Float = 0.55
        var liveScore: Float = 0.97
        var embedFails = false
        init(_ scene: Scene) { self.scene = scene }

        func detect(_: Frame) -> [DetectedFace]? { [scene.face()] }

        func embed(_ aligned: [UInt8]) -> [Float]? {
            if embedFails { return nil }
            var r = 0.0, n = 0.0
            for y in 78 ... 84 { for x in 50 ... 62 { r += Double(aligned[(y * alignedSize + x) * 3]); n += 1 } }
            var state = UInt32(truncatingIfNeeded: Int(((r / n - 16) / 32).rounded())) &* 2_654_435_761 &+ 12345
            return (0 ..< embeddingSize).map { _ in
                state = state &* 1_664_525 &+ 1_013_904_223
                return Float(state >> 8) / Float(1 << 24) * 2 - 1
            }
        }

        func live(_: [UInt8]) -> Float? { liveScore }
        func deepfake(_: [[UInt8]]) -> Float? { 0.03 }
    }

    final class Cam: Camera, CameraSession {
        let scene: Scene
        var physical: Bool? = true
        var stopAfter = Int.max
        var hints: [Hint] = []
        private var k = 0
        private var seed: UInt64 = 42
        init(_ scene: Scene) { self.scene = scene }

        func open(host _: CaptureHost) -> CameraOpen {
            k = 0
            return .opened(self)
        }

        func next() -> Frame? {
            guard k < stopAfter, k < 400 else { return nil }
            defer { k += 1 }
            return scene.frame(Double(k) / 30, &seed)
        }

        func show(_ hint: Hint) { hints.append(hint) }
        func close() {}
    }
}

final class MemoryVault: TemplateVault {
    var stored: [UInt8]?
    var erased = false
    func save(_ plain: [UInt8]) -> Bool { stored = plain.reversed(); return true } // stands in for sealing
    func load() -> [UInt8]? { stored.map { Array($0.reversed()) } }
    func erase() -> Bool { stored = nil; erased = true; return true }
}

final class Host: CaptureHost { let language = "ar" }

final class NativeFaceReaderTests: XCTestCase {
    let scene = Scene()
    lazy var models = Scene.Models(scene)
    lazy var camera = Scene.Cam(scene)
    let vault = MemoryVault()

    func reader(models m: FaceModels?? = nil) -> NativeFaceReader {
        NativeFaceReader(models: m ?? models, vault: vault, camera: camera)!
    }

    func testEnrolThenPayWithTheSameFacePasses() {
        let r = reader()
        XCTAssertFalse(r.hasTemplate())
        guard case .passed = r.enrol(host: Host()) else { return XCTFail("enrol") }
        XCTAssertTrue(r.hasTemplate())
        guard case let .passed(e) = r.verify(host: Host(), stepUp: false) else { return XCTFail("verify") }
        XCTAssertGreaterThan(e.match, 0.95)
        XCTAssertGreaterThan(e.rppg, 0.6)
        XCTAssertEqual(e.cameraIntegrity, .real)
        XCTAssertEqual(e.modelVersion, "fr-test-1.0.0")
        XCTAssertEqual(Set(e.durationsMs.keys), ["capture", "geometry", "rppg", "deepfake", "match"])
        XCTAssertTrue(e.checkId.hasPrefix("fc_") && e.checkId.count == 35)
    }

    func testSomeoneElseAndAStillPhotoFail() {
        let r = reader()
        _ = r.enrol(host: Host())
        scene.identity = 6
        guard case .failed(.noMatch, _) = r.verify(host: Host(), stepUp: false) else { return XCTFail("no match") }
        scene.identity = 3
        scene.pulse = 0
        guard case .failed(.notLive, _) = r.verify(host: Host(), stepUp: false) else { return XCTFail("not live") }
    }

    func testChecksThatCannotRunAreUnavailable() {
        XCTAssertEqual(reader(models: .some(nil)).enrol(host: Host()), .unavailable(.modelInvalid))
        let r = reader()
        XCTAssertEqual(r.verify(host: Host(), stepUp: false), .unavailable(.noTemplate))
        camera.physical = false
        XCTAssertEqual(r.enrol(host: Host()), .unavailable(.virtualCamera))
        camera.physical = true
        models.embedFails = true
        XCTAssertEqual(r.enrol(host: Host()), .unavailable(.modelInvalid))
    }

    func testCancelLightAndErase() {
        let r = reader()
        camera.stopAfter = 5
        XCTAssertEqual(r.enrol(host: Host()), .cancelled)
        camera.stopAfter = .max
        scene.brightness = 0.15
        guard case .failed(.poorLight, nil) = r.enrol(host: Host()) else { return XCTFail("poor light") }
        XCTAssertTrue(camera.hints.contains(.moreLight))
        scene.brightness = 1
        _ = r.enrol(host: Host())
        r.deleteTemplate()
        XCTAssertTrue(vault.erased)
        XCTAssertFalse(r.hasTemplate())
    }
}
