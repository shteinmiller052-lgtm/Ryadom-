package app.ryadom.e2e

import app.ryadom.core.*
import app.ryadom.matrix.*
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Поиск по старой переписке, список вложений и «в сети». */
suspend fun archive(args: Array<String>) {
    val invite = InviteLink.parse(args[0])!!
    val root = File(args[2])
    val open = GateClient(invite.server)
    val day = Birthday(8, 3)
    val one = Phone("Миша " + java.util.UUID.randomUUID().toString().take(6), root)
    one.signIn(open.claim(invite, args[1], one.key, "iPhone", one.name, day), invite.server)
    one.matrix.start()
    val new = one.gate.invite("Нина")
    val two = Phone("Нина", root).also { it.signIn(open.claim(InviteLink.parse(new.link)!!, new.code, it.key, "Android", "Нина", day), invite.server); it.matrix.start() }
    for (p in listOf(one, two)) p.matrix.onProblem = { place, e -> println("  !! ${p.name}: $place $e") }
    fun ChatTimeline.find(text: String) = messages.value.firstOrNull { it.text == text && it.eventId != null }

    println("— В сети")
    val nina = two.matrix.userId; val misha = one.matrix.userId
    check("пока не заходила", one.gate.presence(true, listOf(nina)).single().run { !online && text() == null })
    two.gate.presence(true, emptyList())
    check("в сети", one.gate.presence(true, listOf(nina)).single().text() == "онлайн")
    check("и меня видно", two.gate.presence(true, listOf(misha)).single().online)
    two.gate.presence(false, emptyList())
    check("ушла", one.gate.presence(true, listOf(nina)).single().text() == "был(а) в сети только что")
    check("о чужом сервер молчит", one.gate.presence(true, listOf("@nobody:chat.example")).isEmpty())

    administrator(one, two, root, invite.server)

    println("— Старая переписка")
    val room = one.matrix.directRoom(nina)
    val chat = one.matrix.chat(room).also { it.open() }
    wait("чат у собеседника") { two.matrix.chats.value.orEmpty().any { it.id == room } }
    wait("отправка идёт") { try { chat.send("Ёлку привезут утром"); true } catch (_: MatrixError.PeerNotReady) { false } }
    fun file(name: String, size: Int) = File(root, name).apply { writeBytes(ByteArray(size).also(java.security.SecureRandom()::nextBytes)) }
    chat.send(Outgoing(Media.Kind.Image, file("двор.jpg", 9000), "image/jpeg", 800, 600), "Двор и ёлка")
    chat.send(Outgoing(Media.Kind.File, file("Смета на елку.pdf", 5000), "application/pdf"), null)
    chat.send(Outgoing(Media.Kind.Audio, file("Голосовое сообщение.m4a", 5000), "audio/mp4", duration = 3000, wave = listOf(.1f, .9f)), null)
    chat.send("Елка: удалить")
    chat.send("Опечатка")
    wait("начало ушло") { chat.find("Опечатка") != null && chat.messages.value.count { it.media != null && it.eventId != null } == 3 }
    chat.delete(chat.find("Елка: удалить")!!.eventId!!)
    chat.edit(chat.find("Опечатка")!!.eventId!!, "Ёлочные игрушки в коробке")
    two.matrix.stop()
    for (i in 1..130) chat.send("строка $i")
    wait("всё отправлено", 60) { chat.find("строка 130") != null }
    val group = one.matrix.groups.create("Дача", listOf(nina), null).id
    val dacha = one.matrix.chat(group).also { it.open() }
    dacha.send("Кто купит ёлку?")
    two.matrix.start()
    // В группу позвали и написали, пока телефон был выключен.
    wait("пришло") { two.matrix.chats.value.orEmpty().run { size == 2 && single { it.id == room }.preview == "строка 130" } }

    val scope = CoroutineScope(Dispatchers.Default)
    val chats = two.matrix.chats.value.orEmpty()
    val before = chats.single { it.id == room }.unread
    fun <T : Any> Archive.start(limit: Int, pick: (ChatMessage) -> T?) = MutableStateFlow<Archive.Page<T>?>(null).also { page -> scope.launch { look(limit, pick).collect { page.value = it } } }
    val everywhere = two.matrix.archive(chats)
    val query = TextSearch.of("елк")!!
    val began = System.currentTimeMillis()
    val hits = everywhere.start(200) { query.find(it.text) }
    wait("прочитано всё") { hits.value?.state == Archive.State.Complete }
    println("  ${System.currentTimeMillis() - began} мс")
    check("нашлось в обоих чатах, новые сверху, удалённого нет", hits.value!!.found.map { it.message.text } == listOf("Кто купит ёлку?", "Двор и ёлка", "Ёлку привезут утром"))
    check("чат у каждого свой", hits.value!!.found.map { it.chat.id } == listOf(group, room, room))
    val edited = everywhere.start(200) { TextSearch.of("игрушки ЁЛОЧНЫЕ")!!.find(it.text) }
    wait("находится исправленный текст") { edited.value?.run { state == Archive.State.Complete && found.size == 1 } == true }
    val few = everywhere.start(5) { TextSearch.of("строка")!!.find(it.text) }
    wait("первые пять") { few.value?.run { state == Archive.State.Enough && found.map { it.message.text } == (130 downTo 126).map { "строка $it" } } == true }
    chat.delete(hits.value!!.found.last().message.eventId!!)
    wait("удалённое исчезает из найденного") { hits.value!!.found.map { it.message.text } == listOf("Кто купит ёлку?", "Двор и ёлка") }
    val after = two.matrix.chats.value.orEmpty().single { it.id == room }.unread
    println("  непрочитанных было $before, стало $after")
    check("поиск ничего не отмечает прочитанным", before > 0 && after >= before)
    everywhere.close()

    println("— Вложения")
    val shelf = two.matrix.archive(chats.filter { it.id == room })
    val media = shelf.start(60) { it.media }
    wait("все три") { media.value?.run { state == Archive.State.Complete && found.map { it.value.kind } == listOf(Media.Kind.Audio, Media.Kind.File, Media.Kind.Image) } == true }
    val got = File(root, "найденное.pdf")
    two.matrix.open(media.value!!.found[1].value, got) {}
    check("файл открывается", got.length() == 5000L)
    // Переход к найденному
    val theirs = two.matrix.chat(room).also { it.open() }
    check("переход к найденному", theirs.locate(media.value!!.found.last().message.eventId!!))
    shelf.close()
    scope.cancel()
}

