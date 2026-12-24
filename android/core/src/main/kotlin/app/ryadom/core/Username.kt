package app.ryadom.core

/** Короткое имя, по которому человека находят. Правила те же, что на сервере (server/gate/contacts.go). */
object Username {
    const val LIMIT = 32
    private val shape = Regex("[a-z][a-z0-9_]{3,31}")

    fun clean(text: String): String = text.trim().removePrefix("@").lowercase()
    fun isValid(name: String): Boolean = shape.matches(name)

    /** Что не так с именем, пока его набирают. `null`, если всё хорошо или говорить ещё рано. */
    fun problem(name: String): String? = when {
        name.isEmpty() -> null
        name.any { it !in 'a'..'z' && it !in '0'..'9' && it != '_' } -> "Подойдут только латинские буквы, цифры и «_»."
        name.first() !in 'a'..'z' -> "Первой должна быть буква."
        name.length > LIMIT -> "Не больше $LIMIT знаков."
        else -> null
    }

    /** Имя, которое стоит искать на сервере, или `null`, если набрано что-то другое. */
    fun query(text: String): String? = clean(text).takeIf(::isValid)

    /** Подходит ли человек или чат под набранное: по части имени или короткого имени, а после «@» только по короткому. */
    fun matches(text: String, title: String, username: String): Boolean {
        val part = clean(text)
        return part.isEmpty() || username.contains(part) || !text.trim().startsWith("@") && title.contains(text.trim(), ignoreCase = true)
    }
}
