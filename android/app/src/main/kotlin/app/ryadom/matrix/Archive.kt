package app.ryadom.matrix

import app.ryadom.core.ChatOrder
import app.ryadom.core.ChatSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * Старая переписка для поиска и списка вложений. Читается порциями назад из зашифрованной базы SDK, а чего там нет, с сервера.
 * Своей копии текста на диске нет: иначе удалённое у всех пришлось бы стирать ещё и там.
 */
class Archive internal constructor(private val chats: List<ChatSummary>, private val session: MatrixSession) {
    class Found<T>(val chat: ChatSummary, val message: ChatMessage, val value: T)
    enum class State { Reading, /** Набралось, сколько просили, а дальше есть ещё. */ Enough, /** Прочитано всё. */ Complete, /** Старое не загрузилось, например нет сети. */ Stuck }
    /** Найденное, новые сверху. */
    class Page<T>(val found: List<Found<T>>, val state: State)

    private class Part(val chat: ChatSummary, val rooms: List<RoomTimeline>) {
        val messages get() = ChatOrder.braid(rooms.map { it.messages }) { it.date }
    }
    private val opening = Mutex()
    private var parts: List<Part>? = null
    private var isClosed = false
    private val changes = MutableStateFlow(0)

    private suspend fun parts(): List<Part> = opening.withLock {
        parts ?: chats.map { chat ->
            Part(chat, chat.rooms.mapNotNull { id ->
                try { session.reading(id)?.also { it.open { changes.update { n -> n + 1 } } } } catch (e: CancellationException) { throw e } catch (e: Exception) { session.problem("старая переписка", e); null }
            })
        }.also { if (isClosed) it.close() else parts = it }
    }
    private fun List<Part>.close() = forEach { part -> part.rooms.forEach { it.close() } }
    suspend fun close() = opening.withLock { isClosed = true; parts?.close(); parts = null }

    /** Читает назад, пока не наберётся `limit` подходящих сообщений. Дальше следит за переменами: правка и удаление видны сразу. */
    fun <T : Any> look(limit: Int, pick: (ChatMessage) -> T?): Flow<Page<T>> = channelFlow {
        val parts = parts()
        val state = MutableStateFlow(State.Reading)
        fun found() = parts.flatMap { part -> part.messages.mapNotNull { m -> if (m.eventId != null && m.isContent) pick(m)?.let { Found(part.chat, m, it) } else null } }.sortedByDescending { it.message.date }
        launch { combine(changes, state) { _, now -> now }.conflate().collect { now -> send(Page(found().take(limit), now)); delay(80) } }
        val stuck = mutableSetOf<RoomTimeline>()
        val gate = Semaphore(4)
        while (true) {
            val next = parts.flatMap { it.rooms }.filter { !it.isComplete && it !in stuck }
            if (found().size > limit) { state.value = State.Enough; break }
            if (next.isEmpty()) { delay(150); state.value = if (stuck.isEmpty()) State.Complete else State.Stuck; break } // последняя порция приходит чуть позже ответа
            coroutineScope {
                for (room in next) launch { gate.withPermit { try { room.loadOlder(100) } catch (e: CancellationException) { throw e } catch (_: Exception) { synchronized(stuck) { stuck += room } } } }
            }
        }
    }.flowOn(Dispatchers.Default)
}
