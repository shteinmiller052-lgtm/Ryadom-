package app.ryadom.ui

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import android.os.Build
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.CallCenter
import app.ryadom.MainActivity
import app.ryadom.core.CallHistoryItem
import app.ryadom.core.CallMachine
import kotlinx.coroutines.delay

private fun duration(seconds: Long) = if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60)

@Composable
fun CallsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var onlyMissed by remember { mutableStateOf(false) }
    val items = model.calls.history.filter { !onlyMissed || it.isMissed }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space) {
        item { Header("Звонки", model) }
        if (model.calls.history.isNotEmpty()) item {
            Choice(listOf(false to "Все", true to "Пропущенные"), onlyMissed, Modifier.padding(horizontal = 8.dp).padding(bottom = 8.dp)) { onlyMissed = it }
        }
        items(items, { it.id }) { HistoryRow(model, activity, it) }
        if (items.isEmpty()) item { Empty(Glyphs.Phone, if (onlyMissed) "Пропущенных нет" else "Звонков пока не было", if (onlyMissed) null else "Позвонить можно из вкладки «Контакты» или из чата.") }
    }
}

@Composable
private fun HistoryRow(model: AppModel, activity: MainActivity, item: CallHistoryItem) {
    val member = model.members.firstOrNull { it.userId == item.peer }
    Row(Modifier.fillMaxWidth().clip(CardShape).clickable(member != null, "Позвонить") { member?.let(activity::call) }.padding(horizontal = 8.dp, vertical = 9.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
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
        Icon(Glyphs.Phone, null, Modifier.size(22.dp), tint = Theme.colors.link)
    }
}

/** Экран звонка всегда тёмный: так спокойнее глазам ночью. */
@Composable
fun CallScreen(call: CallCenter.Call, calls: CallCenter, onAnswer: () -> Unit) = Box(Modifier.fillMaxSize().background(Night)) {
    photoOf(call.peer)?.let { photo ->
        // Размытия нет на Android 11 и старше, поэтому там фото просто сильнее затемнено.
        val canBlur = Build.VERSION.SDK_INT >= 31
        Image(photo.asImageBitmap(), null, Modifier.fillMaxSize().blur(40.dp), contentScale = ContentScale.Crop)
        Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = if (canBlur) .5f else .75f)))
    }
    Column(Modifier.align(Alignment.Center).widthIn(max = 520.dp).fillMaxHeight().systemBarsPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.weight(1f))
        PulsingAvatar(call.name, call.peer, call.phase == CallMachine.Phase.Ringing)
        Spacer(Modifier.height(26.dp))
        Text(call.name, color = Color.White, fontSize = 29.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        val since = call.connectedAt
        if (since != null && call.phase == CallMachine.Phase.Active) {
            val now by produceState(System.currentTimeMillis()) { while (true) { delay(500); value = System.currentTimeMillis() } }
            Text(duration((now - since).coerceAtLeast(0) / 1000), color = Color.White, fontSize = 18.sp, style = TextStyle(fontFeatureSettings = "tnum"))
        } else Text(call.statusText, color = Color.White, fontSize = 18.sp, lineHeight = 24.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(Glyphs.Lock, null, Modifier.size(16.dp), tint = Color.White.copy(alpha = .85f))
            Text("Сквозное шифрование", color = Color.White.copy(alpha = .85f), fontSize = 13.sp)
        }
        Spacer(Modifier.weight(1.6f))
        Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), Arrangement.spacedBy(if (call.isIncomingRinging) 72.dp else 16.dp, Alignment.CenterHorizontally), Alignment.Top) {
            if (call.isIncomingRinging) {
                Labelled("Отклонить", Glyphs.HangUp, "Отклонить", 72.dp, Danger, onClick = calls::hangUp)
                Labelled("Ответить", Glyphs.Phone, "Ответить", 72.dp, Color(0xFF2FA84F), onClick = onAnswer)
            } else {
                Labelled("Микрофон", if (call.isMuted) Glyphs.MicOff else Glyphs.Mic, if (call.isMuted) "Включить микрофон" else "Выключить микрофон", isOn = call.isMuted, onClick = calls::toggleMute)
                Labelled("Громко", Glyphs.Speaker, if (call.isSpeaker) "Выключить громкую связь" else "Громкая связь", isOn = call.isSpeaker, onClick = calls::toggleSpeaker)
                Labelled("Завершить", Glyphs.HangUp, "Завершить звонок", fill = Danger, onClick = calls::hangUp)
            }
        }
    }
}

@Composable
private fun Labelled(text: String, icon: ImageVector, action: String, size: Dp = 64.dp, fill: Color? = null, isOn: Boolean = false, onClick: () -> Unit) =
    Column(Modifier.width(88.dp), Arrangement.spacedBy(8.dp), Alignment.CenterHorizontally) {
        IconAction(icon, action, size = size, glyph = 28.dp, shape = RoundedCornerShape(22.dp), fill = fill ?: if (isOn) Color.White else Color.White.copy(alpha = .18f), tint = if (isOn) Color(0xFF111827) else Color.White, onClick = onClick)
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
