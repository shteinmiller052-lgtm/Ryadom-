package app.ryadom

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.LruCache
import android.util.Size
import android.webkit.MimeTypeMap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.core.content.FileProvider
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.FrameDropEffect
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.InAppMp4Muxer
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import app.ryadom.core.ChatSummary
import app.ryadom.core.StickerName
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.ChatTimeline
import app.ryadom.matrix.MatrixError
import app.ryadom.matrix.MatrixSession
import app.ryadom.matrix.Media
import app.ryadom.matrix.MediaKeeper
import app.ryadom.matrix.Outgoing
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class AttachmentError(message: String) : Exception(message)

/** Файл, выбранный для отправки: его видно над полем ввода, пока он готовится. */
class Pending(val name: String, val isVideo: Boolean) {
    var cover by mutableStateOf<Bitmap?>(null)
        internal set
    /** Доля готовности видео. */
    var part by mutableStateOf(0f)
        internal set
    var ready by mutableStateOf<Outgoing?>(null)
        internal set
    internal var job: Job? = null
}

/**
 * Вложения. Перед отправкой снимок и видео уменьшаются и теряют данные о месте съёмки.
 * Сервер хранит вложения недолго, поэтому полученное и отправленное лежит расшифрованным в закрытой папке приложения, пока человек не выйдет.
 */
class Attachments(private val app: Context, private val scope: CoroutineScope, private val matrix: suspend () -> MatrixSession, hasSticker: (StickerName) -> Boolean, private val say: (String) -> Unit) {
    private val folder = File(app.cacheDir, "attachments")
    private val outbox get() = File(folder, "out")
    private val keeper = MediaKeeper(File(app.filesDir, "attachments"), MediaKeeper.Conditions(
        isCheap = { app.getSystemService(ConnectivityManager::class.java).run { getNetworkCapabilities(activeNetwork) }?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true },
        freeSpace = { app.filesDir.usableSpace }, hasSticker = hasSticker))
    private val waiting = mutableStateMapOf<String, SnapshotStateList<Pending>>()
    private val converting = Mutex()
    private val covers = object : LruCache<String, Bitmap>(48 shl 20) { override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount }
    /** Загружаемые файлы: адрес и доля. */
    val loading = mutableStateMapOf<String, Float>()
    /** Файлы, которых уже нет ни на сервере, ни на этом телефоне. */
    private val gone = mutableStateMapOf<String, Boolean>()
    fun isGone(media: Media) = media.address in gone
    /** На телефоне нет места, и новые вложения не сохраняются. */
    var isFull by mutableStateOf(false)
        private set

    /** Скачивает новое и сообщает серверу, что оно сохранено. */
    suspend fun keep(chats: List<ChatSummary>, services: Services) {
        withContext(Dispatchers.IO) { keeper.look(chats, services.matrix, services.gate) }
        isFull = keeper.isFull
    }

    /** Файл своего сообщения, удалённого у всех, исчезает и здесь, и на сервере. */
    suspend fun delete(message: ChatMessage, services: Services) {
        val media = message.media?.takeIf { message.isOwn } ?: return
        withContext(Dispatchers.IO) { keeper.delete(media, message.eventId ?: return@withContext, services.gate) }
        covers.remove(media.address)
    }

    /** Выход из учётной записи. */
    fun wipe() {
        keeper.wipe()
        clear()
        gone.clear()
        isFull = false
    }

    /** Временные файлы: то, что не успели отправить. */
    fun clear() {
        waiting.values.flatten().forEach { it.job?.cancel() }
        waiting.clear()
        covers.evictAll()
        folder.deleteRecursively()
    }

    // Отправка

    fun pending(room: String): List<Pending> = waiting[room].orEmpty()

    fun add(room: String, uris: List<Uri>, asFile: Boolean) {
        val list = waiting.getOrPut(room) { mutableStateListOf() }
        if (uris.size > LIMIT - list.size) say("За один раз можно отправить не больше $LIMIT файлов.")
        for (uri in uris.take(LIMIT - list.size)) {
            val type = app.contentResolver.getType(uri).orEmpty()
            val item = Pending(nameOf(uri), isVideo = type.startsWith("video/") && !asFile)
            list += item
            item.job = scope.launch {
                try { item.ready = prepare(uri, type, asFile, item) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    android.util.Log.w(AppModel.TAG, "вложение", e)
                    list -= item
                    say((e as? AttachmentError)?.message ?: "Не получилось открыть файл «${item.name}».")
                }
            }
        }
    }

