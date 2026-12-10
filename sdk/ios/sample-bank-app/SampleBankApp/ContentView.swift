import SwiftUI

/// The sample bank's home screen: set up FacePal, pay from a link, switch FacePal off.
struct ContentView: View {
    @EnvironmentObject var bank: Bank

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(bank.status).accessibilityIdentifier("status")
            Button(NSLocalizedString("setup", comment: "")) { bank.setUp() }.accessibilityIdentifier("setup")
            TextField(NSLocalizedString("link_hint", comment: ""), text: $bank.link).accessibilityIdentifier("link")
            #if DEBUG
            if bank.uiTest {
                Button("Test payment link") { bank.link = UITestStack.current?.freshLink() ?? "" }.accessibilityIdentifier("test_link")
            }
            #endif
            Button(NSLocalizedString("pay", comment: "")) { bank.pay() }.accessibilityIdentifier("pay_link")
            Button(NSLocalizedString("switch_off", comment: "")) { bank.switchOff() }.accessibilityIdentifier("off")
            Spacer()
        }
        .padding(24)
    }
}
