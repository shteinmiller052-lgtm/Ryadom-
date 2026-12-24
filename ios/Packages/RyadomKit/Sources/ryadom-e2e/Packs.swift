import Foundation
import RyadomCore

/// Свой набор стикеров: создание, публикация, каталог, картинка байт в байт, удаление.
func packs(_ maker: Phone, _ other: Phone) async throws {
    print("— Свои наборы стикеров")
    var root = URL(fileURLWithPath: #filePath)
    for _ in 0 ..< 6 { root.deleteLastPathComponent() }
    func picture(_ name: String) throws -> Data { try Data(contentsOf: root.appendingPathComponent("server/gate/testdata/\(name).webp")) }
    let title = "Дача " + UUID().uuidString.prefix(6), image = try picture("alpha")
    let me = try await maker.gate.me()
    try check("сервер умеет наборы", me.canStickers == true)
    let draft = try await maker.gate.createPack(title)
    let one = try await maker.gate.upload(image, to: draft.id), two = try await maker.gate.upload(try picture("plain"), to: draft.id)
    do { _ = try await maker.gate.upload(try picture("exif"), to: draft.id); try check("картинку с метаданными не берут", false) }
    catch let error as GateError { try check("картинку с метаданными не берут", error.code == "sticker_bad_image") }
    do { _ = try await other.gate.pack(draft.id); try check("черновик не виден", false) } catch let error as GateError { try check("черновик не виден", error.code == "not_found") }
    let ready = try await maker.gate.edit(draft.id, order: [two.id, one.id], published: true)
    try check("опубликован в новом порядке", ready.published && ready.isAdded && ready.items.map(\.id) == [two.id, one.id] && ready.cover == two.id)
    let found = try await other.gate.packs(query: title.lowercased())
    try check("находится в каталоге", found.packs.map(\.id) == [draft.id] && !found.packs[0].canDelete)
    let id = StickerID(pack: draft.id, id: one.id), loaded = try await other.gate.stickerImage(id)
    try check("картинка пришла байт в байт", loaded == image && id.isShared)
    try await other.gate.addPack(draft.id)
    let added = try await other.gate.myPacks()
    try check("добавлен второму", added.added.contains { $0.id == draft.id && $0.items.count == 2 } && added.own.isEmpty)
    try await maker.gate.deleteSticker(.init(pack: draft.id, id: two.id))
    try await maker.gate.deletePack(draft.id)
    let left = try await other.gate.myPacks()
    try check("удалён у всех", !left.added.contains { $0.id == draft.id })
}
