import Foundation
import RyadomCore
import RyadomMatrix

/// Новый человек в чате не получает сообщений молча.
func newcomers(_ one: Phone, _ two: Phone, third: Phone) async throws {
    print("— Новые люди в чате")
    let stranger = third.matrix.userID, peer = two.matrix.userID
    func refusal(_ chat: Dialog) async -> RoomChange? {
        do { try await chat.send("проверка состава"); return nil } catch let MatrixError.roomChanged(change) { return change } catch { return nil }
    }
    let room = try await one.matrix.directRoom(with: peer), chat = try await one.matrix.chat(room)
    try check("вдвоём отправка идёт", await refusal(chat) == nil)
    try await one.matrix.intrude(stranger, room: room)
    try await wait("третий приглашён: отправка остановлена") { await refusal(chat) == .strangers([stranger]) }
    do { try await one.matrix.prepareCall(with: peer); try check("звонок остановлен", false) } catch MatrixError.roomChanged { try check("звонок остановлен", true) }
    try await wait("третий вошёл сам") { third.matrix.hasJoined(room) }
    try check("третий вошёл: отправка остановлена", await refusal(chat) == .strangers([stranger]))
    try await chat.expel([stranger])
    try await wait("лишнего убрали: отправка идёт") { await refusal(chat) == nil }
    try await one.matrix.renameGroup(room, to: "Группа")
    try await wait("чат переименовали: отправка остановлена") { await refusal(chat) == .renamed }

    let (group, missing) = try await one.matrix.createGroup(name: "Состав", people: [peer], photo: nil)
    try check("приглашены все", missing.isEmpty)
    try await wait("группа видна второму") { two.matrix.hasJoined(group) }
    let mine = try await one.matrix.chat(group), theirs = try await two.matrix.chat(group)
    try check("первый показ группы без вопроса", await refusal(theirs) == nil)
    try await one.matrix.add([stranger], to: group)
    try check("кого добавил сам, о том не спрашивают", await refusal(mine) == nil)
    try await wait("и когда он вошёл, тоже") { third.matrix.hasJoined(group) }
    try await Task.sleep(for: .seconds(1))
    try check("отправка в группу идёт дальше", await refusal(mine) == nil)
    try await wait("второй узнаёт о новом до отправки") { await refusal(theirs) == .newcomers([stranger]) }
    await two.matrix.stop()
    try await two.matrix.start() // после возврата связи отправка продолжается, а в этом чате стоит
    try await Task.sleep(for: .seconds(2))
    try check("после возврата связи всё так же стоит", await refusal(theirs) == .newcomers([stranger]))
    let other = try await two.matrix.chat(try await two.matrix.directRoom(with: stranger))
    let arrived = Box<[ChatMessage]>([]), inbox = Box<Dialog?>(nil)
    try check("в другой чат отправка принята", await refusal(other) == nil)
    try await wait("и дошла") {
        guard let row = third.chats.get.first(where: { $0.peerID == peer }) else { return false }
        if inbox.get == nil { let dialog = try await third.matrix.chat(row.rooms); inbox.set(dialog); await dialog.observe { arrived.set($0) } }
        return arrived.get.contains { $0.text == "проверка состава" }
    }
    theirs.acceptNewcomers([stranger])
    try check("после «Понятно» отправка идёт", await refusal(theirs) == nil)
}
