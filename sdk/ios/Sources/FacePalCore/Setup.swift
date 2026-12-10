import FaceReaderAPI
import Foundation

/// An account the bank offers for FacePal (payment-v1 AccountLink): a token reference, never a card number.
public struct AccountLink: Equatable, Hashable {
    public let type: String
    public let reference: String
    public let label: String?
    public let isDefault: Bool

    public init?(type: String, reference: String, label: String?, isDefault: Bool) {
        guard ["iburaq_alias", "account_token", "network_token", "wallet"].contains(type), (1...64).contains(reference.count),
              !AccountLink.looksLikeCardNumber(reference), (label?.count ?? 0) <= 40 else { return nil }
        self.type = type
        self.reference = reference
        self.label = label
        self.isDefault = isDefault
    }

    /// 13 to 19 digits (spaces or dashes allowed) passing Luhn: refused before it leaves the phone.
    public static func looksLikeCardNumber(_ s: String) -> Bool {
        let digits = s.filter { $0 != " " && $0 != "-" }
        guard (13...19).contains(digits.count), digits.allSatisfy({ $0.isASCII && $0.isNumber }) else { return false }
        var sum = 0
        for (i, c) in digits.reversed().enumerated() {
            var d = Int(String(c))!
            if i % 2 == 1 { d *= 2; if d > 9 { d -= 9 } }
            sum += d
        }
        return sum % 10 == 0
    }
}

/// Spending limits the customer chooses within the bank's caps.
public struct Limits: Equatable {
    public let perPayment: Money
    public let perDay: Money

    public init?(perPayment: Money, perDay: Money) {
        guard perPayment.currency == perDay.currency, perPayment.value > 0, perPayment.value <= perDay.value else { return nil }
        self.perPayment = perPayment
        self.perDay = perDay
    }

    public func within(_ caps: Limits) -> Bool {
        perPayment.currency == caps.perPayment.currency && perPayment.value <= caps.perPayment.value && perDay.value <= caps.perDay.value
    }

    /// "200" or "200.5" from a text field become "200.00" and "200.50"; more places or anything else is refused.
    public static func parse(perPayment: String, perDay: String, currency: String) -> Limits? {
        func money(_ s: String) -> Money? {
            let t = s.trimmingCharacters(in: .whitespaces)
            guard t.range(of: "^(0|[1-9][0-9]{0,11})(\\.[0-9]{1,2})?$", options: .regularExpression) != nil else { return nil }
            let parts = t.split(separator: ".", omittingEmptySubsequences: false)
            let frac = parts.count == 2 ? String(parts[1]).padding(toLength: 2, withPad: "0", startingAt: 0) : "00"
            return Money(amount: "\(parts[0]).\(frac)", currency: currency)
        }
        guard let p = money(perPayment), let d = money(perDay) else { return nil }
        return Limits(perPayment: p, perDay: d)
    }
}

/// What the bank's app gives the setup flow.
public struct SetupInput {
    public let customerRef: String
    public let idplusVerified: Bool
    public let accounts: [AccountLink]
    public let bankCaps: Limits
    public let appVersion: String
    public let existingFpid: String?

    public init?(customerRef: String, idplusVerified: Bool, accounts: [AccountLink], bankCaps: Limits, appVersion: String, existingFpid: String? = nil) {
        guard (1...64).contains(customerRef.count), (1...10).contains(accounts.count), accounts.filter(\.isDefault).count <= 1 else { return nil }
        self.customerRef = customerRef
        self.idplusVerified = idplusVerified
        self.accounts = accounts
        self.bankCaps = bankCaps
        self.appVersion = appVersion
        self.existingFpid = existingFpid
    }
}

public struct Consent {
    public let acceptedAt: Date
    public let wordingVersion: String
    public init(acceptedAt: Date, wordingVersion: String) {
        self.acceptedAt = acceptedAt
        self.wordingVersion = wordingVersion
    }
}

public struct EnrolmentKey {
    public let key: DeviceKey
    public let keyStorage: String
    public let attestation: Attestation
    public init(key: DeviceKey, keyStorage: String, attestation: Attestation) {
        self.key = key
        self.keyStorage = keyStorage
        self.attestation = attestation
    }
}

/// The key could not be made in secure hardware or not attested: setup stops (fail closed).
public struct KeyCreationFailed: Error, Equatable {
    public let code: String
    public init(code: String) { self.code = code }
}

/// Makes the device key; on iOS in the Secure Enclave, attested with App Attest.
public protocol KeyMaker { func create() throws -> EnrolmentKey }

/// The bank's own path to FacePal: its back end and connector (payment-v1 createEnrolment).
public protocol EnrolmentForwarder { func forward(body: String, idempotencyKey: String) throws -> EnrolmentReceipt }

public struct EnrolmentReceipt: Equatable {
    public let fpid: String
    public let deviceId: String

    public init(fpid: String, deviceId: String) {
        self.fpid = fpid
        self.deviceId = deviceId
    }

    /// The createEnrolment answer (payment-v1 Enrolment).
    public static func parse(_ data: Data) throws -> EnrolmentReceipt {
        guard let o = JSONObject(data), let fpid = o.str("fpid"), fpid.range(of: "^fp_[0-9A-HJKMNP-TV-Z]{26}$", options: .regularExpression) != nil,
              let device = o.object("device")?.str("id"), Challenge.deviceIdPattern.matches(device) else { throw BadRequest(reason: "not an enrolment") }
        return EnrolmentReceipt(fpid: fpid, deviceId: device)
    }
}

