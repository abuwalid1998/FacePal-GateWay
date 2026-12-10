#if canImport(CryptoKit)
import CryptoKit
@testable import FaceReaderNative
import Foundation
import XCTest

/// Runs where CryptoKit exists (macOS CI); the Kotlin twin runs everywhere.
final class ModelPackageTests: XCTestCase {
    let steps = ["detection": "det.mlmodel", "embedding": "emb.mlmodel", "pad": "pad.mlmodel", "deepfake": "df.mlmodel"]

    func signed(_ key: P256.Signing.PrivateKey) throws -> URL {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        var entries: [[String: Any]] = []
        for (step, name) in steps {
            let data = Data(name.utf8)
            try data.write(to: dir.appendingPathComponent(name))
            let sha = SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
            entries.append(["step": step, "name": name, "bytes": data.count, "sha256": sha, "card": "ml/models/cards/x.md"])
        }
        let manifest = try JSONSerialization.data(withJSONObject: [
            "format": "facereader-package/1", "version": "fr-1.0.0", "created": "2026-12-10T00:00:00Z",
            "embedding_size": 512, "match_scale": 14.0, "match_offset": 0.55, "files": entries,
        ] as [String: Any])
        try manifest.write(to: dir.appendingPathComponent("manifest.json"))
        try key.signature(for: manifest).derRepresentation.write(to: dir.appendingPathComponent("manifest.sig"))
        return dir
    }

    func testAPinnedKeyOpensAndAnythingElseIsRefused() throws {
        let key = P256.Signing.PrivateKey()
        let dir = try signed(key)
        let pkg = try ModelPackage.open(dir, trustedKeys: [key.publicKey])
        XCTAssertEqual(pkg.version, "fr-1.0.0")
        XCTAssertEqual(Set(pkg.files.keys), ModelPackage.requiredSteps)
        XCTAssertThrowsError(try ModelPackage.open(dir, trustedKeys: [P256.Signing.PrivateKey().publicKey]))
        try Data("swapped".utf8).write(to: dir.appendingPathComponent("emb.mlmodel"))
        XCTAssertThrowsError(try ModelPackage.open(dir, trustedKeys: [key.publicKey]))
    }
}
#endif
