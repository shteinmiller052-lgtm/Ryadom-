package app.ryadom.matrix

import app.ryadom.core.ChatSummary
import app.ryadom.core.GateClient
import app.ryadom.core.GateError
import app.ryadom.core.StickerName
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.matrix.rustcomponents.sdk.EventOrTransactionId
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.MsgLikeKind
import org.matrix.rustcomponents.sdk.TimelineDiff
import org.matrix.rustcomponents.sdk.TimelineItem
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.TimelineListener

/** Вложение, найденное в переписке. `media == null`, если сообщение удалили. */
internal class FoundMedia(val eventId: String, val date: Long, val isOwn: Boolean, val media: Media?)

/** Вложения комнаты начиная с даты. Второе значение ложно, если что-то ещё не расшифровано или не загрузилось. */
internal suspend fun MatrixSession.media(roomId: String, since: Long): Pair<List<FoundMedia>, Boolean> {
    val room = client.getRoom(roomId)?.takeIf { it.membership() == Membership.JOINED } ?: return emptyList<FoundMedia>() to true
    return room.timeline().use { timeline ->
        val lock = Any()
        var items = emptyList<TimelineItem>()
        var isFilled = false
        fun events() = synchronized(lock) { items }.mapNotNull { it.asEvent() }
        val handle = timeline.addListener(object : TimelineListener {
            override fun onUpdate(diff: List<TimelineDiff>) = guarded("вложения") { synchronized(lock) { items = diff.applyTo(items); isFilled = true } }
        })
        try {
            repeat(20) { if (!synchronized(lock) { isFilled }) delay(50) }
            var isWhole = false
            for (page in 1..40) {
                if (events().firstOrNull()?.let { it.timestamp.toLong() < since } == true) { isWhole = true; break }
                val isStart = timeline.paginateBackwards(50u)
                delay(100) // загруженное приходит слушателю чуть позже
                if (isStart) { isWhole = true; break }
            }
            val found = mutableListOf<FoundMedia>()
            for (event in events()) {
                val date = event.timestamp.toLong()
                val id = (event.eventOrTransactionId as? EventOrTransactionId.EventId)?.eventId
                val kind = (event.content as? TimelineItemContent.MsgLike)?.content?.kind
                if (date < since || id == null) continue
                when (kind) {
                    is MsgLikeKind.Message -> Media.from(kind.content.msgType)?.let { found += FoundMedia(id, date, event.isOwn, it) }
                    MsgLikeKind.Redacted -> found += FoundMedia(id, date, event.isOwn, null)
                    is MsgLikeKind.UnableToDecrypt -> isWhole = false
                    else -> {}
                }
            }
            found to isWhole
        } finally { handle.cancel() }
    }
}

/**
 * Держит вложения на самом телефоне: сервер хранит их недолго. Сам находит новые, скачивает и сообщает серверу,
 * что файл сохранён. В личном чате сервер стирает файл, когда так сделали все телефоны обоих собеседников.
 */
class MediaKeeper(val folder: File, private val conditions: Conditions) {
    class Conditions(
        /** Wi-Fi или другая сеть без платы за трафик. */
        val isCheap: () -> Boolean,
        /** Свободное место в байтах. */
        val freeSpace: () -> Long,
        /** Такой стикер уже есть в приложении, и скачивать его незачем. */
        val hasSticker: (StickerName) -> Boolean,
    )

    @Serializable
    private data class Entry(val item: String, val media: List<String>, val date: Long, val isSaved: Boolean = false, val isAnnounced: Boolean = false, /** На сервере файла уже не было. */ val isGone: Boolean = false)

    @Serializable
    private data class Journal(
        /** По номеру сообщения. */
        val entries: Map<String, Entry> = emptyMap(),
        /** Собеседник и файлы, о которых сервер ещё не знает. */
        val sent: Map<String, List<String>> = emptyMap(),
        val saved: List<String> = emptyList(),
        val deleted: List<String> = emptyList(),
        /** Прежний сервер этих запросов не понимает, спрашиваем его раз в сутки. */
        val serverIsOldUntil: Long = 0,
        val hasSeenAll: Boolean = false,
    )

