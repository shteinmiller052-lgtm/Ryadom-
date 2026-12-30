package app.ryadom.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import app.ryadom.AppModel
import app.ryadom.MainActivity
import app.ryadom.Page
import app.ryadom.core.Birthday
import app.ryadom.core.Member
import app.ryadom.core.NewInvite
import app.ryadom.core.OpenInvite
import app.ryadom.core.PendingClaim
import app.ryadom.core.Person
import app.ryadom.core.Username
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun ContactsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var isInviting by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val isAdmin = model.me?.isAdmin == true
    val mayInvite = model.me?.mayInvite == true
    val hasDirectory = model.me?.hasDirectory == true
    val people = model.contacts.filter { Username.matches(search, it.displayName, it.username.orEmpty()) }.sortedWith(ByName)
    /** Администратор доступен всем и всегда, поэтому стоит первым, а не по алфавиту. */
    val (admins, others) = people.partition { it.isAdmin }
    // Себя и свои контакты на сервере искать незачем.
    val query = if (hasDirectory) Username.query(search)?.takeUnless { name -> model.members.any { it.username == name } } else null
    val found by foundBy(model, query)
    val letters = others.groupBy { m -> m.displayName.firstOrNull()?.takeIf(Char::isLetter)?.uppercase() ?: "#" }
    val soon = model.contacts.mapNotNull { m -> m.birthday?.let { m to it.daysLeft() } }.filter { it.second <= 30 }.sortedBy { it.second }
    fun open(user: String) { model.pages.clear(); model.pages += Page.Profile(user) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space) {
        item { Header("Контакты", model) { if (mayInvite) IconAction(Glyphs.Plus, "Пригласить") { isInviting = true } } }
        if (model.contacts.isNotEmpty() || hasDirectory) item { SearchField(search, { search = it }, Modifier.padding(horizontal = 8.dp).padding(bottom = 8.dp)) }
        if (search.isBlank()) {
            item { SetupCard(model) }
            items(model.pendingClaims, { it.id }) { ClaimCard(model, it) }
            if (mayInvite) item { InfoRow(Glyphs.Qr, "Пригласить человека", "Личная ссылка или QR-код") { isInviting = true } }
        }
        if (admins.isNotEmpty()) {
            item { SectionTitle("Администратор") }
            items(admins, { it.userId }) { member -> ContactRow(model, member, null, { open(member.userId) }) { activity.call(member) } }
        }
        if (soon.isNotEmpty() && search.isBlank()) {
            item { SectionTitle("Скоро день рождения") }
            items(soon, { "soon " + it.first.userId }) { (member, days) -> ContactRow(model, member, Birthday.left(days), { open(member.userId) }) }
        }
        letters.forEach { (letter, group) ->
            item(letter) { SectionTitle(letter) }
            items(group, { it.userId }) { member -> ContactRow(model, member, null, { open(member.userId) }) { activity.call(member) } }
        }
        if (query != null) {
            item { SectionTitle(if (found?.person == null) "Поиск по короткому имени" else "Найден по короткому имени") }
            item { FoundRow(model, query, found, ::open) }
        } else if (people.isEmpty() && search.isNotBlank()) item { Empty(Glyphs.Search, "Никого не нашли", if (hasDirectory) "Чтобы найти нового человека, введите его короткое имя целиком, например @marti_77." else null) }
        else if (model.contacts.isEmpty() && model.pendingClaims.isEmpty()) item { Empty(Glyphs.People, "Пока здесь только вы", if (hasDirectory) "Пригласите близких или найдите человека по короткому имени." else if (isAdmin) "Пригласите первого человека." else "Администратор скоро пригласит остальных.") }
    }
    if (isInviting) InviteDialog(model, null) { isInviting = false }
    if (isAdmin) LaunchedEffect(Unit) { while (true) { delay(8000); if (model.isOnScreen) model.refresh() } } // новые заявки появляются сами
}

class Found(val person: Person?, val error: String?)

/** Кого сервер нашёл по точному короткому имени. `null`: ещё ищет или искать нечего. */
@Composable
fun foundBy(model: AppModel, query: String?): State<Found?> = produceState(null, query) {
    value = null
    if (query == null) return@produceState
    delay(500) // человек ещё печатает, а частота поиска на сервере ограничена
    value = try { Found(model.find(query), null) } catch (e: CancellationException) { throw e } catch (e: Exception) { Found(null, e.message) }
}

