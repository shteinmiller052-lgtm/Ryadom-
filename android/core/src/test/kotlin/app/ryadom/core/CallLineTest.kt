package app.ryadom.core

import app.ryadom.core.CallMachine.Direction
import app.ryadom.core.CallMachine.EndReason
import kotlin.test.Test
import kotlin.test.assertEquals

class CallLineTest {
    /** Подписи звонков в переписке общие с iPhone. */
    @Test fun lines() {
        fun line(direction: Direction, reason: EndReason, duration: Long? = null, video: Boolean = false) = CallHistoryItem("1", "@a:b", direction, 0, duration, reason, video).line
        assertEquals("Исходящий звонок", line(Direction.outgoing, EndReason.remote, 312))
        assertEquals("Входящий видеозвонок", line(Direction.incoming, EndReason.local, 5, video = true))
        assertEquals("Пропущенный звонок", line(Direction.incoming, EndReason.missed))
        assertEquals("Отклонённый видеозвонок", line(Direction.incoming, EndReason.local, video = true))
        assertEquals("Отменённый звонок", line(Direction.outgoing, EndReason.local))
        assertEquals("Звонок без ответа", line(Direction.outgoing, EndReason.missed))
        assertEquals("Видеозвонок без ответа", line(Direction.outgoing, EndReason.declined, video = true))
        assertEquals("Звонок не состоялся", line(Direction.outgoing, EndReason.failed))
        assertEquals("Звонок принят на другом телефоне", line(Direction.incoming, EndReason.elsewhere))
    }
}
