package app.ryadom.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.SeekableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.AppModel.Stage
import app.ryadom.AppModel.Tab
import app.ryadom.MainActivity
import app.ryadom.Page
import app.ryadom.matrix.LinkState
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlin.math.abs
import kotlinx.coroutines.launch

/** Планшет или телефон на боку: слева список, справа чат. */
val LocalWide = staticCompositionLocalOf { false }

@Composable
fun Root(model: AppModel, activity: MainActivity) = RyadomTheme(model) {
    // Отчёт о прошлом сбое подождёт, пока идёт разговор: иначе он закрыл бы дорогу обратно в звонок.
    model.crash?.takeIf { model.calls.current == null }?.let { return@RyadomTheme CrashScreen(it, onOpen = model::leaveCrash) }
    UnderCallBar(model.calls) { Inside(model, activity) }
}

@Composable
private fun Inside(model: AppModel, activity: MainActivity) {
    if (model.isLocked && model.isSignedIn) {
        // Под замком переписка не рисуется совсем.
        Lock { activity.unlock { model.isLocked = false } }
    } else {
        AnimatedContent(model.stage, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "этап") { stage ->
            when (stage) {
                Stage.Launching -> Backdrop { Wordmark(44, Modifier.align(Alignment.Center)) }
                Stage.Main -> if (model.me?.needsName == true && !model.isNamedLater) AskName(model) else if (model.me?.username == "" && !model.isUsernameLater) AskUsername(model) else {
                    val missing = run { model.permissionsChanged; model.permissions.next() }
                    AnimatedContent(missing, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "разрешения") { kind ->
                        if (kind == null) Main(model, activity)
                        else PermissionScreen(kind, model.blocked == kind, onContinue = { activity.ask(kind) }, onSettings = { activity.openSettings(kind) }, onSkip = { model.permissions.answered(kind) })
                    }
                }
                else -> JoinFlow(model)
            }
        }
    }
    model.alert?.let { Notice(it) { model.alert = null } }
    model.refused?.let { kind ->
        AlertDialog({ model.refused = null }, title = { Text("Разрешите: ${kind.title.lowercase()}") }, text = { Text(kind.reason) }, shape = PanelShape,
            confirmButton = { TextButton({ model.refused = null; activity.openSettings(kind) }) { Text("Открыть настройки", color = Theme.colors.link) } },
            dismissButton = { TextButton({ model.refused = null }) { Text("Не сейчас", color = Theme.colors.link) } })
    }
}

@Composable
private fun Lock(unlock: () -> Unit) = Backdrop {
    Column(Modifier.align(Alignment.Center).widthIn(max = 420.dp).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Wordmark(44)
        Spacer(Modifier.height(28.dp))
        BigButton("Открыть", onClick = unlock)
    }
    LaunchedEffect(Unit) { unlock() }
}

/** Что показано поверх вкладок: чат и страницы над ним. */
private data class Layer(val depth: Int, val room: String?, val page: Page?) {
    companion object {
        fun of(room: String?, pages: List<Page>) = Layer(pages.size + if (room != null) 1 else 0, room.takeIf { pages.isEmpty() }, pages.lastOrNull())
    }
}

private fun AppModel.goBack() { if (pages.isNotEmpty()) pages.removeAt(pages.lastIndex) else openRoom = null }

/** Что откроется после «Назад». */
private fun AppModel.below() = when {
    pages.isNotEmpty() -> Layer.of(openRoom, pages.dropLast(1))
    openRoom != null -> Layer.of(null, emptyList())
    else -> null
}

/**
 * Экраны друг над другом. Верхний уводится вправо пальцем из любого места, как на iPhone: это нужно тем,
 * у кого внизу кнопки Android, а не жесты. Горизонтальные жесты внутри экрана (запись голосового, перемотка) важнее.
 */
