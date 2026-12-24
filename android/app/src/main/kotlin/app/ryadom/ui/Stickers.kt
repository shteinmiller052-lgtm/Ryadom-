package app.ryadom.ui

import android.os.PowerManager
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import app.ryadom.Gifs
import app.ryadom.Stickers
import app.ryadom.core.Gif
import app.ryadom.core.StickerName
import app.ryadom.core.isShared
import com.airbnb.lottie.compose.LottieAnimation
import com.airbnb.lottie.compose.LottieCompositionSpec
import com.airbnb.lottie.compose.LottieConstants
import com.airbnb.lottie.compose.rememberLottieAnimatable
import com.airbnb.lottie.compose.rememberLottieComposition

/** Неподвижная картинка из приложения. */
@Composable
private fun Still(stickers: Stickers, path: String, modifier: Modifier) {
    var image by remember(path) { mutableStateOf(stickers.ready(path)) }
    LaunchedEffect(path) { if (image == null) image = stickers.picture(path) }
    image?.let { Image(it.asImageBitmap(), null, modifier, filterQuality = FilterQuality.Medium) } ?: Spacer(modifier)
}

/** Неподвижный стикер: из приложения или из набора, который сделал человек. */
@Composable
fun StickerStill(stickers: Stickers, name: StickerName, modifier: Modifier) {
    if (!name.isShared) return Still(stickers, Stickers.still(name), modifier)
    var image by remember(name) { mutableStateOf(stickers.ready(name)) }
    LaunchedEffect(name) { if (image == null) image = stickers.picture(name) }
    image?.let { Image(it.asImageBitmap(), null, modifier, filterQuality = FilterQuality.Medium) } ?: Spacer(modifier)
}

/** Экономия заряда или отключённые анимации: движение не показываем. */
@Composable
fun isResting(): Boolean {
    val context = LocalContext.current
    return LocalStill.current || remember { context.getSystemService(PowerManager::class.java).isPowerSaveMode }
}

/**
 * Анимация играет `loops` раз и замирает на кадре `rest`; каждый новый `turn` запускает её снова.
 * Merge paths нарочно не включены: с ними lottie-android теряет сердце у 💖, улыбку у 😊 и нос у 🤡.
 */
@Composable
private fun Alive(stickers: Stickers, motion: String, still: String, rest: Float, loops: Int, turn: Int, modifier: Modifier) {
    if (isResting()) return Still(stickers, still, modifier)
    val scene by rememberLottieComposition(LottieCompositionSpec.Asset(motion))
    val player = rememberLottieAnimatable()
    val ready = scene
    LaunchedEffect(ready, turn) {
        if (ready == null) return@LaunchedEffect
        player.animate(ready, iterations = loops)
        player.snapTo(ready, rest)
    }
    if (ready == null) Still(stickers, still, modifier) else LottieAnimation(ready, { player.progress }, modifier)
}

@Composable
fun StickerView(stickers: Stickers, name: StickerName, turn: Int, modifier: Modifier, loops: Int = 3) = if (name.isShared) StickerStill(stickers, name, modifier) else Alive(stickers, Stickers.motion(name), Stickers.still(name), 0f, loops, turn, modifier)

