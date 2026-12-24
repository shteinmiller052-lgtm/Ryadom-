package app.ryadom.e2e

import app.ryadom.core.*
import app.ryadom.matrix.*
import java.io.File

/** Наборы стикеров: автор создаёт и публикует, другой человек находит, добавляет и отправляет, администратор убирает. */
suspend fun packs(args: Array<String>) {
    val invite = InviteLink.parse(args[0])!!
    val root = File(args[2])
    val open = GateClient(invite.server)
    val day = Birthday(8, 3)
    val admin = Phone("Миша " + java.util.UUID.randomUUID().toString().take(6), root)
    admin.signIn(open.claim(invite, args[1], admin.key, "iPhone", admin.name, day), invite.server)
    admin.matrix.start()
    suspend fun join(name: String) = admin.gate.invite(name).let { new -> Phone(name, root).also { it.signIn(open.claim(InviteLink.parse(new.link)!!, new.code, it.key, "Android", name, day), invite.server); it.matrix.start() } }
    val nina = join("Нина")
    val oleg = join("Олег")
    val pictures = File(System.getenv("RYADOM_STICKERS") ?: "../stickers/packs/ryadom").listFiles()!!.filter { it.extension == "webp" }.sorted().take(3).map { bare(it.readBytes()) }

    println("— Черновик")
    check("сервер умеет стикеры", nina.gate.me().canStickers)
    val title = "Дача " + java.util.UUID.randomUUID().toString().take(6)
    val draft = nina.gate.createPack(" $title ")
    check("черновик создан", draft.title == title && !draft.published && draft.isMine && draft.canDelete && draft.stickers.isEmpty())
    refused("пустой не публикуется", "sticker_empty") { nina.gate.editPack(draft.id, published = true) }
    val ids = pictures.map { nina.gate.uploadSticker(draft.id, it).id }
    check("номер картинки одинаково считают сервер и телефон", ids == pictures.map(PackShelf::idOf))
    check("повтор не добавляет вторую", nina.gate.uploadSticker(draft.id, pictures[0]).id == ids[0] && nina.gate.pack(draft.id).stickers.size == 3)
    refused("не картинка", "sticker_bad_image") { nina.gate.uploadSticker(draft.id, ByteArray(500)) }
    refused("слишком большая", "sticker_too_big") { nina.gate.uploadSticker(draft.id, ByteArray(StickerPack.BYTES + 1)) }
    refused("чужой черновик не виден", "not_found") { oleg.gate.pack(draft.id) }
    val order = listOf(ids[2], ids[0], ids[1])
    check("порядок и обложка", nina.gate.editPack(draft.id, order = order).run { stickers.map { it.id } == order && cover == ids[2] })
    check("опубликован и сразу у автора", nina.gate.editPack(draft.id, published = true).run { published && isAdded } && nina.gate.myPacks().added.single().id == draft.id)

    println("— Каталог")
    val found = oleg.gate.packs(title.uppercase(), "").packs.single()
    check("нашёлся по названию, автор скрыт от незнакомого", found.id == draft.id && found.count == 3 && found.author == null && !found.isAdded && !found.canDelete)
    check("администратор видит автора и может убрать", admin.gate.packs(title, "").packs.single().run { author?.displayName == "Нина" && canDelete })
    val shelf = PackShelf(File(root, "kept"), File(root, "passing")) { oleg.gate.sticker(it) }
    val name = StickerName(draft.id, ids[0])
    check("картинка дошла байт в байт", shelf.file(name).readBytes().contentEquals(pictures[0]))
    oleg.gate.addPack(draft.id)
    shelf.update(oleg.gate.myPacks())
    check("набор добавлен", shelf.mine.added.single().names.size == 3 && shelf.file(name).path.contains("kept"))

    println("— В чате")
    val chat = oleg.matrix.chat(oleg.matrix.directRoom(admin.matrix.userId)).also { it.open() }
    val file = File(root, name.fileName).also { shelf.file(name).copyTo(it) }
    wait("стикер ушёл") { try { chat.send(Outgoing(Media.Kind.Image, file, "image/webp", 512, 512), null); true } catch (_: MatrixError.PeerNotReady) { false } }
    val theirs = admin.matrix.chat(chat.roomId).also { it.open() }
    wait("получатель узнал набор") { theirs.messages.value.any { it.media?.sticker == name && name.isShared } }
    val got = File(root, "полученный.webp")
    admin.matrix.open(theirs.messages.value.last { it.media != null }.media!!, got) {}
    check("и получил ту же картинку", PackShelf.idOf(got.readBytes()) == name.id)

    println("— Удаление")
    nina.gate.removeSticker(StickerName(draft.id, ids[1]))
    check("картинка убрана", nina.gate.pack(draft.id).stickers.map { it.id } == listOf(ids[2], ids[0]))
    refused("чужой набор не удалить", "not_found") { oleg.gate.deletePack(draft.id) }
    admin.gate.deletePack(draft.id)
    shelf.update(oleg.gate.myPacks())
    check("исчез у всех", shelf.mine.added.isEmpty() && nina.gate.myPacks().own.isEmpty() && !File(root, "kept/${draft.id}").exists())
    refused("в каталоге его нет", "not_found") { oleg.gate.pack(draft.id) }
}

/** Файлы встроенных стикеров несут в конце пометку C2PA, а сервер принимает только саму картинку. */
private fun bare(webp: ByteArray): ByteArray {
    val end = String(webp, Charsets.ISO_8859_1).indexOf("C2PA").takeIf { it > 0 } ?: return webp
    return webp.copyOf(end).also { for (i in 0..3) it[4 + i] = ((end - 8) shr (8 * i)).toByte() }
}
