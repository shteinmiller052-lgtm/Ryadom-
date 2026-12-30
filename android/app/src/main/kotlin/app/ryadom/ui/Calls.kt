package app.ryadom.ui

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.CallCenter
import app.ryadom.MainActivity
import app.ryadom.Page
import app.ryadom.core.CallHistoryItem
import app.ryadom.core.CallMachine
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

fun duration(seconds: Long) = if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60)

@Composable
fun CallsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var onlyMissed by remember { mutableStateOf(false) }
    val items = model.calls.history.filter { !onlyMissed || it.isMissed }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space) {
        item { Header("Звонки", model) }
        if (model.calls.history.isNotEmpty()) item {
            Row(Modifier.padding(start = 12.dp, bottom = 4.dp).selectableGroup(), Arrangement.spacedBy(8.dp)) {
                Chip("Все", !onlyMissed) { onlyMissed = false }
                Chip("Пропущенные", onlyMissed) { onlyMissed = true }
            }
        }
        items(items, { it.id }) { HistoryRow(model, activity, it) }
        if (items.isEmpty()) item { Empty(Glyphs.Phone, if (onlyMissed) "Пропущенных нет" else "Звонков пока не было", if (onlyMissed) null else "Позвонить можно из вкладки «Контакты» или из чата.") }
    }
}

@Composable
private fun HistoryRow(model: AppModel, activity: MainActivity, item: CallHistoryItem) {
    val member = model.member(item.peer)
    val isStranger = member == null && model.me?.hasDirectory == true // ему нельзя позвонить, пока он не в контактах
    Row(Modifier.fillMaxWidth().clip(CardShape).clickable(member != null || isStranger, if (isStranger) "Открыть профиль" else "Позвонить") { if (member != null) activity.call(member, item.isVideo) else { model.pages.clear(); model.pages += Page.Profile(item.peer) } }.padding(horizontal = 8.dp, vertical = 9.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Avatar(model.name(item.peer), item.peer)
        Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
            Name(model.name(item.peer), color = if (item.isMissed) Danger else Theme.colors.text)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                val isOutgoing = item.direction == CallMachine.Direction.outgoing
                Icon(if (isOutgoing) Glyphs.Outgoing else Glyphs.Incoming, if (isOutgoing) "Исходящий" else "Входящий", Modifier.size(16.dp), tint = Theme.colors.secondary)
                Secondary(item.duration?.let(::duration) ?: if (item.isMissed) "Пропущенный" else item.reason.title)
            }
        }
        Small(brief(item.startedAt))
        Icon(if (isStranger) Glyphs.PersonAdd else if (item.isVideo) Glyphs.Video else Glyphs.Phone, null, Modifier.size(22.dp), tint = Theme.colors.link)
    }
}

/** Небольшая капсула. Касаться можно и чуть мимо: место под пальцем больше, чем рисунок. */
@Composable
fun Chip(title: String, isOn: Boolean, onSelect: () -> Unit) = Box(Modifier.clip(CircleShape).selectable(isOn, role = Role.RadioButton, onClick = onSelect).heightIn(min = 44.dp), Alignment.Center) {
    Box(Modifier.background(if (isOn) Deep else Theme.colors.field, CircleShape).heightIn(min = 30.dp).padding(horizontal = 14.dp), Alignment.Center) {
        Text(title, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, color = if (isOn) Color.White else Theme.colors.text, maxLines = 1)
    }
}

