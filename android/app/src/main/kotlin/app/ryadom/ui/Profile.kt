package app.ryadom.ui

import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.ryadom.AppModel
import app.ryadom.MainActivity
import app.ryadom.Page
import app.ryadom.Photos
import app.ryadom.core.Birthday
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun birthdayNote(birthday: Birthday) = birthday.daysLeft().let { if (it == 0) "Сегодня день рождения" else "День рождения " + Birthday.left(it) }

@Composable
private fun ScrollPage(model: AppModel, title: String, content: @Composable ColumnScope.() -> Unit) = PageFrame(model, title) {
    Column(Modifier.column().fillMaxHeight().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp), content = content)
}

/** Профиль контакта. */
@Composable
fun ProfileScreen(model: AppModel, activity: MainActivity, user: String) {
    val member = model.members.firstOrNull { it.userId == user } ?: return LaunchedEffect(Unit) { model.pages.removeLastOrNull() }
    val pick = photoPicker { photo -> model.act { model.photos.choose(photo, user) } }
    val photo = photoOf(user, large = true)
    val isMine = model.photos.hasChosen(user)
    ScrollPage(model, "Контакт") {
        Box(Modifier.fillMaxWidth().height(320.dp).background(remember(user) { personBrush(user) })) {
            if (photo != null) Image(photo.asImageBitmap(), "Фото: ${member.displayName}", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Text(initials(member.displayName), Modifier.align(Alignment.Center), color = Color.White.copy(alpha = .9f), fontSize = 96.sp, lineHeight = 110.sp, fontWeight = FontWeight.SemiBold)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.5f to Color.Transparent, 1f to Color.Black.copy(alpha = .6f))))
            Row(Modifier.align(Alignment.BottomStart).padding(start = 18.dp, end = 12.dp, bottom = 14.dp), verticalAlignment = Alignment.Bottom) {
                Column(Modifier.weight(1f)) {
                    Text(member.displayName, Modifier.semantics { heading() }, color = Color.White, fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold)
                    if (member.isAdmin) Text("Администратор", color = Color.White, fontSize = 15.sp)
                }
                IconAction(Glyphs.Camera, if (photo == null) "Выбрать фото" else "Заменить фото", shape = RoundedCornerShape(14.dp), fill = Color.Black.copy(alpha = .5f), tint = Color.White, onClick = pick)
            }
        }
        Row(Modifier.padding(16.dp, 14.dp), Arrangement.spacedBy(8.dp)) {
            Action("Написать", Glyphs.Chat, Modifier.weight(1f)) { model.openChat(member) }
            Action("Звонок", Glyphs.Phone, Modifier.weight(1f)) { activity.call(member) }
            Action("Видео", Glyphs.Video, Modifier.weight(1f)) { activity.call(member, video = true) }
        }
        Column(Modifier.padding(horizontal = 8.dp)) {
            member.birthday?.let { InfoRow(Glyphs.Gift, it.shownWithYear, birthdayNote(it)) }
            InfoRow(Glyphs.Shield, "Сквозное шифрование", "Сравните код безопасности при встрече") { model.pages += Page.Safety(user) }
            member.note?.ifEmpty { null }?.let { InfoRow(Glyphs.People, "Приглашение для: $it", "Видите только вы") }
            if (model.me?.isAdmin == true) InfoRow(Glyphs.Device, "Устройства и доступ") { model.pages += Page.Devices(member) }
            InfoRow(Glyphs.Camera, if (photo == null) "Поставить фото" else "Поставить другое фото", if (isMine) "Это фото выбрали вы, его видите только вы." else "Новое фото будете видеть только вы.", onClick = pick)
            if (isMine) InfoRow(Glyphs.Trash, "Убрать моё фото", tint = Danger) { model.act { model.photos.choose(null, user) } }
        }
    }
}

