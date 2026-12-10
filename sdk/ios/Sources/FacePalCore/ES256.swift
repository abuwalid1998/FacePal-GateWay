import Crypto
import Foundation

/// ES256 (P-256, SHA-256) with the JOSE signature format: raw r || s, 64 bytes.
public enum ES256 {
    /// A public key from a JWK's base64url x and y; nil for anything not on P-256.
    public static func publicKey(x: String, y: String) -> P256.Signing.PublicKey? {
        guard let xb = B64.decodeURL(x), let yb = B64.decodeURL(y), xb.count == 32, yb.count == 32 else { return nil }
        return try? P256.Signing.PublicKey(x963Representation: Data([0x04]) + xb + yb)
    }

    public static func x(_ key: P256.Signing.PublicKey) -> String { B64.url(key.x963Representation.subdata(in: 1..<33)) }

    public static func y(_ key: P256.Signing.PublicKey) -> String { B64.url(key.x963Representation.subdata(in: 33..<65)) }

    /// RFC 7638 thumbprint: the device key ID the FPID vault uses.
    public static func thumbprint(_ key: P256.Signing.PublicKey) -> String {
        B64.url(digestSHA256("{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"\(x(key))\",\"y\":\"\(y(key))\"}"))
    }

    public static func verify(_ key: P256.Signing.PublicKey, input: Data, raw: Data) -> Bool {
        guard raw.count == 64, let sig = try? P256.Signing.ECDSASignature(rawRepresentation: raw) else { return false }
        return key.isValidSignature(sig, for: input)
    }
}
