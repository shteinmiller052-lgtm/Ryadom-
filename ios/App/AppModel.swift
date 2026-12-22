import LocalAuthentication
import Observation
import RyadomCore
import RyadomMatrix
import SwiftUI
import UserNotifications

enum AppInfo {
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
    private(set) var chats: [ChatSummary] = []
    private(set) var link = LinkState.connecting
    private(set) var pendingClaims: [PendingClaim] = []
    private(set) var isLocked = false
    var invite: InviteLink?
    var alert: String?
    var tab = Tab.chats
    var chatPath: [String] = []

    enum Tab: Hashable { case chats, calls, contacts, settings }

    let calls = CallCenter()
    @ObservationIgnored private var matrix: MatrixSession?
    @ObservationIgnored private var connecting: Task<(MatrixSession, GateClient), Error>?
    @ObservationIgnored private var polling: Task<Void, Never>?
    @ObservationIgnored private var alertToken: String?
    @ObservationIgnored private var backgroundedAt: Date?

    var contacts: [Member] { members.filter { $0.userId != me?.userId } }
    var unread: Int { chats.reduce(0) { $0 + $1.unread } }
    func name(of user: String) -> String { members.first { $0.userId == user }?.displayName ?? "Участник" }
    func title(of chat: ChatSummary) -> String { chat.peerID.map(name(of:)) ?? chat.title }

    init() {
        calls.services = { [weak self] in
            guard let self else { throw MatrixError.notReady }
            return try await self.connect()
        }
        calls.onIdle = { [weak self] in
            if self?.backgroundedAt != nil { Task { await self?.matrix?.stop() } }
        }
    }

    // MARK: Запуск

    func launch() async {
        guard stage == .launching else { return }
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
        session.onChats = { chats in Task { @MainActor [weak self] in self?.show(chats) } }
        session.onLink = { link in Task { @MainActor [weak self] in self?.link = link } }
        session.onSignal = { signal, sender in Task { @MainActor [weak self] in self?.calls.receive(signal, from: sender) } }
        session.onRevoked = { Task { @MainActor [weak self] in self?.wipe(revoked: true) } }
    }

    private func show(_ list: [ChatSummary]) {
        chats = list
        UNUserNotificationCenter.current().setBadgeCount(unread)
    }

    // MARK: Регистрация

    func submit(_ link: InviteLink, code: String, birthday: Birthday?) async throws {
        let key = DeviceKey()
        let result = try await GateClient(server: link.server).claim(link, code: code, key: key, deviceModel: AppInfo.deviceModel, birthday: birthday)
        let request = JoinRequest(server: link.server, claimID: result.claimId, displayName: result.displayName,
                                  familyName: result.familyName, key: key.rawRepresentation)
        Keychain.write(request, "join")
        self.request = request
        invite = nil
        stage = .waiting
        pollClaim()
    }

    private func pollClaim() {
        polling?.cancel()
        polling = Task {
            guard let request, let key = request.deviceKey else { stage = .welcome; return }
            let open = GateClient(server: request.server)
            while !Task.isCancelled {
                do {
                    switch try await open.claimStatus(request.claimID, key: key) {
                    case "approved":
                        try await signIn(request, key: key)
                        return
                    case "pending": break
                    default:
                        cancelRequest()
                        stage = .rejected
                        return
                    }
                } catch let error as GateError where error.code == "invite_invalid" || error.code == "state" {
                    cancelRequest()
                    stage = .rejected
                    return
                } catch let error as GateError { alert = error.message } catch {} // нет сети: просто ждём
                try? await Task.sleep(for: .seconds(4))
            }
        }
    }

    func cancelRequest() {
        polling?.cancel()
        Keychain.delete("join")
        request = nil
        stage = .welcome
    }

