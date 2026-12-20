import FaceReaderAPI
@testable import FacePalCore
import Foundation
import MockFaceReader
import XCTest

let evidence = LivenessEvidence(checkId: "fc_0123456789abcdef", match: 0.97, liveness: 0.99, rppg: 0.91, deepfake: 0.02, cameraIntegrity: .real,
                                modelVersion: "facereader-0.1.0-mock", durationsMs: ["match": 60, "capture": 400])!
let facts = DeviceFacts(model: "iPhone15,2", osVersion: "17.5", rooted: false, platform: "ios")

func assertFollowsSchema(_ doc: [String: Any], _ schemaFile: String, file: StaticString = #filePath, line: UInt = #line) throws {
    let schema = json(try Data(contentsOf: contracts.appendingPathComponent(schemaFile)))
    let props = Set((schema["properties"] as! [String: Any]).keys)
    let required = Set(schema["required"] as! [String])
    XCTAssertTrue(Set(doc.keys).isSubset(of: props), "unknown fields \(Set(doc.keys).subtracting(props))", file: file, line: line)
    XCTAssertTrue(required.isSubset(of: Set(doc.keys)), "missing fields \(required.subtracting(doc.keys))", file: file, line: line)
}

final class ChallengeTests: XCTestCase {
    func testIN09TheEvidenceNamesTheSettingsVersionOnlyWhenTheSettingsGaveOne() throws {
        let with = EvidenceRecord.of(evidence, attestation: "passed", device: facts, sdkVersion: "1.0.0", settingsVersion: 4)
        try assertFollowsSchema(json(with.bytes), "liveness-evidence.schema.json")
        XCTAssertEqual(json(with.bytes)["settings_version"] as? Int, 4)
        XCTAssertNil(json(EvidenceRecord.of(evidence, attestation: "passed", device: facts, sdkVersion: "1.0.0").bytes)["settings_version"])
    }

    func testEvidenceAndChallengeFollowTheContracts() throws {
        let record = EvidenceRecord.of(evidence, attestation: "passed", device: facts, sdkVersion: "1.0.0")
        try assertFollowsSchema(json(record.bytes), "liveness-evidence.schema.json")
        XCTAssertTrue(String(decoding: record.bytes, as: UTF8.self).contains("\"scores\":{\"match\":0.97,"))
        XCTAssertTrue(String(decoding: record.bytes, as: UTF8.self).contains("\"durations_ms\":{\"capture\":400,\"match\":60}"))
        XCTAssertEqual(EvidenceRecord.score(1e-5), "0.00001")
        let request = try PayerRequest.parse(Data(Samples.payerRequest().utf8))
        let key = SoftwareKey()
        let text = try Challenge.payload(request: request, sourceAccountRef: "acct_tok_1", deviceId: Samples.deviceId, keyId: key.keyId, evidence: record,
                                         signedAt: Samples.now.addingTimeInterval(5.731), stepUp: false)
        let doc = json(text)
        try assertFollowsSchema(doc, "challenge.schema.json")
        XCTAssertEqual(doc["signed_at"] as? String, "2026-12-10T10:00:05Z")
        XCTAssertEqual(doc["liveness_evidence_sha256"] as? String, record.sha256)
        XCTAssertNil(doc["step_up"])
        // Field order is the schema's required order, as on Android.
        let schema = json(try Data(contentsOf: contracts.appendingPathComponent("challenge.schema.json")))
        let order = (schema["required"] as! [String]).map { "\"\($0)\":" }
        let positions = order.map { text.range(of: $0)!.lowerBound }
        XCTAssertEqual(positions, positions.sorted())
        XCTAssertThrowsError(try Challenge.payload(request: request, sourceAccountRef: "", deviceId: Samples.deviceId, keyId: "k", evidence: record, signedAt: Samples.now, stepUp: false))
    }
}

final class FakeKeys: KeyMaker {
    let key = SoftwareKey()
    var failure: KeyCreationFailed?
    func create() throws -> EnrolmentKey {
        if let failure { throw failure }
        return EnrolmentKey(key: key, keyStorage: "secure_enclave", attestation: Attestation(type: "app_attest", token: "tok")!)
    }
}

final class FakeBank: EnrolmentForwarder {
    var sent: [(String, String)] = []
    var problem: FacePalProblem?
    func forward(body: String, idempotencyKey: String) throws -> EnrolmentReceipt {
        if let problem { throw problem }
        sent.append((body, idempotencyKey))
        return try EnrolmentReceipt.parse(Data("{\"fpid\":\"fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H\",\"device\":{\"id\":\"\(Samples.deviceId)\"},\"status\":\"READY\"}".utf8))
    }
}

