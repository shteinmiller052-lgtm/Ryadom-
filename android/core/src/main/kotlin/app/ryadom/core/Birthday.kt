package app.ryadom.core

import java.time.LocalDate
import java.time.temporal.ChronoUnit
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

/** День рождения. Год указывать не обязательно. На сервере: «MM-DD» или «YYYY-MM-DD». */
data class Birthday(val day: Int, val month: Int, val year: Int? = null) {
    val text: String get() = (year?.let { "%04d-".format(java.util.Locale.ROOT, it) } ?: "") + "%02d-%02d".format(java.util.Locale.ROOT, month, day)
    val shown: String get() = "$day ${MONTHS[month - 1]}"

    val shownWithYear: String get() = shown + (year?.let { " $it г." } ?: "")

    /** Сколько дней осталось: 0 сегодня, 1 завтра. 29 февраля в обычный год празднуют 1 марта, как и на iPhone. */
    fun daysLeft(today: LocalDate = LocalDate.now()): Int =
        (today.year..today.year + 1).map { y -> LocalDate.of(y, month, 1).plusDays(day - 1L) }.first { it >= today }.let { ChronoUnit.DAYS.between(today, it).toInt() }

    companion object {
        /** «сегодня», «завтра», «через 21 день». */
        fun left(days: Int): String = when {
            days == 0 -> "сегодня"
            days == 1 -> "завтра"
            days % 10 == 1 && days % 100 != 11 -> "через $days день"
            days % 10 in 2..4 && days % 100 !in 12..14 -> "через $days дня"
            else -> "через $days дней"
        }

        val MONTHS = listOf("января", "февраля", "марта", "апреля", "мая", "июня", "июля", "августа", "сентября", "октября", "ноября", "декабря")

        fun of(day: Int, month: Int, year: Int? = null): Birthday? {
            if (month !in 1..12) return null
            val y = year ?: 2000 // без года берём високосный, чтобы подошло 29 февраля
            val leap = y % 4 == 0 && (y % 100 != 0 || y % 400 == 0)
            val last = when (month) { 2 -> if (leap) 29 else 28; 4, 6, 9, 11 -> 30; else -> 31 }
            return if (day in 1..last) Birthday(day, month, year) else null
        }

        fun parse(text: String): Birthday? {
            val n = text.split("-").map { it.toIntOrNull() ?: return null }
            return when (n.size) {
                2 -> of(n[1], n[0])
                3 -> of(n[2], n[1], n[0])
                else -> null
            }
        }
    }
}

/** Пустая строка от сервера означает, что даты нет. */
internal object BirthdaySerializer : KSerializer<Birthday?> {
    override val descriptor = PrimitiveSerialDescriptor("Birthday", PrimitiveKind.STRING)
    override fun deserialize(decoder: Decoder): Birthday? = Birthday.parse(decoder.decodeString())
    override fun serialize(encoder: Encoder, value: Birthday?) = encoder.encodeString(value?.text ?: "")
}
