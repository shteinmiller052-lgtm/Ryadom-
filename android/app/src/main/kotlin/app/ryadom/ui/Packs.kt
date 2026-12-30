package app.ryadom.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickMultipleVisualMedia
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.ryadom.AppModel
import app.ryadom.Page
import app.ryadom.core.GateError
import app.ryadom.core.StickerName
import app.ryadom.core.StickerPack
import app.ryadom.core.counted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private fun stickers(n: Int) = counted(n, "стикер", "стикера", "стикеров")
private val StickerPack.size get() = maxOf(count, stickers.size)
private const val STAYS = "Отправленные стикеры останутся в чатах."

/** Общий каталог: свои наборы, поиск и всё, что сделали другие. */
@Composable
fun CatalogScreen(model: AppModel) = PageFrame(model, "Каталог стикеров") {
    val packs = model.stickers.packs
    var query by rememberSaveable { mutableStateOf("") }
    var shown by remember { mutableStateOf<List<StickerPack>?>(null) }
    var next by remember { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    var turn by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { model.refreshPacks() }
    // Набор мог появиться или исчезнуть, пока был открыт другой экран.
    LaunchedEffect(query, turn, packs.own) {
        if (query.isNotEmpty()) delay(300)
        try { model.connect().gate.packs(query.trim(), "").let { shown = it.packs; next = it.next; problem = null } } catch (e: CancellationException) { throw e } catch (e: Exception) { problem = e.message ?: "Каталог не открылся." }
    }
    LazyColumn(Modifier.column().fillMaxHeight(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 32.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
        item { SearchField(query, { query = it }, Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
        if (query.isBlank()) {
            item { InfoRow(Glyphs.Plus, "Создать набор", "Из своих картинок, его увидят все") { model.pages += Page.EditPack(null) } }
            if (packs.own.isNotEmpty()) {
                item { SectionTitle("Мои наборы") }
                items(packs.own) { pack -> PackRow(model, pack) { if (pack.published) model.shownPack = pack.id else model.pages += Page.EditPack(pack.id) } }
            }
            item { SectionTitle("Все наборы") }
        }
        val list = shown
        if (problem != null) item { Empty(Glyphs.Warning, "Каталог не открылся", problem, "Повторить") { turn++ } }
        else if (list == null) item { Box(Modifier.fillMaxWidth().padding(40.dp), Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp) } }
        else if (list.isEmpty()) item { if (query.isBlank()) Empty(Glyphs.Smile, "Здесь пока пусто", "Сделайте первый набор: подойдут любые картинки.") else Empty(Glyphs.Search, "Ничего не нашлось", "Поиск идёт по названию набора.") }
        else {
            items(list) { pack -> PackRow(model, pack) { model.shownPack = pack.id } }
            if (next.isNotEmpty()) item(next) {
                val from = next
                LaunchedEffect(from) {
                    while (true) {
                        try { model.connect().gate.packs(query.trim(), from).let { page -> shown = (shown.orEmpty() + page.packs).distinctBy { it.id }; next = page.next }; break } catch (e: CancellationException) { throw e } catch (_: Exception) { delay(5000) }
                    }
                }
                Spacer(Modifier.height(48.dp))
            }
        }
    }
}

@Composable
private fun PackRow(model: AppModel, pack: StickerPack, onClick: () -> Unit) {
    val isAdded = model.stickers.packs.added.any { it.id == pack.id }
    var isBusy by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().clip(CardShape).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        if (pack.cover.isEmpty()) Box(Modifier.size(56.dp).background(Theme.colors.field, CardShape), Alignment.Center) { Icon(Glyphs.Image, null, tint = Theme.colors.secondary) }
        else StickerStill(model.stickers, StickerName(pack.id, pack.cover), Modifier.size(56.dp))
        Column(Modifier.weight(1f)) {
            Name(pack.title)
            Small(if (!pack.published) "Черновик, ${stickers(pack.size)}" else listOfNotNull(stickers(pack.size), if (pack.isMine) null else pack.author?.displayName).joinToString(", "))
        }
        if (!pack.published) Icon(Glyphs.Next, null, tint = Theme.colors.secondary)
        else if (isAdded) Icon(Glyphs.Check, "Уже у вас", Modifier.padding(12.dp), tint = Theme.colors.secondary)
        else IconAction(Glyphs.Plus, "Добавить себе", enabled = !isBusy) { isBusy = true; model.act { model.stickers.packs.add(pack.id, true) }.invokeOnCompletion { isBusy = false } }
    }
}

/** Набор целиком: открывается из каталога и касанием стикера в чате. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PackSheet(model: AppModel, id: String) {
    val packs = model.stickers.packs
    val near = packs.added.firstOrNull { it.id == id } ?: packs.own.firstOrNull { it.id == id }
    var far by remember { mutableStateOf<StickerPack?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    val close = { model.shownPack = null }
    LaunchedEffect(Unit) {
        try { far = model.connect().gate.pack(id) } catch (e: CancellationException) { throw e } catch (e: Exception) { problem = if (e is GateError && e.code == "not_found") "Набор убран из каталога." else e.message ?: "Набор не открылся." }
    }
    val pack = near ?: far
    fun act(work: suspend () -> Unit) { isBusy = true; model.act { work() }.invokeOnCompletion { isBusy = false } }
    ModalBottomSheet(close, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
        if (pack == null) Box(Modifier.fillMaxWidth().height(220.dp).padding(24.dp), Alignment.Center) { problem?.let { Secondary(it) } ?: CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp) }
        else Column(Modifier.padding(horizontal = 16.dp).navigationBarsPadding().padding(bottom = 12.dp), Arrangement.spacedBy(10.dp)) {
            Column {
                Title(pack.title)
                Small(listOfNotNull(stickers(pack.size), if (pack.isMine) "ваш набор" else pack.author?.displayName).joinToString(", "))
            }
            LazyVerticalGrid(GridCells.Adaptive(84.dp), Modifier.fillMaxWidth().heightIn(max = 340.dp)) { items(pack.names) { StickerStill(model.stickers, it, Modifier.aspectRatio(1f).padding(6.dp)) } }
            val isAdded = packs.added.any { it.id == id }
            if (pack.published) BigButton(if (isAdded) "Убрать из моих" else "Добавить себе", quiet = isAdded, enabled = !isBusy) { act { packs.add(id, !isAdded) } }
            Row {
                if (pack.isMine) TextButton({ close(); if (model.pages.lastOrNull() != Page.EditPack(id)) model.pages += Page.EditPack(id) }) { Text("Изменить", color = Theme.colors.link) }
                val canDelete = pack.canDelete || far?.canDelete == true
                if (canDelete) TextButton({ isDeleting = true }, enabled = !isBusy) { Text(if (pack.isMine) "Удалить набор" else "Убрать из каталога", color = Danger) }
            }
        }
    }
    if (isDeleting && pack != null) Confirm(if (pack.isMine) "Удалить набор «${pack.title}»?" else "Убрать набор «${pack.title}» из каталога?", "Он исчезнет у всех. $STAYS", if (pack.isMine) "Удалить" else "Убрать", { isDeleting = false }) { act { packs.delete(id); close() } }
}

/** Свой набор: название, картинки, публикация. Черновик хранит сервер, поэтому начатое не пропадает. */
@Composable
fun EditPackScreen(model: AppModel, start: String?) = PageFrame(model, if (start == null) "Новый набор" else "Мой набор") {
    val packs = model.stickers.packs
    var id by rememberSaveable { mutableStateOf(start) }
    val pack = packs.own.firstOrNull { it.id == id }
    var title by rememberSaveable { mutableStateOf(pack?.title.orEmpty()) }
    var isBusy by remember { mutableStateOf(false) }
    var isDeleting by remember { mutableStateOf(false) }
    val upload = id?.let { packs.uploads[it] }
    val isLoading = isBusy || upload != null
    fun act(work: suspend () -> Unit) { if (!isBusy) { isBusy = true; model.act { work() }.invokeOnCompletion { isBusy = false } } }
    fun picked(uris: List<Uri>) {
        if (uris.isNotEmpty()) act {
            val place = id ?: model.connect().gate.createPack(title.ifBlank { "Мой набор" }).id.also { id = it; if (title.isBlank()) title = "Мой набор"; packs.refresh() }
            packs.upload(place, uris)
        }
    }
    val launcher = rememberLauncherForActivityResult(PickMultipleVisualMedia(StickerPack.PICTURES), ::picked)
    // Название записывается само, когда человек уходит с экрана.
    val leave by rememberUpdatedState { val now = title.trim(); if (pack != null && now.isNotEmpty() && now != pack.title && model.me != null && packs.own.any { it.id == pack.id }) model.act { it.gate.editPack(pack.id, title = now); packs.refresh() } }
    DisposableEffect(Unit) { onDispose { leave() } }

    Column(Modifier.column().fillMaxHeight().navigationBarsPadding().imePadding()) {
        LazyVerticalGrid(GridCells.Adaptive(96.dp), Modifier.weight(1f), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    BigField(title, { title = it.take(StickerPack.TITLE) }, "Название набора", keyboard = KeyboardOptions(KeyboardCapitalization.Sentences), singleLine = true)
                    Small("Набор увидят все, кто есть в приложении. Каталог не зашифрован, поэтому личные снимки в него лучше не добавлять.")
                    if (upload != null) { Small("Загружаем ${upload.first + 1} из ${upload.second}"); LinearProgressIndicator({ upload.first.toFloat() / upload.second }, Modifier.fillMaxWidth()) }
                }
            }
            val names = pack?.names.orEmpty()
            itemsIndexed(names) { i, name ->
                var hasMenu by remember { mutableStateOf(false) }
                Box(Modifier.aspectRatio(1f).clip(CardShape).background(Theme.colors.field).clickable(enabled = !isLoading, role = Role.Button) { hasMenu = true }.semantics { contentDescription = "Картинка ${i + 1}" }, Alignment.Center) {
                    StickerStill(model.stickers, name, Modifier.fillMaxSize().padding(8.dp))
                    DropdownMenu(hasMenu, { hasMenu = false }, shape = RoundedCornerShape(18.dp)) {
                        if (i > 0) MenuItem(Glyphs.Up, "Поставить первой") { hasMenu = false; act { model.connect().gate.editPack(name.pack, order = (listOf(name) + (names - name)).map { it.id }); packs.refresh() } }
                        MenuItem(Glyphs.Trash, "Убрать", Danger) { hasMenu = false; act { model.connect().gate.removeSticker(name); packs.refresh() } }
                    }
                }
            }
            if (names.size < StickerPack.PICTURES) item {
                Column(Modifier.aspectRatio(1f).clip(CardShape).background(Theme.colors.highlight).clickable(enabled = !isLoading, role = Role.Button) { launcher.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) }, Arrangement.Center, Alignment.CenterHorizontally) {
                    Icon(Glyphs.Plus, null, tint = Theme.colors.link)
                    Text("Картинки", color = Theme.colors.link, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (pack != null) item(span = { GridItemSpan(maxLineSpan) }) { Row { TextButton({ isDeleting = true }, enabled = !isLoading) { Text("Удалить набор", color = Danger) } } }
        }
        if (pack?.published == true) BigButton("Готово", Modifier.padding(16.dp, 10.dp)) { model.pages.removeLastOrNull() }
        else BigButton(if (isLoading) "Подождите…" else "Опубликовать", Modifier.padding(16.dp, 10.dp), enabled = !isLoading && title.isNotBlank() && !pack?.stickers.isNullOrEmpty()) {
            act {
                model.connect().gate.editPack(checkNotNull(pack).id, title = title, published = true)
                packs.refresh()
                model.pages.removeLastOrNull()
                model.toast("Набор опубликован и уже в вашей панели")
            }
        }
    }
    if (isDeleting && pack != null) Confirm("Удалить набор «${pack.title}»?", if (pack.published) "Он исчезнет у всех. $STAYS" else null, "Удалить", { isDeleting = false }) { act { packs.delete(pack.id); model.pages.removeLastOrNull() } }
}
