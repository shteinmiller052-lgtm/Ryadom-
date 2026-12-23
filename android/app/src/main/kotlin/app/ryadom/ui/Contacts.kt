package app.ryadom.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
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
import app.ryadom.SettingsPage
import app.ryadom.core.Member
import app.ryadom.core.NewInvite
import app.ryadom.core.PendingClaim
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Главный экран для старших: крупный портрет, имя и две большие кнопки. */
@Composable
fun ContactsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var isInviting by remember { mutableStateOf(false) }
    val isAdmin = model.me?.isAdmin == true
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space, verticalArrangement = Arrangement.spacedBy(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        item { Header(model.me?.familyName ?: "Семья", model) }
        item { SetupCard(model) }
        items(model.pendingClaims, { it.id }) { ClaimCard(model, it) }
        items(model.contacts, { it.userId }) { MemberCard(model, activity, it) }
        if (model.contacts.isEmpty() && model.pendingClaims.isEmpty()) item {
            Text(if (isAdmin) "Пока здесь только вы. Пригласите первого человека." else "Пока здесь только вы. Администратор скоро пригласит остальных.", Modifier.padding(vertical = 24.dp))
        }
        if (isAdmin) item { BigButton("Пригласить человека", Modifier.widthIn(max = 560.dp)) { isInviting = true } }
    }
    if (isInviting) InviteDialog(model, null) { isInviting = false }
    if (isAdmin) LaunchedEffect(Unit) { while (true) { delay(8000); if (model.isOnScreen) model.refresh() } } // новые заявки появляются сами
}

/** Пока телефон может пропустить звонок, об этом надо сказать прямо на главном экране. */
@Composable
private fun SetupCard(model: AppModel) {
    val context = LocalContext.current
    val problems = remember(model.permissionsChanged) { healthChecks(context, model).filter { !it.isOk && it.fix != null } }
    if (problems.isEmpty()) return
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().card().padding(18.dp), Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Filled.Notifications, null, tint = Theme.colors.warning)
            Text("Телефон может пропустить звонок", fontWeight = FontWeight.Bold, fontSize = 20.sp)
        }
        Secondary("Осталось настроить: " + problems.joinToString(", ") { it.title.replaceFirstChar(Char::lowercase) } + ".")
        BigButton("Настроить", quiet = true) { model.settingsPath.clear(); model.settingsPath += SettingsPage.Notifications; model.tab = AppModel.Tab.Settings }
    }
}

@Composable
private fun MemberCard(model: AppModel, activity: MainActivity, member: Member) {
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().card().padding(18.dp), Arrangement.spacedBy(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
            Avatar(member.displayName, member.userId, 92.dp)
            Column {
                Text(member.displayName, fontSize = 27.sp, lineHeight = 32.sp, fontWeight = FontWeight.SemiBold, maxLines = 2)
                member.birthday?.let { Secondary("День рождения: ${it.shown}") }
            }
        }
        BigButton("Позвонить", icon = Glyphs.Phone) { activity.call(member) }
        BigButton("Написать", icon = Glyphs.Chat, quiet = true) { model.openChat(member) }
    }
}

@Composable
private fun ClaimCard(model: AppModel, claim: PendingClaim) {
    var isBusy by remember { mutableStateOf(false) }
    fun decide(approve: Boolean) { isBusy = true; model.decide(claim, approve).invokeOnCompletion { isBusy = false } }
    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth().card().border(2.dp, Theme.colors.accent, CardShape).padding(18.dp), Arrangement.spacedBy(14.dp)) {
        Text(if (claim.newDevice) "${claim.displayName} входит с нового телефона" else "${claim.displayName} просит разрешения войти", fontSize = 23.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
        Text("Позвоните этому человеку. На его экране должны быть те же цифры:")
        Text(claim.pairingCode, Modifier.fillMaxWidth(), style = BigCode)
        Secondary("${claim.deviceModel}, ${time(claim.createdAt * 1000)}, адрес ${claim.ip}")
        BigButton("Впустить", enabled = !isBusy) { decide(true) }
        BigButton("Отклонить", quiet = true, enabled = !isBusy) { decide(false) }
    }
}

/** `member` заполнен, если приглашается новый телефон того, кто уже в семье. */
@Composable
fun InviteDialog(model: AppModel, member: Member?, onClose: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var invite by remember { mutableStateOf<NewInvite?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    // Код показывается один раз, поэтому случайное касание мимо окна его не закрывает.
    Dialog({ if (invite == null) onClose() }, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false, decorFitsSystemWindows = false)) {
        val view = LocalView.current
        val isDark = isSystemInDarkTheme()
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { WindowCompat.getInsetsController(it, view).apply { isAppearanceLightStatusBars = !isDark; isAppearanceLightNavigationBars = !isDark } }
        }
        Backdrop {
            Column(Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp).verticalScroll(rememberScrollState()).systemBarsPadding().imePadding().padding(24.dp), Arrangement.spacedBy(18.dp)) {
                val ready = invite
                Title(if (member == null) "Приглашение" else "Новый телефон")
                if (ready != null) Ready(ready) else {
                    if (member != null) {
                        Text("${member.displayName} сможет войти с нового телефона. Старый продолжит работать, пока вы его не отключите.")
                    } else {
                        Text("Каждое приглашение только для одного человека. Как его называть в семье?")
                        BigField(name, { name = it }, "Например, бабушка Нина", singleLine = true)
                    }
                    error?.let { Problem(it) }
                    BigButton(if (isBusy) "Создаём…" else "Создать приглашение", enabled = !isBusy && (member != null || name.isNotBlank())) {
                        isBusy = true
                        scope.launch {
                            try {
                                val gate = model.connect().gate
                                invite = if (member != null) gate.createDeviceInvite(member.userId) else gate.createInvite(name.trim())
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

@Composable
private fun Ready(invite: NewInvite) {
    val context = LocalContext.current
    val qr = remember(invite.link) { qr(invite.link) }
    Text("1. Отправьте ссылку", fontSize = 23.sp, fontWeight = FontWeight.Bold)
    Box(Modifier.fillMaxWidth(), Alignment.Center) {
        Image(qr.asImageBitmap(), "QR-код приглашения", Modifier.size(230.dp).clip(RoundedCornerShape(20.dp)).background(Color.White).padding(6.dp), filterQuality = FilterQuality.None)
    }
    BigButton("Отправить ссылку") {
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, invite.link), "Кому отправить"))
    }
    Text("2. Код назовите голосом", fontSize = 23.sp, fontWeight = FontWeight.Bold)
    Text(invite.code, Modifier.fillMaxWidth(), style = BigCode)
    Secondary("Не пишите код рядом со ссылкой: по отдельности они бесполезны для посторонних. Приглашение сработает один раз и действует 48 часов. Потом вы увидите заявку и решите, впустить ли человека.")
}

private fun qr(text: String): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 0, 0)
    val pixels = IntArray(m.width * m.height) { if (m.get(it % m.width, it / m.width)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
    return Bitmap.createBitmap(pixels, m.width, m.height, Bitmap.Config.ARGB_8888)
}