/** Экран звонка всегда тёмный: так спокойнее глазам ночью. */
@Composable
fun CallScreen(call: CallCenter.Call, calls: CallCenter, onShrink: () -> Unit = {}, onCamera: () -> Unit = {}, onAnswer: () -> Unit) = Box(Modifier.fillMaxSize().background(Night)) {
    val glass = rememberLayerBackdrop()
    val pictures = call.pictures
    val peerPicture = pictures?.peer.takeIf { call.isPeerCameraOn && call.connectedAt != null }
    val ownPicture = pictures?.own.takeIf { call.isCameraOn }
    // Пока собеседника не видно, своя картинка занимает весь экран.
    val isOwnLarge = peerPicture == null && ownPicture != null && call.connectedAt == null
    val hasPicture = peerPicture != null || isOwnLarge
    var hidesControls by remember { mutableStateOf(false) }
    val isHidden = hidesControls && peerPicture != null
    val shown by animateFloatAsState(if (isHidden) 0f else 1f, tween(if (LocalStill.current) 0 else 220), label = "кнопки")

    Box(Modifier.fillMaxSize().layerBackdrop(glass).background(Night)) {
        if (!hasPicture) photoOf(call.peer)?.let { photo ->
            // Размытия нет на Android 11 и старше, поэтому там фото просто сильнее затемнено.
            val canBlur = Build.VERSION.SDK_INT >= 31
            Image(photo.asImageBitmap(), null, Modifier.fillMaxSize().blur(40.dp), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (canBlur) .5f else .75f)))
        }
        if (pictures != null) {
            if (peerPicture != null) VideoPicture(peerPicture, pictures.egl, isMirrored = false, Modifier.fillMaxSize().semantics { contentDescription = "Видео собеседника" })
            else if (isOwnLarge) VideoPicture(pictures.own, pictures.egl, call.isFront, Modifier.fillMaxSize().semantics { contentDescription = "Ваша камера" })
        }
    }
    // Подложка держит белый текст читаемым на светлой картинке.
    if (hasPicture) Box(Modifier.fillMaxSize().alpha(shown).background(Brush.verticalGradient(0f to Color.Black.copy(alpha = .55f), .25f to Color.Transparent, .65f to Color.Transparent, 1f to Color.Black.copy(alpha = .6f))))
    if (peerPicture != null) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { hidesControls = !hidesControls } })

    CompositionLocalProvider(LocalGlass provides glass) {
        if (shown > 0f) Column(Modifier.align(Alignment.Center).alpha(shown).widthIn(max = 520.dp).fillMaxHeight().systemBarsPadding().padding(horizontal = 16.dp, vertical = if (hasPicture) 10.dp else 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (!hasPicture) {
                Spacer(Modifier.weight(1f))
                PulsingAvatar(call.name, call.peer, call.phase == CallMachine.Phase.Ringing)
                Spacer(Modifier.height(26.dp))
            }
            Text(call.name, color = Color.White, fontSize = if (hasPicture) 21.sp else 29.sp, lineHeight = if (hasPicture) 27.sp else 36.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(if (hasPicture) 2.dp else 8.dp))
            val since = call.connectedAt
            if (since != null && call.phase == CallMachine.Phase.Active) {
                val now by produceState(System.currentTimeMillis()) { while (true) { delay(500); value = System.currentTimeMillis() } }
                Text(duration((now - since).coerceAtLeast(0) / 1000), color = Color.White, fontSize = if (hasPicture) 16.sp else 18.sp, style = TextStyle(fontFeatureSettings = "tnum"))
            } else Text(call.statusText, color = Color.White, fontSize = if (hasPicture) 16.sp else 18.sp, lineHeight = 24.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(if (hasPicture) 4.dp else 10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Glyphs.Lock, null, Modifier.size(16.dp), tint = Color.White.copy(alpha = .85f))
                Text("Сквозное шифрование", color = Color.White.copy(alpha = .85f), fontSize = 13.sp)
            }
            Spacer(Modifier.weight(1.6f))
            call.hint?.let { Text(it, Modifier.padding(bottom = 16.dp).background(Color.Black.copy(alpha = .5f), CircleShape).padding(horizontal = 16.dp, vertical = 8.dp), color = Color.White, fontSize = 14.sp, lineHeight = 19.sp, textAlign = TextAlign.Center) }
            Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), Arrangement.spacedBy(if (call.isIncomingRinging) 72.dp else 6.dp, Alignment.CenterHorizontally), Alignment.Top) {
                if (call.isIncomingRinging) {
                    Labelled("Отклонить", Glyphs.HangUp, "Отклонить", 76.dp, Danger, onClick = calls::hangUp)
                    Labelled("Ответить", if (call.isVideo) Glyphs.Video else Glyphs.Phone, "Ответить", 76.dp, Color(0xFF2FA84F), onClick = onAnswer)
                } else {
                    Labelled("Микрофон", if (call.isMuted) Glyphs.MicOff else Glyphs.Mic, if (call.isMuted) "Включить микрофон" else "Выключить микрофон", isOn = call.isMuted, onClick = calls::toggleMute)
                    if (call.canVideo || call.isCameraOn) Labelled("Камера", if (call.isCameraOn) Glyphs.Video else Glyphs.VideoOff, if (call.isCameraOn) "Выключить камеру" else "Включить камеру", isOn = call.isCameraOn, onClick = onCamera)
                    Labelled("Громко", Glyphs.Speaker, if (call.isSpeaker) "Выключить громкую связь" else "Громкая связь", isOn = call.isSpeaker, onClick = calls::toggleSpeaker)
                    Labelled("Завершить", Glyphs.HangUp, "Завершить звонок", fill = Danger, onClick = calls::hangUp)
                }
            }
        }
    }
    if (shown > 0f && !call.isIncomingRinging) CompositionLocalProvider(LocalGlass provides glass) {
        GlassAction(Glyphs.Down, "Свернуть", Modifier.align(Alignment.TopStart).alpha(shown).systemBarsPadding().padding(12.dp), tint = Color.Black.copy(alpha = .35f), ink = Color.White, onClick = onShrink)
    }
    if (pictures != null && ownPicture != null && !isOwnLarge) OwnPicture(call, pictures, calls::flipCamera, 96.dp * shown)
    else if (isOwnLarge) GlassAction(Glyphs.Flip, "Переключить камеру", Modifier.align(Alignment.TopEnd).systemBarsPadding().padding(12.dp), tint = Color.Black.copy(alpha = .35f), ink = Color.White, onClick = calls::flipCamera)
}