/** Крупные эмодзи вместо пузыря. */
@Composable
fun BigEmojiRow(stickers: Stickers, emoji: List<String>, turn: Int) = Row(Modifier.padding(vertical = 2.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
    val side = when (emoji.size) { 1 -> 112.dp; else -> 78.dp }
    for (e in emoji) {
        val file = stickers.catalog.animation(e)
        if (file != null) Alive(stickers, Stickers.motion(file), Stickers.still(file), stickers.rest(file), 1, turn, Modifier.size(side))
        else Text(e, fontSize = (side.value * .78f).sp, lineHeight = side.value.sp)
    }
}

/** Один эмодзи в едином стиле. Новых знаков в шрифте старого телефона может не быть, а картинка есть всегда. */
@Composable
fun EmojiFace(stickers: Stickers, emoji: String, size: Dp) {
    val file = stickers.catalog.animation(emoji)
    if (file != null) Still(stickers, Stickers.still(file), Modifier.size(size)) else Text(emoji, fontSize = (size.value * .84f).sp, lineHeight = size.value.sp)
}

private const val RECENT = "recent"
private const val EMOJI = "emoji"
private const val GIFS = "gifs"

/** Панель на месте клавиатуры: недавние, эмодзи и наборы стикеров. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StickerPanel(stickers: Stickers, hasStickers: Boolean, onSearch: (Boolean) -> Unit, onEmoji: (String) -> Unit, onErase: () -> Unit, onSticker: (StickerName) -> Unit, onCatalog: (() -> Unit)? = null, gifs: Gifs? = null, onGif: (Gif) -> Unit = {}) {
    val haptic = LocalHapticFeedback.current
    val catalog = stickers.catalog
    /** Наборы людей, добавленные из каталога. */
    val shared = stickers.packs.added
    // Порядок недавних не меняется под пальцем: новый виден, когда панель откроют снова.
    val recentEmoji = remember { stickers.recentEmoji }
    val recent = remember { stickers.recent }
    var tab by remember { mutableStateOf(if (recentEmoji.isEmpty() && recent.isEmpty()) EMOJI else RECENT) }
    var search by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<StickerName?>(null) }
    fun look(text: String?) { search = text; onSearch(text != null) }

    @Composable
    fun StickerCell(name: StickerName) = Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(16.dp)).combinedClickable(role = Role.Button, onLongClickLabel = "Посмотреть", onLongClick = { preview = name }) {
        haptic.performHapticFeedback(HapticFeedbackType.ContextClick); stickers.used(name); onSticker(name)
    }.semantics { contentDescription = "Стикер: " + stickers.title(name) }, Alignment.Center) { StickerStill(stickers, name, Modifier.fillMaxSize().padding(4.dp)) }

    Column(Modifier.fillMaxWidth().height(if (search != null) 216.dp else 316.dp).glass(RoundedCornerShape(28.dp))) {
        val query = search
        if (query != null) Row(Modifier.padding(start = 8.dp, top = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            SearchField(query, { search = it }, Modifier.weight(1f))
            IconAction(Glyphs.Close, "Закрыть поиск", shape = CircleShape, tint = Theme.colors.text) { look(null) }
        } else Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(2.dp), Alignment.CenterVertically) {
                TabCell("Недавние", tab == RECENT, { tab = RECENT }) { TabIcon(Glyphs.Clock) }
                TabCell("Эмодзи", tab == EMOJI, { tab = EMOJI }) { TabIcon(Glyphs.Smile) }
                if (hasStickers && gifs != null) TabCell("Гифки", tab == GIFS, { tab = GIFS }) { Text("GIF", color = Theme.colors.text, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                if (hasStickers) for (pack in catalog.packs) TabCell(pack.title, tab == pack.id, { tab = pack.id }) { Still(stickers, Stickers.still(StickerName(pack.id, pack.cover)), Modifier.size(36.dp)) }
                if (hasStickers) for (pack in shared) TabCell(pack.title, tab == pack.id, { tab = pack.id }) { StickerStill(stickers, StickerName(pack.id, pack.cover.ifEmpty { pack.stickers.firstOrNull()?.id.orEmpty() }), Modifier.size(36.dp)) }
            }
            if (tab == EMOJI || tab == RECENT) IconAction(Glyphs.Erase, "Стереть", size = 44.dp, shape = CircleShape, tint = Theme.colors.text, onClick = onErase)
            if (hasStickers && onCatalog != null) IconAction(Glyphs.Plus, "Каталог стикеров", size = 44.dp, shape = CircleShape, tint = Theme.colors.text, onClick = onCatalog)
            if (hasStickers) IconAction(Glyphs.Search, "Найти стикер", size = 44.dp, shape = CircleShape, tint = Theme.colors.text) { look("") }
        }
        val inside = PaddingValues(start = 8.dp, end = 8.dp, bottom = 12.dp)
        if (query != null) {
            val found = remember(query, shared) { if (query.isBlank()) catalog.packs.flatMap { p -> p.stickers.map { StickerName(p.id, it.id) } } else catalog.search(query) + shared.filter { it.title.contains(query.trim(), ignoreCase = true) }.flatMap { it.names } }
            if (found.isEmpty()) Secondary("Такого стикера пока нет", Modifier.padding(20.dp))
            else LazyVerticalGrid(GridCells.Adaptive(84.dp), Modifier.fillMaxSize(), contentPadding = inside) { items(found) { StickerCell(it) } }
        } else key(tab) {
            val pack = catalog.packs.firstOrNull { it.id == tab }
            val other = shared.firstOrNull { it.id == tab }
            when {
                tab == GIFS && gifs != null -> GifGrid(gifs, onSearch, onGif)
                other != null -> LazyVerticalGrid(GridCells.Adaptive(84.dp), Modifier.fillMaxSize(), contentPadding = inside) {
                    title(other.title)
                    items(other.names) { StickerCell(it) }
                }
                pack != null -> LazyVerticalGrid(GridCells.Adaptive(84.dp), Modifier.fillMaxSize(), contentPadding = inside) {
                    title(pack.title)
                    items(pack.stickers) { StickerCell(StickerName(pack.id, it.id)) }
                }
                tab == RECENT -> if (recentEmoji.isEmpty() && (recent.isEmpty() || !hasStickers)) Secondary("Здесь появится то, что вы отправляете чаще всего.", Modifier.padding(20.dp))
                else LazyVerticalGrid(GridCells.Adaptive(46.dp), Modifier.fillMaxSize(), contentPadding = inside) {
                    if (recentEmoji.isNotEmpty()) { title("Эмодзи"); items(recentEmoji) { EmojiCell(stickers, it, onEmoji) } }
                    if (recent.isNotEmpty() && hasStickers) { title("Стикеры"); items(recent, span = { GridItemSpan(minOf(2, maxLineSpan)) }) { StickerCell(it) } }
                }
                else -> EmojiGrid(stickers, inside, onEmoji)
            }
        }
    }
    preview?.let { name -> Dialog({ preview = null }) { Box(Modifier.clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null) { preview = null }) { StickerView(stickers, name, 0, Modifier.size(280.dp), LottieConstants.IterateForever) } } }
}

