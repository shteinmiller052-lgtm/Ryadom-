// Сквозная проверка ядра Android на настоящем сервере (см. server/tests/up.sh). Шаги те же, что в ryadom-e2e для iPhone.
// Аргументы: ссылка и код администратора, папка для баз.
package app.ryadom.e2e

import app.ryadom.core.*
import app.ryadom.core.CallMachine.Effect
import app.ryadom.core.CallMachine.Input
import app.ryadom.matrix.*
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.system.exitProcess
import kotlinx.coroutines.*

class Failure(message: String) : Exception(message)
fun check(name: String, ok: Boolean) { println((if (ok) "✓ " else "✗ ") + name); if (!ok) throw Failure(name) }

suspend fun wait(name: String, seconds: Int = 25, ready: suspend () -> Boolean) {
    val end = System.currentTimeMillis() + seconds * 1000
    while (System.currentTimeMillis() < end) { if (ready()) return check(name, true); delay(150) }
    check(name, false)
}

suspend fun refused(name: String, code: String, work: suspend () -> Unit) = check(name, try { work(); false } catch (e: GateError) { e.code == code })

class Phone(val name: String, root: File) : SessionStore {
    val key = DeviceKey.generate()
    val root = File(root, UUID.randomUUID().toString()).apply { mkdirs() }
    @Volatile var stored: StoredSession? = null
    lateinit var matrix: MatrixSession
    lateinit var gate: GateClient
    val signals = CopyOnWriteArrayList<Pair<CallSignal, SignalSender>>()
    override fun load() = stored
    override fun save(session: StoredSession) { stored = session }

    suspend fun signIn(claim: ClaimResult, server: String) {
        val credentials = GateClient(server).redeem(claim.claimId, key)
        matrix = MatrixSession.login(credentials, name, root, ByteArray(32).also(SecureRandom()::nextBytes), this)
        gate = GateClient(server) { stored!!.accessToken }
        gate.completeClaim(claim.claimId)
        matrix.onSignal = { s, from -> signals += s to from }
    }
}

