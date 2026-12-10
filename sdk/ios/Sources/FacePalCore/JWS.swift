import Crypto
import Foundation

public struct JWSRefused: Error, Equatable { public let reason: String }

/// A compact JWS read strictly: three parts, `alg` ES256, the expected `typ`, no `crit`, a 64-byte
/// signature. Anything else is refused before a key is even looked up.
public struct JWS {
    let header: JSONObject
    let payload: JSONObject
    private let signingInput: Data
    private let signature: Data

    public var kid: String? { header.str("kid") }

    public func isSigned(by key: P256.Signing.PublicKey) -> Bool { ES256.verify(key, input: signingInput, raw: signature) }

    public static func parse(_ compact: String, type: String) throws -> JWS {
        guard compact.count <= 16384 else { throw JWSRefused(reason: "JWS too large") }
        let parts = compact.split(separator: ".", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 3 else { throw JWSRefused(reason: "not a compact JWS") }
        guard let h = B64.decodeURL(parts[0]).flatMap(JSONObject.init) else { throw JWSRefused(reason: "bad header") }
        guard h.str("alg") == "ES256" else { throw JWSRefused(reason: "alg must be ES256") }
        guard h.str("typ") == type else { throw JWSRefused(reason: "typ must be \(type)") }
        guard h.raw["crit"] == nil else { throw JWSRefused(reason: "crit is not supported") }
        guard let p = B64.decodeURL(parts[1]).flatMap(JSONObject.init) else { throw JWSRefused(reason: "bad payload") }
        guard let sig = B64.decodeURL(parts[2]), sig.count == 64 else { throw JWSRefused(reason: "signature must be 64 bytes") }
        return JWS(header: h, payload: p, signingInput: Data("\(parts[0]).\(parts[1])".utf8), signature: sig)
    }

    /// Signs `payload` (JSON text) with the device key; the header order is fixed.
    public static func sign(type: String, payload: String, key: DeviceKey) throws -> String {
        let header = "{\"alg\":\"ES256\",\"kid\":\"\(key.keyId)\",\"typ\":\"\(type)\"}"
        let input = B64.url(header) + "." + B64.url(payload)
        let sig = try key.sign(Data(input.utf8))
        precondition(sig.count == 64, "device keys sign raw r||s")
        return input + "." + B64.url(sig)
    }
}

/// FacePal's published keys (`GET /.well-known/jwks.json`).
public struct JWKS {
    let keys: [String: P256.Signing.PublicKey]

    public func key(_ kid: String?) -> P256.Signing.PublicKey? { kid.flatMap { keys[$0] } }

    public var ids: Set<String> { Set(keys.keys) }

    public static func parse(_ data: Data) throws -> JWKS {
        guard let root = JSONObject(data), let list = root.array("keys") else { throw JWSRefused(reason: "no keys") }
        var keys: [String: P256.Signing.PublicKey] = [:]
        for item in list {
            guard let raw = item as? [String: Any] else { continue }
            let k = JSONObject(raw: raw)
            if raw["d"] != nil { throw JWSRefused(reason: "a private key was published") }
            guard k.str("kty") == "EC", k.str("crv") == "P-256", let kid = k.str("kid"),
                  let x = k.str("x"), let y = k.str("y"), let pub = ES256.publicKey(x: x, y: y) else { continue }
            keys[kid] = pub
        }
        return JWKS(keys: keys)
    }
}
