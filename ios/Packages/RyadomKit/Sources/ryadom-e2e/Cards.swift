import Foundation
import RyadomCore
import RyadomMatrix

/// Карточка контакта, цитата с адресом исходного сообщения и закрепление.
func cards(_ from: Phone, _ to: Phone, about person: Member) async throws {
    print("— Карточка контакта и закрепление")
    let peer: String = to.matrix.userID
    let chat: Dialog = try await from.matrix.chat(from.matrix.directRoom(with: peer))
    let mine = Box<[ChatMessage]>([]), theirs = Box<[ChatMessage]>([]), pinned = Box<[ChatMessage]>([])
    await chat.observe { mine.set($0) }
    let sender: String = from.matrix.userID
    let rooms: [String] = to.chats.get.first { $0.peerID == sender }?.rooms ?? []
    let inbox: Dialog = try await to.matrix.chat(rooms)
    await inbox.observe { theirs.set($0) }
    try await inbox.observePinned { pinned.set($0) }

    guard let card = ContactCard(person) else { throw Failure(description: "у человека нет короткого имени") }
    try await chat.send(card)
    try await wait("карточка дошла") { theirs.get.last?.contact == card }
    try await wait("в списке чатов она строкой") { to.chats.get.contains { $0.peerID == sender && $0.preview == card.body } }
    try await chat.send(card.body)
    try await wait("такой же текст без разметки остался текстом") { theirs.get.last?.text == card.body && theirs.get.last?.contact == nil && theirs.get.last?.eventID != nil }

    let gif = GifLink(width: 498, height: 280, address: "https://static.klipy.com/a/b.webp")
    try await chat.send(gif?.body ?? "")
    try await wait("гифка дошла") { gif != nil && theirs.get.last?.gif == gif && theirs.get.last?.text == "GIF" }
    try await wait("в списке чатов она словом") { to.chats.get.contains { $0.peerID == sender && $0.preview == "GIF" } }

    guard let source: String = theirs.get.last(where: { $0.contact != nil })?.eventID else { return }
    try await inbox.send("ответ на карточку", replyTo: source)
    try await wait("цитата знает исходное сообщение") { mine.get.last?.quote?.eventID == source && mine.get.last?.quote?.text == card.body }

    let canPin = [await chat.canPin(), await inbox.canPin()]
    // Лента вложений: стикер отправлен раньше, а тексты и карточки в неё не попадают.
    let shelf: Dialog = try await to.matrix.media(rooms), found = Box<[ChatMessage]>([])
    await shelf.observe { found.set($0) }
    for _ in 0 ..< 5 { if try await shelf.loadOlder() { break } }
    try await wait("лента вложений собрана") { !found.get.isEmpty && found.get.allSatisfy { $0.attachment != nil } }

    try check("в личном чате закрепляют оба", canPin == [true, true])
    try await chat.pin(source, true)
    try await wait("закреплённое видно собеседнику") { pinned.get.map(\.eventID) == [source] && pinned.get.first?.contact == card }
    try await inbox.pin(source, false)
    try await wait("собеседник открепил") { pinned.get.isEmpty }
}