    fun remove(room: String, item: Pending) {
        item.job?.cancel()
        waiting[room]?.remove(item)
        scope.launch(Dispatchers.IO) { item.ready?.file?.parentFile?.deleteRecursively() }
    }

    /** Выбранное уходит по одному, подпись стоит под первым. Что не ушло, возвращается в поле ввода. */
    suspend fun send(chat: ChatTimeline, caption: String, replyTo: String?) {
        val list = waiting[chat.roomId] ?: return
        val items = list.toList()
        list.clear()
        items.forEachIndexed { i, item ->
            try { chat.send(checkNotNull(item.ready), caption.takeIf { i == 0 }, replyTo.takeIf { i == 0 }) } catch (e: Exception) {
                list.addAll(0, items.drop(i))
                throw if (i > 0) PartlySent(e.message) else e
            }
            withContext(Dispatchers.IO) { item.ready?.file?.parentFile?.deleteRecursively() }
        }
    }

    /** Подпись уже ушла вместе с первым файлом. */
    class PartlySent(message: String?) : Exception(message ?: "Часть файлов не отправилась. Попробуйте ещё раз.")

    /** Место для снимка, который сделает камера телефона. */
    fun newPhoto(): Uri = share(File(File(outbox, UUID.randomUUID().toString()).apply { mkdirs() }, "Фото.jpg"))

    fun newVoice(): File = place("Голосовое сообщение.m4a")

    private fun place(name: String) = File(File(outbox, UUID.randomUUID().toString()).apply { mkdirs() }, name)

