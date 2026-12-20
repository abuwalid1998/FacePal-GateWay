#if os(iOS)
import DeviceCheck
import FaceReaderAPI
import FacePalCore
import Foundation
import SwiftUI
import UIKit

/// The SDK's words in the bank's chosen language (Resources/<lang>.lproj, from sdk/strings).
struct Words {
    let language: String?

    private var bundle: Bundle {
        guard let lang = language, let path = Bundle.module.path(forResource: lang, ofType: "lproj"), let b = Bundle(path: path) else { return .module }
        return b
    }

    func callAsFunction(_ key: String, _ args: CVarArg...) -> String {
        let format = bundle.localizedString(forKey: key, value: nil, table: nil)
        return args.isEmpty ? format : String(format: format, arguments: args)
    }

    var locale: Locale { language.map(Locale.init(identifier:)) ?? .current }

    var direction: LayoutDirection {
        let lang = language ?? Locale.current.language.languageCode?.identifier ?? "en"
        return lang == "ar" ? .rightToLeft : .leftToRight
    }
}

/// A question the worker asks the screen and waits for; a dismissed screen answers "cancel".
final class Ask<T> {
    private let wait = DispatchSemaphore(value: 0)
    private var value: T
    private var answered = false
    private let lock = NSLock()

    init(onGone: T) { value = onGone }

    func answer(_ v: T) {
        lock.lock()
        defer { lock.unlock() }
        guard !answered else { return }
        answered = true
        value = v
        wait.signal()
    }

    func await() -> T {
        _ = wait.wait(timeout: .now() + 600)
        lock.lock()
        defer { lock.unlock() }
        return value
    }
}

final class FlowModel: ObservableObject {
    enum Step {
        case working
        case confirm(PaymentSummary, [AccountLink], Ask<AccountLink?>)
        case retry(FailureReason, Ask<Bool>)
        case consent
        case limits
        case outcome(String, ready: Bool)
    }

    @Published var step: Step = .working
    var pending: [() -> Void] = []

    func show(_ s: Step) { DispatchQueue.main.async { self.step = s } }

    /// Answers any open question with "cancel" (screen dismissed).
    func cancelOpen() {
        switch step {
        case .confirm(_, _, let a): a.answer(nil)
        case .retry(_, let a): a.answer(false)
        default: break
        }
    }
}

final class CaptureHostView: CaptureHost {
    let language: String
    init(language: String) { self.language = language }
}

/// The approval's screens: the worker runs the Approver; this object answers its questions.
final class ApprovalBridge: ApprovalUI {
    let model: FlowModel
    init(model: FlowModel) { self.model = model }

    func confirm(_ summary: PaymentSummary, accounts: [AccountLink]) -> AccountLink? {
        let a = Ask<AccountLink?>(onGone: nil)
        model.show(.confirm(summary, accounts, a))
        defer { model.show(.working) }
        return a.await()
    }

    func retry(_ reason: FailureReason, attemptsLeft: Int) -> Bool {
        let a = Ask(onGone: false)
        model.show(.retry(reason, a))
        defer { model.show(.working) }
        return a.await()
    }
}

struct FlowView: View {
    @ObservedObject var model: FlowModel
    let words: Words
    var onConsent: () -> Void = {}
    var onLimits: (String, String) -> Void = { _, _ in }
    var suggested: Limits?
    var onClose: () -> Void
    @State private var perPayment = ""
    @State private var perDay = ""
    @State private var selected: AccountLink?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) { content }.padding(24)
        }
        .environment(\.layoutDirection, words.direction)
        .environment(\.locale, words.locale)
    }

    @ViewBuilder private var content: some View {
        switch model.step {
        case .working:
            ProgressView().frame(maxWidth: .infinity)
        case .confirm(let summary, let accounts, let ask):
            Text(words("facepal_confirm_title")).font(.title).bold()
            Text(words("facepal_confirm_merchant", summary.merchantName)).font(.headline).accessibilityIdentifier("merchant")
            if let city = summary.merchantCity { Text(city) }
            Text(summary.money.display(locale: words.locale)).font(.largeTitle).bold().accessibilityIdentifier("amount")
            Text(words("facepal_confirm_from_account"))
            Picker("", selection: Binding(get: { selected ?? accounts.first(where: \.isDefault) ?? accounts[0] }, set: { selected = $0 })) {
                ForEach(accounts, id: \.self) { Text($0.label ?? $0.type).tag($0) }
            }.pickerStyle(.inline)
            Button(words("facepal_confirm_button")) { ask.answer(selected ?? accounts.first(where: \.isDefault) ?? accounts[0]) }
                .buttonStyle(.borderedProminent).accessibilityIdentifier("pay")
            Button(words("facepal_cancel")) { ask.answer(nil) }.accessibilityIdentifier("cancel")
        case .retry(let reason, let ask):
            Text(words(Screens.retryKey(reason)))
            Button(words("facepal_try_again")) { ask.answer(true) }.buttonStyle(.borderedProminent).accessibilityIdentifier("retry")
            Button(words("facepal_cancel")) { ask.answer(false) }.accessibilityIdentifier("cancel")
        case .consent:
            Text(words("facepal_setup_title")).font(.title).bold()
            Text(words("facepal_setup_consent"))
            Button(words("facepal_setup_agree"), action: onConsent).buttonStyle(.borderedProminent).accessibilityIdentifier("agree")
            Button(words("facepal_cancel"), action: onClose).accessibilityIdentifier("cancel")
        case .limits:
            Text(words("facepal_setup_limits_title")).font(.title2).bold()
            Text("\(words("facepal_setup_per_payment")) (\(suggested?.perPayment.currency ?? ""))")
            TextField("", text: $perPayment).keyboardType(.decimalPad).accessibilityIdentifier("per_payment")
            Text("\(words("facepal_setup_per_day")) (\(suggested?.perDay.currency ?? ""))")
            TextField("", text: $perDay).keyboardType(.decimalPad).accessibilityIdentifier("per_day")
            Button(words("facepal_setup_continue")) { onLimits(perPayment, perDay) }.buttonStyle(.borderedProminent).accessibilityIdentifier("continue")
                .onAppear {
                    perPayment = suggested?.perPayment.amount ?? ""
                    perDay = suggested?.perDay.amount ?? ""
                }
        case .outcome(let text, _):
            Text(text).font(.title3).accessibilityIdentifier("outcome")
            Button(words("facepal_setup_continue"), action: onClose).buttonStyle(.borderedProminent).accessibilityIdentifier("close")
        }
    }
}

