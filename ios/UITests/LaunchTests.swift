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

    /// Приложение само проводит через все разрешения, и после них открывается обычный экран.
    func testPermissions() {
        let app = XCUIApplication(), system = XCUIApplication(bundleIdentifier: "com.apple.springboard")
        for kind in [XCUIProtectedResource.microphone, .camera] { app.resetAuthorizationStatus(for: kind) }
        app.launchArguments = ["-demo", "YES", "-screen", "permissions", "-permissions-offered", "()"]
        app.launch()
        for title in ["Уведомления", "Микрофон", "Камера"] {
            let isShown = app.staticTexts[title].waitForExistence(timeout: 60)
            if title == "Уведомления", !isShown { continue } // уже разрешены прошлым запуском
            XCTAssertTrue(isShown, title)
            shoot(app, title)
            app.buttons["Продолжить"].tap()
            let allow = system.buttons.matching(NSPredicate(format: "label IN %@", ["Allow", "OK", "Разрешить"])).firstMatch
            XCTAssertTrue(allow.waitForExistence(timeout: 30), "Система не спросила: \(title)")
            allow.tap()
        }
        XCTAssertTrue(app.buttons["Продолжить"].waitForNonExistence(timeout: 20))
        shoot(app, "после разрешений")
    }

    /// Нажатия у края кнопок, а не по рисунку: раньше стекло реагировало, а кнопка нет.
    func testTapsNearEdges() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chat"]
        app.launch()
        let field = app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == %@", "Сообщение")).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 60))
        field.tap()
        _ = app.keyboards.firstMatch.waitForExistence(timeout: 60) // на медленной машине клавиатура выезжает не сразу
        field.typeText("proverka")
        let send = app.buttons["Отправить"]
        XCTAssertTrue(send.isEnabled)
        shoot(app, "клавиатура")
        send.coordinate(withNormalizedOffset: CGVector(dx: 0.12, dy: 0.5)).tap()
        XCTAssertFalse((field.value as? String ?? "").contains("proverka"), "Поле не очистилось: нажатие не сработало")
        XCTAssertFalse(send.isEnabled)

        app.buttons["Позвонить"].coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.5)).tap()
        let end = app.buttons["Завершить звонок"]
        XCTAssertTrue(end.waitForExistence(timeout: 20))
        shoot(app, "звонок")
        end.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.12)).tap()
        XCTAssertTrue(end.waitForNonExistence(timeout: 10), "Звонок не завершился")
    }

    private func shoot(_ app: XCUIApplication, _ name: String) {
        let picture = XCTAttachment(screenshot: app.screenshot())
        picture.name = name
        picture.lifetime = .keepAlways
        add(picture)
    }
}
