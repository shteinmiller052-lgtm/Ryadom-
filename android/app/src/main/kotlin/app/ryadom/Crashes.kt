package app.ryadom

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.system.exitProcess
import kotlinx.coroutines.CoroutineExceptionHandler

/**
 * Помнит, почему приложение закрылось. Отчёт остаётся на телефоне, пока человек сам его не отправит,
 * и состоит из названия ошибки и мест в коде: ни переписки, ни имён, ни адресов в нём нет.
 */
class Crashes(private val context: Context) {
    // Не в кэше: его чистят как раз тогда, когда приложение не открывается.
    private val folder = File(context.noBackupFilesDir, "crashes").apply { mkdirs() }
    private val fatal = File(folder, "fatal.txt")
    private val caught = File(folder, "caught.txt")
    private val starts = File(folder, "starts.txt")
    private val seen = File(folder, "seen.txt")
    private val startedAt = System.currentTimeMillis()
    private val installed = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
    private val updatedAt = installed?.lastUpdateTime ?: 0
    private val version = installed?.let(PackageInfoCompat::getLongVersionCode) ?: 0

    /** Последний сбой, который человек ещё не видел. */
    var pending: String? = null
        private set
    /** Приложение упало несколько раз подряд сразу после запуска: само оно больше ничего не включает. */
    var isLooping = false
        private set

    /** Ошибка в фоновой работе не закрывает приложение, но остаётся в отчёте. */
    val handler = CoroutineExceptionHandler { _, error -> note("фон", error) }

    fun start() {
        val system = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { fatal.writeText("Версия $version, " + stamp(System.currentTimeMillis()) + " поток " + thread.name + ", работало " + (System.currentTimeMillis() - startedAt) / 1000 + " с\n" + describe(error)) }
            if (system != null) system.uncaughtException(thread, error) else exitProcess(2)
        }
        runCatching {
            val exits = exits()
            // Сбой прежней версии после обновления не показывается: он остаётся в настройках, в «Отчёте об ошибке».
            val report = listOfNotNull(fatal.takeIf { it.exists() && it.lastModified() > updatedAt }?.readText(), *exits.map { it.second }.toTypedArray())
            if (report.isNotEmpty()) pending = report.joinToString("\n\n")
            // Короткие запуски, которые закончились сбоем: три подряд за десять минут означают, что само не пройдёт.
            val now = System.currentTimeMillis()
            val recent = if (report.isEmpty()) emptyList() else starts.takeIf { it.exists() }?.readLines().orEmpty().mapNotNull { it.toLongOrNull() }.filter { now - it in 0..600_000 }
            starts.writeText((recent + now).joinToString("\n"))
            isLooping = recent.size >= 2
        }.onFailure { Log.w(AppModel.TAG, "отчёт о сбое", it) }
    }

    /** Приложение проработало достаточно долго: прежние неудачные запуски больше не считаются. */
    fun settled() { starts.delete() }

    @Synchronized
    fun note(place: String, error: Throwable) {
        Log.w(AppModel.TAG, place, error)
        runCatching {
            val old = caught.takeIf { it.exists() }?.readText().orEmpty()
            val text = place + "\n" + describe(error)
            if (text !in old) caught.writeText((stamp(System.currentTimeMillis()) + " " + text + "\n\n" + old).take(12_000))
        }
    }

    val hasReport get() = pending != null || fatal.exists() || caught.exists()

    /** Всё, что стоит отправить разработчику. */
    fun report(): String = buildString {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        @Suppress("DEPRECATION")
        appendLine("«Рядом» ${info.versionCode}, Android ${Build.VERSION.RELEASE} (${Build.VERSION.SDK_INT}), ${AppModel.deviceModel}, ${Build.SUPPORTED_ABIS.firstOrNull()}")
        appendLine("Сборка системы: ${Build.DISPLAY}")
        pending?.let { appendLine(); appendLine(it) } ?: fatal.takeIf { it.exists() }?.let { appendLine(); appendLine(it.readText()) }
        if (caught.exists()) { appendLine(); appendLine("Не закрыли приложение:"); append(caught.readText()) }
    }.take(60_000)

    /** Человек прочитал отчёт и открывает приложение. */
    fun dismiss() {
        pending = null
        isLooping = false
        starts.delete()
        fatal.renameTo(File(folder, "last.txt"))
        if (Build.VERSION.SDK_INT >= 30) runCatching { seen.writeText(System.currentTimeMillis().toString()) }
    }

    /** Что о закрытиях приложения знает сама система. Так видны и сбои внутри библиотек, которые Kotlin поймать не может. */
    private fun exits(): List<Pair<Long, String>> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val since = maxOf(seen.takeIf { it.exists() }?.readText()?.toLongOrNull() ?: 0, updatedAt)
        val list = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(null, 0, 12)
        return list.filter { it.timestamp > since && it.reason in REASONS }.take(4).map { exit ->
            val name = REASONS.getValue(exit.reason)
            val trace = runCatching {
                when (exit.reason) {
                    ApplicationExitInfo.REASON_CRASH_NATIVE -> exit.traceInputStream?.use { Tombstone.read(it.readBytes()) }
                    ApplicationExitInfo.REASON_ANR -> exit.traceInputStream?.use { s -> mainThread(s.reader().readText()) }
                    else -> null
                }
            }.getOrElse { "след не прочитан: " + it.javaClass.name }
            exit.timestamp to listOfNotNull("${stamp(exit.timestamp)} $name, код ${exit.status}, важность ${exit.importance}, память ${exit.rss / 1024} МБ",
                exit.description?.let(::clean), trace).joinToString("\n")
        }
    }

    companion object {
        private val REASONS = if (Build.VERSION.SDK_INT < 30) emptyMap() else mapOf(
            ApplicationExitInfo.REASON_CRASH to "сбой Kotlin", ApplicationExitInfo.REASON_CRASH_NATIVE to "сбой библиотеки", ApplicationExitInfo.REASON_ANR to "приложение не отвечало",
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE to "не запустилось", ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE to "слишком много ресурсов",
        )

        private fun stamp(ms: Long) = SimpleDateFormat("dd.MM HH:mm:ss", Locale.ROOT).format(Date(ms))

        /** Стек без текста ошибок, в который могли попасть чужие слова. */
        fun describe(error: Throwable): String = buildString {
            var next: Throwable? = error
            var depth = 0
            while (next != null && depth < 5) {
                if (depth > 0) append("Причина: ")
                append(next.javaClass.name)
                next.message?.let { append(": ").append(clean(it)) }
                appendLine()
                next.stackTrace.take(if (depth == 0) 45 else 15).forEach { append("  ").append(it).append('\n') }
                next = next.cause?.takeIf { it !== next }
                depth++
            }
        }.trimEnd()

        /** Убирает из сообщения адреса, номера чатов, ключи и любые слова не из кода. */
        fun clean(text: String): String = text.substringBefore("JSON input")
            .replace(Regex("""https?://\S+"""), "<адрес>")
            .replace(Regex("""[@!$#][^\s"',;)]+"""), "<имя>")
            .replace(Regex("""\d{1,3}(\.\d{1,3}){3}(:\d+)?"""), "<ip>")
            .replace(Regex("""[^\x00-\x7F]+"""), "…")
            .replace(Regex("""[A-Za-z0-9+/=_-]{32,}"""), "<ключ>")
            .replace(Regex("""\s+"""), " ").trim().take(300)

        internal fun mainThread(dump: String): String =
            dump.substringAfter("\"main\"", "").lineSequence().drop(1).takeWhile { it.isNotBlank() }.filter { it.trimStart().startsWith("at ") || "native:" in it }.take(40).joinToString("\n") { "  " + it.trim() }
    }
}