/** Администратор есть в контактах у каждого, и убрать его нельзя. */
private suspend fun administrator(admin: Phone, inviter: Phone, root: File, server: String) {
    println("— Администратор")
    val new = inviter.gate.invite("Олег")
    val oleg = Phone("Олег", root).also { it.signIn(GateClient(server).claim(InviteLink.parse(new.link)!!, new.code, it.key, "Android", "Олег", Birthday(5, 6)), server); it.matrix.start() }
    val his = oleg.gate.members()
    check("приглашённый другим человеком видит администратора", his.any { it.userId == admin.matrix.userId && it.isAdmin } && his.any { it.userId == inviter.matrix.userId && !it.isAdmin })
    check("список самого администратора остаётся своим", admin.gate.members().none { it.userId == oleg.matrix.userId })
    refused("удалить его нельзя", "admin_contact") { oleg.gate.removeContact(admin.matrix.userId) }
    admin.gate.presence(true, emptyList())
    check("видно, в сети ли он", oleg.gate.presence(true, listOf(admin.matrix.userId)).single().online)
    val room = oleg.matrix.directRoom(admin.matrix.userId)
    val chat = oleg.matrix.chat(room).also { it.open() }
    wait("написать можно сразу") { try { chat.send("Здравствуйте"); true } catch (_: MatrixError.PeerNotReady) { false } }
    wait("администратор получил") { admin.matrix.chats.value.orEmpty().any { it.id == room && it.preview == "Здравствуйте" } }
    oleg.matrix.close()
}
