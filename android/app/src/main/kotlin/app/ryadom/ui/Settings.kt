package app.ryadom.ui

import android.annotation.SuppressLint
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.MainActivity
import app.ryadom.Notices
import app.ryadom.SettingsPage
import app.ryadom.Services
import app.ryadom.core.FamilyDevice
import app.ryadom.core.Member
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    when (val page = model.settingsPath.lastOrNull()) {
        SettingsPage.Notifications -> NotificationCheck(model, activity, space)
        SettingsPage.Recovery -> RecoveryKey(model, space)
        is SettingsPage.Devices -> key(page) { Devices(model, page.member, space) }
        null -> Overview(model, activity, space)
    }
}

@Composable
private fun Page(space: PaddingValues, content: LazyListScope.() -> Unit) =
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space, verticalArrangement = Arrangement.spacedBy(16.dp), content = content)

private fun LazyListScope.pageTitle(model: AppModel, title: String) = item {
    Row(Modifier.padding(vertical = 8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        RoundButton(Icons.AutoMirrored.Filled.ArrowBack, "Назад", size = 52.dp) { model.settingsPath.removeLastOrNull() }
        Title(title, Modifier.weight(1f))
    }
}

@Composable
private fun Line(title: String, color: androidx.compose.ui.graphics.Color = Theme.colors.text, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 60.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 19.sp, color = color)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Theme.colors.secondary)
    }

@Composable
private fun Overview(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var isLeaving by remember { mutableStateOf(false) }
    Page(space) {
        item { Header("Настройки", model) }
        model.me?.let { me ->
            item {
                Row(Modifier.fillMaxWidth().card().padding(18.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
                    Avatar(me.displayName, me.userId, 76.dp)
                    Column {
                        Text(me.displayName, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                        Secondary(if (me.isAdmin) "Администратор" else me.familyName)
                    }
                }
            }
        }
        item {
            Column(Modifier.card()) {
                Line("Проверка уведомлений") { model.settingsPath += SettingsPage.Notifications }
                Line("Мои устройства") { model.settingsPath += SettingsPage.Devices(null) }
                Line("Ключ восстановления") { model.settingsPath += SettingsPage.Recovery }
                Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Блокировка приложения", fontSize = 19.sp)
                        Secondary("Лицо, отпечаток или код телефона")
                    }
                    Switch(model.lockEnabled, { on -> activity.unlock { model.lockEnabled = on } })
                }
            }
        }
        if (model.me?.isAdmin == true && model.contacts.isNotEmpty()) {
            item { Text("Участники", fontWeight = FontWeight.Bold, fontSize = 21.sp) }
            item { Column(Modifier.card()) { for (m in model.contacts) Line(m.displayName) { model.settingsPath += SettingsPage.Devices(m) } } }
        }
        item { BigButton("Выйти на этом телефоне", quiet = true) { isLeaving = true } }
        item {
            val context = LocalContext.current
            Secondary("Рядом " + context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else 0})" })
        }
    }
    if (isLeaving) Confirm("Выйти?", "Переписка удалится с этого телефона. Чтобы вернуться, понадобятся новое приглашение и ключ восстановления.", "Выйти", { isLeaving = false }) { model.signOut() }
}

// Проверка уведомлений

class HealthCheck(val title: String, val isOk: Boolean, val detail: String, val fix: Intent? = null)

/** Всё, от чего на Android зависит, зазвонит ли телефон. */
@SuppressLint("BatteryLife") // приложение ставится не из магазина, а звонки без этого разрешения ненадёжны
fun healthChecks(context: Context, model: AppModel): List<HealthCheck> {
    val system = context.getSystemService(NotificationManager::class.java)
    val app = Uri.parse("package:" + context.packageName)
    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
    fun channel(id: String) = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, id)
    fun loud(id: String) = system.getNotificationChannel(id)?.let { it.importance >= NotificationManager.IMPORTANCE_DEFAULT && it.sound != null } ?: false
    val notify = model.notices.canPost
    val battery = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    return listOfNotNull(
        HealthCheck("Уведомления", notify, if (notify) "Разрешены" else "Выключены: ни звонков, ни сообщений не будет видно",
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)),
        HealthCheck("Микрофон", model.calls.hasMicrophone, if (model.calls.hasMicrophone) "Разрешён" else "Выключен: вас не услышат", appSettings),
        HealthCheck("Работа в фоне", battery, if (battery) "Без ограничений" else "Ограничена: телефон может уснуть и пропустить звонок", Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)),
        if (Build.VERSION.SDK_INT >= 34) system.canUseFullScreenIntent().let {
            HealthCheck("Звонок на весь экран", it, if (it) "Разрешён" else "Выключен: на заблокированном экране будет только полоска", Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app))
        } else null,
        loud(Notices.CALLS).let { HealthCheck("Звук звонка", it, if (it) "Включён" else "Выключен для звонков", channel(Notices.CALLS)) },
        loud(Notices.MESSAGES).let { HealthCheck("Звук сообщений", it, if (it) "Включён" else "Выключен для сообщений", channel(Notices.MESSAGES)) },
    )
}

private val Restless = listOf("xiaomi", "redmi", "poco", "huawei", "honor", "oppo", "realme", "vivo", "oneplus", "tecno", "infinix", "meizu")