@Composable
private fun Action(title: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) =
    Column(modifier.card().clickable(role = Role.Button, onClick = onClick).heightIn(min = 64.dp).padding(8.dp), Arrangement.spacedBy(4.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
        Icon(icon, null, Modifier.size(24.dp), tint = Theme.colors.link)
        Text(title, color = Theme.colors.link, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    }

/** Код, который двое сравнивают вслух или глядя на оба экрана. */
@Composable
fun SafetyScreen(model: AppModel, user: String) {
    var code by remember { mutableStateOf<List<String>?>(null) }
    var note by remember { mutableStateOf<String?>(null) }
    var isChanged by remember { mutableStateOf(false) }
    LaunchedEffect(user) {
        try {
            val matrix = model.connect().matrix
            code = matrix.safetyCode(user)
            if (code == null) note = "Кода пока нет: ${model.name(user)} ещё не завершает настройку на своём телефоне."
            isChanged = matrix.hasChangedIdentity(user)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { note = "Код не загрузился. Проверьте интернет и откройте экран ещё раз." }
    }
    ScrollPage(model, "Код безопасности") {
        Column(Modifier.padding(20.dp), Arrangement.spacedBy(20.dp)) {
            Text("Откройте этот экран на двух телефонах. Если числа совпали, переписку и звонки читаете и слышите только вы двое.")
            val ready = code
            if (ready != null) Column(Modifier.fillMaxWidth().card().padding(horizontal = 10.dp, vertical = 22.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(14.dp)) {
                for (line in ready.chunked(4)) Row { for (part in line) Text(part, Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 1, softWrap = false) }
            } else note?.let { Secondary(it) } ?: CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            if (isChanged) Problem("Ключ этого человека изменился. Так бывает после нового входа, но лучше позвонить и проверить.")
            Secondary("Если числа разные, не пишите ничего важного и скажите администратору.")
        }
    }
}

/** Своя страница: фото, которое видят все. */
@Composable
fun MyProfileScreen(model: AppModel) {
    val me = model.me ?: return
    var isBusy by remember { mutableStateOf(false) }
    fun save(photo: Bitmap?) { isBusy = true; model.act { model.photos.setMine(photo, me.userId) }.invokeOnCompletion { isBusy = false } }
    val pick = photoPicker(::save)
    val hasPhoto = photoOf(me.userId) != null
    var isRenaming by remember { mutableStateOf(false) }
    if (isRenaming) Rename(model, me.displayName) { isRenaming = false }
    ScrollPage(model, "Мой профиль") {
        Column(Modifier.fillMaxWidth().padding(vertical = 22.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            Box(contentAlignment = Alignment.Center) {
                Avatar(me.displayName, me.userId, 120.dp)
                if (isBusy) CircularProgressIndicator(color = Color.White)
            }
            Title(me.displayName)
            Secondary(if (me.isAdmin) "Администратор" else me.familyName)
        }
        Column(Modifier.padding(horizontal = 8.dp)) {
            if (me.canRename) InfoRow(Glyphs.Edit, "Изменить имя", "Его видят все контакты") { isRenaming = true }
            InfoRow(Glyphs.Camera, if (hasPhoto) "Заменить фото" else "Выбрать фото", "Его увидят все контакты") { if (!isBusy) pick() }
            if (hasPhoto) InfoRow(Glyphs.Trash, "Убрать фото", tint = Danger) { if (!isBusy) save(null) }
            model.members.firstOrNull { it.userId == me.userId }?.birthday?.let { InfoRow(Glyphs.Gift, it.shownWithYear, birthdayNote(it)) }
        }
        Small("Сообщения и звонки зашифрованы так, что сервер их не видит. Фото профиля хранится на вашем сервере открыто, иначе новые контакты его бы не увидели.", Modifier.padding(20.dp))
    }
}

@Composable
private fun Rename(model: AppModel, current: String, onClose: () -> Unit) {
    var name by remember { mutableStateOf(current) }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    AlertDialog({ if (!isBusy) onClose() }, title = { Text("Как вас называть?") }, shape = PanelShape,
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                BigField(name, { name = it.take(NAME_LIMIT); error = null }, "Имя или прозвище", keyboard = KeyboardOptions(KeyboardCapitalization.Words), singleLine = true)
                error?.let { Problem(it) }
            }
        },
        confirmButton = {
            TextButton({
                isBusy = true
                model.scope.launch {
                    try { model.rename(name); onClose() } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                    isBusy = false
                }
            }, enabled = name.isNotBlank() && !isBusy) { Text(if (isBusy) "Сохраняем…" else "Сохранить", color = Theme.colors.link) }
        },
        dismissButton = { TextButton(onClose, enabled = !isBusy) { Text("Отмена", color = Theme.colors.link) } })
}

// Выбор и кадрирование

/** Системный выбор фото, затем кадрирование. Доступа ко всем снимкам приложение не получает. */
@Composable
private fun photoPicker(onDone: (Bitmap) -> Unit): () -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<Bitmap?>(null) }
    var isBroken by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null) scope.launch {
            picked = withContext(Dispatchers.IO) { runCatching { Photos.decode(checkNotNull(context.contentResolver.openInputStream(uri)).use { it.readBytes() }, 2048) }.getOrNull() }
            isBroken = picked == null
        }
    }
    picked?.let { image -> Crop(image, { picked = null }) { picked = null; onDone(it) } }
    if (isBroken) Notice("Не получилось открыть фото. Выберите другое.") { isBroken = false }
    return { launcher.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }
}

