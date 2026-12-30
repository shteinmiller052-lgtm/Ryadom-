package app.ryadom.matrix

import app.ryadom.core.CallHistoryItem
import app.ryadom.core.CallMachine
import java.time.Duration
import java.util.IdentityHashMap
import app.ryadom.core.ChatOrder
import app.ryadom.core.ContactCard
import app.ryadom.core.Gif
import app.ryadom.core.StickerName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.rustcomponents.sdk.AttachmentKind
import org.matrix.rustcomponents.sdk.AudioInfo
import org.matrix.rustcomponents.sdk.EditedContent
import org.matrix.rustcomponents.sdk.EmbeddedEventDetails
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.EventSendState
import org.matrix.rustcomponents.sdk.FileInfo
import org.matrix.rustcomponents.sdk.FormattedBody
import org.matrix.rustcomponents.sdk.ImageInfo
import org.matrix.rustcomponents.sdk.MessageFormat
import org.matrix.rustcomponents.sdk.MessageType
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.QueueWedgeError
import org.matrix.rustcomponents.sdk.ReceiptType
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.TextMessageContent
import org.matrix.rustcomponents.sdk.ThumbnailInfo
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener
import org.matrix.rustcomponents.sdk.UploadParameters
import org.matrix.rustcomponents.sdk.UploadSource
import org.matrix.rustcomponents.sdk.VideoInfo
import org.matrix.rustcomponents.sdk.messageEventContentNew
import uniffi.matrix_sdk_base.EncryptionState

data class ChatMessage(
    val id: String, val eventId: String?, val sender: String, val isOwn: Boolean, val text: String, val date: Long,
    val isEdited: Boolean,
    /** Настоящий текст, а не служебная строка вроде «Сообщение удалено». */
    val isContent: Boolean,
    val quote: Quote?, val reactions: List<Reaction>, val status: Status,
    /** Вложение. Подпись к нему лежит в `text` и может быть пустой. */
    val media: Media? = null,
    /** Служебная строка группы. Имена в неё подставляет экран. */
    val event: GroupEvent? = null,
    /** Человек, которым поделились. Текст при этом остаётся тем, что видят старые версии. */
    val card: ContactCard? = null,
    /** Гифка по ссылке. Текст при этом пустой. */
    val gif: Gif? = null,
    /** Звонок между сообщениями. Он есть только на этом телефоне, в чат ничего не отправляется. */
    val call: CallHistoryItem? = null,
) {
    sealed interface Status {
        data object Sending : Status
        /** Вложение загружается, доля от 0 до 1. */
        data class Uploading(val part: Float) : Status
        data object Sent : Status
        data object Read : Status
        data class Failed(val reason: String) : Status
    }
    data class Reaction(val emoji: String, val count: Int, val isMine: Boolean)
    /** `sender == null`: само сообщение ещё не загружено. */
    data class Quote(val sender: String?, val text: String, val eventId: String)

    companion object {
        /** Вставляет звонки по времени. Те, что старше загруженного, ждут, пока до них долистают. */
        fun withCalls(messages: List<ChatMessage>, calls: List<CallHistoryItem>, me: String, isWhole: Boolean): List<ChatMessage> {
            val since = messages.firstOrNull()?.date
            val rows = calls.filter { isWhole || since != null && it.startedAt >= since }.sortedBy { it.startedAt }.map {
                val isOwn = it.direction == CallMachine.Direction.outgoing
                ChatMessage("call " + it.id, null, if (isOwn) me else it.peer, isOwn, it.line, it.startedAt, isEdited = false, isContent = false, quote = null, reactions = emptyList(), status = Status.Sent, call = it)
            }
            return if (rows.isEmpty()) messages else ChatOrder.braid(listOf(messages, rows)) { it.date }
        }

        internal fun text(type: MessageType): String = when (type) {
            is MessageType.Text -> if (Gif.parse(type.content.body) != null) "GIF" else type.content.body
            is MessageType.Emote -> type.content.body
            is MessageType.Notice -> type.content.body
            is MessageType.Image -> type.content.caption ?: StickerName.parse(type.content.filename)?.label ?: "Фотография"
            is MessageType.Video -> type.content.caption ?: "Видео"
            is MessageType.Audio -> if (type.content.voice != null) "Голосовое сообщение" else type.content.caption ?: ("Файл: " + type.content.filename)
            is MessageType.File -> type.content.caption ?: ("Файл: " + type.content.filename)
            is MessageType.Gallery -> "Фотографии"
            is MessageType.Location -> "Местоположение"
            is MessageType.Other -> type.body
        }

        internal fun isContent(content: TimelineItemContent) = (content as? TimelineItemContent.MsgLike)?.content?.kind is MsgLikeKind.Message

        internal fun preview(content: TimelineItemContent): String {
            val like = (content as? TimelineItemContent.MsgLike)?.content ?: return ""
            return when (val kind = like.kind) {
                is MsgLikeKind.Message -> text(kind.content.msgType)
                MsgLikeKind.Redacted -> "Сообщение удалено"
                is MsgLikeKind.UnableToDecrypt -> "Сообщение пока не расшифровано"
                else -> "Сообщение"
            }
        }
    }
}

