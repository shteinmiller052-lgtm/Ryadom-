package app.ryadom

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Build
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ryadom.core.GateClient
import app.ryadom.core.GateError
import app.ryadom.core.MyPacks
import app.ryadom.core.PackShelf
import app.ryadom.core.StickerName
import app.ryadom.core.StickerPack
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Наборы стикеров из общего каталога: добавленные в панель и сделанные на этом телефоне. */
class Packs(app: Application, private val scope: CoroutineScope, private val gate: suspend () -> GateClient) {
    private val shelf = PackShelf(File(app.filesDir, "packs"), File(app.cacheDir, "packs")) { gate().sticker(it) }
    private val pictures = object : LruCache<StickerName, Bitmap>(24 shl 20) { override fun sizeOf(key: StickerName, value: Bitmap) = value.allocationByteCount }
    private val resolver = app.contentResolver

    private var mine by mutableStateOf(shelf.mine)
    /** Стоят в панели стикеров. */
    val added: List<StickerPack> get() = mine.added
    /** Свои, вместе с неопубликованными. */
    val own: List<StickerPack> get() = mine.own
    fun has(name: StickerName) = added.any { p -> p.id == name.pack && p.stickers.any { it.id == name.id } }

    /** Картинки, которые сейчас уходят в набор: сколько готово и сколько всего. */
    val uploads = mutableStateMapOf<String, Pair<Int, Int>>()

    suspend fun refresh() {
        show(gate().myPacks())
        // Чтобы панель работала и без сети.
        scope.launch { for (name in added.flatMap { it.names }) try { shelf(name) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "стикеры", e); break } }
    }

    private suspend fun show(new: MyPacks) {
        withContext(Dispatchers.IO) { shelf.update(new) }
        mine = shelf.mine
    }

    private suspend fun shelf(name: StickerName): File = withContext(Dispatchers.IO) { shelf.file(name) }
    suspend fun file(name: StickerName): File = shelf(name)

    fun ready(name: StickerName): Bitmap? = pictures[name]
    /** `null`: картинки нет ни на телефоне, ни в каталоге, или нет связи. */
    suspend fun picture(name: StickerName): Bitmap? = pictures[name] ?: try {
        val file = shelf(name)
        withContext(Dispatchers.Default) { BitmapFactory.decodeFile(file.path) }?.also { pictures.put(name, it) }
    } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "стикер", e); null }

    suspend fun add(pack: String, on: Boolean) {
        if (on) gate().addPack(pack) else gate().dropPack(pack)
        refresh()
    }
    suspend fun delete(pack: String) {
        try { gate().deletePack(pack) } catch (e: GateError) { if (e.code != "not_found") throw e }
        refresh()
    }

    /** Картинки уходят по одной. Что не ушло, не теряет остального: черновик на сервере, и добавить можно ещё раз. */
    suspend fun upload(pack: String, uris: List<Uri>) {
        if (pack in uploads) return
        uploads[pack] = 0 to uris.size
        try {
            val room = StickerPack.PICTURES - (own.firstOrNull { it.id == pack }?.stickers?.size ?: 0)
            var problem: String? = if (uris.size > room) "В наборе может быть не больше ${StickerPack.PICTURES} картинок." else null
            for ((i, uri) in uris.take(room).withIndex()) {
                uploads[pack] = i to minOf(uris.size, room)
                val data = try {
                    withContext(Dispatchers.IO) { fit(Photos.decode(checkNotNull(resolver.openInputStream(uri)).use { it.readBytes() }, SIDE)).let { image -> encode(image)?.let { image to it } } }
                } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "картинка для набора", e); problem = "Одну из картинок открыть не получилось."; continue }
                if (data == null) { problem = "Одна из картинок слишком сложная для стикера. Выберите другую."; continue }
                val sticker = gate().uploadSticker(pack, data.second)
                pictures.put(StickerName(pack, sticker.id), data.first)
                mine = mine.copy(own = own.map { p -> if (p.id != pack || p.stickers.any { it.id == sticker.id }) p else p.copy(stickers = p.stickers + sticker) })
            }
            problem?.let { throw AttachmentError(it) }
        } finally { uploads.remove(pack); scope.launch { try { refresh() } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(AppModel.TAG, "наборы", e) } } }
    }

    fun wipe() {
        shelf.wipe()
        mine = shelf.mine
        pictures.evictAll()
        uploads.clear()
    }

    companion object {
        const val SIDE = 512

        /** Вписывает картинку целиком, пустое место остаётся прозрачным. Новая картинка в sRGB и ничего не помнит о снимке. */
        fun fit(image: Bitmap): Bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888).also {
            val scale = SIDE.toFloat() / maxOf(image.width, image.height)
            val (w, h) = image.width * scale to image.height * scale
            Canvas(it).drawBitmap(image, null, RectF((SIDE - w) / 2, (SIDE - h) / 2, (SIDE + w) / 2, (SIDE + h) / 2), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        }

        /** WebP не больше предела сервера. Прозрачность от качества не зависит, поэтому, если не влезло, огрубляется она. */
        fun encode(image: Bitmap): ByteArray? = squeeze(image) ?: squeeze(coarse(image))

        @Suppress("DEPRECATION")
        private fun squeeze(image: Bitmap): ByteArray? = listOf(80, 70, 60, 50).firstNotNullOfOrNull { quality ->
            val out = ByteArrayOutputStream()
            check(image.compress(if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP, quality, out)) { "картинка не сохранилась" }
            out.toByteArray().takeIf { it.size <= StickerPack.BYTES }
        }

        private fun coarse(image: Bitmap): Bitmap {
            val points = IntArray(SIDE * SIDE)
            image.getPixels(points, 0, SIDE, 0, 0, SIDE, SIDE)
            for (i in points.indices) { val c = points[i]; points[i] = Color.argb((Color.alpha(c) + 8) / 17 * 17, Color.red(c), Color.green(c), Color.blue(c)) }
            return Bitmap.createBitmap(points, SIDE, SIDE, Bitmap.Config.ARGB_8888)
        }
    }
}
