import Foundation
import RyadomCore
import RyadomMatrix

/// Вложения живут на телефонах, а с сервера исчезают, когда их сохранили все.
func keeping(_ from: Phone, _ to: Phone, chat: Dialog, root: URL) async throws {
    print("— Удаление вложений с сервера")
    let sender = from.matrix.userID, receiver = to.matrix.userID
    let isCheap = Box(false)
    func keeper(_ name: String) -> MediaKeeper {
        MediaKeeper(folder: root.appendingPathComponent("keeper-" + name), conditions: .init(isCheap: { isCheap.get }, freeSpace: { nil }, hasSticker: { _ in true }))
    }
    let mine = keeper("from"), theirs = keeper("to")
    func look(_ keeper: MediaKeeper, _ phone: Phone, _ peer: String) async {
        await keeper.look(phone.chats.get.filter { $0.peerID == peer }, session: phone.matrix, gate: phone.gate)
    }
    let seen = Box<[ChatMessage]>([]), own = Box<[ChatMessage]>([])
    let inbox: Dialog = try await to.matrix.chat(to.chats.get.first { $0.peerID == sender }?.rooms ?? [])
    await inbox.observe { seen.set($0) }
    await chat.observe { own.set($0) }
    let content = Data((0 ..< 400_000).map { UInt8(truncatingIfNeeded: $0 &* 17) })
    func send(_ name: String) async throws -> Attachment {
        let file = root.appendingPathComponent(name)
        try content.write(to: file)
        try await chat.send(Outgoing(kind: .photo, file: file, mimeType: "image/jpeg", width: 1600, height: 1200, thumbnail: .init(jpeg: Data(repeating: 9, count: 5000), width: 800, height: 600)))
        try await wait("\(name): дошло") { seen.get.contains { $0.attachment?.name == name } && own.get.contains { $0.attachment?.name == name && $0.eventID != nil } }
        return seen.get.last { $0.attachment?.name == name }!.attachment!
    }
    var attempt = 0
    func isGone(_ item: Attachment) async throws -> Bool {
        attempt += 1
        do {
            _ = try await to.matrix.download(item, to: root.appendingPathComponent("fresh\(attempt)"))
            return false
        } catch MatrixError.mediaGone { return true }
    }

    let photo = try await send("a.jpg")
    try check("у вложения два файла", photo.mediaIDs.count == 2)
    await look(theirs, to, sender)
    let kept = theirs.folder.appendingPathComponent(photo.id).appendingPathComponent(photo.safeName)
    try check("получатель сохранил сам", (try? Data(contentsOf: kept)) == content)
    try check("пока сохранил один, файл на сервере", try await !isGone(photo))
    await look(mine, from, receiver)
    try await wait("сохранили все, и сервер стёр файл") { try await isGone(photo) }
    try check("на телефоне файл остался", try Data(contentsOf: await to.matrix.download(photo, to: theirs.folder)) == content)
    try check("миниатюра тоже", try await to.matrix.preview(of: photo, in: theirs.folder)?.count == 5000)

    let second = try await send("b.jpg")
    await look(theirs, to, sender)
    let message = own.get.last { $0.attachment?.name == "b.jpg" }!
    try await chat.delete(message.eventID!)
    await mine.delete(message.attachment!, eventID: message.eventID!, gate: from.gate)
    try check("«Удалить у всех» стирает и на сервере", try await isGone(second))
    try await wait("собеседник узнал об удалении") { seen.get.contains { $0.eventID == message.eventID && !$0.isContent } }
    _ = try await chat.send("после удаления")
    try await wait("строка чата обновилась") { to.chats.get.contains { $0.peerID == sender && $0.preview == "после удаления" } }
    await look(theirs, to, sender)
    try check("и на телефоне собеседника", !FileManager.default.fileExists(atPath: theirs.folder.appendingPathComponent(second.id).path))
    await theirs.wipe()
    try check("при выходе всё стирается", !FileManager.default.fileExists(atPath: theirs.folder.path))
}
