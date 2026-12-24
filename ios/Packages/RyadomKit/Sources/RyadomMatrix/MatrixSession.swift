import Foundation
import MatrixRustSDK
import RyadomCore

/// Всё, что нужно для входа без пароля. Хранится только в Keychain.
public struct StoredSession: Codable, Sendable {
    public var accessToken: String
    public var refreshToken: String?
    public let userID: String
    public let deviceID: String
    public let server: URL
    /// Ключ шифрования локальной базы SQLite.
    public let storeKey: Data
    /// Имя папки с базой. Новый вход получает новую папку.
    public let storeID: String
}

public enum MatrixError: LocalizedError, Sendable {
    case notEncrypted, untrustedIdentity(String), noDevices, notReady, needsRecoveryKey, peerNotReady, emptyFile, fileTooBig, mediaGone, roomChanged(RoomChange)
    /// Имена людей знает приложение, поэтому здесь только номер.
    case memberNotReady(String), memberChangedKey(String), emptyName, lastAdmin
    public var errorDescription: String? {
        switch self {
        case .notEncrypted: "Этот чат не зашифрован, поэтому отправка запрещена."
        case let .untrustedIdentity(name): "Ключ безопасности изменился: \(name). Сверьте его голосом, прежде чем продолжать."
        case .noDevices: "У собеседника нет устройства, на которое можно позвонить."
        case .notReady: "Подключение ещё не готово. Попробуйте через несколько секунд."
        case .emptyFile: "Файл пустой или его не удалось прочитать."
        case .fileTooBig: "Файл больше 200 МБ. Такие пока не отправляются."
        case .mediaGone: "Файл уже удалён с сервера. Он остался на телефонах, которые успели его скачать."
        case .roomChanged(.newcomers): "В группе новые люди. Посмотрите, кого добавили, и нажмите «Понятно»."
        case .roomChanged(.strangers): "В личном чате есть посторонний. Отправка и звонки остановлены."
        case .roomChanged(.renamed): "Личный чат стал группой. Отправка и звонки остановлены."
        case .peerNotReady: "Собеседник ещё завершает вход, и прочитать сообщение он бы не смог. Попробуйте через минуту."
        case .memberNotReady: "Этот человек ещё завершает вход. Попробуйте добавить через минуту."
        case .memberChangedKey: "У этого человека изменился ключ безопасности. Откройте чат с ним и подтвердите, что это он."
        case .emptyName: "У группы должно быть имя."
        case .lastAdmin: "Вы единственный администратор. Сначала назначьте администратором кого-нибудь ещё."
        case .needsRecoveryKey: "На этом телефоне ещё нет ваших ключей. Сначала введите ключ восстановления со старого телефона."
        }
    }
}

public struct ChatSummary: Identifiable, Equatable, Sendable {
    /// Комната, куда уйдёт новое сообщение.
    public let id: String
    /// Все комнаты с этим человеком. Их сообщения показываются одной лентой.
    public let rooms: [String]
    public let title: String
    public let peerID: String?
    public let preview: String
    public let date: Date?
    public let unread: Int
    public let isFavourite: Bool
    /// Сколько людей в группе. У личного чата `nil`.
    public let groupSize: Int?
    /// Кто написал последнее сообщение, если это группа и писали не вы.
    public let previewSender: String?
    public var isGroup: Bool { groupSize != nil }
}

public enum LinkState: Sendable { case connecting, online, offline }

private final class SessionDelegate: ClientSessionDelegate {
    let load: @Sendable () throws -> StoredSession
    let save: @Sendable (StoredSession) -> Void
    init(load: @escaping @Sendable () throws -> StoredSession, save: @escaping @Sendable (StoredSession) -> Void) {
        self.load = load
        self.save = save
    }
    func retrieveSessionFromKeychain(userId _: String) throws -> Session { try load().sdk }
    func saveSessionInKeychain(session: Session) {
        guard var stored = try? load() else { return }
        stored.accessToken = session.accessToken
        stored.refreshToken = session.refreshToken
        save(stored)
    }
}

private final class AuthDelegate: ClientDelegate {
    let onRevoked: @Sendable () -> Void
    init(_ f: @escaping @Sendable () -> Void) { onRevoked = f }
    func didReceiveAuthError(isSoftLogout _: Bool) { onRevoked() }
    func onBackgroundTaskErrorReport(taskName _: String, error _: BackgroundTaskFailureReason) {}
}

extension StoredSession {
    var sdk: Session {
        Session(accessToken: accessToken, refreshToken: refreshToken, userId: userID, deviceId: deviceID,
                homeserverUrl: server.absoluteString, oauthData: nil, slidingSyncVersion: .native)
    }
}

