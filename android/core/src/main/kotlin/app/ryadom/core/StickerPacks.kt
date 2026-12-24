package app.ryadom.core

import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Набор из общего каталога: его сделал кто-то из людей. Картинки и названия видит сервер. */
@Serializable
data class StickerPack(
    val id: String, val title: String, val cover: String = "", val count: Int = 0, val revision: Int = 0, val published: Boolean = false,
    val isMine: Boolean = false, val isAdded: Boolean = false, val canDelete: Boolean = false,
    /** Только у тех, кого этот человек и так видит. */
    val author: Author? = null,
    /** В списках каталога картинок нет, они приходят с самим набором. */
    val stickers: List<Sticker> = emptyList(),
) {
    @Serializable data class Author(val userId: String, val displayName: String)
    @Serializable data class Sticker(val id: String, val emoji: String = "")

    val names get() = stickers.map { StickerName(id, it.id) }

    companion object {
        const val PICTURES = 50
        const val TITLE = 32
        /** Больше сервер не примет. */
        const val BYTES = 128 shl 10
    }
}
@Serializable data class PackPage(val packs: List<StickerPack> = emptyList(), val next: String = "")
/** Наборы в панели и свои наборы, вместе с неопубликованными. */
@Serializable data class MyPacks(val added: List<StickerPack> = emptyList(), val own: List<StickerPack> = emptyList())

/** Набор сделал человек, а не приложение. Имя файла мог написать кто угодно, поэтому в чате такой стикер показывается присланной картинкой. */
val StickerName.isShared get() = SHARED_PACK.matches(pack) && SHARED_STICKER.matches(id)
private val SHARED_PACK = Regex("u-[0-9a-f]{16}")
private val SHARED_STICKER = Regex("[0-9a-f]{16}")

/**
 * Картинки наборов на телефоне. Добавленные лежат в `kept` и работают без сети, просмотренные в каталоге в `passing`, откуда их может убрать система.
 * Номер стикера это начало sha256 картинки, поэтому подменить её по дороге или на сервере незаметно нельзя.
 */
class PackShelf(private val kept: File, private val passing: File, private val load: suspend (StickerName) -> ByteArray) {
    private val index = File(kept, "packs.json")
    private val busy = ConcurrentHashMap<StickerName, Mutex>()
    @Volatile var mine = try { FORMAT.decodeFromString(MyPacks.serializer(), index.readText()) } catch (_: Exception) { MyPacks() }
        private set
    /** Меняется при выходе: начатая загрузка больше ничего не записывает. */
    @Volatile private var generation = 0

    private fun place(root: File, name: StickerName) = File(File(root, name.pack), "${name.id}.webp")
    private fun ready(name: StickerName) = place(kept, name).takeIf { it.isFile } ?: place(passing, name).takeIf { it.isFile }

    /** Картинка стикера: с телефона, а если её нет, из каталога. */
    suspend fun file(name: StickerName): File {
        require(name.isShared) { "не стикер из каталога" }
        return ready(name) ?: busy.getOrPut(name) { Mutex() }.withLock {
            ready(name) ?: run {
                val mark = generation
                val data = load(name)
                if (idOf(data) != name.id) throw IOException("Картинка стикера повреждена.")
                write(place(if (isKept(name.pack)) kept else passing, name), data, mark)
            }
        }
    }

    /** Свежий список с сервера. Удалённые наборы исчезают с телефона, а картинки добавленных докачиваются через `file`. */
    @Synchronized fun update(new: MyPacks) {
        if (new == mine) return
        write(index, FORMAT.encodeToString(MyPacks.serializer(), new).toByteArray(), generation)
        mine = new
        for (folder in kept.listFiles().orEmpty()) if (folder.isDirectory && !isKept(folder.name)) folder.deleteRecursively()
        for (name in new.added.flatMap { it.names }) {
            val (from, to) = place(passing, name) to place(kept, name)
            if (from.isFile && !to.isFile) { to.parentFile.mkdirs(); from.renameTo(to) }
        }
    }

    private fun isKept(pack: String) = mine.added.any { it.id == pack }

    @Synchronized private fun write(target: File, data: ByteArray, mark: Int): File {
        if (mark != generation) throw IOException("Вход уже завершён.")
        target.parentFile.mkdirs()
        val part = File(target.path + ".part")
        part.writeBytes(data)
        if (!part.renameTo(target)) throw IOException("Не удалось сохранить стикер.")
        return target
    }

    @Synchronized fun wipe() {
        generation++
        mine = MyPacks()
        kept.deleteRecursively()
        passing.deleteRecursively()
    }

    companion object {
        private val FORMAT = Json { ignoreUnknownKeys = true }
        /** Так же номер считает сервер. */
        fun idOf(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).take(8).joinToString("") { "%02x".format(it) }
    }
}
