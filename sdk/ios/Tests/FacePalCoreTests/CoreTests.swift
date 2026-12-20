import Crypto
import FaceReaderAPI
@testable import FacePalCore
import Foundation
import XCTest

final class CryptoTests: XCTestCase {
    func testJWSSignedByTheDeviceVerifiesAndCarriesItsThumbprint() throws {
        let key = SoftwareKey()
        let jws = try JWS.parse(try JWS.sign(type: Challenge.type, payload: "{\"a\":1}", key: key), type: Challenge.type)
        XCTAssertTrue(jws.isSigned(by: key.publicKey))
        XCTAssertFalse(jws.isSigned(by: SoftwareKey().publicKey))
        XCTAssertEqual(jws.kid, key.keyId)
        XCTAssertEqual(key.keyId.count, 43)
    }

    func testStrictJWSParsing() throws {
        let good = try JWS.sign(type: "facepal-link+jws", payload: "{}", key: SoftwareKey())
        let parts = good.split(separator: ".").map(String.init)
        func header(_ h: String) -> String { B64.url(h) + ".\(parts[1]).\(parts[2])" }
        XCTAssertThrowsError(try JWS.parse(good, type: "facepal-settings+jws"))
        XCTAssertThrowsError(try JWS.parse(header("{\"alg\":\"none\",\"typ\":\"facepal-link+jws\"}"), type: "facepal-link+jws"))
        XCTAssertThrowsError(try JWS.parse(header("{\"alg\":\"ES256\",\"typ\":\"facepal-link+jws\",\"crit\":[\"x\"]}"), type: "facepal-link+jws"))
        XCTAssertThrowsError(try JWS.parse("\(parts[0]).\(parts[1]).\(B64.url(Data(count: 70)))", type: "facepal-link+jws"))
        XCTAssertThrowsError(try JWS.parse("\(parts[0]).\(parts[1])", type: "facepal-link+jws"))
        XCTAssertThrowsError(try JWS.parse(good + "=", type: "facepal-link+jws"))
        let withD = "{\"keys\":[{\"kty\":\"EC\",\"crv\":\"P-256\",\"kid\":\"k\",\"x\":\"\(ES256.x(FacePalKeys.link.publicKey))\",\"y\":\"\(ES256.y(FacePalKeys.link.publicKey))\",\"d\":\"AA\"}]}"
        XCTAssertThrowsError(try JWKS.parse(Data(withD.utf8)))
        XCTAssertEqual(try JWKS.parse(Data(FacePalKeys.jwks.utf8)).ids, [FacePalKeys.kid])
    }

    func testDeviceProofsAreBoundToBankMethodAndPath() throws {
        let key = SoftwareKey()
        let proofs = DeviceProofs(key: key, tenantId: "sbka", clock: { Samples.now })
        let a = try JWS.parse(try proofs.forRequest(method: "GET", path: "/v1/payment-requests/\(Samples.requestId)"), type: DeviceProofs.type)
        let b = try JWS.parse(try proofs.forRequest(method: "GET", path: "/v1/payment-requests/\(Samples.requestId)"), type: DeviceProofs.type)
        XCTAssertTrue(a.isSigned(by: key.publicKey))
        XCTAssertEqual(a.payload.str("htm"), "GET")
        XCTAssertEqual(a.payload.str("tenant_id"), "sbka")
        XCTAssertEqual(a.payload.int("iat"), Samples.nowSeconds)
        XCTAssertNotEqual(a.payload.str("jti"), b.payload.str("jti"))
    }

    func testTheAttestationBindingMatchesTheSharedVectors() throws {
        let v = json(try Data(contentsOf: contracts.appendingPathComponent("examples/attestation-binding.vectors.json")))
        let kid = v["key_id"] as! String
        let challenge = B64.decodeURL(v["key_attestation_challenge_base64url"] as! String)!
        XCTAssertEqual(AttestationTokens.iosClientDataHash(keyId: kid), B64.decodeURL(v["app_attest_client_data_hash_base64url"] as! String))
        XCTAssertEqual(AttestationTokens.androidNonce(keyId: kid, challenge: challenge), v["play_integrity_nonce"] as? String)
    }

