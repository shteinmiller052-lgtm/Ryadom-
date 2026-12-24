import Foundation

/// Запрос к переписке: каждое слово ищется как часть текста, регистр и «ё» не важны.
public struct TextQuery: Equatable, Sendable {
    public let words: [String]

    /// `nil`, если искать пока нечего: одна буква нашлась бы почти везде.
    public init?(_ text: String) {
        words = Self.fold(text).split(whereSeparator: \.isWhitespace).map(String.init)
        guard words.joined().count >= 2 else { return nil }
    }

    /// Знаков остаётся столько же, поэтому найденные места подходят и к исходному тексту.
    private static func fold(_ text: String) -> String { String(text.map { sign in
        let small = sign.lowercased()
        return small == "ё" ? "е" : small.count == 1 ? Character(small) : sign
    }) }

    public func matches(_ text: String) -> Bool {
        let plain = Self.fold(text)
        return words.allSatisfy { plain.contains($0) }
    }

    /// Где в тексте стоят найденные слова.
    public func ranges(in text: String) -> [Range<String.Index>] {
        let plain = Self.fold(text)
        var found: [Range<String.Index>] = []
        for word in words {
            var from = plain.startIndex
            while let hit = plain.range(of: word, range: from ..< plain.endIndex) {
                let start = plain.distance(from: plain.startIndex, to: hit.lowerBound), length = plain.distance(from: hit.lowerBound, to: hit.upperBound)
                let lower = text.index(text.startIndex, offsetBy: start)
                found.append(lower ..< text.index(lower, offsetBy: length))
                from = hit.upperBound
            }
        }
        return found.sorted { $0.lowerBound < $1.lowerBound }
    }

    /// Кусок длинного текста вокруг первого совпадения, чтобы оно поместилось в две строки.
    public func excerpt(of text: String) -> String {
        let line = text.components(separatedBy: .newlines).joined(separator: " ")
        guard let first = ranges(in: line).first, line.distance(from: line.startIndex, to: first.lowerBound) > 40 else { return line }
        return "…" + line[line.index(first.lowerBound, offsetBy: -24)...]
    }
}