@Composable
fun FoundRow(model: AppModel, query: String, found: Found?, onOpen: (String) -> Unit) {
    val person = found?.person
    if (person != null) Row(verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(CardShape).clickable { onOpen(person.userId) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Avatar(person.displayName, person.userId, 42.dp)
            Column(Modifier.weight(1f)) { Name(person.displayName); Small("@${person.username}") }
        }
        if (!model.isMember(person.userId)) IconAction(Glyphs.PersonAdd, "Добавить в контакты: ${person.displayName}") { model.addContact(person.userId) }
    } else Secondary(if (found == null) "Ищем @$query…" else found.error ?: "Имени @$query ни у кого нет. Проверьте, как оно пишется: поиск находит только точное совпадение.", Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
}

@Composable
fun ContactRow(model: AppModel, member: Member, note: String?, onOpen: () -> Unit, onCall: (() -> Unit)? = null) = Row(verticalAlignment = Alignment.CenterVertically) {
    DisposableEffect(member.userId) { model.watch(member.userId); onDispose { model.unwatch(member.userId) } }
    Row(Modifier.weight(1f).clip(CardShape).clickable(onClick = onOpen).padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        LiveAvatar(model, member.displayName, member.userId, 42.dp)
        Column(Modifier.weight(1f)) {
            Name(member.displayName)
            (member.birthday?.shown ?: member.username?.ifEmpty { null }?.let { "@$it" })?.let { Small(it) }
        }
        if (note != null) Small(note)
    }
    if (onCall != null) IconAction(Glyphs.Phone, "Позвонить: ${member.displayName}", glyph = 22.dp, onClick = onCall)
}

/** Пока телефон может пропустить звонок, об этом надо сказать прямо на главном экране. */
@Composable
fun SetupCard(model: AppModel) {
    val context = LocalContext.current
    val hasProblems = remember(model.permissionsChanged) { healthChecks(context, model).any { !it.isOk && it.fix != null } }
    if (hasProblems) Box(Modifier.padding(horizontal = 8.dp, vertical = 4.dp).card()) {
        InfoRow(Glyphs.Warning, "Телефон может пропустить звонок", "Нажмите, чтобы настроить", tint = Theme.colors.warning) { model.pages.clear(); model.pages += Page.Notifications }
    }
}

const val OLD_FILES = "Старые фото и файлы на новый телефон не попадут, они хранятся на прежнем."

/** Новая версия: что в ней изменилось и одна кнопка. */
@Composable
fun UpdateCard(model: AppModel, activity: MainActivity) {
    val release = model.updates.available ?: return
    val part = model.updates.part
    Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp).fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(10.dp)) {
        Text("Вышла новая версия", fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
        for (note in release.notes.take(6)) Text("• $note")
        if (model.updates.isInstalling) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Accent, trackColor = Theme.colors.line)
            Text("Телефон проверяет файл и сейчас спросит об установке. Это может занять минуту. Если приложение закроется, откройте его снова.")
        } else if (part != null) LinearProgressIndicator({ part }, Modifier.fillMaxWidth(), color = Accent, trackColor = Theme.colors.line)
        BigButton(if (model.updates.isInstalling) "Устанавливаем…" else if (part == null) "Обновить" else "Загружаем…", enabled = part == null && !model.updates.isInstalling) { activity.update() }
        Small("Загрузка ${fileSize(release.size)}. Переписка останется на месте.")
    }
}

@Composable
private fun ClaimCard(model: AppModel, claim: PendingClaim) {
    var isBusy by remember { mutableStateOf(false) }
    fun decide(approve: Boolean) { isBusy = true; model.decide(claim, approve).invokeOnCompletion { isBusy = false } }
    Column(Modifier.padding(horizontal = 8.dp, vertical = 6.dp).fillMaxWidth().card().border(1.5.dp, Accent, CardShape).padding(16.dp), Arrangement.spacedBy(12.dp)) {
        Text(if (claim.newDevice) "${claim.name} входит с нового телефона" else "${claim.name} просит разрешения войти", fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
        claim.note?.ifEmpty { null }?.let { Text("Приглашение для: $it") }
        Text("Позвоните этому человеку. На его экране должны быть те же цифры:")
        Text(claim.pairingCode, Modifier.fillMaxWidth(), style = bigCode())
        Small("${claim.deviceModel}, ${time(claim.createdAt * 1000)}, адрес ${claim.ip}")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            BigButton("Впустить", Modifier.weight(1f), enabled = !isBusy) { decide(true) }
            BigButton("Отклонить", Modifier.weight(1f), quiet = true, enabled = !isBusy) { decide(false) }
        }
    }
}