final class SetupTests: XCTestCase {
    let ils = { (a: String) in Money(amount: a, currency: "ILS")! }
    lazy var account = AccountLink(type: "account_token", reference: "acct_tok_1", label: "Current", isDefault: true)!
    lazy var input = SetupInput(customerRef: "cust-1", idplusVerified: true, accounts: [account], bankCaps: Limits(perPayment: ils("500.00"), perDay: ils("2000.00"))!, appVersion: "4.2")!
    let reader = MockFaceReader()
    let keys = FakeKeys()
    let bank = FakeBank()
    let device = DeviceCheck(facts: facts, emulator: false, attestationAvailable: true)

    func run(consent: Consent? = Consent(acceptedAt: Samples.now, wordingVersion: "facepal-consent-2026-12"), limits: Limits? = nil,
             device: DeviceCheck? = nil, policy: DevicePolicy = .strict, input: SetupInput? = nil) -> SetupOutcome {
        Setup(reader: reader, keys: keys, forwarder: bank, policy: policy, sdkVersion: "1.0.0", newIdempotencyKey: { "idem-1" })
            .run(input ?? self.input, consent: consent, limits: limits ?? Limits(perPayment: ils("200.00"), perDay: ils("1000.00"))!, device: device ?? self.device, host: Host())
    }

    func testSetupEnrolsThroughTheBankWithOnlyContractFields() throws {
        XCTAssertEqual(run(), .ready(EnrolmentReceipt(fpid: "fp_01JF8Z6X0Y3V5T7R9P1N3M5K7H", deviceId: Samples.deviceId), defaultAccount: account))
        let body = bank.sent[0].0
        let o = json(body)
        let device = o["device"] as! [String: Any]
        XCTAssertEqual(device["key_storage"] as? String, "secure_enclave")
        XCTAssertEqual((device["public_key"] as! [String: Any])["kid"] as? String, keys.key.keyId)
        XCTAssertNil((device["public_key"] as! [String: Any])["d"])
        for word in ["image", "template", "photo", "embedding"] { XCTAssertFalse(body.contains(word), word) }
        let spec = try String(contentsOf: contracts.appendingPathComponent("openapi/payment-v1.yaml"), encoding: .utf8)
        let block = spec.components(separatedBy: "    CreateEnrolment:")[1].components(separatedBy: "\n    Enrolment:")[0]
        for k in o.keys { XCTAssertTrue(block.contains("        \(k):"), "createEnrolment has no field \(k)") }
    }

    func testEachPhoneSideCheckStopsBeforeAnythingIsSent() {
        XCTAssertEqual(run(consent: nil), .stopped("CONSENT_REQUIRED"))
        XCTAssertEqual(run(limits: Limits(perPayment: ils("600.00"), perDay: ils("1000.00"))), .stopped("LIMITS_ABOVE_BANK_CAPS"))
        XCTAssertEqual(run(device: DeviceCheck(facts: DeviceFacts(model: "x", osVersion: "1", rooted: true, platform: "ios"), emulator: false, attestationAvailable: true)), .stopped("DEVICE_ROOTED"))
        XCTAssertEqual(run(device: DeviceCheck(facts: facts, emulator: true, attestationAvailable: true)), .stopped("DEVICE_EMULATOR"))
        XCTAssertEqual(run(device: DeviceCheck(facts: facts, emulator: false, attestationAvailable: false)), .stopped("ATTESTATION_UNAVAILABLE"))
        reader.script = .notLive
        XCTAssertEqual(run(), .stopped("FACE_SCAN_FAILED"))
        reader.script = .cancel
        XCTAssertEqual(run(), .cancelled)
        XCTAssertTrue(bank.sent.isEmpty)
    }

    func testAKeyNotInHardwareOrARefusedEnrolmentErasesTheTemplate() {
        keys.failure = KeyCreationFailed(code: "KEY_NOT_IN_HARDWARE")
        XCTAssertEqual(run(), .stopped("KEY_NOT_IN_HARDWARE"))
        XCTAssertFalse(reader.hasTemplate())
        keys.failure = nil
        bank.problem = FacePalProblem(status: 422, code: "ATTESTATION_FAILED")
        XCTAssertEqual(run(), .stopped("ATTESTATION_FAILED"))
        XCTAssertFalse(reader.hasTemplate())
    }

    func testCardNumbersAndBadLimitsAreRefused() {
        XCTAssertTrue(AccountLink.looksLikeCardNumber("4111 1111 1111 1111"))
        XCTAssertFalse(AccountLink.looksLikeCardNumber("+970599000001"))
        XCTAssertNil(AccountLink(type: "account_token", reference: "4111111111111111", label: nil, isDefault: false))
        XCTAssertEqual(Limits.parse(perPayment: "200", perDay: "1000.5", currency: "ILS")?.perDay.amount, "1000.50")
        XCTAssertNil(Limits.parse(perPayment: "200.001", perDay: "1000", currency: "ILS"))
        XCTAssertNil(Limits.parse(perPayment: "300", perDay: "200", currency: "ILS"))
    }

