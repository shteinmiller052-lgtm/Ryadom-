package app.ryadom.matrix

import app.ryadom.core.CallSignal
import app.ryadom.core.ChatOrder
import app.ryadom.core.ChatSummary
import app.ryadom.core.Credentials
import app.ryadom.core.SafetyCode
import app.ryadom.core.SignalSender
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import uniffi.matrix_sdk_common.BackgroundTaskFailureReason
import org.matrix.rustcomponents.sdk.Client
import org.matrix.rustcomponents.sdk.ClientBuilder
import org.matrix.rustcomponents.sdk.ClientDelegate
import org.matrix.rustcomponents.sdk.DateDividerMode
import org.matrix.rustcomponents.sdk.ClientException
import org.matrix.rustcomponents.sdk.ErrorKind
import org.matrix.rustcomponents.sdk.ClientSessionDelegate
import org.matrix.rustcomponents.sdk.CreateRoomParameters
import org.matrix.rustcomponents.sdk.CrossProcessLockConfig
import org.matrix.rustcomponents.sdk.EnableRecoveryProgress
import org.matrix.rustcomponents.sdk.EnableRecoveryProgressListener
import org.matrix.rustcomponents.sdk.LatestEventValue
import org.matrix.rustcomponents.sdk.MediaSource
import org.matrix.rustcomponents.sdk.IgnoredUsersListener
import org.matrix.rustcomponents.sdk.Membership
import org.matrix.rustcomponents.sdk.ProgressWatcher
import org.matrix.rustcomponents.sdk.RecoveryException
import org.matrix.rustcomponents.sdk.RecoveryState
import org.matrix.rustcomponents.sdk.RequestConfig
import org.matrix.rustcomponents.sdk.Room
import org.matrix.rustcomponents.sdk.RoomHistoryVisibility
import org.matrix.rustcomponents.sdk.RoomInfo
import org.matrix.rustcomponents.sdk.RoomList
import org.matrix.rustcomponents.sdk.RoomListEntriesDynamicFilterKind
import org.matrix.rustcomponents.sdk.RoomListEntriesListener
import org.matrix.rustcomponents.sdk.RoomListEntriesUpdate
import org.matrix.rustcomponents.sdk.RoomListEntriesWithDynamicAdaptersResult
import org.matrix.rustcomponents.sdk.RoomListServiceState
import org.matrix.rustcomponents.sdk.RoomListServiceStateListener
import org.matrix.rustcomponents.sdk.RoomPreset
import org.matrix.rustcomponents.sdk.RoomVisibility
import org.matrix.rustcomponents.sdk.SendQueueRoomErrorListener
import org.matrix.rustcomponents.sdk.Session
import org.matrix.rustcomponents.sdk.SlidingSyncVersion
import org.matrix.rustcomponents.sdk.SlidingSyncVersionBuilder
import org.matrix.rustcomponents.sdk.SqliteStoreBuilder
import org.matrix.rustcomponents.sdk.SyncService
import org.matrix.rustcomponents.sdk.SyncServiceState
import org.matrix.rustcomponents.sdk.SyncServiceStateObserver
import org.matrix.rustcomponents.sdk.TaskHandle
import org.matrix.rustcomponents.sdk.TimelineItemContent
import org.matrix.rustcomponents.sdk.ToDeviceMessage
import org.matrix.rustcomponents.sdk.ToDeviceMessageListener
import org.matrix.rustcomponents.sdk.TransmissionProgress
import org.matrix.rustcomponents.sdk.VerificationState
import uniffi.matrix_sdk.BackupDownloadStrategy
import uniffi.matrix_sdk_base.DmRoomDefinition
import uniffi.matrix_sdk_base.EncryptionState
import org.matrix.rustcomponents.sdk.ShieldState
import uniffi.matrix_sdk_crypto.CollectStrategy
import uniffi.matrix_sdk_crypto.DecryptionSettings
import uniffi.matrix_sdk_crypto.TrustRequirement
import uniffi.matrix_sdk_ui.TimelineReadReceiptTracking
import org.matrix.rustcomponents.sdk.TimelineConfiguration
import org.matrix.rustcomponents.sdk.TimelineFilter
import org.matrix.rustcomponents.sdk.TimelineFocus

/** Всё, что нужно для входа без пароля. Хранится только в зашифрованном виде. */
@Serializable
data class StoredSession(
    val accessToken: String, val refreshToken: String?, val userId: String, val deviceId: String, val server: String,
    /** Ключ шифрования локальной базы SQLite, base64. */
    val storeKey: String,
    /** Имя папки с базой. Новый вход получает новую папку. */
    val storeId: String,
) {
    override fun toString() = "StoredSession($userId, $deviceId)" // ключи не должны попасть в журнал

    internal val sdk get() = Session(
        accessToken = accessToken, refreshToken = refreshToken, userId = userId, deviceId = deviceId,
        homeserverUrl = server, oauthData = null, slidingSyncVersion = SlidingSyncVersion.UNSTABLE,
    )
}

