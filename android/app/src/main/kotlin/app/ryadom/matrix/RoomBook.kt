package app.ryadom.matrix

import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.MembershipState
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomMembersIterator
import org.matrix.rustcomponents.sdk.Timeline
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineListener

/** Что изменилось в составе чата с прошлой отправки. Правила общие с iPhone. */
sealed interface RoomChange {
    /** В личном чате есть кто-то ещё, или собеседник стал другим. */
    data class Strangers(val users: List<String>) : RoomChange
    /** У личного чата появилось имя. */
    data object Renamed : RoomChange
    /** В группе новые люди, которых добавил не владелец этого телефона. */
    data class Newcomers(val users: List<String>) : RoomChange
}

/** Состав чатов, каким его видели на этом телефоне. Известным считается то, что увидели первым. */
internal class RoomBook(private val file: File) {
    /**
     * Личный чат (`peer`) или группа (`known`). `invited`: кого добавил сам владелец телефона,
     * но в составе ещё не видно, потому что сервер об этом пока не рассказал.
     */
    @Serializable
    data class Page(val peer: String? = null, val known: Set<String> = emptySet(), val invited: Set<String> = emptySet())

    private val format = MapSerializer(String.serializer(), Page.serializer())
    private var pages: Map<String, Page> = if (file.exists()) Json.decodeFromString(format, file.readText()) else emptyMap()

    private fun set(room: String, page: Page) {
        if (pages[room] == page) return
        val next = File(file.path + ".new")
        next.writeText(Json.encodeToString(format, pages + (room to page)))
        check(next.renameTo(file)) { "не удалось сохранить состав чатов" }
        pages = pages + (room to page)
    }

    /** Сверяет состав с известным и запоминает его, если всё в порядке. `others`: все, кроме владельца телефона. */
    @Synchronized fun check(room: String, isGroup: Boolean, others: Set<String>): RoomChange? {
        val page = pages[room]
        when {
            page == null && isGroup -> set(room, Page(known = others))
            page == null -> {
                if (others.size > 1) return RoomChange.Strangers(others.sorted())
                others.firstOrNull()?.let { set(room, Page(peer = it)) }
            }
            page.peer != null -> {
                val extra = others - page.peer
                if (extra.isNotEmpty()) return RoomChange.Strangers(extra.sorted())
                if (isGroup) return RoomChange.Renamed
            }
            else -> {
                val new = others - page.known - page.invited
                if (new.isNotEmpty()) return RoomChange.Newcomers(new.sorted())
                set(room, Page(known = others, invited = page.invited - others)) // ушедший и добавленный снова опять будет новым
            }
        }
        return null
    }

    /** Новых людей группы увидели и согласны писать дальше. */
    @Synchronized fun accept(room: String, users: Collection<String>) { pages[room]?.takeIf { it.peer == null }?.let { set(room, it.copy(known = it.known + users)) } }

    /** Этого человека добавляет в группу сам владелец телефона. */
    @Synchronized fun invite(room: String, user: String) { pages[room]?.takeIf { it.peer == null }?.let { set(room, it.copy(invited = it.invited + user)) } }

    @Synchronized fun startGroup(room: String) { if (room !in pages) set(room, Page()) }
    @Synchronized fun startDirect(room: String, user: String) { if (room !in pages) set(room, Page(peer = user)) }

    /** Собеседник, если этот чат известен как личный. */
    @Synchronized fun peer(room: String): String? = pages[room]?.peer

    /** Личные чаты с этим человеком. */
    @Synchronized fun rooms(user: String): List<String> = pages.filterValues { it.peer == user }.keys.sorted()
}

private suspend fun active(all: RoomMembersIterator): Set<String> =
    all.use { generateSequence { it.nextChunk(100u)?.takeIf { part -> part.isNotEmpty() } }.flatten().filter { m -> m.membership == MembershipState.Join || m.membership == MembershipState.Invite }.map { m -> m.userId }.toSet() }

/**
 * Остальные участники, вошедшие и приглашённые: ключи сообщений получают все они. Список сначала сверяется с сервером, без связи берётся сохранённый.
 * У только что созданного чата он ещё пуст, и без ожидания проверка никого бы не проверила.
 * Готовый список SDK `activeHumanMemberIds` не подходит: из него сервер может убрать человека, объявив его служебным.
 */
internal suspend fun MatrixSession.others(room: Room, isGroup: Boolean): Set<String> {
    repeat(10) {
        val people = attempt { withTimeoutOrNull(10_000) { active(room.members()) } } ?: attempt { active(room.membersNoSync()) } ?: emptySet()
        val others = people - userId
        if (others.isNotEmpty() || isGroup) return others
        delay(200)
    }
    return emptySet()
}

private inline fun <T> attempt(work: () -> T): T? = try { work() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

/** Кто появился в чате. Пока человек с этим не разберётся, ничего не отправляется. */
internal suspend fun MatrixSession.change(room: Room): RoomChange? {
    while (room.id() in settling) delay(100) // приглашение принимается прямо сейчас, и группа ещё может выглядеть безымянной
    val isGroup = room.roomInfo().isGroup
    return book.check(room.id(), isGroup, others(room, isGroup))
}

/** Состав личного чата с этим человеком не тронут: иначе ни звонить, ни писать нельзя. */
suspend fun MatrixSession.requireSame(user: String) {
    for (id in book.rooms(user)) {
        val room = client.getRoom(id)?.takeIf { it.membership() == Membership.JOINED } ?: continue
        change(room)?.let { throw MatrixError.RoomChanged(it) }
    }
}

/**
 * Включает и выключает отправку в отдельных чатах. SDK позволяет это только из своего потока, иначе аварийно завершает приложение,
 * а слушатель ленты получает первый вызов как раз оттуда.
 */
internal suspend fun switchQueues(timeline: Timeline, on: Collection<Room>, off: Collection<Room>) {
    val isDone = AtomicBoolean()
    var problem: Exception? = null
    timeline.addListener(object : TimelineListener {
        override fun onUpdate(diff: List<TimelineDiff>) {
            if (!isDone.compareAndSet(false, true)) return
            try { off.forEach { it.enableSendQueue(false) }; on.forEach { it.enableSendQueue(true) } } catch (e: Exception) { problem = e }
        }
    }).cancel()
    problem?.let { throw it }
    check(isDone.get()) { "очередь отправки не переключилась" }
}
