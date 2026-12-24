import Foundation
import XCTest
@testable import RyadomCore

final class CoreTests: XCTestCase {
    let token = String(repeating: "a2", count: 16)

    func testStickerNames() {
        XCTAssertEqual(StickerID(fileName: "ryadom-sticker.kot.v-shoke.webp"), StickerID(pack: "kot", id: "v-shoke"))
        XCTAssertEqual(StickerID(pack: "kot", id: "mur").fileName, "ryadom-sticker.kot.mur.webp")
        for bad in ["ryadom-sticker.kot.webp", "ryadom-sticker..mur.webp", "ryadom-sticker.kot.../x.webp", "ryadom-sticker.kot.a/b.webp", "ryadom-sticker.Kot.mur.webp",
                    "ryadom-sticker.kot.mur.png", "x.ryadom-sticker.kot.mur.webp", "ryadom-sticker.кот.mur.webp", "ryadom-sticker.kot.mur.webp\n"] {
            XCTAssertNil(StickerID(fileName: bad), bad)
        }
    }

    func testStickerCatalog() throws {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0 ..< 6 { root.deleteLastPathComponent() }
        root.appendPathComponent("stickers")
        let catalog = try XCTUnwrap(StickerCatalog.load(root))
        for pack in catalog.packs {
            XCTAssertNotNil(catalog.sticker(StickerID(pack: pack.id, id: pack.cover)))
            for sticker in pack.stickers {
                let id = StickerID(pack: pack.id, id: sticker.id)
                XCTAssertEqual(StickerID(fileName: id.fileName), id)
                for type in ["json", "webp"] { XCTAssertTrue(FileManager.default.fileExists(atPath: root.appendingPathComponent("packs/\(pack.id)/\(sticker.id).\(type)").path)) }
            }
        }
        for emoji in catalog.emoji.flatMap(\.items) {
            XCTAssertEqual(BigEmoji.parse(emoji.e), [emoji.e])
            XCTAssertTrue(FileManager.default.fileExists(atPath: root.appendingPathComponent("emoji/\(emoji.file).json").path))
        }
    }

    func testGifLinks() throws {
        let good = "GIF 498×280\nhttps://static2.klipy.com/a/b.webp"
        let link = try XCTUnwrap(GifLink(body: good))
        XCTAssertEqual([link.width, link.height], [498, 280])
        XCTAssertEqual(link.body, good)
        let odd = "GIF 1×4096\nhttps://static.klipy.com/a%20{b}.webp?x=1"
        XCTAssertEqual(GifLink(body: odd)?.body, odd)
        for bad in ["GIF 498×280\nhttps://static.klipy.com.evil.ru/a.webp", "GIF 498×280\nhttps://static.klipy.com@evil.ru/a.webp", "GIF 498×280\nhttp://static.klipy.com/a.webp",
                    "GIF 498×280\nhttps://static.klipy.com:8443/a.webp", "GIF 498×280\nhttps://static.klipy.com/a.mp4", "GIF 0×280\nhttps://static.klipy.com/a.webp",
                    good + "\nещё", good + "\n", good + " ", "GIF 498x280\nhttps://static.klipy.com/a.webp", "GIF 498×280\r\nhttps://static.klipy.com/a.webp",
                    "GIF 4097×280\nhttps://static.klipy.com/a.webp", "GIF 498×280×1\nhttps://static.klipy.com/a.webp", "GIF ٤×280\nhttps://static.klipy.com/a.webp",
                    "GIF 498×280\nhttps://evil.ru/https://static.klipy.com/a.webp", "GIF 498×280\nhttps://static3.klipy.com/a.webp", "GIF 498×280\nhttps://static.klipy.com\\@evil.ru/a.webp",
                    "GIF 498×280\nhttps://static.klipy.com/a?b.webp", "GIF 498×280\nhttps://static.klipy.com/" + String(repeating: "a", count: 1024) + ".webp"] {
            XCTAssertNil(GifLink(body: bad), bad)
        }
    }