@Composable
private fun TabCell(title: String, isOn: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) =
    Box(Modifier.size(48.dp).clip(CircleShape).background(if (isOn) Theme.colors.highlight else Color.Transparent).clickable(role = Role.Tab, onClick = onClick).semantics { contentDescription = title; selected = isOn }, Alignment.Center) { content() }

@Composable private fun TabIcon(icon: ImageVector) = Icon(icon, null, Modifier.size(24.dp), tint = Theme.colors.text)

private fun LazyGridScope.title(text: String) = item(span = { GridItemSpan(maxLineSpan) }) { SectionTitle(text) }

@Composable
private fun EmojiCell(stickers: Stickers, e: String, onEmoji: (String) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Box(Modifier.aspectRatio(1f).clip(CircleShape).clickable(role = Role.Button) { haptic.performHapticFeedback(HapticFeedbackType.ContextClick); stickers.used(e); onEmoji(e) }.semantics { contentDescription = e }, Alignment.Center) { EmojiFace(stickers, e, 34.dp) }
}

@Composable
private fun EmojiGrid(stickers: Stickers, inside: PaddingValues, onEmoji: (String) -> Unit) = LazyVerticalGrid(GridCells.Adaptive(46.dp), Modifier.fillMaxSize(), contentPadding = inside) {
    for (group in stickers.catalog.emoji) { title(group.title); items(group.items) { EmojiCell(stickers, it.e, onEmoji) } }
}

/** Все эмодзи для реакции. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReactionSheet(stickers: Stickers, onClose: () -> Unit, onPick: (String) -> Unit) = ModalBottomSheet(onClose, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
    Box(Modifier.fillMaxWidth().height(420.dp)) { EmojiGrid(stickers, PaddingValues(start = 12.dp, end = 12.dp, bottom = 32.dp)) { onClose(); onPick(it) } }
}
