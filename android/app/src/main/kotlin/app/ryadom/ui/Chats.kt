package app.ryadom.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.MainActivity
import app.ryadom.core.ChatSummary
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.ChatTimeline
import app.ryadom.matrix.MatrixError
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val Russian = Locale.forLanguageTag("ru-RU")
fun time(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT, Russian).format(Date(ms))
fun day(ms: Long, long: Boolean = false): String = SimpleDateFormat(if (long) "d MMMM" else "d MMM", Russian).format(Date(ms))
private fun sameDay(a: Long, b: Long) = SimpleDateFormat("yyyyMMdd", Locale.ROOT).run { format(Date(a)) == format(Date(b)) }

@Composable
fun ChatsScreen(model: AppModel, space: PaddingValues) {
    var search by remember { mutableStateOf("") }
    val chats = model.chats.sortedWith(compareByDescending<ChatSummary> { it.isFavourite }.thenByDescending { it.date ?: 0 })
        .filter { search.isBlank() || model.title(it).contains(search.trim(), ignoreCase = true) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = space, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item { Header("Чаты", model) }
        if (model.chats.size > 7) item { BigField(search, { search = it }, "Найти чат", Modifier.padding(bottom = 8.dp), singleLine = true) }
        items(chats, { it.id }) { ChatRow(model, it) }
        if (model.chats.isEmpty()) item {
            Column(Modifier.padding(vertical = 32.dp), Arrangement.spacedBy(20.dp)) {
                Text("Здесь будут чаты. Откройте вкладку «Контакты» и напишите первым.")
                BigButton("Выбрать, кому написать") { model.tab = AppModel.Tab.Contacts }
            }
        }
    }
}

