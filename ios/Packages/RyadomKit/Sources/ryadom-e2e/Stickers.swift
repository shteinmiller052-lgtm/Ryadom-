import Foundation
import RyadomCore
import RyadomMatrix

func isSticker(_ item: Attachment?, _ id: StickerID) -> Bool {
    guard let item else { return false }
    return item.sticker == id && item.mimeType == "image/webp"
}

func stickerFile() -> URL {
    var root = URL(fileURLWithPath: #filePath)
    for _ in 0 ..< 6 { root.deleteLastPathComponent() }
    return root.appendingPathComponent("stickers/packs/kot/mur.webp")
}

func stickers(_ from: Phone, _ to: Phone, chat: Dialog, root: URL) async throws {
    let sticker = StickerID(pack: "kot", id: "mur"), sender: String = from.matrix.userID
    let copy: URL = root.appendingPathComponent(sticker.fileName)
    try? FileManager.default.removeItem(at: copy)
    try FileManager.default.copyItem(at: stickerFile(), to: copy)
    let seen = Box<[ChatMessage]>([])
    let rooms: [String] = to.chats.get.first { $0.peerID == sender }?.rooms ?? []
    let inbox: Dialog = try await to.matrix.chat(rooms)
    await inbox.observe { seen.set($0) }
    let outgoing: Outgoing = Outgoing.sticker(copy)
    try await chat.send(outgoing, caption: nil, replyTo: nil)
    try await wait("стикер узнан") { isSticker(seen.get.last?.attachment, sticker) }
    try await wait("в списке чатов «Стикер»") { to.chats.get.contains { $0.peerID == sender && $0.preview == "Стикер" } }
    guard let received = seen.get.last?.attachment else { return }
    let picture: Data? = try await to.matrix.preview(of: received, in: root.appendingPathComponent("seen"))
    let original: Data = try Data(contentsOf: copy)
    try check("картинка стикера дошла без пережатия", picture == original)
}

