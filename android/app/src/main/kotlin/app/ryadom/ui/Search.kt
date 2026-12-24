package app.ryadom.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.core.TextSearch
import app.ryadom.matrix.Archive
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.LinkState
import app.ryadom.matrix.Media
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** «в сети» или когда человек заходил. `null`, если сервер об этом не рассказывает. */
@Composable
fun seenText(model: AppModel, user: String, isBrief: Boolean = false): String? {
    DisposableEffect(user) { model.watch(user); onDispose { model.unwatch(user) } }
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) { while (true) { delay(20_000); now = Instant.now() } } // «5 минут назад» со временем меняется
    return if (model.link == LinkState.Online) model.seen[user]?.text(now, isBrief = isBrief) else null
}

/** Старая переписка чата или всех чатов, пока она нужна экрану. */
@Composable
private fun archiveOf(model: AppModel, room: String?, isNeeded: Boolean): Archive? {
    val archive by produceState<Archive?>(null, room, isNeeded) {
        if (!isNeeded) return@produceState
        val opened = try { model.connect().matrix.archive(model.chats.filter { room == null || room in it.rooms }.sortedByDescending { it.date }) } catch (e: CancellationException) { throw e } catch (_: Exception) { return@produceState }
        value = opened
        awaitDispose { value = null; model.scope.launch { opened.close() } }
    }
    return archive
}

/** Что нашлось по словам. */
class Hits(val rows: List<Archive.Found<List<IntRange>>>, val state: Archive.State, val onMore: () -> Unit) { val isEmpty get() = rows.isEmpty() && state == Archive.State.Complete }

/** Текст, который написал человек, и имя файла, который он прислал. Подписей вроде «Фотография» здесь нет: их придумало приложение. */
private fun ChatMessage.searchable(): String = listOfNotNull(media?.takeIf { it.kind == Media.Kind.File || it.kind == Media.Kind.Audio && !it.isVoice }?.name, text.ifEmpty { null }).joinToString(" · ")

/** Поиск по словам. `null`, пока набрано слишком мало. */
@Composable
fun findIn(model: AppModel, query: String, room: String?): Hits? {
    val search = remember(query) { TextSearch.of(query) }
    val archive = archiveOf(model, room, search != null)
    var limit by remember(query) { mutableIntStateOf(HITS) }
    var attempt by remember { mutableIntStateOf(0) }
    var hits by remember { mutableStateOf<Hits?>(null) }
    val isEmpty = search == null
    LaunchedEffect(archive, query, limit, attempt) {
        if (isEmpty) { hits = null; return@LaunchedEffect }
        val more: () -> Unit = { limit += HITS; attempt += 1 }
        hits = Hits(hits?.rows.orEmpty().filter { search!!.find(it.message.searchable()) != null }, Archive.State.Reading, more) // прежние строки, если подходят, не мигают
        if (archive == null) return@LaunchedEffect
        delay(500) // пока человек печатает, старое не читаем
        archive.look(limit) { search!!.find(it.searchable()) }.collect { hits = Hits(it.found, it.state, more) }
    }
    return if (isEmpty) null else hits ?: Hits(emptyList(), Archive.State.Reading) {}
}
private const val HITS = 200

fun LazyListScope.hitRows(model: AppModel, hits: Hits, hasChat: Boolean) {
    items(hits.rows, { "hit " + it.message.eventId }) { hit -> HitRow(model, hit, hasChat) }
    item { // без своего ключа: иначе список держался бы за эту строку, и найденное вставало бы выше экрана
        ReadingLine(hits.state, "Ищем в старых сообщениях…", "Искать дальше", hits.onMore)
    }
}

@Composable
private fun ReadingLine(state: Archive.State, note: String, more: String, onMore: () -> Unit) = when (state) {
    Archive.State.Reading -> Row(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.size(18.dp), color = Theme.colors.link, strokeWidth = 2.dp)
        Small(note)
    }
    Archive.State.Enough -> BigButton(more, Modifier.padding(12.dp), quiet = true, onClick = onMore)
    Archive.State.Stuck -> Column(Modifier.fillMaxWidth().padding(12.dp), Arrangement.spacedBy(10.dp)) {
        Small("Старые сообщения не загрузились. Проверьте интернет.")
        BigButton("Попробовать ещё раз", quiet = true, onClick = onMore)
    }
    Archive.State.Complete -> Unit
}

