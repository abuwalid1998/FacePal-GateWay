import FaceReaderAPI
import Foundation

public struct BadRequest: Error { public let reason: String }

/// What getPaymentRequest returns (payment-v1 PayerPaymentRequest): what the phone shows and signs.
public struct PayerRequest: Equatable {
    public let id: String
    public let tenantId: String
    public let merchantId: String
    public let merchantName: String
    public let merchantCity: String?
    public let terminalId: String
    public let money: Money
    public let nonce: String
    public let issuedAt: String
    public let expiresAt: Date
    public let status: String
    public let orderReference: String?
    /// Medium risk (design 4.7): the approval must answer a stricter face check.
    public let stepUpRequired: Bool

    static let noncePattern = try! NSRegularExpression(pattern: "^[A-Za-z0-9_-]{22}$")

    public static func parse(_ data: Data) throws -> PayerRequest {
        guard let o = JSONObject(data), let m = o.object("merchant") else { throw BadRequest(reason: "no merchant") }
        let nonce = o.str("nonce") ?? ""
        guard noncePattern.matches(nonce) else { throw BadRequest(reason: "nonce is not 128 bits of base64url") }
        guard let id = o.str("id"), LinkVerifier.requestId.matches(id) else { throw BadRequest(reason: "bad id") }
        guard let issued = o.str("issued_at"), Time.parse(issued) != nil,
              let expires = o.str("expires_at").flatMap(Time.parse) else { throw BadRequest(reason: "bad times") }
        guard let money = Money(amount: o.str("amount") ?? "", currency: o.str("currency") ?? "") else { throw BadRequest(reason: "bad money") }
        guard let tenant = o.str("tenant_id"), let mid = m.str("id"), let name = m.str("name"),
              let terminal = o.str("terminal_id"), let status = o.str("status") else { throw BadRequest(reason: "missing field") }
        return PayerRequest(id: id, tenantId: tenant, merchantId: mid, merchantName: name, merchantCity: m.str("city"),
                            terminalId: terminal, money: money, nonce: nonce, issuedAt: issued, expiresAt: expires,
                            status: status, orderReference: o.str("order_reference"), stepUpRequired: o.bool("step_up_required") ?? false)
    }

    /// The request must say what the signed link said; a mismatch means tampering.
    public func matches(_ link: VerifiedLink) -> Bool {
        id == link.requestId && tenantId == link.tenantId && merchantId == link.merchantId &&
            terminalId == link.terminalId && money == link.money
    }
}

/// The challenge the phone signs (contracts/challenge.schema.json), in the schema's field order.
public enum Challenge {
    public static let type = "facepal-approval+jws"
    static let deviceIdPattern = try! NSRegularExpression(pattern: "^dev_[0-9A-HJKMNP-TV-Z]{26}$")

    public static func payload(request: PayerRequest, sourceAccountRef: String, deviceId: String, keyId: String,
                               evidence: EvidenceRecord, signedAt: Date, stepUp: Bool) throws -> String {
        guard (1...64).contains(sourceAccountRef.count) else { throw BadRequest(reason: "source account reference is 1 to 64 characters") }
        guard deviceIdPattern.matches(deviceId) else { throw BadRequest(reason: "device ID is dev_ + 26 characters") }
        var s = "{\"ver\":1"
        s += ",\"request_id\":\(quote(request.id))"
        s += ",\"tenant_id\":\(quote(request.tenantId))"
        s += ",\"amount\":\(quote(request.money.amount))"
        s += ",\"currency\":\(quote(request.money.currency))"
        s += ",\"merchant_id\":\(quote(request.merchantId))"
        s += ",\"merchant_name\":\(quote(request.merchantName))"
        s += ",\"terminal_id\":\(quote(request.terminalId))"
        s += ",\"source_account_ref\":\(quote(sourceAccountRef))"
        s += ",\"nonce\":\(quote(request.nonce))"
        s += ",\"issued_at\":\(quote(request.issuedAt))"
        s += ",\"signed_at\":\(quote(Time.format(signedAt)))"
        s += ",\"device_id\":\(quote(deviceId))"
        s += ",\"key_id\":\(quote(keyId))"
        s += ",\"liveness_evidence_sha256\":\(quote(evidence.sha256))"
        if stepUp { s += ",\"step_up\":true" }
        return s + "}"
    }
}

/// Facts about the phone for the evidence record and the enrolment.
public struct DeviceFacts: Equatable {
    public let model: String
    public let osVersion: String
    public let rooted: Bool
    public let platform: String

    public init(model: String, osVersion: String, rooted: Bool, platform: String) {
        self.model = model
        self.osVersion = osVersion
        self.rooted = rooted
        self.platform = platform
    }
}

/// The liveness evidence record as bytes (ADR-0007): sent as base64url, its SHA-256 signed in the challenge.
public struct EvidenceRecord {
    public let bytes: Data
    public var base64url: String { B64.url(bytes) }
    public var sha256: String { B64.url(digestSHA256(bytes)) }

    /// `settingsVersion` is the rollout version of the settings the check ran under (ADR-0062), when they named one.
    public static func of(_ e: LivenessEvidence, attestation: String, device: DeviceFacts, sdkVersion: String, settingsVersion: Int? = nil) -> EvidenceRecord {
        precondition(["passed", "failed", "not_available"].contains(attestation))
        precondition(settingsVersion.map { $0 >= 0 } ?? true)
        let durations = e.durationsMs.sorted { $0.key < $1.key }.map { "\(quote($0.key)):\($0.value)" }.joined(separator: ",")
        var s = "{\"check_id\":\(quote(e.checkId))"
        s += ",\"scores\":{\"match\":\(score(e.match)),\"liveness\":\(score(e.liveness)),\"rppg\":\(score(e.rppg)),\"deepfake\":\(score(e.deepfake))}"
        s += ",\"camera_integrity\":\(quote(e.cameraIntegrity.rawValue))"
        s += ",\"attestation\":\(quote(attestation))"
        s += ",\"model_version\":\(quote(e.modelVersion))"
        s += ",\"sdk_version\":\(quote(sdkVersion))"
        if let v = settingsVersion { s += ",\"settings_version\":\(v)" }
        s += ",\"device\":{\"model\":\(quote(String(device.model.prefix(64)))),\"os_version\":\(quote(String(device.osVersion.prefix(20)))),\"rooted\":\(device.rooted)}"
        s += ",\"durations_ms\":{\(durations)}}"
        return EvidenceRecord(bytes: Data(s.utf8))
    }

    /// Shortest decimal for a score, never exponent notation.
    static func score(_ d: Double) -> String { decimal(d).description }

    static func decimal(_ d: Double) -> Decimal { Decimal(string: "\(d)", locale: Locale(identifier: "en_US_POSIX"))! }
}
