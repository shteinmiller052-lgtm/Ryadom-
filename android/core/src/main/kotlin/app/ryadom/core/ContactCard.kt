package app.ryadom.core

/**
 * Карточка человека в чате. Это обычное сообщение: старые версии покажут его строкой.
 * Вид общий с iPhone, карточкой считается только точное совпадение текста и ссылки.
 */
data class ContactCard(val userId: String, val name: String, val username: String) {
    val body get() = "$TITLE$name (@$username)"
    val html get() = "<a href=\"$LINK${escape(userId)}\">${escape(name)}</a>"

    companion object {
        private const val TITLE = "Контакт: "
        private const val LINK = "https://matrix.to/#/"
        private val shape = Regex("<a href=\"${Regex.escape(LINK)}(@[^\"<>:]+:[^\"<>]+)\">([^<>]+)</a>")
        private val breaks = Regex("[\\r\\n\\u2028\\u2029]+")

        /** `null`, если короткого имени ещё нет: без него человека не найти. */
        fun of(userId: String, name: String, username: String): ContactCard? {
            val title = name.replace(breaks, " ").trim()
            return if (title.isEmpty() || !Username.isValid(username)) null else ContactCard(userId, title, username)
        }

        fun parse(body: String, html: String?): ContactCard? {
            val (id, link) = shape.matchEntire(html ?: return null)?.destructured ?: return null
            if (!body.startsWith(TITLE) || !body.endsWith(")")) return null
            val start = body.lastIndexOf(" (@")
            if (start < TITLE.length) return null
            val card = of(unescape(id), body.substring(TITLE.length, start), body.substring(start + 3, body.length - 1)) ?: return null
            return card.takeIf { it.name == unescape(link) && it.body == body }
        }

        private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        /** SDK пересобирает разметку и сам пишет неразрывный пробел словом. */
        private fun unescape(text: String) = text.replace("&nbsp;", "\u00a0").replace("&quot;", "\"").replace("&#39;", "'").replace("&gt;", ">").replace("&lt;", "<").replace("&amp;", "&")
    }
}

/** Короткие имена в тексте сообщения. Адрес почты и полный адрес Matrix ими не считаются. */
object Mentions {
    data class Mention(val start: Int, val end: Int, val username: String)
    private val shape = Regex("(?<![\\p{L}\\p{N}._/@-])@([A-Za-z][A-Za-z0-9_]{3,31})(?![A-Za-z0-9_]|[.:][A-Za-z0-9])")

    fun find(text: String): List<Mention> =
        if ('@' !in text) emptyList() else shape.findAll(text).map { Mention(it.range.first, it.range.last + 1, it.groupValues[1].lowercase()) }.toList()
}