@Composable
private fun Crop(image: Bitmap, onClose: () -> Unit, onDone: (Bitmap) -> Unit) {
    val side = with(LocalDensity.current) { 280.dp.toPx() }
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    fun factor() = side / minOf(image.width, image.height) * zoom
    /** Картинка всегда закрывает круг целиком. */
    fun move(to: Offset) {
        val x = (image.width * factor() - side) / 2
        val y = (image.height * factor() - side) / 2
        shift = Offset(to.x.coerceIn(-x, x), to.y.coerceIn(-y, y))
    }
    fun zoomTo(new: Float) { val old = zoom; zoom = new.coerceIn(1f, 4f); move(shift * (zoom / old)) }

    Dialog(onClose, DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        Surface(Modifier.widthIn(max = 420.dp).padding(12.dp), PanelShape, Theme.colors.panel) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.spacedBy(18.dp), Alignment.CenterHorizontally) {
                Title("Фото", Modifier.fillMaxWidth())
                val picture = remember(image) { image.asImageBitmap() }
                androidx.compose.foundation.Canvas(Modifier.size(280.dp).clip(CircleShape).semantics { contentDescription = "Выбранное фото" }
                    .pointerInput(image) { detectTransformGestures { _, pan, by, _ -> if (by != 1f) zoomTo(zoom * by); move(shift + pan) } }) {
                    val k = factor()
                    translate(side / 2 + shift.x - image.width * k / 2, side / 2 + shift.y - image.height * k / 2) { scale(k, Offset.Zero) { drawImage(picture) } }
                }
                Slider(zoom, ::zoomTo, Modifier.semantics { contentDescription = "Масштаб" }, valueRange = 1f..4f, colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Theme.colors.highlight))
                Secondary("Передвиньте фото пальцем")
                BigButton("Готово") { onDone(render(image, shift.x / side, shift.y / side, zoom)) }
                BigButton("Отмена", quiet = true, onClick = onClose)
            }
        }
    }
}

private fun render(image: Bitmap, x: Float, y: Float, zoom: Float): Bitmap {
    val side = Photos.SIDE.toFloat()
    val k = side / minOf(image.width, image.height) * zoom
    return Bitmap.createBitmap(Photos.SIDE, Photos.SIDE, Bitmap.Config.ARGB_8888).also { result ->
        android.graphics.Canvas(result).apply {
            drawColor(android.graphics.Color.WHITE) // у прозрачных картинок
            translate(side / 2 + x * side - image.width * k / 2, side / 2 + y * side - image.height * k / 2)
            scale(k, k)
            drawBitmap(image, 0f, 0f, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        }
    }
}
