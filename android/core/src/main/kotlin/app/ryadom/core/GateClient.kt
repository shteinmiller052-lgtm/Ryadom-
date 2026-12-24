package app.ryadom.core

import java.io.IOException
import java.net.URLEncoder
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.time.Duration
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerialName
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

@Serializable
class GateError(val code: String, @SerialName("message") val text: String) : Exception() {
    override val message: String get() = text
}

@Serializable data class ClaimResult(val claimId: String, val displayName: String, val familyName: String, val status: String)
@Serializable data class Credentials(val homeserver: String, val userId: String, val password: String, val displayName: String, val role: String, val newDevice: Boolean) {
    override fun toString() = "Credentials($userId)" // пароль не должен попасть в журнал
}
@Serializable data class Member(
    val userId: String, val displayName: String, val role: String,
    @Serializable(with = BirthdaySerializer::class) val birthday: Birthday? = null,
    /** Для кого было приглашение. Видит только пригласивший. */
    val note: String? = null,
    /** Когда человек вошёл впервые, в секундах. */
    val createdAt: Long = 0,
    val username: String? = null,
    /** Кто пригласил. Приходит только в списке для администратора. */
    val invitedBy: String? = null,
) {
    val isAdmin get() = role == "admin"

    companion object {
        /** Кого пригласил этот человек, кого пригласили они, и так далее. */
        fun invitedBy(user: String, people: List<Member>): List<Member> {
            val found = LinkedHashMap<String, Member>()
            var hosts = setOf(user)
            while (hosts.isNotEmpty()) hosts = people.filter { it.userId != user && it.userId !in found && it.invitedBy in hosts }.onEach { found[it.userId] = it }.map { it.userId }.toSet()
            return found.values.toList()
        }
    }
}
/** То, что видно о человеке, которого ещё нет в контактах. */
@Serializable data class Person(val userId: String, val displayName: String, val username: String = "", val isContact: Boolean = false)
@Serializable data class Me(val userId: String, val displayName: String, val role: String, val deviceId: String, val familyName: String,
    /** Сервер умеет менять имя. У прежних версий сервера этого поля нет. */
    val canRename: Boolean = false,
    /** Короткое имя, пустое, пока не выбрано. `null`: прежний сервер, где все видят всех, а приглашает администратор. */
    val username: String? = null,
    val canInvite: Boolean = false,
    /** На сервере есть общий каталог стикеров. */
    val canStickers: Boolean = false,
    /** На сервере есть ключ к базе гифок. */
    val canGifs: Boolean = false,
) {
    /** Сервер знает о коротких именах и своих контактах. */
    val hasDirectory get() = username != null
    val mayInvite get() = isAdmin || canInvite
    val isAdmin get() = role == "admin"
    /** Так сервер называет того, кто вошёл из старого приложения по приглашению без пометки (server/gate/names.go). */
    val needsName get() = canRename && displayName == "Новый участник"
}
@Serializable internal data class Presence(val people: List<LastSeen>)
@Serializable data class NewInvite(val id: String, val link: String, val code: String, val expiresAt: Long)
/** Приглашение, по которому ещё никто не вошёл. */
@Serializable data class OpenInvite(val id: String, val displayName: String = "", val expiresAt: Long)
@Serializable data class PendingClaim(
    val id: String, val displayName: String, val publicKey: String, val deviceModel: String, val ip: String,
    val createdAt: Long, val newDevice: Boolean,
    /** Как человек назвал себя сам и что администратор написал в приглашении. Прежний сервер этого не присылает. */
    val chosenName: String? = null, val note: String? = null,
) {
    val name get() = chosenName?.ifEmpty { null } ?: displayName
    val pairingCode get() = PairingCode.make(id, runCatching { Base64.getDecoder().decode(publicKey) }.getOrDefault(ByteArray(0)))
}
@Serializable data class FamilyDevice(
    @SerialName("device_id") val deviceId: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("last_seen_ts") val lastSeen: Long? = null,
)
@Serializable data class IceServer(val urls: List<String>, val username: String? = null, val credential: String? = null)
@Serializable data class CallRecord(
    val id: String, val from: String, val to: String, val video: Boolean, val state: State, val answeredBy: String? = null,
) {
    @Serializable enum class State { ringing, answered, ended, missed, declined }
}