    func testGifAnswer() throws {
        func file(_ name: String) -> String { #""\#(name)":{"webp":{"url":"https://static.klipy.com/\#(name).webp","width":100,"height":50,"size":1},"jpg":{"url":"x"}}"# }
        let page = try GifBase.read(Data("""
        {"result":true,"data":{"data":[{"slug":"a","title":"Кот","type":"gif","file":{\(file("hd")),\(file("sm"))}},{"type":"ad","content":1},
        {"slug":"b","type":"gif","file":{\(file("md")),"sm":{"jpg":{}}}},{"slug":"c","type":"gif","file":{}},{"slug":"d","type":"gif","file":{"hd":{"webp":{"url":"https://evil.ru/a.webp","width":1,"height":1}}}}],
        "current_page":1,"per_page":24,"has_next":true}}
        """.utf8))
        XCTAssertTrue(page.hasNext)
        XCTAssertEqual(page.gifs.map(\.id), ["a", "b"])
        XCTAssertEqual(page.gifs.map(\.small.url.lastPathComponent), ["sm.webp", "md.webp"])
        XCTAssertEqual(page.gifs.map(\.large.url.lastPathComponent), ["hd.webp", "md.webp"])
        XCTAssertEqual(GifBase.address(key: "k_1", page: 2, query: "кот + пёс&x=1")?.absoluteString,
                       "https://api.klipy.com/api/v1/k_1/gifs/search?q=%D0%BA%D0%BE%D1%82%20%2B%20%D0%BF%D1%91%D1%81%26x%3D1&page=2&per_page=24&locale=ru&content_filter=medium&format_filter=webp,jpg")
        XCTAssertNil(GifBase.address(key: "a/b", page: 1, query: ""))
    }

    func testServerClock() {
        defer { ServerClock.learn("Thu, 24 Dec 2026 23:00:00 GMT", at: Date(timeIntervalSince1970: 1_798_153_200)) }
        let real = Date(timeIntervalSince1970: 1_798_153_200) // 24 декабря 2026, 23:00 по Гринвичу
        ServerClock.learn("Thu, 24 Dec 2026 23:00:00 GMT", at: real.addingTimeInterval(-7200))
        XCTAssertEqual(ServerClock.offset, 7200)
        XCTAssertEqual(ServerClock.now.timeIntervalSinceNow, 7200, accuracy: 1)
        for broken in [nil, "", "вчера"] { ServerClock.learn(broken) }
        XCTAssertEqual(ServerClock.offset, 7200)
        ServerClock.learn("Thu, 24 Dec 2026 23:00:00 GMT", at: real.addingTimeInterval(59))
        XCTAssertEqual(ServerClock.offset, 0)
    }

    func testBigEmoji() {
        XCTAssertEqual(BigEmoji.parse(" 🔥 "), ["🔥"])
        XCTAssertEqual(BigEmoji.parse("❤🫶👨‍👩‍👧")?.count, 3)
        XCTAssertEqual(BigEmoji.key("❤️"), BigEmoji.key("❤"))
        for text in ["", "1", "12", "#", "а🔥", "🔥🔥🔥🔥", "©", "ok"] { XCTAssertNil(BigEmoji.parse(text), text) }
    }

    func testUsernames() {
        XCTAssertEqual(Username.clean(" @Marti_77 "), "marti_77")
        for bad in ["", "abc", "1abcd", "_abcd", "мама", "ma ma", "ma-ma", "@@marti", String(repeating: "a", count: 33)] { XCTAssertNil(Username.clean(bad), bad) }
    }

    func testInviteLinks() {
        let web = InviteLink("  https://chat.example.ru/i#t=\(token)\n")
        XCTAssertEqual(web?.server.absoluteString, "https://chat.example.ru")
        XCTAssertEqual(web?.token, token)
        XCTAssertEqual(web?.deepLink.flatMap { InviteLink($0.absoluteString) }, web)
        for bad in ["http://chat.example.ru/i#t=\(token)", "https://chat.example.ru/x#t=\(token)", "https://chat.example.ru/i#t=short",
                    "ryadom://invite?s=evil.com/x&t=\(token)", "ryadom://invite?s=a@evil.com&t=\(token)", "привет", ""] {
            XCTAssertNil(InviteLink(bad), bad)
        }
    }

    func testSafetyCodeIsSameForBoth() {
        let a = (user: "@a:x", key: "AAA"), b = (user: "@b:x", key: "BBB")
        let code = SafetyCode.make(a, b)
        XCTAssertEqual(code, SafetyCode.make(b, a))
        XCTAssertNotEqual(code, SafetyCode.make(a, (user: "@b:x", key: "BBC")))
        XCTAssertEqual(code, ["90936", "03124", "58499", "39340", "90546", "48280", "79807", "17760"]) // образец для Android
    }

    func testDaysToBirthday() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "Europe/Moscow")!
        let now = calendar.date(from: DateComponents(year: 2026, month: 12, day: 23, hour: 21))!
        for (day, month, left) in [(23, 12, 0), (24, 12, 1), (22, 12, 364), (1, 1, 9), (29, 2, 68)] {
            XCTAssertEqual(Birthday(day: day, month: month)?.daysLeft(from: now, calendar: calendar), left, "\(day).\(month)")
        }
    }

    func testPairingCodeDependsOnKeyAndClaim() {
        let a = DeviceKey().publicKey, b = DeviceKey().publicKey
        XCTAssertEqual(PairingCode.make(claimID: "x", publicKey: a), PairingCode.make(claimID: "x", publicKey: a))
        XCTAssertNotEqual(PairingCode.make(claimID: "x", publicKey: a) + PairingCode.make(claimID: "z", publicKey: a),
                          PairingCode.make(claimID: "x", publicKey: b) + PairingCode.make(claimID: "z", publicKey: b))
        XCTAssertEqual(PairingCode.make(claimID: "x", publicKey: a).count, 7)
    }

    func testBirthday() throws {
        XCTAssertEqual(Birthday("02-29")?.text, "02-29")
        XCTAssertEqual(Birthday("1960-03-08")?.year, 1960)
        for bad in ["1961-02-29", "13-01", "", "a-b", "1-2-3-4"] { XCTAssertNil(Birthday(bad), bad) }
        let member = try JSONDecoder().decode(Member.self, from: Data(#"{"userId":"u","displayName":"n","role":"member","birthday":""}"#.utf8))
        XCTAssertNil(member.birthday)
    }

    func testSignalRoundTrip() throws {
        let bodies: [CallSignal.Body] = [.offer(sdp: "v=0", video: true, restart: false), .answer(sdp: "v=1"),
                                         .candidates([.init(sdp: "c", line: 0, mid: "0")]), .camera(on: true), .camera(on: false), .hangup]
        for body in bodies {
            let s = CallSignal(callID: "id", device: "D", sentAt: Date(timeIntervalSince1970: 1_700_000_000), body: body)
            XCTAssertEqual(try JSONDecoder().decode(CallSignal.self, from: JSONEncoder().encode(s)), s)
        }
        // Договорённость с Android.
        let camera = try JSONDecoder().decode(CallSignal.self, from: Data(#"{"v":1,"call":"x","device":"d","ts":1,"type":"camera","on":true}"#.utf8))
        XCTAssertEqual(camera.body, .camera(on: true))
        XCTAssertThrowsError(try JSONDecoder().decode(CallSignal.self, from: Data(#"{"v":2,"call":"x","device":"d","ts":1,"type":"hangup"}"#.utf8)))
    }

    // MARK: Звонок

    let good = SignalSender(userID: "@b", deviceID: "B1", isTrusted: true)
    func signal(_ body: CallSignal.Body, device: String = "B1", call: String = "c") -> CallSignal { .init(callID: call, device: device, body: body) }
    func machine(_ d: CallMachine.Direction) -> CallMachine { .init(callID: "c", peer: "@b", ownDevice: "A1", direction: d) }
    func record(_ s: CallRecord.State, by: String? = nil) -> CallRecord { .init(id: "c", from: "@b", to: "@a", video: false, state: s, answeredBy: by) }
    let candidate = CallSignal.Candidate(sdp: "c", line: 0, mid: "0")

    func testOutgoingHappyPathAndReconnect() {
        var m = machine(.outgoing)
        XCTAssertEqual(m.handle(.signal(signal(.candidates([candidate])), good)), [])
        XCTAssertEqual(m.handle(.signal(signal(.answer(sdp: "s")), good)), [.applyAnswer(sdp: "s"), .addCandidates([candidate])])
        XCTAssertEqual(m.handle(.mediaConnected), [.cancelReconnectTimer, .connected])
        XCTAssertEqual(m.handle(.mediaDisconnected), [.startReconnectTimer, .restartICE])
        XCTAssertEqual(m.handle(.signal(signal(.answer(sdp: "s2")), good)), [.applyAnswer(sdp: "s2")])
        XCTAssertEqual(m.handle(.mediaConnected), [.cancelReconnectTimer, .connected])
        XCTAssertEqual(m.handle(.signal(signal(.hangup), good)), [.cancelReconnectTimer, .finish(.remote)])
        XCTAssertEqual(m.handle(.userEnded), [])
    }

    func testIncomingAnswerBeforeAndAfterOffer() {
        var m = machine(.incoming)
        XCTAssertEqual(m.handle(.userAnswered), [.claimAnswer])
        XCTAssertEqual(m.handle(.signal(signal(.offer(sdp: "o", video: false, restart: false)), good)), [.applyOffer(sdp: "o")])
        var n = machine(.incoming)
        XCTAssertEqual(n.handle(.signal(signal(.offer(sdp: "o", video: false, restart: false)), good)), [])
        XCTAssertEqual(n.handle(.signal(signal(.candidates([candidate])), good)), [])
        XCTAssertEqual(n.handle(.userAnswered), [.claimAnswer, .applyOffer(sdp: "o"), .addCandidates([candidate])])
        XCTAssertEqual(n.handle(.signal(signal(.offer(sdp: "o2", video: false, restart: true)), good)), [.applyOffer(sdp: "o2")])
    }

    func testCamera() {
        var m = machine(.incoming)
        XCTAssertEqual(m.handle(.signal(signal(.offer(sdp: "o", video: true, restart: false)), good)), [.peerCamera(true)])
        XCTAssertTrue(m.offersVideo)
        XCTAssertEqual(m.handle(.signal(signal(.camera(on: false)), good)), [.peerCamera(false)]) // передумал до ответа
        XCTAssertEqual(m.handle(.userAnswered), [.claimAnswer, .applyOffer(sdp: "o")])
        XCTAssertEqual(m.handle(.signal(signal(.camera(on: true)), good)), [.peerCamera(true)])
        XCTAssertEqual(m.handle(.signal(signal(.offer(sdp: "o2", video: false, restart: true)), good)), [.applyOffer(sdp: "o2")]) // восстановление связи камеру не трогает
        XCTAssertEqual(m.handle(.signal(signal(.camera(on: true)), SignalSender(userID: "@b", deviceID: "B1", isTrusted: false))), [])
        XCTAssertEqual(m.handle(.signal(signal(.camera(on: true), device: "B2"), SignalSender(userID: "@b", deviceID: "B2", isTrusted: true))), [])

        var late = machine(.incoming)
        XCTAssertEqual(late.handle(.userAnswered), [.claimAnswer])
        XCTAssertEqual(late.handle(.signal(signal(.offer(sdp: "o", video: true, restart: false)), good)), [.applyOffer(sdp: "o"), .peerCamera(true)])
        XCTAssertTrue(late.offersVideo)
    }

    func testImpostorsAreIgnored() {
        let bad = [SignalSender(userID: "@b", deviceID: "B1", isTrusted: false), SignalSender(userID: "@evil", deviceID: "B1", isTrusted: true),
                   SignalSender(userID: "@b", deviceID: "OTHER", isTrusted: true)]
        for sender in bad {
            var m = machine(.outgoing)
            XCTAssertEqual(m.handle(.signal(signal(.answer(sdp: "x")), sender)), [])
            XCTAssertEqual(m.phase, .ringing)
        }
        var m = machine(.outgoing)
        _ = m.handle(.signal(signal(.answer(sdp: "x")), good))
        let second = SignalSender(userID: "@b", deviceID: "B2", isTrusted: true)
        XCTAssertEqual(m.handle(.signal(signal(.hangup, device: "B2"), second)), [])
        XCTAssertEqual(m.handle(.signal(signal(.answer(sdp: "y"), device: "B2"), second)), [])
    }

    func testCancelDeclineElsewhere() {
        var m = machine(.incoming)
        XCTAssertEqual(m.handle(.server(record(.missed))).last, .finish(.missed))
        m = machine(.incoming)
        XCTAssertEqual(m.handle(.server(record(.answered, by: "A2"))).last, .finish(.elsewhere))
        m = machine(.incoming)
        _ = m.handle(.userAnswered)
        XCTAssertEqual(m.handle(.server(record(.answered, by: "A1"))), [])
        m = machine(.incoming)
        XCTAssertEqual(m.handle(.userEnded), [.sendHangup, .reportServer(.decline), .cancelReconnectTimer, .finish(.local)])
        m = machine(.outgoing)
        XCTAssertEqual(m.handle(.server(record(.declined))).last, .finish(.declined))
        m = machine(.outgoing)
        XCTAssertEqual(m.handle(.reconnectTimeout), [])
    }

    func testLastSeen() {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(identifier: "Europe/Moscow")!
        let now = calendar.date(from: DateComponents(year: 2026, month: 12, day: 24, hour: 21, minute: 30))!
        func text(_ ago: TimeInterval, isShort: Bool = false) -> String? { Seen(userId: "@a", online: false, lastSeen: Int64(now.timeIntervalSince1970 - ago)).text(now: now, calendar: calendar, isShort: isShort) }
        XCTAssertEqual(Seen(userId: "@a", online: true, lastSeen: 0).text(), "онлайн")
        XCTAssertNil(Seen(userId: "@a", online: false, lastSeen: 0).text())
        for (ago, expected) in [(-5.0, "только что"), (59, "только что"), (60, "1 минуту назад"), (180, "3 минуты назад"), (660, "11 минут назад"), (1320, "22 минуты назад"),
                                (3599, "59 минут назад"), (25800, "сегодня в 14:20"), (112_200, "вчера в 14:20"), (3 * 86400, "21 декабря"), (365 * 86400, "24 декабря 2025")] {
            XCTAssertEqual(text(ago), "был(а) в сети " + expected)
            XCTAssertEqual(text(ago, isShort: true), "был(а) " + expected)
        }
    }

    func testTextQuery() throws {
        XCTAssertNil(TextQuery(" "))
        XCTAssertNil(TextQuery("б"))
        let query = try XCTUnwrap(TextQuery("БИЛЕТ каз"))
        XCTAssertTrue(query.matches("В Казань взяли билеты"))
        XCTAssertFalse(query.matches("Билеты в Бостон"))
        let tree = try XCTUnwrap(TextQuery("елка"))
        let text = "🎄 Ёлка и ещё ёлка"
        XCTAssertEqual(tree.ranges(in: text).map { String(text[$0]) }, ["Ёлка", "ёлка"])
        let long = String(repeating: "слово ", count: 20) + "билеты\nв Казань"
        XCTAssertTrue(try XCTUnwrap(TextQuery("билет")).excerpt(of: long).hasPrefix("…"))
        XCTAssertTrue(try XCTUnwrap(TextQuery("билет")).excerpt(of: long).contains("билеты в Казань"))
    }

    func testMentions() {
        let samples: [String: [String]] = [
            "@marti_77": ["marti_77"], "Напиши @Marti_77.": ["marti_77"], "(@marti_77: привет)": ["marti_77"], "@anna1, @boris и@vika": ["anna1", "boris"],
            "mail@site.ru": [], "@site.ru": [], "@marti:chat.example.com": [], "@abc": [], "@77marti": [], "t.me/@marti_77": [], "@@marti_77": [],
            "привет\n@marti_77": ["marti_77"], "@marti_77привет": ["marti_77"], "@": [], "@marti_77 @marti_77": ["marti_77", "marti_77"],
        ]
        for (text, names) in samples { XCTAssertEqual(Mentions.find(in: text).map(\.name), names, text) }
        let text = "Это @Marti_77!"
        XCTAssertEqual(Mentions.find(in: text).map { String(text[$0.range]) }, ["@Marti_77"])
    }

    func testContactCard() throws {
        func person(_ name: String, _ short: String?) throws -> Member {
            try JSONDecoder().decode(Member.self, from: JSONEncoder().encode(["userId": "@u1:example.com", "displayName": name, "username": short]))
        }
        for name in ["Марти", "Кот (@fake_name)", "A & <b>\"Б\"", "&lt;"] {
            let card = try XCTUnwrap(ContactCard(person(name, "marti_77")))
            XCTAssertEqual(ContactCard(body: card.body, html: card.html), card, name)
        }
        let card = try XCTUnwrap(ContactCard(person("Марти", "marti_77")))
        XCTAssertEqual(card.body, "Контакт: Марти (@marti_77)")
        XCTAssertEqual(card.html, #"<a href="https://matrix.to/#/@u1:example.com">Марти</a>"#)
        let quoted = try XCTUnwrap(ContactCard(person("Кот \"Б\"\u{00A0}В", "marti_77")))
        XCTAssertEqual(ContactCard(body: quoted.body, html: #"<a href="https://matrix.to/#/@u1:example.com">Кот "Б"&nbsp;В</a>"#), quoted)
        XCTAssertNil(ContactCard(body: card.body, html: card.html + "<b></b></a>"))
        XCTAssertNil(try ContactCard(person("Марти", nil)))
        XCTAssertNil(ContactCard(body: card.body, html: nil))
        XCTAssertNil(ContactCard(body: card.body, html: card.html + " "))
        XCTAssertNil(ContactCard(body: "Контакт: Анна (@marti_77)", html: card.html))
        XCTAssertNil(ContactCard(body: "Контакт: Марти (@Marti_77)", html: card.html))
        XCTAssertNil(ContactCard(body: "Контакт:  (@marti_77)", html: card.html))
        XCTAssertNil(ContactCard(body: "Смотри, " + card.body, html: card.html))
    }

    func testSearchMatches() throws {
        let anna = try JSONDecoder().decode(Member.self, from: Data(#"{"userId":"@a","displayName":"Анна Соколова","username":"anna_sokolova"}"#.utf8))
        let plain = try JSONDecoder().decode(Member.self, from: Data(#"{"userId":"@b","displayName":"Нина"}"#.utf8))
        for query in ["", "сокол", "SOKOL", "@anna", "@SOKO", " анна ", "@"] { XCTAssertTrue(anna.matches(query), query) }
        for query in ["@анна", "борис", "@nina"] { XCTAssertFalse(anna.matches(query), query) }
        XCTAssertTrue(plain.matches("ни"))
        XCTAssertFalse(plain.matches("@"))
    }

    func testInvitedChain() throws {
        let people = try JSONDecoder().decode([Member].self, from: Data("""
        [{"userId":"@a","displayName":"А"},{"userId":"@b","displayName":"Б","invitedBy":"@a"},{"userId":"@c","displayName":"В","invitedBy":"@b"},
         {"userId":"@d","displayName":"Г","invitedBy":"@x"},{"userId":"@e","displayName":"Д","invitedBy":"@c"}]
        """.utf8))
        XCTAssertEqual(Member.invited(by: "@a", among: people).map(\.userId), ["@b", "@c", "@e"])
        XCTAssertEqual(Member.invited(by: "@e", among: people), [])
    }

    func testCallsAmongMessages() {
        func at(_ minute: Double) -> Date { Date(timeIntervalSince1970: minute * 60) }
        func call(_ minute: Double, _ direction: CallMachine.Direction = .outgoing, talked: Double? = nil, _ reason: CallMachine.EndReason = .local, video: Bool = false) -> CallHistoryItem {
            .init(id: "\(minute)", peer: "@a", direction: direction, startedAt: at(minute), duration: talked, reason: reason, isVideo: video)
        }
        func places(_ calls: [CallHistoryItem], _ minutes: [Double], isWhole: Bool) -> [String] {
            CallHistoryItem.places(of: calls, among: minutes.map(at), isWhole: isWhole).map { "\($0.before):\($0.call.id)" }
        }
        let calls = [call(40), call(25), call(5), call(20)] // в истории новые сверху, но порядок не важен
        XCTAssertEqual(places(calls, [10, 20, 30], isWhole: true), ["0:5.0", "2:20.0", "2:25.0", "3:40.0"])
        XCTAssertEqual(places(calls, [10, 20, 30], isWhole: false), ["2:20.0", "2:25.0", "3:40.0"])
        XCTAssertEqual(places(calls, [], isWhole: false), [])
        XCTAssertEqual(places(calls, [], isWhole: true).count, 4)

        XCTAssertEqual(call(1, talked: 60).title, "Исходящий звонок")
        XCTAssertEqual(call(1, .incoming, talked: 60, .remote, video: true).title, "Входящий видеозвонок")
        XCTAssertEqual(call(1, .incoming, .missed).title, "Пропущенный звонок")
        XCTAssertEqual(call(1).title, "Отменённый звонок")
        XCTAssertEqual(call(1, .incoming).title, "Отклонённый звонок")
        XCTAssertEqual(call(1, .outgoing, .missed, video: true).title, "Видеозвонок без ответа")
    }

    func testSharedStickers() throws {
        let data = Data("abc".utf8), good = StickerID(pack: "u-0123456789abcdef", id: "ba7816bf8f01cfea")
        XCTAssertTrue(good.isShared)
        XCTAssertTrue(good.isImage(data))
        XCTAssertFalse(good.isImage(data + [0]))
        XCTAssertEqual(StickerID(fileName: good.fileName), good)
        for (pack, id) in [("kot", "ba7816bf8f01cfea"), ("u-0123456789abcde", good.id), ("u-0123456789abcdeg", good.id), (good.pack, "mur"), ("u-..", good.id)] {
            XCTAssertFalse(StickerID(pack: pack, id: id).isShared, pack + " " + id)
        }
        let pack = try JSONDecoder().decode(SharedPack.self, from: Data(#"{"id":"u-0123456789abcdef","title":"Дача","cover":"","count":0,"revision":1,"published":false,"isMine":true,"isAdded":false,"canDelete":true}"#.utf8))
        XCTAssertEqual(pack.items, [])
        XCTAssertNil(pack.author)
    }
}
