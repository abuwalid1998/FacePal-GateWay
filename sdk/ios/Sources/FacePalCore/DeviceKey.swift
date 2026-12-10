import Crypto
import Foundation

/// The phone's signing key: in the Secure Enclave on iOS, never exportable.
public protocol DeviceKey: AnyObject {
    var publicKey: P256.Signing.PublicKey { get }

    /// ES256 over `input`; raw r || s.
    func sign(_ input: Data) throws -> Data
}

public extension DeviceKey {
    /// RFC 7638 thumbprint, the FPID vault's key ID.
    var keyId: String { ES256.thumbprint(publicKey) }
}

/// The phone's proof for each call (ADR-0020): `X-FacePal-App-Attestation`, bound to method and path.
public struct DeviceProofs {
    public static let type = "facepal-device+jws"
    let key: DeviceKey
    let tenantId: String
    let clock: () -> Date

    public init(key: DeviceKey, tenantId: String, clock: @escaping () -> Date) {
        self.key = key
        self.tenantId = tenantId
        self.clock = clock
    }

    public func forRequest(method: String, path: String) throws -> String {
        var g = SystemRandomNumberGenerator()
        let jti = Data((0..<16).map { _ in UInt8.random(in: 0...255, using: &g) })
        let payload = "{\"tenant_id\":\(quote(tenantId)),\"htm\":\(quote(method)),\"htu\":\(quote(path)),\"iat\":\(Int64(clock().timeIntervalSince1970)),\"jti\":\"\(B64.url(jti))\"}"
        return try JWS.sign(type: DeviceProofs.type, payload: payload, key: key)
    }
}