@Composable
private fun HitRow(model: AppModel, hit: Archive.Found<List<IntRange>>, hasChat: Boolean) {
    val message = hit.message
    val who = if (message.isOwn) "Вы" else model.name(message.sender)
    val keyboard = LocalSoftwareKeyboardController.current
    val ink = Theme.colors.link
    val (text, marks) = remember(message.searchable(), hit.value) { TextSearch.excerpt(message.searchable(), hit.value) }
    Row(
        Modifier.fillMaxWidth().clip(CardShape).clickable(onClickLabel = "Показать в чате") { keyboard?.hide(); model.openAt(hit.chat, message.eventId!!) }.padding(horizontal = 8.dp, vertical = 9.dp),
        Arrangement.spacedBy(12.dp),
    ) {
        if (hasChat) Avatar(model.title(hit.chat), hit.chat.peerId ?: hit.chat.id) else Avatar(who, message.sender, 42.dp)
        Column(Modifier.weight(1f), Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Name(if (hasChat) model.title(hit.chat) else who, Modifier.weight(1f))
                Small(brief(message.date), Modifier.padding(start = 8.dp))
            }
            // В общем поиске видно и чат, и кто писал. В личном чате чужое имя уже стоит строкой выше.
            val author = if (hasChat && (message.isOwn || hit.chat.isGroup)) "$who: " else ""
            Text(buildAnnotatedString {
                append(author)
                append(text)
                for (r in marks) addStyle(SpanStyle(ink, fontWeight = FontWeight.SemiBold), author.length + r.first, author.length + r.last + 1)
            }, color = Theme.colors.secondary, fontSize = 15.sp, lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Поиск внутри одного чата. */
@Composable
fun FindScreen(model: AppModel, room: String) {
    val search = model.searches[room].orEmpty()
    val hits = findIn(model, search, room)
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (search.isEmpty()) { delay(300); runCatching { focus.requestFocus() } } }
    PageFrame(model, "Поиск по переписке") {
        Column(Modifier.column().fillMaxHeight()) {
            SearchField(search, { model.searches[room] = it }, "Слова из сообщения", Modifier.padding(8.dp).focusRequester(focus))
            LazyColumn(Modifier.weight(1f).fillMaxWidth().imePadding(), contentPadding = PaddingValues(8.dp, 0.dp, 8.dp, 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
                if (hits == null) item { Small("Ищет на этом телефоне, сервер запроса не видит.", Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
                else if (hits.isEmpty) item { Empty(Glyphs.Search, "Ничего не нашли", "Попробуйте другое слово или только его часть.") }
                else hitRows(model, hits, hasChat = false)
            }
        }
    }
}

private enum class Shelf(val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val empty: String, val holds: (Media) -> Boolean) {
    Pictures("Фото и видео", Glyphs.Image, "Здесь появятся фото и видео из этого чата", { it.sticker == null && (it.kind == Media.Kind.Image || it.kind == Media.Kind.Video) }),
    Files("Файлы", Glyphs.File, "Здесь появятся файлы из этого чата", { it.kind == Media.Kind.File || it.kind == Media.Kind.Audio && !it.isVoice }),
    Voices("Голосовые", Glyphs.Mic, "Здесь появятся голосовые из этого чата", { it.isVoice }),
}

/** Все вложения чата. */
@Composable
fun MediaScreen(model: AppModel, room: String) {
    val archive = archiveOf(model, room, true)
    var shelf by remember { mutableStateOf(Shelf.Pictures) }
    PageFrame(model, "Фото, видео и файлы") {
        Column(Modifier.column().fillMaxHeight()) {
            Row(Modifier.fillMaxWidth().padding(8.dp).background(Theme.colors.highlight, RoundedCornerShape(14.dp)).padding(3.dp).selectableGroup(), Arrangement.spacedBy(3.dp)) {
                for (one in Shelf.entries) Box(
                    Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(if (one == shelf) Theme.colors.panel else Color.Transparent).selectable(one == shelf, role = Role.Tab) { shelf = one }.heightIn(min = 42.dp).padding(horizontal = 4.dp),
                    Alignment.Center,
                ) { Text(one.title, color = if (one == shelf) Theme.colors.text else Theme.colors.secondary, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center) }
            }
            key(shelf) { ShelfView(model, archive, shelf) }
        }
    }
    DisposableEffect(Unit) { onDispose { model.player.stop() } }
}

@Composable
private fun ShelfView(model: AppModel, archive: Archive?, shelf: Shelf) {
    var limit by remember { mutableIntStateOf(PORTION) }
    var attempt by remember { mutableIntStateOf(0) }
    var page by remember { mutableStateOf<Archive.Page<Media>?>(null) }
    LaunchedEffect(archive, limit, attempt) { archive?.look(limit) { m -> m.media?.takeIf(shelf.holds) }?.collect { page = it } }
    val found = page?.found.orEmpty()
    val state = page?.state ?: Archive.State.Reading
    val bottom = PaddingValues(8.dp, 0.dp, 8.dp, 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())
    /** Конец списка на экране: пора читать дальше. */
    val tail = @Composable {
        if (state == Archive.State.Enough) LaunchedEffect(limit) { page = Archive.Page(found, Archive.State.Reading); limit += PORTION }
        ReadingLine(if (state == Archive.State.Enough) Archive.State.Reading else state, "Смотрим старые сообщения…", "") { attempt++ }
    }
    if (found.isEmpty() && state == Archive.State.Complete) Empty(shelf.icon, shelf.empty, null)
    else if (shelf == Shelf.Pictures) {
        val months = remember(found) { found.groupBy { month(it.message.date) } }
        LazyVerticalGrid(GridCells.Fixed(3), Modifier.fillMaxSize(), contentPadding = bottom, horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            for ((title, all) in months) {
                item(title, { GridItemSpan(maxLineSpan) }) { SectionTitle(title) }
                items(all, { it.message.eventId!! }) { Tile(model, it) }
            }
            item(span = { GridItemSpan(maxLineSpan) }) { tail() }
        }
    } else LazyColumn(Modifier.fillMaxSize(), contentPadding = bottom) {
        items(found, { it.message.eventId!! }) { ThingRow(model, it) }
        item { tail() }
    }
}
private const val PORTION = 60

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Tile(model: AppModel, item: Archive.Found<Media>) = WithMenu(model, item) { onLong ->
    val media = item.value
    val files = model.files
    var image by remember { mutableStateOf(files.readyCover(media)) }
    LaunchedEffect(media.address) { files.cover(media)?.let { image = it } }
    val isVideo = media.kind == Media.Kind.Video
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(6.dp)).background(Theme.colors.highlight)
            .combinedClickable(onLongClickLabel = "Действия", onLongClick = onLong) { model.viewing = Viewing(media, model.name(item.message.sender), item.message.date) }
            .semantics { contentDescription = (if (isVideo) "Видео, " else "Фотография, ") + moment(item.message.date) },
        Alignment.Center,
    ) {
        val shown = image
        if (shown != null) Image(shown.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else if (files.isGone(media)) Text("Удалено с сервера", Modifier.padding(6.dp), color = Theme.colors.secondary, fontSize = 12.sp, lineHeight = 16.sp, textAlign = TextAlign.Center)
        else if (!isVideo) Icon(Glyphs.Image, null, Modifier.size(28.dp), tint = Theme.colors.secondary)
        if (isVideo) Row(Modifier.align(Alignment.BottomStart).padding(5.dp).background(Color(0x99000000), RoundedCornerShape(8.dp)).padding(start = 3.dp, end = 6.dp, top = 1.dp, bottom = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Glyphs.Play, null, Modifier.size(14.dp), tint = Color.White)
            if (media.duration > 0) Text(clock(media.duration), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}

/** Файл или голосовое: само вложение, кто прислал и когда. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ThingRow(model: AppModel, item: Archive.Found<Media>) = WithMenu(model, item) { onLong ->
    val media = item.value
    val message = item.message.copy(isOwn = false) // цвета списка, а не пузыря
    fun listen(part: Float?) { if (part == null) model.player.toggle(media.address, {}) { model.files.file(media) } else model.player.play(media.address, part, {}) { model.files.file(media) } }
    Column(Modifier.fillMaxWidth().clip(CardShape).combinedClickable(onLongClickLabel = "Действия", onLongClick = onLong) { if (media.isVoice) listen(null) else model.openFile(media) }.padding(horizontal = 12.dp, vertical = 6.dp)) {
        if (media.isVoice) VoiceLine(model, message, media, { listen(null) }, { listen(it) }) {} else FileLine(model.files, message, media)
        Small((if (item.message.isOwn) "Вы" else model.name(item.message.sender)) + ", " + moment(item.message.date), Modifier.padding(start = 58.dp))
    }
}

@Composable
private fun WithMenu(model: AppModel, item: Archive.Found<Media>, content: @Composable (onLong: () -> Unit) -> Unit) = Box {
    var hasMenu by remember { mutableStateOf(false) }
    content { hasMenu = true }
    DropdownMenu(hasMenu, { hasMenu = false }, shape = RoundedCornerShape(18.dp)) {
        MenuItem(Glyphs.Chat, "Показать в чате") { hasMenu = false; model.openAt(item.chat, item.message.eventId!!) }
        if (model.files.canSave) MenuItem(Glyphs.Download, "Сохранить") { hasMenu = false; model.saveFile(item.value) }
        MenuItem(Glyphs.Share, "Поделиться") { hasMenu = false; model.shareFile(item.value) }
    }
}