/** Клиент сервера `gate`: приглашения, состояние звонков, устройства. */
class GateClient(private val server: String, private val token: (() -> String)? = null) {
    @Serializable private data class Status(val status: String)
    @Serializable private data class Health(val ok: Boolean)
    @Serializable private data class Turn(val iceServers: List<IceServer>)
    @Serializable private data class Started(val call: CallRecord)

    // Регистрация

    /** Сервер отвечает `name_required` и `birthday_required`, пока чего-то не хватает. Прежний сервер об имени не спросит. */
    suspend fun claim(invite: InviteLink, code: String, key: DeviceKey, deviceModel: String, name: String?, birthday: Birthday?, asksName: Boolean = true): ClaimResult =
        send("POST", "invites/claim", ClaimResult.serializer(), buildJsonObject {
            put("token", invite.token); put("code", code); put("publicKey", DeviceKey.base64(key.publicKey))
            put("deviceModel", deviceModel); put("birthday", birthday?.text ?: ""); put("displayName", name ?: ""); put("asksName", asksName)
        })
    suspend fun claimStatus(id: String, key: DeviceKey): String = signed(id, "status", key, Status.serializer()).status
    suspend fun redeem(id: String, key: DeviceKey): Credentials = signed(id, "redeem", key, Credentials.serializer())
    suspend fun completeClaim(id: String) = run("POST", "claims/$id/complete")

    /** В подписи стоит время. Если часы телефона сбиты, первый отказ уже принёс время сервера, и второй раз подпись верная. */
    private suspend fun <T> signed(id: String, action: String, key: DeviceKey, reply: DeserializationStrategy<T>): T {
        suspend fun ask(s: SignedRequest) = send("POST", "claims/$id/$action", reply, buildJsonObject { put("timestamp", s.timestamp); put("signature", s.signature) })
        val first = key.sign(id, action)
        return try { ask(first) } catch (e: GateError) {
            val second = key.sign(id, action)
            if (abs(second.timestamp - first.timestamp) < 60) throw e
            ask(second)
        }
    }

    // Семья

    suspend fun me(): Me = send("GET", "me", Me.serializer())
    suspend fun rename(name: String): Me = send("PUT", "me/name", Me.serializer(), buildJsonObject { put("displayName", name) })
    suspend fun members(): List<Member> = send("GET", "members", ListSerializer(Member.serializer()))
    /** `username_taken`, если имя занято. */
    suspend fun chooseUsername(username: String): Me = send("PUT", "me/username", Me.serializer(), buildJsonObject { put("username", username) })
    /** Поиск только по точному короткому имени. `null`, если такого нет. */
    suspend fun find(username: String): Person? = try { send("GET", "people?username=${escape(username)}", Person.serializer()) } catch (e: GateError) { if (e.code != "not_found") throw e; null }
    /** Карточки людей из общих чатов: тех, кого нет в контактах. */
    suspend fun people(ids: List<String>): List<Person> = send("POST", "people", ListSerializer(Person.serializer()), buildJsonObject { putJsonArray("ids") { ids.forEach { add(it) } } })
    /** Говорит, открыто ли приложение на экране, и спрашивает, когда были в сети эти люди. О невзаимных контактах сервер молчит. */
    suspend fun presence(active: Boolean, ask: Collection<String>): List<LastSeen> =
        send("POST", "presence", Presence.serializer(), buildJsonObject { put("active", active); putJsonArray("ask") { ask.forEach { add(it) } } }).people
    suspend fun addContact(userId: String) = run("PUT", "contacts/${escape(userId)}")
    suspend fun removeContact(userId: String) = run("DELETE", "contacts/${escape(userId)}")
    // Вложения живут на телефонах, а с сервера исчезают, когда их сохранили все. За один раз до 100 штук.
    private fun ids(ids: List<String>, to: String? = null) = buildJsonObject { if (to != null) put("to", to); putJsonArray("ids") { ids.forEach { add(it) } } }
    suspend fun mediaSent(ids: List<String>, to: String) { send("POST", "media/sent", JsonObject.serializer(), ids(ids, to)) }
    suspend fun mediaSaved(ids: List<String>) { send("POST", "media/saved", JsonObject.serializer(), ids(ids)) }
    suspend fun mediaDelete(ids: List<String>) { send("POST", "media/delete", JsonObject.serializer(), ids(ids)) }
    suspend fun invite(note: String): NewInvite = send("POST", "invites", NewInvite.serializer(), buildJsonObject { put("note", note.trim()) })
    suspend fun invites(): List<OpenInvite> = send("GET", "invites", ListSerializer(OpenInvite.serializer()))
    suspend fun revokeInvite(id: String) = run("DELETE", "invites/${escape(id)}")
    suspend fun devices(): List<FamilyDevice> = send("GET", "devices", ListSerializer(FamilyDevice.serializer()))
    suspend fun revokeDevice(id: String) = run("DELETE", "devices/${escape(id)}")
    suspend fun isHealthy(): Boolean = send("GET", "health", Health.serializer()).ok