suspend fun run(args: Array<String>) {
    val invite = InviteLink.parse(args[0])!!
    val root = File(args[2])
    val server = invite.server
    val open = GateClient(server)
    val march8 = Birthday(8, 3)

    println("— Регистрация")
    val admin = Phone("Миша", root)
    val c1 = open.claim(invite, args[1], admin.key, "Google Pixel 9", null, march8, asksName = false)
    check("первый администратор входит по приглашению с сервера", c1.status == "approved")
    admin.signIn(c1, server)
    check("роль администратора", admin.gate.me().isAdmin)
    val mama = Phone("Мама", root)
    val new = admin.gate.createInvite("Мама")
    val link = InviteLink.parse(new.link)!!
    refused("неверный код отклонён", "code_wrong") { open.claim(link, if (new.code == "000000") "1" else "000000", mama.key, "x", null, march8, asksName = false) }
    refused("день рождения обязателен", "birthday_required") { open.claim(link, new.code, mama.key, "x", null, null, asksName = false) }
    val c2 = open.claim(link, new.code, mama.key, "Samsung SM-S921B", null, march8, asksName = false)
    check("новый человек входит без ожидания", open.claimStatus(c2.claimId, DeviceKey.import(mama.key.export())!!) == "approved")
    mama.signIn(c2, server)
    val family = mama.gate.members()
    check("оба видят друг друга в составе семьи", family.map { it.userId }.containsAll(listOf(admin.matrix.userId, mama.matrix.userId)))
    check("день рождения виден семье", family.first { it.userId == mama.matrix.userId }.birthday == march8)

    println("— Ключи")
    admin.matrix.start(); mama.matrix.start()
    wait("оба телефона подписаны своими владельцами") { admin.matrix.isDeviceTrusted() && mama.matrix.isDeviceTrusted() }
    val recovery = checkNotNull(mama.matrix.createRecoveryKey(replacing = false))
    check("ключ восстановления создан", recovery.length > 40)

    println("— Сообщения")
    val room = admin.matrix.directRoom(mama.matrix.userId)
    wait("чат появился у мамы сам") { mama.matrix.chats.value.orEmpty().any { it.id == room } }
    val notices = NewMessages()
    notices.update(mama.matrix.chats.value.orEmpty(), null)
    val a = admin.matrix.chat(room).also { it.open() }
    val m = mama.matrix.chat(room).also { it.open() }
    val secret = "Мама, привет! СЕКРЕТ-7319"
    a.send(secret)
    wait("мама прочитала расшифрованное сообщение") { m.messages.value.any { it.text == secret && it.isContent } }
    var shown = listOf<NewMessages.Notice>()
    wait("список чатов даёт текст для уведомления") { shown = notices.update(mama.matrix.chats.value.orEmpty(), null).show; shown.isNotEmpty() }
    check("уведомление: кто и что написал", shown.single().let { it.text == secret && it.sender == admin.matrix.userId && it.room == room })
    val event = m.messages.value.last { it.text == secret }.eventId!!
    m.markRead()
    wait("у отправителя статус «прочитано»") { a.messages.value.any { it.text == secret && it.status == ChatMessage.Status.Read } }
    wait("после прочтения уведомление убирается") { room in notices.update(mama.matrix.chats.value.orEmpty(), null).clear }
    m.react(event, "❤️")
    m.send("И тебе привет", event)
    wait("реакция и ответ дошли") {
        a.messages.value.any { it.reactions.firstOrNull()?.emoji == "❤️" } && a.messages.value.any { it.text == "И тебе привет" && it.quote?.text == secret }
    }
    a.edit(event, "Исправлено")
    wait("правка дошла") { m.messages.value.any { it.text == "Исправлено" && it.isEdited } }
    val extra = "Удалить меня"
    a.send(extra)
    wait("сообщение перед удалением дошло") { m.messages.value.any { it.text == extra } && a.messages.value.any { it.text == extra && it.eventId != null } }
    a.delete(a.messages.value.last { it.text == extra }.eventId!!)
    wait("удаление дошло") { m.messages.value.none { it.text == extra } && m.messages.value.any { it.text == "Сообщение удалено" && !it.isContent } }

    println("— Вложения")
    val photo = File(root, "отпуск.jpg").apply { writeBytes(ByteArray(3_000_000).also(SecureRandom()::nextBytes)) }
    val small = ByteArray(40_000).also(SecureRandom()::nextBytes)
    a.send(Outgoing(Media.Kind.Image, photo, "image/jpeg", 2560, 1920, cover = Outgoing.Cover(small, 800, 600)), "Это мы на море")
    a.send(Outgoing(Media.Kind.Video, photo, "video/mp4", 1280, 720, 12_500, Outgoing.Cover(small, 800, 450)), null)
    a.send(Outgoing(Media.Kind.File, photo, "application/pdf"), null)
    wait("фото, видео и файл дошли") { m.messages.value.mapNotNull { it.media?.kind }.containsAll(listOf(Media.Kind.Image, Media.Kind.Video, Media.Kind.File)) }
    val got = m.messages.value.first { it.media?.kind == Media.Kind.Image }
    check("подпись, размер и имя на месте", got.text == "Это мы на море" && got.media!!.run { width == 2560 && height == 1920 && size == photo.length() && name == photo.name })
    check("длительность видео на месте", m.messages.value.first { it.media?.kind == Media.Kind.Video }.media!!.duration == 12_500L)
    check("миниатюра расшифрована", mama.matrix.localCover(got.media!!).contentEquals(small))
    val opened = File(root, "полученное/фото.jpg")
    mama.matrix.open(got.media!!, opened) {}
    check("файл расшифрован байт в байт", opened.readBytes().contentEquals(photo.readBytes()))
    wait("в списке чатов видно вложение") { mama.matrix.chats.value.orEmpty().any { it.preview == "Файл: ${photo.name}" } }
    val raw = java.net.URI("${server}/_matrix/client/v1/media/download/" + got.media!!.address.removePrefix("mxc://")).toURL().openConnection().apply { setRequestProperty("Authorization", "Bearer " + mama.stored!!.accessToken) }.getInputStream().readBytes()
    check("на сервере только шифротекст", raw.size == photo.length().toInt() && !raw.contentEquals(photo.readBytes()))

    println("— Стикер")
    StickerCatalog.current = StickerCatalog(packs = listOf(StickerCatalog.Pack("kot", "Кот Батон", "mur", listOf(StickerCatalog.Sticker("mur", "😻", "Мур")))))
    val name = StickerName("kot", "mur")
    a.send(Outgoing(Media.Kind.Image, File(root, name.fileName).apply { writeBytes(ByteArray(26_000).also(SecureRandom()::nextBytes)) }, "image/webp", 512, 512), null)
    wait("стикер узнан по имени файла") { m.messages.value.any { it.media?.sticker == name && it.text.isEmpty() && it.media?.mime == "image/webp" } }
    wait("в списке чатов подпись стикера") { mama.matrix.chats.value.orEmpty().any { it.preview == "😻 Стикер" } }

    keeping(admin, mama, a, m, root)

    println("— Перезапуск приложения")
    val before = mama.matrix
    before.close()
    a.send("Пока мама не в сети")
    mama.matrix = MatrixSession.restore(mama.stored!!, mama.root, mama)
    mama.matrix.onSignal = { s, from -> mama.signals += s to from }
    mama.matrix.start()
    check("та же учётная запись и то же устройство", mama.matrix.userId == before.userId && mama.matrix.deviceId == before.deviceId)
    wait("пропущенное сообщение дошло после возвращения") { mama.matrix.chats.value.orEmpty().any { it.preview == "Пока мама не в сети" && it.unread > 0 } }
    val m2 = mama.matrix.chat(room).also { it.open() }
    wait("прежняя переписка на месте") { m2.messages.value.any { it.text == "Исправлено" } }

    println("— Подмена ключа")
    val pins = File(File(admin.root, admin.stored!!.storeId), "pins.json")
    val good = pins.readText()
    pins.writeText("""{"${mama.matrix.userId}":"другой ключ"}""")
    check("отправка остановлена, если ключ собеседника другой", try { a.send("не должно уйти"); false } catch (_: MatrixError.UntrustedIdentity) { true })
    pins.writeText(good)

    println("— Звонок")
    val call = UUID.randomUUID().toString()
    admin.gate.startCall(call, mama.matrix.userId, false)
    val out = CallMachine(call, mama.matrix.userId, admin.matrix.deviceId, CallMachine.Direction.outgoing)
    val inc = CallMachine(call, admin.matrix.userId, mama.matrix.deviceId, CallMachine.Direction.incoming)
    admin.matrix.send(CallSignal(call, admin.matrix.deviceId, CallSignal.Body.Offer("OFFER")), mama.matrix.userId, null)
    wait("предложение звонка пришло от подтверждённого устройства") {
        mama.signals.any { it.first.callId == call && it.second.isTrusted && it.second.userId == admin.matrix.userId }
    }
    mama.signals.forEach { inc.handle(Input.Signal(it.first, it.second)) }
    check("ответ принят логикой звонка", inc.handle(Input.UserAnswered) == listOf(Effect.ClaimAnswer, Effect.ApplyOffer("OFFER")))
    mama.gate.answerCall(call)
    mama.matrix.send(CallSignal(call, mama.matrix.deviceId, CallSignal.Body.Answer("ANSWER")), admin.matrix.userId, admin.matrix.deviceId)
    wait("ответ дошёл до звонящего") { admin.signals.isNotEmpty() }
    val (s, from) = admin.signals.first()
    check("звонящий соединяется именно с маминым телефоном", out.handle(Input.Signal(s, from)) == listOf(Effect.ApplyAnswer("ANSWER")) && out.peerDevice == mama.matrix.deviceId)
    check("выданы адреса TURN", mama.gate.iceServers().any { it.credential != null && it.urls.any { u -> u.startsWith("turns:") } })
    coroutineScope {
        val ended = async { mama.gate.waitCall(call, CallRecord.State.answered) }
        delay(300)
        admin.gate.endCall(call)
        check("отбой виден второму телефону сразу", ended.await().state == CallRecord.State.ended)
    }

    println("— Новый телефон мамы")
    val phone2 = Phone("Мама, новый", root)
    val di = admin.gate.createDeviceInvite(mama.matrix.userId)
    val c3 = open.claim(InviteLink.parse(di.link)!!, di.code, phone2.key, "Xiaomi", null, null, asksName = false)
    refused("новый телефон ждёт решения", "state") { open.redeem(c3.claimId, phone2.key) }
    check("цифры для сверки совпали", admin.gate.pendingClaims().first { it.id == c3.claimId }.pairingCode == PairingCode.make(c3.claimId, phone2.key.publicKey))
    admin.gate.decide(c3.claimId, true)
    phone2.signIn(c3, server)
    check("без ключа восстановления новому телефону не доверяют", phone2.matrix.userId == mama.matrix.userId && !phone2.matrix.isDeviceTrusted())
    phone2.matrix.start()
    val fake = UUID.randomUUID().toString()
    val control = UUID.randomUUID().toString()
    phone2.matrix.send(CallSignal(fake, phone2.matrix.deviceId, CallSignal.Body.Hangup), admin.matrix.userId, null)
    // Контрольный сигнал уходит позже: когда он дошёл, первый точно уже обработан.
    mama.matrix.send(CallSignal(control, mama.matrix.deviceId, CallSignal.Body.Hangup), admin.matrix.userId, null)
    wait("сигнал подписанного телефона дошёл") { admin.signals.any { it.first.callId == control && it.second.isTrusted } }
    check("сигналу неподписанного телефона не доверяют", admin.signals.filter { it.first.callId == fake }.all { !it.second.isTrusted })
    a.send("Только для подписанных СЕКРЕТ-7319")
    wait("старый телефон новое сообщение видит") { m2.messages.value.any { it.text.startsWith("Только для") } }
    wait("чат виден на новом телефоне") { phone2.matrix.chats.value.orEmpty().any { it.id == room } }
    val p2 = phone2.matrix.chat(room).also { it.open() }
    delay(2500)
    check("неподписанный телефон не может прочитать переписку", p2.messages.value.isNotEmpty() && p2.messages.value.none { "СЕКРЕТ" in it.text || it.text == "Исправлено" })
    phone2.matrix.recover(recovery)
    wait("после ключа восстановления телефон подтверждён") { phone2.matrix.isDeviceTrusted() }
    wait("старая переписка открылась") { p2.messages.value.any { it.text == "Исправлено" } }

    twoPhones(admin, mama, phone2, m2, p2, server, root)
    groups(admin, phone2, chosenNames(admin, server, root), root)

    println("— Отзыв потерянного телефона")
    val revoked = CompletableDeferred<Unit>()
    mama.matrix.onRevoked = { revoked.complete(Unit) }
    admin.gate.revokeDeviceOf(mama.matrix.userId, mama.matrix.deviceId)
    refused("отозванный телефон потерял доступ", "unauthorized") { mama.gate.members() }
    wait("приложение узнало об отзыве") { revoked.isCompleted }
    check("новый телефон работает", phone2.gate.members().any { it.userId == mama.matrix.userId })
}