    private suspend fun prepare(uri: Uri, type: String, asFile: Boolean, item: Pending): Outgoing = when {
        asFile || !(type.startsWith("image/") || type.startsWith("video/")) || type == "image/svg+xml" -> withContext(Dispatchers.IO) {
            Outgoing(Media.Kind.File, copy(uri, item.name), type.ifEmpty { Media.UNKNOWN })
        }
        type == "image/gif" -> withContext(Dispatchers.IO) { // уменьшенный снимок потерял бы движение
            val file = copy(uri, item.name)
            val small = Photos.decode(file.readBytes(), COVER)
            withContext(Dispatchers.Main) { item.cover = small }
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true; BitmapFactory.decodeFile(file.path, this) }
            Outgoing(Media.Kind.Image, file, type, size.outWidth, size.outHeight, cover = cover(small))
        }
        type.startsWith("image/") -> withContext(Dispatchers.IO) {
            val data = app.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw AttachmentError("Не получилось открыть снимок.")
            val photo = opaque(Photos.decode(data, PHOTO))
            val small = shrink(photo, COVER)
            withContext(Dispatchers.Main) { item.cover = small }
            val file = place(item.name.substringBeforeLast('.') + ".jpg")
            file.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 85, it) } // новый файл: сведений о месте и времени в нём нет
            Outgoing(Media.Kind.Image, file, "image/jpeg", photo.width, photo.height, cover = cover(small))
        }
        else -> video(uri, item)
    }

    private suspend fun video(uri: Uri, item: Pending): Outgoing {
        val (width, height) = withContext(Dispatchers.IO) { look(uri) { frame, w, h, _ -> withContext(Dispatchers.Main) { item.cover = frame }; w to h } }
        val isHeavy = withContext(Dispatchers.IO) { isHeavy(uri) }
        val target = place(item.name.substringBeforeLast('.') + ".mp4")
        converting.withLock { convert(uri, target, width, height, isHeavy) { item.part = it } }
        if (target.length() > MAX) { target.delete(); throw AttachmentError(TOO_BIG) }
        return withContext(Dispatchers.IO) {
            look(Uri.fromFile(target)) { frame, w, h, duration -> Outgoing(Media.Kind.Video, target, "video/mp4", w, h, duration, frame?.let(::cover)) }
        }
    }

    private suspend fun <T> look(uri: Uri, use: suspend (Bitmap?, Int, Int, Long) -> T): T {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(app, uri)
            fun number(key: Int) = reader.extractMetadata(key)?.toLongOrNull() ?: 0
            var w = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
            var h = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
            if (number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0L) w = h.also { h = w }
            if (w <= 0 || h <= 0) throw AttachmentError("В этом файле нет видео.")
            return use(reader.getFrameAtTime(0)?.let { shrink(it, COVER) }, w, h, number(MediaMetadataRetriever.METADATA_KEY_DURATION))
        } finally { reader.release() }
    }

    /** Камера снимает и 60 кадров в секунду, и с большим запасом качества: такое видео вдвое-втрое дольше идёт до собеседника. */
    private fun isHeavy(uri: Uri): Boolean {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(app, uri)
            fun number(key: Int) = reader.extractMetadata(key)?.toLongOrNull() ?: 0
            val seconds = number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000.0
            return number(MediaMetadataRetriever.METADATA_KEY_BITRATE) > BITRATE * 3 / 2 || Build.VERSION.SDK_INT >= 28 && seconds > 0 && number(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT) / seconds > 35
        } finally { reader.release() }
    }

    /** H.264 и AAC понимает любой телефон. Работает на главном потоке, кодирует сам телефон. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun convert(uri: Uri, target: File, width: Int, height: Int, isHeavy: Boolean, progress: (Float) -> Unit) = withContext(Dispatchers.Main) {
        val longest = maxOf(width, height)
        val effects = listOfNotNull(
            if (isHeavy) FrameDropEffect.createDefaultFrameDropEffect(30f) else null,
            if (longest > VIDEO) Presentation.createForHeight((height.toLong() * VIDEO / longest).toInt() / 2 * 2) else null)
        // Без этого media3 берёт 4 Мбит/с, а для 60 кадров все 8: полминуты весили бы 30 МБ.
        val part = minOf(1.0, VIDEO.toDouble() / longest).let { width * it * height * it / (VIDEO * VIDEO * 9 / 16) }
        val encoder = DefaultEncoderFactory.Builder(app).setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate((BITRATE * part).toInt().coerceIn(BITRATE / 4, BITRATE * 4 / 3)).build()).build()
        val source = EditedMediaItem.Builder(MediaItem.fromUri(uri)).setEffects(Effects(emptyList(), effects)).build()
        val composition = Composition.Builder(EditedMediaItemSequence.Builder(source).build()).setHdrMode(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).build()
        coroutineScope {
            var watching: Job? = null
            try {
                suspendCancellableCoroutine { c ->
                    val transformer = Transformer.Builder(app).setVideoMimeType(MimeTypes.VIDEO_H264).setAudioMimeType(MimeTypes.AUDIO_AAC).setEncoderFactory(encoder)
                        .setMuxerFactory(InAppMp4Muxer.Factory { it.clear() }) // место съёмки и модель телефона никому не отправляются
                        .addListener(object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, result: ExportResult) { if (c.isActive) c.resume(Unit) }
                            override fun onError(composition: Composition, result: ExportResult, e: ExportException) {
                                android.util.Log.w(AppModel.TAG, "видео", e)
                                if (c.isActive) c.resumeWithException(AttachmentError("Этот телефон не смог подготовить видео. Его можно отправить как файл, без сжатия."))
                            }
                        }).build()
                    c.invokeOnCancellation { scope.launch { transformer.cancel() } }
                    transformer.start(composition, target.path)
                    watching = launch {
                        val holder = ProgressHolder()
                        while (true) { delay(300); if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress(holder.progress / 100f) }
                    }
                }
            } finally { watching?.cancel() }
        }
    }

    private fun copy(uri: Uri, name: String): File {
        val target = place(name)
        val source = app.contentResolver.openInputStream(uri) ?: throw AttachmentError("Не получилось открыть файл «$name».")
        source.use { input ->
            target.outputStream().use { output ->
                val buffer = ByteArray(1 shl 16)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > MAX) { target.delete(); throw AttachmentError(TOO_BIG) }
                    output.write(buffer, 0, n)
                }
                if (total == 0L) throw AttachmentError("Файл «$name» пустой.")
            }
        }
        return target
    }

    private fun nameOf(uri: Uri): String {
        val name = runCatching { app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull()
        return Media.safe(name ?: uri.lastPathSegment.orEmpty())
    }

    // Получение

    fun readyCover(media: Media): Bitmap? = covers.get(media.address)

    suspend fun cover(media: Media): Bitmap? = readyCover(media) ?: runCatching {
        withContext(Dispatchers.IO) {
            if (media.isLocal) matrix().localCover(media)
            else noticingGone(media) { keeper.fetchCover(matrix(), media) ?: if (media.kind == Media.Kind.Image && media.size < WHOLE) keeper.fetch(matrix(), media).readBytes() else null }
        }?.let { data -> withContext(Dispatchers.Default) { Photos.decode(data, COVER) } }
    }.onFailure { if (it is CancellationException) throw it }.getOrNull()?.also { covers.put(media.address, it) }

    private suspend fun <T> noticingGone(media: Media, work: suspend () -> T): T {
        if (isGone(media) && !keeper.isKept(media)) throw MatrixError.MediaGone()
        return try { work() } catch (e: MatrixError.MediaGone) { gone[media.address] = true; throw e }
    }

    /** Расшифрованный файл. Второй раз не скачивается. */
    suspend fun file(media: Media): File {
        if (withContext(Dispatchers.IO) { keeper.isKept(media) }) return keeper.place(media)
        loading[media.address] = 0f
        try {
            return withContext(Dispatchers.IO) { noticingGone(media) { keeper.fetchNow(matrix(), media) { part -> scope.launch { if (media.address in loading) loading[media.address] = part } } } }
        } finally { loading.remove(media.address) }
    }

    fun share(file: File): Uri = FileProvider.getUriForFile(app, app.packageName + ".files", file)

    /** Тип по расширению имени: тому, что написал отправитель, система не обязана верить. */
    private fun mime(file: File, media: Media) = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase()) ?: media.mime

    suspend fun viewIntent(media: Media): Intent = file(media).let { Intent(Intent.ACTION_VIEW).setDataAndType(share(it), mime(it, media)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    suspend fun sendIntent(media: Media): Intent = file(media).let {
        Intent.createChooser(Intent(Intent.ACTION_SEND).setType(mime(it, media)).putExtra(Intent.EXTRA_STREAM, share(it)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null)
    }

    @get:androidx.annotation.ChecksSdkIntAtLeast(api = 29)
    val canSave get() = Build.VERSION.SDK_INT >= 29

    /** Снимок и видео попадают в галерею, остальное в «Загрузки». До Android 10 для этого нужно отдельное разрешение, там кнопки нет. */
    @androidx.annotation.RequiresApi(29)
    suspend fun save(media: Media): String {
        val file = file(media)
        return withContext(Dispatchers.IO) {
            val (table, place) = when (media.kind) {
                Media.Kind.Image -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_PICTURES
                Media.Kind.Video -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_MOVIES
                else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to Environment.DIRECTORY_DOWNLOADS
            }
            val resolver = app.contentResolver
            val uri = checkNotNull(resolver.insert(table, ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime(file, media))
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$place/Рядом")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            })) { "Не удалось сохранить файл." }
            try {
                checkNotNull(resolver.openOutputStream(uri)).use { out -> file.inputStream().use { it.copyTo(out) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (e: Exception) { resolver.delete(uri, null, null); throw e }
            if (place == Environment.DIRECTORY_DOWNLOADS) "Сохранено в «Загрузки»" else "Сохранено в галерею"
        }
    }

    companion object {
        const val LIMIT = 10
        const val PHOTO = 2560
        private const val VIDEO = 1280
        /** Для 1280x720: полминуты весят около 10 МБ. */
        private const val BITRATE = 2_500_000
        private const val COVER = 800
        /** Снимок без миниатюры показываем в ленте целиком, если он не больше этого. */
        private const val WHOLE = 12L shl 20
        private const val MAX = 200L shl 20
        private const val TOO_BIG = "Файл больше 200 МБ. Такие пока не отправляются."

        /** Ссылку из чужого приложения открываем, только если она не ведёт к нашим собственным файлам. */
        fun isForeign(uri: Uri, own: String) = uri.scheme == "content" && uri.authority?.substringAfterLast('@')?.startsWith(own) == false

        private fun shrink(image: Bitmap, side: Int): Bitmap {
            val longest = maxOf(image.width, image.height)
            if (longest <= side) return image
            val size = Size((image.width.toLong() * side / longest).toInt().coerceAtLeast(1), (image.height.toLong() * side / longest).toInt().coerceAtLeast(1))
            return Bitmap.createScaledBitmap(image, size.width, size.height, true)
        }

        /** У JPEG нет прозрачности: без белой подложки она стала бы чёрной. */
        private fun opaque(image: Bitmap): Bitmap = if (!image.hasAlpha()) image else
            Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888).also { Canvas(it).apply { drawColor(Color.WHITE); drawBitmap(image, 0f, 0f, null) } }

        private fun cover(image: Bitmap) = shrink(image, COVER).let { small ->
            Outgoing.Cover(ByteArrayOutputStream().also { opaque(small).compress(Bitmap.CompressFormat.JPEG, 75, it) }.toByteArray(), small.width, small.height)
        }
    }
}