@Composable
private fun ChatRow(model: AppModel, chat: ChatSummary) {
    Row(Modifier.fillMaxWidth().clip(CardShape).clickable { model.openRoom = chat.id }.padding(8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
        Avatar(model.title(chat), chat.peerId ?: chat.id, 62.dp)
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(model.title(chat), Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (chat.isFavourite) Icon(Icons.Filled.Star, "Закреплён", Modifier.size(16.dp), tint = Theme.colors.secondary)
                chat.date?.let { Text(if (DateUtils.isToday(it)) time(it) else day(it), Modifier.padding(start = 8.dp), fontSize = 15.sp, color = Theme.colors.secondary) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(chat.preview.ifEmpty { "Напишите первым" }, Modifier.weight(1f), color = Theme.colors.secondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (chat.unread > 0) Text("${chat.unread}", Modifier.padding(start = 8.dp).background(Theme.colors.accent, CircleShape).padding(horizontal = 9.dp, vertical = 2.dp),
                    color = Theme.colors.onAccent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun ChatScreen(model: AppModel, activity: MainActivity, roomId: String) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    var timeline by remember { mutableStateOf<ChatTimeline?>(null) }
    var changed by remember { mutableStateOf(listOf<String>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var replyTo by remember { mutableStateOf<ChatMessage?>(null) }
    var editing by remember { mutableStateOf<ChatMessage?>(null) }
    var toDelete by remember { mutableStateOf<ChatMessage?>(null) }
    var topHeight by remember { mutableStateOf(90.dp) }
    var bottomHeight by remember { mutableStateOf(90.dp) }
    val messages = timeline?.messages?.collectAsState()?.value.orEmpty()
    val summary = model.chats.firstOrNull { it.id == roomId }
    val peer = summary?.peerId?.let { id -> model.members.firstOrNull { it.userId == id } }

    fun act(work: suspend (ChatTimeline) -> Unit) {
        val open = timeline ?: return
        model.scope.launch { try { work(open) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message ?: "Не получилось. Попробуйте ещё раз." } }
    }
    fun send() {
        val text = draft.trim()
        if (text.isEmpty() || timeline == null) return
        val edit = editing?.eventId
        val reply = replyTo?.eventId
        act { if (edit != null) it.edit(edit, text) else it.send(text, reply) }
        draft = ""; editing = null; replyTo = null
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
    }

    LaunchedEffect(roomId) {
        model.notices.clearRoom(roomId)
        try {
            val matrix = model.connect().matrix
            // Сразу после запуска комната может ещё не загрузиться из базы.
            var attempt = 0
            while (timeline == null) try { timeline = matrix.chat(roomId).also { it.open() } } catch (e: MatrixError.NotReady) { if (++attempt == 20) throw e; delay(250) }
            changed = timeline?.changedIdentities().orEmpty()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
    }
    DisposableEffect(roomId) { onDispose { timeline?.close() } }
    LaunchedEffect(messages.lastOrNull()?.id, model.permissionsChanged) { if (messages.isNotEmpty() && model.isOnScreen) timeline?.markRead() }

    val glass = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize()) {
        Backdrop(Modifier.layerBackdrop(glass)) {
            val list = rememberLazyListState()
            val lines = messages.asReversed() // снизу вверх: новые сообщения всегда у поля ввода
            LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), list, PaddingValues(top = topHeight + 8.dp, bottom = bottomHeight + 8.dp), reverseLayout = true) {
                itemsIndexed(lines, { _, m -> m.id }) { i, message ->
                    Column {
                        if (i == lines.lastIndex || !sameDay(message.date, lines[i + 1].date)) {
                            Text(day(message.date, long = true), Modifier.align(Alignment.CenterHorizontally).padding(vertical = 12.dp), fontSize = 15.sp, color = Theme.colors.secondary, fontWeight = FontWeight.Medium)
                        }
                        Bubble(model, message, showsSender = peer == null,
                            onReact = { emoji -> message.eventId?.let { id -> act { it.react(id, emoji) } } },
                            onReply = { replyTo = message; editing = null },
                            onEdit = { editing = message; replyTo = null; draft = message.text },
                            onDelete = { toDelete = message })
                    }
                }
            }
            val nearTop by remember { derivedStateOf { list.layoutInfo.run { totalItemsCount > 0 && (visibleItemsInfo.lastOrNull()?.index ?: 0) >= totalItemsCount - 5 } } }
            LaunchedEffect(nearTop, messages.size) { if (nearTop) runCatching { timeline?.loadOlder() } }
            LaunchedEffect(messages.lastOrNull()?.id) { if (messages.lastOrNull()?.isOwn == true || list.firstVisibleItemIndex <= 1) list.animateScrollToItem(0) }
        }

        CompositionLocalProvider(LocalGlass provides glass) {
            Row(
                Modifier.align(Alignment.TopCenter).onSizeChanged { topHeight = with(density) { it.height.toDp() } }.statusBarsPadding().padding(horizontal = 12.dp, vertical = 8.dp),
                Arrangement.spacedBy(10.dp), Alignment.CenterVertically,
            ) {
                RoundButton(Icons.AutoMirrored.Filled.ArrowBack, "Назад", size = 56.dp) { model.openRoom = null }
                Row(Modifier.weight(1f).height(56.dp).glass().padding(horizontal = 10.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    val title = summary?.let(model::title) ?: "Чат"
                    Avatar(title, peer?.userId ?: roomId, 40.dp)
                    Text(title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (peer != null) RoundButton(Glyphs.Phone, "Позвонить", size = 56.dp, tint = Theme.colors.accent, foreground = Theme.colors.onAccent) { activity.call(peer) }
            }

            Column(
                Modifier.align(Alignment.BottomCenter).onSizeChanged { bottomHeight = with(density) { it.height.toDp() } }.navigationBarsPadding().imePadding().padding(horizontal = 12.dp, vertical = 8.dp),
                Arrangement.spacedBy(8.dp),
            ) {
                changed.firstOrNull()?.let { user ->
                    Column(Modifier.fillMaxWidth().background(Theme.colors.surface, CardShape).padding(16.dp), Arrangement.spacedBy(10.dp)) {
                        Text("Ключ безопасности изменился: ${model.name(user)}", fontWeight = FontWeight.Bold)
                        Secondary("Отправка остановлена. Позвоните этому человеку обычным звонком и спросите, менял ли он телефон.")
                        BigButton("Да, это точно он", quiet = true) { model.act { for (u in changed) it.matrix.acceptIdentity(u); changed = emptyList() } }
                    }
                }
                (editing ?: replyTo)?.let { context ->
                    Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp)).padding(start = 18.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Text(if (editing != null) "Изменить сообщение" else "Ответ: " + model.name(context.sender), fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Theme.colors.accent)
                            Text(context.text, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton({ if (editing != null) draft = ""; editing = null; replyTo = null }) { Icon(Icons.Filled.Close, "Отменить") }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.Bottom) {
                    val style = LocalTextStyle.current.copy(color = Theme.colors.text, fontSize = 19.sp)
                    BasicTextField(draft, { draft = it }, Modifier.weight(1f).heightIn(min = 56.dp).glass(RoundedCornerShape(28.dp)).padding(horizontal = 20.dp, vertical = 15.dp), textStyle = style, maxLines = 6,
                        cursorBrush = SolidColor(Theme.colors.accent), keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
                        decorationBox = { field -> Box { if (draft.isEmpty()) Text("Сообщение", style = style, color = Theme.colors.secondary); field() } })
                    RoundButton(if (editing == null) Glyphs.ArrowUp else Icons.Filled.Check, "Отправить", size = 56.dp, tint = Theme.colors.accent, foreground = Theme.colors.onAccent,
                        enabled = draft.isNotBlank() && timeline != null, onClick = ::send)
                }
            }
        }
    }
    toDelete?.let { m -> Confirm("Удалить сообщение у всех?", null, "Удалить у всех", { toDelete = null }) { m.eventId?.let { id -> act { it.delete(id) } } } }
    error?.let { AlertDialog({ error = null }, { TextButton({ error = null }) { Text("Понятно", fontSize = 17.sp) } }, text = { Text(it, fontSize = 18.sp) }) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(model: AppModel, message: ChatMessage, showsSender: Boolean, onReact: (String) -> Unit, onReply: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    val context = LocalContext.current
    var hasMenu by remember { mutableStateOf(false) }
    val color = if (message.isOwn) Color.White else Theme.colors.text
    fun choose(action: () -> Unit): () -> Unit = { hasMenu = false; action() }
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp).padding(start = if (message.isOwn) 48.dp else 0.dp, end = if (message.isOwn) 0.dp else 48.dp),
        horizontalAlignment = if (message.isOwn) Alignment.End else Alignment.Start) {
        Box {
            Column(
                Modifier.clip(RoundedCornerShape(22.dp)).background(if (message.isOwn) Theme.colors.bubbleOwn else Theme.colors.bubbleOther)
                    .combinedClickable(onLongClickLabel = "Действия с сообщением", onLongClick = { hasMenu = message.eventId != null && message.isContent }, onClick = {})
                    .padding(horizontal = 15.dp, vertical = 9.dp),
                Arrangement.spacedBy(4.dp),
            ) {
                if (showsSender && !message.isOwn) Text(model.name(message.sender), fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Theme.colors.accent)
                message.quote?.let { q ->
                    Row(Modifier.height(IntrinsicSize.Min), Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.width(3.dp).fillMaxHeight().background(color, CircleShape))
                        Column {
                            Text(model.name(q.sender), color = color, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            Text(q.text, color = color, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                Text(message.text, color = if (message.isContent) color else color.copy(alpha = .75f), fontSize = 19.sp, lineHeight = 25.sp, fontStyle = if (message.isContent) null else FontStyle.Italic)
                Row(Modifier.align(Alignment.End), Arrangement.spacedBy(5.dp), Alignment.CenterVertically) {
                    val faint = color.copy(alpha = .8f)
                    if (message.isEdited) Text("изменено", color = faint, fontSize = 13.sp)
                    Text(time(message.date), color = faint, fontSize = 13.sp)
                    if (message.isOwn) {
                        val (icon, label) = when (message.status) {
                            ChatMessage.Status.Sending -> Glyphs.Clock to "Отправляется"
                            ChatMessage.Status.Sent -> Icons.Filled.Check to "Отправлено"
                            ChatMessage.Status.Read -> Glyphs.Eye to "Прочитано"
                            is ChatMessage.Status.Failed -> Icons.Filled.Warning to "Не отправлено"
                        }
                        Icon(icon, label, Modifier.size(15.dp), tint = faint)
                    }
                }
            }
            DropdownMenu(hasMenu, { hasMenu = false }) {
                Row(Modifier.padding(horizontal = 8.dp)) {
                    for (emoji in listOf("❤️", "👍", "😂", "😮")) TextButton(choose { onReact(emoji) }) { Text(emoji, fontSize = 26.sp) }
                }
                DropdownMenuItem({ Text("Ответить", fontSize = 18.sp) }, choose(onReply))
                DropdownMenuItem({ Text("Скопировать", fontSize = 18.sp) }, choose {
                    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Рядом", message.text))
                })
                if (message.isOwn) {
                    DropdownMenuItem({ Text("Изменить", fontSize = 18.sp) }, choose(onEdit))
                    DropdownMenuItem({ Text("Удалить у всех", fontSize = 18.sp, color = Theme.colors.callEnd) }, choose(onDelete))
                }
            }
        }
        (message.status as? ChatMessage.Status.Failed)?.let { Text(it.reason, fontSize = 15.sp, color = Theme.colors.callEnd) }
        if (message.reactions.isNotEmpty()) Row(Modifier.padding(top = 4.dp), Arrangement.spacedBy(6.dp)) {
            for (r in message.reactions) Text(if (r.count > 1) "${r.emoji} ${r.count}" else r.emoji,
                Modifier.clip(CircleShape).background(if (r.isMine) Theme.colors.accent.copy(alpha = .25f) else Theme.colors.bubbleOther).clickable { onReact(r.emoji) }.padding(horizontal = 10.dp, vertical = 4.dp))
        }
    }
}
