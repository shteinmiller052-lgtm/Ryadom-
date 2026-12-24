package app.ryadom.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlinx.serialization.Serializable

/** Когда человек открывал приложение. Сервер рассказывает это только взаимным контактам. */
@Serializable data class LastSeen(val userId: String, val online: Boolean = false, /** Секунды, ноль: ещё ни разу. */ val lastSeen: Long = 0) {
    /** Подпись под именем, общая с iPhone. `null`, если сказать нечего. */
    fun text(now: Instant = Instant.ofEpochMilli(ServerClock.now()), zone: ZoneId = ZoneId.systemDefault(), /** Для узкой шапки чата: «был(а) вчера в 14:20». */ isBrief: Boolean = false): String? {
        if (online) return "онлайн"
        if (lastSeen <= 0) return null
        val was = if (isBrief) "был(а)" else "был(а) в сети"
        val at = Instant.ofEpochSecond(lastSeen)
        val minutes = ChronoUnit.MINUTES.between(at, now)
        if (minutes < 1) return "$was только что"
        if (minutes < 60) return "$was $minutes ${plural(minutes)} назад"
        val then = at.atZone(zone)
        val today = now.atZone(zone).toLocalDate()
        val clock = then.format(DateTimeFormatter.ofPattern("HH:mm"))
        return "$was " + when {
            then.toLocalDate() == today -> "сегодня в $clock"
            then.toLocalDate() == today.minusDays(1) -> "вчера в $clock"
            else -> then.format(DateTimeFormatter.ofPattern(if (then.year == today.year) "d MMMM" else "d MMMM yyyy 'г.'", Locale.forLanguageTag("ru-RU")))
        }
    }

    private fun plural(n: Long) = when { n % 100 in 11..14 -> "минут"; n % 10 == 1L -> "минуту"; n % 10 in 2..4 -> "минуты"; else -> "минут" }
}
