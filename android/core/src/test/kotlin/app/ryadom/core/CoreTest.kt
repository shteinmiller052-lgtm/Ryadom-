package app.ryadom.core

import app.ryadom.core.CallMachine.Direction
import app.ryadom.core.CallMachine.Effect
import app.ryadom.core.CallMachine.EndReason
import app.ryadom.core.CallMachine.Input
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class CoreTest {
    private val token = "a2".repeat(16)

    @Test fun inviteLinks() {
        val web = InviteLink.parse("  https://chat.example.ru/i#t=$token\n")
        assertEquals(InviteLink("https://chat.example.ru", token), web)
        assertEquals(web, InviteLink.parse("ryadom://invite?s=chat.example.ru&t=$token"))
        assertEquals("http://chat.ryadom.test:9080", InviteLink.parse("http://chat.ryadom.test:9080/i#t=$token")?.server)
        for (bad in listOf(
            "http://chat.example.ru/i#t=$token", "https://chat.example.ru/x#t=$token", "https://chat.example.ru/i#t=short",
            "ryadom://invite?s=evil.com/x&t=$token", "ryadom://invite?s=a@evil.com&t=$token", "ryadom://invite?s=evil.com%23x&t=$token",
            "https://a@evil.com/i#t=$token", "ryadom://invite?t=$token", "привет", "",
        )) assertNull(InviteLink.parse(bad), bad)
    }

    @Test fun pairingCodeMatchesOtherPlatforms() {
        // Контрольное значение посчитано отдельно: первые 4 байта SHA-256 от строки и ключа.
        assertEquals(EXPECTED_PAIRING, PairingCode.make("claim-1", ByteArray(65) { it.toByte() }))
        val a = DeviceKey.generate().publicKey
        val b = DeviceKey.generate().publicKey
        assertNotEquals(PairingCode.make("x", a) + PairingCode.make("z", a), PairingCode.make("x", b) + PairingCode.make("z", b))
    }

    @Test fun deviceKeySurvivesStorageAndSigns() {
        repeat(300) { // ведущие нули в координатах встречаются примерно раз в 128 ключей
            val key = DeviceKey.generate()
            assertEquals(65, key.publicKey.size)
            assertEquals(4, key.publicKey[0])
        }
        val key = DeviceKey.generate()
        val copy = assertNotNull(DeviceKey.import(key.export()))
        assertContentEquals(key.publicKey, copy.publicKey)
        val signed = copy.sign("id", "redeem", 1_700_000_000)
        val prefix = Base64.getDecoder().decode("MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE") // заголовок SPKI для P-256 и байт 0x04
        val public = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(prefix + key.publicKey.drop(1).toByteArray()))
        assertTrue(Signature.getInstance("SHA256withECDSA").run {
            initVerify(public)
            update("ryadom-claim\nid\nredeem\n1700000000".toByteArray())
            verify(Base64.getDecoder().decode(signed.signature))
        })
        assertNull(DeviceKey.import("мусор"))
    }

    @Test fun invitedChain() {
        fun m(id: String, host: String? = null) = Member(id, id, "member", invitedBy = host)
        val people = listOf(m("@a", "@c"), m("@b", "@a"), m("@c", "@b"), m("@d", "@x"), m("@e", "@c"), m("@f"))
        assertEquals(listOf("@b", "@c", "@e"), Member.invitedBy("@a", people).map { it.userId })
        assertEquals(emptyList<Member>(), Member.invitedBy("@e", people))
    }

    @Test fun birthday() {
        assertEquals("02-29", Birthday.parse("02-29")?.text)
        assertEquals("1960-03-08", Birthday.parse("1960-03-08")?.text)
        assertEquals("8 марта", Birthday.of(8, 3)?.shown)
        for (bad in listOf("1961-02-29", "13-01", "", "a-b", "1-2-3-4", "04-31")) assertNull(Birthday.parse(bad), bad)
        val json = Json { ignoreUnknownKeys = true }
        assertNull(json.decodeFromString(Member.serializer(), """{"userId":"u","displayName":"n","role":"member","birthday":""}""").birthday)
        assertEquals(3, json.decodeFromString(Member.serializer(), """{"userId":"u","displayName":"n","role":"member","createdAt":1,"birthday":"03-08"}""").birthday?.month)
    }

    @Test fun signalsKeepTheIphoneFormat() {
        val candidate = CallSignal.Candidate("c", 0, "0")
        for (body in listOf(CallSignal.Body.Offer("v=0", video = true, restart = false), CallSignal.Body.Answer("v=1"),
            CallSignal.Body.Candidates(listOf(candidate, CallSignal.Candidate("d", 1))), CallSignal.Body.Camera(true), CallSignal.Body.Camera(false), CallSignal.Body.Hangup)) {
            val s = CallSignal("id", "D", body, 1_700_000_000_000)
            assertEquals(s, CallSignal.decode(s.encode()))
        }
        // Так сигнал выглядит на iPhone (порядок полей произвольный).
        val swift = """{"type":"offer","ts":1700000000000,"v":1,"sdp":"x","device":"D","call":"id","restart":true,"video":false}"""
        assertEquals(CallSignal("id", "D", CallSignal.Body.Offer("x", video = false, restart = true), 1_700_000_000_000), CallSignal.decode(swift))
        assertEquals(CallSignal.Body.Candidates(listOf(candidate)), CallSignal.decode("""{"v":1,"call":"i","device":"D","ts":1,"type":"candidates","candidates":[{"sdp":"c","line":0,"mid":"0"}]}""")?.body)
        for (field in listOf("\"v\":1", "\"call\":\"id\"", "\"ts\":1700000000000", "\"video\":false")) {
            assertTrue(field in CallSignal("id", "D", CallSignal.Body.Offer("x"), 1_700_000_000_000).encode(), field)
        }
        assertNull(CallSignal.decode("""{"v":2,"call":"x","device":"d","ts":1,"type":"hangup"}"""))
        assertNull(CallSignal.decode("""{"v":1,"call":"x","device":"d","ts":1,"type":"offer"}"""))
    }

    // Звонок

    private val good = SignalSender("@b", "B1", true)
    private val candidate = CallSignal.Candidate("c", 0, "0")
    private fun signal(body: CallSignal.Body, device: String = "B1") = CallSignal("c", device, body)
    private fun machine(d: Direction) = CallMachine("c", "@b", "A1", d)
    private fun record(s: CallRecord.State, by: String? = null) = Input.Server(CallRecord("c", "@b", "@a", false, s, by))
    private fun CallMachine.receive(body: CallSignal.Body, from: SignalSender = good) = handle(Input.Signal(signal(body, from.deviceId), from))

    @Test fun outgoingHappyPathAndReconnect() {
        val m = machine(Direction.outgoing)
        assertEquals(emptyList(), m.receive(CallSignal.Body.Candidates(listOf(candidate))))
        assertEquals(listOf(Effect.ApplyAnswer("s"), Effect.AddCandidates(listOf(candidate))), m.receive(CallSignal.Body.Answer("s")))
        assertEquals(listOf(Effect.CancelReconnectTimer, Effect.Connected), m.handle(Input.MediaConnected))
        assertEquals(listOf(Effect.StartReconnectTimer, Effect.RestartIce), m.handle(Input.MediaDisconnected))
        assertEquals(listOf(Effect.ApplyAnswer("s2")), m.receive(CallSignal.Body.Answer("s2")))
        assertEquals(listOf(Effect.CancelReconnectTimer, Effect.Connected), m.handle(Input.MediaConnected))
        assertEquals(listOf(Effect.CancelReconnectTimer, Effect.Finish(EndReason.remote)), m.receive(CallSignal.Body.Hangup))
        assertEquals(emptyList(), m.handle(Input.UserEnded))
    }

    /** Те же проверки, что testCamera на iPhone. */
    @Test fun camera() {
        assertEquals(CallSignal.Body.Camera(true), CallSignal.decode("""{"v":1,"call":"x","device":"d","ts":1,"type":"camera","on":true}""")!!.body)
        val m = machine(Direction.incoming)
        assertEquals(listOf(Effect.PeerCamera(true)), m.receive(CallSignal.Body.Offer("o", video = true)))
        assertTrue(m.offersVideo)
        assertEquals(listOf(Effect.PeerCamera(false)), m.receive(CallSignal.Body.Camera(false))) // передумал до ответа
        assertEquals(listOf(Effect.ClaimAnswer, Effect.ApplyOffer("o")), m.handle(Input.UserAnswered))
        assertEquals(listOf(Effect.PeerCamera(true)), m.receive(CallSignal.Body.Camera(true)))
        assertEquals(listOf(Effect.ApplyOffer("o2")), m.receive(CallSignal.Body.Offer("o2", restart = true))) // восстановление связи камеру не трогает
        assertEquals(emptyList(), m.receive(CallSignal.Body.Camera(true), SignalSender("@b", "B1", false)))
        assertEquals(emptyList(), m.receive(CallSignal.Body.Camera(true), SignalSender("@b", "B2", true)))
        val late = machine(Direction.incoming)
        assertEquals(listOf(Effect.ClaimAnswer), late.handle(Input.UserAnswered))
        assertEquals(listOf(Effect.ApplyOffer("o"), Effect.PeerCamera(true)), late.receive(CallSignal.Body.Offer("o", video = true)))
        assertTrue(late.offersVideo)
    }

    @Test fun incomingAnswerBeforeAndAfterOffer() {
        val m = machine(Direction.incoming)
        assertEquals(listOf(Effect.ClaimAnswer), m.handle(Input.UserAnswered))
        assertEquals(listOf(Effect.ApplyOffer("o")), m.receive(CallSignal.Body.Offer("o")))
        val n = machine(Direction.incoming)
        assertEquals(emptyList(), n.receive(CallSignal.Body.Offer("o")))
        assertEquals(emptyList(), n.receive(CallSignal.Body.Candidates(listOf(candidate))))
        assertEquals(listOf(Effect.ClaimAnswer, Effect.ApplyOffer("o"), Effect.AddCandidates(listOf(candidate))), n.handle(Input.UserAnswered))
        assertEquals(listOf(Effect.ApplyOffer("o2")), n.receive(CallSignal.Body.Offer("o2", restart = true)))
    }

    @Test fun impostorsAreIgnored() {
        for (sender in listOf(SignalSender("@b", "B1", false), SignalSender("@evil", "B1", true))) {
            val m = machine(Direction.outgoing)
            assertEquals(emptyList(), m.receive(CallSignal.Body.Answer("x"), sender))
            assertEquals(CallMachine.Phase.Ringing, m.phase)
        }
        val m = machine(Direction.outgoing)
        assertEquals(emptyList(), m.handle(Input.Signal(signal(CallSignal.Body.Answer("x")), SignalSender("@b", "OTHER", true))))
        m.receive(CallSignal.Body.Answer("x"))
        val second = SignalSender("@b", "B2", true)
        assertEquals(emptyList(), m.receive(CallSignal.Body.Hangup, second))
        assertEquals(emptyList(), m.receive(CallSignal.Body.Answer("y"), second))
    }

    @Test fun cancelDeclineElsewhere() {
        fun last(d: Direction, input: Input) = machine(d).handle(input).lastOrNull()
        assertEquals(Effect.Finish(EndReason.missed), last(Direction.incoming, record(CallRecord.State.missed)))
        assertEquals(Effect.Finish(EndReason.elsewhere), last(Direction.incoming, record(CallRecord.State.answered, "A2")))
        assertEquals(Effect.Finish(EndReason.declined), last(Direction.outgoing, record(CallRecord.State.declined)))
        assertNull(last(Direction.outgoing, Input.ReconnectTimeout))
        val m = machine(Direction.incoming)
        m.handle(Input.UserAnswered)
        assertEquals(emptyList(), m.handle(record(CallRecord.State.answered, "A1")))
        assertEquals(listOf(Effect.SendHangup, Effect.ReportDecline, Effect.CancelReconnectTimer, Effect.Finish(EndReason.local)),
            machine(Direction.incoming).handle(Input.UserEnded))
    }

    @Test fun notices() {
        fun chat(date: Long, unread: Int, sender: String? = "@b", content: Boolean = true) = ChatSummary("r", "Мама", "@b", "Привет", date, unread, false, sender, content)
        // Дата новой группы от часов телефона: спешащие часы не должны спрятать первое сообщение, а само появление группы не сообщение.
        val group = chat(1000, 0, null, false).copy(isGroup = true, preview = "")
        NewMessages().run {
            assertEquals(NewMessages.Result(emptyList(), emptyList()), update(listOf(group), null))
            assertEquals(1, update(listOf(group.copy(preview = "Привет", date = 900, unread = 1, lastSender = "@b", isContent = true)), null).show.size)
        }
        assertEquals(listOf("1 участник", "3 участника", "5 участников", "12 участников", "21 участник"), listOf(1, 3, 5, 12, 21).map { counted(it, "участник", "участника", "участников") })
        val n = NewMessages()
        assertEquals(listOf("Привет"), n.update(listOf(chat(10, 1)), null).show.map { it.text })
        assertTrue(n.update(listOf(chat(10, 1)), null).show.isEmpty(), "то же сообщение второй раз не показывается")
        assertTrue(n.update(listOf(chat(11, 2)), "r").show.isEmpty(), "чат открыт")
        assertTrue(n.update(listOf(chat(12, 0, null)), null).show.isEmpty(), "своё сообщение")
        assertEquals("Новое сообщение", n.update(listOf(chat(13, 1, content = false)), null).show.single().text)
        val read = n.update(listOf(chat(13, 0)), null)
        assertEquals(listOf("r"), read.clear)
        assertTrue(NewMessages(n.state.toMutableMap()).update(listOf(chat(13, 1)), null).show.isEmpty(), "после перезапуска старое не повторяется")
    }

    private companion object { const val EXPECTED_PAIRING = "381 208" }

    /** Сбой версии 6: рядом оказались чат с сообщением и чат, где ещё не писали. */
    @Test fun chatsWithoutMessages() {
        fun chat(id: String, date: Long?, pinned: Boolean = false) = ChatSummary(id, id, "@a:x", "", date, 0, pinned)
        val all = listOf(chat("пустой", null), chat("старый", 5), chat("закреплён", null, true), chat("новый", 9), chat("второй пустой", null))
        assertEquals(listOf("закреплён", "новый", "старый", "пустой", "второй пустой"), all.sortedWith(ChatOrder.list).map { it.id })
        fun main(vararg c: ChatSummary) = ChatOrder.preferred(c.toList(), { it.date }, { it.id })?.id
        assertEquals("b", main(chat("a", null), chat("b", 7), chat("c", 3)))
        assertEquals("a", main(chat("b", null), chat("a", null)))
        assertEquals("a", main(chat("b", 7), chat("a", 7)))
    }

    @Test fun onePersonOneChat() {
        fun chat(id: String, peer: String?, date: Long?, unread: Int = 0, pinned: Boolean = false) = ChatSummary(id, id, peer, "текст $id", date, unread, pinned, "@a:x", true)
        val all = ChatOrder.merge(listOf(chat("a1", "@a:x", 5, 2, true), chat("b", "@b:x", 6), chat("a2", "@a:x", 9, 1), chat("a3", "@a:x", null), chat("группа", null, 1), chat("вторая", null, 2)))
        assertEquals(listOf("a2", "b", "группа", "вторая"), all.map { it.id })
        assertEquals(listOf("a2", "a1", "a3"), all[0].rooms)
        assertEquals("текст a2" to 3, all[0].preview to all[0].unread)
        assertTrue(all[0].isFavourite)
        val n = NewMessages()
        assertEquals("a2", n.update(all, null).show.first().room)
        // Старая комната снова стала главной без новых сообщений: второй раз не звеним.
        assertTrue(n.update(ChatOrder.merge(listOf(chat("a1", "@a:x", 8, 3), chat("a2", "@a:x", null))), null).show.none { it.sender == "@a:x" && it.date < 9 })
        assertTrue(NewMessages().update(all.take(1), "a1").show.isEmpty(), "диалог открыт через другую комнату")
        assertEquals(listOf("a2", "a1", "a3"), NewMessages().update(all.take(1).map { it.copy(unread = 0) }, null).clear)
        assertEquals(listOf(1, 2, 3, 3, 4, 9), ChatOrder.braid(listOf(listOf(1, 3, 9), listOf(2, 3), emptyList(), listOf(4))) { it.toLong() })
        assertEquals(emptyList<Int>(), ChatOrder.braid(emptyList<List<Int>>()) { 0L })
    }

    /** Те же числа проверяются в тестах iPhone. */
    @Test fun safetyCodeMatchesIPhone() {
        val code = "90936 03124 58499 39340 90546 48280 79807 17760".split(" ")
        assertEquals(code, SafetyCode.make("@a:x" to "AAA", "@b:x" to "BBB"))
        assertEquals(code, SafetyCode.make("@b:x" to "BBB", "@a:x" to "AAA"))
    }

    @Test fun birthdayCountdown() {
        val today = java.time.LocalDate.of(2026, 12, 23)
        for ((date, left) in listOf((23 to 12) to 0, (24 to 12) to 1, (22 to 12) to 364, (1 to 1) to 9, (29 to 2) to 68)) assertEquals(left, Birthday(date.first, date.second).daysLeft(today), "$date")
        assertEquals(listOf("сегодня", "завтра", "через 2 дня", "через 5 дней", "через 11 дней", "через 21 день", "через 112 дней"), listOf(0, 1, 2, 5, 11, 21, 112).map(Birthday::left))
    }
}