@Composable
private fun Deck(layer: Layer, below: Layer?, goBack: () -> Unit, content: @Composable (Layer) -> Unit) {
    val still = LocalStill.current
    val state = remember { SeekableTransitionState(layer) }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val target by rememberUpdatedState(below)
    val current by rememberUpdatedState(layer)
    val back by rememberUpdatedState(goBack)
    LaunchedEffect(layer) { if (still) state.snapTo(layer) else if (state.currentState != layer || state.targetState != layer) state.animateTo(layer, tween(260, easing = FastOutSlowInEasing)) }
    rememberTransition(state, "экран").AnimatedContent(
        // Когда телефон занят, движения пальца теряются, и доходит только «отпустил» в другом месте.
        // Для сообщения под пальцем это касание, и вместо выхода из чата открывалось бы фото.
        Modifier.fillMaxSize().pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, PointerEventPass.Initial)
                var change = down
                while (change.pressed && (change.position - down.position).getDistance() <= viewConfiguration.touchSlop) change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                val moved = change.position - down.position
                if (change.pressed || moved.getDistance() <= viewConfiguration.touchSlop) return@awaitEachGesture
                change.consume()
                if (target != null && moved.x > size.width * .4f && moved.x > abs(moved.y) * 1.5f) back()
            }
        }.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val under = target ?: return@awaitEachGesture
                val top = current
                val start = awaitHorizontalTouchSlopOrCancellation(down.id) { change, over ->
                    val moved = change.position - down.position
                    if (over > 0 && moved.x > abs(moved.y) * 1.5f) change.consume()
                } ?: return@awaitEachGesture
                focus.clearFocus() // клавиатура закрыла бы список под чатом
                // Экран ещё въезжал: ставим его на место и ведём дальше за пальцем. Иначе движение досталось бы сообщению под пальцем.
                val ready = scope.launch { if (state.currentState != top) state.snapTo(top) }
                val speed = VelocityTracker()
                var part = 0f
                val isDone = horizontalDrag(start.id) { change ->
                    speed.addPosition(change.uptimeMillis, change.position)
                    change.consume()
                    part = ((change.position.x - start.position.x) / size.width).coerceIn(0f, 1f)
                    if (current == top) scope.launch { ready.join(); state.seekTo(part, under) }
                }
                if (current != top) return@awaitEachGesture // экран тем временем сменился сам
                val pace = speed.calculateVelocity().x
                val leaves = isDone && (pace > 800.dp.toPx() || part > .4f && pace > -200.dp.toPx())
                scope.launch {
                    ready.join()
                    if (leaves) { state.animateTo(under, tween((220 * (1 - part)).toInt().coerceAtLeast(80), easing = LinearOutSlowInEasing)); if (current == top) back() }
                    else state.animateTo(top, tween((220 * part).toInt().coerceAtLeast(80), easing = LinearOutSlowInEasing))
                }
            }
        },
        transitionSpec = {
            // Движение равномерное, чтобы экран шёл точно за пальцем; плавность кнопке «Назад» даёт animateTo.
            val isForward = targetState.depth >= initialState.depth
            val run = tween<IntOffset>(300, easing = LinearEasing)
            ContentTransform(slideInHorizontally(run) { if (isForward) it else -it / 4 }, slideOutHorizontally(run) { if (isForward) -it / 4 else it }, targetState.depth.toFloat(), null)
        },
    ) { shown -> content(shown) }
}

@Composable
private fun Main(model: AppModel, activity: MainActivity) = BoxWithConstraints(Modifier.fillMaxSize().background(Theme.colors.canvas)) {
    val full = maxWidth
    val isWide = full >= 700.dp
    BackHandler(model.pages.isNotEmpty() || model.openRoom != null || model.tab != Tab.Chats) { if (model.pages.isEmpty() && model.openRoom == null) model.tab = Tab.Chats else model.goBack() }
    val layer = Layer.of(model.openRoom, model.pages)
    CompositionLocalProvider(LocalWide provides isWide) {
        if (isWide) Row(Modifier.dropsKeyboard(layer.room == null)) {
            Box(Modifier.width(max(292.dp, full * .3f)).fillMaxHeight()) { Tabs(model, activity) }
            Box(Modifier.width(1.dp).fillMaxHeight().background(Theme.colors.line))
            Box(Modifier.weight(1f).fillMaxHeight()) {
                if (layer.depth > 0) Shown(model, activity, layer) else Box(Modifier.fillMaxSize().chatWall(model.look.pattern), Alignment.Center) {
                    Text("Выберите, кому написать", Modifier.background(Theme.colors.panel, CardShape).padding(horizontal = 16.dp, vertical = 8.dp), color = Theme.colors.secondary)
                }
            }
        } else {
            Box(Modifier.dropsKeyboard(layer.room == null)) { Deck(layer, model.below(), model::goBack) { shown -> if (shown.depth == 0) Tabs(model, activity) else Shown(model, activity, shown) } }
        }
    }
    model.shownPack?.let { key(it) { PackSheet(model, it) } }
    model.viewing?.let { key(it) { Viewer(model, it) } }
}