/** Вложения живут на телефонах, а с сервера исчезают, когда их сохранили все. */
suspend fun keeping(from: Phone, to: Phone, own: ChatTimeline, seen: ChatTimeline, root: File) {
    println("— Удаление вложений с сервера")
    var isCheap = false
    var free = Long.MAX_VALUE
    fun keeper(name: String) = MediaKeeper(File(root, "keeper-$name"), MediaKeeper.Conditions({ isCheap }, { free }, { true }))
    val mine = keeper("from")
    val theirs = keeper("to")
    suspend fun look(keeper: MediaKeeper, phone: Phone, peer: Phone) = keeper.look(phone.matrix.chats.value.orEmpty().filter { it.peerId == peer.matrix.userId }, phone.matrix, phone.gate)
    val content = ByteArray(400_000).also(SecureRandom()::nextBytes)
    val small = ByteArray(5000).also(SecureRandom()::nextBytes)
    suspend fun send(name: String, data: ByteArray = content): Media {
        own.send(Outgoing(Media.Kind.Image, File(root, name).apply { writeBytes(data) }, "image/jpeg", 1600, 1200, cover = Outgoing.Cover(small, 800, 600)), null)
        wait("$name: дошло") { seen.messages.value.any { it.media?.name == name } && own.messages.value.any { it.media?.name == name && it.eventId != null && !it.media!!.isLocal } }
        delay(500) // строка списка чатов обновляется следом
        return seen.messages.value.last { it.media?.name == name }.media!!
    }
    var attempt = 0
    suspend fun isGone(media: Media) = try { to.matrix.open(media, File(root, "fresh${attempt++}/x")) {}; false } catch (_: MatrixError.MediaGone) { true }

    val photo = send("a.jpg")
    look(theirs, to, from)
    check("получатель сохранил сам", theirs.place(photo).readBytes().contentEquals(content) && theirs.coverPlace(photo).readBytes().contentEquals(small))
    check("пока сохранил один, файл на сервере", !isGone(photo))
    look(mine, from, to)
    check("отправитель сохранил своё", mine.place(photo).readBytes().contentEquals(content))
    wait("сохранили все, и сервер стёр файл") { isGone(photo) }
    check("на телефоне файл остался", theirs.fetch(to.matrix, photo).readBytes().contentEquals(content) && theirs.fetchCover(to.matrix, photo).contentEquals(small))
    look(keeper("to"), to, from) // журнал с диска: повтор серверу не мешает

    val large = send("большое.jpg", ByteArray(21 shl 20).also(SecureRandom()::nextBytes))
    look(theirs, to, from)
    check("большое без Wi-Fi ждёт", !theirs.isKept(large))
    isCheap = true
    free = 1 shl 20
    look(keeper("to"), to, from)
    check("без места не скачивается", !theirs.isKept(large))
    free = Long.MAX_VALUE
    keeper("to").let { look(it, to, from); check("по Wi-Fi скачалось само", it.isKept(large) && !it.isFull) }

    val second = send("b.jpg")
    val last = keeper("to")
    look(last, to, from)
    check("второе фото сохранено", last.isKept(second))
    val message = own.messages.value.last { it.media?.name == "b.jpg" }
    own.delete(message.eventId!!)
    mine.delete(message.media!!, message.eventId!!, from.gate)
    check("«Удалить у всех» стирает и на сервере", isGone(second))
    wait("собеседник узнал об удалении") { seen.messages.value.any { it.eventId == message.eventId && !it.isContent } }
    own.send("после удаления")
    wait("строка чата обновилась") { to.matrix.chats.value.orEmpty().any { it.peerId == from.matrix.userId && it.preview == "после удаления" } }
    look(last, to, from)
    check("и на телефоне собеседника", !last.isKept(second) && !last.coverPlace(second).exists())
    last.wipe()
    check("при выходе всё стирается", !last.folder.exists())
}

