package app.ryadom

import android.app.Application
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import app.ryadom.core.ContactCard
import app.ryadom.core.*
import app.ryadom.ui.Viewing
import app.ryadom.ui.toast
import app.ryadom.matrix.ChatMessage
import app.ryadom.matrix.ChatTimeline
import app.ryadom.matrix.Groups
import app.ryadom.matrix.LinkState
import app.ryadom.matrix.MatrixError
import app.ryadom.matrix.MatrixSession
import java.security.SecureRandom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

class RyadomApplication : Application() {
    lateinit var model: AppModel
        private set

    override fun onCreate() {
        super.onCreate()
        val crashes = Crashes(this).also { it.start() }
        org.matrix.rustsdk.Android.init(this) // до первого обращения к Matrix
        model = AppModel(this, crashes)
        if (!crashes.isLooping) model.launch()
    }
}

/** Вход, который ещё не закончен. `isApproved`: ссылки и кода хватило, решения ждать не нужно. Переживает перезапуск приложения. */
@Serializable
data class JoinRequest(val server: String, val claimId: String, val displayName: String, val familyName: String, val key: String, val isApproved: Boolean = false) {
    val deviceKey get() = DeviceKey.import(key)
    val pairingCode get() = deviceKey?.let { PairingCode.make(claimId, it.publicKey) }.orEmpty()
}

class Services(val matrix: MatrixSession, val gate: GateClient)

