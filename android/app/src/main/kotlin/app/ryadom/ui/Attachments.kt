package app.ryadom.ui

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.net.Uri
import android.os.Build
import android.view.TextureView
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import app.ryadom.core.ContactCard
import app.ryadom.core.Username
import app.ryadom.AppModel
import app.ryadom.Attachments
import app.ryadom.MainActivity
import app.ryadom.Pending
import app.ryadom.Photos
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.MatrixError
import app.ryadom.matrix.Media
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Снимок или видео, открытые во весь экран. */
class Viewing(val media: Media, val sender: String, val date: Long)

private val Shade = Color(0x99000000)
private val Smoke = Color(0x59202A35)

fun fileSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes Б"
    bytes < 1L shl 20 -> "${(bytes + 512) / 1024} КБ"
    else -> String.format(Locale.forLanguageTag("ru-RU"), "%.1f МБ", bytes / 1048576.0)
}
fun clock(ms: Long): String = (ms / 1000).let { s -> if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60) }

/** Одна строка о сообщении: для ответа и списка чатов. */
fun ChatMessage.summary(): String = text.ifEmpty { when (media?.kind) { Media.Kind.Image -> media.sticker?.label ?: "Фотография"; Media.Kind.Video -> "Видео"; Media.Kind.Audio -> if (media.isVoice) "Голосовое сообщение" else media.name; null -> ""; else -> media.name } }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachSheet(activity: MainActivity, room: String, onContact: (() -> Unit)?, onClose: () -> Unit) = ModalBottomSheet(onClose, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
    Column(Modifier.padding(start = 8.dp, end = 8.dp, bottom = 24.dp)) {
        InfoRow(Glyphs.Image, "Фото или видео", "Из галереи, до ${Attachments.LIMIT} сразу") { onClose(); activity.pickMedia(room) }
        InfoRow(Glyphs.Camera, "Снять фото") { onClose(); activity.takePhoto(room) }
        InfoRow(Glyphs.File, "Файл", "Документ, архив или фото без сжатия, до 200 МБ") { onClose(); activity.pickFiles(room) }
        if (onContact != null) InfoRow(Glyphs.People, "Контакт", "Карточка человека, чтобы ему могли написать") { onClose(); onContact() }
    }
}

