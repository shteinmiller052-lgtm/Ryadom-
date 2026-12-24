package app.ryadom.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import app.ryadom.AppModel
import app.ryadom.Page
import app.ryadom.core.Member
import app.ryadom.core.counted
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.Group
import app.ryadom.matrix.GroupEvent
import app.ryadom.matrix.GroupMember
import kotlinx.coroutines.CancellationException

fun participants(n: Int) = counted(n, "участник", "участника", "участников")

/** Служебная строка группы. Глаголов нет, потому что пол человека приложению неизвестен. Слова общие с iPhone. */
fun AppModel.describe(message: ChatMessage): String {
    fun names(users: List<String>) = users.joinToString(", ", transform = ::name)
    val who = name(message.sender)
    return when (val event = message.event) {
        null -> ""
        GroupEvent.Created -> "$who: группа создана"
        is GroupEvent.Added -> "${event.users.joinToString(", ") { if (it == me?.userId) "Вы" else name(it) }} теперь в группе"
        is GroupEvent.Left -> "${name(event.user)} больше не в группе"
        is GroupEvent.Renamed -> "$who: новое имя «${event.name}»"
        GroupEvent.Photo -> "$who: новое фото"
        is GroupEvent.Appointed -> "$who: ${names(event.users)} теперь администратор".let { if (event.users.size > 1) it + "ы" else it }
    }
}

/** Отметка у выбранного человека. */
@Composable
fun Mark(isOn: Boolean) = Box(Modifier.size(26.dp).clip(CircleShape).then(if (isOn) Modifier.background(Deep) else Modifier.border(1.5.dp, Theme.colors.secondary, CircleShape)), Alignment.Center) {
    if (isOn) Icon(Glyphs.Check, null, Modifier.size(18.dp), tint = Color.White)
}

private fun LazyListScope.people(all: List<Member>, chosen: Set<String>, onChange: (Set<String>) -> Unit) = items(all, { it.userId }) { member ->
    val isOn = member.userId in chosen
    Row(Modifier.fillMaxWidth().clip(CardShape).toggleable(isOn, role = Role.Checkbox) { onChange(if (it) chosen + member.userId else chosen - member.userId) }.padding(horizontal = 12.dp, vertical = 8.dp),
        Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Avatar(member.displayName, member.userId, 42.dp)
        Name(member.displayName, Modifier.weight(1f))
        Mark(isOn)
    }
}

/** Выбор людей и одна кнопка внизу, которую не закрывает клавиатура. */
@Composable
private fun Choosing(model: AppModel, title: String, action: String, isReady: Boolean, isBusy: Boolean, all: List<Member>, chosen: Set<String>, onChange: (Set<String>) -> Unit, onDone: () -> Unit, top: @Composable () -> Unit) = PageFrame(model, title) {
    var search by remember { mutableStateOf("") }
    val shown = all.sortedWith(ByName).filter { search.isBlank() || it.displayName.contains(search.trim(), ignoreCase = true) }
    Column(Modifier.column().fillMaxHeight().navigationBarsPadding().imePadding()) {
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(8.dp)) {
            item { top() }
            if (all.size > 7) item { SearchField(search, { search = it }, "Поиск", Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
            people(shown, chosen, onChange)
            if (all.isEmpty()) item { Empty(Glyphs.People, "Больше некого добавить", "Все ваши контакты уже здесь.") }
            else if (shown.isEmpty()) item { Empty(Glyphs.Search, "Ничего не нашлось", null) }
        }
        BigButton(if (isBusy) "Подождите…" else action, Modifier.padding(16.dp, 10.dp), enabled = isReady && !isBusy, onClick = onDone)
    }
}

@Composable
fun NewGroupScreen(model: AppModel) {
    var name by remember { mutableStateOf("") }
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var chosen by remember { mutableStateOf(setOf<String>()) }
    var isBusy by remember { mutableStateOf(false) }
    val pick = photoPicker { photo = it }
    Choosing(model, "Новая группа", if (chosen.isEmpty()) "Создать группу" else "Создать группу: ${participants(chosen.size + 1)}", name.isNotBlank() && chosen.isNotEmpty(), isBusy, model.contacts, chosen, { chosen = it }, {
        isBusy = true
        model.createGroup(name, chosen.toList(), photo).invokeOnCompletion { isBusy = false }
    }) {
        Column(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                val image = photo
                Box(Modifier.size(64.dp).clip(CircleShape).background(Theme.colors.highlight).clickable(role = Role.Button, onClick = pick).semantics { contentDescription = if (image == null) "Выбрать фото группы" else "Заменить фото группы" }, Alignment.Center) {
                    if (image != null) Image(image.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) else Icon(Glyphs.Camera, null, Modifier.size(26.dp), tint = Theme.colors.link)
                }
                BigField(name, { name = it.take(NAME_LIMIT) }, "Название группы", keyboard = KeyboardOptions(KeyboardCapitalization.Sentences), singleLine = true)
            }
            Small("Сообщения в группе зашифрованы, сервер их не видит. Название, фото и состав группы на сервере открыты.")
        }
    }
}