/** Состояние приложения. Всё, что видит интерфейс, меняется на главном потоке. */
class AppModel(val app: RyadomApplication, val crashes: Crashes) {
    enum class Stage { Launching, Welcome, Waiting, Rejected, NeedsRecovery, Main, Revoked }
    enum class Tab { Chats, Calls, Contacts, Settings }

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + crashes.handler)
    val vault = Vault(app)
    val notices = Notices(app)
    val calls = CallCenter(this)
    val photos = Photos(vault) { connect().matrix }
    val files = Attachments(app, scope, { connect().matrix }, { stickers.catalog.find(it) != null }) { alert = it }
    val recorder = VoiceRecorder(app, scope, files) { alert = it }
    val updates = Updates(app, scope, { isVisible }) { alert = it }
    /** Снимок или видео поверх всего экрана. */
    var viewing by mutableStateOf<Viewing?>(null)
    /** То, чем поделились из другого приложения и для чего ещё не выбран человек. */
    var shared by mutableStateOf<Shared?>(null)
    /** Чат, для которого открыта галерея, и место для снимка с камеры. */
    var pickingFor: String? = null
    var newPhoto: Uri? = null
    /** Начатые, но не отправленные сообщения. */
    val drafts = mutableMapOf<String, String>()

    var stage by mutableStateOf(Stage.Launching)
        private set
    var request by mutableStateOf<JoinRequest?>(null)
        private set
    /** Заявку одобрили, телефон выполняет вход. */
    var isEntering by mutableStateOf(false)
        private set
    /** Почему вход пока не удался. Приложение само пробует ещё раз. */
    var entryProblem by mutableStateOf<String?>(null)
        private set
    var me by mutableStateOf<Me?>(null)
        private set
    var members by mutableStateOf(listOf<Member>())
        private set
    var chats by mutableStateOf(listOf<ChatSummary>())
        private set
    var link by mutableStateOf(LinkState.Connecting)
        private set
    var pendingClaims by mutableStateOf(listOf<PendingClaim>())
        private set
    /** Имя ещё не выбрано, но человек попросил спросить позже. */
    var isNamedLater by mutableStateOf(false)
    private var laterSetting by mutableStateOf(app.getSharedPreferences("settings", 0).getBoolean("usernameLater", false))
    /** Короткое имя предлагаем один раз, потом его можно выбрать в профиле. */
    var isUsernameLater: Boolean
        get() = laterSetting
        set(on) { laterSetting = on; settings.edit().putBoolean("usernameLater", on).apply() }
    var isLocked by mutableStateOf(false)
    /** Меняется после каждого ответа на системный вопрос, чтобы экраны перечитали разрешения. */
    var permissionsChanged by mutableStateOf(0)
    var invite by mutableStateOf<InviteLink?>(null)
    var alert by mutableStateOf<String?>(null)
    /** Без этого разрешения не вышло позвонить или снять: предложить настройки. */
    var refused by mutableStateOf<Permissions.Kind?>(null)
    /** Телефон сейчас спрашивает об этом разрешении. */
    var asking: Permissions.Kind? = null
    /** Об этом разрешении телефон больше не спрашивает: только настройки. */
    var blocked by mutableStateOf<Permissions.Kind?>(null)
    var tab by mutableStateOf(Tab.Chats)
    var openRoom by mutableStateOf<String?>(null)
    /** Экраны поверх вкладок и чата: профиль, настройки. На планшете они открываются справа. */
    val pages = mutableStateListOf<Page>()

    private val settings = app.getSharedPreferences("settings", 0)
    val permissions = Permissions(app, settings)
    val player = VoicePlayer(app, scope, settings) { alert = it }
    val stickers = Stickers(app, settings, Packs(app, scope) { connect().gate })
    val gifs = Gifs(app) { connect().gate }
    /** Набор стикеров, открытый поверх экрана. */
    var shownPack by mutableStateOf<String?>(null)
    val look = Look(settings, app.packageManager.getPackageInfo(app.packageName, 0).let { @Suppress("DEPRECATION") it.versionCode })
    private var lockSetting by mutableStateOf(settings.getBoolean("lock", false))
    var lockEnabled: Boolean
        get() = lockSetting
        set(on) { lockSetting = on; settings.edit().putBoolean("lock", on).apply() }

    private var services: Services? = null
    private val connecting = Mutex()
    private val creatingKey = Mutex()
    private var polling: Job? = null
    private var watching: Job? = null
    private var freshening: Job? = null
    /** Собеседники, которых не нашли в списке и о ком уже спросили сервер. */
    private val asked = mutableSetOf<String>()
    private var messages = NewMessages()
    private var isVisible = false

    /** Кто когда был онлайн. */
    val seen = mutableStateMapOf<String, LastSeen>()
    /** Чьё время сейчас на экране. */
    private val watched = mutableStateListOf<String>()
    private var attending: Job? = null
    private var presenceIsQuietUntil = 0L

    /** Пока человек на экране, его время обновляется. Вызвавший снимает наблюдение через `unwatch`. */
    fun watch(user: String) { watched += user; if (isVisible) attend() }
    fun unwatch(user: String) { watched -= user }
    fun isOnline(user: String) = link == LinkState.Online && user in watched && seen[user]?.online == true

    /** «В сети» только пока приложение открыто на экране: служба соединения не считается. */
    private fun attend() {
        attending?.cancel()
        attending = scope.launch { delay(150); while (true) { report(active = true); delay(20_000) } }
    }
    private suspend fun report(active: Boolean) {
        if (!isSignedIn || me?.hasDirectory != true || System.currentTimeMillis() < presenceIsQuietUntil) return
        val ask = if (active) watched.toSet() else emptySet()
        try {
            val people = connect().gate.presence(active, ask)
            for (user in ask) people.firstOrNull { it.userId == user }?.let { seen[user] = it } ?: seen.remove(user)
        } catch (e: CancellationException) { throw e } catch (e: GateError) {
            if (e.code == "http_404") presenceIsQuietUntil = System.currentTimeMillis() + 86_400_000 // прежний сервер этого не умеет
        } catch (_: Exception) {}
    }

    /** Что человек искал по сообщениям: в чате или, под пустым ключом, во всех. Вернувшись от находки, он видит остальные. */
    val searches = mutableStateMapOf<String, String>()
    /** Сообщение, которое нужно показать в открывшемся чате: чат и номер. */
    var target by mutableStateOf<Pair<String, String>?>(null)
    fun openAt(chat: ChatSummary, eventId: String) {
        target = chat.id to eventId
        pages.clear()
        if (openRoom !in chat.rooms) openRoom = chat.id
    }
    private var hiddenAt = 0L

    val contacts get() = members.filter { it.userId != me?.userId }
    val unread get() = chats.sumOf { it.unread }
    val isSignedIn get() = stage == Stage.Main || stage == Stage.NeedsRecovery
    /** Люди не из контактов: собеседники, участники групп и найденные в поиске. */
    private val people = mutableStateMapOf<String, Person>()
    private val naming = mutableSetOf<String>()
    private val wanted = mutableSetOf<String>()
    private var looking: Job? = null
    var ignored by mutableStateOf(setOf<String>())
        private set

    fun member(user: String) = members.firstOrNull { it.userId == user }
    fun username(user: String): String = (member(user)?.username ?: people[user]?.username).orEmpty()

    /** Имя из контактов, иначе из карточки человека, иначе из чата с ним: он приходит раньше карточки. */
    fun name(user: String): String = member(user)?.displayName ?: people[user]?.displayName
        ?: chats.firstOrNull { it.peerId == user }?.title?.takeUnless { it.isBlank() || user.startsWith("@" + it.removePrefix("@")) }
        ?: "Участник".also { if (naming.add(user)) scope.launch { lookUp(user); delay(30_000); naming -= user } }

    /** Узнаёт, кто это. Запросы, пришедшие вместе, уходят одним: в группе может быть много незнакомых. */
    suspend fun lookUp(user: String) {
        if (isMember(user)) return
        wanted += user
        (looking ?: scope.launch {
            delay(50)
            looking = null
            val batch = wanted.toList()
            wanted.clear()
            batch.chunked(200).forEach { load(it) }
        }.also { looking = it }).join()
    }

    private suspend fun load(users: List<String>) {
        try {
            val (matrix, gate) = connect().let { it.matrix to it.gate }
            if (me?.hasDirectory == true) gate.people(users).forEach { people[it.userId] = it }
            else for (user in users) matrix.profileName(user)?.let { people[user] = Person(user, it) }
            save("people", PEOPLE, people.values.toList())
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "люди", e) }
    }

    /** Поиск по точному короткому имени. */
    suspend fun find(username: String): Person? = connect().gate.find(username)?.also { people[it.userId] = it }

    /** Открывает профиль по короткому имени из сообщения. `user`: кто это был, когда его контактом поделились. */
    fun openPerson(username: String, user: String? = null) {
        val known = user?.takeIf { it == me?.userId || isMember(it) } ?: if (user != null) null else if (me?.username == username) me?.userId else members.firstOrNull { it.username == username }?.userId
        if (known != null) { pages += if (known == me?.userId) Page.MyProfile else Page.Profile(known); return }
        act {
            val found = find(username)
            when {
                found == null -> alert = if (user != null) "Человека с таким именем больше нет." else "Имени @$username ни у кого нет."
                user != null && found.userId != user -> alert = "Это короткое имя теперь у другого человека."
                else -> pages += Page.Profile(found.userId)
            }
        }
    }

    /** Карточка, которую пора отправить: её отправляет открытый чат. */
    var handing by mutableStateOf<Pair<String, ContactCard>?>(null)
    fun card(user: String): ContactCard? = if (user == me?.userId) me?.let { ContactCard.of(user, it.displayName, it.username.orEmpty()) }
        else ContactCard.of(user, member(user)?.displayName ?: people[user]?.displayName.orEmpty(), username(user))
    fun shareContact(user: String) {
        val card = card(user)
        if (card == null) { alert = if (user == me?.userId) "Сначала выберите короткое имя: по нему вас и найдут." else "Этот человек ещё не выбрал короткое имя, поэтому передать его контакт нельзя."; return }
        shared = Shared(emptyList(), null, card)
        pages += Page.Share
    }

    fun addContact(user: String) = act { s ->
        s.gate.addContact(user)
        refresh()
        s.matrix.directRoom(user) // без общего чата звонок до человека не дойдёт
        toast("${name(user)} в контактах")
    }

    fun removeContact(user: String) = act { s ->
        member(user)?.let { people[user] = Person(user, it.displayName, it.username.orEmpty()) }
        s.gate.removeContact(user)
        refresh()
    }

    fun setBlocked(user: String, on: Boolean) = act { s ->
        s.matrix.setBlocked(user, on)
        if (on) { pages.clear(); if (chats.any { openRoom in it.rooms && it.peerId == user }) openRoom = null }
    }

    fun isMember(user: String) = members.any { it.userId == user }
    fun title(chat: ChatSummary) = chat.peerId?.let(::name) ?: chat.title

    // Запуск

    /** Отчёт о прошлом сбое: пока человек его не закрыл, вместо переписки показывается он. */
    var crash by mutableStateOf(crashes.pending?.let { crashes.report() })
        private set
    private var isLaunched = false

    fun showCrash() { crash = crashes.report() }

    /** Отчёт прочитан. Если запуск был остановлен после нескольких сбоев подряд, приложение включается сейчас, без размытия и фото. */
    fun leaveCrash() {
        if (crashes.isLooping) look.plain(true)
        crashes.dismiss()
        crash = null
        launch()
    }

    /** Чтение, которое не должно мешать запуску: вместо испорченных данных берутся свежие с сервера. */
    private fun <T> saved(name: String, format: kotlinx.serialization.KSerializer<T>): T? =
        try { vault.read(name, format) } catch (e: Exception) { crashes.note("чтение $name", e); null }

    fun launch() = scope.launch {
        if (isLaunched) return@launch
        isLaunched = true
        scope.launch { delay(120_000); crashes.settled() }
        withContext(Dispatchers.IO) { try { files.clear() } catch (e: Exception) { crashes.note("временные файлы", e) } }
        val (session, saved) = withContext(Dispatchers.IO) { vault.load() to saved("join", JoinRequest.serializer()) }
        when {
            session != null -> {
                me = saved("me", Me.serializer())
                members = saved("members", MEMBERS).orEmpty().distinctBy { it.userId }
                saved("people", PEOPLE).orEmpty().forEach { people[it.userId] = it }
                messages = NewMessages(saved("seen", SEEN)?.toMutableMap() ?: mutableMapOf())
                calls.show(saved("calls", CallCenter.HISTORY).orEmpty())
                isLocked = lockEnabled
                // Интерфейс открывается сразу, сеть догоняет.
                stage = if (vault.has("recovery-needed")) Stage.NeedsRecovery else Stage.Main
                ConnectionService.start(app)
                // Приложение закрыли посреди входа: доделываем то, что не успели.
                if (saved != null) runCatching { confirmSignIn(saved); firstRecoveryKey() }.onFailure { Log.w(TAG, "завершение входа", it) }
                refresh()
            }
            saved != null -> { request = saved; stage = Stage.Waiting; pollClaim() }
            else -> stage = Stage.Welcome
        }
    }

    fun open(intent: Intent?) {
        intent?.getStringExtra(Notices.ROOM)?.let { room ->
            intent.removeExtra(Notices.ROOM)
            pages.clear()
            tab = Tab.Chats
            openRoom = room
        }
        intent?.getStringExtra(Notices.TAB)?.let { name ->
            intent.removeExtra(Notices.TAB)
            openRoom = null
            pages.clear()
            tab = Tab.valueOf(name)
        }
        if (intent != null && (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE)) receive(intent)
        val link = intent?.data?.toString()?.let(InviteLink::parse) ?: return
        intent.data = null
        when (stage) {
            Stage.Launching -> invite = link // приложение открыли самой ссылкой
            Stage.Welcome, Stage.Rejected -> { stage = Stage.Welcome; invite = link }
            else -> alert = "На этом телефоне уже выполнен вход."
        }
    }

    private fun receive(intent: Intent) {
        val isRepeat = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        val uris = if (intent.action == Intent.ACTION_SEND) listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            else IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.take(10_000)
        intent.action = Intent.ACTION_MAIN // поворот экрана не должен предложить то же самое второй раз
        if (isRepeat) return
        val allowed = uris.filter { Attachments.isForeign(it, app.packageName) }
        if (allowed.isEmpty() && text.isNullOrBlank()) return
        if (stage != Stage.Launching && !isSignedIn) return
        viewing = null
        shared = Shared(allowed, text.takeIf { allowed.isEmpty() })
        pages.clear()
        pages += Page.Share
    }

    fun shareWith(member: Member) = act { share(it.matrix.directRoom(member.userId)) }
    fun share(room: String) {
        val what = shared ?: return
        shared = null
        what.text?.let { text -> drafts[room] = text }
        what.card?.let { handing = room to it }
        if (what.files.isNotEmpty()) files.add(room, what.files, asFile = false)
        pages.clear()
        tab = Tab.Chats
        openRoom = room
    }

    /** Одно подключение на всех: экран, служба и звонок не создают вторых экземпляров. */
    suspend fun connect(): Services = connecting.withLock {
        val ready = services ?: run {
            val stored = withContext(Dispatchers.IO) { vault.load() } ?: throw MatrixError.NotReady()
            attach(MatrixSession.restore(stored, vault.root, vault))
        }
        ready.matrix.start()
        ready
    }

    private fun attach(matrix: MatrixSession): Services {
        val server = checkNotNull(vault.load()).server
        matrix.onSignal = { signal, sender ->
            Wake.hold(app, 30_000) // экран мог быть погашен: телефон не должен уснуть, пока звонок не показан
            scope.launch { calls.receive(signal, sender) }
        }
        matrix.onAdded = { room, title, by -> scope.launch { if (!isVisible) notices.added(room, title, by?.let(::name) ?: "администратор") } }
        matrix.onProblem = crashes::note
        matrix.onRevoked = { scope.launch { wipe(revoked = true) } }
        watching?.cancel()
        watching = scope.launch {
            launch { matrix.link.collect { link = it; if (it == LinkState.Online && isSignedIn) scope.launch { refresh() } } }
            launch { matrix.chats.collect { if (it != null) show(it) } }
            launch { matrix.blocked.collect { ignored = it; matrix.chats.value?.let(::show) } }
        }
        return Services(matrix, GateClient(server) { checkNotNull(vault.load()).accessToken }).also { services = it }
    }

    private fun show(new: List<ChatSummary>) {
        val list = new.distinctBy { it.id }.filter { it.peerId == null || it.peerId !in ignored }
        // Лишний пустой чат с тем же человеком исчез: остаёмся в главном.
        chats.firstOrNull { openRoom in it.rooms }?.peerId?.let { peer -> if (list.none { openRoom in it.rooms }) list.firstOrNull { it.peerId == peer }?.let { openRoom = it.id } }
        for (old in chats) if (old.isGroup && list.none { it.id == old.id }) scope.launch { left(old) }
        // Фото группы сменилось: картинка на экранах обновится сама.
        for (chat in list) if (chat.isGroup && chat.photo != chats.firstOrNull { it.id == chat.id }?.photo) scope.launch { photos.refresh(chat.id, isOpen = true) }
        chats = list
        // Написал тот, кого в списке ещё нет: он вошёл недавно.
        val strangers = list.mapNotNull { it.peerId }.filter { !isMember(it) }
        if (strangers.count(asked::add) > 0) scope.launch {
            // Мог войти по нашему приглашению, а мог написать незнакомый: тогда хватит карточки.
            for (pause in if (me?.hasDirectory == true) listOf(0L) else listOf(0L, 2000L, 5000L, 15_000L)) { delay(pause); if (strangers.all(::isMember)) break; refresh() }
            strangers.forEach { launch { lookUp(it) } }
        }
        val result = messages.update(list, openRoom.takeIf { isVisible && !isLocked })
        result.clear.forEach(notices::clearRoom)
        // Сначала запоминаем: уведомление, которое не удалось показать, не должно повторяться при каждом запуске.
        if (result.show.isNotEmpty()) save("seen", SEEN, messages.state.toMap())
        for (n in result.show) {
            val chat = list.first { it.id == n.room }
            notices.message(n, sender = name(n.sender), group = if (chat.peerId == null) chat.title else null)
        }
        keepMedia()
    }

    /** Новые вложения сохраняются на телефоне, а серверу сообщается, что они сохранены: он хранит их недолго. */
    fun keepMedia() = scope.launch {
        val ready = services ?: return@launch
        if (chats.isEmpty() || stage != Stage.Main) return@launch
        try { files.keep(chats, ready) } catch (e: CancellationException) { throw e } catch (e: Exception) { crashes.note("хранение вложений", e) }
    }

    /** «Удалить у всех». Файл исчезает с сервера сразу, не дожидаясь срока. */
    suspend fun delete(message: ChatMessage, chat: ChatTimeline) {
        chat.delete(message.eventId ?: return)
        files.delete(message, connect())
    }

    /** Уведомления диалога, из какой бы его комнаты они ни пришли. */
    fun clearNotices(room: String) = (chats.firstOrNull { room in it.rooms }?.rooms ?: listOf(room)).forEach(notices::clearRoom)

    private fun <T> save(name: String, format: kotlinx.serialization.KSerializer<T>, value: T) {
        scope.launch(Dispatchers.IO) { runCatching { vault.write(name, format, value) }.onFailure { Log.w(TAG, "не сохранено: $name", it) } }
    }

    // Регистрация

    suspend fun submit(link: InviteLink, code: String, name: String, birthday: Birthday?) {
        val key = DeviceKey.generate()
        val result = GateClient(link.server).claim(link, code, key, deviceModel, name.trim(), birthday)
        val join = JoinRequest(link.server, result.claimId, result.displayName, result.familyName, key.export(), result.status == "approved")
        withContext(Dispatchers.IO) { vault.write("join", JoinRequest.serializer(), join) }
        request = join
        invite = null
        stage = Stage.Waiting
        pollClaim()
    }

    private fun pollClaim() {
        polling?.cancel()
        isEntering = false
        entryProblem = null
        polling = scope.launch {
            var pause = 4000L
            val join = request
            val key = join?.deviceKey ?: run { cancelRequest(); return@launch }
            val open = GateClient(join.server)
            while (isActive) {
                try {
                    when (open.claimStatus(join.claimId, key)) {
                        "approved" -> { signIn(join, key); return@launch }
                        "pending" -> { entryProblem = null; pause = 4000 }
                        else -> { cancelRequest(); stage = Stage.Rejected; return@launch }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: GateError) {
                    if (e.code == "invite_invalid" || e.code == "state") { cancelRequest(); stage = Stage.Rejected; return@launch }
                    entryProblem = e.message
                } catch (e: NoConnection) {
                    entryProblem = "Нет связи с сервером. Проверьте интернет."
                } catch (e: Exception) {
                    Log.w(TAG, "вход", e)
                    entryProblem = "Войти не получилось: ${e.message}"
                }
                isEntering = false
                delay(pause)
                if (entryProblem != null) pause = (pause * 3 / 2).coerceAtMost(30_000)
            }
        }
    }

    fun cancelRequest() {
        polling?.cancel()
        isEntering = false
        vault.delete("join")
        request = null
        stage = Stage.Welcome
    }

    /** Можно повторять: если вход в Matrix уже выполнен, а ответ сервера потерялся, второй раз не входим. */
    private suspend fun signIn(join: JoinRequest, key: DeviceKey) {
        isEntering = true
        if (services == null && !vault.has("session")) {
            val credentials = GateClient(join.server).redeem(join.claimId, key)
            if (credentials.newDevice) vault.write("recovery-needed", Boolean.serializer(), true) else vault.delete("recovery-needed")
            val storeKey = ByteArray(32).also(SecureRandom()::nextBytes)
            attach(MatrixSession.login(credentials, Build.MODEL, vault.root, storeKey, vault))
        }
        confirmSignIn(join)
        openRoom = null
        tab = Tab.Contacts
        stage = if (vault.has("recovery-needed")) Stage.NeedsRecovery else Stage.Main
        ConnectionService.start(app)
        refresh()
        firstRecoveryKey()
    }

    private suspend fun confirmSignIn(join: JoinRequest) {
        val gate = services?.gate ?: connect().gate
        try { gate.completeClaim(join.claimId) } catch (e: GateError) { if (e.code != "state") throw e } // уже подтверждено прошлой попыткой
        vault.delete("join")
        request = null
    }

    private suspend fun firstRecoveryKey() {
        if (vault.has("recovery-needed") || vault.has("recovery")) return
        try { makeRecoveryKey(replacing = false) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "ключ восстановления", e) }
    }

    // Ключ восстановления

    var recoveryKey by mutableStateOf<String?>(null)
        private set

    fun loadRecoveryKey() { recoveryKey = vault.read("recovery", String.serializer()) }

    private fun saveRecoveryKey(key: String) {
        vault.write("recovery", String.serializer(), key)
        recoveryKey = key
    }

    suspend fun restoreKeys(key: String) {
        connect().matrix.recover(key)
        saveRecoveryKey(key.trim())
        vault.delete("recovery-needed")
        if (stage == Stage.NeedsRecovery) stage = Stage.Main
    }

    suspend fun makeRecoveryKey(replacing: Boolean = true) = creatingKey.withLock { // две попытки сразу оставили бы на сервере чужой ключ
        if (vault.has("recovery")) loadRecoveryKey() else connect().matrix.createRecoveryKey(replacing)?.let(::saveRecoveryKey)
    }

    // Данные

    suspend fun refresh() {
        try {
            val (matrix, gate) = connect().let { it.matrix to it.gate }
            val (self, all) = coroutineScope {
                val a = async { gate.me() }
                val b = async { gate.members() }
                a.await() to b.await().distinctBy { it.userId }
            }
            if (self != me) { me = self; save("me", Me.serializer(), self) }
            // Контактом становится и тот, кого добавили с другого своего телефона: о нём сообщать нечего.
            val lately = System.currentTimeMillis() / 1000 - 3600
            if (self.mayInvite && !isVisible && members.isNotEmpty()) all.filter { new -> new.createdAt > lately && !isMember(new.userId) }.forEach { notices.joined(it) }
            if (all != members) { members = all; save("members", MEMBERS, all) }
            // Только что вошедшего пропускаем: его телефон может быть ещё не подписан, и запомнился бы таким.
            val settled = System.currentTimeMillis() / 1000 - 60
            scope.launch { matrix.meet(all.filter { it.createdAt < settled }.map { it.userId }) }
            if (me?.isAdmin == true) {
                val known = pendingClaims.map { it.id }.toSet()
                pendingClaims = gate.pendingClaims().distinctBy { it.id }
                if (!isVisible) pendingClaims.filter { it.id !in known }.forEach { notices.claim(it.name) }
                if (pendingClaims.isEmpty()) notices.clearClaims()
            }
            if (stage == Stage.Main && request == null) scope.launch { firstRecoveryKey() } // если при входе не хватило связи
            if (self.canStickers) scope.launch { refreshPacks() }
            keepMedia() // большое ждёт Wi-Fi, а несообщённое серверу ждёт связи
        } catch (e: CancellationException) {
            throw e
        } catch (e: GateError) {
            if (e.code == "unauthorized" || e.code == "forbidden") wipe(revoked = true)
        } catch (e: Exception) {
            Log.w(TAG, "обновление", e)
        }
    }

    /** Наборы в панели стикеров. Об ошибке не говорим: панель работает и с прежними. */
    suspend fun refreshPacks() {
        if (me?.canStickers != true) return
        try { stickers.packs.refresh() } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "наборы стикеров", e) }
    }

    /** Действие с сервером, об ошибке которого надо сказать человеку. */
    fun act(work: suspend (Services) -> Unit) = scope.launch {
        try { work(connect()) } catch (e: CancellationException) { throw e } catch (e: Exception) { Log.w(TAG, "действие", e); alert = e.message ?: "Не получилось. Попробуйте ещё раз." }
    }

    /** Новое имя сразу видно здесь, а у остальных после следующего обновления контактов. */
    suspend fun rename(name: String) {
        val self = connect().gate.rename(name.trim())
        me = self; save("me", Me.serializer(), self)
        refresh()
    }
    suspend fun chooseUsername(username: String) {
        val self = connect().gate.chooseUsername(username)
        me = self; save("me", Me.serializer(), self)
    }
    fun decide(claim: PendingClaim, approve: Boolean) = act { it.gate.decide(claim.id, approve); refresh() }

    fun setPinned(chat: ChatSummary, on: Boolean) = act { it.matrix.setPinned(chat, on) }

    fun openChat(user: String) = act {
        val room = it.matrix.directRoom(user)
        pages.clear()
        tab = Tab.Chats
        openRoom = room
    }

    // Группы

    private var leaving: String? = null

    /** Группа пропала из списка: вышли сами, удалили или это только миг обновления. */
    private suspend fun left(group: ChatSummary) {
        if (connect().matrix.groups.isInside(group.id)) return
        pages.removeAll { it == Page.Group(group.id) || it == Page.AddPeople(group.id) }
        if (openRoom == group.id) openRoom = null
        if (leaving != group.id) alert = "Вы больше не в группе «${group.title}»."
        leaving = null
        notices.clearRoom(group.id)
    }

    /** Действие с группой. Об ошибке скажет `act`, а имя того, кто ещё не готов, подставится здесь. */
    fun inGroup(work: suspend (Groups) -> Unit) = act {
        try { work(it.matrix.groups) } catch (e: MatrixError.MemberNotReady) { throw IllegalStateException("${name(e.user)} ещё завершает вход. Добавьте этого человека через минуту.") }
    }

    fun createGroup(name: String, users: List<String>, photo: Bitmap?) = inGroup { groups ->
        val group = groups.create(name, users, photo?.let { withContext(Dispatchers.Default) { Photos.jpeg(it) } })
        pages.clear()
        tab = Tab.Chats
        openRoom = group.id
        tellMissed(group.missed)
    }

    fun addToGroup(room: String, users: List<String>) = inGroup { groups ->
        val missed = groups.add(room, users)
        pages.remove(Page.AddPeople(room))
        tellMissed(missed)
    }

    private fun tellMissed(users: List<String>) {
        if (users.isNotEmpty()) alert = "Пока не добавлены: ${users.joinToString(", ", transform = ::name)}. Попробуйте чуть позже: нажмите на название группы, затем «Добавить людей»."
    }

    fun setGroupPhoto(room: String, photo: Bitmap?) = inGroup { groups -> groups.setPhoto(room, photo?.let { withContext(Dispatchers.Default) { Photos.jpeg(it) } }) }

    fun leaveGroup(room: String, heir: String?) = inGroup {
        leaving = room
        try { it.leave(room, heir) } catch (e: Exception) { leaving = null; throw e }
        pages.clear()
        openRoom = null
    }

    // Видимость и блокировка

    fun becameVisible() {
        if (lockEnabled && hiddenAt != 0L && System.currentTimeMillis() - hiddenAt > 60_000) isLocked = true
        isVisible = true
        updates.resume()
        attend()
        if (isSignedIn) {
            ConnectionService.start(app)
            openRoom?.let(::clearNotices)
        }
        freshening?.cancel()
        // Новые люди и имена появляются без перезапуска.
        freshening = scope.launch { while (true) { if (isSignedIn) { refresh(); launch { updates.check() } }; delay(15_000) } }
    }

    fun becameHidden() {
        isVisible = false
        attending?.cancel()
        scope.launch { report(active = false) }
        recorder.keep() // в фоне Android всё равно отдаёт тишину
        freshening?.cancel()
        hiddenAt = System.currentTimeMillis()
    }

    val isOnScreen get() = isVisible

    // Выход

    fun signOut() = scope.launch {
        runCatching { services?.matrix?.logout() }
        wipe(revoked = false)
    }

    private suspend fun wipe(revoked: Boolean) {
        if (!isSignedIn) return
        stage = if (revoked) Stage.Revoked else Stage.Welcome
        ConnectionService.stop(app)
        calls.clear()
        notices.clearAll()
        watching?.cancel()
        val old = services
        services = null
        seen.clear()
        searches.clear()
        runCatching { old?.matrix?.close() }
        withContext(Dispatchers.IO) { vault.wipe() }
        messages = NewMessages()
        chats = emptyList()
        members = emptyList()
        pendingClaims = emptyList()
        me = null
        recoveryKey = null
        openRoom = null
        pages.clear()
        photos.clear()
        drafts.clear()
        stickers.clear()
        shownPack = null
        withContext(Dispatchers.IO) { stickers.packs.wipe(); gifs.wipe() }
        shared = null
        viewing = null
        player.stop()
        recorder.clear()
        withContext(Dispatchers.IO) { files.wipe() }
        asked.clear()
        people.clear()
        ignored = emptySet()
        isUsernameLater = false
        isLocked = false
        lockEnabled = false
    }

    fun restart() { stage = Stage.Welcome }

    companion object {
        const val TAG = "Ryadom"
        private val MEMBERS = ListSerializer(Member.serializer())
        private val PEOPLE = ListSerializer(Person.serializer())
        private val SEEN = MapSerializer(String.serializer(), Long.serializer())
        val deviceModel = if (Build.MODEL.startsWith(Build.MANUFACTURER, ignoreCase = true)) Build.MODEL
            else Build.MANUFACTURER.replaceFirstChar { it.uppercase() } + " " + Build.MODEL
    }
}

