package app.ryadom.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ryadom.AppModel
import app.ryadom.AppModel.Stage
import app.ryadom.core.Birthday
import app.ryadom.core.GateError
import app.ryadom.core.InviteLink
import app.ryadom.core.Username
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val LinkKeyboard = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)
@Composable fun bigCode() = LocalTextStyle.current.merge(fontSize = 40.sp, lineHeight = 48.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, fontFeatureSettings = "tnum")

/** Вход: ссылка → код → сверка цифр → администратор впускает. */
@Composable
fun JoinFlow(model: AppModel) = Backdrop {
    Column(
        Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp).verticalScroll(rememberScrollState()).systemBarsPadding().imePadding().padding(20.dp),
        Arrangement.spacedBy(20.dp),
    ) {
        Wordmark(32, Modifier.padding(top = 20.dp))
        when (model.stage) {
            Stage.Waiting -> Waiting(model)
            Stage.Rejected -> {
                Title("Войти не получилось")
                Text("Заявку отклонили, или приглашение устарело. Попросите прислать новое.")
                BigButton("Ввести другое приглашение") { model.restart() }
            }
            Stage.Revoked -> {
                Title("Доступ этого телефона отозван")
                Text("Переписка с него удалена. Если это ошибка, позвоните администратору и попросите новое приглашение.")
                BigButton("Понятно") { model.restart() }
            }
            Stage.NeedsRecovery -> Recovery(model)
            else -> model.invite?.let { EnterCode(model, it) } ?: PasteLink(model)
        }
    }
}

@Composable
private fun PasteLink(model: AppModel) {
    var text by remember { mutableStateOf("") }
    var isWrong by remember { mutableStateOf(false) }
    val context = LocalContext.current
    fun submit() { InviteLink.parse(text)?.let { model.invite = it } ?: run { isWrong = true } }
    Title("Чат только для своих")
    Text("Сюда попадают по личному приглашению. Откройте ссылку, которую вам прислали, или вставьте её здесь.")
    BigField(text, { text = it; isWrong = false }, "Ссылка-приглашение", keyboard = LinkKeyboard)
    if (isWrong) Problem("В этом тексте нет приглашения. Скопируйте ссылку целиком.")
    BigButton("Продолжить", enabled = text.isNotBlank(), onClick = ::submit)
    BigButton("Вставить скопированное", quiet = true) {
        val clip = context.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        submit()
    }
}

@Composable
private fun EnterCode(model: AppModel, invite: InviteLink) {
    var code by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf(Step.Code) }
    var name by remember { mutableStateOf("") }

    fun submit(birthday: Birthday? = null) {
        if (isBusy || code.length != 6) return
        isBusy = true
        error = null
        model.scope.launch { // не зависит от экрана: ответ сервера нельзя потерять при повороте телефона
            try { model.submit(invite, code, name, birthday) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                // Пока сервер о чём-то спрашивает, код подошёл, а приглашение ещё не израсходовано.
                when ((e as? GateError)?.code) {
                    "name_required" -> step = Step.Name
                    "birthday_required" -> step = Step.Birthday
                    "name_taken" -> { step = Step.Name; error = e.message }
                    else -> { error = e.message; if (step == Step.Code) code = "" }
                }
            }
            isBusy = false
        }
    }

    when (step) {
        Step.Name -> return EnterName(name, { name = it; error = null }, isBusy, error) { submit() }
        Step.Birthday -> return EnterBirthday(isBusy, error, ::submit)
        Step.Code -> Unit
    }
    val focus = remember { FocusRequester() }
    Title("Код из шести цифр")
    Text("Его называет тот, кто вас пригласил. Лучше всего по телефону.")
    BigField(code, { new -> code = new.filter { it in '0'..'9' }.take(6); if (code.length == 6) submit() }, "000000", Modifier.focusRequester(focus),
        KeyboardOptions(keyboardType = KeyboardType.NumberPassword), bigCode(), singleLine = true)
    error?.let { Problem(it) }
    BigButton(if (isBusy) "Проверяем…" else "Продолжить", enabled = code.length == 6 && !isBusy) { submit() }
    BigButton("Другое приглашение", quiet = true) { model.invite = null }
    LaunchedEffect(Unit) { focus.requestFocus() }
}

private enum class Step { Code, Name, Birthday }

@Composable
private fun EnterName(name: String, onChange: (String) -> Unit, isBusy: Boolean, error: String?, submit: () -> Unit) {
    val focus = remember { FocusRequester() }
    Title("Как вас называть?")
    Text("Имя или прозвище, под которым вас увидят остальные. Потом его можно сменить.")
    BigField(name, { onChange(it.take(NAME_LIMIT)) }, "Например, Нина", Modifier.focusRequester(focus), KeyboardOptions(KeyboardCapitalization.Words), singleLine = true)
    error?.let { Problem(it) }
    BigButton(if (isBusy) "Проверяем…" else "Продолжить", enabled = name.isNotBlank() && !isBusy, onClick = submit)
    LaunchedEffect(Unit) { focus.requestFocus() }
}

/** Старая версия приложения имени не спрашивала, и сервер назвал человека сам: спрашиваем сейчас. */
@Composable
fun AskName(model: AppModel) = Backdrop {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    Column(Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp).verticalScroll(rememberScrollState()).systemBarsPadding().imePadding().padding(20.dp), Arrangement.spacedBy(20.dp)) {
        Wordmark(32, Modifier.padding(top = 20.dp))
        EnterName(name, { name = it; error = null }, isBusy, error) {
            isBusy = true
            model.scope.launch {
                try { model.rename(name) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                isBusy = false
            }
        }
        BigButton("Не сейчас", quiet = true) { model.isNamedLater = true }
    }
}

