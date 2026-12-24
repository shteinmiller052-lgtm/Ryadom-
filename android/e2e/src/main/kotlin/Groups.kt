package app.ryadom.e2e

import app.ryadom.matrix.*
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.sin

private const val NOTE = "Голосовое сообщение"
private fun ChatTimeline.has(text: String) = messages.value.any { it.text == text && it.isContent }
private fun ChatTimeline.has(event: GroupEvent) = messages.value.any { it.event == event }

/** Голосовое и группа втроём. `b` и `c` обычные участники сервера. */
suspend fun groups(a: Phone, b: Phone, c: Phone, root: File) {
    val (ua, ub, uc) = listOf(a, b, c).map { it.matrix.userId }
    c.matrix.start()
    c.matrix.onProblem = { place, e -> println("  !! $place $e") }
    val added = CopyOnWriteArrayList<String>()
    c.matrix.onAdded = { _, name, by -> added += name + if (by == ua) "" else " от $by" }

    println("— Группа")
    val photo = ByteArray(5000) { it.toByte() }
    val room = a.matrix.groups.create("Семья", listOf(ub, uc), photo).also { check("все приглашены", it.missed.isEmpty()) }.id
    for (phone in listOf(a, b, c)) wait("группа видна: ${phone.name}") { phone.matrix.chats.value.orEmpty().any { it.id == room && it.isGroup && it.title == "Семья" && it.peerId == null && it.size == 3 && it.date != null } }
    wait("телефон сказал, что его добавили", 5) { added == listOf("Семья") }
    val address = checkNotNull(b.matrix.photoAddress(room))
    check("фото группы видят участники", b.matrix.download(address).contentEquals(photo))
    val (x, y, z) = listOf(a, b, c).map { p -> p.matrix.chat(room).also { it.open() } }
    x.send("Всем привет"); y.send("Привет от второго"); z.send("И от третьего")
    for (t in listOf(x, y, z)) wait("все трое видят все сообщения") { listOf("Всем привет", "Привет от второго", "И от третьего").all(t::has) }
    check("видно, кто написал", x.messages.value.first { it.text == "И от третьего" }.sender == uc)
    println("  строки: " + x.messages.value.mapNotNull { it.event })
    println("  у приглашённого: " + z.messages.value.mapNotNull { it.event })
    check("служебные строки без лишнего", x.messages.value.mapNotNull { it.event }.let { all -> all.size == 2 && all[0] == GroupEvent.Created && (all[1] as GroupEvent.Added).users.toSet() == setOf(ub, uc) })

    println("— Голосовое")
    val file = File(root, "$NOTE.m4a").apply { writeBytes(ByteArray(60_000) { (it * 31).toByte() }) }
    val wave = List(100) { (sin(it / 5f) + 1) / 2 }
    x.send(Outgoing(Media.Kind.Audio, file, "audio/mp4", duration = 7400, wave = wave), null)
    fun ChatTimeline.voice() = messages.value.firstOrNull { it.media?.isVoice == true && it.eventId != null }?.media
    wait("голосовое дошло") { y.voice() != null && z.voice() != null }
    val voice = z.voice()!!
    println("  ${voice.name}, ${voice.mime}, ${voice.duration} мс, волна ${voice.wave.size}: ${voice.wave.take(5)}… до ${voice.wave.max()}")
    check("длительность и волна на месте", voice.duration == 7400L && voice.wave.size == 100 && app.ryadom.core.Wave.shown(voice.wave, 100).zip(app.ryadom.core.Wave.shown(wave, 100)).all { (p, q) -> kotlin.math.abs(p - q) < .01f })
    val target = File(root, "in/voice.m4a")
    c.matrix.open(voice, target) {}
    check("голосовое расшифровалось без потерь", target.readBytes().contentEquals(file.readBytes()))
    wait("в списке чатов «$NOTE»") { c.matrix.chats.value.orEmpty().first { it.id == room }.run { preview == NOTE && lastSender == ua } }

    println("— Права в группе")
    val mine = a.matrix.groups.load(room)
    val theirs = b.matrix.groups.load(room)
    check("создатель управляет группой", mine.run { canAdd && canRemove && canEdit && canAppoint && members.single { it.isAdmin }.userId == ua && members.size == 3 })
    check("участник не управляет", theirs.run { !canAdd && !canRemove && !canEdit && !canAppoint })
    suspend fun denied(name: String, work: suspend () -> Unit) = check(name, try { work(); false } catch (_: Exception) { true })
    denied("сервер не даёт участнику удалить человека") { b.matrix.groups.remove(room, uc) }
    denied("сервер не даёт участнику сменить имя") { b.matrix.groups.rename(room, "Чужое") }
    a.matrix.groups.rename(room, "Наша семья")
    wait("новое имя у всех") { listOf(b, c).all { p -> p.matrix.chats.value.orEmpty().any { it.id == room && it.title == "Наша семья" } } }
    wait("строка о новом имени") { y.has(GroupEvent.Renamed("Наша семья")) }

    println("— Удалить и вернуть")
    a.matrix.groups.remove(room, uc)
    wait("у удалённого группа пропала") { !c.matrix.groups.isInside(room) && c.matrix.chats.value.orEmpty().none { it.id == room } }
    wait("остальные видят, кого больше нет") { y.has(GroupEvent.Left(uc)) }
    x.send("Без третьего")
    wait("второй читает") { y.has("Без третьего") }
    check("сервер не даёт участнику добавить человека", b.matrix.groups.add(room, listOf(uc)) == listOf(uc))
    val direct = a.matrix.directRoom(ub)
    check("группа из двоих не стала личным чатом", direct != room && a.matrix.chats.value.orEmpty().first { it.id == room }.run { isGroup && peerId == null })
    check("создатель возвращает человека", a.matrix.groups.add(room, listOf(uc)).isEmpty())
    wait("вернувшийся снова в группе") { c.matrix.chats.value.orEmpty().any { it.id == room } }
    val z2 = c.matrix.chat(room).also { it.open() }
    x.send("С возвращением")
    wait("вернувшийся читает новое") { z2.has("С возвращением") }
    check("написанное без него не прочитать", z2.messages.value.none { "Без третьего" in it.text })

    println("— Выход единственного администратора")
    a.matrix.groups.leave(room, heir = ub)
    wait("у вышедшего группы нет") { a.matrix.chats.value.orEmpty().none { it.id == room } }
    wait("новый администратор назначен") { b.matrix.groups.load(room).run { canAdd && canEdit && canRemove && members.none { it.userId == ua } } }
    wait("об этом есть строка") { z2.has(GroupEvent.Appointed(listOf(ub))) }
    b.matrix.groups.rename(room, "Мы")
    y.send("Теперь я главный")
    wait("группа живёт дальше") { z2.has("Теперь я главный") && c.matrix.chats.value.orEmpty().any { it.title == "Мы" } }
    for (t in listOf(x, y, z, z2)) t.close()
}