    func testRolloutBucketsMatchTheSharedVectors() throws {
        let v = json(try Data(contentsOf: contracts.appendingPathComponent("examples/sdk-rollout.vectors.json")))
        let list = v["vectors"] as! [[String: Any]]
        XCTAssertEqual(list.count, 2)
        for o in list {
            XCTAssertEqual(Availability.bucket(tenantId: o["tenant_id"] as! String, installId: o["install_id"] as! String), o["bucket"] as? Int)
        }
    }

    func testAppAttestTokenCarriesKeyIdAndObject() {
        let token = AttestationTokens.appAttest(appAttestKeyId: Data([1, 2]), attestationObject: Data([3]))
        let o = json(B64.decodeURL(token)!)
        XCTAssertEqual(o["key_id"] as? String, "AQI=")
        XCTAssertEqual(o["attestation"] as? String, "Aw==")
        XCTAssertNil(Attestation(type: "safetynet", token: "t"))
    }
}

final class LinkTests: XCTestCase {
    let verifier = LinkVerifier(linkHost: Samples.linkHost, keys: FacePalKeys.source, now: { Samples.nowSeconds })

    func refused(_ link: String) -> String? {
        do { _ = try verifier.verify(link); return nil } catch let e as LinkRefused { return e.code } catch { return "\(error)" }
    }

    func testASignedLinkOpensThePayment() throws {
        let v = try verifier.verify(Samples.link())
        XCTAssertEqual(v.requestId, Samples.requestId)
        XCTAssertEqual(v.money, Money(amount: "87.50", currency: "ILS"))
    }

    func testForgeriesAreRefused() {
        let sig = Samples.link().components(separatedBy: "?")[1]
        XCTAssertEqual(refused("https://pay.facepal.test.evil.example/r/\(Samples.requestId)?\(sig)"), "LINK_NOT_FACEPAL")
        XCTAssertEqual(refused("http://\(Samples.linkHost)/r/\(Samples.requestId)?\(sig)"), "LINK_NOT_FACEPAL")
        XCTAssertEqual(refused("https://\(Samples.linkHost):8443/r/\(Samples.requestId)?\(sig)"), "LINK_NOT_FACEPAL")
        XCTAssertEqual(refused("https://x@\(Samples.linkHost)/r/\(Samples.requestId)?\(sig)"), "LINK_NOT_FACEPAL")
        let other = "rq_01JF8Z6X0Y3V5T7R9P1N3M5K7X"
        let otherSig = Samples.link(Samples.linkClaims(id: other), id: other).components(separatedBy: "?")[1]
        XCTAssertEqual(refused("https://\(Samples.linkHost)/r/\(Samples.requestId)?\(otherSig)"), "LINK_SIGNATURE_INVALID")
        let rogue = FacePalKeys.sign(LinkVerifier.type, Samples.linkClaims(), key: SoftwareKey())
        XCTAssertEqual(refused("https://\(Samples.linkHost)/r/\(Samples.requestId)?sig=\(rogue)"), "LINK_SIGNATURE_INVALID")
        XCTAssertEqual(refused(Samples.link(Samples.linkClaims(exp: Samples.nowSeconds))), "REQUEST_EXPIRED")
        XCTAssertEqual(refused(Samples.link(Samples.linkClaims(amount: "87.5"))), "LINK_MALFORMED")
        XCTAssertEqual(refused(Samples.link() + "&amount=1.00"), "LINK_MALFORMED")
        XCTAssertEqual(refused("https://\(Samples.linkHost)/r/\(Samples.requestId)"), "LINK_MALFORMED")
    }

    func testMoneyIsADecimalString() {
        XCTAssertNil(Money(amount: "87.5", currency: "ILS"))
        XCTAssertNil(Money(amount: "1e3", currency: "ILS"))
        XCTAssertNil(Money(amount: "87.50", currency: "ils"))
        XCTAssertTrue(Money(amount: "1234.50", currency: "ILS")!.display(locale: Locale(identifier: "en_US")).contains("1,234.50"))
    }

    func testARequestMustMatchItsLink() throws {
        let link = try verifier.verify(Samples.link())
        XCTAssertTrue(try PayerRequest.parse(Data(Samples.payerRequest().utf8)).matches(link))
        XCTAssertFalse(try PayerRequest.parse(Data(Samples.payerRequest(amount: "8.75").utf8)).matches(link))
        XCTAssertTrue(try PayerRequest.parse(Data(Samples.payerRequest(stepUp: true).utf8)).stepUpRequired)
        XCTAssertThrowsError(try PayerRequest.parse(Data(Samples.payerRequest().replacingOccurrences(of: Samples.nonce, with: "short").utf8)))
    }
}