/**
 * Открытый диалог. Обычно это одна комната, но если их с одним человеком несколько, ленты сложены по времени.
 * Ответ, реакция, правка и удаление идут в комнату самого сообщения, а новое сообщение туда, где писали последним.
 */
class ChatTimeline internal constructor(val roomId: String, first: RoomTimeline, private val session: MatrixSession) {
    /** Закреплённые сообщения, старые первыми. Удалённых и нерасшифрованных здесь нет. */
    private val _pins = MutableStateFlow<List<ChatMessage>>(emptyList())
    val pins: StateFlow<List<ChatMessage>> = _pins
    private val pinned = mutableMapOf<String, RoomTimeline>()
    @Volatile private var parts = listOf(first)
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages
    /** Начало переписки уже загружено. */
    private val _isWhole = MutableStateFlow(false)
    val isWhole: StateFlow<Boolean> = _isWhole
    private var work: Job? = null

    suspend fun open() {
        parts.first().open(::update)
        session.scope.launch { watchPins(parts.first().roomId) }
        work = session.scope.launch {
            // Вторая комната может появиться и тогда, когда чат уже открыт.
            session.chats.collect { all ->
                val rooms = all?.firstOrNull { roomId in it.rooms }?.rooms.orEmpty()
                for (id in rooms - parts.map { it.roomId }.toSet()) try {
                    val part = session.room(id)
                    parts = parts + part
                    part.open(::update)
                    watchPins(id)
                } catch (e: CancellationException) { throw e } catch (e: Exception) { session.problem("вторая комната", e) }
            }
        }
    }

    fun close() { work?.cancel(); parts.forEach { it.close() }; synchronized(pinned) { isClosed = true; pinned.values.forEach { it.close() } } }
    private var isClosed = false

