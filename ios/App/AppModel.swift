import AVFoundation
import LocalAuthentication
import Observation
import RyadomCore
import RyadomMatrix
import SwiftUI
import UserNotifications

enum AppInfo {
    static var version: String {
        let info = Bundle.main.infoDictionary
        return "\(info?["CFBundleShortVersionString"] as? String ?? "") (\(info?["CFBundleVersion"] as? String ?? ""))"
    }
    static let bundleID = Bundle.main.bundleIdentifier ?? ""
    /// Токены push из сборки, установленной напрямую из Xcode, действуют только в песочнице Apple.
    static var isSandbox: Bool {
        #if DEBUG
        true
        #else
        false
        #endif
    }
    static var supportsPush: Bool {
        #if FREE_SIGNING
        false
        #else
        true
        #endif
    }
    static let deviceModel: String = {
        var info = utsname()
        uname(&info)
        return withUnsafeBytes(of: &info.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
    }()
}

/// Заявка, которая ждёт решения администратора. Переживает перезапуск приложения.
struct JoinRequest: Codable {
    let server: URL
    let claimID: String
    let displayName: String
    let familyName: String
    let key: Data
    /// Администратор уже согласился, осталось войти.
    var isApproved: Bool?

    var deviceKey: DeviceKey? { try? DeviceKey(rawRepresentation: key) }
    var pairingCode: String { deviceKey.map { PairingCode.make(claimID: claimID, publicKey: $0.publicKey) } ?? "" }
}

@MainActor @Observable
final class AppModel {
    enum Stage: Equatable { case launching, welcome, waiting, rejected, needsRecovery, main, revoked }

    private(set) var stage = Stage.launching
    private(set) var request: JoinRequest?
    private(set) var me: Me? = SharedStore.read(Me.self, "me.json")
    private(set) var members: [Member] = SharedStore.read([Member].self, "members.json") ?? []
    /// Люди из общих чатов и поиска, которых нет в контактах.
    private(set) var others: [String: Member] = SharedStore.read([String: Member].self, "others.json") ?? [:]
    private(set) var blocked: Set<String> = SharedStore.read(Set<String>.self, "blocked.json") ?? [] {
        didSet { if blocked != oldValue { SharedStore.write(blocked, "blocked.json") } }
    }
    private(set) var chats: [ChatSummary] = []
    private(set) var link = LinkState.connecting
    private(set) var pendingClaims: [PendingClaim] = []
    private(set) var isLocked = false
    private(set) var recoveryKey: String?
    /// Что мешает войти прямо сейчас. Вход при этом повторяется сам.
    private(set) var joinTrouble: String?
    var invite: InviteLink?
    var alert: String?
    var tab = Tab.chats
    let permissions = Permissions()
    /// «Не сейчас» действует до следующего запуска.
    var isNameLater = false
    /// Короткое имя предлагаем один раз, дальше оно ждёт в профиле.
    var isUsernameLater = UserDefaults.standard.bool(forKey: "username-later") { didSet { UserDefaults.standard.set(isUsernameLater, forKey: "username-later") } }
    var chatPath: [String] = []

    enum Tab: Hashable { case chats, contacts, calls, settings }

    let calls = CallCenter()
    @ObservationIgnored private var matrix: MatrixSession?
    @ObservationIgnored private var connecting: Task<(MatrixSession, GateClient), Error>?
    @ObservationIgnored private var polling: Task<Void, Never>?
    @ObservationIgnored private var creatingKey: Task<Void, Error>?
    @ObservationIgnored private var alertToken: String?
    @ObservationIgnored private var backgroundedAt: Date?
    /// О ком уже спрашивали сервер. Удалённых людей в контактах не будет, и спрашивать о них снова незачем.
    @ObservationIgnored private var askedAbout: Set<String> = []
    @ObservationIgnored private var hasLearned = false
    @ObservationIgnored private var asked: Set<String> = []
    @ObservationIgnored private var toAsk: Set<String> = []