    private func signIn(_ request: JoinRequest, key: DeviceKey) async throws {
        let credentials = try await GateClient(server: request.server).redeem(request.claimID, key: key)
        let storeKey = Data((0 ..< 32).map { _ in UInt8.random(in: 0 ... 255) }) // SystemRandomNumberGenerator криптостойкий
        let (session, _) = try await MatrixSession.login(credentials, deviceName: UIDevice.current.model, root: SharedStore.root, storeKey: storeKey,
                                                         load: { try SharedStore.loadSession() }, save: { SharedStore.saveSession($0) })
        attach(session)
        let gate = Self.gate(request.server)
        try await gate.completeClaim(request.claimID)
        Keychain.delete("join")
        self.request = nil
        if credentials.newDevice {
            Keychain.write(true, "recovery-needed")
            if let saved = Keychain.read(String.self, "recovery-" + session.userID, synced: true) { try? await restoreKeys(saved) }
        }
        stage = Keychain.read(Bool.self, "recovery-needed") == true ? .needsRecovery : .main
        calls.startVoIPPush()
        await refresh()
        if !credentials.newDevice, let key = try? await session.createRecoveryKey() { saveRecoveryKey(key) }
        await askForNotifications()
    }

    // MARK: Ключ восстановления

    var recoveryKey: String? { matrix.flatMap { Keychain.read(String.self, "recovery-" + $0.userID, synced: true) ?? Keychain.read(String.self, "recovery-" + $0.userID) } }

    private func saveRecoveryKey(_ key: String) {
        guard let user = matrix?.userID else { return }
        Keychain.write(key, "recovery-" + user)
        Keychain.write(key, "recovery-" + user, synced: true) // Связка ключей iCloud: новый iPhone откроет переписку сам
    }

    func restoreKeys(_ key: String) async throws {
        guard let matrix else { throw MatrixError.notReady }
        try await matrix.start()
        try await matrix.recover(key: key)
        saveRecoveryKey(key)
        Keychain.delete("recovery-needed")
        if stage == .needsRecovery { stage = .main }
    }

    func makeRecoveryKey() async throws {
        let (matrix, _) = try await connect()
        saveRecoveryKey(try await matrix.createRecoveryKey())
    }

    // MARK: Данные

    func refresh() async {
        do {
            let (_, gate) = try await connect()
            async let me = gate.me()
            async let members = gate.members()
            self.me = try await me
            self.members = try await members
            SharedStore.write(self.me, "me.json")
            SharedStore.write(self.members, "members.json")
            SharedStore.names = Dictionary(uniqueKeysWithValues: self.members.map { ($0.userId, $0.displayName) })
            if self.me?.isAdmin == true { pendingClaims = try await gate.pendingClaims() }
            try? await calls.uploadVoIPToken()
            if let alertToken { try? await upload(alertToken) }
        } catch let error as GateError where error.code == "unauthorized" || error.code == "forbidden" {
            wipe(revoked: true)
        } catch {
            link = .offline
        }
    }

    func decide(_ claim: PendingClaim, approve: Bool) async {
        do {
            let (_, gate) = try await connect()
            try await gate.decide(claim.id, approve: approve)
        } catch { alert = error.localizedDescription }
        await refresh()
    }

    func openChat(with member: Member) async {
        do {
            let (matrix, _) = try await connect()
            let room = try await matrix.directRoom(with: member.userId)
            tab = .chats
            chatPath = [room]
        } catch { alert = error.localizedDescription }
    }

    // MARK: Уведомления

    func askForNotifications() async {
        _ = try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge])
        #if !FREE_SIGNING
        UIApplication.shared.registerForRemoteNotifications()
        #endif
    }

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
        if (try? await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Открыть семейный чат")) == true { isLocked = false }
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
        for file in ["me.json", "members.json", "names.json", "calls.json"] { try? FileManager.default.removeItem(at: SharedStore.root.appendingPathComponent(file)) }
        chats = []
        members = []
        me = nil
        chatPath = []
        calls.clearHistory()
        stage = revoked ? .revoked : .welcome
    }

    func restart() { stage = .welcome }
}
