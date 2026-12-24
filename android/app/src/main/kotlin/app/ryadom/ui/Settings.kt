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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.MainActivity
import app.ryadom.Notices
import app.ryadom.Page
import app.ryadom.Look
import app.ryadom.Services
import app.ryadom.core.FamilyDevice
import app.ryadom.core.Member
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var isLeaving by remember { mutableStateOf(false) }
    var isBlockedOpen by remember { mutableStateOf(false) }
    if (isBlockedOpen) BlockedPeople(model) { isBlockedOpen = false }
    val context = LocalContext.current
    fun open(page: Page) { model.pages.clear(); model.pages += page }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space) {
        item { Header("Настройки", model) }
        model.me?.let { me ->
            item {
                Row(Modifier.fillMaxWidth().clip(CardShape).clickable { open(Page.MyProfile) }.padding(horizontal = 12.dp, vertical = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Avatar(me.displayName, me.userId)
                    Column { Name(me.displayName); Secondary(me.username?.ifEmpty { null }?.let { "@$it" } ?: "Фото и день рождения") }
                }
            }
        }
        item { InfoRow(Glyphs.Bell, "Уведомления") { open(Page.Notifications) } }
        item { InfoRow(Glyphs.Brush, "Оформление", value = model.look.theme.title) { open(Page.Appearance) } }
        item { InfoRow(Glyphs.Device, "Мои устройства") { open(Page.Devices(null)) } }
        item { InfoRow(Glyphs.Key, "Ключ восстановления") { open(Page.Recovery) } }
        if (model.ignored.isNotEmpty()) item { InfoRow(Glyphs.Block, "Заблокированные", value = "${model.ignored.size}") { isBlockedOpen = true } }
        if (model.me?.isAdmin == true && model.me?.hasDirectory == true) item { InfoRow(Glyphs.People, "Все люди", "Доступ и устройства. Видит только администратор") { open(Page.Everyone) } }
        item {
            fun toggle() = activity.unlock { model.lockEnabled = !model.lockEnabled }
            InfoRow(Glyphs.Lock, "Блокировка приложения", "Лицо, отпечаток или код телефона", trailing = {
                Switch(model.lockEnabled, { toggle() }, colors = SwitchDefaults.colors(checkedTrackColor = Accent, uncheckedTrackColor = Theme.colors.field, uncheckedBorderColor = Theme.colors.secondary, uncheckedThumbColor = Theme.colors.secondary))
            }) { toggle() }
        }
        item { HorizontalDivider(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), color = Theme.colors.line) }
        if (model.crashes.hasReport) item { InfoRow(Glyphs.Warning, "Отчёт об ошибке", "Без сообщений и имён") { model.showCrash() } }
        item { InfoRow(Glyphs.Exit, "Выйти на этом телефоне", tint = Danger) { isLeaving = true } }
        item { UpdateCard(model, activity) }
        item { InfoRow(Glyphs.Shield, "О приложении") { open(Page.About) } }
        item {
            InfoRow(Glyphs.Download, "Проверить обновление", "Сейчас установлена версия ${model.updates.build}") {
                model.scope.launch { model.toast(if (!model.updates.check(isAsked = true)) "Не получилось узнать о новой версии" else if (model.updates.available == null) "У вас последняя версия" else "Вышла новая версия") }
            }
        }
    }
    if (isLeaving) Confirm("Выйти?", "Переписка удалится с этого телефона. Чтобы вернуться, понадобятся новое приглашение и ключ восстановления. Фото и файлы, сохранённые только на этом телефоне, вернуть не получится.", "Выйти", { isLeaving = false }) { model.signOut() }
}

@Composable
private fun Page(model: AppModel, title: String, content: LazyListScope.() -> Unit) = PageFrame(model, title) {
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    LazyColumn(Modifier.column().fillMaxHeight(), contentPadding = PaddingValues(16.dp, 16.dp, 16.dp, bottom + 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)
}

/** Выбор одного из нескольких: тема, список звонков. */
@Composable
fun <T> Choice(options: List<Pair<T, String>>, selected: T, modifier: Modifier = Modifier, onSelect: (T) -> Unit) =
    Row(modifier.fillMaxWidth().background(Theme.colors.field, RoundedCornerShape(14.dp)).padding(3.dp)) {
        for ((value, title) in options) {
            val isOn = value == selected
            Box(Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(if (isOn) (if (Theme.colors.isDark) Theme.colors.highlight else Color.White) else Color.Transparent)
                .selectable(isOn, role = Role.RadioButton) { onSelect(value) }.heightIn(min = 44.dp), Alignment.Center) {
                Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = if (isOn) Theme.colors.link else Theme.colors.secondary, maxLines = 1)
            }
        }
    }