    var contacts: [Member] { members.filter { $0.userId != me?.userId } }
    /// Чаты с заблокированными скрыты, пока человека не разблокируют.
    let presence = Presence()

    var visibleChats: [ChatSummary] { blocked.isEmpty ? chats : chats.filter { !($0.peerID.map(blocked.contains) ?? false) } }
    var unread: Int { visibleChats.reduce(0) { $0 + $1.unread } }
    /// Писать можно любому найденному, а звонить только своим контактам. То же правило проверяет сервер.
    func canCall(_ user: String) -> Bool { me?.canInvite != true || isContact(user) }
    /// Перезвонить из истории: на вкладке «Звонки» или из переписки.
    func callBack(_ item: CallHistoryItem) {
        guard let member = person(item.peer) else { return }
        if canCall(member.userId) { calls.start(to: member, video: item.isVideo == true) } else { calls.notice = "Чтобы позвонить, сначала добавьте человека в контакты." }
    }
    func isContact(_ user: String) -> Bool { members.contains { $0.userId == user } }
    func name(of user: String) -> String { person(user)?.displayName ?? "Участник" }

    /// То же, но без вопроса серверу.
    func known(_ user: String) -> Member? { members.first { $0.userId == user } ?? others[user] }

    /// Контакт или человек из общего чата. О незнакомом один раз за запуск спрашивает сервер, и имя появляется чуть позже.
    func person(_ user: String) -> Member? {
        if let member = members.first(where: { $0.userId == user }) { return member }
        wonder(user)
        return others[user]
    }

    private func wonder(_ user: String) {
        guard me?.canInvite == true, user.hasPrefix("@"), asked.insert(user).inserted else { return }
        toAsk.insert(user)
        guard toAsk.count == 1 else { return }
        Task {
            try? await Task.sleep(for: .milliseconds(200)) // собираем всех с экрана в один запрос
            let users = Array(toAsk)
            toAsk = []
            for start in stride(from: 0, to: users.count, by: 200) {
                let part = Array(users[start ..< min(start + 200, users.count)])
                do { meet(try await connect().1.people(part)) } catch { asked.subtract(part) }
            }
        }
    }

    func meet(_ people: [Member]) {
        guard !people.isEmpty, stage != .revoked, stage != .welcome else { return }
        for person in people { others[person.userId] = person }
        SharedStore.write(others, "others.json")
        saveNames()
    }

    private func saveNames() {
        var names = others.mapValues(\.displayName)
        for member in members { names[member.userId] = member.displayName }
        SharedStore.names = names
    }
    func title(of chat: ChatSummary) -> String { chat.peerID.map(name(of:)) ?? chat.title }

    init() {
        PackShelf.shared.gate = { [weak self] in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect().1
        }
        GifShelf.shared.gate = { [weak self] in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect().1
        }
        MediaStore.shared.session = { [weak self] in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect().0
        }
        PhotoStore.shared.address = { [weak self] user in
            guard let self else { throw MatrixError.notReady }
            let session = try await self.connect().0
            return try await user.hasPrefix("!") ? session.groupPhotoAddress(user) : session.photoAddress(of: user)
        }
        PhotoStore.shared.download = { [weak self] address in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect().0.photo(at: address)
        }
        presence.gate = { [weak self] in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect().1
        }
        calls.services = { [weak self] in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect()
        }
        VoiceAudio.isCalling = { [weak self] in self?.calls.current != nil }
        calls.whoIs = { [weak self] user in
            guard let self, !self.blocked.contains(user) else { return false }
            if SharedStore.names[user] != nil { return true }
            guard let found = try? await self.connect().1.people([user]) else { return false }
            self.meet(found)
            return !found.isEmpty
        }
        calls.onIdle = { [weak self] in
            if self?.backgroundedAt != nil { Task { await self?.matrix?.stop() } }
        }
    }

    // MARK: Запуск

