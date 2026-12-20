import FaceReaderAPI
import Foundation

/// What the bank's app gets back from FacePal.approve.
public enum FacePalResult: Equatable {
    case approved(requestId: String, paymentId: String, status: String, approvalJws: String)
    case declined(String)
    /// FacePal cannot run for this payment: show the bank's standard confirmation.
    case fallback(String, requestId: String?)
    /// The answer was lost; the approval may or may not have arrived. Follow the payment.
    case pending(String)
    case cancelled
}

public struct PaymentSummary: Equatable {
    public let requestId: String
    public let merchantName: String
    public let merchantCity: String?
    public let money: Money
    public let orderReference: String?
}

/// The screens: blocking calls made off the main thread.
public protocol ApprovalUI: AnyObject {
    /// The account to pay from, or nil if the customer cancels.
    func confirm(_ summary: PaymentSummary, accounts: [AccountLink]) -> AccountLink?
    /// A face check failed; true to try again.
    func retry(_ reason: FailureReason, attemptsLeft: Int) -> Bool
}

public enum ApprovalStart: Equatable {
    case link(String)
    case requestId(String)
}

/// One approval, start to end (the Swift twin of the Android Approver). The device key signs only
/// after the link checked out, the request matched it, the customer confirmed, and the face check
/// passed the bank's thresholds.
public final class Approver {
    public static let maxAttempts = 3
    static let submitTries = 3

    let session: FacePalSession
    let reader: FaceReader
    let key: DeviceKey?
    let newIdempotencyKey: () -> String
    let clock: () -> Date
    let pause: (TimeInterval) -> Void

    public init(session: FacePalSession, reader: FaceReader, key: DeviceKey?, newIdempotencyKey: @escaping () -> String,
                clock: @escaping () -> Date, pause: @escaping (TimeInterval) -> Void = { Thread.sleep(forTimeInterval: $0) }) {
        self.session = session
        self.reader = reader
        self.key = key
        self.newIdempotencyKey = newIdempotencyKey
        self.clock = clock
        self.pause = pause
    }

    public func approve(_ start: ApprovalStart, ui: ApprovalUI, host: CaptureHost) -> FacePalResult {
        var startId: String?
        if case .requestId(let id) = start { startId = id }
        let thresholds: Thresholds
        let settingsVersion: Int?
        switch session.availability() {
        case .available(let t, _, let v): thresholds = t; settingsVersion = v
        case .unavailable(let reason, let fb):
            return fb == .bankConfirmation ? .fallback(reason.rawValue, requestId: startId) : .declined("FACEPAL_UNAVAILABLE")
        }
        guard let key, let deviceId = session.deviceId else { return .fallback("NOT_ENROLLED", requestId: startId) }
        let proofs = DeviceProofs(key: key, tenantId: session.tenantId, clock: clock)

        var link: VerifiedLink?
        if case .link(let url) = start {
            do { link = try session.links().verify(url) } catch let e as LinkRefused { return .declined(e.code) } catch { return .declined("LINK_MALFORMED") }
        }
        guard let requestId = link?.requestId ?? startId else { return .declined("LINK_MALFORMED") }
        let request: PayerRequest
        do { request = try session.api.paymentRequest(id: requestId, proofs: proofs) } catch let p as FacePalProblem {
            return .declined(p.status == 410 ? "REQUEST_EXPIRED" : p.code)
        } catch is NetworkError {
            return .fallback("OFFLINE", requestId: requestId)
        } catch {
            return .declined("REQUEST_MISMATCH")
        }
        if let link, !request.matches(link) { return .declined("REQUEST_MISMATCH") }
        guard request.id == requestId else { return .declined("REQUEST_MISMATCH") }
        guard request.status == "CREATED" else { return .declined("REQUEST_NOT_PENDING") }
        guard clock() < request.expiresAt else { return .declined("REQUEST_EXPIRED") }

        let accounts = session.accounts
        guard !accounts.isEmpty else { return .fallback("NOT_ENROLLED", requestId: requestId) }
        let summary = PaymentSummary(requestId: request.id, merchantName: request.merchantName, merchantCity: request.merchantCity,
                                     money: request.money, orderReference: request.orderReference)
        guard let account = ui.confirm(summary, accounts: accounts) else { return .cancelled }
        guard accounts.contains(account) else { return .declined("ACCOUNT_UNKNOWN") }

        var attemptsLeft = Approver.maxAttempts
        var evidence: LivenessEvidence?
        while evidence == nil {
            attemptsLeft -= 1
            let reason: FailureReason
            switch reader.verify(host: host, stepUp: request.stepUpRequired) {
            case .passed(let e):
                if thresholds.passes(match: e.match, liveness: e.liveness, rppg: e.rppg, deepfake: e.deepfake) {
                    evidence = e
                    continue
                }
                reason = .noMatch
            case .failed(let r, _): reason = r
            case .unavailable: return .fallback("FACE_CHECK_UNAVAILABLE", requestId: requestId)
            case .cancelled: return .cancelled
            }
            if attemptsLeft == 0 { return .fallback("FACE_CHECK_FAILED", requestId: requestId) }
            if !ui.retry(reason, attemptsLeft: attemptsLeft) { return .cancelled }
            if clock() >= request.expiresAt { return .declined("REQUEST_EXPIRED") }
        }

        let record = EvidenceRecord.of(evidence!, attestation: "passed", device: session.deviceFacts, sdkVersion: session.sdkVersion,
                                       settingsVersion: settingsVersion)
        let approval: String
        do {
            let payload = try Challenge.payload(request: request, sourceAccountRef: account.reference, deviceId: deviceId, keyId: key.keyId,
                                                evidence: record, signedAt: clock(), stepUp: request.stepUpRequired)
            approval = try JWS.sign(type: Challenge.type, payload: payload, key: key)
        } catch {
            return .declined("SIGNATURE_INVALID")
        }
        let idem = newIdempotencyKey()
        for attempt in 0..<Approver.submitTries {
            do {
                let accepted = try session.api.submitApproval(id: requestId, approvalJws: approval, evidence: record, idempotencyKey: idem, proofs: proofs)
                return .approved(requestId: requestId, paymentId: accepted.paymentId, status: accepted.status, approvalJws: approval)
            } catch let p as FacePalProblem {
                return .declined(p.code)
            } catch {
                if attempt == Approver.submitTries - 1 { return .pending(requestId) }
                pause(0.3 * Double(attempt + 1))
            }
        }
        return .pending(requestId)
    }
}