@Composable
fun AddPeopleScreen(model: AppModel, room: String) {
    val group by groupOf(model, room, 0)
    var chosen by remember { mutableStateOf(setOf<String>()) }
    var isBusy by remember { mutableStateOf(false) }
    val inside = group?.members?.map { it.userId }?.toSet()
    Choosing(model, "Добавить в группу", if (chosen.isEmpty()) "Добавить" else "Добавить: ${chosen.size}", chosen.isNotEmpty(), isBusy || inside == null, if (inside == null) emptyList() else model.contacts.filter { it.userId !in inside }, chosen, { chosen = it }, {
        isBusy = true
        model.addToGroup(room, chosen.toList()).invokeOnCompletion { isBusy = false }
    }) { Secondary("Новые люди увидят только то, что написано после их появления в группе.", Modifier.padding(horizontal = 4.dp, vertical = 8.dp)) }
}

/** Состав перечитывается после каждого действия и когда меняется число участников. */
@Composable
private fun groupOf(model: AppModel, room: String, version: Int): State<Group?> {
    val summary = model.chats.firstOrNull { room in it.rooms }
    return produceState(null, room, version, summary?.size) {
        try { value = model.connect().matrix.groups.load(room) } catch (e: CancellationException) { throw e } catch (e: Exception) { android.util.Log.w(AppModel.TAG, "группа", e) }
    }
}