    func launch() async {
        guard stage == .launching else { return }
        #if DEBUG
        if Demo.isOn { return showDemo() }
        #endif
        // Keychain переживает удаление приложения, а база с ключами нет: такой вход уже не восстановить.
        if let old = try? SharedStore.loadSession(), !FileManager.default.fileExists(atPath: SharedStore.root.appendingPathComponent(old.storeID).path) {
            for key in ["session", "join", "recovery-needed"] { Keychain.delete(key) }
        }
        if (try? SharedStore.loadSession()) != nil {
            isLocked = lockEnabled
            // Интерфейс открывается сразу, сеть догоняет.
            stage = Keychain.read(Bool.self, "recovery-needed") == true ? .needsRecovery : .main
            calls.startVoIPPush()
            await refresh()
        } else if let saved = Keychain.read(JoinRequest.self, "join") {
            request = saved
            stage = .waiting
            pollClaim()
        } else {
            stage = .welcome
        }
    }

    func open(_ url: URL) {
        guard let link = InviteLink(url.absoluteString) else { return }
        if stage == .launching { invite = link; return } // приложение открыли самой ссылкой
        guard stage == .welcome || stage == .rejected else {
            alert = "На этом телефоне уже выполнен вход."
            return
        }
        stage = .welcome
        invite = link
    }

    /// Одно подключение на всех: экран, push и звонок не создают вторых экземпляров.
    func connect() async throws -> (MatrixSession, GateClient) {
        if let connecting {
            do {
                let services = try await connecting.value
                try await services.0.start() // после фона синхронизация стоит, и VoIP push должен её разбудить
                return services
            } catch { self.connecting = nil }
        }
        let task = Task { () throws -> (MatrixSession, GateClient) in
            let stored = try SharedStore.loadSession()
            let session: MatrixSession
            if let matrix { session = matrix } else {
                session = try await MatrixSession.restore(stored, root: SharedStore.root, process: .app,
                                                          load: { try SharedStore.loadSession() }, save: { SharedStore.saveSession($0) })
            }
            attach(session)
            try await session.start()
            return (session, Self.gate(stored.server))
        }
        connecting = task
        return try await task.value
    }

    private static func gate(_ server: URL) -> GateClient { GateClient(server: server, token: { try SharedStore.loadSession().accessToken }) }

    private func attach(_ session: MatrixSession) {
        matrix = session
        recoveryKey = Keychain.read(String.self, "recovery-" + session.userID, synced: true) ?? Keychain.read(String.self, "recovery-" + session.userID)
        session.onChats = { chats in Task { @MainActor [weak self] in self?.show(chats) } }
        session.onLink = { link in Task { @MainActor [weak self] in self?.link = link } }
        session.onSignal = { signal, sender in Task { @MainActor [weak self] in self?.calls.receive(signal, from: sender) } }
        session.onRevoked = { Task { @MainActor [weak self] in self?.wipe(revoked: true) } }
    }

    private func show(_ list: [ChatSummary]) {
        chats = list
        // Написал тот, кого ещё нет в контактах: значит, он только что вошёл.
        let strangers = Set(list.compactMap(\.peerID)).subtracting(members.map(\.userId)).subtracting(askedAbout)
        if !strangers.isEmpty, stage == .main {
            askedAbout.formUnion(strangers)
            Task { await refresh() }
        }
        UNUserNotificationCenter.current().setBadgeCount(unread)
        keepMedia()
    }

    private func keepMedia() {
        guard stage == .main, let matrix, let gate = mediaGate else { return }
        MediaStore.shared.keep(chats, session: matrix, gate: gate)
    }

    private var mediaGate: GateClient? { (try? SharedStore.loadSession()).map { Self.gate($0.server) } }

    /// Стирает файл своего сообщения, удалённого у всех, и здесь, и на сервере.
    func deleteMedia(of message: ChatMessage) async {
        guard message.isOwn, let item = message.attachment, let id = message.eventID, let gate = mediaGate else { return }
        await MediaStore.shared.keeper.delete(item, eventID: id, gate: gate)
    }

    // MARK: Регистрация

