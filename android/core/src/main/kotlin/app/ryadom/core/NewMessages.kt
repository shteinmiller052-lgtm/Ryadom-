package app.ryadom.core

/** Одна строка списка чатов: всё, что нужно экрану и уведомлениям. */
data class ChatSummary(
    val id: String, val title: String, val peerId: String?, val preview: String, val date: Long?,
    val unread: Int, val isFavourite: Boolean,
    /** Кто написал последнее сообщение; `null`, если это событие ещё не пришло или оно своё. */
    val lastSender: String? = null,
    /** Настоящий расшифрованный текст, а не служебная строка. */
    val isContent: Boolean = false,
    /** Все комнаты этого диалога. Их больше одной, если двое когда-то начали переписку одновременно. */
    val rooms: List<String> = listOf(id),
    val isGroup: Boolean = false,
    /** Сколько людей в чате вместе с вами. */
    val size: Int = 2,
    /** Адрес фото группы: когда он меняется, картинку пора загрузить заново. */
    val photo: String? = null,
)

/**
 * Решает, о каких чатах показать уведомление. На Android сообщения приходят по постоянному соединению,
 * поэтому решение принимает сам телефон, а не сервер.
 */
class NewMessages(private val seen: MutableMap<String, Long> = mutableMapOf()) {
    data class Notice(val room: String, val sender: String, val text: String, val date: Long)
    data class Result(val show: List<Notice>, val clear: List<String>)

    /** Время последнего показанного сообщения в каждом чате; хранится между запусками. */
    val state: Map<String, Long> get() = seen

    fun update(chats: List<ChatSummary>, openRoom: String?): Result {
        val show = mutableListOf<Notice>()
        val clear = mutableListOf<String>()
        for (chat in chats) {
            // Новая группа, где ещё молчат: дата в ней от часов этого телефона, и сравнивать с ней время сообщений нельзя.
            if (chat.isGroup && chat.preview.isEmpty()) continue
            if (chat.unread == 0) clear += chat.rooms
            val date = chat.date ?: continue
            if (date <= (chat.rooms.maxOfOrNull { seen[it] ?: 0L } ?: 0L)) continue
            seen[chat.id] = date
            val sender = chat.lastSender ?: continue
            // Прочитанное на другом телефоне или открытое прямо сейчас не требует внимания.
            if (chat.unread == 0 || openRoom in chat.rooms) continue
            show += Notice(chat.id, sender, if (chat.isContent) chat.preview else "Новое сообщение", date)
        }
        return Result(show, clear)
    }
}
