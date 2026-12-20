import Crypto
import FaceReaderAPI
@testable import FacePalCore
import Foundation

/// A software key for tests; phones use the Secure Enclave.
final class SoftwareKey: DeviceKey {
    let privateKey = P256.Signing.PrivateKey()
    var publicKey: P256.Signing.PublicKey { privateKey.publicKey }
    func sign(_ input: Data) throws -> Data { try privateKey.signature(for: input).rawRepresentation }
    func jwk(kid: String) -> String { "{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"\(kid)\",\"x\":\"\(ES256.x(publicKey))\",\"y\":\"\(ES256.y(publicKey))\"}" }
}

/// FacePal's side in tests: its link and settings key, generated at test time.
enum FacePalKeys {
    static let link = SoftwareKey()
    static let kid = "link-2026-01"
    static var jwks: String { "{\"keys\":[\(link.jwk(kid: kid))]}" }
    static var source: KeySource { StaticKeys([kid: link.publicKey]) }

    static func sign(_ type: String, _ payload: String, key: SoftwareKey = link, kid: String = kid) -> String {
        let input = B64.url("{\"alg\":\"ES256\",\"kid\":\"\(kid)\",\"typ\":\"\(type)\"}") + "." + B64.url(payload)
        return input + "." + B64.url(try! key.sign(Data(input.utf8)))
    }
}

enum Samples {
    static let requestId = "rq_01JF8Z6X0Y3V5T7R9P1N3M5K7H"
    static let deviceId = "dev_01JF8Z6X0Y3V5T7R9P1N3M5K7J"
    static let nonce = "q1w2e3r4t5y6u7i8o9p0aA"
    static let linkHost = "pay.facepal.test"
    static let now = Date(timeIntervalSince1970: 1_796_896_800) // 2026-12-10T10:00:00Z
    static var nowSeconds: Int64 { Int64(now.timeIntervalSince1970) }

    static func linkClaims(id: String = requestId, amount: String = "87.50", exp: Int64? = nil, iat: Int64? = nil) -> String {
        "{\"request_id\":\"\(id)\",\"tenant_id\":\"sbka\",\"merchant_id\":\"mer_cafe\",\"terminal_id\":\"t-01\",\"amount\":\"\(amount)\",\"currency\":\"ILS\",\"iat\":\(iat ?? nowSeconds),\"exp\":\(exp ?? nowSeconds + 120)}"
    }

    static func link(_ claims: String = linkClaims(), id: String = requestId) -> String {
        "https://\(linkHost)/r/\(id)?sig=" + FacePalKeys.sign(LinkVerifier.type, claims)
    }

    static func payerRequest(id: String = requestId, amount: String = "87.50", status: String = "CREATED", expires: Date? = nil, stepUp: Bool? = nil) -> String {
        let exp = Time.format(expires ?? now.addingTimeInterval(120))
        let step = stepUp.map { ",\"step_up_required\":\($0)" } ?? ""
        return "{\"id\":\"\(id)\",\"tenant_id\":\"sbka\",\"merchant\":{\"id\":\"mer_cafe\",\"name\":\"Café Yafa\",\"city\":\"Ramallah\"},\"terminal_id\":\"t-01\",\"amount\":\"\(amount)\",\"currency\":\"ILS\",\"order_reference\":\"ord-7\",\"nonce\":\"\(nonce)\",\"issued_at\":\"\(Time.format(now))\",\"expires_at\":\"\(exp)\",\"status\":\"\(status)\"\(step)}"
    }

    static func settingsClaims(tenant: String = "sbka", iat: Int64? = nil, exp: Int64? = nil, enabled: Bool = true, rollout: Int = 100,
                               min: String = "1.0.0", fallback: String = "bank_confirmation", minMatch: String = "0.90", minRppg: String = "0.60",
                               policy: String = "{\"block_rooted\":true,\"require_attestation\":true,\"block_emulators\":true}",
                               cohorts: String? = nil, rolloutVersion: String? = nil) -> String {
        "{\"ver\":1,\"tenant_id\":\"\(tenant)\",\"iat\":\(iat ?? nowSeconds),\"exp\":\(exp ?? nowSeconds + 86400),\"enabled\":\(enabled),\"rollout_percent\":\(rollout),\(cohorts.map { "\"cohorts\":\($0)," } ?? "")\(rolloutVersion.map { "\"rollout_version\":\($0)," } ?? "")\"min_sdk_version\":\"\(min)\",\"fallback\":\"\(fallback)\",\"device_policy\":\(policy),\"face_check\":{\"min_match\":\"\(minMatch)\",\"min_liveness\":\"0.90\",\"min_rppg\":\"\(minRppg)\",\"max_deepfake\":\"0.10\"}}"
    }

    static func settings(_ claims: String = settingsClaims()) -> String { FacePalKeys.sign(SdkSettings.type, claims) }
}

final class MemoryStore: CoreStore {
    var values: [String: String] = [:]
    func get(_ name: String) -> String? { values[name] }
    func put(_ name: String, _ value: String?) { values[name] = value }
}

final class Host: CaptureHost { let language = "ar" }

/// The repository's contracts/ folder.
let contracts = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../../../contracts").standardized

func json(_ data: Data) -> [String: Any] { try! JSONSerialization.jsonObject(with: data) as! [String: Any] }

func json(_ text: String) -> [String: Any] { json(Data(text.utf8)) }