    func submit(_ link: InviteLink, code: String, name: String, birthday: Birthday?) async throws {
        let key = DeviceKey()
        let result = try await GateClient(server: link.server).claim(link, code: code, key: key, deviceModel: AppInfo.deviceModel, name: name, birthday: birthday)
        let request = JoinRequest(server: link.server, claimID: result.claimId, displayName: result.displayName,
                                  familyName: result.familyName, key: key.rawRepresentation, isApproved: result.status == "approved")
        Keychain.write(request, "join")
        self.request = request
        invite = nil
        stage = .waiting
        pollClaim()
    }

    private func pollClaim() {
        polling?.cancel()
        joinTrouble = nil
        polling = Task {
            guard let request, let key = request.deviceKey else { stage = .welcome; return }
            let open = GateClient(server: request.server)
            var pause = 3.0
            while !Task.isCancelled {
                do {
                    switch try await open.claimStatus(request.claimID, key: key) {
                    case "approved":
                        self.request?.isApproved = true
                        try await signIn(request, key: key)
                        return
                    case "pending":
                        joinTrouble = nil
                        pause = 3
                    default:
                        cancelRequest()
                        stage = .rejected
                        return
                    }
                } catch let error as GateError where error.code == "invite_invalid" || error.code == "state" {
                    cancelRequest()
                    stage = .rejected
                    return
                } catch {
                    guard !Task.isCancelled else { return }
                    joinTrouble = error.userText
                    pause = min(pause * 1.6, 30) // частые повторы упёрлись бы в ограничение входов на сервере
                }
                try? await Task.sleep(for: .seconds(pause))
            }
        }
    }

    func cancelRequest() {
        polling?.cancel()
        Keychain.delete("join")
        request = nil
        joinTrouble = nil
        stage = .welcome
    }

    /// Как только вход сохранён, приложение открывается. Всё, что после этого требует сети,
    /// доделывает `refresh()`, поэтому обрыв связи или перезапуск ничего не теряют.
    private func signIn(_ request: JoinRequest, key: DeviceKey) async throws {
        let credentials = try await GateClient(server: request.server).redeem(request.claimID, key: key)
        if credentials.newDevice { Keychain.write(true, "recovery-needed") } else { Keychain.delete("recovery-needed") }
        let storeKey = Data((0 ..< 32).map { _ in UInt8.random(in: 0 ... 255) }) // SystemRandomNumberGenerator криптостойкий
        let (session, stored) = try await MatrixSession.login(credentials, deviceName: UIDevice.current.model, root: SharedStore.root, storeKey: storeKey,
                                                              load: { try SharedStore.loadSession() }, save: { SharedStore.saveSession($0) })
        guard !Task.isCancelled else { // заявку отменили, пока шёл вход
            Keychain.delete("session")
            Keychain.delete("recovery-needed")
            try? await session.logout()
            try? FileManager.default.removeItem(at: SharedStore.root.appendingPathComponent(stored.storeID))
            return
        }
        attach(session)
        joinTrouble = nil
        stage = credentials.newDevice ? .needsRecovery : .main
        calls.startVoIPPush()
        await refresh()
    }

    /// Сообщает серверу, что телефон вошёл: тот заменяет одноразовый пароль.
    private func finishJoin(_ gate: GateClient) async {
        guard let saved = Keychain.read(JoinRequest.self, "join") else { return }
        do { try await gate.completeClaim(saved.claimID) } catch let error as GateError where error.code == "state" {
            // уже завершено, потерялся только ответ
        } catch { return ErrorLog.note(error) }
        Keychain.delete("join")
        request = nil
    }

    // MARK: Ключ восстановления

    private func saveRecoveryKey(_ key: String) {
        guard let user = matrix?.userID else { return }
        Keychain.write(key, "recovery-" + user)
        Keychain.write(key, "recovery-" + user, synced: true) // Связка ключей iCloud: новый iPhone откроет переписку сам
        recoveryKey = key
    }