/** Сообщение, застигнутое обрывом, и всё, что написано после него, уходят сами, когда связь вернулась. */
suspend fun outage(a: Phone, b: Phone) {
    val down = System.getenv("RYADOM_NET_DOWN") ?: return println("— Обрыв связи пропущен: не заданы RYADOM_NET_DOWN и RYADOM_NET_UP")
    val up = System.getenv("RYADOM_NET_UP")!!
    fun sh(command: String) = check(command, ProcessBuilder("sh", "-c", command).start().waitFor() == 0)
    println("— Обрыв связи")
    val room = a.matrix.directRoom(b.matrix.userId)
    val x = a.matrix.chat(room).also { it.open() }
    val y = b.matrix.chat(room).also { it.open() }
    sh(down)
    x.send("в обрыв")
    delay(45_000) // SDK успевает исчерпать свои повторы
    println("  без связи: " + x.messages.value.last().status)
    sh(up)
    wait("связь вернулась", 90) { a.matrix.link.value == LinkState.Online && b.matrix.link.value == LinkState.Online }
    x.send("после обрыва")
    wait("оба сообщения дошли", 60) { listOf("в обрыв", "после обрыва").all { t -> y.messages.value.any { it.text == t } } }
}

/** Звонок, переписка и имя общие у всех телефонов человека. */
suspend fun twoPhones(admin: Phone, mama: Phone, phone2: Phone, m2: ChatTimeline, p2: ChatTimeline, server: String, root: File) {
    val open = GateClient(server)
    println("— Два телефона у одного человека")
    val twice = UUID.randomUUID().toString()
    admin.matrix.send(CallSignal(twice, admin.matrix.deviceId, CallSignal.Body.Offer("O")), mama.matrix.userId, null)
    for (phone in listOf(mama, phone2)) wait("вызов звонит на обоих телефонах") { phone.signals.any { it.first.callId == twice && it.second.isTrusted } }
    p2.send("С нового телефона")
    wait("сообщение с одного телефона видно на другом") { m2.messages.value.any { it.text == "С нового телефона" && it.isOwn } }
    val name = "Мама " + UUID.randomUUID().toString().take(8)
    check("имя сменилось", phone2.gate.rename(name).run { displayName == name && canRename })
    check("новое имя видят остальные", admin.gate.members().first { it.userId == mama.matrix.userId }.displayName == name)
    refused("чужое имя занять нельзя", "name_taken") { phone2.gate.rename("МИША") }
    val ownInvite = admin.gate.createDeviceInvite(admin.matrix.userId)
    val own = Phone("Миша, второй", root)
    val ownClaim = open.claim(InviteLink.parse(ownInvite.link)!!, ownInvite.code, own.key, "Samsung SM-A566E", null, null)
    check("для своего второго телефона имя и дату не спрашивают", ownClaim.displayName == "Миша")
    admin.gate.decide(ownClaim.claimId, true)
    own.signIn(ownClaim, server)
    check("второй телефон администратора тоже администратор", own.matrix.userId == admin.matrix.userId && own.gate.me().isAdmin)
}