extension SlidingSyncVersion {
    /// Synapse отдаёт упрощённую синхронизацию по адресу с пометкой unstable (MSC4186).
    static let native = SlidingSyncVersion.unstable
}

/// Подключение к домашнему серверу. Шифрование включено всегда, и выключателя у него нет.
public final class MatrixSession: @unchecked Sendable {
    /// Процесс приложения и процесс расширения уведомлений делят одну базу.
    public enum Process: String, Sendable { case app, notifications }

    public let userID: String
    public let deviceID: String
    let client: Client
    private var sync: SyncService?
    private var roomList: RoomList?
    private var entries: RoomListEntriesWithDynamicAdaptersResult?
    private var handles: [TaskHandle] = []
    private var rooms: [Room] = []
    private var joining: Set<String> = []
    private var generation = 0
    private var sendFailures = 0
    /// Меняется только в `queue`.
    private var refilling: Task<Void, Never>?
    /// У кого при прошлой проверке ещё не было ключа. Меняется только в `queue`.
    private var newcomers: Set<String> = []
    private let queue = DispatchQueue(label: "ryadom.rooms")
    /// Чаты, где отправка стоит, пока человек не разберётся с составом.
    private var held: Set<String> = []
    var holding: Set<String> {
        get { queue.sync { held } }
        set { queue.sync { held = newValue } }
    }
    private var running: Set<String> = []
    private var isHeard = false
    private var watchdog: Task<Void, Never>?
    let downloads = Downloads()
    var resumed: Set<String> {
        get { queue.sync { running } }
        set { queue.sync { running = newValue } }
    }
    private let pins: PinStore
    let book: RoomBook
    private let arrivals: Arrivals
    /// Подпись телефона и резервная копия ключей настраиваются по сети и при плохой связи занимают минуты.
    private let encryptionReady: Task<Void, Never>

    public var onChats: (@Sendable ([ChatSummary]) -> Void)?
    public var onLink: (@Sendable (LinkState) -> Void)?
    public var onSignal: (@Sendable (CallSignal, SignalSender) -> Void)?
    public var onRevoked: (@Sendable () -> Void)?

    private init(client: Client, folder: URL) throws {
        self.client = client
        pins = PinStore(file: folder.appendingPathComponent("pins.json"))
        book = RoomBook(file: folder.appendingPathComponent("rooms.json"))
        arrivals = Arrivals(file: folder.appendingPathComponent("arrivals.json"))
        userID = try client.userId()
        deviceID = try client.deviceId()
        let encryption = client.encryption()
        encryptionReady = Task { await encryption.waitForE2eeInitializationTasks() }
    }

    // MARK: Вход

