package app.ryadom.matrix

import app.ryadom.core.StickerName
import java.io.File
import org.matrix.rustcomponents.sdk.MediaSource
import org.matrix.rustcomponents.sdk.MessageType

/** Вложение в сообщении. На сервере лежит только шифротекст, ключ приходит внутри сообщения. */
class Media(
    val kind: Kind, val name: String, val mime: String, val size: Long, val width: Int, val height: Int, /** Миллисекунды. */ val duration: Long,
    internal val caption: String, internal val source: MediaSource, internal val cover: MediaSource?,
    /** Записано в чате микрофоном, а не прислано файлом. */
    val isVoice: Boolean = false,
    /** Громкость голосового. Шкалу выбирает отправитель. */
    val wave: List<Float> = emptyList(),
) {
    enum class Kind { Image, Video, Audio, File }

    val address: String = source.url()
    /** Стикер узнаётся по имени файла. В каталоге этой версии его может и не быть. */
    val sticker: StickerName? = if (kind == Kind.Image) StickerName.parse(name) else null
    val coverAddress: String? = cover?.url()

    // Каждое обновление ленты создаёт объекты заново, а вложение то же самое.
    override fun equals(other: Any?) = other is Media && other.address == address && other.coverAddress == coverAddress && other.caption == caption
    override fun hashCode() = address.hashCode()

    companion object {
        internal fun from(type: MessageType): Media? = when (type) {
            is MessageType.Image -> type.content.run {
                Media(Kind.Image, filename, info?.mimetype ?: "image/jpeg", number(info?.size), side(info?.width), side(info?.height), 0, caption.orEmpty(), source, info?.thumbnailSource)
            }
            is MessageType.Video -> type.content.run {
                Media(Kind.Video, filename, info?.mimetype ?: "video/mp4", number(info?.size), side(info?.width), side(info?.height), info?.duration?.toMillis() ?: 0, caption.orEmpty(), source, info?.thumbnailSource)
            }
            is MessageType.File -> type.content.run { Media(Kind.File, filename, info?.mimetype ?: UNKNOWN, number(info?.size), 0, 0, 0, caption.orEmpty(), source, null) }
            is MessageType.Audio -> type.content.run { Media(Kind.Audio, filename, info?.mimetype ?: UNKNOWN, number(info?.size), 0, 0, (info?.duration ?: audio?.duration)?.toMillis() ?: 0, caption.orEmpty(), source, null,
                voice != null, audio?.waveform.orEmpty().take(1000).map { it.toFloat() }) }
            else -> null
        }

        const val UNKNOWN = "application/octet-stream"

        // Размеры прислал собеседник, поэтому верить им можно только в разумных пределах.
        private fun number(value: ULong?) = value?.coerceAtMost(Long.MAX_VALUE.toULong())?.toLong() ?: 0
        private fun side(value: ULong?) = value?.coerceAtMost(20_000uL)?.toInt() ?: 0
    }
}

/** Файл, готовый к отправке: уже уменьшенный и без данных о месте съёмки. */
class Outgoing(val kind: Media.Kind, val file: File, val mime: String, val width: Int = 0, val height: Int = 0, val duration: Long = 0, val cover: Cover? = null, /** Только у голосового. */ val wave: List<Float>? = null) {
    class Cover(val data: ByteArray, val width: Int, val height: Int)
}
