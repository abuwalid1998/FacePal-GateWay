// The FacePal iOS SDK's public API (stage P): `FacePal(config)`, `enrol`, `approve`. The iOS
// layer builds only for iOS; every rule it relies on is in FacePalCore, tested on any platform.
#if os(iOS)
import FaceReaderAPI
@_exported import FacePalCore
import Foundation
import UIKit

/// How the new device key is proven to the FPID vault (ADR-0020).
public enum AttestationMode: Equatable {
    /// App Attest over the device key's thumbprint; Secure Enclave keys only.
    case appAttest
    /// Sandbox environments and synthetic banks only; the simulator's software keys are then allowed.
    case sandbox
}

public struct FacePalConfig {
    public let tenantId: String
    public let environment: FacePalEnvironment
    public let enrolmentForwarder: EnrolmentForwarder
    public let attestation: AttestationMode
    public let faceReader: FaceReader
    /// `ar`, `en`, or nil to follow the phone.
    public let language: String?
    /// Where results of payments opened from Universal Links go.
    public let onLinkResult: (FacePalResult) -> Void
    /// For a test or local stack; published environments use the pinned transport.
    public let transport: Transport?

    public init(tenantId: String, environment: FacePalEnvironment, enrolmentForwarder: EnrolmentForwarder, attestation: AttestationMode,
                faceReader: FaceReader, language: String? = nil, onLinkResult: @escaping (FacePalResult) -> Void = { _ in },
                transport: Transport? = nil) {
        self.tenantId = tenantId
        self.environment = environment
        self.enrolmentForwarder = enrolmentForwarder
        self.attestation = attestation
        self.faceReader = faceReader
        self.language = language
        self.onLinkResult = onLinkResult
        self.transport = transport
    }
}

public struct ConfigRefused: Error { public let reason: String }

/// What the bank's app passes to set FacePal up for a logged-in customer.
public struct EnrolRequest {
    public let input: SetupInput
    public let suggestedLimits: Limits
    public init(input: SetupInput, suggestedLimits: Limits) {
        self.input = input
        self.suggestedLimits = suggestedLimits
    }
}

public final class FacePal {
    /// The consent wording version (sdk/strings, facepal_setup_consent), recorded with the consent.
    public static let consentWordingVersion = "facepal-consent-2026-12"
    public static let sdkVersion = "1.0.0"

    /// The instance made last; Universal Links go to it.
    public private(set) static var shared: FacePal?

    let config: FacePalConfig
    let session: FacePalSession
    let keyAccount: String
    let queue = DispatchQueue(label: "example.facepal.sdk", qos: .userInitiated, attributes: .concurrent)

    /// FacePal.init: call once at launch.
    public init(_ config: FacePalConfig) throws {
        guard config.tenantId.range(of: "^[a-z][a-z0-9]{1,39}$", options: .regularExpression) != nil else { throw ConfigRefused(reason: "bad bank ID") }
        guard config.language == nil || ["ar", "en"].contains(config.language!) else { throw ConfigRefused(reason: "FacePal speaks Arabic and English") }
        guard config.attestation != .sandbox || config.environment.sandboxAttestation else {
            throw ConfigRefused(reason: "sandbox attestation is for sandbox environments only")
        }
        guard config.transport == nil || config.environment.pins.isEmpty else { throw ConfigRefused(reason: "pinned environments use the pinned transport") }
        self.config = config
        keyAccount = "device.\(config.tenantId)"
        session = FacePalSession(
            env: config.environment, tenantId: config.tenantId,
            api: FacePalAPI(env: config.environment, transport: config.transport ?? PinnedTransport(pins: config.environment.pins)),
            store: KeychainStore(tenantId: config.tenantId), sdkVersion: FacePal.sdkVersion, deviceFacts: DeviceSignals.facts(),
            now: { Int64(Date().timeIntervalSince1970) })
        FacePal.shared = self
        queue.async { [session] in session.refreshSettings() }
    }

    public var isEnrolled: Bool { session.deviceId != nil && KeyVault.load(account: keyAccount) != nil }

    public var accounts: [AccountLink] { session.accounts }

    /// Names the cohort of the customer signed in to the bank's app, such as "staff" during the pilot,
    /// or nil when they sign out. A cohort the bank's settings list gets FacePal whatever the rollout
    /// percentage (ADR-0058). Kept in memory only: set it after each sign-in.
    public func setCohort(_ name: String?) throws { try session.setCohort(name) }

    /// Fetches the bank's signed settings now (P.6).
    public func refreshSettings(_ done: @escaping (Availability) -> Void = { _ in }) {
        queue.async { [session] in
            session.refreshSettings()
            let a = session.availability()
            DispatchQueue.main.async { done(a) }
        }
    }

    /// Sets FacePal up: consent, limits, face scan, Secure Enclave key, enrolment through the bank.
    public func enrol(from presenter: UIViewController, request: EnrolRequest, completion: @escaping (SetupOutcome) -> Void) {
        Screens.presentSetup(facepal: self, from: presenter, request: request, completion: completion)
    }

    /// Approves a payment from a link or a request ID; the result arrives on the main thread.
    public func approve(from presenter: UIViewController, start: ApprovalStart, completion: @escaping (FacePalResult) -> Void) {
        Screens.presentApproval(facepal: self, from: presenter, start: start, completion: completion)
    }

    /// Universal Links (P.3): true if the activity was a FacePal payment link and is being handled.
    @discardableResult
    public func handle(userActivity: NSUserActivity, from presenter: UIViewController) -> Bool {
        guard userActivity.activityType == NSUserActivityTypeBrowsingWeb, let url = userActivity.webpageURL,
              url.scheme == "https", url.host == config.environment.linkHost, url.path.hasPrefix("/r/") else { return false }
        approve(from: presenter, start: .link(url.absoluteString), completion: config.onLinkResult)
        return true
    }

    /// Switch-off on this phone: the key and the face template are erased. The bank also revokes the device.
    public func switchOff() {
        KeyVault.delete(account: keyAccount)
        config.faceReader.deleteTemplate()
        session.forget()
    }

    func approver() -> Approver {
        Approver(session: session, reader: config.faceReader, key: KeyVault.load(account: keyAccount),
                 newIdempotencyKey: { UUID().uuidString }, clock: { Date() })
    }

    func setup(policy: DevicePolicy) -> Setup {
        let sandbox = config.attestation == .sandbox
        return Setup(reader: config.faceReader, keys: EnclaveKeyMaker(account: keyAccount, sandbox: sandbox), forwarder: config.enrolmentForwarder,
                     policy: sandbox ? DevicePolicy(blockRooted: policy.blockRooted, requireAttestation: false, blockEmulators: policy.blockEmulators) : policy,
                     sdkVersion: FacePal.sdkVersion, newIdempotencyKey: { UUID().uuidString })
    }
}
#endif