suspend fun chosenNames(admin: Phone, server: String, root: File): Phone {
    val open = GateClient(server)
    val march8 = Birthday(8, 3)
    println("— Имя при входе")
    val guest = admin.gate.createInvite("сосед Коля"); val chosen = "Николай " + UUID.randomUUID().toString().take(8)
    val entered = Phone(chosen, root)
    suspend fun ask(who: String?, day: Birthday?) = open.claim(InviteLink.parse(guest.link)!!, guest.code, entered.key, "x", who, day)
    refused("сервер просит выбрать имя", "name_required") { ask(null, null) }
    refused("занятое имя не подходит", "name_taken") { ask("миша", null) }
    refused("после имени просит день рождения", "birthday_required") { ask(chosen, null) }
    entered.signIn(ask(chosen, march8), server)
    check("администратор видит имя и свою пометку", admin.gate.members().first { it.userId == entered.matrix.userId }.run { displayName == chosen && note == "сосед Коля" })
    val blank = admin.gate.createInvite("")
    val old = Phone("старая версия", root)
    refused("без пометки имя тоже спрашивают", "name_required") { open.claim(InviteLink.parse(blank.link)!!, blank.code, old.key, "x", null, march8) }
    old.signIn(open.claim(InviteLink.parse(blank.link)!!, blank.code, old.key, "x", null, march8, asksName = false), server)
    check("вошедшему из старой версии предложат имя", old.gate.me().needsName)
    check("имя выбрано", !old.gate.rename("Ольга " + UUID.randomUUID().toString().take(8)).needsName)
    check("остальные пометку не видят", entered.gate.members().all { it.note == null })
    return entered
}

