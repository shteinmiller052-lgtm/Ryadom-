package app.ryadom.ui

import app.ryadom.matrix.GroupEvent
import app.ryadom.matrix.RoomChange
import android.content.ClipData
import android.content.ClipboardManager
import android.icu.text.BreakIterator
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.Attachments
import app.ryadom.MainActivity
import app.ryadom.Page
import app.ryadom.core.BigEmoji
import app.ryadom.core.CallHistoryItem
import app.ryadom.core.ChatOrder
import app.ryadom.core.ChatSummary
import app.ryadom.core.ContactCard
import app.ryadom.core.Gif
import app.ryadom.core.Member
import app.ryadom.core.Mentions
import app.ryadom.core.StickerName
import app.ryadom.core.isShared
import app.ryadom.core.Username
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.ChatTimeline
import app.ryadom.matrix.LinkState
import app.ryadom.matrix.MatrixError
import app.ryadom.matrix.Media
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import java.text.Collator
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val Russian = Locale.forLanguageTag("ru-RU")
/** Порядок букв русского алфавита. */
val ByName: Comparator<Member> = Collator.getInstance(Russian).let { order -> Comparator { a, b -> order.compare(a.displayName, b.displayName) } }
/** Администратор первый, остальные по алфавиту. */
val ByRank: Comparator<Member> = compareByDescending<Member> { it.isAdmin }.then(ByName)
fun time(ms: Long): String = DateFormat.getTimeInstance(DateFormat.SHORT, Russian).format(Date(ms))
private fun format(pattern: String, ms: Long) = SimpleDateFormat(pattern, Russian).format(Date(ms))
private fun sameDay(a: Long, b: Long) = format("yyyyMMdd", a) == format("yyyyMMdd", b)
private fun isYesterday(ms: Long) = DateUtils.isToday(ms + DateUtils.DAY_IN_MILLIS)
/** Время сегодня, «вчера», а раньше число и месяц. */
fun brief(ms: Long): String = if (DateUtils.isToday(ms)) time(ms) else if (isYesterday(ms)) "вчера" else format("d MMM", ms)
/** День и время: «26 декабря, 14:05». */
fun moment(ms: Long): String = format("d MMMM", ms) + ", " + time(ms)
private fun dayMark(ms: Long) = when {
    DateUtils.isToday(ms) -> "Сегодня"
    isYesterday(ms) -> "Вчера"
    format("yyyy", ms) == format("yyyy", System.currentTimeMillis()) -> format("d MMMM", ms)
    else -> format("d MMMM yyyy 'г.'", ms)
}
/** Месяц для списка вложений: «Декабрь», а для прошлых лет «Декабрь 2025». */
fun month(ms: Long): String = format(if (format("yyyy", ms) == format("yyyy", System.currentTimeMillis())) "LLLL" else "LLLL yyyy", ms).replaceFirstChar { it.titlecase(Russian) }
private val Tabular = TextStyle(fontFeatureSettings = "tnum")

/** Новые вложения не сохраняются, и человек должен узнать об этом раньше, чем их сотрёт сервер. */
@Composable
private fun FullCard() = Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp).fillMaxWidth().card().padding(16.dp), Arrangement.spacedBy(6.dp)) {
    Text("На телефоне мало места", fontSize = 18.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
    Text("Новые фото и файлы не сохраняются, а с сервера они удаляются через неделю. Освободите место, и приложение докачает их само.")
}

@Composable
fun ChatsScreen(model: AppModel, activity: MainActivity, space: PaddingValues) {
    val search = model.searches[""].orEmpty()
    BackHandler(search.isNotEmpty()) { model.searches.clear() }
    var isWriting by remember { mutableStateOf(false) }
    val chats = model.chats.sortedWith(ChatOrder.list)
        .filter { Username.matches(search, model.title(it), it.peerId?.let(model::username).orEmpty()) }
    val hasDirectory = model.me?.hasDirectory == true
    // Контакты, с которыми чата ещё нет.
    val others = if (search.isBlank()) emptyList() else model.contacts.filter { m -> model.chats.none { it.peerId == m.userId } && Username.matches(search, m.displayName, m.username.orEmpty()) }.sortedWith(ByName)
    // Себя и тех, кто уже на экране, на сервере искать незачем.
    val query = if (hasDirectory) Username.query(search)?.takeUnless { name -> model.members.any { it.username == name } || chats.any { it.peerId?.let(model::username) == name } } else null
    val found by foundBy(model, query)
    // Поиск по переписке. Когда ищут по короткому имени, он ни к чему.
    val hits = findIn(model, search.takeUnless { it.trimStart().startsWith("@") }.orEmpty(), null)
    val glass = rememberLayerBackdrop()
    val canvas = Theme.colors.canvas
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize().layerBackdrop(glass).background(canvas), contentPadding = PaddingValues(space.start(), space.calculateTopPadding(), space.start(), space.calculateBottomPadding() + 72.dp)) {
            item { Header("Чаты", model) }
            if (model.chats.isNotEmpty() || hasDirectory) item { SearchField(search, { model.searches[""] = it }, Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) }
            if (search.isBlank()) {
                item { UpdateCard(model, activity) }
                item { SetupCard(model) }
                if (model.files.isFull) item { FullCard() }
            }
            items(chats, { it.id }) { ChatRow(model, it, Modifier.animateItem()) }
            if (others.isNotEmpty()) {
                item { SectionTitle("Контакты") }
                items(others, { "contact " + it.userId }) { member -> ContactRow(model, member, null, { model.searches.clear(); model.openChat(member.userId) }) }
            }
            if (query != null) {
                item { SectionTitle(if (found?.person == null) "Поиск по короткому имени" else "Найден по короткому имени") }
                item { FoundRow(model, query, found) { model.searches.clear(); model.openChat(it) } }
            } else if (search.isNotBlank() && chats.isEmpty() && others.isEmpty() && hits == null) item { Empty(Glyphs.Search, "Никого не нашли", if (hasDirectory) "Чтобы найти нового человека, введите его короткое имя целиком, например @marti_77." else null) }
            else if (hits?.isEmpty == true && chats.isEmpty() && others.isEmpty()) item { Empty(Glyphs.Search, "Ничего не нашли", if (hasDirectory) "Чтобы найти нового человека, введите его короткое имя целиком, например @marti_77." else null) }
            else if (model.chats.isEmpty() && search.isBlank()) item {
                val hasContacts = model.contacts.isNotEmpty()
                Empty(Glyphs.Chat, "Здесь будут чаты", if (hasContacts) "Выберите, кому написать первым." else "Сначала откройте вкладку «Контакты».", if (hasContacts) "Написать" else "Открыть контакты") {
                    if (hasContacts) isWriting = true else model.tab = AppModel.Tab.Contacts
                }
            }
            if (hits != null && !hits.isEmpty) {
                item { SectionTitle("Сообщения") }
                hitRows(model, hits, hasChat = true)
            }
        }
        if (model.contacts.isNotEmpty() && model.chats.isNotEmpty() && search.isEmpty()) CompositionLocalProvider(LocalGlass provides glass) {
            GlassAction(Glyphs.Edit, "Новый чат", Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = space.calculateBottomPadding() - 8.dp), 58.dp, 25.dp, tint = Deep.copy(alpha = .78f), ink = Color.White) { isWriting = true }
        }
    }
    if (isWriting) NewChat(model) { isWriting = false }
}

