import Foundation

/// Какой стикер. Приходит в имени файла от другого человека, поэтому путь к файлу из него собирать нельзя: только искать в каталоге.
public struct StickerID: Hashable, Sendable {
    public let pack, id: String

    public init(pack: String, id: String) {
        self.pack = pack
        self.id = id
    }

    /// `ryadom-sticker.<набор>.<id>.webp`, строчные латинские буквы, цифры и дефис.
    public init?(fileName: String) {
        let parts = fileName.split(separator: ".", omittingEmptySubsequences: false)
        guard parts.count == 4, parts[0] == "ryadom-sticker", parts[3] == "webp" else { return nil }
        for part in parts[1 ... 2] {
            guard !part.isEmpty, part.utf8.allSatisfy({ (97 ... 122).contains($0) || (48 ... 57).contains($0) || $0 == 45 }) else { return nil }
        }
        self.init(pack: String(parts[1]), id: String(parts[2]))
    }

    public var fileName: String { "ryadom-sticker.\(pack).\(id).webp" }
}

/// Набор стикеров и живых эмодзи внутри приложения. Файл общий с Android.
public struct StickerCatalog: Decodable, Sendable {
    public struct Sticker: Decodable, Hashable, Sendable {
        public let id, emoji, text: String
    }

    public struct Pack: Decodable, Identifiable, Sendable {
        public let id, title, cover: String
        public let stickers: [Sticker]
    }

    public struct Emoji: Decodable, Hashable, Sendable {
        public let e, file: String
    }

    public struct EmojiGroup: Decodable, Sendable {
        public let title: String
        public let items: [Emoji]
    }

    public let quickReactions: [String]
    public let packs: [Pack]
    public let emoji: [EmojiGroup]

    public func sticker(_ id: StickerID) -> Sticker? { packs.first { $0.id == id.pack }?.stickers.first { $0.id == id.id } }

    public static func load(_ folder: URL) -> StickerCatalog? {
        (try? Data(contentsOf: folder.appendingPathComponent("catalog.json"))).flatMap { try? JSONDecoder().decode(StickerCatalog.self, from: $0) }
    }

    public static let folder = Bundle.main.bundleURL.appendingPathComponent("stickers", isDirectory: true)
    public static let shared = load(folder)
}

public enum BigEmoji {
    /// Один и тот же символ приходит и с U+FE0F, и без него.
    public static func key(_ emoji: String) -> String { String(String.UnicodeScalarView(emoji.unicodeScalars.filter { $0.value != 0xFE0F })) }

    /// Символы сообщения, если оно состоит только из одного, двух или трёх эмодзи.
    public static func parse(_ text: String) -> [String]? {
        guard text.utf8.count <= 200 else { return nil }
        let signs = text.filter { !$0.isWhitespace }
        guard (1 ... 3).contains(signs.count), signs.allSatisfy(isEmoji) else { return nil }
        return signs.map(String.init)
    }

    private static func isEmoji(_ sign: Character) -> Bool {
        guard let first = sign.unicodeScalars.first else { return false }
        // Самых новых символов прежние версии iOS ещё не знают, но в этой области Unicode только картинки.
        if (0x1F300 ... 0x1FAFF).contains(first.value) { return true }
        guard first.properties.isEmoji else { return false }
        // Цифры тоже числятся эмодзи, но без особого продолжения остаются цифрами. Сердце ❤ бывает и без U+FE0F.
        return first.value > 0xFF || sign.unicodeScalars.count > 1
    }
}
