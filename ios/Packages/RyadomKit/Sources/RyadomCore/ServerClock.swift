import Foundation

/// Время по часам сервера. На телефоне со сбитыми часами сервер отвергал бы подпись при входе, а собеседник сигнал звонка.
public enum ServerClock {
    private final class Shift: @unchecked Sendable {
        private let lock = NSLock()
        private var seconds: TimeInterval = 0
        var value: TimeInterval {
            get { lock.lock(); defer { lock.unlock() }; return seconds }
            set { lock.lock(); seconds = newValue; lock.unlock() }
        }
    }
    private static let shift = Shift()

    /// На сколько секунд часы сервера впереди. Меньше минуты считаем нулём: это задержка сети, а не сбитые часы.
    public static var offset: TimeInterval { shift.value }
    public static var now: Date { Date().addingTimeInterval(offset) }

    static func learn(_ header: String?, at local: Date = Date()) {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.timeZone = TimeZone(identifier: "GMT")
        format.dateFormat = "EEE, dd MMM yyyy HH:mm:ss 'GMT'"
        guard let date = header.flatMap(format.date(from:)) else { return }
        let difference = date.timeIntervalSince(local)
        shift.value = abs(difference) < 60 ? 0 : difference
    }
}
