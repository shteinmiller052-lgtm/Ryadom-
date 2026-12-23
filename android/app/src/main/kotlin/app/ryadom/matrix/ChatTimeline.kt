package app.ryadom.matrix

import java.time.Duration
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.matrix.rustcomponents.sdk.AttachmentKind
import org.matrix.rustcomponents.sdk.EditedContent
import org.matrix.rustcomponents.sdk.EmbeddedEventDetails
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.EventSendState
import org.matrix.rustcomponents.sdk.FileInfo
import org.matrix.rustcomponents.sdk.ImageInfo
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
    data class Quote(val sender: String, val text: String)

    companion object {
        internal fun text(type: MessageType): String = when (type) {
            is MessageType.Text -> type.content.body
            is MessageType.Emote -> type.content.body
            is MessageType.Notice -> type.content.body
            is MessageType.Image -> type.content.caption ?: "Фотография"
            is MessageType.Video -> type.content.caption ?: "Видео"
            is MessageType.Audio -> "Голосовое сообщение"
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

/** Открытый чат: лента, отправка, ответы, реакции, правка и удаление. */
class ChatTimeline internal constructor(private val room: Room, private val timeline: Timeline, private val session: MatrixSession) {
    val roomId: String = room.id()
    private var items = listOf<TimelineItem>()
    private var handle: TaskHandle? = null
    private var history: Job? = null
    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages

    suspend fun open() {
        handle = timeline.addListener(object : TimelineListener {
            override fun onUpdate(diff: List<TimelineDiff>) = session.guarded("лента") { apply(diff) }
        })
        // Прошлое догружается отдельно: на плохой связи это долго, а писать можно сразу.
        history = session.scope.launch { runCatching { loadOlder() } }
    }

    /** `true`, если начало переписки уже загружено. */
    suspend fun loadOlder(): Boolean = timeline.paginateBackwards(40u)

    fun close() { history?.cancel(); handle?.cancel() }

    @Synchronized
    private fun apply(diffs: List<TimelineDiff>) {
        val list = items.toMutableList()
        for (d in diffs) when (d) {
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
        items = list
        _messages.value = render(list)
    }

    private fun render(items: List<TimelineItem>): List<ChatMessage> {
        val me = room.ownUserId()
        val result = mutableListOf<ChatMessage>()
        var readUpTo = -1
        for (item in items) {
            val event = item.asEvent() ?: continue
            if (event.readReceipts.keys.any { it != me }) readUpTo = result.size // включая это сообщение
            val like = (event.content as? TimelineItemContent.MsgLike)?.content ?: continue
            val kind = like.kind
            val media = (kind as? MsgLikeKind.Message)?.let { Media.from(it.content.msgType) }
            val text = when (kind) {
                is MsgLikeKind.Message -> if (media != null) media.caption else ChatMessage.text(kind.content.msgType)
                MsgLikeKind.Redacted -> "Сообщение удалено"
                is MsgLikeKind.UnableToDecrypt -> "Сообщение пока не расшифровано"
                else -> "Это сообщение не поддерживается"
            }
            val quote = (like.inReplyTo?.event() as? EmbeddedEventDetails.Ready)?.let { ChatMessage.Quote(it.sender, ChatMessage.preview(it.content)) }
            val status = when (val s = event.localSendState) {
                is EventSendState.NotSentYet -> s.progress?.progress?.takeIf { it.total > 0uL }?.let { ChatMessage.Status.Uploading(it.current.toFloat() / it.total.toFloat()) } ?: ChatMessage.Status.Sending
                // Сетевая ошибка: сообщение остаётся в очереди и уйдёт само.
                is EventSendState.SendingFailed -> if (s.isRecoverable) ChatMessage.Status.Sending else ChatMessage.Status.Failed(explain(s.error))
                is EventSendState.Sent, null -> ChatMessage.Status.Sent
            }
            result += ChatMessage(
                id = item.uniqueId().id, eventId = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId,
                sender = event.sender, isOwn = event.isOwn, text = text, date = event.timestamp.toLong(),
                isEdited = (kind as? MsgLikeKind.Message)?.content?.isEdited == true, isContent = kind is MsgLikeKind.Message, quote = quote,
                reactions = event.reactions.map { r -> ChatMessage.Reaction(r.key, r.senders.size, r.senders.any { it.senderId == me }) },
                status = status, media = media,
            )
        }
        return result.distinctBy { it.id }.mapIndexed { i, m -> if (i <= readUpTo && m.isOwn && m.status == ChatMessage.Status.Sent) m.copy(status = ChatMessage.Status.Read) else m }
    }

    private fun explain(error: QueueWedgeError): String = when (error) {
        is QueueWedgeError.InsecureDevices -> "Не отправлено: у собеседника есть неподтверждённое устройство."
        is QueueWedgeError.IdentityViolations -> "Не отправлено: ключ безопасности собеседника изменился. Сверьте его голосом."
        QueueWedgeError.CrossVerificationRequired -> "Не отправлено: сначала подтвердите этот телефон ключом восстановления."
        QueueWedgeError.ExpiredAccessToken -> "Не отправлено: доступ этого телефона отозван."
        QueueWedgeError.MissingMediaContent, is QueueWedgeError.InvalidMimeType -> "Не отправлено: файл повреждён."
        is QueueWedgeError.GenericApiError -> "Не отправлено. Проверьте интернет и повторите."
    }

    // Действия

    private fun content(text: String) = messageEventContentNew(MessageType.Text(TextMessageContent(text, null)))

    /**
     * Чат мог потерять шифрование, а собеседник сменить ключ только при вмешательстве,
     * поэтому проверяем и то и другое перед каждой отправкой.
     */
    private suspend fun requireEncryption() {
        if (room.encryptionState() != EncryptionState.ENCRYPTED) throw MatrixError.NotEncrypted()
        // Сообщение, отправленное раньше ключей, собеседник не прочитал бы уже никогда.
        if (members().any { session.hasNoKeys(it) }) throw MatrixError.PeerNotReady()
        changedIdentities().firstOrNull()?.let {
            throw MatrixError.UntrustedIdentity(runCatching { room.memberDisplayName(it) }.getOrNull() ?: "собеседник")
        }
    }

    /** В только что созданном чате состава на телефоне ещё нет, и без запроса проверка ключей никого бы не проверила. */
    private suspend fun members(): List<String> = runCatching { withTimeoutOrNull(10_000) { room.activeHumanMemberIds() } }.getOrNull()
        ?: runCatching { room.activeHumanMemberIdsNoSync() }.getOrDefault(emptyList())

    /** Участники, чей ключ безопасности стал другим. Без сети сверка идёт по сохранённым данным. */
    suspend fun changedIdentities(): List<String> =
        members().filter { runCatching { session.hasChangedIdentity(it) }.getOrDefault(false) }

    suspend fun send(text: String, replyTo: String? = null) {
        requireEncryption()
        if (replyTo != null) timeline.sendReply(content(text), replyTo) else timeline.send(content(text))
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
            Media.Kind.Audio, Media.Kind.File -> AttachmentKind.File(FileInfo(file.mime, size, null, null))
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
    private fun handleOf(id: String) = items.firstOrNull { it.uniqueId().id == id }?.asEvent()?.lazyProvider?.getSendHandle()

    suspend fun delete(eventId: String) = timeline.redactEvent(EventOrTransactionId.EventId(eventId), null)
    suspend fun react(eventId: String, emoji: String) { timeline.toggleReaction(EventOrTransactionId.EventId(eventId), emoji) }
    suspend fun markRead() { runCatching { timeline.markAsRead(ReceiptType.READ) } }
}
