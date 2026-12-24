package app.ryadom.e2e

import app.ryadom.core.*
import app.ryadom.matrix.*
import java.io.File
import kotlinx.coroutines.delay

/** Карточка контакта, переход к исходному сообщению и закрепление. */
suspend fun links(args: Array<String>) {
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
    suspend fun ChatTimeline.sent(text: String): String { send(text); wait("отправлено: $text") { find(text) != null }; return find(text)!!.eventId!! }

    println("— Карточка контакта")
    val room = one.matrix.directRoom(two.matrix.userId)
    val chat = one.matrix.chat(room).also { it.open() }
    wait("чат у собеседника") { two.matrix.chats.value.orEmpty().any { it.id == room } }
    val theirs = two.matrix.chat(room).also { it.open() }
    wait("отправка идёт") { try { chat.send("Начало"); true } catch (_: MatrixError.PeerNotReady) { false } }
    wait("дошло") { theirs.find("Начало") != null }
    val first = chat.find("Начало")!!.eventId!!
    for (name in listOf("Марти", "Аня & \"Ко\" <дача>", "Два\u00a0слова")) {
        val card = ContactCard.of("@marti:chat.example", name, "marti_77")!!
        chat.send(card, first)
        wait("карточка дошла: $name") { theirs.messages.value.any { it.card == card && it.text == card.body && it.quote?.eventId == first } }
        check("и у себя она карточка", chat.messages.value.any { it.card == card })
    }
    chat.send("Контакт: Марти (@marti_77)")
    wait("похожий текст это не карточка") { theirs.messages.value.lastOrNull()?.run { text == "Контакт: Марти (@marti_77)" && card == null } == true }
    wait("в списке чатов понятная строка") { two.matrix.chats.value.orEmpty().single { it.id == room }.preview == "Контакт: Марти (@marti_77)" }

    println("— Закрепление")
    check("в личном чате могут оба", chat.canPin() && theirs.canPin())
    val address = chat.sent("Адрес: Лесная, 12")
    chat.pin(address, true)
    wait("закреплённое видят оба") { listOf(chat, theirs).all { it.pins.value.map { m -> m.text } == listOf("Адрес: Лесная, 12") } }
    theirs.pin(first, true)
    wait("второе встало по времени") { listOf(chat, theirs).all { it.pins.value.map { m -> m.text } == listOf("Начало", "Адрес: Лесная, 12") } }
    chat.edit(address, "Адрес: Лесная, 14")
    wait("правка видна и в полоске") { theirs.pins.value.lastOrNull()?.text == "Адрес: Лесная, 14" }
    theirs.pin(address, false)
    wait("открепить может другой") { listOf(chat, theirs).all { it.pins.value.map { m -> m.text } == listOf("Начало") } }
    val gone = chat.sent("Лишнее")
    chat.pin(gone, true)
    wait("закреплено") { theirs.pins.value.size == 2 }
    chat.delete(gone)
    wait("удалённое из полоски пропало") { listOf(chat, theirs).all { it.pins.value.map { m -> m.text } == listOf("Начало") } }

    println("— Переход к старому сообщению")
    theirs.close()
    two.matrix.stop()
    for (i in 1..130) chat.send("строка $i")
    wait("всё отправлено") { chat.find("строка 130") != null }
    chat.send("Ответ на самое первое", first)
    wait("ответ ушёл") { chat.find("Ответ на самое первое") != null }
    two.matrix.start()
    wait("пришло") { two.matrix.chats.value.orEmpty().single { it.id == room }.preview == "Ответ на самое первое" }
    val again = two.matrix.chat(room).also { it.open() }
    wait("цитата догрузилась сама") { again.find("Ответ на самое первое")?.quote == ChatMessage.Quote(one.matrix.userId, "Начало", first) }
    check("начала в ленте ещё нет", again.messages.value.none { it.eventId == first })
    wait("закреплённое видно сразу") { again.pins.value.map { it.text } == listOf("Начало") }
    check("переход находит его", again.locate(first) && again.messages.value.any { it.eventId == first })
    val lines = again.messages.value.map { it.text }.filter { it.startsWith("строка ") }
    check("по дороге ничего не потеряно", lines == (1..130).map { "строка $it" })
    check("чужого сообщения нет", !again.locate("\$net:chat.example"))

    println("— Закрепление в группе")
    val group = one.matrix.groups.create("Поездка", listOf(two.matrix.userId), null).id
    wait("группа видна второму") { two.matrix.chats.value.orEmpty().any { it.id == group && it.isGroup } }
    val mine = one.matrix.chat(group).also { it.open() }
    val yours = two.matrix.chat(group).also { it.open() }
    check("в группе закрепляет администратор", mine.canPin() && !yours.canPin())
    mine.pin(mine.sent("Сбор в девять"), true)
    wait("видят все") { yours.pins.value.map { it.text } == listOf("Сбор в девять") }
    delay(1000)
    check("служебных строк об этом нет", yours.messages.value.count { it.event != null } == yours.messages.value.count { it.event != null && it.event != GroupEvent.Photo } && yours.messages.value.last().text == "Сбор в девять")
}