@Composable
private fun NotificationCheck(model: AppModel, activity: MainActivity, space: PaddingValues) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val checks = remember(model.permissionsChanged) { healthChecks(context, model) }
    var server by remember { mutableStateOf<HealthCheck?>(null) }
    var tested by remember { mutableStateOf(false) }
    LaunchedEffect(model.permissionsChanged, model.link) {
        server = try { model.connect().gate.isHealthy(); HealthCheck("Связь с сервером", true, "Есть") } catch (e: CancellationException) { throw e } catch (e: Exception) { HealthCheck("Связь с сервером", false, e.message ?: "Нет") }
    }
    Page(space) {
        pageTitle(model, "Проверка уведомлений")
        items(checks + listOfNotNull(server)) { check ->
            Column(Modifier.fillMaxWidth().card().padding(18.dp), Arrangement.spacedBy(12.dp)) {
                Row(Modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(14.dp)) {
                    Icon(if (check.isOk) Icons.Filled.CheckCircle else Icons.Filled.Warning, null, tint = if (check.isOk) Theme.colors.accent else Theme.colors.warning)
                    Column { Text(check.title, fontWeight = FontWeight.Bold); Secondary(check.detail) }
                }
                val fix = check.fix
                if (!check.isOk && fix != null) BigButton("Исправить") {
                    runCatching { activity.startActivity(fix) }.onFailure { model.alert = "Телефон не открыл эту настройку. Найдите «Рядом» в настройках приложений." }
                }
            }
        }
        if (Build.MANUFACTURER.lowercase() in Restless) item {
            Column(Modifier.fillMaxWidth().card().padding(18.dp), Arrangement.spacedBy(12.dp)) {
                Text("Автозапуск", fontWeight = FontWeight.Bold)
                Secondary("Телефоны ${Build.MANUFACTURER} сами закрывают приложения. Откройте сведения о приложении и включите «Автозапуск», а в разделе батареи выберите «Нет ограничений». Проверить это за вас приложение не может.")
                BigButton("Сведения о приложении", quiet = true) { activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))) }
            }
        }
        item {
            BigButton("Прислать пробное уведомление через 5 секунд", quiet = true) { tested = true; scope.launch { delay(5000); model.notices.test() } }
            if (tested) Secondary("Можно заблокировать телефон и проверить звук. Так проверяется сам телефон; связь с сервером показана выше.", Modifier.padding(top = 10.dp))
        }
    }
}

// Ключ восстановления

@Composable
private fun RecoveryKey(model: AppModel, space: PaddingValues) {
    val context = LocalContext.current
    var isBusy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.loadRecoveryKey() }
    val value = model.recoveryKey
    Page(space) {
        pageTitle(model, "Ключ восстановления")
        item { Text("Он нужен, чтобы открыть старую переписку на новом телефоне. Перепишите его на бумагу и храните дома. Сервер этого ключа не знает, и восстановить его не сможет никто.") }
        if (value != null) {
            item { Text(value, Modifier.fillMaxWidth().card().padding(18.dp), fontFamily = FontFamily.Monospace, fontSize = 20.sp, lineHeight = 30.sp) }
            item {
                BigButton("Скопировать", quiet = true) {
                    val clip = ClipData.newPlainText("Рядом", value)
                    clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) } // система не покажет ключ на экране
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                }
            }
        } else item {
            BigButton(if (isBusy) "Создаём…" else "Создать ключ", enabled = !isBusy) { isBusy = true; model.act { model.makeRecoveryKey() }.invokeOnCompletion { isBusy = false } }
        }
    }
}

// Устройства

@Composable
private fun Devices(model: AppModel, member: Member?, space: PaddingValues) {
    var devices by remember { mutableStateOf<List<FamilyDevice>?>(null) }
    var target by remember { mutableStateOf<FamilyDevice?>(null) }
    var isRemoving by remember { mutableStateOf(false) }
    var isInviting by remember { mutableStateOf(false) }
    suspend fun load(s: Services) { devices = if (member != null) s.gate.devicesOf(member.userId) else s.gate.devices() }
    LaunchedEffect(Unit) { model.act { load(it) } }
    Page(space) {
        pageTitle(model, member?.displayName ?: "Мои устройства")
        if (devices == null) item { CircularProgressIndicator() }
        items(devices.orEmpty(), { it.deviceId }) { device ->
            Column(Modifier.fillMaxWidth().card().padding(18.dp), Arrangement.spacedBy(10.dp)) {
                Text(device.displayName ?: "Телефон", fontWeight = FontWeight.Bold)
                device.lastSeen?.let { Secondary("Был в сети ${day(it)}, ${time(it)}") }
                if (member == null && device.deviceId == model.me?.deviceId) Secondary("Этот телефон") else BigButton("Отключить", quiet = true) { target = device }
            }
        }
        item { Secondary("Отключённый телефон сразу теряет доступ. Переписка на нём удалится, когда он выйдет в сеть.") }
        if (member != null) {
            item { BigButton("Пригласить новый телефон") { isInviting = true } }
            item { BigButton("Удалить из контактов", danger = true) { isRemoving = true } }
        }
    }
    if (isInviting) InviteDialog(model, member) { isInviting = false }
    target?.let { device ->
        Confirm("Отключить этот телефон?", device.displayName, "Отключить", { target = null }) {
            model.act { if (member != null) it.gate.revokeDeviceOf(member.userId, device.deviceId) else it.gate.revokeDevice(device.deviceId); load(it) }
        }
    }
    if (isRemoving && member != null) Confirm("Удалить ${member.displayName}?", "Человек потеряет доступ на всех телефонах. Отменить это нельзя, можно только пригласить заново.", "Удалить из контактов", { isRemoving = false }) {
        model.act { it.gate.removeMember(member.userId); model.settingsPath.clear(); model.refresh() }
    }
}
