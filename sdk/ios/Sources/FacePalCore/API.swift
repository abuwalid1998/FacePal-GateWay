import Foundation

/// A problem answer from FacePal (RFC 9457 with a FacePal `code`).
public struct FacePalProblem: Error, Equatable {
    public let status: Int
    public let code: String
    public init(status: Int, code: String) {
        self.status = status
        self.code = code
    }
}

/// The network could not give an answer; nothing is known about the outcome.
public struct NetworkError: Error {}

public struct HTTPRequest {
    public let method: String
    public let url: URL
    public let headers: [String: String]
    public let body: Data?
}

public struct HTTPResponse {
    public let status: Int
    public let body: Data
    public init(status: Int, body: Data) {
        self.status = status
        self.body = body
    }
}

/// How requests leave the phone. On iOS, URLSession with certificate pinning; in tests, a fake.
public protocol Transport {
    /// Blocks; throws NetworkError when no answer came back.
    func send(_ request: HTTPRequest) throws -> HTTPResponse
}

public struct ApprovalAccepted: Equatable {
    public let paymentId: String
    public let status: String
}

/// The phone's calls to FacePal. Calls that need the device carry a fresh device proof; writes
/// carry an Idempotency-Key the caller keeps across retries.
public struct FacePalAPI {
    static let maxBody = 64 * 1024
    let env: FacePalEnvironment
    let transport: Transport

    public init(env: FacePalEnvironment, transport: Transport) {
        self.env = env
        self.transport = transport
    }

    public func jwks() throws -> JWKS { try JWKS.parse(get("/.well-known/jwks.json", proof: nil)) }

    public func sdkSettings(tenantId: String) throws -> String {
        guard tenantId.range(of: "^[a-z][a-z0-9]{1,39}$", options: .regularExpression) != nil else { throw BadRequest(reason: "bad bank ID") }
        guard let o = JSONObject(try get("/v1/sdk-settings/\(tenantId)", proof: nil)), let jws = o.str("settings_jws") else { throw NetworkError() }
        return jws
    }

    public func paymentRequest(id: String, proofs: DeviceProofs) throws -> PayerRequest {
        guard LinkVerifier.requestId.matches(id) else { throw BadRequest(reason: "bad request ID") }
        let path = "/v1/payment-requests/\(id)"
        return try PayerRequest.parse(get(path, proof: try proofs.forRequest(method: "GET", path: path)))
    }

    public func submitApproval(id: String, approvalJws: String, evidence: EvidenceRecord, idempotencyKey: String, proofs: DeviceProofs) throws -> ApprovalAccepted {
        guard LinkVerifier.requestId.matches(id) else { throw BadRequest(reason: "bad request ID") }
        let path = "/v1/payment-requests/\(id)/approval"
        let body = "{\"approval_jws\":\(quote(approvalJws)),\"liveness_evidence\":\(quote(evidence.base64url))}"
        let res = try transport.send(HTTPRequest(
            method: "POST", url: url(path),
            headers: ["Idempotency-Key": idempotencyKey, "X-FacePal-App-Attestation": try proofs.forRequest(method: "POST", path: path),
                      "Content-Type": "application/json"],
            body: Data(body.utf8)))
        guard res.body.count <= FacePalAPI.maxBody else { throw NetworkError() }
        guard res.status == 202 else { throw problem(res) }
        guard let o = JSONObject(res.body), let pid = o.str("id") else { throw NetworkError() }
        return ApprovalAccepted(paymentId: pid, status: o.str("status") ?? "AUTHORISED")
    }

    private func url(_ path: String) -> URL { URL(string: path, relativeTo: env.apiBase)!.absoluteURL }

    private func get(_ path: String, proof: String?) throws -> Data {
        var headers: [String: String] = [:]
        if let proof { headers["X-FacePal-App-Attestation"] = proof }
        let res = try transport.send(HTTPRequest(method: "GET", url: url(path), headers: headers, body: nil))
        guard res.body.count <= FacePalAPI.maxBody else { throw NetworkError() }
        guard res.status == 200 else { throw problem(res) }
        return res.body
    }

    private func problem(_ res: HTTPResponse) -> FacePalProblem {
        FacePalProblem(status: res.status, code: JSONObject(res.body)?.str("code") ?? "HTTP_\(res.status)")
    }
}