    private class Work(val session: MatrixSession, val gate: GateClient, val chats: List<ChatSummary>)

    private val file = File(folder, "journal.json")
    private val lock = Any()
    private var journal = runCatching { FORMAT.decodeFromString(Journal.serializer(), file.readText()) }.getOrDefault(Journal())
    private val scanned = mutableMapOf<String, Long>()
    /** Недоделанные чаты, например большое видео без Wi-Fi, проверяем не чаще раза в минуту: последнее сообщение и время проверки. */
    private val tried = mutableMapOf<String, Pair<Long?, Long>>()
    private val fetching = ConcurrentHashMap<String, Mutex>()
    private val reporting = Mutex()
    private var isBusy = false
    private var next: Work? = null
    /** Меняется при выходе: начатая работа больше ничего не записывает. */
    @Volatile private var generation = 0
    /** Места на телефоне не хватает, и новые вложения не сохраняются. */
    @Volatile var isFull = false
        private set

    /** Меняет журнал, если за это время не вышли из учётной записи. Без записи на диск серверу ничего не говорим. */
    private fun change(mine: Int, how: (Journal) -> Journal): Boolean = synchronized(lock) {
        if (mine != generation) return false
        val new = how(journal)
        if (new == journal) return true
        folder.mkdirs()
        val fresh = File(folder, "journal.new")
        fresh.outputStream().use { it.write(FORMAT.encodeToString(Journal.serializer(), new).toByteArray()); it.fd.sync() }
        check(fresh.renameTo(file)) { "Не удалось сохранить журнал вложений." }
        journal = new
        true
    }

    // Файлы

    fun place(media: Media) = File(File(folder, media.id), media.safeName)
    fun coverPlace(media: Media) = File(folder, media.id + ".thumb")
    fun isKept(media: Media) = place(media).exists()

    private fun mutex(key: String) = fetching.getOrPut(key) { Mutex() }

    /** Кто ждёт файл прямо сейчас: ход загрузки виден, даже если её начала фоновая работа. */
    private val awaited = ConcurrentHashMap<Any, Pair<String, (Float) -> Unit>>()

    /** Файл, на который нажал человек: пока он качается, новые фоновые загрузки не начинаются. */
    suspend fun fetchNow(session: MatrixSession, media: Media, onProgress: (Float) -> Unit): File {
        val me = Any()
        awaited[me] = media.id to onProgress
        try { return fetch(session, media) } finally { awaited -= me }
    }

    /** Расшифрованный файл. Второй раз не скачивается, даже если его попросили одновременно человек и фоновая работа. */
    suspend fun fetch(session: MatrixSession, media: Media, fromCache: Boolean = false): File = mutex(media.id).withLock {
        val target = place(media)
        val mine = generation
        if (!target.exists()) session.open(media, target, fromCache) { part -> for ((id, show) in awaited.values) if (id == media.id) show(part) }
        if (mine != generation) { // пока качали, вышли из учётной записи
            target.parentFile?.deleteRecursively()
            throw MatrixError.NotReady()
        }
        target
    }

    /** Миниатюра. `null`, если отправитель её не приложил. */
    suspend fun fetchCover(session: MatrixSession, media: Media): ByteArray? = if (media.coverAddress == null) null else mutex(media.id + ".thumb").withLock {
        val target = coverPlace(media)
        if (target.exists()) return target.readBytes()
        val data = session.coverData(media) ?: return null
        folder.mkdirs()
        val fresh = File(folder, media.id + ".new")
        fresh.writeBytes(data)
        check(fresh.renameTo(target)) { "Не удалось сохранить миниатюру." }
        data
    }

    // Работа

