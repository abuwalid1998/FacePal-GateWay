#if DEBUG
import CryptoKit
import FacePal
import Foundation

/// A fake FacePal and bank inside the app for UI tests (launch argument `-facepal-uitest`, debug
/// builds only). It signs with a key made at launch; nothing is committed and nothing leaves the phone.
final class UITestStack: Transport, EnrolmentForwarder {
    static var current: UITestStack?

    let linkHost: String
    private let key = P256.Signing.PrivateKey()
    private let requestId = "rq_01JF8Z6X0Y3V5T7R9P1N3M5K7H"

    init(linkHost: String) { self.linkHost = linkHost }

    private func b64(_ d: Data) -> String {
        d.base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }

    private func sign(_ type: String, _ payload: String) -> String {
        let input = b64(Data("{\"alg\":\"ES256\",\"kid\":\"uitest\",\"typ\":\"\(type)\"}".utf8)) + "." + b64(Data(payload.utf8))
        return input + "." + b64(try! key.signature(for: Data(input.utf8)).rawRepresentation)
    }

    private var now: Int { Int(Date().timeIntervalSince1970) }

    func freshLink() -> String {
        let claims = "{\"request_id\":\"\(requestId)\",\"tenant_id\":\"sbka\",\"merchant_id\":\"mer_cafe\",\"terminal_id\":\"t-01\",\"amount\":\"87.50\",\"currency\":\"ILS\",\"iat\":\(now),\"exp\":\(now + 120)}"
        return "https://\(linkHost)/r/\(requestId)?sig=" + sign("facepal-link+jws", claims)
    }

    func send(_ r: HTTPRequest) throws -> HTTPResponse {
        let iso = ISO8601DateFormatter()
        switch r.url.path {
        case "/.well-known/jwks.json":
            let x963 = key.publicKey.x963Representation
            let jwk = "{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"uitest\",\"x\":\"\(b64(x963.subdata(in: 1..<33)))\",\"y\":\"\(b64(x963.subdata(in: 33..<65)))\"}"
            return HTTPResponse(status: 200, body: Data("{\"keys\":[\(jwk)]}".utf8))
        case "/v1/sdk-settings/sbka":
            let s = "{\"ver\":1,\"tenant_id\":\"sbka\",\"iat\":\(now),\"exp\":\(now + 3600),\"enabled\":true,\"rollout_percent\":100,\"min_sdk_version\":\"1.0.0\",\"fallback\":\"bank_confirmation\",\"device_policy\":{\"block_rooted\":true,\"require_attestation\":false,\"block_emulators\":false},\"face_check\":{\"min_match\":\"0.90\",\"min_liveness\":\"0.90\",\"min_rppg\":\"0.60\",\"max_deepfake\":\"0.10\"}}"
            return HTTPResponse(status: 200, body: Data("{\"settings_jws\":\"\(sign("facepal-settings+jws", s))\"}".utf8))
        case "/v1/payment-requests/\(requestId)":
            let body = "{\"id\":\"\(requestId)\",\"tenant_id\":\"sbka\",\"merchant\":{\"id\":\"mer_cafe\",\"name\":\"Café Yafa\",\"city\":\"Ramallah\"},\"terminal_id\":\"t-01\",\"amount\":\"87.50\",\"currency\":\"ILS\",\"nonce\":\"q1w2e3r4t5y6u7i8o9p0aA\",\"issued_at\":\"\(iso.string(from: Date()))\",\"expires_at\":\"\(iso.string(from: Date().addingTimeInterval(120)))\",\"status\":\"CREATED\"}"
            return HTTPResponse(status: 200, body: Data(body.utf8))
        case "/v1/payment-requests/\(requestId)/approval":
            return HTTPResponse(status: 202, body: Data("{\"id\":\"pay_uitest\",\"status\":\"AUTHORISED\"}".utf8))
        default:
            return HTTPResponse(status: 404, body: Data("{\"code\":\"NOT_FOUND\"}".utf8))
        }
    }

    func forward(body: String, idempotencyKey: String) throws -> EnrolmentReceipt {
        try EnrolmentReceipt.parse(Data("{\"fpid\":\"fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H\",\"device\":{\"id\":\"dev_01JF8Z6X0Y3V5T7R9P1N3M5K7J\"},\"status\":\"READY\"}".utf8))
    }
}
#endif
