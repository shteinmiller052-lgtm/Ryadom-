package app.ryadom.ui

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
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
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.delay

private fun duration(seconds: Long) = if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60)

@Composable
fun CallsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    var onlyMissed by remember { mutableStateOf(false) }
    val items = model.calls.history.filter { !onlyMissed || it.isMissed }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        item { Header("Звонки", model) { FilterChip(onlyMissed, { onlyMissed = !onlyMissed }, { Text("Пропущенные", fontSize = 16.sp) }) } }
        items(items, { it.id }) { HistoryRow(model, activity, it) }
        if (items.isEmpty()) item { Text(if (onlyMissed) "Пропущенных нет." else "Звонков пока не было. Позвонить можно из вкладки «Контакты».", Modifier.padding(vertical = 24.dp)) }
    }
}

@Composable
private fun HistoryRow(model: AppModel, activity: MainActivity, item: CallHistoryItem) {
    val member = model.members.firstOrNull { it.userId == item.peer }
    val isOutgoing = item.direction == CallMachine.Direction.outgoing
    val details = item.duration?.let(::duration) ?: if (item.isMissed) "пропущенный" else item.reason.title.lowercase()
    Row(Modifier.fillMaxWidth().clip(CardShape).clickable(member != null, "Позвонить") { member?.let(activity::call) }.padding(8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Avatar(model.name(item.peer), item.peer)
        Column(Modifier.weight(1f)) {
            Text(model.name(item.peer), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = if (item.isMissed) Theme.colors.callEnd else Theme.colors.text)
            Secondary((if (isOutgoing) "Исходящий" else "Входящий") + ", " + details)
        }
        Column(horizontalAlignment = Alignment.End) { Secondary(day(item.startedAt)); Secondary(time(item.startedAt)) }
    }
}

@Composable
fun CallScreen(call: CallCenter.Call, calls: CallCenter, onAnswer: () -> Unit) {
    val glass = rememberLayerBackdrop()
    val p = Theme.colors
    Box(Modifier.fillMaxSize()) {
        Backdrop(Modifier.layerBackdrop(glass))
        Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(1f))
            PulsingAvatar(call.name, call.peer, call.phase == CallMachine.Phase.Ringing)
            Spacer(Modifier.height(24.dp))
            Text(call.name, fontSize = 36.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            val since = call.connectedAt
            if (since != null && call.phase == CallMachine.Phase.Active) {
                val now by produceState(System.currentTimeMillis()) { while (true) { delay(500); value = System.currentTimeMillis() } }
                Text(duration((now - since).coerceAtLeast(0) / 1000), style = TextStyle(fontSize = 24.sp, fontFeatureSettings = "tnum"))
            } else Text(call.statusText, fontSize = 22.sp, color = p.secondary, textAlign = TextAlign.Center)
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Lock, null, Modifier.size(16.dp), tint = p.secondary)
                Spacer(Modifier.width(6.dp))
                Secondary("Сквозное шифрование")
            }
            Spacer(Modifier.weight(1.3f))
            CompositionLocalProvider(LocalGlass provides glass) {
                Row(Modifier.fillMaxWidth().widthIn(max = 420.dp).padding(bottom = 24.dp), Arrangement.SpaceEvenly, Alignment.Bottom) {
                    if (call.isIncomingRinging) {
                        Labelled("Отклонить", Glyphs.HangUp, "Отклонить", 88.dp, p.callEnd, Color.White, calls::hangUp)
                        Labelled("Ответить", Glyphs.Phone, "Ответить", 88.dp, Color(0xFF1F9D55), Color.White, onAnswer)
                    } else {
                        val muted = call.isMuted
                        Labelled(if (muted) "Микрофон выключен" else "Микрофон", if (muted) Glyphs.MicOff else Glyphs.Mic, if (muted) "Включить микрофон" else "Выключить микрофон", 72.dp,
                            if (muted) p.accent else null, if (muted) p.onAccent else p.text, calls::toggleMute)
                        Labelled("Завершить", Glyphs.HangUp, "Завершить звонок", 88.dp, p.callEnd, Color.White, calls::hangUp)
                        Labelled("Громко", Glyphs.Speaker, if (call.isSpeaker) "Выключить громкую связь" else "Громкая связь", 72.dp,
                            if (call.isSpeaker) p.accent else null, if (call.isSpeaker) p.onAccent else p.text, calls::toggleSpeaker)
                    }
                }
            }
        }
    }
}

@Composable
private fun Labelled(text: String, icon: ImageVector, action: String, size: Dp, tint: Color?, foreground: Color, onClick: () -> Unit) =
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        RoundButton(icon, action, size = size, tint = tint, foreground = foreground, onClick = onClick)
        Text(text, Modifier.width(110.dp).heightIn(min = 44.dp).padding(top = 10.dp).clearAndSetSemantics {}, fontSize = 15.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
    }

@Composable
private fun PulsingAvatar(name: String, id: String, isPulsing: Boolean) = Box(contentAlignment = Alignment.Center) {
    if (isPulsing && !LocalStill.current) {
        val phase by rememberInfiniteTransition(label = "вызов").animateFloat(0f, 1f, infiniteRepeatable(tween(1800, easing = LinearOutSlowInEasing)), label = "круг")
        Box(Modifier.size(180.dp).graphicsLayer { scaleX = 1 + phase * .5f; scaleY = scaleX; alpha = (1 - phase) * .7f }.border(3.dp, Theme.colors.accent, CircleShape))
    }
    Avatar(name, id, 180.dp)
}
