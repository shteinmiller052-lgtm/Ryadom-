import XCTest

/// Приложение запускается на чистом телефоне и доходит до ввода кода. Сервер не нужен.
final class LaunchTests: XCTestCase {
    override func setUp() { continueAfterFailure = false }

    func testInviteEntry() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.staticTexts["Чат только для своих"].waitForExistence(timeout: 60))
        shoot(app, "1-вход")

        let field = app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == %@", "Ссылка-приглашение")).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText("https://example.com")
        app.buttons["Продолжить"].tap()
        XCTAssertTrue(app.staticTexts["В этом тексте нет приглашения. Скопируйте ссылку целиком."].waitForExistence(timeout: 10))

        app.terminate()
        app.launch()
        XCTAssertTrue(app.staticTexts["Чат только для своих"].waitForExistence(timeout: 60))
        field.tap()
        field.typeText("https://chat.ryadom.test/i#t=" + String(repeating: "a", count: 32))
        app.buttons["Продолжить"].tap()
        XCTAssertTrue(app.staticTexts["Код из шести цифр"].waitForExistence(timeout: 10))
        shoot(app, "2-код")
    }

    private func shoot(_ app: XCUIApplication, _ name: String) {
        let picture = XCTAttachment(screenshot: app.screenshot())
        picture.name = name
        picture.lifetime = .keepAlways
        add(picture)
    }
}