@Composable
fun GroupScreen(model: AppModel, room: String) {
    val chat = model.chats.firstOrNull { room in it.rooms }
    var version by remember { mutableIntStateOf(0) }
    val group by groupOf(model, room, version)
    var isRenaming by remember { mutableStateOf(false) }
    var isLeaving by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<GroupMember?>(null) }
    var appointing by remember { mutableStateOf<GroupMember?>(null) }
    val title = chat?.title.orEmpty()
    fun act(work: suspend (app.ryadom.matrix.Groups) -> Unit) = model.inGroup(work).invokeOnCompletion { version++ }
    val pick = photoPicker { photo -> model.setGroupPhoto(room, photo) }
    val hasPhoto = photoOf(room, large = true) != null
    val people = group?.members.orEmpty()
    val me = model.me?.userId

    PageFrame(model, "Группа") {
        LazyColumn(Modifier.column().fillMaxHeight(), contentPadding = PaddingValues(8.dp, 0.dp, 8.dp, 24.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding())) {
            item {
                Column(Modifier.fillMaxWidth().padding(vertical = 22.dp), Arrangement.spacedBy(6.dp), Alignment.CenterHorizontally) {
                    Avatar(title, room, 120.dp)
                    Title(title)
                    Secondary(participants(chat?.size ?: people.size))
                }
            }
            if (group?.canEdit == true) item {
                InfoRow(Glyphs.Edit, "Изменить название") { isRenaming = true }
                InfoRow(Glyphs.Camera, if (hasPhoto) "Заменить фото" else "Выбрать фото", onClick = pick)
                if (hasPhoto) InfoRow(Glyphs.Trash, "Убрать фото", tint = Danger) { model.setGroupPhoto(room, null) }
            }
            if (group?.canAdd == true) item { InfoRow(Glyphs.Plus, "Добавить людей") { model.pages += Page.AddPeople(room) } }
            item {
                InfoRow(Glyphs.Image, "Фото, видео и файлы", "Всё, что присылали в этот чат") { model.pages += Page.Media(room) }
                InfoRow(Glyphs.Search, "Поиск по переписке", "Ищет на этом телефоне, сервер запроса не видит") { model.pages += Page.Find(room) }
            }
            item { SectionTitle("Участники") }
            if (group == null) item { Box(Modifier.fillMaxWidth().padding(24.dp), Alignment.Center) { CircularProgressIndicator(color = Accent) } }
            items(people.sortedWith(compareByDescending<GroupMember> { it.userId == me }.thenByDescending { it.isAdmin }.thenBy { model.name(it.userId) }), { it.userId }) { member ->
                val isMe = member.userId == me
                val canAct = !isMe && (group?.canRemove == true || group?.canAppoint == true && !member.isAdmin)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clip(CardShape).clickable(enabled = !isMe && (model.isMember(member.userId) || model.me?.hasDirectory == true)) { model.pages += Page.Profile(member.userId) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                        Avatar(model.name(member.userId), member.userId, 42.dp)
                        Column(Modifier.weight(1f)) {
                            Name(if (isMe) "${model.name(member.userId)} (вы)" else model.name(member.userId))
                            if (member.isAdmin) Small("администратор группы") else if (member.isInvited) Small("появится, когда телефон будет в сети")
                        }
                    }
                    if (canAct) Box {
                        var hasMenu by remember { mutableStateOf(false) }
                        IconAction(Glyphs.More, "Действия: ${model.name(member.userId)}", tint = Theme.colors.secondary) { hasMenu = true }
                        DropdownMenu(hasMenu, { hasMenu = false }, shape = RoundedCornerShape(18.dp)) {
                            if (group?.canAppoint == true && !member.isAdmin) MenuItem(Glyphs.Shield, "Сделать администратором") { hasMenu = false; appointing = member }
                            if (group?.canRemove == true) MenuItem(Glyphs.Trash, "Удалить из группы", Danger) { hasMenu = false; removing = member }
                        }
                    }
                }
            }
            item {
                Spacer(Modifier.height(12.dp))
                InfoRow(Glyphs.Exit, "Выйти из группы", tint = Danger) { if (group != null) isLeaving = true }
            }
        }
    }

    if (isRenaming) RenameGroup(title, { isRenaming = false }) { name -> act { it.rename(room, name) } }
    removing?.let { m -> Confirm("Удалить из группы: ${model.name(m.userId)}?", "Новых сообщений этот человек больше не увидит, а прежние останутся на его телефоне.", "Удалить", { removing = null }) { act { it.remove(room, m.userId) } } }
    appointing?.let { m -> Confirm("Сделать администратором: ${model.name(m.userId)}?", "Этот человек сможет добавлять и удалять людей, менять название и фото.", "Сделать", { appointing = null }) { act { it.appoint(room, m.userId) } } }
    if (isLeaving) {
        val others = people.filter { it.userId != me }
        val isLastAdmin = people.any { it.userId == me && it.isAdmin } && others.none { it.isAdmin }
        if (isLastAdmin && others.isNotEmpty()) Heir(model, others, { isLeaving = false }) { heir -> isLeaving = false; model.leaveGroup(room, heir) }
        else Confirm("Выйти из группы «$title»?", "Вы перестанете получать её сообщения. Вернуть вас сможет администратор группы.", "Выйти", { isLeaving = false }) { model.leaveGroup(room, null) }
    }
}

/** Единственный администратор уходит: кто-то должен его заменить. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Heir(model: AppModel, others: List<GroupMember>, onClose: () -> Unit, onChoose: (String) -> Unit) = ModalBottomSheet(onClose, containerColor = Theme.colors.canvas, shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)) {
    LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 24.dp)) {
        item {
            Column(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp), Arrangement.spacedBy(6.dp)) {
                Title("Кто будет администратором?")
                Secondary("Кроме вас группой никто не управляет. Выберите человека, и вы выйдете из группы.")
            }
        }
        items(others, { it.userId }) { m ->
            Row(Modifier.fillMaxWidth().clip(CardShape).clickable { onChoose(m.userId) }.padding(horizontal = 12.dp, vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Avatar(model.name(m.userId), m.userId, 42.dp)
                Name(model.name(m.userId))
            }
        }
    }
}

@Composable
private fun RenameGroup(current: String, onClose: () -> Unit, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(current) }
    AlertDialog(onClose, title = { Text("Название группы") }, shape = PanelShape,
        text = { BigField(name, { name = it.take(NAME_LIMIT) }, "Название", keyboard = KeyboardOptions(KeyboardCapitalization.Sentences), singleLine = true) },
        confirmButton = { TextButton({ onClose(); if (name.trim() != current) onSave(name) }, enabled = name.isNotBlank()) { Text("Сохранить", color = Theme.colors.link) } },
        dismissButton = { TextButton(onClose) { Text("Отмена", color = Theme.colors.link) } })
}