    func restoreKeys(_ key: String) async throws {
        let (matrix, _) = try await connect()
        try await matrix.recover(key: key)
        saveRecoveryKey(key)
        Keychain.delete("recovery-needed")
        if stage == .needsRecovery { stage = .main }
    }

    /// Сам по себе ключ создаётся один раз после входа. Кнопка в настройках ещё и заменяет потерянный.
    func makeRecoveryKey(replacing: Bool = true) async throws {
        if let creatingKey { try? await creatingKey.value } // две попытки сразу оставили бы на сервере чужой ключ
        guard recoveryKey == nil else { return }
        let task = Task {
            let (matrix, _) = try await connect()
            if let key = try await matrix.createRecoveryKey(replacing: replacing) { saveRecoveryKey(key) }
        }
        creatingKey = task
        defer { creatingKey = nil }
        try await task.value
    }

    // MARK: Данные

    /// Выполняется до конца, даже если экран, который попросил обновление, уже закрыли.
    func refresh() async {
        #if DEBUG
        if Demo.isOn { return }
        #endif
        await Task {
            do {
                let gate = try await updatePeople()
                try? await calls.uploadVoIPToken()
                if let alertToken { try? await upload(alertToken) }
                await finishJoin(gate)
                if stage == .main, recoveryKey == nil, creatingKey == nil {
                    Task { do { try await makeRecoveryKey(replacing: false) } catch { ErrorLog.note(error) } }
                }
            } catch { failed(error) }
        }.value
    }

    /// Пока приложение на экране, новые люди и заявки появляются сами, на какой бы вкладке человек ни был.
    func keepFresh() async {
        #if DEBUG
        if Demo.isOn { return }
        #endif
        while !Task.isCancelled {
            try? await Task.sleep(for: .seconds(link != .online || me?.isAdmin == true ? 8 : 60))
            guard !Task.isCancelled else { return }
            await Task { do { _ = try await updatePeople() } catch { failed(error) } }.value
            keepMedia() // большое ждёт Wi-Fi, а несообщённое серверу ждёт связи
        }
    }

    @discardableResult
    private func updatePeople() async throws -> GateClient {
        let (_, gate) = try await connect()
        async let me = gate.me()
        async let members = gate.members()
        let (newMe, newMembers) = try await (me, members)
        let claims = newMe.isAdmin ? try await gate.pendingClaims() : []
        guard stage != .revoked, stage != .welcome else { return gate } // пока шёл запрос, из приложения вышли
        learnKeys(before: self.members, now: newMembers)
        self.me = newMe
        self.members = newMembers
        pendingClaims = claims
        SharedStore.write(newMe, "me.json")
        SharedStore.write(newMembers, "members.json")
        saveNames()
        if let list = try? await matrix?.blocked() { blocked = Set(list) }
        return gate
    }

    /// Ключи нужны до первого звонка. Кто вошёл только что, тот ещё подписывает свой телефон: спросив сразу, мы запомнили бы неподписанный.
    private func learnKeys(before: [Member], now: [Member]) {
        let old = Set(before.map(\.userId)), all = now.map(\.userId)
        let known = old.isEmpty ? all : all.filter(old.contains), fresh = all.filter { !known.contains($0) }
        if !hasLearned {
            hasLearned = true
            Task { await matrix?.learnKeys(of: known) }
        }
        guard !fresh.isEmpty else { return }
        Task {
            try? await Task.sleep(for: .seconds(60))
            await matrix?.learnKeys(of: fresh)
        }
    }

    private func failed(_ error: Error) {
        if let error = error as? GateError, error.code == "unauthorized" || error.code == "forbidden" { return wipe(revoked: true) }
        ErrorLog.note(error)
        // О связи судит синхронизация: она же снимет надпись, когда сеть вернётся. Один неудачный запрос ещё не обрыв.
        if matrix == nil { link = .offline }
    }

    func decide(_ claim: PendingClaim, approve: Bool) async {
        do {
            let (_, gate) = try await connect()
            try await gate.decide(claim.id, approve: approve)
        } catch { alert = error.userText }
        await refresh()
    }