    private static func builder(server: URL, directory: URL, storeKey: Data, process: Process, delegate: ClientSessionDelegate) throws -> ClientBuilder {
        let data = directory.appendingPathComponent("data"), cache = directory.appendingPathComponent("cache")
        for folder in [data, cache] { try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true) }
        var builder = ClientBuilder()
            .homeserverUrl(url: server.absoluteString)
            .disableWellKnownLookup(disableWellKnownLookup: true) // адрес сервера задан приглашением и не меняется сам
            .slidingSyncVersionBuilder(versionBuilder: .native)
            .sqliteStore(config: SqliteStoreBuilder(dataPath: data.path, cachePath: cache.path)
                .highEntropyPassphrase(passphrase: storeKey, base64Variant: .padded))
            .crossProcessLockConfig(crossProcessLockConfig: .multiProcess(holderName: process.rawValue))
            .requestConfig(config: .init(retryLimit: 6, timeout: 30000, maxConcurrentRequests: nil, maxRetryTime: nil))
            .dmRoomDefinition(dmRoomDefinition: .twoMembers)
            // Ключи получают только устройства, подписанные владельцем. Подставленное
            // сервером устройство не сможет ни прочитать сообщение, ни подделать его.
            .roomKeyRecipientStrategy(strategy: .identityBasedStrategy)
            // OrLegacy нужен для ключей из резервной копии: у них нет сведений об устройстве отправителя.
            .decryptionSettings(decryptionSettings: .init(senderDeviceTrustRequirement: .crossSignedOrLegacy))
        if process == .app {
            builder = builder.autoEnableCrossSigning(autoEnableCrossSigning: true)
                .autoEnableBackups(autoEnableBackups: true)
                .backupDownloadStrategy(backupDownloadStrategy: .afterDecryptionFailure)
        }
        return builder.setSessionDelegate(sessionDelegate: delegate)
    }

    /// Первый вход с одноразовым паролем от сервера приглашений. Возвращается сразу после входа:
    /// шифрование достраивается в фоне, а если связь оборвалась, то при следующем запуске.
    public static func login(_ credentials: Credentials, deviceName: String, root: URL, storeKey: Data,
                             load: @escaping @Sendable () throws -> StoredSession,
                             save: @escaping @Sendable (StoredSession) -> Void) async throws -> (MatrixSession, StoredSession) {
        guard let server = URL(string: credentials.homeserver) else { throw URLError(.badURL) }
        let storeID = UUID().uuidString, folder = root.appendingPathComponent(storeID)
        let client: Client
        do {
            client = try await builder(server: server, directory: folder, storeKey: storeKey, process: .app,
                                       delegate: SessionDelegate(load: load, save: save)).build()
            try await client.login(username: credentials.userId, password: credentials.password, initialDeviceName: deviceName, deviceId: nil)
        } catch {
            try? FileManager.default.removeItem(at: folder) // следующая попытка начнёт с новой базы
            throw error
        }
        let s = try client.session()
        let stored = StoredSession(accessToken: s.accessToken, refreshToken: s.refreshToken, userID: s.userId, deviceID: s.deviceId,
                                   server: server, storeKey: storeKey, storeID: storeID)
        save(stored)
        return (try MatrixSession(client: client, folder: folder), stored)
    }

    public static func restore(_ stored: StoredSession, root: URL, process: Process, roomID: String? = nil,
                               load: @escaping @Sendable () throws -> StoredSession,
                               save: @escaping @Sendable (StoredSession) -> Void) async throws -> MatrixSession {
        let client = try await builder(server: stored.server, directory: root.appendingPathComponent(stored.storeID), storeKey: stored.storeKey,
                                       process: process, delegate: SessionDelegate(load: load, save: save)).build()
        if let roomID {
            try await client.restoreSessionWith(session: stored.sdk, roomLoadSettings: .one(roomId: roomID))
        } else {
            try await client.restoreSession(session: stored.sdk)
        }
        return try MatrixSession(client: client, folder: root.appendingPathComponent(stored.storeID))
    }

    public func logout() async throws { try await client.logout() }

    // MARK: Ключи

    /// Подписан ли этот телефон ключом владельца. Пока нет, собеседники его сообщениям не доверяют.
    public func isDeviceTrusted() async -> Bool {
        await encryptionReady.value
        return client.encryption().verificationState() == .verified
    }

    private final class Progress: EnableRecoveryProgressListener { func onUpdate(status _: EnableRecoveryProgress) {} }

    /// Создаёт ключ восстановления. Он нужен, чтобы новый телефон прочитал старую переписку.
    /// Прерванную попытку можно повторять: недоделанное на сервере заменяется.
    /// - Parameter replacing: заменить ключ, если на сервере он уже есть, а на телефоне не сохранился.
    /// - Returns: `nil`, если ключ уже есть, а заменять его не просили.
    public func createRecoveryKey(replacing: Bool) async throws -> String? {
        await encryptionReady.value
        let encryption = client.encryption()
        switch encryption.recoveryState() {
        case .enabled: return replacing ? try await encryption.resetRecoveryKey() : nil
        case .incomplete: throw MatrixError.needsRecoveryKey
        case .disabled, .unknown: break
        }
        do {
            return try await encryption.enableRecovery(waitForBackupsToUpload: false, key: nil, progressListener: Progress())
        } catch RecoveryError.BackupExistsOnServer where encryption.recoveryState() == .disabled {
            // Копия создана, но ответ сервера потерялся. Ключа от неё нет ни у кого, поэтому создаём заново.
            try await encryption.disableRecovery()
            return try await encryption.enableRecovery(waitForBackupsToUpload: false, key: nil, progressListener: Progress())
        }
    }

    public func recover(key: String) async throws {
        await encryptionReady.value
        try await client.encryption().recover(recoveryKey: key.trimmingCharacters(in: .whitespacesAndNewlines))
    }

    /// Ключ собеседника запоминается при первом общении. Если позже он стал другим,
    /// отправка и звонки останавливаются, пока человек сам не подтвердит новый ключ.
    public func hasChangedIdentity(_ user: String) async throws -> Bool {
        guard user != userID, let key = try await fingerprint(of: user) else { return false }
        return pins.check(user, key) == false
    }

    /// Сервер ответил, что ключей у человека ещё нет. Если ответа нет из-за связи, это не повод останавливать отправку.
    func lacksKeys(_ user: String) async -> Bool {
        guard user != userID else { return false }
        do {
            guard try await client.encryption().userIdentity(userId: user, fallbackToServer: true) != nil else {
                queue.sync { _ = newcomers.insert(user) }
                return true
            }
            // Ключ человека появляется чуть раньше, чем подпись его телефона, а без неё сообщение он не прочтёт.
            if queue.sync(execute: { newcomers.contains(user) }) {
                try? await Task.sleep(for: .seconds(5))
                queue.sync { _ = newcomers.remove(user) }
            }
            return false
        } catch { return false }
    }

    public func acceptIdentity(of user: String) async throws {
        guard let key = try await fingerprint(of: user) else { throw MatrixError.notReady }
        pins.accept(user, key)
    }

    public func fingerprint(of user: String) async throws -> String? {
        try await client.encryption().userIdentity(userId: user, fallbackToServer: true)?.masterKey()
    }

    /// Код, который двое сравнивают при встрече. `nil`, пока у собеседника нет ключа.
    public func safetyCode(with user: String) async throws -> [String]? {
        guard let mine = try await fingerprint(of: userID), let theirs = try await fingerprint(of: user) else { return nil }
        return SafetyCode.make((userID, mine), (user, theirs))
    }

    /// Заранее узнаёт ключи тех, чьих ещё нет. Без них телефон молча отбросил бы первый звонок от этого человека:
    /// вызову от неизвестного устройства доверять нельзя.
    public func learnKeys(of people: [String]) async {
        await encryptionReady.value
        for user in people where user != userID {
            if Task.isCancelled { return }
            if let known = try? await client.encryption().userIdentity(userId: user, fallbackToServer: false), known.masterKey() != nil { continue }
            _ = try? await client.encryption().userIdentity(userId: user, fallbackToServer: true)
        }
    }

    // MARK: Блокировка

    /// Сервер перестаёт присылать сообщения, приглашения и сигналы этого человека. Список общий для всех телефонов владельца.
    public func setBlocked(_ user: String, _ isBlocked: Bool) async throws {
        if isBlocked { try await client.ignoreUser(userId: user) } else { try await client.unignoreUser(userId: user) }
    }

    public func blocked() async throws -> [String] { try await client.ignoredUsers() }

    // MARK: Фото профиля

    /// Фото профиля не переписка: оно лежит на сервере без сквозного шифрования, и его видят все контакты.
    public func setPhoto(_ jpeg: Data?) async throws {
        if let jpeg { try await client.uploadAvatar(mimeType: "image/jpeg", data: jpeg) } else { try await client.removeAvatar() }
    }

    /// Адрес фото. По нему видно, что человек поставил новое.
    public func photoAddress(of user: String) async throws -> String? {
        let address = try await client.getProfile(userId: user).avatarUrl
        return address?.isEmpty == false ? address : nil
    }

    public func photo(at address: String) async throws -> Data {
        try await client.getMediaContent(mediaSource: MediaSource.fromUrl(url: address), progressWatcher: nil)
    }

    // MARK: Синхронизация

    private final class StateObserver: SyncServiceStateObserver {
        let f: @Sendable (SyncServiceState) -> Void
        init(_ f: @escaping @Sendable (SyncServiceState) -> Void) { self.f = f }
        func onUpdate(state: SyncServiceState) { f(state) }
    }
    private final class ListObserver: RoomListServiceStateListener {
        let f: @Sendable (RoomListServiceState) -> Void
        init(_ f: @escaping @Sendable (RoomListServiceState) -> Void) { self.f = f }
        func onUpdate(state: RoomListServiceState) { f(state) }
    }
    private final class RoomsObserver: RoomListEntriesListener {
        let f: @Sendable ([RoomListEntriesUpdate]) -> Void
        init(_ f: @escaping @Sendable ([RoomListEntriesUpdate]) -> Void) { self.f = f }
        func onUpdate(roomEntriesUpdate: [RoomListEntriesUpdate]) { f(roomEntriesUpdate) }
    }
    private final class SignalObserver: ToDeviceMessageListener {
        let f: @Sendable (ToDeviceMessage) -> Void
        init(_ f: @escaping @Sendable (ToDeviceMessage) -> Void) { self.f = f }
        func onMessage(message: ToDeviceMessage) { f(message) }
    }

    private final class IgnoredObserver: IgnoredUsersListener {
        let f: @Sendable () -> Void
        init(_ f: @escaping @Sendable () -> Void) { self.f = f }
        func call(ignoredUserIds _: [String]) { f() }
    }

    private final class QueueObserver: SendQueueRoomErrorListener {
        let f: @Sendable () -> Void
        init(_ f: @escaping @Sendable () -> Void) { self.f = f }
        func onError(roomId _: String, error _: ClientError) { f() }
    }

    /// После сетевой ошибки SDK останавливает отправку в этом чате и сам её не возобновляет.
    private func resumeSending(after seconds: Double) {
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(seconds))
            await self?.resumeQueues()
        }
    }

    /// Синхронизация считается запущенной ещё до ответа сервера, поэтому «на связи» говорим только после него.
    private func heard(_ isHeard: Bool) {
        queue.async {
            self.isHeard = isHeard
            guard isHeard else { return }
            self.watchdog?.cancel()
            self.watchdog = nil
            self.sendFailures = 0
            self.resumeSending(after: 0)
            self.onLink?(.online)
        }
    }

    /// Замершее соединение отпустило бы запрос только через полминуты. Не дождавшись ответа, начинаем его заново.
    private func watchStart() {
        queue.async {
            guard !self.isHeard, self.watchdog == nil else { return }
            self.watchdog = Task { [weak self] in
                for pause in [6.0, 12, 24, 48] {
                    try? await Task.sleep(for: .seconds(pause))
                    guard !Task.isCancelled, let self, let sync = self.sync else { return }
                    await sync.stop()
                    guard !Task.isCancelled else { return }
                    await sync.start()
                }
                self?.queue.async { self?.watchdog = nil }
            }
        }
    }

    public func start() async throws {
        if let sync {
            await sync.start()
            watchStart()
            return
        }
        // Неушедшее в прошлый раз ждёт проверки состава чатов: очереди включит `resumeQueues`, когда появится связь.
        await client.enableAllSendQueues(enable: false)
        handles = [] // прошлая попытка могла оборваться на середине
        // Подписка на сигналы раньше синхронизации, иначе можно потерять предложение звонка.
        handles.append(client.subscribeToCustomToDeviceMessages(eventTypes: [CallSignal.eventType], listener: SignalObserver { [weak self] message in
            self?.receive(message)
        }))
        if let handle = try client.setDelegate(delegate: AuthDelegate { [weak self] in self?.onRevoked?() }) { handles.append(handle) }
        handles.append(client.subscribeToSendQueueStatus(listener: QueueObserver { [weak self] in
            guard let self else { return }
            queue.async {
                self.sendFailures += 1
                self.resumeSending(after: min(3 * pow(1.7, Double(self.sendFailures - 1)), 60))
            }
        }))
        handles.append(client.subscribeToIgnoredUsers(listener: IgnoredObserver { [weak self] in
            guard let self else { return }
            queue.async {
                self.refilling?.cancel()
                self.refilling = Task { await self.refill() }
            }
        }))
        let service = try await client.syncService().withOfflineMode().withSharePos(enable: true).finish()
        sync = service
        handles.append(service.state(listener: StateObserver { [weak self] state in
            switch state {
            case .running:
                guard let self else { return }
                queue.async { if self.isHeard { self.resumeSending(after: 0); self.onLink?(.online) } }
            case .offline, .error, .terminated: self?.onLink?(.offline)
            case .idle: self?.onLink?(.connecting)
            }
        }))
        handles.append(service.roomListService().state(listener: ListObserver { [weak self] state in
            switch state {
            case .settingUp, .recovering, .running: self?.heard(true)
            case .initial, .error, .terminated: self?.heard(false)
            }
        }))
        let list = try await service.roomListService().allRooms()
        roomList = list
        let result = list.entriesWithDynamicAdapters(pageSize: 100, listener: RoomsObserver { [weak self] updates in self?.apply(updates) })
        entries = result
        handles.append(result.entriesStream())
        _ = result.controller().setFilter(kind: .all(filters: [.nonLeft, .nonSpace, .deduplicateVersions]))
        await service.start()
        watchStart()
    }

    public func stop() async {
        queue.sync { watchdog?.cancel(); watchdog = nil; isHeard = false }
        await sync?.stop()
    }

    // MARK: Список чатов

    private func apply(_ updates: [RoomListEntriesUpdate]) {
        queue.async { [weak self] in
            guard let self else { return }
            for update in updates {
                switch update {
                case let .append(values): rooms += values
                case .clear: rooms = []
                case let .pushFront(value): rooms.insert(value, at: 0)
                case let .pushBack(value): rooms.append(value)
                case .popFront: if !rooms.isEmpty { rooms.removeFirst() }
                case .popBack: _ = rooms.popLast()
                case let .insert(index, value): rooms.insert(value, at: Int(index))
                case let .set(index, value): rooms[Int(index)] = value
                case let .remove(index): rooms.remove(at: Int(index))
                case let .truncate(length): rooms = Array(rooms.prefix(Int(length)))
                case let .reset(values): rooms = values
                }
            }
            let snapshot = rooms
            generation += 1
            let current = generation
            for room in snapshot where room.membership() == .invited && joining.insert(room.id()).inserted {
                // Чужих на сервере нет, поэтому приглашения принимаются сами.
                Task {
                    try? await room.join()
                    self.forgetJoin(room.id()) // удалённого из группы могут пригласить снова
                }
            }
            Task { await self.publish(snapshot, current) }
        }
    }

    /// Когда меняется список заблокированных, SDK стирает сохранённую переписку всех комнат, и строки чатов пустеют.
    /// Догружаем последние сообщения, не дожидаясь, пока чат откроют.
    private func refill() async {
        for pause in [0.5, 2, 6] { // стирание идёт не сразу, а сеть может подвести
            try? await Task.sleep(for: .seconds(pause))
            for room in client.rooms() where room.membership() == .joined {
                guard !Task.isCancelled else { return }
                guard await Self.lastMessage(room) == nil, let timeline = try? await room.timeline() else { continue }
                for _ in 0 ..< 3 { // последними могли быть служебные события
                    guard let isStart = try? await timeline.paginateBackwards(numEvents: 20), !isStart, await Self.lastMessage(room) == nil else { break }
                }
            }
            queue.async {
                self.generation += 1
                let snapshot = self.rooms, current = self.generation
                Task { await self.publish(snapshot, current) }
            }
        }
    }

    private func forgetJoin(_ id: String) { queue.async { self.joining.remove(id) } }

    private func publish(_ rooms: [Room], _ number: Int) async {
        var chats: [ChatSummary] = []
        for room in rooms where room.membership() == .joined {
            guard let info = try? await room.roomInfo() else { continue }
            let last = await Self.lastMessage(room)
            let isGroup = info.isGroup
            let preview = last.map { ($0.isOwn ? "Вы: " : "") + $0.text } ?? (isGroup ? "Группа создана" : "")
            // У новой группы сообщений ещё нет, но стоять она должна вверху, а не в конце списка.
            let date = last?.date ?? (isGroup ? arrivals.date(info.id) : nil)
            chats.append(ChatSummary(id: info.id, rooms: [info.id], title: info.displayName ?? "Чат", peerID: peer(info),
                                     preview: preview, date: date, unread: Int(info.numUnreadMessages), isFavourite: info.isFavourite,
                                     groupSize: isGroup ? Int(info.activeMembersCount) : nil, previewSender: isGroup && last?.isOwn == false ? last?.sender : nil))
        }
        let result = Self.joined(chats)
        queue.async { if number == self.generation { self.onChats?(result) } } // устаревший снимок не затирает новый
    }

    /// Собеседник, если в комнате двое. Пометку личного чата SDK ставит позже, чем появляется комната, поэтому на неё не полагаемся.
    private func peer(_ info: RoomInfo) -> String? {
        guard !info.isGroup, info.isDm || info.activeMembersCount == 2 else { return nil }
        return info.heroes.first { $0.userId != userID }?.userId
    }

    /// Второй чат с тем же человеком появляется, если двое начали его одновременно. В списке это одна строка.
    static func joined(_ chats: [ChatSummary]) -> [ChatSummary] {
        chats.compactMap { chat in
            guard let peer = chat.peerID else { return chat }
            let same = chats.filter { $0.peerID == peer }
            if same.count == 1 { return chat }
            guard preferred(same.map { ($0.id, $0.date) }) == chat.id else { return nil }
            return ChatSummary(id: chat.id, rooms: same.map(\.id).sorted(), title: chat.title, peerID: peer, preview: chat.preview, date: chat.date,
                               unread: same.reduce(0) { $0 + $1.unread }, isFavourite: same.contains(where: \.isFavourite),
                               groupSize: nil, previewSender: nil)
        }
    }

    /// Служебные события, например создание чата, сообщением не считаются.
    private static func lastMessage(_ room: Room) async -> (text: String, date: Date, isOwn: Bool, sender: String)? {
        switch await room.latestEvent() {
        case let .remote(timestamp, sender, isOwn, _, content):
            guard case .msgLike = content else { return nil }
            return (ChatMessage.preview(content), timestamp.date, isOwn, sender)
        case let .local(timestamp, sender, _, content, _): return (ChatMessage.preview(content), timestamp.date, true, sender)
        default: return nil
        }
    }

    /// Из нескольких чатов с одним человеком оба телефона должны выбрать один и тот же: где новее сообщение,
    /// а при равенстве с меньшим номером. Версия Android выбирает так же.
    static func preferred(_ rooms: [(id: String, date: Date?)]) -> String? {
        rooms.min { a, b in
            let first = a.date ?? .distantPast, second = b.date ?? .distantPast
            return first == second ? a.id < b.id : first > second
        }?.id
    }

    /// Сразу после принятия приглашения участники ещё не загружены. Не дождавшись их, мы создали бы второй чат.
    private static func filledInfo(_ room: Room) async -> RoomInfo? {
        for _ in 0 ..< 25 {
            guard let info = try? await room.roomInfo() else { return nil }
            if info.activeMembersCount > 0 { return info }
            try? await Task.sleep(for: .milliseconds(200))
        }
        return nil
    }

    private func existingRoom(with user: String) async -> String? {
        var found: [(id: String, date: Date?)] = []
        for room in client.rooms() where room.membership() == .joined || room.membership() == .invited {
            guard let info = await Self.filledInfo(room), !info.isGroup, info.activeMembersCount == 2, info.heroes.contains(where: { $0.userId == user }) else { continue }
            if room.membership() == .invited { guard (try? await room.join()) != nil else { continue } }
            found.append((room.id(), await Self.lastMessage(room)?.date))
        }
        return Self.preferred(found)
    }

    #if DEBUG
    /// Вторая комната с тем же человеком: только для проверки склейки.
    public func secondRoom(with user: String) async throws -> String { try await newRoom(with: user) }
    /// Вмешательство в чат: только для проверки.
    public func intrude(_ user: String, room id: String) async throws { try await client.getRoom(roomId: id)?.inviteUserById(userId: user) }
    public func hasJoined(_ room: String) -> Bool { (try? client.getRoom(roomId: room))??.membership() == .joined }
    #endif

    /// Личный чат с человеком: существующий или новый, всегда зашифрованный.
    public func directRoom(with user: String) async throws -> String {
        if let id = await existingRoom(with: user) { return id }
        // Чат, где состав изменился, остаётся чатом с этим человеком: новый скрыл бы вмешательство.
        for id in book.rooms(with: user) where try client.getRoom(roomId: id)?.membership() == .joined { return id }
        if let room = try client.getDmRoom(userId: user), room.membership() != .left { return room.id() }
        return try await newRoom(with: user)
    }

    /// Перед звонком нужен общий чат: только через него телефоны узнают ключи друг друга и новые устройства.
    /// Если собеседник ещё не вошёл в чат, ждём недолго: его телефон мог только что проснуться.
    public func prepareCall(with user: String) async throws {
        let id = try await directRoom(with: user)
        for id in Set(book.rooms(with: user) + [id]) {
            guard let room = try client.getRoom(roomId: id), room.membership() == .joined else { continue }
            if let change = try await change(in: room) { throw MatrixError.roomChanged(change) }
        }
        guard let room = try client.getRoom(roomId: id) else { return }
        for step in 0 ..< 50 {
            if let info = try? await room.roomInfo(), info.joinedMembersCount >= 2 {
                if step > 0 { try await Task.sleep(for: .seconds(1)) } // собеседник вошёл только что и запрашивает ключи
                return
            }
            try await Task.sleep(for: .milliseconds(200))
        }
    }

    private func newRoom(with user: String) async throws -> String {
        let id = try await client.createRoom(request: .init(
            name: nil, isEncrypted: true, isDirect: true, visibility: .private, preset: .trustedPrivateChat,
            invite: [user], historyVisibilityOverride: .invited))
        _ = try await client.awaitRoomRemoteEcho(roomId: id)
        book.start(id, .direct(user))
        return id
    }

    public func chat(_ roomID: String) async throws -> Dialog { try await chat([roomID]) }

    public func chat(_ rooms: [String]) async throws -> Dialog {
        var parts: [ChatTimeline] = []
        for room in rooms { parts.append(try await timeline(room)) }
        return Dialog(parts)
    }

    /// Лента, в которой одни вложения.
    public func media(_ rooms: [String]) async throws -> Dialog { try await part(rooms, only: [.image, .video, .audio, .file]) }
    /// Лента для поиска: всё, где бывает текст.
    func texts(_ rooms: [String]) async throws -> Dialog { try await part(rooms, only: [.text, .image, .video, .audio, .file]) }

    private func part(_ rooms: [String], only types: [RoomMessageEventMessageType]) async throws -> Dialog {
        var parts: [ChatTimeline] = []
        for id in rooms {
            guard let room = try client.getRoom(roomId: id) else { throw MatrixError.notReady }
            parts.append(try await ChatTimeline(room: room, session: self, only: types))
        }
        return Dialog(parts)
    }

    /// Открытый чат: только для него сервер присылает закреплённые сообщения, а после обрыва связи больше пропущенных.
    func watch(_ rooms: [String]) async { try? await sync?.roomListService().setRoomSubscriptions(roomIds: rooms) }

    private func timeline(_ roomID: String) async throws -> ChatTimeline {
        guard let room = try client.getRoom(roomId: roomID) else { throw MatrixError.notReady }
        guard try await room.latestEncryptionState() == .encrypted else { throw MatrixError.notEncrypted }
        return try await ChatTimeline(room: room, session: self)
    }

    public func setFavourite(_ roomID: String, _ on: Bool) async throws {
        guard let room = try client.getRoom(roomId: roomID) else { throw MatrixError.notReady }
        try await room.setIsFavourite(isFavourite: on, tagOrder: nil)
    }

    // MARK: Push

    public func registerPusher(token: String, appID: String, deviceName: String) async throws {
        // Адрес виден только Synapse внутри сети Docker. Содержимое событий туда не попадает.
        try await client.setPusher(identifiers: .init(pushkey: token, appId: appID),
                                   kind: .http(data: .init(url: "http://gate:8081/_matrix/push/v1/notify", format: .eventIdOnly, defaultPayload: nil)),
                                   appDisplayName: "Рядом", deviceDisplayName: deviceName, profileTag: nil, lang: "ru", append: false)
    }

    /// Текст уведомления. Расшифровка происходит на самом телефоне.
    public func notificationText(roomID: String, eventID: String) async throws -> (sender: String, room: String?, body: String)? {
        let notifications = try await client.notificationClient(processSetup: .multipleProcesses)
        guard case let .event(item) = try await notifications.getNotification(roomId: roomID, eventId: eventID) else { return nil }
        let sender = item.senderInfo.displayName ?? "Рядом"
        guard case let .timeline(event) = item.event, case let .messageLike(content) = try event.content(),
              case let .roomMessage(type, _) = content else { return (sender, nil, "Новое сообщение") }
        return (sender, item.roomInfo.isDm ? nil : item.roomInfo.displayName, ChatMessage.text(of: type))
    }

    // MARK: Сигналы звонка

    /// `device == nil`: всем телефонам собеседника.
    public func send(_ signal: CallSignal, to user: String, device: String?) async throws {
        let json = String(decoding: try JSONEncoder().encode(signal), as: UTF8.self)
        let result = try await client.sendEncryptedToDeviceMessage(eventType: CallSignal.eventType, recipients: [user: [device ?? "*"]], content: json)
        if let device, result.failures[user]?.contains(device) == true { throw MatrixError.noDevices }
    }

    private func receive(_ message: ToDeviceMessage) {
        // Незашифрованный сигнал отбрасывается: его мог составить сервер.
        guard let info = message.encryptionInfo, let device = info.senderDeviceId,
              let signal = try? JSONDecoder().decode(CallSignal.self, from: Data(message.content.utf8)) else { return }
        onSignal?(signal, SignalSender(userID: info.senderId, deviceID: device, isTrusted: info.shieldState == .none))
    }
}

