package app.ryadom.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Стикеры и живые эмодзи из папки `stickers/`, общей с iPhone. Всё лежит внутри приложения. */
@Serializable
class StickerCatalog(val quickReactions: List<String> = listOf("❤️", "👍", "😂", "😮"), val packs: List<Pack> = emptyList(), val emoji: List<Group> = emptyList()) {
    @Serializable data class Pack(val id: String, val title: String, val cover: String, val stickers: List<Sticker>)
    @Serializable data class Sticker(val id: String, val emoji: String, val text: String)
    @Serializable data class Group(val title: String, val items: List<Emoji>)
    @Serializable data class Emoji(val e: String, val file: String)

    private val stickers by lazy { packs.flatMap { p -> p.stickers.map { StickerName(p.id, it.id) to it } }.toMap() }
    private val animations by lazy { emoji.flatMap { it.items }.associate { BigEmoji.plain(it.e) to it.file } }

    fun find(name: StickerName): Sticker? = stickers[name]
    /** Имя анимации эмодзи или `null`, если живого варианта нет. */
    fun animation(emoji: String): String? = animations[BigEmoji.plain(emoji)]

    fun search(text: String): List<StickerName> {
        val query = text.trim()
        return if (query.isEmpty()) emptyList() else stickers.filter { (_, s) -> s.text.contains(query, ignoreCase = true) || BigEmoji.plain(s.emoji) == BigEmoji.plain(query) }.keys.toList()
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        fun parse(text: String): StickerCatalog = json.decodeFromString(text)

        /** Каталог этой версии приложения. Заполняется при запуске. */
        @Volatile var current = StickerCatalog()
    }
}

/**
 * Стикер уходит обычной картинкой, а узнают его по имени файла. Имя прислал другой человек,
 * поэтому файлы приложения открываются, только если такая пара есть в каталоге.
 */
data class StickerName(val pack: String, val id: String) {
    val fileName get() = "ryadom-sticker.$pack.$id.webp"
    /** Для списка чатов и уведомления. */
    val label get() = listOfNotNull(StickerCatalog.current.find(this)?.emoji, "Стикер").joinToString(" ")

    companion object {
        private val shape = Regex("^ryadom-sticker\\.([a-z0-9-]+)\\.([a-z0-9-]+)\\.webp$")
        fun parse(fileName: String): StickerName? = shape.matchEntire(fileName)?.destructured?.let { (pack, id) -> StickerName(pack, id) }
    }
}

/** Сообщение из одних эмодзи показывается крупно и без пузыря. */
object BigEmoji {
    const val LIMIT = 3
    private const val VARIATION = 0xFE0F
    private const val JOINER = 0x200D
    private const val KEYCAP = 0x20E3

    /** iPhone и Android по-разному ставят невидимый знак U+FE0F, поэтому сравнивать надо без него. */
    fun plain(text: String) = text.replace("\uFE0F", "")

    /** От одного до трёх эмодзи, если кроме них в тексте ничего нет. */
    fun split(text: String): List<String>? {
        val points = text.trim().codePoints().toArray()
        if (points.isEmpty() || points.size > 40) return null
        val found = mutableListOf<String>()
        var i = 0
        while (i < points.size) {
            if (points[i] == ' '.code) { i++; continue }
            val end = one(points, i) ?: return null
            found += String(points, i, end - i)
            if (found.size > LIMIT) return null
            i = end
        }
        return found
    }

    /** Где кончается эмодзи, который начинается здесь. */
    private fun one(p: IntArray, start: Int): Int? {
        fun at(i: Int) = p.getOrElse(i) { 0 }
        if (isFlag(at(start))) return if (isFlag(at(start + 1))) start + 2 else null
        if (at(start) < 0x80) { // цифра в рамке
            if (at(start).toChar() !in "0123456789#*") return null
            val i = if (at(start + 1) == VARIATION) start + 2 else start + 1
            return if (at(i) == KEYCAP) i + 1 else null
        }
        var i = start
        while (true) {
            if (!isPicture(at(i), at(i + 1) == VARIATION)) return null
            i++
            if (at(i) == VARIATION) i++
            if (at(i) in 0x1F3FB..0x1F3FF) i++ // цвет кожи
            while (at(i) in 0xE0020..0xE007F) i++ // флаги Англии, Шотландии и Уэльса
            if (at(i) != JOINER) return i
            i++
        }
    }

    private fun isFlag(c: Int) = c in 0x1F1E6..0x1F1FF

    private fun isPicture(c: Int, isMarked: Boolean) = when (c) {
        in 0x1F000..0x1FBFF -> !isFlag(c)
        in 0x2100..0x2BFF, 0x00A9, 0x00AE, 0x203C, 0x2049, 0x3030, 0x303D, 0x3297, 0x3299 ->
            isMarked || c in ALONE || StickerCatalog.current.animation(String(Character.toChars(c))) != null || c in 0x2640..0x2642
        else -> false
    }

    /** Старые знаки, которые и без U+FE0F рисуются картинкой. */
    private val ALONE = (listOf(0x23F0, 0x23F3, 0x267F, 0x2693, 0x26A1, 0x26CE, 0x26D4, 0x26EA, 0x26F5, 0x26FA, 0x26FD, 0x2705, 0x2728, 0x274C, 0x274E, 0x2757, 0x27B0, 0x27BF, 0x2B50, 0x2B55) +
        (0x231A..0x231B) + (0x23E9..0x23EC) + (0x25FD..0x25FE) + (0x2614..0x2615) + (0x2648..0x2653) + (0x26AA..0x26AB) + (0x26BD..0x26BE) + (0x26C4..0x26C5) + (0x26F2..0x26F3) +
        (0x270A..0x270B) + (0x2753..0x2755) + (0x2795..0x2797) + (0x2B1B..0x2B1C)).toSet()
}
