package app.ryadom.e2e

import app.ryadom.core.*
import app.ryadom.matrix.*
import java.io.File
import kotlinx.coroutines.delay

private fun ChatTimeline.has(text: String) = messages.value.any { it.text == text && it.isContent }

/** Новый человек в чате не получает сообщений молча, а лента переживает обрыв связи. */
suspend fun people(args: Array<String>) {
    val invite = InviteLink.parse(args[0])!!
    val root = File(args[2])
    val open = GateClient(invite.server)
    val day = Birthday(8, 3)
    val one = Phone("Миша " + java.util.UUID.randomUUID().toString().take(6), root)
    one.signIn(open.claim(invite, args[1], one.key, "iPhone", one.name, day), invite.server)
    one.matrix.start()
    suspend fun enter(name: String): Phone {
        val new = one.gate.invite("для: $name")
        return Phone(name, root).also { it.signIn(open.claim(InviteLink.parse(new.link)!!, new.code, it.key, "Android", name, day), invite.server); it.matrix.start() }
    }
    val two = enter("Нина")
    val third = enter("Марти")
    for (p in listOf(one, two, third)) p.matrix.onProblem = { place, e -> println("  !! ${p.name}: $place $e") }
    val (peer, stranger) = two.matrix.userId to third.matrix.userId
    suspend fun refusal(chat: ChatTimeline, text: String = "проверка состава"): RoomChange? = try { chat.send(text); null } catch (e: MatrixError.RoomChanged) { e.change }

    println("— Лишний в личном чате")
    val room = one.matrix.directRoom(peer)
    val chat = one.matrix.chat(room).also { it.open() }
    wait("вдвоём отправка идёт") { try { refusal(chat, "Привет") == null } catch (_: MatrixError.PeerNotReady) { false } }
    wait("чат у собеседника") { two.matrix.chats.value.orEmpty().any { it.id == room && it.peerId == one.matrix.userId } }
    val theirs = two.matrix.chat(room).also { it.open() }
    wait("дошло") { theirs.has("Привет") }
    two.matrix.requireSame(one.matrix.userId)
    // Сообщение написано без связи, а третьего приглашают, пока её нет.
    val raw = one.matrix.client.getRoom(room)!!
    raw.timeline().use { switchQueues(it, on = emptyList(), off = listOf(raw)) }
    raw.timeline().send(org.matrix.rustcomponents.sdk.messageEventContentNew(org.matrix.rustcomponents.sdk.MessageType.Text(org.matrix.rustcomponents.sdk.TextMessageContent("Написано без связи", null))))
    raw.inviteUserById(stranger)
    wait("третий приглашён: отправка остановлена") { chat.change() == RoomChange.Strangers(listOf(stranger)) }
    check("и сообщение не принято", refusal(chat) == RoomChange.Strangers(listOf(stranger)))
    check("звонок остановлен", try { one.matrix.requireSame(peer); false } catch (_: MatrixError.RoomChanged) { true })
    check("чат остался чатом с этим человеком", one.matrix.directRoom(peer) == room && one.matrix.chats.value.orEmpty().single { it.id == room }.run { peerId == peer && !isGroup })
    wait("третий вошёл") { third.matrix.client.getRoom(room)?.membership() == org.matrix.rustcomponents.sdk.Membership.JOINED }
    wait("собеседник тоже остановлен") { refusal(theirs) == RoomChange.Strangers(listOf(stranger)) }
    one.matrix.stop(); one.matrix.start()
    delay(4000)
    check("после возврата связи неушедшее стоит", !theirs.has("Написано без связи") && refusal(chat) == RoomChange.Strangers(listOf(stranger)))
    chat.expel(listOf(stranger))
    wait("лишнего убрали: отправка идёт") { refusal(chat, "Снова вдвоём") == null }
    wait("придержанное ушло") { theirs.has("Написано без связи") && theirs.has("Снова вдвоём") }
    raw.setName("Группа")
    wait("чат переименовали: отправка остановлена") { refusal(chat) == RoomChange.Renamed && refusal(theirs) == RoomChange.Renamed }
    wait("в списке он всё ещё личный") { two.matrix.chats.value.orEmpty().single { it.id == room }.run { peerId == one.matrix.userId && !isGroup } }

    println("— Новые в группе")
    val group = one.matrix.groups.create("Состав", listOf(peer), null).also { check("приглашены все", it.missed.isEmpty()) }.id
    wait("группа видна второму") { two.matrix.chats.value.orEmpty().any { it.id == group && it.isGroup } }
    val mine = one.matrix.chat(group).also { it.open() }
    val yours = two.matrix.chat(group).also { it.open() }
    check("первый показ группы без вопроса", refusal(yours) == null)
    check("своя группа без вопроса", refusal(mine) == null)
    check("добавлен третий", one.matrix.groups.add(group, listOf(stranger)).isEmpty())
    repeat(6) { check("кого добавил сам, о том не спрашивают", refusal(mine) == null); delay(300) }
    wait("второй узнаёт о новом до отправки") { refusal(yours, "Тайна") == RoomChange.Newcomers(listOf(stranger)) }
    wait("видно, кто добавил") { yours.messages.value.any { it.sender == one.matrix.userId && stranger in (it.event as? GroupEvent.Added)?.users.orEmpty() } }
    two.matrix.stop(); two.matrix.start()
    delay(3000)
    check("после возврата связи всё так же стоит", refusal(yours) == RoomChange.Newcomers(listOf(stranger)))
    val other = two.matrix.chat(two.matrix.directRoom(stranger)).also { it.open() }
    check("в другой чат отправка идёт", refusal(other) == null)
    yours.accept(listOf(stranger))
    check("после «Понятно» отправка идёт", refusal(yours, "Теперь все знают") == null)
    wait("дошло до всех") { mine.has("Теперь все знают") }
    one.matrix.groups.remove(group, stranger)
    wait("третьего удалили") { yours.messages.value.any { it.event == GroupEvent.Left(stranger) } && refusal(yours) == null }
    one.matrix.groups.add(group, listOf(stranger))
    wait("вернувшийся снова новый") { yours.change() == RoomChange.Newcomers(listOf(stranger)) }
    yours.accept(listOf(stranger))

    println("— Лента после обрыва")
    val names = (1..12).map { "до обрыва $it" }
    for (text in names) mine.send(text)
    wait("всё пришло") { names.all(yours::has) }
    two.matrix.stop()
    val missed = (1..30).map { "без связи $it" }
    for (text in missed) mine.send(text)
    wait("отправлено") { mine.messages.value.none { it.status == ChatMessage.Status.Sending } }
    two.matrix.start()
    wait("открытый чат ничего не потерял") { (names + missed).all(yours::has) }
    val shown = yours.messages.value.map { it.text }.filter { it in names || it in missed }
    check("и порядок прежний", shown == names + missed)
}