/** Новый человек появляется, когда остальные уже переписываются, и ему пишут, не дожидаясь, пока он всё настроит. */
suspend fun newcomers(args: Array<String>) {
    ServerClock.device = { System.currentTimeMillis() - 5 * 3_600_000 } // часы сбиты: войти и дозвониться это мешать не должно
    val invite = InviteLink.parse(args[0])!!
    val root = File(args[2])
    val open = GateClient(invite.server)
    val day = Birthday(8, 3)
    val admin = Phone("Миша " + UUID.randomUUID().toString().take(6), root)
    admin.signIn(open.claim(invite, args[1], admin.key, "iPhone", null, day, asksName = false), invite.server)
    admin.matrix.start()

    suspend fun approve(name: String): Pair<Phone, ClaimResult> {
        val phone = Phone(name, root)
        val new = admin.gate.createInvite(name)
        val claim = open.claim(InviteLink.parse(new.link)!!, new.code, phone.key, "Android", null, day, asksName = false)
        return phone to claim
    }
    suspend fun ChatTimeline.sees(text: String) = messages.value.any { it.text == text && it.isContent }
    suspend fun talk(who: String, a: Phone, b: Phone) {
        val room = a.matrix.directRoom(b.matrix.userId)
        wait("$who: чат виден обоим") { b.matrix.chats.value.orEmpty().any { it.id == room } }
        check("$who: у обоих это один и тот же чат", b.matrix.directRoom(a.matrix.userId) == room)
        val x = a.matrix.chat(room).also { it.open() }
        val y = b.matrix.chat(room).also { it.open() }
        x.send("туда"); y.send("обратно")
        wait("$who: сообщения дошли в обе стороны") { y.sees("туда") && x.sees("обратно") }
        val id = UUID.randomUUID().toString()
        a.matrix.send(CallSignal(id, a.matrix.deviceId, CallSignal.Body.Offer("O")), b.matrix.userId, null)
        wait("$who: звонок дошёл") { b.signals.any { it.first.callId == id && it.second.isTrusted } }
    }

    println("— Новичку звонят до первого сообщения")
    suspend fun call(a: Phone, b: Phone) = UUID.randomUUID().toString().also { id ->
        check("ключ собеседника не менялся", !a.matrix.hasChangedIdentity(b.matrix.userId))
        a.matrix.send(CallSignal(id, a.matrix.deviceId, CallSignal.Body.Offer("O")), b.matrix.userId, null)
    }
    fun Phone.hears(id: String) = signals.any { it.first.callId == id && it.second.isTrusted }
    val (ready, r) = approve("Знает ключи заранее")
    ready.signIn(r, invite.server); ready.matrix.start()
    ready.matrix.meet(ready.gate.members().map { it.userId })
    call(admin, ready).let { id -> wait("первый же звонок дошёл", 5) { ready.hears(id) } }
    // Прежние версии ключей заранее не узнают: первое предложение теряется, помогают общий чат и повтор
    val (elder, o) = approve("Старая версия")
    elder.signIn(o, invite.server); elder.matrix.start()
    call(admin, elder).let { id -> delay(3000); check("без ключей звонящего предложение теряется", !elder.hears(id)) }
    admin.matrix.directRoom(elder.matrix.userId)
    wait("после общего чата повтор доходит", 15) { val id = call(admin, elder); delay(2000); elder.hears(id) }
    call(elder, admin).let { id -> wait("и обратно", 5) { admin.hears(id) } }

    println("— Второй")
    val (second, c2) = approve("Второй")
    second.signIn(c2, invite.server); second.matrix.start()
    talk("второй", admin, second)

    outage(admin, second)

    println("— Третий, ему пишут во время входа")
    val earlier = admin.gate.members().map { it.userId }.toSet()
    val (third, c3) = approve("Третий")
    coroutineScope {
        val entering = async { third.signIn(c3, invite.server); third.matrix.start() }
        var id: String? = null
        while (id == null) { id = admin.gate.members().firstOrNull { it.userId !in earlier }?.userId; delay(20) }
        val room = admin.matrix.directRoom(id)
        val chat = admin.matrix.chat(room).also { it.open() }
        wait("сообщение принято, как только у третьего появились ключи") { try { chat.send("сразу"); true } catch (_: MatrixError.PeerNotReady) { false } }
        entering.await()
        check("второй не видит третьего: у каждого свои контакты", second.gate.members().none { it.userId == id })
        wait("третий вошёл в чат") { third.matrix.chats.value.orEmpty().any { it.id == room } }
        val theirs = third.matrix.chat(room).also { it.open() }
        wait("сообщение ушло") { chat.messages.value.any { it.text == "сразу" && it.status in listOf(ChatMessage.Status.Sent, ChatMessage.Status.Read) } }
        wait("третий прочитал то, что ему написали во время входа") { theirs.messages.value.any { it.text == "сразу" } }
        talk("третий", admin, third)
    }
    talk("второй и третий", second, third)

    println("— Четвёртый, оба открывают чат одновременно")
    val (fourth, c4) = approve("Четвёртый")
    fourth.signIn(c4, invite.server); fourth.matrix.start()
    coroutineScope {
        val a = async { admin.matrix.directRoom(fourth.matrix.userId) }
        val b = async { fourth.matrix.directRoom(admin.matrix.userId) }
        a.await(); b.await()
    }
    wait("оба выбирают один чат") { admin.matrix.directRoom(fourth.matrix.userId) == fourth.matrix.directRoom(admin.matrix.userId) }
    wait("в списке у каждого один чат с другим") { listOf(admin to fourth, fourth to admin).all { (x, y) -> x.matrix.chats.value.orEmpty().count { it.peerId == y.matrix.userId } == 1 } }
    talk("четвёртый", admin, fourth)

    println("— Две комнаты с одним человеком")
    val old = admin.matrix.directRoom(second.matrix.userId)
    val x = admin.matrix.chat(old).also { it.open() }
    val y = second.matrix.chat(old).also { it.open() }
    // Так вторую комнату создавала прежняя версия приложения.
    val extra = second.matrix.client.createRoom(org.matrix.rustcomponents.sdk.CreateRoomParameters(
        name = null, isEncrypted = true, isDirect = true, visibility = org.matrix.rustcomponents.sdk.RoomVisibility.Private, preset = org.matrix.rustcomponents.sdk.RoomPreset.TRUSTED_PRIVATE_CHAT,
        invite = listOf(admin.matrix.userId), historyVisibilityOverride = org.matrix.rustcomponents.sdk.RoomHistoryVisibility.Invited))
    fun row(p: Phone, peer: Phone) = p.matrix.chats.value.orEmpty().filter { it.peerId == peer.matrix.userId }
    wait("в списке по-прежнему один чат из двух комнат") { listOf(row(admin, second), row(second, admin)).all { it.size == 1 && it[0].rooms.size == 2 } }
    val direct = second.matrix.room(extra).also { it.open {} }
    direct.send("во вторую комнату")
    wait("сообщение второй комнаты видно в открытом чате") { x.sees("во вторую комнату") && y.sees("во вторую комнату") }
    check("старые сообщения на месте и раньше", x.messages.value.indexOfFirst { it.text == "туда" } in 0 until x.messages.value.indexOfFirst { it.text == "во вторую комнату" })
    check("номера сообщений не повторяются", x.messages.value.let { m -> m.map { it.id }.toSet().size == m.size })
    x.send("новое")
    wait("новое сообщение ушло туда, где писали последним") { direct.messages.any { it.text == "новое" } }
    x.send("ответ на старое", x.messages.value.first { it.text == "обратно" }.eventId)
    wait("ответ ушёл в комнату самого сообщения") { y.messages.value.any { it.text == "ответ на старое" && it.quote?.text == "обратно" } && direct.messages.none { it.text == "ответ на старое" } }
    x.react(x.messages.value.first { it.text == "во вторую комнату" }.eventId!!, "👍")
    wait("реакция дошла") { y.messages.value.any { it.text == "во вторую комнату" && it.reactions.isNotEmpty() } }
    y.markRead(); x.markRead()
    wait("прочитано всё") { row(admin, second).single().unread == 0 && row(second, admin).single().unread == 0 }
    admin.matrix.setPinned(row(admin, second).single(), true)
    wait("диалог закреплён") { row(admin, second).single().isFavourite }
    admin.matrix.setPinned(row(admin, second).single(), false)
    wait("диалог откреплён") { !row(admin, second).single().isFavourite }
}

