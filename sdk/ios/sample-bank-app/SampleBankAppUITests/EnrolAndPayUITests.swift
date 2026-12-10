import XCTest

/// The sample bank app on an iPhone (device farm, stage P done-when): set FacePal up and pay. FacePal
/// and the bank are a fake inside the app (`-facepal-uitest`); on a real iPhone the key is made in
/// the Secure Enclave, on the simulator in software (sandbox only).
final class EnrolAndPayUITests: XCTestCase {
    func testEnrolsThenPaysWithALook() {
        let app = XCUIApplication()
        app.launchArguments = ["-facepal-uitest"]
        app.launch()

        app.buttons["setup"].tap()
        app.buttons["agree"].waitAndTap()
        app.buttons["continue"].waitAndTap()
        app.buttons["close"].waitAndTap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'ready'")).firstMatch.waitForExistence(timeout: 15))

        app.buttons["test_link"].tap()
        app.buttons["pay_link"].tap()
        XCTAssertTrue(app.staticTexts["merchant"].waitForExistence(timeout: 15))
        app.buttons["pay"].tap()
        app.buttons["close"].waitAndTap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH 'approved'")).firstMatch.waitForExistence(timeout: 15))
    }
}

extension XCUIElement {
    func waitAndTap(timeout: TimeInterval = 15) {
        XCTAssertTrue(waitForExistence(timeout: timeout), "\(self) did not appear")
        tap()
    }
}