public struct DeviceCheck {
    public let facts: DeviceFacts
    public let emulator: Bool
    public let attestationAvailable: Bool
    public init(facts: DeviceFacts, emulator: Bool, attestationAvailable: Bool) {
        self.facts = facts
        self.emulator = emulator
        self.attestationAvailable = attestationAvailable
    }
}

public enum SetupOutcome: Equatable {
    case ready(EnrolmentReceipt, defaultAccount: AccountLink)
    case stopped(String)
    case cancelled
}

/// The setup flow (customer journey Part A), as in the Android core: every phone-side check passes
/// before anything is sent, and a stop leaves the bank's usual way of paying in place.
public struct Setup {
    let reader: FaceReader
    let keys: KeyMaker
    let forwarder: EnrolmentForwarder
    let policy: DevicePolicy
    let sdkVersion: String
    let newIdempotencyKey: () -> String

    public init(reader: FaceReader, keys: KeyMaker, forwarder: EnrolmentForwarder, policy: DevicePolicy, sdkVersion: String,
                newIdempotencyKey: @escaping () -> String) {
        self.reader = reader
        self.keys = keys
        self.forwarder = forwarder
        self.policy = policy
        self.sdkVersion = sdkVersion
        self.newIdempotencyKey = newIdempotencyKey
    }

    public func run(_ input: SetupInput, consent: Consent?, limits: Limits, device: DeviceCheck, host: CaptureHost) -> SetupOutcome {
        guard let consent else { return .stopped("CONSENT_REQUIRED") }
        guard input.idplusVerified else { return .stopped("IDENTITY_NOT_VERIFIED") }
        guard limits.within(input.bankCaps) else { return .stopped("LIMITS_ABOVE_BANK_CAPS") }
        if policy.blockRooted && device.facts.rooted { return .stopped("DEVICE_ROOTED") }
        if policy.blockEmulators && device.emulator { return .stopped("DEVICE_EMULATOR") }
        if policy.requireAttestation && !device.attestationAvailable { return .stopped("ATTESTATION_UNAVAILABLE") }
        let evidence: LivenessEvidence
        switch reader.enrol(host: host) {
        case .passed(let e): evidence = e
        case .failed: return .stopped("FACE_SCAN_FAILED")
        case .unavailable: return .stopped("FACE_CHECK_UNAVAILABLE")
        case .cancelled: return .cancelled
        }
        let key: EnrolmentKey
        do { key = try keys.create() } catch let e as KeyCreationFailed {
            reader.deleteTemplate()
            return .stopped(e.code)
        } catch {
            reader.deleteTemplate()
            return .stopped("KEY_NOT_IN_HARDWARE")
        }
        let record = EvidenceRecord.of(evidence, attestation: key.attestation.type == "sandbox" ? "not_available" : "passed",
                                       device: device.facts, sdkVersion: sdkVersion)
        let receipt: EnrolmentReceipt
        do {
            receipt = try forwarder.forward(body: enrolmentBody(input, consent: consent, limits: limits, facts: device.facts, key: key, evidence: record),
                                            idempotencyKey: newIdempotencyKey())
        } catch let p as FacePalProblem {
            reader.deleteTemplate()
            return .stopped(p.code)
        } catch {
            reader.deleteTemplate()
            return .stopped("BANK_UNAVAILABLE")
        }
        return .ready(receipt, defaultAccount: input.accounts.first(where: \.isDefault) ?? input.accounts[0])
    }

    /// The createEnrolment body. No face image or template: there is no field for one.
    public func enrolmentBody(_ input: SetupInput, consent: Consent, limits: Limits, facts: DeviceFacts, key: EnrolmentKey, evidence: EvidenceRecord) -> String {
        let pub = key.key.publicKey
        let accounts = input.accounts.map { a -> String in
            var s = "{\"type\":\(quote(a.type)),\"reference\":\(quote(a.reference))"
            if let l = a.label { s += ",\"label\":\(quote(l))" }
            if a.isDefault { s += ",\"default\":true" }
            return s + "}"
        }.joined(separator: ",")
        var s = "{"
        if let f = input.existingFpid { s += "\"fpid\":\(quote(f))," }
        s += "\"customer_ref\":\(quote(input.customerRef)),\"idplus_verified\":\(input.idplusVerified)"
        s += ",\"device\":{\"platform\":\(quote(facts.platform)),\"model\":\(quote(String(facts.model.prefix(64))))"
        s += ",\"os_version\":\(quote(String(facts.osVersion.prefix(20)))),\"sdk_version\":\(quote(sdkVersion))"
        s += ",\"public_key\":{\"kty\":\"EC\",\"crv\":\"P-256\",\"x\":\(quote(ES256.x(pub))),\"y\":\(quote(ES256.y(pub))),\"kid\":\(quote(key.key.keyId))}"
        s += ",\"key_storage\":\(quote(key.keyStorage))"
        s += ",\"attestation\":{\"type\":\(quote(key.attestation.type)),\"token\":\(quote(key.attestation.token))}}"
        s += ",\"liveness_evidence\":\(quote(evidence.base64url))"
        s += ",\"consent\":{\"accepted_at\":\(quote(Time.format(consent.acceptedAt))),\"wording_version\":\(quote(consent.wordingVersion)),\"app_version\":\(quote(input.appVersion))}"
        s += ",\"accounts\":[\(accounts)]"
        s += ",\"limits\":{\"per_payment\":\(quote(limits.perPayment.amount)),\"per_day\":\(quote(limits.perDay.amount)),\"currency\":\(quote(limits.perPayment.currency))}}"
        return s
    }
}