    func openChat(with member: Member) async {
        do {
            let (matrix, _) = try await connect()
            let room = try await matrix.directRoom(with: member.userId)
            tab = .chats
            chatPath = [room]
        } catch { alert = error.userText }
    }

    /// Сообщение, к которому чат прокрутит себя, когда откроется.
    struct Jump: Equatable { let rooms: [String], eventID: String }
    var jump: Jump?

    func show(_ eventID: String, in rooms: [String]) {
        guard let chat = chats.first(where: { !Set($0.rooms).isDisjoint(with: rooms) }) else { return }
        jump = Jump(rooms: chat.rooms, eventID: eventID)
        tab = .chats
        if !chat.rooms.contains(chatPath.last ?? "") { chatPath = [chat.id] }
    }

    func setPinned(_ chat: ChatSummary) async {
        do { for room in chat.rooms { try await connect().0.setFavourite(room, !chat.isFavourite) } } catch { alert = error.userText }
    }

    /// Старое приложение не спрашивало имя, и сервер назвал человека сам. Слова должны совпадать с `unnamed` в gate.
    var needsName: Bool { stage == .main && !isNameLater && me?.canRename == true && me?.displayName == "Новый участник" }

    /// - Returns: `nil`, если имя принято.
    func takeName(_ name: String) async -> String? {
        do {
            me = try await connect().1.rename(name)
            SharedStore.write(me, "me.json")
        } catch { return error.userText }
        Task { await refresh() }
        return nil
    }

    // MARK: Короткое имя и контакты

    var needsUsername: Bool { stage == .main && !isUsernameLater && me?.canInvite == true && me?.username?.isEmpty != false }

    /// - Returns: `nil`, если имя принято.
    func takeUsername(_ username: String) async -> String? {
        do {
            me = try await connect().1.setUsername(username)
            SharedStore.write(me, "me.json")
            return nil
        } catch { return error.userText }
    }

    func setContact(_ member: Member, _ isOn: Bool) async {
        do {
            let gate = try await connect().1
            meet([member]) // чат останется, и имя в нём тоже
            if isOn { try await gate.addContact(member.userId) } else { try await gate.removeContact(member.userId) }
            await refresh()
            // Через общий чат телефоны узнают ключи друг друга, поэтому он нужен до первого звонка.
            if isOn { _ = try await connect().0.directRoom(with: member.userId) }
        } catch { alert = error.userText }
    }

    func setBlocked(_ user: String, _ isOn: Bool) async {
        do {
            try await connect().0.setBlocked(user, isOn)
            if isOn { blocked.insert(user) } else { blocked.remove(user) }
        } catch { alert = error.userText }
    }

    /// Новое имя сразу видно здесь, а у остальных после следующего обновления контактов.
    func rename(_ name: String) async {
        do {
            me = try await connect().1.rename(name)
            SharedStore.write(me, "me.json")
            await refresh()
        } catch { alert = error.userText }
    }

    /// Своё фото профиля. Его видят все контакты.
    func setMyPhoto(_ photo: UIImage?) async {
        guard let me else { return }
        do {
            try await connect().0.setPhoto(photo?.jpegData(compressionQuality: 0.85))
            PhotoStore.shared.setOwn(photo, for: me.userId)
        } catch { alert = error.userText }
    }

    // MARK: Уведомления

    func received(alertToken token: String) {
        alertToken = token
        Task { try? await upload(token) }
    }

    var hasAlertToken: Bool { alertToken != nil }

    private func upload(_ token: String) async throws {
        let (matrix, gate) = try await connect()
        try await gate.registerPush(.alert, token: token, sandbox: AppInfo.isSandbox)
        try await matrix.registerPusher(token: token, appID: AppInfo.bundleID + (AppInfo.isSandbox ? ".dev" : ""), deviceName: UIDevice.current.model)
    }

    // MARK: Блокировка

