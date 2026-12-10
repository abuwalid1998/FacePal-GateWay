#if canImport(CryptoKit)
import CryptoKit
import Foundation

/// A signed model package (stage R.6, ADR-0022, decision 5), the twin of the Kotlin
/// `ModelPackage`. The folder holds manifest.json, manifest.sig (ECDSA P-256 / SHA-256, DER),
/// and the model files with their SHA-256. A package that fails any check is not used: the reader
/// runs without models and every check is `.unavailable(.modelInvalid)`. Security review: crypto code.
public struct ModelPackage {
    public let version: String
    public let embeddingSize: Int
    public let matchScale: Float
    public let matchOffset: Float
    /// Verified model file for each step: detection, embedding, pad, deepfake (landmarks optional).
    public let files: [String: URL]

    public struct Invalid: Error, Equatable { public let reason: String }

    public static let format = "facereader-package/1"
    public static let requiredSteps: Set<String> = ["detection", "embedding", "pad", "deepfake"]
    static let optionalSteps: Set<String> = ["landmarks"]

    public static func open(_ dir: URL, trustedKeys: [P256.Signing.PublicKey]) throws -> ModelPackage {
        func fail(_ reason: String) -> Invalid { Invalid(reason: reason) }
        guard let manifest = try? Data(contentsOf: dir.appendingPathComponent("manifest.json")),
              let sig = try? Data(contentsOf: dir.appendingPathComponent("manifest.sig")) else { throw fail("manifest or signature missing") }
        guard let signature = try? P256.Signing.ECDSASignature(derRepresentation: sig),
              trustedKeys.contains(where: { $0.isValidSignature(signature, for: manifest) }) else {
            throw fail("signature not from a trusted key")
        }
        guard let json = (try? JSONSerialization.jsonObject(with: manifest)) as? [String: Any] else { throw fail("manifest is not a JSON object") }
        guard json["format"] as? String == format else { throw fail("unknown format") }
        guard let version = json["version"] as? String, version.range(of: "^[A-Za-z0-9._-]{1,40}$", options: .regularExpression) != nil else {
            throw fail("bad version")
        }
        guard let dim = json["embedding_size"] as? Int, (64 ... 1024).contains(dim) else { throw fail("embedding_size out of range") }
        guard let scale = (json["match_scale"] as? NSNumber)?.doubleValue, let offset = (json["match_offset"] as? NSNumber)?.doubleValue,
              scale > 0, scale.isFinite, offset > -1, offset < 1 else { throw fail("bad match calibration") }
        guard let entries = json["files"] as? [[String: Any]] else { throw fail("files missing") }
        var files: [String: URL] = [:]
        var listed: Set<String> = ["manifest.json", "manifest.sig"]
        for e in entries {
            guard let name = e["name"] as? String, let step = e["step"] as? String, let sha = e["sha256"] as? String,
                  e["card"] is String, let bytes = e["bytes"] as? Int,
                  name.range(of: "^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$", options: .regularExpression) != nil else { throw fail("bad file entry") }
            guard requiredSteps.union(optionalSteps).contains(step), files[step] == nil else { throw fail("unknown or repeated step \(step)") }
            let url = dir.appendingPathComponent(name)
            guard let data = try? Data(contentsOf: url), data.count == bytes else { throw fail("\(name) missing or wrong size") }
            guard SHA256.hash(data: data).map({ String(format: "%02x", $0) }).joined() == sha else { throw fail("\(name) does not match its hash") }
            files[step] = url
            listed.insert(name)
        }
        guard requiredSteps.isSubset(of: Set(files.keys)) else { throw fail("missing steps") }
        let present = (try? FileManager.default.contentsOfDirectory(atPath: dir.path)) ?? []
        guard present.allSatisfy(listed.contains) else { throw fail("unlisted files") }
        return ModelPackage(version: version, embeddingSize: dim, matchScale: Float(scale), matchOffset: Float(offset), files: files)
    }
}
#endif