/** `member` заполнен, если приглашается новый телефон того, кто уже есть в контактах. */
@Composable
fun InviteDialog(model: AppModel, member: Member?, onClose: () -> Unit) {
    var note by remember { mutableStateOf("") }
    val isMe = member != null && member.userId == model.me?.userId
    var invite by remember { mutableStateOf<NewInvite?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // Код показывается один раз, поэтому случайное касание мимо окна его не закрывает.
    Dialog({ if (invite == null) onClose() }, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val isDark = Theme.colors.isDark
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { WindowCompat.getInsetsController(it, view).apply { isAppearanceLightStatusBars = !isDark; isAppearanceLightNavigationBars = !isDark } }
        }
        Backdrop {
            Column(Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp).verticalScroll(rememberScrollState()).systemBarsPadding().imePadding().padding(24.dp), Arrangement.spacedBy(18.dp)) {
                val ready = invite
                Title(if (member == null) "Приглашение" else "Новый телефон")
                if (ready != null) Ready(ready, member != null, isMe, model.me?.canRename == true) else {
                    if (member != null) {
                        Text(if (isMe) "Вы сможете войти ещё с одного телефона. Этот продолжит работать, переписка и звонки будут на обоих. $OLD_FILES"
                            else "${member.displayName} сможет войти с нового телефона. Старый продолжит работать, пока вы его не отключите. $OLD_FILES")
                    } else {
                        Text("Для кого приглашение?", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text(if (model.me?.canRename == true) "Пометка только для вас: вы увидите её в профиле человека. Имя он выберет сам." else "Под этим именем его увидят остальные.")
                        BigField(note, { note = it.take(NAME_LIMIT) }, "Например, сосед Коля", singleLine = true)
                    }
                    error?.let { Problem(it) }
                    if (member == null && model.me?.canInvite == true) OpenInvites(model)
                    BigButton(if (isBusy) "Создаём…" else "Создать приглашение", enabled = !isBusy) {
                        isBusy = true
                        scope.launch {
                            try {
                                val gate = model.connect().gate
                                invite = if (member != null) gate.createDeviceInvite(member.userId) else if (model.me?.canInvite == true) gate.invite(note) else gate.createInvite(note)
                            } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                            isBusy = false
                        }
                    }
                }
                BigButton("Закрыть", quiet = true, onClick = onClose)
            }
        }
    }
}

/** Приглашения, по которым ещё никто не вошёл: лишнее можно отменить. */
@Composable
private fun OpenInvites(model: AppModel) {
    var invites by remember { mutableStateOf(listOf<OpenInvite>()) }
    LaunchedEffect(Unit) { try { invites = model.connect().gate.invites() } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w(AppModel.TAG, "приглашения", e) } }
    if (invites.isEmpty()) return
    Column {
        SectionTitle("Ещё не использованы")
        for (invite in invites) Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Name(invite.displayName.ifEmpty { "Без пометки" })
                Small("Действует до: ${moment(invite.expiresAt * 1000)}")
            }
            IconAction(Glyphs.Trash, "Отменить приглашение: ${invite.displayName}", tint = Danger) { model.act { it.gate.revokeInvite(invite.id); invites = invites - invite } }
        }
    }
}

@Composable
private fun Ready(invite: NewInvite, isDevice: Boolean, isMe: Boolean, isDirect: Boolean) {
    val context = LocalContext.current
    val qr = remember(invite.link) { qr(invite.link) }
    Text("1. Отправьте ссылку", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    Box(Modifier.fillMaxWidth(), Alignment.Center) {
        Image(qr.asImageBitmap(), "QR-код приглашения", Modifier.size(230.dp).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(6.dp), filterQuality = FilterQuality.None)
    }
    BigButton("Отправить ссылку") {
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, invite.link), "Кому отправить"))
    }
    Text("2. Код назовите голосом", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    Text(invite.code, Modifier.fillMaxWidth(), style = bigCode())
    Secondary("Не пишите код рядом со ссылкой: по отдельности они бесполезны для посторонних. Приглашение сработает один раз и действует 48 часов. " +
        // Прежний сервер и о новом человеке спрашивает администратора.
        if (isDirect && !isDevice) "Как только человек введёт код, он сразу войдёт." else "Потом вы увидите заявку и решите, впустить ли человека.")
    if (isDevice) {
        Text("3. Ключ восстановления", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        Text("Новый телефон спросит его, чтобы открыть старую переписку. Ключ показан на ${if (isMe) "этом" else "прежнем"} телефоне: Настройки, «Ключ восстановления».")
    }
}

private fun qr(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
    val pixels = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
}