sealed interface Page {
    data class Profile(val user: String) : Page
    /** Поиск по переписке одного чата. */
    data class Find(val room: String) : Page
    /** Фото, видео, файлы и голосовые чата. */
    data class Media(val room: String) : Page
    data class Safety(val user: String) : Page
    /** `null`: свои устройства. */
    data class Devices(val member: Member?) : Page
    data class Remove(val member: Member) : Page
    data class Group(val room: String) : Page
    data class AddPeople(val room: String) : Page
    data object NewGroup : Page
    /** Все люди на сервере: видит только администратор. */
    data object Everyone : Page
    /** Общий каталог стикеров. */
    data object Catalog : Page
    /** Свой набор: `null`, пока он не создан. */
    data class EditPack(val id: String?) : Page
    data object MyProfile : Page
    data object Notifications : Page
    data object Appearance : Page
    data object About : Page
    data object Recovery : Page
    data object Share : Page
}

class Shared(val files: List<Uri>, val text: String?, val card: ContactCard? = null)

/** Оформление. Остаётся на телефоне и после выхода. */
class Look(private val settings: SharedPreferences, private val build: Int) {
    enum class Theme(val title: String) { Light("Светлая"), Dark("Тёмная"), System("Системная") }

    private var themeSetting by mutableStateOf(Theme.entries.firstOrNull { it.name == settings.getString("theme", null) } ?: Theme.Light)
    private var sizeSetting by mutableStateOf(settings.getInt("textSize", 16))
    /** Без размытия и фото: включается, если с ними приложение не открылось, и только до следующей версии. */
    var isPlain by mutableStateOf(settings.getInt("plainIn", 0) == build)
        private set
    fun plain(on: Boolean) { isPlain = on; settings.edit().putInt("plainIn", if (on) build else 0).apply() }
    private var patternSetting by mutableStateOf(settings.getBoolean("pattern", true))
    var theme: Theme
        get() = themeSetting
        set(value) { themeSetting = value; settings.edit().putString("theme", value.name).apply() }
    var textSize: Int
        get() = sizeSetting
        set(value) { sizeSetting = value; settings.edit().putInt("textSize", value).apply() }
    var pattern: Boolean
        get() = patternSetting
        set(value) { patternSetting = value; settings.edit().putBoolean("pattern", value).apply() }
}