/// Когда группа впервые появилась на этом телефоне.
final class Arrivals: @unchecked Sendable {
    private let file: URL
    private let lock = NSLock()
    private var all: [String: Date]
    init(file: URL) {
        self.file = file
        all = (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode([String: Date].self, from: $0) } ?? [:]
    }

    func date(_ room: String) -> Date {
        lock.lock(); defer { lock.unlock() }
        if let known = all[room] { return known }
        let now = Date()
        all[room] = now
        try? JSONEncoder().encode(all).write(to: file, options: .atomic)
        return now
    }
}

/// Ключи собеседников, увиденные при первом общении.
final class PinStore: @unchecked Sendable {
    private let file: URL
    private let lock = NSLock()
    init(file: URL) { self.file = file }

    private func load() -> [String: String] { (try? Data(contentsOf: file)).flatMap { try? JSONDecoder().decode([String: String].self, from: $0) } ?? [:] }

    func check(_ user: String, _ key: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        var all = load()
        if let known = all[user] { return known == key }
        all[user] = key
        save(all)
        return true
    }

    func accept(_ user: String, _ key: String) {
        lock.lock(); defer { lock.unlock() }
        var all = load()
        all[user] = key
        save(all)
    }

    private func save(_ all: [String: String]) {
        guard let data = try? JSONEncoder().encode(all) else { return }
        try? data.write(to: file, options: .atomic)
    }
}

extension SlidingSyncVersionBuilder { static let native = SlidingSyncVersionBuilder.unstable }

extension Timestamp { var date: Date { Date(timeIntervalSince1970: Double(self) / 1000) } }