/** Разговор в маленьком окне. Касания туда не доходят, кнопки рисует сама система. */
@Composable
fun SmallCall(call: CallCenter.Call) = Box(Modifier.fillMaxSize().background(Night), Alignment.Center) {
    val pictures = call.pictures
    val peer = pictures?.peer.takeIf { call.isPeerCameraOn && call.connectedAt != null }
    when {
        peer != null -> VideoPicture(peer, pictures!!.egl, isMirrored = false, Modifier.fillMaxSize(), fills = true)
        pictures != null && call.isCameraOn && call.connectedAt == null -> VideoPicture(pictures.own, pictures.egl, call.isFront, Modifier.fillMaxSize(), fills = true)
        else -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Avatar(call.name, call.peer, 56.dp)
            Text(call.name, Modifier.padding(horizontal = 6.dp), color = Color.White, fontSize = 13.sp, lineHeight = 17.sp, textAlign = TextAlign.Center, maxLines = 2)
        }
    }
    if (call.phase == CallMachine.Phase.Reconnecting) Text("Восстанавливаем связь…", Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = .55f)).padding(4.dp), color = Color.White, fontSize = 11.sp, lineHeight = 14.sp, textAlign = TextAlign.Center)
}

/** Высота полосы без строки состояния. */
private val BAR = 40.dp

