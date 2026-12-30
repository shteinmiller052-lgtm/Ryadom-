package app.ryadom.ui

import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridItemSpan
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.Gifs
import app.ryadom.core.Gif
import app.ryadom.core.GifsUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Картинка заполняет место целиком. Играет, только пока она на экране. */
@Composable
private fun Playing(picture: Drawable, isOn: Boolean, modifier: Modifier) {
    var frame by remember(picture) { mutableIntStateOf(0) }
    DisposableEffect(picture, isOn) {
        val main = Handler(Looper.getMainLooper())
        picture.callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) { frame++ }
            override fun scheduleDrawable(who: Drawable, what: Runnable, at: Long) { main.postAtTime(what, at) }
            override fun unscheduleDrawable(who: Drawable, what: Runnable) { main.removeCallbacks(what) }
        }
        if (isOn) (picture as? Animatable)?.start()
        onDispose { (picture as? Animatable)?.stop(); picture.callback = null }
    }
    Spacer(modifier.drawBehind {
        frame
        picture.setBounds(0, 0, size.width.toInt(), size.height.toInt())
        drawIntoCanvas { picture.draw(it.nativeCanvas) }
    })
}

/** `null`, пока картинка идёт. Каждый новый `turn` пробует ещё раз, если в прошлый не вышло. */
@Composable
private fun pictureOf(gifs: Gifs, gif: Gif, turn: Int): State<Result<Drawable>?> {
    val state = remember(gif) { mutableStateOf<Result<Drawable>?>(null) }
    LaunchedEffect(gif, turn) {
        if (state.value?.isSuccess == true) return@LaunchedEffect
        state.value = null
        state.value = try { Result.success(gifs.drawable(gif)) } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    }
    return state
}

/** Гифка в пузыре. При экономии заряда и без анимаций стоит, касание запускает её. */
@Composable
fun GifPicture(gifs: Gifs, gif: Gif, turn: Int, note: @Composable () -> Unit) {
    val picture by pictureOf(gifs, gif, turn)
    val isResting = isResting()
    val began = remember { turn }
    Box(Modifier.widthIn(max = 300.dp).fillMaxWidth().aspectRatio(gif.ratio.coerceIn(.6f, 2.4f)).clip(RoundedCornerShape(15.dp)).background(Theme.colors.highlight).semantics { contentDescription = "GIF" }, Alignment.Center) {
        val ready = picture?.getOrNull()
        if (ready != null) Playing(ready, !isResting || (turn - began) % 2 == 1, Modifier.fillMaxHeight().aspectRatio(gif.ratio, matchHeightConstraintsFirst = true))
        else if (picture != null) Secondary("Гифка не загрузилась", Modifier.padding(12.dp))
        else Ring(0f, 32.dp, Theme.colors.secondary)
        Box(Modifier.align(Alignment.BottomEnd).padding(7.dp).background(Shade, RoundedCornerShape(10.dp)).padding(horizontal = 7.dp, vertical = 2.dp)) { note() }
    }
}

/** Вкладка в панели стикеров. Подсказка в поиске и строка внизу такие, как требуют правила KLIPY. */
@Composable
fun GifGrid(gifs: Gifs, onSearch: (Boolean) -> Unit, onPick: (Gif) -> Unit) {
    var query by remember { mutableStateOf("") }
    var turn by remember { mutableIntStateOf(0) }
    val asked = query.trim().takeIf { it.length >= 2 }.orEmpty()
    var shelf by remember(asked) { mutableStateOf(if (asked.isEmpty()) gifs.popular else null) }
    var trouble by remember(asked) { mutableStateOf<String?>(null) }
    var isAsking by remember(asked) { mutableStateOf(false) }
    suspend fun more() {
        if (isAsking) return
        isAsking = true
        try { shelf = gifs.more(asked, shelf); trouble = null } catch (e: CancellationException) { throw e } catch (e: Exception) { trouble = (e as? GifsUnavailable)?.reason.orEmpty() } finally { isAsking = false }
    }
    LaunchedEffect(asked, turn) { if (shelf == null) { if (asked.isNotEmpty()) delay(500); more() } }
    DisposableEffect(Unit) { onDispose { onSearch(false) } }
    val still = isResting()
    Column(Modifier.fillMaxSize()) {
        SearchField(query, { query = it }, Modifier.padding(horizontal = 10.dp).onFocusChanged { onSearch(it.isFocused) }, hint = "Search KLIPY")
        val found = shelf
        Box(Modifier.weight(1f).fillMaxWidth().padding(top = 6.dp), Alignment.Center) {
            if (found == null && trouble != null) Column(horizontalAlignment = Alignment.CenterHorizontally) { Text("База гифок сейчас недоступна", color = Theme.colors.text, fontSize = 15.sp); if (trouble != "") Secondary(trouble!!); TextButton({ trouble = null; turn++ }) { Text("Повторить", color = Theme.colors.link) } }
            else if (found == null) CircularProgressIndicator(Modifier.size(28.dp), color = Theme.colors.link, strokeWidth = 2.5.dp)
            else if (found.gifs.isEmpty()) Secondary("Ничего не нашлось")
            else LazyVerticalStaggeredGrid(StaggeredGridCells.Adaptive(108.dp), Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 8.dp), verticalItemSpacing = 4.dp, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                items(found.gifs) { one ->
                    var again by remember { mutableIntStateOf(0) }
                    val picture by pictureOf(gifs, one.small, again)
                    Box(Modifier.fillMaxWidth().aspectRatio(one.small.ratio.coerceIn(.4f, 3f)).clip(RoundedCornerShape(10.dp)).background(Theme.colors.highlight).clickable(role = Role.Button) { if (picture?.isFailure == true) again++ else onPick(one.large) }
                        .semantics { contentDescription = one.title.ifEmpty { "GIF" } }, Alignment.Center) {
                        picture?.getOrNull()?.let { Playing(it, !still, Modifier.fillMaxSize()) }
                        if (picture?.isFailure == true) Icon(Glyphs.Warning, null, tint = Theme.colors.secondary)
                    }
                }
                if (found.hasNext) item("next ${found.page}", span = StaggeredGridItemSpan.FullLine) {
                    LaunchedEffect(turn) { more() }
                    Box(Modifier.fillMaxWidth().height(48.dp), Alignment.Center) { if (trouble != null) TextButton({ trouble = null; turn++ }) { Text("Повторить", color = Theme.colors.link) } }
                }
            }
        }
        Text("Powered by KLIPY", Modifier.align(Alignment.CenterHorizontally).padding(vertical = 3.dp), color = Theme.colors.secondary, fontSize = 11.sp, lineHeight = 14.sp)
    }
}
