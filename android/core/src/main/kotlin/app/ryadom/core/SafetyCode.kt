package app.ryadom.core

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Код, который двое сравнивают при встрече. На iPhone и Android получается один и тот же. */
object SafetyCode {
    /** Пара: имя пользователя Matrix и его главный ключ. Порядок пар не важен. */
    fun make(a: Pair<String, String>, b: Pair<String, String>): List<String> {
        val people = listOf(a, b).map { "${it.first}\n${it.second}" }.sortedWith(::compareBytes)
        val hash = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest("ryadom-safety\n${people[0]}\n${people[1]}".toByteArray()))
        return List(8) { "%05d".format(java.util.Locale.ROOT, hash.getInt().toUInt().toLong() % 100_000) }
    }

    private fun compareBytes(a: String, b: String): Int {
        val x = a.toByteArray()
        val y = b.toByteArray()
        for (i in 0 until minOf(x.size, y.size)) if (x[i] != y[i]) return x[i].toUByte().compareTo(y[i].toUByte())
        return x.size - y.size
    }
}