/** Поле короткого имени с подсказками: общее для входа и профиля. */
@Composable
fun UsernameField(name: String, error: String?, modifier: Modifier = Modifier, onChange: (String) -> Unit) = Column(modifier, Arrangement.spacedBy(10.dp)) {
    BigField(name, { onChange(Username.clean(it).take(Username.LIMIT + 1)) }, "marti", prefix = "@",
        keyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii), singleLine = true)
    (error ?: Username.problem(name))?.let { Problem(it) } ?: Small("Латинские буквы, цифры и «_», от 4 до 32 знаков.")
}

/** По короткому имени человека находят те, кому он его назвал. */
@Composable
fun AskUsername(model: AppModel) = Backdrop {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    Column(Modifier.align(Alignment.TopCenter).widthIn(max = 560.dp).verticalScroll(rememberScrollState()).systemBarsPadding().imePadding().padding(20.dp), Arrangement.spacedBy(20.dp)) {
        Wordmark(32, Modifier.padding(top = 20.dp))
        Title("Придумайте короткое имя")
        Text("По нему вас найдут те, кому вы его назовёте. Общего списка людей нет ни у кого из участников.")
        UsernameField(name, error) { name = it; error = null }
        BigButton(if (isBusy) "Проверяем…" else "Продолжить", enabled = Username.isValid(name) && !isBusy) {
            isBusy = true
            model.scope.launch {
                try { model.chooseUsername(name) } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.message }
                isBusy = false
            }
        }
        BigButton("Не сейчас", quiet = true) { model.isUsernameLater = true }
    }
}

/** Столько знаков в имени принимает сервер. */
const val NAME_LIMIT = 40

@Composable
private fun EnterBirthday(isBusy: Boolean, error: String?, submit: (Birthday) -> Unit) {
    var day by remember { mutableStateOf("") }
    var month by remember { mutableStateOf<Int?>(null) }
    var year by remember { mutableStateOf("") }
    var isOpen by remember { mutableStateOf(false) }
    val number = KeyboardOptions(keyboardType = KeyboardType.Number)
    val isYearFine = year.isEmpty() || year.toIntOrNull()?.let { it in 1900..2100 } == true
    val birthday = month?.let { m -> day.toIntOrNull()?.let { Birthday.of(it, m, year.toIntOrNull()) } }?.takeIf { isYearFine }

    Title("Когда вас поздравлять?")
    Text("День рождения увидят только ваши контакты. Год можно не указывать.")
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        BigField(day, { new -> day = new.filter(Char::isDigit).take(2) }, "День", Modifier.weight(.8f), number, singleLine = true)
        Box(Modifier.weight(1.4f)) {
            BigButton(month?.let { Birthday.MONTHS[it - 1] } ?: "Месяц", quiet = true) { isOpen = true }
            DropdownMenu(isOpen, { isOpen = false }) {
                Birthday.MONTHS.forEachIndexed { i, name -> DropdownMenuItem({ Text(name) }, { month = i + 1; isOpen = false }) }
            }
        }
    }
    BigField(year, { new -> year = new.filter(Char::isDigit).take(4) }, "Год, если хотите", keyboard = number, singleLine = true)
    if (birthday == null && day.isNotEmpty() && month != null && (year.isEmpty() || year.length == 4)) Problem("Такой даты нет в календаре.")
    error?.let { Problem(it) }
    BigButton(if (isBusy) "Отправляем…" else "Готово", enabled = birthday != null && !isBusy) { birthday?.let(submit) }
}

@Composable
private fun Waiting(model: AppModel) {
    val request = model.request ?: return
    if (model.isEntering || request.isApproved) {
        Title("Почти готово")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            CircularProgressIndicator(Modifier.size(28.dp))
            Text(if (model.entryProblem == null) "Настраиваем шифрование. Обычно это занимает несколько секунд." else "Приложение само пробует ещё раз.")
        }
        model.entryProblem?.let { Problem(it) }
        return
    }
    Title("${request.displayName}, вас сейчас впустят")
    Text("Назовите эти цифры тому, кто вас пригласил. У него на экране должны быть такие же.")
    Text(request.pairingCode, Modifier.fillMaxWidth().card().padding(vertical = 26.dp).semantics { contentDescription = request.pairingCode.toList().joinToString(" ") },
        style = bigCode().copy(fontSize = 48.sp, lineHeight = 58.sp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        CircularProgressIndicator(Modifier.size(28.dp))
        Secondary(if (model.entryProblem == null) "Ждём решения. Приложение можно закрыть и вернуться позже." else "Приложение само пробует ещё раз.")
    }
    model.entryProblem?.let { Problem(it) }
    BigButton("Отменить заявку", quiet = true) { model.cancelRequest() }
}

@Composable
private fun Recovery(model: AppModel) {
    var key by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var isBusy by remember { mutableStateOf(false) }
    Title("Подтвердите новый телефон")
    Text("Введите ключ восстановления. Он есть на старом телефоне: Настройки, «Ключ восстановления». Без него никто не сможет писать на этот телефон.")
    BigField(key, { key = it; error = null }, "Ключ восстановления", keyboard = LinkKeyboard, style = TextStyle(fontSize = 17.sp, lineHeight = 25.sp, fontFamily = FontFamily.Monospace))
    error?.let { Problem(it) }
    BigButton(if (isBusy) "Проверяем…" else "Подтвердить", enabled = key.isNotBlank() && !isBusy) {
        isBusy = true
        model.scope.launch {
            try { model.restoreKeys(key) } catch (e: CancellationException) { throw e } catch (_: Exception) { error = "Ключ не подошёл. Проверьте каждый знак и интернет." }
            isBusy = false
        }
    }
}
