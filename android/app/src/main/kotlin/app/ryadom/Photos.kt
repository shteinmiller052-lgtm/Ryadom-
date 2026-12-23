package app.ryadom

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.util.Log
import android.util.LruCache
import androidx.compose.runtime.mutableStateMapOf
import app.ryadom.matrix.MatrixSession
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Портреты людей. Фото, которое человек поставил себе сам, приходит с сервера.
 * Фото, которое для контакта выбрали вы, остаётся на этом телефоне и показывается вместо него.
 */
class Photos(private val vault: Vault, private val matrix: suspend () -> MatrixSession) {
    private enum class Kind { Own, Chosen }

    /** Меняется, когда у человека сменилось фото: экраны перечитывают картинку. */
    private val versions = mutableStateMapOf<String, Int>()
    private val memory = LruCache<String, Bitmap>(40)
    private val nextCheck = HashMap<String, Long>()
    private val folder get() = File(vault.root, "photos")

    private fun file(user: String, kind: Kind) = File(folder, Base64.getUrlEncoder().encodeToString(user.toByteArray()) + "." + kind.name.lowercase() + ".jpg")
    private fun key(user: String, large: Boolean) = "$user ${version(user)} $large"

    fun version(user: String) = versions[user] ?: 0
    fun ready(user: String, large: Boolean): Bitmap? = memory.get(key(user, large))
    fun hasChosen(user: String): Boolean { version(user); return file(user, Kind.Chosen).exists() }

    suspend fun load(user: String, large: Boolean): Bitmap? = ready(user, large) ?: run {
        val key = key(user, large)
        withContext(Dispatchers.IO) {
            val file = Kind.entries.reversed().map { file(user, it) }.firstOrNull { it.exists() } ?: return@withContext null
            runCatching { decode(file.readBytes(), if (large) SIDE else 330) }.getOrNull()
        }?.also { memory.put(key, it) }
    }

    /** Спрашивает сервер о новом фото: в списках не чаще раза в десять минут на человека, в открытом профиле сразу. */
    suspend fun refresh(user: String, isOpen: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!isOpen && (nextCheck[user] ?: 0L) > now) return
        nextCheck[user] = now + 600_000
        try {
            val session = matrix()
            val current = session.photoAddress(user).orEmpty()
            val known = withContext(Dispatchers.IO) { vault.read(INDEX, ADDRESSES) }.orEmpty()
            if (current == known[user].orEmpty()) return
            val photo = if (current.isEmpty()) null else session.download(current).let { data -> withContext(Dispatchers.IO) { decode(data, SIDE) } }
            save(photo?.let(::jpeg), user, Kind.Own)
            withContext(Dispatchers.IO) { synchronized(this@Photos) { vault.write(INDEX, ADDRESSES, vault.read(INDEX, ADDRESSES).orEmpty() + (user to current)) } }
        } catch (e: CancellationException) {
            nextCheck.remove(user)
            throw e
        } catch (e: Exception) {
            Log.w(AppModel.TAG, "фото", e)
            nextCheck[user] = now + 30_000
        }
    }

    suspend fun choose(photo: Bitmap?, user: String) = save(photo?.let(::jpeg), user, Kind.Chosen)

    /** Своё фото: сначала сервер, потом экран, чтобы не показать то, чего не видят остальные. */
    suspend fun setMine(photo: Bitmap?, user: String) {
        val data = photo?.let(::jpeg)
        matrix().setPhoto(data)
        save(data, user, Kind.Own)
        nextCheck.remove(user)
    }

    private suspend fun save(data: ByteArray?, user: String, kind: Kind) {
        withContext(Dispatchers.IO) {
            val file = file(user, kind)
            if (data != null) { folder.mkdirs(); file.writeBytes(data) } else file.delete()
        }
        versions[user] = version(user) + 1
    }

    fun clear() {
        memory.evictAll()
        nextCheck.clear()
        versions.clear()
    }

    companion object {
        const val SIDE = 960
        private const val INDEX = "photo-index"
        private val ADDRESSES = MapSerializer(String.serializer(), String.serializer())

        /** Новый файл, поэтому данных о месте и времени съёмки в нём нет. */
        private fun jpeg(photo: Bitmap): ByteArray = ByteArrayOutputStream().also { photo.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()

        /** Уменьшает при чтении, не разворачивая в памяти снимок целиком. Поворот из камеры учитывается. */
        fun decode(data: ByteArray, side: Int): Bitmap {
            if (Build.VERSION.SDK_INT >= 28) return ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > side) decoder.setTargetSize((info.size.width.toLong() * side / longest).toInt().coerceAtLeast(1), (info.size.height.toLong() * side / longest).toInt().coerceAtLeast(1))
            }.also { if (Build.VERSION.SDK_INT >= 34) it.gainmap = null } // яркость HDR маленькому портрету не нужна
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, options)
            options.inJustDecodeBounds = false
            options.inSampleSize = Integer.highestOneBit((maxOf(options.outWidth, options.outHeight) / side).coerceAtLeast(1))
            val image = checkNotNull(BitmapFactory.decodeByteArray(data, 0, data.size, options)) { "это не картинка" }
            val turn = when (ExifInterface(data.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> return image
            }
            return Bitmap.createBitmap(image, 0, 0, image.width, image.height, Matrix().apply { postRotate(turn) }, true)
        }
    }
}
