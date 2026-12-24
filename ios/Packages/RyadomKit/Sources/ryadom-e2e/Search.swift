import Foundation
import RyadomCore
import RyadomMatrix

/// Поиск по переписке: часть слова, «ё», старое сообщение, которого нет в открытой ленте.
func searching(_ from: Phone, _ to: Phone) async throws {
    print("— Поиск по переписке")
    let peer: String = to.matrix.userID, sender: String = from.matrix.userID
    let chat: Dialog = try await from.matrix.chat(from.matrix.directRoom(with: peer))
    let count = Int(ProcessInfo.processInfo.environment["SEARCH_COUNT"] ?? "") ?? 60
    try await chat.send("Ёлку привезут утром, билеты у Марты")
    for i in 1 ... count { try await chat.send("Строка номер \(i)") }
    try await wait("всё дошло", seconds: Double(30 + count / 5)) { to.chats.get.contains { $0.peerID == sender && $0.preview == "Строка номер \(count)" } }

    let rooms: [String] = to.chats.get.first { $0.peerID == sender }?.rooms ?? []
    let search = HistorySearch(to.matrix, chats: [rooms]), last = Box<HistorySearch.Step?>(nil)
    var began = Date()
    try await search.run(TextQuery("елк билет")!) { last.set($0) }
    print("  просмотр \(count) сообщений: \(-began.timeIntervalSinceNow) с")
    try check("старое сообщение найдено по частям слов", last.get?.hits.map(\.message.text) == ["Ёлку привезут утром, билеты у Марты"] && last.get?.isWhole == true)
    began = Date()
    try await search.run(TextQuery("номер \(count)")!) { last.set($0) }
    print("  второй запрос: \(-began.timeIntervalSinceNow) с")
    try check("второй запрос отвечает из памяти", last.get?.hits.count == 1)
    let stickers = HistorySearch(to.matrix, chats: [rooms])
    try await stickers.run(TextQuery("ryadom-sticker")!) { last.set($0) }
    try check("служебные имена не находятся", last.get?.hits.isEmpty == true)
}