/** Пока идёт разговор, над «Рядом» стоит полоса, которая возвращает на экран звонка. */
@Composable
fun UnderCallBar(calls: CallCenter, content: @Composable () -> Unit) {
    val call = calls.current?.takeIf { it.phase !is CallMachine.Phase.Ended }
    Box(Modifier.fillMaxSize()) {
        // Место под строкой состояния содержимое оставляет само, поэтому сдвигается только на саму полосу.
        Box(Modifier.fillMaxSize().padding(top = if (call != null) BAR else 0.dp)) { content() }
        if (call != null) Row(Modifier.fillMaxWidth().background(Color(0xFF1B7F39)).clickable(onClickLabel = "Вернуться к звонку", role = Role.Button, onClick = calls::showScreen).statusBarsPadding().height(BAR).padding(horizontal = 16.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            Icon(if (call.isCameraOn || call.isPeerCameraOn) Glyphs.Video else Glyphs.Phone, null, Modifier.size(20.dp), tint = Color.White)
            Text(if (call.isIncomingRinging) "${call.statusText}: ${call.name}" else "Вернуться к звонку", Modifier.weight(1f), color = Color.White, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val since = call.connectedAt
            if (since != null) {
                val now by produceState(System.currentTimeMillis()) { while (true) { delay(500); value = System.currentTimeMillis() } }
                Text(duration((now - since).coerceAtLeast(0) / 1000), color = Color.White, fontSize = 15.sp, style = TextStyle(fontFeatureSettings = "tnum"))
            }
        }
    }
}

/** Своя картинка в углу. Её можно перетащить, а нажатие переключает камеру. */
@Composable
private fun BoxScope.OwnPicture(call: CallCenter.Call, pictures: CallCenter.Pictures, onFlip: () -> Unit, top: Dp) {
    var shift by remember { mutableStateOf(Offset.Zero) }
    var room by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    Box(Modifier.matchParentSize().systemBarsPadding().padding(12.dp).onSizeChanged { room = it }) {
        val size = with(density) { Size(108.dp.toPx(), 152.dp.toPx()) }
        Box(Modifier.align(Alignment.TopEnd).offset { IntOffset(shift.x.roundToInt(), (top.toPx() + shift.y).roundToInt()) }.size(108.dp, 152.dp).shadow(12.dp, PanelShape).clip(PanelShape).background(Color.Black)
            .pointerInput(room) { detectDragGestures { change, by -> change.consume(); shift = Offset((shift.x + by.x).coerceIn(-(room.width - size.width).coerceAtLeast(0f), 0f), (shift.y + by.y).coerceIn(0f, (room.height - size.height - 96.dp.toPx()).coerceAtLeast(0f))) } }
            .clickable(onClickLabel = "Переключить камеру", role = Role.Button, onClick = onFlip).semantics { contentDescription = "Ваша камера" }) {
            VideoPicture(pictures.own, pictures.egl, call.isFront, Modifier.fillMaxSize(), fills = true)
            Icon(Glyphs.Flip, null, Modifier.align(Alignment.BottomEnd).padding(7.dp).size(30.dp).background(Color.Black.copy(alpha = .5f), CircleShape).padding(6.dp), tint = Color.White)
        }
    }
}

@Composable
private fun Labelled(text: String, icon: ImageVector, action: String, size: Dp = 64.dp, fill: Color? = null, isOn: Boolean = false, onClick: () -> Unit) =
    Column(Modifier.width(84.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        GlassAction(icon, action, size = size, glyph = 28.dp, tint = fill?.copy(alpha = .85f) ?: if (isOn) Color.White.copy(alpha = .92f) else Color.White.copy(alpha = .16f), ink = if (isOn) Color(0xFF111827) else Color.White, onClick = onClick)
        Text(text, Modifier.clearAndSetSemantics {}, color = Color.White, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, softWrap = false)
    }

@Composable
private fun PulsingAvatar(name: String, id: String, isPulsing: Boolean) = Box(contentAlignment = Alignment.Center) {
    if (isPulsing && !LocalStill.current) {
        val phase by rememberInfiniteTransition(label = "вызов").animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearOutSlowInEasing)), label = "круг")
        Box(Modifier.size(150.dp).graphicsLayer { scaleX = 1 + phase * .45f; scaleY = scaleX; alpha = (1 - phase) * .8f }.border(2.dp, Accent, CircleShape))
    }
    Avatar(name, id, 150.dp)
}