    var lockEnabled: Bool {
        get { access(keyPath: \.lockEnabled); return UserDefaults.standard.bool(forKey: "lock") }
        set { withMutation(keyPath: \.lockEnabled) { UserDefaults.standard.set(newValue, forKey: "lock") } }
    }

    func unlock() async {
        let context = LAContext()
        // Если Face ID не сработал, подойдёт код-пароль телефона: никто не останется перед закрытой дверью.
        if (try? await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Открыть переписку")) == true { isLocked = false }
    }

    func entered(_ phase: ScenePhase) {
        guard matrix != nil || stage == .main else { return }
        switch phase {
        case .active:
            if let backgroundedAt, Date().timeIntervalSince(backgroundedAt) > 60, lockEnabled { isLocked = true }
            backgroundedAt = nil
            if stage == .main { Task { await refresh(); try? await matrix?.start() } }
        case .background:
            backgroundedAt = Date()
            if calls.current == nil { Task { await matrix?.stop() } }
        default: break
        }
    }

    // MARK: Выход

    func signOut() async {
        try? await matrix?.logout()
        wipe(revoked: false)
    }

    private func wipe(revoked: Bool) {
        guard stage != .welcome, stage != .revoked else { return }
        let folder = (try? SharedStore.loadSession())?.storeID
        for key in ["session", "join", "recovery-needed"] { Keychain.delete(key) }
        if let user = matrix?.userID { Keychain.delete("recovery-" + user) }
        matrix = nil
        connecting = nil
        if let folder { try? FileManager.default.removeItem(at: SharedStore.root.appendingPathComponent(folder)) }
        for file in ["me.json", "members.json", "others.json", "names.json", "calls.json"] { try? FileManager.default.removeItem(at: SharedStore.root.appendingPathComponent(file)) }
        PhotoStore.shared.wipe()
        MediaStore.shared.wipe()
        StickerBox.shared.forget()
        PackShelf.shared.forget()
        GifShelf.shared.forget()
        chats = []
        members = []
        askedAbout = []
        asked = []
        others = [:]
        presence.stop()
        presence.forget()
        blocked = []
        try? FileManager.default.removeItem(at: SharedStore.root.appendingPathComponent("blocked.json"))
        hasLearned = false
        isUsernameLater = false
        pendingClaims = []
        me = nil
        recoveryKey = nil
        chatPath = []
        calls.clearHistory()
        stage = revoked ? .revoked : .welcome
    }

    func restart() { stage = .welcome }

    #if DEBUG
    /// Выдуманные люди и сообщения для снимков экранов в проверке. Сети нет.
    private func showDemo() {
        StallWatch.start()
        me = Demo.me
        members = Demo.members
        others = Dictionary(uniqueKeysWithValues: Demo.strangers.map { ($0.userId, $0) })
        chats = Demo.chats
        pendingClaims = Demo.claims
        link = .online
        recoveryKey = "ОБРАЗЕЦ"
        calls.showDemo(Demo.calls)
        PackShelf.shared.showDemo()
        PhotoStore.shared.address = nil
        PhotoStore.shared.choose(Demo.photo, for: Demo.members[1].userId)
        switch Demo.screen {
        case "chat": chatPath = ["!anna"]
        case "group": chatPath = ["!group"]
        case "contacts", "claim": tab = .contacts
        case "calls": tab = .calls
        case "settings": tab = .settings
        case "permissions":
            stage = .main
            Task { await permissions.check() }
            return
        case "video": calls.startDemo(to: members[1], video: true)
        case "call": calls.startDemo(to: members[1])
        case "videochat":
            chatPath = ["!anna"]
            try? AVAudioSession.sharedInstance().setCategory(.playAndRecord, mode: .videoChat)
            try? AVAudioSession.sharedInstance().setActive(true)
            calls.startDemo(to: members[1], video: true, demoVideo: DemoVideo.shared.track)
        case "welcome": stage = .welcome; return
        case "code":
            invite = InviteLink("https://chat.example.com/i#t=" + String(repeating: "a", count: 32))
            stage = .welcome
            return
        default: break
        }
        stage = .main
    }
    #endif
}
