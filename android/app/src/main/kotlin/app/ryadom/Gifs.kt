package app.ryadom

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import app.ryadom.core.FoundGif
import app.ryadom.core.GateClient
import app.ryadom.core.Gif
import app.ryadom.core.GifBase
import app.ryadom.core.GifKey
import app.ryadom.core.GifPage
import app.ryadom.core.GifsUnavailable
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Гифки из базы KLIPY: поиск, популярное и картинки. */
class Gifs(private val app: Context, private val gate: suspend () -> GateClient) {
    private val folder get() = File(app.cacheDir, "gifs")
    private var opened: GifBase? = null
    private val base: GifBase get() = opened ?: GifBase(folder).also { opened = it }
    private val data = object : LruCache<String, ByteArray>(24 shl 20) { override fun sizeOf(key: String, value: ByteArray) = value.size }
    private var key: GifKey? = null

    /** Популярное хранится до закрытия приложения: запросов к базе мало, и они общие на всех. */
    class Shelf(val gifs: List<FoundGif>, val page: Int, val hasNext: Boolean)
    var popular: Shelf? = null
        private set

    /** Следующая порция. `after == null`: начать сначала. */
    suspend fun more(query: String, after: Shelf?): Shelf {
        val key = key ?: (try { gate().gifs() } catch (e: CancellationException) { throw e } catch (_: Exception) { throw GifsUnavailable("Нет связи с сервером") })?.also { key = it } ?: throw GifsUnavailable("На сервере нет ключа")
        val number = (after?.page ?: 0) + 1
        val page: GifPage = try { base.page(key, query, number) } catch (e: GifsUnavailable) { if (e.code == 401 || e.code == 403) this.key = null; throw e } // на сервере ключ могли сменить
        return Shelf((after?.gifs.orEmpty() + page.gifs).distinctBy { it.id }, number, page.hasNext).also { if (query.isEmpty()) popular = it }
    }

    /** Живая картинка. До Android 9 видно только первый кадр. */
    suspend fun drawable(gif: Gif): Drawable = withContext(Dispatchers.IO) {
        val bytes = data[gif.url] ?: base.picture(gif).also { data.put(gif.url, it) }
        try {
            if (Build.VERSION.SDK_INT >= 28) ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > SIDE) decoder.setTargetSize((info.size.width.toLong() * SIDE / longest).toInt().coerceAtLeast(1), (info.size.height.toLong() * SIDE / longest).toInt().coerceAtLeast(1))
            } else BitmapDrawable(app.resources, checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)))
        } catch (e: Exception) { data.remove(gif.url); throw GifsUnavailable(GifsUnavailable.STRANGE) }
    }

    fun wipe() {
        key = null
        popular = null
        opened = null
        data.evictAll()
        folder.deleteRecursively()
    }

    private companion object { const val SIDE = 1024 }
}