    /** Проверяет чаты, где что-то изменилось. Вызовы во время работы складываются в один следующий. */
    suspend fun look(chats: List<ChatSummary>, session: MatrixSession, gate: GateClient) {
        synchronized(lock) {
            next = Work(session, gate, chats)
            if (isBusy) return
            isBusy = true
        }
        try {
            while (true) {
                val mine: Int
                val work = synchronized(lock) { mine = generation; next.also { next = null; if (it == null) isBusy = false } } ?: return
                look(work, mine)
            }
        } catch (e: Throwable) { synchronized(lock) { isBusy = false }; throw e }
    }

    private suspend fun look(work: Work, mine: Int) {
        var isWhole = true
        for (chat in work.chats) {
            val now = System.currentTimeMillis()
            val isWaiting = synchronized(lock) {
                if (scanned[chat.id] == (chat.date ?: 0)) return@synchronized null
                tried[chat.id]?.let { (date, at) -> date == chat.date && now - at in 0..60_000 } == true
            } ?: continue
            if (isWaiting) { isWhole = false; continue }
            val isDone = check(chat, work.session, mine)
            synchronized(lock) {
                if (mine != generation) return
                if (isDone) { scanned[chat.id] = chat.date ?: 0; tried -= chat.id } else { tried[chat.id] = chat.date to now; isWhole = false }
            }
        }
        if (isWhole && work.chats.isNotEmpty()) change(mine) { it.copy(hasSeenAll = true) }
        report(work.gate, mine)
    }

    private suspend fun check(chat: ChatSummary, session: MatrixSession, mine: Int): Boolean {
        if (!chat.isGroup && chat.peerId == null) return false // состав чата ещё не пришёл
        // Первый раз смотрим за месяц, потом каждый запуск за неделю с запасом, а дальше только свежее.
        val week = System.currentTimeMillis() - (if (synchronized(lock) { journal.hasSeenAll }) 8 else 30) * DAY
        val since = maxOf(week, synchronized(lock) { scanned[chat.id] }?.let { it - DAY } ?: week)
        var isDone = true
        for (room in chat.rooms) {
            val (found, isWhole) = try { session.media(room, since) } catch (e: CancellationException) { throw e } catch (e: Exception) { return false }
            if (!isWhole) isDone = false
            for (one in found.asReversed()) { // свежее важнее
                if (mine != generation) return false
                if (!take(one, chat.peerId.takeUnless { chat.isGroup }, session, mine)) isDone = false
            }
        }
        return isDone
    }

    private suspend fun take(found: FoundMedia, peer: String?, session: MatrixSession, mine: Int): Boolean {
        val media = found.media ?: return erase(found.eventId, mine)
        var entry = synchronized(lock) { journal.entries[found.eventId] } ?: Entry(media.id, media.serverIds, found.date)
        if (found.isOwn && !entry.isAnnounced && peer != null) {
            entry = entry.copy(isAnnounced = true)
            val told = entry
            if (!change(mine) { it.copy(entries = it.entries + (found.eventId to told), sent = it.sent + (peer to it.sent[peer].orEmpty() + told.media)) }) return false
        }
        if (entry.isSaved || entry.isGone) return true
        if (media.sticker?.let(conditions.hasSticker) != true) {
            if (!isKept(media)) {
                if (media.size > SMALL && !conditions.isCheap() && System.currentTimeMillis() - found.date < PATIENCE) return false
                if (conditions.freeSpace() < media.size + RESERVE) { isFull = true; return false }
            }
            while (awaited.values.any { (id, _) -> id != media.id }) delay(200)
            try {
                fetchCover(session, media)
                fetch(session, media, fromCache = found.isOwn)
            } catch (e: CancellationException) { throw e } catch (e: MatrixError.MediaGone) {
                return change(mine) { it.copy(entries = it.entries + (found.eventId to entry.copy(isGone = true))) } // сервер его уже стёр, повторять незачем
            } catch (e: Exception) { session.problem("вложение", e); return false }
            // Пока качали, могли выйти из учётной записи или удалить сообщение.
            if (mine != generation) { place(media).parentFile?.deleteRecursively(); coverPlace(media).delete(); return false }
            if (synchronized(lock) { journal.deleted.any(entry.media::contains) }) { remove(entry); return true }
        }
        isFull = false
        return change(mine) { it.copy(entries = it.entries + (found.eventId to entry.copy(isSaved = true)), saved = if (peer != null) it.saved + entry.media else it.saved) }
    }

