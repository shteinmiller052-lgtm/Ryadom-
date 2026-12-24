package app.ryadom.core

/**
 * Порядок чатов. У только что созданного чата сообщений и времени ещё нет.
 * Замена обязательно `0L`: с просто `0` Kotlin сравнивает Long с Int, и приложение падает.
 */
object ChatOrder {
    /** Закреплённые сверху, потом самые новые, в конце пустые. */
    val list: Comparator<ChatSummary> = compareByDescending<ChatSummary> { it.isFavourite }.thenByDescending { it.date ?: 0L }

    /**
     * Какой из нескольких чатов с одним человеком главный: где писали последним, а если не писали нигде, с меньшим номером.
     * Правило одно на iPhone и Android, поэтому оба собеседника выбирают один и тот же чат.
     */
    fun <T> preferred(chats: List<T>, date: (T) -> Long?, id: (T) -> String): T? =
        chats.maxWithOrNull(compareBy<T> { date(it) ?: 0L }.thenByDescending { id(it) })

    /**
     * Один человек, один диалог: комнаты с одним собеседником складываются в одну строку.
     * Комнаты остаются на сервере, поэтому переписка цела и в старых версиях приложения.
     */
    fun merge(chats: List<ChatSummary>): List<ChatSummary> = chats.groupBy { it.peerId ?: it.id }.values.map { same ->
        val main = preferred(same, { it.date }, { it.id })!!
        if (same.size == 1) main else main.copy(unread = same.sumOf { it.unread }, isFavourite = same.any { it.isFavourite }, rooms = listOf(main.id) + (same.map { it.id } - main.id))
    }

    /** Складывает по времени ленты нескольких комнат, не меняя порядка внутри каждой. */
    fun <T> braid(lists: List<List<T>>, date: (T) -> Long): List<T> = lists.reduceOrNull { a, b ->
        val result = ArrayList<T>(a.size + b.size)
        var j = 0
        for (x in a) { while (j < b.size && date(b[j]) < date(x)) result += b[j++]; result += x }
        result.apply { addAll(b.subList(j, b.size)) }
    }.orEmpty()
}