    // Общий каталог стикеров. Он не зашифрован: наборы видят все, кто есть в приложении, и сервер.

    suspend fun packs(query: String, after: String): PackPage = send("GET", "stickers/packs?query=${escape(query)}&after=${escape(after)}", PackPage.serializer())
    suspend fun pack(id: String): StickerPack = send("GET", "stickers/packs/${escape(id)}", StickerPack.serializer())
    suspend fun sticker(name: StickerName): ByteArray = exchange("GET", "stickers/packs/${escape(name.pack)}/${escape(name.id)}", null)
    suspend fun myPacks(): MyPacks = send("GET", "stickers/mine", MyPacks.serializer())
    suspend fun addPack(id: String) = run("PUT", "stickers/mine/${escape(id)}")
    suspend fun dropPack(id: String) = run("DELETE", "stickers/mine/${escape(id)}")
    /** Черновик: до публикации его видит только автор. */
    suspend fun createPack(title: String): StickerPack = send("POST", "stickers/packs", StickerPack.serializer(), buildJsonObject { put("title", title.trim()) })
    suspend fun editPack(id: String, title: String? = null, order: List<String>? = null, published: Boolean? = null): StickerPack = send("PUT", "stickers/packs/${escape(id)}", StickerPack.serializer(), buildJsonObject {
        if (title != null) put("title", title.trim())
        if (order != null) { put("cover", ""); putJsonArray("order") { order.forEach { add(it) } } } // обложка всегда первая картинка
        if (published != null) put("published", published)
    })
    suspend fun uploadSticker(pack: String, webp: ByteArray): StickerPack.Sticker = json.decodeFromString(StickerPack.Sticker.serializer(), exchange("POST", "stickers/packs/${escape(pack)}/stickers", webp.toRequestBody(WEBP)).decodeToString())
    suspend fun removeSticker(name: StickerName) = run("DELETE", "stickers/packs/${escape(name.pack)}/stickers/${escape(name.id)}")
    /** Удаляет набор у всех: свой или, у администратора, любой опубликованный. */
    suspend fun deletePack(id: String) = run("DELETE", "stickers/packs/${escape(id)}")

    /** Ключ к базе гифок. `null`, если его на сервере нет или база незнакомая. */
    suspend fun gifs(): GifKey? = try { send("GET", "gifs", GifKey.serializer()).takeIf { it.provider == "klipy" && it.key.isNotEmpty() } } catch (e: GateError) { if (e.code != "not_found" && e.code != "http_404") throw e; null } catch (_: SerializationException) { null } // в тексте этой ошибки был бы ключ

    // Звонки

    suspend fun iceServers(): List<IceServer> = send("GET", "turn", Turn.serializer()).iceServers
    suspend fun startCall(id: String, to: String, video: Boolean): CallRecord =
        send("POST", "calls", Started.serializer(), buildJsonObject { put("id", id); put("to", to); put("video", video) }).call
    /** Отвечает сразу, если состояние уже не `known`, иначе ждёт изменения до 25 секунд. */
    suspend fun waitCall(id: String, known: CallRecord.State): CallRecord = send("GET", "calls/${escape(id)}?known=${known.name}", CallRecord.serializer())
    suspend fun answerCall(id: String): CallRecord = send("POST", "calls/${escape(id)}/answer", CallRecord.serializer())
    suspend fun declineCall(id: String): CallRecord = send("POST", "calls/${escape(id)}/decline", CallRecord.serializer())
    suspend fun endCall(id: String): CallRecord = send("POST", "calls/${escape(id)}/end", CallRecord.serializer())