// Оформление

@Composable
fun AppearanceScreen(model: AppModel) = Page(model, "Оформление") {
    val look = model.look
    item { SectionTitle("Тема"); Choice(Look.Theme.entries.map { it to it.title }, look.theme) { look.theme = it } }
    item {
        SectionTitle("Размер текста в чате")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("А", fontSize = 14.sp)
            Slider(look.textSize.toFloat(), { look.textSize = it.roundToInt() }, Modifier.weight(1f).semantics { contentDescription = "Размер текста" }, valueRange = 14f..24f, steps = 9,
                colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Theme.colors.highlight, activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent))
            Text("А", fontSize = 24.sp)
        }
    }
    item {
        val now = remember { System.currentTimeMillis() }
        Column(Modifier.fillMaxWidth().clip(PanelShape).chatWall(look.pattern).padding(14.dp), Arrangement.spacedBy(6.dp)) {
            SampleBubble(model, "Так будут выглядеть сообщения", false, now)
            SampleBubble(model, "Отлично, всё видно", true, now)
        }
    }
    item {
        InfoRow(Glyphs.Image, "Рисунок на фоне чата", trailing = {
            Switch(look.pattern, { look.pattern = it }, colors = SwitchDefaults.colors(checkedTrackColor = Accent, uncheckedTrackColor = Theme.colors.field, uncheckedBorderColor = Theme.colors.secondary, uncheckedThumbColor = Theme.colors.secondary))
        }) { look.pattern = !look.pattern }
    }
}

// О приложении

@Composable
fun AboutScreen(model: AppModel) = Page(model, "О приложении") {
    item { Column(Modifier.fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(8.dp)) { Wordmark(28); Secondary("Версия ${model.updates.build}. Чат только для своих: без рекламы и слежки. Сообщения и звонки читают и слышат только их участники.") } }
    item {
        Column(Modifier.fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(10.dp)) {
            Text("Чужая работа, за которую спасибо", fontWeight = FontWeight.SemiBold)
            Secondary("Анимированные эмодзи: Noto Emoji, © Google, лицензия CC BY 4.0 (creativecommons.org/licenses/by/4.0).")
            Secondary("Анимация: Lottie, © Airbnb, лицензия Apache 2.0.")
            Secondary("Шифрование и переписка: Matrix Rust SDK, © The Matrix.org Foundation, лицензия Apache 2.0.")
            Secondary("Звонки: WebRTC, © The WebRTC project authors, лицензия BSD.")
            Secondary("Стекло: Backdrop, © Kyant, лицензия Apache 2.0. Шрифт Inter, © The Inter Project Authors, лицензия SIL OFL 1.1.")
        }
    }
}

// Проверка уведомлений

private fun channelSettings(context: Context, id: String) = Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, id)

class HealthCheck(val title: String, val isOk: Boolean, val detail: String, val fix: Intent? = null)

