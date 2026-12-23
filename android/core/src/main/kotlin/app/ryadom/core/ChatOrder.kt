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
}
