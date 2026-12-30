package app.ryadom.ui

import android.os.SystemClock
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.MainActivity
import app.ryadom.VoiceNote
import app.ryadom.VoiceRecorder
import app.ryadom.core.Wave
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.Media

private val Digits = TextStyle(fontFeatureSettings = "tnum")
private const val HOLD = 450L

/** Волна из столбиков. `part`: сколько уже прослушано. */
@Composable
private fun WaveLine(levels: List<Float>, part: () -> Float, color: Color, faint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier.height(28.dp)) {
        val step = 4.5.dp.toPx()
        val thick = 2.5.dp.toPx()
        val bars = Wave.shown(levels, (size.width / step).toInt())
        val done = part() * bars.size
        bars.forEachIndexed { i, level ->
            val tall = (size.height * level).coerceAtLeast(thick)
            drawRoundRect(if (i < done) color else faint, Offset(i * step, (size.height - tall) / 2), Size(thick, tall), CornerRadius(thick / 2))
        }
    }
}

/** Голосовое в пузыре: слушать, перемотать касанием по волне, ускорить. */
@Composable
fun VoiceLine(model: AppModel, message: ChatMessage, media: Media, onToggle: () -> Unit, onSeek: (Float) -> Unit, mark: @Composable () -> Unit) {
    val p = Theme.colors
    val player = model.player
    val isOpen = player.current == media.address
    val faint = if (message.isOwn) p.bubbleOwnDim else p.secondary
    val upload = (message.status as? ChatMessage.Status.Uploading)?.part
    val part = upload ?: if (isOpen) model.files.loading[media.address] else null
    val length = media.duration.coerceAtLeast(1)
    // Голосовое маленькое, поэтому загружается заранее: касание сразу включает звук.
    LaunchedEffect(media.address, message.eventId) { if (message.eventId != null && media.size in 1..4_000_000) runCatching { model.files.file(media) }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it } }
    Row(Modifier.padding(vertical = 3.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        val isBusy = message.status == ChatMessage.Status.Sending || part != null
        Box(Modifier.size(46.dp).clip(CircleShape).background(Deep).clickable(role = Role.Button, onClick = onToggle).semantics { contentDescription = if (isOpen && player.isPlaying) "Пауза" else "Слушать голосовое, ${spoken(media.duration)}" }, Alignment.Center) {
            if (isBusy) Ring(part ?: 0f, 30.dp) else Icon(if (isOpen && player.isPlaying) Glyphs.Pause else Glyphs.Play, null, Modifier.size(24.dp), tint = Color.White)
        }
        Column(Modifier.width((150 + media.duration / 1000 * 2).coerceAtMost(200).toInt().dp), Arrangement.spacedBy(1.dp)) {
            val seek by rememberUpdatedState(onSeek)
            WaveLine(media.wave, { if (player.current == media.address) player.position.toFloat() / length else 0f }, p.link, faint.copy(alpha = .5f),
                Modifier.fillMaxWidth().clearAndSetSemantics {}
                    .pointerInput(Unit) { detectTapGestures { seek((it.x / size.width).coerceIn(0f, .99f)) } }
                    .pointerInput(Unit) { detectHorizontalDragGestures { change, _ -> change.consume(); seek((change.position.x / size.width).coerceIn(0f, .99f)) } })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(clock(if (isOpen) player.position else media.duration), Modifier.weight(1f), color = faint, fontSize = 13.sp, lineHeight = 18.sp, style = Digits)
                if (isOpen) {
                    val name = when (player.speed) { 1f -> "1×"; 1.5f -> "1,5×"; else -> "2×" }
                    Text(name, Modifier.clip(CircleShape).background(p.highlight).clickable(role = Role.Button, onClick = player::nextSpeed).semantics { contentDescription = "Скорость $name" }.padding(horizontal = 10.dp, vertical = 2.dp),
                        color = p.link, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
                }
                mark()
            }
        }
    }
}

private fun spoken(ms: Long) = (ms / 1000).let { s -> if (s < 60) "$s с" else "${s / 60} мин ${s % 60} с" }

/**
 * Кнопка записи. Удержание пишет, пока палец на кнопке: отпустить значит отправить, увести влево отменить, вверх закрепить.
 * Короткое касание сразу начинает закреплённую запись, поэтому держать палец не обязательно.
 */
