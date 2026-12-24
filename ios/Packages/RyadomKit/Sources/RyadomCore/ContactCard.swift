import Foundation

/// Короткие имена вида @marti_77 внутри текста. Адреса почты и сайтов ими не считаются.
public enum Mentions {
    public static func find(in text: String) -> [(range: Range<String.Index>, name: String)] {
        var found: [(range: Range<String.Index>, name: String)] = []
        var place = text.startIndex
        while let at = text[place...].firstIndex(of: "@") {
            place = text.index(after: at)
            if at > text.startIndex, isGlued(text[text.index(before: at)]) { continue }
            let end = text[place...].firstIndex { !isPart($0) } ?? text.endIndex
            guard let name = Username.clean(String(text[place ..< end])) else { continue }
            if end < text.endIndex {
                let next = text.index(after: end)
                if text[end] == "." || text[end] == ":", next < text.endIndex, isPart(text[next]) { continue }
            }
            found.append((at ..< end, name))
            place = end
        }
        return found
    }

    private static func isGlued(_ sign: Character) -> Bool { sign.isLetter || sign.isNumber || "._-/@".contains(sign) }
    private static func isPart(_ sign: Character) -> Bool { sign.isASCII && (sign.isLetter || sign.isNumber || sign == "_") }
}

/// Карточка человека в чате. Уходит обычным сообщением: старые версии показывают его строкой «Контакт: Марта (@marti_77)».
/// Имя пишет отправитель, поэтому рядом всегда видно короткое имя, а профиль открывается только после ответа сервера.
public struct ContactCard: Equatable, Sendable {
    public let userID, name, username: String
    private static let start = "Контакт: ", link = "<a href=\"https://matrix.to/#/"

    /// `nil`, если у человека нет короткого имени: найти его по карточке никто бы не смог.
    public init?(_ member: Member) {
        let name = member.displayName.components(separatedBy: .newlines).joined(separator: " ").trimmingCharacters(in: .whitespaces)
        guard let username = member.username.flatMap(Username.clean), !name.isEmpty else { return nil }
        (userID, self.name, self.username) = (member.userId, name, username)
    }

    public var body: String { Self.start + name + " (@" + username + ")" }
    public var html: String { Self.link + Self.escape(userID) + "\">" + Self.escape(name) + "</a>" }

    /// Карточка, только если текст и разметка целиком составлены по образцу и называют одно и то же имя.
    /// Разметку SDK пересобирает: кавычки приходят как есть, неразрывный пробел знаком &nbsp;. Поэтому сравниваем раскрытое.
    public init?(body: String, html: String?) {
        let end = "</a>"
        guard let html, body.hasPrefix(Self.start), body.hasSuffix(")"), html.hasPrefix(Self.link), html.hasSuffix(end),
              let open = body.range(of: " (@", options: .backwards), let quote = html.range(of: "\">") else { return nil }
        let rest = body.dropFirst(Self.start.count)
        guard rest.startIndex < open.lowerBound else { return nil }
        name = String(rest[..<open.lowerBound])
        let handle = String(body[open.upperBound...].dropLast())
        guard Username.clean(handle) == handle else { return nil }
        username = handle
        userID = Self.unescape(String(html[html.index(html.startIndex, offsetBy: Self.link.count) ..< quote.lowerBound]))
        guard userID.hasPrefix("@"), userID.contains(":"), self.body == body, quote.upperBound <= html.index(html.endIndex, offsetBy: -end.count) else { return nil }
        let title = html[quote.upperBound...].dropLast(end.count)
        guard !title.contains("<"), Self.unescape(String(title)) == name else { return nil }
    }

    private static let signs = [("&", "&amp;"), ("<", "&lt;"), (">", "&gt;"), ("\"", "&quot;")]
    private static func escape(_ text: String) -> String { signs.reduce(text) { $0.replacingOccurrences(of: $1.0, with: $1.1) } }
    private static func unescape(_ text: String) -> String { signs.reversed().reduce(text.replacingOccurrences(of: "&nbsp;", with: "\u{00A0}")) { $0.replacingOccurrences(of: $1.1, with: $1.0) } }
}