interface SessionStore {
    fun load(): StoredSession?
    fun save(session: StoredSession)
}

sealed class MatrixError(message: String) : Exception(message) {
    class NotEncrypted : MatrixError("Этот чат не зашифрован, поэтому отправка запрещена.")
    class UntrustedIdentity(name: String) : MatrixError("Ключ безопасности изменился: $name. Сверьте его голосом, прежде чем продолжать.")
    class PeerNotReady : MatrixError("Собеседник ещё завершает вход, и зашифровать для него сообщение пока нельзя. Попробуйте через минуту.")
    /** Кто это, приложение подставит само: здесь имён нет. */
    class MemberNotReady(val user: String) : MatrixError("Этот человек ещё завершает вход. Добавьте его через минуту.")
    class NoDevices : MatrixError("У собеседника нет устройства, на которое можно позвонить.")
    class NeedsRecoveryKey : MatrixError("Сначала введите прежний ключ восстановления: без него старая переписка не откроется.")
    class MediaGone : MatrixError("Файл уже удалён с сервера. Он остался на телефонах, которые успели его скачать.")
    class RoomChanged(val change: RoomChange) : MatrixError(when (change) {
        is RoomChange.Newcomers -> "В группе новые люди. Откройте чат, посмотрите, кого добавили, и нажмите «Понятно»."
        is RoomChange.Strangers -> "В личном чате есть посторонний. Отправка и звонки остановлены."
        RoomChange.Renamed -> "Личный чат стал группой. Отправка и звонки остановлены."
    })
    class NotReady : MatrixError("Подключение ещё не готово. Попробуйте через несколько секунд.")
}

enum class LinkState { Connecting, Online, Offline }