/** Всё, от чего на Android зависит, зазвонит ли телефон. */
@SuppressLint("BatteryLife") // приложение ставится не из магазина, а звонки без этого разрешения ненадёжны
fun healthChecks(context: Context, model: AppModel): List<HealthCheck> {
    val system = context.getSystemService(NotificationManager::class.java)
    val app = Uri.parse("package:" + context.packageName)
    val appSettings = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
    fun channel(id: String) = channelSettings(context, id)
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
fun NotificationCheck(model: AppModel, activity: MainActivity) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val checks = remember(model.permissionsChanged) { healthChecks(context, model) }
    var server by remember { mutableStateOf<HealthCheck?>(null) }
    var tested by remember { mutableStateOf(false) }
    LaunchedEffect(model.permissionsChanged, model.link) {
        server = try { model.connect().gate.isHealthy(); HealthCheck("Связь с сервером", true, "Есть") } catch (e: CancellationException) { throw e } catch (e: Exception) { HealthCheck("Связь с сервером", false, e.message ?: "Нет") }
    }
    Page(model, "Уведомления") {
        items(checks + listOfNotNull(server)) { check ->
            Column(Modifier.fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(12.dp)) {
                Row(Modifier.semantics(mergeDescendants = true) {}, Arrangement.spacedBy(14.dp)) {
                    Icon(if (check.isOk) Glyphs.Check else Glyphs.Warning, null, tint = if (check.isOk) Accent else Theme.colors.warning)
                    Column { Text(check.title, fontWeight = FontWeight.SemiBold); Secondary(check.detail) }
                }
                val fix = check.fix
                if (!check.isOk && fix != null) BigButton("Исправить") {
                    runCatching { activity.startActivity(fix) }.onFailure { model.alert = "Телефон не открыл эту настройку. Найдите «Рядом» в настройках приложений." }
                }
            }
        }
        if (model.notices.canPost) item {
            // Служба работает и без видимого уведомления, но спрятать его Android разрешает только самому человеку.
            val isHidden = remember(model.permissionsChanged) { model.notices.isLinkHidden }
            Column(Modifier.fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(12.dp)) {
                Text("Постоянное уведомление", fontWeight = FontWeight.SemiBold)
                Secondary(if (isHidden) "Скрыто. Звонки и сообщения приходят как обычно." else "«Готово принимать звонки и сообщения» можно убрать: звонки и сообщения будут приходить как обычно. На следующем экране выключите «Соединение с сервером».")
                BigButton(if (isHidden) "Вернуть уведомление" else "Скрыть уведомление", quiet = true) {
                    runCatching { activity.startActivity(channelSettings(context, Notices.LINK)) }.onFailure { model.alert = "Телефон не открыл эту настройку. Задержите палец на самом уведомлении и откройте его настройки." }
                }
            }
        }
        if (Build.MANUFACTURER.lowercase() in Restless) item {
            Column(Modifier.fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(12.dp)) {
                Text("Автозапуск", fontWeight = FontWeight.SemiBold)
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
fun RecoveryKeyScreen(model: AppModel) {
    val context = LocalContext.current
    var isBusy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.loadRecoveryKey() }
    val value = model.recoveryKey
    Page(model, "Ключ восстановления") {
        item { Text("Он нужен, чтобы открыть старую переписку на новом телефоне. Перепишите его на бумагу и храните дома. Сервер этого ключа не знает, и восстановить его не сможет никто.") }
        if (value != null) {
            item { Text(value, Modifier.fillMaxWidth().card().padding(16.dp), fontFamily = FontFamily.Monospace, fontSize = 18.sp, lineHeight = 28.sp) }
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

// Люди

@Composable
private fun BlockedPeople(model: AppModel, onClose: () -> Unit) = AlertDialog(onClose, { TextButton(onClose) { Text("Закрыть", color = Theme.colors.link) } }, title = { Text("Заблокированные") }, shape = PanelShape,
    text = {
        LazyColumn { items(model.ignored.toList(), { it }) { user ->
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                Name(model.name(user), Modifier.weight(1f))
                TextButton({ model.setBlocked(user, false) }) { Text("Вернуть", color = Theme.colors.link) }
            }
        } }
    })

@Composable
fun EveryoneScreen(model: AppModel) {
    var all by remember { mutableStateOf<List<Member>?>(null) }
    LaunchedEffect(Unit) { model.act { all = it.gate.everyone() } }
    Page(model, "Все люди") {
        if (all == null) item { CircularProgressIndicator() }
        items(all.orEmpty().sortedWith(ByName), { it.userId }) { member ->
            val host = member.invitedBy?.let { id -> all?.firstOrNull { it.userId == id }?.displayName }
            Row(Modifier.fillMaxWidth().clip(CardShape).clickable(enabled = member.userId != model.me?.userId) { model.pages += Page.Devices(member) }.padding(vertical = 4.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Avatar(member.displayName, member.userId, 42.dp)
                Column(Modifier.weight(1f)) {
                    Name(member.displayName)
                    listOfNotNull(member.username?.ifEmpty { null }?.let { "@$it" }, host?.let { "по приглашению: $it" }).joinToString(", ").ifEmpty { null }?.let { Small(it) }
                }
            }
        }
    }
}

// Устройства

@Composable
fun DevicesScreen(model: AppModel, member: Member?) {
    var devices by remember { mutableStateOf<List<FamilyDevice>?>(null) }
    var target by remember { mutableStateOf<FamilyDevice?>(null) }
    var isInviting by remember { mutableStateOf(false) }
    suspend fun load(s: Services) { devices = if (member != null) s.gate.devicesOf(member.userId) else s.gate.devices() }
    LaunchedEffect(Unit) { model.act { load(it) } }
    Page(model, member?.displayName ?: "Мои устройства") {
        if (devices == null) item { CircularProgressIndicator() }
        items(devices.orEmpty(), { it.deviceId }) { device ->
            Column(Modifier.fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(10.dp)) {
                Text(device.displayName ?: "Телефон", fontWeight = FontWeight.SemiBold)
                device.lastSeen?.let { Secondary("Был в сети: ${brief(it)}") }
                if (member == null && device.deviceId == model.me?.deviceId) Secondary("Этот телефон") else BigButton("Отключить", quiet = true) { target = device }
            }
        }
        item { Secondary("Отключённый телефон сразу теряет доступ. Переписка на нём удалится, когда он выйдет в сеть.") }
        if (member == null) {
            if (model.me?.isAdmin == true) item { BigButton("Добавить ещё один телефон") { isInviting = true } }
            else item { Secondary("Чтобы войти ещё с одного телефона, попросите администратора прислать приглашение для него. $OLD_FILES") }
        } else {
            item { BigButton("Пригласить новый телефон") { isInviting = true } }
            item { BigButton(if (model.me?.hasDirectory == true) "Закрыть доступ в «Рядом»" else "Удалить из контактов", danger = true) { model.pages += Page.Remove(member) } }
        }
    }
    if (isInviting) InviteDialog(model, member ?: model.members.firstOrNull { it.userId == model.me?.userId }) { isInviting = false }
    target?.let { device ->
        Confirm("Отключить этот телефон?", device.displayName, "Отключить", { target = null }) {
            model.act { if (member != null) it.gate.revokeDeviceOf(member.userId, device.deviceId) else it.gate.revokeDevice(device.deviceId); load(it) }
        }
    }
}

/** Удаление человека. Тех, кого он пригласил, сервер не трогает: там могут быть родные, поэтому выбирает администратор. */
@Composable
fun RemoveScreen(model: AppModel, member: Member) {
    var all by remember { mutableStateOf<List<Member>?>(null) }
    var gone by remember { mutableStateOf(setOf<String>()) }
    var chosen by remember { mutableStateOf(setOf<String>()) }
    var isBusy by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { model.act { all = it.gate.everyone() } }
    val invited = all?.let { Member.invitedBy(member.userId, it) }?.filter { it.userId != model.me?.userId && it.userId !in gone }
    Page(model, "Удалить: ${member.displayName}") {
        item { Text("${member.displayName} потеряет доступ на всех телефонах. Отменить это нельзя, можно только пригласить заново.") }
        if (invited == null) item { CircularProgressIndicator() }
        if (!invited.isNullOrEmpty()) {
            item { Secondary("Пришли по приглашению. Они останутся, если их не отметить.") }
            items(invited, { it.userId }) { person ->
                val isOn = person.userId in chosen
                val host = person.invitedBy?.takeIf { it != member.userId }?.let { id -> all?.firstOrNull { it.userId == id }?.displayName }
                Row(Modifier.fillMaxWidth().clip(CardShape).toggleable(isOn, enabled = !isBusy, role = Role.Checkbox) { chosen = if (it) chosen + person.userId else chosen - person.userId }.padding(horizontal = 12.dp, vertical = 8.dp),
                    Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                    Avatar(person.displayName, person.userId, 42.dp)
                    Column(Modifier.weight(1f)) { Name(person.displayName); host?.let { Small("по приглашению: $it") } }
                    Mark(isOn)
                }
            }
        }
        item {
            BigButton(if (chosen.isEmpty()) "Удалить" else "Удалить вместе с отмеченными: ${chosen.size}", danger = true, enabled = invited != null && !isBusy) {
                isBusy = true
                model.act { s ->
                    // Сначала приглашённые: если связь оборвётся, сам человек останется в списке и удаление можно повторить.
                    for (person in invited.orEmpty()) if (person.userId in chosen) { s.gate.removeMember(person.userId); gone = gone + person.userId; chosen = chosen - person.userId }
                    s.gate.removeMember(member.userId)
                    model.pages.clear()
                    model.refresh()
                }.invokeOnCompletion { isBusy = false }
            }
        }
    }
}