final class SettingsTests: XCTestCase {
    let now = Samples.nowSeconds

    func verify(_ jws: String, held: SdkSettings? = nil) throws -> SdkSettings {
        try SdkSettings.verify(jws, tenantId: "sbka", keys: FacePalKeys.source, now: now, held: held)
    }

    func testTheContractExampleVerifiesOnceSigned() throws {
        let example = try String(contentsOf: contracts.appendingPathComponent("examples/sdk-settings.valid.json"), encoding: .utf8)
            .replacingOccurrences(of: "1765360800", with: "\(now)").replacingOccurrences(of: "1765447200", with: "\(now + 86400)")
        let s = try verify(FacePalKeys.sign(SdkSettings.type, example))
        XCTAssertEqual(s.thresholds.minMatch, Decimal(string: "0.90"))
        XCTAssertEqual(s.devicePolicy, .strict)
    }

    func testRefusals() throws {
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(tenant: "sbkb"))))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(exp: now))))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(iat: now + 3600))))
        XCTAssertThrowsError(try verify(FacePalKeys.sign(SdkSettings.type, Samples.settingsClaims(), key: SoftwareKey())))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(minMatch: "1.5"))))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(minMatch: "1e-1"))))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(rollout: 101))))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(min: "1.0"))))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(fallback: "pin"))))
        let held = try verify(Samples.settings(Samples.settingsClaims(iat: now - 10)))
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(iat: now - 3600)), held: held))
        // A number where a bool belongs is not a kill switch.
        XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims().replacingOccurrences(of: "\"enabled\":true", with: "\"enabled\":1"))))
    }

    func testRemoteSettingsTightenNeverLoosen() throws {
        let loose = try verify(Samples.settings(Samples.settingsClaims(minMatch: "0.10", policy: "{\"block_rooted\":false,\"require_attestation\":false,\"block_emulators\":false}")))
        guard case .available(let t, let p, _) = Availability.of(loose, now: now, sdkVersion: "1.0.0", installId: "i", floors: FacePalEnvironment.productionFloors) else {
            return XCTFail("should be available")
        }
        XCTAssertEqual(t.minMatch, Decimal(string: "0.85"))
        XCTAssertEqual(t.maxDeepfake, Decimal(string: "0.10"))
        XCTAssertEqual(p, .strict)
        XCTAssertTrue(Thresholds.builtIn.passes(match: 0.85, liveness: 0.85, rppg: 0.5, deepfake: 0.2))
        XCTAssertFalse(Thresholds.builtIn.passes(match: 0.8499999, liveness: 0.99, rppg: 0.9, deepfake: 0))
    }

    func testKillSwitchVersionRolloutAndMissingSettings() throws {
        func of(_ claims: String, _ version: String = "1.0.0") throws -> Availability {
            Availability.of(try verify(Samples.settings(claims)), now: now, sdkVersion: version, installId: "i", floors: FacePalEnvironment.productionFloors)
        }
        XCTAssertEqual(try of(Samples.settingsClaims(enabled: false)), .unavailable(.switchedOff, .bankConfirmation))
        XCTAssertEqual(try of(Samples.settingsClaims(min: "1.2.0"), "1.1.9"), .unavailable(.sdkTooOld, .bankConfirmation))
        XCTAssertEqual(try of(Samples.settingsClaims(rollout: 0)), .unavailable(.notInRollout, .bankConfirmation))
        XCTAssertEqual(try of(Samples.settingsClaims(enabled: false, fallback: "none")), .unavailable(.switchedOff, .none))
        XCTAssertEqual(Availability.of(nil, now: now, sdkVersion: "1.0.0", installId: "i", floors: FacePalEnvironment.productionFloors), .unavailable(.noSettings, .bankConfirmation))
        XCTAssertEqual(SemVer.compare("1.10.0", "1.9.0"), 1)
    }

    func testCohortsAreReadAndSettingsWithoutThemNameNone() throws {
        XCTAssertEqual(try verify(Samples.settings(Samples.settingsClaims(cohorts: "[\"staff\"]"))).cohorts, ["staff"])
        XCTAssertEqual(try verify(Samples.settings(Samples.settingsClaims())).cohorts, [])
    }

    // IN-09 (ADR-0062): the settings say which rollout change they carry; an older server says none.
    func testIN09TheRolloutVersionIsReadAndSettingsFromAnOlderServerCarryNone() throws {
        XCTAssertEqual(try verify(Samples.settings(Samples.settingsClaims(rolloutVersion: "4"))).rolloutVersion, 4)
        XCTAssertEqual(try verify(Samples.settings(Samples.settingsClaims(rolloutVersion: "0"))).rolloutVersion, 0)
        XCTAssertNil(try verify(Samples.settings(Samples.settingsClaims())).rolloutVersion)
        let a = Availability.of(try verify(Samples.settings(Samples.settingsClaims(rolloutVersion: "4"))), now: now, sdkVersion: "1.0.0",
                                installId: "i", floors: FacePalEnvironment.productionFloors)
        guard case .available(_, _, let v) = a else { return XCTFail("not available") }
        XCTAssertEqual(v, 4)
        for bad in ["-1", "\"3\"", "1.5", "true"] {
            XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(rolloutVersion: bad))), bad)
        }
    }

    func testCohortsThatAreNotAListOfNamesAreRefused() {
        let nine = "[" + (1...9).map { "\"c\($0)a\"" }.joined(separator: ",") + "]"
        for bad in ["\"staff\"", "[\"Staff Members\"]", "[1]", "[\"staff\",\"staff\"]", nine] {
            XCTAssertThrowsError(try verify(Samples.settings(Samples.settingsClaims(cohorts: bad))), bad)
        }
    }

    func testACohortLetsTheInstallationInAtRolloutZeroAndTheKillSwitchStillWins() throws {
        func of(_ claims: String, _ cohort: String?) throws -> Availability {
            Availability.of(try verify(Samples.settings(claims)), now: now, sdkVersion: "1.0.0", installId: "install-1",
                            floors: FacePalEnvironment.productionFloors, cohort: cohort)
        }
        let staffOnly = Samples.settingsClaims(rollout: 0, cohorts: "[\"staff\"]")
        guard case .available = try of(staffOnly, "staff") else { return XCTFail("staff should be in") }
        XCTAssertEqual(try of(staffOnly, nil), .unavailable(.notInRollout, .bankConfirmation))
        XCTAssertEqual(try of(staffOnly, "friends"), .unavailable(.notInRollout, .bankConfirmation))
        XCTAssertEqual(try of(Samples.settingsClaims(enabled: false, rollout: 0, cohorts: "[\"staff\"]"), "staff"),
                       .unavailable(.switchedOff, .bankConfirmation))
    }

    func testCohortAvailabilityMatchesTheSharedCases() throws {
        let v = json(try Data(contentsOf: contracts.appendingPathComponent("examples/sdk-rollout.vectors.json")))
        let cases = v["cohort_cases"] as! [[String: Any]]
        XCTAssertEqual(cases.count, 8)
        for o in cases {
            let tenant = o["tenant_id"] as! String
            let names = (o["cohorts"] as! [String]).map { "\"\($0)\"" }.joined(separator: ",")
            let claims = Samples.settingsClaims(tenant: tenant, enabled: o["enabled"] as! Bool, rollout: o["rollout_percent"] as! Int,
                                                cohorts: "[\(names)]")
            let s = try SdkSettings.verify(Samples.settings(claims), tenantId: tenant, keys: FacePalKeys.source, now: now, held: nil)
            let a = Availability.of(s, now: now, sdkVersion: "1.0.0", installId: o["install_id"] as! String,
                                    floors: FacePalEnvironment.productionFloors, cohort: o["host_cohort"] as? String)
            if case .available = a { XCTAssertTrue(o["available"] as! Bool, "\(o)") } else { XCTAssertFalse(o["available"] as! Bool, "\(o)") }
        }
    }

    func testTheAppMayNameOnlyACohortThatLooksLikeOne() {
        XCTAssertTrue(Cohort.isValid("staff"))
        XCTAssertFalse(Cohort.isValid("Staff"))
    }

    func testPublishedEnvironmentsNeedPins() {
        XCTAssertThrowsError(try FacePalEnvironment.production())
        XCTAssertThrowsError(try FacePalEnvironment.sandbox())
        XCTAssertThrowsError(try FacePalEnvironment.custom(apiBase: "http://api.test", linkHost: "pay.test"))
    }
}
