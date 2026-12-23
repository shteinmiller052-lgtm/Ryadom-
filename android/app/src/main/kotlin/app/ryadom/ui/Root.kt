package app.ryadom.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.AppModel.Stage
import app.ryadom.AppModel.Tab
import app.ryadom.MainActivity
import app.ryadom.matrix.LinkState
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop

@Composable
fun Root(model: AppModel, activity: MainActivity) = RyadomTheme {
    if (model.isLocked && model.isSignedIn) {
        // Под замком переписка не рисуется совсем.
        Lock { activity.unlock { model.isLocked = false } }
    } else {
        AnimatedContent(model.stage, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "этап") { stage ->
            when (stage) {
                Stage.Launching -> Backdrop { Wordmark(44, Modifier.align(Alignment.Center)) }
                Stage.Main -> Main(model, activity)
                else -> JoinFlow(model)
            }
        }
        LaunchedEffect(model.stage) { if (model.stage == Stage.Main) activity.askForPermissions() }
    }
    model.alert?.let { AlertDialog({ model.alert = null }, { TextButton({ model.alert = null }) { Text("Понятно", fontSize = 17.sp) } }, text = { Text(it, fontSize = 18.sp) }) }
}

@Composable
private fun Lock(unlock: () -> Unit) = Backdrop {
    Column(Modifier.align(Alignment.Center).padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Wordmark(44)
        Spacer(Modifier.height(28.dp))
        BigButton("Открыть", onClick = unlock)
    }
    LaunchedEffect(Unit) { unlock() }
}

@Composable
private fun Main(model: AppModel, activity: MainActivity) {
    val room = model.openRoom
    BackHandler(room != null || model.settingsPath.isNotEmpty() && model.tab == Tab.Settings || model.tab != Tab.Contacts) {
        when {
            room != null -> model.openRoom = null
            model.tab == Tab.Settings && model.settingsPath.isNotEmpty() -> model.settingsPath.removeAt(model.settingsPath.lastIndex)
            else -> model.tab = Tab.Contacts
        }
    }
    if (room != null) return key(room) { ChatScreen(model, activity, room) }

    val glass = rememberLayerBackdrop()
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().layerBackdrop(glass)) {
            Backdrop {
                // Место под плавающей панелью, чтобы последний пункт списка не прятался за ней.
                val insets = WindowInsets.systemBars.asPaddingValues()
                val space = PaddingValues(start = 16.dp, end = 16.dp, top = insets.calculateTopPadding() + 12.dp, bottom = insets.calculateBottomPadding() + 108.dp)
                when (model.tab) {
                    Tab.Chats -> ChatsScreen(model, space)
                    Tab.Calls -> CallsScreen(model, activity, space)
                    Tab.Contacts -> ContactsScreen(model, activity, space)
                    Tab.Settings -> SettingsScreen(model, activity, space)
                }
            }
        }
        CompositionLocalProvider(LocalGlass provides glass) { TabBar(model, Modifier.align(Alignment.BottomCenter)) }
    }
}

@Composable
private fun TabBar(model: AppModel, modifier: Modifier) {
    Row(modifier.navigationBarsPadding().padding(horizontal = 14.dp, vertical = 10.dp).widthIn(max = 560.dp).glass(RoundedCornerShape(34.dp)).padding(6.dp)) {
        TabItem(model, Tab.Chats, "Чаты", Glyphs.Chat, model.unread)
        TabItem(model, Tab.Calls, "Звонки", Glyphs.Phone, 0)
        TabItem(model, Tab.Contacts, "Контакты", Glyphs.People, model.pendingClaims.size)
        TabItem(model, Tab.Settings, "Настройки", Icons.Filled.Settings, 0)
    }
}

@Composable
private fun RowScope.TabItem(model: AppModel, tab: Tab, title: String, icon: ImageVector, badge: Int) {
    val isSelected = model.tab == tab
    val color = if (isSelected) Theme.colors.accent else Theme.colors.text
    Column(
        Modifier.weight(1f).clip(RoundedCornerShape(28.dp)).clickable(role = Role.Tab) { model.tab = tab }.semantics { selected = isSelected }.heightIn(min = 60.dp).padding(vertical = 8.dp),
        Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        BadgedBox({ if (badge > 0) Badge { Text(if (badge > 99) "99+" else "$badge") } }) { Icon(icon, null, Modifier.size(27.dp), tint = color) }
        Text(title, color = color, fontSize = 13.sp, maxLines = 1, fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium)
    }
}

/** Заголовок вкладки и честное состояние связи. */
@Composable
fun Header(title: String, model: AppModel, extra: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Title(title)
            if (model.link == LinkState.Offline) Secondary("Нет связи с сервером") else if (model.link == LinkState.Connecting) Secondary("Соединяемся…")
        }
        extra()
    }
}
