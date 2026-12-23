package app.ryadom

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Обновление без магазина. Приложение само узнаёт о новой версии, но скачивает и ставит её только по нажатию.
 * Подменить её нельзя: Android принимает обновление лишь с той же подписью, и до установки это проверяется здесь.
 */
class Updates(private val app: Context, private val scope: CoroutineScope, private val say: (String) -> Unit) {
    @Serializable
    data class Release(val build: Long, val notes: List<String> = emptyList(), /** Имя файла рядом с описанием. */ val apk: String, val sha256: String, val size: Long)

    var available by mutableStateOf<Release?>(null)
        private set
    /** Доля загрузки, пока она идёт. */
    var part by mutableStateOf<Float?>(null)
        private set
    /** Где лежит описание последней версии. */
    var address = "https://github.com/shteinmiller052-lgtm/Ryadom-/releases/download/android/android.json"
    private var nextCheck = 0L
    private var work: Job? = null
    private val folder = File(app.cacheDir, "update")

    val build: Long get() = PackageInfoCompat.getLongVersionCode(app.packageManager.getPackageInfo(app.packageName, 0))

    /** Не чаще раза в час, если человек не попросил сам. Возвращает `false`, если узнать не удалось. */
    suspend fun check(isAsked: Boolean = false): Boolean {
        val now = System.currentTimeMillis()
        if (part != null || !isAsked && now < nextCheck) return true
        nextCheck = now + 3_600_000
        return try {
            val text = withContext(Dispatchers.IO) { open(address).inputStream.use { it.readBytes().decodeToString() } }
            available = JSON.decodeFromString(Release.serializer(), text).takeIf { it.build > build }
            true
        } catch (e: CancellationException) { throw e } catch (e: Exception) {
            Log.w(AppModel.TAG, "обновление", e)
            nextCheck = now + 600_000
            false
        }
    }

    val canInstall get() = app.packageManager.canRequestPackageInstalls()
    fun permission() = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.packageName))

    fun install() {
        val release = available ?: return
        if (work?.isActive == true) return
        part = 0f
        work = scope.launch {
            try {
                val file = withContext(Dispatchers.IO) { download(release).also { verify(it, release) } }
                withContext(Dispatchers.IO) { commit(file) }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                Log.w(AppModel.TAG, "обновление", e)
                say(when (e) {
                    is SecurityException -> "Файл обновления не прошёл проверку, поэтому не установлен."
                    is Refused -> "Новая версия выложена не до конца (ответ ${e.code}). Дело не в вашем телефоне и не в интернете. Попробуйте позже."
                    else -> "Обновление не загрузилось. Проверьте интернет и попробуйте ещё раз."
                })
            } finally { part = null }
        }
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        useCaches = false
        val code = responseCode
        if (code != 200) { disconnect(); throw Refused(code) }
    }

    private fun download(release: Release): File {
        folder.deleteRecursively()
        folder.mkdirs()
        val file = File(folder, "Ryadom.apk")
        val hash = MessageDigest.getInstance("SHA-256")
        open(URL(URL(address), release.apk).toString()).inputStream.use { input ->
            file.outputStream().use { output ->
                val buffer = ByteArray(1 shl 16)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    if (total > release.size) throw SecurityException("лишние данные")
                    hash.update(buffer, 0, n)
                    output.write(buffer, 0, n)
                    val now = total.toFloat() / release.size
                    scope.launch { if (part != null) part = now }
                }
            }
        }
        if (hash.digest().hex() != release.sha256) throw SecurityException("другая контрольная сумма")
        return file
    }

    private fun verify(file: File, release: Release) {
        val new = app.packageManager.getPackageArchiveInfo(file.path, FLAGS) ?: throw SecurityException("не APK")
        val old = app.packageManager.getPackageInfo(app.packageName, FLAGS)
        val version = PackageInfoCompat.getLongVersionCode(new)
        if (new.packageName != app.packageName || version != release.build || version <= build) throw SecurityException("не та версия: ${new.packageName} $version")
        // На Android 9 и 10 подпись файла иногда не читается. Чужую всё равно не примет сама система.
        val signer = signers(new)
        if (signer.isNotEmpty() && signer != signers(old)) throw SecurityException("чужая подпись")
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> = (if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures)
        .orEmpty().map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).hex() }.toSet()

    private fun commit(file: File) {
        val installer = app.packageManager.packageInstaller
        val parameters = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(file.length())
            // Android 12 и новее после первого раза обновляет без лишнего вопроса.
            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(parameters)
        installer.openSession(id).use { session ->
            session.openWrite("Ryadom", 0, file.length()).use { out -> file.inputStream().use { it.copyTo(out) }; session.fsync(out) }
            val answer = Intent(app, UpdateReceiver::class.java)
            session.commit(PendingIntent.getBroadcast(app, id, answer, PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0).intentSender)
        }
    }

    internal fun answered(intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION ->
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)?.let { app.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            PackageInstaller.STATUS_SUCCESS, PackageInstaller.STATUS_FAILURE_ABORTED -> {}
            else -> {
                Log.w(AppModel.TAG, "установка обновления: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                say(if (status == PackageInstaller.STATUS_FAILURE_STORAGE) "Для обновления не хватает места на телефоне." else "Обновление не установилось. Попробуйте ещё раз.")
            }
        }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    private class Refused(val code: Int) : IOException("Ответ $code")

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
        @Suppress("DEPRECATION")
        val FLAGS = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
    }
}

/** Ответ системы на установку. Закрыт для других приложений. */
class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = (context.applicationContext as RyadomApplication).model.updates.answered(intent)
}