/** У каждого свои контакты, приглашают все, человека находят по короткому имени. */
suspend fun strangers(args: Array<String>) {
    val invite = InviteLink.parse(args[0])!!
    val root = File(args[2])
    val open = GateClient(invite.server)
    val day = Birthday(8, 3)
    val admin = Phone("Миша " + UUID.randomUUID().toString().take(6), root)
    admin.signIn(open.claim(invite, args[1], admin.key, "iPhone", admin.name, day), invite.server)
    admin.matrix.start()
    suspend fun enter(host: Phone, name: String): Phone {
        val new = host.gate.invite("для: $name")
        check("$name: приглашение в списке неиспользованных", host.gate.invites().any { it.id == new.id })
        return Phone(name, root).also { it.signIn(open.claim(InviteLink.parse(new.link)!!, new.code, it.key, "Android", name, day), invite.server); it.matrix.start() }
    }
    suspend fun Phone.sees(other: Phone) = gate.members().any { it.userId == other.matrix.userId }

    println("— Приглашают все")
    val nina = enter(admin, "Нина")
    val marti = enter(nina, "Марти")
    check("пригласивший и приглашённый видят друг друга", nina.sees(marti) && marti.sees(nina) && nina.sees(admin))
    check("остальные друг друга не видят", !admin.sees(marti) && !marti.sees(admin))
    check("пометка видна только пригласившему", nina.gate.members().single { it.userId == marti.matrix.userId }.note == "для: Марти" && marti.gate.members().none { !it.note.isNullOrEmpty() })
    check("администратор видит всех и кто кого пригласил", admin.gate.everyone().single { it.userId == marti.matrix.userId }.invitedBy == nina.matrix.userId)
    refused("остальным общий список закрыт", "forbidden") { nina.gate.everyone() }
    nina.gate.invite("лишнее").let { nina.gate.revokeInvite(it.id); check("приглашение отменено", nina.gate.invites().none { i -> i.id == it.id }) }

    println("— Короткое имя")
    check("пока не выбрано", marti.gate.me().run { hasDirectory && username == "" && canInvite })
    val name = "marti_" + UUID.randomUUID().toString().take(6)
    check("выбрано", marti.gate.chooseUsername(name).username == name)
    refused("занятое не отдаётся", "username_taken") { admin.gate.chooseUsername(name) }
    check("находится по точному имени", admin.gate.find(name).let { it?.userId == marti.matrix.userId && it.displayName == "Марти" && !it.isContact })
    check("по части имени не находится", admin.gate.find(name.dropLast(1)) == null)

    println("— Незнакомый")
    val room = admin.matrix.directRoom(marti.matrix.userId)
    val x = admin.matrix.chat(room).also { it.open() }
    wait("сообщение незнакомому уходит") { try { x.send("Привет, это Миша"); true } catch (_: MatrixError.PeerNotReady) { false } }
    wait("чат появился у него") { marti.matrix.chats.value.orEmpty().any { it.id == room && it.peerId == admin.matrix.userId } }
    val y = marti.matrix.chat(room).also { it.open() }
    wait("сообщение прочитано") { y.messages.value.any { it.text == "Привет, это Миша" } }
    check("карточка из общего чата", marti.gate.people(listOf(admin.matrix.userId)).single().displayName == admin.name)
    refused("позвонить нельзя, пока он не в контактах", "not_contact") { admin.gate.startCall(UUID.randomUUID().toString(), marti.matrix.userId, false) }
    admin.gate.addContact(marti.matrix.userId)
    check("добавлен у одного", admin.sees(marti) && !marti.sees(admin))
    check("день рождения скрыт, пока добавление не взаимное", admin.gate.members().single { it.userId == marti.matrix.userId }.birthday == null)
    val id = UUID.randomUUID().toString()
    admin.gate.startCall(id, marti.matrix.userId, false)
    admin.matrix.send(CallSignal(id, admin.matrix.deviceId, CallSignal.Body.Offer("O")), marti.matrix.userId, null)
    wait("теперь звонок доходит") { marti.signals.any { it.first.callId == id && it.second.isTrusted } }
    marti.gate.declineCall(id)

    println("— Блокировка")
    nina.matrix.chat(nina.matrix.directRoom(marti.matrix.userId)).also { it.open() }.send("Я здесь посторонняя")
    wait("в другом чате есть сообщение") { marti.matrix.chats.value.orEmpty().any { it.preview == "Я здесь посторонняя" } }
    marti.matrix.setBlocked(admin.matrix.userId, true)
    wait("человек в списке заблокированных") { admin.matrix.userId in marti.matrix.blocked.value }
    x.send("Ты тут?")
    delay(4000)
    val hidden = marti.matrix.chat(room).also { it.open() }
    check("его сообщение не показано", hidden.messages.value.none { it.text == "Ты тут?" })
    marti.matrix.setBlocked(admin.matrix.userId, false)
    x.send("А теперь?")
    val again = marti.matrix.chat(room).also { it.open() }
    wait("после разблокировки сообщения приходят") { again.messages.value.any { it.text == "А теперь?" } }
    // Перемена списка заблокированных стирает у SDK сохранённую переписку всех чатов, даже посторонних.
    delay(3000)
    wait("последнее сообщение другого чата на месте") { marti.matrix.chats.value.orEmpty().any { it.preview == "Я здесь посторонняя" } }
    admin.gate.removeContact(marti.matrix.userId)
    check("удалён из контактов", !admin.sees(marti))
}

fun main(args: Array<String>) {
    val scenarios = mapOf<String?, suspend (Array<String>) -> Unit>("newcomers" to ::newcomers, "strangers" to ::strangers, "people" to ::people, "start" to ::start, "links" to ::links, "archive" to ::archive, "packs" to ::packs)
    val ok = runBlocking { runCatching { val scenario = scenarios[args.getOrNull(3)]; if (scenario != null) scenario(args) else run(args) } }
    ok.exceptionOrNull()?.let { println("СБОЙ: $it"); if (it !is Failure) it.printStackTrace() } ?: println("ВСЁ ПРОШЛО")
    exitProcess(if (ok.isSuccess) 0 else 1)
}
