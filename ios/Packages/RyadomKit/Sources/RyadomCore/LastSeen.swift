import Foundation

/// Когда человек был в приложении. Сервер отвечает только о взаимных контактах.
public struct Seen: Codable, Equatable, Sendable {
    public let userId: String
    public let online: Bool
    /// Секунды Unix, ноль значит, что человек ещё не появлялся.
    public let lastSeen: Int64
    public init(userId: String, online: Bool, lastSeen: Int64) { (self.userId, self.online, self.lastSeen) = (userId, online, lastSeen) }

    /// Подпись под именем или `nil`, если сказать нечего. Короткая нужна в шапке чата, где мало места.
    public func text(now: Date = ServerClock.now, calendar: Calendar = .current, isShort: Bool = false) -> String? {
        if online { return "онлайн" }
        guard lastSeen > 0 else { return nil }
        let was = isShort ? "был(а) " : "был(а) в сети "
        let date = Date(timeIntervalSince1970: TimeInterval(lastSeen)), minutes = Int(now.timeIntervalSince(date) / 60)
        if minutes < 1 { return was + "только что" }
        if minutes < 60 { return was + "\(Self.count(minutes)) назад" }
        let format = DateFormatter()
        format.locale = Locale(identifier: "ru_RU")
        format.calendar = calendar
        format.timeZone = calendar.timeZone
        func shown(_ pattern: String) -> String { format.dateFormat = pattern; return format.string(from: date) }
        if calendar.isDate(date, inSameDayAs: now) { return was + "сегодня в " + shown("HH:mm") }
        if let yesterday = calendar.date(byAdding: .day, value: -1, to: now), calendar.isDate(date, inSameDayAs: yesterday) { return was + "вчера в " + shown("HH:mm") }
        return was + shown(calendar.isDate(date, equalTo: now, toGranularity: .year) ? "d MMMM" : "d MMMM yyyy")
    }

    private static func count(_ minutes: Int) -> String {
        let last = minutes % 10, isTeen = (11 ... 14).contains(minutes % 100)
        return "\(minutes) " + (isTeen || last == 0 || last > 4 ? "минут" : last == 1 ? "минуту" : "минуты")
    }
}