enum Screens {
    static func retryKey(_ r: FailureReason) -> String {
        switch r {
        case .noMatch: return "facepal_retry_no_match"
        case .notLive: return "facepal_retry_not_live"
        case .poorLight: return "facepal_retry_light"
        case .faceNotCentred: return "facepal_retry_centre"
        case .timedOut: return "facepal_retry_timeout"
        }
    }

    static func presentApproval(facepal: FacePal, from presenter: UIViewController, start: ApprovalStart, completion: @escaping (FacePalResult) -> Void) {
        let words = Words(language: facepal.config.language)
        let model = FlowModel()
        var host: UIHostingController<FlowView>?
        var delivered = false
        func deliver(_ r: FacePalResult) {
            guard !delivered else { return }
            delivered = true
            completion(r)
        }
        let view = FlowView(model: model, words: words, onClose: { host?.dismiss(animated: true) })
        host = UIHostingController(rootView: view)
        host!.isModalInPresentation = true
        presenter.present(host!, animated: true)
        let bridge = ApprovalBridge(model: model)
        let capture = CaptureHostView(language: words.direction == .rightToLeft ? "ar" : "en")
        facepal.queue.async {
            let result = facepal.approver().approve(start, ui: bridge, host: capture)
            DispatchQueue.main.async {
                deliver(result)
                switch result {
                case .approved: model.step = .outcome(words("facepal_approved_title"), ready: true)
                case .pending: model.step = .outcome(words("facepal_pending_body"), ready: false)
                case .declined(let code): model.step = .outcome(words(Messages.forCode(code)), ready: false)
                case .fallback(let reason, _): model.step = .outcome(words(Messages.forFallback(reason)), ready: false)
                case .cancelled: host?.dismiss(animated: true)
                }
            }
        }
    }

    static func presentSetup(facepal: FacePal, from presenter: UIViewController, request: EnrolRequest, completion: @escaping (SetupOutcome) -> Void) {
        let words = Words(language: facepal.config.language)
        let model = FlowModel()
        model.step = .consent
        var host: UIHostingController<FlowView>?
        var outcome: SetupOutcome = .cancelled
        var consent: Consent?
        let capture = CaptureHostView(language: words.direction == .rightToLeft ? "ar" : "en")
        func close() {
            host?.dismiss(animated: true) { completion(outcome) }
        }
        func run(_ limits: Limits) {
            model.step = .working
            facepal.queue.async {
                let policy: DevicePolicy?
                switch facepal.session.availability() {
                case .available(_, let p, _): policy = p
                case .unavailable(let reason, _): policy = reason == .switchedOff ? nil : DevicePolicy.strict.atLeast(facepal.session.env.floors.devicePolicy)
                }
                let result: SetupOutcome
                if let policy {
                    let check = DeviceCheck(facts: facepal.session.deviceFacts, emulator: DeviceSignals.simulator(),
                                            attestationAvailable: facepal.config.attestation == .sandbox || DCAppAttestSupport.isSupported)
                    result = facepal.setup(policy: policy).run(request.input, consent: consent, limits: limits, device: check, host: capture)
                } else {
                    result = .stopped("FACEPAL_UNAVAILABLE")
                }
                if case .ready(let receipt, _) = result {
                    facepal.session.deviceId = receipt.deviceId
                    facepal.session.fpid = receipt.fpid
                    facepal.session.accounts = request.input.accounts
                }
                DispatchQueue.main.async {
                    outcome = result
                    switch result {
                    case .ready: model.step = .outcome(words("facepal_setup_ready"), ready: true)
                    case .stopped(let code): model.step = .outcome(words(Messages.forCode(code)), ready: false)
                    case .cancelled: close()
                    }
                }
            }
        }
        var view = FlowView(model: model, words: words, suggested: request.suggestedLimits, onClose: { close() })
        view.onConsent = {
            consent = Consent(acceptedAt: Date(), wordingVersion: FacePal.consentWordingVersion)
            model.step = .limits
        }
        view.onLimits = { p, d in
            if let limits = Limits.parse(perPayment: p, perDay: d, currency: request.suggestedLimits.perPayment.currency), limits.within(request.input.bankCaps) {
                run(limits)
            } else {
                model.step = .outcome(words("facepal_setup_limits"), ready: false)
                outcome = .stopped("LIMITS_ABOVE_BANK_CAPS")
            }
        }
        host = UIHostingController(rootView: view)
        host!.isModalInPresentation = true
        presenter.present(host!, animated: true)
    }
}

enum DCAppAttestSupport {
    static var isSupported: Bool { DCAppAttestService.shared.isSupported }
}
#endif
