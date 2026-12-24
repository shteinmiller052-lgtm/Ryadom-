import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Гифка в чате. Уходит обычным сообщением из двух строк, старые версии показывают его ссылкой.
public struct GifLink: Hashable, Sendable {
    public let width, height: Int
    public let url: URL
    /// Как прислали, ничего не меняя.
    private let address: String

    private static let hosts = ["static.klipy.com", "static1.klipy.com", "static2.klipy.com"]
    private static let start = "GIF "

    public init?(width: Int, height: Int, address: String) {
        // Адрес пишет другой человек. Чужой узел узнал бы IP получателя, поэтому начало сверяется дословно, вместе с косой чертой после узла.
        guard (1 ... 4096).contains(width), (1 ... 4096).contains(height), address.utf8.count <= 1024,
              address.utf8.allSatisfy({ (33 ... 126).contains($0) }), Self.hosts.contains(where: { address.hasPrefix("https://\($0)/") }),
              let url = URL(string: address), let parts = URLComponents(string: address), let host = parts.host, Self.hosts.contains(host),
              parts.scheme == "https", parts.user == nil, parts.password == nil, parts.port == nil, parts.path.hasSuffix(".webp") else { return nil }
        (self.width, self.height, self.url, self.address) = (width, height, url, address)
    }

    public init?(body: String) {
        let lines = body.split(separator: "\n", omittingEmptySubsequences: false)
        guard lines.count == 2, lines[0].hasPrefix(Self.start) else { return nil }
        let sides = lines[0].dropFirst(Self.start.count).split(separator: "×", omittingEmptySubsequences: false)
        guard sides.count == 2, let width = Self.side(sides[0]), let height = Self.side(sides[1]) else { return nil }
        self.init(width: width, height: height, address: String(lines[1]))
    }

    public var body: String { "\(Self.start)\(width)×\(height)\n\(address)" }

    private static func side(_ text: Substring) -> Int? {
        guard (1 ... 4).contains(text.utf8.count), text.utf8.allSatisfy({ (48 ... 57).contains($0) }), text.first != "0" else { return nil }
        return Int(text)
    }
}

/// Гифка в выдаче: маленькая для сетки и большая для чата.
public struct Gif: Identifiable, Hashable, Sendable {
    public let id, title: String
    public let small, large: GifLink
    public init(id: String, title: String, small: GifLink, large: GifLink) { (self.id, self.title, self.small, self.large) = (id, title, small, large) }
}

/// Поиск гифок идёт с телефона прямо в базу KLIPY: через свой сервер их правила не разрешают.
public struct GifBase: Sendable {
    public struct Page: Sendable {
        public let gifs: [Gif]
        public let hasNext: Bool
        public init(gifs: [Gif], hasNext: Bool) { (self.gifs, self.hasNext) = (gifs, hasNext) }
    }
    /// Ключ стоит внутри адреса запроса, а системная ошибка сети этот адрес содержит. Наружу уходит только эта, с причиной без адреса.
    public struct Unavailable: Error {
        public let reason: String
        public init(_ reason: String) { self.reason = reason }
    }

    private let key: String
    private let session: URLSession

    public init(key: String) {
        self.key = key
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 15
        config.httpShouldSetCookies = false
        session = URLSession(configuration: config)
    }

    /// Пустой запрос возвращает популярное.
    public func page(_ number: Int, query: String = "") async throws -> Page {
        guard let url = Self.address(key: key, page: number, query: query) else { throw Unavailable("ключ на сервере записан с ошибкой") }
        do {
            let (data, response) = try await session.data(from: url)
            switch (response as? HTTPURLResponse)?.statusCode ?? 0 {
            case 200: break
            case 401, 403: throw Unavailable("KLIPY не принимает ключ")
            case 429: throw Unavailable("слишком много запросов, попробуйте позже")
            case let code: throw Unavailable("KLIPY ответил ошибкой \(code)")
            }
            guard let page = try? Self.read(data) else { throw Unavailable("непонятный ответ KLIPY") }
            return page
        } catch let error as Unavailable { throw error } catch {
            if Task.isCancelled { throw CancellationError() }
            throw Unavailable("нет связи с KLIPY")
        }
    }

    static func address(key: String, page: Int, query: String) -> URL? {
        guard !key.isEmpty, key.range(of: "^[A-Za-z0-9_-]+$", options: .regularExpression) != nil else { return nil }
        var parts = URLComponents()
        parts.scheme = "https"
        parts.host = "api.klipy.com"
        parts.path = "/api/v1/\(key)/gifs/" + (query.isEmpty ? "trending" : "search")
        parts.queryItems = (query.isEmpty ? [] : [.init(name: "q", value: query)]) + [
            .init(name: "page", value: String(page)), .init(name: "per_page", value: "24"), .init(name: "locale", value: "ru"),
            .init(name: "content_filter", value: "medium"), .init(name: "format_filter", value: "webp,jpg"),
        ]
        // Плюс в адресе многие серверы читают как пробел.
        parts.percentEncodedQuery = parts.percentEncodedQuery?.replacingOccurrences(of: "+", with: "%2B")
        return parts.url
    }

    static func read(_ data: Data) throws -> Page {
        let list = try JSONDecoder().decode(Answer.self, from: data).data
        return Page(gifs: list.data.compactMap(\.gif), hasNext: list.has_next ?? false)
    }

    // Порядок выдачи сохраняется, а непонятные записи пропускаются по одной.
    private struct Answer: Decodable { let data: List }
    private struct List: Decodable { let data: [Item]; let has_next: Bool? }
    private struct Item: Decodable {
        let gif: Gif?
        init(from decoder: Decoder) throws { gif = (try? Entry(from: decoder))?.gif }
    }
    private struct Entry: Decodable {
        struct Size: Decodable {
            let webp: GifLink?
            private struct File: Decodable { let url: String; let width, height: Int }
            private enum Key: CodingKey { case webp }
            init(from decoder: Decoder) throws {
                let file = try? decoder.container(keyedBy: Key.self).decode(File.self, forKey: .webp)
                webp = file.flatMap { GifLink(width: $0.width, height: $0.height, address: $0.url) }
            }
        }
        let slug, type: String
        let title: String?
        let file: [String: Size]

        var gif: Gif? {
            guard type == "gif" else { return nil }
            let sizes = ["sm", "md", "hd", "xs"].compactMap { file[$0]?.webp }, big = ["hd", "md", "sm"].compactMap { file[$0]?.webp }
            guard let small = sizes.first, let large = big.first else { return nil }
            return Gif(id: slug, title: title ?? "", small: small, large: large)
        }
    }
}

extension GateClient {
    /// Ключ базы гифок. `nil`, если сервер назвал базу, которой эта версия не знает.
    public func gifBase() async throws -> GifBase? {
        struct Answer: Decodable { let provider, key: String }
        let answer: Answer = try await send("GET", "gifs")
        return answer.provider == "klipy" ? GifBase(key: answer.key) : nil
    }
}
