package app.ryadom.core

/** Поиск по тексту сообщений. Правила общие с iPhone: регистр не важен, «ё» и «е» одно и то же, слово ищется и внутри других слов. */
class TextSearch private constructor(private val words: List<String>) {
    /** Где в тексте нашлись слова запроса. `null`, если нашлись не все. */
    fun find(text: String): List<IntRange>? {
        val plain = fold(text)
        val found = mutableListOf<IntRange>()
        for (word in words) {
            var at = plain.indexOf(word)
            if (at < 0) return null
            while (at >= 0) { found += at until at + word.length; at = plain.indexOf(word, at + word.length) }
        }
        return found.sortedBy { it.first }
    }

    companion object {
        const val SHORTEST = 2

        /** `null`, если набрано слишком мало. */
        fun of(query: String): TextSearch? = fold(query).split(Regex("\\s+")).filter { it.isNotEmpty() }.distinct().takeIf { words -> words.sumOf { it.length } >= SHORTEST }?.let(::TextSearch)

        /** По одному знаку, чтобы места в тексте не сдвинулись. */
        private fun fold(text: String) = String(CharArray(text.length) { i -> text[i].lowercaseChar().let { if (it == 'ё') 'е' else it } })

        /** Кусок текста вокруг первого совпадения и места совпадений в нём. */
        fun excerpt(text: String, found: List<IntRange>, lead: Int = 24): Pair<String, List<IntRange>> {
            val line = text.replace('\n', ' ')
            val first = found.firstOrNull()?.first ?: return line to emptyList()
            if (first <= lead) return line to found
            // Начинаем с целого слова.
            val start = line.indexOf(' ', first - lead).let { if (it in 0 until first) it + 1 else first }
            return "…" + line.substring(start) to found.filter { it.first >= start }.map { it.first - start + 1..it.last - start + 1 }
        }
    }
}