/** Из отчёта системы о сбое библиотеки берутся только причина и названия функций. Содержимое памяти, которое там тоже есть, пропускается. */
internal object Tombstone {
    private class Field(val number: Int, val value: Long, val body: ByteBuffer?) {
        val text get() = body?.let { b -> ByteArray(b.remaining()).also { b.duplicate().get(it) }.toString(Charsets.UTF_8) }.orEmpty()
    }

    private fun varint(b: ByteBuffer): Long {
        var result = 0L
        var shift = 0
        while (true) {
            val byte = b.get().toInt()
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte and 0x80 == 0) return result
            shift += 7
        }
    }

    private fun fields(source: ByteBuffer): List<Field> {
        val b = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val out = mutableListOf<Field>()
        while (b.hasRemaining()) {
            val tag = varint(b).toInt()
            out += when (tag and 7) {
                0 -> Field(tag ushr 3, varint(b), null)
                1 -> Field(tag ushr 3, b.getLong(), null)
                2 -> { val size = varint(b).toInt(); val part = b.slice().apply { limit(size) }; b.position(b.position() + size); Field(tag ushr 3, 0, part) }
                5 -> Field(tag ushr 3, b.getInt().toLong(), null)
                else -> return out
            }
        }
        return out
    }

    /** Номера полей: system/core/debuggerd/proto/tombstone.proto. */
    fun read(data: ByteArray): String = buildString {
        val all = fields(ByteBuffer.wrap(data))
        val tid = all.firstOrNull { it.number == 6 }?.value
        all.firstOrNull { it.number == 10 }?.body?.let { signal -> appendLine(fields(signal).filter { it.number == 2 || it.number == 4 }.joinToString(" ") { it.text }) }
        all.firstOrNull { it.number == 14 }?.let { appendLine("Сообщение: " + Crashes.clean(it.text)) }
        all.filter { it.number == 15 }.forEach { cause -> fields(cause.body!!).firstOrNull { it.number == 1 }?.let { appendLine(Crashes.clean(it.text)) } }
        for (entry in all.filter { it.number == 16 }) {
            val pair = fields(entry.body!!)
            if (pair.firstOrNull { it.number == 1 }?.value != tid) continue
            val thread = fields(pair.first { it.number == 2 }.body!!)
            appendLine("Поток " + thread.firstOrNull { it.number == 2 }?.text)
            thread.filter { it.number == 4 }.take(45).forEach { frame ->
                val f = fields(frame.body!!)
                val pc = f.firstOrNull { it.number == 1 }?.value ?: 0
                appendLine("  " + java.lang.Long.toHexString(pc) + " " + f.firstOrNull { it.number == 6 }?.text.orEmpty().substringAfterLast('/') + " " + f.firstOrNull { it.number == 4 }?.text.orEmpty().take(200))
            }
        }
    }.trimEnd()
}
