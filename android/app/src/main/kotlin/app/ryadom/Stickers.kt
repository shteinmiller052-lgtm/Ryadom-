package app.ryadom

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ryadom.core.BigEmoji
import app.ryadom.core.StickerCatalog
import app.ryadom.core.StickerName
import app.ryadom.core.isShared
import app.ryadom.matrix.Media
import app.ryadom.matrix.Outgoing
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

/** Стикеры и живые эмодзи. Встроенные лежат внутри приложения, наборы людей приходят из общего каталога через `packs`. */
class Stickers(private val app: Context, private val settings: SharedPreferences, val packs: Packs) {
    val catalog: StickerCatalog = try { StickerCatalog.parse(read("catalog.json")) } catch (e: Exception) { Log.e(AppModel.TAG, "каталог стикеров", e); StickerCatalog() }
    /** Кадр, на котором эмодзи отдыхает: у некоторых первый и последний пустые. В процентах длины. */
    private val rests: Map<String, Int> = try { Json.decodeFromString(read("kadry.json")) } catch (e: Exception) { Log.e(AppModel.TAG, "кадры эмодзи", e); emptyMap() }
    private val pictures = object : LruCache<String, Bitmap>(24 shl 20) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount }

    init { StickerCatalog.current = catalog }

    private fun read(path: String) = app.assets.open(path).use { it.readBytes().decodeToString() }

    fun rest(animation: String) = (rests[animation] ?: 0) / 100f

    fun ready(path: String): Bitmap? = pictures[path]
    suspend fun picture(path: String): Bitmap? = pictures[path] ?: withContext(Dispatchers.IO) {
        try { app.assets.open(path).use(BitmapFactory::decodeStream) } catch (e: IOException) { Log.w(AppModel.TAG, path, e); null }
    }?.also { pictures.put(path, it) }

    fun ready(name: StickerName): Bitmap? = if (name.isShared) packs.ready(name) else ready(still(name))
    suspend fun picture(name: StickerName): Bitmap? = if (name.isShared) packs.picture(name) else picture(still(name))
    /** Подсказка и озвучивание. */
    fun title(name: StickerName) = catalog.find(name)?.text ?: packs.added.firstOrNull { it.id == name.pack }?.title.orEmpty()

    /** Имя файла и есть формат: по нему стикер узнаёт получатель. */
    suspend fun outgoing(name: StickerName): Outgoing = withContext(Dispatchers.IO) {
        val file = File(app.cacheDir, "stickers/${name.fileName}")
        if (!file.exists()) {
            file.parentFile?.mkdirs()
            val part = File(file.path + ".part")
            (if (name.isShared) packs.file(name).inputStream() else app.assets.open(still(name))).use { from -> part.outputStream().use { from.copyTo(it) } }
            part.renameTo(file)
        }
        Outgoing(Media.Kind.Image, file, "image/webp", 512, 512)
    }

    // Недавние

    private var emojiSetting by mutableStateOf(load("recentEmoji"))
    private var stickerSetting by mutableStateOf(load("recentStickers"))
    val recentEmoji: List<String> get() = emojiSetting
    val recent: List<StickerName> get() = stickerSetting.mapNotNull { line -> StickerName(line.substringBefore('/'), line.substringAfter('/')).takeIf { catalog.find(it) != null || packs.has(it) } }

    fun used(emoji: String) { emojiSetting = (listOf(emoji) + emojiSetting.filter { BigEmoji.plain(it) != BigEmoji.plain(emoji) }).take(24); save("recentEmoji", emojiSetting) }
    fun used(name: StickerName) { val line = "${name.pack}/${name.id}"; stickerSetting = (listOf(line) + (stickerSetting - line)).take(16); save("recentStickers", stickerSetting) }
    fun clear() { emojiSetting = emptyList(); stickerSetting = emptyList(); settings.edit().remove("recentEmoji").remove("recentStickers").apply(); File(app.cacheDir, "stickers").deleteRecursively() }

    private fun load(key: String) = settings.getString(key, null)?.split('\n').orEmpty().filter { it.isNotEmpty() }
    private fun save(key: String, list: List<String>) = settings.edit().putString(key, list.joinToString("\n")).apply()

    companion object {
        fun motion(name: StickerName) = "packs/${name.pack}/${name.id}.json"
        fun still(name: StickerName) = "packs/${name.pack}/${name.id}.webp"
        fun motion(animation: String) = "emoji/$animation.json"
        fun still(animation: String) = "still/$animation.webp"
    }
}