@Composable
private fun Shown(model: AppModel, activity: MainActivity, layer: Layer) {
    when (val page = layer.page) {
        null -> layer.room?.let { room -> key(room) { ChatScreen(model, activity, room) } }
        is Page.Profile -> ProfileScreen(model, activity, page.user)
        is Page.Group -> key(page) { GroupScreen(model, page.room) }
        is Page.Find -> key(page) { FindScreen(model, page.room) }
        is Page.Media -> key(page) { MediaScreen(model, page.room) }
        is Page.AddPeople -> AddPeopleScreen(model, page.room)
        Page.NewGroup -> NewGroupScreen(model)
        Page.Everyone -> EveryoneScreen(model)
        is Page.Safety -> SafetyScreen(model, page.user)
        is Page.Devices -> key(page) { DevicesScreen(model, page.member) }
        is Page.Remove -> key(page) { RemoveScreen(model, page.member) }
        Page.Catalog -> CatalogScreen(model)
        is Page.EditPack -> EditPackScreen(model, page.id)
        Page.MyProfile -> MyProfileScreen(model)
        Page.Notifications -> NotificationCheck(model, activity)
        Page.Appearance -> AppearanceScreen(model)
        Page.About -> AboutScreen(model)
        Page.Recovery -> RecoveryKeyScreen(model)
        Page.Share -> ShareScreen(model)
    }
}

@Composable
private fun Tabs(model: AppModel, activity: MainActivity) {
    val glass = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize()) {
        Backdrop(Modifier.layerBackdrop(glass)) {
            // Место под плавающей панелью, чтобы последний пункт списка не прятался за ней.
            val insets = WindowInsets.systemBars.asPaddingValues()
            val space = PaddingValues(start = 8.dp, end = 8.dp, top = insets.calculateTopPadding() + 4.dp, bottom = insets.calculateBottomPadding() + 100.dp)
            when (model.tab) {
                Tab.Chats -> ChatsScreen(model, activity, space)
                Tab.Calls -> CallsScreen(model, activity, space)
                Tab.Contacts -> ContactsScreen(model, activity, space)
                Tab.Settings -> SettingsScreen(model, activity, space)
            }
        }
        val bars = WindowInsets.systemBars.asPaddingValues()
        EdgeFade(Theme.colors.canvas, bars.calculateTopPadding() + 6.dp, isTop = true)
        EdgeFade(Theme.colors.canvas, bars.calculateBottomPadding() + 74.dp, isTop = false)
        CompositionLocalProvider(LocalGlass provides glass) {
            val tabs = listOf(GlassTab("Чаты", Glyphs.Chat, model.unread), GlassTab("Контакты", Glyphs.People, model.pendingClaims.size), GlassTab("Звонки", Glyphs.Phone, 0), GlassTab("Настройки", Glyphs.Settings, 0))
            val order = listOf(Tab.Chats, Tab.Contacts, Tab.Calls, Tab.Settings)
            GlassTabs(tabs, order.indexOf(model.tab), Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp).widthIn(max = 480.dp)) { model.tab = order[it] }
        }
    }
}

/** Заголовок вкладки и честное состояние связи. */
@Composable
fun Header(title: String, model: AppModel, extra: @Composable RowScope.() -> Unit = {}) =
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Title(title, Modifier.weight(1f))
        if (model.link != LinkState.Online) Small(if (model.link == LinkState.Offline) "Нет сети" else "Соединяемся…")
        extra()
    }

/** Страница поверх вкладок: стрелка назад, заголовок и содержимое на всю высоту. */
@Composable
fun PageFrame(model: AppModel, title: String, content: @Composable BoxScope.() -> Unit) = Column(Modifier.fillMaxSize().background(Theme.colors.canvas)) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().height(56.dp).padding(horizontal = 4.dp), Arrangement.spacedBy(4.dp), Alignment.CenterVertically) {
        IconAction(Glyphs.Back, "Назад", tint = Theme.colors.text) { model.pages.removeLastOrNull() }
        Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
    HorizontalDivider(color = Theme.colors.line)
    Box(Modifier.weight(1f).fillMaxWidth(), Alignment.TopCenter, content = content)
}