@Composable private fun PaddingValues.start() = calculateLeftPadding(androidx.compose.ui.platform.LocalLayoutDirection.current)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ChatRow(model: AppModel, chat: ChatSummary, modifier: Modifier) {
    var hasMenu by remember { mutableStateOf(false) }
    val isSelected = LocalWide.current && model.openRoom in chat.rooms && model.pages.isEmpty()
    Box(modifier) {
        Row(
            Modifier.fillMaxWidth().clip(CardShape).background(if (isSelected) Theme.colors.highlight else Color.Transparent)
                .combinedClickable(onLongClickLabel = "Закрепить", onLongClick = { hasMenu = true }) { model.searches.clear(); model.pages.clear(); model.openRoom = chat.id }.padding(horizontal = 8.dp, vertical = 9.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            Avatar(model.title(chat), chat.peerId ?: chat.id)
            Column(Modifier.weight(1f), Arrangement.spacedBy(3.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (chat.isGroup) Icon(Glyphs.People, "Группа", Modifier.padding(end = 5.dp).size(18.dp), tint = Theme.colors.secondary)
                    Name(model.title(chat), Modifier.weight(1f))
                    chat.date?.let { Text(brief(it), Modifier.padding(start = 8.dp), color = Theme.colors.secondary, fontSize = 13.sp, style = Tabular) }
                }
                Row(Modifier.heightIn(min = 22.dp), verticalAlignment = Alignment.CenterVertically) {
                    val ink = Theme.colors.text
                    val line = buildAnnotatedString {
                        if (chat.preview.startsWith(MINE)) { withStyle(SpanStyle(ink)) { append(MINE) }; append(chat.preview.removePrefix(MINE)) }
                        else if (chat.preview.isEmpty()) append(if (chat.isGroup) "Группа создана" else "Напишите первым")
                        else { if (chat.isGroup) chat.lastSender?.let { withStyle(SpanStyle(ink)) { append(model.name(it) + ": ") } }; append(chat.preview) }
                    }
                    Text(line, Modifier.weight(1f), color = Theme.colors.secondary, fontSize = 15.sp, lineHeight = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (chat.unread > 0) Text("${chat.unread}", Modifier.padding(start = 8.dp).background(Deep, CircleShape).defaultMinSize(22.dp, 22.dp).wrapContentSize().padding(horizontal = 7.dp).semantics { contentDescription = "Непрочитанных: ${chat.unread}" },
                        color = Color.White, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, style = Tabular)
                    else if (chat.isFavourite) Icon(Glyphs.Pin, "Закреплён", Modifier.padding(start = 8.dp).size(16.dp), tint = Theme.colors.secondary)
                }
            }
        }
        DropdownMenu(hasMenu, { hasMenu = false }, shape = RoundedCornerShape(18.dp)) {
            MenuItem(Glyphs.Pin, if (chat.isFavourite) "Открепить" else "Закрепить") { hasMenu = false; model.setPinned(chat, !chat.isFavourite) }
        }
    }
}

private const val MINE = "Вы: "

@Composable
fun MenuItem(icon: ImageVector, title: String, color: Color = Theme.colors.text, onClick: () -> Unit) =
    DropdownMenuItem({ Text(title, color = color) }, onClick, leadingIcon = { Icon(icon, null, Modifier.size(22.dp), tint = if (color == Danger) Danger else Theme.colors.secondary) })

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewChat(model: AppModel, onClose: () -> Unit) = ModalBottomSheet(onClose, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 24.dp)) {
        item { Title("Кому написать", Modifier.padding(start = 12.dp, bottom = 8.dp)) }
        item { InfoRow(Glyphs.People, "Создать группу", "Общий чат для нескольких человек") { onClose(); model.pages.clear(); model.pages += Page.NewGroup } }
        if (model.me?.hasDirectory == true) item { InfoRow(Glyphs.At, "Найти по короткому имени", "Если человека ещё нет в контактах") { onClose(); model.pages.clear(); model.tab = AppModel.Tab.Contacts } }
        items(model.contacts.sortedWith(ByRank), { it.userId }) { member ->
            Row(Modifier.fillMaxWidth().clip(CardShape).clickable { onClose(); model.openChat(member.userId) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Avatar(member.displayName, member.userId, 42.dp)
                Name(member.displayName)
            }
        }
    }
}

/** В чате появился кто-то новый. Слова общие с iPhone. */
@Composable
private fun RoomChangeCard(model: AppModel, change: RoomChange, messages: List<ChatMessage>, onAccept: (List<String>) -> Unit, onExpel: (List<String>) -> Unit) {
    fun names(users: List<String>) = users.joinToString(", ") { if (it == model.me?.userId) "вы, с другого телефона" else model.name(it) }
    val users = when (change) { is RoomChange.Newcomers -> change.users; is RoomChange.Strangers -> change.users; RoomChange.Renamed -> emptyList() }
    LaunchedEffect(users) { users.forEach { if (model.member(it) == null) model.lookUp(it) } }
    Column(Modifier.fillMaxWidth().background(Theme.colors.panel, PanelShape).padding(16.dp), Arrangement.spacedBy(10.dp)) {
        @Composable fun title(icon: ImageVector, text: String) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, Modifier.size(22.dp), tint = if (change is RoomChange.Newcomers) Theme.colors.link else Theme.colors.warning)
            Text(text, fontWeight = FontWeight.SemiBold)
        }
        when (change) {
            is RoomChange.Newcomers -> {
                // Кто добавил, известно из строк в загруженной переписке.
                val hosts = users.mapNotNull { user -> messages.lastOrNull { user in (it.event as? GroupEvent.Added)?.users.orEmpty() }?.sender }.distinct()
                title(Glyphs.PersonAdd, "Новые в группе: ${names(users)}")
                Secondary((if (hosts.isEmpty()) "" else "Кто добавил: ${names(hosts)}. ") + "Они увидят следующие сообщения, прежние им не видны.")
                BigButton("Понятно", quiet = true) { onAccept(users) }
            }
            is RoomChange.Strangers -> {
                title(Glyphs.Warning, "В чате посторонний: ${names(users)}")
                Secondary("Это личный чат на двоих. Отправка и звонки остановлены, пока здесь есть кто-то ещё.")
                BigButton("Убрать из чата", danger = true) { onExpel(users) }
            }
            RoomChange.Renamed -> {
                title(Glyphs.Warning, "Личный чат стал группой")
                Secondary("Так бывает только при вмешательстве. Отправка и звонки остановлены. Расскажите администратору.")
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatScreen(model: AppModel, activity: MainActivity, roomId: String) {
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val still = LocalStill.current
    var timeline by remember { mutableStateOf<ChatTimeline?>(null) }
    var changed by remember { mutableStateOf(listOf<String>()) }
    /** Лишний человек в личном чате или новый в группе: до решения человека ничего не отправляется. */
    var change by remember { mutableStateOf<RoomChange?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var field by remember { mutableStateOf(model.drafts[roomId].orEmpty().let { TextFieldValue(it, TextRange(it.length)) }) }
    fun write(text: String) { field = TextFieldValue(text, TextRange(text.length)) }
    val draft = field.text
    /** Панель стикеров стоит на месте клавиатуры. */
    var hasPanel by remember { mutableStateOf(false) }
    var isSearching by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }
    var isAttaching by remember { mutableStateOf(false) }
    val pending = model.files.pending(roomId)
    val recording = model.recorder.active?.takeIf { it.room == roomId }
    val note = model.recorder.note(roomId)
    var shift by remember { mutableFloatStateOf(0f) }
    var replyTo by remember { mutableStateOf<ChatMessage?>(null) }
    var editing by remember { mutableStateOf<ChatMessage?>(null) }
    var toDelete by remember { mutableStateOf<ChatMessage?>(null) }
    val list = rememberLazyListState()
    /** Человек у конца переписки. Когда сообщения идут одно за другим, прокрутка к новому не успевает, и по месту в списке этого не понять. */
    var follows by remember { mutableStateOf(true) }
    /** Прокручивает к сообщению, а если его ещё нет в ленте, сначала догружает переписку. */
    val seeker = rememberCoroutineScope()
    var seek by remember { mutableStateOf<Job?>(null) }
    var isSeeking by remember { mutableStateOf(false) }
    var glowing by remember { mutableStateOf<String?>(null) }
    val pins = timeline?.pins?.collectAsState()?.value.orEmpty()
    var canPin by remember { mutableStateOf(false) }
    var isPickingContact by remember { mutableStateOf(false) }
    var topHeight by remember { mutableStateOf(90.dp) }
    var bottomHeight by remember { mutableStateOf(90.dp) }
    val messages = timeline?.messages?.collectAsState()?.value.orEmpty()
    val summary = model.chats.firstOrNull { roomId in it.rooms }
    val peerId = summary?.peerId
    /** Переписка вместе со звонками. */
    val isWhole = timeline?.isWhole?.collectAsState()?.value == true
    val history = model.calls.history
    val feed = remember(messages, history, peerId, isWhole) { if (peerId == null) messages else ChatMessage.withCalls(messages, history.filter { it.peer == peerId }, model.me?.userId.orEmpty(), isWhole) }
    val latest by rememberUpdatedState(feed)
    val peer = peerId?.let(model::member)
    /** Пишет тот, кого в контактах нет. */
    val stranger = peerId?.takeIf { peer == null && model.me?.hasDirectory == true }
    var isBlocking by remember { mutableStateOf(false) }
    var isActing by remember { mutableStateOf(false) }
    LaunchedEffect(stranger) { stranger?.let { model.lookUp(it) } }

    /** Проверки состава идут по очереди: начатая раньше не должна вернуть уже закрытую карточку. */
    val checking = remember { Mutex() }
    suspend fun review(open: ChatTimeline) = checking.withLock { change = open.change() }

    fun act(work: suspend (ChatTimeline) -> Unit) {
        val open = timeline ?: return
        model.scope.launch { try { work(open) } catch (e: CancellationException) { throw e } catch (e: MatrixError.RoomChanged) { change = e.change } catch (e: Exception) { error = e.message ?: "Не получилось. Попробуйте ещё раз." } }
    }
    fun jump(eventId: String) {
        val open = timeline ?: return
        seek?.cancel()
        seek = seeker.launch {
            try {
                if (latest.none { it.eventId == eventId }) isSeeking = true
                val isFound = try { open.locate(eventId) } finally { isSeeking = false }
                if (!isFound) { model.toast("Этого сообщения здесь больше нет"); return@launch }
                snapshotFlow { list.layoutInfo.totalItemsCount to latest }.first { (count, all) -> count == all.size && all.any { it.eventId == eventId } }
                val index = latest.asReversed().indexOfFirst { it.eventId == eventId }
                fun away() = list.layoutInfo.run { visibleItemsInfo.firstOrNull { it.index == index }?.let { ((viewportEndOffset - viewportStartOffset - it.size) / 2 - beforeContentPadding).coerceAtLeast(0) } }
                follows = false
                val near = away()
                if (near != null && !still) list.animateScrollToItem(index, -near)
                else { list.scrollToItem(index); away()?.let { list.scrollToItem(index, -it) } }
                glowing = eventId
                delay(1200)
            } catch (e: CancellationException) { throw e } catch (e: Exception) { error = "Сообщение не загрузилось. Проверьте интернет и попробуйте ещё раз." }
            finally { if (glowing == eventId) glowing = null }
        }
    }
    fun send() {
        val text = field.text.trim()
        val edit = editing?.eventId
        val hasFiles = pending.isNotEmpty() && edit == null
        if (timeline == null || if (hasFiles) pending.any { it.ready == null } else text.isEmpty()) return
        val reply = replyTo?.eventId
        act {
            try { if (edit != null) it.edit(edit, text) else if (hasFiles) model.files.send(it, text, reply) else it.send(text, reply) } catch (e: Exception) {
                if (edit == null && field.text.isEmpty() && e !is Attachments.PartlySent) write(text) // не ушло: текст возвращается в поле
                throw e
            }
        }
        write(""); editing = null; replyTo = null
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
    }

    fun sendSticker(name: StickerName) {
        val reply = replyTo?.eventId
        act { it.send(model.stickers.outgoing(name), null, reply) }
        replyTo = null
    }
    fun sendGif(gif: Gif) {
        val reply = replyTo?.eventId
        act { it.send(gif.body, reply) }
        replyTo = null
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
    }
    fun insert(emoji: String) {
        val at = field.selection
        field = TextFieldValue(field.text.replaceRange(at.min, at.max, emoji), TextRange(at.min + emoji.length))
    }
    fun erase() {
        val at = field.selection
        val from = if (!at.collapsed) at.min else if (at.min == 0) return else BreakIterator.getCharacterInstance().let { it.setText(field.text); it.preceding(at.min) } // эмодзи из нескольких знаков стирается целиком
        field = TextFieldValue(field.text.removeRange(from, at.max), TextRange(from))
    }
    val hasKeyboard = WindowInsets.isImeVisible
    LaunchedEffect(hasKeyboard) { if (hasKeyboard && !isSearching) hasPanel = false }
    BackHandler(hasPanel) { hasPanel = false; isSearching = false }

    fun listen(message: ChatMessage, part: Float?) {
        val media = message.media ?: return
        // Голосовые подряд слушают без лишних касаний.
        val next: () -> Unit = { latest.getOrNull(latest.indexOfFirst { it.id == message.id } + 1)?.takeIf { it.media?.isVoice == true }?.let { listen(it, 0f) } }
        if (part == null) model.player.toggle(media.address, next) { model.files.file(media) } else model.player.play(media.address, part, next) { model.files.file(media) }
    }
    fun sendVoice() {
        val reply = replyTo?.eventId
        act { model.recorder.send(it, roomId, reply) }
        replyTo = null
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
    }

    LaunchedEffect(roomId) {
        model.clearNotices(roomId)
        try {
            val matrix = model.connect().matrix
            // Сразу после запуска комната может ещё не загрузиться из базы.
            var attempt = 0
            while (timeline == null) try { timeline = matrix.chat(roomId).also { it.open() } } catch (e: MatrixError.NotReady) { if (++attempt == 20) throw e; delay(250) }
            changed = timeline?.changedIdentities().orEmpty()
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
    }
    LaunchedEffect(timeline, summary) {
        val open = timeline ?: return@LaunchedEffect
        canPin = open.canPin()
        try { review(open) } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w(AppModel.TAG, "состав чата", e) }
    }
    LaunchedEffect(timeline, model.handing) {
        val (room, card) = model.handing ?: return@LaunchedEffect
        if (timeline == null || room != roomId) return@LaunchedEffect
        model.handing = null
        act { it.send(card) }
    }
    LaunchedEffect(timeline, model.target) {
        val (room, eventId) = model.target ?: return@LaunchedEffect
        if (timeline == null || room != roomId && room !in summary?.rooms.orEmpty()) return@LaunchedEffect
        model.target = null
        jump(eventId)
    }
    DisposableEffect(roomId) { onDispose { model.recorder.keep(); model.player.stop(); timeline?.close(); if (editing == null) model.drafts[roomId] = field.text } }
    LaunchedEffect(messages.lastOrNull()?.id, model.permissionsChanged) { if (messages.isNotEmpty() && model.isOnScreen) timeline?.markRead() }

    val glass = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().layerBackdrop(glass).chatWall(model.look.pattern), Alignment.TopCenter) {
            val lines = feed.asReversed() // снизу вверх: новые сообщения всегда у поля ввода
            LazyColumn(Modifier.widthIn(max = 824.dp).fillMaxSize(), list, PaddingValues(12.dp, topHeight + 6.dp, 12.dp, bottomHeight + 4.dp), reverseLayout = true) {
                itemsIndexed(lines, { _, m -> m.id }) { i, message ->
                    val older = lines.getOrNull(i + 1)
                    val newer = lines.getOrNull(i - 1)
                    val startsDay = older == null || !sameDay(message.date, older.date)
                    // Сообщения одного человека подряд стоят плотнее.
                    val isFirst = startsDay || older.sender != message.sender || older.event != null
                    val isLast = newer == null || newer.event != null || newer.sender != message.sender || !sameDay(message.date, newer.date)
                    Column(if (still) Modifier.fillMaxWidth() else Modifier.fillMaxWidth().animateItem(fadeInSpec = tween(200), placementSpec = tween(200), fadeOutSpec = tween(150))) {
                        if (startsDay) Text(dayMark(message.date), Modifier.align(Alignment.CenterHorizontally).padding(top = 14.dp, bottom = 2.dp).background(Theme.colors.panel.copy(alpha = .85f), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 4.dp),
                            fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
                        if (message.event != null) {
                            Text(model.describe(message), Modifier.align(Alignment.CenterHorizontally).padding(top = 10.dp).background(Theme.colors.panel.copy(alpha = .85f), RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 5.dp),
                                color = Theme.colors.secondary, fontSize = 13.sp, lineHeight = 18.sp, textAlign = TextAlign.Center)
                            return@Column
                        }
                        Spacer(Modifier.height(if (isFirst) 10.dp else 3.dp))
                        if (message.call != null) {
                            CallBubble(message, message.call, isLast) { if (peer != null) activity.call(peer, message.call.isVideo) else peerId?.let { model.pages += Page.Profile(it) } }
                            return@Column
                        }
                        Bubble(model, message, showsSender = message.sender != peerId && isFirst, isLast = isLast, isGlowing = message.eventId != null && message.eventId == glowing,
                            isPinned = pins.any { it.eventId == message.eventId },
                            onPin = if (canPin) { on -> message.eventId?.let { id -> act { it.pin(id, on) } } } else null,
                            onQuote = ::jump,
                            onReact = { emoji -> message.eventId?.let { id -> act { it.react(id, emoji) } } },
                            onReply = { replyTo = message; editing = null },
                            onEdit = { editing = message; replyTo = null; write(message.text) },
                            onDelete = { toDelete = message },
                            onRetry = { act { it.retry(message.id) } },
                            onDiscard = { act { it.discard(message.id) } },
                            onListen = { part -> listen(message, part) })
                    }
                }
            }
            val nearTop by remember { derivedStateOf { list.layoutInfo.run { totalItemsCount > 0 && (visibleItemsInfo.lastOrNull()?.index ?: 0) >= totalItemsCount - 5 } } }
            LaunchedEffect(nearTop, messages.size) { if (nearTop) runCatching { timeline?.loadOlder() } }
            // Кто читает последние сообщения, видит и новые, даже если их пришло несколько сразу. Кто листает старые, остаётся на месте.
            LaunchedEffect(list) { list.interactionSource.interactions.collect { if (it is DragInteraction.Start) follows = false } }
            LaunchedEffect(list) { snapshotFlow { list.firstVisibleItemIndex == 0 && !list.isScrollInProgress }.collect { if (it) follows = true } }
            var newest by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(feed.lastOrNull()?.id) {
                val arrived = lines.indexOfFirst { it.id == newest }.coerceAtLeast(0)
                newest = lines.firstOrNull()?.id
                if (follows || lines.firstOrNull()?.isOwn == true || list.firstVisibleItemIndex <= arrived + 1) { follows = true; list.animateScrollToItem(0) }
            }
        }

        CompositionLocalProvider(LocalGlass provides glass) {
            EdgeFade(Theme.colors.wall, topHeight + 14.dp, isTop = true)
            Column(Modifier.align(Alignment.TopCenter).onSizeChanged { topHeight = with(density) { it.height.toDp() } }.statusBarsPadding().fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                if (!LocalWide.current) GlassAction(Glyphs.Back, "Назад", ink = Theme.colors.text) { model.openRoom = null }
                val title = summary?.let(model::title) ?: "Чат"
                val source = remember { MutableInteractionSource() }
                val depth = pressDepth(source)
                Box(Modifier.weight(1f), Alignment.Center) {
                    Row(Modifier.glass(CircleShape, pressed = { depth.value * .5f }).clickable(source, null, peer != null || stranger != null || summary?.isGroup == true, if (summary?.isGroup == true) "О группе" else "Действия в чате") { if (summary?.isGroup == true) model.pages += Page.Group(summary.id) else { keyboard?.hide(); isActing = true } }.heightIn(min = 48.dp).padding(start = 5.dp, end = 18.dp, top = 4.dp, bottom = 4.dp), Arrangement.spacedBy(9.dp), Alignment.CenterVertically) {
                        if (peerId != null) LiveAvatar(model, title, peerId, 38.dp, ring = Theme.colors.panel) else Avatar(title, roomId, 38.dp)
                        Column {
                            Name(title)
                            val seen = peer?.let { seenText(model, it.userId, isBrief = true) }
                            if (model.link != LinkState.Online) Small(if (model.link == LinkState.Offline) "нет сети" else "соединяемся…") else if (summary?.isGroup == true) Small(participants(summary.size)) else if (seen != null) Small(seen)
                        }
                    }
                }
                if (peer != null) Row(Modifier.glass(CircleShape)) {
                    IconAction(Glyphs.Video, "Видеозвонок", shape = CircleShape) { activity.call(peer, video = true) }
                    IconAction(Glyphs.Phone, "Позвонить", shape = CircleShape) { activity.call(peer) }
                } else if (stranger != null) Row(Modifier.glass(CircleShape)) { IconAction(Glyphs.PersonAdd, "Добавить в контакты", shape = CircleShape) { model.addContact(stranger) } }
            }
            if (pins.isNotEmpty()) PinBar(pins, canPin, ::jump) { id -> act { it.pin(id, false) } }
            if (isSeeking) Row(Modifier.glass(CircleShape).padding(start = 16.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Theme.colors.link, strokeWidth = 2.dp)
                Text("Ищем сообщение…", fontSize = 14.sp)
                IconAction(Glyphs.Close, "Не искать", glyph = 18.dp, shape = CircleShape, tint = Theme.colors.secondary) { seek?.cancel() }
            }
            }
            val isAway by remember { derivedStateOf { list.firstVisibleItemIndex > 4 } }
            if (isAway && recording == null) Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 836.dp).fillMaxWidth().padding(end = 14.dp, bottom = bottomHeight + 6.dp), Alignment.BottomEnd) {
                GlassAction(Glyphs.Down, "Вниз", ink = Theme.colors.text) { seek?.cancel(); seeker.launch { if (list.firstVisibleItemIndex > 30) list.scrollToItem(30); list.animateScrollToItem(0) } }
            }

            if (recording != null && !recording.isFree) Box(Modifier.align(Alignment.BottomCenter).widthIn(max = 836.dp).fillMaxWidth().padding(end = 15.dp, bottom = bottomHeight + 2.dp), Alignment.BottomEnd) { LockHint(Modifier) }
            Column(
                Modifier.align(Alignment.BottomCenter).widthIn(max = 836.dp).onSizeChanged { bottomHeight = with(density) { it.height.toDp() } }.navigationBarsPadding().imePadding().padding(horizontal = 10.dp, vertical = 8.dp),
                Arrangement.spacedBy(8.dp),
            ) {
                // Пока человек не ответил незнакомому, выбор у него перед глазами.
                if (stranger != null && messages.any { it.event == null } && messages.none { it.isOwn }) Column(Modifier.fillMaxWidth().background(Theme.colors.panel, PanelShape).padding(16.dp), Arrangement.spacedBy(10.dp)) {
                    Text("${model.name(stranger)} не в ваших контактах", fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BigButton("Добавить", Modifier.weight(1f)) { model.addContact(stranger) }
                        BigButton("Заблокировать", Modifier.weight(1.2f), quiet = true) { isBlocking = true }
                    }
                }
                change?.let { found ->
                    RoomChangeCard(model, found, messages, { users -> act { it.accept(users); review(it) } }, { users -> act { it.expel(users) } })
                }
                changed.firstOrNull()?.let { user ->
                    Column(Modifier.fillMaxWidth().background(Theme.colors.panel, PanelShape).padding(16.dp), Arrangement.spacedBy(10.dp)) {
                        Text("Ключ безопасности изменился: ${model.name(user)}", fontWeight = FontWeight.SemiBold)
                        Secondary("Отправка остановлена. Позвоните этому человеку обычным звонком и спросите, менял ли он телефон.")
                        BigButton("Да, это точно он", quiet = true) { model.act { it.matrix.acceptIdentity(user); changed = changed - user } }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Bottom) {
                    if (editing == null && recording == null && note == null) GlassAction(Glyphs.Attach, "Прикрепить фото, видео или файл", size = FIELD, ink = Theme.colors.text, enabled = pending.size < Attachments.LIMIT) { isAttaching = true }
                    Column(Modifier.weight(1f).glass(InputShape)) {
                        (editing ?: replyTo)?.let { context ->
                            Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 2.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                                Icon(if (editing != null) Glyphs.Edit else Glyphs.Reply, null, Modifier.size(20.dp), tint = Theme.colors.link)
                                Column(Modifier.weight(1f)) {
                                    Text(if (editing != null) "Изменить сообщение" else model.name(context.sender), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = Theme.colors.link)
                                    Text(context.summary(), color = Theme.colors.secondary, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                IconAction(Glyphs.Close, "Отменить", glyph = 18.dp, tint = Theme.colors.secondary) { if (editing != null) write(""); editing = null; replyTo = null }
                            }
                        }
                        if (pending.isNotEmpty() && editing == null) PendingRow(pending) { model.files.remove(roomId, it) }
                        Row(verticalAlignment = Alignment.Bottom) {
                            if (recording != null) RecordingLine(recording, { shift }, onCancel = model.recorder::cancel, onStop = model.recorder::keep)
                            else if (note != null && editing == null) NoteLine(model, note) { model.recorder.discard(roomId) }
                            else {
                            IconAction(if (hasPanel) Glyphs.Keyboard else Glyphs.Smile, if (hasPanel) "Клавиатура" else "Стикеры и эмодзи", size = FIELD, shape = CircleShape, tint = Theme.colors.text.copy(alpha = .7f)) {
                                isSearching = false
                                if (hasPanel) { hasPanel = false; focus.requestFocus(); keyboard?.show() } else { keyboard?.hide(); hasPanel = true }
                            }
                            val style = LocalTextStyle.current.copy(color = Theme.colors.text, fontSize = maxOf(16, model.look.textSize).sp, lineHeight = 1.35.em)
                            BasicTextField(field, { field = it }, Modifier.weight(1f).focusRequester(focus).heightIn(min = FIELD).padding(end = 6.dp, top = 11.dp, bottom = 11.dp), textStyle = style, maxLines = 6,
                                cursorBrush = SolidColor(Accent), keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences),
                                decorationBox = { inner -> Box { if (draft.isEmpty()) Text(if (pending.isNotEmpty()) "Подпись" else "Сообщение", style = style, color = Theme.colors.text.copy(alpha = .62f)); inner() } })
                            }
                            // Кнопка записи остаётся на месте, пока её держит палец.
                            if (editing == null && (recording != null && !recording.isFree || recording == null && note == null && draft.isBlank() && pending.isEmpty()))
                                MicButton(model, activity, roomId, enabled = timeline != null, onShift = { shift = it }, onSend = ::sendVoice)
                            else if (editing == null && (recording != null || note != null)) IconAction(Glyphs.Send, "Отправить голосовое", size = FIELD, glyph = 22.dp, inset = 4.dp, shape = CircleShape, fill = Deep, tint = Color.White, enabled = timeline != null) { model.player.stop(); sendVoice() }
                            else
                            IconAction(if (editing == null) Glyphs.Send else Glyphs.Check, "Отправить", size = FIELD, glyph = 22.dp, inset = 4.dp, shape = CircleShape, fill = Deep, tint = Color.White, enabled = timeline != null && if (pending.isNotEmpty() && editing == null) pending.all { it.ready != null } else draft.isNotBlank(), onClick = ::send)
                        }
                    }
                }
                if (hasPanel && recording == null && note == null) StickerPanel(model.stickers, hasStickers = editing == null && pending.isEmpty() && timeline != null, onSearch = { isSearching = it }, onEmoji = ::insert, onErase = ::erase, onSticker = ::sendSticker, onCatalog = if (model.me?.canStickers == true) { { model.pages += Page.Catalog } } else null,
                    gifs = model.gifs.takeIf { model.me?.canGifs == true }, onGif = ::sendGif)
            }
        }
    }
    if (isActing && peerId != null) ChatActions(model, summary?.id ?: roomId, peerId) { isActing = false }
    if (isBlocking && stranger != null) Block(model, stranger) { isBlocking = false }
    if (isAttaching) AttachSheet(activity, roomId, onContact = if (model.me?.hasDirectory == true) { { isPickingContact = true } } else null) { isAttaching = false }
    if (isPickingContact) ContactSheet(model, { isPickingContact = false }) { card ->
        val reply = replyTo?.eventId
        replyTo = null
        act { it.send(card, reply) }
    }
    toDelete?.let { m -> Confirm("Удалить сообщение у всех?", null, "Удалить у всех", { toDelete = null }) { act { model.delete(m, it) } } }
    error?.let { Notice(it) { error = null } }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
private fun Bubble(model: AppModel, message: ChatMessage, showsSender: Boolean, isLast: Boolean, onReact: (String) -> Unit, onReply: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit, onRetry: () -> Unit = {}, onDiscard: () -> Unit = {}, onListen: (Float?) -> Unit = {},
    isGlowing: Boolean = false, isPinned: Boolean = false, onPin: ((Boolean) -> Unit)? = null, onQuote: (String) -> Unit = {}) {
    val context = LocalContext.current
    val p = Theme.colors
    var hasMenu by remember { mutableStateOf(false) }
    val own = message.isOwn
    val media = message.media
    val stickers = model.stickers
    val sticker = media?.sticker
    val bigEmoji = remember(message.text, message.isContent) { if (media == null && message.isContent) BigEmoji.split(message.text) else null }
    val opensPack = sticker?.isShared == true && model.me?.canStickers == true
    /** Стикеры и крупные эмодзи лежат прямо на фоне чата. */
    val isLoose = sticker != null || bigEmoji != null
    var turn by remember { mutableIntStateOf(0) }
    var isReacting by remember { mutableStateOf(false) }
    if (isReacting) ReactionSheet(stickers, { isReacting = false }, onReact)
    val touch = remember { MutableInteractionSource() }
    val gif = message.gif
    val isPicture = gif != null || media?.kind == Media.Kind.Image || media?.kind == Media.Kind.Video
    /** Реакции и время стоят в одной нижней строке. У снимка без подписи и голосового время на своём месте, внутри. */
    val hasFoot = message.reactions.isNotEmpty() && (isLoose || message.text.isNotEmpty() || !isPicture && media?.isVoice != true)
    fun choose(action: () -> Unit): () -> Unit = { hasMenu = false; action() }
    val glow by animateColorAsState(if (isGlowing) Accent.copy(alpha = .28f) else Color.Transparent, tween(if (isGlowing) 150 else 500))
    val card = message.card
    Column(Modifier.fillMaxWidth().background(glow, RoundedCornerShape(18.dp)).padding(start = if (own) 48.dp else 0.dp, end = if (own) 0.dp else 48.dp), Arrangement.spacedBy(4.dp), if (own) Alignment.End else Alignment.Start) {
        Box {
            val shape = RoundedCornerShape(18.dp, 18.dp, if (own && isLast) 6.dp else 18.dp, if (!own && isLast) 6.dp else 18.dp)
            Column(
                Modifier.widthIn(max = 520.dp).then(if (isLoose) Modifier else Modifier.shadow(.6.dp, shape).background(if (own) p.bubbleOwn else p.panel, shape).clip(shape))
                    .combinedClickable(touch, if (isLoose) null else LocalIndication.current, onLongClickLabel = "Действия с сообщением", onLongClick = { hasMenu = message.eventId != null && message.isContent }, onClickLabel = if (opensPack) "Открыть набор" else if (isLoose) "Проиграть" else if (media?.isVoice == true) "Слушать" else if (media != null) "Открыть" else if (card != null) "Открыть профиль" else if (gif != null) "Проиграть" else null) {
                        if (opensPack) model.shownPack = sticker.pack
                        else if (isLoose) turn++
                        else if (media?.isVoice == true) onListen(null)
                        else if (gif != null) turn++
                        else if (card != null) model.openPerson(card.username, card.userId)
                        else if (media != null && message.eventId != null) if (isPicture) model.viewing = Viewing(media, model.name(message.sender), message.date) else model.openFile(media)
                    }
                    .padding(if (isLoose) PaddingValues(0.dp) else if (isPicture) PaddingValues(3.dp) else PaddingValues(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 6.dp)),
                Arrangement.spacedBy(5.dp), if (isLoose && own) Alignment.End else Alignment.Start,
            ) {
                if (showsSender && !own) Text(model.name(message.sender), fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = personColor(message.sender), modifier = if (isLoose) Modifier.background(p.panel, CircleShape).padding(horizontal = 10.dp, vertical = 3.dp) else if (isPicture) Modifier.padding(start = 9.dp, top = 4.dp) else Modifier)
                message.quote?.let { q ->
                    Column(Modifier.clip(RoundedCornerShape(10.dp)).background(if (isLoose) p.panel else p.highlight).combinedClickable(onClickLabel = "Перейти к сообщению", onLongClickLabel = "Действия с сообщением", onLongClick = { hasMenu = message.eventId != null && message.isContent }) { onQuote(q.eventId) }.padding(horizontal = 10.dp, vertical = 5.dp)) {
                        Text(q.sender?.let(model::name) ?: "Ответ", color = p.link, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
                        Text(q.text, fontSize = 13.sp, lineHeight = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (isLoose) {
                    if (bigEmoji != null) Box(Modifier.clearAndSetSemantics { text = AnnotatedString(message.text) }) { BigEmojiRow(stickers, bigEmoji, turn) }
                    else if (sticker != null) StickerPicture(model, sticker, media, turn)
                    val mark = @Composable { Box(Modifier.background(p.panel.copy(alpha = .85f), CircleShape).padding(horizontal = 8.dp, vertical = 2.dp)) { Mark(message) } }
                    if (hasFoot) Foot({ Reactions(model, message, true, onReact) }, mark) else mark()
                } else if (gif != null) GifPicture(model.gifs, gif, turn) { Mark(message, onPhoto = true) }
                else if (media != null) {
                    if (isPicture) MediaCover(model.files, message, media, if (message.text.isEmpty()) { { Mark(message, onPhoto = true) } } else null) else if (media.isVoice) VoiceLine(model, message, media, { onListen(null) }, onListen) { Mark(message) } else FileLine(model.files, message, media)
                }
                if (isLoose) {}
                else if (message.text.isNotEmpty() || media == null && gif == null) Box(if (isPicture) Modifier.widthIn(max = 300.dp).padding(start = 9.dp, end = 9.dp, bottom = 3.dp) else Modifier) {
                    if (hasFoot) Foot({ Reactions(model, message, false, onReact) }, { Mark(message) }) { if (card != null) CardLine(model, card) else Words(model, message, hasMark = false) } else if (card != null) Column { CardLine(model, card); Box(Modifier.align(Alignment.End)) { Mark(message) } } else Words(model, message)
                }
                else if (hasFoot) Foot({ Reactions(model, message, false, onReact) }, { Mark(message) })
                else if (!isPicture && media?.isVoice != true) Box(Modifier.align(Alignment.End)) { Mark(message) }
                if (message.reactions.isNotEmpty() && !hasFoot) Reactions(model, message, isLoose, onReact)
            }
            DropdownMenu(hasMenu, { hasMenu = false }, shape = RoundedCornerShape(18.dp)) {
                for (row in stickers.catalog.quickReactions.chunked(4)) Row(Modifier.padding(horizontal = 8.dp)) {
                    for (emoji in row) Box(Modifier.size(52.dp).clip(CircleShape).clickable(onClick = choose { onReact(emoji) }).semantics { contentDescription = emoji }, Alignment.Center) { EmojiFace(stickers, emoji, 34.dp) }
                }
                MenuItem(Glyphs.Smile, "Другая реакция", onClick = choose { isReacting = true })
                MenuItem(Glyphs.Reply, "Ответить", onClick = choose(onReply))
                if (media != null && sticker == null) {
                    if (model.files.canSave) MenuItem(Glyphs.Download, "Сохранить", onClick = choose { model.saveFile(media) })
                    MenuItem(Glyphs.Share, "Поделиться", onClick = choose { model.shareFile(media) })
                }
                if (onPin != null) MenuItem(Glyphs.Pin, if (isPinned) "Открепить" else "Закрепить", onClick = choose { onPin(!isPinned) })
                if (message.text.isNotEmpty()) MenuItem(Glyphs.Copy, if (card != null) "Скопировать @${card.username}" else "Скопировать", onClick = choose { context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Рядом", card?.let { "@" + it.username } ?: message.text)) })
                if (own) {
                    if (media == null && card == null && gif == null) MenuItem(Glyphs.Edit, "Изменить", onClick = choose(onEdit))
                    MenuItem(Glyphs.Trash, "Удалить у всех", Danger, choose(onDelete))
                }
            }
        }
        (message.status as? ChatMessage.Status.Failed)?.let {
            Text(it.reason, fontSize = 13.sp, lineHeight = 18.sp, color = Danger)
            Row {
                TextButton(onDiscard) { Text("Убрать", color = p.secondary) }
                TextButton(onRetry) { Text("Отправить ещё раз", color = p.link) }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Reactions(model: AppModel, message: ChatMessage, isLoose: Boolean, onReact: (String) -> Unit) {
    val p = Theme.colors
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (r in message.reactions) Row(
            Modifier.clip(CircleShape).background(if (r.isMine) Deep else if (isLoose) p.panel else p.highlight).clickable { onReact(r.emoji) }.padding(horizontal = 10.dp, vertical = 4.dp).clearAndSetSemantics { text = AnnotatedString(if (r.count > 1) "${r.emoji} ${r.count}" else r.emoji) },
            Arrangement.spacedBy(5.dp), Alignment.CenterVertically,
        ) {
            EmojiFace(model.stickers, r.emoji, 20.dp)
            if (r.count > 1) Text("${r.count}", color = if (r.isMine) Color.White else p.text, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** Низ сообщения: слева реакции, справа время. Пузырь расширяется, если под текстом им вдвоём тесно. */
@Composable
private fun Foot(left: @Composable () -> Unit, right: @Composable () -> Unit, body: @Composable () -> Unit = {}) = Layout(listOf(body, left, right)) { (bodies, lefts, rights), limits ->
    val loose = limits.copy(minWidth = 0, minHeight = 0)
    val gap = 10.dp.roundToPx()
    val mark = rights.first().measure(loose)
    val top = bodies.firstOrNull()?.measure(loose)
    val tags = lefts.first().measure(loose.copy(maxWidth = (loose.maxWidth - gap - mark.width).coerceAtLeast(0)))
    val width = maxOf(top?.width ?: 0, tags.width + gap + mark.width, limits.minWidth)
    val start = top?.let { it.height + 5.dp.roundToPx() } ?: 0
    val height = start + maxOf(tags.height, mark.height)
    layout(width, height) { top?.placeRelative(0, 0); tags.placeRelative(0, start); mark.placeRelative(width - mark.width, height - mark.height) }
}

/** Свой стикер играет из приложения, а из набора новее показывается присланная картинка. */
@Composable
private fun StickerPicture(model: AppModel, name: StickerName, media: Media?, turn: Int) {
    val known = model.stickers.catalog.find(name)
    val modifier = Modifier.size(176.dp).semantics { contentDescription = listOf("Стикер", model.stickers.title(name)).filter { it.isNotEmpty() }.joinToString(": ") }
    if (known != null) return StickerView(model.stickers, name, turn, modifier)
    var image by remember { mutableStateOf(media?.let(model.files::readyCover) ?: if (name.isShared) model.stickers.ready(name) else null) }
    LaunchedEffect(media) {
        if (image == null && name.isShared && model.stickers.packs.has(name)) image = model.stickers.picture(name) // набор уже на телефоне, ждать вложение незачем
        media?.let { model.files.cover(it) }?.let { image = it }
        // С сервера вложение уже стёрто, а в каталоге та же картинка ещё есть: номер в имени это её отпечаток.
        if (image == null && name.isShared && media != null && model.files.isGone(media)) image = model.stickers.picture(name)
    }
    Box(modifier, Alignment.Center) { if (image == null && media != null && model.files.isGone(media)) Small("Файл уже удалён с сервера"); image?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize()) } }
}

/**
 * Время стоит в последней строке справа, а если не помещается, на своей строке.
 * Место под него держит невидимый хвост из тех же знаков и неразрывных пробелов.
 */
@Composable
private fun Words(model: AppModel, message: ChatMessage, hasMark: Boolean = true) {
    val p = Theme.colors
    val size = model.look.textSize
    /** Короткие имена в тексте ведут в профиль. */
    val mentions = remember(message.text, message.isContent, model.me?.hasDirectory) { if (message.isContent && model.me?.hasDirectory == true) Mentions.find(message.text) else emptyList() }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    fun mentionAt(at: Offset) = layout?.let { l -> mentions.firstOrNull { m -> (m.start until m.end).any { l.getBoundingBox(it).contains(at) } } }
    val tap = if (mentions.isEmpty()) Modifier else Modifier.pointerInput(mentions) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val mention = mentionAt(down.position) ?: return@awaitEachGesture
            // Долгое нажатие остаётся сообщению: по нему открываются действия.
            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation() } ?: return@awaitEachGesture
            up.consume()
            model.openPerson(mention.username)
        }
    }
    val faint = if (message.isOwn) p.bubbleOwnDim else p.secondary
    val note = note(message)
    Box {
        Text(buildAnnotatedString {
            append(message.text)
            for (m in mentions) addStyle(SpanStyle(p.link, fontWeight = FontWeight.Medium), m.start, m.end)
            if (hasMark) append("\u2003")
            if (hasMark) withStyle(NoteStyle.toSpanStyle().copy(color = Color.Transparent)) { append(note + if (message.isOwn) "\u00a0".repeat(7) else "") }
        }, tap.clearAndSetSemantics {
            text = AnnotatedString(message.text)
            if (mentions.isNotEmpty()) customActions = mentions.map { m -> CustomAccessibilityAction("Открыть профиль @${m.username}") { model.openPerson(m.username); true } }
        }, onTextLayout = { layout = it }, color = if (message.isContent) p.text else faint, fontSize = size.sp, lineHeight = 1.35.em, fontStyle = if (message.isContent) null else FontStyle.Italic)
        if (hasMark) Box(Modifier.align(Alignment.BottomEnd)) { Mark(message) }
    }
}

/** Человек, которым поделились. Имя написал отправитель, поэтому рядом всегда стоит короткое. */
@Composable
private fun CardLine(model: AppModel, card: ContactCard) {
    val name = model.member(card.userId)?.displayName ?: card.name
    Row(Modifier.padding(vertical = 4.dp), Arrangement.spacedBy(11.dp), Alignment.CenterVertically) {
        Avatar(name, card.userId, 48.dp)
        Column {
            Name(name)
            Small("@" + card.username)
            Text("Открыть профиль", color = Theme.colors.link, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium)
        }
    }
}

/** Закреплённые сообщения: нажатие ведёт к показанному, а полоска переходит к предыдущему. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PinBar(pins: List<ChatMessage>, canUnpin: Boolean, onOpen: (String) -> Unit, onUnpin: (String) -> Unit) {
    var shown by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(pins.last().eventId) { shown = null } // закрепили новее: показываем его
    val at = pins.indexOfFirst { it.eventId == shown }.let { if (it < 0) pins.lastIndex else it }
    val pin = pins[at]
    var hasMenu by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(18.dp)
    Box(Modifier.widthIn(max = 804.dp)) {
        Row(Modifier.fillMaxWidth().glass(shape).clip(shape).combinedClickable(onClickLabel = "Перейти к сообщению", onLongClickLabel = if (canUnpin) "Открепить" else null, onLongClick = if (canUnpin) { { hasMenu = true } } else null) {
            pin.eventId?.let(onOpen)
            shown = pins[if (at == 0) pins.lastIndex else at - 1].eventId
        }.heightIn(min = 48.dp).padding(horizontal = 14.dp, vertical = 6.dp), Arrangement.spacedBy(11.dp), Alignment.CenterVertically) {
            Icon(Glyphs.Pin, null, Modifier.size(20.dp), tint = Theme.colors.link)
            Column(Modifier.weight(1f)) {
                Text("Закреплённое сообщение", color = Theme.colors.link, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(pin.summary().replace('\n', ' '), fontSize = 14.sp, lineHeight = 19.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (pins.size > 1) Text("${at + 1} из ${pins.size}", color = Theme.colors.secondary, fontSize = 13.sp, style = Tabular)
        }
        DropdownMenu(hasMenu, { hasMenu = false }, shape = RoundedCornerShape(18.dp)) { MenuItem(Glyphs.Pin, "Открепить") { hasMenu = false; pin.eventId?.let(onUnpin) } }
    }
}

private val NoteStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontFeatureSettings = "tnum")
private fun note(message: ChatMessage) = (if (message.isEdited) "изменено\u00a0" else "") + time(message.date)

/** Время и состояние отправки. */
@Composable
private fun Mark(message: ChatMessage, onPhoto: Boolean = false) {
    val p = Theme.colors
    val faint = if (onPhoto) Color.White else if (message.isOwn) p.bubbleOwnDim else p.secondary
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(note(message), color = faint, style = LocalTextStyle.current.merge(NoteStyle), maxLines = 1, softWrap = false)
        if (message.isOwn) {
            val (icon, label) = when (message.status) {
                ChatMessage.Status.Sending, is ChatMessage.Status.Uploading -> Glyphs.Clock to "Отправляется"
                ChatMessage.Status.Sent -> Glyphs.Check to "Отправлено"
                ChatMessage.Status.Read -> Glyphs.Checks to "Прочитано"
                is ChatMessage.Status.Failed -> Glyphs.Warning to "Не отправлено"
            }
            Icon(icon, label, Modifier.size(16.dp), tint = if (message.status is ChatMessage.Status.Failed) Danger else if (onPhoto || message.status == ChatMessage.Status.Sending || message.status is ChatMessage.Status.Uploading) faint else p.tick)
        }
    }
}

/** Что можно сделать в этом чате. Всё о самом человеке живёт в его профиле. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChatActions(model: AppModel, room: String, user: String, onClose: () -> Unit) = ModalBottomSheet(onClose, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
    val name = model.name(user)
    fun open(page: Page) { onClose(); model.pages += page }
    Column(Modifier.padding(horizontal = 8.dp).navigationBarsPadding().padding(bottom = 12.dp)) {
        Row(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            LiveAvatar(model, name, user, 48.dp)
            Column { Name(name); seenText(model, user)?.let { Small(it) } }
        }
        if (model.me?.hasDirectory == true) InfoRow(Glyphs.Share, "Поделиться контактом") { onClose(); model.shareContact(user) }
        InfoRow(Glyphs.Search, "Поиск по сообщениям") { open(Page.Find(room)) }
        InfoRow(Glyphs.Image, "Фото, видео и файлы") { open(Page.Media(room)) }
        InfoRow(Glyphs.People, "Перейти в профиль") { open(Page.Profile(user)) }
    }
}

private val InputShape = RoundedCornerShape(FIELD / 2)

/** Звонок в переписке: справа свой, слева чужой. Касание перезванивает. */
@Composable
private fun CallBubble(message: ChatMessage, call: CallHistoryItem, isLast: Boolean, onClick: () -> Unit) {
    val p = Theme.colors
    val own = message.isOwn
    val shape = RoundedCornerShape(18.dp, 18.dp, if (own && isLast) 6.dp else 18.dp, if (!own && isLast) 6.dp else 18.dp)
    Row(Modifier.fillMaxWidth(), if (own) Arrangement.End else Arrangement.Start) {
        Row(Modifier.shadow(.6.dp, shape).background(if (own) p.bubbleOwn else p.panel, shape).clip(shape).clickable(onClickLabel = "Перезвонить", role = Role.Button, onClick = onClick).padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f, fill = false)) {
                Text(message.text, color = if (call.isMissed) Danger else p.text, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    val faint = if (own) p.bubbleOwnDim else p.secondary
                    Icon(if (own) Glyphs.Outgoing else Glyphs.Incoming, null, Modifier.size(14.dp), tint = if (call.isMissed) Danger else faint)
                    Text(listOfNotNull(time(message.date), call.duration?.let(::duration)).joinToString(", "), color = faint, fontSize = 13.sp, lineHeight = 18.sp, style = Tabular)
                }
            }
            Box(Modifier.size(38.dp).background(p.link.copy(alpha = .12f), CircleShape), Alignment.Center) { Icon(if (call.isVideo) Glyphs.Video else Glyphs.Phone, null, Modifier.size(20.dp), tint = p.link) }
        }
    }
}

/** Пузырь для экрана «Оформление». */
@Composable
fun SampleBubble(model: AppModel, text: String, isOwn: Boolean, at: Long) =
    Bubble(model, ChatMessage(text, null, "", isOwn, text, at, isEdited = false, isContent = true, quote = null, reactions = emptyList(), status = ChatMessage.Status.Read), showsSender = false, isLast = true, {}, {}, {}, {})