    private suspend fun watchPins(id: String) {
        try {
            session.subscribe(parts.map { it.roomId }) // о закреплённых сервер рассказывает только подписанным чатам
            val pins = session.pins(id)
            synchronized(pinned) { if (isClosed) return; pinned[id] = pins }
            pins.open(::updatePins)
            if (synchronized(pinned) { isClosed }) pins.close()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { session.problem("закреплённые", e) }
    }
    private fun updatePins() = synchronized(pinned) { _pins.value = pinned.values.flatMap { it.messages }.filter { it.isContent && it.eventId != null }.sortedBy { it.date } }

    suspend fun canPin(): Boolean = parts.all { it.canPin() }
    suspend fun pin(eventId: String, on: Boolean) {
        val part = if (on) partOf(eventId) else synchronized(pinned) { pinned.entries.firstOrNull { (_, p) -> p.messages.any { it.eventId == eventId } }?.key }?.let { id -> parts.firstOrNull { it.roomId == id } } ?: partOf(eventId)
        part.pin(eventId, on)
    }

    /** Догружает переписку, пока в ней не найдётся это сообщение. `false`, если до самого начала его нет. */
    suspend fun locate(eventId: String): Boolean {
        fun isHere(all: List<ChatMessage>) = all.any { it.eventId == eventId }
        while (!isHere(messages.value)) {
            val before = messages.value.size
            // Последняя порция приходит в ленту чуть позже, чем становится известно, что она последняя.
            if (loadOlder()) return withTimeoutOrNull(1500) { messages.first(::isHere) } != null
            if (messages.value.size == before) delay(100)
        }
        return true
    }

    @Synchronized
    private fun update() {
        // Вторая комната присоединяется, когда загрузилась: открытая переписка при этом не мигает.
        val parts = parts.filterIndexed { i, p -> i == 0 || p.isLoaded }
        // Пока у одной комнаты прошлое не догружено, более старое из другой не показываем: иначе в середине ленты были бы дыры.
        val since = parts.filter { !it.isComplete && !it.isStuck }.mapNotNull { it.messages.firstOrNull()?.date }.maxOrNull()
        val lists = parts.map { p -> if (since == null || parts.size == 1) p.messages else p.messages.filter { it.date >= since } }
        _messages.value = ChatOrder.braid(lists) { it.date }
        _isWhole.value = parts.all { it.isComplete }
    }

    /** `true`, если начало переписки уже загружено. */
    suspend fun loadOlder(): Boolean {
        val part = parts.filter { !it.isComplete }.maxByOrNull { it.messages.firstOrNull()?.date ?: Long.MAX_VALUE } ?: return true
        part.loadOlder()
        return parts.all { it.isComplete }
    }

    private fun main() = ChatOrder.preferred(parts, { it.messages.lastOrNull()?.date }, { it.roomId })!!
    private fun partOf(eventId: String) = parts.firstOrNull { p -> p.messages.any { it.eventId == eventId } } ?: main()
    private fun partById(id: String) = parts.firstOrNull { p -> p.messages.any { it.id == id } }

    /** Лишний человек в личном чате или новый в группе. */
    suspend fun change(): RoomChange? { for (part in parts) part.change()?.let { return it }; return null }
    /** Новых людей группы увидели и согласны писать дальше. */
    suspend fun accept(newcomers: List<String>) { for (part in parts) part.accept(newcomers) }
    /** Убирает посторонних из личного чата. Комнат с одним человеком бывает две, а лишний обычно только в одной. */
    suspend fun expel(users: List<String>) { for (part in parts) part.expel(users) }

    suspend fun changedIdentities(): List<String> = parts.flatMap { it.changedIdentities() }.distinct()
    suspend fun send(text: String, replyTo: String? = null) = (replyTo?.let(::partOf) ?: main()).send(text, replyTo)
    suspend fun send(card: ContactCard, replyTo: String? = null) = (replyTo?.let(::partOf) ?: main()).send(card.body, replyTo, card.html)
    suspend fun send(file: Outgoing, caption: String?, replyTo: String? = null) = (replyTo?.let(::partOf) ?: main()).send(file, caption, replyTo)
    suspend fun edit(eventId: String, text: String) = partOf(eventId).edit(eventId, text)
    suspend fun retry(id: String) { partById(id)?.retry(id) }
    suspend fun discard(id: String) { partById(id)?.discard(id) }
    suspend fun delete(eventId: String) = partOf(eventId).delete(eventId)
    suspend fun react(eventId: String, emoji: String) = partOf(eventId).react(eventId, emoji)
    suspend fun markRead() { for (part in parts) part.markRead() }
}

internal fun List<TimelineDiff>.applyTo(items: List<TimelineItem>): List<TimelineItem> {
    val list = items.toMutableList()
    for (d in this) when (d) {
        is TimelineDiff.Append -> list += d.values
        TimelineDiff.Clear -> list.clear()
        is TimelineDiff.PushFront -> list.add(0, d.value)
        is TimelineDiff.PushBack -> list.add(d.value)
        TimelineDiff.PopFront -> list.removeFirstOrNull()
        TimelineDiff.PopBack -> list.removeLastOrNull()
        is TimelineDiff.Insert -> list.add(d.index.toInt(), d.value)
        is TimelineDiff.Set -> list[d.index.toInt()] = d.value
        is TimelineDiff.Remove -> list.removeAt(d.index.toInt())
        is TimelineDiff.Truncate -> list.subList(d.length.toInt(), list.size).clear()
        is TimelineDiff.Reset -> { list.clear(); list += d.values }
    }
    return list
}

/** Лента одной комнаты. */
internal class RoomTimeline(private val room: Room, private val timeline: Timeline, private val session: MatrixSession,
    /** Только читает: сама ничего не догружает. Так живут закреплённые, поиск и список вложений. */
    private val isPassive: Boolean = false) {
    val roomId: String = room.id()
    private var items = listOf<TimelineItem>()
    private var handle: TaskHandle? = null
    private var history: Job? = null
    private var restoring: Job? = null
    private var onChange: () -> Unit = {}
    @Volatile var messages = listOf<ChatMessage>()
        private set
    /** Начало переписки уже загружено. */
    @Volatile var isComplete = false
        private set

    /** Начальная загрузка закончилась, удачно или нет. */
    @Volatile var isLoaded = false
        private set
    /** Прошлое сейчас не загрузить, например нет сети. */
    @Volatile var isStuck = false
        private set

    suspend fun open(onChange: () -> Unit) {
        this.onChange = onChange
        handle = timeline.addListener(object : TimelineListener {
            override fun onUpdate(diff: List<TimelineDiff>) = session.guarded("лента") { apply(diff) }
        })
        if (isPassive) return
        // Прошлое догружается отдельно: на плохой связи это долго, а писать можно сразу.
        history = session.scope.launch {
            // Первая порция часто состоит из одних служебных событий.
            try { repeat(5) { if (!isComplete && messages.size < 20) loadOlder() } } catch (e: CancellationException) { throw e } catch (_: Exception) {}
            isLoaded = true
            onChange()
        }
    }

    suspend fun loadOlder(count: Int = 40) {
        val before = isComplete to isStuck
        try { isComplete = timeline.paginateBackwards(count.toUShort()); isStuck = false } catch (e: CancellationException) { throw e } catch (e: Exception) { isStuck = true; throw e } finally { if (before != isComplete to isStuck) onChange() }
    }

    fun close() { history?.cancel(); restoring?.cancel(); handle?.cancel() }

    @Synchronized
    private fun apply(diffs: List<TimelineDiff>) {
        val before = items.size
        items = diffs.applyTo(items)
        messages = render(items)
        onChange()
        if (!isPassive && items.size + 1 < before) restore(before)
    }

    /** После обрыва связи сервер присылает только последнее, и SDK начинает ленту заново. Возвращаем то, что было на экране. */
    private fun restore(count: Int) {
        if (restoring?.isActive == true) return
        restoring = session.scope.launch {
            try { for (attempt in 1..10) { loadOlder(); if (isComplete || size() >= count.coerceAtMost(200)) break } } catch (e: CancellationException) { throw e } catch (_: Exception) {} // дальше догрузит прокрутка
        }
    }

    @Synchronized private fun size() = items.size

    private fun render(items: List<TimelineItem>): List<ChatMessage> {
        val me = room.ownUserId()
        val result = mutableListOf<ChatMessage>()
        var readUpTo = -1
        val isGroup = !room.rawName().isNullOrEmpty()
        val known = rows
        rows = IdentityHashMap(items.size)
        for (item in items) {
            val row = (known[item] ?: read(item, me, isGroup)).also { rows[item] = it }
            if (row.event != null) {
                val last = result.lastOrNull()
                val merged = GroupEvent.merge(last?.event, row.event, last?.sender == row.message?.sender)
                if (last != null && merged != null) result[result.lastIndex] = last.copy(event = merged) else row.message?.let(result::add)
            } else row.message?.let(result::add)
            if (row.isRead) readUpTo = result.lastIndex // прочитано всё, что выше
        }
        return result.distinctBy { it.id }.mapIndexed { i, m -> if (i <= readUpTo && m.isOwn && m.status == ChatMessage.Status.Sent) m.copy(status = ChatMessage.Status.Read) else m }
    }

    /** Разобранная строка ленты. Сами строки SDK не меняются, а заменяются, поэтому разбирать их снова при каждой перемене незачем. */
    private class Row(val message: ChatMessage?, val event: GroupEvent?, val isRead: Boolean)
    private var rows = IdentityHashMap<TimelineItem, Row>()

    private fun read(item: TimelineItem, me: String, isGroup: Boolean): Row {
            val event = item.asEvent() ?: return Row(null, null, false)
            val isRead = event.readReceipts.keys.any { it != me }
            val like = (event.content as? TimelineItemContent.MsgLike)?.content
            if (like == null) {
                val change = if (isGroup) GroupEvent.from(event.content, event.sender) else null
                return Row(change?.let {
                    ChatMessage(roomId + item.uniqueId().id, null, event.sender, event.isOwn, "", event.timestamp.toLong(), isEdited = false, isContent = false, quote = null, reactions = emptyList(), status = ChatMessage.Status.Sent, event = change)
                }, change, isRead)
            }
            val kind = like.kind
            val media = (kind as? MsgLikeKind.Message)?.let { Media.from(it.content.msgType) }
            val plain = ((kind as? MsgLikeKind.Message)?.content?.msgType as? MessageType.Text)?.content
            val gif = plain?.let { Gif.parse(it.body) }
            val text = when (kind) {
                is MsgLikeKind.Message -> if (media != null) media.caption else if (gif != null) "" else ChatMessage.text(kind.content.msgType)
                MsgLikeKind.Redacted -> "Сообщение удалено"
                is MsgLikeKind.UnableToDecrypt -> "Сообщение пока не расшифровано"
                else -> "Это сообщение не поддерживается"
            }
            val quote = like.inReplyTo?.let { reply ->
                val source = reply.event()
                if (source is EmbeddedEventDetails.Ready) ChatMessage.Quote(source.sender, ChatMessage.preview(source.content), reply.eventId())
                else ChatMessage.Quote(null, "Сообщение", reply.eventId()).also { if (source is EmbeddedEventDetails.Unavailable && !isPassive) (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.let { fetchQuote(it.eventId) } }
            }
            val status = when (val s = event.localSendState) {
                is EventSendState.NotSentYet -> s.progress?.progress?.takeIf { it.total > 0uL }?.let { ChatMessage.Status.Uploading(it.current.toFloat() / it.total.toFloat()) } ?: ChatMessage.Status.Sending
                // Сетевая ошибка: сообщение остаётся в очереди и уйдёт само.
                is EventSendState.SendingFailed -> if (s.isRecoverable) ChatMessage.Status.Sending else ChatMessage.Status.Failed(explain(s.error))
                is EventSendState.Sent, null -> ChatMessage.Status.Sent
            }
            return Row(ChatMessage(
                id = roomId + item.uniqueId().id, eventId = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId,
                sender = event.sender, isOwn = event.isOwn, text = text, date = event.timestamp.toLong(),
                isEdited = (kind as? MsgLikeKind.Message)?.content?.isEdited == true, isContent = kind is MsgLikeKind.Message, quote = quote,
                reactions = event.reactions.map { r -> ChatMessage.Reaction(r.key, r.senders.size, r.senders.any { it.senderId == me }) },
                status = status, media = media, card = plain?.let { ContactCard.parse(it.body, it.formatted?.body) }, gif = gif,
            ), null, isRead)
    }

    /** Ответили на то, что в ленту ещё не загружено. */
    private fun fetchQuote(reply: String) {
        if (!fetching.add(reply)) return
        session.scope.launch { try { timeline.fetchDetailsForEvent(reply) } catch (e: CancellationException) { throw e } catch (e: Exception) { session.problem("цитата", e) } }
    }
    private val fetching: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun explain(error: QueueWedgeError): String = when (error) {
        is QueueWedgeError.InsecureDevices -> "Не отправлено: у собеседника есть неподтверждённое устройство."
        is QueueWedgeError.IdentityViolations -> "Не отправлено: ключ безопасности собеседника изменился. Сверьте его голосом."
        QueueWedgeError.CrossVerificationRequired -> "Не отправлено: сначала подтвердите этот телефон ключом восстановления."
        QueueWedgeError.ExpiredAccessToken -> "Не отправлено: доступ этого телефона отозван."
        QueueWedgeError.MissingMediaContent, is QueueWedgeError.InvalidMimeType -> "Не отправлено: файл повреждён."
        is QueueWedgeError.GenericApiError -> "Не отправлено. Проверьте интернет и повторите."
    }

    // Действия

    private fun content(text: String, html: String? = null) = messageEventContentNew(MessageType.Text(TextMessageContent(text, html?.let { FormattedBody(MessageFormat.Html, it) })))

    /**
     * Чат мог потерять шифрование, а собеседник сменить ключ только при вмешательстве,
     * поэтому проверяем и то и другое перед каждой отправкой.
     */
    private suspend fun requireEncryption() {
        if (room.encryptionState() != EncryptionState.ENCRYPTED) throw MatrixError.NotEncrypted()
        session.resume(room)?.let { throw MatrixError.RoomChanged(it) }
        // Сообщение, отправленное раньше ключей, собеседник не прочитал бы уже никогда.
        // В группу таких не добавляют, а если ключи пропали у одного, остальные ждать не должны.
        if (room.rawName().isNullOrEmpty() && members().any { session.hasNoKeys(it) }) throw MatrixError.PeerNotReady()
        changedIdentities().firstOrNull()?.let {
            throw MatrixError.UntrustedIdentity(runCatching { room.memberDisplayName(it) }.getOrNull() ?: "собеседник")
        }
    }

    private suspend fun members(): Set<String> = session.others(room, isGroup = !room.rawName().isNullOrEmpty())

    suspend fun change(): RoomChange? = session.change(room)
    suspend fun accept(newcomers: List<String>) { session.book.accept(roomId, newcomers); session.resume(room) }
    suspend fun expel(users: List<String>) {
        val here = (change() as? RoomChange.Strangers)?.users.orEmpty()
        for (user in here) if (user in users) room.kickUser(user, null)
    }

    /** Участники, чей ключ безопасности стал другим. Без сети сверка идёт по сохранённым данным. */
    suspend fun changedIdentities(): List<String> =
        members().filter { runCatching { session.hasChangedIdentity(it) }.getOrDefault(false) }

    suspend fun send(text: String, replyTo: String? = null, html: String? = null) {
        requireEncryption()
        if (replyTo != null) timeline.sendReply(content(text, html), replyTo) else timeline.send(content(text, html))
    }

    /** Файл шифруется на телефоне до загрузки. Он нужен до конца отправки только SDK: тот сразу делает свою копию. */
    suspend fun send(file: Outgoing, caption: String?, replyTo: String? = null) {
        requireEncryption()
        val size = file.file.length().toULong()
        val cover = file.cover?.let { ThumbnailInfo(it.height.toULong(), it.width.toULong(), "image/jpeg", it.data.size.toULong()) }
        val coverSource = file.cover?.let { UploadSource.Data(it.data, "thumbnail.jpg") }
        val kind = when (file.kind) {
            Media.Kind.Image -> AttachmentKind.Image(ImageInfo(file.height.toULong(), file.width.toULong(), file.mime, size, cover, null, null, null), coverSource)
            Media.Kind.Video -> AttachmentKind.Video(VideoInfo(Duration.ofMillis(file.duration), file.height.toULong(), file.width.toULong(), file.mime, size, cover, null, null), coverSource)
            Media.Kind.Audio -> AudioInfo(Duration.ofMillis(file.duration), size, file.mime).let { info -> file.wave?.let { AttachmentKind.Voice(info, it) } ?: AttachmentKind.Audio(info) }
            Media.Kind.File -> AttachmentKind.File(FileInfo(file.mime, size, null, null))
        }
        timeline.sendAttachment(UploadParameters(UploadSource.File(file.file.path), caption?.ifBlank { null }, null, null, replyTo), kind).join()
    }

    suspend fun edit(eventId: String, text: String) {
        requireEncryption()
        timeline.edit(EventOrTransactionId.EventId(eventId), EditedContent.RoomMessage(content(text)))
    }

    // Неотправленное сообщение задерживает все следующие, пока его не повторят или не уберут.

    suspend fun retry(id: String) {
        requireEncryption()
        handleOf(id)?.tryResend()
    }

    suspend fun discard(id: String) { handleOf(id)?.abort(null) }

    @Synchronized
    private fun handleOf(id: String) = items.firstOrNull { roomId + it.uniqueId().id == id }?.asEvent()?.lazyProvider?.getSendHandle()

    suspend fun delete(eventId: String) = timeline.redactEvent(EventOrTransactionId.EventId(eventId), null)
    suspend fun react(eventId: String, emoji: String) { timeline.toggleReaction(EventOrTransactionId.EventId(eventId), emoji) }
    /** Сервер видит только номера закреплённых сообщений, но не их текст. */
    suspend fun canPin(): Boolean = runCatching { room.getPowerLevels().canOwnUserPinUnpin() }.getOrDefault(false)
    suspend fun pin(eventId: String, on: Boolean) { if (on) timeline.pinEvent(eventId) else timeline.unpinEvent(eventId) }
    suspend fun markRead() { runCatching { timeline.markAsRead(ReceiptType.READ) } }
}
