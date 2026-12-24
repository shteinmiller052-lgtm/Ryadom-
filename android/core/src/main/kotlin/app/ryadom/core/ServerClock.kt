package app.ryadom.core

import kotlin.math.abs

/**
 * Время по часам нашего сервера. На телефоне бывают сбиты дата или часовой пояс, а вход и сигналы звонков сверяют время:
 * без поправки человек не смог бы ни войти, ни дозвониться. Поправку даёт каждый ответ сервера.
 */
object ServerClock {
    /** Часы телефона. Подменяются в проверках. */
    @Volatile var device: () -> Long = System::currentTimeMillis
    @Volatile private var shift = 0L

    fun now(): Long = device() + shift

    /** Мелкое расхождение не трогаем: в нём и дорога ответа, и округление до секунды. */
    internal fun learn(server: Long) {
        val off = server - device()
        shift = if (abs(off) < 60_000) 0 else off
    }
}