    func testMessagesMatchTheAndroidCoreAndHaveWordsInBothLanguages() throws {
        let strings = json(try Data(contentsOf: contracts.appendingPathComponent("../sdk/strings/facepal-strings.json").standardized))
        for k in Messages.all {
            let entry = strings[k] as? [String: String]
            XCTAssertFalse((entry?["en"] ?? "").isEmpty, k)
            XCTAssertFalse((entry?["ar"] ?? "").isEmpty, k)
        }
        XCTAssertEqual(Messages.forCode("RISK_VELOCITY"), "facepal_error_declined_by_bank")
        XCTAssertEqual(Messages.forCode("FACEPAL_BLOCKED"), "facepal_error_blocked")
        XCTAssertEqual(Messages.forCode("REENROLMENT_REQUIRED"), "facepal_error_reenrol")
        XCTAssertEqual(Messages.forFallback("OFFLINE"), "facepal_fallback_offline")
    }
}

/// FacePal over a fake transport: what the server answers, and what the phone sent.
final class FakeFacePal: Transport {
    var payerRequest = Samples.payerRequest()
    var settings = Samples.settings()
    var approval: () throws -> HTTPResponse = { HTTPResponse(status: 202, body: Data("{\"id\":\"pay_1\",\"status\":\"AUTHORISED\"}".utf8)) }
    var sent: [HTTPRequest] = []
    var reachable = true

    func send(_ r: HTTPRequest) throws -> HTTPResponse {
        guard reachable else { throw NetworkError() }
        sent.append(r)
        switch r.url.path {
        case "/.well-known/jwks.json": return HTTPResponse(status: 200, body: Data(FacePalKeys.jwks.utf8))
        case "/v1/sdk-settings/sbka": return HTTPResponse(status: 200, body: Data("{\"settings_jws\":\"\(settings)\"}".utf8))
        case "/v1/payment-requests/\(Samples.requestId)": return HTTPResponse(status: 200, body: Data(payerRequest.utf8))
        case "/v1/payment-requests/\(Samples.requestId)/approval": return try approval()
        default: return HTTPResponse(status: 404, body: Data("{\"code\":\"NOT_FOUND\"}".utf8))
        }
    }

    var posts: [HTTPRequest] { sent.filter { $0.method == "POST" } }
}

final class ScriptedUI: ApprovalUI {
    var account: AccountLink?
    var keepTrying = true
    var retries: [FailureReason] = []
    var shown: PaymentSummary?
    init(account: AccountLink?) { self.account = account }
    func confirm(_ summary: PaymentSummary, accounts: [AccountLink]) -> AccountLink? {
        shown = summary
        return account
    }
    func retry(_ reason: FailureReason, attemptsLeft: Int) -> Bool {
        retries.append(reason)
        return keepTrying
    }
}

final class ApproverTests: XCTestCase {
    let server = FakeFacePal()
    let reader = MockFaceReader(flag: MockFaceReader.InMemoryFlag(present: true))
    let key = SoftwareKey()
    let account = AccountLink(type: "account_token", reference: "acct_tok_1", label: "Current", isDefault: true)!
    lazy var ui = ScriptedUI(account: account)

    func session() throws -> FacePalSession {
        let env = try FacePalEnvironment.custom(apiBase: "https://api.facepal.test", linkHost: Samples.linkHost)
        let s = FacePalSession(env: env, tenantId: "sbka", api: FacePalAPI(env: env, transport: server), store: MemoryStore(), sdkVersion: "1.0.0",
                               deviceFacts: facts, now: { Samples.nowSeconds })
        s.deviceId = Samples.deviceId
        s.accounts = [account]
        s.refreshSettings()
        return s
    }

    func approve(_ start: ApprovalStart = .link(Samples.link()), key: DeviceKey? = nil, session s: FacePalSession? = nil) throws -> FacePalResult {
        Approver(session: try s ?? session(), reader: reader, key: key ?? self.key, newIdempotencyKey: { "idem-approval-1" }, clock: { Samples.now }, pause: { _ in })
            .approve(start, ui: ui, host: Host())
    }