/** Подключение к домашнему серверу. Шифрование включено всегда, и выключателя у него нет. */
class MatrixSession private constructor(internal val client: Client, folder: File) {
    val userId: String = client.userId()
    val deviceId: String = client.deviceId()
    private val pins = PinStore(File(folder, "pins.json"))
    private val arrivals = ArrivalStore(File(folder, "groups.json"))
    internal val book = RoomBook(File(folder, "rooms.json"))
    /** Чаты, приглашение в которые принимается прямо сейчас. */
    internal val settling: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** Чаты, где отправка включена: состав проверен. */
    private val flowing: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val switching = Mutex()
    val groups = Groups(this, arrivals)
    /** Ошибка в фоновой работе: приложение её запоминает и продолжает работать. */
    @Volatile var onProblem: ((String, Throwable) -> Unit)? = null
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> problem("Matrix", e) })
    internal fun problem(place: String, error: Throwable) { onProblem?.invoke(place, error) }
    /** Ошибка внутри обработчика не должна уходить в SDK: там она остановила бы приложение целиком. */
    internal inline fun guarded(place: String, work: () -> Unit) = try { work() } catch (e: Exception) { problem(place, e) }
    private val starting = Mutex()
    private val opening = Mutex()
    /** Кто входил у нас на глазах и когда у него ещё не было ключей. */
    private val entering = ConcurrentHashMap<String, Long>()
    /** Чьи ключи этот телефон уже знает. */
    private val met: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private var sync: SyncService? = null

    // Ссылки держат подписки SDK живыми.
    private var roomList: RoomList? = null
    private var entries: RoomListEntriesWithDynamicAdaptersResult? = null
    private val handles = mutableListOf<TaskHandle>()
    private var rooms = listOf<Room>()
    private val snapshots = Channel<List<Room>>(Channel.CONFLATED)
    private val joining: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val _chats = MutableStateFlow<List<ChatSummary>?>(null)
    private val _link = MutableStateFlow(LinkState.Connecting)
    /** `null`, пока список ещё не загружен. */
    val chats: StateFlow<List<ChatSummary>?> = _chats
    val link: StateFlow<LinkState> = _link
    private val blockList = File(folder, "blocked.json")
    private val _blocked = MutableStateFlow(runCatching { Json.decodeFromString(BLOCKED, blockList.readText()) }.getOrDefault(emptySet()))
    /** Заблокированные. Список лежит в учётной записи, поэтому он один на всех телефонах человека. */
    val blocked: StateFlow<Set<String>> = _blocked
    @Volatile var onSignal: ((CallSignal, SignalSender) -> Unit)? = null
    @Volatile var onRevoked: (() -> Unit)? = null
    /** Этот телефон добавили в группу: номер, название и кто добавил. */
    @Volatile var onAdded: ((String, String, String?) -> Unit)? = null

    companion object {
        private val BLOCKED = SetSerializer(String.serializer())
        private val background = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        private fun builder(server: String, folder: File, storeKey: String, store: SessionStore): ClientBuilder {
            val data = File(folder, "data").apply { mkdirs() }
            val cache = File(folder, "cache").apply { mkdirs() }
            return ClientBuilder()
                .homeserverUrl(server)
                .disableWellKnownLookup(true) // адрес сервера задан приглашением и не меняется сам
                .slidingSyncVersionBuilder(SlidingSyncVersionBuilder.UNSTABLE) // Synapse отдаёт MSC4186 по адресу с пометкой unstable
                .sqliteStore(SqliteStoreBuilder(data.path, cache.path).key(Base64.getDecoder().decode(storeKey)))
                .crossProcessLockConfig(CrossProcessLockConfig.SingleProcess)
                .requestConfig(RequestConfig(retryLimit = 6u, timeout = 30000u, maxConcurrentRequests = null, maxRetryTime = null))
                .dmRoomDefinition(DmRoomDefinition.TWO_MEMBERS)
                // Ключи получают только устройства, подписанные владельцем. Подставленное
                // сервером устройство не сможет ни прочитать сообщение, ни подделать его.
                .roomKeyRecipientStrategy(CollectStrategy.IDENTITY_BASED_STRATEGY)
                // OR_LEGACY нужен для ключей из резервной копии: у них нет сведений об устройстве отправителя.
                .decryptionSettings(DecryptionSettings(TrustRequirement.CROSS_SIGNED_OR_LEGACY))
                .autoEnableCrossSigning(true)
                .autoEnableBackups(true)
                .backupDownloadStrategy(BackupDownloadStrategy.AFTER_DECRYPTION_FAILURE)
                .setSessionDelegate(object : ClientSessionDelegate {
                    override fun retrieveSessionFromKeychain(userId: String): Session = checkNotNull(store.load()).sdk
                    override fun saveSessionInKeychain(session: Session) {
                        store.load()?.let { store.save(it.copy(accessToken = session.accessToken, refreshToken = session.refreshToken)) }
                    }
                })
        }

        /** Первый вход с одноразовым паролем от сервера приглашений. */
        suspend fun login(credentials: Credentials, deviceName: String, root: File, storeKey: ByteArray, store: SessionStore): MatrixSession {
            val id = UUID.randomUUID().toString()
            val key = Base64.getEncoder().encodeToString(storeKey)
            val client = try {
                builder(credentials.homeserver, File(root, id), key, store).build().also { it.login(credentials.userId, credentials.password, deviceName, null) }
            } catch (e: Exception) { File(root, id).deleteRecursively(); throw e } // следующая попытка начнёт с новой базы
            val s = client.session()
            store.save(StoredSession(s.accessToken, s.refreshToken, s.userId, s.deviceId, credentials.homeserver, key, id))
            // Ключи создаются в фоне. На плохой связи это может длиться долго, а человек не должен застрять на экране входа.
            val setup = background.launch { runCatching { client.encryption().waitForE2eeInitializationTasks() } }
            withTimeoutOrNull(20_000) { setup.join() }
            return MatrixSession(client, File(root, id))
        }

        suspend fun restore(stored: StoredSession, root: File, store: SessionStore): MatrixSession {
            val folder = File(root, stored.storeId)
            val client = builder(stored.server, folder, stored.storeKey, store).build()
            client.restoreSession(stored.sdk)
            return MatrixSession(client, folder)
        }
    }

    suspend fun logout() = client.logout()

    // Ключи

    /** Подписан ли этот телефон ключом владельца. Пока нет, семья его сообщениям не доверяет. */
    suspend fun isDeviceTrusted(): Boolean {
        client.encryption().waitForE2eeInitializationTasks()
        return client.encryption().verificationState() == VerificationState.VERIFIED
    }

    /**
     * Создаёт ключ восстановления. Он нужен, чтобы новый телефон прочитал старую переписку.
     * `replacing`: заменить ключ, если на сервере он уже есть, а на телефоне не сохранился. Иначе в этом случае вернётся `null`.
     */
    suspend fun createRecoveryKey(replacing: Boolean): String? {
        val encryption = client.encryption()
        withTimeoutOrNull(30_000) { encryption.waitForE2eeInitializationTasks() }
        when (encryption.recoveryState()) {
            RecoveryState.ENABLED -> return if (replacing) encryption.resetRecoveryKey() else null
            RecoveryState.INCOMPLETE -> throw MatrixError.NeedsRecoveryKey()
            RecoveryState.DISABLED, RecoveryState.UNKNOWN -> {}
        }
        suspend fun enable() = encryption.enableRecovery(false, null, object : EnableRecoveryProgressListener {
            override fun onUpdate(status: EnableRecoveryProgress) {}
        })
        return try { enable() } catch (e: RecoveryException.BackupExistsOnServer) {
            if (encryption.recoveryState() != RecoveryState.DISABLED) throw e
            // Копия создана, но ответ сервера потерялся. Ключа от неё нет ни у кого, поэтому создаём заново.
            encryption.disableRecovery()
            enable()
        }
    }

    suspend fun recover(key: String) = client.encryption().recover(key.trim())

    /**
     * Ключ собеседника запоминается при первом общении. Если позже он стал другим,
     * отправка и звонки останавливаются, пока человек сам не подтвердит новый ключ.
     */
    suspend fun hasChangedIdentity(user: String): Boolean {
        if (user == userId) return false
        val key = fingerprint(user) ?: return false
        return !pins.check(user, key)
    }

    /** Сервер ответил, что ключей у человека ещё нет. Без сети ответа тоже нет, и это не помеха: сообщение подождёт в очереди. */
    suspend fun hasNoKeys(user: String): Boolean {
        if (user == userId) return false
        val now = System.currentTimeMillis()
        if (runCatching { fingerprint(user) == null }.getOrDefault(false)) { entering[user] = now; return true }
        // Ключ человека появляется чуть раньше подписи его телефона, а без подписи сообщение ему не зашифровать.
        return now - (entering[user] ?: return false) < 5000
    }

    /**
     * Узнаёт ключи людей заранее. Сигнал звонка от человека, чьих ключей телефон ещё не видел, SDK молча отбрасывает,
     * а без общего чата сам он эти ключи не запросит: до новичка нельзя было бы дозвониться.
     */
    suspend fun meet(users: List<String>) {
        for (user in users) if (user != userId && user !in met && runCatching { fingerprint(user) != null }.getOrDefault(false)) met += user
    }

    /** Сообщения заблокированного SDK не показывает, а сигналы звонков отбрасывает само приложение. */
    suspend fun setBlocked(user: String, on: Boolean) {
        if (on) client.ignoreUser(user) else client.unignoreUser(user)
        block(if (on) _blocked.value + user else _blocked.value - user)
    }
    private fun block(users: Set<String>) { _blocked.value = users; blockList.writeText(Json.encodeToString(BLOCKED, users)) }

    private var refilling: Job? = null

    /**
     * При перемене списка заблокированных SDK стирает сохранённую переписку всех чатов, и в списке пропадают последние сообщения.
     * Догружаем их с сервера, пока чат не открыли.
     */
    @Synchronized
    private fun refill() {
        refilling?.cancel()
        refilling = scope.launch {
            repeat(3) { // SDK стирает переписку не сразу
                delay(1500)
                for (room in rooms) if (room.membership() == Membership.JOINED) try {
                    if (lastMessage(room) == null) room.timeline().use { it.paginateBackwards(30u) }
                } catch (e: CancellationException) { throw e } catch (e: Exception) { problem("последнее сообщение", e) }
                snapshots.trySend(rooms)
            }
        }
    }

    suspend fun acceptIdentity(user: String) = pins.accept(user, fingerprint(user) ?: throw MatrixError.NotReady())

    /** Код для сверки при встрече. `null`, пока ключи одного из двоих ещё не готовы. */
    suspend fun safetyCode(user: String): List<String>? = SafetyCode.make(userId to (fingerprint(userId) ?: return null), user to (fingerprint(user) ?: return null))

    // Фото профиля. Его видят все контакты, и на сервере оно лежит открыто.

    /** Фото человека или группы: номер комнаты всегда начинается с «!». */
    suspend fun photoAddress(id: String): String? = (if (id.startsWith("!")) client.getRoom(id)?.avatarUrl() else client.getProfile(id).avatarUrl)?.ifEmpty { null }
    suspend fun profileName(user: String): String? = client.getProfile(user).displayName?.trim()?.ifEmpty { null }
    suspend fun download(address: String): ByteArray = client.getMediaContent(MediaSource.fromUrl(address), null)
    internal suspend fun coverData(media: Media): ByteArray? = media.cover?.let { noticingGone { client.getMediaContent(it, null) } }

    /** Картинка своего сообщения, которое ещё отправляется. Она есть только у SDK. */
    suspend fun localCover(media: Media): ByteArray? = (media.cover ?: media.source.takeIf { media.kind == Media.Kind.Image })?.let { client.getMediaContent(it, null) }

    private inline fun <T> noticingGone(work: () -> T): T = try { work() } catch (e: ClientException.MatrixApi) { throw if (e.kind is ErrorKind.NotFound) MatrixError.MediaGone() else e }

    /** Расшифрованный файл вложения. `onProgress`: доля от 0 до 1. */
    suspend fun open(media: Media, target: File, fromCache: Boolean = false, onProgress: (Float) -> Unit) {
        val watcher = object : ProgressWatcher {
            override fun transmissionProgress(progress: TransmissionProgress) { if (progress.total > 0uL) onProgress(progress.current.toFloat() / progress.total.toFloat()) }
        }
        val folder = checkNotNull(target.parentFile).apply { mkdirs() }
        // Без имени из сообщения: его выбирает собеседник.
        noticingGone { client.getMediaFile(media.source, null, Media.UNKNOWN, fromCache, folder.path, watcher) }.use { check(it.persist(target.path)) { "Не удалось сохранить файл." } }
    }

    suspend fun setPhoto(jpeg: ByteArray?) = if (jpeg != null) client.uploadAvatar("image/jpeg", jpeg) else client.removeAvatar()

    private suspend fun fingerprint(user: String): String? = client.encryption().userIdentity(user, true)?.masterKey()

    // Синхронизация

    suspend fun start() = starting.withLock {
        sync?.let { it.start(); return@withLock }
        // Подписка на сигналы раньше синхронизации, иначе можно потерять предложение звонка.
        handles += client.subscribeToCustomToDeviceMessages(listOf(CallSignal.EVENT_TYPE), object : ToDeviceMessageListener {
            override fun onMessage(message: ToDeviceMessage) = guarded("сигнал") { receive(message) }
        })
        client.setDelegate(object : ClientDelegate {
            override fun didReceiveAuthError(isSoftLogout: Boolean) = guarded("доступ") { onRevoked?.invoke() }
            override fun onBackgroundTaskErrorReport(taskName: String, error: BackgroundTaskFailureReason) {}
        })?.let { handles += it }
        handles += client.subscribeToSendQueueStatus(object : SendQueueRoomErrorListener {
            override fun onError(roomId: String, error: ClientException) { flowing -= roomId; resumeSending(after = 5000) }
        })
        client.enableSendQueueUploadProgress(true)
        client.enableAllSendQueues(false) // неушедшее в прошлый раз ждёт, пока не проверен состав чата
        flowing.clear()
        handles += client.subscribeToIgnoredUsers(object : IgnoredUsersListener { override fun call(ignoredUserIds: List<String>) = guarded("заблокированные") { block(ignoredUserIds.toSet()); refill() } })
        val service = client.syncService().withOfflineMode().withSharePos(true).finish()
        handles += service.state(object : SyncServiceStateObserver {
            override fun onUpdate(state: SyncServiceState) {
                if (state == SyncServiceState.RUNNING) resumeSending(after = 0)
                serviceState.value = state
            }
        })
        handles += service.roomListService().state(object : RoomListServiceStateListener {
            override fun onUpdate(state: RoomListServiceState) { hasAnswer.value = state == RoomListServiceState.SETTING_UP || state == RoomListServiceState.RECOVERING || state == RoomListServiceState.RUNNING }
        })
        scope.launch { watch(service) }
        scope.launch { for (rooms in snapshots) try { publish(rooms) } catch (e: CancellationException) { throw e } catch (e: Exception) { problem("список чатов", e) } }
        val list = service.roomListService().allRooms()
        roomList = list
        val result = list.entriesWithDynamicAdapters(100u, object : RoomListEntriesListener {
            override fun onUpdate(roomEntriesUpdate: List<RoomListEntriesUpdate>) = guarded("список чатов") { apply(roomEntriesUpdate) }
        })
        entries = result
        handles += result.entriesStream()
        result.controller().setFilter(RoomListEntriesDynamicFilterKind.All(listOf(
            RoomListEntriesDynamicFilterKind.NonLeft, RoomListEntriesDynamicFilterKind.NonSpace, RoomListEntriesDynamicFilterKind.DeduplicateVersions,
        )))
        service.start()
        sync = service
        refill() // прошлый раз приложение могли закрыть раньше, чем всё вернулось
        // Это запрос к серверу. Подключение его не ждёт: на замершей сети он стоял бы полминуты.
        scope.launch { try { block(client.ignoredUsers().toSet()) } catch (e: CancellationException) { throw e } catch (e: Exception) { problem("заблокированные", e) } }
    }

    private val serviceState = MutableStateFlow(SyncServiceState.IDLE)
    /** Сервер ответил на этот запуск синхронизации. */
    private val hasAnswer = MutableStateFlow(false)

    /**
     * «На связи» только когда сервер ответил. Под VPN и при смене сети соединение иногда замирает без ошибки,
     * и SDK ждёт его полминуты: вместо этого пробуем заново. На медленной сети каждая следующая попытка вдвое терпеливее.
     */
    private suspend fun watch(service: SyncService) {
        var patience = 6_000L
        combine(serviceState, hasAnswer) { state, isHeard ->
            when (state) {
                SyncServiceState.RUNNING -> if (isHeard) LinkState.Online else LinkState.Connecting
                SyncServiceState.IDLE -> LinkState.Connecting
                SyncServiceState.OFFLINE, SyncServiceState.ERROR, SyncServiceState.TERMINATED -> LinkState.Offline
            }
        }.collectLatest { link ->
            _link.value = link
            if (link == LinkState.Online) patience = 6_000
            if (link != LinkState.Connecting || serviceState.value != SyncServiceState.RUNNING) return@collectLatest
            while (true) {
                delay(patience)
                patience = (patience * 2).coerceAtMost(48_000)
                // Отдельно от этого ожидания: перезапуск сам меняет состояние и прервал бы себя на полпути.
                scope.launch { starting.withLock { if (sync === service && serviceState.value == SyncServiceState.RUNNING && !hasAnswer.value) { service.stop(); service.start() } } }
            }
        }
    }

    /**
     * После сетевой ошибки SDK выключает отправку в этом чате и сам её не включает: без этого сообщения стояли бы до перезапуска.
     * Пока связи не было, в чат могли добавить постороннего, поэтому отправка продолжается только там, где состав прежний.
     */
    private fun resumeSending(after: Long) {
        scope.launch {
            delay(after)
            val same = mutableListOf<Room>()
            val held = mutableListOf<Room>()
            for (room in client.rooms()) if (room.membership() == Membership.JOINED) try { (if (change(room) == null) same else held) += room } catch (e: CancellationException) { throw e } catch (e: Exception) { problem("состав чата", e) }
            try { switch(same, held) } catch (e: CancellationException) { throw e } catch (e: Exception) { problem("отправка", e) }
        }
    }

    /** Включает отправку в чате, если его состав не изменился. */
    internal suspend fun resume(room: Room): RoomChange? = change(room).also { if (it == null) switch(on = listOf(room)) else switch(off = listOf(room)) }

    private suspend fun switch(on: List<Room> = emptyList(), off: List<Room> = emptyList()) = switching.withLock {
        val start = on.filter { it.id() !in flowing }
        val stop = off.filter { it.id() in flowing }
        val any = (start + stop).firstOrNull() ?: return@withLock
        any.timeline().use { switchQueues(it, start, stop) }
        flowing += start.map { it.id() }
        flowing -= stop.map { it.id() }.toSet()
    }

    suspend fun stop() { starting.withLock { sync?.stop() } }

    /** Освобождает базу и подписки: после этого объектом пользоваться нельзя. */
    suspend fun close() {
        stop()
        onSignal = null
        onRevoked = null
        onAdded = null
        handles.forEach { it.cancel() }
        scope.cancel()
    }

    // Список чатов

    @Synchronized
    private fun apply(updates: List<RoomListEntriesUpdate>) {
        val list = rooms.toMutableList()
        for (u in updates) when (u) {
            is RoomListEntriesUpdate.Append -> list += u.values
            RoomListEntriesUpdate.Clear -> list.clear()
            is RoomListEntriesUpdate.PushFront -> list.add(0, u.value)
            is RoomListEntriesUpdate.PushBack -> list.add(u.value)
            RoomListEntriesUpdate.PopFront -> list.removeFirstOrNull()
            RoomListEntriesUpdate.PopBack -> list.removeLastOrNull()
            is RoomListEntriesUpdate.Insert -> list.add(u.index.toInt(), u.value)
            is RoomListEntriesUpdate.Set -> list[u.index.toInt()] = u.value
            is RoomListEntriesUpdate.Remove -> list.removeAt(u.index.toInt())
            is RoomListEntriesUpdate.Truncate -> list.subList(u.length.toInt(), list.size).clear()
            is RoomListEntriesUpdate.Reset -> { list.clear(); list += u.values }
        }
        rooms = list
        for (room in list) if (room.membership() == Membership.INVITED) {
            if (joining.add(room.id())) scope.launch { try { accept(room) } catch (e: CancellationException) { throw e } catch (e: Exception) { joining.remove(room.id()); problem("приглашение", e) } }
        } else joining.remove(room.id()) // удалённого из группы могут добавить снова
        snapshots.trySend(list)
    }

    /** Чужих на сервере нет, поэтому приглашения внутри семьи принимаются сами. */
    private suspend fun accept(room: Room) {
        settling += room.id()
        try { join(room) } finally { settling -= room.id() }
    }

    private suspend fun join(room: Room) {
        // Кто и куда пригласил, становится известно чуть позже самого приглашения.
        var info = room.roomInfo()
        withTimeoutOrNull(3000) { while (info.inviter == null) { delay(50); info = room.roomInfo() } }
        room.join()
        // Название может отстать и от имени пригласившего: тогда группу выдаёт только состояние комнаты после входа.
        val by = info.inviter?.userId
        if (!info.isGroup) withTimeoutOrNull(10_000) { do { delay(100); info = room.roomInfo() } while (isArriving(info)) }
        if (!info.isGroup) return
        arrivals.put(info.id)
        onAdded?.invoke(info.id, info.rawName.orEmpty(), by)
        snapshots.trySend(rooms) // теперь у группы есть время, и она встанет в списке на своё место
    }

    private suspend fun publish(rooms: List<Room>) {
        val all = rooms.distinctBy { it.id() }.filter { it.membership() == Membership.JOINED }.mapNotNull { room ->
            val info = runCatching { room.roomInfo() }.getOrNull()?.takeUnless(::isArriving) ?: return@mapNotNull null
            var preview = ""
            var date: Long? = null
            var sender: String? = null
            var isContent = false
            // Одно непонятное сообщение не должно прятать остальные чаты.
            val latest = try { room.latestEvent() } catch (e: CancellationException) { throw e } catch (e: Exception) { problem("последнее сообщение", e); LatestEventValue.None }
            when (val last = latest) {
                is LatestEventValue.Remote -> if (last.content is TimelineItemContent.MsgLike) {
                    preview = (if (last.isOwn) "Вы: " else "") + ChatMessage.preview(last.content)
                    date = last.timestamp.toLong()
                    sender = last.sender.takeUnless { _ -> last.isOwn }
                    isContent = ChatMessage.isContent(last.content)
                }
                is LatestEventValue.Local -> {
                    preview = "Вы: " + ChatMessage.preview(last.content)
                    date = last.timestamp.toLong()
                }
                else -> {}
            }
            val peer = peer(info)
            // Первое увиденное запоминается сразу: постороннего могут добавить и раньше, чем чат откроют.
            if (peer != null && info.id !in settling) book.startDirect(info.id, peer)
            val isGroup = info.isGroup && peer == null
            ChatSummary(info.id, info.displayName ?: "Чат", peer,
                preview, date ?: if (isGroup) arrivals.get(info.id) else null, info.numUnreadMessages.toInt(), info.isFavourite, sender, isContent,
                isGroup = isGroup, size = info.activeMembersCount.toInt(), photo = info.avatarUrl.takeIf { isGroup })
        }
        // Двое открыли чат одновременно, и получилось две комнаты: для человека это всё равно один диалог.
        _chats.value = ChatOrder.merge(all)
    }

    /** Приглашение уже принято, а состав комнаты с сервера ещё не пришёл. */
    private fun isArriving(info: RoomInfo) = info.membership == Membership.JOINED && info.activeMembersCount == 0uL

    /**
     * Собеседник, если в комнате двое. Пометку личного чата SDK ставит позже, чем комната появляется, поэтому на неё не полагаемся.
     * Чат, где состав изменился, остаётся чатом с этим человеком: новый молча скрыл бы вмешательство.
     */
    private fun peer(info: RoomInfo): String? = book.peer(info.id)?.takeIf { info.activeMembersCount > 1uL }
        ?: if (!info.isGroup && info.activeMembersCount == 2uL) info.heroes.firstOrNull { it.userId != userId }?.userId else null

    /** Служебные события не считаются: у создателя комнаты и у приглашённого последним видно разное. */
    private suspend fun lastMessage(room: Room): Long? = when (val last = room.latestEvent()) {
        is LatestEventValue.Remote -> last.timestamp.toLong().takeIf { _ -> last.content is TimelineItemContent.MsgLike }
        is LatestEventValue.Local -> last.timestamp.toLong()
        else -> null
    }

    /** Личный чат с человеком: существующий или новый, всегда зашифрованный. */
    suspend fun directRoom(user: String): String = opening.withLock { // второе нажатие не создаёт второй чат
        suspend fun known() = client.rooms().filter { it.membership() == Membership.JOINED || it.membership() == Membership.INVITED }.map { it to it.roomInfo() }
        var found = known()
        // Чат от этого человека мог появиться только что: без этой паузы рядом возник бы второй.
        withTimeoutOrNull(5000) { while (found.any { isArriving(it.second) }) { delay(100); found = known() } }
        val chats = found.filter { (room, info) -> peer(info) == user || room.membership() == Membership.INVITED && !info.isGroup && info.inviter?.userId == user }
            .map { it.first to lastMessage(it.first) }
        chats.preferred({ it.second }, { it.first.id() })?.let { (room, _) ->
            if (room.membership() == Membership.INVITED) room.join()
            return room.id()
        }
        val id = client.createRoom(CreateRoomParameters(
            name = null, isEncrypted = true, isDirect = true, visibility = RoomVisibility.Private, preset = RoomPreset.TRUSTED_PRIVATE_CHAT,
            invite = listOf(user), historyVisibilityOverride = RoomHistoryVisibility.Invited,
        ))
        book.startDirect(id, user)
        client.awaitRoomRemoteEcho(id)
        id
    }

    suspend fun setPinned(chat: ChatSummary, on: Boolean) {
        // Диалог закреплён, если закреплена любая его комната: снимать нужно со всех.
        for (id in if (on) listOf(chat.id) else chat.rooms) (client.getRoom(id) ?: throw MatrixError.NotReady()).setIsFavourite(on, null)
    }

    /** Диалог целиком, с какой бы его комнаты он ни открылся. */
    suspend fun chat(roomId: String): ChatTimeline = ChatTimeline(roomId, room(roomId), this)

    internal suspend fun room(roomId: String): RoomTimeline {
        val room = client.getRoom(roomId) ?: throw MatrixError.NotReady()
        if (room.latestEncryptionState() != EncryptionState.ENCRYPTED) throw MatrixError.NotEncrypted()
        return RoomTimeline(room, room.timeline(), this)
    }

    /** Старая переписка этих чатов для поиска и списка вложений. После работы её надо закрыть. */
    fun archive(chats: List<ChatSummary>) = Archive(chats, this)

    /** Лента только для чтения: ничего не отмечает прочитанным. */
    internal suspend fun reading(roomId: String): RoomTimeline? =
        client.getRoom(roomId)?.takeIf { it.membership() == Membership.JOINED && it.latestEncryptionState() == EncryptionState.ENCRYPTED }?.let { RoomTimeline(it, it.timeline(), this, isPassive = true) }

    internal suspend fun subscribe(rooms: List<String>) { sync?.roomListService()?.setRoomSubscriptions(rooms) }

    internal suspend fun pins(roomId: String): RoomTimeline {
        val room = client.getRoom(roomId) ?: throw MatrixError.NotReady()
        return RoomTimeline(room, room.timelineWithConfiguration(TimelineConfiguration(TimelineFocus.PinnedEvents, TimelineFilter.All, "pin", DateDividerMode.DAILY, TimelineReadReceiptTracking.DISABLED, reportUtds = false)), this, isPassive = true)
    }

    // Сигналы звонка

    /** `device == null`: всем телефонам собеседника. */
    suspend fun send(signal: CallSignal, user: String, device: String?) {
        val result = client.sendEncryptedToDeviceMessage(CallSignal.EVENT_TYPE, mapOf(user to listOf(device ?: "*")), signal.encode())
        if (device != null && result.failures[user]?.contains(device) == true) throw MatrixError.NoDevices()
    }

    private fun receive(message: ToDeviceMessage) {
        // Незашифрованный сигнал отбрасывается: его мог составить сервер.
        val info = message.encryptionInfo ?: return
        val device = info.senderDeviceId ?: return
        val signal = CallSignal.decode(message.content) ?: return
        onSignal?.invoke(signal, SignalSender(info.senderId, device, info.shieldState == ShieldState.None))
    }
}

private fun <T> List<T>.preferred(date: (T) -> Long?, id: (T) -> String): T? = ChatOrder.preferred(this, date, id)

/** Ключи собеседников, увиденные при первом общении. */
internal class PinStore(private val file: File) {
    private val format = MapSerializer(String.serializer(), String.serializer())
    private fun load(): Map<String, String> = if (file.exists()) Json.decodeFromString(format, file.readText()) else emptyMap()

    @Synchronized fun check(user: String, key: String): Boolean {
        val all = load()
        all[user]?.let { return it == key }
        save(all + (user to key))
        return true
    }

    @Synchronized fun accept(user: String, key: String) = save(load() + (user to key))

    private fun save(all: Map<String, String>) {
        val next = File(file.path + ".new")
        next.writeText(Json.encodeToString(format, all))
        check(next.renameTo(file)) { "не удалось сохранить ключи собеседников" }
    }
}