    // Администратор

    /** Пометку видит администратор, имя человек выбирает сам. */
    suspend fun createInvite(note: String): NewInvite = send("POST", "admin/invites", NewInvite.serializer(), buildJsonObject { put("displayName", note.trim().ifEmpty { "Новый участник" }); put("role", "member") })
    /** Приглашение для нового телефона человека, который уже есть в семье. */
    suspend fun createDeviceInvite(userId: String): NewInvite = send("POST", "admin/invites", NewInvite.serializer(), buildJsonObject { put("userId", userId) })
    suspend fun pendingClaims(): List<PendingClaim> = send("GET", "admin/claims", ListSerializer(PendingClaim.serializer()))
    suspend fun decide(claimId: String, approve: Boolean) = run("POST", "admin/claims/$claimId/${if (approve) "approve" else "reject"}")
    suspend fun everyone(): List<Member> = send("GET", "admin/members", ListSerializer(Member.serializer()))
    suspend fun devicesOf(userId: String): List<FamilyDevice> = send("GET", "admin/members/${escape(userId)}/devices", ListSerializer(FamilyDevice.serializer()))
    suspend fun revokeDeviceOf(userId: String, id: String) = run("DELETE", "admin/members/${escape(userId)}/devices/${escape(id)}")
    suspend fun removeMember(userId: String) = run("DELETE", "admin/members/${escape(userId)}")

    // Внутреннее

    private suspend fun run(method: String, path: String) { send(method, path, JsonObject.serializer()) }

    private suspend fun <T> send(method: String, path: String, reply: DeserializationStrategy<T>, body: JsonObject? = null): T =
        json.decodeFromString(reply, exchange(method, path, body?.toString()?.toRequestBody(JSON)).decodeToString())

    private suspend fun exchange(method: String, path: String, body: RequestBody?): ByteArray {
        val request = Request.Builder().url("$server/gate/v1/$path")
            .method(method, body ?: if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody() else null)
        token?.let { request.header("Authorization", "Bearer " + it()) }
        val (code, data) = http.newCall(request.build()).await()
        if (code != 200) {
            throw runCatching { json.decodeFromString(GateError.serializer(), data.decodeToString()) }.getOrElse { GateError("http_$code", "Сервер ответил ошибкой $code") }
        }
        return data
    }

    private suspend fun Call.await(): Pair<Int, ByteArray> = suspendCancellableCoroutine { c ->
        c.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { if (c.isActive) c.resumeWithException(NoConnection(e)) }
            override fun onResponse(call: Call, response: Response) {
                response.headers.getDate("Date")?.let { ServerClock.learn(it.time) }
                val result = runCatching { response.use { it.code to it.body.bytes() } }
                if (c.isActive) result.fold({ c.resume(it) }, { c.resumeWithException(NoConnection(it)) })
            }
        })
    }

    private companion object {
        val JSON = "application/json".toMediaType()
        val WEBP = "image/webp".toMediaType()
        val json = Json { ignoreUnknownKeys = true }
        // Дольше, чем сервер держит ожидание звонка (25 секунд). Перенаправлений быть не должно.
        val http = OkHttpClient.Builder().readTimeout(Duration.ofSeconds(35)).connectTimeout(Duration.ofSeconds(15))
            .followRedirects(false).build()
        fun escape(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    }
}

class NoConnection(cause: Throwable) : IOException(if (isClockFar(cause)) "Проверьте дату и часовой пояс в настройках телефона." else "Нет связи с сервером. Проверьте интернет.", cause)

/** Дата на телефоне сбита так сильно, что срок сертификата сервера кажется прошедшим или ещё не наступившим. */
private fun isClockFar(e: Throwable) = generateSequence(e) { it.cause }.take(10).any { it is CertificateNotYetValidException || it is CertificateExpiredException }