    // Удаление

    /** Тот же файл может быть и в другом сообщении. */
    private fun remove(entry: Entry) {
        if (synchronized(lock) { journal.entries.values.any { it.item == entry.item } }) return
        File(folder, entry.item).deleteRecursively()
        File(folder, entry.item + ".thumb").delete()
    }

    private fun erase(eventId: String, mine: Int): Boolean {
        val entry = synchronized(lock) { journal.entries[eventId] } ?: return true
        return change(mine) { it.copy(entries = it.entries - eventId) }.also { if (it) remove(entry) }
    }

    /** «Удалить у всех» своё сообщение: файл сразу исчезает и здесь, и на сервере. */
    suspend fun delete(media: Media, eventId: String, gate: GateClient) {
        val mine = generation
        if (!change(mine) { it.copy(entries = it.entries - eventId, deleted = it.deleted + media.serverIds) }) return
        remove(Entry(media.id, media.serverIds, 0))
        report(gate, mine)
    }

    /** Выход из учётной записи. */
    fun wipe() = synchronized(lock) {
        generation++
        next = null
        journal = Journal()
        scanned.clear()
        tried.clear()
        isFull = false
        folder.deleteRecursively()
        Unit
    }

    // Сервер

    private suspend fun report(gate: GateClient, mine: Int) = reporting.withLock {
        if (synchronized(lock) { journal.serverIsOldUntil } > System.currentTimeMillis()) return@withLock
        /** `true`: ответ получен, повторять не нужно. */
        suspend fun isDelivered(call: suspend () -> Unit): Boolean = try { call(); true } catch (e: CancellationException) { throw e } catch (e: GateError) {
            if (e.code == "http_404") change(mine) { it.copy(serverIsOldUntil = System.currentTimeMillis() + DAY) }
            // Постоянный отказ, например человека удалили. Файл сотрётся по сроку.
            e.code == "not_found" || e.code == "bad_request"
        } catch (_: Exception) { false }
        suspend fun deliver(waiting: (Journal) -> List<String>, call: suspend (List<String>) -> Unit, without: (Journal, Set<String>) -> Journal): Boolean {
            while (true) {
                val part = synchronized(lock) { waiting(journal) }.distinct().take(100)
                if (part.isEmpty()) return true
                if (!isDelivered { call(part) } || !change(mine) { without(it, part.toSet()) }) return false
            }
        }
        if (!deliver({ it.deleted }, gate::mediaDelete) { j, done -> j.copy(deleted = j.deleted - done) }) return@withLock
        for (peer in synchronized(lock) { journal.sent.keys }.sorted()) {
            val isDone = deliver({ it.sent[peer].orEmpty() }, { gate.mediaSent(it, peer) }) { j, done ->
                val left = j.sent[peer].orEmpty() - done
                j.copy(sent = if (left.isEmpty()) j.sent - peer else j.sent + (peer to left))
            }
            if (!isDone) return@withLock
        }
        deliver({ it.saved }, gate::mediaSaved) { j, done -> j.copy(saved = j.saved - done) }
    }

    private companion object {
        val FORMAT = Json { ignoreUnknownKeys = true }
        const val DAY = 86_400_000L
        /** До этого размера скачиваем в любой сети. */
        const val SMALL = 20L shl 20
        /** Большое ждёт Wi-Fi, но не дольше этого: через неделю на сервере его не будет. */
        const val PATIENCE = 5 * DAY
        const val RESERVE = 300L shl 20
    }
}
