import FacePal
import MockFaceReader
import SwiftUI
import UIKit

/// The sample bank's app: FacePal starts once at launch, in sandbox, with the mock FaceReader.
@main
struct SampleBankApp: App {
    @StateObject private var bank = Bank()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(bank)
                .onContinueUserActivity(NSUserActivityTypeBrowsingWeb) { activity in
                    if let presenter = UIApplication.shared.topViewController { bank.facepal?.handle(userActivity: activity, from: presenter) }
                }
        }
    }
}

/// Remembers that the mock "made" a template, across launches.
final class DefaultsFlag: MockFaceReader.TemplateFlag {
    var present: Bool {
        get { UserDefaults.standard.bool(forKey: "sample.mock-template") }
        set { UserDefaults.standard.set(newValue, forKey: "sample.mock-template") }
    }
}

final class Bank: ObservableObject {
    @Published var status = ""
    @Published var link = ""
    private(set) var facepal: FacePal?
    let uiTest = ProcessInfo.processInfo.arguments.contains("-facepal-uitest")

    init() {
        let info = Bundle.main.infoDictionary ?? [:]
        let api = info["FacePalAPI"] as? String ?? ""
        let linkHost = info["FacePalLinkHost"] as? String ?? "pay.sandbox.facepal.example"
        do {
            let env: FacePalEnvironment
            var transport: Transport?
            var forwarder: EnrolmentForwarder = BankBackend(base: info["SampleBankBackend"] as? String ?? "")
            #if DEBUG
            if uiTest {
                // UI tests run against a fake FacePal inside the app: no network, same SDK code paths.
                let stack = UITestStack(linkHost: "pay.uitest.facepal.example")
                env = try .custom(apiBase: "https://api.uitest.facepal.example", linkHost: stack.linkHost)
                transport = stack
                forwarder = stack
                UITestStack.current = stack
            } else {
                env = api.isEmpty ? try .sandbox() : try .custom(apiBase: api, linkHost: linkHost)
            }
            #else
            env = api.isEmpty ? try .sandbox() : try .custom(apiBase: api, linkHost: linkHost)
            #endif
            if uiTest { UserDefaults.standard.removeObject(forKey: "sample.mock-template") }
            facepal = try FacePal(FacePalConfig(
                tenantId: "sbka", environment: env, enrolmentForwarder: forwarder, attestation: .sandbox,
                faceReader: MockFaceReader(flag: DefaultsFlag()),
                onLinkResult: { [weak self] in self?.status = "\($0)" }, transport: transport))
            if uiTest { facepal?.switchOff() }
        } catch {
            // The published sandbox refuses to start until this build has certificate pins.
            status = String(format: NSLocalizedString("not_configured", comment: ""), "\(error)")
        }
    }

    func setUp() {
        guard let facepal, let presenter = UIApplication.shared.topViewController else { return }
        let ils = { (a: String) in Money(amount: a, currency: "ILS")! }
        // The bank knows the customer: these come from its own session and core banking.
        let input = SetupInput(
            customerRef: "sample-customer-1", idplusVerified: true,
            accounts: [AccountLink(type: "account_token", reference: "acct_tok_sample_current", label: "Current account", isDefault: true)!,
                       AccountLink(type: "account_token", reference: "acct_tok_sample_savings", label: "Savings", isDefault: false)!],
            bankCaps: Limits(perPayment: ils("1000.00"), perDay: ils("5000.00"))!, appVersion: "1.0.0")!
        facepal.enrol(from: presenter, request: EnrolRequest(input: input, suggestedLimits: Limits(perPayment: ils("200.00"), perDay: ils("1000.00"))!)) {
            self.status = "\($0)"
        }
    }

    func pay() {
        guard let facepal, let presenter = UIApplication.shared.topViewController, !link.isEmpty else { return }
        facepal.approve(from: presenter, start: .link(link.trimmingCharacters(in: .whitespaces))) { self.status = "\($0)" }
    }

    func switchOff() {
        facepal?.switchOff()
        status = NSLocalizedString("not_enrolled", comment: "")
    }
}

extension UIApplication {
    var topViewController: UIViewController? {
        let window = connectedScenes.compactMap { $0 as? UIWindowScene }.flatMap(\.windows).first(where: \.isKeyWindow)
        var top = window?.rootViewController
        while let next = top?.presentedViewController { top = next }
        return top
    }
}
