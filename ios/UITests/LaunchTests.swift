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

    /// Снимки главных экранов с выдуманными людьми: светлая и тёмная темы.
    func testScreens() {
        for theme in ["light", "dark"] {
            let app = XCUIApplication()
            app.launchArguments = ["-demo", "YES", "-theme", theme] + (theme == "dark" ? ["-demoClaim", "YES"] : [])
            app.launch()
            let anna = app.staticTexts["Анна Соколова"].firstMatch
            XCTAssertTrue(app.tabBars.buttons["Чаты"].waitForExistence(timeout: 60))
            shoot(app, theme + "-1-чаты")
            app.buttons.containing(NSPredicate(format: "label CONTAINS %@", "Анна Соколова")).firstMatch.tap()
            let message = app.staticTexts["Папа греет машину"].firstMatch
            XCTAssertTrue(message.waitForExistence(timeout: 10))
            shoot(app, theme + "-2-чат")
            message.press(forDuration: 1)
            XCTAssertTrue(app.buttons["Ответить"].waitForExistence(timeout: 5))
            shoot(app, theme + "-3-меню")
            app.buttons["Ответить"].tap()
            app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == %@", "Сообщение")).firstMatch.tap()
            sleep(1)
            shoot(app, theme + "-4-ответ")
            app.navigationBars.buttons.firstMatch.tap()

            app.tabBars.buttons["Контакты"].tap()
            XCTAssertTrue(anna.waitForExistence(timeout: 10))
            shoot(app, theme + "-5-контакты")
            anna.tap()
            XCTAssertTrue(app.buttons["Звонок"].waitForExistence(timeout: 10))
            shoot(app, theme + "-6-профиль")
            app.buttons["Звонок"].tap()
            XCTAssertTrue(app.staticTexts["Звоним…"].waitForExistence(timeout: 10))
            sleep(1)
            shoot(app, theme + "-7-звонок")

            app.terminate()
            app.launch()
            app.tabBars.buttons["Звонки"].tap()
            shoot(app, theme + "-8-звонки")
            app.tabBars.buttons["Настройки"].tap()
            shoot(app, theme + "-9-настройки")
            app.buttons.containing(NSPredicate(format: "label CONTAINS %@", "Оформление")).firstMatch.tap()
            sleep(1)
            shoot(app, theme + "-10-оформление")
            app.terminate()
        }
    }

    /// iPad: слева список, справа чат. На iPhone пропускается.
    func testWide() throws {
        try XCTSkipUnless(UIDevice.current.userInterfaceIdiom == .pad)
        XCUIDevice.shared.orientation = .landscapeLeft
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES"]
        app.launch()
        let row = app.buttons.containing(NSPredicate(format: "label CONTAINS %@", "Анна Соколова")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 60))
        shoot(app, "ipad-1-начало")
        row.tap()
        XCTAssertTrue(app.staticTexts["Папа греет машину"].firstMatch.waitForExistence(timeout: 10))
        shoot(app, "ipad-2-чат")
    }

    private func shoot(_ app: XCUIApplication, _ name: String) {
        let picture = XCTAttachment(screenshot: app.screenshot())
        picture.name = name
        picture.lifetime = .keepAlways
        add(picture)
    }
}
