import Foundation
#if canImport(CryptoKit)
import CryptoKit
#else
import Crypto
#endif

/// Набор стикеров, который сделал кто-то из людей. Каталог общий, картинки лежат на сервере открыто.
public struct SharedPack: Codable, Identifiable, Equatable, Sendable {
    public struct Item: Codable, Hashable, Sendable {
        public let id, emoji: String
        public init(id: String, emoji: String = "") { (self.id, self.emoji) = (id, emoji) }
    }
    public struct Author: Codable, Equatable, Sendable { public let userId, displayName: String }

    public let id: String
    public var title: String
    public let cover: String
    public let count, revision: Int
    public let published, isMine, isAdded, canDelete: Bool
    /// Приходит только тому, кто и так видит этого человека.
    public let author: Author?
    public let stickers: [Item]?
    public var items: [Item] { stickers ?? [] }

    public init(id: String, title: String, stickers: [Item], published: Bool, isMine: Bool, isAdded: Bool) {
        self.id = id
        self.title = title
        cover = stickers.first?.id ?? ""
        count = stickers.count
        revision = 1
        self.published = published
        self.isMine = isMine
        self.isAdded = isAdded
        canDelete = isMine
        author = nil
        self.stickers = stickers
    }
}

public struct MyPacks: Codable, Equatable, Sendable {
    public var added, own: [SharedPack]
    public init(added: [SharedPack] = [], own: [SharedPack] = []) { (self.added, self.own) = (added, own) }
}

extension StickerID {
    /// Стикер из набора, который сделал человек. Имя файла приходит от другого человека, поэтому вид номеров проверяется строго.
    public var isShared: Bool {
        func isHex(_ text: some StringProtocol) -> Bool { text.utf8.count == 16 && text.utf8.allSatisfy { (48 ... 57).contains($0) || (97 ... 102).contains($0) } }
        return pack.hasPrefix("u-") && isHex(pack.dropFirst(2)) && isHex(id)
    }

    /// Номер стикера это начало отпечатка файла, поэтому подменить картинку под тем же номером нельзя.
    public func isImage(_ data: Data) -> Bool {
        SHA256.hash(data: data).prefix(8).map { String(format: "%02x", $0) }.joined() == id
    }
}

extension GateClient {
    public struct PackPage: Decodable, Sendable { public let packs: [SharedPack]; public let next: String }

    public func myPacks() async throws -> MyPacks { try await send("GET", "stickers/mine") }
    public func packs(query: String = "", after: String = "") async throws -> PackPage { try await send("GET", "stickers/packs?query=\(escape(query))&after=\(escape(after))") }
    public func pack(_ id: String) async throws -> SharedPack { try await send("GET", "stickers/packs/\(escape(id))") }
    public func addPack(_ id: String) async throws { try await run("PUT", "stickers/mine/\(escape(id))") }
    public func removePack(_ id: String) async throws { try await run("DELETE", "stickers/mine/\(escape(id))") }

    public func stickerImage(_ id: StickerID) async throws -> Data {
        let data = try await load("GET", "stickers/packs/\(escape(id.pack))/\(escape(id.id))")
        guard id.isImage(data) else { throw GateError(code: "bad_sticker", message: "Картинка повреждена") }
        return data
    }

    public func createPack(_ title: String) async throws -> SharedPack { try await send("POST", "stickers/packs", body: ["title": title]) }
    public func deletePack(_ id: String) async throws { try await run("DELETE", "stickers/packs/\(escape(id))") }
    public func deleteSticker(_ id: StickerID) async throws { try await run("DELETE", "stickers/packs/\(escape(id.pack))/stickers/\(escape(id.id))") }
    public func upload(_ webp: Data, to pack: String) async throws -> SharedPack.Item {
        try JSONDecoder().decode(SharedPack.Item.self, from: try await load("POST", "stickers/packs/\(escape(pack))/stickers", type: "image/webp", data: webp))
    }

    /// Меняет только то, что передано.
    public func edit(_ pack: String, title: String? = nil, order: [String]? = nil, published: Bool? = nil) async throws -> SharedPack {
        struct Body: Encodable { let title: String?; let order: [String]?; let published: Bool? }
        return try await send("PUT", "stickers/packs/\(escape(pack))", body: Body(title: title, order: order, published: published))
    }
}
