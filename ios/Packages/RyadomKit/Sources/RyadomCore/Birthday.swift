import Foundation

/// День рождения. Год указывать не обязательно.
public struct Birthday: Codable, Hashable, Sendable {
    public let day, month: Int
    public let year: Int?

    public init?(day: Int, month: Int, year: Int? = nil) {
        // Без года проверяем по високосному, чтобы подошло 29 февраля.
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = TimeZone(secondsFromGMT: 0)!
        guard DateComponents(calendar: calendar, year: year ?? 2000, month: month, day: day).isValidDate else { return nil }
        self.day = day
        self.month = month
        self.year = year
    }

    public init?(_ text: String) {
        let parts = text.split(separator: "-").map { Int($0) }
        guard !parts.contains(nil), parts.count == 2 || parts.count == 3 else { return nil }
        let n = parts.compactMap { $0 }
        self.init(day: n[n.count - 1], month: n[n.count - 2], year: n.count == 3 ? n[0] : nil)
    }

    public var text: String { (year.map { String(format: "%04d-", $0) } ?? "") + String(format: "%02d-%02d", month, day) }

    /// Сколько дней осталось: 0 сегодня, 1 завтра. 29 февраля в обычный год празднуют 1 марта.
    public func daysLeft(from now: Date = .now, calendar: Calendar = .current) -> Int {
        let today = calendar.startOfDay(for: now), year = calendar.component(.year, from: today)
        for y in year ... year + 1 {
            if let next = calendar.date(from: DateComponents(year: y, month: month, day: day)), next >= today {
                return calendar.dateComponents([.day], from: today, to: next).day ?? 0
            }
        }
        return 0
    }

    public init(from decoder: Decoder) throws {
        let text = try decoder.singleValueContainer().decode(String.self)
        guard let value = Birthday(text) else { throw DecodingError.dataCorrupted(.init(codingPath: decoder.codingPath, debugDescription: "дата")) }
        self = value
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        try c.encode(text)
    }
}