    func testALookApprovesWithTheDeviceKey() throws {
        guard case .approved(_, let pid, _, _) = try approve() else { return XCTFail("not approved") }
        XCTAssertEqual(pid, "pay_1")
        XCTAssertEqual(ui.shown?.merchantName, "Café Yafa")
        let post = server.posts[0]
        XCTAssertEqual(post.headers["Idempotency-Key"], "idem-approval-1")
        let proof = try JWS.parse(post.headers["X-FacePal-App-Attestation"]!, type: DeviceProofs.type)
        XCTAssertTrue(proof.isSigned(by: key.publicKey))
        let body = json(post.body!)
        let approval = try JWS.parse(body["approval_jws"] as! String, type: Challenge.type)
        XCTAssertTrue(approval.isSigned(by: key.publicKey))
        XCTAssertEqual(approval.payload.str("source_account_ref"), "acct_tok_1")
        XCTAssertEqual(B64.url(digestSHA256(B64.decodeURL(body["liveness_evidence"] as! String)!)), approval.payload.str("liveness_evidence_sha256"))
    }

    func testIN09TheApprovalsEvidenceTellsFacePalWhichRolloutVersionThePhoneHolds() throws {
        server.settings = Samples.settings(Samples.settingsClaims(rolloutVersion: "7"))
        guard case .approved = try approve() else { return XCTFail("not approved") }
        let body = json(server.posts[0].body!)
        let evidence = json(B64.decodeURL(body["liveness_evidence"] as! String)!)
        XCTAssertEqual(evidence["settings_version"] as? Int, 7)
    }

    func testMismatchForgeryAndStaleRequestsAreNeverSigned() throws {
        server.payerRequest = Samples.payerRequest(amount: "870.00")
        XCTAssertEqual(try approve(), .declined("REQUEST_MISMATCH"))
        XCTAssertNil(ui.shown)
        server.payerRequest = Samples.payerRequest()
        let forged = "https://\(Samples.linkHost)/r/\(Samples.requestId)?sig=" + FacePalKeys.sign(LinkVerifier.type, Samples.linkClaims(), key: SoftwareKey())
        XCTAssertEqual(try approve(.link(forged)), .declined("LINK_SIGNATURE_INVALID"))
        server.payerRequest = Samples.payerRequest(status: "AUTHORISED")
        XCTAssertEqual(try approve(), .declined("REQUEST_NOT_PENDING"))
        server.payerRequest = Samples.payerRequest(expires: Samples.now)
        XCTAssertEqual(try approve(.requestId(Samples.requestId)), .declined("REQUEST_EXPIRED"))
        XCTAssertTrue(server.posts.isEmpty)
    }

    func testFailedFaceChecksFallBackAndThresholdsAreTheBanks() throws {
        reader.script = .noMatch
        XCTAssertEqual(try approve(), .fallback("FACE_CHECK_FAILED", requestId: Samples.requestId))
        XCTAssertEqual(ui.retries, [.noMatch, .noMatch])
        reader.script = .pass
        server.settings = Samples.settings(Samples.settingsClaims(minRppg: "0.95"))
        ui.keepTrying = false
        XCTAssertEqual(try approve(), .cancelled)
        reader.script = .virtualCamera
        server.settings = Samples.settings()
        XCTAssertEqual(try approve(), .fallback("FACE_CHECK_UNAVAILABLE", requestId: Samples.requestId))
        XCTAssertTrue(server.posts.isEmpty)
    }

    func testKillSwitchNotEnrolledAndRevokedDevice() throws {
        server.settings = Samples.settings(Samples.settingsClaims(enabled: false))
        XCTAssertEqual(try approve(), .fallback("SWITCHED_OFF", requestId: nil))
        server.settings = Samples.settings()
        let s = try session()
        s.forget()
        XCTAssertEqual(try approve(.requestId(Samples.requestId), session: s), .fallback("NOT_ENROLLED", requestId: Samples.requestId))
        server.approval = { HTTPResponse(status: 403, body: Data("{\"code\":\"DEVICE_REVOKED\"}".utf8)) }
        XCTAssertEqual(try approve(), .declined("DEVICE_REVOKED"))
    }

    func testALostAnswerIsRetriedWithTheSameKeyThenPending() throws {
        var calls = 0
        server.approval = {
            calls += 1
            if calls < 3 { throw NetworkError() }
            return HTTPResponse(status: 202, body: Data("{\"id\":\"pay_1\",\"status\":\"AUTHORISED\"}".utf8))
        }
        guard case .approved = try approve() else { return XCTFail("not approved") }
        server.approval = { throw NetworkError() }
        XCTAssertEqual(try approve(), .pending(Samples.requestId))
    }

    func testAReplayedOlderSettingsCopyCannotSwitchFacePalBackOn() throws {
        let s = try session()
        server.settings = Samples.settings(Samples.settingsClaims(iat: Samples.nowSeconds + 5, enabled: false))
        XCTAssertEqual(s.refreshSettings()?.enabled, false)
        server.settings = Samples.settings(Samples.settingsClaims(enabled: true))
        XCTAssertEqual(s.refreshSettings()?.enabled, false)
    }
}
