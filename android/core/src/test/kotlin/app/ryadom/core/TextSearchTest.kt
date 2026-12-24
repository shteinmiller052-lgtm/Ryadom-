package app.ryadom.core

import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TextSearchTest {
    private fun hits(query: String, text: String) = TextSearch.of(query)!!.find(text)?.map { text.substring(it) }

    @Test fun matches() {
        assertEquals(listOf("билет"), hits("билет", "Купил билеты до Казани"))
        assertEquals(listOf("БИЛЕТ", "Каз"), hits("каз билет", "БИЛЕТЫ до Казани"))
        assertNull(hits("билет самара", "Купил билеты до Казани"))
        assertEquals(listOf("Ёлк"), hits("елк", "Ёлка"))
        assertEquals(listOf("елк"), hits("ёлк", "Белка"))
        assertEquals(listOf("на", "на"), hits("на", "на дачу на неделю"))
        assertNull(TextSearch.of(" а "))
        assertNull(TextSearch.of(""))
        assertNotNull(TextSearch.of("да"))
    }

    @Test fun excerpts() {
        val text = "Вчера долго искали в интернете, где дешевле, и всё-таки купили билеты\nна поезд"
        val (line, found) = TextSearch.excerpt(text, TextSearch.of("билет")!!.find(text)!!)
        assertEquals("…дешевле, и всё-таки купили билеты на поезд".substringAfter("…").takeLast(15), line.takeLast(15))
        assertEquals('…', line.first())
        assertEquals(listOf("билет"), found.map { line.substring(it) })
        assertEquals("Купил билеты", TextSearch.excerpt("Купил билеты", listOf(6..10)).first)
        val solid = "а".repeat(60) + "билет"
        assertEquals("…билет", TextSearch.excerpt(solid, TextSearch.of("билет")!!.find(solid)!!).first)
    }

    @Test fun lastSeen() {
        val zone = ZoneId.of("Europe/Moscow")
        val now = Instant.parse("2026-12-24T17:30:00Z") // 20:30 в Москве
        fun text(at: String) = LastSeen("@a:b", lastSeen = Instant.parse(at).epochSecond).text(now, zone)
        assertEquals("онлайн", LastSeen("@a:b", online = true, lastSeen = 5).text(now, zone))
        assertNull(LastSeen("@a:b").text(now, zone))
        assertEquals("был(а) в сети только что", text("2026-12-24T17:29:30Z"))
        assertEquals("был(а) вчера в 23:59", LastSeen("@a:b", lastSeen = Instant.parse("2026-12-23T20:59:00Z").epochSecond).text(now, zone, isBrief = true))
        assertEquals("был(а) в сети только что", text("2026-12-24T17:30:20Z"))
        assertEquals("был(а) в сети 1 минуту назад", text("2026-12-24T17:29:00Z"))
        assertEquals("был(а) в сети 12 минут назад", text("2026-12-24T17:18:00Z"))
        assertEquals("был(а) в сети 23 минуты назад", text("2026-12-24T17:07:00Z"))
        assertEquals("был(а) в сети сегодня в 14:20", text("2026-12-24T11:20:00Z"))
        assertEquals("был(а) в сети вчера в 23:59", text("2026-12-23T20:59:00Z"))
        assertEquals("был(а) в сети 21 декабря", text("2026-12-21T11:20:00Z"))
        assertEquals("был(а) в сети 3 января 2025 г.", text("2025-01-03T11:20:00Z"))
    }
}