@Composable
fun MicButton(model: AppModel, activity: MainActivity, room: String, enabled: Boolean, onShift: (Float) -> Unit, onSend: () -> Unit) {
    val recorder = model.recorder
    val haptic = LocalHapticFeedback.current
    val shift by rememberUpdatedState(onShift)
    val send by rememberUpdatedState(onSend)
    val isOn by rememberUpdatedState(enabled)
    fun begin(): Boolean {
        if (!isOn || !activity.canRecord()) return false
        model.player.stop()
        recorder.start(room)
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        return true
    }
    val session = recorder.active?.takeIf { it.room == room }
    Box(
        Modifier.size(FIELD).semantics { role = Role.Button; contentDescription = "Записать голосовое"; onClick("Записать") { if (begin()) recorder.free(); true } }
            .pointerInput(room) {
                val left = 110.dp.toPx()
                val up = 70.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    if (!begin()) return@awaitEachGesture
                    val startedAt = SystemClock.uptimeMillis()
                    var isDecided = false
                    try {
                        while (!isDecided && recorder.active != null) {
                            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            val moved = change.position - down.position
                            change.consume()
                            when {
                                !change.pressed -> { isDecided = true; if (SystemClock.uptimeMillis() - startedAt < HOLD) recorder.free() else send() }
                                moved.x < -left -> { isDecided = true; recorder.cancel(); haptic.performHapticFeedback(HapticFeedbackType.Reject) }
                                moved.y < -up -> { isDecided = true; recorder.free(); haptic.performHapticFeedback(HapticFeedbackType.Confirm) }
                                else -> shift(moved.x.coerceAtMost(0f))
                            }
                        }
                    } finally {
                        shift(0f)
                        if (!isDecided) recorder.free() // касание прервала система: записанное не должно пропасть
                    }
                }
            },
        Alignment.Center,
    ) {
        val size = 1f + (session?.levels?.lastOrNull() ?: 0f) * .16f
        Box(Modifier.fillMaxSize().padding(4.dp).graphicsLayer { if (session != null) { scaleX = size; scaleY = size } }.background(if (session != null) Danger else Deep.copy(alpha = if (enabled) 1f else .45f), CircleShape), Alignment.Center) {
            Icon(Glyphs.Mic, null, Modifier.size(22.dp), tint = Color.White)
        }
    }
}

/** Подсказка над кнопкой: куда вести палец, чтобы закрепить запись. */
@Composable
fun LockHint(modifier: Modifier) = Column(modifier.glass(CircleShape).padding(horizontal = 11.dp, vertical = 12.dp).semantics(mergeDescendants = true) { contentDescription = "Вверх: закрепить запись" }, Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
    Icon(Glyphs.Lock, null, Modifier.size(22.dp), tint = Theme.colors.text)
    Icon(Glyphs.Up, null, Modifier.size(18.dp), tint = Theme.colors.text)
}

/** Идёт запись: стоит на месте поля ввода. */
@Composable
fun RowScope.RecordingLine(session: VoiceRecorder.Session, shift: () -> Float, onCancel: () -> Unit, onStop: () -> Unit) {
    val screen = LocalView.current
    DisposableEffect(Unit) { screen.keepScreenOn = true; onDispose { screen.keepScreenOn = false } }
    if (session.isFree) IconAction(Glyphs.Trash, "Удалить запись", size = FIELD, tint = Danger, shape = CircleShape, onClick = onCancel) else Spacer(Modifier.width(10.dp))
    val alpha = if (LocalStill.current) 1f else rememberInfiniteTransition("запись").animateFloat(1f, .2f, infiniteRepeatable(tween(700), RepeatMode.Reverse), "точка").value
    Row(Modifier.weight(1f).height(FIELD), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).graphicsLayer { this.alpha = alpha }.background(Danger, CircleShape))
        Text(clock(session.elapsed), Modifier.semantics { contentDescription = "Идёт запись" }, style = Digits)
        if (session.isFree) {
            val levels = session.levels
            Canvas(Modifier.weight(1f).height(26.dp)) { // новое появляется справа
                val step = 4.5.dp.toPx()
                val thick = 2.5.dp.toPx()
                val count = (size.width / step).toInt().coerceAtMost(levels.size)
                for (i in 0 until count) {
                    val tall = (size.height * levels[levels.size - 1 - i]).coerceAtLeast(thick)
                    drawRoundRect(Accent, Offset(size.width - (i + 1) * step, (size.height - tall) / 2), Size(thick, tall), CornerRadius(thick / 2))
                }
            }
        } else Row(Modifier.weight(1f).graphicsLayer { translationX = shift() * .6f; this.alpha = (1f + shift() / 110.dp.toPx()).coerceIn(0f, 1f) }, Arrangement.Center, Alignment.CenterVertically) {
            Icon(Glyphs.Back, null, Modifier.size(18.dp), tint = Theme.colors.text.copy(alpha = .7f))
            Text("Влево: отмена", color = Theme.colors.text.copy(alpha = .7f), fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    if (session.isFree) IconAction(Glyphs.Stop, "Остановить запись", size = FIELD, shape = CircleShape, tint = Theme.colors.text, onClick = onStop)
}

/** Запись остановлена: можно прослушать, удалить или отправить. */
@Composable
fun RowScope.NoteLine(model: AppModel, note: VoiceNote, onDiscard: () -> Unit) {
    val player = model.player
    val key = note.file.path
    val isOpen = player.current == key
    IconAction(Glyphs.Trash, "Удалить запись", size = FIELD, tint = Danger, shape = CircleShape) { if (isOpen) player.stop(); onDiscard() }
    IconAction(if (isOpen && player.isPlaying) Glyphs.Pause else Glyphs.Play, if (isOpen && player.isPlaying) "Пауза" else "Прослушать запись", size = FIELD, shape = CircleShape) { player.toggle(key) { note.file } }
    Row(Modifier.weight(1f).height(FIELD), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        WaveLine(note.wave, { if (player.current == key) player.position.toFloat() / note.duration.coerceAtLeast(1) else 0f }, Accent, Theme.colors.text.copy(alpha = .4f),
            Modifier.weight(1f).pointerInput(key) { detectTapGestures { player.play(key, (it.x / size.width).coerceIn(0f, .99f)) { note.file } } })
        Text(clock(if (isOpen) player.position else note.duration), fontSize = 15.sp, style = Digits)
    }
}
