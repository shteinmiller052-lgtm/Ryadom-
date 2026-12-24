#if DEBUG
import RyadomCore
import RyadomMatrix
import SwiftUI

/// Выдуманный круг для снимков экранов: `-demo YES -screen profile` при запуске. Только в отладочной сборке.
enum Demo {
    static let isOn = UserDefaults.standard.bool(forKey: "demo")

    static let screen = UserDefaults.standard.string(forKey: "screen") ?? ""

    /// Экраны, до которых иначе пришлось бы дойти пальцем.
    @MainActor @ViewBuilder static var detail: some View {
        NavigationStack {
            switch screen {
            case "profile": ProfileScreen(member: members[1])
            case "profile2": ProfileScreen(member: members[4])
            case "admin": ProfileScreen(member: members[3])
            case "safety": SafetyScreen(member: members[1])
            case "me": MyProfileScreen()
            case "username": UsernameScreen(isFirst: true)
            case "everyone": EveryoneScreen()
            case "about": AboutScreen()
            case "newcomers": ChatScreen(roomID: "!group")
            case "intruder": ChatScreen(roomID: "!liza")
            case "remove": RemoveSheet(member: members[1]) {}
            case "emoji0": EmojiCheck(page: 0)
            case "emoji1": EmojiCheck(page: 1)
            case "stickers", "panel": ChatScreen(roomID: "!stickers")
            case "panelemoji", "panelovoshi": ChatScreen(roomID: "!stickers")
            case "edited", "editedbig": ChatScreen(roomID: "!edited")
            case "media": MediaScreen(rooms: ["!anna"])
            case "contact": ChatScreen(roomID: "!contact")
            case "reactions": ReactionSheet { _ in }
            case "stranger": ChatScreen(roomID: "!stranger")
            case "maker": Text(makerReport).padding()
            case "catalog": CatalogSheet()
            case "pack": NavigationStack { PackScreen(id: "u-00000000000000aa") }
            case "packeditor": NavigationStack { PackEditor(id: "u-00000000000000bb") {} }
            case "crop": CropScreen(image: photo) { _ in }
            case "attach": AttachSheet(draft: draft) { _, _ in }
            case "appearance": AppearanceScreen()
            case "invite": InviteSheet()
            case "groupinfo": GroupScreen(roomID: "!group")
            case "newgroup": NewGroupScreen {}
            default: NotificationCheckScreen()
            }
        }
    }
    static let hasDetail = ["profile", "maker", "catalog", "pack", "packeditor", "admin", "profile2", "safety", "me", "username", "everyone", "stranger", "about", "remove", "newcomers", "intruder", "emoji0", "emoji1", "stickers", "panel", "panelemoji", "panelovoshi", "edited", "editedbig", "media", "contact", "reactions", "crop", "attach", "appearance", "invite", "groupinfo", "newgroup", "notifications"].contains(screen)

    @MainActor private static let draft: AttachDraft = {
        let draft = AttachDraft()
        draft.add(photo: photo.pngData() ?? Data())
        return draft
    }()

    private static func decode<T: Decodable>(_ json: String) -> T { try! JSONDecoder().decode(T.self, from: Data(json.utf8)) }
    private static func ago(_ minutes: Double) -> Date { Date(timeIntervalSinceNow: -minutes * 60) }
    private static func birthday(in days: Int) -> String {
        let date = Calendar.current.dateComponents([.month, .day], from: .now + Double(days) * 86400)
        return String(format: "%02d-%02d", date.month ?? 1, date.day ?? 1)
    }

