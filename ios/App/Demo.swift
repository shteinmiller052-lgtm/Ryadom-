#if DEBUG
import RyadomCore
import RyadomMatrix
import SwiftUI
import WebRTC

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
            case "panelemoji", "panelovoshi", "panelgif": ChatScreen(roomID: "!stickers")
            case "edited", "editedbig": ChatScreen(roomID: "!edited")
            case "gifs": ChatScreen(roomID: "!gifs")
            case "media": MediaScreen(rooms: ["!anna"])
            case "contact": ChatScreen(roomID: "!contact")
            case "long": ChatScreen(roomID: "!long")
            case "reactions": ReactionSheet { _ in }
            case "stranger": ChatScreen(roomID: "!stranger")
            case "maker": Text(makerReport).padding()
            case "catalog": CatalogSheet()
            case "pack": NavigationStack { PackScreen(id: "u-00000000000000aa") }
            case "packeditor": NavigationStack { PackEditor(id: "u-00000000000000bb") {} }
            case "frames": DemoFrames()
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
    static let hasDetail = ["profile", "maker", "catalog", "pack", "packeditor", "admin", "profile2", "safety", "me", "username", "everyone", "stranger", "about", "remove", "newcomers", "intruder", "emoji0", "emoji1", "stickers", "panel", "panelemoji", "panelovoshi", "panelgif", "gifs", "edited", "editedbig", "media", "contact", "long", "reactions", "frames", "crop", "attach", "appearance", "invite", "groupinfo", "newgroup", "notifications"].contains(screen)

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

    static let me: Me = decode(#"{"userId":"@misha","displayName":"Миша","role":"admin","deviceId":"D","familyName":"рядом","canRename":true,"canInvite":true,"canStickers":true,"canGifs":true,"username":"misha"}"#)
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
        + (["stickers", "panel", "panelemoji", "panelovoshi", "panelgif"].contains(screen) ? [.init(sample: "!stickers", peer: "@liza", preview: "😻 Стикер", date: ago(1))] : [])
        + (screen == "gifs" ? [.init(sample: "!gifs", peer: "@liza", preview: "GIF", date: ago(1))] : [])
        + (screen == "long" ? [.init(sample: "!long", peer: "@liza", preview: "Сообщение номер 400", date: ago(1))] : [])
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

    static func messages(in room: String) -> [ChatMessage] { room == "!group" ? groupMessages : room == "!stickers" ? stickerMessages : room == "!gifs" ? gifMessages : room == "!edited" ? editedMessages : room == "!contact" ? contactMessages : room == "!long" ? longMessages : messages }

    private static let longMessages: [ChatMessage] = (1 ... 400).map { (i: Int) -> ChatMessage in
        let isOwn = i % 3 != 0
        let text = "Сообщение номер \(i)" + String(repeating: ". Ещё немного текста", count: i % 7)
        let quote: ChatMessage.Quote? = i == 398 ? .init(sampleFrom: "@liza", "Сообщение номер 30", of: "$l30") : nil
        let minutes = Double(410 - i) * 30
        return ChatMessage(sample: "l\(i)", from: isOwn ? "@misha" : "@liza", isOwn: isOwn, text, date: ago(minutes), quote: quote)
    }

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

    private static func gif(_ name: String, _ width: Int = 200, _ height: Int = 140) -> GifLink { GifLink(width: width, height: height, address: "https://static.klipy.com/\(name).webp")! }
    static let gifs: [Gif] = (1 ... 9).map { Gif(id: "g\($0)", title: "мяч \($0)", small: gif("a\($0)"), large: gif("b\($0)")) }
    private static let gifMessages: [ChatMessage] = [
        .init(sample: "g1", from: "@liza", isOwn: false, "GIF", date: ago(9), reactions: [.init(sample: "😂", isMine: true)], gif: gif("a")),
        .init(sample: "g2", from: "@misha", isOwn: true, "GIF", date: ago(6), quote: .init(sampleFrom: "@liza", "GIF"), gif: gif("none")),
        .init(sample: "g3", from: "@liza", isOwn: false, "Мяч укатился!", date: ago(4)),
    ]
    /// Восемь кадров с номерами, чтобы на снимке было видно и движение, и чистые края.
    static let gifData = Data(base64Encoded: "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")!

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

private nonisolated(unsafe) let stallFrames = UnsafeMutablePointer<UnsafeMutableRawPointer?>.allocate(capacity: 400)
private nonisolated(unsafe) var stallFile: Int32 = -1
private nonisolated(unsafe) var stallDepth: Int32 = 0
private nonisolated(unsafe) var lastBeat = Date()

/// Если главный поток занят дольше шести секунд, пишет в файл, чем именно. Снаружи снять стек зависшего симулятора не удаётся.
enum StallWatch {
    @MainActor static func start() {
        guard stallFile < 0 else { return }
        let path = NSTemporaryDirectory() + "stall-\(Int(Date().timeIntervalSince1970)).txt"
        stallFile = open(path, O_CREAT | O_WRONLY | O_APPEND, 0o644)
        _ = backtrace(stallFrames, 1) // первый вызов загружает библиотеку, в обработчике это опасно
        // Обработчик выполняется на самом главном потоке. Имена функций ищет уже наш поток: поиск берёт замки, которые главный мог держать.
        signal(SIGUSR2) { _ in stallDepth = backtrace(stallFrames, 400) }
        let main = pthread_self()
        Timer.scheduledTimer(withTimeInterval: 0.5, repeats: true) { _ in lastBeat = Date() }
        Thread.detachNewThread {
            var left = 12, total = 120
            while total > 0 {
                Thread.sleep(forTimeInterval: 0.4)
                guard Date().timeIntervalSince(lastBeat) > 6 else {
                    if left < 12 { _ = "=== отпустило\n".withCString { write(stallFile, $0, strlen($0)) } }
                    left = 12
                    continue
                }
                guard left > 0 || Int(Date().timeIntervalSince(lastBeat)) % 20 == 0 else { continue }
                let line = "=== \(Date()), стоит \(Int(Date().timeIntervalSince(lastBeat))) с\n"
                _ = line.withCString { write(stallFile, $0, strlen($0)) }
                stallDepth = 0
                pthread_kill(main, SIGUSR2)
                Thread.sleep(forTimeInterval: 0.2)
                backtrace_symbols_fd(stallFrames, stallDepth, stallFile)
                left -= 1
                total -= 1
            }
        }
    }
}

/// Движущаяся картинка вместо собеседника: верх красный, слева зелёная полоса, белый квадрат едет вниз. Кадр лежит на боку, как с датчика.
final class DemoVideo: NSObject {
    static let shared = DemoVideo()
    private let source = CallMedia.factory.videoSource()
    private lazy var capturer = RTCVideoCapturer(delegate: source)
    private(set) lazy var track = CallMedia.factory.videoTrack(with: source, trackId: "demo")
    private var timer: Timer?
    private var step = 0

    override private init() {
        super.init()
        timer = Timer.scheduledTimer(withTimeInterval: 1.0 / 8, repeats: true) { [weak self] _ in self?.send() }
    }

    private func send() {
        step += 1
        let width = 320, height = 180 // после поворота на 90° по часовой: 180 на 320
        let buffer = RTCMutableI420Buffer(width: Int32(width), height: Int32(height))
        for y in 0 ..< height {
            for x in 0 ..< width {
                // Точка на прямом кадре: вправо идёт height - 1 - y, вниз идёт x.
                let right = height - 1 - y, down = x
                let isSquare = abs(right - 90) < 20 && abs(down - (70 + step * 4 % 200)) < 20
                let color: (UInt8, UInt8, UInt8) = isSquare ? (235, 128, 128) : down < 45 ? (81, 90, 240) : right < 25 ? (145, 54, 34) : (70, 150, 118)
                buffer.mutableDataY[y * Int(buffer.strideY) + x] = color.0
                if x % 2 == 0, y % 2 == 0 {
                    buffer.mutableDataU[y / 2 * Int(buffer.strideU) + x / 2] = color.1
                    buffer.mutableDataV[y / 2 * Int(buffer.strideV) + x / 2] = color.2
                }
            }
        }
        let time = Int64(Date().timeIntervalSince1970 * 1_000_000_000)
        source.capturer(capturer, didCapture: RTCVideoFrame(buffer: buffer, rotation: ._90, timeStampNs: time))
    }
}

/// Слева обычный вывод, справа вывод для окна поверх других приложений: картинки должны совпадать.
private struct DemoFrames: View {
    var body: some View {
        HStack(spacing: 8) {
            VideoView(track: DemoVideo.shared.track).frame(width: 180, height: 320).clipped()
            SampleVideo(track: DemoVideo.shared.track).frame(width: 180, height: 320)
        }
    }
}
#endif
