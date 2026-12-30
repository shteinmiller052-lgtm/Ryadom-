package app.ryadom.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ContactCardTest {
    private val id = "@u1:chat.example"

    @Test fun roundTrip() {
        for (name in listOf("Марти", "Аня (дача)", "A & B <\"друзья\">", "O'Нил", "Папа (@papa)", "Два\u00a0слова")) {
            val card = ContactCard.of(id, name, "marti_77")!!
            assertEquals("Контакт: $name (@marti_77)", card.body)
            assertEquals(card, ContactCard.parse(card.body, card.html))
        }
        assertEquals("<a href=\"https://matrix.to/#/@u1:chat.example\">A &amp; B</a>", ContactCard.of(id, "A & B", "marti_77")!!.html)
        assertEquals("Марти Второй", ContactCard.of(id, "Марти\nВторой", "marti_77")!!.name)
    }

    /** SDK после разбора оставляет кавычки как есть. */
    @Test fun rebuiltHtml() {
        assertEquals("A \"Б\"", ContactCard.parse("Контакт: A \"Б\" (@marti_77)", "<a href=\"https://matrix.to/#/$id\">A \"Б\"</a>")?.name)
        assertEquals("А\u00a0Б", ContactCard.parse("Контакт: А\u00a0Б (@marti_77)", "<a href=\"https://matrix.to/#/$id\">А&nbsp;Б</a>")?.name)
    }

    @Test fun plainText() {
        val body = "Контакт: Марти (@marti_77)"
        val html = "<a href=\"https://matrix.to/#/$id\">Марти</a>"
        assertNull(ContactCard.parse(body, null))
        assertNull(ContactCard.parse(body, "Вот $html"))
        assertNull(ContactCard.parse(body, html + html))
        assertNull(ContactCard.parse(body, html.replace("Марти", "Мама")))
        assertNull(ContactCard.parse(body, html.replace("matrix.to", "example.org")))
        assertNull(ContactCard.parse(body, html.replace(id, "marti")))
        assertNull(ContactCard.parse("$body!", html))
        assertNull(ContactCard.parse("Контакт: Марти (@м)", html))
        assertNull(ContactCard.parse("Контакт: Марти (@Marti_77)", html))
        assertNull(ContactCard.parse("Контакт:  (@marti_77)", html))
        assertNull(ContactCard.of(id, "Марти", ""))
        assertNull(ContactCard.of(id, " \n", "marti_77"))
    }

    @Test fun mentions() {
        fun names(text: String) = Mentions.find(text).map { text.substring(it.start, it.end) to it.username }
        assertEquals(listOf("@marti_77" to "marti_77"), names("@marti_77"))
        assertEquals(listOf("@Marti_77" to "marti_77"), names("Напиши @Marti_77."))
        assertEquals(listOf("@marti_77" to "marti_77"), names("@marti_77: привет"))
        assertEquals(listOf("@marti_77" to "marti_77", "@papa" to "papa"), names("(@marti_77),@papa!"))
        assertEquals(listOf("@marti" to "marti"), names("@martiпривет"))
        for (text in listOf("mail@site.ru", "почта@marti", "@site.ru", "@marti:chat.example", "@abc", "@7marti", "@@marti", "a.@marti", "_@marti", "-@marti", "/@marti", "@" + "a".repeat(33), "нет")) assertEquals(emptyList(), names(text), text)
        assertEquals(1, names("@" + "a".repeat(32)).size)
    }
}
