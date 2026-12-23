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
    val c1 = open.claim(invite, args[1], admin.key, "Google Pixel 9", march8)
    check("первый администратор входит по приглашению с сервера", c1.status == "approved")
    admin.signIn(c1, server)
    check("роль администратора", admin.gate.me().isAdmin)
    val mama = Phone("Мама", root)
    val new = admin.gate.createInvite("Мама")
    val link = InviteLink.parse(new.link)!!
    refused("неверный код отклонён", "code_wrong") { open.claim(link, if (new.code == "000000") "1" else "000000", mama.key, "x", march8) }
    refused("день рождения обязателен", "birthday_required") { open.claim(link, new.code, mama.key, "x", null) }
    val c2 = open.claim(link, new.code, mama.key, "Samsung SM-S921B", march8)
    refused("до решения администратора входа нет", "state") { open.redeem(c2.claimId, mama.key) }
    check("цифры для сверки совпали", admin.gate.pendingClaims().first().pairingCode == PairingCode.make(c2.claimId, mama.key.publicKey))
    admin.gate.decide(c2.claimId, true)
    check("заявка одобрена", open.claimStatus(c2.claimId, DeviceKey.import(mama.key.export())!!) == "approved")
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
    val c3 = open.claim(InviteLink.parse(di.link)!!, di.code, phone2.key, "Xiaomi", null)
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

    println("— Отзыв потерянного телефона")
    val revoked = CompletableDeferred<Unit>()
    mama.matrix.onRevoked = { revoked.complete(Unit) }
    admin.gate.revokeDeviceOf(mama.matrix.userId, mama.matrix.deviceId)
    refused("отозванный телефон потерял доступ", "unauthorized") { mama.gate.members() }
    wait("приложение узнало об отзыве") { revoked.isCompleted }
    check("новый телефон работает", phone2.gate.members().any { it.userId == mama.matrix.userId })
}

fun main(args: Array<String>) {
    val ok = runBlocking { runCatching { run(args) } }
    ok.exceptionOrNull()?.let { println("СБОЙ: $it"); if (it !is Failure) it.printStackTrace() } ?: println("ВСЁ ПРОШЛО")
    exitProcess(if (ok.isSuccess) 0 else 1)
}
