package app.ryadom.e2e

import app.ryadom.core.*
import app.ryadom.matrix.*
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Посредник, у которого первые соединения замирают без разрыва: так ведёт себя сеть под VPN. */
private class Freezer(private val host: String, private val port: Int) {
    private val server = ServerSocket(0)
    val address get() = server.localPort
    val frozen = AtomicInteger()

    init {
        thread(isDaemon = true) {
            while (true) {
                val near = server.accept()
                if (frozen.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) continue
                val far = Socket(host, port)
                pump(near, far); pump(far, near)
            }
        }
    }

    private fun pump(from: Socket, to: Socket) = thread(isDaemon = true) { try { from.getInputStream().copyTo(to.getOutputStream()) } catch (_: Exception) {} finally { runCatching { to.close() } } }
}

/** Запуск приложения при хорошей связи и тогда, когда первое соединение замерло. */
suspend fun start(args: Array<String>) {
    val invite = InviteLink.parse(args[0])!!
    val open = GateClient(invite.server)
    val one = Phone("Миша " + java.util.UUID.randomUUID().toString().take(6), File(args[2]))
    one.signIn(open.claim(invite, args[1], one.key, "iPhone", one.name, Birthday(8, 3)), invite.server)
    one.matrix.start()
    one.matrix.link.first { it == LinkState.Online }
    val real = URI(invite.server)
    val port = if (real.port > 0) real.port else if (real.scheme == "https") 443 else 80
    val proxy = Freezer(real.host, port)
    suspend fun launchTime(frozen: Int): Long {
        one.matrix.close()
        one.stored = one.stored!!.copy(server = "${real.scheme}://${real.host}:${proxy.address}")
        proxy.frozen.set(frozen)
        val from = System.nanoTime()
        one.matrix = MatrixSession.restore(one.stored!!, one.root, one)
        withTimeout(200_000) { one.matrix.start(); one.matrix.link.first { it == LinkState.Online } }
        return ((System.nanoTime() - from) / 1_000_000).also { println("  замерших соединений $frozen: на связи через $it мс") }
    }
    println("— Запуск")
    check("обычный запуск быстрый", launchTime(0) < 3000)
    // Какое из первых соединений замрёт, заранее не известно: синхронизации, ключей или список заблокированных.
    for (count in 1..5) check("замершие соединения запуск не держат: $count", launchTime(count) < 15_000)
    check("повторный запуск снова быстрый", launchTime(0) < 3000)
}