/** Чьим контактом поделиться. Человека без короткого имени по карточке не найти, поэтому его здесь нет. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContactSheet(model: AppModel, onClose: () -> Unit, onPick: (ContactCard) -> Unit) = ModalBottomSheet(onClose, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
    var search by remember { mutableStateOf("") }
    val cards = (model.contacts.sortedWith(ByRank).map { it.userId } + listOfNotNull(model.me?.userId)).mapNotNull(model::card)
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 24.dp)) {
        item { Title("Чьим контактом поделиться", Modifier.padding(start = 12.dp, bottom = 8.dp)) }
        if (cards.size > 7) item { SearchField(search, { search = it }, "Имя или @короткое_имя", Modifier.padding(8.dp)) }
        items(cards.filter { Username.matches(search, it.name, it.username) }, { it.userId }) { card ->
            Row(Modifier.fillMaxWidth().clip(CardShape).clickable { onClose(); onPick(card) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Avatar(card.name, card.userId, 42.dp)
                Column { Name(if (card.userId == model.me?.userId) "Ваш контакт" else card.name); Small("@" + card.username) }
            }
        }
        if (cards.isEmpty()) item { Secondary("Здесь появятся те, кто выбрал короткое имя.", Modifier.padding(12.dp)) }
    }
}

/** Выбранное, но ещё не отправленное. */
@Composable
fun PendingRow(items: List<Pending>, onRemove: (Pending) -> Unit) = Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, top = 10.dp), Arrangement.spacedBy(8.dp)) {
    for (item in items) Box(Modifier.size(84.dp).clip(RoundedCornerShape(14.dp)).background(Theme.colors.highlight)) {
        val cover = item.cover
        if (cover != null) Image(cover.asImageBitmap(), item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Column(Modifier.fillMaxSize().padding(8.dp), Arrangement.Bottom) {
            Icon(if (item.isVideo) Glyphs.Video else Glyphs.File, null, Modifier.size(22.dp), tint = Theme.colors.link)
            Text(item.name, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (item.ready == null) Box(Modifier.fillMaxSize().background(Color(0x66000000)).semantics { contentDescription = "Готовится" }, Alignment.Center) { Ring(item.part, 32.dp) }
        Box(Modifier.align(Alignment.TopEnd).size(40.dp).clickable(onClickLabel = "Убрать ${item.name}") { onRemove(item) }, Alignment.Center) {
            Icon(Glyphs.Close, "Убрать", Modifier.size(22.dp).background(Shade, CircleShape).padding(5.dp), tint = Color.White)
        }
    }
}

/** Ход работы. Пока доля неизвестна, кольцо крутится. */
@Composable
fun Ring(part: Float, size: androidx.compose.ui.unit.Dp, color: Color = Color.White) =
    if (part > 0f) CircularProgressIndicator({ part }, Modifier.size(size), color = color, trackColor = color.copy(alpha = .25f), strokeWidth = 3.dp)
    else CircularProgressIndicator(Modifier.size(size), color = color, strokeWidth = 3.dp)

/** Снимок или видео в пузыре. */
@Composable
fun MediaCover(files: Attachments, message: ChatMessage, media: Media, note: (@Composable () -> Unit)?) {
    // Отправленное получает новый адрес, поэтому прежняя картинка остаётся, пока не готова следующая.
    var image by remember { mutableStateOf(files.readyCover(media)) }
    LaunchedEffect(media) { files.cover(media)?.let { image = it } }
    val shown = image
    val ratio = (if (media.width > 0 && media.height > 0) media.width.toFloat() / media.height else shown?.let { it.width.toFloat() / it.height } ?: 1f).coerceIn(.72f, 1.9f)
    Box(Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(ratio).clip(RoundedCornerShape(15.dp)).background(Theme.colors.highlight).semantics { contentDescription = if (media.kind == Media.Kind.Video) "Видео" else "Фотография" }, Alignment.Center) {
        if (shown != null) Image(shown.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop, filterQuality = FilterQuality.Medium)
        else if (files.isGone(media)) Text("Удалено с сервера", Modifier.padding(12.dp), color = Theme.colors.secondary, fontSize = 13.sp, lineHeight = 18.sp)
        else if (media.kind == Media.Kind.Image) Icon(Glyphs.Image, null, Modifier.size(36.dp), tint = Theme.colors.secondary)
        val part = (message.status as? ChatMessage.Status.Uploading)?.part ?: files.loading[media.address]
        if (part != null || message.status == ChatMessage.Status.Sending) Box(Modifier.size(56.dp).background(Shade, CircleShape), Alignment.Center) { Ring(part ?: 0f, 40.dp) }
        else if (media.kind == Media.Kind.Video && (shown != null || !files.isGone(media))) Box(Modifier.size(56.dp).background(Shade, CircleShape), Alignment.Center) { Icon(Glyphs.Play, null, Modifier.size(28.dp), tint = Color.White) }
        if (media.kind == Media.Kind.Video && media.duration > 0) Text(clock(media.duration), Modifier.align(Alignment.TopStart).padding(8.dp).background(Shade, RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 2.dp), color = Color.White, fontSize = 12.sp, lineHeight = 16.sp)
        if (note != null) Box(Modifier.align(Alignment.BottomEnd).padding(7.dp).background(Shade, RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 2.dp)) { note() }
    }
}

@Composable
fun FileLine(files: Attachments, message: ChatMessage, media: Media) = Row(Modifier.padding(vertical = 3.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
    val part = (message.status as? ChatMessage.Status.Uploading)?.part ?: files.loading[media.address]
    Box(Modifier.size(46.dp).background(Deep, CircleShape), Alignment.Center) {
        if (part != null || message.status == ChatMessage.Status.Sending) Ring(part ?: 0f, 30.dp) else Icon(if (media.kind == Media.Kind.Audio) Glyphs.Play else Glyphs.File, null, Modifier.size(24.dp), tint = Color.White)
    }
    Column(Modifier.weight(1f, fill = false)) {
        Text(media.name, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.MiddleEllipsis)
        Text(if (files.isGone(media)) "Удалён с сервера" else fileSize(media.size), color = if (message.isOwn) Theme.colors.bubbleOwnDim else Theme.colors.secondary, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

/** Просмотр во весь экран поверх переписки. Файл лежит в закрытой папке приложения. */
@Composable
fun Viewer(model: AppModel, viewing: Viewing) {
    val media = viewing.media
    val close = { model.viewing = null }
    var file by remember { mutableStateOf<File?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var hasBars by remember { mutableStateOf(true) }
    val cover = remember { model.files.readyCover(media) }
    BackHandler(onBack = close)
    LaunchedEffect(Unit) { try { file = model.files.file(media) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = (e as? MatrixError.MediaGone)?.message ?: "Не получилось загрузить. Проверьте интернет и попробуйте ещё раз." } }
    LocalActivity.current?.window?.let { window ->
        DisposableEffect(Unit) {
            val bars = WindowCompat.getInsetsController(window, window.decorView)
            val before = bars.isAppearanceLightStatusBars to bars.isAppearanceLightNavigationBars
            bars.isAppearanceLightStatusBars = false
            bars.isAppearanceLightNavigationBars = false
            onDispose { bars.isAppearanceLightStatusBars = before.first; bars.isAppearanceLightNavigationBars = before.second }
        }
    }
    val glass = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize().background(Color.Black).pointerInput(Unit) { detectTapGestures { hasBars = !hasBars } }, Alignment.Center) {
        val ready = file
        Box(Modifier.fillMaxSize().layerBackdrop(glass).background(Color.Black), Alignment.Center) {
            when {
                ready == null -> {
                    if (cover != null) Image(cover.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    if (error == null) Box(Modifier.size(68.dp).background(Shade, CircleShape), Alignment.Center) { Ring(model.files.loading[media.address] ?: 0f, 48.dp) }
                }
                media.kind == Media.Kind.Video -> Movie(ready, hasBars, onTap = { hasBars = !hasBars }) { error = "Телефон не смог показать это видео. Попробуйте открыть его в другом приложении: «Поделиться»." }
                else -> Picture(ready, cover, onTap = { hasBars = !hasBars })
            }
        }
        if (hasBars) CompositionLocalProvider(LocalGlass provides glass) {
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().statusBarsPadding().padding(horizontal = 10.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                GlassAction(Glyphs.Back, "Закрыть", tint = Smoke, ink = Color.White, onClick = close)
                Column(Modifier.weight(1f).padding(start = 4.dp)) {
                    Name(viewing.sender, color = Color.White)
                    Text("${brief(viewing.date)}, ${time(viewing.date)}".takeUnless { brief(viewing.date) == time(viewing.date) } ?: time(viewing.date), color = Color.White.copy(alpha = .7f), fontSize = 13.sp, lineHeight = 18.sp)
                }
                if (model.files.canSave) GlassAction(Glyphs.Download, "Сохранить в галерею", tint = Smoke, ink = Color.White, enabled = ready != null) { model.saveFile(media) }
                GlassAction(Glyphs.Share, "Поделиться", tint = Smoke, ink = Color.White, enabled = ready != null) { model.shareFile(media) }
            }
        }
    }
    error?.let { Notice(it) { error = null; if (file == null) close() } }
}

@Composable
private fun Picture(file: File, cover: Bitmap?, onTap: () -> Unit) {
    val moving = remember(file) { Build.VERSION.SDK_INT >= 28 && file.extension.lowercase() in setOf("gif", "webp") }
    if (moving && Build.VERSION.SDK_INT >= 28) return AndroidView({ context ->
        ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            runCatching { ImageDecoder.decodeDrawable(ImageDecoder.createSource(file)) }.getOrNull()?.let { setImageDrawable(it); (it as? AnimatedImageDrawable)?.start() }
            setOnClickListener { onTap() }
        }
    }, Modifier.fillMaxSize())
    val image by produceState(cover, file) { runCatching { withContext(Dispatchers.IO) { Photos.decode(file.readBytes(), Attachments.PHOTO) } }.onSuccess { value = it } }
    var zoom by remember { mutableFloatStateOf(1f) }
    var shift by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    fun move(to: Offset) { val x = size.width * (zoom - 1) / 2; val y = size.height * (zoom - 1) / 2; shift = Offset(to.x.coerceIn(-x, x), to.y.coerceIn(-y, y)) }
    Box(Modifier.fillMaxSize().clipToBounds().onSizeChanged { size = it }
        .pointerInput(Unit) {
            detectTransformGestures { center, pan, scale, _ ->
                val before = zoom
                zoom = (zoom * scale).coerceIn(1f, 6f)
                // Точка между пальцами остаётся на месте.
                val middle = center - Offset(size.width / 2f, size.height / 2f)
                move((shift - middle) * (zoom / before) + middle + pan)
            }
        }
        .pointerInput(Unit) {
            detectTapGestures(onTap = { onTap() }, onDoubleTap = { point ->
                val middle = point - Offset(size.width / 2f, size.height / 2f)
                if (zoom > 1f) { zoom = 1f; shift = Offset.Zero } else { zoom = 2.5f; move(middle * -1.5f) }
            })
        }) {
        image?.let { Image(it.asImageBitmap(), "Фотография", Modifier.fillMaxSize().graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = shift.x; translationY = shift.y }, contentScale = ContentScale.Fit, filterQuality = FilterQuality.High) }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
private fun BoxScope.Movie(file: File, hasBars: Boolean, onTap: () -> Unit, onError: () -> Unit) {
    val context = LocalContext.current
    val failed by rememberUpdatedState(onError)
    var isPlaying by remember { mutableStateOf(true) }
    var length by remember { mutableIntStateOf(0) }
    var at by remember { mutableIntStateOf(0) }
    var ratio by remember { mutableFloatStateOf(0f) }
    val player = remember {
        ExoPlayer.Builder(context).setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setHandleAudioBecomingNoisy(true).build().apply { // вынули наушники: пауза, а не звук на весь вагон
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (duration > 0) length = duration.toInt()
                        if (state == Player.STATE_ENDED) { at = length; pause() }
                    }
                    override fun onPlayWhenReadyChanged(ready: Boolean, reason: Int) { isPlaying = ready }
                    override fun onVideoSizeChanged(size: VideoSize) { if (size.height > 0) ratio = size.width * size.pixelWidthHeightRatio / size.height }
                    override fun onPlayerError(e: PlaybackException) { android.util.Log.w(AppModel.TAG, "просмотр видео", e); failed() }
                })
                setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                prepare()
                playWhenReady = true
            }
    }
    DisposableEffect(Unit) { onDispose { player.release() } }
    LifecycleStartEffect(Unit) { onStopOrDispose { player.pause() } }
    AndroidView({ TextureView(it).also(player::setVideoTextureView) }, Modifier.align(Alignment.Center).then(if (ratio > 0f) Modifier.aspectRatio(ratio) else Modifier.fillMaxSize()))
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { onTap() } })
    LaunchedEffect(isPlaying) { while (isPlaying) { delay(200); at = player.currentPosition.toInt() } }
    // Экран не гаснет, пока идёт видео.
    val screen = LocalView.current
    DisposableEffect(isPlaying) { screen.keepScreenOn = isPlaying; onDispose { screen.keepScreenOn = false } }
    if (hasBars && length > 0) Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Shade).navigationBarsPadding().padding(horizontal = 8.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        IconAction(if (isPlaying) Glyphs.Pause else Glyphs.Play, if (isPlaying) "Пауза" else "Смотреть", tint = Color.White) {
            if (isPlaying) player.pause() else { if (player.playbackState == Player.STATE_ENDED) player.seekTo(0); player.play() }
        }
        Text(clock(at.toLong()), color = Color.White, fontSize = 13.sp)
        Slider(at.toFloat(), { at = it.toInt(); player.seekTo(at.toLong()) }, Modifier.weight(1f).semantics { contentDescription = "Перемотка" }, valueRange = 0f..length.toFloat(),
            colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Accent, inactiveTrackColor = Color.White.copy(alpha = .3f)))
        Text(clock(length.toLong()), color = Color.White, fontSize = 13.sp)
    }
}

/** Кому отправить то, чем поделились из другого приложения. */
@Composable
fun ShareScreen(model: AppModel) = PageFrame(model, "Кому отправить") {
    var search by remember { mutableStateOf("") }
    val people = model.contacts.sortedWith(ByRank).filter { search.isBlank() || it.displayName.contains(search.trim(), ignoreCase = true) }
    LazyColumn(Modifier.column().fillMaxHeight(), contentPadding = PaddingValues(8.dp)) {
        item {
            val what = model.shared
            Secondary(if (what?.card != null) "${what.card.body}. Карточка отправится сразу." else if (what?.text != null) "Текст можно будет поправить перед отправкой." else "Файлов: ${what?.files?.size ?: 0}. Перед отправкой их можно посмотреть.", Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        }
        if (model.contacts.size > 7) item { SearchField(search, { search = it }, "Поиск", Modifier.padding(8.dp)) }
        items(model.chats.filter { it.isGroup && (search.isBlank() || it.title.contains(search.trim(), ignoreCase = true)) }, { it.id }) { group ->
            Row(Modifier.fillMaxWidth().clip(CardShape).clickable { model.share(group.id) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Avatar(group.title, group.id, 42.dp)
                Column { Name(group.title); Small(participants(group.size)) }
            }
        }
        items(people, { it.userId }) { member ->
            Row(Modifier.fillMaxWidth().clip(CardShape).clickable { model.shareWith(member) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Avatar(member.displayName, member.userId, 42.dp)
                Name(member.displayName)
            }
        }
        if (model.contacts.isEmpty()) item { Empty(Glyphs.People, "Пока некому отправить", "Сначала пригласите близких на вкладке «Контакты».") }
    }
}

/** Короткое подтверждение, которое не надо закрывать. */
fun AppModel.toast(text: String) = Toast.makeText(app, text, Toast.LENGTH_SHORT).show()

fun AppModel.saveFile(media: Media) = withFile { if (files.canSave) toast(files.save(media)) }
fun AppModel.shareFile(media: Media) = withFile { app.startActivity(files.sendIntent(media).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
fun AppModel.openFile(media: Media) = withFile { app.startActivity(files.viewIntent(media).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }

private fun AppModel.withFile(work: suspend () -> Unit) = scope.launch {
    try { work() } catch (e: CancellationException) { throw e } catch (e: android.content.ActivityNotFoundException) {
        alert = "На телефоне нет приложения, которое открывает такие файлы."
    } catch (e: Exception) {
        android.util.Log.w(AppModel.TAG, "вложение", e)
        alert = (e as? MatrixError.MediaGone)?.message ?: "Не получилось. Проверьте интернет и свободное место на телефоне."
    }
}