    static let me: Me = decode(#"{"userId":"@misha","displayName":"Миша","role":"admin","deviceId":"D","familyName":"рядом","canRename":true,"canInvite":true,"canStickers":true,"username":"misha"}"#)
    static let members: [Member] = decode("""
    [{"userId":"@misha","displayName":"Миша","role":"admin","birthday":"1990-05-02"},
     {"userId":"@anna","displayName":"Анна Соколова","role":"member","username":"anna_sokolova","birthday":"1988-03-14"},
     {"userId":"@liza","displayName":"Лиза Орлова","role":"member","birthday":"\(birthday(in: 12))"},
     {"userId":"@viktor","displayName":"Виктор Ильич","role":"admin","birthday":"08-19"},
     {"userId":"@nina","displayName":"Нина Белова","role":"member","birthday":"1951-\(birthday(in: 7))"},
     {"userId":"@oleg","displayName":"Олег Крылов","role":"member","birthday":"11-03"}]
    """)
    static let claims: [PendingClaim] = screen == "claim" ? decode("""
    [{"id":"c1","displayName":"Марк Левин","publicKey":"AAAA","deviceModel":"iPhone16,1","ip":"203.0.113.7","createdAt":\(Int(Date.now.timeIntervalSince1970)),"newDevice":false,"chosenName":"Марк Левин","note":"коллега Марк"}]
    """) : []

    static let chats: [ChatSummary] = [
        .init(sample: "!anna", peer: "@anna", preview: "Вы: Конечно! Уже считаем дни", date: ago(4), isFavourite: true),
        .init(sample: "!liza", peer: "@liza", preview: "Ключи у соседки, если что", date: ago(31), unread: 3),
        .init(sample: "!group", peer: nil, preview: "Голосовое сообщение", date: ago(52), group: "Новый год", size: 5, sender: "@nina"),
        .init(sample: "!viktor", peer: "@viktor", preview: "Вы: Завтра наберу после обеда, расскажу всё по порядку", date: ago(96)),
        .init(sample: "!oleg", peer: "@oleg", preview: "Кофе спасает", date: ago(60 * 26), unread: 1),
        .init(sample: "!nina", peer: "@nina", preview: "Спасибо, дорогие мои", date: ago(60 * 24 * 5)),
    ] + (screen == "stranger" ? [.init(sample: "!stranger", peer: "@denis", preview: "Привет! Это Денис с дачи", date: ago(1), unread: 1)] : [])
        + (["stickers", "panel", "panelemoji", "panelovoshi"].contains(screen) ? [.init(sample: "!stickers", peer: "@liza", preview: "😻 Стикер", date: ago(1))] : [])
        + (screen.hasPrefix("edited") ? [.init(sample: "!edited", peer: "@liza", preview: "Проверка", date: ago(1))] : [])
    static let seen: [String: Seen] = ["@anna": .init(userId: "@anna", online: true, lastSeen: 1), "@liza": .init(userId: "@liza", online: false, lastSeen: Int64(Date.now.timeIntervalSince1970) - 320)]
    /// Кого «находит» поиск по короткому имени.
    static let stranger: Member = decode(#"{"userId":"@marta","displayName":"Марта Лис","username":"marti_77"}"#)
    static let strangers: [Member] = decode(#"[{"userId":"@denis","displayName":"Денис Громов","username":"denis_gromov"}]"#)

    static let group = GroupInfo(id: "!group", name: "Новый год", people: [
        .init(id: "@misha", isAdmin: true, isWaiting: false, isBelowMe: false), .init(id: "@anna", isAdmin: true, isWaiting: false, isBelowMe: true),
        .init(id: "@liza", isAdmin: false, isWaiting: false, isBelowMe: true), .init(id: "@nina", isAdmin: false, isWaiting: false, isBelowMe: true),
        .init(id: "@oleg", isAdmin: false, isWaiting: true, isBelowMe: true),
    ], canManage: true)

    private static func wave(_ seed: Double) -> [Float] { (0 ..< 100).map { Float(0.12 + 0.88 * abs(sin(Double($0) * seed) * cos(Double($0) * 0.13))) } }

    static func messages(in room: String) -> [ChatMessage] { room == "!group" ? groupMessages : room == "!stickers" ? stickerMessages : room == "!edited" ? editedMessages : room == "!contact" ? contactMessages : messages }

    /// Карточки, @имена и ответ на далёкое сообщение.
    private static let contactMessages: [ChatMessage] = {
        var list = [ChatMessage(sample: "k0", from: "@liza", isOwn: false, "Адрес дачи: Лесная, 14, зелёные ворота", date: ago(300))]
        for i in 1 ... 24 { list.append(.init(sample: "k\(i)", from: i % 3 == 0 ? "@liza" : "@misha", isOwn: i % 3 != 0, "Сообщение номер \(i)", date: ago(280 - Double(i)))) }
        let card = ContactCard(stranger)!
        list.append(.init(sample: "c1", from: "@liza", isOwn: false, card.body, date: ago(12), contact: card))
        list.append(.init(sample: "c2", from: "@misha", isOwn: true, "Спасибо! Напишу @marti_77, а почта у неё marta@example.com", date: ago(10)))
        list.append(.init(sample: "c3", from: "@misha", isOwn: true, card.body, date: ago(8), reactions: [.init(sample: "👍")], contact: card))
        list.append(.init(sample: "c4", from: "@liza", isOwn: false, "Да, всё верно", date: ago(3), quote: .init(sampleFrom: "@liza", "Адрес дачи: Лесная, 14, зелёные ворота", of: "$k0")))
        return list
    }()

    private static func sticker(_ pack: String, _ id: String) -> Attachment { .init(sample: .photo, "ryadom-sticker.\(pack).\(id).webp", size: 9000, width: 512, height: 512) }
    private static let stickerMessages: [ChatMessage] = [
        .init(sample: "s1", from: "@liza", isOwn: false, "", date: ago(30), reactions: [.init(sample: "🔥", isMine: true)], attachment: sticker("kot", "mur")),
        .init(sample: "s2", from: "@misha", isOwn: true, "🫶", date: ago(20)),
        .init(sample: "s3", from: "@liza", isOwn: false, "🔥😂🫩", date: ago(10)),
        .init(sample: "s4", from: "@misha", isOwn: true, "", date: ago(4), quote: .init(sampleFrom: "@liza", "😻 Стикер"), attachment: sticker("ryadom", "s-novym-godom")),
    ]

    /// Подпись «изменено», время и реакции не должны наезжать на текст ни при какой длине.
    private static let editedMessages: [ChatMessage] = {
        let many = ["❤️", "👍", "😂", "😮", "🔥", "🫶", "😭", "👏", "🎉"].map { ChatMessage.Reaction(sample: $0, count: 12, isMine: $0 == "🔥") }
        let rows: [(text: String, reactions: [ChatMessage.Reaction])] = [
            ("Да", []), ("У тебя такой же шифр есть", []), ("У тебя такой же шифр есть там", []), ("Вот нашими двумя ключами всё шифруется", []),
            ("У тебя такой же шифр есть", [.init(sample: "❤️")]), ("Много реакций", many),
        ]
        var result: [ChatMessage] = []
        for own in [false, true] {
            for (i, row) in rows.enumerated() {
                result.append(ChatMessage(sample: "e\(own)\(i)", from: own ? "@misha" : "@liza", isOwn: own, row.text, date: ago(20), reactions: row.reactions, isEdited: true))
            }
        }
        return result
    }()

    private static let groupMessages: [ChatMessage] = [
        .init(sample: "g1", from: "@misha", .created, date: ago(200)),
        .init(sample: "g2", from: "@misha", .added("@anna"), date: ago(199)),
        .init(sample: "g3", from: "@misha", .added("@liza"), date: ago(199)),
        .init(sample: "g4", from: "@misha", isOwn: true, "Собираемся тридцать первого у нас. Кто что готовит?", date: ago(190)),
        .init(sample: "g5", from: "@anna", isOwn: false, "С меня пироги", date: ago(120), reactions: [.init(sample: "❤️", count: 3, isMine: true)]),
        .init(sample: "g6", from: "@liza", isOwn: false, "А я привезу мандарины", date: ago(118)),
        .init(sample: "g7", from: "@liza", isOwn: false, "И гирлянду!", date: ago(117)),
        .init(sample: "g8", from: "@misha", .admin("@anna", isOn: true), date: ago(100)),
        .init(sample: "g9", from: "@misha", isOwn: true, "Голосовое сообщение", date: ago(60), attachment: .init(sample: .voice, "own.m4a", size: 50000, duration: 7, waveform: wave(0.7))),
        .init(sample: "g10", from: "@nina", isOwn: false, "Голосовое сообщение", date: ago(52), attachment: .init(sample: .voice, "nina.m4a", size: 90000, duration: 34, waveform: wave(0.45))),
    ]

    static let messages: [ChatMessage] = [
        .init(sample: "1", from: "@anna", isOwn: false, "Как вы там? У нас минус двадцать", date: ago(60 * 25)),
        .init(sample: "2", from: "@misha", isOwn: true, "Замело по самые окна. Чистим!", date: ago(60 * 24.5), reactions: [.init(sample: "😮")]),
        .init(sample: "3", from: "@anna", isOwn: false, "Ничего себе! А у нас только дождь", date: ago(40)),
        .init(sample: "4", from: "@anna", isOwn: false, "Мы взяли билеты: вылетаем из Бостона первого вечером, с пересадкой, и второго утром уже будем в Казани.", date: ago(39), reactions: [.init(sample: "❤️", isMine: true), .init(sample: "👍", count: 2)]),
        .init(sample: "5", from: "@anna", isOwn: false, "Встретите нас?", date: ago(38), isEdited: true),
        .init(sample: "v", from: "@misha", isOwn: true, "Видео", date: ago(30), attachment: .init(sample: .video, "b.mp4", size: 9_000_000, width: 1280, height: 720, duration: 34)),
        .init(sample: "f", from: "@anna", isOwn: false, "Билеты", date: ago(20), attachment: .init(sample: .file, "Билеты Бостон Казань.pdf", size: 418_000)),
        .init(sample: "p", from: "@anna", isOwn: false, "Вид из нашего окна", date: ago(18), attachment: .init(sample: .photo, "a.jpg", size: 1_200_000, width: 1600, height: 1200, caption: "Вид из нашего окна")),
        .init(sample: "6", from: "@misha", isOwn: true, "Конечно! Уже считаем дни", date: ago(5), quote: .init(sampleFrom: "@anna", "Встретите нас?", of: "$5"), reactions: [.init(sample: "❤️")]),
        .init(sample: "7", from: "@misha", isOwn: true, "Папа греет машину", date: ago(4), status: .sent),
    ]

    /// Набор из каталога и свой черновик. Картинки берутся из встроенного набора.
    static let packs: MyPacks = {
        func items(_ from: Int, _ count: Int) -> [SharedPack.Item] { (from ..< from + count).map { .init(id: String(format: "%016x", $0), emoji: "😀") } }
        return MyPacks(added: [.init(id: "u-00000000000000aa", title: "Наша дача", stickers: items(0, 8), published: true, isMine: false, isAdded: true)],
                       own: [.init(id: "u-00000000000000bb", title: "Кот и я", stickers: items(8, 5), published: false, isMine: true, isAdded: false)])
    }()
    static func sticker(for id: StickerID) -> StickerID {
        let all = StickerCatalog.shared?.packs.flatMap { pack in pack.stickers.map { StickerID(pack: pack.id, id: $0.id) } } ?? []
        return all.isEmpty ? id : all[(Int(id.id, radix: 16) ?? 0) % all.count]
    }
    /// Проверяет сам кодировщик: снимок с прозрачным краем и пёстрый шум.
    static var makerReport: String {
        let noise = UIGraphicsImageRenderer(size: .init(width: 700, height: 700)).image { context in
            for x in stride(from: 0, to: 700, by: 4) { for y in stride(from: 0, to: 700, by: 4) {
                UIColor(hue: .random(in: 0 ... 1), saturation: 1, brightness: .random(in: 0 ... 1), alpha: .random(in: 0 ... 1)).setFill()
                context.fill(CGRect(x: x, y: y, width: 4, height: 4))
            } }
        }
        return [photo, noise].map { image in
            do {
                let made = try StickerMaker.make(image.pngData() ?? Data())
                let back = UIImage(data: made)?.cgImage
                let hasMeta = made.range(of: Data("EXIF".utf8)) != nil || made.range(of: Data("XMP ".utf8)) != nil
                return back?.width == 512 && back?.height == 512 && made.count <= StickerMaker.limit && !hasMeta ? "верно \(made.count / 1024) КБ" : "НЕВЕРНО \(made.count)"
            } catch { return image === noise ? "отказ: \(error.localizedDescription)" : "НЕВЕРНО" }
        }.joined(separator: "; ")
    }

    static let calls: [CallHistoryItem] = [
        .init(id: "1", peer: "@anna", direction: .outgoing, startedAt: ago(50), duration: 754, reason: .local),
        .init(id: "4", peer: "@anna", direction: .incoming, startedAt: ago(26), duration: nil, reason: .missed, isVideo: true),
        .init(id: "2", peer: "@viktor", direction: .incoming, startedAt: ago(60 * 7), duration: nil, reason: .missed),
        .init(id: "3", peer: "@nina", direction: .incoming, startedAt: ago(60 * 27), duration: 92, reason: .remote),
    ]

    /// Нарисованный пейзаж вместо чьего-либо портрета.
    static var photo: UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        return UIGraphicsImageRenderer(size: CGSize(width: 960, height: 960), format: format).image { context in
            let cg = context.cgContext
            UIColor(red: 0.98, green: 0.80, blue: 0.62, alpha: 1).setFill()
            cg.fill(CGRect(x: 0, y: 0, width: 960, height: 960))
            UIColor(red: 1, green: 0.95, blue: 0.80, alpha: 1).setFill()
            cg.fillEllipse(in: CGRect(x: 560, y: 180, width: 190, height: 190))
            for (y, color) in [(480.0, UIColor(red: 0.55, green: 0.62, blue: 0.75, alpha: 1)), (640.0, UIColor(red: 0.29, green: 0.40, blue: 0.55, alpha: 1))] {
                color.setFill()
                cg.move(to: CGPoint(x: 0, y: y + 120))
                cg.addLine(to: CGPoint(x: 300, y: y - 90))
                cg.addLine(to: CGPoint(x: 520, y: y + 80))
                cg.addLine(to: CGPoint(x: 760, y: y - 40))
                cg.addLine(to: CGPoint(x: 960, y: y + 110))
                cg.addLine(to: CGPoint(x: 960, y: 960))
                cg.addLine(to: CGPoint(x: 0, y: 960))
                cg.fillPath()
            }
        }
    }
}
#endif
