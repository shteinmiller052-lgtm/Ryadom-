package app.ryadom

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Что телефон должен разрешить «Рядом». После входа недостающее спрашивается само, по одному, с объяснением.
 * Отвеченное второй раз само не появляется. Порядок и слова общие с iPhone.
 */
class Permissions(private val context: Context, private val settings: SharedPreferences) {
    enum class Kind(val title: String, val reason: String) {
        Notifications("Уведомления", "Чтобы вы не пропустили сообщение или звонок."),
        Microphone("Микрофон", "Чтобы вас было слышно в звонках и голосовых сообщениях."),
        Camera("Камера", "Чтобы вас видели в видеозвонке и чтобы снимать фото прямо в чате."),
        FullScreen("Звонок на весь экран", "Чтобы звонок был виден, даже когда телефон заблокирован."),
        Background("Работа в фоне", "Чтобы звонки приходили, когда приложение закрыто."),
    }

    private var answered by mutableStateOf(settings.getStringSet("permissions", null).orEmpty().toSet())

    /** Первое, чего не хватает и о чём ещё не спрашивали. */
    fun next(): Kind? = Kind.entries.firstOrNull { it.name !in answered && !isGranted(it) }

    fun answered(kind: Kind) {
        answered = answered + kind.name
        settings.edit().putStringSet("permissions", answered).apply()
    }

    fun isGranted(kind: Kind): Boolean {
        val notifications = context.getSystemService(NotificationManager::class.java)
        return when (kind) {
            Kind.Notifications -> notifications.areNotificationsEnabled() && has(Manifest.permission.POST_NOTIFICATIONS, since = 33)
            Kind.Microphone -> has(Manifest.permission.RECORD_AUDIO)
            Kind.Camera -> has(Manifest.permission.CAMERA) || !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
            Kind.FullScreen -> Build.VERSION.SDK_INT < 34 || notifications.canUseFullScreenIntent()
            Kind.Background -> context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
        }
    }

    private fun has(permission: String, since: Int = 0) = Build.VERSION.SDK_INT < since || context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    /** Разрешение с системным вопросом. `null`: включается только на странице настроек. */
    fun question(kind: Kind): String? = when (kind) {
        Kind.Notifications -> Manifest.permission.POST_NOTIFICATIONS.takeIf { Build.VERSION.SDK_INT >= 33 && !has(it) }
        Kind.Microphone -> Manifest.permission.RECORD_AUDIO
        Kind.Camera -> Manifest.permission.CAMERA
        else -> null
    }

    /** Страница, где это включают руками. Для работы в фоне это сразу системный вопрос «да или нет». */
    @SuppressLint("BatteryLife", "InlinedApi") // приложение ставится не из магазина, а звонки без этого разрешения ненадёжны
    fun page(kind: Kind): Intent = when (kind) {
        Kind.Notifications -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        Kind.Microphone, Kind.Camera -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
        Kind.FullScreen -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app)
        Kind.Background -> Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)
    }
    private val app = Uri.parse("package:" + context.packageName)
}
