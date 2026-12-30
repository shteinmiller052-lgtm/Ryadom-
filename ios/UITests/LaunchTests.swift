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
            XCTAssertTrue(allow.waitForExistence(timeout: 90), "Система не спросила: \(title)")
            // Окно ещё выезжает, и нажатие в этот миг пришлось бы мимо.
            let ready = XCTNSPredicateExpectation(predicate: NSPredicate(format: "isHittable == true"), object: allow)
            XCTAssertEqual(XCTWaiter.wait(for: [ready], timeout: 60), .completed, "Окно не выехало: \(title)")
            allow.tap()
        }
        XCTAssertTrue(app.buttons["Продолжить"].waitForNonExistence(timeout: 60))
        shoot(app, "после разрешений")
    }

    /// Звонок сворачивается, под ним работает чат, нажатие возвращает на весь экран. При уходе из приложения видео остаётся в окне.
    func testSmallCall() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "frames"]
        app.launch()
        sleep(12)
        shoot(app, "кадры")
        app.launchArguments = ["-demo", "YES", "-screen", "videochat"]
        app.launch()
        let shrink = app.buttons["Свернуть звонок"], back = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Вернуться к звонку'")).firstMatch
        XCTAssertTrue(shrink.waitForExistence(timeout: 90))
        shoot(app, "видеозвонок")
        shrink.tap()
        XCTAssertTrue(back.waitForExistence(timeout: 30))
        let field = app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == %@", "Сообщение")).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 30))
        field.tap()
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 30), "Под свёрнутым звонком нельзя писать")
        shoot(app, "звонок свёрнут")
        back.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).press(forDuration: 0.1, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.45)))
        sleep(1)
        XCTAssertLessThan(back.frame.midX, app.frame.midX, "Окно не перетащилось")
        back.tap()
        XCTAssertTrue(shrink.waitForExistence(timeout: 30), "Звонок не развернулся")
        XCUIDevice.shared.press(.home)
        sleep(5)
        let screen = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        screen.name = "поверх других"
        screen.lifetime = .keepAlways
        add(screen)
        app.activate()
        XCTAssertTrue(shrink.waitForExistence(timeout: 30), "После возврата нет экрана звонка")
        app.launchArguments = ["-demo", "YES", "-screen", "call"]
        app.launch()
        XCTAssertTrue(shrink.waitForExistence(timeout: 90))
        shrink.tap()
        XCTAssertTrue(back.waitForExistence(timeout: 30))
        shoot(app, "обычный звонок свёрнут")
    }

    /// Нажатия у края кнопок, а не по рисунку: раньше стекло реагировало, а кнопка нет.
    func testTapsNearEdges() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chat"]
        app.launch()
        let field = app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == %@", "Сообщение")).firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 60))
        for _ in 0 ..< 3 { // на медленной машине клавиатура выезжает не сразу, а первое касание может пропасть
            field.tap()
            if app.keyboards.firstMatch.waitForExistence(timeout: 30) { break }
        }
        field.typeText("proverka")
        let send = app.buttons["Отправить"]
        XCTAssertTrue(send.isEnabled)
        shoot(app, "клавиатура")
        send.coordinate(withNormalizedOffset: CGVector(dx: 0.12, dy: 0.5)).tap()
        XCTAssertFalse((field.value as? String ?? "").contains("proverka"), "Поле не очистилось: нажатие не сработало")
        let mic = app.buttons["Записать голосовое сообщение"]
        XCTAssertTrue(mic.waitForExistence(timeout: 20), "Пустое поле не предложило микрофон")

        app.buttons["Позвонить"].coordinate(withNormalizedOffset: CGVector(dx: 0.15, dy: 0.5)).tap()
        let end = app.buttons["Завершить звонок"]
        XCTAssertTrue(end.waitForExistence(timeout: 20))
        shoot(app, "звонок")
        end.coordinate(withNormalizedOffset: CGVector(dx: 0.2, dy: 0.12)).tap()
        XCTAssertTrue(end.waitForNonExistence(timeout: 10), "Звонок не завершился")
    }

    /// Панель стикеров открывается вместо клавиатуры, эмодзи попадает в поле, «Стереть» его убирает.
    func testStickers() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chat"]
        app.launch()
        let open = app.buttons["Стикеры и эмодзи"], send = app.buttons["Отправить"]
        XCTAssertTrue(open.waitForExistence(timeout: 60))
        open.tap()
        XCTAssertTrue(app.buttons["Стикер: Привет!"].waitForExistence(timeout: 30))
        app.buttons["Стикеры: Кот Батон"].tap()
        XCTAssertTrue(app.buttons["Стикер: Мур"].waitForExistence(timeout: 30))
        shoot(app, "стикеры")
        app.buttons["Стикер: Мур"].tap()
        app.buttons["Эмодзи"].tap()
        let fire = app.buttons["🔥"].firstMatch
        let ready = expectation(for: NSPredicate(format: "isHittable == true"), evaluatedWith: fire) // сетка на медленной машине появляется не сразу
        wait(for: [ready], timeout: 60)
        fire.tap()
        XCTAssertTrue(send.waitForExistence(timeout: 20), "Эмодзи не попал в поле")
        app.buttons["Стереть"].tap()
        XCTAssertTrue(send.waitForNonExistence(timeout: 20), "Эмодзи не стёрся")
        app.buttons["Клавиатура"].tap()
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 60), "Клавиатура не вернулась")
        XCTAssertFalse(app.buttons["Стереть"].exists)
    }

    /// Цитата и полоска ведут к старому сообщению, «Вниз» возвращает, карточка открывает профиль.
    func testJumpsAndCards() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "contact"]
        app.launch()
        func text(_ part: String) -> XCUIElement { app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", part)).firstMatch }
        let quote = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Адрес дачи' AND NOT label CONTAINS 'Закреплённое'")).firstMatch
        XCTAssertTrue(quote.waitForExistence(timeout: 60))
        sleep(3)
        shoot(app, "карточки")
        quote.tap()
        let down = app.buttons["Вниз"]
        XCTAssertTrue(down.waitForExistence(timeout: 30), "Цитата не привела к старому сообщению")
        XCTAssertTrue(text("Сообщение номер 1").waitForExistence(timeout: 20))
        shoot(app, "переход по цитате")
        down.tap()
        XCTAssertTrue(down.waitForNonExistence(timeout: 30), "«Вниз» не вернула к концу")

        app.buttons.matching(NSPredicate(format: "label CONTAINS 'Закреплённое сообщение'")).firstMatch.tap()
        XCTAssertTrue(down.waitForExistence(timeout: 30), "Полоска не привела к сообщению")
        sleep(1)
        shoot(app, "переход по полоске")
        down.tap()
        XCTAssertTrue(down.waitForNonExistence(timeout: 30))

        let card = app.buttons.matching(NSPredicate(format: "label BEGINSWITH 'Контакт: Марта Лис'")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 20))
        card.tap()
        XCTAssertTrue(app.staticTexts["@marti_77"].waitForExistence(timeout: 30), "Карточка не открыла профиль")
        shoot(app, "профиль из карточки")
        app.buttons["Закрыть"].tap()

        app.buttons["Прикрепить"].tap()
        app.buttons["Контакт"].tap()
        XCTAssertTrue(app.navigationBars["Чей контакт отправить"].waitForExistence(timeout: 30))
        shoot(app, "выбор контакта")
    }

    /// Гифки: движутся в чате, находятся в панели и уходят нажатием.
    func testGifs() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "gifs"]
        app.launch()
        let gif = app.descendants(matching: .any).matching(NSPredicate(format: "label == 'Гифка'")).firstMatch
        XCTAssertTrue(gif.waitForExistence(timeout: 60))
        sleep(2)
        shoot(app, "гифка в чате")
        let first = gif.screenshot().pngRepresentation
        XCTAssertTrue((0 ..< 12).contains { _ in usleep(170_000); return gif.screenshot().pngRepresentation != first }, "Гифка стоит на месте")
        app.buttons["Стикеры и эмодзи"].tap()
        let tab = app.buttons["Гифки"]
        XCTAssertTrue(tab.waitForExistence(timeout: 30))
        tab.tap()
        let ball = app.buttons["Гифка: мяч 1"]
        XCTAssertTrue(ball.waitForExistence(timeout: 30), "Популярное не показалось")
        sleep(1)
        shoot(app, "вкладка гифок")
        let field = app.searchFields.firstMatch
        field.tap()
        field.typeText("нет")
        XCTAssertTrue(app.staticTexts["Ничего не нашлось"].waitForExistence(timeout: 30))
        shoot(app, "поиск гифок")
        app.buttons["Очистить"].tap()
        XCTAssertTrue(ball.waitForExistence(timeout: 30), "Популярное не вернулось")
    }

    /// Поиск в «Чатах»: свой чат по части короткого имени и незнакомый человек по точному.
    func testSearch() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chats"]
        app.launch()
        let field = app.searchFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 60))
        field.tap()
        field.typeText("@sokol")
        let anna = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Анна Соколова'")).firstMatch
        XCTAssertTrue(anna.waitForExistence(timeout: 30), "Чат не нашёлся по короткому имени")
        XCTAssertFalse(app.buttons.matching(NSPredicate(format: "label CONTAINS 'Лиза Орлова'")).firstMatch.exists)
        shoot(app, "поиск своего чата")
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 6))
        field.typeText("@marti_77")
        XCTAssertTrue(app.staticTexts["Найден по короткому имени"].waitForExistence(timeout: 30), "Незнакомый человек не нашёлся")
        XCTAssertTrue(app.buttons["Добавить в контакты: Марта Лис"].exists)
        shoot(app, "поиск незнакомого")
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 9))
        field.typeText("zzzz")
        XCTAssertTrue(app.staticTexts["Никого не нашли"].waitForExistence(timeout: 30))
    }

    /// Действия чата: вложения, полный профиль без поиска и поиск, который ведёт к сообщению.
    func testHistoryAndMedia() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chat"]
        app.launch()
        let title = app.navigationBars.buttons.matching(NSPredicate(format: "label CONTAINS 'Анна Соколова'")).firstMatch
        XCTAssertTrue(title.waitForExistence(timeout: 60))
        shoot(app, "онлайн")
        title.tap()
        let media = app.buttons["Фото, видео и файлы"]
        XCTAssertTrue(media.waitForExistence(timeout: 30))
        XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label CONTAINS 'Поделиться контактом'")).firstMatch.exists)
        sleep(1)
        shoot(app, "действия чата")
        media.tap()
        XCTAssertTrue(app.buttons["Файлы"].waitForExistence(timeout: 30))
        shoot(app, "вложения")
        app.buttons["Файлы"].tap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'Билеты Бостон Казань.pdf'")).firstMatch.exists || app.buttons.matching(NSPredicate(format: "label CONTAINS 'Билеты Бостон Казань.pdf'")).firstMatch.waitForExistence(timeout: 20))
        shoot(app, "файлы")
        app.navigationBars.buttons.element(boundBy: 0).tap()
        let search = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Поиск по сообщениям'")).firstMatch
        let profile = app.buttons["Перейти в профиль"]
        XCTAssertTrue(profile.waitForExistence(timeout: 30))
        profile.tap()
        XCTAssertTrue(app.buttons["Написать"].waitForExistence(timeout: 30), "Профиль не открылся")
        XCTAssertFalse(search.exists && search.isHittable, "В профиле остался поиск по сообщениям")
        shoot(app, "полный профиль")
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(search.waitForExistence(timeout: 30))
        search.tap()
        let field = app.searchFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 30))
        field.tap()
        field.typeText("бил")
        let hit = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Мы взяли билеты'")).firstMatch
        XCTAssertTrue(hit.waitForExistence(timeout: 30), "Сообщение не нашлось")
        shoot(app, "поиск по переписке")
        hit.tap()
        XCTAssertTrue(app.buttons["Прикрепить"].waitForExistence(timeout: 30), "Найденное не открылось в чате")
        sleep(1)
        shoot(app, "найденное в чате")
    }

    /// То же сообщение, но из поиска в «Чатах», где профиль не открыт.
    func testJumpFromChats() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chats"]
        app.launch()
        let field = app.searchFields.firstMatch
        XCTAssertTrue(field.waitForExistence(timeout: 60))
        field.tap()
        field.typeText("бил")
        let hit = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Мы взяли билеты'")).firstMatch
        XCTAssertTrue(hit.waitForExistence(timeout: 30), "Сообщение не нашлось")
        shoot(app, "поиск во всех чатах")
        hit.tap()
        XCTAssertTrue(app.buttons["Прикрепить"].waitForExistence(timeout: 30), "Найденное не открылось в чате")
        sleep(1)
        shoot(app, "найденное из чатов")
    }

    /// Много переходов подряд: однажды чат на таком завис.
    func testManyJumps() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chat"]
        app.launch()
        XCTAssertTrue(app.buttons["Прикрепить"].waitForExistence(timeout: 90))
        let quote = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Встретите нас' AND label CONTAINS 'Анна'")).firstMatch
        let down = app.buttons["Вниз"]
        for turn in 1 ... 12 {
            quote.tap()
            guard down.waitForExistence(timeout: 30) else { XCTFail("Туда не перешли, раз \(turn)"); return }
            down.tap()
            guard down.waitForNonExistence(timeout: 30) else { XCTFail("Назад не вернулись, раз \(turn)"); return }
        }
    }

    /// Переход по цитате в чате с фотографиями и видео.
    func testQuoteAmongMedia() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "chat"]
        app.launch()
        XCTAssertTrue(app.buttons["Прикрепить"].waitForExistence(timeout: 60))
        sleep(3)
        let quote = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Встретите нас' AND label CONTAINS 'Анна'")).allElementsBoundByIndex.last
        XCTAssertNotNil(quote, "Цитаты нет на экране")
        quote?.tap()
        XCTAssertTrue(app.buttons["Вниз"].waitForExistence(timeout: 30), "Цитата не привела к старому сообщению")
        XCTAssertTrue(app.buttons["Прикрепить"].waitForExistence(timeout: 30))
        shoot(app, "цитата среди фото")
        XCTAssertTrue(app.buttons.matching(NSPredicate(format: "label CONTAINS 'Пропущенный видеозвонок'")).firstMatch.exists, "Звонка нет в переписке")
    }

    /// Свои наборы: кодировщик, каталог из панели и набор целиком.
    func testPacks() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "maker"]
        app.launch()
        let report = app.staticTexts.matching(NSPredicate(format: "label CONTAINS 'верно' OR label CONTAINS 'НЕВЕРНО'")).firstMatch
        XCTAssertTrue(report.waitForExistence(timeout: 90))
        print("КОДИРОВЩИК: " + report.label)
        XCTAssertFalse(report.label.contains("НЕВЕРНО"), report.label)

        app.launchArguments = ["-demo", "YES", "-screen", "panel"]
        app.launch()
        let plus = app.buttons["Каталог стикеров"]
        XCTAssertTrue(plus.waitForExistence(timeout: 60))
        app.buttons["Стикеры: Наша дача"].tap()
        shoot(app, "свой набор в панели")
        plus.tap()
        let row = app.buttons.matching(NSPredicate(format: "label CONTAINS 'Наша дача' AND label CONTAINS 'Картинок'")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 30))
        shoot(app, "каталог")
        row.tap()
        XCTAssertTrue(app.buttons["Убрать у себя"].waitForExistence(timeout: 30))
        shoot(app, "набор")
        app.navigationBars["Набор"].buttons.element(boundBy: 0).tap()
        app.buttons.matching(NSPredicate(format: "label CONTAINS 'Кот и я'")).firstMatch.tap()
        XCTAssertTrue(app.buttons["Опубликовать"].waitForExistence(timeout: 30))
        shoot(app, "правка набора")
    }

    /// Клавиатура убирается свайпом каждый раз: по длинному чату, по короткому и по самому полю.
    func testKeyboardSwipe() {
        for screen in ["chat", "edited", "contact"] {
            let app = XCUIApplication()
            app.launchArguments = ["-demo", "YES", "-screen", screen]
            app.launch()
            let field = app.textFields["Сообщение"].exists ? app.textFields["Сообщение"] : app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == 'Сообщение' OR label == 'Сообщение'")).firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 60))
            for turn in 1 ... 4 {
                field.tap()
                XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 20), "Клавиатура не открылась: \(screen) \(turn)")
                sleep(1)
                let from = turn == 4 ? field.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.3)) : app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: turn == 3 ? 0.45 : 0.25))
                from.press(forDuration: 0.02, thenDragTo: from.withOffset(CGVector(dx: 4, dy: turn == 2 ? 45 : 110)))
                XCTAssertTrue(app.keyboards.firstMatch.waitForNonExistence(timeout: 10), "Клавиатура осталась: \(screen) \(turn)")
            }
        }
    }

    /// Раньше чат иногда замирал навсегда, когда клавиатура меняла высоту экрана, чаще всего сразу после открытия.
    func testKeyboardManyTimes() {
        for _ in 1 ... 8 {
            let app = XCUIApplication()
            app.launchArguments = ["-demo", "YES", "-screen", "chat"]
            app.launch()
            let field = app.descendants(matching: .any).matching(NSPredicate(format: "placeholderValue == 'Сообщение' OR label == 'Сообщение'")).firstMatch
            XCTAssertTrue(field.waitForExistence(timeout: 60))
            for turn in 1 ... 4 {
                field.tap()
                _ = app.keyboards.firstMatch.waitForExistence(timeout: 10)
                let from = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: turn % 3 == 0 ? 0.45 : 0.25))
                from.press(forDuration: 0.02, thenDragTo: from.withOffset(CGVector(dx: 4, dy: turn % 2 == 0 ? 45 : 110)))
            }
            print("СВАЙПЫ ПРОШЛИ")
        }
    }

    /// Длинная переписка листается вверх без скачков, цитата ведёт к далёкому сообщению, «Вниз» возвращает.
    func testLongChat() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "long"]
        app.launch()
        XCTAssertTrue(app.buttons["Прикрепить"].waitForExistence(timeout: 90))
        /// Одним снимком экрана: отдельный запрос к каждой строке занимает минуты.
        func numbers() -> [Int] {
            guard let root = try? app.snapshot() else { return [] }
            var found: Set<Int> = []
            func walk(_ item: XCUIElementSnapshot) {
                if item.frame.midY > 120, item.frame.midY < root.frame.height - 100, let text = item.label.components(separatedBy: "Сообщение номер ").dropFirst().last, let number = Int(text.prefix { $0.isNumber }) { found.insert(number) }
                item.children.forEach(walk)
            }
            walk(root)
            found.remove(30) // это цитата внизу чата
            return found.sorted()
        }
        var top = numbers().first ?? 0
        XCTAssertGreaterThan(top, 380, "Чат открылся не внизу")
        shoot(app, "длинный чат внизу")
        for turn in 1 ... 12 {
            let from = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.25))
            from.press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.75)), withVelocity: .slow, thenHoldForDuration: 0.3)
            let now = numbers().first ?? 0
            print("ЛИСТАЮ \(turn): \(top) \(now)")
            XCTAssertTrue(now <= top && now > top - 16, "Скачок: было \(top), стало \(now)")
            top = now
        }
        XCTAssertLessThan(top, 360, "Старые сообщения не добавились")
        shoot(app, "длинный чат выше")
        app.buttons["Вниз"].tap()
        XCTAssertTrue(app.buttons["Вниз"].waitForNonExistence(timeout: 30))
        XCTAssertGreaterThan(numbers().first ?? 0, 380, "Вниз не вернулись")
        app.buttons.matching(NSPredicate(format: "label CONTAINS 'Сообщение номер 30'")).allElementsBoundByIndex.last?.tap()
        sleep(3)
        shoot(app, "длинный чат цитата")
        XCTAssertTrue(app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'Сообщение номер 31'")).allElementsBoundByIndex.contains { $0.frame.midY > 100 && $0.frame.midY < app.frame.height }, "Цитата не привела к сообщению 30")
        app.buttons["Вниз"].tap()
        XCTAssertTrue(app.buttons["Вниз"].waitForNonExistence(timeout: 30))
    }

    /// Запись голосового: сдвиг влево отменяет, вверх закрепляет, отпускание отправляет.
    func testVoice() {
        let app = XCUIApplication()
        app.launchArguments = ["-demo", "YES", "-screen", "group"]
        app.launch()
        let mic = app.buttons["Записать голосовое сообщение"], stop = app.buttons["Остановить запись"], trash = app.buttons["Удалить запись"]
        XCTAssertTrue(mic.waitForExistence(timeout: 60))
        shoot(app, "группа")
        func drag(_ x: CGFloat, _ y: CGFloat) {
            let start = mic.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            start.press(forDuration: 2, thenDragTo: start.withOffset(CGVector(dx: x, dy: y)))
        }
        drag(-190, 0)
        XCTAssertTrue(mic.waitForExistence(timeout: 20))
        XCTAssertFalse(trash.exists, "Сдвиг влево не отменил запись")

        drag(0, -130)
        XCTAssertTrue(stop.waitForExistence(timeout: 20), "Сдвиг вверх не закрепил запись")
        shoot(app, "закреплена")
        stop.tap()
        XCTAssertTrue(app.buttons["Прослушать"].waitForExistence(timeout: 20))
        shoot(app, "готова")
        trash.tap()
        XCTAssertTrue(mic.waitForExistence(timeout: 20))

        mic.press(forDuration: 3)
        XCTAssertTrue(mic.waitForExistence(timeout: 20))
        XCTAssertFalse(trash.exists, "Отпускание не отправило запись")
    }

    private func shoot(_ app: XCUIApplication, _ name: String) {
        let picture = XCTAttachment(screenshot: app.screenshot())
        picture.name = name
        picture.lifetime = .keepAlways
        add(picture)
    }
}
