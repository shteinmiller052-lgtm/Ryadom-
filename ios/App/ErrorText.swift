import Foundation
import RyadomCore
import RyadomMatrix

extension Error {
    var isConnectionProblem: Bool {
        let raw = String(describing: self)
        return self is URLError || raw.contains("error sending request") || raw.contains("timed out")
    }

    /// Текст для человека. Технические подробности остаются в «Проверке уведомлений».
    var userText: String {
        ErrorLog.note(self)
        if self is GateError || self is MatrixError { return localizedDescription }
        if isConnectionProblem {
            return "Связь с сервером обрывается. Проверьте интернет или попробуйте другую сеть."
        }
        // Ошибки библиотек приходят на английском и человеку ничего не говорят.
        return "Не получилось. Попробуйте ещё раз."
    }
}

/// Последняя ошибка, только на этом телефоне: её можно показать тому, кто помогает разобраться.
enum ErrorLog {
    struct Entry: Codable { let date: Date; let text: String }
    static var last: Entry? { SharedStore.read(Entry.self, "last-error.json") }
    static func note(_ error: Error) {
        if error is CancellationError { return }
        SharedStore.write(Entry(date: .now, text: String(String(describing: error).prefix(600))), "last-error.json")
    }
}
